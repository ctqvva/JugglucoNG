// AnytimeBleManager.kt — BLE manager for Anytime / Yuwell CT3 transmitters.
//
// Lifecycle (CT3, the simplest case):
//
//   1. connectDevice → GATT connect
//   2. STATE_CONNECTED → request MTU 211, then discoverServices
//   3. onServicesDiscovered → find service (legacy 0xFFF0 or proprietary 0x1000)
//                            and enable notifications on the notify char (CCCD)
//   4. onDescriptorWrite:
//        if persisted bound flag is set: write reset
//        else if family ∈ CT3_PLUS / CT3_YUWELL / CT3_ULTRASONIC / CT4:
//             write transmitterFormal — handles voltage switch
//             CT4 + QR voltage mode 1 follows the official app and skips
//             modifyVoltage entirely, going straight to check
//        else: write check
//   5. RX 0x05 (check) → batt + IW + age check → write {0x03,...} setDate
//   6. RX 0x03/0x04 (setDate ack) → write {0x06} init
//   7. RX 0x06 (init ack) → mark bound, write {0x0F} lowPower, schedule pull
//   8. Steady state:
//        TX pushes {0x07, ...} N raw records each cadence → run algorithm
//        Phone may write {0x08, idLo, idHi} to backfill any missed ids
//   9. On disconnect: ReconnectManagement equivalent — exponential backoff
//
// Calibration:
//   - QR scan → AnytimeAlgorithm.decodeQr → store K/R; push {0x0B,K,R} only
//     for factory calibration QRs, not GS1/UDI package labels.
//   - Fingerstick {0x09, mmolInt, mmolFrac/10}
//
// Reset / unbind:
//   - {0x11} reset_request — answered with bind state; we do not drop GATT
//   - {0x0A} unbind_request — full session teardown

package tk.glucodata.drivers.anytime

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.NightscoutUploadWake
import tk.glucodata.NotificationHistorySource
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorStatusText
import tk.glucodata.drivers.ManagedSensorViewModeStore
import tk.glucodata.drivers.VirtualGlucoseSensorBridge
import tk.glucodata.drivers.ManagedSensorUiFamily

