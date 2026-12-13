package tk.glucodata

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
