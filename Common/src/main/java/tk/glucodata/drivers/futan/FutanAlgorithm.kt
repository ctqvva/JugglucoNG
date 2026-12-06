package tk.glucodata.drivers.futan

import kotlin.math.abs
import kotlin.math.pow

class FutanAlgorithm {
    private val state = FutanTables.grid.copyOf()
    private val scratch = DoubleArray(151)
    private var window = FloatArray(12) { 31.5f }
    private var kalmanX = 0f
    private var kalmanP = 0f
    private var gEnabled = true
    private val gBuf = FloatArray(5)
    private var gV2 = 0f
    private var gV3 = 0
    private var gV4 = 0f
    private var gV5 = 0
    private var gV6 = 0
    private var gV7 = 0
    private var gV8 = 0
    private var gV9 = 0
    private var gV10 = 0f
    private var gV11 = 0f
    private var gV12 = 0f
    private var gV13 = 100f

    fun beginSequence() {
        window = FloatArray(12) { 31.5f }
        kalmanX = 0f
        kalmanP = 0f
        gEnabled = true
        gBuf.fill(0f)
        gV2 = 0f
        gV3 = 0
        gV4 = 0f
        gV5 = 0
        gV6 = 0
        gV7 = 0
        gV8 = 0
        gV9 = 0
        gV10 = 0f
        gV11 = 0f
        gV12 = 0f
        gV13 = 100f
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
        val gEnabled: Boolean,
        val gBuf: FloatArray,
        val gV2: Float,
        val gV3: Int,
        val gV4: Float,
        val gV5: Int,
        val gV6: Int,
        val gV7: Int,
        val gV8: Int,
        val gV9: Int,
        val gV10: Float,
        val gV11: Float,
        val gV12: Float,
        val gV13: Float,
    )

    fun snapshot(): Snapshot = Snapshot(
        state.copyOf(), window.copyOf(), kalmanX, kalmanP, gEnabled, gBuf.copyOf(),
        gV2, gV3, gV4, gV5, gV6, gV7, gV8, gV9, gV10, gV11, gV12, gV13,
    )

