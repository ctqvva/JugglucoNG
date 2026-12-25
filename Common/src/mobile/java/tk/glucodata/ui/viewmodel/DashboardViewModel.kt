package tk.glucodata.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import tk.glucodata.Natives
import tk.glucodata.UiRefreshBus
import tk.glucodata.Applic
import tk.glucodata.BatteryTrace
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DataSmoothing
import tk.glucodata.MultiSensorSelection
import tk.glucodata.Notify
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.data.PreviousSensors
import tk.glucodata.data.previousSeries
import tk.glucodata.data.GlucoseRepository
import tk.glucodata.data.HistorySync
import tk.glucodata.data.journal.AapsJournalImport
import tk.glucodata.data.journal.JournalDashboardVisibility
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryInput
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalFood
import tk.glucodata.data.journal.JournalFoodInput
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.journal.JournalInsulinPresetInput
import tk.glucodata.data.journal.JournalHumanProfile
import tk.glucodata.data.prediction.DoseTarget
import tk.glucodata.data.prediction.PredictionModelProfile
import tk.glucodata.data.prediction.PredictionModelProfileStore
import tk.glucodata.data.prediction.StateDoseHintCalculator
import tk.glucodata.ui.PeerCurrentReading
import tk.glucodata.ui.SecondarySensorDisplay
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.util.inDisplayUnit
import tk.glucodata.data.journal.JournalRepository
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.CustomAlertRepository
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.ManagedSensorStatusPolicy
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.aidex.native.protocol.AiDexWearProfile
import tk.glucodata.ui.util.resolveDashboardSensorStatus
import kotlin.math.roundToInt

internal object DashboardHistoryCollectionPolicy {
    fun shouldCoalesceEmission(
        mode: DashboardViewModel.CollectionMode,
        hasSeenHistoryEmission: Boolean,
    ): Boolean = mode == DashboardViewModel.CollectionMode.DASHBOARD && hasSeenHistoryEmission

