package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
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
    fun mainAndPeerMarkerCutoutsRevealTheGridThroughTheTraceAndCrosshair() {
        for (dark in listOf(false, true)) {
            val surface = if (dark) Color(0xFF12110E) else Color(0xFFF9F9FE)
            val band = if (dark) Color(0xFF171E14) else Color(0xFFEAFAEC)
            val primary = if (dark) Color(0xFFD4CEB8) else Color(0xFF465F8A)
            val peer = Color(0xFF7861A8).copy(alpha = 0.46f)
            val trace = if (dark) Color(0xFFA8BD93) else Color(0xFF547646)
            val crosshair = if (dark) Color(0xFFA8ABB5) else Color(0xFF5C5F68)
            val grid = crosshair.copy(alpha = 0.25f)
            val mainCenter = Offset(60.5f, 25.5f)
            val peerCenter = Offset(60.5f, 60.5f)
            val size = Size(120f, 86f)
            val markers = listOf(
                DashboardCursorMarker(mainCenter, 10f, primary),
                DashboardCursorMarker(peerCenter, 7.5f, peer),
            )
            val cutouts = Path()

            fun render(showMarkers: Boolean, showForeground: Boolean = true): Bitmap {
                val bitmap = Bitmap.createBitmap(size.width.toInt(), size.height.toInt(), Bitmap.Config.ARGB_8888)
                CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), size) {
                    drawRect(surface)
                    drawLine(grid, Offset(0f, mainCenter.y), Offset(size.width, mainCenter.y), strokeWidth = 1f)
                    drawLine(grid, Offset(mainCenter.x, 0f), Offset(mainCenter.x, size.height), strokeWidth = 1f)
                    fun drawBand() {
                        drawRect(band.copy(alpha = 0.6f), size = Size(size.width, 47f))
                    }
                    drawDashboardPlotWithCursorMarkers(
                        if (showMarkers) markers else emptyList(), cutouts, surface,
                        drawTargetBand = { drawBand() },
                    ) {
                        if (showForeground) {
                            drawLine(trace, Offset(0f, mainCenter.y), Offset(size.width, mainCenter.y), strokeWidth = 6f)
                            drawLine(peer, Offset(0f, peerCenter.y), Offset(size.width, peerCenter.y), strokeWidth = 4f)
                        }
                        drawBand()
                        if (showForeground) {
                            drawLine(
                                crosshair.copy(alpha = 0.7f), Offset(mainCenter.x, 0f),
                                Offset(mainCenter.x, size.height), strokeWidth = 4f,
                            )
                        }
                    }
                }
                return bitmap
            }

            val marked = render(showMarkers = true)
            val chart = render(showMarkers = false)
            val backdrop = render(showMarkers = false, showForeground = false)
            val gridInBand = backdrop.getPixel(59, 25)
            val gridOutsideBand = backdrop.getPixel(60, 60)
            assertNotEquals("Horizontal grid over the target band", backdrop.getPixel(59, 19), gridInBand)
            assertNotEquals("Vertical grid outside the target band", surface.toArgb(), gridOutsideBand)
            assertNotEquals("Trace and crosshair cover the horizontal grid", gridInBand, chart.getPixel(59, 25))
            assertNotEquals("Trace and crosshair cover the vertical grid", gridOutsideBand, chart.getPixel(60, 60))
            assertEquals("Main cutout preserves the grid and band", gridInBand, marked.getPixel(59, 25))
            assertEquals("Main cutout reveals the grid intersection", backdrop.getPixel(60, 25), marked.getPixel(60, 25))
            assertEquals("Peer cutout preserves the grid outside the band", gridOutsideBand, marked.getPixel(60, 60))
            assertEquals("Main marker face", primary.toArgb(), marked.getPixel(55, 25))
            assertEquals("Peer marker face", peer.compositeOver(surface).toArgb(), marked.getPixel(56, 60))
            assertEquals("Trace outside the marker", chart.getPixel(40, 25), marked.getPixel(40, 25))
            assertEquals("Crosshair between markers", chart.getPixel(60, 45), marked.getPixel(60, 45))

            // Optional PNGs for local visual checks use the same output directory as other chart tests.
            val output = System.getProperty("juggluco.chartQaDir") ?: System.getenv("JUGGLUCO_CHART_QA_DIR")
            if (output != null) {
                val theme = if (dark) "dark" else "light"
                File(output).apply { mkdirs() }.resolve("cursor-cutout-$theme.png").outputStream().use {
                    marked.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
    }
}
