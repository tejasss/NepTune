package com.opentune.data.match

import com.opentune.data.DebugLog as Log
import com.opentune.data.connect.ConnectGroup
import com.opentune.data.server.AppServer
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RelayPool
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.Together
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.toHex
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * What friends' phones tell each other: that someone was added, a card, a wish for one, that one
 * came, that someone was dropped. A code carries its owner's public key ([TasteCard.mail]);
 * each message is sealed to that key with one made for it alone, so only the owner's phone opens
 * it, not the relays and not anyone else the code was shown to. It waits on the relays ([KIND], a
 * stored event) for [KEEP_DAYS] days, for a friend whose app is closed. Relays see that something
 * waits under a tag, and nothing of who from or what.
 *
 * The envelope says nothing of its sender, so the message inside is signed with the sender's own
 * mail key ([Message]), over everything that matters about it: a public key is all anyone needs to
 * write to someone, and must not be enough to write in another's name.
 */
internal object TasteMail {
    const val KIND = 30078
    const val KEEP_DAYS = 7L
    const val DAY_MS = 86_400_000L
    private const val DAY_S = 86_400L

    /** Where mail for the owner of [publicKey] waits. */
    fun tag(publicKey: String): String = ConnectGroup.hkdf(publicKey.hexToBytes(), "opentune/taste/tag", 16).toHex()

