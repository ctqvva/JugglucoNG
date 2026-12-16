package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.chart.*
import tk.glucodata.data.PreviousSensor
import tk.glucodata.data.SensorHistorySummary
import tk.glucodata.ui.theme.AppTypography
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviousSensorLayoutTests {
    @get:Rule val compose = createComposeRule()

    private val id = "X-000000TEST"
    private val sensor = PreviousSensor(id, listOf(SensorHistorySummary(id, 1735689600000, 1736294400000, 1870)))
    private val a = ChartPointModel(28, 76f, id)
    private val b = ChartPointModel(90, 85f, id)
    private val c = ChartPointModel(145, 66f, id)
    private val d = ChartPointModel(151, 68f, "AB12TEST")
    private val e = ChartPointModel(270, 90f, "AB12TEST")
    private val model = HistoryChartModel(listOf(ChartSeriesModel(id, true, 0, 0, listOf(
        ChartRun(ChartLook.MAIN, listOf(a, b)), ChartRun(ChartLook.SECONDARY, listOf(b, c)),
        ChartRun(ChartLook.MAIN, listOf(d, e)),
    ))))

    @Test fun labelPairsIgnoreStrokeChangesAndDisambiguateSuffixes() {
        val labels = sensorLabels(model)
        assertEquals(listOf(a, c, d, e), labels.map { it.point })
        assertEquals(2, labels.map { it.text }.distinct().size)
    }

    @Test fun aGapStartsAnotherPairEvenWhenTheSensorIsUnchanged() {
        val afterGap = listOf(a.copy(timestamp = 900_000), b.copy(timestamp = 960_000))
        val runs = listOf(ChartRun(ChartLook.MAIN, listOf(a, b)), ChartRun(ChartLook.MAIN, afterGap))
        val chart = HistoryChartModel(listOf(model.series.single().copy(runs = runs)))
        assertEquals(listOf(a, b) + afterGap, sensorLabels(chart).map { it.point })
    }

    @Test fun normalLight() = draw(false, 1f)
    @Test fun largeDarkRtl() = draw(true, 1.3f)

    private fun draw(dark: Boolean, font: Float) {
        var visible = !dark
        var exported = false
        var remove = false
        val labels = sensorLabels(model)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, font),
                LocalLayoutDirection provides if (dark) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                val colors = if (dark) darkColorScheme() else lightColorScheme()
                MaterialTheme(colorScheme = colors, typography = AppTypography) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(16.dp)) {
                            PreviousSensorCard(sensor, visible, true, { visible = it }, { exported = true }, { remove = true })
                            Canvas(Modifier.fillMaxWidth().height(160.dp)) {
                                for (run in model.series.single().runs) {
                                    run.points.zipWithNext { x, y ->
                                        drawLine(colors.primary, Offset(x.timestamp.toFloat(), x.value),
                                            Offset(y.timestamp.toFloat(), y.value), 2f)
                                    }
                                }
                                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                    textSize = 11.sp.toPx()
                                    textAlign = Paint.Align.CENTER
                                    color = colors.onSurfaceVariant.toArgb()
                                }
                                drawSensorLabels(labels, size.width, size.height, { it.toFloat() }, { it },
                                    paint, colors.surfaceContainerHigh, colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Show on charts").assertIsDisplayed().performClick()
        assertEquals(dark, visible)
        compose.onNodeWithText("Export").assertIsDisplayed().performClick()
        assertTrue(exported)
        assertFalse(remove)
        compose.onNodeWithText("Delete glucose history").assertIsDisplayed().performClick()
        assertTrue(remove)
        val output = File("build/outputs/layout-regressions/previous-sensor-$dark.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
