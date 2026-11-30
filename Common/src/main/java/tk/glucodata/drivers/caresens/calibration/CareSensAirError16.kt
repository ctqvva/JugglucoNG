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

/** Error 16 for the empty calibration list. See docs/caresens-air-handoff/error-16-evidence.md. */
internal class CareSensAirError16 {
    // Accepted sequences, newest last. Read by error 1 before this record is appended.
    val sequences = IntArray(DAYS_3 + 1)
    private val current = history(12)
    private val isf = history(DAYS_3 + 1)
    private val minutes = history(7)
    private val rates = history(289)
    private val steady = history(PERSISTENCE)
    private val minimumTrend = history(DAYS_3 + 1)
    private val meanTrend = history(DAYS_3 + 1)
    private val minimumReference = RunningReference(0.0, maximum = true)
    private val modeReference = RunningReference(0.0, maximum = true)
    private val meanReference = RunningReference(5.0, maximum = true)
    private val earlyMeanReference = RunningReference(5.0, maximum = true, freeze = false)
    private val steadyReference = RunningReference(2.0, maximum = false)
    private val minimumDrop = Change()
    private val modeDrop = Change()
    private val modeProportion = history(PERSISTENCE)
    private val meanDrop = Change()
    private val earlyMeanDrop = Change()
    private val steadyChange = Change()
    private val shortMinimumFit = Fit()
    private val longMinimumFit = Fit()
    private val meanFit = Fit()
    private val signalBuffer = DoubleArray(DAYS_3 + 1)

    private var firstTime = 0L
    var latched = false
        private set
    var conditions = 0
        private set

    // Column order follows STATS in err16_replay.py. Leave tails visible on rejections.
    fun writeStatistics(output: ByteBuffer, state: CareSensAirCalibrationState) {
        output.putDouble(firstTime.toDouble())
        output.putDouble(minutes.last())
        output.putDouble(isf.last())
        output.putDouble(state.delayPlasma.last())
        output.putDouble(rates.last())
        output.putDouble(steady.last())
        steadyReference.writeStatistics(output)
        steadyChange.writeStatistics(output)
        output.putDouble(minimumTrend.last())
        output.putDouble(meanTrend.last())
        shortMinimumFit.writeStatistics(output)
        longMinimumFit.writeStatistics(output)
        meanFit.writeStatistics(output)
        minimumReference.writeStatistics(output)
        meanReference.writeStatistics(output)
        minimumDrop.writeStatistics(output)
        meanDrop.writeStatistics(output)
        output.putDouble(earlyMeanReference.candidates.last())
        output.putDouble(earlyMeanReference.value)
        earlyMeanDrop.writeStatistics(output)
        output.putDouble(state.delayProfile.toDouble())
        output.putDouble(state.delayProfileCount.toDouble())
    }

