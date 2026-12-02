package tk.glucodata.drivers.dreisam

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelUuid
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import tk.glucodata.Applic
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorCurrentSnapshot
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.VirtualGlucoseSensorBridge

class DreisamBleManager(
    serial: String,
    private var code: String,
    dataptr: Long,
) : SuperGattCallback(serial, dataptr, SENSOR_GEN), ManagedBluetoothSensorDriver {

    companion object {
        private const val TAG = "DreisamCgm"
        private const val SENSOR_GEN = 0
    }

    private enum class Phase { IDLE, SCANNING, CONNECTING, SYNCING, FOLLOWING }

    private enum class Reject(val reason: String) {
        WRONG_SENSOR("Connected transmitter does not match the configured sensor"),
        SERVICES_MISSING("Dreisam services not found"),
        GATT_TEMPORARY("Dreisam temporarily unavailable"),
    }

    private val sessionThread = HandlerThread("Dreisam-session-$serial").also { it.start() }
    private val sessionHandler = Handler(sessionThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)

    @Volatile private var phase = Phase.IDLE
    @Volatile private var status = localized(R.string.dreisam_status_idle, "Dreisam idle")
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var writeCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var coefficients: DreisamCoefficients? = DreisamCalibration.fromCode(code)
    @Volatile private var latestReadingTimeMs = 0L
    @Volatile private var latestReadingMmol = Float.NaN
    @Volatile private var viewModeValue = 0
    @Volatile private var historyStartIndex = DreisamSessionPolicy.FIRST_INDEX
    @Volatile private var activationMs = 0L
    @Volatile private var handshakeStarted = false
    @Volatile private var verifiedSensor = false
    private val writeQueue = ArrayDeque<ByteArray>()
    private val rejectedAddresses = Collections.synchronizedSet(mutableSetOf<String>())
    @Volatile private var writePending = false

    override var viewMode: Int
        get() = viewModeValue
        set(value) { viewModeValue = value.coerceIn(0, 2) }

    override fun canConnectWithoutDataptr(): Boolean = true
    override fun hasNativeSensorBacking(): Boolean = false
    override fun shouldUseNativeHistorySync(): Boolean = false
    override fun managesLiveRoomStorage(): Boolean = true
    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false
    override fun isManagedOutsideNativeActiveSet(): Boolean = true
    override fun shouldShowSearchingStatusWhenIdle(): Boolean = false
    override fun usesBluetoothDiscovery(): Boolean = true

    override fun matchesManagedSensorId(sensorId: String?): Boolean {
        val context = Applic.app ?: return false
        return DreisamRegistry.matchesSensorId(DreisamRegistry.load(context), sensorId)
    }

    override fun mygetDeviceName(): String = localized(R.string.dreisam_title, "Dreisam CGM")
    override fun getDetailedBleStatus(): String = status

    override fun getManagedCurrentSnapshot(maxAgeMillis: Long): ManagedSensorCurrentSnapshot? {
        val time = latestReadingTimeMs
        val mmol = latestReadingMmol
        if (time <= 0L || !mmol.isFinite() || mmol <= 0f) return null
        if (kotlin.math.abs(System.currentTimeMillis() - time) > maxAgeMillis) return null
        val mgdl = mmol * DreisamConstants.MMOL_TO_MGDL
        return ManagedSensorCurrentSnapshot(
            timeMillis = time,
            glucoseValue = if (Applic.unit == 1) mmol else mgdl,
            rawGlucoseValue = Float.NaN,
            rate = 0f,
            sensorGen = SENSOR_GEN,
        )
    }

    override fun getManagedUiSnapshot(activeSensorId: String?): ManagedSensorUiSnapshot =
        ManagedSensorUiSnapshot(
            serial = SerialNumber,
            displayName = localized(R.string.dreisam_title, "Dreisam CGM"),
            deviceAddress = Applic.app?.let { DreisamRegistry.load(it).serial } ?: "",
            uiFamily = ManagedSensorUiFamily.DREISAM,
            connectionStatus = when (phase) {
                Phase.FOLLOWING -> localized(R.string.dreisam_status_following, "Following Dreisam")
                Phase.SYNCING -> localized(R.string.dreisam_status_syncing, "Syncing Dreisam")
                Phase.SCANNING, Phase.CONNECTING -> localized(R.string.dreisam_status_connecting, "Connecting Dreisam")
                Phase.IDLE -> localized(R.string.dreisam_status_idle, "Dreisam idle")
            },
            detailedStatus = status,
            subtitleStatus = status,
            showConnectionStatusInDetails = true,
            isUiEnabled = true,
            isActive = SensorIdentity.matches(activeSensorId, SerialNumber),
            dataptr = 0L,
            viewMode = viewModeValue,
            supportsDisplayModes = false,
            supportsManualCalibration = false,
            supportsHardwareReset = false,
            isVendorConnected = phase == Phase.FOLLOWING,
            vendorModel = localized(R.string.dreisam_title, "Dreisam CGM"),
        )

    override fun connectDevice(delayMillis: Long): Boolean {
        if (Applic.isWearable || coefficients == null) return false
        stop = false
        rejectedAddresses.clear()
        generation.incrementAndGet()
        val token = generation.get()
        mainHandler.postDelayed({
            if (token == generation.get() && !stop) startScan(token)
        }, delayMillis.coerceAtLeast(0L))
        return true
    }

    override fun close() {
        generation.incrementAndGet()
        cancelScan()
        sessionHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)
        gatt?.close()
        gatt = null
        sessionThread.quitSafely()
        super.close()
    }

    override fun softDisconnect() {
        stop = true
        generation.incrementAndGet()
        sessionHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)
        cancelScan()
        closeGatt()
        setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
    }

    override fun softReconnect() {
        stop = false
        generation.incrementAndGet()
        startScan(generation.get())
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        softDisconnect()
        if (wipeData) Applic.app?.let(DreisamRegistry::clear)
    }

    override fun removeManagedPersistence(context: Context) = DreisamRegistry.removeActiveSensor(context)

    internal fun updateCode(value: String) {
        code = DreisamCode.normalize(value) ?: value.trim().uppercase()
        coefficients = DreisamCalibration.fromCode(code)
        rejectedAddresses.clear()
    }

    internal fun connectAfterSetup() {
        stop = false
        generation.incrementAndGet()
        startScan(generation.get())
    }

    private fun localized(resId: Int, fallback: String): String = Applic.app?.getString(resId) ?: fallback

    private fun setPhase(newPhase: Phase, message: String) {
        phase = newPhase
        status = message
        UiRefreshBus.requestStatusRefresh()
    }

    private fun cancelScan() {
        activeScanToken = 0
        val scanner = BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner ?: return
        runCatching { scanner.stopScan(scanCallback) }
    }

    private fun closeGatt() {
        val current = gatt ?: return
        gatt = null
        runCatching { current.close() }
    }

    private fun startScan(token: Int) {
        activeScanToken = token
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val scanner = adapter.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(DreisamConstants.SERVICE_NOTIFY)))
            .build()
        setPhase(Phase.SCANNING, localized(R.string.dreisam_status_scanning, "Scanning Dreisam"))
        runCatching { scanner.startScan(listOf(filter), ScanSettings.Builder().build(), scanCallback) }
        sessionHandler.postDelayed({
            if (!stop && activeScanToken == token && phase == Phase.SCANNING) {
                cancelScan()
                setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
            }
        }, 30_000L)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            sessionHandler.post {
                if (stop || activeScanToken == 0) return@post
                if (result.device.address in rejectedAddresses) return@post
                cancelScan()
                val context = Applic.app ?: return@post
                verifiedSensor = false
                setPhase(Phase.CONNECTING, localized(R.string.dreisam_status_connecting, "Connecting Dreisam"))
                closeGatt()
                val connected = result.device.connectGatt(context, false, gattCallback)
                gatt = connected
                if (connected != null) {
                    scheduleConnectionTimeout(connected)
                } else {
                    setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
                }
            }
        }
    }

    @Volatile private var activeScanToken = 0

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            this@DreisamBleManager.noteFirstGattCallback("onConnectionStateChange", gatt)
            sessionHandler.post {
                if (stop || this@DreisamBleManager.gatt !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    handshakeStarted = false
                    writeQueue.clear()
                    writePending = false
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    closeMatchingGatt(gatt)
                    setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            sessionHandler.post {
                if (stop || this@DreisamBleManager.gatt !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    reject(Reject.GATT_TEMPORARY, gatt)
                    return@post
                }
                val notifyService = gatt.getService(UUID.fromString(DreisamConstants.SERVICE_NOTIFY))
                val writeService = gatt.getService(UUID.fromString(DreisamConstants.SERVICE_WRITE))
                notifyCharacteristic = notifyService?.getCharacteristic(UUID.fromString(DreisamConstants.CHAR_NOTIFY))
                writeCharacteristic = writeService?.getCharacteristic(UUID.fromString(DreisamConstants.CHAR_WRITE))
                if (notifyCharacteristic == null || writeCharacteristic == null) {
                    reject(Reject.SERVICES_MISSING, gatt)
                    return@post
                }
                val notifyStep = enableNotifications(gatt, notifyCharacteristic!!)
                if (notifyStep != SetupStep.OK) setupReject(notifyStep, gatt)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            sessionHandler.post {
                if (stop || this@DreisamBleManager.gatt !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    reject(Reject.GATT_TEMPORARY, gatt)
                    return@post
                }
                val serialStep = readSerial(gatt)
                if (serialStep != SetupStep.OK) setupReject(serialStep, gatt)
            }
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            sessionHandler.post {
                if (stop || this@DreisamBleManager.gatt !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    reject(Reject.GATT_TEMPORARY, gatt)
                    return@post
                }
                val serial = characteristic.getStringValue(0)?.trim().orEmpty()
                val saved = Applic.app?.let { DreisamRegistry.load(it).serial }.orEmpty()
                if (saved.isNotBlank() && serial != saved) {
                    reject(Reject.WRONG_SENSOR, gatt)
                    return@post
                }
                if (serial.isNotBlank()) Applic.app?.let { DreisamRegistry.saveSerial(it, serial) }
                verifiedSensor = true
                setPhase(Phase.SYNCING, localized(R.string.dreisam_status_syncing, "Syncing Dreisam"))
                beginHandshake()
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            sessionHandler.post {
                writePending = false
                if (!stop && status == BluetoothGatt.GATT_SUCCESS) drainWriteQueue()
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value ?: return
            sessionHandler.post {
                if (stop || !verifiedSensor || this@DreisamBleManager.gatt !== gatt) return@post
                val frame = DreisamProtocol.parse(value) ?: return@post
                handleFrame(frame)
            }
        }
    }

    private fun reject(reason: Reject, gatt: BluetoothGatt) {
        if (reason == Reject.WRONG_SENSOR || reason == Reject.SERVICES_MISSING) {
            rejectedAddresses.add(gatt.device.address)
        }
        setPhase(Phase.SCANNING, localized(resIdFor(reason), reason.reason))
        closeMatchingGatt(gatt)
        val token = generation.get()
        sessionHandler.postDelayed({
            if (!stop && generation.get() == token) startScan(token)
        }, 500L)
    }

    private fun resIdFor(reason: Reject): Int = when (reason) {
        Reject.WRONG_SENSOR -> R.string.dreisam_status_wrong_sensor
        Reject.SERVICES_MISSING, Reject.GATT_TEMPORARY -> R.string.dreisam_status_unsupported
    }

    private fun scheduleConnectionTimeout(handle: BluetoothGatt) {
        sessionHandler.postDelayed({
            if (!stop && phase == Phase.CONNECTING && this.gatt === handle) {
                closeMatchingGatt(handle)
                setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
            }
        }, 15_000L)
    }

    private fun closeMatchingGatt(gatt: BluetoothGatt) {
        if (this.gatt === gatt) {
            this.gatt = null
        }
        runCatching { gatt.close() }
    }

    private enum class SetupStep { OK, MISSING, FAILED }

    private fun setupReject(step: SetupStep, gatt: BluetoothGatt) {
        reject(if (step == SetupStep.MISSING) Reject.SERVICES_MISSING else Reject.GATT_TEMPORARY, gatt)
    }

    private fun enableNotifications(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic): SetupStep {
        val descriptor = characteristic.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            ?: return SetupStep.MISSING
        if (!gatt.setCharacteristicNotification(characteristic, true)) return SetupStep.FAILED
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (runCatching { gatt.writeDescriptor(descriptor) }.getOrDefault(false)) {
            SetupStep.OK
        } else {
            SetupStep.FAILED
        }
    }

    private fun readSerial(gatt: BluetoothGatt): SetupStep {
        val service = gatt.getService(UUID.fromString(DreisamConstants.SERVICE_DEVICE_INFO))
            ?: return SetupStep.MISSING
        val characteristic = service.getCharacteristic(UUID.fromString(DreisamConstants.CHAR_SERIAL))
            ?: return SetupStep.MISSING
        return if (runCatching { gatt.readCharacteristic(characteristic) }.getOrDefault(false)) {
            SetupStep.OK
        } else {
            SetupStep.FAILED
        }
    }

    @Synchronized
    private fun send(command: Byte, payload: ByteArray? = null) {
        val version = Applic.app?.let { DreisamRegistry.load(it).protocolVersion }
            ?: DreisamConstants.DEFAULT_PROTOCOL_VERSION
        val frame = runCatching { DreisamProtocol.frame(command, payload, version) }.getOrNull() ?: return
        writeQueue.addLast(frame)
        drainWriteQueue()
    }

    @Synchronized
    private fun drainWriteQueue() {
        if (writePending) return
        val characteristic = writeCharacteristic ?: return
        val gatt = gatt ?: return
        val frame = writeQueue.removeFirstOrNull() ?: return
        writePending = true
        characteristic.value = frame
        if (!runCatching { gatt.writeCharacteristic(characteristic) }.getOrDefault(false)) {
            writePending = false
        }
    }

    @Synchronized
    private fun beginHandshake() {
        if (handshakeStarted || writeCharacteristic == null || !verifiedSensor) return
        handshakeStarted = true
        activationMs = Applic.app?.let { DreisamRegistry.activationMs(it) } ?: 0L
        historyStartIndex = DreisamSessionPolicy.normalizeIndex(Applic.app?.let { DreisamRegistry.lastHistoryIndex(it) } ?: 0)
        send(DreisamConstants.CMD_READ_TIME)
    }

    private fun handleFrame(frame: DreisamFrame) {
        val currentCoefficients = coefficients ?: return
        when (frame.command) {
            DreisamConstants.CMD_READ_TIME -> {
                val full = frame.toByteArrayWithFrame(frame.version)
                val deviceTimeSec = DreisamParser.deviceTimeSec(full)
                if (deviceTimeSec <= 0L) {
                    send(DreisamConstants.CMD_SET_TIME, legacyTimePayload())
                } else {
                    val runtime = DreisamParser.runtimeMinutes(full)
                    val derived = deviceTimeSec * 1000L - runtime * 60_000L
                    if (derived > 0L) {
                        activationMs = derived
                        Applic.app?.let { DreisamRegistry.saveActivation(it, derived) }
                    }
                }
                send(DreisamConstants.CMD_ALGORITHM)
            }
            DreisamConstants.CMD_ALGORITHM -> {
                val key = frame.payload.joinToString("") { "%02X".format(it.toInt() and 0xff) }
                Applic.app?.let { DreisamRegistry.saveAlgorithm(it, frame.version, key) }
                send(DreisamConstants.CMD_HEARTBEAT_ENABLE)
                requestHistoryPage()
            }
            DreisamConstants.CMD_HISTORY -> {
                val page = DreisamParser.history(
                    frame.toByteArrayWithFrame(frame.version),
                    currentCoefficients,
                    activationMs.takeIf { it > 0L },
                )
                if (page == null) return
                val saved = publish(page.readings.map(DreisamParser::bridgeReading), updateCurrent = false)
                if (!saved) return
                val next = DreisamSessionPolicy.nextRequest(page.startIndex, page.sampleCount, page.totalIndex)
                if (next != null) {
                    historyStartIndex = next
                    Applic.app?.let { DreisamRegistry.saveHistoryIndex(it, next) }
                    requestHistoryPage()
                } else {
                    Applic.app?.let {
                        DreisamRegistry.saveHistoryIndex(it, page.startIndex + page.sampleCount - 1)
                    }
                    setPhase(Phase.FOLLOWING, localized(R.string.dreisam_status_following, "Following Dreisam"))
                }
            }
            DreisamConstants.CMD_HEARTBEAT -> {
                val heartbeat = DreisamParser.heartbeat(frame.toByteArrayWithFrame(frame.version), currentCoefficients)
                if (heartbeat != null) publish(listOf(DreisamParser.bridgeReading(heartbeat.reading)), updateCurrent = true)
            }
        }
    }

    private fun DreisamFrame.toByteArrayWithFrame(version: Int): ByteArray =
        DreisamProtocol.frame(command, payload, version)

    private fun legacyTimePayload(): ByteArray {
        val calendar = java.util.Calendar.getInstance()
        return byteArrayOf(
            (calendar.get(java.util.Calendar.YEAR) - 2000).toByte(),
            (calendar.get(java.util.Calendar.MONTH) + 1).toByte(),
            calendar.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            calendar.get(java.util.Calendar.HOUR_OF_DAY).toByte(),
            calendar.get(java.util.Calendar.MINUTE).toByte(),
            calendar.get(java.util.Calendar.SECOND).toByte(),
        )
    }

    private fun requestHistoryPage() {
        send(DreisamConstants.CMD_HISTORY, DreisamSessionPolicy.historyPayload(historyStartIndex))
        setPhase(Phase.SYNCING, localized(R.string.dreisam_status_syncing, "Syncing Dreisam"))
    }

    private fun publish(
        readings: List<VirtualGlucoseSensorBridge.Reading>,
        updateCurrent: Boolean,
    ): Boolean {
        val usable = readings.filter { it.glucoseMgdl.isFinite() && it.glucoseMgdl > 0f }
        if (usable.isEmpty()) return true
        val stored = VirtualGlucoseSensorBridge.importHistory(
            sensorSerial = SerialNumber,
            readings = usable,
            logLabel = "Dreisam",
            mirrorToNative = false,
            source = GlucoseReadingSource.DREISAM,
            nativeFamily = ManagedSensorUiFamily.DREISAM,
        )
        if (stored == 0 && !updateCurrent) return false
        if (stored == 0) Log.w(TAG, "Room write failed; publishing live Dreisam reading anyway")
        VirtualGlucoseSensorBridge.mirrorToNative(
            sensorSerial = SerialNumber,
            readings = usable,
            logLabel = "Dreisam",
            nativeFamily = ManagedSensorUiFamily.DREISAM,
        )
        val newest = usable.maxByOrNull { it.timestampMs } ?: return true
        HistorySyncAccess.storeCurrentReadingWithSourceAsync(
            newest.timestampMs,
            newest.storageGlucoseMgdl,
            0f,
            newest.rate.takeIf { it.isFinite() } ?: 0f,
            SerialNumber,
            GlucoseReadingSource.DREISAM,
        )
        val displayValue = if (Applic.unit == 1) {
            newest.primaryGlucoseMgdl / DreisamConstants.MMOL_TO_MGDL
        } else {
            newest.primaryGlucoseMgdl
        }
        SuperGattCallback.processExternalCurrentReading(
            SerialNumber,
            LiveReadingLanes.stock(displayValue, Float.NaN),
            newest.rate.takeIf { it.isFinite() } ?: 0f,
            newest.timestampMs,
            SENSOR_GEN,
        )
        UiRefreshBus.requestDataRefresh()
        if (updateCurrent && newest.timestampMs > latestReadingTimeMs) {
            latestReadingTimeMs = newest.timestampMs
            latestReadingMmol = newest.primaryGlucoseMgdl / DreisamConstants.MMOL_TO_MGDL
            completeManagedLiveReading(newest.timestampMs)
        }
        setPhase(Phase.FOLLOWING, localized(R.string.dreisam_status_following, "Following Dreisam"))
        Log.i(TAG, "Published ${usable.size} Dreisam readings")
        return true
    }
}
