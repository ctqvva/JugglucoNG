package tk.glucodata.drivers.bioe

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
class BioeBleManager(
    sensorId: String,
    dataptr: Long,
) : SuperGattCallback(sensorId, dataptr, BioeConstants.SENSOR_GEN), BioeDriver {

    companion object {
        private const val TAG = "BioeBLE"
        private val CCCD = UUID.fromString(BioeConstants.CCCD_UUID)
        private val FALLBACK_SERVICE = UUID.fromString(BioeConstants.FALLBACK_SERVICE_UUID)
        private val FALLBACK_NOTIFY = UUID.fromString(BioeConstants.FALLBACK_NOTIFY_UUID)
        private const val DISCOVERY_DELAY_MS = 250L
        private const val MAX_FLASH_GAP_RETRIES = 2
        private const val FLASH_REPLY_TIMEOUT_MS = 8_000L
        private const val CONNECT_ATTEMPT_TIMEOUT_MS = 30_000L
        private const val CONNECT_RETRY_DELAY_MS = 60_000L
        private const val SCAN_WAIT_TIMEOUT_MS = 30_000L
        private const val WRITE_RETRY_DELAY_MS = 150L
        private const val MAX_WRITE_RETRIES = 2
        private const val MAX_REJECTED_ADDRESSES = 16
        private const val SETUP_TIMEOUT_MS = 30_000L
        private const val WRITE_TIMEOUT_MS = 5_000L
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

    @Volatile private var calibration: BioeCalibration = BioeCalibration(
        BioeConstants.DEFAULT_K,
        BioeConstants.DEFAULT_B,
    )
    @Volatile private var useAtMs = 0L
    @Volatile private var latestFlashIndex = 0
    @Volatile private var flashNextOffset = -1
    @Volatile private var flashInquiryCount = 0
    @Volatile private var flashGapRetries = 0
    @Volatile private var localNextPackage = -1
    @Volatile private var localPackageCount = 0
    @Volatile private var localGapRetries = 0
    @Volatile private var lastLiveAtMs = 0L
    @Volatile private var lastLiveFrameAtMs = 0L
    @Volatile private var lastLiveMgdl = 0f
    @Volatile private var lastLiveAdc = -1
    @Volatile private var latestNativeReading: VirtualGlucoseSensorBridge.Reading? = null
    @Volatile private var historyNativeWindowPending = true
    @Volatile private var totalLocalCount = 0
    @Volatile private var firmwareInfo = ""
    @Volatile private var connectScheduled = false
    @Volatile private var nextConnectAtMs = 0L
    @Volatile private var scanWaitDeadlineMs = 0L
    @Volatile private var deviceVerified = false
    @Volatile private var candidateDeviceName: String? = null
    @Volatile private var flashBackfillEndIndex = 0
    @Volatile private var flashBackfillAnchorMs = 0L
    @Volatile private var localBackfillAnchorMs = 0L
    private var inFlightFrame: ByteArray? = null
    private var writeRetries = 0
    private val rejectedAddresses = HashSet<String>()

    private val stateLock = Any()
    private val readingLock = Any()
    private val rxLock = Any()
    private val rxBuffer = ByteArrayOutputStream()

    private val reconnectRunnable = Runnable {
        nextConnectAtMs = 0L
        if (!stop && mBluetoothGatt == null) connectDevice(0L)
    }

    private val scanTimeoutRunnable = Runnable {
        if (stop || mBluetoothGatt != null || connectScheduled) return@Runnable
        if (phase == Phase.IDLE && System.currentTimeMillis() >= scanWaitDeadlineMs) {
            phase = Phase.ERROR
            nextConnectAtMs = System.currentTimeMillis() + CONNECT_RETRY_DELAY_MS
            mainHandler.removeCallbacks(reconnectRunnable)
            mainHandler.postDelayed(reconnectRunnable, CONNECT_RETRY_DELAY_MS + 500L)
            UiRefreshBus.requestStatusRefresh()
        }
    }

    private val setupTimeoutRunnable = Runnable {
        if (stop) return@Runnable
        if (phase == Phase.DISCOVERING || phase == Phase.SUBSCRIBING) {
            Log.w(TAG, "Setup stalled in $phase")
            mBluetoothGatt?.let { failConnection(it) }
        }
    }

    private val writeTimeoutRunnable = Runnable {
        if (stop) return@Runnable
        val gatt = mBluetoothGatt ?: return@Runnable
        synchronized(stateLock) {
            if (!txInFlight || inFlightFrame == null) return@Runnable
        }
        // A late callback for this write must not release a newer one: retire the
        // whole connection instead of retrying on top of an unconfirmed write.
        Log.w(TAG, "No write callback; resetting the link")
        failConnection(gatt)
    }

    private val flashReplyTimeoutRunnable = Runnable {
        if (stop || flashNextOffset < 0) return@Runnable
        if (synchronized(rxLock) { rxBuffer.size() > 0 }) {
            Log.w(TAG, "Incomplete flash reply before timeout — resetting the link")
            mBluetoothGatt?.let { failConnection(it) }
            return@Runnable
        }
        if (flashGapRetries >= MAX_FLASH_GAP_RETRIES) {
            Log.w(TAG, "Flash page $flashNextOffset did not arrive after $flashGapRetries retries")
            mBluetoothGatt?.let { failConnection(it) }
            return@Runnable
        }
        flashGapRetries++
        Log.w(TAG, "Flash page $flashNextOffset timed out — re-requesting (attempt $flashGapRetries)")
        requestFlashPage()
    }

    private val localReplyTimeoutRunnable = Runnable {
        if (stop || localNextPackage < 0) return@Runnable
        if (synchronized(rxLock) { rxBuffer.size() > 0 }) {
            Log.w(TAG, "Incomplete local reply before timeout — resetting the link")
            mBluetoothGatt?.let { failConnection(it) }
            return@Runnable
        }
        if (localGapRetries >= MAX_FLASH_GAP_RETRIES) {
            Log.w(TAG, "Local package $localNextPackage did not arrive after $localGapRetries retries")
            mBluetoothGatt?.let { failConnection(it) }
            return@Runnable
        }
        localGapRetries++
        Log.w(TAG, "Local package $localNextPackage timed out — re-requesting (attempt $localGapRetries)")
        requestLocalPage()
    }

    private val livePollRunnable = object : Runnable {
        override fun run() {
            if (stop) return
            if (phase == Phase.STREAMING) {
                val now = System.currentTimeMillis()
                val lastLive = lastLiveFrameAtMs.takeIf { it > 0L } ?: connectTime
                if (now - lastLive > 90_000L) {
                    Log.i(TAG, "Polling GET_DATA (no live frame for ${(now - lastLive) / 1000}s)")
                    enqueue(BioeParser.getRealtime())
                }
            }
            mainHandler.postDelayed(this, 60_000L)
        }
    }

    private val nativeWindowFallbackRunnable: Runnable = object : Runnable {
        override fun run() {
            if (stop || !historyNativeWindowPending) return
            if (flashNextOffset >= 0 || localNextPackage >= 0) {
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
            "BioE",
            ManagedSensorUiFamily.BIOE,
        )
    }

    private fun markHistoryNativeWindowReady() {
        if (!historyNativeWindowPending) return
        historyNativeWindowPending = false
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        mirrorLatestReadingToNative()
    }

    private fun armFlashReplyTimeout() {
        mainHandler.removeCallbacks(flashReplyTimeoutRunnable)
        mainHandler.postDelayed(flashReplyTimeoutRunnable, FLASH_REPLY_TIMEOUT_MS)
    }

    private fun clearFlashReplyTimeout() {
        mainHandler.removeCallbacks(flashReplyTimeoutRunnable)
    }

    private fun armLocalReplyTimeout() {
        mainHandler.removeCallbacks(localReplyTimeoutRunnable)
        mainHandler.postDelayed(localReplyTimeoutRunnable, FLASH_REPLY_TIMEOUT_MS)
    }

    private fun clearLocalReplyTimeout() {
        mainHandler.removeCallbacks(localReplyTimeoutRunnable)
    }

    private fun clearReplyState() {
        clearFlashReplyTimeout()
        clearLocalReplyTimeout()
        flashNextOffset = -1
        flashGapRetries = 0
        flashInquiryCount = 0
        localNextPackage = -1
        localPackageCount = 0
        localGapRetries = 0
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
        calibration = BioeRegistry.getCalibration(context)
        useAtMs = BioeRegistry.getUseAtMs(context)
        if (BioeRegistry.getDeviceCode(context).isNotBlank()) {
            latestFlashIndex = BioeRegistry.getLastFlashIndex(context)
        }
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

    override fun matchesManagedSensorId(sensorId: String?): Boolean {
        if (sensorId.isNullOrBlank()) return false
        return sensorId.equals(SerialNumber, ignoreCase = true)
    }

    override fun getService(): UUID? = null

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        if (isAddressRejected(address)) return false
        val known = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        if (known != null && address != null && address.equals(known, ignoreCase = true)) {
            if (!deviceName.isNullOrBlank()) candidateDeviceName = deviceName
            return true
        }
        val matched = matchesBioeName(deviceName)
        if (matched && !deviceName.isNullOrBlank()) candidateDeviceName = deviceName
        return matched
    }

    override fun matchScanResult(result: ScanResult): Boolean {
        val address = result.device?.address
        if (isAddressRejected(address)) return false
        val name = result.device?.name ?: result.scanRecord?.deviceName
        val matched = matchesBioeName(name)
        if (matched && !name.isNullOrBlank()) candidateDeviceName = name
        return matched
    }

    private fun matchesBioeName(name: String?): Boolean {
        val trimmed = name?.trim() ?: return false
        if (trimmed.startsWith(BioeConstants.ZIKI_NAME_PREFIX, ignoreCase = true)) return false
        return trimmed.startsWith(BioeConstants.SCAN_NAME_PREFIX, ignoreCase = true)
    }

    private fun isAddressRejected(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        val key = address.trim().uppercase()
        return synchronized(stateLock) { rejectedAddresses.contains(key) }
    }

    private fun rejectAddress(address: String?) {
        if (address.isNullOrBlank()) return
        val key = address.trim().uppercase()
        synchronized(stateLock) {
            if (rejectedAddresses.size >= MAX_REJECTED_ADDRESSES) rejectedAddresses.clear()
            rejectedAddresses.add(key)
        }
    }

    private fun expectedDeviceCode(): String {
        val stored = Applic.app?.let { BioeRegistry.getDeviceCode(it) }?.trim()?.uppercase().orEmpty()
        val fromId = SerialNumber?.trim()?.uppercase()?.removePrefix(BioeConstants.SENSOR_ID_PREFIX).orEmpty()
        return stored.ifBlank { fromId }.removePrefix(BioeConstants.SCAN_NAME_PREFIX)
    }

    private fun deviceCodeMatches(name: String?): Boolean {
        val expected = expectedDeviceCode()
        if (expected.isBlank()) return true
        val actual = name?.trim()?.uppercase()?.removePrefix(BioeConstants.SCAN_NAME_PREFIX).orEmpty()
        return actual.equals(expected, ignoreCase = true)
    }

    private fun isPersistedAddress(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        val persisted = Applic.app?.let { BioeRegistry.getLastBtAddress(it) }?.trim() ?: return false
        return persisted.equals(address, ignoreCase = true)
    }

    private fun verifyConnectedDevice(gatt: BluetoothGatt): Boolean {
        val address = gatt.device?.address
        if (isAddressRejected(address)) return false
        val name = gatt.device?.name?.takeIf { it.isNotBlank() } ?: candidateDeviceName
        if (deviceCodeMatches(name) || (name.isNullOrBlank() && isPersistedAddress(address))) {
            deviceVerified = true
            return true
        }
        rejectAddress(address)
        Log.w(TAG, "BIOE device rejected: unexpected device code")
        deviceVerified = false
        return false
    }

    protected override fun connectionAttemptTimeoutMillis(): Long = CONNECT_ATTEMPT_TIMEOUT_MS

    protected override fun onConnectionAttemptTimeout() {
        connectScheduled = false
        deviceVerified = false
        phase = Phase.ERROR
        nextConnectAtMs = System.currentTimeMillis() + CONNECT_RETRY_DELAY_MS
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, CONNECT_RETRY_DELAY_MS + 500L)
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop) return false
        if (System.currentTimeMillis() < nextConnectAtMs) return true
        if (phase != Phase.IDLE && phase != Phase.ERROR) {
            if (mBluetoothGatt != null || connectScheduled) return true
        }
        phase = Phase.CONNECTING
        connectScheduled = true
        deviceVerified = false
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        val scheduled = super.connectDevice(delayMillis)
        if (!scheduled) {
            connectScheduled = false
            phase = Phase.IDLE
            scanWaitDeadlineMs = System.currentTimeMillis() + SCAN_WAIT_TIMEOUT_MS
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_WAIT_TIMEOUT_MS)
        }
        return scheduled
    }

    private fun failConnection(gatt: BluetoothGatt, retry: Boolean = true) {
        phase = Phase.ERROR
        connectScheduled = false
        deviceVerified = false
        clearSetupTimeout()
        clearWriteTimeout()
        clearReplyState()
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        synchronized(rxLock) { rxBuffer.reset() }
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        synchronized(stateLock) {
            txQueue.clear()
            txInFlight = false
            inFlightFrame = null
            writeRetries = 0
        }
        writeCharacteristic = null
        notifyCharacteristic = null
        if (retry) {
            nextConnectAtMs = System.currentTimeMillis() + CONNECT_RETRY_DELAY_MS
            mainHandler.removeCallbacks(reconnectRunnable)
            mainHandler.postDelayed(reconnectRunnable, CONNECT_RETRY_DELAY_MS + 500L)
        } else {
            val address = gatt.device?.address
            rejectAddress(address)
            mActiveBluetoothDevice = null
            mActiveDeviceAddress = null
            if (!address.isNullOrBlank()) {
                Applic.app?.let { context ->
                    if (BioeRegistry.getLastBtAddress(context).equals(address, ignoreCase = true)) {
                        BioeRegistry.setLastBtAddress(context, "")
                    }
                }
            }
            nextConnectAtMs = System.currentTimeMillis() + CONNECT_RETRY_DELAY_MS
            mainHandler.removeCallbacks(reconnectRunnable)
            mainHandler.postDelayed(reconnectRunnable, CONNECT_RETRY_DELAY_MS + 500L)
        }
        if (mBluetoothGatt === gatt) {
            closeGattTransport()
        } else {
            runCatching {
                gatt.disconnect()
                gatt.close()
            }
        }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        noteFirstGattCallback("onConnectionStateChange", gatt)
        if (!acceptConnectionAttemptCallback(gatt, newState)) {
            runCatching {
                gatt.disconnect()
                gatt.close()
            }
            return
        }
        super.onConnectionStateChange(gatt, status, newState)
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                if (!verifyConnectedDevice(gatt)) {
                    failConnection(gatt, retry = false)
                    return
                }
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                gatt.device?.address?.let { address ->
                    mActiveDeviceAddress = address
                    Applic.app?.let { BioeRegistry.setLastBtAddress(it, address) }
                }
                connectTime = System.currentTimeMillis()
                phase = Phase.DISCOVERING
                armSetupTimeout()
                runCatching { gatt.requestMtu(BioeConstants.REQUESTED_MTU) }
                mainHandler.postDelayed({
                    if (!stop && phase == Phase.DISCOVERING && mBluetoothGatt === gatt) {
                        if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                            failConnection(gatt)
                        }
                    }
                }, DISCOVERY_DELAY_MS)
                UiRefreshBus.requestStatusRefresh()
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                clearSetupTimeout()
                clearWriteTimeout()
                clearReplyState()
                mainHandler.removeCallbacks(livePollRunnable)
                mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
                synchronized(rxLock) { rxBuffer.reset() }
                synchronized(stateLock) {
                    txQueue.clear()
                    txInFlight = false
                    inFlightFrame = null
                    writeRetries = 0
                }
                writeCharacteristic = null
                notifyCharacteristic = null
                connectScheduled = false
                deviceVerified = false
                mainHandler.removeCallbacks(scanTimeoutRunnable)
                phase = Phase.IDLE
                runCatching { gatt.close() }
                if (mBluetoothGatt === gatt) mBluetoothGatt = null
                if (!stop) {
                    nextConnectAtMs = System.currentTimeMillis() + CONNECT_RETRY_DELAY_MS
                    mainHandler.removeCallbacks(reconnectRunnable)
                    mainHandler.postDelayed(reconnectRunnable, CONNECT_RETRY_DELAY_MS + 500L)
                }
                UiRefreshBus.requestStatusRefresh()
            }
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (stop || mBluetoothGatt !== gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failConnection(gatt)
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
            Log.w(TAG, "Required BIOE characteristics not found")
            failConnection(gatt, retry = false)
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
            failConnection(gatt)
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
            failConnection(gatt)
            return
        }
        if (notifyCharacteristic == null || descriptor.characteristic?.uuid != notifyCharacteristic?.uuid) {
            failConnection(gatt)
            return
        }
        clearSetupTimeout()
        phase = Phase.STREAMING
        UiRefreshBus.requestStatusRefresh()
        enqueue(BioeParser.getVersion())
        enqueue(BioeParser.getSysPara())
        requestHistoryBackfill()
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
            Log.w(TAG, "BIOE write failed status=$status")
            synchronized(stateLock) {
                val frame = inFlightFrame
                if (frame == null) failConnection(gatt) else retryWriteLocked(gatt, frame)
            }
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
        if (stop || !deviceVerified || mBluetoothGatt !== gatt) return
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
                if (u8(buffer[0]) == BioeConstants.CMD_HEARTBEAT) {
                    dropBytesLocked(buffer, 1)
                    continue
                }
                if (u8(buffer[0]) != BioeConstants.PREAMBLE_0) {
                    dropBytesLocked(buffer, 1)
                    continue
                }
                if (buffer.size < 2) break
                if (u8(buffer[1]) != BioeConstants.PREAMBLE_1) {
                    dropBytesLocked(buffer, 1)
                    continue
                }
                val expected = BioeParser.frameLength(buffer)
                if (expected < 0) break
                if (expected == 0) {
                    dropBytesLocked(buffer, 1)
                    continue
                }
                if (buffer.size < expected) break
                out.add(buffer.copyOfRange(0, expected))
                dropBytesLocked(buffer, expected)
            }
            if (rxBuffer.size() > 8192) rxBuffer.reset()
            out
        }
        for (frame in frames) handleFrame(frame)
    }

    private fun dropBytesLocked(buffer: ByteArray, count: Int) {
        rxBuffer.reset()
        if (buffer.size > count) rxBuffer.write(buffer, count, buffer.size - count)
    }

    private fun u8(value: Byte): Int = value.toInt() and 0xFF

    private fun enqueue(frame: ByteArray) {
        synchronized(stateLock) {
            txQueue.addLast(frame)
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
        val frame = txQueue.removeFirstOrNull() ?: return
        txInFlight = true
        inFlightFrame = frame
        characteristic.value = frame
        if (!runCatching { gatt.writeCharacteristic(characteristic) }.getOrDefault(false)) {
            Log.w(TAG, "writeCharacteristic returned false")
            retryWriteLocked(gatt, frame)
        } else {
            armWriteTimeout()
        }
    }

    private fun retryWriteLocked(gatt: BluetoothGatt, frame: ByteArray) {
        txInFlight = false
        inFlightFrame = null
        writeRetries++
        if (writeRetries > MAX_WRITE_RETRIES) {
            Log.w(TAG, "BIOE write rejected repeatedly; resetting session")
            failConnection(gatt)
            return
        }
        txQueue.addFirst(frame)
        mainHandler.postDelayed({
            if (stop || mBluetoothGatt !== gatt) return@postDelayed
            synchronized(stateLock) { pumpLocked() }
        }, WRITE_RETRY_DELAY_MS)
    }

    private fun handleFrame(data: ByteArray) {
        if (BioeParser.isHeartbeat(data)) return
        when (BioeParser.command(data)) {
            BioeConstants.CMD_GET_DATA -> handleRealtime(data)
            BioeConstants.CMD_INQ_LOCAL_DATA -> handleLocalInquiry(data)
            BioeConstants.CMD_GET_LOCAL_DATA -> handleLocalBatch(data)
            BioeConstants.CMD_INQ_FLASH_DATA -> handleFlashInquiry(data)
            BioeConstants.CMD_GET_FLASH_DATA -> handleFlashBatch(data)
            BioeConstants.CMD_GET_VER -> BioeParser.parseVersion(data)?.let {
                firmwareInfo = "%06X".format(it.hardFirmwareVersion)
            }
            BioeConstants.CMD_GET_SYSPARA -> BioeParser.parseSysPara(data)?.let {
                firmwareInfo = "$firmwareInfo period=${it.samplePeriod} type=${it.dataType} mode=${it.workMode}".trim()
            }
            else -> Unit
        }
    }

    private fun handleRealtime(data: ByteArray) {
        val now = System.currentTimeMillis()
        val sample = BioeParser.parseRealtime(data, now) ?: return
        lastLiveFrameAtMs = now
        publishLive(sample.adc, now)
    }

    private fun handleFlashInquiry(data: ByteArray) {
        val inquiry = BioeParser.parseFlashInquiry(data) ?: return
        val count = inquiry.count
        Applic.app?.let { BioeRegistry.setLastFlashCount(it, count) }
        if (count <= 0) {
            flashNextOffset = -1
            clearFlashReplyTimeout()
            markHistoryNativeWindowReady()
            enqueue(BioeParser.inquireLocalData())
            return
        }
        flashBackfillEndIndex = maxOf(flashBackfillEndIndex, inquiry.latestIndex, count - 1)
        val start = latestFlashIndex.coerceAtLeast(0)
        if (start >= count) {
            flashNextOffset = -1
            markHistoryNativeWindowReady()
            return
        }
        // Pages are consumed strictly in order, one request at a time, so a lost
        // reply keeps the cursor pinned instead of skipping past unseen records.
        flashInquiryCount = count
        flashNextOffset = start
        flashGapRetries = 0
        requestFlashPage()
    }

    private fun requestFlashPage() {
        val offset = flashNextOffset
        if (offset < 0 || offset >= flashInquiryCount) return
        val chunk = minOf(BioeConstants.MAX_FLASH_REQUEST, flashInquiryCount - offset)
        armFlashReplyTimeout()
        enqueue(BioeParser.getFlashData(offset, chunk))
    }

    private fun handleFlashBatch(data: ByteArray) {
        val batch = BioeParser.parseFlashBatch(data) ?: return
        val expected = flashNextOffset
        if (expected >= 0 && batch.index != expected) {
            if (batch.index + batch.count <= expected) return
            if (flashGapRetries >= MAX_FLASH_GAP_RETRIES) {
                Log.w(TAG, "Flash page $expected missing after $flashGapRetries retries")
                clearFlashReplyTimeout()
                mBluetoothGatt?.let { failConnection(it) }
                return
            }
            flashGapRetries++
            Log.w(TAG, "Flash page ${batch.index} instead of $expected — re-requesting (attempt $flashGapRetries)")
            requestFlashPage()
            return
        }
        clearFlashReplyTimeout()
        flashGapRetries = 0
        val context = Applic.app
        val now = System.currentTimeMillis()
        val endIndex = maxOf(flashBackfillEndIndex, batch.index + batch.count - 1)
        val anchorMs = if (flashBackfillAnchorMs > 0L) flashBackfillAnchorMs else now
        val samples = batch.adc.mapIndexedNotNull { position, word ->
            val adc = BioeParser.validHistoryAdc(word) ?: return@mapIndexedNotNull null
            val index = batch.index + position
            BioeParser.flashTimeMs(index, endIndex, anchorMs, useAtMs) to adc
        }
        when (storeBatch(samples)) {
            BatchStore.FAILED -> {
                Log.w(TAG, "Flash page ${batch.index}+${batch.count} was not accepted for storage")
                mBluetoothGatt?.let { failConnection(it) }
                return
            }
            BatchStore.INACTIVE -> {
                flashNextOffset = -1
                return
            }
            BatchStore.STORED -> markHistoryNativeWindowReady()
            BatchStore.EMPTY -> Unit
        }
        val nextIndex = batch.index + batch.count
        flashNextOffset = nextIndex
        if (nextIndex > latestFlashIndex) {
            latestFlashIndex = nextIndex
            if (context != null) BioeRegistry.setLastFlashIndex(context, nextIndex)
        }
        if (flashNextOffset >= flashInquiryCount) {
            flashNextOffset = -1
            markHistoryNativeWindowReady()
        } else {
            requestFlashPage()
        }
    }

    private fun handleLocalInquiry(data: ByteArray) {
        val inquiry = BioeParser.parseLocalDataInquiry(data) ?: return
        totalLocalCount = inquiry.dataCount
        localBackfillAnchorMs = System.currentTimeMillis()
        if (!inquiry.hasPackage || inquiry.packageCount <= 0) {
            localNextPackage = -1
            clearLocalReplyTimeout()
            markHistoryNativeWindowReady()
            return
        }
        localPackageCount = inquiry.packageCount
        localNextPackage = 1
        localGapRetries = 0
        requestLocalPage()
    }

    private fun requestLocalPage() {
        val packageIndex = localNextPackage
        if (packageIndex <= 0 || packageIndex > localPackageCount) return
        armLocalReplyTimeout()
        enqueue(BioeParser.getLocalData(packageIndex))
    }

    private fun handleLocalBatch(data: ByteArray) {
        val batch = BioeParser.parseLocalDataBatch(data) ?: return
        val expected = localNextPackage
        if (expected >= 0 && batch.packageIndex != expected) {
            if (localGapRetries >= MAX_FLASH_GAP_RETRIES) {
                Log.w(TAG, "Local package $expected missing after $localGapRetries retries")
                clearLocalReplyTimeout()
                mBluetoothGatt?.let { failConnection(it) }
                return
            }
            localGapRetries++
            Log.w(TAG, "Local package ${batch.packageIndex} instead of $expected — re-requesting (attempt $localGapRetries)")
            requestLocalPage()
            return
        }
        clearLocalReplyTimeout()
        localGapRetries = 0
        val anchorMs = if (localBackfillAnchorMs > 0L) localBackfillAnchorMs else System.currentTimeMillis()
        val samples = batch.adc.mapIndexedNotNull { position, word ->
            val adc = BioeParser.validHistoryAdc(word) ?: return@mapIndexedNotNull null
            val index = batch.sampleIndex(position)
            BioeParser.sampleTimeMs(index, totalLocalCount, anchorMs, useAtMs) to adc
        }
        when (storeBatch(samples)) {
            BatchStore.FAILED -> {
                Log.w(TAG, "Local package ${batch.packageIndex} was not accepted for storage")
                mBluetoothGatt?.let { failConnection(it) }
                return
            }
            BatchStore.INACTIVE -> {
                localNextPackage = -1
                return
            }
            BatchStore.STORED -> markHistoryNativeWindowReady()
            BatchStore.EMPTY -> Unit
        }
        if (expected >= 0) {
            localNextPackage = batch.packageIndex + 1
            if (localNextPackage > localPackageCount) {
                localNextPackage = -1
                markHistoryNativeWindowReady()
            } else {
                requestLocalPage()
            }
        }
    }

    private fun publishLive(adc: Int, now: Long) {
        val mmol = BioeParser.glucoseMmol(adc, calibration)
        if (mmol <= 0.0) return
        val mgdl = (mmol * BioeConstants.MGDL_PER_MMOL).toFloat()
        if (mgdl !in 1f..600f) return
        val reading = VirtualGlucoseSensorBridge.Reading(now, mgdl)
        synchronized(readingLock) {
            if (stop || !deviceVerified) return
            val sensorId = SerialNumber ?: return
            lastLiveAtMs = now
            lastLiveMgdl = mgdl
            lastLiveAdc = adc
            latestNativeReading = reading
            markLocalReadingAccepted(now)
            HistorySyncAccess.storeCurrentReadingAsync(now, mgdl, 0f, 0f, sensorId)
            if (!historyNativeWindowPending) {
                VirtualGlucoseSensorBridge.mirrorToNative(
                    sensorId,
                    listOf(reading),
                    "BioE",
                    ManagedSensorUiFamily.BIOE,
                )
            }
            SuperGattCallback.processExternalCurrentReading(
                sensorId,
                LiveReadingLanes.stock(BioeParser.displayValue(mmol, Applic.unit), Float.NaN),
                0f,
                now,
                BioeConstants.SENSOR_GEN,
            )
        }
        UiRefreshBus.requestDataRefresh()
    }

    private enum class BatchStore { STORED, EMPTY, INACTIVE, FAILED }

    private fun storeBatch(samples: List<Pair<Long, Int>>): BatchStore {
        val sensorId = SerialNumber ?: return BatchStore.FAILED
        val decoded = samples.mapNotNull { (timestamp, adc) ->
            val mmol = BioeParser.glucoseMmol(adc, calibration)
            if (mmol <= 0.0) null else timestamp to (mmol * BioeConstants.MGDL_PER_MMOL).toFloat()
        }
        if (decoded.isEmpty()) return BatchStore.EMPTY
        synchronized(readingLock) {
            if (stop || !deviceVerified) return BatchStore.INACTIVE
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
                "BioE history",
                ManagedSensorUiFamily.BIOE,
            )
            if (!mirrored.complete) {
                Log.w(TAG, "Native mirror accepted ${mirrored.stored}/${mirrored.writable} BioE history points")
                return BatchStore.FAILED
            }
        }
        UiRefreshBus.requestDataRefresh()
        return BatchStore.STORED
    }

    override fun getCurrentSnapshot(maxAgeMillis: Long): BioeCurrentSnapshot? {
        val timeMs = lastLiveAtMs
        val mgdl = lastLiveMgdl
        if (timeMs <= 0L || mgdl <= 0f) return null
        if (maxAgeMillis > 0L && System.currentTimeMillis() - timeMs > maxAgeMillis) return null
        val display = if (Applic.unit == 1) mgdl / BioeConstants.MGDL_PER_MMOL else mgdl
        return BioeCurrentSnapshot(timeMs, display, lastLiveAdc)
    }

    override fun requestHistoryBackfill(): Boolean {
        if (phase != Phase.STREAMING) return false
        flashBackfillEndIndex = 0
        flashBackfillAnchorMs = System.currentTimeMillis()
        localBackfillAnchorMs = 0L
        enqueue(BioeParser.inquireFlashData(latestFlashIndex))
        return true
    }

    override fun softDisconnect() {
        setPause(true)
        mainHandler.removeCallbacksAndMessages(null)
        clearReplyState()
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            txInFlight = false
            inFlightFrame = null
            writeRetries = 0
        }
        connectScheduled = false
        deviceVerified = false
        nextConnectAtMs = 0L
        phase = Phase.IDLE
        runCatching { closeGattTransport() }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun softReconnect() {
        setPause(false)
        mainHandler.removeCallbacksAndMessages(null)
        clearReplyState()
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            txInFlight = false
            inFlightFrame = null
            writeRetries = 0
            rejectedAddresses.clear()
        }
        connectScheduled = false
        deviceVerified = false
        nextConnectAtMs = 0L
        phase = Phase.IDLE
        runCatching { closeGattTransport() }
        mainHandler.postDelayed({ if (!stop) connectDevice(0L) }, 250L)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        stop = true
        mainHandler.removeCallbacksAndMessages(null)
        clearReplyState()
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            txInFlight = false
            inFlightFrame = null
            writeRetries = 0
            rejectedAddresses.clear()
        }
        connectScheduled = false
        deviceVerified = false
        phase = Phase.IDLE
        mActiveBluetoothDevice = null
        closeGattTransport()
        if (wipeData) Applic.app?.let { BioeRegistry.clear(it) }
    }

    override fun onBluetoothAdapterUnavailable() {
        phase = Phase.IDLE
        clearSetupTimeout()
        clearWriteTimeout()
        clearReplyState()
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.removeCallbacks(nativeWindowFallbackRunnable)
        synchronized(rxLock) { rxBuffer.reset() }
        synchronized(stateLock) {
            txQueue.clear()
            txInFlight = false
            inFlightFrame = null
            writeRetries = 0
        }
        connectScheduled = false
        deviceVerified = false
        closeGattTransport()
    }
}
