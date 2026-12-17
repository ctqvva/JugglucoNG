package tk.glucodata.ui.setup

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import tk.glucodata.drivers.ottai.OttaiRegistry
import tk.glucodata.drivers.ottai.OttaiConstants
import tk.glucodata.ui.SettingsSearchIndex
import tk.glucodata.ui.SettingsSearchCondition
import org.junit.Assert.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w320dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SyaiCloudLayoutTests {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyCompleteSyaiSessionsExposeCloud() {
        val ctx = RuntimeEnvironment.getApplication()
        val login = OttaiCloudClient.LoginResult("owner", "token", "secret")
        fun checkVisible(expected: Boolean) {
            val owner = syaiCloudOwner(ctx)
            assertEquals(if (expected) "owner" else null, owner)
            val hits = SettingsSearchIndex.resolve(ctx) { it != SettingsSearchCondition.SYAI || owner != null }
            assertEquals(expected, hits.any { it.item.entry.title == R.string.syai_cloud })
        }
        checkVisible(false)
        OttaiRegistry.saveCloudSession(ctx, OttaiConstants.API_BASE_GLOBAL, OttaiRegistry.SessionProfile.GLOBAL_PHONE, login)
        checkVisible(false)
        OttaiRegistry.saveCloudSession(ctx, OttaiConstants.API_BASE_SYAI, OttaiRegistry.SessionProfile.SYAI_PHONE,
            login.copy(glucoseSecretKey = ""))
        checkVisible(false)
        OttaiRegistry.saveCloudSession(ctx, OttaiConstants.API_BASE_SYAI, OttaiRegistry.SessionProfile.SYAI_PHONE, login)
        checkVisible(true)
    }

    @Test fun cloudLight() = checkCloud(false)
    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h720dp-mdpi")
    fun cloudDarkLargeRtl() = checkCloud(true)

    private fun checkCloud(rtl: Boolean) {
        val ctx = RuntimeEnvironment.getApplication()
        OttaiRegistry.saveCloudSession(ctx, OttaiConstants.API_BASE_SYAI, OttaiRegistry.SessionProfile.SYAI_PHONE,
            OttaiCloudClient.LoginResult("owner", "token", "secret"))
        val bound = OttaiCloudClient.DeviceSummary("001122334455", "TEST", "CGM", "", 1700000000000, 0, true)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, if (rtl) 1.3f else 1f),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                MaterialTheme(colorScheme = if (rtl) darkColorScheme() else lightColorScheme(), typography = AppTypography) {
                    Surface { SyaiCloudContent(listOf(bound, bound.copy(mac = "112233445566", boundToAccount = false))) }
                }
            }
        }
        listOf(R.string.syai_invitations, R.string.syai_reports, R.string.syai_history).forEach {
            compose.onNodeWithText(ctx.getString(it)).assertHasClickAction().assertIsDisplayed()
        }
        compose.onNodeWithText(ctx.getString(R.string.syai_upload_glucose, bound.mac)).assertHasClickAction().assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.syai_upload_glucose, "112233445566")).assertDoesNotExist()
        val output = File("build/outputs/layout-regressions/syai-cloud-${if (rtl) "rtl" else "light"}.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
