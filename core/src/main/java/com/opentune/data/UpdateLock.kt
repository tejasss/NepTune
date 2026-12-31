package com.opentune.data

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import com.opentune.core.BuildConfig
import com.opentune.data.DebugLog as Log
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
import kotlinx.serialization.json.jsonArray
import okhttp3.Request

/**
 * Keeps the app from being used while a critical release is waiting: one that fixes something
 * too serious to leave (a security hole, damage to someone's library). The app then shows only
 * its update screen until it's updated. Any other release is only ever offered, however many
 * there have been.
 *
 * A release is critical when its notes have a line starting "Critical update:" (see
 * [isCritical]), which is also what tells people why. The releases come from the list the
 * website publishes (android-release.yml writes all-releases.json), which has no rate limit,
 * with GitHub's API as the fallback. What a check found is kept, so the lock holds offline; a
 * check that can't reach either changes nothing, and a phone that has never checked is never locked.
 */
object UpdateLock {
    /** Not releases.json: versions up to 1.12 read that one, and lock themselves by how many it lists. */
    private const val SITE_LIST = "https://tejasss.github.io/NepTune/all-releases.json"
    private const val API_LIST = "https://api.github.com/repos/tejasss/NepTune/releases?per_page=20"
    private const val EVERY_MS = 60L * 60 * 1000
    private const val PREFS = "update-lock"
    private const val K_CRITICAL = "critical"
    private const val K_LATEST = "latest"
    private const val K_CHECKED = "checkedAt"
    private const val SEP = "\u001F"

    /** The release to update to while the app is locked; null while it may be used. */
    private val _required = MutableStateFlow<UpdateCheck.Release?>(null)
    val required: StateFlow<UpdateCheck.Release?> = _required.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }

    private val CRITICAL = Regex("""^\s*(?:[-*•]\s*)?\**critical update\**\s*:""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))

    /** Whether [release] is marked critical: by the site's list, or by a "Critical update:" line in its notes. */
    internal fun isCritical(release: JsonObject): Boolean = release.bool("critical") == true ||
        (release["body"] as? JsonPrimitive)?.contentOrNull?.let(CRITICAL::containsMatchIn) == true

    /** Whether [current] may not go on being used: one of the [critical] releases came after it. */
    internal fun locks(critical: List<String>, current: String): Boolean = critical.any { UpdateCheck.isNewer(it, current) }

    /** The lock from what the last check remembered, before anything goes online. */
    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val critical = prefs.getString(K_CRITICAL, null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
        val latest = prefs.getString(K_LATEST, null)?.split(SEP)
        apply(critical, latest?.let(::releaseOf))
    }

    /** Checks the releases again, at most once an hour unless [force]d. */
    suspend fun refresh(context: Context, force: Boolean = false) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(K_CHECKED, 0) < EVERY_MS) return@withContext
        val list = runCatching { fetch(SITE_LIST) }.getOrNull()
            ?: runCatching { fetch(API_LIST) }.onFailure { Log.w(TAG, "Couldn't read the releases: ${it.message}") }.getOrNull()
            ?: return@withContext
        val releases = list.mapNotNull { it as? JsonObject }
            .filter { r -> r.bool("draft") != true && r.bool("prerelease") != true }
            .mapNotNull { r -> UpdateCheck.parse(r, Build.SUPPORTED_ABIS.toList())?.let { it to r } }
            // Only Android releases count: a tag with no APK (the iPhone build's) isn't one.
            .filter { (release, _) -> release.apk != null && release.version.firstOrNull()?.isDigit() == true }
        if (releases.isEmpty()) return@withContext
        val critical = releases.filter { isCritical(it.second) }.map { it.first.version }
        val newest = releases.maxWithOrNull { a, b -> if (UpdateCheck.isNewer(a.first.version, b.first.version)) 1 else -1 }!!
        // The site's list carries the release's highlights rather than its full notes.
        val notes = newest.second["highlights"]?.let { h -> (h as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
            ?.joinToString("\n") { "• $it" }
        val latest = if (notes != null && newest.first.notes.isBlank()) newest.first.copy(notes = notes) else newest.first
        prefs.edit {
            putLong(K_CHECKED, now)
            putString(K_CRITICAL, critical.joinToString(","))
            putString(K_LATEST, listOf(latest.version, latest.page, latest.notes, latest.apk?.name, latest.apk?.url, latest.apk?.bytes, latest.sums?.url).joinToString(SEP) { it?.toString().orEmpty() })
        }
        apply(critical, latest)
    }

    private fun apply(critical: List<String>, latest: UpdateCheck.Release?) {
        _required.value = latest?.takeIf { locks(critical, BuildConfig.VERSION_NAME) && UpdateCheck.isNewer(it.version, BuildConfig.VERSION_NAME) }
    }

    private fun fetch(url: String): JsonArray =
        Http.client.newCall(Request.Builder().url(url).header("Accept", "application/vnd.github+json").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("$url answered ${r.code}")
            json.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
        }

    private fun releaseOf(f: List<String>): UpdateCheck.Release? {
        if (f.size < 7 || f[0].isBlank()) return null
        return UpdateCheck.Release(
            version = f[0], page = f[1], notes = f[2],
            apk = if (f[3].isNotEmpty() && f[4].isNotEmpty()) UpdateCheck.Asset(f[3], f[4], f[5].toLongOrNull() ?: 0) else null,
            sums = f[6].takeIf { it.isNotEmpty() }?.let { UpdateCheck.Asset("SHA256SUMS.txt", it, 0) },
        )
    }

    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private const val TAG = "UpdateLock"
}