    fun update(sequence: Int, time: Long, revisedCurrent: Double, slope100: Float, preRecordProfile: Int) {
        if (firstTime == 0L) firstTime = time
        sequences.copyInto(sequences, endIndex = sequences.size, startIndex = 1)
        sequences[sequences.lastIndex] = sequence
        current.push(revisedCurrent)
        val continuous = sequences[sequences.size - 12] != 0 && sequence - sequences[sequences.size - 12] == 11
        isf.push(if (continuous) CareSensAirDelayFlag.roundAwayFromZero(filter(current) * 100.0 / slope100) else Double.NaN)
        minutes.push((time - firstTime) / 60.0)
        val near = minutes.last() - minutes.first() <= 40.0

        val recentSignal = isf.size - 7
        var rate = Double.NaN
        if (sequences[recentSignal] >= 865 && near) {
            var hi = Double.NEGATIVE_INFINITY
            var lo = Double.POSITIVE_INFINITY
            var valid = 0
            for (i in recentSignal until isf.size) {
                if (!isf[i].isNaN()) {
                    hi = maxOf(hi, isf[i])
                    lo = minOf(lo, isf[i])
                    valid++
                }
            }
            if (valid >= 4) {
                rate = hi - lo
            }
        }
        rates.push(rate)
        var withinDay = 0
        var steadyRates = 0
        for (i in rates.indices) {
            val q = sequences[sequences.size - rates.size + i]
            if (q != 0 && sequence - q <= 288 && !rates[i].isNaN()) {
                withinDay++
                if (rates[i] <= 1.0) steadyRates++
            }
        }
        val steadyPercent = if (!rate.isNaN() && withinDay >= 231) steadyRates.toDouble() / withinDay * 100.0 else Double.NaN
        steady.push(steadyPercent)
        steadyReference.update(steadyPercent, !steadyPercent.isNaN(), sequence, sequences, signalBuffer)
        steadyChange.push(steadyPercent, steadyReference.value)

        val inWindow = sequences[sequences.size - 692] != 0 && sequence - sequences[sequences.size - 692] <= DAYS_3
        var minTrend = minimumTrend.last()
        var centerTrend = meanTrend.last()
        var mode = Double.NaN
        var proportion = modeProportion.last()
        if (inWindow) {
            var valid = 0
            for (i in isf.indices) {
                if (sequences[i] != 0 && sequence - sequences[i] <= DAYS_3 && !isf[i].isNaN()) {
                    signalBuffer[valid++] = isf[i]
                }
            }
            if (valid > 0) {
                java.util.Arrays.sort(signalBuffer, 0, valid)
                minTrend = signalBuffer[rank(valid, 10)]
                centerTrend = centralMean(signalBuffer, valid)
                var i = 0
                var largest = 0
                while (i < valid) {
                    val bin = modeBin(signalBuffer[i])
                    val start = i++
                    while (i < valid && modeBin(signalBuffer[i]) == bin) i++
                    val count = i - start
                    // The lowest bin wins a tie in the sorted ISF window.
                    if (count > largest) {
                        largest = count
                        mode = bin
                    }
                }
                proportion = largest.toDouble() / valid * 100.0
            } else {
                minTrend = Double.NaN
                centerTrend = Double.NaN
                proportion = Double.NaN
            }
        }
        modeProportion.push(proportion)
        minimumTrend.push(minTrend)
        meanTrend.push(centerTrend)
        val minimumStart = if (inWindow) firstTrendPoint(minimumTrend, sequence) else sequences.size
        val meanStart = if (inWindow) firstTrendPoint(meanTrend, sequence) else sequences.size
        shortMinimumFit.update(minimumTrend, sequences, minimumStart, 12, 3, 12)
        longMinimumFit.update(minimumTrend, sequences, minimumStart, 73, 12, 12)
        meanFit.update(meanTrend, sequences, meanStart, 24, 12, 24)
        minimumReference.update(minTrend, inWindow && sequence >= 865, sequence, sequences, signalBuffer)
        modeReference.update(mode, inWindow && sequence >= 865, sequence, sequences, signalBuffer)
        meanReference.update(centerTrend, inWindow && sequence >= 865, sequence, sequences, signalBuffer)
        earlyMeanReference.update(centerTrend, inWindow, sequence, sequences, signalBuffer)
        earlyMeanDrop.push(centerTrend, earlyMeanReference.value)
        if (inWindow && sequence >= 865) {
            minimumDrop.push(minTrend, minimumReference.value)
            modeDrop.push(mode, modeReference.value)
            meanDrop.push(centerTrend, meanReference.value)
        } else if (inWindow) {
            minimumDrop.pushChange(0.0, 0.0)
            modeDrop.pushChange(0.0, 0.0)
            meanDrop.pushChange(0.0, 0.0)
        } else {
            minimumDrop.hold()
            modeDrop.hold()
            meanDrop.hold()
        }

        val consecutive = sequence - sequences[sequences.size - PERSISTENCE] == PERSISTENCE - 1
        conditions = when {
            !consecutive -> 0
            meanReference.count >= DAYS_3 -> evaluate(near, preRecordProfile)
            // The early branch is available from day three, before the
            // main reference has filled its own three-day window.
            sequence > DAYS_3 && earlyMeanDrop.atLeast(70) -> 1
            else -> 0
        }
        latched = CareSensAirDetectorLatch.permanent(latched, conditions != 0)
    }

