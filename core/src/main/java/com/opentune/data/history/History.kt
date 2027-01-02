package com.opentune.data.history

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.library.actWords
import com.opentune.data.library.songTitle
import com.opentune.data.library.unaccented
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** One listen: a track that played long enough to count. */
@Serializable
data class PlayRecord(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    val albumName: String? = null,
    val playedAt: Long,
    val listenedMs: Long = 0,
    val explicit: Boolean? = null,
    val artistId: String? = null,
    /** A listen made elsewhere on the account (YouTube Music, another app), brought in from its history. */
    val fromAccount: Boolean = false,
    /** The Connect device it was played on, for plays shared from another of the person's devices; null for this one. */
    val device: String? = null,
) {
    fun toSong(): Song {
        // Same rule as the library's refs: the fullest credit the book
        // knows for the song is the one it is shown and played with.
        val fuller = com.opentune.data.model.fullerArtist(artist, com.opentune.data.library.LibraryStore.artistLine(videoId))
        return Song(videoId, title, fuller ?: artist, thumbnailUrl, durationText, albumName = albumName, isExplicit = explicit, artistId = artistId)
    }
}

/**
 * What makes two records one play: the moment it started and the song it was.
 * Two songs can start on the same millisecond — Amazon's export does it at 255
 * moments in a year — and both are real listens, so the song belongs in the key.
 * One song reported twice at one moment is one play, however each row names the
 * video the import found it on.
 */
private data class PlayKey(val playedAt: Long, val song: String)

/**
 * A song as the key reads it: its title and its act, as [songTitle] and
 * [actWords] read them — without case, without the bracketed asides either
 * service hangs on them, and without the marks the letters wear — so one
 * import's "Beyoncé" and the next one's "Beyonce" are one song at one moment
 * rather than two plays. Both readings live in `library/SongNames.kt`, where
 * the import compares names the same way.
 */
private fun playKey(r: PlayRecord): PlayKey =
    PlayKey(r.playedAt, unaccented(songTitle(r.title)) + "\u0000" + unaccented(actWords(r.artist).joinToString(" ")))

data class TopEntry(val key: String, val title: String, val subtitle: String, val thumbnailUrl: String?, val plays: Int, val listenedMs: Long, val song: Song?)

data class ReplaySummary(
    val totalPlays: Int,
    val listenedMs: Long,
    /** How many different songs and artists were played; the top lists stop at 25. */
    val songCount: Int,
    val artistCount: Int,
    /** How many different albums, among the listens that name one. */
    val albumCount: Int = 0,
    val topSongs: List<TopEntry>,
    val topArtists: List<TopEntry>,
    val topAlbums: List<TopEntry>,
    /** Time listened in each hour of the day, midnight first, in the phone's time zone. */
    val byHour: List<Long> = List(24) { 0L },
    /** Time listened on each day of the week, Monday first. */
    val byWeekday: List<Long> = List(7) { 0L },
    /** Days with any listening. */
    val activeDays: Int = 0,
    /** The day with the most listening (its start, in ms) and how long it was. */
    val biggestDay: Pair<Long, Long>? = null,
)

/** What a play says of its song, without when and where it was played. */
internal fun PlayRecord.aboutSong() = copy(playedAt = 0, listenedMs = 0, fromAccount = false, device = null)

/** Where [History] puts the plays past its newest [History.MAX_RECORDS]. Used off the main thread, one call at a time. */
interface PlayArchive {
    /** Every play in it, newest first. */
    fun read(): List<PlayRecord>
    /** Takes [plays] in; one it has already is left as it is. */
    fun add(plays: List<PlayRecord>)
    fun clear()
}

/**
 * Listening history, kept on this device only. The newest plays are in one JSON file and in
 * [records], which is what nearly everything reads; those before them are in a [PlayArchive], read
 * only by what counts all of them ([all], [everyPlay]): Replay, Wrapped, smart playlists, the
 * history page and backups. Written by the playback service.
 */
object History {
    /** How many plays [records] and the file keep: the newest. The rest go to the archive. */
    const val MAX_RECORDS = 10_000
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(PlayRecord.serializer())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var file: File? = null

    private val _records = MutableStateFlow<List<PlayRecord>>(emptyList())
    /** The newest [MAX_RECORDS], newest first. */
    val records: StateFlow<List<PlayRecord>> = _records.asStateFlow()

    private var saved: com.opentune.data.SavedFile? = null

