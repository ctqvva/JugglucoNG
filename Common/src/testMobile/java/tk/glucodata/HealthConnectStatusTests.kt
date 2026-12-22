package tk.glucodata

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectStatusTests {
    private val writeGlucose = HealthPermission.getWritePermission(BloodGlucoseRecord::class)
    private val readSteps = HealthPermission.getReadPermission(StepsRecord::class)
    private val readExercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val readWeight = HealthPermission.getReadPermission(WeightRecord::class)
    private val readBloodPressure = HealthPermission.getReadPermission(BloodPressureRecord::class)
    private val readHeartRate = HealthPermission.getReadPermission(HeartRateRecord::class)
    private val readRestingHeartRate = HealthPermission.getReadPermission(RestingHeartRateRecord::class)
    private val readBackground = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

    @Test
    fun sdkUnavailableAndUpdateRequiredStatesOverrideToggles() {
        val unavailable = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.UNAVAILABLE,
            granted = setOf(writeGlucose),
            supportsBackgroundRead = true,
        )
        assertFalse(unavailable.isAvailable)
        assertEquals(0, unavailable.grantedCount)
        assertEquals(
            HealthConnectConnectionStatus.UNAVAILABLE,
            unavailable.connectionStatus(
                glucoseExport = true, activityImport = true, weightImport = true, heartRateImport = true,
            ),
        )
        assertTrue(unavailable.missingRequiredPermissions(true, true, true, true).isEmpty())

        val updateRequired = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.UPDATE_REQUIRED,
            granted = emptySet(),
            supportsBackgroundRead = false,
        )
        assertEquals(
            HealthConnectConnectionStatus.UPDATE_REQUIRED,
            updateRequired.connectionStatus(glucoseExport = true, activityImport = false),
        )
    }

    @Test
    fun availableWithNoEnabledDataTypesIsNotConnected() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = emptySet(),
            supportsBackgroundRead = true,
        )
        assertEquals(
            HealthConnectConnectionStatus.NOT_CONNECTED,
            state.connectionStatus(glucoseExport = false, activityImport = false, weightImport = false, heartRateImport = false),
        )
        assertTrue(state.permissionsToRequest(false, false, false, false).isEmpty())
    }

    @Test
    fun foregroundActivityOrWeightGrantSatisfiesConnectedWithoutBackgroundPermission() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = setOf(readSteps, readWeight),
            supportsBackgroundRead = true,
        )
        assertTrue(state.activityGranted)
        assertTrue(state.readWeightGranted)
        assertFalse(state.readBackgroundGranted)
        assertEquals(2, state.grantedCount)
        assertEquals(8, state.totalKnownPermissions)
        assertEquals(
            HealthConnectConnectionStatus.CONNECTED,
            state.connectionStatus(glucoseExport = false, activityImport = true, weightImport = true, heartRateImport = false),
        )
        assertTrue(state.missingRequiredPermissions(false, true, true, false, false).isEmpty())
    }

    @Test
    fun missingPermissionsOnlyIncludeEnabledDataTypes() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = setOf(writeGlucose),
            supportsBackgroundRead = true,
        )
        // Only heart rate is enabled and missing; must not request steps, exercise, weight, or background.
        assertEquals(
            HealthConnectConnectionStatus.PERMISSIONS_NEEDED,
            state.connectionStatus(glucoseExport = true, activityImport = false, weightImport = false, heartRateImport = true),
        )
        assertEquals(
            setOf(readHeartRate),
            state.permissionsToRequest(glucoseExport = true, activityImport = false, weightImport = false, heartRateImport = true),
        )

        // Only weight is enabled and missing; requests weight + optional background, not steps/exercise/BP.
        assertEquals(
            setOf(readWeight, readBackground),
            state.permissionsToRequest(glucoseExport = true, activityImport = false, weightImport = true, bloodPressureImport = false, heartRateImport = false),
        )

        // Only blood pressure is enabled and missing; requests BP + optional background, not steps/exercise/weight.
        assertEquals(
            setOf(readBloodPressure, readBackground),
            state.permissionsToRequest(glucoseExport = true, activityImport = false, weightImport = false, bloodPressureImport = true, heartRateImport = false),
        )

        // Only resting heart rate is enabled and missing; requests resting HR alone, no background/steps/BP.
        assertEquals(
            setOf(readRestingHeartRate),
            state.permissionsToRequest(
                glucoseExport = true, activityImport = false, weightImport = false,
                bloodPressureImport = false, heartRateImport = false, restingHeartRateImport = true,
            ),
        )

        // Activity enabled and missing core permissions requests steps, exercise, and optional background.
        assertEquals(
            setOf(readSteps, readExercise, readBackground),
            state.permissionsToRequest(glucoseExport = true, activityImport = true, weightImport = false, bloodPressureImport = false, heartRateImport = false),
        )
    }

    @Test
    fun grantedCountExcludesBackgroundWhenUnsupported() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = setOf(
                writeGlucose, readSteps, readExercise, readWeight, readBloodPressure,
                readHeartRate, readRestingHeartRate, readBackground,
            ),
            supportsBackgroundRead = false,
        )
        assertEquals(7, state.grantedCount)
        assertEquals(7, state.totalKnownPermissions)
        assertFalse(state.readBackgroundGranted)
        assertEquals(
            HealthConnectConnectionStatus.CONNECTED,
            state.connectionStatus(
                glucoseExport = true, activityImport = true, weightImport = true,
                bloodPressureImport = true, heartRateImport = true, restingHeartRateImport = true,
            ),
        )
    }

    @Test
    fun pauseSnapshotRoundTripsAndIgnoresEmptyOrUnknownValues() {
        val snapshot = HealthConnectPauseSnapshot(
            glucoseExport = true,
            activityImport = false,
            weightImport = true,
            bloodPressureImport = true,
            heartRateImport = true,
            restingHeartRateImport = true,
        )
        assertFalse(snapshot.isEmpty)
        assertEquals(snapshot, HealthConnectPauseSnapshot.decode(snapshot.encode()))

        assertTrue(HealthConnectPauseSnapshot().isEmpty)
        assertNull(HealthConnectPauseSnapshot.decode(null))
        assertNull(HealthConnectPauseSnapshot.decode(""))
        assertNull(HealthConnectPauseSnapshot.decode("unknown_future_type"))
    }
}
