package tk.glucodata.ui.util

import android.app.Application
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DisplayDateFormatTests {
    private val utc = TimeZone.getTimeZone("UTC")
    // 2026-07-14 17:30 UTC
    private val instant = Date(1784050200000L)

    @Test
    fun shortDateFollowsRegionalOrder() {
        val us = createDisplayDateFormat("MMMd", null, Locale.US, utc)
        val uk = createDisplayDateFormat("MMMd", null, Locale.UK, utc)
        assertTrue(us.toPattern().indexOf('M') < us.toPattern().indexOf('d'))
        assertTrue(uk.toPattern().indexOf('d') < uk.toPattern().indexOf('M'))
        assertFalse(us.toPattern().contains('y'))
        assertFalse(uk.toPattern().contains('y'))
    }

    @Test
    fun clockFollowsExplicitTwelveOrTwentyFourHourChoice() {
        val twelve = createDisplayDateFormat("", false, Locale.US, utc)
        val twentyFour = createDisplayDateFormat("", true, Locale.US, utc)
        assertTrue(twelve.format(instant).contains("PM"))
        assertTrue(twelve.format(instant).contains("5:30"))
        assertEquals("17:30", twentyFour.format(instant))
    }

    @Test
    fun combinedDateAndTimePreservesLocalDayAndMinute() {
        val format = createDisplayDateFormat("MMMd", true, Locale.UK, TimeZone.getTimeZone("Asia/Tokyo"))
        val text = format.format(instant)
        assertTrue(text, text.contains("15"))
        assertTrue(text, text.contains("02:30"))
        assertTrue(text, text.contains("Jul"))
    }
}
