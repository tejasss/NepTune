package com.opentune.data

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** What Android's own backup takes: past 25 MB it takes nothing, and sign-ins never go in it. */
class BackupRulesTest {
    private fun excluded(file: String, section: String): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/xml/$file"))
        val list = (doc.getElementsByTagName(section).item(0) as Element).getElementsByTagName("exclude")
        return (0 until list.length).map { (list.item(it) as Element).run { getAttribute("domain") + ":" + getAttribute("path") } }.toSet()
    }
    private val large = listOf("downloads", "library-artwork", "library-cache", "lyrics-cache", "music-folder-art").map { "file:$it" }
    private val signIns = listOf("account", "lastfm", "listenbrainz", "subsonic", "telegram", "discord", "audio_addons").map { "sharedpref:$it.xml" } + "root:app_webview"
    private val kept = listOf("library.json", "history.json", "history-older.db", "taste_matches.json", "podcasts.json", "followed-artists.json", "radio.json").map { "file:$it" }

    @Test fun theBackupStaysSmallKeepsWhatMattersAndNoSignIns() {
        for (rules in listOf(excluded("backup_rules.xml", "full-backup-content"), excluded("data_extraction_rules.xml", "cloud-backup"))) {
            assertTrue((large + signIns - rules).toString(), rules.containsAll(large + signIns))
            assertTrue(kept.none { it in rules })
        }
        assertTrue(excluded("data_extraction_rules.xml", "device-transfer").containsAll(signIns))
    }
}