    private fun firstTrendPoint(values: DoubleArray, sequence: Int): Int {
        for (i in values.indices) {
            if (sequences[i] != 0 && sequence - sequences[i] <= DAYS_3 && !values[i].isNaN()) return i
        }
        return values.size
    }

    private fun evaluate(near: Boolean, profile: Int): Int {
        val rise = steady.all { it > 50 } && steadyChange.difference.all { it > 50 } && steadyChange.percent.all { it > 50 }
        val loss = minimumDrop.atLeast(50) && meanDrop.atLeast(40)
        val rateCriterion = near && minimumDrop.atLeast(20) && meanDrop.atLeast(20) &&
            (rise || steady.all { it > 60 })
        val prevalentMode = modeProportion.all { it > 10.0 + ROUNDING_HALF_STEP }
        val condition0 = when (profile) {
            in 0..2 -> meanDrop.roundedAtLeast(50) &&
                (!prevalentMode || modeDrop.roundedAtLeast(50) || minimumDrop.roundedAtLeast(50, 40))
            3, 4 -> loss
            5, 6 -> near && loss && steady.all { it > 5 } &&
                (longMinimumFit.falling(10.0, ROUNDING_HALF_STEP) ||
                    (longMinimumFit.slope.all { abs(it) < 6.0 - ROUNDING_HALF_STEP } &&
                        longMinimumFit.rSquared.all { it >= 0.9 + ROUNDING_HALF_STEP }))
            else -> meanDrop.atLeast(50)
        }
        val condition1 = profile in 0..2 &&
            ((meanDrop.difference.all { it <= -50 } && meanFit.falling(5.0)) ||
                (minimumDrop.difference.all { it <= -50 } && shortMinimumFit.falling(15.0)))
        val condition2 = when (profile) {
            in 0..2 -> near && rise && meanDrop.roundedAtLeast(35) &&
                (!prevalentMode || modeDrop.roundedAtLeast(25) || minimumDrop.roundedAtLeast(20))
            3, 4 -> rateCriterion
            5, 6 -> rateCriterion && (longMinimumFit.falling(7.0, ROUNDING_HALF_STEP) ||
                    (longMinimumFit.slope.all { abs(it) < 4.0 - ROUNDING_HALF_STEP } &&
                        longMinimumFit.rSquared.all { it > 0.9 }))
            else -> near && rise && meanDrop.atLeast(35)
        }
        return (if (condition0) 1 else 0) or (if (condition1) 2 else 0) or (if (condition2) 4 else 0)
    }

    private class Change {
        val difference = history(PERSISTENCE)
        val percent = history(PERSISTENCE)
        fun push(current: Double, reference: Double) {
            pushChange(current - reference, (current - reference) / reference * 100.0)
        }
        fun pushChange(delta: Double, ratio: Double) {
            difference.push(delta)
            percent.push(ratio)
        }
        fun hold() {
            difference.push(difference.last())
            percent.push(percent.last())
        }
        fun atLeast(drop: Int): Boolean =
            difference.all { it <= -drop } && percent.all { it <= -drop }

        // Inclusive boundaries on values rounded to ten decimal places.
        fun roundedAtLeast(absoluteDrop: Int, percentDrop: Int = absoluteDrop): Boolean =
            difference.all { it <= ROUNDING_HALF_STEP - absoluteDrop } &&
                percent.all { it <= ROUNDING_HALF_STEP - percentDrop }

        fun writeStatistics(output: ByteBuffer) {
            output.putDouble(difference.last())
            output.putDouble(percent.last())
        }
    }

    private class Fit {
        val slope = history(PERSISTENCE)
        val rSquared = history(PERSISTENCE)

