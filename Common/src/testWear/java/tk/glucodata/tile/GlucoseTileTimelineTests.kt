package tk.glucodata.tile

import androidx.wear.protolayout.LayoutElementBuilders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tk.glucodata.Notify

class GlucoseTileTimelineTests {
    private val noValue = LayoutElementBuilders.Text.Builder().setText("No value").build()
    private val reading = LayoutElementBuilders.Text.Builder().setText("105").build()

    @Test
    fun freshLayoutExpiresIntoFallbackWithoutAutoRefresh() {
        val time = 600_000L
        val tile = buildGlucoseTile("version", noValue, reading, time)
        val entries = checkNotNull(tile.tileTimeline).timelineEntries
        val expiresAt = time + Notify.glucosetimeout

        assertEquals(0L, tile.freshnessIntervalMillis)
        assertEquals(2, entries.size)
        val fallback = entries.single { it.validity == null }
        val fresh = entries.single { it.validity != null }
        assertEquals("No value", textOf(fallback.layout?.root))
        assertEquals("105", textOf(fresh.layout?.root))
        assertEquals(time, fresh.validity?.startMillis)
        assertEquals(expiresAt, fresh.validity?.endMillis)
    }

    @Test
    fun missingReadingOnlyProvidesFallback() {
        val tile = buildGlucoseTile("version", noValue, reading = null, readingTimeMillis = 0L)
        val fallback = checkNotNull(tile.tileTimeline).timelineEntries.single()
        assertEquals("No value", textOf(fallback.layout?.root))
        assertNull(fallback.validity)
        assertEquals(0L, tile.freshnessIntervalMillis)
    }

    private fun textOf(root: LayoutElementBuilders.LayoutElement?): String? =
        (root as? LayoutElementBuilders.Text)?.text?.value
}
