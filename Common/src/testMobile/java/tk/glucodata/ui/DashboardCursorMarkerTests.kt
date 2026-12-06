package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DashboardCursorMarkerTests {
    @Test
    fun keepsTheOriginalCursorRadii() {
        assertEquals(5f, DashboardCursorRadius.value, 0f)
        assertEquals(3.75f, DashboardPeerRunCursorRadius.value, 0f)
        assertEquals(3.5f, DashboardPeerLaneCursorRadius.value, 0f)
    }

    @Test
    fun mainCursorSamplesTheSameGradientInNeutralAndRangeColoredModes() {
        val defaultTone = Color(0xFFD4CEB8)
        val rangeTone = Color(0xFF76BA73)
        val high = Color(0xFFE0A658)
        for (inRange in listOf(defaultTone, rangeTone)) {
            val stops = listOf(0f to high, 0.25f to high, 0.5f to inRange, 1f to inRange)
            assertEquals(inRange, dashboardCursorTraceColor(stops, 0.75f, defaultTone))
            assertEquals(high, dashboardCursorTraceColor(stops, -0.5f, defaultTone))
            assertEquals(lerp(high, inRange, 0.5f), dashboardCursorTraceColor(stops, 0.375f, defaultTone))
        }
        assertEquals(defaultTone, dashboardCursorTraceColor(emptyList(), 0.5f, defaultTone))
    }

    @Test
    fun hybridDiscsHaveCleanCentersAndLeaveThePlotOutsideThemUntouched() {
        for (dark in listOf(false, true)) {
            for (rangeColored in listOf(false, true)) {
                val surface = if (dark) Color(0xFF151B14) else Color(0xFFF9F9FE)
                val band = if (dark) Color(0xFF1E2C20) else Color(0xFFEAFAEC)
                val neutral = if (dark) Color(0xFFCDD1BF) else Color(0xFF585D51)
                val trace = when {
                    dark && rangeColored -> Color(0xFF76BA73)
                    dark -> Color(0xFFD4CEB8)
                    rangeColored -> Color(0xFF467842)
                    else -> Color(0xFF576052)
                }
                val peer = Color(0xFF7861A8).copy(alpha = 0.46f)
                val grid = neutral.copy(alpha = 0.25f)
                val mainCenter = Offset(60.5f, 25.5f)
                val peerCenter = Offset(60.5f, 60.5f)
                val size = Size(120f, 86f)
                val markerRadius = DashboardCursorRadius.value * 2f
                val mainFace = dashboardCursorFace(trace, surface, band.copy(alpha = 0.6f))
                val peerFace = dashboardCursorFace(peer, surface, Color.Transparent)
                val crosshair = neutral.copy(alpha = 0.7f)
                val peerRim = dashboardSecondaryCursorRim(crosshair, surface, Color.Transparent)
                val markers = listOf(
                    DashboardCursorMarker(mainCenter, markerRadius, mainFace, neutral),
                    DashboardCursorMarker(peerCenter, DashboardPeerRunCursorRadius.value * 2f, peerFace, peerRim),
                )

                fun render(showMarkers: Boolean): Bitmap {
                    val bitmap = Bitmap.createBitmap(size.width.toInt(), size.height.toInt(), Bitmap.Config.ARGB_8888)
                    CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), size) {
                        drawRect(surface)
                        drawLine(grid, Offset(0f, mainCenter.y), Offset(size.width, mainCenter.y), strokeWidth = 1f)
                        drawLine(grid, Offset(mainCenter.x, 0f), Offset(mainCenter.x, size.height), strokeWidth = 1f)
                        drawLine(trace, Offset(0f, mainCenter.y), Offset(size.width, mainCenter.y), strokeWidth = 6f)
                        drawLine(peer, Offset(0f, peerCenter.y), Offset(size.width, peerCenter.y), strokeWidth = 4f)
                        drawRect(band.copy(alpha = 0.6f), size = Size(size.width, 47f))
                        drawLine(
                            crosshair, Offset(mainCenter.x, 0f),
                            Offset(mainCenter.x, size.height), strokeWidth = 4f,
                        )
                        if (showMarkers) drawDashboardCursorMarkers(markers, surface)
                    }
                    return bitmap
                }

                val marked = render(showMarkers = true)
                val chart = render(showMarkers = false)
                assertNotEquals("Unmarked foreground covers its background", surface.toArgb(), chart.getPixel(60, 25))
                for (x in 59..61) {
                    for (y in 24..26) {
                        assertEquals("Main center is flat even at grid and trace crossings", surface.toArgb(), marked.getPixel(x, y))
                    }
                }
                assertEquals("Smaller peer also has a flat center", surface.toArgb(), marked.getPixel(60, 60))
                fun assertFaceMatchesTrace(x: Int, y: Int) {
                    val stroke = chart.getPixel(x, y)
                    val face = marked.getPixel(x, y)
                    // The native canvas rounds premultiplied layers, while the
                    // opaque face composites the same layers before painting.
                    for (shift in listOf(0, 8, 16)) {
                        val delta = ((stroke shr shift) and 255) - ((face shr shift) and 255)
                        assertTrue("Marker face matches its own trace at y=$y", kotlin.math.abs(delta) <= 2)
                    }
                }
                assertFaceMatchesTrace(56, 25)
                assertFaceMatchesTrace(57, 60)
                assertNotEquals("Inset ring separates the face from the rim", mainFace.toArgb(), marked.getPixel(54, 25))
                assertEquals("Main uses the neutral rim", neutral.toArgb(), marked.getPixel(51, 25))
                assertEquals("Peer rim matches the crosshair over the bare plot", peerRim.toArgb(), marked.getPixel(53, 60))
                assertEquals("Crosshair cannot brighten the peer rim", peerRim.toArgb(), marked.getPixel(60, 67))
                assertNotEquals("Peer rim is quieter than the main rim", neutral.toArgb(), peerRim.toArgb())
                assertEquals("Main does not extend past its original radius", chart.getPixel(49, 25), marked.getPixel(49, 25))
                assertEquals("Peer does not extend past its original radius", chart.getPixel(52, 60), marked.getPixel(52, 60))
                assertEquals("Trace outside the marker", chart.getPixel(40, 25), marked.getPixel(40, 25))
                assertEquals("Crosshair between markers", chart.getPixel(60, 45), marked.getPixel(60, 45))

                val output = System.getProperty("juggluco.chartQaDir") ?: System.getenv("JUGGLUCO_CHART_QA_DIR")
                if (output != null) {
                    val theme = if (dark) "dark" else "light"
                    val mode = if (rangeColored) "range" else "default"
                    File(output).apply { mkdirs() }.resolve("cursor-$theme-$mode.png").outputStream().use {
                        marked.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
            }
        }
    }

    @Test
    fun renderChartContextWithNeutralAndMulticoloredSeries() {
        val surface = Color(0xFF131310)
        val rim = Color(0xFFC5C5B2)
        val crosshair = rim.copy(alpha = 0.74f)
        val band = Color(0xFF365D37).copy(alpha = 0.16f)
        val grid = Color(0xFF272B24)
        val cursorX = 180.5f
        val size = Size(360f, 238f)
        for (rangeColored in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(size.width.toInt(), size.height.toInt(), Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), size) {
                val traces = if (rangeColored) {
                    listOf(Color(0xFF78BE73), Color(0xFFA982A4), Color(0xFF819277))
                } else {
                    listOf(Color(0xFFCDCEB6), Color(0xFF96998B))
                }
                val centers = if (rangeColored) listOf(68.5f, 122.5f, 186.5f) else listOf(68.5f, 162.5f)
                drawRect(surface)
                for (x in listOf(84f, 274f)) drawLine(grid, Offset(x, 0f), Offset(x, size.height))
                for (y in listOf(50f, 110f, 170f, 230f)) drawLine(grid, Offset(0f, y), Offset(size.width, y))
                traces.forEachIndexed { index, color ->
                    val y = centers[index]
                    val path = Path().apply {
                        moveTo(0f, y + 8f)
                        cubicTo(60f, y + 22f, 74f, y - 10f, 119f, y + 2f)
                        cubicTo(142f, y + 8f, 157f, y + 7f, cursorX, y)
                        cubicTo(221f, y - 13f, 229f, y - 19f, 272f, y - 4f)
                        cubicTo(307f, y + 8f, 334f, y - 14f, 360f, y - 23f)
                    }
                    drawPath(path, color, style = Stroke(width = if (index == 0) 6f else 4f, cap = StrokeCap.Round))
                }
                drawRect(band, topLeft = Offset(0f, 28f), size = Size(size.width, 126f))
                drawLine(crosshair, Offset(cursorX, 0f), Offset(cursorX, size.height), strokeWidth = 3f)
                drawDashboardCursorMarkers(centers.zip(traces).mapIndexed { i, (y, trace) ->
                    val localBand = if (y < 154f) band else Color.Transparent
                    val face = dashboardCursorFace(trace, surface, localBand)
                    val radius = if (rangeColored && i == 1) DashboardPeerRunCursorRadius else DashboardCursorRadius
                    val markerRim = if (i == 0) rim else dashboardSecondaryCursorRim(crosshair, surface, localBand)
                    DashboardCursorMarker(Offset(cursorX, y), radius.toPx(), face, markerRim)
                }, surface)
            }
            for (center in if (rangeColored) listOf(68, 122, 186) else listOf(68, 162)) {
                val rimOffset = if (rangeColored && center == 122) 7 else 9
                val expectedRim = when (center) {
                    68 -> rim
                    122 -> crosshair.compositeOver(band.compositeOver(surface))
                    else -> crosshair.compositeOver(surface)
                }
                assertEquals("Rim follows trace role and local background", expectedRim.toArgb(), bitmap.getPixel(180, center + rimOffset))
                assertEquals("No crosshair leaks into any center", surface.toArgb(), bitmap.getPixel(180, center))
            }
            val output = System.getProperty("juggluco.chartQaDir") ?: System.getenv("JUGGLUCO_CHART_QA_DIR")
            if (output != null) {
                val mode = if (rangeColored) "multicolored" else "neutral"
                File(output).apply { mkdirs() }.resolve("cursor-plot-$mode.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
    }

}
