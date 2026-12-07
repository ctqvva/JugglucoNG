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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActivityRibbonRenderingTests {
    @Test
    fun movementHasContinuousRoundEdgesAndUnmeasuredWorkoutsKeepATranslucentInterval() {
        val bitmap = Bitmap.createBitmap(360, 140, Bitmap.Config.ARGB_8888)
        val steps = stepRibbonRuns(listOf(
            StepRibbonBucket(60_000L, 120_000L, 22L),
            StepRibbonBucket(120_000L, 180_000L, 120L),
            StepRibbonBucket(180_000L, 240_000L, 35L),
            StepRibbonBucket(300_000L, 360_000L, 12L),
        ))
        val cycling = RibbonExercise(420_000L, 660_000L, "cycling", "Cycling", "Cycling", "4 min")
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
