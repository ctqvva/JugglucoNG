package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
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
    fun mainAndPeerMarkerCutoutsPreserveTheTraceAndCrosshairPixels() {
        for (dark in listOf(false, true)) {
            val surface = if (dark) Color(0xFF12110E) else Color(0xFFF9F9FE)
            val band = if (dark) Color(0xFF171E14) else Color(0xFFEAFAEC)
            val primary = if (dark) Color(0xFFD4CEB8) else Color(0xFF465F8A)
            val peer = Color(0xFF7861A8).copy(alpha = 0.46f)
            val trace = if (dark) Color(0xFFA8BD93) else Color(0xFF547646)
            val crosshair = if (dark) Color(0xFFA8ABB5) else Color(0xFF5C5F68)
            val mainCenter = Offset(60.5f, 25.5f)
            val peerCenter = Offset(60.5f, 60.5f)
            val size = Size(120f, 86f)

            fun render(showMarkers: Boolean): Bitmap {
                val bitmap = Bitmap.createBitmap(size.width.toInt(), size.height.toInt(), Bitmap.Config.ARGB_8888)
                CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), size) {
                    drawRect(band)
                    drawLine(trace, Offset(0f, mainCenter.y), Offset(size.width, mainCenter.y), strokeWidth = 3f)
                    drawLine(peer, Offset(0f, peerCenter.y), Offset(size.width, peerCenter.y), strokeWidth = 3f)
                    drawLine(crosshair.copy(alpha = 0.7f), Offset(mainCenter.x, 0f), Offset(mainCenter.x, size.height))
                    if (showMarkers) {
                        drawDashboardCursorMarker(mainCenter, 10f, primary, surface)
                        drawDashboardCursorMarker(peerCenter, 7.5f, peer, surface)
                    }
                }
                return bitmap
            }

            val chart = render(showMarkers = false)
            val marked = render(showMarkers = true)
            for (row in listOf(25, 60)) {
                assertEquals("Trace in the cutout", chart.getPixel(59, row), marked.getPixel(59, row))
                assertEquals("Crosshair in the cutout", chart.getPixel(60, row), marked.getPixel(60, row))
            }
            assertEquals("Main marker face", primary.toArgb(), marked.getPixel(55, 25))
            assertEquals("Peer marker face", peer.compositeOver(surface).toArgb(), marked.getPixel(56, 60))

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
