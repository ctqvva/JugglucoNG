package tk.glucodata.drivers.futan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FutanAlgorithmStateTests {

    private fun firstSequence(): JSONObject {
        val stream = javaClass.getResourceAsStream("/futan/vectors.json")
            ?: throw AssertionError("vectors.json missing")
        return JSONObject(stream.bufferedReader().use { it.readText() }).getJSONArray("sequences").getJSONObject(0)
    }

    private fun steps(): org.json.JSONArray = firstSequence().getJSONArray("steps")

    private fun applyStep(algorithm: FutanAlgorithm, index: Int): Float {
        val step = steps().getJSONObject(index)
        val adc = step.getJSONArray("adc")
        val values = FloatArray(adc.length()) { adc.getDouble(it).toFloat() }
        return algorithm.sequence(
            values,
            firstSequence().getDouble("temp").toFloat(),
            firstSequence().getDouble("k").toFloat(),
            firstSequence().getDouble("b").toFloat(),
            step.getInt("order"),
            firstSequence().getDouble("p").toFloat(),
        )
    }

    @Test
    fun snapshotRoundTripResumesExactlyWhereItLeftOff() {
        val uninterrupted = FutanAlgorithm()
        val before = FloatArray(5) { applyStep(uninterrupted, it) }
        val saved = FutanAlgorithmStateCodec.SavedState(5, uninterrupted.snapshot())
        val encoded = FutanAlgorithmStateCodec.encode(saved)
        val decoded = FutanAlgorithmStateCodec.decode(encoded)
        assertNotNull(decoded)

        val resumed = FutanAlgorithm()
        resumed.restore(decoded!!.snapshot)
        val after = FloatArray(7) { index ->
            val value = applyStep(resumed, index + 5)
            assertEquals("resumed step=${index + 5}", applyStep(uninterrupted, index + 5), value, 0f)
            value
        }
        assertTrue(before.all { it > 0f })
        assertTrue(after.all { it > 0f })
        assertEquals(5, decoded.lastOrder)
    }

    @Test
    fun malformedEncodedStateIsRejected() {
        assertNull(FutanAlgorithmStateCodec.decode(""))
        assertNull(FutanAlgorithmStateCodec.decode("not-base64"))
        assertNull(FutanAlgorithmStateCodec.decode("RlRBUw=="))
    }

    @Test
    fun nonFiniteSnapshotIsRejected() {
        val snapshot = FutanAlgorithm().snapshot()
        snapshot.state[60] = Double.NaN
        val encoded = FutanAlgorithmStateCodec.encode(FutanAlgorithmStateCodec.SavedState(12, snapshot))
        assertNull(FutanAlgorithmStateCodec.decode(encoded))
    }

    @Test
    fun snapshotDifferencesAreWithinFixtureTolerance() {
        val sequence = firstSequence()
        val algorithm = FutanAlgorithm()
        var worst = 0f
        for (i in 0 until steps().length()) {
            val step = steps().getJSONObject(i)
            val adc = step.getJSONArray("adc")
            val values = FloatArray(adc.length()) { adc.getDouble(it).toFloat() }
            val got = algorithm.sequence(
                values,
                sequence.getDouble("temp").toFloat(),
                sequence.getDouble("k").toFloat(),
                sequence.getDouble("b").toFloat(),
                step.getInt("order"),
                sequence.getDouble("p").toFloat(),
            )
            worst = maxOf(worst, abs(got - step.getDouble("expected").toFloat()))
        }
        assertTrue("worst=$worst", worst < 5e-5f)
    }
}