    fun filter(publicKey: String): JsonObject = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(KIND))))
        put("#t", JsonArray(listOf(JsonPrimitive(tag(publicKey)))))
    }

    /** The tag a [filter] asks for. */
    fun tagIn(filter: JsonObject): String = ((filter["#t"] as JsonArray).single() as JsonPrimitive).content

    /** [code] sealed for the owner of [to], or null when that isn't a key. */
    fun seal(code: String, to: String, nowS: Long = System.currentTimeMillis() / 1000): NostrEvent? {
        if (!isKey(to)) return null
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

    // ---- What's inside ----

    enum class Type(val word: String) {
        /** "I have your card": the sender's name, id and key, and nothing of their taste. */
        FOLLOW("follow"),
        /** The sender's card, sent only once they chose to share it. */
        CARD("card"),
        /** "May I have yours?" */
        REQUEST("request"),
        /** "That came", for the one message it names. */
        ACK("ack"),
        /** "I no longer have your card." */
        UNFOLLOW("unfollow"),
    }

    /** One message as read: who it's really [from] is proven by its signature unless it's [signed] = false. */
    data class Message(
        val type: Type,
        /** The same for every try at sending it, so one that comes twice counts once. */
        val mid: String,
        /** The sender's public mail key. */
        val from: String,
        /** When it was written, by the sender's clock. */
        val at: Long,
        val name: String = "",
        val id: Int = 0,
        val card: TasteCard? = null,
        /** For an [Type.ACK], the message that came. */
        val about: String = "",
        /** False only for a card from version 1.13.0, which didn't sign them. */
        val signed: Boolean = true,
    )

    /**
     * [message] as text to [seal]: a small signed object, or for a card its code with the
     * signature after it, where 1.13.0 (which reads a bare code and nothing else) stops reading.
     */
    fun write(message: Message, privateKey: String, to: String): String {
        val me = privateKey.hexToBytes()
        val from = Schnorr.publicKey(me).toHex()
        val content = when (message.type) {
            Type.CARD -> requireNotNull(message.card).code
            Type.FOLLOW, Type.REQUEST -> buildJsonObject { put("name", JsonPrimitive(message.name)); put("id", JsonPrimitive(message.id)) }.toString()
            Type.ACK -> buildJsonObject { put("mid", JsonPrimitive(message.about)) }.toString()
            Type.UNFOLLOW -> ""
        }
        val signature = Schnorr.sign(digest(message.type, message.mid, from, to, message.at, content), me)
        if (message.type == Type.CARD) {
            val tail = ByteBuffer.allocate(TAIL).put(MARK).put(message.mid.hexToBytes()).putLong(message.at).put(signature).array()
            return Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(content) + tail)
        }
        return buildJsonObject {
            put("v", JsonPrimitive(VERSION)); put("type", JsonPrimitive(message.type.word)); put("mid", JsonPrimitive(message.mid))
            put("from", JsonPrimitive(from)); put("at", JsonPrimitive(message.at)); put("body", JsonPrimitive(content))
            put("sig", JsonPrimitive(signature.toHex()))
        }.toString()
    }

    /**
     * What [text] says, for the owner of the public key [me]; null when it isn't a message, isn't
     * from who it says, was meant for someone else, was changed on the way, or is past its time.
     * [sentAt] is the envelope's own time, all there is to go by for a card from 1.13.0.
     */
    fun read(text: String, me: String, sentAt: Long, now: Long = System.currentTimeMillis()): Message? = runCatching {
        if (text.startsWith("{")) readTyped(text, me, now) else readCard(text, me, sentAt, now)
    }.getOrNull()

    private fun readTyped(text: String, me: String, now: Long): Message? {
        if (text.length > MOST_TYPED) return null
        val o = json.parseToJsonElement(text) as? JsonObject ?: return null
        fun word(k: String) = o[k]?.jsonPrimitive?.contentOrNull
        if (o["v"]?.jsonPrimitive?.intOrNull != VERSION) return null
        val type = Type.entries.firstOrNull { it.word == word("type") && it != Type.CARD } ?: return null
        val mid = word("mid")?.takeIf(::isMid) ?: return null
        val from = word("from")?.takeIf(::isKey) ?: return null
        val at = o["at"]?.jsonPrimitive?.longOrNull?.takeIf { inTime(it, now) } ?: return null
        val content = word("body") ?: return null
        if (!Schnorr.verify(digest(type, mid, from, me, at, content), from.hexToBytes(), word("sig")!!.hexToBytes())) return null
        val body = if (content.isEmpty()) null else json.parseToJsonElement(content) as? JsonObject
        fun said(k: String) = body?.get(k)?.jsonPrimitive
        return when (type) {
            Type.FOLLOW, Type.REQUEST -> Message(type, mid, from, at, name = TasteCard.tidyName(said("name")?.contentOrNull.orEmpty()), id = said("id")?.intOrNull ?: 0)
            Type.ACK -> Message(type, mid, from, at, about = said("mid")?.contentOrNull?.takeIf(::isMid) ?: return null)
            else -> Message(type, mid, from, at)
        }
    }

    private fun readCard(text: String, me: String, sentAt: Long, now: Long): Message? {
        val bytes = Base64.getUrlDecoder().decode(text)
        val split = bytes.size - TAIL
        val tail = if (split > 0) ByteBuffer.wrap(bytes, split, TAIL) else null
        if (tail == null || ByteArray(MARK.size).also(tail::get).contentEquals(MARK).not()) {
            val card = TasteCard.decode(text) ?: return null
            return Message(Type.CARD, "", card.mail?.takeIf(::isKey) ?: return null, sentAt, card.name, card.id, card, signed = false)
        }
        val mid = ByteArray(16).also(tail::get).toHex()
        val at = tail.getLong().takeIf { inTime(it, now) } ?: return null
        val signature = ByteArray(64).also(tail::get)
        val code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(split))
        val card = TasteCard.decode(code) ?: return null
        // The card names its own sender: the key in it is the one that must have signed.
        val from = card.mail?.takeIf(::isKey) ?: return null
        if (!Schnorr.verify(digest(Type.CARD, mid, from, me, at, code), from.hexToBytes(), signature)) return null
        return Message(Type.CARD, mid, from, at, card.name, card.id, card)
    }

    /** What's signed: every field with its length before it, so none can be read as part of the next. */
    private fun digest(type: Type, mid: String, from: String, to: String, at: Long, content: String): ByteArray {
        val label = MessageDigest.getInstance("SHA-256").digest(LABEL.toByteArray())
        val all = ByteArrayOutputStream()
        DataOutputStream(all).run {
            // Hashed twice over, as BIP-340 does its own labels: nothing signed for the relays or a room starts this way.
            write(label); write(label)
            for (part in listOf(type.word, mid, from, to, at.toString(), content)) { val b = part.toByteArray(); writeInt(b.size); write(b) }
        }
        return MessageDigest.getInstance("SHA-256").digest(all.toByteArray())
    }

    /** Written within the time relays keep mail (a day over, for clocks that differ), and not in the future. */
    private fun inTime(at: Long, now: Long) = now - at <= (KEEP_DAYS + 1) * DAY_MS && at - now <= DAY_MS

    fun isKey(s: String) = KEY.matches(s)
    private fun isMid(s: String) = MID.matches(s)
    fun newMid(): String = ByteArray(16).also(random::nextBytes).toHex()

    fun newKey(): ByteArray = generateSequence { ByteArray(32).also(random::nextBytes) }.first { runCatching { Schnorr.publicKey(it) }.isSuccess }

    private fun key(shared: ByteArray) = SecretKeySpec(ConnectGroup.hkdf(shared, "opentune/taste/key", 32), "AES")
    private const val VERSION = 2
    private const val LABEL = "opentune/taste/message/2"
    private val MARK = byteArrayOf(0x4E, 0x54, VERSION.toByte())
    /** After a card: the mark, the message's id, its time and the signature. */
    private const val TAIL = 3 + 16 + 8 + 64
    private const val MOST = 8_000
    private const val MOST_TYPED = 1_000
    private val KEY = Regex("[0-9a-f]{64}")
    private val MID = Regex("[0-9a-f]{32}")
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
}

