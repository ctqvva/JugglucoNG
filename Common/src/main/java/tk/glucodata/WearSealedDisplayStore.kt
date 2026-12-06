package tk.glucodata

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Watch-side store for sealed historical display values mirrored from the phone via [WearSync2].
 *
 * The phone freezes displayed historical glucose values once they age past the seal grace window
 * (`ReadingDisplay`), so later calibration edits do not rewrite past history. Wear OS has no Room
 * `reading_display` table; without this store, every calibration edit recomputed the entire watch
 * history from source readings and diverged from the phone.
 *
 * Keyed by canonical sensor id and minute epoch (`timestampMs / 60_000L`), matching the phone's
 * minute-aligned `ReadingDisplay` contract. Values are stored in mg/dL.
 */
object WearSealedDisplayStore {
    private const val LOG_ID = "WearSealedDisplay"
    private const val FILE_NAME = "wear_sealed_display_v1.bin"
    private const val MAGIC = 0x57534431 // "WSD1"
    private const val MINUTE_MS = 60_000L
    // 14-day WearSync2 backfill horizon + 1-day cushion.
    private const val RETENTION_MINUTES = 15L * 24L * 60L
    private const val MAX_SENSORS = 16
    private const val MAX_ENTRIES_PER_SENSOR = 25_000
    private const val PERSIST_DEBOUNCE_MS = 2_000L

    data class Entry(
        val displayMgdl: Float,
        val viewMode: Int,
    )