        fun update(values: DoubleArray, sequences: IntArray, first: Int, points: Int, stride: Int, required: Int) {
            if (first == values.size) {
                slope.push(Double.NaN)
                rSquared.push(Double.NaN)
                return
            }
            // Short and long fits share the oldest eligible point as the sampling origin.
            val last = values.lastIndex - (values.lastIndex - first) % stride
            val start = maxOf(first, last - (points - 1) * stride)
            val origin = sequences[start]
            var sx = 0.0
            var sy = 0.0
            var n = 0
            var low = Double.POSITIVE_INFINITY
            var high = Double.NEGATIVE_INFINITY
            for (i in start..last step stride) {
                val y = values[i]
                if (!y.isNaN()) {
                    sx += (sequences[i] - origin) / 288.0
                    sy += y
                    n++
                    low = minOf(low, y)
                    high = maxOf(high, y)
                }
            }
            if (n < required) {
                slope.push(Double.NaN)
                rSquared.push(Double.NaN)
                return
            }
            if (low == high) {
                slope.push(0.0)
                rSquared.push(Double.NaN)
                return
            }
            val mx = sx / n
            val my = sy / n
            var xy = 0.0
            var xx = 0.0
            var yy = 0.0
            for (i in start..last step stride) {
                val y = values[i]
                if (!y.isNaN()) {
                    val dx = (sequences[i] - origin) / 288.0 - mx
                    val dy = y - my
                    xy += dx * dy
                    xx += dx * dx
                    yy += dy * dy
                }
            }
            slope.push(xy / xx)
            rSquared.push(xy * xy / (xx * yy))
        }

        fun falling(limit: Double, margin: Double = 0.0): Boolean =
            slope.all { if (margin == 0.0) it < -limit else it <= -limit - margin } && rSquared.all { it > 0.8 }

        fun writeStatistics(output: ByteBuffer) {
            output.putDouble(slope.last())
            output.putDouble(rSquared.last())
        }
    }

    private class RunningReference(
        private val tolerance: Double,
        private val maximum: Boolean,
        private val freeze: Boolean = true,
    ) {
        var value = Double.NaN
        var count = 0
        val candidates = history(DAYS_3 + 1)

        fun writeStatistics(output: ByteBuffer) {
            output.putDouble(count.toDouble())
            output.putDouble(candidates.last())
            output.putDouble(value)
        }

        fun update(observed: Double, active: Boolean, sequence: Int, sequences: IntArray, buffer: DoubleArray) {
            val candidate = when {
                !active -> if (maximum && freeze) value else Double.NaN
                value.isNaN() -> observed
                observed.isNaN() -> value
                maximum -> maxOf(value, observed)
                else -> minOf(value, observed)
            }
            candidates.push(candidate)
            if (!freeze && !active) value = Double.NaN
            if (!active) return
            count++
            if (freeze && count == DAYS_3) {
                var valid = 0
                for (i in 1..candidates.lastIndex) {
                    val v = candidates[i]
                    if (!v.isNaN()) buffer[valid++] = v
                }
                if (valid > 0) {
                    java.util.Arrays.sort(buffer, 0, valid)
                    value = centralMean(buffer, valid)
                }
            } else if ((!freeze || count < DAYS_3) && !candidate.isNaN()) {
                var valid = 1 // Includes the candidate from the current record.
                for (i in candidates.lastIndex - 24 until candidates.lastIndex) {
                    if (sequence - sequences[i] <= 24) {
                        if (!(abs(candidates[i] - candidate) <= tolerance)) return
                        valid++
                    }
                }
                if (valid >= 20) value = candidate
            }
        }
    }

    fun write(output: DataOutputStream) {
        output.writeLong(firstTime)
        output.writeBoolean(latched)
        output.writeInt(conditions)
        sequences.forEach(output::writeInt)
        for (values in savedHistories()) values.forEach(output::writeDouble)
        for (reference in references()) {
            output.writeInt(reference.count)
            output.writeDouble(reference.value)
        }
    }

