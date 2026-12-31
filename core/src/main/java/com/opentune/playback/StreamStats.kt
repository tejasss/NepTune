package com.opentune.playback

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.opentune.data.NerdStats
import com.opentune.data.download.Downloads
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.local.LocalMusic
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.model.durationMillis
import com.opentune.data.radio.Radio
import com.opentune.data.subsonic.Subsonic

/** What the stats and the player's labels say of the stream playing: where it's from and how good it is. */
@OptIn(UnstableApi::class)
internal class StreamStats(private val context: Context, private val player: () -> Player?, private val choices: StartupChoices) {
    /**
     * The song's average bitrate from its size and length, for a file or stream that
     * doesn't say (most local files, downloads and cached streams): the file's size on
     * disk, the media index's for a song on the phone, or the song cache's record of the
     * stream's length. Null when neither is known.
     */
    private fun averageKbps(item: MediaItem, uri: Uri?): Int? = runCatching {
        val player = player()
        val ms = player?.duration?.takeIf { it > 0 && player.currentMediaItem?.mediaId == item.mediaId }
            ?: item.toSong().durationMillis().takeIf { it > 0 } ?: return@runCatching null
        val bytes: Long? = when {
            uri?.scheme == "file" -> uri.path?.let { java.io.File(it).length() }?.takeIf { it > 0 }
            LocalMusic.isLocal(item.mediaId) -> context.contentResolver.query(LocalMusic.contentUri(item.mediaId), arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }?.takeIf { it > 0 }
            com.opentune.data.telegram.Telegram.isTelegram(item.mediaId) -> com.opentune.data.telegram.Telegram.track(item.mediaId)?.size?.takeIf { it > 0 }
            else -> uri?.let { u -> cacheKeyOf(withoutStartup(choices.selectedUri(u))) }?.let { key ->
                androidx.media3.datasource.cache.ContentMetadata.getContentLength(AudioCache.get(context).getContentMetadata(key))
            }?.takeIf { it > 0 }
        }
        bytes?.let { (it * 8 / ms).toInt() }?.takeIf { it in 8..20_000 }
    }.getOrNull()

    fun update() {
        val item = player()?.currentMediaItem
        val uri = item?.localConfiguration?.uri?.let(choices::selectedUri)
        val key = uri?.let(::externalStreamKeyOf)
        val rendition = if (item != null && key != null) ExternalStreams.get(item.mediaId, key) else null
        // The lookup label can say "lossless requested" long after decoding starts.
        // Stats describe the playing source; codec/quality come from the decoder.
        ExternalStreams.playing(item?.mediaId, key)
        NerdStats.onExternalSource(rendition?.provider)
        val downloaded = item?.let { com.opentune.data.download.Downloads.entryNow(it.mediaId) }
            ?.takeIf { uri?.scheme == "file" && it.path == uri.path }
        val provider = when {
            item == null -> "No track selected"
            rendition != null -> rendition.provider
            uri?.let(::startupToken) != null -> "Loading audio…"
            LocalMusic.isLocal(item.mediaId) -> "Local file"
            Radio.isRadio(item.mediaId) -> "Internet radio"
            com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(item.mediaId) -> "Podcast feed"
            Subsonic.isSubsonic(item.mediaId) -> "Your music server"
            com.opentune.data.telegram.Telegram.isTelegram(item.mediaId) -> "Telegram"
            uri?.scheme == "file" -> downloaded?.source?.let { "$it · downloaded" } ?: "Downloaded file"
            else -> StreamResolver.engineFor(item.mediaId, uri?.let(::isUpgradedUri) == true)?.let { "YouTube · $it" } ?: "YouTube · cached stream or resolving"
        }
        NerdStats.onPlaybackSource(NerdStats.Source(provider, rendition?.bits ?: downloaded?.bits, rendition?.sampleRate ?: downloaded?.sampleRate,
            rendition?.kbps ?: (if (rendition == null && item != null && uri?.let(::videoIdOf) != null)
                StreamResolver.bitrateFor(item.mediaId, isUpgradedUri(uri)) else null) ?: item?.let { averageKbps(it, uri) },
            selectionDetail = if (item != null && uri?.let(::videoIdOf) != null && uri.let(::startupToken) == null)
                ExternalStreams.selectionDetail(item.mediaId) else null, mediaId = item?.mediaId))
    }
}
