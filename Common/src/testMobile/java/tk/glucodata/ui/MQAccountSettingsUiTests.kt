package tk.glucodata.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.drivers.mq.MQConstants
import tk.glucodata.drivers.mq.MQRegistry

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w420dp-h1000dp-mdpi")
class MQAccountSettingsUiTests {
    @get:Rule val compose = createComposeRule()

    @Test
    fun savedCredentialsCanSignInAndFollowerSettingsRemainReachable() {
        MQRegistry.saveAccountState(
            RuntimeEnvironment.getApplication(), "123456789", "savedPassword", MQConstants.VENDOR_BASE_URL,
        )
        var openedFollower = false
        compose.setContent {
            MaterialTheme {
                MQAccountSettingsContent(onBack = {}, onNavigateToFollower = { openedFollower = true })
            }
        }

        compose.onNodeWithText("Sign in").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Glutec follower").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(openedFollower) }
        compose.onNodeWithText("SMS sign-in and recovery").assertDoesNotExist()
        compose.onNodeWithText("Advanced").assertDoesNotExist()
    }
}
