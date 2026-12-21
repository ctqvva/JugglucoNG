package tk.glucodata.ui.restricted

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.RestrictedMode
import tk.glucodata.RestrictedModeConfig
import tk.glucodata.RestrictedModeState
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.components.SensorType

class RestrictedModeRoutesTests {
    private val closed = RestrictedModeConfig(enabled = true, allowJournal = false, allowCalibration = false)
    private val open = RestrictedModeConfig(enabled = true, allowJournal = true, allowCalibration = true)

    @Test fun everydayScreensStayOpen() {
        for (route in listOf(null, "dashboard", "stats", "sensors", "history", "settings", "settings/cgm-readiness", "settings/language")) {
            assertTrue(route.toString(), RestrictedModeRoutes.isOpenWhileLocked(route, closed))
        }
    }

    @Test fun everythingUnderSettingsButReadinessNeedsFullMode() {
        for (route in listOf(
            "settings/restricted-mode",
            "settings/restricted-mode/pin",
            "settings/alerts",
            "settings/data-smoothing",
            "settings/calibrations",
            "settings/calibrations/model-table",
            "settings/journal/history",
            "settings/debug",
        )) {
            assertFalse(route, RestrictedModeRoutes.isOpenWhileLocked(route, open))
        }
    }

    @Test fun journalFollowsItsSwitch() {
        assertFalse(RestrictedModeRoutes.isOpenWhileLocked("journal", closed))
        assertTrue(RestrictedModeRoutes.isOpenWhileLocked("journal", open))
    }

    @Test fun calibrationScreensNeedFullModeEvenWhenCalibrationIsAllowed() {
        // They hold the calibration settings and "clear all"; allowing calibration only
        // opens the add/edit sheet.
        for (route in listOf("calibrations", "calibrations/model-table")) {
            assertFalse(route, RestrictedModeRoutes.isOpenWhileLocked(route, open))
        }
    }

    @Test fun eachSettingsSwitchOpensOnlyItsOwnScreens() {
        val alarms = "settings/alerts"
        val voice = "settings/alerts/talker"
        val display = listOf(
            "settings/display-colors",
            "settings/notification-display",
            "settings/floating-display",
            "settings/aod-display",
        )
        fun opened(config: RestrictedModeConfig) =
            (display + alarms + voice).filter { RestrictedModeRoutes.isOpenWhileLocked(it, config) }.toSet()

        assertEquals(emptySet<String>(), opened(closed))
        assertEquals(setOf(alarms), opened(closed.copy(allowAlarmSettings = true)))
        assertEquals(setOf(voice), opened(closed.copy(allowVoiceSettings = true)))
        assertEquals(display.toSet(), opened(closed.copy(allowDisplaySettings = true)))
    }

    @Test fun whatChangesTheNumbersStaysClosedWithEverySettingOpen() {
        val all = open.copy(allowAlarmSettings = true, allowVoiceSettings = true, allowDisplaySettings = true)
        for (route in listOf(
            "settings/data-smoothing",
            "settings/predictive-simulation",
            "settings/calibrations",
            "settings/restricted-mode",
            "settings/nightscout",
        )) {
            assertFalse(route, RestrictedModeRoutes.isOpenWhileLocked(route, all))
        }
    }

    @Test fun anUnknownRouteIsClosed() {
        assertFalse(RestrictedModeRoutes.isOpenWhileLocked("some/new-screen", open))
    }

    @Test fun libreFamilyNameMatchesThePicker() {
        // ScanNfcV checks Libre by this name; the picker stores SensorType names.
        assertEquals(SensorType.LIBRE.name, RestrictedMode.LIBRE_FAMILY)
    }

    @Test fun addableSensorTypesFollowTheAdultsList() {
        assertEquals(null, RestrictedModeState(RestrictedModeConfig(enabled = false)).addableSensorTypes())
        assertEquals(
            emptySet<SensorType>(),
            RestrictedModeState(RestrictedModeConfig(enabled = true, allowedSensorTypes = setOf("LIBRE"))).addableSensorTypes(),
        )
        assertEquals(
            setOf(SensorType.LIBRE, SensorType.AIDEX),
            RestrictedModeState(
                RestrictedModeConfig(
                    enabled = true,
                    allowSensorChange = true,
                    allowedSensorTypes = setOf("LIBRE", "AIDEX", "NOT_A_FAMILY"),
                )
            ).addableSensorTypes(),
        )
    }

    @Test fun onlyBloodGlucoseEntriesTouchCalibration() {
        val bg = JournalEntryType.FINGERSTICK
        val other = JournalEntryType.entries.first { it != bg }
        assertTrue(journalChangeTouchesCalibration(null, listOf(bg)))
        assertTrue(journalChangeTouchesCalibration(bg, listOf(other))) // a BG entry changed into something else
        assertTrue(journalChangeTouchesCalibration(null, listOf(other, bg)))
        assertFalse(journalChangeTouchesCalibration(null, listOf(other)))
        assertFalse(journalChangeTouchesCalibration(other, listOf(other)))
    }

    @Test fun meterOnlyModeGuardsMeterEntriesButNotTypedOnes() {
        val bg = JournalEntryType.FINGERSTICK
        // Editing an entry a meter pushed in would rewrite its source and drop
        // the calibration derived from it, so it needs the same permission.
        assertTrue(
            journalSaveTouchesCalibration(
                existingType = bg,
                existingSource = JournalEntrySource.METER,
                savedTypes = listOf(bg),
                calibrateFromJournal = false,
                autoMeterCalibration = true,
            )
        )
        // Typing a new entry by hand derives nothing in meter-only mode.
        assertFalse(
            journalSaveTouchesCalibration(
                existingType = null,
                existingSource = null,
                savedTypes = listOf(bg),
                calibrateFromJournal = false,
                autoMeterCalibration = true,
            )
        )
        assertFalse(
            journalSaveTouchesCalibration(
                existingType = bg,
                existingSource = JournalEntrySource.MANUAL,
                savedTypes = listOf(bg),
                calibrateFromJournal = false,
                autoMeterCalibration = true,
            )
        )
        // The journal-wide mode still guards every blood-glucose entry.
        assertTrue(
            journalSaveTouchesCalibration(
                existingType = null,
                existingSource = null,
                savedTypes = listOf(bg),
                calibrateFromJournal = true,
                autoMeterCalibration = false,
            )
        )
        // Both modes off: nothing to guard.
        assertFalse(
            journalSaveTouchesCalibration(
                existingType = bg,
                existingSource = JournalEntrySource.METER,
                savedTypes = listOf(bg),
                calibrateFromJournal = false,
                autoMeterCalibration = false,
            )
        )
    }
}
