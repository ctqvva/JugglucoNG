// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3BleManager.kt — Native Kotlin GATT manager for MicroTech AiDEX G9 (CGM3)
// split transmitters (2-year reusable transmitter + 15-day disposable probes).
//
// Stage 1 live driver:
// - Shares the 0x181F / F001 / F002 / F003 GATT profile and AES-128-CFB + CRC8/CRC16
//   primitives with AiDEX X, using CGM3's 17-B F001 pair write and renumbered F002
//   opcodes (0x01–0x2E).
// - Uses ManagedSensorUiFamily.AIDEX with its own `G9-` namespace and Cgm3Persistence
//   so existing AiDEX X / F / LinX sensors are untouched.
// - Emits key-safe wire hex diagnostics on F002/F003/adv frames so live hardware
//   differences (byte order, history row layout) can be resolved from ordinary app logs.

package tk.glucodata.drivers.aidex.cgm3

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.HistorySyncAccess
import tk.glucodata.HistoryWriteOutcome
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.VirtualGlucoseSensorBridge
import tk.glucodata.drivers.aidex.AiDexDriver
import tk.glucodata.drivers.aidex.CalibrationRecord
import tk.glucodata.drivers.aidex.native.crypto.Crc16CcittFalse

@SuppressLint("MissingPermission")
class Cgm3BleManager(
    serial: String,
    dataptr: Long = 0L,
) : SuperGattCallback(serial, 0L, SENSOR_GEN), AiDexDriver {

    companion object {
        private const val TAG = "Cgm3BLE"
        const val SENSOR_GEN = 0

        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val COMPANY_ID_MICROTECH = 0x0059
        private const val TARGET_MTU = 247

        private const val MTU_REQUEST_DELAY_MS = 250L
        private const val MTU_FALLBACK_TIMEOUT_MS = 1_500L
        private const val POST_MTU_SETTLE_MS = 750L
        private const val CCCD_STEP_TIMEOUT_MS = 2_000L
        private const val GATT_OP_TIMEOUT_MS = 10_000L
        private const val PAIR_NOTIFY_TIMEOUT_MS = 5_000L
        private const val SETUP_DEADLINE_MS = 45_000L
        private const val RECONNECT_BASE_DELAY_MS = 3_000L
        private const val RECONNECT_MAX_DELAY_MS = 60_000L
        private const val KEEPALIVE_INTERVAL_MS = 180_000L
        private const val STREAM_WATCHDOG_MS = 10L * 60L * 1000L
        private const val LIVE_STALE_CUTOFF_MS = 15L * 60L * 1000L
        private const val PROBE_START_CHANGE_THRESHOLD_MS = 60_000L
        private const val BROADCAST_DEDUP_MS = 70_000L
        private const val MAX_HISTORY_PAGES_PER_SYNC = 12
        private const val MGDL_PER_MMOL = 18.0182f

        internal fun liveLane(glucoseMgdl: Float, unit: Int): LiveReadingLanes =
            LiveReadingLanes.stock(if (unit == 1) glucoseMgdl / MGDL_PER_MMOL else glucoseMgdl, Float.NaN)
    }

    enum class Phase {
        IDLE,
        CONNECTING,
        MTU_NEGOTIATING,
        DISCOVERING_SERVICES,
        CCCD_CHAIN,
        KEY_EXCHANGE,
        SYNCING,
        STREAMING,
        ERROR,
    }

    private sealed class GattOp {
        data class Write(
            val characteristic: BluetoothGattCharacteristic,
            val payload: ByteArray,
            val label: String,
        ) : GattOp()

        data class Read(
            val characteristic: BluetoothGattCharacteristic,
            val label: String,
        ) : GattOp()
    }

    @Volatile var phase: Phase = Phase.IDLE
        private set

    @Volatile private var linkUp: Boolean = false
    @Volatile private var deviceRejected: Boolean = false
    @Volatile private var pausedState: Boolean = false
    @Volatile private var broadcastOnly: Boolean = false
    @Volatile private var detailedStatusText: String = "Idle"
    @Volatile private var advertisedName: String = ""
    @Volatile private var probeSerial: String = ""
    @Volatile private var sensorStartMs: Long = 0L
    @Volatile private var lastReadingMs: Long = 0L
    @Volatile private var lastBroadcastPublishedMs: Long = 0L
    @Volatile private var lastPublishedOffsetMin: Int = -1
    @Volatile private var lastStatusOffsetMin: Int = -1
    @Volatile private var probeSessionGen: Long = 0L
    @Volatile private var batteryMv: Int = 0
    @Volatile private var firmwareStr: String = ""
    @Volatile private var hardwareStr: String = ""
    @Volatile private var modelStr: String = "AiDEX G9"
    @Volatile private var consecutiveFailures: Int = 0
    @Volatile private var historyPagesRequested: Int = 0
    @Volatile private var historyRangeEnd: Int = -1

    // ---- Background HandlerThread ----

    private val threadName = "Cgm3-$serial"
    private var handlerThread = HandlerThread(threadName).also { it.start() }
    private var liveHandler = Handler(handlerThread.looper)
    private var handlerQuit = false

    private val handler: Handler
        @Synchronized get() {
            if (handlerQuit && !stop) {
                handlerThread = HandlerThread(threadName).also { it.start() }
                liveHandler = Handler(handlerThread.looper)
                handlerQuit = false
            }
            return liveHandler
        }

    @Synchronized
    private fun quitHandlerThread() {
        liveHandler.removeCallbacksAndMessages(null)
        handlerQuit = true
        runCatching { handlerThread.quitSafely() }
    }

    // ---- Locks & GATT session handles ----

    private val stateLock = Any()
    private val readingLock = Any()

    private var charF001: BluetoothGattCharacteristic? = null
    private var charF002: BluetoothGattCharacteristic? = null
    private var charF003: BluetoothGattCharacteristic? = null

    private var keyExchange: Cgm3KeyExchange? = null
    private var commandBuilder: Cgm3CommandBuilder? = null
    private var attemptedLegacyPair: Boolean = false
    private var awaitingPairNotify: Boolean = false
    private var triedBondedReconnect: Boolean = false

    private val cccdPending = ArrayDeque<BluetoothGattCharacteristic>()
    private var activeCccdUuid: UUID? = null
    private val gattQueue = ArrayDeque<GattOp>()
    private var gattOpInFlight: GattOp? = null
    private var discoveryStartedForGatt: BluetoothGatt? = null

    init {
        Applic.app?.let { ctx ->
            Cgm3Persistence.loadRecord(ctx, SerialNumber)?.let { rec ->
                if (rec.btAddress.isNotBlank() && mActiveDeviceAddress.isNullOrBlank()) {
                    mActiveDeviceAddress = rec.btAddress
                }
                if (rec.advertisedName.isNotBlank()) advertisedName = rec.advertisedName
                if (rec.probeSerial.isNotBlank()) probeSerial = rec.probeSerial
                if (rec.startTimeMs > 0L) sensorStartMs = rec.startTimeMs
                if (rec.firmwareVersion.isNotBlank()) firmwareStr = rec.firmwareVersion
                if (rec.hardwareVersion.isNotBlank()) hardwareStr = rec.hardwareVersion
                if (rec.modelName.isNotBlank()) modelStr = rec.modelName
            }
        }
    }

    // ---- ManagedBluetoothSensorDriver / AiDexDriver contract ----

    override var viewMode: Int = 0

    override val isPaused: Boolean get() = pausedState || stop
    override val broadcastOnlyConnection: Boolean get() = broadcastOnly
    override val vendorFirmwareVersion: String get() = firmwareStr
    override val vendorHardwareVersion: String get() = hardwareStr
    override val vendorModelName: String get() = modelStr
    override val resetCompensationEnabled: Boolean get() = false

    override fun hasNativeSensorBacking(): Boolean = false
    override fun shouldUseNativeHistorySync(): Boolean = false
    override fun managesLiveRoomStorage(): Boolean = true
    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false
    override fun supportsResetAction(): Boolean = false
    override fun supportsManualCalibration(): Boolean = true
    override fun getSensorReportedWearDays(): Int = Cgm3Session.PROBE_MAX_DAYS

    override fun getDetailedBleStatus(): String = detailedStatusText

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        Cgm3IdentityAdapter.matchesCallbackId(SerialNumber, sensorId.orEmpty())

    override fun isVendorPaired(): Boolean {
        val ctx = Applic.app ?: return keyExchange?.pairKey != null || keyExchange?.isComplete == true
        return keyExchange?.isComplete == true ||
            Cgm3Persistence.loadPairKey(ctx, SerialNumber) != null ||
            Cgm3Persistence.loadSessionKey(ctx, SerialNumber) != null
    }

    override fun isVendorConnected(): Boolean = linkUp && (phase == Phase.SYNCING || phase == Phase.STREAMING)

    override fun getCalibrationRecords(): List<CalibrationRecord> = emptyList()
    override fun getBatteryMillivolts(): Int = batteryMv

    override fun isSensorExpired(): Boolean {
        val start = sensorStartMs
        if (start <= 0L) return false
        val endMs = start + Cgm3Session.PROBE_MAX_DAYS.toLong() * 24L * 3600_000L
        return System.currentTimeMillis() >= endMs
    }

    override fun getSensorAgeHours(): Int {
        val start = sensorStartMs
        if (start <= 0L) return -1
        return ((System.currentTimeMillis() - start).coerceAtLeast(0L) / 3600_000L).toInt()
    }

    override fun getSensorRemainingHours(): Int {
        val start = sensorStartMs
        if (start <= 0L) return -1
        val endMs = start + Cgm3Session.PROBE_MAX_DAYS.toLong() * 24L * 3600_000L
        val rem = endMs - System.currentTimeMillis()
        return if (rem <= 0L) 0 else (rem / 3600_000L).toInt()
    }

    override fun getManagedUiSnapshot(activeSensorId: String?): ManagedSensorUiSnapshot {
        val bare = Cgm3SerialIdentity.bareSerial(SerialNumber)
        val display = buildString {
            append(advertisedName.ifBlank { "AiDEX G9 ($bare)" })
            if (probeSerial.isNotBlank()) {
                append(" · ")
                append(probeSerial)
            }
        }
        val startMs = sensorStartMs
        val officialEndMs = if (startMs > 0L) {
            startMs + Cgm3Session.PROBE_MAX_DAYS.toLong() * 24L * 3600_000L
        } else {
            0L
        }
        return ManagedSensorUiSnapshot(
            serial = SerialNumber,
            displayName = display,
            deviceAddress = mActiveDeviceAddress ?: "Unknown",
            uiFamily = ManagedSensorUiFamily.AIDEX,
            connectionStatus = constatstatusstr?.takeIf { it.startsWith("Status=") }.orEmpty(),
            detailedStatus = detailedStatusText,
            subtitleStatus = detailedStatusText,
            startTimeMs = startMs,
            officialEndMs = officialEndMs,
            expectedEndMs = officialEndMs,
            isUiEnabled = !isPaused,
            isActive = activeSensorId != null && matchesManagedSensorId(activeSensorId),
            rssi = readrssi,
            dataptr = 0L,
            viewMode = viewMode,
            supportsDisplayModes = supportsDisplayModes(),
            supportsManualCalibration = supportsManualCalibration(),
            supportsHardwareReset = false,
            isVendorPaired = isVendorPaired(),
            isVendorConnected = isVendorConnected(),
            batteryMillivolts = batteryMv,
            isSensorExpired = isSensorExpired(),
            sensorRemainingHours = getSensorRemainingHours(),
            sensorAgeHours = getSensorAgeHours(),
            vendorFirmware = firmwareStr,
            vendorHardware = hardwareStr,
            vendorModel = modelStr,
            vendorBrand = "G9",
        )
    }

    // ---- BLE Identity & Scan Matching ----

    override fun getService(): UUID = Cgm3Opcodes.SERVICE_UUID

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean =
        Cgm3SerialIdentity.matchesScannedDevice(
            canonicalId = SerialNumber,
            knownAddress = mActiveDeviceAddress,
            knownAdvertisedName = advertisedName,
            scannedAddress = address,
            scannedName = deviceName,
        )

    override fun onScanResult(result: ScanResult) {
        super.onScanResult(result)
        val device = result.device
        val addr = runCatching { device?.address }.getOrNull().orEmpty()
        val scanName = result.scanRecord?.deviceName?.trim()
            ?: runCatching { device?.name?.trim() }.getOrNull().orEmpty()
        if (addr.isNotBlank() && mActiveDeviceAddress.isNullOrBlank()) {
            mActiveDeviceAddress = addr
            Applic.app?.let { Cgm3Persistence.updateBtAddress(it, SerialNumber, addr) }
        }
        if (scanName.isNotBlank() && scanName != advertisedName) {
            advertisedName = scanName
            Applic.app?.let { Cgm3Persistence.updateAdvertisedName(it, SerialNumber, scanName) }
        }
        val mfr = result.scanRecord?.manufacturerSpecificData
        if (mfr != null && mfr.size() > 0) {
            for (i in 0 until mfr.size()) {
                val companyId = mfr.keyAt(i)
                val payload = mfr.valueAt(i) ?: continue
                Log.i(
                    TAG,
                    "G9 adv ($SerialNumber) name='$scanName' addr=$addr rssi=${result.rssi} " +
                        "company=0x${companyId.toString(16)} data=${Cgm3Parser.hexSummary(payload)}",
                )
                if (companyId == COMPANY_ID_MICROTECH) {
                    handleBroadcastManufacturerPayload(payload)
                }
            }
        }
    }

    /**
     * Keep unauthenticated manufacturer advertisements strictly diagnostic-only:
     * a nearby advertiser could spoof a saved name and company ID 0x0059 without
     * possessing the transmitter's key, so never publish readings from plaintext ads.
     */
    private fun handleBroadcastManufacturerPayload(payload: ByteArray) {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastBroadcastPublishedMs < BROADCAST_DEDUP_MS) return
        val decoded = Cgm3Parser.parseLiveFrame(payload) ?: return
        lastBroadcastPublishedMs = nowMs
        Log.i(
            TAG,
            "G9 adv diagnostic decode (not published, unauthenticated) via ${decoded.decoder}: " +
                "${decoded.glucoseMgDl} mg/dL offset=${decoded.timeOffsetMinutes} trend=${decoded.trend}",
        )
    }

    // ---- BLE Lifecycle ----

    private fun updateStatus(newPhase: Phase, text: String) {
        phase = newPhase
        detailedStatusText = text
        UiRefreshBus.requestStatusRefresh()
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop || pausedState) return false
        if (deviceRejected) {
            Log.i(TAG, "Not connecting $SerialNumber: previous device was rejected; waiting for user reconnect")
            return false
        }
        if (broadcastOnly) {
            updateStatus(Phase.IDLE, "Broadcast-only")
            return false
        }
        if (phase != Phase.IDLE && phase != Phase.ERROR) {
            if (mBluetoothGatt != null || mActiveBluetoothDevice != null) {
                Log.d(TAG, "Skipping duplicate connect for $SerialNumber in phase=$phase")
                return true
            }
        }
        if (mActiveBluetoothDevice == null) {
            mActiveBluetoothDevice = knownDevice()
        }
        updateStatus(Phase.CONNECTING, "Connecting…")
        val scheduled = super.connectDevice(delayMillis)
        if (!scheduled && phase == Phase.CONNECTING) {
            updateStatus(Phase.IDLE, "Scanning…")
        }
        armSetupDeadline()
        return scheduled
    }

    private fun knownDevice(): android.bluetooth.BluetoothDevice? {
        val addr = mActiveDeviceAddress?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) } ?: return null
        val adapter = (Applic.app?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return null
        return runCatching { adapter.getRemoteDevice(addr) }.getOrNull()
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onConnectionStateChange: stale callback, ignoring")
            return
        }
        noteFirstGattCallback("onConnectionStateChange", gatt)
        Log.i(TAG, "G9 onConnectionStateChange status=$status newState=$newState ($SerialNumber)")
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            linkUp = true
            consecutiveFailures = 0
            gatt.device?.address?.let { addr ->
                mActiveDeviceAddress = addr
                Applic.app?.let { Cgm3Persistence.updateBtAddress(it, SerialNumber, addr) }
            }
            handler.post {
                if (stop || gatt !== mBluetoothGatt) return@post
                armSetupDeadline()
                updateStatus(Phase.MTU_NEGOTIATING, "Negotiating MTU…")
                handler.postDelayed({
                    if (stop || gatt !== mBluetoothGatt) return@postDelayed
                    val requested = runCatching { gatt.requestMtu(TARGET_MTU) }.getOrDefault(false)
                    Log.i(TAG, "G9 requestMtu($TARGET_MTU) -> $requested")
                    handler.removeCallbacks(mtuFallbackRunnable)
                    handler.postDelayed(mtuFallbackRunnable, MTU_FALLBACK_TIMEOUT_MS)
                }, MTU_REQUEST_DELAY_MS)
            }
        } else {
            linkUp = false
            handler.post {
                if (gatt !== mBluetoothGatt) return@post
                clearTimers()
                resetSessionState()
                closeGattTransport()
                if (!stop && !pausedState && !deviceRejected) {
                    consecutiveFailures++
                    val delay = computeReconnectDelayMs()
                    updateStatus(Phase.IDLE, "Disconnected (status=$status), retrying in ${delay / 1000}s")
                    scheduleReconnect(delay)
                } else if (!deviceRejected) {
                    updateStatus(Phase.IDLE, "Paused")
                }
            }
        }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onMtuChanged: stale callback, ignoring")
            return
        }
        Log.i(TAG, "G9 onMtuChanged mtu=$mtu status=$status")
        handler.post {
            if (stop || gatt !== mBluetoothGatt) return@post
            handler.removeCallbacks(mtuFallbackRunnable)
            scheduleServiceDiscovery(gatt)
        }
    }

    private fun scheduleServiceDiscovery(gatt: BluetoothGatt) {
        if (discoveryStartedForGatt === gatt) return
        discoveryStartedForGatt = gatt
        updateStatus(Phase.DISCOVERING_SERVICES, "Discovering services…")
        handler.postDelayed({
            if (stop || gatt !== mBluetoothGatt) return@postDelayed
            val started = runCatching { gatt.discoverServices() }.getOrDefault(false)
            Log.i(TAG, "G9 discoverServices -> $started")
            if (!started) {
                dropAndReconnect("discoverServices-failed")
            }
        }, POST_MTU_SETTLE_MS)
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onServicesDiscovered: stale callback, ignoring")
            return
        }
        Log.i(TAG, "G9 onServicesDiscovered status=$status services=${gatt.services?.size ?: 0}")
        handler.post {
            if (stop || gatt !== mBluetoothGatt) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) {
                dropAndReconnect("discovery-status-$status")
                return@post
            }
            logDiscoveredGattTable(gatt)
            val svc = gatt.getService(Cgm3Opcodes.SERVICE_UUID)
            if (svc == null) {
                Log.e(TAG, "G9 service 0x181F missing on ${gatt.device?.address}")
                rejectDevice("missing-0x181f", gatt)
                return@post
            }
            charF001 = svc.getCharacteristic(Cgm3Opcodes.CHAR_PRIVATE)
            charF002 = svc.getCharacteristic(Cgm3Opcodes.CHAR_COMMAND)
            charF003 = svc.getCharacteristic(Cgm3Opcodes.CHAR_NOTIFY)
            if (charF001 == null || charF002 == null || charF003 == null) {
                Log.e(
                    TAG,
                    "G9 missing characteristics: f001=${charF001 != null} " +
                        "f002=${charF002 != null} f003=${charF003 != null}",
                )
                rejectDevice("missing-f00x", gatt)
                return@post
            }
            startCccdChain(gatt)
        }
    }

    private fun logDiscoveredGattTable(gatt: BluetoothGatt) {
        val summary = gatt.services.orEmpty().joinToString(" | ") { svc ->
            val chars = svc.characteristics.orEmpty().joinToString(",") { ch ->
                "${shortUuid(ch.uuid)}(p=0x${ch.properties.toString(16)})"
            }
            "${shortUuid(svc.uuid)}[$chars]"
        }
        Log.i(TAG, "G9 GATT table ($SerialNumber): $summary")
    }

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().lowercase()
        return if (s.endsWith("-0000-1000-8000-00805f9b34fb") && s.startsWith("0000")) {
            "0x${s.substring(4, 8)}"
        } else {
            s
        }
    }

    // ---- CCCD Enable Chain (F001 -> F002 -> F003) ----

    private fun startCccdChain(gatt: BluetoothGatt) {
        updateStatus(Phase.CCCD_CHAIN, "Enabling notifications…")
        cccdPending.clear()
        listOfNotNull(charF001, charF002, charF003).forEach { cccdPending.addLast(it) }
        enableNextCccd(gatt)
    }

    private fun enableNextCccd(gatt: BluetoothGatt) {
        if (stop || gatt !== mBluetoothGatt) return
        handler.removeCallbacks(cccdTimeoutRunnable)
        val next = cccdPending.removeFirstOrNull()
        if (next == null) {
            activeCccdUuid = null
            beginKeyExchange(gatt)
            return
        }
        activeCccdUuid = next.uuid
        runCatching { gatt.setCharacteristicNotification(next, true) }
        val cccd = next.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            Log.w(TAG, "G9 no CCCD descriptor on ${shortUuid(next.uuid)}, advancing")
            enableNextCccd(gatt)
            return
        }
        val value = if ((next.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
            (next.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
        ) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        cccd.value = value
        val ok = runCatching { gatt.writeDescriptor(cccd) }.getOrDefault(false)
        Log.i(TAG, "G9 enable CCCD ${shortUuid(next.uuid)} -> $ok")
        if (!ok) {
            enableNextCccd(gatt)
        } else {
            handler.postDelayed(cccdTimeoutRunnable, CCCD_STEP_TIMEOUT_MS)
        }
    }

    override fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onDescriptorWrite: stale callback, ignoring")
            return
        }
        val charUuid = descriptor.characteristic.uuid
        Log.i(TAG, "G9 onDescriptorWrite ${shortUuid(charUuid)} status=$status")
        handler.post {
            if (stop || gatt !== mBluetoothGatt) return@post
            if (phase == Phase.CCCD_CHAIN && charUuid == activeCccdUuid) {
                enableNextCccd(gatt)
            } else if (phase == Phase.CCCD_CHAIN) {
                Log.w(
                    TAG,
                    "G9 ignoring late/mismatched CCCD write for ${shortUuid(charUuid)} " +
                        "(expected ${activeCccdUuid?.let(::shortUuid)})",
                )
            }
        }
    }

    // ---- Key Exchange (F001 17-B pair -> F001 notify -> F002 17-B BOND) ----

    private fun beginKeyExchange(gatt: BluetoothGatt) {
        updateStatus(Phase.KEY_EXCHANGE, "Authenticating…")
        val ctx = Applic.app
        val material = ctx?.let { Cgm3Persistence.loadTransmitterMaterial(it, SerialNumber) }
        val savedSession = ctx?.let { Cgm3Persistence.loadSessionKey(it, SerialNumber) }
        val savedPair = ctx?.let { Cgm3Persistence.loadPairKey(it, SerialNumber) }

        val kx = Cgm3KeyExchange(
            transmitterId = SerialNumber,
            pairingMaterial = material,
            preloadedSessionKey = savedSession,
        )
        if (savedPair != null) {
            kx.restorePairKey(savedPair)
        }
        keyExchange = kx
        commandBuilder = Cgm3CommandBuilder(kx)
        attemptedLegacyPair = false
        awaitingPairNotify = false
        triedBondedReconnect = false

        Log.i(
            TAG,
            "G9 key exchange init ($SerialNumber): material=${kx.materialSource} " +
                "hasSavedPair=${savedPair != null} hasSavedSession=${savedSession != null}",
        )

        val f002 = charF002 ?: return dropAndReconnect("f002-null")
        if (savedPair != null) {
            // Bonded reconnect: try reading 17-B BOND from F002 first.
            triedBondedReconnect = true
            enqueueGattOp(gatt, GattOp.Read(f002, "BOND-read-bonded"))
        } else {
            sendFreshPairWrite(gatt, legacy16 = false)
        }
    }

    private fun sendFreshPairWrite(gatt: BluetoothGatt, legacy16: Boolean) {
        val kx = keyExchange ?: return
        val f001 = charF001 ?: return dropAndReconnect("f001-null")
        val payload = if (legacy16) kx.buildLegacyPairCommand() else kx.buildPairCommand()
        awaitingPairNotify = true
        Log.i(TAG, "G9 writing F001 pair challenge (${payload.size}B, legacy=$legacy16, src=${kx.materialSource})")
        enqueueGattOp(gatt, GattOp.Write(f001, payload, if (legacy16) "F001-pair-16B" else "F001-pair-17B"))
        handler.removeCallbacks(pairNotifyTimeoutRunnable)
        handler.postDelayed(pairNotifyTimeoutRunnable, PAIR_NOTIFY_TIMEOUT_MS)
    }

    // ---- GATT Queue & Callbacks ----

    private fun enqueueGattOp(gatt: BluetoothGatt, op: GattOp) {
        synchronized(stateLock) {
            if (stop || gatt !== mBluetoothGatt) return
            gattQueue.addLast(op)
            pumpGattQueueLocked(gatt)
        }
    }

    private fun pumpGattQueueLocked(gatt: BluetoothGatt) {
        if (stop || gatt !== mBluetoothGatt || gattOpInFlight != null) return
        val next = gattQueue.removeFirstOrNull() ?: return
        gattOpInFlight = next
        val started = when (next) {
            is GattOp.Write -> {
                next.characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                next.characteristic.value = next.payload
                runCatching { gatt.writeCharacteristic(next.characteristic) }.getOrDefault(false)
            }
            is GattOp.Read -> {
                runCatching { gatt.readCharacteristic(next.characteristic) }.getOrDefault(false)
            }
        }
        if (!started) {
            Log.w(TAG, "G9 GATT op failed to start: ${opLabel(next)}")
            gattOpInFlight = null
            handler.post { dropAndReconnect("gatt-start-failed-${opLabel(next)}") }
            return
        }
        handler.removeCallbacks(gattOpTimeoutRunnable)
        handler.postDelayed(gattOpTimeoutRunnable, GATT_OP_TIMEOUT_MS)
    }

    private fun completeGattOp(gatt: BluetoothGatt, uuid: UUID, isWrite: Boolean): Boolean {
        synchronized(stateLock) {
            if (gatt !== mBluetoothGatt) return false
            val active = gattOpInFlight ?: return false
            val matches = when (active) {
                is GattOp.Write -> isWrite && active.characteristic.uuid == uuid
                is GattOp.Read -> !isWrite && active.characteristic.uuid == uuid
            }
            if (!matches) {
                Log.w(
                    TAG,
                    "G9 ignoring late/mismatched GATT completion (${shortUuid(uuid)}, write=$isWrite) " +
                        "while awaiting ${opLabel(active)}",
                )
                return false
            }
            gattOpInFlight = null
            handler.removeCallbacks(gattOpTimeoutRunnable)
            pumpGattQueueLocked(gatt)
            return true
        }
    }

    private fun opLabel(op: GattOp): String = when (op) {
        is GattOp.Write -> op.label
        is GattOp.Read -> op.label
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onCharacteristicWrite: stale callback, ignoring")
            return
        }
        val uuid = characteristic.uuid
        Log.i(TAG, "G9 onCharacteristicWrite ${shortUuid(uuid)} status=$status")
        handler.post {
            if (stop || gatt !== mBluetoothGatt) return@post
            if (!completeGattOp(gatt, uuid, isWrite = true)) return@post
            if (uuid == Cgm3Opcodes.CHAR_PRIVATE && status != BluetoothGatt.GATT_SUCCESS && phase == Phase.KEY_EXCHANGE) {
                if (!attemptedLegacyPair) {
                    attemptedLegacyPair = true
                    Log.w(TAG, "G9 17-B F001 write failed (status=$status); retrying 16-B fallback")
                    sendFreshPairWrite(gatt, legacy16 = true)
                } else {
                    tryPreloadedSessionOrReconnect(gatt, "f001-write-status-$status")
                }
            }
        }
    }

    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onCharacteristicRead: stale callback, ignoring")
            return
        }
        val uuid = characteristic.uuid
        val value = characteristic.value?.copyOf() ?: ByteArray(0)
        Log.i(TAG, "G9 onCharacteristicRead ${shortUuid(uuid)} status=$status len=${value.size}")
        handler.post {
            if (stop || gatt !== mBluetoothGatt) return@post
            if (!completeGattOp(gatt, uuid, isWrite = false)) return@post
            if (uuid == Cgm3Opcodes.CHAR_COMMAND && phase == Phase.KEY_EXCHANGE) {
                handleBondReadResponse(gatt, status, value)
            }
        }
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        if (gatt !== mBluetoothGatt) {
            Log.w(TAG, "onCharacteristicChanged: stale callback, ignoring")
            return
        }
        val uuid = characteristic.uuid
        val value = characteristic.value?.copyOf() ?: return
        handler.post {
            if (stop || gatt !== mBluetoothGatt) return@post
            when (uuid) {
                Cgm3Opcodes.CHAR_PRIVATE -> handleF001Notify(gatt, value)
                Cgm3Opcodes.CHAR_COMMAND -> handleF002Notify(gatt, value)
                Cgm3Opcodes.CHAR_NOTIFY -> handleF003Notify(value)
                else -> Log.d(TAG, "G9 notify on ${shortUuid(uuid)} len=${value.size}")
            }
        }
    }

    private fun handleF001Notify(gatt: BluetoothGatt, data: ByteArray) {
        handler.removeCallbacks(pairNotifyTimeoutRunnable)
        awaitingPairNotify = false
        val kx = keyExchange ?: return
        Log.i(TAG, "G9 F001 notify received (${data.size}B)")
        if (!kx.onPairKeyReceived(data)) {
            Log.w(TAG, "G9 F001 notify rejected (${data.size}B)")
            if (!attemptedLegacyPair) {
                attemptedLegacyPair = true
                sendFreshPairWrite(gatt, legacy16 = true)
            } else {
                tryPreloadedSessionOrReconnect(gatt, "f001-notify-invalid")
            }
            return
        }
        kx.pairKey?.let { pk -> Applic.app?.let { Cgm3Persistence.savePairKey(it, SerialNumber, pk) } }
        val f002 = charF002 ?: return dropAndReconnect("f002-null")
        enqueueGattOp(gatt, GattOp.Read(f002, "BOND-read-fresh"))
    }

    private fun handleBondReadResponse(gatt: BluetoothGatt, status: Int, data: ByteArray) {
        val kx = keyExchange ?: return
        if (status == BluetoothGatt.GATT_SUCCESS && kx.decryptBond(data)) {
            Log.i(TAG, "G9 BOND verified (${data.size}B) — encrypted session active")
            kx.sessionKey?.let { sk -> Applic.app?.let { Cgm3Persistence.saveSessionKey(it, SerialNumber, sk) } }
            beginPostAuthSync(gatt)
            return
        }
        Log.w(TAG, "G9 BOND read failed (status=$status len=${data.size} bonded=$triedBondedReconnect)")
        if (triedBondedReconnect) {
            triedBondedReconnect = false
            kx.reset(preserveSessionKey = true)
            sendFreshPairWrite(gatt, legacy16 = false)
        } else {
            tryPreloadedSessionOrReconnect(gatt, "bond-verify-failed")
        }
    }

    private fun tryPreloadedSessionOrReconnect(gatt: BluetoothGatt, reason: String) {
        val kx = keyExchange
        if (kx != null && kx.isComplete) {
            Log.w(TAG, "G9 falling back to preloaded cloud sessionKey after $reason")
            beginPostAuthSync(gatt)
        } else {
            dropAndReconnect(reason)
        }
    }

    // ---- Post-Auth Sync & Command Dispatch ----

    private fun beginPostAuthSync(gatt: BluetoothGatt) {
        handler.removeCallbacks(setupDeadlineRunnable)
        updateStatus(Phase.SYNCING, "Syncing transmitter…")
        historyPagesRequested = 0
        historyRangeEnd = -1
        val cb = commandBuilder ?: return
        val f002 = charF002 ?: return

        fun sendCmd(label: String, encrypted: ByteArray?) {
            if (encrypted != null) {
                enqueueGattOp(gatt, GattOp.Write(f002, encrypted, label))
            }
        }
        sendCmd("KEEP_CONNECTION", cb.keepConnection(true))
        sendCmd("GET_START_TIME", cb.getStartTime())
        sendCmd("GET_SENSOR_SN", cb.getSensorSn())
        sendCmd("GET_SENSOR_NUM", cb.getSensorNum())
        sendCmd("GET_STATUS", cb.getStatus())
        sendCmd("ENABLE_BROADCAST", cb.enableBroadcastData(true))
        sendCmd("GET_HISTORY_RANGE", cb.getHistoryRange())

        updateStatus(Phase.STREAMING, "Connected")
        armStreamWatchdog()
        armKeepalive()
    }

    private fun handleF002Notify(gatt: BluetoothGatt, encrypted: ByteArray) {
        val kx = keyExchange ?: return
        val plain = kx.decrypt(encrypted)
        if (plain == null || plain.isEmpty()) {
            Log.w(TAG, "G9 F002 decrypt failed (${encrypted.size}B)")
            return
        }
        val crcOk = Crc16CcittFalse.validateResponse(plain)
        val op = plain[0].toInt() and 0xFF
        Log.i(
            TAG,
            "G9 F002 RX op=0x${op.toString(16)} crcOk=$crcOk plain=${Cgm3Parser.hexSummary(plain)}",
        )
        if (!crcOk || plain.size < 4) {
            Log.w(TAG, "G9 F002 RX rejected: invalid CRC-16 or truncated payload (op=0x${op.toString(16)}, len=${plain.size})")
            return
        }
        // Strip leading [opcode, status] and trailing [CRC16].
        val bodyEnd = plain.size - 2
        val bodyFrom2 = if (bodyEnd > 2) plain.copyOfRange(2, bodyEnd) else ByteArray(0)
        val bodyFrom1 = if (bodyEnd > 1) plain.copyOfRange(1, bodyEnd) else ByteArray(0)

        when (op) {
            Cgm3Opcodes.GET_START_TIME -> {
                val parsed = Cgm3Parser.parseStartTime(bodyFrom2) ?: Cgm3Parser.parseStartTime(bodyFrom1)
                if (parsed != null) {
                    val epoch = parsed.toEpochMillis()
                    Log.i(
                        TAG,
                        "G9 startTime=${parsed.year}-${parsed.month}-${parsed.day} " +
                            "${parsed.hour}:${parsed.minute}:${parsed.second} order=${parsed.byteOrder} epoch=$epoch",
                    )
                    if (epoch != null && epoch > 0L) {
                        val previousStart = sensorStartMs
                        if (previousStart > 0L && kotlin.math.abs(epoch - previousStart) > PROBE_START_CHANGE_THRESHOLD_MS) {
                            Log.i(TAG, "G9 new probe start detected ($previousStart -> $epoch) — resetting history progress")
                            onProbeSessionChanged()
                        }
                        sensorStartMs = epoch
                        Applic.app?.let { Cgm3Persistence.updateStartTimeMs(it, SerialNumber, epoch) }
                        UiRefreshBus.requestStatusRefresh()
                    }
                }
            }
            Cgm3Opcodes.GET_SENSOR_SN -> {
                val sn = Cgm3Parser.parseSensorSnResponse(bodyFrom2)
                    ?: Cgm3Parser.parseSensorSnResponse(bodyFrom1)
                if (sn != null) {
                    Log.i(TAG, "G9 probe SN=$sn")
                    val previousSn = probeSerial
                    if (previousSn.isNotBlank() && !previousSn.equals(sn, ignoreCase = true)) {
                        Log.i(TAG, "G9 probe swap detected ($previousSn -> $sn) — resetting history progress")
                        onProbeSessionChanged()
                    }
                    probeSerial = sn
                    Applic.app?.let { Cgm3Persistence.updateProbeSerial(it, SerialNumber, sn) }
                    UiRefreshBus.requestStatusRefresh()
                }
            }
            Cgm3Opcodes.GET_SENSOR_NUM -> {
                Log.i(TAG, "G9 sensorNum payload=${Cgm3Parser.hexSummary(bodyFrom1)}")
            }
            Cgm3Opcodes.GET_STATUS -> {
                val statusBe = Cgm3Parser.parseStatus(bodyFrom2, Cgm3Parser.ByteOrder.BIG_ENDIAN)
                    ?: Cgm3Parser.parseStatus(bodyFrom1, Cgm3Parser.ByteOrder.BIG_ENDIAN)
                val statusLe = Cgm3Parser.parseStatus(bodyFrom2, Cgm3Parser.ByteOrder.LITTLE_ENDIAN)
                    ?: Cgm3Parser.parseStatus(bodyFrom1, Cgm3Parser.ByteOrder.LITTLE_ENDIAN)
                Log.i(TAG, "G9 status BE=$statusBe LE=$statusLe")
                if (statusBe != null) {
                    lastStatusOffsetMin = statusBe.word0
                }
            }
            Cgm3Opcodes.GET_HISTORY_RANGE -> {
                val range = Cgm3Parser.parseHistoryRange(bodyFrom2)
                    ?: Cgm3Parser.parseHistoryRange(bodyFrom1)
                Log.i(TAG, "G9 historyRange=$range")
                if (range != null && range.endOffsetMinutes > 0) {
                    historyRangeEnd = range.endOffsetMinutes
                    requestNextHistoryPage(gatt, range.startOffsetMinutes, range.endOffsetMinutes)
                }
            }
            Cgm3Opcodes.GET_HISTORIES, Cgm3Opcodes.GET_RAW_HISTORIES -> {
                handleHistoryPageResponse(gatt, op, bodyFrom2)
            }
            Cgm3Opcodes.SET_CALIBRATION -> {
                Log.i(TAG, "G9 calibration response: ${Cgm3Parser.hexSummary(bodyFrom1)}")
            }
            else -> {
                // Already logged full hex above for live protocol verification.
            }
        }
    }

    private fun requestNextHistoryPage(gatt: BluetoothGatt, rangeStart: Int, rangeEnd: Int) {
        val cb = commandBuilder ?: return
        val f002 = charF002 ?: return
        if (historyPagesRequested >= MAX_HISTORY_PAGES_PER_SYNC) return
        val savedOffset = Applic.app?.let { Cgm3Persistence.loadRecord(it, SerialNumber)?.lastHistoryOffset } ?: -1
        val nextOffset = maxOf(rangeStart, savedOffset + 1)
        if (nextOffset > rangeEnd) return
        historyPagesRequested++
        cb.getHistories(nextOffset)?.let { cmd ->
            Log.i(TAG, "G9 requesting history page #$historyPagesRequested from offset=$nextOffset (end=$rangeEnd)")
            enqueueGattOp(gatt, GattOp.Write(f002, cmd, "GET_HISTORIES@$nextOffset"))
        }
    }

    private fun handleHistoryPageResponse(gatt: BluetoothGatt, op: Int, body: ByteArray) {
        if (op != Cgm3Opcodes.GET_HISTORIES || body.size < 4) return
        val entries = Cgm3Parser.parseHistoryEntries(body)
        if (entries.isEmpty()) return
        val startMs = sensorStartMs
        if (startMs <= 0L) return

        val nowMs = System.currentTimeMillis()
        val plan = Cgm3Parser.planHistoryPage(entries, startMs, nowMs)
        Log.i(
            TAG,
            "G9 history page decoded ${plan.usable.size}/${entries.size} usable rows " +
                "(cursor=${plan.cursorOffset}, stoppedAtFuture=${plan.stoppedAtFuture})",
        )
        val cursorOffset = plan.cursorOffset ?: return
        val capturedSessionGen = probeSessionGen

        fun advanceAndContinueOnHandler() {
            if (stop || gatt !== mBluetoothGatt || probeSessionGen != capturedSessionGen) return
            val currentSaved = Applic.app?.let { Cgm3Persistence.loadRecord(it, SerialNumber)?.lastHistoryOffset } ?: -1
            if (cursorOffset <= currentSaved) return
            Applic.app?.let { Cgm3Persistence.updateLastHistoryOffset(it, SerialNumber, cursorOffset) }
            if (!plan.stoppedAtFuture && historyRangeEnd > cursorOffset && historyPagesRequested < MAX_HISTORY_PAGES_PER_SYNC) {
                requestNextHistoryPage(gatt, cursorOffset + 1, historyRangeEnd)
            }
        }

        // Page with only invalid/sentinel rows before any future horizon: advance past them
        // so later valid readings remain reachable without stalling on warmup/dropout pages.
        if (plan.usable.isEmpty()) {
            advanceAndContinueOnHandler()
            return
        }

        val timestamps = LongArray(plan.usable.size) { i -> plan.usable[i].second }
        val valuesMgdl = FloatArray(plan.usable.size) { i -> plan.usable[i].first.glucoseMgDl.toFloat() }
        val rawValuesMgdl = FloatArray(plan.usable.size) { 0f }
        val mirrorReadings = plan.usable.map { (entry, ts) ->
            VirtualGlucoseSensorBridge.Reading(ts, entry.glucoseMgDl.toFloat())
        }

        fun onRoomConfirmed(outcome: HistoryWriteOutcome) {
            if (outcome != HistoryWriteOutcome.PERSISTED && outcome != HistoryWriteOutcome.SKIPPED) {
                Log.w(TAG, "G9 Room history batch failed ($outcome) — not advancing lastHistoryOffset past $cursorOffset")
                return
            }
            handler.post {
                if (stop || gatt !== mBluetoothGatt || probeSessionGen != capturedSessionGen) return@post
                VirtualGlucoseSensorBridge.mirrorToNative(
                    SerialNumber,
                    mirrorReadings,
                    "AiDexG9-History",
                    ManagedSensorUiFamily.AIDEX,
                )
                UiRefreshBus.requestDataRefresh()
                advanceAndContinueOnHandler()
            }
        }

        val immediateOutcome = HistorySyncAccess.submitSensorHistoryBatch(
            SerialNumber,
            timestamps,
            valuesMgdl,
            rawValuesMgdl,
        ) { finalOutcome ->
            onRoomConfirmed(finalOutcome)
        }
        if (immediateOutcome != HistoryWriteOutcome.QUEUED) {
            onRoomConfirmed(immediateOutcome)
        }
    }

    private fun onProbeSessionChanged() {
        probeSessionGen++
        lastPublishedOffsetMin = -1
        lastStatusOffsetMin = -1
        historyRangeEnd = -1
        Applic.app?.let { Cgm3Persistence.resetProbeProgress(it, SerialNumber) }
    }

    private fun handleF003Notify(encrypted: ByteArray) {
        val kx = keyExchange ?: return
        val plain = kx.decrypt(encrypted)
        if (plain == null) {
            Log.w(TAG, "G9 F003 decrypt failed (${encrypted.size}B)")
            return
        }
        Log.i(TAG, "G9 F003 RX plain=${Cgm3Parser.hexSummary(plain)}")
        armStreamWatchdog()
        val decoded = Cgm3Parser.parseLiveFrame(plain)
        if (decoded == null) {
            Log.w(TAG, "G9 F003 frame not decoded by current hypotheses (logged raw hex above)")
            return
        }
        val nowMs = System.currentTimeMillis()
        if (decoded.timeOffsetMinutes > 0 && decoded.timeOffsetMinutes <= lastPublishedOffsetMin) {
            Log.d(
                TAG,
                "G9 F003 duplicate/older offset=${decoded.timeOffsetMinutes} <= $lastPublishedOffsetMin — skipping live publish",
            )
            return
        }
        val readingTs = Cgm3Parser.resolveLiveTimestampMs(sensorStartMs, decoded.timeOffsetMinutes, nowMs)
        if (readingTs == null) {
            Log.w(
                TAG,
                "G9 F003 implausible timestamp (start=$sensorStartMs offset=${decoded.timeOffsetMinutes} now=$nowMs) — skipping",
            )
            return
        }
        if (nowMs - readingTs > LIVE_STALE_CUTOFF_MS) {
            // Historical/delayed F003 frame: store into history without publishing as a live current reading.
            Log.i(
                TAG,
                "G9 F003 stale reading (${(nowMs - readingTs) / 60_000L}m old): " +
                    "${decoded.glucoseMgDl} mg/dL offset=${decoded.timeOffsetMinutes} — storing as history only",
            )
            HistorySyncAccess.submitSensorHistoryBatch(
                SerialNumber,
                longArrayOf(readingTs),
                floatArrayOf(decoded.glucoseMgDl),
                floatArrayOf(0f),
                null,
            )
            VirtualGlucoseSensorBridge.mirrorToNative(
                SerialNumber,
                listOf(VirtualGlucoseSensorBridge.Reading(readingTs, decoded.glucoseMgDl)),
                "AiDexG9-Delayed",
                ManagedSensorUiFamily.AIDEX,
            )
            return
        }
        Log.i(
            TAG,
            "G9 live glucose (${decoded.decoder}): ${decoded.glucoseMgDl} mg/dL " +
                "offset=${decoded.timeOffsetMinutes} trend=${decoded.trend} ts=$readingTs",
        )
        if (decoded.timeOffsetMinutes > 0) {
            lastPublishedOffsetMin = decoded.timeOffsetMinutes
        }
        publishReading(decoded.glucoseMgDl, decoded.trend, readingTs)
    }

    private fun publishReading(
        mgdl: Float,
        trend: Float,
        timestampMs: Long,
    ) {
        synchronized(readingLock) {
            if (stop || !linkUp) return
            lastReadingMs = timestampMs
            markLocalReadingAccepted(timestampMs)
            val safeTrend = if (trend.isFinite()) trend else 0f
            HistorySyncAccess.storeCurrentReadingAsync(timestampMs, mgdl, 0f, safeTrend, SerialNumber)
            VirtualGlucoseSensorBridge.mirrorToNative(
                SerialNumber,
                listOf(VirtualGlucoseSensorBridge.Reading(timestampMs = timestampMs, glucoseMgdl = mgdl)),
                "AiDexG9",
                ManagedSensorUiFamily.AIDEX,
            )
            runCatching {
                if (Natives.sensorFinishedById(SerialNumber)) {
                    Natives.unfinishSensorById(SerialNumber)
                }
            }
            SuperGattCallback.processExternalCurrentReading(
                SerialNumber,
                liveLane(mgdl, Applic.unit),
                safeTrend,
                timestampMs,
                SENSOR_GEN,
            )
        }
        UiRefreshBus.requestDataRefresh()
    }

    // ---- Watchdogs, Keepalive & Reconnect ----

    private val mtuFallbackRunnable = Runnable {
        val gatt = mBluetoothGatt ?: return@Runnable
        if (!stop && phase == Phase.MTU_NEGOTIATING) {
            Log.w(TAG, "G9 MTU callback timed out — proceeding to service discovery")
            scheduleServiceDiscovery(gatt)
        }
    }

    private val cccdTimeoutRunnable = Runnable {
        val gatt = mBluetoothGatt ?: return@Runnable
        if (!stop && phase == Phase.CCCD_CHAIN) {
            Log.w(TAG, "G9 CCCD write timed out on ${activeCccdUuid?.let(::shortUuid)} — advancing")
            enableNextCccd(gatt)
        }
    }

    private val pairNotifyTimeoutRunnable = Runnable {
        val gatt = mBluetoothGatt ?: return@Runnable
        if (!stop && phase == Phase.KEY_EXCHANGE && awaitingPairNotify) {
            awaitingPairNotify = false
            if (!attemptedLegacyPair) {
                attemptedLegacyPair = true
                Log.w(TAG, "G9 no F001 notify after 17-B write — retrying 16-B fallback")
                sendFreshPairWrite(gatt, legacy16 = true)
            } else {
                tryPreloadedSessionOrReconnect(gatt, "pair-notify-timeout")
            }
        }
    }

    private val gattOpTimeoutRunnable = Runnable {
        val op = synchronized(stateLock) { gattOpInFlight }
        if (!stop && op != null) {
            Log.w(TAG, "G9 GATT op timed out: ${opLabel(op)} — reconnecting")
            dropAndReconnect("gatt-op-timeout")
        }
    }

    private val setupDeadlineRunnable = Runnable {
        if (!stop && phase != Phase.STREAMING && phase != Phase.IDLE) {
            Log.w(TAG, "G9 setup deadline expired in phase=$phase — reconnecting")
            dropAndReconnect("setup-timeout-$phase")
        }
    }

    private val keepaliveRunnable: Runnable = Runnable {
        val gatt = mBluetoothGatt
        if (stop || phase != Phase.STREAMING || gatt == null) return@Runnable
        commandBuilder?.getStatus()?.let { cmd ->
            charF002?.let { f002 -> enqueueGattOp(gatt, GattOp.Write(f002, cmd, "KEEPALIVE-GET_STATUS")) }
        }
        armKeepalive()
    }

    private val streamWatchdogRunnable = Runnable {
        if (stop || phase != Phase.STREAMING) return@Runnable
        val elapsed = System.currentTimeMillis() - lastReadingMs
        if (lastReadingMs > 0L && elapsed < STREAM_WATCHDOG_MS) {
            armStreamWatchdog()
            return@Runnable
        }
        Log.w(TAG, "G9 stream watchdog expired (${elapsed / 1000}s quiet) — reconnecting")
        dropAndReconnect("stream-watchdog")
    }

    private val reconnectRunnable = Runnable {
        if (!stop && !pausedState) {
            connectDevice(0)
        }
    }

    private fun armSetupDeadline() {
        handler.removeCallbacks(setupDeadlineRunnable)
        handler.postDelayed(setupDeadlineRunnable, SETUP_DEADLINE_MS)
    }

    private fun armKeepalive() {
        handler.removeCallbacks(keepaliveRunnable)
        handler.postDelayed(keepaliveRunnable, KEEPALIVE_INTERVAL_MS)
    }

    private fun armStreamWatchdog() {
        handler.removeCallbacks(streamWatchdogRunnable)
        handler.postDelayed(streamWatchdogRunnable, STREAM_WATCHDOG_MS)
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (stop || pausedState || deviceRejected) return
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun computeReconnectDelayMs(): Long {
        val shift = (consecutiveFailures - 1).coerceIn(0, 4)
        return (RECONNECT_BASE_DELAY_MS shl shift).coerceAtMost(RECONNECT_MAX_DELAY_MS)
    }

    private fun clearTimers() {
        handler.removeCallbacksAndMessages(null)
    }

    private fun resetSessionState() {
        synchronized(stateLock) {
            gattQueue.clear()
            gattOpInFlight = null
            cccdPending.clear()
            activeCccdUuid = null
            discoveryStartedForGatt = null
        }
        charF001 = null
        charF002 = null
        charF003 = null
        awaitingPairNotify = false
        attemptedLegacyPair = false
        triedBondedReconnect = false
        keyExchange = null
        commandBuilder = null
    }

    /**
     * A device missing 0x181F or F001/F002/F003 is not a CGM3 transmitter:
     * reject its address and stop retrying until the user explicitly reconnects
     * or selects another device.
     */
    private fun rejectDevice(reason: String, gatt: BluetoothGatt) {
        Log.e(TAG, "G9 rejecting device ${gatt.device?.address} ($SerialNumber): $reason")
        deviceRejected = true
        clearTimers()
        linkUp = false
        resetSessionState()
        mActiveBluetoothDevice = null
        mActiveDeviceAddress = null
        Applic.app?.let { Cgm3Persistence.updateBtAddress(it, SerialNumber, "") }
        runCatching { closeGattTransport() }
        updateStatus(Phase.ERROR, "Wrong device ($reason)")
    }

    private fun dropAndReconnect(reason: String) {
        Log.w(TAG, "G9 dropping link ($SerialNumber): $reason")
        clearTimers()
        linkUp = false
        resetSessionState()
        runCatching { closeGattTransport() }
        if (!stop && !pausedState && !deviceRejected) {
            consecutiveFailures++
            val delay = computeReconnectDelayMs()
            updateStatus(Phase.ERROR, "Reconnecting ($reason)…")
            scheduleReconnect(delay)
        } else if (!deviceRejected) {
            updateStatus(Phase.IDLE, "Paused")
        }
    }

    // ---- Commands & Lifecycle Controls (AiDexDriver) ----

    override fun softDisconnect() {
        pausedState = true
        setPause(true)
        clearTimers()
        linkUp = false
        resetSessionState()
        runCatching { closeGattTransport() }
        updateStatus(Phase.IDLE, "Paused")
    }

    override fun manualReconnectNow() {
        pausedState = false
        deviceRejected = false
        setPause(false)
        consecutiveFailures = 0
        clearTimers()
        linkUp = false
        resetSessionState()
        runCatching { closeGattTransport() }
        updateStatus(Phase.IDLE, "Reconnecting…")
        handler.postDelayed({ if (!stop && !pausedState) connectDevice(0) }, 250L)
    }

    override fun softReconnect() {
        manualReconnectNow()
    }

    override fun setBroadcastOnlyConnection(enabled: Boolean) {
        broadcastOnly = enabled
        if (enabled) {
            clearTimers()
            linkUp = false
            resetSessionState()
            runCatching { closeGattTransport() }
            updateStatus(Phase.IDLE, "Broadcast-only")
        } else {
            manualReconnectNow()
        }
    }

    override fun calibrateSensor(glucoseMgDl: Int): Boolean {
        if (glucoseMgDl !in Cgm3Opcodes.MIN_VALID_GLUCOSE_MGDL..Cgm3Opcodes.MAX_VALID_GLUCOSE_MGDL) {
            return false
        }
        val gatt = mBluetoothGatt ?: return false
        val f002 = charF002 ?: return false
        val cb = commandBuilder ?: return false
        val offsetMin = when {
            lastStatusOffsetMin > 0 -> lastStatusOffsetMin
            sensorStartMs > 0L -> ((System.currentTimeMillis() - sensorStartMs) / 60_000L).toInt().coerceAtLeast(0)
            else -> 0
        }
        val cmd = cb.setCalibration(offsetMin, glucoseMgDl) ?: return false
        Log.i(TAG, "G9 sending calibration $glucoseMgDl mg/dL @ offset=${offsetMin}m")
        enqueueGattOp(gatt, GattOp.Write(f002, cmd, "SET_CALIBRATION"))
        return true
    }

    override fun startNewSensor(): Boolean {
        val gatt = mBluetoothGatt ?: return false
        val f002 = charF002 ?: return false
        val cb = commandBuilder ?: return false
        val cmd = cb.setResumeSensor() ?: return false
        Log.i(TAG, "G9 sending SET_RESUME_SENSOR (0x23)")
        enqueueGattOp(gatt, GattOp.Write(f002, cmd, "SET_RESUME_SENSOR"))
        return true
    }

    override fun resetSensor(): Boolean {
        Log.w(TAG, "G9 resetSensor blocked: RESET/CLEAR_STORAGE effectiveness is unverified on G9 hardware")
        return false
    }

    override fun unpairSensor(): Boolean {
        val gatt = mBluetoothGatt
        val f002 = charF002
        val cb = commandBuilder
        if (gatt != null && f002 != null && cb != null) {
            cb.deleteBond()?.let { cmd ->
                Log.i(TAG, "G9 sending DELETE_BOND (0x2A)")
                enqueueGattOp(gatt, GattOp.Write(f002, cmd, "DELETE_BOND"))
            }
        }
        forgetSavedPairKey()
        return true
    }

    override fun rePairSensor() {
        forgetSavedPairKey()
        manualReconnectNow()
    }

    override fun forgetSavedPairKey() {
        Applic.app?.let { Cgm3Persistence.clearSessionAndPairKeys(it, SerialNumber) }
        keyExchange?.reset(preserveSessionKey = false)
    }

    override fun forgetVendor() {
        clearTimers()
        linkUp = false
        resetSessionState()
        runCatching { closeGattTransport() }
        Applic.app?.let { Cgm3Persistence.clearKeys(it, SerialNumber) }
    }

    override fun sendMaintenanceCommand(opCode: Int): Boolean {
        val gatt = mBluetoothGatt ?: return false
        val f002 = charF002 ?: return false
        val cb = commandBuilder ?: return false
        val cmd = cb.buildEncrypted(opCode) ?: return false
        Log.i(TAG, "G9 maintenance command op=0x${opCode.toString(16)}")
        enqueueGattOp(gatt, GattOp.Write(f002, cmd, "MAINT-0x${opCode.toString(16)}"))
        return true
    }

    override fun enableResetCompensation() {}
    override fun disableResetCompensation() {}
    override fun getCompensationStatusText(): String = ""

    override fun onBluetoothAdapterUnavailable() {
        clearTimers()
        linkUp = false
        resetSessionState()
        updateStatus(Phase.IDLE, "Bluetooth unavailable")
    }

    override fun removeManagedPersistence(context: Context) {
        Cgm3IdentityAdapter.removePersistedSensor(context, SerialNumber)
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        synchronized(readingLock) {
            pausedState = true
            setPause(true)
            forgetVendor()
            runCatching { close() }
            runCatching { Natives.finishSensorById(SerialNumber) }
            if (wipeData) {
                Applic.app?.let { Cgm3Persistence.removeSensor(it, SerialNumber) }
            }
        }
    }

    override fun close() {
        phase = Phase.IDLE
        linkUp = false
        if (stop) quitHandlerThread() else clearTimers()
        super.close()
        resetSessionState()
    }
}
