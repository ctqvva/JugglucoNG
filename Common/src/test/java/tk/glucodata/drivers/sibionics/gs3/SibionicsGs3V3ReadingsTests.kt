package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGs3V3ReadingsTests {

    private val activatedAtMs = 1_000_000L
    private val nowMs = activatedAtMs + 200L * 60_000L

    private fun record(
        index: Int,
        displayGlucoseRaw: Int = 1_000,
        presentCState: Boolean = false,
    ) = SibionicsGs3V3Record(
        index = index,
        temperatureRaw = 0,
        dumpRaw = 0,
        currentRaw = 0,
        displayGlucoseRaw = displayGlucoseRaw,
        algorithmGlucoseRaw = 0,
        trend = 0,
        presentCState = presentCState,
        algorithmCState = 0,
        tstate = 0,
        dstate = 0,
        ceRaw = 0,
        reRaw = 0,
    )

    private fun page(vararg records: SibionicsGs3V3Record) = SibionicsGs3V3Page.Page(
        cmd = SibionicsGs3V3Constants.CMD_DATA_HISTORY,
        startIndex = records.firstOrNull()?.index ?: 0,
        records = records.toList(),
        tail = null,
    )

    private fun batchOf(vararg records: SibionicsGs3V3Record, lastIndex: Int = 0) =
        SibionicsGs3V3Readings.fromPage(page(*records), activatedAtMs, nowMs, lastIndex)

    @Test
    fun skipsRecordsAtOrBelowLastIndex() {
        val batch = batchOf(record(60), record(65), record(70), lastIndex = 65)

        assertEquals(1, batch.timestamps.size)
        assertEquals(activatedAtMs + 70L * 60_000L, batch.timestamps.single())
        assertEquals(70, batch.nextIndex)
    }

    @Test
    fun filtersWarmupNoResultAndOffGridRecords() {
        val batch = batchOf(
            record(0),
            record(30),
            record(60),
            record(65, displayGlucoseRaw = 0xFF01),
            record(66),
            record(70, displayGlucoseRaw = 9),
            record(71),
            record(75, presentCState = true),
        )

        assertEquals(1, batch.timestamps.size)
        assertEquals(activatedAtMs + 60L * 60_000L, batch.timestamps.single())
        assertEquals(60, batch.nextIndex)
    }

    @Test
    fun filtersRecordsInTheFuture() {
        val batch = SibionicsGs3V3Readings.fromPage(
            page(record(60), record(120)),
            activatedAtMs,
            activatedAtMs + 61L * 60_000L,
            0,
        )

        assertEquals(1, batch.timestamps.size)
        assertEquals(activatedAtMs + 60L * 60_000L, batch.timestamps.single())
        assertEquals(60, batch.nextIndex)
    }

    @Test
    fun usesGlobalTimestampsAndTheSameValueInBothArrays() {
        val batch = batchOf(record(120, displayGlucoseRaw = 1_000))

        assertEquals(activatedAtMs + 120L * 60_000L, batch.timestamps.single())
        val expectedMgdl = (1_000 / 10.0 * SibionicsGs3V3Constants.MGDL_PER_MMOLL).toFloat()
        assertEquals(expectedMgdl, batch.valuesMgdl.single(), 0.001f)
        assertEquals(expectedMgdl, batch.rawMgdl.single(), 0.001f)
    }

    @Test
    fun nextIndexTracksHighestForwardedRecordNotLastPageRecord() {
        val batch = batchOf(
            record(60),
            record(70),
            record(75, displayGlucoseRaw = 0xFF01),
            record(76),
        )

        assertEquals(2, batch.timestamps.size)
        assertEquals(activatedAtMs + 60L * 60_000L, batch.timestamps[0])
        assertEquals(activatedAtMs + 70L * 60_000L, batch.timestamps[1])
        assertEquals(70, batch.nextIndex)
    }

    @Test
    fun emptyPageYieldsEmptyBatchWithUnchangedNextIndex() {
        val batch = SibionicsGs3V3Readings.fromPage(page(), activatedAtMs, nowMs, 42)

        assertTrue(batch.timestamps.isEmpty())
        assertTrue(batch.valuesMgdl.isEmpty())
        assertTrue(batch.rawMgdl.isEmpty())
        assertEquals(42, batch.nextIndex)
    }

    @Test
    fun fullyFilteredPageLeavesNextIndexUnchanged() {
        val batch = batchOf(record(30), record(65, displayGlucoseRaw = 0xFF01), lastIndex = 42)

        assertTrue(batch.timestamps.isEmpty())
        assertEquals(42, batch.nextIndex)
    }
}
