package tk.glucodata.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalMealMacros
import tk.glucodata.ui.journal.buildJournalChartMarkers
import tk.glucodata.ui.journal.journalMealMacroText

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = JournalChipPresentationTests.TestApplication::class)
class JournalChipPresentationTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    @get:Rule val compose = createComposeRule()

    @Test fun mealChipShowsTheMacroLineAndPreset() {
        val app = RuntimeEnvironment.getApplication()
        val carbs = app.getString(R.string.unit_carbs_value, "25")
        val protein = app.getString(R.string.journal_food_protein_short, "15")
        val fat = app.getString(R.string.journal_food_fat_short, "15")
        val macros = "$protein · $fat"
        val extended = app.getString(R.string.journal_meal_shape_extended)
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                JournalMarkerChip(
                    marker = JournalChartMarker(1L, 0L, JournalEntryType.CARBS, "Meal", 0xFF79A77F.toInt(), "", carbs),
                    label = carbs,
                    macros = macros,
                    mealDuration = 240,
                    heightPx = with(density) { 40.dp.toPx() },
                    activePointerIds = mutableSetOf(),
                    widthPx = with(density) { 180.dp.toPx() },
                    onClick = {}
                )
            }
        }
        compose.onNodeWithText(carbs, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(macros, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription(extended, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun mealMarkersKeepAmountBasedHeightAndLoggedMacros() {
        val previous = Applic.app
        val app = RuntimeEnvironment.getApplication() as TestApplication
        Applic.app = app
        try {
            val meal = JournalEntry(
                id = 1L, timestamp = 10L, sensorSerial = null, type = JournalEntryType.CARBS,
                title = "Meal", note = null, amount = 15f, glucoseValueMgDl = 150f,
                durationMinutes = 45, intensity = null, insulinPresetId = null, foodId = null,
                proteinGrams = 8f, fatGrams = 0f, source = JournalEntrySource.MANUAL,
                sourceRecordId = null, createdAt = 10L, updatedAt = 10L
            )
            val (small, large) = buildJournalChartMarkers(
                listOf(meal, meal.copy(id = 2L, amount = 45f, proteinGrams = 0f, fatGrams = 6f)),
                emptyMap(), "mmol/L"
            )
            assertNull(small.chartGlucoseValue)
            assertTrue(small.chartYFraction!! < large.chartYFraction!!)
            assertEquals(45, small.durationMinutes)
            assertEquals(JournalMealMacros(8f, 0f), small.mealMacros)
            assertEquals(app.getString(R.string.journal_food_protein_short, "8"), journalMealMacroText(small.mealMacros))
            assertEquals(app.getString(R.string.journal_food_fat_short, "6"), journalMealMacroText(large.mealMacros))
            assertNull(journalMealMacroText(null))
        } finally {
            Applic.app = previous
        }
    }
}
