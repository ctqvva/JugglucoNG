package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.drivers.sibionics.SibionicsGs3Protocol.FrameCipher
import tk.glucodata.drivers.sibionics.SibionicsGs3ProtocolTest.Companion.bytes
import tk.glucodata.drivers.sibionics.SibionicsGs3ProtocolTest.Companion.page
import tk.glucodata.drivers.sibionics.SibionicsGs3Session.Action
import tk.glucodata.drivers.sibionics.SibionicsGs3Session.AuthAttempt
import tk.glucodata.drivers.sibionics.SibionicsGs3Session.State

class SibionicsGs3SessionTest {
    private val mac = bytes("11 22 33 44 55 66")
    private var now = 1_700_000_000_000L
    private val nowSeconds get() = now / 1000L

    private fun session(cursor: Int = 0) = SibionicsGs3Session(mac, cursor) { now }

    /** The sensor's reply, encrypted the way the session currently talks. */
    private fun reply(session: SibionicsGs3Session, plain: ByteArray): ByteArray =
        SibionicsGs3Protocol.applyCipher(session.cipher, mac, plain)!!

    private fun ack(cmd: Int, result: Int = 0, arg: Int = 0) =
        SibionicsGs3Protocol.frame(cmd, byteArrayOf(result.toByte(), arg.toByte()))

    private fun sysInfo(subtype: Int, payload: ByteArray = byteArrayOf(0)) =
        SibionicsGs3Protocol.frame(0xF0, byteArrayOf(subtype.toByte()) + payload)

    private fun clockPayload(activationSec: Long, lastIndex: Int = 0): ByteArray {
        val out = ByteArray(16)
        out[2] = (activationSec and 0xFF).toByte()
        out[3] = ((activationSec ushr 8) and 0xFF).toByte()
        out[4] = ((activationSec ushr 16) and 0xFF).toByte()
        out[5] = ((activationSec ushr 24) and 0xFF).toByte()
        out[14] = (lastIndex and 0xFF).toByte()
        out[15] = ((lastIndex ushr 8) and 0xFF).toByte()
        return out
    }

    private fun List<Action>.sends() = filterIsInstance<Action.Send>()

    private fun List<Action>.onlySend(): Action.Send = sends().single()

