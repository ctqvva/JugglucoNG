package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FutanQrParsingTests {

    /**
     * GS1 layout these codes use: (01) GTIN 14, (11) production date 6, (17) expiry 6,
     * (10) lot variable, (21) serial variable. Both 14-character fields are printable, so the
     * serial is what identifies one sensor — the GTIN is shared by every box of the product.
     */
    private fun payload(serial: String, gtin: String = "06977200000011"): String =
        "01$gtin" + "11261014" + "17271013" + "10CC26101401" + "21$serial"

    @Test
    fun theSensorSerialComesFromTheTwentyOneField() {
        assertEquals("0000000000ABCD", FutanQrCode.parse(payload("0000000000ABCD"))!!.serialNumber)
    }

    @Test
    fun codesAreAcceptedTrimmedAndInAnyCase() {
        assertEquals(
            "0000000000abcd",
            FutanQrCode.parse("  " + payload("0000000000abcd").lowercase() + "\n")!!.serialNumber,
        )
    }

    @Test
    fun aPayloadWithoutASerialIsRejected() {
        assertNull(FutanQrCode.parse("0106977200000011" + "11261014" + "17271013"))
    }

    @Test
    fun aSerialThatIsNotFourteenPrintableCharactersIsRejected() {
        assertNull(FutanQrCode.parse(payload("ABCD")))
    }
}
