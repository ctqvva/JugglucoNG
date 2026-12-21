package tk.glucodata.data.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.calibration.JournalCalibrationSync.MemberHistoryState

/**
 * The native history call answers null for a missing record and for an
 * empty window alike; neither may stop journal calibration for a group
 * whose other members hold valid history, while a failed read still must.
 */
class JournalCalibrationSyncTests {

    private fun resolve(
        names: List<String> = listOf("SENSOR-A"),
        loadHistory: (String) -> LongArray?,
        recordExists: (String) -> Boolean,
    ) = JournalCalibrationSync.resolveNativeHistory(
        names = names,
        isMmol = false,
        loadHistory = loadHistory,
        recordExists = recordExists,
    )

    @Test
    fun `missing record is not a failed read`() {
        val result = resolve(loadHistory = { null }, recordExists = { false })

        assertEquals(MemberHistoryState.MISSING_RECORD, result.state)
        assertTrue(result.lanes.isEmpty())
    }

    @Test
    fun `known record with no readings in the window is genuinely empty`() {
        // A retired native sensor whose readings all predate the lookback:
        // time edits must not defer forever behind its empty window.
        val result = resolve(loadHistory = { null }, recordExists = { true })

        assertEquals(MemberHistoryState.CONFIRMED, result.state)
        assertTrue(result.lanes.isEmpty())
    }

    @Test
    fun `thrown read stays unavailable`() {
        val result = resolve(
            loadHistory = { throw IllegalStateException("native unavailable") },
            recordExists = { false },
        )

        assertEquals(MemberHistoryState.UNAVAILABLE, result.state)
    }

    @Test
    fun `readings under a later alias win over a missing first alias`() {
        val result = resolve(
            names = listOf("MISSING", "SENSOR-A"),
            loadHistory = { name ->
                if (name == "SENSOR-A") longArrayOf(1_700_000_000L, 1000L, 960L) else null
            },
            recordExists = { it == "SENSOR-A" },
        )

        assertEquals(MemberHistoryState.CONFIRMED, result.state)
        assertEquals(1, result.lanes.size)
        assertEquals(100f, result.lanes.single().autoValue)
    }

    @Test
    fun `missing group member does not discard valid history`() {
        // Legacy record with history plus the managed serial calibration
        // grouping adds for a sensor that was never taken over.
        assertFalse(
            JournalCalibrationSync.groupHistoryUnavailable(
                listOf(MemberHistoryState.CONFIRMED, MemberHistoryState.MISSING_RECORD),
            ),
        )
    }

    @Test
    fun `missing record alone still defers pairing`() {
        assertTrue(
            JournalCalibrationSync.groupHistoryUnavailable(
                listOf(MemberHistoryState.MISSING_RECORD),
            ),
        )
    }

    @Test
    fun `failed read blocks the group even beside valid history`() {
        assertTrue(
            JournalCalibrationSync.groupHistoryUnavailable(
                listOf(MemberHistoryState.CONFIRMED, MemberHistoryState.UNAVAILABLE),
            ),
        )
    }

    @Test
    fun `confirmed empty group reconciles`() {
        assertFalse(
            JournalCalibrationSync.groupHistoryUnavailable(
                listOf(MemberHistoryState.CONFIRMED, MemberHistoryState.CONFIRMED),
            ),
        )
    }
}