    @OptIn(FlowPreview::class)
    fun init(context: Context, archive: PlayArchive? = null) {
        val f = File(context.filesDir, "history.json")
        file = f
        synchronized(archiveLock) { this.archive = archive; archived = null }
        synchronized(gate) { leaving = Leaving(leaving.clears + 1) }
        val store = com.opentune.data.SavedFile(f, "History").also { saved = it }
        // History that won't read is kept aside, never saved over with an empty list.
        val read = store.read(emptyList()) { json.decodeFromString(serializer, it) }
        _records.value = emptyList()
        change { read }
        // What's in the file is saved already, unless it held more than it should.
        store.dirty = read.size > MAX_RECORDS
        scope.launch {
            combine(_records, olderChanged) { _, _ -> }.drop(1).onEach { store.dirty = true }.debounce(1_500).collect {
                runCatching { store.write(toSave()) }
                    .onFailure { Log.w("History", "Couldn't save history", it) }
            }
        }
    }

    /** Saves at once a change still waiting for its save: the app is leaving the screen or closing. */
    fun flush() { saved?.flushIfDirty(::toSave) }

    /**
     * The file's text, once the plays that left it are in the archive. Read before they go there, so
     * a play moving over just now is in both for a moment rather than in neither; and any the archive
     * can't take (a full disk, no archive at all) stay in the file.
     */
    private fun toSave(): String {
        val newest = _records.value
        runCatching { settle() }.onFailure { Log.w("History", "Couldn't put older plays away", it) }
        return json.encodeToString(serializer, newest + synchronized(gate) { leaving.plays })
    }

    // ---- The plays before the newest ----

    /** Plays [records] had no room for, on their way to the archive, newest first. */
    private class Leaving(
        /** Counts the times the history was emptied, to tell what came before one from what came after. */
        val clears: Int = 0,
        /** The archive is to be emptied before these go in. */
        val emptyFirst: Boolean = false,
        val plays: List<PlayRecord> = emptyList(),
    )

    private val gate = Any()
    private var leaving = Leaving()
    private val archiveLock = Any()
    private var archive: PlayArchive? = null
    /** What's in the archive, once something has asked for it. */
    private var archived: List<PlayRecord>? = null
    private val olderChanged = MutableStateFlow(0)

    /** Every change to [records] goes through here: what's past the newest [MAX_RECORDS] leaves for the archive. */
    private inline fun change(to: (List<PlayRecord>) -> List<PlayRecord>) {
        while (true) {
            val before = _records.value
            val after = to(before)
            if (after === before) return
            if (after.size <= MAX_RECORDS) {
                if (_records.compareAndSet(before, after)) { saved?.dirty = true; return }
            } else if (_records.compareAndSet(before, after.take(MAX_RECORDS))) {
                return putAway(after.subList(MAX_RECORDS, after.size).toList())
            }
        }
    }

    private fun putAway(plays: List<PlayRecord>) {
        if (plays.isEmpty()) return
        synchronized(gate) { leaving = Leaving(leaving.clears, leaving.emptyFirst, plays + leaving.plays) }
        saved?.dirty = true
        olderChanged.update { it + 1 }
    }

    private fun emptyOlder() {
        synchronized(gate) { leaving = Leaving(leaving.clears + 1, emptyFirst = true) }
        saved?.dirty = true
        olderChanged.update { it + 1 }
    }

    /** Moves the plays on their way into the archive. */
    private fun settle() = synchronized(archiveLock) {
        val to = archive ?: return@synchronized
        val now = synchronized(gate) { leaving }
        if (now.emptyFirst) { to.clear(); archived = emptyList() }
        if (now.plays.isNotEmpty()) {
            to.add(now.plays)
            archived = archived?.let { inOrder(now.plays.sortedByDescending { p -> p.playedAt }, it) }
        }
        synchronized(gate) {
            // Emptied again meanwhile: all of it still stands.
            if (leaving.clears == now.clears) leaving = Leaving(now.clears, plays = leaving.plays.dropLast(now.plays.size))
        }
    }

    private fun older(): List<PlayRecord> = synchronized(archiveLock) {
        val now = synchronized(gate) { leaving }
        val put = if (now.emptyFirst) emptyList() else archived ?: runCatching {
            archive?.read().orEmpty()
                .map { r -> com.opentune.data.library.LibraryStore.artistLine(r.videoId)?.let { widenRecord(r, mapOf(r.videoId to it)) } ?: r }
                .also { archived = it }
        }.onFailure { Log.w("History", "Couldn't read older plays", it) }.getOrDefault(emptyList())
        inOrder(now.plays.sortedByDescending { it.playedAt }, put)
    }

