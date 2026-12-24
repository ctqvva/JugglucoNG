package tk.glucodata.drivers.sibionics

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import org.junit.Assert.*
import kotlin.math.roundToInt
import org.junit.Test
import tk.glucodata.WearSync2

class SibionicsPeerTimelineTest {
    private val session = 1_800_000_000_000L
    private val minute = 60_000L
    private val serial = "SIBI:TESTSENSOR"

    @Test
    fun phoneWatchPhoneReplayKeepsTheOriginalIndexDatesEvenAcrossSensorClockPauses() {
        val dir = Files.createTempDirectory("sibi-peer-time").toFile()
        try {
            val phoneJournal = SibionicsSampleJournal(File(dir, "phone"))
            val watchJournal = SibionicsSampleJournal(File(dir, "watch"))
            val transfer = File(dir, "peer")
            // Deliberately not on the activation+index grid. The sensor stops producing data
            // briefly between indices 101 and 102 and the peer's receipt jitter changes.
            val phoneTail = source(100, session + 140 * minute, 70)
            val watchPoints = listOf(
                source(101, session + 141 * minute + 333, 68),
                source(102, session + 146 * minute + 444, 61),
                source(103, session + 147 * minute + 555, 57),
            )
            phoneJournal.append(phoneTail)
            watchJournal.appendAll(watchPoints)
            val seconds = watchPoints.map { it.timestampMs / 1000L }.toSet()
            val batch = SibionicsPeerTimeline.fromJournal(session, watchJournal.samplesAtSeconds(seconds, variant), seconds)!!
            val triples = watchPoints.flatMap { listOf(it.timestampMs / 1000L, 1200L, (it.rawMmol * 10).roundToInt().toLong() * 18L) }.toLongArray()
            val wire = encode(triples, batch)
            val now = session + 180 * minute
            SibionicsPeerTimeline.record(transfer, decode(wire)!!, now)

            val page = listOf(entry(100, 70, 4), entry(101, 68, 3), entry(102, 61, 2), entry(103, 57, 1), entry(104, 55, 0))
            val dates = SibionicsPeerTimeline.resolve(transfer, session, page, now)
            val result = page.map { packet ->
                SibionicsPeerTimeline.resolveChineseEntry(packet, packet.eventTimeMs(now), phoneJournal.timestampFor(packet.index), dates[packet.index], now)
            }
            assertEquals(listOf(phoneTail.timestampMs) + watchPoints.map { it.timestampMs / 1000L * 1000L } + now, result.map { it.timestampMs })
            assertEquals(listOf(false, false, false, false, true), result.map { it.live })
            phoneJournal.appendAll(page.zip(result).map { (packet, time) -> source(packet.index, time.timestampMs, packet.rawGlucose) })
            val laterReplay = entry(103, 57, 0)
            val canonical = SibionicsPeerTimeline.resolveChineseEntry(laterReplay, now + 5 * minute, phoneJournal.timestampFor(103), null, now + 5 * minute)
            assertEquals(watchPoints.last().timestampMs / 1000L * 1000L, canonical.timestampMs)
            assertFalse(canonical.live)
            // The journal retains the same date across reloads. No fake live reading is generated.
            assertEquals(canonical.timestampMs, SibionicsSampleJournal(File(dir, "phone")).timestampFor(103))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun rawMismatchAndNewSessionDoNotReuseOldDatesAndOverlapDoesNotRedate() {
        val dir = Files.createTempDirectory("sibi-peer-session").toFile()
        try {
            val file = File(dir, "peer")
            val stamp = (session + 100 * minute) / 1000L
            val now = session + 200 * minute
            val sample = sequence(100, 70)
            SibionicsPeerTimeline.record(file, SibionicsPeerTimes(session, mapOf(stamp to sample)), now)
            SibionicsPeerTimeline.record(file, SibionicsPeerTimes(session, mapOf(stamp + 1200 to sample)), now)
            assertEquals(mapOf(100 to stamp * 1000L), SibionicsPeerTimeline.resolve(file, session, listOf(entry(100, 70, 0)), now))
            assertTrue(SibionicsPeerTimeline.resolve(file, session, listOf(entry(100, 71, 0)), now).isEmpty())
            assertTrue(SibionicsPeerTimeline.resolve(file, session, listOf(entry(100, 70, 0).copy(rawTemperature = 351)), now).isEmpty())
            assertTrue(SibionicsPeerTimeline.resolve(file, session, listOf(entry(100, 70, 0).copy(rawImpedance = 1001)), now).isEmpty())
            assertTrue(SibionicsPeerTimeline.resolve(file, session + 1, listOf(entry(100, 70, 0)), now).isEmpty())
            val restarted = entry(1, 70, 0)
            val restart = SibionicsSessionPolicy.restartedSessionStartMs(listOf(SibionicsSessionPolicy.SessionSample(1, now, true)), session, 101, stamp * 1000L, false, now)
            assertNotNull(restart)
            val resolved = SibionicsPeerTimeline.resolveChineseEntry(restarted, now, null, null, now)
            assertEquals(now, resolved.timestampMs)
            assertTrue(resolved.live)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun delayedKnownPacketIsNotMisclassifiedAsANewSessionBeforeResolvingItsDate() {
        val recorded = source(100, session + 100 * minute, 70)
        val now = recorded.timestampMs + 130 * minute
        val packet = entry(100, 70, 0)
        val packetTimes = listOf(packet to packet.eventTimeMs(now))
        val packetOnly = listOf(SibionicsSessionPolicy.SessionSample(100, now, true))
        // Reproduces the old driver path: the receipt-time heuristic alone thinks
        // the stalled transmitter has restarted, clearing both timestamp stores.
        assertNotNull(SibionicsSessionPolicy.restartedSessionStartMs(packetOnly, session, 101, recorded.timestampMs, false, now))
        for ((local, peer) in listOf(mapOf(100 to recorded) to emptyMap(), emptyMap<Int, SibionicsSourceSample>() to mapOf(100 to recorded.timestampMs))) {
            val plan = SibionicsPeerTimeline.planChineseBatch(packetTimes, local, peer, variant, session, 101, recorded.timestampMs, false, now)
            assertNull(plan.restartedAtMs)
            assertEquals(recorded.timestampMs, plan.sessionSamples.single().eventMs)
            assertEquals(recorded.timestampMs, plan.ordered.single().second.timestampMs)
            assertFalse(plan.ordered.single().second.live)
        }
        // A changed source tuple cannot mask the independent mid-session reset
        // heuristic, even if a conflicting peer timestamp is supplied.
        val changed = packet.copy(rawImpedance = packet.rawImpedance + 1)
        val fresh = SibionicsPeerTimeline.planChineseBatch(listOf(changed to now), mapOf(100 to recorded), mapOf(100 to recorded.timestampMs), variant, session, 101, recorded.timestampMs, false, now)
        assertEquals(now - 100 * minute, fresh.restartedAtMs)
        assertTrue(SibionicsSessionPolicy.shouldDownloadRestartedSessionFromStart(fresh.sessionSamples))
        assertEquals(now, fresh.ordered.single().second.timestampMs)
    }

    @Test
    fun staleTerminalRecordEndsHistoryButCannotBecomeLive() {
        val recorded = source(100, session + 100 * minute, 70)
        val now = recorded.timestampMs + 10 * minute
        val tail = entry(100, 70, 0)
        val earlier = entry(99, 69, 1)
        fun plan(vararg packets: SibionicsProtocol.ChineseEntry) = SibionicsPeerTimeline.planChineseBatch(
            packets.map { it to it.eventTimeMs(now) }, mapOf(100 to recorded), emptyMap(),
            variant, session, 101, recorded.timestampMs, false, now,
        )

        // An intermediate history packet still needs a fast backlog reconnect.
        assertFalse(plan(earlier).reachedHistoryEnd)
        // Repeated terminal packets must end history, even across reconnects.
        repeat(2) {
            val result = plan(tail)
            assertTrue(result.reachedHistoryEnd)
            assertFalse(result.ordered.single().second.live)
            assertEquals(recorded.timestampMs, result.ordered.single().second.timestampMs)
        }
        assertTrue(plan(earlier, tail).reachedHistoryEnd)
        assertTrue(plan(entry(101, 69, 0)).ordered.single().second.live)
        assertTrue(plan(entry(101, 69, 0)).reachedHistoryEnd)
    }

    @Test
    fun peerOnlyFingerprintDistinguishesDelayedReplayFromSameRawGlucoseOfGenuineReset() {
        val dir = Files.createTempDirectory("sibi-peer-reset").toFile()
        try {
            val file = File(dir, "peer")
            val recorded = source(100, session + 100 * minute, 70)
            val now = recorded.timestampMs + 130 * minute
            val stamp = recorded.timestampMs / 1000L
            val batch = SibionicsPeerTimeline.fromJournal(session, listOf(recorded), setOf(stamp))!!
            val decoded = decode(encode(longArrayOf(stamp, 1200, 1260), batch))!!
            SibionicsPeerTimeline.record(file, decoded, now)
            val replay = entry(100, 70, 0)
            fun plan(packet: SibionicsProtocol.ChineseEntry): SibionicsPeerTimeline.ChinesePacketPlan {
                val peer = SibionicsPeerTimeline.resolve(file, session, listOf(packet), now)
                return SibionicsPeerTimeline.planChineseBatch(listOf(packet to now), emptyMap(), peer, variant, session, 101, recorded.timestampMs, false, now)
            }
            val same = plan(replay)
            assertNull(same.restartedAtMs)
            assertEquals(recorded.timestampMs, same.ordered.single().second.timestampMs)
            assertFalse(same.ordered.single().second.live)
            val reset = plan(replay.copy(rawTemperature = replay.rawTemperature + 1))
            assertEquals(now - 100 * minute, reset.restartedAtMs)
            assertEquals(now, reset.ordered.single().second.timestampMs)
            assertTrue(SibionicsSessionPolicy.shouldDownloadRestartedSessionFromStart(reset.sessionSamples))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun genuineLiveIndexOneRestartDiscardsOldEvidenceEvenWhenRawTupleMatches() {
        val previous = source(1, session + minute, 70)
        val now = session + 300 * minute
        val packet = entry(1, 70, 0)
        val plan = SibionicsPeerTimeline.planChineseBatch(listOf(packet to now), mapOf(1 to previous), mapOf(1 to previous.timestampMs), variant, session, 101, session + 100 * minute, false, now)
        assertEquals(now - minute, plan.restartedAtMs)
        assertFalse(SibionicsSessionPolicy.shouldDownloadRestartedSessionFromStart(plan.sessionSamples))
        assertEquals(now, plan.ordered.single().second.timestampMs)
        assertTrue(plan.ordered.single().second.live)
    }

    @Test
    fun optionalWireTrailerLeavesLegacyHistoryIdenticalAndRejectsBadMetadata() {
        val seconds = (session + 100 * minute) / 1000L
        val rows = longArrayOf(seconds, 1200, 1260, seconds + 60, 1100, 1243, seconds + 120, 1150, 1261)
        val batch = SibionicsPeerTimes(session, mapOf(seconds to sequence(100, 70), seconds + 120 to sequence(102, 70)))
        val legacy = encode(rows, null)
        val current = encode(rows, batch)
        assertArrayEquals(legacy, current.copyOf(legacy.size))
        assertNull(decode(legacy))
        assertEquals(batch, decode(current))
        assertNull(decode(current.copyOf(current.size - 1)))
        val preview = current.clone()
        ByteBuffer.wrap(preview).putInt(legacy.size, 0x53505431) // unsupported older draft tag
        assertNull(decode(preview))
        val invalidRaw = current.clone()
        val at = 5 + (invalidRaw[4].toInt() and 0xff)
        ByteBuffer.wrap(invalidRaw).putInt(at + 12, 1440)
        assertNull(decode(invalidRaw))
        val secondChunk = WearSync2.encodeChunk(serial, rows, 2, 1, true, 0L, false, false, null, null, sibionicsTimes = batch)
        assertEquals(SibionicsPeerTimes(session, mapOf(seconds + 120 to sequence(102, 70))), decode(secondChunk))
    }

    @Test
    fun journalEvidenceRequiresExactUniqueTimeAndDoesNotExtrapolateMissingIndices() {
        val a = source(10, session + 10 * minute, 60)
        val b = source(11, a.timestampMs, 60)
        val c = source(12, session + 14 * minute, 61)
        val seconds = setOf(a.timestampMs / 1000L, c.timestampMs / 1000L, (c.timestampMs + minute) / 1000L)
        assertEquals(mapOf(c.timestampMs / 1000L to sequence(12, 61)), SibionicsPeerTimeline.fromJournal(session, listOf(a,b,c), seconds)?.bySecond)
        val entry = entry(13, 61, 0)
        val now = session + 30 * minute
        val result = SibionicsPeerTimeline.resolveChineseEntry(entry, now, null, null, now)
        assertEquals(now, result.timestampMs)
        assertTrue(result.live)
    }

    @Test
    fun journalSecondIndexTracksAppendsAmbiguityAndClearWithoutScanningEveryTail() {
        val dir = Files.createTempDirectory("sibi-time-index").toFile()
        try {
            val journal = SibionicsSampleJournal(File(dir, "journal"))
            val a = source(10, session + 10 * minute, 60)
            val b = source(11, a.timestampMs, 60)
            val c = source(12, session + 12 * minute, 61)
            val seconds = setOf(a.timestampMs / 1000L, c.timestampMs / 1000L)
            journal.append(a)
            assertEquals(listOf(a), journal.samplesAtSeconds(seconds, variant))
            journal.appendAll(listOf(b, c))
            assertEquals(listOf(c), journal.samplesAtSeconds(seconds, variant))
            assertEquals(listOf(c), SibionicsSampleJournal(File(dir, "journal")).samplesAtSeconds(seconds, variant))
            journal.clear()
            journal.append(a)
            assertEquals(listOf(a), journal.samplesAtSeconds(seconds, variant))
        } finally { dir.deleteRecursively() }
    }

    private fun sequence(index: Int, raw: Int) = SibionicsSequenceTime(index, raw, 350, 1000)

    private fun encode(rows: LongArray, times: SibionicsPeerTimes?) = WearSync2.encodeChunk(serial, rows, 0, rows.size / 3, true, 0L, true, false, null, null, sibionicsTimes = times)
    private fun decode(bytes: ByteArray): SibionicsPeerTimes? {
        val buf = ByteBuffer.wrap(bytes)
        val count = buf.getShort(2).toInt() and 0xffff
        return WearSync2.decodeTrailers(buf, 5 + (buf.get(4).toInt() and 0xff) + count * 16, count).sibionicsTimes
    }
    private val variant = SibionicsConstants.Variant.CHINESE.ordinal
    private fun source(index: Int, time: Long, raw: Int) = SibionicsSourceSample(index, time, raw / 10f, 35f, 1000f, variant)
    private fun entry(index: Int, raw: Int, unreceived: Int) = SibionicsProtocol.ChineseEntry(index, 350, 1000, raw, 0, unreceived, 0)
}
