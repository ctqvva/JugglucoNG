package tk.glucodata

import java.io.File
import java.nio.ByteBuffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership

class WearEstimateSyncTests {

    private val serial = "CB123412750817"
    private lateinit var storeFile: File

    @Before
    fun setUp() {
        storeFile = File.createTempFile("wear_estimate_history_test", ".bin").apply { delete() }
        WearEstimateHistoryStore.fileOverrideForTests = storeFile
        WearEstimateHistoryStore.clearForTests()
    }

    @After
    fun tearDown() {
        WearEstimateHistoryStore.clearForTests()
        WearEstimateHistoryStore.fileOverrideForTests = null
        storeFile.delete()
    }

    @Test
    fun wearEstimateStoreRoundTripsDiskDeduplicatesPrunesAuthoritativeAndPreservesLocal() {
        val minuteMs = 60_000L
        val baseMs = (System.currentTimeMillis() / minuteMs - 10L) * minuteMs

        // Record sibling 15s estimates within one clock minute.
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 15_000L, 120.5f))
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 30_000L, 123.0f))
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 45_000L, 126.5f))
        // Near-duplicate within <5s replaces +30s rather than multiplying rows.
        assertTrue(WearEstimateHistoryStore.record(serial, baseMs + 32_000L, 124.0f))

        val initial = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 15_000L, baseMs + 32_000L, baseMs + 45_000L), initial.map { it.timestampMs })
        assertEquals(124.0f, initial[1].valueMgdl, 0.01f)

        // Rapid 15-second updates must coalesce off the caller thread (no synchronous disk writes).
        assertEquals(0, WearEstimateHistoryStore.writeCountForTests)

        // Authoritative pruning removes estimates within <5s while keeping siblings >=5s away.
        assertTrue(WearEstimateHistoryStore.pruneNear(serial, longArrayOf(baseMs + 14_000L)))
        val afterPrune = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 32_000L, baseMs + 45_000L), afterPrune.map { it.timestampMs })
        assertEquals(0, WearEstimateHistoryStore.writeCountForTests)

        // Explicit flush persists once, and disk reload preserves remaining sub-minute estimates.
        WearEstimateHistoryStore.flushForTests()
        assertEquals(1, WearEstimateHistoryStore.writeCountForTests)
        val loadedField = WearEstimateHistoryStore::class.java.getDeclaredField("loaded").apply { isAccessible = true }
        val bySensorField = WearEstimateHistoryStore::class.java.getDeclaredField("bySensor").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (bySensorField.get(WearEstimateHistoryStore) as MutableMap<*, *>).clear()
        loadedField.setBoolean(WearEstimateHistoryStore, false)

        val reloaded = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 32_000L, baseMs + 45_000L), reloaded.map { it.timestampMs })
        assertEquals(124.0f, reloaded[0].valueMgdl, 0.01f)
        assertEquals(126.5f, reloaded[1].valueMgdl, 0.01f)

        // Batch ingest with preserveExistingLocal=true protects local watch estimates and skips authoritative collisions.
        WearEstimateHistoryStore.recordBatch(
            serial = serial,
            entries = listOf(
                WearEstimateHistoryStore.Entry(baseMs + 32_000L, 99.0f), // collides with existing local
                WearEstimateHistoryStore.Entry(baseMs + 60_000L, 130.0f), // collides with auth timestamp below
                WearEstimateHistoryStore.Entry(baseMs + 75_000L, 132.5f), // accepted new estimate
            ),
            authoritativeTimestampsMs = longArrayOf(baseMs + 60_000L),
            preserveExistingLocal = true,
            persistNow = false,
        )
        val afterBatch = WearEstimateHistoryStore.getSince(serial, baseMs)
        assertEquals(listOf(baseMs + 32_000L, baseMs + 45_000L, baseMs + 75_000L), afterBatch.map { it.timestampMs })
        assertEquals(124.0f, afterBatch[0].valueMgdl, 0.01f)
        assertEquals(132.5f, afterBatch[2].valueMgdl, 0.01f)
        assertEquals(baseMs + 75_000L, WearEstimateHistoryStore.getLatest(serial)!!.timestampMs)
    }

    @Test
    fun deferredWearChunksRequestOnePeerReplayAfterDrainingBoundedBacklog() {
        var writable = false
        var peerReplays = 0
        val imports = mutableListOf<Int>()
        val chunks = DeferredWearHistoryChunks(
            ingest = { data, _ ->
                if (writable) imports += data.single().toInt()
                writable
            },
            replayFromPeer = { peerReplays++ },
            byteLimit = 2,
        )
        for (marker in 1..4) assertFalse(chunks.offer("sensor", byteArrayOf(marker.toByte()), "peer"))
        assertFalse(chunks.drain())
        assertTrue(imports.isEmpty())
        assertEquals(0, peerReplays)
        writable = true
        assertTrue(chunks.drain())
        assertEquals(listOf(1, 2), imports)
        assertEquals(1, peerReplays)
        assertTrue(chunks.drain())
        assertEquals(1, peerReplays)
    }

    @Test
    fun removingAliasDiscardsDeferredPacketsAndReplayBeforeIdentityRetires() {
        var aliasesAvailable = true
        var writable = false
        var peerReplays = 0
        val imports = mutableListOf<Int>()
        val chunks = DeferredWearHistoryChunks(
            ingest = { data, _ ->
                if (writable) imports += data.single().toInt()
                writable
            },
            replayFromPeer = { peerReplays++ },
            sameSensor = { a, b -> aliasesAvailable && setOf(a, b) == setOf("full", "short") },
            canReplayUnretained = { writable },
            byteLimit = 2,
        )
        assertFalse(chunks.offer("short", byteArrayOf(1), "peer"))
        assertFalse(chunks.offer("full", byteArrayOf(2), "peer"))
        assertFalse(chunks.offer("full", byteArrayOf(3), "peer")) // removed lane overflowed
        assertFalse(chunks.offer("other", byteArrayOf(4), "peer")) // same global budget
        repeat(61) { assertFalse(chunks.drain()) }
        assertEquals(0, peerReplays)
        chunks.discardSensor("full")
        aliasesAvailable = false
        repeat(61) { assertFalse(chunks.drain()) }
        assertTrue(imports.isEmpty())

        writable = true
        assertTrue(chunks.drain())
        assertTrue(imports.isEmpty()) // no removed bytes can come back after the tombstone
        assertEquals(1, peerReplays) // only the other sensor's unretained packet
        assertTrue(chunks.offer("other", byteArrayOf(4), "peer"))
        assertEquals(listOf(4), imports)
    }

    @Test
    fun removedOverflowLaneDoesNotRequestPeerReplayAfterRecovery() {
        var peerReplays = 0
        val chunks = DeferredWearHistoryChunks(
            ingest = { _, _ -> false },
            replayFromPeer = { peerReplays++ },
            byteLimit = 1,
        )
        assertFalse(chunks.offer("removed", byteArrayOf(1), "peer"))
        assertFalse(chunks.offer("removed", byteArrayOf(2), "peer"))
        chunks.discardSensor("removed")
        assertTrue(chunks.drain())
        assertEquals(0, peerReplays)
    }

    @Test
    fun failedEstimateWriteLeavesDirtyStateForAnUnchangedReplay() {
        val timestamp = (System.currentTimeMillis() / 1000L - 60) * 1000L
        val older = WearEstimateHistoryStore.Entry(timestamp - 15_000L, 119f)
        val newer = WearEstimateHistoryStore.Entry(timestamp, 128f)
        assertTrue(WearEstimateHistoryStore.recordBatch(serial, listOf(older)))
        assertTrue(WearEstimateHistoryStore.flushBlocking())
        val originalBytes = storeFile.readBytes()

        val tempPath = File(storeFile.parentFile, "${storeFile.name}.tmp")
        assertTrue(tempPath.mkdir())
        try {
            assertTrue(WearEstimateHistoryStore.recordBatch(serial, listOf(newer)))
            assertFalse(WearEstimateHistoryStore.flushBlocking())
            assertEquals(1, WearEstimateHistoryStore.writeCountForTests)
            assertTrue(originalBytes.contentEquals(storeFile.readBytes()))
            assertFalse(WearEstimateHistoryStore.recordBatch(serial, listOf(newer)))
        } finally {
            tempPath.delete()
        }

        assertTrue(WearEstimateHistoryStore.flushBlocking())
        assertEquals(2, WearEstimateHistoryStore.writeCountForTests)
        assertFalse(originalBytes.contentEquals(storeFile.readBytes()))
    }

    @Test
    fun interruptedHighDensitySyncResumesFromNativeCursorWithoutSkippingEstimates() {
        // 23h20m of steady 5-minute authoritative readings (280) and 15-second estimates (5,320),
        // strictly inside the 24h WearEstimateHistoryStore retention horizon.
        val authCountTotal = 280
        val baseSec = (System.currentTimeMillis() / 300_000L - authCountTotal.toLong()) * 300L
        val authTimesSec = LongArray(authCountTotal) { idx -> baseSec + idx * 300L }
        val estTimesList = ArrayList<Long>(authCountTotal * 19)
        for (idx in 0 until authCountTotal) {
            val anchor = authTimesSec[idx]
            for (step in 1..19) {
                estTimesList.add(anchor + step * 15L)
            }
        }
        val estTimesSec = estTimesList.toLongArray()

        val fullPlans = WearSync2.buildChunkPlans(authTimesSec, estTimesSec)
        assertTrue("24h 15s stream must span multiple chunks", fullPlans.size >= 15)

        // Lockstep chronological invariant: no chunk sends an authoritative reading past an unsent estimate.
        for ((chunkIdx, plan) in fullPlans.withIndex()) {
            assertTrue(plan.authCount <= 360)
            assertTrue(plan.estCount <= 360)
            val nextEstIndex = plan.estOffset + plan.estCount
            if (plan.authCount > 0 && nextEstIndex < estTimesSec.size) {
                val maxAuthSent = authTimesSec[plan.authOffset + plan.authCount - 1]
                val firstUnsentEst = estTimesSec[nextEstIndex]
                assertTrue(
                    "chunk $chunkIdx sent authoritative $maxAuthSent ahead of unsent estimate $firstUnsentEst",
                    maxAuthSent <= firstUnsentEst,
                )
            }
        }

        // Simulate link drops after chunk 0, chunk 3, and chunk 10; verify routine reconnect
        // (fromSec = lastAuthSec - 15m overlap, no extra persistent cursor) recovers 100% of
        // authoritative readings and 100% of estimates with idempotent duplicate overlap.
        val incrementalOverlapSec = 15L * 60L
        for (dropAfterChunk in listOf(0, 3, 10)) {
            WearEstimateHistoryStore.clearForTests()
            val receivedAuth = LinkedHashSet<Long>()

            fun deliverRange(fromSec: Long, stopAfterChunk: Int?) {
                val sliceAuth = authTimesSec.filter { it >= fromSec }.toLongArray()
                val sliceEst = estTimesSec.filter { it >= fromSec }.toLongArray()
                val plans = WearSync2.buildChunkPlans(sliceAuth, sliceEst)
                for ((idx, plan) in plans.withIndex()) {
                    val authStampsMs = LongArray(plan.authCount) { i ->
                        val sec = sliceAuth[plan.authOffset + i]
                        receivedAuth.add(sec)
                        sec * 1000L
                    }
                    val estEntries = List(plan.estCount) { i ->
                        val sec = sliceEst[plan.estOffset + i]
                        WearEstimateHistoryStore.Entry(sec * 1000L, 115f + (i % 20) * 0.5f, 0f)
                    }
                    WearEstimateHistoryStore.recordBatch(
                        serial = serial,
                        entries = estEntries,
                        authoritativeTimestampsMs = authStampsMs,
                        preserveExistingLocal = false,
                        persistNow = false,
                    )
                    if (stopAfterChunk != null && idx == stopAfterChunk) break
                }
            }

            // Initial transfer drops mid-flight.
            deliverRange(fromSec = baseSec, stopAfterChunk = dropAfterChunk)
            assertTrue("partial transfer must have received some authoritative rows", receivedAuth.isNotEmpty())
            assertTrue("partial transfer must not have received all estimates yet",
                WearEstimateHistoryStore.getSince(serial, baseSec * 1000L).size < estTimesSec.size)

            // Routine reconnect resumes from latest native authoritative timestamp minus 15m overlap.
            val resumeFromSec = (receivedAuth.max() - incrementalOverlapSec).coerceAtLeast(baseSec)
            deliverRange(fromSec = resumeFromSec, stopAfterChunk = null)

            // Also deliver a duplicate tail push to verify idempotence.
            deliverRange(fromSec = authTimesSec.last() - 8L * 60L, stopAfterChunk = null)

            assertEquals("all authoritative rows must be recovered after drop@$dropAfterChunk",
                authTimesSec.toList(), receivedAuth.sorted())
            val storedEstSecs = WearEstimateHistoryStore.getSince(serial, baseSec * 1000L)
                .map { it.timestampMs / 1000L }
            assertEquals("all 5,472 estimates must be recovered without gaps after drop@$dropAfterChunk",
                estTimesSec.toList(), storedEstSecs)
        }

        // Estimate-only gap >360 estimates before a later authoritative reading keeps authCount=0 first
        // so native cursor does not jump ahead of unsent estimates, and marks lastAuthChunk final for older peers.
        val gapEstTimes = LongArray(400) { i -> baseSec + i * 15L }
        val laterAuthTimes = longArrayOf(baseSec + 420L * 15L)
        val gapPlans = WearSync2.buildChunkPlans(laterAuthTimes, gapEstTimes)
        assertEquals(2, gapPlans.size)
        assertEquals(0, gapPlans[0].authCount)
        assertEquals(360, gapPlans[0].estCount)
        assertFalse(gapPlans[0].final)
        assertEquals(1, gapPlans[1].authCount)
        assertEquals(40, gapPlans[1].estCount)
        assertTrue(gapPlans[1].final)

        // Older-peer compatibility: when trailing estimate-only chunks follow the last authoritative chunk,
        // the last authoritative chunk still carries final=true so older watches persist sealed metadata.
        val earlyAuth = longArrayOf(baseSec)
        val trailingEst = LongArray(400) { i -> baseSec + (i + 1) * 15L }
        val trailingPlans = WearSync2.buildChunkPlans(earlyAuth, trailingEst)
        assertEquals(2, trailingPlans.size)
        assertEquals(1, trailingPlans[0].authCount)
        assertTrue("last authoritative chunk must be marked final for older peers", trailingPlans[0].final)
        assertEquals(0, trailingPlans[1].authCount)
        assertEquals(40, trailingPlans[1].estCount)
        assertTrue(trailingPlans[1].final)
    }

    @Test
    fun currentGlucoseSourcePreferFresherEstimateEnforcesAuthoritativePrecedence() {
        val t0 = 1_795_000_020_000L
        fun snap(timeMs: Long, value: Float, source: String) = CurrentGlucoseSource.Snapshot(
            timeMillis = timeMs,
            valueText = "",
            numericValue = value,
            rawNumericValue = Float.NaN,
            rate = Float.NaN,
            sensorId = serial,
            sensorGen = 0,
            index = 0,
            source = source,
        )
        val auth = snap(t0, 120f, "native")

        // Estimate within <5s of authoritative loses to authoritative.
        assertEquals(auth, CurrentGlucoseSource.preferFresherEstimate(auth, snap(t0 + 4_999L, 125f, GlucoseReadingSource.SENSOR_ESTIMATE)))
        // Older estimate loses to authoritative.
        assertEquals(auth, CurrentGlucoseSource.preferFresherEstimate(auth, snap(t0 - 15_000L, 118f, GlucoseReadingSource.SENSOR_ESTIMATE)))
        // Estimate >= 5s newer wins and keeps SENSOR_ESTIMATE provenance.
        val freshEst = snap(t0 + 15_000L, 128f, GlucoseReadingSource.SENSOR_ESTIMATE)
        val chosen = CurrentGlucoseSource.preferFresherEstimate(auth, freshEst)
        assertEquals(freshEst, chosen)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, chosen!!.source)
        // Null authoritative falls back to fresh estimate; null estimate returns authoritative.
        assertEquals(freshEst, CurrentGlucoseSource.preferFresherEstimate(null, freshEst))
        assertEquals(auth, CurrentGlucoseSource.preferFresherEstimate(auth, null))
    }

    @Test
    fun wearSync2EncodesAndDecodesEstimateTrailerBackwardCompatibly() {
        val baseSec = 1_795_000_020L
        val authTriples = longArrayOf(
            baseSec, 1100L, 0L,
            baseSec + 300L, 1180L, 0L,
        )
        val estimates = listOf(
            WearSync2.EstimateWireEntry(baseSec + 15L, 1115, 0),
            WearSync2.EstimateWireEntry(baseSec + 30L, 1130, 0),
            WearSync2.EstimateWireEntry(baseSec + 45L, 1145, 0),
        )
        val encoded = WearSync2.encodeChunk(
            serial = serial,
            triples = authTriples,
            offset = 0,
            count = 2,
            final = true,
            libre3Grid = 1_794_900_000L,
            includeSealedTrailer = true,
            freezeEnabled = true,
            sealedMgdl10 = intArrayOf(1120, 0),
            sealedViewModes = byteArrayOf(0, -1),
            estimates = estimates,
        )

        val buf = ByteBuffer.wrap(encoded)
        assertEquals(1, buf.get().toInt())
        assertEquals(1, buf.get().toInt())
        val count = buf.short.toInt() and 0xFFFF
        // Older peers only read the 2 authoritative triples; estimates never enter main triples.
        assertEquals(2, count)
        val serialLen = buf.get().toInt() and 0xFF
        buf.position(buf.position() + serialLen)
        val trailerAt = buf.position() + count * 16
        assertEquals(0x4C33475A, buf.getInt(trailerAt))

        val decoded = WearSync2.decodeTrailers(buf, trailerAt, count)
        assertEquals(1_794_900_000L, decoded.libre3Grid)
        assertTrue(decoded.hasSealedTrailer)
        assertTrue(decoded.freezeEnabled)
        assertEquals(1, decoded.sealedEntries.size)
        assertTrue(decoded.hasEstimateTrailer)
        assertEquals(estimates, decoded.estimateEntries)

        // Full 5-trailer ordering check: L3GZ -> SDV1 -> ORG1 -> HRT1 -> EST1 so peers on
        // main without EST1 still decode L3GZ, SDV1, ORG1, and HRT1 before stopping at EST1.
        val sourceOriginSec = baseSec - 3600L
        val repairTicket = 0x1122334455667788L
        val fiveTrailerChunk = WearSync2.encodeChunk(
            serial = serial,
            triples = authTriples,
            offset = 0,
            count = 2,
            final = true,
            libre3Grid = 1_794_900_000L,
            includeSealedTrailer = true,
            freezeEnabled = true,
            sealedMgdl10 = intArrayOf(1120, 0),
            sealedViewModes = byteArrayOf(0, -1),
            sourceOrigin = sourceOriginSec,
            repairTicket = repairTicket,
            advertiseRepair = true,
            estimates = estimates,
        )
        val fullBuf = ByteBuffer.wrap(fiveTrailerChunk)
        fullBuf.get(); fullBuf.get()
        val fullCount = fullBuf.short.toInt() and 0xFFFF
        val fullSerialLen = fullBuf.get().toInt() and 0xFF
        val fullTrailerAt = fullBuf.position() + fullSerialLen + fullCount * 16
        // Verify exact trailer magic sequence: L3GZ (12B), SDV1 (7 + 1*7 = 14B), ORG1 (12B), HRT1 (12B), EST1
        assertEquals(0x4C33475A, fullBuf.getInt(fullTrailerAt)) // L3GZ
        assertEquals(0x53445631, fullBuf.getInt(fullTrailerAt + 12)) // SDV1
        assertEquals(0x4F524731, fullBuf.getInt(fullTrailerAt + 26)) // ORG1
        assertEquals(0x48525431, fullBuf.getInt(fullTrailerAt + 38)) // HRT1
        assertEquals(0x45535431, fullBuf.getInt(fullTrailerAt + 50)) // EST1
        val decodedFive = WearSync2.decodeTrailers(fullBuf, fullTrailerAt, fullCount)
        assertEquals(1_794_900_000L, decodedFive.libre3Grid)
        assertTrue(decodedFive.hasSealedTrailer)
        assertEquals(sourceOriginSec, decodedFive.sourceOrigin)
        assertEquals(repairTicket, decodedFive.repairTicket)
        assertTrue(decodedFive.hasEstimateTrailer)
        assertEquals(estimates, decodedFive.estimateEntries)

        // Estimate-only chunk carries count=0 so older peers ignore it cleanly while new peers decode EST1.
        val estOnly = WearSync2.encodeChunk(
            serial = serial,
            triples = LongArray(0),
            offset = 0,
            count = 0,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = false,
            freezeEnabled = false,
            sealedMgdl10 = null,
            sealedViewModes = null,
            estimates = estimates,
        )
        val estBuf = ByteBuffer.wrap(estOnly)
        estBuf.get(); estBuf.get()
        val estMainCount = estBuf.short.toInt() and 0xFFFF
        assertEquals(0, estMainCount)
        val estSerialLen = estBuf.get().toInt() and 0xFF
        val estTrailerAt = estBuf.position() + estSerialLen
        val decodedEstOnly = WearSync2.decodeTrailers(estBuf, estTrailerAt, estMainCount)
        assertFalse(decodedEstOnly.hasSealedTrailer)
        assertTrue(decodedEstOnly.hasEstimateTrailer)
        assertEquals(estimates, decodedEstOnly.estimateEntries)
    }

    @Test
    fun chartModelPreservesDistinctSiblingEstimatesAndExcludesThemFromPresentedMainValues() {
        val minute0 = 1_795_000_020_000L
        val minute1 = minute0 + 60_000L
        val authPoint = GlucosePoint(minute0 + 40_000L, 120f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR
            sealedDisplayValue = 124f
            sealedDisplayViewMode = 0
        }
        val estBeforeAuthSameMinute = GlucosePoint(minute0 + 15_000L, 135f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR_ESTIMATE
            // Even if a minute-keyed seal were defensively present, estimates must ignore it.
            sealedDisplayValue = 124f
            sealedDisplayViewMode = 0
        }
        val estSiblingA = GlucosePoint(minute1 + 15_000L, 138f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR_ESTIMATE
        }
        val estSiblingB = GlucosePoint(minute1 + 30_000L, 141f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR_ESTIMATE
        }
        val estUnsealedAuth = GlucosePoint(minute1 + 45_000L, 144f, 0f).apply {
            sensorSerial = serial
            source = GlucoseReadingSource.SENSOR
        }

        val model = HistoryChartModelBuilder.build(
            inputs = listOf(
                HistoryChartModelBuilder.SeriesInput(
                    sensorId = serial,
                    isPrimary = true,
                    viewMode = 0,
                    colorArgb = 0xFF00AAFF.toInt(),
                    points = listOf(estBeforeAuthSameMinute, authPoint, estSiblingA, estSiblingB, estUnsealedAuth),
                ),
            ),
            ownership = MainSensorOwnership.NONE,
            calibration = { _, _, _, _ -> null },
        )

        val drawn = model.primary!!.runs.flatMap { it.points }
        assertEquals(listOf(135f, 124f, 138f, 141f, 144f), drawn.map { it.value })
        assertEquals(listOf(true, false, true, true, false), drawn.map { it.isEstimate })

        // presentedMainValues skips estimates (never letting estSiblingA hijack minute1 before estUnsealedAuth)
        // and skips fromRecord (authPoint at minute0), so only unsealed authoritative minute1 (144f) is presented.
        val presented = model.presentedMainValues(minute0, minute1 + 60_000L)
        assertEquals(1, presented.size)
        assertEquals(MainSensorOwnership.minuteOf(minute1), presented[0].minuteMs)
        assertEquals(144f, presented[0].value, 0.01f)
    }
}
