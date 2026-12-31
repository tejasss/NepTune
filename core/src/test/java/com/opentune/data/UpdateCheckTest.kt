package com.opentune.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    @Test fun comparesNumberByNumber() {
        assertTrue(UpdateCheck.isNewer("1.10", "1.9"))
        assertTrue(UpdateCheck.isNewer("2.0.1", "2.0"))
        assertFalse(UpdateCheck.isNewer("1.0", "1.0.0"))
        assertFalse(UpdateCheck.isNewer("0.9", "1.0"))
    }

    private val release = Json.parseToJsonElement(
        """
        {"tag_name":"v0.3.0","html_url":"https://github.com/tejasss/NepTune/releases/tag/v0.3.0","body":"Notes",
         "assets":[
          {"name":"OpenTune-v0.3.0-armeabi-v7a.apk","browser_download_url":"https://x/v7a.apk","size":9000000},
          {"name":"OpenTune-v0.3.0-arm64-v8a.apk","browser_download_url":"https://x/arm64.apk","size":9300000},
          {"name":"OpenTune-v0.3.0-universal.apk","browser_download_url":"https://x/universal.apk","size":11800000},
          {"name":"SHA256SUMS.txt","browser_download_url":"https://x/sums","size":300}
         ]}
        """,
    ).jsonObject

    @Test fun picksTheApkForThePhonesProcessor() {
        val r = UpdateCheck.parse(release, listOf("arm64-v8a", "armeabi-v7a", "armeabi"))!!
        assertEquals("0.3.0", r.version)
        assertEquals("OpenTune-v0.3.0-arm64-v8a.apk", r.apk?.name)
        assertEquals(9_300_000L, r.apk?.bytes)
        assertEquals("SHA256SUMS.txt", r.sums?.name)
        assertEquals("Notes", r.notes)
    }

    @Test fun fallsBackToUniversal() {
        assertEquals("OpenTune-v0.3.0-universal.apk", UpdateCheck.parse(release, listOf("riscv64"))?.apk?.name)
    }

    @Test fun readsTheVersionFromAnApkName() {
        assertEquals("0.5.0", Updater.versionOf("OpenTune-v0.5.0-arm64-v8a.apk"))
        assertEquals("0.4.10", Updater.versionOf("OpenTune-v0.4.10-universal.apk"))
        assertEquals("1.2", Updater.versionOf("OpenTune-v1.2-x86_64.apk"))
        assertEquals("1.2.0", Updater.versionOf("NepTune-v1.2.0-arm64-v8a.apk"))
        assertNull(Updater.versionOf("NepTune-TV-v1.2.0.apk"))
        assertNull(Updater.versionOf("OpenTune-v0.5.0-arm64-v8a.apk.part"))
        assertNull(Updater.versionOf("notes.txt"))
    }

    @Test fun readsSha256sumOutput() {
        val sums = """
            0f1e2d3c  OpenTune-v0.3.0-arm64-v8a.apk
            aabbccdd *OpenTune-v0.3.0-universal.apk
        """.trimIndent()
        assertEquals("0f1e2d3c", Updater.expectedSum(sums, "OpenTune-v0.3.0-arm64-v8a.apk"))
        assertEquals("aabbccdd", Updater.expectedSum(sums, "OpenTune-v0.3.0-universal.apk"))
        assertNull(Updater.expectedSum(sums, "OpenTune-v0.3.0-x86_64.apk"))
    }

    @Test fun readsTheLatestReleaseFromWhereTheReleasesPageLeads() {
        val r = UpdateCheck.fromPage("https://github.com/tejasss/NepTune/releases/tag/v1.2.0")!!
        assertEquals("1.2.0", r.version)
        // The universal APK, the one file every release has: a name of the phone's own processor led to nothing.
        assertEquals("NepTune-v1.2.0-universal.apk", r.apk?.name)
        assertEquals("https://github.com/tejasss/NepTune/releases/download/v1.2.0/NepTune-v1.2.0-universal.apk", r.apk?.url)
        assertEquals("https://github.com/tejasss/NepTune/releases/download/v1.2.0/SHA256SUMS.txt", r.sums?.url)
        // No release yet: the page stays on the release list.
        assertNull(UpdateCheck.fromPage("https://github.com/tejasss/NepTune/releases"))
    }

    @Test fun readsTheNewestReleaseFromTheWebsitesList() {
        fun entry(version: String, extra: String = "") =
            """{"tag_name":"$version","html_url":"https://x/$version"$extra,"assets":[{"name":"NepTune-$version-universal.apk","browser_download_url":"https://x/$version.apk","size":26000000},{"name":"SHA256SUMS.txt","browser_download_url":"https://x/sums","size":96}]}"""
        fun read(list: String) = UpdateCheck.fromSite(Json.parseToJsonElement(list), listOf("arm64-v8a"))
        val r = read("""[${entry("v1.13.9")},${entry("v1.13.10", ""","highlights":["One","Two"]""")},{"tag_name":"ios-v2.0","assets":[]},5]""")!!
        assertEquals("1.13.10", r.version)
        assertEquals("NepTune-v1.13.10-universal.apk", r.apk?.name)
        assertEquals(26_000_000L, r.apk?.bytes)
        assertEquals("• One\n• Two", r.notes)
        for (none in listOf("[]", "{}", "[{}]", """[{"tag_name":"v9.9.9","assets":[]}]""")) assertNull(none, read(none))
    }

    @Test fun takesOnlyAVersionFromTheServer() {
        fun read(body: String) = UpdateCheck.fromServer(com.opentune.data.server.AppServer.Reply(200, body))
        val r = read("""{"version":"1.13.10","notes":"- New","apk":"https://evil.test/x.apk"}""")!!
        assertEquals("1.13.10", r.version)
        assertEquals("- New", r.notes)
        assertEquals("https://github.com/tejasss/NepTune/releases/download/v1.13.10/NepTune-v1.13.10-universal.apk", r.apk?.url)
        for (bad in listOf("", "[]", "{}", """{"version":"../../x"}""", """{"version":"1.2/../../../evil"}""", """{"version":"latest"}""", """{"version":""}""")) assertNull(bad, read(bad))
    }

    @Test fun asksTheNextWhenOneFails() = kotlinx.coroutines.runBlocking<Unit> {
        val asked = mutableListOf<Int>()
        fun way(n: Int, r: () -> UpdateCheck.Result): suspend () -> UpdateCheck.Result = { asked += n; r() }
        val failed = UpdateCheck.Result.Failed("no")
        assertEquals(UpdateCheck.Result.UpToDate, UpdateCheck.firstAnswer(listOf(way(1) { failed }, way(2) { throw java.io.IOException("cut off") }, way(3) { UpdateCheck.Result.UpToDate }, way(4) { failed })))
        assertEquals(listOf(1, 2, 3), asked)
        assertEquals(failed, UpdateCheck.firstAnswer(listOf(way(1) { throw java.io.IOException("x") }, way(2) { failed })))
    }
}
