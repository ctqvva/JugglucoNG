package tk.glucodata

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bounded persistent store of sub-minute intermediate glucose estimates
 * ([GlucoseReadingSource.SENSOR_ESTIMATE]) for Wear OS.
 *
 * Wear has no Room database and native storage is minute-aligned and
 * authoritative. Keeping intermediate estimates in this separate store lets
 * the watch retain sub-minute readings for its chart, current-reading
 * resolution and phone synchronization without writing estimates into
 * authoritative native slots or leaking them onto older peers.
 *
 * Persistence is asynchronous and coalesced on a dedicated single-thread IO
 * executor so continuous 15-second BLE updates never block GATT callbacks or
 * rewrite flash on every sample.
 */
object WearEstimateHistoryStore {
    private const val TAG = "WearEstimateStore"
    private const val FILE_NAME = "wear_estimate_history_v1.bin"
    private const val MAGIC = 0x57454831 // "WEH1"
    private const val VERSION = 1
    internal const val NEAR_DUPLICATE_WINDOW_MS = 5_000L
    internal const val RETENTION_MS = 24L * 60L * 60L * 1000L
    private const val MAX_ENTRIES_PER_SENSOR = 6_000
    private const val MAX_SENSORS = 4
    private const val PERSIST_COALESCE_MS = 60_000L

    data class Entry(
        val timestampMs: Long,
        val valueMgdl: Float,
        val rawValueMgdl: Float = 0f,
    )

