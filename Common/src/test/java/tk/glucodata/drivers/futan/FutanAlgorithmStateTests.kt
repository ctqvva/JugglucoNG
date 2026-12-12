package tk.glucodata.drivers.futan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class FutanAlgorithmStateTests {

    private fun capturedRoot(): JSONObject {
        val stream = javaClass.getResourceAsStream("/futan/v2116-captured-oracle.json")
            ?: throw AssertionError("v2116-captured-oracle.json missing")
        return JSONObject(stream.bufferedReader().use { it.readText() })
    }

    private fun applyCapturedStep(root: JSONObject, algorithm: FutanAlgorithm, index: Int): Float {
        val rec = root.getJSONArray("records").getJSONObject(index)
        val adcJson = rec.getJSONArray("adc")
        val values = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() }
        return algorithm.sequence(
            values,
            rec.getDouble("temp").toFloat(),
            root.getDouble("k").toFloat(),
            root.getDouble("b").toFloat(),
            rec.getInt("order") + 1,
            root.getDouble("p").toFloat(),
        )
    }

    @Test
    fun snapshotRoundTripResumesBitIdenticallyAcrossWarmupModuleGAndModuleJ() {
        val root = capturedRoot()
        for (checkpoint in listOf(5, 11, 50, 200)) {
            val uninterrupted = FutanAlgorithm()
            for (i in 0..checkpoint) applyCapturedStep(root, uninterrupted, i)

            val saved = FutanAlgorithmStateCodec.SavedState(checkpoint, uninterrupted.snapshot())
            val encoded = FutanAlgorithmStateCodec.encode(saved)
            val decoded = FutanAlgorithmStateCodec.decode(encoded)
            assertNotNull("checkpoint=$checkpoint decode failed", decoded)
            assertEquals(checkpoint, decoded!!.lastOrder)

            val resumed = FutanAlgorithm()
            resumed.restore(decoded.snapshot)
            for (i in (checkpoint + 1) until minOf(checkpoint + 40, 450)) {
                val expected = applyCapturedStep(root, uninterrupted, i)
                val got = applyCapturedStep(root, resumed, i)
                assertEquals("checkpoint=$checkpoint step=$i", expected, got, 0f)
                assertEquals(uninterrupted.lastAbnormalFlag, resumed.lastAbnormalFlag)
                assertEquals(uninterrupted.lastSensorInvalidFlag, resumed.lastSensorInvalidFlag)
            }
        }
    }

    @Test
    fun initialSnapshotWithNanPredictionBufferRoundTripsCleanly() {
        val fresh = FutanAlgorithm()
        val snap = fresh.snapshot()
        assertTrue(snap.mjLastPred.all { it.isNaN() })

        val encoded = FutanAlgorithmStateCodec.encode(FutanAlgorithmStateCodec.SavedState(-1, snap))
        val decoded = FutanAlgorithmStateCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(-1, decoded!!.lastOrder)
        assertTrue(decoded.snapshot.mjLastPred.all { it.isNaN() })
    }

    @Test
    fun legacyV1SnapshotFormatIsRejected() {
        // Legacy CSA1 magic (0x43534131) + old v1 payload size (1341 bytes)
        val v1Size = 4 + 4 + 151 * 8 + 12 * 4 + 8 + 1 + 5 * 4 + 24 + 24
        val buf = ByteBuffer.allocate(v1Size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x43534131)
        buf.putInt(42)
        val encodedV1 = Base64.getEncoder().encodeToString(buf.array())
        assertNull("legacy CSA1 v1 snapshot must be rejected", FutanAlgorithmStateCodec.decode(encodedV1))
    }

    @Test
    fun malformedEncodedStateIsRejected() {
        assertNull(FutanAlgorithmStateCodec.decode(""))
        assertNull(FutanAlgorithmStateCodec.decode("not-base64"))
        assertNull(FutanAlgorithmStateCodec.decode("RlRBUw=="))
    }

    @Test
    fun nonFiniteSnapshotFieldsAreRejected() {
        val badGrid = FutanAlgorithm().snapshot()
        badGrid.state[60] = Double.NaN
        assertNull(
            FutanAlgorithmStateCodec.decode(
                FutanAlgorithmStateCodec.encode(FutanAlgorithmStateCodec.SavedState(12, badGrid)),
            ),
        )

        val badMjP = FutanAlgorithm().snapshot().copy(mjP = Float.POSITIVE_INFINITY)
        assertNull(
            FutanAlgorithmStateCodec.decode(
                FutanAlgorithmStateCodec.encode(FutanAlgorithmStateCodec.SavedState(12, badMjP)),
            ),
        )
    }
}
