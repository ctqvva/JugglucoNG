package tk.glucodata.glucosecomplication

import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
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

    @Test fun missingLegacyInsulinCurveCannotBecomeZeroInComplication() {
        val legacy = snapshot(insulin().copy(curveMinutes = IntArray(0), curveActivity = FloatArray(0)))
        val served = legacy.copy(journal = legacy.journal.copy(wireVersion = 2))
        assertNull(journalComplicationValue(JournalComplicationMetric.IOB, served, now, Locale.US))
        assertNull(journalComplicationValue(JournalComplicationMetric.EIOB, served, now, Locale.US))
        assertEquals("0", journalComplicationValue(JournalComplicationMetric.COB, served, now, Locale.US)?.value)
    }

    @Test fun combinedMetricsShareExpiryWhileUnknownRemainsDistinctFromZero() {
        val metrics = JournalComplicationMetric.entries
        val served = snapshot(insulin(), carbs(minutes = null), servedAt = now - minute)
        val combined = journalComplicationValues(metrics, served, now, Locale.US)
        assertEquals(served.servedAtMillis + JOURNAL_COMPLICATION_FRESH_MS, combined.validUntilMillis)
        assertEquals(journalComplicationValue(JournalComplicationMetric.IOB, served, now, Locale.US), combined.values[0])
        assertEquals(journalComplicationValue(JournalComplicationMetric.EIOB, served, now, Locale.US), combined.values[1])
        assertNull(combined.values[2])
        val stale = journalComplicationValues(metrics, served, combined.validUntilMillis!!, Locale.US)
        assertTrue(stale.values.all { it == null })
        assertNull(stale.validUntilMillis)
        val zeros = journalComplicationValues(metrics, snapshot(), now, Locale.US)
        assertEquals(listOf("0", "0", "0"), zeros.values.map { it?.value })
        val pending = journalComplicationValues(metrics, snapshot(insulin(pending = true)), now, Locale.US)
        assertTrue(pending.values.all { it == null })
    }

    @Test fun inactiveCarbsAreOmittedFromSingleAndCombinedRenderings() {
        val metrics = JournalComplicationMetric.entries
        val confirmed = journalComplicationValues(metrics, snapshot(insulin()), now, Locale.US)
        val values = confirmed.values.map { it?.value }
        assertEquals("0", values.last())
        assertEquals(metrics.dropLast(1), visibleJournalComplicationValues(metrics, values).map { it.first })
        assertTrue(visibleJournalComplicationValues(listOf(JournalComplicationMetric.COB), listOf("0")).isEmpty())
        assertEquals(metrics, visibleJournalComplicationValues(metrics, listOf("2", "0", "12,5")).map { it.first })
        assertEquals(metrics, visibleJournalComplicationValues(metrics, listOf("2", "0", null)).map { it.first })
    }

    @Test fun providerRequestsShareOneFiveMinuteWindowOnlyAfterSend() = runBlocking {
        val throttle = JournalComplicationRequestThrottle()
        var elapsed = 1_000L
        assertFalse(throttle.request({ elapsed }) { false })
        // A dropped request did not consume the window.
        assertTrue(throttle.request({ elapsed }) { elapsed += 2_000; true })
        val sent = elapsed
        assertFalse(throttle.request({ sent }) { error("duplicate send") })
        assertFalse(throttle.request({ sent + JOURNAL_COMPLICATION_REQUEST_MS - 1 }) { error("early send") })
        elapsed = sent + JOURNAL_COMPLICATION_REQUEST_MS
        assertTrue(throttle.request({ elapsed }) { true })
    }

    @Test fun concurrentProvidersDoNotDuplicateDiscovery() = runBlocking {
        val throttle = JournalComplicationRequestThrottle()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val first = async {
            throttle.request({ 1_000L }) { started.complete(Unit); finish.await(); true }
        }
        started.await()
        assertFalse(throttle.request({ 1_000L }) { error("duplicate discovery") })
        finish.complete(Unit)
        assertTrue(first.await())
    }
}