/**
 * Sends the messages waiting to go and takes in the ones that came, over the same relays rooms
 * use and through NepTune's server ([ServerMail]). Connected only while a Friends page is open ([whileOpen]), and for a moment as the app
 * comes up when something may be waiting ([visit]).
 */
object TasteMailbox {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val holders = MutableStateFlow(0)
    private var loop: kotlinx.coroutines.Job? = null
    private var visiting: kotlinx.coroutines.Job? = null
    /** The public relays, and NepTune's server beside them: each has what the other missed. */
    internal var transport: (JsonObject) -> RoomTransport = { filter -> BothWays(RelayPool(Together.RELAYS, filter), ServerMail(TasteMail.tagIn(filter))) }
    internal var clock: () -> Long = System::currentTimeMillis
    private var visitedAt = 0L

    /** From here on nothing leaves the phone: for tests of the app's pages, whose invented people aren't the relays' to carry. */
    @androidx.annotation.VisibleForTesting
    fun cutOff() { transport = { Nowhere } }
    private object Nowhere : RoomTransport {
        override val events = kotlinx.coroutines.flow.MutableSharedFlow<NostrEvent>()
        override val connected = MutableStateFlow(0)
        override fun start() = Unit
        override fun publish(event: NostrEvent) = false
        override fun close() = Unit
    }

    internal fun init() {
        loop?.cancel()
        loop = scope.launch { holders.map { it > 0 }.distinctUntilChanged().collectLatest { if (it) run() } }
    }

    /** Stays connected until cancelled: for a page whose code a friend may be scanning now. */
    suspend fun whileOpen() {
        holders.update { it + 1 }
        try { awaitCancellation() } finally { holders.update { it - 1 } }
    }

    /**
     * Looks once, as the app opens: when something still has to go, when a code given out lately
     * may have been answered, and otherwise once a day for as long as anyone has a code of this
     * phone's (links live longer than a week). Someone who never gave one out is never connected.
     */
    fun visit(now: Long = clock()) {
        val due = TasteMatches.hasMailToSend(now)
        val lately = TasteMatches.expectsMail(now) && now - visitedAt >= VISIT_EVERY_MS
        if (!due && !lately && !TasteMatches.dailyCheckDue(now)) return
        visitedAt = now
        // The one before is let go only once this one holds on, so there's never a gap to reconnect over.
        val before = visiting
        visiting = scope.launch(start = CoroutineStart.UNDISPATCHED) { kotlinx.coroutines.withTimeoutOrNull(VISIT_MS) { whileOpen() } }
        before?.cancel()
    }

