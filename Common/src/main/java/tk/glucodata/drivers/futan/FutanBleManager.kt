package tk.glucodata.drivers.futan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.HandlerThread
import java.util.ArrayDeque
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.R
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorStatusText
import tk.glucodata.drivers.ManagedSensorUiFamily

@SuppressLint("MissingPermission")
class FutanBleManager(
    serial: String,
    dataptr: Long,
) : SuperGattCallback(serial, dataptr, 0), FutanDriver {

    companion object {
        private const val TAG = "FutanBLE"
        private const val DISCOVERY_DELAY_MS = 250L
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val MAX_TX_QUEUE_SIZE = 64
        private const val MAX_WRITE_RETRIES = 3
        private const val WRITE_RETRY_DELAY_MS = 100L
        private const val CONNECT_ATTEMPT_TIMEOUT_MS = 15_000L
        // Bluetooth's 20-byte default payload cannot carry one live frame or one
        // history record, so the link asks for a bigger packet before it is used.
        private const val TARGET_MTU = 247
        // Some devices never answer a successful requestMtu, so the wait is bounded.
        private const val MTU_CALLBACK_FALLBACK_MS = 2_500L
        private val NAME_PREFIXES = listOf("CB", "CC", "SB", "SC")
        private val NOTIFY_UUIDS = listOf(
            FutanProtocol.SETTINGS_NOTIFY_UUID,
            FutanProtocol.DEVICE_STATE_NOTIFY_UUID,
            FutanProtocol.AUTH_NOTIFY_UUID,
            FutanProtocol.REALTIME_NOTIFY_UUID,
            FutanProtocol.HISTORY_NOTIFY_UUID,
        )
    }

    override var viewMode: Int = 0

    private val thread = HandlerThread("FutanBle").apply { start() }
    private val handler = Handler(thread.looper)
    private val readingLock = Any()
    private val txLock = Any()
    private val txQueue = ArrayDeque<Pair<ByteArray, FutanSession.Target>>()
    private var txInFlight = false
    private var settingsWrite: BluetoothGattCharacteristic? = null
    private var historyWrite: BluetoothGattCharacteristic? = null
    private var authWrite: BluetoothGattCharacteristic? = null
    private var session: FutanSession? = null
    private var notifyIndex = 0
    private var portableSerialRequested = false
    private var notificationsStarted = false
    private val mtuFallbackRunnable = Runnable { mBluetoothGatt?.let { startNotifications(it) } }
    @Volatile
    private var probeTracker: FutanCurrentProbe.SessionTracker? = null
    private var probeIntervalMs = FutanCurrentProbe.DEFAULT_INTERVAL_MS
    private val probeTimeoutRunnable = Runnable {
        if (stopped || !linkUp || mBluetoothGatt == null) return@Runnable
        val tracker = probeTracker ?: return@Runnable
        tracker.onPollTimeout(System.currentTimeMillis())?.let { Log.w(TAG, it) }
        if (tracker.isBudgetExhausted()) {
            Log.i(
                TAG,
                "subCurrentProbe finished polls=${tracker.pollsSent} responses=${tracker.responsesReceived} timeouts=${tracker.timeoutsCount}",
            )
        }
    }
    private val probeRunnable = object : Runnable {
        override fun run() {
            if (stopped || !linkUp || mBluetoothGatt == null) return
            val tracker = probeTracker ?: return
            val current = session ?: return
            if (tracker.isBudgetExhausted()) {
                if (!tracker.requestInFlight) {
                    Log.i(
                        TAG,
                        "subCurrentProbe finished polls=${tracker.pollsSent} responses=${tracker.responsesReceived} timeouts=${tracker.timeoutsCount}",
                    )
                }
                return
            }
            if (tracker.canPoll()) {
                val queueIdle = synchronized(txLock) { !txInFlight && txQueue.isEmpty() }
                if (current.isAuthorized && !current.historyInFlight && queueIdle) {
                    val actions = current.requestCurrentSample()
                    if (actions.isNotEmpty()) {
                        val nowMs = System.currentTimeMillis()
                        val count = tracker.notePollSent(nowMs)
                        Log.i(TAG, "subCurrentProbe poll=$count/${tracker.maxPolls} t=$nowMs")
                        handler.removeCallbacks(probeTimeoutRunnable)
                        handler.postDelayed(probeTimeoutRunnable, FutanCurrentProbe.RESPONSE_TIMEOUT_MS)
                        execute(actions)
                    }
                }
            } else {
                Log.w(TAG, "subCurrentProbe skip: previous request still in flight poll=${tracker.pollsSent}/${tracker.maxPolls}")
            }
            if (!tracker.isBudgetExhausted()) {
                handler.postDelayed(this, probeIntervalMs)
            }
        }
    }
    private var linkUp = false
    private var paused = false
    private var batteryPercent = -1
    private var connectionStatus = ""
    private var authRejected = false
    private var deviceRejected = false
    private var stopped = false
    private var failedAttempts = 0
    private val sink: FutanPublishSink = Applic.app?.let { app ->
        FutanAppSink(app, SerialNumber, ManagedSensorUiFamily.FUTAN, readingLock) { stop || stopped }
    } ?: FutanNoopSink()

    private val reconnectRunnable = Runnable {
        if (!stopped && !paused && !deviceRejected && !authRejected &&
            failedAttempts < MAX_FAILED_ATTEMPTS && mBluetoothGatt == null
        ) {
            connectDevice(0L)
        }
    }

    override fun getSerialNumber(): String = SerialNumber
    override fun getDeviceAddress(): String = mActiveDeviceAddress ?: ""
    override fun getConnectionStatus(): String = connectionStatus
    override fun isConnected(): Boolean = linkUp
    override fun getBatteryPercent(): Int = batteryPercent
    fun isAuthRejected(): Boolean = authRejected
    fun isDeviceRejected(): Boolean = deviceRejected
    fun isAuthorized(): Boolean = session?.isAuthorized == true

    override fun getSensorStartMs(): Long =
        Applic.app?.let { FutanPersistence.getSensorStartMs(it, SerialNumber) } ?: 0L

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        sensorId?.trim()?.equals(SerialNumber, ignoreCase = true) == true

    override fun getService(): UUID? = null

    protected override fun logSerial(): String = FutanLogRedaction.redactSerial(SerialNumber)

    protected override fun logAddress(address: String?): String = FutanLogRedaction.redactAddress(address)

    protected override fun connectionAttemptTimeoutMillis(): Long = CONNECT_ATTEMPT_TIMEOUT_MS

    protected override fun onConnectionAttemptTimeout() {
        failedAttempts++
        Log.w(TAG, "silent connect timeout ($failedAttempts/$MAX_FAILED_ATTEMPTS)")
    }

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean =
        !deviceName.isNullOrBlank() && NAME_PREFIXES.any { deviceName.startsWith(it, ignoreCase = true) }

    override fun matchScanResult(result: ScanResult): Boolean {
        val device = result.device ?: return false
        if (result.rssi <= -90) return false
        val known = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
            ?: Applic.app?.let { FutanPersistence.getLastBtAddress(it, SerialNumber) }
        if (!known.equals(device.address, ignoreCase = true)) return false
        return matchDeviceName(device.name, device.address)
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stopped || deviceRejected || authRejected || failedAttempts >= MAX_FAILED_ATTEMPTS) return false
        if (mBluetoothGatt != null) return true
        handler.removeCallbacks(reconnectRunnable)
        return super.connectDevice(delayMillis)
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        noteFirstGattCallback("onConnectionStateChange", gatt)
        if (stop || stopped) {
            runCatching { gatt.close() }
            if (mBluetoothGatt === gatt) mBluetoothGatt = null
            return
        }
        if (!acceptConnectionAttemptCallback(gatt, newState)) {
            if (newState == BluetoothProfile.STATE_CONNECTED) runCatching { gatt.disconnect() }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { gatt.close() }
            if (mBluetoothGatt === gatt) mBluetoothGatt = null
            return
        }
        super.onConnectionStateChange(gatt, status, newState)
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                linkUp = true
                authRejected = false
                failedAttempts = 0
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                gatt.device?.address?.let { address ->
                    mActiveDeviceAddress = address
                    Applic.app?.let { FutanPersistence.setLastBtAddressForSensor(it, SerialNumber, address) }
                }
                connectionStatus = ManagedSensorStatusText.get(R.string.status_connected, "Connected")
                handler.removeCallbacks(reconnectRunnable)
                handler.postDelayed({
                    if (!stopped && mBluetoothGatt === gatt && !gatt.discoverServices()) {
                        runCatching { gatt.disconnect() }
                    }
                }, DISCOVERY_DELAY_MS)
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                val wasUp = linkUp
                linkUp = false
                connectionStatus = ManagedSensorStatusText.get(R.string.status_disconnected, "Disconnected")
                resetTransport()
                handler.post {
                    sink.flushPending().filterNot { it.isHistory }
                        .forEach { markLocalReadingAccepted(it.record.timestampMs) }
                }
                runCatching { gatt.close() }
                if (mBluetoothGatt === gatt) mBluetoothGatt = null
                if (!wasUp) failedAttempts++
                if (failedAttempts < MAX_FAILED_ATTEMPTS) {
                    handler.postDelayed(reconnectRunnable, 3_000L)
                }
            }
        }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (stopped || mBluetoothGatt !== gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            runCatching { gatt.disconnect() }
            return
        }
        val settings = gatt.getService(FutanProtocol.SETTINGS_SERVICE_UUID)
        val auth = gatt.getService(FutanProtocol.AUTH_SERVICE_UUID)
        val glucose = gatt.getService(FutanProtocol.GLUCOSE_SERVICE_UUID)
        if (settings == null || auth == null || glucose == null) {
            deviceRejected = true
            runCatching { gatt.disconnect() }
            return
        }
        settingsWrite = settings.getCharacteristic(FutanProtocol.SETTINGS_WRITE_UUID)
        historyWrite = glucose.getCharacteristic(FutanProtocol.HISTORY_WRITE_UUID)
        authWrite = auth.getCharacteristic(FutanProtocol.AUTH_WRITE_UUID)
        Log.i(TAG, "t=${System.currentTimeMillis()} services discovered: settings=${settingsWrite != null} auth=${authWrite != null} glucose=${historyWrite != null}")
        if (settingsWrite == null || historyWrite == null || authWrite == null) {
            deviceRejected = true
            runCatching { gatt.disconnect() }
            return
        }
        notificationsStarted = false
        notifyIndex = 0
        // MTU negotiation and descriptor writes cannot share the GATT at once: the
        // first descriptor goes out once the size is known, or when it never comes.
        if (!runCatching { gatt.requestMtu(TARGET_MTU) }.getOrDefault(false)) {
            Log.w(TAG, "requestMtu refused — continuing with the default packet size")
            startNotifications(gatt)
        } else {
            handler.postDelayed(mtuFallbackRunnable, MTU_CALLBACK_FALLBACK_MS)
        }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (stopped || mBluetoothGatt !== gatt) return
        Log.i(TAG, "t=${System.currentTimeMillis()} MTU $mtu negotiated (status $status)")
        startNotifications(gatt)
    }

    /**
     * Called once per connection: from the MTU callback, which arrives on the binder thread,
     * or from its timeout. Both are made to run on the worker so the once-only check is safe.
     */
    private fun startNotifications(gatt: BluetoothGatt) {
        handler.post {
            if (stopped || mBluetoothGatt !== gatt || notificationsStarted) return@post
            notificationsStarted = true
            handler.removeCallbacks(mtuFallbackRunnable)
            enableNextNotification(gatt)
        }
    }

    private fun enableNextNotification(gatt: BluetoothGatt) {
        if (stopped || mBluetoothGatt !== gatt) return
        if (notifyIndex >= NOTIFY_UUIDS.size) {
            val context = Applic.app
            if (context != null) sink.reloadFromPersistence()
            // Re-check after potentially blocking persistence reload before creating the
            // session or starting authentication on a stopped or replaced link.
            if (stopped || mBluetoothGatt !== gatt) return
            val key = context?.let { FutanPersistence.getAuthKeyHex(it, SerialNumber) }.orEmpty()
            val askForPortableSerial = !portableSerialRequested ||
                context?.let { FutanPersistence.effectiveCalibration(it, SerialNumber) } == null
            portableSerialRequested = true
            val replayStartCursor = if (context != null) sink.processedOrder() else -1
            session = FutanSession(
                SerialNumber,
                key,
                mActiveDeviceAddress.orEmpty(),
                context?.let { FutanPersistence.getSensorStartMs(it, SerialNumber) } ?: 0L,
                replayStartCursor,
                requestPortableSerial = askForPortableSerial,
            )
            val actions = session!!.onConnected()
            execute(actions)
            if (actions.any { it is FutanSession.Action.Status }) {
                runCatching { gatt.disconnect() }
            } else {
                connectionStatus = ManagedSensorStatusText.get(R.string.sensor_status_authenticating, "Authenticating")
            }
            UiRefreshBus.requestStatusRefresh()
            return
        }
        val uuid = NOTIFY_UUIDS[notifyIndex]
        val service = when (uuid) {
            FutanProtocol.AUTH_NOTIFY_UUID -> gatt.getService(FutanProtocol.AUTH_SERVICE_UUID)
            FutanProtocol.REALTIME_NOTIFY_UUID, FutanProtocol.HISTORY_NOTIFY_UUID ->
                gatt.getService(FutanProtocol.GLUCOSE_SERVICE_UUID)
            else -> gatt.getService(FutanProtocol.SETTINGS_SERVICE_UUID)
        }
        val characteristic = service?.getCharacteristic(uuid)
        if (characteristic == null || !enableNotification(gatt, characteristic)) {
            deviceRejected = true
            runCatching { gatt.disconnect() }
        }
    }

    override fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int,
    ) {
        if (stopped || mBluetoothGatt !== gatt) return
        if (descriptor.uuid != FutanProtocol.CCCD_UUID) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            runCatching { gatt.disconnect() }
            return
        }
        handler.post {
            if (stopped || mBluetoothGatt !== gatt) return@post
            notifyIndex++
            enableNextNotification(gatt)
        }
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        Log.i(TAG, "t=${System.currentTimeMillis()} write ${characteristic.uuid} status=$status")
        if (stopped || mBluetoothGatt !== gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            runCatching { gatt.disconnect() }
            return
        }
        handler.post {
            synchronized(txLock) {
                // The link can be replaced while this completion is queued; a write
                // acknowledged by the old GATT must not release the new one's queue.
                if (stopped || mBluetoothGatt !== gatt) return@synchronized
                txInFlight = false
                txQueue.pollFirst()?.let { writeNow(it) }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        val data = characteristic.value
        val hex = data?.joinToString(" ") { "%02X".format(it) } ?: "-"
        Log.i(TAG, "t=${System.currentTimeMillis()} notify ${characteristic.uuid} size=${data?.size ?: -1} hex=$hex")
        if (stopped || mBluetoothGatt !== gatt) return
        if (data == null) return
        val fromAuth = characteristic.uuid == FutanProtocol.AUTH_NOTIFY_UUID
        val packet = FutanProtocol.parseNotification(data, fromAuth = fromAuth) ?: run {
            Log.w(TAG, "t=${System.currentTimeMillis()} notify ${characteristic.uuid} not parsed")
            return
        }
        Log.i(TAG, "t=${System.currentTimeMillis()} packet=$packet")
        val current = session ?: return
        handler.post {
            // A late notification must not touch the link that replaced it: its AuthFailed
            // would stop the retry the replacement was started for.
            if (stopped || mBluetoothGatt !== gatt || session !== current) return@post
            execute(current.onPacket(packet))
        }
    }

    private fun execute(actions: List<FutanSession.Action>) {
        if (stopped) return
        actions.forEach { action ->
            when (action) {
                is FutanSession.Action.Write -> {
                    if (action.target == FutanSession.Target.AUTH) Log.i(TAG, "t=${System.currentTimeMillis()} writing auth command")
                    enqueue(action.bytes, action.target)
                }
                is FutanSession.Action.RequestHistory -> enqueue(
                    FutanProtocol.historyRequest(action.start, action.count),
                    FutanSession.Target.HISTORY,
                )
                is FutanSession.Action.Record -> {
                    probeTracker?.let { tracker ->
                        val corr = tracker.onFiveMinuteRecord(System.currentTimeMillis(), action.value, action.isHistory)
                        Log.i(TAG, corr.logLine)
                    }
                    val beforeProcessed = sink.processedOrder()
                    val accepted = sink.onRecord(FutanRawRecord(action.value, action.isHistory))
                    if (accepted && !action.isHistory) markLocalReadingAccepted(action.value.timestampMs)
                    val drainedLive = sink.drainPublishedLiveTimestamps()
                    drainedLive.forEach { markLocalReadingAccepted(it) }
                    val afterProcessed = sink.processedOrder()
                    session?.onProcessedOrderAdvanced(afterProcessed)
                    var recoveryLaunched = false
                    if (!action.isHistory) {
                        val missing = sink.missingHistoryRange()
                        if (missing != null) {
                            val recovery = session?.requestMissingHistory(missing.first, missing.last).orEmpty()
                            if (recovery.isNotEmpty()) {
                                recoveryLaunched = true
                                execute(recovery)
                            }
                        }
                    }
                    // Keep transport liveness distinct from glucose freshness: only hold back
                    // link loss-of-signal during active warm-up, history catch-up, or active
                    // gap recovery — never indefinitely on stalled or rejected frames.
                    val madeNonPublishingProgress = (afterProcessed > beforeProcessed &&
                        (action.isHistory || FutanPublish.isWarmupOrder(action.value.order))) ||
                        recoveryLaunched
                    if (!accepted && drainedLive.isEmpty() && madeNonPublishingProgress) {
                        noteLiveFrameWithoutReading(System.currentTimeMillis())
                    }
                }
                is FutanSession.Action.GapUnrecoverable -> {
                    sink.onGapUnrecoverable(action.fromOrder, action.toOrder)
                        .filterNot { it.isHistory }
                        .forEach { markLocalReadingAccepted(it.record.timestampMs) }
                    sink.drainPublishedLiveTimestamps().forEach { markLocalReadingAccepted(it) }
                    session?.onProcessedOrderAdvanced(sink.processedOrder())
                }
                is FutanSession.Action.Battery -> {
                    batteryPercent = action.percent
                    UiRefreshBus.requestStatusRefresh()
                }
                is FutanSession.Action.Activation -> {
                    Applic.app?.let { FutanPersistence.setSensorStartMsForSensor(it, SerialNumber, action.ms) }
                }
                is FutanSession.Action.Status -> {
                    connectionStatus = action.text
                    UiRefreshBus.requestStatusRefresh()
                }
                FutanSession.Action.AuthRejected -> {
                    authRejected = true
                    mBluetoothGatt?.let { runCatching { it.disconnect() } }
                    UiRefreshBus.requestStatusRefresh()
                }
                is FutanSession.Action.Interval -> {
                    Applic.app?.let { FutanPersistence.setIntervalSecondsForSensor(it, SerialNumber, action.seconds) }
                }

                is FutanSession.Action.Calibration -> {
                    val saved = Applic.app?.let {
                        FutanPersistence.setCalibrationForSensor(it, SerialNumber, action.calibration)
                    } ?: false
                    if (saved) {
                        Log.i(
                            TAG,
                            "factory calibration applied k=${action.calibration.k} b=${action.calibration.b}",
                        )
                    }
                }
                is FutanSession.Action.CurrentSample -> {
                    val nowMs = System.currentTimeMillis()
                    handler.removeCallbacks(probeTimeoutRunnable)
                    val tracker = probeTracker
                    if (tracker != null) {
                        Log.i(TAG, tracker.onCurrentSample(nowMs, action.sample).logLine)
                        if (tracker.isBudgetExhausted()) {
                            Log.i(
                                TAG,
                                "subCurrentProbe finished polls=${tracker.pollsSent} responses=${tracker.responsesReceived} timeouts=${tracker.timeoutsCount}",
                            )
                        }
                    } else {
                        Log.i(
                            TAG,
                            "subCurrentProbe unsolicited t=$nowMs order=${action.sample.orderNumber} " +
                                "state=${action.sample.state} battery=${action.sample.battery} " +
                                "tempAdc=${action.sample.tempAdc} glucoseAdc=${action.sample.glucoseAdc}",
                        )
                    }
                }
                FutanSession.Action.HistoryComplete -> {
                    sink.flushPending().filterNot { it.isHistory }
                        .forEach { markLocalReadingAccepted(it.record.timestampMs) }
                    sink.drainPublishedLiveTimestamps().forEach { markLocalReadingAccepted(it) }
                    val missing = sink.missingHistoryRange()
                    if (missing != null) {
                        val recovery = session?.requestMissingHistory(missing.first, missing.last).orEmpty()
                        if (recovery.isNotEmpty()) {
                            execute(recovery)
                            return@forEach
                        }
                    }
                    Log.i(
                        TAG,
                        "History download complete received=${session?.receivedOrder ?: -1} " +
                            "processed=${sink.processedOrder()} persisted=${sink.persistedOrder()}",
                    )
                    maybeStartCurrentProbe()
                }
            }
        }
    }

    private fun enqueue(bytes: ByteArray, target: FutanSession.Target) {
        synchronized(txLock) {
            if (!txInFlight) {
                writeNow(bytes, target)
            } else {
                if (txQueue.size >= MAX_TX_QUEUE_SIZE) {
                    txQueue.pollFirst()
                    Log.w(TAG, "tx queue full ($MAX_TX_QUEUE_SIZE); dropping oldest queued command")
                }
                txQueue.addLast(bytes to target)
            }
        }
    }

    private fun writeNow(bytes: ByteArray, target: FutanSession.Target, attempt: Int = 0) {
        val gatt = mBluetoothGatt
        val characteristic = when (target) {
            FutanSession.Target.AUTH -> authWrite
            FutanSession.Target.HISTORY -> historyWrite
            FutanSession.Target.SETTINGS -> settingsWrite
        }
        if (gatt == null || characteristic == null || stopped) return
        synchronized(txLock) { txInFlight = true }
        characteristic.value = bytes
        if (!gatt.writeCharacteristic(characteristic)) {
            if (attempt < MAX_WRITE_RETRIES) {
                Log.w(TAG, "writeCharacteristic busy; retrying ${attempt + 1}/$MAX_WRITE_RETRIES")
                handler.postDelayed(
                    {
                        synchronized(txLock) {
                            if (stopped || mBluetoothGatt !== gatt || !txInFlight) return@synchronized
                            writeNow(bytes, target, attempt + 1)
                        }
                    },
                    WRITE_RETRY_DELAY_MS,
                )
                return
            }
            Log.w(TAG, "writeCharacteristic failed after $MAX_WRITE_RETRIES retries; disconnecting")
            synchronized(txLock) {
                txQueue.clear()
                txInFlight = false
            }
            runCatching { gatt.disconnect() }
        }
    }

    private fun writeNow(entry: Pair<ByteArray, FutanSession.Target>) = writeNow(entry.first, entry.second)

    private fun maybeStartCurrentProbe() {
        val context = Applic.app ?: return
        if (!FutanCurrentProbe.isEnabled(context)) return
        if (probeTracker != null || stopped || !linkUp || mBluetoothGatt == null) return
        probeIntervalMs = FutanCurrentProbe.getIntervalMs(context)
        val maxPolls = FutanCurrentProbe.getMaxPolls(context)
        probeTracker = FutanCurrentProbe.SessionTracker(maxPolls)
        Log.i(TAG, "subCurrentProbe armed intervalMs=$probeIntervalMs maxPolls=$maxPolls")
        handler.removeCallbacks(probeTimeoutRunnable)
        handler.removeCallbacks(probeRunnable)
        handler.postDelayed(probeRunnable, probeIntervalMs)
    }

    private fun resetTransport() {
        session = null
        probeTracker = null
        settingsWrite = null
        historyWrite = null
        authWrite = null
        notifyIndex = 0
        notificationsStarted = false
        handler.removeCallbacksAndMessages(null)
        synchronized(txLock) {
            txQueue.clear()
            txInFlight = false
        }
    }

    override fun softDisconnect() {
        setPause(true)
        paused = true
        resetTransport()
        mBluetoothGatt?.let { runCatching { it.disconnect() } }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun softReconnect() {
        setPause(false)
        paused = false
        authRejected = false
        deviceRejected = false
        failedAttempts = 0
        resetTransport()
        mBluetoothGatt?.let { runCatching { it.disconnect() } } ?: connectDevice(0L)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onBluetoothAdapterUnavailable() {
        linkUp = false
        resetTransport()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        stop = true
        setPause(true)
        stopped = true
        paused = true
        resetTransport()
        synchronized(readingLock) {
            mBluetoothGatt?.let { runCatching { it.close() } }
            mBluetoothGatt = null
            runCatching { Natives.finishSensorById(SerialNumber) }
                .onFailure { Log.stack(TAG, "terminateManagedSensor(finishSensorById)", it) }
            if (wipeData) Applic.app?.let { FutanPersistence.clearForSensor(it, SerialNumber) }
        }
        thread.quit()
    }
}