    private val lock = Any()
    private val bySensor = LinkedHashMap<String, TreeMap<Long, Entry>>()
    private var loaded = false
    private var dirty = false
    private var pendingFlush: ScheduledFuture<*>? = null
    private val persistExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "WearEstimateStoreIO").apply { isDaemon = true }
    }

    @Volatile
    internal var writeCountForTests = 0

    @Volatile
    internal var fileOverrideForTests: File? = null

    fun record(
        serial: String,
        timestampMs: Long,
        valueMgdl: Float,
        rawValueMgdl: Float = 0f,
        persistNow: Boolean = false,
    ): Boolean {
        val key = canonicalKey(serial)
        if (key.isEmpty() || timestampMs <= 0L || !GlucoseValuePlausibility.isPlausibleMgdl(valueMgdl)) {
            return false
        }
        val cleanRaw = if (GlucoseValuePlausibility.isPlausibleMgdl(rawValueMgdl)) rawValueMgdl else 0f
        synchronized(lock) {
            ensureLoadedLocked()
            val map = getOrCreateMapLocked(key)
            removeNearLocked(map, timestampMs)
            map[timestampMs] = Entry(timestampMs, valueMgdl, cleanRaw)
            pruneMapLocked(map, maxOf(System.currentTimeMillis(), map.lastKey()))
            trimSensorsLocked()
            dirty = true
            scheduleFlushLocked(immediate = persistNow)
            return true
        }
    }

    fun recordBatch(
        serial: String,
        entries: List<Entry>,
        authoritativeTimestampsMs: LongArray = LongArray(0),
        preserveExistingLocal: Boolean = false,
        persistNow: Boolean = false,
    ): Boolean {
        val key = canonicalKey(serial)
        if (key.isEmpty()) return false
        synchronized(lock) {
            ensureLoadedLocked()
            var changed = false
            val existingKey = findMatchingKeyLocked(key)
            val existingMap = existingKey?.let { bySensor[it] }
            if (existingMap != null && authoritativeTimestampsMs.isNotEmpty()) {
                for (authTs in authoritativeTimestampsMs) {
                    if (removeNearLocked(existingMap, authTs)) changed = true
                }
            }
            val map = if (entries.isNotEmpty()) getOrCreateMapLocked(key) else existingMap
            if (map != null) {
                for (entry in entries) {
                    if (entry.timestampMs <= 0L || !GlucoseValuePlausibility.isPlausibleMgdl(entry.valueMgdl)) {
                        continue
                    }
                    if (isNearAny(entry.timestampMs, authoritativeTimestampsMs)) {
                        continue
                    }
                    val nearKeys = findNearKeysLocked(map, entry.timestampMs)
                    if (preserveExistingLocal && nearKeys.isNotEmpty()) {
                        continue
                    }
                    val cleanRaw = if (GlucoseValuePlausibility.isPlausibleMgdl(entry.rawValueMgdl)) {
                        entry.rawValueMgdl
                    } else {
                        0f
                    }
                    val cleanEntry = Entry(entry.timestampMs, entry.valueMgdl, cleanRaw)
                    if (nearKeys.size == 1 && nearKeys[0] == entry.timestampMs && map[entry.timestampMs] == cleanEntry) {
                        continue
                    }
                    nearKeys.forEach { map.remove(it) }
                    map[entry.timestampMs] = cleanEntry
                    changed = true
                }
                if (map.isNotEmpty()) {
                    if (pruneMapLocked(map, maxOf(System.currentTimeMillis(), map.lastKey()))) {
                        changed = true
                    }
                }
                if (map.isEmpty()) {
                    bySensor.remove(findMatchingKeyLocked(key) ?: key)
                }
            }
            if (trimSensorsLocked()) changed = true
            if (changed) {
                dirty = true
            }
            if (dirty) {
                scheduleFlushLocked(immediate = persistNow)
            }
            return changed
        }
    }

    fun pruneNear(
        serial: String,
        authoritativeTimestampsMs: LongArray,
        persistNow: Boolean = false,
    ): Boolean {
        val key = canonicalKey(serial)
        if (key.isEmpty() || authoritativeTimestampsMs.isEmpty()) return false
        synchronized(lock) {
            ensureLoadedLocked()
            val matchedKey = findMatchingKeyLocked(key) ?: return false
            val map = bySensor[matchedKey] ?: return false
            var changed = false
            for (authTs in authoritativeTimestampsMs) {
                if (removeNearLocked(map, authTs)) changed = true
            }
            if (map.isEmpty()) {
                bySensor.remove(matchedKey)
            }
            if (changed) {
                dirty = true
                scheduleFlushLocked(immediate = persistNow)
            }
            return changed
        }
    }

    fun getSince(serial: String, startTimeMs: Long): List<Entry> {
        val key = canonicalKey(serial)
        if (key.isEmpty()) return emptyList()
        synchronized(lock) {
            ensureLoadedLocked()
            val matchedKey = findMatchingKeyLocked(key) ?: return emptyList()
            val map = bySensor[matchedKey] ?: return emptyList()
            if (map.isEmpty()) return emptyList()
            return ArrayList(map.tailMap(startTimeMs, true).values)
        }
    }

    /** O(1) lookup of the newest stored estimate for [serial]. */
    fun getLatest(serial: String): Entry? {
        val key = canonicalKey(serial)
        if (key.isEmpty()) return null
        synchronized(lock) {
            ensureLoadedLocked()
            val matchedKey = findMatchingKeyLocked(key) ?: return null
            val map = bySensor[matchedKey] ?: return null
            return if (map.isEmpty()) null else map.lastEntry()?.value
        }
    }

    /** Newest stored estimate across tracked sensors when no sensor id is pinned. */
    fun getLatestAny(): Pair<String, Entry>? {
        synchronized(lock) {
            ensureLoadedLocked()
            var bestSensor: String? = null
            var bestEntry: Entry? = null
            bySensor.forEach { (sensorKey, map) ->
                val last = if (map.isEmpty()) null else map.lastEntry()?.value
                val currentBest = bestEntry
                if (last != null && (currentBest == null || last.timestampMs > currentBest.timestampMs)) {
                    bestSensor = sensorKey
                    bestEntry = last
                }
            }
            val sensor = bestSensor
            val entry = bestEntry
            return if (sensor != null && entry != null) sensor to entry else null
        }
    }

    fun clearSensor(serial: String): Boolean {
        val key = canonicalKey(serial)
        if (key.isEmpty()) return false
        synchronized(lock) {
            ensureLoadedLocked()
            val toRemove = bySensor.keys.filter { it == key || SensorIdentity.matches(it, key) }
            if (toRemove.isEmpty()) return false
            toRemove.forEach { bySensor.remove(it) }
            dirty = true
            scheduleFlushLocked(immediate = true)
            return true
        }
    }

    /**
     * Flushes any dirty state onto disk via [persistExecutor] before returning.
     *
     * Used only by background `WearSync2` chunk ingestion before advancing
     * authoritative native history so an OS process kill mid-backfill cannot
     * leave native history ahead of unsaved estimates. Never call from BLE
     * GATT callbacks.
     */
    fun flushBlocking(): Boolean {
        val future = synchronized(lock) {
            pendingFlush?.cancel(false)
            pendingFlush = null
            // Serialize with an in-flight write so its success or restored dirty
            // state is visible before a native history cursor can advance.
            persistExecutor.submit<Boolean> { flushPending() }
        }
        return try {
            future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (e: java.util.concurrent.ExecutionException) {
            Log.w(TAG, "flushBlocking failed: ${e.message}")
            false
        }
    }

    internal fun flushForTests() {
        check(flushBlocking())
    }

    internal fun clearForTests() {
        synchronized(lock) {
            pendingFlush?.cancel(false)
            pendingFlush = null
            dirty = false
            bySensor.clear()
            loaded = false
        }
        writeCountForTests = 0
        storeFile()?.let { runCatching { it.delete() } }
    }

    private fun canonicalKey(serial: String): String =
        (SensorIdentity.canonicalSensorId(serial) ?: serial).trim()

    private fun findMatchingKeyLocked(key: String): String? {
        if (bySensor.containsKey(key)) return key
        return bySensor.keys.firstOrNull { SensorIdentity.matches(it, key) }
    }

    private fun getOrCreateMapLocked(key: String): TreeMap<Long, Entry> {
        val matched = findMatchingKeyLocked(key)
        if (matched != null) {
            return bySensor[matched]!!
        }
        return TreeMap<Long, Entry>().also { bySensor[key] = it }
    }

    private fun findNearKeysLocked(map: TreeMap<Long, Entry>, timestampMs: Long): List<Long> {
        val from = (timestampMs - NEAR_DUPLICATE_WINDOW_MS + 1L).coerceAtLeast(0L)
        val to = timestampMs + NEAR_DUPLICATE_WINDOW_MS - 1L
        if (from > to) return emptyList()
        val sub = map.subMap(from, true, to, true)
        if (sub.isEmpty()) return emptyList()
        return ArrayList(sub.keys)
    }

    private fun removeNearLocked(map: TreeMap<Long, Entry>, timestampMs: Long): Boolean {
        val near = findNearKeysLocked(map, timestampMs)
        if (near.isEmpty()) return false
        near.forEach { map.remove(it) }
        return true
    }

    private fun isNearAny(timestampMs: Long, authoritativeTimestampsMs: LongArray): Boolean {
        for (authTs in authoritativeTimestampsMs) {
            if (abs(authTs - timestampMs) < NEAR_DUPLICATE_WINDOW_MS) return true
        }
        return false
    }

    private fun pruneMapLocked(map: TreeMap<Long, Entry>, referenceMs: Long): Boolean {
        var changed = false
        val cutoff = referenceMs - RETENTION_MS
        while (map.isNotEmpty() && map.firstKey() < cutoff) {
            map.pollFirstEntry()
            changed = true
        }
        while (map.size > MAX_ENTRIES_PER_SENSOR) {
            map.pollFirstEntry()
            changed = true
        }
        return changed
    }

    private fun trimSensorsLocked(): Boolean {
        var changed = false
        while (bySensor.size > MAX_SENSORS) {
            val oldestKey = bySensor.entries
                .minByOrNull { (_, map) -> map.lastKeyOrNull() ?: Long.MIN_VALUE }
                ?.key ?: break
            bySensor.remove(oldestKey)
            changed = true
        }
        return changed
    }

    private fun TreeMap<Long, Entry>.lastKeyOrNull(): Long? = if (isEmpty()) null else lastKey()

    private fun storeFile(): File? {
        fileOverrideForTests?.let { return it }
        val dir = runCatching { Applic.app?.filesDir }.getOrNull() ?: return null
        return File(dir, FILE_NAME)
    }

    /**
     * Schedules an asynchronous disk write off the caller thread.
     *
     * Routine 15-second updates (`immediate = false`) coalesce onto a single
     * fixed-delay timer ([PERSIST_COALESCE_MS]) rather than resetting on every
     * sample, bounding flash writes to at most once per minute without starving
     * persistence. Final sync chunks and sensor removals (`immediate = true`)
     * dispatch immediately on [persistExecutor].
     */
    private fun scheduleFlushLocked(immediate: Boolean) {
        if (immediate) {
            pendingFlush?.cancel(false)
            pendingFlush = persistExecutor.schedule({ flushPending() }, 0L, TimeUnit.MILLISECONDS)
        } else {
            val existing = pendingFlush
            if (existing == null || existing.isDone || existing.isCancelled) {
                pendingFlush = persistExecutor.schedule(
                    { flushPending() },
                    PERSIST_COALESCE_MS,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    private fun flushPending(): Boolean {
        val snapshot = synchronized(lock) {
            pendingFlush = null
            if (!dirty) return true
            dirty = false
            snapshotLocked()
        }
        if (persistSnapshot(snapshot)) return true
        synchronized(lock) {
            // Retry the latest in-memory state, never the older failed snapshot.
            dirty = true
            scheduleFlushLocked(immediate = false)
        }
        return false
    }

    private fun snapshotLocked(): Map<String, List<Entry>> {
        val copy = LinkedHashMap<String, List<Entry>>(bySensor.size)
        bySensor.forEach { (key, map) ->
            if (map.isNotEmpty()) {
                copy[key] = ArrayList(map.values)
            }
        }
        return copy
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val file = storeFile() ?: return
        if (!file.isFile || file.length() < 8L) return
        runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                if (input.readInt() != MAGIC) return
                if (input.readShort().toInt() != VERSION) return
                val sensorCount = input.readUnsignedShort()
                if (sensorCount > MAX_SENSORS) return
                repeat(sensorCount) {
                    val keyLen = input.readUnsignedShort()
                    if (keyLen <= 0 || keyLen > 512) return
                    val keyBytes = ByteArray(keyLen)
                    input.readFully(keyBytes)
                    val key = String(keyBytes, Charsets.UTF_8)
                    val entryCount = input.readInt()
                    if (entryCount < 0 || entryCount > MAX_ENTRIES_PER_SENSOR) return
                    val map = TreeMap<Long, Entry>()
                    repeat(entryCount) {
                        val timestampMs = input.readLong()
                        val value10 = input.readInt()
                        val raw10 = input.readInt()
                        val valueMgdl = value10 / 10f
                        val rawMgdl = if (raw10 > 0) raw10 / 10f else 0f
                        if (timestampMs > 0L && GlucoseValuePlausibility.isPlausibleMgdl(valueMgdl)) {
                            map[timestampMs] = Entry(timestampMs, valueMgdl, rawMgdl)
                        }
                    }
                    if (map.isNotEmpty()) {
                        pruneMapLocked(map, maxOf(System.currentTimeMillis(), map.lastKey()))
                        if (map.isNotEmpty()) bySensor[key] = map
                    }
                }
                trimSensorsLocked()
            }
        }.onFailure {
            Log.w(TAG, "failed reading wear estimate history store: ${it.message}")
            bySensor.clear()
        }
    }

    private fun persistSnapshot(snapshot: Map<String, List<Entry>>): Boolean {
        val file = storeFile() ?: return false
        return runCatching {
            if (snapshot.isEmpty()) {
                check(!file.exists() || file.delete()) { "failed to clear ${file.name}" }
                writeCountForTests++
                return true
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
                out.writeInt(MAGIC)
                out.writeShort(VERSION)
                val sensors = snapshot.entries
                    .filter { it.value.isNotEmpty() }
                    .sortedByDescending { it.value.lastOrNull()?.timestampMs ?: Long.MIN_VALUE }
                    .take(MAX_SENSORS)
                out.writeShort(sensors.size)
                sensors.forEach { (key, entries) ->
                    val keyBytes = key.toByteArray(Charsets.UTF_8)
                    out.writeShort(keyBytes.size)
                    out.write(keyBytes)
                    val bounded = if (entries.size <= MAX_ENTRIES_PER_SENSOR) {
                        entries
                    } else {
                        entries.subList(entries.size - MAX_ENTRIES_PER_SENSOR, entries.size)
                    }
                    out.writeInt(bounded.size)
                    bounded.forEach { entry ->
                        out.writeLong(entry.timestampMs)
                        out.writeInt((entry.valueMgdl * 10f).roundToInt())
                        out.writeInt(
                            if (GlucoseValuePlausibility.isPlausibleMgdl(entry.rawValueMgdl)) {
                                (entry.rawValueMgdl * 10f).roundToInt()
                            } else {
                                0
                            },
                        )
                    }
                }
                out.flush()
            }
            // On Android this replaces the destination atomically. Never delete
            // the last good snapshot to make a second replacement attempt.
            if (!tmp.renameTo(file)) {
                tmp.delete()
                error("failed to replace ${file.name}")
            }
            writeCountForTests++
        }.onFailure {
            Log.w(TAG, "failed saving wear estimate history store: ${it.message}")
        }.isSuccess
    }
}
