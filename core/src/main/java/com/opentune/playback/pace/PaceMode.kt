package com.opentune.playback.pace

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.edit
import com.opentune.data.history.History
import com.opentune.data.isYouTubeId
import com.opentune.data.library.LibraryStore
import com.opentune.data.local.LocalMusic
import com.opentune.data.model.Song
import com.opentune.data.reco.SongTraitStore
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Pace mode: songs in step with a walk or a run. The pace is the phone's own count of the steps,
 * or one set by hand. Each song is sped up or slowed down a little to meet it, at its own pitch,
 * and songs that suit it are moved up the queue. The page sets it; [PaceKeeper], in the player's
 * service, carries it out. It's off whenever the app starts. Steps are used as they come and
 * never kept or sent.
 */
object PaceMode {
    enum class Source { STEPS, SET }

    data class Settings(
        val source: Source = Source.STEPS,
        /** The pace set by hand, and the one to choose songs by before the steps are known. */
        val spm: Int = 160,
        /** Move songs that fit up the queue. */
        val pick: Boolean = true,
    )

    enum class Fit {
        /** No steady steps yet. */
        WAITING,
        /** Finding this song's tempo. */
        READING,
        IN_STEP,
        /** Its tempo is too far off to bend to. */
        TOO_FAR,
        NO_BEAT,
        /** A podcast, a radio station: nothing to match. */
        NOT_A_SONG,
        IN_ROOM,
        CASTING,
    }

    /** The song playing, as far as the pace goes. */
    data class Now(val videoId: String, val fit: Fit, val bpm: Float? = null, val speed: Float = 1f)

    private var prefs: SharedPreferences? = null
    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()
    private val _on = MutableStateFlow(false)
    val on: StateFlow<Boolean> = _on.asStateFlow()
    private val _steps = MutableStateFlow<Int?>(null)
    /** Steps a minute right now; null while standing still or not counted. */
    val steps: StateFlow<Int?> = _steps.asStateFlow()
    private val _target = MutableStateFlow<Int?>(null)
    /** The pace the music is held to; null until there is one. */
    val target: StateFlow<Int?> = _target.asStateFlow()
    private val _now = MutableStateFlow<Now?>(null)
    val now: StateFlow<Now?> = _now.asStateFlow()

    fun init(context: Context) {
        val p = context.getSharedPreferences("pace", Context.MODE_PRIVATE)
        prefs = p
        _settings.value = Settings(
            Source.entries.firstOrNull { it.name == p.getString("source", null) } ?: Source.STEPS,
            p.getInt("spm", 160).coerceIn(Pace.RANGE),
            p.getBoolean("pick", true),
        )
    }

    fun update(change: (Settings) -> Settings) {
        _settings.update { change(it).let { s -> s.copy(spm = s.spm.coerceIn(Pace.RANGE)) } }
        val s = _settings.value
        prefs?.edit { putString("source", s.source.name).putInt("spm", s.spm).putBoolean("pick", s.pick) }
    }

    fun setOn(on: Boolean) { _on.value = on }

    internal fun show(steps: Int?, target: Int?) { _steps.value = steps; _target.value = target }
    internal fun show(now: Now?) { _now.value = now }

    /** Whether this phone counts steps as they're taken. */
    fun canCount(context: Context): Boolean =
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null

    fun mayCount(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    /** Your own songs for the pace now: the most played and liked, those known to fit first. */
    fun songs(): List<Song> {
        val plays = HashMap<String, Int>()
        val songs = LinkedHashMap<String, Song>()
        History.records.value.forEach { plays.merge(it.videoId, 1, Int::plus); if (it.videoId !in songs) songs[it.videoId] = it.toSong() }
        LibraryStore.liked.value.forEach { plays.merge(it.videoId, 2, Int::plus); songs.getOrPut(it.videoId) { it.toSong() } }
        val hidden = LibraryStore.hidden.value
        val yours = songs.values.filter { isSong(it.videoId) && !hidden.hides(it) && !LibraryStore.isDisliked(it.videoId) }
            .sortedByDescending { plays[it.videoId] }
        val spm = target.value?.takeIf { on.value } ?: settings.value.spm
        return Pace.queue(yours, { SongTraitStore.get(it.videoId) }, spm.toFloat())
    }

    /** Something with a beat to match, rather than a podcast, a book or a station. */
    internal fun isSong(id: String): Boolean = (isYouTubeId(id) || LocalMusic.isLocal(id) || com.opentune.data.subsonic.Subsonic.isSubsonic(id) || id.startsWith("tg:")) &&
        !com.opentune.data.podcasts.Podcasts.isEpisode(id) && !com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(id)

    internal fun rounded(spm: Float?): Int? = spm?.roundToInt()
}
