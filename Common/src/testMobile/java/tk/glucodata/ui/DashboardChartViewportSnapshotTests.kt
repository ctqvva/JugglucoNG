package tk.glucodata.ui

import android.app.Application
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DashboardChartViewportSnapshotTests {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun republishesSelectedSourcePointWhenReadingChangesInPlaceUnderRetainedSelection() {
        val selectedTimestamp = 1_700_000_000_000L
        val originalPoint = GlucosePoint(time = "10:00", timestamp = selectedTimestamp, value = 112f, rawValue = 112f)
        val correctedPoint = GlucosePoint(time = "10:00", timestamp = selectedTimestamp, value = 138f, rawValue = 138f)

        var safeData by mutableStateOf(listOf(originalPoint))
        var resolutionKey by mutableStateOf(Any())
        val centerTimeState = mutableLongStateOf(selectedTimestamp)
        val visibleDurationState = mutableLongStateOf(3L * 60L * 60L * 1000L)
        val selectedPoint by mutableStateOf<GlucosePoint?>(originalPoint)
        val snapshots = mutableListOf<ChartViewportSnapshot>()

        compose.setContent {
            val currentSafeData by rememberUpdatedState(safeData)
            ObserveChartViewportSnapshot(
                onViewportSnapshotChanged = { snapshots += it },
                resolutionKey = resolutionKey,
                centerTimeState = centerTimeState,
                visibleDurationState = visibleDurationState,
                selectedPointProvider = { selectedPoint },
                sourcePointAt = { ts -> currentSafeData.firstOrNull { it.timestamp == ts } },
            )
        }
        compose.waitForIdle()

        assertEquals(1, snapshots.size)
        assertEquals(112f, snapshots.last().selectedPoint?.value)
        assertTrue(snapshots.last().visiblePoints.isEmpty())

        // Correct the reading in place while keeping the same selectedPoint instance and viewport.
        safeData = listOf(correctedPoint)
        compose.waitForIdle()

        assertEquals(138f, snapshots.last().selectedPoint?.value)
        assertTrue(snapshots.last().visiblePoints.isEmpty())

        // Rebuilding resolution also emits once per restart with empty visiblePoints.
        val countBeforeRestart = snapshots.size
        resolutionKey = Any()
        compose.waitForIdle()

        assertEquals(countBeforeRestart + 1, snapshots.size)
        assertEquals(138f, snapshots.last().selectedPoint?.value)
        assertTrue(snapshots.last().visiblePoints.isEmpty())
    }

    @Test
    fun headerDayStatusUpdatesAcrossLocalMidnightWithoutPanning() {
        val utc = TimeZone.getTimeZone("UTC")
        // Fixed viewport centered at 22:00 UTC on day 1.
        val dayOne2200 = 1_700_085_600_000L // 2023-11-15 22:00:00 UTC
        val dayOne2330 = dayOne2200 + 90L * 60L * 1000L
        val dayTwo0005 = dayOne2200 + 125L * 60L * 1000L // 00:05 next day (< 4h after center)
        val dayTwo0205 = dayOne2200 + 245L * 60L * 1000L // 02:05 next day (>= 4h after center)

        val centerTimeState = mutableLongStateOf(dayOne2200)
        val clockMsState = mutableLongStateOf(dayOne2330)
        var latestIsToday = false
        var latestShowDate = false

        compose.setContent {
            val isToday by remember {
                derivedStateOf { isChartHeaderToday(centerTimeState.longValue, clockMsState.longValue, utc) }
            }
            val showDate by remember {
                derivedStateOf { shouldShowChartHeaderDate(centerTimeState.longValue, clockMsState.longValue, utc) }
            }
            latestIsToday = isToday
            latestShowDate = showDate
        }
        compose.waitForIdle()

        assertTrue(latestIsToday)
        assertFalse(latestShowDate)

        // Crossing local midnight flips isToday immediately while < 4h still suppresses the date pill.
        clockMsState.longValue = dayTwo0005
        compose.waitForIdle()

        assertFalse(latestIsToday)
        assertFalse(latestShowDate)

        // Crossing the 4-hour threshold on the new day shows the date pill with no pan.
        clockMsState.longValue = dayTwo0205
        compose.waitForIdle()

        assertFalse(latestIsToday)
        assertTrue(latestShowDate)
    }
}
