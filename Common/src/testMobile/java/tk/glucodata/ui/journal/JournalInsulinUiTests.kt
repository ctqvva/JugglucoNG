package tk.glucodata.ui.journal

import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.data.journal.JournalEntryType.*

class JournalInsulinUiTests {
    @Test fun disablingOrArchivingLastPresetRemovesOnlyInsulinFromCustomOrder() {
        val order = listOf(NOTE, INSULIN, CARBS, ACTIVITY, FINGERSTICK)
        for (ui in listOf(JournalInsulinUi(false, true), JournalInsulinUi(true, false))) {
            assertEquals(order - INSULIN, ui.actions(order))
            assertEquals(CARBS, ui.initialType(INSULIN))
            assertEquals(NOTE, ui.initialType(NOTE))
        }
        val restored = JournalInsulinUi(true, true)
        assertEquals(order, restored.actions(order))
        assertEquals(INSULIN, restored.initialType(INSULIN))
        assertTrue(restored.showMetrics(false, 0f, 0f))
    }

    @Test fun insulinArrivingWhileDisabledRestoresCardsWithoutEnablingEntry() {
        val ui = JournalInsulinUi(false, true)
        assertFalse(ui.showMetrics(false, 0f, 0f))
        assertTrue(ui.showMetrics(true, 0f, 0f))
        assertTrue(ui.showMetrics(false, 0.1f, 0f))
        assertTrue(ui.showMetrics(false, 0f, 0.001f))
        assertFalse(ui.canAdd)
    }
}
