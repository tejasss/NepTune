package com.opentune.playback.pace

import android.Manifest
import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.reco.SongTraitStore
import com.opentune.data.reco.SongTraits
import com.opentune.data.settings.AppSettings
import com.opentune.playback.pace.PaceMode.Fit
import com.opentune.playback.pace.PaceMode.Source
import com.opentune.playback.toMediaItem
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor

/** Pace mode on a player: the speed it sets, the songs it moves, and when it keeps its hands off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PaceKeeperTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Four-minute songs, playing. */
    private class FakePlayer(var songs: List<Song>) : SimpleBasePlayer(Looper.getMainLooper()) {
        var at = 0
        var positionMs = 60_000L
        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(songs.map { MediaItemData.Builder(it.videoId).setMediaItem(it.toMediaItem()).setDurationUs(240_000_000).build() })
            .setCurrentMediaItemIndex(at).setContentPositionMs(positionMs)
            .setPlaybackState(Player.STATE_READY).setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).build()

        override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
            songs = songs.toMutableList().apply { add(newIndex, removeAt(fromIndex)) }
            return Futures.immediateVoidFuture()
        }

        fun go(index: Int) { at = index; positionMs = 0; invalidateState() }
        val order get() = songs.map { it.videoId }
    }

    private var speed = 1f
    private var changes = 0
    private var busy = false
    private var casting = false
    private var online = true
    private val read = mutableListOf<String>()

    private fun id(n: Int) = "song%07d".format(n)
    private fun song(n: Int, tier: QueueTier = QueueTier.CONTEXT) = Song(id(n), "Song $n", "Artist $n", null, "4:00", queueTier = tier)
    private fun tempo(n: Int, bpm: Float) = SongTraitStore.add(id(n), SongTraits(bpm = bpm, energy = 0.5f))
    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun keep(player: Player) {
        PaceKeeper(
            context, player, scope, { speed = it; changes++ }, { busy }, { casting },
            readOpening = { uri -> read += uri.toString(); online }, readMiddle = { _, _ -> null }, uriOf = { Uri.parse("test:" + it.mediaId) },
        ).start()
        PaceMode.setOn(true)
    }

    @Before fun setUp() {
        AppSettings.init(context)
        PaceMode.init(context)
        PaceMode.update { PaceMode.Settings(Source.SET, 160, pick = true) }
        SongTraitStore.clear()
    }

    @After fun tearDown() {
        PaceMode.setOn(false)
        pass(500)
        scope.cancel()
    }

    @Test fun theSongPlayingDriftsToThePaceAndBackWhenItsTurnedOff() {
        tempo(1, 152f)
        keep(FakePlayer(listOf(song(1))))
        pass(1_000)
        assertTrue("no lurch: $speed", speed in 1.005f..1.03f)
        pass(5_000)
        assertEquals(160f / 152f, speed, 0.001f)
        assertEquals(Fit.IN_STEP, PaceMode.now.value?.fit)
        val settled = changes
        pass(5_000)
        assertEquals("left alone once there", settled, changes)
        PaceMode.setOn(false)
        pass(500)
        assertEquals(1f, speed, 0f)
        assertNull(PaceMode.now.value)
    }

    @Test fun aNewSongStartsAtItsOwnSpeed() {
        tempo(1, 160f); tempo(2, 150f); tempo(3, 120f)
        val player = FakePlayer(listOf(song(1), song(2), song(3)))
        keep(player)
        pass(1_000)
        player.go(1)
        pass(300)
        assertEquals(160f / 150f, speed, 0.001f)
        player.go(2)
        pass(300)
        assertEquals(1f, speed, 0f)
        assertEquals(Fit.TOO_FAR, PaceMode.now.value?.fit)
    }

    @Test fun nothingMovesWhileSongsBlend() {
        tempo(1, 152f); tempo(2, 100f); tempo(3, 160f)
        val player = FakePlayer(listOf(song(1), song(2), song(3)))
        busy = true
        keep(player)
        pass(5_000)
        assertEquals(0, changes)
        assertEquals(listOf(id(1), id(2), id(3)), player.order)
    }

    @Test fun castingKeepsTheSongsOwnSpeed() {
        tempo(1, 152f)
        casting = true
        keep(FakePlayer(listOf(song(1))))
        pass(5_000)
        assertEquals(1f, speed, 0f)
        assertEquals(Fit.CASTING, PaceMode.now.value?.fit)
    }

    @Test fun aSongThatFitsMovesUpNext() {
        tempo(1, 160f); tempo(2, 120f); tempo(4, 81f)
        val player = FakePlayer(listOf(song(1), song(2), song(3), song(4)))
        keep(player)
        pass(3_000)
        assertEquals(listOf(1, 4, 2, 3).map(::id), player.order)
    }

    @Test fun aSongQueuedByHandKeepsItsPlace() {
        tempo(1, 160f); tempo(2, 120f); tempo(3, 160f)
        val byHand = FakePlayer(listOf(song(1), song(2, QueueTier.USER), song(3)))
        keep(byHand)
        pass(3_000)
        assertEquals(listOf(1, 2, 3).map(::id), byHand.order)
    }

    @Test fun nearTheEndTheNextSongStays() {
        tempo(1, 160f); tempo(2, 120f); tempo(3, 160f)
        val player = FakePlayer(listOf(song(1), song(2), song(3))).apply { positionMs = 215_000 }
        keep(player)
        pass(3_000)
        assertEquals(listOf(1, 2, 3).map(::id), player.order)
    }

    @Test fun tempoNotKnownIsReadOnceForThisSongAndTheNext() {
        keep(FakePlayer(listOf(song(1), song(2))))
        pass(20_000)
        assertEquals(listOf("test:" + id(1), "test:" + id(2)), read)
        assertEquals(Fit.NO_BEAT, PaceMode.now.value?.fit)
    }

    @Test fun aSongThatCouldntBeReadIsTriedAgainAFewTimes() {
        online = false
        keep(FakePlayer(listOf(song(1))))
        pass(5_000)
        assertEquals(1, read.size)
        assertEquals(Fit.READING, PaceMode.now.value?.fit)
        pass(120_000)
        assertEquals(3, read.size)
    }

    @Test fun itFollowsTheFeet() {
        val sensors = context.getSystemService(SensorManager::class.java)
        val detector = ShadowSensor.newInstance(Sensor.TYPE_STEP_DETECTOR)
        shadowOf(sensors).addSensor(detector)
        shadowOf(context as Application).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        PaceMode.update { it.copy(source = Source.STEPS) }
        tempo(1, 160f)
        keep(FakePlayer(listOf(song(1))))
        pass(1_000)
        assertEquals(Fit.WAITING, PaceMode.now.value?.fit)
        assertEquals(1f, speed, 0f)
        repeat(40) {
            pass(355) // 169 a minute
            shadowOf(sensors).sendSensorEventToListeners(
                SensorEventBuilder.newBuilder().setSensor(detector).setTimestamp(SystemClock.elapsedRealtimeNanos()).setValues(floatArrayOf(1f)).build(),
            )
        }
        assertEquals(169, PaceMode.target.value)
        assertEquals(169f / 160f, speed, 0.003f)
        // Stopped at the lights: the music carries on as it was.
        pass(20_000)
        assertNull(PaceMode.steps.value)
        assertEquals(169f / 160f, speed, 0.003f)
        PaceMode.setOn(false)
        pass(300)
        assertTrue("no longer counting", shadowOf(sensors).listeners.isEmpty())
    }

    @Test fun withoutPermissionNothingIsCounted() {
        val sensors = context.getSystemService(SensorManager::class.java)
        shadowOf(sensors).addSensor(ShadowSensor.newInstance(Sensor.TYPE_STEP_DETECTOR))
        PaceMode.update { it.copy(source = Source.STEPS) }
        keep(FakePlayer(listOf(song(1))))
        pass(2_000)
        assertTrue(shadowOf(sensors).listeners.isEmpty())
        assertEquals(Fit.WAITING, PaceMode.now.value?.fit)
    }
}
