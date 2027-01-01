package com.opentune.playback

import android.app.Application
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A playlist started while it was still loading: the songs that came later join the queue. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RestOfListTest {
    private val player: ExoPlayer = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val all = (1..300).map { song("s$it") }
    private val have = (1..100).mapTo(HashSet()) { "s$it" }

    @Before fun fresh() = reset()
    @After fun release() { reset(); player.release() }
    private fun reset() { ShuffleMemory.before = null; ShuffleMemory.known.clear(); SmartShuffle.clear() }

    private fun song(id: String, tier: QueueTier = QueueTier.CONTEXT, pick: Boolean = false) =
        Song(videoId = id, title = "Tune $id", artist = "Artist ${id.hashCode() % 40}", thumbnailUrl = null, queueTier = tier, smartShuffle = pick)
    private fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    @Test fun shuffledTheRestIsMixedInWithWhatIsStillToCome() {
        player.setMediaItems(all.take(100).map { it.toMediaItem() })
        player.seekTo(3, 0)
        ShuffleMemory.before = all.take(100).map { it.toMediaItem() }
        assertTrue(UpcomingShuffle.addRest(player, 3, all, have, "Mix"))
        val now = ids()
        assertEquals(300, now.size)
        assertEquals(300, now.toSet().size)
        // What's played, playing and next are where they were.
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5"), now.take(5))
        assertEquals("s4", player.currentMediaItem?.mediaId)
        // About two in three of the next sixty are songs that weren't there before, not all at the end.
        val fromRest = now.subList(5, 65).count { it !in have }
        assertTrue("$fromRest of 60", fromRest in 25..55)
        // Turning shuffle off puts the whole list in its own order.
        UpcomingShuffle.off(player, 3)
        assertEquals((5..300).map { "s$it" }, ids().drop(4))
    }

    @Test fun songsQueuedByHandComeFirstAndAutoplaysLast() {
        player.setMediaItems(all.take(100).map { it.toMediaItem() } + song("radio", QueueTier.AUTOPLAY).toMediaItem())
        player.addMediaItem(2, song("mine", QueueTier.USER).toMediaItem())
        ShuffleMemory.before = all.take(100).map { it.toMediaItem() }
        assertTrue(UpcomingShuffle.addRest(player, 0, all, have, "Mix") { it })
        val now = ids()
        assertEquals(listOf("s1", "s2", "mine", "s3"), now.take(4))
        assertEquals("radio", now.last())
        assertEquals(302, now.size)
    }

    @Test fun smartShufflesPicksMakeWayAsItPicksAgain() {
        SmartShuffle.startList(all.take(100), "Mix")
        SmartShuffle.setOn(true)
        // s150 was picked as similar before it was known to be in the list.
        player.setMediaItems(all.take(50).map { it.toMediaItem() } + song("s150", pick = true).toMediaItem() + song("other", pick = true).toMediaItem() + all.subList(50, 100).map { it.toMediaItem() })
        assertTrue(UpcomingShuffle.addRest(player, 0, all, have, "Mix"))
        assertEquals(all.map { it.videoId }.toSet(), ids().toSet())
        assertEquals(300, ids().size)
    }

    @Test fun inOrderTheRestFollowsTheList() {
        player.setMediaItems(all.take(100).map { it.toMediaItem() } + song("radio", QueueTier.AUTOPLAY).toMediaItem())
        assertTrue(UpcomingShuffle.addRest(player, 0, all, have, "Mix"))
        assertEquals(all.map { it.videoId } + "radio", ids())
    }

    @Test fun aClearedUpNextStaysClearedAndAWholeListIsLeftAlone() {
        player.setMediaItems(all.take(1).map { it.toMediaItem() })
        assertFalse(UpcomingShuffle.addRest(player, 0, all, have, "Mix"))
        player.setMediaItems(all.take(100).map { it.toMediaItem() })
        assertFalse(UpcomingShuffle.addRest(player, 0, all.take(100), have, "Mix"))
        assertEquals(100, ids().size)
    }
}
