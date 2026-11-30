// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.drivers.caresens

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import tk.glucodata.drivers.caresens.calibration.CareSensAirVendorState

/** Rebuilds from a checked migration checkpoint and/or the fsynced raw log in sequence order. */
internal class CareSensAirJournal(private val directory: File, engineId: String, sensorId: String) {
    private val sessionBinding = sha256("$engineId\n$sensorId".toByteArray(Charsets.UTF_8))
    private val configFile = File(directory, "factory.v2")
    private val records = File(directory, "records.v1")
    private val livePublication = File(directory, "live.v1")

    class CorruptJournal(message: String) : IOException(message)

    enum class Origin { ENROLLMENT, MIGRATION, JOURNAL_RECOVERY }

    class Config(
        val packed: ByteArray,
        val wire: ByteArray,
        val chunkSizes: IntArray,
        val historyThrough: Int = 0,
        val checkpoint: ByteArray? = null,
        val startSeconds: Long = packed.littleEndian().u32(CareSensAirFactoryConfig.START_OFFSET),
        val origin: Origin = defaultOrigin(historyThrough, checkpoint),
    ) {
        // seq_prev in the imported vendor state is the raw cursor, without clock-fill offset.
        val initialCursor: Int get() = checkpoint?.littleEndian()?.u16(16) ?: 0

        init {
            require(packed.size == CareSensAirFactoryConfig.PACKED_BYTES)
            require(checkpoint == null || checkpoint.size == CareSensAirVendorState.SIZE)
            require(historyThrough.toLong() in 0..CareSensAirFactoryConfig.MAX_SEQUENCE)
            require(checkpoint == null || initialCursor.toLong() in 1..CareSensAirFactoryConfig.MAX_SEQUENCE)
        }
    }

    class Entry(
        val frame: ByteArray,
        val receivedSeconds: Long,
        val timestampSeconds: Long,
        val record: CareSensAirProtocol.RawRecord = requireNotNull(CareSensAirProtocol.parseRecord(frame)),
    ) {
        val hasSensorTimestamp: Boolean get() = timestampSeconds == record.sensorTimestampSeconds
    }

    fun loadConfig(): Config? {
        val size = try {
            Files.size(configFile.toPath())
        } catch (_: NoSuchFileException) {
            try {
                Files.size(records.toPath())
            } catch (_: NoSuchFileException) {
                return null
            }
            throw CorruptJournal("CareSens Air factory configuration is missing")
        }
        val minSize = 4L + HASH_BYTES * 2 + CareSensAirFactoryConfig.PACKED_BYTES + 8
        val maxSize = 4600L + CareSensAirVendorState.SIZE + 8
        val validSize = minSize..maxSize
        integrity(size in validSize, "Invalid CareSens Air factory size")
        val all = configFile.readBytes()
        integrity(all.size.toLong() in validSize, "Invalid CareSens Air factory size")
        val payload = all.copyOfRange(0, all.size - HASH_BYTES)
        integrity(sha256(payload).contentEquals(all.copyOfRange(payload.size, all.size)),
            "Corrupt CareSens Air factory configuration")
        return try {
            decodeConfig(ByteBuffer.wrap(payload))
        } catch (_: BufferUnderflowException) {
            throw CorruptJournal("Truncated CareSens Air factory configuration")
        } catch (_: IllegalArgumentException) {
            throw CorruptJournal("Invalid CareSens Air factory configuration")
        }
    }

    private fun decodeConfig(bytes: ByteBuffer): Config {
        integrity(bytes.int == CONFIG_MAGIC, "Invalid CareSens Air factory magic")
        integrity(readBytes(bytes, HASH_BYTES).contentEquals(sessionBinding),
            "CareSens Air journal belongs to another sensor or engine")
        val packed = readBytes(bytes, CareSensAirFactoryConfig.PACKED_BYTES)
        val wire = readBytes(bytes, bytes.int.also { require(it in 0..726) })
        val sizes = IntArray(bytes.int.also { require(it in 0..655) }) { bytes.int }
        val through = bytes.int
        val checkpoint = when (val size = bytes.int) {
            0 -> null
            CareSensAirVendorState.SIZE -> readBytes(bytes, size)
            else -> throw CorruptJournal("Invalid CareSens Air migration checkpoint size")
        }
        // CSF2 originally ended here, with a native start override only when needed.
        val start = if (bytes.remaining() >= Long.SIZE_BYTES) bytes.long
            else packed.littleEndian().u32(CareSensAirFactoryConfig.START_OFFSET)
        val origin = if (bytes.hasRemaining()) {
            Origin.entries.getOrNull(bytes.get().toInt()) ?: throw CorruptJournal("Invalid CareSens Air journal origin")
        } else defaultOrigin(through, checkpoint)
        integrity(!bytes.hasRemaining() && start in 1..0xFFFFFFFFL, "Invalid CareSens Air factory trailer")
        return Config(packed, wire, sizes, through, checkpoint, start, origin)
    }

