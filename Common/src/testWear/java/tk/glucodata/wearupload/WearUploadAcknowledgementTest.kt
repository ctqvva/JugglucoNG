package tk.glucodata.wearupload

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearUploadAcknowledgementTest {
    private val id = "SYNTHETIC-SENSOR-19b00000001"
    private val nocturneId = "24b18fa7df89f14b85baffbd"

    @Test
    fun acceptsExactIdentifierAndNocturneCanonicalIdentifier() {
        assertTrue(WearUploadAcknowledgement.matches(id, JSONObject().put("identifier", id)))
        assertTrue(WearUploadAcknowledgement.matches(id, JSONObject().put("identifier", nocturneId)))
        assertTrue(WearUploadAcknowledgement.matches(id, JSONObject().put("identifier", nocturneId).put("isDeduplication", true)))
    }

    @Test
    fun explicitDeduplicationWithDifferentIdRequiresSameStoredReading() {
        val existing = "507f1f77bcf86cd799439011"
        val ack = JSONObject().put("identifier", existing).put("isDeduplication", true)
        assertEquals(existing, WearUploadAcknowledgement.verificationIdentifier(200, ack))
        assertEquals(existing, WearUploadAcknowledgement.verificationIdentifier(201, JSONObject().put("identifier", existing)))
        assertNull(WearUploadAcknowledgement.verificationIdentifier(500, ack))
        assertNull(WearUploadAcknowledgement.verificationIdentifier(200, JSONObject().put("identifier", existing)))
        assertNull(WearUploadAcknowledgement.verificationIdentifier(200, JSONObject().put("identifier", "../status").put("isDeduplication", true)))
        val sent = JSONObject().put("type", "sgv").put("device", "SYNTHETIC-SENSOR").put("date", 1760000000000L).put("sgv", 120)
        val stored = JSONObject(sent.toString()).put("identifier", existing)
        assertTrue(WearUploadAcknowledgement.matchesStoredEntry(existing, sent, JSONObject().put("result", stored)))
        assertTrue(WearUploadAcknowledgement.matchesStoredEntry(existing, sent, JSONObject().put("result", JSONArray().put(stored))))
        for ((key, value) in listOf("identifier" to "other", "device" to "another", "type" to "mbg", "date" to 1760000060000L, "sgv" to 121, "isValid" to false)) {
            val mismatch = JSONObject(stored.toString()).put(key, value)
            assertFalse(WearUploadAcknowledgement.matchesStoredEntry(existing, sent, JSONObject().put("result", mismatch)))
        }
        assertFalse(WearUploadAcknowledgement.matchesStoredEntry(existing, sent, JSONObject().put("result", JSONArray().put(stored).put(stored))))
    }

    @Test
    fun rejectsMissingOrUnrelatedAcknowledgement() {
        assertFalse(WearUploadAcknowledgement.matches(id, JSONObject()))
        assertFalse(WearUploadAcknowledgement.matches(id, JSONObject().put("identifier", "000000000000000000000000")))
        assertFalse(WearUploadAcknowledgement.matches(id, JSONObject().put("isDeduplication", true)))
        assertFalse(WearUploadAcknowledgement.matches("", JSONObject().put("identifier", "")))
    }
}
