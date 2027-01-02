package com.opentune.data.history

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.Backup
import com.opentune.data.OnlineBackup
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The plays past the newest ten thousand: kept on the phone, counted where all of them count, and carried by backups. */
@RunWith(RobolectricTestRunner::class)
class PlayArchiveTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val newestFile = File(context.filesDir, "history.json")
    private val olderFile = File(context.filesDir, "history-older.db")
    private val max = History.MAX_RECORDS

    private fun play(i: Int, device: String? = null) =
        PlayRecord("id${i % 700}", "Song ${i % 700}", "Artist ${i % 90}", "https://i/${i % 700}", "3:20", "Album ${i % 200}", 1_600_000_000_000L + i * 200_000L, 190_000L + i, explicit = false, device = device)

    private fun start() = History.init(context, PlayArchiveDb(context))

    @Before fun up() { newestFile.delete(); olderFile.delete(); start() }
    @After fun down() { History.clear(); History.flush(); History.init(context) }

    @Test fun playsPastTheNewestAreThereAfterARestart() {
        val plays = (0 until max + 500).map { play(it, device = if (it == 3) "my laptop" else null) }
        History.addImported(plays)
        History.flush()
        assertTrue(olderFile.exists())
        start()
        assertEquals(max, History.records.value.size)
        assertEquals(plays.reversed(), History.all())
        assertEquals(max + 500, History.replay(History.all(), 0).totalPlays)
        // Each new play moves the oldest one over; nothing is lost or doubled.
        repeat(3) { History.record(play(it).toSong(), 60_000) }
        History.flush()
        start()
        assertEquals(max + 503, History.all().size)
        assertEquals(max, History.records.value.size)
    }

    @Test fun aHistoryFromBeforeNeedsNothingDone() {
        History.addImported((0 until 20).map { play(it) })
        History.flush()
        start()
        assertEquals(20, History.all().size)
        // Nothing was put away, so the list is the very one at hand and nobody works anything out twice.
        assertSame(History.records.value, History.all())
    }

    @Test fun everyPlayFollowsWhatIsPlayed() = runBlocking {
        History.addImported((0 until max + 10).map { play(it) })
        assertEquals(max + 10, withTimeout(10_000) { History.everyPlay.first { it.size >= max + 10 } }.size)
        History.record(play(1).toSong(), 60_000)
        assertEquals(max + 11, withTimeout(10_000) { History.everyPlay.first { it.size >= max + 11 } }.size)
    }

    @Test fun clearingTakesTheOlderPlaysToo() {
        History.addImported((0 until max + 10).map { play(it) })
        History.flush()
        History.clear()
        History.flush()
        start()
        assertEquals(emptyList<PlayRecord>(), History.all())
    }

    @Test fun playsTheArchiveCannotTakeStayInTheFile() {
        val full = object : PlayArchive {
            override fun read() = emptyList<PlayRecord>()
            override fun add(plays: List<PlayRecord>) = throw java.io.IOException("no space")
            override fun clear() = Unit
        }
        History.init(context, full)
        History.addImported((0 until max + 10).map { play(it) })
        History.flush()
        start()
        assertEquals(max + 10, History.all().size)
        History.record(play(1).toSong(), 60_000)
        History.flush()
        start()
        assertEquals(max + 11, History.all().size)
    }

    @Test fun aDamagedArchiveIsSetAsideAndTheNewestPlaysGoOn() {
        History.addImported((0 until max + 10).map { play(it) })
        History.flush()
        olderFile.writeBytes(ByteArray(8192) { 7 })
        start()
        assertEquals(max, History.all().size)
        History.record(play(1).toSong(), 60_000)
        History.flush()
        History.flush()
        start()
        assertTrue(History.all().size >= max + 1)
        assertTrue(context.filesDir.list()!!.any { it.startsWith("history-older.db.broken-") })
    }

    @Test fun aSharedPlayAlreadyPutAwayIsNotNew() {
        val plays = (0 until max + 10).map { play(it, device = "tablet") }
        assertEquals(max + 10, History.mergeShared(plays))
        assertEquals(0, History.mergeShared(plays.take(20)))
        assertEquals(max + 10, History.all().size)
    }

    @Test fun aBackupCarriesThemAndRestoringReplacesThem() {
        val plays = (0 until max + 300).map { play(it, device = if (it % 50 == 0) "my old laptop" else null) }
        History.addImported(plays)
        val doc = Backup.read(Backup.export().toString())
        // What a version from before this reads is the newest plays, as it always was.
        assertEquals(max, (doc["history"] as kotlinx.serialization.json.JsonArray).size)
        // Restored over the very same history, and over another.
        repeat(2) {
            Backup.restore(doc)
            History.flush()
            start()
            assertEquals(plays.reversed(), History.all())
            History.clear()
            History.addImported((0 until max + 50).map { play(it + 50_000) })
        }
        // A backup from before has no older plays: the ones here go, as the rest does.
        Backup.restore(JsonObject(doc - "olderHistory"))
        assertEquals(max, History.all().size)
    }

    /** Ten years at thirty songs a day still go in an online backup, which the server takes up to 3 MB of. */
    @Test fun yearsOfPlaysFitAnOnlineBackupAndAndroidsOwn() {
        val random = java.util.Random(1)
        fun id(n: Int) = "%011x".format(java.util.Random(n.toLong()).nextLong() ushr 20)
        val plays = (0 until 110_000).map { i ->
            val n = (random.nextDouble() * random.nextDouble() * 8_000).toInt()
            PlayRecord(id(n), "A song called ${id(n + 1)}", "Artist ${n % 900}", "https://lh3.googleusercontent.com/${id(n + 2)}${id(n + 3)}=w120-h120", "3:${10 + n % 50}", "Album ${n / 8}", 1_400_000_000_000L + i * 2_880_000L + random.nextInt(2_000_000), 30_000L + random.nextInt(200_000))
        }
        History.addImported(plays)
        val sealed = OnlineBackup.seal("23456789ABCDEFGHJKLM", Backup.export().toString().toByteArray())
        History.flush()
        println("110,000 plays: online backup ${sealed.length} bytes, older plays ${olderFile.length()} bytes, newest ${newestFile.length()} bytes")
        assertTrue("${sealed.length}", sealed.length < 3_000_000)
        assertTrue("${olderFile.length()}", olderFile.length() + newestFile.length() < 15_000_000)
    }
}
