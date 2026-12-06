package tk.glucodata.drivers.caresens

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tk.glucodata.drivers.caresens.CareSensAirSession.Arrival

class CareSensAirSessionTests {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun restartReplaysTheSameFilterAndAFailedAheadRequestDoesNotMoveTheCursor() {
        val original = journal()
        val config = config()
        original.saveConfig(config)
        val first = CareSensAirSession(original, config, statefulEngine())

        assertEquals(Arrival.Gap, first.receive(record(2), now))
        assertEquals(0, first.cursor)
        val one = accepted(first.receive(record(1), now))
        assertEquals(Arrival.Duplicate, first.receive(record(1), now))
        val two = accepted(first.receive(record(2), now))
        assertEquals(2, first.cursor)
        assertEquals(listOf(one, two), reopened(original).recover())
        val three = accepted(first.receive(record(3), now))
        assertEquals(listOf(one, two, three), reopened(original).recover())
    }

    @Test
    fun nativeDeviceErrorIsJournaledWithoutCallingTheAlgorithm() {
        val journal = journal()
        val config = config()
        journal.saveConfig(config)
        val session = CareSensAirSession(journal, config, statefulEngine())
        val error = session.receive(record(1, deviceError = -2), now) as Arrival.Accepted
        assertNull(error.computed)
        assertEquals(1, session.cursor)
        val next = accepted(session.receive(record(2), now))
        assertEquals(101.0, next.output.glucoseMgdl, 0.0)
        assertEquals(listOf(next), reopened(journal).recover())
    }

    @Test
    fun tornAndBadChecksumTailsAreRetriedButInteriorCorruptionFailsClosed() {
        val directory = temporary.newFolder()
        val journal = CareSensAirJournal(directory, "engine-a", SENSOR)
        val config = config()
        journal.saveConfig(config)
        val session = CareSensAirSession(journal, config, statefulEngine())
        val first = accepted(session.receive(record(1), now))
        val records = File(directory, "records.v1")
        records.appendBytes(ByteArray(84))
        val restored = reopened(journal)
        assertEquals(listOf(first), restored.recover())
        assertEquals(1, restored.cursor)
        accepted(restored.receive(record(2), now))

        RandomAccessFile(records, "rw").use { file ->
            val offset = file.length() - 1
            file.seek(offset)
            val damaged = file.readUnsignedByte().xor(1)
            file.seek(offset)
            file.write(damaged)
        }
        val retried = reopened(journal)
        assertEquals(listOf(first), retried.recover())
        accepted(retried.receive(record(2), now))
        RandomAccessFile(records, "rw").use { file ->
            file.seek(36 + 24)
            file.writeByte(12)
        }
        assertThrows(CareSensAirJournal.CorruptJournal::class.java) { reopened(journal).recover() }
        assertThrows(CareSensAirJournal.CorruptJournal::class.java) {
            CareSensAirJournal(directory, "engine-b", SENSOR).loadConfig()
        }
        assertThrows(CareSensAirJournal.CorruptJournal::class.java) {
            CareSensAirJournal(directory, "engine-a", "different").loadConfig()
        }
    }

    @Test
    fun malformedConfigurationWithValidChecksumIsCorruption() {
        val directory = temporary.newFolder()
        val journal = CareSensAirJournal(directory, "engine-a", SENSOR)
        journal.saveConfig(config())
        val file = File(directory, "factory.v2")
        val payload = file.readBytes().dropLast(32).toByteArray()
        val wireSizeOffset = Int.SIZE_BYTES + 32 + CareSensAirFactoryConfig.PACKED_BYTES
        ByteBuffer.wrap(payload).putInt(wireSizeOffset, -1)
        file.writeBytes(payload + MessageDigest.getInstance("SHA-256").digest(payload))

        assertThrows(CareSensAirJournal.CorruptJournal::class.java) { journal.loadConfig() }
    }

    @Test
    fun passesLegacyBatchClockAndKeepsActualTransmitterTimes() {
        val journal = journal()
        val config = config()
        journal.saveConfig(config)
        val session = CareSensAirSession(journal, config, statefulEngine())
        val reading = accepted(session.receive(record(1, timestamp = 0), now, batchCount = 3, batchIndex = 1))
        assertFalse(reading.hasSensorTime)
        assertEquals(now - 600, reading.output.timestampSeconds)
        val farFuture = accepted(session.receive(record(2, timestamp = now + 7200), now))
        assertEquals(now + 7200, farFuture.output.timestampSeconds)
        assertEquals(listOf(reading, farFuture), reopened(journal).recover())
    }

