package com.opentune.data

import android.content.Context
import android.net.ConnectivityManager
import com.opentune.data.connect.ConnectGroup
import com.opentune.data.server.AppServer
import com.opentune.data.server.AppServer.Ask
import com.opentune.data.server.SealedLinks.Companion.fromUrl
import com.opentune.data.server.SealedLinks.Companion.toUrl
import com.opentune.data.together.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A copy of the [Backup] on NepTune's server, for moving to a new phone. It's sealed on this one first.
 * Everything about it comes from a recovery code made here and shown to the person: where it's kept, the
 * token to change it, and the key. The server is given the first two and can't work out the code or the
 * key from them, so without the code nobody can find or open a backup, and a lost one can't be helped.
 *
 * Off until it's turned on. Then it saves about once a day, as the app opens.
 */
object OnlineBackup {
    @Serializable
    data class State(
        /** The recovery code, without its dashes; null while it's off. */
        val code: String? = null,
        val savedAt: Long = 0,
        /** The server's count of saves, as this phone last knew it. Another number there means another phone saved. */
        val revision: Int = 0,
        /** Of what was last saved, to leave alone what hasn't changed. */
        val hash: String = "",
        /** Another phone saved with the same code: nothing goes from this one until the person says which. */
        val elsewhere: Boolean = false,
    )

    enum class Saved { YES, NO_ANSWER, ELSEWHERE, TOO_LARGE, SERVER_FULL }

    sealed interface Found {
        /** [doc] is ready for [Backup.restore]; [adopt] this once it's in place. */
        data class Copy(val doc: JsonObject, val savedAt: Long, internal val code: String, internal val revision: Int) : Found
        /** Nothing under that code: mistyped, deleted, or not saved for over a year. */
        data object Nothing : Found
        data object NoAnswer : Found
        data object Broken : Found
    }

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val one = Mutex()
    private var file: File? = null
    private var app: Context? = null
    internal var clock: () -> Long = System::currentTimeMillis
    /** What's saved; a test's own, there. */
    internal var export: () -> JsonObject = Backup::export

    /** Its state stays out of every backup, this one and Android's: the code opens all the rest. */
    fun init(context: Context) {
        app = context.applicationContext
        file = File(context.noBackupFilesDir, "online_backup.json")
        _state.value = runCatching { json.decodeFromString<State>(file!!.readText()) }.getOrDefault(State())
    }

    private fun set(state: State) {
        _state.value = state
        file?.let { f -> runCatching { val t = File(f.path + ".tmp"); t.writeText(json.encodeToString(State.serializer(), state)); check(t.renameTo(f)) } }
    }

    // ---- The code ----

    /** Letters and digits nobody takes for one another: no I, O, 0 or 1. Twenty of them are 100 bits. */
    private const val LETTERS = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val LENGTH = 20
    private val random = SecureRandom()
    private fun newCode() = String(CharArray(LENGTH) { LETTERS[random.nextInt(LETTERS.length)] })
    fun pretty(code: String): String = code.chunked(4).joinToString("-")

    /** What was typed or pasted as a code, or null when it isn't one. */
    fun tidy(typed: String): String? = typed.uppercase().filter { it.isLetterOrDigit() }.takeIf { it.length == LENGTH && it.all(LETTERS::contains) }

    private fun made(code: String, of: String) = ConnectGroup.hkdf(code.toByteArray(), "opentune/backup/1/$of", 32)
    private fun path(code: String) = "backups/" + made(code, "id").toHex()
    private fun token(code: String) = made(code, "token").toHex()

    // ---- Saving ----

    /** Makes a code and saves the first copy. Nothing's turned on unless that worked. */
    suspend fun turnOn(): Saved = one.withLock { working { save(State(code = newCode()), over = false, always = true) } }

    /** Saves now. [over] writes over another phone's copy, once the person has said so. */
    suspend fun saveNow(over: Boolean = false): Saved = one.withLock {
        val now = _state.value
        if (now.code == null) Saved.NO_ANSWER else working { save(now, over, always = true) }
    }

