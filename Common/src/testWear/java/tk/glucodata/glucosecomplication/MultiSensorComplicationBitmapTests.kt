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

    @Test fun bundledHeaderUsesEachLaneAndMeasuredTimeWithoutBorrowingPeerReading() {
        val first = row("one", "5,6", 5.6f, firstColor).copy(expiresAt = 2_000L)
        val second = row("two", "7,8", 7.8f, secondColor).copy(expiresAt = 3_000L)
        val values = listOf(first, second)
        val seen = mutableListOf<String?>()
        val font = android.graphics.Typeface.DEFAULT
        val image = bundledFaceHeaderBitmap(values, font) { reading ->
            seen.add(reading?.sensorId)
            reading?.let { "12:34" }
        }
        assertEquals(listOf("one", "two"), seen)
        assertEquals(390, image.width)
        assertEquals(104, image.height)
        val primary = image.ink(SensorVisuals.blendArgb(base, firstColor, SensorVisuals.PRIMARY_TEXT_BLEND))
        val peer = image.ink(SensorVisuals.blendArgb(base, secondColor, SensorVisuals.PEER_TEXT_BLEND))
        assertTrue(primary.right < image.width / 2)
        assertTrue(peer.left > image.width / 2)
        image.recycle()
        seen.clear()
        val expired = bundledFaceHeaderBitmap(multiSensorAt(values, 2_000L), font) { reading ->
            seen.add(reading?.sensorId)
            reading?.let { "12:34" }
        }
        assertEquals(listOf(null, "two"), seen)
        expired.recycle()
    }

    @Test fun singleBundledHeaderKeepsFullWidthWhitePrimaryAndOneTimestamp() {
        val seen = mutableListOf<String?>()
        val image = bundledFaceHeaderBitmap(listOf(row("one", "248", 248f, firstColor)), android.graphics.Typeface.DEFAULT) { reading ->
            seen.add(reading?.sensorId)
            "12:34"
        }
        assertEquals(listOf("one"), seen)
        val ink = image.ink(0xffffffff.toInt())
        assertTrue(ink.left < image.width / 2)
        assertTrue(ink.right > 300)
        image.recycle()
    }

    private fun Bitmap.ink(color: Int): Rect = Rect().also { bounds ->
        for (y in 0 until height) for (x in 0 until width) {
            if (getPixel(x, y) == color) bounds.union(x, y, x + 1, y + 1)
        }
        assertFalse("reading ink must be visible", bounds.isEmpty)
    }
}
