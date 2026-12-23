package tk.glucodata.glucosecomplication

import android.graphics.Color
import android.graphics.Typeface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JournalComplicationBitmapTests {
    @Test fun stackedRowsFitNativeAspectAndLeaveBackgroundTransparent() {
        for (rows in listOf(
            listOf("IOB" to "1,2 U", "eIOB" to "0,8 U"),
            listOf("IOB" to "12,5 U", "eIOB" to "—", "COB" to "125,4 g"),
        )) {
            val bitmap = journalComplicationBitmap(rows, Typeface.DEFAULT)
            assertEquals(256, bitmap.width)
            assertEquals(132, bitmap.height)
            val rowHeight = if (rows.size == 3) 44 else 56
            val top = (bitmap.height - rowHeight * rows.size) / 2
            rows.indices.forEach { index ->
                val y = top + rowHeight * index
                fun hasInk(xs: IntRange) = (y until y + rowHeight).any { row ->
                    xs.any { x -> Color.alpha(bitmap.getPixel(x, row)) > 100 }
                }
                assertTrue("metric label should be visible", hasInk(12..102))
                assertTrue("amount should be visible", hasInk(110..244))
                assertFalse("label and amount must not run into each other", hasInk(103..108))
            }
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 0))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(255, 131))
            bitmap.recycle()
        }
    }
}
