package tk.glucodata.ui

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.MinuteTimeFormat
import tk.glucodata.R
import tk.glucodata.data.calibration.CalibrationArchiveNatives
import tk.glucodata.data.calibration.CalibrationArchiveTestApplication
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.ui.theme.AppTypography

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = CalibrationArchiveTestApplication::class,
    shadows = [CalibrationArchiveNatives::class], qualifiers = "en-w449dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviousSensorHistoryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun anOldSensorOpensAtItsOwnLastReadingWithoutGlobalTransferActions() {
        val app = RuntimeEnvironment.getApplication() as Applic
        Applic.app = app
        CalibrationManager.init(app)
        val serial = "SIBI:P223456TEST"
        val points = (0..288).map { i ->
            GlucosePoint(
                value = 6f + kotlin.math.sin(i * 0.1f), rawValue = 5f, time = "",
                timestamp = 1735689600000L + i * 300_000L, sensorSerial = serial,
            )
        }
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                HistoryBrowseScreen(
                    glucoseHistory = points, selectionRevision = -1L, unit = "mmol/L",
                    sensorId = serial, viewMode = 0, graphLow = 2f, graphHigh = 12f,
                    targetLow = 3.9f, targetHigh = 10f, graphSmoothingMinutes = 0,
                    evaluationSmoothingMinutes = 0, graphCollapseMinutes = 0, previewWindowMode = 0,
                    calibrations = emptyList(), title = "SIBI  P223456TEST", onBack = {},
                    showTransferActions = false, previousSensor = true,
                )
            }
        }
        compose.onNodeWithTag(GLUCOSE_CHART_PLOT_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription(app.getString(R.string.export_data)).assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.import_data)).assertDoesNotExist()
        compose.onNodeWithText(MinuteTimeFormat.format(points.last().timestamp)).assertIsDisplayed()
        val output = File("build/outputs/layout-regressions/previous-sensor-history.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
