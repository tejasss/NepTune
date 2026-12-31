package com.opentune.ui.account

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.opentune.data.Pills
import com.opentune.data.match.TasteCard
import com.opentune.data.together.Channel
import com.opentune.data.together.Channels
import com.opentune.data.together.RoomCode
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import com.opentune.ui.Links
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Text
import com.opentune.ui.together.QrCode

/** Whether there's a camera to scan with. */
fun hasCamera(context: Context): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

/**
 * Takes a code scanned in the app to where it belongs, as the phone's own camera app would: a
 * TV's, watch's or web player's sign-in asks to approve; a friend's Taste Match, a room's or
 * channel's invite, a TV remote or a link to music opens. False when it's nothing the app
 * knows, and then nothing happens: a web address in some other code is never opened.
 */
fun openScanned(text: String): Boolean {
    val code = text.trim()
    return PairingLinks.receive(Intent(Intent.ACTION_VIEW, code.toUri())) || Links.open(code)
}

/**
 * One place for codes, whichever kind: the camera, which takes any of them, and this phone's
 * own to show, one flip apart. Every scan button opens it, so a friend's code, a room and a
 * channel are all scanned the same way. [taste] takes a Taste Match on its own page; elsewhere
 * it opens that page.
 */
@Composable
fun CodesDialog(onDismiss: () -> Unit, showMine: Boolean = false, taste: ((String) -> Unit)? = null) {
    val context = LocalContext.current
    val camera = remember { hasCamera(context) }
    var mine by rememberSaveable { mutableStateOf(showMine || !camera) }
    if (mine) MyCodesSheet(onDismiss, onScan = if (camera) ({ mine = false }) else null)
    else QrScannerDialog(
        onDismiss = onDismiss,
        hint = "Scan any NepTune code: a friend, a room, a channel, or a TV or computer.",
        onMine = { mine = true },
    ) { text ->
        onDismiss()
        if (taste != null && TasteCard.looksLike(text)) taste(text)
        else if (!openScanned(text)) Pills.error(Tr.t("That isn't a code NepTune knows"), context)
    }
}

/** One of this phone's codes: what it's of, its link, and what someone who scans it gets. */
internal data class ShownCode(val id: String, val title: String, val link: String, val about: String, val send: String)

/** The codes there are to show, the likeliest first: the room you're in, your Taste Match, then your channels. */
internal fun codesToShow(card: TasteCard?, room: Together.Room?, channels: List<Channel>): List<ShownCode> = buildList {
    fun channel(code: RoomCode, name: String) = ShownCode(
        code.raw, name.ifBlank { code.pretty }, Channels.link(code, name),
        Tr.t("Scan to open this channel. No passphrase is asked for, so show it only to people you'd let in."),
        Tr.f("Listen with me in {0} on NepTune.", name.ifBlank { Tr.t("our channel") }),
    )
    val here = room?.takeIf { it.phase != Together.Phase.Ended }
    if (here != null) {
        val name = here.channel
        add(
            if (name != null) channel(here.code, name)
            else ShownCode(here.code.raw, Tr.t(if (here.hosting) "Your room" else "This room"), here.code.link, Tr.t("Scan to listen together in this room."), Tr.t("Listen with me on NepTune.")),
        )
    }
    if (card?.enough == true) add(ShownCode("taste", Tr.t("Taste Match"), card.link, Tr.t("Scan to see how close your tastes are and get a blend of both."), Tr.t("How close is our taste in music?")))
    channels.sortedByDescending { it.pinned }.forEach { c ->
        val code = RoomCode.parse(c.code)
        if (code != null && code.raw != here?.code?.raw && size < MOST) add(channel(code, c.name))
    }
}

/** As many as fit without turning the sheet into a list. */
private const val MOST = 6

@Composable
private fun MyCodesSheet(onDismiss: () -> Unit, onScan: (() -> Unit)?) {
    val room by Together.room.collectAsState()
    val channels by Channels.saved.collectAsState()
    val card = com.opentune.ui.match.rememberMyCard()
    com.opentune.ui.match.AwaitAnswers(card)
    MyCodes(remember(card, room?.code, room?.channel, room?.phase, room?.hosting, channels) { codesToShow(card, room, channels) }, onDismiss, onScan)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MyCodes(codes: List<ShownCode>, onDismiss: () -> Unit, onScan: (() -> Unit)?) {
    val context = LocalContext.current
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = codes.firstOrNull { it.id == picked } ?: codes.firstOrNull()
    FloatingCard(onDismiss = onDismiss, title = "My codes") {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (shown == null) Text(
                "Play a few songs and your Taste Match code shows here. Rooms and channels you're in show here too.",
                Modifier.padding(horizontal = 8.dp, vertical = 24.dp), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
            ) else {
                if (codes.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), modifier = Modifier.fillMaxWidth()) {
                    codes.forEach { c ->
                        FilterChip(selected = c.id == shown.id, onClick = { picked = c.id }, label = { Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp)) })
                    }
                }
                Spacer(Modifier.height(12.dp))
                // White under the code whatever the theme: scanners want dark on light.
                Box(Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f).clip(AppShapes.large).background(Color.White).padding(16.dp)) {
                    QrCode(shown.link, Modifier.fillMaxSize(), description = "The code to scan", light = true)
                }
                Text(
                    shown.about, Modifier.padding(horizontal = 8.dp, vertical = 14.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }
            Row(Modifier.padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (shown != null) SheetButton("Send link", onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "${shown.send}\n${shown.link}")
                    runCatching { context.startActivity(Intent.createChooser(send, Tr.t("Send link"))) }
                }, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.weight(1f))
                if (onScan != null) SheetButton("Scan", onClick = onScan, tone = SheetTone.Primary, icon = ImageVector.vectorResource(AppIcons.QrCodeScanner), modifier = Modifier.weight(1f))
            }
        }
    }
}
