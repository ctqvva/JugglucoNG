package tk.glucodata.ui.setup

import android.app.Application
import android.graphics.Bitmap
import android.view.Window
import android.view.WindowManager
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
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

    private fun captureDialog(name: String) {
        val output = File("build/outputs/layout-regressions/syai-$name.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onNode(isDialog()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(5000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun invitationsAndContactEditor() {
        val ctx = RuntimeEnvironment.getApplication()
        val rows = JSONArray().put(JSONObject().put("email", "example@example.org")
            .put("state", "NOT_CONFIRM").put("inviteId", 42))
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                SyaiInvitations("owner", { _, _, _, _, _ -> rows }) {}
            }
        }
        awaitText("example@example.org")
        compose.onNodeWithText("example@example.org").performClick()
        compose.onNodeWithText(ctx.getString(R.string.syai_cancel_invite)).assertIsDisplayed()
        captureDialog("invitations")
        compose.onNodeWithText(ctx.getString(R.string.lumiflex_invite_title)).performClick()
        compose.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.ottai_email_hint))).assertIsDisplayed()
        captureDialog("email")
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("draft@example.org")
        compose.onNodeWithContentDescription(ctx.getString(R.string.navigate_back)).performClick()
        compose.onNodeWithText(ctx.getString(R.string.lumiflex_discard_changes_title)).assertDoesNotExist()
        compose.onNodeWithText("example@example.org").assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.lumiflex_invite_title)).performClick()
        compose.onNodeWithText("draft@example.org").assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.lumiflex_phone_mode)).performClick()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        compose.onNodeWithText("+").assertIsDisplayed()
        val number = compose.onAllNodes(hasSetTextAction())[0]
        compose.onNodeWithText(ctx.getString(R.string.ottai_sms_country_title)).assertDoesNotExist()
        captureDialog("editor")
        val send = ctx.getString(R.string.lumiflex_send_invite)
        number.performTextInput("421")
        compose.onNodeWithText("Slovakia").assertIsDisplayed()
        compose.onNodeWithText(send).performScrollTo().assertIsNotEnabled()
        number.performScrollTo().performTextInput("000012345")
        number.assert(hasText("421 000012345"))
        number.performTextInput("9")
        number.assert(hasText("421 000012345"))
        captureDialog("phone")
        number.performTextReplacement("+1 202 555 0100")
        compose.onNodeWithText("United States").assertIsDisplayed()
        number.performTextReplacement("+1 202 555 01009")
        number.assert(hasText("1 2025550100"))
        number.performTextReplacement("+421 (000) 012-345")
        number.assert(hasText("421 000012345"))
        compose.onNodeWithText(send).performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("+421 000012345", substring = true).assertIsDisplayed()
    }

    @Test fun doctorUsesEmailWithoutLinkPermissions() {
        val ctx = RuntimeEnvironment.getApplication()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = AppTypography) {
                SyaiInvitations("owner", { _, _, method, path, fields ->
                    requests.add(method)
                    if (path == "link/verifyBeforeInviteDoctor") {
                        JSONObject().put("email", fields.getString("toMail")).put("fullName", "Test doctor")
                    } else JSONArray()
                }) {}
            }
        }
        awaitText(ctx.getString(R.string.lumiflex_no_followers))
        compose.onNodeWithText("Syai Doctor").performClick()
        awaitText(ctx.getString(R.string.no_data_available))
        val send = ctx.getString(R.string.lumiflex_send_invite)
        compose.onNodeWithText(send).performClick()
        compose.onNodeWithText(ctx.getString(R.string.settings_section_sharing)).assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("doctor@example.org")
        captureDialog("doctor")
        compose.onNode(hasClickAction() and hasText(send)).performClick()
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("Test doctor", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf("GET", "GET", "GET"), requests.toList())
    }

    @Test fun invitationLoading() {
        val release = java.util.concurrent.CountDownLatch(1)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme(), typography = AppTypography) {
                    SyaiInvitations("owner", { _, _, _, _, _ ->
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        JSONArray()
                    }) {}
                }
            }
            compose.mainClock.advanceTimeBy(600)
            compose.onNode(hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate))
                .assertIsDisplayed()
            captureDialog("loading")
        } finally {
            release.countDown()
            compose.mainClock.autoAdvance = true
        }
    }

    private fun page() = JSONObject().put("totalPage", 1).put("items", JSONArray().apply {
        for (index in 1..2) put(JSONObject().put("deviceId", index).put("serialNo", "TEST-00$index")
            .put("bindTime", 1700000000L).put("unbindTime", 1700200000L).put("unBindTime", 1700200000L)
            .put("deviceType", "CGM"))
    })

    @Test fun reportPeriods() {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = AppTypography) {
                SyaiReportList("owner", { _, _, _, _, _ -> page() }) {}
            }
        }
        awaitText("TEST-002")
        compose.onNodeWithText("TEST-001").assertHasClickAction()
        captureDialog("reports")
    }

    @Test fun historyAllowsScreenshotsAndExpandsWithoutInterceptingActions() {
        lateinit var window: Window
        var presses = 0
        compose.setContent {
            SyaiDialog(R.string.syai_history, rememberCloudOperation(), {}) {
                window = (LocalView.current.parent as DialogWindowProvider).window
                SavedSensorEntry("Sensor", "Started", "Model", expandable = true) {
                    FilledTonalButton(onClick = { presses++ }) { Text("Load") }
                }
            }
        }
        compose.runOnIdle { assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) }
        val card = compose.onNodeWithText("Sensor")
        val collapsed = card.fetchSemanticsNode().boundsInRoot.height
        compose.mainClock.autoAdvance = false
        card.performClick()
        compose.mainClock.advanceTimeBy(80)
        val intermediate = card.fetchSemanticsNode().boundsInRoot.height
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val expanded = card.fetchSemanticsNode().boundsInRoot.height
        assertTrue(intermediate > collapsed && intermediate < expanded)
        compose.onNodeWithText("Load").performTouchInput { click() }
        compose.onNodeWithText("Load").assertIsDisplayed()
        assertEquals(1, presses)
    }

    @Test fun previousSensorDetails() {
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                SyaiSensorHistory("owner", null, { _, _, _, _, _ -> page() }) {}
            }
        }
        awaitText("TEST-002")
        val ctx = RuntimeEnvironment.getApplication()
        compose.onNodeWithText(ctx.getString(R.string.mirror_details)).assertDoesNotExist()
        compose.onNodeWithText("CGM", substring = true).assertDoesNotExist()
        val card = compose.onNodeWithText("TEST-001")
        card.assertWidthIsEqualTo(288.dp).assertHeightIsAtLeast(48.dp)
        card.performTouchInput { click(Offset(width - 28f, 28f)) }
        compose.onNodeWithText("CGM", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2 d 7 h 33 min", substring = true).assertIsDisplayed()
        // Separate taps so selectable text receives individual clicks, not a double-tap selection.
        card.performTouchInput { advanceEventTime(500); click(Offset(center.x, height - 6f)) }
        compose.onNodeWithText("CGM", substring = true).assertDoesNotExist()
        card.performTouchInput { advanceEventTime(500); click(Offset(4f, center.y)) }
        compose.onAllNodesWithText("CGM", substring = true).assertCountEquals(1)
        captureDialog("previous")
    }

    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h720dp-mdpi")
    fun missingEndDoesNotShowADuration() {
        RuntimeEnvironment.setFontScale(1.3f)
        val records = page()
        records.getJSONArray("items").getJSONObject(0).remove("unbindTime")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.3f), LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = lightColorScheme(), typography = AppTypography) {
                    SyaiSensorHistory("owner", null, { _, _, _, _, _ -> records }) {}
                }
            }
        }
        awaitText("TEST-002")
        val ctx = RuntimeEnvironment.getApplication()
        compose.onNodeWithText("—", substring = true).assertIsDisplayed()
        compose.onNodeWithText("TEST-001").performClick()
        compose.onNodeWithText("TEST-002").performClick()
        compose.onAllNodesWithText(ctx.getString(R.string.syai_history_duration), substring = true).assertCountEquals(1)
        captureDialog("previous-rtl")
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
        var signedOut = false
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, if (rtl) 1.3f else 1f),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                MaterialTheme(colorScheme = if (rtl) darkColorScheme() else lightColorScheme(), typography = AppTypography) {
                    Surface { SyaiCloudContent(listOf(bound, bound.copy(mac = "112233445566", boundToAccount = false)), true, { signedOut = true }) }
                }
            }
        }
        listOf(R.string.syai_invitations, R.string.syai_reports, R.string.syai_history).forEach {
            compose.onNodeWithText(ctx.getString(it)).assertHasClickAction().assertIsDisplayed()
        }
        compose.onNodeWithText(bound.mac).assertHasClickAction().assertIsDisplayed()
        compose.onNodeWithText("112233445566").assertDoesNotExist()
        val output = File("build/outputs/layout-regressions/syai-cloud-${if (rtl) "rtl" else "light"}.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        compose.onNodeWithText(ctx.getString(R.string.ottai_sign_out)).performClick()
        compose.runOnIdle { assertTrue(signedOut) }
    }
}
