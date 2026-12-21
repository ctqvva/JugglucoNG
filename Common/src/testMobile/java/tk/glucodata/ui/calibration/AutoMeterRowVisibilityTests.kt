package tk.glucodata.ui.calibration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMeterRowVisibilityTests {
    @Test
    fun rowIsHiddenWithoutAConfiguredMeter() {
        // Including after the last meter is removed: the screen re-reads
        // the configured meters on entry, so this is the state it sees.
        assertFalse(autoMeterRowVisible(hasConfiguredMeter = false))
    }

    @Test
    fun rowIsShownWithAConfiguredMeter() {
        assertTrue(autoMeterRowVisible(hasConfiguredMeter = true))
    }
}
