package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Paint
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
    fun movementHasContinuousRoundEdgesWhileUnmeasuredWorkoutsKeepOnlyTheirBoundaries() {
        val bitmap = Bitmap.createBitmap(360, 140, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 12f
        }
        val steps = stepRibbonRuns(listOf(
            StepRibbonBucket(60_000L, 120_000L, 22L),
            StepRibbonBucket(120_000L, 180_000L, 120L),
            StepRibbonBucket(180_000L, 240_000L, 35L),
            StepRibbonBucket(300_000L, 360_000L, 12L),
        ))
        val cycling = RibbonExercise(420_000L, 660_000L, "cycling", "Cycling", "Cycling", "4 min")
        val toX: (Long) -> Float = { it / 2_000f }
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(360f, 140f)) {
            drawActivityRibbon(steps, listOf(cycling), 0L, 720_000L, 360f, 140f, Color.White, paint, toX)
        }
        fun alpha(x: Int, y: Int) = android.graphics.Color.alpha(bitmap.getPixel(x, y))

        assertTrue((32..118).all { x -> alpha(x, 64) > 0 })
        assertTrue(alpha(75, 59) > alpha(45, 59))
        assertEquals(0, alpha(34, 58)) // Round first cap, above the thin part of the trace.
        assertEquals(0, alpha(135, 64)) // Missing bucket.
        assertEquals(0, alpha(270, 64)) // Workout without step data.
        assertTrue(alpha(270, 76) > 0)  // Recorded workout interval.
        assertTrue(alpha(210, 74) > 0)  // Start boundary.
        assertEquals(0, alpha(206, 76))
    }
}
