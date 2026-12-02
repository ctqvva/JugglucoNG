// JugglucoNG — AiDex CGM3 (G9) driver tests
// Cgm3DriverTests.kt — Unit tests for Cgm3SerialIdentity, Cgm3KeyExchange,
// Cgm3CommandBuilder, Cgm3Parser live/history helpers, and Cgm3BleManager wiring.

package tk.glucodata.drivers.aidex.cgm3

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.drivers.aidex.native.crypto.AesCfb128
import tk.glucodata.drivers.aidex.native.crypto.Crc16CcittFalse
import tk.glucodata.drivers.aidex.native.crypto.Crc8Maxim

class Cgm3DriverTests {

    // ---- Cgm3SerialIdentity ----

    @Test
    fun identity_canonicalisesAndNeverHijacksXOrFSeries() {
        assertTrue(Cgm3SerialIdentity.isCgm3SensorId("G9-2222267V4E"))
        assertFalse(Cgm3SerialIdentity.isCgm3SensorId("X-2222267V4E"))
        assertEquals("G9-2222267V4E", Cgm3SerialIdentity.canonicalFromSerialOrName("AiDEX G9-2222267V4E"))
        assertEquals("G9-2222267V4E", Cgm3SerialIdentity.canonicalFromSerialOrName("CGM3-2222267V4E"))
        assertEquals("G9-TTTT000003", Cgm3SerialIdentity.canonicalFromSerialOrName("TTTT000003"))
        assertEquals("2222267V4E", Cgm3SerialIdentity.bareSerial("G9-2222267V4E"))
        assertEquals("G9-AA11BB22CC33", Cgm3SerialIdentity.fallbackCanonicalFromAddress("AA:11:BB:22:CC:33"))

        assertTrue(Cgm3SerialIdentity.isLikelyCgm3Advertisement("AiDEX G9-2222267V4E"))
        assertTrue(Cgm3SerialIdentity.isLikelyCgm3Advertisement("AiDEX S"))
        assertTrue(Cgm3SerialIdentity.isLikelyCgm3Advertisement("TTTT000003"))

        // Critical: existing X / F / LinX sensors must NOT be auto-detected as G9.
        assertFalse(Cgm3SerialIdentity.isLikelyCgm3Advertisement("AiDEX F-22222FZXKT"))
        assertFalse(Cgm3SerialIdentity.isLikelyCgm3Advertisement("AiDEX X-2222267V4E"))
        assertFalse(Cgm3SerialIdentity.isLikelyCgm3Advertisement("LinX-2222267V4E"))
        assertFalse(Cgm3SerialIdentity.isLikelyCgm3Advertisement("X-2222267V4E"))
    }

    @Test
    fun identity_matchesScannedDeviceByAddressNameOrBareSerial() {
        assertTrue(
            Cgm3SerialIdentity.matchesScannedDevice(
                canonicalId = "G9-2222267V4E",
                knownAddress = "AA:BB:CC:DD:EE:FF",
                knownAdvertisedName = null,
                scannedAddress = "aa:bb:cc:dd:ee:ff",
                scannedName = null,
            ),
        )
        assertTrue(
            Cgm3SerialIdentity.matchesScannedDevice(
                canonicalId = "G9-2222267V4E",
                knownAddress = null,
                knownAdvertisedName = "AiDEX S",
                scannedAddress = "11:22:33:44:55:66",
                scannedName = "AiDEX S",
            ),
        )
        assertTrue(
            Cgm3SerialIdentity.matchesScannedDevice(
                canonicalId = "G9-2222267V4E",
                knownAddress = null,
                knownAdvertisedName = null,
                scannedAddress = "11:22:33:44:55:66",
                scannedName = "AiDEX G9-2222267V4E",
            ),
        )
        assertFalse(
            Cgm3SerialIdentity.matchesScannedDevice(
                canonicalId = "G9-2222267V4E",
                knownAddress = "AA:BB:CC:DD:EE:FF",
                knownAdvertisedName = "AiDEX G9-2222267V4E",
                scannedAddress = "11:22:33:44:55:66",
                scannedName = "AiDEX G9-9999999999",
            ),
        )
    }

    // ---- Cgm3KeyExchange ----

