package com.opentune.data.library

import com.opentune.data.MusicRepository
import com.opentune.data.isYouTubeId
import com.opentune.data.server.SealedLinks
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

/** A playlist as it's sent to someone: its name and its songs, those YouTube Music has. */
data class SentPlaylist(val name: String, val songs: List<SongRef>)

/**
 * Links to a playlist that has no address of its own, one made in the app (see [SealedLinks]). In NepTune
 * it opens as a list to play or keep; in a browser, `site/playlist/` shows its songs.
 */
object SentPlaylists {
    sealed interface Opened {
        data class Found(val playlist: SentPlaylist) : Opened
        data object Gone : Opened
        data object NoAnswer : Opened
        data object Broken : Opened
    }

    internal val links = SealedLinks("playlist", "opentune/playlist/link/1")
    const val MAX_SONGS = 500

    /** A link to these songs under [name], or null when there's nothing to send or no server to keep it. */
    suspend fun make(name: String, songs: List<SongRef>): String? {
        var most = MAX_SONGS
        // Very long titles can take a full list past what a link holds: it goes with fewer then, as the message says.
        while (true) {
            val text = write(SentPlaylist(name, sendable(songs).take(most)))
            if (text.length <= MAX_TEXT) return if (sendable(songs).isEmpty()) null else links.make(text)
            most -= 100
            if (most <= 0) return null
        }
    }

    /** The ones someone else could play: not the phone's own files, a server's or podcasts'. */
    fun sendable(songs: List<SongRef>): List<SongRef> = songs.filter { isYouTubeId(it.videoId) && VIDEO.matches(it.videoId) }.distinctBy { it.videoId }

    fun isIn(text: String?): Boolean = links.isIn(text)

    suspend fun open(text: String): Opened = when (val o = links.open(text)) {
        is SealedLinks.Opened.Text -> read(o.text)?.let(Opened::Found) ?: Opened.Broken
        SealedLinks.Opened.Gone -> Opened.Gone
        SealedLinks.Opened.NoAnswer -> Opened.NoAnswer
        SealedLinks.Opened.Broken -> Opened.Broken
    }

    /** [p] with its songs' covers, which a link has no room for; as it is when they can't be had. */
    suspend fun withCovers(p: SentPlaylist): SentPlaylist = try {
        val full = p.songs.map { it.videoId }.chunked(LOOKED_UP).flatMap { MusicRepository.songsById(it) }.associateBy { it.videoId }
        p.copy(songs = p.songs.map { s -> full[s.videoId]?.let { s.copy(thumbnailUrl = it.thumbnailUrl, albumName = it.albumName, explicit = it.isExplicit) } ?: s })
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        p
    }

    /** `{"n": name, "s": [[id, title, artist, length], …]}`, deflated, as Base64. */
    internal fun write(p: SentPlaylist): String {
        val doc = buildJsonObject {
            put("n", p.name.take(MAX_WORD))
            put("s", buildJsonArray {
                p.songs.forEach { s -> add(JsonArray(listOf(s.videoId, s.title.take(MAX_WORD), s.artist.take(MAX_WORD), s.durationText.orEmpty()).map(::JsonPrimitive))) }
            })
        }.toString().toByteArray()
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        try {
            deflater.setInput(doc); deflater.finish()
            val out = ByteArrayOutputStream(); val buffer = ByteArray(8_192)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return Base64.getEncoder().encodeToString(out.toByteArray())
        } finally { deflater.end() }
    }

    /** What someone sent, taken with care: only real song ids, tidy words and a sensible length. */
    internal fun read(text: String): SentPlaylist? = runCatching {
        val doc = Json.parseToJsonElement(inflate(Base64.getDecoder().decode(text)).decodeToString()) as JsonObject
        fun word(e: Any?) = (e as? JsonPrimitive)?.contentOrNull.orEmpty().replace(UNSEEN, " ").trim().take(MAX_WORD)
        val songs = (doc["s"] as JsonArray).take(MAX_SONGS).mapNotNull { row ->
            val r = row as? JsonArray ?: return@mapNotNull null
            val id = word(r.getOrNull(0)).takeIf(VIDEO::matches) ?: return@mapNotNull null
            SongRef(id, word(r.getOrNull(1)).ifEmpty { return@mapNotNull null }, word(r.getOrNull(2)), durationText = word(r.getOrNull(3)).takeIf(LENGTH::matches))
        }.distinctBy { it.videoId }
        if (songs.isEmpty()) null else SentPlaylist(word(doc["n"]), songs)
    }.getOrNull()

    private fun inflate(packed: ByteArray): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(packed)
            val out = ByteArrayOutputStream(); val buffer = ByteArray(8_192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                require(n > 0 && out.size() + n <= MAX_BYTES) { "not a playlist" }
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        } finally { inflater.end() }
    }

    private const val MAX_WORD = 200
    private const val LOOKED_UP = 100
    /** Sealed and as Base64 once more, this is just under what the server keeps. */
    private const val MAX_TEXT = 29_900
    private const val MAX_BYTES = 1_000_000
    private val VIDEO = Regex("[A-Za-z0-9_-]{11}")
    private val LENGTH = Regex("""\d{1,3}(:\d{2}){1,2}""")
    private val UNSEEN = Regex("""[\p{Cc}\p{Zl}\p{Zp}\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]""")
}
