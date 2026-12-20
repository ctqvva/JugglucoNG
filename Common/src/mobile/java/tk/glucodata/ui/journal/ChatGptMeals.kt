package tk.glucodata.ui.journal

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal const val OPENAI_API = "https://api.openai.com/v1"
internal class OpenAiHttpError(val status: Int) : IOException()

// No redirects, retries, disk cache, diagnostics or error bodies containing private data.
internal suspend fun openAiRequest(
    url: String,
    token: String? = null,
    body: String? = null,
    contentType: String = "application/json",
    stream: Boolean = false
): String {
    val context = currentCoroutineContext()
    context.ensureActive()
    val connection = URL(url).openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 12_000
        connection.readTimeout = 45_000
        connection.setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            val bytes = body.toByteArray()
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", contentType)
            context.ensureActive()
            connection.outputStream.use { it.write(bytes) }
        }
        val status = connection.responseCode
        if (status != 200) throw OpenAiHttpError(status)
        return connection.inputStream.use { input ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                check(bytes.size() + count <= 2_000_000)
                bytes.write(buffer, 0, count)
            }
            bytes.toString("UTF-8")
        }
    } finally {
        connection.disconnect()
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
