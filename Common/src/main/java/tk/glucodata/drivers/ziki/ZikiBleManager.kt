// ZikiBleManager.kt — BLE transport for the BioeCare/Ziki CGM patch.
//
// Ported from the vendor app com.cgm.app.debug v1.0.21 (BioeCare CGM SDK
// v1.0.5): CGMDeviceManager, CGMCommandTask and CGMDeviceProfile.
//
// Lifecycle:
//   1) connectDevice()              -> GATT connect to the known address or scan
//   2) STATE_CONNECTED              -> bond if needed, then discoverServices
//   3) onServicesDiscovered         -> subscribe to the TX characteristic
//   4) onDescriptorWrite            -> ask for the flash index (INQ_FLASH_DATA)
//   5) 0x09 answer                  -> GET_FLASH_DATA chunks of 100 ADC samples
//   6) 0x02 notification            -> live reading, every ~60 s
//
// The sensor has no request/response CRC: HEADER 8A A8, a command byte and a
// fixed or count-derived payload. Notifications are reassembled in case the
// negotiated MTU splits a 100-sample chunk.

package tk.glucodata.drivers.ziki

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorStatusText
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.VirtualGlucoseSensorBridge

@SuppressLint("MissingPermission")
class ZikiBleManager(
    private val sensorCode: String,
    dataptr: Long,
) : SuperGattCallback(sensorCode, dataptr, SENSOR_GEN), ZikiDriver {

    companion object {
        private const val TAG = "ZikiBLE"

        const val SENSOR_GEN = 0

        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val WATCHDOG_MS = 10L * 60L * 1000L
        private const val WATCHDOG_CHECK_MS = 60L * 1000L
        private const val ATTEMPT_TIMEOUT_MS = 45_000L
        private const val SETUP_TIMEOUT_MS = 30_000L
        private const val SYNC_TIMEOUT_MS = 15_000L
        private const val SYNC_RETRIES = 2
        private const val RECONNECT_DELAY_MS = 3_000L
        private const val DISCOVERY_DELAY_MS = 250L
        private const val MAX_DIRECT_FAILURES = 3
        private const val MAX_WRITE_START_RETRIES = 3
        private const val STABLE_LINK_MS = 120_000L
        private const val MGDL_PER_MMOL = ZikiFormula.MGDL_PER_MMOL

        /** How long a known command may wait for its count field before bytes are dropped. */
        private const val MAX_FRAME_HEADER_WAIT = 64

        private val RECONNECT_DELAYS_MS = longArrayOf(
            3_000L,
            10_000L,
            30_000L,
            60_000L,
            120_000L,
        )
    }

    enum class Phase { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, SYNCING, STREAMING, ERROR }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    private val thread = HandlerThread("Ziki-$sensorCode").apply { start() }
    private var handler = Handler(thread.looper)
    private var handlerQuit = false

    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var subscribing = false
    private var bondWaiting = false
    private var bondRecoveryAttempts = 0

    private val txLock = Any()
    private val txQueue = ArrayDeque<ByteArray>()
    private var txInFlight = false

    private val rxLock = Any()
    private val rxBuffer = ByteArrayOutputStream()

    private val readingLock = Any()

    @Volatile
    private var calibrationK: Float =
        Applic.app?.let { ZikiPersistence.calibrationK(it) } ?: ZikiConstants.DEFAULT_K

    @Volatile
    private var calibrationB: Float =
        Applic.app?.let { ZikiPersistence.calibrationB(it) } ?: ZikiConstants.DEFAULT_B

    @Volatile
    private var batteryMillivolts = 0

    @Volatile
    private var lastReading: ZikiCurrentSnapshot? = null

    @Volatile
    private var latestNativeReading: VirtualGlucoseSensorBridge.Reading? = null

    @Volatile
    private var historyNativeWindowPending = true

    @Volatile
    private var lastLiveAdc = -1

    @Volatile
    private var lastLiveIndex = -1

    @Volatile
    private var lastLiveAtMs = 0L

    @Volatile
    private var lastFrameAtMs = 0L

    @Volatile
    private var linkUp = false

    private var reconnectAttempts = 0
    private var directFailures = 0
    private var deviceRejected = false
    private var connectedAtMs = 0L
    private var liveIndexWrap = 0

    private var flashTotal = 0
    private var flashNext = 0
    private var flashNewestAtMs = 0L
    private var syncActive = false
    private var syncRetries = 0
    private var flashPayloadLengthByte = 0

    private var cachedStartMs = 0L
    private var writeStartRetries = 0

    override var viewMode: Int = 0

    private val reconnectRunnable = Runnable {
        if (!stop) connectDevice(0)
    }

    private val writeCompletionFallback = Runnable {
        if (txInFlight) {
            // Never start the next command on top of an unconfirmed write: a late
            // callback for this one would clear the replacement's in-flight flag.
            Log.w(TAG, "No write callback; resetting the link")
            failLink("write callback timeout")
        }
    }

    private val nativeWindowFallbackRunnable: Runnable = object : Runnable {
        override fun run() {
            if (stop || !historyNativeWindowPending) return
            if (syncActive) {
                handler.postDelayed(nativeWindowFallbackRunnable, 10_000L)
                return
            }
            historyNativeWindowPending = false
            mirrorLatestReadingToNative()
        }
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (stop) return
            val now = System.currentTimeMillis()
            if (linkUp && lastFrameAtMs > 0L && now - lastFrameAtMs > WATCHDOG_MS) {
                Log.w(TAG, "No frame for ${(now - lastFrameAtMs) / 1000}s — dropping the link")
                dropLink("watchdog")
            }
            handler.postDelayed(this, WATCHDOG_CHECK_MS)
        }
    }

    /**
     * The vendor app only waits for 0x02 pushes, but this patch stayed silent for
     * minutes after subscribing. The command table documents GET_DATA, so ask
     * once a minute while no live frame has arrived.
     */
    private val livePollRunnable = object : Runnable {
        override fun run() {
            if (stop || !linkUp) return
            val now = System.currentTimeMillis()
            val lastLive = lastLiveAtMs.takeIf { it > 0L } ?: connectTime
            val pollingPhase = phase == Phase.STREAMING ||
                (phase == Phase.SYNCING && !syncActive)
            if (pollingPhase && now - lastLive > 90_000L) {
                Log.i(TAG, "Polling GET_DATA (no live frame for ${(now - lastLive) / 1000}s)")
                sendCommand(ZikiProtocol.getRealtime())
            }
            handler.postDelayed(this, 60_000L)
        }
    }

    private val attemptDeadlineRunnable = Runnable {
        if (stop || phase != Phase.CONNECTING) return@Runnable
        Log.w(TAG, "Connect attempt did not finish in ${ATTEMPT_TIMEOUT_MS / 1000}s")
        runCatching { closeGattTransport() }
        resetSession()
        reconnectAttempts++
        directFailures++
        if (directFailures >= MAX_DIRECT_FAILURES) {
            Log.i(TAG, "Forgetting stale address after $directFailures timed-out direct attempts")
            mActiveBluetoothDevice = null
            mActiveDeviceAddress = null
            Applic.app?.let { ZikiPersistence.setLastAddress(it, "") }
        }
        phase = Phase.ERROR
        scheduleReconnect(nextReconnectDelay())
    }

    private val setupTimeoutRunnable = Runnable {
        if (stop) return@Runnable
        if (phase == Phase.DISCOVERING || phase == Phase.SUBSCRIBING) {
            Log.w(TAG, "Setup did not finish in ${SETUP_TIMEOUT_MS / 1000}s (phase=$phase)")
            failLink("setup timeout")
        }
    }

    private val syncTimeoutRunnable = Runnable {
        if (syncActive) {
            Log.w(TAG, "Flash chunk timeout for position $flashNext, lengthByte=$flashPayloadLengthByte")
            if (flashPayloadLengthByte == 0 && syncRetries == 0) {
                // The vendor SDK builds byte 3 = 0; the sibling BioeCare driver uses
                // 4. Try the other form once before giving up on the flash path.
                flashPayloadLengthByte = 4
                syncRetries = 1
                Log.i(TAG, "Retrying flash position $flashNext with length byte 4")
                requestNextFlashChunk()
            } else {
                syncRetries++
                if (syncRetries <= SYNC_RETRIES && !stop) {
                    Log.i(TAG, "Retrying flash position $flashNext (${syncRetries + 1})")
                    requestNextFlashChunk()
                } else {
                    abortHistorySync("timeout")
                }
            }
        }
    }

    // ---- ZikiDriver contract ----

    override fun getSensorCode(): String = sensorCode

    override fun getDeviceAddress(): String = mActiveDeviceAddress ?: ""

    override fun getConnectionStatus(): String =
        if (phase == Phase.IDLE && mActiveBluetoothDevice == null && !stop) {
            ManagedSensorStatusText.get(R.string.ziki_scan_searching, "Searching")
        } else {
            statusText(phase, syncActive)
        }

    override fun getDetailedBleStatus(): String = getConnectionStatus()

    override fun isConnected(): Boolean = linkUp && (phase == Phase.STREAMING || phase == Phase.SYNCING)

    override fun isHistorySyncing(): Boolean = syncActive

    override fun getBatteryMillivolts(): Int = batteryMillivolts

    override fun getRssi(): Int = readrssi

    override fun getStartTimeMs(): Long {
        val ctx = Applic.app ?: return cachedStartMs
        // The flash count can inflate this date until a live index corrects it;
        // re-read rather than caching a stale estimate for the driver's life.
        cachedStartMs = ZikiPersistence.startTimeMs(ctx)
        return cachedStartMs
    }

    override fun getCalibrationK(): Float = calibrationK

    override fun getCalibrationB(): Float = calibrationB

    /** Applies a manual pair from the setup wizard to a reused driver. */
    fun applyCalibration(k: Float, b: Float) {
        if (!ZikiFormula.isPlausibleCalibration(k, b)) return
        calibrationK = k
        calibrationB = b
    }

    override fun getLastReading(): ZikiCurrentSnapshot? = lastReading

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        ZikiConstants.codesMatch(sensorCode, sensorId)

    // ---- Scan matching ----

    override fun getService(): UUID? = null

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        val knownAddress = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        if (knownAddress != null && address != null && address.equals(knownAddress, ignoreCase = true)) {
            return true
        }
        val advertised = deviceName?.trim().orEmpty()
        val code = ZikiConstants.normalizeBroadcastName(advertised) ?: return false
        return code == sensorCode
    }

    override fun matchScanResult(result: ScanResult): Boolean {
        val names = buildList {
            runCatching { result.device?.name }.getOrNull()?.let(::add)
            result.scanRecord?.deviceName?.let(::add)
        }
        return names.any { matchDeviceName(it, null) }
    }

    // ---- BLE lifecycle ----

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop) return false
        if (deviceRejected) {
            Log.i(TAG, "Not connecting: device rejected, waiting for a user reconnect")
            return false
        }
        if (SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return false
        if (phase != Phase.IDLE && phase != Phase.ERROR) {
            if (mBluetoothGatt != null || mActiveBluetoothDevice != null) {
                Log.i(TAG, "Skipping duplicate connect: phase=$phase")
                return true
            }
        }
        phase = Phase.CONNECTING
        cancelReconnect()
        val scheduled = super.connectDevice(delayMillis)
        if (!scheduled && phase == Phase.CONNECTING) phase = Phase.IDLE
        armAttemptDeadline()
        UiRefreshBus.requestStatusRefresh()
        return scheduled
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        noteFirstGattCallback("onConnectionStateChange", gatt)
        if (!acceptConnectionAttemptCallback(gatt, newState)) {
            Log.d(TAG, "Ignoring state=$newState status=$status from a retired GATT")
            if (newState == BluetoothProfile.STATE_CONNECTED) runCatching { gatt.disconnect() }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { gatt.close() }
            return
        }
        super.onConnectionStateChange(gatt, status, newState)
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> onLinkConnected(gatt)
            BluetoothProfile.STATE_DISCONNECTED -> onLinkDisconnected(gatt, status)
            else -> if (phase == Phase.CONNECTING && status != BluetoothGatt.GATT_SUCCESS) {
                phase = Phase.ERROR
            }
        }
    }

    private fun onLinkConnected(gatt: BluetoothGatt) {
        linkUp = true
        connectedAtMs = System.currentTimeMillis()
        phase = Phase.DISCOVERING
        mBluetoothGatt = gatt
        mActiveBluetoothDevice = gatt.device
        val address = runCatching { gatt.device?.address }.getOrNull()
        if (!address.isNullOrBlank()) {
            mActiveDeviceAddress = address
            Applic.app?.let { ZikiPersistence.setLastAddress(it, address, sensorCode) }
        }
        connectTime = System.currentTimeMillis()
        lastFrameAtMs = System.currentTimeMillis()
        Log.i(TAG, "Connected to ${address ?: "?"} — bond=${gatt.device?.bondState}")
        clearAttemptDeadline()
        armSetupTimeout()
        armWatchdog()
        maybeBondThenDiscover(gatt)
        UiRefreshBus.requestStatusRefresh()
    }

    private fun maybeBondThenDiscover(gatt: BluetoothGatt) {
        val device = gatt.device ?: run {
            failLink("connected GATT has no device")
            return
        }
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            Log.i(TAG, "Already bonded; discovering services")
            discover(gatt)
            return
        }
        bondWaiting = true
        val started = runCatching { device.createBond() }.getOrDefault(false)
        Log.i(TAG, "Bond needed for ${device.address}: createBond=$started")
        handler.postDelayed({
            if (!bondWaiting || stop) return@postDelayed
            bondWaiting = false
            Log.w(TAG, "Bond did not complete in time; trying discovery anyway")
            discover(gatt)
        }, if (started) 15_000L else 1_500L)
    }

    override fun bonded() {
        val state = mActiveBluetoothDevice?.bondState ?: BluetoothDevice.BOND_NONE
        Log.i(TAG, "Bond state changed: $state (waiting=$bondWaiting)")
        if (!bondWaiting || stop) return
        when (state) {
            BluetoothDevice.BOND_BONDED -> {
                bondWaiting = false
                val gatt = mBluetoothGatt ?: return
                handler.post { discover(gatt) }
            }
            BluetoothDevice.BOND_NONE -> {
                bondWaiting = false
                failLink("bond failed")
            }
        }
    }

    private fun discover(gatt: BluetoothGatt) {
        if (stop || mBluetoothGatt !== gatt) return
        phase = Phase.DISCOVERING
        handler.postDelayed({
            if (stop || mBluetoothGatt !== gatt || phase != Phase.DISCOVERING) return@postDelayed
            val started = runCatching { gatt.discoverServices() }
                .onFailure { Log.stack(TAG, "discoverServices", it) }
                .getOrDefault(false)
            Log.i(TAG, "discoverServices()=$started")
            if (!started) failLink("discoverServices refused")
        }, DISCOVERY_DELAY_MS)
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (stop) return
        if (mBluetoothGatt !== gatt) {
            runCatching { gatt.close() }
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failLink("service discovery status=$status")
            return
        }
        val service = gatt.getService(ZikiConstants.SERVICE_UUID)
        var tx = service?.getCharacteristic(ZikiConstants.NOTIFY_CHARACTERISTIC_UUID)
        var rx = service?.getCharacteristic(ZikiConstants.WRITE_CHARACTERISTIC_UUID)
        // Firmware variants may not expose the fixed UUIDs; the vendor's other
        // BioeCare generation finds the channels by properties instead.
        if (tx == null || rx == null) {
            for (candidateService in gatt.services) {
                if (candidateService.uuid.toString().startsWith("00001800") ||
                    candidateService.uuid.toString().startsWith("00001801")
                ) {
                    continue
                }
                for (characteristic in candidateService.characteristics) {
                    val properties = characteristic.properties
                    if (tx == null && properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                        tx = characteristic
                    }
                    if (rx == null && properties and (
                            BluetoothGattCharacteristic.PROPERTY_WRITE or
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                            ) != 0
                    ) {
                        rx = characteristic
                    }
                }
            }
        }
        if (tx == null || rx == null) {
            rejectDevice(gatt, "Ziki characteristics missing (tx=$tx rx=$rx)")
            return
        }
        val notify = tx
        val write = rx
        notifyCharacteristic = notify
        writeCharacteristic = write
        writeType = if (write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        handler.post { synchronized(txLock) { pumpTxQueueLocked() } }
        phase = Phase.SUBSCRIBING
        subscribing = true
        armSetupTimeout()
        Log.i(TAG, "Services discovered — requesting MTU and subscribing in 600ms")
        runCatching { gatt.requestMtu(517) }
            .onFailure { Log.stack(TAG, "requestMtu", it) }
        handler.postDelayed({
            if (stop || mBluetoothGatt !== gatt || phase != Phase.SUBSCRIBING) return@postDelayed
            if (!enableNotification(gatt, notify)) {
                subscribing = false
                failLink("enableNotification failed")
            }
        }, 600L)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int,
    ) {
        if (stop) return
        if (mBluetoothGatt !== gatt) return
        if (descriptor.uuid != CCCD_UUID) return
        val notifyUuid = notifyCharacteristic?.uuid ?: ZikiConstants.NOTIFY_CHARACTERISTIC_UUID
        if (!subscribing || descriptor.characteristic?.uuid != notifyUuid) return
        subscribing = false
        if (status != BluetoothGatt.GATT_SUCCESS) {
            clearSetupTimeout()
            if (isAuthenticationFailure(status)) {
                recoverBond(gatt, status)
            } else {
                failLink("CCCD write status=$status")
            }
            return
        }
        clearSetupTimeout()
        bondRecoveryAttempts = 0
        phase = Phase.SYNCING
        Log.i(TAG, "Notifications enabled — asking for the flash index")
        handler.postDelayed({
            if (!stop && mBluetoothGatt === gatt) {
                sendCommand(ZikiProtocol.inqFlashData())
            }
        }, 150L)
        handler.removeCallbacks(livePollRunnable)
        handler.postDelayed(livePollRunnable, 60_000L)
        handler.removeCallbacks(nativeWindowFallbackRunnable)
        handler.postDelayed(nativeWindowFallbackRunnable, 10_000L)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        Log.i(TAG, "MTU=$mtu status=$status")
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (stop) return
        if (mBluetoothGatt !== gatt) return
        if (characteristic.uuid != writeCharacteristic?.uuid) return
        handler.removeCallbacks(writeCompletionFallback)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Command write failed status=$status — resetting the link")
            failLink("command write failed status=$status")
            return
        }
        Log.d(TAG, "TX done status=$status")
        handler.post {
            synchronized(txLock) {
                txInFlight = false
                pumpTxQueueLocked()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        if (stop) return
        if (mBluetoothGatt !== gatt) return
        if (characteristic.uuid != notifyCharacteristic?.uuid) return
        val data = characteristic.value ?: return
        onNotification(data)
    }

    // ---- Notification reassembly ----

    private fun onNotification(data: ByteArray) {
        if (data.size == 1 && u8(data[0]) == 0xFF) {
            return
        }
        val frames = synchronized(rxLock) {
            rxBuffer.write(data)
            val out = ArrayList<ByteArray>()
            while (true) {
                val buffer = rxBuffer.toByteArray()
                if (buffer.size < 3) break
                if (u8(buffer[0]) != ZikiConstants.HEADER_0 ||
                    u8(buffer[1]) != ZikiConstants.HEADER_1
                ) {
                    dropOneByteLocked(buffer)
                    continue
                }
                val command = u8(buffer[2])
                val expected = ZikiProtocol.expectedFrameLength(buffer)
                if (expected == null) {
                    if (command in KNOWN_COMMANDS && buffer.size < MAX_FRAME_HEADER_WAIT) break
                    dropOneByteLocked(buffer)
                    continue
                }
                if (buffer.size < expected) break
                out.add(buffer.copyOfRange(0, expected))
                rxBuffer.reset()
                if (buffer.size > expected) rxBuffer.write(buffer, expected, buffer.size - expected)
            }
            if (rxBuffer.size() > 4096) rxBuffer.reset()
            out
        }
        if (frames.isEmpty()) return
        for (frame in frames) {
            handler.post { dispatchFrame(frame) }
        }
    }

    private fun dropOneByteLocked(buffer: ByteArray) {
        rxBuffer.reset()
        if (buffer.size > 1) rxBuffer.write(buffer, 1, buffer.size - 1)
    }

    private fun dispatchFrame(frame: ByteArray) {
        if (stop) return
        lastFrameAtMs = System.currentTimeMillis()
        Log.i(TAG, "RX ${frame.size} bytes cmd=0x%02X".format(u8(frame[2])))
        when (u8(frame[2])) {
            ZikiConstants.CMD_GET_DATA -> {
                val parsed = ZikiProtocol.parseRealtime(frame)
                if (parsed == null) {
                    Log.w(TAG, "Short realtime frame (${frame.size} bytes)")
                    noteLiveFrameWithoutReading(lastFrameAtMs)
                } else {
                    onRealtime(parsed)
                }
            }
            ZikiConstants.CMD_INQ_FLASH_DATA -> {
                val info = ZikiProtocol.parseFlashInfo(frame)
                if (info == null) Log.w(TAG, "Bad flash info frame (${frame.size} bytes)")
                else onFlashInfo(info)
            }
            ZikiConstants.CMD_GET_FLASH_DATA -> {
                val chunk = ZikiProtocol.parseFlashChunk(frame)
                if (chunk == null) {
                    Log.w(TAG, "Bad flash chunk (${frame.size} bytes)")
                    abortHistorySync("bad chunk")
                } else {
                    onFlashChunk(chunk)
                }
            }
            ZikiConstants.CMD_GET_CGM_PARA -> {
                val calibration = ZikiProtocol.parseCalibration(frame)
                if (calibration == null) {
                    Log.w(TAG, "Ignoring implausible calibration frame: ${frame.joinToString(" ") { "%02X".format(it) }}")
                } else {
                    onCalibration(calibration)
                }
            }
        }
    }

    // ---- Live readings ----

    private fun onRealtime(reading: ZikiProtocol.Realtime) {
        val now = System.currentTimeMillis()
        batteryMillivolts = reading.batteryMillivolts
        val adc = reading.adc.coerceIn(0, 4095)
        val mmol = ZikiFormula.glucoseMmol(adc, calibrationK, calibrationB)
        if (!ZikiFormula.isPlausibleMmol(mmol)) {
            Log.w(TAG, "ADC $adc -> $mmol mmol/L is out of range — not published")
            noteLiveFrameWithoutReading(now)
            return
        }
        val duplicate = lastLiveIndex >= 0 && reading.index == lastLiveIndex
        val stale = lastLiveIndex >= 0 &&
            ((reading.index - lastLiveIndex) and 0xFFFF) > 0x8000
        if (duplicate || stale) {
            Log.d(TAG, "Ignoring repeated live index ${reading.index} (adc=$adc)")
            return
        }
        if (lastLiveIndex >= 0 &&
            reading.index < lastLiveIndex &&
            lastLiveIndex - reading.index > 0x8000
        ) {
            liveIndexWrap += 0x10000
        }
        val effectiveIndex = liveIndexWrap + reading.index
        lastLiveAdc = adc
        lastLiveIndex = reading.index
        lastLiveAtMs = now
        val persistenceContext = Applic.app
        if (persistenceContext != null &&
            ZikiPersistence.noteLiveWindow(persistenceContext, effectiveIndex, now, sensorCode)
        ) {
            cachedStartMs = ZikiPersistence.startTimeMs(persistenceContext)
            Log.i(TAG, "Live index corrected the sensor start to $cachedStartMs")
            UiRefreshBus.requestStatusRefresh()
        }
        lastReading = ZikiCurrentSnapshot(now, mmol, adc, reading.index)
        if (now - connectedAtMs >= STABLE_LINK_MS) {
            directFailures = 0
            reconnectAttempts = 0
        }
        if (!syncActive && phase != Phase.STREAMING) {
            phase = Phase.STREAMING
            UiRefreshBus.requestStatusRefresh()
        }
        Log.i(
            TAG,
            "Live: index=${reading.index} adc=$adc " +
                "mmol=$mmol temp=${reading.temperatureCelsius} battery=${reading.batteryMillivolts}mV",
        )
        publishCurrent(now, mmol, adc)
    }

    private fun mirrorLatestReadingToNative() {
        val reading = latestNativeReading ?: return
        VirtualGlucoseSensorBridge.mirrorToNative(
            sensorCode,
            listOf(reading),
            "Ziki",
            ManagedSensorUiFamily.ZIKI,
        )
    }

    private fun markHistoryNativeWindowReady() {
        if (!historyNativeWindowPending) return
        historyNativeWindowPending = false
        handler.removeCallbacks(nativeWindowFallbackRunnable)
        mirrorLatestReadingToNative()
    }

    private fun publishCurrent(timestampMs: Long, mmol: Float, adc: Int) {
        val mgdl = mmol * MGDL_PER_MMOL
        val reading = VirtualGlucoseSensorBridge.Reading(timestampMs = timestampMs, glucoseMgdl = mgdl)
        synchronized(readingLock) {
            if (stop) return
            markLocalReadingAccepted(timestampMs)
            HistorySyncAccess.storeCurrentReadingAsync(timestampMs, mgdl, 0f, 0f, sensorCode)
            latestNativeReading = reading
            if (!historyNativeWindowPending) {
                VirtualGlucoseSensorBridge.mirrorToNative(
                    sensorCode,
                    listOf(reading),
                    "Ziki",
                    ManagedSensorUiFamily.ZIKI,
                )
            }
            reviveRemovedMirror()
            val live = if (Applic.unit == 1) mmol else mgdl
            SuperGattCallback.processExternalCurrentReading(
                sensorCode,
                LiveReadingLanes.stock(live, Float.NaN),
                0f,
                timestampMs,
                SENSOR_GEN,
            )
        }
        UiRefreshBus.requestDataRefresh()
    }

    private fun reviveRemovedMirror() {
        runCatching {
            if (Natives.sensorFinishedById(sensorCode) && Natives.unfinishSensorById(sensorCode)) {
                Log.i(TAG, "Mirror of $sensorCode was finished while streaming; reactivated")
            }
        }.onFailure { Log.stack(TAG, "reviveRemovedMirror", it) }
    }

    // ---- Flash history ----

    private fun onFlashInfo(info: ZikiProtocol.FlashInfo) {
        if (info.totalPoints <= 0) {
            Log.i(TAG, "No flash history")
            syncActive = false
            phase = Phase.STREAMING
            markHistoryNativeWindowReady()
            UiRefreshBus.requestStatusRefresh()
            return
        }
        flashTotal = info.totalPoints
        flashNewestAtMs = System.currentTimeMillis()
        flashPayloadLengthByte = 0
        val context = Applic.app
        if (context != null) {
            ZikiPersistence.noteHistoryWindow(context, flashTotal, flashNewestAtMs, sensorCode)
            cachedStartMs = ZikiPersistence.startTimeMs(context)
            Log.i(
                TAG,
                "Flash window start=$cachedStartMs total=$flashTotal newest=$flashNewestAtMs",
            )
        }
        val storedCursor = context?.let { ZikiPersistence.historyCursor(it) } ?: 0
        val start = when {
            storedCursor < 0 -> 0
            storedCursor > flashTotal + ZikiConstants.FLASH_CHUNK_SIZE -> 0
            storedCursor >= flashTotal -> flashTotal
            else -> storedCursor
        }
        flashNext = start
        syncRetries = 0
        Log.i(TAG, "Flash history: ${info.totalPoints} points, fetching from $start")
        if (start >= flashTotal) {
            syncActive = false
            phase = Phase.STREAMING
            markHistoryNativeWindowReady()
            UiRefreshBus.requestStatusRefresh()
            return
        }
        syncActive = true
        phase = Phase.SYNCING
        UiRefreshBus.requestStatusRefresh()
        requestNextFlashChunk()
    }

    private fun requestNextFlashChunk() {
        if (stop || !syncActive) return
        if (flashNext >= flashTotal) {
            finishHistorySync()
            return
        }
        val count = minOf(ZikiConstants.FLASH_CHUNK_SIZE, flashTotal - flashNext)
        armSyncTimeout()
        Log.d(TAG, "Request flash position=$flashNext count=$count lengthByte=$flashPayloadLengthByte")
        sendCommand(ZikiProtocol.getFlashData(flashNext, count, flashPayloadLengthByte))
    }

    private fun onFlashChunk(chunk: ZikiProtocol.FlashChunk) {
        if (!syncActive) {
            Log.d(TAG, "Ignoring flash chunk while no sync is active")
            return
        }
        clearSyncTimeout()
        if (chunk.position != flashNext) {
            Log.w(TAG, "Flash chunk position=${chunk.position}, expected=$flashNext")
            if (chunk.position < flashNext) {
                requestNextFlashChunk()
                return
            }
            // Never skip samples that were not received: retry from flashNext.
            syncRetries++
            if (syncRetries > SYNC_RETRIES) {
                abortHistorySync("position jump")
            } else {
                requestNextFlashChunk()
            }
            return
        }
        syncRetries = 0
        val readings = ArrayList<VirtualGlucoseSensorBridge.Reading>(chunk.samples.size)
        val batchStart = System.currentTimeMillis()
        var previousAdc: Int? = null
        chunk.samples.forEachIndexed { offset, rawAdc ->
            val adc = sanitizeAdc(rawAdc, previousAdc)
            previousAdc = adc
            val index = chunk.position + offset
            val timestamp = ZikiProtocol.timestampForIndex(index, flashTotal, flashNewestAtMs)
            val mmol = ZikiFormula.glucoseMmol(adc, calibrationK, calibrationB)
            if (ZikiFormula.isPlausibleMmol(mmol)) {
                readings.add(
                    VirtualGlucoseSensorBridge.Reading(
                        timestampMs = timestamp,
                        glucoseMgdl = mmol * MGDL_PER_MMOL,
                    ),
                )
            }
        }
        if (readings.isNotEmpty()) {
            try {
                VirtualGlucoseSensorBridge.importHistory(
                    sensorSerial = sensorCode,
                    readings = readings,
                    logLabel = "Ziki",
                    backfill = true,
                    mirrorToNative = true,
                    mirrorPrimaryIsResolved = false,
                    source = tk.glucodata.GlucoseReadingSource.SENSOR,
                    nativeFamily = ManagedSensorUiFamily.ZIKI,
                    failOnStorageError = true,
                )
                markHistoryNativeWindowReady()
            } catch (t: Throwable) {
                // Do not advance the cursor over a page Room refused to store.
                Log.e(TAG, "Flash page ${chunk.position} storage failed: ${t.message}")
                abortHistorySync("storage failure")
                return
            }
        }
        flashNext = chunk.position + chunk.samples.size
        Applic.app?.let { ZikiPersistence.setHistoryCursor(it, flashNext, sensorCode) }
        Log.i(
            TAG,
            "Flash chunk ${chunk.position}+${chunk.samples.size} -> stored ${readings.size} " +
                "(${(System.currentTimeMillis() - batchStart)}ms)",
        )
        if (flashNext >= flashTotal) {
            finishHistorySync()
        } else {
            handler.postDelayed({ requestNextFlashChunk() }, 20L)
        }
    }

    private fun finishHistorySync() {
        clearSyncTimeout()
        syncActive = false
        syncRetries = 0
        phase = Phase.STREAMING
        markHistoryNativeWindowReady()
        Log.i(TAG, "Flash history complete at $flashNext/$flashTotal")
        UiRefreshBus.requestStatusRefresh()
        UiRefreshBus.requestDataRefresh()
    }

    private fun abortHistorySync(reason: String) {
        clearSyncTimeout()
        syncActive = false
        syncRetries = 0
        phase = Phase.STREAMING
        markHistoryNativeWindowReady()
        Log.w(TAG, "Flash sync aborted: $reason (cursor=$flashNext/$flashTotal)")
        UiRefreshBus.requestStatusRefresh()
    }

    private fun armSyncTimeout() {
        handler.removeCallbacks(syncTimeoutRunnable)
        handler.postDelayed(syncTimeoutRunnable, SYNC_TIMEOUT_MS)
    }

    private fun clearSyncTimeout() {
        handler.removeCallbacks(syncTimeoutRunnable)
    }

    private fun onCalibration(calibration: ZikiProtocol.Calibration) {
        if (!ZikiFormula.isPlausibleCalibration(calibration.k, calibration.b)) return
        calibrationK = calibration.k
        calibrationB = calibration.b
        Applic.app?.let { ZikiPersistence.setCalibration(it, calibration.k, calibration.b, sensorCode) }
        Log.i(TAG, "Device calibration K=${calibration.k} B=${calibration.b}")
    }

    // ---- Commands ----

    private fun sendCommand(command: ByteArray) {
        synchronized(txLock) {
            txQueue.addLast(command)
            pumpTxQueueLocked()
        }
    }

    private fun pumpTxQueueLocked() {
        if (stop || txInFlight) return
        val gatt = mBluetoothGatt ?: return
        val characteristic = writeCharacteristic ?: return
        val command = txQueue.removeFirstOrNull() ?: return
        txInFlight = true
        Log.i(TAG, "TX ${hex(command)}")
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    characteristic,
                    command,
                    writeType,
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                characteristic.value = command
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        }.onFailure { Log.stack(TAG, "writeCharacteristic", it) }.getOrDefault(false)
        if (!started) {
            txInFlight = false
            txQueue.addFirst(command)
            writeStartRetries++
            if (writeStartRetries > MAX_WRITE_START_RETRIES) {
                Log.w(TAG, "writeCharacteristic rejected repeatedly; resetting the link")
                failLink("write start rejected")
                return
            }
            Log.w(TAG, "writeCharacteristic did not start — will retry")
            handler.postDelayed({ synchronized(txLock) { pumpTxQueueLocked() } }, 500L)
        } else {
            writeStartRetries = 0
            // Some stacks omit onCharacteristicWrite for this peripheral; release the
            // queue so the follow-up request is not stuck behind a lost callback.
            handler.postDelayed(writeCompletionFallback, 2_000L)
        }
    }

    // ---- Link failure and reconnect ----

    /**
     * A device without the expected channels is the wrong device, not a transient
     * failure: stop retrying its address and wait for the user to pick a patch.
     */
    private fun rejectDevice(gatt: BluetoothGatt, reason: String) {
        Log.w(TAG, "Rejecting device ${gatt.device?.address}: $reason")
        deviceRejected = true
        mActiveBluetoothDevice = null
        mActiveDeviceAddress = null
        Applic.app?.let { ZikiPersistence.setLastAddress(it, "") }
        failLink(reason)
    }

    /** GATT auth/encryption failures reported as 5, 8, 15 or the vendor stack's 129. */
    private fun isAuthenticationFailure(status: Int): Boolean =
        status == 5 || status == 8 || status == 15 || status == 129

    /**
     * A bond inherited from the vendor app can be stale after a patch or firmware
     * change: the link says BOND_BONDED, but the sensor rejects the protected CCCD
     * write with 129. Drop the bond once or twice so the next connect pairs again.
     */
    private fun recoverBond(gatt: BluetoothGatt, status: Int) {
        val device = gatt.device
        if (device == null || bondRecoveryAttempts >= 2) {
            failLink("CCCD write status=$status after $bondRecoveryAttempts bond recovery attempts")
            return
        }
        bondRecoveryAttempts++
        clearSetupTimeout()
        Log.w(
            TAG,
            "CCCD write status=$status — removing stale bond and re-pairing " +
                "(attempt $bondRecoveryAttempts)",
        )
        phase = Phase.IDLE
        val removed = removeBond(device)
        Log.w(TAG, "Bond removal returned $removed")
        runCatching { closeGattTransport() }
        var waited = 0
        val waitForRemoval = object : Runnable {
            override fun run() {
                if (stop) return
                val stillBonded = device.bondState == BluetoothDevice.BOND_BONDED
                if (stillBonded && waited < 10) {
                    waited++
                    handler.postDelayed(this, 300L)
                } else {
                    connectDevice(0)
                }
            }
        }
        handler.postDelayed(waitForRemoval, 300L)
    }

    /** BluetoothDevice.removeBond() is hidden from the public SDK stubs. */
    private fun removeBond(device: BluetoothDevice): Boolean = runCatching {
        device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
    }.onFailure { Log.stack(TAG, "removeBond", it) }.getOrDefault(false)

    private fun failLink(reason: String) {
        Log.w(TAG, "Link failure: $reason")
        clearSetupTimeout()
        phase = Phase.ERROR
        runCatching { closeGattTransport() }
        resetSession()
        scheduleReconnect(nextReconnectDelay())
    }

    private fun dropLink(reason: String) {
        Log.w(TAG, "Dropping link: $reason")
        phase = Phase.IDLE
        runCatching { closeGattTransport() }
        resetSession()
        scheduleReconnect(RECONNECT_DELAY_MS)
    }

    private fun onLinkDisconnected(gatt: BluetoothGatt, status: Int) {
        val wasUp = linkUp
        linkUp = false
        clearAttemptDeadline()
        clearSetupTimeout()
        clearSyncTimeout()
        syncActive = false
        subscribing = false
        bondWaiting = false
        runCatching { gatt.close() }
        mBluetoothGatt = null
        phase = Phase.IDLE
        resetSession()
        val now = System.currentTimeMillis()
        if (wasUp && now - connectedAtMs >= STABLE_LINK_MS) {
            reconnectAttempts = 0
            directFailures = 0
        } else {
            reconnectAttempts++
            if (!wasUp) {
                directFailures++
                if (directFailures >= MAX_DIRECT_FAILURES) {
                    Log.i(TAG, "Forgetting stale address after $directFailures failed direct attempts")
                    mActiveBluetoothDevice = null
                    mActiveDeviceAddress = null
                    Applic.app?.let { ZikiPersistence.setLastAddress(it, "") }
                }
            }
        }
        Log.i(TAG, "Disconnected (status=$status, wasUp=$wasUp) — retry in ${nextReconnectDelay()}ms")
        UiRefreshBus.requestStatusRefresh()
        if (!stop) scheduleReconnect(nextReconnectDelay())
    }

    private fun nextReconnectDelay(): Long =
        RECONNECT_DELAYS_MS[reconnectAttempts.coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)]

    private fun scheduleReconnect(delayMs: Long) {
        if (stop) return
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun cancelReconnect() {
        handler.removeCallbacks(reconnectRunnable)
    }

    private fun armAttemptDeadline() {
        handler.removeCallbacks(attemptDeadlineRunnable)
        handler.postDelayed(attemptDeadlineRunnable, ATTEMPT_TIMEOUT_MS)
    }

    private fun clearAttemptDeadline() {
        handler.removeCallbacks(attemptDeadlineRunnable)
    }

    private fun armSetupTimeout() {
        handler.removeCallbacks(setupTimeoutRunnable)
        handler.postDelayed(setupTimeoutRunnable, SETUP_TIMEOUT_MS)
    }

    private fun clearSetupTimeout() {
        handler.removeCallbacks(setupTimeoutRunnable)
    }

    private fun armWatchdog() {
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, WATCHDOG_CHECK_MS)
    }

    private fun resetSession() {
        handler.removeCallbacks(writeCompletionFallback)
        handler.removeCallbacks(setupTimeoutRunnable)
        handler.removeCallbacks(livePollRunnable)
        handler.removeCallbacks(nativeWindowFallbackRunnable)
        clearSyncTimeout()
        syncActive = false
        syncRetries = 0
        synchronized(txLock) {
            txQueue.clear()
            txInFlight = false
        }
        synchronized(rxLock) { rxBuffer.reset() }
        notifyCharacteristic = null
        writeCharacteristic = null
        writeStartRetries = 0
        flashTotal = 0
        flashNext = 0
        flashNewestAtMs = 0L
    }

    private fun clearHandlerTasks() {
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(attemptDeadlineRunnable)
        handler.removeCallbacks(setupTimeoutRunnable)
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(syncTimeoutRunnable)
        handler.removeCallbacks(writeCompletionFallback)
        handler.removeCallbacks(livePollRunnable)
    }

    private fun quitHandlerThread() {
        handlerQuit = true
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    // ---- ManagedBluetoothSensorDriver lifecycle ----

    override fun softDisconnect() {
        setPause(true)
        clearHandlerTasks()
        linkUp = false
        phase = Phase.IDLE
        runCatching { closeGattTransport() }.onFailure { Log.stack(TAG, "softDisconnect", it) }
        resetSession()
        UiRefreshBus.requestStatusRefresh()
    }

    override fun softReconnect() {
        setPause(false)
        clearHandlerTasks()
        reconnectAttempts = 0
        directFailures = 0
        bondRecoveryAttempts = 0
        deviceRejected = false
        linkUp = false
        runCatching { closeGattTransport() }.onFailure { Log.stack(TAG, "softReconnect", it) }
        resetSession()
        phase = Phase.IDLE
        handler.postDelayed({ if (!stop) connectDevice(0) }, 250L)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        synchronized(readingLock) {
            setPause(true)
            phase = Phase.IDLE
            runCatching { close() }.onFailure { Log.stack(TAG, "terminateManagedSensor(close)", it) }
            runCatching { Natives.finishSensorById(sensorCode) }
                .onFailure { Log.stack(TAG, "terminateManagedSensor(finishSensorById)", it) }
            if (wipeData) Applic.app?.let { ZikiPersistence.clear(it) }
        }
    }

    override fun onBluetoothAdapterUnavailable() {
        clearHandlerTasks()
        linkUp = false
        phase = Phase.IDLE
        resetSession()
        UiRefreshBus.requestStatusRefresh()
    }

    override fun removeManagedPersistence(context: android.content.Context) {
        ZikiPersistence.clear(context)
    }

    override fun close() {
        phase = Phase.IDLE
        linkUp = false
        syncActive = false
        if (stop) quitHandlerThread() else clearHandlerTasks()
        resetSession()
        super.close()
    }

    private fun u8(value: Byte): Int = value.toInt() and 0xFF

    private fun hex(data: ByteArray): String =
        data.joinToString(" ") { "%02X".format(it) }

    /** Vendor history path replaces an out-of-range word with the previous sample (776 for the first). */
    private fun sanitizeAdc(raw: Int, previous: Int?): Int =
        if (raw in 0..4095) raw else previous ?: 776

    private val KNOWN_COMMANDS = setOf(
        ZikiConstants.CMD_GET_DATA,
        ZikiConstants.CMD_INQ_LOCAL_DATA,
        ZikiConstants.CMD_GET_LOCAL_DATA,
        ZikiConstants.CMD_INQ_FLASH_DATA,
        ZikiConstants.CMD_GET_FLASH_DATA,
        ZikiConstants.CMD_GET_CGM_PARA,
    )
}
