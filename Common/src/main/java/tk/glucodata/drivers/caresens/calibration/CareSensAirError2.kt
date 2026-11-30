/*
 * This file is part of JugglucoNG.
 *
 * JugglucoNG is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 */

package tk.glucodata.drivers.caresens.calibration

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Error 2 (sustained high signal, bit 2) and its rapid-rise delay flag
 * (`err2_delay_flag`, contributing to `data_type == 4` and trend withholding).
 *
 * Recovers the vendor library's black-box behavior:
 * - Condition 0 (`seq >= 289`, `acceptedCount >= 20`, 11 consecutive accepted
 *   sequences): all 12 recent 5-minute currents `>= 2 * foretimeCummax`
 *   (compared at `1e-10` rounding against the newest foretime entry at
 *   `accu_seq <= seq - 20`), all 12 recent rounded glucoses `>= 800`, and
 *   12-record sample CV% `< 10.0`.
 * - Condition 1 (`acceptedCount >= 6`, 5 consecutive accepted sequences): all
 *   entries in the last 6 accepted records with `seq - accu_seq <= 5` have
 *   5-minute current `>= 10 * slope100 + 2` and rounded glucose `>= 1400`.
 * - Latch (`err2_result_prev`): follows [CareSensAirDetectorLatch.consecutive]
 *   on accepted records, carrying only while consecutive AND in the active
 *   condition-0 window (`seq >= 289`, `acceptedCount >= 20`, 11 consecutive
 *   accepted sequences, and a foretime entry at `accu_seq <= seq - 20`);
 *   rejected records emit 0 and leave all error-2 state untouched.
 * - Rapid-rise delay flag (`err2_delay_flag`, `acceptedCount >= 576`): 5%–95%
 *   value-inclusive trimmed means over the oldest 564 entries of the 575-record
 *   `err2_delay_*` histories where `flag == 0` (requiring `>= 288` unflagged
 *   entries), hysteresis on `pre_condi[0..2]` while `slope_sharp >= 0`, and
 *   onset when `(c0 || c1) && c2`, and release when the oldest pre-step glucose
 *   history entry is NaN, any of the 6 recent `slope_sharp` values is NaN, or all 6 are
 *   `< 0` with all 6 recent valid glucoses `< 1.1 * delayRevisedValue`.
 */
internal class CareSensAirError2 {
    val accuSeq = IntArray(FORETIME_SIZE)
    val curr5Min = DoubleArray(WINDOW_12)
    val timeHistory = LongArray(WINDOW_6)

    var cummax = Double.NaN
    val cummaxForetime = DoubleArray(FORETIME_SIZE)
    var latched = false

    val delayFlagPrev = ByteArray(DELAY_HISTORY)
    val delayRocPrev = DoubleArray(DELAY_HISTORY) { Double.NaN }
    val delaySlopePrev = DoubleArray(DELAY_HISTORY) { Double.NaN }
    val delayGluPrev = DoubleArray(DELAY_HISTORY) { Double.NaN }
    var delayRocCummax = Double.NaN
    var delaySlopeCummax = Double.NaN
    var delayGluCummax = Double.NaN
    val delayPreCondiPrev = BooleanArray(3)
    var delayRevisedValue = Double.NaN

    // Transient per-record diagnostics (not serialized).
    var condition0 = false
        private set
    var condition1 = false
        private set
    var delayFlag = false
        private set

