package com.opentune.data.match

import com.opentune.data.server.AppServer
import com.opentune.data.server.AppServer.Reply
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.Schnorr
import com.opentune.data.together.toHex
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ServerMailTest {
    private val asha = TasteMail.newKey()
    private val key = Schnorr.publicKey(asha).toHex()
    private val tag = TasteMail.tag(key)
    private val box = CopyOnWriteArrayList<JsonObject>()
    private val quiet = CopyOnWriteArrayList<Boolean>()
    @Volatile private var there = true

    /** As the server's own mail.mjs does, a page of two at a time. */
    private fun server() = AppServer.cutOff { a ->
        val body = a.body
        when {
            !there -> null
            body != null -> { val o = Json.parseToJsonElement(body).jsonObject; box += o.getValue("event").jsonObject; quiet += "quiet" in o; Reply(202, """{"ok":true}""") }
            else -> {
                assertTrue(a.path, a.path.startsWith("mail/$tag?after="))
                val after = a.path.substringAfter('=').toInt()
                val page = box.drop(after).take(2)
                Reply(200, """{"events":[${page.joinToString(",")}],"next":"${after + page.size}","more":${page.size == 2}}""")
            }
        }
    }
    @After fun down() = AppServer.cutOff()

    private fun mail() = ServerMail(tag, every = { 20 }, afterNothing = 20)
    private suspend fun until(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(5) }

    @Test fun whatsSentIsReceivedOnceAndOpens() = runBlocking<Unit> {
        server()
        val from = mail(); val to = mail()
        val got = CopyOnWriteArrayList<NostrEvent>()
        val listening = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { to.events.collect { got += it } }
        from.start(); to.start()
        from.connected.first { it > 0 }
        val sent = List(5) { TasteMail.seal("hello $it", key)!! }
        sent.forEach { assertTrue(from.publish(it)) }
        until { got.size == 5 }
        delay(100)
        assertEquals(5, got.size)
        assertEquals(sent.toSet(), got.toSet())
        assertEquals((0..4).map { "hello $it" }.toSet(), got.map { TasteMail.open(it, asha.toHex()) }.toSet())
        listening.cancel(); from.close(); to.close()
    }

    @Test fun withoutTheServerNothingIsSaidToBeSentAndItComesBack() = runBlocking<Unit> {
        server(); there = false
        val m = mail(); m.start()
        delay(60)
        assertFalse(m.publish(TasteMail.seal("x", key)!!))
        there = true
        withTimeout(5_000) { m.connected.first { it > 0 } }
        assertTrue(m.publish(TasteMail.seal("x", key)!!))
        // Closing the page doesn't lose what was on its way.
        m.close()
        until { box.size == 1 }
    }

    private class Fake : RoomTransport {
        override val events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 8)
        override val connected = MutableStateFlow(0)
        val sent = CopyOnWriteArrayList<NostrEvent>()
        override fun start() = Unit
        override fun publish(event: NostrEvent) = (connected.value > 0).also { if (it) sent += event }
        override fun close() = Unit
    }

    @Test fun aRelayIsWaitedForThenTheServerAloneWillDo() = runBlocking<Unit> {
        val relays = Fake(); val server = Fake()
        val both = BothWays(relays, server, patienceMs = 300)
        both.start()
        server.connected.value = 1
        delay(100)
        assertEquals("an older version looks only at the relays", 0, both.connected.value)
        withTimeout(5_000) { both.connected.first { it == 1 } }
        relays.connected.value = 2
        withTimeout(5_000) { both.connected.first { it == 3 } }
        val e = TasteMail.seal("x", key)!!
        assertTrue(both.publish(e))
        assertEquals(listOf(e), relays.sent); assertEquals(listOf(e), server.sent)
        val got = CopyOnWriteArrayList<NostrEvent>()
        val listening = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { both.events.collect { got += it } }
        relays.events.emit(e); server.events.emit(e)
        until { got.size == 2 }
        listening.cancel(); both.close()
    }

    @Test fun anAnswerSaysNobodyNeedBeWoken() = runBlocking<Unit> {
        server()
        val both = BothWays(Fake().also { it.connected.value = 1 }, mail(), patienceMs = 50)
        both.start()
        withTimeout(5_000) { both.connected.first { it == 2 } }
        both.publish(TasteMail.seal("a", key)!!); until { box.size == 1 }
        both.publish(TasteMail.seal("b", key)!!, quiet = true); until { box.size == 2 }
        assertEquals(listOf(false, true), quiet)
        both.close()
    }

    /** The same key and tag as in the server's push.test.mjs, which works the tag out for itself. */
    @Test fun theServerWorksOutTheSameTag() = assertEquals("00d386e93123bb3320ad9751de1ecce9", TasteMail.tag("a1".repeat(32)))
}
