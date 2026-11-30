package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGs3V3SessionTests {

    private val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val registrationKey = SibionicsGs3V3Constants.REGISTRATION_KEY_EU
    private val accountId = SibionicsGs3V3AccountId.encode("12345")
    private val nowMs = 1_700_000_000_123L
    private val nowSeconds = nowMs / 1000L
    private val cipher = SibionicsGs3V3Cipher(mac)

    private fun session(revision: String = "1.1.6I_V3.4.0", cursor: Int = 0) =
        SibionicsGs3V3Session(mac, registrationKey, accountId, revision, { nowMs }, cursor)

    private fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun le32(value: Long): ByteArray =
        ByteArray(4) { ((value shr (8 * it)) and 0xFF).toByte() }

    private fun le16At(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    private fun wire(plain: ByteArray): ByteArray = cipher.apply(plain)

    private fun plainOf(notification: ByteArray): ByteArray = cipher.apply(notification)

    private fun sends(actions: List<SibionicsGs3V3Session.Action>) =
        actions.filterIsInstance<SibionicsGs3V3Session.Action.Send>()

    private fun authAck(): ByteArray =
        wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_AUTH, byteArrayOf(1, 0)))

    private fun infoReply(): ByteArray =
        wire(SibionicsGs3V3Frame.build(0xF1, byteArrayOf(1, 2)))

    private fun clockReply(activationSeconds: Long): ByteArray =
        wire(
            SibionicsGs3V3Frame.build(
                SibionicsGs3V3Constants.CMD_INFO,
                le16(7) + le32(activationSeconds) + le32(nowSeconds) + le32(nowSeconds) + le16(4),
            ),
        )

    private fun activationAck(timestamp: Long): ByteArray =
        wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_ACTIVATE, byteArrayOf(1, 0) + le32(timestamp)))

    private fun isActivation(notification: ByteArray): Boolean =
        SibionicsGs3V3Frame.parse(plainOf(notification))?.cmd == SibionicsGs3V3Constants.CMD_ACTIVATE

    private fun streamingSession(cursor: Int = 0): SibionicsGs3V3Session {
        val session = session(cursor = cursor)
        session.start()
        session.onNotification(authAck())
        session.onNotification(clockReply(nowSeconds))
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
        return session
    }

    private fun dataPage(cmd: Int, start: Int, count: Int): ByteArray =
        wire(
            SibionicsGs3V3Frame.build(
                cmd,
                byteArrayOf(count.toByte()) + le16(start) + ByteArray(16 * count) + le16(0),
            ),
        )

    private fun historyPage(start: Int, count: Int): ByteArray =
        dataPage(SibionicsGs3V3Constants.CMD_DATA_HISTORY, start, count)

    private fun historyAck(status: Int = 0, detail: Int = 0): ByteArray =
        wire(
            SibionicsGs3V3Frame.build(
                SibionicsGs3V3Constants.CMD_HISTORY,
                byteArrayOf(status.toByte(), detail.toByte()),
            ),
        )

    private fun requestedFirst(actions: List<SibionicsGs3V3Session.Action>): Int {
        val history = sends(actions).single { it.label == "history" }
        val parsed = SibionicsGs3V3Frame.parse(plainOf(history.wire))
        assertNotNull(parsed)
        assertArrayEquals(byteArrayOf(0, 0), parsed!!.payload.copyOfRange(2, 4))
        return le16At(parsed.payload, 0)
    }

    @Test
    fun v2RevisionNeverSends() {
        val session = session("1.1.6I_V2.4.0")
        val actions = session.start()
        assertTrue(actions.isNotEmpty())
        assertTrue(actions.all { it is SibionicsGs3V3Session.Action.Failed })
        assertEquals(SibionicsGs3V3Session.State.FAILED, session.state)
    }

    @Test
    fun startSendsEncryptedAuth() {
        val session = session()
        val actions = session.start()
        assertEquals(1, actions.size)
        val send = sends(actions).single()
        assertEquals("auth", send.label)
        val frame = plainOf(send.wire)
        assertArrayEquals(byteArrayOf(0x25, 0xE2.toByte(), 0), frame.copyOfRange(0, 3))
        assertArrayEquals(SibionicsGs3V3Commands.auth(mac, registrationKey, accountId), frame)
        assertEquals(SibionicsGs3V3Session.State.AUTH, session.state)
    }

    @Test
    fun missingClockAttachesReadOnly() {
        val session = session()
        session.start()
        val afterAuth = session.onNotification(authAck())
        assertTrue(sends(afterAuth).isNotEmpty())
        session.onNotification(infoReply())
        assertEquals(SibionicsGs3V3Session.State.CLOCK, session.state)
        val actions = session.onStepTimeout()
        assertFalse(actions.any { it is SibionicsGs3V3Session.Action.Send && isActivation(it.wire) })
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
    }

    @Test
    fun alreadyActivatedSkipsActivation() {
        val session = session()
        session.start()
        session.onNotification(authAck())
        val actions = session.onNotification(clockReply(nowSeconds))
        assertFalse(actions.any { it is SibionicsGs3V3Session.Action.Send && isActivation(it.wire) })
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
    }

    @Test
    fun factoryFreshActivatesAndConfirms() {
        val session = session()
        session.start()
        session.onNotification(authAck())
        val actions = session.onNotification(clockReply(0))
        assertEquals(SibionicsGs3V3Session.State.ACTIVATE, session.state)
        val activation = sends(actions).single { isActivation(it.wire) }
        val frame = SibionicsGs3V3Frame.parse(plainOf(activation.wire))
        assertNotNull(frame)
        assertEquals(nowSeconds, u32(frame!!.payload, 0))
        val confirmed = session.onNotification(activationAck(nowSeconds))
        assertTrue(confirmed.none { it is SibionicsGs3V3Session.Action.Failed })
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
    }

    @Test
    fun activationAckWithWrongTimestampFails() {
        val session = session()
        session.start()
        session.onNotification(authAck())
        session.onNotification(clockReply(0))
        val actions = session.onNotification(activationAck(nowSeconds + 1))
        assertTrue(actions.any { it is SibionicsGs3V3Session.Action.Failed })
        assertEquals(SibionicsGs3V3Session.State.FAILED, session.state)
    }

    @Test
    fun historyRequestAlwaysUsesZeroLast() {
        val session = session()
        session.start()
        session.onNotification(authAck())
        val actions = session.onNotification(clockReply(nowSeconds))
        val history = sends(actions).first()
        assertEquals("history", history.label)
        val frame = plainOf(history.wire)
        val parsed = SibionicsGs3V3Frame.parse(frame)
        assertNotNull(parsed)
        assertEquals(SibionicsGs3V3Constants.CMD_HISTORY, parsed!!.cmd)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), parsed.payload)
    }

    @Test
    fun infoTimeoutAttachesReadOnlyWithoutActivation() {
        val session = session()
        session.start()
        session.onNotification(authAck())
        assertEquals(SibionicsGs3V3Session.State.INFO, session.state)
        val actions = session.onStepTimeout()
        assertTrue(actions.none { it is SibionicsGs3V3Session.Action.Failed })
        assertFalse(actions.any { it is SibionicsGs3V3Session.Action.Send && isActivation(it.wire) })
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
    }

    @Test
    fun stepTimeoutFailsConnection() {
        val session = session()
        session.start()
        assertEquals(SibionicsGs3V3Session.State.AUTH, session.state)
        val actions = session.onStepTimeout()
        assertTrue(actions.any { it is SibionicsGs3V3Session.Action.Failed })
        assertEquals(SibionicsGs3V3Session.State.FAILED, session.state)
    }

    @Test
    fun activationDecisionIsSingleFunction() {
        assertEquals(
            SibionicsGs3V3Session.Decision.ATTACH_READ_ONLY,
            SibionicsGs3V3Session.activationDecision(false, 0, null),
        )
        assertEquals(
            SibionicsGs3V3Session.Decision.ATTACH_READ_ONLY,
            SibionicsGs3V3Session.activationDecision(false, nowSeconds, null),
        )
        assertEquals(
            SibionicsGs3V3Session.Decision.ACTIVATE,
            SibionicsGs3V3Session.activationDecision(true, 0, null),
        )
        assertEquals(
            SibionicsGs3V3Session.Decision.ALREADY_ACTIVATED,
            SibionicsGs3V3Session.activationDecision(true, nowSeconds, null),
        )
        assertEquals(
            SibionicsGs3V3Session.Decision.ALREADY_ACTIVATED,
            SibionicsGs3V3Session.activationDecision(true, 0, nowSeconds),
        )
    }

    @Test
    fun streamingNotificationEmitsPageAndHistoryEnd() {
        val session = streamingSession()
        val record = ByteArray(16)
        record[6] = 123
        record[7] = 0
        val pagePayload = byteArrayOf(1) + le16(100) + record + le16(0)
        val pageActions = session.onNotification(
            wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_DATA_HISTORY, pagePayload)),
        )
        val page = pageActions.filterIsInstance<SibionicsGs3V3Session.Action.Page>().single()
        assertEquals(100, page.page.startIndex)
        assertEquals(123, page.page.records.single().displayGlucoseRaw)

        val ackActions = session.onNotification(historyAck(detail = 5))
        val ended = ackActions.filterIsInstance<SibionicsGs3V3Session.Action.HistoryEnded>().single()
        assertEquals(5, ended.detail)
        assertEquals(101, requestedFirst(ackActions))
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
    }

    @Test
    fun nonzeroHistoryAckEmitsHistoryRefused() {
        val session = streamingSession()
        val actions = session.onNotification(
            wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_HISTORY, byteArrayOf(1, 0))),
        )
        val refused = actions.single() as SibionicsGs3V3Session.Action.HistoryRefused
        assertEquals(0, refused.detail)
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
    }

    @Test
    fun otherAcksRemainNotes() {
        val session = streamingSession()
        val actions = session.onNotification(
            wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_DATA_LIVE, byteArrayOf(0, 5))),
        )
        assertTrue(actions.single() is SibionicsGs3V3Session.Action.Note)
    }

    @Test
    fun restoredCursorDrivesFirstHistoryRequest() {
        val session = session(cursor = 42)
        session.start()
        session.onNotification(authAck())
        val actions = session.onNotification(clockReply(nowSeconds))

        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
        assertEquals(43, requestedFirst(actions))
    }

    @Test
    fun restoredCursorAboveMaximumIsClamped() {
        val session = session(cursor = 0x1_0000)
        session.start()
        session.onNotification(authAck())
        val actions = session.onNotification(clockReply(nowSeconds))

        assertEquals(0xFFFF, requestedFirst(actions))
    }

    @Test
    fun pageAndHistoryAckRequestNextRange() {
        val session = streamingSession(42)
        val pageActions = session.onNotification(historyPage(43, 2))
        assertEquals(43, pageActions.filterIsInstance<SibionicsGs3V3Session.Action.Page>().single().page.startIndex)

        val ackActions = session.onNotification(historyAck())
        assertTrue(ackActions.any { it is SibionicsGs3V3Session.Action.HistoryEnded })
        assertEquals(45, requestedFirst(ackActions))
    }

    @Test
    fun repeatedAckWithoutNewPageEndsHistoryWithoutAnotherRequest() {
        val session = streamingSession(42)
        session.onNotification(historyPage(43, 2))
        assertEquals(45, requestedFirst(session.onNotification(historyAck())))

        val actions = session.onNotification(historyAck())
        assertTrue(actions.single() is SibionicsGs3V3Session.Action.HistoryEnded)
        assertTrue(sends(actions).isEmpty())
    }

    @Test
    fun livePageDoesNotAdvanceHistoryCursor() {
        val session = streamingSession(42)
        val liveActions = session.onNotification(
            dataPage(SibionicsGs3V3Constants.CMD_DATA_LIVE, 200, 1),
        )
        assertEquals(200, liveActions.filterIsInstance<SibionicsGs3V3Session.Action.Page>().single().page.startIndex)

        session.onNotification(historyPage(43, 2))
        assertEquals(45, requestedFirst(session.onNotification(historyAck())))
    }

    @Test
    fun cachedPageDoesNotAdvanceHistoryCursor() {
        val session = streamingSession(42)
        session.onNotification(dataPage(SibionicsGs3V3Constants.CMD_DATA_CACHED, 200, 1))

        session.onNotification(historyPage(43, 2))
        assertEquals(45, requestedFirst(session.onNotification(historyAck())))
    }

    @Test
    fun refusedHistoryDoesNotRequestAnotherPage() {
        val session = streamingSession(42)

        val actions = session.onNotification(historyAck(status = 1, detail = 7))

        assertTrue(actions.single() is SibionicsGs3V3Session.Action.HistoryRefused)
        assertTrue(sends(actions).isEmpty())
    }
}
