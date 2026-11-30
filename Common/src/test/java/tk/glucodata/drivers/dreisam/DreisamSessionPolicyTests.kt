package tk.glucodata.drivers.dreisam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DreisamSessionPolicyTests {
    @Test
    fun firstIndexIsOneAndZeroIsNormalized() {
        assertEquals(1, DreisamSessionPolicy.normalizeIndex(0))
        assertEquals(1, DreisamSessionPolicy.normalizeIndex(-4))
        assertEquals(7, DreisamSessionPolicy.normalizeIndex(7))
    }

    @Test
    fun advancesOnlyAfterAFullPageAndStopsAtTotal() {
        assertEquals(71, DreisamSessionPolicy.nextRequest(1, 70, 200))
        assertEquals(141, DreisamSessionPolicy.nextRequest(71, 70, 200))
        assertNull(DreisamSessionPolicy.nextRequest(141, 70, 200))
        assertNull(DreisamSessionPolicy.nextRequest(1, 12, 200))
        assertNull(DreisamSessionPolicy.nextRequest(1, 70, 0))
    }

    @Test
    fun historyPayloadIsLittleEndianStartAndSingleByteCount() {
        val payload = DreisamSessionPolicy.historyPayload(0x1234, 5)
        assertEquals(listOf(0x34.toByte(), 0x12.toByte(), 5.toByte()), payload.toList())
    }
}
