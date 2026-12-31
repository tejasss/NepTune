package com.opentune.playback

import com.opentune.data.history.History
import com.opentune.data.model.Song
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** What counts as heard: only the time the song really sounded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ListenTrackerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val tracker = ListenTracker(scope, player = { null }, analyzer = { null })
    private val song = Song("abcdefghijk", "Song", "Artist", null, durationText = "3:00")

    @After fun tearDown() = scope.cancel()

    private fun pass(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    @Test fun onlyTimeSpentPlayingCounts() {
        tracker.start(song, playing = true)
        pass(10_000)
        tracker.pause()
        pass(60_000)
        assertEquals(10_000, tracker.listenedSoFar())
        tracker.resume()
        pass(5_000)
        assertEquals(15_000, tracker.listenedSoFar())
        // Told again that it's playing, time already counted isn't lost.
        tracker.resume()
        pass(1_000)
        assertEquals(16_000, tracker.listenedSoFar())
    }

    @Test fun aSongStartedPausedCountsFromPlay() {
        tracker.start(song, playing = false)
        pass(30_000)
        assertEquals(0, tracker.listenedSoFar())
        tracker.resume()
        pass(2_000)
        assertEquals(2_000, tracker.listenedSoFar())
    }

    @Test fun theNextSongStartsFromNothing() {
        tracker.start(song, playing = true)
        pass(20_000)
        tracker.finish()
        tracker.start(song.copy(videoId = "bbbbbbbbbbb"), playing = true)
        assertEquals(0, tracker.listenedSoFar())
    }

    /** Too short to count, and nothing recorded yet: finishing it leaves history as it was. */
    @Test fun aFewSecondsLeaveNoHistory() {
        val before = History.records.value
        tracker.start(song, playing = true)
        pass(4_000)
        tracker.finish()
        assertTrue(History.records.value == before)
    }
}
