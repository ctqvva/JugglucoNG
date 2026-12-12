package tk.glucodata.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import tk.glucodata.CalibrationAccess
import tk.glucodata.CalibrationProvider
import tk.glucodata.GlucosePoint
import tk.glucodata.WearEstimateHistoryStore
import tk.glucodata.WearSealedDisplayStore
import tk.glucodata.WearSync2
import tk.glucodata.glucosecomplication.ComplicationRenderer

class WearGlucoseStoreCalibrationTests {

    private val sensorId = "493008040"

    private class FakeCalibrationProvider(
        var active: Boolean = true,
        var rev: Long = 1L,
        var offset: Float = 10f,
    ) : CalibrationProvider {
        var calls = 0

        override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?): Boolean = active

        override fun getCalibratedValue(
            value: Float,
            timestamp: Long,
            isRawMode: Boolean,
            emitDiagnostics: Boolean,
            sensorId: String?,
        ): Float {
            calls++
            return value + offset
        }

        override fun getRevision(): Long = rev
    }

    @Before
    fun setup() {
        WearGlucoseStore.clearCalibrationCachesForTests()
        WearSealedDisplayStore.clearForTests()
    }

    @After
    fun tearDown() {
        WearGlucoseStore.clearCalibrationCachesForTests()
        WearSealedDisplayStore.clearForTests()
        CalibrationAccess.unregisterForTests()
    }

    @Test
    fun calibrationCacheInvalidatesWhenUnderlyingValueChangesAtSameTimestamp() {
        val provider = FakeCalibrationProvider(active = true, rev = 1L, offset = 15f)
        CalibrationAccess.register(provider)
        val ts = 1_795_000_000_000L

        val first = WearGlucoseStore.calibrate(
            points = listOf(GlucosePoint(ts, 100f, 0f)),
            sensor = sensorId,
            isRawMode = false,
            isMmol = false,
        )
        assertEquals(115f, first.single().value, 0.001f)
        assertEquals(1, provider.calls)

        // Same timestamp + same input hits the cache.
        val cached = WearGlucoseStore.calibrate(
            points = listOf(GlucosePoint(ts, 100f, 0f)),
            sensor = sensorId,
            isRawMode = false,
            isMmol = false,
        )
        assertEquals(115f, cached.single().value, 0.001f)
        assertEquals(1, provider.calls)

        // History correction replaces the underlying value at the same timestamp under the same revision.
        val updated = WearGlucoseStore.calibrate(
            points = listOf(GlucosePoint(ts, 120f, 0f)),
            sensor = sensorId,
            isRawMode = false,
            isMmol = false,
        )
        assertEquals(135f, updated.single().value, 0.001f)
        assertEquals(2, provider.calls)
    }

    @Test
    fun calibrationCacheSeparatesDisplayUnitsUnderSameRevision() {
        val provider = FakeCalibrationProvider(active = true, rev = 1L, offset = 1f)
        CalibrationAccess.register(provider)
        val ts = 1_795_000_060_000L

        val mgdl = WearGlucoseStore.calibrate(
            points = listOf(GlucosePoint(ts, 100f, 0f)),
            sensor = sensorId,
            isRawMode = false,
            isMmol = false,
        )
        assertEquals(101f, mgdl.single().value, 0.001f)

        provider.offset = 0.5f
        val mmol = WearGlucoseStore.calibrate(
            points = listOf(GlucosePoint(ts, 5.5f, 0f)),
            sensor = sensorId,
            isRawMode = false,
            isMmol = true,
        )
        assertEquals(6.0f, mmol.single().value, 0.001f)
    }

    @Test
    fun sealedHistoricalDisplayValueWinsAfterSmoothingWithoutBeingResmoothedOrSmearingNeighbors() {
        val provider = FakeCalibrationProvider(active = true, rev = 2L, offset = 25f)
        CalibrationAccess.register(provider)
        val baseTs = 1_795_000_000_000L

        // Five readings 1 minute apart: underlying calibrated values are 125, 125, 125, 125, 125,
        // while the middle three are sealed to 160, 108, 160. Smoothing MUST run on the calibrated
        // source values (125 everywhere) and sealed values MUST overlay afterwards verbatim so:
        //  - sealed points stay exact (160, 108, 160 — not averaged together), and
        //  - unsealed neighbors stay 125 (not pulled toward 160/108).
        val rawSeries = listOf(
            GlucosePoint(baseTs, 100f, 95f),
            GlucosePoint(baseTs + 60_000L, 100f, 95f).apply {
                sealedDisplayValue = 160f
                sealedDisplayViewMode = 0
            },
            GlucosePoint(baseTs + 120_000L, 100f, 95f).apply {
                sealedDisplayValue = 108f
                sealedDisplayViewMode = 0
            },
            GlucosePoint(baseTs + 180_000L, 100f, 95f).apply {
                sealedDisplayValue = 160f
                sealedDisplayViewMode = 0
            },
            GlucosePoint(baseTs + 240_000L, 100f, 95f),
        )

        val calibrated = WearGlucoseStore.calibrate(rawSeries, sensorId, isRawMode = false, isMmol = false)
        val smoothed = WearGlucoseStore.smooth(calibrated, minutes = 10, collapseMinutes = 0)
        val displayed = WearGlucoseStore.applySealedValues(smoothed, isRawMode = false)

        assertEquals(125f, displayed[0].value, 0.01f)
        assertEquals(160f, displayed[1].value, 0.01f)
        assertEquals(108f, displayed[2].value, 0.01f)
        assertEquals(160f, displayed[3].value, 0.01f)
        assertEquals(125f, displayed[4].value, 0.01f)

        // Even after calibration is disabled, sealed points stay frozen after smoothing.
        provider.active = false
        val afterDisable = WearGlucoseStore.applySealedValues(
            WearGlucoseStore.smooth(
                WearGlucoseStore.calibrate(rawSeries, sensorId, isRawMode = false, isMmol = false),
                minutes = 10,
                collapseMinutes = 0,
            ),
            isRawMode = false,
        )
        assertEquals(100f, afterDisable[0].value, 0.01f)
        assertEquals(108f, afterDisable[2].value, 0.01f)
        assertEquals(100f, afterDisable[4].value, 0.01f)

        // In raw view mode, sealed display value applies to the raw primary lane only.
        val rawMode = WearGlucoseStore.applySealedValues(
            WearGlucoseStore.smooth(
                WearGlucoseStore.calibrate(rawSeries, sensorId, isRawMode = true, isMmol = false),
                minutes = 10,
                collapseMinutes = 0,
            ),
            isRawMode = true,
        )
        assertEquals(100f, rawMode[2].value, 0.01f)
        assertEquals(108f, rawMode[2].rawValue, 0.01f)

        // Complication sparkline overlay also restores exact sealed values post-smoothing.
        val spark = ComplicationRenderer.applySealedSparkValues(smoothed)
        assertEquals(125f, spark[0].value, 0.01f)
        assertEquals(108f, spark[2].value, 0.01f)
        assertEquals(125f, spark[4].value, 0.01f)
    }

    @Test
    fun directOwnedWatchAppliesSealedTrailerAndFreezeOffWithoutOverwritingLocalSamples() {
        // Non-managed native sensor (e.g. Dexcom G7/ONE+) read directly on the watch.
        val directSerial = "DXG7123456"
        val nowMs = System.currentTimeMillis()
        val minuteMs = 60_000L
        val m1 = (nowMs / minuteMs) - 30L
        val m2 = m1 + 1L

        val triples = longArrayOf(
            m1 * 60L, 1100L, 1080L,
            m2 * 60L, 1120L, 1090L,
        )
        val sealedChunk = WearSync2.encodeChunk(
            serial = directSerial,
            triples = triples,
            offset = 0,
            count = 2,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = true,
            freezeEnabled = true,
            sealedMgdl10 = intArrayOf(1240, 1295),
            sealedViewModes = byteArrayOf(0, 0),
        )
        // With localOwner=true and a non-managed serial, sample ingestion returns early (no JNI call)
        // while the sealed display trailer must still be applied.
        WearSync2.handleChunkNow(sealedChunk, readsLocallyOverride = true)

        val e1 = WearSealedDisplayStore.lookup(directSerial, m1 * minuteMs)
        val e2 = WearSealedDisplayStore.lookup(directSerial, m2 * minuteMs)
        assertNotNull(e1)
        assertNotNull(e2)
        assertEquals(124.0f, e1!!.displayMgdl, 0.01f)
        assertEquals(129.5f, e2!!.displayMgdl, 0.01f)

        // Turning freeze off on the phone clears seals on the direct watch too.
        val clearChunk = WearSync2.encodeChunk(
            serial = directSerial,
            triples = triples,
            offset = 0,
            count = 2,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = true,
            freezeEnabled = false,
            sealedMgdl10 = intArrayOf(0, 0),
            sealedViewModes = byteArrayOf(-1, -1),
        )
        WearSync2.handleChunkNow(clearChunk, readsLocallyOverride = true)

        assertNull(WearSealedDisplayStore.lookup(directSerial, m1 * minuteMs))
        assertNull(WearSealedDisplayStore.lookup(directSerial, m2 * minuteMs))
    }

    @Test
    fun wearStoreRetainsAndSyncsSubMinuteEstimatesWithoutApplyingMinuteSealedValues() {
        val futanSerial = "CB123412750817"
        val minuteMs = 60_000L
        val baseMs = (System.currentTimeMillis() / minuteMs - 10L) * minuteMs
        WearEstimateHistoryStore.clearForTests()
        try {
            // Watch WearSync2.handleChunkNow ingests EST1 directly into WearEstimateHistoryStore
            // without touching native authoritative slots (even on an estimate-only chunk).
            val estEntries = listOf(
                WearSync2.EstimateWireEntry((baseMs + 15_000L) / 1000L, 1250, 0),
                WearSync2.EstimateWireEntry((baseMs + 30_000L) / 1000L, 1280, 0),
                WearSync2.EstimateWireEntry((baseMs + 45_000L) / 1000L, 1310, 0),
            )
            val estOnlyChunk = WearSync2.encodeChunk(
                serial = futanSerial,
                triples = LongArray(0),
                offset = 0,
                count = 0,
                final = true,
                libre3Grid = 0L,
                includeSealedTrailer = false,
                freezeEnabled = false,
                sealedMgdl10 = null,
                sealedViewModes = null,
                estimates = estEntries,
            )
            WearSync2.handleChunkNow(estOnlyChunk, readsLocallyOverride = false)
            val stored = WearEstimateHistoryStore.getSince(futanSerial, baseMs)
            assertEquals(3, stored.size)
            assertEquals(listOf(125f, 128f, 131f), stored.map { it.valueMgdl })

            // WearGlucoseStore preserves source across calibrate/smooth and never flattens estimates with a minute seal.
            val provider = FakeCalibrationProvider(active = true, rev = 3L, offset = 5f)
            CalibrationAccess.register(provider)
            val points = listOf(
                GlucosePoint(baseMs, 120f, 0f).apply {
                    sensorSerial = futanSerial
                    source = tk.glucodata.GlucoseReadingSource.SENSOR
                    sealedDisplayValue = 124f
                    sealedDisplayViewMode = 0
                },
                GlucosePoint(baseMs + 15_000L, 125f, 0f).apply {
                    sensorSerial = futanSerial
                    source = tk.glucodata.GlucoseReadingSource.SENSOR_ESTIMATE
                    sealedDisplayValue = 124f
                    sealedDisplayViewMode = 0
                },
                GlucosePoint(baseMs + 30_000L, 128f, 0f).apply {
                    sensorSerial = futanSerial
                    source = tk.glucodata.GlucoseReadingSource.SENSOR_ESTIMATE
                    sealedDisplayValue = 124f
                    sealedDisplayViewMode = 0
                },
            )
            val calibrated = WearGlucoseStore.calibrate(points, futanSerial, isRawMode = false, isMmol = false)
            val displayed = WearGlucoseStore.applySealedValues(calibrated, isRawMode = false)
            assertEquals(tk.glucodata.GlucoseReadingSource.SENSOR, displayed[0].source)
            assertEquals(tk.glucodata.GlucoseReadingSource.SENSOR_ESTIMATE, displayed[1].source)
            assertEquals(tk.glucodata.GlucoseReadingSource.SENSOR_ESTIMATE, displayed[2].source)
            assertEquals(124f, displayed[0].value, 0.01f)
            assertEquals(130f, displayed[1].value, 0.01f) // 125 + 5 calibration, NOT flattened to 124
            assertEquals(133f, displayed[2].value, 0.01f) // 128 + 5 calibration, NOT flattened to 124
        } finally {
            WearEstimateHistoryStore.clearForTests()
        }
    }
}
