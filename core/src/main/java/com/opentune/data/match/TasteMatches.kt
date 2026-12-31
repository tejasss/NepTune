package com.opentune.data.match

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.MusicRepository
import com.opentune.data.SavedFile
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.metadata.ArtistGenres
import com.opentune.data.together.Together
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** A friend matched with: their card, and the names of the songs on it once looked up. */
@Serializable
data class TasteFriend(
    val code: String,
    val addedAt: Long,
    val songs: List<SongRef> = emptyList(),
) {
    @kotlinx.serialization.Transient
    val card: TasteCard? = TasteCard.decode(code)
}

/** Everyone this phone has matched with, and what its own card is made with. Kept on the phone only. */
object TasteMatches {
    @Serializable
    private data class Doc(val id: Int = 0, val name: String? = null, val friends: List<TasteFriend> = emptyList())

    sealed interface Added {
        data class Friend(val id: Int) : Added
        /** Their own code, scanned off their own screen. */
        data object Own : Added
        data object Unreadable : Added
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val doc = MutableStateFlow(Doc())
    private var saved: SavedFile? = null

    private val _friends = MutableStateFlow<List<TasteFriend>>(emptyList())
    /** Newest first. */
    val friends: StateFlow<List<TasteFriend>> = _friends.asStateFlow()
    private val _name = MutableStateFlow<String?>(null)
    /** The name friends see; null until one is chosen. */
    val name: StateFlow<String?> = _name.asStateFlow()

    fun init(context: Context) {
        val store = SavedFile(File(context.filesDir, "taste_matches.json"), "TasteMatch").also { saved = it }
        set(store.read(Doc()) { json.decodeFromString(Doc.serializer(), it) })
    }

    private fun set(next: Doc) {
        doc.value = next.copy(friends = next.friends.filter { it.card != null }.distinctBy { it.card?.id })
        _friends.value = doc.value.friends
        _name.value = doc.value.name
    }

    @Synchronized
    private fun update(change: (Doc) -> Doc) {
        val next = change(doc.value)
        if (next == doc.value) return
        set(next)
        // Small and rare, so each change is written as it's made.
        scope.launch { save() }
    }

    @Synchronized
    private fun save() {
        runCatching { saved?.write(json.encodeToString(Doc.serializer(), doc.value)) }
            .onFailure { Log.w("TasteMatch", "Couldn't save matches", it) }
    }

    fun setName(name: String) = update { it.copy(name = TasteCard.tidyName(name).ifEmpty { null }) }

    /** The name to put on the card: the one chosen, else the one used in rooms. */
    fun nameOr(fallback: String?): String =
        TasteCard.tidyName(name.value ?: Together.savedName.ifBlank { fallback.orEmpty() })

    private fun myId(): Int {
        if (doc.value.id == 0) update { d -> if (d.id != 0) d else d.copy(id = generateSequence { SecureRandom().nextInt() }.first { it != 0 }) }
        return doc.value.id
    }

    /** This phone's card as its listening stands now. */
    fun myCard(name: String, records: List<PlayRecord> = History.records.value, liked: List<SongRef> = LibraryStore.liked.value): TasteCard {
        val card = TasteCard.of(myId(), name, records, liked, ArtistGenres::genreOf, LibraryStore.hidden.value)
        // As the friend's phone will read it, so both work from the very same figures.
        return TasteCard.decode(card.code) ?: card
    }

    /** Looks up the genres of the artists on the card, so the first match isn't made without them. */
    suspend fun learnGenres(card: TasteCard) = ArtistGenres.learn(card.artists.map { it.name }, TasteCard.MAX_ARTISTS)

    fun friend(id: Int): TasteFriend? = friends.value.firstOrNull { it.card?.id == id }

    fun add(card: TasteCard?, now: Long = System.currentTimeMillis()): Added {
        if (card == null || card.songs.isEmpty() && card.artists.isEmpty()) return Added.Unreadable
        if (card.id == doc.value.id) return Added.Own
        update { d ->
            val before = d.friends.firstOrNull { it.card?.id == card.id }
            // An old link opened again doesn't undo a newer code.
            if (before?.card != null && before.card.day > card.day) return@update d
            val known = before?.songs.orEmpty().filter { it.videoId in card.songs }
            d.copy(friends = listOf(TasteFriend(card.code, now, known)) + d.friends.filterNot { it.card?.id == card.id })
        }
        return Added.Friend(card.id)
    }

    fun remove(id: Int) = update { d -> d.copy(friends = d.friends.filterNot { it.card?.id == id }) }

    /**
     * The names and covers of a friend's songs: from this phone's own history and likes where
     * it knows them, the rest asked of YouTube Music. False when some couldn't be asked for.
     */
    suspend fun nameSongs(id: Int): Boolean = withContext(Dispatchers.IO) {
        val friend = friend(id) ?: return@withContext true
        val wanted = friend.card?.songs.orEmpty().toMutableSet()
        wanted -= friend.songs.mapTo(HashSet()) { it.videoId }
        if (wanted.isEmpty()) return@withContext true
        val here = known(wanted)
        keep(id, here)
        wanted -= here.mapTo(HashSet()) { it.videoId }
        if (wanted.isEmpty()) return@withContext true
        try {
            keep(id, MusicRepository.songsById(wanted.toList()).map(SongRef::of))
            true
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w("TasteMatch", "Couldn't look up a friend's songs", e)
            false
        }
    }

    /** The songs of [ids] this phone has played or liked. */
    fun known(ids: Collection<String>): List<SongRef> {
        val wanted = ids.toHashSet()
        val out = LinkedHashMap<String, SongRef>()
        LibraryStore.liked.value.forEach { if (it.videoId in wanted) out.putIfAbsent(it.videoId, it) }
        History.records.value.forEach { if (it.videoId in wanted && it.videoId !in out) out[it.videoId] = SongRef.of(it.toSong()) }
        return out.values.toList()
    }

    private fun keep(id: Int, songs: List<SongRef>) {
        if (songs.isEmpty()) return
        update { d ->
            d.copy(friends = d.friends.map { f ->
                if (f.card?.id != id) f else f.copy(songs = (f.songs + songs).filter { it.videoId in f.card.songs }.distinctBy { it.videoId })
            })
        }
    }

    fun exportJson(): JsonElement = json.encodeToJsonElement(Doc.serializer(), doc.value)

    fun importJson(element: JsonElement) {
        val read = json.decodeFromJsonElement(Doc.serializer(), element)
        update { read }
    }
}
