// JugglucoNG — iCanHealth (Sinocare iCan i3/i6/i7) Driver
// ICanHealthBleManager.kt — BLE manager for the standard CGM 0x181F service
//
// Protocol notes from RE:
// - Real identity is the DIS serial number, not the advertisement name.
// - Real auth is AES-CBC over a standalone userId/serial fallback, not a lookup table.
// - `0x2AA7` can carry live data plus authenticated history in several payload families:
//   legacy 19-byte live frames, raw 16-byte CBC history frames, and vendor `SN` batches.

package tk.glucodata.drivers.icanhealth

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.BitSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.round
import tk.glucodata.Applic
import tk.glucodata.HistoryReplaceOutcome
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log
import tk.glucodata.alerts.AlertRuntimeManager
import tk.glucodata.logd
import tk.glucodata.logi
import tk.glucodata.Natives
import tk.glucodata.NightscoutUploadWake
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorUiFamily

@SuppressLint("MissingPermission")
class ICanHealthBleManager(
    serial: String,
    dataptr: Long,
) : SuperGattCallback(serial, dataptr, SENSOR_GEN), ICanHealthDriver {

    companion object {
        private const val TAG = ICanHealthConstants.TAG

        const val SENSOR_GEN = 0

        private const val CONNECTION_ATTEMPT_TIMEOUT_MS = 120_000L
        private const val GATT_OP_TIMEOUT_MS = 10_000L
        private const val GATT_TIMEOUT_RETRY_BASE_MS = 30_000L
        private const val GATT_TIMEOUT_RETRY_MAX_MS = 5 * 60_000L
        private const val GATT_TIMEOUT_STREAK_RESET_MS = 30 * 60_000L
        private const val REBIND_CANDIDATE_TIMEOUT_MS = 45_000L
        private const val REBIND_RETRY_BACKOFF_MS = 60_000L
        private const val MTU_REQUEST_TIMEOUT_MS = 12_000L
        private const val TARGET_MTU = 517
        private const val MIN_VENDOR_HISTORY_MTU = 247
        private const val RECONNECT_ALARM_MIN_DELAY_MS = 10_000L
        private const val AUTHENTICATED_RECONNECT_DELAY_MS = 2_000L
        private const val FIRST_VALUE_BRUTE_RECONNECT_DELAY_MS = 8_000L
        private const val NEXT_READING_WAKE_EARLY_WINDOW_MS = 15_000L
        private const val NEXT_READING_BRUTE_RECONNECT_DELAY_MS = 8_000L
        private const val NEXT_READING_BRUTE_GRACE_WINDOW_MS = 45_000L
        private const val GENERIC_RECONNECT_SLOP_MS = 5_000L
        private const val ICAN_LOSS_SIGNAL_SHOWTIME_MS = 15 * 60 * 1000L
        private const val POST_MEASUREMENT_DISCONNECT_DELAY_MS = 1_500L
        private const val NO_DATA_WATCHDOG_MS = 210_000L
        private const val DRIVER_NOTIFICATION_REFRESH_DELAY_MS = 900L
        private const val SEQUENCE_UNIT_MS = 60_000L
        private const val SENSOR_INFO_TIMEOUT_MS = 1_500L
        private const val HIGH_SETUP_PRIORITY_LIMIT_MS = 30_000L
        private const val BALANCED_PRIORITY_RETRY_MS = 5_000L
        private const val LIVE_SEQUENCE_LAG_ALLOWANCE = 3
        private const val MAX_SESSION_TIMESTAMP_PAST_DRIFT_MS = 6 * 60 * 60 * 1000L
        private const val MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS = 2 * 60 * 1000L
        // Generous enough for sensor-vs-phone clock drift over a full wear period, far tighter
        // than the smallest real UTC offset (15 minutes granularity, one hour in practice).
        private const val MAX_SESSION_TIMELINE_SEQUENCE_DRIFT_MS = 30 * 60 * 1000L
        // Live timestamps are allowed to sit a hair ahead of the clock we compare them against;
        // the anchor is sampled a few milliseconds after `now` on a busy handler thread.
        private const val MAX_LIVE_TIMESTAMP_FUTURE_SKEW_MS = 5_000L
        private const val MAX_LIVE_TIMESTAMP_LAG_MS = 10 * 60 * 1000L
        private const val RECENT_GLUCOSE_WINDOW_SIZE = 24
        private const val NATIVE_MIRROR_STREAM_WINDOW_SEC = 15L * 24L * 60L * 60L
        private const val HISTORY_SYNC_STATUS_STEP = 500
        private const val WEAR_HISTORY_WRITE_ATTEMPTS = 3
        private const val HISTORY_REFUSED_COOLDOWN_MS = 60 * 60_000L
        private const val HISTORY_LEGACY_PROBE_COOLDOWN_MS = 6 * 60 * 60_000L
        private const val HISTORY_TRANSPORT_COOLDOWN_MS = 60_000L
        private const val HISTORY_REPAIR_COOLDOWN_MS = 24 * 60 * 60_000L
        private const val HISTORY_IDLE_TIMEOUT_MS = 4 * 60_000L
        private const val HISTORY_MAX_DURATION_MS = 15 * 60_000L
        private const val HISTORY_TZ_REPAIR_CONFIRMED = -1

        // CorrectCode (per-sensor calibration table) write path, mirroring the 2026-10-20
        // vendor capture: after the `1A` ack and the Session Start Time write, three
        // `[F2 10 <16 B>]` writes ~3 s later, each acked `1C F2 01` ~0.5 s apart.
        // Dry-run builds and logs the chunks without touching the sensor; set to false
        // for the live write tests (plan doc §7.8, T1b/T2).
        private const val CORRECT_CODE_WRITE_DRY_RUN = false
        private const val CORRECT_CODE_WRITE_DELAY_MS = 3_000L
        private const val CORRECT_CODE_FETCH_GRACE_MS = 20_000L
        private const val CORRECT_CODE_CHUNK_GAP_MS = 250L

        /** Tight ack window, started once the chunk write actually left the radio. */
        private const val CORRECT_CODE_CHUNK_TIMEOUT_MS = 2_000L

        /** Calibration ack windows: a loose queue guard and a tight window after the write. */
        private const val CALIBRATION_WRITE_GUARD_MS = 10_000L
        private const val CALIBRATION_ACK_TIMEOUT_MS = 2_000L

        /** Loose guard for the enqueue phase: setup ops may sit ahead of the chunk in the queue. */
        private const val CORRECT_CODE_CHUNK_GUARD_MS = 10_000L
    }

    enum class Phase {
        IDLE,
        GATT_CONNECTING,
        DISCOVERING_SERVICES,
        AUTH_PRIME,
        AUTH_HANDSHAKE,
        POST_AUTH_SETUP,
        STARTING_SENSOR,
        STREAMING,
    }

    private enum class HistoryBackfillPhase {
        NONE,
        GLUCOSE,
    }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    @Volatile
    private var uiPaused = false

    private val handlerThread = HandlerThread("iCan-$serial").also { it.start() }
    private val handler = Handler(handlerThread.looper)
    // Keep GATT deadlines and connection-priority timers independent of Room and JNI.
    private val historyThread = HandlerThread("iCan-history-$serial").also { it.start() }
    private val historyWorker = Handler(historyThread.looper)

    private sealed class GattOp {
        data class EnableNotify(val charUuid: UUID) : GattOp()
        data class EnableIndicate(val charUuid: UUID) : GattOp()
        data class Write(
            val charUuid: UUID,
            val data: ByteArray,
            val serviceUuid: UUID = ICanHealthConstants.CGM_SERVICE,
            val correctCodeOwner: List<ByteArray>? = null,
            val correctCodeIndex: Int = -1,
        ) : GattOp() {
            @Volatile var completionStatus: Int? = null
        }
        data class Read(
            val charUuid: UUID,
            val serviceUuid: UUID = ICanHealthConstants.CGM_SERVICE,
            val optionalTelemetry: Boolean = false,
        ) : GattOp()
    }

    private val gattQueue = ArrayDeque<GattOp>()
    @Volatile private var gattOpActive = false
    @Volatile private var gattOpInFlight: GattOp? = null

    private var cgmService: BluetoothGattService? = null
    private var disService: BluetoothGattService? = null
    private var charMeasurement: BluetoothGattCharacteristic? = null
    private var charStatus: BluetoothGattCharacteristic? = null
    private var charSessionStart: BluetoothGattCharacteristic? = null
    private var charRacp: BluetoothGattCharacteristic? = null
    private var charSpecificOps: BluetoothGattCharacteristic? = null

    @Volatile
    var aesKey: ByteArray? = null
        private set

    @Volatile private var isAuthenticated = false
    @Volatile private var hasAuthenticatedReconnectHint = false
    @Volatile private var authAttempted = false
    @Volatile private var hasExplicitAesKey = false
    @Volatile private var postAuthSetupStarted = false
    @Volatile private var historyBackfillRequested = false
    @Volatile private var shouldRequestAuthenticatedHistoryBackfill = true
    @Volatile private var nativeLifetimeDeclaredFor: String? = null
    @Volatile private var sawUnsupportedSnHistoryBatch = false
    @Volatile private var historyBackfillPhase = HistoryBackfillPhase.NONE
    @Volatile private var glucoseHistoryImportedRecordCount = 0
    @Volatile private var lastHistorySyncStatusBucket = -1
    @Volatile private var pendingGlucoseHistoryStartSequence = ICanHealthConstants.DEFAULT_READING_INTERVAL_MINUTES
    @Volatile private var modernHistoryAvailable = true
    private var useModernGlucoseHistoryCommand = true
    private var preferLegacyHistory = false
    private var legacyRefusalProbeRetryAtMs = 0L
    @Volatile private var awaitingMtuNegotiation = false
    @Volatile private var negotiatedMtu = 23
    @Volatile private var serviceDiscoveryStarted = false
    @Volatile private var serviceDiscoveryHandled = false

    @Volatile private var lastConnectionStartedAtMs = 0L
    @Volatile private var receivedGlucoseThisConnection = false
    @Volatile private var lastGlucoseReceiptRealtimeMs = 0L
    @Volatile private var lastLiveGlucoseElapsedMs = 0L
    @Volatile private var noDataDeadlineElapsedMs = 0L
    private val decodedHistorySequences = BitSet()
    private val historyUnanchoredSequences = HashSet<Int>()
    @Volatile private var lastHistoryProgressElapsedMs = 0L

    private data class MissingHistoryEdge(val sequence: Int, val timestampMs: Long)

    @Volatile private var missingHistoryEdge: MissingHistoryEdge? = null
    // Survives transport resets; a timeout-free interval expires the failure streak.
    private var lastGattTimeoutElapsedMs: Long? = null
    private var gattTimeoutRetryFloorMs = 0L
    private val createdAtMs = System.currentTimeMillis()
    @Volatile private var sessionStartEpochMs = 0L
    @Volatile private var loggedSessionTimelineDriftMs = 0L
    @Volatile private var currentSequenceNumber = -1
    @Volatile private var currentSequenceObservedAtMs = 0L
    @Volatile private var launcherState = -1
    @Volatile private var lastAuthChallenge: ByteArray? = null
    @Volatile private var serialFromDevice: String? = null
    @Volatile private var rawSerialFromDevice: String? = null
    @Volatile private var onboardingDeviceSn: String? = null

    // CorrectCode chain state; all of it lives on the handler thread once armed.
    @Volatile private var correctCodeChainActive = false
    @Volatile private var correctCodeChunks: List<ByteArray>? = null
    private var correctCodeNextChunk = 0
    private var correctCodeStartRunnable: Runnable? = null
    private var correctCodeTimeoutRunnable: Runnable? = null
    private var correctCodePendingChunk: ByteArray? = null
    private var correctCodePendingDispatched = false
    private var correctCodeFinalWrite: GattOp.Write? = null
    private var correctCodeFinalAckReceived = false
    private var correctCodeRecheckRunnable: Runnable? = null
    private var stopObservingCorrectCode: (() -> Unit)? = null
    private var correctCodeReadyAtMs = 0L
    @Volatile private var awaitingCorrectCodeReadback = false
    @Volatile private var lastSensorInfoMarker: Int? = null
    @Volatile private var batteryPercent = -1
    @Volatile private var vendorManufacturer = ""
    @Volatile private var vendorHardwareRevision = ""
    private val timedOutTelemetry = mutableSetOf<UUID>()
    private var correctCodeRepairChain = false
    private val repairState = ICanHealthRepairState()
    private var repairExhaustedLogged = false
    private var correctCodeFactorySerial: String? = null
    private var correctCodeChallenge: ByteArray? = null
    private var gattWriteInFlight: GattOp.Write? = null
    @Volatile private var configuredAuthUserId: String? = null
    @Volatile private var recoveredAuthUserId: String? = null
    @Volatile private var authRetryCount = 0
    @Volatile private var lastHandledLiveSequence = -1
    @Volatile private var lastHandledLiveTimestampMs = 0L
    // History coverage and retry decisions are owned by the transport monitor.
    private val missingHistory = java.util.TreeMap<Int, Long>()
    private data class HistorySlotRetry(val failures: Int, val atMs: Long)
    private val historySlotRetries = mutableMapOf<Int, HistorySlotRetry>()
    private val unanchoredDeferredSlots = HashSet<Int>()
    private var coveredHistoryMinutes: MutableSet<Long> = HashSet()
    private var coveredHistorySequences: Set<Int> = emptySet()
    private var firstLiveHistoryMinutes: MutableSet<Long>? = HashSet()
    private class HistoryAttempt(
        val start: Int,
        val through: Int,
        val initial: Boolean,
        val repair: Boolean,
        val missing: MutableSet<Int>,
        val completedAtMs: Long,
        val terminal: Boolean,
        val cooldownMs: Long?,
        val unanchored: Set<Int> = emptySet(),
    ) {
        var storedCount = 0
    }
    private var historyAttemptAwaitingStorage: HistoryAttempt? = null
    private var historyRequestedMissing = emptySet<Int>()
    private class HistoryCoverageQuery(
        val owner: BluetoothGatt,
        val sensorId: String,
        val interval: Int,
        val sequence: Int,
        val anchorSequence: Int,
        val anchorTimeMs: Long,
        val alternatePhaseOffsetMs: Long,
        val startMs: Long,
        val endMs: Long,
        val edge: MissingHistoryEdge?,
        val skewedEdgeTimestampMs: Long,
        val earlyRowsWindow: LongRange?,
        val capped: Boolean,
        val initialPullCandidate: Boolean,
    )

    @Volatile private var historyCoverageQuery: HistoryCoverageQuery? = null
    private var initialHistoryPullPending = false
    private var legacySkewedEdgeTimestampMs = 0L
    @Volatile private var historyCoverageChecked = false
    @Volatile private var storedHistoryTailSequence = -1
    // Only explicit refusal/unsupported and transport failures gate the entire history lane.
    @Volatile private var historyRetryAtMs = 0L
    @Volatile private var historyRepairTransfer = false
    @Volatile private var historyTimedOutThisConnection = false
    @Volatile private var historyStartedAtMs = 0L
    @Volatile private var historyRequestedThroughSequence = -1
    @Volatile private var historyDecodedRecordCount = 0
    private var historyPayloadCount = 0
    private var historyUndecodedPayloadCount = 0
    @Volatile private var historyTzRepairLoadedSensorId: String? = null
    @Volatile private var historyTzRepairPending = false
    @Volatile private var persistedHistoryTailTimestampMs = 0L
    @Volatile private var persistedCoveredSequence = -1
    @Volatile private var persistedCoveredTimestampMs = 0L
    @Volatile private var persistedCoveredEdgeLoaded = false
    @Volatile private var persistedCoveredEdgeSensorId: String? = null
    @Volatile private var forceSessionMetadataRefresh = false
    @Volatile private var pendingStartTimeEpochMs = 0L
    @Volatile private var startCommandIssuedThisConnection = false
    @Volatile private var scheduledReconnectAtMs = 0L
    @Volatile private var scheduledReconnectToken = 0L
    private var acceptedConnectionPriority: Int? = null
    private var priorityTransitionTarget: Int? = null
    private var balancedPriorityRetry: Runnable? = null
    @Volatile private var connectionCount = 0
    private var disconnectionCount = 0
    private var authChallengeCount = 0
    private var watchdogReconnectCount = 0
    private var gattTimeoutCount = 0
    @Volatile private var latestCurrentRaw = Float.NaN
    @Volatile private var latestTemperatureC = Float.NaN
    @Volatile private var lastCeCalibrationCount = 0
    private val calibrationPending = ICanHealthCalibrationPending()
    private var calibrationWrite: GattOp.Write? = null
    private var calibrationWriteId = -1L
    private var calibrationAckTimeout: Runnable? = null
    @Volatile private var viewModeValue = 0
    @Volatile private var viewModeInitialized = false
    // Live packets and recovered history write the pair from different threads. Leaf lock.
    private val currentReadingLock = Any()
    @Volatile private var latestDriverGlucoseMgdl = Float.NaN
    @Volatile private var latestDriverReadingTimestampMs = 0L
    @Volatile private var mirrorHistoryMergeScheduled = false
    @Volatile override var vendorModelName: String = ""
        private set
    @Volatile override var vendorFirmwareVersion: String = ""
        private set
    @Volatile private var vendorSoftwareVersion: String = ""
    private val historyImport = ICanHealthHistoryImport()
    @Volatile private var historyPersistRetryAtMs = 0L
    // A rebuild clears the native stream and writes it again; no reading may be written in between.
    private val nativeStreamLock = ReentrantLock()
    private data class LiveNativeReading(val sensorId: String, val timestampMs: Long, val glucoseMgdl: Float)

    @Volatile private var lastLiveNativeReading: LiveNativeReading? = null
    @Volatile private var nativeRebuildFailures = 0
    @Volatile private var nativeRebuildRetryAtMs = 0L
    private data class RecentGlucose(val sequenceNumber: Int, val mgDl: Float)

    private val recentLiveGlucose = ArrayDeque<RecentGlucose>(RECENT_GLUCOSE_WINDOW_SIZE)
    private val rejectedOnboardingAddresses = CopyOnWriteArraySet<String>()

    private data class PendingAddressRebind(
        val previousAddress: String,
        val previousDevice: BluetoothDevice?,
        val candidateAddress: String,
        val savedIds: List<String>,
    )

    // Never replace the saved identity with a device selected only by its advertisement.
    @Volatile private var pendingAddressRebind: PendingAddressRebind? = null
    private val rebindCandidateRetryAtMs = ConcurrentHashMap<String, Long>()
    private val rebindTimeoutRunnable = Runnable {
        synchronized(this) {
            rejectUnverifiedBindingCandidate("candidate identity deadline expired")
        }
    }
    // The address the onboarding scan picked by name or advert, as opposed to one the user or the
    // registry supplied. Only a guess like that may be dropped for not being a CGM.
    @Volatile private var onboardingScanPickedAddress: String? = null
    @Volatile private var expectedSerialAfterRepair: String? = null
    @Volatile private var consecutiveSilentConnectTimeouts = 0
    private val nonCgmCandidateStrikes = ConcurrentHashMap<String, Int>()
    private val unreachableCandidates = ICanHealthUnreachableCandidates()
    // The GATT whose current attempt reached STATE_CONNECTED. Tied to the instance, because a
    // dropped candidate is closed without a disconnect callback and must not vouch for the next.
    @Volatile private var connectedGatt: BluetoothGatt? = null

    // The native current sensor can remain on another sensor after this one has verified its DIS identity.
    private var provisionalSensorIdForAdoption: String? =
        serial.takeIf { ICanHealthConstants.isProvisionalSensorId(it) }

    private enum class UiStatusKind {
        NONE,
        CONNECTED,
        DISCONNECTED,
        PREPARING,
        AUTHENTICATING,
        AUTHENTICATED,
        CONFIGURING,
        STREAMING,
        STREAMING_UNAUTHENTICATED,
        WAITING_FOR_NEXT_READING,
        SYNCING,
        NO_DATA_TIMEOUT,
        INVALID_GLUCOSE,
        CUSTOM,
    }

    @Volatile
    private var uiStatusKind = UiStatusKind.NONE

    init {
        loadPersistedCoveredEdge(force = true)
    }

    private val noDataWatchdog: Runnable = transportTask {
        val gatt = mBluetoothGatt ?: return@transportTask
        if (noDataDeadlineElapsedMs <= 0L || !expectsLiveGlucose()) return@transportTask
        val deadline = currentNoDataDeadline()
        val remainingMs = deadline - SystemClock.elapsedRealtime()
        if (remainingMs > 0L) {
            handler.postDelayed(noDataWatchdog, remainingMs)
        } else if (gatt === mBluetoothGatt) {
            if (deadline != currentNoDataDeadline()) {
                scheduleNoDataWatchdogIfNeeded()
                return@transportTask
            }
            watchdogReconnectCount++
            Log.w(TAG, "No advancing live glucose for ${NO_DATA_WATCHDOG_MS / 1000}s; triggering reconnect " +
                "(watchdogReconnects=$watchdogReconnectCount links=$connectionCount)")
            setUiStatus(UiStatusKind.NO_DATA_TIMEOUT)
            runCatching { gatt.disconnect() }
                .onFailure { Log.stack(TAG, "noDataWatchdog(disconnect)", it) }
        }
    }

    private val setupPriorityTimeout = Runnable {
        synchronized(this) {
            if (!historyBackfillRequested && acceptedConnectionPriority == BluetoothGatt.CONNECTION_PRIORITY_HIGH) {
                requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, "setup priority time limit")
            }
        }
    }

    private val nativeRebuildRunnable = Runnable {
        if (!stop && !uiPaused) {
            historyImport.withSensor { runNativeRebuild() }
        }
    }

    private val foregroundNotificationRefreshRunnable = Runnable {
        try {
            val mainSensor = SensorIdentity.resolveLiveMainSensor(SerialNumber)
            if (SensorIdentity.matches(SerialNumber, mainSensor)) {
                Notify.showoldglucose()
            }
        } catch (t: Throwable) {
            Log.stack(TAG, "foregroundNotificationRefreshRunnable", t)
        }
    }

    private val mirrorHistoryMergeRunnable = Runnable {
        mirrorHistoryMergeScheduled = false
        if (hasLocalPersistedRecord()) {
            return@Runnable
        }
        val nativeSensorPtr = resolveNativeSensorPtr(SerialNumber)
        if (nativeSensorPtr == 0L) {
            return@Runnable
        }
        Log.i(TAG, "Requesting mirror history merge for iCan follower shell $SerialNumber")
        HistorySyncAccess.mergeFullSyncForSensor(SerialNumber)
        UiRefreshBus.requestDataRefresh()
    }

    // Optional original-history telemetry. Never share glucose-import state with this lane.
    private var temperatureProbeActive = false
    private var temperatureProbeNextAt = 0L
    private var temperatureProbeStart = -1
    private var temperatureProbeAnchorSequence = -1
    private var temperatureProbeAnchorTime = 0L
    // Do not grab RACP inline with glucose catch-up. Start only shortly after a
    // fresh accepted live sample, with a quiet window before the next expected sample.
    private val temperatureProbeStartRunnable = transportTask { maybeRequestTemperatureHistory() }
    private val temperatureProbeTimeout = transportTask {
        if (temperatureProbeActive) {
            // RACP has no transaction ID: do not start a glucose transfer on a link
            // that could still deliver the original-history completion.
            historyTimedOutThisConnection = true
            finishTemperatureProbe("timeout")
        }
    }

    private fun finishTemperatureProbe(reason: String) {
        handler.removeCallbacks(temperatureProbeStartRunnable)
        if (!temperatureProbeActive) return
        temperatureProbeActive = false
        handler.removeCallbacks(temperatureProbeTimeout)
        Log.i(TAG, "iCan original-history temperature: $reason")
        if (!historyTimedOutThisConnection && shouldRequestAuthenticatedHistoryBackfill &&
            reason.startsWith("completed")) {
            handler.post(historyRetryRunnable)
        }
    }

    private fun maybeRequestTemperatureHistory() {
        val racp = charRacp ?: return
        val now = SystemClock.elapsedRealtime()
        if (!isAuthenticated || phase != Phase.STREAMING || uiPaused || stop ||
            !modernHistoryAvailable || shouldRequestAuthenticatedHistoryBackfill ||
            historyBackfillRequested || historyTimedOutThisConnection || temperatureProbeActive ||
            historyCoverageQuery != null || historyAttemptAwaitingStorage != null ||
            historyImport.hasUnsaved() || gattOpActive || gattQueue.isNotEmpty() ||
            missingHistoryEdge != null || missingHistory.isNotEmpty() ||
            now < temperatureProbeNextAt || lastLiveGlucoseElapsedMs <= 0L ||
            now - lastLiveGlucoseElapsedMs !in 10_000L..20_000L ||
            readingIntervalMs() - (now - lastLiveGlucoseElapsedMs) < 15_000L ||
            lastHandledLiveSequence < readingIntervalMinutes() ||
            lastHandledLiveTimestampMs <= 0L || launcherState != ICanHealthConstants.LAUNCHER_STATE_RUNNING
        ) return
        temperatureProbeAnchorSequence = lastHandledLiveSequence
        temperatureProbeAnchorTime = lastHandledLiveTimestampMs
        val interval = readingIntervalMinutes()
        temperatureProbeStart = (temperatureProbeAnchorSequence - (30 / interval) * interval)
            .coerceAtLeast(interval)
        temperatureProbeNextAt = now + 15L * 60L * 1000L
        temperatureProbeActive = true
        handler.postDelayed(temperatureProbeTimeout, 8_000L)
        enqueueOp(GattOp.Write(racp.uuid, ICanHealthConstants.buildRacpReportFromOriginal(temperatureProbeStart)))
        Log.i(TAG, "Requesting original-history temperature seq=$temperatureProbeStart")
        drainGattQueue()
    }

    private fun storeOriginalTemperature(records: List<ICanHealthSnHistoryRecord>) {
        val id = SerialNumber
        val ctx = Applic.app ?: return
        val now = System.currentTimeMillis()
        val samples = records.mapNotNull { record ->
            val t = record.temperatureC ?: return@mapNotNull null
            if (record.sequenceNumber !in temperatureProbeStart..temperatureProbeAnchorSequence ||
                !t.isFinite() || t <= 0f || t >= 80f) return@mapNotNull null
            val ts = temperatureProbeAnchorTime +
                (record.sequenceNumber - temperatureProbeAnchorSequence).toLong() * SEQUENCE_UNIT_MS
            if (ts !in 1L..now) return@mapNotNull null
            ICanTemperatureStore.Sample(ts, t)
        }
        if (samples.isEmpty()) return
        Log.i(TAG, "iCan original-history temperature samples=${samples.size} latest=${samples.last().temperatureC}")
        historyWorker.post { ICanTemperatureStore.append(ctx, id, samples) }
    }

    private val historyRetryRunnable = Runnable { requestHistoryBackfill() }

    private val historyTimeoutRunnable: Runnable = Runnable {
        synchronized(this) {
            if (!historyBackfillRequested) return@synchronized
            val now = SystemClock.elapsedRealtime()
            val deadline = minOf(
                maxOf(historyStartedAtMs, lastHistoryProgressElapsedMs) + HISTORY_IDLE_TIMEOUT_MS,
                historyStartedAtMs + HISTORY_MAX_DURATION_MS,
            )
            if (now < deadline) {
                handler.postDelayed(historyTimeoutRunnable, deadline - now)
            } else {
                // RACP indications have no transaction identifier. A late completion must
                // not acknowledge a different request on this GATT.
                historyTimedOutThisConnection = true
                Log.w(TAG, "RACP timed out; history will resume on the next GATT while live streaming continues")
                finishHistoryTransfer("indication timeout", HISTORY_TRANSPORT_COOLDOWN_MS, importRecords = false)
                restoreStreamingPriority("history indication timeout")
            }
        }
    }

    private val historyPersistRetryRunnable = Runnable {
        if (!stop) {
            persistUnsavedHistory()
            requestHistoryBackfill()
        }
    }

    // Transport callbacks, queue dispatch and transport timers share the manager monitor.
    private fun transportTask(action: () -> Unit) = Runnable {
        synchronized(this) { action() }
    }

    private val sensorInfoFallbackRunnable = transportTask {
        if (!postAuthSetupStarted) {
            Log.w(TAG, "Sensor info response timeout — continuing with post-auth setup")
            startPostAuthSetup("sensor-info-timeout")
        }
    }

    private val mtuRequestTimeoutRunnable = transportTask {
        val gatt = mBluetoothGatt ?: return@transportTask
        if (!awaitingMtuNegotiation || phase != Phase.DISCOVERING_SERVICES) {
            return@transportTask
        }
        awaitingMtuNegotiation = false
        Log.w(TAG, "MTU request timed out — continuing with service discovery at mtu=$negotiatedMtu")
        beginServiceDiscovery(gatt, "mtu-timeout")
    }

    private var gattOpTimeoutRunnable: Runnable? = null

    @Synchronized
    private fun handleGattOperationTimeout(owner: BluetoothGatt, operation: GattOp) {
        if (owner !== mBluetoothGatt || operation !== gattOpInFlight || !gattOpActive) return
        if (rejectUnverifiedBindingCandidate("GATT operation timed out before identity verification")) return
        if (operation is GattOp.Read && operation.optionalTelemetry) {
            timedOutTelemetry.add(operation.charUuid)
            Log.w(TAG, "Skipping optional telemetry ${shortUuid(operation.charUuid)} on this sensor after a timeout")
        }
        gattTimeoutCount++
        Log.w(TAG, "GATT op timeout — retiring transport before reconnect " +
            "(operation=${operation.javaClass.simpleName} gattTimeouts=$gattTimeoutCount links=$connectionCount)")
        val basePlan = computeReconnectPlan(System.currentTimeMillis())
        val retryFloorMs = if (stop || uiPaused) 0L else nextGattTimeoutRetryFloorMs()
        val reconnectPlan = basePlan.copy(delayMs = maxOf(basePlan.delayMs, retryFloorMs))
        if (reconnectPlan.refreshSessionMetadata) {
            forceSessionMetadataRefresh = true
            shouldRequestAuthenticatedHistoryBackfill = true
        }
        interruptHistoryTransfer("GATT operation timeout")
        // Android supplies no operation token in read/write/descriptor callbacks. Once
        // a completion is missing, reusing this GATT's slot would let its late callback
        // complete a newer operation on the same characteristic. Detach it first, so
        // late callbacks fail the current-GATT guard, then discard all queued work.
        closeGattTransport()
        connectedGatt = null
        hasAuthenticatedReconnectHint = false
        lastConnectionStartedAtMs = 0L
        resetConnectionAttemptState()
        clearGattTransportState()
        setUiStatus(when {
            uiPaused -> UiStatusKind.NONE
            reconnectPlan.exactAlarm -> UiStatusKind.WAITING_FOR_NEXT_READING
            else -> UiStatusKind.DISCONNECTED
        })
        if (!stop && !uiPaused) scheduleReconnect(reconnectPlan)
        UiRefreshBus.requestStatusRefresh()
    }

    private fun nextGattTimeoutRetryFloorMs(): Long {
        val now = SystemClock.elapsedRealtime()
        val previous = lastGattTimeoutElapsedMs
        gattTimeoutRetryFloorMs = when {
            previous == null || now - previous >= GATT_TIMEOUT_STREAK_RESET_MS -> 0L
            gattTimeoutRetryFloorMs == 0L -> GATT_TIMEOUT_RETRY_BASE_MS
            else -> (gattTimeoutRetryFloorMs * 2).coerceAtMost(GATT_TIMEOUT_RETRY_MAX_MS)
        }
        lastGattTimeoutElapsedMs = now
        return gattTimeoutRetryFloorMs
    }

    private data class ReconnectPlan(
        val delayMs: Long,
        val exactAlarm: Boolean,
        val reason: String,
        val refreshSessionMetadata: Boolean = false,
    )

    private var scheduledReconnectRunnable: Runnable? = null
    private val postMeasurementDisconnectRunnable = transportTask {
        if (stop || isAuthenticated) {
            return@transportTask
        }
        try {
            Log.d(TAG, "Disconnecting after unauthenticated live packet to shorten wake window")
            mBluetoothGatt?.disconnect()
        } catch (_: Throwable) {
        }
    }

    init {
        viewModeValue = normalizeViewMode(resolvePersistedViewMode())
        viewModeInitialized = true
        applyViewModeToNative()
    }

    private fun resolvedProfile(): ICanHealthProfile =
        ICanHealthProfileResolver.resolve(
            modelName = vendorModelName,
            rawSerial = rawSerialFromDevice ?: serialFromDevice,
            softwareVersion = vendorSoftwareVersion,
        )

    private fun readingIntervalMinutes(): Int = resolvedProfile().readingIntervalMinutes

    private fun readingIntervalMs(): Long = readingIntervalMinutes() * SEQUENCE_UNIT_MS

    private fun warmupMinutes(): Int = resolvedProfile().warmupMinutes

    private fun resolvePersistedViewMode(): Int {
        return 0
    }

    private fun normalizeViewMode(value: Int): Int {
        return if (supportsRawDisplayModes()) value.coerceIn(0, 3) else 0
    }

    override fun supportsRawDisplayModes(): Boolean = false

    private fun connectedStatus(): String {
        return runCatching { Applic.app.getString(tk.glucodata.R.string.status_connected) }
            .getOrDefault("Connected")
    }

    private fun hasLocalPersistedRecord(): Boolean =
        ICanHealthRegistry.findRecord(Applic.app, SerialNumber) != null

    private fun disconnectedStatus(): String {
        return runCatching { Applic.app.getString(tk.glucodata.R.string.status_disconnected) }
            .getOrDefault("Disconnected")
    }

    private fun connectingStatus(): String {
        return runCatching { Applic.app.getString(tk.glucodata.R.string.connecting) }
            .getOrDefault("Connecting...")
    }

    override fun getPassiveConnectionStatus(): String {
        if (uiPaused || stop) {
            return disconnectedStatus()
        }
        val gatt = mBluetoothGatt
        return when {
            phase == Phase.STREAMING && gatt != null && (connectedGatt == null || connectedGatt === gatt) ->
                connectedStatus()
            phase == Phase.IDLE && gatt == null -> disconnectedStatus()
            else -> connectingStatus()
        }
    }

    override fun canConnectWithoutDataptr(): Boolean = true

    // No dataptr is kept (ensureNativeDataptr frees it), so the base lookup would find no record
    // and Health Connect would never see an iCan reading.
    override fun nativeSensorPtr(): Long = resolveNativeSensorPtr(SerialNumber)

    override fun shouldShowSearchingStatusWhenIdle(): Boolean = true

    private fun syncingStatus(): String {
        return runCatching { Applic.app.getString(tk.glucodata.R.string.syncing) }
            .getOrDefault("Syncing...")
    }

    private fun waitingForDataStatus(): String {
        return runCatching { Applic.app.getString(tk.glucodata.R.string.status_waiting_for_data) }
            .getOrDefault("Connected, waiting for data...")
    }

    private fun invalidGlucoseStatus(): String {
        return runCatching { Applic.app.getString(tk.glucodata.R.string.status_invalid_glucose_from_sensor) }
            .getOrDefault("Invalid glucose from sensor")
    }

    private fun isPassiveUiStatus(kind: UiStatusKind): Boolean {
        return when (kind) {
            UiStatusKind.NONE,
            UiStatusKind.CONNECTED,
            UiStatusKind.DISCONNECTED,
            UiStatusKind.PREPARING,
            UiStatusKind.AUTHENTICATING,
            UiStatusKind.AUTHENTICATED,
            UiStatusKind.CONFIGURING,
            UiStatusKind.STREAMING,
            UiStatusKind.STREAMING_UNAUTHENTICATED,
            UiStatusKind.WAITING_FOR_NEXT_READING -> true
            UiStatusKind.SYNCING,
            UiStatusKind.NO_DATA_TIMEOUT,
            UiStatusKind.INVALID_GLUCOSE,
            UiStatusKind.CUSTOM -> false
        }
    }

    private fun setUiStatus(kind: UiStatusKind, customStatus: String? = null) {
        uiStatusKind = kind
        constatstatusstr = when (kind) {
            UiStatusKind.NONE -> ""
            UiStatusKind.CONNECTED,
            UiStatusKind.AUTHENTICATED,
            UiStatusKind.STREAMING,
            UiStatusKind.STREAMING_UNAUTHENTICATED -> connectedStatus()
            UiStatusKind.DISCONNECTED -> disconnectedStatus()
            UiStatusKind.PREPARING,
            UiStatusKind.AUTHENTICATING,
            UiStatusKind.CONFIGURING -> connectingStatus()
            UiStatusKind.WAITING_FOR_NEXT_READING,
            UiStatusKind.NO_DATA_TIMEOUT -> waitingForDataStatus()
            UiStatusKind.SYNCING -> syncingStatus()
            UiStatusKind.INVALID_GLUCOSE -> invalidGlucoseStatus()
            UiStatusKind.CUSTOM -> customStatus.orEmpty()
        }
    }

    private fun reportInvalidGlucoseFromSensor(valueMgdl: Float, source: String) {
        Log.w(TAG, "Discarding invalid $source glucose $valueMgdl mg/dL")
        setUiStatus(UiStatusKind.INVALID_GLUCOSE)
        UiRefreshBus.requestStatusRefresh()
        scheduleForegroundNotificationRefresh()
        scheduleNoDataWatchdogIfNeeded()
    }

    private fun refreshHistorySyncProgressStatus() {
        if (!historyBackfillRequested || historyBackfillPhase == HistoryBackfillPhase.NONE) {
            return
        }
        val visibleCount = glucoseHistoryImportedRecordCount + historyImport.incomingCount
        val bucket = visibleCount / HISTORY_SYNC_STATUS_STEP
        if (bucket == lastHistorySyncStatusBucket) {
            return
        }
        lastHistorySyncStatusBucket = bucket
        if (visibleCount > 0) {
            setUiStatus(UiStatusKind.CUSTOM, "${syncingStatus()} $visibleCount")
        } else {
            setUiStatus(UiStatusKind.SYNCING)
        }
        UiRefreshBus.requestStatusRefresh()
    }

    private fun lifecycleSummary(): String {
        if (isSensorExpired()) {
            return runCatching { Applic.app.getString(tk.glucodata.R.string.expired) }
                .getOrDefault("Expired")
        }
        val start = getStartTimeMs()
        val summaryEnd = getExpectedEndMs().takeIf { it > start } ?: getOfficialEndMs()
        if (start <= 0L || summaryEnd <= start) {
            return ""
        }
        val totalDays = ((summaryEnd - start) / (24L * 60L * 60L * 1000L)).coerceAtLeast(1L)
        val usedDays = (((System.currentTimeMillis() - start).coerceAtLeast(0L)) / (24L * 60L * 60L * 1000L)) + 1L
        return "${usedDays.coerceAtLeast(1L)} / $totalDays"
    }

    private fun applyViewModeToNative() {
        if (dataptr != 0L) {
            runCatching { Natives.setViewMode(dataptr, viewModeValue) }
                .onFailure { Log.stack(TAG, "applyViewModeToNative", it) }
        }
    }

    override fun getSensorDetailTelemetry(): String =
        ICanHealthConstants.formatCalibrationMarker(lastSensorInfoMarker)

    override fun getFactoryCalibrationActivated(): Boolean? =
        ICanHealthParser.isFactoryCalibrationInstalled(lastSensorInfoMarker)

    override fun getSensorBatteryPercent(): Int = batteryPercent

    override fun getDetailedBleStatus(): String {
        if (uiPaused) {
            return ""
        }
        val status = constatstatusstr?.trim().orEmpty()
        return if (isPassiveUiStatus(uiStatusKind)) "" else status
    }

    override fun getLifecycleSummary(): String = lifecycleSummary()

    override fun matchesManagedSensorId(sensorId: String?): Boolean {
        val candidate = sensorId?.trim().orEmpty()
        if (candidate.isEmpty()) {
            return false
        }
        if (ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(SerialNumber, candidate)) {
            return true
        }
        listOfNotNull(
            serialFromDevice?.takeIf { it.isNotBlank() },
            rawSerialFromDevice?.takeIf { it.isNotBlank() },
            onboardingDeviceSn?.takeIf { it.isNotBlank() }?.let {
                ICanHealthConstants.deriveInitialSensorId(
                    deviceName = null,
                    address = mActiveDeviceAddress,
                    onboardingDeviceSn = it
                )
            },
            mActiveDeviceAddress?.takeIf { it.isNotBlank() }?.let {
                ICanHealthConstants.deriveInitialSensorId(
                    deviceName = null,
                    address = it,
                    onboardingDeviceSn = null
                )
            }
        ).forEach { knownId ->
            if (knownId.equals(candidate, ignoreCase = true) ||
                ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(knownId, candidate)
            ) {
                return true
            }
        }
        return false
    }

    override fun isUiEnabled(): Boolean = !uiPaused

    private fun clearSoftDisconnectState() {
        cancelScheduledReconnect()
        resetNoDataWatchdog()
        resetHistoryTransferProgress()
        missingHistoryEdge = null
        historyCoverageQuery = null
        handler.removeCallbacks(foregroundNotificationRefreshRunnable)
        handler.removeCallbacks(postMeasurementDisconnectRunnable)
        handler.removeCallbacks(sensorInfoFallbackRunnable)
        handler.removeCallbacks(mtuRequestTimeoutRunnable)
        gattOpTimeoutRunnable?.let { handler.removeCallbacks(it) }
        clearCorrectCodeWait()
        finishTemperatureProbe("paused")
        interruptHistoryTransfer("paused")
        handler.removeCallbacks(historyRetryRunnable)
        handler.removeCallbacks(setupPriorityTimeout)
        cancelBalancedPriorityRetry()
        awaitingMtuNegotiation = false
        serviceDiscoveryStarted = false
        serviceDiscoveryHandled = false
        glucoseHistoryImportedRecordCount = 0
        lastHistorySyncStatusBucket = -1
    }

    @Synchronized
    override fun softDisconnect() {
        uiPaused = true
        clearSoftDisconnectState()
        setUiStatus(UiStatusKind.NONE)
        try {
            mBluetoothGatt?.disconnect()
        } catch (_: Throwable) {
        }
        if (mBluetoothGatt == null) {
            phase = Phase.IDLE
        }
        UiRefreshBus.requestStatusRefresh()
    }

    @Synchronized
    override fun softReconnect() {
        uiPaused = false
        clearSoftDisconnectState()
        resetConnectionAttemptState()
        val hadGatt = mBluetoothGatt != null
        if (hadGatt) {
            runCatching { close() }.onFailure {
                Log.stack(TAG, "softReconnect(close stale gatt)", it)
            }
        }
        if (!hadGatt) {
            connectDevice(0)
        } else {
            handler.postDelayed({
                if (!uiPaused && !stop) {
                    connectDevice(0)
                }
            }, 250L)
        }
        UiRefreshBus.requestStatusRefresh()
    }

    @Synchronized
    override fun rePairBinding() {
        if (stop) return
        uiPaused = false
        clearSoftDisconnectState()
        requireFreshBindingIdentity()
        resetBindingAndRescan()
    }

    /** An empty registry address resumes this gate after an interrupted repair/restart. */
    internal fun requireFreshBindingIdentity() {
        expectedSerialAfterRepair = listOfNotNull(serialFromDevice, SerialNumber)
            .map { ICanHealthConstants.canonicalSensorId(it) }
            .firstOrNull { it.isNotBlank() && !ICanHealthConstants.isProvisionalSensorId(it) }
    }

    private fun isAwaitingBindingIdentity(): Boolean =
        pendingAddressRebind != null || expectedSerialAfterRepair != null

    /** Drop only the stored address and rescan unfiltered; native data and history stay intact. */
    @Synchronized
    private fun resetBindingAndRescan() {
        // A pending automatic rebind owns its own 45 s timer and blocks setDevice(null); retire it
        // first so an old timer cannot restore the address the user just asked to discard.
        pendingAddressRebind = null
        handler.removeCallbacks(rebindTimeoutRunnable)
        close()
        setDevice(null)
        ICanHealthRegistry.clearBindingAddress(Applic.app, SerialNumber)
        searchforDeviceAddress()
        setUiStatus(UiStatusKind.PREPARING)
        UiRefreshBus.requestStatusRefresh()
        handler.post {
            if (stop || uiPaused) return@post
            SensorBluetooth.blueone?.stopScan(false)
            SensorBluetooth.startscan()
        }
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        synchronized(this) {
            uiPaused = true
            clearPendingCalibration()
            clearSoftDisconnectState()
        }
        historyImport.clear()
        historyWorker.removeCallbacks(historyPersistRetryRunnable)
        setPause(true)
        val currentBeforeTerminate = runCatching { Natives.lastsensorname() }.getOrNull()
        val shouldRehomeCurrent = ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(
            SerialNumber,
            currentBeforeTerminate
        )
        val replacementSerial = if (shouldRehomeCurrent) {
            runCatching { SensorBluetooth.resolveReplacementSensorSerial(SerialNumber) }.getOrNull()
        } else {
            null
        }
        val sensorPtr = resolveNativeSensorPtr(SerialNumber)
        runCatching { mBluetoothGatt?.disconnect() }
            .onFailure { Log.stack(TAG, "terminateManagedSensor(disconnect)", it) }
        if (sensorPtr != 0L) {
            runCatching { Natives.finishfromSensorptr(sensorPtr) }
                .onFailure { Log.stack(TAG, "terminateManagedSensor(finishfromSensorptr)", it) }
        }
        dataptr = 0L
        runCatching { close() }
            .onFailure { Log.stack(TAG, "terminateManagedSensor(close)", it) }
        Applic.app?.let { context ->
            runCatching { ICanHealthRegistry.removeSensor(context, SerialNumber) }
                .onFailure { Log.stack(TAG, "terminateManagedSensor(removeSensor)", it) }
        }
        if (shouldRehomeCurrent) {
            val nativeReplacement = SensorIdentity.resolveNativeSensorName(replacementSerial)
            runCatching {
                Natives.setcurrentsensor(
                    nativeReplacement
                        ?: replacementSerial
                        ?: ""
                )
            }.onFailure { Log.stack(TAG, "terminateManagedSensor(setcurrentsensor)", it) }
        }
        provisionalSensorIdForAdoption = null
    }

    override fun removeManagedPersistence(context: Context) {
        ICanHealthRegistry.removeSensor(context, SerialNumber)
    }

    override fun hasNativeSensorBacking(): Boolean {
        if (SerialNumber.isBlank() || ICanHealthConstants.isProvisionalSensorId(SerialNumber)) {
            return false
        }
        if (dataptr != 0L) {
            val existingName = runCatching { Natives.getSensorName(dataptr) }.getOrNull()
            if (!existingName.isNullOrBlank() &&
                ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(SerialNumber, existingName)
            ) {
                return true
            }
        }
        return resolveExistingNativeSensorName(SerialNumber) != null
    }

    override fun getCurrentSnapshot(maxAgeMillis: Long): ICanHealthCurrentSnapshot? {
        val (timestampMs, glucoseMgdl) = synchronized(currentReadingLock) {
            latestDriverReadingTimestampMs to latestDriverGlucoseMgdl
        }
        if (timestampMs <= 0L || !glucoseMgdl.isFinite() || glucoseMgdl <= 0f) {
            return null
        }
        if (kotlin.math.abs(System.currentTimeMillis() - timestampMs) > maxAgeMillis) {
            return null
        }
        val glucoseDisplay = if (Applic.unit == 1) {
            glucoseMgdl / ICanHealthConstants.MMOL_TO_MGDL
        } else {
            glucoseMgdl
        }
        return ICanHealthCurrentSnapshot(
            timeMillis = timestampMs,
            glucoseValue = glucoseDisplay,
            rawValue = Float.NaN,
            rate = Float.NaN,
            sensorGen = SENSOR_GEN,
        )
    }

    override var viewMode: Int
        get() {
            if (!viewModeInitialized) {
                viewModeValue = normalizeViewMode(resolvePersistedViewMode())
                viewModeInitialized = true
            }
            return viewModeValue
        }
        set(value) {
            viewModeValue = normalizeViewMode(value)
            viewModeInitialized = true
            applyViewModeToNative()
        }

    override fun getStartTimeMs(): Long {
        if (sessionStartEpochMs > 0L) return sessionStartEpochMs
        if (sensorstartmsec > 0L) return sensorstartmsec
        if (dataptr != 0L) {
            return runCatching { Natives.getSensorStartmsec(dataptr) }.getOrDefault(0L)
        }
        if (!hasLocalPersistedRecord()) {
            mirrorDerivedStartTimeMs()?.let { return it }
        }
        return 0L
    }

    override fun getOfficialEndMs(): Long {
        val start = getStartTimeMs()
        if (start <= 0L) return 0L
        return start + resolvedProfile().ratedLifetimeMs()
    }

    override fun getExpectedEndMs(): Long {
        val start = getStartTimeMs()
        if (start <= 0L) return 0L
        observedEndedStatusEndMs(start)?.let { return it }
        return start + resolvedProfile().expectedLifetimeMs()
    }

    override fun isSensorExpired(): Boolean {
        val nowMs = System.currentTimeMillis()
        if (ICanHealthConstants.isEndedStatusSequenceCap(launcherState, currentSequenceNumber)) {
            return !hasRecentOperationalData(nowMs)
        }
        return launcherState == ICanHealthConstants.LAUNCHER_STATE_ENDED
    }

    override fun getSensorRemainingHours(): Int {
        if (isSensorExpired()) return 0
        val expectedEnd = getExpectedEndMs()
        if (expectedEnd <= 0L) return -1
        val remainingHours = (expectedEnd - System.currentTimeMillis()) / (60L * 60L * 1000L)
        return if (remainingHours > 0L) remainingHours.toInt() else -1
    }

    override fun getSensorAgeHours(): Int {
        val start = getStartTimeMs()
        if (start <= 0L) return -1
        return ((System.currentTimeMillis() - start).coerceAtLeast(0L) / (60L * 60L * 1000L)).toInt()
    }

    override fun getReadingIntervalMinutes(): Int = readingIntervalMinutes()

    @Synchronized
    override fun calibrateSensor(glucoseMgDl: Int): Boolean {
        if (!supportsSensorCalibration()) {
            Log.w(TAG, "Ignoring iCan calibration: this firmware path is not supported")
            return false
        }
        if (!isAuthenticated) {
            Log.w(TAG, "Ignoring iCan calibration without authenticated session")
            return false
        }
        val challenge = lastAuthChallenge
        val glucoseKey = aesKey
        val sequenceNumber = currentSequenceNumber
        if (challenge == null || glucoseKey == null || sequenceNumber < 0 || charSpecificOps == null) {
            Log.w(
                TAG,
                "Calibration prerequisites missing: challenge=${challenge != null} key=${glucoseKey != null} seq=$sequenceNumber char=${charSpecificOps != null}"
            )
            return false
        }
        if (calibrationPending.hasPending()) {
            Log.w(TAG, "Ignoring calibration: previous request is still outstanding")
            return false
        }
        val packet = ICanHealthParser.buildCalibrationPacket(
            glucoseMgDl = glucoseMgDl,
            sequenceNumber = sequenceNumber,
            authChallenge = challenge,
            glucoseKey = glucoseKey,
        ) ?: return false
        if (latestCurrentRaw.isFinite() && latestCurrentRaw > 0f && latestTemperatureC.isFinite() && latestTemperatureC > 0f) {
            val recentGlucose = recentLiveGlucose.toList()
            val recentHistory = ICanHealthCeCalibration.vendorBgWindow(
                recent = recentGlucose.map { it.sequenceNumber to it.mgDl },
                currentSequence = sequenceNumber,
                intervalMinutes = readingIntervalMinutes(),
            )
            // Vendor contract (RU SDK l0.a): planCalib's first argument is the fingerstick value
            // from SdkCalRecord.getGluValue(), the second is the sensor's glucose from the record;
            // the coefficients come from the per-sensor calFactor persisted by planCalib, or from
            // AlgParameterBean defaults when none is stored yet (caliK=1, caliAdjustNo=-1, ...).
            val sensorBg = recentGlucose.lastOrNull()?.mgDl ?: glucoseMgDl.toFloat()
            val stored = ICanHealthCalibrationStore.load(Applic.app, SerialNumber)
                ?: ICanHealthCeCalibration.vendorDefaults()
            val planned = ICanHealthCeCalibration.planCalib(
                algBg = glucoseMgDl.toFloat(),
                newBg = sensorBg,
                bgList = recentHistory,
                caliK = stored.caliK,
                calik0 = stored.calik0,
                calikM = stored.calikM,
            )
            ICanHealthCalibrationStore.save(Applic.app, SerialNumber, planned)
            val started = ICanHealthCeCalibration.startCalib(
                caliK = planned.caliK,
                caliAdjustBool = planned.caliAdjustBool,
                caliAdjustNo = planned.caliAdjustNo,
                newBg = sensorBg,
                calik0 = planned.calik0,
            )
            val id = calibrationPending.begin(started)
            if (id == null) {
                Log.w(TAG, "Ignoring calibration: previous request is still outstanding")
                return false
            }
            calibrationWriteId = id
            armCalibrationAckTimeout(id, CALIBRATION_WRITE_GUARD_MS)
            Log.i(
                TAG,
                "iCan calibration plan finger=$glucoseMgDl seq=$sequenceNumber sensorBg=$sensorBg " +
                    "raw=$latestCurrentRaw temp=$latestTemperatureC " +
                    "planK=${planned.caliK} planBg=${planned.calibBg} startK=${started.caliK} startBg=${started.calibBg}"
            )
        }
        val write = GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, packet)
        calibrationWrite = write
        enqueueOp(write)
        drainGattQueue()
        return true
    }

    fun setAesKey(key: ByteArray) {
        if (key.size == ICanHealthConstants.AES_BLOCK_SIZE) {
            aesKey = key.copyOf()
            Log.i(TAG, "AES key set (${key.size} bytes)")
        } else {
            Log.e(TAG, "setAesKey: invalid key size ${key.size}")
        }
    }

    private fun applyAesKeyFromASCII(asciiKey: String, explicit: Boolean) {
        ICanHealthCrypto.keyFromASCII(asciiKey)?.let {
            hasExplicitAesKey = explicit
            setAesKey(it)
        }
    }

    fun setAesKeyFromASCII(asciiKey: String) {
        applyAesKeyFromASCII(asciiKey, explicit = false)
    }

    fun setConfiguredAesKeyFromASCII(asciiKey: String, explicit: Boolean) {
        applyAesKeyFromASCII(asciiKey, explicit)
    }

    fun setOnboardingDeviceSn(deviceSnOrCode: String?) {
        val normalized = ICanHealthConstants.normalizeOnboardingDeviceSn(deviceSnOrCode)
            .takeIf { it.isNotBlank() }
        // Always reset the rejected-address set on (re)onboarding, so a transient misread
        // or a retried onboarding attempt is not permanently blacklisted for this SN.
        rejectedOnboardingAddresses.clear()
        unreachableCandidates.clear()
        onboardingDeviceSn = normalized
    }

    fun setConfiguredAuthUserId(userId: String?) {
        configuredAuthUserId = ICanHealthConstants.normalizeConfiguredAuthUserId(userId)
            .takeIf { it.isNotBlank() }
    }

    private fun resolveBundledKeySelector(): String? =
        when {
            !rawSerialFromDevice.isNullOrBlank() -> rawSerialFromDevice
            !serialFromDevice.isNullOrBlank() -> serialFromDevice
            !SerialNumber.isBlank() && !ICanHealthConstants.isProvisionalSensorId(SerialNumber) -> SerialNumber
            else -> null
        }

    private fun bundledKeyContext(
        launcherSerial: String? = resolveBundledKeySelector(),
        softwareVersion: String? = vendorSoftwareVersion,
    ): String {
        val context = ArrayList<String>(2)
        launcherSerial?.takeIf { it.isNotBlank() }?.let { context.add("launcher=$it") }
        softwareVersion?.takeIf { it.isNotBlank() }?.let { context.add("sw=$it") }
        return context.joinToString(separator = ", ")
    }

    private fun applyBundledGlucoseKey(
        launcherSerialOverride: String? = resolveBundledKeySelector(),
        softwareVersionOverride: String? = vendorSoftwareVersion,
    ) {
        if (hasExplicitAesKey) {
            return
        }
        val bundledKey = ICanHealthConstants.resolveBundledGlucoseKey(
            launcherSerialOverride,
            softwareVersionOverride
        )
        applyAesKeyFromASCII(bundledKey, explicit = false)
        Log.i(
            TAG,
            "Using bundled ${if (ICanHealthConstants.usesNewBundledCrypto(launcherSerialOverride, softwareVersionOverride)) "new" else "old"} glucose key" +
                bundledKeyContext(launcherSerialOverride, softwareVersionOverride)
                    .takeIf { it.isNotBlank() }
                    ?.let { " for $it" }
                    .orEmpty()
        )
    }

    fun loadAesKeyFromPrefs(context: Context, sensorIdOverride: String? = null): Boolean {
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val sensorId = sensorIdOverride?.takeIf { it.isNotBlank() } ?: SerialNumber
        val serialKey = prefs.getString("${ICanHealthConstants.PREF_AES_KEY_PREFIX}$sensorId", null)
        if (serialKey != null && serialKey.length == 16) {
            applyAesKeyFromASCII(serialKey, explicit = true)
            Log.i(TAG, "Loaded AES key for $sensorId")
            return true
        }
        val globalKey = prefs.getString(ICanHealthConstants.PREF_AES_KEY_GLOBAL, null)
        if (globalKey != null && globalKey.length == 16) {
            applyAesKeyFromASCII(globalKey, explicit = true)
            Log.i(TAG, "Loaded global AES key for $sensorId")
            return true
        }
        val legacyProvisionalId = mActiveDeviceAddress
            ?.takeIf { sensorId.startsWith(ICanHealthConstants.PROVISIONAL_SENSOR_PREFIX, ignoreCase = true) }
            ?.uppercase()
            ?.replace(":", "")
            ?.let { ICanHealthConstants.LEGACY_PROVISIONAL_SENSOR_PREFIX + it }
        if (legacyProvisionalId != null) {
            val legacyKey = prefs.getString("${ICanHealthConstants.PREF_AES_KEY_PREFIX}$legacyProvisionalId", null)
            if (legacyKey != null && legacyKey.length == 16) {
                applyAesKeyFromASCII(legacyKey, explicit = true)
                prefs.edit()
                    .putString("${ICanHealthConstants.PREF_AES_KEY_PREFIX}$sensorId", legacyKey)
                    .apply()
                Log.i(TAG, "Loaded legacy provisional AES key for $sensorId")
                return true
            }
        }
        applyBundledGlucoseKey()
        return true
    }

    /**
     * Load a previously auto-recovered userId for this sensor from SharedPreferences.
     * Called alongside [loadAesKeyFromPrefs] on connection/identity promotion so that
     * sensors activated under a different Sinocare account don't need the F4 recovery
     * handshake on every reconnect.
     */
    fun loadRecoveredUserIdFromPrefs(context: Context?, sensorIdOverride: String? = null) {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val sensorId = sensorIdOverride?.takeIf { it.isNotBlank() } ?: SerialNumber
        val saved = prefs.getString(
            "${ICanHealthConstants.PREF_RECOVERED_USER_ID_PREFIX}$sensorId", null
        )
        if (!saved.isNullOrBlank()) {
            recoveredAuthUserId = saved
            Log.i(TAG, "Loaded recovered userId for $sensorId: ${maskAuthUserId(saved)}")
        }
    }

    /**
     * Persist a successfully recovered userId so it survives app restarts.
     * Writes under both the current sensor id and the canonical serial (if different).
     */
    private fun persistRecoveredUserId(userId: String) {
        val ctx = Applic.app ?: return
        val prefs = ctx.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        val sensorId = SerialNumber.takeIf { it.isNotBlank() }
        val canonical = serialFromDevice?.takeIf { it.isNotBlank() }
        if (sensorId != null) {
            editor.putString("${ICanHealthConstants.PREF_RECOVERED_USER_ID_PREFIX}$sensorId", userId)
        }
        if (canonical != null && canonical != sensorId) {
            editor.putString("${ICanHealthConstants.PREF_RECOVERED_USER_ID_PREFIX}$canonical", userId)
        }
        editor.apply()
        Log.i(TAG, "Persisted recovered userId for ${sensorId ?: canonical}: ${maskAuthUserId(userId)}")
    }

    private fun maskAuthUserId(userId: String?): String {
        val normalized = ICanHealthConstants.normalizeConfiguredAuthUserId(userId)
        if (normalized.isEmpty()) return "<empty>"
        val suffix = normalized.takeLast(4)
        return "len=${normalized.length}, suffix=$suffix"
    }

    private fun shouldSkipHistoryOverlap(sequenceNumber: Int, sampleTimeMs: Long): Boolean {
        loadPersistedCoveredEdge()
        return ICanHealthHistoryPolicy.shouldSkipHistoryOverlap(
            sequenceNumber = sequenceNumber,
            sampleTimeMs = sampleTimeMs,
            coveredSequence = maxOf(lastHandledLiveSequence, persistedCoveredSequence),
            coveredTimestampMs = maxOf(persistedHistoryTailTimestampMs, persistedCoveredTimestampMs),
            ignoreCoveredSequence = canUseHistoryPastEndedStatusCap(),
        )
    }

    private fun shouldSkipHistoryRecord(sequenceNumber: Int, sampleTimeMs: Long): Boolean {
        if (historyRepairTransfer) return false
        if (sampleTimeMs / SEQUENCE_UNIT_MS in coveredHistoryMinutes) return true
        if (sequenceNumber == lastHandledLiveSequence && sampleTimeMs == lastHandledLiveTimestampMs) return true
        if (missingHistoryEdge?.sequence == sequenceNumber || sequenceNumber in missingHistory) return false
        if (readingIntervalMinutes() >= 3 && sequenceNumber in coveredHistorySequences) return true
        // Live delivery can advance the edge before the requested records arrive.
        if (sequenceNumber in pendingGlucoseHistoryStartSequence..historyRequestedThroughSequence) return false
        if (sequenceNumber >= pendingGlucoseHistoryStartSequence &&
            (initialHistoryPullPending || sequenceNumber >
                maxOf(storedHistoryTailSequence, lastHandledLiveSequence, persistedCoveredSequence))
        ) return false
        return shouldSkipHistoryOverlap(sequenceNumber, sampleTimeMs)
    }

    private fun legacyAuthBypassPrefKeys(sensorId: String = SerialNumber): LinkedHashSet<String> {
        val keys = LinkedHashSet<String>(2)
        sensorId.trim()
            .takeIf { it.isNotEmpty() }
            ?.let { keys.add(ICanHealthConstants.PREF_AUTH_BYPASS_UNTIL_PREFIX + it) }
        mActiveDeviceAddress
            ?.trim()
            ?.uppercase()
            ?.replace(":", "")
            ?.takeIf { it.isNotEmpty() }
            ?.let { keys.add(ICanHealthConstants.PREF_AUTH_BYPASS_UNTIL_PREFIX + it) }
        return keys
    }

    private fun clearLegacyAuthBypassState(context: Context, sensorIdOverride: String? = null) {
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        legacyAuthBypassPrefKeys(sensorIdOverride?.takeIf { it.isNotBlank() } ?: SerialNumber).forEach { editor.remove(it) }
        editor.apply()
    }

    private fun clearLegacyAuthBypassState(sensorIdOverride: String? = null) {
        val context = Applic.app ?: return
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        legacyAuthBypassPrefKeys(sensorIdOverride?.takeIf { it.isNotBlank() } ?: SerialNumber).forEach { editor.remove(it) }
        editor.apply()
    }

    @Synchronized
    override fun setPause(pause: Boolean) {
        super.setPause(pause)
        if (!pause) {
            return
        }
        uiPaused = false
        clearSoftDisconnectState()
        if (phase == Phase.IDLE && mBluetoothGatt == null) {
            setUiStatus(UiStatusKind.NONE)
        }
    }

    @Synchronized
    override fun disconnect() {
        // Ownership release pauses the driver before disconnecting. A
        // paused callback ignores Android's disconnect completion, so waiting
        // for it would leave the old GATT and STREAMING phase behind.
        if (stop) {
            close()
            setUiStatus(UiStatusKind.NONE)
        } else {
            super.disconnect()
        }
    }

    protected override fun connectionAttemptTimeoutMillis(): Long = CONNECTION_ATTEMPT_TIMEOUT_MS

    protected override fun onConnectionAttemptTimeout() {
        consecutiveSilentConnectTimeouts++
        val address = mActiveDeviceAddress
        if (isAwaitingOnboardingIdentity() && !address.isNullOrBlank() &&
            ICanHealthConstants.shouldDropUnreachableOnboardingAddress(consecutiveSilentConnectTimeouts)
        ) {
            Log.w(
                TAG,
                "Bound address $address never answered after $consecutiveSilentConnectTimeouts " +
                    "silent connect timeouts; dropping it and rescanning unfiltered"
            )
            dropUnreachableBoundAddress()
            return
        }
        handler.post { if (!stop && !uiPaused) SensorBluetooth.startscan() }
    }

    /** The bound address never answered at the radio level. Drop it without blacklisting so the
     *  unfiltered scan can rediscover the sensor once it advertises again. */
    private fun dropUnreachableBoundAddress() {
        close()
        setDevice(null)
        searchforDeviceAddress()
        setUiStatus(UiStatusKind.PREPARING)
        UiRefreshBus.requestStatusRefresh()
        // The scan that is already running was built while an address was bound, so it still
        // carries the 0x181F filter and scanStarter() would skip the restart. Stop it first so
        // the next start rebuilds the filters from the now-empty address (unfiltered).
        handler.post {
            if (stop || uiPaused) return@post
            SensorBluetooth.blueone?.stopScan(false)
            SensorBluetooth.startscan()
        }
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop || uiPaused) {
            return false
        }
        if (mBluetoothGatt != null) {
            if (phase == Phase.IDLE) {
                Log.d(TAG, "Closing stale GATT before reconnect for $SerialNumber")
                runCatching { close() }
                    .onFailure { Log.stack(TAG, "connectDevice(close stale gatt)", it) }
            } else {
                Log.d(TAG, "Skipping duplicate connect for $SerialNumber; GATT already active")
                return true
            }
        }
        if (phase != Phase.IDLE) {
            Log.d(TAG, "Skipping duplicate connect for $SerialNumber; phase=$phase")
            return true
        }
        hydrateBluetoothDeviceFromAddress()
        retryNativeRebuildIfDue()
        return super.connectDevice(delayMillis)
    }

    @SuppressLint("MissingPermission")
    private fun hydrateBluetoothDeviceFromAddress(): Boolean {
        if (mActiveBluetoothDevice != null) {
            return true
        }
        val address = mActiveDeviceAddress
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            Log.w(TAG, "Cannot hydrate BluetoothDevice for $SerialNumber; invalid address=$address")
            return false
        }
        val adapter = runCatching {
            (Applic.app?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: BluetoothAdapter.getDefaultAdapter()
        }.getOrNull()
        if (adapter == null) {
            Log.w(TAG, "Cannot hydrate BluetoothDevice for $SerialNumber; BluetoothAdapter unavailable")
            return false
        }
        return runCatching {
            mActiveBluetoothDevice = adapter.getRemoteDevice(address)
            Log.d(TAG, "Hydrated BluetoothDevice from saved address for $SerialNumber")
            true
        }.getOrElse {
            Log.stack(TAG, "hydrateBluetoothDeviceFromAddress", it)
            false
        }
    }

    @Synchronized
    override fun resetdataptr(): Long {
        val previousDataptr = dataptr
        if (previousDataptr != 0L) {
            dataptr = 0L
            runCatching { Natives.freedataptr(previousDataptr) }
                .onFailure { Log.stack(TAG, "resetdataptr(freedataptr)", it) }
        }
        close()
        dataptr = 0L
        return 0L
    }

    @Synchronized
    override fun close() {
        connectedGatt = null
        hasAuthenticatedReconnectHint = false
        resetConnectionAttemptState()
        clearGattTransportState()
        super.close()
    }

    @Synchronized
    override fun onBluetoothAdapterUnavailable() {
        resetConnectionAttemptState()
        clearGattTransportState()
        mActiveBluetoothDevice = null
        setUiStatus(
            UiStatusKind.CUSTOM,
            Applic.getContext().getString(tk.glucodata.R.string.status_bluetooth_off),
        )
        UiRefreshBus.requestStatusRefresh()
    }

    // Unpaired regional i3/i6 discovery cannot rely on 0x181F being present in
    // every delivered advertisement, so use the existing unfiltered scan path.
    override fun getService(): UUID? =
        if (mActiveDeviceAddress.isNullOrBlank()) null else ICanHealthConstants.CGM_SERVICE

    override fun mygetDeviceName(): String =
        serialFromDevice?.takeIf { it.isNotBlank() } ?: super.mygetDeviceName()

    @Synchronized
    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        val trimmedName = deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val candidateAddress = address?.trim()?.uppercase(Locale.US)
        if (candidateAddress != null && isRejectedCandidateAddress(candidateAddress)) {
            return false
        }
        val knownAddress = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        if (knownAddress != null) {
            if (address != null && address.equals(knownAddress, ignoreCase = true)) {
                return true
            }
            if (isAwaitingBindingIdentity() || phase != Phase.IDLE || hasLocallyConnectedGatt()) return false
            val savedIds = (listOf(SerialNumber, serialFromDevice, rawSerialFromDevice) + listOfNotNull(onboardingDeviceSn))
                .map { ICanHealthConstants.canonicalSensorId(it) }
                .filter { it.isNotEmpty() && !ICanHealthConstants.isProvisionalSensorId(it) }
            if (savedIds.isEmpty()) return false
            val lastActivityMs = maxOf(lastGlucoseReceiptRealtimeMs, createdAtMs)
            val nowMs = System.currentTimeMillis()
            val rebind = ICanHealthConstants.shouldRebindStaleAddress(
                knownAddress = knownAddress,
                candidateAddress = address,
                advertisedName = trimmedName,
                sensorIds = savedIds,
                lastActivityMs = lastActivityMs,
                nowMs = nowMs,
            ) || ICanHealthConstants.shouldRebindStaleFamilyAddress(
                knownAddress = knownAddress,
                candidateAddress = address,
                advertisedName = trimmedName,
                savedIds = savedIds,
                lastActivityMs = lastActivityMs,
                nowMs = nowMs,
            )
            if (rebind) {
                // IDLE can still own a waiting autoConnect or a queued connection runnable.
                // Retire it under the same monitor before selecting the recovery candidate.
                close()
                searchforDeviceAddress() // Reset scan ownership so SensorBluetooth connects the new device.
                setDeviceAddress(knownAddress)
                pendingAddressRebind = PendingAddressRebind(
                    previousAddress = knownAddress,
                    previousDevice = mActiveBluetoothDevice,
                    candidateAddress = candidateAddress ?: return false,
                    savedIds = savedIds,
                )
                handler.postDelayed(rebindTimeoutRunnable, REBIND_CANDIDATE_TIMEOUT_MS)
                Log.w(TAG, "Rebinding $SerialNumber from stale address $knownAddress to $address (advertised '$trimmedName')")
            }
            return rebind
        }
        if (ICanHealthConstants.advertisedNameConflictsWithOnboarding(onboardingDeviceSn, trimmedName)) {
            Log.w(
                TAG,
                "Skipping candidate address=${candidateAddress ?: "unknown"}: advertised serial in " +
                    "'$trimmedName' does not match onboarding " +
                    ICanHealthConstants.onboardingIdentityPrefix(onboardingDeviceSn)
            )
            return false
        }
        return notePickedByOnboardingScan(
            candidateAddress,
            matchesUnaddressedName(trimmedName),
        )
    }

    private fun isRejectedCandidateAddress(address: String): Boolean =
        address in rejectedOnboardingAddresses ||
            unreachableCandidates.isSetAside(address, SystemClock.elapsedRealtime()) ||
            SystemClock.elapsedRealtime() < (rebindCandidateRetryAtMs[address] ?: 0L)

    @Synchronized
    override fun setDevice(device: BluetoothDevice?) {
        val pending = pendingAddressRebind
        if (pending != null && !pending.candidateAddress.equals(device?.address, ignoreCase = true)) {
            return
        }
        if (expectedSerialAfterRepair != null && device != null) {
            // Use the candidate only as an in-memory connection target until DIS verifies it.
            if (!mActiveDeviceAddress.isNullOrBlank() &&
                !mActiveDeviceAddress.equals(device.address, ignoreCase = true)) return
            mActiveBluetoothDevice = device
            mActiveDeviceAddress = device.address
            handler.removeCallbacks(rebindTimeoutRunnable)
            handler.postDelayed(rebindTimeoutRunnable, REBIND_CANDIDATE_TIMEOUT_MS)
            return
        }
        super.setDevice(device)
    }

    private fun matchesUnaddressedName(trimmedName: String): Boolean {
        val expectedDisplayName = mygetDeviceName().trim().takeIf { it.isNotEmpty() }
        if (expectedDisplayName != null && trimmedName.equals(expectedDisplayName, ignoreCase = true)) {
            return true
        }
        val advertisedCanonical = ICanHealthConstants.canonicalSensorId(trimmedName)
        if (advertisedCanonical.equals(SerialNumber, ignoreCase = true)) {
            return true
        }
        if (serialFromDevice != null && advertisedCanonical.equals(serialFromDevice, ignoreCase = true)) {
            return true
        }
        // Advertisements can omit CGM while listing other services. Reject non-CGM
        // candidates only from the discovered GATT table, using the existing strike gate.
        return ICanHealthConstants.isICanHealthDevice(trimmedName)
    }

    private fun notePickedByOnboardingScan(address: String?, matched: Boolean): Boolean {
        if (matched && address != null) {
            onboardingScanPickedAddress = address
        }
        return matched
    }

    override fun matchScanResult(result: ScanResult): Boolean {
        val address = result.device?.address?.trim()?.uppercase(Locale.US)
        if (address != null && isRejectedCandidateAddress(address)) {
            return false
        }
        val knownAddress = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        if (knownAddress != null) {
            return address != null && address.equals(knownAddress, ignoreCase = true)
        }
        // Onboarding guard: skip a candidate whose advertised name carries another sensor's
        // serial, so we do not connect to a nearby iCan first and only reject it afterwards.
        // A name without a serial stays eligible: name matching is deliberately broad for
        // unknown rebrands, and the post-connection identity gate remains the safeguard.
        val advertisedName = result.scanRecord?.deviceName?.trim()?.takeIf { it.isNotEmpty() }
            ?: result.device?.name?.trim()
        if (ICanHealthConstants.advertisedNameConflictsWithOnboarding(onboardingDeviceSn, advertisedName)) {
            Log.w(
                TAG,
                "Skipping candidate address=${address ?: "unknown"}: advertised serial in " +
                    "'$advertisedName' does not match onboarding " +
                    ICanHealthConstants.onboardingIdentityPrefix(onboardingDeviceSn)
            )
            return false
        }
        val record = result.scanRecord ?: return false
        val advertisesCgmService = record.serviceUuids
            ?.any { it.uuid == ICanHealthConstants.CGM_SERVICE } == true
        val carriesCgmServiceData = record.serviceData
            ?.keys
            ?.any { it.uuid == ICanHealthConstants.CGM_SERVICE } == true
        return notePickedByOnboardingScan(address, advertisesCgmService || carriesCgmServiceData)
    }

    override fun reconnect(now: Long): Boolean {
        if (stop || uiPaused) {
            return true
        }
        val actualNow = System.currentTimeMillis()
        val nextWakeAtMs = scheduledReconnectAtMs
        if (nextWakeAtMs > actualNow + GENERIC_RECONNECT_SLOP_MS) {
            Log.d(
                TAG,
                "Ignoring generic reconnect for $SerialNumber; next iCan wake in ${nextWakeAtMs - actualNow}ms"
            )
            return true
        }
        if (phase != Phase.IDLE) {
            return true
        }
        return connectDevice(0)
    }

    override fun onConnectionParamsUpdated(
        gatt: BluetoothGatt,
        interval: Int,
        latency: Int,
        timeout: Int,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt || stop) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            Log.i(TAG, "Negotiated BLE link=$connectionCount intervalMs=${interval * 1.25} " +
                "peripheralLatency=$latency supervisionTimeoutMs=${timeout * 10}")
        } else {
            Log.w(TAG, "BLE connection parameter update failed status=$status link=$connectionCount")
        }
    }

    override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
        super.onPhyUpdate(gatt, txPhy, rxPhy, status)
        if (gatt !== mBluetoothGatt || stop) return
        Log.i(TAG, "BLE PHY update link=$connectionCount tx=$txPhy rx=$rxPhy status=$status")
    }

    @Synchronized
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (!acceptConnectionAttemptCallback(gatt, newState)) {
            if (newState == BluetoothProfile.STATE_CONNECTED) runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            return
        }
        noteFirstGattCallback("onConnectionStateChange", gatt)
        super.onConnectionStateChange(gatt, status, newState)
        if (stop) return
        val stateAddress = gatt.device?.address?.trim()?.uppercase(Locale.US)
        if (stateAddress != null && isRejectedCandidateAddress(stateAddress)) {
            Log.d(TAG, "Ignoring GATT state=$newState from rejected onboarding candidate $stateAddress")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                runCatching { gatt.disconnect() }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runCatching { gatt.close() }
            }
            return
        }
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                connectionCount++
                Log.i(TAG, "Connected to ${gatt.device?.address} (link=$connectionCount)")
                resetConnectionAttemptState()
                clearGattTransportState(clearReconnect = false, clearServices = true)
                mBluetoothGatt = gatt
                connectedGatt = gatt
                connectTime = System.currentTimeMillis()
                lastConnectionStartedAtMs = connectTime
                receivedGlucoseThisConnection = false
                startCommandIssuedThisConnection = false
                setUiStatus(UiStatusKind.CONNECTED)
                phase = Phase.DISCOVERING_SERVICES
                requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH, "connection setup")
                handler.postDelayed(setupPriorityTimeout, HIGH_SETUP_PRIORITY_LIMIT_MS)
                if (aesKey == null) {
                    Applic.app?.let { loadAesKeyFromPrefs(it) }
                }
                if (recoveredAuthUserId == null) {
                    loadRecoveredUserIdFromPrefs(Applic.app)
                }
                Applic.app?.let { clearLegacyAuthBypassState(it) }
                cancelScheduledReconnect()
                handler.removeCallbacks(postMeasurementDisconnectRunnable)
                ensureNativeDataptr(SerialNumber)
                negotiatedMtu = 23
                serviceDiscoveryStarted = false
                serviceDiscoveryHandled = false
                if (gatt.requestMtu(TARGET_MTU)) {
                    awaitingMtuNegotiation = true
                    Log.i(TAG, "Requesting MTU $TARGET_MTU before service discovery")
                    handler.postDelayed(mtuRequestTimeoutRunnable, MTU_REQUEST_TIMEOUT_MS)
                } else {
                    Log.w(TAG, "Failed to start MTU request — continuing with service discovery")
                    handler.postDelayed({ beginServiceDiscovery(gatt, "mtu-request-failed") }, 100)
                }
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                if (rejectUnverifiedBindingCandidate("disconnected before identity verification (status=$status)")) return
                disconnectionCount++
                val uptimeMs = if (lastConnectionStartedAtMs > 0L) {
                    (System.currentTimeMillis() - lastConnectionStartedAtMs).coerceAtLeast(0L)
                } else 0L
                Log.i(TAG, "Disconnected (status=$status linkMs=$uptimeMs connects=$connectionCount " +
                    "disconnects=$disconnectionCount authChallenges=$authChallengeCount)")
                handler.removeCallbacks(setupPriorityTimeout)
                cancelBalancedPriorityRetry()
                val reachedConnected = connectedGatt === gatt
                connectedGatt = null
                interruptHistoryTransfer("disconnected status=$status")
                handler.removeCallbacks(historyRetryRunnable)
                phase = Phase.IDLE
                val pausedByUser = uiPaused
                val nowMs = System.currentTimeMillis()
                val reconnectPlan = computeReconnectPlan(nowMs)
                if (reconnectPlan.refreshSessionMetadata) {
                    forceSessionMetadataRefresh = true
                    shouldRequestAuthenticatedHistoryBackfill = true
                }
                if (pausedByUser) {
                    setUiStatus(UiStatusKind.NONE)
                } else if (reconnectPlan.exactAlarm) {
                    setUiStatus(UiStatusKind.WAITING_FOR_NEXT_READING)
                } else {
                    setUiStatus(UiStatusKind.DISCONNECTED)
                }
                isAuthenticated = false
                authAttempted = false
                postAuthSetupStarted = false
                finishTemperatureProbe("disconnected")
                historyBackfillRequested = false
                historyBackfillPhase = HistoryBackfillPhase.NONE
                awaitingMtuNegotiation = false
                glucoseHistoryImportedRecordCount = 0
                historyImport.discardIncoming()
                lastAuthChallenge = null
                resetCorrectCodeState()
                receivedGlucoseThisConnection = false
                currentSequenceObservedAtMs = 0L
                startCommandIssuedThisConnection = false
                pendingStartTimeEpochMs = 0L
                lastConnectionStartedAtMs = 0L
                clearGattTransportState(clearReconnect = false)

                try {
                    gatt.close()
                } catch (_: Throwable) {
                }
                mBluetoothGatt = null

                if (!stop && !pausedByUser && !setAsideUnreachableOnboardingCandidate(gatt, reachedConnected)) {
                    scheduleReconnect(reconnectPlan)
                }
                UiRefreshBus.requestStatusRefresh()
            }
        }
    }

    @Synchronized
    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (gatt !== mBluetoothGatt || uiPaused || stop) return
        negotiatedMtu = mtu
        awaitingMtuNegotiation = false
        handler.removeCallbacks(mtuRequestTimeoutRunnable)
        if (status == BluetoothGatt.GATT_SUCCESS) {
            val supportsModernHistoryCommands = mtu >= MIN_VENDOR_HISTORY_MTU
            modernHistoryAvailable = supportsModernHistoryCommands
            Log.i(
                TAG,
                "MTU changed to $mtu; ${if (supportsModernHistoryCommands) "using" else "disabling"} modern vendor history command family"
            )
        } else {
            Log.w(TAG, "MTU change failed status=$status; continuing with existing history command family")
        }
        if (phase == Phase.DISCOVERING_SERVICES && !serviceDiscoveryHandled) {
            // The watchdog may have started discovery early at the default MTU; if no
            // services-discovered callback has arrived, the late MTU callback supersedes
            // the watchdog and re-issues discovery so it is queued after MTU negotiation.
            if (serviceDiscoveryStarted) {
                Log.i(TAG, "MTU callback after watchdog-triggered discovery; reissuing discoverServices at mtu=$mtu")
                serviceDiscoveryStarted = false
            }
            beginServiceDiscovery(gatt, "mtu-changed")
        }
    }

    @Synchronized
    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (gatt !== mBluetoothGatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            serviceDiscoveryStarted = false
            Log.e(TAG, "Service discovery failed status=$status")
            if (rejectUnverifiedBindingCandidate("service discovery failed (status=$status)")) return
            gatt.disconnect()
            return
        }
        if (serviceDiscoveryHandled) {
            Log.d(TAG, "Ignoring duplicate services discovered callback for $SerialNumber")
            return
        }
        serviceDiscoveryHandled = true

        cgmService = gatt.getService(ICanHealthConstants.CGM_SERVICE)
        disService = gatt.getService(ICanHealthConstants.DEVICE_INFO_SERVICE)
        charMeasurement = cgmService?.getCharacteristic(ICanHealthConstants.CGM_MEASUREMENT)
        charStatus = cgmService?.getCharacteristic(ICanHealthConstants.CGM_STATUS)
        charSessionStart = cgmService?.getCharacteristic(ICanHealthConstants.CGM_SESSION_START_TIME)
        charRacp = cgmService?.getCharacteristic(ICanHealthConstants.RACP)
        charSpecificOps = cgmService?.getCharacteristic(ICanHealthConstants.CGM_SPECIFIC_OPS)

        Log.i(
            TAG,
            "Services discovered measurement=${charMeasurement != null} status=${charStatus != null} " +
                "sessionStart=${charSessionStart != null} racp=${charRacp != null} specificOps=${charSpecificOps != null}"
        )
        dumpGattSurface(gatt)

        if (charMeasurement == null) {
            Log.e(TAG, "CGM measurement characteristic missing")
            val pending = pendingAddressRebind
            if (pending != null && rejectUnverifiedBindingCandidate(
                    "CGM measurement characteristic missing",
                    blacklist = hasConfirmedNonCgmDiscovery(gatt, pending.candidateAddress),
                )) return
            if (expectedSerialAfterRepair != null && rejectUnverifiedBindingCandidate(
                    "CGM measurement characteristic missing",
                    blacklist = hasConfirmedNonCgmDiscovery(gatt, mActiveDeviceAddress.orEmpty()),
                )) return
            if (rejectNonCgmOnboardingCandidate(gatt)) {
                return
            }
            gatt.disconnect()
            return
        }
        gatt.device?.address?.trim()?.uppercase(Locale.US)?.let { nonCgmCandidateStrikes.remove(it) }

        if (isAwaitingBindingIdentity() && disService?.getCharacteristic(ICanHealthConstants.SERIAL_NUMBER) == null) {
            rejectUnverifiedBindingCandidate("DIS serial characteristic missing")
            return
        }
        setUiStatus(UiStatusKind.PREPARING)
        if (charSpecificOps != null || isAwaitingBindingIdentity()) {
            phase = Phase.AUTH_PRIME
            enqueuePreAuthReads()
            if (charSpecificOps != null) enqueueOp(GattOp.EnableIndicate(ICanHealthConstants.CGM_SPECIFIC_OPS))
            drainGattQueue()
            maybeHandleQueueDrained()
        } else {
            hasAuthenticatedReconnectHint = false
            startPostAuthSetup("no-auth-characteristic")
        }
    }

    @Deprecated("Deprecated in Java")
    @Synchronized
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (gatt !== mBluetoothGatt || uiPaused || stop) return
        val data = characteristic.value ?: return
        if (isAwaitingBindingIdentity()) return
        Log.i(TAG, "WIRE rx notify ${shortUuid(characteristic.uuid)} ${data.toHexString()}")
        when (characteristic.uuid) {
            ICanHealthConstants.CGM_MEASUREMENT -> handleGlucoseNotification(data)
            // Auth handlers advance the GATT queue alongside read/write callbacks.
            // Only the F2 acknowledgement's chain bookkeeping is posted to handler.
            ICanHealthConstants.CGM_SPECIFIC_OPS -> handleVendorAuthResponse(data)
            ICanHealthConstants.RACP -> handleRacpResponse(data)
            // Lazy: hex-encodes the whole payload, and this fires per unhandled notification.
            else -> logd(TAG) { "Unhandled notify ${characteristic.uuid}: ${data.toHexString()}" }
        }
    }

    /** Last four hex digits of a 128-bit BLE UUID: enough to identify it, short enough to scan. */
    private fun shortUuid(uuid: java.util.UUID): String =
        uuid.toString().substring(4, 8).uppercase()

    /**
     * Dump the whole GATT surface once per connection.
     *
     * This driver was reverse-engineered from one vendor app against one sensor family, so any
     * characteristic nobody looked at is somewhere a divergence can hide. Reading the map costs
     * one log line per characteristic and has already turned up readable characteristics the
     * driver never touched.
     */
    private fun dumpGattSurface(gatt: BluetoothGatt) {
        runCatching {
            gatt.services.forEach { service ->
                Log.i(TAG, "WIRE service ${service.uuid}")
                service.characteristics.forEach { ch ->
                    val props = ch.properties
                    val flags = buildString {
                        if (props and BluetoothGattCharacteristic.PROPERTY_READ != 0) append("R")
                        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) append("W")
                        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) append("w")
                        if (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) append("N")
                        if (props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) append("I")
                    }
                    Log.i(TAG, "WIRE   char ${ch.uuid} props=$flags")
                }
            }
        }.onFailure { Log.stack(TAG, "dumpGattSurface", it) }
    }

    @Deprecated("Deprecated in Java")
    @Synchronized
    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt || uiPaused || stop) return
        val data = characteristic.value ?: byteArrayOf()
        if (characteristic.uuid == ICanHealthConstants.SERIAL_NUMBER && status == BluetoothGatt.GATT_SUCCESS) {
            val read = { handleCharacteristicRead(gatt, characteristic, status, data) }
            if (!historyImport.tryWithSensor(read)) {
                // Preserve queue ordering while a history write finishes for the previous id.
                // The lock order on this path is the sensor write lock, then the transport monitor.
                val operation = gattOpInFlight
                gattOpTimeoutRunnable?.let { handler.removeCallbacks(it) }
                gattOpTimeoutRunnable = null
                historyWorker.post {
                    historyImport.withSensor {
                        synchronized(this) {
                            if (gatt === mBluetoothGatt && gattOpInFlight === operation && !stop && !uiPaused) read()
                        }
                    }
                }
            }
            return
        }
        handleCharacteristicRead(gatt, characteristic, status, data)
    }

    private fun handleCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
        data: ByteArray,
    ) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            if (rejectUnverifiedBindingCandidate("read failed before identity verification (status=$status)")) return
            Log.w(TAG, "Read failed for ${characteristic.uuid} status=$status")
            finishGattOp()
            return
        }

        Log.i(TAG, "WIRE rx read ${shortUuid(characteristic.uuid)} ${data.toHexString()}")
        when (characteristic.uuid) {
            ICanHealthConstants.BATTERY_LEVEL -> {
                val level = ICanHealthParser.parseBatteryLevel(data)
                if (level != null) {
                    batteryPercent = level
                    Log.i(TAG, "batteryLevel=$level%")
                } else {
                    Log.w(TAG, "Invalid battery level: ${data.toHexString()}")
                }
            }

            ICanHealthConstants.MANUFACTURER_NAME -> {
                val manufacturer = parseDeviceInfoString(data)
                if (manufacturer.isNotEmpty()) {
                    vendorManufacturer = manufacturer
                    Log.i(TAG, "manufacturer=$manufacturer")
                }
            }

            ICanHealthConstants.HARDWARE_REVISION -> {
                val hardware = parseDeviceInfoString(data)
                if (hardware.isNotEmpty()) {
                    vendorHardwareRevision = hardware
                    Log.i(TAG, "hardwareRevision=$hardware")
                }
            }

            ICanHealthConstants.CGM_FEATURE -> {
                if (data.size >= 4) {
                    val features = (data[0].toInt() and 0xFF) or
                        ((data[1].toInt() and 0xFF) shl 8) or
                        ((data[2].toInt() and 0xFF) shl 16)
                    val typeSample = data[3].toInt() and 0xFF
                    val crcField = if (data.size >= 6) {
                        (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
                    } else {
                        -1
                    }
                    Log.i(
                        TAG,
                        "cgmFeature=0x${"%06X".format(features)} " +
                            "e2eCrcSupported=${(features and (1 shl 12)) != 0} " +
                            "crcField=0x${"%04X".format(crcField)} " +
                            "calibrationSupported=${(features and 1) != 0} " +
                            "multiSession=${(features and (1 shl 14)) != 0} " +
                            "type=0x${"%X".format(typeSample and 0x0F)} " +
                            "sampleLocation=0x${"%X".format((typeSample ushr 4) and 0x0F)}"
                    )
                }
            }

            ICanHealthConstants.CGM_SESSION_RUN_TIME -> {
                if (data.size >= 2) {
                    val hours = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                    Log.i(TAG, "cgmSessionRunTime=${hours}h (${hours / 24}d ${hours % 24}h)")
                }
            }

            ICanHealthConstants.MODEL_NUMBER -> {
                val model = parseDeviceInfoString(data)
                if (model.isNotEmpty()) {
                    vendorModelName = model
                    Log.i(TAG, "Model: $model")
                }
            }

            ICanHealthConstants.SERIAL_NUMBER -> {
                val rawSerial = ICanHealthParser.parseRawDeviceSerial(data)
                val resolvedSerial = ICanHealthParser.parseDeviceSerial(data)
                if (resolvedSerial.isNotEmpty()) {
                    if (rejectMismatchedRepairCandidate(resolvedSerial)) return
                    if (rejectMismatchedRebindCandidate(gatt, rawSerial, resolvedSerial)) {
                        return
                    }
                    if (rejectMismatchedOnboardingCandidate(gatt, rawSerial, resolvedSerial)) {
                        return
                    }
                    if (expectedSerialAfterRepair != null) {
                        expectedSerialAfterRepair = null
                        setDeviceAddress(mActiveDeviceAddress)
                    }
                    rawSerialFromDevice = rawSerial.takeIf { it.isNotBlank() }
                    applyBundledGlucoseKey(rawSerialFromDevice, vendorSoftwareVersion)
                    Log.i(TAG, "Device serial: $resolvedSerial")
                    handleResolvedSerial(resolvedSerial)
                    pendingAddressRebind = null
                    handler.removeCallbacks(rebindTimeoutRunnable)
                } else if (rejectUnverifiedBindingCandidate("empty DIS serial")) {
                    return
                }
            }

            ICanHealthConstants.FIRMWARE_REVISION -> {
                val fw = parseDeviceInfoString(data)
                if (fw.isNotEmpty()) {
                    vendorFirmwareVersion = fw
                    Log.i(TAG, "Firmware: $fw")
                }
            }

            ICanHealthConstants.SOFTWARE_REVISION -> {
                val sw = parseDeviceInfoString(data)
                if (sw.isNotEmpty()) {
                    vendorSoftwareVersion = sw
                    applyBundledGlucoseKey(rawSerialFromDevice, sw)
                    Log.i(TAG, "Software: $sw")
                }
            }

            ICanHealthConstants.CGM_STATUS -> {
                val statusInfo = ICanHealthParser.parseCgmStatus(data)
                if (statusInfo != null) {
                    val observedSequence = statusInfo.sequenceNumber
                    val previousSequence = currentSequenceNumber
                    val previousLauncherState = launcherState
                    currentSequenceNumber = observedSequence
                    currentSequenceObservedAtMs = System.currentTimeMillis()
                    launcherState = statusInfo.launcherState
                    forceSessionMetadataRefresh = false
                    if (previousSequence >= 0 && observedSequence != previousSequence) {
                        Log.i(
                            TAG,
                            "CGM status advanced $previousSequence->$observedSequence"
                        )
                    }
                    if (previousLauncherState != launcherState) {
                        Log.i(
                            TAG,
                            "Launcher state changed 0x${"%02X".format(previousLauncherState.coerceAtLeast(0))} -> 0x${"%02X".format(launcherState)}"
                        )
                    }
                    Log.i(
                        TAG,
                        "CGM status offset=$observedSequence launcherState=0x${"%02X".format(launcherState)}"
                    )
                    trackCounterProgress(observedSequence)
                    repairState.statusProbeRequested(SystemClock.elapsedRealtime())
                    maybeRepairUnresponsiveProvisioning()
                    if (phase == Phase.STREAMING) scheduleNoDataWatchdogIfNeeded()
                }
            }

            ICanHealthConstants.CGM_SESSION_START_TIME -> {
                val previousSessionStart = sessionStartEpochMs
                val sessionStart = ICanHealthParser.parseSessionStartTime(data)
                if (sessionStart != null) {
                    sessionStartEpochMs = sessionStart.toEpochMillis()
                    sensorstartmsec = sessionStartEpochMs
                    if (sessionStartEpochMs != previousSessionStart) {
                        reopenUnanchoredHistory("session start updated")
                    }
                    ensureNativeDataptr(SerialNumber)
                    applyNativeSensorMetadata()
                    Log.i(TAG, "Session start epochMs=$sessionStartEpochMs")
                } else {
                    sessionStartEpochMs = 0L
                }
            }
        }

        finishGattOp()
    }

    private fun isAwaitingOnboardingIdentity(): Boolean =
        ICanHealthConstants.isProvisionalSensorId(SerialNumber)

    /**
     * Onboarding found this peripheral by name or advert, and its GATT table says it is not a CGM
     * (the Anytime `SN91…` serial-shaped name passes the loose iCan name check). Without this the
     * driver reconnected to it every 8 s forever and never looked at another candidate. Only an
     * address the onboarding scan picked qualifies, and only after
     * [ICanHealthConstants.NON_CGM_CANDIDATE_REJECT_STRIKES] consecutive conclusive discoveries.
     */
    private fun rejectNonCgmOnboardingCandidate(gatt: BluetoothGatt): Boolean {
        if (!isAwaitingOnboardingIdentity()) {
            return false
        }
        val address = gatt.device?.address?.trim()?.uppercase(Locale.US) ?: return false
        if (!address.equals(onboardingScanPickedAddress, ignoreCase = true)) {
            return false
        }
        if (!hasConfirmedNonCgmDiscovery(gatt, address)) return false
        dropOnboardingCandidate(address)
        return true
    }

    /** Empty/partial discovery is inconclusive; require the same evidence as onboarding. */
    private fun hasConfirmedNonCgmDiscovery(gatt: BluetoothGatt, address: String): Boolean {
        val services = runCatching { gatt.services.map { it.uuid } }.getOrDefault(emptyList())
        if (!ICanHealthConstants.isConclusivelyNotCgm(services)) {
            nonCgmCandidateStrikes.remove(address)
            return false
        }
        val strikes = (nonCgmCandidateStrikes[address] ?: 0) + 1
        if (strikes < ICanHealthConstants.NON_CGM_CANDIDATE_REJECT_STRIKES) {
            nonCgmCandidateStrikes[address] = strikes
            Log.w(TAG, "iCan candidate address=$address has no CGM service ($strikes/${ICanHealthConstants.NON_CGM_CANDIDATE_REJECT_STRIKES}); checking once more")
            return false
        }
        nonCgmCandidateStrikes.remove(address)
        Log.w(TAG, "Rejected iCan candidate address=$address: no CGM service on ${services.size} services")
        return true
    }

    /**
     * A rebind trusts only the advertised name, which any nearby device can copy. Once the
     * device reports its serial, keep the new address only if it is the saved sensor;
     * otherwise put the old address back before [handleResolvedSerial] rewrites the identity.
     */
    private fun rejectMismatchedRebindCandidate(
        gatt: BluetoothGatt,
        rawSerial: String,
        resolvedSerial: String,
    ): Boolean {
        val pending = pendingAddressRebind ?: return false
        if (!pending.candidateAddress.equals(gatt.device?.address, ignoreCase = true)) return true
        val reported = listOf(rawSerial, resolvedSerial).map { ICanHealthConstants.canonicalSensorId(it) }
        val identityMatches =
            pending.savedIds.any { saved -> reported.any { it.equals(saved, ignoreCase = true) } } ||
                ICanHealthConstants.matchesOnboardingIdentity(onboardingDeviceSn, rawSerial) ||
                ICanHealthConstants.matchesOnboardingIdentity(onboardingDeviceSn, resolvedSerial)
        if (identityMatches) {
            return false
        }
        return rejectUnverifiedBindingCandidate("DIS serial $resolvedSerial does not match the saved sensor", blacklist = true)
    }

    private fun rejectMismatchedRepairCandidate(resolvedSerial: String): Boolean {
        val expected = expectedSerialAfterRepair ?: return false
        if (ICanHealthConstants.canonicalSensorId(resolvedSerial).equals(expected, ignoreCase = true)) return false
        return rejectUnverifiedBindingCandidate("DIS serial $resolvedSerial does not match $expected", blacklist = true)
    }

    @Synchronized
    private fun rejectUnverifiedBindingCandidate(reason: String, blacklist: Boolean = false): Boolean {
        if (expectedSerialAfterRepair == null) return rejectRebindCandidate(reason, blacklist)
        val address = mActiveDeviceAddress?.trim()?.uppercase(Locale.US) ?: return false
        if (blacklist) rejectedOnboardingAddresses.add(address)
        rebindCandidateRetryAtMs[address] = SystemClock.elapsedRealtime() + REBIND_RETRY_BACKOFF_MS
        Log.w(TAG, "Rejected manual re-pair to $address: $reason; retaining the saved identity")
        resetBindingAndRescan()
        return true
    }

    /** Restore both connection targets; setDeviceAddress alone leaves the rejected device selected. */
    @Synchronized
    private fun rejectRebindCandidate(reason: String, blacklist: Boolean = false): Boolean {
        val pending = pendingAddressRebind ?: return false
        pendingAddressRebind = null
        handler.removeCallbacks(rebindTimeoutRunnable)
        if (blacklist) rejectedOnboardingAddresses.add(pending.candidateAddress)
        // Radio failures are not identity failures; permit another attempt after a bounded backoff.
        rebindCandidateRetryAtMs[pending.candidateAddress] = SystemClock.elapsedRealtime() + REBIND_RETRY_BACKOFF_MS
        Log.w(TAG, "Rejected rebind to ${pending.candidateAddress}: $reason; restoring ${pending.previousAddress}")
        close()
        mActiveBluetoothDevice = pending.previousDevice
        setDeviceAddress(pending.previousAddress)
        setUiStatus(UiStatusKind.DISCONNECTED)
        UiRefreshBus.requestStatusRefresh()
        if (!stop && !uiPaused) {
            scheduleReconnect(computeReconnectPlan(System.currentTimeMillis()))
            handler.postDelayed({ if (!stop && !uiPaused) SensorBluetooth.startscan() }, 250L)
        }
        return true
    }

    /**
     * Onboarding found this peripheral by name and it never accepted a GATT connection, so the
     * non-CGM check above never gets a GATT table to judge. A car head unit (`GeelyVehicle995`,
     * whose name passes the loose iCan name check) timed out with status 147 every ~40 s for
     * hours while the real sensor was never considered. After
     * [ICanHealthConstants.UNREACHABLE_CANDIDATE_REJECT_STRIKES] such attempts in a row the address
     * is set aside for [ICanHealthConstants.UNREACHABLE_CANDIDATE_COOLDOWN_MS] and scanning resumes.
     */
    private fun setAsideUnreachableOnboardingCandidate(gatt: BluetoothGatt, reachedConnected: Boolean): Boolean {
        if (!isAwaitingOnboardingIdentity()) {
            return false
        }
        val address = gatt.device?.address?.trim()?.uppercase(Locale.US) ?: return false
        if (!address.equals(onboardingScanPickedAddress, ignoreCase = true)) {
            return false
        }
        if (!unreachableCandidates.attemptEnded(address, reachedConnected, SystemClock.elapsedRealtime())) {
            if (!reachedConnected) {
                Log.w(TAG, "iCan candidate address=$address did not connect (${unreachableCandidates.strikes(address)}/${ICanHealthConstants.UNREACHABLE_CANDIDATE_REJECT_STRIKES})")
            }
            return false
        }
        Log.w(TAG, "Setting aside iCan candidate address=$address for ${ICanHealthConstants.UNREACHABLE_CANDIDATE_COOLDOWN_MS / 60_000L} min: no connection in ${ICanHealthConstants.UNREACHABLE_CANDIDATE_REJECT_STRIKES} attempts")
        // Not a permanent rejection: the cooldown lives in unreachableCandidates only.
        dropOnboardingCandidate(null)
        return true
    }

    private fun rejectMismatchedOnboardingCandidate(
        gatt: BluetoothGatt,
        rawSerial: String,
        resolvedSerial: String,
    ): Boolean {
        val expectedOnboardingSn = onboardingDeviceSn ?: return false
        if (!isAwaitingOnboardingIdentity()) {
            return false
        }
        val identityMatches =
            ICanHealthConstants.matchesOnboardingIdentity(expectedOnboardingSn, rawSerial) ||
                ICanHealthConstants.matchesOnboardingIdentity(expectedOnboardingSn, resolvedSerial)
        if (identityMatches) return false

        val address = gatt.device?.address?.trim()?.uppercase(Locale.US)
        Log.w(
            TAG,
            "Rejected iCan candidate address=${address ?: "unknown"}: " +
                "onboarding=${ICanHealthConstants.onboardingIdentityPrefix(expectedOnboardingSn)} " +
                "device=$resolvedSerial"
        )
        dropOnboardingCandidate(address)
        return true
    }

    /** Forget a wrong onboarding candidate and go back to scanning for the next one. */
    private fun dropOnboardingCandidate(address: String?) {
        if (address != null) {
            rejectedOnboardingAddresses.add(address)
        }
        onboardingScanPickedAddress = null
        rawSerialFromDevice = null
        serialFromDevice = null
        close()
        setDevice(null)
        searchforDeviceAddress()
        setUiStatus(UiStatusKind.PREPARING)
        UiRefreshBus.requestStatusRefresh()
        handler.postDelayed({
            if (!stop && !uiPaused && ICanHealthConstants.isProvisionalSensorId(SerialNumber)) {
                SensorBluetooth.startscan()
            }
        }, 250L)
    }

    @Synchronized
    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (gatt !== mBluetoothGatt || uiPaused || stop) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Descriptor write failed for ${descriptor.characteristic?.uuid} status=$status")
        }
        finishGattOp()
    }

    @Deprecated("Deprecated in Java")
    @Synchronized
    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt || uiPaused || stop) return
        val write = gattWriteInFlight
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Write failed for ${characteristic.uuid} status=$status")
        }
        val pending = correctCodePendingChunk
        // Publish the outcome on this exact dispatch before releasing the GATT queue.
        // The F2 indication may reach the handler before this callback does.
        if (write?.charUuid == characteristic.uuid) write.completionStatus = status
        if (write?.charUuid == ICanHealthConstants.RACP &&
            characteristic.uuid == ICanHealthConstants.RACP && status != BluetoothGatt.GATT_SUCCESS
        ) {
            if (temperatureProbeActive) {
                historyTimedOutThisConnection = true
                finishTemperatureProbe("GATT write failed status=$status")
            } else {
                finishHistoryTransfer("GATT write failed status=$status", HISTORY_TRANSPORT_COOLDOWN_MS)
            }
        }
        finishGattOp()
        if (write === calibrationWrite && write != null) {
            val id = calibrationWriteId
            if (status == BluetoothGatt.GATT_SUCCESS) {
                armCalibrationAckTimeout(id, CALIBRATION_ACK_TIMEOUT_MS)
            }
            calibrationPending.onWriteResult(id, status)?.let { settleCalibration(it) }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post(transportTask { if (calibrationWrite === write) clearPendingCalibration() })
            }
        }
        if (status != BluetoothGatt.GATT_SUCCESS && pending != null &&
            write?.charUuid == ICanHealthConstants.CGM_SPECIFIC_OPS && write.data.contentEquals(pending)) {
            handler.post(transportTask {
                if (gatt === mBluetoothGatt && correctCodePendingChunk === pending) resetCorrectCodeState()
            })
            return
        }
        // A CorrectCode chunk just went on air: restart the tight ack window now that
        // queue backlog (setup reads ahead of it) is no longer in the way.
        if (status == BluetoothGatt.GATT_SUCCESS &&
            write != null &&
            pending != null &&
            correctCodeChainActive &&
            write.charUuid == ICanHealthConstants.CGM_SPECIFIC_OPS &&
            write.data.contentEquals(pending)
        ) {
            handler.post(transportTask {
                if (gatt === mBluetoothGatt && correctCodeChainActive && correctCodePendingChunk === pending) {
                    if (correctCodeFinalAckReceived && correctCodeFinalWrite === write) {
                        onCorrectCodeAck()
                    } else {
                        armCorrectCodeAckTimeout(correctCodeNextChunk, CORRECT_CODE_CHUNK_TIMEOUT_MS)
                    }
                }
            })
        }
    }

    private fun handleResolvedSerial(resolvedSerial: String) {
        val canonicalSerial = ICanHealthConstants.canonicalSensorId(resolvedSerial)
        serialFromDevice = canonicalSerial
        val previousId = SerialNumber
        val wasAwaitingOnboardingIdentity = isAwaitingOnboardingIdentity()
        if (provisionalSensorIdForAdoption == null && wasAwaitingOnboardingIdentity) {
            provisionalSensorIdForAdoption = previousId
        }
        val isSameSensor = wasAwaitingOnboardingIdentity ||
            ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(canonicalSerial, previousId)
        // History being written goes by SerialNumber from start to end, so it must not change meanwhile.
        historyImport.changeSensor(isSameSensor) {
            if (previousId != canonicalSerial) {
                historyCoverageQuery = null
                historyCoverageChecked = false
            }
            if (!isSameSensor) {
                timedOutTelemetry.clear()
                legacySkewedEdgeTimestampMs = 0L
                preferLegacyHistory = false
                legacyRefusalProbeRetryAtMs = 0L
                initialHistoryPullPending = false
                firstLiveHistoryMinutes = HashSet()
                coveredHistoryMinutes.clear()
                coveredHistorySequences = emptySet()
                historySlotRetries.clear()
                unanchoredDeferredSlots.clear()
                historyAttemptAwaitingStorage = null
                missingHistoryEdge = null
                missingHistory.clear()
                historyCoverageChecked = false
                storedHistoryTailSequence = -1
                historyRetryAtMs = 0L
                lastHandledLiveSequence = -1
                lastHandledLiveTimestampMs = 0L
                lastLiveGlucoseElapsedMs = 0L
                persistedHistoryTailTimestampMs = 0L
                resetHistoryTransferProgress()
            }
            SerialNumber = canonicalSerial
        }
        if (wasAwaitingOnboardingIdentity && !isAwaitingOnboardingIdentity()) {
            onboardingScanPickedAddress = null
            rejectedOnboardingAddresses.clear()
            nonCgmCandidateStrikes.clear()
            unreachableCandidates.clear()
        }
        ensureNativeDataptr(canonicalSerial)
        if (previousId != canonicalSerial) {
            clearLegacyAuthBypassState(previousId)
            promoteNativeSensorIdentity(previousId, canonicalSerial)
            if (Applic.app != null) {
                loadAesKeyFromPrefs(Applic.app, canonicalSerial)
                loadRecoveredUserIdFromPrefs(Applic.app, canonicalSerial)
                clearLegacyAuthBypassState(Applic.app, canonicalSerial)
            }
        }
        // Replace the onboarding placeholder for both newly promoted and restored
        // callbacks once DIS has supplied the canonical sensor identity.
        promotePersistedSensorIdentity(previousId, canonicalSerial)
        loadPersistedCoveredEdge(force = true)
        applyViewModeToNative()
    }

    private fun promoteNativeSensorIdentity(previousId: String, resolvedSerial: String) {
        if (sessionStartEpochMs > 0L) {
            sensorstartmsec = sessionStartEpochMs
        }
        val newSensorPtr = resolveNativeSensorPtr(resolvedSerial)
        val current = runCatching { Natives.lastsensorname() }.getOrNull()
        if ((current.isNullOrBlank() || current == previousId) && newSensorPtr != 0L) {
            val existingNativeName = resolveExistingNativeSensorName(resolvedSerial)
            runCatching {
                Natives.setcurrentsensor(existingNativeName ?: nativeCreationSensorName(resolvedSerial))
            }
                .onFailure { Log.stack(TAG, "promoteNativeSensorIdentity(setcurrentsensor)", it) }
        }

    }

    private fun promotePersistedSensorIdentity(previousId: String, resolvedSerial: String) {
        ICanHealthRegistry.promoteSensorIdentity(
            context = Applic.app,
            oldSensorId = previousId,
            newSensorId = resolvedSerial,
            address = mActiveDeviceAddress,
            displayName = resolvedSerial
        )
    }

    private fun handleGlucoseNotification(data: ByteArray) {
        if (ICanHealthParser.isSNNotification(data)) {
            handleSnHistoryNotification(data)
            return
        }

        if (temperatureProbeActive && data.size == ICanHealthConstants.AES_BLOCK_SIZE) {
            val challenge = lastAuthChallenge ?: return
            val record = ICanHealthParser.parseEncryptedHistoryRecord(
                data = data, authChallenge = challenge, readingOriginalHistory = true,
                onboardingDeviceSn = onboardingDeviceSn,
                launcherSerial = rawSerialFromDevice ?: serialFromDevice,
                softwareVersion = vendorSoftwareVersion, warmupMinutes = warmupMinutes(),
            )
            if (record != null && record.subtype == ICanHealthConstants.SN_HISTORY_SUBTYPE_ORIGINAL) {
                storeOriginalTemperature(listOf(record))
            }
            return
        }
        if (historyBackfillRequested && data.size == ICanHealthConstants.AES_BLOCK_SIZE) {
            if (handleEncryptedHistoryRecord(data)) {
                return
            }
        }

        val key = aesKey
        if (key == null) {
            Log.w(TAG, "Measurement received without AES key (${data.size} bytes)")
            return
        }

        val reading = ICanHealthParser.parseGlucoseNotification(
            data = data,
            aesKey = key,
            authChallenge = lastAuthChallenge,
            onboardingDeviceSn = onboardingDeviceSn,
            usesNewBundledCrypto = ICanHealthConstants.usesNewBundledCrypto(
                resolveBundledKeySelector(),
                vendorSoftwareVersion
            ),
            warmupMinutes = warmupMinutes(),
        )
            ?: run {
                if (historyBackfillRequested && handleEncryptedHistoryRecord(data)) {
                    return
                }
                if (historyBackfillRequested) {
                    historyPayloadCount++
                    historyUndecodedPayloadCount++
                    logUnhandledHistoryPayload("unparsed 2AA7 payload", data)
                }
                return
            }
        if (reading.glucoseMgdl !in ICanHealthConstants.MIN_VALID_GLUCOSE_MGDL..ICanHealthConstants.MAX_VALID_GLUCOSE_MGDL) {
            reportInvalidGlucoseFromSensor(reading.glucoseMgdl, "live")
            return
        }

        val nowMs = System.currentTimeMillis()
        val anchoredCurrentSequence = currentSequenceNumber
        val historySampleTimeMs = resolveHistoryTimestampMs(reading.sequenceNumber, nowMs)
        val glucoseTransfer = historyBackfillRequested && historyBackfillPhase == HistoryBackfillPhase.GLUCOSE
        val targetedRecovery = glucoseTransfer &&
            (missingHistoryEdge?.sequence == reading.sequenceNumber || reading.sequenceNumber in missingHistory ||
                reading.sequenceNumber in pendingGlucoseHistoryStartSequence until historyRequestedThroughSequence)
        val liveSequence = !targetedRecovery && !(glucoseTransfer && canUseHistoryPastEndedStatusCap()) &&
            isLiveSequence(reading.sequenceNumber, historySampleTimeMs ?: nowMs, nowMs, anchoredCurrentSequence)
        if (glucoseTransfer && !liveSequence) {
            historyPayloadCount++
            trackHistoryTransferProgress(reading.sequenceNumber)
            if (historySampleTimeMs == null) {
                if (reading.sequenceNumber >= 0) historyUnanchoredSequences.add(reading.sequenceNumber)
                logSkippedUnanchoredHistory(reading.sequenceNumber, "2AA7 glucose")
            } else if (!shouldSkipHistoryRecord(reading.sequenceNumber, historySampleTimeMs)) {
                recordHistoryBackfillSample(
                    sequenceNumber = reading.sequenceNumber,
                    sampleTimeMs = historySampleTimeMs,
                    glucoseMgdl = reading.glucoseMgdl,
                    rawCurrent = reading.currentValue,
                    temperatureC = reading.temperatureC,
                )
            }
        }
        if (liveSequence) {
            // Check for replay before resolving a live timestamp. Live timestamp recovery can
            // invalidate an old edge and stamp a reading with the current time.
            val duplicate = reading.sequenceNumber <= lastHandledLiveSequence
            val covered = shouldSkipHistoryOverlap(reading.sequenceNumber, historySampleTimeMs ?: 0L)
            val sampleTimeMs = if (duplicate || covered) null else resolveSampleTimestampMs(reading.sequenceNumber, nowMs)
            receivedGlucoseThisConnection = true
            forceSessionMetadataRefresh = false
            if (reading.sequenceNumber >= 0 &&
                (anchoredCurrentSequence < 0 || reading.sequenceNumber >= anchoredCurrentSequence)
            ) {
                currentSequenceNumber = reading.sequenceNumber
                currentSequenceObservedAtMs = nowMs
            }
            trackCounterProgress(reading.sequenceNumber)
            if (sampleTimeMs == null) {
                if (!duplicate && covered) {
                    lastHandledLiveSequence = reading.sequenceNumber
                    lastHandledLiveTimestampMs = maxOf(historySampleTimeMs ?: 0L, persistedCoveredTimestampMs)
                }
                phase = Phase.STREAMING
                setUiStatus(UiStatusKind.CONNECTED)
                scheduleNoDataWatchdogIfNeeded()
                return
            }
            latestCurrentRaw = reading.currentValue
            latestTemperatureC = reading.temperatureC
            if (glucoseTransfer) {
                logd(TAG) { "Delivering live seq=${reading.sequenceNumber} while iCan history backfill continues" }
            }
            rememberDriverCurrentReading(reading.glucoseMgdl, sampleTimeMs)
            firstLiveHistoryMinutes?.let { liveMinutes ->
                if (persistedCoveredSequence < readingIntervalMinutes() ||
                    persistedCoveredTimestampMs / SEQUENCE_UNIT_MS in liveMinutes
                ) liveMinutes.add(sampleTimeMs / SEQUENCE_UNIT_MS)
                else firstLiveHistoryMinutes = null
            }
            storeMeasurement(reading.glucoseMgdl, sampleTimeMs)
            phase = Phase.STREAMING
            setUiStatus(UiStatusKind.CONNECTED)
            val packed = packGlucoseResult(reading.glucoseMgdl)
            handleGlucoseResult(packed, sampleTimeMs, resolveRawLaneValue(reading.currentValue, reading.glucoseMgdl))
            lastGlucoseReceiptRealtimeMs = nowMs
            lastLiveGlucoseElapsedMs = SystemClock.elapsedRealtime()
            noDataDeadlineElapsedMs = lastLiveGlucoseElapsedMs + NO_DATA_WATCHDOG_MS
            scheduleNoDataWatchdogIfNeeded()
            // Capture the gap before publishing the new edge, including the first live
            // packet after a reconnect or a process restart.
            rememberLiveHistoryGap(reading.sequenceNumber, sampleTimeMs)
            lastHandledLiveSequence = reading.sequenceNumber
            lastHandledLiveTimestampMs = sampleTimeMs
            rememberRecentGlucose(reading.glucoseMgdl, reading.sequenceNumber)
            updatePersistedHistoryTailTimestamp(sampleTimeMs)
            rememberCoveredEdge(reading.sequenceNumber, sampleTimeMs)
            retryNativeRebuildIfDue()
            historyImport.alignWithLiveReading(reading.sequenceNumber, sampleTimeMs)
            retryUnsavedHistoryIfDue()
            scheduleForegroundNotificationRefresh()
            if (isAuthenticated && shouldRequestAuthenticatedHistoryBackfill && !historyBackfillRequested) {
                requestHistoryBackfill()
            }
            handler.removeCallbacks(temperatureProbeStartRunnable)
            if (isAuthenticated && !temperatureProbeActive &&
                SystemClock.elapsedRealtime() >= temperatureProbeNextAt) {
                handler.postDelayed(temperatureProbeStartRunnable, 10_000L)
            }
            if (!isAuthenticated) {
                handler.removeCallbacks(postMeasurementDisconnectRunnable)
                handler.postDelayed(postMeasurementDisconnectRunnable, POST_MEASUREMENT_DISCONNECT_DELAY_MS)
            }
        }
    }

    private fun handleEncryptedHistoryRecord(data: ByteArray): Boolean {
        val challenge = lastAuthChallenge
        if (challenge == null || challenge.size != 4) {
            return false
        }
        val record = ICanHealthParser.parseEncryptedHistoryRecord(
            data = data,
            authChallenge = challenge,
            readingOriginalHistory = false,
            onboardingDeviceSn = onboardingDeviceSn,
            launcherSerial = rawSerialFromDevice ?: serialFromDevice,
            softwareVersion = vendorSoftwareVersion,
            warmupMinutes = warmupMinutes(),
        ) ?: return false

        historyPayloadCount++
        trackHistoryTransferProgress(record.sequenceNumber)
        return when (record.subtype) {
            ICanHealthConstants.SN_HISTORY_SUBTYPE_GLUCOSE -> {
                val glucoseMgdl = record.glucoseMgdl ?: return false
                if (glucoseMgdl !in ICanHealthConstants.MIN_VALID_GLUCOSE_MGDL..ICanHealthConstants.MAX_VALID_GLUCOSE_MGDL) {
                    Log.w(TAG, "Discarding encrypted history glucose ${glucoseMgdl} mg/dL seq=${record.sequenceNumber}")
                    return true
                }
                val nowMs = System.currentTimeMillis()
                val sampleTimeMs = resolveHistoryTimestampMs(record.sequenceNumber, nowMs)
                if (sampleTimeMs == null) {
                    if (record.sequenceNumber >= 0) historyUnanchoredSequences.add(record.sequenceNumber)
                    logSkippedUnanchoredHistory(record.sequenceNumber, "encrypted glucose")
                    return true
                }
                receivedGlucoseThisConnection = true
                if (shouldSkipHistoryRecord(record.sequenceNumber, sampleTimeMs)) {
                    Log.d(TAG, "Skipping overlapping encrypted history record seq=${record.sequenceNumber}")
                    return true
                }
                recordHistoryBackfillSample(
                    sequenceNumber = record.sequenceNumber,
                    sampleTimeMs = sampleTimeMs,
                    glucoseMgdl = glucoseMgdl,
                    rawCurrent = record.currentValue ?: Float.NaN,
                    temperatureC = record.temperatureC ?: Float.NaN,
                )
                Log.i(
                    TAG,
                    "Parsed encrypted glucose history record seq=${record.sequenceNumber} glucose=${"%.1f".format(glucoseMgdl)}mg/dL"
                )
                true
            }

            else -> false
        }
    }

    private fun handleSnHistoryNotification(data: ByteArray) {
        val snType = ICanHealthParser.parseSNType(data)
        if (temperatureProbeActive) {
            val challenge = lastAuthChallenge ?: return
            if (snType == ICanHealthConstants.SN_HISTORY_SUBTYPE_ORIGINAL) {
                val batch = ICanHealthParser.parseSnHistoryBatch(
                    data, challenge, onboardingDeviceSn, rawSerialFromDevice ?: serialFromDevice,
                    vendorSoftwareVersion, readingIntervalMinutes(),
                )
                if (batch != null) storeOriginalTemperature(batch.records)
            }
            return
        }
        if (!historyBackfillRequested) {
            Log.d(TAG, "SN notification type=${snType ?: -1} len=${data.size} ignored")
            return
        }
        historyPayloadCount++
        val challenge = lastAuthChallenge
        if (challenge == null || challenge.size != 4) {
            historyUndecodedPayloadCount++
            sawUnsupportedSnHistoryBatch = true
            Log.w(TAG, "RACP returned SN history batch without a retained auth challenge; cannot decrypt")
            return
        }
        val batch = ICanHealthParser.parseSnHistoryBatch(
            data = data,
            authChallenge = challenge,
            onboardingDeviceSn = onboardingDeviceSn,
            launcherSerial = rawSerialFromDevice ?: serialFromDevice,
            softwareVersion = vendorSoftwareVersion,
            readingIntervalMinutes = readingIntervalMinutes(),
        )
        if (batch == null) {
            historyUndecodedPayloadCount++
            sawUnsupportedSnHistoryBatch = true
            Log.w(TAG, "Failed to parse SN history batch type=${snType ?: -1} len=${data.size}")
            logUnhandledHistoryPayload("unparsed SN history batch type=${snType ?: -1}", data)
            return
        }
        when (batch.subtype) {
            ICanHealthConstants.SN_HISTORY_SUBTYPE_GLUCOSE -> {
                val nowMs = System.currentTimeMillis()
                var importedCount = 0
                var skippedUnanchoredCount = 0
                var skippedCoveredCount = 0
                var invalidCount = 0
                for (record in batch.records) {
                    trackHistoryTransferProgress(record.sequenceNumber)
                    val glucoseMgdl = record.glucoseMgdl
                    if (glucoseMgdl == null ||
                        glucoseMgdl !in ICanHealthConstants.MIN_VALID_GLUCOSE_MGDL..ICanHealthConstants.MAX_VALID_GLUCOSE_MGDL) {
                        invalidCount++
                        continue
                    }
                    val sampleTimeMs = resolveHistoryTimestampMs(record.sequenceNumber, nowMs)
                    if (sampleTimeMs == null) {
                        if (record.sequenceNumber >= 0) historyUnanchoredSequences.add(record.sequenceNumber)
                        skippedUnanchoredCount++
                        continue
                    }
                    if (shouldSkipHistoryRecord(record.sequenceNumber, sampleTimeMs)) {
                        skippedCoveredCount++
                        continue
                    }
                    recordHistoryBackfillSample(
                        sequenceNumber = record.sequenceNumber,
                        sampleTimeMs = sampleTimeMs,
                        glucoseMgdl = glucoseMgdl,
                        rawCurrent = record.currentValue ?: Float.NaN,
                        temperatureC = record.temperatureC ?: Float.NaN,
                    )
                    importedCount++
                }
                Log.i(
                    TAG,
                    "Parsed SN glucose history batch base=${batch.baseSequenceNumber} records=${batch.records.size} " +
                        "imported=$importedCount skippedUnanchored=$skippedUnanchoredCount " +
                        "skippedCovered=$skippedCoveredCount invalid=$invalidCount"
                )
                if (importedCount > 0) {
                    refreshHistorySyncProgressStatus()
                }
                // Covered records establish that the format decoded successfully (#742).
                sawUnsupportedSnHistoryBatch = ICanHealthHistoryPolicy.glucoseBatchShowsUnsupportedHistory(
                    importedCount = importedCount,
                    skippedUnanchoredCount = skippedUnanchoredCount,
                    skippedCoveredCount = skippedCoveredCount,
                    invalidCount = invalidCount,
                )
            }

            else -> {
                sawUnsupportedSnHistoryBatch = true
                Log.w(TAG, "Unsupported SN history subtype=${batch.subtype} len=${data.size}")
            }
        }
    }

    private fun storeMeasurement(glucoseMgdl: Float, sampleTimeMs: Long) {
        if (SerialNumber.isBlank() || sampleTimeMs <= 0L) {
            return
        }
        val temperature = latestTemperatureC
        if (!nativeStreamLock.tryLock()) {
            // Room/native history can be in flight while BLE keeps delivering live glucose.
            // Only the native write waits. The sample and owner are fixed at delivery.
            val sensorId = SerialNumber
            historyWorker.post {
                historyImport.withSensor {
                    if (!stop && !uiPaused && SerialNumber == sensorId) {
                        nativeStreamLock.withLock { storeNativeMeasurement(glucoseMgdl, sampleTimeMs, temperature) }
                    }
                }
            }
            return
        }
        try {
            storeNativeMeasurement(glucoseMgdl, sampleTimeMs, temperature)
        } finally {
            nativeStreamLock.unlock()
        }
    }

    private fun storeNativeMeasurement(glucoseMgdl: Float, sampleTimeMs: Long, temperature: Float) {
        val sampleTimeSec = sampleTimeMs / 1000L
        val nativeStreamValue = glucoseMgdl / 10f
        runCatching {
            prepareNativeSensor(SerialNumber)
            val nativeWriteName = resolveExistingNativeSensorName(SerialNumber)
                ?: nativeCreationSensorName(SerialNumber)
            // Native addGlucoseStream() multiplies its float input by 10 before
            // storing the internal mg/dL value. Feed mg/dL / 10 here so native
            // stream storage matches the driver-decoded glucose value.
            prepareNativeMirrorWindow(nativeWriteName, sampleTimeSec)
            if (sampleTimeMs > (lastLiveNativeReading?.timestampMs ?: 0L) ||
                lastLiveNativeReading?.sensorId != SerialNumber
            ) {
                lastLiveNativeReading = LiveNativeReading(SerialNumber, sampleTimeMs, glucoseMgdl)
            }
            val stored = Natives.addGlucoseStreamWithTemp(
                sampleTimeSec, nativeStreamValue, temperature, nativeWriteName,
            )
            if (stored) {
                NightscoutUploadWake.afterLiveNativeWrite("ican", sampleTimeMs)
                markLocalReadingAccepted(sampleTimeMs)
            }
            applyNativeSensorMetadata()
            val sensorPtr = resolveNativeSensorPtr(SerialNumber)
            if (sensorPtr != 0L || nativeWriteName.isNotBlank()) {
                adoptNativeSensorIfAppropriate(SerialNumber, nativeWriteName)
            }
            Natives.wakestreamonly()
        }.onFailure {
            Log.stack(TAG, "storeMeasurement", it)
        }
    }

    private fun resolveSampleTimestampMs(sequenceNumber: Int, fallbackNowMs: Long): Long {
        if (sequenceNumber < 0) {
            return fallbackNowMs
        }
        val resolved = resolveSequenceTimelineTimestampMs(
            sequenceNumber = sequenceNumber,
            fallbackNowMs = fallbackNowMs,
            requireRecentCandidate = true
        )
        if (resolved != null) {
            if (resolved <= fallbackNowMs) {
                if (ICanHealthConstants.isStaleLiveTimestamp(
                        sequenceNumber = sequenceNumber,
                        currentSequenceNumber = currentSequenceNumber,
                        resolvedMs = resolved,
                        nowMs = fallbackNowMs,
                        maxLagMs = MAX_LIVE_TIMESTAMP_LAG_MS,
                    )) {
                    // A live measurement was taken moments ago. A candidate far behind the wall
                    // clock means the persisted covered edge is skewed, and every later reading
                    // would be extrapolated from it and stored just as late.
                    Log.w(
                        TAG,
                        "Live seq=$sequenceNumber resolved to $resolved, ${(fallbackNowMs - resolved) / 60000L}min " +
                            "behind now=$fallbackNowMs; stamping it now and dropping the persisted covered edge"
                    )
                    invalidatePersistedCoveredEdge("live timestamp lags the wall clock")
                    return fallbackNowMs
                }
                return resolved
            }
            // The anchor is read a moment after `now`, so a candidate can land a few milliseconds
            // ahead of it without being wrong. Clamp that away instead of throwing a perfectly
            // good anchored timestamp back to the wall clock.
            if (resolved - fallbackNowMs <= MAX_LIVE_TIMESTAMP_FUTURE_SKEW_MS) {
                return fallbackNowMs
            }
            Log.w(
                TAG,
                "Rejecting future live timestamp seq=$sequenceNumber candidate=$resolved now=$fallbackNowMs"
            )
        }
        return fallbackNowMs
    }

    private fun resolveHistoryTimestampMs(sequenceNumber: Int, fallbackNowMs: Long): Long? {
        if (sequenceNumber < 0) {
            return null
        }
        if (historyBackfillRequested) {
            missingHistoryEdge?.takeIf { it.sequence == sequenceNumber }?.let {
                return it.timestampMs.takeIf { time -> time <= fallbackNowMs }
            }
            if (!historyRepairTransfer) {
                missingHistory[sequenceNumber]?.let {
                    return it.takeIf { time -> time <= fallbackNowMs }
                }
            }
        }
        val candidate = resolveSequenceTimelineTimestampMs(
            sequenceNumber = sequenceNumber,
            fallbackNowMs = fallbackNowMs,
            requireRecentCandidate = false
        ) ?: return null
        if (candidate <= fallbackNowMs) return candidate

        // Reconnect can return the next slot while the session clock still dates it in the
        // future. Use the same covered-edge cadence as live-gap recovery, not receipt time.
        // Limit this to an adjacent requested slot whose two timelines agree within one
        // sensor sequence minute; leave older or genuinely unanchored history to retry.
        if (!historyBackfillRequested || historyBackfillPhase != HistoryBackfillPhase.GLUCOSE ||
            historyRepairTransfer || launcherState == ICanHealthConstants.LAUNCHER_STATE_ENDED ||
            persistedCoveredSequence < 0 || persistedCoveredTimestampMs <= 0L ||
            sequenceNumber != persistedCoveredSequence + readingIntervalMinutes() ||
            sequenceNumber !in pendingGlucoseHistoryStartSequence..historyRequestedThroughSequence
        ) return null
        val projected = persistedCoveredTimestampMs + readingIntervalMs()
        return projected.takeIf { it in 1L..fallbackNowMs && candidate - it in 1L until SEQUENCE_UNIT_MS }
    }

    private fun isLiveSequence(
        sequenceNumber: Int,
        sampleTimeMs: Long,
        nowMs: Long,
        anchorSequenceNumber: Int = currentSequenceNumber,
    ): Boolean {
        if (anchorSequenceNumber >= 0) {
            return sequenceNumber >= (anchorSequenceNumber - LIVE_SEQUENCE_LAG_ALLOWANCE)
        }
        return abs(nowMs - sampleTimeMs) <= (readingIntervalMs() * 2)
    }

    private fun packGlucoseResult(glucoseMgdl: Float): Long {
        val glucoseTimesTen = (glucoseMgdl * 10f).toInt()
        val rate: Short = 0
        val alarm = 0
        return (glucoseTimesTen.toLong() and 0xFFFFFFFFL) or
            (rate.toLong() shl 32) or
            (alarm.toLong() shl 48)
    }

    private fun handleVendorAuthResponse(data: ByteArray) {
        Log.d(TAG, "Vendor response: ${data.toHexString()}")
        when {
            ICanHealthParser.isChallengeResponse(data) -> {
                val challenge = ICanHealthParser.extractChallenge(data) ?: return
                lastAuthChallenge = challenge.copyOf()
                val authKeyAscii = ICanHealthConstants.resolveBundledAuthKey(
                    resolveBundledKeySelector(),
                    vendorSoftwareVersion
                )
                val authKey = ICanHealthCrypto.keyFromASCII(authKeyAscii)
                val userId = resolveAuthUserId()
                val token = authKey?.let { ICanHealthParser.deriveAuthToken(challenge, userId, it) }
                if (token == null) {
                    hasAuthenticatedReconnectHint = false
                    Log.w(
                        TAG,
                        "Failed to derive auth token for ${challenge.toHexString()} userId=${maskAuthUserId(userId)} ${bundledKeyContext()} — continuing without vendor auth"
                    )
                    startPostAuthSetup("auth-derivation-failed")
                    return
                }
                ICanHealthParser.buildAuthTokenPacket(token)?.let {
                    enqueueOp(GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, it))
                    drainGattQueue()
                } ?: run {
                    Log.w(TAG, "Failed to build auth token packet — continuing without vendor auth")
                    startPostAuthSetup("auth-packet-build-failed")
                }
            }

            ICanHealthParser.isAuthSuccess(data) -> {
                isAuthenticated = true
                hasAuthenticatedReconnectHint = true
                shouldRequestAuthenticatedHistoryBackfill = true
                setUiStatus(UiStatusKind.AUTHENTICATED)
                handler.removeCallbacks(sensorInfoFallbackRunnable)
                ICanHealthConstants.CMD_REQUEST_SENSOR_INFO.let {
                    enqueueOp(GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, it))
                    drainGattQueue()
                    handler.postDelayed(sensorInfoFallbackRunnable, SENSOR_INFO_TIMEOUT_MS)
                }
            }

            ICanHealthParser.parseCorrectCodeResult(data) != null -> {
                // Chain bookkeeping runs on the transport handler under the same queue lock.
                val result = ICanHealthParser.parseCorrectCodeResult(data)
                val owner = mBluetoothGatt
                val pending = correctCodePendingChunk.takeIf { correctCodePendingDispatched }
                handler.post(transportTask {
                    if (owner !== mBluetoothGatt || !correctCodeChainActive || pending == null ||
                        correctCodePendingChunk !== pending) return@transportTask
                    if (result == 1) onCorrectCodeAck() else {
                        val retryFresh = !correctCodeRepairChain
                        correctCodeFactorySerial?.let { repairState.recordF2Rejection(it, SystemClock.elapsedRealtime()) }
                        Log.w(TAG, "CorrectCode rejected by sensor (result=$result); backing off")
                        resetCorrectCodeState()
                        if (retryFresh) scheduleCorrectCodeWrite()
                    }
                })
            }

            ICanHealthParser.parseStartSensorResult(data) != null -> {
                val started = ICanHealthParser.parseStartSensorResult(data) == true
                if (started) {
                    val startTimeMs = pendingStartTimeEpochMs.takeIf { it > 0L } ?: resolveStandaloneStartTimeMs()
                    pendingStartTimeEpochMs = startTimeMs
                    sessionStartEpochMs = startTimeMs
                    sensorstartmsec = startTimeMs
                    applyNativeSensorMetadata()
                    val startTimePacket = ICanHealthParser.buildSessionStartWrite(startTimeMs)
                    phase = Phase.STARTING_SENSOR
                    enqueueOp(
                        GattOp.Write(
                            ICanHealthConstants.CGM_SESSION_START_TIME,
                            startTimePacket,
                            ICanHealthConstants.CGM_SERVICE
                        )
                    )
                    enqueueOp(GattOp.Read(ICanHealthConstants.CGM_STATUS))
                    enqueueOp(GattOp.Read(ICanHealthConstants.CGM_SESSION_START_TIME))
                    drainGattQueue()
                    scheduleCorrectCodeWrite()
                } else {
                    Log.w(TAG, "Start sensor command rejected: ${data.toHexString()}")
                    // Recovery path for half-activated WARMUP state: if the sensor
                    // rejected 0x1A (e.g., already past IDLE) but still has no valid
                    // session start time, write it directly. The CGM Session Start
                    // Time characteristic (0x2AAA) is Read/Write per BT CGM spec —
                    // writing it anchors measurement timestamps so the sensor can
                    // produce valid readings once warmup completes.
                    val needsSessionStartRecovery = sessionStartEpochMs <= 0L &&
                        (launcherState == ICanHealthConstants.LAUNCHER_STATE_WARMUP ||
                            launcherState == ICanHealthConstants.LAUNCHER_STATE_RUNNING)
                    if (needsSessionStartRecovery && charSessionStart != null) {
                        val recoveryStartMs = resolveStandaloneStartTimeMs()
                        pendingStartTimeEpochMs = recoveryStartMs
                        sessionStartEpochMs = recoveryStartMs
                        sensorstartmsec = recoveryStartMs
                        applyNativeSensorMetadata()
                        Log.i(
                            TAG,
                            "Writing session start time directly to recover stuck WARMUP/RUNNING state"
                        )
                        phase = Phase.STARTING_SENSOR
                        enqueueOp(
                            GattOp.Write(
                                ICanHealthConstants.CGM_SESSION_START_TIME,
                                ICanHealthParser.buildSessionStartWrite(recoveryStartMs),
                                ICanHealthConstants.CGM_SERVICE
                            )
                        )
                        enqueueOp(GattOp.Read(ICanHealthConstants.CGM_STATUS))
                        enqueueOp(GattOp.Read(ICanHealthConstants.CGM_SESSION_START_TIME))
                        drainGattQueue()
                    } else {
                        hasAuthenticatedReconnectHint = false
                        phase = Phase.STREAMING
                        setUiStatus(UiStatusKind.CONNECTED)
                        scheduleNoDataWatchdogIfNeeded()
                    }
                }
            }

            ICanHealthParser.parseCalibrationResult(data) != null -> {
                val calibrationResult = ICanHealthParser.parseCalibrationResult(data) ?: return
                calibrationPending.onAck(calibrationWriteId, calibrationResult)
                    ?.let { settleCalibration(it) }
            }

            ICanHealthParser.parseAuthResult(data) != null -> {
                val authResult = ICanHealthParser.parseAuthResult(data) ?: return

                // Attempt userId recovery: when status == 0x02 with a non-zero
                // trailing byte, the sensor echoes back the expected userId
                // encrypted with the same auth key + challenge IV.
                val authKeyAscii = ICanHealthConstants.resolveBundledAuthKey(
                    resolveBundledKeySelector(),
                    vendorSoftwareVersion
                )
                val authKey = ICanHealthCrypto.keyFromASCII(authKeyAscii)
                val recovered = if (authKey != null) {
                    ICanHealthParser.recoverUserIdFromAuthReject(data, lastAuthChallenge, authKey)
                } else null

                if (recovered != null && authRetryCount < 1) {
                    authRetryCount++
                    recoveredAuthUserId = recovered
                    persistRecoveredUserId(recovered)
                    Log.w(
                        TAG,
                        "Auth rejected (0x${"%02X".format(authResult)}) but recovered realUserId=${maskAuthUserId(recovered)} — retrying auth"
                    )
                    // Re-request a fresh challenge with the recovered userId
                    ICanHealthConstants.CMD_REQUEST_CHALLENGE.let {
                        enqueueOp(GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, it))
                        drainGattQueue()
                    }
                } else {
                    hasAuthenticatedReconnectHint = false
                    Log.w(
                        TAG,
                        "Vendor auth rejected with code=0x${"%02X".format(authResult)} userId=${maskAuthUserId(resolveAuthUserId())} ${bundledKeyContext()} — continuing unauthenticated"
                    )
                    startPostAuthSetup("auth-failed-0x${"%02X".format(authResult)}")
                }
            }

            ICanHealthParser.isSensorInfoResponse(data) -> {
                handler.removeCallbacks(sensorInfoFallbackRunnable)
                val isCorrectCodeReadback = awaitingCorrectCodeReadback
                awaitingCorrectCodeReadback = false
                Log.i(
                    TAG,
                    "Sensor info: ${data.toHexString()} " +
                        "model=$vendorModelName sw=$vendorSoftwareVersion ${bundledKeyContext()}"
                )
                lastSensorInfoMarker = ICanHealthParser.parseSensorInfoMarker(data)
                UiRefreshBus.requestStatusRefresh()
                if (lastSensorInfoMarker != null && lastSensorInfoMarker != 0xffff) {
                    resetCorrectCodeState()
                    ICanHealthCloudCode.cancelRetry(ICanHealthConstants.normalizeOnboardingDeviceSn(onboardingDeviceSn))
                    Applic.app?.let { ICanHealthCloudStatusNotifier.clearServerUnavailable(it) }
                }
                maybeFetchVendorCalibrationCode(data)
                // A readback reports what the sensor installed; an unchanged marker must
                // not turn this one-shot verification into another provisioning chain.
                if (!isCorrectCodeReadback && lastSensorInfoMarker == 0xffff &&
                    (phase == Phase.STREAMING || phase == Phase.STARTING_SENSOR)) {
                    // This F6 arrived after the setup queue started. Otherwise the queue
                    // decides whether to ask for a standalone start before provisioning.
                    scheduleCorrectCodeWrite()
                }
                startPostAuthSetup("sensor-info")
            }

            else -> {
                if (phase == Phase.AUTH_HANDSHAKE) {
                    hasAuthenticatedReconnectHint = false
                    Log.w(TAG, "Unexpected auth response ${data.toHexString()} — continuing")
                    startPostAuthSetup("unexpected-auth-response")
                }
            }
        }
    }

    private fun resolveAuthUserId(): String {
        val source = when {
            !recoveredAuthUserId.isNullOrBlank() -> recoveredAuthUserId
            !configuredAuthUserId.isNullOrBlank() -> configuredAuthUserId
            ICanHealthConstants.DEFAULT_AUTH_USER_ID.isNotBlank() -> ICanHealthConstants.DEFAULT_AUTH_USER_ID
            !onboardingDeviceSn.isNullOrBlank() -> onboardingDeviceSn
            !rawSerialFromDevice.isNullOrBlank() -> rawSerialFromDevice
            !serialFromDevice.isNullOrBlank() -> serialFromDevice
            !SerialNumber.isBlank() && !ICanHealthConstants.isProvisionalSensorId(SerialNumber) -> SerialNumber
            !mygetDeviceName().isNullOrBlank() && ICanHealthConstants.isLikelyPersistedSensorName(mygetDeviceName()) -> mygetDeviceName()
            !mActiveDeviceAddress.isNullOrBlank() -> mActiveDeviceAddress?.replace(":", "")
            else -> null
        }
        val resolved = ICanHealthConstants.normalizeStandaloneUserId(source)
        // The head of that fallback chain is cleared by a remove-and-re-add, so the app can
        // authenticate under a different identity than last time with nothing in the log saying
        // so. Record what was chosen and everything it was chosen from.
        Log.i(
            TAG,
            "WIRE authUserId=$resolved from source=$source " +
                "(recovered=$recoveredAuthUserId configured=$configuredAuthUserId " +
                "onboarding=$onboardingDeviceSn rawSerial=$rawSerialFromDevice " +
                "serial=$serialFromDevice sensorId=$SerialNumber addr=$mActiveDeviceAddress)"
        )
        return resolved
    }

    /**
     * A sensor that answers the vendor sensor-info with the `0xFFFF` marker is fresh: it has
     * never been provisioned with the vendor `correctCode` and its RACP history will be refused
     * until that code is written. The captured regular CE path uses three F2 packets;
     * the SDK's separate F7/init branch is not established by that capture.
     *
     * The vendor phone fetches the per-sensor table from its own iot cloud right after the
     * handshake; here the same table is requested directly ([ICanHealthCloudCode]) so it is
     * available on-device for the provisioning write path. The fetch runs on its own worker,
     * is skipped without configured credentials, and never touches the BLE flow below.
     */
    private fun maybeFetchVendorCalibrationCode(sensorInfo: ByteArray) {
        if (!isAuthenticated) return
        val context = Applic.app ?: return
        val sn = ICanHealthConstants.normalizeOnboardingDeviceSn(onboardingDeviceSn)
        if (ICanHealthProvisioningPolicy.eligibility(
                ICanHealthParser.parseSensorInfoMarker(sensorInfo), sn) != ICanHealthProvisioningPolicy.Eligibility.FRESH) {
            return
        }
        val cached = ICanHealthCloudCode.cachedCode(context, sn)
        if (cached != null) return
        ICanHealthCloudCode.fetchAndCacheAsync(context, sn)
    }

    /**
     * Vendor mirror of the sensor provisioning write. The 2026-10-20 capture shows the
     * vendor phone writing the correctCode table after the sensor accepted `1A` and the
     * session start time: three `[F2 10 <16 B>]` writes ~3 s later, each one acked
     * `1C F2 01`. The challenge comes from the same session's `F3` response and the table
     * from the cloud-fetched cache ([maybeFetchVendorCalibrationCode] warms it on the
     * `F6 = 0xFFFF` marker). Dry-run arms nothing and only logs the packets.
     */
    private fun scheduleCorrectCodeWrite(repair: Boolean = false): Boolean {
        if (correctCodeChainActive || !isAuthenticated || mBluetoothGatt == null || stop || uiPaused) return false
        if (startCommandIssuedThisConnection && sessionStartEpochMs <= 0L) return false
        resetRepairStateForNewSensor()
        val context = Applic.app ?: return false
        val sn = ICanHealthConstants.normalizeOnboardingDeviceSn(onboardingDeviceSn)
        when (ICanHealthProvisioningPolicy.eligibility(lastSensorInfoMarker, sn)) {
            ICanHealthProvisioningPolicy.Eligibility.INSTALLED_TABLE -> {
                if (!repair) {
                    ICanHealthCloudStatusNotifier.clearServerUnavailable(context)
                    return false
                }
            }
            ICanHealthProvisioningPolicy.Eligibility.INVALID_FACTORY_SERIAL -> {
                Log.w(TAG, "CorrectCode needs the full 13-character factory serial; legacy connection identity is insufficient")
                setUiStatus(UiStatusKind.CUSTOM, context.getString(R.string.ican_full_box_serial_required))
                return false
            }
            ICanHealthProvisioningPolicy.Eligibility.UNKNOWN_SENSOR -> return false
            ICanHealthProvisioningPolicy.Eligibility.FRESH -> Unit
        }
        val challenge = lastAuthChallenge
        if (challenge == null || challenge.size != 4) {
            Log.i(TAG, "CorrectCode write skipped: no 4-byte session challenge")
            return false
        }
        if (negotiatedMtu < 20) {
            Log.i(TAG, "CorrectCode write skipped: MTU ${negotiatedMtu} cannot fit an 18-byte chunk")
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (correctCodeReadyAtMs == 0L) correctCodeReadyAtMs = now + CORRECT_CODE_WRITE_DELAY_MS
        val rejectionDelay = repairState.f2RejectionRemainingMs(sn, now)
        if (rejectionDelay > 0) {
            if (!repair) scheduleCorrectCodeRecheck(rejectionDelay)
            return false
        }
        // Register before checking the cache and worker state. A fetch can commit
        // between either read and its callback still belongs to this GATT/challenge.
        if (!repair && stopObservingCorrectCode == null) {
            startObservingCorrectCode(context, sn, challenge)
        }
        val fetchInFlight = ICanHealthCloudCode.isFetchInFlight(sn)
        val codeJson = ICanHealthCloudCode.cachedCode(context, sn)
        val floats = codeJson?.let { ICanHealthCloudCodeProtocol.parseProvisioningCode(it) }
        val decision = ICanCloudOfflineLadder.decide(
            cachedTable = floats,
            fetchInFlight = fetchInFlight,
            defaultTable = null,
        )
        if (decision.source == ICanCloudOfflineLadder.Source.WAIT_FETCH) {
            Log.i(
                TAG,
                "CorrectCode write deferred: cloud fetch for ${ICanHealthCloudCode.maskSn(sn)} is in flight",
            )
            scheduleCorrectCodeRecheck(CORRECT_CODE_FETCH_GRACE_MS, repair)
            return false
        }
        if (decision.table == null) {
            // No real per-SN table available (cloud unreachable or not yet fetched):
            // do NOT write the generic default table — it scales readings wrongly.
            // Preserve whatever calibration the sensor already has and tell the user.
            Log.i(
                TAG,
                "CorrectCode write skipped: no cached per-SN table for ${ICanHealthCloudCode.maskSn(sn)} — calibration pending, installed calibration preserved",
            )
            ICanHealthCloudStatusNotifier.notifyCalibrationPending(context)
            return false
        }
        // RU's F2 selector uses only the raw BLE launcher serial. The software
        // revision fallback belongs to the existing auth/measurement paths.
        val useNewKey = ICanHealthConstants.usesNewBundledCrypto(rawSerialFromDevice, softwareVersion = null)
        val chunks = ICanHealthCorrectCode.buildCorrectCodeChunks(decision.table, challenge, sn, useNewKey)
        if (chunks == null) {
            Log.w(TAG, "CorrectCode table cannot be encoded; no parameter writes scheduled")
            return false
        }
        // A real (cached or manually pushed) table landing on a sensor clears any stale
        // pending notice.
        ICanHealthCloudStatusNotifier.clearServerUnavailable(context)
        clearCorrectCodeWait()
        correctCodeChainActive = true
        correctCodeRepairChain = repair
        correctCodeFactorySerial = sn
        correctCodeChallenge = challenge.copyOf()
        correctCodeChunks = chunks
        correctCodeNextChunk = 0
        if (CORRECT_CODE_WRITE_DRY_RUN) {
            Log.i(
                TAG,
                "CorrectCode dry-run: challenge=${challenge.toHexString()} chunks=" +
                    chunks.joinToString(separator = "") { it.toHexString() }
            )
            resetCorrectCodeState()
            return false
        }
        val delayMs = (correctCodeReadyAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        Log.i(TAG, "CorrectCode write armed, first chunk in $delayMs ms (newer key=$useNewKey)")
        val start = transportTask { sendCorrectCodeChunk(0) }
        correctCodeStartRunnable = start
        handler.postDelayed(start, delayMs)
        return true
    }

    private fun startObservingCorrectCode(context: Context, sn: String, challenge: ByteArray) {
        val owner = mBluetoothGatt
        val cached = transportTask {
            if (mBluetoothGatt === owner && lastAuthChallenge === challenge &&
                ICanHealthConstants.normalizeOnboardingDeviceSn(onboardingDeviceSn) == sn) {
                scheduleCorrectCodeWrite()
            }
        }
        stopObservingCorrectCode = ICanHealthCloudCode.observeCachedCode(context, sn) { handler.post(cached) }
    }

    private fun scheduleCorrectCodeRecheck(delayMs: Long, repair: Boolean = false) {
        correctCodeRecheckRunnable?.let { handler.removeCallbacks(it) }
        lateinit var recheck: Runnable
        recheck = transportTask {
            if (correctCodeRecheckRunnable !== recheck) return@transportTask
            correctCodeRecheckRunnable = null
            scheduleCorrectCodeWrite(repair)
        }
        correctCodeRecheckRunnable = recheck
        handler.postDelayed(recheck, delayMs)
    }

    private fun clearCorrectCodeWait() {
        correctCodeRecheckRunnable?.let { handler.removeCallbacks(it) }
        correctCodeRecheckRunnable = null
        stopObservingCorrectCode?.invoke()
        stopObservingCorrectCode = null
    }

    private fun sendCorrectCodeChunk(index: Int) {
        val serial = ICanHealthConstants.normalizeOnboardingDeviceSn(onboardingDeviceSn)
        val eligibility = ICanHealthProvisioningPolicy.eligibility(lastSensorInfoMarker, serial)
        val eligibilityAllowed = eligibility == ICanHealthProvisioningPolicy.Eligibility.FRESH ||
            (correctCodeRepairChain && eligibility == ICanHealthProvisioningPolicy.Eligibility.INSTALLED_TABLE)
        if (stop || uiPaused || !isAuthenticated || !eligibilityAllowed ||
            serial != correctCodeFactorySerial || lastAuthChallenge?.contentEquals(correctCodeChallenge ?: byteArrayOf()) != true) {
            resetCorrectCodeState()
            return
        }
        val chunks = correctCodeChunks
        if (!correctCodeChainActive || chunks == null || index !in chunks.indices) {
            resetCorrectCodeState()
            return
        }
        correctCodeNextChunk = index
        correctCodePendingChunk = chunks[index]
        correctCodePendingDispatched = false
        Log.i(TAG, "CorrectCode write ${index + 1}/${chunks.size}: ${chunks[index].toHexString()}")
        val write = GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, chunks[index],
            correctCodeOwner = chunks, correctCodeIndex = index)
        if (index == chunks.lastIndex) {
            correctCodeFinalWrite = write
            correctCodeFinalAckReceived = false
        }
        enqueueOp(write)
        armCorrectCodeAckTimeout(index, CORRECT_CODE_CHUNK_GUARD_MS)
        drainGattQueue()
    }

    /**
     * The ack timer is armed twice: a loose guard when the chunk is queued (setup reads may
     * still be in flight ahead of it) and the tight window once the write actually left —
     * see [onCharacteristicWrite].
     */
    private fun armCorrectCodeAckTimeout(index: Int, timeoutMs: Long) {
        val timeout = transportTask {
            Log.w(TAG, "CorrectCode chunk ${index + 1} ack timeout — aborting the chain")
            resetCorrectCodeState()
        }
        correctCodeTimeoutRunnable?.let { handler.removeCallbacks(it) }
        correctCodeTimeoutRunnable = timeout
        handler.postDelayed(timeout, timeoutMs)
    }

    private fun onCorrectCodeAck() {
        val chunks = correctCodeChunks ?: return
        val next = correctCodeNextChunk + 1
        if (next >= chunks.size) {
            // Completion requires both the sensor's F2 ack and a successful final GATT
            // write callback, in either order. Retain the pending chunk and its timeout
            // until both arrive so failure/cancellation can still abort the chain.
            when (correctCodeFinalWrite?.completionStatus) {
                null -> {
                    correctCodeFinalAckReceived = true
                    return
                }
                BluetoothGatt.GATT_SUCCESS -> Unit
                else -> {
                    resetCorrectCodeState()
                    return
                }
            }
        }
        correctCodeTimeoutRunnable?.let { handler.removeCallbacks(it) }
        correctCodeTimeoutRunnable = null
        correctCodePendingChunk = null
        correctCodePendingDispatched = false
        if (next >= chunks.size) {
            repairState.writeCompleted(SystemClock.elapsedRealtime())
            correctCodeFactorySerial?.let { repairState.clearF2Rejection(it) }
            Log.i(
                TAG,
                "CorrectCode write complete: ${chunks.size}/${chunks.size} chunks acked" +
                    if (correctCodeRepairChain) " (repair attempt ${repairState.attemptCount()}/${ICanHealthProvisioningPolicy.MAX_REPAIR_ATTEMPTS})" else ""
            )
            resetCorrectCodeState()
            if (!stop && !uiPaused && isAuthenticated && mBluetoothGatt != null) {
                // F2 acks confirm the chunks were accepted, not the resulting F6 marker.
                // Read it through the normal queue and retain the old value until it replies.
                awaitingCorrectCodeReadback = true
                enqueueOp(GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS,
                    ICanHealthConstants.CMD_REQUEST_SENSOR_INFO))
                drainGattQueue()
            }
            return
        }
        val sendNext = transportTask { sendCorrectCodeChunk(next) }
        correctCodeStartRunnable = sendNext
        handler.postDelayed(sendNext, CORRECT_CODE_CHUNK_GAP_MS)
    }

    private fun resetCorrectCodeState() {
        awaitingCorrectCodeReadback = false
        correctCodeFinalWrite = null
        correctCodeFinalAckReceived = false
        correctCodeStartRunnable?.let { handler.removeCallbacks(it) }
        correctCodeStartRunnable = null
        correctCodeTimeoutRunnable?.let { handler.removeCallbacks(it) }
        correctCodeTimeoutRunnable = null
        clearCorrectCodeWait()
        correctCodeReadyAtMs = 0L
        // An aborted chain must not leave its queued (not yet sent) chunk in the GATT
        // queue — it would go on air later with nobody listening for the ack.
        correctCodePendingChunk?.let { pending ->
            gattQueue.removeAll {
                it is GattOp.Write &&
                    it.charUuid == ICanHealthConstants.CGM_SPECIFIC_OPS &&
                    it.data.contentEquals(pending)
            }
        }
        correctCodePendingChunk = null
        correctCodePendingDispatched = false
        correctCodeChunks = null
        correctCodeFactorySerial = null
        correctCodeChallenge = null
        correctCodeNextChunk = 0
        correctCodeChainActive = false
        correctCodeRepairChain = false
    }

    private fun clearPendingCalibration() {
        calibrationAckTimeout?.let { handler.removeCallbacks(it) }
        calibrationAckTimeout = null
        calibrationPending.clear()
        calibrationWrite = null
        calibrationWriteId = -1L
    }

    private fun settleCalibration(settlement: ICanHealthCalibrationPending.Settlement) {
        if (settlement.code == 0x01) {
            lastCeCalibrationCount = (lastCeCalibrationCount + 1).coerceAtMost(4)
            if (settlement.writeSucceeded) {
                val started = settlement.result
                // l0.b persists the result when caliK changed or adjustment is still active.
                if (started.caliK != started.calikM || started.caliAdjustBool) {
                    ICanHealthCalibrationStore.save(Applic.app, SerialNumber, started)
                }
            }
            Log.i(TAG, "Sensor calibration accepted")
        } else {
            Log.w(TAG, "Sensor calibration rejected with code=0x${"%02X".format(settlement.code)}")
        }
    }

    private fun armCalibrationAckTimeout(id: Long, timeoutMs: Long) {
        calibrationAckTimeout?.let { handler.removeCallbacks(it) }
        val timeout = Runnable {
            if (calibrationPending.isCurrent(id)) {
                Log.w(TAG, "Calibration ack timeout — dropping pending result")
                clearPendingCalibration()
            }
        }
        calibrationAckTimeout = timeout
        handler.postDelayed(timeout, timeoutMs)
    }

    /** Reconnects preserve the budget; changing sensor identity does not. */
    private fun resetRepairStateForNewSensor() {
        if (repairState.selectSensor(SerialNumber)) repairExhaustedLogged = false
    }

    private fun trackCounterProgress(observedSequence: Int) {
        resetRepairStateForNewSensor()
        val previousAttempts = repairState.attemptCount()
        if (repairState.observeSequence(observedSequence, SystemClock.elapsedRealtime())) {
            if (previousAttempts > 0) {
                Log.i(TAG, "CorrectCode repair: production resumed after $previousAttempts attempt(s)")
            }
            repairExhaustedLogged = false
        }
    }

    private fun provisioningRepairDecision(): ICanHealthProvisioningPolicy.RepairDecision =
        repairState.decision(lastSensorInfoMarker, canUseHistoryPastEndedStatusCap(), SystemClock.elapsedRealtime())

    private fun maybeRepairUnresponsiveProvisioning() {
        if (correctCodeChainActive || !isAuthenticated) return
        if (currentSequenceNumber < readingIntervalMinutes()) return
        when (provisioningRepairDecision()) {
            ICanHealthProvisioningPolicy.RepairDecision.RETRY -> scheduleCorrectCodeWrite(repair = true)
            ICanHealthProvisioningPolicy.RepairDecision.EXHAUSTED -> {
                if (!repairExhaustedLogged) {
                    repairExhaustedLogged = true
                    Log.w(
                        TAG,
                        "CorrectCode repair exhausted after ${repairState.attemptCount()} attempt(s); " +
                            "counter still at seq=$currentSequenceNumber — the sensor is not producing"
                    )
                }
            }
            ICanHealthProvisioningPolicy.RepairDecision.NONE -> Unit
        }
    }

    private fun enqueuePreAuthReads() {
        if (isAwaitingBindingIdentity() || serialFromDevice.isNullOrBlank()) {
            disService?.getCharacteristic(ICanHealthConstants.SERIAL_NUMBER)?.let {
                enqueueOp(GattOp.Read(ICanHealthConstants.SERIAL_NUMBER, ICanHealthConstants.DEVICE_INFO_SERVICE))
            }
        }
        if (vendorSoftwareVersion.isBlank()) {
            disService?.getCharacteristic(ICanHealthConstants.SOFTWARE_REVISION)?.let {
                enqueueOp(GattOp.Read(ICanHealthConstants.SOFTWARE_REVISION, ICanHealthConstants.DEVICE_INFO_SERVICE))
            }
        }
        // Both are readable on every unit seen so far and neither has ever been read. CGM Feature
        // states which optional CGM behaviours the sensor implements; Session Run Time is the
        // sensor's own statement of how long it means to last, which beats inferring it.
        enqueueOptionalTelemetry(cgmService, ICanHealthConstants.CGM_FEATURE)
        enqueueOptionalTelemetry(cgmService, ICanHealthConstants.CGM_SESSION_RUN_TIME)
    }

    private fun enqueueOptionalTelemetry(service: BluetoothGattService?, uuid: UUID) {
        if (service?.getCharacteristic(uuid) != null && uuid !in timedOutTelemetry) {
            enqueueOp(GattOp.Read(uuid, service.uuid, optionalTelemetry = true))
        }
    }

    private fun handleRacpResponse(data: ByteArray) {
        if (temperatureProbeActive) {
            val result = ICanHealthParser.parseRacpResultCode(data)
            when (result) {
                ICanHealthConstants.RACP_RESULT_SUCCESS, ICanHealthConstants.RACP_RESULT_NO_DATA ->
                    finishTemperatureProbe("completed result=$result")
                ICanHealthConstants.RACP_RESULT_NOT_SUPPORTED, ICanHealthConstants.RACP_RESULT_FAILED -> {
                    temperatureProbeNextAt = SystemClock.elapsedRealtime() + 6L * 60L * 60L * 1000L
                    finishTemperatureProbe("refused result=$result")
                    if (shouldRequestAuthenticatedHistoryBackfill) handler.post(historyRetryRunnable)
                }
            }
            return
        }
        // Keep the raw bytes and the device identity on every RACP outcome: a
        // history failure on an unseen firmware is otherwise undebuggable.
        val racpContext =
            "racp=${data.toHexString()} phase=${historyBackfillPhase.name} ${bundledKeyContext()}" +
                " model=$vendorModelName sw=$vendorSoftwareVersion"
        if (!historyBackfillRequested) {
            Log.d(TAG, "Ignoring RACP indication without an active transfer ($racpContext)")
            return
        }
        when (val result = ICanHealthParser.parseRacpResultCode(data)) {
            ICanHealthConstants.RACP_RESULT_SUCCESS, ICanHealthConstants.RACP_RESULT_NO_DATA -> {
                if (!useModernGlucoseHistoryCommand && legacyRefusalProbeRetryAtMs > 0L) preferLegacyHistory = true
                if (result == ICanHealthConstants.RACP_RESULT_NO_DATA) {
                    finishHistoryTransfer("no data ($racpContext)", terminal = true)
                    if (historyAttemptAwaitingStorage?.initial == true) initialHistoryPullPending = false
                } else {
                    finishHistoryTransfer("completed ($racpContext)", terminal = !sawUnsupportedSnHistoryBatch)
                }
            }
            ICanHealthConstants.RACP_RESULT_NOT_SUPPORTED, ICanHealthConstants.RACP_RESULT_FAILED -> {
                val unsupported = result == ICanHealthConstants.RACP_RESULT_NOT_SUPPORTED
                val now = SystemClock.elapsedRealtime()
                if (useModernGlucoseHistoryCommand && historyImport.incomingCount == 0 &&
                    (unsupported || now >= legacyRefusalProbeRetryAtMs)
                ) {
                    // Older t3/t6 firmware can use FAILED for a modern command. Probe the
                    // same offset once, with a slow cooldown across reconnects so a
                    // temporarily unavailable legacy family can still be discovered.
                    legacyRefusalProbeRetryAtMs = now + HISTORY_LEGACY_PROBE_COOLDOWN_MS
                    if (unsupported) preferLegacyHistory = true
                    useModernGlucoseHistoryCommand = false
                    if (beginHistoryBackfillPhase(HistoryBackfillPhase.GLUCOSE, "legacy command after $racpContext")) {
                        return
                    }
                }
                val rejection = if (unsupported) "unsupported command" else "sensor refused"
                finishHistoryTransfer("$rejection ($racpContext)", HISTORY_REFUSED_COOLDOWN_MS)
            }
            else -> Log.d(TAG, "RACP response: ${data.toHexString()}")
        }
    }

    private fun startPostAuthSetup(reason: String) {
        if (postAuthSetupStarted) {
            return
        }
        Log.i(TAG, "Starting post-auth setup ($reason)")
        handler.removeCallbacks(sensorInfoFallbackRunnable)
        postAuthSetupStarted = true
        phase = Phase.POST_AUTH_SETUP
        setUiStatus(UiStatusKind.CONFIGURING)

        charMeasurement?.let { enqueueOp(GattOp.EnableNotify(ICanHealthConstants.CGM_MEASUREMENT)) }
        enqueueOptionalTelemetry(mBluetoothGatt?.getService(ICanHealthConstants.BATTERY_SERVICE), ICanHealthConstants.BATTERY_LEVEL)
        if (vendorManufacturer.isBlank()) enqueueOptionalTelemetry(disService, ICanHealthConstants.MANUFACTURER_NAME)
        if (vendorHardwareRevision.isBlank()) enqueueOptionalTelemetry(disService, ICanHealthConstants.HARDWARE_REVISION)
        if (isAuthenticated) {
            charRacp?.let { enqueueOp(GattOp.EnableIndicate(ICanHealthConstants.RACP)) }
        }
        val refreshStaticInfo = shouldRefreshStaticDeviceInfo()
        val refreshSessionInfo = shouldRefreshSessionMetadata()
        if (!refreshStaticInfo && !refreshSessionInfo) {
            Log.d(TAG, "Using cached iCan metadata on reconnect; status probe remains independent of history")
        }
        if (refreshStaticInfo) {
            disService?.getCharacteristic(ICanHealthConstants.MODEL_NUMBER)?.let {
                enqueueOp(GattOp.Read(ICanHealthConstants.MODEL_NUMBER, ICanHealthConstants.DEVICE_INFO_SERVICE))
            }
            disService?.getCharacteristic(ICanHealthConstants.SERIAL_NUMBER)?.let {
                enqueueOp(GattOp.Read(ICanHealthConstants.SERIAL_NUMBER, ICanHealthConstants.DEVICE_INFO_SERVICE))
            }
            disService?.getCharacteristic(ICanHealthConstants.FIRMWARE_REVISION)?.let {
                enqueueOp(GattOp.Read(ICanHealthConstants.FIRMWARE_REVISION, ICanHealthConstants.DEVICE_INFO_SERVICE))
            }
            disService?.getCharacteristic(ICanHealthConstants.SOFTWARE_REVISION)?.let {
                enqueueOp(GattOp.Read(ICanHealthConstants.SOFTWARE_REVISION, ICanHealthConstants.DEVICE_INFO_SERVICE))
            }
        }
        resetRepairStateForNewSensor()
        // Backfill can already be satisfied (or suppressed) while a sensor stops producing.
        // Probe from this callback-owned setup path independently of that history state.
        // The no-data watchdog reconnects silent streaming sessions; fast reconnect loops
        // request at most one additional status probe per minute, plus one bounded probe when
        // a reconnect lands after a missed measurement window.
        val missedWindowAt = latestMissedReadingWindowElapsedMs(SystemClock.elapsedRealtime())
        if (refreshSessionInfo || (isAuthenticated &&
            (repairState.statusProbeDue(SystemClock.elapsedRealtime()) ||
                repairState.statusProbeDueForMissedWindow(missedWindowAt)))
        ) {
            charStatus?.let {
                repairState.statusProbeRequested(SystemClock.elapsedRealtime())
                enqueueOp(GattOp.Read(ICanHealthConstants.CGM_STATUS))
            }
        }
        if (refreshSessionInfo) {
            charSessionStart?.let { enqueueOp(GattOp.Read(ICanHealthConstants.CGM_SESSION_START_TIME)) }
        }
        drainGattQueue()
        maybeHandleQueueDrained()
    }

    private fun resolveAutomaticGlucoseHistoryStartSequence(): Int? {
        val nowMs = System.currentTimeMillis()
        val now = SystemClock.elapsedRealtime()
        val readingInterval = readingIntervalMinutes()
        if (canUseHistoryPastEndedStatusCap()) {
            return resolveCappedEndedHistoryStartSequence(nowMs, readingInterval)?.takeIf { historySlotDue(it, now) }
        }
        val anchorTimeMs = resolveSequenceAnchorTimeMs(nowMs, refreshTail = false)
        val persistedTailSequence = estimatePersistedTailSequence(anchorTimeMs)
        val latestKnownSequence = maxOf(lastHandledLiveSequence, storedHistoryTailSequence, persistedTailSequence ?: -1)
        val tail = ICanHealthHistoryPolicy.automaticGlucoseHistoryStartSequence(
            readingInterval, currentSequenceNumber, latestKnownSequence, null,
        )
        val candidates = missingHistory.keys.asSequence() + unanchoredDeferredSlots.asSequence() +
            sequenceOf(
                readingInterval.takeIf { initialHistoryPullPending },
                missingHistoryEdge?.sequence,
                tail,
            ).filterNotNull()
        return ICanHealthHistoryPolicy.dueRecoveryStart(candidates, readingInterval, currentSequenceNumber) {
            historySlotDue(it, now)
        }
    }

    private fun historySlotDue(sequence: Int, now: Long): Boolean =
        now >= (historySlotRetries[sequence]?.atMs ?: 0L)

    private fun deferHistorySlot(sequence: Int, now: Long, unanchored: Boolean = false) {
        val previous = historySlotRetries[sequence]
        if (previous != null && previous.atMs > now) return
        val failures = ((previous?.failures ?: 0) + 1).coerceAtMost(7)
        val delay = ICanHealthHistoryPolicy.slotRetryDelayMs(sequence, currentSequenceNumber, failures, unanchored)
        historySlotRetries[sequence] = HistorySlotRetry(failures, now + delay)
    }

    private fun startHistoryCoverageQuery(owner: BluetoothGatt) {
        if (historyCoverageQuery != null) return
        val nowMs = System.currentTimeMillis()
        val interval = readingIntervalMinutes()
        val anchor = resolveSequenceAnchorTimeMs(nowMs, refreshTail = false)
        val capped = canUseHistoryPastEndedStatusCap()
        if (!capped && anchor <= 0L) {
            scheduleHistoryCheck(SystemClock.elapsedRealtime() + HISTORY_TRANSPORT_COOLDOWN_MS)
            return
        }
        val anchorSequence = persistedCoveredSequence.takeIf {
            it >= interval && isPlausibleHistoryAnchor(persistedCoveredTimestampMs, anchor)
        } ?: currentSequenceNumber
        val cadenceAnchor = if (anchorSequence == persistedCoveredSequence) persistedCoveredTimestampMs else anchor
        val start = (cadenceAnchor - anchorSequence * SEQUENCE_UNIT_MS).coerceAtLeast(1L)
        val justDelivered = persistedCoveredSequence == lastHandledLiveSequence && lastGlucoseReceiptRealtimeMs > 0L &&
            nowMs - lastGlucoseReceiptRealtimeMs < readingIntervalMs()
        val edge = if (!capped && !justDelivered && persistedCoveredSequence in interval..currentSequenceNumber &&
            isPlausibleHistoryAnchor(persistedCoveredTimestampMs, anchor)
        ) MissingHistoryEdge(persistedCoveredSequence, persistedCoveredTimestampMs) else null
        val earlyRowsWindow = if (!capped && !Applic.isWearable && sessionStartEpochMs > 0L) {
            (sessionStartEpochMs + readingIntervalMs()..start - MAX_SESSION_TIMELINE_SEQUENCE_DRIFT_MS)
                .takeUnless { it.isEmpty() }
        } else null
        // A plausible persisted edge and a valid session clock establish two
        // known phases. Don't accept arbitrary >1-minute-off-grid storage rows.
        val alternatePhaseOffsetMs = if (interval >= 3 && !capped && !historyRepairTransfer &&
            launcherState != ICanHealthConstants.LAUNCHER_STATE_ENDED &&
            anchorSequence == persistedCoveredSequence && anchorSequence in interval..currentSequenceNumber &&
            sessionTimelineMatchesSequenceCounter(nowMs)
        ) ICanHealthHistoryPolicy.sparseAlternatePhaseOffsetMs(
            interval, sessionStartEpochMs + anchorSequence * SEQUENCE_UNIT_MS, cadenceAnchor,
        ) else 0L
        // The other phase may hold the current sequence just past its minute.
        val coverageEndSlackMs = if (alternatePhaseOffsetMs > 0L) ICanHealthHistoryPolicy.SPARSE_PHASE_TOLERANCE_MS
            else SEQUENCE_UNIT_MS - 1
        val query = HistoryCoverageQuery(
            owner, SerialNumber, interval, currentSequenceNumber, anchorSequence, cadenceAnchor, alternatePhaseOffsetMs, start,
            anchor + coverageEndSlackMs, edge, legacySkewedEdgeTimestampMs, earlyRowsWindow, capped,
            !capped && firstLiveHistoryMinutes != null &&
                (persistedCoveredSequence < interval ||
                    firstLiveHistoryMinutes?.contains(persistedCoveredTimestampMs / SEQUENCE_UNIT_MS) == true),
        )
        historyCoverageQuery = query
        // Reads and reconciliation calculations run without the manager lock. GATT callbacks
        // can continue delivering live samples and can retire this query on disconnect.
        historyWorker.post { readHistoryCoverage(query) }
    }

    private fun readHistoryCoverage(query: HistoryCoverageQuery) {
        if (historyCoverageQuery !== query || query.owner !== mBluetoothGatt || stop || uiPaused) return
        val latest = if (query.capped || query.edge == null) {
            HistorySyncAccess.getLatestTimestampForSensor(query.sensorId)
        } else 0L
        val timestamps = if (query.capped) LongArray(0) else
            storedHistoryTimestamps(query.startMs, query.endMs, query.sensorId)
        val deleted = when {
            query.capped || Applic.isWearable || timestamps == null -> LongArray(0)
            else -> HistoryRepositoryAccess.getDeletedHistoryTimestampsForSensorOrNull(
                query.sensorId, query.startMs, query.endMs,
            )
        }
        val storedSequences = if (timestamps == null) emptyList() else ICanHealthHistoryPolicy.storedSequencesOnCadence(
            timestamps, query.anchorSequence, query.anchorTimeMs, query.interval, query.sequence, query.alternatePhaseOffsetMs,
        )
        val restored = if (timestamps == null || deleted == null) emptyMap() else
            ICanHealthHistoryPolicy.missingStoredReadings(
                storedSequences, timestamps, deleted, query.anchorSequence, query.anchorTimeMs, query.interval, query.alternatePhaseOffsetMs,
            )
        val covered = if (timestamps == null || deleted == null) HashSet() else
            (timestamps.asSequence() + deleted.asSequence()).map { it / SEQUENCE_UNIT_MS }.toHashSet()
        // Use the same coverage definition for requests as for import skipping.
        // On sparse sensors a stored/deleted sample on the other minute phase
        // can cover this sequence even though its exact minute is empty.
        val coveredSequences: Set<Int> = if (query.interval >= 3 && timestamps != null && deleted != null) {
            (storedSequences + ICanHealthHistoryPolicy.storedSequencesOnCadence(
                deleted, query.anchorSequence, query.anchorTimeMs, query.interval, query.sequence, query.alternatePhaseOffsetMs,
            )).toHashSet()
        } else emptySet()
        // An explicitly tracked gap has its own timestamp. A later live anchor can
        // map an earlier stored reading to this sequence without covering that gap.
        val sparseEvidence = if (query.interval >= 3 && timestamps != null && deleted != null) {
            (timestamps + deleted).apply { sort() }
        } else LongArray(0)
        fun hasAlternatePhaseEvidence(sequence: Int, timestamp: Long): Boolean {
            val alternate = query.alternatePhaseOffsetMs
            val slack = if (alternate != 0L) ICanHealthHistoryPolicy.SPARSE_PHASE_TOLERANCE_MS
                else SEQUENCE_UNIT_MS - 1
            val lower = timestamp - slack
            var index = sparseEvidence.binarySearch(lower).let { if (it >= 0) it else -it - 1 }
            val expected = query.anchorTimeMs + (sequence.toLong() - query.anchorSequence) * SEQUENCE_UNIT_MS
            while (index < sparseEvidence.size && sparseEvidence[index] <= timestamp + slack) {
                val candidate = sparseEvidence[index++]
                if (abs(candidate - timestamp) < SEQUENCE_UNIT_MS ||
                    ICanHealthHistoryPolicy.matchesSparsePhase(timestamp, expected, alternate) &&
                    ICanHealthHistoryPolicy.matchesSparsePhase(candidate, expected, alternate)
                ) return true
            }
            return false
        }
        val missingEdge = query.edge?.takeIf { edge ->
            if (hasAlternatePhaseEvidence(edge.sequence, edge.timestampMs)) return@takeIf false
            val minute = edge.timestampMs / SEQUENCE_UNIT_MS * SEQUENCE_UNIT_MS
            val stored = storedHistoryTimestamps(minute, minute + SEQUENCE_UNIT_MS - 1, query.sensorId)
            stored?.isEmpty() == true && (Applic.isWearable ||
                HistoryRepositoryAccess.isMinuteDeletedByUserOrNull(query.sensorId, edge.timestampMs) == false)
        }
        val legacyReason = legacySkewEvidence(query)

        synchronized(this) {
            if (historyCoverageQuery !== query) return
            historyCoverageQuery = null
            if (query.owner !== mBluetoothGatt || query.sensorId != SerialNumber || stop || uiPaused) return
            if (currentSequenceNumber < query.sequence || query.interval != readingIntervalMinutes() ||
                query.capped != canUseHistoryPastEndedStatusCap()
            ) {
                requestHistoryBackfill()
                return
            }
            updatePersistedHistoryTailTimestamp(latest)
            historyCoverageChecked = timestamps != null && deleted != null
            if (historyCoverageChecked) {
                firstLiveHistoryMinutes?.let { liveMinutes ->
                    if (query.initialPullCandidate &&
                        timestamps?.all { it / SEQUENCE_UNIT_MS in liveMinutes } == true &&
                        (latest <= 0L || latest / SEQUENCE_UNIT_MS in liveMinutes)
                    ) {
                        // Live rows from setup or this scan cannot establish prior coverage.
                        initialHistoryPullPending = true
                    }
                    firstLiveHistoryMinutes = null
                }
                coveredHistoryMinutes = covered
                coveredHistorySequences = coveredSequences
                // Clear any retry state for the formerly missing persisted edge.
                query.edge?.takeIf { hasAlternatePhaseEvidence(it.sequence, it.timestampMs) }?.sequence?.let {
                    historySlotRetries.remove(it)
                    unanchoredDeferredSlots.remove(it)
                }
                storedHistoryTailSequence = storedSequences.lastOrNull() ?: -1
                if (unanchoredDeferredSlots.isNotEmpty()) {
                    for (sequence in storedSequences) {
                        if (unanchoredDeferredSlots.remove(sequence)) historySlotRetries.remove(sequence)
                    }
                }
                missingHistory.entries.removeAll { (sequence, timestamp) ->
                    if (timestamp / SEQUENCE_UNIT_MS !in covered && !hasAlternatePhaseEvidence(sequence, timestamp)) false
                    else {
                        historySlotRetries.remove(sequence)
                        unanchoredDeferredSlots.remove(sequence)
                        true
                    }
                }
                restored.forEach { (sequence, timestamp) ->
                    if (sequence !in coveredSequences) missingHistory.putIfAbsent(sequence, timestamp)
                }
                if (restored.isNotEmpty()) Log.i(TAG, "Found ${restored.size} missing iCan records in stored history")
            }
            missingHistoryEdge = missingEdge
            if (missingEdge != null) {
                Log.w(TAG, "Re-requesting unstored iCan edge seq=${missingEdge.sequence} at ${missingEdge.timestampMs}")
            }
            if (legacyReason != null) confirmLegacyTimezoneRepair(legacyReason)
            maybeStartHistoryBackfill()
            restoreStreamingPriority("history coverage decided")
        }
    }

    private fun storedHistoryTimestamps(startMs: Long, endMs: Long, sensorId: String = SerialNumber): LongArray? {
        if (!Applic.isWearable) {
            return HistorySyncAccess.getHistoryTimestampsForSensorOrNull(sensorId, startMs, endMs)
        }
        return runCatching {
            val name = resolveExistingNativeSensorName(sensorId) ?: return@runCatching LongArray(0)
            // The native API uses an exclusive lower bound; empty means no samples.
            val history = Natives.getGlucoseHistoryForSensor(name, (startMs / 1000L - 1).coerceAtLeast(0L))
                ?: return@runCatching LongArray(0)
            history.indices.step(3).asSequence()
                .filter { it + 2 < history.size && history[it + 1] > 0L }
                .map { history[it] * 1000L }.filter { it in startMs..endMs }.toList().toLongArray()
        }.getOrNull()
    }

    private fun resolveCappedEndedHistoryStartSequence(nowMs: Long, readingInterval: Int): Int? {
        val capSequence = currentSequenceNumber.coerceAtLeast(readingInterval)
        val latestTailTimestamp = persistedHistoryTailTimestampMs
        if (latestTailTimestamp <= 0L) {
            Log.i(TAG, "Requesting capped iCan glucose history from first slot; no persisted tail is available")
            return readingInterval
        }

        if (ICanHealthConstants.hasCompleteEndedStatusHistory(
                sessionStartEpochMs = sessionStartEpochMs,
                sequenceNumber = currentSequenceNumber,
                tailTimestampMs = latestTailTimestamp,
                toleranceMs = MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS
            )
        ) {
            Log.i(
                TAG,
                "Skipping capped iCan history read; persisted tail already reaches observed ended status " +
                    "(tail=$latestTailTimestamp end=${observedEndedStatusEndMs(sessionStartEpochMs)})"
            )
            return null
        }

        val intervalMs = readingIntervalMs()
        val historyAnchorMs = observedEndedStatusEndMs(sessionStartEpochMs) ?: nowMs
        val elapsedMs = historyAnchorMs - latestTailTimestamp
        if (elapsedMs < intervalMs - MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS) {
            Log.d(
                TAG,
                "Skipping capped iCan history read; latest tail is still current (tail=$latestTailTimestamp now=$nowMs)"
            )
            return null
        }

        val missedIntervals = ((elapsedMs.coerceAtLeast(0L) + intervalMs - 1L) / intervalMs)
            .coerceAtLeast(1L)
            .toInt()
        val startSequence = (capSequence - (missedIntervals + 1) * readingInterval)
            .coerceAtLeast(readingInterval)
        Log.i(
            TAG,
            "Requesting capped iCan history window from seq=$startSequence " +
                "(cap=$capSequence tail=$latestTailTimestamp anchor=$historyAnchorMs now=$nowMs)"
        )
        return startSequence
    }

    private fun beginHistoryBackfillPhase(phase: HistoryBackfillPhase, reason: String): Boolean {
        val racpCharacteristic = charRacp ?: return false
        val startSequence = pendingGlucoseHistoryStartSequence
        if (currentSequenceNumber < startSequence && !canUseHistoryPastEndedStatusCap()) return false
        val command = ICanHealthConstants.buildRacpReportFromGlucose(startSequence, useModernGlucoseHistoryCommand)
        resetHistoryTransferProgress()
        historyBackfillRequested = true
        historyBackfillPhase = phase
        sawUnsupportedSnHistoryBatch = false
        lastHistorySyncStatusBucket = -1
        glucoseHistoryImportedRecordCount = 0
        historyImport.discardIncoming()
        historyStartedAtMs = SystemClock.elapsedRealtime()
        historyRequestedThroughSequence = currentSequenceNumber
        val range = startSequence..historyRequestedThroughSequence
        historyRequestedMissing = (missingHistory.keys.asSequence() + unanchoredDeferredSlots.asSequence() +
            sequenceOf(missingHistoryEdge?.sequence).filterNotNull()).filterTo(HashSet()) { it in range }
        handler.removeCallbacks(historyTimeoutRunnable)
        handler.postDelayed(historyTimeoutRunnable, HISTORY_IDLE_TIMEOUT_MS)
        setUiStatus(UiStatusKind.SYNCING)
        handler.removeCallbacks(setupPriorityTimeout)
        requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH, "glucose history")
        val family = if (useModernGlucoseHistoryCommand) "F1" else "01"
        Log.i(TAG, "Requesting glucose history seq=$startSequence current=$currentSequenceNumber family=$family ($reason)")
        enqueueOp(GattOp.Write(racpCharacteristic.uuid, command))
        drainGattQueue()
        return true
    }

    private fun finishHistoryTransfer(
        outcome: String,
        cooldownMs: Long? = null,
        importRecords: Boolean = true,
        terminal: Boolean = false,
    ) {
        if (!historyBackfillRequested) return
        val now = SystemClock.elapsedRealtime()
        val repair = historyRepairTransfer
        val incoming = historyImport.incomingCount
        val decoded = synchronized(decodedHistorySequences) { decodedHistorySequences.cardinality() }
        val received = historyDecodedRecordCount
        val unanchored = if (importRecords) historyUnanchoredSequences.toSet() else emptySet()
        historyUnanchoredSequences.clear()
        historyBackfillRequested = false
        historyBackfillPhase = HistoryBackfillPhase.NONE
        handler.removeCallbacks(historyTimeoutRunnable)
        if (importRecords) {
            val start = pendingGlucoseHistoryStartSequence
            historyAttemptAwaitingStorage = HistoryAttempt(
                start, historyRequestedThroughSequence,
                !repair && initialHistoryPullPending && start == readingIntervalMinutes(), repair,
                historyRequestedMissing.toMutableSet().also { if (start > 0) it.add(start) },
                now, terminal, cooldownMs ?: HISTORY_REFUSED_COOLDOWN_MS.takeIf {
                    sawUnsupportedSnHistoryBatch && incoming == 0
                },
                unanchored,
            )
            historyImport.completeTransfer()
            restoreStreamingPriority("history finished")
            historyWorker.post(historyPersistRetryRunnable)
        } else {
            historyImport.discardIncoming()
            if (!repair) {
                historyRetryAtMs = now + (cooldownMs ?: HISTORY_TRANSPORT_COOLDOWN_MS)
            }
        }
        historyRepairTransfer = false
        if (phase == Phase.STREAMING) setUiStatus(UiStatusKind.CONNECTED)

        shouldRequestAuthenticatedHistoryBackfill = true
        Log.i(TAG, "iCan history $outcome seq=$pendingGlucoseHistoryStartSequence durationMs=${now - historyStartedAtMs} " +
            "payloads=$historyPayloadCount undecodedPayloads=$historyUndecodedPayloadCount " +
            "decoded=$received unique=$decoded discarded=${(received - incoming).coerceAtLeast(0)} " +
            "eligible=$incoming waitingForStorage=${historyImport.hasUnsaved()} remaining=${missingHistorySummary()}")
    }

    private fun missingHistorySummary(): String {
        if (missingHistory.isEmpty()) return "none"
        val ranges = ArrayList<String>(4)
        val interval = readingIntervalMinutes()
        var start = missingHistory.firstKey()
        var end = start
        for (next in missingHistory.tailMap(start, false).keys) {
            if (next != end + interval) {
                ranges += if (start == end) "$start" else "$start-$end"
                if (ranges.size == 4) break
                start = next
            }
            end = next
        }
        if (ranges.size < 4) ranges += if (start == end) "$start" else "$start-$end"
        return "${missingHistory.size} slot(s) starting at ${ranges.joinToString()}"
    }

    private fun interruptHistoryTransfer(reason: String) {
        finishHistoryTransfer(reason, HISTORY_TRANSPORT_COOLDOWN_MS, importRecords = false)
        handler.removeCallbacks(historyTimeoutRunnable)
    }

    private fun persistUnsavedHistory() {
        var repairOutcome: HistoryReplaceOutcome? = null
        var storedRecords = emptyList<ICanHealthHistoryReading>()
        var exhausted = emptyList<ICanHealthHistoryReading>()
        var savedCount = 0
        val recovered = ArrayList<ICanHealthHistoryReading>()
        historyImport.persistPartial(
            write = { batch ->
                storeHistoryBatch(batch.records, abandonRefused = Applic.isWearable &&
                    historyImport.consecutiveFailures >= WEAR_HISTORY_WRITE_ATTEMPTS - 1
                ) { records, outcome, refused ->
                    storedRecords = records
                    repairOutcome = outcome
                    exhausted = refused
                }
            },
            onPersisted = { batch ->
                // Room, native mirroring/rebuild and repair prefs run outside the GATT monitor.
                // The importer still pins the sensor until the result has been published.
                if (storedRecords.isNotEmpty()) onHistoryBatchStored(storedRecords, repairOutcome)
                synchronized(this) {
                    val attempt = historyAttemptAwaitingStorage
                    val abandonedSequences = exhausted.mapTo(HashSet()) { it.sequenceNumber }
                    for (record in batch.records) {
                        val sequence = record.sequenceNumber
                        if (sequence in abandonedSequences) {
                            missingHistory.putIfAbsent(sequence, record.timestampMs)
                            deferHistorySlot(sequence, SystemClock.elapsedRealtime())
                        } else {
                            coveredHistoryMinutes.add(record.timestampMs / SEQUENCE_UNIT_MS)
                            missingHistory.remove(sequence)
                            historySlotRetries.remove(sequence)
                            unanchoredDeferredSlots.remove(sequence)
                            if (missingHistoryEdge?.sequence == sequence) missingHistoryEdge = null
                        }
                        attempt?.missing?.remove(sequence)
                    }
                    if (storedRecords.isNotEmpty()) {
                        val last = storedRecords.last()
                        updatePersistedHistoryTailTimestamp(last.timestampMs)
                        rememberCoveredEdge(last.sequenceNumber, last.timestampMs, sync = false)
                        glucoseHistoryImportedRecordCount += storedRecords.size
                        historyCoverageChecked = false
                        if (attempt != null) {
                            attempt.storedCount += storedRecords.size
                            if (attempt.initial && attempt.terminal && storedRecords.any {
                                it.sequenceNumber < attempt.through || it.sequenceNumber == attempt.start
                            }) initialHistoryPullPending = false
                        }
                    }
                }
                savedCount += storedRecords.size
                if (repairOutcome == null) recovered.addAll(storedRecords)
                Log.i(TAG, "iCan history storage stored=${storedRecords.size} settled=${batch.records.size} " +
                    "nativeRefused=${exhausted.size} localRetry=${batch.isRetry}")
            },
        )
        // Outside the GATT monitor: the alert runtime takes its own lock.
        publishRecoveredCurrentReading(recovered)
        if (savedCount > 0) {
            if (hasObservedLiveMeasurement()) {
                scheduleForegroundNotificationRefresh()
            }
            UiRefreshBus.requestDataRefresh()
        }
        synchronized(this) {
            val attempt = historyAttemptAwaitingStorage
            if (attempt != null && !historyImport.hasUnsaved()) {
                val coveredEdge = maxOf(lastHandledLiveSequence, persistedCoveredSequence, storedHistoryTailSequence)
                val unanchoredInRange = if (attempt.terminal && !attempt.repair && attempt.cooldownMs == null) {
                    attempt.unanchored.filterTo(HashSet()) { seq ->
                        seq in attempt.start..attempt.through &&
                            (seq > coveredEdge || seq in missingHistory || seq == missingHistoryEdge?.sequence)
                    }
                } else emptySet()
                if (!attempt.repair) {
                    historyRetryAtMs = attempt.cooldownMs?.let { attempt.completedAtMs + it } ?: 0L
                    if (attempt.terminal && attempt.cooldownMs == null) {
                        // A partial suffix can move the persisted edge without filling the next
                        // slot. That offset was already attempted even if it wasn't a known gap
                        // before the transfer. Don't immediately ask for the same suffix again.
                        val nextTail = coveredEdge + readingIntervalMinutes()
                        if (attempt.storedCount > 0 && coveredEdge >= attempt.start &&
                            nextTail <= attempt.through && nextTail !in unanchoredInRange
                        ) {
                            deferHistorySlot(nextTail, attempt.completedAtMs)
                        }
                        for (sequence in attempt.missing + unanchoredInRange) {
                            val unanchored = sequence in unanchoredInRange
                            val stillMissing = sequence in missingHistory || sequence == missingHistoryEdge?.sequence ||
                                sequence in unanchoredDeferredSlots
                            if (unanchored || stillMissing || sequence == attempt.start &&
                                (initialHistoryPullPending || attempt.storedCount == 0)
                            ) {
                                deferHistorySlot(sequence, attempt.completedAtMs, unanchored)
                                if (unanchored) unanchoredDeferredSlots.add(sequence)
                            }
                        }
                    }
                }
                historyAttemptAwaitingStorage = null
                val now = SystemClock.elapsedRealtime()
                Log.i(TAG, "iCan history storage complete seq=${attempt.start} stored=${attempt.storedCount} " +
                    "unanchored=${attempt.unanchored.size} remaining=${missingHistorySummary()} " +
                    "laneCooldownS=${(attempt.cooldownMs ?: 0L) / 1000L}")
                when {
                    historyRetryAtMs > now -> scheduleHistoryCheck(historyRetryAtMs)
                    attempt.repair || attempt.storedCount > 0 ||
                        resolveAutomaticGlucoseHistoryStartSequence() != null ||
                        (historyTimezoneRepairPending() && !canUseHistoryPastEndedStatusCap()) ->
                        scheduleHistoryCheck(now)
                    else -> {
                        val next = nextHistorySlotRetry(now)
                        if (next != null) scheduleHistoryCheck(next)
                        else shouldRequestAuthenticatedHistoryBackfill = false
                    }
                }
            }
            scheduleHistoryPersistRetry()
        }
    }

    private fun scheduleHistoryPersistRetry() {
        historyWorker.removeCallbacks(historyPersistRetryRunnable)
        if (stop || !historyImport.hasUnsaved()) {
            return
        }
        val failures = historyImport.consecutiveFailures
        val delayMs = ICanHealthHistoryPolicy.persistRetryDelayMs(failures)
        historyPersistRetryAtMs = SystemClock.elapsedRealtime() + delayMs
        Log.w(TAG, "iCan history for $SerialNumber is not stored yet (failures=$failures); retrying in ${delayMs / 1000L}s")
        historyWorker.postDelayed(historyPersistRetryRunnable, delayMs)
    }

    /** The handler's clock stops in deep sleep; a live reading proves the phone is awake. */
    private fun retryUnsavedHistoryIfDue() {
        if (historyImport.hasUnsaved() && SystemClock.elapsedRealtime() >= historyPersistRetryAtMs) {
            historyWorker.removeCallbacks(historyPersistRetryRunnable)
            historyWorker.post(historyPersistRetryRunnable)
        }
    }

    private fun scheduleMirrorHistoryMerge(delayMs: Long = 750L) {
        if (hasLocalPersistedRecord()) {
            return
        }
        mirrorHistoryMergeScheduled = true
        handler.removeCallbacks(mirrorHistoryMergeRunnable)
        handler.postDelayed(mirrorHistoryMergeRunnable, delayMs)
    }

    private fun mirrorDerivedStartTimeMs(): Long? {
        val nativeSensorPtr = resolveNativeSensorPtr(SerialNumber)
        if (nativeSensorPtr == 0L) {
            return null
        }
        val reportedMinutes = runCatching {
            maxOf(
                Natives.getlastHistoricLifeCountReceived(nativeSensorPtr),
                Natives.getlastLifeCountReceived(nativeSensorPtr)
            )
        }.getOrDefault(0)
        if (reportedMinutes <= 0) {
            return null
        }
        val ageMs = reportedMinutes.toLong() * 60_000L
        return (System.currentTimeMillis() - ageMs).coerceAtLeast(0L)
    }

    private fun rememberLiveHistoryGap(sequence: Int, timestampMs: Long) {
        if (unanchoredDeferredSlots.remove(sequence)) historySlotRetries.remove(sequence)
        val previous = maxOf(lastHandledLiveSequence, persistedCoveredSequence, storedHistoryTailSequence)
        if (previous < 0) return
        val gap = ICanHealthHistoryPolicy.liveGapBetween(previous, sequence, readingIntervalMinutes()) ?: return
        val estimatedPreviousMs = timestampMs - (sequence - previous) * SEQUENCE_UNIT_MS
        val previousTimestampMs = when (previous) {
            persistedCoveredSequence -> persistedCoveredTimestampMs
            lastHandledLiveSequence -> lastHandledLiveTimestampMs
            else -> estimatedPreviousMs
        }
        val anchor = previousTimestampMs.takeIf {
            it > 0L && abs(it - estimatedPreviousMs) <= readingIntervalMs()
        } ?: estimatedPreviousMs
        for (slot in gap.startSequence until gap.endSequenceExclusive step gap.intervalMinutes) {
            val missingTimestampMs = anchor + (slot - previous) * SEQUENCE_UNIT_MS
            if (missingTimestampMs in 1 until timestampMs) {
                missingHistory.putIfAbsent(slot, missingTimestampMs)
                // New slots have no deadline. Only an improved anchor reopens an existing slot.
                if (unanchoredDeferredSlots.remove(slot)) historySlotRetries.remove(slot)
            }
        }
        shouldRequestAuthenticatedHistoryBackfill = true
        Log.i(TAG, "iCan live gap ${gap.startSequence}..<${gap.endSequenceExclusive} (${gap.readingCount} readings)")
    }

    private fun latestMissedReadingWindowElapsedMs(nowElapsedMs: Long): Long {
        val lastLive = lastLiveGlucoseElapsedMs
        if (lastLive <= 0L) return 0L
        val intervalMs = readingIntervalMs()
        if (intervalMs <= 0L) return 0L
        val elapsed = nowElapsedMs - lastLive
        if (elapsed < intervalMs) return 0L
        return lastLive + (elapsed / intervalMs) * intervalMs
    }

    private fun reopenUnanchoredHistory(reason: String) {
        // An improved session anchor reopens these slots, but they remain candidates until stored.
        if (unanchoredDeferredSlots.mapNotNull { historySlotRetries.remove(it) }.isNotEmpty()) {
            shouldRequestAuthenticatedHistoryBackfill = true
            Log.d(TAG, "Reopening unanchored iCan history slots ($reason)")
        }
    }

    private fun nextHistorySlotRetry(now: Long): Long? =
        historySlotRetries.values.asSequence().map { it.atMs }.filter { it > now }.minOrNull()

    private fun scheduleHistoryCheck(atMs: Long) {
        handler.removeCallbacks(historyRetryRunnable)
        if (phase == Phase.STREAMING && isAuthenticated && !historyTimedOutThisConnection && !uiPaused && !stop) {
            handler.postDelayed(historyRetryRunnable, (atMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        }
    }

    private fun canRequestHistoryBackfill(): Boolean =
        isAuthenticated && phase == Phase.STREAMING && !uiPaused && !stop && charRacp != null &&
            shouldRequestAuthenticatedHistoryBackfill && !historyBackfillRequested && !temperatureProbeActive && !historyTimedOutThisConnection &&
            !gattOpActive && gattQueue.isEmpty() && canStartAuthenticatedHistoryBackfill() && currentSequenceObservedAtMs > 0L

    @Synchronized
    private fun requestHistoryBackfill() {
        val owner = mBluetoothGatt ?: return
        if (!canRequestHistoryBackfill() || historyCoverageQuery != null) return
        if (historyImport.hasUnsaved()) {
            retryUnsavedHistoryIfDue()
            return
        }
        if (historyAttemptAwaitingStorage != null) return
        val now = SystemClock.elapsedRealtime()
        if (now < historyRetryAtMs) {
            scheduleHistoryCheck(historyRetryAtMs)
        } else if (!historyCoverageChecked) {
            startHistoryCoverageQuery(owner)
        } else {
            maybeStartHistoryBackfill()
        }
    }

    private fun maybeStartHistoryBackfill() {
        if (!canRequestHistoryBackfill() || historyImport.hasUnsaved() || historyAttemptAwaitingStorage != null) return
        val now = SystemClock.elapsedRealtime()
        val startSequence = resolveAutomaticGlucoseHistoryStartSequence()
        if (!historyCoverageChecked && startSequence == readingIntervalMinutes() &&
            (initialHistoryPullPending || persistedCoveredSequence < 0) && !canUseHistoryPastEndedStatusCap()
        ) {
            // An unavailable local store does not justify a full session read.
            scheduleHistoryCheck(now + HISTORY_TRANSPORT_COOLDOWN_MS)
            return
        }
        val repairPending = historyTimezoneRepairPending() && !canUseHistoryPastEndedStatusCap()
        if (startSequence == null && !repairPending) {
            val retry = nextHistorySlotRetry(now)
            if (retry != null) {
                scheduleHistoryCheck(retry)
                return
            }
            shouldRequestAuthenticatedHistoryBackfill = false
            return
        }
        if (startSequence == null) {
            val delay = legacyRepairRetryDelayMs()
            if (delay > 0L) {
                scheduleHistoryCheck(now + delay)
                return
            }
            Applic.app?.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
                ?.edit()?.putLong(
                    ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_ATTEMPT_PREFIX + SerialNumber,
                    System.currentTimeMillis(),
                )?.commit()
        }
        historyRepairTransfer = startSequence == null
        useModernGlucoseHistoryCommand = modernHistoryAvailable && !preferLegacyHistory
        pendingGlucoseHistoryStartSequence = startSequence ?: readingIntervalMinutes()
        val reason = when {
            historyRepairTransfer -> "confirmed legacy timezone repair"
            missingHistoryEdge != null || missingHistory.isNotEmpty() -> "missing local records"
            else -> "resume from local history edge"
        }
        if (!beginHistoryBackfillPhase(HistoryBackfillPhase.GLUCOSE, reason)) {
            historyRepairTransfer = false
        }
    }

    private fun resolveRawLaneValue(rawCurrent: Float, glucoseMgdl: Float): Float {
        return Float.NaN
    }

    private fun rememberRecentGlucose(glucoseMgdl: Float, sequenceNumber: Int) {
        if (!glucoseMgdl.isFinite() || glucoseMgdl <= 0f || sequenceNumber < 0) {
            return
        }
        if (recentLiveGlucose.size >= RECENT_GLUCOSE_WINDOW_SIZE) {
            recentLiveGlucose.removeFirst()
        }
        recentLiveGlucose.addLast(RecentGlucose(sequenceNumber, glucoseMgdl))
    }

    private fun recordHistoryBackfillSample(
        sequenceNumber: Int,
        sampleTimeMs: Long,
        glucoseMgdl: Float = Float.NaN,
        rawCurrent: Float = Float.NaN,
        temperatureC: Float = Float.NaN,
    ) {
        if (SerialNumber.isBlank() || sequenceNumber < 0) {
            return
        }
        historyImport.record(sequenceNumber, sampleTimeMs, glucoseMgdl, rawCurrent, temperatureC, historyRepairTransfer)
    }

    private fun storeHistoryBatch(
        ordered: List<ICanHealthHistoryReading>,
        abandonRefused: Boolean,
        onStored: (List<ICanHealthHistoryReading>, HistoryReplaceOutcome?, List<ICanHealthHistoryReading>) -> Unit,
    ): Set<Int> {
        val firstMinute = ordered.first().timestampMs / SEQUENCE_UNIT_MS * SEQUENCE_UNIT_MS
        val lastMinuteEnd = (ordered.last().timestampMs / SEQUENCE_UNIT_MS + 1) * SEQUENCE_UNIT_MS - 1
        val repair = !Applic.isWearable && ordered.all { it.timezoneRepair } && historyTimezoneRepairPending()
        val deleted = if (Applic.isWearable) LongArray(0) else
            HistoryRepositoryAccess.getDeletedHistoryTimestampsForSensorOrNull(
                SerialNumber, firstMinute, lastMinuteEnd,
            ) ?: return emptySet()
        val deletedMinutes = deleted.mapTo(HashSet()) { it / SEQUENCE_UNIT_MS }
        val eligible = ordered.filter { it.timestampMs / SEQUENCE_UNIT_MS !in deletedMinutes }
        val repairedIntervals = if (repair) {
            ICanHealthHistoryPolicy.timezoneRepairIntervals(
                LongArray(eligible.size) { eligible[it].timestampMs }, readingIntervalMs(),
            )
        } else emptyList()
        if (eligible.isEmpty()) {
            onStored(emptyList(), null, emptyList())
            return ordered.mapTo(HashSet()) { it.sequenceNumber }
        }
        if (Applic.isWearable) {
            val existingMinutes = storedHistoryTimestamps(firstMinute, lastMinuteEnd)
                ?.mapTo(HashSet()) { it / SEQUENCE_UNIT_MS } ?: return emptySet()
            val candidates = eligible.filter { it.timestampMs / SEQUENCE_UNIT_MS !in existingMinutes }
            val refused = if (candidates.isEmpty()) emptyList() else
                refusedNativeHistoryRecords(candidates) ?: return emptySet()
            val refusedSequences = refused.mapTo(HashSet()) { it.sequenceNumber }
            val stored = candidates.filter { it.sequenceNumber !in refusedSequences }
            onStored(stored, null, if (abandonRefused) refused else emptyList())
            return ordered.mapNotNullTo(HashSet()) {
                it.sequenceNumber.takeIf { sequence -> abandonRefused || sequence !in refusedSequences }
            }
        }

        val timestamps = LongArray(eligible.size) { eligible[it].timestampMs }
        val values = FloatArray(eligible.size) { eligible[it].glucoseMgdl }
        if (repairedIntervals.isEmpty()) {
            val inserted = HistoryRepositoryAccess.storeMissingHistoryBatchBlocking(SerialNumber, timestamps, values)
                ?: return emptySet()
            val insertedTimestamps = inserted.toHashSet()
            onStored(eligible.filter { it.timestampMs in insertedTimestamps }, null, emptyList())
            return ordered.mapTo(HashSet()) { it.sequenceNumber }
        }
        val outcome = replaceHistoryForTimezoneRepair(
            eligible, timestamps, values, FloatArray(eligible.size), repairedIntervals,
        )
        when (outcome) {
            null, HistoryReplaceOutcome.FAILED -> return emptySet()
            HistoryReplaceOutcome.REPLACED -> onStored(eligible, outcome, emptyList())
            HistoryReplaceOutcome.NOTHING_TO_STORE -> onStored(emptyList(), outcome, emptyList())
        }
        return ordered.mapTo(HashSet()) { it.sequenceNumber }
    }

    private fun onHistoryBatchStored(
        ordered: List<ICanHealthHistoryReading>,
        repairOutcome: HistoryReplaceOutcome?,
    ) {
        if (!Applic.isWearable && repairOutcome == null) {
            refusedNativeHistoryRecords(ordered)
        }
        if (repairOutcome == HistoryReplaceOutcome.REPLACED) {
            markHistoryTimezoneRepairApplied()
            runNativeRebuild()
        }
    }

    /**
     * One Room transaction drops the skewed rows and writes the corrected ones, so a failure or a kill
     * midway keeps the history as it was and leaves the repair pending. Null means the required
     * native rebuild could not be recorded yet, so the batch remains queued locally.
     */
    private fun replaceHistoryForTimezoneRepair(
        ordered: List<ICanHealthHistoryReading>,
        timestamps: LongArray,
        values: FloatArray,
        rawValues: FloatArray,
        intervals: List<LongRange>,
    ): HistoryReplaceOutcome? {
        // The history worker serializes this transaction with native rebuilds.
        val rebuildAlreadyOwed = nativeRebuildOwed()
        if (!oweNativeRebuild(ordered)) return null
        val outcome = HistorySyncAccess.replaceSensorHistoryIntervalsBlocking(
            SerialNumber, timestamps, values, rawValues, intervals,
        )
        if (outcome != HistoryReplaceOutcome.REPLACED && !rebuildAlreadyOwed) {
            clearNativeRebuild()
        }
        return outcome
    }

    /** Null means native storage was unavailable. A refusal identifies a specific record. */
    private fun refusedNativeHistoryRecords(ordered: List<ICanHealthHistoryReading>): List<ICanHealthHistoryReading>? {
        if (SerialNumber.isBlank()) return null
        return runCatching {
            prepareNativeSensor(SerialNumber)
            val nativeWriteName = resolveExistingNativeSensorName(SerialNumber)
                ?: nativeCreationSensorName(SerialNumber)
            val refused = nativeStreamLock.withLock {
                // Mobile Room is authoritative. History writes must not rebase its native
                // mirror, and Wear can use its full native retention capacity.
                val windowStartSec = if (Applic.isWearable) 0L else prepareNativeMirrorWindow(
                    nativeWriteName, ordered.last().timestampMs / 1000L, mayRebase = false,
                )
                val replayable = ordered.filter { it.timestampMs / 1000L >= windowStartSec }
                fun write(record: ICanHealthHistoryReading): Boolean = Natives.addGlucoseStreamWithTemp(
                    record.timestampMs / 1000L,
                    record.glucoseMgdl / 10f,
                    record.temperatureC,
                    nativeWriteName,
                )

                val failed = replayable.filterNot(::write)
                if (Applic.isWearable && failed.size < replayable.size) failed.filterNot(::write) else failed
            }
            finishNativeHistoryWrite(nativeWriteName)
            if (refused.isNotEmpty()) Log.w(TAG, "Native iCan history: ${refused.size} record(s) refused")
            refused
        }.onFailure {
            Log.stack(TAG, "writeHistoryBatchToNative", it)
        }.getOrNull()
    }

    private fun finishNativeHistoryWrite(nativeWriteName: String) {
        applyNativeSensorMetadata()
        if (nativeWriteName.isNotBlank()) {
            adoptNativeSensorIfAppropriate(SerialNumber, nativeWriteName)
        }
        Natives.wakehereonly()
    }

    private fun nativeRebuildOwed(): Boolean {
        val context = Applic.app ?: return false
        return SerialNumber.isNotBlank() && ICanHealthNativeRebuild.isOwed(context, SerialNumber)
    }

    /** Records that the native stream has to be rebuilt, and the temperatures [ordered] brought for it. */
    private fun oweNativeRebuild(ordered: List<ICanHealthHistoryReading>): Boolean {
        val context = Applic.app ?: return false
        val temperatures = HashMap(ICanHealthNativeRebuild.load(context, SerialNumber).orEmpty())
        for (record in ordered) {
            if (record.temperatureC.isFinite() && record.temperatureC > 0f) {
                temperatures[ICanHealthNativeRebuild.minuteOf(record.timestampMs)] = record.temperatureC
            }
        }
        if (ICanHealthNativeRebuild.save(context, SerialNumber, temperatures)) return true
        Log.w(TAG, "Deferring timezone repair; its native rebuild could not be recorded")
        return false
    }

    private fun clearNativeRebuild() {
        Applic.app?.let { ICanHealthNativeRebuild.clear(it, SerialNumber) }
    }

    /** Rebuilds an owed native stream now; one that does not complete is retried until it does. */
    private fun runNativeRebuild() {
        historyWorker.removeCallbacks(nativeRebuildRunnable)
        if (rebuildNativeStream()) {
            nativeRebuildFailures = 0
            return
        }
        nativeRebuildFailures++
        val delayMs = ICanHealthHistoryPolicy.nativeRebuildRetryDelayMs(nativeRebuildFailures)
        nativeRebuildRetryAtMs = SystemClock.elapsedRealtime() + delayMs
        Log.w(TAG, "Native stream of $SerialNumber is not rebuilt yet; retrying in ${delayMs / 1000L}s")
        if (!stop) {
            historyWorker.postDelayed(nativeRebuildRunnable, delayMs)
        }
    }

    /** The handler's clock stops in deep sleep; connecting or a live reading proves the phone is awake. */
    private fun retryNativeRebuildIfDue() {
        if (nativeRebuildOwed() && SystemClock.elapsedRealtime() >= nativeRebuildRetryAtMs) {
            historyWorker.removeCallbacks(nativeRebuildRunnable)
            historyWorker.post(nativeRebuildRunnable)
        }
    }

    /**
     * Restarts the native stream from the stored readings, which drops the ghosts mirrored into it at
     * skewed timestamps. Needs no history batch: the sensor will not be asked again for records that are
     * stored, so this has to be repeatable from Room alone. True when nothing is owed any more.
     */
    private fun rebuildNativeStream(): Boolean {
        val context = Applic.app ?: return false
        if (!nativeRebuildOwed()) return true
        return runCatching {
            prepareNativeSensor(SerialNumber)
            val nativeName = resolveExistingNativeSensorName(SerialNumber)
                ?: nativeCreationSensorName(SerialNumber)
            val rebuilt = nativeStreamLock.withLock { writeStoredReadingsToNative(context, nativeName) }
            finishNativeHistoryWrite(nativeName)
            rebuilt
        }.onFailure {
            Log.stack(TAG, "rebuildNativeStream", it)
        }.getOrDefault(false)
    }

    private fun writeStoredReadingsToNative(context: Context, nativeName: String): Boolean {
        val owed = ICanHealthNativeRebuild.load(context, SerialNumber) ?: return true
        val readings = storedReadingsForNativeRebuild() ?: return false
        if (readings.isEmpty()) {
            return ICanHealthNativeRebuild.clear(context, SerialNumber)
        }
        // Only the stream holds these, and the rebase clears them. An earlier attempt may have cleared
        // them already, so what it saved wins.
        val temperatures = HashMap<Long, Float>()
        Natives.getStreamTemperatures(nativeName)
            ?.let { temperatures.putAll(ICanHealthNativeRebuild.unpackStream(it)) }
        temperatures.putAll(owed)
        if (temperatures.size > owed.size && !ICanHealthNativeRebuild.save(context, SerialNumber, temperatures)) {
            return false
        }
        val firstSec = readings.first().timestampMs / 1000L
        val windowStartSec = (readings.last().timestampMs + SEQUENCE_UNIT_MS) / 1000L - NATIVE_MIRROR_STREAM_WINDOW_SEC
        // The shell counts its slots from the session start; any other start would be moved back to it
        // by the next write, with the readings left in their old slots.
        val startSec = resolveNativeShellStartTimeSec().takeIf { it in windowStartSec..firstSec } ?: firstSec
        Log.i(TAG, "Timezone repair: rebuilding native stream $nativeName from $startSec with ${readings.size} reading(s)")
        Natives.rebaseDirectStreamWindow(nativeName, startSec)
        val written = Natives.addGlucoseStreamBatchWithTemp(
            LongArray(readings.size) { readings[it].timestampMs / 1000L },
            FloatArray(readings.size) { readings[it].glucoseMgdl / 10f },
            FloatArray(readings.size) {
                temperatures[ICanHealthNativeRebuild.minuteOf(readings[it].timestampMs)] ?: Float.NaN
            },
            nativeName
        )
        // Native storage that cannot be opened refuses the rebase silently and every write with it, so
        // the writes are what tells whether the stream was really rebuilt.
        if (written < readings.size) {
            Log.w(TAG, "Native stream $nativeName took $written of ${readings.size} reading(s)")
            return false
        }
        return ICanHealthNativeRebuild.clear(context, SerialNumber)
    }

    /** What a rebuilt native stream holds, oldest first. Null when the stored readings could not be read. */
    private fun storedReadingsForNativeRebuild(): List<ICanHealthHistoryReading>? {
        val windowMs = NATIVE_MIRROR_STREAM_WINDOW_SEC * 1000L
        val newestMs = HistorySyncAccess.getHistoryTimestampsForSensorOrNull(SerialNumber, 1L, Long.MAX_VALUE)
            ?.let { it.maxOrNull() ?: return emptyList() }
            ?: return null
        val readings = HistoryRepositoryAccess.getHistoryForSensor(SerialNumber, newestMs - windowMs, false)
            ?.filter { SensorIdentity.matches(it.sensorSerial, SerialNumber) }
            ?.filter { it.value.isFinite() && it.value > 0f }
            ?.sortedBy { it.timestamp }
            ?.mapTo(ArrayList()) {
                ICanHealthHistoryReading(sequenceNumber = -1, timestampMs = it.timestamp, glucoseMgdl = it.value)
            }
        if (readings.isNullOrEmpty()) return null
        // Room is written asynchronously by the live path, after the stream. A reading missing there may
        // also be one the user deleted since.
        val live = lastLiveNativeReading?.takeIf {
            it.sensorId == SerialNumber &&
                ICanHealthNativeRebuild.minuteOf(it.timestampMs) > ICanHealthNativeRebuild.minuteOf(newestMs)
        }
        if (live != null) {
            val deleted = HistoryRepositoryAccess.isMinuteDeletedByUserOrNull(SerialNumber, live.timestampMs)
                ?: return null
            if (!deleted) {
                readings += ICanHealthHistoryReading(
                    sequenceNumber = -1,
                    timestampMs = live.timestampMs,
                    glucoseMgdl = live.glucoseMgdl,
                )
            }
        }
        val mirrorStartMs = readings.last().timestampMs - windowMs + SEQUENCE_UNIT_MS
        return readings.filter { it.timestampMs >= mirrorStartMs }
    }

    private fun resolveSequenceTimelineTimestampMs(
        sequenceNumber: Int,
        fallbackNowMs: Long,
        requireRecentCandidate: Boolean,
    ): Long? {
        if (sequenceNumber < 0) {
            return null
        }
        // The coverage worker already loaded the tail for RACP. Do not query Room from
        // the notification callback while decoding individual history records.
        val anchorTimeMs = resolveSequenceAnchorTimeMs(fallbackNowMs, refreshTail = !historyBackfillRequested)
        // The session timeline is only usable while it still agrees with the sensor's own
        // sequence counter. A session start that is off by a whole UTC offset stays internally
        // consistent, so the per-candidate bounds below cannot catch it on their own: recent
        // records get rejected for landing in the future while records older than the offset
        // sail through and get stored one offset late. That is what drew the ghost curve.
        val useSessionTimeline = sessionTimelineMatchesSequenceCounter(fallbackNowMs) && when {
            requireRecentCandidate -> canUseSessionTimeline(anchorTimeMs)
            canUseHistoryPastEndedStatusCap() && hasRecentOperationalData(fallbackNowMs) -> false
            else -> sessionStartEpochMs > 0L
        }
        if (useSessionTimeline) {
            val sessionCandidate = sessionStartEpochMs + sequenceNumber.toLong() * SEQUENCE_UNIT_MS
            // A live packet can arrive just before the session-derived slot. Once a
            // plausible covered edge exists, do not switch back to the other minute
            // grid when the same sequence later arrives through RACP.
            val candidate = if (!historyRepairTransfer && !canUseHistoryPastEndedStatusCap() &&
                currentSequenceNumber >= persistedCoveredSequence
            ) ICanHealthHistoryPolicy.preferCoveredTimeline(
                sessionCandidate, sequenceNumber, persistedCoveredSequence, persistedCoveredTimestampMs,
                readingIntervalMinutes(),
            ) else sessionCandidate
            val lowerBound = if (requireRecentCandidate) {
                fallbackNowMs - MAX_SESSION_TIMESTAMP_PAST_DRIFT_MS
            } else {
                1L
            }
            if (candidate in lowerBound..(fallbackNowMs + MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS)) {
                return candidate
            }
            Log.w(
                TAG,
                "Rejecting implausible session-derived timestamp seq=$sequenceNumber candidate=$candidate now=$fallbackNowMs requireRecent=$requireRecentCandidate"
            )
        }
        if (currentSequenceNumber >= 0) {
            val deltaMinutes = currentSequenceNumber.toLong() - sequenceNumber.toLong()
            val candidate = anchorTimeMs - deltaMinutes * SEQUENCE_UNIT_MS
            val lowerBound = when {
                requireRecentCandidate -> fallbackNowMs - MAX_SESSION_TIMESTAMP_PAST_DRIFT_MS
                else -> (anchorTimeMs - currentSequenceNumber * SEQUENCE_UNIT_MS).coerceAtLeast(1L)
            }
            if (candidate in lowerBound..(fallbackNowMs + MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS)) {
                return candidate
            }
            Log.w(
                TAG,
                "Rejecting implausible relative timestamp seq=$sequenceNumber current=$currentSequenceNumber candidate=$candidate anchor=$anchorTimeMs now=$fallbackNowMs requireRecent=$requireRecentCandidate"
            )
        }
        return null
    }

    private fun observedHistoryWindowMs(): Long {
        val currentWindowMs = currentSequenceNumber
            .takeIf { it > 0 }
            ?.toLong()
            ?.times(SEQUENCE_UNIT_MS)
            ?: 0L
        val persistedWindowMs = persistedCoveredSequence
            .takeIf { it > 0 }
            ?.toLong()
            ?.times(SEQUENCE_UNIT_MS)
            ?: 0L
        val sessionWindowMs = if (sessionStartEpochMs > 0L) {
            (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return maxOf(currentWindowMs, persistedWindowMs, sessionWindowMs)
            .coerceAtLeast(readingIntervalMs() * 2L)
    }

    private fun earliestObservedHistoryTimeMs(fallbackNowMs: Long): Long {
        if (sessionStartEpochMs > 0L) {
            return (sessionStartEpochMs - MAX_SESSION_TIMESTAMP_PAST_DRIFT_MS).coerceAtLeast(1L)
        }
        val observedWindowMs = observedHistoryWindowMs()
        return (fallbackNowMs - observedWindowMs - MAX_SESSION_TIMESTAMP_PAST_DRIFT_MS)
            .coerceAtLeast(1L)
    }

    private fun latestObservedHistoryTimeMs(fallbackNowMs: Long): Long =
        fallbackNowMs + MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS

    private fun isPlausibleHistoryAnchor(candidateTimeMs: Long, fallbackNowMs: Long): Boolean {
        if (candidateTimeMs <= 0L) {
            return false
        }
        return candidateTimeMs in
            earliestObservedHistoryTimeMs(fallbackNowMs)..latestObservedHistoryTimeMs(fallbackNowMs)
    }

    private fun isPlausibleHistoryTailDelta(deltaMs: Long, anchorTimeMs: Long): Boolean {
        if (deltaMs < -MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS) {
            return false
        }
        val earliestAllowed = earliestObservedHistoryTimeMs(anchorTimeMs)
        val tailTimeMs = anchorTimeMs - deltaMs
        return tailTimeMs >= earliestAllowed
    }

    private fun historyTimezoneRepairPending(): Boolean {
        if (Applic.isWearable || SerialNumber.isBlank() || ICanHealthConstants.isProvisionalSensorId(SerialNumber)) {
            return false
        }
        if (historyTzRepairLoadedSensorId == SerialNumber) return historyTzRepairPending
        val context = Applic.app ?: return false
        historyTzRepairLoadedSensorId = SerialNumber
        historyTzRepairPending = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .getInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + SerialNumber, 0) == HISTORY_TZ_REPAIR_CONFIRMED
        return historyTzRepairPending
    }

    private fun confirmLegacyTimezoneRepair(reason: String) {
        if (Applic.isWearable || SerialNumber.isBlank() || ICanHealthConstants.isProvisionalSensorId(SerialNumber)) return
        val prefs = Applic.app?.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE) ?: return
        val key = ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + SerialNumber
        if (prefs.getInt(key, 0) != 0) return
        if (prefs.edit().putInt(key, HISTORY_TZ_REPAIR_CONFIRMED).commit()) {
            historyTzRepairLoadedSensorId = SerialNumber
            historyTzRepairPending = true
            shouldRequestAuthenticatedHistoryBackfill = true
            Log.i(TAG, "iCan legacy timezone repair eligible: $reason")
        }
    }

    private fun legacySkewEvidence(query: HistoryCoverageQuery): String? {
        if (query.skewedEdgeTimestampMs > 0L) {
            val minute = query.skewedEdgeTimestampMs / SEQUENCE_UNIT_MS * SEQUENCE_UNIT_MS
            val rows = storedHistoryTimestamps(minute, minute + SEQUENCE_UNIT_MS - 1, query.sensorId)
            if (rows?.isNotEmpty() == true) return "stored edge agrees with the skewed session clock"
        }
        return query.earlyRowsWindow?.let { window ->
            val earlyRows = storedHistoryTimestamps(window.first, window.last, query.sensorId)
            if (earlyRows?.isNotEmpty() == true) "stored readings predate the observed session" else null
        }
    }

    private fun legacyRepairRetryDelayMs(): Long {
        val attemptedAt = Applic.app?.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            ?.getLong(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_ATTEMPT_PREFIX + SerialNumber, 0L)
            ?: 0L
        if (attemptedAt <= 0L) return 0L
        return HISTORY_REPAIR_COOLDOWN_MS -
            (System.currentTimeMillis() - attemptedAt).coerceIn(0L, HISTORY_REPAIR_COOLDOWN_MS)
    }

    private fun markHistoryTimezoneRepairApplied() {
        val sensorId = SerialNumber.takeIf {
            it.isNotBlank() && !ICanHealthConstants.isProvisionalSensorId(it)
        } ?: return
        historyTzRepairLoadedSensorId = sensorId
        historyTzRepairPending = false
        val context = Applic.app ?: return
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit()
            .putInt(
                "${ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX}$sensorId",
                ICanHealthConstants.HISTORY_TIMEZONE_REPAIR_GENERATION
            )
            .remove(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_ATTEMPT_PREFIX + sensorId)
            .commit()
        Log.i(TAG, "Timezone repair complete for $sensorId")
    }

    private fun invalidatePersistedCoveredEdge(reason: String, refreshTail: Boolean = true) {
        val sensorId = SerialNumber.takeIf {
            it.isNotBlank() && !ICanHealthConstants.isProvisionalSensorId(it)
        } ?: return
        Log.w(TAG, "Dropping persisted covered edge for $sensorId: $reason")
        persistedCoveredEdgeLoaded = true
        persistedCoveredEdgeSensorId = sensorId
        persistedCoveredSequence = -1
        persistedCoveredTimestampMs = 0L
        persistedHistoryTailTimestampMs = if (refreshTail) HistorySyncAccess.getLatestTimestampForSensor(sensorId) else 0L
        historyCoverageChecked = false
        historyCoverageQuery = null
        shouldRequestAuthenticatedHistoryBackfill = true
        val context = Applic.app ?: return
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit()
            .remove("${ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX}$sensorId")
            .remove("${ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX}$sensorId")
            .commit()
    }

    private fun resolveSequenceAnchorTimeMs(fallbackNowMs: Long, refreshTail: Boolean = true): Long {
        loadPersistedCoveredEdge()
        if (canUseHistoryPastEndedStatusCap()) {
            return resolveCappedEndedSequenceAnchorTimeMs(fallbackNowMs, refreshTail)
        }
        if (launcherState == ICanHealthConstants.LAUNCHER_STATE_ENDED) {
            if (refreshTail) refreshPersistedHistoryTailTimestamp()
            if (!hasRecentOperationalData(fallbackNowMs)) {
                return 0L
            }
        }
        if (currentSequenceNumber >= 0 &&
            persistedCoveredSequence >= 0 &&
            persistedCoveredTimestampMs > 0L &&
            currentSequenceNumber >= persistedCoveredSequence) {
            val persistedAnchorTimeMs = ICanHealthConstants.persistedCoveredAnchorMs(
                persistedCoveredSequence = persistedCoveredSequence,
                persistedCoveredTimestampMs = persistedCoveredTimestampMs,
                currentSequenceNumber = currentSequenceNumber,
                sequenceUnitMs = SEQUENCE_UNIT_MS,
            )
            if (ICanHealthConstants.isPersistedCoveredEdgeStalled(
                    persistedCoveredSequence = persistedCoveredSequence,
                    currentSequenceNumber = currentSequenceNumber,
                )) {
                // The counter has not advanced since this edge was stored: the sensor produced
                // nothing new. Keep its original timestamp instead of re-anchoring the frozen
                // tail to `now` — that re-imports the same records as if they were fresh.
                return persistedAnchorTimeMs.coerceAtMost(fallbackNowMs + MAX_LIVE_TIMESTAMP_FUTURE_SKEW_MS)
            }
            if (ICanHealthConstants.isPersistedCoveredAnchorUsable(
                    anchorMs = persistedAnchorTimeMs,
                    sequenceObservedAtMs = currentSequenceObservedAtMs,
                    divergenceToleranceMs = MAX_LIVE_TIMESTAMP_LAG_MS,
                    plausibleRange = earliestObservedHistoryTimeMs(fallbackNowMs)..
                        latestObservedHistoryTimeMs(fallbackNowMs),
                )) {
                return persistedAnchorTimeMs
            }
            if (!Applic.isWearable && sessionStartEpochMs > 0L && currentSequenceObservedAtMs > 0L &&
                abs(persistedAnchorTimeMs - currentSequenceObservedAtMs) > MAX_SESSION_TIMELINE_SEQUENCE_DRIFT_MS &&
                abs(sessionStartEpochMs + persistedCoveredSequence * SEQUENCE_UNIT_MS - persistedCoveredTimestampMs) <
                    readingIntervalMs()
            ) {
                legacySkewedEdgeTimestampMs = persistedCoveredTimestampMs
            }
            invalidatePersistedCoveredEdge(
                "persisted seq=$persistedCoveredSequence time=$persistedCoveredTimestampMs " +
                    "reconstructed anchor=$persistedAnchorTimeMs current=$currentSequenceNumber now=$fallbackNowMs " +
                    "counterObservedAt=$currentSequenceObservedAtMs",
                refreshTail = refreshTail,
            )
        }
        return when {
            lastHandledLiveSequence == currentSequenceNumber && lastHandledLiveTimestampMs > 0L ->
                lastHandledLiveTimestampMs
            currentSequenceObservedAtMs > 0L -> currentSequenceObservedAtMs
            else -> fallbackNowMs
        }
    }

    private fun resolveCappedEndedSequenceAnchorTimeMs(fallbackNowMs: Long, refreshTail: Boolean): Long {
        if (refreshTail) refreshPersistedHistoryTailTimestamp()
        if (hasRecentOperationalData(fallbackNowMs)) {
            return fallbackNowMs
        }
        observedEndedStatusEndMs(sessionStartEpochMs)?.let { return it }
        return 0L
    }

    private fun canUseHistoryPastEndedStatusCap(): Boolean {
        return ICanHealthConstants.isEndedStatusSequenceCap(launcherState, currentSequenceNumber)
    }

    private fun observedEndedStatusEndMs(startMs: Long): Long? {
        if (startMs <= 0L || !canUseHistoryPastEndedStatusCap()) {
            return null
        }
        val endedSequence = currentSequenceNumber
            .coerceAtLeast(ICanHealthConstants.LAUNCHER_ENDED_STATUS_SEQUENCE_CAP_MINUTES)
        return startMs + endedSequence.toLong() * SEQUENCE_UNIT_MS
    }

    private fun hasRecentOperationalData(nowMs: Long = System.currentTimeMillis()): Boolean {
        val latestReadingTimeMs = maxOf(
            latestDriverReadingTimestampMs,
            lastHandledLiveTimestampMs,
            persistedHistoryTailTimestampMs,
            persistedCoveredTimestampMs
        )
        if (latestReadingTimeMs <= 0L) {
            return false
        }
        val maxAgeMs = maxOf(ICAN_LOSS_SIGNAL_SHOWTIME_MS, readingIntervalMs() * 3)
        return latestReadingTimeMs <= nowMs + MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS &&
            nowMs - latestReadingTimeMs <= maxAgeMs
    }

    private fun refreshPersistedHistoryTailTimestamp(): Long {
        if (SerialNumber.isBlank()) {
            persistedHistoryTailTimestampMs = 0L
            return 0L
        }
        val latestTimestamp = HistorySyncAccess.getLatestTimestampForSensor(SerialNumber)
        if (latestTimestamp > 0L) {
            persistedHistoryTailTimestampMs = latestTimestamp
        }
        return persistedHistoryTailTimestampMs
    }

    private fun loadPersistedCoveredEdge(force: Boolean = false) {
        val sensorId = SerialNumber.takeIf {
            it.isNotBlank() && !ICanHealthConstants.isProvisionalSensorId(it)
        }
        if (sensorId.isNullOrBlank()) {
            if (force) {
                persistedCoveredEdgeLoaded = false
                persistedCoveredEdgeSensorId = null
                persistedCoveredSequence = -1
                persistedCoveredTimestampMs = 0L
            }
            return
        }
        if (!force && persistedCoveredEdgeLoaded && persistedCoveredEdgeSensorId == sensorId) {
            return
        }
        persistedCoveredEdgeLoaded = true
        persistedCoveredEdgeSensorId = sensorId
        persistedCoveredSequence = -1
        persistedCoveredTimestampMs = 0L
        val context = Applic.app ?: return
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        persistedCoveredSequence =
            prefs.getInt("${ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX}$sensorId", -1)
        persistedCoveredTimestampMs =
            prefs.getLong("${ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX}$sensorId", 0L)
        if (persistedCoveredTimestampMs > persistedHistoryTailTimestampMs) {
            persistedHistoryTailTimestampMs = persistedCoveredTimestampMs
        }
    }

    private fun rememberCoveredEdge(sequenceNumber: Int, timestampMs: Long, sync: Boolean = true) {
        if (sequenceNumber < 0 || timestampMs <= 0L) {
            return
        }
        loadPersistedCoveredEdge()
        val shouldUpdate = when {
            persistedCoveredSequence < 0 -> true
            sequenceNumber > persistedCoveredSequence -> true
            sequenceNumber == persistedCoveredSequence && timestampMs > persistedCoveredTimestampMs -> true
            else -> false
        }
        if (!shouldUpdate) {
            return
        }
        logd(TAG) { "Covered edge seq=$sequenceNumber time=$timestampMs (was seq=$persistedCoveredSequence time=$persistedCoveredTimestampMs)" }
        persistedCoveredSequence = sequenceNumber
        persistedCoveredTimestampMs = timestampMs
        persistedCoveredEdgeLoaded = true
        if (timestampMs > persistedHistoryTailTimestampMs) {
            persistedHistoryTailTimestampMs = timestampMs
        }
        val sensorId = SerialNumber.takeIf {
            it.isNotBlank() && !ICanHealthConstants.isProvisionalSensorId(it)
        } ?: return
        persistedCoveredEdgeSensorId = sensorId
        val context = Applic.app ?: return
        val edit = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit()
            .putInt("${ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX}$sensorId", sequenceNumber)
            .putLong("${ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX}$sensorId", timestampMs)
        if (sync) edit.commit() else edit.apply()
    }

    private fun updatePersistedHistoryTailTimestamp(candidateTimestampMs: Long) {
        if (candidateTimestampMs > persistedHistoryTailTimestampMs) {
            persistedHistoryTailTimestampMs = candidateTimestampMs
        }
    }

    private fun estimatePersistedTailSequence(anchorTimeMs: Long): Int? {
        loadPersistedCoveredEdge()
        if (persistedCoveredSequence >= readingIntervalMinutes()) {
            if (isPlausibleHistoryAnchor(persistedCoveredTimestampMs, anchorTimeMs)) {
                return persistedCoveredSequence
            }
            invalidatePersistedCoveredEdge(
                "persisted covered timestamp $persistedCoveredTimestampMs is outside the active history window for anchor=$anchorTimeMs",
                refreshTail = false,
            )
        }
        val readingInterval = readingIntervalMinutes()
        if (currentSequenceNumber < readingInterval) {
            return null
        }
        val persistedTailTimestamp = persistedHistoryTailTimestampMs
        if (persistedTailTimestamp <= 0L) {
            return null
        }
        val deltaMs = anchorTimeMs - persistedTailTimestamp
        if (!isPlausibleHistoryTailDelta(deltaMs, anchorTimeMs)) {
            return null
        }
        val deltaIntervals = round(deltaMs.toDouble() / readingIntervalMs().toDouble()).toInt()
        val estimatedSequence = currentSequenceNumber - deltaIntervals * readingInterval
        return estimatedSequence.takeIf { it >= readingInterval }
    }

    /**
     * True while the parsed session start still explains the sensor's own sequence counter.
     *
     * The counter ticks once a minute from session start, so `sessionStart + sequence` should
     * land on the moment the counter was read. When the two disagree by more than
     * [MAX_SESSION_TIMELINE_SEQUENCE_DRIFT_MS] the session start is wrong — most often by a whole
     * UTC offset — and every timestamp derived from it would be wrong by the same amount. The
     * driver then falls back to anchoring off the live sequence, which is what it already does
     * for sensors that never report a session start at all.
     *
     * Deliberately symmetric: a negative UTC offset pushes the session start into the past, and
     * the asymmetric window in [canUseSessionTimeline] would wave that through.
     */
    private fun sessionTimelineMatchesSequenceCounter(fallbackNowMs: Long): Boolean {
        if (sessionStartEpochMs <= 0L) {
            return false
        }
        if (currentSequenceNumber < 0) {
            // Nothing to cross-check against yet; the per-candidate bounds still apply.
            return true
        }
        val observedAtMs = currentSequenceObservedAtMs.takeIf { it > 0L } ?: fallbackNowMs
        val expectedObservedAtMs = sessionStartEpochMs + currentSequenceNumber.toLong() * SEQUENCE_UNIT_MS
        val driftMs = abs(expectedObservedAtMs - observedAtMs)
        if (ICanHealthConstants.sessionTimelineMatchesSequenceCounter(
                sessionStartEpochMs = sessionStartEpochMs,
                sequenceNumber = currentSequenceNumber,
                sequenceObservedAtMs = observedAtMs,
                sequenceUnitMs = SEQUENCE_UNIT_MS,
                toleranceMs = MAX_SESSION_TIMELINE_SEQUENCE_DRIFT_MS,
            )
        ) {
            if (loggedSessionTimelineDriftMs != 0L) {
                Log.i(TAG, "Session timeline agrees with sequence counter again; resuming session-derived timestamps")
                loggedSessionTimelineDriftMs = 0L
            }
            return true
        }
        if (loggedSessionTimelineDriftMs != driftMs) {
            loggedSessionTimelineDriftMs = driftMs
            Log.w(
                TAG,
                "Distrusting session timeline: start=$sessionStartEpochMs seq=$currentSequenceNumber " +
                    "implies $expectedObservedAtMs but the counter was read at $observedAtMs " +
                    "(drift=${driftMs / 60000L}min); anchoring off the live sequence instead"
            )
        }
        return false
    }

    private fun canUseSessionTimeline(anchorTimeMs: Long): Boolean {
        if (sessionStartEpochMs <= 0L) {
            return false
        }
        if (currentSequenceNumber < 0) {
            return true
        }
        val currentCandidate = sessionStartEpochMs + currentSequenceNumber.toLong() * SEQUENCE_UNIT_MS
        if (currentCandidate <= 0L) {
            return false
        }
        return currentCandidate in
            (anchorTimeMs - MAX_SESSION_TIMESTAMP_PAST_DRIFT_MS)..(anchorTimeMs + MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS)
    }

    private fun hasConfirmedLiveSession(): Boolean {
        if (lastGlucoseReceiptRealtimeMs > 0L) {
            return true
        }
        if (currentSequenceNumber > 0) {
            return true
        }
        return launcherState == ICanHealthConstants.LAUNCHER_STATE_RUNNING
    }

    private fun hasObservedLiveMeasurement(): Boolean {
        return lastGlucoseReceiptRealtimeMs > 0L ||
            lastHandledLiveSequence > 0 ||
            lastHandledLiveTimestampMs > 0L
    }

    private fun canStartAuthenticatedHistoryBackfill(): Boolean {
        if (launcherState == ICanHealthConstants.LAUNCHER_STATE_WARMUP) return false
        if (hasObservedLiveMeasurement()) {
            return true
        }
        if (currentSequenceNumber < readingIntervalMinutes()) {
            return false
        }
        return hasStartedOrWarmupSession()
    }

    private fun logUnhandledHistoryPayload(reason: String, data: ByteArray) {
        Log.w(
            TAG,
            "$reason during ${historyBackfillPhase.name.lowercase()} phase len=${data.size} hex=${data.toHexString()}"
        )
    }

    private fun logSkippedUnanchoredHistory(sequenceNumber: Int, source: String) {
        Log.w(TAG, "Skipping iCan $source history record seq=$sequenceNumber; no trusted timestamp anchor")
    }

    private fun hasStartedOrWarmupSession(): Boolean {
        if (hasConfirmedLiveSession()) {
            return true
        }
        if (sessionStartEpochMs > 0L) {
            return true
        }
        return launcherState == ICanHealthConstants.LAUNCHER_STATE_WARMUP
    }

    private fun shouldAttemptStandaloneStart(): Boolean {
        if (!isAuthenticated || startCommandIssuedThisConnection) {
            return false
        }
        // If we have a confirmed live session or a valid session start timestamp,
        // the sensor is already properly activated — no need to start again.
        if (hasConfirmedLiveSession()) {
            return false
        }
        if (sessionStartEpochMs > 0L) {
            return false
        }
        // Normal path: IDLE sensor needs 0x1A to enter WARMUP.
        // Recovery path: sensor already in WARMUP but no session start time was ever
        // written (half-activated state — can happen if a previous app session sent
        // 0x1A but disconnected before writing session start time, or if the sensor
        // firmware auto-transitions to WARMUP after being worn for a period). In
        // that case, we still send 0x1A — if the firmware accepts it idempotently,
        // the existing success handler writes session start; if it rejects it, the
        // failure handler (below) writes session start directly.
        return launcherState == ICanHealthConstants.LAUNCHER_STATE_IDLE ||
            launcherState == ICanHealthConstants.LAUNCHER_STATE_WARMUP
    }

    private fun shouldUseAuthenticatedContinuousReconnect(): Boolean {
        if (!isAuthenticated && !hasAuthenticatedReconnectHint) {
            return false
        }
        if (startCommandIssuedThisConnection && !hasStartedOrWarmupSession()) {
            return false
        }
        loadPersistedCoveredEdge()
        if (persistedCoveredSequence >= readingIntervalMinutes() && persistedCoveredTimestampMs > 0L) {
            return false
        }
        if (refreshPersistedHistoryTailTimestamp() > 0L) {
            return false
        }
        return !hasObservedLiveMeasurement()
    }

    private fun resolveStandaloneStartTimeMs(): Long {
        val nowMs = System.currentTimeMillis()
        return nowMs - (nowMs % 1000L)
    }

    private fun maybeIssueStandaloneStart(): Boolean {
        if (!shouldAttemptStandaloneStart()) {
            return false
        }
        if (charSessionStart == null || charSpecificOps == null) {
            Log.w(TAG, "Cannot issue standalone start without session-start/auth characteristics")
            return false
        }
        startCommandIssuedThisConnection = true
        pendingStartTimeEpochMs = resolveStandaloneStartTimeMs()
        phase = Phase.STARTING_SENSOR
        setUiStatus(UiStatusKind.CONFIGURING)
        Log.i(
            TAG,
            "Launcher state=0x${"%02X".format(launcherState)} with no session start — issuing standalone start command"
        )
        enqueueOp(GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, ICanHealthConstants.CMD_START_SENSOR))
        drainGattQueue()
        return true
    }

    private fun shouldRefreshStaticDeviceInfo(): Boolean {
        return serialFromDevice.isNullOrBlank() ||
            vendorModelName.isBlank() ||
            vendorFirmwareVersion.isBlank() ||
            vendorSoftwareVersion.isBlank()
    }

    private fun shouldRefreshSessionMetadata(): Boolean {
        return forceSessionMetadataRefresh ||
            sessionStartEpochMs <= 0L ||
            launcherState < 0 ||
            currentSequenceNumber < 0 ||
            lastGlucoseReceiptRealtimeMs <= 0L
    }

    private fun resolveNativeShellStartTimeSec(): Long {
        val startMs = when {
            sessionStartEpochMs > 0L -> sessionStartEpochMs
            sensorstartmsec > 0L -> sensorstartmsec
            pendingStartTimeEpochMs > 0L -> pendingStartTimeEpochMs
            else -> 0L
        }
        return if (startMs > 0L) startMs / 1000L else 0L
    }

    private fun prepareNativeMirrorWindow(
        nativeName: String,
        anchorTimestampSec: Long,
        mayRebase: Boolean = true,
    ): Long {
        if (nativeName.isBlank() || anchorTimestampSec <= 0L) {
            return 0L
        }
        val windowStartSec =
            (anchorTimestampSec - (NATIVE_MIRROR_STREAM_WINDOW_SEC - SEQUENCE_UNIT_MS / 1000L)).coerceAtLeast(0L)
        if (windowStartSec <= 0L) {
            return 0L
        }
        if (!mayRebase) {
            return windowStartSec
        }
        val sensorPtr = resolveNativeSensorPtr(SerialNumber)
        val currentNativeStartSec = if (sensorPtr != 0L) {
            runCatching { Natives.getSensorStartmsecFromSensorptr(sensorPtr) / 1000L }
                .getOrDefault(0L)
        } else {
            0L
        }
        if (currentNativeStartSec in 1 until windowStartSec) {
            // The phone's short native mirror can be rebuilt from Room. On
            // Wear this is the history store itself, and an iCan shell can
            // have substantially more capacity than the phone mirror window.
            if (Applic.isWearable) {
                val capacity = Natives.getSensorStreamCapacity(nativeName)
                // A failed lookup isn't evidence that the store is full.
                if (capacity <= 0 ||
                    ICanHealthHistoryPolicy.nativeSlotFits(currentNativeStartSec, anchorTimestampSec, capacity)
                ) {
                    return currentNativeStartSec
                }
            }
            Log.i(TAG, "Rebasing iCan native mirror window from $currentNativeStartSec to $windowStartSec for $nativeName")
            Natives.rebaseDirectStreamWindow(nativeName, windowStartSec)
        }
        return windowStartSec
    }

    private fun adoptNativeSensorIfAppropriate(sensorId: String, nativeName: String) {
        if (nativeName.isBlank()) {
            return
        }
        val current = runCatching { Natives.lastsensorname() }.getOrNull()
        val brokenAlias = ICanHealthConstants.legacyBrokenNativeAlias(sensorId)
        val currentMatchesSameSensor = !current.isNullOrBlank() &&
            ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(sensorId, current)
        val shouldAdopt = current.isNullOrBlank() ||
            (provisionalSensorIdForAdoption != null && current == provisionalSensorIdForAdoption) ||
            (brokenAlias != null && brokenAlias.equals(current, ignoreCase = true)) ||
            (currentMatchesSameSensor && !nativeName.equals(current, ignoreCase = true))
        if (!shouldAdopt) {
            return
        }
        runCatching { Natives.setcurrentsensor(nativeName) }
            .onFailure { Log.stack(TAG, "adoptNativeSensorIfAppropriate(setcurrentsensor)", it) }
        provisionalSensorIdForAdoption = null
    }

    private fun ensureNativeDataptr(sensorId: String) {
        val canonicalSensorId = ICanHealthConstants.canonicalSensorId(sensorId)
        if (canonicalSensorId.isBlank() || ICanHealthConstants.isProvisionalSensorId(canonicalSensorId)) {
            return
        }
        if (dataptr != 0L) {
            val previousDataptr = dataptr
            dataptr = 0L
            runCatching { Natives.freedataptr(previousDataptr) }
                .onFailure { Log.stack(TAG, "ensureNativeDataptr(freedataptr)", it) }
        }
        prepareNativeSensor(canonicalSensorId)
    }

    private fun prepareNativeSensor(canonicalSensorId: String) {
        if (canonicalSensorId.isBlank() || ICanHealthConstants.isProvisionalSensorId(canonicalSensorId)) return
        declareNativeLifetime(
            nativeCreationSensorName(canonicalSensorId),
            resolveNativeShellStartTimeSec()
        )
        val nativeName = resolveExistingNativeSensorName(canonicalSensorId)
            ?: nativeCreationSensorName(canonicalSensorId)
        adoptNativeSensorIfAppropriate(canonicalSensorId, nativeName)
        applyNativeSensorMetadata()
    }

    /**
     * Create the native shell already sized for how long an iCan sensor actually runs.
     *
     * Poll geometry comes from `info->days` with a 15-day floor, so a sensor rated 15 that keeps
     * going — which iCan hardware does, out to the 28-day status cap this driver already assumes
     * everywhere else — walks off the end of its own poll map on day 15: `validPollIndex()` starts
     * refusing and every live write is dropped, with nothing user-visible to say why.
     * `pollStorageSize()` documents that failure against Ottai's rating extending to 28/30, and
     * both Ottai and Anytime declare their duration through `setSensorWearDays` to avoid it. iCan
     * never did, so every iCan sensor was capped at its rated life while the card promised 28
     * days.
     *
     * Geometry is only recomputed when a shell is constructed, so the capacity has to be
     * requested here, at creation — an already-open mapping cannot grow.
     */
    private fun declareNativeLifetime(name: String, startSec: Long) {
        val days = resolvedProfile().advisoryExpectedDays
        if (days <= 0) {
            runCatching { Natives.ensureSensorShell(name, startSec) }
                .onFailure { Log.stack(TAG, "ensureNativeDataptr(ensureSensorShell)", it) }
            runCatching { Natives.setSensorManagedFamily(name, ManagedSensorUiFamily.ICAN.nativeCode) }
                .onFailure { Log.stack(TAG, "ensureNativeDataptr(setSensorManagedFamily)", it) }
            return
        }
        val key = "$name:$days"
        val alreadyDeclared = nativeLifetimeDeclaredFor == key
        val minimumRecords = days * 24 * 60
        runCatching {
            if (Natives.ensureSensorShellWithCapacity(name, startSec, minimumRecords) == 0L) {
                Natives.ensureSensorShell(name, startSec)
            }
            Natives.setSensorManagedFamily(name, ManagedSensorUiFamily.ICAN.nativeCode)
            if (alreadyDeclared) {
                return@runCatching
            }
            Natives.setSensorWearDays(name, days)
            if (!Natives.hasSensorStreamCapacity(name, minimumRecords)) {
                Log.e(
                    TAG,
                    "native poll capacity below $minimumRecords for $name; readings past day " +
                        "${minimumRecords / (24 * 60)} will be dropped instead of stored"
                )
            } else {
                Log.i(TAG, "Declared $days-day native lifetime for $name ($minimumRecords records)")
            }
            nativeLifetimeDeclaredFor = key
        }.onFailure { Log.stack(TAG, "declareNativeLifetime", it) }
    }

    private fun nativeCreationSensorName(sensorId: String): String =
        ICanHealthConstants.canonicalSensorId(sensorId)

    private fun nativeLookupSensorName(sensorId: String): String? =
        ICanHealthConstants.nativeLookupSensorAlias(sensorId)

    private fun resolveExistingNativeSensorName(sensorId: String): String? {
        if (sensorId.isBlank() || ICanHealthConstants.isProvisionalSensorId(sensorId)) {
            return null
        }
        val canonicalName = nativeCreationSensorName(sensorId)
        val preferredAlias = nativeLookupSensorName(sensorId)
        val brokenAlias = ICanHealthConstants.legacyBrokenNativeAlias(sensorId)
        val activeSensors = runCatching { Natives.activeSensors() }.getOrNull()
        activeSensors
            ?.firstOrNull { canonicalName.equals(it, ignoreCase = true) }
            ?.takeIf { !it.isNullOrBlank() }
            ?.let { return it }

        runCatching { Natives.lastsensorname() }
            .getOrNull()
            ?.takeIf { canonicalName.equals(it, ignoreCase = true) && activeSensors?.any { active -> active.equals(it, ignoreCase = true) } == true }
            ?.let { return it }

        activeSensors
            ?.firstOrNull { preferredAlias != null && preferredAlias.equals(it, ignoreCase = true) }
            ?.takeIf { !it.isNullOrBlank() }
            ?.let { return it }

        activeSensors
            ?.firstOrNull {
                ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(sensorId, it) &&
                    (brokenAlias == null || !brokenAlias.equals(it, ignoreCase = true))
            }
            ?.takeIf { !it.isNullOrBlank() }
            ?.let { return it }

        return null
    }

    private fun resolveNativeSensorPtr(sensorId: String): Long {
        if (sensorId.isBlank() || ICanHealthConstants.isProvisionalSensorId(sensorId)) {
            return 0L
        }
        if (dataptr != 0L) {
            val currentSensorPtr = runCatching { Natives.getsensorptr(dataptr) }
                .onFailure { Log.stack(TAG, "resolveNativeSensorPtr(getsensorptr)", it) }
                .getOrDefault(0L)
            if (currentSensorPtr != 0L) {
                return currentSensorPtr
            }
        }
        val existingNativeName = resolveExistingNativeSensorName(sensorId)
            ?: return 0L
        return runCatching { Natives.str2sensorptr(existingNativeName) }
            .onFailure { Log.stack(TAG, "resolveNativeSensorPtr(str2sensorptr)", it) }
            .getOrDefault(0L)
    }

    /**
     * A reading recovered after a reconnect is the current one until the next live packet.
     * Without this the alerts kept evaluating the older live reading until it timed out.
     */
    private fun publishRecoveredCurrentReading(recovered: List<ICanHealthHistoryReading>) {
        val newest = synchronized(currentReadingLock) {
            ICanHealthHistoryPolicy.newerCurrentReading(
                recovered, latestDriverReadingTimestampMs, System.currentTimeMillis(), Notify.glucosetimeout,
            )?.also {
                latestDriverGlucoseMgdl = it.glucoseMgdl
                latestDriverReadingTimestampMs = it.timestampMs
            }
        } ?: return
        Log.i(TAG, "Recovered seq=${newest.sequenceNumber} is the current reading; checking alerts")
        runCatching { AlertRuntimeManager.ensureMonitoring() }
            .onFailure { Log.stack(TAG, "publishRecoveredCurrentReading", it) }
    }

    private fun rememberDriverCurrentReading(glucoseMgdl: Float, timestampMs: Long) {
        if (!glucoseMgdl.isFinite() || glucoseMgdl <= 0f || timestampMs <= 0L) {
            return
        }
        synchronized(currentReadingLock) {
            if (timestampMs < latestDriverReadingTimestampMs) {
                return
            }
            latestDriverGlucoseMgdl = glucoseMgdl
            latestDriverReadingTimestampMs = timestampMs
        }
        if (!hasLocalPersistedRecord()) {
            scheduleMirrorHistoryMerge()
        }
    }

    private fun scheduleForegroundNotificationRefresh() {
        handler.removeCallbacks(foregroundNotificationRefreshRunnable)
        handler.postDelayed(foregroundNotificationRefreshRunnable, DRIVER_NOTIFICATION_REFRESH_DELAY_MS)
    }

    @Synchronized
    private fun beginServiceDiscovery(gatt: BluetoothGatt, reason: String) {
        if (gatt !== mBluetoothGatt || phase != Phase.DISCOVERING_SERVICES) {
            return
        }
        if (serviceDiscoveryHandled) {
            return
        }
        if (serviceDiscoveryStarted) {
            Log.d(TAG, "Service discovery already started for $SerialNumber ($reason)")
            return
        }
        serviceDiscoveryStarted = true
        if (!gatt.discoverServices()) {
            serviceDiscoveryStarted = false
            Log.e(TAG, "Failed to start service discovery ($reason)")
            gatt.disconnect()
        }
    }

    private fun applyNativeSensorMetadata() {
        val sensorPtr = resolveNativeSensorPtr(SerialNumber)
        if (sensorPtr == 0L) {
            return
        }
        if (!isAwaitingBindingIdentity() && dataptr != 0L && !mActiveDeviceAddress.isNullOrEmpty()) {
            runCatching { Natives.setDeviceAddress(dataptr, mActiveDeviceAddress) }
                .onFailure { Log.stack(TAG, "applyNativeSensorMetadata(setDeviceAddress)", it) }
        }
        if (dataptr != 0L) {
            runCatching { Natives.unfinishSensor(dataptr) }
                .onFailure { Log.stack(TAG, "applyNativeSensorMetadata(unfinishSensor)", it) }
        }
        if (sessionStartEpochMs > 0L) {
            sensorstartmsec = sessionStartEpochMs
        } else if (sensorstartmsec <= 0L) {
            sensorstartmsec = if (dataptr != 0L) {
                runCatching { Natives.getSensorStartmsec(dataptr) }.getOrDefault(0L)
            } else {
                runCatching { Natives.getSensorStartmsecFromSensorptr(sensorPtr) }.getOrDefault(0L)
            }
        }
    }

    private fun computeReconnectPlan(nowMs: Long): ReconnectPlan {
        if (canUseHistoryPastEndedStatusCap() && !hasRecentOperationalData(nowMs)) {
            return ReconnectPlan(
                delayMs = ICAN_LOSS_SIGNAL_SHOWTIME_MS,
                exactAlarm = false,
                reason = "iCan reports vendor-ended capped status; probing periodically",
                refreshSessionMetadata = true
            )
        }
        if (shouldUseAuthenticatedContinuousReconnect()) {
            return ReconnectPlan(
                delayMs = AUTHENTICATED_RECONNECT_DELAY_MS,
                exactAlarm = false,
                reason = "Authenticated session reconnect"
            )
        }
        if (hasObservedLiveMeasurement() || hasStartedOrWarmupSession()) {
            return ReconnectPlan(
                delayMs = AUTHENTICATED_RECONNECT_DELAY_MS,
                exactAlarm = false,
                reason = "Maintaining active session"
            )
        }
        if (lastGlucoseReceiptRealtimeMs <= 0L) {
            return ReconnectPlan(
                delayMs = FIRST_VALUE_BRUTE_RECONNECT_DELAY_MS,
                exactAlarm = false,
                reason = "Still acquiring first live reading — brute-forcing"
            )
        }
        val intervalMs = readingIntervalMs()
        val expectedReadingAtMs = lastGlucoseReceiptRealtimeMs + intervalMs
        val missedCycles = if (nowMs > expectedReadingAtMs + NEXT_READING_BRUTE_GRACE_WINDOW_MS) {
            ((nowMs - (expectedReadingAtMs + NEXT_READING_BRUTE_GRACE_WINDOW_MS)) / intervalMs) + 1L
        } else {
            0L
        }
        return ReconnectPlan(
            delayMs = NEXT_READING_BRUTE_RECONNECT_DELAY_MS,
            exactAlarm = false,
            reason = when {
                missedCycles > 0L -> "Missed $missedCycles reading windows — brute-forcing reconnect"
                else -> "Still acquiring first stable cadence — brute-forcing"
            },
            refreshSessionMetadata = missedCycles > 0L
        )
    }

    private fun parseDeviceInfoString(data: ByteArray): String {
        if (data.isEmpty()) return ""
        return buildString(data.size) {
            for (byte in data) {
                val code = byte.toInt() and 0xFF
                if (code == 0) break
                if (code in 0x20..0x7E) {
                    append(code.toChar())
                }
            }
        }.trim()
    }

    private fun enqueueOp(op: GattOp) {
        gattQueue.add(op)
    }

    private fun drainGattQueue() {
        if (gattOpActive || gattQueue.isEmpty()) return
        val gatt = mBluetoothGatt ?: return
        val op = gattQueue.poll() ?: return
        gattOpInFlight = op
        gattOpActive = true
        gattOpTimeoutRunnable?.let { handler.removeCallbacks(it) }
        val timeout = Runnable { handleGattOperationTimeout(gatt, op) }
        gattOpTimeoutRunnable = timeout
        handler.postDelayed(timeout, GATT_OP_TIMEOUT_MS)

        when (op) {
            is GattOp.EnableNotify -> {
                val char = findCharacteristic(ICanHealthConstants.CGM_SERVICE, op.charUuid) ?: run {
                    Log.w(TAG, "EnableNotify missing ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                    return
                }
                gatt.setCharacteristicNotification(char, true)
                val cccd = char.getDescriptor(ICanHealthConstants.CCCD) ?: run {
                    Log.w(TAG, "EnableNotify missing CCCD ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                    return
                }
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (!gatt.writeDescriptor(cccd)) {
                    Log.e(TAG, "EnableNotify writeDescriptor failed ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                }
            }

            is GattOp.EnableIndicate -> {
                val char = findCharacteristic(ICanHealthConstants.CGM_SERVICE, op.charUuid) ?: run {
                    Log.w(TAG, "EnableIndicate missing ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                    return
                }
                gatt.setCharacteristicNotification(char, true)
                val cccd = char.getDescriptor(ICanHealthConstants.CCCD) ?: run {
                    Log.w(TAG, "EnableIndicate missing CCCD ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                    return
                }
                cccd.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                if (!gatt.writeDescriptor(cccd)) {
                    Log.e(TAG, "EnableIndicate writeDescriptor failed ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                }
            }

            is GattOp.Write -> {
                if (op.correctCodeOwner != null) {
                    // Delayed/queued chunks must still belong to the current authenticated chain.
                    // In particular, production may have resumed while chunk zero was waiting.
                    val serial = ICanHealthConstants.normalizeOnboardingDeviceSn(onboardingDeviceSn)
                    val eligibility = ICanHealthProvisioningPolicy.eligibility(lastSensorInfoMarker, serial)
                    val eligible = eligibility == ICanHealthProvisioningPolicy.Eligibility.FRESH ||
                        (correctCodeRepairChain && eligibility == ICanHealthProvisioningPolicy.Eligibility.INSTALLED_TABLE)
                    val currentOwner = correctCodeChunks === op.correctCodeOwner
                    if (!currentOwner || !correctCodeChainActive || stop || uiPaused || !isAuthenticated ||
                        !eligible || serial != correctCodeFactorySerial ||
                        lastAuthChallenge?.contentEquals(correctCodeChallenge ?: byteArrayOf()) != true ||
                        (correctCodeRepairChain && op.correctCodeIndex == 0 &&
                            provisioningRepairDecision() != ICanHealthProvisioningPolicy.RepairDecision.RETRY)) {
                        if (currentOwner) resetCorrectCodeState()
                        finishGattOp()
                        return
                    }
                }
                val char = findCharacteristic(op.serviceUuid, op.charUuid) ?: run {
                    Log.w(TAG, "Write missing ${op.charUuid} in ${op.serviceUuid}")
                    if (op.charUuid == ICanHealthConstants.RACP) {
                        finishHistoryTransfer("RACP characteristic unavailable", HISTORY_TRANSPORT_COOLDOWN_MS)
                        finishGattOp()
                        return
                    }
                    gattOpActive = false
                    drainGattQueue()
                    return
                }
                Log.i(TAG, "WIRE tx write ${shortUuid(op.charUuid)} ${op.data.toHexString()}")
                char.value = op.data
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                gattWriteInFlight = op
                val started = if (op.correctCodeOwner != null && op.correctCodeIndex == 0) {
                    repairState.startWrite(
                        repair = correctCodeRepairChain,
                        marker = lastSensorInfoMarker,
                        counterCapped = canUseHistoryPastEndedStatusCap(),
                        nowMs = SystemClock.elapsedRealtime(),
                    ) { gatt.writeCharacteristic(char) }
                } else {
                    gatt.writeCharacteristic(char)
                }
                if (!started) {
                    Log.e(TAG, "Write failed to start ${op.charUuid} in ${op.serviceUuid}")
                    if (op.charUuid == ICanHealthConstants.RACP) {
                        finishHistoryTransfer("RACP write could not start", HISTORY_TRANSPORT_COOLDOWN_MS)
                        finishGattOp()
                        return
                    }
                    if (op.correctCodeOwner != null) resetCorrectCodeState()
                    gattWriteInFlight = null
                    gattOpActive = false
                    drainGattQueue()
                } else if (op.charUuid == ICanHealthConstants.CGM_SPECIFIC_OPS &&
                    op.data.contentEquals(ICanHealthConstants.CMD_REQUEST_CHALLENGE)
                ) {
                    authChallengeCount++
                    Log.i(TAG, "iCan authentication challenge #$authChallengeCount (link=$connectionCount)")
                } else if (op.correctCodeOwner != null) {
                    correctCodePendingDispatched = true
                    if (correctCodeRepairChain && op.correctCodeIndex == 0) {
                        Log.i(TAG, "CorrectCode repair ${repairState.attemptCount()}/${ICanHealthProvisioningPolicy.MAX_REPAIR_ATTEMPTS} started (seq=$currentSequenceNumber)")
                    }
                }
            }

            is GattOp.Read -> {
                val service = gatt.getService(op.serviceUuid)
                val char = service?.getCharacteristic(op.charUuid) ?: run {
                    if (rejectUnverifiedBindingCandidate("read characteristic missing before identity verification")) return
                    Log.w(TAG, "Read missing ${op.charUuid} in ${op.serviceUuid}")
                    gattOpActive = false
                    drainGattQueue()
                    return
                }
                if (!gatt.readCharacteristic(char)) {
                    if (rejectUnverifiedBindingCandidate("read failed to start before identity verification")) return
                    Log.e(TAG, "Read failed to start ${op.charUuid}")
                    gattOpActive = false
                    drainGattQueue()
                }
            }
        }
    }

    private fun reconnectAlarmPendingIntent(flags: Int, token: Long = scheduledReconnectToken, triggerAtMs: Long = scheduledReconnectAtMs): PendingIntent? {
        val appContext = Applic.app ?: return null
        val serial = SerialNumber.takeIf { it.isNotBlank() } ?: return null
        val address = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        val intent = Intent(appContext, ICanHealthReconnectReceiver::class.java).apply {
            action = ICanHealthReconnectReceiver.ACTION_ICAN_RECONNECT
            putExtra(ICanHealthReconnectReceiver.EXTRA_SERIAL, serial)
            putExtra(ICanHealthReconnectReceiver.EXTRA_TOKEN, token)
            putExtra(ICanHealthReconnectReceiver.EXTRA_TRIGGER_AT_MS, triggerAtMs)
            if (address != null) {
                putExtra(ICanHealthReconnectReceiver.EXTRA_ADDRESS, address)
            }
        }
        return PendingIntent.getBroadcast(
            appContext,
            serial.hashCode(),
            intent,
            flags or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleReconnectAlarm(delayMs: Long, token: Long, triggerAtMs: Long): Boolean {
        cancelReconnectAlarm()
        if (delayMs < RECONNECT_ALARM_MIN_DELAY_MS || stop) {
            return false
        }
        val appContext = Applic.app ?: return false
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        try {
            val pendingIntent = reconnectAlarmPendingIntent(PendingIntent.FLAG_UPDATE_CURRENT, token, triggerAtMs) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            }
            Log.d(TAG, "Scheduled reconnect wake alarm in ${delayMs}ms for $SerialNumber")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule reconnect alarm: ${e.message}")
            return false
        }
    }

    private fun cancelReconnectAlarm() {
        val appContext = Applic.app ?: return
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            val pendingIntent = reconnectAlarmPendingIntent(PendingIntent.FLAG_NO_CREATE) ?: return
            alarmManager.cancel(pendingIntent)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun cancelScheduledReconnect() {
        scheduledReconnectToken += 1L
        scheduledReconnectRunnable?.let { handler.removeCallbacks(it) }
        scheduledReconnectRunnable = null
        scheduledReconnectAtMs = 0L
        cancelReconnectAlarm()
    }

    @Synchronized
    private fun scheduleReconnect(plan: ReconnectPlan) {
        cancelScheduledReconnect()
        if (stop) {
            return
        }
        val triggerAtMs = System.currentTimeMillis() + plan.delayMs
        val token = scheduledReconnectToken
        scheduledReconnectAtMs = triggerAtMs
        Log.i(TAG, "${plan.reason} (delay=${plan.delayMs}ms)")
        if (plan.exactAlarm && scheduleReconnectAlarm(plan.delayMs, token, triggerAtMs)) {
            return
        }
        val runnable = Runnable {
            handleScheduledReconnect(token, "handler")
        }
        scheduledReconnectRunnable = runnable
        handler.postDelayed(runnable, plan.delayMs)
    }

    private fun handleScheduledReconnect(token: Long, source: String) {
        synchronized(this) {
            if (token != scheduledReconnectToken || scheduledReconnectAtMs <= 0L) {
                return
            }
            scheduledReconnectRunnable?.let { handler.removeCallbacks(it) }
            scheduledReconnectRunnable = null
            scheduledReconnectAtMs = 0L
            cancelReconnectAlarm()
        }
        if (stop || phase != Phase.IDLE || mBluetoothGatt != null) {
            return
        }
        Log.d(TAG, "Reconnect $source fired for $SerialNumber")
        connectDevice(0)
    }

    private fun clearGattTransportState(
        clearReconnect: Boolean = true,
        clearServices: Boolean = true,
    ) {
        finishTemperatureProbe("clearing transport")
        lastSensorInfoMarker = null
        resetCorrectCodeState()
        clearPendingCalibration()
        cancelBalancedPriorityRetry()
        gattQueue.clear()
        gattOpActive = false
        gattOpInFlight = null
        gattWriteInFlight = null
        resetNoDataWatchdog()
        resetHistoryTransferProgress()
        missingHistoryEdge = null
        historyCoverageQuery = null
        handler.removeCallbacks(postMeasurementDisconnectRunnable)
        handler.removeCallbacks(sensorInfoFallbackRunnable)
        handler.removeCallbacks(mtuRequestTimeoutRunnable)
        gattOpTimeoutRunnable?.let { handler.removeCallbacks(it) }
        gattOpTimeoutRunnable = null
        if (clearReconnect) {
            cancelScheduledReconnect()
        }
        if (clearServices) {
            cgmService = null
            disService = null
            charMeasurement = null
            charStatus = null
            charSessionStart = null
            charRacp = null
            charSpecificOps = null
        }
    }

    private fun resetConnectionAttemptState() {
        phase = Phase.IDLE
        consecutiveSilentConnectTimeouts = 0
        isAuthenticated = false
        authAttempted = false
        postAuthSetupStarted = false
        finishTemperatureProbe("resetting connection")
        interruptHistoryTransfer("resetting connection")
        historyTimedOutThisConnection = false
        historyCoverageQuery = null
        historyCoverageChecked = false
        coveredHistorySequences = emptySet()
        storedHistoryTailSequence = -1
        glucoseHistoryImportedRecordCount = 0
        historyImport.discardIncoming()
        lastAuthChallenge = null
        resetCorrectCodeState()
        clearPendingCalibration()
        authRetryCount = 0
        receivedGlucoseThisConnection = false
        currentSequenceObservedAtMs = 0L
        startCommandIssuedThisConnection = false
        pendingStartTimeEpochMs = 0L
        awaitingMtuNegotiation = false
        negotiatedMtu = 23
        acceptedConnectionPriority = null
        priorityTransitionTarget = null
        cancelBalancedPriorityRetry()
        handler.removeCallbacks(setupPriorityTimeout)
        serviceDiscoveryStarted = false
        serviceDiscoveryHandled = false
    }

    private fun restoreStreamingPriority(reason: String) {
        if (phase != Phase.STREAMING || historyBackfillRequested || historyCoverageQuery != null || uiPaused || stop) return
        handler.removeCallbacks(setupPriorityTimeout)
        requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, reason)
    }

    @Synchronized
    private fun requestConnectionPriority(priority: Int, reason: String) {
        val gatt = mBluetoothGatt ?: return
        if (stop || uiPaused || priority == priorityTransitionTarget) return
        cancelBalancedPriorityRetry()
        priorityTransitionTarget = priority
        if (priority == acceptedConnectionPriority) return
        if (tryConnectionPriority(gatt, priority, reason) || priority != BluetoothGatt.CONNECTION_PRIORITY_BALANCED) {
            return
        }
        // One deferred retry for this transition. A new burst or GATT cancels it.
        val retry = Runnable {
            synchronized(this) {
                balancedPriorityRetry = null
                if (gatt === mBluetoothGatt && !historyBackfillRequested && !stop && !uiPaused &&
                    priorityTransitionTarget == priority
                ) {
                    tryConnectionPriority(gatt, priority, "$reason, retry")
                }
            }
        }
        balancedPriorityRetry = retry
        handler.postDelayed(retry, BALANCED_PRIORITY_RETRY_MS)
    }

    private fun tryConnectionPriority(gatt: BluetoothGatt, priority: Int, reason: String): Boolean {
        val label = if (priority == BluetoothGatt.CONNECTION_PRIORITY_HIGH) "HIGH" else "BALANCED"
        val accepted = runCatching { gatt.requestConnectionPriority(priority) }
            .onFailure { Log.stack(TAG, "requestConnectionPriority($label, $reason)", it) }
            .getOrDefault(false)
        if (accepted) acceptedConnectionPriority = priority
        Log.i(TAG, "Requested BLE priority=$label accepted=$accepted link=$connectionCount ($reason)")
        return accepted
    }

    private fun cancelBalancedPriorityRetry() {
        balancedPriorityRetry?.let { handler.removeCallbacks(it) }
        balancedPriorityRetry = null
    }

    internal fun handleReconnectAlarm(token: Long) {
        handleScheduledReconnect(token, "alarm")
    }

    private fun finishGattOp() {
        gattOpTimeoutRunnable?.let { handler.removeCallbacks(it) }
        gattOpTimeoutRunnable = null
        gattOpInFlight = null
        gattWriteInFlight = null
        gattOpActive = false
        drainGattQueue()
        maybeHandleQueueDrained()
    }

    private fun maybeHandleQueueDrained() {
        if (gattOpActive || gattQueue.isNotEmpty()) {
            return
        }
        if (rejectUnverifiedBindingCandidate("setup queue drained without a verified serial")) return
        when (phase) {
            Phase.AUTH_PRIME -> {
                if (charSpecificOps != null && !authAttempted) {
                    authAttempted = true
                    phase = Phase.AUTH_HANDSHAKE
                    setUiStatus(UiStatusKind.AUTHENTICATING)
                    enqueueOp(GattOp.Write(ICanHealthConstants.CGM_SPECIFIC_OPS, ICanHealthConstants.CMD_REQUEST_CHALLENGE))
                    drainGattQueue()
                } else {
                    hasAuthenticatedReconnectHint = false
                    startPostAuthSetup("no-auth-characteristic")
                }
            }

            Phase.POST_AUTH_SETUP -> {
                if (maybeIssueStandaloneStart()) {
                    return
                }
                phase = Phase.STREAMING
                if (lastSensorInfoMarker == 0xffff) scheduleCorrectCodeWrite()
                setUiStatus(UiStatusKind.CONNECTED)
                requestHistoryBackfill()
                restoreStreamingPriority("setup finished")
                scheduleNoDataWatchdogIfNeeded()
            }

            Phase.STARTING_SENSOR -> {
                phase = Phase.STREAMING
                setUiStatus(UiStatusKind.CONNECTED)
                requestHistoryBackfill()
                restoreStreamingPriority("setup finished")
                scheduleNoDataWatchdogIfNeeded()
            }

            Phase.STREAMING -> {
                requestHistoryBackfill()
                restoreStreamingPriority("streaming")
            }
            else -> Unit
        }
    }

    private fun findCharacteristic(serviceUuid: UUID, uuid: UUID): BluetoothGattCharacteristic? {
        val service = when (serviceUuid) {
            ICanHealthConstants.CGM_SERVICE -> cgmService
            ICanHealthConstants.DEVICE_INFO_SERVICE -> disService
            else -> mBluetoothGatt?.getService(serviceUuid)
        }
        return service?.getCharacteristic(uuid)
    }

    private fun expectsLiveGlucose(): Boolean =
        phase == Phase.STREAMING && !stop && !uiPaused &&
            launcherState != ICanHealthConstants.LAUNCHER_STATE_WARMUP &&
            (launcherState != ICanHealthConstants.LAUNCHER_STATE_ENDED ||
                (canUseHistoryPastEndedStatusCap() && hasRecentOperationalData())) &&
            hasConfirmedLiveSession()

    private fun currentNoDataDeadline(): Long {
        // An active RACP transfer can legitimately keep live notifications quiet. Give it
        // time while new records arrive, without treating the transfer as live glucose.
        val historyProgress = lastHistoryProgressElapsedMs
        return if (historyBackfillRequested && historyProgress > 0L) {
            maxOf(noDataDeadlineElapsedMs, historyProgress + NO_DATA_WATCHDOG_MS)
        } else {
            noDataDeadlineElapsedMs
        }
    }

    private fun trackHistoryTransferProgress(sequenceNumber: Int) {
        synchronized(decodedHistorySequences) {
            if (!historyBackfillRequested || sequenceNumber < 0) return
            historyDecodedRecordCount++
            if (decodedHistorySequences[sequenceNumber]) return
            decodedHistorySequences.set(sequenceNumber)
            lastHistoryProgressElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    private fun resetHistoryTransferProgress() {
        synchronized(decodedHistorySequences) {
            decodedHistorySequences.clear()
            lastHistoryProgressElapsedMs = 0L
            historyDecodedRecordCount = 0
            historyPayloadCount = 0
            historyUndecodedPayloadCount = 0
        }
        historyUnanchoredSequences.clear()
    }

    private fun scheduleNoDataWatchdogIfNeeded() {
        if (!expectsLiveGlucose()) {
            resetNoDataWatchdog()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (noDataDeadlineElapsedMs == 0L) noDataDeadlineElapsedMs = now + NO_DATA_WATCHDOG_MS
        handler.removeCallbacks(noDataWatchdog)
        handler.postDelayed(noDataWatchdog, (currentNoDataDeadline() - now).coerceAtLeast(0L))
    }

    private fun resetNoDataWatchdog() {
        handler.removeCallbacks(noDataWatchdog)
        noDataDeadlineElapsedMs = 0L
    }

    @Synchronized
    fun destroy() {
        stop = true
        rejectUnverifiedBindingCandidate("manager destroyed before identity verification")
        handler.removeCallbacksAndMessages(null)
        historyWorker.removeCallbacksAndMessages(null)
        cancelScheduledReconnect()
        try {
            mBluetoothGatt?.disconnect()
        } catch (_: Throwable) {
        }
        try {
            mBluetoothGatt?.close()
        } catch (_: Throwable) {
        }
        mBluetoothGatt = null
        try {
            handlerThread.quitSafely()
            historyThread.quitSafely()
        } catch (_: Throwable) {
        }
    }
}

internal fun ByteArray.toHexString(): String =
    joinToString(" ") { "%02X".format(it) }
