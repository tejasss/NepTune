package com.opentune.playback

import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.opentune.data.library.LibraryStore
import com.opentune.playback.SessionButtons.ACTION_LIKE
import com.opentune.playback.SessionButtons.ACTION_SHUFFLE
import com.opentune.playback.SessionButtons.LIKE_COMMAND
import com.opentune.playback.SessionButtons.SHUFFLE_COMMAND
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Like and Shuffle on the notification, for this phone's session and the other device's (see [RemoteSession]). */
internal object SessionButtons {
    const val ACTION_LIKE = "com.opentune.LIKE"
    const val ACTION_SHUFFLE = "com.opentune.SHUFFLE"
    val LIKE_COMMAND = SessionCommand(ACTION_LIKE, Bundle.EMPTY)
    val SHUFFLE_COMMAND = SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY)
}

/** The session that shows and controls another of the person's devices while it plays. On the main thread. */
@OptIn(UnstableApi::class)
internal class RemoteSession(
    private val context: Context,
    private val scope: CoroutineScope,
    /** This phone's own session. */
    private val local: () -> MediaSession?,
    private val host: Host,
) {
    /** What only the service itself can do with a session. */
    interface Host {
        fun add(session: MediaSession)
        fun remove(session: MediaSession)
        /** Puts [session] in the foreground now, whatever else is shown. */
        fun foreground(session: MediaSession)
        fun update(session: MediaSession, startInForeground: Boolean)
    }

    /**
     * A second session, only while another of the person's devices plays
     * (Connect): the notification, the lock screen and headphone buttons show
     * and control that device through it. The app keeps talking to the phone's own.
     */
    private var remoteSession: MediaSession? = null
    private var remotePlayer: ConnectRemotePlayer? = null

    /** A remote session's removal waiting for this phone's own player to start; see [show]. */
    private var remoteLeaving: kotlinx.coroutines.Job? = null

    fun show(device: com.opentune.data.connect.Device?, sessionActivity: PendingIntent) {
        remoteLeaving?.cancel()
        remoteLeaving = null
        if (device == null) {
            if (remoteSession == null) return
            // Playback handed to this phone: its own song takes the notification while the
            // other device's still holds the service in the foreground. Removed first, the
            // service left the foreground, and from the background Android won't let it back,
            // so the phone played with no notification until the app was opened. The hand-over
            // and the phone's own start come in either order, so the other device's session
            // waits a moment for the phone's player to be meant to play.
            remoteLeaving = scope.launch {
                val started = kotlinx.coroutines.withTimeoutOrNull(HAND_OVER_WAIT_MS) {
                    while (local()?.player?.let { it.playWhenReady && it.mediaItemCount > 0 } != true) kotlinx.coroutines.delay(100)
                    true
                } == true
                drop(started)
            }
            return
        }
        val player = remotePlayer ?: ConnectRemotePlayer().also { remotePlayer = it }
        player.device = device
        val session = remoteSession
        if (session == null) {
            remoteSession = MediaSession.Builder(context, player)
                .setId("connect")
                .apply { PlaybackHooks.sessionArtwork?.let { setBitmapLoader(it(context)) } }
                .setSessionActivity(sessionActivity)
                .setCallback(remoteCallback)
                .setMediaButtonPreferences(remoteButtons(device))
                .build()
                .also(host::add)
        } else {
            session.setMediaButtonPreferences(remoteButtons(device))
        }
    }

    /** Like and Shuffle beside the other device's song too, as beside the phone's own: acting on that song and that device. */
    private fun remoteButtons(device: com.opentune.data.connect.Device?): List<CommandButton> {
        val state = device?.state
        val liked = state?.track?.id?.let(LibraryStore::isLiked) == true
        val shuffle = state?.shuffle == true
        return listOf(
            CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
                .setDisplayName(com.opentune.i18n.Tr.t(if (liked) "Remove from Liked" else "Like"))
                .setSessionCommand(LIKE_COMMAND)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build(),
            CommandButton.Builder(if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                .setDisplayName(com.opentune.i18n.Tr.t(if (shuffle) "Shuffle off" else "Shuffle on"))
                .setSessionCommand(SHUFFLE_COMMAND)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build(),
        )
    }

    private val remoteCallback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(LIKE_COMMAND)
                .add(SHUFFLE_COMMAND)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setMediaButtonPreferences(remoteButtons(remotePlayer?.device))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            val device = remotePlayer?.device
            when (customCommand.customAction) {
                ACTION_LIKE -> device?.state?.track?.let { t ->
                    LibraryStore.setLiked(t.toSong(), !LibraryStore.isLiked(t.id))
                }
                ACTION_SHUFFLE -> com.opentune.data.connect.Connect.toggleShuffle()
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            session.setMediaButtonPreferences(remoteButtons(device))
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    /** The other device's session goes; [handOver] when this phone's own song is meant to play. */
    private fun drop(handOver: Boolean) {
        val session = remoteSession ?: return
        val local = local()
        remoteSession = null
        // Into the foreground on the phone's own song while the other session still holds it there.
        if (handOver && local != null) host.foreground(local)
        host.remove(session)
        session.release()
        remotePlayer?.release()
        remotePlayer = null
        // The phone's own song back in the notification.
        local?.let { host.update(it, handOver) }
    }

    /** Whether another device's session is up. */
    val showing get() = remoteSession != null

    /** Its Like and Shuffle as they stand now. */
    fun refreshButtons() {
        remoteSession?.setMediaButtonPreferences(remoteButtons(remotePlayer?.device))
    }

    fun release() {
        remoteSession?.release()
        remoteSession = null
        remotePlayer?.release()
        remotePlayer = null
    }

    private companion object {
        /** How long another device's session waits for this phone's player to start after a hand-over. */
        const val HAND_OVER_WAIT_MS = 4_000L
    }
}
