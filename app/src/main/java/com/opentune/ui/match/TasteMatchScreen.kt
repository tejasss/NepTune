package com.opentune.ui.match

import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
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
import com.opentune.data.match.TasteLinks
import com.opentune.data.match.TasteMailbox
import com.opentune.data.match.TasteMatch
import com.opentune.data.match.TasteMatches
import com.opentune.data.match.TasteMatches.Circle
import com.opentune.data.match.TasteMatches.Person
import com.opentune.data.match.TasteMatches.Side
import com.opentune.data.match.TasteMatches.Status
import com.opentune.data.metadata.ArtistGenres
import com.opentune.data.model.Song
import com.opentune.data.reco.SongIdentity
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import com.opentune.data.together.Channel
import com.opentune.data.together.Channels
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import com.opentune.push.FriendPush
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.MenuRow
import com.opentune.ui.components.NavRow
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.SongListItem
import com.opentune.ui.components.SongRowPlaceholder
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.components.UpdateDot
import com.opentune.ui.library.songCount
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.together.QrCode
import com.opentune.ui.wrapped.type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

/** While the Friends pages are open, what friends send comes in at once; for someone nobody can write to, nothing connects. */
@Composable
private fun ListenForFriends() {
    val reachable by TasteMatches.reachable.collectAsState()
    if (reachable) LaunchedEffect(Unit) { TasteMailbox.whileOpen() }
}

/** What to call a friend whose card has no name. */
private fun TasteCard.shownName() = named(name)
private fun named(name: String) = name.ifBlank { Tr.t("Your friend") }

/** Why there's no card to share yet. */
private fun notReady() = Tr.t("Your card is ready to share once you've played a few songs from a few artists")

/** What a Friends page asks before doing it. */
private sealed interface Ask {
    /** The first person to be told: the name they'll see, before it's ever sent. */
    data class Name(val whose: String, val asking: Boolean, val go: () -> Unit) : Ask
    data class Share(val person: Person) : Ask
    data class Unfollow(val person: Person) : Ask
    data class Remove(val person: Person) : Ask
    data class Block(val person: Person) : Ask
    data class Unblock(val key: String, val name: String) : Ask
    /** Added from a code with no key in it: they can't be told. */
    data class CantTell(val key: String, val name: String) : Ask
}

