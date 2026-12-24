package tk.glucodata.drivers.sibionics

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.TreeMap
import java.util.zip.CRC32

internal data class SibionicsSourceSample(
    val index: Int,
    val timestampMs: Long,
    val rawMmol: Float,
    val temperatureC: Float,
    val impedance: Float,
    val variantId: Int,
)

/**
 * Durable source data for deterministic local algorithm rebuilds.
 *
 * Room/native history only retains the rendered glucose value. Replaying the
 * Sibionics model also needs the original current, temperature, impedance and
 * sensor index, so those immutable inputs are kept in a small append-only file.
 */
internal class SibionicsSampleJournal(
    private val file: File,
) {
    private val samples = TreeMap<Int, SibionicsSourceSample>()
    // Lazily indexed on the first Wear sync; live tail lookup is O(requested rows),
    // not a scan of the full multi-week journal on every reading.
    private var indexBySecond: HashMap<Long, Int>? = null
    private var loaded = false
    private var recordCount = 0

    @Synchronized
    fun append(sample: SibionicsSourceSample): Boolean = appendAll(listOf(sample)) > 0

    @Synchronized
    fun appendAll(incoming: Collection<SibionicsSourceSample>): Int {
        ensureLoaded()
        val changed = incoming.mapNotNull { sample ->
            if (!isValid(sample)) return@mapNotNull null
            val previous = samples[sample.index]
            val normalized = if (previous == null) sample else sample.copy(timestampMs = previous.timestampMs)
            normalized.takeIf { it != previous }
        }
        if (changed.isEmpty()) return 0

        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { stream ->
            DataOutputStream(BufferedOutputStream(stream)).use { output ->
                changed.forEach { writeRecord(output, it) }
                output.flush()
                stream.fd.sync()
            }
        }
        changed.forEach { sample ->
            val previous = samples.put(sample.index, sample)
            if (previous == null) indexBySecond?.let { indexSecond(it, sample) }
            // Source revisions normally keep their first timestamp. If a batch
            // contains conflicting copies of a new index, rebuild the lookup.
            else if (previous.timestampMs != sample.timestampMs) indexBySecond = null
        }
        recordCount += changed.size
        if (recordCount > samples.size * 2 + COMPACT_SLACK_RECORDS) compact()
        return changed.size
    }

    @Synchronized
    fun timestampFor(index: Int): Long? = sampleFor(index)?.timestampMs

    @Synchronized
    fun sampleFor(index: Int): SibionicsSourceSample? {
        ensureLoaded()
        return samples[index]
    }

    @Synchronized
    fun samplesAtSeconds(seconds: Set<Long>, variantId: Int): List<SibionicsSourceSample> {
        ensureLoaded()
        val index = indexBySecond ?: HashMap<Long, Int>(samples.size).also { lookup ->
            samples.values.forEach { indexSecond(lookup, it) }
            indexBySecond = lookup
        }
        return seconds.mapNotNull { second -> index[second]?.let(samples::get)?.takeIf { it.variantId == variantId } }
    }

    private fun indexSecond(lookup: MutableMap<Long, Int>, sample: SibionicsSourceSample) {
        val second = sample.timestampMs / 1000L
        // The only safe row-to-index annotation is a unique source observation.
        if (lookup.putIfAbsent(second, sample.index) != null) lookup[second] = -1
    }

    @Synchronized
    fun snapshot(): List<SibionicsSourceSample> {
        ensureLoaded()
        return samples.values.toList()
    }

    @Synchronized
    fun hasContiguousBeginning(): Boolean {
        ensureLoaded()
        if (samples.isEmpty()) return false
        val indices = samples.keys.iterator()
        var expected = indices.next()
        if (expected !in 0..1) return false
        while (indices.hasNext()) {
            val index = indices.next()
            if (index != expected + 1) return false
            expected = index
        }
        return true
    }

    /**
     * First index in `[from, untilExclusive)` the journal does not hold, or null
     * when that whole range is present. A backfill asks the sensor for this page
     * next; it is cheap enough to re-evaluate after every batch.
     */
    @Synchronized
    fun firstMissingIndex(from: Int, untilExclusive: Int): Int? {
        ensureLoaded()
        var index = from.coerceAtLeast(1)
        while (index < untilExclusive) {
            if (!samples.containsKey(index)) return index
            index++
        }
        return null
    }

    @Synchronized
    fun clear() {
        samples.clear()
        indexBySecond = null
        recordCount = 0
        loaded = true
        if (file.exists() && !file.delete()) {
            FileOutputStream(file, false).use { it.fd.sync() }
        }
        File(file.parentFile, "${file.name}.tmp").delete()
    }

    // Inspect the append log before normal recovery folds revisions by index.
    // Read only the original file extent, even if a writer appends during export.
    fun exportSnapshot(): List<SibionicsSourceSample>? {
        val records = TreeMap<Int, SibionicsSourceSample>()
        FileInputStream(file).use { stream ->
            val count = stream.channel.size() / RECORD_SIZE
            if (count > Int.MAX_VALUE) return null
            val input = DataInputStream(BufferedInputStream(stream))
            repeat(count.toInt()) {
                val record = readRecord(input) ?: return null
                if (!isValid(record)) return null
                val previous = records.put(record.index, record)
                if (previous != null && previous != record) return null
            }
        }
        return records.values.toList()
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return

        DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
            while (true) {
                val record = try {
                    readRecord(input)
                } catch (_: EOFException) {
                    break
                }
                if (record == null) break
                recordCount++
                if (isValid(record)) samples[record.index] = record
            }
        }
        val validLength = recordCount.toLong() * RECORD_SIZE
        if (file.length() != validLength) {
            RandomAccessFile(file, "rw").use { it.setLength(validLength) }
        }
        if (recordCount > samples.size * 2 + COMPACT_SLACK_RECORDS) compact()
    }

    private fun compact() {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary, false).use { stream ->
            DataOutputStream(BufferedOutputStream(stream)).use { output ->
                samples.values.forEach { writeRecord(output, it) }
                output.flush()
                stream.fd.sync()
            }
        }
        if (temporary.renameTo(file)) {
            recordCount = samples.size
        } else {
            temporary.delete()
        }
    }

    private fun readRecord(input: DataInputStream): SibionicsSourceSample? {
        val payload = ByteArray(PAYLOAD_SIZE)
        input.readFully(payload)
        val storedCrc = input.readInt()
        val computedCrc = CRC32().apply { update(payload) }.value.toInt()
        if (storedCrc != computedCrc) return null

        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        if (buffer.int != MAGIC || buffer.int != VERSION) return null
        return SibionicsSourceSample(
            index = buffer.int,
            timestampMs = buffer.long,
            rawMmol = buffer.float,
            temperatureC = buffer.float,
            impedance = buffer.float,
            variantId = buffer.int,
        )
    }

    private fun writeRecord(output: DataOutputStream, sample: SibionicsSourceSample) {
        val payload = ByteBuffer.allocate(PAYLOAD_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(MAGIC)
            .putInt(VERSION)
            .putInt(sample.index)
            .putLong(sample.timestampMs)
            .putFloat(sample.rawMmol)
            .putFloat(sample.temperatureC)
            .putFloat(sample.impedance)
            .putInt(sample.variantId)
            .array()
        output.write(payload)
        output.writeInt(CRC32().apply { update(payload) }.value.toInt())
    }

    private fun isValid(sample: SibionicsSourceSample): Boolean =
        sample.index >= 0 && sample.timestampMs > 0L && sample.rawMmol.isFinite() &&
            sample.temperatureC.isFinite() && sample.impedance.isFinite() && sample.variantId >= 0

    companion object {
        private const val MAGIC = 0x534A_5231 // SJR1
        private const val VERSION = 1
        private const val PAYLOAD_SIZE = 36
        private const val RECORD_SIZE = PAYLOAD_SIZE + 4
        private const val COMPACT_SLACK_RECORDS = 64

        /**
         * The one journal locator. The BLE manager writes through it and the
         * read-only export reads through it, so a layout change cannot leave
         * the export silently resolving a path nobody writes to.
         */
        fun fileFor(context: Context, sensorId: String): File {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sensorId.toByteArray(Charsets.UTF_8))
                .take(12)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            return File(context.filesDir, "sibionics-managed/$digest/source-samples-v1.bin")
        }
    }
}
