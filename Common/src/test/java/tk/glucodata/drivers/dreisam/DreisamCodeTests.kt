package tk.glucodata.drivers.dreisam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DreisamCodeTests {
    @Test
    fun readsBareNineCharacterCode() {
        assertEquals("1AB001001", DreisamCode.fromQr("1AB001001"))
        assertEquals("1AB001001", DreisamCode.fromQr(" 1ab-00/10 01 "))
    }

    @Test
    fun findsTheCodeSuffixInALongerQrPayload() {
        assertEquals("1AB001001", DreisamCode.fromQr("SN77/1AB001001"))
    }

    @Test
    fun rejectsTooLongOrUnusablePayloads() {
        assertNull(DreisamCode.fromQr("DREISAM:SN-77/1AB0010012345"))
        assertNull(DreisamCode.fromQr(""))
        assertNull(DreisamCode.fromQr("NOT-A-CODE"))
    }
}
