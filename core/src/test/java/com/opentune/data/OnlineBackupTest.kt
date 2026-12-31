package com.opentune.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.OnlineBackup.Found
import com.opentune.data.OnlineBackup.Saved
import com.opentune.data.server.AppServer
import com.opentune.data.server.AppServer.Ask
import com.opentune.data.server.AppServer.Reply
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OnlineBackupTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private class Kept(var data: String, val token: String, var revision: Int)
    private val kept = HashMap<String, Kept>()
    private val asks = mutableListOf<Ask>()
    private var now = 1_800_000_000_000L
    private var history = "one play"

    /** As the server's own backups.mjs does. */
    private fun server(a: Ask): Reply {
        asks += a
        val there = kept[a.path]
        return when (a.method) {
            "GET" -> there?.let { Reply(200, """{"data":"${it.data}","revision":${it.revision},"updatedAt":"2026-12-31T10:00:00Z"}""") } ?: Reply(404, "{}")
            "DELETE" -> if (there?.token == a.token) { kept -= a.path; Reply(204, "") } else Reply(404, "{}")
            else -> {
                val body = Json.parseToJsonElement(a.body!!).jsonObject
                val data = body.getValue("data").jsonPrimitive.content
                val base = body["base"]?.jsonPrimitive?.intOrNull
                when {
                    there == null -> { kept[a.path] = Kept(data, a.token!!, 1); Reply(201, """{"revision":1}""") }
                    there.token != a.token -> Reply(404, "{}")
                    "over" !in body && base != there.revision -> Reply(409, "{}")
                    else -> { there.data = data; there.revision++; Reply(200, """{"revision":${there.revision}}""") }
                }
            }
        }
    }

    @Before fun up() {
        File(app.noBackupFilesDir, "online_backup.json").delete()
        AppServer.cutOff(::server)
        OnlineBackup.clock = { now }
        OnlineBackup.export = { buildJsonObject { put("app", "NepTune"); put("history", history) } }
        OnlineBackup.init(app)
    }
    @After fun down() { AppServer.cutOff(); OnlineBackup.clock = System::currentTimeMillis; OnlineBackup.export = Backup::export }

    private val code get() = OnlineBackup.state.value.code!!

    @Test fun savedHereAndFoundWithTheCodeElsewhere() = runBlocking<Unit> {
        assertEquals(Saved.YES, OnlineBackup.turnOn())
        val mine = code
        assertEquals(20, mine.length)
        val typed = "  " + OnlineBackup.pretty(mine).lowercase().replace('-', ' ')
        val found = OnlineBackup.find(OnlineBackup.tidy(typed)!!) as Found.Copy
        assertEquals("one play", found.doc["history"]!!.jsonPrimitive.content)
        // Closed and opened again, it's still on, and nothing new was needed.
        OnlineBackup.init(app)
        assertEquals(mine, code)
    }

    @Test fun theServerNeverHasTheCodeOrWhatsInside() = runBlocking<Unit> {
        OnlineBackup.turnOn(); OnlineBackup.saveNow(); OnlineBackup.find(code)
        for (a in asks) {
            val all = listOfNotNull(a.path, a.token, a.body).joinToString(" ")
            assertFalse(code in all || OnlineBackup.pretty(code) in all || "one play" in all)
        }
        assertNull("another code opens nothing", OnlineBackup.open("2".repeat(20), kept.values.single().data))
    }

    @Test fun anotherPhonesNewerCopyIsNeverWrittenOverUnasked() = runBlocking<Unit> {
        OnlineBackup.turnOn()
        kept.values.single().revision = 5 // The other phone, restored from this code, has saved since.
        history = "two plays"
        assertEquals(Saved.ELSEWHERE, OnlineBackup.saveNow())
        assertTrue(OnlineBackup.state.value.elsewhere)
        assertEquals("one play", (OnlineBackup.find(code) as Found.Copy).doc["history"]!!.jsonPrimitive.content)
        assertEquals(Saved.YES, OnlineBackup.saveNow(over = true))
        assertFalse(OnlineBackup.state.value.elsewhere)
        assertEquals(Saved.YES, OnlineBackup.saveNow())
    }

    @Test fun aRestoredPhoneCarriesOnUnderTheSameCode() = runBlocking<Unit> {
        OnlineBackup.turnOn(); OnlineBackup.saveNow()
        val mine = code
        OnlineBackup.leaveIt()
        val found = OnlineBackup.find(mine) as Found.Copy
        OnlineBackup.adopt(found)
        assertEquals(mine, code)
        assertEquals(Saved.YES, OnlineBackup.saveNow())
    }

    @Test fun turnedOffTheCopyIsGoneAndNotBefore() = runBlocking<Unit> {
        OnlineBackup.turnOn()
        val mine = code
        AppServer.cutOff()
        assertFalse(OnlineBackup.turnOff())
        assertEquals("still on, and still said to be", mine, code)
        AppServer.cutOff(::server)
        assertTrue(OnlineBackup.turnOff())
        assertNull(OnlineBackup.state.value.code)
        assertTrue(kept.isEmpty())
        assertEquals(Found.Nothing, OnlineBackup.find(mine))
    }

    @Test fun whenItCantBeSavedItIsntTurnedOnAndWhyIsTold() = runBlocking<Unit> {
        for ((status, why) in listOf(507 to Saved.SERVER_FULL, 413 to Saved.TOO_LARGE, 500 to Saved.NO_ANSWER, 429 to Saved.NO_ANSWER)) {
            AppServer.cutOff { Reply(status, "{}") }
            assertEquals(why, OnlineBackup.turnOn())
            assertNull(OnlineBackup.state.value.code)
        }
        AppServer.cutOff()
        assertEquals(Saved.NO_ANSWER, OnlineBackup.turnOn())
        assertEquals(Found.NoAnswer, OnlineBackup.find("2".repeat(20)))
        AppServer.cutOff { Reply(200, """{"data":"${"A".repeat(90)}","revision":1}""") }
        assertEquals(Found.Broken, OnlineBackup.find("2".repeat(20)))
    }

    @Test fun codesAreReadTheWayPeopleTypeThem() {
        assertEquals("ABCDEFGH23456789JKLM", OnlineBackup.tidy("abcd-efgh 2345-6789\njklm"))
        for (bad in listOf("", "ABCD", "ABCDEFGH23456789JKL0", "ABCDEFGH23456789JKLMN", "अआइईउऊऋएऐओऔकखगघङचछजझ")) assertNull(bad, OnlineBackup.tidy(bad))
    }

    @Test fun aLargeHistoryIsSealedAndOpenedWhole() {
        val big = buildString { repeat(200_000) { append("""{"id":"${it * 7919}"},""") } }.toByteArray()
        assertArrayEquals(big, OnlineBackup.open("2".repeat(20), OnlineBackup.seal("2".repeat(20), big)))
    }

    @Test fun theCodeStaysOutOfTheBackupItself() = runBlocking<Unit> {
        OnlineBackup.export = Backup::export
        OnlineBackup.turnOn()
        assertNotNull(code)
        assertFalse(code in Backup.export().toString())
    }
}
