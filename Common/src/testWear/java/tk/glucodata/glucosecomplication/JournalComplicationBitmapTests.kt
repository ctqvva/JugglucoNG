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
            val rowHeight = if (rows.size == 3) 39 else 52
            val top = (bitmap.height - rowHeight * rows.size) / 2
            val labelStarts = mutableListOf<Int>()
            val amountStarts = mutableListOf<Int>()
            rows.indices.forEach { index ->
                val y = top + rowHeight * index
                val labelXs = (0 until bitmap.width).filter { x ->
                    (y until y + rowHeight).any { row -> bitmap.getPixel(x, row) == 0xffb0bec5.toInt() }
                }
                val amountXs = (0 until bitmap.width).filter { x ->
                    (y until y + rowHeight).any { row -> bitmap.getPixel(x, row) == 0xfff5f6f7.toInt() }
                }
                assertTrue("metric label should be visible", labelXs.isNotEmpty())
                assertTrue("amount should be visible", amountXs.isNotEmpty())
                labelStarts.add(labelXs.first())
                if (rows[index].second != "—") amountStarts.add(amountXs.first())
                assertTrue("label and amount must not run into each other", labelXs.last() < amountXs.first())
                if (rows[index].second != "—") assertTrue("label and amount should form a compact group", amountXs.first() - labelXs.last() < 90)
            }
            assertTrue("labels share a consistent start", labelStarts.max() - labelStarts.min() < 12)
            assertTrue("amounts share a consistent start", amountStarts.max() - amountStarts.min() < 12)
            assertEquals("no backing tile", Color.TRANSPARENT, bitmap.getPixel(128, 0))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 0))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(255, 131))
            bitmap.recycle()
        }
    }
}