    /** As the app opens: about once a day, off mobile data unless a week has gone by. */
    fun visit() {
        val s = _state.value
        val age = clock() - s.savedAt
        if (s.code == null || s.elsewhere || age in 0 until EVERY_MS || (metered() && age < WEEK_MS)) return
        scope.launch {
            // The app has its own opening to do first.
            delay(SETTLE_MS)
            one.withLock { _state.value.takeIf { it.code != null && !it.elsewhere }?.let { save(it, over = false, always = false) } }
        }
    }

    private suspend fun <T> working(block: suspend () -> T): T { _busy.value = true; try { return block() } finally { _busy.value = false } }

    private suspend fun save(from: State, over: Boolean, always: Boolean): Saved = withContext(Dispatchers.IO) {
        val code = from.code!!
        val plain = export().toString().toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(plain).toHex()
        // The same as last time, and lately enough that the server won't have let it go.
        if (!always && hash == from.hash && clock() - from.savedAt < MONTH_MS) return@withContext Saved.YES
        val data = seal(code, plain)
        if (data.length > MOST) return@withContext Saved.TOO_LARGE
        val body = buildJsonObject { put("data", data); put("base", from.revision); if (over) put("over", true) }.toString()
        val reply = AppServer.ask(Ask("PUT", path(code), body, token(code), large = true))
        when (reply?.status) {
            200, 201 -> {
                set(from.copy(savedAt = clock(), revision = reply.text("revision")?.toIntOrNull() ?: 0, hash = hash, elsewhere = false))
                Saved.YES
            }
            409 -> { set(from.copy(elsewhere = true)); Saved.ELSEWHERE }
            413 -> Saved.TOO_LARGE
            507 -> Saved.SERVER_FULL
            else -> Saved.NO_ANSWER
        }
    }

    // ---- Getting it back ----

    /** The backup under [code], opened and checked but not put in place. */
    suspend fun find(code: String): Found = working {
        withContext(Dispatchers.IO) {
            val reply = AppServer.ask(Ask("GET", path(code), large = true))
            when (reply?.status) {
                200 -> {
                    val doc = reply.text("data")?.let { open(code, it) }?.let { runCatching { Backup.read(it.decodeToString()) }.getOrNull() }
                    val at = reply.text("updatedAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
                    if (doc == null) Found.Broken else Found.Copy(doc, at, code, reply.text("revision")?.toIntOrNull() ?: 0)
                }
                404 -> Found.Nothing
                else -> Found.NoAnswer
            }
        }
    }

    /** From here on this phone saves under the code it was restored from. */
    fun adopt(copy: Found.Copy) = set(State(copy.code, copy.savedAt, copy.revision))

    /** Turned off, and the server's copy deleted. False, and still on, when the server couldn't be told. */
    suspend fun turnOff(): Boolean = one.withLock {
        val code = _state.value.code ?: return true
        working {
            val status = AppServer.ask(Ask("DELETE", path(code), token = token(code)))?.status
            (status == 204 || status == 404).also { if (it) set(State()) }
        }
    }

    /** Off on this phone only: another one has the backup now. */
    fun leaveIt() = set(State())

    // ---- Sealing ----

    internal fun seal(code: String, plain: ByteArray): String {
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray()
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(made(code, "key"), "AES"), GCMParameterSpec(128, iv))
        return Base64.getEncoder().encodeToString(iv + cipher.doFinal(packed)).toUrl()
    }

    internal fun open(code: String, sealed: String): ByteArray? = runCatching {
        val all = Base64.getDecoder().decode(sealed.fromUrl())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(made(code, "key"), "AES"), GCMParameterSpec(128, all, 0, 12))
        GZIPInputStream(cipher.doFinal(all, 12, all.size - 12).inputStream()).use { it.readBytes() }
    }.getOrNull()

    private fun metered() = runCatching { app!!.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(true)

    private val json = Json { ignoreUnknownKeys = true }
    private const val DAY_MS = 86_400_000L
    private const val EVERY_MS = 20 * 3_600_000L
    private const val WEEK_MS = 7 * DAY_MS
    private const val MONTH_MS = 30 * DAY_MS
    private const val SETTLE_MS = 20_000L
    private const val MOST = 3_000_000
}
