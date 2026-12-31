package com.opentune.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.opentune.core.BuildConfig
import com.opentune.data.DebugLog as Log
import java.util.concurrent.TimeUnit
import com.opentune.data.server.AppServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Request

/**
 * Whether a newer OpenTune is published on GitHub Releases, and which of its
 * APKs fits this phone.
 *
 * NepTune's server and the website are asked first (see [check]). Behind them,
 * GitHub's API allows 60 requests an hour from one address, and on mobile
 * data many phones share one, so it often says no. Then the latest release
 * is read from where github.com/…/releases/latest redirects to, which has no
 * such limit, and the APK's address is built from the release's file names.
 */
object UpdateCheck {
    private const val LATEST = "https://api.github.com/repos/tejasss/NepTune/releases/latest"
    private const val LATEST_PAGE = "https://github.com/tejasss/NepTune/releases/latest"
    private const val DOWNLOADS = "https://github.com/tejasss/NepTune/releases/download"
    const val RELEASES_PAGE = "https://github.com/tejasss/NepTune/releases"
    /** The two newest releases, as the release workflow writes them to the website. */
    private const val SITE_LIST = "https://tejasss.github.io/NepTune/releases.json"
    /** How often the automatic check goes online, at most: it looks as the app comes to the front and while it stays there. */
    private const val AUTO_EVERY_MS = 15L * 60 * 1000
    private val VERSION = Regex("""[0-9]{1,4}(\.[0-9]{1,4}){1,3}""")
    private val TAG_IN_URL = Regex("""/releases/tag/v?([0-9][0-9A-Za-z.\-]*)$""")

    /** One file attached to a release. */
    data class Asset(val name: String, val url: String, val bytes: Long)

    data class Release(
        val version: String,
        val page: String,
        val notes: String,
        /** The APK for this phone's processor, or the universal one; null when neither is attached. */
        val apk: Asset?,
        /** SHA256SUMS.txt, when the release has one. */
        val sums: Asset?,
    )

    sealed interface Result {
        data class Newer(val release: Release) : Result
        data object UpToDate : Result
        data object NoReleases : Result
        data class Failed(val reason: String) : Result
    }

    /**
     * Whether there's a newer release. The automatic check asks NepTune's server first, which looks on GitHub
     * for everyone every few minutes, then the website's own list, then GitHub. One the person asked for
     * ([asked]), or an install about to start, goes to GitHub itself.
     */
    suspend fun check(asked: Boolean = false): Result = withContext(Dispatchers.IO) {
        val abis = Build.SUPPORTED_ABIS.toList()
        val near: List<suspend () -> Result> = if (asked) emptyList() else listOf({ viaServer() }, { viaSite(abis) })
        firstAnswer(near + listOf<suspend () -> Result>({ viaApi(abis) }, { viaPage(abis) }))
    }