/** Friends: who has whose card, what they've asked for, and the ways to add someone. */
@Composable
fun TasteMatchScreen(contentPadding: PaddingValues, incoming: String?, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val circle by TasteMatches.circle.collectAsState()
    val mine = rememberMyCard()
    var scanning by remember { mutableStateOf(false) }
    var showingCode by rememberSaveable { mutableStateOf(false) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    val channels by Channels.saved.collectAsState()
    val sendLink = rememberSendLink()
    ListenForFriends()
    // A link opens its match once, not again when this page is come back to.
    var taken by rememberSaveable { mutableStateOf(false) }

    fun added(card: TasteCard, told: Boolean) {
        when (val a = if (told) TasteMatches.follow(card) else TasteMatches.add(card)) {
            is TasteMatches.Added.Friend -> {
                if (card.mail == null && !TasteMatches.friendIsReachable(a.key)) { ask = Ask.CantTell(a.key, card.shownName()); return }
                if (told) Pills.info(toldNote(card.shownName(), TasteMatches.myName()), context)
                onOpen(a.key)
            }
            else -> Unit
        }
    }
    /** The short link being opened, kept so turning the phone starts it again. */
    var opening by rememberSaveable { mutableStateOf<String?>(null) }
    fun take(card: TasteCard?) {
        when {
            card == null || card.artists.isEmpty() && card.songs.isEmpty() -> Pills.error(Tr.t("That isn't a Taste Match code, or part of it is missing"), context)
            TasteMatches.isMine(card) -> Pills.info(Tr.t("That's your own code. Send it to a friend to compare."), context)
            !TasteMatches.willTell(card) -> added(card, told = false)
            TasteMatches.nameAgreed -> added(card, told = true)
            // Nothing is kept or sent until they've seen what goes and said yes.
            else -> ask = Ask.Name(card.shownName(), asking = false) { added(card, told = true) }
        }
    }
    fun take(text: String) {
        val card = TasteCard.find(text)
        if (card == null && TasteLinks.isIn(text)) opening = text else take(card)
    }
    LaunchedEffect(opening) {
        val text = opening ?: return@LaunchedEffect
        Pills.info(Tr.t("Opening your friend's link…"), context)
        when (val o = TasteLinks.open(text)) {
            is TasteLinks.Opened.Card -> take(o.card)
            TasteLinks.Opened.Broken -> take(null)
            TasteLinks.Opened.Gone -> Pills.error(Tr.t("This link has run out. Ask your friend to send a new one."), context)
            TasteLinks.Opened.NoAnswer -> Pills.error(Tr.t("That link couldn't be opened. Check your connection and try again."), context)
        }
        opening = null
    }
    LaunchedEffect(incoming) { if (incoming != null && !taken) { taken = true; take(incoming) } }
    if (scanning) com.opentune.ui.account.CodesDialog({ scanning = false }, taste = ::take)
    if (showingCode) MyCodeSheet(mine) { showingCode = false }

    val notified by FriendPush.on.collectAsState()
    val offering by FriendPush.offer.collectAsState()
    val notify = rememberNotifySwitch()
    val agreed: (String, () -> Unit) -> Unit = { whose, go -> if (TasteMatches.nameAgreed) go() else ask = Ask.Name(whose, asking = true, go) }
    FriendsPage(
        circle, mine, contentPadding, onBack, channels,
        told = notified, offerTelling = offering && (circle.friends + circle.followers + circle.following).isNotEmpty(),
        actions = FriendActions(
            open = onOpen,
            scan = {
                if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) scanning = true
                else Pills.error(Tr.t("This device has no camera"), context)
            },
            showCode = { showingCode = true },
            sendLink = { if (mine?.enough == true) { TasteMatches.given(); sendCard(mine, sendLink) } else Pills.info(notReady(), context) },
            share = { p -> if (mine?.enough == true) ask = Ask.Share(p) else Pills.info(notReady(), context) },
            notNow = { TasteMatches.notNow(it.key) },
            followBack = { p -> agreed(named(p.name)) { TasteMatches.followBack(p.key) } },
            resend = { p -> TasteMatches.resend(p.key); Pills.info(Tr.t("It goes again as soon as there's a connection"), context) },
            unfollow = { ask = Ask.Unfollow(it) },
            removeFollower = { ask = Ask.Remove(it) },
            block = { ask = Ask.Block(it) },
            unblock = { key, name -> ask = Ask.Unblock(key, name) },
            looked = TasteMatches::looked,
            notify = notify,
            noNotify = FriendPush::notNow,
            channel = { c -> c.room?.let { com.opentune.ui.Links.open(Channels.link(it, c.name)) } },
        ),
    )
    FriendDialog(ask, onClose = { ask = null }, onShowCode = { ask = null; showingCode = true }, onOpen = { ask = null; onOpen(it) })
}

/** The note after someone is added, so it's never a surprise that they're told. */
private fun toldNote(whose: String, mine: String) =
    if (mine.isBlank()) Tr.f("{0} will see that someone added them", whose) else Tr.f("{0} will see that you added them, as “{1}”", whose, mine)

@Composable
private fun FriendDialog(ask: Ask?, onClose: () -> Unit, onShowCode: () -> Unit, onOpen: (String) -> Unit) {
    when (ask) {
        null -> Unit
        is Ask.Name -> NameConsent(ask.whose, ask.asking, onCancel = onClose, onGo = { shown -> TasteMatches.agreeToName(shown); onClose(); ask.go() })
        is Ask.Share -> ShareDialog(named(ask.person.name), onClose) { TasteMatches.shareBack(ask.person.key) }
        is Ask.Unfollow -> ConfirmDialog(
            Tr.f("Unfollow {0}?", named(ask.person.name)),
            Tr.t("Their card and your match with them go from this phone, and they're told you unfollowed them. If they have your card, they may keep it. Playlists you saved stay."),
            "Unfollow", onClose,
        ) { TasteMatches.unfollow(ask.person.key) }
        is Ask.Remove -> ConfirmDialog(
            Tr.f("Remove {0} from your followers?", named(ask.person.name)),
            Tr.t("They aren't told. They already have your card and may keep it: NepTune can't take it back from their phone."),
            "Remove", onClose,
        ) { TasteMatches.removeFollower(ask.person.key) }
        is Ask.Block -> ConfirmDialog(
            Tr.f("Block {0}?", named(ask.person.name)),
            Tr.t("They leave your lists and nothing more comes from them. They aren't told, and may keep your card if they have it. Scanning their code again unblocks them."),
            "Block", onClose,
        ) { TasteMatches.block(ask.person.key) }
        is Ask.Unblock -> ConfirmDialog(
            Tr.f("Unblock {0}?", named(ask.name)),
            Tr.t("They can add you and write to you again. They aren't put back on your lists."),
            "Unblock", onClose, danger = false,
        ) { TasteMatches.unblock(ask.key) }
        is Ask.CantTell -> FloatingDialog(
            onDismissRequest = { onOpen(ask.key) },
            title = { Text(Tr.f("{0} won't know you added them", ask.name)) },
            text = { Text("Their code is from an older version of NepTune, so there's no way to tell them. Show them your code instead, and they can add you.") },
            confirmButton = { SheetButton("Show my code", tone = SheetTone.Primary, onClick = onShowCode) },
            dismissButton = { SheetButton("See your match", onClick = { onOpen(ask.key) }) },
        )
    }
}