    @Test
    fun keyExchange_pairCommandIs17BytesWithAppType() {
        val kx = Cgm3KeyExchange("G9-TTTT000003")
        assertEquals(Cgm3KeyExchange.MaterialSource.TEST_SECRET, kx.materialSource)
        val pair17 = kx.buildPairCommand()
        assertEquals(Cgm3Opcodes.PAIR_WRITE_LENGTH, pair17.size)
        assertEquals(Cgm3Opcodes.APP_TYPE_PHONE, pair17[16].toInt() and 0xFF)
        assertArrayEquals(kx.snSecret, pair17.copyOfRange(0, 16))
        assertArrayEquals(kx.snSecret, kx.buildLegacyPairCommand())
    }

    @Test
    fun keyExchange_provisionedMaterialTakesPrecedence() {
        val secret = ByteArray(16) { (0x10 + it).toByte() }
        val iv = ByteArray(16) { (0x80 + it).toByte() }
        val kx = Cgm3KeyExchange(
            transmitterId = "G9-TTTT000003",
            pairingMaterial = Cgm3Provisioning.TransmitterMaterial("TTTT000003", secret, iv),
        )
        assertEquals(Cgm3KeyExchange.MaterialSource.PROVISIONED, kx.materialSource)
        assertArrayEquals(secret, kx.snSecret)
        assertArrayEquals(iv, kx.snIv)
    }

    @Test
    fun keyExchange_pairNotifyAndBondDecryptRoundTrip() {
        val kx = Cgm3KeyExchange("G9-2222267V4E")
        assertEquals(Cgm3KeyExchange.MaterialSource.SERIAL_DERIVED, kx.materialSource)

        val pairKey = ByteArray(16) { (it * 7 + 3).toByte() }
        val pairWithBadCrc = pairKey + byteArrayOf(((Crc8Maxim.checksum(pairKey) xor 0xFF) and 0xFF).toByte())
        assertFalse(kx.onPairKeyReceived(pairWithBadCrc))

        val pairWithGoodCrc = pairKey + byteArrayOf(Crc8Maxim.checksum(pairKey).toByte())
        assertTrue(kx.onPairKeyReceived(pairWithGoodCrc))
        assertArrayEquals(pairKey, kx.pairKey)

        // Build encrypted 17-B BOND payload: AES-CFB-128(sessionKey + CRC8, pairKey, snIv)
        val sessionKey = ByteArray(16) { (0xA0 + it).toByte() }
        val bondPlain = sessionKey + byteArrayOf(Crc8Maxim.checksum(sessionKey).toByte())
        val bondCipher = AesCfb128.encrypt(bondPlain, pairKey, kx.snIv)!!

        assertTrue(kx.decryptBond(bondCipher))
        assertTrue(kx.isComplete)
        assertArrayEquals(sessionKey, kx.sessionKey)

        // Corrupted BOND must be rejected.
        val badBond = bondCipher.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        val kx2 = Cgm3KeyExchange("G9-2222267V4E")
        kx2.restorePairKey(pairKey)
        assertFalse(kx2.decryptBond(badBond))
    }

    // ---- Cgm3CommandBuilder ----

    @Test
    fun commandBuilder_encryptsValidCrc16Commands() {
        val sessionKey = ByteArray(16) { (0x40 + it).toByte() }
        val kx = Cgm3KeyExchange("G9-2222267V4E", preloadedSessionKey = sessionKey)
        val cb = Cgm3CommandBuilder(kx)

        val encStatus = cb.getStatus()
        assertNotNull(encStatus)
        val plainStatus = kx.decrypt(encStatus!!)!!
        assertTrue(Crc16CcittFalse.validateResponse(plainStatus))
        assertEquals(Cgm3Opcodes.GET_STATUS, plainStatus[0].toInt() and 0xFF)

        val encHist = cb.getHistories(0x0123)!!
        val plainHist = kx.decrypt(encHist)!!
        assertTrue(Crc16CcittFalse.validateResponse(plainHist))
        assertEquals(Cgm3Opcodes.GET_HISTORIES, plainHist[0].toInt() and 0xFF)
        assertEquals(0x23, plainHist[1].toInt() and 0xFF)
        assertEquals(0x01, plainHist[2].toInt() and 0xFF)

        val encCal = cb.setCalibration(offsetMinutes = 300, glucoseMgDl = 142)!!
        val plainCal = kx.decrypt(encCal)!!
        assertTrue(Crc16CcittFalse.validateResponse(plainCal))
        assertEquals(Cgm3Opcodes.SET_CALIBRATION, plainCal[0].toInt() and 0xFF)
        assertEquals(300, (plainCal[1].toInt() and 0xFF) or ((plainCal[2].toInt() and 0xFF) shl 8))
        assertEquals(142, (plainCal[3].toInt() and 0xFF) or ((plainCal[4].toInt() and 0xFF) shl 8))
    }

