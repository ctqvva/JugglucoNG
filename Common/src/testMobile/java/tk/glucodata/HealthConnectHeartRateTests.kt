package tk.glucodata

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
