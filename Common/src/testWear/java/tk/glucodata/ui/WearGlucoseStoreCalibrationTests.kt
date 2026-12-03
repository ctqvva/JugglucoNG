package tk.glucodata.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import tk.glucodata.CalibrationAccess
import tk.glucodata.CalibrationProvider
import tk.glucodata.GlucosePoint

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
    }

    @After
    fun tearDown() {
        WearGlucoseStore.clearCalibrationCachesForTests()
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
    fun sealedHistoricalDisplayValueWinsOverRecalibrationAndSurvivesCalibrationDisable() {
        val provider = FakeCalibrationProvider(active = true, rev = 2L, offset = 25f)
        CalibrationAccess.register(provider)
        val tsSealed = 1_795_000_000_000L
        val tsLive = 1_795_000_060_000L

        val sealedPoint = GlucosePoint(tsSealed, 100f, 95f).apply {
            sealedDisplayValue = 108f
            sealedDisplayViewMode = 0
        }
        val livePoint = GlucosePoint(tsLive, 100f, 95f)

        val calibrated = WearGlucoseStore.calibrate(
            points = listOf(sealedPoint, livePoint),
            sensor = sensorId,
            isRawMode = false,
            isMmol = false,
        )
        assertEquals(108f, calibrated[0].value, 0.001f)
        assertEquals(125f, calibrated[1].value, 0.001f)
        assertEquals(1, provider.calls)

        // Even after calibration is disabled/cleared, the sealed historical point stays frozen.
        provider.active = false
        val afterDisable = WearGlucoseStore.calibrate(
            points = listOf(sealedPoint, livePoint),
            sensor = sensorId,
            isRawMode = false,
            isMmol = false,
        )
        assertEquals(108f, afterDisable[0].value, 0.001f)
        assertEquals(100f, afterDisable[1].value, 0.001f)

        // In raw view mode, sealed display value applies to the raw primary lane only.
        val rawMode = WearGlucoseStore.calibrate(
            points = listOf(sealedPoint),
            sensor = sensorId,
            isRawMode = true,
            isMmol = false,
        )
        assertEquals(100f, rawMode.single().value, 0.001f)
        assertEquals(108f, rawMode.single().rawValue, 0.001f)
    }
}
