package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FutanPersistenceTests {

    @Test
    fun validSnIsExactlyFourteenPrintableAsciiCharacters() {
        assertTrue(FutanPersistence.isValidSn("CB1234567890AB"))
        assertFalse(FutanPersistence.isValidSn("CB1234567890A"))
        assertFalse(FutanPersistence.isValidSn("CB1234567890ABC"))
        assertFalse(FutanPersistence.isValidSn("CB1234567890A\u041F"))
        assertEquals("CB1234567890AB", FutanPersistence.canonicalSensorId("  CB1234567890AB  "))
    }

    @Test
    fun authKeyHexIsValidatedAsSixteenHexDigits() {
        assertTrue(FutanPersistence.isValidAuthKeyHex("0102030405060708"))
        assertFalse(FutanPersistence.isValidAuthKeyHex("010203040506070"))
        assertFalse(FutanPersistence.isValidAuthKeyHex("010203040506070G"))
    }
}
