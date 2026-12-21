package tk.glucodata.wearupload

import org.json.JSONObject
import org.junit.Assert.assertFalse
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
    fun rejectsMissingOrUnrelatedAcknowledgement() {
        assertFalse(WearUploadAcknowledgement.matches(id, JSONObject()))
        assertFalse(WearUploadAcknowledgement.matches(id, JSONObject().put("identifier", "000000000000000000000000")))
        assertFalse(WearUploadAcknowledgement.matches(id, JSONObject().put("isDeduplication", true)))
        assertFalse(WearUploadAcknowledgement.matches("", JSONObject().put("identifier", "")))
    }
}
