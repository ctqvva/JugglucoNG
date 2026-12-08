package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.data.journal.JournalIntensity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActivityRibbonRenderingTests {
    @Test
    fun unsetActivityHasOnlyAStartDotAndSelectedIntensityHasDistinctTracks() {
        val levels = listOf(null, JournalIntensity.LIGHT, JournalIntensity.MODERATE, JournalIntensity.INTENSE)
        val bitmap = Bitmap.createBitmap(240, 32, Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(240f, 32f)) {
            levels.forEachIndexed { index, level ->
                drawLoggedActivity(2f + index * 60, 54f + index * 60, 16f, 240f, Color.White, level)
            }
        }
        fun alpha(x: Int, y: Int) = android.graphics.Color.alpha(bitmap.getPixel(x, y))
        assertTrue(alpha(2, 16) > 0)
        assertEquals(0, alpha(30, 16))
        assertEquals(listOf(15, 16), (0 until 32).filter { alpha(90, it) > 0 })
        assertEquals(listOf(13, 14, 17, 18), (0 until 32).filter { alpha(150, it) > 0 })
        assertEquals(listOf(11, 12, 15, 16, 19, 20), (0 until 32).filter { alpha(210, it) > 0 })
    }

    @Test
    fun movementHasContinuousRoundEdgesAndUnmeasuredWorkoutsKeepATranslucentInterval() {
        val bitmap = Bitmap.createBitmap(360, 140, Bitmap.Config.ARGB_8888)
        val steps = stepRibbonRuns(listOf(
            StepRibbonBucket(60_000L, 120_000L, 22L),
            StepRibbonBucket(120_000L, 180_000L, 120L),
            StepRibbonBucket(180_000L, 240_000L, 35L),
            StepRibbonBucket(300_000L, 360_000L, 12L),
        ))
        val cycling = 420_000L to 660_000L
        val toX: (Long) -> Float = { it / 2_000f }
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(360f, 140f)) {
            drawActivityRibbon(steps, listOf(cycling), 0L, 720_000L, 360f, 140f, Color.White, toX)
        }
        fun alpha(x: Int, y: Int) = android.graphics.Color.alpha(bitmap.getPixel(x, y))

        assertTrue((32..118).all { x -> alpha(x, 96) > 0 })
        assertTrue(alpha(75, 91) > alpha(45, 91))
        assertEquals(0, alpha(34, 90)) // Round first cap, above the thin part of the trace.
        assertTrue((36 until 88).all { y -> alpha(75, y) == 0 }) // Chip and gap stay clear of measured steps.
        assertEquals(0, alpha(135, 96)) // Missing bucket.
        assertEquals(0, alpha(270, 93)) // Workout has no measured step contour.
        assertTrue(alpha(270, 96) in 1..100)
        assertEquals(0, alpha(206, 96))
    }
}
