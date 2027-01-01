package com.opentune.playback

import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.reco.ListenerProfile
import com.opentune.data.reco.ListeningSession
import com.opentune.data.reco.SongTraits
import com.opentune.data.reco.TasteModel
import com.opentune.data.settings.ShuffleStyle
import kotlin.math.tanh
import kotlin.random.Random

/**
 * How the songs to come are chosen and put in order, for AutoPlay, after a skip, and for both
 * shuffles. It works from three things, all on the phone: the radios' picks, [TasteModel]'s
 * chance that the listener plays each one through (which takes in [ListenerProfile], the long
 * view, and [ListeningSession], this session), and a few rules for a queue that sounds right:
 *
 *  - the likeliest songs first, but not the same artist within [ARTIST_GAP] songs, nor two
 *    from one album in a row, where anything else can go there;
 *  - about [ListeningSession.Snapshot.discoveryShare] of the songs by artists new to the
 *    listener, more or fewer as this session shows they want;
 *  - the next radio follows what they played through rather than what they skipped;
 *  - a skip reorders AutoPlay's songs still to come, so the next ones follow what they let play;
 *  - where how the songs sound has been read ([SongTraits]), each one follows the last smoothly
 *    in tempo, key and energy, as far as the scores allow.
 *
 * Kept free of Android types so it can be tested without a device.
 */
object QueueEngine {
    /** The same artist isn't placed again within this many songs, where it can be helped. */
    const val ARTIST_GAP = 3

    /** How far below the best song a song of the wanted kind (new or familiar) may score and still go first. */
    private const val SLACK = 0.15

    /**
     * AutoPlay's songs in the order to play them: [candidates] in the radios' blended order,
     * scored with [taste], then laid out by [sequence]. [before] is the queue they follow, whose
     * last few artists count for the spacing.
     */
    fun upNext(candidates: List<Song>, taste: TasteModel.Taste, before: List<Song> = emptyList()): List<Song> {
        if (candidates.size <= 1) return candidates
        val scored = candidates.withIndex().map { (i, s) -> s to TasteModel.score(s, 1.0 - i.toDouble() / candidates.size, taste) }
        return sequence(scored, before, taste.profile::knows, taste.session.discoveryShare(), { taste.profile.traits(it.videoId) }, TasteModel.smoothness())
    }

    /**
     * [scored] songs (each with its chance of being played through) in play order. Each place
     * takes the best song left that keeps the artist and album rules, preferring a new artist
     * while fewer than [discovery] of the songs so far are new, or a familiar one otherwise, as
     * long as it scores within [SLACK] of the best. When nothing keeps the rules, the rules
     * loosen rather than the queue stopping. [known] says which artists the listener has played.
     *
     * Where [traits] knows how two songs sound, a song that would follow the one before it
     * roughly (a tempo jump, a key clash, a sudden drop or rise in energy; see
     * [SongTraits.roughness]) loses up to [TRANSITION] of its score for that place (times
     * [smoothness]), so a song a little less likely but smoother after this one can go first.
     */
    fun sequence(
        scored: List<Pair<Song, Double>>,
        before: List<Song>,
        known: (String) -> Boolean,
        discovery: Double,
        traits: (Song) -> SongTraits? = { null },
        /** How much flowing matters to this listener (see [TasteModel.smoothness]). */
        smoothness: Double = 1.0,
    ): List<Song> {
        val pool = scored.distinctBy { it.first.videoId }.sortedByDescending { it.second }.toMutableList()
        val out = ArrayList<Song>(pool.size)
        val recent = ArrayDeque(before.takeLast(ARTIST_GAP - 1).map(::artistOf))
        var lastAlbum = before.lastOrNull()?.let(::albumOf)
        var previous = before.lastOrNull()?.let(traits)
        var fresh = 0
        while (pool.isNotEmpty()) {
            fun keeps(s: Song, gap: Int) = artistOf(s) !in recent.takeLast(gap) && (albumOf(s) == null || albumOf(s) != lastAlbum)
            val eligible = pool.filter { keeps(it.first, ARTIST_GAP - 1) }.ifEmpty { pool.filter { keeps(it.first, 1) } }.ifEmpty { pool }
            val from = previous
            val here = if (from == null) eligible
            else eligible.map { (s, score) -> Pair(s, score - TRANSITION * smoothness * SongTraits.roughness(from, traits(s))) }.sortedByDescending { it.second }
            val best = here.first()
            // The first song is a familiar one where the scores allow; new artists come in after.
            val wantNew = fresh < discovery * out.size
            val song = (here.firstOrNull { (s, score) -> !known(s.artist) == wantNew && score >= best.second - SLACK } ?: best).first
            pool.removeAll { it.first.videoId == song.videoId }
            out += song
            if (!known(song.artist)) fresh++
            recent.addLast(artistOf(song))
            while (recent.size > ARTIST_GAP) recent.removeFirst()
            lastAlbum = albumOf(song)
            previous = traits(song)
        }
        return out
    }

