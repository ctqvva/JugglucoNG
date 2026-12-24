package tk.glucodata.ui.journal

import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType.*

class JournalInsulinUiTests {
    private val today = 100L..200L

    @Test fun onlyTempBasalsRecordedTodayRestoreCardsWithoutBolusOrIob() {
        val ui = JournalInsulinUi(false, true)
        val basal = JournalEntry(
            id = 1, timestamp = today.first, type = TEMP_BASAL, title = "Basal",
            source = JournalEntrySource.AAPS, durationMinutes = 30, amount = 0.8f,
            sensorSerial = null, note = null, glucoseValueMgDl = null, intensity = null,
            insulinPresetId = null, foodId = null, proteinGrams = null, fatGrams = null,
            sourceRecordId = null, createdAt = 0, updatedAt = 0
        )
        fun visibleAt(timestamp: Long) =
            ui.showMetrics(false, 0f, 0f, listOf(basal.copy(timestamp = timestamp)), today)

        assertFalse(visibleAt(today.first - 1))
        assertTrue(visibleAt(today.first))
        assertTrue(visibleAt(today.last))
        assertFalse(visibleAt(today.last + 1))
    }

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
        assertTrue(restored.showMetrics(false, 0f, 0f, emptyList(), today))
    }

    @Test fun insulinArrivingWhileDisabledRestoresCardsWithoutEnablingEntry() {
        val ui = JournalInsulinUi(false, true)
        assertFalse(ui.showMetrics(false, 0f, 0f, emptyList(), today))
        assertTrue(ui.showMetrics(true, 0f, 0f, emptyList(), today))
        assertTrue(ui.showMetrics(false, 0.1f, 0f, emptyList(), today))
        assertTrue(ui.showMetrics(false, 0f, 0.001f, emptyList(), today))
        assertFalse(ui.canAdd)
    }
}
