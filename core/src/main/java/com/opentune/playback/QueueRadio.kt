package com.opentune.playback

import android.os.SystemClock
import androidx.media3.common.Player
import com.opentune.data.DebugLog as Log
import com.opentune.data.history.History
import com.opentune.data.isYouTubeId
import com.opentune.data.library.LibraryStore
import com.opentune.data.local.LocalMusic
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.radio.Radio
import com.opentune.data.reco.Recommendations
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.Recommender
import com.opentune.data.subsonic.Subsonic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Carries the queue on with radio as it nears its end, so the music doesn't stop. On the main
 * thread, like the player.
 */
internal class QueueRadio(
    private val scope: CoroutineScope,
    private val player: () -> Player?,
    /** What to follow a song with, from the recommender chosen in Settings. */
    private val recommend: suspend (Song, Recommender) -> List<Song> = { song, engine -> Recommendations.after(song, engine).songs },
    /** More by the song's artist, for one the recommender has nothing after. */
    private val sameArtist: suspend (Song) -> List<Song> = Recommendations::sameArtist,
) {
    private var radioJob: Job? = null
    private var radioSeed: String? = null
    /** The radio job is waiting before its next round, so a connection coming back can start it at once. */
    private var radioWaiting = false

    /** Seeds there was nothing new after, and when: asking again at once would only repeat that. */
    private val exhaustedSeeds = mutableMapOf<String, Long>()

    /** Every track queued since the service started, for "don't repeat songs". */
    private val sessionIds = mutableSetOf<String>()

    /** Everything in [player]'s queue counts as queued since the service started. */
    fun noteQueued(player: Player) {
        for (i in 0 until player.mediaItemCount) sessionIds += player.getMediaItemAt(i).mediaId
    }

    /** Asks afresh: what came before (a request under way, seeds with nothing new) no longer stands. */
    fun startOver() {
        radioJob?.cancel()
        radioSeed = null
        exhaustedSeeds.clear()
        extendIfNeeded()
    }

    /**
     * The connection coming back while the queue waits at its end for radio: ask again now,
     * not when the next round's wait is up.
     */
    fun connectionBack() {
        if (radioJob?.isActive == true && !radioWaiting) return
        startOver()
    }

    /**
     * Whether the queue should be carried on with radio. A song started on its own
     * (from search, or Start radio) always gets its radio, as in YouTube Music: with
     * AutoPlay off it otherwise played alone and stopped, with an empty queue. AutoPlay
     * decides whether music carries on after an album or playlist that was chosen.
     *
     * A queue on repeat never ends, so it's left as it is, except when it's one song:
     * repeat left on for an album days ago is still on, and a song picked in Search then
     * went round by itself. It gets its songs, and repeat goes on as set: over all of
     * them, or over the one until it's turned off.
     */
    private fun radioWanted(player: Player): Boolean {
        if (player.repeatMode != Player.REPEAT_MODE_OFF && player.mediaItemCount > 1) return false
        if (AppSettings.playback.value.autoplay) return true
        val chosen = (0 until player.mediaItemCount).count { player.getMediaItemAt(it).queueTier != QueueTier.AUTOPLAY }
        return chosen == 1
    }

    /**
     * Append radio for the last queued track once playback nears the end, so
     * the music doesn't stop. Starting a single song goes through here too:
     * a one-track queue is already "near the end".
     */
    fun extendIfNeeded() {
        val player = player() ?: return
        if (!radioWanted(player)) return
        val remaining = player.upcomingPlayOrder().size - 1
        if (!Autoplay.shouldExtend(remaining, player.mediaItemCount)) return
        val seedItem = player.getMediaItemAt(player.mediaItemCount - 1)
        val seed = seedItem.mediaId
        // Radio is a YouTube feature; a local file has none. A song on your own
        // server carries on with more of the server's songs, picked at random.
        if (LocalMusic.isLocal(seed) || Radio.isRadio(seed) || com.opentune.data.audiobooks.Audiobooks.isChapter(seed) ||
            com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(seed)) return
        exhaustedSeeds[seed]?.let { if (SystemClock.elapsedRealtime() - it < EXHAUSTED_MS) return }
        if (radioJob?.isActive == true && radioSeed == seed) return

        // A request for an older seed is answering a queue that no longer exists.
        radioJob?.cancel()
        radioSeed = seed
        radioJob = scope.launch {
            // A song started on its own asks for radio while its own stream is
            // still loading, which is when a request is most likely to fail; a
            // failure must not leave the song to end in silence, so ask again.
            // The last song leads; a couple of earlier ones in the queue, by other
            // artists, are asked for too, so what comes next follows the whole
            // queue rather than only its last song.
            val engine = AppSettings.playback.value.recommender
            val queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }
            // What the listener let play this session leads over what they skipped (see QueueEngine.seeds).
            val picked = if (Subsonic.isSubsonic(seed)) emptyList() else QueueEngine.seeds(queue, com.opentune.data.reco.ListeningSession.snapshot()) { s ->
                isYouTubeId(s.videoId) && !Podcasts.isEpisode(s.videoId)
            }
            val seeds = (if (picked.any { it.videoId == seed }) picked else listOf(seedItem.toSong()) + picked)
                .distinctBy { it.videoId }.take(Autoplay.MAX_SEEDS)
            val queuedAtStart = queue.mapTo(HashSet()) { it.videoId }
            fun usable(song: Song): Boolean = song.videoId !in queuedAtStart &&
                    !LibraryStore.isDisliked(song.videoId) && !LibraryStore.hidden.value.hides(song.videoId, song.artist)
            // Something asked this round didn't answer, rather than having nothing.
            var failed = false
            fun ask() = seeds.mapIndexed { index, song ->
                async {
                    var answer = emptyList<Song>()
                    val waits = if (index == 0) RADIO_RETRY_MS else longArrayOf(0)
                    for ((attempt, wait) in waits.withIndex()) {
                        if (wait > 0) delay(wait)
                        val got = answered("Radio for ${song.videoId}, try ${attempt + 1},") {
                            if (Subsonic.isSubsonic(song.videoId)) Subsonic.randomSongs(RADIO_FROM_SERVER)
                            else recommend(song, engine)
                        }
                        if (got == null) { failed = true; continue }
                        // An answer with nothing in it is still the answer.
                        answer = got
                        break
                    }
                    answer
                }
            }
            // A fast secondary seed is useful even if the primary is retrying.
            // Preserve seed order for ranking, but don't await every slow catalogue.
            // Nothing at all (the network was down, every catalogue busy) is asked
            // again a little later while the song plays, rather than waiting for the
            // next thing the player happens to do: that left a single song with no
            // queue after it until something, such as opening the player, stirred it.
            // Rounds go on (a minute apart after the first few) for as long as this song is still
            // the last: a fixed number of rounds used to end with nothing on a bad connection,
            // and the queue then ran dry with Next greyed out until the song had finished.
            // The connection coming back cuts the wait short (see [connectionBack]).
            var ready: List<List<Song>> = emptyList()
            var round = 0
            while (true) {
                val pause = Autoplay.radioPause(round)
                if (pause > 0) {
                    radioWaiting = true
                    try { delay(pause) } finally { radioWaiting = false }
                }
                val count = player.mediaItemCount
                if (!radioWanted(player) || count == 0 || player.getMediaItemAt(count - 1).mediaId != seed) return@launch
                // Paused a long while, or the last song over: stop asking; playing again asks afresh.
                if (round >= Autoplay.EAGER_ROUNDS && (!player.playWhenReady || player.playbackState == Player.STATE_ENDED)) return@launch
                failed = false
                ready = Autoplay.readyRadios(ask(), ::usable)
                if (ready.any { it.any(::usable) }) break
                // Nothing goes after this song: the recommender doesn't know it, sent only the song
                // itself back, or keeps failing. Its artist's songs then, and failing those what you
                // play most (below). Only with no answer to either is it the connection, and worth waiting for.
                if (Subsonic.isSubsonic(seed) || Podcasts.isEpisode(seed)) {
                    // Your server's own songs, and a show isn't an artist: what was answered is all there is.
                    if (ready.any { it.isNotEmpty() }) break
                } else {
                    val theirs = answered("Songs by ${seeds.first().artist}") { sameArtist(seeds.first()) }
                    if (theirs != null && (theirs.any(::usable) || !failed)) {
                        Log.i(TAG, "No radio for $seed; ${theirs.size} songs by its artist instead")
                        ready = listOf(theirs)
                        break
                    }
                }
                round++
                Log.i(TAG, "No radio for $seed yet (round $round), asking again shortly")
            }
            // The radios blended, then put in the order this listener most likely plays through
            // (learned on the phone from their history, likes, playlists, this session and how
            // the songs sound), spaced by artist and album, flowing from one to the next.
            val records = History.records.value
            val likedSongs = LibraryStore.liked.value
            val blended = Autoplay.blend(ready, queue)
            val radio = withContext(Dispatchers.Default) {
                QueueEngine.upNext(blended, com.opentune.data.reco.TasteModel.Taste.now(records, likedSongs), queue.takeLast(QueueEngine.ARTIST_GAP))
            }
            if (!radioWanted(player) || AppSettings.playback.value.recommender != engine) return@launch
            // The queue may have been replaced while the request was out; radio
            // for a track that's no longer last doesn't belong at the end.
            val count = player.mediaItemCount
            if (count == 0 || player.getMediaItemAt(count - 1).mediaId != seed) return@launch

            val queued = (0 until count).mapTo(HashSet()) { player.getMediaItemAt(it).mediaId }
            // Disliked and hidden songs and artists are never queued on their own.
            val liked = LibraryStore.hidden.value.songs(radio.filterNot { LibraryStore.isDisliked(it.videoId) })
            // Songs already heard this session are skipped when asked, unless that leaves nothing to play.
            val fresh = Autoplay.newTracks(if (AppSettings.playback.value.noRepeatInSession) queued + sessionIds else queued, liked)
                .ifEmpty { Autoplay.newTracks(queued, liked) }
            // Not the same song again in another version (its video, a lyric video, a live take,
            // a cover) of one already in the queue or another in this batch.
            val queuedSongs = (0 until count).map { player.getMediaItemAt(it).toSong() }
            val radioAdditions = com.opentune.data.reco.SongIdentity.distinct(fresh, queuedSongs)
            // Every song the radios had is in the queue already (a long session on one radio):
            // carry on with your own most played that aren't, artists from this queue first,
            // rather than letting the music stop.
            val additions = radioAdditions.ifEmpty {
                com.opentune.data.reco.SongIdentity.distinct(
                    Autoplay.fromHistory(History.records.value, queuedSongs) { song ->
                        song.videoId in queued || !isYouTubeId(song.videoId) || LibraryStore.isDisliked(song.videoId) ||
                                LibraryStore.hidden.value.hides(song.videoId, song.artist)
                    },
                    queuedSongs,
                )
            }
            if (additions.isEmpty()) {
                exhaustedSeeds[seed] = SystemClock.elapsedRealtime()
                return@launch
            }
            val ended = player.playbackState == Player.STATE_ENDED
            player.addMediaItems(additions.map { it.copy(queueTier = QueueTier.AUTOPLAY).toMediaItem() })
            // The song finished before the next ones came; carry on into them.
            if (ended && player.playWhenReady) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }
        }
    }

    /** What [ask] gives; null when it fails or takes too long. */
    private suspend fun answered(what: String, ask: suspend () -> List<Song>): List<Song>? = try {
        kotlinx.coroutines.withTimeoutOrNull(RADIO_REQUEST_MS) { ask() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed", e)
        null
    }

    private companion object {
        const val TAG = "PlaybackService"
        /** Songs a server queue carries on with when it runs out. */
        const val RADIO_FROM_SERVER = 25
        const val RADIO_REQUEST_MS = 12_000L
        /** How long nothing new after a song is taken to stay so. */
        const val EXHAUSTED_MS = 2 * 60_000L
        /** Waits before each ask for radio: at once, then twice more if it fails. */
        val RADIO_RETRY_MS = longArrayOf(0L, 3_000L, 10_000L)
    }
}
