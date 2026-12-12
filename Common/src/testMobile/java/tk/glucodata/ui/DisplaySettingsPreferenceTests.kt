package tk.glucodata.ui

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.NavController
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R
import tk.glucodata.accessibility.AODOverlayService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w600dp-h1000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DisplaySettingsPreferenceTests {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aodControlUsesCurrentPreferenceAndDoesNotOverwriteAnotherChange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val lockscreen = AODOverlayService.PREF_SHOW_ON_LOCKSCREEN
        prefs.edit().putBoolean(lockscreen, false).putInt("aod_font_weight", 400).commit()
        compose.setContent {
            val uiContext = LocalContext.current
            val navController = remember { NavController(uiContext) }
            MaterialTheme { AodSettingsScreen(navController) }
        }
        compose.waitForIdle()

        // Another writer (e.g. settings restoration) changes both while the screen is retained.
        compose.runOnIdle {
            prefs.edit().putBoolean(lockscreen, true).putInt("aod_font_weight", 500).apply()
        }
        compose.onNodeWithText(context.getString(R.string.aod_show_on_lockscreen))
            .performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(prefs.getBoolean(lockscreen, true))
            assertEquals(500, prefs.getInt("aod_font_weight", 0))
            // Editing one control must not materialize the defaults of untouched controls.
            assertFalse(prefs.contains("aod_opacity"))
            assertFalse(prefs.contains(AODOverlayService.PREF_ARROW_SCALE))
            assertEquals(1.0f, AODOverlayService.readArrowScale(prefs), 0.0f)
            prefs.edit().putFloat(AODOverlayService.PREF_ARROW_SCALE, 1.75f).apply()
            assertEquals(1.75f, AODOverlayService.readArrowScale(prefs), 0.0f)
        }
    }
}