    // ---- Cgm3Parser extensions ----

    @Test
    fun parser_startTimeAutoDetectsEndianness() {
        // 2026-10-12 08:30:15, tz=+8h (32 quarters), dst=0 (LE year 0x07EA -> EA 07)
        val le = byteArrayOf(0xEA.toByte(), 0x07, 10, 12, 8, 30, 15, 32, 0)
        val parsedLe = Cgm3Parser.parseStartTime(le)
        assertNotNull(parsedLe)
        assertEquals(2026, parsedLe!!.year)
        assertEquals(Cgm3Parser.ByteOrder.LITTLE_ENDIAN, parsedLe.byteOrder)
        assertNotNull(parsedLe.toEpochMillis())

        // BE year (07 EA)
        val be = byteArrayOf(0x07, 0xEA.toByte(), 10, 12, 8, 30, 15, 32, 0)
        val parsedBe = Cgm3Parser.parseStartTime(be)
        assertNotNull(parsedBe)
        assertEquals(2026, parsedBe!!.year)
        assertEquals(Cgm3Parser.ByteOrder.BIG_ENDIAN, parsedBe.byteOrder)
        assertEquals(parsedLe.toEpochMillis(), parsedBe.toEpochMillis())

        // All zeros -> uninitialised
        val zeros = ByteArray(9)
        assertTrue(Cgm3Parser.parseStartTime(zeros)!!.isAllZeros)
        assertNull(Cgm3Parser.parseStartTime(zeros)!!.toEpochMillis())
    }

    @Test
    fun parser_historyRangeAndEntries() {
        val rangeLe = byteArrayOf(0x05, 0x00, 0x64, 0x00) // 5..100
        val parsed = Cgm3Parser.parseHistoryRange(rangeLe)
        assertNotNull(parsed)
        assertEquals(5, parsed!!.startOffsetMinutes)
        assertEquals(100, parsed.endOffsetMinutes)

        // startOffset=10, row0=125 mg/dL, row1=0x03FF (sentinel), row2=132 mg/dL
        val page = byteArrayOf(
            0x0A, 0x00,
            125, 0x00,
            0xFF.toByte(), 0x03,
            132.toByte(), 0x00,
        )
        val rows = Cgm3Parser.parseHistoryEntries(page)
        assertEquals(3, rows.size)
        assertTrue(rows[0].isValid)
        assertEquals(10, rows[0].timeOffsetMinutes)
        assertEquals(125, rows[0].glucoseMgDl)
        assertFalse(rows[1].isValid)
        assertTrue(rows[2].isValid)
        assertEquals(12, rows[2].timeOffsetMinutes)
        assertEquals(132, rows[2].glucoseMgDl)
    }

    @Test
    fun parser_liveFrameHandlesBroadcastBeLeAnd17BFallback() {
        // 1. CGM3 broadcast BE: skipped + status(word0=50) + entry0(trend=+1.2, glucose=118)
        val bcBe = byteArrayOf(
            0x00,
            0x00, 0x32, 0x00, 0x01, 0x00, 0x00,
            12, 0x00, 118, 0x00,
        )
        val rBe = Cgm3Parser.parseLiveFrame(bcBe)
        assertNotNull(rBe)
        assertEquals(118f, rBe!!.glucoseMgDl, 0.01f)
        assertEquals(1.2f, rBe.trend, 0.01f)
        assertEquals("cgm3-broadcast-be", rBe.decoder)

        // 2. 17-B X-style F003 fallback (where broadcast BE/LE don't match glucose)
        val f003 = ByteArray(17)
        f003[0] = 0xA1.toByte()
        f003[4] = 0x20; f003[5] = 0x00 // offset = 32
        f003[6] = 145.toByte(); f003[7] = 0x00 // glucose = 145
        // Make broadcast bytes invalid sentinel so BE/LE broadcast skips to 17-B fallback
        f003[8] = 0xFF.toByte(); f003[9] = 0xFF.toByte()
        f003[1] = 0x00; f003[2] = 0x00 // word0 = 0 -> broadcast loop emits 0 entries
        val r17 = Cgm3Parser.parseLiveFrame(f003)
        assertNotNull(r17)
        assertEquals(145f, r17!!.glucoseMgDl, 0.01f)
        assertEquals(32, r17.timeOffsetMinutes)
        assertEquals("aidex-x-f003-17b", r17.decoder)
    }