    fun read(input: DataInputStream) {
        firstTime = input.readLong()
        latched = input.readBoolean()
        conditions = input.readInt()
        for (i in sequences.indices) sequences[i] = input.readInt()
        for (values in savedHistories()) {
            for (i in values.indices) values[i] = input.readDouble()
        }
        for (reference in references()) {
            reference.count = input.readInt()
            reference.value = input.readDouble()
        }
    }

    fun writeMode(output: DataOutputStream) {
        output.writeInt(modeReference.count)
        output.writeDouble(modeReference.value)
        modeReference.candidates.forEach(output::writeDouble)
        modeProportion.forEach(output::writeDouble)
        modeDrop.difference.forEach(output::writeDouble)
        modeDrop.percent.forEach(output::writeDouble)
    }

    fun readMode(input: DataInputStream) {
        modeReference.count = input.readInt()
        modeReference.value = input.readDouble()
        for (i in modeReference.candidates.indices) modeReference.candidates[i] = input.readDouble()
        for (i in modeProportion.indices) modeProportion[i] = input.readDouble()
        for (i in modeDrop.difference.indices) modeDrop.difference[i] = input.readDouble()
        for (i in modeDrop.percent.indices) modeDrop.percent[i] = input.readDouble()
    }

    private fun references() = listOf(steadyReference, minimumReference, meanReference, earlyMeanReference)

    private fun savedHistories() = listOf(
        current, isf, minutes, rates, steady, minimumTrend, meanTrend,
        steadyReference.candidates, minimumReference.candidates, meanReference.candidates, earlyMeanReference.candidates,
        steadyChange.difference, steadyChange.percent, minimumDrop.difference, minimumDrop.percent,
        meanDrop.difference, meanDrop.percent, earlyMeanDrop.difference, earlyMeanDrop.percent,
        shortMinimumFit.slope, shortMinimumFit.rSquared, longMinimumFit.slope, longMinimumFit.rSquared,
        meanFit.slope, meanFit.rSquared,
    )

