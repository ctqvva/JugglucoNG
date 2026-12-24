package tk.glucodata.drivers.sibionics

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Optional Wear history annotation: the wire row's time was observed for this sensor index. */
internal data class SibionicsSequenceTime(val index: Int, val rawGlucose: Int, val rawTemperature: Int, val rawImpedance: Int) {
    fun valid(): Boolean = index in 0..65535 && rawGlucose in 1..65535 &&
        rawTemperature in 0..65535 && rawImpedance in 0..65535

    fun matchesRawLane(rawMgdl10: Long): Boolean = valid() && rawMgdl10 in 200L..6000L &&
        // Sibionics raw input uses 18; the native compact raw lane reads back at 18.0182.
        (rawMgdl10 == rawGlucose * 18L || rawMgdl10 == (rawGlucose * 18.0182).toLong())
}

internal data class SibionicsPeerTimes(val sessionStartMs: Long, val bySecond: Map<Long, SibionicsSequenceTime>)

/**
 * Timestamp evidence only, not a cursor or algorithm checkpoint. A returning device must
 * still read and process the raw BLE record itself. The sync row and journal establish its
 * index and date; the exact raw source tuple guards against accidental index reuse
 * after a genuine reset (the raw glucose alone can coincide across sessions).
 * Separate from the algorithm's raw-sample journal: peer history never seeds that journal
 * or advances its contiguous replay cursor. The fixed 16-bit index addressing bounds disk
 * use to about 1 MiB per sensor; repeat tail chunks do not grow the file.
 */
internal object SibionicsPeerTimeline {
    private const val MAGIC = 0x53505432 // SPT2
    private const val HEADER_BYTES = 12L
    private const val RECORD_BYTES = 16L
    private const val MAX_INDEX = 65535

    private const val FILE_PREFIX = "peer-timestamps-v2-"
    fun fileFor(context: Context, id: String, sessionStartMs: Long): File =
        File(SibionicsSampleJournal.fileFor(context, id).parentFile, "$FILE_PREFIX$sessionStartMs.bin")

    @Synchronized
    fun clearForSensor(context: Context, id: String) {
        SibionicsSampleJournal.fileFor(context, id).parentFile?.listFiles()?.filter {
            it.isFile && it.name.startsWith("peer-timestamps-v") && it.name.endsWith(".bin")
        }?.forEach { file ->
            if (!file.delete()) runCatching { RandomAccessFile(file, "rw").use { it.setLength(0L); it.fd.sync() } }
        }
    }

    /** Exact identity and session only; a matching short display suffix is insufficient. */
    fun matchingLocalSession(context: Context, serial: String, sessionStartMs: Long): String? {
        val record = SibionicsRegistry.persistedRecords(context).singleOrNull { it.sensorId == serial } ?: return null
        if (SibionicsRegistry.loadProtocolMode(context, record.sensorId) != SibionicsConstants.ProtocolMode.CHINESE) return null
        return record.sensorId.takeIf {
            sessionStartMs > 0L && SibionicsRegistry.loadStartTimeMs(context, it) == sessionStartMs
        }
    }

    /** Only annotate rows that can be tied to a unique, actual journal observation. */
    fun fromJournal(
        sessionStartMs: Long,
        samples: Collection<SibionicsSourceSample>,
        requestedSeconds: Set<Long>,
    ): SibionicsPeerTimes? {
        if (sessionStartMs <= 0L || requestedSeconds.isEmpty()) return null
        val bySecond = HashMap<Long, SibionicsSequenceTime>()
        val ambiguous = HashSet<Long>()
        for (sample in samples) {
            val second = sample.timestampMs / 1000L
            if (second !in requestedSeconds || sample.timestampMs < sessionStartMs ||
                !sample.rawMmol.isFinite() || !sample.temperatureC.isFinite() || !sample.impedance.isFinite()) continue
            val value = SibionicsSequenceTime(sample.index, (sample.rawMmol * 10f).roundToInt(),
                (sample.temperatureC * 10f).roundToInt(), sample.impedance.roundToInt())
            if (!value.valid()) continue
            if (bySecond.putIfAbsent(second, value) != null) ambiguous.add(second)
        }
        ambiguous.forEach(bySecond::remove)
        return bySecond.takeIf { it.isNotEmpty() }?.let { SibionicsPeerTimes(sessionStartMs, it) }
    }

