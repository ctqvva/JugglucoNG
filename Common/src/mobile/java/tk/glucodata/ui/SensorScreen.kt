@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.appcompat.app.AppCompatActivity
import androidx.annotation.Keep
import androidx.core.content.res.ResourcesCompat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.material3.Slider
import tk.glucodata.ui.components.StatusBarScrollScrim
import tk.glucodata.ui.components.TabScreenDefaults
import tk.glucodata.ui.restricted.addableSensorTypes
import tk.glucodata.ui.components.TabScreenHeader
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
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
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.RectangleShape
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
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.prediction.GlucosePredictionSeries
import tk.glucodata.data.prediction.GlucosePredictionSeriesKind
import tk.glucodata.data.prediction.PredictiveSimulationSettings
import tk.glucodata.data.prediction.buildGlucosePrediction
import tk.glucodata.ui.journal.JournalDoseProfile
import tk.glucodata.ui.journal.JournalEntrySheet
import tk.glucodata.ui.journal.JournalInlineChip
import tk.glucodata.ui.journal.JournalSettingsScreen
import tk.glucodata.ui.journal.buildJournalChartMarkers
import tk.glucodata.ui.journal.journalTypeColor
import tk.glucodata.ui.journal.journalTypeSelectedContainerColor
import tk.glucodata.ui.journal.journalTypeSubtleContainerColor
import tk.glucodata.ui.viewmodel.DashboardViewModel
import tk.glucodata.ui.theme.displayLargeExpressive
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.ui.res.stringResource
import java.util.Locale
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalUriHandler
import kotlinx.coroutines.delay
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
import tk.glucodata.ui.symbols.Symbols

private fun String.capitalize(): String {
    return this.replaceFirstChar { if (it.isLowerCase()) it.titlecase(java.util.Locale.getDefault()) else it.toString() }
}

