package com.opentune.data.match

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.history.PlayRecord
import com.opentune.data.history.History
import com.opentune.data.match.TasteCard.Taste
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A card on its way back to the friend whose code was scanned. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TasteMailTest {
    private val asha = TasteMail.newKey().toHex()
    private val ashaPublic = Schnorr.publicKey(asha.hexToBytes()).toHex()
    private fun ids(n: Int) = List(n) { TasteCard.unpackId(1_000L + it) }
    private fun card(id: Int, mail: String?, name: String = "Friend $id") =
        TasteCard(id, 20_800, name, List(4) { Taste("Artist $it", 200) }, listOf(Taste("Pop", 255)), ids(8), mail)

    // ---- Sealing ----

    @Test fun onlyTheCodesOwnerOpensIt() {
        val event = TasteMail.seal("the code", ashaPublic)!!
        assertEquals("the code", TasteMail.open(event, asha))
        assertNull(TasteMail.open(event, TasteMail.newKey().toHex()))
        assertFalse("nothing readable goes out", "the code" in event.toJson().toString())
        assertNull(TasteMail.open(event.copy(content = event.content.reversed()), asha))
    }

    @Test fun itRunsOutAfterAWeek() {
        val event = TasteMail.seal("x", ashaPublic, nowS = 1_000_000)!!
        assertEquals((1_000_000 + 7 * 86_400).toString(), event.tags.first { it[0] == "expiration" }[1])
        assertNotNull(TasteMail.open(event, asha, nowS = 1_000_000 + 7 * 86_400))
        assertNull(TasteMail.open(event, asha, nowS = 1_000_000 + 9 * 86_400))
    }

    @Test fun twoRepliesShareNothingButTheirPlace() {
        val a = TasteMail.seal("x", ashaPublic)!!
        val b = TasteMail.seal("x", ashaPublic)!!
        assertTrue(a.pubkey != b.pubkey && a.content != b.content)
    }

    @Test fun aCardCarriesItsKeyAndOldOnesHaveNone() {
        val c = card(3, ashaPublic)
        assertEquals(c, TasteCard.decode(c.code))
        assertNull(TasteCard.decode(card(3, null).code)!!.mail)
    }

    // ---- The store and the relays ----

    /** Relays that keep what they're given, and hand it to whoever listens. */
    private inner class Relays : RoomTransport {
        override val events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 64)
        override val connected = MutableStateFlow(0)
        val taken = MutableStateFlow<List<NostrEvent>>(emptyList())
        val waiting = mutableListOf<NostrEvent>()
        var closed = false
        override fun start() { connected.value = 2; waiting.forEach { events.tryEmit(it) } }
        override fun publish(event: NostrEvent): Boolean { taken.value += event; return true }
        override fun close() { closed = true }
    }
    private val relays = Relays()

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        java.io.File(app.filesDir, "taste_matches.json").delete()
        TasteMailbox.transport = { relays }
        TasteMatches.init(app)
        History.addImported((0 until 8).map { PlayRecord(ids(8)[it], "S$it", "Artist ${it % 4}", playedAt = System.currentTimeMillis() - it * 1000) })
    }

    @After fun tearDown() {
        runBlocking { TasteMailbox.stop() }
        History.clear()
    }

    @Test fun sharingBackReachesTheFriend() = runBlocking {
        TasteMatches.add(card(7, ashaPublic))
        assertNull(TasteMatches.friend(ashaPublic)!!.sharedAt)
        TasteMatches.shareBack(ashaPublic)
        val sent = withTimeout(10_000) { relays.taken.first { it.isNotEmpty() } }.single()
        val mine = TasteCard.decode(TasteMail.open(sent, asha)!!)!!
        assertEquals(TasteMatches.currentCard().id, mine.id)
        assertTrue(mine.enough)
        assertNotNull(TasteMatches.friend(ashaPublic)!!.sharedAt)
        // Gone once, and kept to be asked after: Asha's phone hasn't said it came.
        withTimeout(10_000) { TasteMatches.outbox.first { all -> all.single().tries == 1 } }
        Unit
    }

    @Test fun anAnswerThatWaitedAddsTheFriendOnceAndSaysSo() = runBlocking {
        val me = Schnorr.publicKey(TasteMatches.mailKey().hexToBytes()).toHex()
        relays.waiting += TasteMail.seal(card(9, ashaPublic, "Asha").code, me)!!
        TasteMatches.given()
        val heard = CoroutineScope(Dispatchers.IO).run { val f = MutableStateFlow<TasteMatches.Arrival?>(null); launch { TasteMatches.arrivals.collect { f.value = it } }; f }
        TasteMailbox.visit(System.currentTimeMillis() + 3_600_000)
        val a = withTimeout(10_000) { heard.first { it != null } }!!
        assertEquals("Asha", a.name)
        assertTrue(a.percent > 50)
        assertNotNull("they have it already, so nobody is asked to share back", TasteMatches.friend(ashaPublic)!!.sharedAt)
        // Taken off the list, the same mail (still on the relays) doesn't bring them back.
        TasteMatches.unfollow(ashaPublic)
        assertFalse(TasteMatches.firstSight(relays.waiting.single().id))
    }

    /** A card as 1.13 sent them: the bare code, sealed and not signed. */
    private fun old(card: TasteCard) {
        val me = Schnorr.publicKey(TasteMatches.mailKey().hexToBytes()).toHex()
        TasteMail.read(card.code, me, System.currentTimeMillis())?.let { TasteMatches.received(it, TasteMail.newMid()) }
    }

    @Test fun aStrangerCantTakeAFriendsPlace() {
        TasteMatches.add(card(7, ashaPublic, "Asha"))
        val other = Schnorr.publicKey(TasteMail.newKey()).toHex()
        old(card(7, other, "Not Asha"))
        assertEquals("Asha", TasteMatches.friend(ashaPublic)!!.card!!.name)
        old(TasteMatches.currentCard())
        assertEquals(1, TasteMatches.friends.value.size)
    }

    @Test fun nothingConnectsUnlessAnAnswerMayCome() {
        assertFalse(TasteMatches.expectsMail(System.currentTimeMillis()))
        TasteMatches.given(1_000_000)
        assertTrue(TasteMatches.expectsMail(1_000_000 + 6 * 86_400_000L))
        assertFalse(TasteMatches.expectsMail(1_000_000 + 8 * 86_400_000L))
    }
}