    /** [newer] and [older] as one list, newest first; a play that's in both is taken once. */
    private fun inOrder(newer: List<PlayRecord>, older: List<PlayRecord>): List<PlayRecord> {
        if (newer.isEmpty()) return older
        if (older.isEmpty()) return newer
        val from = older.first().playedAt
        val both = newer.filter { it.playedAt <= from }.mapTo(HashSet()) { it.videoId to it.playedAt }
        val rest = if (both.isEmpty()) older else older.filterNot { (it.videoId to it.playedAt) in both }
        return (newer + rest).sortedByDescending { it.playedAt }
    }

    /** Every play there is, newest first. Reads the archive the first time, so not on the main thread. */
    fun all(): List<PlayRecord> {
        // Before the older ones: a play moving over just now is in both, and taken once, rather than in neither.
        val newest = _records.value
        return inOrder(newest, older())
    }

    /** [all], as it changes. The same list as [records] while that holds everything. */
    val everyPlay: Flow<List<PlayRecord>> = combine(_records, olderChanged) { newest, _ -> inOrder(newest, older()) }
        .distinctUntilChanged { a, b -> a === b }.flowOn(Dispatchers.IO)

    /** Records a listen and returns its key for [updateListened]. */
    fun record(song: Song, listenedMs: Long): Long {
        val now = System.currentTimeMillis()
        // The credit written is the fullest known for the song: the played
        // song's own, widened by the library's book — and the book learns
        // from the play in return, so one good credit heals every list.
        val artist = com.opentune.data.model.fullerArtist(song.artist,
            com.opentune.data.library.LibraryStore.artistLine(song.videoId)) ?: song.artist
        val r = PlayRecord(song.videoId, song.title, artist, song.thumbnailUrl, song.durationText, song.albumName, now, listenedMs, song.isExplicit, song.artistId)
        change { listOf(r) + it }
        com.opentune.data.library.LibraryStore.learnArtistLines(mapOf(song.videoId to artist))
        return now
    }

    /** Widens stored credits from the library's fullest known lines. */
    fun applyArtistLines(lines: Map<String, String>) {
        if (lines.isEmpty() || _records.value.isEmpty()) return
        // Atomic: this runs on sync threads while plays are recorded on the main one.
        change { records -> records.map { widenRecord(it, lines) }.takeIf { it != records } ?: records }
    }

    /**
     * Brings in listens from the account's own history: [sections] as YouTube
     * Music groups it ("Today", "Yesterday", "This week"), newest first. A song
     * already in this history on that day (played here, and so reported there,
     * or brought in before) isn't added again. YouTube Music doesn't say when in
     * the day, so each is placed in order through its day.
     */
    fun mergeAccount(sections: List<Pair<String, List<Song>>>, now: Long = System.currentTimeMillis()) {
        // The account's history is parsed fresh, so its credits are whole:
        // teach them to the library's book, which heals the local records
        // of the same songs along with every list.
        com.opentune.data.library.LibraryStore.learnArtistLines(
            sections.flatMap { it.second }.associate { it.videoId to it.artist })
        val added = accountListens(_records.value, sections, now)
        if (added.isEmpty()) return
        change { (it + added).sortedByDescending { r -> r.playedAt } }
    }

    internal fun accountListens(existing: List<PlayRecord>, sections: List<Pair<String, List<Song>>>, now: Long): List<PlayRecord> {
        val day = 24 * 3_600_000L
        val clock = java.util.Calendar.getInstance().apply { timeInMillis = now }
        clock.set(java.util.Calendar.HOUR_OF_DAY, 0); clock.set(java.util.Calendar.MINUTE, 0)
        clock.set(java.util.Calendar.SECOND, 0); clock.set(java.util.Calendar.MILLISECOND, 0)
        val today = clock.timeInMillis
        val out = mutableListOf<PlayRecord>()
        for ((title, songs) in sections) {
            // The window the section covers, and where in it to place its songs.
            val (from, to) = when (title.trim().lowercase()) {
                "today" -> today to now
                "yesterday" -> today - day to today
                "this week" -> today - 6 * day to today - day
                else -> continue
            }
            val step = ((to - from) / (songs.size + 1)).coerceIn(1_000L, 10 * 60_000L)
            songs.forEachIndexed { i, song ->
                val known = (existing + out).any { it.videoId == song.videoId && it.playedAt in from - day..now }
                if (known) return@forEachIndexed
                val length = song.durationText.durationMillis() ?: 180_000L
                out += PlayRecord(
                    song.videoId, song.title, song.artist, song.thumbnailUrl, song.durationText, song.albumName,
                    playedAt = (to - (i + 1) * step).coerceAtLeast(from), listenedMs = length,
                    explicit = song.isExplicit, artistId = song.artistId, fromAccount = true,
                )
            }
        }
        return out
    }

