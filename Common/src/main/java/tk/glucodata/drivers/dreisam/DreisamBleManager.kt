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
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.GlucoseReadingSource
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

    private val mainHandler = Handler(Looper.getMainLooper())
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
    @Volatile private var historyTotalIndex = Int.MAX_VALUE
    @Volatile private var activationMs = 0L
    private val writeQueue = ArrayDeque<ByteArray>()
    @Volatile private var writePending = false
    @Volatile private var handshakeStarted = false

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
        if (Applic.isWearable) return false
        if (coefficients == null) {
            setPhase(Phase.IDLE, localized(R.string.dreisam_status_code_needed, "Enter Dreisam code"))
            return false
        }
        stop = false
        mainHandler.postDelayed({ startScan() }, delayMillis.coerceAtLeast(0L))
        return true
    }

    override fun close() {
        gatt?.close()
        gatt = null
        super.close()
    }

    override fun softDisconnect() {
        stop = true
        gatt?.disconnect()
        setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
    }

    override fun softReconnect() {
        stop = false
        startScan()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        stop = true
        gatt?.close()
        gatt = null
        if (wipeData) Applic.app?.let(DreisamRegistry::clear)
    }

    override fun removeManagedPersistence(context: Context) = DreisamRegistry.clear(context)

    internal fun updateCode(value: String) {
        code = value.trim().uppercase()
        coefficients = DreisamCalibration.fromCode(code)
    }

    private fun localized(resId: Int, fallback: String): String = Applic.app?.getString(resId) ?: fallback

    private fun setPhase(newPhase: Phase, message: String) {
        phase = newPhase
        status = message
        UiRefreshBus.requestStatusRefresh()
    }

    private fun startScan() {
        val context = Applic.app ?: return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val scanner = adapter.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(DreisamConstants.SERVICE_NOTIFY)))
            .build()
        setPhase(Phase.SCANNING, localized(R.string.dreisam_status_scanning, "Scanning Dreisam"))
        scanner.startScan(listOf(filter), ScanSettings.Builder().build(), scanCallback)
        mainHandler.postDelayed({ runCatching { scanner.stopScan(scanCallback) } }, 30_000L)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val context = Applic.app ?: return
            val scanner = BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner ?: return
            runCatching { scanner.stopScan(this) }
            setPhase(Phase.CONNECTING, localized(R.string.dreisam_status_connecting, "Connecting Dreisam"))
            gatt = result.device.connectGatt(context, false, gattCallback)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            this@DreisamBleManager.noteFirstGattCallback("onConnectionStateChange", gatt)
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                handshakeStarted = false
                writeQueue.clear()
                writePending = false
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                setPhase(Phase.IDLE, localized(R.string.dreisam_status_paused, "Dreisam paused"))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val notifyService = gatt.getService(UUID.fromString(DreisamConstants.SERVICE_NOTIFY))
            val writeService = gatt.getService(UUID.fromString(DreisamConstants.SERVICE_WRITE))
            notifyCharacteristic = notifyService?.getCharacteristic(UUID.fromString(DreisamConstants.CHAR_NOTIFY))
            writeCharacteristic = writeService?.getCharacteristic(UUID.fromString(DreisamConstants.CHAR_WRITE))
            if (notifyCharacteristic == null || writeCharacteristic == null) {
                setPhase(Phase.IDLE, localized(R.string.dreisam_status_unsupported, "Dreisam services not found"))
                return
            }
            enableNotifications(gatt, notifyCharacteristic!!)
            readSerial(gatt)
            mainHandler.postDelayed({ beginHandshake() }, 1_000L)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val value = characteristic.getStringValue(0)
            if (!value.isNullOrBlank()) {
                Applic.app?.let { DreisamRegistry.saveSerial(it, value) }
            }
            beginHandshake()
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writePending = false
            if (status == BluetoothGatt.GATT_SUCCESS) drainWriteQueue()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val frame = DreisamProtocol.parse(characteristic.value ?: return) ?: return
            handleFrame(frame)
        }
    }

    private fun enableNotifications(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val descriptor = characteristic.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (descriptor == null || !gatt.setCharacteristicNotification(characteristic, true)) return
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        gatt.writeDescriptor(descriptor)
    }

    private fun readSerial(gatt: BluetoothGatt) {
        val service = gatt.getService(UUID.fromString(DreisamConstants.SERVICE_DEVICE_INFO)) ?: return
        val characteristic = service.getCharacteristic(UUID.fromString(DreisamConstants.CHAR_SERIAL)) ?: return
        gatt.readCharacteristic(characteristic)
    }

    private fun send(command: Byte, payload: ByteArray? = null) {
        val version = Applic.app?.let { DreisamRegistry.load(it).protocolVersion }
            ?: DreisamConstants.DEFAULT_PROTOCOL_VERSION
        val frame = runCatching { DreisamProtocol.frame(command, payload, version) }.getOrNull() ?: return
        writeQueue.addLast(frame)
        drainWriteQueue()
    }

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

    private fun beginHandshake() {
        if (handshakeStarted || writeCharacteristic == null) return
        handshakeStarted = true
        activationMs = Applic.app?.let { DreisamRegistry.activationMs(it) } ?: 0L
        historyStartIndex = DreisamSessionPolicy.normalizeIndex(Applic.app?.let { DreisamRegistry.lastHistoryIndex(it) } ?: 0)
        send(DreisamConstants.CMD_READ_TIME)
    }

    private fun handleFrame(frame: DreisamFrame) {
        val currentCoefficients = coefficients ?: return
        when (frame.command) {
            DreisamConstants.CMD_READ_TIME -> {
                val deviceTimeSec = DreisamParser.deviceTimeSec(frame.toByteArrayWithFrame(frame.version))
                if (deviceTimeSec <= 0L) {
                    send(DreisamConstants.CMD_SET_TIME, legacyTimePayload())
                } else {
                    val runtime = DreisamParser.runtimeMinutes(frame.toByteArrayWithFrame(frame.version))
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
                if (page != null) {
                    publish(page.readings.map(DreisamParser::bridgeReading))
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
            }
            DreisamConstants.CMD_HEARTBEAT -> {
                val heartbeat = DreisamParser.heartbeat(frame.toByteArrayWithFrame(frame.version), currentCoefficients)
                if (heartbeat != null) publish(listOf(DreisamParser.bridgeReading(heartbeat.reading)))
            }
        }
    }

    private fun DreisamFrame.toByteArrayWithFrame(version: Int): ByteArray {
        val payloadOnly = payload
        return DreisamProtocol.frame(command, payloadOnly, version)
    }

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

    private fun publish(readings: List<VirtualGlucoseSensorBridge.Reading>) {
        val usable = readings.filter { it.glucoseMgdl.isFinite() && it.glucoseMgdl > 0f }
        if (usable.isEmpty()) return
        VirtualGlucoseSensorBridge.importHistory(
            sensorSerial = SerialNumber,
            readings = usable,
            logLabel = "Dreisam",
            mirrorToNative = true,
            source = GlucoseReadingSource.DREISAM,
            nativeFamily = ManagedSensorUiFamily.DREISAM,
        )
        val newest = usable.maxByOrNull { it.timestampMs } ?: return
        VirtualGlucoseSensorBridge.publishCurrent(
            sensorSerial = SerialNumber,
            reading = newest,
            sensorGen = SENSOR_GEN,
            logLabel = "Dreisam",
            mirrorToNative = true,
            source = GlucoseReadingSource.DREISAM,
            nativeFamily = ManagedSensorUiFamily.DREISAM,
        )
        latestReadingTimeMs = newest.timestampMs
        latestReadingMmol = newest.glucoseMgdl / DreisamConstants.MMOL_TO_MGDL
        Log.i(TAG, "Published ${usable.size} Dreisam readings")
    }
}
