package tk.glucodata.ui.screens

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.WearJournalSync

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class WearJournalMarkerTests {
    private fun entry(timestamp: Long, type: Int = WearJournalSync.TYPE_INSULIN, pending: Boolean = false) =
        WearJournalSync.Entry(timestamp, timestamp, type, 1f, "", pending = pending)

    @Test
    fun onlyConfirmedEntriesInVisibleWindow() {
        val entries = listOf(
            entry(300, WearJournalSync.TYPE_CARBS),
            entry(100),
            entry(99),
            entry(301),
            entry(200, pending = true),
            entry(250, WearJournalSync.TYPE_NOTE),
            entry(150, type = 123),
        )
        val journal = WearJournalSync.Journal(enabled = true, entries = entries)
        assertEquals(listOf(100L, 250L, 300L), visibleJournalEntries(journal, true, 100, 300).map { it.timestampMs })
        assertTrue(visibleJournalEntries(journal, false, 100, 300).isEmpty())
        assertTrue(visibleJournalEntries(journal.copy(enabled = false), true, 100, 300).isEmpty())
        assertTrue(visibleJournalEntries(journal, true, 300, 100).isEmpty())
        assertEquals(entries, journal.entries)
    }

    @Test
    fun denseLabelsKeepAllTimeAnchorsAndAvoidOverlap() {
        val rows = layoutJournalMarkers(
            listOf(100, 110, 115, 200, 300),
            listOf(30f, 30f, 30f, 30f, 30f),
            start = 100, end = 300, width = 100f, gap = 4f,
        )
        assertEquals(listOf(0f, 5f, 7.5f, 50f, 100f), rows.map { it.anchorX })
        assertEquals(listOf(0, 1, null, 0, 0), rows.map { it.row })
        assertEquals(15f, rows.first().labelX, 0f)
        assertEquals(85f, rows.last().labelX, 0f)
    }

    @Test
    fun tinyViewportKeepsTicksWithoutCrowdingChart() {
        val rows = layoutJournalMarkers(
            listOf(100, 200), listOf(20f, 20f),
            start = 100, end = 300, width = 100f, gap = 4f, maxRows = 0,
        )
        assertEquals(listOf(0f, 50f), rows.map { it.anchorX })
        assertTrue(rows.all { it.row == null })
    }

    @Test
    fun switchPersistsLocallyAndDefaultsOn() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        val settings = WearJournalChartSettings(context)
        assertTrue(settings.current())
        settings.setVisible(false)
        assertFalse(WearJournalChartSettings(context).current())
        settings.setVisible(true)
        assertTrue(WearJournalChartSettings(context).current())
    }
}
