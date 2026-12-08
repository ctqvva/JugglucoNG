@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.annotation.Keep
import androidx.core.content.res.ResourcesCompat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.Slider
import tk.glucodata.ui.components.StyledSwitch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.Alignment
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.sp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import android.text.Layout
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.RectangleShape
import tk.glucodata.SensorIdentity
import tk.glucodata.ui.util.ConnectedButtonGroup
import tk.glucodata.ui.util.AdaptiveLayoutDensity
import tk.glucodata.ui.util.findActivity
import tk.glucodata.ui.util.hardRestart
import tk.glucodata.ui.util.rememberAdaptiveWindowMetrics
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.lerp
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.alpha
import androidx.compose.animation.togetherWith

import androidx.compose.ui.draw.alpha

import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally

import kotlinx.coroutines.launch
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DataSmoothing
import tk.glucodata.DisplayDataState
import tk.glucodata.Libre3NfcSettings
import tk.glucodata.Natives
import tk.glucodata.Notify
import tk.glucodata.SensorBluetooth
import tk.glucodata.QRmake
import tk.glucodata.R
import tk.glucodata.MainActivity
import tk.glucodata.UiRefreshBus
import android.widget.Toast
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalDashboardVisibility
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalFood
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.prediction.GlucosePredictionSeries
import tk.glucodata.data.prediction.StateDoseHint
import tk.glucodata.data.prediction.StateDoseHintCalculator
import tk.glucodata.data.prediction.StateDoseHintContinuity
import tk.glucodata.data.prediction.StateDoseHintDisplaySnapshot
import tk.glucodata.data.prediction.StateDoseHintEvaluation
import tk.glucodata.data.prediction.PredictiveSimulationSettings
import tk.glucodata.data.prediction.buildGlucosePrediction
import tk.glucodata.ui.journal.JournalDoseProfile
import tk.glucodata.ui.journal.JournalEntrySheet
import tk.glucodata.ui.journal.JournalExpandableFab
import tk.glucodata.ui.restricted.addableSensorTypes
import tk.glucodata.ui.journal.rememberJournalCob
import tk.glucodata.ui.journal.JournalFloatingActionMenu
import tk.glucodata.ui.journal.JournalInlineChip
import tk.glucodata.ui.journal.JournalSettingsScreen
import tk.glucodata.data.journal.JournalIobCalculator
import tk.glucodata.data.journal.JournalActiveInsulinSummary
import tk.glucodata.RemoteIobSnapshot
import tk.glucodata.ui.journal.buildJournalChartMarkers
import tk.glucodata.ui.journal.journalQuickAddTimestamp
import tk.glucodata.ui.viewmodel.DashboardViewModel
import tk.glucodata.ui.theme.displayLargeExpressive
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.ui.res.stringResource
import java.util.Locale
import androidx.compose.ui.platform.LocalUriHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.File
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import kotlin.math.abs
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown

import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.Crossfade
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange

/** Scroll state the chart's snap-to-anchor logic reacts to, as one comparable value. */
private data class SnapInput(
    val scrolling: Boolean,
    val firstIndex: Int,
    val firstOffset: Int,
    val boost: Float
)

enum class TimeRange(val labelResId: Int, val hours: Int, val labelAmount: Int = hours) {
    H1(R.string.dashboard_range_hours, 1),
    H3(R.string.dashboard_range_hours, 3),
    H6(R.string.dashboard_range_hours, 6),
    H12(R.string.dashboard_range_hours, 12),
    H24(R.string.dashboard_range_hours, 24),
    D3(R.string.dashboard_range_days, 72, 3);