    /** The first of [ways] that isn't a failure; the last failure when they all are. */
    internal suspend fun firstAnswer(ways: List<suspend () -> Result>): Result {
        var last: Result = Result.Failed("No connection")
        for (way in ways) {
            last = try { way() } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.Failed(e.message ?: "No connection") }
            if (last !is Result.Failed) return last
            Log.w(TAG, "One way to check failed: ${last.reason}")
        }
        return last
    }

    /** It says only a version and its notes; where the APK is, this app knows for itself. */
    private suspend fun viaServer(): Result {
        val reply = AppServer.ask(AppServer.Ask("GET", "release"))?.takeIf { it.status == 200 } ?: return Result.Failed("The server didn't answer")
        return fromServer(reply)?.let(::compare) ?: Result.Failed("The server named no version")
    }

    internal fun fromServer(reply: AppServer.Reply): Release? =
        reply.text("version")?.takeIf(VERSION::matches)?.let { released(it, reply.text("notes").orEmpty()) }

    private fun viaSite(abis: List<String>): Result =
        Http.client.newCall(Request.Builder().url(SITE_LIST).build()).execute().use { r ->
            if (!r.isSuccessful) return@use Result.Failed("The website answered ${r.code}")
            fromSite(Json.parseToJsonElement(r.body?.string().orEmpty()), abis)?.let(::compare) ?: Result.Failed("The website lists no release")
        }

    private fun viaApi(abis: List<String>): Result = Http.client.newCall(
        Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json").build(),
    ).execute().use { r ->
        if (r.code == 404) return@use Result.NoReleases
        if (!r.isSuccessful) return@use Result.Failed("GitHub answered ${r.code}")
        val release = parse(Json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject, abis) ?: return@use Result.NoReleases
        compare(release)
    }

    /** The API said no (usually its hourly limit); the release page's redirect has none. */
    private fun viaPage(abis: List<String>): Result = Http.client.newCall(Request.Builder().url(LATEST_PAGE).build()).execute().use { r ->
        if (!r.isSuccessful) return@use Result.Failed("GitHub answered ${r.code}")
        compare(fromPage(r.request.url.toString()) ?: return@use Result.NoReleases)
    }

    /** The newest Android release in the website's list; null when there's none in it. */
    internal fun fromSite(list: kotlinx.serialization.json.JsonElement, abis: List<String>): Release? =
        (list as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { o ->
            val r = parse(o, abis)?.takeIf { it.apk != null && it.version.firstOrNull()?.isDigit() == true } ?: return@mapNotNull null
            // It carries the release's highlights in place of its full notes.
            val lines = (o["highlights"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            if (r.notes.isBlank() && lines.isNotEmpty()) r.copy(notes = lines.joinToString("\n") { "• $it" }) else r
        }.maxWithOrNull { a, b -> if (isNewer(a.version, b.version)) 1 else if (isNewer(b.version, a.version)) -1 else 0 }

    private fun compare(release: Release): Result =
        if (isNewer(release.version, BuildConfig.VERSION_NAME)) Result.Newer(release) else Result.UpToDate

    private val _pending = MutableStateFlow<Release?>(null)
    /**
     * A newer release than this one, known from the last check, including
     * one the user said "not now" to. Shown as a dot until it's installed.
     */
    val pending: StateFlow<Release?> = _pending.asStateFlow()

    /** Reads the pending release a past check remembered, at start. */
    fun init(context: Context) {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        val known = found(prefs)
        if (known != null && !isNewer(known.version, BuildConfig.VERSION_NAME)) prefs.edit { remove(K_FOUND) }
        _pending.value = known?.takeIf { isNewer(it.version, BuildConfig.VERSION_NAME) }
        Updater.clearInstalled(context)
    }

    /**
     * [release], or a newer one published since it was found, so the
     * update installed is the latest even when it was found hours ago.
     */
    suspend fun newest(context: Context, release: Release): Release {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("checkedAt", 0) < 2 * 60 * 1000L) return release
        val fresh = (checkNow(context) as? Result.Newer)?.release ?: return release
        return if (isNewer(fresh.version, release.version)) fresh else release
    }

    /** A check made from settings: remembered like the automatic one, so the dot agrees with it. */
    suspend fun checkNow(context: Context): Result {
        val result = check(asked = true)
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        if (result !is Result.Failed) prefs.edit { putLong("checkedAt", System.currentTimeMillis()) }
        when (result) {
            is Result.Newer -> remember(prefs, result.release)
            Result.UpToDate, Result.NoReleases -> forget(prefs)
            is Result.Failed -> Unit
        }
        return result
    }

    /**
     * The release that github.com/…/releases/latest led to ([finalUrl] ends
     * in /releases/tag/vX.Y.Z), with its files' addresses built from the
     * names every release uses. Sizes and notes aren't known this way.
     */
    internal fun fromPage(finalUrl: String): Release? {
        return released(TAG_IN_URL.find(finalUrl.substringBefore('?'))?.groupValues?.get(1) ?: return null)
    }

    /** Release [version], with its files where every release has them. */
    private fun released(version: String, notes: String = ""): Release {
        // The one APK every release has: which others it has can't be seen from here.
        val name = "NepTune-v$version-universal.apk"
        return Release(
            version = version,
            page = "$RELEASES_PAGE/tag/v$version",
            notes = notes,
            apk = Asset(name, "$DOWNLOADS/v$version/$name", 0),
            sums = Asset("SHA256SUMS.txt", "$DOWNLOADS/v$version/SHA256SUMS.txt", 0),
        )
    }

    /**
     * The automatic check: online at most every quarter of an hour, otherwise the
     * newer release a recent check found (in the app or in the background),
     * so a release found while the app was closed is still offered when it
     * opens. Null when there's nothing newer, or the user said "not now" to it.
     */
    suspend fun checkIfDue(context: Context): Release? {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("checkedAt", 0) >= AUTO_EVERY_MS) {
            val result = check()
            if (result !is Result.Failed) prefs.edit { putLong("checkedAt", now) }
            when (result) {
                is Result.Newer -> remember(prefs, result.release)
                Result.UpToDate, Result.NoReleases -> forget(prefs)
                is Result.Failed -> Log.w(TAG, "Update check failed: ${result.reason}")
            }
        }
        val release = found(prefs)?.takeIf { isNewer(it.version, BuildConfig.VERSION_NAME) } ?: return null
        _pending.value = release
        return release.takeUnless { putOff(prefs, it.version) }
    }

    /** The user said "not now" to [version] lately. A few days on it's offered again, so it isn't missed for good. */
    private fun putOff(prefs: android.content.SharedPreferences, version: String) =
        prefs.getString("skipped", null) == version && System.currentTimeMillis() - prefs.getLong("skippedAt", 0) in 0 until ASK_AGAIN_MS

    private val _offerNow = MutableStateFlow(false)
    /** Whether [pending] is to be offered straight away: its notification was tapped, or it came out with the app on screen. */
    val offerNow: StateFlow<Boolean> = _offerNow.asStateFlow()
    fun offer() { if (_pending.value != null) _offerNow.value = true }
    fun offered() { _offerNow.value = false }

    /**
     * This phone was told [version] is out (UpdatePush), so there's nothing to look up: it's offered as one a
     * check found, in a notification with [show] and on the page itself without. Its notes come with the next check.
     */
    fun told(context: Context, version: String, show: Boolean) {
        if (!com.opentune.data.settings.AppSettings.ui.value.checkForUpdates || !VERSION.matches(version) || !isNewer(version, BuildConfig.VERSION_NAME)) return
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        val known = found(prefs)
        if (known == null || isNewer(version, known.version)) remember(prefs, released(version))
        if (putOff(prefs, version)) return
        if (show) notifyOnce(context, prefs, released(version)) else offer()
    }

    /** Each version is told of once, however it was heard of. */
    private fun notifyOnce(context: Context, prefs: android.content.SharedPreferences, release: Release) {
        val before = prefs.getString("notified", null)
        if (before != null && !isNewer(release.version, before)) return
        notify(context, release)
        prefs.edit { putString("notified", release.version) }
    }

    fun skip(context: Context, version: String) =
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit { putString("skipped", version); putLong("skippedAt", System.currentTimeMillis()) }

    /** The update's notification, tapped. */
    const val ACTION_UPDATE = "com.opentune.action.UPDATE"
    private const val ASK_AGAIN_MS = 3L * 24 * 60 * 60 * 1000
    private const val TAG = "UpdateCheck"
    private const val K_FOUND = "found"

    private fun remember(prefs: android.content.SharedPreferences, r: Release) {
        // Never step back: a slower path (the releases page) can lag behind the API.
        val known = found(prefs)
        if (known != null && isNewer(known.version, r.version)) return
        prefs.edit {
            putString(K_FOUND, listOf(r.version, r.page, r.notes, r.apk?.name, r.apk?.url, r.apk?.bytes, r.sums?.url).joinToString(SEP) { it?.toString().orEmpty() })
        }
        _pending.value = r
    }

    private fun forget(prefs: android.content.SharedPreferences) {
        prefs.edit { remove(K_FOUND) }
        _pending.value = null
    }

    private fun found(prefs: android.content.SharedPreferences): Release? {
        val f = prefs.getString(K_FOUND, null)?.split(SEP) ?: return null
        if (f.size < 7) return null
        return Release(
            version = f[0],
            page = f[1],
            notes = f[2],
            apk = if (f[3].isNotEmpty() && f[4].isNotEmpty()) Asset(f[3], f[4], f[5].toLongOrNull() ?: 0) else null,
            sums = f[6].takeIf { it.isNotEmpty() }?.let { Asset("SHA256SUMS.txt", it, 0) },
        )
    }

    /** Joins a remembered release's fields; not a character release notes contain. */
    private const val SEP = "\u001F"

    /** Background checks, about once an hour while automatic checks are on, as Android finds the time. */
    fun schedule(context: Context) {
        val work = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        if (!com.opentune.data.settings.AppSettings.ui.value.checkForUpdates) {
            work.cancelUniqueWork(WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<Worker>(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
            .setInitialDelay(1, TimeUnit.HOURS)
            .build()
        // Not KEEP: a phone that had the twice-a-day check of earlier versions would stay with it.
        work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    private const val WORK = "update-check"
    private const val CHANNEL = "updates"

    /** Checks in the background and, when there's a new version, says so in a notification. */
    class Worker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): androidx.work.ListenableWorker.Result {
            if (!com.opentune.data.settings.AppSettings.ui.value.checkForUpdates) return androidx.work.ListenableWorker.Result.success()
            val prefs = applicationContext.getSharedPreferences("updates", Context.MODE_PRIVATE)
            val release = checkIfDue(applicationContext) ?: return androidx.work.ListenableWorker.Result.success()
            notifyOnce(applicationContext, prefs, release)
            return androidx.work.ListenableWorker.Result.success()
        }
    }

    private fun notify(context: Context, release: Release) = show(
        context, com.opentune.i18n.Tr.f("NepTune {0} is out", release.version), com.opentune.i18n.Tr.f("Tap to update from {0}", BuildConfig.VERSION_NAME),
    )

    /** The app was updated while it was closed or closing; replaces the notification that offered it. */
    internal fun notifyUpdated(context: Context) = show(
        context, com.opentune.i18n.Tr.f("Updated to NepTune {0}", BuildConfig.VERSION_NAME), com.opentune.i18n.Tr.t("Tap to open"),
    )

    private fun show(context: Context, title: String, text: String) {
        if (!com.opentune.data.releases.NewReleases.canNotify(context)) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, com.opentune.i18n.Tr.t("App updates"), NotificationManager.IMPORTANCE_DEFAULT))
        }
        // Opening the app offers the update, from what this check remembered.
        val open = PendingIntent.getActivity(
            context, CHANNEL.hashCode(),
            AppHooks.openApp(context).setAction(ACTION_UPDATE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(com.opentune.core.R.drawable.ic_stat_opentune)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(CHANNEL.hashCode(), notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to notify", e)
        }
    }

    /** A GitHub release object, with the APK picked for [abis] (most preferred first). */
    internal fun parse(obj: JsonObject, abis: List<String>): Release? {
        val tag = obj.str("tag_name")?.removePrefix("v") ?: return null
        val assets = (obj["assets"] as? JsonArray).orEmpty().mapNotNull { a ->
            val o = a as? JsonObject ?: return@mapNotNull null
            Asset(
                name = o.str("name") ?: return@mapNotNull null,
                url = o.str("browser_download_url") ?: return@mapNotNull null,
                bytes = (o["size"] as? JsonPrimitive)?.longOrNull ?: 0,
            )
        }
        val apks = assets.filter { it.name.endsWith(".apk") }
        val apk = abis.firstNotNullOfOrNull { abi -> apks.firstOrNull { it.name.endsWith("-$abi.apk") } }
            ?: apks.firstOrNull { it.name.endsWith("-universal.apk") }
        return Release(
            version = tag,
            page = obj.str("html_url") ?: RELEASES_PAGE,
            notes = obj.str("body").orEmpty(),
            apk = apk,
            sums = assets.firstOrNull { it.name.startsWith("SHA256SUMS") },
        )
    }

    /** Compares dotted versions number by number: 1.10 is newer than 1.9. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val b = current.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
}
