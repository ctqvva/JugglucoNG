/*
 * This file is part of JugglucoNG.
 *
 * JugglucoNG is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 */

package tk.glucodata.drivers.caresens.calibration

import kotlin.math.floor
import kotlin.math.abs
import kotlin.math.sqrt

/** Clock-gap sample generation recovered from black-box ADC and timestamp measurements. */
internal object CareSensAirRecordFill {
    data class Synthetic(val record: CareSensAirCalibration.Record, val sampleTimes: LongArray)

    fun count(step: Long): Int = if (step in 480 until 1380) (step.toInt() - 180) / 300 else 0

    fun blockMeans(adc: IntArray, means: DoubleArray) {
        val average = adc.average()
        var squared = 0.0
        for (value in adc) {
            val delta = value - average
            squared += delta * delta
        }
        val limit = 2.0 * sqrt(squared / (adc.size - 1))
        for (block in means.indices) {
            var sum = 0.0
            for (i in block * 10 until block * 10 + 10) {
                sum += if (abs(adc[i] - average) > limit) average else adc[i].toDouble()
            }
            means[block] = sum / 10
        }
    }

    fun synthesize(
        current: CareSensAirCalibration.Record,
        previousTime: Long,
        previousTemperature: Double,
        previousMeans: DoubleArray,
        count: Int,
    ): List<Synthetic> {
        val gap = (current.timeSeconds - previousTime).toInt()
        val firstInterval = gap - count * 300
        val firstOrigin = if (count == 1) 0 else maxOf(0, firstInterval - 290)
        val compressed = count > 1 || firstInterval < 300
        val earlier = previousMeans[0]
        val middle = previousMeans[1]
        val anchor = previousMeans[2]
        val currentMean = DoubleArray(1)
        blockMeans(current.adc, currentMean)
        val change = currentMean[0] - anchor
        val span = (gap - 200).toDouble()
        val slope = (span * ((earlier - anchor) - 6.4 * (middle - anchor)) + 69800.0 / span * change) /
            (440.0 * span + 69800.0)
        val cubicDenominator = 2.0 * span * span * span

        return List(count) { index ->
            val time = firstInterval + index * 300
            val sampleTimes = LongArray(CareSensAirCalibration.SAMPLES)
            val adc = IntArray(CareSensAirCalibration.SAMPLES) { sample ->
                val offset = if (index == 0 && compressed) {
                    firstOrigin + (sample + 1) * (firstInterval - firstOrigin) / 30.0
                } else {
                    time - 290.0 + sample * 10
                }
                sampleTimes[sample] = previousTime + floor(offset + 0.5).toLong()
                val u = offset + 50.0
                val cubic = u * u * (3 * span - u) / cubicDenominator
                val value = anchor + change * cubic + slope * (u - span * cubic)
                // The reference adds one half, truncates and stores the low 16 bits.
                (value + 0.5).toInt() and 0xffff
            }
            val temperature = (previousTemperature * (gap - time) + current.temperatureC * time) / gap
            val hundredths = Math.rint(temperature * 1.0e12) / 1.0e10
            val roundedTemperature = (hundredths + 0.5).toInt() / 100.0
            Synthetic(CareSensAirCalibration.Record(current.sequence, previousTime + time, adc, roundedTemperature), sampleTimes)
        }
    }
}
