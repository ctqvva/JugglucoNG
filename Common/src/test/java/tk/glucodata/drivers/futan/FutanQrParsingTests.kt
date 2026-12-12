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
    fun manualSerialUsesTheSameCredentialsAsTheBoxCode() {
        val serial = "0000000000ABCD"
        val manual = FutanQrCode.fromSerial("  ${serial.lowercase()}  ")
        check(manual != null)
        check(manual == FutanQrCode.parse(payload(serial)))
        assertNull(FutanQrCode.fromSerial(serial.dropLast(1)))
        assertNull(FutanQrCode.fromSerial("Z" + serial.drop(1)))
    }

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
    fun aPayloadShorterThanTheUsedLengthIsRejected() {
        assertNull(FutanQrCode.parse("01abcdefghijklmnopqrstuvwxyz"))
    }

    @Test
    fun aSerialWhoseHeadIsNotHexYieldsNoCredentials() {
        assertNull(FutanQrCode.parse(payload("ZZZZZZZZZZABCD")))
    }
}
