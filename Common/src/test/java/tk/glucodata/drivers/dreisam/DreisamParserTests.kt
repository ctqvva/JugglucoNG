package tk.glucodata.drivers.dreisam

import org.junit.Assert.assertEquals
import org.junit.Test

class DreisamParserTests {
    private val coefficients = DreisamCoefficients(0f, 1f, 1f)

    @Test
    fun parsesHeartbeatUsingThreeMinuteRaw() {
        val payload = ByteArray(8)
        DreisamProtocol.u16Bytes(42).copyInto(payload, 0)
        DreisamProtocol.u16Bytes(7).copyInto(payload, 2)
        DreisamProtocol.u16Bytes(200).copyInto(payload, 4)
        DreisamProtocol.u16Bytes(123).copyInto(payload, 6)
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_HEARTBEAT, payload)
        val heartbeat = DreisamParser.heartbeat(frame, coefficients)
        assertEquals(42, heartbeat?.runtimeMinutes)
        assertEquals(7, heartbeat?.index)
        assertEquals(123, heartbeat?.raw)
        assertEquals(2.23f, heartbeat?.reading?.mmol)
    }

    @Test
    fun parsesHistoryPageAndSpacesReadingsThreeMinutesApart() {
        val payload = ByteArray(11 + 2 * 2)
        payload[0] = 26
        payload[1] = 11
        payload[2] = 30
        payload[3] = 12
        payload[4] = 0
        payload[5] = 0
        DreisamProtocol.u16Bytes(70).copyInto(payload, 6)
        DreisamProtocol.u16Bytes(5).copyInto(payload, 8)
        payload[10] = 2
        DreisamProtocol.u16Bytes(123).copyInto(payload, 11)
        DreisamProtocol.u16Bytes(150).copyInto(payload, 13)
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_HISTORY, payload)
        val page = DreisamParser.history(frame, coefficients, activationMs = 1_700_000_000_000L)
        assertEquals(70, page?.totalIndex)
        assertEquals(5, page?.startIndex)
        assertEquals(2, page?.sampleCount)
        assertEquals(2, page?.readings?.size)
        assertEquals(2.23f, page?.readings?.first()?.mmol)
        assertEquals(
            DreisamConstants.READING_INTERVAL_MS,
            kotlin.math.abs(page!!.readings[0].timestampMs - page.readings[1].timestampMs),
        )
    }

    @Test
    fun fallbackAnchorPutsTheLastSampleAtThePacketTime() {
        val payload = ByteArray(11 + 2 * 2)
        payload[0] = 26
        payload[1] = 11
        payload[2] = 30
        payload[3] = 12
        payload[4] = 30
        payload[5] = 0
        DreisamProtocol.u16Bytes(70).copyInto(payload, 6)
        DreisamProtocol.u16Bytes(5).copyInto(payload, 8)
        payload[10] = 2
        DreisamProtocol.u16Bytes(123).copyInto(payload, 11)
        DreisamProtocol.u16Bytes(150).copyInto(payload, 13)
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_HISTORY, payload)
        val page = DreisamParser.history(frame, coefficients, activationMs = null)
        val calendar = java.util.Calendar.getInstance(java.util.Locale.US).apply {
            clear()
            set(2026, 10, 30, 12, 30, 0)
        }
        assertEquals(calendar.timeInMillis, page!!.readings.last().timestampMs)
    }

    @Test
    fun parsesLegacyShortHistoryWithoutExtraBytes() {
        val payload = ByteArray(11 + 2)
        payload[0] = 26
        payload[1] = 1
        payload[2] = 1
        payload[10] = 1
        DreisamProtocol.u16Bytes(123).copyInto(payload, 11)
        val frame = DreisamProtocol.frame(DreisamConstants.CMD_HISTORY, payload)
        assertEquals(1, DreisamParser.history(frame, coefficients, activationMs = null)?.readings?.size)
    }
}
