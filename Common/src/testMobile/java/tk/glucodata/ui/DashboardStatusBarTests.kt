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
        assertEquals(4.dp, portraitDashboardTopPadding(24.dp))
        assertEquals(4.dp, portraitDashboardTopPadding(31.dp))
        assertEquals(0.dp, portraitDashboardTopPadding(32.dp))
        assertEquals(0.dp, portraitDashboardTopPadding(48.dp))
        assertEquals(0.dp, portraitDashboardTopPadding(64.dp))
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
        assertEquals(8.dp, TabScreenDefaults.topPaddingForInset(31.dp))
        assertEquals(4.dp, TabScreenDefaults.topPaddingForInset(32.dp))
        assertEquals(4.dp, TabScreenDefaults.topPaddingForInset(64.dp))

        assertEquals(16.dp, TabScreenDefaults.contentPadding().calculateTopPadding())
        assertEquals(32.dp, TabScreenDefaults.contentPadding(topInset = 24.dp).calculateTopPadding())
        assertEquals(68.dp, TabScreenDefaults.contentPadding(topInset = 64.dp).calculateTopPadding())
    }
}