    fun saveConfig(config: Config) {
        check(!configFile.exists() && !records.exists())
        val separateStart = config.startSeconds != config.packed.littleEndian().u32(CareSensAirFactoryConfig.START_OFFSET)
        val separateOrigin = config.origin != defaultOrigin(config.historyThrough, config.checkpoint)
        val bytes = ByteBuffer.allocate(
            4 + HASH_BYTES + config.packed.size + 4 + config.wire.size + 4 + config.chunkSizes.size * 4 +
                8 + (config.checkpoint?.size ?: 0) + (if (separateStart) Long.SIZE_BYTES else 0) +
                (if (separateOrigin) 1 else 0),
        ).putInt(CONFIG_MAGIC).put(sessionBinding)
            .put(config.packed).putInt(config.wire.size).put(config.wire).putInt(config.chunkSizes.size)
        config.chunkSizes.forEach { bytes.putInt(it) }
        bytes.putInt(config.historyThrough).putInt(config.checkpoint?.size ?: 0)
        config.checkpoint?.let { bytes.put(it) }
        if (separateStart) bytes.putLong(config.startSeconds)
        if (separateOrigin) bytes.put(config.origin.ordinal.toByte())
        val payload = bytes.array()
        writeAtomic(configFile, payload + sha256(payload))
    }

    fun lastLivePublished(config: Config): Int {
        if (Files.notExists(livePublication.toPath())) return 0
        // Experimental journals written before this watermark was added also start at zero.
        val size = Int.SIZE_BYTES + HASH_BYTES
        if (Files.size(livePublication.toPath()) != size.toLong()) return 0
        val persisted = livePublication.readBytes()
        if (persisted.size != size) return 0
        val bytes = ByteBuffer.wrap(persisted)
        val sequence = bytes.int
        return sequence.takeIf {
            it.toLong() in 1..CareSensAirFactoryConfig.MAX_SEQUENCE &&
                readBytes(bytes, HASH_BYTES).contentEquals(publicationBinding(config, it))
        } ?: 0
    }

    fun markLivePublished(config: Config, sequence: Int) {
        val bytes = ByteBuffer.allocate(Int.SIZE_BYTES + HASH_BYTES).putInt(sequence)
            .put(publicationBinding(config, sequence)).array()
        writeAtomic(livePublication, bytes)
    }

    /** Keep the two most recent quarantines for this sensor. Prune before moving the active journal. */
    fun quarantine() {
        for (archive in quarantines().sortedByDescending { it.lastModified() }.drop(QUARANTINE_LIMIT - 1)) {
            Files.walk(archive.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
            }
        }
        val saved = File(directory.parentFile, "${directory.name}.corrupt-${UUID.randomUUID()}")
        Files.move(directory.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE)
        saved.setLastModified(System.currentTimeMillis())
    }

    fun hasQuarantine(): Boolean = quarantines().isNotEmpty()

