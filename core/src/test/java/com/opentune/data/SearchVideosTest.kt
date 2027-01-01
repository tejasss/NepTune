package com.opentune.data

import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.model.SearchResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which rows of a search are kept: YouTube Music's own All page, trimmed to two songs, videos, episodes and singles. */
class SearchVideosTest {
    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/innertube/$name")!!.bufferedReader().use { it.readText() }).jsonObject

    private val all = fixture("search-all-radiohead.json")
    private fun songs(page: InnertubeParser.SearchPage) = page.rows.mapNotNull { (it as? SearchResult.Track)?.song }

    @Test fun theAllPageHasVideosAmongItsSongsAndNoEpisodes() {
        val page = InnertubeParser.parseSearchPage(all, mixed = true)
        val (videos, songs) = songs(page).partition { it.isVideo }
        assertEquals(listOf("Radiohead - Thinking About You (Lyrics On Screen)", "Radiohead - Scatterbrain | FULL Guitar Tab | Cover | Lesson | Tutorial"), videos.map { it.title })
        assertEquals("TheLampard80", videos[0].artist)
        assertEquals(2, songs.size)
        assertEquals(2, page.rows.count { it is SearchResult.Browse })
    }

    @Test fun lookingForASongsOwnRecordingStillFindsNoVideos() {
        assertTrue(songs(InnertubeParser.parseSearchPage(all)).let { it.size == 2 && it.none { s -> s.isVideo } })
        assertTrue(songs(InnertubeParser.parseSearchPage(all, includeVideos = true)).all { it.isVideo })
    }

    /** A Songs search's later pages, which may be its songs or the videos shown in their place. */
    @Test fun laterPagesOfASongsSearchKeepWhicheverTheyHold() {
        assertEquals(2, songs(InnertubeParser.parseSearchPage(all, mixed = true)).count { !it.isVideo })
        val videos = fixture("search-videos-only-shape-of-you.json")
        assertEquals(songs(InnertubeParser.parseSearchPage(videos, includeVideos = true)), songs(InnertubeParser.parseSearchPage(videos, mixed = true)))
    }

    @Test fun aVideoCanBeTheTopResult() {
        fun card(type: String) = Json.parseToJsonElement(
            """{"musicCardShelfRenderer":{"title":{"runs":[{"text":"Live at Home"}]},"subtitle":{"runs":[{"text":"$type"},{"text":" • "},{"text":"Asha"},{"text":" • "},{"text":"4:10"}]},
            "onTap":{"watchEndpoint":{"videoId":"abcdefghijk"}},"thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/a.jpg","width":400,"height":225}]}}}}}""",
        ).jsonObject
        assertEquals(listOf("Live at Home"), InnertubeParser.parseSearchPage(card("Video"), mixed = true).rows.map { (it as SearchResult.TopTrack).song.title })
        assertTrue(InnertubeParser.parseSearchPage(card("Episode"), mixed = true).rows.isEmpty())
        assertTrue(InnertubeParser.parseSearchPage(card("Video")).rows.isEmpty())
    }
}
