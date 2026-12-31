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

    /** As the service does: one id it doesn't know and the whole request is a 404. */
    @Test fun oneSongTakenDownDoesntLoseTheRest() = kotlinx.coroutines.runBlocking {
        val gone = setOf("s5", "s17")
        var requests = 0
        val songs = com.opentune.data.MusicRepository.askApart((1..24).map { "s$it" }, refused = { it is NoSuchElementException }) { ids ->
            requests++
            if (ids.any { it in gone }) throw NoSuchElementException()
            ids
        }
        assertEquals((1..24).map { "s$it" } - gone, songs)
        org.junit.Assert.assertTrue("$requests requests", requests <= 20)
    }

    @Test fun aLostConnectionIsNotTakenForMissingSongs() {
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            kotlinx.coroutines.runBlocking {
                com.opentune.data.MusicRepository.askApart<String>(listOf("a", "b"), refused = { it is NoSuchElementException }) { _: List<String> -> throw java.io.IOException() }
            }
        }
    }
}