@Composable
private fun ConfirmDialog(title: String, text: String, action: String, onClose: () -> Unit, danger: Boolean = true, onYes: () -> Unit) = FloatingDialog(
    onDismissRequest = onClose,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = { SheetButton(action, tone = if (danger) SheetTone.Danger else SheetTone.Primary, onClick = { onClose(); onYes() }) },
    dismissButton = { SheetButton("Cancel", onClick = onClose, closes = true) },
)

/** Before the first person is ever told: exactly what they'll see, with a way to change it, and a no that means nothing happened. */
@Composable
internal fun NameConsent(whose: String, asking: Boolean, onCancel: () -> Unit, onGo: (String) -> Unit) {
    // Read again after a change, so what's agreed to is what's sent.
    TasteMatches.name.collectAsState().value
    val mine = TasteMatches.myName()
    var naming by remember { mutableStateOf(false) }
    if (naming) { NameDialog(mine) { naming = false }; return }
    FloatingDialog(
        onDismissRequest = onCancel,
        title = { Text(if (asking) Tr.f("Follow {0} back?", whose) else Tr.f("Add {0}?", whose)) },
        text = {
            Column {
                Text(
                    when {
                        mine.isBlank() -> Tr.f("{0} will see that someone added them. Add your name so they know it's you.", whose)
                        asking -> Tr.f("{0} will see that you'd like their card, as “{1}”.", whose, mine)
                        else -> Tr.f("{0} will see that you added them, as “{1}”.", whose, mine)
                    },
                )
                Text("Only your name goes to them. Your music taste is sent only if you choose to share it.", Modifier.padding(top = 8.dp))
                Spacer(Modifier.height(12.dp))
                SheetButton(if (mine.isBlank()) "Add your name" else "Change name", onClick = { naming = true }, icon = ImageVector.vectorResource(AppIcons.Edit), tone = SheetTone.Neutral, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { SheetButton("Continue", tone = SheetTone.Primary, onClick = { onGo(mine) }) },
        dismissButton = { SheetButton("Cancel", onClick = onCancel, closes = true) },
    )
}

/** The clear choice a card is never sent without. */
@Composable
private fun ShareDialog(whose: String, onClose: () -> Unit, onNotNow: () -> Unit = {}, onShare: () -> Unit) {
    val mine = TasteMatches.myName()
    FloatingDialog(
        onDismissRequest = { onClose(); onNotNow() },
        title = { Text(Tr.f("Share yours with {0}?", whose)) },
        text = {
            Text(
                if (mine.isBlank()) Tr.f("{0} sees this match too. They get your top artists, genres and songs.", whose)
                else Tr.f("{0} sees this match too. They get your name, “{1}”, and your top artists, genres and songs.", whose, mine),
            )
        },
        confirmButton = { SheetButton("Share", tone = SheetTone.Primary, onClick = { TasteMatches.agreeToName(mine); onClose(); onShare() }) },
        dismissButton = { SheetButton("Not now", onClick = { onClose(); onNotNow() }, closes = true) },
    )
}

/** This phone's code, its name and what's in it. */
@Composable
private fun MyCodeSheet(mine: TasteCard?, onClose: () -> Unit) {
    val sendLink = rememberSendLink()
    var naming by remember { mutableStateOf(false) }
    AwaitAnswers(mine)
    if (naming) NameDialog(mine?.name.orEmpty()) { naming = false }
    FloatingCard(onDismiss = onClose, title = "My code") { MyCode(mine, onRename = { naming = true }, onSend = { mine?.let { sendCard(it, sendLink) } }) }
}

@Composable
internal fun MyCode(mine: TasteCard?, onRename: () -> Unit, onSend: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            mine == null -> Box(Modifier.widthIn(max = CODE_SIZE).fillMaxWidth().aspectRatio(1f))
            !mine.enough -> Text(
                "Your code is ready once you've played a few songs from a few artists. You can still scan a friend's.",
                Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
            )
            else -> {
                CodeCard(mine)
                Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        mine.name.ifBlank { Tr.t("Add your name") },
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    IconButton(onClick = onRename) { Icon(ImageVector.vectorResource(AppIcons.Edit), "Change your name", Modifier.size(20.dp)) }
                }
                Spacer(Modifier.height(8.dp))
                SheetButton("Send link", onClick = onSend, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.fillMaxWidth())
            }
        }
        Text(
            "Your code holds your name and your top artists, genres and songs, and nothing else about your listening. It goes only to whoever you show or send it to, and a link you send works for about a month. When you add someone, they're sent your name so they can add you back, and nothing of your taste unless you share it.",
            Modifier.padding(horizontal = 8.dp, vertical = 14.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
    }
}

// ---- The page ----

/** What the Friends page's buttons do. */
internal class FriendActions(
    val open: (String) -> Unit = {},
    val scan: () -> Unit = {},
    val showCode: () -> Unit = {},
    val sendLink: () -> Unit = {},
    val share: (Person) -> Unit = {},
    val notNow: (Person) -> Unit = {},
    val followBack: (Person) -> Unit = {},
    val resend: (Person) -> Unit = {},
    val unfollow: (Person) -> Unit = {},
    val removeFollower: (Person) -> Unit = {},
    val block: (Person) -> Unit = {},
    val unblock: (String, String) -> Unit = { _, _ -> },
    /** Notifications when friends write, on or off. */
    val notify: (Boolean) -> Unit = {},
    val noNotify: () -> Unit = {},
    /** These new followers have been on screen. */
    val looked: (List<String>) -> Unit = {},
    val channel: (Channel) -> Unit = {},
)

/** How many people it takes before finding one by name is worth a field. */
private const val SEARCH_ABOVE = 10

/** The two lists: people who are friends, and people one step away from it, whichever of the two has to take it. */
internal enum class FriendsTab {
    FRIENDS, PENDING;

    /** Those who added this phone come first: they're waiting for an answer. */
    fun of(c: Circle): List<Person> = if (this == FRIENDS) c.friends else c.followers + c.following
}

@Composable
internal fun FriendsPage(
    circle: Circle,
    mine: TasteCard?,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    channels: List<Channel> = emptyList(),
    actions: FriendActions = FriendActions(),
    startOn: FriendsTab = FriendsTab.FRIENDS,
    told: Boolean = false,
    offerTelling: Boolean = false,
) {
    var tab by rememberSaveable { mutableStateOf(startOn) }
    var query by rememberSaveable { mutableStateOf("") }
    var more by remember { mutableStateOf<Person?>(null) }
    val all = remember(circle, tab) { tab.of(circle) }
    val people = remember(all, query) { if (all.size <= SEARCH_ABOVE || query.isBlank()) all else all.filter { it.name.contains(query.trim(), ignoreCase = true) } }
    // Marked until this list is left, so the mark can be read; not as soon as it's drawn.
    val shown = remember(tab) { mutableSetOf<String>() }
    SideEffect { all.forEach { if (it.fresh) shown += it.key } }
    val looked by rememberUpdatedState(actions.looked)
    DisposableEffect(tab) { onDispose { if (shown.isNotEmpty()) looked(shown.toList()) } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") { PageHeader("Friends", onBack = onBack) }
        item(key = "add") {
            Row(
                Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AddAction("Scan a friend's code", AppIcons.QrCodeScanner, actions.scan, primary = true)
                AddAction("Show my code", AppIcons.QrCode2, actions.showCode)
                AddAction("Send link", AppIcons.Share, actions.sendLink)
            }
        }
        items(circle.requests, key = { "wants-${it.key}" }) { p -> RequestCard(p, mine, actions) }
        if (offerTelling) item(key = "offer") { NotifyCard(actions) }
        item(key = "tabs") {
            PrimaryTabRow(tab.ordinal, containerColor = Color.Transparent) {
                for (t in FriendsTab.entries) {
                    val here = t.of(circle)
                    Tab(tab == t, onClick = { tab = t; query = "" }, modifier = Modifier.heightIn(min = 48.dp), text = {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${here.size}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                if (here.any { it.fresh }) UpdateDot(Modifier.padding(start = 6.dp).semantics { contentDescription = Tr.t("New") })
                            }
                            Text(if (t == FriendsTab.FRIENDS) "Friends" else "Pending", maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false)
                        }
                    })
                }
            }
        }
        if (all.size > SEARCH_ABOVE) item(key = "search") {
            OutlinedTextField(
                query, { query = it }, singleLine = true, placeholder = { Text("Find by name") },
                leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.Search), null) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        if (all.isEmpty()) item(key = "empty-$tab") { Empty(tab) }
        else if (people.isEmpty()) item(key = "none") { Hint(Tr.t("Nobody here by that name")) }
        items(people, key = { it.key }) { p -> PersonRow(p, mine, actions, onMore = { more = p }, Modifier.animateItem()) }
        if (channels.isNotEmpty()) {
            item(key = "channels-head") { SectionHeader("Your channels") }
            item(key = "channels") {
                GroupCard {
                    channels.sortedByDescending { it.pinned }.forEach { c ->
                        NavRow(c.title, onClick = { actions.channel(c) }, summary = "Listen together here", icon = ImageVector.vectorResource(AppIcons.Groups))
                    }
                }
            }
        }
        item(key = "telling") {
            Spacer(Modifier.height(16.dp))
            GroupCard {
                ToggleRow("Notify me about friends", told, actions.notify, summary = "When someone adds you, asks for your card or sends theirs", icon = ImageVector.vectorResource(AppIcons.Notifications))
            }
        }
        if (circle.blocked.isNotEmpty()) {
            item(key = "blocked-head") { SectionHeader("Blocked") }
            item(key = "blocked") {
                GroupCard { circle.blocked.forEach { b -> NavRow(named(b.name), onClick = { actions.unblock(b.key, b.name) }, summary = "Tap to unblock") } }
            }
        }
    }
    more?.let { p -> PersonSheet(p, actions) { more = null } }
}