    fun restore(snapshot: Snapshot) {
        snapshot.state.copyInto(state)
        snapshot.window.copyInto(window)
        kalmanX = snapshot.kalmanX
        kalmanP = snapshot.kalmanP
        gEnabled = snapshot.gEnabled
        snapshot.gBuf.copyInto(gBuf)
        gV2 = snapshot.gV2
        gV3 = snapshot.gV3
        gV4 = snapshot.gV4
        gV5 = snapshot.gV5
        gV6 = snapshot.gV6
        gV7 = snapshot.gV7
        gV8 = snapshot.gV8
        gV9 = snapshot.gV9
        gV10 = snapshot.gV10
        gV11 = snapshot.gV11
        gV12 = snapshot.gV12
        gV13 = snapshot.gV13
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
        return moduleG(order, e)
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

    private fun moduleG(order: Int, value: Float): Float {
        if (!gEnabled) return value
        for (i in 0..3) gBuf[i] = gBuf[i + 1]
        gBuf[4] = value
        if (order > 5) {
            if (gV12 < value) gV12 = value
            if (value < gV13) gV13 = value
            var result = if (((order - 12).toLong() and 0xffffffffL) ushr 6 < 9) {
                moduleGInner(order, value)
            } else {
                value
            }
            if (order == 180) {
                val disabled = if (gV12 < 9f) gV13.toDouble() > 3.9 else gV13.toDouble() > 3.0
                if (disabled) gEnabled = false
            } else if (order in 588..600) {
                if (gV4.toDouble() > 1e-6) gV4 *= 0.9f
                if (gV2.toDouble() < -1e-6) gV2 *= 0.9f
                result = gV4 + result / (gV2 + 1f)
            }
            if (order == 600) gEnabled = false
            val previous = gV11
            if (previous > 0f &&
                ((result - previous).toDouble() + 1e-6) / (previous.toDouble() + 1e-6) > 0.3 &&
                (result - value).toDouble() > 2.0
            ) {
                result = (result + previous) * 0.5f
            }
            gV11 = result
            return result
        }
        gV11 = value
        return value
    }

    private fun moduleGInner(order: Int, value: Float): Float {
        var v2 = gV2
        var v4 = gV4
        val v6 = gV6
        val v10 = gV10
        var fitted = v2 + 1f
        if (v6 == 0) {
            if (value < 3.5f) {
                if (v10 < 0.4f) {
                    gV2 = -0.2f
                    v2 = -0.2f
                }
            } else if (value.toDouble() < 4.4) {
                val chosen = if (value.toDouble() < 3.9) -0.1f else -0.05f
                if (v10 < 0.4f) {
                    gV2 = chosen
                    v2 = chosen
                }
            }
            if (v2.toDouble() < -1e-6) {
                gV6 = 0
                gV3 = 1
            }
        }
        fitted = v4 + value / fitted
        val i2 = gV3
        val i3 = if (i2 == 1) gV8 else i2
        if (i2 == 1 && i3 == 0) {
            when {
                fitted < 3f -> {
                    v4 += 1f
                    fitted += 1f
                }
                fitted < 3.5f -> {
                    v4 += 0.7f
                    fitted += 0.7f
                }
                fitted < 4f -> {
                    v4 += 0.5f
                    fitted += 0.5f
                }
            }
            if (fitted > 5.5f && v4 > 1.5f) v4 = 1.5f
            if (fitted.toDouble() > 7.8 && v4 > 1f) v4 = 1f
            gV4 = v4
            if (v4.toDouble() > 1e-6) gV5 = 1
        }
        var low = gBuf[0]
        var high = gBuf[0]
        var lowCount = 0
        for (i in 0 until 4) {
            val item = if (i == 3) value else gBuf[i + 1]
            if (item < low) low = item
            if (item > high) high = item
        }
        if (value < low) low = value
        if (value > high) high = value
        for (item in gBuf) if (item <= 4.5f) lowCount++
        val stable = v6 == 0 && order > 144 &&
            gBuf.all { it > 4.5f && it <= 7.7f } && value > 4.5f && value <= 7.7f &&
            (high - low).toDouble() < 0.15 && gV3 == 1
        if (stable) {
            gV6 = 1
            gV3 = 0
            gV7 = order
            gV8 = 1
            gV9 = order
        } else if (order >= 145 && lowCount >= 3 && v6 == 1) {
            v4 += 0.3f
            gV6 = 0
            gV7 = order
            gV8 = 0
            gV9 = order
        }
        if (gV8 == 1) {
            v4 *= 0.95f
            if (order - gV9 > 24) v4 = 0f
        }
        if (gV6 == 1) {
            v2 *= 0.95f
            if (order - gV7 > 24) v2 = 0f
        }
        gV4 = v4
        gV2 = v2
        if (v4 > 2f) gV4 = 2f
        return fitted
    }

    private fun preprocess(values: FloatArray): Float = preprocessAdc(values)

    companion object {
        fun preprocessAdc(values: FloatArray): Float {
            if (values.isEmpty()) return 0f
            val filtered = FloatArray(values.size)
            var count = 0
            for (v in values) {
                if (v > 0.5f && v < 50f) {
                    filtered[count++] = v
                }
            }
            if (count == 0) {
                return if (values[values.size - 1] >= 50f) 50f else 0f
            }
            val mean = calcMean(filtered, count)
            val std = calcStd(filtered, count)
            if ((std.toDouble() / (mean.toDouble() + 1e-6)).toFloat() < 0.025f) return mean
            val second = FloatArray(count)
            var secondCount = 0
            for (i in 0 until count) {
                if (abs(filtered[i] - mean) < std) second[secondCount++] = filtered[i]
            }
            if (secondCount == 0) return 0f
            val (slope, intercept) = linearFitting(second, secondCount)
            if (abs(slope) <= 0.025f) return calcMean(second, secondCount)
            val fitted = slope * (secondCount - 1).toFloat() + intercept
            return if (fitted < 1f || !(fitted <= 50f)) second[secondCount - 1] else fitted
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
