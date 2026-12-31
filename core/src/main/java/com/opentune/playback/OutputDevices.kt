package com.opentune.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.DebugLog as Log
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.bitPerfectMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Where the music comes out, and what follows from it: headphones and DACs coming and going,
 * exclusive USB output, the phone's volume at zero, and playing again once another app is
 * done. On the main thread, like the player.
 */
@OptIn(UnstableApi::class)
internal class OutputDevices(
    private val context: Context,
    private val scope: CoroutineScope,
    /** The session's player, so what's started here fades in as a tap on Play does. */
    private val player: () -> Player?,
    private val loudness: Loudness,
    /** Checks the stream playing against the output again (lossless not on the phone's speaker). */
    private val recheck: suspend (ExoPlayer) -> Unit,
) {
    var audioManager: AudioManager? = null
        private set

    /** Starts listening to the outputs and the settings about them. */
    fun start() {
        audioManager = context.getSystemService(AudioManager::class.java)?.also { am ->
            BitPerfectUsb.init(am)
            com.opentune.playback.nativeout.UsbDirect.init(context)
            am.registerAudioDeviceCallback(deviceCallback, null)
            am.registerAudioPlaybackCallback(otherAudioCallback, null)
        }
        scope.launch {
            AppSettings.playback.map { it.preferUsbDac }.distinctUntilChanged().collect { applyPreferredDevice() }
        }
        scope.launch {
            AppSettings.playback.map { Triple(it.bitPerfectUsb, it.bitPerfectOutput, it.floatOutput) }.distinctUntilChanged().collect { applyBitPerfect(reopen = true) }
        }
        scope.launch {
            // Speed or pitch moved off normal (or back), skip silence turned on or off: the output is
            // set up again, so the song changes over at once rather than at the next.
            combine(AppSettings.sound, AppSettings.playback, com.opentune.playback.pace.PaceMode.on) { _, _, _ -> stretching() }
                .distinctUntilChanged().drop(1).collect { rebuildOutput() }
        }
        context.registerReceiver(volumeReceiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), VOLUME_RECEIVER_FLAGS)
    }

    fun stop() {
        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        audioManager?.unregisterAudioPlaybackCallback(otherAudioCallback)
        resumeCheck?.cancel()
        runCatching { context.unregisterReceiver(volumeReceiver) }
    }

    /** Whether a phone or internet call is on. */
    fun inCall(): Boolean = (audioManager?.mode ?: AudioManager.MODE_NORMAL) != AudioManager.MODE_NORMAL

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            applyPreferredDevice()
            // A DAC plugged in mid-song: the song moves onto it exclusively at once.
            if (devicesListed && BitPerfectUsb.wanted && addedDevices.orEmpty().any { it.type in USB_OUTPUTS }) {
                (player() as? ExoPlayer)?.let(::reopenOutput)
            }
            // The callback reports every device already there as it's
            // registered; only one that turns up afterwards is a connection.
            if (!devicesListed) {
                devicesListed = true
                return
            }
            outputsChanged(addedDevices)
            if (addedDevices.orEmpty().any { it.isSink && it.type in LISTENING_DEVICES }) resumeOnConnect()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            applyPreferredDevice()
            if (removedDevices.orEmpty().any { it.type in USB_OUTPUTS }) BitPerfectUsb.devicesChanged()
            outputsChanged(removedDevices)
        }
    }
    private var devicesListed = false

    /**
     * Headphones or a Bluetooth device came on: play the paused queue, if
     * the setting is on and there's something to play. Audio routes to the
     * new device the moment it appears, so this doesn't start on the speaker.
     */
    private fun resumeOnConnect() {
        val player = player() ?: return
        if (!AppSettings.playback.value.resumeOnConnect || player.mediaItemCount == 0 || player.playWhenReady) return
        // A headset can come on as a call starts; the music waits.
        if (inCall()) return
        Log.i(TAG, "Output device connected; resuming")
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    // ---- Playing again after other apps ----------------------------------------

    /** When another app's audio paused playback for good (elapsed realtime), or 0 (see [ResumeAfterOthers]). */
    private var pausedForOthersAt = 0L
    private var resumeCheck: Job? = null

    /** The player told to play or pause, and why. */
    fun playChanged(playWhenReady: Boolean, reason: Int) {
        // Another app took the sound for good (a Reel, a Short): remembered, to play on when it's done.
        // Any other change (a pause or play by hand, the song's end) forgets it.
        pausedForOthersAt = if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) SystemClock.elapsedRealtime() else 0L
    }

    /** Told whenever any app's players start, pause or stop; each change starts the quiet period afresh. */
    private val otherAudioCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
            if (pausedForOthersAt == 0L) return
            resumeCheck?.cancel()
            resumeCheck = scope.launch {
                delay(ResumeAfterOthers.QUIET_MS)
                resumeAfterOthers()
            }
        }
    }

    private fun resumeAfterOthers() {
        val player = player() ?: return
        val am = audioManager ?: return
        val decision = ResumeAfterOthers.decide(
            enabled = AppSettings.playback.value.resumeAfterOtherApps,
            pausedAt = pausedForOthersAt,
            now = SystemClock.elapsedRealtime(),
            playing = player.playWhenReady,
            // Paused, this app plays nothing itself: any music playing is another app's.
            otherAudioPlaying = am.isMusicActive,
            inCall = inCall(),
        )
        when (decision) {
            ResumeAfterOthers.Decision.WAIT -> Unit
            ResumeAfterOthers.Decision.FORGET -> pausedForOthersAt = 0L
            ResumeAfterOthers.Decision.RESUME -> {
                pausedForOthersAt = 0L
                if (player.mediaItemCount == 0) return
                Log.i(TAG, "The other app's sound stopped; resuming")
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
        }
    }

    /** Bumped when the volume keys move, so the bit-perfect software volume follows. */
    val volumeTick = MutableStateFlow(0)

    /** Set while paused by "Pause at zero volume", so raising it again resumes. */
    private var pausedAtZero = false

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            volumeTick.value++
            if (intent?.getIntExtra(EXTRA_VOLUME_STREAM, AudioManager.STREAM_MUSIC) == AudioManager.STREAM_MUSIC) onMusicVolume()
        }
    }

    private fun onMusicVolume() {
        val player = player() ?: return
        val volume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: return
        if (!AppSettings.playback.value.pauseAtZeroVolume) {
            pausedAtZero = false
            return
        }
        if (volume == 0 && player.playWhenReady) {
            pausedAtZero = true
            player.pause()
        } else if (volume > 0 && pausedAtZero) {
            pausedAtZero = false
            player.play()
        }
    }

    private var exclusiveWas: com.opentune.data.settings.BitPerfectOutput? = null

    /**
     * Turns exclusive USB output on or off. With [reopen], a song already
     * playing has its output opened again where it is (a seek in place does
     * it), so the change is heard now and not from the next song.
     */
    private fun applyBitPerfect(reopen: Boolean = false) {
        val pb = AppSettings.playback.value
        val mode = pb.bitPerfectMode
        com.opentune.playback.nativeout.NativeOutputProvider.mode = mode
        // The jack goes the same way as a USB DAC where Android 14 offers its bit-perfect mixer for it.
        BitPerfectUsb.setJack(mode == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK)
        BitPerfectUsb.setWanted(mode == com.opentune.data.settings.BitPerfectOutput.USB_ANDROID || mode == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK)
        com.opentune.playback.nativeout.UsbDirect.setWanted(mode == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT)
        loudness.applyGain()
        val player = player() as? ExoPlayer ?: return
        loudness.openEffectSession(player.audioSessionId)
        val changed = exclusiveWas != null && exclusiveWas != mode
        exclusiveWas = mode
        if (reopen && (changed || mode != com.opentune.data.settings.BitPerfectOutput.OFF)) reopenOutput(player)
    }

    fun stretching(): Boolean = isStretched(AppSettings.sound.value, AppSettings.playback.value.skipSilence) ||
        // For as long as it's on, so the output isn't set up again with every song that needs no bending.
        com.opentune.playback.pace.PaceMode.on.value

    /**
     * The player's output set up afresh at the same place, for a change in
     * whether the song is stretched: a seek keeps the output as it is, so the
     * player is stopped and prepared again. Only when float could be in use.
     */
    private fun rebuildOutput() {
        val player = player() as? ExoPlayer ?: return
        val pb = AppSettings.playback.value
        if (!pb.floatOutput && !pb.bitPerfectUsb && pb.bitPerfectOutput == com.opentune.data.settings.BitPerfectOutput.OFF) return
        if (player.currentMediaItem == null) return
        if (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_BUFFERING) return
        val at = player.currentPosition
        player.stop()
        player.prepare()
        player.seekTo(at)
    }

    /** The song's output closed and opened again at the same place, so it opens on the current route. */
    private fun reopenOutput(player: ExoPlayer) {
        if (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_BUFFERING) return
        if (player.currentMediaItem == null) return
        player.seekTo(player.currentPosition)
    }

    /** Headphones on or off with Not on the phone's speaker set: lossless follows the output. */
    private fun outputsChanged(devices: Array<out AudioDeviceInfo>?) {
        if (!AppSettings.playback.value.losslessOffSpeaker || devices.orEmpty().none { it.isSink && it.type in EXTERNAL_OUTPUTS }) return
        val player = player() as? ExoPlayer ?: return
        scope.launch { recheck(player) }
    }

    /** Route to a USB DAC when one is plugged in and the setting asks for it. */
    private fun applyPreferredDevice() {
        applyBitPerfect()
        val player = player() as? ExoPlayer ?: return
        val usb = if (AppSettings.playback.value.preferUsbDac) {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        } else {
            null
        }
        player.setPreferredAudioDevice(usb)
    }

    private companion object {
        const val TAG = "PlaybackService"
        /**
         * The volume broadcast comes from the system, so the receiver is
         * exported; a spoofed one only makes the gain re-read the real volume.
         */
        val VOLUME_RECEIVER_FLAGS = if (android.os.Build.VERSION.SDK_INT >= 33) Context.RECEIVER_EXPORTED else 0
        /** The stream a VOLUME_CHANGED_ACTION is about (a hidden AudioManager extra). */
        const val EXTRA_VOLUME_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        /**
         * Outputs a person listens on privately, as opposed to the phone's
         * speaker. The BLE types are plain ints that older Android never reports.
         */
        val LISTENING_DEVICES get() = AudioOutputs.LISTENING
        /** A USB DAC or headset, the outputs exclusive mode takes. */
        val USB_OUTPUTS = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET)
        val EXTERNAL_OUTPUTS get() = AudioOutputs.EXTERNAL
    }
}
