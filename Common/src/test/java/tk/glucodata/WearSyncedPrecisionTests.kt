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
        // After roundf in g.cpp, 85.9 mg/dL rounds to 86 mg/dL (delta 0.1 <= 0.51) and 85.5 rounds
        // to 86 (delta 0.5 <= 0.51); 100.1 mg/dL rounds to 100 and must NOT replace a local 101.
        assertEquals(85.9f, WearSyncedPrecisionStore.refineMgdl(86.0f, 859, maxDeltaMgdl = 0.51f), 0.001f)
        assertEquals(85.5f, WearSyncedPrecisionStore.refineMgdl(86.0f, 855, maxDeltaMgdl = 0.51f), 0.001f)
        assertEquals(85.4f, WearSyncedPrecisionStore.refineMgdl(85.0f, 854, maxDeltaMgdl = 0.51f), 0.001f)
        assertEquals(101.0f, WearSyncedPrecisionStore.refineMgdl(101.0f, 1001, maxDeltaMgdl = 0.51f), 0.001f)

        // Raw lane in native storage is quantized to 0.1 mmol/L (~1.8 mg/dL) steps.
        assertEquals(91.4f, WearSyncedPrecisionStore.refineMgdl(90.0f, 914, maxDeltaMgdl = 2.0f), 0.001f)

        // Never overrides a genuinely different local reading.
        assertEquals(112.0f, WearSyncedPrecisionStore.refineMgdl(112.0f, 859, maxDeltaMgdl = 0.51f), 0.001f)
        assertEquals(112.0f, WearSyncedPrecisionStore.refineMgdl(112.0f, 914, maxDeltaMgdl = 2.0f), 0.001f)

        // Never fabricates a missing reading.
        assertEquals(0f, WearSyncedPrecisionStore.refineMgdl(0f, 859, maxDeltaMgdl = 0.51f), 0.001f)
        assertTrue(WearSyncedPrecisionStore.refineMgdl(Float.NaN, 859, maxDeltaMgdl = 0.51f).isNaN())
    }

    @Test
    fun restoredSubMgdlPrecisionEliminatesCalibratedMmolRoundingDivergence() {
        val mgdlPerMmol = 18.0182f
        val ts = 1_796_909_400_000L
        // Phone calibrated 85.4 mg/dL with a small offset anchor -> sits just below 4.75 (4.7),
        // while 85.9 mg/dL rounded to 86.0 vs exact 85.9 or 85.5 vs 85.0 can cross 4.75 mmol/L.
        // Specifically: 85.4 mg/dL -> 4.7397 mmol/L + 0.015 offset = 4.7547 (4.8), whereas rounded
        // whole-integer 85 mg/dL -> 4.7174 + 0.015 = 4.7324 (4.7)!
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
            auto = WearCalibrationMode(doubleArrayOf(100.0, 100.27, (ts - 3_600_000L).toDouble())),
            raw = WearCalibrationMode(DoubleArray(0)),
        )

        val phoneMmol = 85.4f / mgdlPerMmol
        val quantizedWatchMmol = 85.0f / mgdlPerMmol
        val refinedWatchMmol = WearSyncedPrecisionStore.refineMgdl(85.0f, 854, maxDeltaMgdl = 0.51f) / mgdlPerMmol

        val phoneCal = SyncedWearCalibrationProvider.calibrateWithPayload(phoneMmol, ts, false, mgdlPerMmol, payload)
        val quantizedCal = SyncedWearCalibrationProvider.calibrateWithPayload(quantizedWatchMmol, ts, false, mgdlPerMmol, payload)
        val refinedCal = SyncedWearCalibrationProvider.calibrateWithPayload(refinedWatchMmol, ts, false, mgdlPerMmol, payload)

        // Even with roundf whole-mg/dL storage, quantization flipped 4.8 -> 4.7 mmol/L.
        assertEquals("4.8", String.format(java.util.Locale.US, "%.1f", phoneCal))
        assertEquals("4.7", String.format(java.util.Locale.US, "%.1f", quantizedCal))
        // With 0.1 mg/dL precision restoration, watch matches phone identically.
        assertEquals(phoneCal, refinedCal, 0.0001f)
        assertEquals("4.8", String.format(java.util.Locale.US, "%.1f", refinedCal))
    }

    @Test
    fun clearMinutesInvalidatesLocalOverwritesWithoutTouchingOtherMinutes() {
        val m1 = 29_948_490L
        val m2 = m1 + 1L
        val nowMs = (m2 + 5L) * minuteMs
        WearSyncedPrecisionStore.applyChunk(
            serial = serial,
            samplesByMinute = mapOf(
                m1 to WearSyncedPrecisionStore.Entry(autoMgdl10 = 854, rawMgdl10 = 0),
                m2 to WearSyncedPrecisionStore.Entry(autoMgdl10 = 869, rawMgdl10 = 0),
            ),
            nowMs = nowMs,
            persistNow = false,
        )

        WearSyncedPrecisionStore.clearMinutes(serial, listOf(m1 * minuteMs + 15_000L))

        assertNull(WearSyncedPrecisionStore.lookup(serial, m1 * minuteMs))
        assertEquals(869, WearSyncedPrecisionStore.lookup(serial, m2 * minuteMs)!!.autoMgdl10)
    }

    @Test
    fun selectAcceptedPrecisionEntriesRetainsNewSamplesOnProtectedPartialHandoffChunk() {
        val m1 = 29_948_490L
        val m2 = m1 + 1L
        val m3 = m1 + 2L
        val incoming = mapOf(
            m1 to WearSyncedPrecisionStore.Entry(1001, 0),
            m2 to WearSyncedPrecisionStore.Entry(1014, 0),
            m3 to WearSyncedPrecisionStore.Entry(1028, 0),
        )
        // After watch->phone handoff, m1 and m2 already exist locally and are protected by native;
        // m3 is newly accepted (nativeStored=1 < written=3). Only m3's precision must be kept.
        val partial = WearSync2.selectAcceptedPrecisionEntries(
            incomingByMinute = incoming,
            preExistingNativeMinutes = setOf(m1, m2),
            written = 3,
            nativeStored = 1,
            protectExisting = true,
        )
        assertEquals(setOf(m3), partial.keys)
        assertEquals(1028, partial[m3]!!.autoMgdl10)

        // When native rejects every slot (nativeStored=0), nothing is recorded.
        assertTrue(
            WearSync2.selectAcceptedPrecisionEntries(
                incomingByMinute = incoming,
                preExistingNativeMinutes = setOf(m1, m2),
                written = 3,
                nativeStored = 0,
                protectExisting = true,
            ).isEmpty(),
        )

        // Ordinary peer-only chunk where native accepts all samples keeps every entry (incl. corrections).
        val full = WearSync2.selectAcceptedPrecisionEntries(
            incomingByMinute = incoming,
            preExistingNativeMinutes = setOf(m1, m2),
            written = 3,
            nativeStored = 3,
            protectExisting = false,
        )
        assertEquals(incoming, full)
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