    @Test
    fun `v3 handshake skips bind-in for already-activated sensor and asks from the cursor`() {
        val s = session(cursor = 41)
        val auth = s.start().onlySend()
        assertEquals(State.WAITING_AUTH, s.state)
        assertEquals(FrameCipher.REGISTERED_V3, s.cipher)
        assertArrayEquals(SibionicsGs3Protocol.buildAuthV3(mac), auth.plain)
        assertArrayEquals(
            SibionicsGs3Protocol.aesOfb(SibionicsGs3Protocol.AUTH_KEY, mac + ByteArray(10), auth.plain),
            auth.wire,
        )

        // Real hardware reply: Ack(cmd=0xE2, result=1, arg=0)
        val sysInfo3 = s.onNotification(reply(s, ack(0xE2, result = 1))).onlySend()
        assertEquals(State.WAITING_SYSINFO3, s.state)
        assertArrayEquals(bytes("03 F0 03 0A"), sysInfo3.plain)

        // Already activated: skip BindIn and go straight to SysInfo(15).
        val sysInfo15 = s.onNotification(reply(s, sysInfo(3, clockPayload(1_700_000_000L, lastIndex = 41)))).onlySend()
        assertEquals(State.WAITING_SYSINFO15, s.state)
        assertArrayEquals(bytes("03 F0 0F FE"), sysInfo15.plain)

        val getData = s.onNotification(reply(s, sysInfo(15))).onlySend()
        assertEquals(State.STREAMING, s.state)
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(42), getData.plain)
        assertTrue(s.isV3)
    }

    @Test
    fun `v3 handshake sends bind-in only when sysinfo-3 proves factory-new sensor`() {
        val s = session(cursor = 0)
        s.start()
        s.onNotification(reply(s, ack(0xE2, result = 1)))

        val bindIn = s.onNotification(reply(s, sysInfo(3, clockPayload(0L)))).onlySend()
        assertEquals(State.WAITING_BIND_IN, s.state)
        assertArrayEquals(SibionicsGs3Protocol.buildBindIn(nowSeconds), bindIn.plain)

        // The BindIn ACK echoes cmd 0x35 in its 10-byte form with result = 1.
        val bindAck = SibionicsGs3Protocol.frame(0x35, bytes("01 00 44 33 22 11 3C"))
        val sysInfo15 = s.onNotification(reply(s, bindAck)).onlySend()
        assertEquals(State.WAITING_SYSINFO15, s.state)
        assertArrayEquals(bytes("03 F0 0F FE"), sysInfo15.plain)
    }

    @Test
    fun `bind-in alt ack cmd 0x38 is accepted and result 0 fails`() {
        val s = session()
        s.start()
        s.onNotification(reply(s, ack(0xE2, result = 1)))
        s.onNotification(reply(s, sysInfo(3, clockPayload(0L))))
        s.onNotification(reply(s, ack(0x38, result = 1)))
        assertEquals(State.WAITING_SYSINFO15, s.state)

        val rejected = session()
        rejected.start()
        rejected.onNotification(reply(rejected, ack(0xE2, result = 1)))
        rejected.onNotification(reply(rejected, sysInfo(3, clockPayload(0L))))
        val actions = rejected.onNotification(reply(rejected, ack(0x35, result = 0, arg = 2)))
        assertEquals(State.FAILED, rejected.state)
        assertTrue(actions.single() is Action.Failed)
    }

    @Test
    fun `missing or rejected sysinfo-3 attaches read-only without sending bind-in`() {
        val timedOut = session()
        timedOut.start()
        timedOut.onNotification(reply(timedOut, ack(0xE2, result = 1)))
        assertEquals(State.WAITING_SYSINFO3, timedOut.state)
        val afterTimeout = timedOut.onStepTimeout().onlySend()
        assertEquals(State.WAITING_SYSINFO15, timedOut.state)
        assertArrayEquals(bytes("03 F0 0F FE"), afterTimeout.plain)

        val rejected = session()
        rejected.start()
        rejected.onNotification(reply(rejected, ack(0xE2, result = 1)))
        val afterErr = rejected.onNotification(reply(rejected, ack(0x00, result = 0))).onlySend()
        assertEquals(State.WAITING_SYSINFO15, rejected.state)
        assertArrayEquals(bytes("03 F0 0F FE"), afterErr.plain)

        val shortPayload = session()
        shortPayload.start()
        shortPayload.onNotification(reply(shortPayload, ack(0xE2, result = 1)))
        val afterShort = shortPayload.onNotification(reply(shortPayload, sysInfo(3, bytes("00 00")))).onlySend()
        assertEquals(State.WAITING_SYSINFO15, shortPayload.state)
        assertArrayEquals(bytes("03 F0 0F FE"), afterShort.plain)
    }

    @Test
    fun `auth falls back plain then v2 rc4 then fails`() {
        val s = session()
        s.start()
        assertEquals(AuthAttempt.V3_REGISTERED, s.authAttempt)

        val plain = s.onStepTimeout().onlySend()
        assertEquals(AuthAttempt.V3_PLAIN, s.authAttempt)
        assertEquals(FrameCipher.PLAIN, s.cipher)
        assertArrayEquals(SibionicsGs3Protocol.buildAuthV3(mac), plain.wire)

        val v2 = s.onStepTimeout().onlySend()
        assertEquals(AuthAttempt.V2_RC4, s.authAttempt)
        assertFalse(s.isV3)
        assertEquals(FrameCipher.RC4, s.cipher)
        assertArrayEquals(SibionicsProtocol.encrypt(SibionicsGs3Protocol.buildAuthV2(mac)), v2.wire)

        val failed = s.onStepTimeout()
        assertEquals(State.FAILED, s.state)
        assertTrue(failed.single() is Action.Failed)
    }

    @Test
    fun `an unexpected or refused auth reply counts as not accepted`() {
        val s = session()
        s.start()
        // V3 auth explicitly refused (result = 0).
        s.onNotification(reply(s, ack(0xE2, result = 0, arg = 2)))
        assertEquals(AuthAttempt.V3_PLAIN, s.authAttempt)
        // Generic error ACK (cmd = 0, result = 0) observed on hardware.
        s.onNotification(ack(0x00, result = 0, arg = 0))
        assertEquals(AuthAttempt.V2_RC4, s.authAttempt)
        // Generic error ACK on V2_RC4 fails the session.
        val failed = s.onNotification(reply(s, ack(0x00, result = 0, arg = 0)))
        assertEquals(State.FAILED, s.state)
        assertTrue(failed.single() is Action.Failed)
    }

    @Test
    fun `v3 accepted in plain keeps talking plain and delayed registered reply adopts registered`() {
        val s = session()
        s.start()
        s.onStepTimeout()
        val sysInfo3 = s.onNotification(ack(0xE2, result = 1)).onlySend()
        assertEquals(State.WAITING_SYSINFO3, s.state)
        assertEquals(FrameCipher.PLAIN, s.cipher)
        assertArrayEquals(sysInfo3.plain, sysInfo3.wire)

        // A delayed REGISTERED_V3 ack arriving during V3_PLAIN switches the session back.
        val delayed = session()
        delayed.start()
        delayed.onStepTimeout()
        assertEquals(FrameCipher.PLAIN, delayed.cipher)
        val encryptedAck = SibionicsGs3Protocol.applyCipher(FrameCipher.REGISTERED_V3, mac, ack(0xE2, result = 1))!!
        val next = delayed.onNotification(encryptedAck).onlySend()
        assertEquals(FrameCipher.REGISTERED_V3, delayed.cipher)
        assertArrayEquals(
            SibionicsGs3Protocol.applyCipher(FrameCipher.REGISTERED_V3, mac, next.plain),
            next.wire,
        )
    }

    @Test
    fun `v2 handshake runs id-bind, sysinfo 1 and 7, activate and time`() {
        val s = session(cursor = 0)
        s.start()
        s.onStepTimeout()
        s.onStepTimeout()
        assertEquals(AuthAttempt.V2_RC4, s.authAttempt)

        val idBind = s.onNotification(reply(s, ack(0x01))).onlySend()
        assertEquals(State.WAITING_ID_BIND, s.state)
        assertArrayEquals(SibionicsGs3Protocol.buildIdBind(1), idBind.plain)

        // Any result other than 0 or 2 retries once with seq 2.
        val retry = s.onNotification(reply(s, ack(0x13, result = 1))).onlySend()
        assertArrayEquals(SibionicsGs3Protocol.buildIdBind(2), retry.plain)
        assertEquals(State.WAITING_ID_BIND, s.state)

        assertArrayEquals(bytes("03 F0 01 0C"), s.onNotification(reply(s, ack(0x13))).onlySend().plain)
        assertEquals(State.WAITING_SYSINFO1, s.state)
        assertArrayEquals(bytes("03 F0 07 06"), s.onNotification(reply(s, sysInfo(1))).onlySend().plain)
        assertEquals(State.WAITING_SYSINFO7, s.state)
        assertArrayEquals(
            SibionicsGs3Protocol.buildActivate(nowSeconds),
            s.onNotification(reply(s, sysInfo(7))).onlySend().plain,
        )
        assertEquals(State.WAITING_ACTIVATE, s.state)
        assertArrayEquals(
            SibionicsGs3Protocol.buildTime(nowSeconds),
            s.onNotification(reply(s, ack(0x0F))).onlySend().plain,
        )
        assertEquals(State.WAITING_TIME, s.state)
        val getData = s.onNotification(reply(s, ack(0x03))).onlySend()
        assertEquals(State.STREAMING, s.state)
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV2(1), getData.plain)
        assertArrayEquals(SibionicsProtocol.encrypt(getData.plain), getData.wire)

        // A non-contiguous live push at start=5 while cursor=0 stores the live reading without
        // skipping history indices 1..4.
        val pageActions = s.onNotification(reply(s, page(0x32, start = 5, trailer = 0, glucoseX10 = listOf(64))))
        val received = pageActions.filterIsInstance<Action.Page>().single().page
        assertEquals(64, received.records.single().glucoseX10)
        assertEquals(0, s.cursor)
        assertTrue(s.storePage(received) { true })
        assertEquals(0, s.cursor)

        // A contiguous live push at start=1 (matching requestStartIndex(0)) advances the cursor.
        val contiguous = s.onNotification(reply(s, page(0x32, start = 1, trailer = 0, glucoseX10 = listOf(62))))
            .filterIsInstance<Action.Page>().single().page
        assertTrue(s.storePage(contiguous) { true })
        assertEquals(1, s.cursor)
    }

    private fun toIdBind(s: SibionicsGs3Session) {
        s.start()
        s.onStepTimeout()
        s.onStepTimeout()
        s.onNotification(reply(s, ack(0x01)))
    }

    @Test
    fun `id-bind result 2 is a wrong account`() {
        val s = session()
        toIdBind(s)
        val actions = s.onNotification(reply(s, ack(0x13, result = 2)))
        assertEquals(State.FAILED, s.state)
        assertTrue((actions.single() as Action.Failed).reason.contains("another account"))
    }

    @Test
    fun `id-bind rejected twice fails`() {
        val s = session()
        toIdBind(s)
        s.onNotification(reply(s, ack(0x13, result = 3)))
        s.onNotification(reply(s, ack(0x13, result = 3)))
        assertEquals(State.FAILED, s.state)
    }

    private fun streamingV3(cursor: Int = 0): SibionicsGs3Session {
        val s = session(cursor)
        s.start()
        s.onNotification(reply(s, ack(0xE2, result = 1)))
        s.onNotification(reply(s, sysInfo(3, clockPayload(1_700_000_000L))))
        s.onNotification(reply(s, sysInfo(15)))
        assertEquals(State.STREAMING, s.state)
        return s
    }

    @Test
    fun `stored pages move the cursor to their last index and never back`() {
        val s = streamingV3(cursor = 10)
        fun receive(start: Int, trailer: Int, values: List<Int>) =
            s.onNotification(reply(s, page(0x39, start, trailer, values))).filterIsInstance<Action.Page>().single().page

        assertTrue(s.storePage(receive(20, 0, listOf(50, 51))) { true })
        assertEquals(21, s.cursor)
        assertTrue(s.storePage(receive(12, 9, listOf(50))) { true })
        assertEquals(21, s.cursor)
        // An empty page carries no index to resume from.
        assertTrue(s.storePage(receive(90, 0, emptyList())) { error("empty page must not write") })
        assertEquals(21, s.cursor)
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(22), s.requestNextPage()!!.plain)
    }

    @Test
    fun `multi-record final history page advances cursor to last record so live pushes stay contiguous`() {
        // Reproduces hardware trace (SIBI:AAA263101PZ6): 0x39 start=705 count=3 (705..707)
        // followed by live 0x32 start=708 and start=709.
        val s = streamingV3(cursor = 697)
        val finalHistory = s.onNotification(reply(s, page(0x39, start = 705, trailer = 0, glucoseX10 = listOf(57, 61, 65))))
            .filterIsInstance<Action.Page>().single().page
        assertTrue(s.storePage(finalHistory) { nextCursor ->
            assertEquals(707, nextCursor)
            true
        })
        assertEquals(707, s.cursor)

        val live708 = s.onNotification(reply(s, page(0x32, start = 708, trailer = 0, glucoseX10 = listOf(64))))
            .filterIsInstance<Action.Page>().single().page
        assertTrue(s.storePage(live708) { nextCursor ->
            assertEquals(708, nextCursor)
            true
        })
        assertEquals(708, s.cursor)

        val live709 = s.onNotification(reply(s, page(0x32, start = 709, trailer = 0, glucoseX10 = listOf(63))))
            .filterIsInstance<Action.Page>().single().page
        assertTrue(s.storePage(live709) { nextCursor ->
            assertEquals(709, nextCursor)
            true
        })
        assertEquals(709, s.cursor)
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(710), s.requestNextPage()!!.plain)
    }

    @Test
    fun `unsolicited live push during backfill preserves history cursor while contiguous live push advances it`() {
        val s = streamingV3(cursor = 10)
        fun receiveLive(start: Int, values: List<Int>) =
            s.onNotification(reply(s, page(0x32, start, 0, values))).filterIsInstance<Action.Page>().single().page
        fun receiveHistory(start: Int, trailer: Int, values: List<Int>) =
            s.onNotification(reply(s, page(0x39, start, trailer, values))).filterIsInstance<Action.Page>().single().page

        // Live push at index 50 arrives while history is still at cursor=10: must NOT jump cursor.
        assertTrue(s.storePage(receiveLive(50, listOf(65))) { nextCursor ->
            assertEquals(10, nextCursor)
            true
        })
        assertEquals(10, s.cursor)
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(11), s.requestNextPage()!!.plain)

        // Backfill catches up to 50.
        assertTrue(s.storePage(receiveHistory(50, 0, listOf(65))) { nextCursor ->
            assertEquals(50, nextCursor)
            true
        })
        assertEquals(50, s.cursor)

        // Next contiguous live push (51 == requestStartIndex(50)) advances cursor to 51.
        assertTrue(s.storePage(receiveLive(51, listOf(66))) { nextCursor ->
            assertEquals(51, nextCursor)
            true
        })
        assertEquals(51, s.cursor)
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(52), s.requestNextPage()!!.plain)
    }

    @Test
    fun `failed storage leaves the request on the previous cursor until retry succeeds`() {
        val s = streamingV3(cursor = 10)
        val wire = reply(s, page(0x39, start = 20, trailer = 0, glucoseX10 = listOf(50, 51)))
        val received = s.onNotification(wire).filterIsInstance<Action.Page>().single().page
        assertFalse(s.storePage(received) { nextCursor ->
            assertEquals(21, nextCursor)
            assertEquals(10, s.cursor)
            false
        })
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(11), s.requestNextPage()!!.plain)
        assertTrue(s.storePage(received) { true })
        assertArrayEquals(SibionicsGs3Protocol.buildGetDataV3(22), s.requestNextPage()!!.plain)
    }

    @Test
    fun `next page is only requested while streaming`() {
        val s = session()
        assertNull(s.requestNextPage())
        s.start()
        assertNull(s.requestNextPage())
    }

    @Test
    fun `get-data ack and stray frames do not disturb streaming`() {
        val s = streamingV3()
        val actions = s.onNotification(reply(s, ack(0x39, result = 1)))
        assertEquals(State.STREAMING, s.state)
        assertTrue(actions.sends().isEmpty())
        assertTrue(actions.filterIsInstance<Action.Note>().single().text.contains("get-data accepted"))
        val refused = s.onNotification(reply(s, ack(0x39, result = 0, arg = 5)))
        assertEquals(State.STREAMING, s.state)
        assertTrue(refused.filterIsInstance<Action.Note>().single().text.contains("get-data refused"))
        assertTrue(s.onStepTimeout().isEmpty())
    }

    @Test
    fun `a page split over default-mtu notifications is reassembled`() {
        val s = streamingV3()
        val wire = reply(s, page(0x39, start = 3, trailer = 0, glucoseX10 = listOf(55, 56, 57)))
        assertEquals(56, wire.size)
        val chunks = wire.toList().chunked(20).map { it.toByteArray() }
        assertTrue(s.onNotification(chunks[0]).filterIsInstance<Action.Page>().isEmpty())
        assertTrue(s.onNotification(chunks[1]).filterIsInstance<Action.Page>().isEmpty())
        val page = s.onNotification(chunks[2]).filterIsInstance<Action.Page>().single().page
        assertEquals(listOf(55, 56, 57), page.records.map { it.glucoseX10 })
    }

    @Test
    fun `a stale fragment is dropped`() {
        val s = streamingV3()
        val first = reply(s, page(0x39, start = 3, trailer = 0, glucoseX10 = listOf(55, 56))).copyOf(20)
        s.onNotification(first)
        now += 5_000L
        val whole = reply(s, page(0x39, start = 4, trailer = 0, glucoseX10 = listOf(60)))
        val page = s.onNotification(whole.copyOf(20)).filterIsInstance<Action.Page>()
        assertTrue(page.isEmpty())
        val done = s.onNotification(whole.copyOfRange(20, whole.size)).filterIsInstance<Action.Page>().single()
        assertEquals(4, done.page.startIndex)
    }

    @Test
    fun `pages before auth are not taken as an auth answer`() {
        val s = session()
        s.start()
        s.onNotification(reply(s, page(0x32, start = 1, trailer = 0, glucoseX10 = listOf(50))))
        assertEquals(AuthAttempt.V3_REGISTERED, s.authAttempt)
        assertEquals(State.WAITING_AUTH, s.state)
    }

    @Test
    fun `only auth frames are marked as carrying the session key`() {
        val s = session()
        assertTrue(s.start().onlySend().sensitive)
        assertTrue(s.onStepTimeout().onlySend().sensitive)
        assertTrue(s.onStepTimeout().onlySend().sensitive)
        val idBind = s.onNotification(reply(s, ack(0x01))).onlySend()
        assertFalse(idBind.sensitive)
        val v3 = session()
        v3.start()
        assertFalse(v3.onNotification(reply(v3, ack(0xE2, result = 1))).onlySend().sensitive)
    }

    @Test
    fun `each real request bumps the send count and ignored frames do not`() {
        val s = session()
        toIdBind(s)
        val afterFirst = s.sendCount
        // An ignored frame in the same state sends nothing.
        s.onNotification(reply(s, sysInfo(9)))
        assertEquals(afterFirst, s.sendCount)
        assertEquals(State.WAITING_ID_BIND, s.state)
        // The seq 2 retry stays in WAITING_ID_BIND but is a new attempt.
        s.onNotification(reply(s, ack(0x13, result = 1)))
        assertEquals(State.WAITING_ID_BIND, s.state)
        assertEquals(afterFirst + 1, s.sendCount)
    }

    @Test
    fun `handshake silence after auth fails the connection`() {
        val s = session()
        s.start()
        s.onNotification(reply(s, ack(0xE2, result = 1)))
        // SysInfo(3) timeout attaches read-only; silence on SysInfo(15) fails the connection.
        s.onStepTimeout()
        assertEquals(State.WAITING_SYSINFO15, s.state)
        assertTrue(s.onStepTimeout().single() is Action.Failed)
        assertEquals(State.FAILED, s.state)
    }
}
