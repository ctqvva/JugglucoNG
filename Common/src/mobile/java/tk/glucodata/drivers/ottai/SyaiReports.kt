package tk.glucodata.drivers.ottai

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal fun JSONObject.syaiMillis(field: String): Long? {
    val n = optLong(field).takeIf { it > 0 } ?: return null
    return if (n > 10_000_000_000L) n else n * 1000L
}

internal object SyaiReports {
    class Item(row: JSONObject) {
        val deviceId = row.getLong("deviceId")
        val serial = row.text("serialNo")
        val url = row.text("url")
        val start = row.syaiMillis("bindTime")
        val end = row.syaiMillis("realUnbindTime") ?: row.syaiMillis("unBindTime")
        val report = row.syaiMillis("reportTime")
    }

    class Page(data: JSONObject) {
        val total = data.getInt("totalPage")
        val items = data.getJSONArray("items").let { rows -> List(rows.length()) { Item(rows.getJSONObject(it)) } }
    }

    fun list(account: String, page: Int) = JSONObject().put("userId", account)
        .put("pageNumber", page).put("pageSize", 10)

    fun pdfUrl(value: String): URL? = runCatching {
        val uri = URI(value)
        require(uri.scheme.equals("https", true) && uri.host != null && uri.rawUserInfo == null)
        uri.toURL()
    }.getOrNull()

    fun download(item: Item, token: (Long) -> String, fetch: (URL) -> ByteArray? = ::readPdf): ByteArray? {
        fun tryUrl(value: String): ByteArray? {
            val url = pdfUrl(value) ?: return null
            return try {
                fetch(url)?.takeIf { it.size >= 5 && String(it, 0, 5, Charsets.US_ASCII) == "%PDF-" }
            } catch (_: IOException) { null }
        }
        return tryUrl(item.url) ?: if (item.deviceId > 0) tryUrl(token(item.deviceId)) else null
    }

    // Signed file links must never inherit the Syai API credentials or follow an insecure redirect.
    private fun readPdf(url: URL): ByteArray? {
        val connection = url.openConnection() as HttpsURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            val limit = 16 * 1024 * 1024
            if (connection.responseCode != 200 || connection.contentLength > limit) return null
            connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > limit) return null
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }
}
