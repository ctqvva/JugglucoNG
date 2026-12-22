package tk.glucodata.drivers.aidex

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiDexWearUploadPolicyTest {
    @Test
    fun acceptedManagedLiveReadingCanBeOffered() {
        assertTrue(AiDexWearUploadPolicy.shouldOffer(true, AiDexSourceSample.LIVE, 2L))
        for (result in listOf(null, 0L, 1L)) {
            assertFalse(AiDexWearUploadPolicy.shouldOffer(true, AiDexSourceSample.LIVE, result))
        }
        // A broadcast/revision may return the previously published direct row.
        assertFalse(AiDexWearUploadPolicy.shouldOffer(false, AiDexSourceSample.LIVE, 2L))
    }

    @Test
    fun broadcastReceptionIsOfferedWithoutADirectConnection() {
        // Broadcast-only reception is the standalone fallback: no managed GATT
        // link exists, so the direct-BLE proof cannot be required.
        assertTrue(AiDexWearUploadPolicy.shouldOffer(false, AiDexSourceSample.BROADCAST, 2L))
        for (result in listOf(null, 0L, 1L)) {
            assertFalse(AiDexWearUploadPolicy.shouldOffer(false, AiDexSourceSample.BROADCAST, result))
        }
        assertTrue(AiDexWearUploadPolicy.shouldOffer(true, AiDexSourceSample.BROADCAST, 2L))
    }

    @Test
    fun bootstrapAndHistoryStillStayOut() {
        for (origin in listOf(AiDexSourceSample.BOOTSTRAP, AiDexSourceSample.HISTORY)) {
            assertFalse(AiDexWearUploadPolicy.shouldOffer(true, origin, 2L))
            assertFalse(AiDexWearUploadPolicy.shouldOffer(false, origin, 2L))
        }
    }
}