    companion object {
        fun fromPreference(value: String?): TimeRange =
            values().firstOrNull { it.name == value } ?: H3
    }
}

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel = viewModel(),
    calibrations: List<tk.glucodata.data.calibration.CalibrationEntity> = emptyList(),
    onNavigateToCalibrations: () -> Unit = {},
    onNavigateToHistory: () -> Unit = {},
    onNavigateToMqAccount: () -> Unit = {},
    onNavigateToReadiness: () -> Unit = {},
    onNavigateToAppUpdates: () -> Unit = {},
    onNavigateToQuietWindow: () -> Unit = {},
    onNavigateToPredictionModelProfile: () -> Unit = {},
    onNavigateToSensors: () -> Unit = {},
    onTriggerCalibration: (CalibrationSheetState) -> Unit = {}
) {
    // Read once here: the LazyColumns below use Arrangement.spacedBy, which reserves its gap
    // around an item even when that item renders nothing. An always-emitted banner item would
    // push the whole dashboard down by one gap whenever there is no update to announce.
    val appUpdateBannerVisible = rememberAppUpdateBannerVisible()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val dashboardPrefs = remember(context) {
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    }
    var timeRange by rememberSaveable {
        mutableStateOf(
            TimeRange.fromPreference(
                dashboardPrefs.getString("dashboard_chart_time_range", TimeRange.H3.name)
            )
        )
    }
    LaunchedEffect(timeRange) {
        dashboardPrefs.edit().putString("dashboard_chart_time_range", timeRange.name).apply()
    }
    val currentGlucose by viewModel.currentGlucose.collectAsStateWithLifecycle()
    val currentRate by viewModel.currentRate.collectAsStateWithLifecycle()
    val sensorName by viewModel.sensorName.collectAsStateWithLifecycle()
    val daysRemaining by viewModel.daysRemaining.collectAsStateWithLifecycle()
    val glucoseHistory by viewModel.glucoseHistory.collectAsStateWithLifecycle()
    if (tk.glucodata.BuildConfig.DEBUG) {
        LaunchedEffect(glucoseHistory) {
            android.util.Log.d("DashboardHistory", "compose count=${glucoseHistory.size} latest=${glucoseHistory.lastOrNull()?.timestamp}")
        }
    }
    val timelineExtents by viewModel.timelineExtents.collectAsStateWithLifecycle()
    // Only once there is data to draw: with bounds alone the chart would compose
    // empty and paint its axes over nothing for the frames before the first
    // readings land, where it used to appear complete in one frame. The live
    // tail is always loaded, so data is never far behind the bounds.
    val chartDataBounds = remember(timelineExtents, glucoseHistory.isEmpty()) {
        timelineExtents?.takeIf { glucoseHistory.isNotEmpty() }?.let { ChartDataBounds(it.earliestMs, it.latestMs) }
    }
    val multiSensorDisplay by viewModel.multiSensorDisplay.collectAsStateWithLifecycle()
    val mainSensorOwnership by viewModel.mainSensorOwnership.collectAsStateWithLifecycle()
    val peerCurrentReadings by viewModel.peerCurrentReadings.collectAsStateWithLifecycle()
    val selectedSensorIds by viewModel.selectedSensorIds.collectAsStateWithLifecycle()
    val sensorViewModes by viewModel.sensorViewModes.collectAsStateWithLifecycle()
    // Multi-sensor mode is active whenever more than one sensor is selected —
    // stable across new readings, so per-row tinting never flashes uncolored.
    val multiSensorActive = selectedSensorIds.size > 1
    val unit by viewModel.unit.collectAsStateWithLifecycle()
    val graphLow by viewModel.graphLow.collectAsStateWithLifecycle()
    val graphHigh by viewModel.graphHigh.collectAsStateWithLifecycle()
    val targetLow by viewModel.targetLow.collectAsStateWithLifecycle()
    val targetHigh by viewModel.targetHigh.collectAsStateWithLifecycle()
    val veryLowThreshold by viewModel.veryLowThreshold.collectAsStateWithLifecycle()
    val veryHighThreshold by viewModel.veryHighThreshold.collectAsStateWithLifecycle()
    // Read outside the lazy list: an item that renders nothing still costs the list's
    // inter-item spacing, so the row has to be omitted rather than emitted empty.
    val showPinnedStats = tk.glucodata.ui.stats.hasPinnedStats()
    // Owned here, not inside the strip: portrait and landscape compose it from two different
    // call sites, so state living in the strip was discarded on every rotation and the window
    // fell back to 24h. This screen stays in composition across the orientation change.
    val pinnedStatsWindow = rememberSaveable {
        mutableStateOf(tk.glucodata.ui.stats.PinnedWindow.TODAY)
    }
    val chartSmoothingMinutes by viewModel.chartSmoothingMinutes.collectAsStateWithLifecycle()
    val dataSmoothingTargets by viewModel.dataSmoothingTargets.collectAsStateWithLifecycle()
    // The chart's window and the reading's window, resolved once from the same switches.
    // The chart is presentation; everything else on this screen is what the app is going
    // to reason with, so it gets the window the notification and the alarms use.
    val visualSmoothingMinutes = tk.glucodata.DataSmoothing.graphSmoothingMinutes(
        smoothingMinutes = chartSmoothingMinutes,
        targets = dataSmoothingTargets
    )
    val evaluationSmoothingMinutes = tk.glucodata.DataSmoothing.localSmoothingMinutes(
        smoothingMinutes = chartSmoothingMinutes,
        targets = dataSmoothingTargets
    )
    val visualCollapseMinutes = tk.glucodata.DataSmoothing.graphCollapseMinutes(chartSmoothingMinutes, dataSmoothingTargets)
    val evaluationCollapseMinutes = tk.glucodata.DataSmoothing.localCollapseMinutes(chartSmoothingMinutes, dataSmoothingTargets)
    val previewWindowMode by viewModel.previewWindowMode.collectAsStateWithLifecycle()
    val journalEnabled by viewModel.journalEnabled.collectAsStateWithLifecycle()
    val journalEiobDisplayEnabled by viewModel.journalEiobDisplayEnabled.collectAsStateWithLifecycle()
    val journalQuickAddAlwaysNow by viewModel.journalQuickAddAlwaysNow.collectAsStateWithLifecycle()
    val journalDashboardQuickAdd by viewModel.journalDashboardQuickAddButton.collectAsStateWithLifecycle()
    // Restricted mode without journal entries: the journal still shows, adding and editing
    // ask for full mode.
    val restrictedMode by tk.glucodata.RestrictedMode.state.collectAsStateWithLifecycle()
    val journalEditable = restrictedMode.canEditJournal
    val fullModeGuard = tk.glucodata.ui.restricted.rememberFullModeGuard()
    val journalGuard = tk.glucodata.ui.restricted.rememberRestrictedJournalGuard()
    val glucoseRangeColorsDisplayEnabled by viewModel.glucoseValueRangeColorsEnabled.collectAsStateWithLifecycle()
    val glucoseArrowForecastEnabled by viewModel.glucoseArrowForecastColorsEnabled.collectAsStateWithLifecycle()
    val appChartRangeColorsEnabled by viewModel.glucoseAppChartRangeColorsEnabled.collectAsStateWithLifecycle()
    val dashboardShowDelta by viewModel.dashboardShowDelta.collectAsStateWithLifecycle()
    val dashboardRowsShowDelta by viewModel.dashboardRowsShowDelta.collectAsStateWithLifecycle()
    val dashboardShowReadingAge by viewModel.dashboardShowReadingAge.collectAsStateWithLifecycle()
    val deltaIntervalMinutes by viewModel.deltaIntervalMinutes.collectAsStateWithLifecycle()
    val journalDoseCalculatorEnabled by viewModel.journalDoseCalculatorEnabled.collectAsStateWithLifecycle()
    val stateDoseHintEnabled by viewModel.stateDoseHintEnabled.collectAsStateWithLifecycle()
    val stateDoseHintHorizonMinutes by viewModel.stateDoseHintHorizonMinutes.collectAsStateWithLifecycle()
    val stateDoseHintCorrectInRange by viewModel.stateDoseHintCorrectInRange.collectAsStateWithLifecycle()
    val stateDoseHintProfileNoticeAck by viewModel.stateDoseHintProfileNoticeAck.collectAsStateWithLifecycle()
    val predictionModelProfileSaved by viewModel.predictionModelProfileSaved.collectAsStateWithLifecycle()
    val journalFoodMacrosEnabled by viewModel.journalFoodMacrosEnabled.collectAsStateWithLifecycle()
    val journalFoodLibraryEnabled by viewModel.journalFoodLibraryEnabled.collectAsStateWithLifecycle()
    val journalFoodOnlineEnabled by viewModel.journalFoodOnlineEnabled.collectAsStateWithLifecycle()
    val predictiveSimulationEnabled by viewModel.predictiveSimulationEnabled.collectAsStateWithLifecycle()
    val predictionTrendMomentumEnabled by viewModel.predictionTrendMomentumEnabled.collectAsStateWithLifecycle()
    val predictionAdaptiveEnabled by viewModel.predictionAdaptiveEnabled.collectAsStateWithLifecycle()
    val predictionCarbRatioGramsPerUnit by viewModel.predictionCarbRatioGramsPerUnit.collectAsStateWithLifecycle()
    val predictionInsulinSensitivityMgDlPerUnit by viewModel.predictionInsulinSensitivityMgDlPerUnit.collectAsStateWithLifecycle()
    val predictionModelProfile by viewModel.predictionModelProfile.collectAsStateWithLifecycle()
    val predictionDoseTargetMgDl by viewModel.predictionDoseTargetMgDl.collectAsStateWithLifecycle()
    val predictionCarbAbsorptionGramsPerHour by viewModel.predictionCarbAbsorptionGramsPerHour.collectAsStateWithLifecycle()
    val predictionHorizonMinutes by viewModel.predictionHorizonMinutes.collectAsStateWithLifecycle()
    val journalEntries by viewModel.journalEntries.collectAsStateWithLifecycle()
    val journalTempBasals by viewModel.journalTempBasals.collectAsStateWithLifecycle()
    val journalDashboardHiddenTypes by viewModel.journalDashboardHiddenTypes.collectAsStateWithLifecycle()
    val journalInsulinPresets by viewModel.journalInsulinPresets.collectAsStateWithLifecycle()
    val journalFoods by viewModel.journalFoods.collectAsStateWithLifecycle()
    val sensorStatus by viewModel.sensorStatus.collectAsStateWithLifecycle()
    val sensorProgress by viewModel.sensorProgress.collectAsStateWithLifecycle()
    val viewMode by viewModel.viewMode.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val activeSensorList by viewModel.activeSensorList.collectAsStateWithLifecycle()
    val availableSensors by viewModel.availableSensorIds.collectAsStateWithLifecycle()
    val canManageSensorsHere = !restrictedMode.locked && availableSensors.size > 1
    var sensorControlsExpanded by remember { mutableStateOf(false) }
    val sensorControlsExpansion = rememberSensorCardExpansion(canManageSensorsHere && sensorControlsExpanded)
    var sensorControlsAnchor by remember { mutableStateOf<DashboardSensorControlsAnchor?>(null) }
    var dashboardOrigin by remember { mutableStateOf(IntOffset.Zero) }
    LaunchedEffect(canManageSensorsHere) {
        if (!canManageSensorsHere) sensorControlsExpanded = false
    }
    val dismissSensorControls = { sensorControlsExpanded = false }
    val onSensorHeaderClick = {
        if (canManageSensorsHere) {
            sensorControlsExpanded = !sensorControlsExpanded
        } else {
            onNavigateToSensors()
        }
    }
    BackHandler(enabled = canManageSensorsHere && sensorControlsExpanded, onBack = dismissSensorControls)
    val sensorSetupSkipped by viewModel.sensorSetupSkipped.collectAsStateWithLifecycle()
    val hasSensorContext = sensorName.isNotBlank() || activeSensorList.isNotEmpty()
    val sensorHoursRemaining by viewModel.sensorHoursRemaining.collectAsStateWithLifecycle()
    val currentDay by viewModel.currentDay.collectAsStateWithLifecycle()
    val predictionCalibrationRefresh by UiRefreshBus.revision.collectAsStateWithLifecycle(initialValue = 0L)
    val calibrationRevision by tk.glucodata.data.calibration.CalibrationManager.revision.collectAsStateWithLifecycle()
    val predictionHideInitial by tk.glucodata.data.calibration.CalibrationManager.hideInitialWhenCalibrated.collectAsStateWithLifecycle()

    // Initialize Calibration Manager
    LaunchedEffect(Unit) {
        tk.glucodata.data.calibration.CalibrationManager.init(context)
        tk.glucodata.data.calibration.CalibrationManager.loadCalibrations()
        // Journal BG entries can arrive while the app is not running — a meter
        // handing over its stored readings, a Nightscout pull — so the derived
        // calibrations are re-paired once here rather than only on a live edit.
        tk.glucodata.data.calibration.JournalCalibrationSync.onAppStart()
    }
    // The alarm quiet window: a header chip while one runs, nothing otherwise.
    val quietWindowUntilMs by viewModel.quietWindowUntilMs.collectAsStateWithLifecycle()
    // State for wizards (matching SensorScreen pattern)
    var showSibionicsWizard by remember { mutableStateOf(false) }
    var showLibreWizard by remember { mutableStateOf(false) }
    var showDexcomWizard by remember { mutableStateOf(false) }
    var showAccuChekWizard by remember { mutableStateOf(false) }
    var showCareSensAirWizard by remember { mutableStateOf(false) }
    var showAiDexWizard by remember { mutableStateOf(false) }
    var showICanHealthWizard by remember { mutableStateOf(false) }
    var showMQWizard by remember { mutableStateOf(false) }
    var showAnytimeWizard by remember { mutableStateOf(false) }
    var showOttaiWizard by remember { mutableStateOf(false) }
    var showMedtrumWizard by remember { mutableStateOf(false) }
    var showBioeWizard by remember { mutableStateOf(false) }
    var showScgmWizard by remember { mutableStateOf(false) }
    var showNovoWizard by remember { mutableStateOf(false) }
    var showZikiWizard by remember { mutableStateOf(false) }
    // Restricted mode: the empty dashboard offers only the families that may be added, and
    // a setup left open when the session locks again (or its family is dropped) closes.
    val addableSensorTypes = restrictedMode.addableSensorTypes()
    LaunchedEffect(addableSensorTypes) {
        val allowed = addableSensorTypes ?: return@LaunchedEffect
        if (tk.glucodata.ui.components.SensorType.SIBIONICS !in allowed) showSibionicsWizard = false
        if (tk.glucodata.ui.components.SensorType.LIBRE !in allowed) showLibreWizard = false
        if (tk.glucodata.ui.components.SensorType.DEXCOM !in allowed) showDexcomWizard = false
        if (tk.glucodata.ui.components.SensorType.ACCUCHEK !in allowed) showAccuChekWizard = false
        if (tk.glucodata.ui.components.SensorType.CARESENS_AIR !in allowed) showCareSensAirWizard = false
        if (tk.glucodata.ui.components.SensorType.AIDEX !in allowed) showAiDexWizard = false
        if (tk.glucodata.ui.components.SensorType.ICANHEALTH !in allowed) showICanHealthWizard = false
        if (tk.glucodata.ui.components.SensorType.MQ !in allowed) showMQWizard = false
        if (tk.glucodata.ui.components.SensorType.ANYTIME !in allowed) showAnytimeWizard = false
        if (tk.glucodata.ui.components.SensorType.OTTAI !in allowed) showOttaiWizard = false
        if (tk.glucodata.ui.components.SensorType.MEDTRUM !in allowed) showMedtrumWizard = false
        if (tk.glucodata.ui.components.SensorType.BIOE !in allowed) showBioeWizard = false
        if (tk.glucodata.ui.components.SensorType.SCGM !in allowed) showScgmWizard = false
        if (tk.glucodata.ui.components.SensorType.NOVO !in allowed) showNovoWizard = false
        if (tk.glucodata.ui.components.SensorType.ZIKI !in allowed) showZikiWizard = false
    }
    var journalEditorRequest by remember { mutableStateOf<JournalEditorRequest?>(null) }
    var journalActionTimestamp by rememberSaveable { mutableStateOf<Long?>(null) }
    // Where the chart draws the tapped time's dot, for the journal menu to grow from.
    val journalActionAnchor = remember { tk.glucodata.ui.ChartActionAnchor() }
    var journalActionSuggestedGlucoseMgDl by remember { mutableStateOf<Float?>(null) }
    var journalActionSuggestedAmountFraction by remember { mutableStateOf<Float?>(null) }
    var lastJournalType by rememberSaveable { mutableStateOf(JournalEntryType.INSULIN) }
    var journalNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var dashboardChartViewport by remember { mutableStateOf<ChartViewportSnapshot?>(null) }
    // Not saveable: leaving the screen by any route closes the menu, as it did the popup.
    var dashboardFabExpanded by remember { mutableStateOf(false) }

    val coroutineScope = rememberCoroutineScope()
    val journalPresetsById = remember(journalInsulinPresets) { journalInsulinPresets.associateBy { it.id } }
    val journalFoodsById = remember(journalFoods) { journalFoods.associateBy { it.id } }
    // Mirror the History route: journal entries are time-bound, not
    // sensor-bound. Scoping them by the active sensor would silently hide
    // entries logged before a sensor swap.
    val scopedJournalEntries = remember(journalEnabled, journalEntries) {
        if (!journalEnabled) emptyList() else journalEntries
    }
    // What the main screen draws: the types the journal settings leave shown, plus the AAPS
    // temp basal icicles. Hiding is visual only — IOB, COB, the prediction and the dose
    // hints below keep reading scopedJournalEntries, so a hidden bolus still counts.
    val dashboardJournalEntries = remember(scopedJournalEntries, journalDashboardHiddenTypes) {
        JournalDashboardVisibility.visible(scopedJournalEntries, journalDashboardHiddenTypes)
    }
    val dashboardTempBasals = remember(journalEnabled, journalTempBasals, journalDashboardHiddenTypes) {
        if (!journalEnabled || JournalEntryType.TEMP_BASAL in journalDashboardHiddenTypes) {
            emptyList()
        } else {
            journalTempBasals
        }
    }
    // Deliberately not keyed on glucoseHistory: the markers do not depend on it,
    // and keying on it rebuilt the list — and so recomposed the chart — on every
    // new reading, once a minute, for an identical result.
    val journalRowMarkers = remember(journalEnabled, dashboardJournalEntries, journalPresetsById, journalFoodsById, unit) {
        if (!journalEnabled || dashboardJournalEntries.isEmpty()) {
            emptyList()
        } else {
            buildJournalChartMarkers(dashboardJournalEntries, journalPresetsById, unit, journalFoodsById)
        }
    }
    // Temp basals pile up from AAPS every few minutes and are never pruned, so their
    // markers are built off the main thread. The previous markers stay up meanwhile.
    val tempBasalMarkers by produceState(initialValue = emptyList<JournalChartMarker>(), dashboardTempBasals, unit) {
        value = if (dashboardTempBasals.isEmpty()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) { buildJournalChartMarkers(dashboardTempBasals, emptyMap(), unit) }
        }
    }
    val journalChartMarkers = remember(journalRowMarkers, tempBasalMarkers) {
        if (tempBasalMarkers.isEmpty()) journalRowMarkers else journalRowMarkers + tempBasalMarkers
    }
    val localInsulinSummary = remember(journalEnabled, scopedJournalEntries, journalPresetsById, journalNow) {
        if (!journalEnabled || scopedJournalEntries.isEmpty()) {
            null
        } else {
            JournalIobCalculator.buildActiveInsulinSummary(scopedJournalEntries, journalPresetsById, journalNow)
        }
    }
    // Clone and Nightscout resolve through one precedence policy shared with
    // notifications and broadcasts. UiRefreshBus makes a received/cleared
    // snapshot visible immediately; the ticker still retires stale state.
    val remoteInsulin = remember(journalEnabled, journalNow, predictionCalibrationRefresh) {
        if (journalEnabled) RemoteIobSnapshot.fresh(journalNow) else null
    }
    val activeInsulinSummary = remember(localInsulinSummary, remoteInsulin) {
        when {
            remoteInsulin == null -> localInsulinSummary
            localInsulinSummary == null && remoteInsulin.iobUnits < 0.005f -> null
            else -> (localInsulinSummary ?: JournalActiveInsulinSummary(0, 0f, 0, null)).copy(
                iobUnits = remoteInsulin.iobUnits,
                eiobUnits = remoteInsulin.eiobUnits.takeIf { it.isFinite() }
                    ?: localInsulinSummary?.eiobUnits ?: 0f
            )
        }
    }
    val activeInsulinFromRemote = remoteInsulin != null && activeInsulinSummary != null
    val activeCarbsGrams = if (journalEnabled) rememberJournalCob(journalNow, scopedJournalEntries) else null
    val predictionSettings = remember(
        predictiveSimulationEnabled,
        predictionTrendMomentumEnabled,
        predictionCarbRatioGramsPerUnit,
        predictionInsulinSensitivityMgDlPerUnit,
        predictionModelProfile,
        predictionCarbAbsorptionGramsPerHour,
        predictionHorizonMinutes,
        journalEnabled,
        journalFoodMacrosEnabled,
        predictionAdaptiveEnabled
    ) {
        PredictiveSimulationSettings(
            enabled = predictiveSimulationEnabled,
            trendMomentumEnabled = predictionTrendMomentumEnabled,
            horizonMinutes = predictionHorizonMinutes,
            carbRatioGramsPerUnit = predictionCarbRatioGramsPerUnit,
            insulinSensitivityMgDlPerUnit = predictionInsulinSensitivityMgDlPerUnit,
            carbAbsorptionGramsPerHour = predictionCarbAbsorptionGramsPerHour,
            foodMacrosEnabled = journalEnabled && journalFoodMacrosEnabled,
            modelProfile = predictionModelProfile,
            adaptive = predictionAdaptiveEnabled
        )
    }
    val consumerHistory = remember(
        glucoseHistory,
        evaluationSmoothingMinutes,
        evaluationCollapseMinutes
    ) {
        buildSmoothedConsumerHistory(
            points = glucoseHistory,
            evaluationSmoothingMinutes = evaluationSmoothingMinutes,
            evaluationCollapseMinutes = evaluationCollapseMinutes
        )
    }
    // The peers' counterpart of [consumerHistory]: what the reading rows pair with the
    // main value and what each peer's forecast extends. The chart keeps the unsmoothed
    // [multiSensorDisplay] and applies its own window, as it does for the main line.
    val consumerPeerDisplay = remember(multiSensorDisplay, evaluationSmoothingMinutes) {
        buildSmoothedPeerReadings(multiSensorDisplay, evaluationSmoothingMinutes)
    }
    // Read off the current state, not off the far end of the forecast: the hint answers
    // "what does the value need right now", which is a question the last point of a curve
    // several hours out cannot answer.
    val stateDoseHintEvaluation = remember(
        stateDoseHintEnabled,
        stateDoseHintHorizonMinutes,
        stateDoseHintCorrectInRange,
        journalEnabled,
        consumerHistory,
        activeInsulinSummary,
        unit,
        targetHigh,
        predictionDoseTargetMgDl,
        predictionSettings,
        journalNow
    ) {
        val summary = activeInsulinSummary
        if (!stateDoseHintEnabled || !journalEnabled) {
            StateDoseHintEvaluation.Complete(null, 0L, null)
        } else {
            StateDoseHintCalculator.evaluate(
                history = consumerHistory,
                unit = unit,
                targetHighDisplay = targetHigh,
                doseTargetMgDl = predictionDoseTargetMgDl,
                iobUnits = summary?.iobUnits,
                parameters = predictionSettings.modelParametersAt(journalNow),
                horizonMinutes = stateDoseHintHorizonMinutes,
                correctInRange = stateDoseHintCorrectInRange,
                nowMillis = journalNow,
                maxReadingAgeMillis = Notify.glucosetimeout
            )
        }
    }
    var retainedDoseHint by remember { mutableStateOf<StateDoseHintDisplaySnapshot?>(null) }
    val canRetainDoseHint = stateDoseHintEvaluation is StateDoseHintEvaluation.Incomplete &&
        StateDoseHintContinuity.canRetain(
            previous = retainedDoseHint,
            incomplete = stateDoseHintEvaluation,
            nowMillis = journalNow,
            maxReadingAgeMillis = Notify.glucosetimeout
        )
    val stateDoseHint: StateDoseHint? = when (val evaluation = stateDoseHintEvaluation) {
        is StateDoseHintEvaluation.Complete -> evaluation.hint
        is StateDoseHintEvaluation.Incomplete -> retainedDoseHint?.hint.takeIf { canRetainDoseHint }
    }
    LaunchedEffect(stateDoseHintEvaluation, canRetainDoseHint) {
        when (val evaluation = stateDoseHintEvaluation) {
            is StateDoseHintEvaluation.Complete -> {
                retainedDoseHint = evaluation.hint?.let { hint ->
                    StateDoseHintDisplaySnapshot(
                        hint = hint,
                        latestTimestamp = evaluation.latestTimestamp,
                        sensorSerial = evaluation.sensorSerial
                    )
                }
            }
            is StateDoseHintEvaluation.Incomplete -> {
                if (!canRetainDoseHint) {
                    retainedDoseHint = null
                } else {
                    android.util.Log.d(
                        "StateDoseHint",
                        "Holding previous hint during incomplete history snapshot"
                    )
                    delay(StateDoseHintContinuity.INCOMPLETE_HOLD_MILLIS)
                    retainedDoseHint = null
                }
            }
        }
    }
    val predictionSeries = remember(
        hasSensorContext,
        journalEnabled,
        predictionSettings,
        consumerHistory,
        viewMode,
        calibrationRevision,
        predictionHideInitial,
        scopedJournalEntries,
        journalPresetsById,
        unit,
        targetLow,
        targetHigh
    ) {
        // A forecast continues a sensor's readings, so with none connected there is nothing
        // for it to continue.
        if (!hasSensorContext) {
            emptyList()
        } else {
            buildPredictionSeriesForChart(
                points = consumerHistory,
                journalEntries = if (journalEnabled) scopedJournalEntries else emptyList(),
                insulinPresetsById = journalPresetsById,
                unit = unit,
                targetLow = targetLow,
                targetHigh = targetHigh,
                viewMode = viewMode,
                settings = predictionSettings
            )
        }
    }
    val stateDoseHintProfileNoticeDue = StateDoseHintCalculator.profileNoticeDue(
        hintPresent = stateDoseHint != null,
        modelProfileSaved = predictionModelProfileSaved,
        noticeAcknowledged = stateDoseHintProfileNoticeAck
    )
    // Per-peer prediction series so the simulation extends every drawn line,
    // not just the primary. Same journal/settings (same person), each peer's
    // own points + view mode.
    val peerPredictionSeries = remember(
        consumerPeerDisplay,
        journalEnabled,
        predictionSettings,
        calibrationRevision,
        predictionHideInitial,
        scopedJournalEntries,
        journalPresetsById,
        unit,
        targetLow,
        targetHigh
    ) {
        if (consumerPeerDisplay.isEmpty || !predictionSettings.enabled) {
            emptyMap()
        } else {
            // Only series that are still running get a prediction.
            //
            // A prediction extends a line forward from its last point, so a
            // series that stopped in the past projects a curve out of the middle
            // of the chart — a simulation of a future that has already happened.
            // Any retired sensor could do this; what made it routine is the
            // historical fragment drawn for a swapped-in main sensor, which by
            // construction ends at the grace-window boundary, so the leftover
            // curves appeared exactly an hour back every time.
            //
            // The chart's own gap rule is the freshness test: a series whose
            // last point is further behind than the chart would bridge is not
            // producing readings, and nothing should be extrapolated from it.
            val predictionFreshnessCutoff =
                System.currentTimeMillis() - tk.glucodata.GlucoseChartGap.THRESHOLD_MS
            consumerPeerDisplay.series.filter { peer ->
                (peer.points.lastOrNull()?.timestamp ?: 0L) >= predictionFreshnessCutoff
            }.associate { peer ->
                peer.sensorId to buildPredictionSeriesForChart(
                    points = peer.points,
                    journalEntries = if (journalEnabled) scopedJournalEntries else emptyList(),
                    insulinPresetsById = journalPresetsById,
                    unit = unit,
                    targetLow = targetLow,
                    targetHigh = targetHigh,
                    viewMode = peer.viewMode,
                    settings = predictionSettings
                )
            }.filterValues { it.isNotEmpty() }
        }
    }
    val journalEntriesById = remember(scopedJournalEntries) { scopedJournalEntries.associateBy { it.id } }
    val isMmolUnit = remember(unit) { tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit) }
    val journalActionSuggestedDisplayValue = remember(journalActionSuggestedGlucoseMgDl, isMmolUnit) {
        journalActionSuggestedGlucoseMgDl?.let {
            tk.glucodata.ui.util.GlucoseFormatter.displayFromMgDl(it, isMmolUnit)
        }
    }
    fun clearJournalAction(withHaptic: Boolean = false) {
        journalActionTimestamp = null
        journalActionSuggestedGlucoseMgDl = null
        journalActionSuggestedAmountFraction = null
        if (withHaptic) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }
    fun showJournalAction(suggestion: ChartTimelineTapSuggestion) {
        if (!journalEditable) return
        if (journalActionTimestamp != null && !suggestion.forceMenu) {
            clearJournalAction(withHaptic = true)
            return
        }
        val suggestedMgDl = suggestion.suggestedDisplayGlucose?.let {
            if (isMmolUnit) tk.glucodata.ui.util.GlucoseFormatter.mmolToMg(it) else it
        }
        journalActionTimestamp = suggestion.timestamp
        journalActionSuggestedGlucoseMgDl = suggestedMgDl
        journalActionSuggestedAmountFraction = suggestion.normalizedYFraction
        view.performHapticFeedback(
            if (suggestion.forceMenu) HapticFeedbackConstants.LONG_PRESS
            else HapticFeedbackConstants.CLOCK_TICK
        )
    }
    LaunchedEffect(journalEnabled) {
        if (!journalEnabled) {
            clearJournalAction()
            journalEditorRequest = null
        }
    }
    // Every way into the editor (markers, rows, menus) sets journalEditorRequest. Opened
    // while the journal is closed, it says full mode is in Settings; an editor left open when
    // the session locks again just closes, without a message.
    var journalWasEditable by remember { mutableStateOf(journalEditable) }
    LaunchedEffect(journalEditorRequest, journalEditable) {
        val justClosed = journalWasEditable && !journalEditable
        journalWasEditable = journalEditable
        if (!journalEditable) clearJournalAction()
        val request = journalEditorRequest
        if (request != null && !journalEditable) {
            journalEditorRequest = null
            if (!justClosed) fullModeGuard { journalEditorRequest = request }
        }
    }

    LaunchedEffect(journalEnabled, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            journalNow = System.currentTimeMillis()
            if (journalEnabled) {
                while (true) {
                    delay(30_000L)
                    journalNow = System.currentTimeMillis()
                }
            }
        }
    }

    // Import launcher for glucose history. Accepts a JugglucoNG export package
    // (JSON) — from which ONLY the glucose section is imported — and history CSV
    // files. Settings/calibrations in a package are intentionally ignored here.
    fun toast(message: String) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
    }
    val importLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                when (tk.glucodata.data.ExportPackageExporter.detectImportFileType(context, uri)) {
                    tk.glucodata.data.ExportPackageExporter.ImportFileType.EXPORT_PACKAGE -> {
                        tk.glucodata.data.ExportPackageExporter.importHistoryFromPackage(context, uri)
                            .onSuccess { outcome ->
                                if (outcome == null || outcome.readings == 0) {
                                    // Valid package, but it has no glucose (e.g. settings-only export)
                                    toast(context.getString(R.string.import_no_glucose))
                                } else {
                                    toast(context.getString(R.string.imported_readings_count, outcome.readings))
                                    viewModel.onHistoryImported()
                                }
                            }
                            .onFailure { throwable ->
                                toast(context.getString(R.string.import_failed_with_error, throwable.localizedMessage ?: ""))
                            }
                    }
                    tk.glucodata.data.ExportPackageExporter.ImportFileType.SETTINGS -> {
                        // A valid JugglucoNG settings export contains no glucose data
                        toast(context.getString(R.string.import_no_glucose))
                    }
                    tk.glucodata.data.ExportPackageExporter.ImportFileType.OTHER -> {
                        val result = tk.glucodata.data.HistoryExporter.importFromCsv(context, uri)
                        when {
                            result.success && result.successCount > 0 -> {
                                toast(context.getString(R.string.imported_readings_count, result.successCount))
                                viewModel.onHistoryImported()
                            }
                            result.success -> toast(context.getString(R.string.import_no_glucose))
                            // Say what was wrong with the file — a bare
                            // "unsupported" leaves the user guessing.
                            result.errorMessage != null ->
                                toast(context.getString(R.string.import_failed_with_error, result.errorMessage))
                            else -> toast(context.getString(R.string.import_unsupported_file))
                        }
                    }
                }
            }
        }
    }

    // Sibionics Setup Wizard (Full Screen)
    if (showSibionicsWizard) {
        tk.glucodata.ui.setup.SibionicsSetupWizard(
            onDismiss = { showSibionicsWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showSibionicsWizard = false
                viewModel.refreshData()
            }
        )
        return // Exit early to show wizard full screen
    }

    // Libre Setup Wizard
    if (showLibreWizard) {
        tk.glucodata.ui.setup.LibreSetupWizard(
            onDismiss = { showLibreWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onScanNfc = {
                showLibreWizard = false
                tk.glucodata.MainActivity.launchLibreNfcScan()
            }
        )
        return
    }

    // Dexcom Setup Wizard
    if (showDexcomWizard) {
        tk.glucodata.ui.setup.DexcomSetupWizard(
            onDismiss = { showDexcomWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onScanResult = { raw ->
                tk.glucodata.MainActivity.handleInlineQrScan(raw, tk.glucodata.MainActivity.REQUEST_BARCODE)
                showDexcomWizard = false
            }
        )
        return
    }

    // Accu-Chek Setup Wizard
    if (showAccuChekWizard) {
        tk.glucodata.ui.setup.AccuChekSetupWizard(
            onDismiss = { showAccuChekWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onScanResult = { raw ->
                tk.glucodata.MainActivity.handleInlineQrScan(raw, tk.glucodata.MainActivity.REQUEST_BARCODE)
                showAccuChekWizard = false
            }
        )
        return
    }

    // CareSens Air Setup Wizard
    if (showCareSensAirWizard) {
        tk.glucodata.ui.setup.CareSensAirSetupWizard(
            onDismiss = { showCareSensAirWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onScanResult = { raw ->
                tk.glucodata.MainActivity.handleInlineQrScan(raw, tk.glucodata.MainActivity.REQUEST_BARCODE)
                showCareSensAirWizard = false
            }
        )
        return
    }

    // Medtrum EasySense Setup Wizard
    if (showMedtrumWizard) {
        tk.glucodata.ui.setup.MedtrumSetupWizard(
            onDismiss = { showMedtrumWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showMedtrumWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    // Bioecare BioE Setup Wizard
    if (showBioeWizard) {
        tk.glucodata.ui.setup.BioeSetupWizard(
            onDismiss = { showBioeWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showBioeWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    if (showScgmWizard) {
        tk.glucodata.ui.setup.ScgmSetupWizard(
            onDismiss = { showScgmWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showScgmWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    if (showNovoWizard) {
        tk.glucodata.ui.setup.NovoSetupWizard(
            onDismiss = { showNovoWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showNovoWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    // Ziki / BioeCare CGM Setup Wizard
    if (showZikiWizard) {
        tk.glucodata.ui.setup.ZikiSetupWizard(
            onDismiss = { showZikiWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showZikiWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    // AiDex Setup Wizard
    if (showAiDexWizard) {
        tk.glucodata.ui.setup.AiDexSetupWizard(
            onDismiss = { showAiDexWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showAiDexWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    // iCan Health Setup Wizard
    if (showICanHealthWizard) {
        tk.glucodata.ui.setup.ICanHealthSetupWizard(
            onDismiss = { showICanHealthWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showICanHealthWizard = false
                viewModel.refreshData()
            }
        )
        return
    }

    // MQ / Glutec Setup Wizard
    if (showMQWizard) {
        tk.glucodata.ui.setup.MQSetupWizard(
            onDismiss = { showMQWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showMQWizard = false
                viewModel.refreshData()
            },
        )
        return
    }

    // Anytime / Yuwell CT3 Setup Wizard
    if (showAnytimeWizard) {
        tk.glucodata.ui.setup.AnytimeSetupWizard(
            onDismiss = { showAnytimeWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showAnytimeWizard = false
                viewModel.refreshData()
            },
        )
        return
    }


    // Ottai Setup Wizard
    if (showOttaiWizard) {
        tk.glucodata.ui.setup.OttaiSetupWizard(
            onDismiss = { showOttaiWizard = false },
            onComplete = {
                showOttaiWizard = false
                viewModel.refreshData()
            },
        )
        return
    }

    journalEditorRequest?.takeIf { journalEditable }?.let { request ->
        JournalEntrySheet(
            unit = unit,
            selectedTimestamp = request.timestamp,
            suggestedGlucoseMgDl = request.suggestedGlucoseMgDl,
            suggestedChartAnchorGlucoseMgDl = request.suggestedChartAnchorGlucoseMgDl,
            suggestedAmountFraction = request.suggestedAmountFraction,
            suggestedDose = stateDoseHint,
            insulinPresets = journalInsulinPresets,
            foods = journalFoods,
            foodLibraryEnabled = journalFoodLibraryEnabled,
            foodOnlineEnabled = journalFoodOnlineEnabled,
            foodMacrosEnabled = journalFoodMacrosEnabled,
            doseJournalEntries = scopedJournalEntries,
            doseProfile = JournalDoseProfile(
                enabled = journalEnabled && journalDoseCalculatorEnabled,
                carbRatioGramsPerUnit = predictionCarbRatioGramsPerUnit,
                insulinSensitivityMgDlPerUnit = predictionInsulinSensitivityMgDlPerUnit,
                foodMacrosEnabled = journalFoodMacrosEnabled,
                modelProfile = predictionModelProfile,
                targetMgDl = predictionDoseTargetMgDl
            ),
            initialType = request.type,
            existingEntry = request.existingEntry,
            onDismiss = { journalEditorRequest = null },
            onSave = { input ->
                journalGuard.save(request.existingEntry, listOf(input.type)) {
                    viewModel.saveJournalEntry(input)
                    lastJournalType = input.type
                    journalEditorRequest = null
                    clearJournalAction()
                }
            },
            onSaveEntries = { inputs ->
                journalGuard.save(request.existingEntry, inputs.map { it.type }) {
                    inputs.forEach(viewModel::saveJournalEntry)
                    inputs.firstOrNull()?.let { lastJournalType = it.type }
                    journalEditorRequest = null
                    clearJournalAction()
                }
            },
            onDelete = { entryId ->
                journalGuard.delete {
                    viewModel.deleteJournalEntry(entryId)
                    journalEditorRequest = null
                    clearJournalAction()
                }
            },
            sensorSerialProvider = { sensorName.ifBlank { null } }
        )
    }

    // Undo snackbars are shown from the app root (UndoSnackbar), above the navigation bar.
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
        // FAB removed - empty state now has inline cards
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().onGloballyPositioned {
                val position = it.positionInWindow()
                dashboardOrigin = IntOffset(position.x.roundToInt(), position.y.roundToInt())
            }
        ) {
            val latestPoint = remember(glucoseHistory) {
                val tail = glucoseHistory.lastOrNull()
                if (tail == null || glucoseHistory.size < 2) {
                    tail
                } else {
                    val previous = glucoseHistory[glucoseHistory.lastIndex - 1]
                    if (tail.timestamp >= previous.timestamp) tail else glucoseHistory.maxByOrNull { it.timestamp }
                }
            }
            val refreshRevision by UiRefreshBus.revision.collectAsStateWithLifecycle(initialValue = 0L)
            // Resolved in composition, on the main thread; how long it took goes to the trace.
            val (dashboardCurrentSnapshot, dashboardResolveMs) = remember(
                refreshRevision,
                sensorName,
                activeSensorList,
                latestPoint?.timestamp,
                viewMode
            ) {
                val startedMs = android.os.SystemClock.elapsedRealtime()
                CurrentDisplaySource.resolveCurrent(
                    maxAgeMillis = Notify.glucosetimeout,
                    preferredSensorId = sensorName.ifBlank { activeSensorList.firstOrNull() }
                ) to android.os.SystemClock.elapsedRealtime() - startedMs
            }
            // Diagnostics: the reading the dashboard shows once this composition is applied.
            LaunchedEffect(dashboardCurrentSnapshot?.timeMillis, latestPoint?.timestamp) {
                tk.glucodata.ReadingPipelineTrace.displayed(
                    dashboardCurrentSnapshot?.timeMillis ?: 0L,
                    dashboardCurrentSnapshot?.primaryStr,
                    dashboardCurrentSnapshot?.source,
                    latestPoint?.timestamp ?: 0L,
                    dashboardResolveMs,
                )
            }
            val freshnessTick by produceState(
                initialValue = System.currentTimeMillis(),
                key1 = hasSensorContext,
                key2 = dashboardCurrentSnapshot?.timeMillis,
                key3 = lifecycleOwner
            ) {
                if (!hasSensorContext) return@produceState
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    value = System.currentTimeMillis()
                    while (true) {
                        delay(15_000L)
                        value = System.currentTimeMillis()
                    }
                }
            }
            val dashboardDataState = remember(
                hasSensorContext,
                dashboardCurrentSnapshot?.timeMillis,
                latestPoint?.timestamp,
                freshnessTick
            ) {
                DisplayDataState.resolve(
                    sensorPresent = hasSensorContext,
                    currentTimestampMillis = dashboardCurrentSnapshot?.timeMillis ?: 0L,
                    latestHistoryTimestampMillis = latestPoint?.timestamp ?: 0L,
                    nowMillis = freshnessTick
                )
            }
            // The sensor card's out-of-reach prompt, repeated here for the main sensor:
            // the hero only says the value is old, not that the phone cannot get to it.
            // Only this sensor's own readings count: the chart's history and the current
            // value can come from another sensor that is still sending.
            val reachSensor = sensorName.ifBlank { activeSensorList.firstOrNull().orEmpty() }
            val reachRoomSerial = remember(reachSensor, refreshRevision) {
                tk.glucodata.drivers.ManagedSensorRuntime.resolveUiSnapshot(reachSensor, reachSensor)?.serial ?: reachSensor
            }
            val reachLatestReading by remember(reachRoomSerial) {
                tk.glucodata.data.HistoryRepository().getLatestReadingFlowForSensor(reachRoomSerial)
            }.collectAsStateWithLifecycle(initialValue = null)
            val reachOwnCurrentMs = dashboardCurrentSnapshot
                ?.takeIf { SensorIdentity.matches(it.sensorId, reachRoomSerial) }
                ?.timeMillis ?: 0L
            val sensorReach = rememberSensorReach(
                serial = reachSensor,
                lastReadingMs = maxOf(reachOwnCurrentMs, reachLatestReading?.timestamp ?: 0L),
            )
            val showSensorReachPrompt = hasSensorContext &&
                sensorReach.reach == tk.glucodata.drivers.SensorReach.OUT_OF_REACH
            val adaptiveMetrics = rememberAdaptiveWindowMetrics()
            val isLandscape = adaptiveMetrics.isLandscape
            val topContentInset = padding.calculateTopPadding()
            val bottomContentInset = padding.calculateBottomPadding()
            val viewportHeight = remember(maxHeight, topContentInset, bottomContentInset) {
                (maxHeight - topContentInset - bottomContentInset).coerceAtLeast(0.dp)
            }
            val listState = rememberLazyListState()
            val collapseDistancePx = with(LocalDensity.current) { 220.dp.toPx() }
            // Held as a State rather than read through `by`: every consumer of this is
            // inside the chart item, and reading it out here recomposed the whole
            // ~1500-line dashboard body on every scrolled pixel.
            val collapseFractionState = remember(listState, collapseDistancePx, isLandscape) {
                derivedStateOf {
                    if (isLandscape) {
                        1f
                    } else if (listState.firstVisibleItemIndex > 0) {
                        1f
                    } else {
                        (listState.firstVisibleItemScrollOffset / collapseDistancePx).coerceIn(0f, 1f)
                    }
                }
            }
            var isChartExpanded by rememberSaveable(isLandscape) { mutableStateOf(!isLandscape) }
            // Collected rather than keyed on: as a LaunchedEffect key the fraction was
            // read during composition, which is the recomposition-per-frame again. The
            // hysteresis thresholds are unchanged.
            LaunchedEffect(collapseFractionState, isLandscape) {
                if (isLandscape) {
                    isChartExpanded = false
                    return@LaunchedEffect
                }
                snapshotFlow { collapseFractionState.value }.collect { fraction ->
                    isChartExpanded = if (isChartExpanded) fraction < 0.72f else fraction < 0.48f
                }
            }

            val contentHorizontalPadding = when (adaptiveMetrics.layoutDensity) {
                AdaptiveLayoutDensity.Compact -> 12.dp
                AdaptiveLayoutDensity.Regular -> 14.dp
                AdaptiveLayoutDensity.Comfortable -> 16.dp
            }
            val contentGap = contentHorizontalPadding
            val heroFallbackHeight = when (adaptiveMetrics.layoutDensity) {
                AdaptiveLayoutDensity.Compact -> 84.dp
                AdaptiveLayoutDensity.Regular -> 92.dp
                AdaptiveLayoutDensity.Comfortable -> 100.dp
            }
            val dashboardListTopPadding = 16.dp
            val dashboardItemSpacing = 12.dp
            val voiceReadingsStatus = rememberVoiceReadingsStatus()
            val readingsTopSpacing = 0.dp
            val collapsedChartHorizontalPadding = contentHorizontalPadding
            val defaultVisibleReadingRows = when (adaptiveMetrics.layoutDensity) {
                AdaptiveLayoutDensity.Compact -> 3.0f
                AdaptiveLayoutDensity.Regular -> 3.5f
                AdaptiveLayoutDensity.Comfortable -> 4.0f
            }
            val middleVisibleReadingRows = when (adaptiveMetrics.layoutDensity) {
                AdaptiveLayoutDensity.Compact -> 1.0f
                AdaptiveLayoutDensity.Regular -> 1.5f
                AdaptiveLayoutDensity.Comfortable -> 2.0f
            }
            val fallbackReadingRowHeight = when (adaptiveMetrics.layoutDensity) {
                AdaptiveLayoutDensity.Compact -> 56.dp
                AdaptiveLayoutDensity.Regular -> 58.dp
                AdaptiveLayoutDensity.Comfortable -> 60.dp
            }
            val density = LocalDensity.current
            var measuredHeaderHeightPx by rememberSaveable { mutableIntStateOf(0) }
            var measuredReadingBaselineHeightPx by rememberSaveable { mutableIntStateOf(0) }
            val measuredHeaderHeight = with(density) {
                if (measuredHeaderHeightPx > 0) measuredHeaderHeightPx.toDp() else heroFallbackHeight
            }
            val measuredReadingBaselineHeight = with(density) {
                if (measuredReadingBaselineHeightPx > 0) {
                    measuredReadingBaselineHeightPx.toDp()
                } else {
                    fallbackReadingRowHeight
                }
            }

            // --- GESTURE-CONTROLLED CHART EXPANSION (Nested Scroll) ---

            val chartViewportReserve = remember(
                viewportHeight,
                measuredHeaderHeight,
                dashboardListTopPadding,
                dashboardItemSpacing,
                readingsTopSpacing
            ) {
                dashboardListTopPadding +
                    measuredHeaderHeight +
                    dashboardItemSpacing +
                    dashboardItemSpacing +
                    readingsTopSpacing
            }
            // Everything below the reserved header, which the row budgets are counted from.
            val chartViewportHeight = remember(viewportHeight, chartViewportReserve) {
                (viewportHeight - chartViewportReserve).coerceAtLeast(0.dp)
            }
            // Fully expanded still leaves the list's spacing under the range picker, the
            // same gap it has above the pinned stats, rather than running into the bottom.
            val fullscreenChartItemHeight = remember(chartViewportHeight, dashboardItemSpacing) {
                (chartViewportHeight - dashboardItemSpacing).coerceAtLeast(0.dp)
            }
            val boundedFullscreenChartItemHeight = fullscreenChartItemHeight.coerceAtLeast(0.dp)
            val middleChartItemHeight = remember(
                chartViewportHeight,
                boundedFullscreenChartItemHeight,
                measuredReadingBaselineHeight,
                middleVisibleReadingRows
            ) {
                (chartViewportHeight - (measuredReadingBaselineHeight * middleVisibleReadingRows))
                    .coerceIn(0.dp, boundedFullscreenChartItemHeight)
            }
            val boundedMiddleChartItemHeight = middleChartItemHeight
                .coerceAtLeast(0.dp)
                .coerceAtMost(boundedFullscreenChartItemHeight)
            val collapsedChartItemHeight = remember(
                chartViewportHeight,
                boundedMiddleChartItemHeight,
                measuredReadingBaselineHeight,
                defaultVisibleReadingRows
            ) {
                (chartViewportHeight - (measuredReadingBaselineHeight * defaultVisibleReadingRows))
                    .coerceIn(0.dp, boundedMiddleChartItemHeight)
            }
            val boundedCollapsedChartItemHeight = collapsedChartItemHeight
                .coerceAtLeast(0.dp)
                .coerceAtMost(boundedFullscreenChartItemHeight)
            val middleChartBoostDp = (boundedMiddleChartItemHeight - boundedCollapsedChartItemHeight).coerceAtLeast(0.dp)
            val maxChartBoostDp = (boundedFullscreenChartItemHeight - boundedCollapsedChartItemHeight).coerceAtLeast(0.dp)
            val middleChartBoostPx = with(density) { middleChartBoostDp.toPx() }
            val maxChartBoostPx = with(density) { maxChartBoostDp.toPx() }

            val chartBoostState = rememberSaveable { mutableFloatStateOf(0f) }
            val chartExpansionGestureGate = remember { DashboardChartExpansionGestureGate() }

            val scope = rememberCoroutineScope()

            val nestedScrollConnection = remember(maxChartBoostPx, middleChartBoostPx, listState) {
                object : NestedScrollConnection {
                    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                        if (source == NestedScrollSource.UserInput) {
                            chartExpansionGestureGate.onDirectScrollDelta(available.y)
                        }
                        // Dragging UP (scroll delta < 0): Shrink chart first.
                        // 100% absorption means chart shrinks EXACTLY as finger moves, keeping top fixed.
                        // Once boost hits 0, remainders pass to the list for uninterrupted scrolling.
                        val currentBoostPx = chartBoostState.floatValue * maxChartBoostPx
                        if (available.y < 0 && currentBoostPx > 0f && maxChartBoostPx > 0f) {
                            val newBoost = (currentBoostPx + available.y).coerceAtLeast(0f)
                            val consumed = newBoost - currentBoostPx
                            chartBoostState.floatValue = (newBoost / maxChartBoostPx).coerceIn(0f, 1f)
                            return Offset(0f, consumed)
                        }
                        return Offset.Zero
                    }

                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource
                    ): Offset {
                        // Dragging DOWN at top of list: Grow chart 1:1 with finger.
                        // Removing artificial damping so it feels completely free, not restrictive or jiggly.
                        val currentBoostPx = chartBoostState.floatValue * maxChartBoostPx
                        if (
                            chartExpansionGestureGate.allowsExpansion(
                                directUserInput = source == NestedScrollSource.UserInput
                            ) &&
                            available.y > 0 &&
                            maxChartBoostPx > 0f &&
                            listState.firstVisibleItemIndex == 0 &&
                            listState.firstVisibleItemScrollOffset == 0
                        ) {
                            val newBoost = (currentBoostPx + available.y).coerceAtMost(maxChartBoostPx)
                            val consumedY = newBoost - currentBoostPx
                            chartBoostState.floatValue = (newBoost / maxChartBoostPx).coerceIn(0f, 1f)
                            return Offset(0f, consumedY)
                        }
                        return Offset.Zero
                    }

                    override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                        val currentBoostPx = chartBoostState.floatValue * maxChartBoostPx
                        if (currentBoostPx > 0f && maxChartBoostPx > 0f) {
                            val middleAnchor = middleChartBoostPx.coerceIn(0f, maxChartBoostPx)

                            val target = when {
                                // FAST EXIT: extremely strong upward fling → collapse to 0
                                available.y < -3000f -> 0f
                                // GRADUAL EXIT: moderate upward fling → step DOWN one state
                                available.y < -400f -> {
                                    if (currentBoostPx > middleAnchor + 10f) middleAnchor
                                    else 0f
                                }
                                // FAST EXPAND: extremely strong downward fling → jump full expand
                                available.y > 3000f -> maxChartBoostPx
                                // GRADUAL EXPAND: moderate downward fling → step UP one state
                                available.y > 400f -> {
                                    if (currentBoostPx < middleAnchor - 10f) middleAnchor
                                    else maxChartBoostPx
                                }
                                // NO FLING (slow release): position-based zones
                                else -> when {
                                    currentBoostPx <= middleAnchor * 0.5f -> 0f
                                    currentBoostPx < ((middleAnchor + maxChartBoostPx) * 0.5f) -> middleAnchor
                                    else -> maxChartBoostPx
                                }
                            }

                            // Already maxed and flinging down → let list handle overscroll glow
                            if (currentBoostPx >= maxChartBoostPx - 1f && available.y > 0) {
                                return androidx.compose.ui.unit.Velocity.Zero
                            }

                            val isCollapsing = target < currentBoostPx
                            scope.launch {
                                androidx.compose.animation.core.animate(
                                    initialValue = currentBoostPx,
                                    targetValue = target,
                                    animationSpec = androidx.compose.animation.core.spring(
                                        dampingRatio = 0.85f,
                                        stiffness = if (isCollapsing) androidx.compose.animation.core.Spring.StiffnessMedium
                                                    else androidx.compose.animation.core.Spring.StiffnessMediumLow
                                    )
                                ) { value, _ ->
                                    chartBoostState.floatValue = (value / maxChartBoostPx).coerceIn(0f, 1f)
                                }
                            }

                            return if (target == 0f && isCollapsing) androidx.compose.ui.unit.Velocity.Zero else available
                        }
                        return androidx.compose.ui.unit.Velocity.Zero
                    }
                }
            }

            LaunchedEffect(maxChartBoostPx) {
                if (maxChartBoostPx <= 0f) {
                    chartBoostState.floatValue = 0f
                } else {
                    chartBoostState.floatValue = chartBoostState.floatValue.coerceIn(0f, 1f)
                }
            }

            // Same reason as above: keying this on live scroll state read it during
            // composition. Collecting the same values leaves the behaviour identical
            // and the outer body untouched while a scroll is in flight.
            LaunchedEffect(listState, chartBoostState, maxChartBoostPx, middleChartBoostPx) {
                snapshotFlow {
                    SnapInput(
                        scrolling = listState.isScrollInProgress,
                        firstIndex = listState.firstVisibleItemIndex,
                        firstOffset = listState.firstVisibleItemScrollOffset,
                        boost = chartBoostState.floatValue
                    )
                }.collect { input ->
                    if (maxChartBoostPx <= 0f || input.scrolling) return@collect

                    val currentBoostPx = input.boost * maxChartBoostPx
                    if (currentBoostPx <= 1f) {
                        if (input.boost != 0f) chartBoostState.floatValue = 0f
                        return@collect
                    }

                    val middleAnchorPx = middleChartBoostPx.coerceIn(0f, maxChartBoostPx)
                    val shouldCollapseToDefault = input.firstIndex > 0 || input.firstOffset > 0
                    val targetAnchorPx = if (shouldCollapseToDefault) {
                        0f
                    } else {
                        when {
                            currentBoostPx <= middleAnchorPx * 0.5f -> 0f
                            currentBoostPx < ((middleAnchorPx + maxChartBoostPx) * 0.5f) -> middleAnchorPx
                            else -> maxChartBoostPx
                        }
                    }

                    if (abs(targetAnchorPx - currentBoostPx) > 1f) {
                        chartBoostState.floatValue =
                            (targetAnchorPx / maxChartBoostPx).coerceIn(0f, 1f)
                    }
                }
            }



            // --- REUSABLE UI SECTIONS ---


            val recentReadings = remember(consumerHistory) {
                buildDisplayReadings(consumerHistory, limit = 10)
            }
            // Rows drawn vs points the row arrows regress over — see buildTrendHistory.
            // recentReadings stays an exact prefix of this, which is what keeps
            // ReadingRow's `history.drop(index)` aligned to the displayed rows.
            val recentReadingsTrendHistory = remember(consumerHistory) {
                buildTrendHistory(consumerHistory)
            }
            val recentReadingPeers = remember(recentReadings, consumerPeerDisplay) {
                recentReadings.map { reading -> consumerPeerDisplay.peersAt(reading.timestamp) }
            }
            // Per-row Δ: the hero's delta computation anchored at each row's
            // timestamp — over the same unsmoothed history the hero reads, so the
            // newest row and the hero can never disagree.
            // The rows' movement is read once and used twice: the Δ text, and the rate the
            // row's arrow turns by. Only where the number is actually shown, though: with the
            // column off there is nothing for the arrow to contradict, and rebasing it anyway
            // would let a display setting quietly decide what an arrow means.
            //
            // Over [consumerHistory], which is the reading as the app reasons with it. Read
            // from the stored series instead, this Δ was the one number on the screen that
            // ignored the smoothing setting, so the row could state a fall the notification
            // and the delta alarms — computed from the smoothed reading — did not agree with.
            val recentReadingDeltas = remember(
                dashboardRowsShowDelta, recentReadings, consumerHistory, unit, deltaIntervalMinutes, viewMode
            ) {
                if (dashboardRowsShowDelta) {
                    readingDeltas(
                        recentReadings.map { it.timestamp },
                        consumerHistory,
                        tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit),
                        deltaIntervalMinutes,
                        useRaw = viewMode == 1 || viewMode == 3
                    )
                } else {
                    emptyList()
                }
            }
            val recentReadingDeltaTexts = remember(recentReadingDeltas) {
                recentReadingDeltas.map { it?.text }
            }
            // The row's peer arrows regress over these points, so they read the same
            // smoothed series as the peer values beside them.
            val peerSeriesById = remember(consumerPeerDisplay) {
                consumerPeerDisplay.series.associateBy { it.sensorId }
            }
            val recentReadingJournalEntries = remember(recentReadings, consumerHistory, dashboardJournalEntries) {
                groupJournalEntriesByReading(recentReadings, dashboardJournalEntries, history = consumerHistory)
            }
            val journalOnlyRows = remember(recentReadings, recentReadingJournalEntries, dashboardJournalEntries) {
                journalRowsAfterReadings(
                    entries = dashboardJournalEntries,
                    readingEntries = recentReadingJournalEntries,
                    newestReadingMillis = recentReadings.maxOfOrNull { it.timestamp }
                )
            }
            val journalOnlyRowsContent: (@Composable () -> Unit)? = if (journalOnlyRows.isEmpty()) {
                null
            } else {
                {
                    // One past the end while readings follow, so the last of these draws the
                    // divider above them.
                    val rowCount = journalOnlyRows.size + if (recentReadings.isEmpty()) 0 else 1
                    journalOnlyRows.forEachIndexed { index, row ->
                        key(row.timestamp) {
                            JournalTimelineRow(
                                timestamp = row.timestamp,
                                unit = unit,
                                journalEntries = row.entries,
                                journalPresetsById = journalPresetsById,
                                journalFoodsById = journalFoodsById,
                                onJournalEntryClick = { entry ->
                                    lastJournalType = entry.type
                                    clearJournalAction()
                                    journalEditorRequest = JournalEditorRequest(entry.type, entry.timestamp, entry)
                                },
                                onAddJournalEntry = {
                                    clearJournalAction()
                                    journalEditorRequest = JournalEditorRequest(lastJournalType, row.timestamp)
                                },
                                index = index,
                                totalCount = rowCount,
                                reserveValueSlot = false
                            )
                        }
                    }
                }
            }
            // Calibrating needs a sensor, whatever history is still on screen.
            val hasVisibleReadingContent = hasSensorContext &&
                (dashboardDataState.isFresh || recentReadings.isNotEmpty())

            val triggerCalibrationIfEnabled: (CalibrationSheetState) -> Unit = { state ->
                val targetSensorId = when (state) {
                    is CalibrationSheetState.New -> state.sensorId
                    is CalibrationSheetState.Edit -> state.entity.sensorId
                    CalibrationSheetState.Hidden -> ""
                }
                val targetRawMode = when (state) {
                    is CalibrationSheetState.New -> {
                        val targetMode = state.viewModeOverride ?: viewMode
                        targetMode == 1 || targetMode == 3
                    }
                    is CalibrationSheetState.Edit -> state.entity.isRawMode
                    CalibrationSheetState.Hidden -> false
                }
                if (tk.glucodata.data.calibration.CalibrationManager.isEnabledForMode(targetRawMode, targetSensorId)) {
                    onTriggerCalibration(state)
                }
            }

        // Compute calibrated value for current reading (respects viewMode)
            val isRawModeHero = viewMode == 1 || viewMode == 3
            val calibrationSensorId = sensorName.ifBlank { null }
            val calibratedValue = remember(
                latestPoint,
                viewMode,
                calibrationSensorId,
                predictionCalibrationRefresh,
                calibrationRevision
            ) {
                latestPoint?.let { point ->
                    SealedGlucoseValue.calibratedFor(
                        point = point,
                        isRawMode = isRawModeHero,
                        sensorId = calibrationSensorId
                    )
                }
            }

        // --- LAYOUT LOGIC ---

        // Empty state check
            if (isLoading) {
            Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
            } else if (glucoseHistory.isEmpty() && !hasSensorContext && !sensorSetupSkipped) {
            tk.glucodata.ui.components.DashboardEmptyState(
                allowedTypes = addableSensorTypes,
                // It turns the journal on, which a restricted phone may have closed.
                onContinueWithoutSensor = if (restrictedMode.canEditJournal) viewModel::skipSensorSetup else null,
                onSensorSelected = { type ->
                    when (type) {
                        tk.glucodata.ui.components.SensorType.SIBIONICS -> showSibionicsWizard = true
                        tk.glucodata.ui.components.SensorType.LIBRE -> showLibreWizard = true
                    tk.glucodata.ui.components.SensorType.DEXCOM -> showDexcomWizard = true
                    tk.glucodata.ui.components.SensorType.ACCUCHEK -> showAccuChekWizard = true
                    tk.glucodata.ui.components.SensorType.CARESENS_AIR -> showCareSensAirWizard = true
                    tk.glucodata.ui.components.SensorType.AIDEX -> showAiDexWizard = true
                    tk.glucodata.ui.components.SensorType.ICANHEALTH -> showICanHealthWizard = true
                    tk.glucodata.ui.components.SensorType.MQ -> showMQWizard = true
                        tk.glucodata.ui.components.SensorType.ANYTIME -> showAnytimeWizard = true
                        tk.glucodata.ui.components.SensorType.OTTAI -> showOttaiWizard = true
                        tk.glucodata.ui.components.SensorType.MEDTRUM -> showMedtrumWizard = true
                        tk.glucodata.ui.components.SensorType.BIOE -> showBioeWizard = true
                        tk.glucodata.ui.components.SensorType.SCGM -> showScgmWizard = true
                        tk.glucodata.ui.components.SensorType.NOVO -> showNovoWizard = true
                        tk.glucodata.ui.components.SensorType.ZIKI -> showZikiWizard = true
                }
            },
                // Importing writes history, which needs full mode like the settings import.
                onImportHistory = if (restrictedMode.locked) null else {
                    {
                    importLauncher.launch(
                        arrayOf(
                            "application/json",
                            "application/gzip",
                            "application/zstd",
                            "text/csv",
                            "text/comma-separated-values",
                            "text/tab-separated-values",
                            "*/*"
                        )
                    )
                    }
                },
                modifier = Modifier
                    .padding(padding),
                readinessContent = {
                    DashboardCgmReadinessBanner(onOpenReadiness = onNavigateToReadiness)
                    if (appUpdateBannerVisible) {
                        DashboardAppUpdateBanner(
                            modifier = Modifier.padding(top = 12.dp),
                            onOpenAppUpdates = onNavigateToAppUpdates
                        )
                    }
                    if (stateDoseHintProfileNoticeDue) {
                        StateDoseHintProfileBanner(
                            modifier = Modifier.padding(top = 12.dp),
                            onAcknowledge = { viewModel.acknowledgeStateDoseHintProfileNotice() },
                            onOpenModelProfile = onNavigateToPredictionModelProfile
                        )
                    }
                }
            )
            } else if (isLandscape) {
            // LANDSCAPE: SPLIT VIEW
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = contentHorizontalPadding),
                horizontalArrangement = Arrangement.spacedBy(contentGap)
            ) {
                // Left Pane: Status + Info + History (Scrollable)
                LazyColumn(
                    modifier = Modifier.weight(0.25f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top = 16.dp, bottom = 16.dp)
                ) {
                     item {
                        FontScaleCap {
                            DashboardCombinedHeader(
                                currentGlucose = currentGlucose,
                                currentRate = currentRate,
                                viewMode = viewMode,
                                latestPoint = latestPoint,
                                sensorName = sensorName,
                                daysRemaining = daysRemaining,
                                activeSensors = activeSensorList,
                                sensorStatus = sensorStatus,
                                sensorProgress = sensorProgress,
                                sensorHoursRemaining = sensorHoursRemaining,
                                currentDay = currentDay,
                                history = glucoseHistory, // Trend must see measured data: visual smoothing
                                // reshapes the recent slope, and the notification/broadcast
                                // arrow computes from unsmoothed history
                                calibratedValue = calibratedValue,
                                currentSnapshot = dashboardCurrentSnapshot,
                                dataState = dashboardDataState,
                                peerReadings = peerCurrentReadings,
                                onPeerReadingClick = { viewModel.promoteSensorToPrimary(it) },
                                isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit),
                                targetLow = targetLow,
                                targetHigh = targetHigh,
                                veryLowThreshold = veryLowThreshold,
                                veryHighThreshold = veryHighThreshold,
                                valueRangeColorsEnabled = glucoseRangeColorsDisplayEnabled,
                                showDelta = dashboardShowDelta,
                                showReadingAge = dashboardShowReadingAge,
                                deltaIntervalMinutes = deltaIntervalMinutes,
                                arrowForecastColorsEnabled = glucoseArrowForecastEnabled,
                                quietWindowUntilMs = quietWindowUntilMs,
                                onQuietWindowClick = onNavigateToQuietWindow,
                                onAddSensorClick = onNavigateToSensors,
                                onSensorCardClick = onSensorHeaderClick,
                                sensorControlsExpanded = sensorControlsExpanded.takeIf { canManageSensorsHere },
                                sensorControlsExpansion = sensorControlsExpansion.takeIf { canManageSensorsHere },
                                onSensorControlsAnchor = if (canManageSensorsHere) {
                                    { sensorControlsAnchor = it }
                                } else null,
                                onHeroClick = {
                                    val autoVal = latestPoint?.value ?: tk.glucodata.GlucoseValueParser.parseFirstOrZero(currentGlucose)
                                    val rawVal = latestPoint?.rawValue ?: autoVal
                                    triggerCalibrationIfEnabled(
                                        CalibrationSheetState.New(
                                            autoVal,
                                            rawVal,
                                            latestPoint?.timestamp ?: System.currentTimeMillis(),
                                            latestPoint?.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                        )
                                    )
                                }
                            )
                        }
                    }

                    if (showSensorReachPrompt) {
                        item(key = "sensor-reach") {
                            SensorOutOfReachChip(
                                state = sensorReach,
                                host = SensorReachPromptHost.DASHBOARD,
                                onClick = onNavigateToSensors,
                                modifier = Modifier.fillMaxWidth().animateItem(),
                            )
                        }
                    }

                    // Pinned metrics live in the narrow left column here, two rows of
                    // two, rather than four cells squeezed across it.
                    if (showPinnedStats) {
                        item {
                            FontScaleCap {
                                tk.glucodata.ui.stats.PinnedStatsStrip(
                                    rows = 2,
                                    windowState = pinnedStatsWindow
                                )
                            }
                        }
                    }


                    item {
                        DashboardCgmReadinessBanner(onOpenReadiness = onNavigateToReadiness)
                    }

                    if (appUpdateBannerVisible) {
                        item {
                            DashboardAppUpdateBanner(onOpenAppUpdates = onNavigateToAppUpdates)
                        }
                    }

                    if (stateDoseHintProfileNoticeDue) {
                        item {
                            StateDoseHintProfileBanner(
                                onAcknowledge = { viewModel.acknowledgeStateDoseHintProfileNotice() },
                                onOpenModelProfile = onNavigateToPredictionModelProfile
                            )
                        }
                    }

                    item {
                        RecentReadingsCard(
                            recentReadings = recentReadings,
                            unit = unit,
                            viewMode = viewMode,
                            footerLabel = stringResource(R.string.historyname),
                            onViewHistory = onNavigateToHistory,
                            leadingRows = journalOnlyRowsContent
                        ) { index, item ->
                            ReadingRow(
                                point = item,
                                unit = unit,
                                viewMode = viewMode,
                                index = index,
                                totalCount = recentReadings.size,
                                history = recentReadingsTrendHistory,
                                deltaText = recentReadingDeltaTexts.getOrNull(index),
                                deltaRateMgdlPerMinute = recentReadingDeltas.getOrNull(index)?.rateMgdlPerMinute,
                                peerReadings = recentReadingPeers.getOrNull(index).orEmpty(),
                                peerSeries = peerSeriesById,
                                multiSensorActive = multiSensorActive,
                                sensorId = sensorName,
                                calibrations = calibrations,
                                journalEntries = recentReadingJournalEntries[item.timestamp].orEmpty(),
                                journalPresetsById = journalPresetsById,
                                journalChipExpanded = false,
                                onJournalEntryClick = { entry ->
                                    lastJournalType = entry.type
                                    clearJournalAction()
                                    journalEditorRequest = JournalEditorRequest(entry.type, entry.timestamp, entry)
                                },
                                showLeadingAction = journalEnabled,
                                leadingActionEmphasis = if (index == 0) 1f else 0.38f,
                                onLeadingActionClick = if (journalEnabled) {
                                    {
                                        clearJournalAction()
                                        val rowGlucoseMgDl = if (tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit)) {
                                            tk.glucodata.ui.util.GlucoseFormatter.mmolToMg(item.value)
                                        } else {
                                            item.value
                                        }
                                        journalEditorRequest = JournalEditorRequest(
                                            type = lastJournalType,
                                            timestamp = item.timestamp,
                                            suggestedGlucoseMgDl = rowGlucoseMgDl,
                                            suggestedChartAnchorGlucoseMgDl = rowGlucoseMgDl
                                                .takeIf { lastJournalType == JournalEntryType.FINGERSTICK }
                                        )
                                    }
                                } else {
                                    null
                                },
                                onValueClick = {
                                    clearJournalAction()
                                    triggerCalibrationIfEnabled(
                                        CalibrationSheetState.New(
                                            item.value,
                                            item.rawValue,
                                            item.timestamp,
                                            item.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                        )
                                    )
                                },
                                onSensorValueClick = { reading ->
                                    clearJournalAction()
                                    val readingSensorId = reading.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                    val readingViewMode = sensorViewModes.entries.firstOrNull { (sensorId, _) ->
                                        SensorIdentity.matches(sensorId, readingSensorId)
                                    }?.value ?: viewMode
                                    triggerCalibrationIfEnabled(
                                        CalibrationSheetState.New(
                                            auto = reading.value,
                                            raw = reading.rawValue,
                                            timestamp = reading.timestamp,
                                            sensorId = readingSensorId,
                                            viewModeOverride = readingViewMode
                                        )
                                    )
                                },
                                // Restricted mode: deleting readings is data clearing, as in History.
                                onDeleteReading = if (restrictedMode.canClearData) {
                                    { point -> viewModel.deleteHistoryReading(point, sensorName) }
                                } else {
                                    null
                                },
                                modifier = Modifier
                            )
                        }
                    }
                }

                // Right pane: the chart really is the whole pane in landscape, so it is
                // drawn full-bleed (expandedProgress = 1) rather than as an inset card
                // floating inside its own container. Pinned metrics ride underneath it.
                Column(
                    modifier = Modifier
                        .weight(0.75f)
                        .fillMaxHeight()
                        // The scaffold only consumes the top inset, so the bottom one has
                        // to be taken here or the strip sits under the gesture bar.
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                        .padding(top = 8.dp, bottom = 8.dp)
                ) {
                        Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                            // Sensor role changes keep the existing viewport and plot state.
                            key(Unit) {
                                FontScaleCap {
                                    DashboardChartSection(
                                        headerAccessory = voiceReadingsStatus?.let { voice ->
                                            { compact -> VoiceReadingsChartPill(voice, compact) }
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                        glucoseHistory = glucoseHistory,
                                        primarySensorId = sensorName,
                                        dataBounds = chartDataBounds,
                                        onVisibleRangeChanged = viewModel::onChartViewportChanged,
                                        multiSensorDisplay = multiSensorDisplay,
                                        mainSensorOwnership = mainSensorOwnership,
                                        peerPredictionSeries = peerPredictionSeries,
                                        journalMarkers = journalChartMarkers,
                                        activeInsulinSummary = activeInsulinSummary,
                                        activeCarbsGrams = activeCarbsGrams,
                                        stateDoseHint = stateDoseHint,
                                        activeInsulinFromRemote = activeInsulinFromRemote,
                                        showEiob = journalEiobDisplayEnabled,
                                        appChartRangeColors = appChartRangeColorsEnabled,
                                        predictionSeries = predictionSeries,
                                        graphSmoothingMinutes = visualSmoothingMinutes,
                                        graphCollapseMinutes = visualCollapseMinutes,
                                        previewWindowMode = previewWindowMode,
                                        graphLow = graphLow,
                                        graphHigh = graphHigh,
                                        targetLow = targetLow,
                                        targetHigh = targetHigh,
                                        unit = unit,
                                        veryLowThreshold = veryLowThreshold,
                                        veryHighThreshold = veryHighThreshold,
                                        calibrations = calibrations,
                                        viewMode = viewMode,
                                        onTimeRangeSelected = { timeRange = it },
                                        selectedTimeRange = timeRange,
                                        isExpanded = true,
                                        expandedProgress = 1f,
                                        expandedUnderlayBottom = 0.dp,
                                        onToggleExpanded = null,
                                        onPointClick = { point ->
                                            clearJournalAction()
                                            triggerCalibrationIfEnabled(
                                                CalibrationSheetState.New(
                                                    point.value,
                                                    point.rawValue,
                                                    point.timestamp,
                                                    point.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                                )
                                            )
                                        },
                                        onCalibrationClick = { cal ->
                                            clearJournalAction()
                                            triggerCalibrationIfEnabled(CalibrationSheetState.Edit(cal))
                                        },
                                        onTimelineTap = { suggestion ->
                                            if (journalEnabled) {
                                                showJournalAction(suggestion)
                                            }
                                        },
                                        journalActionTimestamp = if (journalEnabled) journalActionTimestamp else null,
                                        journalActionDisplayValue = if (journalEnabled) journalActionSuggestedDisplayValue else null,
                                        journalActionAnchor = journalActionAnchor,
                                        onDismissJournalAction = { clearJournalAction() },
                                        onJournalMarkerClick = { entryId ->
                                            journalEntriesById[entryId]?.let { entry ->
                                                clearJournalAction()
                                                lastJournalType = entry.type
                                                journalEditorRequest = JournalEditorRequest(entry.type, entry.timestamp, entry)
                                            }
                                        },
                                        onViewportSnapshotChanged = { dashboardChartViewport = it }
                                    )
                                }
                            }
                            JournalFloatingActionMenu(
                                selectedTimestamp = journalActionTimestamp?.takeIf { journalEnabled },
                                anchor = journalActionAnchor,
                                onDismissRequest = { clearJournalAction() },
                                onTypeSelected = { type, actionTimestamp ->
                                    lastJournalType = type
                                    val suggestedGlucoseMgDl = journalActionSuggestedGlucoseMgDl
                                    val suggestedAmountFraction = journalActionSuggestedAmountFraction
                                    clearJournalAction()
                                    journalEditorRequest = JournalEditorRequest(
                                        type = type,
                                        timestamp = actionTimestamp,
                                        suggestedGlucoseMgDl = suggestedGlucoseMgDl,
                                        suggestedChartAnchorGlucoseMgDl = suggestedGlucoseMgDl,
                                        suggestedAmountFraction = suggestedAmountFraction
                                    )
                                }
                            )
                        }

                }
            }
            } else {
            // PORTRAIT: UNIFIED VERTICAL SCROLL
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(listState, chartExpansionGestureGate) {
                        awaitEachGesture {
                            awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            chartExpansionGestureGate.onGestureStarted(
                                startedAtTop = listState.firstVisibleItemIndex == 0 &&
                                    listState.firstVisibleItemScrollOffset == 0,
                                chartExpanded = chartBoostState.floatValue > 0f
                            )
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                } while (event.changes.any { it.pressed })
                            } finally {
                                chartExpansionGestureGate.onGestureEnded()
                            }
                        }
                    }
                    .nestedScroll(nestedScrollConnection)
                    .padding(padding),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(dashboardItemSpacing),
                contentPadding = PaddingValues(top = dashboardListTopPadding, bottom = 12.dp)
            ) {
                item {
                    Box(
                        modifier = Modifier.padding(horizontal = contentHorizontalPadding)
                            .onSizeChanged { measuredHeaderHeightPx = it.height }
                    ) {
                        FontScaleCap {
                            DashboardCombinedHeader(
                                currentGlucose = currentGlucose,
                                currentRate = currentRate,
                                viewMode = viewMode,
                                latestPoint = latestPoint,
                                sensorName = sensorName,
                                daysRemaining = daysRemaining,
                                activeSensors = activeSensorList,
                                sensorStatus = sensorStatus,
                                sensorProgress = sensorProgress,
                                sensorHoursRemaining = sensorHoursRemaining,
                                currentDay = currentDay,
                                history = glucoseHistory, // Trend must see measured data: visual smoothing
                                // reshapes the recent slope, and the notification/broadcast
                                // arrow computes from unsmoothed history
                                calibratedValue = calibratedValue,
                                currentSnapshot = dashboardCurrentSnapshot,
                                dataState = dashboardDataState,
                                peerReadings = peerCurrentReadings,
                                onPeerReadingClick = { viewModel.promoteSensorToPrimary(it) },
                                isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit),
                                targetLow = targetLow,
                                targetHigh = targetHigh,
                                veryLowThreshold = veryLowThreshold,
                                veryHighThreshold = veryHighThreshold,
                                valueRangeColorsEnabled = glucoseRangeColorsDisplayEnabled,
                                showDelta = dashboardShowDelta,
                                showReadingAge = dashboardShowReadingAge,
                                deltaIntervalMinutes = deltaIntervalMinutes,
                                arrowForecastColorsEnabled = glucoseArrowForecastEnabled,
                                quietWindowUntilMs = quietWindowUntilMs,
                                onQuietWindowClick = onNavigateToQuietWindow,
                                onAddSensorClick = onNavigateToSensors,
                                onSensorCardClick = onSensorHeaderClick,
                                sensorControlsExpanded = sensorControlsExpanded.takeIf { canManageSensorsHere },
                                sensorControlsExpansion = sensorControlsExpansion.takeIf { canManageSensorsHere },
                                onSensorControlsAnchor = if (canManageSensorsHere) {
                                    { sensorControlsAnchor = it }
                                } else null,
                                onHeroClick = {
                                    val autoVal = latestPoint?.value ?: tk.glucodata.GlucoseValueParser.parseFirstOrZero(currentGlucose)
                                    val rawVal = latestPoint?.rawValue ?: autoVal
                                    triggerCalibrationIfEnabled(
                                        CalibrationSheetState.New(
                                            autoVal,
                                            rawVal,
                                            latestPoint?.timestamp ?: System.currentTimeMillis(),
                                            latestPoint?.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                        )
                                    )
                                }
                            )
                        }
                    }
                }

                if (showSensorReachPrompt) {
                    item(key = "sensor-reach") {
                        SensorOutOfReachChip(
                            state = sensorReach,
                            host = SensorReachPromptHost.DASHBOARD,
                            onClick = onNavigateToSensors,
                            modifier = Modifier
                                .animateItem()
                                .padding(horizontal = contentHorizontalPadding)
                                .fillMaxWidth(),
                        )
                    }
                }

                item {
                    DashboardCgmReadinessBanner(
                        modifier = Modifier.padding(horizontal = contentHorizontalPadding),
                        onOpenReadiness = onNavigateToReadiness
                    )
                }

                if (appUpdateBannerVisible) {
                    item {
                        DashboardAppUpdateBanner(
                            modifier = Modifier.padding(horizontal = contentHorizontalPadding),
                            onOpenAppUpdates = onNavigateToAppUpdates
                        )
                    }
                }

                item {
                    // Every scroll-driven value is read here rather than in the screen
                    // body, so a scroll invalidates this item and nothing else.
                    val collapseFraction = collapseFractionState.value
                    val chartBoostProgress = chartBoostState.floatValue
                    val chartHeightBoostDp = with(density) {
                        (chartBoostProgress * maxChartBoostPx).toDp()
                    }
                    // The card's inset and its colour used to be animated by two springs
                    // of different stiffness. Mid-transition the chart was already inset
                    // while still painted the screen background — the stray patch of
                    // shade during expand and collapse. One spring drives both now, so
                    // the shape and the colour can no longer disagree.
                    val animatedCollapse by animateFloatAsState(
                        targetValue = collapseFraction,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        ),
                        label = "DashboardChartCollapse"
                    )
                    val expandedProgress = (1f - animatedCollapse).coerceIn(0f, 1f)

                    // Portrait chart sizing is anchored to explicit visible-row budgets:
                    // top state shows ~3-4 rows, middle shows ~1-2, fullscreen hides the list.
                    val chartItemHeightTarget = (boundedCollapsedChartItemHeight + chartHeightBoostDp)
                        .coerceIn(boundedCollapsedChartItemHeight, boundedFullscreenChartItemHeight)
                    val animatedChartHorizontalPadding = collapsedChartHorizontalPadding * animatedCollapse
                    val animatedChartItemHeight by animateDpAsState(
                                targetValue = chartItemHeightTarget,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessLow
                        ),
                        label = "DashboardChartItemHeight"
                                )
                    Box(
                        modifier = Modifier
                            // Under every other item: expanded, the chart's grid carries on
                            // behind the hero above and the readings below, and those cards
                            // have to land on top of it, not under it.
                            .zIndex(-1f)
                            .padding(horizontal = animatedChartHorizontalPadding.coerceAtLeast(0.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(animatedChartItemHeight)
                        ) {
                            // Sensor role changes keep the existing viewport and plot state.
                            key(Unit) {
                                FontScaleCap {
                                    DashboardChartSection(
                                        headerAccessory = voiceReadingsStatus?.let { voice ->
                                            { compact -> VoiceReadingsChartPill(voice, compact) }
                                        },
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(bottom = 0.dp),
                                        glucoseHistory = glucoseHistory,
                                        primarySensorId = sensorName,
                                        dataBounds = chartDataBounds,
                                        onVisibleRangeChanged = viewModel::onChartViewportChanged,
                                        multiSensorDisplay = multiSensorDisplay,
                                        mainSensorOwnership = mainSensorOwnership,
                                        peerPredictionSeries = peerPredictionSeries,
                                        journalMarkers = journalChartMarkers,
                                        activeInsulinSummary = activeInsulinSummary,
                                        activeCarbsGrams = activeCarbsGrams,
                                        stateDoseHint = stateDoseHint,
                                        activeInsulinFromRemote = activeInsulinFromRemote,
                                        showEiob = journalEiobDisplayEnabled,
                                        appChartRangeColors = appChartRangeColorsEnabled,
                                        predictionSeries = predictionSeries,
                                        graphSmoothingMinutes = visualSmoothingMinutes,
                                        graphCollapseMinutes = visualCollapseMinutes,
                                        previewWindowMode = previewWindowMode,
                                        graphLow = graphLow,
                                        graphHigh = graphHigh,
                                        targetLow = targetLow,
                                        targetHigh = targetHigh,
                                        unit = unit,
                                        veryLowThreshold = veryLowThreshold,
                                        veryHighThreshold = veryHighThreshold,
                                        calibrations = calibrations,
                                        viewMode = viewMode,
                                        onTimeRangeSelected = { timeRange = it },
                                        selectedTimeRange = timeRange,
                                        isExpanded = isChartExpanded,
                                        expandedProgress = expandedProgress,
                                        expandedUnderlayBottom = 0.dp,
                                        onToggleExpanded = null,
                                        chartBoostProgress = chartBoostProgress,
                                        // A whole viewport each way reaches the list's edges
                                        // from anywhere the chart can sit; the list clips it.
                                        backdropBleed = viewportHeight,
                                        backdropContentInset = contentHorizontalPadding,
                                        onPointClick = { point ->
                                            clearJournalAction()
                                            triggerCalibrationIfEnabled(
                                                CalibrationSheetState.New(
                                                    point.value,
                                                    point.rawValue,
                                                    point.timestamp,
                                                    point.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                                )
                                            )
                                        },
                                        onCalibrationClick = { cal ->
                                            clearJournalAction()
                                            triggerCalibrationIfEnabled(CalibrationSheetState.Edit(cal))
                                        },
                                        onTimelineTap = { suggestion ->
                                            if (journalEnabled) {
                                                showJournalAction(suggestion)
                                            }
                                        },
                                        journalActionTimestamp = if (journalEnabled) journalActionTimestamp else null,
                                        journalActionDisplayValue = if (journalEnabled) journalActionSuggestedDisplayValue else null,
                                        journalActionAnchor = journalActionAnchor,
                                        onDismissJournalAction = { clearJournalAction() },
                                        onJournalMarkerClick = { entryId ->
                                            journalEntriesById[entryId]?.let { entry ->
                                                clearJournalAction()
                                                lastJournalType = entry.type
                                                journalEditorRequest = JournalEditorRequest(entry.type, entry.timestamp, entry)
                                            }
                                        },
                                        onViewportSnapshotChanged = { dashboardChartViewport = it }
                                    )
                                }
                            }
                            JournalFloatingActionMenu(
                                selectedTimestamp = journalActionTimestamp?.takeIf { journalEnabled },
                                anchor = journalActionAnchor,
                                onDismissRequest = { clearJournalAction() },
                                onTypeSelected = { type, actionTimestamp ->
                                    lastJournalType = type
                                    val suggestedGlucoseMgDl = journalActionSuggestedGlucoseMgDl
                                    val suggestedAmountFraction = journalActionSuggestedAmountFraction
                                    clearJournalAction()
                                    journalEditorRequest = JournalEditorRequest(
                                        type = type,
                                        timestamp = actionTimestamp,
                                        suggestedGlucoseMgDl = suggestedGlucoseMgDl,
                                        suggestedChartAnchorGlucoseMgDl = suggestedGlucoseMgDl,
                                        suggestedAmountFraction = suggestedAmountFraction
                                    )
                                }
                            )
                        }
                    }

                    // Shares the chart's item so the gap above it can be set here. It is the
                    // list's own spacing: the strip sits as far from the range picker as
                    // the readings sit from the strip, collapsed or expanded.
                    if (showPinnedStats) {
                        FontScaleCap {
                            tk.glucodata.ui.stats.PinnedStatsStrip(
                                modifier = Modifier.padding(
                                    start = contentHorizontalPadding,
                                    end = contentHorizontalPadding,
                                    top = dashboardItemSpacing
                                ),
                                windowState = pinnedStatsWindow
                            )
                        }
                    }
}


                item {
                    Column(modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .padding(
                                start = contentHorizontalPadding,
                                top = readingsTopSpacing,
                                end = contentHorizontalPadding
                            )
                    ) {
                        RecentReadingsCard(
                            recentReadings = recentReadings,
                            unit = unit,
                            viewMode = viewMode,
                            footerLabel = stringResource(R.string.historyname),
                            onViewHistory = onNavigateToHistory,
                            leadingRows = journalOnlyRowsContent
                        ) { index, item ->
                            ReadingRow(
                                point = item,
                                unit = unit,
                                viewMode = viewMode,
                                index = index,
                                totalCount = recentReadings.size,
                                history = recentReadingsTrendHistory,
                                deltaText = recentReadingDeltaTexts.getOrNull(index),
                                deltaRateMgdlPerMinute = recentReadingDeltas.getOrNull(index)?.rateMgdlPerMinute,
                                peerReadings = recentReadingPeers.getOrNull(index).orEmpty(),
                                peerSeries = peerSeriesById,
                                multiSensorActive = multiSensorActive,
                                sensorId = sensorName,
                                calibrations = calibrations,
                                journalEntries = recentReadingJournalEntries[item.timestamp].orEmpty(),
                                journalPresetsById = journalPresetsById,
                                journalChipExpanded = false,
                                onJournalEntryClick = { entry ->
                                    lastJournalType = entry.type
                                    clearJournalAction()
                                    journalEditorRequest = JournalEditorRequest(entry.type, entry.timestamp, entry)
                                },
                                showLeadingAction = journalEnabled,
                                leadingActionEmphasis = if (index == 0) 1f else 0.38f,
                                onLeadingActionClick = if (journalEnabled) {
                                    {
                                        clearJournalAction()
                                        val rowGlucoseMgDl = if (tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit)) {
                                            tk.glucodata.ui.util.GlucoseFormatter.mmolToMg(item.value)
                                        } else {
                                            item.value
                                        }
                                        journalEditorRequest = JournalEditorRequest(
                                            type = lastJournalType,
                                            timestamp = item.timestamp,
                                            suggestedGlucoseMgDl = rowGlucoseMgDl,
                                            suggestedChartAnchorGlucoseMgDl = rowGlucoseMgDl
                                                .takeIf { lastJournalType == JournalEntryType.FINGERSTICK }
                                        )
                                    }
                                } else {
                                    null
                                },
                                onValueClick = {
                                    clearJournalAction()
                                    triggerCalibrationIfEnabled(
                                        CalibrationSheetState.New(
                                            item.value,
                                            item.rawValue,
                                            item.timestamp,
                                            item.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                        )
                                    )
                                },
                                onSensorValueClick = { reading ->
                                    clearJournalAction()
                                    val readingSensorId = reading.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                    val readingViewMode = sensorViewModes.entries.firstOrNull { (sensorId, _) ->
                                        SensorIdentity.matches(sensorId, readingSensorId)
                                    }?.value ?: viewMode
                                    triggerCalibrationIfEnabled(
                                        CalibrationSheetState.New(
                                            auto = reading.value,
                                            raw = reading.rawValue,
                                            timestamp = reading.timestamp,
                                            sensorId = readingSensorId,
                                            viewModeOverride = readingViewMode
                                        )
                                    )
                                },
                                // Restricted mode: deleting readings is data clearing, as in History.
                                onDeleteReading = if (restrictedMode.canClearData) {
                                    { point -> viewModel.deleteHistoryReading(point, sensorName) }
                                } else {
                                    null
                                },
                                onBaselineHeightMeasured = if (index == 0) {
                                    { measuredReadingBaselineHeightPx = it }
                                } else {
                                    null
                                },
                                modifier = Modifier
                            )
                        }
                    }
                    }
                }

                // Calibrations Card
                item {
                    Box(modifier = Modifier.padding(horizontal = contentHorizontalPadding)) {
                        CalibrationsCard(
                            viewMode = viewMode,
                            isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit),
                            sensorId = sensorName,
                            showEmptyAction = hasVisibleReadingContent,
                            onAddCalibration = {
                                val autoVal = latestPoint?.value ?: tk.glucodata.GlucoseValueParser.parseFirstOrZero(currentGlucose)
                                val rawVal = latestPoint?.rawValue ?: autoVal
                                triggerCalibrationIfEnabled(
                                    CalibrationSheetState.New(
                                        autoVal,
                                        rawVal,
                                        latestPoint?.timestamp ?: System.currentTimeMillis(),
                                        latestPoint?.sensorSerial?.takeIf { it.isNotBlank() } ?: sensorName
                                    )
                                )
                            },
                            onEditCalibration = { cal ->
                                triggerCalibrationIfEnabled(CalibrationSheetState.Edit(cal))
                            },
                            onViewHistory = onNavigateToCalibrations
                        )
                    }
                }
            }
            }

            if (journalEnabled && journalDashboardQuickAdd && journalEditable) {
                JournalExpandableFab(
                    expanded = dashboardFabExpanded,
                    onExpandedChange = {
                        dashboardFabExpanded = it
                        if (it) clearJournalAction()
                    },
                    onTypeSelected = { type ->
                        dashboardFabExpanded = false
                        clearJournalAction()
                        lastJournalType = type
                        val selection = dashboardChartViewport?.selectedPoint
                        val suggestedGlucoseMgDl = selection?.value
                            ?.takeIf { type == JournalEntryType.FINGERSTICK && !journalQuickAddAlwaysNow }
                            ?.let {
                                if (tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit)) {
                                    tk.glucodata.ui.util.GlucoseFormatter.mmolToMg(it)
                                } else {
                                    it
                                }
                            }
                        journalEditorRequest = JournalEditorRequest(
                            type = type,
                            timestamp = journalQuickAddTimestamp(
                                selection?.timestamp,
                                System.currentTimeMillis(),
                                journalQuickAddAlwaysNow
                            ),
                            suggestedGlucoseMgDl = suggestedGlucoseMgDl,
                            suggestedChartAnchorGlucoseMgDl = suggestedGlucoseMgDl
                        )
                    },
                    // The centre trough keeps the FAB clear of timestamps and glucose values.
                    modifier = Modifier.align(Alignment.BottomCenter),
                    horizontalAlignment = Alignment.CenterHorizontally
                )
            }
            if (canManageSensorsHere) {
                DashboardSensorControlsOverlay(
                    anchor = { sensorControlsAnchor },
                    origin = { dashboardOrigin },
                    expanded = sensorControlsExpanded,
                    expansion = sensorControlsExpansion,
                    onDismiss = dismissSensorControls
                ) { revealBottom, containerColor ->
                    DashboardSensorControls(availableSensors, revealBottom, containerColor)
                }
            }
        }
    }

}
