package tk.glucodata.drivers.dreisam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DreisamProtocolTests {
    @Test
    fun frameV1HasPreambleLengthAndChecksum() {
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_READ_TIME, version = 1)
        assertEquals(5, frame.size)
        assertEquals(0x3c.toByte(), frame[0])
        assertEquals(0x3c.toByte(), frame[1])
        assertEquals(DreisamConstants.CMD_READ_TIME, frame[2])
        assertEquals(0.toByte(), frame[3])
        assertEquals(DreisamConstants.CMD_READ_TIME, frame[4])
    }

    @Test
    fun frameV0Uses55AaAndSumChecksum() {
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_HISTORY, byteArrayOf(1, 2), version = 0)
        assertEquals(0x55.toByte(), frame[0])
        assertEquals(0xaa.toByte(), frame[1])
        assertEquals(2.toByte(), frame[3])
        assertEquals((0x83 + 2 + 1 + 2).toByte(), frame.last())
    }

    @Test
    fun parseRoundTripsCommandAndPayload() {
        val payload = byteArrayOf(0x10, 0x20, 0x30)
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_HISTORY, payload)
        val parsed = DreisamProtocol.parse(frame)
        assertEquals(DreisamConstants.CMD_HISTORY, parsed?.command)
        assertEquals(1, parsed?.version)
        assertEquals(payload.toList(), parsed?.payload?.toList())
    }

    @Test
    fun rejectsBadChecksumShortFrameAndWrongLength() {
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_READ_TIME)
        val corrupt = frame.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        assertNull(DreisamProtocol.parse(corrupt))
        assertNull(DreisamProtocol.parse(byteArrayOf(0x3c.toByte(), 0x3c.toByte(), 0x81.toByte())))
        assertNull(DreisamProtocol.parse(frame.copyOf().also { it[3] = 9.toByte() }))
    }

    @Test
    fun endiannessHelpersAreLittleEndian() {
        assertEquals(0x1234, DreisamProtocol.u16(byteArrayOf(0x34, 0x12), 0))
        assertEquals(listOf(0x34.toByte(), 0x12.toByte()), DreisamProtocol.u16Bytes(0x1234).toList())
    }
}
