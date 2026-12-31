package com.opentune.data.match

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.MusicRepository
import com.opentune.data.SavedFile
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.metadata.ArtistGenres
import com.opentune.data.together.Schnorr
import com.opentune.data.together.Together
import com.opentune.data.together.hexToBytes
import com.opentune.data.together.toHex
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Someone whose card this phone has: the card, and the names of the songs on it once looked up. */
@Serializable
data class TasteFriend(
    val code: String,
    val addedAt: Long,
    val songs: List<SongRef> = emptyList(),
    /** When this phone's card was sent to them, or theirs came in answer to it: they have the match too. */
    val sharedAt: Long? = null,
    /** Whether it's been asked if they should get this phone's card. */
    val asked: Boolean = false,
    /** When they were told they'd been added; null for those added before there was a way to. */
    val toldAt: Long? = null,
    /** Their phone said that word came. */
    val toldCame: Boolean = false,
    /** Their phone said this phone's card came. */
    val cardCame: Boolean = false,
    /** When they asked for this phone's card, while that waits for an answer. */
    val wantsAt: Long? = null,
    /** They've signed a message, so one that isn't can't be theirs. */
    val signs: Boolean = false,
) {
    @kotlinx.serialization.Transient
    val card: TasteCard? = TasteCard.decode(code)

    /** Who they are: their mail key, which only they can sign with. A code from before those has only its number. */
    @kotlinx.serialization.Transient
    val key: String = card?.let { it.mail ?: "id:${it.id}" }.orEmpty()
}

/** Someone who said they have this phone's card. Only their name and key: their taste is theirs to share. */
@Serializable
data class TasteFollower(
    val key: String,
    val id: Int,
    val name: String,
    /** When what's known of them was written, by their own clock. */
    val at: Long,
    /** Not looked at yet. */
    val fresh: Boolean = true,
    /** When they were asked for their card. */
    val askedAt: Long? = null,
    /** Their phone said the question came. */
    val askCame: Boolean = false,
    /** They've signed a message, so one that isn't can't be theirs. */
    val signs: Boolean = false,
)

/** Someone nothing is taken from. */
@Serializable
data class TasteBlocked(val key: String, val name: String)

/** A message to go, or gone and not yet answered. It has its own address, so it outlives the friend it's about. */
@Serializable
internal data class TasteOutgoing(
    val mid: String,
    /** A [TasteMail.Type]'s word. */
    val type: String,
    val to: String,
    /** The name it was agreed to go under. */
    val name: String = "",
    /** For an "it came": which message. */
    val about: String = "",
    val tries: Int = 0,
    val triedAt: Long = 0,
) {
    fun due(now: Long) = tries == 0 || tries in 1 until TasteMatches.MAX_TRIES && now - triedAt >= TasteMail.KEEP_DAYS * TasteMail.DAY_MS
}

/** Everyone this phone has added or was added by, and what its own card is made with. Kept on the phone only. */
object TasteMatches {
    @Serializable
    private data class Doc(
        val id: Int = 0,
        val name: String? = null,
        val friends: List<TasteFriend> = emptyList(),
        /** The key messages sent here are sealed to, and this phone's are signed with (see [TasteMail]). */
        val mailKey: String? = null,
        /** When someone was last given a way to write here (a code shown or sent, a message): how long an answer may come. */
        val givenAt: Long = 0,
        /** Up to 1.13.0, the friends this phone's card was still to go to. Read once, then [mail] holds them. */
        val outbox: List<Int> = emptyList(),
        /** Mail already dealt with, which the relays give again until it runs out. */
        val seen: List<String> = emptyList(),
        // ---- Since 1.13.1 ----
        /** 2 once this version has read it. */
        val version: Int = 0,
        val followers: List<TasteFollower> = emptyList(),
        val blocked: List<TasteBlocked> = emptyList(),
        val mail: List<TasteOutgoing> = emptyList(),
        /** Messages already acted on, by the number they keep however often they're sent. */
        val handled: List<String> = emptyList(),
        /** People let go, and the time of the last thing heard from them: nothing older brings them back. */
        val gone: Map<String, Long> = emptyMap(),
        /** People unfollowed: a card of theirs doesn't put them back unless it was asked for. */
        val dropped: List<String> = emptyList(),
        /** The name was shown, and agreed to go to people as they're added. */
        val nameAgreed: Boolean = false,
        /** When the relays were last asked. */
        val checkedAt: Long = 0,
    )

    sealed interface Added {
        data class Friend(val key: String) : Added
        /** Their own code, scanned off their own screen. */
        data object Own : Added
        data object Unreadable : Added
    }

