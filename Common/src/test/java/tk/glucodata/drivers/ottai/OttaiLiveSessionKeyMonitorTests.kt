package tk.glucodata.drivers.ottai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OttaiLiveSessionKeyMonitorTests {

    private val minute = 60_000L
    private val t0 = 1_797_860_000_000L

    @Test
    fun fieldTraceWrongSessionKeySequenceIsHeldAndTriggersRecovery() {
        val monitor = OttaiLiveSessionKeyMonitor()
        // Normal streaming before the co-resident vendor app rotated the sensor's BLE session key.
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(300, t0))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(301, t0 + minute))

        // Exact dataNo values from the 2026-12-21 field trace (18:22:40..18:35:39).
        val traceDataNos = listOf(51842, 9483, 39054, 17466, 2376, 63118)
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT,
            monitor.observe(traceDataNos[0], t0 + 2 * minute),
        )
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT,
            monitor.observe(traceDataNos[1], t0 + 3 * minute),
        )
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.STALE_SESSION_KEY,
            monitor.observe(traceDataNos[2], t0 + 4 * minute),
        )

        // The same random jumps must never count as coherent ceiling drops.
        assertFalse(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(51841, 9482, live = true))
        assertFalse(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(9482, 39053, live = true))
        assertFalse(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(39053, 17465, live = true))
    }

    @Test
    fun aesEcbDecryptionUnderRotatedSessionKeyIsCaughtBeforeEmitting() {
        val oldKey = "0123456789abcdef0123456789abcdef"
        val rotatedKey = "fedcba9876543210fedcba9876543210"
        val monitor = OttaiLiveSessionKeyMonitor()

        fun nineByteNotify(dataNo: Int): ByteArray {
            val payload = ByteArray(32)
            payload[4] = (dataNo and 0xFF).toByte()
            payload[5] = ((dataNo ushr 8) and 0xFF).toByte()
            payload[6] = 0xFF.toByte()
            payload[7] = 0xFF.toByte()
            // 9-byte record: current=15391 (0x3C1F), voltage=0x47, temp=33.50 C (0x0D16)
            payload[8] = 0x1F; payload[9] = 0x3C
            payload[14] = 0x47; payload[15] = 0x16; payload[16] = 0x0D
            return payload
        }

        // First two minutes decrypt under oldKey cleanly: trimmed to 24 bytes, 1 record each.
        for (i in 0..1) {
            val cipher = OttaiCrypto.encryptPayload(nineByteNotify(300 + i), oldKey)!!
            val plain = OttaiCrypto.decryptPayload(cipher, oldKey)!!
            assertEquals(24, plain.size)
            val recs = OttaiParser.frameRecords(plain, "E1.2.3(V1.7.SH2542.1)", learned = 9)
            assertEquals(1, recs.size)
            val dataNo = OttaiParser.parseRecord(recs.last()).dataNo
            assertEquals(300 + i, dataNo)
            assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(dataNo, t0 + i * minute))
        }

        // Sensor rotates to rotatedKey while JugglucoNG still decrypts with oldKey.
        val verdicts = (0 until 3).map { step ->
            val cipher = OttaiCrypto.encryptPayload(nineByteNotify(302 + step), rotatedKey)!!
            val bogus = OttaiCrypto.decryptPayload(cipher, oldKey)!!
            // Wrong-key block 1 no longer ends in 8 zero bytes -> untrimmed 32 bytes, 2 records.
            assertEquals(32, bogus.size)
            val recs = OttaiParser.frameRecords(bogus, "E1.2.3(V1.7.SH2542.1)", learned = 9)
            assertEquals(2, recs.size)
            val bogusDataNo = OttaiParser.parseRecord(recs.last()).dataNo
            monitor.observe(bogusDataNo, t0 + (2 + step) * minute)
        }
        assertEquals(
            listOf(
                OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT,
                OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT,
                OttaiLiveSessionKeyMonitor.Verdict.STALE_SESSION_KEY,
            ),
            verdicts,
        )
    }

    @Test
    fun singleCorruptFrameDoesNotTriggerReconnectAndNextGoodFrameRecovers() {
        val monitor = OttaiLiveSessionKeyMonitor()
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(1600, t0))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT, monitor.observe(34044, t0 + minute))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(1602, t0 + 2 * minute))
    }

    @Test
    fun identicalPollReplayNeitherCorroboratesCorruptFrameNorTriggersStaleKey() {
        val monitor = OttaiLiveSessionKeyMonitor()
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(1600, t0))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT, monitor.observe(34044, t0 + minute))
        // Repeated live polls of the same corrupt buffer must stay held and not escalate.
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT, monitor.observe(34044, t0 + minute + 10_000L))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT, monitor.observe(34044, t0 + minute + 20_000L))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT, monitor.observe(34044, t0 + minute + 30_000L))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(1602, t0 + 2 * minute))
    }

    @Test
    fun genuineCounterResetIsCorroboratedOnNextMinute() {
        val monitor = OttaiLiveSessionKeyMonitor()
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(1600, t0))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT, monitor.observe(0, t0 + minute))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(1, t0 + 2 * minute))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(2, t0 + 3 * minute))
    }

    @Test
    fun multiDayOfflineGapAndClockStepsRemainCoherent() {
        val monitor = OttaiLiveSessionKeyMonitor()
        val fiveDaysMs = 5L * 24L * 60L * minute
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.COHERENT,
            monitor.observe(
                latestDataNo = 300 + 5 * 24 * 60,
                nowMs = t0 + fiveDaysMs,
                knownAcceptedDataNo = 300,
                knownAcceptedAtMs = t0,
            ),
        )
        // Backward 2-hour phone clock step while streaming: delta=+1 still coherent.
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.COHERENT,
            monitor.observe(
                latestDataNo = 300 + 5 * 24 * 60 + 1,
                nowMs = t0 + fiveDaysMs - 120 * minute,
            ),
        )
        // Live poll re-read (delta=0) and small out-of-order jitter (delta=-6) stay coherent.
        val current = 300 + 5 * 24 * 60 + 1
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(current, t0 + fiveDaysMs))
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(current - 6, t0 + fiveDaysMs + 1_000L))
    }

    @Test
    fun oldAnchorRejectsArbitraryCounterInsideElapsedGap() {
        val monitor = OttaiLiveSessionKeyMonitor()
        val fiveDaysMs = 5L * 24L * 60L * minute
        // After 5 days (~7200 minutes), a wrong-key counter of 4000 is far from both the
        // old anchor (300) and the elapsed-time expectation (~7500) and must be held.
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT,
            monitor.observe(
                latestDataNo = 4000,
                nowMs = t0 + fiveDaysMs,
                knownAcceptedDataNo = 300,
                knownAcceptedAtMs = t0,
            ),
        )
        // A huge elapsed gap (> 65535 minutes) must not widen the window to accept arbitrary values.
        val sixtyDaysMs = 60L * 24L * 60L * minute
        assertEquals(
            OttaiLiveSessionKeyMonitor.Verdict.INCOHERENT,
            monitor.observe(
                latestDataNo = 50000,
                nowMs = t0 + sixtyDaysMs,
                knownAcceptedDataNo = 300,
                knownAcceptedAtMs = t0,
            ),
        )
    }

    @Test
    fun coherentCeilingDropsStillAllowDistrustingStaleActiveTimeBound() {
        assertTrue(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(-1, 15000, live = true))
        assertTrue(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(15000, 15001, live = true))
        assertTrue(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(15001, 15002, live = true))
        assertTrue(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(15000, 15018, live = false))
        assertTrue(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(15018, 15000, live = false))
        assertFalse(OttaiLiveSessionKeyMonitor.isCoherentCeilingDrop(15000, 51841, live = false))
    }

    @Test
    fun staleKeyReconnectBackoffIsBoundedAndResetClearsSessionState() {
        assertEquals(2_000L, OttaiLiveSessionKeyMonitor.staleKeyReconnectDelayMs(1))
        assertEquals(30_000L, OttaiLiveSessionKeyMonitor.staleKeyReconnectDelayMs(2))
        assertEquals(120_000L, OttaiLiveSessionKeyMonitor.staleKeyReconnectDelayMs(3))
        assertEquals(300_000L, OttaiLiveSessionKeyMonitor.staleKeyReconnectDelayMs(4))
        assertEquals(300_000L, OttaiLiveSessionKeyMonitor.staleKeyReconnectDelayMs(10))
        assertEquals(0L, OttaiLiveSessionKeyMonitor.remainingBackoffMs(0L, 1_000L))
        assertEquals(115_000L, OttaiLiveSessionKeyMonitor.remainingBackoffMs(125_000L, 10_000L))
        assertEquals(0L, OttaiLiveSessionKeyMonitor.remainingBackoffMs(125_000L, 125_000L))
        assertEquals(0L, OttaiLiveSessionKeyMonitor.remainingBackoffMs(125_000L, 130_000L))

        val monitor = OttaiLiveSessionKeyMonitor()
        monitor.observe(300, t0)
        monitor.observe(51842, t0 + minute)
        monitor.observe(9483, t0 + 2 * minute)
        monitor.resetForNewSession()
        // Fresh session after re-auth accepts the real stream immediately.
        assertEquals(OttaiLiveSessionKeyMonitor.Verdict.COHERENT, monitor.observe(304, t0 + 3 * minute))
    }
}
