package tk.glucodata.drivers.sibionics

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import tk.glucodata.Applic
import tk.glucodata.CloneSensorRegistry
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.NightscoutUploadWake
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorCurrentSnapshot
import tk.glucodata.drivers.ManagedSensorMaintenanceDriver
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.ManagedSensorViewModeStore
import tk.glucodata.drivers.sibionics.SibionicsLinkPhase as Phase

@SuppressLint("MissingPermission")
class SibionicsBleManager(
    serial: String,
    dataptr: Long,
) : SuperGattCallback(serial, dataptr, SibionicsConstants.SENSOR_GEN),
    ManagedBluetoothSensorDriver,
    ManagedSensorMaintenanceDriver {

    private enum class BatteryReadPurpose {
        SETUP,
        STABILIZATION,
        PERIODIC,
        MANUAL,
    }

    private data class EmittedReading(
        val sampleMs: Long,
        val glucoseMgdl: Float,
        val rawMgdl: Float,
        val temperatureC: Float,
        val impedance: Float,
        val index: Int,
        val live: Boolean,
        /** Credible interval in mg/dL; null for every model that does not estimate one. */
        val uncertainty: tk.glucodata.GlucoseUncertainty? = null,
    )

    private data class AlgorithmRebuildResult(
        val context: SibionicsAlgorithmContext,
        val readings: List<EmittedReading>,
        val sourceSamples: List<SibionicsSourceSample>,
        val processedNextIndex: Int,
    )

    companion object {
        private const val RECONNECT_DELAY_MS = 8_000L
        private const val CONNECT_CALLBACK_TIMEOUT_MS = 20_000L
        private const val ADVERTISEMENT_RECOVERY_TIMEOUT_MS = 25_000L
        private const val SETUP_STAGE_TIMEOUT_MS = 15_000L
        private const val CHINESE_PROBE_TIMEOUT_MS = 5_000L
        private const val CHINESE_DATA_TIMEOUT_MS = 30_000L
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val BATTERY_READ_TIMEOUT_MS = 3_000L
        // Upper bound on CONNECTION_PRIORITY_HIGH. The link is raised to a 7.5 ms interval
        // on connect and only relaxed once a live sample lands, which a long history
        // transfer defers indefinitely — the connection then dies at roughly nine seconds
        // with status 147 every cycle, independent of how much work the app is doing.
        private const val HIGH_PRIORITY_MAX_MS = 3_000L
        private const val BATTERY_STABILIZATION_INTERVAL_MS = 60_000L
        private const val BATTERY_PERIODIC_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val STREAMING_TIMEOUT_MS = 180_000L
        private const val CHINESE_POLL_INTERVAL_MS = 60_000L
        // Bound first-live acquisition after an exact handoff. Defer optional
        // rebuild/reconnect work, not ordinary Chinese journal/current requests.
        private const val HANDOFF_LIVE_PRIORITY_MS = 2L * CHINESE_POLL_INTERVAL_MS + 15_000L
        // The shared scanner backs off on its own; this only stops the reconnect
        // loop from asking it every eight seconds.
        private const val SCAN_REQUEST_INTERVAL_MS = 2L * 60L * 1000L
        /** Backlog pages come a reconnect apart; three minutes without one is not catching up. */
        private const val CATCH_UP_GROWTH_WINDOW_MS = 3L * 60L * 1000L
        private const val MAX_FUTURE_DRIFT_MS = 10L * 60L * 1000L
        private const val MIN_REASONABLE_TIME_MS = 946_684_800_000L
        private const val ALGORITHM_REBUILD_DEBOUNCE_MS = 600L
        // While history is still arriving every batch invalidates the rebuild in flight,
        // so a 600 ms debounce just restarts it for the length of the backfill. Wait for
        // the burst to settle instead — nothing displays the result until it ends anyway.
        private const val ALGORITHM_REBUILD_BACKFILL_DEBOUNCE_MS = 3_000L
        // Ceiling on how long [historyTransferActive] may keep deferring a rebuild. A
        // sensor that streams backlog forever without ever delivering a current sample
        // must not postpone the rebuild indefinitely. A full wear is ~23 000 samples
        // at ~1000 per link, so the ceiling has to cover a whole fetch...
        private const val ALGORITHM_REBUILD_MAX_DEFERRAL_MS = 15L * 60L * 1000L
        // ...while a transfer that stops delivering pages is over well before that.
        private const val ALGORITHM_REBUILD_TRANSFER_STALL_MS = 30_000L
        private const val LOCAL_REBUILD_FORMAT_VERSION = 6
        // Android allows one GATT operation in flight; the V120 handshake answers
        // each sensor prompt within milliseconds of the last write, so the second
        // write is refused as busy. A refused write is retried until the pending
        // one completes rather than silently skipped: a data-request that never
        // reached the sensor leaves it streaming from its own cursor.
        private const val WRITE_RETRY_DELAY_MS = 150L
        private const val WRITE_RETRY_MAX_ATTEMPTS = 12
        // Connections in a row on which the sensor served pages we did not ask
        // for before the exact state is given up and replayed from the start.
        // The 2026-09-19 19:50 trace reached two in a row with a healthy sensor
        // (it began streaming straight after auth, before our request); the
        // replay this guards against costs far more than a few extra links.
        private const val UNREQUESTED_PAGE_MAX_CONNECTIONS = 8
        // The sensor drops the link itself after each backlog page (~1000
        // samples, ~11 s); waiting the full reconnect delay on top of that made
        // a 17 000-sample catch-up 40% idle time.
        private const val BACKLOG_RECONNECT_DELAY_MS = 1_500L
        // A live sample landed while the source journal still has holes: let go
        // of the link so the next connection can fetch the next journal page.
        private const val JOURNAL_BACKFILL_RECONNECT_DELAY_MS = 1_000L
        // A journal page has stopped arriving and the sensor kept the link: nothing
        // live will come on a connection that asked for old data, so move on.
        private const val JOURNAL_BACKFILL_PAGE_SETTLE_MS = 5_000L
        private const val POST_RESET_DISCARD_TIMEOUT_MS = 15_000L
        // No automatic reset for this long after one was sent. A reset that took
        // moves the start date and is not due again for weeks; one the sensor
        // ignored must not be re-sent every maintenance check.
        private const val AUTO_RESET_BACKOFF_MS = 6L * 60L * 60L * 1000L
        private const val RESET_COMFORT_RECHECK_MS = 15L * 60L * 1000L
        private const val NATIVE_STREAM_CAPACITY_MINUTES = 46 * 24 * 60

        private fun sampleJournalFile(context: Context, sensorId: String): File =
            SibionicsSampleJournal.fileFor(context, sensorId)
    }

    /**
     * Every change of phase counts as progress for [linkWatchdogRunnable]; so does
     * each data batch ([noteSessionProgress]). Re-entering the same phase does not,
     * so a step the driver keeps re-sending without an answer still stalls.
     */
    @Volatile private var phase = Phase.IDLE
        set(value) {
            if (field != value) lastProgressMs = System.currentTimeMillis()
            if (value != Phase.IDLE) idleReason = SibionicsIdleReason.NONE
            field = value
        }
    @Volatile private var idleReason = SibionicsIdleReason.NONE
    @Volatile private var lastProgressMs: Long = 0L
    /** When [reconnectRunnable] is due, or 0 when none is scheduled. */
    @Volatile private var reconnectDueAtMs: Long = 0L
    @Volatile private var linkNotice = SibionicsLinkNotice.NONE
    @Volatile private var linkNoticeCode: Int = 0
    @Volatile private var linkWatchdogArmed: Boolean = false
    @Volatile private var lastScanRequestMs: Long = 0L
    /** Handshake restarts on this connection; a second stall reconnects instead. */
    private var handshakeRestartsThisConnection: Int = 0
    private val handlerThread = HandlerThread("Sibionics-$serial").also { it.start() }
    private val handler = Handler(handlerThread.looper)
    private val advertisementRecovery = SibionicsAdvertisementRecovery(
        context = Applic.getContext(),
        handler = handler,
        onFinished = ::finishAdvertisementRecovery,
    )
    private val notificationDispatcher = SibionicsNotificationDispatcher(
        post = { task ->
            handler.post(task)
        },
        consume = ::handleIncoming,
    )
    private val rebuildExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Sibionics-rebuild-$serial").apply { isDaemon = true }
    }
    private val algorithmLock = Any()

    /**
     * Serialises the two native-mirror callers: [storeAndPublish] on the BLE handler
     * thread and [rebuildAlgorithmLocally] on [rebuildExecutor]. Both can carry the
     * whole history, and interleaving them corrupts the backstream/backhistory rewind
     * cursor. Since the mirror is now one batched JNI call writing into an mmap, the
     * handler blocks for milliseconds at worst.
     */
    private val mirrorLock = Any()

    private var service: BluetoothGattService? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile private var batteryLevelChar: BluetoothGattCharacteristic? = null
    // Android has already reported DISCONNECTED; handler cleanup may still be queued
    // when an ownership resume arrives. Never coalesce that transport as healthy.
    @Volatile private var disconnectedGatt: BluetoothGatt? = null
    /**
     * GATTs this driver closed. A late callback from any of them is ignored; one slot
     * was not enough when two retirements came before the first one's callback.
     */
    private val retiredGatts: MutableSet<BluetoothGatt> =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<BluetoothGatt, Boolean>()),
        )
    @Volatile private var batteryReadPurpose: BatteryReadPurpose? = null
    @Volatile private var lastBatteryPercent: Int = -1
    @Volatile private var batteryStabilizationComplete: Boolean = false
    private var batterySessionAttemptCount: Int = 0
    private val batterySessionSamples = ArrayList<Int>(SibionicsBattery.MAX_STABILIZATION_ATTEMPTS)
    private var batteryStabilizationScheduled: Boolean = false
    private var batteryPeriodicScheduled: Boolean = false
    @Volatile private var manualBatteryRefreshQueued: Boolean = false

    @Volatile private var record: SibionicsRegistry.SensorRecord? = null
    @Volatile private var variant: SibionicsConstants.Variant = SibionicsConstants.Variant.EU
    @Volatile private var protocolMode: SibionicsConstants.ProtocolMode = SibionicsConstants.ProtocolMode.UNKNOWN
    @Volatile private var probeCode: String? = null
    @Volatile private var shortCode: String = variant.fallbackShortCode
    @Volatile private var automaticSensitivity: Float = 1.27f
    @Volatile private var sensitivityOverride: Float? = null
    @Volatile private var sensitivity: Float = 1.27f
    @Volatile private var sessionKey: ByteArray? = null
    @Volatile private var keyGroupIndex: Int = 0
    @Volatile private var authCandidateVariant: SibionicsConstants.Variant? = null
    @Volatile private var connectionKeyGroups: List<SibionicsConstants.Variant> = emptyList()
    @Volatile private var loggedChineseProtocolMismatch: Boolean = false
    @Volatile private var pendingResetCommand: Boolean = false
    @Volatile private var discardNotificationsUntilResetDisconnect: Boolean = false
    @Volatile private var loggedDiscardedPostResetNotification: Boolean = false
    @Volatile private var connectionPrioritySettled: Boolean = false
    @Volatile private var highPriorityCapArmed: Boolean = false
    @Volatile private var uiPaused: Boolean = false
    @Volatile private var pendingMatchedBleName: String = ""
    @Volatile private var autoResetDays: Int = 300
    @Volatile private var autoResetScheduled: Boolean = false
    @Volatile private var algorithmSelection: SibionicsAlgorithmSelection = SibionicsAlgorithmSelection.STOCK
    @Volatile private var historyReceivedCount: Int = 0
    /** When the backlog last grew; a replay that stops growing is no longer catching up. */
    @Volatile private var historyGrewAtMs: Long = 0L
    @Volatile private var historyTotalCount: Int = 0
    private val historySeenIndices = HashSet<Int>()

    @Volatile private var lastIndex: Int = 0
    @Volatile private var lastIndexDirty: Boolean = false
    @Volatile private var algorithmStateDirty: Boolean = false
    @Volatile private var algorithmRehydrating: Boolean = false
    @Volatile private var rehydrationExpectedIndex: Int = -1
    @Volatile private var rehydrationTargetIndex: Int = 0
    /**
     * First source-journal index still missing below [lastIndex], or -1 when the
     * journal is whole. Unlike rehydration this never touches the exact algorithm
     * state: pages are fetched into the journal only, on every other connection,
     * so live readings continue while the local-rebuild input fills in.
     */
    @Volatile private var journalBackfillFromIndex: Int = -1
    @Volatile private var journalBackfillTurn: Boolean = false
    private var connectionRequestedBackfillPage: Boolean = false
    @Volatile private var unrequestedPageConnections: Int = 0
    private var unrequestedPageSeenThisConnection: Boolean = false
    private var unrequestedPageCountedThisConnection: Boolean = false
    private var unrequestedPageFirstIndex: Int = -1
    private var pendingWrite: Pair<ByteArray, String>? = null
    private var pendingWriteAttempts: Int = 0
    @Volatile private var lastLiveIndexSeen: Int = -1
    /**
     * A backlog transfer is in flight: the last non-empty batch carried no current
     * sample. Deliberately survives a disconnect, because the transfer resumes on
     * reconnect rather than finishing — that reconnect gap is what let the debounce
     * expire and fired the full-history rebuilds. Cleared only by a current sample
     * or a session reset.
     */
    @Volatile private var historyTransferActive: Boolean = false
    @Volatile private var firstDeferredRebuildMs: Long = 0L
    @Volatile private var lastHistoryPageMs: Long = 0L
    @Volatile private var lastLiveAlgorithmIndexSeen: Int = -1
    @Volatile private var startTimeMs: Long = 0L
    @Volatile private var latestReadingTimeMs: Long = 0L
    @Volatile private var latestGlucoseMgdl: Float = Float.NaN
    @Volatile private var latestRawMgdl: Float = Float.NaN
    @Volatile private var latestRateMgdlPerMin: Float = Float.NaN
    @Volatile private var latestTemperatureC: Float = Float.NaN
    @Volatile private var latestImpedance: Float = Float.NaN
    @Volatile private var sampleJournal: SibionicsSampleJournal? = null
    @Volatile private var rebuildGeneration: Long = 0L
    @Volatile private var calibrationRevision: Long = 0L
    @Volatile private var rebuildAfterNextSourceSample: Boolean = false
    @Volatile private var forceInitialLocalRebuild: Boolean = false
    private val handoffLivePriority = SibionicsHandoffLivePriority(HANDOFF_LIVE_PRIORITY_MS)
    @Volatile private var pendingHandoffLivePriority = false
    @Volatile private var startupRecoveryIndex: Int = 0
    @Volatile private var startupRecoveryRunning: Boolean = false
    private var startupRecoveryGeneration: Long = 0L
    @Volatile private var preserveResumeStateOnRemoval: Boolean = false
    /**
     * The next data request asks for idx=1 instead of the cursor: set when a reset
     * went out. A restarted sensor answers from its new session, which
     * [checkSessionRestart] recognises; one that ignored the command answers from
     * the tracked session, and the link after goes back to the cursor. Nothing
     * about the tracked session is discarded until then.
     */
    private var sessionProbeNext: Boolean = false
    private var connectionIsSessionProbe: Boolean = false
    /**
     * Set when [checkSessionRestart] set a mid-session page aside to download the
     * restarted session from idx=0. The rest of that page keeps arriving on this
     * link until the reconnect; it is set aside too, because after the reset
     * nothing is left for the restart rules to recognise it by.
     */
    private var restartDownloadPending: Boolean = false
    private var loggedStaleLiveThisConnection: Boolean = false
    @Volatile private var autoResetNotBeforeMs: Long = 0L

    @Volatile private var algorithm = SibionicsAlgorithmContext(serial)
    private val authTimeoutRunnable = Runnable {
        if (phase == Phase.AUTHENTICATING) tryNextKeyGroup("auth timeout")
    }
    private val connectCallbackTimeoutRunnable = Runnable {
        if (SibionicsSessionPolicy.shouldRecoverSetupTimeout(
                isPending = phase == Phase.CONNECTING,
                isStopped = stop,
                isPaused = uiPaused,
            )
        ) {
            Log.w(SibionicsConstants.TAG, "connectGatt callback timeout serial=$SerialNumber")
            prepareForReconnect()
            if (!beginAdvertisementRecovery("connectGatt callback timeout")) {
                scheduleReconnect("connectGatt callback timeout")
            }
        }
    }
    private val setupStageTimeoutRunnable = Runnable {
        if (SibionicsSessionPolicy.shouldRecoverSetupTimeout(
                isPending = phase == Phase.DISCOVERING || phase == Phase.ENABLING_NOTIFY,
                isStopped = stop,
                isPaused = uiPaused,
            )
        ) {
            Log.w(SibionicsConstants.TAG, "GATT setup timeout phase=$phase serial=$SerialNumber")
            prepareForReconnect()
            scheduleReconnect("GATT setup timeout", delayMs = 500L)
        }
    }
    private val batteryReadTimeoutRunnable = Runnable {
        val purpose = batteryReadPurpose
        if (purpose != null) {
            batteryReadPurpose = null
            Log.w(SibionicsConstants.TAG, "standard battery read timeout serial=$SerialNumber")
            finishBatteryRead(purpose, percent = null)
        }
    }
    private val batteryStabilizationRunnable = Runnable {
        batteryStabilizationScheduled = false
        if (!stop && phase == Phase.STREAMING && !batteryStabilizationComplete) {
            requestBatteryRead(BatteryReadPurpose.STABILIZATION)
        }
    }
    private val batteryPeriodicRunnable = Runnable {
        batteryPeriodicScheduled = false
        if (!stop && phase == Phase.STREAMING) {
            requestBatteryRead(BatteryReadPurpose.PERIODIC)
        }
    }
    private val rebuildLaunchRunnable = Runnable {
        val generation = rebuildGeneration
        if (!rebuildExecutor.isShutdown) {
            rebuildExecutor.execute { rebuildAlgorithmLocally(generation) }
        }
    }
    private val resetMaintenanceRunnable = Runnable { maybeScheduleAutoReset() }

    @Volatile private var viewModeValue: Int = ManagedSensorViewModeStore.read(Applic.app, serial, 0)

    override var viewMode: Int
        get() = viewModeValue
        set(value) {
            synchronized(mirrorLock) {
                val normalized = ManagedSensorViewModeStore.sanitize(value)
                viewModeValue = normalized
                ManagedSensorViewModeStore.write(Applic.app, SerialNumber, normalized)
                syncNativeViewMode()
            }
        }

    private fun syncNativeViewMode() {
        runCatching { Natives.setSensorViewMode(SerialNumber, viewModeValue) }
            .onFailure { Log.stack(SibionicsConstants.TAG, "syncNativeViewMode", it) }
    }

    fun restoreFromPersistence(context: Context) {
        synchronized(mirrorLock) {
            viewModeValue = ManagedSensorViewModeStore.read(context, SerialNumber, viewModeValue)
            syncNativeViewMode()
        }
        sampleJournal = SibionicsSampleJournal(sampleJournalFile(context, SerialNumber))
        calibrationRevision = tk.glucodata.CalibrationAccess.getRevision()
        val restored = SibionicsRegistry.findRecord(context, SerialNumber)
        record = restored
        restored?.let {
            mActiveDeviceAddress = it.address.ifBlank { null }
        }
        // Setup's record decides this, for the whole life of the sensor.
        variant = SibionicsRegistry.loadVariant(context, SerialNumber)
        SibionicsRegistry.clearAuthKeyHint(context, SerialNumber)
        protocolMode = SibionicsConstants.initialProtocolMode(
            variant,
            SibionicsRegistry.loadProtocolMode(context, SerialNumber),
        )
        shortCode = SibionicsRegistry.loadShortCode(context, SerialNumber)
        probeCode = SibionicsRegistry.loadProbeCode(context, SerialNumber)
        automaticSensitivity = SibionicsSensitivity.sensitivityFor(shortCode, variant, probeCode)
        sensitivityOverride = SibionicsRegistry.loadAlgorithmSensitivityOverride(context, SerialNumber)
        sensitivity = sensitivityOverride ?: automaticSensitivity
        val persistedAutoResetDays = SibionicsRegistry.loadAutoResetDays(context, SerialNumber)
        autoResetDays = SibionicsResetPolicy.normalizedDays(
            variant = variant,
            persistedDays = persistedAutoResetDays,
            hasPersistedSetting = SibionicsRegistry.hasAutoResetSetting(context, SerialNumber),
        )
        if (autoResetDays != persistedAutoResetDays ||
            !SibionicsRegistry.hasAutoResetSetting(context, SerialNumber)
        ) {
            SibionicsRegistry.saveAutoResetDays(context, SerialNumber, autoResetDays)
        }
        pendingResetCommand = SibionicsRegistry.isResetRequested(context, SerialNumber)
        algorithmSelection = SibionicsRegistry.loadAlgorithmSelection(context, SerialNumber)
        // The diagnostics trace is a debug preference, so it has to be restored
        // here too: a toggle that silently resets on restart is worse than no
        // toggle, because a capture started after a reboot comes back empty.
        SibionicsAdaptiveV2Trace.enabled = runCatching {
            context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
                .getBoolean("debug_sibionics_v2_trace", false)
        }.getOrDefault(false)
        SibionicsRegistry.loadIntegratedCalibrationBaseline(context, SerialNumber)
            ?.takeIf { it.unit == Applic.unit }
            ?.let { baseline ->
                tk.glucodata.CalibrationAccess.seedIntegratedCalibrationBaseline(
                    values = baseline.values,
                    timestamps = baseline.timestamps,
                    isRawMode = false,
                    sensorIdOverride = SerialNumber,
                )
            }
        synchronized(algorithmLock) {
            algorithm.configure(shortCode, sensitivity, variant, algorithmSelection)
        }
        lastIndex = SibionicsRegistry.loadLastIndex(context, SerialNumber)
        startTimeMs = SibionicsRegistry.loadStartTimeMs(context, SerialNumber)
        val provisionedByPeer = SibionicsRegistry.consumeProvisionedPeerCheckpoint(SerialNumber, startTimeMs, lastIndex)
        val algorithmState = SibionicsRegistry.loadAlgorithmState(context, SerialNumber)
        val restoredAlgorithm = algorithmState != null && synchronized(algorithmLock) {
            algorithm.restore(algorithmState)
        }
        if (restoredAlgorithm && synchronized(algorithmLock) { algorithm.hasExactContinuation(lastIndex) }) {
            lastLiveAlgorithmIndexSeen = lastIndex - 1
            // A watch may have just been provisioned from the peer's exact
            // snapshot before its callback was constructed. Start the bound at
            // the first actual connection attempt, not while in standby.
            pendingHandoffLivePriority = provisionedByPeer && lastIndex > 1
            Log.i(SibionicsConstants.TAG, "restored exact algorithm state idx=$lastIndex")
        } else if (restoredAlgorithm) {
            // The stock core is exact; only the custom model is out of step (a
            // selection change since the checkpoint). It starts fresh on the live
            // stream and the journal rebuild replaces it, exactly as a live
            // selection change does. Replaying the sensor from idx=1 for this
            // would withhold readings for the length of the sensor's life.
            synchronized(algorithmLock) { algorithm.resetCustomModels() }
            lastLiveAlgorithmIndexSeen = lastIndex - 1
            forceInitialLocalRebuild = true
            Log.i(
                SibionicsConstants.TAG,
                "restored stock algorithm state idx=$lastIndex; custom model rebuilt from journal",
            )
        } else if (lastIndex > 1) {
            // An app update can invalidate the snapshot format without losing
            // its raw inputs. Try those off the main thread before asking BLE
            // to replay the sensor's entire lifetime.
            startupRecoveryIndex = lastIndex
        }
        // Clamped: a value saved while the clock ran ahead must not outlive a corrected clock.
        autoResetNotBeforeMs = SibionicsRegistry.loadAutoResetNotBeforeMs(context, SerialNumber)
            .coerceAtMost(System.currentTimeMillis() + AUTO_RESET_BACKOFF_MS)
        scheduleResetMaintenanceCheck()
        val (time, glucose, raw) = SibionicsRegistry.loadLastReading(context, SerialNumber)
        latestReadingTimeMs = time
        latestGlucoseMgdl = glucose
        latestRawMgdl = raw
        // Everything the session checks in checkSessionRestart() start from.
        Log.i(
            SibionicsConstants.TAG,
            "session state: start=$startTimeMs cursor=$lastIndex lastReading=$latestReadingTimeMs " +
                "serial=$SerialNumber",
        )
        sessionKey = SibionicsProtocol.deriveSessionKey(variant)
        rebuildAfterNextSourceSample = algorithmSelection != SibionicsAlgorithmSelection.STOCK
        constatstatusstr = currentStatusText()
    }

    override fun getReadingIntervalMinutes(): Int = (SibionicsConstants.READING_INTERVAL_MS / 60_000L).toInt()

    override fun getService(): UUID = SibionicsConstants.SERVICE_FF30

    override fun canConnectWithoutDataptr(): Boolean = true

    override fun hasNativeSensorBacking(): Boolean = false

    override fun shouldUseNativeHistorySync(): Boolean = false

    override fun managesLiveRoomStorage(): Boolean = true

    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false

    override fun isManagedOutsideNativeActiveSet(): Boolean = true

    override fun supportsDisplayModes(): Boolean = true

    override fun supportsManualCalibration(): Boolean = false

    override fun integratesUserCalibration(isRawMode: Boolean): Boolean =
        !isRawMode && algorithmSelection.calibrationEnabled

    /**
     * The shared scanner writes "Searching for sensors" into every idle callback's
     * status. This driver knows its address and reconnects on its own, so that text
     * sat in the card's BLE row under a "Disconnected" header while the driver was
     * really waiting a few seconds for its next attempt. [currentStatusText] says
     * what the driver is doing, including when it does depend on that scan.
     */
    override fun shouldShowSearchingStatusWhenIdle(): Boolean = false

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        SibionicsConstants.matchesId(SerialNumber, sensorId) ||
            record?.matchesId(sensorId) == true ||
            SibionicsRegistry.findRecord(Applic.app, sensorId)?.matchesId(SerialNumber) == true

    override fun mygetDeviceName(): String =
        SibionicsConstants.stripManagedPrefix(
            record?.displayName?.takeIf { it.isNotBlank() }
                ?: SibionicsRegistry.findRecord(Applic.app, SerialNumber)?.displayName?.takeIf { it.isNotBlank() }
                ?: SerialNumber
        )

    @Synchronized
    internal fun stageHandoffCheckpoint(checkpoint: SibionicsRegistry.HandoffCheckpoint): Boolean {
        val context = Applic.app ?: return false
        synchronized(algorithmLock) {
            val persistedStart = SibionicsRegistry.loadStartTimeMs(context, SerialNumber)
            val persistedIndex = SibionicsRegistry.loadLastIndex(context, SerialNumber)
            val localIndex = maxOf(lastIndex, startupRecoveryIndex, rehydrationTargetIndex, persistedIndex)
            if (checkpoint.nextIndex <= 1 || !checkpoint.compatibleSession(startTimeMs, localIndex, persistedStart) ||
                checkpoint.setup != handoffSetup() ||
                checkpoint.setup != SibionicsRegistry.localHandoffSetup(context, SerialNumber)) return false
            // Only already-persisted continuation can make staging a no-op.
            // A newer but not yet saved local cursor may be lost on restart;
            // preserve the peer checkpoint then, without rewinding the live one.
            if (checkpoint.nextIndex <= maxOf(1, persistedIndex)) {
                // Commit waits for any earlier async write of the existing pair.
                return SibionicsRegistry.prefs(context).edit().commit()
            }
            val previous = SibionicsRegistry.loadPendingHandoffCheckpoint(context, SerialNumber)
            // Until the anchor is adopted, the acknowledged stage is the only
            // durable session identity. A contradictory anchor cannot replace it.
            if (startTimeMs <= 0L && previous != null && previous.startMs != checkpoint.startMs) return false
            val pending = previous?.takeIf { it.startMs == checkpoint.startMs && it.setup == checkpoint.setup &&
                it.nextIndex >= checkpoint.nextIndex } ?: checkpoint
            // Still commit a repeat: SharedPreferences can expose an earlier
            // failed commit in memory, but it is not sufficient for an ACK.
            return SibionicsRegistry.savePendingHandoffCheckpoint(context, SerialNumber, pending)
        }
    }

    /** Only consume a peer checkpoint at a new connection boundary. Never
     * replace a running algorithm or mark a peer sample as locally received. */
    @Synchronized
    private fun consumeHandoffCheckpoint() {
        if (mBluetoothGatt != null || phase != Phase.IDLE ||
            SensorOwnershipRuntime.readsLocally(SerialNumber)) return
        val context = Applic.app ?: return
        synchronized(algorithmLock) {
            val checkpoint = SibionicsRegistry.loadPendingHandoffCheckpoint(context, SerialNumber) ?: return
            // The rebuild commits its cursor under this same lock. Recheck
            // monotonicity here, then invalidate and replace the pair atomically.
            val persistedStart = SibionicsRegistry.loadStartTimeMs(context, SerialNumber)
            val localIndex = maxOf(lastIndex, startupRecoveryIndex, rehydrationTargetIndex,
                SibionicsRegistry.loadLastIndex(context, SerialNumber))
            if (!checkpoint.advances(startTimeMs, localIndex, persistedStart) || checkpoint.setup != handoffSetup() ||
                checkpoint.setup != SibionicsRegistry.localHandoffSetup(context, SerialNumber)) {
                SibionicsRegistry.clearPendingHandoffCheckpoint(context, SerialNumber)
                return
            }
            val replacement = SibionicsAlgorithmContext(SerialNumber).apply {
                configure(shortCode, sensitivity, variant, algorithmSelection)
            }
            val exact = replacement.restore(checkpoint.state) && replacement.hasExactContinuation(checkpoint.nextIndex)
            rebuildGeneration++
            handler.removeCallbacks(rebuildLaunchRunnable)
            startupRecoveryGeneration++
            startupRecoveryRunning = false
            algorithmRehydrating = false
            rehydrationExpectedIndex = -1
            rehydrationTargetIndex = 0
            historyTransferActive = false
            val firstAnchor = startTimeMs <= 0L
            startTimeMs = checkpoint.startMs
            lastIndex = checkpoint.nextIndex
            lastLiveAlgorithmIndexSeen = if (exact) lastIndex - 1 else -1
            startupRecoveryIndex = if (exact) 0 else lastIndex
            algorithmStateDirty = false
            lastIndexDirty = false
            if (exact) {
                algorithm = replacement
                pendingHandoffLivePriority = true
            } else {
                handoffLivePriority.reset()
                pendingHandoffLivePriority = false
            }
            // A missing/unusable snapshot must replay exact source inputs, not
            // pretend that the old algorithm has already processed the new cursor.
            if (!SibionicsRegistry.saveHandoffCheckpoint(context, SerialNumber, if (exact) checkpoint else checkpoint.copy(state = null))) {
                // SharedPreferences already reflects the attempted edit in
                // this process. Keep the matching in-memory cursor and retry
                // persistence with the staged copy; after process death the
                // previous atomic file still contains the original stage.
                SibionicsRegistry.savePendingHandoffCheckpoint(context, SerialNumber, checkpoint)
                Log.w(SibionicsConstants.TAG, "handoff checkpoint persistence failed; retained stage")
            }
            if (firstAnchor) scheduleResetMaintenanceCheck()
            forceInitialLocalRebuild = algorithmSelection != SibionicsAlgorithmSelection.STOCK
            rebuildAfterNextSourceSample = forceInitialLocalRebuild
        }
    }

    private fun handoffSetup() = SibionicsRegistry.HandoffSetup(
        variant, shortCode, probeCode, sensitivityOverride, algorithmSelection,
    )

    private fun beginPendingHandoffLivePriority() {
        if (!pendingHandoffLivePriority) return
        pendingHandoffLivePriority = false
        if (lastIndex > 1 && !algorithmRehydrating && startupRecoveryIndex <= 1 &&
            synchronized(algorithmLock) { algorithm.hasExactContinuation(lastIndex) }
        ) {
            handoffLivePriority.begin(lastIndex, SystemClock.elapsedRealtime())
            // Preserve exact continuation and deferred rebuild, but do not starve
            // a real Chinese source-journal gap while acquiring the current stream.
            armExactChineseHandoffJournalGap()
        }
    }

    private fun armExactChineseHandoffJournalGap() {
        if (protocolMode != SibionicsConstants.ProtocolMode.CHINESE ||
            algorithmSelection == SibionicsAlgorithmSelection.STOCK || !rebuildAfterNextSourceSample ||
            journalBackfillFromIndex in 1 until lastIndex) return
        // Same eligibility as the existing optional rebuild. The gap check is
        // opportunistic: failure to read the optional input must not block BLE.
        if (!forceInitialLocalRebuild) {
            val needsRebuild = runCatching {
                val savedFingerprint = Applic.app?.let {
                    SibionicsRegistry.loadLocalRebuildFingerprint(it, SerialNumber)
                }.orEmpty()
                savedFingerprint != algorithmRebuildFingerprint(algorithmSelection)
            }.getOrDefault(false)
            if (!needsRebuild) return
        }
        val cursor = lastIndex
        val generation = rebuildGeneration
        val gap = runCatching { sampleJournal?.firstMissingIndex(1, cursor) }.getOrNull() ?: return
        if (gap !in 1 until cursor || generation != rebuildGeneration || cursor != lastIndex ||
            algorithmRehydrating || startupRecoveryIndex > 1) return
        journalBackfillFromIndex = gap
        journalBackfillTurn = true
    }

    private fun knownChineseJournalGap(): Boolean = protocolMode == SibionicsConstants.ProtocolMode.CHINESE &&
        algorithmSelection != SibionicsAlgorithmSelection.STOCK && journalBackfillFromIndex in 1 until lastIndex

    private fun handoffLivePriorityRemainingMs(): Long =
        handoffLivePriority.remainingMs(SystemClock.elapsedRealtime())

    // SensorOwnershipRuntime marks a genuine per-sensor release before calling
    // setPause(true). The next acquisition gets a fresh bounded reservation;
    // a routine vendor reconnect, or a duplicate pause, does not re-arm it.
    @Synchronized
    override fun setPause(pause: Boolean) {
        if (pause && !pauseRequested() && SensorOwnershipRuntime.hasStoodDown(SerialNumber)) {
            handoffLivePriority.reset()
            pendingHandoffLivePriority = true
        }
        super.setPause(pause)
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop) return false
        uiPaused = false
        armLinkWatchdog()
        if (disconnectedGatt != null && disconnectedGatt === mBluetoothGatt) {
            finishPostResetDisconnectGuard()
            prepareForReconnect()
        }
        if (advertisementRecovery.isActive) {
            Log.d(SibionicsConstants.TAG, "connect coalesced during advertisement recovery serial=$SerialNumber")
            return true
        }
        // Coalesce only a connection which owns a real GATT. During first setup the
        // scanner calls us before it has found a BluetoothDevice; that attempt must
        // not suppress the real connection after the scan result is bound.
        if (phase != Phase.IDLE && phase != Phase.ERROR && mBluetoothGatt != null) {
            val sinceProgress = System.currentTimeMillis() - lastProgressMs
            if (!SibionicsLinkPolicy.isStalled(phase, sinceProgress)) {
                Log.d(SibionicsConstants.TAG, "connect coalesced phase=$phase serial=$SerialNumber")
                return true
            }
            // A link that died without a callback. Declining here is what left a
            // sensor "not connecting" until it was removed and added again.
            Log.w(
                SibionicsConstants.TAG,
                "session stalled in phase=$phase for ${sinceProgress / 1000}s; reconnecting serial=$SerialNumber",
            )
            noteLink(SibionicsLinkNotice.NOT_RESPONDING)
            prepareForReconnect()
        }
        consumeHandoffCheckpoint()
        if (mActiveBluetoothDevice == null) {
            hydrateBluetoothDeviceFromAddress()
        }
        if (mActiveBluetoothDevice == null) {
            phase = Phase.IDLE
            idleReason = if (bluetoothEnabled()) SibionicsIdleReason.NEEDS_SCAN else SibionicsIdleReason.BLUETOOTH_OFF
            publishStatus()
            return false
        }
        // Preserve the false return above: shared orchestration uses it to
        // start scanning when the device/address has not been found yet.
        if (startupRecoveryIndex > 1) {
            recoverStartupCheckpoint()
            return true
        }
        // This attempt replaces any reconnect still waiting; letting that one run
        // later would tear down the connection this call is making.
        cancelScheduledReconnect()
        phase = Phase.CONNECTING
        publishStatus()
        val scheduled = super.connectDevice(delayMillis)
        if (scheduled) {
            // A denied shared connection (e.g. the peer still holds this
            // lane) must not spend the one reservation while waiting.
            beginPendingHandoffLivePriority()
            armConnectCallbackTimeout(delayMillis)
        } else if (phase == Phase.CONNECTING) {
            handler.removeCallbacks(connectCallbackTimeoutRunnable)
            phase = Phase.IDLE
            idleReason = if (bluetoothEnabled()) SibionicsIdleReason.NONE else SibionicsIdleReason.BLUETOOTH_OFF
            publishStatus()
        }
        return scheduled
    }

    /** Called under connectDevice's monitor; no BLE session exists during recovery. */
    private fun recoverStartupCheckpoint() {
        if (startupRecoveryRunning || rebuildExecutor.isShutdown) return
        startupRecoveryRunning = true
        val recoveryGeneration = startupRecoveryGeneration
        val nextIndex = startupRecoveryIndex
        val generation = rebuildGeneration
        val selection = algorithmSelection
        val variantSnapshot = variant
        val code = shortCode
        val sensitivitySnapshot = sensitivity
        publishStatus()
        rebuildExecutor.execute {
            val result = runCatching {
                val sources = SibionicsStartupRecovery.sourcesForCheckpoint(
                    sampleJournal?.snapshot().orEmpty(), nextIndex, variantSnapshot,
                ) ?: return@runCatching null
                buildAlgorithmRebuild(sources, selection, variantSnapshot, code, sensitivitySnapshot)
            }.onFailure {
                Log.stack(SibionicsConstants.TAG, "startup journal recovery", it)
            }.getOrNull()
            handler.post {
                synchronized(this@SibionicsBleManager) {
                    if (recoveryGeneration != startupRecoveryGeneration) return@synchronized
                    startupRecoveryRunning = false
                    if (stop || uiPaused) {
                        publishStatus()
                        return@synchronized
                    }
                    if (generation != rebuildGeneration || selection != algorithmSelection ||
                        variantSnapshot != variant || code != shortCode || sensitivitySnapshot != sensitivity
                    ) {
                        connectDevice(0)
                        return@synchronized
                    }
                    startupRecoveryIndex = 0
                    if (result != null && result.context.hasExactContinuation(nextIndex)) {
                        synchronized(algorithmLock) {
                            algorithm = result.context
                            lastIndex = nextIndex
                            lastLiveAlgorithmIndexSeen = nextIndex - 1
                            algorithmStateDirty = true
                            lastIndexDirty = true
                            flushAlgorithmCheckpointIfDirty()
                        }
                        Log.i(SibionicsConstants.TAG, "restored algorithm from local journal idx=$nextIndex")
                    } else {
                        beginAlgorithmRehydration(nextIndex, "no complete local checkpoint inputs")
                    }
                    connectDevice(0)
                }
            }
        }
    }

    @Synchronized
    override fun softDisconnect() {
        startupRecoveryGeneration++
        startupRecoveryRunning = false
        notificationDispatcher.invalidateSession()
        uiPaused = true
        stop = true
        advertisementRecovery.stop()
        batteryLevelChar = null
        resetBatterySession()
        handler.removeCallbacksAndMessages(null)
        mBluetoothGatt?.let(retiredGatts::add)
        disconnectedGatt = null
        // Explicit closure clears the shared local-GATT proof itself, rather
        // than relying on a now-retired physical callback to clear it later.
        closeGattTransport()
        mActiveBluetoothDevice = null
        linkWatchdogArmed = false
        reconnectDueAtMs = 0L
        phase = Phase.IDLE
        idleReason = SibionicsIdleReason.NONE
        publishStatus()
    }

    @Synchronized
    override fun softReconnect() {
        uiPaused = false
        stop = false
        advertisementRecovery.stop()
        phase = Phase.IDLE
        idleReason = SibionicsIdleReason.NONE
        connectDevice(0)
    }

    override fun onBluetoothAdapterUnavailable() {
        advertisementRecovery.stop()
        cancelScheduledReconnect()
        prepareForReconnect()
        idleReason = SibionicsIdleReason.BLUETOOTH_OFF
        publishStatus()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        Log.i(SibionicsConstants.TAG, "terminateManagedSensor serial=$SerialNumber wipeData=$wipeData")
        preserveResumeStateOnRemoval = !wipeData
        if (preserveResumeStateOnRemoval) flushAlgorithmCheckpointIfDirty()
        softDisconnect()
        rebuildGeneration++
        if (wipeData) sampleJournal?.clear()
        Applic.app?.let {
            if (wipeData) SibionicsPeerTimeline.clearForSensor(it, SerialNumber)
            SibionicsRegistry.removeSensor(
                context = it,
                sensorId = SerialNumber,
                preserveResumeState = preserveResumeStateOnRemoval,
            )
        }
        // The owning removal flow calls SensorBluetooth.sensorEnded() after
        // persistence is gone. Reconciling here is re-entrant: it can free this
        // callback while terminateManagedSensor() is still executing.
        UiRefreshBus.requestStatusRefresh()
    }

    override fun removeManagedPersistence(context: Context) {
        if (!preserveResumeStateOnRemoval) {
            SibionicsSampleJournal(sampleJournalFile(context, SerialNumber)).clear()
            SibionicsPeerTimeline.clearForSensor(context, SerialNumber)
        }
        SibionicsRegistry.removeSensor(
            context = context,
            sensorId = SerialNumber,
            preserveResumeState = preserveResumeStateOnRemoval,
        )
    }

    override fun close() {
        notificationDispatcher.invalidateSession()
        advertisementRecovery.stop()
        batteryLevelChar = null
        resetBatterySession()
        handler.removeCallbacksAndMessages(null)
        rebuildGeneration++
        rebuildExecutor.shutdownNow()
        runCatching { handlerThread.quitSafely() }
        super.close()
    }

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        val scanned = SibionicsConstants.normalizeBleAddress(address)
        val known = knownBleAddress()
        if (known != null && scanned != null && known.equals(scanned, ignoreCase = true)) return true

        val name = SibionicsConstants.normalizeBleName(deviceName)
        if (name.isBlank()) return false
        val rec = record ?: SibionicsRegistry.findRecord(Applic.app, SerialNumber)
        val ctx = Applic.app
        if (rec != null && ctx != null && SibionicsRegistry.canClaimUnboundSibionics2Device(
                record = rec,
                records = SibionicsRegistry.persistedRecords(ctx),
                deviceName = name,
                address = scanned,
            )
        ) {
            Log.i(SibionicsConstants.TAG, "binding unbound Sibionics 2 ${rec.sensorId} to $name/$scanned")
            pendingMatchedBleName = name
            return true
        }
        val bleAlias = SibionicsConstants.normalizeBleName(rec?.bleName)
        if (matchesBleNameAlias(name, bleAlias)) return true
        val embeddedBle = SibionicsRegistry.deriveBleName(rec?.displayName)
            ?: SibionicsRegistry.deriveBleName(SibionicsConstants.stripManagedPrefix(SerialNumber))
        if (matchesBleNameAlias(name, embeddedBle)) return true
        val display = SibionicsConstants.normalizeBleName(rec?.displayName)
        val stripped = SibionicsConstants.normalizeBleName(SibionicsConstants.stripManagedPrefix(SerialNumber))
        if (matchesQrShortName(name, display) || matchesQrShortName(name, stripped)) return true
        return display.isNotBlank() && (
            name.equals(display, ignoreCase = true) ||
                display.contains(name, ignoreCase = true) ||
                name.endsWith(display.takeLast(6), ignoreCase = true) ||
                display.endsWith(name.takeLast(6), ignoreCase = true)
            ) ||
            stripped.isNotBlank() && (
                name.equals(stripped, ignoreCase = true) ||
                    stripped.contains(name, ignoreCase = true) ||
                    name.endsWith(stripped.takeLast(6), ignoreCase = true) ||
                    stripped.endsWith(name.takeLast(6), ignoreCase = true)
                )
    }

    private fun matchesBleNameAlias(advertisedName: String, alias: String?): Boolean {
        val normalizedAlias = SibionicsConstants.normalizeBleName(alias)
        if (advertisedName.length < 6 || normalizedAlias.length < 6) return false
        return advertisedName.equals(normalizedAlias, ignoreCase = true) ||
            advertisedName.endsWith(normalizedAlias.takeLast(6), ignoreCase = true) ||
            normalizedAlias.endsWith(advertisedName.takeLast(6), ignoreCase = true)
    }

    private fun matchesQrShortName(advertisedName: String, qrShortName: String?): Boolean {
        val normalizedQr = SibionicsConstants.normalizeBleName(qrShortName)
        if (advertisedName.length < 8 || normalizedQr.length < 8) return false
        // Native QR identity uses the trailing 11-char SI name; some BLE local names embed
        // that SI name's first four chars as their suffix (e.g. QR 46HU804EBJ4 ↔ ...46HU).
        return advertisedName.endsWith(normalizedQr.take(4), ignoreCase = true)
    }

    override fun setDeviceAddress(address: String?) {
        super.setDeviceAddress(address)
        val normalized = SibionicsConstants.normalizeBleAddress(address) ?: return
        val ctx = Applic.app ?: return
        val rec = record ?: SibionicsRegistry.findRecord(ctx, SerialNumber)
        if (rec != null) {
            record = SibionicsRegistry.ensureSensorRecord(
                context = ctx,
                rawInput = rec.displayName,
                address = normalized,
                displayName = rec.displayName,
                variant = rec.variant,
                shortCodeOverride = shortCode,
                bleNameOverride = pendingMatchedBleName.takeIf { it.isNotBlank() } ?: rec.bleName,
            )
        }
    }

    @Synchronized
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        observeApplicationTransportState(gatt, newState)
        // SuperGattCallback assigns the GATT returned by connectGatt under this same
        // monitor. Only that attempt may alter shared ownership or notification proof.
        if (gatt === mBluetoothGatt && gatt !in retiredGatts) {
            noteFirstGattCallback("onConnectionStateChange", gatt)
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (!stop && disconnectedGatt !== gatt) {
                        super.onConnectionStateChange(gatt, status, newState)
                        notificationDispatcher.beginSession()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    disconnectedGatt = gatt
                    super.onConnectionStateChange(gatt, status, newState)
                    notificationDispatcher.invalidateSession()
                }
            }
        }
        handler.post { handleConnectionStateChange(gatt, status, newState) }
    }

    @Synchronized
    private fun handleConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (gatt !== mBluetoothGatt || gatt in retiredGatts) {
            val newlyRetired = retiredGatts.add(gatt)
            Log.d(SibionicsConstants.TAG, "ignore stale GATT callback state=$newState serial=$SerialNumber")
            if (newlyRetired) runCatching { gatt.close() }
            return
        }
        // Pausing suppresses setup/reconnect, not actual disconnect cleanup. In
        // particular a fresh STREAMING phase must not survive a physical release.
        if (newState != BluetoothProfile.STATE_DISCONNECTED && (stop || disconnectedGatt === gatt)) return
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                advertisementRecovery.stop()
                handler.removeCallbacks(connectCallbackTimeoutRunnable)
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                resetKeyGroupRotation()
                connectionPrioritySettled = false
                highPriorityCapArmed = false
                handler.removeCallbacks(highPriorityCapRunnable)
                gatt.device?.address?.let { setDeviceAddress(it) }
                connectTime = System.currentTimeMillis()
                handshakeRestartsThisConnection = 0
                if (SibionicsLinkPolicy.isTransportNotice(linkNotice)) clearLinkNotice()
                unrequestedPageSeenThisConnection = false
                unrequestedPageCountedThisConnection = false
                connectionRequestedBackfillPage = false
                connectionIsSessionProbe = false
                restartDownloadPending = false
                loggedStaleLiveThisConnection = false
                handler.removeCallbacks(backfillPageSettleRunnable)
                clearPendingWrite()
                phase = Phase.DISCOVERING
                armSetupStageTimeout()
                publishStatus()
                runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                handler.postDelayed({ runCatching { gatt.discoverServices() } }, 250L)
                UiRefreshBus.requestStatusRefresh()
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                val failedDuringConnect = phase == Phase.CONNECTING
                // A drop once streaming is how the sensor ends every page; one before
                // the first byte of data is the link failing, which the card reports.
                if (status != BluetoothGatt.GATT_SUCCESS && phase.ordinal < Phase.REQUESTING_DATA.ordinal) {
                    noteLink(SibionicsLinkNotice.LINK_STATUS, status)
                }
                handler.removeCallbacks(connectCallbackTimeoutRunnable)
                handler.removeCallbacks(setupStageTimeoutRunnable)
                Log.i(SibionicsConstants.TAG, "disconnected status=$status serial=$SerialNumber")
                finishPostResetDisconnectGuard()
                clearPendingWrite()
                handler.removeCallbacks(backfillPageSettleRunnable)
                service = null
                notifyChar = null
                writeChar = null
                batteryLevelChar = null
                resetBatterySession()
                phase = Phase.IDLE
                idleReason = SibionicsIdleReason.NONE
                retiredGatts.add(gatt)
                mBluetoothGatt = null
                disconnectedGatt = null
                runCatching { gatt.close() }
                mActiveBluetoothDevice = null
                handler.removeCallbacks(chinesePollRunnable)
                handler.removeCallbacks(streamingTimeoutRunnable)
                handler.removeCallbacks(handshakeTimeoutRunnable)
                handler.removeCallbacks(authTimeoutRunnable)
                handler.removeCallbacks(chineseProbeTimeoutRunnable)
                handler.removeCallbacks(chineseDataTimeoutRunnable)
                handler.removeCallbacks(highPriorityCapRunnable)
                if (!stop && !uiPaused) {
                    if (!beginAdvertisementRecovery(
                            reason = "connect failed status=$status",
                            failedDuringConnect = failedDuringConnect,
                        )
                    ) {
                        // Mid-backlog the sensor ends every page by dropping the
                        // link; the next page is waiting, so do not sit out the
                        // full delay before asking for it.
                        val delay = if (historyTransferActive || algorithmRehydrating) {
                            BACKLOG_RECONNECT_DELAY_MS
                        } else {
                            RECONNECT_DELAY_MS
                        }
                        scheduleReconnect("disconnect status=$status", delay)
                    }
                }
                publishStatus()
            }
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (!isCurrentGattCallback(gatt, "services discovered")) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            handler.removeCallbacks(setupStageTimeoutRunnable)
            noteLink(SibionicsLinkNotice.SERVICE_MISSING, status)
            scheduleReconnect("discover failed status=$status")
            return
        }
        service = gatt.getService(SibionicsConstants.SERVICE_FF30)
        val svc = service
        if (svc == null) {
            handler.removeCallbacks(setupStageTimeoutRunnable)
            noteLink(SibionicsLinkNotice.SERVICE_MISSING)
            scheduleReconnect("missing FF30 service")
            return
        }
        notifyChar = svc.getCharacteristic(SibionicsConstants.CHAR_NOTIFY_FF31)
        writeChar = svc.getCharacteristic(SibionicsConstants.CHAR_WRITE_FF32)
        resetBatterySession()
        batteryLevelChar = gatt.getService(SibionicsBattery.SERVICE)
            ?.getCharacteristic(SibionicsBattery.LEVEL_CHARACTERISTIC)
        Log.d(
            SibionicsConstants.TAG,
            "standard battery characteristic available=${batteryLevelChar != null} serial=$SerialNumber",
        )
        if (notifyChar == null || writeChar == null) {
            handler.removeCallbacks(setupStageTimeoutRunnable)
            noteLink(SibionicsLinkNotice.SERVICE_MISSING)
            scheduleReconnect("missing FF31/FF32")
            return
        }
        phase = Phase.ENABLING_NOTIFY
        armSetupStageTimeout()
        enableNotify(gatt, notifyChar!!)
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (!isCurrentGattCallback(gatt, "descriptor write")) return
        if (descriptor.characteristic?.uuid == SibionicsConstants.CHAR_NOTIFY_FF31) {
            handler.removeCallbacks(setupStageTimeoutRunnable)
            if (pendingResetCommand) {
                pendingResetCommand = false
                if (!writeResetCommand("pending")) {
                    pendingResetCommand = true
                    scheduleReconnect("pending reset write failed")
                }
                return
            }
            // One read here, before any notification is flowing, and it completes cleanly —
            // it was the stabilization retries fired into the history burst that collided, and
            // those now wait for a live sample. Without this the card shows 0% until backfill
            // ends, because the snapshot reports 0 rather than the -1 the UI treats as unknown.
            requestBatteryRead(BatteryReadPurpose.SETUP)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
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

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(SibionicsConstants.TAG, "write ${characteristic.uuid} failed status=$status")
        }
        // The stack is free again: a write refused as busy can go out now.
        if (isCurrentGatt(gatt)) handler.post { retryPendingWrite("write completed") }
    }

    // legacy BluetoothGattCallback overload: the platform still invokes it below API 33
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (!isCurrentGattCallback(gatt, "notification")) return
        if (characteristic.uuid == SibionicsConstants.CHAR_NOTIFY_FF31) {
            notificationDispatcher.dispatch(characteristic.value ?: ByteArray(0))
        }
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        if (!isCurrentGattCallback(gatt, "notification")) return
        if (characteristic.uuid == SibionicsConstants.CHAR_NOTIFY_FF31) {
            notificationDispatcher.dispatch(value)
        }
    }

    private fun isCurrentGattCallback(gatt: BluetoothGatt, callback: String): Boolean {
        if (!isCurrentGatt(gatt)) {
            Log.d(SibionicsConstants.TAG, "ignore stale GATT $callback serial=$SerialNumber")
            return false
        }
        return true
    }

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean {
        val activeGatt = mBluetoothGatt
        return gatt === activeGatt && gatt !in retiredGatts && disconnectedGatt !== gatt
    }

    private fun handleCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int,
    ) {
        if (characteristic.uuid != SibionicsBattery.LEVEL_CHARACTERISTIC) return
        if (!isCurrentGattCallback(gatt, "battery read")) return
        handler.post {
            if (!isCurrentGatt(gatt)) return@post
            val purpose = batteryReadPurpose ?: return@post
            batteryReadPurpose = null
            handler.removeCallbacks(batteryReadTimeoutRunnable)
            val percent = if (status == BluetoothGatt.GATT_SUCCESS) {
                SibionicsBattery.parsePercent(value)
            } else {
                null
            }
            if (percent != null) {
                lastBatteryPercent = percent
                Log.i(SibionicsConstants.TAG, "standard battery level=$percent% serial=$SerialNumber")
                UiRefreshBus.requestStatusRefresh()
            } else {
                Log.w(
                    SibionicsConstants.TAG,
                    "standard battery read failed status=$status bytes=${value.size} serial=$SerialNumber",
                )
            }
            finishBatteryRead(purpose, percent)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestBatteryRead(purpose: BatteryReadPurpose): Boolean {
        val gatt = mBluetoothGatt ?: return false
        val characteristic = batteryLevelChar
        if (characteristic == null) {
            if (purpose == BatteryReadPurpose.SETUP) startProtocolProbe()
            return false
        }
        if (batteryReadPurpose != null) return false
        if (purpose != BatteryReadPurpose.SETUP && phase != Phase.STREAMING) return false
        // A GATT connection carries one operation at a time. Reading the battery in the middle
        // of a history burst leaves the read queued behind the notification stream until it
        // times out, and the stabilization loop answers a timeout by asking again — three
        // attempts landed inside the same second before the link dropped. Backfill owns the
        // connection; battery is not urgent and waits for the stream to catch up.
        if (purpose != BatteryReadPurpose.SETUP && lastLiveIndexSeen < 0) {
            if (purpose == BatteryReadPurpose.STABILIZATION) {
                scheduleBatteryStabilization()
            } else {
                schedulePeriodicBatteryRefresh(resetDelay = true)
            }
            return false
        }
        batteryReadPurpose = purpose
        val started = runCatching { gatt.readCharacteristic(characteristic) }
            .onFailure { Log.stack(SibionicsConstants.TAG, "read standard battery level", it) }
            .getOrDefault(false)
        if (!started) {
            batteryReadPurpose = null
            finishBatteryRead(purpose, percent = null)
            return false
        }
        handler.removeCallbacks(batteryReadTimeoutRunnable)
        handler.postDelayed(batteryReadTimeoutRunnable, BATTERY_READ_TIMEOUT_MS)
        return true
    }

    private fun finishBatteryRead(purpose: BatteryReadPurpose, percent: Int?) {
        if (purpose == BatteryReadPurpose.SETUP || purpose == BatteryReadPurpose.STABILIZATION) {
            batterySessionAttemptCount++
            if (percent != null) batterySessionSamples.add(percent)
            val decision = SibionicsBattery.stabilizationDecision(
                batterySessionAttemptCount,
                batterySessionSamples,
            )
            Log.i(
                SibionicsConstants.TAG,
                "battery stabilization=$decision attempts=$batterySessionAttemptCount " +
                    "samples=${batterySessionSamples.joinToString()} serial=$SerialNumber",
            )
            when (decision) {
                SibionicsBattery.StabilizationDecision.CONTINUE -> {
                    if (phase == Phase.STREAMING) scheduleBatteryStabilization()
                }
                SibionicsBattery.StabilizationDecision.STABLE,
                SibionicsBattery.StabilizationDecision.EXHAUSTED -> {
                    batteryStabilizationComplete = true
                    schedulePeriodicBatteryRefresh(resetDelay = true)
                }
            }
        } else {
            schedulePeriodicBatteryRefresh(resetDelay = true)
        }
        if (purpose == BatteryReadPurpose.SETUP) startProtocolProbe()
    }

    private fun scheduleBatteryRefreshAfterStreaming() {
        if (batteryLevelChar == null || batteryReadPurpose != null) return
        if (batteryStabilizationComplete) {
            schedulePeriodicBatteryRefresh()
        } else {
            scheduleBatteryStabilization()
        }
    }

    private fun scheduleBatteryStabilization() {
        if (batteryStabilizationScheduled) return
        batteryStabilizationScheduled = true
        handler.postDelayed(batteryStabilizationRunnable, BATTERY_STABILIZATION_INTERVAL_MS)
    }

    private fun schedulePeriodicBatteryRefresh(resetDelay: Boolean = false) {
        if (batteryLevelChar == null) return
        if (batteryPeriodicScheduled && !resetDelay) return
        handler.removeCallbacks(batteryPeriodicRunnable)
        batteryPeriodicScheduled = true
        handler.postDelayed(batteryPeriodicRunnable, BATTERY_PERIODIC_INTERVAL_MS)
    }

    private fun resetBatterySession() {
        batteryReadPurpose = null
        batteryStabilizationComplete = false
        batterySessionAttemptCount = 0
        batterySessionSamples.clear()
        batteryStabilizationScheduled = false
        batteryPeriodicScheduled = false
        manualBatteryRefreshQueued = false
        handler.removeCallbacks(batteryReadTimeoutRunnable)
        handler.removeCallbacks(batteryStabilizationRunnable)
        handler.removeCallbacks(batteryPeriodicRunnable)
    }

    private fun startProtocolProbe() {
        handler.removeCallbacks(setupStageTimeoutRunnable)
        when (protocolMode) {
            SibionicsConstants.ProtocolMode.CHINESE -> {
                sendChineseDataRequest(probing = false)
                scheduleChineseDataTimeout()
            }
            SibionicsConstants.ProtocolMode.V120 -> sendAuthPacket()
            SibionicsConstants.ProtocolMode.UNKNOWN -> {
                sendChineseDataRequest(probing = true)
                scheduleChineseProbeTimeout()
            }
        }
    }

    private fun handleIncoming(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (discardNotificationsUntilResetDisconnect) {
            if (!loggedDiscardedPostResetNotification) {
                loggedDiscardedPostResetNotification = true
                Log.i(SibionicsConstants.TAG, "discarding buffered pre-reset notifications until disconnect")
            }
            return
        }
        if (bytes.size >= 2 && bytes[0] == 0xAA.toByte() && bytes[1] == 0x55.toByte()) {
            handleChinese(SibionicsProtocol.parseChinese(bytes))
            return
        }
        if (protocolMode == SibionicsConstants.ProtocolMode.UNKNOWN || phase == Phase.PROBING_CHINESE) {
            val chinese = SibionicsProtocol.parseChinese(bytes)
            if (chinese is SibionicsProtocol.ParseResult.V120AuthRequired) {
                switchToV120("auth marker")
                return
            }
        }
        handleV120(SibionicsProtocol.parseV120(bytes))
    }

    private fun handleChinese(result: SibionicsProtocol.ParseResult) {
        when (result) {
            is SibionicsProtocol.ParseResult.ChineseEcho -> {
                if (protocolMode == SibionicsConstants.ProtocolMode.UNKNOWN) {
                    protocolMode = SibionicsConstants.ProtocolMode.CHINESE
                    Applic.app?.let { SibionicsRegistry.saveProtocolMode(it, SerialNumber, protocolMode) }
                }
                noteChineseProtocol()
                handler.removeCallbacks(chineseProbeTimeoutRunnable)
                handler.removeCallbacks(chineseDataTimeoutRunnable)
                if (phase != Phase.STREAMING) {
                    phase = Phase.REQUESTING_DATA
                    publishStatus()
                    scheduleChineseDataTimeout()
                }
            }

            is SibionicsProtocol.ParseResult.ChineseData -> {
                if (protocolMode != SibionicsConstants.ProtocolMode.CHINESE) {
                    protocolMode = SibionicsConstants.ProtocolMode.CHINESE
                    Applic.app?.let { SibionicsRegistry.saveProtocolMode(it, SerialNumber, protocolMode) }
                }
                noteChineseProtocol()
                handler.removeCallbacks(chineseProbeTimeoutRunnable)
                handler.removeCallbacks(chineseDataTimeoutRunnable)
                phase = Phase.STREAMING
                noteSessionProgress()
                processChineseEntries(result.entries)
                scheduleChinesePoll()
                scheduleStreamingTimeout()
            }

            is SibionicsProtocol.ParseResult.V120AuthRequired -> switchToV120("chinese parser requested V120")
            is SibionicsProtocol.ParseResult.ChecksumError -> {
                Log.w(SibionicsConstants.TAG, "Chinese checksum error ${SibionicsProtocol.toHex(result.plaintext)}")
            }
            is SibionicsProtocol.ParseResult.Unknown -> {
                Log.w(SibionicsConstants.TAG, "Chinese unknown ${SibionicsProtocol.toHex(result.bytes)}")
            }
            else -> Unit
        }
    }

    /**
     * AA55 says which protocol the firmware speaks — which [protocolMode] already records — not
     * which type the user set this sensor up as. Re-typing on it is how a sensor used to rename
     * itself mid-session, so it is only reported.
     */
    private fun noteChineseProtocol() {
        if (variant == SibionicsConstants.Variant.CHINESE || loggedChineseProtocolMismatch) return
        loggedChineseProtocolMismatch = true
        Log.w(
            SibionicsConstants.TAG,
            "sensor speaks the Chinese protocol but was set up as ${variant.id}; keeping the type " +
                "chosen at setup serial=$SerialNumber",
        )
    }

    private fun handleV120(result: SibionicsProtocol.ParseResult) {
        when (result) {
            is SibionicsProtocol.ParseResult.Handshake -> handleV120Handshake(result.response)
            is SibionicsProtocol.ParseResult.V120Data -> {
                confirmProtocolMode(SibionicsConstants.ProtocolMode.V120)
                handler.removeCallbacks(handshakeTimeoutRunnable)
                phase = Phase.STREAMING
                noteSessionProgress()
                armHighPriorityCap()
                processV120Entries(result.entries)
                scheduleStreamingTimeout()
            }
            is SibionicsProtocol.ParseResult.V120AuthRequired -> switchToV120("auth marker")
            is SibionicsProtocol.ParseResult.ChecksumError -> {
                Log.w(SibionicsConstants.TAG, "V120 checksum error ${SibionicsProtocol.toHex(result.plaintext)}")
            }
            is SibionicsProtocol.ParseResult.Unknown -> {
                Log.w(SibionicsConstants.TAG, "V120 unknown ${SibionicsProtocol.toHex(result.bytes)}")
            }
            else -> Unit
        }
    }

    private fun handleV120Handshake(response: SibionicsProtocol.ResponseType) {
        when (response) {
            SibionicsProtocol.ResponseType.AUTH_ACCEPTED -> {
                if (phase != Phase.AUTHENTICATING) {
                    logIgnoredV120Handshake(response)
                    return
                }
                clearV120StepTimeouts()
                protocolMode = SibionicsConstants.ProtocolMode.V120
                Applic.app?.let { context ->
                    SibionicsRegistry.saveProtocolMode(context, SerialNumber, protocolMode)
                }
                // This ACK is decrypted with the fixed master key, so it reads the same whichever
                // registration key was sent: it is not evidence that the key was right, let alone
                // that the sensor is something other than what setup recorded. A sensor that only
                // gets here on a fallback group will stream nothing and drop the link.
                val authenticatedVariant = authCandidateVariant ?: variant
                if (authenticatedVariant != variant) {
                    Log.w(
                        SibionicsConstants.TAG,
                        "auth ACK on the fallback ${authenticatedVariant.id} key group (attempt " +
                            "$keyGroupIndex); ${variant.id} did not answer serial=$SerialNumber",
                    )
                }
                synchronized(algorithmLock) {
                    algorithm.configure(shortCode, sensitivity, variant, algorithmSelection)
                }
                phase = Phase.ACTIVATING
                publishStatus()
                writeCommand(SibionicsProtocol.buildActivationPacket(), "activation", retryWhenBusy = true)
                scheduleHandshakeTimeout()
            }
            SibionicsProtocol.ResponseType.TIME_SYNC_NEEDED -> {
                if (phase == Phase.SYNCING_TIME || phase == Phase.REQUESTING_DATA || phase == Phase.STREAMING) {
                    logIgnoredV120Handshake(response)
                    return
                }
                clearV120StepTimeouts()
                phase = Phase.SYNCING_TIME
                writeCommand(SibionicsProtocol.buildTimeSyncPacket(), "time-sync", retryWhenBusy = true)
                scheduleHandshakeTimeout()
            }
            SibionicsProtocol.ResponseType.DATA_REQUESTED -> {
                if (phase == Phase.REQUESTING_DATA || phase == Phase.STREAMING) {
                    logIgnoredV120Handshake(response)
                    // The sensor asks again when our request never arrived.
                    if (phase == Phase.REQUESTING_DATA) retryPendingWrite("sensor repeated DATA_REQUESTED")
                    return
                }
                clearV120StepTimeouts()
                phase = Phase.REQUESTING_DATA
                writeCommand(
                    SibionicsProtocol.buildDataRequestPacket(nextDataRequestIndex()),
                    "data-request",
                    retryWhenBusy = true,
                )
                scheduleHandshakeTimeout()
            }
            SibionicsProtocol.ResponseType.STREAMING_READY -> {
                clearV120StepTimeouts()
                phase = Phase.STREAMING
                publishStatus()
                scheduleStreamingTimeout()
            }
        }
    }

    private fun logIgnoredV120Handshake(response: SibionicsProtocol.ResponseType) {
        Log.d(SibionicsConstants.TAG, "ignoring duplicate V120 $response in phase=$phase serial=$SerialNumber")
    }

    private fun clearV120StepTimeouts() {
        handler.removeCallbacks(handshakeTimeoutRunnable)
        handler.removeCallbacks(authTimeoutRunnable)
    }

    private fun switchToV120(reason: String) {
        handler.removeCallbacks(chineseProbeTimeoutRunnable)
        handler.removeCallbacks(chineseDataTimeoutRunnable)
        handler.removeCallbacks(authTimeoutRunnable)
        protocolMode = SibionicsConstants.ProtocolMode.V120
        resetKeyGroupRotation()
        Applic.app?.let { SibionicsRegistry.saveProtocolMode(it, SerialNumber, protocolMode) }
        Log.i(SibionicsConstants.TAG, "switching to V120: $reason")
        sendAuthPacket()
    }

    private fun confirmProtocolMode(mode: SibionicsConstants.ProtocolMode) {
        if (protocolMode == mode) return
        protocolMode = mode
        Applic.app?.let { SibionicsRegistry.saveProtocolMode(it, SerialNumber, mode) }
        UiRefreshBus.requestStatusRefresh()
    }

    private fun sendAuthPacket() {
        val groups = keyGroups()
        if (groups.isEmpty()) {
            // Cannot happen with the built-in key table; never leave the link hanging on it.
            Log.e(SibionicsConstants.TAG, "no V120 key group for ${variant.id} serial=$SerialNumber")
            noteLink(SibionicsLinkNotice.AUTH_FAILED)
            phase = Phase.ERROR
            scheduleReconnect("no V120 key")
            return
        }
        val selected = groups[keyGroupIndex.coerceIn(0, groups.lastIndex)]
        authCandidateVariant = selected
        sessionKey = SibionicsProtocol.deriveSessionKey(selected)
        val key = sessionKey
        if (key == null) {
            tryNextKeyGroup("key derivation failed")
            return
        }
        phase = Phase.AUTHENTICATING
        publishStatus()
        writeCommand(
            SibionicsProtocol.buildAuthPacket(SibionicsConstants.macBytes(mActiveDeviceAddress), key),
            "auth",
            retryWhenBusy = true,
        )
        scheduleAuthTimeout()
    }

    private fun tryNextKeyGroup(reason: String) {
        val groups = keyGroups()
        keyGroupIndex++
        if (keyGroupIndex >= groups.size) {
            resetKeyGroupRotation()
            phase = Phase.ERROR
            noteLink(SibionicsLinkNotice.AUTH_FAILED)
            Log.w(SibionicsConstants.TAG, "V120 auth failed: $reason")
            scheduleReconnect("auth failed")
            return
        }
        Log.i(SibionicsConstants.TAG, "V120 auth retry: $reason -> ${groups[keyGroupIndex].id}")
        sendAuthPacket()
    }

    /**
     * Frozen for the life of the connection: [keyGroupIndex] indexes into this list, so confirming
     * a variant or moving the hint mid-connection must not renumber the groups underneath it.
     */
    private fun keyGroups(): List<SibionicsConstants.Variant> =
        connectionKeyGroups.ifEmpty {
            SibionicsVariantLock.keyOrder(variant)
                .also { connectionKeyGroups = it }
        }

    private fun resetKeyGroupRotation() {
        keyGroupIndex = 0
        authCandidateVariant = null
        connectionKeyGroups = emptyList()
    }

    private fun sendChineseDataRequest(probing: Boolean) {
        protocolMode = if (protocolMode == SibionicsConstants.ProtocolMode.UNKNOWN) {
            SibionicsConstants.ProtocolMode.UNKNOWN
        } else {
            SibionicsConstants.ProtocolMode.CHINESE
        }
        if (probing) {
            phase = Phase.PROBING_CHINESE
            publishStatus()
        } else if (phase != Phase.STREAMING) {
            phase = Phase.REQUESTING_DATA
            publishStatus()
        }
        val packet = SibionicsProtocol.buildChineseDataRequest(
            nextDataRequestIndex().coerceAtLeast(1),
            SibionicsConstants.macBytes(mActiveDeviceAddress),
        )
        writeCommand(packet, "chinese-data-request", retryWhenBusy = true)
    }

    /** Only this driver’s raw BLE observations can annotate its synced history. */
    internal fun wearSequenceTimes(requestedSeconds: Set<Long>): SibionicsPeerTimes? {
        if (protocolMode != SibionicsConstants.ProtocolMode.CHINESE) return null
        val session = startTimeMs
        val generation = rebuildGeneration
        val samples = sampleJournal?.samplesAtSeconds(requestedSeconds, variant.ordinal) ?: return null
        return SibionicsPeerTimeline.fromJournal(session, samples, requestedSeconds)
            ?.takeIf { session == startTimeMs && generation == rebuildGeneration }
    }

    private fun processChineseEntries(entries: List<SibionicsProtocol.ChineseEntry>) {
        if (entries.isEmpty()) {
            publishStatus()
            return
        }
        observeCalibrationRevision()
        val now = System.currentTimeMillis()
        val packetTimes = entries.sortedBy { it.index }.map { entry ->
            entry to sanitizeSampleTime(entry.eventTimeMs(now))
        }
        if (restartDownloadPending) return
        // A retransmitted Chinese record gets a different receipt-relative time.
        // Read exact-index evidence before classifying a session restart, which
        // would irreversibly clear it. Never extrapolate an unseen index's date.
        val peerTimes = Applic.app?.let { context ->
            runCatching { SibionicsPeerTimeline.resolve(SibionicsPeerTimeline.fileFor(context, SerialNumber, startTimeMs), startTimeMs, entries, now) }
                .onFailure { Log.stack(SibionicsConstants.TAG, "read peer timestamp evidence", it) }.getOrNull()
        }.orEmpty()
        val localSamples = entries.mapNotNull { entry -> sampleJournal?.sampleFor(entry.index)?.let { entry.index to it } }.toMap()
        val knownCursor = if (algorithmRehydrating) maxOf(lastIndex, rehydrationTargetIndex) else lastIndex
        val plan = SibionicsPeerTimeline.planChineseBatch(
            packetTimes, localSamples, peerTimes, variant.ordinal, startTimeMs, knownCursor,
            latestReadingTimeMs, algorithmRehydrating, now,
        )
        if (!applySessionRestart(plan.sessionSamples, knownCursor, plan.restartedAtMs)) return
        val ordered = plan.ordered
        // Counted after the session check, so a restart's reset of the counters
        // does not wipe the page that proved it.
        updateChineseHistoryProgress(ordered.map { (entry, _) -> entry })
        // Every page is journal input, including ones behind the cursor: a
        // backfill fetches exactly those, and the journal de-duplicates by index.
        sampleJournal?.appendAll(ordered.map { (entry, time) ->
            SibionicsSourceSample(
                index = entry.index,
                timestampMs = time.timestampMs,
                rawMmol = entry.rawMmol,
                temperatureC = entry.temperatureC,
                impedance = entry.rawImpedance.toFloat(),
                variantId = variant.ordinal,
            )
        })
        val emitted = ordered
            .mapNotNull { (entry, time) ->
                processEntry(
                    index = entry.index,
                    rawMmol = entry.rawMmol,
                    rawMgdl = entry.rawMgdl,
                    temperatureC = entry.temperatureC,
                    impedance = entry.rawImpedance.toFloat(),
                    eventMs = time.timestampMs,
                    live = time.live,
                )
            }
        flushAlgorithmCheckpointIfDirty()
        storeAndPublish(emitted)
        maybeScheduleInitialLocalRebuild()
        val hasLive = ordered.any { (_, time) -> time.live }
        if (!plan.reachedHistoryEnd) {
            historyTransferActive = true
            lastHistoryPageMs = System.currentTimeMillis()
        }
        updateHistoryStatus(resultHasLive = hasLive, reachedHistoryEnd = plan.reachedHistoryEnd)
        afterEntryBatch(hasLive)
    }

    private fun processV120Entries(entries: List<SibionicsProtocol.V120Entry>) {
        if (entries.isEmpty()) {
            publishStatus()
            return
        }
        observeCalibrationRevision()
        val now = System.currentTimeMillis()
        val ordered = entries.sortedBy { it.index }
        val sessionSamples = ordered.map { entry ->
            SibionicsSessionPolicy.SessionSample(entry.index, entry.eventTimeMs, isV120Current(entry, now))
        }
        if (!checkSessionRestart(sessionSamples)) return
        // Counted after the session check, so a restart's reset of the counters
        // does not wipe the page that proved it.
        updateV120HistoryProgress(ordered)
        sampleJournal?.appendAll(ordered.map { entry ->
            SibionicsSourceSample(
                index = entry.index,
                timestampMs = sanitizeSampleTime(entry.eventTimeMs),
                rawMmol = entry.rawMmol,
                temperatureC = entry.temperatureC,
                impedance = entry.rawImpedance.toFloat(),
                variantId = variant.ordinal,
            )
        })
        val emitted = ordered
            .mapNotNull { entry ->
                processEntry(
                    index = entry.index,
                    rawMmol = entry.rawMmol,
                    rawMgdl = entry.rawMgdl,
                    temperatureC = entry.temperatureC,
                    impedance = entry.rawImpedance.toFloat(),
                    eventMs = sanitizeSampleTime(entry.eventTimeMs),
                    live = isV120Current(entry, now),
                )
            }
        flushAlgorithmCheckpointIfDirty()
        storeAndPublish(emitted)
        maybeScheduleInitialLocalRebuild()
        val hasLive = ordered.any { isV120Current(it, now) }
        if (!hasLive) {
            historyTransferActive = true
            lastHistoryPageMs = System.currentTimeMillis()
        }
        updateHistoryStatus(resultHasLive = hasLive)
        afterEntryBatch(hasLive)
    }

    /**
     * Per-batch bookkeeping that is the same for both protocols: react to pages the
     * sensor served unasked, and move the journal backfill along.
     */
    private fun afterEntryBatch(hasLive: Boolean) {
        noteUnrequestedPage()
        advanceJournalBackfill(hasLive)
        if (connectionIsSessionProbe) {
            // The idx=1 probe was answered from the session we already track: a
            // restart would have cleared the flag in resetForSensorRestart(). The
            // reset did not take (or has not yet). Its old pages are no use, so
            // hand the next link back to the cursor.
            connectionIsSessionProbe = false
            Log.w(SibionicsConstants.TAG, "session probe: sensor still on session start=$startTimeMs")
            scheduleReconnect("session probe answered by the tracked session", BACKLOG_RECONNECT_DELAY_MS)
        }
    }

    /**
     * Runs before a batch reaches the journal or the algorithm. A batch proving a
     * restarted session (see [SibionicsSessionPolicy.restartedSessionStartMs])
     * clears the tracked one. The new session is then downloaded from its first
     * minute through the ordinary page-by-page backlog path, as for a newly added
     * sensor: a page that starts mid-session (idx=1024 answering cursor 23437 in
     * the 2026-09-24 20:04 capture) is set aside and idx=0 requested. A page that
     * already starts the session is processed as it is.
     *
     * @return false when the batch was set aside for that download.
     */
    private fun checkSessionRestart(samples: List<SibionicsSessionPolicy.SessionSample>): Boolean {
        if (samples.isEmpty()) return true
        if (restartDownloadPending) return false
        val knownCursor = if (algorithmRehydrating) maxOf(lastIndex, rehydrationTargetIndex) else lastIndex
        val restartedAtMs = SibionicsSessionPolicy.restartedSessionStartMs(
            samples = samples,
            knownStartMs = startTimeMs,
            knownCursor = knownCursor,
            lastSeenMs = latestReadingTimeMs,
            isRehydrating = algorithmRehydrating,
            nowMs = System.currentTimeMillis(),
        )
        return applySessionRestart(samples, knownCursor, restartedAtMs)
    }

    private fun applySessionRestart(samples: List<SibionicsSessionPolicy.SessionSample>, knownCursor: Int, restartedAtMs: Long?): Boolean {
        if (restartedAtMs == null) return true
        Log.i(
            SibionicsConstants.TAG,
            "sensor session restarted: new start=$restartedAtMs previous start=$startTimeMs " +
                "cursor=$knownCursor page idx=${samples.first().index}..${samples.last().index}",
        )
        resetForSensorRestart()
        if (!SibionicsSessionPolicy.shouldDownloadRestartedSessionFromStart(samples)) return true
        restartDownloadPending = true
        scheduleReconnect("new sensor session; downloading it from idx=0", BACKLOG_RECONNECT_DELAY_MS)
        return false
    }

    private fun markUnrequestedPage(index: Int) {
        if (!unrequestedPageSeenThisConnection) unrequestedPageFirstIndex = index
        unrequestedPageSeenThisConnection = true
    }

    private fun noteUnrequestedPage() {
        if (!unrequestedPageSeenThisConnection || unrequestedPageCountedThisConnection) return
        // Count once per connection, not once per packet of the page.
        unrequestedPageCountedThisConnection = true
        unrequestedPageConnections++
        val expected = if (algorithmRehydrating) rehydrationExpectedIndex.coerceAtLeast(1) else lastIndex
        if (SibionicsSessionPolicy.shouldAbandonExactStateForUnrequestedPages(
                consecutiveUnrequestedConnections = unrequestedPageConnections,
                maxAttempts = UNREQUESTED_PAGE_MAX_CONNECTIONS,
            )
        ) {
            unrequestedPageConnections = 0
            if (!algorithmRehydrating) {
                beginAlgorithmRehydration(
                    lastIndex,
                    "sensor would not serve idx=$expected on $UNREQUESTED_PAGE_MAX_CONNECTIONS connections",
                )
            }
            scheduleReconnect("exact algorithm replay")
            return
        }
        Log.w(
            SibionicsConstants.TAG,
            "sensor streamed idx=$unrequestedPageFirstIndex instead of $expected; keeping exact state and " +
                "re-requesting (attempt $unrequestedPageConnections)",
        )
        scheduleReconnect("re-request idx=$expected", BACKLOG_RECONNECT_DELAY_MS)
    }

    private fun advanceJournalBackfill(hasLive: Boolean) {
        val gap = journalBackfillFromIndex
        if (gap < 0) return
        val journal = sampleJournal ?: return
        val next = journal.firstMissingIndex(gap, lastIndex)
        if (next == null) {
            journalBackfillFromIndex = -1
            journalBackfillTurn = false
            Log.i(SibionicsConstants.TAG, "source journal backfill complete through idx=${lastIndex - 1}")
            scheduleAlgorithmRebuild("source history recovered", delayMs = 0L)
            return
        }
        journalBackfillFromIndex = next
        if (handoffLivePriorityRemainingMs() > 0L || protocolMode != SibionicsConstants.ProtocolMode.V120) return
        if (hasLive) {
            // The live sample is in hand; the link is worth more as a fresh
            // connection that asks for the next journal page than as an idle stream.
            scheduleReconnect("journal backfill page idx=$next", JOURNAL_BACKFILL_RECONNECT_DELAY_MS)
        } else if (connectionRequestedBackfillPage) {
            handler.removeCallbacks(backfillPageSettleRunnable)
            handler.postDelayed(backfillPageSettleRunnable, JOURNAL_BACKFILL_PAGE_SETTLE_MS)
        }
    }

    private fun updateChineseHistoryProgress(entries: List<SibionicsProtocol.ChineseEntry>) {
        if (entries.isEmpty()) return
        historySeenIndices.addAll(entries.map { it.index })
        if (historySeenIndices.size > historyReceivedCount) historyGrewAtMs = System.currentTimeMillis()
        historyReceivedCount = historySeenIndices.size
        historyTotalCount = SibionicsProtocol.estimateChineseHistoryTotal(
            previousTotal = historyTotalCount,
            receivedCount = historyReceivedCount,
            entries = entries,
        )
    }

    private fun updateV120HistoryProgress(entries: List<SibionicsProtocol.V120Entry>) {
        if (entries.isEmpty()) return
        val now = System.currentTimeMillis()
        historySeenIndices.addAll(entries.map { it.index })
        if (historySeenIndices.size > historyReceivedCount) historyGrewAtMs = System.currentTimeMillis()
        historyReceivedCount = historySeenIndices.size
        val estimates = entries.mapNotNull { entry ->
            val candidateStart = entry.eventTimeMs - entry.index * SibionicsConstants.READING_INTERVAL_MS
            if (candidateStart <= 0L || candidateStart > now) null
            else ((now - candidateStart) / SibionicsConstants.READING_INTERVAL_MS).toInt()
        }
        historyTotalCount = maxOf(
            historyTotalCount,
            estimates.maxOrNull() ?: historyReceivedCount,
            historyReceivedCount,
        )
    }

    private fun isV120Current(entry: SibionicsProtocol.V120Entry, now: Long): Boolean =
        entry.eventTimeMs in (now - 90_000L)..(now + MAX_FUTURE_DRIFT_MS)

    private fun updateHistoryStatus(resultHasLive: Boolean, reachedHistoryEnd: Boolean = resultHasLive) {
        if (reachedHistoryEnd) {
            historyTransferActive = false
            // Keep high priority through authentication and history recovery. Relax once
            // the backlog ends; on Chinese firmware this may be a repeated stale tail.
            settleConnectionPriority()
        }
        if (resultHasLive) scheduleBatteryRefreshAfterStreaming()
        publishStatus()
    }

    private fun processEntry(
        index: Int,
        rawMmol: Float,
        rawMgdl: Float,
        temperatureC: Float,
        impedance: Float,
        eventMs: Long,
        live: Boolean,
    ): EmittedReading? {
        if (index < 0 || eventMs <= 0L) return null
        // Session restarts are decided per batch, before the journal, in
        // checkSessionRestart(); by here every sample belongs to the tracked session.
        if (!rawMmol.isFinite() || rawMmol <= 0f) return null
        if (!live && lastIndex > 0 && index < lastIndex) return null
        if (live && lastLiveAlgorithmIndexSeen >= 0 && index <= lastLiveAlgorithmIndexSeen) {
            // Normal for a repeated notification; the only trace of a sensor
            // whose index went backwards without being recognised as a restart.
            if (!loggedStaleLiveThisConnection && index < lastLiveAlgorithmIndexSeen) {
                loggedStaleLiveThisConnection = true
                Log.w(
                    SibionicsConstants.TAG,
                    "dropping live idx=$index behind processed idx=$lastLiveAlgorithmIndexSeen " +
                        "(session start=$startTimeMs)",
                )
            }
            return null
        }
        if (!algorithmRehydrating && lastIndex > 0 && index > lastIndex) {
            // Not a loss of state: the state behind lastIndex is still exact. The
            // page is dropped and lastIndex asked for again on the next connection;
            // noteUnrequestedPage() decides when to stop trusting the sensor.
            markUnrequestedPage(index)
            return null
        }
        val wasRehydrating = algorithmRehydrating
        if (wasRehydrating && !acceptRehydrationIndex(index)) {
            if (index > rehydrationExpectedIndex.coerceAtLeast(1)) markUnrequestedPage(index)
            return null
        }
        unrequestedPageConnections = 0
        val shouldRebaseNativeWindow =
            SibionicsSessionPolicy.shouldRebaseNativeWindow(startTimeMs > 0L, index)
        if (startTimeMs <= 0L && index >= 0) {
            startTimeMs = eventMs - index * SibionicsConstants.READING_INTERVAL_MS
            Applic.app?.let { SibionicsRegistry.saveStartTimeMs(it, SerialNumber, startTimeMs) }
            scheduleResetMaintenanceCheck()
            if (shouldRebaseNativeWindow) {
                SerialNumber?.let { nativeName ->
                    runCatching {
                        Natives.rebaseDirectStreamWindow(nativeName, startTimeMs / 1000L)
                    }.onFailure {
                        Log.stack(SibionicsConstants.TAG, "rebase native stream after sensor restart", it)
                    }
                }
            }
        }
        var uncertaintyMmol: tk.glucodata.GlucoseUncertainty? = null
        val displayMmol = synchronized(algorithmLock) {
            if (index <= 1) algorithm.reset()
            val stockMmol = algorithm.processStock(
                rawMmol = rawMmol,
                temperatureC = temperatureC,
                index = index,
                mode = if (live) SibionicsAlgorithmMode.LIVE else SibionicsAlgorithmMode.REPLAY,
            )
            val measurementMmol = integratedCalibratedMmol(stockMmol, eventMs)
            val value = algorithm.processPreparedMeasurement(
                stockMmol = stockMmol,
                measurementMmol = measurementMmol,
                rawMmol = rawMmol,
                temperatureC = temperatureC,
                index = index,
                impedance = impedance,
                eventTimeMs = eventMs,
                calibrationAnchors = referenceAnchorsForEstimator(),
            )
            // Read inside the lock: the posterior belongs to the sample just
            // processed, and another packet arriving first would replace it.
            uncertaintyMmol = algorithm.latestUncertaintyMmol()
            value
        }
        if (live) lastLiveAlgorithmIndexSeen = index
        algorithmStateDirty = true
        advanceLastIndex(index)
        if (wasRehydrating && index >= rehydrationTargetIndex - 1) {
            algorithmRehydrating = false
            rehydrationExpectedIndex = -1
            rehydrationTargetIndex = 0
            Log.i(SibionicsConstants.TAG, "exact algorithm rehydrated through idx=$index")
            scheduleAlgorithmRebuild("source history recovered", delayMs = 0L)
        }
        if (wasRehydrating && !live) return null
        val glucoseMgdl = displayMmol * SibionicsConstants.MGDL_PER_MMOLL
        if (!SibionicsConstants.isValidAlgorithmGlucoseMgdl(glucoseMgdl)) {
            Log.w(SibionicsConstants.TAG, "skip invalid glucose idx=$index display=$glucoseMgdl raw=$rawMgdl")
            return null
        }

        return EmittedReading(
            sampleMs = eventMs,
            glucoseMgdl = glucoseMgdl,
            rawMgdl = rawMgdl,
            temperatureC = temperatureC,
            impedance = impedance,
            index = index,
            live = live,
            uncertainty = uncertaintyMmol?.scaled(SibionicsConstants.MGDL_PER_MMOLL),
        )
    }

    /**
     * Calibration entries as direct references for an estimator that consumes
     * them as observations of glucose rather than as a correction applied to a
     * stock value. Only Adaptive V2 uses these; every other model still goes
     * through [integratedCalibratedMmol].
     */
    private fun referenceAnchorsForEstimator(): List<SibionicsCalibrationAnchor> {
        if (algorithmSelection.model != SibionicsCustomAlgorithmModel.ADAPTIVE_V2) return emptyList()
        if (!algorithmSelection.calibrationEnabled) return emptyList()
        val packed = runCatching {
            tk.glucodata.CalibrationAccess.getActiveCalibrationAnchors(SerialNumber, false)
        }.getOrDefault(DoubleArray(0))
        if (packed.size < 3 || packed.size % 3 != 0) return emptyList()
        val anchors = ArrayList<SibionicsCalibrationAnchor>(packed.size / 3)
        var offset = 0
        while (offset + 2 < packed.size) {
            val sensorValue = packed[offset].toFloat()
            val userValue = packed[offset + 1].toFloat()
            val timestamp = packed[offset + 2].toLong()
            // Anchors are stored in display units; the estimator works in mmol/L.
            val toMmol = if (Applic.unit == 1) 1f else 1f / SibionicsConstants.MGDL_PER_MMOLL
            if (timestamp > 0L && userValue.isFinite() && userValue > 0f) {
                anchors += SibionicsCalibrationAnchor(
                    sensorMmol = sensorValue * toMmol,
                    referenceMmol = userValue * toMmol,
                    timestampMs = timestamp,
                )
            }
            offset += 3
        }
        return anchors
    }

    private fun integratedCalibratedMmol(stockMmol: Float, eventMs: Long): Float {
        if (!algorithmSelection.calibrationEnabled || !stockMmol.isFinite() || stockMmol <= 0f) {
            return stockMmol
        }
        val input = if (Applic.unit == 1) {
            stockMmol
        } else {
            stockMmol * SibionicsConstants.MGDL_PER_MMOLL
        }
        // Whichever device computes the reading is the only one that can say what
        // the stock value behind it was; a calibration taken against it needs
        // that number and cannot recover it later.
        tk.glucodata.IntegratedStockBaseline.record(SerialNumber, eventMs, input)
        val calibrated = tk.glucodata.CalibrationAccess.getIntegratedCalibratedSeries(
            values = floatArrayOf(input),
            timestamps = longArrayOf(eventMs),
            isRawMode = false,
            sensorIdOverride = SerialNumber,
        ).firstOrNull() ?: input
        if (!calibrated.isFinite() || calibrated <= 0f) return stockMmol
        return if (Applic.unit == 1) calibrated else calibrated / SibionicsConstants.MGDL_PER_MMOLL
    }

    private fun observeCalibrationRevision() {
        val revision = tk.glucodata.CalibrationAccess.getRevision()
        if (revision != calibrationRevision) onUserCalibrationRevisionChanged(revision)
    }

    private fun maybeScheduleInitialLocalRebuild() {
        if (!rebuildAfterNextSourceSample || handoffLivePriorityRemainingMs() > 0L) return
        rebuildAfterNextSourceSample = false
        val currentFingerprint = algorithmRebuildFingerprint(algorithmSelection)
        val savedFingerprint = Applic.app?.let {
            SibionicsRegistry.loadLocalRebuildFingerprint(it, SerialNumber)
        }.orEmpty()
        if (savedFingerprint == currentFingerprint && !forceInitialLocalRebuild) return
        forceInitialLocalRebuild = false
        scheduleAlgorithmRebuild("initialize persisted algorithm selection")
    }

    private fun algorithmRebuildFingerprint(selection: SibionicsAlgorithmSelection): String {
        val calibrationFingerprint = if (selection.calibrationEnabled) {
            tk.glucodata.CalibrationAccess.getIntegratedCalibrationFingerprint(SerialNumber, false)
        } else {
            0L
        }
        return "$LOCAL_REBUILD_FORMAT_VERSION:${selection.storageId}:${sensitivity.toRawBits()}:$calibrationFingerprint"
    }

    override fun onUserCalibrationRevisionChanged(revision: Long) {
        if (revision == calibrationRevision) return
        calibrationRevision = revision
        if (algorithmSelection.calibrationEnabled) {
            val currentFingerprint = algorithmRebuildFingerprint(algorithmSelection)
            val savedFingerprint = Applic.app?.let {
                SibionicsRegistry.loadLocalRebuildFingerprint(it, SerialNumber)
            }.orEmpty()
            if (currentFingerprint == savedFingerprint) return
            scheduleAlgorithmRebuild("calibration revision $revision")
        }
    }

    @Synchronized
    private fun scheduleAlgorithmRebuild(
        reason: String,
        delayMs: Long = ALGORITHM_REBUILD_DEBOUNCE_MS,
    ) {
        if (rebuildExecutor.isShutdown) return
        rebuildGeneration++
        val effectiveDelayMs = if (lastLiveIndexSeen < 0 && phase == Phase.STREAMING) {
            delayMs.coerceAtLeast(ALGORITHM_REBUILD_BACKFILL_DEBOUNCE_MS)
        } else {
            delayMs.coerceAtLeast(0L)
        }
        handler.removeCallbacks(rebuildLaunchRunnable)
        handler.postDelayed(rebuildLaunchRunnable, effectiveDelayMs)
        Log.i(SibionicsConstants.TAG, "algorithm rebuild scheduled: $reason generation=$rebuildGeneration")
    }

    /**
     * A rebuild replays the whole DSP and re-mirrors every reading, so running one
     * while backlog is still arriving costs the full history each time and buys
     * nothing — nothing displays the result until the transfer ends.
     *
     * Gating on `lastLiveIndexSeen < 0 || algorithmRehydrating` looks equivalent and
     * is not: a committed rebuild sets `lastLiveIndexSeen` and clears
     * `algorithmRehydrating`, so every rebuild after the first would run anyway.
     * That is exactly what happened in the 2026-08-24 capture — three commits of
     * 128, 1504 and 4867 samples during one transfer, with no rehydration at all.
     */
    private fun shouldDeferRebuildForHistoryTransfer(): Boolean {
        if (!historyTransferActive && !algorithmRehydrating) {
            firstDeferredRebuildMs = 0L
            return false
        }
        val now = System.currentTimeMillis()
        if (firstDeferredRebuildMs == 0L) firstDeferredRebuildMs = now
        val deferredForMs = now - firstDeferredRebuildMs
        val sinceLastPageMs = if (lastHistoryPageMs > 0L) now - lastHistoryPageMs else 0L
        if (!SibionicsSessionPolicy.shouldDeferRebuildForHistoryTransfer(
                historyTransferActive = historyTransferActive,
                isRehydrating = algorithmRehydrating,
                deferredForMs = deferredForMs,
                maxDeferralMs = ALGORITHM_REBUILD_MAX_DEFERRAL_MS,
                sinceLastPageMs = sinceLastPageMs,
                stallMs = ALGORITHM_REBUILD_TRANSFER_STALL_MS,
            )
        ) {
            Log.i(
                SibionicsConstants.TAG,
                "algorithm rebuild deferred ${deferredForMs}ms, last page ${sinceLastPageMs}ms ago; " +
                    "rebuilding now",
            )
            firstDeferredRebuildMs = 0L
            return false
        }
        if (deferredForMs == 0L) {
            Log.i(SibionicsConstants.TAG, "algorithm rebuild deferred until the history transfer ends")
        }
        // Re-check later for the same generation: nothing about the requested
        // rebuild changed, so neither the generation nor the log should.
        handler.removeCallbacks(rebuildLaunchRunnable)
        handler.postDelayed(rebuildLaunchRunnable, ALGORITHM_REBUILD_BACKFILL_DEBOUNCE_MS)
        return true
    }

    private fun rebuildAlgorithmLocally(generation: Long) {
        if (startupRecoveryIndex > 1) return
        if (generation != rebuildGeneration) return
        val livePriority = handoffLivePriorityRemainingMs()
        if (livePriority > 0L) {
            handler.removeCallbacks(rebuildLaunchRunnable)
            handler.postDelayed(rebuildLaunchRunnable, minOf(livePriority, ALGORITHM_REBUILD_BACKFILL_DEBOUNCE_MS))
            return
        }
        // The backfill schedules the rebuild itself once the journal is whole;
        // until then every attempt would only rediscover the same hole.
        if (journalBackfillFromIndex > 0) return
        if (shouldDeferRebuildForHistoryTransfer()) return
        val journal = sampleJournal ?: return
        val selection = algorithmSelection
        val variantSnapshot = variant
        val shortCodeSnapshot = shortCode
        val sensitivitySnapshot = sensitivity
        val rebuildFingerprint = algorithmRebuildFingerprint(selection)
        if (generation != rebuildGeneration) return
        val sourceSamples = journal.snapshot().filter { it.variantId == variantSnapshot.ordinal }
        if (!SibionicsAlgorithmRebuilder.isContiguousFromSensorStart(sourceSamples) ||
            (sourceSamples.lastOrNull()?.index ?: 0) + 1 < lastIndex
        ) {
            // A handed-over exact checkpoint can legitimately be ahead of our
            // otherwise contiguous local source journal. Recover the missing
            // suffix instead of letting the local rebuild rewind that cursor.
            requestSourceJournalBackfill(generation, sourceSamples)
            return
        }

        val result = runCatching {
            buildAlgorithmRebuild(
                sourceSamples = sourceSamples,
                selection = selection,
                variantSnapshot = variantSnapshot,
                shortCodeSnapshot = shortCodeSnapshot,
                sensitivitySnapshot = sensitivitySnapshot,
            )
        }.onFailure {
            Log.stack(SibionicsConstants.TAG, "local algorithm rebuild", it)
        }.getOrNull() ?: return
        if (result.readings.isEmpty() || generation != rebuildGeneration || selection != algorithmSelection ||
            variantSnapshot != variant || shortCodeSnapshot != shortCode || sensitivitySnapshot != sensitivity
        ) return

        // A checkpoint can be adopted while replay runs. Do not write stale
        // history if the source or cursor already changed before the Room call.
        fun inputsStillCurrent(): Boolean = generation == rebuildGeneration && selection == algorithmSelection &&
            variantSnapshot == variant && shortCodeSnapshot == shortCode && sensitivitySnapshot == sensitivity &&
            journal.snapshot().filter { it.variantId == variantSnapshot.ordinal } == result.sourceSamples &&
            result.processedNextIndex >= lastIndex
        if (!synchronized(algorithmLock) { inputsStillCurrent() }) {
            if (generation == rebuildGeneration) scheduleAlgorithmRebuild("source/settings changed during rebuild")
            return
        }

        val timestamps = LongArray(result.readings.size) { result.readings[it].sampleMs }
        val values = FloatArray(result.readings.size) { result.readings[it].glucoseMgdl }
        val raws = FloatArray(result.readings.size) { result.readings[it].rawMgdl }
        if (!HistorySyncAccess.storeSensorHistoryBatchBlocking(SerialNumber, timestamps, values, raws)) {
            Log.w(SibionicsConstants.TAG, "local algorithm rebuild could not replace Room history")
            return
        }

        val committed = synchronized(algorithmLock) {
            if (!inputsStillCurrent()) {
                false
            } else {
                algorithm = result.context
                val last = result.readings.last()
                val previous = result.readings.getOrNull(result.readings.lastIndex - 1)
                lastIndex = result.processedNextIndex
                lastLiveIndexSeen = last.index
                lastLiveAlgorithmIndexSeen = result.processedNextIndex - 1
                algorithmRehydrating = false
                rehydrationExpectedIndex = -1
                rehydrationTargetIndex = 0
                latestReadingTimeMs = last.sampleMs
                latestGlucoseMgdl = last.glucoseMgdl
                latestRawMgdl = last.rawMgdl
                latestTemperatureC = last.temperatureC
                latestImpedance = last.impedance
                latestRateMgdlPerMin = previous?.let {
                    val elapsedMinutes = (last.sampleMs - it.sampleMs) / 60_000f
                    if (elapsedMinutes > 0f) (last.glucoseMgdl - it.glucoseMgdl) / elapsedMinutes else Float.NaN
                } ?: Float.NaN
                if (startTimeMs <= 0L) {
                    startTimeMs = last.sampleMs - last.index * SibionicsConstants.READING_INTERVAL_MS
                    Applic.app?.let { SibionicsRegistry.saveStartTimeMs(it, SerialNumber, startTimeMs) }
                    scheduleResetMaintenanceCheck()
                }
                lastIndexDirty = false
                algorithmStateDirty = false
                true
            }
        }
        if (!committed) {
            if (generation == rebuildGeneration) scheduleAlgorithmRebuild("source/settings changed during rebuild")
            return
        }

        Applic.app?.let { context ->
            synchronized(algorithmLock) {
                if (generation != rebuildGeneration) return
                SibionicsRegistry.saveAlgorithmCheckpoint(context, SerialNumber, lastIndex, algorithm.snapshot())
                SibionicsRegistry.saveStartTimeMs(context, SerialNumber, startTimeMs)
                SibionicsRegistry.saveLastReading(
                    context,
                    SerialNumber,
                    latestReadingTimeMs,
                    latestGlucoseMgdl,
                    latestRawMgdl,
                )
                SibionicsRegistry.saveLocalRebuildFingerprint(
                    context,
                    SerialNumber,
                    rebuildFingerprint,
                )
            }
        }
        mirrorReadingsIntoNative(result.readings)
        // A rebuild replaces the values these intervals described, so the old
        // rows go before the new ones land; a stale band outliving its value
        // would be worse than no band at all.
        result.readings.firstOrNull()?.let { first ->
            tk.glucodata.GlucoseUncertaintyAccess.deleteForSensorAfter(SerialNumber, first.sampleMs - 1L)
        }
        storeUncertainty(result.readings)
        val last = result.readings.last()
        HistorySyncAccess.storeCurrentReadingAsync(
            last.sampleMs,
            last.glucoseMgdl,
            last.rawMgdl,
            latestRateMgdlPerMin.takeIf { it.isFinite() } ?: 0f,
            SerialNumber,
        )
        UiRefreshBus.requestDataRefresh()
        UiRefreshBus.requestStatusRefresh()
        Log.i(
            SibionicsConstants.TAG,
            "local algorithm rebuild committed samples=${result.readings.size} " +
                "selection=${selection.name} revision=$calibrationRevision " +
                "anchors=${referenceAnchorsForEstimator().size}",
        )
    }

    private fun buildAlgorithmRebuild(
        sourceSamples: List<SibionicsSourceSample>,
        selection: SibionicsAlgorithmSelection,
        variantSnapshot: SibionicsConstants.Variant,
        shortCodeSnapshot: String,
        sensitivitySnapshot: Float,
    ): AlgorithmRebuildResult {
        val replay = SibionicsAlgorithmRebuilder.rebuild(
            sensorId = SerialNumber,
            sourceSamples = sourceSamples,
            selection = selection,
            variant = variantSnapshot,
            shortCode = shortCodeSnapshot,
            sensitivity = sensitivitySnapshot,
            unitIsMmol = Applic.unit == 1,
            referenceAnchors = referenceAnchorsForEstimator(),
        ) { displayStock, timestamps ->
            calibratedDisplaySeries(displayStock, timestamps)
        }
        return AlgorithmRebuildResult(
            context = replay.context,
            readings = replay.readings.map { reading ->
                EmittedReading(
                    sampleMs = reading.sampleMs,
                    glucoseMgdl = reading.glucoseMgdl,
                    rawMgdl = reading.rawMgdl,
                    temperatureC = reading.temperatureC,
                    impedance = reading.impedance,
                    index = reading.index,
                    live = false,
                    uncertainty = reading.uncertainty,
                )
            },
            sourceSamples = replay.sourceSamples,
            processedNextIndex = replay.processedNextIndex,
        )
    }

    private fun calibratedDisplaySeries(displayStock: FloatArray, timestamps: LongArray): FloatArray {
        val packedAnchors = tk.glucodata.CalibrationAccess.getActiveCalibrationAnchors(
            SerialNumber,
            false,
        )
        SibionicsAlgorithmRebuilder.calibrationBaselineAtAnchors(
            displayStock = displayStock,
            timestamps = timestamps,
            packedAnchors = packedAnchors,
        )?.let { baseline ->
            tk.glucodata.CalibrationAccess.seedIntegratedCalibrationBaseline(
                values = baseline.values,
                timestamps = baseline.timestamps,
                isRawMode = false,
                sensorIdOverride = SerialNumber,
            )
            Applic.app?.let { context ->
                SibionicsRegistry.saveIntegratedCalibrationBaseline(
                    context = context,
                    sensorId = SerialNumber,
                    unit = Applic.unit,
                    values = baseline.values,
                    timestamps = baseline.timestamps,
                )
            }
        }
        return tk.glucodata.CalibrationAccess.getIntegratedCalibratedSeries(
            values = displayStock,
            timestamps = timestamps,
            isRawMode = false,
            sensorIdOverride = SerialNumber,
        )
    }

    private fun requestSourceJournalBackfill(
        generation: Long,
        samples: List<SibionicsSourceSample>,
    ) {
        handler.post {
            if (generation != rebuildGeneration || algorithmRehydrating || stop || uiPaused) return@post
            val cursor = maxOf(lastIndex, (samples.lastOrNull()?.index ?: 0) + 1)
            if (lastIndex <= 1) {
                // No exact state to protect: this is a plain replay from the start.
                beginAlgorithmRehydration(cursor, "local source journal incomplete")
                scheduleReconnect("local algorithm source backfill")
                return@post
            }
            val gap = sampleJournal?.firstMissingIndex(1, lastIndex) ?: return@post
            if (journalBackfillFromIndex == gap) return@post
            // The exact algorithm keeps running on the live stream; only the
            // journal — the rebuild's input — is fetched, a page per connection.
            journalBackfillFromIndex = gap
            journalBackfillTurn = true
            Log.i(
                SibionicsConstants.TAG,
                "source journal missing from idx=$gap below cursor $lastIndex; " +
                    "backfilling behind the live algorithm",
            )
            if (handoffLivePriorityRemainingMs() <= 0L) {
                scheduleReconnect("source journal backfill", JOURNAL_BACKFILL_RECONNECT_DELAY_MS)
            }
        }
    }

    private fun advanceLastIndex(index: Int) {
        if (index >= lastIndex) {
            lastIndex = index + 1
            lastIndexDirty = true
        }
    }

    private fun flushAlgorithmCheckpointIfDirty() {
        if (!lastIndexDirty && !algorithmStateDirty) return
        val indexDirty = lastIndexDirty
        val stateDirty = algorithmStateDirty
        lastIndexDirty = false
        algorithmStateDirty = false
        Applic.app?.let { context ->
            if (stateDirty) {
                val snapshot = synchronized(algorithmLock) { algorithm.snapshot() }
                SibionicsRegistry.saveAlgorithmCheckpoint(context, SerialNumber, lastIndex, snapshot)
            } else if (indexDirty) {
                SibionicsRegistry.saveLastIndex(context, SerialNumber, lastIndex)
            }
        }
    }

    private fun beginAlgorithmRehydration(previousIndex: Int, reason: String) {
        handoffLivePriority.reset()
        pendingHandoffLivePriority = false
        journalBackfillFromIndex = -1
        journalBackfillTurn = false
        unrequestedPageConnections = 0
        synchronized(algorithmLock) { algorithm.reset() }
        algorithmStateDirty = false
        algorithmRehydrating = true
        rehydrationExpectedIndex = -1
        rehydrationTargetIndex = previousIndex.coerceAtLeast(1)
        lastLiveAlgorithmIndexSeen = -1
        lastIndex = 1
        lastIndexDirty = true
        Log.w(
            SibionicsConstants.TAG,
            "exact algorithm state unavailable ($reason); requesting contiguous replay from idx=1",
        )
    }

    private fun resetForSensorRestart() {
        handoffLivePriority.reset()
        pendingHandoffLivePriority = false
        Log.i(SibionicsConstants.TAG, "sensor index restarted; clearing exact algorithm state")
        rebuildGeneration++
        synchronized(algorithmLock) { algorithm.reset() }
        sampleJournal?.clear()
        Applic.app?.let { SibionicsPeerTimeline.clearForSensor(it, SerialNumber) }
        lastIndex = 0
        lastIndexDirty = true
        algorithmStateDirty = true
        // A replay of the previous session has nothing left to replay into.
        algorithmRehydrating = false
        rehydrationExpectedIndex = -1
        rehydrationTargetIndex = 0
        historyReceivedCount = 0
        historyTotalCount = 0
        historySeenIndices.clear()
        sessionProbeNext = false
        connectionIsSessionProbe = false
        lastLiveAlgorithmIndexSeen = -1
        lastLiveIndexSeen = -1
        startTimeMs = 0L
        latestReadingTimeMs = 0L
        latestGlucoseMgdl = Float.NaN
        latestRawMgdl = Float.NaN
        historyTransferActive = false
        firstDeferredRebuildMs = 0L
        journalBackfillFromIndex = -1
        journalBackfillTurn = false
        unrequestedPageConnections = 0
        autoResetNotBeforeMs = 0L
        Applic.app?.let { context ->
            // Persisted here, not left to the end of the batch: a restart proved
            // mid-session returns before anything else is written, and a process
            // killed before the next page would otherwise restore the old cursor
            // and algorithm without a start time - a state that can neither take
            // the new session's readings nor detect the restart again. The journal
            // was cleared above, first, so a crash before this commit leaves the old
            // session intact and the restart is simply detected again.
            val snapshot = synchronized(algorithmLock) { algorithm.snapshot() }
            if (SibionicsRegistry.saveSessionRestart(context, SerialNumber, snapshot)) {
                lastIndexDirty = false
                algorithmStateDirty = false
            } else {
                Log.w(SibionicsConstants.TAG, "could not persist the sensor restart; will retry with the next batch")
            }
            SibionicsRegistry.clearResetMaintenanceState(context, SerialNumber)
            SibionicsResetReminder.cancel(context, SerialNumber)
            HistorySyncAccess.markSensorReset(SerialNumber)
        }
    }

    private fun acceptRehydrationIndex(index: Int): Boolean {
        if (rehydrationExpectedIndex < 0) {
            if (index > 1) {
                Log.w(
                    SibionicsConstants.TAG,
                    "cannot rehydrate exact algorithm: expected idx 0/1, received idx=$index",
                )
                return false
            }
            rehydrationExpectedIndex = index + 1
            return true
        }
        if (index < rehydrationExpectedIndex) return false
        if (index != rehydrationExpectedIndex) {
            Log.w(
                SibionicsConstants.TAG,
                "cannot rehydrate exact algorithm: expected idx=$rehydrationExpectedIndex, received idx=$index",
            )
            return false
        }
        rehydrationExpectedIndex = index + 1
        return true
    }

    private fun storeAndPublish(readings: List<EmittedReading>) {
        if (readings.isEmpty()) return
        val history = ArrayList<EmittedReading>()
        var live: EmittedReading? = null
        for (reading in readings.sortedBy { it.sampleMs }) {
            if (reading.live) {
                live = reading
            } else if (reading.index != lastLiveIndexSeen) {
                history += reading
            }
        }

        if (history.isNotEmpty()) {
            val timestamps = LongArray(history.size) { history[it].sampleMs }
            val values = FloatArray(history.size) { history[it].glucoseMgdl }
            val raws = FloatArray(history.size) { history[it].rawMgdl }
            HistorySyncAccess.storeSensorHistoryBatchAsync(SerialNumber, timestamps, values, raws)
            storeUncertainty(history)
            // Native stream writes are minute-index-addressed and idempotent,
            // so replayed backfill batches are safe. Without this the sensor
            // never exists in the native store — invisible to the watch
            // mirror, /data stream, and phone↔phone followers.
            mirrorReadingsIntoNative(history)
        }

        live?.let { publishLiveReading(it) }
        UiRefreshBus.requestDataRefresh()
    }

    // Same native mirroring the Anytime driver does (AnytimeBleManager
    // .mirrorReadingIntoNative): shell + stream write keyed by SerialNumber.
    // Native scales glucose ×10 internally; callers pass mgdl/10 by
    // convention (verified against g.cpp addGlucoseStreamInternal).
    private fun mirrorReadingIntoNative(reading: EmittedReading): Boolean =
        mirrorReadingsIntoNative(listOf(reading))

    private fun mirrorReadingsIntoNative(readings: List<EmittedReading>): Boolean =
        synchronized(mirrorLock) { mirrorReadingsIntoNativeLocked(readings) }

    private fun mirrorReadingsIntoNativeLocked(readings: List<EmittedReading>): Boolean {
        val name = SerialNumber ?: return false
        val validReadings = readings.filter {
            val sampleSec = it.sampleMs / 1000L
            sampleSec > 0L && it.glucoseMgdl.isFinite() && it.glucoseMgdl > 0f
        }
        if (validReadings.isEmpty()) return false
        return runCatching {
            val firstSampleSec = validReadings.first().sampleMs / 1000L
            val startSec = when {
                startTimeMs > 0L -> startTimeMs / 1000L
                firstSampleSec > 3600L -> firstSampleSec - 3600L
                else -> 1L
            }.coerceAtLeast(1L)
            Natives.ensureSensorShell(name, startSec)
            syncNativeViewMode()
            Natives.setSensorManagedFamily(name, ManagedSensorUiFamily.SIBIONICS.nativeCode)
            if (!Natives.hasSensorStreamCapacity(name, NATIVE_STREAM_CAPACITY_MINUTES)) {
                Log.e(SibionicsConstants.TAG,
                    "native stream capacity unavailable for $name: required=$NATIVE_STREAM_CAPACITY_MINUTES " +
                        "start=$startSec samples=${validReadings.size}")
                return@runCatching false
            }
            // One JNI call for the whole batch. Called per reading, the native
            // side re-resolved the shell, re-ran seedDirectStreamStateIfMissing
            // (stat + read + alloc), logged a line and rewound the stream cursor
            // every time — a 4867-sample rebuild mirror produced 14.6k logcat
            // writes in a single second and GC'd the app into BLE supervision
            // timeouts. The batch entry point does all of that once.
            val timestamps = LongArray(validReadings.size) { validReadings[it].sampleMs / 1000L }
            val values = FloatArray(validReadings.size) { validReadings[it].glucoseMgdl / 10f }
            val raws = FloatArray(validReadings.size) {
                validReadings[it].rawMgdl
                    .takeIf { raw -> raw.isFinite() && raw > 0f }
                    ?: validReadings[it].glucoseMgdl
            }
            val temperatures = FloatArray(validReadings.size) {
                validReadings[it].temperatureC
                    .takeIf { temp -> temp.isFinite() && temp > -20f && temp < 80f }
                    ?: 0f
            }
            val stored = Natives.addGlucoseStreamBatchWithRawTemp(
                timestamps,
                values,
                raws,
                temperatures,
                name,
            )
            if (stored < validReadings.size) {
                Log.e(SibionicsConstants.TAG,
                    "native mirror incomplete for $name: stored=$stored/${validReadings.size} " +
                        "start=$startSec first=${timestamps.first()} last=${timestamps.last()}")
            }
            stored > 0
        }.onFailure {
            Log.stack(SibionicsConstants.TAG, "mirrorReadingIntoNative", it)
        }.getOrDefault(false)
    }

    /**
     * Writes credible intervals for readings that carry one. Readings without
     * uncertainty write nothing at all, so a model that does not estimate it
     * leaves no rows and renders as a plain line.
     */
    private fun storeUncertainty(readings: List<EmittedReading>) {
        val serial = SerialNumber ?: return
        val withUncertainty = readings.filter { it.uncertainty?.isUsable == true }
        if (withUncertainty.isEmpty()) return
        val size = withUncertainty.size
        tk.glucodata.GlucoseUncertaintyAccess.storeBatch(
            sensorSerial = serial,
            timestamps = LongArray(size) { withUncertainty[it].sampleMs },
            lowerMgdl = FloatArray(size) { withUncertainty[it].uncertainty!!.lower },
            upperMgdl = FloatArray(size) { withUncertainty[it].uncertainty!!.upper },
            intervalMass = withUncertainty.first().uncertainty!!.intervalMass,
            confidences = FloatArray(size) {
                withUncertainty[it].uncertainty!!.confidence ?: Float.NaN
            },
            artifactProbabilities = FloatArray(size) {
                withUncertainty[it].uncertainty!!.artifactProbability ?: Float.NaN
            },
        )
    }

    private fun publishLiveReading(reading: EmittedReading) {
        val previousTime = latestReadingTimeMs
        val previousValue = latestGlucoseMgdl
        latestReadingTimeMs = reading.sampleMs
        latestGlucoseMgdl = reading.glucoseMgdl
        latestRawMgdl = reading.rawMgdl
        latestTemperatureC = reading.temperatureC
        latestImpedance = reading.impedance
        lastLiveIndexSeen = reading.index
        latestRateMgdlPerMin = if (previousTime > 0L && previousValue.isFinite() && reading.sampleMs > previousTime) {
            (reading.glucoseMgdl - previousValue) / ((reading.sampleMs - previousTime) / 60_000f)
        } else {
            Float.NaN
        }
        Applic.app?.let {
            SibionicsRegistry.saveLastReading(it, SerialNumber, reading.sampleMs, reading.glucoseMgdl, reading.rawMgdl)
        }
        storeUncertainty(listOf(reading))
        if (mirrorReadingIntoNative(reading)) {
            NightscoutUploadWake.afterLiveNativeWrite("sibionics-managed", reading.sampleMs)
        }
        // Notification only — no timestamp or value is derived from this. It tells
        // the watch's ownership claim that this process decoded a live reading
        // over its own connection, which is what lets the phone stand down after
        // a handoff instead of holding the sensor as well.
        markLocalReadingAccepted(reading.sampleMs)
        handoffLivePriority.acceptedLive(reading.index, reading.sampleMs, System.currentTimeMillis())
        HistorySyncAccess.storeCurrentReadingAsync(
            reading.sampleMs,
            reading.glucoseMgdl,
            reading.rawMgdl,
            latestRateMgdlPerMin.takeIf { it.isFinite() } ?: 0f,
            SerialNumber,
        )
        // Stock lanes: software calibration is applied once, downstream, as for history.
        val displayReading = tk.glucodata.LiveReadingLanes.stock(
            toDisplay(reading.glucoseMgdl),
            reading.rawMgdl.takeIf { it.isFinite() && it > 0f }?.let(::toDisplay) ?: Float.NaN,
        )
        val displayRate = if (Applic.unit == 1) latestRateMgdlPerMin / SibionicsConstants.MGDL_PER_MMOLL else latestRateMgdlPerMin
        markLocalReadingAccepted(reading.sampleMs)
        SuperGattCallback.processExternalCurrentReading(
            SerialNumber,
            displayReading,
            displayRate.takeIf { it.isFinite() } ?: 0f,
            reading.sampleMs,
            SibionicsConstants.SENSOR_GEN,
        )
        clearLinkNotice()
        publishStatus()
        Log.i(
            SibionicsConstants.TAG,
            "live idx=${reading.index} mgdl=%.1f raw=%.1f temp=%.1f".format(
                reading.glucoseMgdl,
                reading.rawMgdl,
                reading.temperatureC,
            ),
        )
        maybeScheduleAutoReset()
    }

    private fun sanitizeSampleTime(timeMs: Long): Long {
        val now = System.currentTimeMillis()
        if (timeMs < MIN_REASONABLE_TIME_MS) return now
        if (timeMs > now + MAX_FUTURE_DRIFT_MS) return now
        return timeMs
    }

    // legacy BLE API: required at minSdk 26; the API 33 overloads are not a drop-in replacement
    @Suppress("DEPRECATION")
    private fun enableNotify(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        gatt.setCharacteristicNotification(ch, true)
        val descriptor = ch.getDescriptor(SibionicsConstants.CCCD)
        if (descriptor == null) {
            requestBatteryRead(BatteryReadPurpose.SETUP)
            return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val wrote = runCatching { gatt.writeDescriptor(descriptor) }.getOrDefault(false)
        if (!wrote) {
            Log.w(SibionicsConstants.TAG, "write CCCD failed; starting probe anyway")
            requestBatteryRead(BatteryReadPurpose.SETUP)
        }
    }

    private fun writeCommand(bytes: ByteArray, label: String, retryWhenBusy: Boolean = false): Boolean {
        val gatt = mBluetoothGatt ?: return false
        val ch = writeChar ?: return false
        val ok = issueWrite(gatt, ch, bytes)
        Log.i(SibionicsConstants.TAG, "write $label ok=$ok bytes=${SibionicsProtocol.toHex(bytes)}")
        if (ok || !retryWhenBusy) {
            clearPendingWrite()
        } else {
            // Latest command wins: the sensor drives the handshake and has already
            // moved past whatever an earlier refused write was answering.
            pendingWrite = bytes to label
            pendingWriteAttempts = 0
            handler.removeCallbacks(writeRetryRunnable)
            handler.postDelayed(writeRetryRunnable, WRITE_RETRY_DELAY_MS)
        }
        return ok
    }

    @Suppress("DEPRECATION")
    private fun issueWrite(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, bytes: ByteArray): Boolean {
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        ch.writeType = writeType
        ch.value = bytes
        return runCatching { gatt.writeCharacteristic(ch) }.getOrDefault(false)
    }

    private val writeRetryRunnable = Runnable { retryPendingWrite("retry timer") }

    private fun retryPendingWrite(trigger: String) {
        val (bytes, label) = pendingWrite ?: return
        val gatt = mBluetoothGatt
        val ch = writeChar
        if (gatt == null || ch == null) {
            clearPendingWrite()
            return
        }
        pendingWriteAttempts++
        val ok = issueWrite(gatt, ch, bytes)
        Log.i(
            SibionicsConstants.TAG,
            "write $label retry=$pendingWriteAttempts ok=$ok ($trigger) bytes=${SibionicsProtocol.toHex(bytes)}",
        )
        if (ok) {
            clearPendingWrite()
        } else if (pendingWriteAttempts >= WRITE_RETRY_MAX_ATTEMPTS) {
            Log.w(SibionicsConstants.TAG, "write $label gave up after $pendingWriteAttempts retries")
            clearPendingWrite()
        } else {
            handler.removeCallbacks(writeRetryRunnable)
            handler.postDelayed(writeRetryRunnable, WRITE_RETRY_DELAY_MS)
        }
    }

    private fun clearPendingWrite() {
        pendingWrite = null
        pendingWriteAttempts = 0
        handler.removeCallbacks(writeRetryRunnable)
    }

    /**
     * Where the next page should start. Normally the exact cursor; while the source
     * journal is being backfilled, every other connection fetches the journal gap
     * instead so the live stream is never starved for the length of the transfer.
     */
    private fun nextDataRequestIndex(): Int {
        val probe = sessionProbeNext && lastIndex > 1
        sessionProbeNext = false
        connectionIsSessionProbe = probe
        if (probe) {
            connectionRequestedBackfillPage = false
            Log.i(SibionicsConstants.TAG, "session probe: requesting idx=1 instead of cursor idx=$lastIndex")
            return 1
        }
        val gap = journalBackfillFromIndex
        val prioritizeLive = handoffLivePriorityRemainingMs() > 0L && !knownChineseJournalGap()
        val turn = journalBackfillTurn && !prioritizeLive
        if (gap > 0 && !prioritizeLive) journalBackfillTurn = !turn
        val index = SibionicsSessionPolicy.dataRequestIndex(
            lastIndex = lastIndex,
            journalGapIndex = gap,
            backfillTurn = turn,
        )
        connectionRequestedBackfillPage = gap > 0 && index == gap && index < lastIndex
        return index
    }

    private val backfillPageSettleRunnable = Runnable {
        if (connectionRequestedBackfillPage && phase == Phase.STREAMING && journalBackfillFromIndex > 0 &&
            handoffLivePriorityRemainingMs() <= 0L
        ) {
            scheduleReconnect("journal backfill page settled", 0L)
        }
    }

    override fun supportsResetAction(): Boolean = true

    override fun sendMaintenanceCommand(opCode: Int): Boolean =
        if (opCode == 0x10 || opCode == 0) resetSensor() else false

    override fun resetSensor(): Boolean {
        Applic.app?.let { SibionicsRegistry.requestReset(it, SerialNumber) }
        pendingResetCommand = false
        val ok = writeResetCommand("user")
        if (ok) {
            return true
        }
        pendingResetCommand = true
        noteLink(SibionicsLinkNotice.RESET_QUEUED)
        connectDevice(0)
        return true
    }

    private fun writeResetCommand(reason: String): Boolean {
        val packet = SibionicsProtocol.buildMaintenanceResetPacket(variant)
        val ok = writeCommand(packet, "reset-$reason")
        if (ok) markResetSent()
        return ok
    }

    /**
     * The command reached the GATT stack, which is not the sensor restarting, so
     * nothing about the tracked session is discarded here. 1.2.1 set the cursor to
     * 1 at this point; a sensor that had not restarted then served its old idx=1
     * as the "new" session - old start date, the whole wear re-downloaded as fresh
     * data. The next link asks for idx=1 instead ([sessionProbeNext]): a restarted
     * sensor answers from its new session and [checkSessionRestart] switches to it.
     */
    private fun markResetSent() {
        handler.removeCallbacks(resetMaintenanceRunnable)
        discardNotificationsUntilResetDisconnect = true
        loggedDiscardedPostResetNotification = false
        handler.removeCallbacks(postResetDiscardTimeoutRunnable)
        handler.postDelayed(postResetDiscardTimeoutRunnable, POST_RESET_DISCARD_TIMEOUT_MS)
        autoResetScheduled = false
        autoResetNotBeforeMs = System.currentTimeMillis() + AUTO_RESET_BACKOFF_MS
        sessionProbeNext = true
        Applic.app?.let {
            SibionicsRegistry.clearResetMaintenanceState(it, SerialNumber)
            SibionicsRegistry.saveAutoResetNotBeforeMs(it, SerialNumber, autoResetNotBeforeMs)
            SibionicsResetReminder.cancel(it, SerialNumber)
        }
        Log.i(
            SibionicsConstants.TAG,
            "reset sent; keeping session start=$startTimeMs idx=$lastIndex until the sensor shows a new one",
        )
        noteLink(SibionicsLinkNotice.RESET_SENT)
    }

    private val postResetDiscardTimeoutRunnable = Runnable {
        if (!discardNotificationsUntilResetDisconnect) return@Runnable
        Log.w(SibionicsConstants.TAG, "reset disconnect timeout; forcing a clean reconnect")
        discardNotificationsUntilResetDisconnect = false
        loggedDiscardedPostResetNotification = false
        scheduleReconnect("reset disconnect timeout")
    }

    private fun finishPostResetDisconnectGuard() {
        handler.removeCallbacks(postResetDiscardTimeoutRunnable)
        discardNotificationsUntilResetDisconnect = false
        loggedDiscardedPostResetNotification = false
    }

    override fun supportsClearCalibrationAction(): Boolean = false

    override fun supportsAutoReset(): Boolean =
        variant == SibionicsConstants.Variant.SIBIONICS2

    override fun getAutoResetDays(): Int = autoResetDays

    override fun setAutoResetDays(days: Int): Boolean {
        if (!supportsAutoReset()) return false
        autoResetDays = if (SibionicsResetPolicy.isEnabled(days)) {
            days
        } else {
            SibionicsResetPolicy.DISABLED_DAYS
        }
        autoResetScheduled = false
        Applic.app?.let { SibionicsRegistry.saveAutoResetDays(it, SerialNumber, autoResetDays) }
        scheduleResetMaintenanceCheck()
        UiRefreshBus.requestStatusRefresh()
        return true
    }

    override fun supportsCustomAlgorithm(): Boolean = true

    override fun isCustomAlgorithmEnabled(): Boolean =
        algorithmSelection.customModelEnabled

    override fun setCustomAlgorithmEnabled(enabled: Boolean): Boolean {
        return setCustomAlgorithmMode(
            algorithmSelection.withModel(
                if (enabled) SibionicsCustomAlgorithmModel.STATE_MODEL
                else SibionicsCustomAlgorithmModel.STOCK,
            ).storageId,
        )
    }

    override fun getCustomAlgorithmMode(): Int = algorithmSelection.storageId

    override fun setCustomAlgorithmMode(mode: Int): Boolean {
        val selection = SibionicsAlgorithmSelection.fromStorage(mode)
        if (algorithmSelection == selection) return true
        rebuildAfterNextSourceSample = false
        synchronized(algorithmLock) {
            algorithmSelection = selection
            algorithm.setSelection(selection)
            algorithmStateDirty = true
            Applic.app?.let { SibionicsRegistry.saveAlgorithmSelection(it, SerialNumber, selection) }
        }
        // Stored intervals describe values the rebuild is about to replace. If
        // the new model does not estimate uncertainty they describe nothing at
        // all, so they go now rather than lingering on the chart until a
        // rebuild happens to overwrite them.
        if (!selection.model.providesUncertainty) {
            tk.glucodata.GlucoseUncertaintyAccess.clearForSensor(SerialNumber)
        }
        // The selection flips integratesUserCalibration(); drop the memoized value so manual
        // calibration isn't double-applied (or silently skipped) until the next record write.
        ManagedSensorRuntime.clearCaches()
        tk.glucodata.CalibrationAccess.notifyExternalCalibrationPipelineChanged()
        scheduleAlgorithmRebuild("algorithm selection ${selection.name}", delayMs = 0L)
        UiRefreshBus.requestStatusRefresh()
        UiRefreshBus.requestDataRefresh()
        return true
    }

    internal fun refreshProbeCalibration(context: Context) {
        // Setup can rescan an already active sensor; updateDevices retains its callback.
        handler.post { synchronized(this@SibionicsBleManager) {
            val scannedProbe = SibionicsRegistry.loadProbeCode(context, SerialNumber)
            val decoded = if (variant == SibionicsConstants.Variant.SIBIONICS2) {
                SibionicsProbeSensitivity.tryDecode(scannedProbe)
            } else null
            if (decoded != null) {
                probeCode = scannedProbe
                automaticSensitivity = decoded
                val effective = sensitivityOverride ?: decoded
                if (effective != sensitivity) {
                    // A different factory calibration invalidates exact continuation.
                    // Stop the old stream and reuse startup recovery: replay the local
                    // journal when complete, otherwise rehydrate from sensor index 1.
                    prepareForReconnect()
                    rebuildGeneration++
                    handler.removeCallbacks(rebuildLaunchRunnable)
                    startupRecoveryGeneration++
                    startupRecoveryRunning = false
                    startupRecoveryIndex = maxOf(lastIndex, rehydrationTargetIndex)
                    sensitivity = effective
                    synchronized(algorithmLock) {
                        algorithm.configure(shortCode, sensitivity, variant, algorithmSelection)
                    }
                    SibionicsRegistry.clearAlgorithmState(context, SerialNumber)
                    algorithmStateDirty = false
                    forceInitialLocalRebuild = true
                    rebuildAfterNextSourceSample = true
                    scheduleReconnect("scanned probe calibration", 0L)
                }
                UiRefreshBus.requestStatusRefresh()
                UiRefreshBus.requestDataRefresh()
            }
        } }
    }

    override fun supportsAlgorithmSensitivity(): Boolean = true

    override fun getAlgorithmSensitivity(): Float = sensitivity

    override fun getAutomaticAlgorithmSensitivity(): Float = automaticSensitivity

    override fun hasAlgorithmSensitivityOverride(): Boolean = sensitivityOverride != null

    override fun setAlgorithmSensitivityOverride(sensitivity: Float?): Boolean {
        if (sensitivity != null && !SibionicsSensitivity.isSupported(sensitivity)) return false
        val normalized = sensitivity
            ?.let { (it * 100f).roundToInt() / 100f }
            ?.takeIf(SibionicsSensitivity::isSupported)
        synchronized(algorithmLock) {
            if (normalized == sensitivityOverride) return true
            sensitivityOverride = normalized
            this.sensitivity = normalized ?: automaticSensitivity
            Applic.app?.let {
                SibionicsRegistry.saveAlgorithmSensitivityOverride(it, SerialNumber, normalized)
                // A checkpoint encodes calculations made with the previous sensitivity.
                // Clearing it makes a killed/restarted rebuild resume from source samples.
                SibionicsRegistry.clearAlgorithmState(it, SerialNumber)
            }
            algorithmStateDirty = true
        }
        scheduleAlgorithmRebuild(
            reason = if (normalized == null) {
                "restore sensor sensitivity $automaticSensitivity"
            } else {
                "algorithm sensitivity $normalized"
            },
            delayMs = 0L,
        )
        UiRefreshBus.requestStatusRefresh()
        UiRefreshBus.requestDataRefresh()
        return true
    }

    private fun maybeScheduleAutoReset() {
        if (variant != SibionicsConstants.Variant.SIBIONICS2 ||
            autoResetScheduled || pendingResetCommand || startTimeMs <= 0L
        ) return
        if (System.currentTimeMillis() < autoResetNotBeforeMs) {
            // A reset went out recently. If the sensor ignored it the start date is
            // still the old session's and would ask for another one straight away.
            handler.removeCallbacks(resetMaintenanceRunnable)
            handler.postDelayed(resetMaintenanceRunnable, RESET_COMFORT_RECHECK_MS)
            return
        }
        val context = Applic.app ?: return
        val now = System.currentTimeMillis()
        val decision = SibionicsResetPolicy.evaluate(
            nowMs = now,
            startTimeMs = startTimeMs,
            autoResetDays = autoResetDays,
            postponedUntilMs = SibionicsRegistry.loadResetPostponedUntilMs(context, SerialNumber),
            lastReminderAtMs = SibionicsRegistry.loadResetReminderAtMs(context, SerialNumber),
            glucoseMgdl = latestGlucoseMgdl,
            rateMgdlPerMin = latestRateMgdlPerMin,
        )
        if (decision.showReminder) {
            SibionicsRegistry.markResetReminderShown(context, SerialNumber, now)
            SibionicsResetReminder.show(
                context = context,
                sensorId = SerialNumber,
                dueAtMs = SibionicsResetPolicy.dueAtMs(startTimeMs, autoResetDays),
                hardDeadlineMs = SibionicsResetPolicy.hardDeadlineMs(startTimeMs),
                nowMs = now,
            )
        }
        if (!decision.resetNow) {
            scheduleResetMaintenanceCheck()
            return
        }
        autoResetScheduled = true
        Log.i(
            SibionicsConstants.TAG,
            "auto reset due serial=$SerialNumber forced=${decision.forced} " +
                "enabled=${SibionicsResetPolicy.isEnabled(autoResetDays)} days=$autoResetDays",
        )
        handler.post { resetSensor() }
    }

    private fun scheduleResetMaintenanceCheck() {
        handler.removeCallbacks(resetMaintenanceRunnable)
        if (variant != SibionicsConstants.Variant.SIBIONICS2 ||
            autoResetScheduled || pendingResetCommand || startTimeMs <= 0L
        ) return
        val context = Applic.app ?: return
        val now = System.currentTimeMillis()
        val dueAt = SibionicsResetPolicy.dueAtMs(startTimeMs, autoResetDays)
        val hardDeadline = SibionicsResetPolicy.hardDeadlineMs(startTimeMs)
        val reminderAt = dueAt - SibionicsResetPolicy.REMINDER_LEAD_MS
        val postponedUntil = SibionicsRegistry.loadResetPostponedUntilMs(context, SerialNumber)
        val lastReminderAt = SibionicsRegistry.loadResetReminderAtMs(context, SerialNumber)
        val candidates = buildList {
            if (reminderAt > now) add(reminderAt)
            if (dueAt > now) add(dueAt)
            if (postponedUntil > now) add(postponedUntil)
            if (lastReminderAt > 0L && lastReminderAt + SibionicsResetPolicy.POSTPONE_MS > now) {
                add(lastReminderAt + SibionicsResetPolicy.POSTPONE_MS)
            }
            if (hardDeadline > now) add(hardDeadline)
            if (now >= reminderAt && now < hardDeadline) add(now + RESET_COMFORT_RECHECK_MS)
            if (now >= reminderAt && lastReminderAt <= 0L && postponedUntil <= now) add(now + 1_000L)
        }
        val next = candidates.minOrNull() ?: now + 1_000L
        handler.postDelayed(resetMaintenanceRunnable, (next - now).coerceAtLeast(1_000L))
    }

    override fun clearSensorCalibration(): Boolean {
        scheduleAlgorithmRebuild("manual local rebuild", delayMs = 0L)
        return true
    }

    override fun getManagedCurrentSnapshot(maxAgeMillis: Long): ManagedSensorCurrentSnapshot? {
        val time = latestReadingTimeMs
        val glucose = latestGlucoseMgdl
        if (time <= 0L || !glucose.isFinite() || glucose <= 0f) return null
        if (abs(System.currentTimeMillis() - time) > maxAgeMillis) return null
        val raw = latestRawMgdl
        val displayGlucose = toDisplay(glucose)
        val displayRaw = if (raw.isFinite() && raw > 0f) toDisplay(raw) else Float.NaN
        val displayRate = if (latestRateMgdlPerMin.isFinite()) {
            if (Applic.unit == 1) latestRateMgdlPerMin / SibionicsConstants.MGDL_PER_MMOLL else latestRateMgdlPerMin
        } else {
            Float.NaN
        }
        return ManagedSensorCurrentSnapshot(
            timeMillis = time,
            glucoseValue = displayGlucose,
            rawGlucoseValue = displayRaw,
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
            // The header says what the link is doing; this row only what last went
            // wrong. It used to repeat whatever text the shared scanner left behind.
            connectionStatus = linkNoticeText(),
            detailedStatus = currentStatusText(),
            subtitleStatus = currentStatusText(),
            showConnectionStatusInDetails = true,
            startTimeMs = startTimeMs,
            officialEndMs = officialEndMs(),
            expectedEndMs = expectedEndMs(),
            isUiEnabled = !stop,
            isActive = SensorIdentity.matches(activeSensorId, SerialNumber),
            rssi = readrssi,
            dataptr = 0L,
            viewMode = viewMode,
            autoResetDays = autoResetDays,
            customAlgorithmEnabled = algorithmSelection.customModelEnabled,
            customAlgorithmMode = algorithmSelection.storageId,
            algorithmSensitivity = sensitivity,
            automaticAlgorithmSensitivity = automaticSensitivity,
            hasAlgorithmSensitivityOverride = sensitivityOverride != null,
            supportsDisplayModes = supportsDisplayModes(),
            supportsManualCalibration = supportsManualCalibration(),
            supportsHardwareReset = supportsResetAction(),
            supportsClearCalibration = supportsClearCalibrationAction(),
            sensorDetailTelemetry = detailTelemetry(),
            isVendorPaired = true,
            isVendorConnected = mBluetoothGatt != null && phase == Phase.STREAMING,
            catchingUp = hasProgressingHistory(),
            sensorRemainingHours = remainingHours(),
            sensorAgeHours = ageHours(),
            batteryPercent = if (variant == SibionicsConstants.Variant.SIBIONICS2) lastBatteryPercent else -1,
            vendorModel = variant.displayLabel,
//            vendorFirmware = SibionicsConstants.initialProtocolMode(variant, protocolMode).name,
        )

    override fun getDetailedBleStatus(): String = currentStatusText()

    private fun bluetoothEnabled(): Boolean = runCatching {
        (Applic.app?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled
    }.getOrNull() ?: true

    // Presentation only; never clear transfer flags or change the request
    // cursor/retry policy because of a stale progress counter.
    private fun hasProgressingHistory(): Boolean =
        (historyTransferActive || algorithmRehydrating) &&
            System.currentTimeMillis() - historyGrewAtMs in 0L until CATCH_UP_GROWTH_WINDOW_MS

    private fun currentLinkView(): SibionicsLinkView = SibionicsLinkPolicy.view(
        phase = phase,
        idleReason = idleReason,
        paused = uiPaused || stop,
        bluetoothOn = bluetoothEnabled(),
        restoring = startupRecoveryRunning,
        inHistoryTransfer = hasProgressingHistory(),
        historyShowable = SibionicsSessionPolicy.shouldShowHistoryProgress(
            historyReceivedCount,
            historyTotalCount,
            hasReceivedLiveReading = lastLiveIndexSeen >= 0,
        ),
        hasLiveReading = lastLiveIndexSeen >= 0,
        hasAnyReading = latestReadingTimeMs > 0L,
    )

    private fun currentStatusText(): String = when (currentLinkView()) {
        SibionicsLinkView.DISCONNECTED -> disconnectedStatus()
        SibionicsLinkView.BLUETOOTH_OFF -> appString(R.string.status_bluetooth_off, "Bluetooth off")
        SibionicsLinkView.CONNECTING -> connectingStatus()
        SibionicsLinkView.PHASE_STEP -> when (phase) {
            Phase.CONNECTING -> connectingStatus()
            Phase.DISCOVERING -> "Discovering"
            Phase.ENABLING_NOTIFY -> "Subscribing"
            Phase.PROBING_CHINESE -> "Probing"
            Phase.AUTHENTICATING -> "Authenticating"
            Phase.ACTIVATING -> "Activating"
            Phase.SYNCING_TIME -> "Syncing time"
            Phase.REQUESTING_DATA -> "Requesting data"
            else -> connectingStatus()
        }
        SibionicsLinkView.WAITING_FOR_DATA -> waitingForDataStatus()
        SibionicsLinkView.HISTORY -> historyProgressStatus()
        SibionicsLinkView.CONNECTED -> connectedStatus()
        SibionicsLinkView.FAILED -> linkNoticeText().ifBlank {
            appString(R.string.status_connection_failed, "Connection failed")
        }
    }

    private fun linkNoticeText(): String = when (linkNotice) {
        SibionicsLinkNotice.NONE -> ""
        SibionicsLinkNotice.LINK_STATUS ->
            appString(R.string.status_connection_failed, "Connection failed") + " ($linkNoticeCode)"
        SibionicsLinkNotice.NOT_FOUND -> appString(R.string.status_sensor_not_found, "Sensor not found nearby")
        SibionicsLinkNotice.AUTH_FAILED -> appString(R.string.status_auth_failed, "Authentication failed")
        SibionicsLinkNotice.NOT_RESPONDING -> appString(R.string.status_sensor_not_responding, "Sensor not responding")
        SibionicsLinkNotice.SERVICE_MISSING ->
            appString(R.string.status_connection_failed, "Connection failed") +
                if (linkNoticeCode != 0) " ($linkNoticeCode)" else ""
        SibionicsLinkNotice.RESET_QUEUED -> "Reset queued"
        SibionicsLinkNotice.RESET_SENT -> "Reset sent"
    }

    private fun appString(resId: Int, fallback: String): String =
        runCatching { Applic.app.getString(resId) }.getOrNull() ?: fallback

    private fun noteLink(notice: SibionicsLinkNotice, code: Int = 0) {
        linkNotice = notice
        linkNoticeCode = code
        publishStatus()
    }

    private fun clearLinkNotice() {
        linkNotice = SibionicsLinkNotice.NONE
        linkNoticeCode = 0
    }

    /** A data batch arrived: the session is alive even when its phase did not change. */
    private fun noteSessionProgress() {
        lastProgressMs = System.currentTimeMillis()
    }

    override fun requestBatteryRefresh(): Boolean {
        if (stop || uiPaused || phase != Phase.STREAMING || batteryLevelChar == null) return false
        if (batteryReadPurpose != null || manualBatteryRefreshQueued) return false
        manualBatteryRefreshQueued = true
        handler.post {
            manualBatteryRefreshQueued = false
            if (!stop && !uiPaused && phase == Phase.STREAMING) {
                if (!batteryStabilizationComplete) {
                    handler.removeCallbacks(batteryStabilizationRunnable)
                    batteryStabilizationScheduled = false
                }
                requestBatteryRead(
                    if (batteryStabilizationComplete) {
                        BatteryReadPurpose.MANUAL
                    } else {
                        BatteryReadPurpose.STABILIZATION
                    },
                )
            }
        }
        return true
    }

    private fun detailTelemetry(): String =
        buildString {
//            append(" • ")
//            append(variant.id)
//            append(" • idx=")
//            append(lastIndex)

            if (shortCode.isNotBlank()) {
                append(
                    when {
                        sensitivityOverride != null -> "customSens="
                        (variant == SibionicsConstants.Variant.SIBIONICS2 &&
                            SibionicsProbeSensitivity.tryDecode(probeCode) != null) ||
                            SibionicsSensitivity.tryDecode(shortCode) != null -> "qrSens="
                        else -> "fallbackSens="
                    },
                )
                append("%.2f".format(sensitivity))
            }
            if (latestTemperatureC.isFinite()) {
                append(" • ")
                append("temp=")
                append("%.1f".format(latestTemperatureC))
            }
            if (shortCode.isNotBlank()) {
                append(" ")
                append(shortCode)
            }
            append(" • ")
            append(protocolMode.name)

        }

    private fun officialEndMs(): Long =
        if (startTimeMs > 0L) startTimeMs + variant.officialLifetimeMs else 0L

    private fun expectedEndMs(): Long {
        if (startTimeMs <= 0L) return 0L
        return startTimeMs + variant.expectedLifetimeMs
    }

    private fun remainingHours(): Int {
        val end = expectedEndMs()
        if (end <= 0L) return -1
        val remaining = end - System.currentTimeMillis()
        return if (remaining <= 0L) 0 else (remaining / 3_600_000L).toInt()
    }

    private fun ageHours(): Int =
        if (startTimeMs <= 0L) -1 else ((System.currentTimeMillis() - startTimeMs) / 3_600_000L).toInt()

    private fun toDisplay(mgdl: Float): Float =
        if (Applic.unit == 1) mgdl / SibionicsConstants.MGDL_PER_MMOLL else mgdl

    private fun connectedStatus(): String =
        runCatching { Applic.app.getString(R.string.status_connected) }.getOrDefault("Connected")

    private fun disconnectedStatus(): String =
        runCatching { Applic.app.getString(R.string.status_disconnected) }.getOrDefault("Disconnected")

    private fun connectingStatus(): String =
        runCatching { Applic.app.getString(R.string.connecting) }.getOrDefault("Connecting...")

    private fun waitingForDataStatus(): String =
        runCatching { Applic.app.getString(R.string.status_waiting_for_data) }.getOrDefault("Connected, waiting for data...")

    private fun historyProgressStatus(): String {
        val label = runCatching { Applic.app.getString(R.string.historyname) }.getOrDefault("History")
        return "$label ${historyReceivedCount.coerceAtLeast(0)}/${historyTotalCount.coerceAtLeast(historyReceivedCount)}"
    }

    /**
     * constatstatusstr is what the ongoing notification and the AOD overlay show for
     * the active sensor, so it carries the same text as the card header.
     */
    private fun publishStatus() {
        constatstatusstr = currentStatusText()
        UiRefreshBus.requestStatusRefresh()
    }

    private fun knownBleAddress(): String? =
        SibionicsConstants.normalizeBleAddress(mActiveDeviceAddress)
            ?: SibionicsConstants.normalizeBleAddress(record?.address)
            ?: SibionicsConstants.normalizeBleAddress(SibionicsRegistry.findRecord(Applic.app, SerialNumber)?.address)

    // BluetoothAdapter.getDefaultAdapter(): the fallback when no BluetoothManager is reachable; minSdk 26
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

    private fun beginAdvertisementRecovery(
        reason: String,
        failedDuringConnect: Boolean = true,
    ): Boolean {
        val address = knownBleAddress()
        if (!SibionicsSessionPolicy.shouldUseAdvertisementRecovery(
                failedDuringConnect = failedDuringConnect,
                isStopped = stop,
                isPaused = uiPaused,
                hasKnownAddress = address != null,
                recoveryAlreadyActive = advertisementRecovery.isActive,
            )
        ) {
            return advertisementRecovery.isActive
        }
        cancelScheduledReconnect()
        phase = Phase.IDLE
        Log.i(SibionicsConstants.TAG, "scan for saved sensor after $reason serial=$SerialNumber")
        val started = advertisementRecovery.start(
            address = address!!,
            advertisedName = pendingMatchedBleName.ifBlank { record?.bleName.orEmpty() },
            timeoutMs = ADVERTISEMENT_RECOVERY_TIMEOUT_MS,
        )
        idleReason = if (started) SibionicsIdleReason.SEARCHING else SibionicsIdleReason.NONE
        publishStatus()
        return started
    }

    private fun finishAdvertisementRecovery(advertisement: SibionicsAdvertisement?) {
        if (stop || uiPaused) return
        if (advertisement == null) {
            Log.w(SibionicsConstants.TAG, "saved sensor advertisement not seen serial=$SerialNumber")
            phase = Phase.IDLE
            linkNotice = SibionicsLinkNotice.NOT_FOUND
            linkNoticeCode = 0
            scheduleReconnect("advertisement recovery timeout")
            return
        }
        pendingMatchedBleName = SibionicsConstants.normalizeBleName(advertisement.name)
        setDevice(advertisement.device)
        phase = Phase.IDLE
        Log.i(
            SibionicsConstants.TAG,
            "saved sensor advertisement recovered name=${pendingMatchedBleName.ifBlank { "unknown" }} serial=$SerialNumber",
        )
        connectDevice(0)
    }

    private fun scheduleReconnect(reason: String, delayMs: Long = RECONNECT_DELAY_MS) {
        if (stop || uiPaused) return
        Log.i(SibionicsConstants.TAG, "schedule reconnect in ${delayMs}ms: $reason")
        val delay = delayMs.coerceAtLeast(0L)
        handler.removeCallbacks(reconnectRunnable)
        reconnectDueAtMs = System.currentTimeMillis() + delay
        if (phase == Phase.IDLE) idleReason = SibionicsIdleReason.RECONNECT_SCHEDULED
        handler.postDelayed(reconnectRunnable, delay)
        armLinkWatchdog()
        publishStatus()
    }

    private fun cancelScheduledReconnect() {
        handler.removeCallbacks(reconnectRunnable)
        reconnectDueAtMs = 0L
        if (idleReason == SibionicsIdleReason.RECONNECT_SCHEDULED) idleReason = SibionicsIdleReason.NONE
    }

    /**
     * One check every [SibionicsLinkPolicy.WATCHDOG_INTERVAL_MS] while the driver is
     * enabled. Each failure path schedules its own retry, but a single one that did
     * not — a refused connect, a lost callback, a pause that came and went — used to
     * leave the sensor idle until it was removed and added again.
     */
    private fun armLinkWatchdog() {
        if (linkWatchdogArmed || stop || uiPaused) return
        linkWatchdogArmed = true
        // Callers race on the flag from several threads; removing first keeps one chain.
        handler.removeCallbacks(linkWatchdogRunnable)
        handler.postDelayed(linkWatchdogRunnable, SibionicsLinkPolicy.WATCHDOG_INTERVAL_MS)
    }

    private val linkWatchdogRunnable = Runnable {
        linkWatchdogArmed = false
        if (stop || uiPaused) return@Runnable
        runCatching { checkLinkHealth() }
            .onFailure { Log.stack(SibionicsConstants.TAG, "link watchdog", it) }
        armLinkWatchdog()
    }

    private fun checkLinkHealth() {
        if (CloneSensorRegistry.isCloneSensor(SerialNumber) ||
            SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)
        ) return
        val now = System.currentTimeMillis()
        val bluetoothOn = bluetoothEnabled()
        if (!bluetoothOn && phase == Phase.IDLE && idleReason != SibionicsIdleReason.BLUETOOTH_OFF) {
            idleReason = SibionicsIdleReason.BLUETOOTH_OFF
            publishStatus()
        }
        val action = SibionicsLinkPolicy.watchdogAction(
            phase = phase,
            idleReason = idleReason,
            sinceProgressMs = now - lastProgressMs,
            reconnectOverdueMs = if (reconnectDueAtMs > 0L) now - reconnectDueAtMs else 0L,
            recoveryActive = advertisementRecovery.isActive,
            restoring = startupRecoveryRunning,
            bluetoothOn = bluetoothOn,
        )
        when (action) {
            SibionicsWatchdogAction.NONE -> Unit
            SibionicsWatchdogAction.RECYCLE -> {
                Log.w(
                    SibionicsConstants.TAG,
                    "watchdog: no progress in phase=$phase for ${(now - lastProgressMs) / 1000}s; " +
                        "reconnecting serial=$SerialNumber",
                )
                noteLink(SibionicsLinkNotice.NOT_RESPONDING)
                prepareForReconnect()
                connectOrScan("watchdog recycle")
            }
            SibionicsWatchdogAction.CONNECT -> {
                Log.i(
                    SibionicsConstants.TAG,
                    "watchdog: idle reason=$idleReason with nothing scheduled; connecting serial=$SerialNumber",
                )
                connectOrScan("watchdog")
            }
        }
    }

    /**
     * connectDevice() returns false only when there is no device to connect to; the
     * shared scanner is what finds one then, so ask it (at most every two minutes,
     * it backs off on its own).
     */
    private fun connectOrScan(reason: String) {
        if (connectDevice(0)) return
        if (stop || uiPaused || idleReason != SibionicsIdleReason.NEEDS_SCAN) return
        val now = System.currentTimeMillis()
        if (now - lastScanRequestMs < SCAN_REQUEST_INTERVAL_MS) return
        lastScanRequestMs = now
        Log.i(SibionicsConstants.TAG, "no device for $SerialNumber ($reason); asking the shared scanner")
        runCatching { SensorBluetooth.startscan() }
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

    private fun armSetupStageTimeout() {
        handler.removeCallbacks(setupStageTimeoutRunnable)
        handler.postDelayed(setupStageTimeoutRunnable, SETUP_STAGE_TIMEOUT_MS)
    }

    /** Relax the link even when history keeps arriving and no live sample has landed yet. */
    private fun armHighPriorityCap() {
        if (connectionPrioritySettled || highPriorityCapArmed) return
        highPriorityCapArmed = true
        handler.postDelayed(highPriorityCapRunnable, HIGH_PRIORITY_MAX_MS)
    }

    private val highPriorityCapRunnable = Runnable {
        if (!stop && !uiPaused && phase == Phase.STREAMING) {
            settleConnectionPriority()
        }
    }

    private fun settleConnectionPriority() {
        handler.removeCallbacks(highPriorityCapRunnable)
        if (connectionPrioritySettled) return
        connectionPrioritySettled = true
        val connectedGatt = mBluetoothGatt ?: return
        handler.postDelayed({
            if (!stop && phase == Phase.STREAMING && mBluetoothGatt === connectedGatt) {
                runCatching {
                    connectedGatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                }
                Log.d(SibionicsConstants.TAG, "settled BLE priority after streaming serial=$SerialNumber")
            }
        }, 2_000L)
    }

    private val reconnectRunnable = Runnable {
        reconnectDueAtMs = 0L
        if (!stop && !uiPaused) {
            prepareForReconnect()
            connectOrScan("reconnect")
        }
    }

    @Synchronized
    private fun prepareForReconnect() {
        notificationDispatcher.invalidateSession()
        handler.removeCallbacks(connectCallbackTimeoutRunnable)
        handler.removeCallbacks(setupStageTimeoutRunnable)
        handler.removeCallbacks(authTimeoutRunnable)
        handler.removeCallbacks(handshakeTimeoutRunnable)
        handler.removeCallbacks(chineseProbeTimeoutRunnable)
        handler.removeCallbacks(chineseDataTimeoutRunnable)
        handler.removeCallbacks(streamingTimeoutRunnable)
        handler.removeCallbacks(chinesePollRunnable)
        handler.removeCallbacks(backfillPageSettleRunnable)
        clearPendingWrite()
        val staleGatt = mBluetoothGatt
        disconnectedGatt = null
        service = null
        notifyChar = null
        writeChar = null
        batteryLevelChar = null
        resetBatterySession()
        mActiveBluetoothDevice = null
        phase = Phase.IDLE
        staleGatt?.let(retiredGatts::add)
        // Also cancels a delayed SuperGattCallback connection task. Closing only
        // the visible GATT can otherwise leave connectPending=true forever.
        closeGattTransport()
    }

    private fun scheduleAuthTimeout() {
        handler.removeCallbacks(authTimeoutRunnable)
        handler.postDelayed(authTimeoutRunnable, CHINESE_PROBE_TIMEOUT_MS)
    }

    private fun scheduleHandshakeTimeout() {
        handler.removeCallbacks(handshakeTimeoutRunnable)
        handler.postDelayed(handshakeTimeoutRunnable, HANDSHAKE_TIMEOUT_MS)
    }

    private val handshakeTimeoutRunnable = Runnable {
        if (phase == Phase.ACTIVATING || phase == Phase.SYNCING_TIME || phase == Phase.REQUESTING_DATA) {
            if (handshakeRestartsThisConnection >= 1) {
                // Authenticating again on a link that already stalled once only cycles
                // auth → stall → auth for as long as the sensor keeps the link up.
                Log.w(SibionicsConstants.TAG, "handshake stalled again in phase=$phase; reconnecting")
                noteLink(SibionicsLinkNotice.NOT_RESPONDING)
                scheduleReconnect("handshake stalled", delayMs = 500L)
            } else {
                handshakeRestartsThisConnection++
                Log.w(SibionicsConstants.TAG, "handshake timeout in phase=$phase; authenticating again")
                sendAuthPacket()
            }
        }
    }

    private fun scheduleChineseProbeTimeout() {
        handler.removeCallbacks(chineseProbeTimeoutRunnable)
        handler.postDelayed(chineseProbeTimeoutRunnable, CHINESE_PROBE_TIMEOUT_MS)
    }

    private fun scheduleChineseDataTimeout() {
        handler.removeCallbacks(chineseDataTimeoutRunnable)
        handler.postDelayed(chineseDataTimeoutRunnable, CHINESE_DATA_TIMEOUT_MS)
    }

    private val chineseProbeTimeoutRunnable = Runnable {
        if (phase == Phase.PROBING_CHINESE) switchToV120("Chinese probe timeout")
    }

    private val chineseDataTimeoutRunnable = Runnable {
        if (protocolMode == SibionicsConstants.ProtocolMode.CHINESE) {
            sendChineseDataRequest(probing = false)
            scheduleChineseDataTimeout()
        }
    }

    private fun scheduleChinesePoll(delayMs: Long = CHINESE_POLL_INTERVAL_MS) {
        handler.removeCallbacks(chinesePollRunnable)
        handler.postDelayed(chinesePollRunnable, delayMs)
    }

    private val chinesePollRunnable = Runnable {
        if (!stop && protocolMode == SibionicsConstants.ProtocolMode.CHINESE) {
            if (batteryReadPurpose != null) {
                scheduleChinesePoll(delayMs = 1_000L)
            } else {
                sendChineseDataRequest(probing = false)
                scheduleChinesePoll()
            }
        }
    }

    private fun scheduleStreamingTimeout() {
        handler.removeCallbacks(streamingTimeoutRunnable)
        handler.postDelayed(streamingTimeoutRunnable, STREAMING_TIMEOUT_MS)
    }

    /**
     * Armed by every data batch, so firing means nothing arrived for
     * [STREAMING_TIMEOUT_MS]. It used to also require the last *sample* to be stale;
     * a sensor clock running ahead made a silent link look fresh, the check passed,
     * and the timer was never armed again.
     */
    private val streamingTimeoutRunnable = Runnable {
        if (phase == Phase.STREAMING && !stop && !uiPaused) {
            Log.w(SibionicsConstants.TAG, "no data for ${STREAMING_TIMEOUT_MS / 1000}s while streaming; reconnecting")
            noteLink(SibionicsLinkNotice.NOT_RESPONDING)
            scheduleReconnect("streaming timeout", delayMs = 0L)
        }
    }
}
