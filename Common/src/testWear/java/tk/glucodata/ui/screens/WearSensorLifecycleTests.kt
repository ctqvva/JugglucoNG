package tk.glucodata.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot

class WearSensorLifecycleTests {
    private val dayMs = 86_400_000L
    private val start = 1_798_000_000_000L
    private val now = start + 15 * dayMs + 14 * 3_600_000L

    @Test fun iCanKeepsItsKnownLifetimeAfterItStartsFollowingThePhone() {
        val managed = ManagedSensorUiSnapshot(
            serial = "iCan", displayName = "iCan", deviceAddress = "",
            uiFamily = ManagedSensorUiFamily.ICAN,
            startTimeMs = start, expectedEndMs = start + 28 * dayMs,
            sensorAgeHours = 15 * 24 + 14, sensorRemainingHours = 12 * 24 + 10,
        )
        val direct = resolveWearSensorLifecycle(managed, null, now)
        val mirror = resolveWearSensorLifecycle(null, longArrayOf(
            0, 0, start, start + 15 * dayMs, start + 14 * dayMs,
            ManagedSensorUiFamily.ICAN.nativeCode.toLong(), 28 * 1440L,
        ), now)
        assertEquals("16 / 28", direct.dayValueText)
        assertEquals(direct.dayValueText, mirror.dayValueText)
        assertEquals(direct.startTimeMs, mirror.startTimeMs)
        assertNotNull(mirror.progress)
    }

    @Test fun iCanMirrorDayChangesAtTheActualDayBoundary() {
        val snapshot = longArrayOf(0, 0, start, 0, 0, ManagedSensorUiFamily.ICAN.nativeCode.toLong(), 28 * 1440L)
        assertEquals("1 / 28", resolveWearSensorLifecycle(null, snapshot, start + dayMs - 30 * 60_000L).dayValueText)
        assertEquals("2 / 28", resolveWearSensorLifecycle(null, snapshot, start + dayMs).dayValueText)
    }

    @Test fun genericMirrorDoesNotClaimItsDefaultStorageWindowIsTheSensorLifetime() {
        val mirror = resolveWearSensorLifecycle(null, longArrayOf(
            0, 0, start, start + 15 * dayMs, start + 14 * dayMs, 0, 0,
        ), now)
        assertEquals("16", mirror.dayValueText)
        assertNull(mirror.progress)
    }
}
