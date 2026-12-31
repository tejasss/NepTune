package com.opentune.ui.account

import com.opentune.data.match.TasteCard
import com.opentune.data.together.Channel
import com.opentune.data.together.Channels
import com.opentune.data.together.RoomCode
import com.opentune.data.together.Together
import com.opentune.ui.LinkTarget
import com.opentune.ui.Links
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every kind of NepTune code goes to its place from the one scanner; anything else goes nowhere. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ScanAnyCodeTest {
    @After fun clear() {
        Links.consumed()
        PairingLinks.dismiss(); PairingLinks.dismissWatch(); PairingLinks.dismissWeb(); PairingLinks.problem.value = null
    }

    @Test fun aFriendsTasteMatch() {
        val card = TasteCard(5, 20_800, "Asha", listOf(TasteCard.Taste("Moss Lantern", 255)), emptyList(), listOf("dQw4w9WgXcQ"))
        assertTrue(openScanned(card.link))
        assertEquals(card, TasteCard.find((Links.incoming.value as LinkTarget.TasteMatch).text))
    }

    @Test fun aRoomInvite() {
        assertTrue(openScanned("https://tejasss.github.io/NepTune/together/#code=K7QXM2PA9DTE"))
        assertEquals("K7QXM2PA9DTE", (Links.incoming.value as LinkTarget.Together).code)
    }

    @Test fun aSongsLink() {
        assertTrue(openScanned(" https://music.youtube.com/watch?v=dQw4w9WgXcQ\n"))
        assertEquals(LinkTarget.Song("dQw4w9WgXcQ"), Links.incoming.value)
    }

    @Test fun aSignInCodeAsksRatherThanOpening() {
        assertTrue(openScanned("opentune://pair/#cut-short"))
        assertNotNull(PairingLinks.problem.value)
        assertNull(Links.incoming.value)
    }

    @Test fun anythingElseGoesNowhere() {
        for (t in listOf("", "hello", "https://example.com/menu", "WIFI:S:Cafe;T:WPA;P:secret;;", "tel:+911234567890", "javascript:alert(1)")) {
            assertFalse(t, openScanned(t))
            assertNull(t, Links.incoming.value)
        }
    }

    // ---- This phone's own codes ----

    private val card = TasteCard(5, 20_800, "Asha", List(3) { TasteCard.Taste("Artist $it", 200) }, emptyList(),
        listOf("dQw4w9WgXcQ", "fJ9rUzIMcZQ", "kJQP7kiw5Fk", "9bZkp7q19f0", "AAAAAAAAAAA"))
    private val night = Channels.codeFor("Night & day")
    private val gym = Channels.codeFor("Gym", "secret")
    private val saved = listOf(Channel(night.raw, "Night & day"), Channel(gym.raw, "Gym", pinned = true))
    private fun room(code: RoomCode, channel: String? = null, phase: Together.Phase = Together.Phase.Live) =
        Together.Room(code = code, hosting = true, myName = "Asha", phase = phase, channel = channel)

    @Test fun everyCodeShownIsOneTheScannerTakes() {
        val codes = codesToShow(card, room(RoomCode.parse("K7QXM2PA9DTE")!!), saved)
        assertEquals(listOf("Your room", "Taste Match", "Gym", "Night & day"), codes.map { it.title })
        for (c in codes) { Links.consumed(); assertTrue(c.title, openScanned(c.link)) }
        assertEquals(LinkTarget.Together(night.raw, "Night & day"), Links.incoming.value)
    }

    @Test fun theChannelYoureInIsShownOnceAndAnEndedRoomNotAtAll() {
        assertEquals(listOf("Gym", "Taste Match", "Night & day"), codesToShow(card, room(gym, "Gym"), saved).map { it.title })
        assertEquals(listOf("Taste Match"), codesToShow(card, room(night, phase = Together.Phase.Ended), emptyList()).map { it.title })
        assertTrue(codesToShow(card.copy(songs = emptyList()), null, emptyList()).isEmpty())
    }
}
