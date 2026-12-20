package tk.glucodata

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Watch-side store preserving the 0.1 mg/dL precision carried by [WearSync2] chunks.
 *
 * Native poll storage (`ScanData.g` / `RawData.raw`) stores whole integer mg/dL (and 0.1 mmol/L
 * steps for raw), whereas the phone's Room history stores full `Float` mg/dL (for example
 * Medtrum's continuous `signal * 1000.0 / calibrationFactor + intercept`). Discarding fractional
 * mg/dL on Wear ingest introduces up to 0.5–1.0 mg/dL (~0.03–0.055 mmol/L) quantization drift
 * before display-time calibration runs, causing calibrated readings and threshold-crossing alerts
 * on the watch to differ from the phone by 0.1 mmol/L.
 *
 * Entries are bounded, keyed by canonical sensor id and epoch minute, and only refine a native
 * reading when both values agree within the expected native quantization bound — never fabricating
 * readings or overriding a genuinely different local measurement.
 */
object WearSyncedPrecisionStore {
    private const val LOG_ID = "WearSyncedPrecision"
    private const val FILE_NAME = "wear_synced_precision_v1.bin"
    private const val MAGIC = 0x57535031 // "WSP1"
    private const val MINUTE_MS = 60_000L
    // 14-day WearSync2 backfill horizon + 1-day cushion.
    private const val RETENTION_MINUTES = 15L * 24L * 60L
    private const val MAX_SENSORS = 16
    private const val MAX_ENTRIES_PER_SENSOR = 25_000
    private const val PERSIST_DEBOUNCE_MS = 2_000L

    data class Entry(
        val autoMgdl10: Int,
        val rawMgdl10: Int,
    )

