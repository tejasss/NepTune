package com.opentune.data.match

import com.opentune.data.match.TasteCard.Taste
import com.opentune.data.match.TasteLinks.Opened
import com.opentune.data.server.AppServer
import com.opentune.data.server.AppServer.Reply
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

class TasteLinksTest {
    private val card = TasteCard(
        7, 20_800, "Asha", List(15) { Taste("Artist number $it", 200 - it) }, listOf(Taste("Indie", 255)),
        List(24) { TasteCard.unpackId(1_000L + it) }, mail = "a1".repeat(32),
    )
    private var now = 1_800_000_000_000L

    /** The server, as far as links go. */
    private val kept = LinkedHashMap<String, String>()
    private val asked = mutableListOf<String>()
    private fun server(path: String, body: String?): Reply {
        asked += path
        if (body == null) return kept[path.removePrefix("links/")]?.let { Reply(200, """{"data":"$it","expiresAt":"x"}""") } ?: Reply(404, """{"error":"not_found"}""")
        val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonPrimitive.content
        // What the real one takes, and nothing else.
        if (!Regex("[A-Za-z0-9_-]{40,4096}").matches(data)) return Reply(400, """{"error":"bad_data"}""")
        val id = "Abcdefgh" + (kept.size + 22)
        kept[id] = data
        return Reply(201, """{"id":"$id","deleteToken":"t","expiresAt":"${Instant.ofEpochMilli(now + 30 * 86_400_000L)}"}""")
    }

    /** The server's part played by [answer], with nothing left over from before. */
    private fun cutOff(answer: suspend (String, String?) -> Reply? = { _, _ -> null }) { AppServer.cutOff { answer(it.path, it.body) } }

    @Before fun up() { cutOff(::server); TasteLinks.links.clock = { now }; TasteLinks.links.makeMs = 200; TasteLinks.links.openMs = 200 }
    @After fun down() { cutOff(); TasteLinks.links.clock = System::currentTimeMillis; TasteLinks.links.makeMs = 5_000; TasteLinks.links.openMs = 12_000 }

    @Test fun aShortLinkOpensAsTheCardItWasMadeFrom() = runBlocking<Unit> {
        val link = TasteLinks.toSend(card.link)
        assertTrue(link, link.length <= 75 && link.length < card.link.length / 3)
        assertNull("not taken for a card of its own", TasteCard.find(link))
        assertTrue(TasteCard.looksLike(link))
        for (text in listOf(link, "How close is our taste?\n$link", "$link.", link.replace(TasteCard.LINK, "opentune://match/"))) {
            assertTrue(text, TasteLinks.isIn(text))
            assertEquals(Opened.Card(TasteCard.decode(card.code)!!), TasteLinks.open(text))
        }
    }

    @Test fun theServerIsNeverGivenTheKeyOrTheCard() = runBlocking<Unit> {
        val link = TasteLinks.toSend(card.link)
        TasteLinks.open(link)
        val key = link.takeLast(22)
        assertTrue(asked.none { key in it } && kept.values.none { key in it || card.code in it })
        assertEquals(listOf("links", "links/" + link.takeLast(32).take(10)), asked)
        // Another key, one letter off, opens nothing.
        val other = link.dropLast(1) + if (link.last() == 'A') 'B' else 'A'
        assertEquals(Opened.Broken, TasteLinks.open(other))
    }

    @Test fun oneCardIsOneLinkUntilItChangesOrGetsOld() = runBlocking<Unit> {
        val first = TasteLinks.toSend(card.link)
        assertEquals(first, TasteLinks.toSend(card.link))
        assertEquals(1, kept.size)
        assertNotEquals(first, TasteLinks.toSend(card.copy(name = "Asha K").link))
        val again = TasteLinks.toSend(card.link)
        now += 6 * 86_400_000L
        assertNotEquals("whoever gets it has most of the month", again, TasteLinks.toSend(card.link))
    }

    @Test fun withoutTheServerTheWholeCardIsSent() = runBlocking<Unit> {
        for (answer in listOf<suspend (String, String?) -> Reply?>(
            { _, _ -> null }, { _, _ -> Reply(500, "") }, { _, _ -> Reply(429, "{}") }, { _, _ -> Reply(201, "<html>") },
            { _, _ -> Reply(201, """{"id":"../../evil","expiresAt":"2030-01-01T00:00:00Z"}""") }, { _, _ -> Reply(201, "[]") },
            { _, _ -> awaitCancellation() },
        )) {
            cutOff(answer)
            assertEquals(card.link, TasteLinks.toSend(card.link))
        }
        // Only a card's own link is made short.
        cutOff(::server)
        val room = "https://tejasss.github.io/NepTune/together/#code=K7QXM2PA9DTE"
        assertEquals(room, TasteLinks.toSend(room))
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun whyALinkDidntOpenIsTold() = runBlocking<Unit> {
        val link = TasteLinks.toSend(card.link)
        kept.clear()
        assertEquals(Opened.Gone, TasteLinks.open(link))
        for (answer in listOf<suspend (String, String?) -> Reply?>({ _, _ -> null }, { _, _ -> Reply(503, "") }, { _, _ -> Reply(200, "<html>") }, { _, _ -> awaitCancellation() })) {
            cutOff(answer)
            assertEquals(Opened.NoAnswer, TasteLinks.open(link))
        }
        cutOff { _, _ -> Reply(200, """{"data":"${"A".repeat(80)}"}""") }
        assertEquals(Opened.Broken, TasteLinks.open(link))
    }

    @Test fun stoppingIsNotTakenForNoAnswer() = runBlocking<Unit> {
        TasteLinks.links.makeMs = 5_000
        cutOff { _, _ -> awaitCancellation() }
        var went = false
        val job = launch { TasteLinks.toSend(card.link); went = true }
        delay(50)
        job.cancel(); job.join()
        assertFalse(went)
    }

    @Test fun wholeCardsAndOtherTextAreNotShortLinks() {
        assertFalse(TasteLinks.isIn(card.link))
        assertFalse(TasteLinks.isIn("https://example.com/match/#" + "A".repeat(32)))
        assertFalse(TasteLinks.isIn(TasteCard.LINK + "A".repeat(31)))
        assertFalse(TasteLinks.isIn(null))
    }

    /** The same link as in scripts/check-taste-match.py: the website's own code must unlock what this does. */
    @Test fun theWebsiteAndTheAppLockAlike() = runBlocking<Unit> {
        cutOff { path, _ -> assertEquals("links/WebAndApp2", path); Reply(200, """{"data":"$SEALED"}""") }
        assertEquals("Asha", (TasteLinks.open(TasteCard.LINK + "WebAndApp2" + SECRET) as Opened.Card).card.name)
    }

    private companion object {
        const val SECRET = "k3yOfTwentyTwoLetters0"
        const val SEALED = "AAECAwQFBgcICQoLRgIJ980ASjArHE9fK3fTRXnwd_ftT9PU9LySLGTk76H9LdvCbe0DwHqrMiBRrOcu-VGejoHIophkTUy3OB_zoRUxr25VAOoRYJnRtOrUoXJxBKiG"
    }
}
