package com.opentune.data.innertube

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/** Songs asked for by id (`music/get_queue`): rows under queueDatas, some wrapped with their video. */
class QueueOfSongsTest {
    private fun row(id: String, title: String, artist: String) =
        """{"playlistPanelVideoRenderer":{"videoId":"$id","title":{"runs":[{"text":"$title"}]},"longBylineText":{"runs":[{"text":"$artist"},{"text":" • "},{"text":"An Album"}]},"lengthText":{"runs":[{"text":"3:05"}]}}}"""

    @Test fun everyRowIsRead() {
        val root = Json.parseToJsonElement(
            """{"queueDatas":[{"content":${row("aaaaaaaaaaa", "Paper Lanterns", "Moss Lantern")}},
            {"content":{"playlistPanelVideoWrapperRenderer":{"primaryRenderer":${row("bbbbbbbbbbb", "Small Hours", "Juniper Vale")},
            "counterpart":[{"counterpartRenderer":${row("ccccccccccc", "Small Hours", "Juniper Vale")}}]}}}]}""",
        )
        val songs = InnertubeParser.parseWatchQueue(root, allVersions = true)
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc"), songs.map { it.videoId })
        assertEquals("Moss Lantern", songs.first().artist)
        assertEquals("3:05", songs.first().durationText)
    }
}
