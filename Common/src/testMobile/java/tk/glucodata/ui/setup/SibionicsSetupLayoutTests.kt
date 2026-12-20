package tk.glucodata.ui.setup

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.drivers.libre3.Libre3ReviewApplication
import tk.glucodata.drivers.libre3.Libre3ReviewNatives
import tk.glucodata.ui.theme.AppTypography

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Libre3ReviewApplication::class,
    shadows = [Libre3ReviewNatives::class],
    qualifiers = "en-w480dp-h1000dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SibionicsSetupLayoutTests {
    @get:Rule val compose = createComposeRule()

    @Before
    fun setUpReadinessDependencies() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        Libre3ReviewNatives.reset()
    }

    @Test
    fun allVariantsFitWithoutContinueButtonAndStayStableAcrossHeights() {
        val height = mutableIntStateOf(704)
        var picked: SibionicsType? = null
        showPicker(width = 448, height = { height.intValue }) { picked = it }
        dismissReadiness()

        compose.onNodeWithText("Choose sensor variant").assertDoesNotExist()
        compose.onNodeWithText(string(R.string.continue_action)).assertDoesNotExist()
        // All 6 visible Sibionics variants fit cleanly in one segmented group without scrolling at 704dp.
        for (type in SibionicsType.entries.filter { it.setupVisible }) {
            row(type).assertFullyVisible()
        }

        fun euMetrics(): Triple<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp> {
            val eu = row(SibionicsType.EU).getUnclippedBoundsInRoot()
            return Triple(eu.bottom - eu.top, eu.left, eu.right)
        }
        val (firstHeight, firstLeft, firstRight) = euMetrics()
        assertTrue("row height must meet 48dp touch target", firstHeight >= 48.dp)

        compose.runOnIdle { height.intValue = 792 }

        for (type in SibionicsType.entries.filter { it.setupVisible }) {
            row(type).assertFullyVisible()
        }
        val (heightAfter, leftAfter, rightAfter) = euMetrics()
        assertEquals(firstHeight, heightAfter)
        assertEquals(firstLeft, leftAfter)
        assertEquals(firstRight, rightAfter)
        capture("regular-light")

        // Single tap selects and advances immediately without any Continue button.
        row(SibionicsType.GS3_CN).performClick()
        compose.runOnIdle { assertEquals(SibionicsType.GS3_CN, picked) }
    }

    @Test
    fun allChoicesFitInPortraitDarkAndEnlargedText() {
        showPicker(width = 408, height = { 704 }, fontScale = 1.5f, dark = true)
        dismissReadiness()

        compose.onNodeWithText(string(R.string.continue_action)).assertDoesNotExist()
        for (type in SibionicsType.entries.filter { it.setupVisible }) {
            row(type).performScrollTo().assertFullyVisible()
        }
        capture("portrait-dark-large-text")
    }

    @Test
    fun portraitDarkRegularFitsAllVariants() {
        showPicker(width = 408, height = { 704 }, fontScale = 1f, dark = true)
        dismissReadiness()

        for (type in SibionicsType.entries.filter { it.setupVisible }) {
            row(type).assertFullyVisible()
        }
        capture("portrait-dark")
    }

    @Test
    fun shortViewportWithLargeTextAndRtlScrollsAndPicksInOneTap() {
        var picked: SibionicsType? = null
        showPicker(width = 300, height = { 280 }, fontScale = 2f, dark = true, compact = true, rtl = true) {
            picked = it
        }

        compose.onNodeWithText(string(R.string.continue_action)).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.cgm_readiness_setup_title)).assertExists()

        val targetRow = row(SibionicsType.SIBIONICS2)
        targetRow.performScrollTo().assertFullyVisible()
        capture("short-rtl-large-text")

        targetRow.performClick()
        compose.runOnIdle { assertEquals(SibionicsType.SIBIONICS2, picked) }
    }

    private fun showPicker(
        width: Int,
        height: () -> Int,
        fontScale: Float = 1f,
        dark: Boolean = false,
        compact: Boolean = false,
        rtl: Boolean = false,
        onTypeSelected: (SibionicsType) -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, fontScale = fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                MaterialTheme(
                    colorScheme = if (dark) darkColorScheme() else lightColorScheme(),
                    typography = AppTypography,
                ) {
                    Box(
                        Modifier.size(width.dp, height().dp)
                            .background(MaterialTheme.colorScheme.surface)
                            .testTag("picker")
                    ) {
                        SelectTypeStep(
                            compact = compact,
                            onNavigateToReadiness = {},
                            onTypeSelected = onTypeSelected,
                        )
                    }
                }
            }
        }
    }

    private fun dismissReadiness() {
        val dismiss = hasContentDescription(string(R.string.cgm_readiness_dismiss_action)) and hasClickAction()
        compose.onNode(dismiss).performScrollTo().performClick()
    }

    private fun row(type: SibionicsType) = compose.onNodeWithText(string(type.displayNameRes))

    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun SemanticsNodeInteraction.assertFullyVisible() {
        assertIsDisplayed()
        assertEquals(getUnclippedBoundsInRoot(), getBoundsInRoot())
    }

    private fun capture(name: String) {
        val output = File("build/outputs/layout-regressions/sibionics-$name.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onNodeWithTag("picker").captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
