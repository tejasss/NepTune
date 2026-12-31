package com.opentune.playback.pace

import com.opentune.data.model.Song
import com.opentune.data.reco.SongTraits
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaceTest {
    // ---- Speed ----

    @Test fun aSongIsBentToMeetTheFeet() {
        assertEquals(1.0f, Pace.speedFor(160f, 160f)!!, 0.001f)
        assertEquals(1.0625f, Pace.speedFor(160f, 170f)!!, 0.001f)
        assertEquals("two steps to a beat", 1.0f, Pace.speedFor(80f, 160f)!!, 0.001f)
        assertEquals("a step to every other beat", 1.05f, Pace.speedFor(180f, 94.5f)!!, 0.001f)
    }

    @Test fun aSongTooFarOffIsLeftAlone() {
        assertNull(Pace.speedFor(120f, 160f))
        assertNull(Pace.speedFor(160f, 160f * 1.09f))
        assertNotNull(Pace.speedFor(160f, 160f * 1.08f))
        assertNull(Pace.speedFor(null, 160f))
        assertNull(Pace.speedFor(0f, 160f))
    }

    @Test fun speedDriftsAndArrives() {
        var v = 1f
        repeat(100) { v = Pace.ease(v, 1.05f, 0.004f) }
        assertEquals(1.05f, v, 0f)
        assertEquals(0.996f, Pace.ease(1f, 0.95f, 0.004f), 1e-6f)
    }

    // ---- What's next ----

    @Test fun theNextSongStaysWhenItFitsOrNothingDoes() {
        assertNull(Pace.nextFit(listOf(162f, 160f), 160f))
        assertNull(Pace.nextFit(listOf(120f, null, 100f), 160f))
        assertNull(Pace.nextFit(emptyList(), 160f))
    }

    @Test fun otherwiseTheFirstThatFitsMovesUp() {
        assertEquals(2, Pace.nextFit(listOf(120f, null, 82f, 160f), 160f))
        assertEquals(1, Pace.nextFit(listOf(null, 155f), 160f))
    }

    private fun song(id: String, artist: String) = Song(id, "Song $id", artist, null)

    @Test fun aQueueForThePaceLeadsWithSongsThatFit() {
        val tempo = mapOf("a" to 120f, "b" to 160f, "c" to 80f, "e" to 158f)
        val songs = listOf(song("a", "X"), song("b", "X"), song("c", "X"), song("d", "Y"), song("e", "Z"), song("b", "X"))
        val queue = Pace.queue(songs, { s -> tempo[s.videoId]?.let { SongTraits(bpm = it, energy = 0.5f) } }, 160f)
        assertEquals(listOf("b", "e", "c", "d"), queue.map { it.videoId })
    }

    // ---- Steps ----

    private fun Cadence.walk(from: Long, spm: Double, seconds: Int, jitter: Int = 0, miss: Int = 0): Long {
        val r = Random(1)
        var at = from.toDouble()
        var n = 0
        while (at < from + seconds * 1000) {
            if (miss == 0 || n % miss != miss - 1) step((at + if (jitter > 0) r.nextInt(jitter * 2) - jitter else 0).toLong())
            at += 60_000 / spm
            n++
        }
        return at.toLong()
    }

    @Test fun steadyStepsAreCounted() {
        val c = Cadence()
        val end = c.walk(1_000, 165.0, 12)
        assertEquals(165f, c.spm(end)!!, 1f)
    }

    @Test fun unevenAndMissedStepsDontThrowItOff() {
        val c = Cadence()
        val end = c.walk(1_000, 170.0, 12, jitter = 30, miss = 6)
        assertEquals(170f, c.spm(end)!!, 5f)
    }

    @Test fun aFewStepsAStopOrAFumbleSayNothing() {
        val c = Cadence()
        val end = c.walk(1_000, 160.0, 2)
        assertNull("too few", c.spm(end))
        val later = c.walk(end, 160.0, 10)
        assertNull("stopped", c.spm(later + 5_000))
        val odd = Cadence()
        listOf(0L, 200, 1500, 1700, 3400, 3600, 5000, 5900, 6100, 8000, 8200).forEach { odd.step(it + 1) }
        assertNull("no stride", odd.spm(8_300))
    }

    @Test fun thePaceHoldsThroughAWobbleAndAStopAndMovesWhenTheStepsSettle() {
        val f = PaceFollower()
        assertNull(f.offer(null, 0))
        assertEquals(160f, f.offer(160f, 1_000)!!, 0f)
        assertEquals(160f, f.offer(162f, 2_000)!!, 0f)
        assertEquals(160f, f.offer(172f, 3_000)!!, 0f)
        assertEquals("back again before it settled", 160f, f.offer(161f, 5_000)!!, 0f)
        assertEquals("standing still", 160f, f.offer(null, 60_000)!!, 0f)
        assertEquals(160f, f.offer(171f, 70_000)!!, 0f)
        assertEquals(171f, f.offer(171f, 75_000)!!, 0f)
    }

    // ---- Tempo readings together ----

    @Test fun halfAndDoubleReadingsAreOneTempo() {
        fun merged(a: Float, b: Float, readsA: Int = 1) = SongTraits(bpm = a, energy = 0.5f, reads = readsA).merge(SongTraits(bpm = b, energy = 0.5f)).bpm!!
        assertEquals(81f, merged(80f, 164f), 0.01f)
        assertEquals(122f, merged(120f, 124f), 0.01f)
        assertEquals("they disagree: the one read more stands", 120f, merged(120f, 150f, readsA = 3), 0f)
        assertTrue(merged(170f, 84f) in 168f..170f)
    }
}
