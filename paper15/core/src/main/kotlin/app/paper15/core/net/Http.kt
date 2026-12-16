package app.paper15.core.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** [retryAfterMs]: how long the server says to wait (Retry-After, or Kalshi's x-ratelimit-reset). */
class HttpException(val code: Int, message: String, val retryAfterMs: Long? = null) : IOException(message)

/**
 * Spaces calls at least [intervalMs] apart, across coroutines. Used to stay under a
 * server's request budget instead of running into it and backing off.
 */
class Pacer(private val intervalMs: Long) {
    private val lock = Mutex()
    private var nextAt = 0L

    suspend fun await() {
        val wait = lock.withLock {
            val now = System.currentTimeMillis()
            val at = maxOf(now, nextAt)
            nextAt = at + intervalMs
            at - now
        }
        if (wait > 0) delay(wait)
    }
}

/** Small JSON-over-HTTP helper. Signed calls for live trading go through [send]. */
class Http(
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun getJson(url: String, retries: Int = 5): JsonElement {
        var attempt = 0
        while (true) {
            try {
                return withContext(Dispatchers.IO) {
                    val req = Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", "Paper15/1.0").build()
                    client.newCall(req).execute().use { r ->
                        val body = r.body.string()
                        if (!r.isSuccessful) {
                            throw HttpException(r.code, "HTTP ${r.code} for $url: ${body.take(200)}", retryAfterMs(r))
                        }
                        json.parseToJsonElement(body)
                    }
                }
            } catch (e: IOException) {
                val limited = e is HttpException && e.code == 429
                val retryable = e !is HttpException || limited || e.code >= 500
                // A rate limit clears within a second or so: retry soon, a few more times.
                if (!retryable || attempt >= (if (limited) retries * 2 else retries)) throw e
                attempt++
                delay(
                    if (limited) ((e as HttpException).retryAfterMs ?: (400L * attempt)) + Random.nextLong(200)
                    else 400L * attempt * attempt,
                )
            }
        }
    }
}

/**
 * One request with no automatic retry: order placement must never be sent twice by
 * accident. [headers] are added as-is (used for Kalshi's signature headers).
 */
suspend fun Http.send(method: String, url: String, headers: Map<String, String>, jsonBody: String? = null): JsonElement =
    withContext(Dispatchers.IO) {
        val body = jsonBody?.toRequestBody("application/json".toMediaType())
        val b = Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", "Paper15/1.0")
        headers.forEach { (k, v) -> b.header(k, v) }
        b.method(method, body ?: if (method == "POST" || method == "PUT") "".toRequestBody(null) else null)
        client.newCall(b.build()).execute().use { r ->
            val text = r.body.string()
            if (!r.isSuccessful) throw HttpException(r.code, kalshiError(text) ?: "HTTP ${r.code}", retryAfterMs(r))
            if (text.isBlank()) JsonObject(emptyMap()) else Json { ignoreUnknownKeys = true }.parseToJsonElement(text)
        }
    }

/** Kalshi's error body: {"error":{"code":..,"message":..}} or {"code":..,"message":..}. */
private fun kalshiError(text: String): String? = runCatching {
    val o = Json.parseToJsonElement(text).obj() ?: return null
    val e = o.o("error") ?: o
    listOfNotNull(e.str("message"), e.str("details")?.takeIf { it.isNotBlank() }).joinToString(": ").ifBlank { e.str("code") }
}.getOrNull()

private fun retryAfterMs(r: okhttp3.Response): Long? {
    val sec = r.header("Retry-After")?.trim()?.toDoubleOrNull() ?: r.header("x-ratelimit-reset")?.trim()?.toDoubleOrNull() ?: return null
    return (sec * 1000).toLong().coerceIn(100, 10_000)
}

// Lenient accessors for the JSON tree.
internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray
internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonObject.dbl(k: String): Double? = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
internal fun JsonObject.o(k: String): JsonObject? = this[k] as? JsonObject
internal fun JsonObject.a(k: String): JsonArray? = this[k] as? JsonArray
