package tk.glucodata.ui.screens

import org.junit.Assert.*
import androidx.compose.ui.unit.dp
import org.junit.Test

class WearHeroLayoutTests {
    @Test fun journalHeaderReservesOnlyItsMeasuredSpace() {
        assertEquals(24.dp, wearDashboardChartTopPadding(62.dp, false))
        assertEquals(24.dp, wearDashboardChartTopPadding(15.dp, true))
        assertEquals(64.dp, wearDashboardChartTopPadding(62.dp, true))
    }

    @Test fun ordinaryTwoSensorWatchFitsBothReadingsInline() {
        assertTrue(heroFitsInline(192, 1f, 1, false))
    }
    @Test fun constrainedOrMultiLaneReadingsRemainStacked() {
        assertFalse(heroFitsInline(192, 1.3f, 1, false))
        assertFalse(heroFitsInline(160, 1f, 1, false))
        assertFalse(heroFitsInline(192, 1f, 2, false))
        assertFalse(heroFitsInline(192, 1f, 1, true))
    }
}
