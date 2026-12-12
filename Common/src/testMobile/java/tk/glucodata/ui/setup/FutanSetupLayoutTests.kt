package tk.glucodata.ui.setup

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FutanSetupLayoutTests {
    @get:Rule val compose = createComposeRule()

    @Test
    fun completeScanReplacesTechnicalFieldsAndKeepsPrimaryActionVisible() {
        var mode by mutableStateOf(FutanSetupEntryMode.REVIEW_SCAN)
        var confirmations = 0
        var rescans = 0
        val context = RuntimeEnvironment.getApplication()
        val confirm = context.getString(R.string.confirm)
        val scan = context.getString(R.string.scan_qr_button)
        val edit = context.getString(R.string.edit)
        val scanned = context.getString(R.string.futan_scan_confirm_title)
        val keyLabel = context.getString(R.string.futan_key_label)
        val macLabel = context.getString(R.string.futan_mac_label)

        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(288.dp).height(240.dp).verticalScroll(rememberScrollState())) {
                    FutanSetupEntryBody(
                        ui = rememberWizardUiMetrics(),
                        mode = mode,
                        valid = mode != FutanSetupEntryMode.EDIT_SCAN,
                        failed = false,
                        onConfirm = { confirmations++ },
                        onEdit = { mode = FutanSetupEntryMode.EDIT_SCAN },
                        onRescan = { rescans++ },
                    ) {
                        Text(keyLabel)
                        Text(macLabel)
                    }
                }
            }
        }

        compose.onNodeWithText(scanned).assertIsDisplayed()
        compose.onNodeWithText(keyLabel).assertDoesNotExist()
        compose.onNodeWithText(macLabel).assertDoesNotExist()
        compose.onNodeWithText(confirm).assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText(edit).assertIsDisplayed().performClick()
        compose.onNodeWithText(keyLabel).assertIsDisplayed()
        compose.onNodeWithText(macLabel).assertIsDisplayed()
        compose.onNodeWithText(scanned).assertDoesNotExist()
        compose.onNodeWithText(confirm).assertIsNotEnabled()
        compose.onNodeWithText(scan).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, confirmations)
            assertEquals(1, rescans)
        }
    }
}
