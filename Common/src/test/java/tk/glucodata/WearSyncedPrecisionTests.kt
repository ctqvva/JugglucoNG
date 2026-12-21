package tk.glucodata

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.data.calibration.CalibrationTuning

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [
        WearSyncedPrecisionTests.ShadowNativesPrecision::class,
        WearSyncedPrecisionTests.ShadowSensorIdentityPrecision::class,
    ],
)
class WearSyncedPrecisionTests {

    private var savedApp: Applic? = null
    private var savedUnit = 0

    @Before
    fun setUp() {
        savedApp = Applic.app
        savedUnit = Applic.unit
        ShadowNativesPrecision.historyBySensor.clear()
        WearSealedDisplayStore.clearForTests()
        Applic.unit = 1
    }

    @After
    fun tearDown() {
        Applic.app = savedApp
        Applic.unit = savedUnit
        ShadowNativesPrecision.historyBySensor.clear()
        WearSealedDisplayStore.clearForTests()
    }

    @Test
    fun nativeHistoryTenthsPreserveCalibratedMmolParityWithPhone() {
        val serial = "MDT:12345678"
        val baseSec = 1_780_000_000L
        val tMs = baseSec * 1000L
        val rawAutoMgdl = 85.6f // 856 tenths from native wear-precision.dat sidecar
        val offsetMgdl = 0.25f

        val anchorTsMs = (baseSec - 3600L) * 1000L
        val payload = WearCalibrationPayload(
            sensorId = serial,
            revision = 1L,
            valuesPrecalibrated = false,
            hideInitialWhenCalibrated = false,
            auto = WearCalibrationMode(
                doubleArrayOf(anchorTsMs.toDouble(), 100.0, 100.0 + offsetMgdl),
            ),
            raw = WearCalibrationMode(DoubleArray(0)),
            tuning = CalibrationTuning.DEFAULT,
            sourceUnitMgdlPerUnit = 18.0182,
        )

        // Phone uses Room Float (85.6 mg/dL); native wear-precision.dat delivers 856 tenths.
        ShadowNativesPrecision.historyBySensor[serial] = longArrayOf(baseSec, 856L, 823L)

        val phoneCalibratedMmol = SyncedWearCalibrationProvider.calibrateWithPayload(
            value = rawAutoMgdl / 18.0182f,
            timestamp = tMs,
            isRawMode = false,
            watchUnitMgdlPerUnit = 18.0182f,
            payload = payload,
        )
        val phoneFormatted = String.format(Locale.US, "%.1f", phoneCalibratedMmol)

        val watchHistory = NotificationHistorySource.getDisplayHistory(
            startTimeMs = (baseSec - 60L) * 1000L,
            isMmol = true,
            sensorSerial = serial,
        )
        assertEquals(1, watchHistory.size)
        val watchPoint = watchHistory.single()
        assertEquals(85.6f / 18.0182f, watchPoint.value, 1e-4f)
        assertEquals(82.3f / 18.0182f, watchPoint.rawValue, 1e-4f)

        val watchCalibratedMmol = SyncedWearCalibrationProvider.calibrateWithPayload(
            value = watchPoint.value,
            timestamp = watchPoint.timestamp,
            isRawMode = false,
            watchUnitMgdlPerUnit = 18.0182f,
            payload = payload,
        )
        val watchFormatted = String.format(Locale.US, "%.1f", watchCalibratedMmol)

        // Truncated integer native (85.0 mg/dL -> 850 tenths) would have formatted as "4.7".
        val truncatedCalibratedMmol = SyncedWearCalibrationProvider.calibrateWithPayload(
            value = 85.0f / 18.0182f,
            timestamp = tMs,
            isRawMode = false,
            watchUnitMgdlPerUnit = 18.0182f,
            payload = payload,
        )
        assertEquals("4.7", String.format(Locale.US, "%.1f", truncatedCalibratedMmol))
        assertEquals("4.8", phoneFormatted)
        assertEquals(phoneFormatted, watchFormatted)
    }

