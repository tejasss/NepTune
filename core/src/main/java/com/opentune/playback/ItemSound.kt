package com.opentune.playback

import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.model.Song
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.SoundSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The sound of what's playing: Remix's settings for a song; for a podcast or an audiobook the
 * same at the speed chosen for that show or book ([Podcasts.speeds]), at its own pitch. So
 * speech sped up leaves the songs after it alone, and a song slowed down leaves speech alone.
 */
object ItemSound {
    /** What [song]'s speed is kept under, one for each podcast and audiobook; null for a song, whose speed is Remix's. */
    fun speechKey(song: Song): String? {
        val id = song.videoId
        if (Audiobooks.isChapter(id)) return "book:" + Audiobooks.bookOf(id)
        val episode = Podcasts.progress.value[id]?.episode
        if (episode == null && !PodcastFeeds.isFeedEpisode(id)) return null
        // By its name, which every way to a show gives (YouTube Music, its feed, a queue put back): its page's id isn't always known.
        val show = listOf(episode?.showTitle, song.albumName, song.artist).firstOrNull { !it.isNullOrBlank() } ?: id
        return "show:" + show.trim().lowercase()
    }

    internal fun of(sound: SoundSettings, speechKey: String?, speeds: Map<String, Float>): SoundSettings =
        if (speechKey == null) sound else sound.copy(speed = speeds[speechKey] ?: 1f, pitch = 1f)

    /** The speed and pitch [song] plays at. */
    internal fun tempoOf(song: Song): Pair<Float, Float> = of(AppSettings.sound.value, speechKey(song), Podcasts.speeds.value).let { it.speed to it.pitch }

    /** [speechKey] of what the player is on, as [PlaybackService] says. */
    internal val playing = MutableStateFlow<String?>(null)

    val now: SoundSettings get() = of(AppSettings.sound.value, playing.value, Podcasts.speeds.value)
    val changes: Flow<SoundSettings> = combine(AppSettings.sound, playing, Podcasts.speeds, ::of).distinctUntilChanged()
}