    private val lock = Any()
    private val bySensor = LinkedHashMap<String, HashMap<Long, Entry>>()
    @Volatile
    private var restored = false
    private var dirty = false
    private var pendingFlush: ScheduledFuture<*>? = null
    private val persistExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "WearSyncedPrecisionIO").apply { isDaemon = true }
    }
    @Volatile
    internal var writeCountForTests = 0
    @Volatile
    internal var fileOverrideForTests: File? = null

    private fun sensorKey(serial: String): String =
        (runCatching { SensorIdentity.canonicalSensorId(serial) }.getOrNull() ?: serial)
            .trim()
            .lowercase()

    private fun storeFile(): File? = fileOverrideForTests ?: Applic.app?.filesDir?.let { File(it, FILE_NAME) }

    private fun restoreLocked() {
        if (restored) return
        restored = true
        val file = storeFile() ?: return
        if (!file.exists()) return
        runCatching { readFile(file) }
            .onFailure { Log.stack(LOG_ID, "restore", it) }
    }

    internal fun readFile(file: File) {
        val loaded = LinkedHashMap<String, HashMap<Long, Entry>>()
        DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
            if (input.readInt() != MAGIC) return
            val sensorCount = input.readUnsignedShort()
            if (sensorCount > MAX_SENSORS) return
            for (s in 0 until sensorCount) {
                val keyLen = input.readUnsignedShort()
                if (keyLen <= 0 || keyLen > 512) return
                val keyBytes = ByteArray(keyLen)
                input.readFully(keyBytes)
                val key = String(keyBytes, Charsets.UTF_8)
                val entryCount = input.readInt()
                if (entryCount < 0 || entryCount > MAX_ENTRIES_PER_SENSOR) return
                val map = HashMap<Long, Entry>(entryCount)
                for (i in 0 until entryCount) {
                    val minute = input.readLong()
                    val auto10 = input.readInt()
                    val raw10 = input.readInt()
                    val autoValid = auto10 > 0 && GlucoseValuePlausibility.isPlausibleMgdl(auto10 / 10f)
                    val rawValid = raw10 > 0 && GlucoseValuePlausibility.isPlausibleMgdl(raw10 / 10f)
                    if (minute > 0L && (autoValid || rawValid)) {
                        map[minute] = Entry(
                            autoMgdl10 = if (autoValid) auto10 else 0,
                            rawMgdl10 = if (rawValid) raw10 else 0,
                        )
                    }
                }
                if (map.isNotEmpty()) loaded[key] = map
            }
        }
        synchronized(lock) {
            bySensor.clear()
            bySensor.putAll(loaded)
        }
    }

    internal fun writeFile(file: File, snapshot: Map<String, Map<Long, Entry>>) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
            out.writeInt(MAGIC)
            val entries = snapshot.entries
                .filter { it.value.isNotEmpty() }
                .sortedByDescending { it.value.keys.maxOrNull() ?: 0L }
                .take(MAX_SENSORS)
            out.writeShort(entries.size)
            entries.forEach { (key, map) ->
                val keyBytes = key.toByteArray(Charsets.UTF_8)
                out.writeShort(keyBytes.size)
                out.write(keyBytes)
                val bounded = if (map.size <= MAX_ENTRIES_PER_SENSOR) {
                    map.entries.toList()
                } else {
                    map.entries.sortedByDescending { it.key }.take(MAX_ENTRIES_PER_SENSOR)
                }
                out.writeInt(bounded.size)
                bounded.forEach { (minute, entry) ->
                    out.writeLong(minute)
                    out.writeInt(entry.autoMgdl10)
                    out.writeInt(entry.rawMgdl10)
                }
            }
            out.flush()
        }
        if (!tmp.renameTo(file)) {
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                Log.w(LOG_ID, "failed to replace ${file.name}")
            }
        }
    }

    private fun persistSnapshot(snapshot: Map<String, Map<Long, Entry>>) {
        val file = storeFile() ?: return
        runCatching {
            writeFile(file, snapshot)
            writeCountForTests++
        }.onFailure { Log.stack(LOG_ID, "persist", it) }
    }

    private fun scheduleDebouncedFlushLocked() {
        pendingFlush?.cancel(false)
        pendingFlush = persistExecutor.schedule(
            { flushPending() },
            PERSIST_DEBOUNCE_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun flushPending() {
        val snapshotToPersist: Map<String, Map<Long, Entry>>?
        synchronized(lock) {
            pendingFlush = null
            if (!dirty) return
            dirty = false
            snapshotToPersist = snapshotLocked()
        }
        if (snapshotToPersist != null) persistSnapshot(snapshotToPersist)
    }

    private fun snapshotLocked(): Map<String, Map<Long, Entry>> =
        bySensor.mapValues { HashMap(it.value) }

    /**
     * Records synced 0.1 mg/dL samples for [serial]. When [onlyIfMissing] is true (repair or
     * local-owner backfill), existing minute entries are preserved rather than overwritten.
     */
    fun applyChunk(
        serial: String,
        samplesByMinute: Map<Long, Entry>,
        nowMs: Long = System.currentTimeMillis(),
        persistNow: Boolean = true,
        onlyIfMissing: Boolean = false,
    ): Boolean {
        if (serial.isBlank() || samplesByMinute.isEmpty()) return false
        val key = sensorKey(serial)
        val snapshotToPersist: Map<String, Map<Long, Entry>>?
        val changed: Boolean
        synchronized(lock) {
            restoreLocked()
            val map = bySensor.getOrPut(key) { HashMap() }
            var mutated = false
            samplesByMinute.forEach { (minute, rawEntry) ->
                if (minute <= 0L) return@forEach
                val auto10 = rawEntry.autoMgdl10.takeIf { it > 0 && GlucoseValuePlausibility.isPlausibleMgdl(it / 10f) } ?: 0
                val raw10 = rawEntry.rawMgdl10.takeIf { it > 0 && GlucoseValuePlausibility.isPlausibleMgdl(it / 10f) } ?: 0
                if (auto10 == 0 && raw10 == 0) return@forEach
                val existing = map[minute]
                if (onlyIfMissing && existing != null) return@forEach
                val next = Entry(
                    autoMgdl10 = if (auto10 > 0) auto10 else (existing?.autoMgdl10 ?: 0),
                    rawMgdl10 = if (raw10 > 0) raw10 else (existing?.rawMgdl10 ?: 0),
                )
                if (existing != next) {
                    map[minute] = next
                    mutated = true
                }
            }
            if (map.isEmpty()) {
                bySensor.remove(key)
            }
            val cutoffMinute = (nowMs / MINUTE_MS) - RETENTION_MINUTES
            if (cutoffMinute > 0L) {
                val sensorIter = bySensor.entries.iterator()
                while (sensorIter.hasNext()) {
                    val (_, sensorMap) = sensorIter.next()
                    val entryIter = sensorMap.entries.iterator()
                    while (entryIter.hasNext()) {
                        if (entryIter.next().key < cutoffMinute) {
                            entryIter.remove()
                            mutated = true
                        }
                    }
                    if (sensorMap.isEmpty()) {
                        sensorIter.remove()
                        mutated = true
                    }
                }
            }
            if (bySensor.size > MAX_SENSORS) {
                val keep = bySensor.entries
                    .sortedByDescending { it.value.keys.maxOrNull() ?: 0L }
                    .take(MAX_SENSORS)
                    .map { it.key }
                    .toSet()
                if (bySensor.keys.retainAll(keep)) {
                    mutated = true
                }
            }
            changed = mutated
            if (mutated) {
                dirty = true
            }
            snapshotToPersist = if (dirty && persistNow) {
                pendingFlush?.cancel(false)
                pendingFlush = null
                dirty = false
                snapshotLocked()
            } else {
                if (dirty) scheduleDebouncedFlushLocked()
                null
            }
        }
        if (snapshotToPersist != null) persistSnapshot(snapshotToPersist)
        return changed
    }

    fun lookup(serial: String?, timestampMs: Long): Entry? {
        if (serial.isNullOrBlank() || timestampMs <= 0L) return null
        val minute = timestampMs / MINUTE_MS
        val key = sensorKey(serial)
        synchronized(lock) {
            restoreLocked()
            bySensor[key]?.get(minute)?.let { return it }
            for ((storedKey, map) in bySensor) {
                if (storedKey != key && runCatching { SensorIdentity.matches(storedKey, serial) }.getOrDefault(false)) {
                    map[minute]?.let { return it }
                }
            }
            return null
        }
    }

    /**
     * Refines a quantized native mg/dL reading using [syncedMgdl10] (`mg/dL * 10`) only when both
     * values describe the same measurement (within [maxDeltaMgdl]). Never fabricates a missing
     * value or overrides a genuinely different local measurement.
     */
    fun refineMgdl(nativeMgdl: Float, syncedMgdl10: Int, maxDeltaMgdl: Float): Float {
        if (!nativeMgdl.isFinite() || nativeMgdl <= 0f || syncedMgdl10 <= 0) return nativeMgdl
        val synced = syncedMgdl10 / 10f
        if (!GlucoseValuePlausibility.isPlausibleMgdl(synced)) return nativeMgdl
        return if (abs(synced - nativeMgdl) <= maxDeltaMgdl) synced else nativeMgdl
    }

    fun clearSensor(serial: String?) {
        if (serial.isNullOrBlank()) return
        val key = sensorKey(serial)
        val snapshotToPersist: Map<String, Map<Long, Entry>>?
        synchronized(lock) {
            restoreLocked()
            val removed = bySensor.keys.removeAll { storedKey ->
                storedKey == key || runCatching { SensorIdentity.matches(storedKey, serial) }.getOrDefault(false)
            }
            if (removed) {
                pendingFlush?.cancel(false)
                pendingFlush = null
                dirty = false
            }
            snapshotToPersist = if (removed) snapshotLocked() else null
        }
        if (snapshotToPersist != null) persistSnapshot(snapshotToPersist)
    }

    internal fun clearForTests() {
        synchronized(lock) {
            pendingFlush?.cancel(false)
            pendingFlush = null
            dirty = false
            bySensor.clear()
            restored = false
        }
        writeCountForTests = 0
        runCatching { storeFile()?.delete() }
        fileOverrideForTests = null
    }
}
