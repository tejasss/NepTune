package com.opentune.ui.match

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.Pills
import com.opentune.data.account.AccountStore
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.match.TasteCard
import com.opentune.data.match.TasteFriend
import com.opentune.data.match.TasteMailbox
import com.opentune.data.match.TasteMatch
import com.opentune.data.match.TasteMatches
import com.opentune.data.metadata.ArtistGenres
import com.opentune.data.model.Song
import com.opentune.data.reco.SongIdentity
import com.opentune.data.settings.AppSettings
import com.opentune.data.together.Channel
import com.opentune.data.together.Channels
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.NavRow
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.SongListItem
import com.opentune.ui.components.SongRowPlaceholder
import com.opentune.ui.library.songCount
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.together.QrCode
import com.opentune.ui.wrapped.type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The two colours of a match: this phone's person and the friend. */
private val MINE = Color(0xFF8C6AF0)
private val THEIRS = Color(0xFFFF7A5C)

/** This phone's card, made again as its listening, likes, name and artists' genres change; null while it's first made. */
@Composable
internal fun rememberMyCard(): TasteCard? {
    val records by History.records.collectAsState()
    val liked by LibraryStore.liked.collectAsState()
    val hidden by LibraryStore.hidden.collectAsState()
    val genres by ArtistGenres.genres.collectAsState()
    val name by TasteMatches.name.collectAsState()
    val account by AccountStore.account.collectAsState()
    val card = produceState<TasteCard?>(null, records, liked, hidden, genres, name, account) {
        TasteMatches.shownName = account?.name?.substringBefore(' ')
        value = withContext(Dispatchers.Default) { TasteMatches.myCard(TasteMatches.nameOr(TasteMatches.shownName), records, liked) }
    }.value
    val artists = card?.artists?.map { it.name }
    LaunchedEffect(artists) { if (card != null) TasteMatches.learnGenres(card) }
    return card
}

/** While a page shows this phone's code, a friend who scans it can answer at once (see TasteMailbox). */
@Composable
internal fun AwaitAnswers(mine: TasteCard?) {
    if (mine?.enough != true) return
    LaunchedEffect(Unit) {
        TasteMatches.given()
        TasteMailbox.whileOpen()
    }
}

/** What to call a friend whose card has no name. */
private fun TasteCard.shownName() = name.ifBlank { Tr.t("Your friend") }

/** Taste Match: this phone's code for a friend to scan, a way to scan theirs, and everyone matched with. */
@Composable
fun TasteMatchScreen(contentPadding: PaddingValues, incoming: String?, onBack: () -> Unit, onOpen: (Int) -> Unit) {
    val context = LocalContext.current
    val friends by TasteMatches.friends.collectAsState()
    val mine = rememberMyCard()
    var scanning by remember { mutableStateOf(false) }
    val channels by Channels.saved.collectAsState()
    AwaitAnswers(mine)
    // A link opens its match once, not again when this page is come back to.
    var taken by rememberSaveable { mutableStateOf(false) }

    fun take(text: String) = when (val added = TasteMatches.add(TasteCard.find(text))) {
        is TasteMatches.Added.Friend -> onOpen(added.id)
        TasteMatches.Added.Own -> Pills.info(Tr.t("That's your own code. Send it to a friend to compare."), context)
        TasteMatches.Added.Unreadable -> Pills.error(Tr.t("That isn't a Taste Match code, or part of it is missing"), context)
    }
    LaunchedEffect(incoming) { if (incoming != null && !taken) { taken = true; take(incoming) } }
    if (scanning) com.opentune.ui.account.CodesDialog({ scanning = false }, taste = ::take)
    TasteMatchPage(
        mine, friends, contentPadding, onBack, onOpen,
        onScan = {
            if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) scanning = true
            else Pills.error(Tr.t("This device has no camera"), context)
        },
        onShare = { mine?.let { shareCard(context, it) } },
        channels = channels,
        onChannel = { c -> c.room?.let { com.opentune.ui.Links.open(Channels.link(it, c.name)) } },
    )
}

