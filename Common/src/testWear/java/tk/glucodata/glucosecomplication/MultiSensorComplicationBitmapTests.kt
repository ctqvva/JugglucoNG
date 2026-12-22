package tk.glucodata.glucosecomplication

import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.SensorVisuals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MultiSensorComplicationBitmapTests {
    private val base = 0xffe3e2de.toInt()
    private val firstColor = 0xff60c2ff.toInt()
    private val secondColor = 0xffff7043.toInt()

    private fun row(sensor: String, text: String, value: Float, color: Int) = MultiSensorValue(
        sensor, GlucoseComplicationData.Reading(value, text, true, 1_000L, 0.6f, 0, sensor), color,
    )

    @Test fun circularSlotStacksReadableSensorRowsAndRetainsTheirOrder() {
        val values = listOf(row("one", "5,6", 5.6f, firstColor), row("two", "7,8", 7.8f, secondColor))
        val image = multiSensorBitmap(values, true)
        val primary = image.ink(SensorVisuals.blendArgb(base, firstColor, SensorVisuals.PRIMARY_TEXT_BLEND))
        val peer = image.ink(SensorVisuals.blendArgb(base, secondColor, SensorVisuals.PEER_TEXT_BLEND))
        assertTrue("primary drawn above peer", primary.bottom < peer.top)
        assertTrue("both rows readable", primary.height() > image.height * .15 && peer.height() > image.height * .15)
        assertTrue("the top row must remain within the round slot", primary.top > image.height * .12)
        assertTrue("the bottom row must remain within the round slot", peer.bottom < image.height * .88)
        image.recycle()
    }

    private fun Bitmap.ink(color: Int): Rect = Rect().also { bounds ->
        for (y in 0 until height) for (x in 0 until width) {
            if (getPixel(x, y) == color) bounds.union(x, y, x + 1, y + 1)
        }
        assertFalse("reading ink must be visible", bounds.isEmpty)
    }
}
