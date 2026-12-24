package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearRouteProtocolTests {
    private val sensor = "SIBI:SYNTHETIC"
    private val next = "SIBI:SECOND"

    @Test fun binaryTrailersPreserveLegacyFirstByteAndRejectMalformedPackets() {
        val on = WearRouteProtocol.Command(200, true, sensor)
        val off = WearRouteProtocol.Command(201, false, sensor)
        assertEquals(1, WearRouteProtocol.encode(on)[0].toInt())
        assertEquals(0, WearRouteProtocol.encode(off)[0].toInt())
        assertEquals(on, WearRouteProtocol.decodeCommand(WearRouteProtocol.encode(on)))
        assertEquals(off, WearRouteProtocol.decodeCommand(WearRouteProtocol.encode(off)))
        assertTrue(WearRouteProtocol.decodeLegacyCommand(byteArrayOf(1))!!)
        assertFalse(WearRouteProtocol.decodeLegacyCommand(byteArrayOf(0))!!)
        assertNull(WearRouteProtocol.decodeLegacyCommand(WearRouteProtocol.encode(on)))
        assertNull(WearRouteProtocol.decodeCommand(WearRouteProtocol.encode(on).copyOf(12)))
        val returned = WearRouteProtocol.Reply(200, WearRouteProtocol.Kind.RETURN, false, sensor)
        assertEquals(0, WearRouteProtocol.encodeReply(0, returned)[0].toInt())
        assertEquals(returned, WearRouteProtocol.decodeReply(WearRouteProtocol.encodeReply(0, returned)))
        // The watch keeps collecting while a return awaits the phone's OFF command.
        assertEquals(returned, WearRouteProtocol.decodeReply(WearRouteProtocol.encodeReply(2, returned)))
        val ack = WearRouteProtocol.Reply(201, WearRouteProtocol.Kind.ACK, false, sensor)
        assertEquals(ack, WearRouteProtocol.decodeReply(WearRouteProtocol.encodeReply(0, ack)))
        assertNull(WearRouteProtocol.decodeReply(byteArrayOf(0))) // passive old heartbeat
    }

    @Test fun equalAssignmentRetriesCannotUndoLocalReturnAndOldCommandsCannotOverrideNewAssignment() {
        val first = WearRouteProtocol.Command(200, true, sensor)
        val stop = WearRouteProtocol.Command(201, false, sensor)
        val newer = WearRouteProtocol.Command(202, true, sensor)
        val different = WearRouteProtocol.Command(203, true, next)
        assertEquals(WearRouteProtocol.Disposition.APPLY, WearRouteProtocol.classify(null, 0, first, null))
        assertEquals(WearRouteProtocol.Disposition.ACKNOWLEDGE, WearRouteProtocol.classify(first, 200, first, null))
        // A watch returning an assignment retains its tombstone until the phone
        // acknowledges with newer OFF (or a user-authored newer ON) command.
        assertEquals(WearRouteProtocol.Disposition.RESEND_RETURN, WearRouteProtocol.classify(first, 200, first, 200))
        assertEquals(WearRouteProtocol.Disposition.APPLY, WearRouteProtocol.classify(first, 200, stop, 200))
        assertEquals(WearRouteProtocol.Disposition.IGNORE, WearRouteProtocol.classify(stop, 201, first, null))
        assertEquals(WearRouteProtocol.Disposition.APPLY, WearRouteProtocol.classify(stop, 201, newer, null))
        assertEquals(WearRouteProtocol.Disposition.IGNORE, WearRouteProtocol.classify(newer, 202, stop, null))
        assertEquals(WearRouteProtocol.Disposition.APPLY, WearRouteProtocol.classify(newer, 202, different, null))
        assertEquals(WearRouteProtocol.Disposition.IGNORE, WearRouteProtocol.classify(different, 203, newer, null))
        assertEquals(WearRouteProtocol.Disposition.IGNORE, WearRouteProtocol.classify(newer, 202, newer.copy(serial = next), null))
        // A late packet after restart still loses to the persisted highest revision.
        assertEquals(WearRouteProtocol.Disposition.IGNORE, WearRouteProtocol.classify(null, 203, newer, null))
    }

    @Test fun automaticHandbackIsScopedAndRetriesDoNotReopenItsWindow() {
        val request = WearRouteProtocol.AutoReturn(200, next)
        val ack = request.copy(ack = true)
        assertEquals(request, WearRouteProtocol.decodeAutoReturn(WearRouteProtocol.encodeAutoReturn(request)))
        assertEquals(ack, WearRouteProtocol.decodeAutoReturn(WearRouteProtocol.encodeAutoReturn(ack)))
        assertNull(WearRouteProtocol.decodeAutoReturn(byteArrayOf(1, 0)))
        assertNull(WearRouteProtocol.decodeAutoReturn(WearRouteProtocol.encodeAutoReturn(request).also { it[0] = 2 }))
        assertTrue(WearRouteProtocol.matchesAutoReturnAck(request, ack))
        assertFalse(WearRouteProtocol.matchesAutoReturnAck(request, ack.copy(serial = sensor)))
        assertFalse(WearRouteProtocol.matchesAutoReturnAck(request, ack.copy(generation = 201)))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.APPLY, WearRouteProtocol.classifyAutoReturn(200, 0, false))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.ACK_ONLY, WearRouteProtocol.classifyAutoReturn(200, 200, false))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.IGNORE, WearRouteProtocol.classifyAutoReturn(199, 200, false))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.ACK_ONLY, WearRouteProtocol.classifyAutoReturn(201, 200, true))
    }

    @Test fun defaultsMustBeAnOffCommandAndCannotUndoANewerAssignment() {
        val first = WearRouteProtocol.Command(200, true, sensor)
        val off = WearRouteProtocol.Command(201, false, sensor)
        val newer = WearRouteProtocol.Command(202, true, sensor)
        fun accepts(command: WearRouteProtocol.Command, current: WearRouteProtocol.Command) =
            WearRouteProtocol.acceptsDefaults(WearRouteProtocol.encode(command), current, current.generation, false)
        assertTrue(accepts(off, first))
        assertTrue(accepts(off, off)) // Bluetooth stop arrived before the reset
        assertFalse(accepts(off, newer)) // delayed reset must not revoke the latest route
        assertFalse(accepts(newer, off)) // defaults never enable direct mode
        assertFalse(WearRouteProtocol.acceptsDefaults(byteArrayOf(0), newer, 202, false))
        assertTrue(WearRouteProtocol.acceptsDefaults(byteArrayOf(0), newer, 202, true))
        assertTrue(WearRouteProtocol.acceptsDefaults(byteArrayOf(0), null, 0, false))
        assertFalse(WearRouteProtocol.acceptsDefaults(byteArrayOf(1), null, 0, false))
        assertFalse(WearRouteProtocol.acceptsDefaults(WearRouteProtocol.encode(off).copyOf(12), first, 200, false))
    }

    @Test fun aReturnNeverStopsTheOnlyCollectorWhenThePhoneCannotAcknowledge() {
        assertEquals(WearRouteProtocol.ReturnDisposition.WAIT_FOR_ACK, WearRouteProtocol.classifyReturn(true, false))
        assertEquals(WearRouteProtocol.ReturnDisposition.WAIT_FOR_ACK, WearRouteProtocol.classifyReturn(true, true))
        assertEquals(WearRouteProtocol.ReturnDisposition.KEEP_READING, WearRouteProtocol.classifyReturn(false, false))
        assertEquals(WearRouteProtocol.ReturnDisposition.LEGACY_CONNECTED, WearRouteProtocol.classifyReturn(false, true))
    }

    @Test fun generationCannotGoBackWhenPhoneClockDoesAndReturnMustMatchExactAssignment() {
        assertEquals(201L, WearRouteProtocol.nextGeneration(200, 50))
        val latest = WearRouteProtocol.Command(202, true, sensor)
        val stale = WearRouteProtocol.Reply(200, WearRouteProtocol.Kind.RETURN, false, sensor)
        val matching = stale.copy(generation = 202)
        assertFalse(WearRouteProtocol.matchesReply(latest, stale))
        assertFalse(WearRouteProtocol.matchesReply(latest, matching.copy(serial = next)))
        assertFalse(WearRouteProtocol.matchesReply(latest, matching.copy(serial = "SIBI:OTHER-${sensor.takeLast(6)}")))
        assertTrue(WearRouteProtocol.matchesReply(latest, matching))
        assertFalse(WearRouteProtocol.matchesReply(latest, matching.copy(kind = WearRouteProtocol.Kind.ACK)))
        assertTrue(WearRouteProtocol.matchesReply(latest, matching.copy(kind = WearRouteProtocol.Kind.ACK, direct = true)))
    }
}
