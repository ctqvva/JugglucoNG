package tk.glucodata.drivers.sibionics

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.NightscoutUploadWake
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorStatusText
import tk.glucodata.drivers.ManagedSensorCurrentSnapshot
import tk.glucodata.drivers.ManagedSensorMaintenanceDriver
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.ManagedSensorViewModeStore

/**
 * Managed driver for the Sibionics GS1 Pro (China), following the
 * established Sibionics lifecycle: identity-verified connection, V3
 * authentication, clock-gated activation, history acquisition with
 * cursor recovery, Room history + native mirror, current snapshot
 * and (once validated) the standard live path. Every decoded field
 * stays in the connection log for hardware validation.
 *
 * Validation gate: while [SibionicsRegistry.isGs1ProValidated] is
 * false (default), valid readings reach on-device presentation only
 * (dashboard/cards/graphs/history) — the native shell carries the
 * per-sensor no-external-output flag and nothing is live-published,
 * so unvalidated readings reach neither alarms/AID nor external
 * integrations. Opening the gate enables the standard paths.
 * Temperature/activation safeguards follow the GS3 EU clock-gated policy
 * (see docs/sibionics-gs1pro-protocol.md §12). Forwarded field is the
 * display field (GS3 EU practice); traces settle cadence/flags [hw].
 */
