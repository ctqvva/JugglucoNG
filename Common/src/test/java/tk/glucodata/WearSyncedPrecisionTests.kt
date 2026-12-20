package tk.glucodata

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tk.glucodata.data.calibration.CalibrationTuning

class WearSyncedPrecisionTests {

    private val serial = "493008040"
    private val minuteMs = 60_000L

    @Before
    fun setup() {
        WearSyncedPrecisionStore.clearForTests()
    }

    @After
    fun tearDown() {
        WearSyncedPrecisionStore.clearForTests()
    }

    @Test
    fun refinesSubMgdlAutoAndRawPrecisionWithinQuantizationBoundOnly() {
        // Issue #1046 scenario: Medtrum reports 85.9 mg/dL (4.767 mmol/L -> 4.8), while native
        // integer storage previously floored it to 85 mg/dL (4.717 mmol/L -> 4.7).
        assertEquals(85.9f, WearSyncedPrecisionStore.refineMgdl(85.0f, 859, maxDeltaMgdl = 1.0f), 0.001f)
        assertEquals(85.9f, WearSyncedPrecisionStore.refineMgdl(86.0f, 859, maxDeltaMgdl = 1.0f), 0.001f)

        // Raw lane in native storage is quantized to 0.1 mmol/L (~1.8 mg/dL) steps.
        assertEquals(91.4f, WearSyncedPrecisionStore.refineMgdl(90.0f, 914, maxDeltaMgdl = 2.0f), 0.001f)

        // Never overrides a genuinely different local reading.
        assertEquals(112.0f, WearSyncedPrecisionStore.refineMgdl(112.0f, 859, maxDeltaMgdl = 1.0f), 0.001f)
        assertEquals(112.0f, WearSyncedPrecisionStore.refineMgdl(112.0f, 914, maxDeltaMgdl = 2.0f), 0.001f)

        // Never fabricates a missing reading.
        assertEquals(0f, WearSyncedPrecisionStore.refineMgdl(0f, 859, maxDeltaMgdl = 1.0f), 0.001f)
        assertTrue(WearSyncedPrecisionStore.refineMgdl(Float.NaN, 859, maxDeltaMgdl = 1.0f).isNaN())
    }

    @Test
    fun restoredSubMgdlPrecisionEliminatesCalibratedMmolRoundingDivergence() {
        val mgdlPerMmol = 18.0182f
        val ts = 1_796_909_400_000L
        // Phone calibrated 85.9 mg/dL with a small offset anchor -> sits just above 4.75 mmol/L (4.8).
        val payload = WearCalibrationPayload(
            sensorId = serial,
            revision = 1L,
            valuesPrecalibrated = false,
            hideInitialWhenCalibrated = true,
            overwriteSensorValues = false,
            autoIntegratedByDriver = false,
            rawIntegratedByDriver = false,
            tuning = CalibrationTuning.DEFAULT.copy(algorithm = "offset", applyToPast = true),
            rawTuning = CalibrationTuning.DEFAULT.copy(algorithm = "offset", applyToPast = true),
            sourceUnitMgdlPerUnit = mgdlPerMmol.toDouble(),
            auto = WearCalibrationMode(doubleArrayOf(100.0, 100.5, (ts - 3_600_000L).toDouble())),
            raw = WearCalibrationMode(DoubleArray(0)),
        )

        val phoneMmol = 85.9f / mgdlPerMmol
        val truncatedWatchMmol = 85.0f / mgdlPerMmol
        val refinedWatchMmol = WearSyncedPrecisionStore.refineMgdl(85.0f, 859, maxDeltaMgdl = 1.0f) / mgdlPerMmol

        val phoneCal = SyncedWearCalibrationProvider.calibrateWithPayload(phoneMmol, ts, false, mgdlPerMmol, payload)
        val truncatedCal = SyncedWearCalibrationProvider.calibrateWithPayload(truncatedWatchMmol, ts, false, mgdlPerMmol, payload)
        val refinedCal = SyncedWearCalibrationProvider.calibrateWithPayload(refinedWatchMmol, ts, false, mgdlPerMmol, payload)

        // Without precision restoration, truncation flipped 4.8 -> 4.7 mmol/L.
        assertEquals("4.8", String.format(java.util.Locale.US, "%.1f", phoneCal))
        assertEquals("4.7", String.format(java.util.Locale.US, "%.1f", truncatedCal))
        // With precision restoration, watch matches phone identically.
        assertEquals(phoneCal, refinedCal, 0.0001f)
        assertEquals("4.8", String.format(java.util.Locale.US, "%.1f", refinedCal))
    }

