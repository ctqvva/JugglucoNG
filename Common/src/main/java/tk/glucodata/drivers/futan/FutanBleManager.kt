package tk.glucodata.drivers.futan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.Locale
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
        private const val GATT_SETUP_TIMEOUT_MS = 15_000L
        internal const val MAX_FAILED_ATTEMPTS = 5
        internal const val FAST_RETRY_DELAY_MS = 3_000L
        internal const val INITIAL_COOLDOWN_MS = 30_000L
        internal const val MAX_COOLDOWN_MS = 300_000L
        private const val MAX_TX_QUEUE_SIZE = 64
        private const val MAX_WRITE_RETRIES = 3
        private const val WRITE_RETRY_DELAY_MS = 100L
        internal const val WRITE_COMPLETION_TIMEOUT_MS = 10_000L
        internal const val HANDSHAKE_RESPONSE_TIMEOUT_MS = 15_000L
        internal const val HISTORY_RESPONSE_TIMEOUT_MS = 15_000L
        // Physical traces showed normal autoConnect=true callbacks taking up to 13.9s;
        // 30s gives passive BLE advertising real headroom while still catching stuck attempts.
        internal const val CONNECT_ATTEMPT_TIMEOUT_MS = 30_000L
        private const val SUB_CURRENT_TIMEOUT_MS = 10_000L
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

        internal fun summarizePacket(packet: FutanProtocol.Packet): String = when (packet) {
            FutanProtocol.Packet.AuthOk -> "AuthOk"
            is FutanProtocol.Packet.AuthFailed -> "AuthFailed(code=${packet.code})"
            is FutanProtocol.Packet.Settings ->
                String.format(Locale.US, "Settings(sub=0x%02X, len=%d)", packet.subcode, packet.params.size)
            is FutanProtocol.Packet.Realtime -> "Realtime(len=${packet.ciphertext.size})"
            is FutanProtocol.Packet.History -> "History(records=${packet.records.size}, last=${packet.last})"
        }

        internal fun cooldownDelayMs(exhaustedBurstCount: Int): Long {
            if (exhaustedBurstCount <= 1) return INITIAL_COOLDOWN_MS
            val shift = (exhaustedBurstCount - 1).coerceAtMost(4)
            return (INITIAL_COOLDOWN_MS shl shift).coerceAtMost(MAX_COOLDOWN_MS)
        }
    }

    override var viewMode: Int = 0

    private val thread = HandlerThread("FutanBle").apply { start() }
    private val handler = Handler(thread.looper)
    private val readingLock = Any()
    private val txLock = Any()
    private val txQueue = ArrayDeque<Pair<ByteArray, FutanSession.Target>>()
    private var txInFlight = false
    private var txGeneration = 0L
    private var writeTimeoutRunnable: Runnable? = null
    private var handshakeTimeoutGeneration = 0L
    private var handshakeTimeoutRunnable: Runnable? = null
    private var historyTimeoutGeneration = 0L
    private var historyTimeoutRunnable: Runnable? = null
    private var settingsWrite: BluetoothGattCharacteristic? = null
    private var historyWrite: BluetoothGattCharacteristic? = null
    private var authWrite: BluetoothGattCharacteristic? = null
    private var session: FutanSession? = null
    private var notifyIndex = 0
    private var gattSetupTimeout: Runnable? = null
    private var portableSerialRequested = false
    private var notificationsStarted = false
    private val mtuFallbackRunnable = Runnable { mBluetoothGatt?.let { startNotifications(it) } }
    @Volatile
    private var updateInterval: FutanUpdateInterval = Applic.app?.let {
        FutanPersistence.getUpdateInterval(it)
    } ?: FutanUpdateInterval.DEFAULT
    private val subCurrentScheduler = FutanSubCurrentScheduler()
    private var historyCompleted = false
    private var subCurrentInFlight = false
    private var subCurrentSentAtMs = 0L
    private val subCurrentTimeoutRunnable = Runnable {
        if (stopped || !linkUp || mBluetoothGatt == null || !subCurrentInFlight) return@Runnable
        val elapsedMs = if (subCurrentSentAtMs > 0L) (System.currentTimeMillis() - subCurrentSentAtMs).coerceAtLeast(0L) else -1L
        subCurrentInFlight = false
        subCurrentSentAtMs = 0L
        Log.w(TAG, "subCurrent poll timeout elapsedMs=$elapsedMs")
    }
    private val subCurrentPollRunnable = object : Runnable {
        override fun run() {
            if (stopped || paused || stop || !linkUp || mBluetoothGatt == null || !historyCompleted) return
            val interval = updateInterval
            if (!interval.requiresSubCurrentPolling) return
            val current = session ?: return
            val nowMs = System.currentTimeMillis()
            if (!subCurrentInFlight) {
                val queueIdle = synchronized(txLock) { !txInFlight && txQueue.isEmpty() }
                if (current.isAuthorized && !current.historyInFlight && queueIdle) {
                    val actions = current.requestCurrentSample()
                    if (actions.isNotEmpty()) {
                        subCurrentInFlight = true
                        subCurrentSentAtMs = nowMs
                        subCurrentScheduler.notePollSent(nowMs)
                        handler.removeCallbacks(subCurrentTimeoutRunnable)
                        handler.postDelayed(subCurrentTimeoutRunnable, SUB_CURRENT_TIMEOUT_MS)
                        execute(actions)
                    }
                }
            } else {
                Log.w(TAG, "subCurrent poll skipped: previous request still in flight")
            }
            scheduleSubCurrentPolling(ignorePreviousCadence = false, nowMs = nowMs, logSchedule = false)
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
    private var exhaustedBursts = 0
    private var reconnectCooldownUntilMs = 0L
    internal var clockMs: () -> Long = { SystemClock.elapsedRealtime() }
    private val sink: FutanPublishSink = Applic.app?.let { app ->
        FutanAppSink(app, SerialNumber, ManagedSensorUiFamily.FUTAN, readingLock) { stop || stopped }
    } ?: FutanNoopSink()

    private val reconnectRunnable = Runnable {
        if (!stopped && !paused && !stop && !deviceRejected && !authRejected && mBluetoothGatt == null) {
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

    override fun getUpdateInterval(): FutanUpdateInterval = updateInterval

    override fun setUpdateInterval(interval: FutanUpdateInterval) {
        updateInterval = interval
        Applic.app?.let { FutanPersistence.setUpdateIntervalForSensor(it, SerialNumber, interval) }
        handler.post {
            if (!stopped) scheduleSubCurrentPolling(ignorePreviousCadence = true)
        }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        sensorId?.trim()?.equals(SerialNumber, ignoreCase = true) == true

    override fun getService(): UUID? = null

    protected override fun logSerial(): String = FutanLogRedaction.redactSerial(SerialNumber)

    protected override fun logAddress(address: String?): String = FutanLogRedaction.redactAddress(address)

    protected override fun connectionAttemptTimeoutMillis(): Long = CONNECT_ATTEMPT_TIMEOUT_MS

    protected override fun onConnectionAttemptTimeout() {
        recordFailedConnectAttempt(scheduleFastRetry = false, reason = "silent connect timeout")
    }

    @Synchronized
    private fun recordFailedConnectAttempt(scheduleFastRetry: Boolean, reason: String) {
        if (stopped || paused || stop || deviceRejected || authRejected) return
        failedAttempts++
        if (failedAttempts >= MAX_FAILED_ATTEMPTS) {
            exhaustedBursts++
            val cooldownMs = cooldownDelayMs(exhaustedBursts)
            reconnectCooldownUntilMs = clockMs() + cooldownMs
            Log.w(
                TAG,
                "$reason ($failedAttempts/$MAX_FAILED_ATTEMPTS); cooling down ${cooldownMs}ms (burst #$exhaustedBursts)",
            )
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, cooldownMs)
        } else {
            Log.w(TAG, "$reason ($failedAttempts/$MAX_FAILED_ATTEMPTS)")
            if (scheduleFastRetry) {
                handler.removeCallbacks(reconnectRunnable)
                handler.postDelayed(reconnectRunnable, FAST_RETRY_DELAY_MS)
            }
        }
    }

    @Synchronized
    private fun resetRetryBurstForRecovery() {
        if (stopped || paused || stop || deviceRejected || authRejected) return
        if (failedAttempts >= MAX_FAILED_ATTEMPTS || reconnectCooldownUntilMs > 0L) {
            Log.i(TAG, "restarting retry burst after cooldown (prior exhaustedBursts=$exhaustedBursts)")
        }
        failedAttempts = 0
        reconnectCooldownUntilMs = 0L
    }

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean =
        !deviceName.isNullOrBlank() && NAME_PREFIXES.any { deviceName.startsWith(it, ignoreCase = true) }

    override fun matchScanResult(result: ScanResult): Boolean {
        val device = result.device ?: return false
        if (result.rssi <= -90) return false
        val known = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
            ?: Applic.app?.let { FutanPersistence.getLastBtAddress(it, SerialNumber) }
        if (!known.equals(device.address, ignoreCase = true)) return false
        val matched = matchDeviceName(device.name, device.address)
        if (matched) resetRetryBurstForRecovery()
        return matched
    }

    override fun onScanResult(result: ScanResult) {
        val device = result.device
        val known = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
            ?: Applic.app?.let { FutanPersistence.getLastBtAddress(it, SerialNumber) }
        if (device != null && result.rssi > -90 &&
            !known.isNullOrBlank() && known.equals(device.address, ignoreCase = true)
        ) {
            resetRetryBurstForRecovery()
        }
        super.onScanResult(result)
    }

    @Synchronized
    override fun setPause(pause: Boolean) {
        super.setPause(pause)
        if (pause) {
            handler.removeCallbacks(reconnectRunnable)
        } else if (!paused && !stopped && !deviceRejected && !authRejected) {
            resetRetryBurstForRecovery()
        }
    }

    @Synchronized
    override fun reconnect(now: Long): Boolean {
        if (!stopped && !paused && !stop && !deviceRejected && !authRejected) {
            resetRetryBurstForRecovery()
        }
        return super.reconnect(now)
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stopped || paused || stop || deviceRejected || authRejected) return false
        if (mBluetoothGatt != null) return true
        if (failedAttempts >= MAX_FAILED_ATTEMPTS) {
            val now = clockMs()
            if (now < reconnectCooldownUntilMs) {
                return false
            }
            failedAttempts = 0
            reconnectCooldownUntilMs = 0L
        }
        handler.removeCallbacks(reconnectRunnable)
        return super.connectDevice(delayMillis)
    }

    @Synchronized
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
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                gatt.device?.address?.let { address ->
                    mActiveDeviceAddress = address
                    Applic.app?.let { FutanPersistence.setLastBtAddressForSensor(it, SerialNumber, address) }
                }
                connectionStatus = ManagedSensorStatusText.get(R.string.status_connected, "Connected")
                handler.removeCallbacks(reconnectRunnable)
                armGattSetupTimeout(gatt)
                handler.postDelayed({
                    if (!stopped && mBluetoothGatt === gatt && !gatt.discoverServices()) {
                        runCatching { gatt.disconnect() }
                    }
                }, DISCOVERY_DELAY_MS)
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                val setupIncomplete = gattSetupTimeout != null
                val wasUp = linkUp
                linkUp = false
                connectionStatus = ManagedSensorStatusText.get(R.string.status_disconnected, "Disconnected")
                resetTransport()
                flushPendingAfterLinkLoss()
                runCatching { gatt.close() }
                if (mBluetoothGatt === gatt) mBluetoothGatt = null
                if (!wasUp || setupIncomplete) {
                    recordFailedConnectAttempt(scheduleFastRetry = true, reason = "connect/setup failed status=$status")
                } else if (!stopped && !paused && !stop && !deviceRejected && !authRejected) {
                    handler.removeCallbacks(reconnectRunnable)
                    handler.postDelayed(reconnectRunnable, FAST_RETRY_DELAY_MS)
                }
            }
        }
        UiRefreshBus.requestStatusRefresh()
    }

    /** Bound discovery, MTU negotiation and the entire notification subscription chain. */
    @Synchronized
    private fun armGattSetupTimeout(gatt: BluetoothGatt) {
        cancelGattSetupTimeout()
        val timeout = object : Runnable {
            override fun run() = synchronized(this@FutanBleManager) {
                if (gattSetupTimeout !== this || mBluetoothGatt !== gatt || stop || stopped || paused) {
                    return@synchronized
                }
                Log.w(TAG, "GATT setup timed out before notification subscriptions completed")
                retireTimedOutGatt(gatt, "GATT setup timeout")
            }
        }
        gattSetupTimeout = timeout
        handler.postDelayed(timeout, GATT_SETUP_TIMEOUT_MS)
    }

    @Synchronized
    private fun cancelGattSetupTimeout() {
        gattSetupTimeout?.let(handler::removeCallbacks)
        gattSetupTimeout = null
    }

    @Synchronized
    private fun completeGattSetup(gatt: BluetoothGatt): Boolean {
        if (mBluetoothGatt !== gatt || stop || stopped || paused || gattSetupTimeout == null) return false
        cancelGattSetupTimeout()
        return true
    }

    @Synchronized
    private fun retireTimedOutGatt(gatt: BluetoothGatt, reason: String) {
        if (mBluetoothGatt !== gatt || stopped || stop || paused) return
        // Android may omit STATE_DISCONNECTED too. Clear the active handle before a
        // late callback can race the replacement, then use the normal retry budget.
        closeGattTransport()
        linkUp = false
        connectionStatus = ManagedSensorStatusText.get(R.string.status_disconnected, "Disconnected")
        resetTransport()
        flushPendingAfterLinkLoss()
        recordFailedConnectAttempt(scheduleFastRetry = true, reason = reason)
        UiRefreshBus.requestStatusRefresh()
    }

    private fun flushPendingAfterLinkLoss() {
        handler.post {
            sink.flushPending().filterNot { it.isHistory }
                .forEach { markLocalReadingAccepted(it.record.timestampMs) }
        }
    }

    override fun onClosingGattTransport() {
        cancelGattSetupTimeout()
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
            if (!completeGattSetup(gatt)) return
            val context = Applic.app
            if (context != null) {
                sink.reloadFromPersistence()
                updateInterval = FutanPersistence.getUpdateInterval(context)
            }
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
                cancelWriteTimeoutLocked()
                txGeneration++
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
        Log.i(TAG, "t=${System.currentTimeMillis()} notify ${characteristic.uuid} size=${data?.size ?: -1}")
        if (stopped || mBluetoothGatt !== gatt) return
        if (data == null) return
        val fromAuth = characteristic.uuid == FutanProtocol.AUTH_NOTIFY_UUID
        val packet = FutanProtocol.parseNotification(data, fromAuth = fromAuth) ?: run {
            Log.w(TAG, "t=${System.currentTimeMillis()} notify ${characteristic.uuid} not parsed")
            return
        }
        Log.i(TAG, "t=${System.currentTimeMillis()} packet=${summarizePacket(packet)}")
        val current = session ?: return
        handler.post {
            // A late notification must not touch the link that replaced it: its AuthFailed
            // would stop the retry the replacement was started for.
            if (stopped || mBluetoothGatt !== gatt || session !== current) return@post
            if (packet is FutanProtocol.Packet.History && packet.last) {
                cancelHistoryResponseTimeout()
            }
            execute(current.onPacket(packet))
            if (packet is FutanProtocol.Packet.History && !packet.last &&
                !stopped && mBluetoothGatt === gatt && session === current && current.historyInFlight
            ) {
                armHistoryResponseTimeout(gatt, current)
            }
        }
    }

    private fun execute(actions: List<FutanSession.Action>) {
        if (stopped) return
        actions.forEach { action ->
            when (action) {
                is FutanSession.Action.Write -> {
                    if (action.target == FutanSession.Target.AUTH) Log.i(TAG, "t=${System.currentTimeMillis()} writing auth command")
                    val gatt = mBluetoothGatt
                    val current = session
                    if (gatt != null && current != null &&
                        (action.target == FutanSession.Target.AUTH ||
                            (action.target == FutanSession.Target.SETTINGS && !historyCompleted))
                    ) {
                        armHandshakeResponseTimeout(gatt, current)
                    }
                    enqueue(action.bytes, action.target)
                }
                is FutanSession.Action.RequestHistory -> {
                    cancelHandshakeResponseTimeout()
                    val gatt = mBluetoothGatt
                    val current = session
                    if (gatt != null && current != null) {
                        armHistoryResponseTimeout(gatt, current)
                    }
                    enqueue(
                        FutanProtocol.historyRequest(action.start, action.count),
                        FutanSession.Target.HISTORY,
                    )
                }
                is FutanSession.Action.Record -> {
                    val nowMs = System.currentTimeMillis()
                    if (!action.isHistory) {
                        subCurrentScheduler.onLiveRealtimeAnchor(nowMs)
                    }
                    val beforeProcessed = sink.processedOrder()
                    val accepted = sink.onRecord(FutanRawRecord(action.value, action.isHistory))
                    if (accepted && !action.isHistory) {
                        markLocalReadingAccepted(action.value.timestampMs)
                    }
                    val drainedLive = sink.drainPublishedLiveTimestamps()
                    drainedLive.forEach { markLocalReadingAccepted(it) }
                    if (!action.isHistory && historyCompleted) {
                        scheduleSubCurrentPolling(ignorePreviousCadence = false, nowMs = nowMs)
                    }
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
                FutanSession.Action.Authorized -> {
                    connectionStatus = ManagedSensorStatusText.get(R.string.status_connected, "Connected")
                    UiRefreshBus.requestStatusRefresh()
                }
                FutanSession.Action.AuthRejected -> {
                    cancelHandshakeResponseTimeout()
                    cancelHistoryResponseTimeout()
                    authRejected = true
                    mBluetoothGatt?.let { runCatching { it.disconnect() } }
                    UiRefreshBus.requestStatusRefresh()
                }
                FutanSession.Action.HistoryTimeout -> {
                    mBluetoothGatt?.let { retireTimedOutGatt(it, "history response timeout") }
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
                    handler.removeCallbacks(subCurrentTimeoutRunnable)
                    subCurrentInFlight = false
                    subCurrentSentAtMs = 0L
                    val phaseMs = subCurrentScheduler.phaseRelativeToGridMs(nowMs)
                    val offsetBefore = subCurrentScheduler.currentPhaseOffsetMs()
                    val phaseAdjusted = subCurrentScheduler.onSampleResponse(nowMs, action.sample.glucoseAdc)
                    if (updateInterval.requiresSubCurrentPolling) {
                        sink.onCurrentSample(action.sample, nowMs, phaseMs, offsetBefore)
                        if (phaseAdjusted) {
                            Log.i(
                                TAG,
                                "subCurrent phase adjusted rawAdc=${action.sample.glucoseAdc} " +
                                    "phaseMs=$phaseMs nextOffsetMs=${subCurrentScheduler.currentPhaseOffsetMs()}",
                            )
                            scheduleSubCurrentPolling(ignorePreviousCadence = false, nowMs = nowMs)
                        }
                    }
                }
                FutanSession.Action.HistoryComplete -> {
                    val completedSession = session
                    cancelHandshakeResponseTimeout()
                    cancelHistoryResponseTimeout()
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
                    synchronized(this) {
                        if (completedSession != null && session === completedSession && mBluetoothGatt != null &&
                            !stopped && !stop && !paused
                        ) {
                            historyCompleted = true
                            // Subscriptions alone are not progress for an auth/history timeout.
                            failedAttempts = 0
                            exhaustedBursts = 0
                            reconnectCooldownUntilMs = 0L
                        }
                    }
                    scheduleSubCurrentPolling(ignorePreviousCadence = false)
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
        val generation = synchronized(txLock) {
            txInFlight = true
            cancelWriteTimeoutLocked()
            ++txGeneration
        }
        characteristic.value = bytes
        if (gatt.writeCharacteristic(characteristic)) {
            synchronized(txLock) {
                if (!stopped && mBluetoothGatt === gatt && txInFlight && txGeneration == generation) {
                    armWriteTimeoutLocked(gatt, generation)
                }
            }
            return
        }
        if (attempt < MAX_WRITE_RETRIES) {
            Log.w(TAG, "writeCharacteristic busy; retrying ${attempt + 1}/$MAX_WRITE_RETRIES")
            handler.postDelayed(
                {
                    synchronized(txLock) {
                        if (stopped || mBluetoothGatt !== gatt || !txInFlight || txGeneration != generation) {
                            return@synchronized
                        }
                        writeNow(bytes, target, attempt + 1)
                    }
                },
                WRITE_RETRY_DELAY_MS,
            )
            return
        }
        Log.w(TAG, "writeCharacteristic failed after $MAX_WRITE_RETRIES retries; disconnecting")
        synchronized(txLock) {
            cancelWriteTimeoutLocked()
            txGeneration++
            txQueue.clear()
            txInFlight = false
        }
        runCatching { gatt.disconnect() }
    }

    private fun armWriteTimeoutLocked(gatt: BluetoothGatt, generation: Long) {
        cancelWriteTimeoutLocked()
        val timeout = Runnable { onWriteCompletionTimeout(gatt, generation) }
        writeTimeoutRunnable = timeout
        handler.postDelayed(timeout, WRITE_COMPLETION_TIMEOUT_MS)
    }

    private fun cancelWriteTimeoutLocked() {
        writeTimeoutRunnable?.let { handler.removeCallbacks(it) }
        writeTimeoutRunnable = null
    }

    private fun onWriteCompletionTimeout(gatt: BluetoothGatt, generation: Long) {
        val timedOut = synchronized(txLock) {
            if (stopped || mBluetoothGatt !== gatt || !txInFlight || txGeneration != generation) {
                false
            } else {
                writeTimeoutRunnable = null
                txGeneration++
                txQueue.clear()
                txInFlight = false
                true
            }
        }
        if (!timedOut) return
        retireTimedOutGatt(gatt, "write completion timeout after ${WRITE_COMPLETION_TIMEOUT_MS}ms")
    }

    private fun armHandshakeResponseTimeout(gatt: BluetoothGatt, current: FutanSession) {
        cancelHandshakeResponseTimeout()
        val generation = ++handshakeTimeoutGeneration
        val timeout = Runnable { onHandshakeResponseTimeout(gatt, current, generation) }
        handshakeTimeoutRunnable = timeout
        handler.postDelayed(timeout, HANDSHAKE_RESPONSE_TIMEOUT_MS)
    }

    private fun cancelHandshakeResponseTimeout() {
        handshakeTimeoutRunnable?.let { handler.removeCallbacks(it) }
        handshakeTimeoutRunnable = null
        handshakeTimeoutGeneration++
    }

    private fun onHandshakeResponseTimeout(gatt: BluetoothGatt, current: FutanSession, generation: Long) {
        if (stopped || mBluetoothGatt !== gatt || session !== current ||
            handshakeTimeoutGeneration != generation || historyCompleted
        ) {
            return
        }
        handshakeTimeoutRunnable = null
        handshakeTimeoutGeneration++
        retireTimedOutGatt(gatt, "handshake/settings response timeout after ${HANDSHAKE_RESPONSE_TIMEOUT_MS}ms")
    }

    private fun armHistoryResponseTimeout(gatt: BluetoothGatt, current: FutanSession) {
        cancelHistoryResponseTimeout()
        val generation = ++historyTimeoutGeneration
        val timeout = Runnable { onHistoryResponseTimeout(gatt, current, generation) }
        historyTimeoutRunnable = timeout
        handler.postDelayed(timeout, HISTORY_RESPONSE_TIMEOUT_MS)
    }

    private fun cancelHistoryResponseTimeout() {
        historyTimeoutRunnable?.let { handler.removeCallbacks(it) }
        historyTimeoutRunnable = null
        historyTimeoutGeneration++
    }

    @Synchronized
    private fun onHistoryResponseTimeout(gatt: BluetoothGatt, current: FutanSession, generation: Long) {
        if (stopped || mBluetoothGatt !== gatt || session !== current ||
            historyTimeoutGeneration != generation || !current.historyInFlight
        ) {
            return
        }
        historyTimeoutRunnable = null
        historyTimeoutGeneration++
        Log.w(TAG, "history response timeout after ${HISTORY_RESPONSE_TIMEOUT_MS}ms")
        execute(current.onHistoryResponseTimeout())
    }

    private fun writeNow(entry: Pair<ByteArray, FutanSession.Target>) = writeNow(entry.first, entry.second)

    private fun scheduleSubCurrentPolling(
        ignorePreviousCadence: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        logSchedule: Boolean = true,
    ) {
        handler.removeCallbacks(subCurrentPollRunnable)
        val interval = updateInterval
        if (!interval.requiresSubCurrentPolling) {
            if (logSchedule) Log.i(TAG, "subCurrent polling disabled (interval=5m)")
            return
        }
        if (stopped || paused || stop || !linkUp || mBluetoothGatt == null || !historyCompleted) return
        val delayMs = subCurrentScheduler.nextPollDelayMs(
            nowMs = nowMs,
            interval = interval,
            ignorePreviousCadence = ignorePreviousCadence,
        )
        if (delayMs < 0L) return
        if (logSchedule) {
            Log.i(
                TAG,
                "subCurrent polling armed interval=${interval.seconds}s delayMs=$delayMs " +
                    "offsetMs=${subCurrentScheduler.currentPhaseOffsetMs()} " +
                    "phaseMs=${subCurrentScheduler.phaseRelativeToGridMs(nowMs)}",
            )
        }
        handler.postDelayed(subCurrentPollRunnable, delayMs)
    }

    private fun resetTransport() {
        cancelGattSetupTimeout()
        session = null
        subCurrentScheduler.reset()
        historyCompleted = false
        subCurrentInFlight = false
        subCurrentSentAtMs = 0L
        settingsWrite = null
        historyWrite = null
        authWrite = null
        notifyIndex = 0
        notificationsStarted = false
        cancelHandshakeResponseTimeout()
        cancelHistoryResponseTimeout()
        handler.removeCallbacksAndMessages(null)
        synchronized(txLock) {
            cancelWriteTimeoutLocked()
            txGeneration++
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
        synchronized(this) {
            failedAttempts = 0
            exhaustedBursts = 0
            reconnectCooldownUntilMs = 0L
        }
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
