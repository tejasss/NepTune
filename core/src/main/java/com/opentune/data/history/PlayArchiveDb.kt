package com.opentune.data.history

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.opentune.data.DebugLog as Log
import java.io.File
import kotlinx.serialization.json.Json

/**
 * The plays [History] has no more room for, in a small database beside its file. What a play says
 * of its song is kept once however often it was played, so a play is a few bytes: years of them
 * still fit in Android's own backup, which takes at most 25 MB (see data_extraction_rules.xml, and
 * why this isn't with the other databases, which that leaves out).
 *
 * Opened for each job and closed after it, so there's always one whole file to back up.
 */
internal class PlayArchiveDb(context: Context) : PlayArchive {
    private val file = File(context.filesDir, "history-older.db")
    private val json = Json { ignoreUnknownKeys = true }

    override fun read(): List<PlayRecord> = open { db ->
        val songs = HashMap<Long, PlayRecord>()
        db.rawQuery("SELECT id, about FROM songs", null).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString(PlayRecord.serializer(), c.getString(1)) }.getOrNull()?.let { songs[c.getLong(0)] = it }
            }
        }
        db.rawQuery("SELECT song, played_at, listened_ms, from_account, device FROM plays ORDER BY played_at DESC", null).use { c ->
            ArrayList<PlayRecord>(c.count).apply {
                while (c.moveToNext()) {
                    val song = songs[c.getLong(0)] ?: continue
                    // Put away twice, before and after its artists were known in full: still one play.
                    if (lastOrNull()?.let { it.playedAt == c.getLong(1) && it.videoId == song.videoId } == true) continue
                    add(song.copy(playedAt = c.getLong(1), listenedMs = c.getLong(2), fromAccount = c.getInt(3) != 0, device = c.getString(4)))
                }
            }
        }
    }

    override fun add(plays: List<PlayRecord>) {
        if (plays.isEmpty()) return
        open { db ->
            db.beginTransaction()
            try {
                val ids = HashMap<PlayRecord, Long>()
                val addSong = db.compileStatement("INSERT OR IGNORE INTO songs (about) VALUES (?)")
                val findSong = db.compileStatement("SELECT id FROM songs WHERE about = ?")
                // A play already here stays one play.
                val addPlay = db.compileStatement("INSERT OR IGNORE INTO plays (played_at, song, listened_ms, from_account, device) VALUES (?, ?, ?, ?, ?)")
                for (p in plays) {
                    val id = ids.getOrPut(p.aboutSong()) {
                        val about = json.encodeToString(PlayRecord.serializer(), p.aboutSong())
                        addSong.bindString(1, about)
                        addSong.executeInsert()
                        findSong.bindString(1, about)
                        findSong.simpleQueryForLong()
                    }
                    addPlay.bindLong(1, p.playedAt)
                    addPlay.bindLong(2, id)
                    addPlay.bindLong(3, p.listenedMs)
                    addPlay.bindLong(4, if (p.fromAccount) 1 else 0)
                    p.device?.let { addPlay.bindString(5, it) } ?: addPlay.bindNull(5)
                    addPlay.executeInsert()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun clear() {
        if (file.exists() && !SQLiteDatabase.deleteDatabase(file)) throw java.io.IOException("couldn't delete ${file.name}")
    }

    private fun <T> open(job: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openOrCreateDatabase(file.path, null) { broken ->
            // Android's own answer to a damaged database is to delete it. Kept aside instead, like any file that won't read.
            runCatching { broken.close() }
            val aside = File(file.parentFile, "${file.name}.broken-${System.currentTimeMillis()}")
            val kept = file.renameTo(aside)
            Log.w("History", "The older plays won't read; ${if (kept) "kept them as ${aside.name}" else "left them"}")
        }.use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS songs (id INTEGER PRIMARY KEY, about TEXT NOT NULL UNIQUE)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS plays (played_at INTEGER NOT NULL, song INTEGER NOT NULL, listened_ms INTEGER NOT NULL, " +
                    "from_account INTEGER NOT NULL, device TEXT, PRIMARY KEY (played_at, song)) WITHOUT ROWID",
            )
            job(db)
        }
}
