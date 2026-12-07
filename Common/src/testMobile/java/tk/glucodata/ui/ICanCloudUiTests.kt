package tk.glucodata.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R
import tk.glucodata.share.ican.FollowerFriends
import tk.glucodata.ui.theme.AppTypography

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "ru-w460dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ICanCloudUiTests {
    @get:Rule val compose = createComposeRule()

    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun signedInStateDoesNotOfferAccountEditing() {
        val account = "user@example.com"
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                ICanHealthCloudSettingsContent(
                    state = ICanHealthCloudUiState(
                        account = account,
                        signedIn = true,
                        enabled = true,
                        lastSyncMs = 1L,
                    ),
                )
            }
        }
        compose.onNodeWithText(account).assertExists()
        compose.onNodeWithText(context.getString(R.string.ican_health_sign_out)).assertExists()
        compose.onAllNodesWithText(context.getString(R.string.ican_health_account))
            .fetchSemanticsNodes()
            .let { nodes -> assertTrue("Signed-in screen must not expose the account form", nodes.isEmpty()) }
    }

    @Test
    fun inviteButtonIsDisabledWhileAnInviteIsInFlight() {
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                ICanHealthCloudFollowersContent(
                    state = ICanHealthCloudFollowersUiState(
                        email = "friend@example.com",
                        operation = ICanFollowerOperation.INVITE,
                    ),
                )
            }
        }
        compose.onNodeWithTag("ican-invite").assertIsNotEnabled()
    }

    @Test
    fun removalRequiresConfirmation() {
        var removedId: String? = null
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                ICanHealthCloudFollowersContent(
                    state = ICanHealthCloudFollowersUiState(
                        followers = listOf(
                            FollowerFriends(id = "follower-1", sharerName = "Care partner", status = "1"),
                        ),
                    ),
                    actions = ICanFollowerActions(remove = { removedId = it }),
                )
            }
        }
        compose.onAllNodesWithContentDescription(context.getString(R.string.ican_health_remove))[0]
            .performClick()
        compose.onNodeWithTag("ican-follower-remove-confirm").assertExists()
        assertNull(removedId)
    }
}