@SuppressLint("MissingPermission")
class AnytimeBleManager(
    serial: String,
    dataptr: Long,
) : SuperGattCallback(serial, dataptr, SENSOR_GEN), AnytimeDriver {

    companion object {
        private const val TAG = AnytimeConstants.TAG

        /** SuperGattCallback generation tag. Same as MQ/iCan/AiDex. */
        const val SENSOR_GEN = 0

        /**
         * Shortest rated life any Anytime chemistry carries (the shortest-rated
         * family, endNumber 3380 × 3 min = 7.04 d). A QR-decoded figure below this
         * cannot be a real sensor life, so it is treated as a mis-decode and the
         * family profile wins.
         */
        private const val MIN_PLAUSIBLE_LIFETIME_DAYS = 7

        private const val ACTIVE_SESSION_RECONNECT_DELAY_MS = 2_000L

        /**
         * How long a soft reconnect waits between closing the old GATT and opening
         * a new one.
         *
         * Defensive, and not a proven mechanism. What the 2026-09-09 CT5 trace shows
         * is that reconnecting 250ms after close() produced a visibly unhealthy
         * session — two onMtuChanged callbacks for a single requestMtu, service
         * discovery taking 8s where the clean retry two minutes later took under one,
         * and the link dropped with GATT_FAILURE (257) a second after the low-power
         * ack. The likely reading is that close() had not finished unregistering the
         * old client, since BluetoothGatt.close() returns before the stack is done
         * with it; the trace does not establish that, and neither duplicate callback
         * proves a second registered client on its own.
         *
         * Widening the gap is cheap either way — the reconnect is already 250ms late
         * and nothing waits on it — while the failure it guards against cost ~90s of
         * blind reconnects. Making the GATT lifecycle itself safe against overlapping
         * attempts would be the real fix.
         */
        private const val SOFT_RECONNECT_SETTLE_MS = 750L
        private const val SERVICE_DISCOVERY_TIMEOUT_MS = 15_000L

        /**
         * Only a fallback. Service discovery is normally started from onMtuChanged;
         * this is how long to wait for it before discovering anyway, for stacks that
         * never deliver the callback. Kept above the slowest MTU exchange seen on the
         * CT-14 reference sensor (~2.4s): discovering earlier re-races the exchange.
         */
        private const val MTU_CALLBACK_FALLBACK_MS = 4_000L
        /**
         * Same fallback for CT3-Ultrasonic, whose chips wedge if discoverServices()
         * is issued before onMtuChanged completes. 3000ms is the value proven
         * against a live CT3-Ultrasonic (FW V1300, streaming Iw/Ib/T telemetry).
         */
        private const val ULTRASONIC_MTU_CALLBACK_FALLBACK_MS = 3_000L
        private const val SERVICE_DISCOVERY_HARD_RECOVERY_DELAY_MS = 5_000L
        private const val SERVICE_DISCOVERY_RETRY_DELAY_MS = 1_500L
        private const val MAX_SERVICE_DISCOVERY_RETRIES = 2
        private const val SERVICE_DISCOVERY_BOND_RECOVERY_THRESHOLD = 2
        private const val SERVICE_DISCOVERY_FORCE_SCAN_THRESHOLD = 3
        private const val FORCE_SCAN_RECONNECT_WINDOW_MS = 2L * 60L * 1000L
        private const val FORCE_SCAN_RETRY_MS = 30_000L

        /** No-data watchdog multiplier applied to readingIntervalMinutes. */
        private const val NO_DATA_WATCHDOG_MULTIPLIER = 4L

        /** Watchdog after init — if no push/pull within 3.5× readingInterval, re-pull. */
        private const val PULL_FALLBACK_MULTIPLIER = 3L

        /** Backfill loop: gap between consecutive pulls when records keep arriving. */
        private const val HISTORY_PULL_BATCH_DELAY_MS = 10L

        /**
         * CT5 pull pacing. 10 ms is fine for a two-record gap but hammers a
         * marginal link: in the 2026-08-17 trace a back-to-back 0..59 replay was
         * followed by GATT status 147. Live reception outranks history, so CT5
         * paces its requests.
         */
        private const val CT5_HISTORY_PULL_BATCH_DELAY_MS = 400L

        /** Bounded retries for a CT5 history timeout within one GATT session. */
        private const val CT5_HISTORY_MAX_TIMEOUTS_PER_CONNECTION = 3
        private const val CT5_HISTORY_RETRY_BACKOFF_MS = 3_000L
        private const val CT5_GAP_MAX_FAILED_SESSIONS = 3

        /** One CT5 reconnect repairs at most this many ids (24 h at 3 min). */
        private const val CT5_MAX_GAP_REPAIR_RECORDS = 480

        /**
         * One CT-14 reconnect repairs at most this many ids (3 h at 3 min).
         *
         * The sensor keeps only its own recent history and a CT-14 outage is
         * usually a phone-side freeze, so a bounded tail covers what is still
         * recoverable without turning a reconnect into a session replay.
         */
        private const val CT2_MAX_GAP_REPAIR_RECORDS = 60

        /**
         * Stop a CT-14 manual backfill after this many consecutive valid
         * `0x47 id=0xFFFF` responses with no recovered reading in between, so
         * an unservable historical tail cannot burn GATT traffic forever.
         */
        private const val CT2_MANUAL_MAX_CONSECUTIVE_SENTINELS = CT2_MAX_GAP_REPAIR_RECORDS

        /**
         * CT5 history waits until the streaming session has held together this
         * long. A 0x37 issued seconds after the handshake — or on top of a live
         * ACK — is exactly what the 2026-08-20 trace turned into a disconnect
         * loop. The gap is persisted, so waiting costs nothing but latency.
         */
        private const val CT5_HISTORY_LINK_SETTLE_MS = 45_000L

        /** Re-check for a settled link / free GATT this often before giving up on a pass. */
        private const val CT5_HISTORY_SETTLE_RETRY_MS = 15_000L

        /** A write with no completion callback by now is assumed abandoned. */
        private const val WRITE_IN_FLIGHT_STALE_MS = 5_000L
        private const val GATT_WRITE_RETRY_DELAY_MS = 80L

        /**
         * Grace after a successful handshake before a loss-of-signal alarm armed
         * from the *previous* reading may tear the link down. Covers one full
         * cadence slot plus slack, so a just-recovered session gets the chance to
         * receive its next scheduled push.
         */
        private const val RECONNECT_GRACE_SLACK_MS = 90_000L

        /** Official CT2.5/CT3A/CT4 0x22 history request batch size. */
        private const val HISTORY_PULL_SERIES_COUNT = 15

        /** Do not let a lost streaming-history response wedge the backfill loop forever. */
        private const val HISTORY_PULL_TIMEOUT_MS = 8_000L

        /** How many empty pull responses in a row count as "caught up". */
        private const val HISTORY_EMPTY_RESPONSES_TO_STOP = 2

        /** Avoid immediately re-pulling the same caught-up id after wake/reconnect churn. */
        private const val HISTORY_CAUGHT_UP_COOLDOWN_MS = 2L * 60L * 1000L

        /** Exact/near-exact Room timestamp guard for repeated provisional catch-up imports. */
        private const val HISTORY_ROOM_IMPORT_NEAR_DUPLICATE_MS = 1L

        /** Reset → reconnect grace period. */
        private const val RESET_RECONNECT_DELAY_MS = 700L

        /** Check / setDate / init each get a per-frame timeout. */
        private const val PROTOCOL_FRAME_TIMEOUT_MS = 8_000L

        /** Android may deliver CCCD callbacks late after Bluetooth toggles; do not write while descriptor op is still pending. */
        private const val CCCD_WRITE_TIMEOUT_MS = 4_000L

        /** Bound for manually recovering a half-open GATT that never reported STATE_DISCONNECTED. */
        private const val STALE_GATT_RECOVERY_MS = 20_000L

        /** Legacy Yuwell JNI returns 0 until it has enough warmup history. */
        private const val NATIVE_HISTORY_WARMUP_RECORDS = 20

        /** Keep the last calibration result visible in the Sensor card long enough to notice. */
        private const val CALIBRATION_STATUS_TTL_MS = 60L * 60L * 1000L
        private const val MAX_REFERENCE_CALIBRATION_RECORDS = 12

        /**
         * Trend/noise gate window for manual calibration (AnytimeCalibrationPolicy).
         * Not RE'd from Reference App — only the acceptance thresholds are; see
         * AnytimeTrendEstimator.
         */
        private const val CALIBRATION_TREND_WINDOW_MS = 20L * 60L * 1000L

        /**
         * Fresh installs should become useful quickly, then continue filling older
         * history in the background. Full-prefix backfill can still be several
         * hundred records, so recent tail stays first even with batched pulls.
         */
        private const val FRESH_AUTO_BACKFILL_RECORDS = 24

        /** Small pause between the quick recent tail and the older full-prefix fill. */
        private const val FRESH_OLDER_BACKFILL_DELAY_MS = 2_000L

        /** Treat a live glucose id this far behind restored state as a new sensor session. */
        private const val GLUCOSE_ID_ROLLBACK_RESET_THRESHOLD = 48

        /** Some CT4 units do not ACK init; do not wait for the next 3-minute push if we can resume from cache. */
        private const val INIT_NO_ACK_STREAMING_GRACE_MS = 650L

        /** Tiny private cache for UI-only telemetry that is not part of the raw algorithm state. */
        private const val TELEMETRY_PREFS = "anytime_ble_telemetry"
        private const val TELEMETRY_BATTERY_VOLTS_PREFIX = "battery_volts_"

        /** CT2 battery is a percent in the record/check bytes, not volts. */
        private const val TELEMETRY_BATTERY_PERCENT_PREFIX = "battery_percent_"

        /** Refresh check-frame telemetry after reconnect settles, then hourly. */
        private const val TELEMETRY_CHECK_INTERVAL_MS = 60L * 60L * 1000L
        private const val TELEMETRY_CHECK_RETRY_DELAY_MS = 60_000L
        private const val TELEMETRY_CHECK_QUIET_MS = 10_000L
        private const val TELEMETRY_CHECK_AFTER_RECONNECT_LIVE_PUSHES = 2

        /** Check-frame age counter is seconds for CT4/Anytime v3 traces. */
        private const val SENSOR_AGE_COUNTER_TO_MS = 1_000L

        /** Values exposed through AnytimeCurrentSnapshot are mmol/L, while native history uses mg/dL. */
        private const val MGDL_TO_MMOLL = 1f / 18f

        /** Precise mg/dL-per-mmol/L factor used for what the user sees and calibrates against. */
        private const val MGDL_PER_MMOLL_DISPLAY = 18.0182f

        private const val CT5_END_CYCLE_DISCONNECT_DELAY_MS = 750L
        private const val CT5_END_CYCLE_RESTART_DELAY_MS = 15_000L
    }

    enum class Phase { IDLE, CONNECTING, DISCOVERING, HANDSHAKING, STREAMING }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    private val handlerThread = HandlerThread("Anytime-$serial").also { it.start() }
    private val handler = Handler(handlerThread.looper)

    private var primaryService: BluetoothGattService? = null
    private var charNotify: BluetoothGattCharacteristic? = null
    private var charWrite: BluetoothGattCharacteristic? = null
    private var primaryServiceUuid: UUID = AnytimeConstants.SERVICE_PRIMARY

    @Volatile private var familyEntry: AnytimeConstants.FamilyEntry = AnytimeConstants.FAMILY_UNKNOWN
    @Volatile private var profile: AnytimeProfile = AnytimeProfileResolver.resolve()
    @Volatile private var qr: AnytimeQrCalibration? = null
    @Volatile private var voltageFlag: Int = 0
    @Volatile private var transmitterVersion: String = ""

    @Volatile private var lastGlucoseId: Int = -1
    @Volatile private var lastGlucoseAtMs: Long = 0L
    @Volatile private var lastGlucoseMgdlTimes10: Int = 0
    @Volatile private var lastRawMgdl: Float = Float.NaN
    @Volatile private var sensorStartAtMs: Long = 0L
    @Volatile private var glucoseTimelineStartAtMs: Long = 0L
    @Volatile private var warmupStartedAtMs: Long = 0L
    @Volatile private var lastBatteryVolts: Float = 0f
    @Volatile private var lastCt2BatteryPercent: Int = -1
    @Volatile private var lastIwNa: Float = 0f
    @Volatile private var lastIbNa: Float = 0f
    @Volatile private var lastTemperatureC: Float = 0f
    // Cached from every live frame, glucose or not: a transmitter that has stopped
    // computing glucose still reports these, and they are the only telemetry left.
    @Volatile private var lastCeVoltageMv: Int = Int.MIN_VALUE
    @Volatile private var lastBatteryRaw: Int = Int.MIN_VALUE
    @Volatile private var lastPolarisationMv: Triple<Int, Int, Int>? = null
    private val ct5RawScale = AnytimeCt5RawScale()
    private val ct5LiveClock = AnytimeCt5LiveClock()
    /** Most recent algorithm output — for diagnostics (5 electrode voltages,
     *  IIR-filtered currents, sensitivity coefficient, K_BASE/K_AUTO). */
    @Volatile private var lastAlgorithmResult: AnytimeAlgorithm.Result? = null
    @Volatile private var lastReferenceBgMgdlTimes10: Int = 0
    @Volatile private var lastReferenceBgGlucoseId: Int = 0

    /** Last CalibrationAccess.getRevision() seen; mirrors SibionicsBleManager's field of the same name. */
    @Volatile private var calibrationRevision: Long = 0L
    @Volatile private var lastReferenceAppliedGlucoseId: Int = 0
    @Volatile private var referenceCalibrationRecords: List<AnytimeReferenceCalibrationRecord> = emptyList()
    @Volatile private var calibrationStatusText: String = ""
    @Volatile private var calibrationStatusAtMs: Long = 0L
    @Volatile private var calibrationStatusClearAfterGlucoseId: Int = 0
    @Volatile private var lastAlgorithmCalibrationStatus: Int =
        AnytimeCalibrationPolicy.CALIBRATION_STATUS_UNKNOWN
    @Volatile private var packetsSinceInit: Int = 0
    @Volatile private var bound: Boolean = false
    @Volatile private var reconnectReason: String = ""
    @Volatile private var serviceDiscoveryHandled: Boolean = false
    @Volatile private var serviceDiscoveryRetryCount: Int = 0
    @Volatile private var serviceDiscoveryRequestInFlight: Boolean = false
    @Volatile private var serviceDiscoveryFailureStreak: Int = 0
    @Volatile private var forceScanReconnectUntilMs: Long = 0L
    @Volatile private var forceScanResultAddress: String = ""
    @Volatile private var forceScanResultAtMs: Long = 0L
    @Volatile private var pendingCccdGatt: BluetoothGatt? = null
    @Volatile private var lastConnectRequestAtMs: Long = 0L

    /** What direct connects to this transmitter have actually achieved so far. */
    private val connectMode = AnytimeConnectModeState()

    /** How many GATT sessions in a row established a link and then delivered nothing. */
    private val sessionChurn = AnytimeSessionChurnState()

    /**
     * Guards the per-session flags below. Recovery runs on the handler thread and
     * `onConnectionStateChange` on the BLE callback thread, so setting the outcome
     * has to be check-and-set under one lock rather than two volatile reads.
     */
    private val sessionLock = Any()

    /** Proof of life for the current GATT session; read by [recordSessionOutcome]. */
    @Volatile private var sessionDeliveredData: Boolean = false

    /** Starts true: until a connection is established there is no session to judge. */
    @Volatile private var sessionOutcomeRecorded: Boolean = true

    @Volatile private var pendingFingerstickMgdl: Int = -1
    @Volatile private var pendingFingerstickTargetGlucoseId: Int = -1
    @Volatile private var pendingKrPush: Boolean = false
    @Volatile private var lastProtocolFrameAtMs: Long = 0L
    @Volatile private var lastProtocolFrameTag: String = ""
    @Volatile private var ct4HandshakeFallbackStep: Int = 0
    @Volatile private var postVoltagePlainControlFrames: Boolean = false
    @Volatile private var ct5CipherKey: Int = -1
    @Volatile private var ct5RandomA: IntArray? = null
    @Volatile private var ct5RandomB: IntArray? = null
    @Volatile private var ct5TempId: String = ""
    @Volatile private var ct5VoltagePayload: Boolean = false
    @Volatile private var ct5ReconnectDateAfterIdentity: Boolean = false

    /**
     * Highest CT5 id the sensor has delivered a glucose value for. Warm-up ids
     * move [lastGlucoseId] but never this, so gap repair asks for the ids that
     * are genuinely missing.
     */
    @Volatile private var ct5HighestImportedId: Int = -1

    /** Outstanding CT5 gap repair, persisted so a restart resumes it. */
    @Volatile private var ct5PendingGapFromId: Int = -1
    @Volatile private var ct5PendingGapStopBeforeId: Int = -1

    /**
     * Outstanding CT-14 gap repair. In memory only: the range is re-derived from
     * the next live id, and a process restart is the one case where the hole is
     * accepted as lost rather than replayed.
     */
    @Volatile private var ct2PendingGapFromId: Int = -1
    @Volatile private var ct2PendingGapStopBeforeId: Int = -1
    @Volatile private var ct2RunRecoveredCount: Int = 0
    @Volatile private var ct2RunSentinelIds: Int = 0
    @Volatile private var ct2ConsecutiveSentinelIds: Int = 0
    @Volatile private var ct2ManualBackfillNextStopBefore: Int = -1
    @Volatile private var ct2ManualBackfillTotalMissing: Int = 0
    @Volatile private var ct2ManualBackfillChecked: Int = 0
    @Volatile private var ct2ManualBackfillRecovered: Int = 0
    @Volatile private var ct2ManualBackfillSentinelIds: Int = 0
    /**
     * Set when a CT2 `0x55` pull times out or is dropped on the current GATT
     * session; cleared in [clearGattReferences]. Because `0x47 id=0xFFFF` carries
     * no requested id, a later sentinel on the same session cannot be attributed
     * safely to the current pull id.
     */
    @Volatile private var ct2SentinelAdvancementAmbiguous: Boolean = false
    /** Set when an ambiguous sentinel pauses CT2 repair; cleared in [clearGattReferences]. */
    @Volatile private var ct2GapPausedForSession: Boolean = false
    private val ct5SkippedHistoryIds = linkedSetOf<Int>()
    private val ct5ResolvedHistoryIds = linkedSetOf<Int>()
    private var ct5GapFailureTracker = AnytimeCt5GapFailureTracker(CT5_GAP_MAX_FAILED_SESSIONS)

    /**
     * Android allows one outstanding GATT write. An optional history pull must
     * never be issued on top of a live-push ACK — that write returns false, and
     * used to be treated as a dead link.
     */
    @Volatile private var writeInFlight: Boolean = false
    @Volatile private var lastWriteStartedAtMs: Long = 0L
    private data class PendingGattWrite(
        val bytes: ByteArray,
        val tag: String,
        val expectResponse: Boolean,
        val gatt: BluetoothGatt,
        val priority: AnytimeGattWritePriority,
        val onWritten: (() -> Unit)? = null,
        val onDropped: (() -> Unit)? = null,
        val enqueuedAtMs: Long = System.currentTimeMillis(),
    )
    private val pendingGattWrites = ArrayList<PendingGattWrite>()
    @Volatile private var activeGattWrite: PendingGattWrite? = null
    @Volatile private var protocolResponseInFlight: Boolean = false
    @Volatile private var protocolResponseRequestOpcode: Byte = 0

    /** Set while a CT5 history batch is being committed, so imports are counted, not logged one by one. */
    @Volatile private var activeHistoryTally: AnytimeCt5HistoryBatchTally? = null

    /** Any protocol-valid CT5 live frame, glucose or warm-up — proof the sensor is alive. */
    @Volatile private var lastLiveFrameAtMs: Long = 0L

    /** When the current GATT session entered STREAMING (0 when not streaming). */
    @Volatile private var streamingSinceMs: Long = 0L
    /** Any CT5 0x35/0x37 notification, parsed or not: only a bound, measuring transmitter sends one. */
    @Volatile private var ct5LastDataRxAtMs: Long = 0L

    private val ct5HistoryHealth = AnytimeCt5HistoryHealth(
        maxTimeoutsPerConnection = CT5_HISTORY_MAX_TIMEOUTS_PER_CONNECTION,
        retryBackoffMs = CT5_HISTORY_RETRY_BACKOFF_MS,
    )
    @Volatile private var ct5EndCycleRestartPending: Boolean = false
    @Volatile private var ct5EndCycleWriteConfirmed: Boolean = false
    @Volatile private var ct5EndCycleAccepted: Boolean = false
    @Volatile private var ct5EndCycleBindProbePending: Boolean = false
    @Volatile private var ct5EndCycleVariantIndex: Int = 0
    @Volatile private var ct5EndCycleReRegisterInFlight: Boolean = false
    @Volatile private var ct5EndCycleReRegisterDone: Boolean = false
    @Volatile private var ct5EndCycleSsnInFlight: Boolean = false
    @Volatile private var ct5EndCycleInternalDisconnect: Boolean = false
    @Volatile private var ct5EndCycleInternalReconnect: Boolean = false
    private val ct5Random = SecureRandom()
    // Native Yuwell algorithm inputs have no start-id field; the raw arrays must
    // represent glucose ids from 0..current. Keep the full session history.
    private val rawAlgorithmWindow = java.util.TreeMap<Int, AnytimeRawRecord>()
    private val pendingNativeRecomputeIds = java.util.TreeSet<Int>()

    /** True only when this process restored an existing Anytime session cache. */
    @Volatile private var restoredGlucoseState: Boolean = false

    /** Native/current.dat already existed even if AnytimeRegistry was wiped by delete/re-add. */
    @Volatile private var nativeBackingExistedAtRestore: Boolean = false

    /** Fresh sessions first get a short recent tail, then the older prefix in background. */
    @Volatile private var freshPostLiveBackfillStarted: Boolean = false
    @Volatile private var freshOlderBackfillStarted: Boolean = false
    @Volatile private var pendingFreshOlderBackfillStartId: Int = -1

    // ---- History backfill loop state ----
    @Volatile private var historyBackfillActive: Boolean = false
    @Volatile private var historyEmptyResponsesInARow: Int = 0
    @Volatile private var historyLastPulledId: Int = -1
    @Volatile private var historyPullInFlight: Boolean = false
    @Volatile private var historyPullInFlightStartId: Int = -1
    @Volatile private var historyPullInFlightCount: Int = 0
    @Volatile private var historyPullInFlightWasLegacySeries: Boolean = false
    @Volatile private var legacySeriesHistorySupported: Boolean = true
    @Volatile private var ct5SingleRecordHistoryOnly: Boolean = false
    @Volatile private var historyStopBeforeId: Int = Int.MAX_VALUE
    @Volatile private var historyBackfillReason: String = ""
    @Volatile private var historyBackfillStartedAfterGlucoseId: Int = -1
    private val historyCaughtUpCooldown = AnytimeHistoryCaughtUpCooldown(HISTORY_CAUGHT_UP_COOLDOWN_MS)
    private val historyRoomImportBuffer = AnytimeHistoryRoomImportBuffer()

    // If a long one-by-one history pull is interrupted by BLE loss, keep the
    // range and resume it after the next successful handshake/reset instead of
    // silently abandoning the backfill.
    @Volatile private var interruptedBackfillReason: String = ""
    @Volatile private var interruptedBackfillFromId: Int = -1
    @Volatile private var interruptedBackfillStopBeforeId: Int = Int.MAX_VALUE

    /** Count down live pushes after bound reconnect before probing battery telemetry. */
    @Volatile private var telemetryLivePushesUntilCheck: Int = -1

    @Volatile private var viewModeValue: Int = restoreInitialViewMode(serial, dataptr)

    override var viewMode: Int
        get() = viewModeValue
        set(value) {
            val normalized = ManagedSensorViewModeStore.sanitize(value)
            viewModeValue = normalized
            ManagedSensorViewModeStore.write(Applic.app, SerialNumber, normalized)
            applyViewModeToNative(normalized)
        }

    // ---- Restore from persistence ----

    fun restoreFromPersistence(context: Context) {
        val id = SerialNumber ?: return
        nativeBackingExistedAtRestore = hasExistingNativeBacking(context, id)
        viewMode = ManagedSensorViewModeStore.read(context, id, viewModeValue)
        val cachedDeviceName = AnytimeRegistry.loadDeviceName(context, id)
        familyEntry = AnytimeProfileResolver.familyEntry(cachedDeviceName)
        profile = AnytimeProfileResolver.resolve(cachedDeviceName)
        val k = AnytimeRegistry.loadKValue(context, id)
        val r = AnytimeRegistry.loadRValue(context, id)
        val rawQr = AnytimeRegistry.loadQrContent(context, id)
        if (rawQr.isNotBlank()) {
            qr = AnytimeAlgorithm.decodeQr(rawQr) ?: qr ?: synthesiseQr(rawQr, k, r)
        } else if (k > 0f || r > 0f) {
            qr = synthesiseQr("", k, r)
        }
        qr?.k?.takeIf { it > 0f }?.let { k0 ->
            AnytimeRegistry.loadCalibratorState(context, id)?.let { state ->
                AnytimeAlgorithm.restoreCalibratorState(id, k0, state)
            }
        }
        AnytimeRegistry.loadCt3NativeState(context, id)?.let { encoded ->
            AnytimeAlgorithm.restoreNativePortState(id, encoded)
        }
        voltageFlag = AnytimeRegistry.loadVoltageFlag(context, id)
        transmitterVersion = AnytimeRegistry.loadTransmitterVersion(context, id)
        val persistedLastGlucoseId = AnytimeRegistry.loadLastGlucoseId(context, id)
        sensorStartAtMs = AnytimeRegistry.loadSensorStartAt(context, id)
        glucoseTimelineStartAtMs = restoredTimelineStartMs(
            persistedTimelineStartMs = AnytimeRegistry.loadTimelineStartAt(context, id),
            persistedSensorStartMs = sensorStartAtMs,
            persistedLastGlucoseId = persistedLastGlucoseId,
        )
        warmupStartedAtMs = AnytimeRegistry.loadWarmupStartedAt(context, id)
        bound = AnytimeRegistry.loadBound(context, id)
        lastReferenceBgMgdlTimes10 = AnytimeRegistry.loadReferenceBgMgdlTimes10(context, id)
        lastReferenceBgGlucoseId = AnytimeRegistry.loadReferenceBgGlucoseId(context, id)
        lastReferenceAppliedGlucoseId = AnytimeRegistry.loadReferenceBgAppliedGlucoseId(context, id)
        referenceCalibrationRecords = restoreReferenceCalibrationRecords(context, id)
        calibrationRevision = tk.glucodata.CalibrationAccess.getRevision()
        ct5CipherKey = AnytimeRegistry.loadCt5CipherKey(context, id)
        ct5RandomB = AnytimeRegistry.loadCt5RandomB(context, id)
        ct5TempId = AnytimeRegistry.loadCt5TempId(context, id)
        ct5RawScale.restore(
            AnytimeRegistry.loadCt5RawScale(context, id),
            AnytimeRegistry.loadCt5RawScaleSamples(context, id),
        )
        ct5HighestImportedId = AnytimeRegistry.loadCt5HighestImportedId(context, id)
        AnytimeRegistry.loadCt5PendingGap(context, id)?.let { gap ->
            ct5PendingGapFromId = gap[0]
            ct5PendingGapStopBeforeId = gap[1]
        }
        synchronized(ct5SkippedHistoryIds) {
            ct5SkippedHistoryIds.clear()
            ct5SkippedHistoryIds.addAll(AnytimeRegistry.loadCt5SkippedHistoryIds(context, id))
        }
        synchronized(ct5ResolvedHistoryIds) {
            ct5ResolvedHistoryIds.clear()
            ct5ResolvedHistoryIds.addAll(AnytimeRegistry.loadCt5ResolvedHistoryIds(context, id))
        }
        AnytimeRegistry.loadCt5GapFailure(context, id)?.let { failure ->
            ct5GapFailureTracker = AnytimeCt5GapFailureTracker(
                maxFailedSessions = CT5_GAP_MAX_FAILED_SESSIONS,
                restored = AnytimeCt5GapFailureSnapshot(failure[0], failure[1], failure[2]),
            )
        }
        val rawHistory = AnytimeRegistry.loadRawHistory(context, id)
        val rawMaxId = rawHistory.maxOfOrNull { it.glucoseId } ?: -1
        lastGlucoseId = sanitizeRestoredGlucoseId(
            persistedLastId = persistedLastGlucoseId,
            cachedRawMaxId = rawMaxId,
            rollbackThreshold = GLUCOSE_ID_ROLLBACK_RESET_THRESHOLD,
        )
        if (familyEntry.family == AnytimeConstants.Family.CT5 &&
            ct5HighestImportedId < 0 &&
            lastGlucoseId >= 0
        ) {
            // Sessions persisted before the import cursor existed: the old cursor
            // only ever advanced on stored glucose, so it is a safe seed and keeps
            // the first reconnect after an upgrade from looking like "nothing known".
            ct5HighestImportedId = lastGlucoseId
        }
        if (lastGlucoseId != persistedLastGlucoseId) {
            Log.w(
                TAG,
                "Restored Anytime cursor was ahead of cached raw history; using raw tail id=$lastGlucoseId " +
                        "instead of persisted id=$persistedLastGlucoseId"
            )
        }
        synchronized(rawAlgorithmWindow) {
            rawAlgorithmWindow.clear()
            rawHistory.forEach { rawAlgorithmWindow[it.glucoseId] = it }
        }
        restoredGlucoseState = lastGlucoseId >= 0 || rawHistory.isNotEmpty()
        freshPostLiveBackfillStarted = false
        freshOlderBackfillStarted = false
        pendingFreshOlderBackfillStartId = -1
        lastBatteryVolts = loadCachedBatteryVolts(context, id)
        lastCt2BatteryPercent = loadCachedBatteryPercent(context, id)
    }

    private fun hasExistingNativeBacking(context: Context?, sensorId: String): Boolean {
        if (context == null || sensorId.isBlank()) return false
        val current = java.io.File(java.io.File(context.filesDir, "sensors/$sensorId"), "current.dat")
        return current.exists() && current.length() > 0L
    }

    private fun restoreInitialViewMode(sensorId: String, nativePtr: Long): Int {
        val nativeMode = if (nativePtr != 0L) {
            runCatching { Natives.getViewMode(nativePtr) }.getOrDefault(0)
        } else {
            0
        }
        return ManagedSensorViewModeStore.read(Applic.app, sensorId, nativeMode)
    }

    private fun applyViewModeToNative(mode: Int) {
        if (dataptr == 0L) return
        runCatching { Natives.setViewMode(dataptr, mode) }
            .onFailure { Log.stack(TAG, "applyViewModeToNative", it) }
    }

    private fun loadCachedBatteryVolts(context: Context?, sensorId: String): Float {
        if (context == null) return 0f
        return context
            .getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
            .getFloat(TELEMETRY_BATTERY_VOLTS_PREFIX + sensorId, 0f)
    }

    private fun saveCachedBatteryVolts(context: Context?, sensorId: String?, volts: Float) {
        if (context == null || sensorId.isNullOrBlank() || volts <= 0f) return
        context
            .getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putFloat(TELEMETRY_BATTERY_VOLTS_PREFIX + sensorId, volts)
            .apply()
    }

    private fun loadCachedBatteryPercent(context: Context?, sensorId: String): Int {
        if (context == null) return -1
        return context
            .getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
            .getInt(TELEMETRY_BATTERY_PERCENT_PREFIX + sensorId, -1)
    }

    private fun saveCachedBatteryPercent(context: Context?, sensorId: String?, percent: Int) {
        if (context == null || sensorId.isNullOrBlank() || percent !in 0..100) return
        context
            .getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(TELEMETRY_BATTERY_PERCENT_PREFIX + sensorId, percent)
            .apply()
    }

    /**
     * Record a CT2 battery percent from either the live `0x44` push or the `0x43`
     * self-test. Persisted so the card keeps showing it across restarts, between
     * the sparse live pushes, and warns once when it drops below the CT2 floor.
     */
    private fun setCt2BatteryPercent(percent: Int) {
        if (percent !in 0..100) return
        lastCt2BatteryPercent = percent
        saveCachedBatteryPercent(Applic.app, SerialNumber, percent)
        if (percent < AnytimeConstants.BATTERY_LOW_PERCENT_CT2) {
            Log.w(TAG, "CT2 low battery ($percent% < ${AnytimeConstants.BATTERY_LOW_PERCENT_CT2}%)")
        }
    }

    private fun synthesiseQr(raw: String, k: Float, r: Float): AnytimeQrCalibration =
        AnytimeQrCalibration(
            rawQr = raw,
            format = AnytimeQrCalibration.Format.B,
            k = if (k > 0f) k else 0.30f,
            r = if (r > 0f) r else 50f,
            lifeTime = AnytimeConstants.DEFAULT_RATED_LIFETIME_DAYS,
            productMonth = 0,
            productYear = 0,
            electrodeType = "",
            electrodeTecNo = "",
            enzymeTecNo = "",
            membraneTecNo = "",
            marketNo = "",
            serialNo = "",
            sensorNo = "",
            unitOrder = 0,
            voltageFlag = voltageFlag,
            calibrationCount = 0,
        )

    private fun restoreReferenceCalibrationRecords(
        context: Context,
        sensorId: String,
    ): List<AnytimeReferenceCalibrationRecord> {
        val persisted = AnytimeRegistry.loadReferenceBgHistory(context, sensorId)
        if (persisted.isNotEmpty()) {
            val latestApplied = persisted
                .firstOrNull { it.targetGlucoseId == lastReferenceBgGlucoseId }
                ?.appliedGlucoseId
                ?: 0
            if (latestApplied > lastReferenceAppliedGlucoseId) {
                lastReferenceAppliedGlucoseId = latestApplied
            }
            return persisted
        }
        if (lastReferenceBgMgdlTimes10 <= 0 || lastReferenceBgGlucoseId <= 0) return emptyList()
        return listOf(
            AnytimeReferenceCalibrationRecord(
                targetGlucoseId = lastReferenceBgGlucoseId,
                referenceMgdlTimes10 = lastReferenceBgMgdlTimes10,
                acceptedAtMs = 0L,
                appliedGlucoseId = lastReferenceAppliedGlucoseId,
            )
        )
    }

    private fun upsertReferenceCalibrationRecord(record: AnytimeReferenceCalibrationRecord) {
        if (record.targetGlucoseId <= 0 || record.referenceMgdlTimes10 <= 0) return
        referenceCalibrationRecords = (listOf(record) + referenceCalibrationRecords)
            .distinctBy { it.targetGlucoseId }
            .sortedWith(compareByDescending<AnytimeReferenceCalibrationRecord> { it.acceptedAtMs }
                .thenByDescending { it.targetGlucoseId })
            .take(MAX_REFERENCE_CALIBRATION_RECORDS)
    }

    private fun markReferenceCalibrationApplied(
        targetId: Int,
        sampleMs: Long,
        outputMgdlTimes10: Int,
    ) {
        if (targetId <= 0 || lastReferenceBgMgdlTimes10 <= 0) return
        var matched = false
        referenceCalibrationRecords = referenceCalibrationRecords.map { record ->
            if (record.targetGlucoseId == targetId) {
                matched = true
                record.copy(
                    appliedGlucoseId = targetId,
                    appliedAtMs = sampleMs,
                    outputMgdlTimes10 = outputMgdlTimes10,
                )
            } else {
                record
            }
        }
        if (!matched) {
            upsertReferenceCalibrationRecord(
                AnytimeReferenceCalibrationRecord(
                    targetGlucoseId = targetId,
                    referenceMgdlTimes10 = lastReferenceBgMgdlTimes10,
                    acceptedAtMs = 0L,
                    appliedGlucoseId = targetId,
                    appliedAtMs = sampleMs,
                    outputMgdlTimes10 = outputMgdlTimes10,
                )
            )
        }
    }

    private fun persistAlgorithmState() {
        val ctx = Applic.app ?: return
        val id = SerialNumber ?: return
        qr?.let {
            AnytimeRegistry.saveQrContent(ctx, id, it.rawQr)
            AnytimeRegistry.saveKValue(ctx, id, it.k)
            AnytimeRegistry.saveRValue(ctx, id, it.r)
            AnytimeRegistry.saveLifetimeDays(ctx, id, it.lifeTime)
        }
        AnytimeRegistry.saveVoltageFlag(ctx, id, voltageFlag)
        AnytimeRegistry.saveTransmitterVersion(ctx, id, transmitterVersion)
        AnytimeRegistry.saveBound(ctx, id, bound)
        AnytimeRegistry.saveLastGlucoseId(ctx, id, lastGlucoseId)
        AnytimeRegistry.saveSensorStartAt(ctx, id, sensorStartAtMs)
        AnytimeRegistry.saveTimelineStartAt(ctx, id, glucoseTimelineStartAtMs)
        AnytimeRegistry.saveWarmupStartedAt(ctx, id, warmupStartedAtMs)
        AnytimeRegistry.saveReferenceBgMgdlTimes10(ctx, id, lastReferenceBgMgdlTimes10)
        AnytimeRegistry.saveReferenceBgGlucoseId(ctx, id, lastReferenceBgGlucoseId)
        AnytimeRegistry.saveReferenceBgAppliedGlucoseId(ctx, id, lastReferenceAppliedGlucoseId)
        AnytimeRegistry.saveReferenceBgHistory(ctx, id, referenceCalibrationRecords)
        AnytimeRegistry.saveCalibratorState(ctx, id, AnytimeAlgorithm.snapshotCalibratorState(id))
        AnytimeRegistry.saveCt3NativeState(ctx, id, AnytimeAlgorithm.snapshotNativePortState(id))
        saveCachedBatteryVolts(ctx, id, lastBatteryVolts)
        AnytimeRegistry.saveRawHistory(ctx, id, synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.values.toList() })
        AnytimeRegistry.saveCt5CipherKey(ctx, id, ct5CipherKey)
        AnytimeRegistry.saveCt5RandomB(ctx, id, ct5RandomB)
        AnytimeRegistry.saveCt5TempId(ctx, id, ct5TempId)
        AnytimeRegistry.saveCt5RawScale(ctx, id, ct5RawScale.scale, ct5RawScale.samples)
        AnytimeRegistry.saveCt5HighestImportedId(ctx, id, ct5HighestImportedId)
        AnytimeRegistry.saveCt5PendingGap(ctx, id, ct5PendingGapFromId, ct5PendingGapStopBeforeId)
        AnytimeRegistry.saveCt5SkippedHistoryIds(
            ctx,
            id,
            synchronized(ct5SkippedHistoryIds) { ct5SkippedHistoryIds.toSet() },
        )
        AnytimeRegistry.saveCt5ResolvedHistoryIds(
            ctx,
            id,
            synchronized(ct5ResolvedHistoryIds) { ct5ResolvedHistoryIds.toSet() },
        )
        AnytimeRegistry.saveCt5GapFailure(ctx, id, ct5GapFailureTracker.snapshot())
    }

    // ---- Reconnect / watchdog ----

    private val reconnectRunnable = Runnable {
        if (stop) return@Runnable
        Log.i(TAG, "Reconnect requested: $reconnectReason")
        connectDevice(0)
    }

    private val ct5EndCycleDisconnectRunnable = Runnable {
        if (!ct5EndCycleRestartPending) return@Runnable
        Log.i(
            TAG,
            "CT5 end-cycle command sent; disconnecting before " +
                    "${CT5_END_CYCLE_RESTART_DELAY_MS}ms restart delay"
        )
        ct5EndCycleInternalDisconnect = true
        try {
            softDisconnect()
        } finally {
            ct5EndCycleInternalDisconnect = false
        }
        handler.postDelayed(ct5EndCycleReconnectRunnable, CT5_END_CYCLE_RESTART_DELAY_MS)
    }

    private val ct5EndCycleReconnectRunnable = Runnable {
        if (!ct5EndCycleRestartPending) return@Runnable
        Log.i(TAG, "CT5 end-cycle restart delay elapsed; reconnecting")
        ct5EndCycleRestartPending = false
        ct5EndCycleWriteConfirmed = false
        ct5EndCycleAccepted = false
        ct5EndCycleBindProbePending = false
        ct5EndCycleVariantIndex = 0
        ct5EndCycleReRegisterInFlight = false
        ct5EndCycleReRegisterDone = false
        ct5EndCycleSsnInFlight = false
        ct5EndCycleInternalReconnect = true
        try {
            softReconnect()
        } finally {
            ct5EndCycleInternalReconnect = false
        }
    }

    private fun cancelCt5EndCycleRestart(reason: String) {
        if (ct5EndCycleRestartPending) {
            Log.i(TAG, "Cancelling pending CT5 end-cycle restart: $reason")
        }
        ct5EndCycleRestartPending = false
        ct5EndCycleWriteConfirmed = false
        ct5EndCycleAccepted = false
        ct5EndCycleBindProbePending = false
        ct5EndCycleVariantIndex = 0
        ct5EndCycleReRegisterInFlight = false
        ct5EndCycleReRegisterDone = false
        ct5EndCycleSsnInFlight = false
        handler.removeCallbacks(ct5EndCycleDisconnectRunnable)
        handler.removeCallbacks(ct5EndCycleReconnectRunnable)
    }

    /**
     * Newest evidence the sensor is still delivering data. During CT5 warm-up
     * there is no glucose yet, but a valid 0x35 push every 3 minutes still means
     * the link is healthy — the watchdog must not treat that as no data.
     */
    private fun lastSensorDataAtMs(): Long = maxOf(lastGlucoseAtMs, lastLiveFrameAtMs)

    private val noDataWatchdog = Runnable {
        if (stop || phase != Phase.STREAMING) return@Runnable
        val lastReadingMs = lastSensorDataAtMs()
        if (lastReadingMs <= 0L) return@Runnable
        val elapsed = System.currentTimeMillis() - lastReadingMs
        if (elapsed < noDataWatchdogMs()) {
            armNoDataWatchdog()
            return@Runnable
        }
        Log.w(TAG, "No sensor data for ${elapsed / 1000}s — forcing reconnect")
        recoverGattAndReconnect("no-data watchdog", ACTIVE_SESSION_RECONNECT_DELAY_MS)
    }

    private val pullFallbackRunnable = Runnable {
        if (stop || phase != Phase.STREAMING) return@Runnable
        // If the transmitter went quiet, ask for the next id explicitly.
        if (lastGlucoseId >= 0) {
            writeFrame(pullGlucoseFrame(lastGlucoseId + 1), "pullGlucose(fallback)")
        }
        armPullFallback()
    }

    private val telemetryCheckRunnable = Runnable {
        if (stop || phase != Phase.STREAMING) return@Runnable
        if (historyBackfillActive || historyPullInFlight) {
            armTelemetryCheck(TELEMETRY_CHECK_RETRY_DELAY_MS)
            return@Runnable
        }
        val quietForMs = System.currentTimeMillis() - lastProtocolFrameAtMs
        if (lastProtocolFrameAtMs > 0L && quietForMs < TELEMETRY_CHECK_QUIET_MS) {
            armTelemetryCheck(TELEMETRY_CHECK_RETRY_DELAY_MS)
            return@Runnable
        }
        if (writeFrame(checkFrame(), "check(periodic-telemetry)", expectResponse = true)) {
            armTelemetryCheck(TELEMETRY_CHECK_INTERVAL_MS)
        } else {
            armTelemetryCheck(TELEMETRY_CHECK_RETRY_DELAY_MS)
        }
    }

    private fun armTelemetryCheck(delayMs: Long = TELEMETRY_CHECK_INTERVAL_MS) {
        handler.removeCallbacks(telemetryCheckRunnable)
        if (!stop) handler.postDelayed(telemetryCheckRunnable, delayMs)
    }

    private fun requestTelemetryAfterReconnectLivePushes() {
        telemetryLivePushesUntilCheck = TELEMETRY_CHECK_AFTER_RECONNECT_LIVE_PUSHES
        armTelemetryCheck(TELEMETRY_CHECK_INTERVAL_MS)
    }

    private fun maybeRunReconnectTelemetryAfterLivePush() {
        if (telemetryLivePushesUntilCheck <= 0) return
        telemetryLivePushesUntilCheck--
        if (telemetryLivePushesUntilCheck == 0) {
            telemetryLivePushesUntilCheck = -1
            armTelemetryCheck(1_000L)
        }
    }

    private val historyBackfillRunnable: Runnable = Runnable {
        if (stop || !historyBackfillActive) return@Runnable
        if (phase != Phase.STREAMING) return@Runnable
        if (historyPullInFlight) return@Runnable
        var nextId = nextBackfillIdSkippingCached((historyLastPulledId + 1).coerceAtLeast(0))
        if (shouldSuppressCaughtUpBackfill(nextId, historyStopBeforeId, historyBackfillReason)) {
            Log.d(TAG, "Backfill suppressed by caught-up cooldown ($historyBackfillReason, nextId=$nextId)")
            finishHistoryBackfill()
            return@Runnable
        }
        if (nextId >= historyStopBeforeId) {
            historyLastPulledId = maxOf(historyLastPulledId, nextId - 1)
            Log.i(TAG, "Backfill range complete ($historyBackfillReason, nextId=$nextId stopBefore=$historyStopBeforeId)")
            finishHistoryBackfill()
            return@Runnable
        }
        if (shouldStopAtProfileHistoryEnd(familyEntry.family, nextId, familyEntry.endNumber)) {
            Log.i(TAG, "Backfill complete (lastId=$lastGlucoseId, endNumber=${familyEntry.endNumber})")
            finishHistoryBackfill()
            return@Runnable
        }
        if (isCt5() && isWriteInFlight()) {
            // Never stack a history pull on top of a live-push ACK.
            handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
            return@Runnable
        }
        historyLastPulledId = nextId - 1
        historyPullInFlight = true
        historyPullInFlightStartId = nextId
        val count = historyPullCount(nextId)
        historyPullInFlightCount = count
        historyPullInFlightWasLegacySeries = count > 1 && !isCt5()
        Log.d(TAG, "Backfill pull next id=$nextId count=$count")
        if (!writeFrame(pullGlucoseFrame(nextId, count), anytimeBackfillWriteTag(count))) {
            clearHistoryPullTimeout()
            historyPullInFlight = false
            historyPullInFlightStartId = -1
            historyPullInFlightCount = 0
            historyPullInFlightWasLegacySeries = false
            handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
        }
    }

    private val historyPullTimeoutRunnable = Runnable {
        if (stop || !historyBackfillActive || !historyPullInFlight) return@Runnable
        releaseProtocolResponseSlot()
        val retryId = (historyLastPulledId + 1).coerceAtLeast(0)
        val failedCount = historyPullInFlightCount.coerceAtLeast(1)
        val retryStopBeforeId = (retryId + failedCount).coerceAtMost(historyStopBeforeId)
        Log.w(TAG, "History pull timeout at id=$retryId count=$failedCount series=$historyPullInFlightWasLegacySeries")
        if (isCt5()) {
            // Transient by construction: the sensor does not stop supporting 0x37
            // mid-session. Keep the range, back off, and give up only for the rest
            // of this GATT session — never for the manager or the process.
            clearProtocolFrameTimeout()
            flushPendingHistoryRoomImports()
            historyPullInFlight = false
            historyPullInFlightStartId = -1
            historyPullInFlightCount = 0
            historyPullInFlightWasLegacySeries = false
            if (failedCount > 1) {
                ct5SingleRecordHistoryOnly = true
                Log.w(
                    TAG,
                    "CT5 $failedCount-record history pull timed out at id=$retryId; " +
                            "falling back to single-record pulls"
                )
                handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
                UiRefreshBus.requestStatusRefresh()
                return@Runnable
            }
            val backoffMs = ct5HistoryHealth.onTimeout()
            if (backoffMs == null) {
                val abandoned = noteCt5GapFailedSession(retryId, retryStopBeforeId)
                Log.w(
                    TAG,
                    "CT5 history pull timed out at id=$retryId " +
                            "(${ct5HistoryHealth.timeoutCount()} this connection); " +
                            "pausing history until the next GATT session"
                )
                stopHistoryBackfill(rememberForReconnect = !abandoned)
                if (abandoned) {
                    val moreGaps = refreshPendingCt5GapFromCache() != null
                    if (moreGaps) handler.postDelayed(ct5HistorySettleRunnable, historyBatchDelayMs())
                }
            } else {
                Log.w(TAG, "CT5 history pull timed out at id=$retryId; retrying in ${backoffMs}ms")
                handler.postDelayed(historyBackfillRunnable, backoffMs)
            }
            UiRefreshBus.requestStatusRefresh()
            return@Runnable
        }
        if (historyPullInFlightWasLegacySeries && legacySeriesHistorySupported) {
            legacySeriesHistorySupported = false
            Log.w(TAG, "Disabling 0x22 batched history for this session; falling back to 0x08 single-record pulls")
        }
        if (isCt2()) ct2SentinelAdvancementAmbiguous = true
        historyPullInFlight = false
        historyPullInFlightStartId = -1
        historyPullInFlightCount = 0
        historyPullInFlightWasLegacySeries = false
        handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
    }

    private fun armHistoryPullTimeout() {
        handler.removeCallbacks(historyPullTimeoutRunnable)
        handler.postDelayed(historyPullTimeoutRunnable, HISTORY_PULL_TIMEOUT_MS)
    }

    private fun clearHistoryPullTimeout() {
        handler.removeCallbacks(historyPullTimeoutRunnable)
    }

    private val protocolFrameTimeoutRunnable = Runnable {
        if (stop) return@Runnable
        val tag = lastProtocolFrameTag
        val elapsed = System.currentTimeMillis() - lastProtocolFrameAtMs
        releaseProtocolResponseSlot()
        Log.w(TAG, "Protocol timeout after $tag (${elapsed}ms)")
        if (isAnytimeBackfillWriteTag(tag)) {
            if (isCt2()) ct2SentinelAdvancementAmbiguous = true
            historyPullInFlight = false
            historyPullInFlightStartId = -1
            if (historyBackfillActive && phase == Phase.STREAMING && !stop) {
                handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
            }
            return@Runnable
        }
        if (tag.startsWith("setDate") || tag.startsWith("ct2-setDate")) {
            Log.w(TAG, "setDate ACK timeout; keeping GATT alive")
            clearProtocolFrameTimeout()
            return@Runnable
        }
        if (tag.startsWith("init(after-setDate") || tag.startsWith("ct2-init")) {
            Log.w(TAG, "init ACK timeout after best-effort setDate; keeping GATT alive and waiting for raw push")
            clearProtocolFrameTimeout()
            return@Runnable
        }
        if (tag.startsWith("ct5-endCycle") && ct5EndCycleRestartPending) {
            // Silence after the unbind is ambiguous: the transmitter may have
            // ignored the command, or ended the cycle without acknowledging it.
            // Ask it which, instead of assuming the session survived.
            if (tag.startsWith("ct5-endCycle-unbind") && !ct5EndCycleBindProbePending) {
                sendCt5EndCycleBindProbe()
            } else {
                failCt5EndCycle("no response after $tag")
            }
            return@Runnable
        }
        if (phase != Phase.HANDSHAKING) return@Runnable
        if (handleCt5ProtocolTimeout(tag)) {
            return@Runnable
        }
        if (familyEntry.family == AnytimeConstants.Family.CT4 && tryCt4HandshakeFallback()) {
            return@Runnable
        }
        recoverGattAndReconnect("protocol timeout after $tag", ACTIVE_SESSION_RECONNECT_DELAY_MS)
    }

    private fun handleCt5ProtocolTimeout(tag: String): Boolean {
        if (!isCt5()) return false
        val hasCipher = ct5CipherKey in 0..255
        return when {
            tag.startsWith("ct5-getDate(fresh") && !hasCipher -> {
                Log.w(TAG, "CT5 fresh getDate timed out; keeping GATT alive for encrypted live push recovery")
                clearProtocolFrameTimeout()
                UiRefreshBus.requestStatusRefresh()
                true
            }
            tag.startsWith("ct5-getDate") && hasCipher -> {
                Log.w(TAG, "CT5 $tag timed out; using cached cipher and waiting for encrypted live push")
                enterStreaming("CT5 date timeout with cached cipher")
                true
            }
            (tag.startsWith("ct5-checkID") || tag.startsWith("ct5-init")) && hasCipher -> {
                Log.w(TAG, "CT5 $tag timed out; using cached cipher and waiting for encrypted live push")
                enterStreaming("CT5 identity/init timeout with cached cipher")
                true
            }
            else -> false
        }
    }

    private fun nextBackfillIdSkippingCached(fromId: Int): Int {
        var id = fromId.coerceAtLeast(0)
        if (isCt5()) {
            synchronized(ct5ResolvedHistoryIds) {
                synchronized(ct5SkippedHistoryIds) {
                    while (id < historyStopBeforeId &&
                        (id in ct5ResolvedHistoryIds || id in ct5SkippedHistoryIds)
                    ) {
                        id++
                    }
                }
            }
            return id
        }
        // Avoid re-requesting raw records already restored from AnytimeRegistry.
        // This is the main app-restart speed path: once a full/partial backfill
        // has been cached, reconnect resumes at the first real gap instead of
        // replaying id=0..N again.
        synchronized(rawAlgorithmWindow) {
            while (id < historyStopBeforeId && rawAlgorithmWindow.containsKey(id)) {
                id++
            }
        }
        return id
    }

    private fun markHistoryCaughtUp(nextRequestId: Int) {
        historyCaughtUpCooldown.markCaughtUp(nextRequestId)
    }

    private fun clearCaughtUpCooldownIfNewerData(glucoseId: Int) {
        historyCaughtUpCooldown.clearIfNewerData(glucoseId)
    }

    private fun shouldSuppressCaughtUpBackfill(
        startId: Int,
        stopBeforeId: Int,
        reason: String,
    ): Boolean {
        return historyCaughtUpCooldown.shouldSuppressBackfill(
            startId = startId,
            stopBeforeId = stopBeforeId,
            reason = reason,
            lastGlucoseId = lastGlucoseId,
        )
    }

    /**
     * Start (or resume) the history backfill loop.
     * Clean/manual backfill can explicitly start from 0. Reconnect backfill must
     * start from the first id after the newest id we have already seen, otherwise
     * we either replay the whole session or immediately stop on old empty frames.
     */
    private fun startHistoryBackfill(
        reason: String,
        fromId: Int,
        stopBeforeId: Int = Int.MAX_VALUE,
    ) {
        if (phase != Phase.STREAMING) return
        if (isCt5() && !isCt5HistoryWindowOpen(reason, fromId, stopBeforeId)) return
        if (isCt5() && ct5HistoryHealth.isPausedForThisConnection()) {
            Log.i(
                TAG,
                "Deferring CT5 history backfill ($reason); history is unhealthy on this " +
                        "connection and resumes after the next GATT session"
            )
            rememberPendingCt5Gap(fromId, stopBeforeId)
            return
        }
        if (historyBackfillActive) {
            Log.d(TAG, "Backfill already active; ignoring $reason from id=$fromId")
            return
        }
        val startId = fromId.coerceAtLeast(0)
        val stopId = stopBeforeId.coerceAtLeast(startId)
        if (shouldSuppressCaughtUpBackfill(startId, stopId, reason)) {
            Log.d(TAG, "Skipping backfill during caught-up cooldown ($reason, start=$startId)")
            maybeStartPendingFreshOlderBackfill()
            return
        }
        if (startId >= stopId) {
            Log.i(TAG, "Skipping empty backfill range ($reason, start=$startId stopBefore=$stopId)")
            maybeStartPendingFreshOlderBackfill()
            return
        }
        Log.i(TAG, "Starting history backfill ($reason) from id=$startId stopBefore=${if (stopId == Int.MAX_VALUE) "∞" else stopId.toString()}")
        historyBackfillActive = true
        historyBackfillReason = reason
        historyStopBeforeId = stopId
        historyBackfillStartedAfterGlucoseId = lastGlucoseId
        historyEmptyResponsesInARow = 0
        ct2RunRecoveredCount = 0
        ct2RunSentinelIds = 0
        if (!reason.startsWith("user-requested")) {
            ct2ConsecutiveSentinelIds = 0
        }
        historyLastPulledId = startId - 1
        historyPullInFlight = false
        historyPullInFlightStartId = -1
        handler.postDelayed(historyBackfillRunnable, 250L)
    }

    private fun reconnectBackfillStartId(): Int {
        val nextId = (lastGlucoseId + 1).coerceAtLeast(0)
        if (lastGlucoseId <= 0) return 0
        // CT5 glucose is transmitter-computed; it never needs a contiguous raw
        // prefix, so reconnect resumes at the next id and real gaps are repaired
        // by maybeStartCt5GapRepair / maybeResumePendingCt5Gap.
        if (isCt5()) return nextId
        val needsNativeHistory = qr?.isFactoryCalibration == true
        if (!needsNativeHistory) return nextId
        val firstMissing = firstMissingRawHistoryIdThrough(lastGlucoseId)
        if (firstMissing == null) return nextId
        Log.i(
            TAG,
            "Raw JNI history is incomplete after restore; seeding native history from id=$firstMissing " +
                    "(lastId=$lastGlucoseId cached=${synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.size }})"
        )
        return firstMissing
    }

    private fun postInitBackfillStartId(): Int {
        if (isCt5()) {
            // Never replay from zero on CT5 reconnect. Anything genuinely missing
            // is handled as an explicit gap repair.
            return (maxOf(lastGlucoseId, ct5HighestImportedId) + 1).coerceAtLeast(0)
        }
        if (!restoredGlucoseState) {
            val startId = (lastGlucoseId + 1).coerceAtLeast(0)
            if (startId > 0 && nativeBackingExistedAtRestore) {
                if (nativeAlgorithmExpected()) {
                    val firstMissing = firstMissingRawHistoryIdThrough(lastGlucoseId)
                    if (firstMissing != null) {
                        Log.i(
                            TAG,
                            "Existing native backing is missing raw post-init prefix from id=$firstMissing; " +
                                    "replaying through current id=$lastGlucoseId"
                        )
                        return firstMissing
                    }
                }
                Log.i(TAG, "Existing native backing has raw post-init prefix cached; auto-backfill starts at id=$startId")
                return startId
            }
            return 0
        }
        val startId = reconnectBackfillStartId()
        Log.i(TAG, "Restored Anytime state; post-init backfill will resume from id=$startId instead of replaying from zero")
        return startId
    }

    private fun hasUsableHistoryTimeline(): Boolean =
        glucoseTimelineStartAtMs > 0L || sensorStartAtMs > 0L

    private fun freshAutoBackfillStartId(anchorId: Int): Int =
        (anchorId - FRESH_AUTO_BACKFILL_RECORDS + 1).coerceAtLeast(0)

    private fun maybeStartFreshPostLiveBackfill(anchorId: Int) {
        if (restoredGlucoseState || freshPostLiveBackfillStarted || historyBackfillActive) return
        if (anchorId < 0 || !hasUsableHistoryTimeline()) return
        freshPostLiveBackfillStarted = true
        val recentStartId = freshAutoBackfillStartId(anchorId)
        if (isCt5()) {
            // CT5 Auto glucose is computed by the transmitter. A bounded recent
            // tail restores the visible gap without rewriting thousands of old
            // records into SharedPreferences after every batch.
            pendingFreshOlderBackfillStartId = -1
            if (recentStartId >= anchorId + 1) return
            Log.i(
                TAG,
                "CT5 initial backfill for id=$recentStartId..$anchorId " +
                        "(newly added sensor, $FRESH_AUTO_BACKFILL_RECORDS most recent records)"
            )
            handler.postDelayed({
                startHistoryBackfill(
                    reason = "ct5-initial",
                    fromId = recentStartId,
                    stopBeforeId = anchorId + 1,
                )
            }, 250L)
            return
        }
        pendingFreshOlderBackfillStartId = recentStartId
        Log.i(
            TAG,
            "Fresh live anchor id=$anchorId; auto-backfilling recent $FRESH_AUTO_BACKFILL_RECORDS " +
                    "records first (id=$recentStartId..$anchorId), then older history in background"
        )
        handler.postDelayed({
            startHistoryBackfill(
                reason = "post-live-anchor(recent)",
                fromId = recentStartId,
                stopBeforeId = anchorId + 1,
            )
        }, 250L)
    }

    private fun maybeStartPendingFreshOlderBackfill() {
        if (stop || phase != Phase.STREAMING) return
        if (isCt5()) return
        if (restoredGlucoseState || freshOlderBackfillStarted) return
        val recentStartId = pendingFreshOlderBackfillStartId
        if (recentStartId <= 0) return
        val olderStartId = firstMissingRawHistoryIdThrough(recentStartId - 1)
        if (olderStartId == null) {
            freshOlderBackfillStarted = true
            Log.i(TAG, "Recent tail loaded; raw prefix id=0..${recentStartId - 1} is already cached")
            return
        }
        freshOlderBackfillStarted = true
        handler.postDelayed({
            if (!stop && phase == Phase.STREAMING && !historyBackfillActive) {
                if (nativeBackingExistedAtRestore) {
                    Log.i(
                        TAG,
                        "Existing native backing is missing raw prefix from id=$olderStartId; " +
                                "continuing older history backfill through id=${recentStartId - 1}"
                    )
                } else {
                    Log.i(TAG, "Recent tail loaded; continuing automatic older history backfill id=$olderStartId..${recentStartId - 1}")
                }
                startHistoryBackfill(
                    reason = "post-live-anchor(older-background)",
                    fromId = olderStartId,
                    stopBeforeId = recentStartId,
                )
            }
        }, FRESH_OLDER_BACKFILL_DELAY_MS)
    }

    private fun isFreshRecentBackfillReason(reason: String = historyBackfillReason): Boolean =
        reason.startsWith("post-live-anchor(recent)")

    private fun isReconnectCatchupBackfillReason(reason: String = historyBackfillReason): Boolean =
        reason.startsWith("post-reset(reconnect)") ||
                reason.startsWith("interrupted") ||
                reason.startsWith("ct5-gap") ||
                reason.startsWith("ct5-reconnect-catchup")

    private fun shouldSkipBackfillLiveRace(glucoseId: Int): Boolean {
        if (!historyBackfillActive) return false
        // A finite range was computed to contain only ids we are missing, so the
        // open-ended live-race guard must not throw those records away.
        if (historyStopBeforeId != Int.MAX_VALUE) return false
        if (!isReconnectCatchupBackfillReason()) return false
        val startedAfter = historyBackfillStartedAfterGlucoseId
        if (startedAfter < 0) return false
        return glucoseId > startedAfter && glucoseId <= lastGlucoseId
    }

    private fun clearStaleRuntimeStateBeforeLiveRecord(liveId: Int) {
        val cachedRawMaxId = synchronized(rawAlgorithmWindow) {
            if (rawAlgorithmWindow.isEmpty()) -1 else rawAlgorithmWindow.lastKey()
        }
        val previousMaxId = maxOf(lastGlucoseId, cachedRawMaxId)
        if (!liveIdLooksRolledBack(
                liveId = liveId,
                previousMaxId = previousMaxId,
                rollbackThreshold = GLUCOSE_ID_ROLLBACK_RESET_THRESHOLD,
            )
        ) {
            return
        }

        Log.w(
            TAG,
            "Detected Anytime glucose-id rollback liveId=$liveId previousLast=$lastGlucoseId " +
                    "cachedRawMax=$cachedRawMaxId; clearing session runtime state"
        )
        stopHistoryBackfill()
        interruptedBackfillReason = ""
        interruptedBackfillFromId = -1
        interruptedBackfillStopBeforeId = Int.MAX_VALUE
        ct5HighestImportedId = -1
        ct5PendingGapFromId = -1
        ct5PendingGapStopBeforeId = -1
        clearCt2Gap()
        clearCt2ManualBackfillState()
        synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.clear() }
        synchronized(ct5ResolvedHistoryIds) { ct5ResolvedHistoryIds.clear() }
        synchronized(pendingNativeRecomputeIds) { pendingNativeRecomputeIds.clear() }
        historyRoomImportBuffer.clear()
        historyCaughtUpCooldown.clear()
        lastGlucoseId = -1
        lastGlucoseAtMs = 0L
        lastGlucoseMgdlTimes10 = 0
        lastRawMgdl = Float.NaN
        sensorStartAtMs = 0L
        glucoseTimelineStartAtMs = 0L
        warmupStartedAtMs = 0L
        freshPostLiveBackfillStarted = false
        freshOlderBackfillStarted = false
        pendingFreshOlderBackfillStartId = -1
        lastReferenceBgMgdlTimes10 = 0
        lastReferenceBgGlucoseId = 0
        lastReferenceAppliedGlucoseId = 0
        referenceCalibrationRecords = emptyList()
        calibrationStatusText = ""
        calibrationStatusAtMs = 0L
        calibrationStatusClearAfterGlucoseId = 0
        lastAlgorithmCalibrationStatus = AnytimeCalibrationPolicy.CALIBRATION_STATUS_UNKNOWN
        lastAlgorithmResult = null
        ct5LiveClock.reset()
        persistAlgorithmState()
    }

    private fun clearRuntimeStateForCt5EndCycle() {
        stopHistoryBackfill()
        interruptedBackfillReason = ""
        interruptedBackfillFromId = -1
        interruptedBackfillStopBeforeId = Int.MAX_VALUE
        synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.clear() }
        synchronized(pendingNativeRecomputeIds) { pendingNativeRecomputeIds.clear() }
        historyRoomImportBuffer.clear()
        historyCaughtUpCooldown.clear()
        bound = false
        lastGlucoseId = -1
        lastGlucoseAtMs = 0L
        lastGlucoseMgdlTimes10 = 0
        lastRawMgdl = Float.NaN
        sensorStartAtMs = 0L
        glucoseTimelineStartAtMs = 0L
        warmupStartedAtMs = 0L
        freshPostLiveBackfillStarted = false
        freshOlderBackfillStarted = false
        pendingFreshOlderBackfillStartId = -1
        lastReferenceBgMgdlTimes10 = 0
        lastReferenceBgGlucoseId = 0
        lastReferenceAppliedGlucoseId = 0
        referenceCalibrationRecords = emptyList()
        calibrationStatusText = ""
        calibrationStatusAtMs = 0L
        calibrationStatusClearAfterGlucoseId = 0
        lastAlgorithmCalibrationStatus = AnytimeCalibrationPolicy.CALIBRATION_STATUS_UNKNOWN
        lastAlgorithmResult = null
        ct5CipherKey = -1
        ct5RandomA = null
        ct5RandomB = null
        ct5TempId = ""
        ct5VoltagePayload = false
        ct5ReconnectDateAfterIdentity = false
        ct5HighestImportedId = -1
        ct5PendingGapFromId = -1
        ct5PendingGapStopBeforeId = -1
        synchronized(ct5SkippedHistoryIds) { ct5SkippedHistoryIds.clear() }
        synchronized(ct5ResolvedHistoryIds) { ct5ResolvedHistoryIds.clear() }
        ct5GapFailureTracker.clear()
        lastLiveFrameAtMs = 0L
        ct5LiveClock.reset()
        ct5HistoryHealth.onGattSessionStarted()
        ct5SingleRecordHistoryOnly = false
        clearProtocolFrameTimeout()
        Applic.app?.let { AnytimeRegistry.clearCt5RecoveryIdentity(it, SerialNumber) }
        persistAlgorithmState()
    }

    private fun hasContiguousRawHistoryThrough(targetId: Int): Boolean {
        return firstMissingRawHistoryIdThrough(targetId) == null
    }

    /** Contiguous records ending at targetId, enough for native input without O(n²) copies. */
    private fun rawRecordsForAlgorithm(targetId: Int): List<AnytimeRawRecord> =
        synchronized(rawAlgorithmWindow) {
            val target = rawAlgorithmWindow[targetId] ?: return@synchronized emptyList()
            var startId = targetId
            while (startId > 0 && rawAlgorithmWindow.containsKey(startId - 1)) {
                startId--
            }
            val out = ArrayList<AnytimeRawRecord>(targetId - startId + 1)
            for (id in startId..targetId) {
                out.add(rawAlgorithmWindow[id] ?: break)
            }
            if (out.isEmpty()) listOf(target) else out
        }

    private fun firstMissingRawHistoryIdThrough(targetId: Int): Int? {
        if (targetId < 0) return null
        return synchronized(rawAlgorithmWindow) {
            if (rawAlgorithmWindow.size < targetId + 1) {
                for (id in 0..targetId) {
                    if (!rawAlgorithmWindow.containsKey(id)) return@synchronized id
                }
            }
            for (id in 0..targetId) {
                if (!rawAlgorithmWindow.containsKey(id)) return@synchronized id
            }
            null
        }
    }

    private fun finishHistoryBackfill(
        rangeCompleted: Boolean = true,
        hitSentinelCap: Boolean = false,
    ) {
        val completedReason = historyBackfillReason
        val completedStopBeforeId = historyStopBeforeId
        val completedCt2Recovered = ct2RunRecoveredCount
        val completedCt2Sentinels = ct2RunSentinelIds
        if (isCt2() && completedReason.startsWith("user-requested")) {
            val continuation = ct2ManualBackfillContinuation(
                stopped = stop,
                streaming = phase == Phase.STREAMING,
                rangeCompleted = rangeCompleted,
                hitSentinelCap = hitSentinelCap,
            )
            if (continuation == Ct2ManualBackfillContinuation.PRESERVE_AND_STOP &&
                !rangeCompleted &&
                phase == Phase.STREAMING
            ) {
                rememberInterruptedBackfill()
            }
            stopHistoryBackfill()
            when (continuation) {
                Ct2ManualBackfillContinuation.CLEAR_AND_STOP -> {
                    clearCt2ManualBackfillState()
                    if (hitSentinelCap && maybeResumeCt2Gap()) return
                    UiRefreshBus.requestStatusRefresh()
                }
                Ct2ManualBackfillContinuation.PRESERVE_AND_STOP -> {
                    UiRefreshBus.requestStatusRefresh()
                }
                Ct2ManualBackfillContinuation.START_NEXT_CHUNK -> {
                    if (startNextCt2ManualBackfillChunk()) return
                    clearCt2ManualBackfillState()
                    if (maybeResumeCt2Gap()) return
                    UiRefreshBus.requestStatusRefresh()
                }
            }
            return
        }
        stopHistoryBackfill()

        if (completedReason.startsWith("ct2-gap")) {
            finishCt2GapRun(completedStopBeforeId, completedCt2Recovered, completedCt2Sentinels)
            return
        }
        if (completedReason.startsWith("ct5-gap") || completedReason.startsWith("ct5-reconnect-catchup")) {
            // A run is only one contiguous slice of a possibly sparse envelope.
            // Recompute from cached ids, then repair the next-newest hole before
            // returning to live streaming.
            refreshPendingCt5GapFromCache()
            handler.postDelayed({
                if (!stop && phase == Phase.STREAMING && !maybeResumePendingCt5Gap()) {
                    // A range carried across reconnect may end before the new
                    // session's newest overdue id. Re-estimate after importing it.
                    maybeStartCt5ReconnectCatchup()
                }
            }, historyBatchDelayMs())
            return
        }
        if (isFreshRecentBackfillReason(completedReason)) {
            // The vendor algorithm has glucose-id/lifetime dependent coefficients
            // (K_AUTO/K_BASE). A remapped rolling tail makes late-life samples look
            // like first-day samples, so recent-tail data stays provisional until
            // ids 0..current are contiguous and the full-prefix pass can replace it.
            Log.i(TAG, "Recent tail loaded; waiting for older prefix before native rewrite")
        } else if (completedReason.startsWith("post-live-anchor(older-background)")) {
            // Final correctness pass after the older prefix exists.
            recomputePendingNativeReadings(
                context = Applic.app,
                intervalMs = profile.readingIntervalMinutes * 60L * 1000L,
            )
        }

        maybeStartPendingFreshOlderBackfill()
    }
    private fun rememberInterruptedBackfill() {
        if (!historyBackfillActive) return
        val next = nextBackfillIdSkippingCached((historyLastPulledId + 1).coerceAtLeast(0))
        if (next >= historyStopBeforeId) return
        interruptedBackfillReason = historyBackfillReason.ifBlank { "interrupted" }
        interruptedBackfillFromId = next
        interruptedBackfillStopBeforeId = historyStopBeforeId
        // CT5 also persists the range, so a process restart resumes the repair
        // instead of deciding it needs the whole session again.
        rememberPendingCt5Gap(next, historyStopBeforeId)
        Log.i(
            TAG,
            "Remembering interrupted backfill ($interruptedBackfillReason) " +
                    "from id=$interruptedBackfillFromId stopBefore=${if (interruptedBackfillStopBeforeId == Int.MAX_VALUE) "∞" else interruptedBackfillStopBeforeId.toString()}"
        )
    }

    private fun maybeResumeInterruptedBackfill(): Boolean {
        if (historyBackfillActive || phase != Phase.STREAMING) return false
        val from = interruptedBackfillFromId
        if (from < 0) {
            if (shouldResumeCt2ManualBackfill(isCt2(), from, ct2ManualBackfillNextStopBefore)) {
                Log.i(TAG, "Resuming remaining CT2 manual backfill below id=$ct2ManualBackfillNextStopBefore")
                return startNextCt2ManualBackfillChunk()
            }
            return false
        }
        val reason = interruptedBackfillReason.ifBlank { "interrupted" }
        val stopBefore = interruptedBackfillStopBeforeId
        interruptedBackfillReason = ""
        interruptedBackfillFromId = -1
        interruptedBackfillStopBeforeId = Int.MAX_VALUE
        Log.i(TAG, "Resuming interrupted backfill ($reason) from id=$from")
        startHistoryBackfill("$reason(resumed)", fromId = from, stopBeforeId = stopBefore)
        return true
    }

    private fun isWriteInFlight(): Boolean {
        return writeInFlight
    }

    private fun releaseProtocolResponseSlot(responseOpcode: Byte? = null): Boolean {
        if (!protocolResponseInFlight) return false
        if (responseOpcode != null &&
            !anytimeResponseMatchesRequest(protocolResponseRequestOpcode, responseOpcode)
        ) return false
        protocolResponseInFlight = false
        protocolResponseRequestOpcode = 0
        clearProtocolFrameTimeout()
        handler.post(drainGattWriteQueueRunnable)
        return true
    }

    private fun handleDroppedGattWrite(
        pending: PendingGattWrite,
        reason: String,
        recoverControlWrite: Boolean,
    ) {
        Log.w(TAG, "Dropping queued TX ${pending.tag}: $reason")
        if (pending.expectResponse && pending.bytes.isNotEmpty() &&
            protocolResponseRequestOpcode == pending.bytes[0]
        ) {
            releaseProtocolResponseSlot()
        }
        notifyGattWriteDropped(pending)
        if (isAnytimeBackfillWriteTag(pending.tag)) {
            if (isCt2()) ct2SentinelAdvancementAmbiguous = true
            clearHistoryPullTimeout()
            historyPullInFlight = false
            historyPullInFlightStartId = -1
            historyPullInFlightCount = 0
            historyPullInFlightWasLegacySeries = false
            if (historyBackfillActive && phase == Phase.STREAMING) {
                handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
            }
        } else if (recoverControlWrite && !stop) {
            recoverGattAndReconnect(reason, ACTIVE_SESSION_RECONNECT_DELAY_MS)
        }
    }

    private fun notifyGattWriteDropped(pending: PendingGattWrite) {
        runCatching { pending.onDropped?.invoke() }
            .onFailure { Log.stack(TAG, "onDropped(${pending.tag})", it) }
    }

    /**
     * CT5 history only goes out on a connection that has already proved itself.
     * A user-requested backfill is deliberate and bypasses the wait.
     */
    private fun isCt5HistoryWindowOpen(reason: String, fromId: Int, stopBeforeId: Int): Boolean {
        if (reason.startsWith("user-requested")) return true
        val since = streamingSinceMs
        val now = System.currentTimeMillis()
        val settledFor = if (since > 0L) now - since else 0L
        val busy = isWriteInFlight() || protocolResponseInFlight
        if (isCt5HistoryLinkSettled(since, now, CT5_HISTORY_LINK_SETTLE_MS, busy)) return true
        rememberPendingCt5Gap(fromId, stopBeforeId)
        val why = if (busy) {
            "GATT write slot is busy"
        } else {
            "link has been up ${settledFor / 1000}s of the ${CT5_HISTORY_LINK_SETTLE_MS / 1000}s it needs to settle"
        }
        Log.i(TAG, "Holding CT5 history ($reason); $why")
        handler.removeCallbacks(ct5HistorySettleRunnable)
        handler.postDelayed(ct5HistorySettleRunnable, CT5_HISTORY_SETTLE_RETRY_MS)
        return false
    }

    /** Retries a held-back gap once the link has been quiet long enough. */
    private val ct5HistorySettleRunnable: Runnable = Runnable {
        if (stop || !isCt5() || phase != Phase.STREAMING) return@Runnable
        if (historyBackfillActive) return@Runnable
        if (!maybeResumePendingCt5Gap()) maybeStartCt5ReconnectCatchup()
    }

    private fun historyBatchDelayMs(): Long =
        if (isCt5()) CT5_HISTORY_PULL_BATCH_DELAY_MS else HISTORY_PULL_BATCH_DELAY_MS

    // ---- CT5 gap repair ----
    //
    // CT5 Auto glucose comes from the transmitter, so CT5 history has one job:
    // fill ids that are genuinely missing from the stored series. It must never
    // be driven by rawAlgorithmWindow completeness — that is a CT3/CT4 concern,
    // where the vendor JNI needs a contiguous 0..current raw prefix.

    private fun rememberPendingCt5Gap(fromId: Int, stopBeforeId: Int) {
        if (!isCt5()) return
        if (fromId < 0 || stopBeforeId <= fromId || stopBeforeId == Int.MAX_VALUE) return
        val merged = ct5MergeGap(
            currentFromId = ct5PendingGapFromId,
            currentStopBeforeId = ct5PendingGapStopBeforeId,
            newFromId = fromId,
            newStopBeforeId = stopBeforeId,
            maxRecords = CT5_MAX_GAP_REPAIR_RECORDS,
        ) ?: return
        if (merged.fromId == ct5PendingGapFromId && merged.stopBeforeId == ct5PendingGapStopBeforeId) return
        ct5PendingGapFromId = merged.fromId
        ct5PendingGapStopBeforeId = merged.stopBeforeId
        Log.i(TAG, "CT5 gap $merged outstanding")
        persistAlgorithmState()
    }

    private fun cachedCt5HistoryIds(): Set<Int> {
        val cached = synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.keys.toHashSet() }
        synchronized(ct5ResolvedHistoryIds) { cached.addAll(ct5ResolvedHistoryIds) }
        synchronized(ct5SkippedHistoryIds) { cached.addAll(ct5SkippedHistoryIds) }
        return cached
    }

    private fun isCt5AutomaticGapReason(reason: String = historyBackfillReason): Boolean =
        reason.startsWith("ct5-gap") || reason.startsWith("ct5-reconnect-catchup")

    /**
     * Record one failed GATT session for the exact range. After three sessions,
     * auto-repair skips those ids so an unavailable transmitter hole cannot
     * reconnect and retry forever. A manual history request clears the skip set.
     */
    private fun noteCt5GapFailedSession(fromId: Int, stopBeforeId: Int): Boolean {
        if (!isCt5AutomaticGapReason() || fromId < 0 || stopBeforeId <= fromId) return false
        val range = AnytimeIdRange(fromId, stopBeforeId)
        val abandoned = ct5GapFailureTracker.onFailedSession(range)
        if (abandoned != null) {
            synchronized(ct5SkippedHistoryIds) {
                for (id in abandoned.fromId until abandoned.stopBeforeId) ct5SkippedHistoryIds.add(id)
            }
            Log.w(TAG, "CT5 auto-repair abandoning unavailable range $abandoned after $CT5_GAP_MAX_FAILED_SESSIONS failed GATT sessions")
        } else {
            Log.w(TAG, "CT5 auto-repair range $range failed this GATT session; it will retry after reconnect")
        }
        persistAlgorithmState()
        return abandoned != null
    }

    private fun noteCt5GapProgress(receivedIds: Collection<Int>) {
        if (receivedIds.isEmpty()) return
        val hadFailure = ct5GapFailureTracker.snapshot() != null
        ct5GapFailureTracker.onProgress(receivedIds)
        val resolvedChanged = synchronized(ct5ResolvedHistoryIds) {
            ct5ResolvedHistoryIds.addAll(receivedIds)
        }
        val changed = synchronized(ct5SkippedHistoryIds) { ct5SkippedHistoryIds.removeAll(receivedIds.toSet()) }
        if (resolvedChanged || changed || hadFailure) persistAlgorithmState()
    }

    /** Rebuild the durable envelope from ids that are still genuinely absent. */
    private fun refreshPendingCt5GapFromCache(): AnytimeIdRange? {
        if (ct5PendingGapFromId < 0) return null
        val remaining = ct5MissingEnvelope(
            pendingFromId = ct5PendingGapFromId,
            pendingStopBeforeId = ct5PendingGapStopBeforeId,
            cachedIds = cachedCt5HistoryIds(),
        )
        if (remaining == null) {
            clearPendingCt5Gap()
            return null
        }
        if (remaining.fromId != ct5PendingGapFromId || remaining.stopBeforeId != ct5PendingGapStopBeforeId) {
            ct5PendingGapFromId = remaining.fromId
            ct5PendingGapStopBeforeId = remaining.stopBeforeId
            persistAlgorithmState()
        }
        return remaining
    }

    private fun clearPendingCt5Gap() {
        if (ct5PendingGapFromId < 0 && ct5PendingGapStopBeforeId < 0) return
        ct5PendingGapFromId = -1
        ct5PendingGapStopBeforeId = -1
        persistAlgorithmState()
    }

    /** Newest id we can prove is already stored as a CT5 glucose point. */
    private fun ct5HighestKnownId(): Int = maxOf(ct5HighestImportedId, -1)

    /**
     * Ask for exactly the ids missing between what we already hold and a freshly
     * arrived live id. `288 -> 291` requests `289..290`, never `0..288`.
     */
    private fun maybeStartCt5GapRepair(liveId: Int) {
        if (!isCt5() || phase != Phase.STREAMING) return
        val gap = ct5ReconnectGap(
            highestKnownId = ct5HighestKnownId(),
            liveId = liveId,
            maxRecords = CT5_MAX_GAP_REPAIR_RECORDS,
        ) ?: return
        Log.i(TAG, "CT5 gap detected $gap (have=${ct5HighestKnownId()} live=$liveId)")
        rememberPendingCt5Gap(gap.fromId, gap.stopBeforeId)
        if (historyBackfillActive) {
            if (historyBackfillReason.startsWith("ct5-initial")) {
                Log.i(TAG, "Pausing initial recent history so live gap $gap can be repaired first")
                stopHistoryBackfill(rememberForReconnect = true)
            } else {
                return
            }
        }
        maybeResumePendingCt5Gap()
    }

    /** Resume a gap left over from an interrupted repair or a process restart. */
    private fun maybeResumePendingCt5Gap(): Boolean {
        if (!isCt5() || phase != Phase.STREAMING) return false
        if (ct5PendingGapFromId < 0) return false
        if (protocolResponseInFlight) {
            handler.removeCallbacks(ct5HistorySettleRunnable)
            handler.postDelayed(ct5HistorySettleRunnable, historyBatchDelayMs())
            return false
        }
        // A newer live id proves nothing about the hole, so the stored range
        // stands until ids inside it are actually imported.
        val remaining = refreshPendingCt5GapFromCache() ?: return false
        val newestMissing = ct5NewestMissingRange(
            pendingFromId = remaining.fromId,
            pendingStopBeforeId = remaining.stopBeforeId,
            cachedIds = cachedCt5HistoryIds(),
            maxRecords = HISTORY_PULL_SERIES_COUNT,
        ) ?: return false
        Log.i(TAG, "Resuming newest CT5 gap $newestMissing from pending envelope $remaining")
        startHistoryBackfill(
            "ct5-gap(resumed)",
            fromId = newestMissing.fromId,
            stopBeforeId = newestMissing.stopBeforeId,
        )
        return historyBackfillActive
    }

    /**
     * Id the sensor should be producing right now, derived from the 3-minute
     * timeline. Used after a longer outage so catch-up does not have to wait for
     * the next live push to learn how far behind we are.
     */
    private fun ct5ExpectedCurrentId(): Int {
        val startMs = glucoseTimelineStartAtMs.takeIf { it > 0L }
            ?: sensorStartAtMs.takeIf { it > 0L }
            ?: 0L
        return ct5LiveClock.expectedCurrentId(
            nowMs = System.currentTimeMillis(),
            intervalMs = profile.readingIntervalMinutes * 60_000L,
            streamingSinceMs = streamingSinceMs,
            lastObservedId = lastGlucoseId,
            timelineStartMs = startMs,
            profileEndNumber = profile.endNumber,
        )
    }

    /** Targeted catch-up after reconnect, including the newest overdue clock-estimated id. */
    private fun maybeStartCt5ReconnectCatchup() {
        if (stop || !isCt5() || phase != Phase.STREAMING) return
        // Estimate only after the settle wait. A current/no-glucose/repeated
        // frame received during that wait must override the old clock guess,
        // before speculative future ids enter the durable repair envelope.
        val now = System.currentTimeMillis()
        if (!isCt5HistoryLinkSettled(
                streamingSinceMs, now, CT5_HISTORY_LINK_SETTLE_MS,
                isWriteInFlight() || protocolResponseInFlight,
            )
        ) {
            val delayMs = (CT5_HISTORY_LINK_SETTLE_MS - (now - streamingSinceMs).coerceAtLeast(0L))
                .coerceAtLeast(CT5_HISTORY_SETTLE_RETRY_MS)
            Log.i(TAG, "Deferring CT5 reconnect catch-up until the link settles / GATT is free")
            handler.removeCallbacks(ct5HistorySettleRunnable)
            handler.postDelayed(ct5HistorySettleRunnable, delayMs)
            return
        }
        val expectedId = ct5ExpectedCurrentId()
        if (expectedId <= 0) return
        val gap = ct5ReconnectCatchupGap(
            highestKnownId = ct5HighestKnownId(),
            lastObservedId = lastGlucoseId,
            expectedCurrentId = expectedId,
            maxRecords = CT5_MAX_GAP_REPAIR_RECORDS,
        ) ?: run {
            Log.i(TAG, "CT5 reconnect: no missing ids (have=${ct5HighestKnownId()} expected=$expectedId)")
            return
        }
        Log.i(TAG, "CT5 reconnect catch-up $gap (have=${ct5HighestKnownId()} expected=$expectedId)")
        rememberPendingCt5Gap(gap.fromId, gap.stopBeforeId)
        maybeResumePendingCt5Gap()
    }

    // ---- CT-14 gap repair ----
    //
    // A CT-14 pushes one record per cadence slot and answers a pull with the next
    // id it has. Nothing in that exchange names the ids a listener missed, so the
    // hole only shows up as a jump in the live id. Reconnect backfill starts at
    // lastGlucoseId + 1 and is then told "caught up", which is exactly how the
    // 2026-10-27 trace lost 1947..1955 after a 30-minute freeze.

    private fun maybeStartCt2GapRepair(liveId: Int) {
        if (!isCt2() || phase != Phase.STREAMING) return
        anytimeReconnectGap(
            highestKnownId = lastGlucoseId,
            liveId = liveId,
            maxRecords = CT2_MAX_GAP_REPAIR_RECORDS,
        )?.let { gap ->
            Log.i(TAG, "CT2 gap detected $gap (have=$lastGlucoseId live=$liveId)")
            rememberCt2Gap(gap.fromId, gap.stopBeforeId)
        }
        maybeResumeCt2Gap()
    }

    /**
     * Keep an outstanding CT-14 gap alive. A newer live id proves nothing about
     * the hole — the cursor moves with every push, so re-deriving the range from
     * it would forget a repair that is still owed.
     */
    private fun rememberCt2Gap(fromId: Int, stopBeforeId: Int) {
        if (!isCt2()) return
        if (fromId < 0 || stopBeforeId <= fromId || stopBeforeId == Int.MAX_VALUE) return
        val merged = ct5MergeGap(
            currentFromId = ct2PendingGapFromId,
            currentStopBeforeId = ct2PendingGapStopBeforeId,
            newFromId = fromId,
            newStopBeforeId = stopBeforeId,
            maxRecords = CT2_MAX_GAP_REPAIR_RECORDS,
        ) ?: return
        if (merged.fromId == ct2PendingGapFromId && merged.stopBeforeId == ct2PendingGapStopBeforeId) return
        ct2PendingGapFromId = merged.fromId
        ct2PendingGapStopBeforeId = merged.stopBeforeId
        Log.i(TAG, "CT2 gap $merged outstanding")
    }

    private fun clearCt2Gap() {
        if (ct2PendingGapFromId < 0 && ct2PendingGapStopBeforeId < 0) return
        ct2PendingGapFromId = -1
        ct2PendingGapStopBeforeId = -1
    }

    private fun clearCt2ManualBackfillState() {
        ct2ConsecutiveSentinelIds = 0
        ct2ManualBackfillNextStopBefore = -1
        ct2ManualBackfillTotalMissing = 0
        ct2ManualBackfillChecked = 0
        ct2ManualBackfillRecovered = 0
        ct2ManualBackfillSentinelIds = 0
    }

    private fun startNextCt2ManualBackfillChunk(): Boolean {
        if (!isCt2() || phase != Phase.STREAMING || stop) return false
        val stopBefore = ct2ManualBackfillNextStopBefore
        if (stopBefore <= 0) return false
        val cached = synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.keys.toHashSet() }
        val chunk = nextCt2ManualBackfillChunk(
            stopBeforeId = stopBefore,
            cachedIds = cached,
            maxRecords = CT2_MAX_GAP_REPAIR_RECORDS,
        )
        if (chunk == null) {
            Log.i(
                TAG,
                "CT2 manual backfill complete (recovered=$ct2ManualBackfillRecovered " +
                    "unavailable=$ct2ManualBackfillSentinelIds)",
            )
            clearCt2ManualBackfillState()
            return false
        }
        ct2ManualBackfillNextStopBefore = chunk.fromId
        startHistoryBackfill(
            reason = "user-requested",
            fromId = chunk.fromId,
            stopBeforeId = chunk.stopBeforeId,
        )
        return historyBackfillActive
    }

    /**
     * Close out a CT-14 gap pass.
     *
     * [historyLastPulledId] advances past every requested id that was recovered,
     * skipped from cache, or answered with `0x47 id=0xFFFF`. Unservable ids are
     * logged and accepted instead of being retried in a GATT-session loop. A live
     * jump during the pass widens the envelope past [runStopBeforeId], so those
     * never-requested ids stay outstanding.
     */
    private fun finishCt2GapRun(
        runStopBeforeId: Int,
        recoveredCount: Int,
        sentinelIds: Int,
    ) {
        if (!isCt2()) return
        val reached = (historyLastPulledId + 1).coerceAtLeast(0)
        if (sentinelIds > 0) {
            Log.w(
                TAG,
                "CT2 gap repair reached id=$reached/$runStopBeforeId: " +
                    "$recoveredCount recovered, $sentinelIds unavailable on transmitter",
            )
        } else if (reached < runStopBeforeId) {
            Log.w(
                TAG,
                "CT2 gap repair stopped at id=$reached before $runStopBeforeId; " +
                    "transmitter has no more history for it",
            )
        } else {
            Log.i(TAG, "CT2 gap repair complete through id=$reached ($recoveredCount recovered)")
        }
        val stillOwed = gapRemainder(
            runStopBeforeId = runStopBeforeId,
            reachedId = reached,
            pendingFromId = ct2PendingGapFromId,
            pendingStopBeforeId = ct2PendingGapStopBeforeId,
        )
        if (stillOwed != null) {
            ct2PendingGapFromId = stillOwed.fromId
            Log.i(TAG, "CT2 gap $stillOwed still outstanding")
            if (maybeResumeCt2Gap()) return
        }
        clearCt2Gap()
        // A forward or older-prefix pass displaced by this repair gets its turn now.
        if (!maybeResumeInterruptedBackfill()) maybeStartPendingFreshOlderBackfill()
    }

    /**
     * Ask for the ids the live cursor has already moved past.
     *
     * A running pass that already asks for the whole range is left alone, whatever
     * it is — a restored factory-calibrated session starts `post-init` from the
     * oldest missing raw id, and that pass covers the live gap as well. Only a pass
     * that would finish before the gap does is displaced, and it is remembered so
     * it resumes after this repair instead of being dropped.
     */
    private fun maybeResumeCt2Gap(): Boolean {
        val from = ct2PendingGapFromId
        val stopBefore = ct2PendingGapStopBeforeId
        if (!shouldStartCt2GapRepair(
                isCt2 = isCt2(),
                streaming = phase == Phase.STREAMING,
                pausedForSession = ct2GapPausedForSession,
                fromId = from,
                stopBeforeId = stopBefore,
            )
        ) return false
        if (historyBackfillActive) {
            // An active gap pass owns the envelope; a wider live jump is picked up
            // by finishCt2GapRun, so restarting it here would only re-request ids.
            if (historyBackfillReason.startsWith("ct2-gap")) return true
            val coversGap = backfillCoversRange(
                nextRequestId = nextBackfillIdSkippingCached((historyLastPulledId + 1).coerceAtLeast(0)),
                stopBeforeId = historyStopBeforeId,
                fromId = from,
                gapStopBeforeId = stopBefore,
            )
            if (coversGap) return true
            if (!isDisplaceableBackfillReason()) return false
            Log.i(
                TAG,
                "Pausing $historyBackfillReason so CT2 gap $from..${stopBefore - 1} can be repaired first",
            )
            stopHistoryBackfill(rememberForReconnect = true)
        }
        startHistoryBackfill("ct2-gap", fromId = from, stopBeforeId = stopBefore)
        return historyBackfillActive
    }

    /** Automatic passes a gap repair may take the link from; a manual request may not be. */
    private fun isDisplaceableBackfillReason(reason: String = historyBackfillReason): Boolean =
        reason.startsWith("post-init") ||
                reason.startsWith("interrupted") ||
                reason.startsWith("ct2-gap")

    private fun noteCt5ImportedId(glucoseId: Int) {
        if (!isCt5() || glucoseId < 0) return
        if (glucoseId <= ct5HighestImportedId) return
        ct5HighestImportedId = glucoseId
    }

    /** Remove imported ids while retaining older sparse holes in the envelope. */
    private fun advancePendingCt5GapAfterBatch() {
        if (!isCt5() || ct5PendingGapFromId < 0) return
        refreshPendingCt5GapFromCache()
    }

    // ---- CT5 warm-up ----

    /** Age from the id timeline — survives a process restart, unlike in-memory reading state. */
    private fun ct5SensorAgeMs(): Long {
        val startMs = glucoseTimelineStartAtMs.takeIf { it > 0L }
            ?: sensorStartAtMs.takeIf { it > 0L }
            ?: return -1L
        return System.currentTimeMillis() - startMs
    }

    /**
     * True while the sensor is alive and reporting telemetry but has no glucose yet.
     *
     * Deliberately keyed on sensor age rather than `lastGlucoseAtMs` alone: that
     * field is in-memory only, so after an app restart a days-old sensor looked
     * like it was warming up until its next push.
     */
    private fun isCt5WarmingUp(): Boolean {
        if (!isCt5()) return false
        if (lastGlucoseAtMs > 0L) return false
        val ageMs = ct5SensorAgeMs()
        if (ageMs < 0L || ageMs >= profile.warmupMs()) return false
        return lastLiveFrameAtMs > 0L || glucoseTimelineStartAtMs > 0L
    }

    /**
     * Authoritative activation instant the warm-up gate is allowed to trust. All three
     * sources are derived from real protocol data (a live glucose id, the glucose
     * timeline, or the check-frame start); 0 means "no anchor", which disables the gate
     * rather than feeding it a provisional — the same rule `OttaiConstants.isWithinWarmup`
     * documents.
     */
    private fun warmupAnchorMs(): Long =
        warmupStartedAtMs.takeIf { it > 0L }
            ?: glucoseTimelineStartAtMs.takeIf { it > 0L }
            ?: sensorStartAtMs.takeIf { it > 0L }
            ?: 0L

    /**
     * True while the sensor is inside its rated warm-up window and its readings are
     * not trustworthy yet. Sample-based (see [AnytimeConstants.isWithinWarmup]) so the
     * live path and a later backfill of the same records agree.
     *
     * CT2/CT3/CT4 run an in-tree model from the very first frame; CT5's firmware
     * computes nothing before its own window, so the same sample gate covers both.
     */
    private fun isWarmingUp(nowMs: Long = System.currentTimeMillis()): Boolean =
        AnytimeConstants.isWithinWarmup(warmupAnchorMs(), nowMs, profile.warmupMs())

    private fun warmupRemainingMs(): Long {
        val start = warmupAnchorMs().takeIf { it > 0L } ?: return -1L
        return (start + profile.warmupMs() - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    private fun stopHistoryBackfill(rememberForReconnect: Boolean = false) {
        if (rememberForReconnect) rememberInterruptedBackfill()
        historyBackfillActive = false
        historyPullInFlight = false
        historyPullInFlightStartId = -1
        historyPullInFlightCount = 0
        historyPullInFlightWasLegacySeries = false
        historyStopBeforeId = Int.MAX_VALUE
        historyBackfillReason = ""
        historyBackfillStartedAfterGlucoseId = -1
        clearHistoryPullTimeout()
        handler.removeCallbacks(historyBackfillRunnable)
        synchronized(pendingGattWrites) {
            pendingGattWrites.removeAll { isAnytimeBackfillWriteTag(it.tag) }
        }
    }

    private val serviceDiscoveryWatchdog = Runnable {
        if (stop || phase != Phase.DISCOVERING || serviceDiscoveryHandled) return@Runnable
        Log.w(TAG, "Service discovery wedged — resetting GATT before reconnect")
        noteServiceDiscoveryFailure("service discovery timeout")
        recoverGattAndReconnect(
            reason = "service discovery timeout",
            delayMs = SERVICE_DISCOVERY_HARD_RECOVERY_DELAY_MS,
            refreshGattCache = true,
        )
    }

    /**
     * A connect attempt can hand back a GATT that never delivers another callback.
     *
     * Other managed drivers bound this with a fixed connect-callback timer (Sibionics:
     * 20 s). Anytime cannot reuse that number: its retry policy only learns that a
     * direct connect cannot reach a low-power transmitter from Android's ~30-second
     * timeout (status 133/147), and tearing the attempt down first would mean the mode
     * never flips to the background (autoConnect) fallback. So the bound here is one
     * reading interval instead — the same ceiling [connectMode.retryDelayMs] uses, and
     * the period in which the transmitter is guaranteed connectable. A healthy direct
     * attempt gets its OS callback long before this fires; only a dead background
     * attempt, which Android does not bound at all, reaches it.
     *
     * Without it, nothing re-drove the manager while the phase sat at CONNECTING:
     * [reconnect] only calls `disconnect()` and waits for exactly the callback that
     * never comes, so it looped on the 330-second loss-of-signal alarm forever
     * (2026-09-15, after the 01:53 restart, "Loss of signal" every 350 s in
     * ble_error_history, no data written since 01:23).
     */
    /**
     * A CT5 handshake step that rejects its answer (bad check frame, failed setID, a
     * malformed setParameters reply) returns without arming anything: the protocol
     * timeout was already cleared by the answer arriving, and [connectWatchdog] only
     * covers CONNECTING. Without this the link sits in HANDSHAKING until the
     * transmitter happens to drop it. One cadence plus a margin leaves room for the
     * deliberate "wait for an encrypted live push" recovery paths.
     */
    private val ct5HandshakeStallRunnable = Runnable {
        if (stop || !isCt5() || phase != Phase.HANDSHAKING) return@Runnable
        Log.w(TAG, "CT5 handshake stalled for ${ct5HandshakeStallTimeoutMs() / 1000}s; reconnecting")
        recoverGattAndReconnect("CT5 handshake stalled", ACTIVE_SESSION_RECONNECT_DELAY_MS)
    }

    private fun ct5HandshakeStallTimeoutMs(): Long =
        profile.readingIntervalMinutes * 60_000L + 60_000L

    /**
     * The cached-cipher paths into streaming are a bet that the transmitter is already
     * bound. setID persists the cipher (and its removal-proof recovery copy) before the
     * bind finishes, so a bind interrupted before setParameters/init comes back as
     * "bound" too — even its identity check can pass — yet a transmitter that was never
     * initialised never pushes, and [noDataWatchdog] only arms after data. A sensor
     * that has never delivered a frame and sends no 0x35/0x37 at all — parsed or not,
     * so a sensor pushing garbage or no glucose still counts as alive — for two
     * cadences after entering streaming was never bound: drop the cipher and bind it.
     * Two cadences, so one push lost to radio noise does not trigger a re-bind.
     */
    private val ct5UnprovenCipherRunnable = Runnable {
        if (stop || !isCt5() || phase != Phase.STREAMING) return@Runnable
        if (!AnytimeConstants.ct5CachedCipherLooksUnbound(lastGlucoseId, ct5LastDataRxAtMs, streamingSinceMs)) {
            return@Runnable
        }
        Log.w(
            TAG,
            "CT5 sent no data frame in ${ct5UnprovenCipherTimeoutMs() / 60_000L} min of streaming " +
                    "and this sensor has never delivered one; the bind never completed — starting a fresh bind"
        )
        bound = false
        ct5CipherKey = -1
        ct5RandomB = null
        persistAlgorithmState()
        recoverGattAndReconnect("CT5 cached cipher never streamed", ACTIVE_SESSION_RECONNECT_DELAY_MS)
    }

    private fun ct5UnprovenCipherTimeoutMs(): Long =
        2L * profile.readingIntervalMinutes * 60_000L + 60_000L

    private val connectWatchdog = Runnable {
        if (stop || phase != Phase.CONNECTING) return@Runnable
        Log.w(TAG, "No GATT callback for ${connectWatchdogMs() / 1000}s — resetting connection")
        recoverGattAndReconnect("connect watchdog", ACTIVE_SESSION_RECONNECT_DELAY_MS)
    }

    private fun armConnectWatchdog() {
        handler.removeCallbacks(connectWatchdog)
        if (!stop) handler.postDelayed(connectWatchdog, connectWatchdogMs())
    }

    private val serviceDiscoveryRetryRunnable: Runnable = Runnable {
        if (stop || serviceDiscoveryHandled) return@Runnable
        if (serviceDiscoveryRetryCount >= MAX_SERVICE_DISCOVERY_RETRIES) return@Runnable
        val gatt = mBluetoothGatt ?: return@Runnable
        discoverServicesOrRetry(gatt, "retry")
    }

    private val forceScanReconnectRetryRunnable: Runnable = Runnable {
        if (stop) return@Runnable
        if (!shouldForceScanReconnect(System.currentTimeMillis())) {
            // The force-scan window expired without the scanner ever re-seeing the
            // sensor. Force-scan was armed because direct connects kept failing, not
            // because the sensor is gone. Leaving it here stranded the phase at
            // CONNECTING with no attempt ever scheduled (seen 2026-09-14 while the
            // Blueberry app held the CT-14). Clear it and hand the reconnect back to
            // the normal loop.
            forceScanReconnectUntilMs = 0L
            forceScanResultAddress = ""
            forceScanResultAtMs = 0L
            if (phase == Phase.CONNECTING && mBluetoothGatt == null) {
                phase = Phase.IDLE
                Log.i(TAG, "Force-scan window expired; resuming the normal reconnect")
                connectDevice(0)
            }
            return@Runnable
        }
        if (mBluetoothGatt != null || phase == Phase.DISCOVERING || phase == Phase.HANDSHAKING || phase == Phase.STREAMING) {
            return@Runnable
        }
        Log.i(TAG, "Forced scan-result reconnect still pending; restarting scanner")
        phase = Phase.IDLE
        connectDevice(0)
    }

    private fun discoverServicesOrRetry(gatt: BluetoothGatt, reason: String) {
        if (stop || serviceDiscoveryHandled || mBluetoothGatt !== gatt || phase != Phase.DISCOVERING) return
        if (serviceDiscoveryRequestInFlight) {
            Log.d(TAG, "discoverServices($reason) skipped; request already in flight")
            return
        }
        serviceDiscoveryRequestInFlight = true
        serviceDiscoveryRetryCount++
        val started = runCatching { gatt.discoverServices() }
            .onFailure { Log.stack(TAG, "discoverServices($reason)", it) }
            .getOrDefault(false)
        Log.d(TAG, "discoverServices($reason) started=$started attempt=$serviceDiscoveryRetryCount")
        if (!started) {
            serviceDiscoveryRequestInFlight = false
            if (serviceDiscoveryRetryCount < MAX_SERVICE_DISCOVERY_RETRIES + 1) {
                handler.postDelayed(serviceDiscoveryRetryRunnable, SERVICE_DISCOVERY_RETRY_DELAY_MS)
            } else {
                noteServiceDiscoveryFailure("discoverServices returned false")
                recoverGattAndReconnect(
                    reason = "discoverServices returned false",
                    delayMs = SERVICE_DISCOVERY_HARD_RECOVERY_DELAY_MS,
                    refreshGattCache = true,
                )
            }
        }
    }

    private val cccdWriteTimeoutRunnable: Runnable = Runnable {
        val gatt = pendingCccdGatt ?: return@Runnable
        if (stop || mBluetoothGatt !== gatt || phase != Phase.DISCOVERING) return@Runnable
        Log.w(TAG, "CCCD write callback timed out; closing stale GATT before retry")
        recoverGattAndReconnect("CCCD write timeout", ACTIVE_SESSION_RECONNECT_DELAY_MS)
    }

    private fun isBluetoothAdapterReady(): Boolean {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return false
        return adapter.isEnabled
    }

    private fun clearGattCallbacks() {
        handler.removeCallbacks(serviceDiscoveryWatchdog)
        handler.removeCallbacks(connectWatchdog)
        handler.removeCallbacks(ct5HandshakeStallRunnable)
        handler.removeCallbacks(ct5UnprovenCipherRunnable)
        handler.removeCallbacks(ct5HistorySettleRunnable)
        handler.removeCallbacks(serviceDiscoveryRetryRunnable)
        handler.removeCallbacks(cccdWriteTimeoutRunnable)
        handler.removeCallbacks(forceScanReconnectRetryRunnable)
        handler.removeCallbacks(noDataWatchdog)
        handler.removeCallbacks(pullFallbackRunnable)
        handler.removeCallbacks(telemetryCheckRunnable)
        telemetryLivePushesUntilCheck = -1
        pendingCccdGatt = null
        clearProtocolFrameTimeout()
        stopHistoryBackfill(rememberForReconnect = true)
    }

    private fun clearGattReferences() {
        val dropped = synchronized(pendingGattWrites) {
            val writes = ArrayList<PendingGattWrite>(pendingGattWrites.size + 1)
            activeGattWrite?.let(writes::add)
            writes.addAll(pendingGattWrites)
            pendingGattWrites.clear()
            activeGattWrite = null
            writeInFlight = false
            protocolResponseInFlight = false
            protocolResponseRequestOpcode = 0
            ct2SentinelAdvancementAmbiguous = false
            ct2GapPausedForSession = false
            writes
        }
        dropped.forEach(::notifyGattWriteDropped)
        handler.removeCallbacks(drainGattWriteQueueRunnable)
        primaryService = null
        charNotify = null
        charWrite = null
        serviceDiscoveryHandled = false
        serviceDiscoveryRetryCount = 0
        serviceDiscoveryRequestInFlight = false
        mBluetoothGatt = null
        mActiveBluetoothDevice = null
    }

    private fun recoverGattAndReconnect(
        reason: String,
        delayMs: Long = ACTIVE_SESSION_RECONNECT_DELAY_MS,
        refreshGattCache: Boolean = false,
    ) {
        if (stop) return
        val gatt = mBluetoothGatt
        Log.w(TAG, "Recovering GATT: $reason")
        recordSessionOutcome()
        clearGattCallbacks()
        phase = Phase.IDLE
        clearGattReferences()
        if (refreshGattCache && gatt != null) {
            refreshGattCache(gatt, reason)
        }
        runCatching { gatt?.disconnect() }
            .onFailure { Log.stack(TAG, "recoverGattAndReconnect(disconnect:$reason)", it) }
        runCatching { gatt?.close() }
            .onFailure { Log.stack(TAG, "recoverGattAndReconnect(close:$reason)", it) }
        scheduleReconnect(reason, maxOf(delayMs, sessionReconnectDelayMs()))
        UiRefreshBus.requestStatusRefresh()
    }

    private fun refreshGattCache(gatt: BluetoothGatt, reason: String) {
        runCatching {
            val refreshMethod = BluetoothGatt::class.java.getMethod("refresh")
            refreshMethod.isAccessible = true
            refreshMethod.invoke(gatt) as? Boolean ?: false
        }.onSuccess { refreshed ->
            Log.d(TAG, "BluetoothGatt.refresh($reason)=$refreshed")
        }.onFailure { t ->
            Log.d(TAG, "BluetoothGatt.refresh($reason) unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun noteServiceDiscoveryFailure(reason: String) {
        serviceDiscoveryFailureStreak++
        val gatt = mBluetoothGatt
        val device = gatt?.device ?: mActiveBluetoothDevice
        val bondState = device?.bondState ?: BluetoothDevice.BOND_NONE
        Log.w(
            TAG,
            "Service discovery failure #$serviceDiscoveryFailureStreak ($reason, bond=${bondStateName(bondState)})"
        )
        if (serviceDiscoveryFailureStreak >= SERVICE_DISCOVERY_BOND_RECOVERY_THRESHOLD) {
            removeUnexpectedBondForDiscoveryRecovery(device, reason)
        }
        if (serviceDiscoveryFailureStreak >= SERVICE_DISCOVERY_FORCE_SCAN_THRESHOLD) {
            forceScanReconnectUntilMs = System.currentTimeMillis() + FORCE_SCAN_RECONNECT_WINDOW_MS
            forceScanResultAddress = ""
            forceScanResultAtMs = 0L
            mActiveBluetoothDevice = null
            Log.w(
                TAG,
                "Forcing scan-result reconnect for ${FORCE_SCAN_RECONNECT_WINDOW_MS / 1000}s after $reason"
            )
        }
    }

    private fun noteServiceDiscoverySuccess() {
        if (serviceDiscoveryFailureStreak > 0) {
            Log.i(TAG, "Service discovery recovered after $serviceDiscoveryFailureStreak failure(s)")
        }
        serviceDiscoveryFailureStreak = 0
        forceScanReconnectUntilMs = 0L
        forceScanResultAddress = ""
        forceScanResultAtMs = 0L
        handler.removeCallbacks(forceScanReconnectRetryRunnable)
    }

    private fun shouldForceScanReconnect(now: Long): Boolean =
        forceScanReconnectUntilMs > now

    private fun hasForceScanResultForActiveDevice(now: Long): Boolean {
        val address = mActiveDeviceAddress ?: return false
        return forceScanResultAtMs > 0L &&
                now - forceScanResultAtMs <= FORCE_SCAN_RECONNECT_WINDOW_MS &&
                forceScanResultAddress.equals(address, ignoreCase = true)
    }

    private fun armForceScanReconnectRetry() {
        handler.removeCallbacks(forceScanReconnectRetryRunnable)
        handler.postDelayed(forceScanReconnectRetryRunnable, FORCE_SCAN_RETRY_MS)
    }

    private fun removeUnexpectedBondForDiscoveryRecovery(device: BluetoothDevice?, reason: String): Boolean {
        if (device == null) return false
        val bondState = device.bondState
        if (bondState != BluetoothDevice.BOND_BONDED && bondState != BluetoothDevice.BOND_BONDING) return false
        return runCatching {
            val removeBond = device.javaClass.getMethod("removeBond")
            val removed = removeBond.invoke(device) as? Boolean ?: false
            Log.w(
                TAG,
                "Removed unexpected Android bond for ${device.address} after $reason " +
                        "(state=${bondStateName(bondState)}, removed=$removed)"
            )
            removed
        }.onFailure { t ->
            Log.w(TAG, "Failed to remove unexpected Android bond after $reason: ${t.message}")
        }.getOrDefault(false)
    }

    private fun bondStateName(state: Int): String =
        when (state) {
            BluetoothDevice.BOND_NONE -> "none"
            BluetoothDevice.BOND_BONDING -> "bonding"
            BluetoothDevice.BOND_BONDED -> "bonded"
            else -> state.toString()
        }

    private fun shouldForceStaleGattReconnect(now: Long): Boolean {
        if (phase == Phase.IDLE) return false
        if (mBluetoothGatt == null) return true
        if (phase == Phase.CONNECTING || phase == Phase.DISCOVERING) {
            return lastConnectRequestAtMs > 0L && now - lastConnectRequestAtMs > STALE_GATT_RECOVERY_MS
        }
        if (phase == Phase.HANDSHAKING) {
            val sinceFrame = if (lastProtocolFrameAtMs > 0L) now - lastProtocolFrameAtMs else Long.MAX_VALUE
            return sinceFrame > STALE_GATT_RECOVERY_MS
        }
        return false
    }

    private fun cancelReconnect() {
        handler.removeCallbacks(reconnectRunnable)
        reconnectReason = ""
    }

    /**
     * How long a freshly established streaming session is protected from the
     * shared loss-of-signal recovery in [SuperGattCallback.reconnect].
     *
     * That check is glucose-timestamp driven and cannot see that we just finished
     * a handshake. In the 2026-08-17 trace it fired an alarm armed from the 16:52
     * reading and disconnected a session established at 16:55, seconds before the
     * next 3-minute push was due. One cadence slot plus slack is enough for the
     * recovered link to prove itself.
     */
    private fun reconnectGraceMs(): Long =
        profile.readingIntervalMinutes * 60L * 1000L + RECONNECT_GRACE_SLACK_MS

    /**
     * The shared alarm path may ask every sensor to re-establish its link. For a
     * session that has just completed its handshake this is destructive: it tears
     * down a working GATT before the sensor's next scheduled push. Returning true
     * means "handled, no scan needed" — the link is up.
     */
    override fun reconnect(now: Long): Boolean {
        if (!stop && phase == Phase.STREAMING) {
            if (shouldDeferLossOfSignalReconnect(streamingSinceMs, now, reconnectGraceMs())) {
                Log.i(
                    TAG,
                    "Ignoring loss-of-signal reconnect: streaming session is only " +
                            "${(now - streamingSinceMs) / 1000}s old; waiting for the next " +
                            "${profile.readingIntervalMinutes}-minute push"
                )
                return true
            }
            // A push that carried no glucose is still proof the link works. The alarm
            // is armed from the last reading and cannot see the difference; the driver
            // can, and noDataWatchdog has always used exactly this timestamp.
            val lastDataMs = lastSensorDataAtMs()
            if (hasRecentSensorData(lastDataMs, now, reconnectGraceMs())) {
                Log.i(
                    TAG,
                    "Ignoring loss-of-signal reconnect: last push was " +
                            "${(now - lastDataMs) / 1000}s ago, inside the " +
                            "${profile.readingIntervalMinutes}-minute cadence"
                )
                return true
            }
        }
        // Genuinely out of contact. Take the disconnect ourselves rather than letting
        // the base class disconnect and open a new connection in the same breath: the
        // GATT is closed on the disconnect callback, and scheduleReconnect from there
        // reconnects in a defined order with the usual backoff.
        val gatt = mBluetoothGatt
        if (!stop && gatt != null) {
            Log.i(TAG, "Loss-of-signal reconnect: closing the link before reconnecting")
            noteLossOfSignal(now)
            runCatching { gatt.disconnect() }
                .onFailure { Log.stack(TAG, "reconnect(disconnect)", it) }
            UiRefreshBus.requestStatusRefresh()
            return true
        }
        return super.reconnect(now)
    }

    /**
     * Inherit the user's setting until a direct connect has proved itself unable to
     * reach this transmitter, then let the stack wait for an advertisement instead of
     * burning another 30-second timer. Kept free of side effects: it is read again to
     * record which mode a connection was established with.
     */
    override fun useAutoConnect(): Boolean = connectMode.useAutoConnect(super.useAutoConnect())

    private fun scheduleReconnect(reason: String, delayMs: Long = ACTIVE_SESSION_RECONNECT_DELAY_MS) {
        if (stop) return
        reconnectReason = reason
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    /** A new GATT session has proved nothing yet, including that it can carry data. */
    private fun beginGattSession() {
        synchronized(sessionLock) {
            sessionDeliveredData = false
            sessionOutcomeRecorded = false
        }
    }

    /** Any decoded frame from the sensor proves this session is usable. */
    private fun noteSessionSensorData() {
        synchronized(sessionLock) {
            sessionDeliveredData = true
            sessionChurn.onSessionDeliveredData()
        }
    }

    /**
     * Record how the current session ended, once. Both the recovery path and the
     * stack's own disconnect callback lead here, and closing a GATT on purpose
     * often produces the second one — counting it twice would double the backoff.
     */
    private fun recordSessionOutcome() {
        synchronized(sessionLock) {
            if (sessionOutcomeRecorded) return
            sessionOutcomeRecorded = true
            sessionChurn.onSessionEnded(sessionDeliveredData)
        }
    }

    /** Backoff earned by sessions that established a link and then delivered nothing. */
    private fun sessionReconnectDelayMs(): Long = sessionChurn.retryDelayMs(ACTIVE_SESSION_RECONNECT_DELAY_MS)

    private fun noDataWatchdogMs(): Long =
        NO_DATA_WATCHDOG_MULTIPLIER * profile.readingIntervalMinutes * 60L * 1000L

    private fun connectWatchdogMs(): Long =
        maxOf(STALE_GATT_RECOVERY_MS, profile.readingIntervalMinutes * 60L * 1000L)

    private fun armNoDataWatchdog() {
        handler.removeCallbacks(noDataWatchdog)
        if (lastSensorDataAtMs() > 0L) {
            handler.postDelayed(noDataWatchdog, noDataWatchdogMs())
        }
    }

    private fun armPullFallback() {
        handler.removeCallbacks(pullFallbackRunnable)
        val delayMs = PULL_FALLBACK_MULTIPLIER * profile.readingIntervalMinutes * 60L * 1000L
        handler.postDelayed(pullFallbackRunnable, delayMs)
    }

    private fun usesSummedFrames(): Boolean =
        familyEntry.family in setOf(
            AnytimeConstants.Family.CT2_5,
            AnytimeConstants.Family.CT3_PLUS,
            AnytimeConstants.Family.CT3_YUWELL,
            AnytimeConstants.Family.CT3_ULTRASONIC,
            AnytimeConstants.Family.CT4,
            AnytimeConstants.Family.CT5,
        )

    private fun isCt5(): Boolean = familyEntry.family == AnytimeConstants.Family.CT5

    private fun isCt2(): Boolean = familyEntry.family == AnytimeConstants.Family.CT2

    private fun usesWideRawRecords(): Boolean = usesSummedFrames() && !isCt5()

    private fun supportsLegacySeriesHistory(): Boolean =
        legacySeriesHistorySupported && usesWideRawRecords() && !isCt2()

    private fun historyPullCount(nextId: Int): Int {
        // 0x37 carries an explicit count, so a two-record gap asks for two records
        // instead of pulling fifteen and discarding thirteen duplicates.
        if (isCt5() && ct5SingleRecordHistoryOnly) return 1
        if (!isCt5() && !supportsLegacySeriesHistory()) return 1
        val stopRemaining = (historyStopBeforeId - nextId).coerceAtLeast(1)
        return HISTORY_PULL_SERIES_COUNT.coerceAtMost(stopRemaining)
    }

    private fun checkFrame(): ByteArray =
        if (isCt2()) AnytimeFrames.Builders.ct2Check()
        else if (usesSummedFrames()) AnytimeFrames.Builders.checkSummed() else AnytimeFrames.Builders.check()

    private fun initFrame(): ByteArray =
        if (isCt2()) AnytimeFrames.Builders.ct2Init()
        else if (usesPlainControlFrames()) AnytimeFrames.Builders.init()
        else if (usesSummedFrames()) AnytimeFrames.Builders.initSummed()
        else AnytimeFrames.Builders.init()

    private fun lowPowerFrame(): ByteArray =
        if (isCt2()) AnytimeFrames.Builders.ct2LowPower()
        else if (usesPlainControlFrames()) AnytimeFrames.Builders.lowPower()
        else if (usesSummedFrames()) AnytimeFrames.Builders.lowPowerSummed()
        else AnytimeFrames.Builders.lowPower()

    private fun resetFrame(): ByteArray =
        if (usesSummedFrames()) AnytimeFrames.Builders.resetSummed() else AnytimeFrames.Builders.reset()

    private fun unbindFrame(): ByteArray =
        if (isCt2()) AnytimeFrames.Builders.ct2Unbind()
        else if (isCt5()) AnytimeFrames.Builders.ct5EndCycle(ct5TempId)
        else if (usesSummedFrames()) AnytimeFrames.Builders.unbindSummed() else AnytimeFrames.Builders.unbind()

    private fun setDateFrame(): ByteArray =
        if (isCt2()) AnytimeFrames.Builders.ct2SetDate()
        else if (isCt5()) AnytimeFrames.Builders.ct5GetDate()
        else if (usesPlainControlFrames()) AnytimeFrames.Builders.setDate()
        else if (usesSummedFrames()) AnytimeFrames.Builders.setDateSummed()
        else AnytimeFrames.Builders.setDate()

    private fun pullGlucoseFrame(nextId: Int, count: Int = 1): ByteArray =
        if (isCt2()) AnytimeFrames.Builders.ct2PullGlucose(nextId)
        else if (isCt5()) AnytimeFrames.Builders.ct5PullGlucoseSeries(nextId, count.coerceAtLeast(1))
        else if (count > 1 && supportsLegacySeriesHistory()) AnytimeFrames.Builders.pullGlucoseSeriesSummed(nextId, count)
        else if (usesPlainControlFrames()) AnytimeFrames.Builders.pullGlucose(nextId)
        else if (usesSummedFrames()) AnytimeFrames.Builders.pullGlucoseSummed(nextId)
        else AnytimeFrames.Builders.pullGlucose(nextId)

    private fun inputKrFrame(k: Float, r: Float): ByteArray =
        if (isCt5()) {
            if (ct5CipherKey in 0..255) {
                AnytimeFrames.Builders.ct5SetParameters(k, r, ct5CipherKey, ct5TempId.ifBlank { generateCt5TempId() })
            } else {
                ByteArray(0)
            }
        } else if (usesSummedFrames()) AnytimeFrames.Builders.inputKRSummed(k, r) else AnytimeFrames.Builders.inputKR(k, r)

    private fun inputBgFrame(mgdl: Int): ByteArray =
        if (isCt5()) AnytimeFrames.Builders.ct5InputBgMg(mgdl)
        else if (usesSummedFrames()) AnytimeFrames.Builders.inputBgMgSummed(mgdl) else AnytimeFrames.Builders.inputBgMg(mgdl)

    private fun transmitterFormalFrame(): ByteArray =
        if (usesSummedFrames()) AnytimeFrames.Builders.transmitterFormalSummed() else AnytimeFrames.Builders.transmitterFormal()

    private fun usesPlainControlFrames(): Boolean = isCt2()

    private fun generateCt5TempId(): String {
        val generated = (1000 + ct5Random.nextInt(9000)).toString()
        ct5TempId = generated
        return generated
    }

    private fun generateCt5RandomBytes(): IntArray =
        IntArray(4) { ct5Random.nextInt(256) }

    private fun armProtocolFrameTimeout(tag: String) {
        lastProtocolFrameTag = tag
        lastProtocolFrameAtMs = System.currentTimeMillis()
        handler.removeCallbacks(protocolFrameTimeoutRunnable)
        handler.postDelayed(protocolFrameTimeoutRunnable, PROTOCOL_FRAME_TIMEOUT_MS)
    }

    private fun clearProtocolFrameTimeout() {
        handler.removeCallbacks(protocolFrameTimeoutRunnable)
        lastProtocolFrameTag = ""
    }

    private fun tryCt4HandshakeFallback(): Boolean {
        val timedOutTag = lastProtocolFrameTag
        if (timedOutTag.startsWith("setDate")) {
            return false
        }
        if (timedOutTag.startsWith("init")) {
            return false
        }
        if (!timedOutTag.startsWith("transmitterFormal") && !timedOutTag.startsWith("check")) {
            Log.i(TAG, "CT4 fallback skipped after $timedOutTag")
            return false
        }
        ct4HandshakeFallbackStep++
        return when (ct4HandshakeFallbackStep) {
            1 -> {
                Log.i(TAG, "CT4 fallback: sending summed check")
                writeFrame(AnytimeFrames.Builders.checkSummed(), "check(ct4-fallback-sum)")
                true
            }
            2 -> {
                Log.i(TAG, "CT4 fallback: requesting plain formal version")
                writeFrame(AnytimeFrames.Builders.transmitterFormal(), "transmitterFormal(ct4-fallback-plain)")
                true
            }
            3 -> {
                Log.i(TAG, "CT4 fallback: sending plain check")
                writeFrame(AnytimeFrames.Builders.check(), "check(ct4-fallback-plain)")
                true
            }
            else -> false
        }
    }

    // ---- BLE lifecycle ----

    override fun getService(): UUID = primaryServiceUuid

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        if (stop) return false
        val now = System.currentTimeMillis()
        if (!isBluetoothAdapterReady()) {
            if (phase != Phase.IDLE || mBluetoothGatt != null) {
                recoverGattAndReconnect("Bluetooth adapter is off", ACTIVE_SESSION_RECONNECT_DELAY_MS)
            } else {
                scheduleReconnect("Bluetooth adapter is off", ACTIVE_SESSION_RECONNECT_DELAY_MS)
            }
            return false
        }
        val forceScan = shouldForceScanReconnect(now)
        if (forceScan && mActiveBluetoothDevice != null && !hasForceScanResultForActiveDevice(now)) {
            Log.i(TAG, "Discarding cached BLE device; waiting for scan result before reconnecting to $SerialNumber")
            mActiveBluetoothDevice = null
        }
        resolveActiveDeviceFromStoredAddress()
        if (forceScan && mActiveBluetoothDevice == null) {
            Log.i(TAG, "Restarting BLE scanner for force-scan reconnect to $SerialNumber")
            SensorBluetooth.blueone?.stopScan(false)
        }
        val forceScanConnectAttempt =
            forceScan && phase == Phase.CONNECTING && mBluetoothGatt == null
        if (!forceScanConnectAttempt && (phase == Phase.CONNECTING || phase == Phase.DISCOVERING ||
            phase == Phase.HANDSHAKING || phase == Phase.STREAMING
        )) {
            if (shouldForceStaleGattReconnect(now)) {
                recoverGattAndReconnect("stale $phase before connectDevice", 250L)
                return true
            }
            val hasGatt = mBluetoothGatt != null
            val hasDevice = mActiveBluetoothDevice != null || !mActiveDeviceAddress.isNullOrBlank()
            if (hasGatt || hasDevice) return true
        }
        lastConnectRequestAtMs = now
        phase = Phase.CONNECTING
        armConnectWatchdog()
        val scheduled = super.connectDevice(delayMillis)
        if (!scheduled && forceScan && phase == Phase.CONNECTING) {
            Log.i(TAG, "Forced scan-result reconnect is waiting for scanner to rediscover $SerialNumber")
            armForceScanReconnectRetry()
            UiRefreshBus.requestStatusRefresh()
            return true
        }
        if (!scheduled && phase == Phase.CONNECTING) {
            phase = Phase.IDLE
            scheduleReconnect("connectDevice returned false", ACTIVE_SESSION_RECONNECT_DELAY_MS)
        }
        return scheduled
    }

    private fun resolveActiveDeviceFromStoredAddress() {
        if (mActiveBluetoothDevice != null) return
        if (shouldForceScanReconnect(System.currentTimeMillis())) {
            Log.i(TAG, "Waiting for BLE scan result before reconnecting to $SerialNumber")
            return
        }
        val address = mActiveDeviceAddress
            ?.trim()
            ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
            ?: return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        mActiveBluetoothDevice = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
        if (mActiveBluetoothDevice != null) {
            Log.i(TAG, "Resolved active BLE device from stored address $address")
        }
    }

    override fun setDevice(device: BluetoothDevice?) {
        val now = System.currentTimeMillis()
        if (device != null && shouldForceScanReconnect(now)) {
            forceScanResultAddress = device.address.orEmpty()
            forceScanResultAtMs = now
            Log.i(TAG, "Force-scan reconnect matched advertisement from ${device.address}")
        }
        super.setDevice(device)
    }

    override fun matchDeviceName(deviceName: String?, address: String?): Boolean {
        val trimmed = deviceName?.trim().orEmpty()
        val knownAddress = mActiveDeviceAddress?.takeIf { it.isNotBlank() }
        if (knownAddress != null && address != null && address.equals(knownAddress, ignoreCase = true)) return true
        if (!address.isNullOrBlank() &&
            AnytimeConstants.canonicalSensorId(address).equals(SerialNumber, ignoreCase = true)
        ) {
            return true
        }
        if (trimmed.isEmpty()) return false
        val advertisedCanonical = AnytimeConstants.canonicalSensorId(trimmed)
        if (advertisedCanonical.equals(SerialNumber, ignoreCase = true)) return true
        return AnytimeConstants.isAnytimeDevice(trimmed)
    }

    override fun setDeviceAddress(address: String?) {
        super.setDeviceAddress(address)
        val normalized = address?.trim().orEmpty().takeIf { it.isNotEmpty() } ?: return
        val ctx = Applic.app ?: return
        val sensorId = SerialNumber ?: return
        AnytimeRegistry.ensureSensorRecord(
            context = ctx,
            sensorId = sensorId,
            address = normalized,
            displayName = familyEntry.family.displayName.ifBlank { AnytimeConstants.DEFAULT_DISPLAY_NAME },
        )
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        observeApplicationTransportState(gatt, newState)
        noteFirstGattCallback("onConnectionStateChange", gatt)
        super.onConnectionStateChange(gatt, status, newState)
        if (stop) return
        val currentGatt = mBluetoothGatt
        if (currentGatt != null && currentGatt !== gatt) {
            Log.d(TAG, "Ignoring stale GATT state=$newState status=$status for $SerialNumber")
            if (newState == BluetoothProfile.STATE_CONNECTED) runCatching { gatt.disconnect() }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { gatt.close() }
            return
        }
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                Log.i(TAG, "Connected to ${gatt.device?.address}")
                // Nothing between opening the attempt and this callback can change the
                // mode, so asking again reports what this connection was opened with.
                connectMode.onConnected(usedAutoConnect = useAutoConnect())
                beginGattSession()
                cancelReconnect()
                clearGattCallbacks()
                mBluetoothGatt = gatt
                mActiveBluetoothDevice = gatt.device
                connectTime = System.currentTimeMillis()
                serviceDiscoveryHandled = false
                serviceDiscoveryRetryCount = 0
                serviceDiscoveryRequestInFlight = false
                phase = Phase.DISCOVERING
                // A new GATT session clears any "history is unhealthy" state from
                // the previous one. Nothing about 0x37 is disabled across sessions.
                ct5HistoryHealth.onGattSessionStarted()
                ct5SingleRecordHistoryOnly = false
                val mtuStarted = runCatching { gatt.requestMtu(AnytimeConstants.DEFAULT_MTU) }
                    .onFailure { Log.stack(TAG, "requestMtu", it) }
                    .getOrDefault(false)
                Log.d(TAG, "requestMtu(${AnytimeConstants.DEFAULT_MTU}) started=$mtuStarted")
                // Wait for onMtuChanged before discovering. Calling discoverServices while
                // the MTU exchange is still outstanding makes the stack drop the request
                // ("already has a pending command"); onServicesDiscovered then never arrives
                // and the driver sits in DISCOVERING until the sensor drops the idle link and
                // the cycle repeats. Same failure AiDexBleManager documents. Fall back only if
                // the stack never delivers onMtuChanged.
                // CT3-Ultrasonic chips additionally wedge if discoverServices is issued
                // before onMtuChanged completes, so they keep their own proven 3000ms
                // fallback. The discoverServicesOrRetry guards (serviceDiscoveryHandled /
                // request-in-flight) make a late fallback a no-op when onMtuChanged
                // already triggered discovery.
                if (mtuStarted) {
                    val isUltrasonic = familyEntry.family == AnytimeConstants.Family.CT3_ULTRASONIC
                    handler.postDelayed(
                        {
                            discoverServicesOrRetry(
                                gatt,
                                if (isUltrasonic) "ultrasonic-mtu-fallback" else "mtu-callback-timeout",
                            )
                        },
                        if (isUltrasonic) ULTRASONIC_MTU_CALLBACK_FALLBACK_MS else MTU_CALLBACK_FALLBACK_MS,
                    )
                } else {
                    discoverServicesOrRetry(gatt, "connected-fallback")
                }
                handler.postDelayed(serviceDiscoveryWatchdog, SERVICE_DISCOVERY_TIMEOUT_MS)
                UiRefreshBus.requestStatusRefresh()
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                val now = System.currentTimeMillis()
                val liveAgeMs = if (lastLiveFrameAtMs > 0L) now - lastLiveFrameAtMs else -1L
                val streamingAgeMs = if (streamingSinceMs > 0L) now - streamingSinceMs else -1L
                Log.i(TAG, "Disconnected (status=$status) phase=$phase liveAgeMs=$liveAgeMs streamingAgeMs=$streamingAgeMs")
                // A disconnect out of CONNECTING never reached the transmitter, so
                // status 147 here is Android's direct-connect timer expiring rather
                // than a link that dropped.
                val couldReachDirectly = !connectMode.directConnectUnreachable
                connectMode.onDisconnected(status, wasConnecting = phase == Phase.CONNECTING)
                if (couldReachDirectly && connectMode.directConnectUnreachable) {
                    Log.i(
                        TAG,
                        "Direct connect timed out without reaching $SerialNumber; waiting for it " +
                                "to advertise instead until a direct connect succeeds again"
                    )
                }
                phase = Phase.IDLE
                streamingSinceMs = 0L
                writeInFlight = false
                handler.removeCallbacks(ct5HistorySettleRunnable)
                // An outstanding pull is interrupted, not unsupported: keep the
                // range so the next session repairs exactly what is still missing.
                if (historyBackfillActive) {
                    Log.i(TAG, "History pull interrupted by disconnect; range kept for the next session")
                    flushPendingHistoryRoomImports()
                    stopHistoryBackfill(rememberForReconnect = true)
                }
                clearGattCallbacks()
                runCatching { gatt.close() }
                clearGattReferences()
                if (ct5EndCycleRestartPending && ct5EndCycleAccepted) {
                    cancelReconnect()
                    handler.removeCallbacks(ct5EndCycleDisconnectRunnable)
                    handler.removeCallbacks(ct5EndCycleReconnectRunnable)
                    Log.i(
                        TAG,
                        "CT5 end-cycle disconnect observed; delaying reconnect for " +
                                "${CT5_END_CYCLE_RESTART_DELAY_MS}ms"
                    )
                    handler.postDelayed(ct5EndCycleReconnectRunnable, CT5_END_CYCLE_RESTART_DELAY_MS)
                } else {
                    if (ct5EndCycleRestartPending) {
                        val stage = if (ct5EndCycleWriteConfirmed) {
                            "after the authenticated unbind write but before transmitter acknowledgement"
                        } else {
                            "during identity validation"
                        }
                        Log.w(TAG, "CT5 end-cycle interrupted $stage; preserving the existing session")
                        ct5EndCycleRestartPending = false
                        ct5EndCycleWriteConfirmed = false
                        ct5EndCycleAccepted = false
                        ct5EndCycleBindProbePending = false
                        ct5EndCycleVariantIndex = 0
                        ct5EndCycleReRegisterInFlight = false
                        ct5EndCycleReRegisterDone = false
                        ct5EndCycleSsnInFlight = false
                    }
                    if (!stop) {
                        recordSessionOutcome()
                        scheduleReconnect(
                            "GATT disconnect status=$status",
                            maxOf(
                                connectMode.retryDelayMs(
                                    baseDelayMs = ACTIVE_SESSION_RECONNECT_DELAY_MS,
                                    readingIntervalMs = profile.readingIntervalMinutes * 60L * 1000L,
                                ),
                                sessionReconnectDelayMs(),
                            ),
                        )
                    }
                }
                UiRefreshBus.requestStatusRefresh()
            }
            else -> if (phase == Phase.CONNECTING && status != BluetoothGatt.GATT_SUCCESS) {
                phase = Phase.IDLE
            }
        }
    }

    override fun onConnectionParamsUpdated(gatt: BluetoothGatt, interval: Int, latency: Int, timeout: Int, status: Int) {
        if (stop || mBluetoothGatt !== gatt) return
        Log.i(TAG, "Connection parameters interval=$interval latency=$latency timeout=$timeout status=$status")
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        Log.d(TAG, "MTU=$mtu status=$status")
        if (status == BluetoothGatt.GATT_SUCCESS && phase == Phase.DISCOVERING && mBluetoothGatt === gatt && !serviceDiscoveryHandled) {
            discoverServicesOrRetry(gatt, "mtu")
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (mBluetoothGatt !== gatt) {
            Log.d(TAG, "Ignoring services callback from stale GATT")
            return
        }
        if (serviceDiscoveryHandled) {
            Log.d(TAG, "Ignoring duplicate services callback")
            return
        }
        serviceDiscoveryRequestInFlight = false
        handler.removeCallbacks(serviceDiscoveryWatchdog)
        handler.removeCallbacks(serviceDiscoveryRetryRunnable)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "onServicesDiscovered failed status=$status")
            noteServiceDiscoveryFailure("services discovery failed status=$status")
            recoverGattAndReconnect(
                reason = "services discovery failed status=$status",
                delayMs = SERVICE_DISCOVERY_HARD_RECOVERY_DELAY_MS,
                refreshGattCache = true,
            )
            return
        }
        serviceDiscoveryHandled = true
        // Try proprietary 0x1000 first, fall back to legacy 0xFFF0.
        var svc: BluetoothGattService? = gatt.getService(AnytimeConstants.SERVICE_PRIMARY)
        if (svc != null) {
            primaryServiceUuid = AnytimeConstants.SERVICE_PRIMARY
            charNotify = svc.getCharacteristic(AnytimeConstants.CHAR_NOTIFY_PRIMARY)
            charWrite = svc.getCharacteristic(AnytimeConstants.CHAR_WRITE_PRIMARY)
        } else {
            svc = gatt.getService(AnytimeConstants.SERVICE_LEGACY_CT2)
            if (svc != null) {
                primaryServiceUuid = AnytimeConstants.SERVICE_LEGACY_CT2
                charNotify = svc.getCharacteristic(AnytimeConstants.CHAR_NOTIFY_LEGACY)
                charWrite = svc.getCharacteristic(AnytimeConstants.CHAR_WRITE_LEGACY)
            }
        }
        primaryService = svc
        val notify = charNotify
        val write = charWrite
        if (svc == null || notify == null || write == null) {
            Log.e(TAG, "Required Anytime characteristics not found")
            logDiscoveredServices(gatt)
            noteServiceDiscoveryFailure("missing characteristics")
            recoverGattAndReconnect(
                reason = "missing characteristics",
                delayMs = SERVICE_DISCOVERY_HARD_RECOVERY_DELAY_MS,
                refreshGattCache = true,
            )
            return
        }
        noteServiceDiscoverySuccess()
        Log.i(
            TAG,
            "GATT service=${svc.uuid} notify=${notify.uuid} props=0x%02X write=${write.uuid} props=0x%02X".format(
                notify.properties,
                write.properties,
            )
        )
        gatt.setCharacteristicNotification(notify, true)
        val cccd = notify.getDescriptor(AnytimeConstants.CCCD)
        if (cccd != null) {
            cccd.value = if ((notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            Log.d(TAG, "Writing CCCD=${cccd.value.joinToHex()}")
            val started = runCatching { gatt.writeDescriptor(cccd) }.getOrDefault(false)
            if (!started) {
                Log.w(TAG, "writeDescriptor returned false; starting handshake without descriptor callback")
                pendingCccdGatt = null
                beginHandshake(gatt, "cccd-write-false")
            } else {
                pendingCccdGatt = gatt
                handler.removeCallbacks(cccdWriteTimeoutRunnable)
                handler.postDelayed(cccdWriteTimeoutRunnable, CCCD_WRITE_TIMEOUT_MS)
            }
        } else {
            Log.w(TAG, "Notify characteristic has no CCCD descriptor")
            beginHandshake(gatt, "missing-cccd")
        }
    }

    private fun logDiscoveredServices(gatt: BluetoothGatt) {
        val services = gatt.services.orEmpty()
        if (services.isEmpty()) {
            Log.w(TAG, "Discovered service list is empty")
            return
        }
        val summary = services.take(8).joinToString(" | ") { service ->
            val chars = service.characteristics.orEmpty().take(8).joinToString(",") { characteristic ->
                "${characteristic.uuid}/0x%02X".format(characteristic.properties)
            }
            "${service.uuid}[$chars]"
        }
        val suffix = if (services.size > 8) " | ... +${services.size - 8} services" else ""
        Log.w(TAG, "Discovered services without Anytime characteristics: $summary$suffix")
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        Log.d(TAG, "onDescriptorWrite ${descriptor.uuid} status=$status")
        if (mBluetoothGatt !== gatt) {
            Log.d(TAG, "Ignoring descriptor callback from stale GATT")
            return
        }
        pendingCccdGatt = null
        handler.removeCallbacks(cccdWriteTimeoutRunnable)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "onDescriptorWrite status=$status — retry reconnect")
            recoverGattAndReconnect("descriptor write failed status=$status", ACTIVE_SESSION_RECONNECT_DELAY_MS)
            return
        }
        beginHandshake(gatt, "cccd-ok")
    }

    private fun beginHandshake(gatt: BluetoothGatt, reason: String) {
        if (stop || mBluetoothGatt !== gatt) return
        if (phase == Phase.STREAMING || phase == Phase.HANDSHAKING) return
        phase = Phase.HANDSHAKING
        ct4HandshakeFallbackStep = 0
        postVoltagePlainControlFrames = false
        Log.i(TAG, "Starting Anytime handshake ($reason)")

        // SerialNumber is the native sensor id (a MAC on CT-14), so it only helps when the
        // name is missing. gatt.device.name is not stable: at handshake time it can be blank
        // or the generic advert ("CGM Sensor") even though the connect callback saw SN##.
        // mygetDeviceName() returns the name captured at connect, which is the reliable one.
        val cachedName = SerialNumber?.let { AnytimeRegistry.loadDeviceName(Applic.app, it) }.orEmpty()
        val activeName = gatt.device?.name.orEmpty()
        val connectedName = mygetDeviceName().orEmpty()
        val resolvedName = AnytimeConstants.resolveHandshakeName(
            cachedName = cachedName,
            connectedName = connectedName,
            activeName = activeName,
            serial = SerialNumber,
        )
        val nameFamily = AnytimeProfileResolver.familyEntry(resolvedName)
        familyEntry = nameFamily
        if (nameFamily.family != AnytimeConstants.Family.UNKNOWN) {
            // Persist a classifying name: nothing else saves the advertised SN during normal
            // operation, so without this a stored-address reconnect (or a reinstall) falls
            // back to the generic advert and misroutes the handshake.
            SerialNumber?.let { AnytimeRegistry.saveDeviceName(Applic.app, it, resolvedName) }
        } else if (primaryServiceUuid == AnytimeConstants.SERVICE_LEGACY_CT2) {
            // 0xFFF0 is CT2-only, so it beats a name that resolved to UNKNOWN.
            familyEntry = AnytimeConstants.FAMILY_TABLE.first { it.family == AnytimeConstants.Family.CT2 }
        }
        profile = AnytimeProfileResolver.resolve(
            if (nameFamily.family != AnytimeConstants.Family.UNKNOWN) resolvedName else familyEntry.prefix,
        )
        Log.i(
            TAG,
            "Handshake family=${familyEntry.family} name=$resolvedName " +
                    "(cached=$cachedName connected=$connectedName active=$activeName)",
        )

        if (isCt5()) {
            handler.removeCallbacks(ct5HandshakeStallRunnable)
            handler.postDelayed(ct5HandshakeStallRunnable, ct5HandshakeStallTimeoutMs())
        }
        when {
            isCt2() -> {
                Log.i(TAG, "CT2 family — starting handshake")
                sendHandshake(resolvedName)
            }
            familyEntry.family == AnytimeConstants.Family.CT5 && bound -> {
                val randomB = ct5RandomB
                if (randomB != null && randomB.size == 4 && ct5CipherKey in 0..255) {
                    Log.i(TAG, "CT5 bound session — sending identity check")
                    writeFrame(AnytimeFrames.Builders.ct5CheckId(randomB), "ct5-checkID")
                } else if (ct5CipherKey in 0..255) {
                    Log.i(TAG, "CT5 bound session has cached cipher only — waiting for encrypted live stream")
                    enterStreaming("CT5 cached cipher restored")
                } else {
                    Log.w(TAG, "CT5 bound session is missing identity material; probing fresh date while keeping live-push recovery open")
                    writeFrame(setDateFrame(), "ct5-getDate(fresh)")
                }
            }
            familyEntry.family == AnytimeConstants.Family.CT5 -> {
                if (ct5CipherKey in 0..255) {
                    Log.i(TAG, "CT5 cached cipher found — waiting for encrypted live stream")
                    bound = true
                    enterStreaming("CT5 cached cipher available")
                } else {
                    Log.i(TAG, "CT5 family — starting getDate/check/setID/querySSN handshake")
                    writeFrame(setDateFrame(), "ct5-getDate(fresh)")
                }
            }
            bound -> {
                Log.i(TAG, "Already bound — sending reset to confirm session")
                writeFrame(resetFrame(), "reset")
            }
            familyEntry.family in setOf(
                AnytimeConstants.Family.CT3_PLUS,
                AnytimeConstants.Family.CT3_YUWELL,
                AnytimeConstants.Family.CT3_ULTRASONIC,
                AnytimeConstants.Family.CT4,
            ) -> {
                if (familyEntry.family == AnytimeConstants.Family.CT4 && qr == null) {
                    Log.w(TAG, "CT4 QR calibration is missing; continuing BLE handshake but glucose computation may stay unavailable")
                }
                if (isCt4VoltageOne()) {
                    Log.i(TAG, "CT4 voltage mode 1 — skipping formal voltage switch and sending check")
                    writeFrame(checkFrame(), "check(ct4-voltage1)")
                    return
                }
                Log.i(TAG, "Family ${familyEntry.family} — requesting formal version first")
                writeFrame(transmitterFormalFrame(), "transmitterFormal")
            }
            else -> {
                writeFrame(checkFrame(), "check")
            }
        }
    }

    /** CT2 handshake: {0x48, ASCII(own advertised name), sum}. */
    private fun sendHandshake(deviceName: String) {
        val name = deviceName.ifBlank { SerialNumber.orEmpty() }
        if (name.isBlank()) {
            Log.w(TAG, "CT2 handshake has no device name to send")
            writeFrame(checkFrame(), "check(ct2-no-name)")
            return
        }
        writeFrame(AnytimeFrames.Builders.ct2Handshake(name), "ct2-handshake")
    }

    private fun handleHandshakeAck(data: ByteArray) {
        Log.d(TAG, "RX CT2 handshake ack")
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Ignoring CT2 handshake ack while phase=$phase")
            return
        }
        writeFrame(setDateFrame(), "ct2-setDate")
    }

    private fun handleCt2SetDateAck(data: ByteArray) {
        Log.d(TAG, "RX CT2 setDate ack")
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Ignoring CT2 setDate ack while phase=$phase")
            return
        }
        writeFrame(initFrame(), "ct2-init")
    }

    /**
     * CT2 answers the init command with `{0x53, 0x55, 0xAA, sum}`. Without handling it
     * the `ct2-init` protocol timeout fired 8s later and tore the link down, so the
     * driver cycled connect → discovery → handshake → disconnect every few seconds.
     */
    private fun handleCt2InitAck(data: ByteArray) {
        Log.d(TAG, "RX CT2 init ack")
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Ignoring CT2 init ack while phase=$phase")
            return
        }
        enterStreaming("CT2 init ack")
    }

    /** Manual CT2 self-test. Not part of the automatic connect sequence. */
    override fun requestSelfTest(): Boolean {
        if (!isCt2()) return false
        if (phase != Phase.STREAMING && phase != Phase.HANDSHAKING) return false
        return writeFrame(AnytimeFrames.Builders.ct2Check(), "ct2-check")
    }

    override fun supportsSelfTest(): Boolean = AnytimeConstants.supportsSelfTest(familyEntry.family)

    private fun handleSelfTestResult(data: ByteArray) {
        val result = AnytimeFrames.parseCt2CheckResponse(data)
        if (result == null) {
            Log.w(TAG, "CT2 self-test bad response: ${data.joinToHex()}")
            return
        }
        lastIwNa = result.iwNa
        lastIbNa = result.ibNa
        lastTemperatureC = result.temperatureC
        setCt2BatteryPercent(result.powerByte)
        Log.i(
            TAG,
            "CT2 self-test: iw=${result.iwNa} ib=${result.ibNa} T=${result.temperatureC} " +
                    "power=${result.powerByte} passed=${result.passed}",
        )
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (mBluetoothGatt !== gatt) {
            Log.d(TAG, "Ignoring stale characteristic-write callback status=$status")
            return
        }
        Log.d(TAG, "onCharacteristicWrite ${characteristic.uuid} status=$status")
        val completed = synchronized(pendingGattWrites) {
            writeInFlight = false
            activeGattWrite.also { activeGattWrite = null }
        }
        if (status == BluetoothGatt.GATT_SUCCESS) {
            runCatching { completed?.onWritten?.invoke() }
                .onFailure { Log.stack(TAG, "onWritten(${completed?.tag})", it) }
        } else if (completed != null) {
            handleDroppedGattWrite(
                pending = completed,
                reason = "write failed status=$status",
                recoverControlWrite = phase == Phase.HANDSHAKING,
            )
            if (phase == Phase.IDLE || stop) return
        }
        handler.post(drainGattWriteQueueRunnable)
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        if (mBluetoothGatt !== gatt) return
        val data = characteristic.value ?: return
        handleCharacteristicChanged(characteristic, data)
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        if (mBluetoothGatt !== gatt) return
        handleCharacteristicChanged(characteristic, value)
    }

    private fun handleCharacteristicChanged(
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
    ) {
        if (stop) return
        if (characteristic.uuid != charNotify?.uuid) return
        if (data.isEmpty()) return
        val opcode = data[0]
        Log.d(TAG, "RX op=0x%02X bytes=%s".format(opcode.toInt() and 0xFF, data.joinToHex()))
        releaseProtocolResponseSlot(opcode)
        try {
            dispatch(opcode, data)
        } catch (t: Throwable) {
            Log.stack(TAG, "dispatch op=0x%02X".format(opcode.toInt() and 0xFF), t)
        }
        handler.post(drainGattWriteQueueRunnable)
    }

    private fun dispatch(opcode: Byte, data: ByteArray) {
        if (isCt5() && dispatchCt5(opcode, data)) return
        // The CT-14 (CT2 family) has its own opcode namespace. Route it separately so its
        // frames can never fall through to the generic CT3/CT2.5 handlers: 0x08 and 0x09
        // mean different things in the two namespaces, and 0x58 is CT2 unbind vs CT5 generic.
        if (isCt2()) {
            if (!dispatchCt14(opcode, data)) {
                Log.d(TAG, "Unhandled CT-14 opcode 0x%02X len=%d".format(opcode.toInt() and 0xFF, data.size))
            }
            return
        }
        when (opcode) {
            AnytimeConstants.RX_VERSION -> Log.d(TAG, "RX 0x01 version: ${data.joinToHex()}")
            AnytimeConstants.RX_SET_DATE_ACK_A,
            AnytimeConstants.RX_SET_DATE_ACK_B -> {
                Log.d(TAG, "RX setDate ack")
                if (phase == Phase.HANDSHAKING) {
                    writeFrame(initFrame(), "init")
                } else {
                    Log.d(TAG, "Ignoring setDate ack while phase=$phase")
                }
            }
            AnytimeConstants.RX_CHECK -> handleCheckResponse(data)
            AnytimeConstants.RX_INIT -> handleInitResponse()
            AnytimeConstants.RX_PUSH_GLUCOSE -> handleGlucoseFrame(data, push = true)
            AnytimeConstants.RX_PULL_GLUCOSE -> handleGlucoseFrame(data, push = false)
            AnytimeConstants.RX_SERIES -> handleGlucoseFrame(data, push = false)
            AnytimeConstants.RX_LEGACY_RAW_DUMP -> {
                if (usesWideRawRecords()) {
                    handleGlucoseFrame(data, push = false)
                } else {
                    Log.d(TAG, "Ignoring legacy raw dump for family=${familyEntry.family}")
                }
            }
            AnytimeConstants.RX_INPUT_BG_ACK -> handleInputBgAck(data)
            AnytimeConstants.RX_UNBIND_ACK -> handleUnbindAck(data)
            AnytimeConstants.RX_INPUT_KR_ACK -> handleInputKrAck()
            AnytimeConstants.RX_COMPUTED_GLUCOSE -> handleComputedGlucose(data)
            AnytimeConstants.RX_LOW_POWER_ACK -> Log.d(TAG, "low-power ack")
            AnytimeConstants.RX_RESET -> handleResetResponse(data)
            AnytimeConstants.RX_MODIFY_VOLTAGE -> handleVoltageAck(data)
            AnytimeConstants.RX_TRANSMITTER_FORMAL -> handleFormalVersion(data)
            else -> Log.d(TAG, "Unhandled opcode 0x%02X len=%d".format(opcode.toInt() and 0xFF, data.size))
        }
    }

    /** CT-14 (CT2 family) response dispatch; false when the opcode is not ours. */
    private fun dispatchCt14(opcode: Byte, data: ByteArray): Boolean {
        if (!AnytimeConstants.isCt14Opcode(opcode)) return false
        when (opcode) {
            AnytimeConstants.RX_CT2_HANDSHAKE_ACK -> handleHandshakeAck(data)
            AnytimeConstants.RX_CT2_SET_DATE_ACK -> handleCt2SetDateAck(data)
            AnytimeConstants.RX_CT2_INIT_ACK -> handleCt2InitAck(data)
            AnytimeConstants.RX_CT2_PUSH_GLUCOSE -> handleCt2GlucoseFrame(data, historical = false)
            AnytimeConstants.RX_CT2_PULL_RESPONSE -> handleCt2GlucoseFrame(data, historical = true)
            AnytimeConstants.RX_CT2_CHECK -> handleSelfTestResult(data)
            AnytimeConstants.RX_UNBIND_ACK_GENERIC -> handleUnbindAck(data)
            else -> Unit
        }
        return true
    }

    private fun dispatchCt5(opcode: Byte, data: ByteArray): Boolean {
        if (opcode == AnytimeConstants.RX_CT5_PUSH_GLUCOSE || opcode == AnytimeConstants.RX_CT5_SERIES) {
            ct5LastDataRxAtMs = System.currentTimeMillis()
        }
        when (opcode) {
            AnytimeConstants.RX_SET_DATE_ACK_A,
            AnytimeConstants.RX_SET_DATE_ACK_B -> handleCt5DateResponse(data)
            AnytimeConstants.RX_CHECK -> handleCt5CheckResponse(data)
            AnytimeConstants.TX_CT5_SET_ID -> handleCt5SetIdResponse(data)
            AnytimeConstants.RX_CT5_CHECK_ID -> handleCt5CheckIdResponse(data)
            AnytimeConstants.RX_CT5_PUSH_GLUCOSE -> handleCt5CurrentGlucose(data)
            AnytimeConstants.RX_CT5_SERIES -> handleCt5Series(data)
            AnytimeConstants.RX_CT5_SET_PARAMETERS -> handleCt5SetParametersResponse(data)
            AnytimeConstants.RX_CT5_QUERY_SSN -> handleCt5QuerySsnResponse(data)
            AnytimeConstants.RX_INIT -> handleInitResponse()
            AnytimeConstants.RX_LOW_POWER_ACK -> Log.d(TAG, "CT5 low-power ack")
            AnytimeConstants.RX_INPUT_BG_ACK -> handleInputBgAck(data)
            AnytimeConstants.RX_UNBIND_ACK -> handleUnbindAck(data)
            AnytimeConstants.RX_RESET -> handleCt5BindStateResponse(data)
            AnytimeConstants.RX_UNBIND_ACK_GENERIC -> handleCt5GenericUnbindAck(data)
            else -> return false
        }
        return true
    }

    // ---- Handshake handlers ----

    private fun handleFormalVersion(data: ByteArray) {
        val version = AnytimeFrames.parseFormalVersion(data)
        if (version.isNotEmpty()) {
            transmitterVersion = version
            Log.i(TAG, "Transmitter version: $version")
            persistAlgorithmState()
        }
        // Voltage switch: vendor firmware branches V13xx/V14xx need the QR-derived voltage mode.
        val needsVoltageSwitch = Regex("""V1[34]\d{2}""", RegexOption.IGNORE_CASE).containsMatchIn(version)
        if (isCt4VoltageOne()) {
            Log.i(TAG, "CT4 voltage mode 1 — skipping modifyVoltage after formal version")
            writeFrame(checkFrame(), "check(ct4-voltage1-post-formal)")
            return
        }
        if (needsVoltageSwitch && qr != null) {
            voltageFlag = qr?.voltageFlag ?: voltageFlag
            writeFrame(AnytimeFrames.Builders.modifyVoltage(voltageFlag), "modifyVoltage($voltageFlag)")
        } else {
            writeFrame(checkFrame(), "check")
        }
    }

    private fun isCt4VoltageOne(): Boolean =
        familyEntry.family == AnytimeConstants.Family.CT4 && ((qr?.voltageFlag ?: voltageFlag) == 1)

    private fun handleVoltageAck(data: ByteArray) {
        val echoed = if (data.size >= 2) data[1].toInt() and 0xFF else -1
        Log.i(TAG, "Voltage switch ack: $echoed")
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Ignoring voltage ack while phase=$phase")
            return
        }
        writeFrame(checkFrame(), "check(post-voltage)")
    }

    private fun handleCheckResponse(data: ByteArray) {
        val status = AnytimeFrames.parseCheckResponse(data, profile.lowBatteryVolts)
        lastBatteryVolts = status.batteryVolts
        saveCachedBatteryVolts(Applic.app, SerialNumber, lastBatteryVolts)
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Check telemetry updated while phase=$phase (battery=${status.batteryVolts}V iw=${status.workingElectrodeCurrentNa}nA)")
            armTelemetryCheck(TELEMETRY_CHECK_INTERVAL_MS)
            UiRefreshBus.requestStatusRefresh()
            return
        }
        if (status.failure != null) {
            Log.w(TAG, "Check warning: ${status.failure} (battery=${status.batteryVolts}V iw=${status.workingElectrodeCurrentNa}nA)")
        }
        if (!status.isHealthy) {
            Log.w(TAG, "Check failed: ${status.failure} (battery=${status.batteryVolts}V iw=${status.workingElectrodeCurrentNa}nA)")
            return
        }
        Log.i(TAG, "Check OK (battery=${status.batteryVolts}V iw=${status.workingElectrodeCurrentNa}nA age=${status.sensorAgeReadings})")
        // Do not derive Started from the check-frame age field. On CT4 it jumps
        // wildly between reconnects/delete-readd attempts; the monotonic glucose
        // id plus the 3-minute cadence is the stable timeline source.
        // Some CT4 transmitters do not reliably ACK setDate. Send it as a
        // best-effort clock update, then continue the documented handshake with
        // init without arming an init timeout; otherwise we disconnect just
        // before the next raw 0x07 push arrives.
        writeFrame(setDateFrame(), "setDate", expectResponse = false)
        handler.postDelayed({
            if (!stop && phase == Phase.HANDSHAKING && !lastProtocolFrameTag.startsWith("init")) {
                writeFrame(initFrame(), "init(after-setDate-best-effort)", expectResponse = false)
                handler.postDelayed({
                    if (!stop && phase == Phase.HANDSHAKING) {
                        if (hasUsableHistoryTimeline() || lastGlucoseId >= 0) {
                            enterStreaming("Init sent without ACK")
                        } else {
                            Log.i(TAG, "Init ACK missing and no cached timeline; waiting for first live 0x07")
                        }
                    }
                }, INIT_NO_ACK_STREAMING_GRACE_MS)
            }
        }, 250L)
    }

    private fun handleInitResponse() {
        enterStreaming("Init OK")
    }

    private fun enterStreaming(reason: String) {
        if (phase == Phase.STREAMING) return
        Log.i(TAG, "$reason — entering streaming")
        bound = true
        phase = Phase.STREAMING
        streamingSinceMs = System.currentTimeMillis()
        clearProtocolFrameTimeout()
        handler.removeCallbacks(ct5HandshakeStallRunnable)
        handler.removeCallbacks(ct5UnprovenCipherRunnable)
        if (isCt5() && lastGlucoseId < 0) {
            handler.postDelayed(ct5UnprovenCipherRunnable, ct5UnprovenCipherTimeoutMs())
        }
        // Do not invent a start time here. CT4 start/history timestamps must be
        // anchored from a real live glucose id; otherwise fresh installs display
        // a fake Started time and all pulled history is shifted.
        if (sensorStartAtMs > 0L) {
            ensureNativeSensorShell()
        } else {
            Log.d(TAG, "Entering streaming without anchored start; native shell will be created after first live 0x07")
        }
        persistAlgorithmState()
        if (pendingKrPush) {
            pendingKrPush = false
            qr?.takeIf { it.isFactoryCalibration }?.let {
                if (isCt5() && ct5CipherKey !in 0..255) {
                    pendingKrPush = true
                    Log.w(TAG, "CT5 deferred K/R still waiting for cipher key")
                } else {
                    writeFrame(inputKrFrame(it.k, it.r), if (isCt5()) "ct5-setParameters(deferred)" else "inputKR(deferred)")
                }
            }
        }
        writeFrame(lowPowerFrame(), "lowPower", expectResponse = false)
        armPullFallback()
        armNoDataWatchdog()
        armTelemetryCheck(TELEMETRY_CHECK_INTERVAL_MS)
        // Restored sessions resume any durable repair cursor. Fresh CT5 sessions
        // start their bounded recent import after the first real live anchor.
        if (isCt5()) {
            handler.postDelayed({
                if (!stop && phase == Phase.STREAMING && !historyBackfillActive) {
                    if (!maybeResumePendingCt5Gap()) {
                        maybeStartCt5ReconnectCatchup()
                    }
                }
            }, 750L)
        } else if (maybeResumeInterruptedBackfill()) {
            // resumed the exact interrupted range
        } else if (hasUsableHistoryTimeline()) {
            handler.postDelayed({ startHistoryBackfill("post-init", fromId = postInitBackfillStartId()) }, 750L)
        } else {
            Log.i(TAG, "Fresh Anytime session has no live timeline yet; waiting for first 0x07 before history backfill")
        }
        UiRefreshBus.requestStatusRefresh()
    }

    private fun handleResetResponse(data: ByteArray) {
        val parsed = AnytimeFrames.parseResetResponse(data)
        if (parsed == null) {
            Log.w(TAG, "Bad reset response")
            scheduleReconnect("reset response malformed", ACTIVE_SESSION_RECONNECT_DELAY_MS)
            return
        }
        Log.i(TAG, "Reset response: bound=${parsed.isBound}")
        bound = parsed.isBound
        persistAlgorithmState()
        if (parsed.isBound) {
            // Sensor confirms session is alive — proceed to streaming and pull
            // any history we missed while disconnected.

            phase = Phase.STREAMING
            // Do not send check(post-reset-telemetry) here. It races with lowPower/history
            // on the single Android GATT write slot and caused an endless loop:
            // TX check(post-reset-telemetry) -> writeCharacteristic(lowPower)=false -> reconnect.
            // Battery telemetry is refreshed from normal check frames and restored from cache;
            // preserving the data path is more important than probing voltage on every reconnect.
            writeFrame(lowPowerFrame(), "lowPower(post-reset)", expectResponse = false)
            armPullFallback()
            armNoDataWatchdog()
            requestTelemetryAfterReconnectLivePushes()
            if (!maybeResumeInterruptedBackfill()) {
                handler.postDelayed({ startHistoryBackfill("post-reset(reconnect)", fromId = reconnectBackfillStartId()) }, 500L)
            }
            UiRefreshBus.requestStatusRefresh()
        } else {
            // Sensor lost binding — fall through to fresh handshake.
            writeFrame(checkFrame(), "check(post-reset)")
        }
    }

    private fun handleInputBgAck(data: ByteArray) {
        Log.i(TAG, "Fingerstick BG accepted: ${data.joinToHex()}")
        if (pendingFingerstickMgdl > 0 && pendingFingerstickTargetGlucoseId > 0) {
            lastReferenceBgMgdlTimes10 = pendingFingerstickMgdl * 10
            lastReferenceBgGlucoseId = pendingFingerstickTargetGlucoseId
            lastReferenceAppliedGlucoseId = 0
            upsertReferenceCalibrationRecord(
                AnytimeReferenceCalibrationRecord(
                    targetGlucoseId = lastReferenceBgGlucoseId,
                    referenceMgdlTimes10 = lastReferenceBgMgdlTimes10,
                    acceptedAtMs = System.currentTimeMillis(),
                )
            )
            Log.i(TAG, "Fingerstick BG ${pendingFingerstickMgdl}mg/dL will calibrate glucose id=$lastReferenceBgGlucoseId")
            setCalibrationStatus(
                resId = R.string.anytime_calibration_accepted_status,
                fallback = "Calibration accepted; applies from reading #$lastReferenceBgGlucoseId",
                lastReferenceBgGlucoseId,
                clearAfterGlucoseId = lastReferenceBgGlucoseId + 1,
            )
        }
        pendingFingerstickMgdl = -1
        pendingFingerstickTargetGlucoseId = -1
        persistAlgorithmState()
        UiRefreshBus.requestStatusRefresh()
    }

    private fun setCalibrationStatus(
        resId: Int,
        fallback: String,
        vararg args: Any,
        clearAfterGlucoseId: Int = 0,
    ) {
        val localized = Applic.app?.let { context ->
            runCatching { context.getString(resId, *args) }.getOrNull()
        }
        calibrationStatusText = localized ?: fallback
        calibrationStatusAtMs = System.currentTimeMillis()
        calibrationStatusClearAfterGlucoseId = clearAfterGlucoseId
        UiRefreshBus.requestStatusRefresh()
    }

    private fun clearCalibrationStatus() {
        calibrationStatusText = ""
        calibrationStatusAtMs = 0L
        calibrationStatusClearAfterGlucoseId = 0
        UiRefreshBus.requestStatusRefresh()
    }

    private fun visibleCalibrationStatus(): String {
        val status = calibrationStatusText
        if (status.isBlank()) return ""
        val clearAfter = calibrationStatusClearAfterGlucoseId
        if (clearAfter > 0 && lastGlucoseId >= clearAfter) {
            clearCalibrationStatus()
            return ""
        }
        val ageMs = System.currentTimeMillis() - calibrationStatusAtMs
        return if (ageMs <= CALIBRATION_STATUS_TTL_MS) status else ""
    }

    private fun maybeMarkReferenceConsumed(result: AnytimeAlgorithm.Result, sampleMs: Long) {
        val targetId = lastReferenceBgGlucoseId
        if (targetId <= 0 || result.glucoseId < targetId || lastReferenceAppliedGlucoseId >= targetId) return
        lastReferenceAppliedGlucoseId = targetId
        markReferenceCalibrationApplied(
            targetId = targetId,
            sampleMs = sampleMs,
            outputMgdlTimes10 = result.mgdlTimes10,
        )
        val enteredMgdl = lastReferenceBgMgdlTimes10 / 10f
        Log.i(
            TAG,
            "Fingerstick BG reference ${"%.1f".format(enteredMgdl)}mg/dL consumed at " +
                    "glucose id=$targetId by ${result.source}; algorithm output=${"%.1f".format(result.mgdl)}mg/dL"
        )
//        setCalibrationStatus(
//            resId = R.string.anytime_calibration_used_status,
//            fallback = "Calibration used at reading #$targetId: ${"%.0f".format(result.mgdl)} mg/dL",
//            targetId,
//            result.mgdl,
//        )
        persistAlgorithmState()
    }

    private fun handleUnbindAck(data: ByteArray) {
        if (isCt5() && ct5EndCycleRestartPending) {
            val valid = data.size >= 2 &&
                    data[0] == AnytimeConstants.RX_UNBIND_ACK &&
                    AnytimeFrames.verifySum(data)
            if (!valid) {
                Log.w(TAG, "Ignoring invalid CT5 end-cycle response: ${data.joinToHex()}")
                return
            }
            if (!ct5EndCycleAccepted) {
                ct5EndCycleAccepted = true
                clearRuntimeStateForCt5EndCycle()
            }
            Log.i(TAG, "CT5 end-cycle accepted by sensor; local bind/session material cleared")
            handler.postDelayed(ct5EndCycleDisconnectRunnable, CT5_END_CYCLE_DISCONNECT_DELAY_MS)
            return
        }
        Log.i(TAG, "Unbind ack received — closing GATT")
        bound = false
        persistAlgorithmState()
        runCatching { mBluetoothGatt?.disconnect() }
    }

    /**
     * Answer to the family-less `{0x58, …}` unbind. It arrives on the opcode we
     * asked with, which would otherwise clear the response slot and leave the
     * end cycle waiting on a timeout that never fires. Unlike the CT5 ACK this
     * frame has no documented meaning for this firmware, so it is treated as a
     * prompt to re-read the bind flag rather than as acceptance.
     */
    private fun handleCt5GenericUnbindAck(data: ByteArray) {
        if (!ct5EndCycleRestartPending) {
            Log.d(TAG, "Ignoring unsolicited 0x58 response: ${data.joinToHex()}")
            return
        }
        Log.i(TAG, "CT5 answered the generic unbind (${data.joinToHex()}); confirming against its bind flag")
        sendCt5EndCycleBindProbe()
    }

    /**
     * CT5 0x11 answer. Only the end-cycle probe asks for one, so an unsolicited
     * frame is logged and otherwise left alone — the CT3-style reset flow does
     * not apply to CT5 and must not be triggered from here.
     */
    private fun handleCt5BindStateResponse(data: ByteArray) {
        val state = AnytimeFrames.parseCt5BindState(data)
        if (!ct5EndCycleBindProbePending) {
            Log.i(TAG, "CT5 bind state (unsolicited): ${state?.isBound ?: "unparsed"}")
            return
        }
        ct5EndCycleBindProbePending = false
        if (state == null) {
            Log.w(TAG, "CT5 bind-state answer malformed: ${data.joinToHex()}")
            failCt5EndCycle("bind-state answer malformed after unacknowledged unbind")
            return
        }
        if (state.isBound) {
            val refused = ct5EndCycleVariants().getOrNull(ct5EndCycleVariantIndex)?.first ?: "unbind"
            ct5EndCycleVariantIndex++
            when {
                // Second pass. Only the authenticated frame carries the id, so
                // re-running the others would cost two more timeouts and tell us
                // nothing we did not already learn on the first pass.
                ct5EndCycleReRegisterDone -> failCt5EndCycle(
                    "transmitter still reports the session as bound after $refused, " +
                            "even with the temporary id freshly re-registered"
                )

                ct5EndCycleVariantIndex in ct5EndCycleVariants().indices -> {
                    Log.w(
                        TAG,
                        "CT5 transmitter still bound after $refused; trying the next known unbind frame"
                    )
                    sendCt5EndCycleUnbind()
                }

                else -> sendCt5EndCycleReRegister(refused)
            }
            return
        }
        // The unbind landed; the transmitter simply did not answer it. Treat this
        // exactly as an ACK, so the session material is cleared once and the same
        // disconnect/restart sequence runs.
        val reason = if (state.unbindReason >= 0) " reason=${state.unbindReason}" else ""
        Log.i(TAG, "CT5 transmitter reports itself unbound$reason — treating the end cycle as accepted")
        if (!ct5EndCycleAccepted) {
            ct5EndCycleAccepted = true
            clearRuntimeStateForCt5EndCycle()
        }
        handler.postDelayed(ct5EndCycleDisconnectRunnable, CT5_END_CYCLE_DISCONNECT_DELAY_MS)
    }

    private fun handleInputKrAck() {
        Log.i(TAG, "K/R upload ack")
    }

    private fun handleCt5DateResponse(data: ByteArray) {
        if (!AnytimeFrames.verifySum(data)) {
            Log.w(TAG, "Bad CT5 date response: ${data.joinToHex()}")
            return
        }
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Ignoring CT5 date response while phase=$phase")
            return
        }
        if (ct5ReconnectDateAfterIdentity && bound && ct5CipherKey in 0..255) {
            ct5ReconnectDateAfterIdentity = false
            enterStreaming("CT5 reconnect date OK")
        } else {
            ct5ReconnectDateAfterIdentity = false
            writeFrame(checkFrame(), "ct5-check")
        }
    }

    private fun handleCt5CheckResponse(data: ByteArray) {
        if (phase != Phase.HANDSHAKING) {
            Log.d(TAG, "Ignoring CT5 check response while phase=$phase")
            return
        }
        if (data.size != 20 || !AnytimeFrames.verifySum(data)) {
            Log.w(TAG, "Bad CT5 check response: ${data.joinToHex()}")
            return
        }
        ct5TempId = generateCt5TempId()
        val randomA = generateCt5RandomBytes()
        val randomB = generateCt5RandomBytes()
        ct5RandomA = randomA
        ct5RandomB = randomB
        persistAlgorithmState()
        Log.i(TAG, "CT5 check OK — sending setID")
        writeFrame(AnytimeFrames.Builders.ct5SetId(randomA, randomB), "ct5-setID")
    }

    private fun handleCt5SetIdResponse(data: ByteArray) {
        val randomA = ct5RandomA
        if (randomA == null || randomA.size != 4) {
            Log.w(TAG, "CT5 setID response without randomA")
            return
        }
        val key = AnytimeFrames.ct5SessionKeyFromSetIdResponse(data, randomA)
        if (key !in 0..255) {
            Log.w(TAG, "CT5 setID failed: ${data.joinToHex()}")
            return
        }
        ct5CipherKey = key
        persistAlgorithmState()
        Log.i(TAG, "CT5 session cipher established")
        writeFrame(AnytimeFrames.Builders.ct5QuerySsn(), "ct5-querySSN")
    }

    private fun handleCt5CheckIdResponse(data: ByteArray) {
        val ok = data.size >= 6 &&
                data[0] == AnytimeConstants.RX_CT5_CHECK_ID &&
                AnytimeFrames.verifySum(data) &&
                (data[5].toInt() and 0xFF) == 1
        if (ct5EndCycleRestartPending) {
            if (ok) {
                Log.i(TAG, "CT5 identity check OK for end-cycle; sending authenticated unbind")
                sendCt5EndCycleUnbind()
            } else {
                failCt5EndCycle("identity check rejected")
            }
            return
        }
        if (ok) {
            Log.i(TAG, "CT5 identity check OK")
            ct5ReconnectDateAfterIdentity = true
            writeFrame(setDateFrame(), "ct5-getDate(reconnect)")
        } else {
            ct5ReconnectDateAfterIdentity = false
            if (ct5CipherKey in 0..255) {
                Log.w(TAG, "CT5 identity check failed; keeping cached cipher and waiting for encrypted live stream")
                bound = true
                persistAlgorithmState()
                enterStreaming("CT5 cached cipher after identity failure")
            } else {
                Log.w(TAG, "CT5 identity check failed without cached cipher; restarting fresh handshake")
                bound = false
                ct5RandomB = null
                persistAlgorithmState()
                writeFrame(setDateFrame(), "ct5-getDate(fresh-after-checkID)")
            }
        }
    }

    private fun handleCt5QuerySsnResponse(data: ByteArray) {
        val key = ct5CipherKey
        if (key !in 0..255) {
            Log.w(TAG, "CT5 querySSN response before cipher key")
            return
        }
        val decoded = AnytimeFrames.parseCt5QuerySsnResponse(data, key).orEmpty()
        val candidates = buildList {
            if (decoded.isNotBlank()) add(decoded)
            val alnum = decoded.filter { it.isLetterOrDigit() }
            if (alnum.isNotBlank() && alnum != decoded) add(alnum)
            if (data.size > 2) {
                val noSum = AnytimeFrames.ct5Encode(data.copyOfRange(1, data.size - 1), key)
                    .toString(Charsets.US_ASCII)
                    .trim { it <= ' ' || it.code > 0x7E }
                if (noSum.isNotBlank()) add(noSum)
                val noSumAlnum = noSum.filter { it.isLetterOrDigit() }
                if (noSumAlnum.isNotBlank() && noSumAlnum != noSum) add(noSumAlnum)
            }
        }.distinct()
        val parsed = candidates.firstNotNullOfOrNull { candidate ->
            AnytimeAlgorithm.decodeQr(candidate)
        }
        if (parsed != null) {
            qr = parsed
            voltageFlag = parsed.voltageFlag
            Log.i(TAG, "CT5 QR/KR decoded from transmitter: K=${parsed.k} R=${parsed.r} life=${parsed.lifeTime}d")
            persistAlgorithmState()
        } else {
            Log.w(TAG, "CT5 querySSN did not decode with local QR parser; raw='$decoded'")
        }
        // During an end cycle this answer exists only to supply K/R for the
        // re-registration; the ordinary path from here would set parameters and
        // then start a measurement.
        val calibration = parsed ?: ct5SetupCalibration()
        if (ct5EndCycleSsnInFlight) {
            Log.i(TAG, "CT5 end-cycle SSN answered (decoded=${parsed != null})")
            sendCt5EndCycleReRegister("ct5-endCycle-querySSN")
            return
        }
        if (ct5TempId.isBlank()) ct5TempId = generateCt5TempId()
        writeFrame(
            AnytimeFrames.Builders.ct5SetParameters(calibration.k, calibration.r, key, ct5TempId),
            "ct5-setParameters",
        )
    }

    /**
     * K/R for setParameters when the SSN did not decode (see
     * [AnytimeQr.ct5SetupCalibration]). Never a stall: without setParameters the
     * bind never finishes. Switching to the default is logged and shown on the card.
     */
    private fun ct5SetupCalibration(): AnytimeQrCalibration {
        val fallback = AnytimeQr.ct5SetupCalibration(qr, voltageFlag)
        if (fallback === qr) return fallback
        qr = fallback
        persistAlgorithmState()
        Log.w(TAG, "CT5 SSN gave no K/R; using default K=${fallback.k} R=${fallback.r} until a sensor code is scanned")
        // An end cycle only needs the K/R to re-register the id; the sensor is finishing.
        if (!ct5EndCycleSsnInFlight) setCalibrationStatus(
            resId = R.string.anytime_ct5_default_calibration_status,
            fallback = "Default calibration in use; scan the sensor code",
        )
        return fallback
    }

    private fun handleCt5SetParametersResponse(data: ByteArray) {
        if (data.size != 14 || !AnytimeFrames.verifySum(data)) {
            Log.w(TAG, "Bad CT5 setParameters response: ${data.joinToHex()}")
            if (ct5EndCycleReRegisterInFlight) {
                ct5EndCycleReRegisterInFlight = false
                failCt5EndCycle("temporary id re-registration was answered with a malformed frame")
            }
            return
        }
        // An end-cycle re-registration must not continue into the bind handshake:
        // `ct5-init` starts a measurement, which is the opposite of ending one.
        if (ct5EndCycleReRegisterInFlight) {
            ct5EndCycleReRegisterInFlight = false
            Log.i(TAG, "CT5 accepted the re-registered temporary id; retrying the unbind frames")
            ct5EndCycleVariantIndex = 0
            sendCt5EndCycleUnbind()
            return
        }
        // A mid-session K/R update (a scanned code, or the deferred push on entering
        // streaming) is answered with the same frame. `ct5-init` starts a measurement,
        // so it belongs to the bind handshake only; on a running sensor it would
        // restart the session and trip the id-rollback wipe.
        if (phase != Phase.HANDSHAKING) {
            Log.i(TAG, "CT5 K/R update accepted mid-session (phase=$phase); not re-initialising")
            return
        }
        Log.i(TAG, "CT5 K/R parameters accepted")
        writeFrame(initFrame(), "ct5-init")
    }

    // ---- Glucose pipeline ----

    private fun handleGlucoseFrame(data: ByteArray, push: Boolean) {
        if (phase == Phase.HANDSHAKING && push) {
            val records = AnytimeFrames.parseRawRecords(data, usesWideRawRecords())
            val firstLiveId = records.maxOfOrNull { it.glucoseId }
            if (firstLiveId != null) {
                val intervalMs = profile.readingIntervalMinutes * 60L * 1000L
                updateTimelineFromLiveGlucoseId(firstLiveId, System.currentTimeMillis(), intervalMs)
            }
            enterStreaming("Raw glucose during handshake")
        }
        handleRawGlucose(data, push)
    }

    private fun handleRawGlucose(data: ByteArray, push: Boolean) {
        val records = if (!push && isWideRawSeriesFrame(data)) {
            AnytimeFrames.parseWideRawSeriesRecords(data)
        } else {
            AnytimeFrames.parseRawRecords(data, usesWideRawRecords())
        }
        processRawRecords(records, push)
    }

    private fun handleCt2GlucoseFrame(data: ByteArray, historical: Boolean) {
        val push = !historical
        val frame = AnytimeFrames.parseCt2GlucoseRecord(data)
        if (frame == null) {
            Log.w(TAG, "CT2 glucose frame rejected (bad sum/size): ${data.joinToHex()}")
            processRawRecords(emptyList(), push)
            return
        }
        if (frame.isEndOfHistory) {
            // Transmitter's own end-of-history sentinel (id == 0xFFFF on a pull
            // response), not a malformed frame and not a real record. Inside a
            // bounded CT2 pull, advance past this id so one missing slot cannot
            // abort later ids before stopBeforeId; unbounded pulls still stop.
            Log.d(TAG, "CT2 backfill reached end-of-history sentinel")
            handleCt2EndOfHistory(push)
            return
        }
        if (push && phase == Phase.HANDSHAKING) {
            val intervalMs = profile.readingIntervalMinutes * 60L * 1000L
            updateTimelineFromLiveGlucoseId(frame.record.glucoseId, System.currentTimeMillis(), intervalMs)
            enterStreaming("CT2 raw glucose during handshake")
        }
        if (!historical) {
            frame.batteryPercent?.let { setCt2BatteryPercent(it) }
        }
        processRawRecords(listOf(frame.record), push)
    }

    private fun handleCt2EndOfHistory(push: Boolean) {
        when (
            ct2EndOfHistoryAction(
                isCt2 = isCt2(),
                push = push,
                backfillActive = historyBackfillActive,
                pullInFlight = historyPullInFlight,
                pullStartId = historyPullInFlightStartId,
                stopBeforeId = historyStopBeforeId,
                sentinelAnswerAmbiguous = ct2SentinelAdvancementAmbiguous,
            )
        ) {
            Ct2EndOfHistoryAction.ADVANCE -> {
                val sentinelId = historyPullInFlightStartId
                clearHistoryPullTimeout()
                historyPullInFlight = false
                historyPullInFlightStartId = -1
                historyPullInFlightCount = 0
                historyPullInFlightWasLegacySeries = false
                historyEmptyResponsesInARow = 0
                if (sentinelId > historyLastPulledId) historyLastPulledId = sentinelId
                ct2RunSentinelIds++
                ct2ConsecutiveSentinelIds++
                val isManual = historyBackfillReason.startsWith("user-requested")
                if (isManual) {
                    ct2ManualBackfillSentinelIds++
                    ct2ManualBackfillChecked++
                }
                if (isManual && ct2ConsecutiveSentinelIds >= CT2_MANUAL_MAX_CONSECUTIVE_SENTINELS) {
                    Log.i(
                        TAG,
                        "CT2 manual backfill stopped at id=$sentinelId after " +
                            "$ct2ConsecutiveSentinelIds consecutive end-of-history responses " +
                            "(recovered=$ct2ManualBackfillRecovered unavailable=$ct2ManualBackfillSentinelIds)",
                    )
                    ct2ManualBackfillNextStopBefore = -1
                    flushPendingHistoryRoomImports()
                    finishHistoryBackfill(rangeCompleted = false, hitSentinelCap = true)
                    return
                }
                Log.d(
                    TAG,
                    "CT2 id=$sentinelId returned end-of-history sentinel during " +
                        "$historyBackfillReason; continuing bounded range",
                )
                handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
                UiRefreshBus.requestStatusRefresh()
            }
            Ct2EndOfHistoryAction.PAUSE_AMBIGUOUS -> {
                val sentinelId = historyPullInFlightStartId
                ct2GapPausedForSession = true
                Log.w(
                    TAG,
                    "CT2 id=$sentinelId returned ambiguous end-of-history sentinel after earlier " +
                        "pull timeout on this connection; pausing $historyBackfillReason until next session",
                )
                stopHistoryBackfill(rememberForReconnect = true)
                UiRefreshBus.requestStatusRefresh()
            }
            Ct2EndOfHistoryAction.IGNORE_LATE -> {
                // Late sentinel arriving after a timeout already released the pull slot.
            }
            Ct2EndOfHistoryAction.FALL_THROUGH_EMPTY -> processRawRecords(emptyList(), push)
        }
    }

    private fun processRawRecords(records: List<AnytimeRawRecord>, push: Boolean) {
        val context = Applic.app
        val intervalMs = profile.readingIntervalMinutes * 60L * 1000L
        if (records.isEmpty()) {
            // Empty pull response — transmitter has nothing more to give.
            Log.d(TAG, "Empty raw frame (pull caught-up)")
            if (!push) {
                clearHistoryPullTimeout()
                historyPullInFlight = false
                historyPullInFlightStartId = -1
                historyPullInFlightCount = 0
                historyPullInFlightWasLegacySeries = false
            }
            if (historyBackfillActive) {
                historyEmptyResponsesInARow++
                if (historyEmptyResponsesInARow >= HISTORY_EMPTY_RESPONSES_TO_STOP) {
                    Log.i(TAG, "Backfill caught up at id=$lastGlucoseId after $historyEmptyResponsesInARow empty responses")
                    markHistoryCaughtUp((historyLastPulledId + 1).coerceAtLeast(0))
                    flushPendingHistoryRoomImports()
                    finishHistoryBackfill(rangeCompleted = false)
                } else {
                    handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
                }
            }
            return
        }
        historyEmptyResponsesInARow = 0
        var lateCt2PullRecord = false
        if (!push) {
            val matchesActivePull = records.size == 1 && isCt2PullRecordForActiveRequest(
                isCt2 = isCt2(),
                backfillActive = historyBackfillActive,
                pullInFlight = historyPullInFlight,
                pullStartId = historyPullInFlightStartId,
                recordId = records[0].glucoseId,
            )
            if (isCt2() && historyBackfillActive && !matchesActivePull) {
                lateCt2PullRecord = true
                Log.d(
                    TAG,
                    "Late CT2 pull response id=${records.firstOrNull()?.glucoseId} does not match " +
                        "active pull id=$historyPullInFlightStartId; importing without advancing backfill",
                )
            } else {
                clearHistoryPullTimeout()
                historyPullInFlight = false
                historyPullInFlightStartId = -1
                historyPullInFlightCount = 0
                historyPullInFlightWasLegacySeries = false
                ct2ConsecutiveSentinelIds = 0
                if (isCt2() && historyBackfillActive) {
                    if (historyBackfillReason.startsWith("ct2-gap")) {
                        ct2RunRecoveredCount += records.size
                    } else if (historyBackfillReason.startsWith("user-requested")) {
                        ct2ManualBackfillRecovered += records.size
                        ct2ManualBackfillChecked += records.size
                    }
                }
                records.maxOfOrNull { it.glucoseId }?.let { maxId ->
                    if (maxId > historyLastPulledId) historyLastPulledId = maxId
                }
            }
        }
        val now = System.currentTimeMillis()
        val anchorId = records.maxOfOrNull { it.glucoseId } ?: -1
        val anchorMs = if (push && anchorId >= 0) now else 0L
        if (push && anchorId >= 0) {
            clearStaleRuntimeStateBeforeLiveRecord(anchorId)
        }
        if (anchorId >= 0) {
            clearCaughtUpCooldownIfNewerData(anchorId)
        }
        if (push && anchorMs > 0L && anchorId >= 0) {
            noteSessionSensorData()
            maybeStartCt2GapRepair(anchorId)
            updateTimelineFromLiveGlucoseId(anchorId, anchorMs, intervalMs)
            maybeStartFreshPostLiveBackfill(anchorId)
        }
        for (rec in records) {
            synchronized(rawAlgorithmWindow) {
                rawAlgorithmWindow[rec.glucoseId] = rec
            }
            if (!push && shouldSkipBackfillLiveRace(rec.glucoseId)) {
                Log.i(
                    TAG,
                    "Skipping duplicate backfill id=${rec.glucoseId}; live push already " +
                            "processed during $historyBackfillReason"
                )
                synchronized(pendingNativeRecomputeIds) { pendingNativeRecomputeIds.remove(rec.glucoseId) }
                continue
            }
            packetsSinceInit++
            lastIwNa = rec.iwNa
            lastIbNa = rec.ibNa
            lastTemperatureC = rec.temperatureC
            val sampleMs = if (push && anchorMs > 0L && anchorId >= rec.glucoseId) {
                // Live pushes are wall-clock anchored. The transmitter glucose id is monotonic,
                // but CT4 cadence/profile metadata can be wrong early in a new session; anchoring
                // live packets to sensorStartAtMs makes fresh readings appear several minutes old
                // and trips the loss-of-sensor alarm.
                anchorMs - (anchorId - rec.glucoseId).toLong() * intervalMs
            } else if (glucoseTimelineStartAtMs > 0L) {
                glucoseTimelineStartAtMs + rec.glucoseId.toLong() * intervalMs
            } else if (sensorStartAtMs > 0L) {
                sensorStartAtMs + rec.glucoseId.toLong() * intervalMs
            } else {
                now - rec.indexInPacket * intervalMs
            }
            anchorSensorTimelineIfNeeded(rec.glucoseId, sampleMs, intervalMs)
            val result = AnytimeAlgorithm.compute(
                record = rec,
                qr = qr,
                family = familyEntry,
                sensorIdName = algorithmTransmitterName(context),
                sampleTimeMs = sampleMs,
                lastReferenceBgMgdlTimes10 = lastReferenceBgMgdlTimes10,
                lastReferenceBgGlucoseId = lastReferenceBgGlucoseId,
                sessionPacketsSinceInit = packetsSinceInit,
                recentRecordsProvider = { rawRecordsForAlgorithm(rec.glucoseId) },
                sensorStartTimeMs = glucoseTimelineStartAtMs.takeIf { it > 0L } ?: sensorStartAtMs,
                logNativeFallbackWarnings = push,
                persistentSensorId = SerialNumber.orEmpty(),
                advanceModelFallback = push,
            )
            val skipHistoryImport = shouldSkipStartupRoomImport(result, push = push, history = !push)
            val committed = commitReading(
                result = result,
                sampleMs = sampleMs,
                context = context,
                live = push,
                history = !push,
                skipHistoryImport = skipHistoryImport,
            )
            if (committed) {
                maybeMarkReferenceConsumed(result, sampleMs)
            }
            trackNativeRecomputeNeed(result)
            if (rec.glucoseId > lastGlucoseId) lastGlucoseId = rec.glucoseId
        }
        if (push) {
            maybeRunReconnectTelemetryAfterLivePush()
        }
        if (!push && !isFreshRecentBackfillReason() && !historyBackfillReason.startsWith("post-live-anchor(older-background)")) {
            recomputePendingNativeReadings(context, intervalMs)
        }
        flushPendingHistoryRoomImports()
        persistAlgorithmState()
        armNoDataWatchdog()
        armPullFallback()
        // Chain the backfill loop: if this was a non-empty pull response, keep
        // pulling until empty (i.e. caught up to live cadence).
        if (historyBackfillActive && !lateCt2PullRecord) {
            handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
        }
        UiRefreshBus.requestStatusRefresh()
    }

    private fun isWideRawSeriesFrame(data: ByteArray): Boolean =
        data.firstOrNull() == AnytimeConstants.RX_SERIES ||
                data.firstOrNull() == AnytimeConstants.RX_LEGACY_RAW_DUMP

    private fun shouldSkipStartupRoomImport(
        result: AnytimeAlgorithm.Result,
        push: Boolean,
        history: Boolean,
    ): Boolean {
        if (!nativeAlgorithmExpected()) return false
        if (result.source == AnytimeAlgorithm.Source.NATIVE && result.errorCode == 0) return false

        // During the fresh recent-tail pass LINEAR points are only a temporary
        // fallback before full-prefix native can recompute them. Importing them
        // created a visible startup bump/curve on the dashboard.
        if (history && isFreshRecentBackfillReason()) return true

        // The very first live point on a clean start can also be LINEAR because
        // the full raw prefix is not loaded yet. Keep it for hero/notification,
        // but do not anchor it into Room; the older-prefix pass will import the
        // native current point once ids 0..current are contiguous.
        if (push && freshPostLiveBackfillStarted && !hasContiguousRawHistoryThrough(result.glucoseId)) return true

        return false
    }

    private fun trackNativeRecomputeNeed(result: AnytimeAlgorithm.Result) {
        if (!nativeAlgorithmExpected()) return

        val id = result.glucoseId
        val hasFullPrefix = hasContiguousRawHistoryThrough(id)
        synchronized(pendingNativeRecomputeIds) {
            if (id < NATIVE_HISTORY_WARMUP_RECORDS) {
                pendingNativeRecomputeIds.remove(id)
                return@synchronized
            }

            if (result.source == AnytimeAlgorithm.Source.NATIVE && result.errorCode == 0) {
                if (hasFullPrefix) {
                    pendingNativeRecomputeIds.remove(id)
                } else {
                    // Rolling-native is useful for the live/current value, but it is
                    // provisional for history until ids 0..id are contiguous.
                    pendingNativeRecomputeIds.add(id)
                }
                return@synchronized
            }

            pendingNativeRecomputeIds.add(id)
        }
    }

    // The vendor algorithm is gone (pure-Kotlin paths only), so there is never a
    // vendor result to wait for and nothing to recompute with a full prefix.
    private fun nativeAlgorithmExpected(): Boolean = false

    private fun recomputePendingNativeReadings(context: Context?, intervalMs: Long) {
        if (!nativeAlgorithmExpected() || intervalMs <= 0L) return
        val ids = synchronized(pendingNativeRecomputeIds) { pendingNativeRecomputeIds.toList() }
        if (ids.isEmpty()) return
        for (id in ids) {
            if (!hasContiguousRawHistoryThrough(id)) continue
            val rec = synchronized(rawAlgorithmWindow) { rawAlgorithmWindow[id] } ?: continue
            val sampleMs = if (glucoseTimelineStartAtMs > 0L) {
                glucoseTimelineStartAtMs + id.toLong() * intervalMs
            } else if (sensorStartAtMs > 0L) {
                sensorStartAtMs + id.toLong() * intervalMs
            } else {
                continue
            }
            val result = AnytimeAlgorithm.compute(
                record = rec,
                qr = qr,
                family = familyEntry,
                sensorIdName = algorithmTransmitterName(context),
                sampleTimeMs = sampleMs,
                lastReferenceBgMgdlTimes10 = lastReferenceBgMgdlTimes10,
                lastReferenceBgGlucoseId = lastReferenceBgGlucoseId,
                sessionPacketsSinceInit = packetsSinceInit,
                recentRecordsProvider = { rawRecordsForAlgorithm(rec.glucoseId) },
                sensorStartTimeMs = glucoseTimelineStartAtMs.takeIf { it > 0L } ?: sensorStartAtMs,
                logNativeFallbackWarnings = false,
            )
            if (result.source != AnytimeAlgorithm.Source.NATIVE || result.errorCode != 0) {
                // Future records do not change the input prefix used for this id;
                // retrying it on every new backfill point only creates quadratic
                // legacy-native warning spam.
                synchronized(pendingNativeRecomputeIds) { pendingNativeRecomputeIds.remove(id) }
                continue
            }
            Log.i(TAG, "Replacing provisional Anytime point id=$id with full-prefix native algorithm output")
            // Full-prefix recompute is also a Room/history replacement only.
            // Never emit recomputed backfill as a live/current point: the reading
            // row is backed by the native current stream and will show duplicates.
            commitReading(result, sampleMs, context, live = false, history = true)
            synchronized(pendingNativeRecomputeIds) { pendingNativeRecomputeIds.remove(id) }
        }
        flushPendingHistoryRoomImports()
    }

    private fun handleComputedGlucose(data: ByteArray) {
        val rec = AnytimeFrames.parseComputedRecord(data) ?: run {
            Log.w(TAG, "Bad computed-glucose frame: ${data.joinToHex()}")
            return
        }
        val intervalMs = profile.readingIntervalMinutes * 60L * 1000L
        anchorSensorTimelineIfNeeded(rec.glucoseId, System.currentTimeMillis(), intervalMs)
        val sampleMs = if (glucoseTimelineStartAtMs > 0L) {
            glucoseTimelineStartAtMs + rec.glucoseId.toLong() * intervalMs
        } else if (sensorStartAtMs > 0L) {
            sensorStartAtMs + rec.glucoseId.toLong() * intervalMs
        } else {
            System.currentTimeMillis()
        }
        val result = AnytimeAlgorithm.fromComputedRecord(rec, qr, familyEntry)
        commitReading(result, sampleMs, Applic.app, live = true, history = false)
        if (rec.glucoseId > lastGlucoseId) lastGlucoseId = rec.glucoseId
        persistAlgorithmState()
        armNoDataWatchdog()
        armPullFallback()
        UiRefreshBus.requestStatusRefresh()
    }

    private fun handleCt5CurrentGlucose(data: ByteArray) {
        writeFrame(AnytimeFrames.Builders.ct5PushAck(), "ct5-pushAck", expectResponse = false)
        val key = ct5CipherKey
        val record = if (key in 0..255) {
            AnytimeFrames.parseCt5CurrentRecord(data, key) ?: run {
                // Warm-up records decode fine and simply carry no glucose; reaching
                // here means the frame itself is malformed.
                Log.w(TAG, "Malformed CT5 live frame: ${data.joinToHex()}")
                return
            }
        } else {
            val maxGlucoseId = familyEntry.endNumber.takeIf { it > 0 } ?: Int.MAX_VALUE
            val recovered = AnytimeFrames.inferCt5CipherFromCurrentRecord(data, maxGlucoseId) ?: run {
                Log.w(TAG, "CT5 live push before cipher key and no safe key inference: ${data.joinToHex()}")
                return
            }
            ct5CipherKey = recovered.cipherKey
            bound = true
            persistAlgorithmState()
            Log.w(
                TAG,
                String.format(
                    Locale.US,
                    "Recovered CT5 cipher from live push key=0x%02X id=%d glucose=%d",
                    recovered.cipherKey,
                    recovered.record.glucoseId,
                    recovered.record.gluMgdl,
                ),
            )
            recovered.record
        }
        ct5VoltagePayload = data.size == 19
        if (phase == Phase.HANDSHAKING) {
            enterStreaming("CT5 glucose during handshake")
        }
        val intervalMs = profile.readingIntervalMinutes * 60L * 1000L
        val now = System.currentTimeMillis()

        // A protocol-valid frame is proof the sensor is present and connected,
        // whether or not the transmitter has computed glucose for this id yet.
        lastLiveFrameAtMs = now
        noteSessionSensorData()
        lastIwNa = record.iwNa
        lastIbNa = record.ibNa
        lastTemperatureC = record.temperatureC
        if (record.ceVoltageMv != Int.MIN_VALUE) lastCeVoltageMv = record.ceVoltageMv
        if (record.batteryRaw != Int.MIN_VALUE) lastBatteryRaw = record.batteryRaw
        if (record.weVoltageMv != Int.MIN_VALUE) {
            lastPolarisationMv = Triple(record.beVoltageMv, record.weVoltageMv, record.reVoltageMv)
        }

        clearStaleRuntimeStateBeforeLiveRecord(record.glucoseId)
        ct5LiveClock.observeLive(record.glucoseId, now, record.hasGlucose, record.errorCode)
        // Anchor the timeline from every live id, warm-up included — waiting for
        // the first glucose would leave a fresh sensor without a start time for
        // three quarters of an hour.
        updateTimelineFromLiveGlucoseId(record.glucoseId, now, intervalMs)
        clearCaughtUpCooldownIfNewerData(record.glucoseId)

        // Learn the sensor's own current-to-glucose scale while the firmware is still
        // producing one; that scale is the only thing it adds, and the only thing lost
        // when it stops.
        if (record.hasGlucose && record.errorCode == 0) {
            ct5RawScale.observe(record.iwNa, record.gluMgdl.toFloat())
        }

        if (!record.hasGlucose || record.errorCode != 0) {
            // Whether this id is new decides everything below, so read it before the cursor
            // moves: a transmitter still advancing its id is a working sensor having a bad
            // reading, and a working sensor's bad readings must be dropped, not invented.
            val idAdvanced = record.glucoseId > lastGlucoseId
            if (idAdvanced) lastGlucoseId = record.glucoseId
            persistAlgorithmState()
            if (!idAdvanced && emitCt5RawEstimate(record, now, intervalMs)) return
            val remainingMin = warmupRemainingMs().takeIf { it >= 0L }?.let { (it + 59_999L) / 60_000L } ?: -1L
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "CT5 %s id=%d (no glucose) err=%d Iw=%.2fnA Ib=%.2fnA T=%.1fC%s",
                    // Calling a terminal record "warm-up" sent us chasing a fresh sensor
                    // for a fortnight; say which it is.
                    if (isCt5WarmingUp()) "warm-up" else "no reading",
                    record.glucoseId,
                    record.errorCode,
                    record.iwNa,
                    record.ibNa,
                    record.temperatureC,
                    if (isCt5WarmingUp() && remainingMin >= 0L) " ~${remainingMin}min left" else "",
                ),
            )
            // The sensor is talking on schedule; only the reading is missing. Without
            // this the shared loss-of-signal alarm reads the silence in charcha[1] as a
            // dead link and tears down a working one.
            noteLiveFrameWithoutReading(now)
            armNoDataWatchdog()
            armPullFallback()
            maybeRunReconnectTelemetryAfterLivePush()
            UiRefreshBus.requestStatusRefresh()
            return
        }

        val wasWarmingUp = isCt5WarmingUp()
        // Detect the gap before the cursor moves, so 288 -> 291 asks for 289..290.
        maybeStartCt5GapRepair(record.glucoseId)
        maybeStartFreshPostLiveBackfill(record.glucoseId)
        val sampleMs = if (glucoseTimelineStartAtMs > 0L) {
            glucoseTimelineStartAtMs + record.glucoseId.toLong() * intervalMs
        } else {
            now
        }
        // The raw lane keeps the original K/R linear value. It is not glucose -- it reads
        // well high with a QR present and about half without one -- but it is a direct,
        // unsmoothed function of Iw, which makes its drift against the vendor lane a
        // usable read on the sensor ageing. The scaled estimate belongs in the main lane,
        // and only once the vendor has stopped supplying one.
        val result = AnytimeAlgorithm.fromComputedRecord(record, qr, familyEntry)
        val stored = commitReading(result, sampleMs, Applic.app, live = true, history = false)
        if (stored) noteCt5ImportedId(record.glucoseId)
        if (stored && wasWarmingUp) {
            Log.i(TAG, "CT5 warm-up complete at id=${record.glucoseId}; first glucose stored")
        }
        if (record.glucoseId > lastGlucoseId) lastGlucoseId = record.glucoseId
        persistAlgorithmState()
        armNoDataWatchdog()
        armPullFallback()
        maybeRunReconnectTelemetryAfterLivePush()
        UiRefreshBus.requestStatusRefresh()
    }

    /**
     * Produce a reading from raw current when the transmitter will not.
     *
     * A CT5 that has reached `INFO_COMPLETE_END` keeps reporting live current and
     * temperature but stops computing glucose, so the sensor is physically fine and
     * entirely unusable. With a scale learned from the transmitter's own earlier output
     * we can carry on: out of sample that reproduced its glucose to 1.5-4% MARD, and a
     * concurrent second CGM agreed to 7.5% MARD a day after the firmware quit.
     *
     * It is an estimate, so it is offered only where the user asked for raw values --
     * `viewMode` 0 is the vendor lane alone and stays untouched. It also drifts: the
     * sensitivity this scale freezes decays about 0.9%/day, and nothing in the frame
     * reveals by how much, so a fingerstick remains the way to re-anchor it.
     *
     * @return true when a reading was stored, so the caller skips its no-reading logging.
     */
    private fun emitCt5RawEstimate(
        record: AnytimeComputedRecord,
        now: Long,
        intervalMs: Long,
    ): Boolean {
        // No view-mode gate. The estimate is the main-lane value once the transmitter has
        // stopped supplying one, and viewMode only chooses which lane is drawn -- gating on
        // it meant selecting "Auto" silently stopped the sensor producing readings at all.
        // Callers must only reach here for an id that is not advancing; see the note there.
        // Warm-up genuinely has no glucose to estimate: the electrode has not settled,
        // and a scale learned from a previous sensor would be a fabrication.
        if (isCt5WarmingUp()) return false
        val estimate = ct5RawScale.estimateMgdl(record.iwNa)
        if (!estimate.isFinite()) return false

        // Never project this from the id. A terminated CT5 repeats one id forever, so
        // `start + id * interval` only lands near the truth while the timeline start is
        // walking forward -- and it is exactly that walk which replayed a block of Sep-3
        // history into Sep-4 evening. The frame arrived now; it is a reading for now.
        val sampleMs = now
        val rawLinear = AnytimeAlgorithm.computeLinear(
            AnytimeRawRecord(
                indexInPacket = 0,
                glucoseId = record.glucoseId,
                ibNa = record.ibNa,
                iwNa = record.iwNa,
                temperatureC = record.temperatureC,
                recordBytes = ByteArray(0),
            ),
            qr?.k ?: 0f,
            qr?.r ?: 0f,
            familyEntry,
            qr?.voltageFlag ?: 0,
        ).rawMgdl
        val result = AnytimeAlgorithm.Result(
            glucoseId = record.glucoseId,
            mmol = estimate / 18f,
            mgdlTimes10 = (estimate * 10f + 0.5f).toInt(),
            ibNa = record.ibNa,
            iwNa = record.iwNa,
            temperatureC = record.temperatureC,
            trend = 6, // TREND_NONE: an estimated series carries no vendor trend
            errorCode = 0,
            warnCode = 0,
            source = AnytimeAlgorithm.Source.LINEAR,
            rawMgdl = if (rawLinear.isFinite()) rawLinear else estimate,
            beVoltageMv = record.beVoltageMv,
            weVoltageMv = record.weVoltageMv,
            reVoltageMv = record.reVoltageMv,
            ceVoltageMv = record.ceVoltageMv,
            bVoltageMv = record.batteryRaw,
        )
        val stored = commitReading(result, sampleMs, Applic.app, live = true, history = false)
        if (!stored) return false
        noteCt5ImportedId(record.glucoseId)
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "CT5 raw id=%d %.0f mg/dL from Iw=%.2fnA (scale %.2f %s, err=%d)",
                record.glucoseId,
                estimate,
                record.iwNa,
                ct5RawScale.effectiveScale,
                if (ct5RawScale.isLearned) "learned from ${ct5RawScale.samples} readings" else "CT5 default",
                record.errorCode,
            ),
        )
        armNoDataWatchdog()
        armPullFallback()
        maybeRunReconnectTelemetryAfterLivePush()
        UiRefreshBus.requestStatusRefresh()
        return true
    }

    private fun handleCt5Series(data: ByteArray) {
        if (isRetired) return
        val key = ct5CipherKey
        if (key !in 0..255) {
            Log.w(TAG, "CT5 series before cipher key: ${data.joinToHex()}")
            if (historyBackfillActive) historyPullInFlight = false
            return
        }
        val payloadLen = (data.size - 4).coerceAtLeast(0)
        val preferVoltage = ct5VoltagePayload ||
                (payloadLen > 0 && payloadLen % AnytimeConstants.CT5_VOLTAGE_CHUNK_SIZE == 0 &&
                        payloadLen % AnytimeConstants.CT5_RAW_CHUNK_SIZE != 0)
        val preferred = AnytimeFrames.parseCt5SeriesRecords(data, key, voltage = preferVoltage)
        val records = if (preferred.isNotEmpty()) {
            ct5VoltagePayload = preferVoltage
            preferred
        } else {
            val fallbackVoltage = !preferVoltage
            AnytimeFrames.parseCt5SeriesRecords(data, key, voltage = fallbackVoltage).also {
                if (it.isNotEmpty()) ct5VoltagePayload = fallbackVoltage
            }
        }
        val requestedFromId = (historyLastPulledId + 1).coerceAtLeast(0)
        val requestedCount = historyPullInFlightCount.coerceAtLeast(1)
        val requestedStopBeforeId = (requestedFromId + requestedCount).coerceAtMost(historyStopBeforeId)
        if (historyBackfillActive) {
            historyPullInFlight = false
            historyPullInFlightCount = 0
            clearHistoryPullTimeout()
        }
        if (records.isEmpty()) {
            Log.d(TAG, "Empty CT5 series frame: ${data.joinToHex()}")
            if (historyBackfillActive) {
                historyEmptyResponsesInARow++
                if (historyEmptyResponsesInARow >= HISTORY_EMPTY_RESPONSES_TO_STOP) {
                    Log.i(TAG, "CT5 backfill caught up at id=$lastGlucoseId")
                    if (isCt5AutomaticGapReason()) {
                        ct5HistoryHealth.pauseForThisConnection()
                        val abandoned = noteCt5GapFailedSession(requestedFromId, requestedStopBeforeId)
                        flushPendingHistoryRoomImports()
                        stopHistoryBackfill(rememberForReconnect = !abandoned)
                        if (abandoned && refreshPendingCt5GapFromCache() != null) {
                            handler.postDelayed(ct5HistorySettleRunnable, historyBatchDelayMs())
                        }
                        return
                    }
                    markHistoryCaughtUp((historyLastPulledId + 1).coerceAtLeast(0))
                    flushPendingHistoryRoomImports()
                    finishHistoryBackfill(rangeCompleted = false)
                } else {
                    handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
                }
            }
            return
        }

        historyEmptyResponsesInARow = 0
        // A response proves the pull path still works on this connection.
        ct5HistoryHealth.onSeriesReceived()
        // History is the only way a sensor that stopped computing glucose before this
        // code existed can ever teach us its scale: live learning starts from nothing,
        // and by then the transmitter has no glucose left to learn from. A pull still
        // works after INFO_COMPLETE_END -- the firmware refuses writes, not reads.
        records.forEach { record ->
            if (record.hasGlucose && record.errorCode == 0) {
                ct5RawScale.observe(record.iwNa, record.gluMgdl.toFloat())
            }
        }
        val intervalMs = profile.readingIntervalMinutes * 60L * 1000L
        val now = System.currentTimeMillis()
        val maxId = records.maxOf { it.glucoseId }
        val minId = records.minOf { it.glucoseId }
        // One summary line per batch instead of one line per already-present point:
        // a reconnect trace has to stay readable.
        val tally = AnytimeCt5HistoryBatchTally()
        var highestCommittedId = -1
        for (rec in records) {
            if (isRetired) return
            lastIwNa = rec.iwNa
            lastIbNa = rec.ibNa
            lastTemperatureC = rec.temperatureC
            val sampleMs = when {
                glucoseTimelineStartAtMs > 0L -> glucoseTimelineStartAtMs + rec.glucoseId.toLong() * intervalMs
                sensorStartAtMs > 0L -> sensorStartAtMs + rec.glucoseId.toLong() * intervalMs
                else -> now - (maxId - rec.glucoseId).toLong() * intervalMs
            }
            anchorSensorTimelineIfNeeded(rec.glucoseId, sampleMs, intervalMs)
            if (!rec.hasGlucose) {
                // Valid warm-up record: it anchors the timeline and nothing else.
                tally.countWarmup()
                if (rec.glucoseId > lastGlucoseId) lastGlucoseId = rec.glucoseId
                continue
            }
            if (shouldSkipBackfillLiveRace(rec.glucoseId)) {
                tally.countLiveRace()
                continue
            }
            val result = AnytimeAlgorithm.fromComputedRecord(rec, qr, familyEntry)
            activeHistoryTally = tally
            val committed = try {
                commitReading(result, sampleMs, Applic.app, live = false, history = true)
            } finally {
                activeHistoryTally = null
            }
            if (committed) highestCommittedId = maxOf(highestCommittedId, rec.glucoseId)
            if (rec.glucoseId > lastGlucoseId) lastGlucoseId = rec.glucoseId
        }
        Log.i(TAG, tally.describe(minId, maxId))
        flushPendingHistoryRoomImports()
        synchronized(this) {
            if (isRetired) return
            // Resolve valid returned ids after the packet has been processed.
            // This includes warm-up and already-present points so gap repair
            // does not keep requesting the same ids.
            noteCt5ImportedId(highestCommittedId)
            noteCt5GapProgress(records.map { it.glucoseId })
            historyLastPulledId = maxOf(historyLastPulledId, maxId)
            clearCaughtUpCooldownIfNewerData(maxId)
            advancePendingCt5GapAfterBatch()
            persistAlgorithmState()
            if (!stop) {
                armNoDataWatchdog()
                armPullFallback()
                if (historyBackfillActive) {
                    handler.postDelayed(historyBackfillRunnable, historyBatchDelayMs())
                }
            }
        }
        UiRefreshBus.requestStatusRefresh()
    }

    private fun updateTimelineFromLiveGlucoseId(glucoseId: Int, sampleMs: Long, intervalMs: Long) {
        if (glucoseId < 0 || intervalMs <= 0L) return
        // Callers run clearStaleRuntimeStateBeforeLiveRecord first, which resets
        // lastGlucoseId to -1 on a genuine rollback, so a re-activation still anchors
        // from its own first id.
        if (!shouldReanchorTimeline(
                liveId = glucoseId,
                previousMaxId = lastGlucoseId,
                haveTimelineStart = glucoseTimelineStartAtMs > 0L,
            )
        ) {
            return
        }
        val anchoredStartMs = (sampleMs - glucoseId.toLong() * intervalMs).coerceAtLeast(1L)
        val oldTimelineStart = glucoseTimelineStartAtMs
        val oldSensorStart = sensorStartAtMs
        glucoseTimelineStartAtMs = anchoredStartMs

        // The CT4 check-frame "age" field is not stable after a delete/re-add.
        // A live glucose id with the known cadence is the only start estimate that
        // stays aligned with backfilled ids, so prefer it when it materially
        // disagrees with the check-derived value.
        val driftMs = kotlin.math.abs(sensorStartAtMs - anchoredStartMs)
        var changed = false
        if (sensorStartAtMs <= 0L || driftMs > intervalMs * 2L) {
            sensorStartAtMs = anchoredStartMs
            sensorstartmsec = anchoredStartMs
            if (warmupStartedAtMs == 0L || kotlin.math.abs(warmupStartedAtMs - anchoredStartMs) > intervalMs * 2L) {
                warmupStartedAtMs = anchoredStartMs
            }
            changed = true
            Log.i(TAG, "Sensor start from live glucose id=$glucoseId (oldStart=$oldSensorStart newStart=$anchoredStartMs)")
        }
        if (oldTimelineStart != anchoredStartMs) {
            changed = true
            Log.i(TAG, "Glucose timeline from live id=$glucoseId (oldStart=$oldTimelineStart newStart=$anchoredStartMs)")
        }
        if (changed) {
            ensureNativeSensorShell()
            persistAlgorithmState()
        }
    }

    private fun anchorSensorTimelineIfNeeded(glucoseId: Int, sampleMs: Long, intervalMs: Long) {
        if (glucoseId < 0 || intervalMs <= 0L) return
        val projectedMs = if (glucoseTimelineStartAtMs > 0L) {
            glucoseTimelineStartAtMs + glucoseId.toLong() * intervalMs
        } else {
            Long.MAX_VALUE
        }
        val futureToleranceMs = (intervalMs / 2L).coerceAtLeast(30_000L)
        if (projectedMs <= sampleMs + futureToleranceMs) return

        val anchoredStartMs = (sampleMs - glucoseId.toLong() * intervalMs).coerceAtLeast(1L)
        val oldStart = glucoseTimelineStartAtMs
        glucoseTimelineStartAtMs = anchoredStartMs
        Log.i(
            TAG,
            "Anchoring glucose timeline from glucose id=$glucoseId " +
                    "(oldStart=$oldStart newStart=$anchoredStartMs)"
        )
    }

    /**
     * Folds the app's fingerstick calibration into this driver's own output,
     * the same way SibionicsBleManager does via IntegratedStockBaseline +
     * CalibrationAccess.getIntegratedCalibratedSeries. This driver declares
     * integratesUserCalibration(isRawMode=false) == true, so CalibrationManager's
     * own post-hoc getCalibratedValue() skips it — this is the only place the
     * correction gets applied.
     *
     * rawMgdl is left untouched: it is the uncalibrated K/R estimate the raw
     * history view relies on. Only mgdlTimes10/mmol — the calibrated reading —
     * are adjusted.
     */
    private fun applyUserCalibration(result: AnytimeAlgorithm.Result, sampleMs: Long): AnytimeAlgorithm.Result {
        val isMmolDisplay = Applic.unit == 1
        val stockDisplay = if (isMmolDisplay) result.mgdl / MGDL_PER_MMOLL_DISPLAY else result.mgdl
        if (!stockDisplay.isFinite() || stockDisplay <= 0f) return result
        tk.glucodata.IntegratedStockBaseline.record(SerialNumber, sampleMs, stockDisplay)
        val calibratedDisplay = tk.glucodata.CalibrationAccess.getIntegratedCalibratedSeries(
            values = floatArrayOf(stockDisplay),
            timestamps = longArrayOf(sampleMs),
            isRawMode = false,
            sensorIdOverride = SerialNumber,
        ).firstOrNull() ?: stockDisplay
        if (!calibratedDisplay.isFinite() || calibratedDisplay <= 0f) return result
        val calibratedMgdl = if (isMmolDisplay) calibratedDisplay * MGDL_PER_MMOLL_DISPLAY else calibratedDisplay
        val calibratedMgdlTimes10 = (calibratedMgdl * 10f).roundToInt()
        if (calibratedMgdlTimes10 == result.mgdlTimes10) return result
        return result.copy(
            mgdlTimes10 = calibratedMgdlTimes10,
            mmol = calibratedMgdl * MGDL_TO_MMOLL,
        )
    }

    private fun commitReading(
        result: AnytimeAlgorithm.Result,
        sampleMs: Long,
        context: Context?,
        live: Boolean,
        history: Boolean,
        skipHistoryImport: Boolean = false,
    ): Boolean {
        // A pause stops live traffic, but a history packet already being
        // processed must reach storage before its gap progress is recorded.
        if (isRetired || (stop && (live || !history))) return false
        if (live) noteSessionSensorData()
        // Warm-up gate: hold back readings the model has not settled for yet, so they
        // never reach Nightscout/watch/notifications or the app's own history. CT5
        // produces nothing during warm-up already; CT2/CT3/CT4 model from the very
        // first frame, so they need this explicit hold. Sample-based (not wall-clock),
        // so a later backfill of the same ids reaches the same verdict.
        if (AnytimeConstants.isWithinWarmup(warmupAnchorMs(), sampleMs, profile.warmupMs())) {
            if (live) {
                val now = System.currentTimeMillis()
                lastLiveFrameAtMs = now
                noteLiveFrameWithoutReading(now)
                armNoDataWatchdog()
                UiRefreshBus.requestStatusRefresh()
                Log.i(TAG, "Warm-up: holding live id=${result.glucoseId} (no reading published yet)")
            }
            return false
        }
        val rawMgdl = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl
        if (result.errorCode != 0 || result.mgdlTimes10 < 170) {
            if (live || !history) {
                Log.w(
                    TAG,
                    String.format(
                        Locale.US,
                        "Dropping invalid BG id=%d source=%s mgdl=%.1f rawLinear=%.1f err=%d Iw=%.2f Ib=%.2f T=%.1f",
                        result.glucoseId,
                        result.source,
                        result.mgdl,
                        rawMgdl,
                        result.errorCode,
                        result.iwNa,
                        result.ibNa,
                        result.temperatureC,
                    )
                )
            }
            if (!skipHistoryImport) {
                val importedRawOnly = storeRawOnlyInvalidReading(sampleMs, result, live = live, history = history)
                if (live && importedRawOnly) {
                    emitGlucose(result, sampleMs, allowDirectFallback = false)
                }
            }
            return false
        }
        val result = applyUserCalibration(result, sampleMs)
        val newest = sampleMs >= lastGlucoseAtMs
        if (result.calibrationStatus != AnytimeCalibrationPolicy.CALIBRATION_STATUS_UNKNOWN) {
            lastAlgorithmCalibrationStatus = result.calibrationStatus
        }
        if (newest) {
            lastGlucoseAtMs = sampleMs
            lastGlucoseMgdlTimes10 = result.mgdlTimes10
            lastRawMgdl = rawMgdl
            lastIwNa = result.iwNa
            lastIbNa = result.ibNa
            lastTemperatureC = result.temperatureC
            lastAlgorithmResult = result
        }
        if (live || !history) {
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "BG id=%d %s mmol=%.2f mgdl=%.1f rawLinear=%.1f Iw=%.2fnA Ib=%.2fnA T=%.1fC trend=%d err=%d cal=%s",
                    result.glucoseId,
                    result.source,
                    result.mmol,
                    result.mgdl,
                    rawMgdl,
                    result.iwNa,
                    result.ibNa,
                    result.temperatureC,
                    result.trend,
                    result.errorCode,
                    AnytimeCalibrationPolicy.calibrationStatusName(result.calibrationStatus),
                )
            )
        }
        // Native polls are the current/live lane used by Nightscout and the web
        // server. Bulk backfill is queued for Room here and mirrored into native
        // storage in one ascending batch at flushPendingHistoryRoomImports —
        // per-point mirroring on this callback would flood logs and resend churn.
        if (!skipHistoryImport) {
            var importedImmediateRoomPoint = false
            if (history && !live) {
                queueHistoryReadingForRoom(sampleMs, result)
            } else {
                importedImmediateRoomPoint = mirrorReadingIntoRoom(sampleMs, result)
            }
            if (importedImmediateRoomPoint) {
                persistTemperatureHistory(
                    listOf(
                        AnytimeRegistry.TemperatureRecord(
                            glucoseId = result.glucoseId,
                            timestampMs = sampleMs,
                            temperatureC = result.temperatureC,
                        )
                    )
                )
            }
            // A removed mirror must be visible to main-sensor resolution before
            // publishing. Otherwise publish before the native write wakes other
            // consumers that might publish the same sample under its alias.
            val mirroredForRecovery = live && recoverRemovedMirrorFromLiveReading(sampleMs, result)
            if (live && !stop) {
                emitGlucose(result, sampleMs, allowDirectFallback = true)
            }
            if (!mirroredForRecovery && (live || !history)) {
                mirrorReadingIntoNative(sampleMs, result)
            }
        } else {
            Log.d(TAG, "Skipping startup provisional Room import id=${result.glucoseId} source=${result.source}")
        }
        return true
    }

    // SuperGattCallback.setPause, free and discard take the same monitor. If a
    // disconnect wins, a live callback already in flight cannot revive the slot.
    @Synchronized
    private fun recoverRemovedMirrorFromLiveReading(sampleMs: Long, result: AnytimeAlgorithm.Result): Boolean {
        val name = SerialNumber ?: return false
        if (stop) return false
        val removed = runCatching { Natives.sensorRemovedByFullName(name) }
            .onFailure { Log.stack(TAG, "recoverRemovedMirrorFromLiveReading", it) }
            .getOrDefault(false)
        if (!removed) return false
        mirrorReadingIntoNative(sampleMs, result, reviveRemoved = true)
        return true // A failed native write will be retried with the next live sample.
    }

    @Synchronized
    private fun mirrorReadingIntoNative(
        sampleMs: Long,
        result: AnytimeAlgorithm.Result,
        reviveRemoved: Boolean = false,
    ) {
        val name = SerialNumber ?: return
        if (stop) return
        val glucoseMgdl = result.mgdl
        val sampleSec = sampleMs / 1000L
        if (sampleSec <= 0L || !glucoseMgdl.isFinite() || glucoseMgdl <= 0f) return
        runCatching {
            val startSec = when {
                sensorStartAtMs > 0L -> sensorStartAtMs / 1000L
                sampleSec > 3600L -> sampleSec - 3600L
                else -> 1L
            }.coerceAtLeast(1L)
            declareNativeLifetime(name, startSec)
            Natives.ensureSensorShell(name, startSec)
            Natives.setSensorManagedFamily(name, ManagedSensorUiFamily.ANYTIME.nativeCode)
            val temperatureC = result.temperatureC
                .takeIf { it.isFinite() && it > -20f && it < 80f }
                ?: 0f
            val rawMgdl = if (result.rawMgdl.isNaN()) glucoseMgdl else result.rawMgdl
                .takeIf { it.isFinite() && it > 0f }
                ?: glucoseMgdl
            val stored = Natives.addGlucoseStreamWithRawTemp(
                sampleSec,
                glucoseMgdl / 10f,
                rawMgdl,
                temperatureC,
                name,
            )
            if (stored) {
                if (reviveRemoved) Natives.setSensorRemovedByFullName(name, false)
                NightscoutUploadWake.afterLiveNativeWrite("anytime", sampleMs)
            }
            if (dataptr == 0L) {
                dataptr = runCatching { Natives.getdataptr(name) }.getOrDefault(0L)
            }
        }.onFailure { Log.stack(TAG, "mirrorReadingIntoNative", it) }
    }

    /**
     * Batch form of [mirrorReadingIntoNative] for history imports.
     *
     * Mirroring history one reading at a time made the native side re-resolve the
     * shell, re-seed direct-stream state (stat + read + alloc), log a line and rewind
     * the stream cursor per reading. The batch entry point does each of those once and
     * rewinds from the lowest index touched, which is what the ascending-order comment
     * on the caller was reaching for.
     *
     * The Nightscout wake still fires, but once for the batch's newest sample rather
     * than once per reading — the native writes already rewind info->nightiter behind
     * the uploader cursor when they fill a gap, so one wake covers the whole batch.
     */
    @Synchronized
    private fun mirrorHistoryBatchIntoNative(items: List<AnytimePendingHistoryRoomImport>) {
        val name = SerialNumber ?: return
        // Room has already accepted this batch. Finish mirroring through a
        // temporary pause, including ownership release. Full removal retires
        // the callback and can delete the native files.
        if (isRetired) return
        val valid = items.filter {
            it.reading.timestampMs / 1000L > 0L &&
                    it.reading.storageGlucoseMgdl.isFinite() &&
                    it.reading.storageGlucoseMgdl > 0f
        }
        if (valid.isEmpty()) return
        runCatching {
            val firstSampleSec = valid.first().reading.timestampMs / 1000L
            val startSec = when {
                sensorStartAtMs > 0L -> sensorStartAtMs / 1000L
                firstSampleSec > 3600L -> firstSampleSec - 3600L
                else -> 1L
            }.coerceAtLeast(1L)
            declareNativeLifetime(name, startSec)
            Natives.ensureSensorShell(name, startSec)
            val timestamps = LongArray(valid.size) { valid[it].reading.timestampMs / 1000L }
            val values = FloatArray(valid.size) { valid[it].reading.storageGlucoseMgdl / 10f }
            val raws = FloatArray(valid.size) {
                val raw = valid[it].rawMgdl
                if (raw.isFinite() && raw > 0f) raw else valid[it].reading.storageGlucoseMgdl
            }
            val temperatures = FloatArray(valid.size) {
                valid[it].temperatureC
                    .takeIf { temp -> temp.isFinite() && temp > -20f && temp < 80f }
                    ?: 0f
            }
            val stored =
                Natives.addGlucoseStreamBatchWithRawTemp(timestamps, values, raws, temperatures, name)
            if (stored > 0) {
                NightscoutUploadWake.afterLiveNativeWrite(
                    "anytime-history",
                    valid.maxOf { it.reading.timestampMs },
                )
            }
            if (!stop && dataptr == 0L) {
                dataptr = runCatching { Natives.getdataptr(name) }.getOrDefault(0L)
            }
        }.onFailure { Log.stack(TAG, "mirrorHistoryBatchIntoNative", it) }
    }

    // Guards declareNativeLifetime against repeating on every mirrored reading. Keyed by
    // "$name:$days" so a profile re-resolve that changes the rating declares again.
    @Volatile private var nativeLifetimeDeclaredFor: String? = null

    /**
     * Tell native storage how long this sensor actually runs.
     *
     * Poll geometry comes from info->days with a 15-day floor, so a CT3 rated 16 walks off the
     * end of its own poll map on day 15: validPollIndex() starts refusing and the native mirror
     * — the only thing Nightscout and the other exchange paths read — goes quiet while Room
     * carries on as if nothing happened. The capacity request covers a shell being created;
     * setSensorWearDays lets pollStorageSize() pick the same duration up when an existing shell
     * is next constructed, and stops checkinfo() retiring a 16-day sensor on day 14.
     */
    /**
     * Rated lifetime in days, on the 3-minute tick scale. CT2/CT4 take the family
     * profile figure; the families still on the vendor path keep the QR/SSN value
     * when it is plausible (CT5: endNumber 7695 x 3 min = 16 days) and fall back
     * to the profile otherwise.
     */
    private fun effectiveLifetimeDays(): Int {
        // CT2/CT4 run their in-tree reference models, so their rated life comes
        // from the family profile and the vendor decode is never consulted: a
        // 15-day CT4 sticker decodes as 6 through the vendor path. The
        // families that still use the vendor keep the QR figure when plausible.
        if (isCt2() || familyEntry.family == AnytimeConstants.Family.CT4) {
            return profile.ratedLifetimeDays
        }
        val qrDays = qr?.lifeTime ?: 0
        return if (qrDays >= MIN_PLAUSIBLE_LIFETIME_DAYS) qrDays else profile.ratedLifetimeDays
    }

    /**
     * CT5 has been observed to keep producing valid live records beyond its
     * nominal 7695-record horizon. Keep the native mirror writable beyond that
     * point; this changes storage capacity only, not the displayed expectation
     * and never creates readings.
     */
    private fun nativeCapacityLifetimeDays(): Int =
        if (isCt5()) maxOf(effectiveLifetimeDays(), 32) else effectiveLifetimeDays()

    private fun declareNativeLifetime(name: String, startSec: Long) {
        val days = nativeCapacityLifetimeDays()
        if (days <= 0) return
        val key = "$name:$days"
        if (nativeLifetimeDeclaredFor == key) return
        val minimumRecords = days * 24 * 60
        runCatching {
            if (Natives.ensureSensorShellWithCapacity(name, startSec, minimumRecords) == 0L) {
                Natives.ensureSensorShell(name, startSec)
            }
            Natives.setSensorWearDays(name, days)
            if (!Natives.hasSensorStreamCapacity(name, minimumRecords)) {
                Log.e(TAG, "native poll capacity below $minimumRecords for $name; readings " +
                    "past the mapped window will not reach Nightscout")
            }
            nativeLifetimeDeclaredFor = key
        }.onFailure { Log.stack(TAG, "declareNativeLifetime", it) }
    }

    @Synchronized
    private fun ensureNativeSensorShell() {
        val canonical = SerialNumber ?: return
        if (stop) return
        runCatching {
            val startSec = (sensorStartAtMs / 1000L).coerceAtLeast(1L)
            declareNativeLifetime(canonical, startSec)
            Natives.ensureSensorShell(canonical, startSec)
            Natives.setSensorManagedFamily(canonical, ManagedSensorUiFamily.ANYTIME.nativeCode)
            if (dataptr == 0L) {
                dataptr = runCatching { Natives.getdataptr(canonical) }.getOrDefault(0L)
            }
        }.onFailure { Log.stack(TAG, "ensureNativeSensorShell", it) }
    }

    private fun queueHistoryReadingForRoom(sampleMs: Long, result: AnytimeAlgorithm.Result) {
        val queued = historyRoomImportBuffer.queue(sampleMs, result)
        val tally = activeHistoryTally
        if (tally != null) {
            // Batched accounting; the caller logs one summary line for the range.
            if (queued) tally.countInserted() else tally.countExisting()
            return
        }
        if (!queued) {
            Log.d(
                TAG,
                "Skipping duplicate Anytime ${result.source} history import id=${result.glucoseId} " +
                        "sample=$sampleMs"
            )
        }
    }

    private fun storeRawOnlyInvalidReading(
        sampleMs: Long,
        result: AnytimeAlgorithm.Result,
        live: Boolean,
        history: Boolean,
    ): Boolean {
        val raw = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl
        if (!raw.isFinite() || raw <= 0f) return false
        val imported = if (history && !live) {
            if (!historyRoomImportBuffer.queueRawOnly(sampleMs, result)) {
                if (activeHistoryTally == null) {
                    Log.d(TAG, "Skipping duplicate raw-only Anytime history import id=${result.glucoseId}")
                }
                false
            } else {
                true
            }
        } else {
            mirrorRawOnlyIntoRoom(sampleMs, result)
        }
        if (!imported) return false
        persistTemperatureHistory(
            listOf(
                AnytimeRegistry.TemperatureRecord(
                    glucoseId = result.glucoseId,
                    timestampMs = sampleMs,
                    temperatureC = result.temperatureC,
                )
            )
        )
        return true
    }

    private fun flushPendingHistoryRoomImports() {
        if (isRetired) return
        val name = SerialNumber ?: return
        val pending = historyRoomImportBuffer.drain()
        if (pending.isEmpty()) return
        pending.groupBy { it.source }.forEach { (source, imports) ->
            if (isRetired) return
            runCatching {
                val imported = VirtualGlucoseSensorBridge.importHistory(
                    sensorSerial = name,
                    readings = imports.map { it.reading },
                    logLabel = "Anytime $source",
                    nearDuplicateWindowMs = if (source == AnytimeAlgorithm.Source.LINEAR ||
                        source == AnytimeAlgorithm.Source.MODEL
                    ) {
                        HISTORY_ROOM_IMPORT_NEAR_DUPLICATE_MS
                    } else {
                        0L
                    },
                )
                if (isRetired) return
                if (imported > 0) {
                    persistTemperatureHistory(imports.map { item ->
                        AnytimeRegistry.TemperatureRecord(
                            glucoseId = item.glucoseId,
                            timestampMs = item.reading.timestampMs,
                            temperatureC = item.temperatureC,
                        )
                    })
                    val firstId = imports.firstOrNull()?.glucoseId
                    val lastId = imports.lastOrNull()?.glucoseId
                    val raw = imports.lastOrNull()?.rawMgdl ?: Float.NaN
                    Log.i(
                        TAG,
                        "Imported $imported Anytime $source history points into Room " +
                                "(ids=$firstId..$lastId rawLast=${"%.1f".format(raw)} mg/dL)"
                    )
                    historyRoomImportBuffer.markImported(imports)
                    // Mirror the accepted batch into native storage so history
                    // reaches the watch mirror and phone↔phone followers. Ascending
                    // order lets the batch rewind the mirror cursor once, from the
                    // lowest index it touched (backstream/backhistory only ever move
                    // backward) — the reconnect-recovery cost that used to justify
                    // skipping native for history entirely.
                    mirrorHistoryBatchIntoNative(imports.sortedBy { it.reading.timestampMs })
                }
            }.onFailure { Log.stack(TAG, "flushPendingHistoryRoomImports", it) }
        }
    }

    private fun persistTemperatureHistory(records: List<AnytimeRegistry.TemperatureRecord>) {
        val ctx = Applic.app ?: return
        val name = SerialNumber ?: return
        val valid = records.filter {
            it.timestampMs > 0L &&
                    it.temperatureC.isFinite() &&
                    it.temperatureC > -20f &&
                    it.temperatureC < 80f
        }
        if (valid.isEmpty()) return
        runCatching {
            AnytimeRegistry.appendTemperatureHistory(ctx, name, valid)
        }.onFailure { Log.stack(TAG, "persistTemperatureHistory", it) }
    }

    private fun mirrorReadingIntoRoom(sampleMs: Long, result: AnytimeAlgorithm.Result): Boolean {
        val name = SerialNumber ?: return false
        return runCatching {
            val imported = VirtualGlucoseSensorBridge.importHistory(
                sensorSerial = name,
                readings = listOf(
                    VirtualGlucoseSensorBridge.Reading(
                        timestampMs = sampleMs,
                        glucoseMgdl = result.mgdl,
                        rawMgdl = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl,
                    )
                ),
                logLabel = "Anytime ${result.source}",
            )
            if (imported > 0) {
                val raw = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl
                Log.i(TAG, "Imported $imported Anytime ${result.source} point into Room history (rawLinear=${"%.1f".format(raw)} mg/dL)")
            }
            imported > 0
        }.onFailure { Log.stack(TAG, "mirrorReadingIntoRoom", it) }.getOrDefault(false)
    }

    private fun mirrorRawOnlyIntoRoom(sampleMs: Long, result: AnytimeAlgorithm.Result): Boolean {
        val name = SerialNumber ?: return false
        val raw = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl
        if (!raw.isFinite() || raw <= 0f) return false
        return runCatching {
            val imported = VirtualGlucoseSensorBridge.importHistory(
                sensorSerial = name,
                readings = listOf(
                    VirtualGlucoseSensorBridge.Reading(
                        timestampMs = sampleMs,
                        glucoseMgdl = Float.NaN,
                        rawMgdl = raw,
                    )
                ),
                logLabel = "Anytime raw-only ${result.source}",
            )
            if (imported > 0) {
                Log.i(TAG, "Imported $imported raw-only Anytime ${result.source} point into Room history (rawLinear=${"%.1f".format(raw)} mg/dL)")
            }
            imported > 0
        }.onFailure { Log.stack(TAG, "mirrorRawOnlyIntoRoom", it) }.getOrDefault(false)
    }

    private fun emitGlucose(
        result: AnytimeAlgorithm.Result,
        sampleMs: Long,
        allowDirectFallback: Boolean,
    ) {
        try {
            val fallbackDisplayValue = displayFallbackValue(result)
            if (!fallbackDisplayValue.isFinite() || fallbackDisplayValue <= 0f) return
            if (!allowDirectFallback && !hasStoredDisplayPoint(sampleMs)) return
            // Resolved when the display pipeline answered; otherwise the stock value,
            // which the publish path gets one more chance to calibrate.
            val displayReading = CurrentDisplaySource.resolveIncomingReading(
                liveNumericValue = fallbackDisplayValue,
                rate = 0f,
                targetTimeMillis = sampleMs,
                preferredSensorId = SerialNumber,
                sensorGen = SENSOR_GEN,
                source = "callback",
            )?.primaryValue
                ?.takeIf { it.isFinite() && it > 0f }
                ?.let { tk.glucodata.LiveReadingLanes.resolved(it) }
                ?: tk.glucodata.LiveReadingLanes.stock(fallbackDisplayValue, Float.NaN)
                    .takeIf { allowDirectFallback }
                ?: return
            markLocalReadingAccepted(sampleMs)
            SuperGattCallback.processExternalCurrentReading(
                SerialNumber,
                displayReading,
                0f,
                sampleMs,
                SENSOR_GEN,
            )
        } catch (t: Throwable) {
            Log.stack(TAG, "emitGlucose", t)
        }
    }

    private fun hasStoredDisplayPoint(sampleMs: Long): Boolean {
        val startMs = (sampleMs - 5_000L).coerceAtLeast(0L)
        val isMmol = Applic.unit == 1
        return runCatching {
            NotificationHistorySource.getDisplayHistory(startMs, isMmol, SerialNumber)
                .any { point ->
                    kotlin.math.abs(point.timestamp - sampleMs) <= 5_000L &&
                        ((point.value.isFinite() && point.value > 0f) ||
                            (point.rawValue.isFinite() && point.rawValue > 0f))
                }
        }.getOrDefault(false)
    }

    /** Trend/noise estimate over the last [CALIBRATION_TREND_WINDOW_MS] of display history. */
    private fun recentTrendEstimate(): AnytimeTrendEstimator.Estimate? {
        val nowMs = System.currentTimeMillis()
        val startMs = (nowMs - CALIBRATION_TREND_WINDOW_MS).coerceAtLeast(0L)
        val points = runCatching {
            NotificationHistorySource.getDisplayHistory(startMs, true, SerialNumber)
        }.getOrDefault(emptyList())
            .filter { it.value.isFinite() && it.value > 0f }
            .sortedBy { it.timestamp }
            .map { AnytimeTrendEstimator.Point(it.timestamp, it.value) }
        return AnytimeTrendEstimator.estimate(points)
    }

    private fun displayFallbackValue(result: AnytimeAlgorithm.Result): Float {
        val mgdl = when {
            result.errorCode == 0 && result.mgdlTimes10 >= 170 -> result.mgdl
            result.rawMgdl.isFinite() && result.rawMgdl > 0f -> result.rawMgdl
            else -> Float.NaN
        }
        return if (Applic.unit == 1) mgdl / MGDL_PER_MMOLL_DISPLAY else mgdl
    }

    private fun algorithmTransmitterName(context: Context?): String {
        val id = SerialNumber.orEmpty()
        val cachedName = if (context != null && id.isNotBlank()) {
            AnytimeRegistry.loadDeviceName(context, id)
        } else {
            ""
        }
        val activeName = mBluetoothGatt?.device?.name.orEmpty()
        val familyPrefix = familyEntry.prefix.takeUnless { it == AnytimeConstants.FAMILY_UNKNOWN.prefix }.orEmpty()
        return listOf(cachedName, activeName, id, familyPrefix)
            .map { it.trim() }
            .firstOrNull { candidate ->
                candidate.isNotBlank() &&
                        AnytimeConstants.resolveFamily(candidate).family != AnytimeConstants.Family.UNKNOWN
            }
            ?: familyPrefix.ifBlank { id }
    }

    // ---- Frame writer ----

    private fun writeFrame(
        bytes: ByteArray,
        tag: String,
        expectResponse: Boolean = true,
        onWritten: (() -> Unit)? = null,
        onDropped: (() -> Unit)? = null,
    ): Boolean {
        if (bytes.isEmpty()) {
            Log.w(TAG, "writeFrame($tag) skipped empty frame")
            return false
        }
        val gatt = mBluetoothGatt ?: return false
        if (charWrite == null) return false
        val pending = PendingGattWrite(
            bytes = bytes.copyOf(),
            tag = tag,
            expectResponse = expectResponse,
            gatt = gatt,
            priority = anytimeGattWritePriority(tag, historyBackfillReason),
            onWritten = onWritten,
            onDropped = onDropped,
        )
        synchronized(pendingGattWrites) {
            val insertAt = pendingGattWrites.indexOfFirst { it.priority.ordinal > pending.priority.ordinal }
            if (insertAt >= 0) pendingGattWrites.add(insertAt, pending) else pendingGattWrites.add(pending)
        }
        Log.d(TAG, "Queued TX $tag priority=${pending.priority}")
        handler.post(drainGattWriteQueueRunnable)
        return true
    }

    private val drainGattWriteQueueRunnable = Runnable { drainGattWriteQueue() }

    private fun drainGattWriteQueue() {
        if (stop) return
        val stale = synchronized(pendingGattWrites) {
            if (writeInFlight && System.currentTimeMillis() - lastWriteStartedAtMs > WRITE_IN_FLIGHT_STALE_MS) {
                writeInFlight = false
                activeGattWrite.also { activeGattWrite = null }
            } else {
                null
            }
        }
        if (stale != null) {
            handleDroppedGattWrite(
                pending = stale,
                reason = "write callback timed out",
                recoverControlWrite = !isAnytimeBackfillWriteTag(stale.tag),
            )
            if (phase == Phase.IDLE || stop) return
        }
        if (isWriteInFlight() || protocolResponseInFlight) return
        val pending = synchronized(pendingGattWrites) {
            if (activeGattWrite != null || pendingGattWrites.isEmpty()) return
            pendingGattWrites.removeAt(0).also { activeGattWrite = it }
        }
        if (mBluetoothGatt !== pending.gatt) {
            synchronized(pendingGattWrites) { activeGattWrite = null }
            handleDroppedGattWrite(pending, "GATT session changed", recoverControlWrite = false)
            handler.post(drainGattWriteQueueRunnable)
            return
        }
        val ch = charWrite
        if (ch == null) {
            synchronized(pendingGattWrites) { activeGattWrite = null }
            handleDroppedGattWrite(pending, "write characteristic unavailable", recoverControlWrite = false)
            handler.post(drainGattWriteQueueRunnable)
            return
        }
        ch.value = pending.bytes
        ch.writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val ok = runCatching { pending.gatt.writeCharacteristic(ch) }.getOrDefault(false)
        if (!ok) {
            synchronized(pendingGattWrites) {
                activeGattWrite = null
                val insertAt = pendingGattWrites.indexOfFirst { it.priority.ordinal > pending.priority.ordinal }
                if (insertAt >= 0) pendingGattWrites.add(insertAt, pending) else pendingGattWrites.add(pending)
            }
            val queuedForMs = System.currentTimeMillis() - pending.enqueuedAtMs
            Log.w(TAG, "writeCharacteristic(${pending.tag}) busy for ${queuedForMs}ms; retaining queued frame")
            if (queuedForMs >= WRITE_IN_FLIGHT_STALE_MS) {
                synchronized(pendingGattWrites) { pendingGattWrites.remove(pending) }
                handleDroppedGattWrite(
                    pending,
                    "writeCharacteristic(${pending.tag}) stayed busy",
                    recoverControlWrite = !isAnytimeBackfillWriteTag(pending.tag),
                )
            } else {
                handler.postDelayed(drainGattWriteQueueRunnable, GATT_WRITE_RETRY_DELAY_MS)
            }
            return
        }
        writeInFlight = true
        lastWriteStartedAtMs = System.currentTimeMillis()
        handler.postDelayed(drainGattWriteQueueRunnable, WRITE_IN_FLIGHT_STALE_MS + 1L)
        Log.d(TAG, "TX ${pending.tag} bytes=${pending.bytes.joinToHex()}")
        val historyWrite = isAnytimeBackfillWriteTag(pending.tag)
        if (historyWrite) {
            armHistoryPullTimeout()
        }
        if (pending.expectResponse) {
            protocolResponseInFlight = true
            protocolResponseRequestOpcode = pending.bytes[0]
            if (!historyWrite) armProtocolFrameTimeout(pending.tag)
        }
    }

    // ---- AnytimeDriver implementation ----

    override fun setQrCalibration(rawQr: String): Boolean {
        val parsed = AnytimeAlgorithm.decodeQr(rawQr) ?: run {
            Log.w(TAG, "QR decode failed: $rawQr")
            return false
        }
        qr = parsed
        voltageFlag = parsed.voltageFlag
        persistAlgorithmState()
        // If actively streaming, push K/R now; otherwise queue for next init.
        // GS1/UDI package labels do not contain factory K/R, so they must not
        // be sent to the transmitter as calibration coefficients.
        if (!parsed.isFactoryCalibration) {
            pendingKrPush = false
            Log.i(TAG, "QR is product/UDI metadata only; using linear fallback defaults without inputKR")
        } else if (phase == Phase.STREAMING) {
            if (isCt5() && ct5CipherKey !in 0..255) {
                pendingKrPush = true
                Log.w(TAG, "CT5 K/R update deferred — cipher key is not established")
            } else {
                writeFrame(inputKrFrame(parsed.k, parsed.r), if (isCt5()) "ct5-setParameters(qr-update)" else "inputKR")
            }
        } else {
            pendingKrPush = true
        }
        return true
    }

    override fun pushReferenceBg(mgdl: Int): Boolean {
        if (mgdl <= 0) return false
        // CT-14 (CT2) calibration is local only. CalibrationAccess applies the
        // fingerstick through applyUserCalibration(); no input-BG frame is written
        // to the CT2 transmitter, so neither the CT3 0x09
        // nor the (unused) CT2 0x08 is sent. The 24h gate is an Anytime/CT3 rule
        // and does not apply here either.
        if (isCt2()) {
            Log.i(TAG, "CT2/CT-14 calibration is local; no input-BG frame sent")
            return true
        }
        if (lastGlucoseId < 0) {
            Log.w(TAG, "pushReferenceBg($mgdl) rejected — waiting for first glucose id")
            setCalibrationStatus(
                resId = R.string.anytime_calibration_waiting_for_reading_status,
                fallback = "Calibration unavailable; waiting for first reading",
            )
            return false
        }
        val ageHours = getSensorAgeHours()
        if (!AnytimeCalibrationPolicy.canAcceptManualCalibration(ageHours)) {
            val ageLabel = if (ageHours >= 0) "${ageHours}h" else "unknown"
            Log.w(
                TAG,
                "pushReferenceBg($mgdl) rejected — manual calibration unavailable before " +
                        "${AnytimeCalibrationPolicy.MANUAL_CALIBRATION_MIN_AGE_HOURS}h (age=$ageLabel)"
            )
            setCalibrationStatus(
                resId = R.string.anytime_calibration_after_24h_status,
                fallback = "Calibration unavailable before 24h",
            )
            return false
        }
        if (!AnytimeCalibrationPolicy.canAcceptAlgorithmCalibrationStatus(lastAlgorithmCalibrationStatus)) {
            Log.w(
                TAG,
                "pushReferenceBg($mgdl) rejected — native calibration status is " +
                        AnytimeCalibrationPolicy.calibrationStatusName(lastAlgorithmCalibrationStatus)
            )
            setCalibrationStatus(
                resId = R.string.anytime_calibration_not_allowed_status,
                fallback = "Calibration not allowed by sensor right now",
            )
            return false
        }
        // Null (too few recent points to fit a trend) does not block calibration —
        // only a *confirmed* unstable/noisy trend does. Refusing just because
        // history is sparse would be stricter than Reference App's own gate, which
        // exists to catch rapid swings and noisy patches, not thin data.
        val trendEstimate = recentTrendEstimate()
        if (trendEstimate != null && !AnytimeCalibrationPolicy.canAcceptTrendForCalibration(trendEstimate.slopeMmolPerMin)) {
            Log.w(
                TAG,
                "pushReferenceBg($mgdl) rejected — trend not stable " +
                        "(slope=${"%.3f".format(trendEstimate.slopeMmolPerMin)} mmol/L/min)"
            )
            setCalibrationStatus(
                resId = R.string.anytime_calibration_unstable_trend_status,
                fallback = "Calibration unavailable; wait for a stable trend (→)",
            )
            return false
        }
        if (trendEstimate != null && !AnytimeCalibrationPolicy.canAcceptNoiseForCalibration(trendEstimate.noiseMmol)) {
            Log.w(
                TAG,
                "pushReferenceBg($mgdl) rejected — noise too high " +
                        "(noise=${"%.3f".format(trendEstimate.noiseMmol)} mmol/L)"
            )
            setCalibrationStatus(
                resId = R.string.anytime_calibration_noisy_status,
                fallback = "Calibration unavailable; signal noise is too high",
            )
            return false
        }
        pendingFingerstickMgdl = mgdl
        // Official Anytime stores a calibration entered at current glucose id N
        // as an event for the next algorithm sample, N+1.
        pendingFingerstickTargetGlucoseId = lastGlucoseId + 1
        return if (phase == Phase.STREAMING) {
            val ok = writeFrame(
                bytes = inputBgFrame(mgdl),
                tag = "inputBg($mgdl)",
                onWritten = {
                    setCalibrationStatus(
                        resId = R.string.anytime_calibration_sent_status,
                        fallback = "Calibration sent; waiting for sensor",
                    )
                },
                onDropped = {
                    pendingFingerstickMgdl = -1
                    pendingFingerstickTargetGlucoseId = -1
                    setCalibrationStatus(
                        resId = R.string.anytime_calibration_send_failed_status,
                        fallback = "Calibration send failed",
                    )
                },
            )
            if (!ok) {
                pendingFingerstickMgdl = -1
                pendingFingerstickTargetGlucoseId = -1
                setCalibrationStatus(
                    resId = R.string.anytime_calibration_send_failed_status,
                    fallback = "Calibration send failed",
                )
            }
            ok
        } else {
            Log.w(TAG, "pushReferenceBg($mgdl) deferred — not streaming (phase=$phase)")
            pendingFingerstickMgdl = -1
            pendingFingerstickTargetGlucoseId = -1
            setCalibrationStatus(
                resId = R.string.anytime_calibration_not_streaming_status,
                fallback = "Calibration unavailable while sensor is not streaming",
            )
            false
        }
    }

    override fun getReferenceCalibrationRecords(): List<AnytimeReferenceCalibrationRecord> =
        referenceCalibrationRecords

    override fun clearSensorCalibration(): Boolean {
        pendingFingerstickMgdl = -1
        pendingFingerstickTargetGlucoseId = -1
        lastReferenceBgMgdlTimes10 = 0
        lastReferenceBgGlucoseId = 0
        lastReferenceAppliedGlucoseId = 0
        referenceCalibrationRecords = emptyList()
        setCalibrationStatus(
            resId = R.string.all_calibrations_cleared,
            fallback = "All calibrations cleared",
            clearAfterGlucoseId = if (lastGlucoseId >= 0) lastGlucoseId + 1 else 0,
        )
        persistAlgorithmState()
        Log.i(TAG, "Anytime reference calibrations cleared")
        return true
    }


    override fun softDisconnect() {
        Log.i(TAG, "softDisconnect requested")
        if (!ct5EndCycleInternalDisconnect) {
            cancelCt5EndCycleRestart("softDisconnect")
        }
        setPause(true)
        cancelReconnect()
        clearGattCallbacks()
        val gatt = mBluetoothGatt
        phase = Phase.IDLE
        clearGattReferences()
        runCatching { gatt?.disconnect() }
            .onFailure { Log.stack(TAG, "softDisconnect(disconnect)", it) }
        runCatching { gatt?.close() }
            .onFailure { Log.stack(TAG, "softDisconnect(closeGatt)", it) }
        runCatching { close() }
            .onFailure { Log.stack(TAG, "softDisconnect(close)", it) }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun softReconnect() {
        Log.i(TAG, "softReconnect requested")
        synchronized(this) {
            if (isRetired) return
            setPause(false)
        }
        if (!ct5EndCycleInternalReconnect) {
            cancelCt5EndCycleRestart("softReconnect")
        }
        cancelReconnect()
        clearGattCallbacks()
        val gatt = mBluetoothGatt
        phase = Phase.IDLE
        clearGattReferences()
        runCatching { gatt?.disconnect() }
            .onFailure { Log.stack(TAG, "softReconnect(disconnect)", it) }
        runCatching { gatt?.close() }
            .onFailure { Log.stack(TAG, "softReconnect(closeGatt)", it) }
        runCatching { close() }
            .onFailure { Log.stack(TAG, "softReconnect(close)", it) }
        handler.postDelayed({
            if (!stop) connectDevice(0)
        }, SOFT_RECONNECT_SETTLE_MS)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun onBluetoothAdapterUnavailable() {
        cancelReconnect()
        clearGattCallbacks()
        phase = Phase.IDLE
        clearGattReferences()
        constatstatusstr = Applic.getContext().getString(tk.glucodata.R.string.status_bluetooth_off)
        UiRefreshBus.requestStatusRefresh()
    }

    override fun terminateManagedSensor(wipeData: Boolean) {
        Log.i(TAG, "terminateManagedSensor requested wipeData=$wipeData")
        retireCallback()
        cancelCt5EndCycleRestart("terminateManagedSensor")
        cancelReconnect()
        clearGattCallbacks()
        val gatt = mBluetoothGatt
        phase = Phase.IDLE
        clearGattReferences()
        runCatching { gatt?.disconnect() }
            .onFailure { Log.stack(TAG, "terminateManagedSensor(disconnect)", it) }
        runCatching { gatt?.close() }
            .onFailure { Log.stack(TAG, "terminateManagedSensor(closeGatt)", it) }
        // The native directory basename can be a 12-character MAC. The older
        // finishfromSensorptr lookup assumes a 16-character directory name.
        runCatching { Natives.setSensorRemovedByFullName(SerialNumber, true) }
            .onFailure { Log.stack(TAG, "terminateManagedSensor(setSensorRemovedByFullName)", it) }
        dataptr = 0L
        runCatching { close() }
            .onFailure { Log.stack(TAG, "terminateManagedSensor(close)", it) }
        if (wipeData) {
            Applic.app?.let { ctx ->
                runCatching { AnytimeRegistry.removeSensor(ctx, SerialNumber) }
                    .onFailure { Log.stack(TAG, "terminateManagedSensor(removeSensor)", it) }
            }
        }
        UiRefreshBus.requestStatusRefresh()
    }

    override fun requestTransmitterReset(): Boolean {
        if (phase != Phase.STREAMING && phase != Phase.HANDSHAKING) return false
        return writeFrame(resetFrame(), "reset(user)")
    }

    private fun hasCt5EndCycleIdentity(): Boolean =
        ct5RandomB?.size == 4 &&
                ct5TempId.length == 4 &&
                ct5TempId.toByteArray(Charsets.US_ASCII).size == 4

    private fun canEndCt5Cycle(): Boolean =
        isCt5() &&
                (phase == Phase.STREAMING || phase == Phase.HANDSHAKING) &&
                hasCt5EndCycleIdentity()

    // Keep the action visible while a CT5 is connected. Recovery credentials can
    // outlive the active record specifically so delete/re-add cannot hide it.
    override fun supportsResetAction(): Boolean = isCt5()

    private fun failCt5EndCycle(reason: String) {
        Log.e(TAG, "CT5 end-cycle failed ($reason); preserving the existing session")
        ct5EndCycleRestartPending = false
        ct5EndCycleWriteConfirmed = false
        ct5EndCycleAccepted = false
        ct5EndCycleBindProbePending = false
        ct5EndCycleVariantIndex = 0
        ct5EndCycleReRegisterInFlight = false
        ct5EndCycleReRegisterDone = false
        ct5EndCycleSsnInFlight = false
        constatstatusstr = Applic.app?.getString(R.string.anytime_status_end_cycle_failed) ?: "End cycle failed"
        UiRefreshBus.requestStatusRefresh()
    }

    /**
     * After an unbind the transmitter never acknowledged, ask it whether it is
     * still bound. `{0x11, 0x55, 0xAA, 0x10}` only reads the bind flag, so this
     * cannot end a cycle that is still running — and its answer is the only
     * evidence we have that separates "command ignored" from "command obeyed
     * silently". Losing the answer leaves us exactly where the timeout did, so
     * every failure path here falls through to the original outcome.
     */
    private fun sendCt5EndCycleBindProbe() {
        ct5EndCycleBindProbePending = true
        Log.w(
            TAG,
            "CT5 authenticated unbind was not acknowledged; asking the transmitter for its bind state"
        )
        val written = writeFrame(
            bytes = AnytimeFrames.Builders.ct5BindStateQuery(),
            tag = "ct5-endCycle-bindState",
            expectResponse = true,
            onDropped = { failCt5EndCycle("bind-state probe dropped after unacknowledged unbind") },
        )
        if (!written) failCt5EndCycle("bind-state probe could not be queued after unacknowledged unbind")
    }

    /**
     * Unbind frames to try, in order, each confirmed against the transmitter's
     * own bind flag before the next is attempted.
     *
     * The authenticated CT5 frame is the vendor's call path and stays first.
     * The other two are the SDK's own frames for families whose commands this
     * firmware has already been observed to answer — it replies to the CT2.5
     * `lowPower` (`0F 55 AA 0E`) and to the CT2.5 `reset` we use as the bind
     * probe (`11 55 AA 10`) — so they are worth asking before concluding that
     * the transmitter cannot be unbound at all. None of them writes
     * calibration or any other durable setting.
     */
    private fun ct5EndCycleVariants(): List<Pair<String, ByteArray>> = listOf(
        "ct5-endCycle-unbind(user)" to unbindFrame(),
        "ct5-endCycle-unbindCt2_5" to AnytimeFrames.Builders.unbindSummed(),
        "ct5-endCycle-unbindGeneric" to AnytimeFrames.Builders.unbindGeneric(),
    )

    /**
     * Last resort before giving up: re-register the temporary id the unbind
     * authenticates with, then try the frames again.
     *
     * `ct5TempId` is generated and persisted in `handleCt5CheckResponse`, at the
     * moment it is invented — before `setParameters` has carried it to the
     * transmitter. A bind interrupted between `setID` and `setParameters` leaves
     * us authenticating forever with an id the transmitter never received, and
     * `checkID` keeps passing regardless because it only proves randomB.
     * Re-sending `setParameters` closes that gap, and its 0x38 answer is the
     * only positive confirmation the transmitter ever gives that it holds this
     * id.
     *
     * K/R are the sensor's own QR values — the same ones written at bind time —
     * so this re-states the existing calibration rather than changing it.
     */
    private fun sendCt5EndCycleReRegister(refusedTag: String) {
        val calibration = qr?.takeIf { it.hasTransmitterKr }
        val key = ct5CipherKey
        if (key !in 0..255) {
            failCt5EndCycle(
                "transmitter still bound after $refusedTag, and the temporary id cannot be " +
                        "re-registered without a session cipher"
            )
            return
        }
        // No stored K/R suggests a bind that was interrupted before setParameters
        // (older builds stalled there on an undecodable SSN), leaving the
        // transmitter without our id. Ask the transmitter for its own SSN and try
        // again; its answer, or the CT5 default, supplies the K/R.
        if (calibration == null) {
            if (ct5EndCycleSsnInFlight) {
                failCt5EndCycle(
                    "transmitter still bound after $refusedTag, and it returned no usable " +
                            "calibration, so the temporary id cannot be re-registered"
                )
                return
            }
            ct5EndCycleSsnInFlight = true
            Log.w(
                TAG,
                "CT5 refused every unbind frame and no K/R is stored — asking the transmitter " +
                        "for its SSN so the temporary id can be re-registered"
            )
            val sent = writeFrame(
                bytes = AnytimeFrames.Builders.ct5QuerySsn(),
                tag = "ct5-endCycle-querySSN",
                expectResponse = true,
                onDropped = { failCt5EndCycle("SSN query dropped during end cycle") },
            )
            if (!sent) failCt5EndCycle("SSN query could not be queued during end cycle")
            return
        }
        ct5EndCycleSsnInFlight = false
        ct5EndCycleReRegisterInFlight = true
        ct5EndCycleReRegisterDone = true
        Log.w(
            TAG,
            "CT5 refused every unbind frame; re-registering temporary id '$ct5TempId' " +
                    "(K=${calibration.k} R=${calibration.r}) before a final attempt"
        )
        val written = writeFrame(
            bytes = AnytimeFrames.Builders.ct5SetParameters(calibration.k, calibration.r, key, ct5TempId),
            tag = "ct5-endCycle-reRegisterId",
            expectResponse = true,
            onDropped = { failCt5EndCycle("temporary id re-registration dropped") },
        )
        if (!written) failCt5EndCycle("temporary id re-registration could not be queued")
    }

    private fun sendCt5EndCycleUnbind() {
        val variants = ct5EndCycleVariants()
        val index = ct5EndCycleVariantIndex
        if (index !in variants.indices) {
            failCt5EndCycle("transmitter refused every known unbind frame")
            return
        }
        val (tag, frame) = variants[index]
        val written = writeFrame(
            bytes = frame,
            tag = tag,
            expectResponse = true,
            onWritten = {
                ct5EndCycleWriteConfirmed = true
                Log.i(TAG, "CT5 unbind $tag written (${frame.joinToHex()}); waiting for transmitter acknowledgement")
            },
            onDropped = { failCt5EndCycle("$tag dropped") },
        )
        if (!written) failCt5EndCycle("$tag could not be queued")
    }

    override fun resetSensor(): Boolean {
        if (!isCt5()) return requestTransmitterReset()
        if (!canEndCt5Cycle()) {
            val reason = if (!hasCt5EndCycleIdentity()) "saved identity unavailable" else "phase=$phase"
            Log.w(
                TAG,
                "CT5 end-cycle request ignored — $reason " +
                        "(bound=$bound randomB=${ct5RandomB?.size ?: 0} tempId=${ct5TempId.length})"
            )
            constatstatusstr = if (!hasCt5EndCycleIdentity()) "End cycle identity unavailable" else "End cycle unavailable"
            UiRefreshBus.requestStatusRefresh()
            return false
        }
        val randomB = ct5RandomB ?: return false
        cancelCt5EndCycleRestart("new CT5 end-cycle request")
        ct5EndCycleRestartPending = true
        ct5EndCycleWriteConfirmed = false
        ct5EndCycleAccepted = false
        ct5EndCycleBindProbePending = false
        ct5EndCycleVariantIndex = 0
        ct5EndCycleReRegisterInFlight = false
        ct5EndCycleReRegisterDone = false
        ct5EndCycleSsnInFlight = false
        constatstatusstr = Applic.app?.getString(R.string.anytime_status_ending_cycle) ?: "Ending cycle"
        UiRefreshBus.requestStatusRefresh()
        val written = writeFrame(
            bytes = AnytimeFrames.Builders.ct5CheckId(randomB),
            tag = "ct5-endCycle-checkID(user)",
            expectResponse = true,
            onWritten = {
                Log.i(TAG, "CT5 end-cycle identity check written; waiting for transmitter acknowledgement")
            },
            onDropped = { failCt5EndCycle("identity check dropped") },
        )
        if (!written) {
            failCt5EndCycle("identity check could not be queued")
            return false
        }
        Log.i(TAG, "CT5 end-cycle identity check queued; waiting for GATT write callback")
        return true
    }

    override fun requestUnbind(): Boolean {
        if (isCt5()) return resetSensor()
        if (phase != Phase.STREAMING && phase != Phase.HANDSHAKING) return false
        return writeFrame(
            bytes = unbindFrame(),
            tag = "unbind(user)",
            onWritten = {
                bound = false
                persistAlgorithmState()
                clearCt2ManualBackfillState()
                stopHistoryBackfill()
            },
        )
    }

    override fun isUiEnabled(): Boolean = !stop

    override fun requestHistoryBackfill(): Boolean {
        if (phase != Phase.STREAMING) {
            Log.w(TAG, "requestHistoryBackfill ignored — phase=$phase")
            return false
        }
        if (isCt5()) {
            synchronized(ct5SkippedHistoryIds) { ct5SkippedHistoryIds.clear() }
            ct5GapFailureTracker.clear()
            persistAlgorithmState()
        }
        if (isCt2()) {
            if (historyBackfillActive) {
                Log.d(TAG, "requestHistoryBackfill ignored — backfill already active ($historyBackfillReason)")
                return false
            }
            val stopBeforeId = (lastGlucoseId + 1).coerceAtLeast(1)
            val cached = synchronized(rawAlgorithmWindow) { rawAlgorithmWindow.keys.toHashSet() }
            val totalMissing = countMissingIds(0, stopBeforeId, cached)
            if (totalMissing == 0) {
                Log.i(TAG, "CT2 manual backfill skipped; ids 0..${stopBeforeId - 1} are already cached")
                return true
            }
            clearCt2ManualBackfillState()
            ct2ManualBackfillNextStopBefore = stopBeforeId
            ct2ManualBackfillTotalMissing = totalMissing
            return startNextCt2ManualBackfillChunk()
        }
        val stopBeforeId = (lastGlucoseId + 1).coerceAtLeast(1)
        startHistoryBackfill(
            reason = "user-requested",
            fromId = 0,
            stopBeforeId = stopBeforeId,
        )
        return true
    }

    override fun getCurrentSnapshot(maxAgeMillis: Long): AnytimeCurrentSnapshot? {
        if (lastGlucoseAtMs == 0L) return null
        if (System.currentTimeMillis() - lastGlucoseAtMs > maxAgeMillis) return null
        return AnytimeCurrentSnapshot(
            timeMillis = lastGlucoseAtMs,
            glucoseValue = if (Applic.unit == 1) {
                lastGlucoseMgdlTimes10 * MGDL_TO_MMOLL / 10f
            } else {
                lastGlucoseMgdlTimes10 / 10f
            },
            rawValue = if (lastRawMgdl.isNaN()) {
                lastIwNa
            } else if (Applic.unit == 1) {
                lastRawMgdl * MGDL_TO_MMOLL
            } else {
                lastRawMgdl
            },
            rate = Float.NaN,
            sensorGen = SENSOR_GEN,
        )
    }

    override fun getStartTimeMs(): Long = sensorStartAtMs
    override fun getOfficialEndMs(): Long = when {
        sensorStartAtMs <= 0L || isCt5() -> 0L
        else -> sensorStartAtMs + effectiveLifetimeDays() * 24L * 60L * 60L * 1000L
    }
    override fun getExpectedEndMs(): Long = when {
        sensorStartAtMs <= 0L || !isCt5() -> 0L
        else -> sensorStartAtMs +
            familyEntry.endNumber.toLong() * profile.readingIntervalMinutes * 60_000L
    }
    override fun isSensorExpired(): Boolean {
        val end = getOfficialEndMs()
        return end > 0L && System.currentTimeMillis() > end
    }
    override fun getSensorRemainingHours(): Int {
        val end = if (isCt5()) getExpectedEndMs() else getOfficialEndMs()
        if (end <= 0L) return -1
        val ms = end - System.currentTimeMillis()
        // Past CT5's rated horizon the real end is unknown. Do not call a live
        // transmitter expired or imply that zero hours remain.
        if (ms <= 0L) return if (isCt5()) -1 else 0
        return (ms / 3_600_000L).toInt()
    }
    override fun getSensorAgeHours(): Int {
        if (sensorStartAtMs <= 0L) return -1
        return ((System.currentTimeMillis() - sensorStartAtMs) / 3_600_000L).toInt()
    }
    override fun getReadingIntervalMinutes(): Int = profile.readingIntervalMinutes

    override val vendorFirmwareVersion: String get() = transmitterVersion
    override val vendorModelName: String get() = familyEntry.family.displayName

    override val batteryMillivolts: Int get() = (lastBatteryVolts * 1000f).toInt()
    override val batteryPercent: Int
        get() = if (isCt2()) lastCt2BatteryPercent else AnytimeFrames.batteryPercent(lastBatteryVolts, profile.lowBatteryVolts)

    override fun matchesManagedSensorId(sensorId: String?): Boolean =
        AnytimeConstants.matchesCanonicalOrKnownNativeAlias(sensorId, SerialNumber)

    override fun hasNativeSensorBacking(): Boolean = true

    override fun shouldUseNativeHistorySync(): Boolean = false

    private fun warmingUpStatus(): String {
        val context = Applic.app
        val remainingMs = warmupRemainingMs()
        if (context == null) return "Warming up"
        return if (remainingMs > 0L) {
            val minutes = ((remainingMs + 59_999L) / 60_000L).toInt()
            context.getString(R.string.anytime_status_warming_up_remaining, minutes)
        } else {
            context.getString(R.string.anytime_status_warming_up)
        }
    }

    private fun historyProgressStatus(): String {
        if (isCt2() && historyBackfillReason.startsWith("user-requested") && ct2ManualBackfillTotalMissing > 0) {
            val done = ct2ManualBackfillChecked.coerceIn(0, ct2ManualBackfillTotalMissing)
            return ManagedSensorStatusText.get(
                R.string.anytime_status_fetching_history,
                "Fetching history $done/$ct2ManualBackfillTotalMissing",
                done,
                ct2ManualBackfillTotalMissing,
            )
        }
        val next = nextBackfillIdSkippingCached((historyLastPulledId + 1).coerceAtLeast(0))
        val stopExclusive = when {
            historyStopBeforeId != Int.MAX_VALUE -> historyStopBeforeId
            lastGlucoseId >= 0 -> lastGlucoseId + 1
            else -> familyEntry.endNumber
        }.coerceAtLeast(1)
        val done = next.coerceIn(0, stopExclusive)
        return ManagedSensorStatusText.get(
            R.string.anytime_status_fetching_history,
            "Fetching history $done/$stopExclusive",
            done,
            stopExclusive,
        )
    }

    private fun latestTelemetryStatus(): String {
        val r = lastAlgorithmResult
        val iw = r?.iwNa?.takeIf { it.isFinite() && it > 0f }
            ?: lastIwNa.takeIf { it.isFinite() && it > 0f }
        val ib = r?.ibNa?.takeIf { it.isFinite() && it > 0f }
            ?: lastIbNa.takeIf { it.isFinite() && it > 0f }
        val temperature = r?.temperatureC?.takeIf { it.isFinite() && it > -20f && it < 80f && it != 0f }
            ?: lastTemperatureC.takeIf { it.isFinite() && it > -20f && it < 80f && it != 0f }
        val parts = ArrayList<String>(3)
        if (iw != null) parts += String.format(Locale.getDefault(), "Iw %.2f nA", iw)
        if (ib != null) parts += String.format(Locale.getDefault(), "Ib %.2f nA", ib)
        if (temperature != null) parts += String.format(Locale.getDefault(), "T %.1f°C", temperature)
        val ce = r?.ceVoltageMv?.takeIf { it != Int.MIN_VALUE } ?: lastCeVoltageMv.takeIf { it != Int.MIN_VALUE }
        if (ce != null) parts += String.format(Locale.getDefault(), "CE %d mV", ce)
        val battery = r?.bVoltageMv?.takeIf { it != Int.MIN_VALUE } ?: lastBatteryRaw.takeIf { it != Int.MIN_VALUE }
        // Raw, deliberately unscaled — see AnytimeComputedRecord.batteryRaw.
        if (battery != null) parts += String.format(Locale.getDefault(), "Batt %d", battery)
        return parts.joinToString(" · ")
    }

    override fun getDetailedBleStatus(): String {
        val base = if (stop) {
            ManagedSensorStatusText.get(R.string.sensor_status_paused, "Paused")
        } else when (phase) {
            Phase.IDLE -> ManagedSensorStatusText.get(R.string.sensor_status_idle, "Idle")
            Phase.CONNECTING -> ManagedSensorStatusText.get(R.string.sensor_status_connecting, "Connecting")
            Phase.DISCOVERING -> ManagedSensorStatusText.get(R.string.sensor_status_discovering, "Discovering")
            Phase.HANDSHAKING -> ManagedSensorStatusText.get(R.string.sensor_status_handshaking, "Handshaking")
            Phase.STREAMING -> if (isWarmingUp()) {
                warmingUpStatus()
            } else if (historyBackfillActive) {
                historyProgressStatus()
            } else ManagedSensorStatusText.get(R.string.status_connected, "Connected")
        }
        val calibrationStatus = visibleCalibrationStatus()
        return if (calibrationStatus.isBlank()) base else "$base - $calibrationStatus"
    }

    override fun getSensorDetailTelemetry(): String = latestTelemetryStatus()

    override fun integratesUserCalibration(isRawMode: Boolean): Boolean = !isRawMode

    /**
     * Unlike SibionicsBleManager, Anytime has no local DSP state that a new
     * calibration point could invalidate: applyUserCalibration() re-queries
     * CalibrationAccess on every commitReading() call, so a fresh point takes
     * effect on the next reading with no replay needed. This just keeps
     * calibrationRevision current for bookkeeping/parity with the interface.
     */
    override fun onUserCalibrationRevisionChanged(revision: Long) {
        calibrationRevision = revision
    }

    /**
     * Format the rich algorithm-internal state for a debug pane. Returns null if
     * we have no readings yet or are running on the linear-fallback path (where
     * none of the diagnostic fields are populated).
     */
    fun getAlgorithmDiagnostics(): String? {
        val r = lastAlgorithmResult ?: return null
        if (r.source == AnytimeAlgorithm.Source.LINEAR) {
            return "Linear fallback · K=${qr?.k ?: 0f} R=${qr?.r ?: 0f}\n" +
                    "Iw=${"%.2f".format(r.iwNa)} nA · Ib=${"%.2f".format(r.ibNa)} nA · T=${"%.1f".format(r.temperatureC)}°C"
        }
        if (r.source == AnytimeAlgorithm.Source.MODEL) {
            return "Reference App model (no native .so) · K0=${qr?.k ?: 0f} R=${qr?.r ?: 0f}\n" +
                    "Iw=${"%.2f".format(r.iwNa)} nA · Ib=${"%.2f".format(r.ibNa)} nA · T=${"%.1f".format(r.temperatureC)}°C"
        }
        if (r.source == AnytimeAlgorithm.Source.NATIVE_PORT) {
            return "CT3 native port (no vendor .so) · K0=${"%.3f".format(qr?.k ?: 0f)} R=${"%.3f".format(qr?.r ?: 0f)}\n" +
                    "Iw=${"%.2f".format(r.iwNa)} nA · Ib=${"%.2f".format(r.ibNa)} nA · T=${"%.1f".format(r.temperatureC)}°C\n" +
                    "Trend=${r.trend} Err=${r.errorCode} Warn=${r.warnCode}"
        }
        val voltagesLine = if (r.weVoltageMv != Int.MIN_VALUE) {
            "WE=${r.weVoltageMv}mV BE=${r.beVoltageMv}mV RE=${r.reVoltageMv}mV CE=${r.ceVoltageMv}mV B=${r.bVoltageMv}mV"
        } else ""
        val iirLine = if (!r.iw30Iir.isNaN() || !r.iw48Iir.isNaN()) {
            "Iw30IIR=${"%.2f".format(r.iw30Iir)} Iw48IIR=${"%.2f".format(r.iw48Iir)}"
        } else ""
        val kLine = if (!r.kBase.isNaN() || !r.kAuto.isNaN()) {
            "K_BASE=${"%.3f".format(r.kBase)} K_AUTO=${"%.3f".format(r.kAuto)} sens=${"%.3f".format(r.sensitivityCoefficient)}"
        } else ""
        return listOf(
            "Vendor algorithm",
            "Iw=${"%.2f".format(r.iwNa)} nA · Ib=${"%.2f".format(r.ibNa)} nA · T=${"%.1f".format(r.temperatureC)}°C",
            voltagesLine,
            iirLine,
            kLine,
            "Trend=${r.trend} Err=${r.errorCode} Warn=${r.warnCode}",
        ).filter { it.isNotBlank() }.joinToString("\n")
    }
}

// ---- Local helpers ----

private fun ByteArray.joinToHex(): String =
    joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