    @Test
    fun nativeLiveSnapshotRefinesMmolValueOnWearAndProtectsMobileAndDivergentLocalValues() {
        val m = 29_948_490L
        val ts = m * minuteMs + 12_000L
        WearSyncedPrecisionStore.applyChunk(
            serial = serial,
            samplesByMinute = mapOf(m to WearSyncedPrecisionStore.Entry(autoMgdl10 = 859, rawMgdl10 = 0)),
            nowMs = ts + minuteMs,
            persistNow = false,
        )

        // Watch native lastglucose() rounded 85 / 18.0 -> 4.7; refined restores 85.9 / 18.0182 = 4.7674.
        val refined = CurrentGlucoseSource.refineWearNativeDisplayValue(
            sensorId = serial,
            timeMillis = ts,
            numericValue = 4.7f,
            isMmol = true,
            isWearable = true,
        )
        assertEquals(85.9f / 18.0182f, refined, 0.0005f)

        // Mobile path is untouched.
        val mobile = CurrentGlucoseSource.refineWearNativeDisplayValue(
            sensorId = serial,
            timeMillis = ts,
            numericValue = 4.7f,
            isMmol = true,
            isWearable = false,
        )
        assertEquals(4.7f, mobile, 0.0001f)

        // Divergent local reading (6.0 mmol/L) is never overwritten by an older synced entry.
        val divergent = CurrentGlucoseSource.refineWearNativeDisplayValue(
            sensorId = serial,
            timeMillis = ts,
            numericValue = 6.0f,
            isMmol = true,
            isWearable = true,
        )
        assertEquals(6.0f, divergent, 0.0001f)
    }

    @Test
    fun onlyIfMissingPreservesExistingEntriesAndClearSensorDropsThem() {
        val m1 = 29_900_000L
        val m2 = m1 + 1L
        val nowMs = (m2 + 5L) * minuteMs

        WearSyncedPrecisionStore.applyChunk(
            serial = serial,
            samplesByMinute = mapOf(m1 to WearSyncedPrecisionStore.Entry(autoMgdl10 = 1004, rawMgdl10 = 982)),
            nowMs = nowMs,
            persistNow = false,
        )
        // Repair/local-owner backfill must not overwrite m1, while still filling m2.
        WearSyncedPrecisionStore.applyChunk(
            serial = serial,
            samplesByMinute = mapOf(
                m1 to WearSyncedPrecisionStore.Entry(autoMgdl10 = 1200, rawMgdl10 = 1180),
                m2 to WearSyncedPrecisionStore.Entry(autoMgdl10 = 1018, rawMgdl10 = 0),
            ),
            nowMs = nowMs,
            persistNow = false,
            onlyIfMissing = true,
        )

        assertEquals(1004, WearSyncedPrecisionStore.lookup(serial, m1 * minuteMs)!!.autoMgdl10)
        assertEquals(1018, WearSyncedPrecisionStore.lookup(serial, m2 * minuteMs)!!.autoMgdl10)

        WearSyncedPrecisionStore.clearSensor(serial)
        assertNull(WearSyncedPrecisionStore.lookup(serial, m1 * minuteMs))
        assertNull(WearSyncedPrecisionStore.lookup(serial, m2 * minuteMs))
    }

    @Test
    fun coalescesDiskWritesPrunesExpiredAndRetainsNewestSixteenSensors() {
        val oldMinute = 29_000_000L
        val recentBaseMinute = oldMinute + 20L * 24L * 60L
        val nowMs = (recentBaseMinute + 100L) * minuteMs
        val tmpFile = File.createTempFile("wear_synced_precision_test", ".bin")
        try {
            WearSyncedPrecisionStore.fileOverrideForTests = tmpFile
            WearSyncedPrecisionStore.writeCountForTests = 0

            // Seed an expired sensor.
            WearSyncedPrecisionStore.applyChunk(
                serial = "EXPIRED_SENSOR",
                samplesByMinute = mapOf(oldMinute to WearSyncedPrecisionStore.Entry(1103, 0)),
                nowMs = (oldMinute + 5L) * minuteMs,
                persistNow = false,
            )

            // Intermediate chunks for 19 sensors should not write to disk yet.
            for (i in 1..19) {
                val m = recentBaseMinute + i.toLong()
                WearSyncedPrecisionStore.applyChunk(
                    serial = "SENSOR_$i",
                    samplesByMinute = mapOf(m to WearSyncedPrecisionStore.Entry(1000 + i * 3, 950 + i * 2)),
                    nowMs = nowMs,
                    persistNow = false,
                )
            }
            assertEquals(0, WearSyncedPrecisionStore.writeCountForTests)

            // Final chunk for sensor 20 flushes once atomically.
            val m20 = recentBaseMinute + 20L
            WearSyncedPrecisionStore.applyChunk(
                serial = "SENSOR_20",
                samplesByMinute = mapOf(m20 to WearSyncedPrecisionStore.Entry(1060, 990)),
                nowMs = nowMs,
                persistNow = true,
            )
            assertEquals(1, WearSyncedPrecisionStore.writeCountForTests)

            // Reload from disk and verify pruning + newest 16 sensors retained.
            WearSyncedPrecisionStore.fileOverrideForTests = null
            WearSyncedPrecisionStore.clearForTests()
            WearSyncedPrecisionStore.readFile(tmpFile)

            assertNull(WearSyncedPrecisionStore.lookup("EXPIRED_SENSOR", oldMinute * minuteMs))
            for (i in 1..4) {
                assertNull(WearSyncedPrecisionStore.lookup("SENSOR_$i", (recentBaseMinute + i.toLong()) * minuteMs))
            }
            for (i in 5..20) {
                val entry = WearSyncedPrecisionStore.lookup("SENSOR_$i", (recentBaseMinute + i.toLong()) * minuteMs)
                assertNotNull("expected SENSOR_$i to survive", entry)
                assertEquals(1000 + i * 3, entry!!.autoMgdl10)
                assertEquals(950 + i * 2, entry.rawMgdl10)
            }
        } finally {
            WearSyncedPrecisionStore.clearForTests()
            tmpFile.delete()
        }
    }
}