    fun update(
        sequence: Int,
        timeSeconds: Long,
        current5Min: Double,
        glucose: Double,
        acceptedCount: Int,
        consecutive: Boolean,
        slope100: Float,
    ): Boolean {
        val roundedGlucose = CareSensAirDelayFlag.roundAwayFromZero(glucose)
        val validGlucose = if (!roundedGlucose.isNaN() && roundedGlucose >= 50.0) roundedGlucose else Double.NaN

        // Shifted views including the current record (committed at end of step).
        val seqs = IntArray(FORETIME_SIZE)
        System.arraycopy(accuSeq, 1, seqs, 0, FORETIME_SIZE - 1)
        seqs[FORETIME_SIZE - 1] = sequence

        val curr12 = DoubleArray(WINDOW_12)
        System.arraycopy(curr5Min, 1, curr12, 0, WINDOW_12 - 1)
        curr12[WINDOW_12 - 1] = current5Min

        val time6 = LongArray(WINDOW_6)
        System.arraycopy(timeHistory, 1, time6, 0, WINDOW_6 - 1)
        time6[WINDOW_6 - 1] = timeSeconds

        // ---- Part B: err2_delay_* ----
        var roc = Double.NaN
        var slopeSharp = Double.NaN
        if (acceptedCount >= WINDOW_6) {
            val prevG = delayGluPrev[DELAY_HISTORY - 1]
            val dt = (timeSeconds - time6[WINDOW_6 - 2]) and 0xffffffffL
            if (!validGlucose.isNaN() && !prevG.isNaN() && prevG >= 50.0 && dt <= 600L) {
                roc = if (dt == 0L) {
                    when {
                        validGlucose == prevG -> Double.NaN
                        validGlucose > prevG -> Double.POSITIVE_INFINITY
                        else -> Double.NEGATIVE_INFINITY
                    }
                } else {
                    (validGlucose - prevG) / (dt.toDouble() / 60.0)
                }
            }

            val span = (timeSeconds - time6[0]) and 0xffffffffL
            if (span <= 3600L) {
                var nValid = 0
                var sumX = 0.0
                var sumY = 0.0
                val xs = DoubleArray(WINDOW_6)
                val ys = DoubleArray(WINDOW_6)
                for (k in 0 until WINDOW_6) {
                    val g = if (k < WINDOW_6 - 1) delayGluPrev[DELAY_HISTORY - (WINDOW_6 - 1) + k] else validGlucose
                    if (!g.isNaN() && g >= 50.0) {
                        xs[nValid] = k.toDouble()
                        ys[nValid] = g
                        sumX += k.toDouble()
                        sumY += g
                        nValid++
                    }
                }
                if (nValid >= 4) {
                    val mx = sumX / nValid
                    val my = sumY / nValid
                    var num = 0.0
                    var den = 0.0
                    for (k in 0 until nValid) {
                        val dx = xs[k] - mx
                        num += dx * (ys[k] - my)
                        den += dx * dx
                    }
                    slopeSharp = num / den
                }
            }
        }

        val prevFlag = delayFlagPrev[DELAY_HISTORY - 1].toInt() != 0
        val newPreCondi = BooleanArray(3)
        var newDelayFlag = false
        var newRevVal = delayRevisedValue

        var unflagged = 0
        if (acceptedCount >= DELAY_HISTORY + 1) {
            for (k in 0 until TRIM_WINDOW) {
                if (delayFlagPrev[k].toInt() == 0) unflagged++
            }
        }
        if (acceptedCount >= DELAY_HISTORY + 1 && unflagged >= MIN_UNFLAGGED) {
            if (newRevVal.isNaN()) newRevVal = validGlucose
            val rocTm = trimmedMean(delayRocPrev, delayFlagPrev, unflagged)
            val slpTm = trimmedMean(delaySlopePrev, delayFlagPrev, unflagged)
            val gluTm = trimmedMean(delayGluPrev, delayFlagPrev, unflagged)

            val slpNonNeg = !slopeSharp.isNaN() && slopeSharp >= 0.0
            newPreCondi[0] = if (delayPreCondiPrev[0]) {
                slpNonNeg
            } else {
                (!roc.isNaN() && !rocTm.isNaN() && roc >= 28.0 * rocTm) ||
                    (prevFlag && !roc.isNaN() && !delayRocCummax.isNaN() && roc >= 2.0 * delayRocCummax)
            }
            newPreCondi[1] = if (delayPreCondiPrev[1]) {
                slpNonNeg
            } else {
                (!slopeSharp.isNaN() && !slpTm.isNaN() && slopeSharp >= 18.0 * slpTm) ||
                    (prevFlag && !slopeSharp.isNaN() && !delaySlopeCummax.isNaN() && slopeSharp >= 2.0 * delaySlopeCummax)
            }
            newPreCondi[2] = if (delayPreCondiPrev[2]) {
                slpNonNeg
            } else {
                !slopeSharp.isNaN() && slopeSharp >= 5.0
            }

            val c0 = newPreCondi[0] && newPreCondi[2]
            val c1 = newPreCondi[1] && newPreCondi[2]
            val c2 = (!validGlucose.isNaN() && !gluTm.isNaN() && validGlucose >= 3.2 * gluTm) ||
                (prevFlag && !validGlucose.isNaN() && !delayGluCummax.isNaN() && validGlucose >= 1.6 * delayGluCummax)

            if (!prevFlag) {
                if ((c0 || c1) && c2) {
                    newDelayFlag = true
                    newRevVal = validGlucose
                }
            } else {
                var anySlopeNaN = slopeSharp.isNaN()
                var allSlopeNeg = !anySlopeNaN && slopeSharp < 0.0
                var allGluBelow = !validGlucose.isNaN() && validGlucose >= 50.0 && validGlucose < 1.1 * newRevVal
                for (k in 0 until WINDOW_6 - 1) {
                    val sPrev = delaySlopePrev[DELAY_HISTORY - (WINDOW_6 - 1) + k]
                    if (sPrev.isNaN()) {
                        anySlopeNaN = true
                        allSlopeNeg = false
                    } else if (!(sPrev < 0.0)) {
                        allSlopeNeg = false
                    }
                    val gPrev = delayGluPrev[DELAY_HISTORY - (WINDOW_6 - 1) + k]
                    if (gPrev.isNaN() || gPrev < 50.0 || !(gPrev < 1.1 * newRevVal)) {
                        allGluBelow = false
                    }
                }
                // The vendor also tests the oldest glucose entry BEFORE rotating the
                // 575-record history. This only releases an existing episode; it does
                // not prevent onset on this record. It is a NaN test, not a >=50 gate.
                newDelayFlag = !delayGluPrev[0].isNaN() && !anySlopeNaN && !(allSlopeNeg && allGluBelow)
            }
        } else if (acceptedCount >= DELAY_HISTORY + 1) {
            newRevVal = Double.NaN
        }

        if (acceptedCount >= WINDOW_6 && !newDelayFlag && !prevFlag) {
            if (!roc.isNaN()) {
                val av = abs(roc)
                delayRocCummax = if (delayRocCummax.isNaN()) av else max(delayRocCummax, av)
            }
            if (!slopeSharp.isNaN()) {
                val av = abs(slopeSharp)
                delaySlopeCummax = if (delaySlopeCummax.isNaN()) av else max(delaySlopeCummax, av)
            }
            if (!validGlucose.isNaN()) {
                delayGluCummax = if (delayGluCummax.isNaN()) validGlucose else max(delayGluCummax, validGlucose)
            }
        }

        // ---- Part A: Core error 2 ----
        val slope = slope100.toDouble()
        val consec11 = acceptedCount >= 11 && isConsecutive(seqs, 11)
        val consec5 = acceptedCount >= 5 && isConsecutive(seqs, 5)

        var crtCv = Double.NaN
        if (sequence >= START_SEQ && acceptedCount >= MIN_COUNT_COND0) {
            if (consec11) {
                crtCv = sampleCvPercent(curr12)
                if (crtCv < CV_LIMIT && current5Min >= slope) {
                    if (cummax.isNaN() || current5Min > cummax) cummax = current5Min
                }
            } else {
                cummax = Double.NaN
            }
        } else {
            cummax = Double.NaN
        }

        val ft = DoubleArray(FORETIME_SIZE)
        System.arraycopy(cummaxForetime, 1, ft, 0, FORETIME_SIZE - 1)
        ft[FORETIME_SIZE - 1] = cummax

        var crtCur0 = false
        var crtGlu0 = false
        var refIdx = -1
        if (sequence >= START_SEQ && acceptedCount >= MIN_COUNT_COND0 && consec11) {
            for (k in FORETIME_SIZE - 1 downTo 0) {
                val sk = seqs[k]
                if (sk > 0 && sk <= sequence - MIN_COUNT_COND0) {
                    refIdx = k
                    break
                }
            }
            if (refIdx >= 0) {
                val refCm = ft[refIdx]
                if (!refCm.isNaN()) {
                    val limitCur0 = round1e10(2.0 * refCm)
                    crtCur0 = true
                    for (v in curr12) {
                        if (!(round1e10(v) >= limitCur0)) {
                            crtCur0 = false
                            break
                        }
                    }
                }
                crtGlu0 = true
                for (k in 0 until WINDOW_12) {
                    val g = if (k < WINDOW_12 - 1) delayGluPrev[DELAY_HISTORY - (WINDOW_12 - 1) + k] else validGlucose
                    if (g.isNaN() || g < GLU_LIMIT_COND0) {
                        crtGlu0 = false
                        break
                    }
                }
            }
        }

        var crtCur1 = false
        var crtGlu1 = false
        if (acceptedCount >= WINDOW_6 && consec5) {
            val cur1Limit = 10.0 * slope + 2.0
            crtCur1 = true
            crtGlu1 = true
            for (offset in 0 until WINDOW_6) {
                val sk = seqs[FORETIME_SIZE - 1 - offset]
                if (sk > 0 && sequence - sk <= WINDOW_6 - 1) {
                    if (!(curr12[WINDOW_12 - 1 - offset] >= cur1Limit)) crtCur1 = false
                    val g = if (offset == 0) validGlucose else delayGluPrev[DELAY_HISTORY - offset]
                    if (g.isNaN() || g < GLU_LIMIT_COND1) crtGlu1 = false
                }
            }
        }

        condition0 = crtCur0 && crtGlu0 && !crtCv.isNaN() && crtCv < CV_LIMIT
        condition1 = crtCur1 && crtGlu1
        delayFlag = newDelayFlag

        val triggered = condition0 || condition1
        val canCarryLatch = consecutive && refIdx >= 0
        latched = CareSensAirDetectorLatch.consecutive(latched, triggered, canCarryLatch, accepted = true)

        // Commit histories.
        System.arraycopy(seqs, 0, accuSeq, 0, FORETIME_SIZE)
        System.arraycopy(curr12, 0, curr5Min, 0, WINDOW_12)
        System.arraycopy(time6, 0, timeHistory, 0, WINDOW_6)
        System.arraycopy(ft, 0, cummaxForetime, 0, FORETIME_SIZE)

        System.arraycopy(delayFlagPrev, 1, delayFlagPrev, 0, DELAY_HISTORY - 1)
        delayFlagPrev[DELAY_HISTORY - 1] = if (newDelayFlag) 1 else 0
        System.arraycopy(delayRocPrev, 1, delayRocPrev, 0, DELAY_HISTORY - 1)
        delayRocPrev[DELAY_HISTORY - 1] = roc
        System.arraycopy(delaySlopePrev, 1, delaySlopePrev, 0, DELAY_HISTORY - 1)
        delaySlopePrev[DELAY_HISTORY - 1] = slopeSharp
        System.arraycopy(delayGluPrev, 1, delayGluPrev, 0, DELAY_HISTORY - 1)
        delayGluPrev[DELAY_HISTORY - 1] = validGlucose
        for (k in 0 until 3) delayPreCondiPrev[k] = newPreCondi[k]
        delayRevisedValue = newRevVal

        return newDelayFlag
    }

