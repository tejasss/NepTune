package com.opentune.data.match

import com.opentune.data.server.SealedLinks

/**
 * Short links to a [TasteCard], to send in a message (see [SealedLinks]). A code on screen still holds
 * the whole card, and so does a link made when the server can't be had. The website opens these too and
 * hands the app the card itself, for versions that don't know them.
 */
object TasteLinks {
    /** What came of opening a link. */
    sealed interface Opened {
        data class Card(val card: TasteCard) : Opened
        /** Past its thirty days, or never was. */
        data object Gone : Opened
        /** The server couldn't be asked; the link may well be good. */
        data object NoAnswer : Opened
        /** There's something there and it isn't a card, or the key doesn't fit. */
        data object Broken : Opened
    }

    internal val links = SealedLinks("match", "opentune/taste/link/1")

    /** The short link for [link], a card's own; [link] itself when one can't be made soon enough, or it isn't a card's. */
    suspend fun toSend(link: String): String =
        if (link.startsWith(TasteCard.LINK)) links.make(link.removePrefix(TasteCard.LINK)) ?: link else link

    /** Whether [text] has a short link in it. A whole card is never this short: see [TasteCard.enough]. */
    fun isIn(text: String?): Boolean = links.isIn(text)

    /** The card behind the short link in [text]. */
    suspend fun open(text: String): Opened = when (val o = links.open(text)) {
        is SealedLinks.Opened.Text -> TasteCard.decode(o.text)?.let(Opened::Card) ?: Opened.Broken
        SealedLinks.Opened.Gone -> Opened.Gone
        SealedLinks.Opened.NoAnswer -> Opened.NoAnswer
        SealedLinks.Opened.Broken -> Opened.Broken
    }
}
