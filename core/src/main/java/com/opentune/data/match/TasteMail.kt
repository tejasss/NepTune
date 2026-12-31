package com.opentune.data.match

import com.opentune.data.DebugLog as Log
import com.opentune.data.connect.ConnectGroup
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RelayPool
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.Together
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.toHex
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A card sent back to the friend whose code was scanned, so the match shows on both phones. A
 * code carries its owner's public key ([TasteCard.mail]); the reply is sealed to that key with
 * one made for this message alone, so only the owner's phone opens it, not the relays and not
 * anyone else the code was shown to. It waits on the relays ([KIND], a stored event) for
 * [KEEP_DAYS] days, for a friend whose app is closed. Relays see that something waits under a
 * tag, and nothing of who from or what.
 */
internal object TasteMail {
    const val KIND = 30078
    const val KEEP_DAYS = 7L
    private const val DAY_S = 86_400L

    /** Where mail for the owner of [publicKey] waits. */
    fun tag(publicKey: String): String = ConnectGroup.hkdf(publicKey.hexToBytes(), "opentune/taste/tag", 16).toHex()

    fun filter(publicKey: String): JsonObject = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(KIND))))
        put("#t", JsonArray(listOf(JsonPrimitive(tag(publicKey)))))
    }

    /** [code] sealed for the owner of [to], or null when that isn't a key. */
    fun seal(code: String, to: String, nowS: Long = System.currentTimeMillis() / 1000): NostrEvent? {
        val once = newKey()
        val shared = Schnorr.sharedSecret(once, to.hexToBytes()) ?: return null
        val tag = tag(to)
        val tags = listOf(listOf("d", ByteArray(16).also(random::nextBytes).toHex()), listOf("t", tag), listOf("expiration", (nowS + KEEP_DAYS * DAY_S).toString()))
        return NostrEvent.signed(once, KIND, tags, gcmSeal(key(shared), tag, code), nowS)
    }

    /** The code in [event], when it's for the owner of [privateKey] and not past its time. */
    fun open(event: NostrEvent, privateKey: String, nowS: Long = System.currentTimeMillis() / 1000): String? {
        val mine = privateKey.hexToBytes()
        val tag = tag(Schnorr.publicKey(mine).toHex())
        if (event.kind != KIND || event.tags.none { it.size >= 2 && it[0] == "t" && it[1] == tag }) return null
        if (event.content.length > MOST || nowS - event.createdAt > (KEEP_DAYS + 1) * DAY_S) return null
        val shared = runCatching { Schnorr.sharedSecret(mine, event.pubkey.hexToBytes()) }.getOrNull() ?: return null
        return gcmOpen(key(shared), tag, event.content)
    }

    fun newKey(): ByteArray = generateSequence { ByteArray(32).also(random::nextBytes) }.first { runCatching { Schnorr.publicKey(it) }.isSuccess }

    private fun key(shared: ByteArray) = SecretKeySpec(ConnectGroup.hkdf(shared, "opentune/taste/key", 32), "AES")
    private const val MOST = 8_000
    private val random = SecureRandom()
}

/**
 * Sends the cards waiting to go and takes in the ones that came, over the same relays rooms
 * use. Connected only while a page with codes is open ([whileOpen]), and for a moment as the
 * app comes up when something may be waiting ([visit]).
 */
object TasteMailbox {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val holders = MutableStateFlow(0)
    internal var transport: (JsonObject) -> RoomTransport = { RelayPool(Together.RELAYS, it) }
    private var visitedAt = 0L

    internal fun init() {
        scope.launch { holders.map { it > 0 }.distinctUntilChanged().collectLatest { if (it) run() } }
    }

    /** Stays connected until cancelled: for a page whose code a friend may be scanning now. */
    suspend fun whileOpen() {
        holders.update { it + 1 }
        try { awaitCancellation() } finally { holders.update { it - 1 } }
    }

    /** Looks once, when a code given out lately may have been answered or a card still has to go. */
    fun visit(now: Long = System.currentTimeMillis()) {
        if (!TasteMatches.expectsMail(now) || now - visitedAt < VISIT_EVERY_MS && !TasteMatches.hasMailToSend) return
        visitedAt = now
        scope.launch { kotlinx.coroutines.withTimeoutOrNull(VISIT_MS) { whileOpen() } }
    }

    private suspend fun run(): Unit = coroutineScope {
        val privateKey = TasteMatches.mailKey()
        val relays = transport(TasteMail.filter(Schnorr.publicKey(privateKey.hexToBytes()).toHex()))
        try {
            // Listening before it connects: what waits there comes at once.
            launch(start = CoroutineStart.UNDISPATCHED) {
                relays.events.collect { e ->
                    if (!TasteMatches.firstSight(e.id)) return@collect
                    TasteMail.open(e, privateKey)?.let { TasteMatches.received(TasteCard.decode(it)) }
                }
            }
            relays.start()
            TasteMatches.outbox.collectLatest { waiting ->
                for (id in waiting) {
                    val to = TasteMatches.friend(id)?.card?.mail
                    val event = to?.let { TasteMail.seal(TasteMatches.currentCard().code, it) }
                    if (event == null) { TasteMatches.sent(id); continue }
                    relays.connected.first { it > 0 }
                    // A moment for more than the quickest relay, so it waits in more than one place.
                    delay(GATHER_MS)
                    if (relays.publish(event)) { delay(FLUSH_MS); TasteMatches.sent(id) } else Log.w("TasteMail", "No relay took a card; it goes next time")
                }
            }
        } finally { relays.close() }
    }

    private const val VISIT_MS = 25_000L
    private const val VISIT_EVERY_MS = 5 * 60_000L
    internal const val GATHER_MS = 1_500L
    private const val FLUSH_MS = 1_000L
}