    fun write(output: DataOutputStream) {
        accuSeq.forEach(output::writeInt)
        curr5Min.forEach(output::writeDouble)
        timeHistory.forEach(output::writeLong)
        output.writeDouble(cummax)
        cummaxForetime.forEach(output::writeDouble)
        output.writeBoolean(latched)
        output.write(delayFlagPrev)
        delayRocPrev.forEach(output::writeDouble)
        delaySlopePrev.forEach(output::writeDouble)
        delayGluPrev.forEach(output::writeDouble)
        output.writeDouble(delayRocCummax)
        output.writeDouble(delaySlopeCummax)
        output.writeDouble(delayGluCummax)
        delayPreCondiPrev.forEach(output::writeBoolean)
        output.writeDouble(delayRevisedValue)
    }

    fun read(input: DataInputStream) {
        for (k in accuSeq.indices) accuSeq[k] = input.readInt()
        for (k in curr5Min.indices) curr5Min[k] = input.readDouble()
        for (k in timeHistory.indices) timeHistory[k] = input.readLong()
        cummax = input.readDouble()
        for (k in cummaxForetime.indices) cummaxForetime[k] = input.readDouble()
        latched = input.readBoolean()
        input.readFully(delayFlagPrev)
        for (k in delayRocPrev.indices) delayRocPrev[k] = input.readDouble()
        for (k in delaySlopePrev.indices) delaySlopePrev[k] = input.readDouble()
        for (k in delayGluPrev.indices) delayGluPrev[k] = input.readDouble()
        delayRocCummax = input.readDouble()
        delaySlopeCummax = input.readDouble()
        delayGluCummax = input.readDouble()
        for (k in delayPreCondiPrev.indices) delayPreCondiPrev[k] = input.readBoolean()
        delayRevisedValue = input.readDouble()
    }

