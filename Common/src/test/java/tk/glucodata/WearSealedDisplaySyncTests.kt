package tk.glucodata

import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WearSealedDisplaySyncTests {

    private val serial = "493008040"
    private val persistenceMinute = 29_900_000L
    private val minuteMs = 60_000L

    @Before
    fun setup() {
        WearSealedDisplayStore.clearForTests()
        WearSync2.clearPendingSealSyncForTests()
    }

    @After
    fun tearDown() {
        WearSealedDisplayStore.clearForTests()
        WearSync2.clearPendingSealSyncForTests()
    }

    @Test
    fun liveEndUsesAnOptionalHeaderBitWithoutChangingTheHistoryPayload() {
        fun encode(final: Boolean = true, live: Boolean = false, repair: Long = 0L) =
            WearSync2.encodeChunk(
                serial, longArrayOf(1_795_000_020L, 1100L, 1080L),
                0, 1, final, 0L, false, false, null, null,
                repairTicket = repair, watchLiveEnd = live,
            )

        val backfill = encode()
        val live = encode(live = true)
        assertEquals(1, backfill[1].toInt()) // Existing final bit.
        assertEquals(17, live[1].toInt()) // Existing final bit plus optional live bit.
        assertTrue(backfill.drop(2) == live.drop(2))
        assertEquals(0, encode(final = false, live = true)[1].toInt())
        assertEquals(3, encode(live = true, repair = 72L)[1].toInt())
    }

    @Test
    fun iCanLifecycleTrailerPreservesLegacyHistoryAndCarriesActivationNotPollOrigin() {
        val startMs = 1_795_000_000_000L
        val expectedEndMs = startMs + 28 * 86_400_000L
        val pollOrigin = startMs / 1000L + 6 * 86_400L
        val triples = longArrayOf(pollOrigin + 30L, 1100L, 1080L)
        val lifecycle = WearICanLifecycle(startMs, expectedEndMs)
        fun encode(metadata: WearICanLifecycle?) = WearSync2.encodeChunk(
            serial, triples, 0, 1, true, 0L, true, true, intArrayOf(1240), byteArrayOf(0),
            sourceOrigin = pollOrigin, iCanLifecycle = metadata,
        )
        val legacy = encode(null)
        val current = encode(lifecycle)
        assertTrue(current.take(legacy.size) == legacy.toList())
        fun decode(bytes: ByteArray): WearSync2.DecodedChunkTrailers =
            ByteBuffer.wrap(bytes).let { buf ->
                WearSync2.decodeTrailers(buf, 5 + (buf.get(4).toInt() and 0xff) + 16, 1)
            }
        assertNull(decode(legacy).iCanLifecycle)
        assertEquals(lifecycle, decode(current).iCanLifecycle)
        assertEquals(pollOrigin, decode(current).sourceOrigin)
        assertEquals(decode(legacy).sealedEntries, decode(current).sealedEntries)
        assertNull(decode(current.copyOf(current.size - 1)).iCanLifecycle)
        val invalid = current.copyOf()
        ByteBuffer.wrap(invalid).putLong(invalid.size - 8, startMs - 1)
        assertNull(decode(invalid).iCanLifecycle)
    }

    @Test
    fun metadataOnlyICanChunkNeedsNoGlucoseSampleAndIsIgnoredByLegacyReceivers() {
        val start = 1_795_000_000_000L
        val lifecycle = WearICanLifecycle(start, start + 28 * 86_400_000L)
        val data = WearSync2.encodeICanLifecycleOnlyChunk(serial, lifecycle)
        val buf = ByteBuffer.wrap(data)
        assertEquals(1, buf.get().toInt()) // existing wire version
        assertEquals(1, buf.get().toInt()) // ordinary final chunk, not repair or receipt
        val count = buf.short.toInt() and 0xFFFF
        assertEquals(0, count) // legacy receiver returns without ingesting any readings
        val serialBytes = ByteArray(buf.get().toInt() and 0xff)
        buf.get(serialBytes)
        assertEquals(serial, String(serialBytes, Charsets.UTF_8))
        val trailerAt = buf.position()
        assertEquals(20, data.size - trailerAt)
        val decoded = WearSync2.decodeTrailers(buf, trailerAt, count)
        assertEquals(lifecycle, decoded.iCanLifecycle)
        assertEquals(0L, decoded.sourceOrigin) // must not suggest a native shell origin
        assertEquals(0L, decoded.repairTicket)
        assertFalse(decoded.hasSealedTrailer)
        assertNull(WearSync2.decodeTrailers(ByteBuffer.wrap(data.dropLast(1).toByteArray()), trailerAt, count).iCanLifecycle)
    }

    @Test
    fun chunkEncodesAndDecodesSealedTrailerAlongsideLibre3GridTrailer() {
        val baseSec = 1_795_000_020L
        val triples = longArrayOf(
            baseSec, 1100L, 1080L,
            baseSec + 60L, 1120L, 1090L,
            baseSec + 120L, 1150L, 1110L,
        )
        val sealedMgdl10 = intArrayOf(1240, 0, 1310)
        val sealedViewModes = byteArrayOf(0, -1, 1)
        val libre3Grid = 1_794_900_000L

        val encoded = WearSync2.encodeChunk(
            serial = serial,
            triples = triples,
            offset = 0,
            count = 3,
            final = true,
            libre3Grid = libre3Grid,
            includeSealedTrailer = true,
            freezeEnabled = true,
            sealedMgdl10 = sealedMgdl10,
            sealedViewModes = sealedViewModes,
        )

        val buf = ByteBuffer.wrap(encoded)
        assertEquals(1, buf.get().toInt()) // version
        assertEquals(1, buf.get().toInt()) // final
        val count = buf.short.toInt() and 0xFFFF
        assertEquals(3, count)
        val serialLen = buf.get().toInt() and 0xFF
        buf.position(buf.position() + serialLen)
        val trailerAt = buf.position() + count * 16

        // Older watches read the Libre 3 trailer directly at trailerAt.
        assertEquals(0x4C33475A, buf.getInt(trailerAt))
        assertEquals(libre3Grid, buf.getLong(trailerAt + 4))

        val decoded = WearSync2.decodeTrailers(buf, trailerAt, count)
        assertEquals(libre3Grid, decoded.libre3Grid)
        assertTrue(decoded.hasSealedTrailer)
        assertTrue(decoded.freezeEnabled)
        assertEquals(
            listOf(
                WearSync2.SealedWireEntry(indexInChunk = 0, mgdl10 = 1240, viewMode = 0),
                WearSync2.SealedWireEntry(indexInChunk = 2, mgdl10 = 1310, viewMode = 1),
            ),
            decoded.sealedEntries,
        )
    }

    @Test
    fun chunkEncodesFreezeDisabledFlagWithZeroEntriesAndLegacyChunkHasNoSealedTrailer() {
        val triples = longArrayOf(1_795_000_020L, 1000L, 0L)
        val disabledChunk = WearSync2.encodeChunk(
            serial = serial,
            triples = triples,
            offset = 0,
            count = 1,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = true,
            freezeEnabled = false,
            sealedMgdl10 = intArrayOf(1200),
            sealedViewModes = byteArrayOf(0),
        )
        val buf = ByteBuffer.wrap(disabledChunk)
        buf.get(); buf.get()
        val count = buf.short.toInt() and 0xFFFF
        val serialLen = buf.get().toInt() and 0xFF
        val trailerAt = buf.position() + serialLen + count * 16
        val decoded = WearSync2.decodeTrailers(buf, trailerAt, count)
        assertTrue(decoded.hasSealedTrailer)
        assertFalse(decoded.freezeEnabled)
        assertTrue(decoded.sealedEntries.isEmpty())

        val legacyChunk = WearSync2.encodeChunk(serial, triples, 0, 1, true, 0L)
        val legacyBuf = ByteBuffer.wrap(legacyChunk)
        legacyBuf.get(); legacyBuf.get()
        val legacyCount = legacyBuf.short.toInt() and 0xFFFF
        val legacyLen = legacyBuf.get().toInt() and 0xFF
        val legacyTrailers = WearSync2.decodeTrailers(legacyBuf, legacyBuf.position() + legacyLen + legacyCount * 16, legacyCount)
        assertFalse(legacyTrailers.hasSealedTrailer)
        assertEquals(0L, legacyTrailers.libre3Grid)
    }

    @Test
    fun storePreservesOutsideSpanUnsealsInsideSpanClearsOnFreezeOffAndRoundTripsDisk() {
        val minuteMs = 60_000L
        val m1 = 29_900_000L
        val m2 = m1 + 1L
        val m3 = m1 + 2L
        val nowMs = (m3 + 10L) * minuteMs

        // Initial deep sync seals m1 and m2.
        WearSealedDisplayStore.applyChunk(
            serial = serial,
            fromMinute = m1,
            toMinute = m3,
            freezeEnabled = true,
            sealedByMinute = mapOf(
                m1 to WearSealedDisplayStore.Entry(124.0f, 0),
                m2 to WearSealedDisplayStore.Entry(128.5f, 0),
            ),
            nowMs = nowMs,
        )
        assertEquals(124.0f, WearSealedDisplayStore.lookup(serial, m1 * minuteMs + 15_000L)!!.displayMgdl, 0.01f)
        assertEquals(128.5f, WearSealedDisplayStore.lookup(serial, m2 * minuteMs + 42_000L)!!.displayMgdl, 0.01f)
        assertNull(WearSealedDisplayStore.lookup(serial, m3 * minuteMs))

        // A later chunk covering only [m2..m3] unseals m2 (e.g. grace extended) while preserving m1.
        WearSealedDisplayStore.applyChunk(
            serial = serial,
            fromMinute = m2,
            toMinute = m3,
            freezeEnabled = true,
            sealedByMinute = mapOf(m3 to WearSealedDisplayStore.Entry(132.0f, 1)),
            nowMs = nowMs,
        )
        assertEquals(124.0f, WearSealedDisplayStore.lookup(serial, m1 * minuteMs)!!.displayMgdl, 0.01f)
        assertNull(WearSealedDisplayStore.lookup(serial, m2 * minuteMs))
        val m3Entry = WearSealedDisplayStore.lookup(serial, m3 * minuteMs)
        assertNotNull(m3Entry)
        assertEquals(132.0f, m3Entry!!.displayMgdl, 0.01f)
        assertEquals(1, m3Entry.viewMode)

        // Disk persistence round-trip.
        val tmpFile = File.createTempFile("wear_sealed_test", ".bin")
        try {
            WearSealedDisplayStore.writeFile(
                tmpFile,
                mapOf(
                    serial.lowercase() to mapOf(
                        m1 to WearSealedDisplayStore.Entry(124.0f, 0),
                        m3 to WearSealedDisplayStore.Entry(132.0f, 1),
                    ),
                ),
            )
            WearSealedDisplayStore.clearForTests()
            WearSealedDisplayStore.readFile(tmpFile)
            assertEquals(124.0f, WearSealedDisplayStore.lookup(serial, m1 * minuteMs)!!.displayMgdl, 0.01f)
            assertEquals(132.0f, WearSealedDisplayStore.lookup(serial, m3 * minuteMs)!!.displayMgdl, 0.01f)
        } finally {
            tmpFile.delete()
        }

        // Turning freeze off clears all sealed entries for this sensor immediately.
        WearSealedDisplayStore.applyChunk(
            serial = serial,
            fromMinute = m3,
            toMinute = m3,
            freezeEnabled = false,
            sealedByMinute = emptyMap(),
            nowMs = nowMs,
        )
        assertNull(WearSealedDisplayStore.lookup(serial, m1 * minuteMs))
        assertNull(WearSealedDisplayStore.lookup(serial, m3 * minuteMs))
    }

    @Test
    fun prunesExpiredSensorsAcrossAllEntriesAndRetainsNewestSixteenSensors() {
        val minuteMs = 60_000L
        val oldMinute = 29_000_000L
        // Seed an old sensor that will never receive another chunk.
        WearSealedDisplayStore.applyChunk(
            serial = "EXPIRED_SENSOR",
            fromMinute = oldMinute,
            toMinute = oldMinute,
            freezeEnabled = true,
            sealedByMinute = mapOf(oldMinute to WearSealedDisplayStore.Entry(110f, 0)),
            nowMs = (oldMinute + 5L) * minuteMs,
        )
        assertNotNull(WearSealedDisplayStore.lookup("EXPIRED_SENSOR", oldMinute * minuteMs))

        // 20 days later, a new sensor syncs: EXPIRED_SENSOR must be pruned across all sensors.
        val recentBaseMinute = oldMinute + 20L * 24L * 60L
        val nowMs = (recentBaseMinute + 100L) * minuteMs
        for (i in 1..20) {
            val m = recentBaseMinute + i.toLong()
            WearSealedDisplayStore.applyChunk(
                serial = "SENSOR_$i",
                fromMinute = m,
                toMinute = m,
                freezeEnabled = true,
                sealedByMinute = mapOf(m to WearSealedDisplayStore.Entry(100f + i, 0)),
                nowMs = nowMs,
            )
        }

        // Expired sensor was pruned.
        assertNull(WearSealedDisplayStore.lookup("EXPIRED_SENSOR", oldMinute * minuteMs))

        // Newest 16 sensors (5..20) are retained; oldest 4 (1..4) were evicted instead of displacing newer ones.
        for (i in 1..4) {
            val m = recentBaseMinute + i.toLong()
            assertNull("expected older SENSOR_$i to be evicted", WearSealedDisplayStore.lookup("SENSOR_$i", m * minuteMs))
        }
        for (i in 5..20) {
            val m = recentBaseMinute + i.toLong()
            val entry = WearSealedDisplayStore.lookup("SENSOR_$i", m * minuteMs)
            assertNotNull("expected newer SENSOR_$i to be retained", entry)
            assertEquals(100f + i, entry!!.displayMgdl, 0.01f)
        }

        // Disk writeFile also prioritizes newest 16 sensors regardless of map iteration order.
        val snapshot = LinkedHashMap<String, Map<Long, WearSealedDisplayStore.Entry>>()
        for (i in 1..20) {
            val m = recentBaseMinute + i.toLong()
            snapshot["sensor_$i"] = mapOf(m to WearSealedDisplayStore.Entry(100f + i, 0))
        }
        val tmpFile = File.createTempFile("wear_sealed_retention", ".bin")
        try {
            WearSealedDisplayStore.writeFile(tmpFile, snapshot)
            WearSealedDisplayStore.clearForTests()
            WearSealedDisplayStore.readFile(tmpFile)
            for (i in 1..4) {
                assertNull(WearSealedDisplayStore.lookup("SENSOR_$i", (recentBaseMinute + i.toLong()) * minuteMs))
            }
            for (i in 5..20) {
                val entry = WearSealedDisplayStore.lookup("SENSOR_$i", (recentBaseMinute + i.toLong()) * minuteMs)
                assertNotNull(entry)
                assertEquals(100f + i, entry!!.displayMgdl, 0.01f)
            }
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun coalescesDiskWritesAcrossNonFinalChunksUntilFinalChunk() {
        val minuteMs = 60_000L
        val baseMinute = 29_900_000L
        val nowMs = (baseMinute + 100L) * minuteMs
        val tmpFile = File.createTempFile("wear_sealed_coalesce", ".bin")
        try {
            WearSealedDisplayStore.fileOverrideForTests = tmpFile
            WearSealedDisplayStore.debounceMsForTests = TimeUnit.MINUTES.toMillis(1)

            // 10 intermediate backfill chunks mutate memory without rewriting the file per chunk.
            for (i in 0 until 10) {
                val m = baseMinute + i.toLong()
                WearSealedDisplayStore.applyChunk(
                    serial = serial,
                    fromMinute = m,
                    toMinute = m,
                    freezeEnabled = true,
                    sealedByMinute = mapOf(m to WearSealedDisplayStore.Entry(110f + i, 0)),
                    nowMs = nowMs,
                    persistNow = false,
                )
            }
            assertEquals(0, WearSealedDisplayStore.writeCountForTests)

            // Final chunk flushes all accumulated changes in a single atomic write.
            val finalMinute = baseMinute + 10L
            WearSealedDisplayStore.applyChunk(
                serial = serial,
                fromMinute = finalMinute,
                toMinute = finalMinute,
                freezeEnabled = true,
                sealedByMinute = mapOf(finalMinute to WearSealedDisplayStore.Entry(120f, 0)),
                nowMs = nowMs,
                persistNow = true,
            )
            WearSealedDisplayStore.awaitReadyWritesForTests()
            assertEquals(1, WearSealedDisplayStore.writeCountForTests)

            // Re-read from disk to confirm all 11 chunks' entries were persisted together.
            restoreFromDisk(tmpFile)
            for (i in 0..10) {
                assertEquals(110f + i, WearSealedDisplayStore.lookup(serial, (baseMinute + i) * minuteMs)!!.displayMgdl, 0.01f)
            }
        } finally {
            WearSealedDisplayStore.clearForTests()
            tmpFile.delete()
        }
    }

    @Test
    fun finalChunkWinsOverAnInFlightDebouncedSave() = withPausedDebouncedSave(
        whilePaused = {
            putSeal(serial, WearSealedDisplayStore.Entry(128.5f, 1), persistNow = true)
            assertEquals(WearSealedDisplayStore.Entry(128.5f, 1), lookupSeal(serial))
        },
        afterRestore = { assertEquals(WearSealedDisplayStore.Entry(128.5f, 1), lookupSeal(serial)) },
    )

    @Test
    fun sensorRemovalSurvivesAnInFlightSaveAndPreservesOtherSensors() {
        val otherSerial = "493008041"
        val otherEntry = WearSealedDisplayStore.Entry(132f, 1)
        withPausedDebouncedSave(
            whilePaused = {
                putSeal(otherSerial, otherEntry, persistNow = false)
                WearSealedDisplayStore.clearSensor(serial)
                assertNull(lookupSeal(serial))
                assertEquals(otherEntry, lookupSeal(otherSerial))
            },
            afterRestore = {
                assertNull(lookupSeal(serial))
                assertEquals(otherEntry, lookupSeal(otherSerial))
            },
        )
    }

    @Test
    fun freezeOffSurvivesAnInFlightSave() = withPausedDebouncedSave(
        whilePaused = {
            assertTrue(
                WearSealedDisplayStore.applyChunk(
                    serial = serial,
                    fromMinute = persistenceMinute,
                    toMinute = persistenceMinute,
                    freezeEnabled = false,
                    sealedByMinute = emptyMap(),
                    nowMs = persistenceMinute * minuteMs,
                    persistNow = true,
                )
            )
            assertNull(lookupSeal(serial))
        },
        afterRestore = { assertNull(lookupSeal(serial)) },
    )

    private fun withPausedDebouncedSave(whilePaused: () -> Unit, afterRestore: () -> Unit) {
        val file = File.createTempFile("wear_sealed_ordering", ".bin")
        val debounceStarted = CountDownLatch(1)
        val releaseDebounce = CountDownLatch(1)
        val writesStarted = AtomicInteger()
        try {
            WearSealedDisplayStore.fileOverrideForTests = file
            WearSealedDisplayStore.debounceMsForTests = 0L
            WearSealedDisplayStore.beforeWriteForTests = {
                if (writesStarted.incrementAndGet() == 1) {
                    debounceStarted.countDown()
                    check(releaseDebounce.await(10, TimeUnit.SECONDS)) { "Debounced write was not released" }
                }
            }

            putSeal(serial, WearSealedDisplayStore.Entry(110f, 0), persistNow = false)
            assertTrue("Debounced write did not start", debounceStarted.await(10, TimeUnit.SECONDS))
            // Hold the old snapshot before disk I/O. Mutations and lookups must complete
            // while it is blocked, and the next write must wait for the same worker.
            whilePaused()
            assertEquals(1, writesStarted.get())
            assertEquals(0, WearSealedDisplayStore.writeCountForTests)

            releaseDebounce.countDown()
            WearSealedDisplayStore.awaitReadyWritesForTests()
            assertEquals(2, WearSealedDisplayStore.writeCountForTests)
            assertTrue("Written store is missing or empty", file.length() > 0L)
            restoreFromDisk(file)
            afterRestore()
        } finally {
            releaseDebounce.countDown()
            WearSealedDisplayStore.clearForTests()
            file.delete()
        }
    }

    private fun putSeal(sensor: String, entry: WearSealedDisplayStore.Entry, persistNow: Boolean) {
        assertTrue(
            WearSealedDisplayStore.applyChunk(
                serial = sensor,
                fromMinute = persistenceMinute,
                toMinute = persistenceMinute,
                freezeEnabled = true,
                sealedByMinute = mapOf(persistenceMinute to entry),
                nowMs = persistenceMinute * minuteMs,
                persistNow = persistNow,
            )
        )
    }

    private fun lookupSeal(sensor: String): WearSealedDisplayStore.Entry? =
        WearSealedDisplayStore.lookup(sensor, persistenceMinute * minuteMs)

    private fun restoreFromDisk(file: File) {
        WearSealedDisplayStore.clearForTests(deleteFile = false)
        WearSealedDisplayStore.fileOverrideForTests = file
    }

    @Test
    fun pendingSealSyncCoalescesToEarliestAffectedTimestamp() {
        val nowSec = System.currentTimeMillis() / 1000L
        val twoHoursAgo = nowSec - 2L * 3600L
        val sixHoursAgo = nowSec - 6L * 3600L
        val oneHourAgo = nowSec - 3600L

        assertEquals(twoHoursAgo, WearSync2.recordPendingSealSync(twoHoursAgo))
        // Earlier invalidation widens the pending span.
        assertEquals(sixHoursAgo, WearSync2.recordPendingSealSync(sixHoursAgo))
        // Later invalidation does not shrink the pending span.
        assertEquals(sixHoursAgo, WearSync2.recordPendingSealSync(oneHourAgo))
        assertEquals(sixHoursAgo, WearSync2.pendingSealSyncFromSecForTests())
    }

    @Test
    fun sparseRepairPreservesSealsAtReadingsThePhoneDidNotSend() {
        val firstMinute = System.currentTimeMillis() / 60_000L - 60L
        val middleMinute = firstMinute + 1
        val lastMinute = firstMinute + 2
        val middleSeal = WearSealedDisplayStore.Entry(128.5f, 1)
        WearSealedDisplayStore.applyChunk(
            serial, firstMinute, lastMinute, true,
            mapOf(firstMinute to middleSeal, middleMinute to middleSeal),
        )
        val origin = firstMinute * 60L - 3600L
        val encoded = WearSync2.encodeChunk(
            serial, longArrayOf(firstMinute * 60 + 19, 1100, 900, lastMinute * 60 + 19, 1120, 920),
            0, 2, true, 0L, true, true, intArrayOf(0, 1320), byteArrayOf(-1, 0),
            sourceOrigin = origin, repairTicket = 72L,
        )
        val buf = ByteBuffer.wrap(encoded)
        val triplesStart = 5 + (buf.get(4).toInt() and 0xff)
        val trailers = WearSync2.decodeTrailers(buf, triplesStart + 32, 2)
        assertEquals(72L, trailers.repairTicket)
        assertEquals(origin, trailers.sourceOrigin)
        WearSync2.applySealedTrailerFromChunk(serial, buf, triplesStart, 2, trailers, sparse = true)

        assertNull(WearSealedDisplayStore.lookup(serial, firstMinute * 60_000L))
        assertEquals(middleSeal, WearSealedDisplayStore.lookup(serial, middleMinute * 60_000L))
        assertEquals(WearSealedDisplayStore.Entry(132f, 0), WearSealedDisplayStore.lookup(serial, lastMinute * 60_000L))

        WearSync2.applySealedTrailerFromChunk(serial, buf, triplesStart, 2, trailers)
        assertNull(WearSealedDisplayStore.lookup(serial, middleMinute * 60_000L))
        assertEquals(WearSealedDisplayStore.Entry(132f, 0), WearSealedDisplayStore.lookup(serial, lastMinute * 60_000L))
    }
}
