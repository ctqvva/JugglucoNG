package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File

class FutanPublishTests {

    private fun sourceOf(name: String): String {
        val relative = "src/main/java/tk/glucodata/drivers/futan/$name.kt"
        return listOf(File(relative), File("Common", relative), File("../Common", relative))
            .firstOrNull { it.isFile }?.readText()
            ?: error("$name.kt not found")
    }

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
    fun publishedBoundaryMatchesContiguousOracle() {
        val stream = javaClass.getResourceAsStream("/futan/vectors-contiguous.json")
            ?: throw AssertionError("vectors-contiguous.json missing")
        val seq = JSONObject(stream.bufferedReader().use { it.readText() })
            .getJSONArray("sequences").getJSONObject(0)
        val k = seq.getDouble("k").toFloat()
        val b = seq.getDouble("b").toFloat()
        val p = seq.getDouble("p").toFloat()
        val temp = seq.getDouble("temp").toFloat()
        val steps = seq.getJSONArray("steps")
        val algorithm = FutanAlgorithm()
        for (t in 0 until steps.length() - 1) {
            val step = steps.getJSONObject(t)
            val adc = step.getJSONArray("adc")
            algorithm.sequence(
                FloatArray(adc.length()) { adc.getDouble(it).toFloat() }, temp, k, b,
                step.getInt("order"), p,
            )
        }
        val finalStep = steps.getJSONObject(steps.length() - 1)
        val adc = finalStep.getJSONArray("adc")
        val record = FutanRawRecord(
            FutanProtocol.FutanRecord(
                order = FutanPublish.MAX_VALIDATED_ORDER - 1,
                state = 0,
                battery = 80,
                temperatureC = temp,
                adc = FloatArray(adc.length()) { adc.getDouble(it).toFloat() },
                timestampMs = 1_700_000_000_000L,
            ),
            isHistory = false,
        )
        val reading = FutanPublish.map(record, k, b, p, algorithm)
        assertNotNull(reading)
        assertEquals(finalStep.getDouble("expected").toFloat(), reading!!.mmol, 5e-5f)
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

    @Test
    fun liveRecordDoesNotErasePendingHistory() {
        val ordered = FutanOrderedRecords(99)
        assertNull(ordered.offer(raw(order = 110)))

        val published = mutableListOf<Int>()
        for (order in 100..110) {
            val ready = ordered.offer(raw(order = order)) ?: continue
            assertEquals(order, ready.record.order)
            ordered.commit(order)
            published += order
        }

        assertEquals((100..110).toList(), published)
        assertEquals(110, ordered.lastOrder())
        assertTrue(ordered.flush().isEmpty())
    }

    @Test
    fun flushDrainsOnlyContiguousRecordsAndPreservesGaps() {
        val ordered = FutanOrderedRecords(99)
        assertNull(ordered.offer(raw(order = 101)))
        assertNull(ordered.offer(raw(order = 102)))

        // Missing order 100 must NOT be skipped on flush
        assertTrue(ordered.flush().isEmpty())
        assertEquals(100..100, ordered.missingRange())
        assertEquals(2, ordered.pendingCount())

        // Once 100 arrives and commits, 101 and 102 drain contiguously in order
        assertEquals(100, ordered.offer(raw(order = 100))?.record?.order)
        ordered.commit(100)
        assertEquals(listOf(101, 102), ordered.flush().map { it.record.order })
        assertNull(ordered.missingRange())
    }

    @Test
    fun bufferedLiveCopySurvivesDuplicateHistory() {
        val ordered = FutanOrderedRecords(99)
        val live = raw(order = 110)
        assertNull(ordered.offer(live))
        assertNull(ordered.offer(raw(order = 110).copy(isHistory = true)))
        for (order in 100..109) {
            val ready = ordered.offer(raw(order = order).copy(isHistory = true)) ?: continue
            ordered.commit(order)
        }

        val published = ordered.flush().single()
        assertEquals(110, published.record.order)
        assertFalse(published.isHistory)
    }

    @Test
    fun rejectedRecordIsRetriedThenSkippedWithoutBlockingLaterOrders() {
        val ordered = FutanOrderedRecords(99)
        val rejected = ordered.offer(raw(order = 100)) ?: throw AssertionError("no record")
        ordered.fail(rejected)
        ordered.fail(rejected)
        assertEquals(100, ordered.flush().single().record.order)

        val blocked = FutanOrderedRecords(99)
        val doomed = blocked.offer(raw(order = 100)) ?: throw AssertionError("no record")
        repeat(FutanOrderedRecords.MAX_FAILURES) { blocked.fail(doomed) }
        assertNull(blocked.offer(raw(order = 100)))
        assertEquals(101, blocked.offer(raw(order = 101))?.record?.order)
    }

    @Test
    fun recoverableGapIsNeverSkippedMerelyBecauseTimeElapsed() {
        val ordered = FutanOrderedRecords(99)
        assertNull(ordered.offer(raw(order = 101)))
        assertNull("duplicate offer behind gap still waits", ordered.offer(raw(order = 101)))
        assertNull("later live order still waits behind gap", ordered.offer(raw(order = 102)))
        assertEquals(99, ordered.lastOrder())
        assertEquals(100..100, ordered.missingRange())

        // Filling the gap immediately releases 100, then 101 and 102 contiguously
        val first = ordered.offer(raw(order = 100))
        assertEquals(100, first?.record?.order)
        ordered.commit(100)
        assertEquals(101, ordered.takeNextContiguous()?.record?.order)
        ordered.commit(101)
        assertEquals(102, ordered.takeNextContiguous()?.record?.order)
        ordered.commit(102)
        assertNull(ordered.takeNextContiguous())
    }

    @Test
    fun warmupOrdersZeroThroughElevenAreSeparatedFromPublication() {
        for (order in 0..11) {
            assertTrue("order $order must be warm-up", FutanPublish.isWarmupOrder(order))
        }
        assertFalse("order 12 is the first published reading", FutanPublish.isWarmupOrder(12))

        val algorithm = FutanAlgorithm()
        val warmupReading = FutanPublish.map(raw(order = 0), 1.31742978f, 0.782566547f, 1.1000973f, algorithm)
        assertNotNull(warmupReading)
        assertTrue(warmupReading!!.isWarmup)
        assertTrue(warmupReading.preprocessedAdc.isFinite())

        val publishedReading = FutanPublish.map(raw(order = 12), 1.31742978f, 0.782566547f, 1.1000973f, FutanAlgorithm())
        assertNotNull(publishedReading)
        assertFalse(publishedReading!!.isWarmup)
    }

    @Test
    fun diagnosticLoggingReportsSeparateFields() {
        val text = sourceOf("FutanPublish")
        for (field in listOf("algOrder=", "k=", "b=", "p=", "tempC=", "preAdc=", "stockMmol=", "resolvedMmol=")) {
            assertTrue("missing diagnostic field $field", text.contains(field))
        }
    }

    @Test
    fun onlyTheIncomingRecordMarksAReadingAccepted() {
        assertFalse(FutanOrderedRecords.acceptsIncoming(101, 100, published = true))
        assertFalse(FutanOrderedRecords.acceptsIncoming(101, 101, published = false))
        assertTrue(FutanOrderedRecords.acceptsIncoming(101, 101, published = true))
    }

    @Test
    fun sinkUsesHistoryBatchWriterForRecoveredRecords() {
        val text = sourceOf("FutanPublish")
        assertTrue("history records must use the backfill batch writer", text.contains("storeSensorHistoryBatchAsync"))
        assertTrue("live records must keep the current-reading writer", text.contains("storeCurrentReadingAsync"))
    }

    @Test
    fun tablesShareTheFutanPackage() {
        val text = sourceOf("FutanTables")
        assertTrue(text.startsWith("package tk.glucodata.drivers.futan"))
    }
}
