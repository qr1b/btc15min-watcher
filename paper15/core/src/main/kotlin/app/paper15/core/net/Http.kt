package app.paper15.core.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class HttpException(val code: Int, message: String) : IOException(message)

/** Small JSON-over-HTTP helper. Public endpoints only; nothing is ever authenticated. */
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
                        if (!r.isSuccessful) throw HttpException(r.code, "HTTP ${r.code} for $url: ${body.take(200)}")
                        json.parseToJsonElement(body)
                    }
                }
            } catch (e: IOException) {
                val retryable = e !is HttpException || e.code == 429 || e.code >= 500
                if (!retryable || attempt >= retries) throw e
                attempt++
                // Rate limits get a longer back-off than transient network errors.
                val base = if (e is HttpException && e.code == 429) 1_000L else 400L
                delay(base * attempt * attempt)
            }
        }
    }
}

// Lenient accessors for the JSON tree.
internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray
internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonObject.dbl(k: String): Double? = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
internal fun JsonObject.o(k: String): JsonObject? = this[k] as? JsonObject
internal fun JsonObject.a(k: String): JsonArray? = this[k] as? JsonArray
