package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
                val markers = listOf(
                    DashboardCursorMarker(mainCenter, 10f, trace),
                    DashboardCursorMarker(peerCenter, 7.5f, peer),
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
                            neutral.copy(alpha = 0.7f), Offset(mainCenter.x, 0f),
                            Offset(mainCenter.x, size.height), strokeWidth = 4f,
                        )
                        if (showMarkers) drawDashboardCursorMarkers(markers, surface, neutral)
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
                assertEquals("Main face matches its trace", trace.toArgb(), marked.getPixel(56, 25))
                assertEquals("Peer keeps its own quieter color", peer.compositeOver(surface).toArgb(), marked.getPixel(57, 60))
                assertNotEquals("An inset ring separates the face from the rim", trace.toArgb(), marked.getPixel(54, 25))
                assertNotEquals("The neutral rim separates the disc from the crosshair", trace.toArgb(), marked.getPixel(51, 25))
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
}