@Composable
internal fun TasteMatchPage(
    mine: TasteCard?,
    friends: List<TasteFriend>,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpen: (Int) -> Unit,
    onScan: () -> Unit,
    onShare: () -> Unit,
    channels: List<Channel> = emptyList(),
    onChannel: (Channel) -> Unit = {},
) {
    var naming by remember { mutableStateOf(false) }
    if (naming) NameDialog(mine?.name.orEmpty()) { naming = false }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") {
            PageHeader("Friends", onBack = onBack)
            Text(
                "Taste Match shows how close your taste is to a friend's, with a blend of both to play. Let them scan your code, or scan theirs.",
                Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item(key = "code") {
            Column(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(AppShapes.extraLarge)
                    .background(MaterialTheme.colorScheme.surfaceContainer).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when {
                    mine == null -> Box(Modifier.widthIn(max = CODE_SIZE).fillMaxWidth().aspectRatio(1f))
                    !mine.enough -> Text(
                        "Your code is ready once you've played a few songs from a few artists. You can still scan a friend's.",
                        style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                    )
                    else -> {
                        CodeCard(mine)
                        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                mine.name.ifBlank { Tr.t("Add your name") },
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            IconButton(onClick = { naming = true }) { Icon(ImageVector.vectorResource(AppIcons.Edit), "Change your name", Modifier.size(20.dp)) }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SheetButton("Scan a friend's", onClick = onScan, tone = SheetTone.Primary, icon = ImageVector.vectorResource(AppIcons.QrCodeScanner), modifier = Modifier.weight(1f))
                    if (mine?.enough == true) SheetButton("Send link", onClick = onShare, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.weight(1f))
                }
            }
        }
        item(key = "private") {
            Text(
                "Your code holds your name and your top artists, genres and songs, and nothing else about your listening. It goes only to whoever you show or send it to.",
                Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (friends.isNotEmpty()) {
            item(key = "friends-head") { SectionHeader("Your friends") }
            item(key = "friends") {
                GroupCard {
                    friends.forEach { f ->
                        val card = f.card ?: return@forEach
                        val percent = remember(mine, f) { mine?.let { TasteMatch(it, card).percent } }
                        NavRow(
                            card.shownName(), onClick = { onOpen(card.id) },
                            summary = card.artists.take(3).joinToString(", ") { it.name },
                            leading = { Initial(card.shownName(), 40.dp, THEIRS) },
                            badge = percent?.let { "$it%" },
                        )
                    }
                }
            }
        }
        if (channels.isNotEmpty()) {
            item(key = "channels-head") { SectionHeader("Your channels") }
            item(key = "channels") {
                GroupCard {
                    channels.sortedByDescending { it.pinned }.forEach { c ->
                        NavRow(c.title, onClick = { onChannel(c) }, summary = "Listen together here", icon = ImageVector.vectorResource(AppIcons.Groups))
                    }
                }
            }
        }
    }
}

private val CODE_SIZE = 300.dp

/** The code itself: dark on white whatever the theme, which is what scanners want. */
@Composable
private fun CodeCard(card: TasteCard) {
    Box(Modifier.widthIn(max = CODE_SIZE).fillMaxWidth().aspectRatio(1f).clip(AppShapes.large).background(Color.White).padding(16.dp)) {
        QrCode(card.link, Modifier.fillMaxSize(), description = "Your Taste Match code", light = true)
    }
}

@Composable
private fun NameDialog(now: String, onClose: () -> Unit) {
    var draft by remember { mutableStateOf(now) }
    FloatingDialog(
        onDismissRequest = onClose,
        title = { Text("Your name") },
        text = { OutlinedTextField(draft, { draft = it.take(TasteCard.MAX_NAME) }, singleLine = true, modifier = Modifier.fillMaxWidth(), supportingText = { Text("What friends see beside your match") }) },
        confirmButton = { SheetButton("Save", tone = SheetTone.Primary, onClick = { TasteMatches.setName(draft); onClose() }) },
        dismissButton = { SheetButton("Cancel", onClick = onClose, closes = true) },
    )
}

/** A person as a circle with the first letter of their name. */
@Composable
private fun Initial(name: String, size: Dp, color: Color) {
    val letter = name.trim().let { if (it.isEmpty()) "?" else String(Character.toChars(it.codePointAt(0))) }.uppercase()
    Box(Modifier.size(size).clip(CircleShape).background(color).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        Text(letter, color = Color(0xFF17101F), fontWeight = FontWeight.Bold, fontSize = (size.value * 0.44f).sp)
    }
}

private fun shareCard(context: Context, card: TasteCard) {
    val text = Tr.f("How close is our taste in music? Open this in NepTune to find out.\n{0}", card.link)
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), Tr.t("Send your Taste Match")))
}

