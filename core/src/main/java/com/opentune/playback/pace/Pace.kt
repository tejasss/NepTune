package com.opentune.playback.pace

import com.opentune.data.reco.SongTraits
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import kotlin.math.abs
import kotlin.math.ln

/**
 * The sums behind Pace mode: how fast to play a song so its beat falls with the feet, and which
 * song should come next. Free of Android types, so it's tested without a device.
 */
object Pace {
    /** Steps a minute it works with, from a stroll to a sprint. */
    val RANGE = 90..200
    /** The most a song is sped up or slowed down: more than this and it stops sounding like itself. */
    const val LIMIT = 0.08f
    /** How far down the queue to look for a song that fits. */
    private const val LOOK = 30

    /**
     * How fast to play a song of [bpm] so its beat meets [spm] steps a minute: a step to each
     * beat, two to each (80 BPM at a run), or one to every other (180 BPM at a walk), whichever
     * bends it least. Null when even that is further than [limit].
     */
    fun speedFor(bpm: Float?, spm: Float, limit: Float = LIMIT): Float? {
        if (bpm == null || bpm <= 0f || spm <= 0f) return null
        val speed = STEPS_PER_BEAT.map { spm / (bpm * it) }.minBy { abs(ln(it)) }
        return speed.takeIf { abs(it - 1f) <= limit + 1e-4f }
    }

    private val STEPS_PER_BEAT = floatArrayOf(1f, 2f, 0.5f)

    /**
     * Which of the songs to come (their tempos, in order; null where not known) should be next:
     * its place, or null to leave the queue alone, because the next one fits already or none does.
     */
    fun nextFit(upcoming: List<Float?>, spm: Float): Int? {
        val at = upcoming.take(LOOK).indexOfFirst { speedFor(it, spm) != null }
        return at.takeIf { it > 0 }
    }

    /**
     * Songs to set off with: [songs] (favourites first) known to fit [spm], one artist not twice
     * in a row where that can be helped, then ones whose tempo isn't known, which are read as they
     * come near and moved up if they fit. Those known not to fit are left out.
     */
    fun queue(songs: List<Song>, traits: (Song) -> SongTraits?, spm: Float, max: Int = 50): List<Song> {
        val known = songs.distinctBy { it.videoId }.groupBy { s ->
            val bpm = traits(s)?.bpm
            if (bpm == null) null else speedFor(bpm, spm) != null
        }
        return (spread(known[true].orEmpty()) + spread(known[null].orEmpty())).take(max).map { it.copy(queueTier = QueueTier.CONTEXT) }
    }

    private fun spread(songs: List<Song>): List<Song> {
        val left = songs.toMutableList()
        val out = ArrayList<Song>(songs.size)
        while (left.isNotEmpty()) {
            val last = out.lastOrNull()?.artist
            val i = left.indexOfFirst { it.artist != last }.coerceAtLeast(0)
            out += left.removeAt(i)
        }
        return out
    }

    /** [from] moved towards [to] by at most [step], so a change of speed is a drift and not a lurch. */
    fun ease(from: Float, to: Float, step: Float): Float = if (abs(to - from) <= step) to else if (to > from) from + step else from - step
}

/** Steps as the phone counts them, turned into steps a minute. */
class Cadence {
    private val steps = ArrayDeque<Long>()

    fun step(atMs: Long) {
        if (steps.isNotEmpty() && atMs <= steps.last()) return
        steps.addLast(atMs)
        while (steps.first() < atMs - WINDOW_MS) steps.removeFirst()
    }

    fun clear() = steps.clear()

    /**
     * Steps a minute over the last few seconds, or null when there are too few, they've stopped,
     * or they're too uneven to be a stride. A step the phone missed leaves a double gap, which is
     * left out rather than averaged in.
     */
    fun spm(nowMs: Long): Float? {
        if (steps.isEmpty() || nowMs - steps.last() > STOPPED_MS) return null
        val gaps = steps.filter { it >= nowMs - WINDOW_MS }.zipWithNext { a, b -> b - a }
        if (gaps.size < MIN_GAPS) return null
        val middle = gaps.sorted()[gaps.size / 2]
        val even = gaps.filter { abs(it - middle) <= middle * UNEVEN }
        if (even.size < gaps.size * MOSTLY) return null
        return (60_000.0 / even.average()).toFloat().takeIf { it >= Pace.RANGE.first && it <= Pace.RANGE.last + 20 }
    }

    private companion object {
        const val WINDOW_MS = 10_000L
        /** The phone reports a step up to a couple of seconds late. */
        const val STOPPED_MS = 4_000L
        const val MIN_GAPS = 8
        const val UNEVEN = 0.25
        const val MOSTLY = 0.6
    }
}

/**
 * The pace the music holds to while the steps wander: it moves only once they've settled
 * somewhere else for a few seconds, and stays through a stop at the lights.
 */
class PaceFollower {
    var target: Float? = null
        private set
    private var awaySince = -1L

    fun offer(spm: Float?, nowMs: Long): Float? {
        val held = target
        when {
            spm == null -> awaySince = -1L
            held == null -> target = spm
            abs(spm - held) <= WANDER -> awaySince = -1L
            awaySince < 0 -> awaySince = nowMs
            nowMs - awaySince >= SETTLE_MS -> { target = spm; awaySince = -1L }
        }
        return target
    }

    fun clear() { target = null; awaySince = -1L }

    private companion object {
        const val WANDER = 3f
        const val SETTLE_MS = 5_000L
    }
}
