package tk.glucodata.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.data.journal.JournalActiveInsulinSummary
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.ui.journal.buildDraft
import tk.glucodata.ui.journal.buildJournalChartMarkers
import tk.glucodata.ui.journal.toInput

/** Lets the chart's native lookups answer null instead of failing to link. */
@Implements(Natives::class)
class ChartTestNatives

/**
 * The chart has to be there before there are readings to put on it: while a new sensor's
 * history is still being fetched, and with no sensor at all. It used to compose only once it
 * had data, which left a blank screen with no range picker for as long as the fetch took.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en", shadows = [ChartTestNatives::class])
class ChartWithoutReadingsTest {
    @get:Rule
    val compose = createComposeRule()

    private var previousApplic: Applic? = null

    @Before
    fun provideApplic() {
        previousApplic = Applic.app
        val applic = Applic()
        ReflectionHelpers.callInstanceMethod<Any>(
            applic,
            "attachBaseContext",
            ReflectionHelpers.ClassParameter.from(Context::class.java, RuntimeEnvironment.getApplication())
        )
        Applic.app = applic
    }

    @After
    fun restoreApplic() {
        Applic.app = previousApplic
    }

    @Test
    fun theChartAndItsRangePickerShowWithNoHistory() {
        compose.setContent {
            DashboardChartSection(
                modifier = Modifier.fillMaxWidth().height(480.dp),
                glucoseHistory = emptyList(),
                selectionRevision = 0L,
                graphLow = 2f,
                graphHigh = 12f,
                targetLow = 3.9f,
                targetHigh = 10f,
                unit = "mmol/L",
                viewMode = 0,
                onTimeRangeSelected = {},
                selectedTimeRange = TimeRange.H3,
            )
        }
        compose.onNodeWithTag(GLUCOSE_CHART_PLOT_TAG, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("3H", useUnmergedTree = true).assertExists()
    }

    @Test
    fun importedAndManualActivityUseTheSameDurationChipAndPlacement() {
        val entry = ribbonJournalEntry(System.currentTimeMillis() - 90 * 60_000L)
        val manual = entry.copy(
            id = 43L,
            timestamp = entry.timestamp - 60 * 60_000L,
            title = "Manual exercise",
            sourceRecordId = null,
            source = JournalEntrySource.MANUAL,
        )
        var tapped: Long? = null
        compose.setContent { WorkoutsChart(listOf(entry, manual)) { tapped = it } }
        val duration = Applic.app.getString(tk.glucodata.R.string.minutes_short_format, 52)
        val workout = compose.onNodeWithContentDescription("Workout · $duration").assertHasClickAction()
        val importedBounds = workout.fetchSemanticsNode().boundsInRoot
        val manualChip = compose.onAllNodes(androidx.compose.ui.test.hasText(duration))
            .fetchSemanticsNodes().single { it.boundsInRoot != importedBounds }
        assertEquals(importedBounds.top, manualChip.boundsInRoot.top)
        assertEquals(importedBounds.width, manualChip.boundsInRoot.width)
        compose.onNodeWithText("6H").performClick()
        compose.onNodeWithText("Workout · 52 min").assertDoesNotExist()
        workout.performTouchInput { click() }
        compose.runOnIdle { assertEquals(entry.id, tapped) }
    }

    @Test
    fun workoutChipStaysTappableWhenItsStartIsOffscreen() {
        val entry = ribbonJournalEntry(System.currentTimeMillis() - 6 * 60 * 60_000L)
            .copy(title = "Long workout", durationMinutes = 330)
        var tapped: Long? = null
        compose.setContent { WorkoutsChart(listOf(entry)) { tapped = it } }
        val duration = Applic.app.getString(tk.glucodata.R.string.minutes_short_format, 330)
        compose.onNodeWithContentDescription("Long workout · $duration")
            .assertIsDisplayed()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(entry.id, tapped) }
    }

    @Test
    fun overlappingWorkoutsOfferBothExistingJournalEntries() {
        val first = ribbonJournalEntry(System.currentTimeMillis() - 90 * 60_000L).copy(title = "Park walk")
        val second = first.copy(id = 43L, title = "Cycling", sourceRecordId = "health_connect:exercise:bike", durationMinutes = 20)
        var tapped: Long? = null
        compose.setContent { WorkoutsChart(listOf(first, second)) { tapped = it } }

        compose.onNodeWithContentDescription("Park walk · 52 min").assertHasClickAction()
        compose.onNodeWithContentDescription("Cycling · 20 min").performClick()
        compose.runOnIdle { assertEquals(second.id, tapped) }
    }

    @Test
    fun aRecreatedChartUsesCachedWorkoutMetadataImmediately() {
        val entry = ribbonJournalEntry(System.currentTimeMillis() - 90 * 60_000L)
        val history = ActivityChartHistory().apply {
            exercises.value = listOf(
                RibbonExercise(
                    entry.timestamp, entry.timestamp + 52 * 60_000L, requireNotNull(entry.sourceRecordId),
                    "Walking", "Park walk from Health Connect", "52 min",
                )
            )
            exercisesReadable.value = true
        }
        var destination by mutableStateOf("dashboard")
        var tapped: Long? = null
        compose.setContent {
            CompositionLocalProvider(LocalActivityChartHistory provides history) {
                key(destination) { WorkoutsChart(listOf(entry)) { tapped = it } }
            }
        }
        val chip = compose.onNodeWithContentDescription("Park walk from Health Connect · 52 min")
        chip.assertHasClickAction()
        compose.runOnIdle { destination = "journal" }
        chip.performTouchInput { click() }
        compose.onNodeWithContentDescription("Workout · 52 min").assertDoesNotExist()
        compose.runOnIdle { assertEquals(entry.id, tapped) }
    }

    @Test
    fun providerOnlyWorkoutShowsItsNameWithoutAnEditAction() {
        val entry = ribbonJournalEntry(System.currentTimeMillis() - 90 * 60_000L)
        val history = ActivityChartHistory().apply {
            exercises.value = listOf(
                RibbonExercise(
                    entry.timestamp, entry.timestamp + 52 * 60_000L, requireNotNull(entry.sourceRecordId),
                    "Walking", "Park walk", "52 min",
                )
            )
            exercisesReadable.value = true
        }
        var entries by mutableStateOf(emptyList<JournalEntry>())
        compose.setContent {
            CompositionLocalProvider(LocalActivityChartHistory provides history) {
                WorkoutsChart(entries) {}
            }
        }
        val chip = compose.onNodeWithContentDescription("Park walk · 52 min")
        chip.assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("Park walk").assertIsDisplayed()

        // Linking the row upgrades the existing label to an editable chip, not a second label.
        compose.runOnIdle { entries = listOf(entry) }
        chip.assertIsDisplayed().assertHasClickAction()
    }

    @Test
    fun metadataOnlyWorkoutEditPreservesForecastIntensityWithoutLoggingEffort() {
        val imported = ribbonJournalEntry(120_000L).copy(durationMinutes = 90, intensity = JournalIntensity.INTENSE)
        val provider = RibbonExercise(
            imported.timestamp, imported.timestamp + 90 * 60_000L, requireNotNull(imported.sourceRecordId),
            "Walking", "Park walk", "90 min",
        )
        val draft = buildDraft(imported, imported.type, imported.timestamp, "mmol/L", originalWorkout = provider)
        assertEquals(null, draft.intensity)
        val saved = requireNotNull(draft.copy(title = "Evening walk", note = "With a friend")
            .toInput("mmol/L", null, emptyMap(), foodMacrosEnabled = false))
        assertEquals(JournalIntensity.INTENSE, saved.intensity)
        val edited = imported.copy(title = saved.title, note = saved.note, intensity = saved.intensity,
            originSource = JournalEntrySource.MANUAL)
        val ribbon = mergeRibbonExercises(listOf(provider), listOf(edited), "Workout") { "$it min" }.single()
        assertEquals("Evening walk", ribbon.title)
        assertEquals(3.dp, activityDurationHeight(ribbon.loggedIntensity))
    }

    @Test
    fun explicitlyChangedEffortUsesOriginalProviderIntervalButUnknownEffortStaysNeutral() {
        val imported = ribbonJournalEntry(120_000L).copy(durationMinutes = 90, intensity = JournalIntensity.INTENSE)
        val provider = RibbonExercise(
            imported.timestamp, imported.timestamp + 90 * 60_000L, requireNotNull(imported.sourceRecordId),
            "Walking", "Park walk", "90 min",
        )
        val draft = buildDraft(imported, imported.type, imported.timestamp, "mmol/L", originalWorkout = provider)
        val saved = requireNotNull(draft.copy(durationText = "40", intensity = JournalIntensity.MODERATE)
            .toInput("mmol/L", null, emptyMap(), foodMacrosEnabled = false))
        assertEquals(JournalIntensity.MODERATE, saved.intensity)
        val edited = imported.copy(durationMinutes = saved.durationMinutes, intensity = saved.intensity,
            originSource = JournalEntrySource.MANUAL)
        val editedDraft = buildDraft(edited, edited.type, edited.timestamp, "mmol/L", originalWorkout = provider)
        assertEquals(JournalIntensity.MODERATE, editedDraft.intensity)
        val ribbon = mergeRibbonExercises(listOf(provider), listOf(edited), "Workout") { "$it min" }.single()
        val withoutProvider = mergeRibbonExercises(emptyList(), listOf(edited), "Workout") { "$it min" }.single()
        assertEquals(8.dp, activityDurationHeight(ribbon.loggedIntensity))
        assertEquals(3.dp, activityDurationHeight(withoutProvider.loggedIntensity))
    }

    @Test
    fun activityChipMovesClearOfTheInsulinHeaderAndStaysTappable() {
        val now = System.currentTimeMillis()
        val entry = ribbonJournalEntry(now - 162 * 60_000L).copy(
            title = "Park walk",
            sourceRecordId = null,
            source = JournalEntrySource.MANUAL,
            intensity = JournalIntensity.INTENSE,
        )
        val summary = JournalActiveInsulinSummary(2, 4f, 40, now + 4 * 3_600_000L, iobUnits = 1.2f, eiobUnits = 0.9f)
        var showHeader by mutableStateOf(false)
        var tapped: Long? = null
        compose.setContent {
            WorkoutsChart(listOf(entry), activeInsulin = summary.takeIf { showHeader }) { tapped = it }
        }
        val chip = compose.onNodeWithContentDescription("Park walk · Intense").assertHasClickAction()
        val original = chip.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { showHeader = true }
        val header = compose.onNodeWithText("IoB 1.2 U", substring = true).fetchSemanticsNode().boundsInRoot
        val moved = chip.fetchSemanticsNode().boundsInRoot
        assertTrue("The chip must yield its original slot to the expanded badge area", original != moved)
        assertFalse("The chip must stay clear of the insulin header", moved.overlaps(header))
        chip.performTouchInput { click() }
        compose.runOnIdle { assertEquals(entry.id, tapped) }
    }

    @Test
    fun temporarilyHidingMarkersRemovesExerciseTargetsButLeavesInsulinVisible() {
        val now = System.currentTimeMillis()
        val entry = ribbonJournalEntry(now - 90 * 60_000L)
        val summary = JournalActiveInsulinSummary(2, 4f, 40, now + 3_600_000L, iobUnits = 1.2f)
        var hidden by mutableStateOf(false)
        compose.setContent {
            WorkoutsChart(listOf(entry), activeInsulin = summary, markersHidden = hidden) {}
        }
        val chip = compose.onNodeWithContentDescription("Workout ·", substring = true)
        chip.assertHasClickAction()
        compose.runOnIdle { hidden = true }
        chip.assertDoesNotExist()
        compose.onNodeWithText("IoB 1.2 U", substring = true).assertIsDisplayed()
        compose.runOnIdle { hidden = false }
        chip.assertHasClickAction()
    }

    @Composable
    private fun WorkoutsChart(
        entries: List<JournalEntry>,
        activeInsulin: JournalActiveInsulinSummary? = null,
        markersHidden: Boolean = false,
        onEntryClick: (Long) -> Unit,
    ) {
        var range by remember { mutableStateOf(TimeRange.H3) }
        DashboardChartSection(
            modifier = Modifier.fillMaxWidth().height(480.dp),
            glucoseHistory = emptyList(),
            selectionRevision = 0L,
            graphLow = 2f,
            graphHigh = 12f,
            targetLow = 3.9f,
            targetHigh = 10f,
            unit = "mmol/L",
            viewMode = 0,
            onTimeRangeSelected = { range = it },
            selectedTimeRange = range,
            journalMarkers = buildJournalChartMarkers(entries, emptyMap(), "mmol/L"),
            activeInsulinSummary = activeInsulin,
            journalMarkersHidden = markersHidden,
            healthConnectActivity = true,
            healthConnectExerciseEntries = entries,
            onJournalMarkerClick = onEntryClick,
        )
    }
}
