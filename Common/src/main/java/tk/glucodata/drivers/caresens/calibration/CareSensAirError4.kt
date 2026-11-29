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
    fun update(
        state: CareSensAirCalibrationState,
        sequence: Int,
        consecutive: Boolean,
        rawMax: Double,
        current5Min: Double,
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
        val relativeLoss = state.relativeCurrentLoss.update(sequence, current5Min, state.delaySequence)
        state.lowError = CareSensAirDetectorLatch.consecutive(
            state.lowError, lowCurrent || relativeLoss, consecutive, accepted = true,
        )
    }

    fun reject(state: CareSensAirCalibrationState) {
        state.lowError = false
        state.lowRawCount = 0
        state.lowRawTrigger = false
        state.relativeCurrentLoss.clearTrigger()
    }
}

/** Error-4 condition 1, using the ordinary five-minute current before correction. */
internal class CareSensAirRelativeCurrentLoss {
    private val currents = DoubleArray(5)
    private val ranges = DoubleArray(5)
    // Aligned with the shared accepted sequence history in delaySequence.
    private val minima = DoubleArray(24) { Double.NaN }
    var triggered = false
        private set

    fun update(sequence: Int, current: Double, priorSequences: IntArray): Boolean {
        val previousMinimum = minima.last()
        val range = if (previousMinimum.isNaN()) Double.NaN else current - currents.last()
        triggered = sequence >= 865 && (1..3).all { sequence - priorSequences[24 - it] in 0..3 } &&
            droppedAgainstReference(sequence, current, range, priorSequences)

        push(currents, current)
        push(ranges, range)
        push(minima, if (previousMinimum.isNaN()) current else min(previousMinimum, current))
        return triggered
    }

    private fun droppedAgainstReference(sequence: Int, current: Double, range: Double, priorSequences: IntArray): Boolean {
        val referenceIndex = priorSequences.indexOfLast { it <= sequence - 24 }
        val reference = if (referenceIndex < 0 || priorSequences[referenceIndex] == 0) 0.0 else minima[referenceIndex]
        val limit = rounded(reference)
        if (!(rounded(current) <= limit)) return false
        var recent = 0
        for (i in 1..currents.size) if (sequence - priorSequences[24 - i] in 0..5) recent++
        var drops = if (rounded(range) <= -1.0e10) 1 else 0
        for (i in currents.size - recent until currents.size) {
            if (!(rounded(currents[i]) <= limit)) return false
            if (rounded(ranges[i]) <= -1.0e10) drops++
        }
        return drops >= 2
    }

    private fun rounded(value: Double): Double = CareSensAirDelayFlag.roundAwayFromZero(value * 1.0e10)

    fun clearTrigger() {
        triggered = false
    }

    fun write(output: DataOutputStream) {
        currents.forEach(output::writeDouble)
        ranges.forEach(output::writeDouble)
        minima.forEach(output::writeDouble)
    }

    fun read(input: DataInputStream) {
        for (i in currents.indices) currents[i] = input.readDouble()
        for (i in ranges.indices) ranges[i] = input.readDouble()
        for (i in minima.indices) minima[i] = input.readDouble()
    }

    fun restoreVendor(block: ByteBuffer, hasHistory: Boolean) {
        if (!hasHistory) return
        // curr_avg_arr[865], err4_range_prev[51] and err4_min_prev[289], newest last.
        for (i in currents.indices) currents[i] = block.getDouble(3936 + 8 * (865 - currents.size + i))
        for (i in ranges.indices) ranges[i] = block.getDouble(45528 + 8 * (51 - ranges.size + i))
        for (i in minima.indices) minima[i] = block.getDouble(43216 + 8 * (289 - minima.size + i))
    }

    private fun push(history: DoubleArray, value: Double) {
        System.arraycopy(history, 1, history, 0, history.lastIndex)
        history[history.lastIndex] = value
    }
}
