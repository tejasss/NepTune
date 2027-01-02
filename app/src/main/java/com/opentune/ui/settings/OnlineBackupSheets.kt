package com.opentune.ui.settings

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.opentune.data.Backup
import com.opentune.data.OnlineBackup
import com.opentune.data.OnlineBackup.Found
import com.opentune.data.OnlineBackup.Saved
import com.opentune.data.Pills
import com.opentune.i18n.Tr
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "5 minutes ago", in the phone's language. */
internal fun ago(at: Long): String = DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

/** What the settings row says of it. */
internal fun onlineBackupLine(s: OnlineBackup.State): String = when {
    s.code == null -> Tr.t("Off. Keeps an encrypted copy on NepTune's server, for moving to a new phone")
    s.elsewhere -> Tr.t("Paused: another phone saved with your code")
    else -> Tr.f("On · last saved {0}", ago(s.savedAt))
}

private fun failure(s: Saved): String = Tr.t(
    when (s) {
        Saved.TOO_LARGE -> "Your data is too large for an online backup. Use Export backup instead."
        Saved.SERVER_FULL -> "NepTune's server has no room for new backups right now. Use Export backup instead."
        Saved.ELSEWHERE -> "Another phone saved with your code"
        else -> "Couldn't reach NepTune's server. Check your connection and try again."
    },
)

/** Turning the online backup on, its code, and what can be done with it. */
@Composable
fun OnlineBackupSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by OnlineBackup.state.collectAsState()
    val busy by OnlineBackup.busy.collectAsState()
    var turningOff by remember { mutableStateOf(false) }
    fun save(what: suspend () -> Saved) {
        scope.launch { val s = what(); if (s == Saved.YES) Pills.done(Tr.t("Backed up"), context) else Pills.error(failure(s), context) }
    }
    if (turningOff) FloatingDialog(
        onDismissRequest = { turningOff = false },
        title = { Text("Turn off online backup?") },
        text = { Text("The copy on NepTune's server is deleted, and its recovery code stops working. What's on this phone stays.") },
        confirmButton = {
            SheetButton("Turn off", tone = SheetTone.Danger, onClick = {
                turningOff = false
                scope.launch { if (OnlineBackup.turnOff()) onDismiss() else Pills.error(failure(Saved.NO_ANSWER), context) }
            })
        },
        dismissButton = { SheetButton("Cancel", onClick = { turningOff = false }, closes = true) },
    )
    FloatingCard(onDismiss = onDismiss, title = "Online backup") {
        OnlineBackupContent(
            state, busy,
            onTurnOn = { save { OnlineBackup.turnOn() } },
            onSave = { save { OnlineBackup.saveNow() } },
            onSaveOver = { save { OnlineBackup.saveNow(over = true) } },
            onLeave = { OnlineBackup.leaveIt() },
            onCopy = { state.code?.let { copyCode(context, OnlineBackup.pretty(it)) } },
            onTurnOff = { turningOff = true },
        )
    }
}

