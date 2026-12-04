package tk.glucodata.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.ui.components.sensorTypeOptions

class FutanPickerWiringTests {
    @Test
    fun futanFamilyIsOfferedByThePicker() {
        assertTrue(
            "Futan must be offered by the sensor picker",
            sensorTypeOptions.any { it.type.name == "FUTAN" },
        )
    }
}
