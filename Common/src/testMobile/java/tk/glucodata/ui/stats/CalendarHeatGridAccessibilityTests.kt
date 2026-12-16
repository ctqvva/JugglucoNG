package tk.glucodata.ui.stats

import android.app.Application
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w412dp-h915dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalendarHeatGridAccessibilityTests {
    @get:Rule val compose = createComposeRule()

    private fun sampleDay(date: LocalDate, tirPercent: Float) = DayBreakdown(
        date = date,
        averageMgDl = 115f,
        minMgDl = 75f,
        maxMgDl = 165f,
        tir = TimeInRangeBreakdown(inRangePercent = tirPercent),
        readingCount = 240,
        coveragePercent = 96f
    )

    @Test
    fun availableDaysExposeLabelledFocusableActionsAndSupportKeyboardActivation() {
        val day1 = sampleDay(LocalDate.of(2026, 12, 14), 82f)
        // Leave Dec 15 empty to verify missing days do not create clickable actions.
        val day3 = sampleDay(LocalDate.of(2026, 12, 16), 64f)
        val clicked = mutableListOf<LocalDate>()
        lateinit var inputModeManager: InputModeManager

        compose.setContent {
            inputModeManager = LocalInputModeManager.current
            MaterialTheme {
                CalendarHeatGrid(
                    days = listOf(day1, day3),
                    selectedDate = day1.date,
                    onDayClick = { clicked += it.date },
                    modifier = Modifier.width(360.dp)
                )
            }
        }

        // Only the two available days expose button click actions; gap/padding days do not.
        compose.onAllNodes(hasClickAction()).assertCountEquals(2)

        val buttonRoleMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        compose.onAllNodes(buttonRoleMatcher).assertCountEquals(2)

        val dec14Node = compose.onNodeWithContentDescription("14", substring = true)
        val dec16Node = compose.onNodeWithContentDescription("16", substring = true)

        dec14Node
            .assertHasClickAction()
            .assert(isFocusable())
            .assertIsSelected()

        dec16Node
            .assertHasClickAction()
            .assert(isFocusable())
            .assertIsNotSelected()

        // Accessibility / pointer activation on Dec 14.
        dec14Node.performClick()
        assertEquals(listOf(day1.date), clicked)

        // Keyboard focus + Enter activation on Dec 16.
        compose.runOnUiThread {
            inputModeManager.requestInputMode(InputMode.Keyboard)
        }
        compose.waitForIdle()
        dec16Node
            .requestFocus()
            .assertIsFocused()
            .performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(listOf(day1.date, day3.date), clicked)
    }
}