// ---- One match ----

/** One song of the blend, with whose it is. */
internal data class BlendSong(val song: Song, val from: TasteMatch.From)

/** The blend's songs that are named so far, one version of each, without what this phone's person hid. */
internal fun blendSongs(match: TasteMatch, named: Map<String, SongRef>, hides: (Song) -> Boolean): List<BlendSong> {
    val picks = match.blend.mapNotNull { p -> named[p.videoId]?.toSong()?.takeUnless(hides)?.let { BlendSong(it, p.from) } }
    val from = picks.associateBy { it.song.videoId }
    return SongIdentity.distinct(picks.map { it.song }).mapNotNull { from[it.videoId] }
}

/** A friend's match: how close, what's shared, what of theirs to try, and the blend. */
@Composable
fun TasteFriendScreen(id: Int, contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit, onOpenPlaylist: (String) -> Unit, onTogether: () -> Unit = {}) {
    val context = LocalContext.current
    val friends by TasteMatches.friends.collectAsState()
    val friend = friends.firstOrNull { it.card?.id == id }
    val theirs = friend?.card
    if (theirs == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val mine = rememberMyCard()
    val hidden by LibraryStore.hidden.collectAsState()
    val match = remember(mine, theirs) { mine?.let { TasteMatch(it, theirs) } }
    var attempt by remember { mutableIntStateOf(0) }
    // Null while asking; false when the names couldn't be had.
    val looked = produceState<Boolean?>(null, theirs, attempt) { value = null; value = TasteMatches.nameSongs(id) }.value
    val songs = produceState<List<BlendSong>?>(null, match, friend.songs, hidden) {
        val m = match ?: return@produceState
        value = withContext(Dispatchers.Default) {
            val named = (TasteMatches.known(m.mine.songs) + friend.songs).associateBy { it.videoId }
            blendSongs(m, named, hidden::hides)
        }
    }.value
    var confirming by remember { mutableStateOf(false) }
    var showingCode by remember { mutableStateOf(false) }
    val title = Tr.f("You and {0}", theirs.shownName())
    if (confirming) FloatingDialog(
        onDismissRequest = { confirming = false },
        title = { Text(Tr.f("Remove your match with {0}?", theirs.shownName())) },
        text = { Text("You can match again with their code. Playlists you saved stay.") },
        confirmButton = { SheetButton("Remove", tone = SheetTone.Danger, onClick = { confirming = false; TasteMatches.remove(id) }) },
        dismissButton = { SheetButton("Cancel", onClick = { confirming = false }, closes = true) },
    )
    val room by Together.room.collectAsState()
    val inRoom = room?.takeIf { it.phase == Together.Phase.Live }
    val canShare = mine?.enough == true && theirs.mail != null && friend.sharedAt == null
    // Asked once, as the match first opens; the button stays for later.
    if (canShare && !friend.asked) FloatingDialog(
        onDismissRequest = { TasteMatches.asked(id) },
        title = { Text(Tr.f("Share yours with {0}?", theirs.shownName())) },
        text = { Text(Tr.f("{0} sees this match too. They get your name and your top artists, genres and songs.", theirs.shownName())) },
        confirmButton = { SheetButton("Share", tone = SheetTone.Primary, onClick = { TasteMatches.shareBack(id) }) },
        dismissButton = { SheetButton("Not now", onClick = { TasteMatches.asked(id) }, closes = true) },
    )
    if (showingCode && mine != null) AwaitAnswers(mine)
    if (showingCode && mine != null) FloatingCard(onDismiss = { showingCode = false }, title = Tr.f("For {0} to scan", theirs.shownName())) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            CodeCard(mine)
            Spacer(Modifier.height(16.dp))
            SheetButton("Send link instead", onClick = { shareCard(context, mine) }, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.fillMaxWidth())
        }
    }
    TasteFriendPage(
        title, match, songs, looked, contentPadding, actions, onBack,
        onShowCode = when {
            mine?.enough != true || friend.sharedAt != null -> null
            // A code from before cards could be sent back: shown for them to scan, as then.
            else -> ({ if (canShare) TasteMatches.shareBack(id) else showingCode = true })
        },
        shared = friend.sharedAt != null,
        inviteLabel = if (inRoom != null) "Invite to your room" else "Listen together",
        onInvite = { if (inRoom != null) com.opentune.ui.together.shareRoom(context, inRoom.code, inRoom.channel) else onTogether() },
        onRetry = { attempt++ },
        onSave = { list ->
            val copy = LibraryStore.createPlaylist(title)
            LibraryStore.addAllToPlaylist(copy, list)
            Pills.done("Saved as a playlist", context)
            onOpenPlaylist(copy)
        },
        onRemove = { confirming = true },
    )
}

