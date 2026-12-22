package tk.glucodata

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectHeartRateTests {
    // Setting the activity toggle on requests the activity set again; heart rate must not
    // ride along, or a user who denies it would be asked on every toggle.
    @Test
    fun heartRatePermissionIsNotPartOfTheActivityRequest() {
        val missing = healthConnectActivityPermissions(emptySet(), supportsBackground = true).missing
        assertFalse(HealthConnectHeartRate.readPermission in missing)
        assertEquals(HealthPermission.getReadPermission(HeartRateRecord::class), HealthConnectHeartRate.readPermission)
    }

    // Final review I1: on Android 9-13 without the Health Connect app, launching the request
    // can throw. Without Health Connect there is nothing to ask for, and no "permission needed".
    @Test
    fun noPermissionIsAskedForOrNeededWithoutHealthConnect() {
        val missing = HeartRateAccess(sdkAvailable = false, granted = false)
        assertFalse(missing.permissionNeeded)
        assertFalse(missing.shouldRequest(tk.glucodata.ui.HeartRateChartView.LINE))
        val denied = HeartRateAccess(sdkAvailable = true, granted = false)
        assertTrue(denied.permissionNeeded)
        assertTrue(denied.shouldRequest(tk.glucodata.ui.HeartRateChartView.LINE))
        assertFalse(denied.shouldRequest(tk.glucodata.ui.HeartRateChartView.OFF))
        assertFalse(HeartRateAccess(sdkAvailable = true, granted = true).shouldRequest(tk.glucodata.ui.HeartRateChartView.STRIP))
    }

    @Test
    fun restingHeartRatePermissionIsIsolatedFromActivityAndWeight() {
        val missing = healthConnectActivityPermissions(
            emptySet(), supportsBackground = true, activityEnabled = true, weightEnabled = true,
        ).missing
        assertFalse(HealthConnectRestingHeartRate.readPermission in missing)
        assertEquals(
            HealthPermission.getReadPermission(RestingHeartRateRecord::class),
            HealthConnectRestingHeartRate.readPermission,
        )
    }

    @Test
    fun oneToOnePairingPrioritizesExactMatchAndNeverDuplicatesOnePulseAcrossTwoMeasurements() {
        val t0 = 1_700_000_000_000L
        val beurer = "com.beurer.healthmanagerpro"
        val bp1 = HealthConnectBloodPressureSample("bp-1", t0, 128, 82, beurer, "HealthManager Pro")
        val bp2 = HealthConnectBloodPressureSample("bp-2", t0 + 50_000L, 124, 79, beurer, "HealthManager Pro")

        // Initial read: two BP readings 50s apart and only one resting pulse at 09:00:50.
        // Exact match (bp2, delta=0) gets the pulse; bp1 stays unpaired (null).
        val singlePulse = listOf(RestingPulseCandidate("rhr-2", t0 + 50_000L, bpm = 72, originPackage = beurer))
        val pairedInitial = pairRestingPulsesToBloodPressure(listOf(bp1, bp2), singlePulse)
        assertNull(pairedInitial[0].pulseBpm)
        assertEquals(72, pairedInitial[1].pulseBpm)

        // Two pulses present: both measurements get their own 1-to-1 pulse.
        val twoPulses = listOf(
            RestingPulseCandidate("rhr-1", t0, bpm = 66, originPackage = beurer),
            RestingPulseCandidate("rhr-2", t0 + 50_000L, bpm = 72, originPackage = beurer),
        )
        val pairedBoth = pairRestingPulsesToBloodPressure(listOf(bp1, bp2), twoPulses)
        assertEquals(66, pairedBoth[0].pulseBpm)
        assertEquals(72, pairedBoth[1].pulseBpm)

        // One of the two pulses (rhr-1) is deleted on refresh: bp2 keeps 72, bp1 clears to null
        // rather than stealing bp2's pulse.
        val afterDeletion = pairRestingPulsesToBloodPressure(pairedBoth, singlePulse)
        assertNull(afterDeletion[0].pulseBpm)
        assertEquals(72, afterDeletion[1].pulseBpm)
    }

    @Test
    fun pairingRespectsSameOriginWindowPlausibilityAndEmptyInputs() {
        val t0 = 1_700_000_000_000L
        val beurer = "com.beurer.healthmanagerpro"
        val watch = "com.sec.android.app.shealth"
        val bp = HealthConnectBloodPressureSample("bp-1", t0, 126, 80, beurer, "HealthManager Pro")

        // Empty candidates or empty BP list.
        assertTrue(pairRestingPulsesToBloodPressure(emptyList(), emptyList()).isEmpty())
        assertNull(pairRestingPulsesToBloodPressure(listOf(bp), emptyList()).single().pulseBpm)

        // Watch pulse (different origin), out-of-window (+61s), and implausible (999 bpm) are ignored;
        // closest valid same-origin (+10s) wins over farther same-origin (-25s).
        val candidates = listOf(
            RestingPulseCandidate("rhr-watch", t0 + 5_000L, bpm = 60, originPackage = watch),
            RestingPulseCandidate("rhr-far", t0 + 61_000L, bpm = 75, originPackage = beurer),
            RestingPulseCandidate("rhr-near", t0 + 10_000L, bpm = 72, originPackage = beurer),
            RestingPulseCandidate("rhr-mid", t0 - 25_000L, bpm = 70, originPackage = beurer),
            RestingPulseCandidate("rhr-bad", t0 + 1_000L, bpm = 999, originPackage = beurer),
        )
        assertEquals(72, pairRestingPulsesToBloodPressure(listOf(bp), candidates).single().pulseBpm)

        // Only mismatched origin / outside window leaves pulse null.
        assertNull(
            pairRestingPulsesToBloodPressure(
                listOf(bp),
                listOf(
                    RestingPulseCandidate("rhr-watch", t0, bpm = 58, originPackage = watch),
                    RestingPulseCandidate("rhr-far", t0 + 61_000L, bpm = 72, originPackage = beurer),
                ),
            ).single().pulseBpm
        )
    }
}
