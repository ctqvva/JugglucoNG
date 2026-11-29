package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FutanPublishTests {

    private fun raw(order: Int = 0, timestamp: Long = 1_700_000_000_000L) = FutanRawRecord(
        FutanProtocol.FutanRecord(
            order = order,
            state = 0,
            battery = 80,
            temperatureC = 31.5619926f,
            adc = floatArrayOf(
                2.01953387f, 2.0529635f, 2.04510283f, 2.03969479f, 2.07924938f,
                2.06398201f, 2.10277057f, 2.07755589f, 2.10593891f, 2.13501883f,
                2.10229754f, 2.11066628f, 2.13483524f, 2.1662848f, 2.14485955f,
                2.18398786f, 2.18637609f, 2.18128896f, 2.21303821f, 2.19065595f,
            ),
            timestampMs = timestamp,
        ),
        isHistory = false,
    )

    @Test
    fun mapsValidatedMmolToMgdl() {
        val algorithm = FutanAlgorithm()
        val reading = FutanPublish.map(raw(), 1.31742978f, 0.782566547f, 1.1000973f, algorithm)
            ?: throw AssertionError("reading rejected")
        assertEquals(1_700_000_000_000L, reading.timestampMs)
        assertEquals(0.791782f, reading.mmol, 5e-5f)
        assertEquals(reading.mmol * 18f, reading.mgdl, 1e-5f)
    }

    @Test
    fun rawOrderIsConvertedToNativeOrder() {
        val rawEleven = raw(order = 11)
        val published = FutanPublish.map(rawEleven, 1.31742978f, 0.782566547f, 1.1000973f, FutanAlgorithm())
            ?: throw AssertionError("reading rejected")
        val native = FutanAlgorithm().sequence(
            rawEleven.record.adc,
            rawEleven.record.temperatureC,
            1.31742978f,
            0.782566547f,
            12,
            1.1000973f,
        )
        assertEquals(native, published.mmol, 0f)
    }

    @Test
    fun validatedOrderBoundaryIsPublished() {
        assertEquals(FutanProtocol.MAX_ORDER + 1, FutanPublish.MAX_VALIDATED_ORDER)
        val boundary = raw(order = FutanPublish.MAX_VALIDATED_ORDER - 1)
        val algorithm = FutanAlgorithm()
        val reference = FutanAlgorithm()
        for (instance in listOf(algorithm, reference)) {
            instance.sequence(boundary.record.adc, boundary.record.temperatureC, 1.31742978f, 0.782566547f, 1, 1.1000973f)
        }
        val expectedMmol = reference.sequence(
            boundary.record.adc, boundary.record.temperatureC, 1.31742978f, 0.782566547f,
            FutanPublish.MAX_VALIDATED_ORDER, 1.1000973f,
        )
        val reading = FutanPublish.map(boundary, 1.31742978f, 0.782566547f, 1.1000973f, algorithm)
        assertNotNull(reading)
        assertEquals(expectedMmol, reading!!.mmol, 0f)
    }

    @Test
    fun ordersBeyondValidatedEnvelopeAreRejected() {
        assertNull(FutanPublish.map(raw(order = FutanPublish.MAX_VALIDATED_ORDER), 1.3f, 0.78f, 1.1f, FutanAlgorithm()))
        assertNull(FutanPublish.map(raw(order = FutanPublish.MAX_VALIDATED_ORDER + 1), 1.3f, 0.78f, 1.1f, FutanAlgorithm()))
    }

    @Test
    fun rejectsMissingCalibrationAndTimestamp() {
        val algorithm = FutanAlgorithm()
        assertNull(FutanPublish.map(raw(), Float.NaN, 0.78f, 1.1f, algorithm))
        assertNull(FutanPublish.map(raw(), 0f, 0.78f, 1.1f, algorithm))
        assertNull(FutanPublish.map(raw(), 1.3f, -1f, 1.1f, algorithm))
        assertNull(FutanPublish.map(raw(timestamp = 0L), 1.3f, 0.78f, 1.1f, algorithm))
    }
}
