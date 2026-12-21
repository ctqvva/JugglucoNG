package tk.glucodata.wearupload

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Nocturne may expose a non-ObjectId legacy identifier as its 24-hex SHA-256 prefix. */
internal object WearUploadAcknowledgement {
    private val safeIdentifier = Regex("[A-Za-z0-9][A-Za-z0-9_.~-]{0,127}")

    /** A server may assign its own identifier or deduplicate against another client's entry. */
    fun verificationIdentifier(status: Int, response: JSONObject): String? =
        response.optString("identifier").takeIf {
            (status == 201 || (status == 200 && response.optBoolean("isDeduplication"))) &&
                safeIdentifier.matches(it)
        }

    /** Confirm what the existing identifier actually names before removing it from the outbox. */
    fun matchesStoredEntry(identifier: String, sent: JSONObject, response: JSONObject): Boolean {
        val stored = when (val result = response.opt("result")) {
            is JSONObject -> result
            is JSONArray -> if (result.length() == 1) result.optJSONObject(0) else null
            else -> null
        } ?: return false
        val device = sent.optString("device")
        val date = sent.optLong("date", -1L)
        val sgv = sent.optDouble("sgv")
        return stored.optString("identifier") == identifier &&
            sent.optString("type") == "sgv" && stored.optString("type") == "sgv" &&
            device.isNotBlank() && stored.optString("device") == device &&
            date > 0 && stored.optDouble("date") == date.toDouble() &&
            sgv.isFinite() && stored.optDouble("sgv") == sgv &&
            stored.optBoolean("isValid", true)
    }

    fun matches(expected: String, response: JSONObject): Boolean {
        val actual = response.optString("identifier")
        if (expected.isBlank() || actual.isBlank()) return false
        if (actual == expected) return true
        // The native uploader uses sensor identity + hexadecimal sample time, not UUIDs.
        val digest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray(Charsets.UTF_8))
        val hex = digest.take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return actual == hex
    }
}
