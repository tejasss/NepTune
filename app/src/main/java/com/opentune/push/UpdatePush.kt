package com.opentune.push

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.opentune.data.UpdateCheck
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Word of a new version the moment it's out. As a release is published NepTune's server sends one message
 * for every phone that asked; Google knows which those are, the server doesn't. It holds only the version.
 * The hourly check (UpdateCheck) finds the same release for everyone else, and for a message that's lost.
 *
 * It goes with friend notifications, which already use Google's service, until someone says otherwise.
 */
object UpdatePush {
    /** [choice] is null until it's been set; [asked] is whether Google has this phone down for it, and [at] since when. */
    @Serializable
    private data class Saved(val choice: Boolean? = null, val asked: Boolean = false, val at: Long = 0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val saved = MutableStateFlow(Saved())
    private var file: File? = null
    private val one = Mutex()

    val on: StateFlow<Boolean> = combine(saved, FriendPush.on, AppSettings.ui) { s, friends, ui -> wanted(s.choice, friends, ui.checkForUpdates) }
        .stateIn(scope, SharingStarted.Eagerly, false)

    internal fun wanted(choice: Boolean?, friends: Boolean, checks: Boolean) = checks && (choice ?: friends)
    private fun wantedNow() = wanted(saved.value.choice, FriendPush.on.value, AppSettings.ui.value.checkForUpdates)

    /** After [FriendPush.init], whose answer it may go by. */
    fun init(context: Context) {
        file = File(context.noBackupFilesDir, "update_push.json")
        saved.value = runCatching { json.decodeFromString<Saved>(file!!.readText()) }.getOrDefault(Saved())
        if (saved.value.asked || wantedNow()) Firebase.start(context)
    }

    private fun keep(s: Saved) {
        saved.value = s
        file?.let { f -> runCatching { val t = File(f.path + ".tmp"); t.writeText(json.encodeToString(Saved.serializer(), s)); t.renameTo(f) } }
    }

    /** False when it was to be turned on and Google couldn't be had; it's off then, as before. */
    suspend fun choose(context: Context, on: Boolean): Boolean {
        val before = saved.value.choice
        keep(saved.value.copy(choice = on))
        if (settle(context) || !on) return true
        keep(saved.value.copy(choice = before))
        return false
    }

    /** As the app opens, and when what it goes by has changed: puts Google right about this phone. */
    fun visit(context: Context) { scope.launch { settle(context.applicationContext) } }

    /** True when Google has it as it's wanted. */
    private suspend fun settle(context: Context): Boolean = one.withLock {
        val want = wantedNow()
        val s = saved.value
        if (want == s.asked && (!want || System.currentTimeMillis() - s.at in 0 until WEEK_MS)) return true
        try {
            Firebase.start(context)
            val done = withTimeoutOrNull(WAIT_MS) {
                FirebaseMessaging.getInstance().run { if (want) subscribeToTopic(TOPIC) else unsubscribeFromTopic(TOPIC) }.await()
                true
            } == true
            if (done) keep(saved.value.copy(asked = want, at = System.currentTimeMillis()))
            done
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("UpdatePush", "Google couldn't be told", e)
            false
        }
    }

    /** Google has let go of this phone, and of this with it. */
    internal fun forgotten() = keep(saved.value.copy(asked = false))

    /** A new name for this phone: what the old one had asked for doesn't always come with it. */
    internal fun newToken(context: Context) { if (saved.value.asked) { forgotten(); visit(context) } }

    internal fun arrived(context: Context, version: String) {
        if (on.value || wantedNow()) UpdateCheck.told(context, version, show = !Firebase.onScreen())
    }

    private val json = Json { ignoreUnknownKeys = true }
    private const val TOPIC = "releases"
    private const val WAIT_MS = 15_000L
    private const val WEEK_MS = 7 * 86_400_000L
}