@SuppressLint("MissingPermission")
class SibionicsGs1ProBleManager(
    serial: String,
    dataptr: Long,
) : SuperGattCallback(serial, dataptr, SibionicsConstants.SENSOR_GEN),
    ManagedBluetoothSensorDriver,
    ManagedSensorMaintenanceDriver {

    private enum class Phase {
        IDLE, CONNECTING, DISCOVERING, READING_INFO, ENABLING_NOTIFY, HANDSHAKE, STREAMING, ERROR,
    }

    companion object {
        private const val TAG = SibionicsConstants.TAG
        private const val RECONNECT_DELAY_MS = 8_000L
        private const val FAILED_RECONNECT_DELAY_MS = 60_000L
        private const val DISCOVERY_RETRY_MS = 3_000L
        private const val DISCOVERY_MAX_RETRIES = 2
        private const val WRITE_CALLBACK_TIMEOUT_MS = 4_000L
        private const val WRITE_RETRY_DELAY_MS = 120L
        private const val WRITE_RETRY_MAX_ATTEMPTS = 25
        private const val INFO_READ_TIMEOUT_MS = 4_000L
        private const val AUTH_STEP_TIMEOUT_MS = 5_000L
        private const val HANDSHAKE_STEP_TIMEOUT_MS = 15_000L
        private const val STALE_DATA_CHECK_MS = 90_000L
        private const val LIVE_PAGE_GAP_MS = 75_000L
        private const val STALE_DATA_DISCONNECT_MS = 180_000L
        private const val LINK_WATCHDOG_MS = 180_000L
        private const val RECORD_INTERVAL_MS = 60_000L
        private const val MAX_FUTURE_DRIFT_MS = 2L * 60L * 60L * 1000L
        private const val NATIVE_STREAM_CAPACITY_MINUTES = 21 * 24 * 60
        private const val CONNECT_CALLBACK_TIMEOUT_MS = 20_000L
        private const val HIGH_PRIORITY_MAX_MS = 3_000L
        private const val PRIORITY_SETTLE_DELAY_MS = 500L
        private val UUID_BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val UUID_BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        private val UUID_DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        private val UUID_MODEL_NUMBER = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
        private val UUID_SERIAL_NUMBER = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
    }

    @Volatile private var record: SibionicsRegistry.SensorRecord? = null
    @Volatile private var retiredGatt: BluetoothGatt? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var session: SibionicsGs1ProSession? = null
    private var phase = Phase.IDLE
    private var discoveryRetries = 0
    private var connectionPrioritySettled = false
    private var highPriorityCapArmed = false
    @Volatile private var mtu = 23
    @Volatile private var lastFailure: String = ""
    @Volatile private var lastFrameMs: Long = 0L
    @Volatile private var lastPageMs: Long = 0L
    @Volatile private var preserveResumeStateOnRemoval: Boolean = false
    @Volatile private var incompatibleAddress: String? = null

    private val handlerThread = HandlerThread("SibionicsGs1Pro-$serial").also { it.start() }
    private val handler = Handler(handlerThread.looper)

    private var userId: String = ""
    private var sensCode: ByteArray? = null
    private var expectedSerial: String? = null
    private var pendingAddress: String? = null
    @Volatile private var matchedViaIdentity: Boolean = false
    /** Positively identified on this connection (see startHandshake); storage is gated on it. */
    @Volatile private var identityVerifiedForStorage: Boolean = false
    @Volatile private var activationAnchorMs: Long = 0L
    @Volatile private var latestReadingTimeMs: Long = 0L
    @Volatile private var latestGlucoseMgdl: Float = Float.NaN
    @Volatile private var latestRawMgdl: Float = Float.NaN
    @Volatile private var latestHasRaw: Boolean = false
    @Volatile private var latestRawIndex: Int = -1
    @Volatile private var latestRateMgdlPerMin: Float = Float.NaN
    @Volatile private var latestIndex: Int = -1
    @Volatile private var lastBatteryPercent: Int = -1
    /** Lane validity + decided-progress policy (see its KDoc). Rebuilt at
     *  restore from the persisted watermark/first-display prefs. */
    private var storagePolicy = SibionicsGs1ProStoragePolicy()
    private var lastPersistedProgress: SibionicsRegistry.Gs1ProProgress? = null
    /** True while records are held uncommitted because the phone clock makes
     *  their sensor-clock timestamps look future-dated (rollback). Cleared
     *  when a page stores cleanly again (reconnect re-fetches the gap). */
    @Volatile private var driftBlocked: Boolean = false
    private var nativeShellStartSec: Long = 0L
    private val mirrorLock = Any()
    private val storeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SibionicsGs1Pro-store")
    }
    /** Bumped per handshake; store tasks from older generations are dropped,
     *  and a failed generation blocks later pages so no successful page can
     *  advance the cursor past an earlier failed one. */
    @Volatile private var sessionGeneration: Int = 0
    @Volatile private var failedGeneration: Int = -1
    private val storeLock = Any()
    private var addressAtRestore: String? = null
    private var readSerial: String? = null
    private var readModel: String? = null

    /**
     * Re-read the whole setup record by its current canonical id. Called at
     * restore, at setup refresh (a label scanned after Bluetooth-only setup),
     * and again at handshake — so a sensitivity token or serial saved after
     * this callback was created (possibly under a retyped canonical id) is
     * used instead of stale fields keyed by this callback's original id.
     */
    fun refreshSetupRecord(context: Context) {
        val oldSens = sensCode
        val oldSerial = expectedSerial
        val oldUserId = userId
        val rec = SibionicsRegistry.findRecord(context, SerialNumber)
        if (rec != null) record = rec
        val canonicalId = rec?.sensorId ?: SerialNumber
        expectedSerial = SibionicsRegistry.loadGs1ProSerial(context, canonicalId)
        val resolvedSens = SibionicsRegistry.loadGs1ProSensCode(context, canonicalId)
            ?.let { SibionicsV3Protocol.sensCodeBytes(it) }
        if (sensCode.contentEquals(resolvedSens) != true) {
            sensCode = resolvedSens
            Log.i(TAG, "sens code refreshed present=${resolvedSens != null} serial=$SerialNumber")
        }
        val storedUserId = SibionicsRegistry.loadGs1ProUserId(context, canonicalId)
        if (storedUserId != null && storedUserId != userId) {
            userId = storedUserId
            SibionicsRegistry.saveGs1ProUserId(context, SerialNumber, storedUserId)
            Log.i(TAG, "binding identity refreshed from current record serial=$SerialNumber")
        }
        // A live session was constructed with the previous values; if setup
        // materially changed while connected (e.g. a label scanned after
        // Bluetooth-only setup), restart the connection so the next handshake
        // uses them. Cursor and binding identity persist in prefs, so the
        // restarted session resumes where this one left off.
        if (session != null &&
            (phase == Phase.HANDSHAKE || phase == Phase.STREAMING) &&
            SibionicsGs1ProSession.activationSetupChanged(
                oldSens, sensCode, oldSerial, expectedSerial, oldUserId, userId,
            )
        ) {
            handler.post {
                if (!stop && session != null &&
                    (phase == Phase.HANDSHAKE || phase == Phase.STREAMING)
                ) {
                    Log.i(TAG, "setup changed; restarting session serial=$SerialNumber")
                    reconnectNow("setup changed", 0L)
                }
            }
        }
    }
    private var sessionKey: ByteArray? = null
    private var sessionKeys: List<Pair<String, ByteArray>> = emptyList()
    private var infoReadsRemaining = 0
    private val pendingInfoReads = ArrayDeque<BluetoothGattCharacteristic>()

    private class PendingWrite(
        val bytes: ByteArray,
        val label: String,
        val sensitive: Boolean,
        val offset: Int = 0,
    )

    private val writeQueue = ArrayDeque<PendingWrite>()
    private val writeLock = Any()
    private var writeInFlight = false
    private var writeAttempts = 0

    private var viewModeValue: Int = ManagedSensorViewModeStore.read(Applic.app, serial, 0)

    override var viewMode: Int
        get() = viewModeValue
        set(value) {
            val normalized = ManagedSensorViewModeStore.sanitize(value)
            viewModeValue = normalized
            ManagedSensorViewModeStore.write(Applic.app, SerialNumber, normalized)
            syncNativeViewMode()
        }

    fun restoreFromPersistence(context: Context) {
        val restored = SibionicsRegistry.findRecord(context, SerialNumber)
        record = restored
        restored?.let { mActiveDeviceAddress = it.address.ifBlank { null } }
        val storedUserId = SibionicsRegistry.loadGs1ProUserId(context, SerialNumber)
        userId = storedUserId ?: generateUserId().also {
            SibionicsRegistry.saveGs1ProUserId(context, SerialNumber, it)
        }
        // Sensitivity only ever comes from the (240) field of a scanned UDI
        // label, persisted at setup with its provenance (see Registry). Name-
        // derived short codes are never treated as a sensitivity code.
        refreshSetupRecord(context)
        addressAtRestore = restored?.address?.takeIf { it.isNotBlank() }
        activationAnchorMs = SibionicsRegistry.loadGs1ProAnchorSec(context, SerialNumber) * 1000L
        val progress = SibionicsRegistry.loadGs1ProProgress(context, SerialNumber)
        lastPersistedProgress = progress
        storagePolicy = SibionicsGs1ProStoragePolicy(
            initialWatermark = progress.watermark,
            seededAnchors = progress.anchor?.let { mapOf(it) } ?: emptyMap(),
            seededPendingRevisions = progress.pendingRevisions.mapValues { (index, pair) ->
                SibionicsGs1ProStoragePolicy.Decision(index, pair.first, pair.second, 0f)
            },
        )
        viewModeValue = ManagedSensorViewModeStore.read(context, SerialNumber, viewModeValue)
        syncNativeViewMode()
        SibionicsRegistry.loadGs1ProLatestReading(context, SerialNumber).let { latest ->
            if (latest.timeMs > 0L && latest.autoMgdl.isFinite() && latest.autoMgdl > 0f) {
                latestReadingTimeMs = latest.timeMs
                latestGlucoseMgdl = latest.autoMgdl
                latestIndex = latest.autoIndex
                if (latest.rawMgdl.isFinite() && latest.rawMgdl > 0f && latest.rawIndex >= 0) {
                    latestRawMgdl = latest.rawMgdl
                    latestHasRaw = true
                    latestRawIndex = latest.rawIndex
                }
            }
        }
        // Bounded registration candidates, tried CN first (this is a CN-market
        // sensor), then EU, then PLAIN with the CN key (session-side order).
        val cnKey = SibionicsV3Protocol.deriveSessionKey(
            SibionicsConstants.Variant.GS1PRO_CN.registrationKeyHex,
            SibionicsConstants.Variant.GS1PRO_CN.appId,
        )
        val euKey = SibionicsV3Protocol.deriveSessionKey(
            SibionicsConstants.Variant.EU.registrationKeyHex,
            SibionicsConstants.Variant.EU.appId,
        )
        sessionKeys = listOfNotNull(
            cnKey?.let { "cn" to it },
            euKey?.let { "eu" to it },
        )
        sessionKey = cnKey
        Log.i(
            TAG,
            "restored gs1pro userIdPresent=${userId.isNotEmpty()} sens=${sensCode != null} " +
                "shortCode=${restored?.shortCode.orEmpty()} " +
                "sessionKey=${sessionKey != null} address=$mActiveDeviceAddress serial=$SerialNumber",
        )
        constatstatusstr = disconnectedStatus()
    }

    private fun generateUserId(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        var value = 0UL
        for (byte in bytes) value = (value shl 8) or byte.toUByte().toULong()
        return value.toString()
    }

    // ---- ManagedBluetoothSensorDriver ----

    override fun getService(): UUID = SibionicsConstants.SERVICE_FF30

    override fun canConnectWithoutDataptr(): Boolean = true

    override fun hasNativeSensorBacking(): Boolean = false

    override fun shouldUseNativeHistorySync(): Boolean = false

    override fun managesLiveRoomStorage(): Boolean = false

    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false

    override fun isManagedOutsideNativeActiveSet(): Boolean = true

    override fun shouldShowSearchingStatusWhenIdle(): Boolean = true

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        SibionicsConstants.matchesId(SerialNumber, sensorId) ||
            record?.matchesId(sensorId) == true ||
            SibionicsRegistry.findRecord(Applic.app, sensorId)?.matchesId(SerialNumber) == true

    override fun mygetDeviceName(): String =
        SibionicsConstants.stripManagedPrefix(
            record?.displayName?.takeIf { it.isNotBlank() } ?: SerialNumber,
        )

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop) return false
        if (isIncompatible(knownBleAddress())) {
            phase = Phase.ERROR
            setStatus(lastFailure)
            return true
        }
        if (phase != Phase.IDLE && phase != Phase.ERROR && mBluetoothGatt != null) {
            return true
        }
        if (mActiveBluetoothDevice == null) hydrateBluetoothDeviceFromAddress()
        if (mActiveBluetoothDevice == null) {
            phase = Phase.IDLE
            return false
        }
        phase = Phase.CONNECTING
        setStatus(connectingStatus())
        val scheduled = super.connectDevice(delayMillis)
        if (scheduled) {
            armConnectCallbackTimeout(delayMillis)
        } else if (phase == Phase.CONNECTING) {
            phase = Phase.IDLE
        }
        return scheduled
    }

    @Synchronized
    override fun softDisconnect() {
        stop = true
        handler.removeCallbacksAndMessages(null)
        resetConnectionState()
        matchedViaIdentity = false
        runCatching { mBluetoothGatt?.disconnect() }
        runCatching { mBluetoothGatt?.close() }
        mBluetoothGatt = null
        mActiveBluetoothDevice = null
        phase = Phase.IDLE
        setStatus(disconnectedStatus())
    }

    @Synchronized
    override fun softReconnect() {
        handler.removeCallbacks(reconnectRunnable)
        stop = false
        incompatibleAddress = null
        lastFailure = ""
        phase = Phase.IDLE
        connectDevice(0)
    }

    override fun onBluetoothAdapterUnavailable() {
        handler.removeCallbacks(reconnectRunnable)
        prepareForReconnect()
        constatstatusstr = Applic.getContext().getString(R.string.status_bluetooth_off)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        Log.i(TAG, "terminateManagedSensor serial=$SerialNumber wipeData=$wipeData")
        preserveResumeStateOnRemoval = !wipeData
        softDisconnect()
        Applic.app?.let {
            SibionicsRegistry.removeSensor(it, SerialNumber, preserveResumeState = preserveResumeStateOnRemoval)
        }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun removeManagedPersistence(context: Context) {
        SibionicsRegistry.removeSensor(context, SerialNumber, preserveResumeState = preserveResumeStateOnRemoval)
    }

    override fun close() {
        handler.removeCallbacksAndMessages(null)
        storeExecutor.shutdown()
        runCatching { handlerThread.quitSafely() }
        super.close()
    }

    /** Only the bound address or the recorded BLE name is ours. */
    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        val scanned = SibionicsConstants.normalizeBleAddress(address)
        if (isIncompatible(scanned)) return false
        val known = knownBleAddress()
        if (known != null && scanned != null) {
            val bound = known.equals(scanned, ignoreCase = true)
            if (bound) matchedViaIdentity = true
            return bound
        }
        val name = SibionicsConstants.normalizeBleName(deviceName)
        val bleName = SibionicsConstants.normalizeBleName(
            record?.bleName ?: SibionicsRegistry.findRecord(Applic.app, SerialNumber)?.bleName,
        )
        // Identity match only: exact recorded name, or the recorded identity as
        // a substring of the advertised name (advertised names may carry a
        // model prefix around the identity). A bare GS1P/GS1H model prefix is
        // NOT a match — it must never bind this record (and its sensitivity
        // token) to a different physical sensor. Unmatched candidates are
        // logged so field captures can confirm the advertised-name format.
        val matched = bleName.length >= 6 && name.contains(bleName, ignoreCase = true)
        if (matched) {
            matchedViaIdentity = true
            return true
        }
        // No fallback: a record whose identity cannot be derived (e.g. manual
        // serial entry with no Bluetooth selection) must never capture an
        // arbitrary nearby sensor — its readings would fill this record's
        // graph and history. Such a record connects only after the user
        // explicitly selects the device in Bluetooth setup, which records
        // its name/address for the matches above. Unmatched candidates are
        // logged for field diagnostics only.
        if (name.isNotBlank()) {
            Log.i(
                TAG,
                "gs1pro unmatched candidate name=$name address=$address serial=$SerialNumber",
            )
        }
        return false
    }

    override fun setDeviceAddress(address: String?) {
        super.setDeviceAddress(address)
        val normalized = SibionicsConstants.normalizeBleAddress(address) ?: return
        val ctx = Applic.app ?: return
        val rec = record ?: SibionicsRegistry.findRecord(ctx, SerialNumber) ?: return
        if (rec.address.equals(normalized, ignoreCase = true)) {
            pendingAddress = null
            return
        }
        // Stage only: persistence waits until identity verification passes
        // (verifyIdentityOrProceed), so an unverified candidate can never
        // capture this record's stored address.
        if (pendingAddress != normalized) {
            pendingAddress = normalized
            Log.i(
                TAG,
                "candidate address $normalized staged (persists after identity verification) " +
                    "serial=$SerialNumber",
            )
        }
    }

    private fun persistPendingAddress() {
        val pending = pendingAddress ?: return
        pendingAddress = null
        val ctx = Applic.app ?: return
        val rec = record ?: SibionicsRegistry.findRecord(ctx, SerialNumber) ?: return
        if (rec.address.equals(pending, ignoreCase = true)) return
        record = SibionicsRegistry.ensureSensorRecord(
            context = ctx,
            rawInput = rec.displayName,
            address = pending,
            displayName = rec.displayName,
            variant = rec.variant,
            shortCodeOverride = rec.shortCode,
            bleNameOverride = rec.bleName,
        )
        Log.i(TAG, "persisted verified address $pending serial=$SerialNumber")
    }

    // ---- GATT callbacks ----

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        noteFirstGattCallback("onConnectionStateChange", gatt)
        super.onConnectionStateChange(gatt, status, newState)
        handler.post { handleConnectionStateChange(gatt, status, newState) }
    }

    private fun handleConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (stop) return
        if (gatt === retiredGatt) {
            retiredGatt = null
            runCatching { gatt.close() }
            return
        }
        if (mBluetoothGatt != null && gatt !== mBluetoothGatt) {
            runCatching { gatt.close() }
            return
        }
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                handler.removeCallbacks(connectCallbackTimeoutRunnable)
                handler.removeCallbacks(reconnectRunnable)
                runCatching { gatt.requestMtu(247) }
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                gatt.device?.address?.let { setDeviceAddress(it) }
                connectTime = System.currentTimeMillis()
                resetConnectionState()
                connectionPrioritySettled = false
                highPriorityCapArmed = false
                lastFrameMs = System.currentTimeMillis()
                armLinkWatchdog()
                phase = Phase.DISCOVERING
                setStatus(connectingStatus())
                runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                handler.postDelayed({ startDiscovery(gatt) }, 250L)
                UiRefreshBus.requestStatusRefresh()
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                Log.i(TAG, "disconnected status=$status phase=$phase serial=$SerialNumber")
                handler.removeCallbacks(connectCallbackTimeoutRunnable)
                resetConnectionState()
                matchedViaIdentity = false
                phase = Phase.IDLE
                runCatching { gatt.close() }
                mBluetoothGatt = null
                mActiveBluetoothDevice = null
                setStatus(lastFailure.ifBlank { disconnectedStatus() })
                if (!stop) scheduleReconnect("disconnect status=$status")
                UiRefreshBus.requestStatusRefresh()
            }
        }
    }

    private fun startDiscovery(gatt: BluetoothGatt) {
        if (stop || gatt !== mBluetoothGatt || phase != Phase.DISCOVERING) return
        handler.removeCallbacks(discoveryRetryRunnable)
        handler.postDelayed(discoveryRetryRunnable, DISCOVERY_RETRY_MS)
        if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
            Log.w(TAG, "discoverServices refused serial=$SerialNumber")
        }
    }

    private val discoveryRetryRunnable = Runnable {
        val gatt = mBluetoothGatt ?: return@Runnable
        if (phase != Phase.DISCOVERING) return@Runnable
        if (discoveryRetries < DISCOVERY_MAX_RETRIES) {
            discoveryRetries++
            Log.w(TAG, "service discovery retry $discoveryRetries serial=$SerialNumber")
            startDiscovery(gatt)
        } else {
            Log.w(TAG, "service discovery failed; disconnecting serial=$SerialNumber")
            reconnectNow("service discovery failed")
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (!isCurrentGatt(gatt)) return
        handler.post { handleServicesDiscovered(gatt, status) }
    }

    private fun handleServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (stop || gatt !== mBluetoothGatt || phase != Phase.DISCOVERING) return
        val service = if (status == BluetoothGatt.GATT_SUCCESS) gatt.getService(SibionicsConstants.SERVICE_FF30) else null
        notifyChar = service?.getCharacteristic(SibionicsConstants.CHAR_NOTIFY_FF31)
        writeChar = service?.getCharacteristic(SibionicsConstants.CHAR_WRITE_FF32)
        if (notifyChar == null || writeChar == null) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                rejectIncompatibleDevice(gatt, if (service == null) "FF30 missing" else "FF31/FF32 missing")
            } else {
                Log.w(TAG, "service discovery status=$status serial=$SerialNumber")
            }
            return
        }
        handler.removeCallbacks(discoveryRetryRunnable)
        // Diagnostics only: log model/serial strings; identity for auth is the BLE
        // address (vendor E5 semantics), never these values, in this build.
        val infoService = gatt.getService(UUID_DEVICE_INFO)
        val modelChar = infoService?.getCharacteristic(UUID_MODEL_NUMBER)
        val serialChar = infoService?.getCharacteristic(UUID_SERIAL_NUMBER)
        val batteryChar = gatt.getService(UUID_BATTERY_SERVICE)
            ?.getCharacteristic(UUID_BATTERY_LEVEL)
        val queue = listOfNotNull(modelChar, serialChar, batteryChar)
        if (queue.isNotEmpty()) {
            phase = Phase.READING_INFO
            pendingInfoReads.clear()
            pendingInfoReads.addAll(queue)
            infoReadsRemaining = queue.size
            Log.i(
                TAG,
                "device info model=${modelChar != null} serial=${serialChar != null} " +
                    "battery=${batteryChar != null} serial=$SerialNumber",
            )
            handler.postDelayed(infoReadTimeoutRunnable, INFO_READ_TIMEOUT_MS)
            queue.firstOrNull()?.let { runCatching { gatt.readCharacteristic(it) } }
        } else {
            enableNotifications(gatt)
        }
    }

    private fun rejectIncompatibleDevice(gatt: BluetoothGatt, reason: String) {
        val address = SibionicsConstants.normalizeBleAddress(gatt.device?.address) ?: knownBleAddress()
        incompatibleAddress = address
        lastFailure = "Not a Sibionics GS1 Pro sensor ($reason)"
        Log.w(TAG, "rejecting $address: $reason; not reconnecting serial=$SerialNumber")
        handler.removeCallbacks(reconnectRunnable)
        prepareForReconnect()
        phase = Phase.ERROR
        setStatus(lastFailure)
    }

    private fun isIncompatible(address: String?): Boolean {
        val rejected = incompatibleAddress ?: return false
        return SibionicsConstants.normalizeBleAddress(address)?.equals(rejected, ignoreCase = true) == true
    }

    private val infoReadTimeoutRunnable = Runnable {
        if (phase == Phase.READING_INFO) {
            Log.w(TAG, "device info read timed out; continuing serial=$SerialNumber")
            val gatt = mBluetoothGatt ?: return@Runnable
            verifyIdentityOrProceed(gatt)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        handleCharacteristicRead(gatt, characteristic, characteristic.value ?: ByteArray(0), status)
    }

    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int,
    ) {
        handleCharacteristicRead(gatt, characteristic, value, status)
    }

    private fun handleCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int,
    ) {
        if (characteristic.uuid != UUID_MODEL_NUMBER && characteristic.uuid != UUID_SERIAL_NUMBER &&
            characteristic.uuid != UUID_BATTERY_LEVEL
        ) {
            return
        }
        if (!isCurrentGatt(gatt)) return
        val snapshot = value.copyOf()
        handler.post {
            if (gatt !== mBluetoothGatt || phase != Phase.READING_INFO) return@post
            val text = snapshot.toString(Charsets.UTF_8).trim { it <= ' ' }
            if (characteristic.uuid == UUID_SERIAL_NUMBER && text.isNotEmpty()) {
                readSerial = text
            }
            if (characteristic.uuid == UUID_MODEL_NUMBER && text.isNotEmpty()) {
                readModel = text
            }
            Log.i(
                TAG,
                "device info ${characteristic.uuid} status=$status text='$text' " +
                    "hex=${SibionicsProtocol.toHex(snapshot)} serial=$SerialNumber",
            )
            if (characteristic.uuid == UUID_BATTERY_LEVEL && snapshot.isNotEmpty()) {
                lastBatteryPercent = snapshot[0].toInt() and 0xFF
                Log.i(TAG, "battery level=$lastBatteryPercent% serial=$SerialNumber")
            }
            infoReadsRemaining--
            pendingInfoReads.remove(characteristic)
            val next = pendingInfoReads.peekFirst()
            if (next != null && infoReadsRemaining > 0 &&
                runCatching { gatt.readCharacteristic(next) }.getOrDefault(false)
            ) {
                return@post
            }
            handler.removeCallbacks(infoReadTimeoutRunnable)
            verifyIdentityOrProceed(gatt)
        }
    }

    /**
     * Identity evidence, reconciled with hardware: the advertised name carries
     * the QR-derived identity (D22605TV9X), 0x2A24 reports GS1p-…, and 0x2A25
     * reports the protocol-order MAC (reversed BLE address) — NOT the UDI (21)
     * serial. Verification therefore uses name match + model prefix + protocol
     * MAC consistency; the (21) comparison is kept only as a diagnostic.
     * Mismatched serial representations proceed unverified (diagnostic auth
     * and read-only acquisition allowed, but activation is withheld by the
     * session and readings are not stored);
     * only a device that matches nothing and is not even a GS1P/GS1H model is
     * rejected outright.
     */
    private fun protocolMacFormatted(address: String?): String? {
        val bytes = SibionicsV3Protocol.macStringToProtocolBytes(address ?: return null)
        if (bytes.all { it == 0xFF.toByte() }) return null
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }

    private fun modelIsGs1Pro(): Boolean {
        val model = readModel?.uppercase(java.util.Locale.US).orEmpty()
        return model.startsWith("GS1P") || model.startsWith("GS1H")
    }

    private fun deviceSerialMatchesProtocolMac(): Boolean {
        val expected = protocolMacFormatted(knownBleAddress()) ?: return false
        val read = readSerial?.let { SibionicsConstants.normalizeBleName(it) }.orEmpty()
        return read.isNotEmpty() && read.equals(expected.replace(":", ""), ignoreCase = true)
    }

    /** Persisted record address only — never mActiveDeviceAddress, which the
     *  superclass sets to whatever just connected. */
    private fun boundRecordAddress(): String? =
        SibionicsConstants.normalizeBleAddress(record?.address)
            ?: SibionicsConstants.normalizeBleAddress(
                SibionicsRegistry.findRecord(Applic.app, SerialNumber)?.address,
            )

    private fun connectedMatchesBoundAddress(connected: String?): Boolean {
        val bound = boundRecordAddress() ?: return false
        return SibionicsConstants.normalizeBleAddress(connected)
            ?.equals(bound, ignoreCase = true) == true
    }

    private fun verifyIdentityOrProceed(gatt: BluetoothGatt) {
        val connected = SibionicsConstants.normalizeBleAddress(gatt.device?.address)
        val serial21Matches = readSerial != null &&
            SibionicsRegistry.gs1ProSerialMatches(expectedSerial, readSerial)
        val macMatches = deviceSerialMatchesProtocolMac()
        val modelOk = modelIsGs1Pro()
        val boundMatches = connectedMatchesBoundAddress(connected)
        val nameMatched = matchedViaIdentity || boundMatches
        Log.i(
            TAG,
            "identity evidence: nameMatched=$nameMatched boundMatches=$boundMatches model=$readModel modelOk=$modelOk " +
                "serial21Matches=$serial21Matches macMatches=$macMatches " +
                "labelSerial=$expectedSerial deviceSerial=$readSerial address=$connected " +
                "serial=$SerialNumber",
        )
        val wrongDeviceType = readModel != null && !modelOk && !macMatches && !serial21Matches
        if (wrongDeviceType) {
            pendingAddress = null
            mActiveDeviceAddress = addressAtRestore
            rejectIncompatibleDevice(gatt, "model mismatch")
            return
        }
        // Persist the staged address only on verified identity evidence:
        // bound-address/name match plus (serial match, MAC match, or no label
        // serial to contradict). Pure candidates stay unpersisted.
        if (nameMatched && (expectedSerial == null || serial21Matches || macMatches)) {
            persistPendingAddress()
        } else {
            pendingAddress = null
            if (addressAtRestore != null) mActiveDeviceAddress = addressAtRestore
        }
        enableNotifications(gatt)
    }

    @Suppress("DEPRECATION")
    private fun enableNotifications(gatt: BluetoothGatt) {
        val ch = notifyChar ?: return reconnectNow("notify characteristic lost")
        phase = Phase.ENABLING_NOTIFY
        gatt.setCharacteristicNotification(ch, true)
        val descriptor = ch.getDescriptor(SibionicsConstants.CCCD)
        if (descriptor == null) {
            startHandshake()
            return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!runCatching { gatt.writeDescriptor(descriptor) }.getOrDefault(false)) {
            Log.w(TAG, "CCCD write refused; starting handshake anyway serial=$SerialNumber")
            startHandshake()
        } else {
            armStepTimeout("cccd", HANDSHAKE_STEP_TIMEOUT_MS)
        }
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (!isCurrentGatt(gatt)) return
        if (descriptor.characteristic?.uuid != SibionicsConstants.CHAR_NOTIFY_FF31) return
        handler.post {
            if (gatt !== mBluetoothGatt || phase != Phase.ENABLING_NOTIFY) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "CCCD write status=$status serial=$SerialNumber")
            startHandshake()
        }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (!isCurrentGatt(gatt)) return
        if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
        Log.i(TAG, "MTU changed mtu=$mtu status=$status serial=$SerialNumber")
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        if (!isCurrentGatt(gatt) || characteristic.uuid != SibionicsConstants.CHAR_WRITE_FF32) return
        handler.post {
            if (gatt !== mBluetoothGatt || !writeInFlight) return@post
            handler.removeCallbacks(writeCallbackTimeoutRunnable)
            writeInFlight = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // The frame never reached the sensor; reconnecting restarts the
                // session from the persisted cursor instead of silently losing it
                // (the session would otherwise wait on a reply that cannot come).
                Log.w(TAG, "write failed status=$status; reconnecting serial=$SerialNumber")
                reconnectNow("write failed status=$status")
                return@post
            }
            pumpWrites()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (!isCurrentGatt(gatt)) return
        if (characteristic.uuid == SibionicsConstants.CHAR_NOTIFY_FF31) {
            val bytes = characteristic.value ?: ByteArray(0)
            handler.post { handleIncoming(bytes) }
        }
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        if (!isCurrentGatt(gatt)) return
        if (characteristic.uuid == SibionicsConstants.CHAR_NOTIFY_FF31) {
            handler.post { handleIncoming(value) }
        }
    }

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean {
        val active = mBluetoothGatt
        return gatt !== retiredGatt && (active == null || gatt === active)
    }

    // ---- handshake / session driving ----

    private fun startHandshake() {
        if (phase == Phase.HANDSHAKE || phase == Phase.STREAMING) return
        Applic.app?.let { refreshSetupRecord(it) }
        handler.removeCallbacks(stepTimeoutRunnable)
        val address = knownBleAddress()
        if (address == null || sessionKeys.isEmpty()) {
            lastFailure = "GS1 Pro identity/session key unavailable"
            Log.w(TAG, "no BLE address or session key; not handshaking serial=$SerialNumber")
            phase = Phase.ERROR
            setStatus(lastFailure)
            scheduleReconnect("identity unavailable", FAILED_RECONNECT_DELAY_MS)
            return
        }
        val macProtocol = SibionicsV3Protocol.macStringToProtocolBytes(address)
        if (macProtocol.all { it == 0xFF.toByte() }) {
            lastFailure = "GS1 Pro identity unavailable"
            Log.w(TAG, "invalid identity MAC from address=$address; not handshaking")
            phase = Phase.ERROR
            setStatus(lastFailure)
            scheduleReconnect("identity unavailable", FAILED_RECONNECT_DELAY_MS)
            return
        }
        lastFailure = ""
        val cursor = synchronized(storeLock) { storagePolicy.watermark }
        // Verified = explicit user selection with no label serial to contradict,
        // a matched device serial, or a QR-scanned sensitivity token on a
        // name/address-matched connection (explicit user confirmation of this
        // physical sensor). Serial representation differences alone (hardware
        // finding) no longer block activation in that last case.
        val serialMatches = readSerial != null &&
            SibionicsRegistry.gs1ProSerialMatches(expectedSerial, readSerial)
        // Verified = name/address-matched connection plus any of: no label
        // serial to contradict (explicit Bluetooth selection), UDI (21) serial
        // matched by the device read, or protocol-MAC consistency with the
        // 0x2A25 read (hardware: 0x2A25 carries the reversed MAC, not (21)).
        // Communication is allowed either way; activation is not.
        val connectedAddress = mBluetoothGatt?.device?.address ?: mActiveBluetoothDevice?.address
        val identityVerified = (matchedViaIdentity || connectedMatchesBoundAddress(connectedAddress)) &&
            (expectedSerial == null || serialMatches || deviceSerialMatchesProtocolMac())
        identityVerifiedForStorage = identityVerified
        synchronized(storeLock) { sessionGeneration++ }
        val newSession = SibionicsGs1ProSession(
            macProtocol6 = macProtocol,
            sessionKeys = sessionKeys,
            userIdBytes = SibionicsV3Protocol.userIdBytes(userId),
            sensCode = sensCode,
            nowSec = { System.currentTimeMillis() / 1000L },
            initialCursor = cursor,
            identityVerified = identityVerified,
        )
        session = newSession
        phase = Phase.HANDSHAKE
        setStatus("Authenticating")
        Log.i(
            TAG,
            "handshake address=$address mac=${SibionicsProtocol.toHex(macProtocol)} " +
                "sens=${sensCode != null} identityVerified=$identityVerified cursor=$cursor mtu=$mtu serial=$SerialNumber",
        )
        apply(newSession.start())
    }

    private fun handleIncoming(bytes: ByteArray) {
        val current = session ?: return
        if (stop) return
        lastFrameMs = System.currentTimeMillis()
        armHighPriorityCap()
        Log.i(
            TAG,
            "rx ${bytes.size}B ${bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }} serial=$SerialNumber",
        )
        apply(current.onNotification(bytes))
    }

    private fun apply(actions: List<SibionicsGs1ProSession.Action>) {
        val current = session
        var sentAny = false
        for (action in actions) {
            if (action is SibionicsGs1ProSession.Action.Send) sentAny = true
            when (action) {
                is SibionicsGs1ProSession.Action.Send -> enqueueWrite(action)
                is SibionicsGs1ProSession.Action.Note ->
                    Log.i(TAG, "session: ${action.text} serial=$SerialNumber")

                is SibionicsGs1ProSession.Action.Page -> {
                    lastPageMs = System.currentTimeMillis()
                    logPage(action)
                }

                is SibionicsGs1ProSession.Action.HistoryEnded ->
                    Log.i(TAG, "history ended detail=${action.detail} serial=$SerialNumber")

                is SibionicsGs1ProSession.Action.HistoryRefused ->
                    Log.w(TAG, "history refused detail=${action.detail} serial=$SerialNumber")

                is SibionicsGs1ProSession.Action.Failed -> {
                    onSessionFailed(action.reason)
                    return
                }
            }
        }
        if (current == null || current !== session) return
        when (current.currentState) {
            SibionicsGs1ProSession.State.STREAMING -> {
                handler.removeCallbacks(stepTimeoutRunnable)
                if (phase != Phase.STREAMING) {
                    phase = Phase.STREAMING
                    lastPageMs = System.currentTimeMillis()
                    scheduleStaleDataCheck()
                    Log.i(TAG, "streaming (experimental display, no live publish) serial=$SerialNumber")
                }
                setStatus(
                    if (lastPageMs > 0L && System.currentTimeMillis() - lastPageMs <= 120_000L) {
                        connectedStatus()
                    } else {
                        waitingForDataStatus()
                    },
                )
            }

            SibionicsGs1ProSession.State.AUTH ->
                if (sentAny) armStepTimeout("auth", AUTH_STEP_TIMEOUT_MS)

            SibionicsGs1ProSession.State.CLOCK, SibionicsGs1ProSession.State.ACTIVATE ->
                if (sentAny) armStepTimeout(current.currentState.name, HANDSHAKE_STEP_TIMEOUT_MS)

            else -> Unit
        }
    }

    private fun decryptGlucoseField(value: Int): Int =
        SibionicsGs1ProStoragePolicy.decryptGlucoseField(value)

    private data class StoredReading(
        val index: Int,
        val sampleMs: Long,
        /** Auto lane: firmware display at anchor records, delta-carried
         *  decrypted current between anchors, NaN before the first anchor. */
        val autoMgdl: Float,
        /** Raw lane: decrypted current field converted to mg/dL
         *  (one-minute intermediate), NaN when implausible/warm-up. */
        val rawMgdl: Float,
        val tempC: Float,
    ) {
        val hasAuto: Boolean get() = autoMgdl.isFinite()
        val hasRaw: Boolean get() = rawMgdl.isFinite()
        /** Stored lanes: missing lane = 0 (absent). The secondary (display)
         *  lane is never populated with Auto values, and vice versa. */
        val storedAutoMgdl: Float get() = if (hasAuto) autoMgdl else 0f
        val storedRawMgdl: Float get() = if (hasRaw) rawMgdl else 0f
    }

    private fun logPage(action: SibionicsGs1ProSession.Action.Page) {
        val arrivalMs = System.currentTimeMillis()
        Log.i(
            TAG,
            "page cmd=0x${action.cmd.toString(16)} count=${action.records.size} arrivalMs=$arrivalMs " +
                "serial=$SerialNumber",
        )
        for (rec in action.records) {
            val algoU16 = decryptGlucoseField(rec.algorithmGlucose)
            val currentDecoded = decryptGlucoseField(rec.current)
            Log.i(
                TAG,
                "record idx=${rec.index} reindex=${rec.reindex} tempRaw=${rec.temp} dumpRaw=${rec.dump} " +
                    "current=${rec.current} currentDecoded=$currentDecoded display=${rec.displayGlucose} " +
                    "algorithmRaw=${rec.algorithmGlucose} " +
                    "algorithmDecoded=$algoU16 trend=${rec.trend} presentCstate=${rec.presentCstate} " +
                    "algorithmCstate=${rec.algorithmCstate} tstate=${rec.tstate} dstate=${rec.dstate} " +
                    "reserved=${rec.algorithmReserved} ce=${rec.ceVoltage} re=${rec.reVoltage} " +
                    "arrivalMs=$arrivalMs serial=$SerialNumber",
            )
        }
        storePage(action, arrivalMs)
    }

    /**
     * History path: valid display-field records (record +6) are stored to
     * Room history and mirrored into the native shell; on success the
     * newest is published through the standard live path, which the
     * validation gate holds to on-device presentation while unvalidated.
     * All three glucose fields stay in the log above for comparison.
     */
    private fun storePage(action: SibionicsGs1ProSession.Action.Page, arrivalMs: Long) {
        if (!identityVerifiedForStorage) {
            // Diagnostic read-only acquisition is allowed on unverified
            // connections (records stay in the log), but nothing is stored:
            // an unverified sensor's readings must never enter this record's
            // history or graph.
            Log.w(TAG, "page not stored: sensor identity unverified serial=$SerialNumber")
            return
        }
        if (activationAnchorMs <= 0L) {
            val anchorSec = session?.activationAnchorSec ?: 0L
            if (anchorSec > 0L) {
                activationAnchorMs = anchorSec * 1000L
                Applic.app?.let { SibionicsRegistry.saveGs1ProAnchorSec(it, SerialNumber, anchorSec) }
                Log.i(TAG, "activation anchor from sensor clock=${activationAnchorMs}ms serial=$SerialNumber")
            }
        }
        if (activationAnchorMs <= 0L) {
            // No authoritative sensor-clock anchor yet: records stay in the
            // log only. An estimated anchor must never be committed (or
            // persisted) — it would override the sensor's own activation
            // timestamp permanently once the clock answers.
            Log.w(TAG, "page not stored: no authoritative activation anchor serial=$SerialNumber")
            return
        }
        val evaluation = synchronized(storeLock) { storagePolicy.evaluate(action.records) }
        val decisions = evaluation.decisions
        // Persist decided progress + pending revisions before attempting IO:
        // a kill here must resume with revisions still owed, not lost.
        persistProgressLocked()
        // All pending revisions (just emitted plus retries from earlier
        // failed batches / previous process) ride this batch's store.
        val pendingRevisions = synchronized(storeLock) { storagePolicy.pendingRevisionDecisions() }
        val decisionIndexes = decisions.mapTo(mutableSetOf()) { it.index }
        val revisionReadings = pendingRevisions
            .filter { it.index !in decisionIndexes }
            .mapNotNull { revision ->
                val sampleMs = activationAnchorMs + revision.index * RECORD_INTERVAL_MS
                if (sampleMs <= 0L || sampleMs > arrivalMs + MAX_FUTURE_DRIFT_MS) {
                    null
                } else {
                    StoredReading(
                        index = revision.index,
                        sampleMs = sampleMs,
                        autoMgdl = revision.autoMgdl ?: Float.NaN,
                        rawMgdl = revision.rawMgdl ?: Float.NaN,
                        tempC = revision.tempC,
                    )
                }
            }
        if (revisionReadings.isNotEmpty()) {
            Log.i(TAG, "revising ${revisionReadings.size} record(s) with pending correction(s)")
        }
        val readings = ArrayList<StoredReading>(decisions.size)
        val driftDropped = ArrayList<Int>()
        for (decision in decisions) {
            val sampleMs = activationAnchorMs + decision.index * RECORD_INTERVAL_MS
            if (sampleMs <= 0L || sampleMs > arrivalMs + MAX_FUTURE_DRIFT_MS) {
                driftDropped.add(decision.index)
            } else {
                readings += StoredReading(
                    index = decision.index,
                    sampleMs = sampleMs,
                    autoMgdl = decision.autoMgdl ?: Float.NaN,
                    rawMgdl = decision.rawMgdl ?: Float.NaN,
                    tempC = decision.tempC,
                )
            }
        }
        if (driftDropped.isNotEmpty()) {
            // Phone-clock rollback (or similar) makes sensor-clock sample
            // times look future-dated. These records are neither stored nor
            // decided: the watermark stays behind them and a later session
            // re-fetches them once the phone clock is corrected. Marking
            // them processed here would permanently lose the history.
            driftBlocked = true
            Log.w(
                TAG,
                "page records not stored (phone clock?): indexes=$driftDropped " +
                    "serial=$SerialNumber",
            )
        } else if (driftBlocked && readings.isNotEmpty()) {
            driftBlocked = false
            handler.post {
                if (!stop) reconnectNow("phone clock recovered; re-fetching drift-blocked history", 0L)
            }
        }
        val skipped = action.records.size - readings.size
        if (skipped > 0) {
            Log.w(TAG, "page skipped $skipped record(s) serial=$SerialNumber")
        }
        val batchReadings = readings + revisionReadings
        if (batchReadings.isEmpty()) return
        val generation = sessionGeneration
        storeExecutor.execute {
            val readings = batchReadings
            synchronized(storeLock) {
                if (generation != sessionGeneration || failedGeneration == generation) {
                    Log.w(
                        TAG,
                        "page dropped gen=$generation current=$sessionGeneration " +
                            "failedGen=$failedGeneration serial=$SerialNumber",
                    )
                    return@execute
                }
            }
            val mirrored = mirrorIntoNative(readings)
            // The watch registers no Room bridge (it keeps no Room history),
            // so there the native mirror IS the store: requiring Room there
            // would fail every page and never advance the cursor. On mobile
            // both stores must succeed before the cursor moves.
            val roomRequired = HistoryRepositoryAccess.isRegistered()
            val storedRoom = !roomRequired || runCatching {
                HistorySyncAccess.storeSensorHistoryBatchBlocking(
                    SerialNumber,
                    LongArray(readings.size) { readings[it].sampleMs },
                    FloatArray(readings.size) { readings[it].storedAutoMgdl },
                    FloatArray(readings.size) { readings[it].storedRawMgdl },
                )
            }.getOrDefault(false)
            if (mirrored && storedRoom) {
                synchronized(storeLock) {
                    storagePolicy.commitStored(readings.map { it.index })
                    persistProgressLocked()
                }
                Log.i(
                    TAG,
                    "stored ${readings.size} reading(s) display-field mirrored=$mirrored room=$storedRoom " +
                        "serial=$SerialNumber",
                )
                readings.filter { it.hasRaw }.maxByOrNull { it.index }?.let {
                    noteRaw(it.index, it.rawMgdl)
                }
                // A revision of the currently-displayed Auto record corrects
                // the persisted snapshot and invalidates its trend (the
                // previous point is unknown after correction). No live event
                // or alarm is emitted for historical corrections.
                revisionReadings
                    .filter { it.index == latestIndex && it.hasAuto }
                    .maxByOrNull { it.index }
                    ?.let { revised ->
                        latestGlucoseMgdl = revised.autoMgdl
                        latestRateMgdlPerMin = Float.NaN
                        Applic.app?.let {
                            SibionicsRegistry.saveGs1ProLatestReading(
                                it,
                                SerialNumber,
                                SibionicsRegistry.Gs1ProLatestReading(
                                    timeMs = latestReadingTimeMs,
                                    autoMgdl = revised.autoMgdl,
                                    rawMgdl = if (latestHasRaw) latestRawMgdl else Float.NaN,
                                    autoIndex = revised.index,
                                    rawIndex = latestRawIndex,
                                ),
                            )
                        }
                    }
                // Live publication follows fresh Auto records only: recovered
                // history populates history/snapshot without publishing stale
                // measurements as live data.
                val newestAuto = readings.filter { it.hasAuto }.maxByOrNull { it.index }
                if (newestAuto != null &&
                    SibionicsGs1ProStoragePolicy.isFreshForLivePublish(newestAuto.sampleMs, arrivalMs)
                ) {
                    handler.post { publishLiveReading(newestAuto) }
                }
            } else {
                // Block this generation: later pages must not advance the
                // cursor past this failed one. Cursor stays at the persisted
                // index; the restarted session re-requests from there.
                synchronized(storeLock) {
                    if (generation == sessionGeneration) failedGeneration = generation
                }
                Log.e(
                    TAG,
                    "storage incomplete mirrored=$mirrored room=$storedRoom; cursor not advanced " +
                        "serial=$SerialNumber",
                )
                handler.post {
                    if (!stop) {
                        reconnectNow(
                            "history storage failed mirrored=$mirrored room=$storedRoom",
                            FAILED_RECONNECT_DELAY_MS,
                        )
                    }
                }
            }
        }
    }

    /**
     * Explicit validation gate for external publication. Closed (default)
     * while readings are unvalidated: on-device presentation (snapshot,
     * native graph mirror, Room history) works normally, but nothing is
     * live-published to alarms/broadcasts/outbound/AID and the native
     * no-external-output flag stays set. Opening the gate (after hardware
     * validation) enables the standard paths with no further changes.
     */
    private fun validationGateOpen(): Boolean =
        Applic.app?.let { SibionicsRegistry.isGs1ProValidated(it, SerialNumber) } ?: false

    private fun toDisplay(mgdl: Float): Float =
        if (Applic.unit == 1) mgdl / SibionicsConstants.MGDL_PER_MMOLL else mgdl

    /**
     * Persist the floor anchor at the watermark when it advanced beyond
     * the last persisted index. Persisting only that anchor is sufficient:
     * later anchors are re-discovered in index order after a restart, and
     * records before the watermark were already revised in-session when
     * their anchors landed. Caller holds storeLock (or enters it here).
     */
    /**
     * Persist decided progress (watermark + floor anchor + pending
     * revisions) in one prefs transaction when it changed, so process
     * death can never leave watermark/anchor/revisions divergent.
     */
    private fun persistProgressLocked() {
        synchronized(storeLock) {
            val progress = SibionicsRegistry.Gs1ProProgress(
                watermark = storagePolicy.watermark,
                anchor = storagePolicy.persistableAnchor(),
                pendingRevisions = storagePolicy.pendingRevisions.mapValues {
                    it.value.autoMgdl to it.value.rawMgdl
                },
            )
            if (progress != lastPersistedProgress) {
                lastPersistedProgress = progress
                Applic.app?.let { SibionicsRegistry.saveGs1ProProgress(it, SerialNumber, progress) }
            }
        }
    }

    /** Keep the native shell's view mode in step with the Kotlin selection
     *  (established Sibionics pattern), so native graph lane choice matches
     *  live publication for both live and recovered rows. */
    private fun syncNativeViewMode() {
        runCatching { Natives.setSensorViewMode(SerialNumber, viewModeValue) }
            .onFailure { Log.stack(TAG, "syncNativeViewMode", it) }
    }

    /** Newest Raw-lane value for the snapshot; index-guarded so a delayed
     *  Auto publish cannot rewind a fresher raw-only update. */
    private fun noteRaw(index: Int, rawMgdl: Float) {
        synchronized(storeLock) {
            if (index > latestRawIndex) {
                latestRawIndex = index
                latestRawMgdl = rawMgdl
                latestHasRaw = true
            }
        }
    }

    /** Standard managed-driver live path (cf. SibionicsBleManager): current
     *  Room row + external current reading. The native mirror and history
     *  batch already succeeded before this runs. */
    private fun publishLiveReading(reading: StoredReading) {
        if (!reading.hasAuto) return
        if (!SibionicsGs1ProStoragePolicy.isFreshForLivePublish(
                reading.sampleMs,
                System.currentTimeMillis(),
            )
        ) {
            return
        }
        if (stop || (reading.index <= latestIndex && latestReadingTimeMs > 0L)) return
        val previousTime = latestReadingTimeMs
        val previousValue = latestGlucoseMgdl
        latestReadingTimeMs = reading.sampleMs
        latestGlucoseMgdl = reading.autoMgdl
        if (reading.hasRaw) noteRaw(reading.index, reading.rawMgdl)
        latestIndex = reading.index
        latestRateMgdlPerMin = if (previousTime > 0L && previousValue.isFinite() &&
            reading.sampleMs > previousTime
        ) {
            (reading.autoMgdl - previousValue) / ((reading.sampleMs - previousTime) / 60_000f)
        } else {
            Float.NaN
        }
        Applic.app?.let {
            SibionicsRegistry.saveGs1ProLatestReading(
                it,
                SerialNumber,
                SibionicsRegistry.Gs1ProLatestReading(
                    timeMs = reading.sampleMs,
                    autoMgdl = reading.autoMgdl,
                    rawMgdl = if (reading.hasRaw) reading.rawMgdl else Float.NaN,
                    autoIndex = reading.index,
                    rawIndex = if (reading.hasRaw) reading.index else latestRawIndex,
                ),
            )
        }
        markLocalReadingAccepted(reading.sampleMs)
        HistorySyncAccess.storeCurrentReadingAsync(
            reading.sampleMs,
            reading.autoMgdl,
            reading.storedRawMgdl,
            latestRateMgdlPerMin.takeIf { it.isFinite() } ?: 0f,
            SerialNumber,
        )
        if (validationGateOpen()) {
            NightscoutUploadWake.afterLiveNativeWrite("sibionics-gs1pro", reading.sampleMs)
            val displayRate = if (Applic.unit == 1) {
                latestRateMgdlPerMin / SibionicsConstants.MGDL_PER_MMOLL
            } else {
                latestRateMgdlPerMin
            }
            // Stock lanes carry Auto (display-anchored delta-carried) + Raw (decrypted current,
            // provisional) so the established Auto/Raw/Auto+Raw view modes
            // compare them through the normal UI. Raw stays out of
            // treatment automation until validated: publication itself is
            // validation-gated above.
            SuperGattCallback.processExternalCurrentReading(
                SerialNumber,
                tk.glucodata.LiveReadingLanes.stock(
                    toDisplay(reading.autoMgdl),
                    if (reading.hasRaw) toDisplay(reading.rawMgdl) else Float.NaN,
                ),
                displayRate.takeIf { it.isFinite() } ?: 0f,
                reading.sampleMs,
                SibionicsConstants.SENSOR_GEN,
            )
        }
        setStatus(getDetailedBleStatus())
        Log.i(
            TAG,
            "live idx=${reading.index} mgdl=${reading.autoMgdl} validated=${validationGateOpen()} " +
                "serial=$SerialNumber",
        )
    }

    private fun mirrorIntoNative(readings: List<StoredReading>): Boolean = synchronized(mirrorLock) {
        val name = SerialNumber ?: return false
        runCatching {
            val startSec = (activationAnchorMs / 1000L).takeIf { it > 0L }
                ?: (readings.first().sampleMs / 1000L - 3600L).coerceAtLeast(1L)
            if (nativeShellStartSec == 0L) {
                if (Natives.ensureSensorShellWithCapacity(name, startSec, NATIVE_STREAM_CAPACITY_MINUTES) == 0L) {
                    Natives.ensureSensorShell(name, startSec)
                }
                Natives.setSensorManagedFamily(name, ManagedSensorUiFamily.SIBIONICS.nativeCode)
                // Unvalidated readings stay on-device: every native history
                // consumer (Nightscout, web feed/server, LibreView, exports)
                // skips sensors carrying this per-sensor flag.
                Natives.setSensorNoExternalOutput(name, !validationGateOpen())
                if (!Natives.hasSensorStreamCapacity(name, NATIVE_STREAM_CAPACITY_MINUTES)) {
                    Log.e(TAG, "native stream capacity unavailable for $name")
                    return@runCatching false
                }
                nativeShellStartSec = startSec
            }
            // Keep the external-output flag in step with the validation
            // gate even after the shell exists (gate flips take effect on
            // the next page without a reconnect).
            Natives.setSensorNoExternalOutput(name, !validationGateOpen())
            syncNativeViewMode()
            // Native scales glucose x10 internally; callers pass mg/dL / 10.
            val times = LongArray(readings.size) { readings[it].sampleMs / 1000L }
            val values = FloatArray(readings.size) { readings[it].storedAutoMgdl / 10f }
            val raws = FloatArray(readings.size) { readings[it].storedRawMgdl }
            val temperatures = FloatArray(readings.size) { readings[it].tempC }
            Natives.addGlucoseStreamBatchWithRawTemp(times, values, raws, temperatures, name) == readings.size
        }.onFailure {
            Log.stack(TAG, "mirrorIntoNative", it)
        }.getOrDefault(false)
    }

    private fun onSessionFailed(reason: String) {
        Log.w(TAG, "session failed: $reason serial=$SerialNumber")
        lastFailure = "GS1 Pro: $reason"
        phase = Phase.ERROR
        setStatus(lastFailure)
        reconnectNow(reason, FAILED_RECONNECT_DELAY_MS)
    }

    private var stepTimeoutKey: String = ""

    private fun armStepTimeout(key: String, delayMs: Long) {
        // Restart on every send: each attempt (e.g. each registration
        // candidate) gets its own full deadline instead of sharing the
        // first attempt's. Sends only happen on replies/state changes.
        stepTimeoutKey = key
        handler.removeCallbacks(stepTimeoutRunnable)
        handler.postDelayed(stepTimeoutRunnable, delayMs)
    }

    private val stepTimeoutRunnable = Runnable {
        stepTimeoutKey = ""
        val current = session
        if (current == null) {
            if (phase == Phase.ENABLING_NOTIFY) {
                Log.w(TAG, "CCCD write never confirmed; starting handshake serial=$SerialNumber")
                startHandshake()
            }
            return@Runnable
        }
        Log.w(TAG, "step timeout state=${current.currentState} serial=$SerialNumber")
        apply(current.onStepTimeout())
    }

    // ---- writes ----

    private fun enqueueWrite(send: SibionicsGs1ProSession.Action.Send) {
        val sensitive = send.label == "auth" || send.label == "bindin-single"
        Log.i(TAG, "queue ${send.label} ${loggable(send.wire, sensitive, 0)} serial=$SerialNumber")
        synchronized(writeLock) {
            if (send.label == "history") {
                // History requests are idempotent cursor queries: a queued
                // older one is obsolete the moment a newer one exists.
                // Coalesce instead of letting stale requests accumulate
                // ahead of the write in flight (hardware log 2026-12-12:
                // queued history commands diverging from transmitted ones).
                var dropped = 0
                val iter = writeQueue.iterator()
                while (iter.hasNext()) {
                    if (iter.next().label == "history") {
                        iter.remove()
                        dropped++
                    }
                }
                if (dropped > 0) {
                    Log.w(TAG, "dropped $dropped superseded queued history request(s)")
                }
            }
            writeQueue.addLast(PendingWrite(send.wire, send.label, sensitive, 0))
        }
        pumpWrites()
    }

    /**
     * Auth/BindIn frames carry session-key material, and a NO_RESPONSE chunk
     * starting mid-frame would put key bytes at the chunk head — so sensitive
     * writes log no bytes at all, only offset + length.
     */
    private fun loggable(bytes: ByteArray, sensitive: Boolean, offset: Int): String =
        if (sensitive) {
            "(offset=$offset, ${bytes.size} bytes, redacted)"
        } else {
            bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        }

    private fun pumpWrites() {
        if (stop || writeInFlight) return
        val pending = synchronized(writeLock) { writeQueue.peekFirst() } ?: return
        val gatt = mBluetoothGatt
        val ch = writeChar
        if (gatt == null || ch == null) {
            writeQueue.clear()
            return
        }
        // NO_RESPONSE writes cannot use the stack's long-write split, so an
        // over-MTU frame must be chunked here; WITH-response writes are split
        // by the Android stack (ATT prepare/execute) and need no chunking.
        val noResponse = ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0
        val maxChunk = (mtu - 3).coerceAtLeast(20)
        val chunked = noResponse && pending.bytes.size > maxChunk
        val chunk = if (chunked) pending.bytes.copyOf(maxChunk) else pending.bytes
        if (issueWrite(gatt, ch, chunk)) {
            synchronized(writeLock) {
                // The queue may have been cleared by a concurrent softDisconnect:
                // only consume the head if it is still the frame just written.
                if (writeQueue.peekFirst() === pending) {
                    writeQueue.removeFirst()
                    if (chunked) {
                        val tail = pending.bytes.copyOfRange(maxChunk, pending.bytes.size)
                        writeQueue.addFirst(
                            PendingWrite(tail, pending.label, pending.sensitive, pending.offset + maxChunk),
                        )
                    }
                }
            }
            writeAttempts = 0
            writeInFlight = true
            handler.removeCallbacks(writeCallbackTimeoutRunnable)
            handler.postDelayed(writeCallbackTimeoutRunnable, WRITE_CALLBACK_TIMEOUT_MS)
            Log.i(TAG, "write ${pending.label} ${loggable(chunk, pending.sensitive, pending.offset)}")
            return
        }
        writeAttempts++
        if (writeAttempts >= WRITE_RETRY_MAX_ATTEMPTS) {
            Log.w(TAG, "write ${pending.label} gave up after $writeAttempts attempts")
            synchronized(writeLock) {
                if (writeQueue.peekFirst() === pending) writeQueue.removeFirst()
            }
            writeAttempts = 0
            handler.post(::pumpWrites)
        } else {
            handler.removeCallbacks(writeRetryRunnable)
            handler.postDelayed(writeRetryRunnable, WRITE_RETRY_DELAY_MS)
        }
    }

    private val writeRetryRunnable = Runnable { pumpWrites() }

    private val writeCallbackTimeoutRunnable = Runnable {
        if (writeInFlight && mBluetoothGatt != null) {
            Log.w(TAG, "write callback timeout; reconnecting serial=$SerialNumber")
            reconnectNow("write callback timeout")
        }
    }

    @Suppress("DEPRECATION")
    private fun issueWrite(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, bytes: ByteArray): Boolean {
        ch.writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        ch.value = bytes
        return runCatching { gatt.writeCharacteristic(ch) }.getOrDefault(false)
    }

    // ---- timers / reconnect ----

    private fun scheduleStaleDataCheck() {
        handler.removeCallbacks(staleDataRunnable)
        handler.postDelayed(staleDataRunnable, STALE_DATA_CHECK_MS)
    }

    private val staleDataRunnable = Runnable {
        val current = session ?: return@Runnable
        if (stop || phase != Phase.STREAMING) return@Runnable
        if (System.currentTimeMillis() - lastPageMs > STALE_DATA_DISCONNECT_MS) {
            reconnectNow("no data for over ${STALE_DATA_DISCONNECT_MS / 1000}s")
            return@Runnable
        }
        // Poll when live pages stop arriving OR when history recovery is
        // pending (a gap below the sensor's newest index): regular live
        // packets must not suppress recovery of older missing records,
        // while a healthy caught-up sensor is not polled unnecessarily.
        if (System.currentTimeMillis() - lastPageMs > LIVE_PAGE_GAP_MS || current.hasPendingHistory()) {
            apply(current.requestNextPage())
        }
        scheduleStaleDataCheck()
    }

    private fun armLinkWatchdog() {
        handler.removeCallbacks(linkWatchdogRunnable)
        handler.postDelayed(linkWatchdogRunnable, LINK_WATCHDOG_MS)
    }

    private val linkWatchdogRunnable = Runnable {
        if (stop || mBluetoothGatt == null) return@Runnable
        if (System.currentTimeMillis() - lastFrameMs >= LINK_WATCHDOG_MS) {
            reconnectNow("link watchdog (phase=$phase)")
        } else {
            armLinkWatchdog()
        }
    }

    private fun armConnectCallbackTimeout(requestedDelayMs: Long) {
        handler.removeCallbacks(connectCallbackTimeoutRunnable)
        handler.postDelayed(
            connectCallbackTimeoutRunnable,
            SibionicsSessionPolicy.connectCallbackTimeoutDelayMs(
                requestedDelayMs = requestedDelayMs,
                callbackTimeoutMs = CONNECT_CALLBACK_TIMEOUT_MS,
            ),
        )
    }

    private val connectCallbackTimeoutRunnable = Runnable {
        if (!SibionicsSessionPolicy.shouldRecoverSetupTimeout(
                isPending = phase == Phase.CONNECTING,
                isStopped = stop,
                isPaused = false,
            )
        ) {
            return@Runnable
        }
        Log.w(TAG, "connectGatt callback timeout serial=$SerialNumber")
        prepareForReconnect()
        setStatus(connectingStatus())
        scheduleReconnect("connectGatt callback timeout")
    }

    private fun armHighPriorityCap() {
        if (connectionPrioritySettled || highPriorityCapArmed) return
        highPriorityCapArmed = true
        handler.postDelayed(highPriorityCapRunnable, HIGH_PRIORITY_MAX_MS)
    }

    private val highPriorityCapRunnable = Runnable {
        if (!stop && mBluetoothGatt != null) settleConnectionPriority()
    }

    private fun settleConnectionPriority() {
        handler.removeCallbacks(highPriorityCapRunnable)
        if (connectionPrioritySettled) return
        connectionPrioritySettled = true
        val connectedGatt = mBluetoothGatt ?: return
        handler.postDelayed({
            if (!stop && mBluetoothGatt === connectedGatt) {
                runCatching { connectedGatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
                Log.d(TAG, "settled BLE priority serial=$SerialNumber")
            }
        }, PRIORITY_SETTLE_DELAY_MS)
    }

    private val reconnectRunnable = Runnable {
        if (!stop) {
            prepareForReconnect()
            connectDevice(0)
        }
    }

    private fun scheduleReconnect(reason: String, delayMs: Long = RECONNECT_DELAY_MS) {
        if (stop) return
        Log.i(TAG, "reconnect in ${delayMs}ms: $reason serial=$SerialNumber")
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun reconnectNow(reason: String, delayMs: Long = RECONNECT_DELAY_MS) {
        prepareForReconnect()
        scheduleReconnect(reason, delayMs)
    }

    private fun resetConnectionState() {
        session = null
        stepTimeoutKey = ""
        discoveryRetries = 0
        notifyChar = null
        writeChar = null
        synchronized(writeLock) {
            writeQueue.clear()
            writeInFlight = false
        }
        writeAttempts = 0
        mtu = 23
        infoReadsRemaining = 0
        pendingInfoReads.clear()
        readSerial = null
        readModel = null
        // matchedViaIdentity is deliberately NOT cleared here: the scan set it
        // for this connection and resetConnectionState runs on CONNECTED,
        // before the handshake that consumes it. It is cleared on disconnect
        // paths (STATE_DISCONNECTED, softDisconnect, prepareForReconnect).
        identityVerifiedForStorage = false
        handler.removeCallbacks(discoveryRetryRunnable)
        handler.removeCallbacks(infoReadTimeoutRunnable)
        handler.removeCallbacks(stepTimeoutRunnable)
        handler.removeCallbacks(staleDataRunnable)
        handler.removeCallbacks(linkWatchdogRunnable)
        handler.removeCallbacks(writeRetryRunnable)
        handler.removeCallbacks(writeCallbackTimeoutRunnable)
        handler.removeCallbacks(highPriorityCapRunnable)
    }

    @Synchronized
    private fun prepareForReconnect() {
        handler.removeCallbacks(connectCallbackTimeoutRunnable)
        resetConnectionState()
        matchedViaIdentity = false
        retiredGatt = mBluetoothGatt
        mActiveBluetoothDevice = null
        phase = Phase.IDLE
        closeGattTransport()
    }

    // ---- maintenance / UI: snapshot + validation-gated live path ----

    override fun supportsDisplayModes(): Boolean = true

    /** Validation gate for alarm/external-publication boundaries (including
     *  the managed-current fallback in AlertRuntimeManager): while closed,
     *  the snapshot still feeds on-device presentation only. */
    override fun allowsExternalPublication(): Boolean = validationGateOpen()

    override fun supportsResetAction(): Boolean = false

    override fun getManagedCurrentSnapshot(maxAgeMillis: Long): ManagedSensorCurrentSnapshot? {
        val time = latestReadingTimeMs
        val glucose = latestGlucoseMgdl
        if (time <= 0L || !glucose.isFinite() || glucose <= 0f) return null
        if (kotlin.math.abs(System.currentTimeMillis() - time) > maxAgeMillis) return null
        val displayRate = if (latestRateMgdlPerMin.isFinite()) {
            if (Applic.unit == 1) latestRateMgdlPerMin / SibionicsConstants.MGDL_PER_MMOLL
            else latestRateMgdlPerMin
        } else {
            Float.NaN
        }
        return ManagedSensorCurrentSnapshot(
            timeMillis = time,
            glucoseValue = toDisplay(glucose),
            // Raw lane is only exposed paired with the Auto timestamp when
            // both came from the same record; a fresher Raw must not be
            // presented as the raw companion of an older Auto value/trend.
            rawGlucoseValue = if (latestHasRaw && latestRawIndex == latestIndex) {
                toDisplay(latestRawMgdl)
            } else {
                Float.NaN
            },
            calibratedGlucoseValue = Float.NaN,
            rate = displayRate,
            sensorGen = SibionicsConstants.SENSOR_GEN,
        )
    }

    override fun getManagedUiSnapshot(activeSensorId: String?): ManagedSensorUiSnapshot =
        ManagedSensorUiSnapshot(
            serial = SerialNumber,
            displayName = mygetDeviceName(),
            deviceAddress = mActiveDeviceAddress ?: record?.address ?: "Unknown",
            uiFamily = ManagedSensorUiFamily.SIBIONICS,
            connectionStatus = if (phase == Phase.STREAMING) connectedStatus() else constatstatusstr.orEmpty(),
            detailedStatus = getDetailedBleStatus(),
            subtitleStatus = getDetailedBleStatus().ifBlank { constatstatusstr.orEmpty() },
            showConnectionStatusInDetails = true,
            startTimeMs = activationAnchorMs,
            officialEndMs = officialEndMs(),
            expectedEndMs = expectedEndMs(),
            isUiEnabled = !stop,
            isActive = SensorIdentity.matches(activeSensorId, SerialNumber),
            rssi = readrssi,
            dataptr = 0L,
            viewMode = viewMode,
            supportsDisplayModes = supportsDisplayModes(),
            supportsManualCalibration = false,
            supportsHardwareReset = false,
            supportsClearCalibration = false,
            sensorDetailTelemetry = "",
            isVendorPaired = true,
            isVendorConnected = mBluetoothGatt != null && phase == Phase.STREAMING,
            sensorRemainingHours = remainingHours(),
            sensorAgeHours = ageHours(),
            batteryPercent = lastBatteryPercent,
            vendorModel = "Sibionics GS1 Pro",
        )

    override fun getDetailedBleStatus(): String {
        if (stop) return disconnectedStatus()
        return when (phase) {
            Phase.IDLE -> lastFailure.ifBlank { disconnectedStatus() }
            Phase.CONNECTING -> connectingStatus()
            Phase.DISCOVERING -> ManagedSensorStatusText.get(R.string.sensor_status_discovering, "Discovering")
            Phase.READING_INFO -> ManagedSensorStatusText.get(R.string.sensor_status_discovering, "Discovering")
            Phase.ENABLING_NOTIFY -> ManagedSensorStatusText.get(R.string.sensor_status_subscribing, "Subscribing")
            Phase.HANDSHAKE -> session?.currentState?.let { handshakeLabel(it) } ?: "Authenticating"
            Phase.STREAMING -> if (latestReadingTimeMs <= 0L && activationAnchorMs > 0L) {
                ManagedSensorStatusText.get(R.string.sensor_warming_up, "Warming up")
            } else if (lastPageMs > 0L &&
                System.currentTimeMillis() - lastPageMs <= 120_000L
            ) {
                connectedStatus()
            } else {
                waitingForDataStatus()
            }
            Phase.ERROR -> lastFailure.ifBlank { "Error" }
        }
    }

    private fun handshakeLabel(state: SibionicsGs1ProSession.State): String = when (state) {
        SibionicsGs1ProSession.State.AUTH ->
            ManagedSensorStatusText.get(R.string.sensor_status_authenticating, "Authenticating")

        SibionicsGs1ProSession.State.CLOCK ->
            ManagedSensorStatusText.get(R.string.sensor_status_syncing_time, "Syncing time")

        SibionicsGs1ProSession.State.ACTIVATE ->
            ManagedSensorStatusText.get(R.string.sensor_status_handshaking, "Handshaking")
        SibionicsGs1ProSession.State.STREAMING -> waitingForDataStatus()
        else -> "Requesting data"
    }

    private fun connectedStatus(): String =
        runCatching { Applic.app.getString(R.string.status_connected) }.getOrDefault("Connected")

    private fun disconnectedStatus(): String =
        runCatching { Applic.app.getString(R.string.status_disconnected) }.getOrDefault("Disconnected")

    private fun connectingStatus(): String =
        runCatching { Applic.app.getString(R.string.connecting) }.getOrDefault("Connecting...")

    private fun waitingForDataStatus(): String =
        runCatching { Applic.app.getString(R.string.status_waiting_for_data) }
            .getOrDefault("Connected, waiting for data...")

    private fun officialEndMs(): Long =
        if (activationAnchorMs > 0L) {
            activationAnchorMs + SibionicsConstants.Variant.GS1PRO_CN.officialLifetimeMs
        } else {
            0L
        }

    private fun expectedEndMs(): Long =
        if (activationAnchorMs > 0L) {
            activationAnchorMs + SibionicsConstants.Variant.GS1PRO_CN.expectedLifetimeMs
        } else {
            0L
        }

    private fun remainingHours(): Int {
        val end = expectedEndMs()
        if (end <= 0L) return -1
        val remaining = end - System.currentTimeMillis()
        return if (remaining <= 0L) 0 else (remaining / 3_600_000L).toInt()
    }

    private fun ageHours(): Int =
        if (activationAnchorMs <= 0L) {
            -1
        } else {
            ((System.currentTimeMillis() - activationAnchorMs) / 3_600_000L).toInt()
        }

    private fun setStatus(status: String) {
        constatstatusstr = status
        UiRefreshBus.requestStatusRefresh()
    }

    private fun knownBleAddress(): String? =
        SibionicsConstants.normalizeBleAddress(mActiveDeviceAddress)
            ?: SibionicsConstants.normalizeBleAddress(record?.address)
            ?: SibionicsConstants.normalizeBleAddress(SibionicsRegistry.findRecord(Applic.app, SerialNumber)?.address)

    @Suppress("DEPRECATION")
    private fun hydrateBluetoothDeviceFromAddress(): Boolean {
        val address = knownBleAddress() ?: return false
        mActiveDeviceAddress = address
        if (mActiveBluetoothDevice?.address?.equals(address, ignoreCase = true) == true) return true
        val adapter = runCatching {
            (Applic.app?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: BluetoothAdapter.getDefaultAdapter()
        }.getOrNull() ?: return false
        mActiveBluetoothDevice = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
        return mActiveBluetoothDevice != null
    }
}
