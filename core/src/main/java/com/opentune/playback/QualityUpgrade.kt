package com.opentune.playback

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.DebugLog as Log
import com.opentune.data.NerdStats
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.isYouTubeId
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Finds the playing song a better stream and moves it there: which stream to look for, when, and
 * what to do when it doesn't come. [StreamSwap] does the moving. On the main thread, like the player.
 */
@OptIn(UnstableApi::class)
internal class QualityUpgrade(
    private val scope: CoroutineScope,
    private val player: () -> ExoPlayer?,
    private val choices: StartupChoices,
    private val swap: StreamSwap,
    /** Whether a crossfade has the sound now. */
    private val blending: () -> Boolean,
    private val updateStats: () -> Unit,
) {
    private var upgradeJob: Job? = null

    /** The FLAC search the player's buffering waits on (see [LossyHoldBack]); read on the playback thread. */
    @Volatile private var lossyHeldBack: Job? = null

    /**
     * As each song starts, looks for a better stream (a verified FLAC from the
     * add-ons, JioSaavn, or [StreamResolver.findUpgrade]) and swaps to it in
     * place once the song is sounding with a little buffered, so the search
     * runs alongside the start rather than after it. Also run from the
     * player's menu.
     */
    fun schedule(
        force: Boolean = false,
        /** Asked for from the menu: "upgrading" shows and the outcome is told. A forced search after the add-ons change isn't. */
        asked: Boolean = force,
        /** Another go at a song already tried: it works in the background, without "upgrading". */
        quiet: Boolean = false,
    ) {
        upgradeJob?.cancel()
        NerdStats.onUpgrade(null)
        if (!force && !AppSettings.playback.value.qualityUpgrade && !ExternalStreams.allowed()) return
        val player = player() ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        val id = videoIdOf(uri) ?: return
        // Put back on its original stream from the menu, a song stays there:
        // only asking for the upgrade again from the menu lifts the hold.
        if (id in revertHold) {
            if (!asked) return
            revertHold = revertHold - id
        }
        // Video mode is a rendition the user picked: upgrading it away would
        // swap the picture out from under them mid-song. Its audio side
        // already went through the factory's own source choice.
        if (isVideoUri(uri) || isVideoOnlyUri(uri)) return
        fun alreadyExternal(): Boolean {
            val key = externalStreamKeyOf(choices.selectedUri(uri)) ?: return false
            // Only a stream known to be lossless: one no longer on record used to count too,
            // and its song was never upgraded.
            return ExternalStreams.get(id, key)?.lossless == true
        }
        if (alreadyExternal() && !force) return
        // The search and its handoff are one upgrade; don't hide the pending FLAC
        // lookup merely because the intermediate JioSaavn handoff completed.
        upgradeAsked = asked
        // A song whose source isn't chosen yet may well start on its FLAC: "upgrading" waits for that.
        val token = startupToken(uri)
        fun choosing() = token != null && choices.selected(token) == null
        fun announce() { if (asked || (!quiet && ExternalStreams.allowed(true))) NerdStats.onUpgrade(id) }
        if (!choosing()) announce()
        // Asked for from the menu: say how it went, whatever the outcome.
        fun tell(message: String) { if (asked) PlaybackRequests.report(message) }
        fun swapped(ok: Boolean) = tell(
            if (ok) com.opentune.i18n.Tr.f("Switched to {0}", ExternalStreams.selectionDetail(id) ?: NerdStats.externalSource.value ?: com.opentune.i18n.Tr.t("a better stream"))
            else "The better stream didn't load in time, so this one keeps playing",
        )
        /**
         * Before a swap: the song is playing with some of it buffered, so the
         * second stream's fetch doesn't hold up the first one's start. Paused,
         * or slow to start, it goes ahead after a while anyway.
         */
        suspend fun started() {
            if (asked) return
            // Paused, nothing is fetched for a swap until Play: a better copy of a song
            // nobody is listening to was data spent for nothing.
            playWhenReadyFlow(player).first { it }
            kotlinx.coroutines.withTimeoutOrNull(UPGRADE_START_WAIT_MS) {
                while (!(player.isPlaying && player.currentPosition >= UPGRADE_SETTLE_MS && player.totalBufferedDuration >= UPGRADE_BUFFERED_MS)) delay(50)
            }
        }
        upgradeJob = scope.launch {
            // Waits for the source to be chosen even before its choice has begun: a song not
            // preloaded opens its source only after this runs, and taken for YouTube meanwhile,
            // one starting on its FLAC was "upgraded" onto that same FLAC, reloading for seconds.
            if (choosing()) {
                if (!awaitStartupChoice(::choosing)) return@launch
                if (alreadyExternal() && !force) return@launch
                announce()
            }
            if (alreadyExternal() && !force) return@launch
            // While a FLAC may replace it, the stream playing now is fetched only a minute ahead.
            if (ExternalStreams.allowed(true)) lossyHeldBack = coroutineContext[Job]
            val duration = player.duration.takeIf { it > 0 } ?: item.toSong().durationMillis()
            // The FLAC search (every add-on at once) and JioSaavn go out together, and
            // whichever answers first is acted on. JioSaavn usually does and is played
            // while the FLAC is still being verified; a verified FLAC then takes over,
            // so a lossy stream found first never keeps a lossless one from playing,
            // and a FLAC found first doesn't wait for JioSaavn at all.
            val flac = if (Podcasts.isEpisode(id)) null else async {
                ExternalStreams.find(item.toSong(), duration, force = force,
                    beforePlayback = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX,
                    losslessOnly = true)
            }
            // A slow startup lookup can finish here without delaying audible playback.
            val saavnSearch = if (!Podcasts.isEpisode(id) && externalStreamKeyOf(choices.selectedUri(uri)) == null)
                async { ExternalStreams.findJioSaavn(item.toSong(), duration) } else null
            val flacFirst = flac != null && saavnSearch != null && kotlinx.coroutines.selects.select {
                flac.onAwait { it != null }
                saavnSearch.onAwait { false }
            }
            val saavn = if (flacFirst) { saavnSearch?.cancel(); null } else saavnSearch?.await()
            // Give a near-ready FLAC the short grace period already used on main.
            // YouTube continues playing; a later FLAC can still supersede silent JioSaavn preparation.
            if (saavn != null && flac != null && !flac.isCompleted) kotlinx.coroutines.withTimeoutOrNull(SAAVN_HOLD_MS) { flac.join() }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (player.currentMediaItem?.localConfiguration?.uri != uri) { flac?.cancel(); return@launch }
            // JioSaavn plays unless a FLAC is already here to play instead; a FLAC search that
            // finished with nothing is exactly when JioSaavn is wanted.
            val flacReady = flac != null && flac.isCompleted && flac.getCompleted() != null
            if (saavn != null && !saavn.lossless && ExternalStreams.allowed(false) && !flacReady) {
                started()
                val left = player.duration - player.currentPosition
                if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) { flac?.cancel(); tell("Too close to the end of the song to switch"); return@launch }
                if (player.currentMediaItem?.localConfiguration?.uri == uri) swapToUpgrade(player, id, externalStreamUri(id, saavn.key),
                    superseded = { flac != null && flac.isCompleted && !flac.isCancelled && flac.getCompleted() != null }, quiet = quiet)
            }
            var lossless = flac?.await()
            // Came back empty only because add-ons erred (an HTTP 404 or 502, no answer):
            // those add-ons alone are asked again within seconds, the ones that answered
            // left be, and in the background, without "upgrading" coming back each time.
            var retries = 0
            while (lossless == null && flac != null && retries < LOSSLESS_RETRY_MS.size && ExternalStreams.missWasTransient(id)) {
                val wait = LOSSLESS_RETRY_MS[retries++]
                if (!asked) NerdStats.onUpgrade(null)
                delay(wait)
                if (player.currentMediaItem?.mediaId != id) return@launch
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS + wait) break
                lossless = ExternalStreams.find(item.toSong(), duration, beforePlayback = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX,
                    losslessOnly = true)
            }
            // A FLAC is in hand, but some add-ons erred: they're asked again meanwhile, and a
            // better file from one of them takes over through [ExternalStreams.improved].
            if (lossless != null) retryErredAddons(item.toSong(), duration)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Still this song, maybe now on the JioSaavn stream switched to above.
            if (player.currentMediaItem?.mediaId != id) return@launch
            val playing = player.currentMediaItem?.localConfiguration?.uri ?: return@launch
            updateStats()
            if (lossless != null && ExternalStreams.allowed(lossless.lossless)) {
                val existing = externalStreamKeyOf(choices.selectedUri(playing))?.let { ExternalStreams.get(id, it) }
                if (existing?.lossless == true && com.opentune.data.addons.AddonResolver.qualityScore(lossless.bits, lossless.sampleRate) <=
                    com.opentune.data.addons.AddonResolver.qualityScore(existing.bits, existing.sampleRate)) { tell("Already playing the best quality there is for this song"); return@launch }
                // The FLAC bridge prepares its own buffer while the current stream
                // plays. Do not wait up to six seconds for the lossy buffer first.
                if (player.currentMediaItem?.mediaId != id) return@launch
                val left = player.duration - player.currentPosition
                if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) { tell("Too close to the end of the song to switch"); return@launch }
                val candidates = ExternalStreams.alternatives(id).ifEmpty { listOf(lossless) }
                val ok = swapToBestAnswering(player, id, candidates, existing, quiet = quiet || (retries > 0 && !asked))
                if (!ok && player.currentMediaItem?.mediaId == id) {
                    ExternalStreams.swapFailed(id, swapNotes.map { (provider, why) -> "$provider: $why" })
                    updateStats()
                }
                swapped(ok)
                return@launch
            }
            if (externalStreamKeyOf(choices.selectedUri(playing)) != null) { tell("Already playing the best quality there is for this song"); return@launch }
            if (isUpgradedUri(playing)) { tell("Already playing the best quality there is for this song"); return@launch }
            if (!force && !AppSettings.playback.value.qualityUpgrade) return@launch
            val found = withContext(Dispatchers.IO) { runCatching { StreamResolver.findUpgrade(id, force) }.getOrDefault(false) }
            if (player.currentMediaItem?.mediaId != id) return@launch
            if (!found) { tell("No better stream found; this is the best quality there is for this song"); return@launch }
            started()
            if (player.currentMediaItem?.mediaId != id) return@launch
            val left = player.duration - player.currentPosition
            if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) { tell("Too close to the end of the song to switch"); return@launch }
            swapped(swapToUpgrade(player, id))
        }
        val currentJob = upgradeJob
        currentJob?.invokeOnCompletion { if (upgradeJob === currentJob) NerdStats.onUpgrade(null) }
    }

    /** A stream picked in Search's Add-ons tab that came in after its song, [id], had started. */
    suspend fun picked(id: String) {
        val player = player() ?: return
        if (player.currentMediaItem?.mediaId != id) return
        val rendition = ExternalStreams.cached(id)?.takeIf { it.picked } ?: return
        val uri = player.currentMediaItem?.localConfiguration?.uri ?: return
        if (externalStreamKeyOf(choices.selectedUri(uri)) == rendition.key) return
        upgradeJob?.cancel()
        swapToUpgrade(player, id, externalStreamUri(id, rendition.key))
    }

    /**
     * A higher-quality FLAC for [id] from an add-on that answered after the search had picked one:
     * once any switch already under way is done, the song moves onto it the same seamless way.
     */
    suspend fun improved(id: String) {
        val player = player() ?: return
        if (player.currentMediaItem?.mediaId != id) return
        upgradeJob?.join()
        if (player.currentMediaItem?.mediaId != id) return
        val better = ExternalStreams.cached(id)?.takeIf { it.lossless && ExternalStreams.allowed(true) } ?: return
        val playing = player.currentMediaItem?.localConfiguration?.uri ?: return
        // A better stream answering late never takes a song out of
        // video mode: the user picked the picture over the upgrade.
        if (isVideoUri(playing) || isVideoOnlyUri(playing)) return
        val existing = externalStreamKeyOf(choices.selectedUri(playing))?.let { ExternalStreams.get(id, it) }
        if (existing?.key == better.key) return
        if (existing?.lossless == true && com.opentune.data.addons.AddonResolver.qualityScore(better.bits, better.sampleRate) <=
            com.opentune.data.addons.AddonResolver.qualityScore(existing.bits, existing.sampleRate)) return
        if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) return
        // Not asked for from the menu: "upgrading" goes once it's done, not left up from the last ask.
        upgradeAsked = false
        if (swapToUpgrade(player, id, externalStreamUri(id, better.key), quiet = true)) updateStats()
    }

    /** Whether a search or a switch is under way. */
    val active get() = upgradeJob?.isActive == true

    /** Whether a FLAC is being looked for that may replace the stream playing; read on the playback thread. */
    val searchingLossless get() = lossyHeldBack?.isActive == true

    fun cancel() {
        upgradeJob?.cancel()
    }

    /**
     * The menu's way back: the playing song leaves the better stream an add-on
     * (or YouTube's own upgrade) gave it and returns to its original stream,
     * from where it stands, on the same swap the upgrade rides. The song is
     * held there afterwards (see [revertHold]), and the outcome is always
     * told: it was asked for.
     */
    fun revert() {
        val player = player() ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        val id = videoIdOf(uri) ?: return
        // Video mode is a rendition the user picked, as with the upgrade.
        if (isVideoUri(uri) || isVideoOnlyUri(uri)) return
        val playing = choices.selectedUri(uri)
        if (externalStreamKeyOf(playing) == null && !isUpgradedUri(playing)) {
            PlaybackRequests.report("This song is already on its original stream")
            return
        }
        holdRevert(id)
        upgradeAsked = false
        upgradeJob?.cancel()
        upgradeJob = scope.launch {
            val left = player.duration - player.currentPosition
            if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) {
                PlaybackRequests.report("Too close to the end of the song to switch")
                return@launch
            }
            val ok = swap.switchStream(player, id, youtubeFallbackUri(id)) { false }
            if (player.currentMediaItem?.mediaId == id) {
                PlaybackRequests.report(
                    if (ok) "Back on the song's original stream"
                    else "The original stream didn't load in time, so this one keeps playing",
                )
            }
        }
        val currentJob = upgradeJob
        currentJob?.invokeOnCompletion { if (upgradeJob === currentJob) NerdStats.onUpgrade(null) }
    }

    /**
     * The safety net under the upgrade. Every few seconds while a song plays, with nothing
     * already at work on it: if a better stream is known for it than the one playing, or its
     * FLAC search never ran or came back empty only because servers erred, the upgrade runs
     * again, a few times a song at most. Skipping fast, a search cut short, a switch that
     * didn't load or a fallback all used to leave a song on a lower stream to its end, with
     * a verified FLAC on record.
     */
    suspend fun guard() {
        var song: String? = null
        var tries = 0
        var lastAt = 0L
        while (true) {
            delay(GUARD_EVERY_MS)
            val player = player() ?: continue
            val item = player.currentMediaItem ?: continue
            val id = item.mediaId
            if (id in revertHold) continue
            val now = SystemClock.elapsedRealtime()
            if (id != song) { song = id; tries = 0; lastAt = now - GUARD_GAP_MS }
            if (!player.isPlaying || upgradeJob?.isActive == true || swap.swapping || blending()) continue
            if (!isYouTubeId(id) || Podcasts.isEpisode(id)) continue
            val raw = item.localConfiguration?.uri ?: continue
            if (raw.scheme == "file") continue
            // Video mode is a rendition the user picked: the guard leaves it
            // alone, as the upgrade search does, or it would swap the picture
            // out from under them once a better stream is known.
            if (isVideoUri(raw) || isVideoOnlyUri(raw)) continue
            if (startupToken(raw) != null && startupToken(raw)?.let { choices.selected(it) } == null) continue
            if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS + GUARD_EVERY_MS) continue
            if (tries >= GUARD_TRIES) continue
            val uri = choices.selectedUri(raw)
            val playing = externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it) }
            fun score(r: ExternalStreams.Rendition) = com.opentune.data.addons.AddonResolver.qualityScore(r.bits, r.sampleRate)
            val better = ExternalStreams.alternatives(id).filter { playing?.lossless != true || score(it) > score(playing) }
            val known = better.isNotEmpty()
            // A verified stream needs a handoff, not another catalog search or its retry backoff.
            if (player.currentPosition < if (known) UPGRADE_SETTLE_MS else GUARD_SETTLE_MS) continue
            if (now - lastAt < if (known) VERIFIED_RETRY_GAP_MS else GUARD_GAP_MS) continue
            val wanted = when {
                ExternalStreams.allowed(true) && playing?.lossless == true -> better.isNotEmpty()
                ExternalStreams.allowed(true) -> better.isNotEmpty() || ExternalStreams.missWasTransient(id) || !ExternalStreams.losslessSearched(id)
                ExternalStreams.allowed(false) -> playing == null && !isUpgradedUri(uri) && ExternalStreams.saavnFor(id) != null
                else -> false
            }
            if (!wanted) continue
            tries++
            lastAt = now
            Log.d(TAG, "Quality check for $id: ${if (better.isNotEmpty()) "a better verified stream is known" else "its search came to nothing"}; upgrading again (try $tries)")
            if (known) {
                upgradeAsked = false
                val job = scope.launch {
                    val switched = swapToBestAnswering(player, id, better, playing, quiet = true)
                    if (!switched && player.currentMediaItem?.mediaId == id) {
                        ExternalStreams.swapFailed(id, swapNotes.map { (provider, why) -> "$provider: $why" })
                    }
                    updateStats()
                }
                upgradeJob = job
                job.invokeOnCompletion { if (upgradeJob === job) NerdStats.onUpgrade(null) }
            } else schedule(quiet = true)
        }
    }

    /** Whether the song playing is on a verified lossless file that may still be played. */
    fun playingAllowedLossless(): Boolean {
        val item = player()?.currentMediaItem ?: return false
        val key = item.localConfiguration?.uri?.let(choices::selectedUri)?.let(::externalStreamKeyOf) ?: return false
        val rendition = ExternalStreams.get(item.mediaId, key) ?: return false
        return rendition.lossless && ExternalStreams.allowed(true) && runCatching { ExternalStreams.resolve(item.mediaId, key) }.isSuccess
    }

    /** The background re-asking of add-ons that erred, for the song it's for; see [retryErredAddons]. */
    private var erredRetry: Pair<String, kotlinx.coroutines.Job>? = null

    /**
     * While [song] plays on the file found, the add-ons that erred in its search are
     * asked again, alone, a few times a little apart, in the background: a better file
     * from one of them is switched to through [ExternalStreams.improved].
     */
    private fun retryErredAddons(song: com.opentune.data.model.Song, duration: Long) {
        if (!ExternalStreams.hasErred(song.videoId)) return
        if (erredRetry?.let { it.first == song.videoId && it.second.isActive } == true) return
        erredRetry?.second?.cancel()
        erredRetry = song.videoId to scope.launch {
            for (wait in ERRED_RETRY_MS) {
                delay(wait)
                val player = player() ?: return@launch
                if (player.currentMediaItem?.mediaId != song.videoId) return@launch
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) return@launch
                val asked = runCatching { withContext(Dispatchers.IO) { ExternalStreams.retryErred(song, duration) } }.getOrDefault(true)
                if (!asked) return@launch
            }
        }
    }

    /**
     * Moves [id] onto the best of [candidates] (verified files of the same
     * recording) that actually serves its audio. All of them are pinged at
     * once; the song moves onto the best that has answered, and again onto a
     * better one that answers after, so a source that verified but won't
     * hand over its stream never keeps another from playing. A file whose
     * stream doesn't load is passed over for the next. True if it moved at all.
     */
    private suspend fun swapToBestAnswering(
        player: ExoPlayer,
        id: String,
        candidates: List<ExternalStreams.Rendition>,
        current: ExternalStreams.Rendition?,
        quiet: Boolean = false,
    ): Boolean {
        // A verified file whose stream didn't load in time often does a few seconds later, once
        // its server has it ready: tried again soon, in the background, rather than left till the next song.
        swapNotes.clear()
        repeat(SWAP_ROUNDS) { round ->
            if (round > 0) {
                if (!upgradeAsked) NerdStats.onUpgrade(null)
                delay(SWAP_ROUND_GAP_MS)
                if (player.currentMediaItem?.mediaId != id) return false
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) return false
            }
            if (swapRound(player, id, candidates, current, quiet || round > 0)) return true
        }
        return false
    }

    private suspend fun swapRound(
        player: ExoPlayer,
        id: String,
        candidates: List<ExternalStreams.Rendition>,
        current: ExternalStreams.Rendition?,
        quiet: Boolean,
    ): Boolean = kotlinx.coroutines.coroutineScope {
        fun score(r: ExternalStreams.Rendition) = com.opentune.data.addons.AddonResolver.qualityScore(r.bits, r.sampleRate)
        var playing = if (current?.lossless == true) score(current) else -1L
        val upgrades = candidates.filter { score(it) > playing || current?.lossless != true }
        if (upgrades.isEmpty()) return@coroutineScope false
        val answers = kotlinx.coroutines.channels.Channel<ExternalStreams.Rendition?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val pings = upgrades.map { r ->
            launch(Dispatchers.IO) {
                // Verified moments ago, its server is known to answer: loaded at once, not read again first.
                val failure = if (ExternalStreams.verifiedRecently(r)) null else pingFailure(ExternalStreams.urlOf(r))
                if (failure != null) swapNotes[r.provider] = failure
                answers.send(r.takeIf { failure == null })
            }
        }
        var waiting = pings.size
        var moved = false
        val pending = mutableListOf<ExternalStreams.Rendition>()
        fun take(r: ExternalStreams.Rendition?) { waiting--; if (r != null) pending += r }
        try {
            while (true) {
                if (pending.isEmpty()) {
                    if (waiting == 0) break
                    take(answers.receive())
                }
                // Whatever else has answered meanwhile is weighed too: the best of them goes first.
                while (true) {
                    val more = answers.tryReceive()
                    if (!more.isSuccess) break
                    take(more.getOrNull())
                }
                val best = pending.maxByOrNull(::score) ?: continue
                pending.remove(best)
                if (moved && score(best) <= playing) { pending.clear(); continue }
                if (player.currentMediaItem?.mediaId != id) break
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) break
                if (swapToUpgrade(player, id, externalStreamUri(id, best.key), quiet = quiet)) {
                    moved = true
                    playing = score(best)
                    updateStats()
                    pending.removeAll { score(it) <= playing }
                } else {
                    swapNotes[best.provider] = swap.loadFailure ?: "its stream didn't load"
                    Log.w(TAG, "${best.provider}'s stream for $id didn't load (${swapNotes[best.provider]}); trying the next verified source")
                }
            }
        } finally {
            pings.forEach { it.cancel() }
        }
        moved
    }

    /** Why [url] couldn't be read from, or null when its start came back. */
    private suspend fun pingFailure(url: String): String? = try {
        when (kotlinx.coroutines.withTimeoutOrNull(PING_LIMIT_MS) { com.opentune.data.addons.AddonHttp.bytes(url, PING_BYTES, true).isNotEmpty() }) {
            true -> null
            false -> "its file came back empty"
            null -> com.opentune.i18n.Tr.f("its server didn't answer in {0} s", PING_LIMIT_MS / 1000)
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: com.opentune.data.addons.AddonHttp.Failure) { com.opentune.i18n.Tr.f("its server answered HTTP {0}", e.status) }
    catch (_: Exception) { "its server couldn't be reached" }

    /** Why each verified source a switch tried didn't take, by provider, for the pipeline report. */
    private val swapNotes = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Swaps the playing song onto its better stream without a stall: the new
     * stream is fetched ahead by [prebuffer], the volume dips for a moment to
     * hide the seam, and the song carries on from where it was. Returns
     * whether it swapped.
     */
    private suspend fun swapToUpgrade(
        player: ExoPlayer, id: String, uri: Uri = youtubeFallbackUri(id, upgraded = true),
        superseded: () -> Boolean = { false },
        /** A background retry: the switch happens without "upgrading" showing. */
        quiet: Boolean = false,
    ): Boolean {
        if (superseded()) return false
        if (!quiet) NerdStats.onUpgrade(id)
        return try {
            // Done: a note from an earlier try that it couldn't be is no longer true.
            swap.switchStream(player, id, uri, superseded).also { if (it) ExternalStreams.swapSucceeded(id) }
        } finally {
            if (!upgradeAsked && upgradeJob?.isActive != true) NerdStats.onUpgrade(null)
        }
    }

    /** Whether the running upgrade was asked for from the menu, so "upgrading" stays up through all of it. */
    private var upgradeAsked = false

    /**
     * Songs the listener put back on their original stream from the menu. The
     * quality guard and the automatic upgrade leave them there; asking for the
     * upgrade again from the menu is what lifts a song out. Session-only, and
     * capped oldest-first so the set can never grow without bound.
     */
    @Volatile private var revertHold: Set<String> = emptySet()

    private fun holdRevert(id: String) {
        val next = LinkedHashSet(revertHold)
        next += id
        while (next.size > REVERT_HOLD_MAX) next.remove(next.first())
        revertHold = next
    }

    /**
     * What plays is checked against the settings and the output again: an external stream
     * no longer allowed goes back to YouTube's, and one newly allowed is looked for.
     */
    suspend fun recheck(player: ExoPlayer) {
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri?.let(choices::selectedUri)
        if (item != null && uri != null) {
            val rendition = externalStreamKeyOf(uri)?.let { ExternalStreams.get(item.mediaId, it) }
            if (rendition != null && !ExternalStreams.allowed(rendition.lossless)) {
                swapToUpgrade(player, item.mediaId, youtubeFallbackUri(item.mediaId))
            }
        }
        schedule()
    }

    private companion object {
        const val TAG = "PlaybackService"
        /** A swap waits for the song to have played this much, with [UPGRADE_BUFFERED_MS] ahead of it... */
        const val UPGRADE_SETTLE_MS = 300L
        const val UPGRADE_BUFFERED_MS = 2_000L
        /** ...or for this long at most, when it's paused or slow to start. */
        const val UPGRADE_START_WAIT_MS = 6_000L
        /** A near-ready verified FLAC gets priority before beginning an intermediate handoff. */
        const val SAAVN_HOLD_MS = 3_000L
        /** How often [guard] looks, how far into a song it starts, how long between its tries, and how many a song gets. */
        const val GUARD_EVERY_MS = 1_000L
        const val VERIFIED_RETRY_GAP_MS = 2_000L
        const val GUARD_SETTLE_MS = 8_000L
        const val GUARD_GAP_MS = 12_000L
        const val GUARD_TRIES = 4
        const val UPGRADE_MIN_REMAINING_MS = 20_000L
        /** Most songs a listener can have put back on their original stream at once (see revertHold). */
        const val REVERT_HOLD_MAX = 256
        /** A FLAC search that failed only on server errors: its erring add-ons are asked again after each of these waits. */
        val LOSSLESS_RETRY_MS = longArrayOf(3_000L, 6_000L, 12_000L)
        /** With a FLAC already found, the add-ons that erred are asked again after each of these waits. */
        val ERRED_RETRY_MS = longArrayOf(4_000L, 10_000L, 20_000L, 40_000L)
        /** A source's file is pinged with a read this size... */
        const val PING_BYTES = 65_536
        /** ...and counted as not answering after this long. */
        const val PING_LIMIT_MS = 8_000L
        /** Tries at switching to the verified files, this far apart, before giving up for the song. */
        const val SWAP_ROUNDS = 4
        const val SWAP_ROUND_GAP_MS = 3_000L
    }
}
