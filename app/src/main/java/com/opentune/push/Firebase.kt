package com.opentune.push

import android.app.ActivityManager
import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.opentune.data.match.TasteMailbox
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Google's push service, started only for someone who turned on something that needs it ([FriendPush], [UpdatePush]). */
internal object Firebase {
    fun start(context: Context) {
        if (FirebaseApp.getApps(context).isEmpty()) FirebaseApp.initializeApp(
            context,
            // What every copy of the app says it is, not a secret: Google goes by the app's package too.
            FirebaseOptions.Builder().setProjectId("neptune-9ddb9").setGcmSenderId("1002628920111")
                .setApplicationId("1:1002628920111:android:2c53c020ef127fff1d67da").setApiKey("AIzaSyBdvDwtwnVkexAxVu2_splu4dpi2qF4Rsw").build(),
        )
    }

    /** With the app on screen it says so itself. */
    fun onScreen(): Boolean = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}

internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener { t ->
        val e = t.exception
        when {
            e != null -> c.resumeWithException(e)
            t.isCanceled -> c.cancel()
            else -> c.resume(t.result)
        }
    }
}

/** Where Google hands the message over. It has about twenty seconds, on a thread of its own. */
class FriendPushService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        message.data["release"]?.let { return UpdatePush.arrived(this, it) }
        if (!FriendPush.on.value) return
        val arrivals = runBlocking { TasteMailbox.fetch(FETCH_MS) }
        if (!Firebase.onScreen()) FriendPush.notify(this, arrivals)
    }

    override fun onNewToken(token: String) {
        FriendPush.newToken(token)
        UpdatePush.newToken(this)
    }

    private companion object { const val FETCH_MS = 10_000L }
}
