/*
 * This file is part of JugglucoNG.
 *
 * JugglucoNG is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 */

package tk.glucodata.drivers.caresens.calibration

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CareSensAirError2Test {
    private val defaultParams = CareSensAirFactoryParameters(3.5226f, 1.49594f, 0.10067f)

    private fun adcForCurrent(currentNa: Double, params: CareSensAirFactoryParameters = defaultParams): IntArray {
        val count = ((currentNa / 100.0 + params.eapp.toDouble()) * 40950.0 / params.vref.toDouble()).roundToInt()
            .coerceIn(0, 65535)
        return IntArray(CareSensAirCalibration.SAMPLES) { count }
    }

    private fun contactRejectionAdc(): IntArray = IntArray(CareSensAirCalibration.SAMPLES) { if (it == 0) 30000 else 5000 }

    private fun delayState(active: Boolean = false) = CareSensAirError2().apply {
        delayRocPrev.fill(10000.0)
        delaySlopePrev.fill(10000.0)
        delayGluPrev.fill(100.0)
        delayFlagPrev[574] = if (active) 1 else 0
        for (i in timeHistory.indices) timeHistory[i] = 1709726400L + 300L * i
    }

    private fun delayStep(detector: CareSensAirError2): Boolean = detector.update(
        sequence = 600, timeSeconds = 1709726400L + 1800L,
        current5Min = 5.0, glucose = 500.0, acceptedCount = 600,
        consecutive = true, slope100 = defaultParams.slope100,
    )

    @Test
    fun delayOnsetNeedsEitherRateConditionAndGlucoseCondition() {
        for (roc in listOf(false, true)) for (slope in listOf(false, true)) {
            for (glucose in listOf(false, true)) for (oldestNaN in listOf(false, true)) {
                val d = delayState().apply {
                    delayPreCondiPrev[0] = roc
                    delayPreCondiPrev[1] = slope
                    delayPreCondiPrev[2] = true
                    if (!glucose) delayGluPrev.fill(10000.0, 0, 564)
                    if (oldestNaN) delayGluPrev[0] = Double.NaN
                }
                val expected = (roc || slope) && glucose
                assertEquals("roc=$roc slope=$slope glucose=$glucose oldestNaN=$oldestNaN", expected, delayStep(d))
                if (expected) assertEquals(500.0, d.delayRevisedValue, 0.0)
            }
        }
    }

    @Test
    fun delayReleaseChecksOldestGlucoseBeforeRotationOnlyForAnActiveEpisode() {
        for (slot in listOf(0, 1, 569, 570, 574)) {
            val d = delayState(active = true).apply {
                delayPreCondiPrev.fill(true)
                delayGluPrev[slot] = Double.NaN
            }
            // One missing recent glucose still leaves >=4 points for a finite positive slope.
            assertEquals("NaN in glucose slot $slot", slot != 0, delayStep(d))
        }
        for (oldest in listOf(-1.0, 0.0, 1.0, 49.0, 50.0)) {
            val d = delayState(active = true).apply {
                delayPreCondiPrev.fill(true)
                delayGluPrev[0] = oldest
            }
            assertTrue("finite oldest glucose $oldest must not release", delayStep(d))
        }
    }

    @Test
    fun serializedByteCountMatchesConstant() {
        val bytes = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { CareSensAirError2().write(it) }
        }.toByteArray()
        assertEquals(CareSensAirError2.SERIALIZED_BYTES, bytes.size)
    }

    @Test
    fun condition1FiresBeforeSeq289AndRespectsSlope100CurrentLimit() {
        val params = CareSensAirFactoryParameters(5.0f, 1.49594f, 0.10067f)
        // Condition 1 requires current >= 10*slope100 + 2 = 52.0 nA and rounded glucose >= 1400.
        // At 50 nA, glucose is ~1045 < 1400 and current < 52 -> does not fire.
        // At 70 nA, current >= 52 and glucose ~1465 >= 1400 -> fires on 6th consecutive record (seq 6).
        val low = CareSensAirCalibration(params)
        for (s in 1..20) {
            val r = low.process(CareSensAirCalibration.Record(s, 1709726400L + 300L * s, adcForCurrent(50.0, params), 34.0))
            assertEquals(0, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
        }
        val high = CareSensAirCalibration(params)
        for (s in 1..10) {
            val r = high.process(CareSensAirCalibration.Record(s, 1709726400L + 300L * s, adcForCurrent(70.0, params), 34.0))
            val expected = if (s >= 6) CareSensAirCalibration.ERROR_HIGH else 0
            assertEquals("seq $s", expected, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
            assertEquals("cond1 at seq $s", s >= 6, high.state.error2.condition1)
        }
    }

    @Test
    fun condition0FiresFromSeq289LatchesIntoRecoveryAndClearsOnGapOrNormalRejection() {
        val engine = CareSensAirCalibration(defaultParams)
        val baseTime = 1709726400L
        // Normal baseline through seq 350 (~5 nA -> ~135 mg/dL, cummax ~5 nA).
        for (s in 1..350) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
            assertEquals(0, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
        }
        // High plateau at 32 nA (> 2*5 nA and R >= 800 from the first record, < 37.226 so cond1 stays off).
        var firstBit2 = -1
        for (s in 351..375) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(32.0), 34.0))
            assertFalse("cond1 must stay clear at 32 nA", engine.state.error2.condition1)
            if (r.errorCode and CareSensAirCalibration.ERROR_HIGH != 0 && firstBit2 < 0) {
                firstBit2 = s
                assertTrue(engine.state.error2.condition0)
            }
        }
        assertEquals(362, firstBit2) // 12th record of plateau

        // Recovery back to 5 nA: latch persists even though glucose is normal (~135 mg/dL).
        for (s in 376..390) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
            assertEquals("latched at seq $s", CareSensAirCalibration.ERROR_HIGH, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
            assertFalse(engine.state.error2.condition0)
        }

        // Contact rejection at seq 391 emits 0 and leaves internal latch state untouched.
        val rej = engine.process(CareSensAirCalibration.Record(391, baseTime + 300L * 391, contactRejectionAdc(), 34.0))
        assertEquals(2, rej.dataType)
        assertEquals(0, rej.errorCode and CareSensAirCalibration.ERROR_HIGH)
        assertTrue(engine.state.error2.latched)

        // Next normal sequence (392) is non-consecutive to last accepted (390) -> clears latch.
        val afterRej = engine.process(CareSensAirCalibration.Record(392, baseTime + 300L * 392, adcForCurrent(5.0), 34.0))
        assertEquals(0, afterRej.errorCode and CareSensAirCalibration.ERROR_HIGH)
        assertFalse(engine.state.error2.latched)
    }

    @Test
    fun condition1DoesNotLatchBeforeSeq289OrWithBrokenConsec11() {
        val engine = CareSensAirCalibration(defaultParams)
        val baseTime = 1709726400L
        // Before seq 289: condition 1 fires while active, then clears immediately when current drops.
        for (s in 1..20) {
            val c = if (s in 5..14) 140.0 else 5.0
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(c), 34.0))
            if (s in 10..14) {
                assertEquals("cond1 active at seq $s", CareSensAirCalibration.ERROR_HIGH, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
            } else if (s >= 16) {
                assertEquals("no latch before seq 289 at seq $s", 0, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
            }
        }
        // Build baseline to seq 320, then introduce a 1-seq gap followed by a short 7-record spike (< 11 consec):
        // condition 1 fires on the 6th-7th record of the spike, then drops without latching because consec11 is false.
        for (s in 21..320) {
            engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
        }
        for (s in 322..328) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(140.0), 34.0))
            if (s >= 327) {
                assertEquals("cond1 fires at seq $s", CareSensAirCalibration.ERROR_HIGH, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
            }
        }
        val drop = engine.process(CareSensAirCalibration.Record(329, baseTime + 300L * 329, adcForCurrent(5.0), 34.0))
        assertEquals("no latch without consec11", 0, drop.errorCode and CareSensAirCalibration.ERROR_HIGH)
    }

    @Test
    fun contactRejectionFollowedBySameSequencePreservesLatch() {
        val engine = CareSensAirCalibration(defaultParams)
        val baseTime = 1709726400L
        for (s in 1..300) {
            engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
        }
        for (s in 301..310) {
            engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(140.0), 34.0))
        }
        for (s in 311..315) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
            assertEquals("latched at seq $s", CareSensAirCalibration.ERROR_HIGH, r.errorCode and CareSensAirCalibration.ERROR_HIGH)
        }
        val rej = engine.process(CareSensAirCalibration.Record(316, baseTime + 300L * 316, contactRejectionAdc(), 34.0))
        assertEquals(2, rej.dataType)
        assertEquals(0, rej.errorCode and CareSensAirCalibration.ERROR_HIGH)
        // Accepted record reusing seq 316 is consecutive to last accepted seq 315 -> keeps latch.
        val dup = engine.process(CareSensAirCalibration.Record(316, baseTime + 300L * 317, adcForCurrent(5.0), 34.0))
        assertEquals(CareSensAirCalibration.ERROR_HIGH, dup.errorCode and CareSensAirCalibration.ERROR_HIGH)
    }

    @Test
    fun delayFlagReleasesWhenFewerThan288UnflaggedHistorySlotsRemain() {
        val engine = CareSensAirCalibration(defaultParams)
        val baseTime = 1709726400L
        for (s in 1..600) {
            engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
        }
        // Hold flat high current (28 nA) so slope never goes negative; err2_delay_flag stays active for
        // 288 records (601..888) and releases at seq 889 when unflagged count in [0..563] drops to 287.
        for (s in 601..888) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(28.0), 34.0))
            assertTrue("delayFlag active at seq $s", engine.state.error2.delayFlag)
            assertEquals(CareSensAirCalibration.DATA_TYPE_LOW_SIGNAL, r.dataType)
        }
        val cap = engine.process(CareSensAirCalibration.Record(889, baseTime + 300L * 889, adcForCurrent(28.0), 34.0))
        assertFalse("delayFlag releases once unflagged < 288", engine.state.error2.delayFlag)
        assertEquals(0, cap.dataType)
    }

    @Test
    fun rapidRiseDelayFlagSetsDataType4WithholdsTrendAndReleasesAfterDecline() {
        val engine = CareSensAirCalibration(defaultParams)
        val baseTime = 1709726400L
        // Build 600 normal records (~5 nA -> ~135 mg/dL) so the 575-record trimmed-mean history is full.
        for (s in 1..600) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(5.0), 34.0))
            assertEquals(0, r.dataType)
            assertFalse(engine.state.error2.delayFlag)
        }
        // Sharp step to 25 nA (~700 mg/dL, >= 3.2 * ~135 mg/dL) for 5 records triggers err2_delay_flag.
        for (s in 601..605) {
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(25.0), 34.0))
            assertTrue("delayFlag active at seq $s", engine.state.error2.delayFlag)
            assertEquals(CareSensAirCalibration.DATA_TYPE_LOW_SIGNAL, r.dataType)
            assertEquals(CareSensAirCalibration.NO_TREND, r.trend, 0.0)
        }
        // Dropping smoothly back to 5 nA releases delayFlag after 6 consecutive negative slopes < 1.1*rev.
        var releasedAt = -1
        for (s in 606..625) {
            val c = (5.0 - 0.02 * (s - 606)).coerceAtLeast(4.5)
            val r = engine.process(CareSensAirCalibration.Record(s, baseTime + 300L * s, adcForCurrent(c), 34.0))
            if (!engine.state.error2.delayFlag && releasedAt < 0) {
                releasedAt = s
                assertEquals(0, r.dataType)
                // Trend remains withheld until 7-record err_delay_arr shifts out all data_type == 4 entries.
                assertEquals(CareSensAirCalibration.NO_TREND, r.trend, 0.0)
            }
        }
        assertTrue("expected err2_delay_flag to release during sustained decline", releasedAt in 607..620)
    }
}
