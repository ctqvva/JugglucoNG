package tk.glucodata.tile

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class GlucoseTileFrameTests {
    @Test fun pictureFitsInsideARoundScreen() {
        val density = 2f
        val screenDp = 216
        val size = GlucoseTileFrame.chartSize(screenDp, screenDp, density)
        val diagonalDp = hypot(size.widthPx / density, size.heightPx / density)
        assertTrue("corners must stay on the dial", diagonalDp < screenDp)
    }

    @Test fun usesTheShorterSideOfANonSquareScreen() {
        val wide = GlucoseTileFrame.chartSize(300, 200, 2f)
        assertEquals(GlucoseTileFrame.chartSize(200, 200, 2f), wide)
    }

    @Test fun capsWidthOnVeryDenseScreens() {
        val size = GlucoseTileFrame.chartSize(450, 450, 4f)
        assertEquals(640, size.widthPx)
    }

    @Test fun fallsBackToAStockWatchWhenTheRequestCarriesNoDevice() {
        val size = GlucoseTileFrame.chartSize(0, 0, 0f)
        assertTrue(size.widthPx > 0 && size.heightPx > 0)
        assertEquals(GlucoseTileFrame.chartSize(192, 192, 2f), size)
    }

    @Test fun dpIsPixelsOverDensity() {
        assertEquals(100f, GlucoseTileFrame.dp(200, 2f), 0f)
    }

    @Test fun identicalImagesReuseTheVersion() {
        val png = pixelPng(0xff00ff00.toInt())
        assertEquals(GlucoseTileFrame.version(1_000L, png), GlucoseTileFrame.version(1_000L, png.copyOf()))
    }

    @Test fun aPaletteOnlyChangeInvalidatesResourcesForTheSameReading() {
        val green = pixelPng(0xff00ff00.toInt())
        val orange = pixelPng(0xffff8000.toInt())
        assertNotEquals(GlucoseTileFrame.version(1_000L, green), GlucoseTileFrame.version(1_000L, orange))
    }

    @Test fun readingTimeDistinguishesOtherwiseIdenticalImages() {
        val png = pixelPng(0xff00ff00.toInt())
        assertNotEquals(GlucoseTileFrame.version(1_000L, png), GlucoseTileFrame.version(2_000L, png))
    }

    @Test fun savedResourcesCanIdentifyTheirReadingAfterServiceRecreation() {
        val version = GlucoseTileFrame.version(1_000L, pixelPng(0xff00ff00.toInt()))
        assertEquals(1_000L, GlucoseTileFrame.readingTimeFromVersion(version))
        assertEquals(1_000L, GlucoseTileFrame.readingTimeFromVersion("300x180|5.6|1000|0|mmol|2"))
        assertEquals(0L, GlucoseTileFrame.readingTimeFromVersion(GlucoseTileFrame.version(0L, null)))
        assertNull(GlucoseTileFrame.readingTimeFromVersion("unknown"))
    }

    private fun pixelPng(color: Int): ByteArray {
        val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, color)
        val bytes = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", bytes))
        return bytes.toByteArray()
    }
}
