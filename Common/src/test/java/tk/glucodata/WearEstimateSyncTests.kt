package tk.glucodata

import java.io.File
import java.nio.ByteBuffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership

class WearEstimateSyncTests {

    private val serial = "CB123412750817"
    private lateinit var storeFile: File

    @Before
    fun setUp() {
        storeFile = File.createTempFile("wear_estimate_history_test", ".bin").apply { delete() }
        WearEstimateHistoryStore.fileOverrideForTests = storeFile
        WearEstimateHistoryStore.clearForTests()
    }

    @After
    fun tearDown() {
        WearEstimateHistoryStore.clearForTests()
        WearEstimateHistoryStore.fileOverrideForTests = null
        storeFile.delete()
    }

    @Test
    fun wearEstimateStoreRoundTripsDiskDeduplicatesPrunesAuthoritativeAndPreservesLocal() {
        val minuteMs = 60_000L
        val baseMs = (System.currentTimeMillis() / minuteMs - 10L) * minuteMs

        // Record sibling 15s estimates within one clock minute.
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 15_000L, 120.5f))
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 30_000L, 123.0f))
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 45_000L, 126.5f))
        // Near-duplicate within <5s replaces +30s rather than multiplying rows.
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 32_000L, 124.0f))

        val initial = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 15_000L, baseMs + 32_000L, baseMs + 45_000L), initial.map { it.timestampMs })
        assertEquals(124.0f, initial[1].valueMgdl, 0.01f)

        // Authoritative pruning removes estimates within <5s while keeping siblings >=5s away.
        assertTrue(WearEstimateHistoryStore.pruneNear(serial, longArrayOf(baseMs + 14_000L)))
        val afterPrune = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 32_000L, baseMs + 45_000L), afterPrune.map { it.timestampMs })

        // Disk reload preserves remaining sub-minute estimates.
        val loadedField = WearEstimateHistoryStore::class.java.getDeclaredField("loaded").apply { isAccessible = true }
        val bySensorField = WearEstimateHistoryStore::class.java.getDeclaredField("bySensor").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (bySensorField.get(WearEstimateHistoryStore) as MutableMap<*, *>).clear()
        loadedField.setBoolean(WearEstimateHistoryStore, false)

        val reloaded = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 32_000L, baseMs + 45_000L), reloaded.map { it.timestampMs })
        assertEquals(124.0f, reloaded[0].valueMgdl, 0.01f)
        assertEquals(126.5f, reloaded[1].valueMgdl, 0.01f)

        // Batch ingest with preserveExistingLocal=true protects local watch estimates and skips authoritative collisions.
        WearEstimateHistoryStore.recordBatch(
            serial = serial,
            entries = listOf(
                WearEstimateHistoryStore.Entry(baseMs + 32_000L, 99.0f), // collides with existing local
                WearEstimateHistoryStore.Entry(baseMs + 60_000L, 130.0f), // collides with auth timestamp below
                WearEstimateHistoryStore.Entry(baseMs + 75_000L, 132.5f), // accepted new estimate
            ),
            authoritativeTimestampsMs = longArrayOf(baseMs + 60_000L),
            preserveExistingLocal = true,
            persistNow = true,
        )
        val afterBatch = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 32_000L, baseMs + 45_000L, baseMs + 75_000L), afterBatch.map { it.timestampMs })
        assertEquals(124.0f, afterBatch[0].valueMgdl, 0.01f)
        assertEquals(132.5f, afterBatch[2].valueMgdl, 0.01f)
    }

    @Test
    fun wearSync2EncodesAndDecodesEstimateTrailerBackwardCompatibly() {
        val baseSec = 1_795_000_020L
        val authTriples = longArrayOf(
            baseSec, 1100L, 0L,
            baseSec + 300L, 1180L, 0L,
        )
        val estimates = listOf(
            WearSync2.EstimateWireEntry(baseSec + 15L, 1115, 0),
            WearSync2.EstimateWireEntry(baseSec + 30L, 1130, 0),
            WearSync2.EstimateWireEntry(baseSec + 45L, 1145, 0),
        )
        val encoded = WearSync2.encodeChunk(
            serial = serial,
            triples = authTriples,
            offset = 0,
            count = 2,
            final = true,
            libre3Grid = 1_794_900_000L,
            includeSealedTrailer = true,
            freezeEnabled = true,
            sealedMgdl10 = intArrayOf(1120, 0),
            sealedViewModes = byteArrayOf(0, -1),
            estimates = estimates,
        )

        val buf = ByteBuffer.wrap(encoded)
        assertEquals(1, buf.get().toInt())
        assertEquals(1, buf.get().toInt())
        val count = buf.short.toInt() and 0xFFFF
        // Older peers only read the 2 authoritative triples; estimates never enter main triples.
        assertEquals(2, count)
        val serialLen = buf.get().toInt() and 0xFF
        buf.position(buf.position() + serialLen)
        val trailerAt = buf.position() + count * 16
        assertEquals(0x4C33475A, buf.getInt(trailerAt))

        val decoded = WearSync2.decodeTrailers(buf, trailerAt, count)
        assertEquals(1_794_900_000L, decoded.libre3Grid)
        assertTrue(decoded.hasSealedTrailer)
        assertTrue(decoded.freezeEnabled)
        assertEquals(1, decoded.sealedEntries.size)
        assertTrue(decoded.hasEstimateTrailer)
        assertEquals(estimates, decoded.estimateEntries)

        // Estimate-only chunk carries count=0 so older peers ignore it cleanly while new peers decode EST1.
        val estOnly = WearSync2.encodeChunk(
            serial = serial,
            triples = LongArray(0),
            offset = 0,
            count = 0,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = false,
            freezeEnabled = false,
            sealedMgdl10 = null,
            sealedViewModes = null,
            estimates = estimates,
        )
        val estBuf = ByteBuffer.wrap(estOnly)
        estBuf.get(); estBuf.get()
        val estMainCount = estBuf.short.toInt() and 0xFFFF
        assertEquals(0, estMainCount)
        val estSerialLen = estBuf.get().toInt() and 0xFF
        val estTrailerAt = estBuf.position() + estSerialLen
        val decodedEstOnly = WearSync2.decodeTrailers(estBuf, estTrailerAt, estMainCount)
        assertFalse(decodedEstOnly.hasSealedTrailer)
        assertTrue(decodedEstOnly.hasEstimateTrailer)
        assertEquals(estimates, decodedEstOnly.estimateEntries)
    }

    @Test
    fun chartModelPreservesDistinctSiblingEstimatesAndExcludesThemFromPresentedMainValues() {
        val minute0 = 1_795_000_020_000L
        val minute1 = minute0 + 60_000L
        val authPoint = GlucosePoint(minute0 + 40_000L, 120f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR
            sealedDisplayValue = 124f
            sealedDisplayViewMode = 0
        }
        val estBeforeAuthSameMinute = GlucosePoint(minute0 + 15_000L, 135f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR_ESTIMATE
            // Even if a minute-keyed seal were defensively present, estimates must ignore it.
            sealedDisplayValue = 124f
            sealedDisplayViewMode = 0
        }
        val estSiblingA = GlucosePoint(minute1 + 15_000L, 138f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR_ESTIMATE
        }
        val estSiblingB = GlucosePoint(minute1 + 30_000L, 141f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR_ESTIMATE
        }
        val estUnsealedAuth = GlucosePoint(minute1 + 45_000L, 144f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR
        }

        val model = HistoryChartModelBuilder.build(
            inputs = listOf(
                HistoryChartModelBuilder.SeriesInput(
                    sensorId = serial,
                    isPrimary = true,
                    viewMode = 0,
                    colorArgb = 0xFF00AAFF.toInt(),
                    points = listOf(estBeforeAuthSameMinute, authPoint, estSiblingA, estSiblingB, estUnsealedAuth),
                ),
            ),
            ownership = MainSensorOwnership.NONE,
            calibration = { _, _, _, _ -> null },
        )

        val drawn = model.primary!!.runs.flatMap { it.points }
        assertEquals(listOf(135f, 124f, 138f, 141f, 144f), drawn.map { it.value })
        assertEquals(listOf(true, false, true, true, false), drawn.map { it.isEstimate })

        // presentedMainValues skips estimates (never letting estSiblingA hijack minute1 before estUnsealedAuth)
        // and skips fromRecord (authPoint at minute0), so only unsealed authoritative minute1 (144f) is presented.
        val presented = model.presentedMainValues(minute0, minute1 + 60_000L)
        assertEquals(1, presented.size)
        assertEquals(MainSensorOwnership.minuteOf(minute1), presented[0].minuteMs)
        assertEquals(144f, presented[0].value, 0.01f)
    }
}
