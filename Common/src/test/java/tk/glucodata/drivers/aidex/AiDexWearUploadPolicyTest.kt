package tk.glucodata.drivers.aidex

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiDexWearUploadPolicyTest {
    @Test
    fun onlyAcceptedDirectBleReadingCanBeOffered() {
        assertTrue(AiDexWearUploadPolicy.shouldOffer(true, AiDexSourceSample.LIVE, 2L))
        for (result in listOf(null, 0L, 1L)) {
            assertFalse(AiDexWearUploadPolicy.shouldOffer(true, AiDexSourceSample.LIVE, result))
        }
        for (origin in listOf(AiDexSourceSample.BOOTSTRAP, AiDexSourceSample.BROADCAST, AiDexSourceSample.HISTORY)) {
            assertFalse(AiDexWearUploadPolicy.shouldOffer(true, origin, 2L))
        }
        // A broadcast/revision may return the previously published direct row.
        assertFalse(AiDexWearUploadPolicy.shouldOffer(false, AiDexSourceSample.LIVE, 2L))
    }
}