    /**
     * Whether the current sensor's stored history is behind enough to ask native
     * for a re-sync — the pure core of `shouldRequestHistoryRecovery`.
     *
     * Every argument describes **the current sensor**. That is not a detail: the
     * caller used to pass the dashboard's drawn history, which is now merged
     * across sensors, and a retired sensor's newer rows would answer this
     * question on the live sensor's behalf — reporting it up to date while it sat
     * silent, so no re-sync was ever requested.
     *
     * @param requiredStartMs history must reach back at least this far; 0 means
     *   no coverage requirement (a new sensor legitimately has no old rows).
     * @param currentSnapshotTimeMs the live reading's time, or 0 when there is
     *   none to compare against.
     * @param snapshotIsSameSensor whether that live reading is this sensor's. A
     *   reading from another sensor says nothing about this one's staleness.
     */
    fun shouldRequestHistoryRecovery(
        requiredStartMs: Long,
        oldestStoredMs: Long?,
        latestStoredMs: Long?,
        currentSnapshotTimeMs: Long,
        snapshotIsSameSensor: Boolean,
        coverageToleranceMs: Long,
        tailToleranceMs: Long
    ): Boolean {
        if (oldestStoredMs == null || latestStoredMs == null) return true
        if (requiredStartMs > 0L && oldestStoredMs > (requiredStartMs + coverageToleranceMs)) return true
        if (currentSnapshotTimeMs <= 0L || !snapshotIsSameSensor) return false
        return currentSnapshotTimeMs > (latestStoredMs + tailToleranceMs)
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DashboardViewModel(
    private val glucoseRepository: GlucoseRepository = GlucoseRepository(),
    private val journalRepository: JournalRepository = JournalRepository(),
    private val historyRepository: tk.glucodata.data.HistoryRepository = tk.glucodata.data.HistoryRepository()
) : ViewModel() {
    private data class HistoryEdgeSignature(
        val size: Int,
        val firstTimestamp: Long,
        val lastTimestamp: Long,
        val sampleHash: Int,
        val lastValueBits: Int,
        val lastRawBits: Int,
        val lastSerial: String?,
        /**
         * How many points carry a credible interval, plus the newest one's
         * bounds.
         *
         * Without this the cache is blind to uncertainty: a reading and its
         * interval arrive in separate emissions, the second differs only in
         * the band, the signature is unchanged, and the cached band-less list
         * is returned — so the ribbon permanently stopped short of the live
         * edge. Cheap to compute and it makes the cache key describe
         * everything the chart actually draws.
         */
        val uncertaintyCount: Int,
        val lastUncertaintyBits: Long,
        val recordedDisplayHash: Int,
        val selectionRevision: Long = -1L,
    )

    private data class DashboardHistoryCacheKey(
        val signature: HistoryEdgeSignature,
        val unit: String
    )

    private data class MultiSensorHistoryQueryConfig(
        val unit: String,
        val primarySensorId: String?,
        val selectedSensorIds: List<String>,
        val sensorViewModes: Map<String, Int>
    )

    private data class SelectedSensorHistory(
        val selectedSensorIds: List<String>,
        val unit: String,
        val points: List<tk.glucodata.ui.GlucosePoint>
    ) {
        companion object {
            val EMPTY = SelectedSensorHistory(emptyList(), "", emptyList())
        }
    }

    private companion object {
        const val TARGET_RANGE_DEFAULTS_MIGRATION_KEY = "target_range_defaults_v2"
        const val UI_RECOVERY_SYNC_MIN_INTERVAL_MS = 30_000L

        /**
         * How far back [currentSensorTail] reaches.
         *
         * Long enough for the trend regression, the Δ interval and the recovery
         * check to have their inputs even after a gap, and short enough that it
         * stays a handful of rows rather than a second scan of the store.
         */
        const val CURRENT_SENSOR_TAIL_WINDOW_MS = 6L * 60L * 60L * 1000L
        const val DASHBOARD_HISTORY_COALESCE_MS = 300L
        /** The viewport assumed before the chart reports one; TimeRange.H3, the default. */
        const val INITIAL_CHART_VIEWPORT_MS = 3L * 60L * 60L * 1000L
        // Drivers request a data refresh per delivered batch, and dowithglucose
        // requests one per non-main-sensor reading, so with three sensors these
        // arrive far faster than the dashboard can usefully redraw. Matches the
        // 1 s gate GlucoseUpdateBroadcaster already applies to the same signal.
        private const val DASHBOARD_DATA_REFRESH_COALESCE_MS = 1_000L
        const val HISTORY_RECOVERY_TOLERANCE_MS = 5L * 60L * 1000L
        const val HISTORY_RECOVERY_TAIL_TOLERANCE_MS = 2L * 60L * 1000L
        const val JOURNAL_DOSE_CALCULATOR_KEY = "dashboard_journal_dose_calculator_enabled"
        const val JOURNAL_NAVIGATION_TAB_KEY = "dashboard_journal_navigation_tab_enabled"
        const val SENSOR_SETUP_SKIPPED_KEY = "dashboard_sensor_setup_skipped"
        const val JOURNAL_FOOD_MACROS_KEY = "dashboard_journal_food_macros_enabled"
        const val JOURNAL_FOOD_LIBRARY_KEY = "dashboard_journal_food_library_enabled"
        const val JOURNAL_INSULIN_LIBRARY_KEY = "dashboard_journal_insulin_library_enabled"
        const val JOURNAL_FOOD_ONLINE_KEY = "dashboard_journal_food_online_enabled"
        const val JOURNAL_EIOB_DISPLAY_KEY = "dashboard_journal_eiob_display_enabled"
        const val JOURNAL_QUICKADD_ALWAYS_NOW_KEY = "dashboard_journal_quickadd_always_now"
        const val JOURNAL_CHART_SHORTCUT_KEY = "journal_chart_marker_shortcut"
        const val JOURNAL_DASHBOARD_QUICKADD_KEY = "dashboard_journal_quickadd_button"
        const val GLUCOSE_RANGE_COLORS_KEY = "glucose_value_range_colors_enabled"
        const val ARROW_FORECAST_COLORS_KEY = "glucose_arrow_forecast_colors_enabled"
        const val CHART_RANGE_COLORS_KEY = "glucose_chart_range_colors_enabled"
        const val APP_CHART_RANGE_COLORS_KEY = "glucose_app_chart_range_colors_enabled"
        const val DASHBOARD_SHOW_DELTA_KEY = tk.glucodata.DisplayDeltaSource.DASHBOARD_ENABLED
        const val DASHBOARD_ROWS_SHOW_DELTA_KEY = "dashboard_rows_show_delta"
        const val DASHBOARD_SHOW_READING_AGE_KEY = "dashboard_show_reading_age"
        const val HEART_RATE_CHART_VIEW_KEY = "dashboard_chart_heart_rate_view"
        const val HEART_RATE_CHART_LAST_VIEW_KEY = "dashboard_chart_heart_rate_last_view"
        const val DELTA_INTERVAL_KEY = "delta_interval_minutes"
        const val PREDICTION_CARB_RATIO_KEY = tk.glucodata.settings.KEY_PREDICTION_CARB_RATIO
        const val PREDICTION_INSULIN_SENSITIVITY_KEY = tk.glucodata.settings.KEY_PREDICTION_INSULIN_SENSITIVITY
        const val PREDICTION_HORIZON_MINUTES_KEY = tk.glucodata.settings.KEY_PREDICTION_HORIZON
        const val PREDICTION_NOTIFICATION_CHART_KEY = "dashboard_prediction_notification_chart_enabled"
        const val PREDICTION_DOSE_TARGET_KEY = "dashboard_prediction_dose_target_mgdl"
        const val STATE_DOSE_HINT_KEY = "dashboard_state_dose_hint_enabled"
        const val STATE_DOSE_HINT_HORIZON_KEY = "dashboard_state_dose_hint_horizon_minutes"
        const val STATE_DOSE_HINT_PROFILE_NOTICE_KEY = "dashboard_state_dose_hint_profile_notice_ack"
        const val STATE_DOSE_HINT_IN_RANGE_KEY = "dashboard_state_dose_hint_in_range_enabled"
        const val PREDICTION_CARB_RATIO_DEFAULT = tk.glucodata.settings.DEFAULT_PREDICTION_CARB_RATIO_G_PER_U
        const val PREDICTION_INSULIN_SENSITIVITY_DEFAULT =
            tk.glucodata.settings.DEFAULT_PREDICTION_INSULIN_SENSITIVITY_MGDL_PER_U
        const val PREDICTION_CARB_ABSORPTION_DEFAULT =
            tk.glucodata.settings.DEFAULT_PREDICTION_CARB_ABSORPTION_G_PER_H
        const val PREDICTION_HORIZON_MINUTES_DEFAULT = tk.glucodata.settings.DEFAULT_PREDICTION_HORIZON_MINUTES

        private val processUiRecoveryLock = Any()
        private val processHistoryRecoveryLock = Any()
        private val processDashboardHistoryCacheLock = Any()

        @Volatile
        private var processLastUiRecoverySyncAtMs = 0L
        @Volatile
        private var processLastHistoryRecoverySyncAtMs = 0L
        @Volatile
        private var processLastHistoryRecoverySerial: String? = null
        @Volatile
        private var processDashboardHistoryCacheKey: DashboardHistoryCacheKey? = null
        @Volatile
        private var processDashboardHistoryCacheValue: List<GlucosePoint> = emptyList()
    }

    enum class CollectionMode {
        INACTIVE,
        DASHBOARD,
        FULL_HISTORY
    }

    private val _currentGlucose = MutableStateFlow("---")
    val currentGlucose = _currentGlucose.asStateFlow()

    @Volatile
    private var lastUiRecoverySyncAtMs = 0L
    @Volatile
    private var lastHistoryRecoverySyncAtMs = 0L
    @Volatile
    private var lastHistoryRecoverySerial: String? = null

    private val _isLoading = MutableStateFlow(true)
    val isLoading = _isLoading.asStateFlow()

    private val _currentRate = MutableStateFlow(0f)
    val currentRate = _currentRate.asStateFlow()

    private val _sensorName = MutableStateFlow("")
    val sensorName = _sensorName.asStateFlow()

    private val _activeSensorList = MutableStateFlow<List<String>>(emptyList())
    val activeSensorList = _activeSensorList.asStateFlow()
    private val _availableSensorIds = MutableStateFlow<List<String>>(emptyList())
    val availableSensorIds = _availableSensorIds.asStateFlow()

    private val _sensorStatus = MutableStateFlow("")
    val sensorStatus = _sensorStatus.asStateFlow()

    private val _daysRemaining = MutableStateFlow("")
    val daysRemaining = _daysRemaining.asStateFlow()

    private val _sensorProgress = MutableStateFlow(0f)
    val sensorProgress = _sensorProgress.asStateFlow()

    private val _xDripBroadcastEnabled = MutableStateFlow(false)
    val xDripBroadcastEnabled = _xDripBroadcastEnabled.asStateFlow()

    private val _patchedLibreBroadcastEnabled = MutableStateFlow(false)
    val patchedLibreBroadcastEnabled = _patchedLibreBroadcastEnabled.asStateFlow()

    private val _glucodataBroadcastEnabled = MutableStateFlow(false)
    val glucodataBroadcastEnabled = _glucodataBroadcastEnabled.asStateFlow()

    private val _xdripFollowerEnabled = MutableStateFlow(false)
    val xdripFollowerEnabled = _xdripFollowerEnabled.asStateFlow()

    private val _broadcastComputedTrend = MutableStateFlow(false)
    val broadcastComputedTrend = _broadcastComputedTrend.asStateFlow()

    private val _xdripReportAsLibre2 = MutableStateFlow(false)
    val xdripReportAsLibre2 = _xdripReportAsLibre2.asStateFlow()

    /**
     * The chart's line: every sensor that covers the visible window, merged.
     *
     * Not the same list as [currentSensorTail], and the difference is the whole
     * point — see that property.
     */
    data class LoadedHistory(val points: List<GlucosePoint>, val selectionRevision: Long)

    private val historySelectionRevision = MutableStateFlow(-1L)
    private val _glucoseHistory = MutableStateFlow(LoadedHistory(emptyList(), -1L))
    val glucoseHistory = _glucoseHistory.asStateFlow()

    /**
     * The current sensor's own recent readings, never merged with any other.
     *
     * Deliberately not a UI input. The one thing that needs it is the native
     * history-recovery check: it asks "is this sensor behind?", and the merged
     * list the dashboard draws can answer with a *different* sensor's newer
     * reading, so a live sensor that has gone quiet looks up to date and no
     * re-sync is requested.
     *
     * Everything the user sees — rows, hero, trend, Δ, prediction — reads
     * [glucoseHistory], as it always has. Repointing those at this list changed
     * which reading each row showed and how often the list identity churned, and
     * regressed both. If you are about to wire a visible surface to this, that is
     * the reason not to.
     */
    private val _currentSensorTail = MutableStateFlow<List<tk.glucodata.ui.GlucosePoint>>(emptyList())

    private val _multiSensorDisplay =
        MutableStateFlow(tk.glucodata.ui.MultiSensorDisplayData.EMPTY)
    val multiSensorDisplay = _multiSensorDisplay.asStateFlow()

    /**
     * Who is the main sensor, minute by minute, over the chart's history window.
     *
     * The chart draws what this says. See [tk.glucodata.chart.MainSensorOwnership]
     * for the rule; this only keeps it current with the record and the selected
     * primary.
     */
    private val _mainSensorOwnership = MutableStateFlow(tk.glucodata.chart.MainSensorOwnership.NONE)
    val mainSensorOwnership = _mainSensorOwnership.asStateFlow()

    private suspend fun refreshMainSensorOwnership(tailStartMs: Long, olderWindow: LongRange?) {
        _mainSensorOwnership.value = historyRepository.mainSensorOwnership(
            startTime = tailStartMs,
            olderWindow = olderWindow,
        )
    }

    // Raw (display-unit) selected sensor history kept separate from view-mode resolution so
    // the display data rebuilds when a peer's auto/raw mode changes natively,
    // without re-querying Room.
    private val _multiSensorRawHistory = MutableStateFlow(SelectedSensorHistory.EMPTY)

    private val _peerCurrentReadings = MutableStateFlow<List<PeerCurrentReading>>(emptyList())
    val peerCurrentReadings = _peerCurrentReadings.asStateFlow()

    private val _selectedSensorIds = MutableStateFlow<List<String>>(emptyList())
    val selectedSensorIds = _selectedSensorIds.asStateFlow()

    private val _sensorViewModes = MutableStateFlow<Map<String, Int>>(emptyMap())
    val sensorViewModes = _sensorViewModes.asStateFlow()

    /**
     * The oldest and newest stored reading and the row count, across every
     * sensor. What [glucoseHistory] used to be read end to end to learn — how
     * far the chart may pan, what "latest" is, how far back a range selector
     * reaches — now comes from here, and [glucoseHistory] holds only the
     * stretches on screen.
     */
    private val _timelineExtents = MutableStateFlow<tk.glucodata.data.TimelineExtents?>(null)
    val timelineExtents = _timelineExtents.asStateFlow()

    /**
     * The stretch of the timeline the chart has asked for, via
     * [onChartViewportChanged]; null until the chart has said where it is
     * looking. See [TimelineWindowPolicy] for how it is sized.
     */
    private val _chartWindow = MutableStateFlow<TimelineWindow?>(null)

    /** Where the always-loaded live tail starts; re-anchored as the clock moves on. */
    private val _liveTailStart = MutableStateFlow(TimelineWindowPolicy.liveTailStart(System.currentTimeMillis()))

    /**
     * The current sensor's newest reading in display units, for surfaces that
     * prefill from "the latest reading" of the sensor being calibrated. Not the
     * merged timeline's newest point, which may be another sensor's.
     */
    private val _currentSensorLatestReading = MutableStateFlow<tk.glucodata.ui.GlucosePoint?>(null)
    val currentSensorLatestReading = _currentSensorLatestReading.asStateFlow()

    private val _unit = MutableStateFlow("mg/dL")
    val unit = _unit.asStateFlow()

    internal data class PreviousSensorHistoryState(
        val unit: String,
        val points: List<GlucosePoint>,
        val viewMode: Int,
    )

    internal fun previousSensorHistory(id: String) = combine(
        historyRepository.previousSensorHistory(id),
        _unit,
        // Resolve once per collection, not per Room or unit update. Native sensors
        // can require a UI snapshot, so this must stay upstream of flowOn(IO).
        flow { emit(CurrentDisplaySource.resolveViewModeForSensor(id)) },
    ) { points, unit, viewMode ->
        PreviousSensorHistoryState(unit, points.inDisplayUnit(unit), viewMode)
    }.flowOn(Dispatchers.IO)

    // Separate from the peer snapshots used by the hero, predictions and recent rows.
    internal val previousChart = combine(
        _availableSensorIds, _selectedSensorIds, PreviousSensors.hidden, _liveTailStart, _chartWindow,
    ) { available, selected, hidden, tailStart, window ->
        val active = available + selected + PreviousSensors.currentIds()
        val excluded = active + hidden
        val tail = historyRepository.previousChartPoints(tailStart, Long.MAX_VALUE, excluded)
        val older = TimelineWindowPolicy.olderWindow(tailStart, window)
        val points = if (older == null) tail else combine(
            historyRepository.previousChartPoints(older.first, older.last, excluded), tail,
        ) { past, recent -> past + recent }
        combine(points.distinctUntilChanged(), _unit, tk.glucodata.SensorVisuals.colorRevision) { rows, unit, _ ->
            tk.glucodata.ui.PreviousChart(
                previousSeries(rows.inDisplayUnit(unit), selected),
                hidden.filter { PreviousSensors.eligible(it, active) }, unit,
            )
        }
    }.flatMapLatest { it }.flowOn(Dispatchers.IO)

    private val _targetLow = MutableStateFlow(70f)
    val targetLow = _targetLow.asStateFlow()

    private val _targetHigh = MutableStateFlow(180f)
    val targetHigh = _targetHigh.asStateFlow()

    private val _veryLowThreshold = MutableStateFlow(54f)
    val veryLowThreshold = _veryLowThreshold.asStateFlow()

    private val _veryHighThreshold = MutableStateFlow(250f)
    val veryHighThreshold = _veryHighThreshold.asStateFlow()

    private val _graphLow = MutableStateFlow(40f)
    val graphLow = _graphLow.asStateFlow()

    private val _graphHigh = MutableStateFlow(240f)
    val graphHigh = _graphHigh.asStateFlow()

    private val _viewMode = MutableStateFlow(0)
    val viewMode = _viewMode.asStateFlow()

    private val _sensorHoursRemaining = MutableStateFlow(999L)
    val sensorHoursRemaining = _sensorHoursRemaining.asStateFlow()

    private val _currentDay = MutableStateFlow(0)
    val currentDay = _currentDay.asStateFlow()

    // Alarm States
    private val _hasLowAlarm = MutableStateFlow(false)
    val hasLowAlarm = _hasLowAlarm.asStateFlow()

    private val _lowAlarmThreshold = MutableStateFlow(0f)
    val lowAlarmThreshold = _lowAlarmThreshold.asStateFlow()

    private val _hasHighAlarm = MutableStateFlow(false)
    val hasHighAlarm = _hasHighAlarm.asStateFlow()

    private val _highAlarmThreshold = MutableStateFlow(0f)
    val highAlarmThreshold = _highAlarmThreshold.asStateFlow()

    // New Setting: Notification Chart Toggle
    private val _notificationChartEnabled = MutableStateFlow(true)
    val notificationChartEnabled = _notificationChartEnabled.asStateFlow()

    private val _chartSmoothingMinutes = MutableStateFlow(0)
    val chartSmoothingMinutes = _chartSmoothingMinutes.asStateFlow()

    private val _dataSmoothingTargets = MutableStateFlow(DataSmoothing.Targets.ALL)
    val dataSmoothingTargets = _dataSmoothingTargets.asStateFlow()

    private val _dataSmoothingCausal = MutableStateFlow(false)
    val dataSmoothingCausal = _dataSmoothingCausal.asStateFlow()

    private val _previewWindowMode = MutableStateFlow(0)
    val previewWindowMode = _previewWindowMode.asStateFlow()

    private val _journalEnabled = MutableStateFlow(true)
    val journalEnabled = _journalEnabled.asStateFlow()

    private val _journalNavigationTabEnabled = MutableStateFlow(false)
    val journalNavigationTabEnabled = _journalNavigationTabEnabled.asStateFlow()

    // Read here rather than with the other settings: the first frame decides between the
    // first-run screen and the dashboard, so a later read would flash the wrong one.
    private val _sensorSetupSkipped = MutableStateFlow(
        tk.glucodata.Applic.app
            .getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            .getBoolean(SENSOR_SETUP_SKIPPED_KEY, false)
    )
    val sensorSetupSkipped = _sensorSetupSkipped.asStateFlow()

    private val _journalDashboardHiddenTypes = MutableStateFlow<Set<JournalEntryType>>(emptySet())
    val journalDashboardHiddenTypes = _journalDashboardHiddenTypes.asStateFlow()

    private val _journalDoseCalculatorEnabled = MutableStateFlow(false)
    val journalDoseCalculatorEnabled = _journalDoseCalculatorEnabled.asStateFlow()

    // On by default. The amounts are only as good as the sensitivity and carb ratio in the
    // model profile, but a hint the reader acts on is not the place to withhold information
    // over that -- the profile is named once instead, see stateDoseHintProfileNoticeAck.
    // Anyone who switched it off keeps that: the key is written on every toggle, so only an
    // installation that never touched it takes the new default.
    private val _stateDoseHintEnabled = MutableStateFlow(true)
    val stateDoseHintEnabled = _stateDoseHintEnabled.asStateFlow()

    // Its own switch rather than part of the rule: whether to correct inside the range is a
    // matter of therapy style, and folding it in would push anyone who disagrees into
    // switching the whole hint off, carb branch included.
    private val _stateDoseHintCorrectInRange = MutableStateFlow(true)
    val stateDoseHintCorrectInRange = _stateDoseHintCorrectInRange.asStateFlow()

    private val _stateDoseHintProfileNoticeAck = MutableStateFlow(false)
    val stateDoseHintProfileNoticeAck = _stateDoseHintProfileNoticeAck.asStateFlow()

    private val _predictionModelProfileSaved = MutableStateFlow(false)
    val predictionModelProfileSaved = _predictionModelProfileSaved.asStateFlow()

    private val _stateDoseHintHorizonMinutes =
        MutableStateFlow(StateDoseHintCalculator.HORIZON_MINUTES_DEFAULT)
    val stateDoseHintHorizonMinutes = _stateDoseHintHorizonMinutes.asStateFlow()

    private val _journalFoodMacrosEnabled = MutableStateFlow(false)
    val journalFoodMacrosEnabled = _journalFoodMacrosEnabled.asStateFlow()

    private val _journalFoodLibraryEnabled = MutableStateFlow(true)
    private val _journalInsulinLibraryEnabled = MutableStateFlow(true)
    val journalFoodLibraryEnabled = _journalFoodLibraryEnabled.asStateFlow()
    val journalInsulinLibraryEnabled = _journalInsulinLibraryEnabled.asStateFlow()

    /** Whether the food search offers Open Food Facts and the barcode scanner. */
    private val _journalFoodOnlineEnabled = MutableStateFlow(true)
    val journalFoodOnlineEnabled = _journalFoodOnlineEnabled.asStateFlow()

    private val _journalEiobDisplayEnabled = MutableStateFlow(true)
    val journalEiobDisplayEnabled = _journalEiobDisplayEnabled.asStateFlow()

    private val _journalQuickAddAlwaysNow = MutableStateFlow(false)
    val journalQuickAddAlwaysNow = _journalQuickAddAlwaysNow.asStateFlow()

    private val _journalChartShortcutEnabled = MutableStateFlow(false)
    val journalChartShortcutEnabled = _journalChartShortcutEnabled.asStateFlow()
    private val _journalDashboardQuickAddButton = MutableStateFlow(false)
    val journalDashboardQuickAddButton = _journalDashboardQuickAddButton.asStateFlow()

    private val _journalBodyWeightKg = MutableStateFlow<Float?>(null)
    val journalBodyWeightKg = _journalBodyWeightKg.asStateFlow()

    private val _glucoseValueRangeColorsEnabled = MutableStateFlow(false)
    val glucoseValueRangeColorsEnabled = _glucoseValueRangeColorsEnabled.asStateFlow()

    private val _glucoseArrowForecastColorsEnabled = MutableStateFlow(false)
    val glucoseArrowForecastColorsEnabled = _glucoseArrowForecastColorsEnabled.asStateFlow()

    private val _glucoseChartRangeColorsEnabled = MutableStateFlow(false)
    val glucoseChartRangeColorsEnabled = _glucoseChartRangeColorsEnabled.asStateFlow()

    private val _glucoseAppChartRangeColorsEnabled = MutableStateFlow(false)
    val glucoseAppChartRangeColorsEnabled = _glucoseAppChartRangeColorsEnabled.asStateFlow()

    private val _dashboardShowDelta = MutableStateFlow(false)
    val dashboardShowDelta = _dashboardShowDelta.asStateFlow()

    private val _dashboardRowsShowDelta = MutableStateFlow(false)
    val dashboardRowsShowDelta = _dashboardRowsShowDelta.asStateFlow()

    private val _dashboardShowReadingAge = MutableStateFlow(false)
    val dashboardShowReadingAge = _dashboardShowReadingAge.asStateFlow()

    private val _deltaIntervalMinutes = MutableStateFlow(tk.glucodata.GlucoseDelta.DEFAULT_INTERVAL_MINUTES)
    val deltaIntervalMinutes = _deltaIntervalMinutes.asStateFlow()

    private val _journalHealthConnectActivityEnabled = MutableStateFlow(false)
    val journalHealthConnectActivityEnabled = _journalHealthConnectActivityEnabled.asStateFlow()

    private val _journalHealthConnectWeightEnabled = MutableStateFlow(false)
    val journalHealthConnectWeightEnabled = _journalHealthConnectWeightEnabled.asStateFlow()

    private val _journalHealthConnectBloodPressureEnabled = MutableStateFlow(false)
    val journalHealthConnectBloodPressureEnabled = _journalHealthConnectBloodPressureEnabled.asStateFlow()

    private val _journalHealthConnectRestingHeartRateEnabled = MutableStateFlow(false)
    val journalHealthConnectRestingHeartRateEnabled = _journalHealthConnectRestingHeartRateEnabled.asStateFlow()

    private val _heartRateChartView = MutableStateFlow(tk.glucodata.ui.HeartRateChartView.OFF)
    val heartRateChartView = _heartRateChartView.asStateFlow()

    private val _heartRatePermissionNeeded = MutableStateFlow(false)
    val heartRatePermissionNeeded = _heartRatePermissionNeeded.asStateFlow()

    private val _aapsJournalImportEnabled = MutableStateFlow(false)
    val aapsJournalImportEnabled = _aapsJournalImportEnabled.asStateFlow()

    private val _predictiveSimulationEnabled = MutableStateFlow(true)
    val predictiveSimulationEnabled = _predictiveSimulationEnabled.asStateFlow()

    private val _predictiveSimulationNotificationChartEnabled = MutableStateFlow(true)
    val predictiveSimulationNotificationChartEnabled = _predictiveSimulationNotificationChartEnabled.asStateFlow()

    private val _predictionTrendMomentumEnabled = MutableStateFlow(true)
    val predictionTrendMomentumEnabled = _predictionTrendMomentumEnabled.asStateFlow()

    private val _predictionAnalysisEnabled = MutableStateFlow(false)
    val predictionAnalysisEnabled = _predictionAnalysisEnabled.asStateFlow()

    private val _predictionAdaptiveEnabled = MutableStateFlow(false)
    val predictionAdaptiveEnabled = _predictionAdaptiveEnabled.asStateFlow()

    private val _predictionCarbRatioGramsPerUnit = MutableStateFlow(PREDICTION_CARB_RATIO_DEFAULT)
    val predictionCarbRatioGramsPerUnit = _predictionCarbRatioGramsPerUnit.asStateFlow()

    private val _predictionInsulinSensitivityMgDlPerUnit = MutableStateFlow(PREDICTION_INSULIN_SENSITIVITY_DEFAULT)
    val predictionInsulinSensitivityMgDlPerUnit = _predictionInsulinSensitivityMgDlPerUnit.asStateFlow()

    private val _predictionModelProfile = MutableStateFlow(
        PredictionModelProfile.single(
            PREDICTION_CARB_RATIO_DEFAULT,
            PREDICTION_INSULIN_SENSITIVITY_DEFAULT,
            PREDICTION_CARB_ABSORPTION_DEFAULT
        )
    )
    val predictionModelProfile = _predictionModelProfile.asStateFlow()

    private val _predictionCarbAbsorptionGramsPerHour = MutableStateFlow(PREDICTION_CARB_ABSORPTION_DEFAULT)
    val predictionCarbAbsorptionGramsPerHour = _predictionCarbAbsorptionGramsPerHour.asStateFlow()

    private val _predictionHorizonMinutes = MutableStateFlow(PREDICTION_HORIZON_MINUTES_DEFAULT)
    val predictionHorizonMinutes = _predictionHorizonMinutes.asStateFlow()

    private val _predictionDoseTargetMgDl = MutableStateFlow(DoseTarget.DEFAULT_MGDL)
    val predictionDoseTargetMgDl = _predictionDoseTargetMgDl.asStateFlow()

    private val _journalEntries = MutableStateFlow<List<JournalEntry>>(emptyList())
    val journalEntries = _journalEntries.asStateFlow()

    // AAPS temp basal segments, kept apart from the journal rows: the chart hangs them as
    // icicles, and nothing that lists, counts or doses journal rows should see them.
    private val _journalTempBasals = MutableStateFlow<List<JournalEntry>>(emptyList())
    val journalTempBasals = _journalTempBasals.asStateFlow()

    private val _journalInsulinPresets = MutableStateFlow<List<JournalInsulinPreset>>(emptyList())
    val journalInsulinPresets = _journalInsulinPresets.asStateFlow()

    private val _journalFoods = MutableStateFlow<List<JournalFood>>(emptyList())
    val journalFoods = _journalFoods.asStateFlow()

    /**
     * The reading each journal entry sits on, keyed by entry timestamp, in
     * display units — see [JournalGlucoseAnchors]. Resolved from bounded reads
     * around the entries, newest first, and kept for the life of the view
     * model; entries near the live edge are re-resolved as readings land.
     */
    private val _journalGlucoseAnchors = MutableStateFlow<Map<Long, JournalGlucoseAnchor>>(emptyMap())
    val journalGlucoseAnchors = _journalGlucoseAnchors.asStateFlow()
    private val journalAnchorCache = HashMap<Long, JournalGlucoseAnchor>()
    private var journalAnchorCacheUnit: String? = null
    private var journalAnchorRewriteRevision = -1L
    private var journalAnchorsJob: Job? = null

    private val _lowAlarmSoundMode = MutableStateFlow(0)
    val lowAlarmSoundMode = _lowAlarmSoundMode.asStateFlow()

    private val _highAlarmSoundMode = MutableStateFlow(0)
    val highAlarmSoundMode = _highAlarmSoundMode.asStateFlow()

    private val _alertsSummary = MutableStateFlow("")
    val alertsSummary = _alertsSummary.asStateFlow()

    private val _alertsMasterEnabled = MutableStateFlow(false)
    val alertsMasterEnabled = _alertsMasterEnabled.asStateFlow()

    private val _activeAlertCategories =
        MutableStateFlow<List<tk.glucodata.ui.alerts.AlertSummaryCategory>>(emptyList())
    val activeAlertCategories = _activeAlertCategories.asStateFlow()

    /** End of the running alarm quiet window, 0 when none: the dashboard's chip. */
    val quietWindowUntilMs: kotlinx.coroutines.flow.StateFlow<Long> =
        tk.glucodata.alerts.QuietWindow.state
            .map { it.untilMs }
            .stateIn(
                viewModelScope,
                kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
                tk.glucodata.alerts.QuietWindow.state.value.untilMs
            )

    private val refreshDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val currentDisplayDispatcher = Dispatchers.IO.limitedParallelism(1)
    // Completed once the first off-main sensor snapshot publishes _viewMode, _sensorName,
    // _sensorViewModes, and glucoseRepository's sensor serial so cold-start history never
    // clears _isLoading while _viewMode still holds the default Auto (0) value.
    private val initialSensorSnapshotReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val settingsMutationLock = Any()
    private val settingsMutationGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeSettingsMutations = java.util.concurrent.atomic.AtomicInteger(0)
    private var collectionMode = CollectionMode.INACTIVE
    private var currentReadingJob: Job? = null
    private var historyJob: Job? = null
    private var multiSensorHistoryJob: Job? = null
    private var timelineExtentsJob: Job? = null
    private var uiRefreshJob: Job? = null
    private var journalEntriesJob: Job? = null
    private var journalPresetsJob: Job? = null
    private var journalFoodsJob: Job? = null
    private var currentSensorTailJob: Job? = null
    private var activeHistoryMode: CollectionMode? = null
    private var activeHistoryStartTimeMs: Long? = null

    init {
        _journalEnabled.value = readJournalEnabledPreference()
        // Populate unit and axis thresholds synchronously (fast in-memory JNI reads) so Frame 0
        // never briefly renders mg/dL defaults on a mmol/L installation while async IO loads.
        runCatching {
            val isMmol = Natives.getunit() == 1
            _unit.value = if (isMmol) "mmol/L" else "mg/dL"
            _graphLow.value = Natives.graphlow()
            _graphHigh.value = Natives.graphhigh()
            _targetLow.value = Natives.targetlow()
            _targetHigh.value = Natives.targethigh()
            _veryLowThreshold.value = Natives.alarmverylow()
            _veryHighThreshold.value = Natives.alarmveryhigh()
        }
        observeJournalState()
        // Keep initial UI boot light. Room backfill/targeted sensor sync now cover cold start,
        // so do not force a full native history rebuild during app startup.
        refreshData()
    }

    private fun observeJournalState() {
        ensureJournalPresetsObserved()
        ensureJournalFoodsObserved()
        if (_journalEnabled.value) {
            ensureJournalEntriesObserved()
        }
    }

    private fun ensureJournalEntriesObserved() {
        if (journalEntriesJob?.isActive == true) return
        journalEntriesJob = viewModelScope.launch {
            journalRepository.observeEntriesWithTempBasal()
                .map { entries -> entries.partition { it.type == JournalEntryType.TEMP_BASAL } }
                .flowOn(Dispatchers.Default)
                .collect { (tempBasals, rows) ->
                    _journalEntries.value = rows
                    _journalTempBasals.value = tempBasals
                }
        }
    }

    private fun stopJournalEntriesObservation() {
        journalEntriesJob?.cancel()
        journalEntriesJob = null
        // The enabled state controls visibility at the UI boundary. Keep the
        // last Room emission while observation is paused so a receiver or
        // sensor-mode refresh cannot masquerade as an empty database.
    }

    private fun ensureJournalPresetsObserved() {
        if (journalPresetsJob?.isActive == true) return
        journalPresetsJob = viewModelScope.launch {
            journalRepository.ensureDefaultInsulinPresets()
            journalRepository.observeInsulinPresets().collect { _journalInsulinPresets.value = it }
        }
    }

    private fun ensureJournalFoodsObserved() {
        if (journalFoodsJob?.isActive == true) return
        journalFoodsJob = viewModelScope.launch {
            journalRepository.ensureDefaultFoods()
            journalRepository.observeFoods().collect { _journalFoods.value = it }
        }
    }

    private fun readJournalEnabledPreference(): Boolean {
        val context = tk.glucodata.Applic.app
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
        return prefs.getBoolean("dashboard_journal_enabled", true)
    }
    
    /**
     * Called when the app resumes from background.
     * Refreshes data to prevent stale chart state after Home button.
     * Also updates the sensor serial in GlucoseRepository so flows
     * re-subscribe to the correct sensor's data.
     */
    fun onResume() {
        refreshData()
        if (collectionMode != CollectionMode.INACTIVE) {
            ensureUiRefreshCollection()
            ensureCurrentReadingCollection()
            startHistoryCollectionForMode(collectionMode)
            viewModelScope.launch(refreshDispatcher) {
                requestUiRecoverySync()
            }
        }
    }

    fun setCollectionMode(mode: CollectionMode) {
        if (collectionMode == mode) return
        collectionMode = mode
        when (mode) {
            CollectionMode.INACTIVE -> stopCollectionJobs()
            CollectionMode.DASHBOARD,
            CollectionMode.FULL_HISTORY -> {
                refreshData()
                ensureUiRefreshCollection()
                ensureCurrentReadingCollection()
                startHistoryCollectionForMode(mode)
                viewModelScope.launch(refreshDispatcher) {
                    requestUiRecoverySync()
                }
            }
        }
    }

    private suspend fun requestUiRecoverySync() {
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(processUiRecoveryLock) {
            val lastRunMs = maxOf(lastUiRecoverySyncAtMs, processLastUiRecoverySyncAtMs)
            if ((nowMs - lastRunMs) < UI_RECOVERY_SYNC_MIN_INTERVAL_MS) {
                android.util.Log.d(
                    "DashboardVM",
                    "requestUiRecoverySync skipped — last run was ${(nowMs - lastRunMs)}ms ago"
                )
                return
            }
            lastUiRecoverySyncAtMs = nowMs
            processLastUiRecoverySyncAtMs = nowMs
        }
        val serial = preferredDashboardSensorId()?.takeIf { it.isNotBlank() }
        val historyStartTimeMs = activeHistoryStartTimeMs
        val current = resolveCurrentForHistoryRecovery(serial)
        // Decide from the store, not the retained tail: the retained list
        // predates the hide, so its hours-old timestamps would read as "sensor
        // behind" and fire a BLE history pull plus chunked backfill replay on
        // every return after idle. The restarted tail flow re-evaluates with
        // live data right after anyway.
        val decisionTail = runCatching {
            val tailStartMs = (System.currentTimeMillis() - CURRENT_SENSOR_TAIL_WINDOW_MS).coerceAtLeast(0L)
            glucoseRepository.getCurrentSensorTailFlowRaw(tailStartMs).first()
        }.getOrDefault(_currentSensorTail.value)
        val shouldPreferHistoryRecovery = serial != null &&
            historyStartTimeMs != null &&
            shouldRequestHistoryRecovery(historyStartTimeMs, decisionTail, serial, current)

        if (!shouldPreferHistoryRecovery) {
            glucoseRepository.syncLatestNativeReadingOnce()
        }

        if (shouldPreferHistoryRecovery) {
            requestHistoryRecoverySync(serial, reason = "ui_recovery")
        }
    }

    private fun ensureUiRefreshCollection() {
        if (uiRefreshJob?.isActive == true) return
        uiRefreshJob = viewModelScope.launch {
            // Leading edge fires immediately so a single reading still feels live;
            // a burst collapses into one trailing refresh instead of running
            // refreshDashboardSettings + refreshSensorSnapshot +
            // refreshCurrentDisplaySnapshot once per event.
            var lastDataRefreshMs = 0L
            var trailingRefresh: Job? = null
            UiRefreshBus.events.collect { event ->
                when (event) {
                    UiRefreshBus.Event.DataChanged -> {
                        val now = SystemClock.elapsedRealtime()
                        val sinceLast = now - lastDataRefreshMs
                        if (sinceLast >= DASHBOARD_DATA_REFRESH_COALESCE_MS) {
                            trailingRefresh?.cancel()
                            trailingRefresh = null
                            lastDataRefreshMs = now
                            refreshData()
                        } else if (trailingRefresh?.isActive != true) {
                            trailingRefresh = launch {
                                delay(DASHBOARD_DATA_REFRESH_COALESCE_MS - sinceLast)
                                lastDataRefreshMs = SystemClock.elapsedRealtime()
                                refreshData()
                            }
                        }
                    }
                    UiRefreshBus.Event.StatusOnly -> refreshStatusOnly()
                }
            }
        }
    }

    private fun ensureCurrentReadingCollection() {
        if (currentReadingJob?.isActive == true) return
        currentReadingJob = viewModelScope.launch {
            initialSensorSnapshotReady.await()
            glucoseRepository.getCurrentReading()
                .conflate()
                .collect { point ->
                    // Serialize live current-display resolution on its own dedicated lane so
                    // live readings never overwrite refresh snapshots out of order and never
                    // queue behind slow sensor/BLE queries, settings retries, or recovery sync.
                    withContext(currentDisplayDispatcher) {
                        resolveAndPublishCurrentDisplay(fallbackPoint = point)
                    }
                }
        }
    }

    fun refreshData() {
        viewModelScope.launch(refreshDispatcher) {
            refreshSensorSnapshot()
            refreshDashboardSettings()
            scheduleCurrentDisplayRefresh()
        }
    }

    fun refreshSettings() {
        viewModelScope.launch(refreshDispatcher) {
            refreshDashboardSettings()
        }
    }

    /**
     * Call after a glucose history import so the dashboard chart shows the
     * imported readings. An imported file is not a sensor, so nothing is selected:
     * with no main sensor the chart already shows every stored reading.
     */
    fun onHistoryImported() {
        val currentSerial = SensorIdentity.resolveMainSensor()?.takeIf { it.isNotBlank() }
        if (currentSerial == null) {
            refreshData()
        } else {
            // Sensor already present: fold overlapping imported data into it now,
            // then refresh. Never hijacks the live sensor.
            viewModelScope.launch {
                glucoseRepository.reconcileImportedIntoCurrentSensor()
                refreshData()
            }
        }
    }

    private fun refreshStatusOnly() {
        viewModelScope.launch(refreshDispatcher) {
            refreshSensorSnapshot()
            scheduleCurrentDisplayRefresh()
        }
    }

    private fun scheduleCurrentDisplayRefresh() {
        viewModelScope.launch(currentDisplayDispatcher) {
            resolveAndPublishCurrentDisplay(fallbackPoint = null)
        }
    }

    private data class DashboardSettingsSnapshot(
        val unit: String,
        val notificationChartEnabled: Boolean,
        val chartSmoothingMinutes: Int,
        val dataSmoothingTargets: DataSmoothing.Targets,
        val dataSmoothingCausal: Boolean,
        val previewWindowMode: Int,
        val journalEnabled: Boolean,
        val journalNavigationTabEnabled: Boolean,
        val journalDashboardHiddenTypes: Set<JournalEntryType>,
        val journalDoseCalculatorEnabled: Boolean,
        val stateDoseHintEnabled: Boolean,
        val stateDoseHintCorrectInRange: Boolean,
        val stateDoseHintProfileNoticeAck: Boolean,
        val stateDoseHintHorizonMinutes: Int,
        val journalFoodMacrosEnabled: Boolean,
        val journalFoodLibraryEnabled: Boolean,
        val journalInsulinLibraryEnabled: Boolean,
        val journalFoodOnlineEnabled: Boolean,
        val journalEiobDisplayEnabled: Boolean,
        val journalQuickAddAlwaysNow: Boolean,
        val journalChartShortcutEnabled: Boolean,
        val journalDashboardQuickAddButton: Boolean,
        val journalBodyWeightKg: Float?,
        val glucoseValueRangeColorsEnabled: Boolean,
        val glucoseArrowForecastColorsEnabled: Boolean,
        val glucoseChartRangeColorsEnabled: Boolean,
        val glucoseAppChartRangeColorsEnabled: Boolean,
        val dashboardShowDelta: Boolean,
        val dashboardRowsShowDelta: Boolean,
        val dashboardShowReadingAge: Boolean,
        val deltaIntervalMinutes: Int,
        val journalHealthConnectActivityEnabled: Boolean,
        val journalHealthConnectWeightEnabled: Boolean,
        val journalHealthConnectBloodPressureEnabled: Boolean,
        val journalHealthConnectRestingHeartRateEnabled: Boolean,
        val heartRateChartView: tk.glucodata.ui.HeartRateChartView,
        val aapsJournalImportEnabled: Boolean,
        val predictiveSimulationEnabled: Boolean,
        val predictiveSimulationNotificationChartEnabled: Boolean,
        val predictionTrendMomentumEnabled: Boolean,
        val predictionAnalysisEnabled: Boolean,
        val predictionAdaptiveEnabled: Boolean,
        val predictionModelProfile: PredictionModelProfile,
        val predictionModelProfileSaved: Boolean,
        val predictionHorizonMinutes: Int,
        val predictionDoseTargetMgDl: Float,
        val graphLow: Float,
        val graphHigh: Float,
        val targetLow: Float,
        val targetHigh: Float,
        val veryLowThreshold: Float,
        val veryHighThreshold: Float,
        val xDripBroadcastEnabled: Boolean,
        val patchedLibreBroadcastEnabled: Boolean,
        val glucodataBroadcastEnabled: Boolean,
        val xdripFollowerEnabled: Boolean,
        val broadcastComputedTrend: Boolean,
        val xdripReportAsLibre2: Boolean,
        val hasLowAlarm: Boolean,
        val lowAlarmThreshold: Float,
        val hasHighAlarm: Boolean,
        val highAlarmThreshold: Float,
        val lowAlarmSoundMode: Int,
        val highAlarmSoundMode: Int,
        val activeAlertCategories: List<tk.glucodata.ui.alerts.AlertSummaryCategory>,
        val alertsMasterEnabled: Boolean,
        val alertsSummary: String,
    )

    private inline fun <T> mutateDashboardSetting(block: () -> T): T {
        activeSettingsMutations.incrementAndGet()
        settingsMutationGeneration.incrementAndGet()
        return synchronized(settingsMutationLock) {
            try {
                block()
            } finally {
                settingsMutationGeneration.incrementAndGet()
                activeSettingsMutations.decrementAndGet()
            }
        }
    }

    private suspend fun refreshDashboardSettings() {
        repeat(4) { attempt ->
            if (attempt > 0) kotlinx.coroutines.yield()
            if (activeSettingsMutations.get() > 0) {
                synchronized(settingsMutationLock) {}
            }
            val startGen = settingsMutationGeneration.get()
            if (activeSettingsMutations.get() > 0) {
                synchronized(settingsMutationLock) {}
                return@repeat
            }
            val snapshot = loadDashboardSettingsSnapshot()
            val committed = synchronized(settingsMutationLock) {
                if (activeSettingsMutations.get() == 0 && settingsMutationGeneration.get() == startGen) {
                    applyDashboardSettingsSnapshot(snapshot)
                    true
                } else {
                    false
                }
            }
            if (committed) {
                viewModelScope.launch {
                    if (_journalEnabled.value) {
                        ensureJournalEntriesObserved()
                    } else if (journalEntriesJob != null) {
                        stopJournalEntriesObservation()
                    }
                }
                return
            }
        }
    }

    private fun loadDashboardSettingsSnapshot(): DashboardSettingsSnapshot {
        val unitVal = Natives.getunit()
        val isMmol = unitVal == 1
        val context = tk.glucodata.Applic.app
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
        migrateTargetRangeDefaultsIfNeeded(prefs, isMmol)
        val profile = PredictionModelProfileStore.load(prefs)
        val activeCategories = tk.glucodata.ui.alerts.activeAlertSummaryCategories(
            configs = AlertRepository.loadAllConfigs(),
            customAlerts = CustomAlertRepository.getAll(),
        )
        val anyActive = activeCategories.isNotEmpty()
        return DashboardSettingsSnapshot(
            unit = if (isMmol) "mmol/L" else "mg/dL",
            notificationChartEnabled = prefs.getBoolean("notification_chart_enabled", true),
            chartSmoothingMinutes = DataSmoothing.getMinutes(context),
            dataSmoothingTargets = DataSmoothing.targets(context),
            dataSmoothingCausal = DataSmoothing.useCausalFilter(context),
            previewWindowMode = prefs.getInt("dashboard_chart_preview_window_mode", 0),
            journalEnabled = prefs.getBoolean("dashboard_journal_enabled", true),
            journalNavigationTabEnabled = prefs.getBoolean(JOURNAL_NAVIGATION_TAB_KEY, false),
            journalDashboardHiddenTypes = JournalDashboardVisibility.decode(
                prefs.getStringSet(JournalDashboardVisibility.HIDDEN_TYPES_KEY, null)
            ),
            journalDoseCalculatorEnabled = prefs.getBoolean(JOURNAL_DOSE_CALCULATOR_KEY, false),
            stateDoseHintEnabled = prefs.getBoolean(STATE_DOSE_HINT_KEY, true),
            stateDoseHintCorrectInRange = prefs.getBoolean(STATE_DOSE_HINT_IN_RANGE_KEY, true),
            stateDoseHintProfileNoticeAck = prefs.getBoolean(STATE_DOSE_HINT_PROFILE_NOTICE_KEY, false),
            stateDoseHintHorizonMinutes = prefs
                .getInt(STATE_DOSE_HINT_HORIZON_KEY, StateDoseHintCalculator.HORIZON_MINUTES_DEFAULT)
                .coerceIn(
                    StateDoseHintCalculator.HORIZON_MINUTES_MIN,
                    StateDoseHintCalculator.HORIZON_MINUTES_MAX
                ),
            journalFoodMacrosEnabled = prefs.getBoolean(JOURNAL_FOOD_MACROS_KEY, false),
            journalFoodLibraryEnabled = prefs.getBoolean(JOURNAL_FOOD_LIBRARY_KEY, true),
            journalInsulinLibraryEnabled = prefs.getBoolean(JOURNAL_INSULIN_LIBRARY_KEY, true),
            journalFoodOnlineEnabled = prefs.getBoolean(JOURNAL_FOOD_ONLINE_KEY, true),
            journalEiobDisplayEnabled = prefs.getBoolean(JOURNAL_EIOB_DISPLAY_KEY, true),
            journalQuickAddAlwaysNow = prefs.getBoolean(JOURNAL_QUICKADD_ALWAYS_NOW_KEY, false),
            journalChartShortcutEnabled = prefs.getBoolean(JOURNAL_CHART_SHORTCUT_KEY, false),
            journalDashboardQuickAddButton = prefs.getBoolean(JOURNAL_DASHBOARD_QUICKADD_KEY, false),
            journalBodyWeightKg = JournalHumanProfile.bodyWeightKg(context),
            glucoseValueRangeColorsEnabled = prefs.getBoolean(GLUCOSE_RANGE_COLORS_KEY, false),
            glucoseArrowForecastColorsEnabled = prefs.getBoolean(ARROW_FORECAST_COLORS_KEY, false),
            glucoseChartRangeColorsEnabled = prefs.getBoolean(CHART_RANGE_COLORS_KEY, false),
            glucoseAppChartRangeColorsEnabled = prefs.getBoolean(APP_CHART_RANGE_COLORS_KEY, false),
            dashboardShowDelta = prefs.getBoolean(DASHBOARD_SHOW_DELTA_KEY, false),
            dashboardRowsShowDelta = prefs.getBoolean(DASHBOARD_ROWS_SHOW_DELTA_KEY, false),
            dashboardShowReadingAge = prefs.getBoolean(DASHBOARD_SHOW_READING_AGE_KEY, false),
            deltaIntervalMinutes = tk.glucodata.GlucoseDelta.sanitizeIntervalMinutes(
                prefs.getInt(DELTA_INTERVAL_KEY, tk.glucodata.GlucoseDelta.DEFAULT_INTERVAL_MINUTES)
            ),
            journalHealthConnectActivityEnabled = tk.glucodata.HealthConnectActivitySync.isEnabled(context),
            journalHealthConnectWeightEnabled = tk.glucodata.HealthConnectActivitySync.isWeightEnabled(context),
            journalHealthConnectBloodPressureEnabled = tk.glucodata.HealthConnectActivitySync.isBloodPressureEnabled(context),
            journalHealthConnectRestingHeartRateEnabled = tk.glucodata.HealthConnectActivitySync.isRestingHeartRateEnabled(context),
            heartRateChartView = tk.glucodata.ui.HeartRateChartView.fromStorage(
                prefs.getString(HEART_RATE_CHART_VIEW_KEY, null)
            ),
            aapsJournalImportEnabled = AapsJournalImport.isEnabled(context),
            predictiveSimulationEnabled =
                tk.glucodata.settings.SettingsRegistry.PREDICTION_ENABLED.readBool(prefs),
            predictiveSimulationNotificationChartEnabled = prefs.getBoolean(PREDICTION_NOTIFICATION_CHART_KEY, true),
            predictionTrendMomentumEnabled =
                tk.glucodata.settings.SettingsRegistry.PREDICTION_TREND_MOMENTUM.readBool(prefs),
            predictionAnalysisEnabled =
                tk.glucodata.settings.SettingsRegistry.PREDICTION_ANALYSIS.readBool(prefs),
            predictionAdaptiveEnabled =
                tk.glucodata.settings.SettingsRegistry.PREDICTION_ADAPTIVE.readBool(prefs),
            predictionModelProfile = profile,
            predictionModelProfileSaved = PredictionModelProfileStore.isSaved(prefs),
            predictionHorizonMinutes =
                tk.glucodata.settings.SettingsRegistry.PREDICTION_HORIZON.readIntClamped(prefs),
            predictionDoseTargetMgDl = prefs
                .getFloat(PREDICTION_DOSE_TARGET_KEY, DoseTarget.DEFAULT_MGDL)
                .coerceIn(DoseTarget.MIN_MGDL, DoseTarget.MAX_MGDL),
            graphLow = Natives.graphlow(),
            graphHigh = Natives.graphhigh(),
            targetLow = Natives.targetlow(),
            targetHigh = Natives.targethigh(),
            veryLowThreshold = Natives.alarmverylow(),
            veryHighThreshold = Natives.alarmveryhigh(),
            xDripBroadcastEnabled = Natives.getxbroadcast(),
            patchedLibreBroadcastEnabled = Natives.getlibrelinkused(),
            glucodataBroadcastEnabled = Natives.getJugglucobroadcast(),
            xdripFollowerEnabled = tk.glucodata.XdripFollowerSend.isEnabled(context),
            broadcastComputedTrend = prefs.getBoolean(tk.glucodata.BroadcastTrendRate.PREF_KEY, false),
            xdripReportAsLibre2 = prefs.getBoolean(tk.glucodata.XdripReportAsLibre2.PREF_KEY, false),
            hasLowAlarm = Natives.hasalarmlow(),
            lowAlarmThreshold = Natives.alarmlow(),
            hasHighAlarm = Natives.hasalarmhigh(),
            highAlarmThreshold = Natives.alarmhigh(),
            lowAlarmSoundMode = if (Natives.alarmhassound(0)) 1 else 0,
            highAlarmSoundMode = if (Natives.alarmhassound(1)) 1 else 0,
            activeAlertCategories = activeCategories,
            alertsMasterEnabled = anyActive,
            alertsSummary = if (anyActive) {
                context.getString(tk.glucodata.R.string.global_active)
            } else {
                context.getString(tk.glucodata.R.string.global_all_alerts_disabled)
            },
        )
    }

    private fun applyDashboardSettingsSnapshot(snapshot: DashboardSettingsSnapshot) {
        _unit.value = snapshot.unit
        _notificationChartEnabled.value = snapshot.notificationChartEnabled
        _chartSmoothingMinutes.value = snapshot.chartSmoothingMinutes
        _dataSmoothingTargets.value = snapshot.dataSmoothingTargets
        _dataSmoothingCausal.value = snapshot.dataSmoothingCausal
        _previewWindowMode.value = snapshot.previewWindowMode
        _journalEnabled.value = snapshot.journalEnabled
        _journalNavigationTabEnabled.value = snapshot.journalNavigationTabEnabled
        _journalDashboardHiddenTypes.value = snapshot.journalDashboardHiddenTypes
        _journalDoseCalculatorEnabled.value = snapshot.journalDoseCalculatorEnabled
        _stateDoseHintEnabled.value = snapshot.stateDoseHintEnabled
        _stateDoseHintCorrectInRange.value = snapshot.stateDoseHintCorrectInRange
        _stateDoseHintProfileNoticeAck.value = snapshot.stateDoseHintProfileNoticeAck
        _stateDoseHintHorizonMinutes.value = snapshot.stateDoseHintHorizonMinutes
        _journalFoodMacrosEnabled.value = snapshot.journalFoodMacrosEnabled
        _journalFoodLibraryEnabled.value = snapshot.journalFoodLibraryEnabled
        _journalInsulinLibraryEnabled.value = snapshot.journalInsulinLibraryEnabled
        _journalFoodOnlineEnabled.value = snapshot.journalFoodOnlineEnabled
        _journalEiobDisplayEnabled.value = snapshot.journalEiobDisplayEnabled
        _journalQuickAddAlwaysNow.value = snapshot.journalQuickAddAlwaysNow
        _journalChartShortcutEnabled.value = snapshot.journalChartShortcutEnabled
        _journalDashboardQuickAddButton.value = snapshot.journalDashboardQuickAddButton
        _journalBodyWeightKg.value = snapshot.journalBodyWeightKg
        _glucoseValueRangeColorsEnabled.value = snapshot.glucoseValueRangeColorsEnabled
        _glucoseArrowForecastColorsEnabled.value = snapshot.glucoseArrowForecastColorsEnabled
        _glucoseChartRangeColorsEnabled.value = snapshot.glucoseChartRangeColorsEnabled
        _glucoseAppChartRangeColorsEnabled.value = snapshot.glucoseAppChartRangeColorsEnabled
        _dashboardShowDelta.value = snapshot.dashboardShowDelta
        _dashboardRowsShowDelta.value = snapshot.dashboardRowsShowDelta
        _dashboardShowReadingAge.value = snapshot.dashboardShowReadingAge
        _deltaIntervalMinutes.value = snapshot.deltaIntervalMinutes
        _journalHealthConnectActivityEnabled.value = snapshot.journalHealthConnectActivityEnabled
        _journalHealthConnectWeightEnabled.value = snapshot.journalHealthConnectWeightEnabled
        _journalHealthConnectBloodPressureEnabled.value = snapshot.journalHealthConnectBloodPressureEnabled
        _journalHealthConnectRestingHeartRateEnabled.value = snapshot.journalHealthConnectRestingHeartRateEnabled
        _heartRateChartView.value = snapshot.heartRateChartView
        _aapsJournalImportEnabled.value = snapshot.aapsJournalImportEnabled
        _predictiveSimulationEnabled.value = snapshot.predictiveSimulationEnabled
        _predictiveSimulationNotificationChartEnabled.value = snapshot.predictiveSimulationNotificationChartEnabled
        _predictionTrendMomentumEnabled.value = snapshot.predictionTrendMomentumEnabled
        _predictionAnalysisEnabled.value = snapshot.predictionAnalysisEnabled
        _predictionAdaptiveEnabled.value = snapshot.predictionAdaptiveEnabled
        _predictionModelProfile.value = snapshot.predictionModelProfile
        _predictionModelProfileSaved.value = snapshot.predictionModelProfileSaved
        val firstBlock = snapshot.predictionModelProfile.blocks.first()
        _predictionCarbRatioGramsPerUnit.value = firstBlock.carbRatioGramsPerUnit
        _predictionInsulinSensitivityMgDlPerUnit.value = firstBlock.insulinSensitivityMgDlPerUnit
        _predictionCarbAbsorptionGramsPerHour.value = firstBlock.carbAbsorptionGramsPerHour
        _predictionHorizonMinutes.value = snapshot.predictionHorizonMinutes
        _predictionDoseTargetMgDl.value = snapshot.predictionDoseTargetMgDl
        _graphLow.value = snapshot.graphLow
        _graphHigh.value = snapshot.graphHigh
        _targetLow.value = snapshot.targetLow
        _targetHigh.value = snapshot.targetHigh
        _veryLowThreshold.value = snapshot.veryLowThreshold
        _veryHighThreshold.value = snapshot.veryHighThreshold
        _xDripBroadcastEnabled.value = snapshot.xDripBroadcastEnabled
        _patchedLibreBroadcastEnabled.value = snapshot.patchedLibreBroadcastEnabled
        _glucodataBroadcastEnabled.value = snapshot.glucodataBroadcastEnabled
        _xdripFollowerEnabled.value = snapshot.xdripFollowerEnabled
        _broadcastComputedTrend.value = snapshot.broadcastComputedTrend
        _xdripReportAsLibre2.value = snapshot.xdripReportAsLibre2
        _hasLowAlarm.value = snapshot.hasLowAlarm
        _lowAlarmThreshold.value = snapshot.lowAlarmThreshold
        _hasHighAlarm.value = snapshot.hasHighAlarm
        _highAlarmThreshold.value = snapshot.highAlarmThreshold
        _lowAlarmSoundMode.value = snapshot.lowAlarmSoundMode
        _highAlarmSoundMode.value = snapshot.highAlarmSoundMode
        _activeAlertCategories.value = snapshot.activeAlertCategories
        _alertsMasterEnabled.value = snapshot.alertsMasterEnabled
        _alertsSummary.value = snapshot.alertsSummary
    }

    private fun refreshSensorSnapshot() {
        try {
            refreshSensorSnapshotInternal()
        } finally {
            initialSensorSnapshotReady.complete(Unit)
        }
    }

    private fun refreshSensorSnapshotInternal() {
        // Capture before resolving the primary. A concurrent selection then
        // invalidates this entire load, even if the new query finishes later.
        val selectionRevision = MultiSensorSelection.revision.value
        // Never fall back to the name cached here: that is how a removed sensor stayed on the
        // dashboard. The resolver already keeps every sensor that is still in use.
        var sName = SensorIdentity.resolveMainSensor()
        val activeSensors = Natives.activeSensors()

        val availableDisplaySensors = availableDisplaySensorIds(activeSensors, sName)
        _availableSensorIds.value = availableDisplaySensors
        val selectedDisplaySensors = MultiSensorSelection.selectedAvailable(
            availableSensorIds = availableDisplaySensors,
            primarySensorId = sName
        )
        selectedDisplaySensors.firstOrNull()?.let { selectedPrimary ->
            if (!SensorIdentity.matches(sName, selectedPrimary)) {
                SensorBluetooth.setCurrentSensorSelection(selectedPrimary)
                sName = selectedPrimary
            }
        }
        _selectedSensorIds.value = selectedDisplaySensors
        _activeSensorList.value = selectedDisplaySensors
        _sensorViewModes.value = resolveSelectedSensorViewModes(selectedDisplaySensors)
        val peerSensors = selectedDisplaySensors.drop(1)
        viewModelScope.launch {
            schedulePeerCurrentRefresh(peerSensors)
        }

        if (!sName.isNullOrEmpty() && sName.isNotBlank()) {
            glucoseRepository.refreshSensorSerial(sName)
            historySelectionRevision.value = selectionRevision
            _sensorName.value = sName
            val hasNativeBacking = SensorIdentity.hasNativeSensorBacking(sName)
            val managedSnapshot = ManagedSensorRuntime.resolveUiSnapshot(sName, sName)
            val nativeStatus = if (hasNativeBacking) {
                try {
                    Natives.getSensorStatusByName(sName).orEmpty()
                } catch (t: Throwable) {
                    android.util.Log.e("DashboardVM", "getSensorStatusByName failed for '$sName'", t)
                    ""
                }
            } else {
                ""
            }
            val snapshot = if (hasNativeBacking) {
                try {
                    Natives.getSensorUiSnapshot(sName)
                } catch (t: Throwable) {
                    android.util.Log.e("DashboardVM", "getSensorUiSnapshot failed for '$sName'", t)
                    null
                }
            } else {
                null
            }
            val fallbackDurationDays =
                if (managedSnapshot?.uiFamily == ManagedSensorUiFamily.AIDEX ||
                    sName.startsWith("X-", ignoreCase = true)
                ) {
                    AiDexWearProfile.ratedDays(managedSnapshot?.vendorModel) ?: 15
                } else {
                    14
                }
            if (snapshot != null && snapshot.size >= 5) {
                val sensorKind = snapshot[0].toInt()
                val vm = snapshot[1].toInt()
                val startMsec = snapshot[2]
                val expectedEnd = snapshot[3]
                val officialEnd = snapshot[4]
                _sensorStatus.value = resolveDashboardSensorStatus(sName, sensorKind, startMsec, nativeStatus)

                _viewMode.value = managedSnapshot?.viewMode ?: vm

                val lifecycleOfficialEndMs = managedSnapshot?.officialEndMs?.takeIf { it > 0L }
                    ?: if (managedSnapshot == null) officialEnd else 0L
                val lifecycleExpectedEndMs = managedSnapshot?.expectedEndMs?.takeIf { it > 0L }
                    ?: if (managedSnapshot == null) expectedEnd else 0L
                val lifecycle = ManagedSensorStatusPolicy.resolveLifecycleSummary(
                    startTimeMs = managedSnapshot?.startTimeMs?.takeIf { it > 0L } ?: startMsec,
                    officialEndMs = lifecycleOfficialEndMs,
                    expectedEndMs = lifecycleExpectedEndMs,
                    sensorRemainingHours = managedSnapshot?.sensorRemainingHours ?: -1,
                    sensorAgeHours = managedSnapshot?.sensorAgeHours ?: -1,
                    fallbackDurationDays = fallbackDurationDays,
                    allowExpectedEndOverrun = managedSnapshot?.uiFamily == ManagedSensorUiFamily.ANYTIME &&
                        managedSnapshot.expectedEndMs > 0L &&
                        !managedSnapshot.isSensorExpired,
                    nowMs = System.currentTimeMillis()
                )
                _sensorProgress.value = lifecycle.progress
                _sensorHoursRemaining.value = lifecycle.remainingHours
                _daysRemaining.value = lifecycle.daysText
                _currentDay.value = lifecycle.currentDay
            } else {
                _sensorStatus.value = resolveDashboardSensorStatus(sName, nativeStatus)
                _viewMode.value = managedSnapshot?.viewMode ?: 0
                val lifecycle = ManagedSensorStatusPolicy.resolveLifecycleSummary(
                    startTimeMs = managedSnapshot?.startTimeMs ?: 0L,
                    officialEndMs = managedSnapshot?.officialEndMs ?: 0L,
                    expectedEndMs = managedSnapshot?.expectedEndMs ?: 0L,
                    sensorRemainingHours = managedSnapshot?.sensorRemainingHours ?: -1,
                    sensorAgeHours = managedSnapshot?.sensorAgeHours ?: -1,
                    fallbackDurationDays = fallbackDurationDays,
                    allowExpectedEndOverrun = managedSnapshot?.uiFamily == ManagedSensorUiFamily.ANYTIME &&
                        managedSnapshot.expectedEndMs > 0L &&
                        !managedSnapshot.isSensorExpired,
                    nowMs = System.currentTimeMillis()
                )
                _sensorProgress.value = lifecycle.progress
                _sensorHoursRemaining.value = lifecycle.remainingHours
                _daysRemaining.value = lifecycle.daysText
                _currentDay.value = lifecycle.currentDay
            }
        } else {
            glucoseRepository.refreshSensorSerial()
            historySelectionRevision.value = selectionRevision
            _sensorName.value = ""
            _sensorStatus.value = ""
            _viewMode.value = 0
            _sensorProgress.value = 0f
            _sensorHoursRemaining.value = 999L
            _daysRemaining.value = ""
        }
    }

    private fun availableDisplaySensorIds(
        activeSensors: Array<String?>?,
        primarySensorId: String?
    ): List<String> {
        val candidates = ArrayList<String?>()
        activeSensors?.forEach { candidates.add(it) }
        runCatching {
            SensorBluetooth.mygatts()?.forEach { callback ->
                candidates.add(callback.SerialNumber)
            }
        }
        if (candidates.isEmpty()) {
            candidates.add(primarySensorId)
        }
        return SensorIdentity.distinctLogicalSensorIds(candidates)
    }

    private fun resolveSelectedSensorViewModes(sensorIds: List<String>): Map<String, Int> {
        if (sensorIds.isEmpty()) return emptyMap()
        // Use the same canonical resolution as CurrentDisplaySource.resolveCurrent
        // (managed runtime, then the native per-sensor UI snapshot). The old
        // gatt-dataptr path disagreed with it and made peer rows/chart ignore
        // the per-sensor auto/raw display switch.
        return sensorIds.associateWith { sensorId ->
            runCatching { CurrentDisplaySource.resolveViewModeForSensor(sensorId) }.getOrDefault(0)
        }
    }

    private fun resolveAndPublishCurrentDisplay(fallbackPoint: tk.glucodata.ui.GlucosePoint?) {
        val resolved = CurrentDisplaySource.resolveCurrent(
            maxAgeMillis = Notify.glucosetimeout,
            preferredSensorId = preferredDashboardSensorId()
        )
        if (resolved != null) {
            _currentGlucose.value = resolved.primaryStr
            _currentRate.value = resolved.rate.takeIf { it.isFinite() } ?: 0f
            return
        }
        if (fallbackPoint != null) {
            val valueToDisplay = if (viewMode.value == 1 || viewMode.value == 3) {
                fallbackPoint.rawValue
            } else {
                fallbackPoint.value
            }
            _currentGlucose.value = if (valueToDisplay < 30) {
                String.format("%.1f", valueToDisplay)
            } else {
                valueToDisplay.toInt().toString()
            }
            _currentRate.value = fallbackPoint.rate ?: 0f
            // Don't append to _glucoseHistory here — the Room Flow in
            // startHistoryCollectionForMode() handles it. Appending here caused
            // a triple-write race (append + 24h Flow + full Flow) that
            // triggered redundant full-screen recompositions.
        }
    }

    private fun startHistoryCollectionForMode(mode: CollectionMode) {
        val recoveryStartTimeMs = when (mode) {
            CollectionMode.INACTIVE -> return
            CollectionMode.DASHBOARD -> 0L
            CollectionMode.FULL_HISTORY -> 0L
        }
        activeHistoryStartTimeMs = recoveryStartTimeMs

        startMultiSensorHistoryCollectionForMode(mode)
        if (historyJob?.isActive == true && activeHistoryMode == mode) return

        historyJob?.cancel()
        timelineExtentsJob?.cancel()
        activeHistoryMode = mode
        _isLoading.value = _glucoseHistory.value.points.isEmpty()

        timelineExtentsJob = viewModelScope.launch {
            glucoseRepository.getTimelineExtentsFlow().collect { extents ->
                _timelineExtents.value = extents
                // A store whose newest reading is older than the live tail would
                // otherwise show nothing until the chart said where it was
                // looking — and the chart is not composed without data. Open
                // around the newest reading, which is where every chart opens.
                if (extents != null && _chartWindow.value == null && extents.latestMs < _liveTailStart.value) {
                    _chartWindow.value = TimelineWindowPolicy.windowFor(
                        extents.latestMs - INITIAL_CHART_VIEWPORT_MS,
                        extents.latestMs
                    )
                }
            }
        }

        startCurrentSensorTailCollection(mode)

        // The chart's list is two stretches of the merged timeline: the live
        // tail, which every non-chart consumer reads and which is always there,
        // and the window the chart has asked for around its viewport. Each is a
        // bounded Room query merged against the store's coverage, so a write
        // costs the stretches on screen and not the store — see
        // HistoryRepository.observeMergedWindow for why the answer is still the
        // whole timeline's.
        historyJob = viewModelScope.launch {
            initialSensorSnapshotReady.await()
            val hasRetainedHistory = _glucoseHistory.value.points.isNotEmpty()
            var hasSeenHistoryEmission = false
            // A warm cache is already painted: skip the quick-sample stage,
            // or the chart would jump back to the first-paint window and
            // forward again on every return. The tail flow below takes over
            // live; an unchanged signature resolves to the cached list
            // instance, so collectors see no emission at all.
            var firstPainted = hasRetainedHistory
            val tailFlow = _liveTailStart.flatMapLatest { tailStart ->
                kotlinx.coroutines.flow.flow {
                    // First paint: the default range and its margin, read once
                    // and answered from the window's own rows if the coverage
                    // index is still to be built — what the dashboard's first
                    // frame always was. The whole tail follows and replaces it.
                    if (!firstPainted) {
                        firstPainted = true
                        val quickStart = TimelineWindowPolicy.liveTailStart(System.currentTimeMillis()) +
                            (TimelineWindowPolicy.LIVE_TAIL_MS - TimelineWindowPolicy.FIRST_PAINT_MS)
                        val quick = glucoseRepository.loadMergedWindowRaw(quickStart, Long.MAX_VALUE, allowProvisional = true)
                        if (quick.isNotEmpty()) emit(quick)
                    }
                    emitAll(glucoseRepository.getMergedWindowFlowRaw(tailStart, Long.MAX_VALUE))
                }
            }
            val windowFlow = _chartWindow.flatMapLatest { window ->
                if (window == null) {
                    kotlinx.coroutines.flow.flowOf(emptyList())
                } else {
                    glucoseRepository.getMergedWindowFlowRaw(window.startMs, window.endMs)
                }
            }
            combine(
                _unit,
                // Restart both cold queries together after refreshSensorSerial.
                // Neither a retained tail nor a retained older window may be
                // relabelled with the new selection while its query is pending.
                historySelectionRevision.flatMapLatest { revision ->
                    combine(tailFlow, windowFlow) { tail, window ->
                        val raw = mergeSortedTimelines(tail, window)
                        raw to historyEdgeSignature(raw).copy(selectionRevision = revision)
                    }
                }.distinctUntilChangedBy { it.second }
                    .flowOn(Dispatchers.Default)
            ) { unitStr, signedHistory ->
                unitStr to signedHistory
            }.collectLatest { (unitStr, signedHistory) ->
                val (rawHistory, signature) = signedHistory
                val shouldCoalesce = DashboardHistoryCollectionPolicy.shouldCoalesceEmission(
                    mode,
                    hasSeenHistoryEmission,
                )
                hasSeenHistoryEmission = true
                if (shouldCoalesce) {
                    delay(DASHBOARD_HISTORY_COALESCE_MS)
                }
                BatteryTrace.bump(
                    key = "dashboard.history.emission",
                    logEvery = 20L,
                    detail = "mode=$mode size=${rawHistory.size}"
                )
                if (tk.glucodata.BuildConfig.DEBUG) {
                    android.util.Log.d("DashboardHistory", "publish mode=$mode count=${rawHistory.size} latest=${rawHistory.lastOrNull()?.timestamp} previous=${_glucoseHistory.value.points.lastOrNull()?.timestamp}")
                }
                _glucoseHistory.value = LoadedHistory(
                    resolveHistoryDisplayList(rawHistory, unitStr, signature), signature.selectionRevision,
                )
                _isLoading.value = false
                rawHistory.lastOrNull()?.let { tk.glucodata.ReadingPipelineTrace.historyEmitted(it.timestamp, rawHistory.size) }
            }
        }
    }

    /**
     * Starts resolving [journalGlucoseAnchors] for the entries on record and
     * keeps them current. Idempotent; the journal screen asks for it when it
     * appears, since nothing else needs a reading per entry.
     */
    fun ensureJournalGlucoseAnchorsObserved() {
        if (journalAnchorsJob?.isActive == true) return
        journalAnchorsJob = viewModelScope.launch {
            data class Inputs(val timestamps: List<Long>, val latestMs: Long?, val rewrites: Long, val unit: String)
            combine(
                _journalEntries.map { entries -> entries.map { it.timestamp }.distinct() }.distinctUntilChanged(),
                _timelineExtents.map { it?.latestMs }.distinctUntilChanged(),
                glucoseRepository.getTimelineRewritesFlow(),
                _unit,
            ) { timestamps, latest, rewrites, unit -> Inputs(timestamps, latest, rewrites, unit) }
                .collectLatest { inputs ->
                    if (inputs.rewrites != journalAnchorRewriteRevision || inputs.unit != journalAnchorCacheUnit) {
                        journalAnchorCache.clear()
                        journalAnchorRewriteRevision = inputs.rewrites
                        journalAnchorCacheUnit = inputs.unit
                    }
                    val pending = JournalGlucoseAnchors.pending(inputs.timestamps, journalAnchorCache, inputs.latestMs)
                    publishJournalAnchors()
                    var sincePublish = 0
                    for (cluster in JournalGlucoseAnchors.clusters(pending)) {
                        val points = glucoseRepository.loadMergedWindowRaw(cluster.startMs, cluster.endMs)
                            .inDisplayUnit(inputs.unit)
                        journalAnchorCache.putAll(JournalGlucoseAnchors.resolve(cluster, points))
                        // Newest clusters first, published as they land: the top of
                        // the ledger fills within a read or two on a long journal.
                        if (++sincePublish >= 4) {
                            publishJournalAnchors()
                            sincePublish = 0
                        }
                    }
                    publishJournalAnchors()
                }
        }
    }

    private fun publishJournalAnchors() {
        _journalGlucoseAnchors.value = HashMap(journalAnchorCache)
    }

    /**
     * The chart says where it is looking; the window it holds follows, with a
     * margin, per [TimelineWindowPolicy]. Called on every viewport change, so it
     * must be — and is — a comparison, not a query.
     */
    fun onChartViewportChanged(viewportStartMs: Long, viewportEndMs: Long) {
        if (viewportEndMs <= viewportStartMs) return
        val now = System.currentTimeMillis()
        if (TimelineWindowPolicy.liveTailNeedsReanchor(_liveTailStart.value, now)) {
            _liveTailStart.value = TimelineWindowPolicy.liveTailStart(now)
        }
        val current = _chartWindow.value
        val next = TimelineWindowPolicy.windowUpdate(current, _liveTailStart.value, viewportStartMs, viewportEndMs)
        if (next != current) _chartWindow.value = next
    }

    /**
     * What a range of the merged timeline holds — how many readings, and the
     * first and last of them — live: recomputed when the store changes. For
     * the history screen, which used to learn these by slicing the whole list
     * it was handed.
     */
    fun timelineRangeSummaryFlow(startMs: Long, endMs: Long): kotlinx.coroutines.flow.Flow<tk.glucodata.data.TimelineRangeSummary?> =
        kotlinx.coroutines.flow.flow {
            // Counted in parts, so a year-long range costs the year once and
            // about an hour a minute — see TimelineRangeSummaryTracker.
            val tracker = TimelineRangeSummaryTracker(startMs, endMs)
            combine(_timelineExtents, glucoseRepository.getTimelineRewritesFlow()) { extents, rewrites ->
                extents to rewrites
            }.collect { (extents, rewrites) ->
                if (extents == null) {
                    emit(null)
                    return@collect
                }
                val plan = tracker.plan(extents.latestMs, rewrites)
                val counted = plan.stretches.map { glucoseRepository.mergedRangeSummary(it.first, it.last) }
                emit(tracker.apply(plan, counted, rewrites))
            }
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /** The merged timeline around one moment, live — for a sheet that opens on a tapped point. */
    fun mergedWindowFlow(startMs: Long, endMs: Long): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> =
        combine(_unit, glucoseRepository.getMergedWindowFlowRaw(startMs, endMs)) { unitStr, raw ->
            raw.inDisplayUnit(unitStr)
        }.flowOn(Dispatchers.Default)

    /**
     * Collects the current sensor's own tail, and owns the history-recovery
     * decision that used to ride on the chart's emissions.
     *
     * Recovery moved here with the data it reasons about. Now that the chart
     * shows every sensor covering the window, "the newest point in the drawn
     * list" can belong to a sensor that is not the current one — and asking that
     * list whether the current sensor is behind would answer no while it sits
     * silent. This flow is that sensor and only that sensor.
     */
    private fun startCurrentSensorTailCollection(mode: CollectionMode) {
        currentSensorTailJob?.cancel()
        if (mode == CollectionMode.INACTIVE) {
            currentSensorTailJob = null
            _currentSensorTail.value = emptyList()
            return
        }

        currentSensorTailJob = viewModelScope.launch {
            initialSensorSnapshotReady.await()
            var lastRecoveryRequestSerial: String? = null
            val tailStartMs =
                (System.currentTimeMillis() - CURRENT_SENSOR_TAIL_WINDOW_MS).coerceAtLeast(0L)
            glucoseRepository.getCurrentSensorTailFlowRaw(tailStartMs)
                .distinctUntilChangedBy(::historyEdgeSignature)
                .flowOn(Dispatchers.Default)
                .collectLatest { tail ->
                // Stored mg/dL, unconverted: the recovery check reads timestamps
                // only, and converting would be work no one looks at.
                _currentSensorTail.value = tail
                _currentSensorLatestReading.value = tail.lastOrNull()?.inDisplayUnit(_unit.value)

                val preferredSerial = preferredDashboardSensorId()?.takeIf { it.isNotBlank() }
                val current = resolveCurrentForHistoryRecovery(preferredSerial)
                // Deliberately still 0: shouldRequestHistoryRecovery treats a
                // non-zero start as "history must reach back this far", and the
                // tail window is a display bound, not a coverage requirement.
                val currentRecoveryStartTimeMs = activeHistoryStartTimeMs ?: 0L
                if (preferredSerial != null &&
                    shouldRequestHistoryRecovery(currentRecoveryStartTimeMs, tail, preferredSerial, current) &&
                    lastRecoveryRequestSerial != preferredSerial
                ) {
                    lastRecoveryRequestSerial = preferredSerial
                    requestHistoryRecoverySync(
                        serial = preferredSerial,
                        reason = "current_sensor_tail_${mode.name.lowercase()}_${tail.size}"
                    )
                }
            }
        }
    }

    private fun startMultiSensorHistoryCollectionForMode(mode: CollectionMode) {
        if (mode != CollectionMode.DASHBOARD) {
            multiSensorHistoryJob?.cancel()
            multiSensorHistoryJob = null
            _multiSensorRawHistory.value = SelectedSensorHistory.EMPTY
            _multiSensorDisplay.value = tk.glucodata.ui.MultiSensorDisplayData.EMPTY
            _peerCurrentReadings.value = emptyList()
            return
        }
        if (multiSensorHistoryJob?.isActive == true) return

        multiSensorHistoryJob = viewModelScope.launch {
            initialSensorSnapshotReady.await()
            // Builder: rebuild the display data when either the raw peer history
            // or per-sensor view modes change. Keying on _sensorViewModes is what
            // makes a native auto/raw switch propagate to the chart and reading
            // rows (not just the live-resolved hero value).
            launch {
                combine(_multiSensorRawHistory, _sensorViewModes, tk.glucodata.SensorVisuals.colorRevision) { raw, modes, _ ->
                    raw to modes
                }
                    .collectLatest { (raw, modes) ->
                        _multiSensorDisplay.value = if (raw.selectedSensorIds.isEmpty() || raw.points.isEmpty()) {
                            tk.glucodata.ui.MultiSensorDisplayData.EMPTY
                        } else {
                            withContext(Dispatchers.Default) {
                                tk.glucodata.ui.MultiSensorDisplay.buildDisplayData(
                                    points = raw.points,
                                    selectedPeerIds = raw.selectedSensorIds.drop(1),
                                    sensorViewModes = modes,
                                    selectedSensorIdsForColors = raw.selectedSensorIds,
                                    primarySensorId = raw.selectedSensorIds.firstOrNull(),
                                    unit = raw.unit
                                )
                            }
                        }
                    }
            }

            // Load each selected sensor's own rows in the same windows as the chart.
            combine(
                _unit,
                _sensorName,
                MultiSensorSelection.revision,
                _availableSensorIds
            ) { unitStr, primarySensor, _, availableSensors ->
                val selectedSensors = MultiSensorSelection.selectedAvailable(
                    availableSensorIds = availableSensors,
                    primarySensorId = primarySensor
                )
                MultiSensorHistoryQueryConfig(
                    unit = unitStr,
                    primarySensorId = primarySensor,
                    selectedSensorIds = selectedSensors,
                    sensorViewModes = resolveSelectedSensorViewModes(selectedSensors)
                )
            }.distinctUntilChanged()
                .collectLatest { config ->
                    _selectedSensorIds.value = config.selectedSensorIds
                    _activeSensorList.value = config.selectedSensorIds
                    _sensorViewModes.value = config.sensorViewModes

                    val peerSensors = config.selectedSensorIds.drop(1)
                    val windows = combine(_liveTailStart, _chartWindow) { tailStart, window ->
                        tailStart to TimelineWindowPolicy.olderWindow(tailStart, window)
                    }.distinctUntilChanged()
                    if (peerSensors.isEmpty()) {
                        _multiSensorRawHistory.value = SelectedSensorHistory.EMPTY
                        _peerCurrentReadings.value = emptyList()
                        windows.collectLatest { (tailStart, older) ->
                            refreshMainSensorOwnership(tailStart, older)
                        }
                        return@collectLatest
                    }

                    var previousRaw = emptyList<GlucosePoint>()
                    var previousDisplay = emptyList<GlucosePoint>()
                    var hasSeenPeerEmission = false
                    windows.flatMapLatest { (tailStart, older) ->
                        val tail = historyRepository.getHistoryFlowForDisplaySensors(config.selectedSensorIds, tailStart)
                        val points = if (older == null) tail else combine(
                            historyRepository.getHistoryFlowForDisplaySensors(config.selectedSensorIds, older.first, older.last),
                            tail,
                        ) { historical, live ->
                            // Disjoint time ranges: keep both sensors even at identical timestamps.
                            historical + live
                        }
                        // Include the window in the emission so an empty historical
                        // slice still updates the ownership policy for that range.
                        points.map { Triple(tailStart, older, it) }
                    }
                        .conflate()
                        .distinctUntilChanged()
                        .flowOn(Dispatchers.Default)
                        .collectLatest { (tailStart, older, rawHistory) ->
                            if (hasSeenPeerEmission) {
                                delay(DASHBOARD_HISTORY_COALESCE_MS)
                            }
                            hasSeenPeerEmission = true
                            val update = withContext(Dispatchers.Default) {
                                updateSelectedSensorHistory(previousRaw, previousDisplay, rawHistory, config.unit, config.selectedSensorIds.firstOrNull())
                            }
                            refreshMainSensorOwnership(tailStart, older)
                            _multiSensorRawHistory.value = SelectedSensorHistory(config.selectedSensorIds, config.unit, update.points)
                            if (!update.sameMinutePrimaryAppend) refreshPeerCurrentReadings(peerSensors)
                            // Advance only after the collector finishes; a canceled coalesced update
                            // must not hide an interior change or a peer refresh on the next emission.
                            previousRaw = rawHistory
                            previousDisplay = update.points
                        }
                }
        }
    }

    private var peerCurrentRefreshJob: Job? = null

    /** Coalesced hero peer chip refresh; piggybacks on the regular data refresh. */
    private fun schedulePeerCurrentRefresh(peerSensors: List<String>) {
        if (peerSensors.isEmpty()) {
            if (_peerCurrentReadings.value.isNotEmpty()) {
                _peerCurrentReadings.value = emptyList()
            }
            return
        }
        if (peerCurrentRefreshJob?.isActive == true) return
        peerCurrentRefreshJob = viewModelScope.launch {
            refreshPeerCurrentReadings(peerSensors)
        }
    }

    private suspend fun refreshPeerCurrentReadings(peerSensors: List<String>) {
        if (peerSensors.isEmpty()) {
            _peerCurrentReadings.value = emptyList()
            return
        }
        _peerCurrentReadings.value = withContext(Dispatchers.IO) {
            SecondarySensorDisplay.resolvePeers(peerSensors)
        }
    }

    /**
     * Makes [sensorId] the primary display sensor (front of the multi-sensor
     * selection + native current sensor), mirroring SensorViewModel.setMain.
     */
    fun promoteSensorToPrimary(sensorId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val previous = SensorIdentity.resolveMainSensor()
                MultiSensorSelection.moveToFront(sensorId)
                SensorBluetooth.setCurrentSensorSelection(sensorId)
                if (!SensorIdentity.matches(previous, sensorId)) tk.glucodata.data.HistoryRepository.primaryChanged(sensorId)
                tk.glucodata.data.HistorySync.mergeFullSyncForSensor(sensorId)
                UiRefreshBus.requestDataRefresh()
            }.onFailure {
                android.util.Log.e("DashboardVM", "promoteSensorToPrimary failed: ${it.message}")
            }
        }
    }

    private suspend fun resolveHistoryDisplayList(
        rawHistory: List<GlucosePoint>,
        unitStr: String,
        signature: HistoryEdgeSignature
    ): List<GlucosePoint> {
        val cacheKey = DashboardHistoryCacheKey(signature, unitStr)
        synchronized(processDashboardHistoryCacheLock) {
            if (processDashboardHistoryCacheKey == cacheKey) {
                return processDashboardHistoryCacheValue
            }
        }

        val converted = withContext(Dispatchers.Default) {
            rawHistory.inDisplayUnit(unitStr)
        }
        synchronized(processDashboardHistoryCacheLock) {
            processDashboardHistoryCacheKey = cacheKey
            processDashboardHistoryCacheValue = converted
        }
        return converted
    }


    private fun historyEdgeSignature(points: List<tk.glucodata.ui.GlucosePoint>): HistoryEdgeSignature {
        val first = points.firstOrNull()
        val last = points.lastOrNull()
        return HistoryEdgeSignature(
            size = points.size,
            firstTimestamp = first?.timestamp ?: 0L,
            lastTimestamp = last?.timestamp ?: 0L,
            sampleHash = sparseHistorySampleHash(points),
            lastValueBits = java.lang.Float.floatToRawIntBits(last?.value ?: 0f),
            lastRawBits = java.lang.Float.floatToRawIntBits(last?.rawValue ?: 0f),
            lastSerial = last?.sensorSerial,
            uncertaintyCount = points.count { it.uncertainty != null },
            lastUncertaintyBits = last?.uncertainty?.let { uncertainty ->
                (java.lang.Float.floatToRawIntBits(uncertainty.lower).toLong() shl 32) or
                    (java.lang.Float.floatToRawIntBits(uncertainty.upper).toLong() and 0xffffffffL)
            } ?: 0L,
            recordedDisplayHash = tk.glucodata.ui.recordedDisplaySignature(points),
        )
    }

    private fun sparseHistorySampleHash(points: List<tk.glucodata.ui.GlucosePoint>): Int {
        if (points.isEmpty()) return 0
        val sampleCount = minOf(points.size, 8)
        var hash = 1
        for (sampleIndex in 0 until sampleCount) {
            val pointIndex = ((points.lastIndex.toLong() * sampleIndex) / (sampleCount - 1).coerceAtLeast(1)).toInt()
            val point = points[pointIndex]
            hash = 31 * hash + point.timestamp.hashCode()
            hash = 31 * hash + java.lang.Float.floatToRawIntBits(point.value)
            hash = 31 * hash + java.lang.Float.floatToRawIntBits(point.rawValue)
            hash = 31 * hash + (point.sensorSerial?.hashCode() ?: 0)
        }
        return hash
    }

    private fun stopCollectionJobs() {
        currentReadingJob?.cancel()
        currentReadingJob = null
        historyJob?.cancel()
        historyJob = null
        multiSensorHistoryJob?.cancel()
        multiSensorHistoryJob = null
        timelineExtentsJob?.cancel()
        timelineExtentsJob = null
        journalAnchorsJob?.cancel()
        journalAnchorsJob = null
        currentSensorTailJob?.cancel()
        currentSensorTailJob = null
        uiRefreshJob?.cancel()
        uiRefreshJob = null
        activeHistoryMode = null
        activeHistoryStartTimeMs = null
        // Jobs stop, values stay: the rows keep their last paint while hidden
        // instead of flashing empty-then-populated on every return. The
        // restarted collectors replace them behind the cached frame; anything
        // genuinely new arrives as a single update, not a restage.
    }

    fun setLowAlarm(enabled: Boolean, threshold: Float) {
        mutateDashboardSetting {
            // Natives.alarmhigh() returns value in User Unit
            val highThreshold = Natives.alarmhigh()
            val highEnabled = Natives.hasalarmhigh()
            val loss = Natives.hasalarmloss()

            // Natives.setalarms expects User Units
            Natives.setalarms(threshold, highThreshold, enabled, highEnabled, false, loss)
        }
        refreshData()
    }

    fun setHighAlarm(enabled: Boolean, threshold: Float) {
        mutateDashboardSetting {
            // Natives.alarmlow() returns value in User Unit
            val lowThreshold = Natives.alarmlow()
            val lowEnabled = Natives.hasalarmlow()
            val loss = Natives.hasalarmloss()

            Natives.setalarms(lowThreshold, threshold, lowEnabled, enabled, false, loss)
        }
        refreshData()
    }

    fun setAlarmSound(type: Int, mode: Int) {
        mutateDashboardSetting {
            // mode: 0 = Vibrate Only, 1 = Sound (System)
            // type: 0 = Low, 1 = High
            val flash = Natives.alarmhasflash(type)
            val sound = mode == 1
            val vibration = true // Always vibrate for now, or could depend on mode

            // Passing "" as uri to use default/clear custom
            Natives.writering(type, "", sound, flash, vibration)
        }
        refreshData()
    }

    fun setUnit(mode: Int) {
        val app = tk.glucodata.Applic.app
        mutateDashboardSetting {
            app.setunit(mode)

            // Force immediate state update to trigger UI flow instantly
            _unit.value = if (mode == 1) "mmol/L" else "mg/dL"
        }
        refreshData()
    }
    
    fun setTargetLow(value: Float) {
        setTargetRange(value, Natives.targethigh())
    }

    fun setTargetHigh(value: Float) {
        setTargetRange(Natives.targetlow(), value)
    }

    fun setTargetRange(low: Float, high: Float) {
        mutateDashboardSetting {
            Natives.setTargetRange(low, high)
        }
        refreshData()
        refreshNotificationPredictionSurfaces(tk.glucodata.Applic.app)
    }

    // Shared storage with the very-low/very-high alert thresholds; alert
    // enabled flags and forecast alarms are preserved untouched.
    fun setVeryLowHighThresholds(veryLow: Float, veryHigh: Float) {
        mutateDashboardSetting {
            Natives.setAdvancedAlarms(
                veryLow, veryHigh,
                Natives.hasalarmverylow(), Natives.hasalarmveryhigh(),
                Natives.hasalarmprelow(), Natives.hasalarmprehigh(),
                Natives.alarmprelow(), Natives.alarmprehigh()
            )
        }
        refreshData()
        refreshNotificationPredictionSurfaces(tk.glucodata.Applic.app)
    }

    fun setGraphLow(value: Float) {
        setGraphRange(value, Natives.graphhigh())
    }

    fun setGraphHigh(value: Float) {
        setGraphRange(Natives.graphlow(), value)
    }

    fun setGraphRange(low: Float, high: Float) {
        mutateDashboardSetting {
            Natives.setGraphRange(low, high)
        }
        refreshData()
    }

    fun toggleXDripBroadcast(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        val names = if (enabled) {
            val intent = android.content.Intent("com.eveningoutpost.dexdrip.BgEstimate")
            val receivers = context.packageManager.queryBroadcastReceivers(intent, 0)
            receivers.mapNotNull { it.activityInfo?.packageName }.toTypedArray()
        } else {
            emptyArray()
        }
        mutateDashboardSetting {
            Natives.setxdripRecepters(names)
            tk.glucodata.SendLikexDrip.setreceivers()
            _xDripBroadcastEnabled.value = Natives.getxbroadcast()
        }
    }

    fun togglePatchedLibreBroadcast(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        val names = if (enabled) {
            val intent = android.content.Intent("com.librelink.app.ThirdPartyIntegration.GLUCOSE_READING")
            val receivers = context.packageManager.queryBroadcastReceivers(intent, 0)
            receivers.mapNotNull { it.activityInfo?.packageName }.toTypedArray()
        } else {
            emptyArray()
        }
        mutateDashboardSetting {
            Natives.setlibrelinkRecepters(names)
            tk.glucodata.XInfuus.setlibrenames()
            _patchedLibreBroadcastEnabled.value = Natives.getlibrelinkused()
        }
    }

    fun setBroadcastComputedTrend(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(tk.glucodata.BroadcastTrendRate.PREF_KEY, enabled).apply()
            _broadcastComputedTrend.value = enabled
        }
    }

