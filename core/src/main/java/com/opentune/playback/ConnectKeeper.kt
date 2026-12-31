package com.opentune.playback

import android.content.Context
import com.opentune.data.connect.Connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Connect with the app closed: while music plays, the service holds a
 * player of its own for it, so the person's other devices still see and
 * control this phone. Let go a while after it stops, so the service can
 * go too.
 */
internal class ConnectKeeper(private val context: Context, private val scope: CoroutineScope) {
    private var connectPlayer: PlayerConnection? = null
    private var connectLetGo: kotlinx.coroutines.Job? = null

    private var connectShared = false
    /** This device's own player sounding, and the device it controls playing (see [PlaybackHooks.keepRemote]). */
    private var localPlaying = false
    private var remotePlaying = false

    fun localPlaying(playing: Boolean) {
        localPlaying = playing
        keepConnect(keepsLocal() || remotePlaying)
    }

    fun remotePlaying(playing: Boolean) {
        remotePlaying = playing
        keepConnect(playing || keepsLocal())
    }

    /** Turned on or off in Your devices while music plays. */
    fun settingChanged() = keepConnect(keepsLocal() || remotePlaying)

    /**
     * Whether music playing here keeps Connect going with the app closed: always on the watch
     * ([PlaybackHooks.keepRemote]), on a phone only once the person turned it on
     * ([Connect.keepInBackground]).
     */
    private fun keepsLocal(): Boolean =
        localPlaying && (PlaybackHooks.keepRemote || Connect.keepInBackground.value)

    private fun keepConnect(playing: Boolean) {
        if (playing) {
            connectLetGo?.cancel()
            connectLetGo = null
            if (connectPlayer != null) return
            // The watch shares the one connection its screens, tile and complication use: one is plenty there.
            val shared = PlaybackHooks.sharedPlayer?.invoke(context)
            val p = (shared ?: PlayerConnection(context)).also { connectPlayer = it; connectShared = shared != null }
            scope.launch {
                if (shared == null) p.connect() else p.connected.first { it }
                if (connectPlayer === p) Connect.keepWith(p)
            }
        } else if (connectPlayer != null && connectLetGo == null) {
            connectLetGo = scope.launch {
                kotlinx.coroutines.delay(CONNECT_KEEP_MS)
                release()
            }
        }
    }

    fun release() {
        connectLetGo?.cancel()
        connectLetGo = null
        val p = connectPlayer ?: return
        connectPlayer = null
        Connect.keepWith(null)
        if (!connectShared) p.disconnect()
    }

    private companion object {
        /** How long after music stops the service keeps Connect going with the app closed. */
        const val CONNECT_KEEP_MS = 10 * 60_000L
    }
}
