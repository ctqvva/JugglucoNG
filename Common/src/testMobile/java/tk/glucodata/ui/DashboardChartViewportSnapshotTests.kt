package tk.glucodata.ui

import android.app.Application
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.State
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

    @Test
    fun chartZoomSpringPreservesVelocityOnContinuousPinchAndMatchesDoubleTapJump() {
        val startDur = 3L * 60L * 60L * 1000L
        val durationState = mutableLongStateOf(startDur)
        val doubleTapTargetState = mutableLongStateOf(startDur)
        lateinit var continuousHelperState: State<Float>
        lateinit var doubleTapHelperState: State<Float>
        lateinit var doubleTapReferenceState: State<Float>
        var helperScopeRecompositions = 0

        compose.mainClock.autoAdvance = false
        compose.setContent {
            val spec = remember { spring<Float>(stiffness = Spring.StiffnessMedium) }
            IsolatedTestScope {
                helperScopeRecompositions++
                continuousHelperState = rememberChartSpringState(
                    targetProvider = { durationState.longValue.toFloat() },
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                )
                doubleTapHelperState = rememberChartSpringState(
                    targetProvider = { doubleTapTargetState.longValue.toFloat() },
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                )
            }
            IsolatedTestScope {
                doubleTapReferenceState = animateFloatAsState(
                    targetValue = doubleTapTargetState.longValue.toFloat(),
                    animationSpec = spec,
                    label = "RefDoubleTapZoom",
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val recompositionsAfterInit = helperScopeRecompositions

        // 1. Continuous per-frame pinch-to-zoom (shrinking 3h -> 1.5h over 15 frames / 240ms):
        // must advance smoothly every frame instead of stalling on per-frame animation restarts.
        val stepMs = 360_000L
        for (i in 1..15) {
            durationState.longValue = startDur - i * stepMs
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
        }
        val pinchProgress = startDur - continuousHelperState.value
        val pinchTotalDelta = (startDur - durationState.longValue).toFloat()
        assertTrue(
            "Expected continuous pinch to track >50% of delta during active pinch, got $pinchProgress / $pinchTotalDelta",
            pinchProgress > pinchTotalDelta * 0.5f
        )
        // Settles cleanly to final pinch target.
        compose.mainClock.advanceTimeBy(800L)
        assertEquals(durationState.longValue.toFloat(), continuousHelperState.value, 50f)

        // 2. Single-step double-tap toggle (3h -> 1.5h): matches exact FloatSpringSpec trajectory
        // (and starts 1 frame sooner than animateFloatAsState because it skips a recomposition round-trip).
        val halfDur = startDur / 2L
        doubleTapTargetState.longValue = halfDur
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(64L)
        val expectedAt64ms = androidx.compose.animation.core.FloatSpringSpec(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium,
        ).getValueFromNanos(64_000_000L, startDur.toFloat(), halfDur.toFloat(), 0f)
        assertEquals(expectedAt64ms, doubleTapHelperState.value, 50f)
        // Reference animateFloatAsState reaches the exact same point one frame later.
        compose.mainClock.advanceTimeByFrame()
        assertEquals(expectedAt64ms, doubleTapReferenceState.value, 50f)
        compose.mainClock.advanceTimeBy(800L)
        assertEquals(halfDur.toFloat(), doubleTapHelperState.value, 50f)

        // Changing target states must never recompose the rememberChartSpringState scope itself.
        assertEquals(recompositionsAfterInit, helperScopeRecompositions)
    }

    @Test
    fun chartZoomSpringTerminatesCleanlyAt240HzWithoutSpinningFrames() {
        val startDur = 3L * 60L * 60L * 1000L
        val halfDur = startDur / 2L
        val durationState = mutableLongStateOf(startDur)
        lateinit var zoomState: State<Float>

        compose.mainClock.autoAdvance = false
        compose.setContent {
            zoomState = rememberChartSpringState(
                targetProvider = { durationState.longValue.toFloat() },
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium,
            )
        }
        compose.mainClock.advanceTimeByFrame()

        durationState.longValue = halfDur
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        // Step at 4ms (~250Hz / 240Hz) for 800ms: previously Float rounding stalled 1.5ms above
        // target and spun frames indefinitely.
        for (i in 1..200) {
            compose.mainClock.advanceTimeBy(4L)
        }
        assertEquals(halfDur.toFloat(), zoomState.value, 0f)

        // Confirm the animation loop has exited and is no longer requesting frames.
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(halfDur.toFloat(), zoomState.value, 0f)
    }
}

@androidx.compose.runtime.Composable
private fun IsolatedTestScope(content: @androidx.compose.runtime.Composable () -> Unit) {
    content()
}
