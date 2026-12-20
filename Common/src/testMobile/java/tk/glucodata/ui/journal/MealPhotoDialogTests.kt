package tk.glucodata.ui.journal

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.ThemeMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = MealPhotoDialogTests.TestApplication::class, qualifiers = "en-w360dp-h760dp-xhdpi")
class MealPhotoDialogTests {
    class TestApplication : Applic() { override fun onCreate() = Unit }
    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        val file = File("build/reports/meal-photo/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use {
            compose.onNode(isDialog()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun newFoodEntryOffersPhotoEstimationInTheStandardEditor() {
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                JournalEntrySheet(
                    unit = "mmol/L", selectedTimestamp = 1L, insulinPresets = emptyList(),
                    initialType = JournalEntryType.CARBS, onDismiss = {},
                    onSave = { error("Opening the picker must not save a meal") },
                    sensorSerialProvider = { null }
                )
            }
        }
        compose.mainClock.advanceTimeBy(1500)
        compose.onNodeWithText("Estimate carbs from a photo").performScrollTo().performClick()
        compose.onNodeWithText("Take a photo").assertExists()
    }

    @Test fun cancelBeforeSelectionNeverChangesTheDraft() {
        var applied: String? = null
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { MealPhotoAction { applied = it } }
        }
        compose.onNodeWithText("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Take a photo").assertExists()
        capture("picker")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertNull(applied)
    }

    @Test fun estimateDoesNotBecomeAConfirmedAmount() {
        RuntimeEnvironment.setFontScale(1.3f)
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        val items = listOf(EstimatedFood("Rice", 150, 32, 50), EstimatedFood("Soup", 300, 10, 15))
        var applied: String? = null
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                Box(Modifier.fillMaxSize()) {
                    MealPhotoReview(bitmap, items, {}) { applied = it }
                }
            }
        }
        compose.onNodeWithText("Estimated carbs 42–65 g").assertExists()
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        capture("review")
        val field = compose.onNode(hasSetTextAction()).performScrollTo()
        field.performTextReplacement("42–65")
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        field.performTextReplacement("28,5")
        assertNull(applied)
        compose.onNodeWithText("Confirm").performClick()
        assertEquals("28.5", applied)
    }
}
