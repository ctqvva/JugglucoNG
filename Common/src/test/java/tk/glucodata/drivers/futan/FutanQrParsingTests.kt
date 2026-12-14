package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FutanQrParsingTests {

    /**
     * The codes on the box are at least 60 characters; the vendor reads no GS1 identifiers and
     * simply takes the last 14 as the sensor's serial.
     */
    private fun payload(serial: String, gtin: String = "06977200000011"): String =
        "01$gtin" + "11261014" + "17271013" + "10CC26101401" + "21$serial"

    @Test
    fun theSerialIsTheLastFourteenCharacters() {
        assertEquals("0000000000ABCD", FutanQrCode.parse(payload("0000000000abcd"))!!.serialNumber)
    }

    @Test
    fun codesAreAcceptedTrimmedAndInAnyCase() {
        assertEquals(
            "0000000000ABCD",
            FutanQrCode.parse("  " + payload("0000000000abcd") + "\n")!!.serialNumber,
        )
    }

    @Test
    fun theAuthKeyAndMacAreDerivedFromTheSerial() {
        val parsed = FutanQrCode.parse(payload("0001020304ABCD"))!!
        assertEquals("68766C776F464A50", parsed.authKeyHex)
        assertEquals("C0:04:03:02:01:00", parsed.mac)
    }

    @Test
    fun credentialsAreDerivedFromATypedSerial() {
        val derived = FutanQrCode.fromSerial(" 0001020304abcd ")!!
        assertEquals("0001020304ABCD", derived.serialNumber)
        assertEquals("68766C776F464A50", derived.authKeyHex)
        assertEquals("C0:04:03:02:01:00", derived.mac)
    }

    @Test
    fun aTypedSerialWithANonHexHeadYieldsNoCredentials() {
        assertNull(FutanQrCode.fromSerial("ZZZZZZZZZZABCD"))
    }

    @Test
    fun aPayloadShorterThanTheUsedLengthIsRejected() {
        assertNull(FutanQrCode.parse("01abcdefghijklmnopqrstuvwxyz"))
    }

    @Test
    fun aSerialWhoseHeadIsNotHexYieldsNoCredentials() {
        assertNull(FutanQrCode.parse(payload("ZZZZZZZZZZABCD")))
    }
}
