package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.drivers.sibionics.SibionicsGs3ProtocolTest.Companion.bytes

class SibionicsGs3IdentityTest {
    private val expected = bytes("AA BB CC 0D 0E 0F")

    private fun serial(text: String) = SibionicsGs3Identity.macFromSerialNumber(text.toByteArray())

    @Test
    fun `serial number string forms`() {
        assertArrayEquals(expected, serial("AA:BB:CC:0D:0E:0F"))
        assertArrayEquals(expected, serial("aa-bb-cc-0d-0e-0f"))
        assertArrayEquals(expected, serial("AABBCC0D0E0F"))
        assertArrayEquals(expected, serial("GS3 AABBCC0D0E0F\u0000"))
    }

    @Test
    fun `a longer hex run is not a mac`() {
        assertNull(serial("0123456789ABCDEF"))
        assertNull(serial("GS3-0001"))
    }

    @Test
    fun `six binary bytes are the mac itself`() {
        assertArrayEquals(bytes("01 92 F3 04 85 06"), SibionicsGs3Identity.macFromSerialNumber(bytes("01 92 F3 04 85 06")))
    }

    @Test
    fun `placeholder identities are refused`() {
        assertNull(serial("00:00:00:00:00:00"))
        assertNull(serial("FFFFFFFFFFFF"))
        assertNull(SibionicsGs3Identity.macFromSerialNumber(ByteArray(0)))
        assertNull(SibionicsGs3Identity.macFromSerialNumber(null))
    }

    @Test
    fun `advertisement prefers manufacturer data then service data`() {
        val manufacturer = expected + bytes("99 98")
        val service = bytes("01 02 03 04 05 06")
        assertArrayEquals(expected, SibionicsGs3Identity.macFromAdvertisement(manufacturer, service))
        assertArrayEquals(service, SibionicsGs3Identity.macFromAdvertisement(bytes("01 02"), service))
        assertArrayEquals(service, SibionicsGs3Identity.macFromAdvertisement(null, service))
        assertNull(SibionicsGs3Identity.macFromAdvertisement(null, bytes("01 02 03")))
    }

    @Test
    fun `format and parse round trip`() {
        assertEquals("AA:BB:CC:0D:0E:0F", SibionicsGs3Identity.format(expected))
        assertArrayEquals(expected, SibionicsGs3Identity.parse("AA:BB:CC:0D:0E:0F"))
        assertNull(SibionicsGs3Identity.parse(""))
    }

    @Test
    fun `native mirror id hashes long GS3 serials to distinct 16-char aliases without collisions`() {
        val id6 = "SIBI:AAA263101PZ6"
        val id7 = "SIBI:AAA263101PZ7"
        val idB6 = "SIBI:AAB263101PZ6"
        val mirror6 = SibionicsConstants.nativeMirrorId(id6)
        val mirror7 = SibionicsConstants.nativeMirrorId(id7)
        val mirrorB6 = SibionicsConstants.nativeMirrorId(idB6)

        assertEquals(SibionicsConstants.NATIVE_SENSOR_NAME_MAX_LEN, mirror6.length)
        assertEquals(SibionicsConstants.NATIVE_SENSOR_NAME_MAX_LEN, mirror7.length)
        assertTrue(mirror6.startsWith(SibionicsConstants.MANAGED_PREFIX))
        assertTrue(mirror6 != mirror7)
        assertTrue(mirror6 != mirrorB6)
        assertEquals(mirror6, SibionicsConstants.nativeMirrorId(id6))

        // Short IDs stay verbatim.
        assertEquals("SIBI:P225043JMV", SibionicsConstants.nativeMirrorId("SIBI:P225043JMV"))

        // Each long serial matches its own native mirror ID (with or without prefix), and never another sensor's.
        assertTrue(SibionicsConstants.matchesId(id6, mirror6))
        assertTrue(SibionicsConstants.matchesId(mirror6, id6))
        assertTrue(SibionicsConstants.matchesId(id6, SibionicsConstants.stripManagedPrefix(mirror6)))
        assertFalse(SibionicsConstants.matchesId(id6, id7))
        assertFalse(SibionicsConstants.matchesId(id6, mirror7))
        assertFalse(SibionicsConstants.matchesId(id6, mirrorB6))
        assertFalse(SibionicsConstants.matchesId(id7, mirror6))
    }
}
