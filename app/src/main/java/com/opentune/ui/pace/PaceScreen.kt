package com.opentune.ui.pace

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.Pills
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.BitPerfectOutput
import com.opentune.i18n.Tr
import com.opentune.playback.pace.Pace
import com.opentune.playback.pace.PaceMode
import com.opentune.playback.pace.PaceMode.Fit
import com.opentune.playback.pace.PaceMode.Source
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.PillSegmented
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.wrapped.type
import kotlin.math.roundToInt

/** Pace mode: songs in step with a walk or a run, by the steps the phone counts or a pace set by hand. */
@Composable
fun PaceScreen(contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit) {
    val context = LocalContext.current
    val settings by PaceMode.settings.collectAsState()
    val on by PaceMode.on.collectAsState()
    val steps by PaceMode.steps.collectAsState()
    val target by PaceMode.target.collectAsState()
    val now by PaceMode.now.collectAsState()
    val playback by AppSettings.playback.collectAsState()
    val counts = remember { PaceMode.canCount(context) }
    var allowed by remember { mutableStateOf(PaceMode.mayCount(context)) }
    // What to do once the phone has been asked: turn it on, with songs of its own or with what's playing.
    var after by remember { mutableStateOf<(() -> Unit)?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = granted
        // Without the steps it still works, at the pace set by hand.
        if (!granted) {
            PaceMode.update { it.copy(source = Source.SET) }
            Pills.info(Tr.t("Without your steps, music keeps to the pace you set"), context)
        }
        after?.invoke()
        after = null
    }
    val source = if (counts) settings.source else Source.SET
    fun start(then: () -> Unit) {
        if (!counts) PaceMode.update { it.copy(source = Source.SET) }
        if (source == Source.STEPS && !allowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            after = then
            ask.launch(Manifest.permission.ACTIVITY_RECOGNITION)
        } else then()
    }
    PacePage(
        settings.copy(source = source), on, steps, target, now?.takeIf { on }, counts,
        untouched = playback.bitPerfectUsb || playback.bitPerfectOutput != BitPerfectOutput.OFF,
        playing = actions.currentVideoId != null,
        contentPadding = contentPadding, onBack = onBack,
        onChange = { change ->
            val before = settings.source
            PaceMode.update(change)
            if (on && before != Source.STEPS && PaceMode.settings.value.source == Source.STEPS) start {}
        },
        onOn = { want -> if (want) start { PaceMode.setOn(true) } else PaceMode.setOn(false) },
        onPlay = {
            start {
                val songs = PaceMode.songs()
                if (songs.isEmpty()) Pills.info(Tr.t("Play or like a few songs first, and they'll be here for your next run"), context)
                else {
                    PaceMode.setOn(true)
                    actions.playAll(songs, 0, false, "Pace mode")
                }
            }
        },
    )
}

/** What's happening with the song playing, in a line. */
internal fun fitLine(now: PaceMode.Now?): String? {
    val bpm = now?.bpm?.roundToInt()
    return when (now?.fit) {
        null -> null
        Fit.WAITING -> Tr.t("Start moving, and the music falls in with you")
        Fit.READING -> Tr.t("Finding this song's beat…")
        Fit.IN_STEP -> {
            val percent = ((now.speed - 1f) * 100).roundToInt()
            if (percent == 0) Tr.f("In step · {0} BPM", bpm ?: 0)
            else Tr.f("In step · {0} BPM, played {1}", bpm ?: 0, if (percent > 0) "+$percent%" else "−${-percent}%")
        }
        Fit.TOO_FAR -> Tr.f("This song's {0} BPM is too far from your pace, so it plays as it is", bpm ?: 0)
        Fit.NO_BEAT -> Tr.t("No clear beat in this song, so it plays as it is")
        Fit.NOT_A_SONG -> Tr.t("Songs only: this plays as it is")
        Fit.IN_ROOM -> Tr.t("Waiting while you're in a room, so everyone stays in sync")
        Fit.CASTING -> Tr.t("Waiting while you're casting")
    }
}

