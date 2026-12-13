package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGs1ProSessionTest {
    private val p = SibionicsV3Protocol
    private val macProtocol = hex("B77F87E25AF1")
    private val iv = p.registeredIv(macProtocol)
    private val sessionKey = "GKSHGDU0TYA456G4".toByteArray(Charsets.US_ASCII)
    private val userIdBytes = p.userIdBytes("123456789")
    private val sens = p.sensCodeBytes("1A2B")
    private val nowSec = 1_700_000_000L

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val sessionEu = "THE544U0TYITE461".toByteArray(Charsets.US_ASCII)

    private fun newSession(
        sensCode: ByteArray? = sens,
        cursor: Int = 0,
        keys: List<Pair<String, ByteArray>> = listOf("cn" to sessionKey),
        now: () -> Long = { nowSec },
        identityVerified: Boolean = true,
    ) = SibionicsGs1ProSession(macProtocol, keys, userIdBytes, sensCode, now, cursor, identityVerified)

    private fun enc(plain: ByteArray): ByteArray =
        p.applyCipher(SibionicsV3Protocol.FrameCipher.REGISTERED, iv, plain)

    private fun u16le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    private fun i32le(v: Int) = ByteArray(4) { i -> ((v ushr (i * 8)) and 0xFF).toByte() }

    private fun clockReply(activationSec: Int): ByteArray {
        val payload = byteArrayOf(3) + u16le(7) + i32le(activationSec) +
            i32le(1_700_000_100) + i32le(1_699_999_000.toInt()) + u16le(42)
        return enc(p.frame(0xF0, payload))
    }

    private fun authOk(session: SibionicsGs1ProSession) {
        session.start()
        val actions = session.onNotification(enc(p.frame(0xE2, byteArrayOf(1, 0))))
        assertTrue(actions.any { it is SibionicsGs1ProSession.Action.Send && it.label == "clock-query" })
    }

    @Test
    fun startSendsRegisteredAuth() {
        val actions = newSession().start()
        val send = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().single()
        assertEquals("auth", send.label)
        val plain = p.decryptRegistered(send.wire, iv)
        assertEquals(0xE2, plain[1].toInt() and 0xFF)
        assertEquals(38, plain.size)
    }

    @Test
    fun authRefusedAdvancesToNextCandidateThenFails() {
        val session = newSession()
        session.start()
        // CN REGISTERED refused (arg 4 -> translated error 25): advance to PLAIN.
        val first = session.onNotification(enc(p.frame(0xE2, byteArrayOf(0, 4))))
        assertTrue(first.any { it is SibionicsGs1ProSession.Action.Note && it.text.contains("error=25") })
        val sends = first.filterIsInstance<SibionicsGs1ProSession.Action.Send>()
        assertEquals(1, sends.size)
        assertEquals("auth", sends[0].label)
        assertEquals(0xE2, sends[0].wire[1].toInt() and 0xFF) // PLAIN retry: cmd readable
        // Plain refusal exhausts the candidates.
        val second = session.onNotification(p.frame(0xE2, byteArrayOf(0, 4)))
        val failed = second.filterIsInstance<SibionicsGs1ProSession.Action.Failed>()
        assertEquals(1, failed.size)
        assertTrue(failed[0].reason.contains("exhausted"))
    }

    @Test
    fun cnRefusalAdvancesToEuKey() {
        val session = newSession(keys = listOf("cn" to sessionKey, "eu" to sessionEu))
        session.start()
        val actions = session.onNotification(enc(p.frame(0xE2, byteArrayOf(0, 4))))
        val send = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().single()
        assertEquals("auth", send.label)
        val plain = p.decryptRegistered(send.wire, iv)
        // Session-key field (frame[9..25]) now carries the EU session key.
        assertTrue(plain.copyOfRange(9, 25).contentEquals(sessionEu))
        // EU ack succeeds and the session proceeds on REGISTERED.
        val after = session.onNotification(enc(p.frame(0xE2, byteArrayOf(1, 0))))
        assertTrue(after.any { it is SibionicsGs1ProSession.Action.Send && it.label == "clock-query" })
    }

    @Test
    fun authPlainFallbackOnTimeout() {
        val session = newSession()
        session.start()
        val retry = session.onStepTimeout()
        val send = retry.filterIsInstance<SibionicsGs1ProSession.Action.Send>().single()
        assertEquals("auth", send.label)
        // Plain wire frame is readable without decryption.
        assertEquals(0xE2, send.wire[1].toInt() and 0xFF)
        // Plain ACK completes auth and keeps PLAIN cipher for the clock query.
        val actions = session.onNotification(p.frame(0xE2, byteArrayOf(1, 0)))
        val clockSend = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().single()
        assertEquals("clock-query", clockSend.label)
        assertEquals(
            "03 F0 03 0A",
            clockSend.wire.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) },
        )
    }

    @Test
    fun secondAuthTimeoutFails() {
        val session = newSession()
        session.start()
        session.onStepTimeout()
        val failed = session.onStepTimeout().filterIsInstance<SibionicsGs1ProSession.Action.Failed>()
        assertEquals(1, failed.size)
    }

    @Test
    fun alreadyActivatedAttachesReadOnly() {
        val session = newSession()
        authOk(session)
        val actions = session.onNotification(clockReply(1_699_000_000))
        assertTrue(actions.any { it is SibionicsGs1ProSession.Action.Note && it.text.contains("already activated") })
        val sends = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>()
        assertEquals(listOf("history", "sysinfo14", "sysinfo18"), sends.map { it.label })
        // No BindIn was sent.
        assertTrue(sends.none { it.label == "bindin-single" })
    }

    @Test
    fun factoryNewWithSensActivatesThenStreams() {
        val session = newSession()
        authOk(session)
        val actions = session.onNotification(clockReply(0))
        val bindin = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().single()
        assertEquals("bindin-single", bindin.label)
        val plain = p.decryptRegistered(bindin.wire, iv)
        assertEquals(0x38, plain[1].toInt() and 0xFF)
        assertEquals(23, plain.size)

        val ack = p.frame(
            0x38,
            byteArrayOf(1, 0) + i32le(nowSec.toInt()) + byteArrayOf(3),
        )
        val after = session.onNotification(enc(ack))
        assertTrue(after.any { it is SibionicsGs1ProSession.Action.Note && it.text.contains("activated itime=") })
        assertTrue(after.filterIsInstance<SibionicsGs1ProSession.Action.Send>().any { it.label == "history" })
    }

    @Test
    fun factoryNewWithoutSensStaysReadOnly() {
        val session = newSession(sensCode = null)
        authOk(session)
        val actions = session.onNotification(clockReply(0))
        assertTrue(actions.any { it is SibionicsGs1ProSession.Action.Note && it.text.contains("not activating") })
        assertTrue(actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().none { it.label == "bindin-single" })
    }

    @Test
    fun factoryNewUnverifiedSensorIsNotActivated() {
        val session = newSession(identityVerified = false)
        authOk(session)
        val actions = session.onNotification(clockReply(0))
        assertTrue(
            actions.any {
                it is SibionicsGs1ProSession.Action.Note &&
                    it.text.contains("identity unverified")
            },
        )
        val sends = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>()
        assertTrue(sends.none { it.label == "bindin-single" })
        assertTrue(sends.any { it.label == "history" })
    }

    @Test
    fun clockTimeoutRetriesBoundedThenFails() {
        val session = newSession()
        authOk(session)
        // Attempts 2 and 3 resend the clock query (still CLOCK, no streaming).
        val retry1 = session.onStepTimeout()
        assertEquals(SibionicsGs1ProSession.State.CLOCK, session.currentState)
        assertTrue(retry1.any { it is SibionicsGs1ProSession.Action.Send && it.label == "clock-query" })
        val retry2 = session.onStepTimeout()
        assertTrue(retry2.any { it is SibionicsGs1ProSession.Action.Send && it.label == "clock-query" })
        // Exhaustion fails the session (manager reconnects with backoff)
        // instead of streaming forever without an activation anchor.
        val failed = session.onStepTimeout()
        assertTrue(failed.any { it is SibionicsGs1ProSession.Action.Failed })
    }

    @Test
    fun delayedClockReplyAdoptsAnchorWithoutActivating() {
        val session = newSession(sensCode = null)
        authOk(session)
        // Factory-new sensor without a sensitivity code: read-only attach,
        // streaming with no anchor yet.
        session.onNotification(clockReply(0))
        assertEquals(SibionicsGs1ProSession.State.STREAMING, session.currentState)
        assertEquals(0L, session.activationAnchorSec)
        // Delayed proper reply: anchor adopted, no activation sent.
        val actions = session.onNotification(clockReply(1_699_000_000))
        assertEquals(1_699_000_000L, session.activationAnchorSec)
        assertTrue(actions.none { it is SibionicsGs1ProSession.Action.Send && it.label == "bindin-single" })
    }

    @Test
    fun activationRejectedFails() {
        val session = newSession()
        authOk(session)
        session.onNotification(clockReply(0))
        val ack = p.frame(0x38, byteArrayOf(0, 2) + i32le(0) + byteArrayOf(0))
        val actions = session.onNotification(enc(ack))
        assertTrue(actions.filterIsInstance<SibionicsGs1ProSession.Action.Failed>().isNotEmpty())
    }

    @Test
    fun fragmentedPageReassemblyAndCursorAdvance() {
        val session = newSession(cursor = 99)
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // -> streaming, history sent

        val rec = ByteArray(16) { it.toByte() }
        val payload = byteArrayOf(2) + u16le(100) + rec + rec + u16le(7)
        val wire = enc(p.frame(0x39, payload))
        // Feed in three fragments; only the last completes the frame.
        val a1 = session.onNotification(wire.copyOfRange(0, 5))
        val a2 = session.onNotification(wire.copyOfRange(5, 20))
        assertTrue(a1.filterIsInstance<SibionicsGs1ProSession.Action.Page>().isEmpty())
        assertTrue(a2.filterIsInstance<SibionicsGs1ProSession.Action.Page>().isEmpty())
        val a3 = session.onNotification(wire.copyOfRange(20, wire.size))
        val pages = a3.filterIsInstance<SibionicsGs1ProSession.Action.Page>()
        assertEquals(1, pages.size)
        assertEquals(2, pages[0].records.size)
        assertEquals(100, pages[0].records[0].index)
        assertEquals(8, pages[0].records[0].reindex)

        // Split page (2 of 10 requested): no chain yet — the request is not
        // complete. Chaining per split page hammered the sensor in the
        // 2026-12-12 capture (88 records, 10 unique indexes, <1 s).
        assertEquals(null, sentHistoryFirst(a3))
        // The success ACK is accepted-only; it neither chains nor completes.
        val ack = session.onNotification(enc(p.frame(0x39, byteArrayOf(1, 0))))
        assertTrue(ack.filterIsInstance<SibionicsGs1ProSession.Action.Send>().isEmpty())
        // Completing page reaches the newest record (108): caught up, no chain.
        val done = session.onNotification(historyPage(start = 102, count = 7, trailer = 0))
        assertEquals(null, sentHistoryFirst(done))
        assertFalse(session.hasPendingHistory())
    }

    @Test
    fun delayedRegisteredAckAfterPlainRetryAdoptsRegistered() {
        val session = newSession()
        session.start()
        session.onStepTimeout() // PLAIN auth sent
        // The delayed REGISTERED ack arrives afterwards and must win: the clock
        // query goes out REGISTERED, not PLAIN.
        val actions = session.onNotification(enc(p.frame(0xE2, byteArrayOf(1, 0))))
        val clockSend = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>()
            .single { it.label == "clock-query" }
        val plain = p.decryptRegistered(clockSend.wire, iv)
        assertEquals(0xF0, plain[1].toInt() and 0xFF)
        assertEquals(3, plain[2].toInt() and 0xFF)
    }

    @Test
    fun plainAuthNegotiatesPlainBindIn() {
        val session = newSession()
        session.start()
        session.onStepTimeout()
        session.onNotification(p.frame(0xE2, byteArrayOf(1, 0))) // PLAIN ack
        val actions = session.onNotification(clockReplyPlainFactoryNew())
        val bindin = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>()
            .single { it.label == "bindin-single" }
        // Sent PLAIN: cmd byte readable without decryption.
        assertEquals(0x38, bindin.wire[1].toInt() and 0xFF)
        assertEquals(23, bindin.wire.size)
    }

    private fun clockReplyPlainFactoryNew(): ByteArray {
        val payload = byteArrayOf(3) + u16le(7) + i32le(0) +
            i32le(1_700_000_100) + i32le(1_699_999_000.toInt()) + u16le(42)
        return p.frame(0xF0, payload)
    }

    @Test
    fun historyAckRefusedCarriesTranslatedError() {
        val session = newSession()
        authOk(session)
        session.onNotification(clockReply(1_699_000_000))
        // result=0, arg=5 -> translated error 5 ("startIndex ahead" in vendor logs).
        val actions = session.onNotification(enc(p.frame(0x39, byteArrayOf(0, 5))))
        val refused = actions.filterIsInstance<SibionicsGs1ProSession.Action.HistoryRefused>()
        assertEquals(1, refused.size)
        assertEquals(5, refused[0].detail)
        assertTrue(actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().isEmpty())
    }

    @Test
    fun unansweredHistoryRequestIsRetriedAfterDelay() {
        var now = nowSec
        val session = SibionicsGs1ProSession(
            macProtocol, listOf("cn" to sessionKey), userIdBytes, sens, { now }, 0,
        )
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // streaming; history sent at start=0
        // Immediate stale check: still awaiting, no resend yet.
        assertTrue(session.requestNextPage().isEmpty())
        // After the retry delay the same cursor is re-asked.
        now += 31
        val retry = session.requestNextPage()
        assertEquals(1, retry.filterIsInstance<SibionicsGs1ProSession.Action.Send>().size)
    }

    private fun historyPage(start: Int, count: Int, trailer: Int): ByteArray {
        val rec = ByteArray(16) { it.toByte() }
        var payload = byteArrayOf(count.toByte()) + u16le(start)
        repeat(count) { payload += rec }
        payload += u16le(trailer)
        return enc(p.frame(0x39, payload))
    }

    private fun sentHistoryFirst(actions: List<SibionicsGs1ProSession.Action>): Int? {
        val send = actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>()
            .firstOrNull { it.label == "history" } ?: return null
        val plain = p.decryptRegistered(send.wire, iv)
        return plain[2].toInt() and 0xFF or ((plain[3].toInt() and 0xFF) shl 8)
    }

    @Test
    fun historyPagesChainUntilNewestRecord() {
        val session = newSession()
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // streaming; history at 0
        // Page 1: idx 0..1 of 60 known (reindex 59..58) -> incomplete, no chain.
        val a1 = session.onNotification(historyPage(start = 0, count = 2, trailer = 58))
        assertEquals(null, sentHistoryFirst(a1))
        // Page 2 jumps to the newest records (reindex 1..0), but the
        // contiguous watermark is still 1: chaining must go back to the
        // oldest gap (first=2), not stop at the newest record.
        val a2 = session.onNotification(historyPage(start = 58, count = 2, trailer = 0))
        assertEquals(2, sentHistoryFirst(a2))
    }

    @Test
    fun resumePollReasksLastIndexNeverAhead() {
        val session = newSession(cursor = 60)
        authOk(session)
        val actions = session.onNotification(clockReply(1_699_000_000))
        // First poll on resume re-asks index 60 (<= sensor end), not 61
        // which the sensor refuses with error 5 before the next minute lands.
        assertEquals(60, sentHistoryFirst(actions))
    }

    @Test
    fun historyError5IsTransientNotTerminal() {
        var now = nowSec
        val session = newSession(cursor = 60, now = { now })
        authOk(session)
        session.onNotification(clockReply(1_699_000_000))
        val actions = session.onNotification(enc(p.frame(0x39, byteArrayOf(0, 5))))
        val refused = actions.filterIsInstance<SibionicsGs1ProSession.Action.HistoryRefused>()
        assertEquals(1, refused.size)
        assertEquals(5, refused[0].detail)
        // Not terminal: after the poll delay a fresh request goes out.
        now += 31
        val poll = session.requestNextPage()
        assertEquals(60, sentHistoryFirst(poll))
    }

    @Test
    fun liveJumpLeavesPendingHistoryRecoverable() {
        var now = nowSec
        val session = newSession(cursor = 10, now = { now })
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // streaming; poll at 10
        // Unsolicited live page jumps to 60 while 11..59 are missing.
        val rec = ByteArray(16) { it.toByte() }
        val live = p.frame(0x32, byteArrayOf(1) + u16le(60) + rec + u16le(0))
        session.onNotification(enc(live))
        // Recovery is owed even though live pages keep arriving. The initial
        // poll is still outstanding, so the bounded retry fires after the
        // delay from watermark+1.
        assertTrue(session.hasPendingHistory())
        assertTrue(session.requestNextPage().isEmpty())
        now += 31
        assertEquals(11, sentHistoryFirst(session.requestNextPage()))
    }

    @Test
    fun caughtUpSensorReportsNoPendingHistory() {
        val session = newSession(cursor = 60)
        authOk(session)
        session.onNotification(clockReply(1_699_000_000))
        // History response carrying the newest record completes the request.
        session.onNotification(historyPage(start = 60, count = 1, trailer = 0))
        assertFalse(session.hasPendingHistory())
    }

    @Test
    fun lostHistoryPageAfterAckIsResentAfterDelay() {
        var now = nowSec
        val session = newSession(cursor = 10, now = { now })
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // streaming; history at 10
        // Success ACK arrives (awaitingReply clears) but the page never does.
        session.onNotification(enc(p.frame(0x39, byteArrayOf(1, 0))))
        // Immediate re-poll is suppressed by the retry delay...
        assertTrue(session.requestNextPage().isEmpty())
        // ...but after it, the same cursor is re-asked instead of stalling.
        now += 31
        assertEquals(10, sentHistoryFirst(session.requestNextPage()))
    }

    @Test
    fun lostHistoryPageClearedByLivePacketIsResentAfterDelay() {
        var now = nowSec
        val session = newSession(cursor = 10, now = { now })
        authOk(session)
        session.onNotification(clockReply(1_699_000_000))
        val rec = ByteArray(16) { it.toByte() }
        fun livePage(index: Int): ByteArray =
            enc(p.frame(0x32, byteArrayOf(1) + u16le(index) + rec + u16le(0)))
        // Live jump to 60: the initial request is still outstanding, so the
        // bounded retry (not an immediate poll) sends the gap request.
        session.onNotification(livePage(60))
        assertTrue(session.requestNextPage().isEmpty())
        now += 31
        assertEquals(11, sentHistoryFirst(session.requestNextPage()))
        // Its response is lost while more live packets arrive (they do not
        // clear the outstanding request): resend still waits for the delay.
        session.onNotification(livePage(61))
        assertTrue(session.requestNextPage().isEmpty())
        now += 31
        assertEquals(11, sentHistoryFirst(session.requestNextPage()))
    }

    @Test
    fun splitEightPlusTwoPagesChainOnceOnCompletion() {
        // Exact capture shape: one request (first=467) answered by split
        // pages of 8 + 2 records. No request may be sent after the first
        // split page; exactly one follows completion.
        val session = newSession(cursor = 466)
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // outstanding poll at 466
        // Sensor holds through 607: idx467 reindex 140 -> trailer 133.
        val a1 = session.onNotification(historyPage(start = 467, count = 8, trailer = 133))
        assertEquals(null, sentHistoryFirst(a1))
        val a2 = session.onNotification(historyPage(start = 475, count = 2, trailer = 133))
        assertEquals(477, sentHistoryFirst(a2))
        assertEquals(1, a2.filterIsInstance<SibionicsGs1ProSession.Action.Send>().size)
    }

    @Test
    fun overlappingPageWithoutProgressDoesNotChain() {
        // Sensor answers a request with records at/below the watermark
        // (overlap): completing without progress must not immediately
        // re-ask — bounded poll after the retry delay instead (the loop).
        var now = nowSec
        val session = newSession(cursor = 476, now = { now })
        authOk(session)
        session.onNotification(clockReply(1_699_000_000)) // outstanding poll at 476
        val a = session.onNotification(historyPage(start = 467, count = 10, trailer = 131))
        assertEquals(null, sentHistoryFirst(a))
        assertTrue(session.requestNextPage().isEmpty())
        now += 31
        assertEquals(477, sentHistoryFirst(session.requestNextPage()))
    }

    @Test
    fun recoveryReachesNewestIndexWithSplitPages() {
        // Simulated sensor holding 0..59, answering each request with
        // split pages (8 + rest). Recovery must terminate at the newest
        // index with a bounded request count (no storm, no stall).
        val session = newSession(cursor = 0)
        authOk(session)
        var actions = session.onNotification(clockReply(1_699_000_000))
        var requests = 0
        var guard = 0
        while (true) {
            val first = sentHistoryFirst(actions) ?: break
            requests++
            assertTrue("recovery storm: too many requests", ++guard <= 20)
            val end = minOf(first + 9, 59)
            val count = end - first + 1
            // ACK first (accepted), then split pages 8 + remainder.
            session.onNotification(enc(p.frame(0x39, byteArrayOf(1, 0))))
            val firstPageCount = minOf(8, count)
            actions = session.onNotification(
                historyPage(start = first, count = firstPageCount, trailer = 60 - first - firstPageCount),
            )
            if (count > firstPageCount) {
                actions = session.onNotification(
                    historyPage(
                        start = first + firstPageCount,
                        count = count - firstPageCount,
                        trailer = 60 - first - count,
                    ),
                )
            }
        }
        assertEquals(6, requests)
        assertFalse(session.hasPendingHistory())
    }

    @Test
    fun emptyPageEndsHistoryRetriesUntilPollDelay() {
        var now = nowSec
        val session = newSession(now = { now })
        authOk(session)
        session.onNotification(clockReply(1_699_000_000))
        val empty = p.frame(0x39, byteArrayOf(0) + u16le(0) + u16le(0))
        session.onNotification(enc(empty))
        // Ended: no immediate re-ask loop...
        assertTrue(session.requestNextPage().isEmpty())
        // ...but polling for new measurements resumes after the retry delay.
        now += 31
        assertEquals(
            1,
            session.requestNextPage().filterIsInstance<SibionicsGs1ProSession.Action.Send>().size,
        )
    }

    @Test
    fun activationSetupChangeDetection() {
        val sensA = byteArrayOf(0x34, 0x35, 0x38, 0x43)
        val sensB = byteArrayOf(0x31, 0x41, 0x32, 0x42)
        // Identical fields: no restart.
        assertTrue(
            !SibionicsGs1ProSession.activationSetupChanged(
                sensA, sensA.copyOf(), "SER1", "SER1", "42", "42",
            ),
        )
        // Sensitivity appearing (label scanned after BT-only setup): restart.
        assertTrue(
            SibionicsGs1ProSession.activationSetupChanged(
                null, sensA, "SER1", "SER1", "42", "42",
            ),
        )
        // Sensitivity value change: restart.
        assertTrue(
            SibionicsGs1ProSession.activationSetupChanged(
                sensA, sensB, "SER1", "SER1", "42", "42",
            ),
        )
        // Expected serial change: restart.
        assertTrue(
            SibionicsGs1ProSession.activationSetupChanged(
                sensA, sensA, null, "SER1", "42", "42",
            ),
        )
        // Binding identity change: restart.
        assertTrue(
            SibionicsGs1ProSession.activationSetupChanged(
                sensA, sensA, "SER1", "SER1", "42", "43",
            ),
        )
    }

    @Test
    fun garbageDuringAuthDoesNotAdvance() {
        val session = newSession()
        session.start()
        val actions = session.onNotification(byteArrayOf(1, 2, 3, 4, 5, 6, 7))
        assertTrue(actions.filterIsInstance<SibionicsGs1ProSession.Action.Send>().isEmpty())
        assertEquals(SibionicsGs1ProSession.State.AUTH, session.currentState)
    }
}
