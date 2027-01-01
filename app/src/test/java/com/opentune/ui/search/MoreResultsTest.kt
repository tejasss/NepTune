package com.opentune.ui.search

import com.opentune.data.model.BrowseItem
import com.opentune.data.model.BrowseType
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

class MoreResultsTest {
    private fun track(id: String) = SearchResult.Track(Song(id, "Song $id", "Artist", null))
    private fun album(id: String) = SearchResult.Browse(BrowseItem(id, "Album $id", "Artist", null, BrowseType.ALBUM))

    @Test fun aLaterPageAddsOnlyWhatIsntShownYet() {
        val shown = listOf(track("a"), track("b"), album("MPREx"))
        val page = listOf(track("b"), track("c"), album("MPREx"), album("MPREy"))
        assertEquals(listOf(track("c"), album("MPREy")), withoutShown(shown, page))
    }

    @Test fun theTopResultCountsAsShownForItsSong() {
        val shown = listOf(SearchResult.TopTrack(Song("a", "Song a", "Artist", null)))
        assertEquals(listOf(track("d")), withoutShown(shown, listOf(track("a"), track("d"))))
    }

    @Test fun aRowTwiceOnOnePageIsAddedOnce() {
        assertEquals(listOf(track("e")), withoutShown(emptyList(), listOf(track("e"), track("e"))))
    }

    @Test fun videosComeAfterTheSongsButNotAfterEverything() {
        fun video(id: String) = SearchResult.Track(Song(id, "Video $id", "Artist", null, isVideo = true))
        val top = SearchResult.TopTrack(Song("t", "Top", "Artist", null))
        assertEquals(
            listOf("Top result", "Songs", "Videos", "Albums"),
            sectionsOf(listOf(top, video("x"), track("a"), album("MPREx"), video("y"), track("b"))).map { it.first },
        )
        assertEquals(listOf("Videos", "Albums"), sectionsOf(listOf(video("x"), album("MPREx"))).map { it.first })
        assertEquals(listOf("Songs", "Albums", "Videos"), sectionsOf(listOf(track("a"), album("MPREx"), video("x"))).map { it.first })
    }
}
