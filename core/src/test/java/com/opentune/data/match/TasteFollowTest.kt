package com.opentune.data.match

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.match.TasteCard.Taste
import com.opentune.data.match.TasteMail.Message
import com.opentune.data.match.TasteMail.Type
import com.opentune.data.match.TasteMatches.Side
import com.opentune.data.match.TasteMatches.Status
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.toHex
import java.io.File
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Inflater
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/**
 * Who has whose card, from both ends. The app keeps one phone's friends, so each phone here is a
 * folder of its own, opened while it's that phone's turn: every turn is an app started again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TasteFollowTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private var phones = 0

    /** A phone's own storage. */
    private inner class Folder(name: String) : android.content.ContextWrapper(app) {
        private val dir = File(app.cacheDir, "phones/$name").apply { deleteRecursively(); mkdirs() }
        override fun getFilesDir() = dir
        override fun getNoBackupFilesDir() = File(dir, "here").apply { mkdirs() }
    }
    private var now = 1_800_000_000_000L
    private val day = 86_400_000L

    /** Relays shared by every phone: they keep what they're given, and give each only what's under its tag. */
    private val kept = mutableListOf<NostrEvent>()
    private var online = true
    private var connections = 0

    private inner class Relays(filter: JsonObject) : RoomTransport {
        private val tag = (filter["#t"] as JsonArray).single().jsonPrimitive.content
        override val events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 2_000)
        override val connected = MutableStateFlow(0)
        override fun start() {
            connections++
            if (!online) return
            connected.value = 2
            synchronized(kept) { kept.toList() }.filter { e -> e.tags.any { it[0] == "t" && it[1] == tag } && e.tags.first { it[0] == "expiration" }[1].toLong() * 1000 > now }
                .forEach { events.tryEmit(it) }
        }
        override fun publish(event: NostrEvent): Boolean { if (online) synchronized(kept) { kept += event }; return online }
        override fun close() = Unit
    }

    /** One person's phone, and the key their mail comes to. */
    private inner class Phone(val name: String, holding: String? = null) {
        private val storage = Folder("${++phones}-$name")
        val file = File(storage.filesDir, "taste_matches.json")
        /** New, or [holding] a file from elsewhere before the app is ever opened on it (which key it has doesn't matter then). */
        val private: String = if (holding == null) on { TasteMatches.setName(name); TasteMatches.mailKey() } else { file.writeText(holding); "" }
        val key: String = if (private.isEmpty()) "" else public(private)

        /** The app open on this phone, and closed again after. */
        fun <T> on(what: suspend () -> T): T = runBlocking {
            TasteMatches.init(storage)
            try { what() } finally { TasteMailbox.stop(); TasteMatches.save() }
        }

        val card get() = on { TasteMatches.currentCard() }
        fun follows(other: Phone) { val c = other.card; on { TasteMatches.agreeToName(); TasteMatches.follow(c); settle() } }

        /** The Friends page opened for as long as there's anything to send or read. */
        fun check() = on { settle() }

        fun person(key: String) = on { TasteMatches.circle.value.let { it.friends + it.followers + it.following }.firstOrNull { it.key == key } }
        fun side(other: Phone) = person(other.key)?.side
    }

    private suspend fun settle() = kotlinx.coroutines.coroutineScope {
        val open = launch { TasteMailbox.whileOpen() }
        var last: Any? = null; var still = 0
        while (still < 12) {
            delay(25)
            val state = listOf(TasteMatches.exportJson().toString(), synchronized(kept) { kept.size })
            if (state == last && (!online || TasteMatches.nextDue(now) == null)) still++ else { still = 0; last = state }
        }
        open.cancel()
        delay(30)
    }

    private fun public(private: String) = Schnorr.publicKey(private.hexToBytes()).toHex()
    private fun ids(n: Int) = List(n) { TasteCard.unpackId(1_000L + it) }
    private fun cardOf(id: Int, mail: String?, name: String, day: Int = 20_800) =
        TasteCard(id, day, name, List(4) { Taste("Artist $it", 200) }, listOf(Taste("Pop", 255)), ids(8), mail)

    /** Everything that went to [to] since [from], opened with their key. */
    private fun sentTo(to: Phone, from: Int = 0) = synchronized(kept) { kept.toList() }.drop(from).mapNotNull { e -> TasteMail.open(e, to.private, now / 1000) }
    private fun messages(to: Phone, from: Int = 0) = sentTo(to, from).map { TasteMail.read(it, to.key, now, now)!! }

    @Before fun setUp() {
        TasteMailbox.transport = ::Relays
        TasteMailbox.clock = { now }
        TasteMailbox.gatherMs = 5; TasteMailbox.flushMs = 5
        History.addImported((0 until 8).map { PlayRecord(ids(8)[it], "S$it", "Artist ${it % 4}", playedAt = System.currentTimeMillis() - it * 1000) })
    }

    @After fun tearDown() {
        runBlocking { TasteMailbox.stop() }
        History.clear()
        TasteMailbox.clock = System::currentTimeMillis
        TasteMailbox.gatherMs = 1_500; TasteMailbox.flushMs = 1_000
    }

    // ---- Ravi scans Asha's code ----

    @Test fun ashaSeesWhoAddedHerAndRavisTasteStaysHisUntilHeShares() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha)
        assertEquals(Side.FOLLOWING, ravi.side(asha))
        assertEquals(Status.SENT, ravi.person(asha.key)!!.status)

        // His name, number and key, and nothing else: no artist, genre or song of his is anywhere in it.
        val follow = sentTo(asha).single()
        val card = ravi.card
        assertEquals("""{"v":2,"type":"follow","mid":"MID","from":"${ravi.key}","at":$now,"body":"{\"name\":\"Ravi\",\"id\":${card.id}}","sig":"SIG"}""",
            follow.replace(Regex("\"mid\":\"[0-9a-f]{32}\""), "\"mid\":\"MID\"").replace(Regex("\"sig\":\"[0-9a-f]{128}\""), "\"sig\":\"SIG\""))
        (card.artists + card.genres).forEach { assertFalse(it.name in follow) }

        asha.check()
        asha.person(ravi.key)!!.run { assertEquals("Ravi", name); assertEquals(Side.FOLLOWERS, side); assertTrue(fresh); assertNull("no taste, so no match", this.card) }
        asha.on { assertEquals(1, TasteMatches.circle.value.news); TasteMatches.looked(listOf(ravi.key)); assertEquals(0, TasteMatches.circle.value.news) }
        // Only her word that it came makes it Delivered.
        ravi.check()
        assertEquals(Status.DELIVERED, ravi.person(asha.key)!!.status)

        // She asks to follow back; he sees it, puts it off, and shares later.
        var before = kept.size
        asha.on { TasteMatches.followBack(ravi.key); settle() }
        assertEquals(listOf(Type.REQUEST), messages(ravi, before).map { it.type })
        assertTrue(asha.person(ravi.key)!!.requested)
        ravi.check()
        assertTrue(ravi.person(asha.key)!!.wants)
        ravi.on { TasteMatches.notNow(asha.key); assertEquals(0, TasteMatches.circle.value.requests.size) }
        assertTrue("not now sends no card", messages(asha).none { it.type == Type.CARD })
        before = kept.size
        ravi.on { TasteMatches.shareBack(asha.key); settle() }
        assertEquals(card.copy(day = messages(asha, before).single().card!!.day), messages(asha, before).single().card)
        assertEquals(Side.FRIENDS, ravi.side(asha))
        asha.check(); ravi.check()
        assertEquals(Side.FRIENDS, asha.side(ravi))
        assertFalse(asha.person(ravi.key)!!.requested)
        assertEquals(Status.DELIVERED, ravi.person(asha.key)!!.status)
        // Nothing goes on being sent.
        before = kept.size
        asha.check(); ravi.check(); asha.check()
        assertEquals(before, kept.size)
    }

    @Test fun sharingAtOnceMakesThemFriendsAtOnce() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        val code = asha.card
        ravi.on { TasteMatches.agreeToName(); TasteMatches.follow(code); TasteMatches.shareBack(asha.key); settle() }
        asha.check()
        assertEquals(Side.FRIENDS, asha.side(ravi))
        assertEquals(1, asha.on { TasteMatches.circle.value.run { friends.size + followers.size + following.size } })
    }

    @Test fun nothingGoesBeforeTheNameIsAgreedTo() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        val code = asha.card
        ravi.on { assertTrue(TasteMatches.willTell(code)); TasteMatches.follow(code); settle() }
        assertEquals(0, kept.size)
        // Friends from before are told only once it's agreed, and only when added again.
        ravi.on { TasteMatches.agreeToName(); settle() }
        assertEquals(0, kept.size)
        ravi.follows(asha)
        assertEquals(listOf(Type.FOLLOW), messages(asha).map { it.type })
    }

    /** What was shown is what's kept: a name from the account that changes later isn't sent in its place. */
    @Test fun theNameAgreedToIsTheNameSent() {
        val asha = Phone("Asha"); val code = asha.card
        val ravi = Phone("")
        ravi.on {
            TasteMatches.shownName = "Ravi"
            TasteMatches.agreeToName(TasteMatches.myName())
            TasteMatches.shownName = "Someone Else"
            TasteMatches.follow(code); settle()
        }
        TasteMatches.shownName = null
        assertEquals("Ravi", messages(asha).single().name)
    }

    @Test fun bothScanningEachOtherIsOneEntryEach() {
        for (offline in listOf(false, true)) {
            synchronized(kept) { kept.clear() }
            val asha = Phone("Asha"); val ravi = Phone("Ravi")
            online = !offline
            ravi.follows(asha); asha.follows(ravi)
            if (offline) assertEquals(Status.WAITING, ravi.person(asha.key)!!.status)
            online = true
            repeat(2) { ravi.check(); asha.check() }
            for ((me, them) in listOf(ravi to asha, asha to ravi)) {
                assertEquals(Side.FRIENDS, me.side(them))
                assertEquals(1, me.on { TasteMatches.circle.value.run { friends.size + followers.size + following.size } })
            }
        }
    }

    @Test fun scannedTwiceTellsOnceAndLeavingAndComingBackWorks() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha); ravi.follows(asha)
        assertEquals(1, kept.size)
        asha.check(); ravi.check()
        now += 1_000
        ravi.on { TasteMatches.unfollow(asha.key); assertTrue(TasteMatches.friends.value.isEmpty()); settle() }
        asha.check()
        assertNull("gone from her followers though the friend it named was gone from his phone", asha.person(ravi.key))
        now += 1_000
        ravi.follows(asha); asha.check()
        assertEquals(Side.FOLLOWERS, asha.side(ravi))
        // Relays give mail in any order: a phone that reads the lot at once ends the same.
        val late = Phone("Late")
        now += 1_000; ravi.follows(late); now += 1_000; ravi.on { TasteMatches.unfollow(late.key); settle() }; now += 1_000; ravi.follows(late)
        synchronized(kept) { kept.reverse() }
        late.check()
        assertEquals(Side.FOLLOWERS, late.side(ravi))
    }

    @Test fun wordThatNeverLeftIsTakenBackWithoutAWord() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        online = false
        ravi.follows(asha)
        ravi.on { TasteMatches.unfollow(asha.key); assertTrue(TasteMatches.outbox.value.isEmpty()) }
        online = true; ravi.check()
        assertEquals(0, kept.size)
    }

    // ---- What can't be trusted ----

    private fun write(from: Phone, to: Phone, m: Message) = TasteMail.write(m, from.private, to.key)
    private fun Message.changed() = copy(mid = TasteMail.newMid())
    private fun follow(name: String = "Mallory", at: Long = now) = Message(Type.FOLLOW, TasteMail.newMid(), "", at, name, 5)

    @Test fun onlyTheRealSenderToTheRealReaderInTimeIsBelieved() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi"); val mallory = Phone("Mallory")
        val good = write(ravi, asha, follow("Ravi"))
        assertEquals("Ravi", TasteMail.read(good, asha.key, now, now)!!.name)
        // Another's name on it, any part changed, someone else's mail passed on, too old, from the future.
        for (bad in listOf(
            good.replace(ravi.key, mallory.key), good.replace("Ravi", "Rava"), good.replace("follow", "unfollow"), good.replace("\"at\":$now", "\"at\":${now + 1}"),
            good.replace(Regex("\"mid\":\"."), "\"mid\":\"0"), write(ravi, mallory, follow("Ravi")),
            write(ravi, asha, follow(at = now - 9 * day)), write(ravi, asha, follow(at = now + 2 * day)), "{}", "{\"v\":2}", "", "x".repeat(3_000),
        )) if (bad != good) assertNull(bad, TasteMail.read(bad, asha.key, now, now))
        // A card is held to the same.
        val card = write(ravi, asha, Message(Type.CARD, TasteMail.newMid(), "", now, card = cardOf(3, ravi.key, "Ravi")))
        assertTrue(TasteMail.read(card, asha.key, now, now)!!.signed)
        assertNull("signed by someone the card doesn't name", TasteMail.read(write(mallory, asha, Message(Type.CARD, TasteMail.newMid(), "", now, card = cardOf(3, ravi.key, "Ravi"))), asha.key, now, now))
        assertNull("meant for someone else", TasteMail.read(card, mallory.key, now, now))
        val bytes = Base64.getUrlDecoder().decode(card)
        for (at in listOf(bytes.size - 1, bytes.size - 70, bytes.size - 85)) {
            val changed = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf().also { it[at] = (it[at] + 1).toByte() })
            assertNull(TasteMail.read(changed, asha.key, now, now))
        }
        // More than a message holds isn't even opened.
        assertNull(TasteMail.open(TasteMail.seal("x".repeat(9_000), asha.key, now / 1000)!!, asha.private, now / 1000))
    }

    @Test fun nobodyCanSpeakForSomeoneElse() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi"); val mallory = Phone("Mallory")
        ravi.follows(asha)
        val code = asha.card
        ravi.on { TasteMatches.shareBack(asha.key); settle() }
        asha.check()
        val id = ravi.card.id
        asha.on {
            fun hear(text: String) { TasteMail.read(text, asha.key, now, now)?.let { TasteMatches.received(it, TasteMail.newMid(), now) } }
            // Ravi's number under another key: leaves, renames, a card of its own.
            hear(write(mallory, asha, Message(Type.UNFOLLOW, TasteMail.newMid(), "", now + 5, id = id)))
            hear(write(mallory, asha, follow("Fake").copy(id = id, at = now + 5)))
            hear(write(mallory, asha, Message(Type.CARD, TasteMail.newMid(), "", now + 5, card = cardOf(id, mallory.key, "Fake", 30_000))))
            // Ravi's own key, unsigned as 1.13 did: his phone signs, so it isn't his.
            hear(cardOf(id, ravi.key, "Fake", 30_000).code)
            assertEquals("Ravi", TasteMatches.friend(ravi.key)!!.card!!.name)
            assertEquals(Side.FRIENDS, TasteMatches.circle.value.friends.single().side)
        }
        assertNotNull(code)
    }

    @Test fun aMessageCountsOnceAndIsAnsweredEachTimeItsSentAgain() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha); asha.check()
        asha.on { TasteMatches.removeFollower(ravi.key) }
        // The same letter over again (a replay under a new envelope), then a try of his own.
        val text = sentTo(asha).single()
        synchronized(kept) { kept += TasteMail.seal(text, asha.key, now / 1000)!! }
        asha.check()
        assertNull(asha.person(ravi.key))
        assertEquals("answered, so he stops asking", 2, messages(ravi).count { it.type == Type.ACK })
        // An answer names what came and says nothing else.
        val ack = sentTo(ravi).first()
        assertFalse("Asha" in ack)
        assertTrue(Regex("""\{"v":2,"type":"ack","mid":"[0-9a-f]{32}","from":"${asha.key}","at":$now,"body":"\{\\"mid\\":\\"[0-9a-f]{32}\\"}","sig":"[0-9a-f]{128}"}""").matches(ack))
        // And an answer is never answered.
        ravi.check()
        assertEquals(0, messages(asha).count { it.type == Type.ACK })
    }

    @Test fun someoneBlockedIsNeitherHeardNorAnswered() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha); asha.check()
        asha.on { TasteMatches.block(ravi.key) }
        val before = kept.size
        now += 1_000
        ravi.on { TasteMatches.shareBack(asha.key); TasteMatches.resend(asha.key); settle() }
        asha.check()
        assertNull(asha.person(ravi.key))
        assertEquals(0, messages(ravi, before).size)
        asha.on { TasteMatches.unblock(ravi.key); assertTrue(TasteMatches.circle.value.blocked.isEmpty()) }
    }

    @Test fun someoneUnfollowedCantPutThemselvesBack() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha); ravi.on { TasteMatches.shareBack(asha.key); settle() }; asha.check()
        asha.on { TasteMatches.unfollow(ravi.key); settle() }
        now += 1_000
        ravi.on { TasteMatches.shareBack(asha.key); settle() }; asha.check()
        assertEquals("he still has hers", Side.FOLLOWERS, asha.side(ravi))
        // Asked for, it does.
        now += 1_000
        asha.on { TasteMatches.followBack(ravi.key); settle() }; ravi.check()
        ravi.on { if (TasteMatches.circle.value.requests.isNotEmpty()) TasteMatches.shareBack(asha.key); settle() }; asha.check()
        assertEquals(Side.FRIENDS, asha.side(ravi))
    }

    @Test fun aCrowdStopsAtTheLimit() {
        val asha = Phone("Asha")
        asha.on {
            repeat(TasteMatches.MAX_FOLLOWERS + 20) { i -> TasteMatches.received(Message(Type.FOLLOW, "%032x".format(i), "%064x".format(i + 1), now, "N$i", i + 1), "e$i", now) }
            assertEquals(TasteMatches.MAX_FOLLOWERS, TasteMatches.circle.value.followers.size)
            assertTrue(TasteMatches.outbox.value.size <= 100)
        }
        val long = TasteMail.read(write(Phone("X"), asha, follow("A\nvery long name that goes on and on")), asha.key, now, now)!!.name
        assertTrue(long.length <= TasteCard.MAX_NAME && '\n' !in long)
    }

    // ---- Going again, offline and across restarts ----

    @Test fun noAnswerIsAskedAfterEachWeekAndThenLeftToThem() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha)
        repeat(3) { now += day; ravi.check() }
        assertEquals("not before the week's out", 1, kept.size)
        repeat(8) { now += 7 * day; ravi.check() }
        assertEquals("once and four more", 5, kept.size)
        assertEquals(Status.UNANSWERED, ravi.person(asha.key)!!.status)
        // Every try is the same message, so the phone that finds two of them adds him once.
        assertEquals(1, synchronized(kept) { kept.toList() }.map { TasteMail.open(it, asha.private, it.createdAt)!!.substringAfter("\"mid\":\"").take(32) }.distinct().size)
        ravi.on { TasteMatches.resend(asha.key); settle() }
        assertEquals(6, kept.size)
        asha.check(); ravi.check()
        assertEquals(Side.FOLLOWERS, asha.side(ravi)); assertEquals(Status.DELIVERED, ravi.person(asha.key)!!.status)
        now += 30 * day; ravi.check()
        assertEquals("answered, so never again", 7, kept.size)
    }

    @Test fun whatWaitedOfflineGoesAfterARestart() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        online = false
        ravi.follows(asha)
        assertEquals(Status.WAITING, ravi.person(asha.key)!!.status)
        online = true; now += day
        ravi.on { assertTrue(TasteMatches.hasMailToSend(now)); TasteMailbox.visit(now); settle() }
        assertEquals("sent under the name agreed to then", "Ravi", messages(asha).single().name)
    }

    /** The message and that it was read are saved together: a save that fails leaves it to be read again. */
    @Test fun aFailedSaveLosesNobody() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha)
        asha.on {
            // Nothing can be written here.
            val tmp = File(asha.file.path + ".tmp").apply { delete(); mkdirs() }
            settle()
            assertTrue(TasteMatches.circle.value.followers.isEmpty())
            tmp.deleteRecursively()
        }
        assertTrue("and nothing is said to have come", messages(ravi).isEmpty())
        asha.check()
        assertEquals(Side.FOLLOWERS, asha.side(ravi))
    }

    // ---- 1.13 ----

    /** How 1.13 read what it was sent, as it was written there: a code and nothing else. */
    private fun as113(code: String): TasteCard? = runCatching {
        val bytes = Base64.getUrlDecoder().decode(code)
        if (bytes.size < 4 || bytes[0].toInt() != 1) return null
        val inflater = Inflater(true).apply { setInput(bytes, 3, bytes.size - 3) }
        val out = ByteArray(4_096); var n = 0
        while (!inflater.finished()) { val read = inflater.inflate(out, n, out.size - n); if (read == 0) return null; n += read }
        val raw = out.copyOf(n)
        if ((CRC32().apply { update(raw) }.value and 0xFFFF).toInt() != ((bytes[1].toInt() and 0xFF shl 8) or (bytes[2].toInt() and 0xFF))) return null
        TasteCard.decode(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(3 + inflater.totalIn)))
    }.getOrNull()

    @Test fun version113ReadsTheCardAndPassesOverTheRest() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi")
        ravi.follows(asha); ravi.on { TasteMatches.shareBack(asha.key); settle() }
        val texts = sentTo(asha)
        assertEquals(2, texts.size)
        assertEquals("Ravi", texts.mapNotNull(::as113).single().name)
        for (t in listOf(Type.REQUEST, Type.UNFOLLOW, Type.ACK, Type.FOLLOW)) assertNull(as113(write(ravi, asha, Message(t, TasteMail.newMid(), "", now, "Ravi", 1, about = TasteMail.newMid()))))
        // It never says what came, so nothing here claims it did.
        repeat(2) { now += day; ravi.check() }
        assertEquals(Status.SENT, ravi.person(asha.key)!!.status)
    }

    @Test fun aCardFrom113StillMakesAFriend() {
        val asha = Phone("Asha"); val old = TasteMail.newKey().toHex()
        synchronized(kept) { kept += TasteMail.seal(cardOf(77, public(old), "Old Friend").code, asha.key, now / 1000)!! }
        asha.check()
        asha.person(public(old))!!.run { assertEquals(Side.FRIENDS, side); assertEquals("Old Friend", name); assertEquals("nothing was sent, so nothing is claimed", Status.NONE, status) }
        assertEquals("it doesn't answer, and isn't written to", 1, kept.size)
    }

    // ---- Files and backups from before ----

    private val sent = cardOf(1, public("11".repeat(32)), "Sent"); private val alone = cardOf(2, public("12".repeat(32)), "Alone")
    private val waiting = cardOf(3, public("13".repeat(32)), "Waiting"); private val older = cardOf(4, null, "Older")
    private val from113 get() = """{"id":9,"name":"Me","mailKey":"${"21".repeat(32)}","givenAt":5,"outbox":[3],"seen":["a"],"friends":[
        {"code":"${sent.code}","addedAt":1,"sharedAt":2,"asked":true},{"code":"${alone.code}","addedAt":1},
        {"code":"${waiting.code}","addedAt":1,"sharedAt":3,"asked":true},{"code":"${older.code}","addedAt":1}]}"""

    @Test fun friendsFrom113KeepTheirPlacesAndNobodyIsWrittenTo() {
        Phone("Me", from113).on {
        val c = TasteMatches.circle.value
        assertEquals(listOf("Sent"), c.friends.map { it.name })
        assertEquals(setOf("Alone", "Waiting", "Older"), c.following.map { it.name }.toSet())
        fun status(name: String) = (c.friends + c.following).first { it.name == name }.status
        assertEquals(listOf(Status.NONE, Status.NONE, Status.WAITING, Status.UNREACHABLE), listOf("Sent", "Alone", "Waiting", "Older").map(::status))
        assertEquals("only the card that was already waiting", listOf("card" to waiting.mail), TasteMatches.outbox.value.map { it.type to it.to })
        assertFalse(TasteMatches.nameAgreed)
        }
    }

    @Test fun aBackupBringsEveryoneBackAndSendsNothing() {
        val asha = Phone("Asha"); val ravi = Phone("Ravi"); val far = Phone("Far")
        ravi.follows(asha)
        online = false; ravi.follows(far); online = true
        val backup = ravi.on { TasteMatches.exportJson() }
        val before = kept.size
        val fresh = Phone("New")
        fresh.on {
            TasteMatches.importJson(backup)
            assertEquals(setOf("Asha", "Far"), TasteMatches.friends.value.map { it.card!!.name }.toSet())
            settle()
        }
        now += 40 * day; fresh.check()
        assertEquals(before, kept.size)
        // One from 1.13 too.
        fresh.on { TasteMatches.importJson(kotlinx.serialization.json.Json.parseToJsonElement(from113)); assertEquals(4, TasteMatches.friends.value.size); settle() }
        assertEquals(before, kept.size)
        // Android's own backup puts the file on a phone that never had one.
        Phone("Same person", ravi.file.readText()).on {
            assertFalse(TasteMatches.hasMailToSend(now))
            assertEquals(2, TasteMatches.friends.value.size)
        }
        // Put back as it was (a restore that failed partway), what's waiting still goes.
        ravi.on { val same = TasteMatches.exportJson(); TasteMatches.checked(now + 1); TasteMatches.importJson(same); assertTrue(TasteMatches.hasMailToSend(now)) }
    }

    // ---- When it connects ----

    @Test fun itConnectsOnlyForWhoeverGaveOutACode() {
        val asha = Phone("Asha")
        /** How often opening the app connects. */
        fun opened(first: () -> Unit = {}) = asha.on { first(); val before = connections; TasteMailbox.visit(now); delay(150); connections - before }
        assertEquals("never gave one out", 0, opened { assertFalse(TasteMatches.reachable.value) })
        assertEquals(1, opened { TasteMatches.given(now) })
        // Past the week: once a day, however often the app is opened.
        now += 8 * day
        assertEquals(1, opened()); now += day / 24
        assertEquals(0, opened()); now += day
        assertEquals(1, opened())
        assertTrue("and the Friends page always looks", asha.on { TasteMatches.reachable.value })
    }

    @Test fun anOlderCodeCantBeToldAndCantStandInForSomeoneWhoCan() {
        Phone("Me").on {
        TasteMatches.agreeToName()
        TasteMatches.follow(older, now)
        assertEquals(Status.UNREACHABLE, TasteMatches.circle.value.following.single().status)
        assertTrue(TasteMatches.outbox.value.isEmpty())
        // Their newer code is them; an unkeyed copy of its number changes nothing.
        val newer = older.copy(mail = sent.mail, day = older.day + 1)
        TasteMatches.follow(newer, now)
        TasteMatches.follow(older.copy(name = "Fake", day = older.day + 5), now)
        assertEquals(listOf("Older" to sent.mail), TasteMatches.friends.value.map { it.card!!.name to it.key })
        }
    }
}
