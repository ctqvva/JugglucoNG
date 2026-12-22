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
    fun restingHeartRatePermissionIsIsolatedFromActivityAndBloodPressure() {
        val missing = healthConnectActivityPermissions(
            emptySet(), supportsBackground = true, activityEnabled = true, weightEnabled = true, bloodPressureEnabled = true,
        ).missing
        assertFalse(HealthConnectRestingHeartRate.readPermission in missing)
        assertEquals(
            HealthPermission.getReadPermission(RestingHeartRateRecord::class),
            HealthConnectRestingHeartRate.readPermission,
        )
    }

    @Test
    fun matchingRestingPulsePairsOnlySameOriginWithinWindow() {
        val bpTime = 1_700_000_000_000L
        val beurer = "com.beurer.healthmanagerpro"
        val watch = "com.sec.android.app.shealth"

        // Empty case returns null.
        assertNull(matchRestingPulseForBloodPressure(bpTime, beurer, emptyList()))

        val candidates = listOf(
            RestingPulseCandidate(bpTime + 5_000L, bpm = 60, originPackage = watch),
            RestingPulseCandidate(bpTime + 120_000L, bpm = 75, originPackage = beurer),
            RestingPulseCandidate(bpTime + 10_000L, bpm = 72, originPackage = beurer),
            RestingPulseCandidate(bpTime - 25_000L, bpm = 70, originPackage = beurer),
            RestingPulseCandidate(bpTime + 1_000L, bpm = 999, originPackage = beurer),
        )
        // Picks closest plausible same-origin reading within ±60s (ignores watch, >60s, and 999 bpm).
        assertEquals(72, matchRestingPulseForBloodPressure(bpTime, beurer, candidates))

        // Different origin or outside window does not match.
        assertNull(
            matchRestingPulseForBloodPressure(
                bpTime,
                beurer,
                listOf(
                    RestingPulseCandidate(bpTime, bpm = 58, originPackage = watch),
                    RestingPulseCandidate(bpTime + 61_000L, bpm = 72, originPackage = beurer),
                ),
            )
        )
    }
}