/** The match in a few words. */
internal fun verdict(percent: Int): String = when {
    percent >= 85 -> "Practically the same person"
    percent >= 65 -> "You'd share headphones"
    percent >= 45 -> "Plenty in common"
    percent >= 20 -> "Some common ground"
    else -> "Opposites. Time to swap songs"
}

@Composable
internal fun TasteFriendPage(
    title: String,
    /** Null while this phone's own card is made. */
    match: TasteMatch?,
    songs: List<BlendSong>?,
    /** Whether every song's name was found: null while asking. */
    looked: Boolean?,
    contentPadding: PaddingValues,
    actions: SongActions,
    onBack: () -> Unit,
    onShowCode: (() -> Unit)?,
    onRetry: () -> Unit,
    onSave: (List<Song>) -> Unit,
    onRemove: () -> Unit,
    /** They have this match on their phone too, or it's on its way. */
    shared: Boolean = false,
    inviteLabel: String = "Listen together",
    onInvite: () -> Unit = {},
) {
    val list = remember(songs) { songs.orEmpty().map { it.song } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") {
            PageHeader(title, onBack = onBack) {
                IconButton(onClick = onRemove) { Icon(ImageVector.vectorResource(AppIcons.DeleteOutline), "Remove this match") }
            }
        }
        if (match == null) return@LazyColumn
        val name = match.theirs.shownName()
        item(key = "score") { ScoreCard(match, onShowCode, shared, inviteLabel, onInvite) }
        if (match.sharedArtists.isNotEmpty()) item(key = "shared") { Names("You both play", match.sharedArtists.take(8), MINE, THEIRS) }
        if (match.sharedGenres.isNotEmpty()) item(key = "genres") { Names("Genres in common", match.sharedGenres, MINE, THEIRS) }
        if (match.theirsToTry.isNotEmpty()) item(key = "try") { Names(Tr.f("From {0}, for you to try", name), match.theirsToTry.take(6), THEIRS, THEIRS) }
        item(key = "blend-head") {
            SectionHeader("Your blend", subtitle = if (list.isEmpty()) null else songCount(list.size))
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SheetButton("Play", onClick = { actions.playAll(list, 0, false, title) }, enabled = list.isNotEmpty(), tone = SheetTone.Primary, icon = ImageVector.vectorResource(AppIcons.PlayArrow), modifier = Modifier.weight(1f))
                SheetButton("Save playlist", onClick = { onSave(list) }, enabled = list.isNotEmpty() && looked != null, icon = ImageVector.vectorResource(AppIcons.PlaylistAdd), modifier = Modifier.weight(1f))
            }
        }
        itemsIndexed(songs.orEmpty(), key = { _, it -> it.song.videoId }) { i, it ->
            SongListItem(
                song = it.song,
                onClick = { actions.playAll(list, i, false, title) },
                modifier = Modifier.animateItem(),
                isCurrent = it.song.videoId == actions.currentVideoId,
                isPlaying = actions.isPlaying,
                onPlayNext = { actions.playNext(it.song) },
                onAddToQueue = { actions.addToQueue(it.song) },
                tag = { Whose(it.from, name) },
            )
        }
        // Names still on their way, after the songs already known.
        if (songs == null || looked == null) items(if (list.isEmpty()) 6 else 2, key = { "loading-$it" }) { SongRowPlaceholder() }
        else if (looked == false) item(key = "offline") {
            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    Tr.f("Couldn't look up the rest of {0}'s songs. Check the connection and try again.", name),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                SheetButton("Try again", onClick = onRetry)
            }
        }
    }
}

