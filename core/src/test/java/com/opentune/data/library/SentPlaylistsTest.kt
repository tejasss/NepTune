package com.opentune.data.library

import com.opentune.data.library.SentPlaylists.Opened
import com.opentune.data.server.AppServer
import com.opentune.data.server.AppServer.Reply
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

class SentPlaylistsTest {
    private fun id(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(Random(n).nextBytes(8))
    private fun song(n: Int) = SongRef(id(n), "Song “$n” 🎧", "Artist $n", durationText = "3:${10 + n % 50}")

    private val kept = LinkedHashMap<String, String>()
    @Before fun up() {
        AppServer.cutOff { a ->
            val body = a.body
            if (body == null) kept[a.path.removePrefix("links/")]?.let { Reply(200, """{"data":"$it"}""") } ?: Reply(404, "{}")
            else {
                val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonPrimitive.content
                // What the real one takes, and nothing else.
                if (!Regex("[A-Za-z0-9_-]{40,40000}").matches(data)) Reply(400, "{}")
                else { val id = "Abcdefgh" + (kept.size + 22); kept[id] = data; Reply(201, """{"id":"$id","expiresAt":"2099-01-01T00:00:00Z"}""") }
            }
        }
    }
    @After fun down() = AppServer.cutOff()

    @Test fun aPlaylistComesOutAsItWentIn() = runBlocking<Unit> {
        val songs = List(40, ::song)
        val link = SentPlaylists.make("Late nights", songs)!!
        assertTrue(link, link.startsWith("https://tejasss.github.io/NepTune/playlist/#") && link.length < 80)
        assertTrue(SentPlaylists.isIn("Late nights · 40 songs\n$link"))
        assertEquals(Opened.Found(SentPlaylist("Late nights", songs)), SentPlaylists.open("Late nights · 40 songs\n$link"))
        assertTrue(kept.values.none { "Late" in it })
    }

    @Test fun fiveHundredSongsFitAndMoreAreCutOff() = runBlocking<Unit> {
        val link = SentPlaylists.make("Everything", List(700, ::song))!!
        assertEquals(500, (SentPlaylists.open(link) as Opened.Found).playlist.songs.size)
        // Words that hardly pack: still a link, with fewer songs.
        val r = Random(1)
        val wordy = List(500) { SongRef(id(it), String(CharArray(150) { r.nextInt(0x4E00, 0x9FA5).toChar() }), "x") }
        val some = SentPlaylists.make("Wordy", wordy)
        assertTrue(some == null || (SentPlaylists.open(some) as Opened.Found).playlist.songs.size < 500)
    }

    @Test fun thePhonesOwnFilesStayBehind() = runBlocking<Unit> {
        val mixed = listOf(SongRef("local:12", "Mine", "Me"), song(1), SongRef("pod:abc", "Episode", "Show"), song(1))
        assertEquals(listOf(song(1)), (SentPlaylists.open(SentPlaylists.make("Mix", mixed)!!) as Opened.Found).playlist.songs)
        assertNull(SentPlaylists.make("None", mixed.take(1)))
    }

    @Test fun whatSomeoneMadeUpIsTakenWithCare() {
        fun packed(json: String): String {
            val out = java.io.ByteArrayOutputStream(); java.util.zip.DeflaterOutputStream(out).use { it.write(json.toByteArray()) }
            return Base64.getEncoder().encodeToString(out.toByteArray())
        }
        val read = SentPlaylists.read(packed("""{"n":"a\u202Eb\n","s":[["${id(1)}","T\u0007","A","3:20"],["../../x","T","A",""],["${id(2)}","","A",""],[5],"x",["${id(3)}","${"y".repeat(900)}",null,"javascript:"]]}"""))!!
        assertEquals("a b", read.name)
        assertEquals(listOf(id(1), id(3)), read.songs.map { it.videoId })
        assertEquals(200, read.songs[1].title.length)
        assertNull(read.songs[1].durationText)
        for (bad in listOf("", "not base64!", packed("[]"), packed("""{"s":[]}"""), packed("{"), packed("\"" + " ".repeat(2_000_000) + "\""))) assertNull(SentPlaylists.read(bad))
    }

    @Test fun withoutTheServerThereIsNoLinkAndOpeningSaysWhy() = runBlocking<Unit> {
        val link = SentPlaylists.make("Late nights", listOf(song(1)))!!
        kept.clear()
        assertEquals(Opened.Gone, SentPlaylists.open(link))
        AppServer.cutOff()
        assertEquals(Opened.NoAnswer, SentPlaylists.open(link))
        assertNull(SentPlaylists.make("Other", listOf(song(2))))
        assertFalse(SentPlaylists.isIn("https://music.youtube.com/playlist?list=PL123"))
        assertFalse("a friend's link is another thing", SentPlaylists.isIn(link.replace("playlist", "match")))
    }

    /** The same link as in scripts/check-taste-match.py: the website's own code must unlock what this does. */
    @Test fun theWebsiteAndTheAppLockAlike() = runBlocking<Unit> {
        kept["PlaylistAB"] = "AAECAwQFBgcICQoL6JpdGA9ZSovs8VNfbIfAJnPsaT2Yq-GV_VGmz3G7SrJx-3wBuApiJYuKrc2Z_XF2Ub4F3z2VncLooIJ3GRGhonVMeOYYe0xPJMeg8BRiitDbOW4GSkCUDvvYgSypirt0uepkXgExWVuSCsw0S1iPCVWTaUvdDvR9msiU2qB4VOB9pko2CLhzJQ-RgFA47J_0wjGA1-tfR5CHleKwuznNZwDVzoMgKSKS_6NRokORMmTY4hTKgS-V4ADYwgSAPU8D-D_iWJSTyl9ZGtKD-s1cThBUmD9o2MOvFW63MQ"
        val p = (SentPlaylists.open("https://tejasss.github.io/NepTune/playlist/#PlaylistABk3yOfTwentyTwoLetters1") as Opened.Found).playlist
        assertEquals(listOf("dQw4w9WgXcQ", "abcdefghi02"), p.songs.map { it.videoId })
        assertEquals("Late <b>night</b> drives", p.name)
    }
}