    /**
     * The songs to base more radio on, the first counting most. Normally the queue's last song
     * and earlier ones by other artists (see [Autoplay.seeds]); songs the listener skipped this
     * session make way for ones they played through. After two or more of AutoPlay's songs
     * skipped in a row, the last song they played through leads instead, so the radio turns
     * back towards what they wanted.
     */
    fun seeds(queue: List<Song>, session: ListeningSession.Snapshot, usable: (Song) -> Boolean): List<Song> {
        val base = Autoplay.seeds(queue, usable)
        if (base.isEmpty() || session.events.isEmpty()) return base
        val last = base.first()
        val liked = session.playedThrough.filter(usable)
        val others = (base.drop(1).filterNot { it.videoId in session.skippedIds } + liked)
            .filter { it.videoId != last.videoId }
            .distinctBy { artistOf(it) }
            .filter { artistOf(it) != artistOf(last) }
        val leader = liked.firstOrNull()?.takeIf { session.autoplaySkipStreak >= 2 && it.videoId != last.videoId }
        return if (leader != null) (listOf(leader, last) + others.filter { it.videoId != leader.videoId }).take(Autoplay.MAX_SEEDS)
        else (listOf(last) + others).take(Autoplay.MAX_SEEDS)
    }

    /**
     * After a skip: AutoPlay's songs in [upcoming] (the songs after the next one, which stays
     * as it is: it may be loading or mixing in already) put back in order with what the
     * listener just did taken in. Other songs keep their places; AutoPlay's take the places
     * AutoPlay's had. Null when nothing would move.
     */
    fun steer(upcoming: List<Song>, taste: TasteModel.Taste, before: List<Song>): List<Song>? {
        // Smart shuffle's picks stay by the songs they were picked for.
        val slots = upcoming.indices.filter { upcoming[it].queueTier == QueueTier.AUTOPLAY && !upcoming[it].smartShuffle }
        if (slots.size < 2) return null
        val auto = slots.map { upcoming[it] }
        val scored = auto.withIndex().map { (i, s) -> s to TasteModel.score(s, 1.0 - i.toDouble() / auto.size, taste) }
        val order = sequence(scored, before, taste.profile::knows, taste.session.discoveryShare(), { taste.profile.traits(it.videoId) }, TasteModel.smoothness())
        if (order.map { it.videoId } == auto.map { it.videoId }) return null
        val out = upcoming.toMutableList()
        slots.forEachIndexed { k, at -> out[at] = order[k] }
        return out
    }

