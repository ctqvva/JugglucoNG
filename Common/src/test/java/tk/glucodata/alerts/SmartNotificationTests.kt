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
    fun highAndVeryHighUseTheirOwnFirstCrossings() {
        val delay = SmartNotificationDelay()
        val settings = SmartNotificationSettings()
        val bolusAt = crossedAt - minute
        val veryHighAt = crossedAt + 3 * minute
        val both = setOf(AlertType.HIGH, AlertType.VERY_HIGH)

        delay.observe(setOf(AlertType.HIGH), crossedAt)
        assertTrue(delay.shouldDefer(AlertType.HIGH, settings, bolusAt, crossedAt, true))
        delay.observe(both, veryHighAt)
        assertTrue(delay.shouldDefer(AlertType.VERY_HIGH, settings, bolusAt, veryHighAt, true))

        val highDeadline = crossedAt + 15 * minute
        delay.observe(both, highDeadline)
        assertFalse(delay.shouldDefer(AlertType.HIGH, settings, bolusAt, highDeadline, true))
        assertTrue(delay.shouldDefer(AlertType.VERY_HIGH, settings, bolusAt, highDeadline, true))

        val veryHighDeadline = veryHighAt + 15 * minute
        assertTrue(delay.shouldDefer(AlertType.VERY_HIGH, settings, bolusAt, veryHighDeadline, false))
        assertFalse(delay.shouldDefer(AlertType.VERY_HIGH, settings, bolusAt, veryHighDeadline, true))
    }

    @Test
    fun veryHighWorksOnItsOwnAndRechecksTheBolusAfterRecovery() {
        val delay = SmartNotificationDelay()
        val settings = SmartNotificationSettings()
        val onlyVeryHigh = setOf(AlertType.VERY_HIGH)
        val bolusAt = crossedAt - 5 * minute

        delay.observe(onlyVeryHigh, crossedAt)
        assertTrue(delay.shouldDefer(AlertType.VERY_HIGH, settings, bolusAt, crossedAt, true))
        delay.observe(emptySet(), crossedAt + minute)
        delay.observe(onlyVeryHigh, crossedAt + 2 * minute)
        assertFalse(delay.shouldDefer(AlertType.VERY_HIGH, settings, bolusAt, crossedAt + 2 * minute, true))
    }

    @Test
    fun lowAndPredictiveAlertsAreOutsideTheBolusDelay() {
        val types = setOf(AlertType.LOW, AlertType.VERY_LOW, AlertType.PRE_HIGH, AlertType.PRE_LOW)
        val delay = SmartNotificationDelay()
        delay.observe(types, crossedAt)
        for (type in types) {
            assertFalse(delay.shouldDefer(type, SmartNotificationSettings(), crossedAt, crossedAt, true))
        }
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