    @Test
    fun parser_sensorSnAndHexSummary() {
        val raw = "2222267V4E\u0000\u0000".toByteArray(Charsets.US_ASCII)
        assertEquals("2222267V4E", Cgm3Parser.parseSensorSnResponse(raw))
        assertEquals("01 AB FF (3B)", Cgm3Parser.hexSummary(byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte())))
    }

    @Test
    fun parser_resolveLiveTimestampUsesProbeStartAndRejectsFutureDrift() {
        val startMs = 1_760_000_000_000L
        val nowMs = startMs + 100L * 60_000L
        // Offset 95 min -> exact probe timestamp (5 min ago)
        assertEquals(startMs + 95L * 60_000L, Cgm3Parser.resolveLiveTimestampMs(startMs, 95, nowMs))
        // Offset 120 min -> 20 min in the future -> rejected
        assertNull(Cgm3Parser.resolveLiveTimestampMs(startMs, 120, nowMs))
        // Unknown start time -> falls back to nowMs
        assertEquals(nowMs, Cgm3Parser.resolveLiveTimestampMs(0L, 12, nowMs))
        // Known start time with 0 offset -> rejected instead of stamping as now
        assertNull(Cgm3Parser.resolveLiveTimestampMs(startMs, 0, nowMs))
    }

    @Test
    fun parser_planHistoryPageStopsBeforeFutureDatedValidRows() {
        val startMs = 1_760_000_000_000L
        val nowMs = startMs + 20L * 60_000L // horizon = offset 25 min

        // Mixed: valid@18, invalid@19, future-valid@30, trailing invalid@31
        val mixed = listOf(
            Cgm3Parser.HistoryEntry(18, 110, isValid = true),
            Cgm3Parser.HistoryEntry(19, 0x3FF, isValid = false),
            Cgm3Parser.HistoryEntry(30, 125, isValid = true),
            Cgm3Parser.HistoryEntry(31, 0x3FF, isValid = false),
        )
        val planMixed = Cgm3Parser.planHistoryPage(mixed, startMs, nowMs)
        assertEquals(1, planMixed.usable.size)
        assertEquals(18, planMixed.usable[0].first.timeOffsetMinutes)
        assertEquals(19, planMixed.cursorOffset) // stops before unstored future valid@30
        assertTrue(planMixed.stoppedAtFuture)

        // All-invalid page: advances cursor past decoded invalid rows without stopping at future
        val allInvalid = listOf(
            Cgm3Parser.HistoryEntry(10, 0x3FF, isValid = false),
            Cgm3Parser.HistoryEntry(11, 0x3FF, isValid = false),
        )
        val planInvalid = Cgm3Parser.planHistoryPage(allInvalid, startMs, nowMs)
        assertTrue(planInvalid.usable.isEmpty())
        assertEquals(11, planInvalid.cursorOffset)
        assertFalse(planInvalid.stoppedAtFuture)

        // First row is future-dated valid: cursor stays null (nothing skipped)
        val allFuture = listOf(
            Cgm3Parser.HistoryEntry(30, 120, isValid = true),
            Cgm3Parser.HistoryEntry(31, 122, isValid = true),
        )
        val planFuture = Cgm3Parser.planHistoryPage(allFuture, startMs, nowMs)
        assertTrue(planFuture.usable.isEmpty())
        assertNull(planFuture.cursorOffset)
        assertTrue(planFuture.stoppedAtFuture)
    }

    // ---- Source-level wiring invariants ----

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/java/tk/glucodata/SuperGattCallback.java").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("Common/src not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun wiring_bleManagerGuardsStaleGattAndMarksLocalOwnership() {
        val src = File(repoRoot(), "Common/src/main/java/tk/glucodata/drivers/aidex/cgm3/Cgm3BleManager.kt")
            .readText()
            .replace(Regex("(?s)/\\*.*?\\*/"), " ")
            .replace(Regex("(?m)//.*$"), " ")
            .replace(Regex("\\s+"), " ")

        for (cb in listOf(
            "onConnectionStateChange",
            "onMtuChanged",
            "onServicesDiscovered",
            "onDescriptorWrite",
            "onCharacteristicWrite",
            "onCharacteristicRead",
            "onCharacteristicChanged",
        )) {
            val guard = Regex(
                "override fun $cb\\(\\s*gatt: BluetoothGatt[^)]*\\)\\s*\\{\\s*if \\(gatt !== mBluetoothGatt\\)",
            )
            assertTrue(
                "Cgm3BleManager.$cb must guard against stale BluetoothGatt as its first check",
                guard.containsMatchIn(src),
            )
        }
        assertTrue("Cgm3BleManager must claim local reading ownership", src.contains("markLocalReadingAccepted("))
        assertTrue("Cgm3BleManager must stamp AIDEX family", src.contains("ManagedSensorUiFamily.AIDEX"))
        assertTrue("Cgm3BleManager must reject devices missing 0x181F/F00x", src.contains("rejectDevice(\"missing-0x181f\", gatt)") && src.contains("rejectDevice(\"missing-f00x\", gatt)"))
        assertTrue("onDescriptorWrite must match activeCccdUuid before advancing", src.contains("charUuid == activeCccdUuid"))
        assertTrue("handleF002Notify must abort on failed CRC-16", src.contains("if (!crcOk || plain.size < 4)"))
        assertTrue("handleHistoryPageResponse must persist to Room via submitSensorHistoryBatch", src.contains("HistorySyncAccess.submitSensorHistoryBatch("))
        assertTrue("storeCurrentReadingAsync must pass 0f for raw and safeTrend for rate", src.contains("HistorySyncAccess.storeCurrentReadingAsync(timestampMs, mgdl, 0f, safeTrend, SerialNumber)"))
        assertTrue("Probe swap or new start time must reset persisted history offset", src.contains("Cgm3Persistence.resetProbeProgress("))
        assertTrue("All-invalid history pages must advance past decoded offsets", src.contains("if (plan.usable.isEmpty()) { advanceAndContinueOnHandler() return }"))
        assertTrue("History pages must stop cursor before future-dated valid rows", src.contains("Cgm3Parser.planHistoryPage("))
        assertTrue("Async Room completion must verify probeSessionGen on handler before updating progress", src.contains("probeSessionGen != capturedSessionGen"))
        assertTrue("Live F003 handler must resolve timestamp from probe start + offset", src.contains("Cgm3Parser.resolveLiveTimestampMs("))
        val advBody = src.substringAfter("private fun handleBroadcastManufacturerPayload(").substringBefore("private fun updateStatus(")
        assertFalse("Unauthenticated advertisements must not call publishReading", advBody.contains("publishReading("))
        assertFalse("Cgm3BleManager must not hex-dump secrets", src.contains("hexSummary(kx.snSecret"))
        assertFalse("Cgm3BleManager must not hex-dump pairKey", src.contains("hexSummary(pk"))
        assertFalse("Cgm3BleManager must not hex-dump sessionKey", src.contains("hexSummary(sk"))
    }

    @Test
    fun wiring_identityAdapterIsRegisteredAndRouted() {
        val registry = File(repoRoot(), "Common/src/main/java/tk/glucodata/drivers/ManagedSensorIdentityRegistry.kt").readText()
        assertTrue(registry.contains("Cgm3IdentityAdapter"))
        val sbt = File(repoRoot(), "Common/src/main/java/tk/glucodata/SensorBluetooth.java").readText()
        assertTrue(sbt.contains("name.startsWith(\"G9-\")"))
        assertTrue(sbt.contains("Cgm3Registry.createBleManager"))
    }
}