@Composable
internal fun PacePage(
    settings: PaceMode.Settings,
    on: Boolean,
    steps: Int?,
    target: Int?,
    now: PaceMode.Now?,
    /** Whether this phone counts steps at all. */
    counts: Boolean,
    /** Bit-perfect output is on, which takes no change of speed. */
    untouched: Boolean,
    playing: Boolean,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onChange: ((PaceMode.Settings) -> PaceMode.Settings) -> Unit,
    onOn: (Boolean) -> Unit,
    onPlay: () -> Unit,
) {
    val bySteps = settings.source == Source.STEPS
    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") {
            PageHeader("Pace mode", onBack = onBack)
            Text(
                "Songs in step with your walk or run. Each one is sped up or slowed down a little to meet your feet, without changing its pitch.",
                Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item(key = "pace") {
            Column(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(AppShapes.extraLarge)
                    .background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val ink = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                if (counts) PillSegmented(
                    listOf(Source.STEPS, Source.SET), settings.source, { Tr.t(if (it == Source.STEPS) "My steps" else "Set a pace") },
                    { picked -> onChange { it.copy(source = picked) } }, Modifier.fillMaxWidth(),
                )
                val shown = if (bySteps) (if (on) target else null) else settings.spm
                val said = shown?.let { Tr.f("{0} steps a minute", it) } ?: Tr.t("No steps yet")
                Column(Modifier.padding(vertical = 18.dp).clearAndSetSemantics { contentDescription = said }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(shown?.toString() ?: "–", style = type(84.sp, FontWeight.ExtraBold, ink))
                    Text("steps a minute", style = MaterialTheme.typography.titleMedium, color = ink.copy(alpha = 0.75f))
                }
                if (!bySteps) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onChange { it.copy(spm = it.spm - 1) } }) { Icon(ImageVector.vectorResource(AppIcons.Remove), "Slower", tint = ink) }
                        Slider(
                            settings.spm.toFloat(), { v -> onChange { it.copy(spm = v.roundToInt()) } }, Modifier.weight(1f),
                            valueRange = Pace.RANGE.first.toFloat()..Pace.RANGE.last.toFloat(),
                        )
                        IconButton(onClick = { onChange { it.copy(spm = it.spm + 1) } }) { Icon(ImageVector.vectorResource(AppIcons.Add), "Faster", tint = ink) }
                    }
                    Text(paceName(settings.spm), style = MaterialTheme.typography.bodyMedium, color = ink.copy(alpha = 0.75f))
                }
                val line = if (on) (if (playing) fitLine(now) else Tr.t("Ready. Play something to begin")) else null
                if (line != null) Text(line, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyLarge, color = ink, textAlign = TextAlign.Center)
                if (on && bySteps && steps != null && target != null && kotlin.math.abs(steps - target) > 3) Text(
                    Tr.f("Your feet: {0}", steps), Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodyMedium, color = ink.copy(alpha = 0.75f),
                )
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (on) {
                        SheetButton("Turn off", onClick = { onOn(false) }, modifier = Modifier.weight(1f))
                        SheetButton("New songs", onClick = onPlay, icon = ImageVector.vectorResource(AppIcons.PlayArrow), tone = SheetTone.Primary, modifier = Modifier.weight(1f))
                    } else {
                        if (playing) SheetButton("Use my queue", onClick = { onOn(true) }, modifier = Modifier.weight(1f))
                        SheetButton("Play songs", onClick = onPlay, icon = ImageVector.vectorResource(AppIcons.PlayArrow), tone = SheetTone.Primary, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        if (untouched) item(key = "bit-perfect") {
            Text(
                "Bit-perfect output is on, and it plays songs untouched. Turn it off in Settings › Audio for songs to change speed.",
                Modifier.padding(horizontal = 24.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
            )
        }
        item(key = "options") {
            Spacer(Modifier.height(16.dp))
            GroupCard {
                ToggleRow(
                    "Pick songs that fit", settings.pick, { v -> onChange { it.copy(pick = v) } },
                    summary = "Moves songs that suit your pace up the queue. Songs you queued yourself stay where they are.",
                )
            }
        }
        item(key = "about") {
            Text(
                if (counts) "Play songs starts with your own favourites. The app learns a song's beat as it comes near, so the first few may not all fit. Your steps are only used while music plays, and are never kept or sent."
                else "This phone doesn't count steps, so set the pace yourself. Play songs starts with your own favourites. The app learns a song's beat as it comes near, so the first few may not all fit.",
                Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What a pace usually is. */
internal fun paceName(spm: Int): String = when {
    spm < 115 -> "A stroll"
    spm < 135 -> "A brisk walk"
    spm < 155 -> "An easy jog"
    spm < 175 -> "A steady run"
    else -> "A fast run"
}

/** The player's pill while Pace mode is on: the pace, and the way to its page. */
@Composable
internal fun PacePill(onClick: () -> Unit) {
    val target by PaceMode.target.collectAsState()
    AssistChip(
        onClick = onClick,
        label = { Text(target?.let { Tr.f("Pace · {0} a minute", it) } ?: "Pace mode") },
        leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.Speed), null, Modifier.size(18.dp)) },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            labelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            leadingIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    )
}
