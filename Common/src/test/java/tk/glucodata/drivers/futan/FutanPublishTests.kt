package tk.glucodata.drivers.futan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
        val reference = FutanAlgorithm()
        val sample = raw()
        val expectedMmol = reference.sequence(
            sample.record.adc,
            sample.record.temperatureC,
            1.31742978f,
            0.782566547f,
            1,
            FutanAlgorithm.VENDOR_P,
        )
        val reading = FutanPublish.map(sample, 1.31742978f, 0.782566547f, FutanAlgorithm.VENDOR_P, algorithm)
            ?: throw AssertionError("reading rejected")
        assertEquals(1_700_000_000_000L, reading.timestampMs)
        assertEquals(expectedMmol, reading.mmol, 0f)
        assertEquals(reading.mmol * 18f, reading.mgdl, 1e-5f)
        assertTrue(reading.isWarmup)
    }

    @Test
    fun rawOrderIsConvertedToNativeOrder() {
        val rawEleven = raw(order = 11)
        val published = FutanPublish.map(rawEleven, 1.31742978f, 0.782566547f, FutanAlgorithm.VENDOR_P, FutanAlgorithm())
            ?: throw AssertionError("reading rejected")
        val native = FutanAlgorithm().sequence(
            rawEleven.record.adc,
            rawEleven.record.temperatureC,
            1.31742978f,
            0.782566547f,
            12,
            FutanAlgorithm.VENDOR_P,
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
            instance.sequence(
                boundary.record.adc,
                boundary.record.temperatureC,
                1.31742978f,
                0.782566547f,
                1,
                FutanAlgorithm.VENDOR_P,
            )
        }
        val expectedMmol = reference.sequence(
            boundary.record.adc,
            boundary.record.temperatureC,
            1.31742978f,
            0.782566547f,
            FutanPublish.MAX_VALIDATED_ORDER,
            FutanAlgorithm.VENDOR_P,
        )
        val reading = FutanPublish.map(boundary, 1.31742978f, 0.782566547f, FutanAlgorithm.VENDOR_P, algorithm)
        assertNotNull(reading)
        assertEquals(expectedMmol, reading!!.mmol, 0f)
    }

    @Test
    fun publishedPipelineMatchesV2116CapturedOracle() {
        val stream = javaClass.getResourceAsStream("/futan/v2116-captured-oracle.json")
            ?: throw AssertionError("v2116-captured-oracle.json missing")
        val root = JSONObject(stream.bufferedReader().use { it.readText() })
        val k = root.getDouble("k").toFloat()
        val b = root.getDouble("b").toFloat()
        val p = root.getDouble("p").toFloat()
        val records = root.getJSONArray("records")
        val algorithm = FutanAlgorithm()
        var publishedCount = 0
        for (i in 0 until records.length()) {
            val rec = records.getJSONObject(i)
            val order = rec.getInt("order")
            val adcJson = rec.getJSONArray("adc")
            val rawRecord = FutanRawRecord(
                FutanProtocol.FutanRecord(
                    order = order,
                    state = 0,
                    battery = 100,
                    temperatureC = rec.getDouble("temp").toFloat(),
                    adc = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() },
                    timestampMs = 1_700_000_000_000L + order * 300_000L,
                ),
                isHistory = true,
            )
            val reading = FutanPublish.map(rawRecord, k, b, p, algorithm)
            assertNotNull("order=$order rejected", reading)
            assertEquals("order=$order warmup mismatch", order < 12, reading!!.isWarmup)
            assertEquals("order=$order oracle mismatch", rec.getDouble("oracle").toFloat(), reading.mmol, 5e-5f)
            if (!reading.isWarmup) {
                publishedCount++
                assertEquals(rec.getDouble("pdf"), FutanAlgorithm.roundDisplayMmol(reading.mmol), 1e-6)
            }
        }
        assertEquals(438, publishedCount)
    }

    @Test
    fun ordersBeyondValidatedEnvelopeAreRejected() {
        assertNull(FutanPublish.map(raw(order = FutanPublish.MAX_VALIDATED_ORDER), 1.3f, 0.78f, FutanAlgorithm.VENDOR_P, FutanAlgorithm()))
        assertNull(FutanPublish.map(raw(order = FutanPublish.MAX_VALIDATED_ORDER + 1), 1.3f, 0.78f, FutanAlgorithm.VENDOR_P, FutanAlgorithm()))
    }

    @Test
    fun rejectsMissingCalibrationAndTimestamp() {
        val algorithm = FutanAlgorithm()
        assertNull(FutanPublish.map(raw(), Float.NaN, 0.78f, FutanAlgorithm.VENDOR_P, algorithm))
        assertNull(FutanPublish.map(raw(), 0f, 0.78f, FutanAlgorithm.VENDOR_P, algorithm))
        assertNull(FutanPublish.map(raw(), 1.3f, -1f, FutanAlgorithm.VENDOR_P, algorithm))
        assertNull(FutanPublish.map(raw(timestamp = 0L), 1.3f, 0.78f, FutanAlgorithm.VENDOR_P, algorithm))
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
    fun confirmedPermanentGapAdvancesCursorAndReleasesBufferedRecords() {
        val ordered = FutanOrderedRecords(99)
        assertNull(ordered.offer(raw(order = 105)))
        assertNull(ordered.offer(raw(order = 106)))
        assertEquals(100..104, ordered.missingRange())

        // Non-adjacent gap cannot advance cursor
        assertFalse(ordered.markGapUnrecoverable(101, 104))
        assertEquals(99, ordered.lastOrder())

        // Sensor-confirmed gap 100..104 advances cursor cleanly and releases 105..106
        assertTrue(ordered.markGapUnrecoverable(100, 104))
        assertEquals(104, ordered.lastOrder())
        assertNull(ordered.missingRange())
        assertEquals(listOf(105, 106), ordered.flush().map { it.record.order })
    }

    @Test
    fun pendingBufferIsStrictlyBoundedAndRetainsClosestOrders() {
        val ordered = FutanOrderedRecords(0)
        // Buffer MAX_PENDING_RECORDS + 50 records behind missing order 1
        val total = FutanOrderedRecords.MAX_PENDING_RECORDS + 50
        for (i in 0 until total) {
            ordered.buffer(raw(order = 2 + i))
        }
        assertEquals(FutanOrderedRecords.MAX_PENDING_RECORDS, ordered.pendingCount())
        assertEquals(50, ordered.evictedPendingCount)
        assertEquals(1..1, ordered.missingRange())

        // Filling order 1 drains all MAX_PENDING_RECORDS lowest contiguous orders (2..513)
        assertEquals(1, ordered.offer(raw(order = 1))?.record?.order)
        ordered.commit(1)
        val drained = ordered.flush()
        assertEquals(FutanOrderedRecords.MAX_PENDING_RECORDS, drained.size)
        assertEquals(2, drained.first().record.order)
        assertEquals(1 + FutanOrderedRecords.MAX_PENDING_RECORDS, drained.last().record.order)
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
        val warmupReading = FutanPublish.map(raw(order = 0), 1.31742978f, 0.782566547f, FutanAlgorithm.VENDOR_P, algorithm)
        assertNotNull(warmupReading)
        assertTrue(warmupReading!!.isWarmup)
        assertTrue(warmupReading.preprocessedAdc.isFinite())

        val publishedReading = FutanPublish.map(raw(order = 12), 1.31742978f, 0.782566547f, FutanAlgorithm.VENDOR_P, FutanAlgorithm())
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
    fun sinkUsesJournaledHistoryBatchWriterForAllRecordsAndRecovery() {
        val text = sourceOf("FutanPublish")
        assertTrue("records must use the journaled history batch writer", text.contains("storeSensorHistoryBatchAsync"))
        assertFalse("FutanPublish must not rely on un-journaled storeCurrentReadingAsync", text.contains("storeCurrentReadingAsync"))
    }

    @Test
    fun tablesShareTheFutanPackage() {
        val text = sourceOf("FutanTables")
        assertTrue(text.startsWith("package tk.glucodata.drivers.futan"))
    }
}
