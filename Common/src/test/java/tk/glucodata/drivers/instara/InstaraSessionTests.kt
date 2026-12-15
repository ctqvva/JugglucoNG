package tk.glucodata.drivers.instara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstaraSessionTests {

    private fun authorizedSession() = InstaraSession("ABC12345", 1_000L, 300_000L).also {
        it.onPacket(InstaraProtocol.Packet.SnAuth(true))
    }

    @Test
    fun handshakeEmitsAckAndDelayedSnCommand() {
        val s = InstaraSession("ABC12345", 1_000L, 300_000L)
        val actions = s.onPacket(InstaraProtocol.Packet.Handshake(0x12, 0x34))
        val sends = actions.filterIsInstance<InstaraSession.Action.Send>()
        assertTrue(sends.any { it.bytes[2] == 0xF0.toByte() && it.bytes[3] == 0.toByte() })
        val sn = sends.first { it.bytes[2] == 0x07.toByte() }
        assertEquals(100L, sn.delayMs)
        assertEquals("ABC12345", sn.bytes.copyOfRange(4, 12).toString(Charsets.US_ASCII))
    }

    @Test
    fun snAuthSuccessRequestsUseTimeAndDurationWithNoAck() {
        val s = InstaraSession("ABC12345", 1_000L, 300_000L)
        val sends = s.onPacket(InstaraProtocol.Packet.SnAuth(true))
            .filterIsInstance<InstaraSession.Action.Send>()
        assertTrue(s.isAuthorized)
        assertFalse(sends.any { it.bytes[2] == 0x07.toByte() })
        assertTrue(sends.any { it.bytes[2] == 0x0B.toByte() })
        assertTrue(sends.any { it.bytes[2] == 0x09.toByte() })
    }

    @Test
    fun snAuthFailureLeavesSessionUnauthorized() {
        val s = InstaraSession("ABC12345", 1_000L, 300_000L)
        val actions = s.onPacket(InstaraProtocol.Packet.SnAuth(false))
        assertFalse(s.isAuthorized)
        assertTrue(actions.any { it is InstaraSession.Action.StatusChanged })
    }

    @Test
    fun realtimePacketPublishesOnceWithAck() {
        val s = authorizedSession()
        val actions = s.onPacket(InstaraProtocol.Packet.Realtime(3, 70.0f))
        assertEquals(1, actions.filterIsInstance<InstaraSession.Action.PublishReading>().size)
        assertTrue(actions.any { it is InstaraSession.Action.Send && it.bytes[2] == 0x10.toByte() })
        assertEquals(3, s.currentSequenceId)
    }

    @Test
    fun unauthorizedSessionDoesNotPublish() {
        val s = InstaraSession("ABC12345", 1_000L, 300_000L)
        assertTrue(s.onPacket(InstaraProtocol.Packet.Realtime(3, 70.0f)).isEmpty())
    }

    @Test
    fun historyCompletesOnFrameCountAndUsesStartSequenceId() {
        val s = authorizedSession()
        s.onPacket(InstaraProtocol.Packet.HistoryHeader(2))
        val first = s.onPacket(InstaraProtocol.Packet.HistoryPayload(8, 10, 5, listOf(80f, 90f)))
        assertFalse(s.historyComplete)
        val readings = first.filterIsInstance<InstaraSession.Action.PublishReading>()
        assertEquals(2, readings.size)
        assertEquals(10, readings[0].sequenceId)
        assertEquals(11, readings[1].sequenceId)
        assertTrue(first.any { it is InstaraSession.Action.Send && it.bytes[2] == 0x30.toByte() })

        val last = s.onPacket(InstaraProtocol.Packet.HistoryPayload(6, 12, 5, listOf(100f)))
        assertTrue(s.historyComplete)
        assertTrue(last.any { it is InstaraSession.Action.HistoryComplete })
        assertEquals(12, s.currentSequenceId)
    }

    @Test
    fun timestampsBackdateBySequenceIdAndClampToNow() {
        assertEquals(1_000L + 2 * 300_000L, InstaraSession.timestampFor(1_000L, 2, 300_000L, 10_000_000L))
        assertTrue(InstaraSession.timestampFor(0L, 0, 300_000L, 10_000_000L) > 0L)
        assertEquals(10_000L, InstaraSession.timestampFor(1_000L, 100, 300_000L, 10_000L))
    }

    @Test
    fun mmolToMgdlUsesVendorFactor() {
        assertEquals(5.5f * 18.0182f, InstaraSession.mmolToMgdl(5.5f), 0.001f)
    }

    @Test
    fun futureActivationDoesNotThrowAndClampsToNow() {
        assertEquals(10_000L, InstaraSession.timestampFor(20_000L, 0, 300_000L, 10_000L))
        assertEquals(10_000L, InstaraSession.timestampFor(20_000L, 5, 300_000L, 10_000L))
    }

    @Test
    fun unknownActivationBuffersHistoryUntilARealtimeAnchorArrives() {
        val s = InstaraSession("ABC12345", 0L, 300_000L).also {
            it.onPacket(InstaraProtocol.Packet.SnAuth(true))
        }
        s.onPacket(InstaraProtocol.Packet.HistoryHeader(2))
        val first = s.onPacket(InstaraProtocol.Packet.HistoryPayload(4, 100, 5, listOf(80f, 90f)))
        assertTrue(first.filterIsInstance<InstaraSession.Action.PublishReading>().isEmpty())

        val second = s.onPacket(InstaraProtocol.Packet.HistoryPayload(4, 102, 5, listOf(100f)))
        assertTrue(
            "history completion alone must not date the newest sample as now",
            second.filterIsInstance<InstaraSession.Action.PublishReading>().isEmpty(),
        )

        val anchored = s.onPacket(InstaraProtocol.Packet.Realtime(110, 70f))
            .filterIsInstance<InstaraSession.Action.PublishReading>()
            .filter { it.isHistory }
        assertEquals(listOf(100, 101, 102), anchored.map { it.sequenceId })
        assertTrue(anchored.all { it.timestampMs <= System.currentTimeMillis() })
        assertEquals(listOf(300_000L, 300_000L), anchored.zipWithNext { a, b -> b.timestampMs - a.timestampMs })
    }

    @Test
    fun activationDefaultedToNowIsBufferedUntilARealtimeAnchor() {
        val s = InstaraSession("ABC12345", System.currentTimeMillis(), 300_000L).also {
            it.onPacket(InstaraProtocol.Packet.SnAuth(true))
        }
        s.onPacket(InstaraProtocol.Packet.HistoryHeader(1))
        val deferred = s.onPacket(InstaraProtocol.Packet.HistoryPayload(4, 500, 5, listOf(80f, 90f)))
            .filterIsInstance<InstaraSession.Action.PublishReading>()
        assertTrue(deferred.isEmpty())

        val readings = s.onPacket(InstaraProtocol.Packet.Realtime(502, 70f))
            .filterIsInstance<InstaraSession.Action.PublishReading>()
            .filter { it.isHistory }
        assertEquals(2, readings.size)
        assertEquals(300_000L, readings[1].timestampMs - readings[0].timestampMs)
        assertTrue(readings[1].timestampMs <= System.currentTimeMillis())
    }

    @Test
    fun historyOriginFromRealtimeIsReusedForTheRestOfTheDownload() {
        val s = InstaraSession("ABC12345", 0L, 300_000L).also {
            it.onPacket(InstaraProtocol.Packet.SnAuth(true))
        }
        s.onPacket(InstaraProtocol.Packet.HistoryHeader(2))
        s.onPacket(InstaraProtocol.Packet.HistoryPayload(4, 100, 5, listOf(80f)))
        val anchored = s.onPacket(InstaraProtocol.Packet.Realtime(110, 70f))
            .filterIsInstance<InstaraSession.Action.PublishReading>()
            .filter { it.isHistory }
        assertEquals(1, anchored.size)
        val origin = anchored[0].timestampMs - 100 * 300_000L

        val rest = s.onPacket(InstaraProtocol.Packet.HistoryPayload(6, 101, 5, listOf(90f, 100f)))
            .filterIsInstance<InstaraSession.Action.PublishReading>()
        assertEquals(listOf(101, 102), rest.map { it.sequenceId })
        assertEquals(origin + 102 * 300_000L, rest[1].timestampMs)
    }

    @Test
    fun realtimeAnchorsBufferedHistory() {
        val s = InstaraSession("ABC12345", 0L, 300_000L).also {
            it.onPacket(InstaraProtocol.Packet.SnAuth(true))
        }
        s.onPacket(InstaraProtocol.Packet.HistoryHeader(5))
        s.onPacket(InstaraProtocol.Packet.HistoryPayload(4, 100, 5, listOf(80f)))
        val history = s.onPacket(InstaraProtocol.Packet.Realtime(110, 70f))
            .filterIsInstance<InstaraSession.Action.PublishReading>()
            .filter { it.isHistory }
        assertEquals(1, history.size)
        val expected = System.currentTimeMillis() - 10 * 300_000L
        assertTrue(kotlin.math.abs(history[0].timestampMs - expected) < 2_000L)
    }

    @Test
    fun authRequestsHistoryFromTheGivenCursor() {
        val s = InstaraSession("ABC12345", 1_000L, 300_000L, historyCursor = 41)
        val sends = s.onPacket(InstaraProtocol.Packet.SnAuth(true))
            .filterIsInstance<InstaraSession.Action.Send>()
        val cursor = sends.first { it.bytes[2] == 0x03.toByte() }
        assertEquals(41, InstaraProtocol.u16(cursor.bytes, 4))
    }

    @Test
    fun durationReplyChangesTheHistoryInterval() {
        val s = InstaraSession("ABC12345", 1_000L, 300_000L)
        s.onPacket(InstaraProtocol.Packet.SnAuth(true))
        s.onPacket(InstaraProtocol.Packet.Duration(7))
        val readings = s.onPacket(
            InstaraProtocol.Packet.HistoryPayload(4, 2, 7, listOf(80f, 90f)),
        ).filterIsInstance<InstaraSession.Action.PublishReading>()
        assertEquals(1_000L + 2 * 7 * 60_000L, readings[0].timestampMs)
        assertEquals(1_000L + 3 * 7 * 60_000L, readings[1].timestampMs)
    }

    @Test
    fun dedupKeepsFirstOccurrenceOfEachSequenceId() {
        assertEquals(
            listOf(1 to 5f, 2 to 6f),
            InstaraSession.dedupBySequenceId(listOf(1 to 5f, 2 to 6f, 1 to 9f)),
        )
    }
}
