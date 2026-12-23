package tk.glucodata.glucosecomplication

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.WearJournalSync

class JournalComplicationTests {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    private fun insulin(pending: Boolean = false) = WearJournalSync.Entry(
        timestampMs = now - 60 * minute, id = 1L, type = WearJournalSync.TYPE_INSULIN,
        amount = 4f, title = "insulin",
        curveMinutes = intArrayOf(0, 60, 120), curveActivity = floatArrayOf(0f, 1f, 0f),
        pending = pending,
    )

    private fun carbs(minutes: Int? = 120, pending: Boolean = false) = WearJournalSync.Entry(
        timestampMs = now, id = 2L, type = WearJournalSync.TYPE_CARBS,
        amount = 12.5f, title = "carbs", absorptionMinutes = minutes, pending = pending,
    )

    private fun snapshot(vararg entries: WearJournalSync.Entry, servedAt: Long = now, enabled: Boolean = true) =
        WearJournalSync.ComplicationSnapshot(
            WearJournalSync.Journal(enabled = enabled, entries = entries.toList()), servedAt
        )

    @Test fun availableValuesUseSharedDisplayAndExpireAtTheActualServe() {
        val servedAt = now - 2 * minute
        val snapshot = snapshot(insulin(), carbs(), servedAt = servedAt)
        val cob = journalComplicationValue(JournalComplicationMetric.COB, snapshot, now, Locale.GERMANY)!!
        assertEquals("12,5", cob.value)
        assertEquals(servedAt + JOURNAL_COMPLICATION_FRESH_MS, cob.validUntilMillis)
        val iob = journalComplicationValue(JournalComplicationMetric.IOB, snapshot, now, Locale.US)!!
        val eiob = journalComplicationValue(JournalComplicationMetric.EIOB, snapshot, now, Locale.US)!!
        assertNotNull(iob.value)
        assertNotNull(eiob.value)
        assertEquals(cob.validUntilMillis, iob.validUntilMillis)
        assertEquals(cob.validUntilMillis, eiob.validUntilMillis)
        // Re-reading/decaying the value cannot extend its freshness.
        val later = journalComplicationValue(JournalComplicationMetric.COB, snapshot, now + minute, Locale.US)!!
        assertEquals(cob.validUntilMillis, later.validUntilMillis)
        assertNull(journalComplicationValue(JournalComplicationMetric.COB, snapshot, cob.validUntilMillis, Locale.US))
    }

    @Test fun absentDisabledPendingOrStaleSnapshotsNeverLookLikeZero() {
        val snapshots = listOf(
            null,
            snapshot(insulin(), enabled = false),
            snapshot(insulin(pending = true)),
            snapshot(carbs(pending = true)),
            snapshot(insulin(), servedAt = now - JOURNAL_COMPLICATION_FRESH_MS),
            snapshot(insulin(), servedAt = now + minute),
        )
        for (snapshot in snapshots) {
            for (metric in JournalComplicationMetric.entries) {
                assertNull(journalComplicationValue(metric, snapshot, now, Locale.US))
            }
        }
    }

    @Test fun knownZeroIsNotConfusedWithUnknownCarbsOrTruncatedHistory() {
        for (metric in JournalComplicationMetric.entries) {
            assertEquals("0", journalComplicationValue(metric, snapshot(), now, Locale.US)?.value)
        }
        val unknownCarbs = snapshot(insulin(), carbs(minutes = null))
        assertNull(journalComplicationValue(JournalComplicationMetric.COB, unknownCarbs, now, Locale.US))
        assertNotNull(journalComplicationValue(JournalComplicationMetric.IOB, unknownCarbs, now, Locale.US))
        val notes = List(WearJournalSync.SERVED_ENTRY_CAP) { index ->
            WearJournalSync.Entry(now - index * minute, index.toLong(), WearJournalSync.TYPE_NOTE, Float.NaN, "note")
        }
        val truncated = snapshot(*notes.toTypedArray())
        for (metric in JournalComplicationMetric.entries) {
            assertNull(journalComplicationValue(metric, truncated, now, Locale.US))
        }
    }

    @Test fun providerRequestsShareOneFiveMinuteWindow() {
        val throttle = JournalComplicationRequestThrottle()
        assertTrue(throttle.claim(1_000L))
        assertFalse(throttle.claim(1_000L))
        assertFalse(throttle.claim(1_000L + JOURNAL_COMPLICATION_REQUEST_MS - 1))
        assertTrue(throttle.claim(1_000L + JOURNAL_COMPLICATION_REQUEST_MS))
    }
}
