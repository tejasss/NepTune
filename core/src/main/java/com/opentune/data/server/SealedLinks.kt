package com.opentune.data.server

import com.opentune.data.connect.ConnectGroup
import com.opentune.data.server.AppServer.Ask
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.time.Instant
import javax.crypto.spec.SecretKeySpec

/**
 * Short links to something too long for one. It waits on NepTune's server for thirty days, sealed, and
 * the link holds where it is and the key to it. The key comes after the `#` and is never sent anywhere,
 * so the server can't read what it keeps.
 *
 * A link is `…/[page]/#` and 32 letters and digits: the first ten say which, the rest are its key.
 * The website opens these too, in `site/assets/sealed.js`.
 */
class SealedLinks(private val page: String, private val label: String) {
    sealed interface Opened {
        data class Text(val text: String) : Opened
        /** Past its thirty days, or never was. */
        data object Gone : Opened
        /** The server couldn't be asked; the link may well be good. */
        data object NoAnswer : Opened
        /** What's there doesn't open with this key. */
        data object Broken : Opened
    }

    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    /** Someone is waiting for the share sheet: past this they get whatever does without the server. */
    @Volatile internal var makeMs = 5_000L
    @Volatile internal var openMs = 12_000L

    private class Made(val text: String, val link: String, val until: Long, val by: Int = AppServer.which)
    /** The last one made, given again while the text is the same, so sending it to five friends makes one. */
    private var made: Made? = null
    private val making = Mutex()

    /** A link to [text], or null when one can't be made soon enough. */
    suspend fun make(text: String): String? = withTimeoutOrNull(makeMs) {
        making.withLock {
            made?.takeIf { it.text == text && it.by == AppServer.which && it.until - clock() > FRESH_MS }?.link ?: keep(text)?.also { made = it }?.link
        }
    }

    private suspend fun keep(text: String): Made? {
        val secret = String(CharArray(SIZE - ID) { ALPHABET[random.nextInt(ALPHABET.length)] })
        val sealed = gcmSeal(key(secret), label, text).toUrl()
        if (sealed.length > MOST) return null
        val reply = AppServer.ask(Ask("POST", "links", buildJsonObject { put("data", sealed) }.toString()))?.takeIf { it.status == 201 } ?: return null
        val id = reply.text("id")?.takeIf { it.length == ID && it.all(ALPHABET::contains) } ?: return null
        val until = reply.text("expiresAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return null
        return Made(text, "$SITE$page/#$id$secret", until)
    }

    private val inLink = Regex("""(?:tejasss\.github\.io/NepTune/$page/?#|opentune://$page/)([A-Za-z0-9]{$SIZE})(?![A-Za-z0-9_-])""", RegexOption.IGNORE_CASE)

    /** Whether [text] has one of these links in it. */
    fun isIn(text: String?): Boolean = text != null && inLink.containsMatchIn(text)

    /** What's behind the link in [text]. */
    suspend fun open(text: String): Opened {
        val code = inLink.find(text)?.groupValues?.get(1) ?: return Opened.Broken
        val reply = withTimeoutOrNull(openMs) { AppServer.ask(Ask("GET", "links/${code.take(ID)}")) } ?: return Opened.NoAnswer
        if (reply.status == 404) return Opened.Gone
        if (reply.status != 200) return Opened.NoAnswer
        val sealed = reply.text("data") ?: return Opened.NoAnswer
        return gcmOpen(key(code.drop(ID)), label, sealed.fromUrl())?.let(Opened::Text) ?: Opened.Broken
    }

    private fun key(secret: String) = SecretKeySpec(ConnectGroup.hkdf(secret.toByteArray(), label, 32), "AES")

    internal companion object {
        const val SITE = "https://tejasss.github.io/NepTune/"
        private const val ID = 10
        private const val SIZE = 32
        /** Letters and digits only: nothing a messenger could take for the end of a link or for formatting. The key's 22 are 131 bits. */
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        /** One with less left than this isn't given out again. */
        private const val FRESH_MS = 25 * 86_400_000L
        /** What the server takes. */
        private const val MOST = 40_000
        private val random = SecureRandom()

        /** Base64 as it goes in an address, which is all the server takes. */
        fun String.toUrl() = trimEnd('=').replace('+', '-').replace('/', '_')
        fun String.fromUrl() = replace('-', '+').replace('_', '/')
    }
}