    fun setXdripReportAsLibre2(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(tk.glucodata.XdripReportAsLibre2.PREF_KEY, enabled).apply()
            _xdripReportAsLibre2.value = enabled
        }
    }

    fun toggleGlucodataBroadcast(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        val names = if (enabled) {
            val intent = android.content.Intent("glucodata.Minute")
            val receivers = context.packageManager.queryBroadcastReceivers(intent, 0)
            receivers.mapNotNull { it.activityInfo?.packageName }.toTypedArray()
        } else {
            emptyArray()
        }
        mutateDashboardSetting {
            Natives.setglucodataRecepters(names)
            tk.glucodata.JugglucoSend.setreceivers()
            _glucodataBroadcastEnabled.value = Natives.getJugglucobroadcast()
        }
    }

    fun setXdripFollowerEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            tk.glucodata.XdripFollowerSend.setEnabled(tk.glucodata.Applic.app, enabled)
            _xdripFollowerEnabled.value = enabled
        }
    }

    fun toggleNotificationChart(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean("notification_chart_enabled", enabled).apply()
            _notificationChartEnabled.value = enabled
        }

        // Force update notification to reflect change immediately
        tk.glucodata.Notify.showoldglucose()
    }

    fun setChartSmoothingMinutes(minutes: Int) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val sanitized = DataSmoothing.sanitizeMinutes(minutes)
            DataSmoothing.setMinutes(context, sanitized)
            _chartSmoothingMinutes.value = sanitized
        }
        refreshCurrentDisplayAfterSmoothingChange()
    }

    fun setDataSmoothingEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            DataSmoothing.setEnabled(context, enabled)
            _chartSmoothingMinutes.value = DataSmoothing.getMinutes(context)
        }
        refreshCurrentDisplayAfterSmoothingChange()
    }

    fun setDataSmoothingTargets(targets: DataSmoothing.Targets) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            DataSmoothing.setTargets(context, targets)
            _dataSmoothingTargets.value = targets
        }
        refreshCurrentDisplayAfterSmoothingChange()
    }

    fun setDataSmoothingCausal(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            DataSmoothing.setUseCausalFilter(context, enabled)
            _dataSmoothingCausal.value = enabled
        }
        refreshCurrentDisplayAfterSmoothingChange()
    }

    fun setPreviewWindowMode(mode: Int) {
        mutateDashboardSetting {
            val sanitized = mode.coerceIn(0, 2)
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putInt("dashboard_chart_preview_window_mode", sanitized).apply()
            _previewWindowMode.value = sanitized
        }
    }

    fun setJournalEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean("dashboard_journal_enabled", enabled).apply()
            _journalEnabled.value = enabled
        }
        if (enabled) {
            ensureJournalEntriesObserved()
            tk.glucodata.NightscoutUploadWake.afterJournalEnabled()
            tk.glucodata.share.Clarity.wake()
        } else {
            stopJournalEntriesObservation()
            tk.glucodata.share.Clarity.wake()
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setJournalNavigationTabEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_NAVIGATION_TAB_KEY, enabled).apply()
            _journalNavigationTabEnabled.value = enabled
        }
    }

    /** Leave the first-run screen for the regular app. Without a sensor, the journal is the app. */
    fun skipSensorSetup() {
        val context = tk.glucodata.Applic.app
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
        prefs.edit().putBoolean(SENSOR_SETUP_SKIPPED_KEY, true).apply()
        _sensorSetupSkipped.value = true
        setJournalEnabled(true)
        setJournalNavigationTabEnabled(true)
        setJournalDashboardQuickAddButton(true)
    }

    fun setJournalTypeShownOnDashboard(type: JournalEntryType, visible: Boolean) {
        mutateDashboardSetting {
            val hidden = JournalDashboardVisibility.toggled(_journalDashboardHiddenTypes.value, type, visible)
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putStringSet(JournalDashboardVisibility.HIDDEN_TYPES_KEY, JournalDashboardVisibility.encode(hidden)).apply()
            _journalDashboardHiddenTypes.value = hidden
        }
    }

    fun setJournalDoseCalculatorEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_DOSE_CALCULATOR_KEY, enabled).apply()
            _journalDoseCalculatorEnabled.value = enabled
        }
    }

    fun setStateDoseHintEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(STATE_DOSE_HINT_KEY, enabled).apply()
            _stateDoseHintEnabled.value = enabled
        }
    }

    fun setStateDoseHintCorrectInRange(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(STATE_DOSE_HINT_IN_RANGE_KEY, enabled).apply()
            _stateDoseHintCorrectInRange.value = enabled
        }
    }

    fun acknowledgeStateDoseHintProfileNotice() {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(STATE_DOSE_HINT_PROFILE_NOTICE_KEY, true).apply()
            _stateDoseHintProfileNoticeAck.value = true
        }
    }

    fun setStateDoseHintHorizonMinutes(value: Int) {
        mutateDashboardSetting {
            val normalized = value.coerceIn(
                StateDoseHintCalculator.HORIZON_MINUTES_MIN,
                StateDoseHintCalculator.HORIZON_MINUTES_MAX
            )
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putInt(STATE_DOSE_HINT_HORIZON_KEY, normalized).apply()
            _stateDoseHintHorizonMinutes.value = normalized
        }
    }

    fun setJournalFoodMacrosEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_FOOD_MACROS_KEY, enabled).apply()
            _journalFoodMacrosEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setJournalFoodLibraryEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_FOOD_LIBRARY_KEY, enabled).apply()
            _journalFoodLibraryEnabled.value = enabled
        }
    }

    fun setJournalInsulinLibraryEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_INSULIN_LIBRARY_KEY, enabled).apply()
            _journalInsulinLibraryEnabled.value = enabled
        }
    }

    fun setJournalFoodOnlineEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_FOOD_ONLINE_KEY, enabled).apply()
            _journalFoodOnlineEnabled.value = enabled
        }
    }

    fun setJournalEiobDisplayEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_EIOB_DISPLAY_KEY, enabled).apply()
            _journalEiobDisplayEnabled.value = enabled
        }
    }

    fun setJournalQuickAddAlwaysNow(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_QUICKADD_ALWAYS_NOW_KEY, enabled).apply()
            _journalQuickAddAlwaysNow.value = enabled
        }
    }

    fun setJournalChartShortcutEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val prefs = tk.glucodata.Applic.app.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_CHART_SHORTCUT_KEY, enabled).apply()
            _journalChartShortcutEnabled.value = enabled
        }
    }

    fun setJournalDashboardQuickAddButton(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(JOURNAL_DASHBOARD_QUICKADD_KEY, enabled).apply()
            _journalDashboardQuickAddButton.value = enabled
        }
    }

    fun setJournalBodyWeightKg(value: Float?) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            JournalHumanProfile.setBodyWeightKg(context, value)
            _journalBodyWeightKg.value = JournalHumanProfile.bodyWeightKg(context)
        }
    }

    fun setGlucoseValueRangeColorsEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(GLUCOSE_RANGE_COLORS_KEY, enabled).apply()
            _glucoseValueRangeColorsEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
        // Travels with the palette: the watch colours its readings by the same rule.
        tk.glucodata.GlucoseColorSync.push()
    }

    fun setDashboardShowDelta(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(DASHBOARD_SHOW_DELTA_KEY, enabled).apply()
            _dashboardShowDelta.value = enabled
        }
        tk.glucodata.GlucoseUpdateBroadcaster.sendNow(context)
    }

    fun setDashboardRowsShowDelta(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(DASHBOARD_ROWS_SHOW_DELTA_KEY, enabled).apply()
            _dashboardRowsShowDelta.value = enabled
        }
    }

    fun setDashboardShowReadingAge(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(DASHBOARD_SHOW_READING_AGE_KEY, enabled).apply()
            _dashboardShowReadingAge.value = enabled
        }
    }

    /**
     * Global delta interval (1 or 5 minutes). Drives both the Δ readout and the
     * FALLING_FAST / RISING_FAST alarms, so it is stored in the shared display prefs.
     */
    fun setDeltaIntervalMinutes(minutes: Int) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val sanitized = tk.glucodata.GlucoseDelta.sanitizeIntervalMinutes(minutes)
            tk.glucodata.settings.DisplayDeltaSettings(context).setIntervalMinutes(sanitized)
            _deltaIntervalMinutes.value = sanitized
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setGlucoseArrowForecastColorsEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(ARROW_FORECAST_COLORS_KEY, enabled).apply()
            _glucoseArrowForecastColorsEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setGlucoseChartRangeColorsEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(CHART_RANGE_COLORS_KEY, enabled).apply()
            _glucoseChartRangeColorsEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setGlucoseAppChartRangeColorsEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(APP_CHART_RANGE_COLORS_KEY, enabled).apply()
            _glucoseAppChartRangeColorsEnabled.value = enabled
        }
    }

    fun setJournalHealthConnectActivityEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            tk.glucodata.HealthConnectActivitySync.setEnabled(
                tk.glucodata.Applic.app, tk.glucodata.MainActivity.thisone, enabled
            )
            _journalHealthConnectActivityEnabled.value = enabled
        }
    }

    fun setJournalHealthConnectWeightEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            tk.glucodata.HealthConnectActivitySync.setWeightEnabled(
                tk.glucodata.Applic.app, tk.glucodata.MainActivity.thisone, enabled
            )
            _journalHealthConnectWeightEnabled.value = enabled
        }
    }

    fun setJournalHealthConnectBloodPressureEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            tk.glucodata.HealthConnectActivitySync.setBloodPressureEnabled(context, enabled)
            _journalHealthConnectBloodPressureEnabled.value = enabled
        }
        if (!enabled) return
        viewModelScope.launch {
            val access = withContext(Dispatchers.IO) { bloodPressureAccess(context) }
            if (access.permissionNeeded && _journalHealthConnectBloodPressureEnabled.value) {
                tk.glucodata.HealthConnectBloodPressure.request(tk.glucodata.MainActivity.thisone)
            }
        }
    }

    private suspend fun bloodPressureAccess(context: android.content.Context): tk.glucodata.BloodPressureAccess = try {
        tk.glucodata.HealthConnectBloodPressure.access(context)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        tk.glucodata.BloodPressureAccess(sdkAvailable = false, granted = false)
    }

    fun setJournalHealthConnectRestingHeartRateEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            tk.glucodata.HealthConnectActivitySync.setRestingHeartRateEnabled(context, enabled)
            _journalHealthConnectRestingHeartRateEnabled.value = enabled
        }
        if (!enabled) return
        viewModelScope.launch {
            val access = withContext(Dispatchers.IO) { restingHeartRateAccess(context) }
            if (access.permissionNeeded && _journalHealthConnectRestingHeartRateEnabled.value) {
                tk.glucodata.HealthConnectRestingHeartRate.request(tk.glucodata.MainActivity.thisone)
            }
        }
    }

    private suspend fun restingHeartRateAccess(context: android.content.Context): tk.glucodata.HeartRateAccess = try {
        tk.glucodata.HealthConnectRestingHeartRate.access(context)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        tk.glucodata.HeartRateAccess(sdkAvailable = false, granted = false)
    }

    fun setHeartRateEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
        if (enabled) {
            val saved = tk.glucodata.ui.HeartRateChartView.fromStorage(
                prefs.getString(HEART_RATE_CHART_LAST_VIEW_KEY, null)
            )
            val targetView = if (saved == tk.glucodata.ui.HeartRateChartView.OFF) {
                tk.glucodata.ui.HeartRateChartView.LINE
            } else {
                saved
            }
            setHeartRateChartView(targetView)
        } else {
            val current = _heartRateChartView.value
            if (current != tk.glucodata.ui.HeartRateChartView.OFF) {
                prefs.edit().putString(HEART_RATE_CHART_LAST_VIEW_KEY, current.storageValue).apply()
            }
            setHeartRateChartView(tk.glucodata.ui.HeartRateChartView.OFF)
        }
    }

    fun setHeartRateChartView(view: tk.glucodata.ui.HeartRateChartView) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val editor = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
                .edit()
                .putString(HEART_RATE_CHART_VIEW_KEY, view.storageValue)
            if (view != tk.glucodata.ui.HeartRateChartView.OFF) {
                editor.putString(HEART_RATE_CHART_LAST_VIEW_KEY, view.storageValue)
            }
            editor.apply()
            _heartRateChartView.value = view
        }
        if (view == tk.glucodata.ui.HeartRateChartView.OFF) return
        // Only heart rate is asked for, and only when the user picks a view that needs it.
        viewModelScope.launch {
            val access = withContext(Dispatchers.IO) { heartRateAccess(context) }
            _heartRatePermissionNeeded.value = access.permissionNeeded
            // The check can finish after the user moved on (to Off): ask for the view selected now.
            if (access.shouldRequest(_heartRateChartView.value)) {
                tk.glucodata.HealthConnectHeartRate.request(tk.glucodata.MainActivity.thisone)
            }
        }
    }

    fun refreshHeartRatePermission() {
        val context = tk.glucodata.Applic.app
        viewModelScope.launch {
            _heartRatePermissionNeeded.value = withContext(Dispatchers.IO) { heartRateAccess(context) }.permissionNeeded
        }
    }

    private suspend fun heartRateAccess(context: android.content.Context): tk.glucodata.HeartRateAccess = try {
        tk.glucodata.HealthConnectHeartRate.access(context)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        tk.glucodata.HeartRateAccess(sdkAvailable = false, granted = false)
    }

    fun setAapsJournalImportEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            AapsJournalImport.setEnabled(context, enabled)
            _aapsJournalImportEnabled.value = enabled
        }
    }

    fun setPredictiveSimulationEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean("dashboard_predictive_simulation_enabled", enabled).apply()
            _predictiveSimulationEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setAlertsMasterEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val configs = AlertRepository.loadAllConfigs()
            configs.forEach { config ->
                if (config.enabled != enabled) {
                    AlertRepository.saveConfig(config.copy(enabled = enabled))
                }
            }

            val customAlerts = CustomAlertRepository.getAll()
            val updatedCustomAlerts = customAlerts.map { it.copy(enabled = enabled) }
            if (updatedCustomAlerts != customAlerts) {
                CustomAlertRepository.saveAll(updatedCustomAlerts)
            }

            _activeAlertCategories.value = if (enabled) {
                tk.glucodata.ui.alerts.activeAlertSummaryCategories(
                    configs = configs.map { it.copy(enabled = true) },
                    customAlerts = updatedCustomAlerts,
                )
            } else {
                emptyList()
            }
            _alertsMasterEnabled.value = enabled
            val context = tk.glucodata.Applic.app
            _alertsSummary.value = if (enabled) {
                context.getString(tk.glucodata.R.string.global_active)
            } else {
                context.getString(tk.glucodata.R.string.global_all_alerts_disabled)
            }
        }
        refreshData()
    }

    fun setPredictiveSimulationNotificationChartEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(PREDICTION_NOTIFICATION_CHART_KEY, enabled).apply()
            _predictiveSimulationNotificationChartEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setPredictionTrendMomentumEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean("dashboard_prediction_trend_momentum_enabled", enabled).apply()
            _predictionTrendMomentumEnabled.value = enabled
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setPredictionAnalysisEnabled(enabled: Boolean) {
        mutateDashboardSetting {
            val context = tk.glucodata.Applic.app
            val prefs = context.getSharedPreferences(tk.glucodata.settings.SettingsRegistry.FILE, android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(tk.glucodata.settings.KEY_PREDICTION_ANALYSIS, enabled).apply()
            _predictionAnalysisEnabled.value = enabled
        }
    }

    fun setPredictionAdaptiveEnabled(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val prefs = context.getSharedPreferences(tk.glucodata.settings.SettingsRegistry.FILE, android.content.Context.MODE_PRIVATE)
            prefs.edit().putBoolean(tk.glucodata.settings.KEY_PREDICTION_ADAPTIVE, enabled).apply()
            _predictionAdaptiveEnabled.value = enabled
        }
        if (enabled) tk.glucodata.data.prediction.analysis.AdaptivePredictionStore.requestRefresh(context)
        refreshNotificationPredictionSurfaces(context)
    }

    fun setPredictionCarbRatioGramsPerUnit(value: Float) {
        updatePredictionModelBlock(
            startMinuteOfDay = 0,
            carbRatioGramsPerUnit = value
        )
    }

    fun setPredictionInsulinSensitivityMgDlPerUnit(value: Float) {
        updatePredictionModelBlock(
            startMinuteOfDay = 0,
            insulinSensitivityMgDlPerUnit = value
        )
    }

    fun addPredictionModelBlock(startMinuteOfDay: Int) {
        mutatePredictionModelProfile { it.addBlock(startMinuteOfDay) }
    }

    fun removePredictionModelBlock(startMinuteOfDay: Int) {
        mutatePredictionModelProfile { it.removeBlock(startMinuteOfDay) }
    }

    fun movePredictionModelBlock(oldStartMinuteOfDay: Int, newStartMinuteOfDay: Int) {
        mutatePredictionModelProfile { it.moveBlock(oldStartMinuteOfDay, newStartMinuteOfDay) }
    }

    fun updatePredictionModelBlock(
        startMinuteOfDay: Int,
        carbRatioGramsPerUnit: Float? = null,
        insulinSensitivityMgDlPerUnit: Float? = null,
        carbAbsorptionGramsPerHour: Float? = null
    ) {
        val normalizedCarbRatio = carbRatioGramsPerUnit?.roundToStep(PredictionModelProfile.CARB_RATIO_STEP)
        val normalizedSensitivity = insulinSensitivityMgDlPerUnit?.roundToStep(1f)
        val normalizedAbsorption = carbAbsorptionGramsPerHour?.roundToStep(1f)
        mutatePredictionModelProfile { profile ->
            profile.updateBlock(
                startMinuteOfDay = startMinuteOfDay,
                carbRatioGramsPerUnit = normalizedCarbRatio,
                insulinSensitivityMgDlPerUnit = normalizedSensitivity,
                carbAbsorptionGramsPerHour = normalizedAbsorption
            )
        }
    }

    private fun mutatePredictionModelProfile(transform: (PredictionModelProfile) -> PredictionModelProfile) {
        val context = tk.glucodata.Applic.app
        val changed = mutateDashboardSetting {
            val current = _predictionModelProfile.value
            val updated = transform(current)
            if (updated == current) {
                false
            } else {
                val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
                PredictionModelProfileStore.save(prefs, updated)
                _predictionModelProfile.value = updated
                _predictionModelProfileSaved.value = true
                val first = updated.blocks.first()
                _predictionCarbRatioGramsPerUnit.value = first.carbRatioGramsPerUnit
                _predictionInsulinSensitivityMgDlPerUnit.value = first.insulinSensitivityMgDlPerUnit
                _predictionCarbAbsorptionGramsPerHour.value = first.carbAbsorptionGramsPerHour
                true
            }
        }
        if (changed) {
            refreshNotificationPredictionSurfaces(context)
        }
    }

    fun setPredictionDoseTargetMgDl(value: Float) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val normalized = value.roundToStep(1f).coerceIn(DoseTarget.MIN_MGDL, DoseTarget.MAX_MGDL)
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putFloat(PREDICTION_DOSE_TARGET_KEY, normalized).apply()
            _predictionDoseTargetMgDl.value = normalized
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun setPredictionHorizonMinutes(value: Int) {
        val context = tk.glucodata.Applic.app
        mutateDashboardSetting {
            val normalized = value.coerceIn(30, 360)
            val prefs = context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            prefs.edit().putInt(PREDICTION_HORIZON_MINUTES_KEY, normalized).apply()
            _predictionHorizonMinutes.value = normalized
        }
        refreshNotificationPredictionSurfaces(context)
    }

    fun refreshNotificationSurfaces() {
        refreshNotificationPredictionSurfaces(tk.glucodata.Applic.app)
    }

    private fun refreshNotificationPredictionSurfaces(context: android.content.Context) {
        tk.glucodata.Notify.showoldglucose()
        context.sendBroadcast(
            android.content.Intent(tk.glucodata.accessibility.AODOverlayService.ACTION_IMMEDIATE_REFRESH)
        )
    }

    fun saveJournalEntry(input: JournalEntryInput) {
        viewModelScope.launch {
            journalRepository.upsertEntry(input)
        }
    }

    fun deleteJournalEntry(entryId: Long) {
        viewModelScope.launch {
            journalRepository.deleteEntry(entryId)
        }
    }

    fun deleteHistoryReading(point: tk.glucodata.ui.GlucosePoint, fallbackSensorSerial: String? = null) {
        if (point.timestamp <= 0L) return
        val pointSerial = point.sensorSerial?.takeIf { it.isNotBlank() }
        val targetSerial = when {
            !fallbackSensorSerial.isNullOrBlank() &&
                !pointSerial.isNullOrBlank() &&
                SensorIdentity.matches(pointSerial, fallbackSensorSerial) -> fallbackSensorSerial
            !pointSerial.isNullOrBlank() -> pointSerial
            !fallbackSensorSerial.isNullOrBlank() -> fallbackSensorSerial
            else -> null
        } ?: return

        viewModelScope.launch {
            val deleted = historyRepository.deleteReading(
                timestamp = point.timestamp,
                sensorSerial = targetSerial
            ) ?: return@launch
            if (deleted.removedCount <= 0) return@launch
            tk.glucodata.ui.UndoSnackbar.show(
                tk.glucodata.Applic.app.getString(tk.glucodata.R.string.reading_deleted)
            ) { historyRepository.restoreDeletedReading(deleted) }
        }
    }

    fun saveJournalInsulinPreset(input: JournalInsulinPresetInput) {
        viewModelScope.launch {
            journalRepository.upsertInsulinPreset(input)
        }
    }

    fun deleteJournalInsulinPreset(presetId: Long) {
        viewModelScope.launch {
            journalRepository.deleteInsulinPreset(presetId)
        }
    }

    fun keepJournalFood(food: tk.glucodata.data.food.FoodItem, onSaved: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                journalRepository.keepFood(food)
                onSaved(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                tk.glucodata.Log.stack("FoodLibrary", "save", failure)
                onSaved(false)
            }
        }
    }

    fun saveJournalFood(input: JournalFoodInput) {
        viewModelScope.launch {
            journalRepository.upsertFood(input)
        }
    }

    /** Adds [foods] to the library; [onDone] gets how many were new and how many replaced a food. */
    fun importJournalFoods(foods: List<JournalFoodInput>, onDone: (added: Int, replaced: Int) -> Unit) {
        viewModelScope.launch {
            val (added, replaced) = journalRepository.importFoods(foods)
            onDone(added, replaced)
        }
    }

    fun deleteJournalFood(foodId: Long) {
        viewModelScope.launch {
            journalRepository.deleteFood(foodId)
        }
    }

    fun deleteJournalFoods(ids: Set<Long>, onDone: (Result<tk.glucodata.data.food.DeletedFoods>) -> Unit) {
        viewModelScope.launch { onDone(foodLibraryAction { journalRepository.deleteFoods(ids) }) }
    }

    fun undoDeleteJournalFoods(deleted: tk.glucodata.data.food.DeletedFoods, onDone: (Boolean) -> Unit) {
        viewModelScope.launch { onDone(foodLibraryAction { journalRepository.undoDeleteFoods(deleted) }.isSuccess) }
    }

    fun setJournalFoodsArchived(ids: Set<Long>, archived: Boolean, onDone: (Boolean) -> Unit) {
        viewModelScope.launch { onDone(foodLibraryAction { journalRepository.setFoodsArchived(ids, archived) }.isSuccess) }
    }

    fun moveJournalFoodsBefore(ids: Set<Long>, beforeId: Long?, onDone: (Boolean) -> Unit) {
        viewModelScope.launch { onDone(foodLibraryAction { journalRepository.moveFoodsBefore(ids, beforeId) }.isSuccess) }
    }

    private suspend fun <T> foodLibraryAction(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        tk.glucodata.Log.stack("FoodLibrary", "manage", failure)
        Result.failure(failure)
    }

    // Floating Glucose Logic
    val floatingRepository = tk.glucodata.data.settings.FloatingSettingsRepository(tk.glucodata.Applic.app)

    fun toggleFloatingGlucose(enabled: Boolean) {
        val context = tk.glucodata.Applic.app
        floatingRepository.setEnabled(enabled)
        
        val intent = android.content.Intent(context, tk.glucodata.service.FloatingGlucoseService::class.java)
        if (enabled) {
            // Check permission before starting? Service will likely fail or just not show if no permission.
            // We assume UI handles permission check.
           try {
               context.startService(intent)
               // Disable native floating to avoid duplication
               Natives.setfloatglucose(false) 
           } catch (e: Exception) {
               android.util.Log.e("DashboardVM", "Failed to start floating service", e)
           }
        } else {
            context.stopService(intent)
        }
    }

    private fun migrateTargetRangeDefaultsIfNeeded(
        prefs: android.content.SharedPreferences,
        isMmol: Boolean
    ) {
        if (prefs.getBoolean(TARGET_RANGE_DEFAULTS_MIGRATION_KEY, false)) {
            return
        }

        val currentLow = Natives.targetlow()
        val currentHigh = Natives.targethigh()
        val oldLow = if (isMmol) 3.9f else 70f
        val oldHigh = if (isMmol) 10.0f else 180f

        if (kotlin.math.abs(currentLow - oldLow) < 0.11f && kotlin.math.abs(currentHigh - oldHigh) < 0.11f) {
            Natives.setTargetRange(
                if (isMmol) 3.6f else 65f,
                if (isMmol) 9.0f else 162f
            )
        }

        prefs.edit().putBoolean(TARGET_RANGE_DEFAULTS_MIGRATION_KEY, true).apply()
    }

    private fun refreshCurrentDisplayAfterSmoothingChange() {
        scheduleCurrentDisplayRefresh()
        // Every smoothing setter funnels through here, so this is the one place
        // the watch needs telling; it smooths with the same settings.
        tk.glucodata.WearPrefsSync.push()
    }

    private fun requestHistoryRecoverySync(serial: String, reason: String) {
        if (!SensorIdentity.shouldUseNativeHistorySync(serial)) {
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(processHistoryRecoveryLock) {
            val lastSerial = lastHistoryRecoverySerial ?: processLastHistoryRecoverySerial
            val lastRunMs = if (serial == lastSerial) {
                maxOf(lastHistoryRecoverySyncAtMs, processLastHistoryRecoverySyncAtMs)
            } else {
                0L
            }
            if (serial == lastSerial && (nowMs - lastRunMs) < UI_RECOVERY_SYNC_MIN_INTERVAL_MS) {
                return
            }
            lastHistoryRecoverySerial = serial
            lastHistoryRecoverySyncAtMs = nowMs
            processLastHistoryRecoverySerial = serial
            processLastHistoryRecoverySyncAtMs = nowMs
        }
        BatteryTrace.bump(
            key = "dashboard.history.recovery.request",
            logEvery = 20L,
            detail = "serial=$serial reason=$reason"
        )
        HistorySync.syncSensorFromNative(serial, forceFull = false)
    }

    /**
     * [history] must be the **current sensor's own** readings — see
     * [DashboardHistoryCollectionPolicy.shouldRequestHistoryRecovery], which
     * holds the logic and the reason.
     */
    private fun shouldRequestHistoryRecovery(
        startTimeMs: Long,
        history: List<tk.glucodata.ui.GlucosePoint>,
        serial: String?,
        current: CurrentDisplaySource.Snapshot?
    ): Boolean {
        val snapshotIsSameSensor = current != null &&
            !serial.isNullOrBlank() &&
            (current.sensorId.isNullOrBlank() || SensorIdentity.matches(current.sensorId, serial))
        return DashboardHistoryCollectionPolicy.shouldRequestHistoryRecovery(
            requiredStartMs = startTimeMs,
            oldestStoredMs = history.firstOrNull()?.timestamp,
            latestStoredMs = history.lastOrNull()?.timestamp,
            currentSnapshotTimeMs = current?.timeMillis ?: 0L,
            snapshotIsSameSensor = snapshotIsSameSensor,
            coverageToleranceMs = HISTORY_RECOVERY_TOLERANCE_MS,
            tailToleranceMs = HISTORY_RECOVERY_TAIL_TOLERANCE_MS
        )
    }

    private fun resolveCurrentForHistoryRecovery(serial: String?): CurrentDisplaySource.Snapshot? {
        if (serial.isNullOrBlank()) return null
        return CurrentDisplaySource.resolveCurrent(
            maxAgeMillis = Notify.glucosetimeout,
            preferredSensorId = serial
        )
    }

    private fun preferredDashboardSensorId(): String? =
        SensorIdentity.resolveMainSensor()?.takeIf { it.isNotBlank() }

    private fun Float.roundToStep(step: Float): Float {
        if (!isFinite() || step <= 0f) return this
        return (this / step).roundToInt() * step
    }
}