    /** What's known of a message to someone: never more than that. */
    enum class Status {
        /** Nothing sent, nothing to send. */
        NONE,
        /** Added from a code too old to carry a key: there's no way to tell them. */
        UNREACHABLE,
        /** Not out yet: there's been no connection. */
        WAITING,
        /** Left with the relays. Whether it came isn't known (a friend on 1.13.0 never says). */
        SENT,
        /** Their phone said it came. */
        DELIVERED,
        /** Sent as often as it will be, with no word back. */
        UNANSWERED,
    }

    enum class Side { FRIENDS, FOLLOWERS, FOLLOWING }

    /** One person as the Friends page shows them. */
    data class Person(
        val key: String,
        val name: String,
        val side: Side,
        /** Null for someone whose card this phone doesn't have: there's no match to show. */
        val card: TasteCard? = null,
        val status: Status = Status.NONE,
        /** Followers: their card was asked for, and hasn't come. */
        val requested: Boolean = false,
        /** They asked for this phone's card. */
        val wants: Boolean = false,
        val fresh: Boolean = false,
        /** Whether this phone's card has been sent, or is on its way. */
        val shared: Boolean = false,
    ) {
        val reachable get() = TasteMail.isKey(key)
    }

    /** Everyone, each in the one place they belong. */
    data class Circle(
        val friends: List<Person> = emptyList(),
        val followers: List<Person> = emptyList(),
        val following: List<Person> = emptyList(),
        val blocked: List<TasteBlocked> = emptyList(),
    ) {
        /** People waiting for this phone's card. */
        val requests get() = (friends + following).filter { it.wants }
        /** New followers and requests: what there is to look at. */
        val news get() = (friends + followers).count { it.fresh } + requests.size
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val doc = MutableStateFlow(Doc())
    private var saved: SavedFile? = null

    private val _friends = MutableStateFlow<List<TasteFriend>>(emptyList())
    /** Newest first. */
    val friends: StateFlow<List<TasteFriend>> = _friends.asStateFlow()
    private val _name = MutableStateFlow<String?>(null)
    /** The name friends see; null until one is chosen. */
    val name: StateFlow<String?> = _name.asStateFlow()

    private val _circle = MutableStateFlow(Circle())
    val circle: StateFlow<Circle> = _circle.asStateFlow()
    private val _reachable = MutableStateFlow(false)
    /** Whether anyone has a way to write here, so a page needs to listen. */
    val reachable: StateFlow<Boolean> = _reachable.asStateFlow()
    private val _outbox = MutableStateFlow<List<TasteOutgoing>>(emptyList())
    internal val outbox: StateFlow<List<TasteOutgoing>> = _outbox.asStateFlow()
    private val _arrivals = MutableSharedFlow<Arrival>(extraBufferCapacity = 8)
    /** People who added this phone, asked for its card or sent theirs, as they come in. */
    val arrivals: SharedFlow<Arrival> = _arrivals.asSharedFlow()
    data class Arrival(val key: String, val name: String, val kind: Kind, val percent: Int = 0) {
        enum class Kind { FOLLOW, REQUEST, MATCH }
    }

    @Synchronized
    fun init(context: Context) {
        val store = SavedFile(File(context.filesDir, "taste_matches.json"), "TasteMatch").also { saved = it }
        val read = store.read(Doc()) { json.decodeFromString(Doc.serializer(), it) }
        // Android's own backup brings the file to a new phone, where this mark (kept out of backups) isn't:
        // what was waiting to go when it was made mustn't go again.
        val here = File(context.noBackupFilesDir, "taste_matches_here")
        val moved = read.version >= VERSION && !here.exists()
        runCatching { here.createNewFile() }
        set(if (moved) quiet(read) else upgraded(read, sendWaiting = true))
        TasteMailbox.init()
    }

    /** A file from 1.13.0 or older, with its waiting cards as messages; the same [read] otherwise. */
    private fun upgraded(read: Doc, sendWaiting: Boolean): Doc {
        if (read.version >= VERSION) return read
        val waiting = read.outbox.toSet()
        fun waits(f: TasteFriend) = f.card?.let { it.id in waiting && it.mail != null } == true
        return read.copy(
            version = VERSION, outbox = emptyList(),
            // From a backup, a card that was waiting may long have gone: it's theirs to send again.
            friends = if (sendWaiting) read.friends else read.friends.map { if (waits(it)) it.copy(sharedAt = null) else it },
            mail = if (!sendWaiting) emptyList()
            else read.friends.filter(::waits).map { TasteOutgoing(TasteMail.newMid(), TasteMail.Type.CARD.word, it.key, tidy(read.name.orEmpty())) },
        )
    }

    /** [read] with nothing left to send by itself: what had gone stays as sent, what hadn't is undone. */
    private fun quiet(read: Doc): Doc {
        val new = upgraded(read, sendWaiting = false)
        fun waiting(type: TasteMail.Type) = new.mail.filter { it.tries == 0 && it.type == type.word }.mapTo(HashSet()) { it.to }
        val cards = waiting(TasteMail.Type.CARD); val told = waiting(TasteMail.Type.FOLLOW); val asks = waiting(TasteMail.Type.REQUEST)
        return new.copy(
            friends = new.friends.map { f -> f.copy(sharedAt = f.sharedAt.takeUnless { f.key in cards }, toldAt = f.toldAt.takeUnless { f.key in told }) },
            followers = new.followers.map { if (it.key in asks) it.copy(askedAt = null) else it },
            mail = new.mail.filter { it.tries > 0 && it.type in SHOWN }.map { it.copy(tries = MAX_TRIES) },
        )
    }

    private fun set(next: Doc) {
        doc.value = next.copy(
            friends = next.friends.filter { it.card != null }.distinctBy { it.key },
            followers = next.followers.distinctBy { it.key },
        )
        _friends.value = doc.value.friends
        _name.value = doc.value.name
        _outbox.value = doc.value.mail
        _circle.value = circleOf(doc.value)
        _reachable.value = doc.value.givenAt > 0
    }

    private fun circleOf(d: Doc): Circle {
        val followers = d.followers.associateBy { it.key }
        val mail = d.mail.groupBy { it.to }
        val mine = d.friends.map { f ->
            val follower = followers[f.key]
            fun going(type: TasteMail.Type) = mail[f.key]?.lastOrNull { it.type == type.word }
            val card = going(TasteMail.Type.CARD)
            // They have this phone's card when they said so, or once it's been sent to them.
            val both = follower != null || f.sharedAt != null && card?.tries != 0
            val status = when {
                f.card?.mail == null -> if (both) Status.NONE else Status.UNREACHABLE
                f.sharedAt != null -> state(card, f.cardCame)
                f.toldAt != null -> state(going(TasteMail.Type.FOLLOW), f.toldCame)
                else -> Status.NONE
            }
            Person(f.key, f.card?.name.orEmpty(), if (both) Side.FRIENDS else Side.FOLLOWING, f.card, status,
                wants = f.wantsAt != null, fresh = follower?.fresh == true, shared = f.sharedAt != null)
        }
        val keys = d.friends.mapTo(HashSet()) { it.key }
        val theirs = d.followers.filter { it.key !in keys }.map { f ->
            val ask = mail[f.key]?.lastOrNull { it.type == TasteMail.Type.REQUEST.word }
            Person(f.key, f.name, Side.FOLLOWERS, status = if (f.askedAt == null) Status.NONE else state(ask, f.askCame), requested = f.askedAt != null, fresh = f.fresh)
        }
        return Circle(mine.filter { it.side == Side.FRIENDS }, theirs, mine.filter { it.side == Side.FOLLOWING }, d.blocked)
    }

    private fun state(m: TasteOutgoing?, came: Boolean) = when {
        came -> Status.DELIVERED
        // Nothing of this phone's to follow up: they scanned its code, or it went before there was word back.
        m == null -> Status.NONE
        m.tries == 0 -> Status.WAITING
        m.tries >= MAX_TRIES -> Status.UNANSWERED
        else -> Status.SENT
    }

    @Synchronized
    private fun update(change: (Doc) -> Doc) {
        val next = change(doc.value)
        if (next == doc.value) return
        set(next)
        // Small and rare, so each change is written as it's made.
        scope.launch { save() }
    }

    /**
     * [change] kept only once it's on disk: what came in a message, and that the message was dealt
     * with, are written together or not at all. A crash or a full disk then leaves the message
     * unread, and the relays give it again.
     */
    @Synchronized
    private fun commit(change: (Doc) -> Doc): Boolean {
        val next = change(doc.value)
        if (next == doc.value) return true
        val written = runCatching { saved?.write(json.encodeToString(Doc.serializer(), next)) }
            .onFailure { Log.w("TasteMatch", "Couldn't keep a message; it's read again later", it) }.isSuccess
        if (written) set(next)
        return written
    }

    @Synchronized
    internal fun save() {
        runCatching { saved?.write(json.encodeToString(Doc.serializer(), doc.value)) }
            .onFailure { Log.w("TasteMatch", "Couldn't save matches", it) }
    }

    private fun tidy(name: String) = TasteCard.tidyName(name)

    fun setName(name: String) = update { it.copy(name = TasteCard.tidyName(name).ifEmpty { null }) }

    /** The name to put on the card: the one chosen, else the one used in rooms. */
    fun nameOr(fallback: String?): String =
        TasteCard.tidyName(name.value ?: Together.savedName.ifBlank { fallback.orEmpty() })

    private fun myId(): Int {
        if (doc.value.id == 0) update { d -> if (d.id != 0) d else d.copy(id = generateSequence { SecureRandom().nextInt() }.first { it != 0 }) }
        return doc.value.id
    }

    /** This phone's card as its listening stands now. */
    fun myCard(name: String, records: List<PlayRecord> = History.records.value, liked: List<SongRef> = LibraryStore.liked.value): TasteCard {
        val card = TasteCard.of(myId(), name, records, liked, ArtistGenres::genreOf, LibraryStore.hidden.value,
            mail = Schnorr.publicKey(mailKey().hexToBytes()).toHex())
        // As the friend's phone will read it, so both work from the very same figures.
        return TasteCard.decode(card.code) ?: card
    }

    /** Looks up the genres of the artists on the card, so the first match isn't made without them. */
    suspend fun learnGenres(card: TasteCard) = ArtistGenres.learn(card.artists.map { it.name }, TasteCard.MAX_ARTISTS)

    // ---- Messages back and forth (see TasteMail) ----

    /** The public half of [mailKey]: whose mail this phone takes. */
    fun publicKey(): String = Schnorr.publicKey(mailKey().hexToBytes()).toHex()

    internal fun mailKey(): String {
        if (doc.value.mailKey == null) update { d -> if (d.mailKey != null) d else d.copy(mailKey = TasteMail.newKey().toHex()) }
        return doc.value.mailKey!!
    }

    /** The card as it goes to a friend, with the name last shown on it. */
    internal fun currentCard(): TasteCard = myCard(myName())
    /** The account's first name, where no other was chosen: the page knows it. */
    @Volatile var shownName: String? = null

    /** The name people are told: what's shown before the first one is, and goes with each message since. */
    fun myName(): String = nameOr(shownName)

    /** Whether the name was shown and agreed to: it can come from the account, so it's never sent unseen. */
    val nameAgreed: Boolean get() = doc.value.nameAgreed
    /** [shown] is what people are told from now on, until it's changed here: not whatever the account says later. */
    fun agreeToName(shown: String = myName()) = update { it.copy(nameAgreed = true, name = tidy(shown).ifEmpty { it.name }) }

    /** This phone's code is on show or was sent: an answer may come in the days after. */
    fun given(now: Long = TasteMailbox.clock()) = update { if (now - it.givenAt < 60_000) it else it.copy(givenAt = now) }

    internal fun expectsMail(now: Long): Boolean = doc.value.givenAt > 0 && now - doc.value.givenAt < TasteMail.KEEP_DAYS * TasteMail.DAY_MS
    /** A link lives longer than a week, so whoever ever gave one out looks once a day after that. */
    internal fun dailyCheckDue(now: Long): Boolean = doc.value.let { it.givenAt > 0 && now - it.checkedAt >= TasteMail.DAY_MS }
    internal fun checked(now: Long) = update { it.copy(checkedAt = now) }
    internal fun hasMailToSend(now: Long): Boolean = nextDue(now) != null
    /** The next message to go, those not sent yet first. */
    internal fun nextDue(now: Long): TasteOutgoing? =
        doc.value.mail.filter { it.due(now) }.minWithOrNull(compareBy({ it.type == TasteMail.Type.ACK.word }, { it.tries }))

    /** [out] as it's written now; null when there's nothing left to send (too little listening for a card). */
    internal fun message(out: TasteOutgoing, now: Long): TasteMail.Message? {
        val type = TasteMail.Type.entries.firstOrNull { it.word == out.type } ?: return null
        val card = if (type == TasteMail.Type.CARD) myCard(out.name.ifBlank { nameOr(null) }).takeIf { it.enough } ?: return null else null
        return TasteMail.Message(type, out.mid, "", now, out.name, myId(), card, out.about)
    }

    /** [mid] was handed to the relays. An "it came" is done with then; the others wait for theirs. */
    internal fun tried(mid: String, now: Long) = update { d ->
        d.copy(mail = d.mail.mapNotNull { m ->
            when {
                m.mid != mid -> m
                m.type == TasteMail.Type.ACK.word || m.type == TasteMail.Type.UNFOLLOW.word && m.tries + 1 >= MAX_TRIES -> null
                else -> m.copy(tries = m.tries + 1, triedAt = now)
            }
        })
    }

    /** [mid] can't be written: it's dropped, and a card that was to go is one that hasn't. */
    internal fun unsendable(mid: String) = update { d ->
        val m = d.mail.firstOrNull { it.mid == mid } ?: return@update d
        d.copy(mail = d.mail - m, friends = if (m.type != TasteMail.Type.CARD.word) d.friends else d.friends.map { if (it.key == m.to) it.copy(sharedAt = null) else it })
    }

    /** What's going, by kind and the name on it: for the app module's tests, which can't see [outbox]. */
    @androidx.annotation.VisibleForTesting
    fun outbox(): List<Pair<String, String>> = outbox.value.map { it.type to it.name }

    private fun Doc.sending(type: TasteMail.Type, to: String, name: String = "", about: String = "") =
        // One of a kind to each person: the newer stands for the older.
        copy(mail = mail.filterNot { it.to == to && it.type == type.word && it.about == about }.let { left ->
            // A crowd writing at once is answered as far as it goes.
            if (type == TasteMail.Type.ACK && left.count { it.type == type.word } >= MAX_ACKS) left else left + TasteOutgoing(TasteMail.newMid(), type.word, to, name, about)
        })

    private fun Doc.notSending(to: String, vararg types: TasteMail.Type) = copy(mail = mail.filterNot { m -> m.to == to && types.any { it.word == m.type } })
    private fun Doc.friend(key: String, change: (TasteFriend) -> TasteFriend) = copy(friends = friends.map { if (it.key == key) change(it) else it })
    private fun Doc.follower(key: String, change: (TasteFollower) -> TasteFollower) = copy(followers = followers.map { if (it.key == key) change(it) else it })

    // ---- What the listener does ----

    /**
     * Adds [card]'s owner and tells them so, under [myName], once: scanned again, they aren't told
     * again. The name must have been agreed to first ([agreeToName]); until then nothing is sent.
     */
    fun follow(card: TasteCard?, now: Long = TasteMailbox.clock()): Added {
        val added = add(card, now)
        if (added is Added.Friend) { tell(added.key, now); TasteMailbox.visit(now) }
        return added
    }

    private fun tell(key: String, now: Long) = update { d ->
        val f = d.friends.firstOrNull { it.key == key }
        if (f == null || f.toldAt != null || !d.nameAgreed || !TasteMail.isKey(key)) d
        else d.notSending(key, TasteMail.Type.UNFOLLOW).sending(TasteMail.Type.FOLLOW, key, myName())
            .friend(key) { it.copy(toldAt = now, toldCame = false) }.copy(givenAt = now)
    }

    /** This phone's own code. */
    fun isMine(card: TasteCard): Boolean = card.id == doc.value.id

    /** Whether there's a way to tell [key] anything. */
    fun friendIsReachable(key: String): Boolean = TasteMail.isKey(key)

    /** Whether adding [card]'s owner will tell them, so the name has to be agreed to first. */
    fun willTell(card: TasteCard): Boolean = card.mail != null && card.id != doc.value.id && friends.value.none { it.key == card.mail && it.toldAt != null }

    /** Sends this phone's card to a friend, now or as soon as there's a connection. Again, if it went before. */
    fun shareBack(key: String, now: Long = TasteMailbox.clock()) {
        update { d ->
            if (d.friends.none { it.key == key } || !TasteMail.isKey(key)) d
            else d.sending(TasteMail.Type.CARD, key, myName())
                .friend(key) { it.copy(sharedAt = now, asked = true, cardCame = false, wantsAt = null) }.copy(givenAt = now)
        }
        TasteMailbox.visit(now)
    }

    /** Asks a follower for their card: it comes only if they choose to send it. Again, if it was asked before. */
    fun followBack(key: String, now: Long = TasteMailbox.clock()) {
        update { d ->
            if (d.followers.none { it.key == key }) d
            else d.sending(TasteMail.Type.REQUEST, key, myName()).follower(key) { it.copy(askedAt = now, askCame = false, fresh = false) }.copy(givenAt = now, dropped = d.dropped - key)
        }
        TasteMailbox.visit(now)
    }

    /** Sends whatever there last was to say to [key] again. */
    fun resend(key: String, now: Long = TasteMailbox.clock()) {
        val f = friend(key)
        when {
            f == null -> followBack(key, now)
            f.sharedAt != null -> shareBack(key, now)
            else -> { update { it.friend(key) { x -> x.copy(toldAt = null) } }; tell(key, now); TasteMailbox.visit(now) }
        }
    }

    fun asked(key: String) = update { it.friend(key) { f -> f.copy(asked = true) } }

    /** Their wish for this phone's card, put aside. It can still be sent later. */
    fun notNow(key: String) = update { it.friend(key) { f -> f.copy(wantsAt = null) } }

    /** The followers shown have been looked at. */
    fun looked(keys: Collection<String>) = update { d -> d.copy(followers = d.followers.map { if (it.fresh && it.key in keys) it.copy(fresh = false) else it }) }

    /** Drops [key]'s card, and tells them it's gone if they knew it was here. They may keep this phone's. */
    fun unfollow(key: String, now: Long = TasteMailbox.clock()) {
        update { d ->
            val f = d.friends.firstOrNull { it.key == key } ?: return@update d
            // Word that never left needs no taking back.
            fun went(type: TasteMail.Type) = d.mail.none { it.to == key && it.type == type.word && it.tries == 0 }
            val knew = TasteMail.isKey(key) && (f.toldAt != null && went(TasteMail.Type.FOLLOW) || f.sharedAt != null && went(TasteMail.Type.CARD))
            val left = d.notSending(key, TasteMail.Type.FOLLOW, TasteMail.Type.CARD).copy(friends = d.friends - f, dropped = (d.dropped - key + key).takeLast(MAX_GONE))
            if (knew) left.sending(TasteMail.Type.UNFOLLOW, key) else left
        }
        TasteMailbox.visit(now)
    }

    /** Takes [key] off the followers. They aren't told, and may keep the card they have. */
    fun removeFollower(key: String) = update { d ->
        val f = d.followers.firstOrNull { it.key == key } ?: return@update d
        d.notSending(key, TasteMail.Type.REQUEST).copy(followers = d.followers - f).letGo(key, f.at).friend(key) { it.copy(sharedAt = null, cardCame = false, wantsAt = null) }
    }

    /** Nothing more from [key], and nothing to them: they aren't told, only never answered. */
    fun block(key: String) = update { d ->
        if (!TasteMail.isKey(key) || d.blocked.any { it.key == key }) return@update d
        val name = d.friends.firstOrNull { it.key == key }?.card?.name ?: d.followers.firstOrNull { it.key == key }?.name ?: ""
        d.copy(
            blocked = d.blocked + TasteBlocked(key, name), friends = d.friends.filterNot { it.key == key },
            followers = d.followers.filterNot { it.key == key }, mail = d.mail.filterNot { it.to == key },
        ).letGo(key, d.followers.firstOrNull { it.key == key }?.at ?: 0)
    }

    fun unblock(key: String) = update { d -> d.copy(blocked = d.blocked.filterNot { it.key == key }) }

    private fun Doc.letGo(key: String, at: Long) =
        copy(gone = ((gone - key) + (key to maxOf(at, gone[key] ?: 0))).entries.toList().takeLast(MAX_GONE).associate { it.key to it.value })

    // ---- What comes in ----

    /** Whether a piece of mail hasn't been dealt with yet. */
    internal fun firstSight(event: String): Boolean = event !in doc.value.seen

    /**
     * Acts on one message, [event]'s, and remembers that it did in the same save. Anyone the code
     * reached can write, so a stranger can only ever speak for themselves, and there's an end to
     * how many are kept. Nothing is said back until what came is safely on disk.
     */
    internal fun received(m: TasteMail.Message, event: String, now: Long = TasteMailbox.clock()) {
        var news: Arrival? = null
        val me = Schnorr.publicKey(mailKey().hexToBytes()).toHex()
        myId()
        if (m.from == me || doc.value.blocked.any { it.key == m.from }) return
        val kept = commit { d ->
            val read = d.copy(seen = (d.seen + event).takeLast(MAX_SEEN))
            val reply = m.signed && m.type != TasteMail.Type.ACK
            // Sent again because this phone's answer didn't reach them: answered again, and no more than that.
            if (reply && m.mid in d.handled) return@commit read.sending(TasteMail.Type.ACK, m.from, about = m.mid)
            val before = read.copy(handled = if (m.signed) (read.handled + m.mid).takeLast(MAX_SEEN) else read.handled)
            val old = m.at <= (d.gone[m.from] ?: 0)
            val (next, arrival) = when {
                old && m.type != TasteMail.Type.ACK -> before to null
                else -> when (m.type) {
                    TasteMail.Type.FOLLOW -> before.followedBy(m)
                    TasteMail.Type.UNFOLLOW -> before.droppedBy(m)
                    TasteMail.Type.REQUEST -> before.askedBy(m, now)
                    TasteMail.Type.ACK -> before.heardFrom(m)
                    TasteMail.Type.CARD -> before.sentCardBy(m, now)
                } ?: return@commit d
            }
            news = arrival
            if (reply) next.sending(TasteMail.Type.ACK, m.from, about = m.mid) else next
        }
        if (kept) news?.let { a -> _arrivals.tryEmit(if (a.kind == Arrival.Kind.MATCH) a.copy(percent = TasteMatch(currentCard(), m.card!!).percent) else a) }
    }

    /** Null in place of a new document: there's no room, or no right to it, and nothing is kept or said. */
    private fun Doc.followedBy(m: TasteMail.Message): Pair<Doc, Arrival?>? {
        val known = followers.firstOrNull { it.key == m.from }
        val signed = friend(m.from) { it.copy(signs = true) }
        if (known != null) return (if (m.at > known.at) signed.follower(m.from) { it.copy(name = m.name, id = m.id, at = m.at, signs = true) } else signed) to null
        if (followers.size >= MAX_FOLLOWERS) return null
        return signed.copy(followers = listOf(TasteFollower(m.from, m.id, m.name, m.at, signs = true)) + followers) to Arrival(m.from, m.name, Arrival.Kind.FOLLOW)
    }

    private fun Doc.droppedBy(m: TasteMail.Message): Pair<Doc, Arrival?> {
        val known = followers.firstOrNull { it.key == m.from }
        // Written before what's already known of them: the relays give mail in any order.
        if (known != null && m.at < known.at) return this to null
        // They no longer have this phone's card, so there's nothing to follow back or answer.
        return notSending(m.from, TasteMail.Type.REQUEST, TasteMail.Type.CARD).copy(followers = followers.filterNot { it.key == m.from }).letGo(m.from, m.at)
            .friend(m.from) { it.copy(sharedAt = null, cardCame = false, wantsAt = null, signs = true) } to null
    }

    private fun Doc.askedBy(m: TasteMail.Message, now: Long): Pair<Doc, Arrival?>? {
        // Only someone whose card is here can be asking to follow back; anyone else has nothing to wait for.
        val f = friends.firstOrNull { it.key == m.from } ?: return this to null
        val going = mail.firstOrNull { it.to == m.from && it.type == TasteMail.Type.CARD.word }
        // Already chosen to share, and it hasn't come: it goes again now, with nothing to ask.
        if (going != null) return copy(mail = mail.map { if (it === going) it.copy(tries = 0) else it }).friend(m.from) { it.copy(signs = true) } to null
        if (f.wantsAt != null) return this to null
        return friend(m.from) { it.copy(wantsAt = now, signs = true) } to Arrival(m.from, f.card?.name.orEmpty(), Arrival.Kind.REQUEST)
    }

    private fun Doc.heardFrom(m: TasteMail.Message): Pair<Doc, Arrival?> {
        val sent = mail.firstOrNull { it.mid == m.about && it.to == m.from } ?: return this to null
        val left = copy(mail = mail - sent)
        return when (sent.type) {
            TasteMail.Type.FOLLOW.word -> left.friend(m.from) { it.copy(toldCame = true, signs = true) }
            TasteMail.Type.CARD.word -> left.friend(m.from) { it.copy(cardCame = true, toldCame = true, signs = true) }
            TasteMail.Type.REQUEST.word -> left.follower(m.from) { it.copy(askCame = true) }
            else -> left
        } to null
    }

    private fun Doc.sentCardBy(m: TasteMail.Message, now: Long): Pair<Doc, Arrival?>? {
        val card = m.card ?: return null
        if (card.id == id || !card.enough || card.mail != m.from) return null
        val before = friends.firstOrNull { it.key == m.from }
        // 1.13.0 didn't sign its cards, so anyone could have written this one: never for someone known to sign.
        val known = followers.firstOrNull { it.key == m.from }
        if (!m.signed && (before?.signs == true || known?.signs == true)) return null
        if (before == null && (friends.size >= MAX_FRIENDS || friends.any { it.card?.id == card.id })) return null
        val both = before != null && (before.sharedAt != null || followers.any { it.key == m.from })
        // Unsigned, it can say someone new is there, but change nothing of someone who is.
        val newer = before == null || m.signed && card.day >= (before.card?.day ?: 0)
        val friend = (if (newer) TasteFriend(card.code, now, before?.songs.orEmpty().filter { it.videoId in card.songs }) else before!!)
            .copy(addedAt = before?.addedAt ?: now, sharedAt = before?.sharedAt ?: now, asked = true, toldAt = before?.toldAt, toldCame = before?.toldCame == true,
                cardCame = before?.cardCame == true, wantsAt = before?.wantsAt, signs = before?.signs == true || m.signed)
        val follower = TasteFollower(m.from, card.id, card.name, m.at, fresh = known?.fresh ?: true, signs = m.signed)
        val theirs = when {
            known == null -> if (followers.size >= MAX_FOLLOWERS) followers else listOf(follower) + followers
            m.signed && m.at > known.at -> followers.map { if (it === known) follower else it }
            else -> followers.map { if (it === known) it.copy(askedAt = null) else it }
        }
        // Unfollowed here since: they're a follower like any other until their card is asked for.
        if (before == null && m.from in dropped && known?.askedAt == null) return copy(followers = theirs) to null
        val next = notSending(m.from, TasteMail.Type.REQUEST).copy(friends = listOf(friend) + friends.filterNot { it.key == m.from }, followers = theirs)
        return next to if (both) null else Arrival(m.from, card.name, Arrival.Kind.MATCH)
    }

    /** What's kept of messages dealt with: more than a week of them, for anyone but a crowd. */
    private const val MAX_SEEN = 1_000
    private const val MAX_FRIENDS = 200
    internal const val MAX_FOLLOWERS = 500
    private const val MAX_GONE = 500
    private const val MAX_ACKS = 100
    /** Once, and again each week for four more. */
    internal const val MAX_TRIES = 5
    private const val VERSION = 2
    /** The messages whose state is shown, so kept when nothing's to be sent. */
    private val SHOWN = setOf(TasteMail.Type.FOLLOW.word, TasteMail.Type.CARD.word, TasteMail.Type.REQUEST.word)

    fun friend(key: String): TasteFriend? = friends.value.firstOrNull { it.key == key }

    /** Keeps [card] on this phone and says nothing to anyone (see [follow]). */
    fun add(card: TasteCard?, now: Long = TasteMailbox.clock()): Added {
        if (card == null || card.songs.isEmpty() && card.artists.isEmpty()) return Added.Unreadable
        if (card.id == doc.value.id) return Added.Own
        // A code without a key can't speak for someone who has one: it opens who's here already.
        val key = card.mail ?: friends.value.firstOrNull { it.card?.id == card.id }?.key ?: "id:${card.id}"
        if (card.mail == null && TasteMail.isKey(key)) return Added.Friend(key)
        update { d ->
            // The same key is the same person. Theirs from before codes had one is known by its number,
            // which anyone could copy, so that never replaces someone with a key of their own.
            val before = d.friends.firstOrNull { it.key == key } ?: d.friends.firstOrNull { it.card?.mail == null && it.card?.id == card.id }
            // An old link opened again doesn't undo a newer code.
            if (before?.card != null && before.card.day > card.day) return@update d
            val known = before?.songs.orEmpty().filter { it.videoId in card.songs }
            val next = before?.copy(code = card.code, addedAt = now, songs = known) ?: TasteFriend(card.code, now, known)
            d.copy(friends = listOf(next) + d.friends.filterNot { it === before }, blocked = d.blocked.filterNot { it.key == key }, dropped = d.dropped - key)
        }
        return Added.Friend(key)
    }

    /**
     * The names and covers of a friend's songs: from this phone's own history and likes where
     * it knows them, the rest asked of YouTube Music. False when some couldn't be asked for.
     */
    suspend fun nameSongs(key: String): Boolean = withContext(Dispatchers.IO) {
        val friend = friend(key) ?: return@withContext true
        val wanted = friend.card?.songs.orEmpty().toMutableSet()
        wanted -= friend.songs.mapTo(HashSet()) { it.videoId }
        if (wanted.isEmpty()) return@withContext true
        val here = known(wanted)
        keep(key, here)
        wanted -= here.mapTo(HashSet()) { it.videoId }
        if (wanted.isEmpty()) return@withContext true
        try {
            keep(key, MusicRepository.songsById(wanted.toList()).map(SongRef::of))
            true
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w("TasteMatch", "Couldn't look up a friend's songs", e)
            false
        }
    }

    /** The songs of [ids] this phone has played or liked. */
    fun known(ids: Collection<String>): List<SongRef> {
        val wanted = ids.toHashSet()
        val out = LinkedHashMap<String, SongRef>()
        LibraryStore.liked.value.forEach { if (it.videoId in wanted) out.putIfAbsent(it.videoId, it) }
        History.records.value.forEach { if (it.videoId in wanted && it.videoId !in out) out[it.videoId] = SongRef.of(it.toSong()) }
        return out.values.toList()
    }

    private fun keep(key: String, songs: List<SongRef>) {
        if (songs.isEmpty()) return
        update { d ->
            d.copy(friends = d.friends.map { f ->
                if (f.key != key || f.card == null) f else f.copy(songs = (f.songs + songs).filter { it.videoId in f.card.songs }.distinctBy { it.videoId })
            })
        }
    }

    fun exportJson(): JsonElement = json.encodeToJsonElement(Doc.serializer(), doc.value)

    fun importJson(element: JsonElement) {
        val read = json.decodeFromJsonElement(Doc.serializer(), element)
        // A backup's messages had their time. A restore undone puts back what was here a moment ago,
        // the same messages with it: those go on from where they are now.
        update { now ->
            val same = read.version >= VERSION && read.mailKey == now.mailKey && read.mail.map { it.mid } == now.mail.map { it.mid }
            if (same) read.copy(mail = now.mail, seen = now.seen, handled = now.handled) else quiet(read)
        }
    }
}
