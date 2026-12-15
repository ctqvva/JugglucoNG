package tk.glucodata.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.ui.util.contrastRatio
import tk.glucodata.ui.util.readableOn

class CustomContainerContrastTests {
    @Test fun naturalPaletteKeepsReadableForeground() {
        val background = Color(0xFF39392E)
        val foreground = Color(0xFFE7E5DA)
        assertEquals(foreground, foreground.readableOn(background, Color.Black))
    }

    @Test fun brightDarkContainerUsesReadableThemeRole() {
        val background = Color(0xFF00A3C2)
        val foreground = Color(0xFFBBF6FF)
        val alternative = Color(0xFF003543)
        assertEquals(alternative, foreground.readableOn(background, alternative))
        assertTrue(contrastRatio(alternative, background) >= 4.5f)
    }

    @Test fun translucentColorIsCheckedAfterComposition() {
        val background = Color(0xFF111111)
        val foreground = Color.White.copy(alpha = 0.2f)
        assertTrue(contrastRatio(foreground, background) < 4.5f)
        assertEquals(Color.White, foreground.readableOn(background, Color.White))
    }

    @Test fun animatedContainerAlwaysHasReadableText() {
        val surface = Color(0xFF07132C)
        val accent = Color(0xFF00D5FE)
        for (i in 0..100) {
            val background = accent.copy(alpha = i / 100f).compositeOver(surface)
            val foreground = Color(0xFFC5E5F1).readableOn(background, Color(0xFF003543))
            assertTrue(contrastRatio(foreground, background) >= 4.5f)
        }
    }
}
