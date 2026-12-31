package com.opentune.playback

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.Player
import com.opentune.data.history.History
import com.opentune.data.lastfm.LastFm
import com.opentune.data.library.LibraryStore
import com.opentune.data.listenbrainz.ListenBrainz
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.radio.Radio
import com.opentune.data.settings.AppSettings
import com.opentune.data.subsonic.Subsonic
import com.opentune.playback.mix.MixAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The listen under way: how long the song playing has really been heard, and what follows from
 * it. That's the listening history here and on YouTube, scrobbles, what the taste model learns
 * from it, and an episode's kept place. On the main thread, like the player.
 */
internal class ListenTracker(
    /** The service's own, so its work ends with the service. */
    private val scope: CoroutineScope,
    private val player: () -> Player?,
    /** Reads how a song sounds once it's been heard; null until the service has made it. */
    private val analyzer: () -> MixAnalyzer?,
) {
    private var listenSong: Song? = null
    @Volatile private var historyGeneration = 0L
    private var historyWork = SupervisorJob(scope.coroutineContext[Job])
    private var youtubeListen: com.opentune.data.history.YouTubeHistorySession? = null
    private var youtubeReport: Job? = null
    private var youtubeSyncStartMs = 0L

    /** Never backfill time heard while paused, or report it to a different account. */
    fun startAccountOver() {
        historyGeneration++
        historyWork.cancel()
        historyWork = SupervisorJob(scope.coroutineContext[Job])
        resetAccountSync()
    }

    private fun resetAccountSync() {
        youtubeSyncStartMs = listenedSoFar()
        val generation = historyGeneration
        youtubeListen = listenSong?.let { com.opentune.data.history.YouTubeHistory.session(it.videoId) { historyGeneration == generation } }
        youtubeReport = null
    }
    private var listenedMs = 0L
    private var listenSince = -1L
    private var listenRecord: Long? = null
    private var listenDuration: Long? = null

    /** Where the song being listened to is read from, for how it sounds once it's been heard. */
    private var listenUri: Uri? = null

    fun start(song: Song?, playing: Boolean, uri: Uri? = null) {
        // A radio station isn't a song: it stays out of history and scrobbles.
        listenSong = song?.takeUnless { Radio.isRadio(it.videoId) }
        listenUri = uri
        val generation = historyGeneration
        youtubeListen = listenSong?.let { com.opentune.data.history.YouTubeHistory.session(it.videoId) { historyGeneration == generation } }
        youtubeReport = null
        youtubeSyncStartMs = 0
        listenedMs = 0
        listenSince = if (playing) SystemClock.elapsedRealtime() else -1
        listenRecord = null
        listenDuration = player()?.duration?.takeIf { it > 0 }
        listenStartedAt = System.currentTimeMillis()
        scrobbled = false
        nowPlayingSent = false
        if (playing) sendNowPlaying()
    }

    /** Wall-clock start of the current listen, for the scrobble's timestamp. */
    private var listenStartedAt = 0L
    private var scrobbled = false
    private var nowPlayingSent = false

    fun sendNowPlaying() {
        val song = listenSong ?: return
        if (nowPlayingSent) return
        nowPlayingSent = true
        val duration = player()?.duration?.takeIf { it > 0 } ?: 0L
        LastFm.nowPlaying(song, duration)
        ListenBrainz.playingNow(song, duration)
        if (Subsonic.isSubsonic(song.videoId)) scope.launch { Subsonic.scrobble(song.videoId, System.currentTimeMillis(), submission = false) }
    }

    /** Playing again: time counts from here on. */
    fun resume() {
        if (listenSince < 0) listenSince = SystemClock.elapsedRealtime()
    }

    fun pause() {
        if (listenSince >= 0) listenedMs += SystemClock.elapsedRealtime() - listenSince
        listenSince = -1
    }

    internal fun listenedSoFar(): Long =
        listenedMs + if (listenSince >= 0) SystemClock.elapsedRealtime() - listenSince else 0

    fun finish(report: Boolean = true) {
        val heard = listenedSoFar()
        listenSong?.takeIf { heard > 0 }?.let { song -> learnFromListen(song, heard, listenDuration, listenUri, listenStartedAt) }
        listenRecord?.let { History.updateListened(it, heard) }
        listenRecord = null
        val session = youtubeListen
        val duration = listenDuration
        val syncHeard = (heard - youtubeSyncStartMs).coerceAtLeast(0)
        if (report && session != null && !AppSettings.playback.value.pauseListeningHistory) {
            scope.launch(historyWork + Dispatchers.IO) { session.heard(syncHeard, duration, final = true) }
        }
        youtubeListen = null
    }

    /**
     * What the listener did with [song] (let it play, skipped it, stopped part way) goes to what
     * chooses the songs to come: the taste model learns from AutoPlay's songs, the session and
     * the playlists played from take every song in, a song heard and not read yet is read for
     * how it sounds (from the cache, nothing fetched), and a skip turns AutoPlay's songs still
     * to come towards what was let play.
     */
    private fun learnFromListen(song: Song, heard: Long, length: Long?, uri: Uri?, startedAt: Long) {
        if (Podcasts.isEpisode(song.videoId) || com.opentune.data.audiobooks.Audiobooks.isChapter(song.videoId)) return
        val outcome = com.opentune.data.reco.ListeningSession.outcome(heard, length)
        val records = History.records.value
        val liked = LibraryStore.liked.value
        scope.launch(Dispatchers.Default) {
            val artist = com.opentune.data.reco.ListeningSession.artistKey(song.artist)
            val familiar = records.any { it.playedAt < startedAt - 1_000 && com.opentune.data.reco.ListeningSession.artistKey(it.artist) == artist }
            // Learned before this listen joins the session, so the song is judged as it stood when it was
            // chosen. Every song teaches the model, the queue's own choices most (see TasteModel.learn).
            if (outcome != com.opentune.data.reco.ListeningSession.Outcome.PARTIAL) {
                val through = outcome == com.opentune.data.reco.ListeningSession.Outcome.THROUGH
                val chosen = song.queueTier == QueueTier.AUTOPLAY || song.smartShuffle
                com.opentune.data.reco.TasteModel.learn(song, through, com.opentune.data.reco.TasteModel.Taste.now(records, liked),
                    weight = if (chosen) 1.0 else OWN_CHOICE_WEIGHT)
                if (song.queueTier == QueueTier.AUTOPLAY) com.opentune.data.reco.ListeningHabits.observe(familiar, through)
            }
            com.opentune.data.reco.ListeningSession.record(song, heard, length, familiar)
            com.opentune.data.reco.PlaylistListens.record(song, outcome)
        }
        // Read for a while only: played again, its reading is kept longer (see SongTraitStore.KEEP_MS).
        if (outcome != com.opentune.data.reco.ListeningSession.Outcome.SKIPPED) com.opentune.data.reco.SongTraitStore.touch(song.videoId)
        if (outcome != com.opentune.data.reco.ListeningSession.Outcome.SKIPPED && uri != null && length != null &&
            com.opentune.data.reco.SongTraitStore.get(song.videoId) == null
        ) {
            analyzer()?.let { analyzer ->
                scope.launch {
                    runCatching { analyzer.traits(uri, length) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()?.let { com.opentune.data.reco.SongTraitStore.add(song.videoId, it) }
                }
            }
        }
        if (outcome == com.opentune.data.reco.ListeningSession.Outcome.SKIPPED) steerAfterSkip()
    }

    private var steerJob: Job? = null

    /**
     * After a skip, AutoPlay's songs still to come put back in order with it taken in (see
     * [QueueEngine.steer]). The next song stays: it may be loading or mixing in already. Not
     * under the player's own shuffle or repeat one, and the queue must still be as it was when
     * the order was worked out.
     */
    private fun steerAfterSkip() {
        val player = player() ?: return
        if (player.shuffleModeEnabled || player.repeatMode == Player.REPEAT_MODE_ONE) return
        val from = player.currentMediaItemIndex + 2
        if (from >= player.mediaItemCount - 1) return
        val head = (0 until from).map { player.getMediaItemAt(it).toSong() }
        val tail = (from until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }
        if (tail.count { it.queueTier == QueueTier.AUTOPLAY } < 2) return
        val records = History.records.value
        val liked = LibraryStore.liked.value
        steerJob?.cancel()
        steerJob = scope.launch {
            // A moment for the skip to join the session (see learnFromListen).
            delay(STEER_AFTER_MS)
            val order = withContext(Dispatchers.Default) {
                QueueEngine.steer(tail, com.opentune.data.reco.TasteModel.Taste.now(records, liked), head.takeLast(QueueEngine.ARTIST_GAP))
            } ?: return@launch
            val ids = tail.map { it.videoId }
            if (player.mediaItemCount != from + ids.size || (from until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } != ids) return@launch
            if (player.currentMediaItemIndex + 2 != from) return@launch
            // Moved into place one at a time, so each song keeps its item (and what's loaded of it).
            order.forEachIndexed { k, song ->
                val at = (from + k until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == song.videoId } ?: return@forEachIndexed
                if (at != from + k) player.moveMediaItem(at, from + k)
            }
        }
    }

    /** Keeps a podcast episode's place, or that of anything as long as one, so it resumes there. */
    fun saveEpisodePosition(player: Player) {
        val id = player.currentMediaItem?.mediaId ?: return
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        if (com.opentune.data.audiobooks.Audiobooks.isChapter(id)) {
            val meta = player.currentMediaItem?.mediaMetadata
            com.opentune.data.audiobooks.Audiobooks.save(id, player.currentPosition, meta?.albumTitle?.toString().orEmpty(), meta?.artist?.toString().orEmpty())
        } else if (Podcasts.isEpisode(id)) Podcasts.savePosition(id, player.currentPosition, duration)
        else com.opentune.data.library.ResumePoints.save(id, player.currentPosition, duration)
    }

    /** A track counts as played after 30 seconds, or half its length if shorter. */
    suspend fun track(player: Player) {
        var ticks = 0
        while (scope.isActive) {
            delay(5_000)
            if (player.isPlaying && ++ticks % 3 == 0) saveEpisodePosition(player)
            val song = listenSong ?: continue
            val heard = listenedSoFar()
            val known = player.duration.takeIf { it > 0 }
            listenDuration = known
            val session = youtubeListen
            if (session != null && youtubeReport?.isActive != true && player.isPlaying) {
                val syncHeard = (heard - youtubeSyncStartMs).coerceAtLeast(0)
                youtubeReport = scope.launch(historyWork + Dispatchers.IO) { session.heard(syncHeard, known) }
            }
            // Last.fm's rule: a song over 30 s, heard for half its length or 4 minutes.
            if (!scrobbled && known != null && known > 30_000 && heard >= minOf(known / 2, 240_000L)) {
                scrobbled = true
                LastFm.scrobble(song, listenStartedAt, known)
                ListenBrainz.listened(song, listenStartedAt, known)
                if (Subsonic.isSubsonic(song.videoId)) scope.launch { Subsonic.scrobble(song.videoId, listenStartedAt, submission = true) }
            }
            if (listenRecord != null) continue
            val duration = known ?: Long.MAX_VALUE
            val threshold = minOf(30_000L, duration / 2)
            if (heard >= threshold) {
                listenRecord = History.record(song, heard)
                com.opentune.data.Usage.played()
            }
        }
    }

    private companion object {
        /** How long after a skip AutoPlay's songs to come are put back in order. */
        const val STEER_AFTER_MS = 400L
        /** How much a song the listener chose themselves teaches the taste model, against one the queue chose. */
        const val OWN_CHOICE_WEIGHT = 0.4
    }
}
