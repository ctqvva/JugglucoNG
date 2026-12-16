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
import androidx.compose.ui.graphics.Color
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
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviousSensorLayoutTests {
    @get:Rule val compose = createComposeRule()

    private val id = "SIBI:P223456TEST"
    private val year = Calendar.getInstance().get(Calendar.YEAR)
    private val last = Calendar.getInstance().apply {
        clear()
        set(year, Calendar.JANUARY, 3, 15, 17)
    }.timeInMillis
    private val sensor = PreviousSensor(id, listOf(SensorHistorySummary(id, last - 15L * 86_400_000, last, 13086)))
    private val a = ChartPointModel(28, 76f, id)
    private val b = ChartPointModel(90, 85f, id)
    private val c = ChartPointModel(145, 66f, id)
    private val d = ChartPointModel(151, 68f, "X-123456TEST")
    private val e = ChartPointModel(270, 90f, "X-123456TEST")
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

    @Test fun openSensorHasAStartAndNoNowLabel() {
        val labels = sensorLabels(model, listOf("X-123456TEST"))
        assertEquals(listOf(a, c, d), labels.map { it.point })
        assertEquals(listOf("P223456TEST", "P223456TEST", "X-123456TEST"), labels.map { it.text })
        val one = model.series.single().copy(runs = listOf(ChartRun(ChartLook.MAIN, listOf(e))))
        assertTrue(sensorLabels(HistoryChartModel(listOf(one)), listOf("X-123456TEST")).isEmpty())
    }

    @Test fun headerOnlyOffersHistoryWhenAvailable() {
        var opened = false
        val available = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = AppTypography) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(16.dp)) {
                        SensorsHeader(if (available.value) ({ opened = true }) else null)
                    }
                }
            }
        }
        compose.onNodeWithContentDescription("Previous sensors").assertDoesNotExist()
        compose.runOnIdle { available.value = true }
        compose.onNodeWithContentDescription("Previous sensors").assertIsDisplayed().performClick()
        assertTrue(opened)
        capture("header")
    }

    @Test fun normalLight() = draw(false, 1f)
    @Test fun largeDarkRtl() = draw(true, 1.3f)

    @Test @Config(qualifiers = "en-w449dp-h900dp-mdpi")
    fun phoneDark() = draw(true, 1f, phone = true)

    private fun draw(dark: Boolean, font: Float, phone: Boolean = false) {
        var visible = !dark || phone
        var exported = false
        var remove = false
        var opened = false
        val labels = sensorLabels(model, listOf("X-123456TEST")).map {
            it.copy(text = historySensorIdentity(checkNotNull(it.point.sensorId)).name)
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, font),
                LocalLayoutDirection provides if (dark && !phone) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                val colors = if (dark) darkColorScheme() else lightColorScheme()
                MaterialTheme(colorScheme = colors, typography = AppTypography) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(16.dp)) {
                            PreviousSensorCard(sensor, visible, true, { visible = it }, { exported = true },
                                { remove = true }, { opened = true }, colors.primary, {})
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
                                drawSensorLabels(labels, model, size.width, size.height, { it.toFloat() }, { it },
                                    paint, colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithContentDescription("Sibionics").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("P223456TEST").assertIsDisplayed()
        compose.onNodeWithText("Started").assertIsDisplayed()
        compose.onNodeWithText("Duration · 15\u00a0days").assertIsDisplayed()
        compose.onNodeWithText((year - 1).toString(), substring = true).assertIsDisplayed()
        compose.onNodeWithText(year.toString(), substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Show on charts").assertIsDisplayed().performClick()
        assertEquals(dark && !phone, visible)
        compose.onNodeWithText("Export").assertIsDisplayed().performClick()
        assertTrue(exported)
        assertFalse(remove)
        compose.onNodeWithContentDescription("History", substring = true).assertIsDisplayed().performClick()
        assertTrue(opened)
        assertFalse(remove)
        compose.onNodeWithContentDescription("Delete glucose history").assertIsDisplayed().performClick()
        assertTrue(remove)
        capture(if (phone) "phone" else dark.toString())
    }

    private fun capture(variant: String) {
        val output = File("build/outputs/layout-regressions/previous-sensor-$variant.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
