package com.opentune.data.server

import com.opentune.data.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * NepTune's own server: short links, mail between friends and online backups. It's given only what
 * the app has sealed first, so it can't read any of it, and nothing in the app needs it: each user of
 * this has something else to fall back on.
 */
object AppServer {
    class Reply(val status: Int, val body: String) {
        val json: JsonObject? by lazy { runCatching { Json.parseToJsonElement(body) as JsonObject }.getOrNull() }
        fun text(name: String): String? = (json?.get(name) as? JsonPrimitive)?.contentOrNull
    }

    /** One request. [token] goes in the Authorization header; [large] gives it time to carry a backup. */
    class Ask(val method: String, val path: String, val body: String? = null, val token: String? = null, val large: Boolean = false)

    @Volatile private var answer: suspend (Ask) -> Reply? = ::overHttp

    /** The server's answer, or null when there's none. */
    suspend fun ask(ask: Ask): Reply? = answer(ask)

    /** Nothing goes to the real server from here on, for tests. */
    @androidx.annotation.VisibleForTesting
    fun cutOff(answer: suspend (Ask) -> Reply? = { null }) { this.answer = answer; which++ }
    /** Which server that is, so what one said isn't remembered of another. */
    @Volatile internal var which = 0
        private set

    private suspend fun overHttp(ask: Ask): Reply? = try {
        runInterruptible(Dispatchers.IO) {
            val request = Request.Builder().url(ADDRESS + ask.path).method(ask.method, ask.body?.toRequestBody(JSON))
            if (ask.token != null) request.header("Authorization", "Bearer ${ask.token}")
            (if (ask.large) patient else client).newCall(request.build()).execute().use { Reply(it.code, it.peekBody(MOST).string()) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private val client by lazy { Http.client.newBuilder().callTimeout(12, TimeUnit.SECONDS).followRedirects(false).build() }
    private val patient by lazy { client.newBuilder().callTimeout(2, TimeUnit.MINUTES).writeTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }

    private const val ADDRESS = "https://neptune-server-pi.vercel.app/v1/"
    private const val MOST = 4_500_000L
    private val JSON = "application/json".toMediaType()
}
