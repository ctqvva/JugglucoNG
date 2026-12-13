package tk.glucodata.ui.setup

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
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
    fun extraViewportHeightKeepsTheChoicesInPlaceAndAnchorsContinue() {
        val height = mutableIntStateOf(704)
        showPicker(width = 448, height = { height.intValue })
        dismissReadiness()

        compose.onNodeWithText("Choose sensor variant").assertDoesNotExist()
        assertChoicesAndContinueFit()
        // Scroll-independent anchors: card height and horizontal bounds.
        // Absolute on-screen top depends on scroll state once the column
        // scrolls (five visible types), so it is not an invariant of the
        // layout itself; resizing/reflowing the choices would change these.
        fun euMetrics(): Triple<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp> {
            val eu = card(SibionicsType.EU).getUnclippedBoundsInRoot()
            return Triple(eu.bottom - eu.top, eu.left, eu.right)
        }
        val (firstHeight, firstLeft, firstRight) = euMetrics()
        val continueButton = compose.onNodeWithText(string(R.string.continue_action))
        assertEquals(688.dp, continueButton.getBoundsInRoot().bottom)

        compose.runOnIdle { height.intValue = 792 }

        assertChoicesAndContinueFit()
        val (heightAfter, leftAfter, rightAfter) = euMetrics()
        assertEquals(firstHeight, heightAfter)
        assertEquals(firstLeft, leftAfter)
        assertEquals(firstRight, rightAfter)
        assertEquals(776.dp, continueButton.getBoundsInRoot().bottom)
        capture("regular")
    }

    @Test
    fun allChoicesFitInPortraitWithEnlargedText() {
        showPicker(width = 408, height = { 704 }, fontScale = 1.5f, dark = true)
        dismissReadiness()

        assertChoicesAndContinueFit()
        capture("portrait-large-text")
    }

    private fun assertChoicesAndContinueFit() {
        // The choices live in the scrollable column above the pinned Continue
        // button; with five visible types the last card may sit below the fold
        // at these heights, so scroll each card fully into view to assert it.
        for (type in SibionicsType.entries.filter { it.setupVisible }) {
            card(type).performScrollTo().assertFullyVisible()
        }
        compose.onNodeWithText(string(R.string.continue_action)).assertFullyVisible()
    }

    @Test
    fun shortViewportWithLargeTextScrollsPastReadinessAndKeepsContinuePinned() {
        var continuedWith: SibionicsType? = null
        showPicker(width = 300, height = { 280 }, fontScale = 2f, dark = true, compact = true, rtl = true) {
            continuedWith = it
        }

        val continueButton = compose.onNodeWithText(string(R.string.continue_action))
        continueButton.assertFullyVisible()
        val initialButtonBounds = continueButton.getBoundsInRoot()
        compose.onNodeWithText(string(R.string.cgm_readiness_setup_title)).assertExists()

        val lastCard = card(SibionicsType.SIBIONICS2)
        lastCard.performScrollTo().assertFullyVisible()
        lastCard.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        lastCard.assertIsNotSelected().performClick().assertIsSelected()
        assertEquals(initialButtonBounds, continueButton.getBoundsInRoot())
        capture("short-large-text")

        val firstCard = card(SibionicsType.EU)
        firstCard.performScrollTo().assertFullyVisible()
        firstCard.assertIsNotSelected()
        assertEquals(initialButtonBounds, continueButton.getBoundsInRoot())
        continueButton.performClick()
        compose.runOnIdle { assertEquals(SibionicsType.SIBIONICS2, continuedWith) }
    }

    private fun showPicker(
        width: Int,
        height: () -> Int,
        fontScale: Float = 1f,
        dark: Boolean = false,
        compact: Boolean = false,
        rtl: Boolean = false,
        onNext: (SibionicsType) -> Unit = {},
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
                        var selected by remember { mutableStateOf(SibionicsType.EU) }
                        SelectTypeStep(
                            compact = compact,
                            selectedType = selected,
                            onNavigateToReadiness = {},
                            onTypeSelected = { selected = it },
                            onNext = { onNext(selected) },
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

    private fun card(type: SibionicsType) = compose.onNodeWithText(string(type.displayNameRes))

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
