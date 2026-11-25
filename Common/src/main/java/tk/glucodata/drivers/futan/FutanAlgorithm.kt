package tk.glucodata.drivers.futan

import kotlin.math.abs
import kotlin.math.pow

class FutanAlgorithm {
    private val state = FutanTables.grid.copyOf()
    private val scratch = DoubleArray(151)
    private var window = FloatArray(12) { 31.5f }
    private var kalmanX = 0f
    private var kalmanP = 0f

    fun beginSequence() {
        window = FloatArray(12) { 31.5f }
        kalmanX = 0f
        kalmanP = 0f
    }

    fun resetAll() {
        FutanTables.grid.copyInto(state)
        beginSequence()
    }

    data class Snapshot(
        val state: DoubleArray,
        val window: FloatArray,
        val kalmanX: Float,
        val kalmanP: Float,
    )

    fun snapshot(): Snapshot = Snapshot(state.copyOf(), window.copyOf(), kalmanX, kalmanP)

    fun restore(snapshot: Snapshot) {
        snapshot.state.copyInto(state)
        snapshot.window.copyInto(window)
        kalmanX = snapshot.kalmanX
        kalmanP = snapshot.kalmanP
    }

    fun sequence(
        adc: FloatArray,
        temperatureC: Float,
        k: Float,
        b: Float,
        order: Int,
        p: Float = 1.1f
    ): Float {
        val work = k * p
        var pre = preprocess(adc)
        val ma1 = (pre - b) / work
        if (order >= 10) {
            if (ma1 < 1f) pre = work else if (ma1 > 30f) pre = work * 30f
        }
        for (i in 0 until 11) window[i] = window[i + 1]
        window[11] = temperatureC
        runSimu()
        val stat = (state[59] - 1.0).coerceIn(27.0, 38.0)
        val exp = 32.3f - stat.toFloat()
        val ratio = 1.0930000534057617f.pow(exp)
        val d = pre * ratio
        val m = (d - b) / work
        val e = updateKalman(order, m)
        return correctTrend(order, e)
    }

    private fun runSimu() {
        for (o in 1..11) {
            val prev = window[o - 1].toDouble()
            val cur = window[o].toDouble()
            for (i in 1..10) {
                val weight = i * 0.1
                val x = weight * cur + prev * (1.0 - weight)
                val increment = (37.0 - x) * 0.10327022375215146 * 0.1
                for (j in 0 until 151) scratch[j] = state[j] + increment
                val matrix = FutanTables.matrix
                var row = 0
                while (row < 151) {
                    val base = row * 151
                    var sum = 0.0
                    for (j in 0 until 151) sum += matrix[base + j] * scratch[j]
                    state[row] = sum
                    row++
                }
                state[0] = x
                state[150] = 37.0
            }
        }
    }

    private fun updateKalman(order: Int, value: Float): Float {
        if (order > 1) {
            val gain = kalmanP / (kalmanP + 1f)
            val next = kalmanX + gain * (value - kalmanX)
            kalmanP = 0.8f + (1f - gain) * kalmanP
            kalmanX = next
        } else {
            kalmanX = value
        }
        return kalmanX
    }

    private fun correctTrend(order: Int, value: Float): Float {
        if (order != 12) return value
        return when {
            value < 3f -> value + 1f
            value < 3.5f -> value + 0.7f
            value < 4f -> value + 0.5f
            else -> value
        }
    }

    private fun preprocess(values: FloatArray): Float {
        val filtered = FloatArray(values.size)
        var count = 0
        for (v in values) {
            if (v >= 0.5f && v < 50f && !v.isNaN()) {
                filtered[count++] = v
            }
        }
        if (count == 0) return 0f
        val mean = calcMean(filtered, count)
        val std = calcStd(filtered, count)
        if (std.toDouble() / (mean.toDouble() + 1e-6) < 0.025) return mean
        val second = FloatArray(count)
        var secondCount = 0
        for (i in 0 until count) {
            if (abs(filtered[i] - mean) < std) second[secondCount++] = filtered[i]
        }
        if (secondCount == 0) return mean
        val (slope, _) = linearFitting(second, secondCount)
        return if (abs(slope).toDouble() < 0.025) calcMean(second, secondCount)
        else (secondCount - 1).toFloat()
    }

    private fun calcMean(values: FloatArray, count: Int): Float {
        var sum = 0f
        for (i in 0 until count) sum += values[i]
        return sum / count.toFloat()
    }

    private fun calcStd(values: FloatArray, count: Int): Float {
        if (count < 1) return 0f
        var sum = 0f
        for (i in 0 until count) sum += values[i]
        val mean = sum / count.toFloat()
        var squares = 0f
        for (i in 0 until count) {
            val diff = values[i] - mean
            squares += diff * diff
        }
        return kotlin.math.sqrt(squares / count.toFloat())
    }

    private fun linearFitting(values: FloatArray, count: Int): Pair<Float, Float> {
        var sx2 = 0f
        var sxy = 0f
        var sy = 0f
        var sx = 0f
        for (i in 0 until count) {
            val x = i.toFloat()
            val y = values[i]
            sx2 += x * x
            sxy += x * y
            sy += y
            sx += x
        }
        val n = count.toFloat()
        val slope = (n * sxy - sy * sx) / (n * sx2 - sx * sx)
        val intercept = sy / n - (sx / n) * slope
        return slope to intercept
    }

    companion object {
        fun trend(records: List<Float>): Int {
            if (records.isEmpty()) return -1
            val n = records.size
            if (n < 3) return 0
            val delta = (records[n - 1] - records[n - 3]) / 10f
            if (abs(delta) < 0.055f) return 1
            if (delta > 0f) return if (delta <= 0.105f) 2 else 3
            return if (delta >= -0.105f) 4 else 5
        }
    }
}
