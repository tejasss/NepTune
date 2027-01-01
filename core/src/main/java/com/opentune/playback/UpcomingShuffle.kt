package com.opentune.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.reco.ListenerProfile
import com.opentune.data.settings.AppSettings
import kotlin.random.Random

/** What shuffle took from the queue's order, for whichever side turns it off. */
internal object ShuffleMemory {
    /**
     * The songs to come in the order they had before shuffle took them, so turning it off puts
     * them back. Null when shuffle isn't on this way.
     */
    @Volatile var before: List<MediaItem>? = null

    /** Which songs that shuffle moved (see [QueueShuffle.movable]), to put the same ones back. */
    @Volatile var moved: (MediaItem) -> Boolean = { it.queueTier == QueueTier.CONTEXT }

    /** The queue's songs while shuffle is on, so the ones AutoPlay adds after can be told apart. */
    val known = HashSet<String>()

    /**
     * The songs [before] holds and turning shuffle off puts back: those shuffle moved, and
     * AutoPlay's, which it mixes in as they arrive.
     */
    fun restorable(item: MediaItem) = moved(item) || item.queueTier == QueueTier.AUTOPLAY
}

/**
 * Shuffle, as a new order for the songs still to come rather than the player's shuffle mode:
 * the song playing is never touched, and the queue's order is the play order, so rows can still
 * be dragged. Songs queued by hand stay first and AutoPlay's stay last; only the list's own
 * songs (the album, the playlist) are mixed. The app's button and the notification's both come
 * here, one through a controller and the other on the service's own player.
 */
internal object UpcomingShuffle {
    /** Whether the queue is shuffled, by either shuffle or by the player's own mode. */
    fun isOn(player: Player): Boolean =
        player.shuffleModeEnabled || ShuffleMemory.before != null || SmartShuffle.on.value

