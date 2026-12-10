package tk.glucodata.ui

import android.app.Application
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecentReadingMotionTests {
    @get:Rule val compose = createComposeRule()

    @Test
    fun newHeadExpandsWithoutSnappingWhenTheSameReadingChanges() {
        val now = System.currentTimeMillis()
        val previous = GlucosePoint(100f, "Previous", now - 60_000L)
        val older = GlucosePoint(100f, "Older", now - 120_000L)
        val incoming = GlucosePoint(101f, "New", now - 10_000L)
        var readings by mutableStateOf(listOf(previous, older))
        var receiptMs = 0L
        compose.setContent {
            MaterialTheme {
                RecentReadingsCard(
                    readings, "mg/dL", 0, listOf("sensor"), "History",
                    readingArrivalMs = { if (it.timestamp == incoming.timestamp) receiptMs else null }
                ) { _, point ->
                    Text(point.time, modifier = Modifier.height(48.dp))
                }
            }
        }
        fun top(label: String) = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.top
        val initialTop = top("Previous")
        val finalTop = top("Older")
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            receiptMs = System.currentTimeMillis()
            readings = listOf(incoming) + readings
        }
        compose.mainClock.advanceTimeBy(64)
        val enteringTop = top("Previous")
        assertTrue("Previous row must slide down as the new row expands", enteringTop in initialTop..<finalTop)

        compose.runOnIdle { readings = listOf(incoming.copy(value = 102f)) + readings.drop(1) }
        compose.mainClock.advanceTimeByFrame()
        assertTrue("Recomposing the new reading must not snap its entrance", top("Previous") < finalTop)

        compose.mainClock.autoAdvance = true
        assertEquals(finalTop, top("Previous"), 1f)
        assertEquals(initialTop, top("New"), 1f)
    }
}
