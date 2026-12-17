package tk.glucodata.drivers.ottai

import kotlin.math.abs
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.Log

/**
 * Keeps readings the user deleted (one by one or with Clear history) from coming back.
 *
 * Ottai re-reads its history over BLE and dates every record from the stream anchor, which can
 * have moved since the deleted row was stored. The store's tombstone check compares exact
 * milliseconds, so a re-read record slipped past it and the deletion was undone on the next
 * reconnect; after Clear history the whole sensor history returned. A deleted row is matched to
 * the record it held through the start that dated it ([OttaiDatingJournal]), not by its minute,
 * which after the anchor moves across a minute boundary is the neighbour's.
 */
internal object OttaiDeletedHistory {
    private const val TAG = "OttaiDeletedHistory"

    /**
     * Records in [fromDataNo]..[toDataNo] whose stored row the user deleted. A tombstone maps
     * through a journaled start whose minute grid it sits on, inside the records that start
     * dated; one that two starts could map matches nothing, so a reading the user kept is not
     * hidden for it. A row that was in the future when it was deleted is left out: an older
     * build dated it from a wrong start, so its time names no record. A failed lookup only
     * loses the protection.
     */
    fun deletedDataNos(sensorId: String, journal: OttaiDatingJournal, fromDataNo: Int, toDataNo: Int): Set<Int> {
        val span = journal.spanMs(fromDataNo, toDataNo) ?: return emptySet()
        val deleted = HistoryRepositoryAccess.getDeletedPastHistoryTimestampsForSensorOrNull(sensorId, span.first, span.last)
            ?: return emptySet()
        return deleted.asList().mapNotNullTo(HashSet()) { timestamp ->
            journal.dataNoOf(timestamp)?.takeIf { it in fromDataNo..toDataNo }
        }
    }

    /** History [readings] without the records the user deleted. */
    fun <T> withoutDeleted(sensorId: String, journal: OttaiDatingJournal, readings: List<T>, dataNo: (T) -> Int): List<T> {
        if (readings.isEmpty()) return readings
        val deleted = deletedDataNos(sensorId, journal, readings.minOf(dataNo), readings.maxOf(dataNo))
        if (deleted.isEmpty()) return readings
        val kept = readings.filter { dataNo(it) !in deleted }
        if (kept.size < readings.size) Log.i(TAG, "skipped ${readings.size - kept.size} readings the user deleted")
        return kept
    }
}

/**
 * Which start dated which stored records. A reading is stored at start + dataNo minutes, its
 * arrival standing in when that came first, so sampleMs - dataNo minutes is the start it was
 * dated from, wherever the anchor went since. A stored row maps back to its record through that
 * start, to the second, or not at all. Starts within a second of each other share one entry, so
 * arrival jitter and the anchor's small corrections do not crowd out older sessions.
 */
