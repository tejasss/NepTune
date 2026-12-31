package com.opentune.playback

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.opentune.data.DebugLog as Log
import com.opentune.data.connect.meant
import com.opentune.data.library.LibraryStore
import com.opentune.playback.SessionButtons.ACTION_LIKE
import com.opentune.playback.SessionButtons.ACTION_SHUFFLE
import com.opentune.playback.SessionButtons.LIKE_COMMAND
import com.opentune.playback.SessionButtons.SHUFFLE_COMMAND
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.guava.future

/**
 * The session's callback, for the app's own controller and for media
 * browsers like Android Auto.
 *
 * Items that arrive from a controller may have lost their URI on the way
 * (Media3 only carries it across a binder in some cases), so it's rebuilt
 * from the media id, which always survives. A browser's items carry the
 * list they were shown in; [CarLibrary.resolve] queues that list.
 */
@OptIn(UnstableApi::class)
internal class SessionCallback(
    private val context: Context,
    private val scope: CoroutineScope,
    private val player: () -> Player?,
    /** Shows Like and Shuffle as they stand now, everywhere they're shown. */
    private val refreshButtons: () -> Unit,
) : MediaLibrarySession.Callback {
    /** What Android Auto and other media browsers can browse; see [CarLibrary]. */
    private val car by lazy { CarLibrary(context) }

    /**
     * While another of the person's devices plays (Connect), the buttons
     * on headphones, a car or a watch act there, whichever session the
     * system sends them to.
     */
    override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
        if (com.opentune.data.connect.Connect.controlling.value == null) return false
        val key = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        } ?: return false
        val act: (() -> Unit) = when (key.keyCode) {
            android.view.KeyEvent.KEYCODE_HEADSETHOOK, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { { com.opentune.data.connect.Connect.togglePlayPause() } }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> { { if (com.opentune.data.connect.Connect.controlling.value?.state?.meant != true) com.opentune.data.connect.Connect.togglePlayPause() } }
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { { if (com.opentune.data.connect.Connect.controlling.value?.state?.meant == true) com.opentune.data.connect.Connect.togglePlayPause() } }
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { { com.opentune.data.connect.Connect.skipNext() } }
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { { com.opentune.data.connect.Connect.skipPrevious() } }
            else -> return false
        }
        // Down acts once; up (and held repeats) are taken quietly.
        if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0) act()
        return true
    }

    /** The same for transport commands from other apps (Bluetooth, Android Auto); the app's own go through Connect already. */
    override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
        val remote = com.opentune.data.connect.Connect.controlling.value
        if (remote == null || controller.packageName == context.packageName) return SessionResult.RESULT_SUCCESS
        when (playerCommand) {
            Player.COMMAND_PLAY_PAUSE -> com.opentune.data.connect.Connect.togglePlayPause()
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> com.opentune.data.connect.Connect.skipNext()
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> com.opentune.data.connect.Connect.skipPrevious()
            else -> return SessionResult.RESULT_SUCCESS
        }
        return SessionError.INFO_CANCELLED
    }

    /** Every controller (notification, Android Auto, Bluetooth) also gets Like and Shuffle. */
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            .add(LIKE_COMMAND)
            .add(SHUFFLE_COMMAND)
            .build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(commands)
            .setMediaButtonPreferences(mediaButtons())
            .build()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val player = session.player
        when (customCommand.customAction) {
            ACTION_LIKE -> player.currentMediaItem?.toSong()?.let { song ->
                LibraryStore.setLiked(song, !LibraryStore.isLiked(song.videoId))
            }
            ACTION_SHUFFLE -> UpcomingShuffle.toggle(player)
            else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
        refreshButtons()
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /**
     * "Resume" from the system's media controls or a Bluetooth play button
     * when the app isn't running: the queue saved last time, where it was.
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val saved = QueueStore.load()
            ?: return Futures.immediateFailedFuture(UnsupportedOperationException("Nothing to resume"))
        val items = saved.songs.map { it.toSong().toMediaItem() }
        if (items.isEmpty()) return Futures.immediateFailedFuture(UnsupportedOperationException("Nothing to resume"))
        return Futures.immediateFuture(
            MediaSession.MediaItemsWithStartPosition(items, saved.index.coerceIn(items.indices), saved.positionMs.coerceAtLeast(0)),
        )
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
        mediaItems.map(car::toQueueItem).toMutableList(),
    )

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
        car.resolve(mediaItems, startIndex, startPositionMs)
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
        LibraryResult.ofItem(car.root(), LibraryParams.Builder().setExtras(car.rootExtras()).build()),
    )

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
        car.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
    )

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        try {
            LibraryResult.ofItemList(car.children(parentId, browser).page(page, pageSize), params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't list $parentId for ${browser.packageName}", e)
            LibraryResult.ofError(SessionError.ERROR_IO)
        }
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> = scope.future {
        val count = runCatching { car.search(query, browser).also { searchResults[query] = it }.size }
            .onFailure { Log.w(TAG, "Search failed for ${browser.packageName}", it) }
            .getOrDefault(0)
        session.notifySearchResultChanged(browser, query, count, params)
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val items = searchResults[query] ?: runCatching { car.search(query, browser) }.getOrDefault(emptyList())
        LibraryResult.ofItemList(items.page(page, pageSize), params)
    }

    /** Whether the media buttons last showed shuffle on. */
    var shuffleShown = false
        private set

    /** Like (heart) and Shuffle, as the notification and Android Auto show them now. */
    fun mediaButtons(): List<CommandButton> {
        val player = player()
        val liked = player?.currentMediaItem?.mediaId?.let(LibraryStore::isLiked) == true
        val shuffle = player != null && UpcomingShuffle.isOn(player)
        shuffleShown = shuffle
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

    /** The last browser search's results, between onSearch and onGetSearchResult. */
    private val searchResults = object : LinkedHashMap<String, List<MediaItem>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MediaItem>>?) = size > 4
    }

    private fun List<MediaItem>.page(page: Int, pageSize: Int): List<MediaItem> =
        if (pageSize <= 0 || pageSize == Int.MAX_VALUE) this else drop(page * pageSize).take(pageSize)

    private companion object {
        const val TAG = "PlaybackService"
    }
}
