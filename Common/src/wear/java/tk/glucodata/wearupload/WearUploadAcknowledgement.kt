package tk.glucodata.wearupload

import java.security.MessageDigest
import org.json.JSONObject

/** Nocturne may expose a non-ObjectId legacy identifier as its 24-hex SHA-256 prefix. */
internal object WearUploadAcknowledgement {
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
