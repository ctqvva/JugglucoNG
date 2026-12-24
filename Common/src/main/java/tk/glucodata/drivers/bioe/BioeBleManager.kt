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
        private const val MAX_LOCAL_PACKAGES = 32
        private const val MAX_FLASH_GAP_RETRIES = 2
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
    @Volatile private var flashGapRetries = 0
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
        publishLive(sample.adc, now)
    }

    private fun handleFlashInquiry(data: ByteArray) {
        val inquiry = BioeParser.parseFlashInquiry(data) ?: return
        val count = inquiry.count
        Applic.app?.let { BioeRegistry.setLastFlashCount(it, count) }
        if (count <= 0) {
            enqueue(BioeParser.inquireLocalData())
            return
        }
        flashBackfillEndIndex = maxOf(flashBackfillEndIndex, inquiry.latestIndex, count - 1)
        val start = latestFlashIndex.coerceAtLeast(0)
        if (start >= count) return
        // Pages are consumed strictly in order: a reply that never arrives keeps
        // the offset pinned, and the stall path re-requests the missing page.
        flashNextOffset = start
        flashGapRetries = 0
        var offset = start
        while (offset < count) {
            val chunk = minOf(BioeConstants.MAX_FLASH_REQUEST, count - offset)
            enqueue(BioeParser.getFlashData(offset, chunk))
            offset += chunk
        }
    }

    private fun handleFlashBatch(data: ByteArray) {
        val batch = BioeParser.parseFlashBatch(data) ?: return
        if (flashNextOffset >= 0 && batch.index != flashNextOffset) {
            if (batch.index + batch.count <= flashNextOffset) return
            // A page was lost between the inquiry and this reply: re-request the
            // missing range instead of skipping it, bounded by retries.
            if (flashGapRetries >= MAX_FLASH_GAP_RETRIES) {
                Log.w(TAG, "Flash gap at $flashNextOffset persists after $flashGapRetries retries")
                mBluetoothGatt?.let { failConnection(it) }
                return
            }
            flashGapRetries++
            val gapStart = flashNextOffset
            val gapEnd = batch.index
            Log.w(TAG, "Flash gap $gapStart..$gapEnd — re-requesting (attempt $flashGapRetries)")
            var offset = gapStart
            while (offset < gapEnd) {
                val chunk = minOf(BioeConstants.MAX_FLASH_REQUEST, gapEnd - offset)
                enqueue(BioeParser.getFlashData(offset, chunk))
                offset += chunk
            }
            return
        }
        flashGapRetries = 0
        val context = Applic.app
        val now = System.currentTimeMillis()
        val endIndex = maxOf(flashBackfillEndIndex, batch.index + batch.count - 1)
        val anchorMs = if (flashBackfillAnchorMs > 0L) flashBackfillAnchorMs else now
        var previous = if (batch.index > 0) BioeConstants.ADC_FALLBACK else null
        val samples = batch.adc.mapIndexed { position, word ->
            val adc = BioeParser.sanitizeHistoryAdc(word, previous)
            previous = adc
            val index = batch.index + position
            BioeParser.flashTimeMs(index, endIndex, anchorMs, useAtMs) to adc
        }
        when (storeBatch(samples)) {
            BatchStore.FAILED -> {
                Log.w(TAG, "Flash page ${batch.index}+${batch.count} was not accepted for storage")
                mBluetoothGatt?.let { failConnection(it) }
                return
            }
            BatchStore.INACTIVE -> return
            BatchStore.STORED, BatchStore.EMPTY -> Unit
        }
        val nextIndex = batch.index + batch.count
        if (flashNextOffset >= 0) flashNextOffset = nextIndex
        if (nextIndex > latestFlashIndex) {
            latestFlashIndex = nextIndex
            if (context != null) BioeRegistry.setLastFlashIndex(context, nextIndex)
        }
    }

    private fun handleLocalInquiry(data: ByteArray) {        val inquiry = BioeParser.parseLocalDataInquiry(data) ?: return
        totalLocalCount = inquiry.dataCount
        localBackfillAnchorMs = System.currentTimeMillis()
        if (!inquiry.hasPackage || inquiry.packageCount <= 0) return
        for (packageIndex in 1..minOf(inquiry.packageCount, MAX_LOCAL_PACKAGES)) {
            enqueue(BioeParser.getLocalData(packageIndex))
        }
    }

    private fun handleLocalBatch(data: ByteArray) {
        val batch = BioeParser.parseLocalDataBatch(data) ?: return
        val anchorMs = if (localBackfillAnchorMs > 0L) localBackfillAnchorMs else System.currentTimeMillis()
        var previous: Int? = null
        val samples = batch.adc.mapIndexed { position, word ->
            val adc = BioeParser.sanitizeHistoryAdc(word, previous)
            previous = adc
            val index = batch.sampleIndex(position)
            BioeParser.sampleTimeMs(index, totalLocalCount, anchorMs, useAtMs) to adc
        }
        storeBatch(samples)
    }

    private fun publishLive(adc: Int, now: Long) {
        val mmol = BioeParser.glucoseMmol(adc, calibration)
        if (mmol <= 0.0) return
        val mgdl = (mmol * BioeConstants.MGDL_PER_MMOL).toFloat()
        if (mgdl !in 1f..600f) return
        synchronized(readingLock) {
            if (stop || !deviceVerified) return
            val sensorId = SerialNumber ?: return
            markLocalReadingAccepted(now)
            HistorySyncAccess.storeCurrentReadingAsync(now, mgdl, 0f, 0f, sensorId)
            VirtualGlucoseSensorBridge.mirrorToNative(
                sensorId,
                listOf(VirtualGlucoseSensorBridge.Reading(now, mgdl)),
                "BioE",
                ManagedSensorUiFamily.BIOE,
            )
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
            VirtualGlucoseSensorBridge.mirrorToNative(
                sensorId,
                decoded.map { VirtualGlucoseSensorBridge.Reading(it.first, it.second) },
                "BioE history",
                ManagedSensorUiFamily.BIOE,
            )
        }
        UiRefreshBus.requestDataRefresh()
        return BatchStore.STORED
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