    private fun quarantines(): List<File> {
        val prefix = "${directory.name}.corrupt-"
        return directory.parentFile?.listFiles()?.filter { file ->
            file.name.startsWith(prefix) && QUARANTINE_ID.matches(file.name.removePrefix(prefix)) &&
                Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.orEmpty()
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        val temporary = File(directory, "${file.name}.tmp")
        FileOutputStream(temporary).use {
            it.write(bytes)
            it.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun replay(config: Config, consume: (Entry) -> Unit): Int {
        if (Files.notExists(records.toPath())) return config.initialCursor
        return RandomAccessFile(records, "rw").use { file ->
            val remaining = file.length() - HEADER_BYTES
            val maxEntries = CareSensAirFactoryConfig.MAX_SEQUENCE - config.initialCursor
            integrity(remaining in 0..(maxEntries * ENTRY_BYTES + ENTRY_BYTES - 1), "Invalid CareSens Air journal size")
            val magic = file.readInt()
            integrity(magic == RECORD_MAGIC || magic == CONTIGUOUS_RECORD_MAGIC || magic == LEGACY_CLOCK_RECORD_MAGIC,
                "Invalid CareSens Air record journal magic")
            val binding = ByteArray(HASH_BYTES).also { file.readFully(it) }
            integrity(configBinding(config).contentEquals(binding), "Invalid CareSens Air record journal binding")
            val entries = (remaining / ENTRY_BYTES).toInt()
            val data = ByteArray(ENTRY_BYTES - 4)
            var cursor = config.initialCursor
            for (index in 0 until entries) {
                val offset = file.filePointer
                file.readFully(data)
                if (file.readInt() != crc(data)) {
                    integrity(index == entries - 1 && file.filePointer == file.length(), "Corrupt CareSens Air record")
                    file.seek(offset)
                    break
                }
                val bytes = ByteBuffer.wrap(data)
                val frame = readBytes(bytes, FRAME_BYTES)
                val record = CareSensAirProtocol.parseRecord(frame) ?: throw CorruptJournal("Invalid CareSens Air journal frame")
                val entry = Entry(frame, bytes.long, bytes.long, record)
                // The old collector guessed some non-sentinel sample times without the C4
                // batch context. Those entries cannot establish exact calibration state.
                integrity(magic != LEGACY_CLOCK_RECORD_MAGIC || entry.record.deviceError != 0 || entry.hasSensorTimestamp,
                    "CareSens Air journal contains legacy guessed timestamps")
                val sequence = entry.record.sequence
                integrity(sequence in (cursor + 1L)..CareSensAirFactoryConfig.MAX_SEQUENCE &&
                    (magic == RECORD_MAGIC || sequence == cursor + 1L ||
                        (cursor > 0 && (config.checkpoint != null || cursor >= config.historyThrough))),
                    "Invalid CareSens Air journal sequence")
                consume(entry)
                cursor = sequence.toInt()
            }
            if (file.filePointer != file.length()) {
                // An interrupted append can leave a partial final record. The next request
                // asks for it again using the last complete, validated sequence.
                file.setLength(file.filePointer)
                file.fd.sync()
            }
            if (magic != RECORD_MAGIC) {
                file.seek(0)
                file.writeInt(RECORD_MAGIC)
                file.fd.sync()
            }
            cursor
        }
    }

    fun append(config: Config, expectedPrevious: Int, entry: Entry) {
        check(entry.record.sequence > expectedPrevious)
        if (expectedPrevious == config.initialCursor && !records.exists()) {
            val temporary = File(directory, "records.tmp")
            FileOutputStream(temporary).use {
                it.write(ByteBuffer.allocate(HEADER_BYTES).putInt(RECORD_MAGIC).put(configBinding(config)).array())
                it.fd.sync()
            }
            Files.move(temporary.toPath(), records.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        RandomAccessFile(records, "rw").use { file ->
            val length = file.length()
            check(length >= HEADER_BYTES && (length - HEADER_BYTES) % ENTRY_BYTES == 0L)
            if (length == HEADER_BYTES.toLong()) check(expectedPrevious == config.initialCursor)
            else {
                file.seek(length - ENTRY_BYTES + 12)
                check(Integer.reverseBytes(file.readInt()) == expectedPrevious)
            }
            val data = ByteBuffer.allocate(ENTRY_BYTES - 4).put(entry.frame)
                .putLong(entry.receivedSeconds).putLong(entry.timestampSeconds).array()
            file.seek(file.length())
            file.write(data)
            file.writeInt(crc(data))
            file.fd.sync()
        }
    }

    private fun configBinding(config: Config): ByteArray {
        val existing = sessionBinding + config.packed + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(config.historyThrough).array() +
            (config.checkpoint ?: ByteArray(0))
        return sha256(if (config.startSeconds == config.packed.littleEndian().u32(CareSensAirFactoryConfig.START_OFFSET)) existing
            else existing + ByteBuffer.allocate(Long.SIZE_BYTES).putLong(config.startSeconds).array())
    }

    private fun publicationBinding(config: Config, sequence: Int): ByteArray =
        sha256(configBinding(config) + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(sequence).array())

    private companion object {
        const val CONFIG_MAGIC = 0x43534632 // CSF2
        const val LEGACY_CLOCK_RECORD_MAGIC = 0x43535231 // CSR1
        const val CONTIGUOUS_RECORD_MAGIC = 0x43535232 // CSR2, limits where gaps may occur
        const val RECORD_MAGIC = 0x43535233 // CSR3, permits bounded late initialization
        const val QUARANTINE_LIMIT = 2
        val QUARANTINE_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        const val HASH_BYTES = 32
        const val HEADER_BYTES = 4 + HASH_BYTES
        const val FRAME_BYTES = CareSensAirProtocol.RECORD_BYTES
        const val ENTRY_BYTES = FRAME_BYTES + 8 + 8 + 4

        fun defaultOrigin(historyThrough: Int, checkpoint: ByteArray?) =
            if (historyThrough > 0 || checkpoint != null) Origin.MIGRATION else Origin.ENROLLMENT

        fun integrity(valid: Boolean, message: String) {
            if (!valid) throw CorruptJournal(message)
        }

        fun readBytes(buffer: ByteBuffer, count: Int): ByteArray = ByteArray(count).also { buffer.get(it) }
        fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)
        fun crc(value: ByteArray): Int = CRC32().apply { update(value) }.value.toInt()
    }
}