    @Test
    fun mergeLivePointRetainsRefinedHistoryAutoInAutoRawWhenRawIsAbsent() {
        val timestamp = 1_780_000_000_000L
        val exactMmol = 85.6f / 18.0182f // 4.75075... mmol/L (0.1 mg/dL precision)
        val quantizedNativeMmol = 4.8f // rounded 1-decimal mmol/L from Natives.lastglucose()
        val recentPoints = listOf(GlucosePoint(timestamp, exactMmol, 0f))
        val nativeCurrent = CurrentGlucoseSource.Snapshot(
            timeMillis = timestamp,
            valueText = "4.8",
            numericValue = quantizedNativeMmol,
            rawNumericValue = Float.NaN,
            rate = 0f,
            sensorId = "MDT:12345678",
            sensorGen = 0,
            index = 0,
            source = "native",
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = nativeCurrent,
            historyStart = timestamp - 600_000L,
            viewMode = 2, // AUTO+RAW, where Medtrum has no raw lane
            smoothAllData = false,
            smoothingMinutes = 0,
            collapseChunks = false,
        )

        assertEquals(1, processed.size)
        assertEquals(exactMmol, processed.single().value, 1e-5f)
        assertEquals(0f, processed.single().rawValue, 1e-5f)
    }

    @Test
    fun mergeLivePointRetainsRefinedHistoryAutoWhenNativeSnapshotAddsMissingRaw() {
        val timestamp = 1_780_000_000_000L
        val exactMmol = 85.6f / 18.0182f
        val quantizedNativeMmol = 4.8f
        val liveRawMmol = 4.4f
        val recentPoints = listOf(GlucosePoint(timestamp, exactMmol, 0f))
        val nativeCurrent = CurrentGlucoseSource.Snapshot(
            timeMillis = timestamp,
            valueText = "4.8",
            numericValue = quantizedNativeMmol,
            rawNumericValue = liveRawMmol,
            rate = 0f,
            sensorId = "SIBI:12345678",
            sensorGen = 0,
            index = 0,
            source = "native",
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = nativeCurrent,
            historyStart = timestamp - 600_000L,
            viewMode = 2,
            smoothAllData = false,
            smoothingMinutes = 0,
            collapseChunks = false,
        )

        assertEquals(1, processed.size)
        assertEquals(exactMmol, processed.single().value, 1e-5f)
        assertEquals(liveRawMmol, processed.single().rawValue, 1e-5f)
    }

    @Test
    fun mergeLivePointKeepsPreciseLocalCallbackOverWholeNativeHistoryInAutoRaw() {
        val timestamp = 1_780_000_000_000L
        val wholeHistoryMmol = 85.0f / 18.0182f
        val preciseLiveMmol = 85.4f / 18.0182f
        val recentPoints = listOf(GlucosePoint(timestamp, wholeHistoryMmol, 0f))
        val localCallback = CurrentGlucoseSource.Snapshot(
            timeMillis = timestamp,
            valueText = "",
            numericValue = preciseLiveMmol,
            rawNumericValue = Float.NaN,
            rate = 0f,
            sensorId = "MDT:12345678",
            sensorGen = 0,
            index = 0,
            source = "incoming",
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = localCallback,
            historyStart = timestamp - 600_000L,
            viewMode = 2,
            smoothAllData = false,
            smoothingMinutes = 0,
            collapseChunks = false,
        )

        assertEquals(1, processed.size)
        assertEquals(preciseLiveMmol, processed.single().value, 1e-5f)
        assertEquals(0f, processed.single().rawValue, 1e-5f)
    }

    @Implements(Natives::class)
    class ShadowNativesPrecision {
        companion object {
            val historyBySensor = mutableMapOf<String, LongArray>()

            @JvmStatic
            @Implementation
            fun getGlucoseHistoryForSensor(sensorName: String?, starttime: Long): LongArray? {
                if (sensorName == null) return null
                return historyBySensor[sensorName]
            }
        }
    }

    @Implements(SensorIdentity::class)
    class ShadowSensorIdentityPrecision {
        companion object {
            @JvmStatic
            @Implementation
            fun shouldUseNativeHistorySync(serial: String?): Boolean = true

            @JvmStatic
            @Implementation
            fun resolveNativeHistorySensorNames(serial: String?): List<String> =
                listOfNotNull(serial)

            @JvmStatic
            @Implementation
            fun resolveAppSensorId(serial: String?): String? = serial

            @JvmStatic
            @Implementation
            fun canonicalSensorId(serial: String?): String? = serial?.trim()
        }
    }
}
