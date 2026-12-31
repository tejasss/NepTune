package com.opentune.data.match

import com.opentune.data.Http
import com.opentune.data.connect.ConnectGroup
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

/**
 * Short links to a [TasteCard], to send in a message: the card itself waits on NepTune's server for
 * thirty days, sealed, and the link holds where it is and the key to it. The key comes after the `#`
 * and is never sent anywhere, so the server can't read what it keeps.
 *
 * A link is `…/match/#` and [SIZE] letters and digits: the first [ID] say which card, the rest are its
 * key. A code on screen still holds the whole card, and so does a link made when the server can't be
 * had. The website's `match.js` opens these too, for versions of the app that don't know them.
 */
object TasteLinks {
    /** What came of opening a link. */
    sealed interface Opened {
        data class Card(val card: TasteCard) : Opened
        /** Past its thirty days, or never was. */
        data object Gone : Opened
        /** The server couldn't be asked; the link may well be good. */
        data object NoAnswer : Opened
        /** There's something there and it isn't a card, or the key doesn't fit. */
        data object Broken : Opened
    }

    class Reply(val status: Int, val body: String)

    /** Asks the server: a path, and a body when there's something to keep. Null when there's no answer. */
    @Volatile internal var ask: suspend (path: String, body: String?) -> Reply? = ::overHttp
    /** Someone is waiting for the share sheet: past this they get the long link. */
    @Volatile internal var makeMs = 5_000L
    @Volatile internal var openMs = OPEN_MS
    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    /** Nothing is asked of the real server, for tests of the pages. */
    fun cutOff(answer: suspend (path: String, body: String?) -> Reply? = { _, _ -> null }) { ask = answer; made = null }

    private class Made(val card: String, val link: String, val until: Long)
    /** The last one made, given again while the card is the same, so sending it to five friends makes one. */
    private var made: Made? = null
    private val making = Mutex()

    /** The short link for [link], a card's own; [link] itself when one can't be made soon enough, or it isn't a card's. */
    suspend fun toSend(link: String): String {
        if (!link.startsWith(TasteCard.LINK)) return link
        val card = link.removePrefix(TasteCard.LINK)
        return withTimeoutOrNull(makeMs) {
            making.withLock {
                made?.takeIf { it.card == card && it.until - clock() > FRESH_MS }?.link ?: make(card)?.also { made = it }?.link
            }
        } ?: link
    }

    private suspend fun make(card: String): Made? {
        val secret = newSecret()
        val body = buildJsonObject { put("data", toUrl(gcmSeal(key(secret), LABEL, card))) }.toString()
        val reply = ask("links", body)?.takeIf { it.status == 201 } ?: return null
        val said = read(reply) ?: return null
        val id = said.text("id")?.takeIf { it.length == ID && it.all(LETTERS::contains) } ?: return null
        val until = said.text("expiresAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return null
        return Made(card, TasteCard.LINK + id + secret, until)
    }

    /** Whether [text] has a short link in it. A whole card is never this short: see [TasteCard.enough]. */
    fun isIn(text: String?): Boolean = text != null && IN_LINK.containsMatchIn(text)

    /** The card behind the short link in [text]. */
    suspend fun open(text: String): Opened {
        val code = IN_LINK.find(text)?.groupValues?.get(1) ?: return Opened.Broken
        val reply = withTimeoutOrNull(openMs) { ask("links/${code.take(ID)}", null) } ?: return Opened.NoAnswer
        if (reply.status == 404) return Opened.Gone
        if (reply.status != 200) return Opened.NoAnswer
        val sealed = read(reply)?.text("data") ?: return Opened.NoAnswer
        return gcmOpen(key(code.drop(ID)), LABEL, fromUrl(sealed))?.let(TasteCard::decode)?.let(Opened::Card) ?: Opened.Broken
    }

    private fun read(reply: Reply) = runCatching { Json.parseToJsonElement(reply.body) as JsonObject }.getOrNull()
    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    /** Base64 as it goes in an address, which is all the server takes. */
    private fun toUrl(base64: String) = base64.trimEnd('=').replace('+', '-').replace('/', '_')
    private fun fromUrl(sealed: String) = sealed.replace('-', '+').replace('_', '/')

    private fun key(secret: String) = SecretKeySpec(ConnectGroup.hkdf(secret.toByteArray(), LABEL, 32), "AES")
    /** 131 bits, as letters and digits only: nothing a messenger could take for the end of a link or for formatting. */
    private fun newSecret() = String(CharArray(SIZE - ID) { ALPHABET[random.nextInt(ALPHABET.length)] })

    private suspend fun overHttp(path: String, body: String?): Reply? = try {
        runInterruptible(Dispatchers.IO) {
            val request = Request.Builder().url(SERVER + path)
            if (body != null) request.post(body.toRequestBody(JSON))
            client.newCall(request.build()).execute().use { Reply(it.code, it.peekBody(MOST).string()) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private val client by lazy { Http.client.newBuilder().callTimeout(OPEN_MS, TimeUnit.MILLISECONDS).followRedirects(false).build() }

    private const val SERVER = "https://neptune-server-pi.vercel.app/v1/"
    private const val LABEL = "opentune/taste/link/1"
    private const val ID = 10
    private const val SIZE = 32
    private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val OPEN_MS = 12_000L
    /** One with less left than this isn't given out again. */
    private const val FRESH_MS = 25 * 86_400_000L
    private const val MOST = 10_000L
    private val JSON = "application/json".toMediaType()
    private val IN_LINK = Regex("""(?:tejasss\.github\.io/NepTune/match/?#|opentune://match/)([A-Za-z0-9]{$SIZE})(?![A-Za-z0-9_-])""", RegexOption.IGNORE_CASE)
    private val random = SecureRandom()
}
