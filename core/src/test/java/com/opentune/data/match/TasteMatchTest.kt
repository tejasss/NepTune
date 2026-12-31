package com.opentune.data.match

import com.opentune.data.history.PlayRecord
import com.opentune.data.library.HiddenArtist
import com.opentune.data.library.HiddenList
import com.opentune.data.library.SongRef
import com.opentune.data.match.TasteCard.Taste
import com.opentune.data.match.TasteMatch.From
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TasteMatchTest {
    private val day = 24 * 60 * 60 * 1000L
    private val now = 20_800 * day

    /** An invented YouTube id. */
    private fun id(n: Int) = TasteCard.unpackId(Random(n.toLong()).nextLong())

    private fun card(who: Int, artists: List<String>, genres: List<String>, songs: List<Int>, name: String = "P$who") = TasteCard(
        who, 20_800, name,
        artists.mapIndexed { i, a -> Taste(a, 255 - i * 10) }, genres.mapIndexed { i, g -> Taste(g, 255 - i * 40) }, songs.map(::id),
    )

    private fun play(n: Int, artist: String, daysAgo: Int = 0, videoId: String = id(n)) =
        PlayRecord(videoId, "Song $n", artist, playedAt = now - daysAgo * day)

    // ---- The code ----

    @Test fun aFullCardComesBackAsItWas() {
        val c = card(7, List(15) { "Artist number $it" }, listOf("Hip-Hop", "Bollywood", "R&B"), (1..24).toList(), "Zoë 🎧")
        assertEquals(c, TasteCard.decode(c.code))
        assertEquals(c, TasteCard.find("Compare our music taste on NepTune.\n${c.link}"))
        assertEquals(c, TasteCard.find("opentune://match/${c.code}"))
    }

    @Test fun namesInOtherScriptsFitAndComeBack() {
        val c = card(7, List(15) { "ശ്രേയ ഘോഷാൽ ആർട്ടിസ്റ്റ് $it" }, listOf("Bollywood"), (1..24).toList(), "अनन्या शर्मा")
        assertEquals(c, TasteCard.decode(c.code))
    }

    @Test fun aCodeCutShortOrChangedIsRefused() {
        val code = card(7, listOf("A", "B", "C"), listOf("Pop"), (1..10).toList()).code
        assertNull(TasteCard.decode(code.dropLast(6)))
        for (i in code.indices) {
            val changed = code.replaceRange(i, i + 1, if (code[i] == 'A') "B" else "A")
            // The last character has spare bits; every other change is caught or reads the same.
            TasteCard.decode(changed)?.let { assertEquals(TasteCard.decode(code), it) }
        }
        assertNull(TasteCard.decode(""))
        assertNull(TasteCard.decode("not a code at all"))
        assertNull(TasteCard.find("https://tejasss.github.io/NepTune/together/#code=K7QXM2PA9DTE"))
    }

    @Test fun randomCodesNeverCrash() {
        val r = Random(5)
        repeat(20_000) {
            val b = ByteArray(r.nextInt(300)).also(r::nextBytes)
            if (b.isNotEmpty()) b[0] = 1
            TasteCard.decode(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b))
        }
    }

    @Test fun aNameCantBreakTheLineOrRunOn() {
        assertEquals("Mallory gpj", TasteCard.tidyName("Mal\u202Elory\n\n gpj".replace("Mal\u202Elory", "Mallory")))
        assertEquals("a b", TasteCard.tidyName(" a\u202E\u0007\nb "))
        assertTrue(TasteCard.tidyName("🎧".repeat(40)).length <= TasteCard.MAX_NAME)
        // The joiner in a family emoji and in Malayalam stays.
        assertEquals("👩‍🎤", TasteCard.tidyName("👩‍🎤"))
    }

    @Test fun onlyYouTubeIdsPack() {
        for (v in listOf("dQw4w9WgXcQ", "fJ9rUzIMcZQ", "-_-_-_-_-_8", "AAAAAAAAAAA")) assertEquals(v, TasteCard.packId(v)?.let(TasteCard::unpackId))
        for (v in listOf("local:12345", "short", "pod:abcdefg", "dQw4w9WgXc!", "dQw4w9WgXcR")) assertNull(v, TasteCard.packId(v))
    }

    // ---- The card from a history ----

    @Test fun mostPlayedLatelyComesFirst() {
        val records = List(10) { play(1, "Old Love", daysAgo = 400) } + List(4) { play(2, "New Love", daysAgo = 1) } + List(2) { play(3, "Passing") }
        val c = TasteCard.of(1, "Me", records, emptyList(), { "Pop" }, now = now)
        assertEquals("New Love", c.artists.first().name)
        assertEquals(255, c.artists.first().weight)
        assertEquals(id(2), c.songs.first())
        assertEquals(listOf(Taste("Pop", 255)), c.genres)
    }

    @Test fun whatIsHiddenOrNotOnYouTubeStaysOut() {
        val records = List(5) { play(1, "Secret Act") } + List(3) { play(2, "Open Act") } + List(9) { play(3, "Voice Memo", videoId = "local:3") }
        val c = TasteCard.of(1, "Me", records, listOf(SongRef(id(9), "Liked", "Secret Act")), { null }, HiddenList(artists = listOf(HiddenArtist("Secret Act"))), now)
        assertEquals(listOf("Open Act"), c.artists.map { it.name })
        assertEquals(listOf(id(2)), c.songs)
        assertFalse(c.enough)
    }

    @Test fun oneArtistDoesntFillTheList() {
        val records = (1..20).map { play(it, "Everywhere") } + play(50, "Another")
        assertEquals(4, TasteCard.of(1, "Me", records, emptyList(), { null }, now = now).songs.size)
    }

    // ---- Two cards together ----

    private val a = card(1, listOf("Moss Lantern", "Tide Pool Choir", "Juniper Vale", "Neon Paddock"), listOf("Indie", "Pop"), (1..20).toList())
    private val b = card(2, listOf("Juniper Vale", "MOSS LANTERN", "Glass Harbour"), listOf("Pop", "Jazz"), (17..40).toList())

    @Test fun theSameTasteIsAHundredAndNothingSharedIsNone() {
        assertEquals(100, TasteMatch(a, a.copy(id = 9)).percent)
        assertEquals(0, TasteMatch(a, card(3, listOf("X", "Y", "Z"), listOf("Metal"), (60..70).toList())).percent)
        assertTrue(TasteMatch(a, b).percent in 30..75)
    }

    @Test fun bothPhonesSeeTheSameMatch() {
        val here = TasteMatch(a, b)
        val there = TasteMatch(b, a)
        assertEquals(here.percent, there.percent)
        assertEquals(here.blend.map { it.videoId }, there.blend.map { it.videoId })
        assertEquals(here.sharedArtists.map { it.lowercase() }, there.sharedArtists.map { it.lowercase() })
        val turned = mapOf(From.ME to From.THEM, From.THEM to From.ME, From.BOTH to From.BOTH)
        assertEquals(here.blend.map { it.from }, there.blend.map { turned[it.from] })
    }

    @Test fun theBlendOpensOnSharedSongsThenTakesTurns() {
        val blend = TasteMatch(a, b).blend
        assertEquals((17..20).map(::id).toSet(), blend.take(4).map { it.videoId }.toSet())
        assertTrue(blend.take(4).all { it.from == From.BOTH })
        assertEquals(listOf(From.ME, From.THEM, From.ME, From.THEM), blend.drop(4).take(4).map { it.from })
        assertEquals(40, blend.size)
        assertEquals(blend.size, blend.distinctBy { it.videoId }.size)
    }

    @Test fun theirArtistsToTryAreOnesIDontPlay() {
        assertEquals(listOf("Glass Harbour"), TasteMatch(a, b).theirsToTry)
        assertEquals(listOf("Tide Pool Choir", "Neon Paddock"), TasteMatch(b, a).theirsToTry)
    }

    @Test fun genresNotKnownYetDontCountAgainstAMatch() {
        val bare = a.copy(genres = emptyList())
        assertEquals(100, TasteMatch(bare, a.copy(id = 9)).percent)
    }

    @Test fun anEmptyCardIsNoTrouble() {
        val none = TasteCard(5, 1, "", emptyList(), emptyList(), emptyList())
        assertEquals(none, TasteCard.decode(none.code))
        val m = TasteMatch(none, a)
        assertEquals(0, m.percent)
        assertEquals(20, m.blend.size)
        assertNotNull(TasteMatch(none, none).blend)
    }
}
