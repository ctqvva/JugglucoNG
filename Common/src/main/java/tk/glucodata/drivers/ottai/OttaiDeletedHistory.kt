package tk.glucodata.drivers.ottai

import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log

/**
 * Keeps readings the user deleted (one by one or with Clear history) from coming back.
 *
 * Ottai re-reads its history over BLE and dates every record from the stream anchor, which can
 * differ from the deleted row by seconds. The store's tombstone check compares exact
 * milliseconds, so a re-read record slipped past it and the deletion was undone on the next
 * reconnect; after Clear history the whole sensor history returned. Deleted minutes count as
 * covered for the history diff and are dropped before a history batch is stored, by minute,
 * the way the iCan driver does it.
 */
internal object OttaiDeletedHistory {
    private const val TAG = "OttaiDeletedHistory"
    private const val MINUTE_MS = 60_000L

    /**
     * Stored timestamps plus deleted ones in [startMs, endMs], or null when the store could not
     * be asked. A failed deleted-row lookup only loses the protection: it must not stall the
     * backfill, so it counts as no deletions.
     */
    fun storedOrDeletedTimestampsOrNull(sensorId: String, startMs: Long, endMs: Long): LongArray? {
        val stored = HistorySyncAccess.getHistoryTimestampsForSensorOrNull(sensorId, startMs, endMs)
            ?: return null
        return stored + deletedTimestamps(sensorId, startMs, endMs)
    }

    /** [readings] without the ones that fall in a minute the user deleted. */
    fun <T> withoutDeletedMinutes(sensorId: String, readings: List<T>, sampleMs: (T) -> Long): List<T> {
        if (readings.isEmpty()) return readings
        val first = readings.minOf(sampleMs) / MINUTE_MS * MINUTE_MS
        val last = (readings.maxOf(sampleMs) / MINUTE_MS + 1) * MINUTE_MS - 1
        val deleted = deletedTimestamps(sensorId, first, last)
        if (deleted.isEmpty()) return readings
        val minutes = deleted.mapTo(HashSet()) { it / MINUTE_MS }
        val kept = readings.filter { sampleMs(it) / MINUTE_MS !in minutes }
        if (kept.size < readings.size) Log.i(TAG, "skipped ${readings.size - kept.size} readings the user deleted")
        return kept
    }

    private fun deletedTimestamps(sensorId: String, startMs: Long, endMs: Long): LongArray =
        HistoryRepositoryAccess.getDeletedHistoryTimestampsForSensorOrNull(sensorId, startMs, endMs)
            ?: LongArray(0)
}
