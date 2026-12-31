package com.opentune.data.match

import com.opentune.data.metadata.ArtistGenres
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Two [TasteCard]s side by side: how alike they are, what they share, and a blend of both. It's
 * the same whichever way round they're given, so two phones holding the same two cards show
 * the same figure and the same songs in the same order.
 */
class TasteMatch(val mine: TasteCard, val theirs: TasteCard) {
    /** Whose song it is in the blend. */
    enum class From { BOTH, ME, THEM }
    data class Pick(val videoId: String, val from: From)

    /** Artists both play, the ones that matter most to both first. */
    val sharedArtists: List<String> = shared(mine.artists, theirs.artists)
    val sharedGenres: List<String> = shared(mine.genres, theirs.genres)
    val sharedSongs: List<String> = theirs.songs.toSet().let { t -> mine.songs.filter { it in t } }

    /** Their most played artists that aren't among mine: something to try. */
    val theirsToTry: List<String> = mine.artists.mapTo(HashSet()) { ArtistGenres.key(it.name) }
        .let { known -> theirs.artists.map { it.name }.filterNot { ArtistGenres.key(it) in known } }

    /** 0..100. Two of the same card make 100; nothing in common makes 0. */
    val percent: Int = run {
        // Artists say the most; a shared genre counts even when the artists in it differ; the
        // same songs are rare and add the rest. Someone whose genres aren't known yet is
        // judged on the other two.
        val parts = buildList {
            add(0.45 to alike(mine.artists, theirs.artists))
            if (mine.genres.isNotEmpty() && theirs.genres.isNotEmpty()) add(0.35 to alike(mine.genres, theirs.genres))
            val fewest = minOf(mine.songs.size, theirs.songs.size)
            if (fewest > 0) add(0.20 to sharedSongs.size.toDouble() / fewest)
        }
        // A handful in common out of fifteen already feels like a lot, so small shares are lifted.
        (parts.sumOf { (w, x) -> w * x.coerceIn(0.0, 1.0).pow(LIFT) } / parts.sumOf { it.first } * 100).roundToInt()
    }

    /** The blend: songs both play, then one from each in turn, most played first. */
    val blend: List<Pick> = run {
        // The same person leads on both phones.
        val mineLead = compareValuesBy(mine, theirs, { it.id }, { it.code }) <= 0
        val both = sharedSongs.toSet()
        // By both ranks together, so neither phone's order decides.
        val together = both.sortedWith(compareBy({ mine.songs.indexOf(it) + theirs.songs.indexOf(it) }, { it })).map { Pick(it, From.BOTH) }
        val me = mine.songs.filterNot { it in both }.map { Pick(it, From.ME) }
        val them = theirs.songs.filterNot { it in both }.map { Pick(it, From.THEM) }
        val (first, second) = if (mineLead) me to them else them to me
        together + (0 until maxOf(first.size, second.size)).flatMap { listOfNotNull(first.getOrNull(it), second.getOrNull(it)) }
    }

    private companion object {
        const val LIFT = 0.7

        fun shares(list: List<TasteCard.Taste>): Map<String, Double> {
            val sum = list.sumOf { it.weight }.toDouble()
            val out = HashMap<String, Double>()
            list.forEach { out.merge(ArtistGenres.key(it.name), it.weight / sum, Double::plus) }
            return out
        }

        /** 0..1: how much two sets of listening overlap (the Bhattacharyya coefficient). */
        fun alike(a: List<TasteCard.Taste>, b: List<TasteCard.Taste>): Double {
            val q = shares(b)
            return shares(a).entries.sortedBy { it.key }.sumOf { (k, p) -> sqrt(p * (q[k] ?: 0.0)) }
        }

        fun shared(a: List<TasteCard.Taste>, b: List<TasteCard.Taste>): List<String> {
            val q = shares(b)
            val p = shares(a)
            return a.distinctBy { ArtistGenres.key(it.name) }
                .mapNotNull { t -> ArtistGenres.key(t.name).let { k -> q[k]?.let { Triple(t.name, p.getValue(k) * it, k) } } }
                .sortedWith(compareByDescending<Triple<String, Double, String>> { it.second }.thenBy { it.third })
                .map { it.first }
        }
    }
}