    fun restoreVendor(block: ByteBuffer, hasHistory: Boolean) {
        if (!hasHistory) return
        // Offsets from tools/caresens-oracle/research/state-offsets.txt:
        // accu_seq[865] at 1610, curr_avg_arr[865] at 3936, time_standard_arr[288] at 456,
        // err2_delay_flag_prev[575] at 24858, err2_delay_roc_prev[575] at 25440,
        // err2_delay_slope_sharp_prev[575] at 30040, err2_delay_glucosevalue_prev[575] at 34640,
        // err2_delay_roc/slope/glu_cummax_prev at 39240/39248/39256,
        // err2_delay_pre_condi_prev[3] at 39264, err2_delay_revised_value_prev at 39272,
        // err2_cummax at 39280, err2_cummax_foretime[100] at 39288, err2_result_prev at 40088.
        for (k in 0 until FORETIME_SIZE) {
            accuSeq[k] = block.getShort(1610 + 2 * (865 - FORETIME_SIZE + k)).toInt() and 0xffff
            cummaxForetime[k] = block.getDouble(39288 + 8 * k)
        }
        for (k in 0 until WINDOW_12) {
            curr5Min[k] = block.getDouble(3936 + 8 * (865 - WINDOW_12 + k))
        }
        for (k in 0 until WINDOW_6) {
            timeHistory[k] = block.getInt(456 + 4 * (288 - WINDOW_6 + k)).toLong() and 0xffffffffL
        }
        cummax = block.getDouble(39280)
        latched = (block.get(40088).toInt() and 0xff) != 0
        for (k in 0 until DELAY_HISTORY) {
            delayFlagPrev[k] = block.get(24858 + k)
            delayRocPrev[k] = block.getDouble(25440 + 8 * k)
            delaySlopePrev[k] = block.getDouble(30040 + 8 * k)
            delayGluPrev[k] = block.getDouble(34640 + 8 * k)
        }
        delayRocCummax = block.getDouble(39240)
        delaySlopeCummax = block.getDouble(39248)
        delayGluCummax = block.getDouble(39256)
        for (k in 0 until 3) delayPreCondiPrev[k] = (block.get(39264 + k).toInt() and 0xff) != 0
        delayRevisedValue = block.getDouble(39272)
    }