    /**
     * Fetches what has come, for a phone woken for it, and answers it: what's new in it, once it's all in
     * and answered, or after [most] at the latest.
     */
    suspend fun fetch(most: Long): List<TasteMatches.Arrival> = coroutineScope {
        val news = java.util.concurrent.CopyOnWriteArrayList<TasteMatches.Arrival>()
        val listening = launch(start = CoroutineStart.UNDISPATCHED) { TasteMatches.arrivals.collect { news += it } }
        val open = launch(start = CoroutineStart.UNDISPATCHED) { whileOpen() }
        kotlinx.coroutines.withTimeoutOrNull(most) {
            // More may be right behind the first, and the answers have to get out.
            while (news.isEmpty()) delay(100)
            delay(gatherMs)
            while (TasteMatches.hasMailToSend(clock())) delay(100)
        }
        open.cancel(); listening.cancel()
        news.toList()
    }

    /** Asks NepTune's server to wake this phone, by Google's [token] for it, when mail comes; or not to any more. */
    suspend fun askForWaking(token: String, on: Boolean): Boolean {
        val tags = listOf(listOf("token", token), listOf("do", if (on) "on" else "off"))
        val event = NostrEvent.signed(TasteMatches.mailKey().hexToBytes(), WAKING_KIND, tags, "opentune/push/1", clock() / 1000)
        return AppServer.ask(AppServer.Ask("POST", "push", buildJsonObject { put("event", event.toJson()) }.toString()))?.status == 200
    }

    /** Everything under way let go, as when the app is closed: for tests, which open it again. */
    internal suspend fun stop() {
        visiting?.cancelAndJoin(); loop?.cancelAndJoin()
        visitedAt = 0
    }

    private suspend fun run(): Unit = coroutineScope {
        val privateKey = TasteMatches.mailKey()
        val me = Schnorr.publicKey(privateKey.hexToBytes()).toHex()
        TasteMatches.checked(clock())
        val relays = transport(TasteMail.filter(me))
        try {
            // Listening before it connects: what waits there comes at once.
            launch(start = CoroutineStart.UNDISPATCHED) {
                var opened = 0
                relays.events.collect { e ->
                    if (!TasteMatches.firstSight(e.id)) return@collect
                    // Opening one costs a little work; a code posted in public can't be made to cost more.
                    if (++opened > MOST_AT_ONCE) return@collect
                    val now = clock()
                    val message = TasteMail.open(e, privateKey, now / 1000)?.let { TasteMail.read(it, me, e.createdAt * 1000, now) } ?: return@collect
                    TasteMatches.received(message, e.id, now)
                }
            }
            relays.start()
            // Not collectLatest: what's sent changes the list itself, and starting over then could
            // send a message twice, or cut one off before it was written down as sent.
            TasteMatches.outbox.collect { send(relays, privateKey) }
        } finally { relays.close() }
    }

    private suspend fun send(relays: RoomTransport, privateKey: String) {
        var gathered = false
        while (true) {
            val next = TasteMatches.nextDue(clock()) ?: return
            relays.connected.first { it > 0 }
            // A moment for more than the quickest relay, so it waits in more than one place.
            if (!gathered) { delay(gatherMs); gathered = true; continue }
            val now = clock()
            val event = TasteMatches.message(next, now)?.let { TasteMail.write(it, privateKey, next.to) }?.let { TasteMail.seal(it, next.to, now / 1000) }
            if (event == null) { TasteMatches.unsendable(next.mid); continue }
            // Only news is worth waking a phone for: not an answer, nor someone leaving.
            val quiet = next.type == TasteMail.Type.ACK.word || next.type == TasteMail.Type.UNFOLLOW.word
            if (!relays.publish(event, quiet)) { Log.w("TasteMail", "No relay took a message; it goes next time"); delay(gatherMs); gathered = false; continue }
            // Seen through even if the app is leaving: a moment to get out, then written down as sent.
            withContext(NonCancellable) { delay(flushMs); TasteMatches.tried(next.mid, clock()) }
        }
    }

    /** Seen only by NepTune's server, never by a relay. */
    private const val WAKING_KIND = 22781
    private const val VISIT_MS = 25_000L
    private const val VISIT_EVERY_MS = 5 * 60_000L
    private const val MOST_AT_ONCE = 500
    /** How long the relays get to connect, and a message to leave. */
    internal var gatherMs = 1_500L
    internal var flushMs = 1_000L
}