    @Test
    fun lateStartAndSubsequentGapSurviveReplayWithTheirOriginalSequenceNumbers() {
        val journal = journal()
        val config = config()
        journal.saveConfig(config)
        val session = CareSensAirSession(journal, config, statefulEngine())
        assertEquals(Arrival.Gap, session.receive(record(7), now))
        val seven = accepted(session.receive(record(7), now, allowGap = true))
        assertEquals(Arrival.Gap, session.receive(record(9), now))
        val nine = accepted(session.receive(record(9), now, allowGap = true))
        assertEquals(Arrival.Duplicate, session.receive(record(8), now))
        val restored = reopened(journal)
        assertEquals(listOf(seven, nine), restored.recover())
        assertEquals(9, restored.cursor)
        assertEquals(1..6, restored.firstMissingRange)
    }

    @Test
    fun quarantineKeepsTwoCopiesAndLeavesUnrelatedDirectoriesAlone() {
        val parent = temporary.newFolder()
        val unrelated = File(parent, "active.corrupt-other").apply { mkdir() }
        val active = File(parent, "active")
        val journal = CareSensAirJournal(active, "engine-a", SENSOR)
        repeat(3) { index ->
            active.mkdir()
            File(active, "marker").writeText(index.toString())
            journal.quarantine()
            val archives = parent.listFiles()!!.filter { File(it, "marker").exists() }
            archives.single { File(it, "marker").readText() == index.toString() }.setLastModified(index * 1_000L + 1)
        }
        assertEquals(setOf("1", "2"), parent.listFiles()!!.mapNotNull {
            File(it, "marker").takeIf(File::isFile)?.readText()
        }.toSet())
        assertEquals(true, unrelated.exists())
        assertEquals(true, journal.hasQuarantine())
    }

    @Test
    fun refusesPreviouslyGuessedTimestampsButUpgradesUnchangedLegacyJournal() {
        fun oldJournal(stamp: Long): Pair<CareSensAirJournal, File> {
            val dir = temporary.newFolder()
            val journal = CareSensAirJournal(dir, "engine-a", SENSOR)
            val config = config()
            journal.saveConfig(config)
            journal.append(config, 0, CareSensAirJournal.Entry(record(1), now, stamp))
            val records = File(dir, "records.v1")
            RandomAccessFile(records, "rw").use { it.writeInt(0x43535231) }
            return journal to records
        }
        val (safe, records) = oldJournal(start + 300)
        assertEquals(1, reopened(safe).recover().size)
        RandomAccessFile(records, "r").use { assertEquals(0x43535233, it.readInt()) }
        val (guessed, _) = oldJournal(start + 1_200)
        assertThrows(CareSensAirJournal.CorruptJournal::class.java) { reopened(guessed).recover() }
    }

    @Test
    fun failedCalculationDoesNotAppendTheRecord() {
        val journal = journal()
        val config = config()
        journal.saveConfig(config)
        val broken = CareSensAirSession(journal, config, CareSensAirEngine { _, _, _, _ -> error("calculation") })
        assertThrows(CareSensAirSession.CalculationFailure::class.java) { broken.receive(record(1), now) }
        val recovered = reopened(journal)
        assertEquals(0, recovered.recover().size)
        assertEquals(101.0, accepted(recovered.receive(record(1), now)).output.glucoseMgdl, 0.0)
    }

    private fun journal() = CareSensAirJournal(temporary.newFolder(), "engine-a", SENSOR)

    private fun reopened(journal: CareSensAirJournal) =
        CareSensAirSession(journal, checkNotNull(journal.loadConfig()), statefulEngine())

    private fun statefulEngine(): CareSensAirEngine {
        var samplesProcessed = 0
        return CareSensAirEngine { seq, time, _, _ ->
            CareSensAirOutput(seq, time, 100.0 + ++samplesProcessed, 0.0, 0, 1)
        }
    }

    private fun accepted(result: Arrival) = checkNotNull((result as Arrival.Accepted).computed)

    private fun config(): CareSensAirJournal.Config {
        val packed = ByteArray(CareSensAirFactoryConfig.PACKED_BYTES)
        packed.littleEndian().putInt(CareSensAirFactoryConfig.START_OFFSET, start.toInt())
        return CareSensAirJournal.Config(packed, ByteArray(0), IntArray(0))
    }

    private fun record(sequence: Int, timestamp: Long = start + sequence * 300, deviceError: Int = 0): ByteArray {
        val raw = ByteArray(84)
        raw.littleEndian().put(0, 0xC5.toByte()).put(1, 1).put(2, deviceError.toByte())
            .putInt(12, sequence).putInt(16, timestamp.toInt()).putShort(22, 3700)
        return raw
    }

    private companion object {
        const val start = 1_709_726_400L
        const val now = start + 3_600
        const val SENSOR = "synthetic"
    }
}
