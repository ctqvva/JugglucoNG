package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import kotlin.math.abs

class FutanAlgorithmTests {

    private fun resource(name: String): JSONObject {
        val stream = javaClass.getResourceAsStream("/futan/$name")
            ?: throw AssertionError("$name missing")
        return JSONObject(stream.bufferedReader().use { it.readText() })
    }

    private fun replay(name: String, expectedCount: Int): Float {
        val sequences = resource(name).getJSONArray("sequences")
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
                assertEquals("seq=$s step=$t order=$order got=$got expected=$expected", expected, got, 5e-5f)
                checked++
            }
        }
        assertEquals(expectedCount, checked)
        return worst
    }

    @Test
    fun oracleVectorsReplaySequences() {
        val worst = replay("vectors.json", 480)
        assertTrue("worst=$worst", worst < 5e-5f)
    }

    @Test
    fun oracleLongVectorsReplaySequences() {
        val worst = replay("vectors-long.json", 2400)
        assertTrue("worst=$worst", worst < 5e-5f)
    }

    @Test
    fun oracleOrderSweepReplaySequences() {
        val worst = replay("vectors-orders.json", 5600)
        assertTrue("worst=$worst", worst < 5e-5f)
    }

    @Test
    fun oracleContiguousReplayCoversEveryValidatedOrder() {
        val worst = replay("vectors-contiguous.json", 8088)
        assertTrue("worst=$worst", worst < 5e-5f)
    }

    @Test
    fun oracleLevelSweepReplaySequences() {
        val worst = replay("vectors-levels.json", 6920)
        assertTrue("worst=$worst", worst < 5e-5f)
    }

    @Test
    fun intermediateValuesMatchOracle() {
        val sequences = resource("vectors.json").getJSONArray("sequences")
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
                val field = if (order >= 12) "mg11" else "me3"
                assertEquals("seq=$s step=$t", step.getDouble(field).toFloat(), got, 5e-5f)
            }
        }
    }

    @Test
    fun highSlopeAndEdgeCasesMatchNativePreprocessOracle() {
        val root = resource("high-slope-oracle.json")
        val hsCases = root.getJSONArray("high_slope_cases")
        assertEquals(19, hsCases.length())
        for (i in 0 until hsCases.length()) {
            val c = hsCases.getJSONObject(i)
            val adcJson = c.getJSONArray("adc")
            val adc = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() }
            val got = FutanAlgorithm.preprocessAdc(adc)
            val expectedV2110 = c.getDouble("expected_v2110").toFloat()
            val expectedV2116 = c.getDouble("expected_v2116").toFloat()
            assertEquals("id=${c.getString("id")} v2110", expectedV2110, got, 1e-5f)
            assertEquals("id=${c.getString("id")} v2116", expectedV2116, got, 1e-5f)
        }
        val edgeCases = root.getJSONArray("edge_cases")
        assertTrue(edgeCases.length() >= 5)
        for (i in 0 until edgeCases.length()) {
            val c = edgeCases.getJSONObject(i)
            val adcJson = c.getJSONArray("adc")
            val adc = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() }
            val got = FutanAlgorithm.preprocessAdc(adc)
            val expected = c.getDouble("expected_v2116").toFloat()
            assertEquals("edge=${c.getString("id")}", expected, got, 1e-5f)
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
