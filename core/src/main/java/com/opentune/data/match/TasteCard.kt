package com.opentune.data.match

import com.opentune.data.history.PlayRecord
import com.opentune.data.history.Wrapped
import com.opentune.data.isYouTubeId
import com.opentune.data.library.HiddenList
import com.opentune.data.library.SongRef
import com.opentune.data.metadata.ArtistGenres
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.toHex
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * One person's taste in brief, small enough for a QR code: a name, the artists, genres and songs
 * they play most. It's the whole of what Taste Match hands to a friend: the code holds it all, so
 * showing one takes no account, no server and no connection. (A link sent in a message is made
 * short with the help of a server that can't read it: see [TasteLinks].)
 *
 * Of the listening itself it says only what's most played and roughly how those compare, never
 * when anything was played or how many times.
 */
data class TasteCard(
    /** A random number made on this phone, so a friend's newer code replaces their older one. */
    val id: Int,
    /** The day it was made, counted from 1970. */
    val day: Int,
    val name: String,
    /** Most played first. [Taste.weight] is 1..255, 255 for the most played. */
    val artists: List<Taste>,
    val genres: List<Taste>,
    /** YouTube ids, most played first. */
    val songs: List<String>,
    /** The key a friend's card is sealed to on its way back (see [TasteMail]), in hex; null from versions before that. */
    val mail: String? = null,
) {
    data class Taste(val name: String, val weight: Int)

    /** Enough to say something about: a few artists and a few songs. */
    val enough: Boolean get() = artists.size >= MIN_ARTISTS && songs.size >= MIN_SONGS

    /** The code: what the link carries after its `#`. */
    val code: String by lazy { encode(this) }
    val link: String get() = LINK + code

    companion object {
        const val LINK = "https://tejasss.github.io/NepTune/match/#"
        const val MAX_NAME = 24
        const val MIN_ARTISTS = 3
        const val MIN_SONGS = 5
        internal const val MAX_ARTISTS = 15
        internal const val MAX_GENRES = 5
        internal const val MAX_SONGS = 24
        private const val MAX_WORD = 32
        private const val VERSION = 1
        /** More than a full card takes; anything that unpacks to more isn't one. */
        private const val MAX_BYTES = 4_096
        private const val DAY = 24 * 60 * 60 * 1000L
        /** A play counts half as much for every two months gone by. */
        private const val HALF_LIFE_DAYS = 60.0
        private const val LIKED = 0.5
        /** One artist's songs don't fill the list. */
        private const val SONGS_PER_ARTIST = 3

        /** Control characters, line breaks and marks that turn text round. Not the joiners emoji and Indic scripts are written with. */
        private val UNSEEN = Regex("""[\p{Cc}\p{Zl}\p{Zp}\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]""")
        private val IN_LINK = Regex("""(?:tejasss\.github\.io/NepTune/match/?#|opentune://match/)([A-Za-z0-9_-]{16,2000})""", RegexOption.IGNORE_CASE)

        /** The card in [text], a link on its own or in a message around it; null when there's none that reads. */
        fun find(text: String?): TasteCard? = text?.let { IN_LINK.find(it) }?.let { decode(it.groupValues[1]) }

        /** Whether [text] has a Taste Match link in it, readable or cut short. */
        fun looksLike(text: String?): Boolean = text != null && IN_LINK.containsMatchIn(text)

        /**
         * The card for a phone's own listening. Songs and artists marked not to be suggested stay
         * out of it, and so does what isn't on YouTube Music (the phone's own files, radio), which
         * a friend couldn't play.
         */
        fun of(
            id: Int,
            name: String,
            allRecords: List<PlayRecord>,
            liked: List<SongRef>,
            genreOf: (String) -> String?,
            hidden: HiddenList = HiddenList.EMPTY,
            now: Long = System.currentTimeMillis(),
            mail: String? = null,
        ): TasteCard {
            val artists = LinkedHashMap<String, Tally>()
            val songs = LinkedHashMap<String, Tally>()
            fun add(videoId: String, artist: String, weight: Double) {
                val main = Wrapped.mainArtist(artist)
                val key = ArtistGenres.key(main)
                if (key.isNotEmpty()) artists.getOrPut(key) { Tally(main) }.weight += weight
                if (packId(videoId) != null) songs.getOrPut(videoId) { Tally(key) }.weight += weight
            }
            hidden.records(allRecords).forEach { r ->
                if (!isYouTubeId(r.videoId)) return@forEach
                val days = ((now - r.playedAt).coerceAtLeast(0) / DAY).toDouble()
                add(r.videoId, r.artist, 0.5.pow(days / HALF_LIFE_DAYS))
            }
            liked.forEach { if (isYouTubeId(it.videoId) && !hidden.hides(it.videoId, it.artist)) add(it.videoId, it.artist, LIKED) }

            val genres = LinkedHashMap<String, Tally>()
            artists.values.forEach { a -> genreOf(a.name)?.let { g -> genres.getOrPut(g) { Tally(g) }.weight += a.weight } }
            val perArtist = HashMap<String, Int>()
            return TasteCard(
                id = id,
                day = (now / DAY).toInt(),
                name = tidyName(name),
                artists = weighed(artists.values, MAX_ARTISTS),
                genres = weighed(genres.values, MAX_GENRES),
                songs = songs.entries.sortedByDescending { it.value.weight }
                    .filter { perArtist.merge(it.value.name, 1, Int::plus)!! <= SONGS_PER_ARTIST }
                    .take(MAX_SONGS).map { it.key },
                mail = mail,
            )
        }

        private class Tally(val name: String, var weight: Double = 0.0)

        private fun weighed(all: Collection<Tally>, max: Int): List<Taste> {
            val top = all.sortedByDescending { it.weight }.take(max)
            val most = top.firstOrNull()?.weight?.takeIf { it > 0 } ?: return emptyList()
            return top.map { Taste(cut(it.name, MAX_WORD), (it.weight / most * 255).roundToInt().coerceIn(1, 255)) }
        }

        /** A name fit to show: one line, no control characters, not too long. Codes come from anyone. */
        fun tidyName(name: String): String =
            cut(name.replace(UNSEEN, " ").replace(Regex("""\s+"""), " ").trim(), MAX_NAME)

        /** At most [max] characters, not splitting one written as two (an emoji). */
        private fun cut(s: String, max: Int): String {
            if (s.length <= max) return s
            return s.take(if (s[max - 1].isHighSurrogate()) max - 1 else max).trim()
        }

        // ---- The code: version, a check, then the card packed and deflated ----

        private fun encode(card: TasteCard): String {
            val body = ByteArrayOutputStream()
            DataOutputStream(body).run {
                writeInt(card.id)
                writeShort(card.day)
                word(card.name)
                for (list in listOf(card.artists, card.genres)) {
                    writeByte(list.size)
                    list.forEach { word(it.name); writeByte(it.weight) }
                }
                val songs = card.songs.mapNotNull(::packId)
                writeByte(songs.size)
                songs.forEach(::writeLong)
                // Last, where a version that doesn't know of it stops reading.
                card.mail?.let { write(it.hexToBytes()) }
            }
            val raw = body.toByteArray()
            val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
            val packed = ByteArray(raw.size + 64)
            val size = try {
                deflater.setInput(raw)
                deflater.finish()
                deflater.deflate(packed)
            } finally { deflater.end() }
            val out = ByteArrayOutputStream()
            out.write(VERSION)
            check(raw).let { out.write(it ushr 8); out.write(it) }
            out.write(packed, 0, size)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
        }

        /** [code] read back, or null when it's cut short, changed, or from a newer version. */
        fun decode(code: String): TasteCard? = runCatching {
            val bytes = Base64.getUrlDecoder().decode(code)
            if (bytes.size < 4 || bytes[0].toInt() != VERSION) return null
            val raw = inflate(bytes, 3) ?: return null
            if (check(raw) != ((bytes[1].toInt() and 0xFF shl 8) or (bytes[2].toInt() and 0xFF))) return null
            DataInputStream(ByteArrayInputStream(raw)).run {
                val id = readInt()
                val day = readUnsignedShort()
                val name = tidyName(readWord())
                fun tastes(max: Int) = List(readUnsignedByte()) { Taste(tidyWord(readWord()), readUnsignedByte()) }
                    .filter { it.name.isNotEmpty() && it.weight > 0 }.take(max)
                val artists = tastes(MAX_ARTISTS)
                val genres = tastes(MAX_GENRES)
                val songs = List(readUnsignedByte()) { unpackId(readLong()) }.distinct().take(MAX_SONGS)
                val mail = if (available() >= 32) ByteArray(32).also(::readFully).toHex() else null
                TasteCard(id, day, name, artists, genres, songs, mail)
            }
        }.getOrNull()

        private fun tidyWord(s: String) = cut(s.replace(UNSEEN, " ").trim(), MAX_WORD)

        private fun inflate(bytes: ByteArray, from: Int): ByteArray? {
            val inflater = Inflater(true)
            try {
                inflater.setInput(bytes, from, bytes.size - from)
                val out = ByteArray(MAX_BYTES)
                var n = 0
                while (!inflater.finished()) {
                    val read = inflater.inflate(out, n, out.size - n)
                    if (read == 0) return null // cut short, or more than a card holds
                    n += read
                }
                return out.copyOf(n)
            } finally { inflater.end() }
        }

        private fun check(raw: ByteArray): Int = (CRC32().apply { update(raw) }.value and 0xFFFF).toInt()

        private fun DataOutputStream.word(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            writeByte(b.size)
            write(b)
        }

        private fun DataInputStream.readWord(): String = ByteArray(readUnsignedByte()).also(::readFully).toString(Charsets.UTF_8)

        /** A YouTube id is 8 bytes written in base64; null for an id that isn't one. */
        internal fun packId(videoId: String): Long? {
            if (videoId.length != 11) return null
            val b = runCatching { Base64.getUrlDecoder().decode(videoId) }.getOrNull()?.takeIf { it.size == 8 } ?: return null
            return b.fold(0L) { acc, x -> (acc shl 8) or (x.toLong() and 0xFF) }.takeIf { unpackId(it) == videoId }
        }

        internal fun unpackId(packed: Long): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(8) { (packed ushr (56 - 8 * it)).toByte() })
    }
}
