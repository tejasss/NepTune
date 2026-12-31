package com.opentune.playback

import com.opentune.data.connect.meant
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.lossless.SourceRegistry
import com.opentune.data.lossless.SourceTier
import com.opentune.data.model.artworkAt
import com.opentune.data.model.durationMillis
import kotlinx.coroutines.ensureActive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.session.MediaSession
import com.opentune.data.radio.Radio
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.sponsorblock.SponsorBlock
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.opentune.data.DebugLog as Log
import com.opentune.data.isYouTubeId
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.NerdStats
import com.opentune.data.history.History
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.playback.dsp.DspAudioProcessor
import com.opentune.playback.dsp.DspParams
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import androidx.media3.common.Tracks
import android.media.audiofx.AudioEffect
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Foreground media session hosting playback, the queue, autoplay, the audio
 * chain and listening history.
 *
 * Data path: an `opentune://track/<id>` item is looked up in [AudioCache]
 * first, by video id; only on a miss is it resolved through [StreamResolver]
 * and fetched. Local files (`content://`) skip both.
 *
 * Audio path: decoder → [DspAudioProcessor] (EQ, tone, balance, widening,
 * levelling, limiter) → ExoPlayer's silence skipping and speed/pitch → output.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private var mediaSession: MediaLibrarySession? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val choices = StartupChoices()
    private val stats = StreamStats(this, player = { mediaSession?.player }, choices)

    /** What's heard of each song: history, scrobbles, and what the queue learns from it. */
    private val listening = ListenTracker(scope, player = { mediaSession?.player }, analyzer = { mixAnalyzer })

    /** Each song's loudness gain, and the phone's own effects. */
    private val loudness = Loudness(
        this, scope,
        player = { mediaSession?.player as? ExoPlayer },
        selectedUri = choices::selectedUri,
        stillChoosing = { uri -> startupToken(uri)?.let { choices.selected(it) == null } == true },
    )

    private val swap: StreamSwap = StreamSwap(
        scope, loudness, choices,
        blending = { crossfade?.blending == true },
        leaving = { mediaId, uri -> recovery.leaving(mediaId, uri) },
        updateStats = stats::update,
    )
    private val upgrade = QualityUpgrade(
        scope, player = { mediaSession?.player as? ExoPlayer }, choices, swap,
        blending = { crossfade?.blending == true },
        updateStats = stats::update,
    )
    private val outputs = OutputDevices(this, scope, player = { mediaSession?.player }, loudness, recheck = upgrade::recheck)

    /** Another of the person's devices, shown and controlled from here while it plays (Connect). */
    private val remote = RemoteSession(this, scope, local = { mediaSession }, host = object : RemoteSession.Host {
        override fun add(session: MediaSession) = addSession(session)
        override fun remove(session: MediaSession) = removeSession(session)
        // Past this service's own rule, which holds the phone's song back while the other's is up.
        override fun foreground(session: MediaSession) = super@PlaybackService.onUpdateNotification(session, true)
        override fun update(session: MediaSession, startInForeground: Boolean) = onUpdateNotification(session, startInForeground)
    })
    private val connectKeeper = ConnectKeeper(this, scope)
    private val sessionCallback = SessionCallback(this, scope, player = { mediaSession?.player }, refreshButtons = ::refreshButtons)

    private val radio = QueueRadio(scope, player = { mediaSession?.player })

    private val recovery = PlaybackRecovery(this, scope, player = { mediaSession?.player as? ExoPlayer }, loudness, host = object : PlaybackRecovery.Host {
        override fun selectedUri(uri: Uri): Uri = choices.selectedUri(uri)
        override fun swapping(mediaId: String) { swap.swappingTo = mediaId }
        override fun updateStats() = stats.update()
        override val upgrading get() = upgrade.active
        override fun upgradeQuietly() = upgrade.schedule(quiet = true)
        override fun videoOnAuto(mediaId: String) { autoVideoOnly += mediaId }
        override fun leaveVideo(mediaId: String): Uri {
            if (videoModeSongId == mediaId) videoModeSongId = null
            return audioUriFor(mediaId).also { if (videoAudioStash?.first == mediaId) videoAudioStash = null }
        }
        override fun keepThroughOutputFailure(player: ExoPlayer, error: PlaybackException) = this@PlaybackService.keepThroughOutputFailure(player, error)
        override fun playedWell() { outputTries = "" to 0 }
    })

    private var castMirror: CastMirror? = null
    private val callHold = CallHold()
    private var soundEffects: SoundEffects? = null
    private val dsp = DspAudioProcessor()
    /** The same effects, for the bridge player that carries a song across a quality swap. */
    private val bridgeDsp = DspAudioProcessor()
    /** And for the crossfade's tail, which plays out the old song while the next one comes in. */
    private val tailDsp = DspAudioProcessor()

    private var discordJob: Job? = null

    /** Shortly after the player settles (a skip fires several events at once), the card is brought up to date. */
    private fun tellDiscord(p: Player) {
        if (com.opentune.data.discord.DiscordRpc.account.value == null) return
        discordJob?.cancel()
        discordJob = scope.launch {
            delay(DISCORD_SETTLE_MS)
            val item = p.currentMediaItem
            val song = item?.toSong()
            com.opentune.data.discord.DiscordRpc.update(
                song?.let {
                    com.opentune.data.discord.DiscordRpc.NowPlaying(
                        videoId = it.videoId,
                        title = it.title,
                        artist = it.artist,
                        album = it.albumName,
                        artworkUrl = it.thumbnailUrl.artworkAt(com.opentune.data.model.CARD_ART_PX),
                        durationMs = p.duration.takeIf { d -> d > 0 } ?: 0L,
                        positionMs = p.currentPosition,
                        rate = p.playbackParameters.speed,
                        playing = p.isPlaying,
                        quality = discordQuality(p),
                    )
                },
            )
        }
    }

    /**
     * The playing stream's quality for the Discord card, in the quality badge's own
     * terms: "Lossless · 16-bit · 44.1 kHz" for a lossless stream, the bitrate and
     * rate otherwise; null while the format isn't known. Bit depth is a
     * lossless-only figure, as on the format sheet.
     */
    private fun discordQuality(p: Player): String? {
        // The format getters live on ExoPlayer, not on the Player interface.
        val format = (p as? ExoPlayer)?.audioFormat ?: return null
        val flac = LosslessAudioPolicy.streamInfo(format)
        val info = AudioFormatInfo(
            codec = (format.codecs ?: format.sampleMimeType?.substringAfter('/'))?.uppercase(),
            mime = format.sampleMimeType,
            bitrateKbps = format.bitrate.takeIf { b -> b > 0 }?.div(1000),
            sampleRateHz = flac?.rate ?: format.sampleRate.takeIf { r -> r > 0 },
            channels = flac?.channels ?: format.channelCount.takeIf { c -> c > 0 },
            bitDepth = flac?.bits ?: when (format.pcmEncoding) {
                C.ENCODING_PCM_8BIT -> 8
                C.ENCODING_PCM_16BIT -> 16
                C.ENCODING_PCM_24BIT -> 24
                C.ENCODING_PCM_32BIT -> 32
                else -> null
            },
        )
        // The badge's lossless test: a bitrate no lossy codec reaches, or a lossless codec.
        val lossless = (info.bitrateKbps ?: 0) >= 700 ||
                info.codec?.let { c -> DISCORD_LOSSLESS_CODECS.any { c.contains(it, ignoreCase = true) } } == true
        val parts = buildList {
            if (lossless) {
                add("Lossless")
                info.bitDepth?.let { add("$it-bit") }
            } else {
                bestKbps(info, MeasuredBitrate.kbps.value, null)?.takeIf { it > 0 }?.let { add("$it kbps") }
            }
            info.sampleRateHz?.let { add(discordKhz(it)) }
        }
        return parts.joinToString(" · ").ifEmpty { null }
    }

    /** A sample rate in Hz as "44.1 kHz" or "96 kHz", trimming a trailing ".0". */
    private fun discordKhz(hz: Int): String =
        String.format(java.util.Locale.ROOT, "%.1f", hz / 1000.0).removeSuffix(".0") + " kHz"


    /**
     * Puts the playing song [id] onto its music video, or back onto its audio, where it stands.
     * Nothing happens unless [id] is the song playing, nor onto a video with music videos off.
     */
    private fun switchVideo(id: String, on: Boolean) {
        if (on && !AppSettings.playback.value.videoModeEnabled) return
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        if (item.mediaId != id) return
        // A switch to the mode already showing is not a switch: it
        // must not even touch the remembered rendition, let alone
        // build the item again.
        val alreadyVideo = item.localConfiguration?.uri?.let { isVideoUri(it) || isVideoOnlyUri(it) } == true
        if (on == alreadyVideo) return
        val uri = if (on) {
            videoAudioStash = id to (item.localConfiguration?.uri ?: trackUri(id))
            videoModeSongId = id
            videoStreamUri(id, height = videoHeightFor(id))
        } else {
            if (videoModeSongId == id) videoModeSongId = null
            audioUriFor(id).also { if (videoAudioStash?.first == id) videoAudioStash = null }
        }
        if (item.localConfiguration?.uri == uri) return
        // A rendition swap like the quality switch's own: the position
        // and play state are carried across by hand, because replacing
        // the playing item drops the playhead to its start.
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        val playing = player.isPlaying
        player.replaceMediaItem(index, item.buildUpon().setUri(uri).build())
        if (position > 0) player.seekTo(index, position)
        if (playing) player.play()
    }

    /**
     * The one address a song's audio plays from, whichever mode shows it:
     * the rendition it was on when video mode took over, else the best
     * external rendition on record for it, else its plain track address.
     */
    private fun audioUriFor(id: String): Uri {
        val stashed = videoAudioStash?.takeIf { it.first == id }?.second
        if (stashed != null && externalStreamKeyOf(choices.selectedUri(stashed)) != null) return stashed
        ExternalStreams.cached(id)?.let { return externalStreamUri(id, it.key) }
        return stashed ?: trackUri(id)
    }

    /**
     * Puts the current song back onto its video item when something rebuilt
     * it plain while the user had it in video mode. The video item's audio
     * side is built from audioUriFor, so the heal restores the upgrade as
     * well as the picture; position and play state are carried across like
     * the switch's own swap, and the swap is marked so the transition it
     * causes is not mistaken for a new listen or a new start.
     */
    private fun healVideoMode() {
        val id = videoModeSongId ?: return
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        if (item.mediaId != id) return
        val uri = item.localConfiguration?.uri ?: return
        if (isVideoUri(uri) || isVideoOnlyUri(uri)) return
        if (crossfade?.blending == true) return
        healingVideoTo = id
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        val playing = player.isPlaying
        player.replaceMediaItem(index, item.buildUpon().setUri(videoStreamUri(id, height = videoHeightFor(id))).build())
        if (position > 0) player.seekTo(index, position)
        if (playing) player.play()
    }

    /**
     * [item] pointed at exactly the stream the main player chose for it, so a
     * second player plays the same file (and reads it from the cache) rather
     * than choosing again; null while the choice is still being made.
     */
    private fun sameStream(item: MediaItem): MediaItem? {
        val raw = item.localConfiguration?.uri ?: return null
        val token = startupToken(raw)
        if (token != null && choices.selected(token) == null) return null
        var uri = withoutStartup(choices.selectedUri(raw))
        val id = videoIdOf(uri)
        if (id != null && isYouTubeId(id) && !Podcasts.isEpisode(id) && externalStreamKeyOf(uri) == null && uri.getQueryParameter("fallback") == null) {
            uri = uri.buildUpon().appendQueryParameter("fallback", "youtube").build()
        }
        return item.buildUpon().setUri(uri).build()
    }

    /** The stream to read [item]'s sound from for a mix: the one chosen, or its plain address before that. */
    private fun analysisUri(item: MediaItem): Uri? = item.localConfiguration?.uri?.let { withoutStartup(choices.selectedUri(it)) }

    override fun onCreate() {
        com.opentune.data.AppInUse.started.value = true
        super.onCreate()
        val context: Context = this
        PlaybackHooks.notificationProvider?.invoke(context)?.let { setMediaNotificationProvider(it) }
        // The app died last time while the phone's DAC or jack was being opened exclusively
        // (a crash in AAudio can't be caught): that output goes back to Android's own, so the
        // app doesn't close again each time music starts.
        com.opentune.playback.nativeout.AAudioGuard.start(noBackupFilesDir) {
            AppSettings.updatePlayback {
                if (it.bitPerfectOutput == com.opentune.data.settings.BitPerfectOutput.BUILT_IN ||
                    it.bitPerfectOutput == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK
                ) it.copy(bitPerfectOutput = com.opentune.data.settings.BitPerfectOutput.OFF) else it
            }
        }
        // Android 12 and later refuse a media notification's foreground start from the
        // background: a song another device hands this phone with the app closed played
        // with no notification at all. Then a plain one says so and opens the player.
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() = PlayingHereNotice.show(context, mediaSession?.player?.currentMediaItem?.mediaMetadata)
        })

        val songSources = SongSources(context)
        val cached = songSources.cached
        preloadCache = cached
        val direct = songSources.direct
        // Each song asks the load control every quarter megabyte, so its limits hold (see FineLoadingSources).
        val sources = FineLoadingSources(songSources.routing)
        val qualitySources = object : MediaSource.Factory by sources {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val input = mediaItem.localConfiguration?.uri ?: return sources.createMediaSource(mediaItem)
                if (videoIdOf(input) == null) return sources.createMediaSource(mediaItem)
                val addonKey = externalStreamKeyOf(input)
                val addon = addonKey?.let { ExternalStreams.get(mediaItem.mediaId, it) }?.takeIf { it.addonId != null }
                if (addon != null) {
                    val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(com.opentune.data.addons.AddonHttp.mediaClient)
                    val plain = androidx.media3.datasource.DefaultDataSource.Factory(context, http)
                    // A link that won't open (expired, refused) is swapped for a new one from the same
                    // add-on and opened again, so the song stays on its FLAC instead of falling back.
                    // A request the player has stopped reading is ended, and the rest asked for when it reads on.
                    val renewing = androidx.media3.datasource.DataSource.Factory {
                        HangUpWhenIdle(RenewingDataSource(plain.createDataSource(), renew = { failed -> ExternalStreams.refreshLink(mediaItem.mediaId, addon.key, failed) }))
                    }
                    val resolving = androidx.media3.datasource.ResolvingDataSource.Factory(renewing) { spec ->
                        // Re-check enablement/output before each manifest or segment request.
                        val resolved = ExternalStreams.resolve(mediaItem.mediaId, addon.key)
                        if (externalStreamKeyOf(spec.uri) != null) spec.withUri(android.net.Uri.parse(resolved)) else spec
                    }
                    // Kept in the song cache under the add-on stream's own address (not the
                    // short-lived URL it resolves to), so an upgrade can be fetched ahead
                    // by a silent player and then played from what's already here.
                    // In pieces, each asked for only as playback nears it (see ChunkedDataSource).
                    val pieces = androidx.media3.datasource.DataSource.Factory { ChunkedDataSource(resolving.createDataSource()) { true } }
                    val data = androidx.media3.datasource.cache.CacheDataSource.Factory()
                        .setCache(AudioCache.get(context))
                        .setUpstreamDataSourceFactory(pieces)
                        .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    return FineLoadingSources(data).createMediaSource(mediaItem.buildUpon().setMimeType(addon.mimeType).build())
                }
                val uri = withoutStartup(input)
                val id = videoIdOf(uri) ?: return sources.createMediaSource(mediaItem)
                if (isVideoUri(uri)) {
                    // Video mode: the song's own audio on the rendition it is on
                    // (see audioUriFor — an upgraded song keeps its upgrade under
                    // the picture), chosen by this same factory so its usual
                    // source choice applies, with the picture-only stream laid
                    // over it. One item to the queue and the seek bar; two
                    // streams underneath, started together.
                    val audioSide = this.createMediaSource(mediaItem.buildUpon().setUri(audioUriFor(id)).build())
                    val picture = mediaItem.buildUpon().setUri(videoOnlyUri(id, videoStepOf(uri), videoHeightOf(uri))).build()
                    // An art track's picture is its linked music video, without the stretches of it
                    // that aren't the song, so the two run in step; cut where the song ends.
                    val link = StreamResolver.videoLinkOf(id)
                    val videoSide = if (link == null) sources.createMediaSource(picture) else linkedPicture(sources, picture, link)
                    // The picture side leads: a merged source publishes its
                    // first source's item as the playing one, and the player
                    // reads video mode off that item's address — led by the
                    // audio side, the item would read as a plain song and the
                    // switch would settle straight back off.
                    return androidx.media3.exoplayer.source.MergingMediaSource(
                        /* adjustPeriodTimeOffsets = */ false,
                        /* clipDurations = */ link != null && link.pictureMs() >= link.songMs,
                        videoSide, audioSide,
                    )
                }
                if (!isYouTubeId(id) || Podcasts.isEpisode(id) || externalStreamKeyOf(uri) != null ||
                    uri.getQueryParameter("fallback") == "youtube") return sources.createMediaSource(mediaItem)
                val token = java.util.UUID.randomUUID().toString()
                val tagged = uri.buildUpon().appendQueryParameter("startup", token).build()
                // Lossless for the song playing now, and for the next two readied ahead with Preload
                // upcoming songs on (see prefetchAhead): any other song ExoPlayer opens early starts on
                // YouTube or JioSaavn, and its FLAC is fetched once it plays (scheduleUpgrade).
                val selection = StartupSelection(mediaItem.toSong(), uri, losslessNow = { nowPlayingId.let { it == null || it == id } || id in losslessAhead })
                // Selection wraps the cache, so external audio never enters a YouTube cache entry.
                val choosing = ResolvingDataSource.Factory(cached) { spec ->
                    choices.begin(token, selection)
                    val resolved = runBlocking { selection.resolve(spec) }
                    scope.launch {
                        stats.update(); loudness.applyGain()
                        if (selection.selected?.let(::externalStreamKeyOf) == null) lookAgainPreloaded(token, mediaItem)
                    }
                    resolved
                }
                return FineLoadingSources(SchemeRoutingDataSource.Factory(choosing, direct))
                    .createMediaSource(mediaItem.buildUpon().setUri(tagged).build())
            }
        }

        // The main player and the bridge decode the same way: the bridge used to
        // take the phone's default FLAC decoder, which some phones can't play
        // add-on FLAC with, so the swap to it failed and the song stayed on YouTube.
        fun renderersFor(effects: DspAudioProcessor, exclusive: Boolean, allowFloat: Boolean = true, meterLevels: Boolean = false) = object : DefaultRenderersFactory(context) {
            // The main player measures its song's bitrate from the audio (see MeasuredBitrate); the others don't.
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                if (!exclusive) super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                else out.add(MeasuringAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink))
                // Dolby Digital and Dolby Digital Plus (Atmos's 5.1 or 7.1 bed) on phones with no
                // Dolby decoder of their own. After the platform's renderer, so the phone's own
                // decoder, or passing the stream to a receiver over HDMI, still comes first.
                out.add(androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
            }
            init {
                setEnableDecoderFallback(true)
                setMediaCodecSelector { mime, secure, tunneling ->
                    val selector = if (mime == "audio/flac") androidx.media3.exoplayer.mediacodec.MediaCodecSelector.PREFER_SOFTWARE
                    else androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                    selector.getDecoderInfos(mime, secure, tunneling).filterNot {
                        mime == "audio/flac" && LosslessAudioPolicy.unsafeFlacDecoder(it.name)
                    }
                }
            }
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = com.opentune.playback.dsp.PrecisionAudioSink(
                // The effects run in the precision sink, on float samples, not in Media3's chain.
                // Float is always allowed through; the precision sink decides, song by song, whether to use it.
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    .setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain())
                    .apply {
                        // Only the main player takes the DAC exclusively: the bridge opening its
                        // own output would switch the DAC under the song that's playing.
                        // OpenTune's own bit-perfect outputs first (USB driver, exclusive built-in DAC),
                        // then Android 14's USB path, then Android's usual output.
                        if (exclusive) setAudioOutputProvider(com.opentune.playback.nativeout.NativeOutputProvider(ExclusiveUsbOutputProvider(
                            androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context).build())))
                    }
                    .build(),
                effects,
                // Float where asked for, and for an exclusive USB DAC whenever the song has more
                // than 16 bits: float carries 24-bit samples exactly, and they go out whole.
                // Not while the song is stretched in time: Media3 changes speed and pitch and skips
                // silence only on 16-bit output, and on float it quietly plays at normal speed. The effects still run on float before that.
                floatWanted = { source ->
                    allowFloat && !outputs.stretching() && (
                            AppSettings.playback.value.floatOutput ||
                                    ((BitPerfectUsb.wanted || com.opentune.playback.nativeout.NativeOutputProvider.mode.let {
                                        it == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT || it == com.opentune.data.settings.BitPerfectOutput.BUILT_IN ||
                                                it == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK
                                    }) && source != C.ENCODING_PCM_16BIT && source != C.ENCODING_PCM_8BIT)
                            )
                },
                meterLevels = meterLevels,
            )
        }
        val renderers = renderersFor(dsp, exclusive = true, meterLevels = true)

        // Start as soon as a little audio is in: the defaults wait for 2.5 s,
        // which is video-sized caution. A stream starts after half a second buffered
        // and a local file after a quarter second.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(30_000, FAR_BUFFER_MS, 500, 2_000)
            .setBufferDurationsMsForLocalPlayback(5_000, FAR_BUFFER_MS, 250, 500)
            // The byte ceiling decides, not the time one: a whole song at CD
            // quality, a couple of minutes at 24-bit/96 kHz, so a fetched track is
            // fetched once and seeks within it are instant. 8 MB held only about
            // 15 s of hi-res FLAC, and any dip in the connection stalled it.
            .setTargetBufferBytes(FAR_BUFFER_BYTES)
            // However heavy the stream, at least the minimum time ahead is held.
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(BACK_BUFFER_MS, true)
            .build()

        val player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(qualitySources)
            .setLoadControl(
                LossyHoldBack(loadControl, LOSSY_AHEAD_MS * 1_000L, FLAC_AHEAD_MS * 1_000L,
                    flac = { item -> item.localConfiguration?.uri?.let { externalStreamKeyOf(choices.selectedUri(it)) } != null },
                    flacStartUs = FLAC_START_AHEAD_MS * 1_000L,
                    playing = { nowPlayingId },
                    whole = { wholeFlacAhead },
                    // Data saver: the song a couple of minutes ahead, the next its first seconds,
                    // and half a minute while paused. Each hold ends the request under it at once.
                    saving = com.opentune.data.DataPolicy::saving,
                    onHold = HangUpWhenIdle.Watch::held,
                ) { upgrade.searchingLossless },
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // On a watch, music waits for Bluetooth headphones rather than playing from
            // its speaker, and Wear OS offers to connect some. Other devices are unaffected.
            .setSuppressPlaybackOnUnsuitableOutput(true)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioMimeTypes("audio/flac", "audio/alac", "audio/raw").build()
        // A silent, never-playing copy of the player for upgrades: it loads the
        // better stream from where the song is, through the same sources and
        // so into the same cache, and the swap then reads what it fetched.
        swap.auditionPlayer = {
            ExoPlayer.Builder(context, renderersFor(bridgeDsp, exclusive = false))
                .setMediaSourceFactory(qualitySources)
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMsForStreaming((StreamSwap.AUDITION_AHEAD_MS + 10_000).toInt(), (StreamSwap.AUDITION_AHEAD_MS + 20_000).toInt(), 500, 1_000)
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build(),
                )
                .build()
                .apply { volume = 0f; playWhenReady = false }
        }
        player.addListener(playerListener)
        player.addAnalyticsListener(PipelineTelemetry)

        val effects = SoundEffects(player)
        soundEffects = effects
        scope.launch { AppSettings.sound.collect(effects::apply) }
        scope.launch {
            combine(AppSettings.equalizer, AppSettings.sound, AppSettings.playback, BitPerfectUsb.status, outputs.volumeTick) { eq, sound, pb, bp, _ ->
                // Bit-perfect means nothing but the volume touches the samples.
                if (bp is BitPerfectUsb.Status.Active) {
                    DspParams(outputGainDb = outputs.audioManager?.let(BitPerfectUsb::softwareGainDb) ?: 0f)
                } else {
                    // Saving an output's settings (OutputEqualizer) doesn't change the sound.
                    DspParams(eq.forSound(), sound.bassBoost, pb.spatialAudio, pb.clarity, eightDPeriod = sound.eightD.periodSeconds, spacePeriod = sound.space.periodSeconds)
                }
            }.distinctUntilChanged().collect { dsp.params = it; bridgeDsp.params = it; tailDsp.params = it }
        }
        scope.launch {
            AppSettings.playback.map { it.skipSilence }.distinctUntilChanged().collect { player.skipSilenceEnabled = it }
        }
        networkWatch()
        // Data saver coming on or off (the network, Android's Data Saver, the setting): what's
        // readied ahead follows at once. The player's buffer asks it each time, so needs nothing.
        scope.launch(Dispatchers.Main) { com.opentune.data.DataPolicy.now.drop(1).collect { updatePreload() } }
        PreloadPlanner.attach(preloadHost)
        // Turning autoplay back on near the end of the queue should fetch now,
        // not at the next track change.
        scope.launch {
            AppSettings.playback.map { it.autoplay to it.recommender }.distinctUntilChanged().collect {
                radio.startOver()
            }
        }
        scope.launch {
            combine(
                AppSettings.playback.map { it.pauseListeningHistory to it.listeningHistoryTarget }.distinctUntilChanged(),
                com.opentune.data.account.AccountStore.accounts.map { list -> list.firstOrNull { it.active }?.id }.distinctUntilChanged(),
            ) { policy, account -> policy to account }.distinctUntilChanged().drop(1).collect {
                listening.startAccountOver()
            }
        }
        scope.launch { listening.track(player) }
        scope.launch {
            AppSettings.playback.map { listOf(it.losslessStreaming, it.losslessWifiOnly, it.losslessOffSpeaker, it.losslessHiRes, it.jioSaavnQuality, it.qobuzRelayUrl, it.wifiQuality, it.mobileQuality) }
                .distinctUntilChanged().collect { upgrade.recheck(player) }
        }
        scope.launch {
            AppSettings.playback.map { Triple(it.loudnessNormalization, it.normalizeOnSpeaker, it.volumeLevel) }.distinctUntilChanged().collect { loudness.applyGain() }
        }
        scope.launch {
            AppSettings.playback.map { Triple(it.preloadUpcoming, it.preloadBoostOnWifi, it.losslessPreload) }.distinctUntilChanged().collect { (preload, _, _) ->
                updatePreload(player)
                // Off, nothing more is looked up or fetched for songs ahead; on again, they're readied now.
                if (preload) prefetchAhead() else stopReadyingAhead()
            }
        }

        scope.launch { runSleepTimer(player) }
        scope.launch {
            AppSettings.playback.map { it.systemEffects }.distinctUntilChanged().collect { loudness.openEffectSession(player.audioSessionId) }
        }
        // The Discord card follows the song, its place and whether it's playing.
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED,
                    )
                ) tellDiscord(p)
            }
        })
        // While a song plays, the card is re-anchored on a slow beat: Discord
        // runs its bar from the last timestamps it was given, and over a long
        // song those would otherwise drift from the player's own place.
        scope.launch {
            while (true) {
                delay(DISCORD_REANCHOR_MS)
                if (player.isPlaying) tellDiscord(player)
            }
        }
        crossfade = Crossfade(
            scope = scope,
            main = player,
            newTail = {
                // 16-bit, so the tempo matching a mix asks of it is heard (float output ignores speed).
                val tail = ExoPlayer.Builder(context, renderersFor(tailDsp, exclusive = false, allowFloat = false))
                    .setMediaSourceFactory(qualitySources)
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                        /* handleAudioFocus= */ false,
                    )
                    .build()
                // Silence skipped as the main player skips it: otherwise the song coming in played
                // its quiet intro as a gap the main player wouldn't have, and at the hand-over the
                // two copies, one skipping and one not, drifted apart and a moment was heard twice.
                tail.skipSilenceEnabled = AppSettings.playback.value.skipSilence
                tailDsp.bassGain = 1f
                tailDsp.restGain = 1f
                // Its silence heard as it's decoded, as the main player's is: a blend never fades
                // the outgoing song out over the next one's silent start.
                tailDsp.meter = true
                // Its own audio session, with the loudness gain of the song it carries in: the
                // same gain the main player gives that song, so the level holds at the hand-over.
                val session = androidx.media3.common.util.Util.generateAudioSessionIdV21(context)
                tail.setAudioSessionId(session)
                var enhancer: LoudnessEnhancer? = null
                val level = {
                    val mb = tail.currentMediaItem?.let(loudness::gainFor)
                    if (mb != null) {
                        val e = enhancer ?: runCatching { LoudnessEnhancer(session) }.getOrNull()?.also { enhancer = it }
                        e?.let { runCatching { it.setTargetGain(mb); it.enabled = true } }
                    } else {
                        enhancer?.let { runCatching { it.enabled = false } }
                    }
                    Unit
                }
                val effects = AppSettings.playback.value.systemEffects && loudness.effectsOpen
                if (effects) sendBroadcast(
                    Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                        .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
                        .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                        .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC),
                )
                Crossfade.Tail(
                    tail,
                    bass = { b, r ->
                        tailDsp.bassGain = b
                        tailDsp.restGain = r
                    },
                    level = level,
                    silentMs = { tailDsp.meterRate.takeIf { it > 0 }?.let { rate -> tailDsp.silentFrames * 1000 / rate } ?: 0L },
                    heardSilentMs = { tailDsp.heardSilentMs },
                ) {
                    tail.release()
                    tailDsp.bassGain = 1f
                    tailDsp.restGain = 1f
                    runCatching { enhancer?.release() }

                    if (effects) sendBroadcast(
                        Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
                            .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
                            .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName),
                    )
                }
            },
            sameStream = ::sameStream,
            analysisUri = ::analysisUri,
            analyzer = com.opentune.playback.mix.MixAnalyzer(
                performance = { AppSettings.playback.value.automixPerformance },
                // How each song read for a blend sounds, kept for the queue's choices (see QueueEngine).
                heard = { uri, traits ->
                    videoIdOf(uri)?.takeUnless { Podcasts.isEpisode(it) }?.let { com.opentune.data.reco.SongTraitStore.add(it, traits) }
                },
                reader = { uri, network ->
                    val id = videoIdOf(uri)
                    if (id == null) listOf(direct)
                    else buildList {
                        // The song cache first: what's been played or preloaded is there.
                        for (key in listOfNotNull(cacheKeyOf(uri), uri.toString()).distinct()) {
                            add(
                                androidx.media3.datasource.cache.CacheDataSource.Factory()
                                    .setCache(AudioCache.get(context))
                                    .setCacheKeyFactory { key }
                                    .setUpstreamDataSourceFactory(null),
                            )
                        }
                        // Then the network, into the same cache, YouTube's stream or a FLAC alike: the end
                        // of the song playing (a FLAC is fetched only half a minute to a minute ahead, so
                        // its end often isn't in yet when it's read) and the next song's first half minute
                        // (under Data saver only its first 10 s are fetched ahead). The player then plays
                        // those bytes from the cache.
                        if (network && !Podcasts.isEpisode(id)) add(cached)
                    }
                },
            ).also { mixAnalyzer = it },
            mainBass = { b, r ->
                dsp.bassGain = b
                dsp.restGain = r
            },

            // Only a swap under way holds a mix back; a search for a better stream doesn't.
            busy = { swap.swapping },
            silentMs = { dsp.meterRate.takeIf { it > 0 }?.let { rate -> dsp.silentFrames * 1000 / rate } ?: 0L },
            heardSilentMs = { dsp.heardSilentMs },
            levelled = { a, b -> loudness.gainFor(a) != null && loudness.gainFor(b) != null },
            durationOf = { it.toSong().durationMillis() },
            beforeMix = {
                if (upgrade.active && !swap.swapping) {
                    upgrade.cancel()
                    NerdStats.onUpgrade(null)
                }
            },
            held = { castMirror?.active == true },
        ).also { it.start() }
        // Fades on pause, play and skip: only where this app sets the volume itself.
        val fades = TransportFades(
            scope, player,
            canFade = {
                !BitPerfectUsb.active && castMirror?.active != true && crossfade?.blending != true &&
                        !swap.swapping
            },
            blend = { target, ms, fallback -> crossfade?.blendSkip(target, ms, fallback) == true },
        )
        transportFades = fades
        dsp.meter = true
        // Casting: the device follows this player while one is connected.
        castMirror = CastMirror(context, player, scope)
        com.opentune.playback.pace.PaceKeeper(
            context, player, scope,
            setSpeed = effects::setPace,
            busy = { crossfade?.blending == true || PlaybackRequests.switchingStream },
            casting = { castMirror?.active == true },
            readOpening = { uri -> mixAnalyzer?.opening(uri) != null },
            readMiddle = { uri, duration -> mixAnalyzer?.traits(uri, duration) },
            uriOf = ::analysisUri,
        ).start()
        scope.launch {
            com.opentune.cast.Cast.session.map { it?.receiver }.distinctUntilChanged().collect { r ->
                if (r != null) castMirror?.attach(r) else castMirror?.detach()
            }
        }
        scope.launch {
            com.opentune.data.addons.AddonStore.revision.collect { revision ->
                // Searched again at once, the misses forgotten, but quietly: not as if asked from the menu.
                // A song already on a verified FLAC from an add-on still allowed is left on it: asking
                // every add-on again moments after they answered only got them rate limiting.
                if (revision > 0 && !upgrade.playingAllowedLossless()) upgrade.schedule(force = true, asked = false, quiet = true)
            }
        }
        scope.launch { PlaybackRequests.upgrade.collect { upgrade.schedule(force = true) } }
        scope.launch { PlaybackRequests.revert.collect { upgrade.revert() } }
        scope.launch { PlaybackRequests.videoMode.collect { (id, on) -> switchVideo(id, on) } }
        // Another video size chosen: the playing video item is built again on it where it
        // stands, with the song's audio on the same rendition (see audioUriFor), the way a
        // stall step-down rebuilds it.
        scope.launch {
            PlaybackRequests.videoQuality.collect { id ->
                val player = mediaSession?.player as? ExoPlayer ?: return@collect
                val item = player.currentMediaItem ?: return@collect
                if (item.mediaId != id) return@collect
                val uri = item.localConfiguration?.uri ?: return@collect
                if (!isVideoUri(uri) && !isVideoOnlyUri(uri)) return@collect
                autoVideoOnly.remove(id)
                val height = videoHeightFor(id)
                if (videoHeightOf(uri) == height) return@collect
                val index = player.currentMediaItemIndex
                val position = player.currentPosition
                val playing = player.playWhenReady
                swap.swappingTo = id
                launch { delay(4_000); if (swap.swappingTo == id) swap.swappingTo = null }
                player.replaceMediaItem(index, item.buildUpon().setUri(videoStreamUri(id, height = height)).build())
                if (position > 0) player.seekTo(index, position)
                player.prepare()
                if (playing) player.play()
            }
        }
        scope.launch { upgrade.guard() }
        scope.launch { PlaybackRequests.picked.collect(upgrade::picked) }
        scope.launch { ExternalStreams.improved.collect(upgrade::improved) }

        outputs.start()

        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            com.opentune.data.AppHooks.openApp(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        mediaSession = MediaLibrarySession.Builder(this, FadingSessionPlayer(player, fades) { mediaSession?.controllerForCurrentRequest != null }, sessionCallback)
            .setSessionActivity(sessionActivity)
            .apply { PlaybackHooks.sessionArtwork?.let { setBitmapLoader(it(this@PlaybackService)) } }
            .build()
        // Another of the person's devices playing (Connect): the notification shows and controls that one.
        scope.launch { com.opentune.data.connect.Connect.controlling.collect { remote.show(it, sessionActivity) } }
        // On the watch, controlling another device keeps Connect going with the app closed, so its
        // media controls (tile, wrist raise, headphone buttons) still reach that device.
        if (PlaybackHooks.keepRemote) scope.launch {
            com.opentune.data.connect.Connect.controlling.map { it?.state?.playing == true }.distinctUntilChanged().collect { on ->
                connectKeeper.remotePlaying(on)
            }
        }
        scope.launch {
            com.opentune.data.connect.Connect.keepInBackground.drop(1).collect { connectKeeper.settingChanged() }
        }
        // Earlier versions posted the song as a Live Update on its own channel. That's
        // gone; clear the channel so it doesn't linger in the phone's settings.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            getSystemService(android.app.NotificationManager::class.java)?.run {
                cancel(7_160)
                deleteNotificationChannel("live_update")
            }
        }
        // Likes changed anywhere (the app, the widget) show on the heart at once.
        scope.launch { LibraryStore.liked.collect { refreshButtons() } }
        scope.launch { skipDisliked(player) }

        restoreQueue(player)
        scope.launch { keepQueueSaved(player) }
        scope.launch { releaseWhenIdle(player) }
        scope.launch { pauseForCalls(player) }
    }

    /**
     * Pauses for a phone or internet call and plays on after it (see [CallHold]). The phone is
     * only looked at while there's music to pause, or a pause to undo.
     */
    private suspend fun pauseForCalls(player: ExoPlayer) {
        playWhenReadyFlow(player).collectLatest { wanted ->
            if (!wanted && !callHold.holding) {
                callHold.forget()
                return@collectLatest
            }
            while (player.playWhenReady || callHold.holding) {
                lookForCall(player)
                delay(CALL_LOOK_MS)
            }
        }
    }

    /** One look at the phone, and what [callHold] makes of it. */
    private fun lookForCall(player: ExoPlayer) {
        when (callHold.look(callHere(), player.playWhenReady, SystemClock.elapsedRealtime())) {
            CallHold.Action.PAUSE -> {
                Log.i(TAG, "A call began; pausing until it ends")
                player.pause()
            }
            CallHold.Action.RESUME -> if (player.mediaItemCount > 0) {
                Log.i(TAG, "The call ended; resuming")
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
            CallHold.Action.NONE -> Unit
        }
    }

    /** On a call that has this phone's sound. While casting, the sound is on another device: left as it was. */
    private fun callHere(): Boolean = outputs.inCall() && castMirror?.active != true

    /** The song whose sound output last failed, and how many times it has been tried again. */
    private var outputTries: Pair<String, Int> = "" to 0
    private var outputRetry: Job? = null

    /**
     * Keeps the song, and its place, when the sound output fails or a call is on (see
     * [OutputFailure]); true when that's all there is to do about [error]. Nothing is prepared
     * during a call: that asks for audio focus, which Media3 takes as given (see [CallHold]),
     * and the song set off again into an output it couldn't have.
     */
    private fun keepThroughOutputFailure(player: ExoPlayer, error: PlaybackException): Boolean {
        // The error can come before the next look has noticed the call.
        if (player.playWhenReady) lookForCall(player)
        val id = player.currentMediaItem?.mediaId ?: return false
        val tries = if (outputTries.first == id) outputTries.second else 0
        return when (OutputFailure.decide(OutputFailure.of(error), callHold.holding, callHere(), tries)) {
            OutputFailure.Action.HOLD -> {
                Log.w(TAG, "Keeping $id until the call ends, after ${error.errorCodeName}")
                holdForCall(player)
                true
            }
            OutputFailure.Action.RETRY -> {
                Log.w(TAG, "The sound output failed on $id (${error.errorCodeName}); trying it again (${tries + 1})")
                outputTries = id to tries + 1
                outputRetry?.cancel()
                outputRetry = scope.launch {
                    delay(OutputFailure.RETRY_DELAYS_MS[tries])
                    if (player.currentMediaItem?.mediaId != id || player.playerError == null) return@launch
                    // A call can take the output a moment before the phone says there's one.
                    if (callHold.holding || callHere()) holdForCall(player) else player.prepare()
                }
                true
            }
            OutputFailure.Action.PASS -> false
        }
    }

    /** Paused until the call ends; a song paused by hand is only left as it is. */
    private fun holdForCall(player: ExoPlayer) {
        if (!player.playWhenReady) return
        callHold.hold(SystemClock.elapsedRealtime())
        player.pause()
    }

    /** Ringing, or on a phone or internet call. */


    /**
     * Paused for a while, the player is stopped: it stops buffering ahead, lets go of its
     * decoders and connections, and the checks in this service have nothing to do. The queue
     * and the position stay, and Play prepares it again. Left prepared, a paused player kept
     * fetching audio and the app stayed busy in the background for hours after listening.
     */
    private suspend fun releaseWhenIdle(player: ExoPlayer) {
        playWhenReadyFlow(player).collectLatest { wanted ->
            if (wanted) return@collectLatest
            delay(IDLE_RELEASE_MS)
            val state = player.playbackState
            if (!player.playWhenReady && (state == Player.STATE_READY || state == Player.STATE_BUFFERING)) {
                Log.i(TAG, "Paused for ${IDLE_RELEASE_MS / 60_000} minutes; stopping the player until Play")
                upgrade.cancel()
                player.stop()
            }
        }
    }

    /**
     * A song disliked anywhere (the app, the notification, a car) stops being
     * heard: if it's playing it's skipped, and the copies of it still to come
     * leave the queue. Songs already played stay, so going back still works.
     */
    private suspend fun skipDisliked(player: ExoPlayer) {
        var before: Set<String>? = null
        LibraryStore.disliked.collect { now ->
            val fresh = before?.let { now - it }.orEmpty()
            before = now
            if (fresh.isEmpty()) return@collect
            // A guest's queue mirrors the host's: it asks the host to skip, and changes nothing here.
            if (com.opentune.data.together.Together.room.value?.following == true) {
                if (player.currentMediaItem?.mediaId in fresh) com.opentune.data.together.Together.intercept(com.opentune.data.together.Together.Control.Next)
                return@collect
            }
            val current = player.currentMediaItemIndex
            for (i in player.mediaItemCount - 1 downTo current + 1) {
                if (player.getMediaItemAt(i).mediaId in fresh) player.removeMediaItem(i)
            }
            if (player.currentMediaItem?.mediaId in fresh && !com.opentune.data.together.Together.intercept(com.opentune.data.together.Together.Control.Next)) {
                if (player.hasNextMediaItem()) player.seekToNextMediaItem() else player.pause()
            }
        }
    }

    /**
     * Puts back the queue from last time, paused where it was left and not
     * prepared: nothing is fetched until play is pressed.
     */
    private fun restoreQueue(player: ExoPlayer) {
        if (player.mediaItemCount > 0) return
        val saved = QueueStore.load() ?: return
        val items = saved.songs.mapIndexed { i, ref ->
            ref.toSong().copy(queueTier = saved.tiers?.getOrNull(i) ?: QueueTier.CONTEXT, queueSource = saved.source).toMediaItem()
        }
        // A saved queue with no songs in it has no index to start at.
        if (items.isEmpty()) return
        player.setMediaItems(items, saved.index.coerceIn(items.indices), saved.positionMs.coerceAtLeast(0))
        player.shuffleModeEnabled = saved.shuffle
        player.repeatMode = saved.repeat
    }

    /**
     * With the whole queue on repeat, songs queued by hand play once: when a
     * song of the list comes round, the ones already played leave.
     */
    private fun dropPlayedHandQueued() {
        val player = mediaSession?.player ?: return
        if (player.repeatMode != Player.REPEAT_MODE_ALL || player.shuffleModeEnabled) return
        val tiers = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).queueTier }
        QueueTimeline.playedUser(tiers, player.currentMediaItemIndex).asReversed().forEach(player::removeMediaItem)
    }

    /**
     * Saves the queue a few seconds after it changes, and the place of a song playing on once a
     * minute (see [QueueStore.due]); the service saves it once more when it closes.
     */
    private suspend fun keepQueueSaved(player: ExoPlayer) {
        var last: QueueStore.Saved? = null
        var touched = true
        var savedAt = 0L
        val watch = object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                    )
                ) touched = true
            }
        }
        player.addListener(watch)
        try {
            while (true) {
                delay(QUEUE_SAVE_MS)
                if (!QueueStore.due(touched, player.isPlaying, SystemClock.elapsedRealtime() - savedAt)) continue
                touched = false
                savedAt = SystemClock.elapsedRealtime()
                if (player.mediaItemCount == 0) {
                    // The player was emptied — dismissed, or the queue cleared:
                    // forget the saved queue, or the next start brings it back.
                    if (last != null) {
                        last = null
                        withContext(Dispatchers.IO) { QueueStore.clear() }
                    }
                    continue
                }
                val saved = savedQueue(player)
                if (saved == last) continue
                last = saved
                withContext(Dispatchers.IO) { QueueStore.save(saved) }
            }
        } finally {
            player.removeListener(watch)
        }
    }

    /** The queue as [QueueStore] keeps it: the songs, each one's part of the queue, the place, shuffle and repeat. */
    private fun savedQueue(player: Player): QueueStore.Saved {
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val tiers = items.map { it.queueTier }
        return QueueStore.Saved(
            items.map { SongRef.of(it.toSong()) }, player.currentMediaItemIndex, player.currentPosition,
            source = items.getOrNull(player.currentMediaItemIndex)?.queueSource ?: items.firstNotNullOfOrNull { it.queueSource },
            tiers = tiers.takeIf { t -> t.any { it != QueueTier.CONTEXT } },
            shuffle = player.shuffleModeEnabled,
            repeat = player.repeatMode,
        )
    }

    /**
     * Pauses at the time the sleep timer names, or at the end of the current
     * track (ExoPlayer's own pause-at-end, so it lands on the boundary).
     */
    private suspend fun runSleepTimer(player: ExoPlayer) {
        SleepTimer.state.collectLatest { state ->
            player.pauseAtEndOfMediaItems = state is SleepTimer.State.EndOfTrack
            try {
                when (state) {
                    is SleepTimer.State.At -> {
                        // Winding down: the volume eases away over the last few minutes.
                        val fadeMs = SleepTimer.fadeMsFor(state.endsAtMs - state.startedAtMs)
                        while (true) {
                            val left = state.endsAtMs - System.currentTimeMillis()
                            if (left <= 0) break
                            if (AppSettings.playback.value.sleepWindDown && left < fadeMs) {
                                val f = 1f - left.toFloat() / fadeMs
                                com.opentune.playback.dsp.DspAudioProcessor.masterGain = SleepTimer.gainAt(f)
                                SleepTimer.setWindDown(f)
                                delay(200)
                            } else {
                                // Wind-down turned off partway through the fade: the volume comes back.
                                if (com.opentune.playback.dsp.DspAudioProcessor.masterGain != 1f) {
                                    com.opentune.playback.dsp.DspAudioProcessor.masterGain = 1f
                                    SleepTimer.setWindDown(0f)
                                }
                                delay(minOf(left - fadeMs, 1_000L).coerceAtLeast(50))
                            }
                        }
                        player.pause()
                        SleepTimer.cancel()
                    }
                    SleepTimer.State.EndOfTrack -> {
                        // The last seconds of the song fade out, then pauseAtEndOfMediaItems pauses.
                        val stopped = scope.launch { playWhenReadyFlow(player).first { !it } }
                        // A timer turned off or changed first takes its watch on the player with it.
                        try {
                            while (stopped.isActive) {
                                val left = player.duration - player.currentPosition
                                if (AppSettings.playback.value.sleepWindDown && player.duration > 0 && left in 0 until END_FADE_MS) {
                                    val f = 1f - left.toFloat() / END_FADE_MS
                                    com.opentune.playback.dsp.DspAudioProcessor.masterGain = SleepTimer.gainAt(f)
                                    SleepTimer.setWindDown(f)
                                } else if (com.opentune.playback.dsp.DspAudioProcessor.masterGain != 1f) {
                                    // Out of the last seconds again (a skip to the next song, a seek back, wind-down
                                    // turned off): full volume. The fade held where it was, and the song skipped to
                                    // played through as quietly as the last one had got.
                                    com.opentune.playback.dsp.DspAudioProcessor.masterGain = 1f
                                    SleepTimer.setWindDown(0f)
                                }
                                delay(200)
                            }
                        } finally {
                            stopped.cancel()
                        }
                        SleepTimer.cancel()
                    }
                    SleepTimer.State.Off -> Unit
                }
            } finally {
                com.opentune.playback.dsp.DspAudioProcessor.masterGain = 1f
                SleepTimer.setWindDown(0f)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession

    /** While another device plays, the phone's own paused song doesn't take the notification back. */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (remote.showing && session === mediaSession && !startInForegroundRequired) return
        super.onUpdateNotification(session, startInForegroundRequired)
        // The stand-in (see PlayingHereNotice) goes once the real notification is up in the
        // foreground, or once there's nothing playing for it to stand in for.
        val foreground = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && foregroundServiceType != 0
        if (foreground || !session.player.playWhenReady) PlayingHereNotice.cancel(this)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player ?: return
        if (AppSettings.playback.value.stopOnTaskRemoved) {
            player.pause()
            player.stop()
            // The Discord session closes here, while the process is certainly
            // alive: a swipe from recents can kill it without onDestroy ever
            // running, and a socket left to die on its own keeps the card up
            // until Discord's heartbeat gives up on it, a minute or more.
            com.opentune.data.discord.DiscordRpc.closeSession()
            stopSelf()
            return
        }
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            com.opentune.data.discord.DiscordRpc.closeSession()
            stopSelf()
        }
    }

    override fun onDestroy() {
        // The card comes down with the service, and the session closes with it,
        // now: a socket left to die on its own keeps the card up until Discord's
        // heartbeat gives up on it, the best part of a minute.
        com.opentune.data.discord.DiscordRpc.closeSession()
        PreloadPlanner.detach(preloadHost)
        PlayingHereNotice.cancel(this)
        connectKeeper.release()
        ExternalStreams.playing(null, null)
        // As the queue is saved while it plays, with shuffle, repeat and the songs queued by hand:
        // saved bare here, the last save before the app closed lost them all.
        (mediaSession?.player as? ExoPlayer)?.takeIf { it.mediaItemCount > 0 }?.let { p -> QueueStore.save(savedQueue(p)) }
        com.opentune.data.AppHooks.onPlayerStopped(this)
        transportFades?.release()
        transportFades = null
        crossfade?.release()
        crossfade = null
        castMirror?.detach(resume = false)
        castMirror = null
        loudness.closeEffectSession()
        listening.finish()
        // The listen just finished, and anything else not yet saved, before the process goes.
        com.opentune.data.Core.flush()
        loudness.release()
        outputs.stop()
        networkCallback?.let { cb -> runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        BitPerfectUsb.setWanted(false)
        scope.cancel()
        choices.clear()
        soundEffects?.release()
        soundEffects = null
        remote.release()
        mediaSession?.run {
            player.removeListener(playerListener)
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    /**
     * Started by a home-screen widget's row (the hub): plays what it sent at once, with no screen
     * of the app opened. One song plays alone and its radio follows, as autoplay carries on after
     * any song; [PlaySongs.LIST_LIKED] plays the liked songs in a random order. It's a foreground start, as
     * the widget's play key is, and playing at once is what puts the service in the foreground.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Media3 handles its own (media keys, notification buttons) and passes over the rest.
        val handled = super.onStartCommand(intent, flags, startId)
        if (intent?.action != PlaySongs.ACTION) return handled
        val player = mediaSession?.player ?: return handled
        val songs = if (intent.getStringExtra(PlaySongs.EXTRA_LIST) == PlaySongs.LIST_LIKED) {
            // A new queue: nothing from a shuffle of the last one to put back.
            ShuffleMemory.before = null
            LibraryStore.liked.value.map { it.toSong() }.shuffledForListener().take(MAX_SENT_SONGS)
        } else {
            val ids = intent.getStringArrayExtra(PlaySongs.EXTRA_IDS).orEmpty()
            val titles = intent.getStringArrayExtra(PlaySongs.EXTRA_TITLES).orEmpty()
            val artists = intent.getStringArrayExtra(PlaySongs.EXTRA_ARTISTS).orEmpty()
            val thumbs = intent.getStringArrayExtra(PlaySongs.EXTRA_THUMBS).orEmpty()
            ids.take(MAX_SENT_SONGS).mapIndexed { i, id ->
                Song(id, titles.getOrNull(i).orEmpty(), artists.getOrNull(i).orEmpty(), thumbs.getOrNull(i)?.takeIf { it.isNotEmpty() })
            }
        }
        if (songs.isNotEmpty()) {
            player.setMediaItems(songs.map { it.toMediaItem() }, 0, 0L)
            player.prepare()
        }
        // With nothing sent (no liked songs any more), what's queued plays, so the start still
        // ends in the foreground.
        player.play()
        return handled
    }

    private fun refreshButtons() {
        mediaSession?.setMediaButtonPreferences(sessionCallback.mediaButtons())
        remote.refreshButtons()
        com.opentune.data.AppHooks.onPlayerChanged(this, mediaSession?.player)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            outputs.playChanged(playWhenReady, reason)
            // Headphones came out during a call: no playing on out loud after it.
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) callHold.release()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) {
                radio.noteQueued(player)
                // Songs added after the current one started (radio, Play next) get readied too.
                prefetchAhead()
            }
            // The app's shuffle reorders the queue rather than set a mode, so it shows as a queue change.
            val shuffleChanged = events.contains(Player.EVENT_TIMELINE_CHANGED) && UpcomingShuffle.isOn(player) != sessionCallback.shuffleShown
            if (shuffleChanged || events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                )
            ) {
                refreshButtons()
            } else if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                // A seek, a queue change, or the song's length now known: the widgets that show
                // the time or what's up next follow. They skip it when nothing they show changed.
                com.opentune.data.AppHooks.onPlayerChanged(this@PlaybackService, mediaSession?.player)
            }
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY)) {
                // The levels learn the new stretch's place from here, on the
                // player's own thread — the sink's thread may not ask it.
                com.opentune.playback.AudioLevels.notePosition(player.currentPosition * 1_000L)
            }
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    // Asked again as playback starts and ends, in case an earlier ask came to nothing,
                    // and as play resumes after a long pause, which stops the asking.
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                )
            ) {
                radio.extendIfNeeded()
                warmNeighbours()
                tellTelegram()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            nowPlayingId = mediaItem?.mediaId
            if (mediaItem?.mediaId != videoModeSongId) videoModeSongId = null
            // A video picked to play as a video (a Home video card): onto its picture as it starts.
            PlaybackRequests.takeStartAsVideo(mediaItem?.mediaId)?.let { id -> scope.launch { switchVideo(id, true) } }
            refreshArtistCredit(mediaItem)
            // The same song put onto its better stream: the swap that did it is
            // still running, waiting to bring the volume back up. A new upgrade
            // check here used to cancel it and leave every song after silent.
            val swapped = mediaItem != null && (mediaItem.mediaId == swap.swappingTo || mediaItem.mediaId == healingVideoTo)
            // A quality switch says what's playing once the new stream really is (see swapToUpgrade).
            if (!swapped) stats.update()
            loudness.applyGain()
            if (!swapped) {
                warmJob?.cancel()
                upgrade.schedule()
                prefetchAhead()
            }
            // After this callback, not inside it: the queue changes under it otherwise.
            if (!swapped) scope.launch(Dispatchers.Main) { dropPlayedHandQueued() }
            // Nothing but a blend or a swap turns the main player down; outside
            // one, a new song always starts at full level.
            (mediaSession?.player as? ExoPlayer)?.let { p ->
                if (!swapped && !swap.swapRamping && crossfade?.blending != true && transportFades?.active != true && p.volume < 1f) {
                    Log.w(TAG, "Player volume was left at ${p.volume}; back to full")
                    p.volume = 1f
                }
            }
            watchSegments(mediaItem)
            // A podcast episode, or anything else much longer than a song, picks up where it was left.
            mediaItem?.mediaId?.let { com.opentune.data.audiobooks.Audiobooks.resumeAt(it) ?: Podcasts.resumeAt(it) ?: com.opentune.data.library.ResumePoints.resumeAt(it) }?.let { at ->
                mediaSession?.player?.takeIf { it.currentPosition < RESUME_SLACK_MS }?.seekTo(at)
            }
            // The same song on a better stream is not a new listen.
            if (mediaItem != null && (mediaItem.mediaId == swap.swappingTo || mediaItem.mediaId == healingVideoTo)) {
                if (mediaItem.mediaId == swap.swappingTo) swap.swappingTo = null
                if (mediaItem.mediaId == healingVideoTo) healingVideoTo = null
                return
            }
            listening.finish()
            listening.start(mediaItem?.toSong(), mediaSession?.player?.isPlaying == true, mediaItem?.let(::analysisUri))
            // Only time starts meant to sound now, not a skip made while paused.
            startRequestedAt = if (mediaSession?.player?.playWhenReady == true) SystemClock.elapsedRealtime() else 0L
            // What of it was ready, and where it was started from (see PreloadPlanner.started).
            if (startRequestedAt > 0) mediaItem?.mediaId?.let {
                PreloadPlanner.started(it, fromQueue = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            }
            healVideoMode()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            connectKeeper.localPlaying(isPlaying)
            mediaSession?.player?.let { recovery.watchPlayed(it, isPlaying) }
            if (!isPlaying) mediaSession?.player?.let(listening::saveEpisodePosition)
            if (isPlaying && startRequestedAt > 0) {
                NerdStats.onStartup(SystemClock.elapsedRealtime() - startRequestedAt)
                mediaSession?.player?.currentMediaItem?.mediaId?.let { PreloadPlanner.sounded(it, SystemClock.elapsedRealtime() - startRequestedAt) }
                startRequestedAt = 0
            }
            if (isPlaying) {
                listening.sendNowPlaying()
                listening.resume()
            } else {
                listening.pause()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            recovery.watchStall(playbackState)
            recovery.watchVideoStall(playbackState)
            if (playbackState == Player.STATE_READY) {
                stats.update()
                healVideoMode()
                // The figure arrives with the stream; on a first play it's
                // only known once the track has resolved.
                loudness.applyGain()
                if (mediaSession?.player?.currentMediaItem?.localConfiguration?.uri?.let(::startupToken) != null && !upgrade.active) upgrade.schedule()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val format = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.let { g -> (0 until g.length).firstOrNull(g::isTrackSelected)?.let(g::getTrackFormat) } ?: return
            val item = mediaSession?.player?.currentMediaItem
            val rendition = item?.localConfiguration?.uri?.let(::externalStreamKeyOf)?.let { ExternalStreams.get(item.mediaId, it) }
            // During a replacement the tracks callback can still describe the old AAC/Opus
            // period. awaitUpgradeReady owns validation until the new decoder is ready.
            if (!swap.swapRamping && swap.swappingTo != item?.mediaId && rendition?.addonId != null && format.sampleMimeType != null &&
                format.sampleMimeType !in setOf("audio/flac", "audio/alac", "audio/raw")) {
                val rejectedItem = item ?: return
                val rejectedUri = rejectedItem.localConfiguration?.uri
                scope.launch {
                    val active = mediaSession?.player as? ExoPlayer ?: return@launch
                    if (swap.swapRamping || swap.swappingTo == rejectedItem.mediaId || active.currentMediaItem?.localConfiguration?.uri != rejectedUri) return@launch
                    val codec = active.audioFormat?.sampleMimeType ?: return@launch
                    if (active.playbackState != Player.STATE_READY || upgradeFormatReady(true, codec)) return@launch
                    recovery.recover(PlaybackException("Add-on returned a lossy track for a lossless request", null,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                }
                return
            }
            // The DAC follows the song's rate by itself: it's set as each song's output opens.
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            loudness.release()
            loudness.openEffectSession(audioSessionId)
            loudness.applyGain()
        }

        /** A radio station names the song on air (ICY); shown as the station's second line. */
        override fun onMetadata(metadata: androidx.media3.common.Metadata) {
            val player = mediaSession?.player ?: return
            val item = player.currentMediaItem ?: return
            if (!Radio.isRadio(item.mediaId)) return
            val onAir = (0 until metadata.length()).firstNotNullOfOrNull { i ->
                (metadata[i] as? androidx.media3.extractor.metadata.icy.IcyInfo)?.title?.trim()?.takeIf { it.isNotEmpty() }
            } ?: return
            if (item.mediaMetadata.artist?.toString() == onAir) return
            // Same URI, so ExoPlayer updates the item in place without rebuffering.
            player.replaceMediaItem(
                player.currentMediaItemIndex,
                item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setArtist(onAir).build()).build(),
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = mediaSession?.player?.currentMediaItem
            val external = item?.localConfiguration?.uri?.let(::externalStreamKeyOf) != null
            if (external) Log.e(TAG, "External playback failed: ${error.errorCodeName}")
            else Log.e(TAG, "Playback error on ${item?.mediaId}: ${error.errorCodeName}", error)
            recovery.recover(error)
        }
    }

    // ---- Blends and fades ---------------------------------------------------------

    private var crossfade: Crossfade? = null
    /** Reads songs' audio: for Automix's blends, and for how songs sound (see SongTraitStore). */
    private var mixAnalyzer: com.opentune.playback.mix.MixAnalyzer? = null
    private var transportFades: TransportFades? = null

    private val artistCredits = LinkedHashMap<String, com.opentune.data.model.Song>()
    private var artistCreditJob: Pair<String, Job>? = null

    /** Repair compilation placeholders using the watch entry for the same video, never a title guess. */
    private fun refreshArtistCredit(item: MediaItem?) {
        val id = item?.mediaId
        if (id != null && artistCreditJob?.let { it.first == id && it.second.isActive } == true) return
        artistCreditJob?.second?.cancel()
        if (item == null || id == null || !isYouTubeId(id) ||
            !com.opentune.data.model.isPlaceholderArtist(item.mediaMetadata.artist?.toString())) return
        artistCreditJob = id to scope.launch {
            // A metadata replacement must happen outside the player's transition callback.
            kotlinx.coroutines.yield()
            val credit = artistCredits[id] ?: try {
                com.opentune.data.MusicRepository.watchQueue(id).firstOrNull {
                    it.videoId == id && !com.opentune.data.model.isPlaceholderArtist(it.artist)
                }?.also {
                    if (artistCredits.size >= 128) artistCredits.remove(artistCredits.keys.first())
                    artistCredits[id] = it
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null } ?: return@launch
            val player = mediaSession?.player ?: return@launch
            val current = player.currentMediaItem?.takeIf { it.mediaId == id } ?: return@launch
            val corrected = current.withTrackArtistCredit(credit)
            if (corrected !== current) player.replaceMediaItem(player.currentMediaItemIndex, corrected)
        }
    }

    // ---- Music videos -------------------------------------------------------------

    /**
     * The address a song's audio was playing from when video mode took it
     * over, kept so the video's audio side and the way back both use that
     * very rendition: an upgraded song is never thrown back to its plain
     * track to be upgraded all over again.
     */
    @Volatile private var videoAudioStash: Pair<String, Uri>? = null

    /**
     * The song the user left in video mode, remembered while it stays the
     * current song. The mode is a fact about the song's playback, not about
     * one item instance: anything that rebuilds the item plain while it
     * plays — a repeat at its end, an error recovery, a queue rebuild —
     * is healed straight back (see healVideoMode). Forgotten the moment a
     * different song becomes current.
     */
    @Volatile private var videoModeSongId: String? = null

    /** The song a heal swap is carrying back to its video item, if one is in flight. */
    @Volatile private var healingVideoTo: String? = null

    /** Songs whose video failed at a chosen size this session: they stay on Auto until another size is chosen. */
    private val autoVideoOnly = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The picture size to build [id]'s video item for: the one chosen for this network, or Auto after it failed. */
    private fun videoHeightFor(id: String): Int =
        if (id in autoVideoOnly) com.opentune.data.innertube.VideoQuality.AUTO else com.opentune.data.innertube.VideoQuality.now()

    /**
     * Readies the songs coming up while this one plays, with Preload upcoming songs on, so each
     * starts on the best found instead of on YouTube and switching mid-song: JioSaavn for the
     * next [PREFETCH_AHEAD], and for the nearest [PREFETCH_LOSSLESS_AHEAD] their FLAC as well,
     * found ahead and started on when the song is reached (ExoPlayer opens the next song early,
     * so its file may begin downloading before it plays; nothing further ahead is). With the
     * setting off, nothing is looked up or fetched for a song before it plays: the playing song
     * still moves onto its FLAC once it's sounding (see [scheduleUpgrade]). Local, server and
     * downloaded songs are left alone.
     */
    private fun prefetchAhead() {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val preload = AppSettings.playback.value.preloadUpcoming
        val upcoming = upcomingItems(player)
        val plan = planQueue(player, upcoming)
        val songs = upcoming.map { it.toSong() }
        val wanted = aheadPlanned(
            songs, preload,
            allowed = SourceRegistry.eligible().mapTo(HashSet()) { it.tier },
            at = plan.sources,
        ) { song ->
            val uri = upcoming.firstOrNull { it.mediaId == song.videoId }?.localConfiguration?.uri
            isYouTubeId(song.videoId) && !Podcasts.isEpisode(song.videoId) && uri?.scheme != "file"
        }
        losslessAhead = wanted.filter { it.lossless }.mapTo(HashSet()) { it.id }
        aheadLookups.update(wanted, keep = player.currentMediaItem?.mediaId)
        if (preload) PreloadPlanner.queueLyrics(songs.filterIndexed { i, s -> i in plan.lyrics && isYouTubeId(s.videoId) })
        PreloadPlanner.poke()
    }

    /** The songs after the one playing, as far as the queue's preload reaches; none with Preload upcoming songs off. */
    private fun upcomingItems(player: ExoPlayer): List<MediaItem> =
        if (!AppSettings.playback.value.preloadUpcoming) emptyList()
        else player.upcomingPlayOrder().drop(1).take(maxOf(PREFETCH_AHEAD, PREFETCH_LOSSLESS_AHEAD)).map { player.getMediaItemAt(it) }

    /** What's readied for the songs ahead now (see [planQueue]). */
    @Volatile private var queuePlan = QueuePlan.NONE

    /**
     * Works out what's readied for the songs ahead, by how likely each is to be heard
     * ([PlayChance]): their JioSaavn and FLAC lookups, their stream addresses, their lyrics, and
     * how much of the next song ExoPlayer loads. Its buffer is set here when it changes.
     */
    private fun planQueue(player: ExoPlayer, upcoming: List<MediaItem> = upcomingItems(player)): QueuePlan {
        val pb = AppSettings.playback.value
        val plan = if (!pb.preloadUpcoming) QueuePlan.NONE else {
            val liked = LibraryStore.liked.value
            val history = PreloadHistory.of(History.records.value, liked) { liked.mapTo(HashSet()) { it.videoId } }
            val chances = upcoming.mapIndexed { i, item ->
                val song = item.toSong()
                PlayChance.inQueue(i, item.queueTier, history.of(song.videoId, song.artist))
            }
            PreloadSteps.forQueue(chances, unmetered = unmeteredAndFree(), boost = pb.preloadBoostOnWifi).also { plan ->
                if (plan != queuePlan) com.opentune.data.DebugLog.d("Preload", "Queue ahead: chances " +
                        chances.joinToString(" ") { "%.2f".format(it) } + "; " + plan.sources.entries.joinToString(", ") { (tier, at) -> "$tier at ${at.sorted()}" } + ", " +
                        "addresses at ${plan.warm.sorted()}, lyrics at ${plan.lyrics.sorted()}, next song's buffer ${plan.nextBufferUs / 1_000_000} s")
            }
        }
        val bufferChanged = plan.nextBufferUs != queuePlan.nextBufferUs
        queuePlan = plan
        if (bufferChanged && plan.nextBufferUs > 0) player.preloadConfiguration = ExoPlayer.PreloadConfiguration(plan.nextBufferUs)
        return plan
    }

    /** The song cache the player reads through, for [preloadHost] to fetch the start of a song into. */
    private var preloadCache: androidx.media3.datasource.cache.CacheDataSource.Factory? = null

    /** What [PreloadPlanner] needs of the player: whether the song playing needs the connection, and the song cache. */
    private val preloadHost = object : PreloadPlanner.Host {
        override suspend fun holds(): Boolean = withContext(Dispatchers.Main) {
            val p = mediaSession?.player as? ExoPlayer ?: return@withContext false
            val item = p.currentMediaItem ?: return@withContext false
            val token = item.localConfiguration?.uri?.let(::startupToken)
            val duration = p.duration
            PreloadGate.holds(
                choosing = token != null && choices.selected(token) == null,
                buffering = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady,
                playing = p.isPlaying,
                aheadMs = p.totalBufferedDuration,
                remainingMs = if (duration == C.TIME_UNSET) Long.MAX_VALUE else duration - p.currentPosition,
                slow = AppSettings.videoCeilingKbps() < PreloadGate.SLOW_KBPS * 7 / 10,
            )
        }

        override suspend fun playing(): Boolean = withContext(Dispatchers.Main) {
            (mediaSession?.player as? ExoPlayer)?.let { it.isPlaying || it.playWhenReady } == true
        }

        override suspend fun queued(): Set<String> = withContext(Dispatchers.Main) {
            val p = mediaSession?.player ?: return@withContext emptySet()
            (0 until p.mediaItemCount).mapTo(HashSet()) { p.getMediaItemAt(it).mediaId }
        }

        override fun keptWhole(videoId: String): Boolean {
            val cache = preloadCache?.cache ?: return false
            return cacheKeyOf(streamUri(videoId, false))?.let { AudioCache.holdsWhole(cache, it) } == true
        }

        override suspend fun fetchStart(song: com.opentune.data.model.Song, bytes: Long): Long {
            val factory = preloadCache ?: return 0L
            val id = song.videoId
            // The source the song would start on (see StartupSelection): JioSaavn found for it, or YouTube.
            val saavn = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX || ExternalStreams.allowed(false)
            val rendition = if (saavn) ExternalStreams.cached(id)?.takeIf { !it.lossless && it.mimeType == null } else null
            val uri = rendition?.let { externalStreamUri(id, it.key) } ?: streamUri(id, false)
            val spec = androidx.media3.datasource.DataSpec.Builder().setUri(uri).setPosition(0).setLength(bytes).build()
            var got = 0L
            val writer = androidx.media3.datasource.cache.CacheWriter(factory.createDataSource(), spec, null) { _, cachedBytes, _ -> got = cachedBytes }
            return withContext(Dispatchers.IO) {
                try {
                    kotlinx.coroutines.runInterruptible { writer.cache() }
                } catch (e: CancellationException) {
                    writer.cancel()
                    throw e
                }
                got
            }
        }
    }

    /** Preload upcoming songs turned off: the lookups for songs ahead are called off. */
    private fun stopReadyingAhead() {
        losslessAhead = emptySet()
        aheadLookups.cancelAll()
    }

    /**
     * The song the player is on, kept as it changes (before its source is opened) for the source
     * choice, which runs on ExoPlayer's loading thread and can't ask the player itself.
     */
    @Volatile private var nowPlayingId: String? = null

    /** The songs ahead readied in lossless (see [prefetchAhead]), which may start on their FLAC when opened early. */
    @Volatile private var losslessAhead: Set<String> = emptySet()

    /** The lookups for the songs ahead; a couple at a time, see [AheadLookups]. */
    private val aheadLookups by lazy {
        AheadLookups(scope, PREFETCH_SETTLE_MS, PREFETCH_AT_ONCE, Dispatchers.IO) { song, tiers ->
            readyAhead(song, tiers)
        }
    }

    /**
     * Gets [song] ready to start in its best quality: each source tier that
     * wants it is prepared independently. Their files aren't read again
     * here: the search read each one's start to verify it, and reading it once
     * more for every song ahead only used up the file servers' patience.
     */
    private suspend fun readyAhead(song: com.opentune.data.model.Song, tiers: Set<SourceTier>) {
        val blocks = ArrayList<suspend () -> Unit>()
        if (SourceTier.LOSSLESS in tiers && SourceRegistry.eligible(SourceTier.LOSSLESS).isNotEmpty()) blocks += {
            awaitForegroundLookup(song.videoId, { ExternalStreams.playingVideoId }, ExternalStreams::awaitingFirstLossless)
            val found = ExternalStreams.find(song, song.durationMillis(), beforePlayback = true, losslessOnly = true)
            if (found?.lossless == true) withContext(Dispatchers.Main) { startAheadOnLossless(song.videoId) }
        }
        // The high-bitrate source is readied for every song ahead, as it always was: its lookup
        // is cheap, and it joins the one the song's own start would run anyway.
        if (SourceRegistry.eligible(SourceTier.HIGH_BITRATE).isNotEmpty()) blocks += {
            ExternalStreams.findJioSaavn(song, song.durationMillis())
        }
        prefetchExternalSources(blocks)
    }

    /** How a queue item with [uri] was opened, for [aheadToStartOnFlac]. */
    private fun openedAs(uri: Uri?): AheadOpened {
        if (uri == null) return AheadOpened.NOT_YET
        if (externalStreamKeyOf(uri) != null) return AheadOpened.EXTERNAL
        val selected = startupToken(uri)?.let { choices.selected(it) } ?: return AheadOpened.NOT_YET
        return if (externalStreamKeyOf(selected) != null) AheadOpened.EXTERNAL else AheadOpened.YOUTUBE
    }

    /** Startup tokens of songs ahead already looked up again by [lookAgainPreloaded]. */
    private val lookedAgain = ConcurrentHashMap.newKeySet<String>()

    /**
     * A song ahead, readied in lossless, preloaded on YouTube with no FLAC on record: none found
     * yet, or the one found when the song before it began has expired (they're kept five minutes,
     * and a long song outlasts that). Its search goes out again, so a FLAC found still starts it,
     * through [startAheadOnLossless], instead of it starting on YouTube and switching mid-song.
     */
    private fun lookAgainPreloaded(token: String, item: MediaItem) {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val id = item.mediaId
        if (lookedAgain.size > 256) lookedAgain.clear()
        if (!lookAgainForFlac(playing = player.currentMediaItem?.mediaId == id,
                ahead = AppSettings.playback.value.preloadUpcoming && id in losslessAhead,
                losslessAllowed = ExternalStreams.allowed(true),
                firstForThisOpening = token !in lookedAgain, searching = aheadLookups.looking(id))) return
        lookedAgain += token
        aheadLookups.again(item.toSong())
    }

    /**
     * A song ahead whose FLAC turned up after ExoPlayer had already preloaded it. Preloading
     * opens the next song's source while this one plays (with the song cache, often within
     * its first seconds) and [StartupSelection] fixes the source at that moment, so the song
     * would start on YouTube and then switch to the FLAC mid-song, which is heard. Pointed at
     * the FLAC while it still waits, it starts on it instead and nothing switches.
     */
    private fun startAheadOnLossless(id: String) {
        val player = mediaSession?.player as? ExoPlayer ?: return
        if (!AppSettings.playback.value.preloadUpcoming || id !in losslessAhead) return
        if (crossfade?.blending == true || !ExternalStreams.allowed(true)) return
        // The same files StartupSelection would start the song on, had it been asked now.
        val rendition = ExternalStreams.cached(id)?.takeIf { it.lossless && it.mimeType == null } ?: return
        val indices = player.upcomingPlayOrder().drop(1).take(PREFETCH_LOSSLESS_AHEAD)
        val ahead = indices.map { index ->
            val item = player.getMediaItemAt(index)
            item.mediaId to openedAs(item.localConfiguration?.uri)
        }
        for (position in aheadToStartOnFlac(id, ahead)) {
            val index = indices[position]
            val item = player.getMediaItemAt(index)
            Log.d(TAG, "Song ahead $id was preloaded on YouTube; starting it on ${rendition.label} instead")
            player.replaceMediaItem(index, item.buildUpon().setUri(externalStreamUri(id, rendition.key)).setMimeType(rendition.mimeType).build())
        }
    }

    // ---- Latency -----------------------------------------------------------------

    /** When the current item was asked for, to time how long it took to sound. */
    private var startRequestedAt = 0L

    private var warmJob: Job? = null

    /** Video ids whose stream URL was warmed, and when; StreamResolver holds them 20 minutes. */
    private val warmedAt = ConcurrentHashMap<String, Long>()

    /**
     * Resolve stream URLs for the tracks either side of this one in play
     * order (the next two and the previous one) before they're asked for.
     * Finding a working stream is the slow part of starting a track, a few
     * YouTube requests; with the URL already in [StreamResolver]'s cache a
     * skip or a jump back only has to fetch audio. ExoPlayer's own preload
     * then buffers the very next one.
     */
    private fun isWifiBoosted(): Boolean {
        val pb = AppSettings.playback.value
        return pb.preloadBoostOnWifi && unmeteredAndFree()
    }

    /** On an unmetered network, and not saving data there (Data saver set to Always): what's only done on Wi-Fi. */
    private fun unmeteredAndFree(): Boolean = !AppSettings.onMeteredNetwork() && !com.opentune.data.DataPolicy.saving()

    private fun preloadDurationUs(): Long {
        if (!AppSettings.playback.value.preloadUpcoming) return 0L
        // How likely the next song is to be heard decides it (see planQueue); the old rule until it's been worked out.
        return queuePlan.nextBufferUs.takeIf { it > 0 } ?: if (isWifiBoosted()) PRELOAD_WIFI_US else PRELOAD_STANDARD_US
    }

    private fun warmAheadCount(): Int =
        if (isWifiBoosted()) WARM_WIFI_AHEAD else WARM_STANDARD_AHEAD

    /**
     * Songs ahead fetch their FLAC as far as a YouTube song (see [LosslessPreload]); read on
     * the playback thread, so worked out here, when the settings or the network change.
     */
    @Volatile private var wholeFlacAhead = false

    private fun updatePreload(target: ExoPlayer? = null) {
        val pb = AppSettings.playback.value
        wholeFlacAhead = pb.preloadUpcoming && when (pb.losslessPreload) {
            com.opentune.data.settings.LosslessPreload.START -> false
            com.opentune.data.settings.LosslessPreload.UNMETERED -> unmeteredAndFree()
            // Chosen for any network, so saving data doesn't take it away (see LossyHoldBack).
            com.opentune.data.settings.LosslessPreload.ALWAYS -> true
        }
        val player = target ?: (mediaSession?.player as? ExoPlayer) ?: return
        // The network may have changed with it: the next song's buffer depends on it.
        planQueue(player)
        val durationUs = preloadDurationUs()
        player.preloadConfiguration =
            if (durationUs > 0) ExoPlayer.PreloadConfiguration(durationUs) else ExoPlayer.PreloadConfiguration.DEFAULT
        if (AppSettings.playback.value.preloadUpcoming) warmNeighbours()
        PreloadPlanner.poke()
    }

    /**
     * The queue's Telegram songs: their files stay out of cache clearing, and the next one's
     * start is fetched ahead when Preload upcoming songs is on (and Data saver allows).
     */
    private fun tellTelegram() {
        val player = mediaSession?.player ?: return
        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        if (ids.none(com.opentune.data.telegram.Telegram::isTelegram) && com.opentune.data.telegram.Telegram.inUse.all().isEmpty()) return
        val next = if (AppSettings.playback.value.preloadUpcoming) player.upcomingPlayOrder().getOrNull(1)?.let { player.getMediaItemAt(it).mediaId } else null
        com.opentune.data.telegram.Telegram.onQueue(ids, player.currentMediaItem?.mediaId, next)
    }

    private fun warmNeighbours() {
        // Maximum also starts immediately; warm its normal stream while quality
        // searches run independently, so next/previous do not repeat resolution.
        if (!AppSettings.playback.value.preloadUpcoming) return
        val player = mediaSession?.player ?: return
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return
        val current = player.currentMediaItemIndex
        val previous = timeline.getPreviousWindowIndex(current, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        // The songs ahead whose chance earns it (see planQueue), or as many as before until that's worked out.
        val plan = queuePlan
        val ahead = player.upcomingPlayOrder().drop(1)
        val indices = (if (plan.warm.isEmpty()) ahead.take(warmAheadCount()) else ahead.filterIndexed { i, _ -> i in plan.warm }) +
                listOfNotNull(previous.takeIf { it != C.INDEX_UNSET })
        val now = SystemClock.elapsedRealtime()
        val ids = indices.map { player.getMediaItemAt(it).mediaId }
            .filter { isYouTubeId(it) && now - (warmedAt[it] ?: 0L) > WARM_TTL_MS }
            .distinct()
        if (ids.isEmpty()) return
        if (warmedAt.size > 64) warmedAt.entries.removeAll { now - it.value > WARM_TTL_MS }
        // A song the cache holds whole (the one just played, a song coming round again on
        // repeat) plays from the phone and never asks for its address: looking it up anyway
        // was a request to YouTube for nothing.
        val cache = runCatching { AudioCache.get(this) }.getOrNull()
        val addresses = ids.filterNot { id -> cache != null && cacheKeyOf(streamUri(id, false))?.let { AudioCache.holdsWhole(cache, it) } == true }

        val songs = indices.map { player.getMediaItemAt(it).toSong() }.filter { it.videoId in ids }.distinctBy { it.videoId }
        warmJob?.cancel()
        warmJob = scope.launch(Dispatchers.IO) {
            // Settle delay: if skipping rapidly, do not warm neighbours for passed-over tracks
            delay(WARM_SETTLE_MS)
            // Prepare the preferred source independently of YouTube URL warm-up.
            if (AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX) launch {
                for (song in songs) {
                    ensureActive()
                    kotlinx.coroutines.withTimeoutOrNull(3_000) {
                        ExternalStreams.findJioSaavn(song, song.durationMillis())
                    }
                }
            }
            // One at a time: these compete with the playing track for bandwidth.
            for (id in addresses) {
                ensureActive()
                runCatching {
                    StreamResolver.resolve(id)
                    warmedAt[id] = SystemClock.elapsedRealtime()
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Warm-up for $id failed: ${e.message}")
                    warmedAt.remove(id)
                }
            }
        }
    }

    /**
     * The picture of [link]'s music video for [picture] (an art track's item): its
     * pieces one after another, so what isn't the song (a scene with no music) is
     * left out and the picture keeps in step with the song's own audio.
     */
    private fun linkedPicture(
        sources: androidx.media3.exoplayer.source.MediaSource.Factory,
        picture: MediaItem,
        link: com.opentune.data.innertube.VideoLink,
    ): androidx.media3.exoplayer.source.MediaSource {
        val pieces = link.pieces()
        if (pieces.size == 1 && pieces[0].first == 0L) return sources.createMediaSource(picture)
        val all = androidx.media3.exoplayer.source.ConcatenatingMediaSource2.Builder().setMediaItem(picture)
        for ((from, to) in pieces) {
            val piece = androidx.media3.exoplayer.source.ClippingMediaSource.Builder(sources.createMediaSource(picture))
                .setStartPositionMs(from)
                .setEndPositionMs(to)
                .build()
            all.add(piece, to - from)
        }
        return all.build()
    }

    // ---- SponsorBlock ------------------------------------------------------------

    private var segmentsJob: Job? = null

    /**
     * Looks up [item]'s SponsorBlock segments and, while it plays, jumps
     * over each one as playback enters it. Seeking back into a segment
     * afterwards plays it: that was asked for. Back before its start (the
     * song played again from the top), it's skipped again.
     */
    private fun watchSegments(item: MediaItem?) {
        segmentsJob?.cancel()
        val id = item?.mediaId ?: return
        val pb = AppSettings.playback.value
        if (!pb.sponsorBlock || !isYouTubeId(id)) return
        segmentsJob = scope.launch {
            val segments = SponsorBlock.segments(id, pb.sponsorBlockCategories)
            if (segments.isEmpty()) return@launch
            val player = mediaSession?.player ?: return@launch
            var skipped: Set<String> = emptySet()
            while (player.currentMediaItem?.mediaId == id) {
                delay(if (player.isPlaying) SEGMENT_POLL_MS else SEGMENT_IDLE_POLL_MS)
                if (!player.isPlaying) continue
                val at = player.currentPosition
                skipped = SponsorBlock.stillSkipped(skipped, segments, at)
                val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                val segment = segments.firstOrNull {
                    it.uuid !in skipped && at >= it.startMs && at < it.endMs - SEGMENT_END_SLACK_MS && SponsorBlock.fits(it, duration)
                } ?: continue
                skipped += segment.uuid
                Log.i(TAG, "SponsorBlock: skipping ${segment.category} ${segment.startMs}-${segment.endMs} ms")
                if (duration > 0 && segment.endMs >= duration - SEGMENT_END_SLACK_MS) {
                    // The segment runs to the end: that's the song over, so it ends the way
                    // the song itself would. Seeking to the next song outright steamrollers
                    // repeat one, which a natural end honours.
                    player.seekTo(duration)
                } else {
                    player.seekTo(segment.endMs)
                }
                com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Skipped {0}", SponsorBlock.CATEGORIES[segment.category]?.one?.let(com.opentune.i18n.Tr::t) ?: com.opentune.i18n.Tr.t("a segment")), this@PlaybackService)
            }
        }
    }

    // ---- The connection ----------------------------------------------------------

    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** The connection coming back, or changing: the queue's radio is asked for again, and what's readied ahead follows. */
    private fun networkWatch() {
        val manager = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                scope.launch { radio.connectionBack() }
                scope.launch(Dispatchers.Main) { updatePreload() }
            }

            override fun onCapabilitiesChanged(network: android.net.Network, networkCapabilities: android.net.NetworkCapabilities) {
                scope.launch(Dispatchers.Main) { updatePreload() }
            }
        }
        if (runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess) networkCallback = callback
    }

    private companion object {
        const val TAG = "PlaybackService"
        const val QUEUE_SAVE_MS = 5_000L
        /** How many songs ahead JioSaavn is looked up, with Preload upcoming songs on (see prefetchAhead). */
        const val PREFETCH_AHEAD = 5
        /**
         * How many of those also have their FLAC found ahead, to start on it: each search asks every
         * add-on and reads the start of each file it verifies, and five songs' worth at once had the
         * file servers answering HTTP 429 by the time a song came to play.
         */
        const val PREFETCH_LOSSLESS_AHEAD = 2
        /** Paused this long, the player is stopped until Play (see [releaseWhenIdle]). */
        const val IDLE_RELEASE_MS = 10 * 60_000L
        /** How often the phone is looked at for a call while music plays. */
        const val CALL_LOOK_MS = 500L
        /** Songs ahead looked up at once; the nearest go first. */
        const val PREFETCH_AT_ONCE = 2
        /** How long the queue has to rest on a song before the ones after it are looked up. */
        const val PREFETCH_SETTLE_MS = 1_500L
        /** With "end of song", how long the song fades out before it stops. */
        const val END_FADE_MS = 15_000L
        /** An episode only jumps to its saved place if it hasn't got going yet. */
        const val RESUME_SLACK_MS = 5_000L
        const val SEGMENT_POLL_MS = 250L
        const val SEGMENT_IDLE_POLL_MS = 1_000L
        const val SEGMENT_END_SLACK_MS = 500L
        /** The most songs a widget's start command plays. */
        private const val MAX_SENT_SONGS = 300
        const val FAR_BUFFER_MS = 15 * 60 * 1000
        const val FAR_BUFFER_BYTES = 48 * 1024 * 1024
        /** How far ahead a stream that a FLAC may replace is fetched; past the 30 s the player wants at least. */
        const val LOSSY_AHEAD_MS = 60_000L
        /** How far ahead a FLAC is fetched: a skip partway costs the part heard and this much. */
        const val FLAC_AHEAD_MS = 60_000L
        /** How much of a song ahead's FLAC is fetched before it plays, unless the whole of it is asked for. */
        const val FLAC_START_AHEAD_MS = 10_000L
        const val BACK_BUFFER_MS = 30_000

        /** Standard preload duration ahead (10s baseline on mobile data). */
        const val PRELOAD_STANDARD_US = 10_000_000L
        /** Boosted preload duration ahead on Wi-Fi (20s). */
        const val PRELOAD_WIFI_US = 20_000_000L
        const val DISCORD_SETTLE_MS = 800L
        /** How often a playing song's Discord card is re-anchored to the player's place. */
        const val DISCORD_REANCHOR_MS = 20_000L

        /** Codecs that are lossless whatever the stream around them says. */
        val DISCORD_LOSSLESS_CODECS = listOf("FLAC", "ALAC", "WAV", "AIFF", "DSD", "WavPack", "APE")

        /** Tracks ahead whose stream URLs are resolved early (2 baseline on mobile). */
        const val WARM_STANDARD_AHEAD = 2
        /** Tracks ahead resolved early on Wi-Fi (boosted to 3). */
        const val WARM_WIFI_AHEAD = 3

        /** Delay before warming neighbours, avoiding wasted fetches during rapid skips. */
        const val WARM_SETTLE_MS = 600L

        /** A little under StreamResolver's 20-minute URL lifetime. */
        const val WARM_TTL_MS = 15 * 60 * 1000L
    }
}

/** Emits playWhenReady, now and on every change. */
internal fun playWhenReadyFlow(player: Player) = callbackFlow {
    trySend(player.playWhenReady)
    val l = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { trySend(playWhenReady) }
    }
    player.addListener(l)
    awaitClose { player.removeListener(l) }
}