internal data class SelectedSensorHistoryUpdate(
    val points: List<GlucosePoint>,
    val sameMinutePrimaryAppend: Boolean,
)

/** Reuse unchanged unit conversions; compare complete points, not window endpoints. */
internal fun updateSelectedSensorHistory(
    previousRaw: List<GlucosePoint>,
    previousDisplay: List<GlucosePoint>,
    incoming: List<GlucosePoint>,
    unit: String,
    primaryId: String?,
): SelectedSensorHistoryUpdate {
    var prefix = 0
    val commonSize = minOf(previousRaw.size, incoming.size)
    while (prefix < commonSize && previousRaw[prefix] == incoming[prefix]) prefix++
    var suffix = 0
    while (suffix < commonSize - prefix &&
        previousRaw[previousRaw.lastIndex - suffix] == incoming[incoming.lastIndex - suffix]
    ) suffix++
    val endOfChanges = incoming.size - suffix
    val points = if (!tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit)) incoming else buildList(incoming.size) {
        addAll(previousDisplay.subList(0, prefix))
        for (index in prefix until endOfChanges) add(incoming[index].inDisplayUnit(true))
        addAll(previousDisplay.subList(previousDisplay.size - suffix, previousDisplay.size))
    }
    val lastMinute = previousRaw.lastOrNull()?.timestamp?.div(60_000L)
    val sameMinutePrimaryAppend = primaryId != null && lastMinute != null &&
        prefix == previousRaw.size && incoming.size > prefix &&
        incoming.subList(prefix, incoming.size).all {
            it.timestamp / 60_000L == lastMinute && SensorIdentity.matches(it.sensorSerial, primaryId)
        }
    return SelectedSensorHistoryUpdate(points, sameMinutePrimaryAppend)
}
