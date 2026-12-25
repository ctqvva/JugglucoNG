package tk.glucodata.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Calendar
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.data.journal.JournalActionOrder
import tk.glucodata.data.journal.JournalActiveInsulinSummary
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.components.SettingsSearchReveal
import tk.glucodata.ui.journal.JournalEntryTypesContent
import tk.glucodata.ui.journal.JournalFloatingActionMenu
import tk.glucodata.ui.theme.AppTypography
import tk.glucodata.ui.util.createDisplayDateFormat

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = JournalChartControlsTests.TestApplication::class,
    qualifiers = "en-w412dp-h1000dp-mdpi", shadows = [ChartTestNatives::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JournalChartControlsTests {
    class TestApplication : Applic() { override fun onCreate() {} }
    @get:Rule val compose = createComposeRule()

    @Test
    fun shortcutIsSeparateFromEntryOrderAndImportedSwitches() {
        var enabled by mutableStateOf(false)
        var imports by mutableStateOf(false)
        compose.setContent {
            MaterialTheme(if (imports) lightColorScheme() else darkColorScheme(), typography = AppTypography) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, if (imports) 1.3f else 1f),
                    LocalLayoutDirection provides if (imports) LayoutDirection.Rtl else LayoutDirection.Ltr
                ) {
                    JournalEntryTypesContent(
                        journalEnabled = true, hiddenTypes = setOf(JournalEntryType.TEMP_BASAL),
                        actionOrder = JournalActionOrder.DEFAULT, onShownChange = { _, _ -> fail() },
                        onOrderChange = { fail() }, hasTempBasals = imports, bloodPressureEnabled = imports,
                        shortcutEnabled = enabled, onShortcutChange = { enabled = it },
                        modifier = Modifier.width(if (imports) 320.dp else 412.dp).fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surface).testTag("settings")
                    )
                }
            }
        }
        compose.onNodeWithText("Temp Basal").assertDoesNotExist()
        save("entries", compose.onNodeWithTag("settings"))
        compose.onNodeWithText("Marker shortcut").performClick()
        compose.runOnIdle {
            assertTrue(enabled)
            imports = true
        }
        compose.onNodeWithText("Temp Basal").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Marker shortcut").performScrollTo().assertIsDisplayed()
        save("entries-rtl", compose.onNodeWithTag("settings"))
    }

    @Test
    fun searchRevealsMarkerShortcutBelowTheFold() {
        val result = SettingsSearchIndex.entries.single { it.title == R.string.journal_chart_shortcut }
        assertEquals(SettingsSearchTarget.Route("settings/journal/entry-types"), result.target)
        SettingsSearchReveal.request(result.anchor)
        try {
            compose.setContent {
                JournalEntryTypesContent(
                    journalEnabled = true, hiddenTypes = emptySet(), actionOrder = JournalActionOrder.DEFAULT,
                    onShownChange = { _, _ -> fail() }, onOrderChange = { fail() },
                    hasTempBasals = true, shortcutEnabled = false, onShortcutChange = { fail() },
                    modifier = Modifier.height(240.dp)
                )
            }
            compose.onNodeWithText("Marker shortcut").assertIsDisplayed()
        } finally {
            SettingsSearchReveal.request(null)
        }
    }

    @Test
    fun chartShortcutIsOptionalAndDoesNotSelectAnEntry() {
        val anchor = ChartActionAnchor().apply {
            dotOnScreen = Offset(60f, 350f)
            floorOnScreen = 700f
        }
        var enabled by mutableStateOf(false)
        var hidden by mutableStateOf(false)
        var selected: JournalEntryType? = null
        compose.setContent {
            MaterialTheme(darkColorScheme(), typography = AppTypography) {
                JournalFloatingActionMenu(
                    123L, anchor, markersHidden = hidden,
                    onToggleMarkers = if (enabled) ({ hidden = !hidden }) else null,
                    onDismissRequest = {}, onTypeSelected = { type, _ -> selected = type }
                )
            }
        }
        compose.onNodeWithText("Note").assertExists()
        compose.onNodeWithText("Hide markers").assertDoesNotExist()
        compose.runOnIdle { enabled = true }
        val hide = compose.onNodeWithText("Hide markers")
        val note = compose.onNodeWithText("Note")
        assertTrue(hide.fetchSemanticsNode().boundsInRoot.bottom < note.fetchSemanticsNode().boundsInRoot.top)
        save("chart-menu", compose.onNode(isPopup()))
        hide.performClick()
        val show = compose.onNodeWithText("Show markers").fetchSemanticsNode().boundsInRoot.center
        // The finger stream is a snapshotFlow. Give the held position its own frame
        // before lifting so the two changes are not coalesced by the test dispatcher.
        compose.runOnIdle { anchor.heldFinger = HeldFinger(show, lifted = false) }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { anchor.heldFinger = HeldFinger(show, lifted = true) }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertFalse(hidden)
            assertNull(selected)
        }
        note.performClick()
        compose.runOnIdle { assertEquals(JournalEntryType.NOTE, selected) }
    }

    @Test
    @Config(qualifiers = "en-w640dp-h280dp-land-mdpi")
    fun shortcutKeepsLastEntryReachableInShortWindows() {
        val anchor = ChartActionAnchor().apply {
            dotOnScreen = Offset(560f, 140f)
            floorOnScreen = 250f
            opensLeft = true
        }
        var selected: JournalEntryType? = null
        compose.setContent {
            MaterialTheme(lightColorScheme(), typography = AppTypography) {
                JournalFloatingActionMenu(
                    123L, anchor, markersHidden = true, onToggleMarkers = {},
                    onDismissRequest = {}, onTypeSelected = { type, _ -> selected = type }
                )
            }
        }
        val popup = compose.onNode(isPopup())
        val window = popup.fetchSemanticsNode().boundsInRoot
        val shortcut = compose.onNodeWithText("Show markers").assertIsDisplayed()
        assertTrue(shortcut.fetchSemanticsNode().boundsInRoot.top >= window.top)
        val insulin = compose.onNodeWithText("Insulin").assertIsDisplayed()
        assertTrue(insulin.fetchSemanticsNode().boundsInRoot.bottom <= window.bottom)
        save("chart-menu-landscape", popup)
        insulin.performTouchInput { click() }
        compose.runOnIdle { assertEquals(JournalEntryType.INSULIN, selected) }
    }

    @Test
    @Config(qualifiers = "pt-w320dp-h800dp-mdpi")
    fun portugueseDateLeavesRoomForBothInsulinValues() {
        val day = Calendar.getInstance().apply { set(2025, Calendar.DECEMBER, 24, 14, 0) }.time
        val date = createDisplayDateFormat("EEEEMMMMd", null).format(day)
        compose.setContent {
            MaterialTheme(darkColorScheme(), typography = AppTypography) {
                DashboardChartSection(
                    modifier = Modifier.fillMaxWidth().height(480.dp).background(MaterialTheme.colorScheme.surface).testTag("chart"),
                    glucoseHistory = emptyList(), selectionRevision = 0L,
                    dataBounds = ChartDataBounds(day.time - 86_400_000L, day.time), previousSensor = true,
                    graphLow = 2f, graphHigh = 12f, targetLow = 3.9f, targetHigh = 10f, unit = "mmol/L",
                    viewMode = 0, onTimeRangeSelected = {}, selectedTimeRange = TimeRange.H3,
                    activeInsulinSummary = JournalActiveInsulinSummary(1, 2f, 50, null, 1.8f, 1.8f),
                    activeCarbsGrams = 9.3f
                )
            }
        }
        val label = compose.onNodeWithContentDescription(date).assertIsDisplayed()
        val values = compose.onAllNodes(hasText("IoB", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(2, values.size)
        val dateBounds = label.fetchSemanticsNode().boundsInRoot
        values.forEach { assertTrue(it.boundsInRoot.right < dateBounds.left) }
        save("chart-date", compose.onNodeWithTag("chart"))
    }

    private fun save(name: String, node: SemanticsNodeInteraction) {
        val file = File("build/outputs/layout-regressions/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { node.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
