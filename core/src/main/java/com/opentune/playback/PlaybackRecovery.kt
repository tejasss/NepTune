package com.opentune.playback

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.DebugLog as Log
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What happens when a song stops: a stream that stalls or fails gives way to one that plays, a
 * lost connection is waited out, and a song that can't play at all is passed over. On the main
 * thread, like the player.
 */
@OptIn(UnstableApi::class)
internal class PlaybackRecovery(
    private val context: Context,
    private val scope: CoroutineScope,
    private val player: () -> ExoPlayer?,
    private val loudness: Loudness,
    private val host: Host,
) {
    /** What the choice of stream, music videos and calls have to do with it, which the service keeps. */
    interface Host {
        /** The stream an item's address stands for, once one has been chosen for it. */
        fun selectedUri(uri: Uri): Uri
        /** [mediaId]'s item is about to be replaced by itself on another stream: not a new listen. */
        fun swapping(mediaId: String)
        fun updateStats()
        val upgrading: Boolean
        fun upgradeQuietly()
        /** The song stays on Auto for its video for the session. */
        fun videoOnAuto(mediaId: String)
        /** Out of video mode; the address its sound plays from. */
        fun leaveVideo(mediaId: String): Uri
        /** Whether the failure was the sound output's, and has been seen to. */
        fun keepThroughOutputFailure(player: ExoPlayer, error: PlaybackException): Boolean
        /** The song has played long enough to count as working. */
        fun playedWell()
    }

    /** The item a failed load was last retried for. See [recover]. */
    private var retriedMediaId: String? = null

    private var stallJob: Job? = null

    /**
     * A better stream that stops to buffer mid-song and doesn't come back
     * within [STALL_FALLBACK_MS] goes back to the stream the song started on,
     * from where it stopped, the way a failed one does: a hi-res file over a
     * weak connection shouldn't leave the music standing still.
     */
    fun watchStall(state: Int) {
        stallJob?.cancel()
        if (state != Player.STATE_BUFFERING) return
        val player = player() ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        if (!isUpgradedUri(uri) && externalStreamKeyOf(uri) == null) return
        // Only mid-song: the start and a seek buffer by design.
        if (player.currentPosition < STALL_MIN_POSITION_MS) return
        val at = player.currentPosition
        stallJob = scope.launch {
            delay(STALL_FALLBACK_MS)
            if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@launch
            if (player.currentMediaItem?.localConfiguration?.uri != uri || kotlin.math.abs(player.currentPosition - at) > 1_000) return@launch
            Log.w(TAG, "Better stream for ${item.mediaId} stalled for ${STALL_FALLBACK_MS}ms at ${at}ms; back to the one before it")
            StreamResolver.dropUpgrade(item.mediaId)
            val stalled = host.selectedUri(uri)
            externalStreamKeyOf(stalled)?.let { ExternalStreams.failed(item.mediaId, it) }
            val index = player.currentMediaItemIndex
            host.swapping(item.mediaId)
            player.replaceMediaItem(index, item.buildUpon().setUri(fallbackUri(item.mediaId, stalled)).setMimeType(null).build())
            host.updateStats()
            loudness.applyGain()
            player.seekTo(index, at)
            player.prepare()
            PlaybackRequests.report("The better stream kept stopping, so this song went back to the one before it")
            upgradeAgainSoon(item.mediaId)
        }
    }

    private var videoStallJob: Job? = null

    /**
     * A music video that stops to buffer mid-song and doesn't come back
     * within [VIDEO_STALL_MS] steps its picture down a rung, from where it
     * stopped: the resolver forgets the stalled stream and picks a lighter
     * one (see [StreamResolver.stepDownVideo]), and the item is rebuilt on
     * it, the way a stalled better stream falls back. At most
     * [MAX_VIDEO_STEPS] a song — a connection that can't hold the lightest
     * useful picture won't be fixed by another swap.
     */
    fun watchVideoStall(state: Int) {
        videoStallJob?.cancel()
        if (state != Player.STATE_BUFFERING) return
        val player = player() ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        // Once prepared, the item reads as its picture side (the merged source's lead).
        if (!isVideoUri(uri) && !isVideoOnlyUri(uri)) return
        if (videoStepOf(uri) >= MAX_VIDEO_STEPS) return
        // A size the listener chose is kept, stalls and all, as YouTube keeps it; Auto is what steps.
        if (videoHeightOf(uri) > 0) return
        // Only mid-song: the start and a seek buffer by design.
        if (player.currentPosition < STALL_MIN_POSITION_MS) return
        val at = player.currentPosition
        videoStallJob = scope.launch {
            delay(VIDEO_STALL_MS)
            if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@launch
            if (player.currentMediaItem?.localConfiguration?.uri != uri || kotlin.math.abs(player.currentPosition - at) > 1_000) return@launch
            if (!StreamResolver.stepDownVideo(item.mediaId)) return@launch
            Log.w(TAG, "Music video for ${item.mediaId} stalled for ${VIDEO_STALL_MS}ms at ${at}ms; stepping its picture down")
            val index = player.currentMediaItemIndex
            host.swapping(item.mediaId)
            player.replaceMediaItem(index, item.buildUpon().setUri(videoStreamUri(item.mediaId, videoStepOf(uri) + 1)).build())
            host.updateStats()
            loudness.applyGain()
            player.seekTo(index, at)
            player.prepare()
            PlaybackRequests.report("The video kept stopping, so its quality stepped down to match the connection")
        }
    }

    /** The stream the song last switched from, to go back to if the new one fails. */
    private var beforeSwap: Pair<String, Uri>? = null

    /** [mediaId] is about to leave the stream at [uri] for another. */
    fun leaving(mediaId: String, uri: Uri) {
        beforeSwap = mediaId to uri
    }

    /**
     * Where [mediaId] goes when its better stream [failed] or stalled: back to the stream it
     * played before the switch (a lower FLAC, or JioSaavn), else JioSaavn while it has the
     * song, and YouTube's own only when there's neither. It went straight to YouTube when
     * JioSaavn's link was more than a few minutes old.
     */
    private fun fallbackUri(mediaId: String, failed: Uri?): Uri {
        beforeSwap?.takeIf { it.first == mediaId }?.second?.takeIf { it != failed }
            ?.let(::externalStreamKeyOf)?.takeIf { ExternalStreams.get(mediaId, it) != null }
            ?.let { return externalStreamUri(mediaId, it) }
        ExternalStreams.saavnFor(mediaId)?.let { return externalStreamUri(mediaId, it.key) }
        return youtubeFallbackUri(mediaId)
    }

    /**
     * After a fallback, the upgrade runs again once the song is sounding: the file that
     * failed is off the list, so the next verified one is tried, rather than the song
     * staying on the fallback to its end.
     */
    private fun upgradeAgainSoon(mediaId: String) {
        // A few tries a song: a link that keeps failing on a weak signal otherwise went round
        // fetch, fall back and fetch again for as long as the song played.
        val tries = if (againSoon.first == mediaId) againSoon.second + 1 else 1
        againSoon = mediaId to tries
        if (tries > AGAIN_SOON_TRIES) { Log.i(TAG, "Not upgrading $mediaId again: it fell back $AGAIN_SOON_TRIES times"); return }
        scope.launch {
            delay(FALLBACK_RETRY_MS * (1L shl (tries - 1)))
            val player = player() ?: return@launch
            if (player.currentMediaItem?.mediaId == mediaId && !host.upgrading) host.upgradeQuietly()
        }
    }

    private var againSoon: Pair<String, Int> = "" to 0

    private var offlineRecovery: Job? = null

    /** The song whose stream last lost its connection, and how many times in a row. */
    private var networkTries: Pair<String, Int> = "" to 0

    /**
     * What to do when the current track fails:
     *  - the sound output failing, as a call taking it does, isn't the track's
     *    fault: it's kept where it is (see [Host.keepThroughOutputFailure]);
     *  - an upgraded stream goes back to the stream the track started on, at
     *    the same place, rather than costing the track;
     *  - anything that may pass is retried once;
     *  - then the track is skipped, but only up to [MAX_FAILED_IN_ROW] tracks
     *    in a row. Past that, every stream is failing for the same reason
     *    (network, a YouTube change), and skipping on would only run through
     *    the queue and autoplay without a sound. Playback stops on the error
     *    instead, so it's shown, and play tries again.
     */
    fun recover(error: PlaybackException) {
        val player = player() ?: return
        val item = player.currentMediaItem ?: return
        if (host.keepThroughOutputFailure(player, error)) return
        val mediaId = item.mediaId
        val uri = item.localConfiguration?.uri?.let(host::selectedUri)
        if (uri?.scheme == "file" && error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
            com.opentune.data.isYouTubeId(mediaId) && com.opentune.data.download.Downloads.entryNow(mediaId) == null) {
            // The user removed an offline copy after it was queued. Stream it
            // without recreating the download they deliberately removed.
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.replaceMediaItem(index, item.buildUpon().setUri(streamUri(mediaId, upgraded = false)).setMimeType(null).build())
            player.seekTo(index, position)
            player.prepare()
            return
        }
        if (uri?.scheme == "file" &&
            error.errorCode in setOf(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED) &&
            com.opentune.data.download.Downloads.entryNow(mediaId)?.path == uri.path) {
            // Old versions could mark a bad ranged response as complete. Repair it
            // and let playback use the network instead of retrying the same file.
            com.opentune.data.download.Downloads.markBroken(mediaId)
            com.opentune.data.download.Downloads.enqueue(context, item.toSong())
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.replaceMediaItem(index, item.buildUpon().setUri(streamUri(mediaId, upgraded = false)).setMimeType(null).build())
            player.seekTo(index, position)
            player.prepare()
            return
        }
        // A downloaded song that couldn't stream (no internet, or the connection dropped)
        // plays on from its file.
        val file = if (uri?.scheme != "file") com.opentune.data.download.Downloads.fileFor(mediaId) else null
        if (file != null && (error.errorCode in IO_ERRORS || !AppSettings.isOnline())) {
            Log.w(TAG, "Stream for $mediaId failed (${error.errorCodeName}); playing its download")
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.replaceMediaItem(index, item.buildUpon().setUri(Uri.fromFile(file)).setMimeType(null).build())
            host.updateStats()
            loudness.applyGain()
            player.seekTo(index, position)
            player.prepare()
            return
        }
        // Loss of connectivity is not evidence that this recording or source is bad: a
        // lossless stream that lost its connection is not marked failed or swapped for a
        // lesser one. Keep the queue, source and position; resume only if the listener still
        // wants play. The error can come before Android notices the network is gone, so one
        // that reads as a dropped connection counts too, for a few tries on the same song.
        val dropped = NetworkFailure.of(error) && networkTries.let { (id, n) -> id != mediaId || n < MAX_NETWORK_TRIES }
        if (error.errorCode in IO_ERRORS && (!AppSettings.isOnline() || dropped)) {
            networkTries = mediaId to (if (networkTries.first == mediaId) networkTries.second + 1 else 1)
            offlineRecovery?.cancel()
            offlineRecovery = scope.launch {
                while (player.currentMediaItem?.mediaId == mediaId && player.playWhenReady) {
                    delay(2_000)
                    if (AppSettings.isOnline()) {
                        if (player.currentMediaItem?.mediaId == mediaId && player.playWhenReady && player.playerError != null) player.prepare()
                        break
                    }
                }
            }
            return
        }
        val raw = item.localConfiguration?.uri
        val chosenHeight = raw?.let(::videoHeightOf) ?: 0
        if (raw != null && chosenHeight > 0 && (isVideoUri(raw) || isVideoOnlyUri(raw))) {
            // A size the listener chose wouldn't play (this phone couldn't decode it after all,
            // or its link was refused): the video goes on at Auto, where it stands, and stays on
            // Auto for the session. If Auto fails too, the branch below takes it back to the song.
            Log.w(TAG, "Music video for $mediaId failed at ${chosenHeight}p (${error.errorCodeName}); trying Auto")
            host.videoOnAuto(mediaId)
            StreamResolver.forgetVideo(mediaId)
            val cache = AudioCache.get(context)
            scope.launch(Dispatchers.IO) { runCatching { cacheKeyOf(videoOnlyUri(mediaId, height = chosenHeight))?.let(cache::removeResource) } }
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            host.swapping(mediaId)
            player.replaceMediaItem(index, item.buildUpon().setUri(videoStreamUri(mediaId)).setMimeType(null).build())
            player.seekTo(index, position)
            player.prepare()
            PlaybackRequests.report(com.opentune.i18n.Tr.f("The video couldn't play at {0}, so it's back on Auto", "${chosenHeight}p"))
            return
        }
        if (raw != null && (isVideoUri(raw) || isVideoOnlyUri(raw))) {
            // The music video wouldn't play (no stream unlocked, the link was refused, or
            // this phone can't decode it). The song itself is fine: back to its audio at the
            // same place, out of video mode, rather than the retry and skip below, which
            // took the listener to the next song for tapping Video. The held picture is
            // forgotten, so the next tap resolves afresh.
            Log.w(TAG, "Music video for $mediaId failed (${error.errorCodeName}); back to the song")
            StreamResolver.forgetVideo(mediaId)
            // The video's cache key doesn't say which format filled it: a half-cached
            // picture from one format, finished from another, never parses. Cleared, so
            // the next try starts clean.
            val cache = AudioCache.get(context)
            scope.launch(Dispatchers.IO) {
                (0..MAX_VIDEO_STEPS).forEach { step ->
                    runCatching { cacheKeyOf(videoOnlyUri(mediaId, step))?.let(cache::removeResource) }
                }
            }
            val back = host.leaveVideo(mediaId)
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            host.swapping(mediaId)
            player.replaceMediaItem(index, item.buildUpon().setUri(back).setMimeType(null).build())
            host.updateStats()
            loudness.applyGain()
            player.seekTo(index, position)
            player.prepare()
            return
        }
        if (uri != null && (isUpgradedUri(uri) || externalStreamKeyOf(uri) != null)) {
            Log.w(TAG, "Upgraded stream for $mediaId failed (${error.errorCodeName}); back to the one before it")
            StreamResolver.dropUpgrade(mediaId)
            externalStreamKeyOf(uri)?.let { ExternalStreams.failed(mediaId, it) }
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            host.swapping(mediaId)
            player.replaceMediaItem(index, item.buildUpon().setUri(fallbackUri(mediaId, uri)).setMimeType(null).build())
            host.updateStats()
            loudness.applyGain()
            player.seekTo(index, position)
            player.prepare()
            upgradeAgainSoon(mediaId)
            return
        }
        val permanent = generateSequence<Throwable>(error) { it.cause }
            .any { it is StreamResolver.PermanentlyUnplayableException }

        if (!permanent && retriedMediaId != mediaId) {
            Log.w(TAG, "Retrying $mediaId after ${error.errorCodeName}")
            retriedMediaId = mediaId
            player.prepare()
            return
        }
        failedInRow++
        if (failedInRow >= MAX_FAILED_IN_ROW) {
            Log.w(TAG, "$failedInRow tracks in a row failed (last: $mediaId, ${error.errorCodeName}); stopping")
            failedInRow = 0
            return
        }
        if (player.hasNextMediaItem()) {
            Log.w(TAG, "Skipping $mediaId after ${error.errorCodeName}")
            player.seekToNextMediaItem()
            player.prepare()
        }
    }

    /** Tracks in a row that failed and were skipped; see [recover]. */
    private var failedInRow = 0
    private var playedCheck: Job? = null

    /**
     * A track counts as working once it has really played for a while, not
     * when it first reports ready: a stream refused a few seconds in is
     * ready first and fails after. Until then its retry stays spent and
     * the failures in a row stand.
     */
    fun watchPlayed(player: Player, playing: Boolean) {
        playedCheck?.cancel()
        if (!playing) return
        val id = player.currentMediaItem?.mediaId ?: return
        playedCheck = scope.launch {
            delay(PLAYED_OK_MS)
            if (player.isPlaying && player.currentMediaItem?.mediaId == id) {
                failedInRow = 0
                retriedMediaId = null
                networkTries = "" to 0
                host.playedWell()
            }
        }
    }

    private companion object {
        const val TAG = "PlaybackService"
        /** Stuck buffering this long mid-song, a better stream gives way to the regular one. */
        const val STALL_FALLBACK_MS = 6_000L
        const val STALL_MIN_POSITION_MS = 3_000L
        /** Stuck buffering this long mid-song, a music video's picture steps down a rung. */
        const val VIDEO_STALL_MS = 6_000L
        /** How many times one song's picture may step down after stalls. */
        const val MAX_VIDEO_STEPS = 2
        /** After a fallback, how long the song sounds before the upgrade runs again. */
        const val FALLBACK_RETRY_MS = 3_000L
        /** Fallbacks a song may have before it stays on the stream that works. */
        const val AGAIN_SOON_TRIES = 3
        /** Network and input errors (Media3's 2000s): what a lost connection fails with. */
        val IO_ERRORS = 2000..2999
        /** Errors in a row on one song that read as a dropped connection, while Android says it's online, before they count as the source failing. */
        const val MAX_NETWORK_TRIES = 3
        /** Failed tracks in a row before playback stops on the error. */
        const val MAX_FAILED_IN_ROW = 3
        /** Playing this long means the track's stream really works. */
        const val PLAYED_OK_MS = 10_000L
    }
}
