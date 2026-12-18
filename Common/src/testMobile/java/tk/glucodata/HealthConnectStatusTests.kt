package tk.glucodata

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectStatusTests {
    private val writeGlucose = HealthPermission.getWritePermission(BloodGlucoseRecord::class)
    private val readSteps = HealthPermission.getReadPermission(StepsRecord::class)
    private val readExercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val readHeartRate = HealthPermission.getReadPermission(HeartRateRecord::class)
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
            unavailable.connectionStatus(glucoseExport = true, activityImport = true, heartRateImport = true),
        )
        assertTrue(unavailable.missingRequiredPermissions(true, true, true).isEmpty())

        val updateRequired = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.UPDATE_REQUIRED,
            granted = emptySet(),
            supportsBackgroundRead = false,
        )
        assertEquals(
            HealthConnectConnectionStatus.UPDATE_REQUIRED,
            updateRequired.connectionStatus(glucoseExport = true, activityImport = false, heartRateImport = false),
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
            state.connectionStatus(glucoseExport = false, activityImport = false, heartRateImport = false),
        )
        assertTrue(state.permissionsToRequest(false, false, false).isEmpty())
    }

    @Test
    fun foregroundActivityGrantSatisfiesConnectedWithoutBackgroundPermission() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = setOf(readSteps),
            supportsBackgroundRead = true,
        )
        assertTrue(state.activityGranted)
        assertFalse(state.readBackgroundGranted)
        assertEquals(1, state.grantedCount)
        assertEquals(5, state.totalKnownPermissions)
        assertEquals(
            HealthConnectConnectionStatus.CONNECTED,
            state.connectionStatus(glucoseExport = false, activityImport = true, heartRateImport = false),
        )
        assertTrue(state.missingRequiredPermissions(false, true, false).isEmpty())
    }

    @Test
    fun missingPermissionsOnlyIncludeEnabledDataTypes() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = setOf(writeGlucose),
            supportsBackgroundRead = true,
        )
        // Only heart rate is enabled and missing; must not request steps, exercise, or background.
        assertEquals(
            HealthConnectConnectionStatus.PERMISSIONS_NEEDED,
            state.connectionStatus(glucoseExport = true, activityImport = false, heartRateImport = true),
        )
        assertEquals(
            setOf(readHeartRate),
            state.permissionsToRequest(glucoseExport = true, activityImport = false, heartRateImport = true),
        )

        // Activity enabled and missing core permissions requests steps, exercise, and optional background.
        assertEquals(
            setOf(readSteps, readExercise, readBackground),
            state.permissionsToRequest(glucoseExport = true, activityImport = true, heartRateImport = false),
        )
    }

    @Test
    fun grantedCountExcludesBackgroundWhenUnsupported() {
        val state = HealthConnectPermissionState.fromGrantedPermissions(
            sdkState = HealthConnectSdkState.AVAILABLE,
            granted = setOf(writeGlucose, readSteps, readExercise, readHeartRate, readBackground),
            supportsBackgroundRead = false,
        )
        assertEquals(4, state.grantedCount)
        assertEquals(4, state.totalKnownPermissions)
        assertFalse(state.readBackgroundGranted)
        assertEquals(
            HealthConnectConnectionStatus.CONNECTED,
            state.connectionStatus(glucoseExport = true, activityImport = true, heartRateImport = true),
        )
    }
}
