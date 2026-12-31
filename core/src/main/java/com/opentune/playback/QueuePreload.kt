package com.opentune.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.DebugLog as Log
import com.opentune.data.history.History
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.isYouTubeId
import com.opentune.data.library.LibraryStore
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.lossless.SourceRegistry
import com.opentune.data.lossless.SourceTier
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Readies the songs coming up while one plays: their lossless and JioSaavn lookups, their
 * addresses, and how much of the next one is loaded. On the main thread, like the player,
 * apart from what's marked as read elsewhere.
 */
@OptIn(UnstableApi::class)
internal class QueuePreload(
    private val context: Context,
    private val scope: CoroutineScope,
    private val player: () -> ExoPlayer?,
    private val choices: StartupChoices,
    /** Whether a crossfade has the sound now: the next song is playing already. */
    private val blending: () -> Boolean,
) {
    /**
     * Readies the songs coming up while this one plays, with Preload upcoming songs on, so each
     * starts on the best found instead of on YouTube and switching mid-song: JioSaavn for the
     * next [PREFETCH_AHEAD], and for the nearest [PREFETCH_LOSSLESS_AHEAD] their FLAC as well,
     * found ahead and started on when the song is reached (ExoPlayer opens the next song early,
     * so its file may begin downloading before it plays; nothing further ahead is). With the
     * setting off, nothing is looked up or fetched for a song before it plays: the playing song
     * still moves onto its FLAC once it's sounding (see [QualityUpgrade]). Local, server and
     * downloaded songs are left alone.
     */
    fun prefetchAhead() {
        val player = player() ?: return
        val preload = AppSettings.playback.value.preloadUpcoming
        val upcoming = upcomingItems(player)
        val plan = planQueue(player, upcoming)
        val songs = upcoming.map { it.toSong() }
        val wanted = aheadPlanned(
            songs, preload,
            allowed = SourceRegistry.eligible().mapTo(HashSet()) { it.tier },
            at = plan.sources,
        ) { song ->
            val uri = upcoming.firstOrNull { it.mediaId == song.videoId }?.localConfiguration?.uri
            isYouTubeId(song.videoId) && !Podcasts.isEpisode(song.videoId) && uri?.scheme != "file"
        }
        losslessAhead = wanted.filter { it.lossless }.mapTo(HashSet()) { it.id }
        aheadLookups.update(wanted, keep = player.currentMediaItem?.mediaId)
        if (preload) PreloadPlanner.queueLyrics(songs.filterIndexed { i, s -> i in plan.lyrics && isYouTubeId(s.videoId) })
        PreloadPlanner.poke()
    }

    /** The songs after the one playing, as far as the queue's preload reaches; none with Preload upcoming songs off. */
    private fun upcomingItems(player: ExoPlayer): List<MediaItem> =
        if (!AppSettings.playback.value.preloadUpcoming) emptyList()
        else player.upcomingPlayOrder().drop(1).take(maxOf(PREFETCH_AHEAD, PREFETCH_LOSSLESS_AHEAD)).map { player.getMediaItemAt(it) }

    /** What's readied for the songs ahead now (see [planQueue]). */
    @Volatile private var queuePlan = QueuePlan.NONE

    /**
     * Works out what's readied for the songs ahead, by how likely each is to be heard
     * ([PlayChance]): their JioSaavn and FLAC lookups, their stream addresses, their lyrics, and
     * how much of the next song ExoPlayer loads. Its buffer is set here when it changes.
     */
    private fun planQueue(player: ExoPlayer, upcoming: List<MediaItem> = upcomingItems(player)): QueuePlan {
        val pb = AppSettings.playback.value
        val plan = if (!pb.preloadUpcoming) QueuePlan.NONE else {
            val liked = LibraryStore.liked.value
            val history = PreloadHistory.of(History.records.value, liked) { liked.mapTo(HashSet()) { it.videoId } }
            val chances = upcoming.mapIndexed { i, item ->
                val song = item.toSong()
                PlayChance.inQueue(i, item.queueTier, history.of(song.videoId, song.artist))
            }
            PreloadSteps.forQueue(chances, unmetered = unmeteredAndFree(), boost = pb.preloadBoostOnWifi).also { plan ->
                if (plan != queuePlan) com.opentune.data.DebugLog.d("Preload", "Queue ahead: chances " +
                        chances.joinToString(" ") { "%.2f".format(it) } + "; " + plan.sources.entries.joinToString(", ") { (tier, at) -> "$tier at ${at.sorted()}" } + ", " +
                        "addresses at ${plan.warm.sorted()}, lyrics at ${plan.lyrics.sorted()}, next song's buffer ${plan.nextBufferUs / 1_000_000} s")
            }
        }
        val bufferChanged = plan.nextBufferUs != queuePlan.nextBufferUs
        queuePlan = plan
        if (bufferChanged && plan.nextBufferUs > 0) player.preloadConfiguration = ExoPlayer.PreloadConfiguration(plan.nextBufferUs)
        return plan
    }

    /** The song cache the player reads through, for [preloadHost] to fetch the start of a song into. */
    var preloadCache: androidx.media3.datasource.cache.CacheDataSource.Factory? = null

    /** What [PreloadPlanner] needs of the player: whether the song playing needs the connection, and the song cache. */
    val preloadHost = object : PreloadPlanner.Host {
        override suspend fun holds(): Boolean = withContext(Dispatchers.Main) {
            val p = player() ?: return@withContext false
            val item = p.currentMediaItem ?: return@withContext false
            val token = item.localConfiguration?.uri?.let(::startupToken)
            val duration = p.duration
            PreloadGate.holds(
                choosing = token != null && choices.selected(token) == null,
                buffering = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady,
                playing = p.isPlaying,
                aheadMs = p.totalBufferedDuration,
                remainingMs = if (duration == C.TIME_UNSET) Long.MAX_VALUE else duration - p.currentPosition,
                slow = AppSettings.videoCeilingKbps() < PreloadGate.SLOW_KBPS * 7 / 10,
            )
        }

        override suspend fun playing(): Boolean = withContext(Dispatchers.Main) {
            player()?.let { it.isPlaying || it.playWhenReady } == true
        }

        override suspend fun queued(): Set<String> = withContext(Dispatchers.Main) {
            val p = player() ?: return@withContext emptySet()
            (0 until p.mediaItemCount).mapTo(HashSet()) { p.getMediaItemAt(it).mediaId }
        }

        override fun keptWhole(videoId: String): Boolean {
            val cache = preloadCache?.cache ?: return false
            return cacheKeyOf(streamUri(videoId, false))?.let { AudioCache.holdsWhole(cache, it) } == true
        }

        override suspend fun fetchStart(song: com.opentune.data.model.Song, bytes: Long): Long {
            val factory = preloadCache ?: return 0L
            val id = song.videoId
            // The source the song would start on (see StartupSelection): JioSaavn found for it, or YouTube.
            val saavn = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX || ExternalStreams.allowed(false)
            val rendition = if (saavn) ExternalStreams.cached(id)?.takeIf { !it.lossless && it.mimeType == null } else null
            val uri = rendition?.let { externalStreamUri(id, it.key) } ?: streamUri(id, false)
            val spec = androidx.media3.datasource.DataSpec.Builder().setUri(uri).setPosition(0).setLength(bytes).build()
            var got = 0L
            val writer = androidx.media3.datasource.cache.CacheWriter(factory.createDataSource(), spec, null) { _, cachedBytes, _ -> got = cachedBytes }
            return withContext(Dispatchers.IO) {
                try {
                    kotlinx.coroutines.runInterruptible { writer.cache() }
                } catch (e: CancellationException) {
                    writer.cancel()
                    throw e
                }
                got
            }
        }
    }

    /** Preload upcoming songs turned off: the lookups for songs ahead are called off. */
    fun stopReadyingAhead() {
        losslessAhead = emptySet()
        aheadLookups.cancelAll()
    }

    /**
     * The song the player is on, kept as it changes (before its source is opened) for the source
     * choice, which runs on ExoPlayer's loading thread and can't ask the player itself.
     */
    @Volatile var nowPlayingId: String? = null

    /** The songs ahead readied in lossless (see [prefetchAhead]), which may start on their FLAC when opened early. */
    @Volatile private var losslessAhead: Set<String> = emptySet()

    /** Whether [id] may start on its FLAC now: it's the song playing, or one readied ahead. */
    fun losslessNow(id: String): Boolean = nowPlayingId.let { it == null || it == id } || id in losslessAhead

    fun stopWarming() {
        warmJob?.cancel()
    }

    /** The lookups for the songs ahead; a couple at a time, see [AheadLookups]. */
    private val aheadLookups by lazy {
        AheadLookups(scope, PREFETCH_SETTLE_MS, PREFETCH_AT_ONCE, Dispatchers.IO) { song, tiers ->
            readyAhead(song, tiers)
        }
    }

    /**
     * Gets [song] ready to start in its best quality: each source tier that
     * wants it is prepared independently. Their files aren't read again
     * here: the search read each one's start to verify it, and reading it once
     * more for every song ahead only used up the file servers' patience.
     */
    private suspend fun readyAhead(song: com.opentune.data.model.Song, tiers: Set<SourceTier>) {
        val blocks = ArrayList<suspend () -> Unit>()
        if (SourceTier.LOSSLESS in tiers && SourceRegistry.eligible(SourceTier.LOSSLESS).isNotEmpty()) blocks += {
            awaitForegroundLookup(song.videoId, { ExternalStreams.playingVideoId }, ExternalStreams::awaitingFirstLossless)
            val found = ExternalStreams.find(song, song.durationMillis(), beforePlayback = true, losslessOnly = true)
            if (found?.lossless == true) withContext(Dispatchers.Main) { startAheadOnLossless(song.videoId) }
        }
        // The high-bitrate source is readied for every song ahead, as it always was: its lookup
        // is cheap, and it joins the one the song's own start would run anyway.
        if (SourceRegistry.eligible(SourceTier.HIGH_BITRATE).isNotEmpty()) blocks += {
            ExternalStreams.findJioSaavn(song, song.durationMillis())
        }
        prefetchExternalSources(blocks)
    }

    /** How a queue item with [uri] was opened, for [aheadToStartOnFlac]. */
    private fun openedAs(uri: Uri?): AheadOpened {
        if (uri == null) return AheadOpened.NOT_YET
        if (externalStreamKeyOf(uri) != null) return AheadOpened.EXTERNAL
        val selected = startupToken(uri)?.let { choices.selected(it) } ?: return AheadOpened.NOT_YET
        return if (externalStreamKeyOf(selected) != null) AheadOpened.EXTERNAL else AheadOpened.YOUTUBE
    }

    /** Startup tokens of songs ahead already looked up again by [lookAgainPreloaded]. */
    private val lookedAgain = ConcurrentHashMap.newKeySet<String>()

    /**
     * A song ahead, readied in lossless, preloaded on YouTube with no FLAC on record: none found
     * yet, or the one found when the song before it began has expired (they're kept five minutes,
     * and a long song outlasts that). Its search goes out again, so a FLAC found still starts it,
     * through [startAheadOnLossless], instead of it starting on YouTube and switching mid-song.
     */
    fun lookAgainPreloaded(token: String, item: MediaItem) {
        val player = player() ?: return
        val id = item.mediaId
        if (lookedAgain.size > 256) lookedAgain.clear()
        if (!lookAgainForFlac(playing = player.currentMediaItem?.mediaId == id,
                ahead = AppSettings.playback.value.preloadUpcoming && id in losslessAhead,
                losslessAllowed = ExternalStreams.allowed(true),
                firstForThisOpening = token !in lookedAgain, searching = aheadLookups.looking(id))) return
        lookedAgain += token
        aheadLookups.again(item.toSong())
    }

    /**
     * A song ahead whose FLAC turned up after ExoPlayer had already preloaded it. Preloading
     * opens the next song's source while this one plays (with the song cache, often within
     * its first seconds) and [StartupSelection] fixes the source at that moment, so the song
     * would start on YouTube and then switch to the FLAC mid-song, which is heard. Pointed at
     * the FLAC while it still waits, it starts on it instead and nothing switches.
     */
    private fun startAheadOnLossless(id: String) {
        val player = player() ?: return
        if (!AppSettings.playback.value.preloadUpcoming || id !in losslessAhead) return
        if (blending() || !ExternalStreams.allowed(true)) return
        // The same files StartupSelection would start the song on, had it been asked now.
        val rendition = ExternalStreams.cached(id)?.takeIf { it.lossless && it.mimeType == null } ?: return
        val indices = player.upcomingPlayOrder().drop(1).take(PREFETCH_LOSSLESS_AHEAD)
        val ahead = indices.map { index ->
            val item = player.getMediaItemAt(index)
            item.mediaId to openedAs(item.localConfiguration?.uri)
        }
        for (position in aheadToStartOnFlac(id, ahead)) {
            val index = indices[position]
            val item = player.getMediaItemAt(index)
            Log.d(TAG, "Song ahead $id was preloaded on YouTube; starting it on ${rendition.label} instead")
            player.replaceMediaItem(index, item.buildUpon().setUri(externalStreamUri(id, rendition.key)).setMimeType(rendition.mimeType).build())
        }
    }

    private var warmJob: Job? = null

    /** Video ids whose stream URL was warmed, and when; StreamResolver holds them 20 minutes. */
    private val warmedAt = ConcurrentHashMap<String, Long>()

    private fun isWifiBoosted(): Boolean {
        val pb = AppSettings.playback.value
        return pb.preloadBoostOnWifi && unmeteredAndFree()
    }

    /** On an unmetered network, and not saving data there (Data saver set to Always): what's only done on Wi-Fi. */
    private fun unmeteredAndFree(): Boolean = !AppSettings.onMeteredNetwork() && !com.opentune.data.DataPolicy.saving()

    private fun preloadDurationUs(): Long {
        if (!AppSettings.playback.value.preloadUpcoming) return 0L
        // How likely the next song is to be heard decides it (see planQueue); the old rule until it's been worked out.
        return queuePlan.nextBufferUs.takeIf { it > 0 } ?: if (isWifiBoosted()) PRELOAD_WIFI_US else PRELOAD_STANDARD_US
    }

    private fun warmAheadCount(): Int =
        if (isWifiBoosted()) WARM_WIFI_AHEAD else WARM_STANDARD_AHEAD

    /**
     * Songs ahead fetch their FLAC as far as a YouTube song (see [LosslessPreload]); read on
     * the playback thread, so worked out here, when the settings or the network change.
     */
    @Volatile var wholeFlacAhead = false
        private set

    fun updatePreload(target: ExoPlayer? = null) {
        val pb = AppSettings.playback.value
        wholeFlacAhead = pb.preloadUpcoming && when (pb.losslessPreload) {
            com.opentune.data.settings.LosslessPreload.START -> false
            com.opentune.data.settings.LosslessPreload.UNMETERED -> unmeteredAndFree()
            // Chosen for any network, so saving data doesn't take it away (see LossyHoldBack).
            com.opentune.data.settings.LosslessPreload.ALWAYS -> true
        }
        val player = target ?: player() ?: return
        // The network may have changed with it: the next song's buffer depends on it.
        planQueue(player)
        val durationUs = preloadDurationUs()
        player.preloadConfiguration =
            if (durationUs > 0) ExoPlayer.PreloadConfiguration(durationUs) else ExoPlayer.PreloadConfiguration.DEFAULT
        if (AppSettings.playback.value.preloadUpcoming) warmNeighbours()
        PreloadPlanner.poke()
    }

    /**
     * The queue's Telegram songs: their files stay out of cache clearing, and the next one's
     * start is fetched ahead when Preload upcoming songs is on (and Data saver allows).
     */
    fun tellTelegram() {
        val player = player() ?: return
        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        if (ids.none(com.opentune.data.telegram.Telegram::isTelegram) && com.opentune.data.telegram.Telegram.inUse.all().isEmpty()) return
        val next = if (AppSettings.playback.value.preloadUpcoming) player.upcomingPlayOrder().getOrNull(1)?.let { player.getMediaItemAt(it).mediaId } else null
        com.opentune.data.telegram.Telegram.onQueue(ids, player.currentMediaItem?.mediaId, next)
    }

    /**
     * Resolve stream URLs for the tracks either side of this one in play
     * order (the next two and the previous one) before they're asked for.
     * Finding a working stream is the slow part of starting a track, a few
     * YouTube requests; with the URL already in [StreamResolver]'s cache a
     * skip or a jump back only has to fetch audio. ExoPlayer's own preload
     * then buffers the very next one.
     */
    fun warmNeighbours() {
        // Maximum also starts immediately; warm its normal stream while quality
        // searches run independently, so next/previous do not repeat resolution.
        if (!AppSettings.playback.value.preloadUpcoming) return
        val player = player() ?: return
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return
        val current = player.currentMediaItemIndex
        val previous = timeline.getPreviousWindowIndex(current, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        // The songs ahead whose chance earns it (see planQueue), or as many as before until that's worked out.
        val plan = queuePlan
        val ahead = player.upcomingPlayOrder().drop(1)
        val indices = (if (plan.warm.isEmpty()) ahead.take(warmAheadCount()) else ahead.filterIndexed { i, _ -> i in plan.warm }) +
                listOfNotNull(previous.takeIf { it != C.INDEX_UNSET })
        val now = SystemClock.elapsedRealtime()
        val ids = indices.map { player.getMediaItemAt(it).mediaId }
            .filter { isYouTubeId(it) && now - (warmedAt[it] ?: 0L) > WARM_TTL_MS }
            .distinct()
        if (ids.isEmpty()) return
        if (warmedAt.size > 64) warmedAt.entries.removeAll { now - it.value > WARM_TTL_MS }
        // A song the cache holds whole (the one just played, a song coming round again on
        // repeat) plays from the phone and never asks for its address: looking it up anyway
        // was a request to YouTube for nothing.
        val cache = runCatching { AudioCache.get(context) }.getOrNull()
        val addresses = ids.filterNot { id -> cache != null && cacheKeyOf(streamUri(id, false))?.let { AudioCache.holdsWhole(cache, it) } == true }

        val songs = indices.map { player.getMediaItemAt(it).toSong() }.filter { it.videoId in ids }.distinctBy { it.videoId }
        warmJob?.cancel()
        warmJob = scope.launch(Dispatchers.IO) {
            // Settle delay: if skipping rapidly, do not warm neighbours for passed-over tracks
            delay(WARM_SETTLE_MS)
            // Prepare the preferred source independently of YouTube URL warm-up.
            if (AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX) launch {
                for (song in songs) {
                    ensureActive()
                    kotlinx.coroutines.withTimeoutOrNull(3_000) {
                        ExternalStreams.findJioSaavn(song, song.durationMillis())
                    }
                }
            }
            // One at a time: these compete with the playing track for bandwidth.
            for (id in addresses) {
                ensureActive()
                runCatching {
                    StreamResolver.resolve(id)
                    warmedAt[id] = SystemClock.elapsedRealtime()
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Warm-up for $id failed: ${e.message}")
                    warmedAt.remove(id)
                }
            }
        }
    }

    private companion object {
        const val TAG = "PlaybackService"
        /** How many songs ahead JioSaavn is looked up, with Preload upcoming songs on (see prefetchAhead). */
        const val PREFETCH_AHEAD = 5
        /**
         * How many of those also have their FLAC found ahead, to start on it: each search asks every
         * add-on and reads the start of each file it verifies, and five songs' worth at once had the
         * file servers answering HTTP 429 by the time a song came to play.
         */
        const val PREFETCH_LOSSLESS_AHEAD = 2
        /** Songs ahead looked up at once; the nearest go first. */
        const val PREFETCH_AT_ONCE = 2
        /** How long the queue has to rest on a song before the ones after it are looked up. */
        const val PREFETCH_SETTLE_MS = 1_500L
        /** Standard preload duration ahead (10s baseline on mobile data). */
        const val PRELOAD_STANDARD_US = 10_000_000L
        /** Boosted preload duration ahead on Wi-Fi (20s). */
        const val PRELOAD_WIFI_US = 20_000_000L
        /** Tracks ahead whose stream URLs are resolved early (2 baseline on mobile). */
        const val WARM_STANDARD_AHEAD = 2
        /** Tracks ahead resolved early on Wi-Fi (boosted to 3). */
        const val WARM_WIFI_AHEAD = 3
        /** Delay before warming neighbours, avoiding wasted fetches during rapid skips. */
        const val WARM_SETTLE_MS = 600L
        /** A little under StreamResolver's 20-minute URL lifetime. */
        const val WARM_TTL_MS = 15 * 60 * 1000L
    }
}
