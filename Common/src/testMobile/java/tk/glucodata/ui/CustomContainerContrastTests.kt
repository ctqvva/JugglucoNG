package tk.glucodata.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.ui.util.contrastRatio
import tk.glucodata.ui.util.readableOn
import tk.glucodata.ui.util.semanticReadableOn
import tk.glucodata.ui.util.DashboardMutedContrastFloor
import tk.glucodata.ui.util.keepOverlayReadable

class CustomContainerContrastTests {
    @Test fun naturalPaletteKeepsReadableForeground() {
        val background = Color(0xFF39392E)
        val foreground = Color(0xFFE7E5DA)
        assertEquals(foreground, foreground.readableOn(background, Color.Black))
    }

    @Test fun brightDarkContainerUsesReadableThemeRole() {
        val background = Color(0xFF00A3C2)
        val foreground = Color(0xFFBBF6FF)
        val alternative = Color(0xFF002D39)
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

    @Test fun semanticToneRetainsReadableIdentity() {
        val green = Color(0xFF81C784)
        assertEquals(green, green.semanticReadableOn(Color(0xFF222222)))
    }

    @Test fun paleExpirySurfaceKeepsSensorTextReadable() {
        val background = Color(0xFFE7EECB)
        val green = Color(0xFF4CAF50)
        val adjusted = green.semanticReadableOn(background)
        assertTrue(contrastRatio(adjusted, background) >= 4.5f)
        assertTrue(adjusted.green > adjusted.red && adjusted.green > adjusted.blue)
    }

    @Test fun arbitraryUserSensorColorCanBeReadOnBrightHero() {
        val background = Color(0xFF00D5FE)
        val identity = Color(0xFF00FFFF)
        val adjusted = identity.semanticReadableOn(background, minRatio = 3f)
        assertTrue(contrastRatio(adjusted, background) >= 3f)
    }

    @Test fun lifeWashPreservesReadableTextOnBothSides() {
        val background = Color(0xFFE7EECB)
        val foreground = Color(0xFF535139)
        val tint = Color(0xFF212121).copy(alpha = 0.25f)
        assertTrue(contrastRatio(foreground, background) >= 4.5f)
        val adjusted = tint.keepOverlayReadable(background, foreground)
        assertTrue(contrastRatio(foreground, adjusted.compositeOver(background)) >= 4.5f)
        assertTrue(adjusted.alpha <= tint.alpha)
    }

    @Test fun restrictedNameUsesLifetimeForegroundOnLightExpirySurface() {
        val background = Color(0xFFE7EECB)
        val lifetimeForeground = Color(0xFF535139)
        val fill = Color(0xFF212121).copy(alpha = 0.25f)
            .keepOverlayReadable(background, lifetimeForeground)
        val filledBackground = fill.compositeOver(background)
        val name = Color(0xFFE7E5DA).readableOn(
            background, lifetimeForeground, otherBackground = filledBackground,
        )
        assertEquals(lifetimeForeground, name)
        assertTrue(contrastRatio(name, background) >= 4.5f)
        assertTrue(contrastRatio(name, filledBackground) >= 4.5f)
    }

    @Test fun mutedDashboardGrayIsNotDarkenedToNormalTextTarget() {
        val background = Color(0xFFF1EEE4)
        val gray = Color(0xFF85877A)
        assertTrue(contrastRatio(gray, background) >= DashboardMutedContrastFloor)
        assertTrue(contrastRatio(gray, background) < 4.5f)
        assertEquals(gray, gray.semanticReadableOn(background, minRatio = DashboardMutedContrastFloor))
    }

    @Test fun mutedDashboardTintOnlyRaisesAlphaAsMuchAsNeeded() {
        val background = Color(0xFFF1EEE4)
        val gray = Color(0xFF333333).copy(alpha = 0.2f)
        val adjusted = gray.semanticReadableOn(background, minRatio = DashboardMutedContrastFloor)
        assertTrue(adjusted.alpha > gray.alpha && adjusted.alpha < 1f)
        assertEquals(gray.red, adjusted.red, 0.001f)
        assertTrue(contrastRatio(adjusted, background) >= DashboardMutedContrastFloor)
    }
}
