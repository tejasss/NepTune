package com.opentune.playback

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.DebugLog as Log
import com.opentune.data.lossless.ExternalStreams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Moves the playing song from one stream to another without it being heard: the new one is
 * loaded on a second player first, and takes over in step or through a short dip. On the main
 * thread, like the player.
 */
@OptIn(UnstableApi::class)
internal class StreamSwap(
    private val scope: CoroutineScope,
    private val loudness: Loudness,
    private val choices: StartupChoices,
    /** Whether a crossfade has the sound now; a swap keeps out of its way. */
    private val blending: () -> Boolean,
    /** Told which stream a song leaves, to go back to if the new one fails. */
    private val leaving: (mediaId: String, uri: Uri) -> Unit,
    private val updateStats: () -> Unit,
) {
    /** The song being swapped onto its better stream; its transition isn't a new listen. */
    var swappingTo: String? = null

    /** Why the last stream [prebuffer] or the bridge tried didn't load. */
    var loadFailure: String? = null
        private set

    /** Whether a song is being moved from one stream to another now. */
    val swapping get() = swapRamping || swappingTo != null

    /** What went wrong on [p], which was asked to load from [from]: an error, or how little arrived in time. */
    private fun whyNotLoaded(p: ExoPlayer, from: Long): String {
        val error = p.playerError
        if (error != null) {
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) return com.opentune.i18n.Tr.f("its server answered HTTP {0}", cause.responseCode)
                cause = cause.cause
            }
            return com.opentune.i18n.Tr.f("playback error ({0})", error.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' '))
        }
        if (p.playbackState == Player.STATE_ENDED) return "its stream ended as soon as it started"
        val got = (p.bufferedPosition - from).coerceAtLeast(0L) / 1000
        return com.opentune.i18n.Tr.f("only {0}s of audio arrived in {1}s", got, AUDITION_TIMEOUT_MS / 1000)
    }

    /** Builds the silent player [prebuffer] loads an upgrade with; set once the service has its sources. */
    var auditionPlayer: (() -> ExoPlayer)? = null

    /**
     * Loads [item] on a silent player from a little ahead of where [main] is,
     * until enough past [main]'s position is fetched to cover the swap, so the
     * swapped-in stream plays from the cache rather than the network. False
     * when the stream fails, ends, or doesn't fill in time: then there's no swap.
     */
    private suspend fun prebuffer(main: ExoPlayer, item: MediaItem, superseded: () -> Boolean): Boolean {
        val make = auditionPlayer ?: return true
        val audition = make()
        loadFailure = null
        val from = main.currentPosition + AUDITION_LEAD_MS
        return try {
            audition.setMediaItem(item)
            audition.seekTo(from)
            audition.prepare()
            val result = kotlinx.coroutines.withTimeoutOrNull(AUDITION_TIMEOUT_MS) {
                awaitUpgradeBuffer(
                    superseded = superseded,
                    invalid = { audition.playerError != null || audition.playbackState == Player.STATE_ENDED || main.currentMediaItem?.mediaId != item.mediaId },
                    ready = {
                        val covered = audition.bufferedPosition >= main.currentPosition + AUDITION_AHEAD_MS ||
                                (audition.duration > 0 && audition.bufferedPosition >= audition.duration - 500)
                        audition.playbackState == Player.STATE_READY && covered
                    },
                )
            }
            (result == UpgradeBufferResult.READY).also {
                if (!it && result != UpgradeBufferResult.SUPERSEDED && main.currentMediaItem?.mediaId == item.mediaId) loadFailure = whyNotLoaded(audition, from)
            }
        } finally {
            audition.release()
            // Let the cache's lock on what it wrote go before the main player reads it.
            delay(250)
        }
    }

    /** Moves [player]'s volume to [to] over [ms], in small steps. */
    private suspend fun rampVolume(player: ExoPlayer, to: Float, ms: Long) {
        val from = player.volume
        val steps = 8
        for (i in 1..steps) {
            player.volume = from + (to - from) * i / steps
            delay(ms / steps)
        }
    }

    /** What [uri] plays, for the log: the external source's label, or YouTube's better stream. */
    private fun streamName(id: String, uri: Uri): String =
        externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it)?.label } ?: "YouTube's better stream"

    /** Moves [player]'s song [id] onto [uri] where it stands, unheard; whether it did. */
    suspend fun switchStream(player: ExoPlayer, id: String, uri: Uri, superseded: () -> Boolean): Boolean {
        Log.d(TAG, "Switching $id to ${streamName(id, uri)}${if (player.isPlaying) "" else " (not playing yet, so without the bridge)"}")
        val index = player.currentMediaItemIndex
        val item = player.currentMediaItem?.takeIf { it.mediaId == id } ?: return false
        item.localConfiguration?.uri?.let(choices::selectedUri)?.let { leaving(id, it) }
        val next = item.buildUpon().setUri(uri).setMimeType(externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it)?.mimeType }).build()
        loadFailure = null
        // The spinner holds off while the stream switches (see PlayerConnection.refreshLoading).
        PlaybackRequests.switchingStream = true
        return try {
            performUpgradeHandoff(
                bridge = {
                    if (player.isPlaying && !BitPerfectUsb.active) bridgedSwap(player, index, id, next, superseded)
                    else UpgradeBridgeResult.UNAVAILABLE
                },
                stillCurrent = {
                    !superseded() && player.currentMediaItemIndex == index && player.currentMediaItem?.mediaId == id &&
                            player.currentMediaItem?.localConfiguration?.uri == item.localConfiguration?.uri && !blending()
                },
                prebuffer = { prebuffer(player, next, superseded) },
                replace = { replaceUpgrade(player, index, id, next) },
            )
        } finally {
            PlaybackRequests.switchingStream = false
            PlaybackRequests.switchEndedAt = SystemClock.elapsedRealtime()
        }
    }

    private suspend fun replaceUpgrade(player: ExoPlayer, index: Int, id: String, next: MediaItem): Boolean {
        val original = player.currentMediaItem ?: return false
        // The queue may have moved on, or a blend begun, while it loaded.
        if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id || blending()) return false
        val smooth = player.isPlaying && !BitPerfectUsb.active
        // Outside a blend (ruled out above) the main player plays at full level.
        val level = 1f
        swapRamping = smooth
        try {
            if (smooth) rampVolume(player, 0f, SWAP_DIP_MS)
            val position = player.currentPosition
            // Through the switch the song is silent but carries on; the lyrics carry on with it.
            if (smooth) {
                val at = SystemClock.elapsedRealtime()
                PlaybackRequests.soundingPosition = { position + (SystemClock.elapsedRealtime() - at) }
            }
            swappingTo = id
            // If the player updates the item in place there's no transition to clear this.
            scope.launch { delay(2_000); if (swappingTo == id) swappingTo = null }
            player.replaceMediaItem(index, next)
            loudness.applyGain()
            if (player.currentMediaItemIndex != index || player.currentPosition < position - 1_000) player.seekTo(index, position)
            if (!awaitUpgradeReady(player, next)) {
                restoreFailedUpgrade(player, index, original, next, position)
                return false
            }
            PlaybackRequests.soundingPosition = null
            if (smooth) rampVolume(player, level, SWAP_RISE_MS)
            // Only now does the label say the better quality: it's what's heard.
            updateStats()
            Log.d(TAG, "Swapped $id to ${streamName(id, next.localConfiguration!!.uri)} at ${position}ms")
            return true
        } finally {
            PlaybackRequests.soundingPosition = null
            swapRamping = false
            // Cancelled or failed between the dip and the rise: never leave the music silent.
            if (smooth && !blending() && player.volume < level) player.volume = level
        }
    }

    /** Do not report a queue URI change as success before the new stream is decoding. */
    private suspend fun awaitUpgradeReady(player: ExoPlayer, next: MediaItem): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(BRIDGE_CATCH_UP_MS) {
            val uri = next.localConfiguration?.uri
            val lossless = uri?.let(::externalStreamKeyOf)?.let { ExternalStreams.get(next.mediaId, it)?.lossless } == true
            while (true) {
                if (player.currentMediaItem?.mediaId != next.mediaId ||
                    player.currentMediaItem?.localConfiguration?.uri != uri || player.playerError != null ||
                    player.playbackState == Player.STATE_ENDED) return@withTimeoutOrNull false
                if (player.playbackState == Player.STATE_READY) {
                    val codec = player.audioFormat?.sampleMimeType
                    if (upgradeFormatReady(lossless, codec)) return@withTimeoutOrNull true
                }
                delay(30)
            }
            @Suppress("UNREACHABLE_CODE") false
        } == true

    private fun restoreFailedUpgrade(player: ExoPlayer, index: Int, original: MediaItem, attempted: MediaItem, position: Long) {
        loadFailure = "the main player did not start decoding the requested stream"
        // Never overwrite a user skip or the error listener's newer fallback.
        if (player.currentMediaItemIndex == index && player.currentMediaItem?.mediaId == original.mediaId &&
            player.currentMediaItem?.localConfiguration?.uri == attempted.localConfiguration?.uri) {
            swappingTo = original.mediaId
            scope.launch { delay(2_000); if (swappingTo == original.mediaId) swappingTo = null }
            player.replaceMediaItem(index, original)
            player.seekTo(index, position)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
        }
        updateStats()
    }

    /** True while a swap has the volume dipped, so nothing else puts it back mid-ramp. */
    var swapRamping = false
        private set

    /**
     * The swap with nothing to hear: a second player (the "bridge") loads the
     * better stream ahead, starts it silently in step with the song, and takes
     * the sound over in a short crossfade. The main player changes streams
     * while silent, catches up with the bridge, and takes the sound back the
     * same way. Its rebuffering after the change happens while the bridge is
     * the one sounding, so no gap or dip reaches the ears.
     *
     * A loaded stream that cannot align is reused by the plain replacement.
     * A failed load moves to the next verified candidate instead of loading the same file twice.
     */
    private suspend fun bridgedSwap(player: ExoPlayer, index: Int, id: String, next: MediaItem, superseded: () -> Boolean): UpgradeBridgeResult {
        val make = auditionPlayer ?: return UpgradeBridgeResult.UNAVAILABLE
        val original = player.currentMediaItem?.takeIf { it.mediaId == id } ?: return UpgradeBridgeResult.ABORTED
        val bridge = make()
        swapRamping = true
        var handedOver = false
        try {
            if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) bridge.setAudioSessionId(player.audioSessionId)
            bridge.playbackParameters = player.playbackParameters
            bridge.setMediaItem(next)
            val from = player.currentPosition + AUDITION_LEAD_MS
            bridge.seekTo(from)
            bridge.prepare()
            val prepared = kotlinx.coroutines.withTimeoutOrNull(AUDITION_TIMEOUT_MS) {
                awaitUpgradeBuffer(
                    superseded = superseded,
                    invalid = { bridge.playerError != null || bridge.playbackState == Player.STATE_ENDED || player.currentMediaItem?.mediaId != id },
                    ready = {
                        val covered = bridge.bufferedPosition >= player.currentPosition + AUDITION_AHEAD_MS ||
                                (bridge.duration > 0 && bridge.bufferedPosition >= bridge.duration - 500)
                        bridge.playbackState == Player.STATE_READY && covered
                    },
                )
            }
            if (prepared == UpgradeBufferResult.SUPERSEDED || superseded()) return UpgradeBridgeResult.ABORTED
            val loaded = prepared == UpgradeBufferResult.READY
            if (!loaded) {
                if (player.currentMediaItem?.mediaId == id) loadFailure = whyNotLoaded(bridge, from)
                Log.w(TAG, "The better stream for $id didn't load ($loadFailure); trying another verified source")
                return UpgradeBridgeResult.ABORTED
            }
            // The queue may have moved on or a blend begun while it loaded.
            if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id || blending()) return UpgradeBridgeResult.ABORTED
            // Paused while it loaded: the plain swap needs no bridge.
            if (!player.isPlaying) return UpgradeBridgeResult.READY_FOR_REPLACEMENT

            // 1. The bridge plays, silent, in step with the song as it is heard now.
            bridge.volume = 0f
            bridge.playWhenReady = true
            val alignment = lineUp(follower = bridge, leader = player)
            if (superseded()) return UpgradeBridgeResult.ABORTED
            if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id ||
                player.currentMediaItem?.localConfiguration?.uri != original.localConfiguration?.uri || blending()
            ) return UpgradeBridgeResult.ABORTED
            if (!player.isPlaying) return UpgradeBridgeResult.READY_FOR_REPLACEMENT
            if (alignment == UpgradeAlignment.SEEK) {
                Log.w(TAG, "Couldn't line the better stream for $id up with the song; trying the plain swap")
                return UpgradeBridgeResult.READY_FOR_REPLACEMENT
            }
            // 2. The sound moves onto it. From here the bridge is what's heard, so it's
            // also where the lyrics and seek bar read the song's position.
            PlaybackRequests.soundingPosition = { bridge.currentPosition }
            if (alignment == UpgradeAlignment.BLEND) crossfadeVolumes(from = player, to = bridge, BRIDGE_FADE_MS)
            else {
                rampVolume(player, 0f, BRIDGE_CUT_MS)
                rampVolume(bridge, 1f, BRIDGE_CUT_MS)
            }
            handedOver = true

            // 3. Silent now, the main player changes streams and catches up with the bridge.
            swappingTo = id
            scope.launch { delay(4_000); if (swappingTo == id) swappingTo = null }
            player.replaceMediaItem(index, next)
            loudness.applyGain()
            player.seekTo(index, bridge.currentPosition + BRIDGE_SEEK_LEAD_MS)
            if (!awaitUpgradeReady(player, next)) {
                restoreFailedUpgrade(player, index, original, next, bridge.currentPosition)
                return UpgradeBridgeResult.ABORTED
            }
            // Lined up within a few milliseconds, or the two would be heard as an echo.
            val aligned = lineUp(follower = player, leader = bridge) == UpgradeAlignment.BLEND
            if (!awaitUpgradeReady(player, next)) {
                restoreFailedUpgrade(player, index, original, next, bridge.currentPosition)
                return UpgradeBridgeResult.ABORTED
            }

            // 4. The sound comes back to the main player, now on the better stream: blended
            // when the two play the same moment, otherwise one out before the other comes
            // in, so two copies of the song are never heard at once out of step.
            if (aligned) crossfadeVolumes(from = bridge, to = player, BRIDGE_FADE_MS)
            else {
                Log.w(TAG, "Main player for $id didn't line up with the bridge; handing back without a blend")
                rampVolume(bridge, 0f, BRIDGE_CUT_MS)
                rampVolume(player, 1f, BRIDGE_CUT_MS)
            }
            PlaybackRequests.soundingPosition = null
            handedOver = false
            updateStats()
            Log.d(TAG, "Swapped $id to ${next.localConfiguration?.uri?.let { streamName(id, it) }} at ${player.currentPosition}ms, bridged")
            return UpgradeBridgeResult.COMPLETED
        } finally {
            PlaybackRequests.soundingPosition = null
            swapRamping = false
            bridge.release()
            // However it ended, the main player sounds at full level again.
            if (!blending() && player.volume < 1f) player.volume = 1f
            if (handedOver) Log.w(TAG, "Bridge for $id ended early; the main player took the sound back")
        }
    }

    /** Small offsets take a short fade immediately; only a large offset needs another seek. */
    private suspend fun lineUp(follower: ExoPlayer, leader: ExoPlayer): UpgradeAlignment = boundedUpgradeAlignment {
        var lead = BRIDGE_SEEK_LEAD_MS
        repeat(BRIDGE_ALIGN_TRIES) {
            if (!settledPlaying(follower)) return@boundedUpgradeAlignment UpgradeAlignment.SEEK
            val drift = follower.currentPosition - leader.currentPosition
            val alignment = upgradeAlignment(drift)
            if (alignment != UpgradeAlignment.SEEK) return@boundedUpgradeAlignment alignment
            lead = (lead - drift).coerceIn(0L, 2_000L)
            follower.seekTo(leader.currentPosition + lead)
        }
        if (settledPlaying(follower)) upgradeAlignment(follower.currentPosition - leader.currentPosition)
        else UpgradeAlignment.SEEK
    }

    /** Waits for [p] to be playing from a buffer, then a moment more for its position to settle. */
    private suspend fun settledPlaying(p: ExoPlayer): Boolean {
        val ok = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            while (p.playbackState != Player.STATE_READY || !p.isPlaying) delay(15)
            true
        } == true
        if (ok) delay(BRIDGE_SETTLE_MS)
        return ok
    }

    /** Equal-power fade from [from] to [to] over [ms]: the level stays even through it. */
    private suspend fun crossfadeVolumes(from: ExoPlayer, to: ExoPlayer, ms: Long) {
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val p = ((SystemClock.elapsedRealtime() - start).toFloat() / ms).coerceIn(0f, 1f)
            from.volume = kotlin.math.cos(p * Math.PI / 2).toFloat()
            to.volume = kotlin.math.sin(p * Math.PI / 2).toFloat()
            if (p >= 1f) break
            delay(10)
        }
    }

    companion object {
        private const val TAG = "PlaybackService"
        /** An upgrade is fetched this far past the playing position before it's swapped in. */
        const val AUDITION_AHEAD_MS = 2_000L
        /** It starts loading a little ahead, for the time the loading itself takes. */
        private const val AUDITION_LEAD_MS = 1_500L
        private const val AUDITION_TIMEOUT_MS = 12_000L
        /** Each crossfade between the main player and the bridge. */
        private const val BRIDGE_FADE_MS = 160L
        /** Each half of a hand-back without a blend: one player out, then the other in. */
        private const val BRIDGE_CUT_MS = 70L
        /** Bound attempts before using the already buffered stream with a short fade. */
        private const val BRIDGE_ALIGN_TRIES = 2
        /** A first guess at how long a seek takes to sound, landed ahead by. */
        private const val BRIDGE_SEEK_LEAD_MS = 120L
        private const val BRIDGE_SETTLE_MS = 120L
        /** How long the bridge carries the song while the main player loads the new stream. */
        private const val BRIDGE_CATCH_UP_MS = 8_000L
        /** The volume dip around a swap: quickly down, gently back. */
        private const val SWAP_DIP_MS = 120L
        private const val SWAP_RISE_MS = 260L
    }
}
