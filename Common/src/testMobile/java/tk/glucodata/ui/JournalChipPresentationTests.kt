package tk.glucodata.ui

import android.content.res.Configuration
import java.util.Locale
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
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
import tk.glucodata.ui.journal.JournalMealShape
import tk.glucodata.ui.journal.buildJournalChartMarkers
import tk.glucodata.ui.journal.chartMealIcon
import tk.glucodata.ui.journal.journalMealMacroText
import tk.glucodata.ui.journal.journalMarkerAmountText
import tk.glucodata.ui.symbols.Symbols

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
        val protein = app.getString(R.string.journal_chart_protein_grams, "15", app.getString(R.string.unit_carbs_short))
        val fat = app.getString(R.string.journal_chart_fat_grams, "15", app.getString(R.string.unit_carbs_short))
        val macros = "$protein · $fat"
        val extended = app.getString(R.string.journal_meal_shape_extended)
        val mixed = app.getString(R.string.journal_meal_shape_mixed)
        val duration = mutableIntStateOf(240)
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                JournalMarkerChip(
                    marker = JournalChartMarker(1L, 0L, JournalEntryType.CARBS, "Meal", 0xFF79A77F.toInt(), "", carbs),
                    label = carbs,
                    macros = macros,
                    mealDuration = duration.intValue,
                    activePointerIds = mutableSetOf(),
                    widthPx = with(density) { 180.dp.toPx() },
                    onClick = {}
                )
            }
        }
        compose.onNodeWithText(carbs, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(macros, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription(extended, useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { duration.intValue = 90 }
        compose.onNodeWithContentDescription(extended, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription(mixed, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(macros, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun chartMacroTextUsesLocalizedInitialsAndGramSymbol() {
        val app = RuntimeEnvironment.getApplication()
        fun localized(tag: String) = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        )
        val english = localized("en-US")
        val russian = localized("ru")
        val chinese = localized("zh-CN")
        assertEquals("P 10 g · F 5 g", journalMealMacroText(JournalMealMacros(10f, 5f), true, english))
        assertEquals("Б 10 г · Ж 5 г", journalMealMacroText(JournalMealMacros(10f, 5f), true, russian))
        assertEquals("12,5 г", journalMarkerAmountText(JournalEntryType.CARBS, 12.5f, russian))
        assertEquals("Б 10,5 г", journalMealMacroText(JournalMealMacros(10.5f, 0f), true, russian))
        assertEquals("12.5 g", journalMarkerAmountText(JournalEntryType.CARBS, 12.5f, english))
        assertEquals("蛋白 10 g · 脂肪 5 g", journalMealMacroText(JournalMealMacros(10f, 5f), true, chinese))
        assertEquals("F 5 g", journalMealMacroText(JournalMealMacros(0f, 5f), true, english))
        assertNull(journalMealMacroText(JournalMealMacros(0f, 0f), true, english))
    }

    @Test
    @Config(sdk = [32])
    fun activityMarkerUsesTheSuppliedUiLocale() {
        val app = RuntimeEnvironment.getApplication()
        val entry = JournalEntry(
            id = 1L, timestamp = 10L, sensorSerial = null, type = JournalEntryType.ACTIVITY,
            title = "Walk", note = null, amount = null, glucoseValueMgDl = null,
            durationMinutes = 30, intensity = null, insulinPresetId = null, foodId = null,
            proteinGrams = null, fatGrams = null, source = JournalEntrySource.MANUAL,
            sourceRecordId = null, createdAt = 10L, updatedAt = 10L
        )
        fun localized(tag: String) = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        )
        val english = buildJournalChartMarkers(listOf(entry), emptyMap(), "mmol/L", context = localized("en-US"))
        val russian = buildJournalChartMarkers(listOf(entry), emptyMap(), "mmol/L", context = localized("ru"))
        assertEquals("30 min", english.single().detailText)
        assertEquals("30 мин", russian.single().detailText)
    }

    @Test fun fractionalAmountsUseTheSameLocaleAsTheirUnitLabels() {
        val app = RuntimeEnvironment.getApplication()
        val russian = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        )
        val english = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.US) }
        )
        val amount = tk.glucodata.ui.journal.journalMarkerAmountText(JournalEntryType.CARBS, 12.5f, russian)
        assertEquals(russian.getString(R.string.unit_carbs_value, "12,5"), amount)
        assertEquals(english.getString(R.string.unit_carbs_value, "12.5"),
            tk.glucodata.ui.journal.journalMarkerAmountText(JournalEntryType.CARBS, 12.5f, english))
        assertEquals("Б 10,5 г · Ж 5,25 г", journalMealMacroText(JournalMealMacros(10.5f, 5.25f), true, russian))
    }

    @Test fun mealPresetsUseDistinctLeadingFoodSymbolsWithAGenericFallback() {
        assertEquals(Symbols.RestaurantFilled, chartMealIcon(null))
        assertEquals(Symbols.RestaurantFilled, chartMealIcon(JournalMealShape.MIXED))
        val names = JournalMealShape.entries.map { chartMealIcon(it).name }
        assertEquals(4, names.distinct().size)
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
            assertEquals(
                app.getString(R.string.journal_chart_protein_grams, "8", app.getString(R.string.unit_carbs_short)),
                journalMealMacroText(small.mealMacros, compact = true)
            )
            assertNull(journalMealMacroText(null))
        } finally {
            Applic.app = previous
        }
    }
}
