package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import kotlin.math.abs

class FutanAlgorithmTests {

    private fun fixture(): JSONObject {
        val stream = javaClass.getResourceAsStream("/futan/vectors.json")
            ?: throw AssertionError("vectors.json missing")
        return JSONObject(stream.bufferedReader().use { it.readText() })
    }

    @Test
    fun oracleVectorsReplaySequences() {
        val sequences = fixture().getJSONArray("sequences")
        val algorithm = FutanAlgorithm()
        var worst = 0f
        var checked = 0
        for (s in 0 until sequences.length()) {
            val seq = sequences.getJSONObject(s)
            val k = seq.getDouble("k").toFloat()
            val b = seq.getDouble("b").toFloat()
            val p = seq.getDouble("p").toFloat()
            val temp = seq.getDouble("temp").toFloat()
            algorithm.beginSequence()
            val steps = seq.getJSONArray("steps")
            for (t in 0 until steps.length()) {
                val step = steps.getJSONObject(t)
                val adc = step.getJSONArray("adc")
                val values = FloatArray(adc.length()) { adc.getDouble(it).toFloat() }
                val order = step.getInt("order")
                val got = algorithm.sequence(values, temp, k, b, order, p)
                val expected = step.getDouble("expected").toFloat()
                worst = maxOf(worst, abs(got - expected))
                assertEquals("seq=$s step=$t", expected, got, 5e-5f)
                checked++
            }
        }
        assertEquals(480, checked)
        assertTrue("worst=$worst", worst < 5e-5f)
    }

    @Test
    fun intermediateValuesMatchOracle() {
        val sequences = fixture().getJSONArray("sequences")
        val algorithm = FutanAlgorithm()
        for (s in 0 until sequences.length()) {
            val seq = sequences.getJSONObject(s)
            val k = seq.getDouble("k").toFloat()
            val b = seq.getDouble("b").toFloat()
            val p = seq.getDouble("p").toFloat()
            val temp = seq.getDouble("temp").toFloat()
            algorithm.beginSequence()
            val steps = seq.getJSONArray("steps")
            for (t in 0 until steps.length()) {
                val step = steps.getJSONObject(t)
                val adc = step.getJSONArray("adc")
                val values = FloatArray(adc.length()) { adc.getDouble(it).toFloat() }
                val order = step.getInt("order")
                val got = algorithm.sequence(values, temp, k, b, order, p)
                val field = if (order == 12) "mg11" else "me3"
                assertEquals("seq=$s step=$t", step.getDouble(field).toFloat(), got, 5e-5f)
            }
        }
    }

    @Test
    fun trendCodesFollowVendorThresholds() {
        assertEquals(-1, FutanAlgorithm.trend(emptyList()))
        assertEquals(0, FutanAlgorithm.trend(listOf(5f, 5f)))
        assertEquals(1, FutanAlgorithm.trend(listOf(5f, 5f, 5.2f)))
        assertEquals(2, FutanAlgorithm.trend(listOf(5f, 5f, 5.6f)))
        assertEquals(3, FutanAlgorithm.trend(listOf(5f, 5f, 6.2f)))
        assertEquals(4, FutanAlgorithm.trend(listOf(5f, 5f, 4.4f)))
        assertEquals(5, FutanAlgorithm.trend(listOf(5f, 5f, 3.9f)))
    }
}