    private val lock = Any()
    private val restoreLock = Any()
    private val bySensor = LinkedHashMap<String, HashMap<Long, Entry>>()
    @Volatile
    private var restored = false
    private var pendingFlush: ScheduledFuture<*>? = null
    private var flushGeneration = 0L
    private var flushIsImmediate = false
    private val persistExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "WearSealedDisplayIO").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }
    @Volatile
    internal var writeCountForTests = 0
    @Volatile
    internal var fileOverrideForTests: File? = null
    internal var debounceMsForTests: Long? = null
    @Volatile
    internal var beforeWriteForTests: (() -> Unit)? = null

    private fun sensorKey(serial: String): String =
        (runCatching { SensorIdentity.canonicalSensorId(serial) }.getOrNull() ?: serial)
            .trim()
            .lowercase()

    private fun storeFile(): File? = fileOverrideForTests ?: Applic.app?.filesDir?.let { File(it, FILE_NAME) }

    private fun ensureRestored() {
        if (restored) return
        synchronized(restoreLock) {
            if (restored) return
            val file = storeFile()
            if (file != null && file.exists()) {
                runCatching { readFile(file) }
                    .onFailure { Log.stack(LOG_ID, "restore", it) }
            }
            restored = true
        }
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
                    val mgdl10 = input.readInt()
                    val viewMode = input.readByte().toInt()
                    val mgdl = mgdl10 / 10f
                    if (minute > 0L && GlucoseValuePlausibility.isPlausibleMgdl(mgdl)) {
                        map[minute] = Entry(mgdl, viewMode)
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
                    out.writeInt((entry.displayMgdl * 10f).roundToInt())
                    out.writeByte(entry.viewMode)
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
            beforeWriteForTests?.invoke()
            writeFile(file, snapshot)
            writeCountForTests++
        }.onFailure { Log.stack(LOG_ID, "persist", it) }
    }

    private fun scheduleFlushLocked(immediate: Boolean) {
        if (flushIsImmediate) return
        pendingFlush?.cancel(false)
        val generation = ++flushGeneration
        flushIsImmediate = immediate
        val delayMs = if (immediate) 0L else debounceMsForTests ?: PERSIST_DEBOUNCE_MS
        pendingFlush = persistExecutor.schedule(
            { flushPending(generation) },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun flushPending(generation: Long) {
        // Only the writer takes snapshots, in the same order it commits them.
        val snapshot = synchronized(lock) {
            // A cancellation can lose the race with a timer already waiting for lock.
            if (generation != flushGeneration) return
            pendingFlush = null
            flushIsImmediate = false
            bySensor.mapValues { HashMap(it.value) }
        }
        persistSnapshot(snapshot)
    }

    /**
     * Updates sealed entries for [serial] across the minute span `[fromMinute..toMinute]` covered
     * by a received chunk.
     *
     * When [freezeEnabled] is false, all sealed entries for [serial] are cleared immediately so
     * turning off display freezing on the phone un-freezes the watch without waiting for a deep
     * re-serve. When [freezeEnabled] is true, minutes within `[fromMinute..toMinute]` absent from
     * [sealedByMinute] are removed (for example after increasing the seal grace window), while
     * earlier sealed minutes outside the chunk span are preserved.
     * [persistNow] makes the flush eligible immediately on the writer, bypassing the debounce.
     */
    fun applyChunk(
        serial: String,
        fromMinute: Long,
        toMinute: Long,
        freezeEnabled: Boolean,
        sealedByMinute: Map<Long, Entry>,
        nowMs: Long = System.currentTimeMillis(),
        persistNow: Boolean = true,
        coveredMinutes: Set<Long>? = null,
    ): Boolean {
        if (serial.isBlank()) return false
        val key = sensorKey(serial)
        ensureRestored()
        return synchronized(lock) {
            var mutated = false
            if (!freezeEnabled) {
                val removed = bySensor.remove(key)
                if (removed != null && removed.isNotEmpty()) {
                    mutated = true
                }
            } else {
                val map = bySensor.getOrPut(key) { HashMap() }
                if (fromMinute > 0L && toMinute >= fromMinute) {
                    val iter = map.entries.iterator()
                    while (iter.hasNext()) {
                        val (minute, _) = iter.next()
                        val covered = coveredMinutes?.contains(minute) ?: (minute in fromMinute..toMinute)
                        if (covered && minute !in sealedByMinute) {
                            iter.remove()
                            mutated = true
                        }
                    }
                }
                sealedByMinute.forEach { (minute, entry) ->
                    if (minute > 0L && GlucoseValuePlausibility.isPlausibleMgdl(entry.displayMgdl)) {
                        if (map[minute] != entry) {
                            map[minute] = entry
                            mutated = true
                        }
                    }
                }
                if (map.isEmpty()) {
                    bySensor.remove(key)
                }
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
            if (mutated || pendingFlush != null) scheduleFlushLocked(immediate = persistNow)
            mutated
        }
    }

    fun lookup(serial: String?, timestampMs: Long): Entry? {
        if (serial.isNullOrBlank() || timestampMs <= 0L) return null
        val minute = timestampMs / MINUTE_MS
        val key = sensorKey(serial)
        ensureRestored()
        synchronized(lock) {
            bySensor[key]?.get(minute)?.let { return it }
            for ((storedKey, map) in bySensor) {
                if (storedKey != key && runCatching { SensorIdentity.matches(storedKey, serial) }.getOrDefault(false)) {
                    map[minute]?.let { return it }
                }
            }
            return null
        }
    }

    fun clearSensor(serial: String?) {
        if (serial.isNullOrBlank()) return
        val key = sensorKey(serial)
        ensureRestored()
        synchronized(lock) {
            val removed = bySensor.keys.removeAll { storedKey ->
                storedKey == key || runCatching { SensorIdentity.matches(storedKey, serial) }.getOrDefault(false)
            }
            if (removed) scheduleFlushLocked(immediate = true)
        }
    }

    // Waits for ready writes; a delayed debounce still needs to become due.
    internal fun awaitReadyWritesForTests() {
        persistExecutor.submit {}.get(10, TimeUnit.SECONDS)
    }

    internal fun clearForTests(deleteFile: Boolean = true) {
        synchronized(lock) {
            pendingFlush?.cancel(false)
            pendingFlush = null
            flushGeneration++
            flushIsImmediate = false
            bySensor.clear()
            restored = false
        }
        awaitReadyWritesForTests()
        writeCountForTests = 0
        if (deleteFile) runCatching { storeFile()?.delete() }
        fileOverrideForTests = null
        debounceMsForTests = null
        beforeWriteForTests = null
    }
}
