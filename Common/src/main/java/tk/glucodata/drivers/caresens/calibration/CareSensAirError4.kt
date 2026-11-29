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
import kotlin.math.min

internal object CareSensAirError4 {
    fun startRecord(
        state: CareSensAirCalibrationState,
        sequence: Int,
        consecutive: Boolean,
        rawMax: Double,
        current5Min: Double,
        glucose: Double,
        slope100: Float,
    ) {
        if (!consecutive) state.lowRawCount = 0
        System.arraycopy(state.lowRawMax, 1, state.lowRawMax, 0, 3)
        state.lowRawMax[3] = rawMax
        state.lowRawCount = min(4, state.lowRawCount + 1)
        var highest = Double.NEGATIVE_INFINITY
        for (v in state.lowRawMax) if (v > highest) highest = v
        val ratio = highest / slope100.toDouble()
        // Condition 0: signal stays below both limits for four consecutive accepted records.
        val lowCurrent = state.lowRawCount == 4 &&
            if (sequence < 865) highest < 0.5 && ratio < 0.1 else highest < 0.7 && ratio < 0.2
        state.lowRawTrigger = lowCurrent
        state.relativeCurrentLoss.startRecord(
            sequence, current5Min, CareSensAirDelayFlag.roundAwayFromZero(glucose),
            state.delaySequence, state.delayGlucose,
        )
    }

    fun finishRecord(state: CareSensAirCalibrationState, consecutive: Boolean, delayFlag: Boolean) {
        state.relativeCurrentLoss.finishRecord(delayFlag)
        state.lowError = CareSensAirDetectorLatch.consecutive(
            state.lowError, state.lowRawTrigger || state.relativeCurrentLoss.conditions != 0,
            consecutive, accepted = true,
        )
    }

    fun reject(state: CareSensAirCalibrationState) {
        state.lowError = false
        state.lowRawCount = 0
        state.lowRawTrigger = false
        state.relativeCurrentLoss.clearTrigger()
    }
}

/** Error-4 conditions 1–4, using the ordinary five-minute current before correction. */
internal class CareSensAirRelativeCurrentLoss {
    private val currents = DoubleArray(11) { Double.NaN }
    private val ranges = DoubleArray(23)
    private val minima = DoubleArray(36) { Double.NaN }
    private val minimumDifferences = DoubleArray(23) { Double.NaN }
    private val delayFlags = BooleanArray(9)
    // Complements the 24 sequences shared with the delay detector.
    private val olderSequences = IntArray(12)
    var conditions = 0
        private set
    val triggered: Boolean
        get() = (conditions and 2) != 0

    fun startRecord(
        sequence: Int,
        current: Double,
        glucose: Double,
        priorSequences: IntArray,
        priorGlucose: DoubleArray,
    ) {
        val previousMinimum = minima.last()
        val range = if (previousMinimum.isNaN()) Double.NaN else current - currents.last()
        conditions = if (sequence >= 865 && (1..3).all { sequence - priorSequences[24 - it] in 0..3 }) {
            val reference = historicalMinimum(sequence - 24, priorSequences)
            val condition1 = droppedAgainstReference(sequence, current, range, priorSequences, reference)
            val prior11 = recentCount(sequence, priorSequences, 11)
            val condition2 = prior11 >= 9 && currentsWithin(current, prior11, 0.5 * reference) &&
                fewerThanSixMinimumDrops(sequence, priorSequences)
            val condition3 = prior11 >= 9 &&
                currentsWithin(current, prior11, 0.3 * historicalMinimum(sequence - 36, priorSequences))
            val prior9 = recentCount(sequence, priorSequences, 9)
            // This is a candidate until the current record's raw delay flag is known.
            val condition4 = prior9 >= 7 && (delayFlags.size - prior9 until delayFlags.size).all { delayFlags[it] } &&
                currentsWithin(current, prior9, 0.5 * reference) &&
                glucoseSum(glucose, priorGlucose, prior9) < 200.0 &&
                (range < -1.0 || (1..ranges.size).any { offset ->
                    sequence - priorSequences[24 - offset] in 0..23 && ranges[ranges.size - offset] < -1.0
                })
            (if (condition1) 2 else 0) or (if (condition2) 4 else 0) or
                (if (condition3) 8 else 0) or (if (condition4) 16 else 0)
        } else 0

        val minimum = if (previousMinimum.isNaN()) current else min(previousMinimum, current)
        push(currents, current)
        push(ranges, range)
        push(minima, minimum)
        // The first accepted record has no prior minimum to lower.
        push(minimumDifferences, if (previousMinimum.isNaN()) 0.0 else minimum - previousMinimum)
        olderSequences.copyInto(olderSequences, startIndex = 1)
        olderSequences[olderSequences.lastIndex] = priorSequences[0]
    }

    fun finishRecord(delayFlag: Boolean) {
        if (!delayFlag) conditions = conditions and 16.inv()
        delayFlags.copyInto(delayFlags, startIndex = 1)
        delayFlags[delayFlags.lastIndex] = delayFlag
    }