@Composable
fun SensorScreen(
    onPreviousSensors: () -> Unit = {},
    onNavigateToMqAccount: () -> Unit = {},
    onNavigateToReadiness: () -> Unit = {},
    viewModel: tk.glucodata.ui.viewmodel.SensorViewModel = viewModel(),
) {
    val context = LocalContext.current
    val sensors by viewModel.sensors.collectAsStateWithLifecycle()
    val adaptiveMetrics = rememberAdaptiveWindowMetrics()
    val compactLayout = adaptiveMetrics.isCompact
    val panelPadding = 16.dp
    val fabPadding = 16.dp
    
    // Start/stop real-time polling based on screen visibility.
    // Tied to the lifecycle, not just to composition: this screen is a tab, so leaving the
    // app while it is open keeps it composed. Without ON_START/ON_STOP the refresh loop would
    // keep polling native sensor state in the background forever.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.startPolling()
                Lifecycle.Event.ON_STOP -> viewModel.stopPolling()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopPolling() // Stop when leaving screen
        }
    }
    
    // State for sensor type picker and wizards
    var showSensorPicker by remember { mutableStateOf(false) }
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

    val openWizard: (tk.glucodata.ui.components.SensorType) -> Unit = { type ->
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
    }

    // Restricted mode: simplified cards, and adding only the families the adult allowed.
    val restricted by tk.glucodata.RestrictedMode.state.collectAsStateWithLifecycle()
    val restrictedLocked = restricted.locked
    // A disconnect changes the registered IDs without necessarily writing a Room row.
    val previousAction = if (restrictedLocked) null else {
        val repository = remember { tk.glucodata.data.HistoryRepository(context.applicationContext) }
        val hasPrevious by remember(repository, sensors.map { it.serial }) {
            repository.hasPreviousSensors()
        }.collectAsStateWithLifecycle(initialValue = false)
        onPreviousSensors.takeIf { hasPrevious }
    }
    val allowedSensorTypes = restricted.addableSensorTypes()
    // Restricted again (or a family no longer allowed) with its setup open: close it.
    LaunchedEffect(allowedSensorTypes) {
        val allowed = allowedSensorTypes ?: return@LaunchedEffect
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
        if (allowed.isEmpty()) showSensorPicker = false
    }
    val canAddSensor = allowedSensorTypes == null || allowedSensorTypes.isNotEmpty()
    val requestFullMode = tk.glucodata.ui.restricted.LocalRequestFullMode.current
    val onAddSensor: () -> Unit = {
        // One allowed family: straight to its setup, no picker with a single row.
        val only = allowedSensorTypes?.singleOrNull()
        if (only != null) openWizard(only) else showSensorPicker = true
    }

    // Sensor Type Picker Bottom Sheet
    if (showSensorPicker && canAddSensor) {
        tk.glucodata.ui.components.SensorTypePicker(
            onDismiss = { showSensorPicker = false },
            onSensorSelected = { type ->
                showSensorPicker = false
                openWizard(type)
            },
            allowedTypes = allowedSensorTypes,
        )
    }

    // Sibionics Setup Wizard (Full Screen)
    if (showSibionicsWizard) {
        tk.glucodata.ui.setup.SibionicsSetupWizard(
            onDismiss = { showSibionicsWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showSibionicsWizard = false
                viewModel.refreshSensors()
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
            onDismiss = {
                showDexcomWizard = false
            },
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
            onDismiss = {
                showAccuChekWizard = false
            },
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
            onDismiss = {
                showCareSensAirWizard = false
            },
            onNavigateToReadiness = onNavigateToReadiness,
            onScanResult = { raw ->
                tk.glucodata.MainActivity.handleInlineQrScan(raw, tk.glucodata.MainActivity.REQUEST_BARCODE)
                showCareSensAirWizard = false
            }
        )
        return
    }
    
    // AiDex Setup Wizard (Edit 48e: was missing — selecting AiDex from SensorTypePicker did nothing)
    if (showAiDexWizard) {
        tk.glucodata.ui.setup.AiDexSetupWizard(
            onDismiss = { showAiDexWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showAiDexWizard = false
                viewModel.refreshSensors()
            }
        )
        return
    }

    if (showMedtrumWizard) {
        tk.glucodata.ui.setup.MedtrumSetupWizard(
            onDismiss = { showMedtrumWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showMedtrumWizard = false
                viewModel.refreshSensors()
            }
        )
        return
    }

    if (showBioeWizard) {
        tk.glucodata.ui.setup.BioeSetupWizard(
            onDismiss = { showBioeWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showBioeWizard = false
                viewModel.refreshSensors()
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
                viewModel.refreshSensors()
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
                viewModel.refreshSensors()
            }
        )
        return
    }

    if (showZikiWizard) {
        tk.glucodata.ui.setup.ZikiSetupWizard(
            onDismiss = { showZikiWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showZikiWizard = false
                viewModel.refreshSensors()
            }
        )
        return
    }

    if (showICanHealthWizard) {
        tk.glucodata.ui.setup.ICanHealthSetupWizard(
            onDismiss = { showICanHealthWizard = false },
            onNavigateToReadiness = onNavigateToReadiness,
            onComplete = {
                showICanHealthWizard = false
                viewModel.refreshSensors()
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
                viewModel.refreshSensors()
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
                viewModel.refreshSensors()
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
                viewModel.refreshSensors()
            },
        )
        return
    }

    // Use Box instead of Scaffold to avoid double padding from parent nav
    val topInset = TabScreenDefaults.statusBarTopInset()
    val emptyScrollState = rememberScrollState()
    val sensorListState = rememberLazyListState()
    Box(modifier = Modifier.fillMaxSize()) {
        if (sensors.isEmpty()) {
            // Show sensor selection cards for empty state
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(emptyScrollState)
                    .padding(horizontal = TabScreenDefaults.Gutter)
                    .padding(bottom = TabScreenDefaults.BottomPadding)
            ) {
                Spacer(modifier = Modifier.height(topInset + TabScreenDefaults.topPaddingForInset(topInset)))
                SensorsHeader(previousAction)
                if (!restrictedLocked) {
                    SensorsCgmReadinessBanner(onOpenReadiness = onNavigateToReadiness)
                }
                Spacer(modifier = Modifier.height(panelPadding))
                if (canAddSensor) {
                    tk.glucodata.ui.components.SensorsEmptyState(
                        onSensorSelected = openWizard,
                        allowedTypes = allowedSensorTypes,
                    )
                } else {
                    tk.glucodata.ui.restricted.RestrictedSensorsLockedState(
                        onUnlock = { requestFullMode {} },
                    )
                }
                Spacer(modifier = Modifier.height(panelPadding))
            }
        } else {
            // LazyColumn with header that scrolls
            LazyColumn(
                state = sensorListState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(0.dp),
                contentPadding = TabScreenDefaults.contentPadding(hasFab = true, topInset = topInset)
            ) {
                // Scrollable header
                item {
                    SensorsHeader(previousAction)
                }
                if (!restrictedLocked) {
                    item {
                        SensorsCgmReadinessBanner(
                            modifier = Modifier.padding(bottom = panelPadding),
                            onOpenReadiness = onNavigateToReadiness
                        )
                    }
                }
                items(sensors, key = { it.serial }) { sensor ->
                    FontScaleCap {
                        // The same card either way; restricted, it keeps only what describes
                        // the sensor (see SensorCard's restricted parameter).
                        SensorCard(
                            sensor,
                            viewModel,
                            sensorCount = sensors.size,
                            onNavigateToMqAccount = onNavigateToMqAccount,
                            restricted = restrictedLocked,
                            allowDisconnect = restricted.config.allowSensorChange,
                        )
                    }
                }
            }
        }

        StatusBarScrollScrim(
            scrollableState = if (sensors.isEmpty()) emptyScrollState else sensorListState,
            topInset = topInset,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        
        // FAB overlay - only show when sensors exist
        if (sensors.isNotEmpty() && canAddSensor) {
            FloatingActionButton(
                onClick = onAddSensor,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(fabPadding)
            ) {
                Icon(
                    imageVector = Symbols.AddFilled,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
internal fun SensorsHeader(onPreviousSensors: (() -> Unit)?) {
    TabScreenHeader(title = stringResource(R.string.sensors_title)) {
        if (onPreviousSensors != null) {
            val label = stringResource(R.string.previous_sensors)
            tk.glucodata.ui.components.IconButtonTooltip(label) {
                FilledTonalIconButton(onClick = onPreviousSensors, shapes = IconButtonDefaults.shapes()) {
                    Icon(Symbols.HistoryFilled, contentDescription = label)
                }
            }
        }
    }
}
