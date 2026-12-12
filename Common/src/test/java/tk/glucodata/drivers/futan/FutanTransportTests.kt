package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FutanTransportTests {

    private fun sourceOf(name: String): String {
        val relative = "src/main/java/tk/glucodata/drivers/futan/$name.kt"
        val candidates = listOf(File("Common", relative), File(relative), File("../Common", relative))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("$name.kt not found in ${candidates.map { it.path }}")
    }

    @Test
    fun publicationStaysInsideValidatedSink() {
        val forbidden = listOf("processExternalCurrentReading", "HistorySyncAccess", "mirrorToNative")
        val root = listOf(File("Common/src/main/java/tk/glucodata/drivers/futan"), File("src/main/java/tk/glucodata/drivers/futan"))
            .firstOrNull { it.isDirectory } ?: error("futan package not found")
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "FutanPublish.kt" }
            .flatMap { file -> forbidden.map { api -> file.name to api }.filter { file.readText().contains(it.second) } }
            .toList()
        assertTrue("publication outside sink: $offenders", offenders.isEmpty())
        val sink = sourceOf("FutanPublish")
        assertTrue(sink.contains("algorithm.sequence"))
    }

    @Test
    fun managerRoutesNotificationsIntoSession() {
        val source = sourceOf("FutanBleManager")
        assertTrue(source.contains("FutanSession"))
        assertTrue(source.contains("FutanProtocol.parseNotification"))
        assertTrue(source.contains("session!!.onConnected()"))
    }

    @Test
    fun managerFiltersByAddressNamePrefixAndRssi() {
        val source = sourceOf("FutanBleManager")
        assertTrue(source.contains("NAME_PREFIXES"))
        assertTrue(source.contains("-90"))
        assertTrue(source.contains("FutanPersistence.getLastBtAddress"))
    }

    @Test
    fun registryTakesAllSeedingArguments() {
        val source = sourceOf("FutanRegistry")
        assertTrue(source.contains("authKeyHex: String"))
        assertTrue(source.contains("mac: String"))
        assertTrue(source.contains("FutanPersistence.setAuthKeyHex"))
    }

    @Test
    fun managerMarksOnlyAcceptedLiveReadings() {
        val source = sourceOf("FutanBleManager")
        assertTrue(source.contains("markLocalReadingAccepted("))
        assertTrue(source.contains("if (accepted && !action.isHistory)"))
    }

    @Test
    fun managerGuardsTheSharedConnectEntryPoint() {
        val source = sourceOf("FutanBleManager")
        assertTrue(
            source.contains("stopped || paused || stop || deviceRejected || authRejected"),
        )
        assertTrue(
            source.contains("now < reconnectCooldownUntilMs"),
        )
    }

    @Test
    fun registryRetiresOldDriverBeforeReseeding() {
        val source = sourceOf("FutanRegistry")
        val retire = source.indexOf("retireOtherDrivers(sensorId)")
        val reseed = source.indexOf("FutanPersistence.setSerialNumber(context, sensorId)")
        assertTrue("old driver must be retired before preferences change", retire >= 0 && reseed > retire)
        assertTrue(source.contains("mActiveDeviceAddress = mac"))
    }

    @Test
    fun sinkReturnsAcceptanceAndFlushesPendingRecords() {
        val source = sourceOf("FutanPublish")
        assertTrue(source.contains("fun onRecord(record: FutanRawRecord): Boolean"))
        assertTrue(source.contains("fun flushPending(): List<FutanRawRecord>"))
    }

    @Test
    fun disconnectDrainsPendingOnTheWorkerThread() {
        val source = sourceOf("FutanBleManager")
        assertFalse(source.contains("linkUp = false\n                sink.flushPending()"))
        val disconnect = source.indexOf("STATE_DISCONNECTED ->")
        val post = source.indexOf("handler.post {", disconnect)
        val flush = source.indexOf("sink.flushPending()", disconnect)
        assertTrue("pending records must be drained off the GATT callback", post >= 0 && flush > post)
        assertTrue(source.indexOf("resetTransport()", disconnect) < flush)
    }

    @Test
    fun aLargerPacketSizeIsAskedForBeforeNotifications() {
        val source = sourceOf("FutanBleManager")
        val discovered = source.indexOf("onServicesDiscovered")
        val request = source.indexOf("requestMtu", discovered)
        val notify = source.indexOf("enableNextNotification(gatt)", discovered)
        assertTrue("MTU must be requested once discovery succeeded", request >= 0 && request > discovered)
        assertTrue("MTU must be requested before notifications are enabled", request < notify)
    }

    @Test
    fun notificationSetupRunsOnceAndOnlyOnTheWorker() {
        val source = sourceOf("FutanBleManager")
        val start = source.indexOf("private fun startNotifications(")
        val post = source.indexOf("handler.post {", start)
        val once = source.indexOf("notificationsStarted", post)
        val enable = source.indexOf("enableNextNotification(gatt)", post)
        assertTrue(
            "the MTU callback arrives off the worker, so the once-only check belongs on it",
            start >= 0 && post > start && once > post && enable > once,
        )
    }

    @Test
    fun notificationSetupWaitsForThePacketSizeToBeKnown() {
        val source = sourceOf("FutanBleManager")
        assertTrue("the negotiated size must arrive as a callback", source.contains("override fun onMtuChanged("))
        val discovered = source.indexOf("override fun onServicesDiscovered")
        val nextMethod = source.indexOf("override fun ", discovered + 10)
        val request = source.indexOf("requestMtu", discovered)
        val notify = source.indexOf("enableNextNotification(gatt)", request)
        assertTrue("MTU must be requested from discovery", request >= 0 && request < nextMethod)
        assertTrue(
            "enabling notifications must not share the discovery call with the MTU request",
            notify == -1 || notify > nextMethod,
        )
    }

    @Test
    fun anOldWriteCompletionNeverAdvancesTheNewLink() {
        val source = sourceOf("FutanBleManager")
        val write = source.indexOf("override fun onCharacteristicWrite(")
        val post = source.indexOf("handler.post {", write)
        val guard = source.indexOf("mBluetoothGatt !== gatt", post)
        val inFlight = source.indexOf("txInFlight = false", post)
        assertTrue("posted write completion must re-check the link before touching the queue",
            guard > post && inFlight > guard)
    }

    @Test
    fun aLateReplyFromAReplacedLinkIsDropped() {
        val source = sourceOf("FutanBleManager")
        val changed = source.indexOf("override fun onCharacteristicChanged(")
        val post = source.indexOf("handler.post {", changed)
        val guard = source.indexOf("mBluetoothGatt !== gatt", post)
        val session = source.indexOf("session !== current", post)
        val apply = source.indexOf("execute(current.onPacket(packet))", post)
        assertTrue(
            "the posted packet must re-check both the link and the session",
            post >= 0 && guard > post && session > post && apply > maxOf(guard, session),
        )
    }

    @Test
    fun setupKeepsASerialWhoseCalibrationIsNotKnownYet() {
        assertNull("a serial without a decimal tail cannot calibrate", FutanCalibration.fromSn("CB1234567890AB"))
        val registry = sourceOf("FutanRegistry")
        val warn = registry.indexOf("no calibration derived")
        val retire = registry.indexOf("retireOtherDrivers(sensorId)")
        assertTrue("the warning belongs before onboarding continues", warn >= 0 && retire > warn)
        assertFalse(
            "unknown calibration must not block onboarding",
            registry.substring(warn, retire).contains("return null"),
        )
    }

    @Test
    fun connectionStatusesComeFromResources() {
        val source = sourceOf("FutanBleManager")
        listOf("Connected", "Disconnected", "Authenticating").forEach { label ->
            assertFalse(
                "$label must not be an English literal",
                source.contains("connectionStatus = \"$label\""),
            )
        }
        assertTrue(source.contains("ManagedSensorStatusText.get(R.string.status_connected"))
        assertTrue(source.contains("ManagedSensorStatusText.get(R.string.sensor_status_authenticating"))
    }

    @Test
    fun silentConnectionAttemptsHaveADeadline() {
        val source = sourceOf("FutanBleManager")
        assertTrue(source.contains("override fun connectionAttemptTimeoutMillis()"))
        assertTrue(source.contains("super.connectDevice"))
    }
    @Test
    fun settingCommandsGoToTheVendorCommandCharacteristic() {
        // The vendor writes generic commands (02074A..03) to 2AAB; 2AAD is its time/activation
        // write. Writing commands to 2AAD is silently ignored by the sensor.
        assertTrue(FutanProtocol.SETTINGS_WRITE_UUID.toString().contains("2aab"))
        assertTrue(FutanProtocol.TIME_WRITE_UUID.toString().contains("2aad"))
        assertEquals("00002aac-0000-1000-8000-00805f9b34fb", FutanProtocol.SETTINGS_NOTIFY_UUID.toString())
    }

    @Test
    fun transportLivenessNeverMasksStalledOrRejectedGlucoseFrames() {
        val source = sourceOf("FutanBleManager")
        assertTrue("txQueue must be bounded", source.contains("MAX_TX_QUEUE_SIZE"))
        assertTrue("GapUnrecoverable must be wired to sink", source.contains("is FutanSession.Action.GapUnrecoverable"))
        assertTrue("handoff state must reload on reconnect", source.contains("sink.reloadFromPersistence()"))
        assertTrue(
            "noteLiveFrameWithoutReading must be gated by genuine non-publishing progress",
            source.contains("madeNonPublishingProgress") &&
                source.contains("if (!accepted && drainedLive.isEmpty() && madeNonPublishingProgress)"),
        )
    }

    @Test
    fun descriptorCompletionRunsOnWorkerAndRechecksStaleGattBeforeAuth() {
        val source = sourceOf("FutanBleManager")
        val descWrite = source.indexOf("override fun onDescriptorWrite(")
        val nextOverride = source.indexOf("override fun ", descWrite + 10)
        val post = source.indexOf("handler.post {", descWrite)
        val guard = source.indexOf("if (stopped || mBluetoothGatt !== gatt) return@post", post)
        val advance = source.indexOf("notifyIndex++", post)
        val enable = source.indexOf("enableNextNotification(gatt)", post)
        assertTrue(
            "descriptor completion must post onto the worker and re-check stopped/GATT before advancing notifyIndex",
            descWrite >= 0 && post in descWrite until nextOverride &&
                guard in post until nextOverride &&
                advance in guard until nextOverride &&
                enable in advance until nextOverride,
        )

        val enableFn = source.indexOf("private fun enableNextNotification(")
        val reload = source.indexOf("sink.reloadFromPersistence()", enableFn)
        val postReloadGuard = source.indexOf("if (stopped || mBluetoothGatt !== gatt) return", reload)
        val createSession = source.indexOf("session = FutanSession(", reload)
        val startAuth = source.indexOf("session!!.onConnected()", reload)
        assertTrue(
            "enableNextNotification must re-check stopped/GATT after persistence reload before creating session or authenticating",
            reload > enableFn && postReloadGuard > reload && createSession > postReloadGuard && startAuth > createSession,
        )
    }

    @Test
    fun silentConnectionTimeoutsCountTowardRetryBudgetAndRedactionHidesCredentials() {
        val source = sourceOf("FutanBleManager")
        val timeoutHook = source.indexOf("override fun onConnectionAttemptTimeout()")
        assertTrue("FutanBleManager must override onConnectionAttemptTimeout", timeoutHook >= 0)
        val timeoutBlock = source.substring(timeoutHook, source.indexOf("override fun ", timeoutHook + 20))
        assertTrue("silent connect timeout must increment failedAttempts", timeoutBlock.contains("failedAttempts++"))
        assertTrue("FutanBleManager must redact shared logSerial", source.contains("override fun logSerial()"))
        assertTrue("FutanBleManager must redact shared logAddress", source.contains("override fun logAddress("))
        assertTrue("transient writeCharacteristic busy must have bounded retries", source.contains("MAX_WRITE_RETRIES"))

        val redactedSerial = FutanLogRedaction.redactSerial("26100AD6517F07")
        val redactedMac = FutanLogRedaction.redactAddress("C0:51:D6:0A:10:26")
        assertFalse(redactedSerial.contains("26100"))
        assertFalse(redactedSerial.contains("7F07"))
        assertFalse(redactedMac.contains("51"))
        assertFalse(redactedMac.contains("26"))
    }

    @Test
    fun gattWriteCompletionDeadlineIsBoundedAndConnectionScoped() {
        val source = sourceOf("FutanBleManager")
        assertTrue("FutanBleManager must define WRITE_COMPLETION_TIMEOUT_MS", FutanBleManager.WRITE_COMPLETION_TIMEOUT_MS in 1_000L..30_000L)
        assertTrue("writeNow must arm a connection-scoped write timeout", source.contains("armWriteTimeoutLocked(gatt, generation)"))
        assertTrue("onCharacteristicWrite must cancel write timeout", source.contains("cancelWriteTimeoutLocked()"))
        assertTrue(
            "onWriteCompletionTimeout must guard against stale GATT/generation and recover",
            source.contains("if (stopped || mBluetoothGatt !== gatt || !txInFlight || txGeneration != generation)") &&
                source.substringAfter("private fun onWriteCompletionTimeout(")
                    .substringBefore("private fun armHandshakeResponseTimeout(")
                    .contains("retireTimedOutGatt(gatt,"),
        )
    }

    @Test
    fun rawPacketsAndSharedBluetoothLogsNeverLeakFutanCredentials() {
        val bleSource = sourceOf("FutanBleManager")
        assertFalse("FutanBleManager must not log raw hex payloads", bleSource.contains("hex=\$hex"))
        assertFalse("FutanBleManager must not log raw packet objects", bleSource.contains("packet=\$packet"))

        val psn = "CB123412750817"
        val settingsSummary = FutanBleManager.summarizePacket(
            FutanProtocol.Packet.Settings(FutanProtocol.SUB_SN, psn.toByteArray(Charsets.US_ASCII)),
        )
        assertFalse("Settings summary must not include PSN bytes", settingsSummary.contains(psn))
        val expectedSubHex = String.format("0x%02X", FutanProtocol.SUB_SN)
        assertTrue(
            "Settings summary should keep subcode and length: $settingsSummary",
            settingsSummary.contains(expectedSubHex) && settingsSummary.contains("len=${psn.length}"),
        )

        val superGatt = File("src/main/java/tk/glucodata/SuperGattCallback.java")
            .takeIf { it.isFile } ?: File("Common/src/main/java/tk/glucodata/SuperGattCallback.java")
        val superSource = superGatt.readText()
        assertFalse(
            "processExternalCurrentReading fallback log must redact Futan serials",
            superSource.contains("\"processExternalCurrentReading: display resolution failed for \"\n                        + resolvedSensorSerial"),
        )
        assertFalse("SuperGattCallback must not log raw SerialNumber in allowConnectWithoutDataptr", superSource.contains("SerialNumber + \" allowConnectWithoutDataptr\""))

        val sensorBt = File("src/main/java/tk/glucodata/SensorBluetooth.java")
            .takeIf { it.isFile } ?: File("Common/src/main/java/tk/glucodata/SensorBluetooth.java")
        val btSource = sensorBt.readText()
        assertFalse("SensorBluetooth must use cb.logSerial() in connectToActiveDevice", btSource.contains("\"connectToActiveDevice(\" + cb.SerialNumber"))
        assertFalse("SensorBluetooth must use cb.logSerial() in checkandconnect", btSource.contains("\"checkandconnect(\" + cb.SerialNumber"))
        assertFalse("SensorBluetooth must redact mActiveDeviceAddress in checkBluetoothAddress", btSource.contains("\"checkBluetoothAddress(\" + cb.mActiveDeviceAddress"))
    }

    @Test
    fun historyResponseDeadlineIsBoundedConnectionScopedAndUpdatesAuthStatus() {
        val source = sourceOf("FutanBleManager")
        assertTrue(
            "HISTORY_RESPONSE_TIMEOUT_MS must be bounded",
            FutanBleManager.HISTORY_RESPONSE_TIMEOUT_MS in 5_000L..30_000L,
        )
        assertTrue(
            "HANDSHAKE_RESPONSE_TIMEOUT_MS must be bounded",
            FutanBleManager.HANDSHAKE_RESPONSE_TIMEOUT_MS in 5_000L..30_000L,
        )
        assertTrue(source.contains("armHandshakeResponseTimeout(gatt, current)"))
        assertTrue(source.contains("cancelHandshakeResponseTimeout()"))
        assertTrue(
            source.contains(
                "if (stopped || mBluetoothGatt !== gatt || session !== current ||\n" +
                    "            handshakeTimeoutGeneration != generation || historyCompleted",
            ),
        )
        assertTrue(
            "CONNECT_ATTEMPT_TIMEOUT_MS must give autoConnect headroom above 15s",
            FutanBleManager.CONNECT_ATTEMPT_TIMEOUT_MS >= 30_000L,
        )
        assertEquals(30_000L, FutanBleManager.cooldownDelayMs(1))
        assertEquals(60_000L, FutanBleManager.cooldownDelayMs(2))
        assertEquals(120_000L, FutanBleManager.cooldownDelayMs(3))
        assertEquals(240_000L, FutanBleManager.cooldownDelayMs(4))
        assertEquals(300_000L, FutanBleManager.cooldownDelayMs(5))
        assertEquals(300_000L, FutanBleManager.cooldownDelayMs(20))
        assertTrue(source.contains("armHistoryResponseTimeout(gatt, current)"))
        assertTrue(source.contains("cancelHistoryResponseTimeout()"))
        assertTrue(
            source.contains(
                "if (stopped || mBluetoothGatt !== gatt || session !== current ||\n" +
                    "            historyTimeoutGeneration != generation || !current.historyInFlight",
            ),
        )
        assertTrue(source.contains("FutanSession.Action.Authorized ->"))
    }

    @Test
    fun exportAliasIsDeterministicNonReversibleIdempotentAndPreservesNonFutanIds() {
        val qrSerial = "26100AD6517F07"
        val cbSerial = "CB123412750817"
        val aliasUpper = FutanLogRedaction.exportAliasIfFutan(qrSerial)!!
        val aliasLower = FutanLogRedaction.exportAliasIfFutan(qrSerial.lowercase())!!
        assertEquals(aliasUpper, aliasLower)
        assertTrue(aliasUpper.startsWith(FutanLogRedaction.EXPORT_ALIAS_PREFIX))
        assertFalse(aliasUpper.contains("26100AD651", ignoreCase = true))
        assertFalse(aliasUpper.contains("7F07", ignoreCase = true))
        assertEquals(aliasUpper, FutanLogRedaction.exportAliasIfFutan(aliasUpper))

        val cbAlias = FutanLogRedaction.exportAliasIfFutan(cbSerial)!!
        assertTrue(cbAlias.startsWith(FutanLogRedaction.EXPORT_ALIAS_PREFIX))
        assertFalse(aliasUpper == cbAlias)

        listOf("3MH0000ABC", "DXCM123456", "SIBI:0123456789ABCDEF", "imported", "unknown").forEach { ordinary ->
            assertEquals(ordinary, FutanLogRedaction.exportAliasIfFutan(ordinary))
            assertEquals(ordinary, tk.glucodata.SensorIdentity.exportSafeSensorId(ordinary))
        }

        // SensorIdentity delegates export/log safety and calibration ownership without vendor coupling.
        assertEquals(aliasUpper, tk.glucodata.SensorIdentity.exportSafeSensorId(qrSerial))
        assertEquals(FutanLogRedaction.REDACTED_SERIAL, tk.glucodata.SensorIdentity.logSafeSensorId(qrSerial))
        assertTrue(tk.glucodata.SensorIdentity.sharesCalibrations(aliasUpper, qrSerial))
        assertTrue(tk.glucodata.SensorIdentity.sharesCalibrations(qrSerial, aliasUpper))
        assertFalse(tk.glucodata.SensorIdentity.sharesCalibrations(aliasUpper, cbSerial))

        val sharedFiles = listOf(
            "src/mobile/java/tk/glucodata/data/HistoryExporter.kt",
            "src/mobile/java/tk/glucodata/data/ExportPackageExporter.kt",
            "src/mobile/java/tk/glucodata/data/SettingsExporter.kt",
            "src/mobile/java/tk/glucodata/data/HistoryRepository.kt",
            "src/main/java/tk/glucodata/WearSync2.kt",
            "src/main/java/tk/glucodata/WearPrefsSync.kt",
            "src/main/java/tk/glucodata/SuperGattCallback.java",
            "src/main/java/tk/glucodata/drivers/VirtualGlucoseSensorBridge.kt",
            "src/main/java/tk/glucodata/drivers/VirtualSensorNativeMirror.kt",
        )
        sharedFiles.forEach { rel ->
            val file = File("Common", rel).takeIf { it.isFile } ?: File(rel)
            assertFalse("$rel must not directly reference FutanLogRedaction", file.readText().contains("FutanLogRedaction"))
        }
    }

}