    /**
     * A shuffled order for [songs] (see [ShuffleOrder]): artists, albums and films spread out,
     * and, where how the songs sound is known, an easy run from one to the next. With a
     * [profile], what the listener has done with each song moves it, as [style] asks; whichever
     * that is (but [ShuffleStyle.RANDOM]), songs heard in the last few hours and songs they
     * usually skip go further back. With a [recall], what the last shuffles opened with waits
     * its turn. Different every time, by [random].
     */
    fun <T> shuffle(
        songs: List<T>, random: Random, profile: ListenerProfile?, recall: ShuffleRecall? = null,
        style: ShuffleStyle = ShuffleStyle.BALANCED, song: (T) -> Song,
    ): List<T> {
        if (songs.size < 2) return songs
        fun push(item: T): Double {
            if (style == ShuffleStyle.RANDOM) return 0.0
            val id = song(item).videoId
            return (recall?.push(id) ?: 0.0) + (profile?.let { push(id, it, style) } ?: 0.0)
        }
        fun arrange(part: List<T>) = ShuffleOrder.arrange(
            part, random, song, ::push,
            roughness = { a, b -> if (profile == null) 0.0 else SongTraits.roughness(profile.traits(song(a).videoId), profile.traits(song(b).videoId)) },
            energy = { profile?.traits(song(it).videoId)?.energy },
        )
        // Two shuffles one after the other, so no played song gets in among the unplayed ones to keep an artist apart.
        val order = if (style == ShuffleStyle.UNPLAYED && profile != null) {
            val (played, unplayed) = songs.partition { profile.hasPlayed(song(it).videoId) }
            arrange(unplayed) + arrange(played)
        } else arrange(songs)
        recall?.opened(order.map { song(it).videoId })
        return order
    }

    /** How far [style] moves the song along the list, as a share of it: back when positive, forward when negative. */
    private fun push(id: String, p: ListenerProfile, style: ShuffleStyle): Double {
        val affinity = p.songAffinity(id)
        val familiar = affinity.coerceAtLeast(0.0)
        val rested = p.rested(id)
        val skipped = (affinity - familiar) * -SKIPPED_PUSH
        val fatigue = p.fatigue(id) * FATIGUE_PUSH
        return skipped + when (style) {
            // A small step goes a long way at the front of a list, which is all of it that's often heard:
            // pulling favourites forward even this much kept the same songs opening every shuffle.
            ShuffleStyle.BALANCED -> fatigue + familiar * FAMILIAR_PUSH - (if (familiar > 0) rested * REDISCOVER_PULL else 0.0)
            ShuffleStyle.UNPLAYED -> fatigue + familiar * LEAST_PLAYED_PUSH - rested * REDISCOVER_PULL
            // Just heard still waits, but not so long that a favourite is gone for the day.
            ShuffleStyle.FAVOURITES -> fatigue / 2 - familiar * FAVOURITE_PULL - p.repeats(id) * REPEATED_PULL
            ShuffleStyle.FORGOTTEN -> fatigue + familiar * (1 - rested) * FAMILIAR_PUSH - rested * tanh(p.plays(id) / 3.0) * FORGOTTEN_PULL
            ShuffleStyle.RANDOM -> 0.0
        }
    }

    /** How far back a song heard just now goes, as a share of the list. */
    private const val FATIGUE_PUSH = 0.35
    /** How far back a song the listener always skips goes. */
    private const val SKIPPED_PUSH = 0.25
    /** How far back a song they keep playing goes, so the rest of the list is heard too. */
    private const val FAMILIAR_PUSH = 0.08
    /** The same among the songs already played, when those least played are wanted. */
    private const val LEAST_PLAYED_PUSH = 0.6
    /** How far forward one they liked and haven't heard in weeks comes. */
    private const val REDISCOVER_PULL = 0.08
    /** How far forward a song they keep playing comes, when favourites are wanted, and one they play again at once. */
    private const val FAVOURITE_PULL = 0.5
    private const val REPEATED_PULL = 0.2
    /** How far forward one they used to play and haven't heard in months comes, when those are wanted. */
    private const val FORGOTTEN_PULL = 0.6
    /** How much of its score a song can lose for following the one before it roughly. */
    private const val TRANSITION = 0.12

    private fun artistOf(song: Song) = ListeningSession.artistKey(song.artist).ifEmpty { "#" + song.videoId }
    private fun albumOf(song: Song) = (song.albumId ?: song.albumName?.lowercase())?.takeIf { it.isNotBlank() }
}

/** [this] shuffled for the listener (see [QueueEngine.shuffle]), for where a whole list is shuffled before it's played. */
fun List<Song>.shuffledForListener(): List<Song> = QueueEngine.shuffle(
    this, Random.Default,
    ListenerProfile.current(com.opentune.data.history.History.records.value, com.opentune.data.library.LibraryStore.liked.value),
    ShuffleRecall.shared, com.opentune.data.settings.AppSettings.playback.value.shuffleStyle,
) { it }