    /** The place of the song shown as playing: in a mix, the one coming in. */
    fun shownIndex(player: Player): Int = MixState.showing.value?.let { s ->
        MixState.placeOf(s.item.mediaId, s.index, player.currentMediaItemIndex, player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
    } ?: player.currentMediaItemIndex

    /** The shuffle button where there's no screen (the notification, a car): on or off. */
    fun toggle(player: Player) {
        val shown = shownIndex(player)
        if (!isOn(player)) return on(player, shown)
        if (SmartShuffle.on.value) {
            // Smart shuffle ends: the added songs not played yet leave.
            SmartShuffle.setOn(false)
            val upcoming = (shown + 1 until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }
            SmartShuffle.toRemove(upcoming, SmartShuffle.kept()).asReversed().forEach { player.removeMediaItem(shown + 1 + it) }
        }
        off(player, shown)
    }

    /** Shuffles what's after the song at [shown]. */
    fun on(player: Player, shown: Int) {
        player.shuffleModeEnabled = false
        val from = shown + 1
        val items = (from until player.mediaItemCount).map(player::getMediaItemAt)
        ShuffleMemory.moved = QueueShuffle.movable(items) { it.queueTier }
        val profile = ListenerProfile.current(History.records.value, LibraryStore.liked.value)
        val (mixed, _) = QueueShuffle.mix(items, ShuffleMemory.moved,
            order = { songs -> QueueEngine.shuffle(songs, Random, profile, ShuffleRecall.shared, AppSettings.playback.value.shuffleStyle) { it.toSong() } })
        ShuffleMemory.before = items.filter(ShuffleMemory::restorable)
        ShuffleMemory.known.clear()
        (0 until player.mediaItemCount).mapTo(ShuffleMemory.known) { player.getMediaItemAt(it).mediaId }
        if (mixed != items) replaceAfter(player, from, mixed)
    }

    /** Puts the list's songs still to come after [shown] back in their order; songs added since keep their places. */
    fun off(player: Player, shown: Int) {
        player.shuffleModeEnabled = false
        val before = ShuffleMemory.before ?: return
        ShuffleMemory.before = null
        ShuffleMemory.known.clear()
        val from = shown + 1
        val items = (from until player.mediaItemCount).map(player::getMediaItemAt)
        val restored = QueueShuffle.restore(items, ShuffleMemory::restorable, before) { it.mediaId }
        if (restored != items) replaceAfter(player, from, restored)
    }

    /**
     * The list playing was still loading when it was started, and [all] of it is here now, in the
     * list's order; [have] are the ids it was started with. Shuffled, its other songs are mixed
     * in with those still to come by [order], rather than all coming last: the song at [shown]
     * and the next one (it may be loading, or blending in already) stay, songs queued by hand
     * come next, and AutoPlay's last. Smart shuffle's picks still to come leave, as it picks
     * again for the whole list. Not shuffled, the others follow the list's songs. False when
     * there was nothing to add, or none of the list is left to come (Up next was cleared).
     */
    fun addRest(player: Player, shown: Int, all: List<Song>, have: Set<String>, source: String?, order: (List<MediaItem>) -> List<MediaItem> = ::shuffled): Boolean {
        val from = shown + 1
        val items = (from until player.mediaItemCount).map(player::getMediaItemAt)
        if (items.none { it.queueTier == QueueTier.CONTEXT }) return false
        val before = ShuffleMemory.before
        val mixing = before != null || SmartShuffle.on.value
        val kept = SmartShuffle.kept()
        val staying = if (!mixing) items else items.filterIndexed { i, it -> i == 0 || it.mediaId in kept || !it.toSong().smartShuffle }
        val queued = (0 until from).mapTo(HashSet()) { player.getMediaItemAt(it).mediaId }
        staying.mapTo(queued) { it.mediaId }
        val rest = all.withIndex().filter { (_, s) -> s.videoId !in have && s.videoId !in queued }
            .map { (i, s) -> s.copy(queueTier = QueueTier.CONTEXT, queueSource = source).toMediaItem().atListPosition(i) }
        if (rest.isEmpty()) return false
        val out = if (mixing) {
            val (own, others) = staying.drop(1).partition { it.queueTier == QueueTier.CONTEXT || it.toSong().smartShuffle }
            val (byHand, auto) = others.partition { it.queueTier == QueueTier.USER }
            staying.take(1) + byHand + order(own + rest) + auto
        } else {
            val at = staying.indexOfLast { it.queueTier == QueueTier.CONTEXT } + 1
            staying.take(at) + rest + staying.drop(at)
        }
        if (before != null) {
            ShuffleMemory.before = wholeOrder(all, before)
            rest.mapTo(ShuffleMemory.known) { it.mediaId }
        }
        val same = items.zip(out).takeWhile { (a, b) -> a === b }.size
        replaceAfter(player, from + same, out.drop(same))
        return true
    }

    /** What shuffle off puts back once the list is [all] here: its order, then what [before] had besides (AutoPlay's). */
    fun wholeOrder(all: List<Song>, before: List<MediaItem>): List<MediaItem> {
        val ids = all.mapTo(HashSet()) { it.videoId }
        return all.map { MediaItem.Builder().setMediaId(it.videoId).build() } + before.filter { it.mediaId !in ids }
    }

    /** No recall here: what this very shuffle opened with a moment ago would be sent to the back. */
    private fun shuffled(songs: List<MediaItem>): List<MediaItem> = QueueEngine.shuffle(
        songs, Random, ListenerProfile.current(History.records.value, LibraryStore.liked.value),
        style = AppSettings.playback.value.shuffleStyle,
    ) { it.toSong() }

    /**
     * Hands the player [items] as everything after the song at [from] - 1, in chunks for a long
     * queue. The song playing stays where it is and keeps playing.
     */
    fun replaceAfter(player: Player, from: Int, items: List<MediaItem>) {
        player.removeMediaItems(from, player.mediaItemCount)
        items.chunked(CHUNK).forEach { player.addMediaItems(it) }
    }

    private const val CHUNK = 150
}
