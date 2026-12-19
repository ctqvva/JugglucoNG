package tk.glucodata.ui

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.os.Build
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.ui.components.TabScreenDefaults

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 33], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DashboardStatusBarTests {
    @get:Rule val compose = createComposeRule()

    @Test
    fun themeKeepsStatusBarTransparentAndUpdatesIconAppearance() {
        var hostView: android.view.View? = null

        compose.setContent {
            JugglucoTheme(themeMode = ThemeMode.DARK) {
                hostView = LocalView.current
            }
        }
        compose.waitForIdle()

        val view = requireNotNull(hostView)
        val window = (view.context as Activity).window
        assertEquals(Color.TRANSPARENT, window.statusBarColor)
        if (Build.VERSION.SDK_INT >= 29) {
            assertFalse(window.isStatusBarContrastEnforced)
        }
        assertFalse(WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars)
    }

    @Test
    fun lightThemeKeepsStatusBarTransparentWithDarkIcons() {
        var hostView: android.view.View? = null

        compose.setContent {
            JugglucoTheme(themeMode = ThemeMode.LIGHT) {
                hostView = LocalView.current
            }
        }
        compose.waitForIdle()

        val view = requireNotNull(hostView)
        val window = (view.context as Activity).window
        assertEquals(Color.TRANSPARENT, window.statusBarColor)
        if (Build.VERSION.SDK_INT >= 29) {
            assertFalse(window.isStatusBarContrastEnforced)
        }
        assertTrue(WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars)
    }

    @Test
    fun portraitTopPaddingReclaimsRedundantGapWithoutEnteringSafeInset() {
        assertEquals(12.dp, portraitDashboardTopPadding(0.dp))
        assertEquals(8.dp, portraitDashboardTopPadding(24.dp))
        assertEquals(8.dp, portraitDashboardTopPadding(48.dp))
        assertEquals(8.dp, portraitDashboardTopPadding(64.dp))
        for (inset in listOf(0, 16, 24, 32, 48, 64)) {
            assertTrue(
                "Hero must stay below the safe top inset for ${inset}dp",
                portraitDashboardTopPadding(inset.dp) >= 0.dp
            )
        }
    }

    @Test
    fun tabScreenTopPaddingReclaimsCutoutSpaceWhilePreservingHeaderClearance() {
        assertEquals(16.dp, TabScreenDefaults.topPaddingForInset(0.dp))
        assertEquals(8.dp, TabScreenDefaults.topPaddingForInset(24.dp))
        assertEquals(8.dp, TabScreenDefaults.topPaddingForInset(48.dp))
        assertEquals(8.dp, TabScreenDefaults.topPaddingForInset(64.dp))

        assertEquals(16.dp, TabScreenDefaults.contentPadding().calculateTopPadding())
        assertEquals(32.dp, TabScreenDefaults.contentPadding(topInset = 24.dp).calculateTopPadding())
        assertEquals(72.dp, TabScreenDefaults.contentPadding(topInset = 64.dp).calculateTopPadding())
    }

    @Test
    fun settingsSearchBarTracksSlotThenPinsWithMaskingBackdrop() {
        val pinnedTop = 100
        val fade = 32f

        // At rest under the Settings title: tracks slot with zero backdrop.
        val atRest = computePinnedSearchBarPlacement(
            pinnedTopPx = pinnedTop,
            slotOffsetPx = 140,
            titleBottomOffsetPx = null,
            firstVisibleItemIndex = 0,
            fadeDistancePx = fade,
        )
        assertEquals(240, atRest.topPx)
        assertEquals(0f, atRest.backdropAlpha, 0.001f)

        // Halfway through the final fade band before pinning.
        val approaching = computePinnedSearchBarPlacement(
            pinnedTopPx = pinnedTop,
            slotOffsetPx = 16,
            titleBottomOffsetPx = null,
            firstVisibleItemIndex = 0,
            fadeDistancePx = fade,
        )
        assertEquals(116, approaching.topPx)
        assertEquals(0.5f, approaching.backdropAlpha, 0.001f)

        // Reaches the pinned slot: locks at pinnedTop with opaque backdrop.
        val pinned = computePinnedSearchBarPlacement(
            pinnedTopPx = pinnedTop,
            slotOffsetPx = 0,
            titleBottomOffsetPx = null,
            firstVisibleItemIndex = 1,
            fadeDistancePx = fade,
        )
        assertEquals(pinnedTop, pinned.topPx)
        assertEquals(1f, pinned.backdropAlpha, 0.001f)

        // Scrolled far down (slot no longer visible): stays pinned with opaque backdrop.
        val scrolledDeep = computePinnedSearchBarPlacement(
            pinnedTopPx = pinnedTop,
            slotOffsetPx = null,
            titleBottomOffsetPx = null,
            firstVisibleItemIndex = 10,
            fadeDistancePx = fade,
        )
        assertEquals(pinnedTop, scrolledDeep.topPx)
        assertEquals(1f, scrolledDeep.backdropAlpha, 0.001f)

        // Tall title pushes search slot below viewport on item 0: stays below title, no backdrop.
        val belowTallTitle = computePinnedSearchBarPlacement(
            pinnedTopPx = pinnedTop,
            slotOffsetPx = null,
            titleBottomOffsetPx = 400,
            firstVisibleItemIndex = 0,
            fadeDistancePx = fade,
        )
        assertEquals(500, belowTallTitle.topPx)
        assertEquals(0f, belowTallTitle.backdropAlpha, 0.001f)
    }
}
