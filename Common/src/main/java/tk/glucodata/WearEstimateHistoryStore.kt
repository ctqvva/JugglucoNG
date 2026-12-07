package tk.glucodata

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bounded persistent store of sub-minute intermediate glucose estimates
 * ([GlucoseReadingSource.SENSOR_ESTIMATE]) for Wear OS.
 *
 * Wear has no Room database and native storage is minute-aligned and
 * authoritative. Keeping intermediate estimates in this separate store lets
 * the watch retain sub-minute readings for its own chart and synchronize them
 * to/from the phone without writing estimates into authoritative native slots
 * or leaking them onto older peers.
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

    data class Entry(
        val timestampMs: Long,
        val valueMgdl: Float,
        val rawValueMgdl: Float = 0f,
    )

    private val lock = Any()
    private val bySensor = LinkedHashMap<String, TreeMap<Long, Entry>>()
    private var loaded = false

    @Volatile
    internal var fileOverrideForTests: File? = null

    fun record(
        serial: String,
        timestampMs: Long,
        valueMgdl: Float,
        rawValueMgdl: Float = 0f,
        persistNow: Boolean = true,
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
            if (persistNow) saveLocked()
            return true
        }
    }

    fun recordBatch(
        serial: String,
        entries: List<Entry>,
        authoritativeTimestampsMs: LongArray = LongArray(0),
        preserveExistingLocal: Boolean = false,
        persistNow: Boolean = true,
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
            if (changed && persistNow) saveLocked()
            return changed
        }
    }

    fun pruneNear(
        serial: String,
        authoritativeTimestampsMs: LongArray,
        persistNow: Boolean = true,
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
            if (changed && persistNow) saveLocked()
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

    fun clearSensor(serial: String): Boolean {
        val key = canonicalKey(serial)
        if (key.isEmpty()) return false
        synchronized(lock) {
            ensureLoadedLocked()
            val toRemove = bySensor.keys.filter { it == key || SensorIdentity.matches(it, key) }
            if (toRemove.isEmpty()) return false
            toRemove.forEach { bySensor.remove(it) }
            saveLocked()
            return true
        }
    }

    internal fun clearForTests() {
        synchronized(lock) {
            bySensor.clear()
            loaded = false
            storeFile()?.let { runCatching { it.delete() } }
        }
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

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val file = storeFile() ?: return
        if (!file.isFile || file.length() < 10L) return
        runCatching {
            val bytes = file.readBytes()
            val buf = ByteBuffer.wrap(bytes)
            if (buf.int != MAGIC) return
            if (buf.short.toInt() != VERSION) return
            val sensorCount = buf.short.toInt() and 0xFFFF
            repeat(sensorCount) {
                if (buf.remaining() < 2) return@repeat
                val keyLen = buf.short.toInt() and 0xFFFF
                if (keyLen <= 0 || buf.remaining() < keyLen + 4) return@repeat
                val keyBytes = ByteArray(keyLen)
                buf.get(keyBytes)
                val key = String(keyBytes, Charsets.UTF_8)
                val entryCount = buf.int
                if (entryCount < 0 || buf.remaining() < entryCount.toLong() * 16L) return@repeat
                val map = TreeMap<Long, Entry>()
                repeat(entryCount) {
                    val timestampMs = buf.long
                    val value10 = buf.int
                    val raw10 = buf.int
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
        }.onFailure {
            Log.w(TAG, "failed reading wear estimate history store: ${it.message}")
            bySensor.clear()
        }
    }

    private fun saveLocked() {
        val file = storeFile() ?: return
        runCatching {
            if (bySensor.isEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            var totalBytes = 4 + 2 + 2
            val encodedSensors = ArrayList<Pair<ByteArray, TreeMap<Long, Entry>>>(bySensor.size)
            bySensor.forEach { (key, map) ->
                if (map.isNotEmpty()) {
                    val keyBytes = key.toByteArray(Charsets.UTF_8)
                    encodedSensors.add(keyBytes to map)
                    totalBytes += 2 + keyBytes.size + 4 + map.size * 16
                }
            }
            if (encodedSensors.isEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            val buf = ByteBuffer.allocate(totalBytes)
            buf.putInt(MAGIC)
            buf.putShort(VERSION.toShort())
            buf.putShort(encodedSensors.size.toShort())
            encodedSensors.forEach { (keyBytes, map) ->
                buf.putShort(keyBytes.size.toShort())
                buf.put(keyBytes)
                buf.putInt(map.size)
                map.values.forEach { entry ->
                    buf.putLong(entry.timestampMs)
                    buf.putInt((entry.valueMgdl * 10f).roundToInt())
                    buf.putInt(
                        if (GlucoseValuePlausibility.isPlausibleMgdl(entry.rawValueMgdl)) {
                            (entry.rawValueMgdl * 10f).roundToInt()
                        } else {
                            0
                        },
                    )
                }
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0L)
                raf.write(buf.array())
                raf.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                file.writeBytes(buf.array())
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "failed saving wear estimate history store: ${it.message}")
        }
    }
}
