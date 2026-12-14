package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class FutanSessionTests {

    private val keyHex = "0102030405060708"

    private fun session(lastIndex: Int = 0, key: String = keyHex) =
        FutanSession("<SN>", key, "<BLE MAC>", 1_700_000_000_000L, lastIndex)

    private fun settings(sub: Int, vararg params: Int): FutanProtocol.Packet.Settings =
        FutanProtocol.Packet.Settings(sub, params.map { it.toByte() }.toByteArray())

    private fun writes(actions: List<FutanSession.Action>): List<FutanSession.Action.Write> =
        actions.filterIsInstance<FutanSession.Action.Write>()

    private fun subWrite(actions: List<FutanSession.Action>, sub: Int): Boolean =
        writes(actions).any { it.target == FutanSession.Target.SETTINGS && it.bytes[3] == sub.toByte() }

    private fun encryptedRecord(order: Int): ByteArray {
        val record = ByteArray(52)
        record[0] = (order and 0xFF).toByte()
        record[1] = ((order ushr 8) and 0xFF).toByte()
        record[4] = 88
        record[48] = 0x00
        record[49] = 0xF1.toByte()
        record[50] = 0x53.toByte()
        record[51] = 0x65.toByte()
        val key = FutanProtocol.deriveAesKey(ByteArray(8) { (it + 1).toByte() })
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(FutanProtocol.IV))
        return cipher.doFinal(record)
    }

    @Test
    fun invalidAuthKeyNeverWrites() {
        val s = session(key = "")
        assertEquals(listOf(FutanSession.Action.Status("invalid auth key")), s.onConnected())
        assertTrue(s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(1))).isEmpty())
    }

    @Test
    fun dataPacketsRequireAuthorization() {
        val s = session()
        assertTrue(s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(1))).isEmpty())
        assertTrue(
            s.onPacket(FutanProtocol.Packet.History(listOf(encryptedRecord(1)), last = true))
                .filterIsInstance<FutanSession.Action.Record>().isEmpty(),
        )
        s.onPacket(FutanProtocol.Packet.AuthFailed(1))
        assertTrue(s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(1))).isEmpty())
    }

    @Test
    fun shortSettingsFramesDoNotAdvanceHandshake() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX))).isEmpty())
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_BATTERY))).isEmpty())
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_READY_TIME, 10))).isEmpty())
    }

    @Test
    fun realtimeDoesNotAdvanceTheHistoryCursor() {
        val s = session(lastIndex = 10)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(500)))
        val request = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 600, 0))
            .filterIsInstance<FutanSession.Action.RequestHistory>()
            .single()
        assertEquals(11, request.start)
    }

    @Test
    fun authFrameIsFirstAction() {
        val actions = session().onConnected()
        assertEquals(1, actions.size)
        val write = actions.first() as FutanSession.Action.Write
        assertEquals(FutanSession.Target.AUTH, write.target)
        assertEquals(0x2A.toByte(), write.bytes[2])
    }

    @Test
    fun handshakeFollowsVendorSubcodeOrder() {
        val s = session()
        assertTrue(subWrite(s.onPacket(FutanProtocol.Packet.AuthOk), FutanProtocol.SUB_SN))
        assertTrue(s.isAuthorized)
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_SN, 0, 0, 0, 0, 0, 0, 0, 0)), FutanProtocol.SUB_MAX_INDEX))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX, 50, 0)), FutanProtocol.SUB_BATTERY))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_BATTERY, 88)), FutanProtocol.SUB_STATE))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_STATE, 1)), FutanProtocol.SUB_ACTIVATION_TIME))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_ACTIVATION_TIME, 0, 0, 0, 0)), FutanProtocol.SUB_READY_TIME))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_READY_TIME, 10, 0)), FutanProtocol.SUB_LATEST_INDEX))
    }

    @Test
    fun authFailureStopsHandshake() {
        val s = session()
        val actions = s.onPacket(FutanProtocol.Packet.AuthFailed(1))
        assertFalse(s.isAuthorized)
        assertTrue(writes(actions).isEmpty())
        assertTrue(actions.any { it is FutanSession.Action.Status })
    }

    @Test
    fun settingsBatteryAndActivationAreParsed() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val battery = s.onPacket(settings(FutanProtocol.SUB_BATTERY, 73))
        assertTrue(battery.any { it is FutanSession.Action.Battery && it.percent == 73 })
        s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX, 50, 0))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_BATTERY, 73)), FutanProtocol.SUB_STATE))
    }

    @Test
    fun historyCursorAdvancesAndCompletes() {
        val s = session(lastIndex = 10)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val latest = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 12, 0))
        val request = latest.filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(11, request.start)
        assertEquals(FutanSession.HISTORY_COUNT, request.count)

        val first = s.onPacket(
            FutanProtocol.Packet.History(listOf(encryptedRecord(11), encryptedRecord(12)), last = false),
        )
        val records = first.filterIsInstance<FutanSession.Action.Record>()
        assertEquals(2, records.size)
        assertTrue(records.all { it.isHistory })
        assertFalse(first.any { it is FutanSession.Action.HistoryComplete })

        val last = s.onPacket(FutanProtocol.Packet.History(listOf(encryptedRecord(13)), last = true))
        assertTrue(last.any { it is FutanSession.Action.HistoryComplete })
        assertEquals(13, s.lastIndex)
    }

    @Test
    fun dirtyOrderDoesNotAdvanceCursor() {
        val s = session(lastIndex = 5)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val actions = s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(4044)))
        assertTrue(actions.filterIsInstance<FutanSession.Action.Record>().isEmpty())
        assertEquals(5, s.lastIndex)
    }
    @Test
    fun authOkRequestsThePortableSerial() {
        val s = session()
        val actions = s.onPacket(FutanProtocol.Packet.AuthOk)
        assertTrue(subWrite(actions, FutanProtocol.SUB_SN))
    }

    @Test
    fun aPortableSerialDerivesCalibration() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val psn = "CB123412750817"
        val actions = s.onPacket(FutanProtocol.Packet.Settings(FutanProtocol.SUB_SN, psn.toByteArray()))
        val calibration = actions.filterIsInstance<FutanSession.Action.Calibration>().singleOrNull()
        assertEquals(FutanCalibration.fromSn(psn), calibration?.calibration)
    }

    @Test
    fun anEmptyPortableSerialStillContinuesTheSettingsWalk() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val actions = s.onPacket(settings(FutanProtocol.SUB_SN, 0, 0))
        assertTrue(subWrite(actions, FutanProtocol.SUB_MAX_INDEX))
        assertTrue(actions.filterIsInstance<FutanSession.Action.Calibration>().isEmpty())
    }

    @Test
    fun aPortableSerialReplyWithTheFrameTerminatorStillCalibrates() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val bytes = "00000000000012340056".toByteArray(Charsets.US_ASCII) + 0x03.toByte()
        val actions = s.onPacket(FutanProtocol.Packet.Settings(FutanProtocol.SUB_SN, bytes))
        val calibration = actions.filterIsInstance<FutanSession.Action.Calibration>().singleOrNull()
        assertEquals(1.234f, calibration?.calibration?.k ?: 0f, 0.0001f)
        assertEquals(0.056f, calibration?.calibration?.b ?: 0f, 0.0001f)
        assertTrue(subWrite(actions, FutanProtocol.SUB_MAX_INDEX))
    }

    @Test
    fun paginatesHistoryThroughAdvertisedLatestIndex() {
        val s = session(lastIndex = -1)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        // latestIndex = 120 (0x0078): requires batches 0..49, 50..99, 100..120
        val initActions = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 120, 0))
        val req0 = initActions.filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(0, req0.start)
        assertEquals(FutanSession.HISTORY_COUNT, req0.count)
        assertTrue(s.historyInFlight)

        val batch1 = s.onPacket(
            FutanProtocol.Packet.History((0..49).map { encryptedRecord(it) }, last = true),
        )
        assertFalse("must not complete before latestIndex", batch1.any { it is FutanSession.Action.HistoryComplete })
        val req1 = batch1.filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(50, req1.start)
        assertEquals(FutanSession.HISTORY_COUNT, req1.count)

        val batch2 = s.onPacket(
            FutanProtocol.Packet.History((50..99).map { encryptedRecord(it) }, last = true),
        )
        assertFalse(batch2.any { it is FutanSession.Action.HistoryComplete })
        val req2 = batch2.filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(100, req2.start)

        val batch3 = s.onPacket(
            FutanProtocol.Packet.History((100..120).map { encryptedRecord(it) }, last = true),
        )
        assertTrue(batch3.filterIsInstance<FutanSession.Action.RequestHistory>().isEmpty())
        assertTrue(batch3.any { it is FutanSession.Action.HistoryComplete })
        assertFalse(s.historyInFlight)
        assertEquals(120, s.receivedOrder)
    }

    @Test
    fun stopsPaginationWhenBatchMakesNoForwardProgress() {
        val s = session(lastIndex = -1)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 120, 0))

        // Batch 1 advances to 49 -> requests 50
        val batch1 = s.onPacket(FutanProtocol.Packet.History((0..49).map { encryptedRecord(it) }, last = true))
        assertEquals(50, batch1.filterIsInstance<FutanSession.Action.RequestHistory>().single().start)

        // Batch 2 returns empty with last=true -> must terminate cleanly, not loop forever
        val emptyBatch = s.onPacket(FutanProtocol.Packet.History(emptyList(), last = true))
        assertTrue(emptyBatch.filterIsInstance<FutanSession.Action.RequestHistory>().isEmpty())
        assertTrue(emptyBatch.any { it is FutanSession.Action.HistoryComplete })
        assertFalse(s.historyInFlight)
    }

    @Test
    fun gapRecoveryRequestsMissingHistoryAndBoundsRetries() {
        val s = session(lastIndex = 10)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        // Caught up at 10 -> emits HistoryComplete immediately
        val caughtUp = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 10, 0))
        assertTrue(caughtUp.any { it is FutanSession.Action.HistoryComplete })

        // Request missing gap 11..12 repeatedly up to MAX_GAP_REQUEST_ATTEMPTS
        var gapAction: FutanSession.Action.GapUnrecoverable? = null
        repeat(FutanSession.MAX_GAP_REQUEST_ATTEMPTS) { attempt ->
            val req = s.requestMissingHistory(11, 12).filterIsInstance<FutanSession.Action.RequestHistory>().single()
            assertEquals(11, req.start)
            // Simulate empty reply ending the in-flight batch
            val reply = s.onPacket(FutanProtocol.Packet.History(emptyList(), last = true))
            val emitted = reply.filterIsInstance<FutanSession.Action.GapUnrecoverable>().singleOrNull()
            if (attempt < FutanSession.MAX_GAP_REQUEST_ATTEMPTS - 1) {
                assertEquals("must not declare permanent gap before retries exhausted", null, emitted)
            } else {
                gapAction = emitted
            }
        }
        assertEquals(FutanSession.Action.GapUnrecoverable(11, 12), gapAction)
        // Further retries for the same start order are bounded
        assertTrue(s.requestMissingHistory(11, 12).isEmpty())

        // Advancing processedOrder clears old retry budget
        s.onProcessedOrderAdvanced(11)
        val fresh = s.requestMissingHistory(12, 13).filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(12, fresh.start)
    }

    @Test
    fun aSkippedPrefixIsRetriedBeforeItIsDeclaredUnrecoverable() {
        val s = session(lastIndex = -1)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val initReq = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 25, 0))
            .filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(0, initReq.start)

        // Partial batch starting at 10 (last=false): must NOT declare gap yet
        val partial = s.onPacket(
            FutanProtocol.Packet.History((10..15).map { encryptedRecord(it) }, last = false),
        )
        assertTrue(partial.filterIsInstance<FutanSession.Action.GapUnrecoverable>().isEmpty())

        // Final packet arrives (last=true) with min order 10 > requested start 0. A lost packet
        // looks identical, so the prefix must be re-requested a bounded number of times first.
        var gap: FutanSession.Action.GapUnrecoverable? = null
        repeat(FutanSession.MAX_GAP_REQUEST_ATTEMPTS) { attempt ->
            val reply = s.onPacket(
                FutanProtocol.Packet.History((16..25).map { encryptedRecord(it) }, last = true),
            )
            if (attempt < FutanSession.MAX_GAP_REQUEST_ATTEMPTS - 1) {
                assertEquals(null, reply.filterIsInstance<FutanSession.Action.GapUnrecoverable>().singleOrNull())
                assertEquals(0, reply.filterIsInstance<FutanSession.Action.RequestHistory>().single().start)
            } else {
                gap = reply.filterIsInstance<FutanSession.Action.GapUnrecoverable>().single()
                assertTrue(reply.any { it is FutanSession.Action.HistoryComplete })
            }
        }
        assertEquals(FutanSession.Action.GapUnrecoverable(0, 9), gap)
    }

    @Test
    fun aPrefixRecoveredOnRetryDoesNotBecomeAPermanentGap() {
        val s = session(lastIndex = -1)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 25, 0))
        val skipped = s.onPacket(FutanProtocol.Packet.History((10..25).map { encryptedRecord(it) }, last = true))
        assertEquals(0, skipped.filterIsInstance<FutanSession.Action.RequestHistory>().single().start)

        val recovered = s.onPacket(
            FutanProtocol.Packet.History((0..25).map { encryptedRecord(it) }, last = true),
        )
        assertTrue(recovered.filterIsInstance<FutanSession.Action.GapUnrecoverable>().isEmpty())
        assertTrue(recovered.filterIsInstance<FutanSession.Action.RequestHistory>().isEmpty())
    }

    @Test
    fun duplicateAuthOkAndDuplicateSettingsRepliesDoNotAmplifyHandshakeWrites() {
        val s = session(lastIndex = 10)
        assertTrue(subWrite(s.onPacket(FutanProtocol.Packet.AuthOk), FutanProtocol.SUB_SN))
        // Unsolicited duplicate AuthOk once authorized must be ignored (no handshake restart)
        assertTrue(s.onPacket(FutanProtocol.Packet.AuthOk).isEmpty())

        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_SN, 0, 0)), FutanProtocol.SUB_MAX_INDEX))
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_SN, 0, 0))).isEmpty())

        // Two identical SUB_MAX_INDEX replies -> only one SUB_BATTERY write
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX, 50, 0)), FutanProtocol.SUB_BATTERY))
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX, 50, 0))).isEmpty())

        // Duplicate SUB_BATTERY still reports battery state, but emits SUB_STATE write only once
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_BATTERY, 88)), FutanProtocol.SUB_STATE))
        val dupBattery = s.onPacket(settings(FutanProtocol.SUB_BATTERY, 88))
        assertTrue(dupBattery.any { it is FutanSession.Action.Battery && it.percent == 88 })
        assertTrue(writes(dupBattery).isEmpty())

        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_STATE, 3)), FutanProtocol.SUB_ACTIVATION_TIME))
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_STATE, 3))).isEmpty())

        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_ACTIVATION_TIME, 10, 0, 0, 0)), FutanProtocol.SUB_READY_TIME))
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_ACTIVATION_TIME, 10, 0, 0, 0))).isEmpty())

        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_READY_TIME, 0, 0)), FutanProtocol.SUB_LATEST_INDEX))
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_READY_TIME, 0, 0))).isEmpty())

        // Duplicate SUB_LATEST_INDEX must not issue duplicate history requests
        val firstLatest = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 20, 0))
        assertEquals(1, firstLatest.filterIsInstance<FutanSession.Action.RequestHistory>().size)
        assertTrue(s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 20, 0)).isEmpty())
    }

}
