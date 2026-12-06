/*
 * This file is part of JugglucoNG.
 *
 * JugglucoNG is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 */

package tk.glucodata.drivers.caresens.calibration

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Compares recorded vendor output against a Kotlin takeover for the fixture tests. */
object CareSensAirOpenCalibrationShadow {
    private const val OUTPUT_SIZE = 155

    data class Comparison(
        val compared: Boolean,
        val matches: Boolean,
        val detail: String,
    )

    private fun close(actual: Double, expected: Double): Boolean =
        actual == expected || (actual.isNaN() && expected.isNaN()) ||
            (actual.isFinite() && expected.isFinite() && abs(actual - expected) <= 1e-6)

    private fun eligible(error: Int, glucose: Double) = error == 0 && glucose > 35.0 && glucose < 505.0

    fun compare(device: ByteArray, vendorState: ByteArray, input: ByteArray, outputs: ByteArray, count: Int): Comparison {
        if (count !in 1..4 || outputs.size < count * OUTPUT_SIZE) {
            return Comparison(false, false, "invalid or missing vendor outputs (count=$count, bytes=${outputs.size})")
        }
        val parameters = CareSensAirFactoryParameters.fromDeviceBlock(device)
        val i = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN)
        val record = CareSensAirCalibration.Record(
            i.getShort(0).toInt() and 0xffff,
            i.getInt(2).toLong() and 0xffffffffL,
            IntArray(CareSensAirCalibration.SAMPLES) { i.getShort(6 + 2 * it).toInt() and 0xffff },
            i.getDouble(66),
        )
        // The app consumes the newest output. The engine processes the fills
        // internally and exposes the final result and its history.
        val o = ByteBuffer.wrap(outputs).order(ByteOrder.LITTLE_ENDIAN)
        val last = (count - 1) * OUTPUT_SIZE
        val vendorGlucose = o.getDouble(last + 68)
        val vendorTrend = o.getDouble(last + 76)
        val vendorError = o.getShort(last + 151).toInt() and 0xffff
        val vendorType = o.get(last + 154).toInt() and 0xff
        val state = CareSensAirVendorState.read(vendorState, parameters)
        val before = state.count
        val got = CareSensAirCalibration(parameters, state).process(record)
        val at = "seq ${record.sequence}"
        if (!got.exact) return Comparison(false, false, "$at: engine has unresolved fill state")
        val problems = buildList {
            val engineCount = maxOf(1, state.count - before)
            if (count != engineCount) add("output count vendor=$count engine=$engineCount")
            val vendorSequence = o.getShort(last + 2).toInt() and 0xffff
            if (vendorSequence != got.sequenceFinal) add("final sequence vendor=$vendorSequence engine=${got.sequenceFinal}")
            if (vendorType != got.dataType) add("data type vendor=$vendorType engine=${got.dataType}")
            if (vendorError != got.errorCode) add("raw error vendor=$vendorError engine=${got.errorCode}")
            val vendorEligible = eligible(vendorError, vendorGlucose)
            val engineEligible = got.dataType != 2 && eligible(got.errorCode, got.glucose)
            if (vendorEligible != engineEligible) add("publication eligibility vendor=$vendorEligible engine=$engineEligible")
            if (vendorType != 2 && vendorError and CareSensAirCalibration.ERROR_PARAMETERS == 0) {
                val vendorOriginal = o.getShort(last).toInt() and 0xffff
                if (vendorOriginal != got.sequenceOriginal) add("raw sequence vendor=$vendorOriginal engine=${got.sequenceOriginal}")
                val vendorTime = o.getInt(last + 4).toLong() and 0xffffffffL
                if (vendorTime != got.timeSeconds) add("time vendor=$vendorTime engine=${got.timeSeconds}")
                if (!close(vendorGlucose, got.glucose)) add("glucose vendor=$vendorGlucose engine=${got.glucose}")
                if (!close(vendorTrend, got.trend)) add("trend vendor=$vendorTrend engine=${got.trend}")
                for (i in got.history.indices) {
                    val sequence = o.getShort(last + 91 + 2 * i).toInt() and 0xffff
                    val glucose = o.getDouble(last + 103 + 8 * i)
                    if (sequence != got.historySequence[i] || !close(glucose, got.history[i])) {
                        add("history[$i] vendor=$sequence/$glucose engine=${got.historySequence[i]}/${got.history[i]}")
                    }
                }
            }
        }
        return if (problems.isEmpty()) Comparison(true, true, "$at matches")
        else Comparison(true, false, "$at differs: ${problems.joinToString()}")
    }
}
