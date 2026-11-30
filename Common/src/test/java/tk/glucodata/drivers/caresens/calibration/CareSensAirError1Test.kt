package tk.glucodata.drivers.caresens.calibration

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class CareSensAirError1Test {
    private val parameters = CareSensAirFactoryParameters(slope100 = 5.0f, vref = 1.5f, eapp = 0.1f)

    private fun adcForCurrent(currentNa: Double): Int =
        ((currentNa / 100.0 + parameters.eapp.toDouble()) * 40950.0 / parameters.vref.toDouble()).roundToInt()

    private fun flatRecord(seq: Int, currentNa: Double, timeSeconds: Long = 1_700_000_000L + seq * 300L) =
        CareSensAirCalibration.Record(seq, timeSeconds, IntArray(CareSensAirCalibration.SAMPLES) { adcForCurrent(currentNa) }, 35.0)

    private fun noisyRecord(seq: Int, baseNa: Double, amplitudeNa: Double, timeSeconds: Long = 1_700_000_000L + seq * 300L): CareSensAirCalibration.Record {
        val adc = IntArray(CareSensAirCalibration.SAMPLES) { k ->
            val delta = if (k % 2 == 0) amplitudeNa else -amplitudeNa
            adcForCurrent(baseNa + delta)
        }
        return CareSensAirCalibration.Record(seq, timeSeconds, adc, 35.0)
    }

    private fun priorSequences(seq: Int) = IntArray(48) { seq - 48 + it }

    @Test
    fun randomNoiseTempBreakFiresOnFourSlotsAndFeedsDataType4AndTrend() {
        val engine = CareSensAirCalibration(parameters)
        // Warm up past seq 24 so Part B and trend are active.
        var last = engine.process(flatRecord(1, 10.0))
        for (seq in 2..30) last = engine.process(flatRecord(seq, 10.0 + seq * 0.02))
        assertEquals(0, last.dataType)
        assertTrue("expected active trend before noise break", last.trend != CareSensAirCalibration.NO_TREND)

        // Inject 3 noisy records (SSE > 2.0): rntb must still be false.
        for (seq in 31..33) {
            val r = engine.process(noisyRecord(seq, 10.6, 2.2))
            assertFalse("seq $seq should not trigger rntb yet", engine.state.error1.randomNoiseTempBreak)
            assertEquals(0, r.dataType)
            assertEquals(0, r.errorCode and CareSensAirCalibration.ERROR_NOISE)
        }
        // 4th consecutive noisy record: rntb triggers dataType 4 and withholds trend, without error 1.
        val fourth = engine.process(noisyRecord(34, 10.6, 2.2))
        assertTrue(engine.state.error1.randomNoiseTempBreak)
        assertEquals(CareSensAirCalibration.DATA_TYPE_LOW_SIGNAL, fourth.dataType)
        assertEquals(CareSensAirCalibration.NO_TREND, fourth.trend, 0.0)
        assertEquals(0, fourth.errorCode and CareSensAirCalibration.ERROR_NOISE)

        // Return to quiet records: dataType returns to 0, trend stays withheld for 6 more records (7 total).
        for (seq in 35..40) {
            val r = engine.process(flatRecord(seq, 10.6 + (seq - 34) * 0.05))
            assertFalse(engine.state.error1.randomNoiseTempBreak)
            assertEquals(0, r.dataType)
            assertEquals(CareSensAirCalibration.NO_TREND, r.trend, 0.0)
        }
        val resumed = engine.process(flatRecord(41, 11.0))
        assertEquals(0, resumed.dataType)
        assertTrue("trend should resume after 7-record window", resumed.trend != CareSensAirCalibration.NO_TREND)
    }

    @Test
    fun partBAdaptiveThresholdsBranchAAndStrictComparisons() {
        val e1 = CareSensAirError1()
        val minute = DoubleArray(5) { 10.0 }
        val blended = DoubleArray(30) { 10.0 }
        val times = LongArray(30) { 1_700_000_000L + 10L * it }
        val currents = DoubleArray(30) { 10.0 }

        // Check Branch A step thresholds (0.05 -> 43/40, 0.1 -> 40/37, 0.5 -> 37/34) and strict >.
        val cases = listOf(0.05 to 40, 0.1 to 37, 0.5 to 34)
        for ((boundary, countAtBoundary) in cases) {
            e1.resultPrev = false
            e1.isFirst0 = true
            e1.isFirst1 = true
            e1.isFirst2 = false
            e1.n = 10
            e1.prevLast1MinCurr = 10.0
            e1.prevTranInA5Min = 10.0
            e1.sse4h.fill(0.0)
            // After shift100, slots [100-48..98] hold old [100-47..99]; slot 99 gets sse=0.0.
            for (k in CareSensAirError1.HISTORY_100 - countAtBoundary until CareSensAirError1.HISTORY_100) {
                e1.sse4h[k] = boundary + 0.5
            }
            e1.thSse = boundary - 1e-6
            e1.update(currents, minute, blended, times, 10.0, 50, 50, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(50))
            assertFalse("below $boundary needs more than $countAtBoundary slots", e1.resultPartB)

            // Restore slots and test exact boundary.
            e1.sse4h.fill(0.0)
            for (k in CareSensAirError1.HISTORY_100 - countAtBoundary until CareSensAirError1.HISTORY_100) {
                e1.sse4h[k] = boundary + 0.5
            }
            e1.thSse = boundary
            e1.update(currents, minute, blended, times, 10.0, 51, 51, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(51))
            assertTrue("at $boundary, $countAtBoundary slots must trigger Branch A", e1.resultPartB)
        }

        // Strict > check: sse == thSse does not count.
        e1.resultPrev = false
        e1.sse4h.fill(0.0)
        for (k in CareSensAirError1.HISTORY_100 - 45 until CareSensAirError1.HISTORY_100) e1.sse4h[k] = 0.08
        e1.thSse = 0.08
        e1.update(currents, minute, blended, times, 10.0, 52, 52, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(52))
        assertFalse("sse == thSse must not trigger Branch A", e1.resultPartB)
    }

    @Test
    fun partBBranchBContactBadExclusionAndLatchLifecycle() {
        val e1 = CareSensAirError1()
        val minute = DoubleArray(5) { 10.0 }
        val blended = DoubleArray(30) { 10.0 }
        val times = LongArray(30) { 1_700_000_000L + 10L * it }
        e1.prevLast1MinCurr = 10.0
        e1.prevTranInA5Min = 10.0
        e1.thSse = 100.0 // disable Branch A
        e1.isFirst0 = true
        e1.isFirst1 = true

        // 11 prior severe slots + 1 contact-bad severe record => 11 non-contact-bad (< 12) => no trigger.
        e1.sse4h.fill(0.0)
        e1.contactBad1h.fill(false)
        for (k in CareSensAirError1.HISTORY_100 - 11 until CareSensAirError1.HISTORY_100) e1.sse4h[k] = 4.0
        // Single steep drop at sample 1 (currents[1] - minute[0] = -10.0 < -0.5), flat afterward => contactBad = true.
        val contactBadCurrents = DoubleArray(30) { if (it == 0) 10.0 else 0.0 }
        e1.update(contactBadCurrents, minute, blended, times, 10.0, 60, 60, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(60))
        assertTrue("expected err1_is_contact_bad == true", e1.contactBad1h[CareSensAirError1.HISTORY_100 - 1])
        assertFalse("contact-bad record must not count toward Branch B", e1.resultPartB)

        // 11 prior severe slots + 1 non-contact-bad severe record => 12 => triggers and latches.
        e1.sse4h.fill(0.0)
        e1.contactBad1h.fill(false)
        for (k in CareSensAirError1.HISTORY_100 - 11 until CareSensAirError1.HISTORY_100) e1.sse4h[k] = 4.0
        val severeNoise = DoubleArray(30) { if (it % 2 == 0) 13.0 else 7.0 }
        e1.update(severeNoise, minute, blended, times, 10.0, 61, 61, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(61))
        assertFalse(e1.contactBad1h[CareSensAirError1.HISTORY_100 - 1])
        assertTrue("12 severe non-contact-bad slots must trigger Branch B", e1.resultPartB)
        assertTrue(e1.resultPrev)

        // Quiet consecutive record stays latched via resultPrev.
        val quiet = DoubleArray(30) { 10.0 }
        e1.update(quiet, minute, blended, times, 10.0, 62, 62, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(62))
        assertTrue("Part B latch must hold on consecutive record", e1.resultPartB)

        // Sequence gap clears resultPrev and emits false.
        e1.update(quiet, minute, blended, times, 10.0, 64, 63, consecutive = false, slope100 = 5.0f, priorSequences = priorSequences(64))
        assertFalse("sequence gap must clear Part B latch", e1.resultPartB)
        assertFalse(e1.resultPrev)
    }

    @Test
    fun tdDetectorCountsTriosLatchesOnFiveAndRespectsGate() {
        val e1 = CareSensAirError1()
        // Populate 36 consecutive sequences and a clean 180-minute window with 5 sharp deep trios (each 10 min wide).
        val t0 = 1_700_000_000L
        for (k in 0 until CareSensAirError1.TD_RANGE) e1.accuSeq[k] = 900 + k
        for (i in 0 until CareSensAirError1.WINDOW_180) {
            e1.time1Min[i] = t0 + i * 60L
            e1.sg1Min[i] = 10.0
            e1.inA1Min[i] = 10.0
        }
        // Build 5 well-separated deep V-shaped trios (peaks at 20, 45, 70, 95, 120, 145; valleys 5 min after each).
        val starts = intArrayOf(20, 45, 70, 95, 120)
        for (s in starts) {
            // Peak at s (20.0), valley at s+5 (5.0), peak at s+10 (20.0) — drops 15.0 >> 0.2 * 5.0 = 1.0.
            for (d in 0..5) e1.inA1Min[s + d] = 20.0 - 3.0 * d
            for (d in 1..5) e1.inA1Min[s + 5 + d] = 5.0 + 3.0 * d
        }
        // Shift right by 5 so update()'s left-shift by 5 puts the 5 trios at indices 15..125.
        val savedInA = e1.inA1Min.copyOf()
        val savedTime = e1.time1Min.copyOf()
        for (i in 5 until CareSensAirError1.WINDOW_180) {
            e1.inA1Min[i] = savedInA[i - 5]
            e1.time1Min[i] = savedTime[i - 5]
        }
        val minute = DoubleArray(5) { 10.0 }
        val blended = DoubleArray(30) { 10.0 }
        val currents = DoubleArray(30) { 10.0 }
        val tNew = t0 + 175L * 60L
        val sampleTime = LongArray(30) { tNew - 50L + 10L * it }
        e1.prevLast1MinCurr = 10.0
        e1.prevTranInA5Min = 10.0
        e1.thSse = 100.0
        e1.isFirst0 = true

        e1.update(currents, minute, blended, sampleTime, 10.0, 936, acceptedCount = 900, consecutive = true, slope100 = 5.0f, priorSequences = priorSequences(936))
        assertTrue("5 deep trios must latch TD anyCond", e1.tdAnyCond)
        assertTrue("TD must emit error 1", e1.resultTd)
        assertTrue(e1.activeError)
        assertFalse("TD must not set Part B resultPrev", e1.resultPrev)

        // Closing the TD gate via a sequence gap suppresses resultTd on that record while keeping tdAnyCond latched.
        val sampleTimeGap = LongArray(30) { tNew + 600L - 50L + 10L * it }
        e1.update(currents, minute, blended, sampleTimeGap, 10.0, 938, acceptedCount = 901, consecutive = false, slope100 = 5.0f, priorSequences = priorSequences(938))
        assertFalse("closed TD gate must emit resultTd == false", e1.resultTd)
        assertTrue("tdAnyCond must remain latched across closed gate", e1.tdAnyCond)
    }

    @Test
    fun versionSevenRestoresCleanlyAndCurrentFormatRoundTripsError1State() {
        val state = CareSensAirCalibrationState().apply {
            count = 950
            previousSequence = 950
            error1.thSse1 = 0.04
            error1.thSse2 = 0.03
            error1.thSse = 0.03
            error1.thDiff1 = 1.2
            error1.thDiff2 = 0.9
            error1.thDiff = 0.9
            error1.n = 144
            error1.isFirst0 = true
            error1.isFirst1 = true
            error1.isFirst2 = false
            error1.prevLast1MinCurr = 7.5
            error1.prevTranInA5Min = 7.4
            error1.contactBad1h[99] = true
            error1.sse4h[99] = 1.25
            error1.diffPrev[99] = -0.35
            error1.sg1Min[179] = 8.1
            error1.time1Min[179] = 1_710_000_000L
            error1.inA1Min[179] = 8.2
            error1.resultPrev = true
            error1.tdPastRange[35] = true
            error1.tdSumCond = 1
            error1.tdAnyCond = true
            error1.accuSeq[35] = 950
        }

        val currentBytes = state.toBytes()
        val roundTripped = CareSensAirCalibrationState.fromBytes(currentBytes)
        assertNotNull(roundTripped)
        assertArrayEquals(currentBytes, roundTripped!!.toBytes())
        assertEquals(0.03, roundTripped.error1.thSse, 0.0)
        assertEquals(144, roundTripped.error1.n)
        assertTrue(roundTripped.error1.resultPrev)
        assertTrue(roundTripped.error1.tdAnyCond)
        assertEquals(950, roundTripped.error1.accuSeq[35])

        // Strip all extensions since version 7 to exercise its old layout.
        val v7Bytes = currentBytes.copyOf(
            currentBytes.size - CareSensAirError1.SERIALIZED_BYTES -
                CareSensAirRelativeCurrentLoss.EXTENDED_BYTES - CareSensAirError2.SERIALIZED_BYTES -
                CareSensAirError16.MODE_SERIALIZED_BYTES,
        )
        ByteBuffer.wrap(v7Bytes).putInt(7)
        val restoredV7 = CareSensAirCalibrationState.fromBytes(v7Bytes)
        assertNotNull(restoredV7)
        assertEquals(950, restoredV7!!.count)
        assertTrue(restoredV7.error1.thSse.isNaN())
        assertEquals(0, restoredV7.error1.n)
        assertFalse(restoredV7.error1.resultPrev)
        assertFalse(restoredV7.error1.tdAnyCond)
    }
}