    companion object {
        private const val START_SEQ = 289
        private const val MIN_COUNT_COND0 = 20
        private const val FORETIME_SIZE = 100
        private const val WINDOW_12 = 12
        private const val WINDOW_6 = 6
        private const val DELAY_HISTORY = 575
        private const val TRIM_WINDOW = 564
        private const val MIN_UNFLAGGED = 288
        private const val CV_LIMIT = 10.0
        private const val GLU_LIMIT_COND0 = 800.0
        private const val GLU_LIMIT_COND1 = 1400.0

        const val SERIALIZED_BYTES =
            FORETIME_SIZE * Int.SIZE_BYTES +
                WINDOW_12 * Double.SIZE_BYTES +
                WINDOW_6 * Long.SIZE_BYTES +
                Double.SIZE_BYTES +
                FORETIME_SIZE * Double.SIZE_BYTES +
                1 +
                DELAY_HISTORY +
                3 * DELAY_HISTORY * Double.SIZE_BYTES +
                3 * Double.SIZE_BYTES +
                3 +
                Double.SIZE_BYTES

        private fun isConsecutive(seqs: IntArray, count: Int): Boolean {
            val end = seqs.size - 1
            for (k in 0 until count - 1) {
                if (seqs[end - k] - seqs[end - k - 1] != 1) return false
            }
            return true
        }

        private fun sampleCvPercent(values: DoubleArray): Double {
            var mean = 0.0
            for (v in values) mean += v
            mean /= values.size
            var sq = 0.0
            for (v in values) {
                val d = v - mean
                sq += d * d
            }
            return sqrt(sq / (values.size - 1)) / mean * 100.0
        }

        private fun round1e10(value: Double): Double =
            if (!value.isFinite()) value else CareSensAirDelayFlag.roundAwayFromZero(value * 1.0e10)

        private fun trimmedMean(values: DoubleArray, flags: ByteArray, unflagged: Int): Double {
            val buf = DoubleArray(unflagged)
            var n = 0
            for (k in 0 until TRIM_WINDOW) {
                if (flags[k].toInt() == 0) {
                    val v = values[k]
                    if (!v.isNaN()) buf[n++] = abs(v)
                }
            }
            if (n == 0) return Double.NaN

            buf.sort(0, n)
            val loIdx = maxOf(0, CareSensAirDelayFlag.roundAwayFromZero(n * 0.05).toInt() - 1)
            val hiIdx = minOf(n - 1, maxOf(loIdx, CareSensAirDelayFlag.roundAwayFromZero(n * 0.95).toInt() - 1))
            val loRounded = round1e10(buf[loIdx])
            val hiRounded = round1e10(buf[hiIdx])

            var sum = 0.0
            var kept = 0
            for (k in 0 until n) {
                val r = round1e10(buf[k])
                if (r >= loRounded && r <= hiRounded) {
                    sum += buf[k]
                    kept++
                }
            }
            return if (kept == 0) Double.NaN else sum / kept
        }
    }
}
