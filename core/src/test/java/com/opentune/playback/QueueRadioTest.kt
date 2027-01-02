package com.opentune.playback

import android.app.Application
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.history.History
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** A song started on its own (from Search) is followed by others, whatever stands in the way of its radio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QueueRadioTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val player: ExoPlayer = ExoPlayer.Builder(app).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val picked = song("picked")
    private val similar = (1..8).map { song("similar$it") }
    private val artists = (1..8).map { song("artist$it") }

    /** An id as YouTube's are: eleven characters. */
    private fun song(name: String) = Song(name.padEnd(11, '_'), "Title $name", "Artist $name", null, "3:20")

    private fun start(
        vararg songs: Song,
        recommend: suspend (Song) -> List<Song> = { similar },
        sameArtist: suspend (Song) -> List<Song> = { emptyList() },
    ): QueueRadio {
        val radio = QueueRadio(scope, { player }, recommend = { s, _ -> recommend(s) }, sameArtist = sameArtist)
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = radio.extendIfNeeded()
        })
        player.setMediaItems(songs.map(Song::toMediaItem))
        player.playWhenReady = true
        return radio
    }

    /** Lets [seconds] go by on the player's clock, then what's worked out in the background come in, if anything does. */
    private fun wait(seconds: Int) {
        val before = player.mediaItemCount
        repeat(seconds) { ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS); Thread.sleep(5) }
        val until = System.nanoTime() + 2_000_000_000
        while (player.mediaItemCount == before && System.nanoTime() < until) { ShadowLooper.idleMainLooper(); Thread.sleep(10) }
    }

    private fun queue() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
    private fun added() = queue().drop(1).toSet()
    private fun ids(songs: List<Song>) = songs.mapTo(HashSet()) { it.videoId }

    @Before fun up() { History.clear() }
    @After fun down() { scope.cancel(); player.release(); History.clear(); AppSettings.setAutoplay(true) }

    @Test fun aSongFromSearchIsFollowedByItsRadio() {
        start(picked)
        wait(5)
        assertEquals(ids(similar), added())
        assertTrue((1 until player.mediaItemCount).all { player.getMediaItemAt(it).queueTier == QueueTier.AUTOPLAY })
    }

    @Test fun repeatLeftOnFromBeforeDoesNotLeaveItAlone() {
        for (mode in listOf(Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE)) {
            player.repeatMode = mode
            player.clearMediaItems()
            start(picked)
            wait(5)
            assertEquals(ids(similar), added())
            // Repeat itself is as it was set.
            assertEquals(mode, player.repeatMode)
        }
    }

    @Test fun anAlbumOnRepeatStillGoesRoundByItself() {
        player.repeatMode = Player.REPEAT_MODE_ALL
        start(picked, song("second"))
        wait(5)
        assertEquals(2, player.mediaItemCount)
    }

    @Test fun aSongTheRecommenderDoesNotKnowIsFollowedByItsArtist() {
        start(picked, recommend = { emptyList() }, sameArtist = { artists })
        wait(5)
        assertEquals(ids(artists), added())
    }

    /** What YouTube Music sends for some videos: a radio with only the video in it. */
    @Test fun aRadioOfNothingButTheSongIsNoRadio() {
        start(picked, recommend = { listOf(picked) }, sameArtist = { artists })
        wait(5)
        assertEquals(ids(artists), added())
    }

    @Test fun anEpisodeIsNotFollowedBySongsNamedLikeItsShow() {
        val episode = com.opentune.data.podcasts.PodcastEpisode("episode____", "Monday", "The Daily")
        com.opentune.data.podcasts.Podcasts.starting(episode)
        start(episode.toSong(), recommend = { emptyList() }, sameArtist = { artists })
        wait(5)
        assertEquals(1, player.mediaItemCount)
    }

    @Test fun radioThatKeepsFailingLeavesItToTheArtist() {
        start(picked, recommend = { throw IOException("400") }, sameArtist = { artists })
        wait(30)
        assertEquals(ids(artists), added())
    }

    @Test fun withNothingElseWhatYouPlayMostFollows() {
        similar.forEach { History.record(it, 60_000) }
        start(picked, recommend = { emptyList() })
        wait(5)
        assertEquals(ids(similar), added())
    }

    @Test fun offlineItKeepsAskingAndFillsWhenTheConnectionIsBack() {
        similar.forEach { History.record(it, 60_000) }
        var online = false
        val radio = start(picked, recommend = { if (online) similar else throw IOException("offline") }, sameArtist = { throw IOException("offline") })
        wait(90)
        // Nothing queued that couldn't be played.
        assertEquals(1, player.mediaItemCount)
        online = true
        radio.connectionBack()
        wait(5)
        assertEquals(ids(similar), added())
    }

    @Test fun nothingFoundOnceIsAskedAgainLater() {
        var known = false
        start(picked, recommend = { if (known) similar else emptyList() })
        wait(5)
        assertEquals(1, player.mediaItemCount)
        known = true
        wait(180)
        player.setMediaItem(picked.toMediaItem())
        wait(5)
        assertEquals(ids(similar), added())
    }
}
