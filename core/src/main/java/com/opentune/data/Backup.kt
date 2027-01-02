package com.opentune.data

import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.match.TasteMatches
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.radio.Radio
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One JSON file with what's kept on the phone. No sign-ins and no downloaded audio.
 * Files from before podcasts, followed artists and radio were added restore too: a part
 * the file doesn't have is left as it is.
 */
object Backup {
    private class Part(val key: String, val export: () -> JsonElement, val restore: (JsonElement) -> Unit)

    private val parts = listOf(
        Part("settings", { AppSettings.exportJson() }, { AppSettings.importJson(it) }),
        Part("history", { History.exportJson() }, { History.importJson(it) }),
        // After "history", which starts the history over. Versions that don't know it restore the newest plays.
        Part("olderHistory", { History.exportOlderJson() }, { History.importOlderJson(it) }),
        Part("library", { LibraryStore.exportJson() }, { LibraryStore.importJson(it) }),
        Part("podcasts", { Podcasts.exportJson() }, { Podcasts.importJson(it) }),
        Part("followedArtists", { NewReleases.exportJson() }, { NewReleases.importJson(it) }),
        Part("radio", { Radio.exportJson() }, { Radio.importJson(it) }),
        Part("tasteMatch", { TasteMatches.exportJson() }, { TasteMatches.importJson(it) }),
    )

    fun export(): JsonObject = buildJsonObject {
        put("app", "NepTune")
        put("version", 1)
        parts.forEach { put(it.key, it.export()) }
    }

    /** [text] as a backup; throws when it isn't one. */
    fun read(text: String): JsonObject {
        val doc = runCatching { AppSettings.json.parseToJsonElement(text) }.getOrNull() as? JsonObject
        if (doc == null || parts.none { it.key in doc }) throw IllegalArgumentException("not a NepTune backup")
        return doc
    }

    /** Puts [doc] in place of what's here. If a part can't be read, everything goes back as it was. */
    fun restore(doc: JsonObject) {
        val before = export()
        try {
            parts.forEach { part -> doc[part.key]?.let { part.restore(it) } }
        } catch (e: Exception) {
            parts.forEach { part -> before[part.key]?.let { old -> runCatching { part.restore(old) } } }
            throw e
        }
    }
}