    /** First confirmed timestamp wins; a late overlapping chunk cannot redate an index. */
    @Synchronized
    fun record(file: File, batch: SibionicsPeerTimes, nowMs: Long) {
        val session = batch.sessionStartMs
        if (session <= 0L || session > nowMs || batch.bySecond.isEmpty()) return
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { storage ->
            if (storage.length() >= HEADER_BYTES) {
                if (storage.readInt() != MAGIC) return
                if (storage.readLong() != session) return // never re-purpose a previous session file
            }
            if (storage.length() < HEADER_BYTES) {
                storage.seek(0L)
                storage.writeInt(MAGIC)
                storage.writeLong(session)
            }
            var changed = false
            for ((seconds, sample) in batch.bySecond) {
                if (!sample.valid() || seconds < session / 1000L || seconds > nowMs / 1000L) continue
                val at = offset(sample.index)
                if (storage.length() >= at + RECORD_BYTES) {
                    storage.seek(at)
                    if (storage.readLong() > 0L) continue
                }
                // Write the source tuple first, then the nonzero timestamp which marks this slot present.
                storage.seek(at + 8L)
                storage.writeInt(sample.rawGlucose)
                storage.writeShort(sample.rawTemperature)
                storage.writeShort(sample.rawImpedance)
                storage.seek(at)
                storage.writeLong(seconds)
                changed = true
            }
            if (changed) storage.fd.sync()
        }
    }

    @Synchronized
    fun resolve(file: File, sessionStartMs: Long, entries: List<SibionicsProtocol.ChineseEntry>, nowMs: Long): Map<Int, Long> {
        if (sessionStartMs <= 0L || !file.isFile) return emptyMap()
        RandomAccessFile(file, "r").use { storage ->
            if (storage.length() < HEADER_BYTES || storage.readInt() != MAGIC || storage.readLong() != sessionStartMs) return emptyMap()
            val known = HashMap<Int, Long>()
            for (entry in entries) {
                if (entry.index !in 0..MAX_INDEX) continue
                val at = offset(entry.index)
                if (storage.length() < at + RECORD_BYTES) continue
                storage.seek(at)
                val seconds = storage.readLong()
                val raw = storage.readInt()
                val temperature = storage.readUnsignedShort()
                val impedance = storage.readUnsignedShort()
                if (seconds >= sessionStartMs / 1000L && seconds <= nowMs / 1000L && raw == entry.rawGlucose &&
                    temperature == entry.rawTemperature && impedance == entry.rawImpedance) {
                    known[entry.index] = seconds * 1000L
                }
            }
            return known
        }
    }

    private fun offset(index: Int): Long = HEADER_BYTES + index * RECORD_BYTES

    data class ResolvedChineseTime(val timestampMs: Long, val live: Boolean)

    fun resolveChineseEntry(
        entry: SibionicsProtocol.ChineseEntry,
        packetMs: Long,
        localMs: Long?,
        peerMs: Long?,
        nowMs: Long,
    ): ResolvedChineseTime {
        val observedMs = localMs ?: peerMs
        return ResolvedChineseTime(
            timestampMs = observedMs ?: packetMs,
            // A previously observed, stale index cannot prove acquisition of a new live reading.
            live = entry.isLive && (observedMs == null || nowMs - observedMs in 0L..2 * SibionicsConstants.READING_INTERVAL_MS),
        )
    }

    data class ChinesePacketPlan(
        val sessionSamples: List<SibionicsSessionPolicy.SessionSample>,
        val restartedAtMs: Long?,
        val ordered: List<Pair<SibionicsProtocol.ChineseEntry, ResolvedChineseTime>>,
    ) {
        // The sender has no more backlog even when this last record was already
        // observed and is too old to publish as a new live measurement.
        val reachedHistoryEnd: Boolean get() = ordered.any { (entry, _) -> entry.isLive }
    }

