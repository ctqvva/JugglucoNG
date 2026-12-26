// Libre3BleManager.kt — Kotlin-managed BLE driver for FreeStyle Libre 3 / 3 Plus.
//
// Owns the whole sensor path without the legacy Libre 3 native code: GATT, security handshake
// (Libre3Handshake), data-plane crypto (Libre3DataPlaneSession), record decoding, backfill, Room
// storage and live publication. The only native calls are the app-wide managed-sensor services
// every Kotlin driver uses (the generic native mirror that keeps the web server / Nightscout
// uploader fed, and finishing a sensor's shell on removal).
//
// Lifecycle:
//   connect → discover → enable security CCCDs → handshake (cached kAuth, else full with an
//   imported app identity) → enable data CCCDs (legacy order) → stream.
//   Every GATT operation goes through one queue and runs only after the previous one completed.
//   All state lives on this driver's HandlerThread; Binder callbacks only copy bytes and post.

package tk.glucodata.drivers.libre3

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
import android.os.Looper
import android.os.Message
import java.util.BitSet
import java.util.TreeSet
import java.util.UUID
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SensorSourceResolver
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorCurrentSnapshot
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.VirtualGlucoseSensorBridge

@SuppressLint("MissingPermission")
class Libre3BleManager(sensorId: String) :
    SuperGattCallback(sensorId, 0L, SENSOR_GEN), ManagedBluetoothSensorDriver {

    companion object {
        private const val TAG = "Libre3BLE"

        /** The sensor kind downstream code (xDrip source name, display) uses for Libre 3. */
        const val SENSOR_GEN = SensorSourceResolver.SENSOR_KIND_LIBRE3

        private const val RESCAN_AFTER_DROPS = 3

        const val LOG_LABEL = "Libre3"

        private const val RECONNECT_DELAY_MS = 3_000L
        /** Repeated incomplete discovery or certificate transfer slows subsequent attempts. */
        private const val SETUP_FAILURES_BEFORE_BACKOFF = 3
        private const val SETUP_RETRY_MAX_MS = 5 * 60_000L
        private const val GATT_CONN_TERMINATE_PEER_USER = 19
        private const val DISCOVERY_DELAY_MS = 250L
        /** Discovery, CCCDs and the handshake together; a link that has not streamed by then is retried. */
        private const val SETUP_TIMEOUT_MS = 60_000L
        /** The sensor sends a realtime frame every minute; five silent minutes means the link is dead. */
        private const val STREAM_WATCHDOG_MS = 5L * 60_000L
        /** A full history replay can take minutes. Limit silence between new pages instead. */
        private const val CONTROL_IDLE_TIMEOUT_MS = 30_000L
        private const val MSG_BATCH_FLUSH = 1
        private const val BACKFILL_FLUSH_DELAY_MS = 2_000L
        private const val BACKFILL_RETRY_MAX_MS = 5 * 60_000L
        /** First clinical request on a sensor with no minute history here: the sensor buffers far less. */
        private const val INITIAL_CLINICAL_WINDOW_MINUTES = 6 * 60
        /** Room points already within this distance of a backfilled minute are the same reading. */
        // Some preview builds stored live readings at receipt time. Look only as far
        // as the midpoint between sensor minutes when matching those older rows.
        private const val MINUTE_DUPLICATE_WINDOW_MS = 29_999L
        /** A 5-minute history point only fills a hole: skip it when any reading is this close. */
        private const val HISTORY_DUPLICATE_WINDOW_MS = 150_000L
        /** After this many complete rounds of every identity being refused, stop until the user acts. */
        private const val MAX_IDENTITY_ROUNDS = 2
        private const val MGDL_PER_MMOL = 18.0182f
        /** Full Libre 3 Plus lifetime plus headroom; matches the family-specific native mirror. */
        private const val NATIVE_WINDOW_MINUTES = 32 * 24 * 60
        private const val NATIVE_WINDOW_SECONDS = NATIVE_WINDOW_MINUTES * 60L
    }

    enum class Phase { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, AUTHENTICATING, STARTING_DATA, STREAMING, ENDED, ERROR }

    @Volatile var phase: Phase = Phase.IDLE
        private set

    private val sensorId: String = sensorId

    /** Patch-certificate signers. Only the GATT session simulation replaces them. */
    internal var patchSigningKeys: List<ByteArray> = Libre3SensorCertificate.PATCH_SIGNING_KEYS

    // ---- thread ----

    private val threadName = "Libre3-$sensorId"
    private var handlerThread = HandlerThread(threadName).also { it.start() }
    /**
     * Runs every link step. An exception here would otherwise kill the whole app, and the
     * restored callback would crash it again on the next start; drop this link instead.
     */
    private inner class GuardedHandler(looper: Looper) : Handler(looper) {
        override fun dispatchMessage(msg: Message) {
            try {
                super.dispatchMessage(msg)
            } catch (t: Throwable) {
                Log.stack(TAG, "$sensorId link step", t)
                if (!stop) runCatching { dropLink("internal error: ${t.javaClass.simpleName}") }
                    .onFailure { Log.stack(TAG, "$sensorId dropLink after error", it) }
            }
        }
    }

    private var liveHandler: Handler = GuardedHandler(handlerThread.looper)
    private var handlerQuit = false

    private val handler: Handler
        @Synchronized get() {
            if (handlerQuit && !stop) {
                handlerThread = HandlerThread(threadName).also { it.start() }
                liveHandler = GuardedHandler(handlerThread.looper)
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

    // ---- persisted sensor state ----

    @Volatile private var record: Libre3SensorRecord? = Applic.app?.let { Libre3Persistence.loadSensor(it, sensorId) }
    @Volatile private var ended: Boolean = Applic.app?.let { Libre3Persistence.isEnded(it, sensorId) } ?: false
    private var lastLifeCount: Int = Applic.app?.let { Libre3Persistence.getLastLifeCount(it, sensorId) } ?: 0
    private var lastHistoricLifeCount: Int = Applic.app?.let { Libre3Persistence.getLastHistoricLifeCount(it, sensorId) } ?: 0

    /** Minute life counts received past [lastLifeCount], waiting for the gap before them to close. */
    private val receivedAhead = TreeSet<Int>()
    private var highestClinicalSeen = 0
    private var highestHistoricSeen = 0

    /**
     * When this sensor's life count 0 is dated ([Libre3LifeCount]): set once per sensor from its
     * NFC start, or learned from the first live frame when the driver took over without one, and
     * kept across restarts, rescans and the watch handoff. 0 until known.
     */
    @Volatile private var lifeZeroMs: Long = 0L

    // ---- per-link state (handler thread) ----

    private val characteristics = HashMap<UUID, BluetoothGattCharacteristic>()
    private sealed class GattOp {
        class Notify(val uuid: UUID) : GattOp()
        class Write(val uuid: UUID, val value: ByteArray, val label: String) : GattOp()
        class Run(val block: () -> Unit) : GattOp()
    }
    private val ops = ArrayDeque<GattOp>()
    private var opInFlight: GattOp? = null

    private var credentialRevision = -1L
    private var handshake: Libre3Handshake? = null
    private var handshakeIdentity: Libre3AppIdentity? = null
    private var certificateLoadDoneWritten = false
    private var session: Libre3DataPlaneSession? = null
    private var glucoseAssembler = Libre3Framing.GlucoseAssembler()
    private var linkIsLingo = false

    private enum class ControlKind { CLINICAL, HISTORIC }
    private val controlQueue = ArrayDeque<Pair<ControlKind, ByteArray>>()
    private var controlInFlight: ControlKind? = null
    // Per request, keyed by the unsigned 16-bit minute/page start. Arrival order can vary.
    private val controlProgress = BitSet()
    private var backfillDeferred = false
    /** Committed history life count the queued historic request asked up to. */
    private var requestedHistoricCommitted = 0

    /** Room timestamps written as five-minute fill-ins, which a later minute reading may replace. */
    private val historyFillers: MutableSet<Long> =
        Applic.app?.let { Libre3Persistence.getHistoryFillers(it, sensorId) } ?: HashSet()

    private val minuteBackfill = ArrayList<VirtualGlucoseSensorBridge.Reading>()
    private val historicBackfill = ArrayList<VirtualGlucoseSensorBridge.Reading>()

    @Volatile private var linkUp = false

    // ---- link lifecycle ----
    //
    // One link at a time. Its state above belongs to the driver thread, and a link that is
    // retired has all of it cleared there before a replacement can begin: connections start
    // only on the driver thread (beginLink), never straight from connectDevice(). A link
    // retired on the driver thread is cleared in place (closeGattTransport() then endLink()).
    // One retired from any other thread (an ownership release, a connection deadline) closes
    // its GATT at once, and its teardown goes to the front of the driver thread's queue,
    // ahead of any connection request; beginLink() also runs a teardown still outstanding.

    /** A retired link's state is still to be cleared. Guarded by this. */
    private var teardownPending = false
    private val teardownRunnable = Runnable { retireOutstandingLink() }

    private fun onDriverThread(): Boolean = Looper.myLooper() === handler.looper

    /** Any thread: the current link was retired; clear its state before anything else runs. */
    private fun requestTeardown() {
        synchronized(this) {
            teardownPending = true
            handler.removeCallbacks(teardownRunnable)
            handler.postAtFrontOfQueue(teardownRunnable)
        }
    }

    /** Driver thread: clears a retired link's state, if one is outstanding. */
    private fun retireOutstandingLink() {
        val pending = synchronized(this) {
            handler.removeCallbacks(teardownRunnable)
            teardownPending.also { teardownPending = false }
        }
        if (!pending) return
        handler.removeCallbacks(reconnectRunnable)
        endLink()
    }

    /** Whichever entry point closes the GATT, its link goes with it. */
    override fun onClosingGattTransport() {
        if (!onDriverThread()) requestTeardown()
    }

    // ---- authorization bookkeeping ----

    /** Index into the installed identities for the next full authorization. */
    private var identityCursor = 0
    private var identityRejections = 0
    @Volatile private var identityRejected = false
    @Volatile private var missingIdentity = false
    /** The sensor's certificate is not one this driver can trust: retrying cannot help. */
    @Volatile private var deviceRejected = false
    /** Discoveries in a row that did not list every Libre 3 characteristic. */
    @Volatile private var incompleteDiscoveries = 0
    private var interruptedCertificateTransfers = 0

    // ---- UI-facing snapshot (any thread) ----

    @Volatile private var lastStatus: Libre3PatchStatus? = null
    @Volatile private var lastReadingMs = 0L
    @Volatile private var lastReadingMgdl = Float.NaN
    @Volatile private var lastRate = Float.NaN
    @Volatile private var challengeDrops = 0
    @Volatile private var lastNote: String = ""

    private val readingLock = Any()

    override var viewMode: Int = 0

    init {
        mActiveDeviceAddress = record?.bleAddress
        mActiveBluetoothDevice = knownDevice()
        lifeZeroMs = Applic.app?.let { Libre3Persistence.lifeZero(it, sensorId) } ?: 0L
        sensorstartmsec = activationTimeMs()
        if (ended) phase = Phase.ENDED
    }

    // ---- ManagedBluetoothSensorDriver ----

    override fun nativeSensorPtr(): Long = runCatching { Natives.str2sensorptr(sensorId) }.getOrDefault(0L)

    override fun canConnectWithoutDataptr(): Boolean = true
    override fun hasNativeSensorBacking(): Boolean = false
    override fun shouldUseNativeHistorySync(): Boolean = false
    override fun managesLiveRoomStorage(): Boolean = true
    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        Libre3IdentityAdapter.sameSensor(sensorId, this.sensorId)

    fun getSensorId(): String = sensorId

    private fun text(id: Int): String = Applic.app?.getString(id).orEmpty()

    override fun getDetailedBleStatus(): String = when (phase) {
        Phase.IDLE -> when {
            missingIdentity -> text(missingIdentityStatus())
            identityRejected -> text(tk.glucodata.R.string.libre3_status_identity_rejected)
            deviceRejected -> lastNote.ifBlank { text(tk.glucodata.R.string.libre3_status_certificate_rejected) }
            incompleteDiscoveries >= SETUP_FAILURES_BEFORE_BACKOFF -> text(tk.glucodata.R.string.libre3_status_services_missing)
            mActiveBluetoothDevice == null -> "Searching"
            else -> "Idle"
        }
        Phase.CONNECTING -> "Connecting"
        Phase.DISCOVERING -> "Discovering services"
        Phase.SUBSCRIBING -> "Subscribing"
        Phase.AUTHENTICATING -> if (handshake?.isFull == true) "Authorizing" else "Re-authorizing"
        Phase.STARTING_DATA -> "Starting data"
        Phase.STREAMING -> if (lastReadingMs > 0L) "Connected" else "Waiting for data"
        Phase.ENDED -> "Sensor ended"
        Phase.ERROR -> lastNote.ifBlank { "Error" }
    }

    private fun missingIdentityStatus(): Int =
        if (record?.isLingo == true) tk.glucodata.R.string.libre3_status_lingo_identity_missing
        else tk.glucodata.R.string.libre3_status_identity_missing

    fun getConnectionStatus(): String = getDetailedBleStatus()

    fun isConnected(): Boolean = phase == Phase.STREAMING

    override fun getManagedCurrentSnapshot(maxAgeMillis: Long): ManagedSensorCurrentSnapshot? {
        val at = lastReadingMs
        val mgdl = lastReadingMgdl
        if (at <= 0L || !mgdl.isFinite()) return null
        if (maxAgeMillis > 0L && System.currentTimeMillis() - at > maxAgeMillis) return null
        val display = if (Applic.unit == 1) mgdl / MGDL_PER_MMOL else mgdl
        return ManagedSensorCurrentSnapshot(at, display, rate = lastRate, sensorGen = SENSOR_GEN)
    }

    override fun getManagedUiSnapshot(activeSensorId: String?): ManagedSensorUiSnapshot? {
        val rec = record ?: Applic.app?.let { Libre3Persistence.loadSensor(it, sensorId) } ?: return null
        val now = System.currentTimeMillis()
        val start = activationTimeMs()
        val end = if (start > 0L && rec.wearMinutes > 0) start + rec.wearMinutes * 60_000L else 0L
        val status = lastStatus
        val attention = status?.attention ?: Libre3PatchStatus.Attention.NONE
        val subtitle = when {
            attention != Libre3PatchStatus.Attention.NONE -> attentionText(status!!)
            lastNote.isNotBlank() && phase == Phase.STREAMING -> lastNote
            else -> ""
        }
        return ManagedSensorUiSnapshot(
            serial = sensorId,
            displayName = rec.displayName,
            deviceAddress = rec.bleAddress,
            uiFamily = ManagedSensorUiFamily.LIBRE3,
            connectionStatus = getConnectionStatus(),
            detailedStatus = getDetailedBleStatus(),
            recoveryHint = if (challengeDrops >= RESCAN_AFTER_DROPS && !ended && !waitsForUser() && !pauseRequested()) {
                text(tk.glucodata.R.string.libre3_status_rescan_nfc)
            } else "",
            subtitleStatus = subtitle,
            startTimeMs = start,
            officialEndMs = end,
            expectedEndMs = end,
            isUiEnabled = !pauseRequested(),
            isActive = activeSensorId?.let { Libre3IdentityAdapter.sameSensor(it, sensorId) } ?: false,
            rssi = readrssi,
            viewMode = viewMode,
            // Built per glucose point on UI paths: nothing here may decrypt through the Keystore.
            isVendorPaired = Applic.app?.let { Libre3Persistence.hasCachedAuth(it, sensorId) } == true,
            isVendorConnected = isConnected(),
            isSensorExpired = ended || (end > 0L && now >= end),
            sensorRemainingHours = if (end > 0L) ((end - now).coerceAtLeast(0L) / 3_600_000L).toInt() else -1,
            sensorAgeHours = if (start > 0L) ((now - start).coerceAtLeast(0L) / 3_600_000L).toInt() else -1,
            vendorFirmware = rec.firmware,
            vendorModel = rec.modelName,
        )
    }

    private fun attentionText(status: Libre3PatchStatus): String = when (status.attention) {
        Libre3PatchStatus.Attention.NONE -> ""
        Libre3PatchStatus.Attention.CHECK_SENSOR -> "Check sensor (error ${status.errorData}, state ${status.patchState})"
        Libre3PatchStatus.Attention.INSERTION_FAILED -> "Sensor failed to start"
        Libre3PatchStatus.Attention.ENDED -> "Sensor ended"
        Libre3PatchStatus.Attention.REPLACE -> "Replace sensor"
        Libre3PatchStatus.Attention.UNKNOWN_ERROR -> "Sensor error ${status.errorData}"
    }

    // ---- identity / scanning ----

    override fun getReadingIntervalMinutes(): Int = 1

    override fun getService(): UUID = Libre3Gatt.DATA_SERVICE

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        val rec = record ?: return false
        if (address != null && address.equals(rec.bleAddress, ignoreCase = true)) return true
        return deviceName != null && deviceName.equals(Libre3Nfc.advertisedName(rec.bleAddress), ignoreCase = true)
    }

    private fun knownDevice(): android.bluetooth.BluetoothDevice? {
        val address = record?.bleAddress?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) } ?: return null
        val adapter = (Applic.app?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return null
        return runCatching { adapter.getRemoteDevice(address) }.getOrNull()
    }

    /** NFC found the sensor shut down: stop connecting and show it as ended. */
    fun onSensorTerminated() {
        ended = true
        handler.post {
            handler.removeCallbacks(reconnectRunnable)
            closeGattTransport()
            endLink()
            phase = Phase.ENDED
            UiRefreshBus.requestStatusRefresh()
        }
    }

    fun onCredentialsRemoved() {
        handler.post {
            missingIdentity = true
            dropLink("credentials removed")
        }
    }

    /** NFC refreshed this sensor's address/PIN/start: adopt it and start over with a clean link. */
    /** Stopped only because no connection credentials were installed. */
    fun isWaitingForCredentials(): Boolean = missingIdentity && !stop && !ended

    /** The same, when the default download can supply them; a Lingo's are only imported. */
    fun isWaitingForDownload(): Boolean = isWaitingForCredentials() && record?.isLingo != true

    fun onNfcRecordUpdated() {
        val ctx = Applic.app ?: return
        val previousStart = record?.startTimeMs
        val updated = Libre3Persistence.loadSensor(ctx, sensorId)
        if (updated?.startTimeMs != previousStart) {
            // A corrected start does not move the grid: readings are stored under it.
            lifeZeroMs = Libre3Persistence.lifeZero(ctx, sensorId)
            nativeWindowChecked = false
        }
        record = updated
        ended = false
        identityRejected = false
        identityRejections = 0
        missingIdentity = false
        deviceRejected = false
        incompleteDiscoveries = 0
        mActiveDeviceAddress = record?.bleAddress
        mActiveBluetoothDevice = knownDevice()
        sensorstartmsec = activationTimeMs()
        softReconnect()
    }

    // ---- connection ----

    override fun connectionAttemptTimeoutMillis(): Long = 120_000L

    // Carried over from the removed proprietary driver (#728). A direct connect gives Android
    // ~30 s to reach the sensor and then reports status 147 (133 before Android 15). With a
    // second Libre 3 streaming, retrying the same way timed out every 30 s forever; upstream
    // users cleared that loop with autoConnect. So after one attempt that never reached the
    // sensor, let the stack hold the address instead.
    @Volatile private var directConnectUnreachable = false

    override fun useAutoConnect(): Boolean = super.useAutoConnect() || directConnectUnreachable

    private fun waitsForUser(): Boolean = identityRejected || missingIdentity || deviceRejected

    /** Any thread. The connection itself begins on the driver thread, after any teardown queued there. */
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop || ended) return false
        if (waitsForUser()) {
            Log.i(TAG, "$sensorId: not connecting (${getDetailedBleStatus()}); waiting for the user")
            return false
        }
        if (tk.glucodata.CloneSensorRegistry.isCloneSensor(SerialNumber) ||
            tk.glucodata.SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return false
        return handler.post { beginLink(delayMillis) }
    }

    /** Driver thread: starts a connection once no state of an earlier link is left. */
    private fun beginLink(delayMillis: Long) {
        retireOutstandingLink()
        // A GATT given up without a teardown of its own (the link already ended, IDLE or ERROR).
        if (mBluetoothGatt != null && (phase == Phase.IDLE || phase == Phase.ERROR)) {
            closeGattTransport()
            endLink()
        }
        synchronized(this) {
            // Retired from another thread since the teardown above: it runs first, then this.
            if (teardownPending) {
                handler.post { beginLink(delayMillis) }
                return
            }
            if (stop || ended || waitsForUser()) return
            if (mBluetoothGatt != null) {
                Log.d(TAG, "$sensorId: skipping duplicate connect in $phase")
                return
            }
            if (mActiveBluetoothDevice == null) mActiveBluetoothDevice = knownDevice()
            phase = Phase.CONNECTING
            if (!super.connectDevice(delayMillis) && phase == Phase.CONNECTING) phase = Phase.IDLE
        }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        observeApplicationTransportState(gatt, newState)
        noteFirstGattCallback("onConnectionStateChange", gatt)
        if (!acceptConnectionAttemptCallback(gatt, newState)) {
            // A retired GATT, or this one while paused (an ownership release, the user's pause,
            // teardown). A pause stops reconnecting, never cleanup: a GATT left open here is what
            // the next connectDevice() takes for a live link.
            if (newState == BluetoothProfile.STATE_CONNECTED) runCatching { gatt.disconnect() }
            if (newState == BluetoothProfile.STATE_DISCONNECTED &&
                !handler.post { onPausedOrRetiredDisconnect(gatt, status) }) runCatching { gatt.close() }
            return
        }
        super.onConnectionStateChange(gatt, status, newState)
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> handler.post { onLinkConnected(gatt) }
            BluetoothProfile.STATE_DISCONNECTED -> handler.post { onLinkDisconnected(gatt, status) }
        }
    }

    private fun onLinkConnected(gatt: BluetoothGatt) {
        if (stop || mBluetoothGatt !== gatt) return
        Log.i(TAG, "$sensorId: connected to ${gatt.device?.address}")
        linkUp = true
        connectTime = System.currentTimeMillis()
        // Match the legacy Libre 3 callback. A priority hint must never block discovery.
        try {
            setpriority(gatt)
        } catch (e: RuntimeException) {
            Log.w(TAG, "$sensorId: connection priority unavailable (${e.javaClass.simpleName})")
        }
        handler.removeCallbacks(reconnectRunnable)
        armSetupDeadline()
        phase = Phase.DISCOVERING
        UiRefreshBus.requestStatusRefresh()
        handler.postDelayed({
            if (phase == Phase.DISCOVERING && mBluetoothGatt === gatt) {
                val started = runCatching { gatt.discoverServices() }.getOrDefault(false)
                if (!started) dropLink("discoverServices failed")
            }
        }, DISCOVERY_DELAY_MS)
    }

    private fun onLinkDisconnected(gatt: BluetoothGatt, status: Int) {
        if (mBluetoothGatt !== gatt) {
            runCatching { gatt.close() }
            return
        }
        val reachedSensor = linkUp
        linkUp = false
        if (!reachedSensor && !directConnectUnreachable &&
            (status == BluetoothGatt.GATT_CONNECTION_TIMEOUT || status == 133)) {
            directConnectUnreachable = true
            Log.i(TAG, "$sensorId: direct connect timed out (status=$status); reconnecting with autoConnect")
        }
        runCatching { gatt.close() }
        if (mBluetoothGatt === gatt) mBluetoothGatt = null
        classifyLinkLossDuringHandshake(status)
        // Stage and operation labels distinguish incomplete writes from waiting for a
        // sensor reply. Never include the security payload or pairing material here.
        val progress = if (phase == Phase.AUTHENTICATING) {
            val pending = (opInFlight as? GattOp.Write)?.label ?: "none"
            " stage=${handshake?.stage} pending=$pending"
        } else ""
        Log.i(TAG, "$sensorId: disconnected status=$status in $phase$progress")
        noteLossOfSignal(System.currentTimeMillis())
        endLink(status)
        scheduleReconnect()
    }

    /**
     * Closes [gatt]. If it is still this driver's link, its per-link state goes too; the sensor
     * reconnects only once nothing pauses the driver. A drop we asked for says nothing about
     * reachability or credentials, so neither is judged here.
     */
    private fun onPausedOrRetiredDisconnect(gatt: BluetoothGatt, status: Int) {
        if (mBluetoothGatt !== gatt) {
            runCatching { gatt.close() }
            return
        }
        Log.i(TAG, "$sensorId: disconnected while paused, status=$status in $phase")
        closeGattTransport()
        endLink()
        scheduleReconnect()
    }

    /** A link that drops mid-handshake says something about the credentials it was offered. */
    private fun classifyLinkLossDuringHandshake(status: Int) {
        val hs = handshake ?: return
        if (hs.stage == Libre3Handshake.Stage.DONE || hs.stage == Libre3Handshake.Stage.FAILED) return
        val ctx = Applic.app ?: return
        if (!hs.isFull) {
            // The sensor would not take the cached kAuth (it also drops after Phase 5 when the
            // pairing was reset by another receiver). Fall back to full authorization next time.
            Log.w(TAG, "$sensorId: cached authorization dropped in ${hs.stage}; next attempt is full")
            Libre3Persistence.clearCachedAuth(ctx, sensorId)
            return
        }
        if (hs.stage == Libre3Handshake.Stage.AWAIT_CERT_ACCEPTED) {
            // start() enters this stage before the first write. Only infer refusal when
            // the peer closes after Android confirmed the final CertificateLoadDone write.
            if (certificateLoadDoneWritten && status == GATT_CONN_TERMINATE_PEER_USER) {
                Log.w(TAG, "$sensorId: peer disconnected after CertificateLoadDone, inferring refusal")
                noteIdentityRejected(handshakeIdentity?.label ?: "?")
            } else {
                noteInterruptedCertificateTransfer()
            }
        }
    }

    private fun noteInterruptedCertificateTransfer() {
        interruptedCertificateTransfers++
        val pending = (opInFlight as? GattOp.Write)?.label ?: "waiting for response"
        Log.w(TAG, "$sensorId: certificate exchange interrupted ($pending), no refusal counted")
    }

    private fun noteIdentityRejected(label: String) {
        val count = Applic.app?.let { Libre3Persistence.loadIdentitiesForSensor(it, sensorId).size } ?: 0
        identityRejections++
        identityCursor++
        Log.w(TAG, "$sensorId: identity '$label' not accepted ($identityRejections refusals, $count identities)")
        if (count == 0 || identityRejections >= count * MAX_IDENTITY_ROUNDS) {
            identityRejected = true
            lastNote = text(tk.glucodata.R.string.libre3_status_identity_rejected)
            UiRefreshBus.requestStatusRefresh()
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        handler.post {
            if (stop || mBluetoothGatt !== gatt) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) {
                dropLink("service discovery status $status")
                return@post
            }
            characteristics.clear()
            for (serviceUuid in listOf(Libre3Gatt.DATA_SERVICE, Libre3Gatt.SECURITY_SERVICE)) {
                gatt.getService(serviceUuid)?.characteristics?.forEach { characteristics[it.uuid] = it }
            }
            val required = Libre3Gatt.SECURITY_NOTIFY_ORDER + Libre3Gatt.DATA_NOTIFY_ORDER
            val missing = required.filterNot { characteristics.containsKey(it) }
            if (missing.isNotEmpty()) {
                // Not proof of a wrong device: a link that outlived a killed process answers with an
                // empty table, and the next connection is fine. Drop what the stack cached, retry.
                incompleteDiscoveries++
                runCatching { BluetoothGatt::class.java.getMethod("refresh").invoke(gatt) }
                dropLink("missing characteristics ${missing.joinToString { it.toString().take(8) }}")
                return@post
            }
            incompleteDiscoveries = 0
            phase = Phase.SUBSCRIBING
            UiRefreshBus.requestStatusRefresh()
            Libre3Gatt.SECURITY_NOTIFY_ORDER.forEach { enqueue(GattOp.Notify(it)) }
            enqueue(GattOp.Run { startHandshake() })
        }
    }

    // ---- GATT op queue (handler thread) ----

    private fun enqueue(op: GattOp) {
        ops.addLast(op)
        pump()
    }

    private fun pump() {
        while (opInFlight == null) {
            val op = ops.removeFirstOrNull() ?: return
            val gatt = mBluetoothGatt
            if (gatt == null || stop) {
                ops.clear()
                return
            }
            when (op) {
                is GattOp.Run -> op.block()
                is GattOp.Notify -> {
                    val ch = characteristics[op.uuid] ?: return dropLink("no characteristic ${op.uuid}")
                    opInFlight = op
                    if (!enableNotification(gatt, ch)) return dropLink("enable notification ${op.uuid} failed")
                }
                is GattOp.Write -> {
                    val ch = characteristics[op.uuid] ?: return dropLink("no characteristic ${op.uuid}")
                    opInFlight = op
                    @Suppress("DEPRECATION")
                    val started = runCatching {
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ch.value = op.value
                        gatt.writeCharacteristic(ch)
                    }.getOrDefault(false)
                    if (!started) return dropLink("write ${op.label} failed to start")
                }
            }
        }
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        handler.post {
            if (stop || mBluetoothGatt !== gatt) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) return@post dropLink("CCCD write status $status")
            if (opInFlight is GattOp.Notify) {
                opInFlight = null
                pump()
            }
        }
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        handler.post {
            if (stop || mBluetoothGatt !== gatt) return@post
            val write = opInFlight as? GattOp.Write ?: return@post
            if (characteristic.uuid != write.uuid) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) return@post dropLink("write status $status on ${characteristic.uuid}")
            if (write.uuid == Libre3Gatt.SEC_COMMAND_RESPONSE &&
                write.value.singleOrNull()?.toInt() == Libre3Handshake.CMD_CERTIFICATE_LOAD_DONE
            ) {
                certificateLoadDoneWritten = true
            }
            opInFlight = null
            pump()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        @Suppress("DEPRECATION")
        val value = characteristic.value?.copyOf() ?: return
        dispatchNotification(gatt, characteristic.uuid, value)
    }

    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        dispatchNotification(gatt, characteristic.uuid, value.copyOf())
    }

    private fun dispatchNotification(gatt: BluetoothGatt, uuid: UUID, value: ByteArray) {
        handler.post {
            if (stop || mBluetoothGatt !== gatt) return@post
            try {
                onNotification(uuid, value)
            } catch (t: Throwable) {
                Log.stack(TAG, "$sensorId onNotification $uuid", t)
                dropLink("notification handling failed: ${t.javaClass.simpleName}")
            }
        }
    }

    private fun onNotification(uuid: UUID, value: ByteArray) {
        val ctx = Applic.app ?: return
        if (credentialRevision >= 0 && credentialRevision != Libre3Persistence.credentialRevision(ctx)) {
            missingIdentity = true
            dropLink("credentials changed")
            return
        }
        when (uuid) {
            Libre3Gatt.SEC_COMMAND_RESPONSE -> handshake?.let { perform(it.onCommandResponse(value)) }
            Libre3Gatt.SEC_CERT_DATA -> handshake?.let { perform(it.onCertData(value)) }
            Libre3Gatt.SEC_CHALLENGE_DATA -> handshake?.let { perform(it.onChallengeData(value)) }
            else -> onDataNotification(uuid, value)
        }
    }

    // ---- handshake ----

    private fun startHandshake() {
        val ctx = Applic.app ?: return dropLink("no context")
        val rec = record ?: return failSetup("Scan the sensor with NFC first", stopUntilUser = true)
        linkIsLingo = rec.isLingo
        val auth = Libre3Persistence.authorizationSnapshot(ctx, sensorId)
        credentialRevision = auth.revision
        val identities = auth.identities
        val cached = auth.cached?.takeIf { entry -> !linkIsLingo || identities.any { it.label == entry.second } }
        val hs = if (cached != null) {
            handshakeIdentity = identities.firstOrNull { it.label == cached.second }
            Libre3Handshake(Libre3Handshake.Mode.CACHED, rec.blePin, handshakeIdentity, cached.first)
        } else {
            if (identities.isEmpty()) {
                missingIdentity = true
                // Reconnects once the download lands; until then this waits instead of retrying.
                if (!linkIsLingo) Libre3Registry.requestCredentials()
                return failSetup(text(missingIdentityStatus()), stopUntilUser = true)
            }
            val identity = pickIdentity(ctx, identities)
            handshakeIdentity = identity
            Log.i(TAG, "$sensorId: full authorization with identity '${identity.label}'")
            Libre3Handshake(
                Libre3Handshake.Mode.FULL, rec.blePin, identity, null,
                signingKeys = if (linkIsLingo) Libre3Lingo.patchSigningKeys else patchSigningKeys,
            )
        }
        handshake = hs
        phase = Phase.AUTHENTICATING
        UiRefreshBus.requestStatusRefresh()
        perform(hs.start())
    }

    /** The identity this sensor paired with first; otherwise rotate through the installed ones. */
    private fun pickIdentity(ctx: Context, identities: List<Libre3AppIdentity>): Libre3AppIdentity {
        if (identityRejections == 0) {
            Libre3Persistence.pairedIdentityLabel(ctx, sensorId)?.let { label ->
                identities.firstOrNull { it.label == label }?.let { return it }
            }
        }
        return identities[Math.floorMod(identityCursor, identities.size)]
    }

    private fun perform(actions: List<Libre3Handshake.Action>) {
        for (action in actions) {
            when (action) {
                is Libre3Handshake.Action.WriteCommand ->
                    enqueue(GattOp.Write(Libre3Gatt.SEC_COMMAND_RESPONSE, byteArrayOf(action.command.toByte()), "cmd %02x".format(action.command)))
                is Libre3Handshake.Action.WriteMessage ->
                    Libre3Framing.fragmentForWrite(action.message).forEachIndexed { i, frag ->
                        enqueue(GattOp.Write(action.characteristic, frag, "msg[$i]"))
                    }
                is Libre3Handshake.Action.Authenticated -> onAuthenticated(action)
                is Libre3Handshake.Action.Failed -> onHandshakeFailed(action)
            }
        }
    }

    private fun onAuthenticated(done: Libre3Handshake.Action.Authenticated) {
        challengeDrops = 0
        Log.i(TAG, "$sensorId: authorized (${if (done.viaCache) "cached" else "full"})")
        val context = Applic.app ?: return
        if (credentialRevision != Libre3Persistence.credentialRevision(context)) {
            missingIdentity = true
            dropLink("credentials changed during authorization")
            return
        }
        session = Libre3DataPlaneSession(done.session.kEnc, done.session.ivEnc)
        interruptedCertificateTransfers = 0
        val frameSize = if (linkIsLingo) Libre3Lingo.LIVE_WIRE_SIZE else Libre3Framing.GlucoseAssembler.FRAME_SIZE
        glucoseAssembler = Libre3Framing.GlucoseAssembler(frameSize)
        identityRejections = 0
        identityRejected = false
        val ctx = Applic.app
        val label = handshakeIdentity?.label
        if (ctx != null && label != null && !done.viaCache) {
            if (!Libre3Persistence.saveCachedAuth(ctx, sensorId, done.kAuth, label, credentialRevision)) {
                missingIdentity = true
                dropLink("credentials removed during authorization")
                return
            }
        }
        phase = Phase.STARTING_DATA
        UiRefreshBus.requestStatusRefresh()
        Libre3Gatt.DATA_NOTIFY_ORDER.forEach { enqueue(GattOp.Notify(it)) }
        enqueue(GattOp.Run { onStreamingReady() })
    }

    private fun onHandshakeFailed(failure: Libre3Handshake.Action.Failed) {
        Log.e(TAG, "$sensorId: handshake failed (${failure.kind}): ${failure.reason}")
        val ctx = Applic.app
        val hs = handshake
        when (failure.kind) {
            Libre3Handshake.FailureKind.CONFIGURATION -> return failSetup(failure.reason, stopUntilUser = true)
            Libre3Handshake.FailureKind.AUTHORIZATION ->
                if (hs != null && !hs.isFull) ctx?.let { Libre3Persistence.clearCachedAuth(it, sensorId) }
                else noteIdentityRejected(handshakeIdentity?.label ?: "?")
            Libre3Handshake.FailureKind.SENSOR_CERTIFICATE -> {
                deviceRejected = true
                lastNote = text(tk.glucodata.R.string.libre3_status_certificate_rejected)
            }
            Libre3Handshake.FailureKind.PROTOCOL -> Unit
        }
        dropLink("handshake ${failure.kind}")
    }

    private fun onStreamingReady() {
        phase = Phase.STREAMING
        clearSetupDeadline()
        armWatchdog()
        lastNote = ""
        UiRefreshBus.requestStatusRefresh()
        Log.i(TAG, "$sensorId: data notifications enabled")
    }

    // ---- data plane ----

    private fun onDataNotification(uuid: UUID, value: ByteArray) {
        val s = session ?: return
        val channel = Libre3Channel.of(uuid) ?: return
        val frame = if (channel == Libre3Channel.GLUCOSE_DATA) glucoseAssembler.feed(value) ?: return else value
        val decrypted = s.decrypt(channel, frame)
        if (decrypted == null) {
            Log.w(TAG, "$sensorId: ${channel.name} frame (${frame.size} B) did not authenticate")
            if (channel == Libre3Channel.GLUCOSE_DATA) glucoseAssembler.reset()
            return
        }
        if (decrypted.descriptorKind != channel.descriptorKind) {
            Log.w(TAG, "$sensorId: ${channel.name} verified under descriptor ${decrypted.descriptorKind}, expected ${channel.descriptorKind}")
        }
        val p = decrypted.plaintext
        when (channel) {
            Libre3Channel.GLUCOSE_DATA -> (if (linkIsLingo) Libre3Lingo.parseRealtime(p) else Libre3RealtimeReading.parse(p))
                ?.let { onRealtime(it) }
                ?: Log.w(TAG, "$sensorId: glucose plaintext ${p.size} B")
            Libre3Channel.PATCH_STATUS -> Libre3PatchStatus.parse(p, linkIsLingo)?.let { onPatchStatus(it) }
                ?: Log.w(TAG, "$sensorId: status plaintext ${p.size} B")
            Libre3Channel.CLINICAL_DATA -> (if (linkIsLingo) Libre3Lingo.parseClinical(p) else Libre3ClinicalRecord.parse(p))
                ?.let { onClinical(it) }
            Libre3Channel.HISTORIC_DATA -> (if (linkIsLingo) Libre3Lingo.parseHistory(p) else Libre3HistoricalPage.parse(p))
                ?.let { onHistoricPage(it) }
            Libre3Channel.PATCH_CONTROL -> onControlResponse()
            Libre3Channel.EVENT_LOG -> Log.i(TAG, "$sensorId: event log up to index ${Libre3EventLog.lastIndex(p)}")
            Libre3Channel.FACTORY_DATA -> Log.d(TAG, "$sensorId: factory data ${p.size} B")
        }
    }

    /** The time this life count is stored under, on the sensor's grid; 0 while the grid is unknown. */
    private fun lifeCountTimeMs(lifeCount: Int): Long =
        if (lifeZeroMs > 0L) Libre3LifeCount.timeMs(lifeZeroMs, lifeCount) else 0L

    private fun activationTimeMs(): Long =
        record?.startTimeMs?.takeIf { it > 0L } ?: Libre3LifeCount.activationForZero(lifeZeroMs)

    private fun inWarmup(lifeCount: Int): Boolean = lifeCount < (record?.warmupMinutes ?: 60)

    private fun pastWear(lifeCount: Int): Boolean {
        val wear = record?.wearMinutes ?: 0
        return wear > 0 && lifeCount > wear
    }

    private fun onRealtime(r: Libre3RealtimeReading) {
        val now = System.currentTimeMillis()
        armWatchdog()
        val learnedAnchor = lifeZeroMs <= 0L && record != null
        if (learnedAnchor) {
            // A takeover with no known activation time can only estimate it.
            // Capture a single origin; receipt jitter cannot move later minutes.
            val learned = Libre3LifeCount.zeroFromArrival(now, r.lifeCount)
            lifeZeroMs = Applic.app?.let { Libre3Persistence.learnLifeZero(it, sensorId, learned) } ?: learned
            sensorstartmsec = activationTimeMs()
        }
        r.historicalMgdl?.let { hist ->
            if (r.historicalLifeCount > 0) addHistoric(r.historicalLifeCount, hist)
            if (r.historicalLifeCount == lastHistoricLifeCount + Libre3HistoricalPage.INTERVAL_MINUTES) {
                lastHistoricLifeCount = r.historicalLifeCount
            }
        }
        val mgdl = r.currentMgdl
        when {
            inWarmup(r.lifeCount) -> {
                markMinuteReceived(r.lifeCount)
                lastNote = "Warming up (${(record?.warmupMinutes ?: 60) - r.lifeCount} min left)"
                noteLiveFrameWithoutReading(now)
            }
            mgdl == null -> {
                markMinuteReceived(r.lifeCount)
                lastNote = when {
                    r.dataQualityError -> "No reading (data quality)"
                    r.sensorCondition != 0 -> "No reading (sensor condition ${r.sensorCondition})"
                    (r.currentWord and 0x1FFF) in 1 until Libre3Glucose.MIN_DISPLAY_MGDL -> "Below ${Libre3Glucose.MIN_DISPLAY_MGDL} mg/dL"
                    (r.currentWord and 0x1FFF) > Libre3Glucose.MAX_DISPLAY_MGDL -> "Above ${Libre3Glucose.MAX_DISPLAY_MGDL} mg/dL"
                    else -> "No reading"
                }
                noteLiveFrameWithoutReading(now)
                Log.i(TAG, "$sensorId: life ${r.lifeCount} word=%04x: $lastNote".format(r.currentWord))
            }
            else -> {
                // No wear-duration cut-off: like the legacy native driver, a value the sensor still
                // marks valid after its nominal wear time is published; the sensor decides when it stops.
                lastNote = if (pastWear(r.lifeCount)) "Past nominal wear time" else ""
                val sampleTime = lifeCountTimeMs(r.lifeCount)
                tk.glucodata.ReadingPipelineTrace.live(sensorId, r.lifeCount, now, sampleTime)
                if (sampleTime > 0L) publishCurrent(sampleTime, mgdl.toFloat(), r.rateMgdlPerMinute, r.trendClass, r.lifeCount)
            }
        }
        if (learnedAnchor) planBackfill(r.lifeCount)
        scheduleBackfillFlush()
        UiRefreshBus.requestStatusRefresh()
    }

    private fun publishCurrent(timeMs: Long, mgdl: Float, rate: Float, trendClass: Int, lifeCount: Int) {
        synchronized(readingLock) {
            if (stop) return
            lastReadingMs = timeMs
            lastReadingMgdl = mgdl
            lastRate = rate
            markLocalReadingAccepted(timeMs)
            ensureNativeWindow()
            val safeRate = rate.takeIf { it.isFinite() } ?: 0f
            val reading = VirtualGlucoseSensorBridge.Reading(
                timestampMs = timeMs, glucoseMgdl = mgdl, rate = rate, trendClass = trendClass,
            )
            // Include live minutes in the blocking flush before its progress can be persisted.
            minuteBackfill += reading
            markMinuteReceived(lifeCount)
            val mirrored = VirtualGlucoseSensorBridge.mirrorToNative(
                sensorId,
                listOf(reading),
                LOG_LABEL,
                ManagedSensorUiFamily.LIBRE3,
            )
            if (mirrored > 0) {
                tk.glucodata.NightscoutUploadWake.afterLiveNativeWrite(LOG_LABEL, timeMs)
                // The legacy native save woke these for every reading.
                runCatching { Natives.wakeLibreviewForLiveReading() }.onFailure { Log.stack(TAG, "LibreView wake", it) }
                runCatching { Natives.wakestreamonly() }.onFailure { Log.stack(TAG, "Clone wake", it) }
            }
            val display = if (Applic.unit == 1) mgdl / MGDL_PER_MMOL else mgdl
            // Stock lane: the sensor's own value, before this app's optional software calibration.
            SuperGattCallback.processExternalCurrentReading(
                sensorId,
                LiveReadingLanes.stock(display, Float.NaN),
                safeRate,
                timeMs,
                SENSOR_GEN,
                activationTimeMs(),
            )
            completeManagedLiveReading(timeMs)
        }
        UiRefreshBus.requestDataRefresh()
    }

    private fun onPatchStatus(status: Libre3PatchStatus) {
        lastStatus = status
        Log.i(
            TAG,
            "$sensorId: status state=${status.patchState} error=${status.errorData} life=${status.currentLifeCount} " +
                "event=${status.eventIndex} disconnect=${status.stackDisconnectReason}/${status.appDisconnectReason} " +
                "statusLife=${status.lifeCount} eventDataRaw=${status.eventDataRaw}",
        )
        // Only a shut-down sensor stops reconnects. Normal end of wear (errorData 5) keeps
        // advertising and is shown, not treated as terminal.
        if (status.isTerminated) markEnded()
        planBackfill(status.currentLifeCount)
        UiRefreshBus.requestStatusRefresh()
    }

    private var nativeWindowChecked = false

    /**
     * The generic mirror opens a native window one minute before the first reading it sees. For a
     * sensor taken over mid-life the backfill that follows is older than that and would be dropped
     * from native exports (web server, Nightscout uploader), so open the window at the sensor's
     * own start first. An existing shell is left as it is.
     */
    private fun ensureNativeWindow() {
        if (nativeWindowChecked) return
        val rec = record ?: return
        val start = activationTimeMs()
        if (start <= 0L) return
        runCatching {
            var createdShell = false
            if (Natives.str2sensorptr(sensorId) == 0L) {
                val nowSec = System.currentTimeMillis() / 1000L
                val startSec = maxOf(start / 1000L - 60L, nowSec - NATIVE_WINDOW_SECONDS + 60L)
                val ptr = Natives.ensureSensorShellWithCapacity(sensorId, startSec, NATIVE_WINDOW_MINUTES)
                if (ptr == 0L && Natives.ensureSensorShell(sensorId, startSec) == 0L) return
                createdShell = true
            }
            Natives.setSensorManagedFamily(sensorId, ManagedSensorUiFamily.LIBRE3.nativeCode)
            // LibreView numbers five-minute history by lifeCount, so it needs this driver's origin.
            val origin = lifeCountTimeMs(0)
            if (origin > 0L) Natives.setManagedLibre3Activation(sensorId, origin / 1000L)
            // Capacity alone does not update native lifecycle metadata. Without the actual wear
            // duration, checkinfo()/the uploader can retire a 3 Plus mirror on day 14.
            val wearDays = (rec.wearMinutes + 24 * 60 - 1) / (24 * 60)
            if (wearDays in 1..45) Natives.setSensorWearDays(sensorId, wearDays)
            if (createdShell) tk.glucodata.SensorIdentity.invalidateCaches()
            nativeWindowChecked = true
        }.onFailure { Log.stack(TAG, "$sensorId ensureNativeWindow", it) }
    }

    private fun markEnded() {
        if (ended) return
        ended = true
        Applic.app?.let { Libre3Persistence.setEnded(it, sensorId, true) }
        Log.i(TAG, "$sensorId: sensor reports end of life; no further reconnects")
    }

    private fun onClinical(rec: Libre3ClinicalRecord) {
        if (lifeZeroMs <= 0L) return
        noteControlProgress(ControlKind.CLINICAL, rec.lifeCount)
        highestClinicalSeen = maxOf(highestClinicalSeen, rec.lifeCount)
        markMinuteReceived(rec.lifeCount)
        val time = lifeCountTimeMs(rec.lifeCount)
        val mgdl = rec.currentMgdl
        if (time > 0L && mgdl != null && !inWarmup(rec.lifeCount)) {
            minuteBackfill += VirtualGlucoseSensorBridge.Reading(timestampMs = time, glucoseMgdl = mgdl.toFloat())
        }
        val histLife = rec.estimatedHistoricalLifeCount
        rec.historicalMgdl?.let { if (histLife > 0) addHistoric(histLife, it) }
        scheduleBackfillFlush()
    }

    private fun onHistoricPage(page: Libre3HistoricalPage) {
        if (lifeZeroMs <= 0L) return
        noteControlProgress(ControlKind.HISTORIC, page.startLifeCount)
        highestHistoricSeen = maxOf(highestHistoricSeen, page.lastLifeCount)
        page.samples().forEach { (life, mgdl) -> addHistoric(life, mgdl) }
        scheduleBackfillFlush()
    }

    private fun addHistoric(lifeCount: Int, mgdl: Int) {
        if (inWarmup(lifeCount)) return
        val time = lifeCountTimeMs(lifeCount)
        if (time <= 0L) return
        historicBackfill += VirtualGlucoseSensorBridge.Reading(timestampMs = time, glucoseMgdl = mgdl.toFloat())
    }

    /** Advances the contiguous minute mark; minutes past a gap wait until the gap closes. */
    private fun markMinuteReceived(lifeCount: Int) {
        if (lifeCount <= lastLifeCount) return
        receivedAhead += lifeCount
        while (receivedAhead.remove(lastLifeCount + 1)) lastLifeCount++
        // On a first connection nothing is contiguous yet; the first clinical backfill settles it.
        while (receivedAhead.size > 2_000) receivedAhead.pollFirst()
    }

    private fun planBackfill(currentLifeCount: Int) {
        if (lifeZeroMs <= 0L) return
        if (session == null || backfillDeferred || controlInFlight != null || controlQueue.isNotEmpty()) return
        if (currentLifeCount <= 0) return
        if (lastLifeCount < currentLifeCount - 1) {
            val from = if (lastLifeCount <= 0) maxOf(1, currentLifeCount - INITIAL_CLINICAL_WINDOW_MINUTES) else lastLifeCount
            controlQueue.addLast(ControlKind.CLINICAL to Libre3ControlCommand.clinicalFrom(from, linkIsLingo))
            Log.i(TAG, "$sensorId: clinical backfill from life $from (current $currentLifeCount)")
        }
        // Same bound as the legacy driver: history commits about 16-17 minutes behind current.
        val committed = ((currentLifeCount - 16) / 5) * 5
        if (lastHistoricLifeCount < committed) {
            val from = maxOf(lastHistoricLifeCount, 5)
            requestedHistoricCommitted = committed
            controlQueue.addLast(ControlKind.HISTORIC to Libre3ControlCommand.historicalFrom(from, linkIsLingo))
            Log.i(TAG, "$sensorId: history backfill from life $from (committed $committed)")
        }
        sendNextControl()
    }

    private fun sendNextControl() {
        if (controlInFlight != null) return
        val s = session ?: return
        val (kind, plaintext) = controlQueue.removeFirstOrNull() ?: return
        controlInFlight = kind
        controlProgress.clear()
        armControlTimeout()
        enqueue(GattOp.Write(Libre3Gatt.PATCH_CONTROL, s.encryptControl(plaintext), "control $kind"))
    }

    private fun noteControlProgress(kind: ControlKind, minute: Int) {
        if (kind != controlInFlight || controlProgress[minute]) return
        controlProgress.set(minute)
        armControlTimeout()
    }

    private fun armControlTimeout() {
        handler.removeCallbacks(controlTimeoutRunnable)
        handler.postDelayed(controlTimeoutRunnable, CONTROL_IDLE_TIMEOUT_MS)
    }

    private val controlTimeoutRunnable = Runnable {
        val stalled = controlInFlight ?: return@Runnable
        // Completions carry no request ID. Keep live notifications and the stream watchdog,
        // but never let a late response settle a different request on this link.
        backfillDeferred = true
        controlInFlight = null
        controlQueue.clear()
        // A previous write can still await its Android callback after the sensor replied.
        // Its callback must not pump an already queued, now abandoned control write.
        ops.removeAll { it is GattOp.Write && it.uuid == Libre3Gatt.PATCH_CONTROL }
        Log.w(TAG, "$sensorId: $stalled backfill stalled, deferring until the next connection")
        flushBackfill()
    }

    /** The sensor answers on patchControl once a requested backfill has been delivered. */
    private fun onControlResponse() {
        val settled = controlInFlight ?: return
        handler.removeCallbacks(controlTimeoutRunnable)
        when (settled) {
            // Whatever the sensor did not replay is gone; settle the mark so the request is not repeated.
            ControlKind.CLINICAL -> {
                if (highestClinicalSeen > lastLifeCount) {
                    lastLifeCount = highestClinicalSeen
                    receivedAhead.headSet(lastLifeCount, true).clear()
                    while (receivedAhead.remove(lastLifeCount + 1)) lastLifeCount++
                }
            }
            // A completed request settles the range it covered even when the sensor had no pages
            // for it; otherwise every patch status would ask for the same empty range again.
            ControlKind.HISTORIC ->
                lastHistoricLifeCount = maxOf(lastHistoricLifeCount, highestHistoricSeen, requestedHistoricCommitted)
        }
        controlInFlight = null
        flushBackfill()
        sendNextControl()
    }

    private fun persistMarks() {
        Applic.app?.let { Libre3Persistence.setBackfillMarks(it, sensorId, lastLifeCount, lastHistoricLifeCount) }
    }

    private val flushRunnable = Runnable { flushBackfill() }
    private var flushFailures = 0

    private fun scheduleBackfillFlush() {
        // A continuous replay must not keep pushing the live minute's Room write back.
        // A new batch can still bring a delayed storage retry forward.
        val h = handler
        if (h.hasMessages(MSG_BATCH_FLUSH)) return
        h.removeCallbacks(flushRunnable)
        val batch = Message.obtain(h, flushRunnable).apply { what = MSG_BATCH_FLUSH }
        h.sendMessageDelayed(batch, BACKFILL_FLUSH_DELAY_MS)
    }

    /** Runs on the driver thread: the Room import blocks. */
    private fun flushBackfill() {
        handler.removeCallbacks(flushRunnable)
        // The resume path flushes again. Keep the readings and their uncommitted
        // progress together while this callback is paused.
        if (stop) return
        if (minuteBackfill.isEmpty() && historicBackfill.isEmpty()) {
            persistMarks()
            return
        }
        val minutes = ArrayList(minuteBackfill).also { minuteBackfill.clear() }
        val history = ArrayList(historicBackfill).also { historicBackfill.clear() }
        // Marks are persisted only after the readings they cover were handed to Room, so a process
        // death between receiving a backfill and storing it re-requests the range instead of losing it.
        val stored = runCatching { storeBackfill(minutes, history) }
            .onFailure { Log.stack(TAG, "$sensorId flushBackfill", it) }
            .getOrDefault(false)
        if (stored) {
            persistMarks()
            flushFailures = 0
        } else {
            minuteBackfill.addAll(0, minutes)
            historicBackfill.addAll(0, history)
            if (!stop) {
                // Storage that keeps failing (a full disk) must not wake the device every two
                // seconds. A new frame still tries at once.
                val delay = minOf(BACKFILL_FLUSH_DELAY_MS shl minOf(flushFailures, 8), BACKFILL_RETRY_MAX_MS)
                flushFailures++
                handler.postDelayed(flushRunnable, delay)
            }
        }
        UiRefreshBus.requestDataRefresh()
    }

    /**
     * Stored reading times in [fromMs, toMs]: Room's on the phone. A watch has no Room, and the
     * native record it keeps is what its chart and history sync read, so it asks that instead.
     * Null when the question could not be asked.
     */
    private fun storedTimestamps(fromMs: Long, toMs: Long): LongArray? {
        val start = fromMs.coerceAtLeast(1L)
        if (HistoryRepositoryAccess.isRegistered()) {
            return HistorySyncAccess.getHistoryTimestampsForSensorOrNull(sensorId, start, toMs)
        }
        val samples = runCatching { Natives.getGlucoseHistoryForSensor(sensorId, start / 1000L - 1L) }
            .onFailure { Log.stack(TAG, "$sensorId native history", it) }
            .getOrElse { return null }
            ?: return LongArray(0)
        // [time_sec, auto, raw] triples. A fill-in keeps the millisecond time it is remembered by.
        val fillers = historyFillers.associateBy { it / 1000L }
        return (0 until samples.size / 3).asSequence()
            .map { samples[it * 3] }
            .map { fillers[it] ?: (it * 1000L) }
            .filter { it in start..toMs }
            .toList().toLongArray()
    }

    private fun storeBackfill(
        minutes: List<VirtualGlucoseSensorBridge.Reading>,
        history: List<VirtualGlucoseSensorBridge.Reading>,
    ): Boolean {
        synchronized(readingLock) {
            if (stop) return false
            ensureNativeWindow()
            // A watch keeps the native record only; the mirror writes below are its storage.
            val hasRoom = HistoryRepositoryAccess.isRegistered()
            var nativeComplete = true
            // Five-minute points that land in a hole (no stored or incoming reading within the
            // duplicate window) are mirrored natively too; the rest would overwrite minute slots.
            val gapFillers = if (history.isEmpty()) emptyList() else {
                val from = history.minOf { it.timestampMs } - HISTORY_DUPLICATE_WINDOW_MS
                val to = history.maxOf { it.timestampMs } + HISTORY_DUPLICATE_WINDOW_MS
                val known = ((storedTimestamps(from, to) ?: return false).toList() +
                    minutes.map { it.timestampMs }).sorted()
                history.filter { h -> known.none { kotlin.math.abs(it - h.timestampMs) <= HISTORY_DUPLICATE_WINDOW_MS } }
            }
            var minuteRows = minutes
            var regularMinutes = minutes
            var consumedFillers = emptySet<Long>()
            var nightscoutWakeAt = 0L
            if (minutes.isNotEmpty()) {
                val plan = Libre3BackfillMerge.plan(
                    minutes,
                    storedTimestamps(
                        minutes.minOf { it.timestampMs } - MINUTE_DUPLICATE_WINDOW_MS,
                        minutes.maxOf { it.timestampMs } + MINUTE_DUPLICATE_WINDOW_MS,
                    ) ?: return false,
                    historyFillers,
                    MINUTE_DUPLICATE_WINDOW_MS,
                )
                if (plan.replacing.isNotEmpty()) {
                    // Same timestamp as the fill-in, so Room's minute bucket replaces it.
                    val ok = !hasRoom || HistorySyncAccess.storeSensorHistoryBatchWithSourceBlocking(
                        sensorId,
                        LongArray(plan.replacing.size) { plan.replacing[it].timestampMs },
                        FloatArray(plan.replacing.size) { plan.replacing[it].storageGlucoseMgdl },
                        FloatArray(plan.replacing.size) { Float.NaN },
                        tk.glucodata.GlucoseReadingSource.SENSOR,
                    )
                    if (!ok) return false
                    // Without Room nothing is replaced until the native write below.
                    if (hasRoom) forgetFillers(plan.consumedFillers) else consumedFillers = plan.consumedFillers
                }
                minuteRows = plan.replacing + plan.regular
                regularMinutes = plan.regular
            }
            if (hasRoom && regularMinutes.isNotEmpty()) {
                VirtualGlucoseSensorBridge.importHistory(
                    sensorId, regularMinutes, "$LOG_LABEL clinical",
                    backfill = true,
                    nearDuplicateWindowMs = MINUTE_DUPLICATE_WINDOW_MS,
                    mirrorToNative = false,
                    failOnStorageError = true,
                    nativeFamily = ManagedSensorUiFamily.LIBRE3,
                )
            }
            if (minuteRows.isNotEmpty()) {
                // The same timestamps Room got, so a replaced fill-in's slot carries the minute value.
                val mirrored = VirtualGlucoseSensorBridge.mirrorToNativeCounted(
                    sensorId, minuteRows, "$LOG_LABEL clinical", ManagedSensorUiFamily.LIBRE3,
                )
                nativeComplete = mirrored.complete
                if (mirrored.complete && consumedFillers.isNotEmpty()) forgetFillers(consumedFillers)
                if (mirrored.stored > 0) {
                    // A live-only flush has already woken the uploader when it published.
                    nightscoutWakeAt = minuteRows.filter { it.timestampMs != lastReadingMs }
                        .maxOfOrNull { it.timestampMs } ?: 0L
                }
            }
            if (history.isNotEmpty()) {
                // Only the previously identified holes may be mirrored with smoothed values.
                if (hasRoom) VirtualGlucoseSensorBridge.importHistory(
                    sensorId, history, "$LOG_LABEL history",
                    backfill = true,
                    nearDuplicateWindowMs = HISTORY_DUPLICATE_WINDOW_MS,
                    mirrorToNative = false,
                    failOnStorageError = true,
                    nativeFamily = ManagedSensorUiFamily.LIBRE3,
                )
                if (gapFillers.isNotEmpty()) {
                    val mirrored = VirtualGlucoseSensorBridge.mirrorToNativeCounted(
                        sensorId, gapFillers, "$LOG_LABEL history", ManagedSensorUiFamily.LIBRE3,
                    )
                    nativeComplete = nativeComplete && mirrored.complete
                    if (mirrored.stored > 0) nightscoutWakeAt = maxOf(nightscoutWakeAt, gapFillers.maxOf { it.timestampMs })
                    historyFillers.addAll(gapFillers.map { it.timestampMs })
                    Applic.app?.let { Libre3Persistence.setHistoryFillers(it, sensorId, historyFillers) }
                }
            }
            // Backfill can arrive after the live export cursor has passed these slots.
            if (minutes.isNotEmpty() || history.isNotEmpty()) exportHistoryToHealthConnect()
            if (nightscoutWakeAt > 0L) tk.glucodata.NightscoutUploadWake.afterHistoryNativeWrite(LOG_LABEL, nightscoutWakeAt)
            // With Room the batch is stored; without it the native write is the only copy, so a
            // refused reading keeps the batch and its progress back. Writing it again is harmless.
            return hasRoom || nativeComplete
        }
    }

    private fun forgetFillers(times: Set<Long>) {
        historyFillers.removeAll(times)
        Applic.app?.let { Libre3Persistence.setHistoryFillers(it, sensorId, historyFillers) }
    }

    // ---- deadlines / reconnect ----

    private val setupDeadlineRunnable = Runnable {
        if (phase != Phase.STREAMING) {
            Log.w(TAG, "$sensorId: setup did not complete in $phase (handshake ${handshake?.stage})")
            dropLink("setup timeout")
        }
    }

    private fun armSetupDeadline() {
        handler.removeCallbacks(setupDeadlineRunnable)
        handler.postDelayed(setupDeadlineRunnable, SETUP_TIMEOUT_MS)
    }

    private fun clearSetupDeadline() = handler.removeCallbacks(setupDeadlineRunnable)

    private val watchdogRunnable = Runnable {
        if (phase == Phase.STREAMING) dropLink("no glucose frame for ${STREAM_WATCHDOG_MS / 60_000} min")
    }

    private fun armWatchdog() {
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, STREAM_WATCHDOG_MS)
    }

    private val reconnectRunnable = Runnable { if (!stop) connectDevice(0) }

    private fun scheduleReconnect() {
        if (stop || ended || identityRejected || missingIdentity || deviceRejected) {
            phase = if (ended) Phase.ENDED else if (identityRejected || missingIdentity || deviceRejected) Phase.IDLE else phase
            UiRefreshBus.requestStatusRefresh()
            return
        }
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, reconnectDelayMs())
    }

    private fun reconnectDelayMs(): Long {
        val slowed = maxOf(incompleteDiscoveries, interruptedCertificateTransfers) - SETUP_FAILURES_BEFORE_BACKOFF
        if (slowed <= 0) return RECONNECT_DELAY_MS
        return minOf(RECONNECT_DELAY_MS shl minOf(slowed, 8), SETUP_RETRY_MAX_MS)
    }

    private fun failSetup(note: String, stopUntilUser: Boolean) {
        lastNote = note
        Log.e(TAG, "$sensorId: $note")
        clearSetupDeadline()
        closeGattTransport()
        endLink()
        phase = if (stopUntilUser) Phase.IDLE else Phase.ERROR
        UiRefreshBus.requestStatusRefresh()
        if (!stopUntilUser) scheduleReconnect()
    }

    /** Tear down a link Android will not report the loss of (we close the GATT ourselves). */
    private fun dropLink(reason: String) {
        Log.w(TAG, "$sensorId: dropping link: $reason")
        if (handshake?.stage == Libre3Handshake.Stage.AWAIT_CERT_ACCEPTED) {
            noteInterruptedCertificateTransfer()
        }
        closeGattTransport()
        endLink()
        scheduleReconnect()
    }

    /** Per-link state goes; persisted marks and the sensor record stay. */
    private fun endLink(disconnectStatus: Int? = null) {
        // #1252: the peer closed before Android acknowledged the final challenge command.
        // This is a recovery suggestion only. It cannot establish that the PIN was stale.
        val write = opInFlight as? GattOp.Write
        val challengeDrop = disconnectStatus == 19 && !linkIsLingo && phase == Phase.AUTHENTICATING &&
            handshake?.isFull == true && handshake?.stage == Libre3Handshake.Stage.AWAIT_PHASE6_READY &&
            write?.uuid == Libre3Gatt.SEC_COMMAND_RESPONSE &&
            write.value.singleOrNull()?.toInt() == Libre3Handshake.CMD_CHALLENGE_LOAD_DONE
        challengeDrops = if (challengeDrop) (challengeDrops + 1).coerceAtMost(RESCAN_AFTER_DROPS) else 0
        linkUp = false
        flushBackfill()
        handler.removeCallbacks(setupDeadlineRunnable)
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(controlTimeoutRunnable)
        ops.clear()
        opInFlight = null
        characteristics.clear()
        handshake = null
        handshakeIdentity = null
        certificateLoadDoneWritten = false
        session = null
        glucoseAssembler.reset()
        controlQueue.clear()
        controlInFlight = null
        backfillDeferred = false
        if (phase != Phase.ENDED) phase = if (ended) Phase.ENDED else Phase.IDLE
        UiRefreshBus.requestStatusRefresh()
    }

    // ---- managed lifecycle ----

    /**
     * An ownership release pauses the driver and then calls this. Android may report the drop
     * late or never, so a paused driver retires the link here rather than waiting for the
     * callback: the GATT closes now, and its state is cleared before the resume's connection
     * begins. A late callback finds a retired GATT and closes only that one.
     */
    override fun disconnect() {
        if (!stop) {
            super.disconnect()
            return
        }
        retireLink()
    }

    override fun softDisconnect() {
        setPause(true)
        retireLink()
    }

    /** Any thread: closes the GATT now and clears the link's state before any replacement begins. */
    private fun retireLink() {
        closeGattTransport()
        requestTeardown()
    }

    override fun softReconnect() {
        setPause(false)
        handler.post {
            identityRejected = false
            identityRejections = 0
            missingIdentity = false
            deviceRejected = false
            incompleteDiscoveries = 0
            interruptedCertificateTransfers = 0
            handler.removeCallbacks(reconnectRunnable)
            closeGattTransport()
            endLink()
            if (mActiveBluetoothDevice == null) mActiveBluetoothDevice = knownDevice()
            handler.postDelayed({ if (!stop) connectDevice(0) }, 250L)
        }
    }

    override fun onBluetoothAdapterUnavailable() {
        handler.post {
            handler.removeCallbacks(reconnectRunnable)
            closeGattTransport()
            endLink()
        }
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        synchronized(readingLock) {
            setPause(true)
            phase = Phase.IDLE
            runCatching { close() }.onFailure { Log.stack(TAG, "terminateManagedSensor(close)", it) }
            runCatching { Natives.finishSensorById(sensorId) }
                .onFailure { Log.stack(TAG, "terminateManagedSensor(finishSensorById)", it) }
            if (wipeData) Applic.app?.let { Libre3Persistence.removeSensor(it, sensorId) }
        }
    }

    override fun removeManagedPersistence(context: Context) {
        Libre3Persistence.removeSensor(context, sensorId)
    }

    override fun close() {
        linkUp = false
        if (stop) quitHandlerThread() else requestTeardown()
        super.close()
    }
}
