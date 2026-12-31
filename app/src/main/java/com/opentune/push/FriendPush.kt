package com.opentune.push

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.opentune.core.R
import com.opentune.data.AppHooks
import com.opentune.data.match.TasteMailbox
import com.opentune.data.match.TasteMatches
import com.opentune.data.match.TasteMatches.Arrival
import com.opentune.data.releases.NewReleases
import com.opentune.i18n.Tr
import com.opentune.ui.Links
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Notifications when a friend adds this phone, asks for its card or sends theirs, with the app closed.
 *
 * NepTune's server sees that mail has come, not what or from whom, and has Google wake the app with a
 * message that says only that. The app fetches the mail, opens it and writes the notification itself.
 * Off until it's turned on, and until then nothing here is started and Google isn't asked for anything.
 */
object FriendPush {
    @Serializable
    private data class Saved(val on: Boolean = false, val asked: Boolean = false, val token: String = "", val key: String = "", val at: Long = 0)

    enum class Result { ON, NO_GOOGLE, NO_SERVER }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saved = Saved()
    private var file: File? = null
    private val _on = MutableStateFlow(false)
    val on = _on.asStateFlow()
    /** Whether the Friends page still has to offer it. */
    private val _offer = MutableStateFlow(true)
    val offer = _offer.asStateFlow()

    /** Kept out of backups: another phone has its own answer, and its own token. */
    fun init(context: Context) {
        file = File(context.noBackupFilesDir, "friend_push.json")
        saved = runCatching { json.decodeFromString<Saved>(file!!.readText()) }.getOrDefault(Saved())
        show()
        // Before anything of Firebase's runs: a message can be what started the app.
        if (saved.on) start(context)
    }

    private fun show() { _on.value = saved.on; _offer.value = !saved.on && !saved.asked }
    private fun keep(s: Saved) {
        saved = s
        show()
        file?.let { f -> runCatching { val t = File(f.path + ".tmp"); t.writeText(json.encodeToString(Saved.serializer(), s)); t.renameTo(f) } }
    }

    private fun start(context: Context) {
        if (FirebaseApp.getApps(context).isEmpty()) FirebaseApp.initializeApp(
            context,
            // What every copy of the app says it is, not a secret: Google goes by the app's package too.
            FirebaseOptions.Builder().setProjectId("neptune-9ddb9").setGcmSenderId("1002628920111")
                .setApplicationId("1:1002628920111:android:2c53c020ef127fff1d67da").setApiKey("AIzaSyBdvDwtwnVkexAxVu2_splu4dpi2qF4Rsw").build(),
        )
    }

    fun notNow() = keep(saved.copy(asked = true))

    suspend fun turnOn(context: Context): Result {
        start(context)
        val token = token() ?: return Result.NO_GOOGLE
        if (!tell(token, on = true)) return Result.NO_SERVER
        keep(Saved(on = true, asked = true, token = token, key = TasteMatches.publicKey(), at = System.currentTimeMillis()))
        return Result.ON
    }

    /** Off at once here; the server and Google are told if they can be, and let go of it themselves in time. */
    suspend fun turnOff() {
        val token = saved.token
        keep(Saved(asked = true))
        if (token.isNotEmpty()) tell(token, on = false)
        runCatching { withTimeoutOrNull(WAIT_MS) { FirebaseMessaging.getInstance().deleteToken().await() } }.onFailure { if (it is CancellationException) throw it }
    }

    /** As the app opens: once a week, or when this phone's mail key or its token has changed. */
    fun visit() {
        if (!saved.on || (saved.key == TasteMatches.publicKey() && System.currentTimeMillis() - saved.at in 0 until WEEK_MS)) return
        scope.launch { register(token() ?: return@launch) }
    }

    internal fun newToken(token: String) { if (saved.on && token != saved.token) scope.launch { register(token) } }

    private suspend fun register(token: String) {
        if (tell(token, on = true) && saved.on) keep(saved.copy(token = token, key = TasteMatches.publicKey(), at = System.currentTimeMillis()))
    }

    private suspend fun tell(token: String, on: Boolean) = TasteMailbox.askForWaking(token, on)

    /** Google's name for the app on this phone; null without Google's services or a connection. */
    private suspend fun token(): String? = try {
        withTimeoutOrNull(WAIT_MS) { FirebaseMessaging.getInstance().token.await() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "No token", e)
        null
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
        addOnCompleteListener { t ->
            val e = t.exception
            when {
                e != null -> c.resumeWithException(e)
                t.isCanceled -> c.cancel()
                else -> c.resume(t.result)
            }
        }
    }

    // ---- Showing them ----

    /** What to say of [a]: the same words as in the app. */
    fun words(a: Arrival): String {
        val who = a.name.ifBlank { Tr.t("A friend") }
        return when (a.kind) {
            Arrival.Kind.FOLLOW -> Tr.f("{0} added you", who)
            Arrival.Kind.REQUEST -> Tr.f("{0} wants to follow you back", who)
            Arrival.Kind.MATCH -> Tr.f("{0} matched with you: {1}%", who, a.percent)
        }
    }

    internal fun notify(context: Context, arrivals: List<Arrival>) {
        if (arrivals.isEmpty() || !NewReleases.canNotify(context)) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, Tr.t("Friends"), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, CHANNEL.hashCode(), AppHooks.openApp(context).setAction(Links.ACTION_FRIENDS), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        arrivals.takeLast(MOST).forEach { a ->
            val n = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_opentune).setContentTitle(words(a))
                .setContentText(Tr.t(if (a.kind == Arrival.Kind.MATCH) "See what you both play" else "Open Friends to answer"))
                .setContentIntent(open).setAutoCancel(true).setGroup(CHANNEL).build()
            // One for each person: their latest news takes the place of what they did before.
            try { NotificationManagerCompat.from(context).notify(CHANNEL, a.key.hashCode(), n) } catch (e: SecurityException) { Log.w(TAG, "Not allowed to notify", e) }
        }
    }

    /** With the app on screen it says so itself. */
    internal fun onScreen(): Boolean = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    private val json = Json { ignoreUnknownKeys = true }
    private const val TAG = "FriendPush"
    private const val CHANNEL = "friends"
    private const val MOST = 5
    private const val WAIT_MS = 15_000L
    private const val WEEK_MS = 7 * 86_400_000L
}

/** Where Google hands the message over. It has about twenty seconds, on a thread of its own. */
class FriendPushService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (!FriendPush.on.value) return
        val arrivals = runBlocking { TasteMailbox.fetch(FETCH_MS) }
        if (!FriendPush.onScreen()) FriendPush.notify(this, arrivals)
    }

    override fun onNewToken(token: String) = FriendPush.newToken(token)

    private companion object { const val FETCH_MS = 10_000L }
}