    private fun historicalMinimum(target: Int, priorSequences: IntArray): Double {
        val recent = priorSequences.indexOfLast { it <= target }
        if (recent >= 0) return if (priorSequences[recent] == 0) 0.0 else minima[olderSequences.size + recent]
        val older = olderSequences.indexOfLast { it <= target }
        return if (older < 0 || olderSequences[older] == 0) 0.0 else minima[older]
    }

    private fun fewerThanSixMinimumDrops(sequence: Int, priorSequences: IntArray): Boolean {
        var drops = 0
        for (offset in 1..minimumDifferences.size) {
            if (sequence - priorSequences[24 - offset] !in 12..23) continue
            val difference = minimumDifferences[minimumDifferences.size - offset]
            // Pre-format-9 checkpoints lack this history.
            if (difference.isNaN()) return false
            if (difference < 0.0 && ++drops == 6) return false
        }
        return true
    }

    private fun recentCount(sequence: Int, priorSequences: IntArray, steps: Int): Int =
        (24 - steps until 24).count { sequence - priorSequences[it] in 0..steps }

    private fun currentsWithin(current: Double, priorCount: Int, limit: Double): Boolean =
        current <= limit && (currents.size - priorCount until currents.size).all { currents[it] <= limit }

    private fun glucoseSum(current: Double, previous: DoubleArray, priorCount: Int): Double {
        var sum = 0.0
        for (index in previous.size - priorCount until previous.size) sum += previous[index]
        return sum + current
    }

    private fun droppedAgainstReference(
        sequence: Int, current: Double, range: Double, priorSequences: IntArray, reference: Double,
    ): Boolean {
        val limit = rounded(reference)
        if (!(rounded(current) <= limit)) return false
        var recent = 0
        for (i in 1..5) if (sequence - priorSequences[24 - i] in 0..5) recent++
        var drops = if (rounded(range) <= -1.0e10) 1 else 0
        for (offset in 1..recent) {
            if (!(rounded(currents[currents.size - offset]) <= limit)) return false
            if (rounded(ranges[ranges.size - offset]) <= -1.0e10) drops++
        }
        return drops >= 2
    }

    private fun rounded(value: Double): Double = CareSensAirDelayFlag.roundAwayFromZero(value * 1.0e10)

    fun clearTrigger() {
        conditions = 0
    }

    fun write(output: DataOutputStream) {
        for (i in currents.size - 5 until currents.size) output.writeDouble(currents[i])
        for (i in ranges.size - 5 until ranges.size) output.writeDouble(ranges[i])
        for (i in minima.size - 24 until minima.size) output.writeDouble(minima[i])
    }

    fun read(input: DataInputStream) {
        for (i in currents.size - 5 until currents.size) currents[i] = input.readDouble()
        for (i in ranges.size - 5 until ranges.size) ranges[i] = input.readDouble()
        for (i in minima.size - 24 until minima.size) minima[i] = input.readDouble()
    }

    fun writeExtended(output: DataOutputStream) {
        for (i in 0 until currents.size - 5) output.writeDouble(currents[i])
        for (i in 0 until ranges.size - 5) output.writeDouble(ranges[i])
        for (i in 0 until minima.size - 24) output.writeDouble(minima[i])
        minimumDifferences.forEach(output::writeDouble)
        olderSequences.forEach(output::writeInt)
        delayFlags.forEach(output::writeBoolean)
    }

    fun readExtended(input: DataInputStream) {
        for (i in 0 until currents.size - 5) currents[i] = input.readDouble()
        for (i in 0 until ranges.size - 5) ranges[i] = input.readDouble()
        for (i in 0 until minima.size - 24) minima[i] = input.readDouble()
        for (i in minimumDifferences.indices) minimumDifferences[i] = input.readDouble()
        for (i in olderSequences.indices) olderSequences[i] = input.readInt()
        for (i in delayFlags.indices) delayFlags[i] = input.readBoolean()
    }

    fun restoreVendor(block: ByteBuffer, hasHistory: Boolean) {
        if (!hasHistory) return
        // curr_avg_arr[865], err4_range_prev[51] and err4_min_prev[289], newest last.
        for (i in currents.indices) currents[i] = block.getDouble(3936 + 8 * (865 - currents.size + i))
        for (i in ranges.indices) ranges[i] = block.getDouble(45528 + 8 * (51 - ranges.size + i))
        for (i in minima.indices) minima[i] = block.getDouble(43216 + 8 * (289 - minima.size + i))
        for (i in minimumDifferences.indices) {
            val difference = block.getDouble(45936 + 8 * (289 - minimumDifferences.size + i))
            minimumDifferences[i] = if (difference.isNaN()) 0.0 else difference
        }
        for (i in olderSequences.indices) {
            olderSequences[i] = block.getShort(1610 + 2 * (865 - minima.size + i)).toInt() and 0xffff
        }
        for (i in delayFlags.indices) delayFlags[i] = block.get(48248 + 576 - delayFlags.size + i) != 0.toByte()
    }

    private fun push(history: DoubleArray, value: Double) {
        System.arraycopy(history, 1, history, 0, history.lastIndex)
        history[history.lastIndex] = value
    }

    companion object {
        const val EXTENDED_BYTES = (6 + 18 + 12 + 23) * Double.SIZE_BYTES + 12 * Int.SIZE_BYTES + 9
    }
}
