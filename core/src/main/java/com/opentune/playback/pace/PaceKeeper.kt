package com.opentune.playback.pace

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.opentune.data.DebugLog as Log
import com.opentune.data.model.QueueTier
import com.opentune.data.reco.SongTraitStore
import com.opentune.data.reco.SongTraits
import com.opentune.data.settings.AppSettings
import com.opentune.data.together.Together
import com.opentune.playback.queueTier
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Carries out [PaceMode] on the player: counts steps while music plays, reads the tempo of this
 * song and the next few, bends the speed to the pace, and moves songs that fit up the queue.
 * Everything here runs on the main thread, a few times a second, and only while the mode is on.
 */
internal class PaceKeeper(
    private val context: Context,
    private val player: Player,
    private val scope: CoroutineScope,
    /** Sets how much faster than usual songs play, over any speed picked in Remix. */
    private val setSpeed: (Float) -> Unit,
    /** Two songs are blending, or something else moves the player: a change of speed now would cut it short. */
    private val busy: () -> Boolean,
    private val casting: () -> Boolean,
    /** Reads how a song opens, into [SongTraitStore]; false when it couldn't be read (offline, say). */
    private val readOpening: suspend (Uri) -> Boolean,
    /** From the middle of a song already loaded, for one whose opening has no clear beat. */
    private val readMiddle: suspend (Uri, Long) -> SongTraits?,
    private val uriOf: (MediaItem) -> Uri?,
) {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val cadence = Cadence()
    private val follower = PaceFollower()
    private var counting = false
    private var speed = 1f
    private var reading: Job? = null
    /** Songs whose opening, and whose middle, has been read this time round, whatever came of it. */
    private val opened = HashSet<String>()
    private val middled = HashSet<String>()
    private val failed = HashMap<String, Int>()

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val now = SystemClock.elapsedRealtime()
            // When the step was taken, which is a little before it's told; some phones keep another clock.
            val at = event.timestamp / 1_000_000
            cadence.step(if (abs(now - at) < 10_000) at else now)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun start() {
        scope.launch { PaceMode.on.collectLatest { on -> if (on) keep() } }
    }

    private suspend fun keep() {
        var lastId: String? = null
        var ticks = 0
        try {
            while (true) {
                val s = PaceMode.settings.value
                val now = SystemClock.elapsedRealtime()
                count(s.source == PaceMode.Source.STEPS && player.isPlaying)
                val steps = if (counting) cadence.spm(now) else null
                val target = if (s.source == PaceMode.Source.SET) { follower.clear(); s.spm.toFloat() } else follower.offer(steps, now)
                PaceMode.show(PaceMode.rounded(steps), PaceMode.rounded(target))

                val item = player.currentMediaItem
                val state = item?.let { stateOf(it, target) }
                PaceMode.show(state)
                if (!busy()) {
                    val wanted = state?.speed ?: 1f
                    // A song that starts on its own starts at its speed; one already playing drifts to it.
                    val fresh = item?.mediaId != lastId && player.currentPosition < FRESH_MS
                    move(if (fresh) wanted else Pace.ease(speed, wanted, EASE))
                    lastId = item?.mediaId
                    if (ticks++ % LOOK_EVERY == 0 && player.isPlaying && target != null && !away()) {
                        read()
                        if (s.pick) lineUp(target)
                    }
                }
                delay(TICK_MS)
            }
        } finally {
            count(false)
            cadence.clear()
            follower.clear()
            reading?.cancel()
            opened.clear()
            middled.clear()
            failed.clear()
            move(1f)
            PaceMode.show(null, null)
            PaceMode.show(null)
        }
    }

    private fun inRoom() = Together.room.value.let { it != null && it.phase != Together.Phase.Ended }
    /** The song has to run at its own speed: others hear it in step, or another device plays it. */
    private fun away() = inRoom() || casting()

    private fun move(to: Float) {
        if (to == speed) return
        speed = to
        setSpeed(to)
    }

    private fun stateOf(item: MediaItem, target: Float?): PaceMode.Now {
        val id = item.mediaId
        val traits = SongTraitStore.get(id)
        // A speed picked in Remix has moved the beat already.
        val bpm = traits?.bpm?.times(AppSettings.sound.value.speed)
        val fits = target?.let { Pace.speedFor(bpm, it) }
        val fit = when {
            inRoom() -> PaceMode.Fit.IN_ROOM
            casting() -> PaceMode.Fit.CASTING
            !PaceMode.isSong(id) -> PaceMode.Fit.NOT_A_SONG
            target == null -> PaceMode.Fit.WAITING
            fits != null -> PaceMode.Fit.IN_STEP
            bpm != null -> PaceMode.Fit.TOO_FAR
            id in opened && reading?.isActive != true -> PaceMode.Fit.NO_BEAT
            else -> PaceMode.Fit.READING
        }
        return PaceMode.Now(id, fit, bpm, if (fit == PaceMode.Fit.IN_STEP) fits!! else 1f)
    }

    private fun count(wanted: Boolean) {
        if (wanted == counting) return
        if (!wanted) {
            sensors?.unregisterListener(listener)
            counting = false
            cadence.clear()
            return
        }
        if (!PaceMode.mayCount(context)) return
        val sensor = sensors?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) ?: return
        counting = runCatching { sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST) }.getOrDefault(false)
    }

    /** The places of the songs to come, in the order they'll play. */
    private fun upcoming(max: Int): List<Int> {
        val out = ArrayList<Int>()
        val timeline = player.currentTimeline
        var i = player.currentMediaItemIndex
        while (out.size < max && !timeline.isEmpty) {
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (i == C.INDEX_UNSET) break
            out += i
        }
        return out
    }

    /** Reads the tempo of the song playing, then of the next few, one at a time. */
    private fun read() {
        if (reading?.isActive == true) return
        val current = player.currentMediaItem ?: return
        val metered = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false
        val items = listOf(current) + upcoming(if (metered) 1 else AHEAD).map(player::getMediaItemAt)
        val next = items.firstOrNull { PaceMode.isSong(it.mediaId) && it.mediaId !in opened && SongTraitStore.get(it.mediaId)?.bpm == null }
        val duration = player.duration
        if (next != null) {
            val uri = uriOf(next) ?: return
            launchRead {
                // One that can't be read is tried again a little later, a few times.
                if (readOpening(uri) || failed.merge(next.mediaId, 1, Int::plus)!! >= MAX_TRIES) opened += next.mediaId else delay(RETRY_MS)
            }
        } else if (current.mediaId in opened && current.mediaId !in middled && SongTraitStore.get(current.mediaId)?.bpm == null &&
            PaceMode.isSong(current.mediaId) && duration > 0 && player.bufferedPosition > duration * 7 / 10
        ) {
            val uri = uriOf(current) ?: return
            launchRead { readMiddle(uri, duration)?.let { SongTraitStore.add(current.mediaId, it) }; middled += current.mediaId }
        }
    }

    private fun launchRead(block: suspend () -> Unit) {
        reading = scope.launch {
            try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w("Pace", "Couldn't read a song's tempo", e)
                delay(RETRY_MS)
            }
        }
    }

    /**
     * Moves the first song that fits to be next, when the one there doesn't. A song queued by hand
     * keeps its place, and near the end of a song the next one may be loading or mixing in already.
     */
    private fun lineUp(target: Float) {
        if (player.shuffleModeEnabled || player.repeatMode == Player.REPEAT_MODE_ONE) return
        val left = player.duration - player.currentPosition
        if (player.duration <= 0 || left < SETTLED_MS) return
        val from = player.currentMediaItemIndex + 1
        if (from >= player.mediaItemCount || player.getMediaItemAt(from).queueTier == QueueTier.USER) return
        val tempos = (from until player.mediaItemCount).map { i ->
            SongTraitStore.get(player.getMediaItemAt(i).mediaId)?.bpm?.times(AppSettings.sound.value.speed)
        }
        val at = Pace.nextFit(tempos, target) ?: return
        Log.d("Pace", "Next in step at ${target.toInt()}: moved up ${at} (${tempos[at]} BPM)")
        player.moveMediaItem(from + at, from)
    }

    private companion object {
        const val TICK_MS = 250L
        /** How much the speed drifts each tick: 1.6 % a second, too slow to hear as a lurch. */
        const val EASE = 0.004f
        const val FRESH_MS = 1_500L
        const val LOOK_EVERY = 8
        const val AHEAD = 4
        const val SETTLED_MS = 40_000L
        const val RETRY_MS = 15_000L
        const val MAX_TRIES = 3
    }
}
