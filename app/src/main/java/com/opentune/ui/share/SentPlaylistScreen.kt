package com.opentune.ui.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.opentune.data.Pills
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SentPlaylists
import com.opentune.data.library.SentPlaylists.Opened
import com.opentune.i18n.Tr
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.SongListItem
import com.opentune.ui.components.SongRowPlaceholder
import com.opentune.ui.library.songCount
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Text

/** A playlist someone sent as a link: to play, or to keep as one of this phone's own. */
@Composable
fun SentPlaylistScreen(link: String, contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit, onOpenPlaylist: (String) -> Unit) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    val opened = produceState<Opened?>(null, link, attempt) { 
        value = null
        value = SentPlaylists.open(link)
        // The songs show at once; their covers follow.
        (value as? Opened.Found)?.let { value = Opened.Found(SentPlaylists.withCovers(it.playlist)) }
    }.value
    var kept by rememberSaveable { mutableStateOf<String?>(null) }
    SentPlaylistPage(opened, contentPadding, actions, onBack, onRetry = { attempt++ }, saved = kept != null) { playlist ->
        val id = kept ?: LibraryStore.createPlaylist(playlist.name).also { id ->
            LibraryStore.addAllToPlaylist(id, playlist.songs.map { it.toSong() })
            kept = id
            Pills.done("Saved as a playlist", context)
        }
        onOpenPlaylist(id)
    }
}

@Composable
internal fun SentPlaylistPage(
    /** Null while it's being opened. */
    opened: Opened?,
    contentPadding: PaddingValues,
    actions: SongActions,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    saved: Boolean,
    onSave: (com.opentune.data.library.SentPlaylist) -> Unit,
) {
    val playlist = (opened as? Opened.Found)?.playlist
    val title = playlist?.name?.ifBlank { null } ?: Tr.t("Shared playlist")
    val songs = remember(playlist) { playlist?.songs.orEmpty().map { it.toSong() } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") { PageHeader(title, onBack = onBack) }
        when {
            playlist != null -> {
                item(key = "do") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Text(songCount(songs.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SheetButton("Play", onClick = { actions.playAll(songs, 0, false, title) }, tone = SheetTone.Primary, icon = ImageVector.vectorResource(AppIcons.PlayArrow), modifier = Modifier.weight(1f))
                            SheetButton(if (saved) "Open playlist" else "Save playlist", onClick = { onSave(playlist) }, icon = ImageVector.vectorResource(AppIcons.PlaylistAdd), modifier = Modifier.weight(1f))
                        }
                    }
                }
                itemsIndexed(songs, key = { _, s -> s.videoId }) { i, s ->
                    SongListItem(
                        song = s,
                        onClick = { actions.playAll(songs, i, false, title) },
                        isCurrent = s.videoId == actions.currentVideoId,
                        isPlaying = actions.isPlaying,
                        onPlayNext = { actions.playNext(s) },
                        onAddToQueue = { actions.addToQueue(s) },
                    )
                }
            }
            opened == null -> items(8, key = { "loading-$it" }) { SongRowPlaceholder() }
            else -> item(key = "why") {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        when (opened) {
                            Opened.Gone -> "This link has run out. Ask your friend to send a new one."
                            Opened.NoAnswer -> "That link couldn't be opened. Check your connection and try again."
                            else -> "That link is incomplete. Ask your friend to send it again."
                        },
                        style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                    )
                    if (opened == Opened.NoAnswer) { Spacer(Modifier.height(16.dp)); SheetButton("Try again", onClick = onRetry) }
                }
            }
        }
    }
}