    fun updateListened(playedAt: Long, listenedMs: Long) {
        change { records -> records.map { if (it.playedAt == playedAt) it.copy(listenedMs = listenedMs) else it } }
    }

    /**
     * Brings in plays that happened elsewhere, with the times they happened:
     * an imported Amazon Music history. A play is a moment and a song, so a
     * play already here at that moment, of that song, isn't added again —
     * whichever video the import found it on, however differently the two
     * services name it: importing the same backup twice changes nothing, while
     * a song heard twice keeps both plays. Done as one atomic update, so a play
     * recorded while the import runs isn't written over. Looks through every play
     * there is, so not on the main thread.
     *
     * @return how many of [records] were new.
     */
    fun addImported(records: List<PlayRecord>): Int {
        if (records.isEmpty()) return 0
        val moments = records.mapTo(HashSet()) { it.playedAt }
        val before = older().filter { it.playedAt in moments }.map(::playKey)
        var added = 0
        change { current ->
            val seen = current.filter { it.playedAt in moments }.mapTo(HashSet(before)) { playKey(it) }
            val fresh = records.filter { seen.add(playKey(it)) }
            added = fresh.size
            if (fresh.isEmpty()) current else (current + fresh).sortedByDescending { it.playedAt }
        }
        return added
    }

    /**
     * Plays shared by another of the person's devices (see [com.opentune.data.connect.PlayMail]).
     * A play is the song and the moment, exactly as the device sent it, so one heard twice is
     * taken once. That device reported its plays to the account too, and the account's history
     * (brought in by [mergeAccount], with guessed times) has them again: a song brought in from
     * the account on the day it was shared is dropped for the shared play, which knows when.
     *
     * @return how many plays were new.
     */
    fun mergeShared(shared: List<PlayRecord>): Int {
        if (shared.isEmpty()) return 0
        // One from before the newest may have been taken already and be in the archive.
        val last = _records.value.takeIf { it.size >= MAX_RECORDS }?.last()?.playedAt
        val before = if (last != null && shared.any { it.playedAt <= last }) older().map { it.videoId to it.playedAt } else emptyList()
        var added = 0
        change { current ->
            val seen = current.mapTo(HashSet(before)) { it.videoId to it.playedAt }
            val fresh = shared.filter { seen.add(it.videoId to it.playedAt) }
            added = fresh.size
            if (fresh.isEmpty()) return@change current
            val day = 86_400_000L
            val echoes = fresh.groupBy { it.videoId }
            val kept = current.filterNot { r -> r.fromAccount && echoes[r.videoId]?.any { kotlin.math.abs(it.playedAt - r.playedAt) < day } == true }
            (kept + fresh).sortedByDescending { it.playedAt }
        }
        return added
    }

    fun clear() {
        emptyOlder()
        _records.value = emptyList()
    }

    /** Each track once, most recent listen first. */
    /**
     * The newest [limit] songs played, each once. Read only as far as it takes to find them:
     * Library's shelf asks for twelve as it's drawn, and going through the whole history to
     * pick out every song first held up the main thread on a long one.
     */
    fun recents(list: List<PlayRecord>, limit: Int = 40): List<Song> =
        list.asSequence().distinctBy { it.videoId }.take(limit).map { it.toSong() }.toList()

