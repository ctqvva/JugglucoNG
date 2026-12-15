package tk.glucodata.ui

import android.app.Application
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.center
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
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
@Config(sdk = [33], application = Application::class, qualifiers = "en-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DashboardSensorControlsTests {
    @get:Rule val compose = createComposeRule()

    @Test fun shortSensorNameKeepsItsLeadingInset() {
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                SensorIdentityControl(
                    name = "Sensor",
                    selected = true,
                    selectable = true,
                    color = Color(0xFFBD8550),
                    onToggle = {},
                    onPickColor = {},
                    modifier = Modifier.width(240.dp),
                )
            }
        }

        val toggle = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
            .fetchSemanticsNode()
        val name = compose.onNodeWithText("Sensor", useUnmergedTree = true).fetchSemanticsNode()
        // 12 dp inset, 20 dp check, 8 dp gap.
        val expected = with(toggle.layoutInfo.density) { 40.dp.toPx() }
        assertEquals(expected, name.boundsInRoot.left - toggle.boundsInRoot.left, 1f)
    }

    @Test fun reorderAndVisibilityTargetTheIntendedSensors() {
        var choices by mutableStateOf(
            listOf(
                DashboardSensorChoice("first", "First sensor", true, 0xFFC599DB.toInt()),
                DashboardSensorChoice("second", "Second sensor", true, 0xFFBD8550.toInt(), customColor = true)
            )
        )
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                DashboardSensorControlsContent(
                    visible = choices,
                    onReorder = { serial, target ->
                        assertEquals(choices.last().serial, serial)
                        assertEquals(choices.first().serial, target)
                        choices = choices.reversed()
                    },
                    onToggle = { serial -> choices = choices.map { if (it.serial == serial) it.copy(shown = !it.shown) else it } },
                    onColorChange = { _, _ -> }
                )
            }
        }

        val handle = compose.onNode(
            hasContentDescription("Second sensor") and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
        )
        val firstY = compose.onNodeWithText("First sensor").fetchSemanticsNode().boundsInRoot.center.y
        val secondY = compose.onNodeWithText("Second sensor").fetchSemanticsNode().boundsInRoot.center.y
        handle.performTouchInput {
            swipe(center, center + Offset(0f, firstY - secondY - 16f), durationMillis = 1000)
        }
        compose.waitForIdle()
        assertEquals("second", choices.first().serial)

        fun switch(name: String) = compose.onNode(
            hasText(name) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
        )
        val firstBounds = compose.onNodeWithText("First sensor").fetchSemanticsNode().boundsInRoot
        val secondBounds = compose.onNodeWithText("Second sensor").fetchSemanticsNode().boundsInRoot
        switch("First sensor").performClick().assertIsOff()
        switch("Second sensor").assertIsOn().assertIsNotEnabled()
        assertEquals(firstBounds, compose.onNodeWithText("First sensor").fetchSemanticsNode().boundsInRoot)
        assertEquals(secondBounds, compose.onNodeWithText("Second sensor").fetchSemanticsNode().boundsInRoot)
        compose.mainClock.autoAdvance = false
        val arrow = compose.onNode(hasContentDescription("Move up") and hasClickAction())
        val node = arrow.fetchSemanticsNode()
        val beforeTap = node.touchBoundsInRoot
        val targetSize = with(node.layoutInfo.density) { 48.dp.toPx() }
        assertEquals(targetSize, beforeTap.width, 1f)
        assertEquals(targetSize, beforeTap.height, 1f)
        arrow.performTouchInput { click() }
        compose.mainClock.advanceTimeBy(64)
        assertEquals("first", choices.first().serial)
        val top = secondBounds.center.y
        val bottom = firstBounds.center.y
        for (name in listOf("First sensor", "Second sensor")) {
            val y = compose.onNodeWithText(name).fetchSemanticsNode().boundsInRoot.center.y
            assertTrue("$name should travel between $top and $bottom, was at $y", y > top && y < bottom)
        }
        compose.mainClock.autoAdvance = true
        assertEquals(top, compose.onNodeWithText("First sensor").fetchSemanticsNode().boundsInRoot.center.y, 1f)
        val down = compose.onNode(hasContentDescription("Move down") and hasClickAction())
        assertEquals(top, down.fetchSemanticsNode().boundsInRoot.center.y, 1f)
        switch("First sensor").assertIsOff().performClick().assertIsOn()

        // After the drag spring lands, committing the order must keep the rows in those slots.
        compose.mainClock.autoAdvance = false
        arrow.performTouchInput {
            swipe(center, center + Offset(0f, top - bottom - 16f), durationMillis = 600)
        }
        compose.mainClock.advanceTimeUntil(timeoutMillis = 2000) { choices.first().serial == "second" }
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            val landedY = compose.onNodeWithText("Second sensor").fetchSemanticsNode().boundsInRoot.center.y
            val displacedY = compose.onNodeWithText("First sensor").fetchSemanticsNode().boundsInRoot.center.y
            assertEquals(top, landedY, 1f)
            assertEquals(bottom, displacedY, 1f)
        }
    }

    @Test fun reorderArrowsFollowLivePanelForegroundWithoutReopening() {
        var choices by mutableStateOf(
            listOf(
                DashboardSensorChoice("first", "First sensor", true, 0xFFC599DB.toInt()),
                DashboardSensorChoice("second", "Second sensor", true, 0xFFBD8550.toInt())
            )
        )
        val darkPanel = Color(0xFF43516B)
        val lightPanel = Color(0xFF59F4B1)
        val lightInk = Color(0xFFDCE9FF)
        val darkInk = Color(0xFF00543B)
        var panel by mutableStateOf(darkPanel)
        var ink by mutableStateOf(lightInk)
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                CompositionLocalProvider(LocalContentColor provides ink) {
                    DashboardSensorControlsContent(
                        visible = choices,
                        onReorder = { _, _ ->
                            choices = choices.reversed()
                            panel = lightPanel
                            ink = darkInk
                        },
                        onToggle = {},
                        onColorChange = { _, _ -> },
                        containerColor = panel,
                    )
                }
            }
        }
        fun assertArrowColor(label: String, expected: Color) {
            val pixels = compose.onNode(hasContentDescription(label) and hasClickAction())
                .captureToImage().toPixelMap()
            var matches = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (kotlin.math.abs(pixel.red - expected.red) < 0.04f &&
                    kotlin.math.abs(pixel.green - expected.green) < 0.04f &&
                    kotlin.math.abs(pixel.blue - expected.blue) < 0.04f) matches++
            }
            assertTrue("$label did not draw the current panel foreground", matches > 0)
        }
        assertArrowColor("Move up", lightInk)
        assertArrowColor("Move down", lightInk)
        compose.onNode(hasContentDescription("Move up") and hasClickAction()).performClick()
        compose.waitForIdle()
        assertArrowColor("Move up", darkInk)
        assertArrowColor("Move down", darkInk)
        compose.runOnIdle {
            panel = darkPanel
            ink = lightInk
        }
        compose.waitForIdle()
        assertArrowColor("Move up", lightInk)
        assertArrowColor("Move down", lightInk)
    }
}
