package tk.glucodata.ui.setup

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.ui.theme.AppTypography

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w320dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SyaiHistoryLayoutTests {
    @get:Rule val compose = createComposeRule()

    @Test fun currentBindingSurvivesUnavailableList() = checkHistory(false)
    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h720dp-mdpi")
    fun currentBindingAtLargeFontInRtl() {
        RuntimeEnvironment.setFontScale(1.3f)
        checkHistory(true)
    }

    private fun checkHistory(rtl: Boolean) {
        val ctx = RuntimeEnvironment.getApplication()
        val bound = OttaiCloudClient.DeviceSummary("001122334455", "TEST", "CGM", "", 1700000000000, 0, true)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, if (rtl) 1.3f else 1f),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                MaterialTheme(colorScheme = if (rtl) darkColorScheme() else lightColorScheme(), typography = AppTypography) {
                    SyaiSensorHistory("signed-out", bound) {}
                }
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText(ctx.getString(R.string.syai_sign_in)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(bound.mac).assertIsDisplayed().performClick()
        compose.onNodeWithText(ctx.getString(R.string.syai_coefficients)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.syai_load_coefficients)).performScrollTo().assertIsDisplayed()
        val output = File("build/outputs/layout-regressions/syai-history-${if (rtl) "rtl" else "light"}.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onNode(isDialog()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