    fun replay(list: List<PlayRecord>, sinceMs: Long): ReplaySummary {
        val window = list.filter { it.playedAt >= sinceMs }
        val clock = java.util.Calendar.getInstance()
        val byDay = window.groupBy { r ->
            clock.timeInMillis = r.playedAt
            clock.set(java.util.Calendar.HOUR_OF_DAY, 0); clock.set(java.util.Calendar.MINUTE, 0)
            clock.set(java.util.Calendar.SECOND, 0); clock.set(java.util.Calendar.MILLISECOND, 0)
            clock.timeInMillis
        }.mapValues { (_, plays) -> plays.sumOf { it.listenedMs } }
        fun top(group: (PlayRecord) -> String?, title: (List<PlayRecord>) -> Pair<String, String>, songOf: Boolean): List<TopEntry> =
            window.groupBy { group(it) ?: "" }
                .filterKeys { it.isNotBlank() }
                .map { (key, plays) ->
                    val (t, s) = title(plays)
                    TopEntry(key, t, s, plays.first().thumbnailUrl, plays.size, plays.sumOf { it.listenedMs }, if (songOf) plays.first().toSong() else null)
                }
                .sortedWith(compareByDescending<TopEntry> { it.plays }.thenByDescending { it.listenedMs })
                .take(25)
        return ReplaySummary(
            totalPlays = window.size,
            listenedMs = window.sumOf { it.listenedMs },
            songCount = window.distinctBy { it.videoId }.size,
            artistCount = window.map { Wrapped.mainArtist(it.artist) }.filter { it.isNotBlank() }.distinct().size,
            albumCount = window.mapNotNull { it.albumName?.takeIf { a -> a.isNotBlank() } }.distinct().size,
            topSongs = top({ it.videoId }, { p -> p.first().title to p.first().artist }, songOf = true),
            topArtists = top({ Wrapped.mainArtist(it.artist) }, { p -> Wrapped.mainArtist(p.first().artist) to "" }, songOf = true),
            // Each album keeps one of its songs, so its page can be found from it.
            topAlbums = top({ it.albumName }, { p -> (p.first().albumName ?: "") to p.first().artist }, songOf = true),
            byHour = clock.let { c ->
                val hours = LongArray(24)
                window.forEach { r -> c.timeInMillis = r.playedAt; hours[c.get(java.util.Calendar.HOUR_OF_DAY)] += r.listenedMs }
                hours.toList()
            },
            byWeekday = clock.let { c ->
                val days = LongArray(7)
                // Calendar counts Sunday as 1; Monday first here.
                window.forEach { r -> c.timeInMillis = r.playedAt; days[(c.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7] += r.listenedMs }
                days.toList()
            },
            activeDays = byDay.size,
            biggestDay = byDay.maxByOrNull { it.value }?.toPair(),
        )
    }

    /** The newest plays, as every version of the app reads them. */
    fun exportJson(): JsonElement = json.encodeToJsonElement(serializer, _records.value)

    /**
     * The plays before those, packed: each song once, then a line a play. Written out as the newest
     * are, years of them would be a file of tens of megabytes, and too much for an online backup.
     */
    fun exportOlderJson(): JsonElement {
        val places = LinkedHashMap<PlayRecord, Int>()
        val plays = StringBuilder()
        var after = 0L
        older().forEach { r ->
            val song = places.getOrPut(r.aboutSong()) { places.size }
            plays.append(song).append(' ').append(after - r.playedAt).append(' ').append(r.listenedMs).append(if (r.fromAccount) " 1" else " 0")
            r.device?.let { plays.append(' ').append(it) }
            plays.append('\n')
            after = r.playedAt
        }
        return json.encodeToJsonElement(OlderPlays.serializer(), OlderPlays(places.keys.toList(), plays.toString()))
    }

    @Serializable
    private class OlderPlays(
        val songs: List<PlayRecord> = emptyList(),
        /**
         * "song before listenedMs fromAccount device", newest first: the song by its place in [songs], how long
         * before the line above it was played (the first: before 1970), and the device only when there is one.
         */
        val plays: String = "",
    )

    /** Puts [exportOlderJson]'s plays behind the ones [importJson] has just put in place. */
    fun importOlderJson(element: JsonElement) {
        val read = json.decodeFromJsonElement(OlderPlays.serializer(), element)
        var playedAt = 0L
        putAway(read.plays.lineSequence().filter { it.isNotEmpty() }.map { line ->
            val parts = line.split(' ', limit = 5)
            playedAt -= parts[1].toLong()
            read.songs[parts[0].toInt()].copy(
                playedAt = playedAt, listenedMs = parts[2].toLong(), fromAccount = parts[3] == "1", device = parts.getOrNull(4),
            )
        }.toList())
    }

    /**
     * Replaces this history, older plays and all, with a saved file's. The file came from wherever it
     * came from — an older build, a sync that wrote one play twice — so a play
     * it holds more than once is taken once, keeping the row that knows the
     * most of the listen.
     */
    fun importJson(element: JsonElement) {
        val read = json.decodeFromJsonElement(serializer, element)
        val plays = oneRowForEachPlay(read).sortedByDescending { it.playedAt }
        emptyOlder()
        change { plays }
    }

    private fun oneRowForEachPlay(list: List<PlayRecord>): List<PlayRecord> {
        val one = LinkedHashMap<PlayKey, PlayRecord>(list.size)
        for (r in list) {
            val key = playKey(r)
            val held = one[key]
            if (held == null || r.listenedMs > held.listenedMs) one[key] = r
        }
        return one.values.toList()
    }
}

/** [record] with its credit widened from [lines], under the one rule: only by a credit naming it and more. */
internal fun widenRecord(record: PlayRecord, lines: Map<String, String>): PlayRecord {
    val wider = com.opentune.data.model.fullerArtist(record.artist, lines[record.videoId])
    return if (wider != null && wider != record.artist) record.copy(artist = wider) else record
}