    fun restoreVendor(block: ByteBuffer) {
        fun u16(offset: Int) = block.getShort(offset).toInt() and 0xffff
        fun read(target: DoubleArray, offset: Int, length: Int) {
            for (i in target.indices) target[i] = block.getDouble(offset + 8 * (length - target.size + i))
        }
        // Offsets follow tools/caresens-oracle/research/state-offsets.txt.
        for (i in sequences.indices) sequences[i] = u16(1610 + 2 * i) // accu_seq
        read(current, 48888, 36) // err128_CGM_c_noise_revised_value
        firstTime = block.getInt(49176).toLong() and 0xffffffffL // err16_time5_first
        read(minutes, 49184, 36) // err16_dt_arr
        read(isf, 51648, 865) // err16_CGM_ISF_smooth
        steadyReference.count = block.getDouble(58856).toInt() // err16_CGM_ISF_roc_n
        read(rates, 58864, 577) // err16_CGM_ISF_roc_value
        read(steady, 63480, 36) // err16_CGM_ISF_roc_steady
        steadyReference.value = block.getDouble(63768) // err16_CGM_ISF_roc_min
        read(steadyReference.candidates, 63776, 865) // err16_CGM_ISF_roc_min_temp
        read(steadyChange.difference, 70704, 36) // err16_CGM_ISF_roc_diff
        read(steadyChange.percent, 70992, 36) // err16_CGM_ISF_roc_ratio
        minimumReference.count = block.getDouble(71280).toInt() // err16_CGM_ISF_trend_min_n
        read(minimumTrend, 71304, 865) // err16_CGM_ISF_trend_min_value_arr
        read(shortMinimumFit.slope, 78224, 36) // err16_CGM_ISF_trend_min_slope1
        read(longMinimumFit.slope, 78512, 36) // err16_CGM_ISF_trend_min_slope2
        read(shortMinimumFit.rSquared, 78800, 36) // err16_CGM_ISF_trend_min_rsq1
        read(longMinimumFit.rSquared, 79088, 36) // err16_CGM_ISF_trend_min_rsq2
        read(minimumDrop.difference, 79376, 36) // err16_CGM_ISF_trend_min_diff
        read(minimumDrop.percent, 79664, 36) // err16_CGM_ISF_trend_min_ratio
        minimumReference.value = block.getDouble(79952) // err16_CGM_ISF_trend_min_max
        read(minimumReference.candidates, 79960, 865) // err16_CGM_ISF_trend_min_max_temp
        modeReference.count = block.getDouble(86896).toInt() // err16_CGM_ISF_trend_mode_n
        read(modeProportion, 86920, 36) // err16_CGM_ISF_trend_mode_proportion
        read(modeDrop.difference, 87208, 36) // err16_CGM_ISF_trend_mode_diff
        read(modeDrop.percent, 87496, 36) // err16_CGM_ISF_trend_mode_ratio
        modeReference.value = block.getDouble(87784) // err16_CGM_ISF_trend_mode_max
        read(modeReference.candidates, 87792, 865) // err16_CGM_ISF_trend_mode_max_temp
        meanReference.count = block.getDouble(94736).toInt() // err16_CGM_ISF_trend_mean_n
        read(meanTrend, 94760, 865) // err16_CGM_ISF_trend_mean_value_arr
        read(meanFit.slope, 101680, 36) // err16_CGM_ISF_trend_mean_slope
        read(meanFit.rSquared, 101968, 36) // err16_CGM_ISF_trend_mean_rsq
        read(meanDrop.difference, 102256, 36) // err16_CGM_ISF_trend_mean_diff
        read(meanDrop.percent, 102544, 36) // err16_CGM_ISF_trend_mean_ratio
        meanReference.value = block.getDouble(102832) // err16_CGM_ISF_trend_mean_max
        read(meanReference.candidates, 102840, 865) // err16_CGM_ISF_trend_mean_max_temp
        earlyMeanReference.value = block.getDouble(109768) // err16_CGM_ISF_trend_mean_max_early
        read(earlyMeanDrop.difference, 109784, 36) // err16_CGM_ISF_trend_mean_diff_early
        read(earlyMeanReference.candidates, 110072, 865) // err16_CGM_ISF_trend_mean_max_temp_early
        read(earlyMeanDrop.percent, 116992, 36) // err16_CGM_ISF_trend_mean_ratio_early
        latched = block.get(117280).toInt() != 0 // err16_result_prev
    }

    companion object {
        const val STAT_COUNT = 35
        private const val DAYS_3 = 864
        private const val PERSISTENCE = 24
        const val MODE_SERIALIZED_BYTES = Int.SIZE_BYTES + (1 + DAYS_3 + 1 + 3 * PERSISTENCE) * Double.SIZE_BYTES
        private const val ROUNDING_HALF_STEP = 5e-11
        private val weights = doubleArrayOf(
            0.19203786935092992, 0.16522460111444, 0.11844988518211, 0.0716100935714, 0.03473077453465,
            0.01186996852659, 0.00419148479069, 0.01186996852659, 0.03473077453465, 0.0716100935714,
            0.11844988518211, 0.16522460111444,
        )

        private fun history(size: Int) = DoubleArray(size) { Double.NaN }

        private fun modeBin(isf: Double) = CareSensAirDelayFlag.roundAwayFromZero(isf / 10.0) * 10.0

        private fun DoubleArray.push(value: Double) {
            copyInto(this, startIndex = 1)
            this[lastIndex] = value
        }

        private fun filter(values: DoubleArray): Double {
            var sum = 0.0
            for (i in weights.indices) sum += weights[i] * values[values.lastIndex - i]
            return sum
        }

        private fun rank(count: Int, percent: Int): Int = maxOf(0, (count * percent + 50) / 100 - 1)

        private fun centralMean(sorted: DoubleArray, count: Int): Double {
            val low = sorted[rank(count, 20)]
            val high = sorted[rank(count, 80)]
            var sum = 0.0
            var n = 0
            for (i in 0 until count) if (low == high || sorted[i] in low..high) {
                sum += sorted[i]
                n++
            }
            return sum / n
        }
    }
}
