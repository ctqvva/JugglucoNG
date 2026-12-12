package tk.glucodata.ui

import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import tk.glucodata.ui.util.formatDisplayPercent

class DisplayNumberFormatTests {
    private fun normalizeSpaces(value: String): String =
        value.replace('\u00A0', ' ').replace('\u202F', ' ')

    @Test
    fun regionalEnglishAndPrefixPercentAreNotHardcoded() {
        assertEquals("92.5%", formatDisplayPercent(92.5f, 1, Locale.US))
        assertEquals("92,5 %", normalizeSpaces(formatDisplayPercent(92.5f, 1, Locale.forLanguageTag("en-SE"))))
        assertEquals("%92,5", formatDisplayPercent(92.5f, 1, Locale.forLanguageTag("tr-TR")))
    }

    @Test
    fun keepsRequestedPrecisionAndLegacyHalfUpRounding() {
        assertEquals("0%", formatDisplayPercent(0f, locale = Locale.US))
        assertEquals("100.0%", formatDisplayPercent(100f, 1, Locale.US))
        assertEquals("13%", formatDisplayPercent(12.5f, locale = Locale.US))
        assertEquals("5.6%", formatDisplayPercent(5.6f, 1, Locale.US))
        assertEquals("-6.0%", formatDisplayPercent(-6f, 1, Locale.US))
    }

    @Test
    fun matchesPlatformPatternForSupportedDigitAndSpacingConventions() {
        for (tag in listOf("en-US", "en-SE", "sv-SE", "de-DE", "fr-FR", "ru-RU", "tr-TR", "ar-EG")) {
            val locale = Locale.forLanguageTag(tag)
            for (digits in 0..1) {
                val expected = NumberFormat.getPercentInstance(locale).apply {
                    minimumFractionDigits = digits
                    maximumFractionDigits = digits
                    roundingMode = RoundingMode.HALF_UP
                }.format(0.92)
                assertEquals(tag, expected, formatDisplayPercent(92f, digits, locale))
            }
        }
    }

    @Test
    fun defaultLocaleIsNotCached() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("92%", formatDisplayPercent(92f))
            Locale.setDefault(Locale.forLanguageTag("en-SE"))
            assertEquals("92 %", normalizeSpaces(formatDisplayPercent(92f)))
        } finally {
            Locale.setDefault(original)
        }
    }
}