    /**
     * Classify the packet before a restart can clear its evidence. A relative packet
     * time is not independent proof of a restart when the index is a known replay.
     * Prefer an exact local source tuple; peer evidence is eligible only when no
     * local sample conflicts and [peerTimes] already matched the received source tuple.
     * The established live index 0/1 reset rule is kept independently of evidence.
     */
    fun planChineseBatch(
        packetTimes: List<Pair<SibionicsProtocol.ChineseEntry, Long>>,
        localSamples: Map<Int, SibionicsSourceSample>,
        peerTimes: Map<Int, Long>,
        variantId: Int,
        knownStartMs: Long,
        knownCursor: Int,
        lastSeenMs: Long,
        isRehydrating: Boolean,
        nowMs: Long,
    ): ChinesePacketPlan {
        val sessionSamples = packetTimes.map { (entry, packetMs) ->
            val local = localSamples[entry.index]
            val observed = if (local == null) peerTimes[entry.index] else local.takeIf {
                it.variantId == variantId && it.rawMmol == entry.rawMmol &&
                    it.temperatureC == entry.temperatureC && it.impedance == entry.rawImpedance.toFloat()
            }?.timestampMs
            val confirmedIndexReset = SibionicsSessionPolicy.isConfirmedIndexRestart(entry.index, knownCursor, entry.isLive, isRehydrating)
            SibionicsSessionPolicy.SessionSample(entry.index, if (confirmedIndexReset) packetMs else observed ?: packetMs, entry.isLive)
        }
        val restart = SibionicsSessionPolicy.restartedSessionStartMs(sessionSamples, knownStartMs, knownCursor, lastSeenMs, isRehydrating, nowMs)
        val resolved = HashMap<Int, Long>()
        val ordered = packetTimes.map { (entry, packetMs) ->
            // A confirmed new session has no historical identity relationship to
            // the old one; not even a numerically identical raw sample can reuse it.
            val localMs = resolved[entry.index] ?: if (restart == null) localSamples[entry.index]?.timestampMs else null
            val peerMs = if (restart == null) peerTimes[entry.index] else null
            val time = resolveChineseEntry(entry, packetMs, localMs, peerMs, nowMs)
            resolved.putIfAbsent(entry.index, time.timestampMs)
            entry to time
        }
        return ChinesePacketPlan(sessionSamples, restart, ordered)
    }

    /** The optional annotation is last in the v1 envelope. Old receivers ignore it. */
    const val TRAILER = 0x53505432
    private const val ENTRY_BYTES = 10
    private const val TRAILER_HEADER_BYTES = 14
    private const val MAX_CHUNK_ROWS = 360

    fun encode(batch: SibionicsPeerTimes?, triples: LongArray, offset: Int, count: Int): ByteArray {
        if (batch == null || count !in 1..MAX_CHUNK_ROWS) return ByteArray(0)
        val annotated = (0 until count).mapNotNull { row ->
            val at = (offset + row) * 3
            batch.bySecond[triples[at]]?.takeIf { it.matchesRawLane(triples[at + 2]) }?.let { row to it }
        }
        if (annotated.isEmpty()) return ByteArray(0)
        return ByteBuffer.allocate(TRAILER_HEADER_BYTES + annotated.size * ENTRY_BYTES).apply {
            putInt(TRAILER).putLong(batch.sessionStartMs).putShort(annotated.size.toShort())
            annotated.forEach { (row, sample) ->
                putShort(row.toShort()).putShort(sample.index.toShort()).putShort(sample.rawGlucose.toShort())
                    .putShort(sample.rawTemperature.toShort()).putShort(sample.rawImpedance.toShort())
            }
        }.array()
    }

    /** Reject ambiguous, truncated or unbound metadata without affecting ordinary history. */
    fun decode(buf: ByteBuffer, pos: Int, triplesStart: Int, count: Int): SibionicsPeerTimes? {
        if (count !in 1..MAX_CHUNK_ROWS || triplesStart < 0 || triplesStart + count * 16 > pos ||
            pos < 0 || pos + TRAILER_HEADER_BYTES > buf.limit()) return null
        val session = buf.getLong(pos + 4)
        val size = buf.getShort(pos + 12).toInt() and 0xFFFF
        if (session <= 0L || size !in 1..count || pos + TRAILER_HEADER_BYTES + size * ENTRY_BYTES != buf.limit()) return null
        val samples = LinkedHashMap<Long, SibionicsSequenceTime>()
        val indices = HashSet<Int>()
        repeat(size) { i ->
            val at = pos + TRAILER_HEADER_BYTES + i * ENTRY_BYTES
            val row = buf.getShort(at).toInt() and 0xFFFF
            val sample = SibionicsSequenceTime(buf.getShort(at + 2).toInt() and 0xFFFF, buf.getShort(at + 4).toInt() and 0xFFFF,
                buf.getShort(at + 6).toInt() and 0xFFFF, buf.getShort(at + 8).toInt() and 0xFFFF)
            if (row >= count || !indices.add(sample.index)) return null
            val rowAt = triplesStart + row * 16
            val seconds = buf.getLong(rowAt)
            if (seconds < session / 1000L || buf.getInt(rowAt + 8) <= 0 || !sample.matchesRawLane(buf.getInt(rowAt + 12).toLong()) ||
                samples.put(seconds, sample) != null) return null
        }
        return SibionicsPeerTimes(session, samples)
    }
}
