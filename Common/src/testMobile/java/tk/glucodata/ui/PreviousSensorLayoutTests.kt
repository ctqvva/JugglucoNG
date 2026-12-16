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

    @Test fun overlapCutsDoNotManufactureSensorChanges() {
        val end = c.copy(timestamp = 240)
        val middle = ChartRun(ChartLook.MAIN, listOf(b, c))
        val merged = model.series.single().copy(runs = listOf(middle))
        val overlay = merged.copy(isPrimary = false, runs = listOf(
            ChartRun(ChartLook.SECONDARY, listOf(a, b)),
            ChartRun(ChartLook.SECONDARY, listOf(c, end)),
        ))
        val combined = HistoryChartModel(listOf(merged, overlay))
        assertEquals(listOf(a, end), sensorLabels(combined).map { it.point })
        assertEquals(listOf(a), sensorLabels(combined, listOf(id)).map { it.point })
        val uncut = overlay.copy(runs = listOf(ChartRun(ChartLook.SECONDARY, listOf(a, b, c, end))))
        assertEquals(listOf(a, end), sensorLabels(HistoryChartModel(listOf(merged, uncut))).map { it.point })
    }

    @Test fun aSteepStartKeepsItsLabelThroughZoomPanAndThePlotCeiling() {
        val high = a.copy(timestamp = 100, value = 0f)
        val low = b.copy(timestamp = 118, value = 145f)
        val steep = HistoryChartModel(listOf(model.series.single().copy(
            runs = listOf(ChartRun(ChartLook.SECONDARY, listOf(high, low))),
        )))
        val labels = sensorLabels(steep, listOf(id))
        val slots = mutableMapOf<SensorLabelKey, JournalChipSlot>()
        val barrier = JournalChipBox(0f, 0f, 300f, 30f)
        fun place(x: Float, y: Float, zoom: Float): PlacedSensorLabel {
            val item = placeSensorLabels(
                labels, steep, 300f, 200f, { (it - 100) * zoom + x }, { it + y },
                { 80f }, 14f, 4f, slots, listOf(barrier),
            ).single()
            slots[item.key] = item.placement.slot
            return item
        }
        val slot = place(150f, 0f, 1f).placement.slot
        for (frame in -20..20) {
            val placed = place(150f + frame, frame.toFloat(), 1f + frame / 50f)
            assertEquals(slot, placed.placement.slot)
            assertTrue(placed.placement.box.top >= barrier.bottom)
        }
        assertTrue(place(-2f, 10f, 1f).anchor.x < 0f)
        assertTrue(place(302f, 10f, 1f).anchor.x > 300f)
    }

    @Test fun handoffNamesFaceTheirOwnTraceAndFitOnANarrowPlot() {
        val placed = placeSensorLabels(
            sensorLabels(model, listOf("X-123456TEST")), model, 300f, 160f,
            { it.toFloat() }, { it }, { it.length * 16f }, 16f, 4f, emptyMap(), emptyList(),
        )
        val end = placed.single { it.label.point == c }
        val start = placed.single { it.label.point == d }
        assertTrue(end.placement.box.right < end.anchor.x)
        assertTrue(start.placement.box.left > start.anchor.x)
        assertTrue(placed.all { it.placement.box.left >= 0f && it.placement.box.right <= 300f })
        assertTrue(end.label.text.startsWith("P") && end.label.text.endsWith("TEST"))
    }

    @Test fun exportNamesKeepTheDisplaySerialAndRejectPathSeparators() {
        assertEquals("X-123456TEST.csv", sensorCsvName("X-123456TEST"))
        assertEquals("A_B_C.csv", sensorCsvName("A/B:C"))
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
        var exported = ""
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
                            PreviousSensorCard(sensor, visible, true, { visible = it }, { exported = sensorCsvName(it) },
                                { remove = true }, { opened = true }, colors.primary, {})
                            BoxWithConstraints(Modifier.fillMaxWidth().height(160.dp)) {
                                Canvas(Modifier.fillMaxSize()) {
                                    for (run in model.series.single().runs) {
                                        run.points.zipWithNext { x, y ->
                                            drawLine(colors.primary, Offset(x.timestamp.toFloat(), x.value),
                                                Offset(y.timestamp.toFloat(), y.value), 2f)
                                        }
                                    }
                                }
                                val labelPx = with(LocalDensity.current) { 11.sp.toPx() }
                                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                    textSize = labelPx
                                    textAlign = Paint.Align.CENTER
                                    color = colors.onSurfaceVariant.toArgb()
                                }
                                SensorLabelsOverlay(labels, model, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), { it.toFloat() }, { it },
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
        assertEquals("P223456TEST.csv", exported)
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
