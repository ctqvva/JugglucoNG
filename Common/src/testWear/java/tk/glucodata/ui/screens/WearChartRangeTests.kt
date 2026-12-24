package tk.glucodata.ui.screens

import org.junit.Assert.*
import org.junit.Test

class WearChartRangeTests {
    @Test fun backToNowPreservesZoomAndCannotExceedLoadedHistory() {
        val minute = 60_000L
        val now = 1200 * minute
        val duration = 90 * minute
        assertEquals((now - duration) to now, liveViewportBounds(0, now, duration))
        assertEquals((now + minute - duration) to (now + minute),
            liveViewportBounds(0, now + minute, duration))
        assertEquals((now - 45 * minute) to now, liveViewportBounds(0, now, 10 * minute))
        assertEquals((now - 30 * minute) to now, liveViewportBounds(now - 30 * minute, now, duration))
    }
    @Test fun backToNowRequiresMeaningfulDistanceFromLive() {
        val minute = 60_000L
        val now = 1200 * minute
        fun show(hours: Int, delayMinutes: Int, following: Boolean = false): Boolean {
            val end = now - delayMinutes * minute
            return showWearBackToNow(following, now, end - hours * 60 * minute, end)
        }
        assertFalse(show(3, 5))
        assertFalse(show(3, 59))
        assertTrue(show(3, 60))
        assertFalse(show(12, 59))
        assertTrue(show(12, 60))
        assertFalse(show(1, 29))
        assertTrue(show(1, 30))
        assertFalse(show(3, 90, following = true))
    }
    @Test fun optionsMatchPhoneAndDashboardStartsAtThreeHours() {
        assertArrayEquals(intArrayOf(1, 3, 6, 12, 24, 72), CHART_RANGES)
        assertEquals(3, CHART_RANGES[DEFAULT_DASHBOARD_RANGE_INDEX])
    }
    @Test fun cueAndShortcutArmAfterDeliberateHoldAndHonorAccessibilityTimeout() {
        assertEquals(280L, chartRangeHoldTimeout(500L))
        assertEquals(200L, chartRangeHoldTimeout(200L))
        assertEquals(1000L, chartRangeHoldTimeout(1000L))
    }
    @Test fun holdDragStepsBothDirectionsAndNeverWraps() {
        assertEquals(2, draggedChartRange(2, 22f, 23f))
        assertEquals(3, draggedChartRange(2, 23f, 23f))
        assertEquals(1, draggedChartRange(2, -23f, 23f))
        assertEquals(5, draggedChartRange(4, 100f, 23f))
        assertEquals(0, draggedChartRange(1, -100f, 23f))
        assertEquals(2, draggedChartRange(2, 0f, 23f))
    }
}
