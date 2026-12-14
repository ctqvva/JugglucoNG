package tk.glucodata.drivers.futan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class FutanReplayRegressionTests {

    private val testKeyHex = "0102030405060708"
    private val testAesKey = FutanProtocol.deriveAesKey(ByteArray(8) { (it + 1).toByte() })
    private val baseEpochMs = 1_700_000_000_000L
    private val testK = 0.681f
    private val testB = 0.468f
    private val testP = FutanAlgorithm.VENDOR_P

    private fun loadCapturedFixture(): Pair<Int, List<FutanRawRecord>> {
        val stream = javaClass.getResourceAsStream("/futan/captured-replay-506.json")
            ?: throw AssertionError("captured-replay-506.json missing")
        val root = JSONObject(stream.bufferedReader().use { it.readText() })
        val advertisedLatest = root.getInt("advertisedLatestIndex")
        val arr = root.getJSONArray("records")
        val list = ArrayList<FutanRawRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val order = obj.getInt("order")
            val adcJson = obj.getJSONArray("adc")
            val adc = FloatArray(adcJson.length()) {
                kotlin.math.round(adcJson.getDouble(it).toFloat() * 100f).toInt() / 100f
            }
            val tempC = kotlin.math.round(obj.getDouble("temp").toFloat() * 100f).toInt() * 0.01f
            list += FutanRawRecord(
                record = FutanProtocol.FutanRecord(
                    order = order,
                    state = obj.getInt("state"),
                    battery = 100,
                    temperatureC = tempC,
                    adc = adc,
                    timestampMs = baseEpochMs + order * 300_000L,
                ),
                isHistory = obj.getBoolean("isHistory"),
            )
        }
        return advertisedLatest to list
    }

    private fun encryptRecord(record: FutanProtocol.FutanRecord): ByteArray {
        val plain = ByteArray(52)
        plain[0] = (record.order and 0xFF).toByte()
        plain[1] = ((record.order ushr 8) and 0xFF).toByte()
        plain[2] = (record.state and 0xFF).toByte()
        plain[3] = ((record.state ushr 8) and 0xFF).toByte()
        plain[4] = (record.battery and 0xFF).toByte()
        plain[5] = ((record.battery ushr 8) and 0xFF).toByte()
        val tempRaw = kotlin.math.round(record.temperatureC * 100f).toInt()
        plain[6] = (tempRaw and 0xFF).toByte()
        plain[7] = ((tempRaw ushr 8) and 0xFF).toByte()
        for (i in 0 until 20) {
            val rawAdc = kotlin.math.round(record.adc[i] * 100f).toInt()
            plain[8 + i * 2] = (rawAdc and 0xFF).toByte()
            plain[9 + i * 2] = ((rawAdc ushr 8) and 0xFF).toByte()
        }
        val tsSec = record.timestampMs / 1000L
        for (i in 0 until 4) {
            plain[48 + i] = ((tsSec ushr (8 * i)) and 0xFFL).toByte()
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(testAesKey, "AES"), IvParameterSpec(FutanProtocol.IV))
        return cipher.doFinal(plain)
    }

    private fun settings(sub: Int, vararg params: Int): FutanProtocol.Packet.Settings =
        FutanProtocol.Packet.Settings(sub, params.map { it.toByte() }.toByteArray())

    private class Harness {
        val algorithm = FutanAlgorithm()
        val ordered = FutanOrderedRecords(-1)
        val published = mutableListOf<Pair<Int, Float>>()
        val publishedLiveOrders = mutableListOf<Int>()
        val warmupProcessedOrders = mutableListOf<Int>()
        var persistedOrder = -1

        fun accept(raw: FutanRawRecord, k: Float, b: Float, p: Float): Boolean {
            val incomingOrder = raw.record.order
            ordered.buffer(raw)
            var incomingPublished = false
            while (true) {
                val ready = ordered.takeNextContiguous() ?: break
                val reading = FutanPublish.map(ready, k, b, p, algorithm)
                if (reading == null) {
                    ordered.fail(ready)
                    break
                }
                ordered.commit(ready.record.order)
                if (reading.isWarmup) {
                    warmupProcessedOrders += ready.record.order
                } else {
                    persistedOrder = maxOf(persistedOrder, ready.record.order)
                    published += ready.record.order to reading.mmol
                    if (!ready.isHistory) {
                        publishedLiveOrders += ready.record.order
                        if (ready.record.order == incomingOrder) incomingPublished = true
                    }
                }
            }
            return incomingPublished
        }
    }

    @Test
    fun captured506RecordsPaginateSeparateCursorsSuppressWarmupAndNeverSkipGap() {
        val (advertisedLatest, allRecords) = loadCapturedFixture()
        assertEquals(506, allRecords.size)
        assertEquals(869, advertisedLatest)
        val byOrder = allRecords.associateBy { it.record.order }
        val historyRecords = allRecords.filter { it.isHistory }
        val liveRecords = allRecords.filterNot { it.isHistory }
        assertEquals(450, historyRecords.size)
        assertEquals(56, liveRecords.size)

        val session = FutanSession("<SN>", testKeyHex, "<MAC>", baseEpochMs, -1)
        session.onConnected()
        session.onPacket(FutanProtocol.Packet.AuthOk)

        val harness = Harness()
        val requestedStarts = mutableListOf<Int>()

        // Sensor advertises latestIndex = 869 (0x0365), but only 0..449 are present in this capture
        var actions = session.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, advertisedLatest and 0xFF, advertisedLatest ushr 8))
        while (true) {
            val req = actions.filterIsInstance<FutanSession.Action.RequestHistory>().singleOrNull() ?: break
            requestedStarts += req.start
            val batch = (req.start until req.start + req.count).mapNotNull { byOrder[it]?.takeIf { r -> r.isHistory } }
            actions = session.onPacket(
                FutanProtocol.Packet.History(batch.map { encryptRecord(it.record) }, last = true),
            )
            actions.filterIsInstance<FutanSession.Action.Record>().forEach { rec ->
                harness.accept(FutanRawRecord(rec.value, rec.isHistory), testK, testB, testP)
            }
        }

        // Must paginate continuously across all 9 non-empty batches (0, 50, ..., 400) plus 1 empty probe at 450
        assertEquals(listOf(0, 50, 100, 150, 200, 250, 300, 350, 400, 450), requestedStarts)
        assertTrue(actions.any { it is FutanSession.Action.HistoryComplete })
        assertEquals((0..11).toList(), harness.warmupProcessedOrders)
        assertEquals(438, harness.published.size)
        assertEquals(12, harness.published.first().first)
        assertEquals(449, harness.published.last().first)
        assertEquals(449, harness.ordered.lastOrder())
        assertEquals(449, harness.persistedOrder)

        // Now deliver all 56 live records (870..930 with missing 450..869, 879, 884, 919..921)
        // Without handling GapUnrecoverable yet, observe that the session tries MAX_GAP_REQUEST_ATTEMPTS
        // and only declares 450..869 unrecoverable once the sensor exhausts empty completed replies.
        val gapRequests = mutableListOf<Int>()
        val unrecoverableGaps = mutableListOf<FutanSession.Action.GapUnrecoverable>()
        for (live in liveRecords) {
            val liveActions = session.onPacket(FutanProtocol.Packet.Realtime(encryptRecord(live.record)))
            liveActions.filterIsInstance<FutanSession.Action.Record>().forEach { rec ->
                val accepted = harness.accept(FutanRawRecord(rec.value, rec.isHistory), testK, testB, testP)
                assertFalse("live order ${rec.value.order} must not publish across missing 450..869 gap", accepted)
                val missing = harness.ordered.missingRange()
                if (missing != null) {
                    val recovery = session.requestMissingHistory(missing.first, missing.last)
                    recovery.filterIsInstance<FutanSession.Action.RequestHistory>().forEach { gapReq ->
                        gapRequests += gapReq.start
                        // Simulate sensor still unable to provide 450..869
                        val reply = session.onPacket(FutanProtocol.Packet.History(emptyList(), last = true))
                        unrecoverableGaps += reply.filterIsInstance<FutanSession.Action.GapUnrecoverable>()
                    }
                }
            }
        }

        // Cursors stay cleanly separated: received=930, processed=449, persisted=449, gap=450..869
        assertEquals(930, session.receivedOrder)
        assertEquals(449, harness.ordered.lastOrder())
        assertEquals(449, harness.persistedOrder)
        assertEquals(450..869, harness.ordered.missingRange())
        assertEquals(56, harness.ordered.pendingCount())
        assertEquals(listOf(450, 450, 450), gapRequests)
        // An empty completion only proves the requested 50-order window absent; the rest of the
        // gap is probed by a later recovery request instead of being skipped in one declaration.
        assertEquals(listOf(FutanSession.Action.GapUnrecoverable(450, 499)), unrecoverableGaps)
        assertTrue("flush must never skip unresolved gap", harness.ordered.flush().isEmpty())

        // Applying the full sensor-confirmed gap 450..869 unblocks buffered 870..878 cleanly
        // and stops cleanly at the next gap (879..879)!
        assertTrue(harness.ordered.markGapUnrecoverable(450, 869))
        while (true) {
            val next = harness.ordered.takeNextContiguous() ?: break
            val reading = FutanPublish.map(next, testK, testB, testP, harness.algorithm)!!
            harness.ordered.commit(next.record.order)
            harness.persistedOrder = maxOf(harness.persistedOrder, next.record.order)
            harness.published += next.record.order to reading.mmol
        }
        assertEquals(878, harness.ordered.lastOrder())
        assertEquals(879..879, harness.ordered.missingRange())
    }

    @Test
    fun reconnectAndDuplicateBatchesMatchUnbrokenContiguousReplay() {
        val (_, allRecords) = loadCapturedFixture()
        val history = allRecords.filter { it.isHistory }
        assertEquals(450, history.size)

        // Baseline unbroken replay 0..449
        val baseline = Harness()
        history.forEach { baseline.accept(it, testK, testB, testP) }
        assertEquals(438, baseline.published.size)

        // Split across reconnect at order 199, inject duplicate history batches 0..49 and 150..199,
        // plus buffered live copy of order 449 arriving before history 448.
        val resumed = Harness()
        // Connection 1: 0..199
        val session1 = FutanSession("<SN>", testKeyHex, "<MAC>", baseEpochMs, -1)
        session1.onConnected()
        session1.onPacket(FutanProtocol.Packet.AuthOk)
        session1.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 449 and 0xFF, 449 ushr 8))
        for (start in listOf(0, 50, 100, 150)) {
            val batch = history.subList(start, start + 50)
            val acts = session1.onPacket(FutanProtocol.Packet.History(batch.map { encryptRecord(it.record) }, last = true))
            acts.filterIsInstance<FutanSession.Action.Record>().forEach { rec ->
                resumed.accept(FutanRawRecord(rec.value, rec.isHistory), testK, testB, testP)
            }
        }
        assertEquals(199, resumed.ordered.lastOrder())

        // Duplicate replay of 0..49 and 150..199 must be ignored completely
        for (dup in history.subList(0, 50) + history.subList(150, 200)) {
            assertFalse(resumed.accept(dup, testK, testB, testP))
        }
        assertEquals(199, resumed.ordered.lastOrder())

        // Connection 2 seeded from processedOrder = 199
        val session2 = FutanSession("<SN>", testKeyHex, "<MAC>", baseEpochMs, resumed.ordered.lastOrder())
        session2.onConnected()
        session2.onPacket(FutanProtocol.Packet.AuthOk)
        val firstReq = session2.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 449 and 0xFF, 449 ushr 8))
            .filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(200, firstReq.start)

        // Deliver 200..447
        for (start in listOf(200, 250, 300, 350, 400)) {
            val end = minOf(start + 50, 448)
            val batch = history.subList(start, end)
            val acts = session2.onPacket(FutanProtocol.Packet.History(batch.map { encryptRecord(it.record) }, last = true))
            acts.filterIsInstance<FutanSession.Action.Record>().forEach { rec ->
                resumed.accept(FutanRawRecord(rec.value, rec.isHistory), testK, testB, testP)
            }
        }
        assertEquals(447, resumed.ordered.lastOrder())

        // Live 449 arrives ahead of history 448 (1-record gap)
        val live449 = history[449].copy(isHistory = false)
        assertFalse(resumed.accept(live449, testK, testB, testP))
        assertEquals(448..448, resumed.ordered.missingRange())
        // Duplicate history 449 must not overwrite buffered live 449
        assertFalse(resumed.accept(history[449], testK, testB, testP))

        // History 448 fills the gap -> MUST immediately drain BOTH 448 AND live 449 (no starvation!)
        resumed.accept(history[448], testK, testB, testP)
        assertEquals(449, resumed.ordered.lastOrder())
        assertEquals(449, resumed.persistedOrder)
        assertNull(resumed.ordered.missingRange())
        assertEquals(listOf(449), resumed.publishedLiveOrders)

        // Bit-identical outputs to unbroken contiguous replay
        assertEquals(baseline.published.size, resumed.published.size)
        for (i in baseline.published.indices) {
            assertEquals("order mismatch at $i", baseline.published[i].first, resumed.published[i].first)
            assertEquals("glucose mismatch at order ${baseline.published[i].first}", baseline.published[i].second, resumed.published[i].second, 0f)
        }
    }
}
