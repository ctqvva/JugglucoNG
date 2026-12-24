package tk.glucodata.drivers.scgm

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.VirtualGlucoseSensorBridge

@SuppressLint("MissingPermission")
class ScgmBleManager(
    sensorId: String,
    dataptr: Long,
) : SuperGattCallback(sensorId, dataptr, ScgmConstants.SENSOR_GEN), ScgmDriver {

    companion object {
        private const val TAG = "ScgmBLE"
        private val CCCD = UUID.fromString(ScgmConstants.CCCD_UUID)
        private val FALLBACK_SERVICE = UUID.fromString(ScgmConstants.FALLBACK_SERVICE_UUID)
        private val FALLBACK_NOTIFY = UUID.fromString(ScgmConstants.FALLBACK_NOTIFY_UUID)
        private const val DISCOVERY_DELAY_MS = 250L
        private const val WRITE_RETRY_DELAY_MS = 300L
        private const val MAX_WRITE_RETRIES = 2
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val SCAN_WAIT_TIMEOUT_MS = 30_000L
        private const val MAX_SILENT_CONNECT_ATTEMPTS = 2
        private const val CONNECT_BACKOFF_MS = 60_000L
        private const val SETUP_TIMEOUT_MS = 30_000L
        private const val WRITE_TIMEOUT_MS = 5_000L
        private const val HISTORY_REPLY_TIMEOUT_MS = 8_000L
        private const val MAX_HISTORY_PAGE_RETRIES = 2
    }

    enum class Phase { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, STREAMING, ERROR }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    override var viewMode: Int = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private val txQueue = ArrayDeque<ByteArray>()
    @Volatile private var txInFlight = false
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile private var calibration: ScgmCalibration = ScgmCalibration(
        ScgmConstants.DEFAULT_K,
        ScgmConstants.DEFAULT_B,
    )
    @Volatile private var useAtMs = 0L
    @Volatile private var bootAtSeconds = 0L
    @Volatile private var lastPid = 0
    @Volatile private var lastTimeMs = 0L
    @Volatile private var liveAnchorPid = 0
    @Volatile private var liveAnchorTimeMs = 0L
    @Volatile private var nextBrokePosition = 0
    @Volatile private var batteryMv = 0
    @Volatile private var firmwareInfo = ""
    @Volatile private var advDeviceCode = ""
    @Volatile private var deviceVerified = false
    @Volatile private var isReadingHistory = false
    @Volatile private var historyExpectedStart = 0
    @Volatile private var historyEndIndex = 0
    @Volatile private var historyPageRetries = 0
    @Volatile private var lastRealtimeAtMs = 0L
    @Volatile private var latestNativeReading: VirtualGlucoseSensorBridge.Reading? = null
    @Volatile private var historyNativeWindowPending = true
    @Volatile private var silentConnectAttempts = 0
    @Volatile private var nextConnectAllowedAtMs = 0L
    @Volatile private var connectScheduled = false
    @Volatile private var scanWaitDeadlineMs = 0L
    private val rejectedAddresses = HashSet<String>()

    private val reconnectRunnable = Runnable {
        nextConnectAllowedAtMs = 0L
        if (!stop && mBluetoothGatt == null) connectDevice(0L)
    }

    private val scanTimeoutRunnable = Runnable {
        if (stop || mBluetoothGatt != null || connectScheduled) return@Runnable
        if (phase == Phase.IDLE && System.currentTimeMillis() >= scanWaitDeadlineMs) {
            phase = Phase.ERROR
            scheduleRetry()
            UiRefreshBus.requestStatusRefresh()
        }
    }

    private val stateLock = Any()
    private val readingLock = Any()
    private val rxLock = Any()
    private val rxBuffer = ByteArrayOutputStream()
    private var pendingRetryFrame: ByteArray? = null
    private var inFlightFrame: ByteArray? = null
    private var writeRetries = 0

    private val setupTimeoutRunnable = Runnable {
        if (stop) return@Runnable
        if (phase == Phase.DISCOVERING || phase == Phase.SUBSCRIBING) {
            Log.w(TAG, "Setup stalled in $phase")
            resetFailedSession()
        }
    }

    private val writeTimeoutRunnable = Runnable {
        if (stop) return@Runnable
        synchronized(stateLock) {
            if (!txInFlight || inFlightFrame == null) return@Runnable
        }
        // A late callback for this write must not release a newer one: retire the
        // whole session instead of retrying on top of an unconfirmed write.
        Log.w(TAG, "No write callback; resetting the session")
        resetFailedSession()
    }

    private val historyReplyTimeoutRunnable = Runnable {
        if (stop || !isReadingHistory) return@Runnable
        if (synchronized(rxLock) { rxBuffer.size() > 0 }) {
            Log.w(TAG, "Incomplete SCGM history reply before timeout — resetting session")
            resetFailedSession()
            return@Runnable
        }
        if (historyPageRetries >= MAX_HISTORY_PAGE_RETRIES) {
            Log.w(TAG, "SCGM history page $historyExpectedStart missing after $historyPageRetries retries")
            resetFailedSession()
            return@Runnable
        }
        historyPageRetries++
        Log.w(TAG, "SCGM history page $historyExpectedStart timed out — re-requesting (attempt $historyPageRetries)")
        requestHistoryPage()
    }

    private val livePollRunnable = object : Runnable {
        override fun run() {
            if (stop) return
            if (phase == Phase.STREAMING && deviceVerified) {
                val now = System.currentTimeMillis()
                val lastRealtime = lastRealtimeAtMs.takeIf { it > 0L } ?: connectTime
                if (now - lastRealtime > 90_000L) {
                    Log.i(TAG, "Polling current result (no live frame for ${(now - lastRealtime) / 1000}s)")
                    enqueue(ScgmParser.currentResult())
                }
            }
            mainHandler.postDelayed(this, 60_000L)
        }
    }

    private val nativeWindowFallbackRunnable: Runnable = object : Runnable {
        override fun run() {
            if (stop || !historyNativeWindowPending) return
            if (isReadingHistory) {
                mainHandler.postDelayed(nativeWindowFallbackRunnable, 10_000L)
                return
            }
            historyNativeWindowPending = false
            mirrorLatestReadingToNative()
        }
    }

    private fun mirrorLatestReadingToNative() {
        val sensorId = SerialNumber ?: return
        val reading = latestNativeReading ?: return
        VirtualGlucoseSensorBridge.mirrorToNative(
            sensorId,
            listOf(reading),
            "SCGM",
            ManagedSensorUiFamily.SCGM,
        )
    }

    private fun markHistoryNativeWindowReady() {
        if (!historyNativeWindowPending) return
        historyNativeWindowPending = false
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        mirrorLatestReadingToNative()
    }

    private fun clearHistoryState() {
        mainHandler.removeCallbacks(historyReplyTimeoutRunnable)
        isReadingHistory = false
        historyExpectedStart = 0
        historyEndIndex = 0
        historyPageRetries = 0
    }

    private fun armSetupTimeout() {
        mainHandler.removeCallbacks(setupTimeoutRunnable)
        mainHandler.postDelayed(setupTimeoutRunnable, SETUP_TIMEOUT_MS)
    }

    private fun clearSetupTimeout() {
        mainHandler.removeCallbacks(setupTimeoutRunnable)
    }

    private fun armWriteTimeout() {
        mainHandler.removeCallbacks(writeTimeoutRunnable)
        mainHandler.postDelayed(writeTimeoutRunnable, WRITE_TIMEOUT_MS)
    }

    private fun clearWriteTimeout() {
        mainHandler.removeCallbacks(writeTimeoutRunnable)
    }

    init {
        Applic.app?.let(::applyRegistrySettings)
    }

    fun applyRegistrySettings(context: Context) {
        calibration = ScgmRegistry.getCalibration(context)
        useAtMs = ScgmRegistry.getUseAtMs(context)
        bootAtSeconds = ScgmRegistry.getBootAtSeconds(context)
        lastPid = ScgmRegistry.getLastPid(context)
        lastTimeMs = ScgmRegistry.getLastTimeMs(context)
        nextBrokePosition = ScgmRegistry.getNextBrokePosition(context)
        firmwareInfo = ScgmRegistry.getFirmware(context)
    }

    override fun getConnectionStatus(): String = getDetailedBleStatus()

    override fun getDetailedBleStatus(): String = when (phase) {
        Phase.IDLE -> if (mActiveBluetoothDevice == null) "Searching" else "Idle"
        Phase.CONNECTING -> "Connecting"
        Phase.DISCOVERING -> "Discovering services"
        Phase.SUBSCRIBING -> "Subscribing"
        Phase.STREAMING -> "Connected"
        Phase.ERROR -> "Error"
    }

    override fun isConnected(): Boolean = phase == Phase.STREAMING

    override fun getDeviceAddress(): String = mActiveDeviceAddress ?: ""

    override fun getFirmwareInfo(): String = firmwareInfo

    override fun batteryMillivolts(): Int = batteryMv

    override fun matchesManagedSensorId(sensorId: String?): Boolean {
        if (sensorId.isNullOrBlank()) return false
        return sensorId.equals(SerialNumber, ignoreCase = true)
    }

    override fun getService(): UUID? = null

    private fun isAddressRejected(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        return synchronized(stateLock) { rejectedAddresses.contains(address.trim().lowercase(Locale.ROOT)) }
    }

    private fun rejectAddress(address: String?) {
        if (address.isNullOrBlank()) return
        synchronized(stateLock) {
            if (rejectedAddresses.size >= 16) rejectedAddresses.clear()
            rejectedAddresses.add(address.trim().lowercase(Locale.ROOT))
        }
    }

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        if (isAddressRejected(address)) return false
        val known = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        if (known != null && address != null && address.equals(known, ignoreCase = true)) return true
        return isScgmName(deviceName)
    }

    override fun matchScanResult(result: ScanResult): Boolean {
        if (isAddressRejected(result.device?.address)) return false
        val name = result.device?.name ?: result.scanRecord?.deviceName
        if (!isScgmName(name)) return false
        val code = readAdvertisedDeviceCode(result) ?: return false
        if (!deviceCodeMatches(code)) return false
        advDeviceCode = code
        return true
    }

    private fun deviceCodeMatches(candidate: String): Boolean {
        val expected = expectedDeviceCode()
        if (expected.isEmpty()) return true
        return normalizedDeviceCode(candidate) == normalizedDeviceCode(expected)
    }

    private fun normalizedDeviceCode(value: String): String {
        val trimmed = value.trim()
        if (trimmed.length % 2 == 0 && trimmed.all { it.isDigit() || it.uppercaseChar() in 'A'..'F' }) {
            return trimmed.lowercase(Locale.ROOT)
        }
        return ScgmParser.hex(trimmed.toByteArray(Charsets.ISO_8859_1)).lowercase(Locale.ROOT)
    }

    private fun expectedDeviceCode(): String {
        val stored = Applic.app?.let { ScgmRegistry.getDeviceCode(it) }.orEmpty().trim()
        val code = stored.ifEmpty {
            SerialNumber?.trim()?.takeIf {
                it.startsWith(ScgmConstants.SENSOR_ID_PREFIX, ignoreCase = true)
            }?.substring(ScgmConstants.SENSOR_ID_PREFIX.length).orEmpty()
        }
        return code.lowercase(Locale.ROOT)
    }

    private fun isScgmName(name: String?): Boolean =
        name?.trim()?.startsWith(ScgmConstants.SCAN_NAME_PREFIX, ignoreCase = true) ?: false

    private fun readAdvertisedDeviceCode(result: ScanResult): String? {
        val data = result.scanRecord?.manufacturerSpecificData ?: return null
        for (index in 0 until data.size()) {
            val bytes = data.valueAt(index) ?: continue
            if (bytes.isNotEmpty()) return ScgmParser.hex(bytes).lowercase(Locale.ROOT)
        }
        return null
    }

    private fun scheduleRetry() {
        nextConnectAllowedAtMs = System.currentTimeMillis() + CONNECT_BACKOFF_MS
        silentConnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, CONNECT_BACKOFF_MS + 500L)
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop) return false
        if (System.currentTimeMillis() < nextConnectAllowedAtMs) return true
        if (phase != Phase.IDLE && phase != Phase.ERROR) {
            if (mBluetoothGatt != null || connectScheduled) return true
        }
        phase = Phase.CONNECTING
        connectScheduled = true
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        val scheduled = super.connectDevice(delayMillis)
        if (!scheduled) {
            connectScheduled = false
            phase = Phase.IDLE
            scanWaitDeadlineMs = System.currentTimeMillis() + SCAN_WAIT_TIMEOUT_MS
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_WAIT_TIMEOUT_MS)
        }
        return scheduled
    }

    protected override fun connectionAttemptTimeoutMillis(): Long = CONNECT_TIMEOUT_MS

    protected override fun onConnectionAttemptTimeout() {
        silentConnectAttempts++
        connectScheduled = false
        if (silentConnectAttempts >= MAX_SILENT_CONNECT_ATTEMPTS) {
            phase = Phase.ERROR
            mActiveBluetoothDevice = null
            mActiveDeviceAddress = null
            Applic.app?.let { ScgmRegistry.setLastBtAddress(it, "") }
            scheduleRetry()
        } else {
            phase = Phase.CONNECTING
        }
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        noteFirstGattCallback("onConnectionStateChange", gatt)
        if (!acceptConnectionAttemptCallback(gatt, newState)) {
            if (gatt === mBluetoothGatt) {
                runCatching { closeGattTransport() }
            } else {
                if (newState == BluetoothProfile.STATE_CONNECTED) runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            return
        }
        super.onConnectionStateChange(gatt, status, newState)
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                gatt.device?.address?.let { address ->
                    mActiveDeviceAddress = address
                    Applic.app?.let { ScgmRegistry.setLastBtAddress(it, address) }
                }
                connectTime = System.currentTimeMillis()
                silentConnectAttempts = 0
                nextConnectAllowedAtMs = 0L
                connectScheduled = false
                mainHandler.removeCallbacks(scanTimeoutRunnable)
                deviceVerified = false
                phase = Phase.DISCOVERING
                armSetupTimeout()
                runCatching { gatt.requestMtu(ScgmConstants.REQUESTED_MTU) }
                mainHandler.postDelayed({
                    if (!stop && phase == Phase.DISCOVERING && mBluetoothGatt === gatt) {
                        if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                            resetFailedSession()
                        }
                    }
                }, DISCOVERY_DELAY_MS)
                UiRefreshBus.requestStatusRefresh()
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                clearSetupTimeout()
                clearWriteTimeout()
                clearHistoryState()
                mainHandler.removeCallbacks(livePollRunnable)
                synchronized(rxLock) { rxBuffer.reset() }
                synchronized(stateLock) {
                    txQueue.clear()
                    pendingRetryFrame = null
                    inFlightFrame = null
                    txInFlight = false
                    writeRetries = 0
                }
                writeCharacteristic = null
                notifyCharacteristic = null
                connectScheduled = false
                mainHandler.removeCallbacks(scanTimeoutRunnable)
                deviceVerified = false
                phase = Phase.IDLE
                runCatching { closeGattTransport() }
                if (mBluetoothGatt === gatt) mBluetoothGatt = null
                if (!stop) scheduleRetry()
                UiRefreshBus.requestStatusRefresh()
            }
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (stop || mBluetoothGatt !== gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            resetFailedSession()
            return
        }
        var write: BluetoothGattCharacteristic? = null
        var notify: BluetoothGattCharacteristic? = null
        for (service in gatt.services) {
            for (characteristic in service.characteristics) {
                val props = characteristic.properties
                if (write == null && props and (
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                    ) != 0
                ) {
                    write = characteristic
                }
                if (notify == null && props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                    notify = characteristic
                }
            }
        }
        if (notify == null) {
            notify = gatt.getService(FALLBACK_SERVICE)?.getCharacteristic(FALLBACK_NOTIFY)
        }
        if (write == null || notify == null) {
            Log.w(TAG, "Required SCGM characteristics not found (write=$write notify=$notify)")
            val address = mActiveBluetoothDevice?.address ?: mActiveDeviceAddress
            rejectAddress(address)
            mActiveBluetoothDevice = null
            mActiveDeviceAddress = null
            if (!address.isNullOrBlank()) {
                Applic.app?.let { context ->
                    if (ScgmRegistry.getLastBtAddress(context).equals(address, ignoreCase = true)) {
                        ScgmRegistry.setLastBtAddress(context, "")
                    }
                }
            }
            resetFailedSession()
            return
        }
        writeCharacteristic = write
        notifyCharacteristic = notify
        if (write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            write.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            write.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        phase = Phase.SUBSCRIBING
        armSetupTimeout()
        if (!enableNotification(gatt, notify)) {
            resetFailedSession()
        }
    }

    override fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int,
    ) {
        if (stop || mBluetoothGatt !== gatt) return
        if (descriptor.uuid != CCCD) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            resetFailedSession()
            return
        }
        if (notifyCharacteristic == null || descriptor.characteristic?.uuid != notifyCharacteristic?.uuid) return
        clearSetupTimeout()
        phase = Phase.STREAMING
        UiRefreshBus.requestStatusRefresh()
        enqueue(ScgmParser.activation())
        enqueue(ScgmParser.terminalInfo())
        enqueue(ScgmParser.currentResult())
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.postDelayed(livePollRunnable, 60_000L)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        mainHandler.postDelayed(nativeWindowFallbackRunnable, 10_000L)
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (stop || mBluetoothGatt !== gatt) return
        clearWriteTimeout()
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "SCGM write failed status=$status")
            val frame = synchronized(stateLock) { inFlightFrame }
            if (frame != null) onWriteFailed(gatt, frame)
            return
        }
        mainHandler.post {
            if (stop || mBluetoothGatt !== gatt) return@post
            synchronized(stateLock) {
                txInFlight = false
                inFlightFrame = null
                writeRetries = 0
                pumpLocked()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        if (stop || mBluetoothGatt !== gatt) return
        val data = characteristic.value ?: return
        onNotification(data)
    }

    private fun onNotification(data: ByteArray) {
        val frames = synchronized(rxLock) {
            rxBuffer.write(data)
            val out = ArrayList<ByteArray>()
            while (true) {
                val buffer = rxBuffer.toByteArray()
                if (buffer.isEmpty()) break
                if (buffer.size < 2) {
                    // Wait for the rest of a possible preamble split across notifications.
                    if (u8(buffer[0]) == ScgmConstants.PREAMBLE_0) break
                    dropRxBytesLocked(buffer, 1)
                    continue
                }
                if (u8(buffer[0]) != ScgmConstants.PREAMBLE_0 ||
                    u8(buffer[1]) != ScgmConstants.PREAMBLE_1
                ) {
                    dropRxBytesLocked(buffer, 1)
                    continue
                }
                if (buffer.size < 4) break
                val payloadLength = u8(buffer[3])
                val total = 4 + payloadLength
                if (buffer.size < total) break
                out.add(buffer.copyOfRange(0, total))
                dropRxBytesLocked(buffer, total)
            }
            if (rxBuffer.size() > 4096) rxBuffer.reset()
            out
        }
        for (frame in frames) handleFrame(frame)
    }

    private fun dropRxBytesLocked(buffer: ByteArray, count: Int) {
        rxBuffer.reset()
        if (buffer.size > count) rxBuffer.write(buffer, count, buffer.size - count)
    }

    private fun u8(value: Byte): Int = value.toInt() and 0xFF

    private fun enqueue(frame: ByteArray) {
        val chunks = ArrayList<ByteArray>()
        var offset = 0
        while (offset < frame.size) {
            val end = minOf(offset + ScgmConstants.WRITE_CHUNK_SIZE, frame.size)
            chunks += frame.copyOfRange(offset, end)
            offset = end
        }
        synchronized(stateLock) {
            txQueue.addAll(chunks)
        }
        mainHandler.post {
            if (stop) return@post
            synchronized(stateLock) { pumpLocked() }
        }
    }

    private fun pumpLocked() {
        if (txInFlight) return
        val gatt = mBluetoothGatt ?: return
        val characteristic = writeCharacteristic ?: return
        val frame = pendingRetryFrame ?: txQueue.removeFirstOrNull() ?: return
        pendingRetryFrame = null
        txInFlight = true
        inFlightFrame = frame
        characteristic.value = frame
        if (!runCatching { gatt.writeCharacteristic(characteristic) }.getOrDefault(false)) {
            Log.w(TAG, "writeCharacteristic returned false")
            onWriteFailed(gatt, frame)
        } else {
            armWriteTimeout()
        }
    }

    private fun onWriteFailed(gatt: BluetoothGatt, frame: ByteArray) {
        val exhausted = synchronized(stateLock) {
            inFlightFrame = null
            txInFlight = false
            if (writeRetries < MAX_WRITE_RETRIES) {
                writeRetries++
                pendingRetryFrame = frame
                false
            } else {
                true
            }
        }
        if (exhausted) {
            resetFailedSession()
            return
        }
        val delay = WRITE_RETRY_DELAY_MS * writeRetries
        mainHandler.postDelayed({
            if (stop || mBluetoothGatt !== gatt) return@postDelayed
            synchronized(stateLock) { pumpLocked() }
        }, delay)
    }

    private fun resetFailedSession() {
        clearSetupTimeout()
        clearWriteTimeout()
        mainHandler.removeCallbacks(historyReplyTimeoutRunnable)
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            pendingRetryFrame = null
            inFlightFrame = null
            txInFlight = false
            writeRetries = 0
        }
        isReadingHistory = false
        historyExpectedStart = 0
        historyEndIndex = 0
        historyPageRetries = 0
        phase = Phase.ERROR
        runCatching { closeGattTransport() }
        scheduleRetry()
        UiRefreshBus.requestStatusRefresh()
    }

    private fun handleFrame(data: ByteArray) {
        val command = ScgmParser.command(data)
        if (command != ScgmConstants.CMD_TERMINAL_INFO && !deviceVerified) return
        when (command) {
            ScgmConstants.CMD_HEARTBEAT -> ScgmParser.parseHeartbeat(data)
            ScgmConstants.CMD_CURRENT_RESULT -> handleRealtime(data)
            ScgmConstants.CMD_QUERY_HISTORY -> handleHistoryInquiry(data)
            ScgmConstants.CMD_HISTORY_PAGE -> handleHistoryPage(data)
            ScgmConstants.CMD_TERMINAL_INFO -> handleTerminalInfo(data)
            else -> Unit
        }
    }

    private fun handleTerminalInfo(data: ByteArray) {
        val info = ScgmParser.parseTerminalInfo(data) ?: return
        val context = Applic.app
        if (!deviceCodeMatches(info.deviceCode)) {
            Log.w(TAG, "SCGM terminal info device code mismatch; rejecting sensor")
            val rejected = mActiveBluetoothDevice?.address ?: mActiveDeviceAddress
            rejectAddress(rejected)
            mActiveBluetoothDevice = null
            mActiveDeviceAddress = null
            if (!rejected.isNullOrBlank()) {
                if (context != null && ScgmRegistry.getLastBtAddress(context).equals(rejected, ignoreCase = true)) {
                    ScgmRegistry.setLastBtAddress(context, "")
                }
            }
            deviceVerified = false
            resetFailedSession()
            return
        }
        deviceVerified = true
        val now = System.currentTimeMillis()
        if (bootAtSeconds == 0L) {
            bootAtSeconds = ScgmParser.bootAtSeconds(now, info.packageCount)
            if (context != null) ScgmRegistry.setBootAtSeconds(context, bootAtSeconds)
        }
        firmwareInfo = listOf(info.firmware, "runtime=${info.runTimeMinutes}", "packages=${info.packageCount}")
            .filter { it.isNotBlank() }.joinToString(" ")
        if (context != null) ScgmRegistry.setFirmware(context, firmwareInfo)
    }

    private fun handleRealtime(data: ByteArray) {
        val now = System.currentTimeMillis()
        val sample = ScgmParser.parseRealtime(data, now) ?: return
        lastRealtimeAtMs = now
        batteryMv = sample.batteryMv
        val context = Applic.app
        if (sample.index < lastPid) {
            enqueue(ScgmParser.queryHistory())
            return
        }
        if (lastPid > 0 && sample.index == lastPid) {
            Log.d(TAG, "Ignoring repeated SCGM index ${sample.index}")
            return
        }
        if (lastPid > 0 && sample.index > lastPid + 1) {
            nextBrokePosition = lastPid + 1
            if (context != null) ScgmRegistry.setNextBrokePosition(context, nextBrokePosition)
            enqueue(ScgmParser.queryHistory())
        } else if (lastPid == 0) {
            nextBrokePosition = 1
            if (context != null) ScgmRegistry.setNextBrokePosition(context, nextBrokePosition)
            enqueue(ScgmParser.queryHistory())
        }
        lastPid = sample.index
        lastTimeMs = now
        liveAnchorPid = sample.index
        liveAnchorTimeMs = now
        if (context != null) {
            ScgmRegistry.setLastPid(context, lastPid)
            ScgmRegistry.setLastTimeMs(context, lastTimeMs)
        }
        publishLive(sample.adc, now)
    }

    private fun handleHistoryInquiry(data: ByteArray) {
        val inquiry = ScgmParser.parseHistoryInquiry(data) ?: return
        if (isReadingHistory) return
        val requested = when {
            nextBrokePosition > 0 -> nextBrokePosition
            lastPid > 0 -> lastPid + 1
            else -> 1
        }
        val oldestRetained = (inquiry.latestIndex - inquiry.dataCount + 1).coerceAtLeast(1)
        val start = maxOf(requested, oldestRetained)
        if (start > inquiry.latestIndex) {
            markHistoryNativeWindowReady()
            return
        }
        val gapCount = inquiry.latestIndex - start + 1
        val shouldRead = ScgmParser.shouldRead(inquiry.dataCount, nextBrokePosition, inquiry.latestIndex)
        val remainingCount = if (shouldRead > 0) shouldRead else minOf(gapCount, inquiry.dataCount.coerceAtLeast(1))
        isReadingHistory = true
        historyExpectedStart = start
        historyEndIndex = start + remainingCount - 1
        historyPageRetries = 0
        requestHistoryPage()
    }

    private fun requestHistoryPage() {
        if (!isReadingHistory) return
        val start = historyExpectedStart
        if (start > historyEndIndex) {
            clearHistoryState()
            return
        }
        val count = minOf(ScgmConstants.HISTORY_PAGE_SIZE, historyEndIndex - start + 1)
        mainHandler.removeCallbacks(historyReplyTimeoutRunnable)
        mainHandler.postDelayed(historyReplyTimeoutRunnable, HISTORY_REPLY_TIMEOUT_MS)
        enqueue(ScgmParser.historyPage(start, count))
    }

    private fun handleHistoryPage(data: ByteArray) {
        val page = ScgmParser.parseHistoryPage(data) ?: return
        if (!isReadingHistory) return
        if (page.startIndex != historyExpectedStart) {
            if (historyPageRetries >= MAX_HISTORY_PAGE_RETRIES) {
                Log.w(TAG, "History page $historyExpectedStart missing after $historyPageRetries retries")
                resetFailedSession()
                return
            }
            historyPageRetries++
            Log.w(TAG, "History page ${page.startIndex} instead of $historyExpectedStart — re-requesting (attempt $historyPageRetries)")
            requestHistoryPage()
            return
        }
        mainHandler.removeCallbacks(historyReplyTimeoutRunnable)
        historyPageRetries = 0
        val now = System.currentTimeMillis()
        val referenceTime = liveAnchorTimeMs.takeIf { it > 0L }
            ?: lastTimeMs.takeIf { it > 0L } ?: now
        val referencePid = liveAnchorPid.takeIf { it > 0 }
            ?: lastPid.takeIf { it > 0 }
            ?: ScgmParser.lastPidFromBoot(now, bootAtSeconds)
        val samples = page.adc.mapIndexed { position, adc ->
            val index = page.startIndex + position
            ScgmParser.historyTimeMs(index, referencePid, referenceTime, useAtMs) to adc
        }
        when (storeBatch(samples)) {
            BatchStore.FAILED -> {
                Log.w(TAG, "History page ${page.startIndex}+${page.count} was not accepted for storage")
                resetFailedSession()
                return
            }
            BatchStore.INACTIVE -> {
                clearHistoryState()
                return
            }
            BatchStore.STORED -> markHistoryNativeWindowReady()
            BatchStore.EMPTY -> Unit
        }
        val nextPosition = page.startIndex + page.count
        if (nextPosition >= nextBrokePosition) {
            nextBrokePosition = nextPosition
            Applic.app?.let { ScgmRegistry.setNextBrokePosition(it, nextBrokePosition) }
        }
        historyExpectedStart = nextPosition
        if (historyExpectedStart > historyEndIndex) {
            markHistoryNativeWindowReady()
            clearHistoryState()
        } else {
            requestHistoryPage()
        }
    }

    private fun publishLive(adc: Int, now: Long) {
        if (!deviceVerified) return
        val mmol = ScgmParser.glucoseMmol(adc, calibration)
        if (mmol <= 0.0) return
        val mgdl = (mmol * ScgmConstants.MGDL_PER_MMOL).toFloat()
        if (mgdl !in 1f..600f) return
        val reading = VirtualGlucoseSensorBridge.Reading(now, mgdl)
        synchronized(readingLock) {
            if (stop) return
            val sensorId = SerialNumber ?: return
            latestNativeReading = reading
            markLocalReadingAccepted(now)
            HistorySyncAccess.storeCurrentReadingAsync(now, mgdl, 0f, 0f, sensorId)
            if (!historyNativeWindowPending) {
                VirtualGlucoseSensorBridge.mirrorToNative(
                    sensorId,
                    listOf(reading),
                    "SCGM",
                    ManagedSensorUiFamily.SCGM,
                )
            }
            SuperGattCallback.processExternalCurrentReading(
                sensorId,
                LiveReadingLanes.stock(ScgmParser.displayValue(mmol, Applic.unit), Float.NaN),
                0f,
                now,
                ScgmConstants.SENSOR_GEN,
            )
        }
        UiRefreshBus.requestDataRefresh()
    }

    private enum class BatchStore { STORED, EMPTY, INACTIVE, FAILED }

    private fun storeBatch(samples: List<Pair<Long, Int>>): BatchStore {
        if (!deviceVerified) return BatchStore.INACTIVE
        val sensorId = SerialNumber ?: return BatchStore.FAILED
        val decoded = samples.mapNotNull { (timestamp, adc) ->
            val mmol = ScgmParser.glucoseMmol(adc, calibration)
            if (mmol <= 0.0) null else timestamp to (mmol * ScgmConstants.MGDL_PER_MMOL).toFloat()
        }
        if (decoded.isEmpty()) return BatchStore.EMPTY
        synchronized(readingLock) {
            if (stop) return BatchStore.INACTIVE
            val timestamps = LongArray(decoded.size) { decoded[it].first }
            val values = FloatArray(decoded.size) { decoded[it].second }
            if (!HistorySyncAccess.storeSensorHistoryBatchAsync(
                    sensorId,
                    timestamps,
                    values,
                    FloatArray(decoded.size),
                )
            ) {
                return BatchStore.FAILED
            }
            val mirrored = VirtualGlucoseSensorBridge.mirrorToNativeCounted(
                sensorId,
                decoded.map { VirtualGlucoseSensorBridge.Reading(it.first, it.second) },
                "SCGM history",
                ManagedSensorUiFamily.SCGM,
            )
            if (!mirrored.complete) {
                Log.w(TAG, "Native mirror accepted ${mirrored.stored}/${mirrored.writable} SCGM history points")
                return BatchStore.FAILED
            }
        }
        UiRefreshBus.requestDataRefresh()
        return BatchStore.STORED
    }

    override fun requestHistoryBackfill(): Boolean {
        if (phase != Phase.STREAMING || !deviceVerified) return false
        enqueue(ScgmParser.queryHistory())
        return true
    }

    override fun softDisconnect() {
        setPause(true)
        phase = Phase.IDLE
        connectScheduled = false
        nextConnectAllowedAtMs = 0L
        silentConnectAttempts = 0
        deviceVerified = false
        clearHistoryState()
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            pendingRetryFrame = null
            inFlightFrame = null
            txInFlight = false
            writeRetries = 0
        }
        runCatching { closeGattTransport() }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun softReconnect() {
        setPause(false)
        phase = Phase.IDLE
        connectScheduled = false
        nextConnectAllowedAtMs = 0L
        silentConnectAttempts = 0
        deviceVerified = false
        clearHistoryState()
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            pendingRetryFrame = null
            inFlightFrame = null
            txInFlight = false
            writeRetries = 0
            rejectedAddresses.clear()
        }
        runCatching { closeGattTransport() }
        mainHandler.postDelayed({ if (!stop) connectDevice(0L) }, 250L)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        stop = true
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(stateLock) {
            txQueue.clear()
            pendingRetryFrame = null
            inFlightFrame = null
            txInFlight = false
            writeRetries = 0
        }
        deviceVerified = false
        clearHistoryState()
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        synchronized(rxLock) { rxBuffer.reset() }
        runCatching { closeGattTransport() }
        if (wipeData) Applic.app?.let { ScgmRegistry.clear(it) }
    }

    override fun onBluetoothAdapterUnavailable() {
        phase = Phase.IDLE
        connectScheduled = false
        nextConnectAllowedAtMs = 0L
        silentConnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        clearSetupTimeout()
        clearWriteTimeout()
        synchronized(stateLock) {
            txQueue.clear()
            pendingRetryFrame = null
            inFlightFrame = null
            txInFlight = false
            writeRetries = 0
        }
        deviceVerified = false
        clearHistoryState()
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        synchronized(rxLock) { rxBuffer.reset() }
        runCatching { closeGattTransport() }
    }
}
