package tk.glucodata.ui.util

import android.app.Application
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DisplayDurationFormatTests {
    @Test
    fun singularAndPluralDayAndHourLabels() {
        assertEquals("1 hour", formatDisplayDurationHours(1, false, Locale.US))
        assertEquals("2 hours", formatDisplayDurationHours(2, false, Locale.US))
        assertEquals("1 day", formatDisplayDurationDays(1, Locale.US))
        assertEquals("2 days", formatDisplayDurationDays(2, Locale.US))
        val combined = formatDisplayDurationHours(25, true, Locale.US)
        assertTrue(combined, combined.contains("1 day") && combined.contains("1 hour"))
        assertTrue(combined, !combined.contains("days") && !combined.contains("hours"))
    }

    @Test
    fun preservesCallerSelectedUnitsAtDayBoundary() {
        assertEquals("24 hours", formatDisplayDurationHours(24, false, Locale.US))
        val split = formatDisplayDurationHours(24, true, Locale.US)
        assertTrue(split, split.contains("1 day") && split.contains("0 hours"))
    }

    @Test
    fun explicitLocaleControlsSlavicPluralForms() {
        val ru = Locale.forLanguageTag("ru")
        assertEquals("1 день", formatDisplayDurationDays(1, ru))
        assertEquals("2 дня", formatDisplayDurationDays(2, ru))
        assertEquals("5 дней", formatDisplayDurationDays(5, ru))
        assertEquals("21 час", formatDisplayDurationHours(21, false, ru))
        assertEquals("22 часа", formatDisplayDurationHours(22, false, ru))
        assertEquals("25 часов", formatDisplayDurationHours(25, false, ru))
    }
}
