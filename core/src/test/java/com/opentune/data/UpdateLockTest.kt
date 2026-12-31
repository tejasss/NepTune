package com.opentune.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateLockTest {
    private fun notes(body: String) = UpdateLock.isCritical(buildJsonObject { put("body", JsonPrimitive(body)) })

    @Test fun howeverFarBehindOrdinaryReleasesNeverLock() {
        assertFalse(UpdateLock.locks(emptyList(), "0.3.0"))
    }

    @Test fun aCriticalReleaseLocksOnlyWhatCameBeforeIt() {
        assertTrue(UpdateLock.locks(listOf("1.14.0"), "1.13.2"))
        assertTrue(UpdateLock.locks(listOf("1.14.0"), "1.9.0"))
        assertFalse(UpdateLock.locks(listOf("1.14.0"), "1.14.0"))
        assertFalse("already has the fix", UpdateLock.locks(listOf("1.14.0"), "1.15.0"))
        assertTrue("an older one passed, a newer one not", UpdateLock.locks(listOf("1.14.0", "1.20.0"), "1.15.0"))
    }

    @Test fun aLineOfTheNotesMarksOne() {
        assertTrue(notes("- Critical update: fixes a bug that could delete playlists."))
        assertTrue(notes("- New icons\r\n* **Critical update**: security fix\n"))
        assertTrue(notes("critical update: x"))
        assertFalse(notes("- Only a critical update is required now."))
        assertFalse(notes("- The app no longer locks; see Critical update: in the docs"))
        assertFalse(notes(""))
        assertFalse(UpdateLock.isCritical(buildJsonObject { }))
    }

    @Test fun theSitesListSaysSoItself() {
        assertTrue(UpdateLock.isCritical(Json.parseToJsonElement("""{"tag_name":"v1.14.0","critical":true}""").jsonObject))
        assertFalse(UpdateLock.isCritical(Json.parseToJsonElement("""{"tag_name":"v1.14.0"}""").jsonObject))
    }
}