/** Offered once, to someone who has anyone here: what it does, and what Google gets to know of it. */
@Composable
private fun NotifyCard(actions: FriendActions) {
    Column(
        Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 8.dp).fillMaxWidth().clip(AppShapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp),
    ) {
        Text("Know when a friend adds you?", style = MaterialTheme.typography.titleMedium)
        Text(
            "NepTune can notify you while it's closed. Google's push service carries only a signal that something came, never who or what.",
            Modifier.padding(top = 4.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SheetButton("Not now", onClick = actions.noNotify, modifier = Modifier.weight(1f))
            SheetButton("Turn on", onClick = { actions.notify(true) }, tone = SheetTone.Primary, modifier = Modifier.weight(1f))
        }
    }
}

/** Turns [FriendPush] on or off, asking Android's leave to notify first. */
@Composable
private fun rememberNotifySwitch(): (Boolean) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun turnOn() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                when (FriendPush.turnOn(context.applicationContext)) {
                    FriendPush.Result.ON -> { Pills.done(Tr.t("You'll be notified about friends"), context); com.opentune.push.UpdatePush.visit(context) }
                    FriendPush.Result.NO_GOOGLE -> Pills.error(Tr.t("Couldn't turn it on. It needs Google Play services and a connection."), context)
                    FriendPush.Result.NO_SERVER -> Pills.error(Tr.t("Couldn't reach NepTune's server. Check your connection and try again."), context)
                }
            } finally {
                busy = false
            }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        if (yes) turnOn() else Pills.info(Tr.t("Allow notifications for NepTune in your phone's settings first"), context)
    }
    return { on ->
        when {
            !on -> scope.launch { FriendPush.turnOff(); com.opentune.push.UpdatePush.visit(context) }
            NewReleases.canNotify(context) -> turnOn()
            else -> ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

/** One of the three ways to add someone, side by side so the lists keep the page. */
@Composable
private fun RowScope.AddAction(label: String, icon: Int, onClick: () -> Unit, primary: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val ink = if (primary) scheme.onPrimaryContainer else scheme.onSurface
    Column(
        Modifier.weight(1f).fillMaxHeight().clip(AppShapes.large).background(if (primary) scheme.primaryContainer else scheme.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 6.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(ImageVector.vectorResource(icon), null, Modifier.size(22.dp), tint = ink)
        Text(label, Modifier.padding(top = 6.dp), color = ink, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Hint(text: String) = Text(
    text, Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 28.dp), textAlign = TextAlign.Center,
    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun Empty(tab: FriendsTab) = Hint(
    Tr.t(
        when (tab) {
            FriendsTab.FRIENDS -> "When you and someone have each other's card, they're here, with how close your tastes are and a blend of both to play. Scan a friend's code to start."
            FriendsTab.PENDING -> "People who add you, and people you've added who don't have your card yet, wait here until you're friends."
        },
    ),
)

/** Which of the two did the adding, for someone who isn't a friend yet. */
internal fun whoAdded(p: Person): String? = when (p.side) {
    Side.FRIENDS -> null
    Side.FOLLOWERS -> Tr.t(if (p.fresh) "Just added you" else "Added you")
    Side.FOLLOWING -> Tr.t("You added them")
}

/** What's known of what was sent, in a word: never that it came unless their phone said so. */
internal fun statusOf(p: Person): String? = when {
    p.side == Side.FOLLOWERS && p.requested -> when (p.status) {
        Status.WAITING -> Tr.t("Requested · waiting to send")
        Status.UNANSWERED -> Tr.t("Requested · no answer yet")
        else -> Tr.t("Requested")
    }
    p.side == Side.FOLLOWERS -> null
    p.status == Status.WAITING -> Tr.t("Waiting to send")
    p.status == Status.SENT -> Tr.t("Sent")
    p.status == Status.DELIVERED -> Tr.t("Delivered")
    p.status == Status.UNANSWERED -> Tr.t("Sent, no answer yet")
    p.status == Status.UNREACHABLE -> Tr.t("Can't be told: older code")
    else -> null
}

@Composable
private fun PersonRow(p: Person, mine: TasteCard?, actions: FriendActions, onMore: () -> Unit, modifier: Modifier = Modifier) {
    val card = p.card
    val percent = remember(mine, card) { if (mine != null && card != null) TasteMatch(mine, card).percent else null }
    val tastes = card?.artists.orEmpty().take(3).joinToString(", ") { it.name }
    val name = named(p.name)
    // With large text the button goes under the name, which it would otherwise leave no room.
    val stacked = LocalDensity.current.fontScale > 1.3f
    Row(
        modifier.fillMaxWidth().clickable(onClickLabel = Tr.t(if (card != null) "See your match" else "More")) { if (card != null) actions.open(p.key) else onMore() }
            .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Initial(name, 44.dp, THEIRS)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (p.fresh) UpdateDot(Modifier.padding(start = 8.dp).semantics { contentDescription = Tr.t("New") })
            }
            Text(
                listOfNotNull(percent?.let { Tr.f("{0}% match", it) }, whoAdded(p), statusOf(p) ?: tastes.takeIf { p.side == Side.FRIENDS && it.isNotEmpty() }).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (stacked) 5 else 3, overflow = TextOverflow.Ellipsis,
            )
            if (stacked) RowAction(p, actions)
        }
        if (!stacked) RowAction(p, actions)
        IconButton(onClick = onMore) { Icon(ImageVector.vectorResource(AppIcons.MoreVert), Tr.f("More for {0}", name)) }
    }
}

/** The one thing most worth doing about someone. */
@Composable
private fun RowAction(p: Person, actions: FriendActions) {
    when {
        p.status == Status.UNANSWERED -> RowButton("Resend") { actions.resend(p) }
        p.side == Side.FOLLOWERS -> if (!p.requested) RowButton("Follow back") { actions.followBack(p) }
        p.side == Side.FOLLOWING -> when {
            p.status == Status.UNREACHABLE -> RowButton("Show my code", actions.showCode)
            !p.shared && !p.wants -> RowButton("Share yours") { actions.share(p) }
        }
    }
}

@Composable
private fun RowButton(text: String, onClick: () -> Unit) =
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 14.dp), modifier = Modifier.heightIn(min = 48.dp).widthIn(max = if (LocalDensity.current.fontScale > 1.3f) 260.dp else 150.dp)) {
        Text(text, maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
    }

/** Someone waiting for this phone's card, above everything else. */
@Composable
private fun RequestCard(p: Person, mine: TasteCard?, actions: FriendActions) {
    Column(
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(AppShapes.large)
            .background(MaterialTheme.colorScheme.secondaryContainer).padding(16.dp),
    ) {
        Text(
            Tr.f("{0} wants to follow you back", named(p.name)), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Text(
            if (mine?.enough == false) notReady() else Tr.t("Share your card, and you're friends: you both see the match."),
            Modifier.padding(top = 2.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SheetButton("Not now", onClick = { actions.notNow(p) }, modifier = Modifier.weight(1f))
            SheetButton("Share", onClick = { actions.share(p) }, tone = SheetTone.Primary, enabled = mine?.enough == true, modifier = Modifier.weight(1f))
        }
    }
}

/** Everything else that can be done about someone. */
@Composable
private fun PersonSheet(p: Person, actions: FriendActions, onClose: () -> Unit) {
    val follows = p.side != Side.FOLLOWERS
    fun then(what: (Person) -> Unit) = { onClose(); what(p) }
    FloatingCard(onDismiss = onClose, title = named(p.name), subtitle = listOfNotNull(whoAdded(p), statusOf(p)).joinToString(" · ").ifEmpty { null }) {
        Column(Modifier.fillMaxWidth()) {
            if (p.card != null) MenuRow(ImageVector.vectorResource(AppIcons.Favorite), "See your match", onClick = { onClose(); actions.open(p.key) })
            if (follows && p.reachable && !p.shared) MenuRow(ImageVector.vectorResource(AppIcons.Share), "Share yours", onClick = then(actions.share))
            if (p.side == Side.FOLLOWERS && !p.requested) MenuRow(ImageVector.vectorResource(AppIcons.PersonAdd), "Follow back", onClick = then(actions.followBack))
            if (p.status in setOf(Status.SENT, Status.UNANSWERED, Status.DELIVERED)) MenuRow(ImageVector.vectorResource(AppIcons.Refresh), "Resend", onClick = then(actions.resend))
            if (follows) MenuRow(ImageVector.vectorResource(AppIcons.Person), "Unfollow", onClick = then(actions.unfollow))
            if (p.side != Side.FOLLOWING) MenuRow(ImageVector.vectorResource(AppIcons.DeleteOutline), "Remove follower", onClick = then(actions.removeFollower))
            if (p.reachable) MenuRow(ImageVector.vectorResource(AppIcons.Close), "Block", onClick = then(actions.block))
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

/** Opens the share sheet with a link in a message, under a title. */
internal typealias SendLink = (link: String, title: String, message: (String) -> String) -> Unit

/**
 * Sends a link as a message. A card's own is made short first, which takes a moment and the
 * server; without it the link goes as it is. A second tap meanwhile does nothing.
 */
@Composable
internal fun rememberSendLink(): SendLink {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    return { link, title, message ->
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    val slow = launch { delay(600); Pills.info(Tr.t("Making your link…"), context) }
                    val short = TasteLinks.toSend(link)
                    slow.cancel()
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message(short))
                    runCatching { context.startActivity(Intent.createChooser(send, title)) }
                } finally {
                    busy = false
                }
            }
        }
    }
}

private fun sendCard(card: TasteCard, send: SendLink) =
    send(card.link, Tr.t("Send your Taste Match")) { Tr.f("How close is our taste in music? Open this in NepTune to find out.\n{0}", it) }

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
fun TasteFriendScreen(key: String, contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit, onOpenPlaylist: (String) -> Unit, onTogether: () -> Unit = {}) {
    val context = LocalContext.current
    val friends by TasteMatches.friends.collectAsState()
    val friend = friends.firstOrNull { it.key == key }
    val theirs = friend?.card
    if (theirs == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val mine = rememberMyCard()
    val sendLink = rememberSendLink()
    val hidden by LibraryStore.hidden.collectAsState()
    val match = remember(mine, theirs) { mine?.let { TasteMatch(it, theirs) } }
    var attempt by remember { mutableIntStateOf(0) }
    // Null while asking; false when the names couldn't be had.
    val looked = produceState<Boolean?>(null, theirs, attempt) { value = null; value = TasteMatches.nameSongs(key) }.value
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
    if (confirming) ConfirmDialog(
        Tr.f("Unfollow {0}?", theirs.shownName()),
        Tr.t("Their card and your match with them go from this phone, and they're told you unfollowed them. If they have your card, they may keep it. Playlists you saved stay."),
        "Unfollow", { confirming = false },
    ) { TasteMatches.unfollow(key) }
    ListenForFriends()
    val person = TasteMatches.circle.collectAsState().value.let { c -> (c.friends + c.following).firstOrNull { it.key == key } }
    val room by Together.room.collectAsState()
    val inRoom = room?.takeIf { it.phase == Together.Phase.Live }
    val canShare = mine?.enough == true && theirs.mail != null && friend.sharedAt == null
    var sharing by remember { mutableStateOf(false) }
    // Asked once, as the match first opens; the button stays for later.
    if (canShare && !friend.asked || sharing) ShareDialog(theirs.shownName(), onClose = { sharing = false }, onNotNow = { TasteMatches.asked(key) }) {
        TasteMatches.shareBack(key)
    }
    if (showingCode && mine != null) AwaitAnswers(mine)
    if (showingCode && mine != null) FloatingCard(onDismiss = { showingCode = false }, title = Tr.f("For {0} to scan", theirs.shownName())) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            CodeCard(mine)
            Spacer(Modifier.height(16.dp))
            SheetButton("Send link instead", onClick = { sendCard(mine, sendLink) }, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.fillMaxWidth())
        }
    }
    TasteFriendPage(
        title, match, songs, looked, contentPadding, actions, onBack,
        onShowCode = when {
            mine?.enough != true || friend.sharedAt != null -> null
            // A code from before cards could be sent back: shown for them to scan, as then.
            else -> ({ if (canShare) sharing = true else showingCode = true })
        },
        shared = friend.sharedAt != null,
        sent = person?.takeIf { friend.sharedAt != null }?.let(::statusOf),
        onResend = if (friend.sharedAt != null && person?.status in setOf(Status.SENT, Status.UNANSWERED) && mine?.enough == true) ({ TasteMatches.resend(key); Pills.info(Tr.t("It goes again as soon as there's a connection"), context) }) else null,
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
    /** How far this phone's card got, when that's known. */
    sent: String? = null,
    onResend: (() -> Unit)? = null,
    inviteLabel: String = "Listen together",
    onInvite: () -> Unit = {},
) {
    val list = remember(songs) { songs.orEmpty().map { it.song } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") {
            PageHeader(title, onBack = onBack) {
                IconButton(onClick = onRemove) { Icon(ImageVector.vectorResource(AppIcons.DeleteOutline), "Unfollow") }
            }
        }
        if (match == null) return@LazyColumn
        val name = match.theirs.shownName()
        item(key = "score") { ScoreCard(match, onShowCode, shared, sent, onResend, inviteLabel, onInvite) }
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
private fun ScoreCard(match: TasteMatch, onShowCode: (() -> Unit)?, shared: Boolean, sent: String?, onResend: (() -> Unit)?, inviteLabel: String, onInvite: () -> Unit) {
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
            if (sent == null) Tr.f("Shared with {0}", match.theirs.shownName()) else Tr.f("Your card for {0}: {1}", match.theirs.shownName(), sent),
            Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        if (onShowCode != null) {
            SheetButton(Tr.f("Let {0} see it too", match.theirs.shownName()), onClick = onShowCode, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
        }
        if (onResend != null) {
            SheetButton("Resend", onClick = onResend, icon = ImageVector.vectorResource(AppIcons.Refresh), modifier = Modifier.fillMaxWidth())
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

/** The Library shortcut's line: what's new first, then how many friends, then what it's for. */
internal fun friendsLine(circle: Circle): String = when {
    circle.news == 1 -> Tr.t("1 new")
    circle.news > 1 -> Tr.f("{0} new", circle.news)
    circle.friends.size == 1 -> Tr.t("1 friend")
    circle.friends.isNotEmpty() -> Tr.f("{0} friends", circle.friends.size)
    else -> Tr.t("Taste Match")
}