/** The figure in a ring of both people's colours, what it means, and the way to give the friend theirs. */
@Composable
private fun ScoreCard(match: TasteMatch, onShowCode: (() -> Unit)?, shared: Boolean, inviteLabel: String, onInvite: () -> Unit) {
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    val shown = remember { Animatable(if (still) match.percent.toFloat() else 0f) }
    LaunchedEffect(match.percent) { if (still) shown.snapTo(match.percent.toFloat()) else shown.animateTo(match.percent.toFloat(), tween(1_100)) }
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    val said = Tr.f("{0}% match", match.percent)
    Column(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(AppShapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceContainer).padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(196.dp).clearAndSetSemantics { contentDescription = said }, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val width = 16.dp.toPx()
                val box = Size(size.width - width, size.height - width)
                val at = Offset(width / 2, width / 2)
                drawArc(track, 0f, 360f, false, at, box, style = Stroke(width))
                val brush = Brush.linearGradient(listOf(MINE, THEIRS), Offset(0f, 0f), Offset(size.width, size.height))
                if (shown.value > 0.5f) drawArc(brush, -90f, 360f * shown.value / 100f, false, at, box, style = Stroke(width, cap = StrokeCap.Round))
            }
            Text("${shown.value.toInt()}%", style = type(54.sp, FontWeight.ExtraBold, MaterialTheme.colorScheme.onSurface))
        }
        Text(
            verdict(match.percent), Modifier.padding(top = 16.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
        )
        if (match.sharedSongs.isNotEmpty()) Text(
            if (match.sharedSongs.size == 1) Tr.t("1 favourite song in common") else Tr.f("{0} favourite songs in common", match.sharedSongs.size),
            Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (shared) Text(
            Tr.f("Shared with {0}", match.theirs.shownName()),
            Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        if (onShowCode != null) {
            SheetButton(Tr.f("Let {0} see it too", match.theirs.shownName()), onClick = onShowCode, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
        }
        SheetButton(inviteLabel, onClick = onInvite, icon = ImageVector.vectorResource(AppIcons.Groups), modifier = Modifier.fillMaxWidth())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Names(title: String, names: List<String>, from: Color, to: Color) {
    SectionHeader(title)
    FlowRow(
        Modifier.padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val wash = Brush.linearGradient(listOf(from.copy(alpha = 0.26f), to.copy(alpha = 0.26f)))
        names.forEach {
            Text(
                it, Modifier.clip(CircleShape).background(wash).padding(horizontal = 14.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Whose song it is, small, before the artist: one dot for one of you, two for both. */
@Composable
private fun Whose(from: TasteMatch.From, name: String) {
    val said = when (from) {
        TasteMatch.From.BOTH -> Tr.t("You both play this")
        TasteMatch.From.ME -> Tr.t("From you")
        TasteMatch.From.THEM -> Tr.f("From {0}", name)
    }
    Row(Modifier.padding(end = 6.dp).clearAndSetSemantics { contentDescription = said }, horizontalArrangement = Arrangement.spacedBy((-3).dp)) {
        if (from != TasteMatch.From.THEM) Box(Modifier.size(9.dp).clip(CircleShape).background(MINE))
        if (from != TasteMatch.From.ME) Box(Modifier.size(9.dp).clip(CircleShape).background(THEIRS))
    }
}
