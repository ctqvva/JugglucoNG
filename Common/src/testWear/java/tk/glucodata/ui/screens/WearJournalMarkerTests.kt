package tk.glucodata.ui.screens

import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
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
    fun stemReachesRoundedPillRatherThanInvisibleCorner() {
        val chip = Rect(10f, 10f, 50f, 30f)
        val diagonal = journalStemEnd(Offset(60f, 40f), chip, 0.5f)
        val capCenter = Offset(40f, 20f)
        assertEquals(9.5f, (diagonal - capCenter).getDistance(), 0.001f)
        assertTrue(diagonal.x < chip.right && diagonal.y < chip.bottom)
        assertEquals(Offset(30f, 29.5f), journalStemEnd(Offset(30f, 40f), chip, 0.5f))
        assertEquals(Offset(10.5f, 20f), journalStemEnd(Offset(0f, 20f), chip, 0.5f))
    }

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
    fun usesPhoneCarbHeightAndInsulinRailWithoutChangingEventTimes() {
        val top = 8f
        val bottom = 104f
        val meal10 = entry(100, WearJournalSync.TYPE_CARBS).copy(amount = 10f)
        val meal15 = meal10.copy(timestampMs = 200, amount = 15f)
        val insulin = entry(203).copy(amount = 7.5f)
        assertEquals(bottom - (0.18f + 10f / 80f * 0.62f) * 96f, journalEventY(meal10, top, bottom, 4f), 0.001f)
        assertTrue(journalEventY(meal15, top, bottom, 4f) < journalEventY(meal10, top, bottom, 4f))
        assertEquals(100f, journalEventY(insulin, top, bottom, 4f), 0f)
        assertEquals(100L, meal10.timestampMs)
        assertEquals(200L, meal15.timestampMs)
        assertEquals(203L, insulin.timestampMs)
    }

    @Test
    fun adjacentInsulinAndCarbsUseDifferentAnchorsAndNonOverlappingPills() {
        val anchors = listOf(Offset(79f, 100f), Offset(81f, 76f))
        val placements = layoutJournalMarkers(
            anchors, listOf(26f, 30f), 12f, Rect(8f, 8f, 152f, 104f), 4f,
        )
        assertEquals(anchors, placements.map { it.anchor })
        val a = requireNotNull(placements[0].chip)
        val b = requireNotNull(placements[1].chip)
        assertFalse(a.overlaps(b))
        assertTrue(a.top < anchors[0].y)
        assertTrue(b.top < anchors[1].y || b.bottom > anchors[1].y)
    }

    @Test
    fun flipNearEdgeAndAvoidGlucoseTraceOrOtherLabels() {
        val anchors = listOf(Offset(145f, 72f), Offset(148f, 72f), Offset(145f, 72f))
        val trace = listOf(JournalTraceSegment(Offset(125f, 56f), Offset(115f, 56f), curved = true))
        val placements = layoutJournalMarkers(anchors, listOf(28f, 28f, 28f), 12f, Rect(8f, 8f, 152f, 104f), 4f, trace)
        assertEquals(anchors, placements.map { it.anchor })
        val labels = placements.mapNotNull { it.chip }
        assertTrue(labels.isNotEmpty())
        labels.forEachIndexed { index, label ->
            assertTrue(label.left >= 8f && label.right <= 152f)
            assertFalse(trace.any { it.intersects(label) })
            assertFalse(anchors.any { label.contains(it) })
            assertFalse(labels.drop(index + 1).any { it.overlaps(label) })
        }
    }

    @Test
    fun sparseCubicTraceCannotPassThroughJournalPillBetweenReadings() {
        val cubic = JournalTraceSegment(Offset(0f, 0f), Offset(100f, 100f), curved = true)
        val straight = cubic.copy(curved = false)
        val crossed = Rect(20f, 7f, 30f, 16f)
        assertFalse(crossed.contains(cubic.start))
        assertFalse(crossed.contains(cubic.end))
        assertTrue(cubic.intersects(crossed))
        assertFalse(straight.intersects(crossed))
        assertTrue(straight.intersects(Rect(40f, 40f, 50f, 50f)))
        assertFalse(cubic.intersects(Rect(20f, 60f, 30f, 70f)))
        assertTrue(cubic.copy(start = cubic.end, end = cubic.start).intersects(crossed))

        val anchor = Offset(20f, 25f)
        val plot = Rect(0f, 0f, 100f, 100f)
        val unobstructed = requireNotNull(layoutJournalMarkers(listOf(anchor), listOf(12f), 10f, plot, 4f).single().chip)
        assertTrue("the first candidate lies across the cubic, away from both reading dots", cubic.intersects(unobstructed))
        val placement = layoutJournalMarkers(listOf(anchor), listOf(12f), 10f, plot, 4f, listOf(cubic)).single()
        assertEquals(anchor, placement.anchor)
        assertTrue(placement.chip == null || !cubic.intersects(placement.chip))
    }

    @Test
    fun smoothedQuadraticForecastMayCrossBetweenEndpointHeights() {
        val forecast = JournalTraceSegment(
            Offset(0f, 30f),
            Offset(100f, 30f),
            curved = false,
            quadraticControl = Offset(50f, 100f),
        )
        val crossed = Rect(45f, 62f, 55f, 68f)
        assertFalse(crossed.contains(forecast.start))
        assertFalse(crossed.contains(forecast.end))
        assertTrue(forecast.intersects(crossed))
        assertFalse(forecast.copy(quadraticControl = null).intersects(crossed))
        // Inside the broad control hull, but above the drawn apex.
        assertFalse(forecast.intersects(Rect(45f, 90f, 55f, 96f)))
        assertTrue(forecast.intersects(Rect(49f, 65f, 51f, 66f))) // tangent at apex
    }

    @Test
    fun tinyViewportKeepsDotsWithoutCrowdingChart() {
        val anchors = listOf(Offset(0f, 14f), Offset(50f, 14f))
        val placements = layoutJournalMarkers(anchors, listOf(20f, 20f), 12f, Rect(0f, 0f, 100f, 4f), 4f)
        assertEquals(anchors, placements.map { it.anchor })
        assertTrue(placements.all { it.chip == null })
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
