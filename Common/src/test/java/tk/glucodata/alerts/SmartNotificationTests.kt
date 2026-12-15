package tk.glucodata.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.WearAlertConfigSync

class SmartNotificationTests {
    private val crossedAt = 1_800_000_000_000L
    private val minute = 60_000L

    @Test
    fun recentBolusDefersHighFromTheFirstCrossing() {
        val settings = SmartNotificationSettings()
        assertEquals(crossedAt + 15 * minute, settings.delayDeadline(crossedAt, crossedAt - 5 * minute))
        assertEquals(crossedAt + 15 * minute, settings.delayDeadline(crossedAt, crossedAt))
        assertNull(settings.delayDeadline(crossedAt, crossedAt - 5 * minute - 1))
        assertNull(settings.delayDeadline(crossedAt, crossedAt + 1))
        assertNull(settings.delayDeadline(crossedAt, 0))
    }

    @Test
    fun disabledAndCustomWindows() {
        assertNull(SmartNotificationSettings(enabled = false).delayDeadline(crossedAt, crossedAt))
        val settings = SmartNotificationSettings(quietMinutes = 20, lookbackMinutes = 3)
        assertEquals(crossedAt + 20 * minute, settings.delayDeadline(crossedAt, crossedAt - 3 * minute))
        assertNull(settings.delayDeadline(crossedAt, crossedAt - 4 * minute))
    }

    @Test
    fun openingAndClosingThresholdsUseTheDisplayedUnits() {
        val mmolHigh = StandardGlucoseAlertCondition(9.9f, 9.9f, 10f)
        val mgdlHigh = StandardGlucoseAlertCondition(179f, 179f, 180f)
        val mgdlLow = StandardGlucoseAlertCondition(71f, 71f, 70f)
        assertTrue(StandardGlucoseAlertEvaluator.hasRecovered(AlertType.HIGH, mmolHigh))
        assertTrue(StandardGlucoseAlertEvaluator.hasRecovered(AlertType.HIGH, mgdlHigh))
        assertTrue(StandardGlucoseAlertEvaluator.hasRecovered(AlertType.LOW, mgdlLow))
        assertFalse(StandardGlucoseAlertEvaluator.hasRecovered(AlertType.PRE_HIGH, mgdlHigh))
        assertFalse(StandardGlucoseAlertEvaluator.hasRecovered(AlertType.HIGH, mgdlHigh.copy(glucoseValue = 180f)))
    }

    @Test
    fun phoneSettingsAndBolusEvidenceRoundTripWithoutChangingTheWireVersion() {
        val now = System.currentTimeMillis()
        val snapshot = WearAlertConfigSync.Snapshot(
            sourceIsMmol = false,
            configs = listOf(AlertDefaults.defaultConfig(AlertType.HIGH, false)),
            smartNotification = SmartNotificationSettings(false, 23, 8),
            smartBolus = SmartNotificationBolus(now, now - minute),
        )
        val decoded = WearAlertConfigSync.decode(WearAlertConfigSync.encode(snapshot))
        assertEquals(snapshot.smartNotification, decoded?.smartNotification)
        assertEquals(snapshot.smartBolus, decoded?.smartBolus)

        val legacy = snapshot.copy(smartNotification = null, smartBolus = null)
        val legacyDecoded = WearAlertConfigSync.decode(WearAlertConfigSync.encode(legacy))
        assertNull(legacyDecoded?.smartNotification)
        assertNull(legacyDecoded?.smartBolus)
    }
}
