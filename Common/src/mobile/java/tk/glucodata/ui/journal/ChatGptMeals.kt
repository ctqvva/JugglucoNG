package tk.glucodata.ui.journal

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.BuildConfig

internal const val OPENAI_API = "https://api.openai.com/v1"
internal val terminalRefreshErrors = setOf(
    "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
    "refresh_token_invalidated", "refresh_token_reused", "invalid_client", "access_denied"
)
internal class OpenAiHttpError(val status: Int, val category: String, val retryAt: Long = 0) : IOException()

internal fun openAiConnection(url: URL) = url.openConnection() as HttpsURLConnection

// Only report known codes. A server or intermediary can echo the original request in an error.
private fun HttpsURLConnection.failure(status: Int): OpenAiHttpError {
    val retry = getHeaderField("Retry-After")?.trim()
    val retryAt = retry?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE }?.let {
        System.currentTimeMillis() + it * 1000
    } ?: runCatching { ZonedDateTime.parse(retry, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
        .getOrDefault(0L)
    val category = when {
        getHeaderField("cf-mitigated") == "challenge" -> "challenge"
        contentType.orEmpty().startsWith("text/html", true) -> "html"
        contentType.orEmpty().contains("json", true) -> {
            val json = runCatching {
                errorStream?.bufferedReader()?.use { reader ->
                    val buffer = CharArray(8192)
                    var size = 0
                    while (size < buffer.size) {
                        val count = reader.read(buffer, size, buffer.size - size)
                        if (count < 0) break
                        size += count
                    }
                    JSONObject(String(buffer, 0, size))
                }
            }.getOrNull()
            val code = json?.optJSONObject("error")?.optString("code") ?: json?.optString("error")
            when (code) {
                "unsupported_country_region_territory", "subscription_sharing_user_not_eligible",
                "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context",
                "rate_limit_exceeded" -> code
                in terminalRefreshErrors -> requireNotNull(code)
                else -> "json"
            }
        }
        else -> "other"
    }
    return OpenAiHttpError(status, category, retryAt)
}

// No redirects, retries, disk cache, diagnostics or error bodies containing private data.
internal suspend fun openAiRequest(
    url: String,
    token: String? = null,
    body: String? = null,
    contentType: String = "application/json",
    stream: Boolean = false,
    open: (URL) -> HttpsURLConnection = ::openAiConnection
): String = coroutineScope {
    ensureActive()
    val connection = open(URL(url))
    // Await separately so cancellation can disconnect even while the worker is
    // blocked in connect, write, responseCode or read. Do not retry the request.
    val response = async(Dispatchers.IO) {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 12_000
        connection.readTimeout = 45_000
        connection.setRequestProperty("User-Agent", "JugglucoNG/${BuildConfig.BASE_VERSION_NAME} (Android)")
        connection.setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            val bytes = body.toByteArray()
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", contentType)
            ensureActive()
            connection.outputStream.use { it.write(bytes) }
        }
        ensureActive()
        val status = connection.responseCode
        if (status != 200) throw connection.failure(status)
        connection.inputStream.use { input ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                check(bytes.size() + count <= 2_000_000)
                bytes.write(buffer, 0, count)
            }
            bytes.toString("UTF-8")
        }
    }
    try {
        response.await()
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { connection.disconnect() }
    }
}

internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

internal fun completedMealText(stream: String): String {
    // Deltas may describe only part of the plate. Accept only the final completed message.
    val event = stream.lineSequence().filter { it.startsWith("data:") }
        .map { it.substringAfter(':').trim() }.filter { it != "[DONE]" }
        .map { JSONObject(it) }.single { it.optString("type") == "response.completed" }
    val response = event.getJSONObject("response")
    check(response.getString("status") == "completed")
    val message = response.getJSONArray("output").objects().single { it.getString("type") == "message" }
    check(message.getString("role") == "assistant")
    val part = message.getJSONArray("content").objects().single()
    check(part.getString("type") == "output_text")
    return part.getString("text")
}

internal suspend fun chatGptEstimate(token: String, jpeg: ByteArray, prompt: String): String {
    val catalog = JSONObject(openAiRequest("$OPENAI_API/models", token))
    val model = catalog.getJSONArray("models").objects().first { model ->
        model.optString("visibility") == "list" && model.optJSONArray("input_modalities")?.let { modes ->
            (0 until modes.length()).any { modes.optString(it) == "image" }
        } != false
    }.getString("slug")
    val image = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)
    val content = JSONArray()
        .put(JSONObject().put("type", "input_text").put("text", prompt))
        .put(JSONObject().put("type", "input_image").put("image_url", image))
    val message = JSONObject().put("role", "user").put("content", content)
    val body = JSONObject().put("model", model).put("store", false).put("stream", true)
        .put("input", JSONArray().put(message))
    return completedMealText(openAiRequest("$OPENAI_API/responses", token, body.toString(), stream = true))
}
