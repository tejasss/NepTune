package com.opentune.playback

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.SoundSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A podcast's speed is its own: not the songs' after it, and not another show's. */
@RunWith(RobolectricTestRunner::class)
class ItemSoundTest {
    private val song = Song("dQw4w9WgXcQ", "A song", "Somebody", null)
    private val daily = PodcastEpisode("ep1", "Monday", "The Daily")
    private val daily2 = PodcastEpisode("ep2", "Tuesday", "The Daily")
    private val slow = PodcastEpisode("ep3", "Part 1", "Slow Stories")
    private val chapter = Song("book:emma_01/emma_03.mp3", "Chapter 3", "Jane Austen", null)

    @Before fun up() { Podcasts.init(ApplicationProvider.getApplicationContext<Context>()); listOf(daily, daily2, slow).forEach(Podcasts::starting) }
    @After fun down() { Podcasts.speeds.value.keys.forEach { Podcasts.setSpeed(it, 1f) } }

    private fun heard(song: Song, remix: SoundSettings = SoundSettings()) = ItemSound.of(remix, ItemSound.speechKey(song), Podcasts.speeds.value)

    @Test fun aShowsSpeedIsForAllItsEpisodesAndNothingElse() {
        Podcasts.setSpeed(ItemSound.speechKey(daily.toSong())!!, 1.5f)
        assertEquals(1.5f, heard(daily.toSong()).speed)
        assertEquals(1.5f, heard(daily2.toSong()).speed)
        assertEquals(1f, heard(slow.toSong()).speed)
        assertEquals(1f, heard(chapter).speed)
        assertEquals(SoundSettings(), heard(song))
    }

    @Test fun aRemixedSongLeavesSpeechAtItsOwnSpeedAndPitch() {
        val nightcore = SoundSettings(speed = 1.25f, pitch = 1.25f, bassBoost = 300)
        assertEquals(nightcore, heard(song, nightcore))
        assertEquals(SoundSettings(bassBoost = 300), heard(daily.toSong(), nightcore))
        assertNotEquals(ItemSound.speechKey(daily.toSong()), ItemSound.speechKey(chapter))
    }

    @Test fun theSameShowFromItsFeedKeepsItsSpeed() {
        val feed = PodcastEpisode(PodcastFeeds.episodeId("https://x.example/1.mp3"), "Monday", "The Daily ")
        assertEquals(ItemSound.speechKey(daily.toSong()), ItemSound.speechKey(feed.toSong()))
        assertNull(ItemSound.speechKey(song))
    }

    @Test fun speedsGoInABackup() {
        val key = ItemSound.speechKey(daily.toSong())!!
        Podcasts.setSpeed(key, 1.75f)
        val saved = Podcasts.exportJson()
        Podcasts.setSpeed(key, 1f)
        assertEquals(emptyMap<String, Float>(), Podcasts.speeds.value)
        Podcasts.importJson(saved)
        assertEquals(mapOf(key to 1.75f), Podcasts.speeds.value)
    }

    /** As a drag along the slider does it: the last speed is the one kept, with the shows and places whole. */
    @Test fun aSpeedDraggedIsSavedWhole() {
        val key = ItemSound.speechKey(daily.toSong())!!
        for (i in 50..240) Podcasts.setSpeed(key, i / 100f)
        val until = System.currentTimeMillis() + 5_000
        do {
            Thread.sleep(50)
            Podcasts.init(ApplicationProvider.getApplicationContext<Context>())
        } while (Podcasts.speeds.value[key] != 2.4f && System.currentTimeMillis() < until)
        assertEquals(2.4f, Podcasts.speeds.value[key])
        assertEquals(3, Podcasts.progress.value.size)
    }
}