internal class OttaiDatingJournal private constructor(
    private val epochs: ArrayList<Epoch>,
    private var activationMs: Long,
) {
    private class Epoch(val startMs: Long, var fromDataNo: Int, var toDataNo: Int)

    constructor() : this(ArrayList(), 0L)

    /**
     * An activation was written at [atMs]. Its counter may start over or go on; the first live record
     * stored after it tells ([settleActivation]), and until then every start stays. An earlier
     * activation not settled yet is kept: a counter restarted at either one dates its start after
     * it. True when that changed the journal.
     */
    @Synchronized
    fun noteActivation(atMs: Long): Boolean {
        if (atMs <= 0L || activationMs > 0L || epochs.isEmpty()) return false
        activationMs = atMs
        return true
    }

    /**
     * Record [liveDataNo], stored at [liveSampleMs], is the first live record stored since an
     * activation. Counted from that activation, the counter started over: the earlier starts dated
     * the old activation's records, whose numbers the new ones reuse, so they go. Counted from an
     * earlier start, it went on, and they stay. True when that changed the journal.
     */
    @Synchronized
    fun settleActivation(liveDataNo: Int, liveSampleMs: Long): Boolean {
        if (activationMs <= 0L) return false
        if (liveSampleMs - liveDataNo * MINUTE_MS >= activationMs - ACTIVATION_SLACK_MS) epochs.clear()
        activationMs = 0L
        return true
    }

    /** Note that record [dataNo] was stored at [sampleMs]; true when that changed the journal. */
    @Synchronized
    fun note(dataNo: Int, sampleMs: Long): Boolean {
        if (dataNo < 0 || sampleMs <= 0L) return false
        val startMs = sampleMs - dataNo * MINUTE_MS
        val index = epochs.indexOfFirst { it.startMs == startMs }
            .takeIf { it >= 0 } ?: epochs.indexOfFirst { abs(it.startMs - startMs) <= TOLERANCE_MS }
        val epoch = if (index >= 0) epochs.removeAt(index) else Epoch(startMs, dataNo, dataNo)
        val changed = index < 0 || dataNo !in epoch.fromDataNo..epoch.toDataNo
        epoch.fromDataNo = minOf(epoch.fromDataNo, dataNo)
        epoch.toDataNo = maxOf(epoch.toDataNo, dataNo)
        // The start in use stays last, so eviction takes the one unused longest.
        epochs += epoch
        // shortcut: past MAX_EPOCHS the rows of the oldest start are no longer journaled, so their
        // deletions can come back (or, in phase with a start still journaled, map through it);
        // upgrade to a Room column only if that is seen to happen.
        while (epochs.size > MAX_EPOCHS) epochs.removeAt(0)
        return changed
    }

    /** The record a row stored at [timestampMs] held, or null when no start dated it or two could have. */
    @Synchronized
    fun dataNoOf(timestampMs: Long): Int? {
        var found = -1L
        for (epoch in epochs) {
            val dataNo = Math.floorDiv(timestampMs - epoch.startMs + MINUTE_MS / 2, MINUTE_MS)
            if (dataNo < epoch.fromDataNo || dataNo > epoch.toDataNo) continue
            if (abs(timestampMs - epoch.startMs - dataNo * MINUTE_MS) > TOLERANCE_MS) continue
            if (found >= 0L && found != dataNo) return null
            found = dataNo
        }
        return found.takeIf { it >= 0L }?.toInt()
    }

    /** Earliest to latest time a record in [fromDataNo]..[toDataNo] was stored at, or null when none was. */
    @Synchronized
    fun spanMs(fromDataNo: Int, toDataNo: Int): LongRange? {
        var first = Long.MAX_VALUE
        var last = Long.MIN_VALUE
        for (epoch in epochs) {
            val from = maxOf(fromDataNo, epoch.fromDataNo)
            val to = minOf(toDataNo, epoch.toDataNo)
            if (from > to) continue
            first = minOf(first, epoch.startMs + from * MINUTE_MS - TOLERANCE_MS)
            last = maxOf(last, epoch.startMs + to * MINUTE_MS + TOLERANCE_MS)
        }
        return if (first <= last) first..last else null
    }

    @Synchronized
    fun serialize(): String =
        (listOfNotNull("$ACTIVATION:$activationMs".takeIf { activationMs > 0L }) + epochs.map { "${it.startMs}:${it.fromDataNo}:${it.toDataNo}" })
            .joinToString(";")

    companion object {
        private const val MINUTE_MS = 60_000L
        // Rows keep their time to the millisecond; a second covers a store that keeps seconds.
        private const val TOLERANCE_MS = 1_000L
        internal const val MAX_EPOCHS = 256
        // An activation, written as "A:<ms>" (two fields, so an older build drops it as malformed).
        private const val ACTIVATION = "A"
        // A restarted counter starts at its activation, give or take the lag of the record that
        // anchored it. One that went on had a record journaled, so it started at least warmup (ten
        // minutes) before.
        private const val ACTIVATION_SLACK_MS = 5 * MINUTE_MS

        /** The journal [serialize] wrote; malformed entries are dropped (the activation has two fields). */
        fun parse(raw: String?): OttaiDatingJournal = OttaiDatingJournal(
            raw.orEmpty().split(';').mapNotNullTo(ArrayList()) { entry ->
                val parts = entry.split(':')
                val startMs = parts.getOrNull(0)?.toLongOrNull()
                val from = parts.getOrNull(1)?.toIntOrNull()
                val to = parts.getOrNull(2)?.toIntOrNull()
                if (parts.size != 3 || startMs == null || from == null || to == null || from < 0 || to < from) null
                else Epoch(startMs, from, to)
            }.let { ArrayList(it.takeLast(MAX_EPOCHS)) },
            activationMs = raw.orEmpty().split(';').firstOrNull { it.startsWith("$ACTIVATION:") }?.substringAfter(':')?.toLongOrNull() ?: 0L,
        )
    }
}
