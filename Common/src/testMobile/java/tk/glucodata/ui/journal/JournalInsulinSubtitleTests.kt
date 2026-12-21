package tk.glucodata.ui.journal

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = JournalInsulinSubtitleTests.TestApplication::class, qualifiers = "en")
class JournalInsulinSubtitleTests {
    class TestApplication : Applic() { override fun onCreate() = Unit }
    @get:Rule val compose = createComposeRule()

    @Test fun switchingOffReplacesCountsAndSwitchingOnRestoresThem() {
        val enabled = mutableStateOf(true)
        val active = mutableStateOf(2)
        compose.setContent { Text(insulinLibrarySubtitle(enabled.value, active.value, 22)) }

        val hidden = "Insulin entry and dose suggestions are hidden"
        compose.onNodeWithText("2 active · 22 total").assertIsDisplayed()
        compose.onNodeWithText(hidden).assertDoesNotExist()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText(hidden).assertIsDisplayed()
        compose.onNodeWithText("0 active · 22 total").assertDoesNotExist()
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithText("2 active · 22 total").assertIsDisplayed()
        compose.runOnIdle { active.value = 0 }
        compose.onNodeWithText("0 active · 22 total").assertIsDisplayed()
    }
}
