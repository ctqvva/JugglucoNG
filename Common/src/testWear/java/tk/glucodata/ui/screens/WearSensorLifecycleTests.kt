package tk.glucodata.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import tk.glucodata.WearICanLifecycleStore
import tk.glucodata.WearICanLifecycle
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

    @Test fun phoneFollowerUsesActualActivationNotTheReservedHistoryOrigin() {
        val trueStart = now - 20 * dayMs - 3_600_000L
        val shellStart = now - 14 * dayMs - 3_600_000L
        val syntheticShell = longArrayOf(0, 0, shellStart, 0, 0, 0, 0)
        assertEquals("15", resolveWearSensorLifecycle(null, syntheticShell, now).dayValueText)
        val mirrored = WearICanLifecycle(trueStart, trueStart + 28 * dayMs)
        val follower = resolveWearSensorLifecycle(null, syntheticShell, now, mirrored)
        assertEquals(trueStart, follower.startTimeMs)
        assertEquals("21 / 28", follower.dayValueText)
        assertNotNull(follower.progress)
        assertEquals("22 / 28", resolveWearSensorLifecycle(null, syntheticShell, now + dayMs, mirrored).dayValueText)
    }

    @Test fun followerMetadataDoesNotGuessBetweenCollidingSensorAliases() {
        val full1 = "12345abcdef12345"
        val full2 = "67890abcdef12345"
        val alias = full1.takeLast(11)
        assertEquals(full1, WearICanLifecycleStore.storedKey(alias, setOf(full1)))
        assertNull(WearICanLifecycleStore.storedKey(alias, setOf(full1, full2)))
        assertEquals(full2, WearICanLifecycleStore.storedKey(full2, setOf(full1, full2)))
    }

    @Test fun genericMirrorDoesNotClaimItsDefaultStorageWindowIsTheSensorLifetime() {
        val mirror = resolveWearSensorLifecycle(null, longArrayOf(
            0, 0, start, start + 15 * dayMs, start + 14 * dayMs, 0, 0,
        ), now)
        assertEquals("16", mirror.dayValueText)
        assertNull(mirror.progress)
    }
}
