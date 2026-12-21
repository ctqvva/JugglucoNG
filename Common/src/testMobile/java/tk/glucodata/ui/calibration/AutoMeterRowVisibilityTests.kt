package tk.glucodata.ui.calibration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMeterRowVisibilityTests {
    @Test
    fun rowIsHiddenWithoutAConfiguredMeter() {
        // Including after the last meter is removed: the screen re-reads
        // the configured meters on entry, so this is the state it sees.
        assertFalse(
            autoMeterRowVisible(
                hasConfiguredMeter = false,
                autoMeterCalibrationEnabled = false,
            )
        )
    }

    @Test
    fun rowIsShownWithAConfiguredMeter() {
        assertTrue(
            autoMeterRowVisible(
                hasConfiguredMeter = true,
                autoMeterCalibrationEnabled = false,
            )
        )
    }

    @Test
    fun rowStaysShownWhileModeEnabledWithoutAConfiguredMeter() {
        // Forgetting the last meter leaves the mode and its journal entries
        // in place; the row must remain as the visible state and off switch.
        assertTrue(
            autoMeterRowVisible(
                hasConfiguredMeter = false,
                autoMeterCalibrationEnabled = true,
            )
        )
    }
}
