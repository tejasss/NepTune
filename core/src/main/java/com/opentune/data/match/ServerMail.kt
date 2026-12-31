package com.opentune.data.match

import com.opentune.data.server.AppServer
import com.opentune.data.server.AppServer.Ask
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Friends' mail by way of NepTune's server: the same sealed events the relays carry, so it learns no
 * more than they do. It answers at once and keeps everything it takes, where a relay may be slow, full
 * or blocked. Asked every few seconds while a Friends page is open, less often after a while.
 */
internal class ServerMail(
    private val tag: String,
    private val every: (asked: Int) -> Long = { if (it < 30) 4_000L else 15_000L },
    private val afterNothing: Long = 10_000L,
) : RoomTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override val events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
    override val connected = MutableStateFlow(0)

    override fun start() {
        scope.launch {
            var after = "0"
            var asked = 0
            while (true) {
                val reply = AppServer.ask(Ask("GET", "mail/$tag?after=$after"))?.takeIf { it.status == 200 }
                val found = reply?.json?.get("events") as? JsonArray
                if (found == null) { connected.value = 0; delay(afterNothing); continue }
                connected.value = 1
                found.forEach { e -> (e as? JsonObject)?.let(NostrEvent::parse)?.let { events.emit(it) } }
                reply.text("next")?.takeIf(NUMBER::matches)?.let { after = it }
                if ((reply.json?.get("more") as? JsonPrimitive)?.booleanOrNull != true) delay(every(asked++))
            }
        }
    }

    /** On its way, if the server was there a moment ago. Seen through though the page closes. */
    override fun publish(event: NostrEvent) = publish(event, quiet = false)
    override fun publish(event: NostrEvent, quiet: Boolean): Boolean {
        if (connected.value == 0) return false
        val body = buildJsonObject { put("event", event.toJson()); if (quiet) put("quiet", true) }.toString()
        outgoing.launch { AppServer.ask(Ask("POST", "mail", body)) ?: run { delay(2_000); AppServer.ask(Ask("POST", "mail", body)) } }
        return true
    }

    override fun close() { scope.cancel(); connected.value = 0 }

    private companion object {
        val outgoing = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val NUMBER = Regex("""\d{1,18}""")
    }
}

/**
 * The relays and the server at once. What comes by both is the same event, taken once by its id
 * (`TasteMatches.firstSight`). Sending waits for a relay, since a friend's older version looks nowhere
 * else, but only for [patienceMs]: where relays are blocked the server is the one way there is.
 */
internal class BothWays(private val relays: RoomTransport, private val server: RoomTransport, private val patienceMs: Long = 8_000L) : RoomTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override val events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
    override val connected = MutableStateFlow(0)

    override fun start() {
        val waited = MutableStateFlow(false)
        // Listening before either connects, so nothing that comes at once is missed.
        for (way in listOf(relays, server)) scope.launch(start = CoroutineStart.UNDISPATCHED) { way.events.collect { events.emit(it) } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(relays.connected, server.connected, waited) { r, s, w -> if (r > 0 || w) r + s else 0 }.collect { connected.value = it }
        }
        scope.launch { delay(patienceMs); waited.value = true }
        relays.start()
        server.start()
    }

    override fun publish(event: NostrEvent) = publish(event, quiet = false)
    override fun publish(event: NostrEvent, quiet: Boolean): Boolean {
        val byRelay = relays.publish(event, quiet)
        val byServer = server.publish(event, quiet)
        return byRelay || byServer
    }

    override fun close() { scope.cancel(); relays.close(); server.close(); connected.value = 0 }
    override val heardAt: Long get() = maxOf(relays.heardAt, server.heardAt)
    override fun wake() { relays.wake(); server.wake() }
}