@Composable
internal fun OnlineBackupContent(
    state: OnlineBackup.State,
    busy: Boolean,
    onTurnOn: () -> Unit = {},
    onSave: () -> Unit = {},
    onSaveOver: () -> Unit = {},
    onLeave: () -> Unit = {},
    onCopy: () -> Unit = {},
    onTurnOff: () -> Unit = {},
) {
    val code = state.code
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when {
            code == null -> {
                Words("Keeps a copy of your settings, history, likes, playlists, podcasts, followed artists, radio and friends on NepTune's server, so you can bring them to a new phone. Not downloads or sign-ins.")
                Words("It's encrypted on this phone first. You get a recovery code, and only that code opens the copy: we can't read it, and nobody can get it back if you lose the code.")
                SheetButton(if (busy) "Saving…" else "Turn on", onClick = onTurnOn, enabled = !busy, tone = SheetTone.Primary, modifier = Modifier.fillMaxWidth())
            }
            state.elsewhere -> {
                Words("Another phone has saved a backup with your code since this one did, so this phone has stopped saving.")
                SheetButton("Use this phone's data", onClick = onSaveOver, enabled = !busy, tone = SheetTone.Primary, modifier = Modifier.fillMaxWidth())
                SheetButton("Turn off on this phone", onClick = onLeave, enabled = !busy, modifier = Modifier.fillMaxWidth())
                Words("To bring the other phone's data here instead, use Restore from a code.")
            }
            else -> {
                Words("Your recovery code. Write it down or keep it in a password manager: on a new phone it's the only way to get your data back.")
                SelectionContainer {
                    Text(
                        OnlineBackup.pretty(code),
                        Modifier.fillMaxWidth().clip(AppShapes.large).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(horizontal = 12.dp, vertical = 18.dp),
                        style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                    )
                }
                val copy: @Composable (Modifier) -> Unit = { SheetButton("Copy code", onClick = onCopy, icon = ImageVector.vectorResource(AppIcons.ContentCopy), modifier = it) }
                val now: @Composable (Modifier) -> Unit = { SheetButton(if (busy) "Saving…" else "Back up now", onClick = onSave, enabled = !busy, tone = SheetTone.Primary, modifier = it) }
                // Side by side they'd be cut short with large text.
                if (LocalDensity.current.fontScale > 1.3f) { copy(Modifier.fillMaxWidth()); now(Modifier.fillMaxWidth()) }
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { copy(Modifier.weight(1f)); now(Modifier.weight(1f)) }
                Words(Tr.f("Last saved {0}. It saves about once a day, when you open NepTune, and is kept for a year after the last time.", ago(state.savedAt)))
                SheetButton("Turn off and delete", onClick = onTurnOff, enabled = !busy, tone = SheetTone.Danger, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun Words(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Asks for a code, says what's under it, and puts it in place only after a yes. */
@Composable
fun RestoreCodeDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var typed by rememberSaveable { mutableStateOf("") }
    var copy by remember { mutableStateOf<Found.Copy?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val busy by OnlineBackup.busy.collectAsState()
    val found = copy
    if (found != null) FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restore this backup?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(Tr.f("Saved {0}.", ago(found.savedAt)))
                Text("It replaces the settings, history, likes, playlists, podcasts, followed artists and radio stations on this device.")
                Text("This phone then keeps saving under the same code.")
            }
        },
        confirmButton = {
            SheetButton("Restore", tone = SheetTone.Danger, onClick = {
                runCatching { Backup.restore(found.doc) }
                    .onSuccess { OnlineBackup.adopt(found); Pills.done(Tr.t("Backup restored."), context) }
                    .onFailure { Pills.error(Tr.f("Import failed: {0}", it.message), context) }
                onDismiss()
            })
        },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    ) else FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restore from a code") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Type or paste the recovery code from your other phone. Nothing changes until you've seen what it finds.")
                OutlinedTextField(
                    typed, { typed = it.take(60); problem = null }, singleLine = true, isError = problem != null, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("XXXX-XXXX-XXXX-XXXX-XXXX") }, supportingText = problem?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = {
            SheetButton(if (busy) "Looking…" else "Find backup", tone = SheetTone.Primary, enabled = !busy && typed.isNotBlank(), onClick = {
                val code = OnlineBackup.tidy(typed)
                if (code == null) problem = Tr.t("That isn't a whole code. It's 20 letters and digits, with no I, O, 0 or 1.")
                else scope.launch {
                    when (val f = OnlineBackup.find(code)) {
                        is Found.Copy -> {
                            // Restoring keeps what's here until it has worked: the older plays are read now, not on the main thread then.
                            withContext(Dispatchers.IO) { com.opentune.data.history.History.all() }
                            copy = f
                        }
                        Found.Nothing -> problem = Tr.t("There's no backup under that code. Check it, letter by letter.")
                        Found.NoAnswer -> problem = failure(Saved.NO_ANSWER)
                        Found.Broken -> problem = Tr.t("That backup can't be opened. A newer version of NepTune may have made it.")
                    }
                }
            })
        },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    )
}

/** To the clipboard, marked so the phone doesn't show it on screen. */
private fun copyCode(context: Context, code: String) {
    val clip = ClipData.newPlainText("NepTune recovery code", code)
    if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    Pills.done(Tr.t("Copied"), context)
}
