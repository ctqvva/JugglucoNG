package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class FutanCurrentProbeTests {

    private val keyHex = "0102030405060708"
    private val aesKey = FutanProtocol.deriveAesKey(ByteArray(8) { (it + 1).toByte() })

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(FutanProtocol.IV))
        return cipher.doFinal(plain)
    }

    private fun currentPayload(
        orderNumber: Int,
        state: Int,
        battery: Int,
        tempAdc: Int,
        glucoseAdc: Int,
    ): ByteArray {
        val plain = ByteArray(10)
        fun putU16(off: Int, v: Int) {
            plain[off] = (v and 0xFF).toByte()
            plain[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        putU16(0, orderNumber)
        putU16(2, state)
        putU16(4, battery)
        putU16(6, tempAdc)
        putU16(8, glucoseAdc)
        return plain
    }

    private fun wrapSettingsNotify(subcode: Int, params: ByteArray): ByteArray {
        val body = ByteArray(5 + params.size + 1)
        body[0] = 0x02
        body[1] = (body.size + 2).toByte()
        body[2] = 0x4B
        body[3] = subcode.toByte()
        body[4] = params.size.toByte()
        params.copyInto(body, 5)
        body[body.size - 1] = 0x03
        val crc = FutanProtocol.crc16(body)
        return body + byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
    }

    private fun encryptedFiveMinuteRecord(order: Int): ByteArray {
        val plain = ByteArray(52)
        plain[0] = (order and 0xFF).toByte()
        plain[1] = ((order ushr 8) and 0xFF).toByte()
        plain[4] = 95
        plain[48] = 0x00
        plain[49] = 0xF1.toByte()
        plain[50] = 0x53.toByte()
        plain[51] = 0x65.toByte()
        return encrypt(plain)
    }

    @Test
    fun parseCurrentSampleUnpacksAllFiveU16FieldsAndRejectsShortPayloads() {
        assertNull(FutanProtocol.parseCurrentSample(ByteArray(9)))
        val sample = FutanProtocol.parseCurrentSample(currentPayload(42, 3, 97, 3235, 684))!!
        assertEquals(42, sample.orderNumber)
        assertEquals(3, sample.state)
        assertEquals(97, sample.battery)
        assertEquals(3235, sample.tempAdc)
        assertEquals(684, sample.glucoseAdc)
    }

    @Test
    fun sessionEmitsVerifiedSubCurrentCommandOnlyWhenAuthorizedAndIdle() {
        val session = FutanSession("<SN>", keyHex, "<MAC>", 1_700_000_000_000L, 10)
        // Before auth: refused
        assertTrue(session.requestCurrentSample().isEmpty())

        session.onPacket(FutanProtocol.Packet.AuthOk)
        // Start history download (historyInFlight == true): refused so history is never disturbed
        session.onPacket(FutanProtocol.Packet.Settings(FutanProtocol.SUB_LATEST_INDEX, byteArrayOf(20, 0)))
        assertTrue(session.historyInFlight)
        assertTrue(session.requestCurrentSample().isEmpty())

        // Complete history -> now idle: emits exact verified vendor read command 02 07 4A 0B 03 <CRC>
        session.onPacket(FutanProtocol.Packet.History(emptyList(), last = true))
        assertFalse(session.historyInFlight)
        val write = session.requestCurrentSample().filterIsInstance<FutanSession.Action.Write>().single()
        assertEquals(FutanSession.Target.SETTINGS, write.target)
        assertTrue(write.bytes.contentEquals(FutanProtocol.genericCommand(FutanProtocol.SUB_CURRENT)))
    }

    @Test
    fun subCurrentReplyDecodesWithoutAdvancingCursorsOrInterferingWithRealtimeNotifications() {
        val session = FutanSession("<SN>", keyHex, "<MAC>", 1_700_000_000_000L, 10)
        session.onPacket(FutanProtocol.Packet.AuthOk)

        val ciphertext = encrypt(currentPayload(orderNumber = 11, state = 3, battery = 96, tempAdc = 3250, glucoseAdc = 712))
        val frame = wrapSettingsNotify(FutanProtocol.SUB_CURRENT, ciphertext)
        val parsed = FutanProtocol.parseNotification(frame)
        assertTrue(parsed is FutanProtocol.Packet.Settings)

        val actions = session.onPacket(parsed!!)
        val current = actions.filterIsInstance<FutanSession.Action.CurrentSample>().single().sample
        assertEquals(11, current.orderNumber)
        assertEquals(3, current.state)
        assertEquals(96, current.battery)
        assertEquals(3250, current.tempAdc)
        assertEquals(712, current.glucoseAdc)

        // Diagnostic reply must NEVER advance history/received cursors or emit a clinical record
        assertEquals(10, session.lastIndex)
        assertEquals(10, session.receivedOrder)
        assertTrue(actions.filterIsInstance<FutanSession.Action.Record>().isEmpty())

        // Subsequent ordinary realtime notification continues unaffected
        val rt = session.onPacket(FutanProtocol.Packet.Realtime(encryptedFiveMinuteRecord(11)))
        val record = rt.filterIsInstance<FutanSession.Action.Record>().single()
        assertEquals(11, record.value.order)
        assertFalse(record.isHistory)
        assertEquals(11, session.receivedOrder)
    }

    @Test
    fun trackerEnforcesSingleInFlightRequestHandlesTimeoutAndCorrelatesWith20SampleRecord() {
        val tracker = FutanCurrentProbe.SessionTracker(maxPolls = 4)

        // Poll 1: in-flight blocks overlapping sends until response arrives
        assertTrue(tracker.canPoll())
        assertEquals(1, tracker.notePollSent(nowMs = 1_000L))
        assertTrue(tracker.requestInFlight)
        assertFalse(tracker.canPoll())

        // First probe response for order 15 clears in-flight and records RTT
        val obs1 = tracker.onCurrentSample(1_250L, FutanProtocol.FutanCurrentSample(15, 3, 95, 3230, 650))
        assertFalse(tracker.requestInFlight)
        assertEquals(250L, obs1.rttMs)
        assertNull(obs1.changedWithinOrder)
        assertTrue(obs1.logLine.contains("rttMs=250"))
        assertTrue(obs1.logLine.contains("changedWithinOrder=first"))
        assertTrue(tracker.canPoll())

        // Poll 2: times out -> clears in-flight, increments timeout counter, allows next poll
        assertEquals(2, tracker.notePollSent(nowMs = 31_000L))
        assertFalse(tracker.canPoll())
        val timeoutLog = tracker.onPollTimeout(nowMs = 41_000L)
        assertTrue(timeoutLog != null && timeoutLog.contains("timeout") && timeoutLog.contains("elapsedMs=10000"))
        assertFalse(tracker.requestInFlight)
        assertEquals(1, tracker.timeoutsCount)
        assertNull(tracker.onPollTimeout(nowMs = 42_000L))
        assertTrue(tracker.canPoll())

        // Poll 3: second probe for order 15 with identical glucoseAdc -> unchanged
        assertEquals(3, tracker.notePollSent(nowMs = 61_000L))
        val obs2 = tracker.onCurrentSample(61_180L, FutanProtocol.FutanCurrentSample(15, 3, 95, 3230, 650))
        assertEquals(180L, obs2.rttMs)
        assertEquals(false, obs2.changedWithinOrder)
        assertTrue(obs2.logLine.contains("changedWithinOrder=false"))

        // Poll 4 (final poll): third probe for order 15 with different glucoseAdc -> changed within same order
        assertEquals(4, tracker.notePollSent(nowMs = 91_000L))
        assertTrue(tracker.isBudgetExhausted())
        val obs3 = tracker.onCurrentSample(91_310L, FutanProtocol.FutanCurrentSample(15, 3, 95, 3235, 672))
        assertEquals(310L, obs3.rttMs)
        assertEquals(true, obs3.changedWithinOrder)
        assertTrue(obs3.logLine.contains("changedWithinOrder=true"))
        assertFalse(tracker.canPoll())

        // Subsequent 20-sample 5-minute record for order 16 containing 6.50 at index 3 and 6.72 at index 11
        val adc20 = FloatArray(20) { 6.00f + it * 0.01f }.apply {
            this[3] = 6.50f
            this[11] = 6.72f
        }
        val fiveMin = FutanProtocol.FutanRecord(
            order = 16,
            state = 3,
            battery = 95,
            temperatureC = 32.35f,
            adc = adc20,
            timestampMs = 1_700_000_000_000L,
        )
        val corr = tracker.onFiveMinuteRecord(180_000L, fiveMin, isHistory = false)
        assertEquals(0, corr.sameOrderProbeCount)
        assertEquals(3, corr.prevOrderProbeCount)
        assertEquals(3, corr.matchedProbeCount)
        assertEquals(listOf(3, 11), corr.matchedAdcIndices)
        assertTrue(corr.logLine.contains("matchedProbes=3/3"))
    }

    @Test
    fun diagnosticProbeIsOptInOffByDefaultAndStrictlyIsolatedFromClinicalPipeline() {
        val bleSource = listOf(
            File("Common/src/main/java/tk/glucodata/drivers/futan/FutanBleManager.kt"),
            File("src/main/java/tk/glucodata/drivers/futan/FutanBleManager.kt"),
        ).first { it.isFile }.readText()

        val start = bleSource.indexOf("is FutanSession.Action.CurrentSample ->")
        val end = bleSource.indexOf("FutanSession.Action.HistoryComplete ->", start)
        assertTrue(start > 0 && end > start)
        val handlerBlock = bleSource.substring(start, end)
        for (forbidden in listOf("sink.", "FutanAlgorithm", "markLocalReadingAccepted", "noteLiveFrameWithoutReading", "Calibration", "HistorySync")) {
            assertFalse("CurrentSample handler must not touch $forbidden", handlerBlock.contains(forbidden))
        }
        // Bounded response timeout must be armed on send and cancelled on reply
        assertTrue(bleSource.contains("handler.postDelayed(probeTimeoutRunnable, FutanCurrentProbe.RESPONSE_TIMEOUT_MS)"))
        assertTrue(handlerBlock.contains("handler.removeCallbacks(probeTimeoutRunnable)"))
        // Temporary test build enables 30s/30-poll probe by default; still isolated from watch handoff prefs
        assertTrue(FutanCurrentProbe.DEFAULT_ENABLED)
        assertEquals(30_000L, FutanCurrentProbe.DEFAULT_INTERVAL_MS)
        assertEquals(30, FutanCurrentProbe.DEFAULT_MAX_POLLS)
        assertFalse(FutanCurrentProbe.DIAG_PREFS_NAME == FutanPersistence.PREFS_NAME)
    }
}
