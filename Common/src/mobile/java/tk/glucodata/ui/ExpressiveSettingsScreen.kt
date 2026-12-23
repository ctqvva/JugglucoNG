@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package tk.glucodata.ui

import tk.glucodata.ui.components.settingsSearchAnchor
import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import androidx.compose.foundation.lazy.rememberLazyListState
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import tk.glucodata.ui.components.StatusBarScrollScrim
import tk.glucodata.ui.components.TabScreenDefaults
import tk.glucodata.ui.components.TabScreenHeader
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.util.findActivity
import tk.glucodata.ui.util.fullRestart
import tk.glucodata.ui.util.hardRestart
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.BuildConfig
import tk.glucodata.DataSmoothing
import tk.glucodata.GlucoseMeterManager
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorSourceResolver
import tk.glucodata.share.DexcomShareSettings
import tk.glucodata.share.lumiflex.LumiflexCloudSettings
import tk.glucodata.alerts.SensorHandoverRuntime
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.ScheduledBackupSettings
import tk.glucodata.data.ScheduledBackupWorker
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry
import tk.glucodata.drivers.nightscout.NightscoutModePreference
import tk.glucodata.ui.components.StyledSwitch
import tk.glucodata.ui.theme.labelLargeExpressive
import tk.glucodata.ui.viewmodel.DashboardViewModel
import tk.glucodata.ui.viewmodel.PredictionAnalysisViewModel
//import tk.glucodata.ui.components.ExportDataDialog
import tk.glucodata.ui.components.*
import kotlin.math.roundToInt
import tk.glucodata.ui.symbols.Symbols

private const val GLUCY_WEBSITE_HOST = "glucy.org"

/**
 * The Settings tab. Rows in one group are joined into a single card stack
 * ([CardPosition] TOP / MIDDLE / BOTTOM, 2dp apart); groups are separated by a
 * [SectionLabel].
 *
 * Each row answers its own question in its subtitle: the current value where there is
 * one, otherwise what the screen behind it holds. Rows with a switch don't repeat
 * "on"/"off" there; the switch already says it.
 */
@Composable
fun ExpressiveSettingsScreen(
    navController: NavController,
    themeMode: ThemeMode,
    onThemeChanged: (ThemeMode) -> Unit,
    viewModel: DashboardViewModel = viewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sensorStatusRevision by tk.glucodata.UiRefreshBus.revision.collectAsStateWithLifecycle()
    val showMqAccount = remember(context, sensorStatusRevision) {
        tk.glucodata.drivers.mq.MQRegistry.persistedRecords(context).isNotEmpty()
    }
    val showLibre3 = rememberLibre3SettingsAvailable(context)
    // LibreView is relevant whenever the account is already set up *or* a Libre-family
    // sensor is active — the account no longer has to be configured in the setup wizard first.
    val showLibreView = remember {
        runCatching { Natives.getuselibreview() }.getOrDefault(false) ||
            runCatching { Natives.getlibreAccountIDnumber() }.getOrDefault(0L) > 0L ||
            hasActiveLibreSensorForLibreView()
    }
    // Dexcom Share follows the same rule as LibreView: shown once it is set up, or while a
    // Dexcom sensor is active.
    val showDexcomShare = remember {
        runCatching { DexcomShareSettings.isSetUp(context) }.getOrDefault(false) ||
            hasActiveDexcomSensor()
    }
    val isRussianLanguage = LocalConfiguration.current.locales[0]?.language == "ru"
    // A cloud follower has no local AiDex sensor to make this entry visible.
    val showLumiflex = isRussianLanguage
    val showSyai = remember { tk.glucodata.ui.setup.syaiCloudOwner(context) != null }
    // Dexcom Clarity: shown while a Dexcom sensor is active, once an account is signed in,
    // or while a pending sign-in is waiting to finish discovery.
    val showClarity = remember {
        hasActiveDexcomSensor() ||
            runCatching { tk.glucodata.share.Clarity.hasAccountOrPendingLogin() }.getOrDefault(false)
    }
    val showOttaiSettings = remember {
        SensorBluetooth.mygatts().any { callback ->
            (callback as? tk.glucodata.drivers.ottai.OttaiDriver)?.isUiEnabled() == true
        }
    }

    // States
    val unit by viewModel.unit.collectAsStateWithLifecycle()
    val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit)
    val chartSmoothingMinutes by viewModel.chartSmoothingMinutes.collectAsStateWithLifecycle()
    val dataSmoothingTargets by viewModel.dataSmoothingTargets.collectAsStateWithLifecycle()
    val journalEnabled by viewModel.journalEnabled.collectAsStateWithLifecycle()
    val predictiveSimulationEnabled by viewModel.predictiveSimulationEnabled.collectAsStateWithLifecycle()
    val alertsMasterEnabled by viewModel.alertsMasterEnabled.collectAsStateWithLifecycle()
    val activeAlertCategories by viewModel.activeAlertCategories.collectAsStateWithLifecycle()
    val viewMode by viewModel.viewMode.collectAsStateWithLifecycle()
    val sensorName by viewModel.sensorName.collectAsStateWithLifecycle()
    val isRawCalibrationMode = viewMode == 1 || viewMode == 3
    val calibrationRevision by CalibrationManager.revision.collectAsStateWithLifecycle()
    val calibrationEnabled = remember(isRawCalibrationMode, sensorName, calibrationRevision) {
        CalibrationManager.isEnabledForMode(isRawCalibrationMode, sensorName)
    }
    val freezeDisplayedValues by CalibrationManager.freezeDisplayedValues.collectAsStateWithLifecycle()
    val sealGraceHours by CalibrationManager.displaySealGraceHours.collectAsStateWithLifecycle()
    val patchedLibreEnabled by viewModel.patchedLibreBroadcastEnabled.collectAsStateWithLifecycle()
    val xdripEnabled by viewModel.xDripBroadcastEnabled.collectAsStateWithLifecycle()
    val glucodataBroadcastEnabled by viewModel.glucodataBroadcastEnabled.collectAsStateWithLifecycle()
    val xdripFollowerEnabled by viewModel.xdripFollowerEnabled.collectAsStateWithLifecycle()
    val xdripReportAsLibre2 by viewModel.xdripReportAsLibre2.collectAsStateWithLifecycle()
    val broadcastComputedTrend by viewModel.broadcastComputedTrend.collectAsStateWithLifecycle()

    // Rows that carry a master switch read the same state their own screen reads. The
    // system-granted ones can change while this screen is in the background, so they are
    // re-read on resume rather than only at first composition.
    val floatingOverlayEnabled by viewModel.floatingRepository.isEnabled.collectAsStateWithLifecycle(initialValue = false)
    var floatingOverlayAllowed by remember {
        mutableStateOf(android.provider.Settings.canDrawOverlays(context))
    }
    var aodServiceEnabled by remember { mutableStateOf(isAodAccessibilityEnabled(context)) }
    val insulinPensEnabled by tk.glucodata.InsulinPenManager.enabled.collectAsStateWithLifecycle()
    var webServerActive by remember { mutableStateOf(Natives.getusexdripwebserver()) }
    var nightscoutActive by remember { mutableStateOf(isNightscoutActive(context)) }
    var healthConnectEnabled by remember { mutableStateOf(HealthConnectSettings.glucoseExportEnabled()) }
    var otherTrendConsumer by remember { mutableStateOf(PhoneAppsSettings.hasOtherTrendConsumer()) }

    // Auto-refresh data when screen becomes active (e.g. returning from Alerts screen)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshData()
                floatingOverlayAllowed = android.provider.Settings.canDrawOverlays(context)
                aodServiceEnabled = isAodAccessibilityEnabled(context)
                webServerActive = Natives.getusexdripwebserver()
                nightscoutActive = isNightscoutActive(context)
                healthConnectEnabled = HealthConnectSettings.glucoseExportEnabled()
                otherTrendConsumer = PhoneAppsSettings.hasOtherTrendConsumer()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Dialog states
    var showUnitDialog by remember { mutableStateOf(false) }
    var showThemeDialog by remember { mutableStateOf(false) }
    var showClearHistoryDialog by remember { mutableStateOf(false) }
    var showFactoryResetDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showScheduledBackupDialog by remember { mutableStateOf(false) }
    var showSealGraceDialog by remember { mutableStateOf(false) }
    var scheduledBackupConfig by remember {
        mutableStateOf(ScheduledBackupSettings.load(context))
    }
    LaunchedEffect(Unit) {
        ScheduledBackupWorker.initialize(context)
    }
    var pendingSettingsImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingExportPackageImportUri by remember { mutableStateOf<Uri?>(null) }

    // Search. The query survives a trip into a result's screen, so Back lands on the
    // same results and the next one is a tap away.
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val searching = searchQuery.isNotBlank()
    val focusManager = LocalFocusManager.current
    val searchLocales = LocalConfiguration.current.locales
    val showLibre2Identity = PhoneAppsSettings.showsLibre2Identity(xdripEnabled, xdripReportAsLibre2)
    val showAppTrend = PhoneAppsSettings.showsAppTrend(
        xdripEnabled, patchedLibreEnabled, glucodataBroadcastEnabled, broadcastComputedTrend, otherTrendConsumer
    )
    // Read once per visit: the mode only changes on the Nightscout screen, and coming back
    // from there composes this screen afresh.
    val nightscoutUploadMode = remember(context) {
        NightscoutModePreference.load(
            context = context,
            legacyUploaderActive = Natives.getuseuploader(),
            legacyFollowerEnabled = NightscoutFollowerRegistry.loadConfig(context).enabled,
        ) == NightscoutModePreference.Mode.UPLOAD
    }
    val journalQuickAddButton by viewModel.journalDashboardQuickAddButton.collectAsStateWithLifecycle()
    // Like the Nightscout mode, these only change on their own screen: once per visit is enough.
    val notificationChartEnabled by viewModel.notificationChartEnabled.collectAsStateWithLifecycle()
    val notificationRows = remember(context) { SettingsSearchIndex.notificationRows(context) }
    val hiddenRows = remember(context) { SettingsSearchIndex.hiddenRows(context) }
    val autoMeterCalibration by CalibrationManager.autoMeterCalibration.collectAsStateWithLifecycle()
    val hasConfiguredMeter by produceState(false, context) {
        value = withContext(Dispatchers.IO) {
            CalibrationManager.init(context.applicationContext)
            GlucoseMeterManager.configuredMeters().isNotEmpty()
        }
    }
    val showAutoMeterCalibration = hasConfiguredMeter || autoMeterCalibration
    val doseHints by viewModel.stateDoseHintEnabled.collectAsStateWithLifecycle()
    val healthConnectActivity by viewModel.journalHealthConnectActivityEnabled.collectAsStateWithLifecycle()
    val healthConnectWeight by viewModel.journalHealthConnectWeightEnabled.collectAsStateWithLifecycle()
    val healthConnectBloodPressure by viewModel.journalHealthConnectBloodPressureEnabled.collectAsStateWithLifecycle()
    val healthConnectRestingHeartRate by viewModel.journalHealthConnectRestingHeartRateEnabled.collectAsStateWithLifecycle()
    val heartRateChartView by viewModel.heartRateChartView.collectAsStateWithLifecycle()
    val heartRateEnabled = heartRateChartView != HeartRateChartView.OFF
    val chartDotsEnabled = GlucoseChartDots.enabled
    val searchCandidates = remember(
        context, searchLocales, showLibre3, showLibreView, showDexcomShare, showClarity, showMqAccount, showOttaiSettings,
        showLibre2Identity, showAppTrend, nightscoutUploadMode, journalEnabled, journalQuickAddButton, showLumiflex, showSyai,
        notificationChartEnabled, doseHints, chartDotsEnabled, healthConnectActivity, heartRateEnabled, showAutoMeterCalibration
    ) {
        SettingsSearchIndex.resolve(context) { condition ->
            when (condition) {
                SettingsSearchCondition.LIBRE3 -> showLibre3
                SettingsSearchCondition.LIBREVIEW -> showLibreView
                SettingsSearchCondition.DEXCOM_SHARE -> showDexcomShare
                SettingsSearchCondition.CLARITY -> showClarity
                SettingsSearchCondition.CLARITY_JOURNAL -> showClarity && journalEnabled
                SettingsSearchCondition.MQ_ACCOUNT -> showMqAccount
                SettingsSearchCondition.OTTAI -> showOttaiSettings
                SettingsSearchCondition.HEALTH_CONNECT -> HealthConnectSettings.isSupported
                SettingsSearchCondition.HEALTH_CONNECT_HEART_RATE -> HealthConnectSettings.isSupported && heartRateEnabled
                SettingsSearchCondition.LIBRE2_IDENTITY -> showLibre2Identity
                SettingsSearchCondition.APP_TREND -> showAppTrend
                SettingsSearchCondition.NIGHTSCOUT_UPLOAD -> nightscoutUploadMode
                SettingsSearchCondition.NIGHTSCOUT_FOLLOW -> !nightscoutUploadMode
                SettingsSearchCondition.JOURNAL -> journalEnabled
                SettingsSearchCondition.NIGHTSCOUT_UPLOAD_JOURNAL -> journalEnabled && nightscoutUploadMode
                SettingsSearchCondition.NIGHTSCOUT_LONG_INSULIN -> journalEnabled && if (nightscoutUploadMode) {
                    hiddenRows.nightscoutUploadSendsTreatments
                } else {
                    hiddenRows.nightscoutFollowSendsTreatments
                }
                SettingsSearchCondition.JOURNAL_QUICK_ADD -> journalEnabled && journalQuickAddButton
                SettingsSearchCondition.SYAI -> showSyai
                SettingsSearchCondition.LUMIFLEX -> showLumiflex
                SettingsSearchCondition.GLUCOSE_CHART_DOTS -> chartDotsEnabled
                SettingsSearchCondition.NOTIFICATION_CHART -> notificationChartEnabled || notificationRows.collapsedChart
                SettingsSearchCondition.NOTIFICATION_IOB_COB -> notificationRows.iobOrCob
                SettingsSearchCondition.NOTIFICATION_RISK -> notificationRows.iobOrCob && notificationRows.riskColored
                SettingsSearchCondition.NOTIFICATION_FONT_WEIGHT -> android.os.Build.VERSION.SDK_INT >= 31
                SettingsSearchCondition.RESTRICTED_BIOMETRICS -> hiddenRows.restrictedBiometrics
                SettingsSearchCondition.DOSE_HINTS -> doseHints
                SettingsSearchCondition.WATCH_FORWARDING_INTERVAL -> hiddenRows.watchForwardingInterval
                SettingsSearchCondition.MIRROR_CONNECTIONS -> hiddenRows.mirrorConnections
                SettingsSearchCondition.CLONE_CUSTOM_SERVER -> hiddenRows.customCloneServer
                SettingsSearchCondition.CLONE_CUSTOM_RENDEZVOUS -> hiddenRows.customRendezvous
                SettingsSearchCondition.APP_UPDATES_SUPPORTED -> hiddenRows.appUpdatesSupported
                SettingsSearchCondition.CONNECTED_METER -> showAutoMeterCalibration
            }
        }
    }
    val searchResults = remember(searchQuery, searchCandidates) {
        SettingsSearchMatcher.matches(searchQuery, searchCandidates)
    }
    BackHandler(enabled = searching) {
        searchQuery = ""
        focusManager.clearFocus()
    }

    // The Language row's value. A language change is a configuration change, so it re-reads.
    val systemDefaultLabel = stringResource(R.string.system_default)
    val currentLangName = remember(LocalConfiguration.current, systemDefaultLabel) {
        AppLanguages.summary(
            chosen = AppLanguages.chosenLocale(AppCompatDelegate.getApplicationLocales()),
            systemLocale = AppLanguages.systemLocale(context),
            supported = AppLanguages.supportedTags(context),
            systemDefaultLabel = systemDefaultLabel,
        )
    }

    val alertsSubtitle = if (!alertsMasterEnabled || activeAlertCategories.isEmpty()) {
        stringResource(R.string.settings_alerts_off_desc)
    } else {
        buildList {
            for (category in activeAlertCategories) {
                add(stringResource(category.labelResId))
            }
        }.joinToString(" · ")
    }
    val themeLabel = when(themeMode) {
        ThemeMode.SYSTEM -> stringResource(R.string.theme_system)
        ThemeMode.LIGHT -> stringResource(R.string.theme_light)
        ThemeMode.DARK -> stringResource(R.string.theme_dark)
    }
    val graphSmoothingLabel = if (chartSmoothingMinutes <= 0) {
        stringResource(R.string.settings_smoothing_off_desc)
    } else {
        val collapseIntervalMinutes = DataSmoothing.collapseIntervalMinutes(chartSmoothingMinutes)
        buildList {
            add(stringResource(R.string.minutes_short_format, chartSmoothingMinutes))
            val smoothedScope = dataSmoothingScopeLabel(dataSmoothingTargets)
            val fewerScope = dataSmoothingFewerScopeLabel(dataSmoothingTargets)
            smoothedScope?.let { add(stringResource(it)) }
            when (fewerScope) {
                null -> Unit
                // Fewer readings wherever it is smoothed: the interval says it all.
                smoothedScope -> add(stringResource(R.string.data_smoothing_collapse_summary_format, collapseIntervalMinutes))
                else -> add(stringResource(R.string.data_smoothing_fewer_summary_format, stringResource(fewerScope)))
            }
        }.joinToString(" · ")
    }
    // Names of the apps on this phone that currently receive broadcasts, so the row
    // answers "who gets my glucose?" without opening it.
    val phoneAppsLabel = buildList {
        if (xdripEnabled) add(stringResource(R.string.settings_app_name_xdrip))
        if (xdripFollowerEnabled) add(stringResource(R.string.xdrip_follower_title))
        if (patchedLibreEnabled) add(stringResource(R.string.settings_app_name_patched_libre))
        if (glucodataBroadcastEnabled) add(stringResource(R.string.settings_app_name_glucodata))
    }.joinToString(" · ").ifEmpty { stringResource(R.string.settings_phone_apps_none) }
    val healthConnectLabel = buildList {
        if (healthConnectEnabled) add(stringResource(R.string.health_connect_export_glucose_title))
        if (healthConnectActivity) add(stringResource(R.string.health_connect_import_activity_title))
        if (healthConnectWeight) add(stringResource(R.string.health_connect_import_weight_title))
        if (healthConnectBloodPressure) add(stringResource(R.string.health_connect_import_blood_pressure_title))
        if (heartRateEnabled) add(stringResource(R.string.health_connect_import_heart_rate_title))
        if (healthConnectRestingHeartRate) add(stringResource(R.string.health_connect_import_resting_heart_rate_title))
    }.joinToString(" · ").ifEmpty { stringResource(R.string.settings_health_connect_desc) }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri ->
            if (uri != null) {
                scope.launch {
                    when (tk.glucodata.data.ExportPackageExporter.detectImportFileType(context, uri)) {
                        tk.glucodata.data.ExportPackageExporter.ImportFileType.SETTINGS -> {
                            withContext(Dispatchers.Main) { pendingSettingsImportUri = uri }
                        }
                        tk.glucodata.data.ExportPackageExporter.ImportFileType.EXPORT_PACKAGE -> {
                            withContext(Dispatchers.Main) { pendingExportPackageImportUri = uri }
                        }
                        tk.glucodata.data.ExportPackageExporter.ImportFileType.OTHER -> {
                            val result = tk.glucodata.data.HistoryExporter.importFromCsv(context, uri)
                            withContext(Dispatchers.Main) {
                                val msg = if (result.success)
                                    context.getString(R.string.imported_readings_count, result.successCount)
                                else
                                    context.getString(
                                        R.string.import_failed_with_error,
                                        result.errorMessage ?: context.getString(R.string.unknown_error)
                                    )
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        }
    )

    // Restricted mode: the tab opens to the switch to full mode and a few safe settings.
    val restrictedState by tk.glucodata.RestrictedMode.state.collectAsStateWithLifecycle()
    // Back to restricted with a full-mode dialog still open (the app came back after the
    // grace): close it. Theme stays, as it is open while restricted too; so does the
    // Language screen, which restricted mode keeps open.
    LaunchedEffect(restrictedState.locked) {
        if (!restrictedState.locked) return@LaunchedEffect
        showUnitDialog = false
        showClearHistoryDialog = false
        showFactoryResetDialog = false
        showExportDialog = false
        showScheduledBackupDialog = false
        showSealGraceDialog = false
        pendingSettingsImportUri = null
        pendingExportPackageImportUri = null
    }

    fun openSearchResult(result: ResolvedSettingsSearchEntry) {
        focusManager.clearFocus()
        when (val target = result.entry.target) {
            is SettingsSearchTarget.Route -> {
                SettingsSearchReveal.request(result.anchor)
                navController.navigate(target.route)
            }
            is SettingsSearchTarget.Action -> when (target.action) {
                SettingsSearchAction.THEME -> showThemeDialog = true
                SettingsSearchAction.UNIT -> showUnitDialog = true
                SettingsSearchAction.KEEP_DISPLAYED_VALUES -> showSealGraceDialog = true
                SettingsSearchAction.BACKUPS -> showScheduledBackupDialog = true
                SettingsSearchAction.EXPORT -> showExportDialog = true
                SettingsSearchAction.IMPORT -> importLauncher.launch(importMimeTypes)
                SettingsSearchAction.RESTART -> context.findActivity()?.fullRestart()
                SettingsSearchAction.CLEAR_HISTORY -> showClearHistoryDialog = true
                SettingsSearchAction.FACTORY_RESET -> showFactoryResetDialog = true
            }
        }
    }

    val settingsListState = rememberLazyListState()
    val settingsCacheWindow = remember {
        LazyLayoutCacheWindow(aheadFraction = 1f, behindFraction = 1f)
    }
    val rowGapModifier = Modifier.padding(top = 2.dp)
    val everydayTopModifier = Modifier.padding(top = 8.dp)

    val topInset = TabScreenDefaults.statusBarTopInset()
    val pinnedSearchTop = topInset + TabScreenDefaults.topPaddingForInset(topInset)
    val density = LocalDensity.current
    var searchFieldHeightPx by remember { mutableIntStateOf(0) }
    val searchSlotHeight = with(density) {
        if (searchFieldHeightPx > 0) searchFieldHeightPx.toDp() else SETTINGS_SEARCH_FIELD_FALLBACK_HEIGHT
    }

    LaunchedEffect(searchQuery) {
        if (searchQuery.isNotBlank() && settingsListState.firstVisibleItemIndex > 1) {
            settingsListState.scrollToItem(1)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = settingsListState,
            cacheWindow = settingsCacheWindow,
            modifier = Modifier.fillMaxSize(),
            contentPadding = TabScreenDefaults.contentPadding(topInset = topInset)
        ) {
        item(key = "title") {
            TabScreenHeader(title = stringResource(R.string.settings))
        }

        if (restrictedState.locked) {
            item(key = "restricted_full_mode") {
                tk.glucodata.ui.restricted.RestrictedFullModeCard()
            }
            item(key = "restricted_allowed_label") {
                SectionLabel(stringResource(R.string.restricted_section_available))
            }
            item(key = "restricted_allowed_group") {
                tk.glucodata.ui.restricted.RestrictedAllowedSettings(
                    config = restrictedState.config,
                    themeIcon = if (themeMode == ThemeMode.LIGHT) Symbols.LightModeFilled else Symbols.DarkModeFilled,
                    themeLabel = themeLabel,
                    languageLabel = currentLangName,
                    alertsSubtitle = alertsSubtitle,
                    floatingAllowed = floatingOverlayAllowed,
                    lockScreenEnabled = aodServiceEnabled,
                    onTheme = { showThemeDialog = true },
                    onLanguage = { navController.navigate(LANGUAGE_SETTINGS_ROUTE) },
                    onOpen = { route -> navController.navigate(route) },
                )
            }
            return@LazyColumn
        }

        item(key = SETTINGS_SEARCH_SLOT_KEY) {
            Spacer(modifier = Modifier.height(searchSlotHeight + 16.dp))
        }

        // While there is a query the results replace the groups below.
        if (searching) {
            item(key = "search_results") {
                SettingsSearchResults(
                    query = searchQuery,
                    results = searchResults,
                    onOpen = { openSearchResult(it) }
                )
            }
            return@LazyColumn
        }

        // === GENERAL === (no label)
        item(key = "general_theme", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.theme_title),
                subtitle = themeLabel,
                icon = if (themeMode == ThemeMode.LIGHT) Symbols.LightModeFilled else Symbols.DarkModeFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                onClick = { showThemeDialog = true }
            )
        }
        item(key = "general_language", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.languagename),
                subtitle = currentLangName,
                icon = Symbols.LanguageFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { navController.navigate(LANGUAGE_SETTINGS_ROUTE) }
            )
        }
        item(key = "general_unit", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.settings_unit_title),
                subtitle = unit,
                icon = Symbols.StraightenFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { showUnitDialog = true }
            )
        }
        item(key = "general_updates", contentType = "settings_row") {
            AppUpdatesSettingsItem(
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                modifier = rowGapModifier,
                onOpen = { navController.navigate("settings/app-updates") }
            )
        }

        // === EVERYDAY === (no label)
        item(key = "everyday_alerts", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.glucose_alerts_title),
                subtitle = alertsSubtitle,
                checked = alertsMasterEnabled,
                onCheckedChange = { viewModel.setAlertsMasterEnabled(it) },
                onClick = { navController.navigate("settings/alerts") },
                icon = Symbols.AddAlertFilled,
                iconTint = MaterialTheme.colorScheme.error,
                position = CardPosition.TOP,
                modifier = everydayTopModifier,
            )
        }
        item(key = "everyday_calibration", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.settings_calibration_title),
                subtitle = stringResource(
                    R.string.settings_calibration_desc,
                    stringResource(if (isRawCalibrationMode) R.string.raw else R.string.auto)
                ),
                checked = calibrationEnabled,
                onCheckedChange = {
                    CalibrationManager.setEnabledForMode(isRawCalibrationMode, it, sensorName)
                },
                onClick = { navController.navigate("settings/calibrations") },
                icon = Symbols.WaterDropFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "everyday_journal", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.journal_title),
                subtitle = stringResource(R.string.settings_journal_desc),
                checked = journalEnabled,
                onCheckedChange = { viewModel.setJournalEnabled(it) },
                onClick = { navController.navigate("settings/journal") },
                icon = Symbols.EditNoteFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                modifier = rowGapModifier,
            )
        }

        // === DISPLAY ===
        item(key = "display_label", contentType = "section_label") {
            SectionLabel(stringResource(R.string.settings_section_display))
        }
        item(key = "display_dashboard_charts", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.settings_dashboard_charts_title),
                subtitle = stringResource(R.string.settings_dashboard_charts_desc),
                icon = Symbols.PaletteFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                onClick = { navController.navigate("settings/display-colors") }
            )
        }
        item(key = "display_smoothing", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.graph_smoothing_title),
                subtitle = graphSmoothingLabel,
                checked = chartSmoothingMinutes > 0,
                onCheckedChange = { viewModel.setDataSmoothingEnabled(it) },
                onClick = { navController.navigate("settings/data-smoothing") },
                icon = Symbols.TrendingUpFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "display_prediction", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.predictive_simulation_title),
                subtitle = stringResource(R.string.settings_prediction_desc),
                checked = predictiveSimulationEnabled,
                onCheckedChange = { viewModel.setPredictiveSimulationEnabled(it) },
                onClick = { navController.navigate("settings/predictive-simulation") },
                icon = Symbols.ShowChartFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "display_notifications", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.notification_settings_title),
                subtitle = stringResource(R.string.notification_settings_subtitle),
                icon = Symbols.ClearAllFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { navController.navigate("settings/notification-display") }
            )
        }
        item(key = "display_floating", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.floatglucose),
                subtitle = stringResource(
                    if (floatingOverlayAllowed) R.string.settings_floating_desc
                    else R.string.settings_floating_permission_desc
                ),
                checked = floatingOverlayEnabled,
                // The overlay cannot start without the system grant, so the switch
                // sends you to give it rather than flipping to a state it can't hold.
                onCheckedChange = { enabled ->
                    if (enabled && !floatingOverlayAllowed) {
                        context.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } else {
                        viewModel.toggleFloatingGlucose(enabled)
                    }
                },
                onClick = { navController.navigate("settings/floating-display") },
                icon = Symbols.PictureInPictureFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "display_lock_screen", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.settings_lock_screen_title),
                subtitle = stringResource(
                    if (aodServiceEnabled) R.string.settings_lock_screen_desc
                    else R.string.settings_lock_screen_off_desc
                ),
                checked = aodServiceEnabled,
                // The lock-screen overlay is an accessibility service: only the system
                // settings screen can turn it on or off.
                onCheckedChange = {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
                onClick = { navController.navigate("settings/aod-display") },
                icon = Symbols.ScreenLockPortraitFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                modifier = rowGapModifier,
            )
        }

        // === SHARING === apps on this phone first, then the network
        item(key = "sharing_label", contentType = "section_label") {
            SectionLabel(stringResource(R.string.settings_section_sharing))
        }
        item(key = "sharing_phone_apps", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.settings_phone_apps_title),
                subtitle = phoneAppsLabel,
                icon = Symbols.PhoneAndroidFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                onClick = { navController.navigate("settings/phone-apps") }
            )
        }
        if (HealthConnectSettings.isSupported) {
            item(key = "sharing_health_connect", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.health_connect_title),
                    subtitle = healthConnectLabel,
                    icon = Symbols.HealthAndSafetyFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/health-connect") }
                )
            }
        }
        item(key = "sharing_nightscout", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.nightscout_settings_title),
                subtitle = stringResource(R.string.nightscout_desc),
                checked = nightscoutActive,
                onCheckedChange = {
                    setNightscoutActive(context, it)
                    nightscoutActive = it
                },
                onClick = { navController.navigate("settings/nightscout") },
                icon = Symbols.CloudUploadFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        if (showLibreView) {
            item(key = "sharing_libreview", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.libreview_config),
                    subtitle = stringResource(R.string.libreview_desc),
                    icon = Symbols.CloudFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/libreview") }
                )
            }
        }
        if (showDexcomShare) {
            item(key = "sharing_dexcom_share", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.dexcom_share_title),
                    subtitle = stringResource(R.string.dexcom_share_desc),
                    icon = Symbols.CloudUploadFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/dexcom-share") }
                )
            }
        }
        if (showLumiflex) {
            item(key = "sharing_lumiflex", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.lumiflex_cloud_title),
                    subtitle = stringResource(R.string.lumiflex_cloud_subtitle),
                    icon = Symbols.CloudUploadFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/lumiflex") }
                )
            }
        }
        if (showSyai) {
            item(key = "sharing_syai", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.syai_cloud),
                    icon = Symbols.CloudFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/syai") }
                )
            }
        }
        if (showClarity) {
            item(key = "sharing_clarity", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.clarity_title),
                    subtitle = stringResource(R.string.clarity_desc),
                    icon = Symbols.CloudUploadFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/clarity") }
                )
            }
        }
        if (showMqAccount) {
            item(key = "sharing_mq", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.mq_account_title),
                    subtitle = stringResource(R.string.settings_mq_account_desc),
                    icon = Symbols.AccountCircleFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/mq-account") }
                )
            }
        }
        if (showOttaiSettings) {
            item(key = "sharing_ottai", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.ottai_setup_title),
                    subtitle = stringResource(R.string.settings_ottai_desc),
                    icon = Symbols.SensorsFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.MIDDLE,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/ottai") }
                )
            }
        }
        item(key = "sharing_mirror", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.mirror),
                subtitle = stringResource(R.string.settings_mirror_desc),
                icon = Symbols.DevicesFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { navController.navigate("settings/mirror") }
            )
        }
        item(key = "sharing_webserver", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.webserver),
                subtitle = stringResource(R.string.settings_webserver_desc),
                checked = webServerActive,
                onCheckedChange = {
                    Natives.setusexdripwebserver(it)
                    webServerActive = it
                },
                onClick = { navController.navigate("settings/webserver") },
                icon = Symbols.DnsFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "sharing_outbound_api", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.outbound_api_title),
                subtitle = stringResource(R.string.outbound_api_desc),
                icon = Symbols.WebhookFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                modifier = rowGapModifier,
                onClick = { navController.navigate("settings/outbound-api") }
            )
        }

        // === DEVICES ===
        item(key = "devices_label", contentType = "section_label") {
            SectionLabel(stringResource(R.string.settings_section_devices))
        }
        item(key = "devices_watches", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.watches),
                subtitle = stringResource(R.string.settings_watch_desc),
                icon = Symbols.WatchFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                onClick = { navController.navigate("settings/watch") }
            )
        }
        item(key = "devices_insulin_pens", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.insulin_pens_title),
                subtitle = stringResource(R.string.insulin_pens_desc),
                checked = insulinPensEnabled,
                onCheckedChange = { tk.glucodata.InsulinPenManager.setEnabled(it) },
                onClick = { navController.navigate("settings/insulin-pens") },
                icon = Symbols.VaccinesFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "devices_meters", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.meterlist),
                subtitle = stringResource(R.string.glucose_meters_desc),
                icon = Symbols.BloodtypeFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = if (showLibre3) CardPosition.MIDDLE else CardPosition.BOTTOM,
                modifier = rowGapModifier,
                onClick = { navController.navigate("settings/glucose-meters") }
            )
        }
        if (showLibre3) {
            item(key = "devices_libre3", contentType = "settings_row") {
                SettingsItem(
                    title = stringResource(R.string.libre3_managed_title),
                    subtitle = stringResource(R.string.libre3_managed_settings_desc),
                    icon = Symbols.NfcFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = CardPosition.BOTTOM,
                    modifier = rowGapModifier,
                    onClick = { navController.navigate("settings/libre3") }
                )
            }
        }

        // === BACKUP AND RESTORE ===
        item(key = "backup_label", contentType = "section_label") {
            SectionLabel(stringResource(R.string.settings_section_backup))
        }
        item(key = "backup_scheduled", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.scheduled_backup_title),
                subtitle = scheduledBackupSummary(scheduledBackupConfig),
                icon = Symbols.BackupFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                onClick = { showScheduledBackupDialog = true }
            )
        }
        item(key = "backup_export", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.settings_export_title),
                subtitle = stringResource(R.string.export_data_settings_desc),
                icon = Symbols.UploadFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { showExportDialog = true }
            )
        }
        item(key = "backup_import", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.settings_import_title),
                subtitle = stringResource(R.string.import_data_settings_desc),
                icon = Symbols.FolderOpenFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                modifier = rowGapModifier,
                onClick = { importLauncher.launch(importMimeTypes) }
            )
        }

        // === ADVANCED ===
        item(key = "advanced_label", contentType = "section_label") {
            SectionLabel(stringResource(R.string.advanced_title))
        }
        item(key = "advanced_debug_logs", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.debug_logs),
                subtitle = stringResource(R.string.debug_logs_desc),
                icon = Symbols.BugReportFilled,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                position = CardPosition.TOP,
                onClick = { navController.navigate("settings/debug") }
            )
        }
        item(key = "advanced_cgm_readiness", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.cgm_readiness_title),
                subtitle = stringResource(R.string.cgm_readiness_settings_desc),
                icon = Symbols.SecurityFilled,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { navController.navigate("settings/cgm-readiness") }
            )
        }
        item(key = "advanced_sensor_connection", contentType = "settings_row") {
            SettingsItem(
                title = stringResource(R.string.settings_sensor_connection_title),
                subtitle = stringResource(R.string.settings_sensor_connection_desc),
                icon = Symbols.BluetoothFilled,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
                onClick = { navController.navigate("settings/sensor-connection") }
            )
        }
        // A reading's displayed value is a record, not a derivation —
        // see tk.glucodata.data.ReadingDisplay. Its subtitle carries the
        // current behaviour so the common question is answered in place;
        // the body picks how long a value stays revisable, the switch
        // turns keeping off.
        item(key = "advanced_freeze_values", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.freeze_displayed_values),
                subtitle = if (freezeDisplayedValues) {
                    stringResource(
                        R.string.freeze_displayed_values_after,
                        pluralStringResource(R.plurals.duration_hours, sealGraceHours, sealGraceHours)
                    )
                } else {
                    stringResource(R.string.freeze_displayed_values_off)
                },
                checked = freezeDisplayedValues,
                onCheckedChange = { CalibrationManager.setFreezeDisplayedValues(it) },
                onClick = { showSealGraceDialog = true },
                icon = Symbols.LockFilled,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                position = CardPosition.MIDDLE,
                modifier = rowGapModifier,
            )
        }
        item(key = "advanced_restricted_mode", contentType = "settings_nav_switch") {
            SettingsNavSwitchItem(
                title = stringResource(R.string.restricted_mode_title),
                subtitle = stringResource(R.string.restricted_mode_desc),
                checked = restrictedState.config.enabled,
                onCheckedChange = { on ->
                    tk.glucodata.RestrictedMode.update(context) { it.copy(enabled = on) }
                },
                onClick = { navController.navigate("settings/restricted-mode") },
                icon = Symbols.ChildCareFilled,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                position = CardPosition.BOTTOM,
                modifier = rowGapModifier,
            )
        }

        // === DANGER ===
        item(key = "danger_label", contentType = "section_label") {
            SectionLabel(stringResource(R.string.danger_zone), isError = true)
        }
        item(key = "danger_restart", contentType = "danger_row") {
            DangerItem(
                title = stringResource(R.string.restart_app),
                subtitle = stringResource(R.string.restart_app_desc),
                icon = Symbols.RefreshFilled,
                position = CardPosition.TOP,
                severity = DangerSeverity.LOW,
                onClick = { context.findActivity()?.fullRestart() }
            )
        }
        item(key = "danger_clear_history", contentType = "danger_row") {
            DangerItem(
                title = stringResource(R.string.clear_history),
                subtitle = stringResource(R.string.clear_history_desc),
                icon = Symbols.HistoryFilled,
                position = CardPosition.MIDDLE,
                severity = DangerSeverity.MEDIUM,
                modifier = rowGapModifier,
                onClick = { showClearHistoryDialog = true }
            )
        }
        item(key = "danger_factory_reset", contentType = "danger_row") {
            DangerItem(
                title = stringResource(R.string.factory_reset),
                subtitle = stringResource(R.string.factory_reset_desc),
                icon = Symbols.WarningFilled,
                position = CardPosition.BOTTOM,
                severity = DangerSeverity.HIGH,
                modifier = rowGapModifier,
                onClick = { showFactoryResetDialog = true }
            )
        }

        // === ABOUT ===
        item(key = "about") {
            val uriHandler = LocalUriHandler.current
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                tk.glucodata.ui.components.GlucyLockup(
                    badgeSize = 40.dp,
                    wordmarkColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    stringResource(R.string.glucy_former_name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(stringResource(R.string.about_text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(8.dp))
                // ui-guardrails: allow text_literal - a version number, the same in every language
                Text(
                    text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = {
                        runCatching { uriHandler.openUri("https://$GLUCY_WEBSITE_HOST/") }
                            .onFailure { Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show() }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(GLUCY_WEBSITE_HOST)
                }
            }
        }
    }
        StatusBarScrollScrim(
            scrollableState = settingsListState,
            topInset = topInset,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        if (!restrictedState.locked) {
            PinnedSettingsSearchBar(
                listState = settingsListState,
                pinnedTop = pinnedSearchTop,
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                measuredHeightPx = searchFieldHeightPx,
                onHeightMeasured = { searchFieldHeightPx = it },
            )
        }
    }

    // Dialogs
    if (showSealGraceDialog) {
        SealGraceDialog(
            currentHours = sealGraceHours,
            onSave = { hours ->
                CalibrationManager.setDisplaySealGraceHours(hours)
                showSealGraceDialog = false
            },
            onDismiss = { showSealGraceDialog = false }
        )
    }
    if (showUnitDialog) UnitPickerDialog(isMmol, { 
        viewModel.setUnit(it)
        showUnitDialog = false
        context.findActivity()?.hardRestart() 
    }, { showUnitDialog = false })
    if (showThemeDialog) ThemePickerDialog(themeMode, { onThemeChanged(it); showThemeDialog = false }, { showThemeDialog = false })
    if (showClearHistoryDialog) ClearHistoryDialog(
        onConfirm = { clearScope ->
            showClearHistoryDialog = false
            scope.launch {
                val cleared = tk.glucodata.data.DataManagement.clearHistory(clearScope)
                Toast.makeText(
                    context,
                    if (cleared) R.string.clear_history_done else R.string.clear_history_failed,
                    Toast.LENGTH_LONG
                ).show()
            }
        },
        onDismiss = { showClearHistoryDialog = false }
    )
    if (showFactoryResetDialog) ConfirmActionDialog(
        stringResource(R.string.factory_reset_confirm),
        stringResource(R.string.factory_reset_message),
        Symbols.WarningFilled,
        {
            showFactoryResetDialog = false
            scope.launch {
                // On success the system ends this process, so nothing below runs.
                if (!tk.glucodata.data.DataManagement.factoryReset()) {
                    Toast.makeText(context, R.string.factory_reset_failed, Toast.LENGTH_LONG).show()
                }
            }
        },
        { showFactoryResetDialog = false },
        isDestructive = true,
        confirmLabel = stringResource(R.string.factory_reset_action)
    )
    
    if (showExportDialog) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ExportDataSettingsSheet(
            onDismiss = { showExportDialog = false },
            sheetState = sheetState
        )
    }
    if (showScheduledBackupDialog) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ScheduledBackupSettingsSheet(
            onDismiss = { showScheduledBackupDialog = false },
            sheetState = sheetState,
            onConfigurationChanged = { scheduledBackupConfig = it }
        )
    }
    pendingSettingsImportUri?.let { uri ->
        ConfirmActionDialog(
            title = stringResource(R.string.settings_import_confirm_title),
            message = stringResource(R.string.settings_import_confirm_message),
            icon = Symbols.SettingsFilled,
            onConfirm = {
                pendingSettingsImportUri = null
                // A confirmed restore can finish and restart after navigation leaves this screen.
                val restoreScope = (context.findActivity() as? LifecycleOwner)?.lifecycleScope ?: scope
                restoreScope.launch {
                    val result = tk.glucodata.data.SettingsExporter.importFromJson(context, uri)
                    withContext(Dispatchers.Main) {
                        if (result.isSuccess) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.settings_import_successful),
                                Toast.LENGTH_LONG
                            ).show()
                            context.findActivity()?.fullRestart()
                        } else {
                            Toast.makeText(
                                context,
                                context.getString(
                                    R.string.import_failed_with_error,
                                    result.exceptionOrNull()?.localizedMessage
                                        ?: context.getString(R.string.unknown_error)
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            },
            onDismiss = { pendingSettingsImportUri = null }
        )
    }
    pendingExportPackageImportUri?.let { uri ->
        ConfirmActionDialog(
            title = stringResource(R.string.import_data_settings),
            message = stringResource(R.string.settings_import_confirm_message),
            icon = Symbols.FolderOpenFilled,
            onConfirm = {
                pendingExportPackageImportUri = null
                scope.launch {
                    val result = tk.glucodata.data.ExportPackageExporter.importFromJson(context, uri)
                    withContext(Dispatchers.Main) {
                        if (result.isSuccess) {
                            val summary = result.getOrThrow()
                            Toast.makeText(
                                context,
                                if (summary.restartRequired) {
                                    context.getString(R.string.settings_import_successful)
                                } else {
                                    context.getString(
                                        R.string.imported_readings_count,
                                        summary.historyReadings
                                    )
                                },
                                Toast.LENGTH_LONG
                            ).show()
                            if (summary.historyReadings > 0) {
                                viewModel.onHistoryImported()
                            } else {
                                viewModel.refreshData()
                            }
                            if (summary.restartRequired) {
                                context.findActivity()?.fullRestart()
                            }
                        } else {
                            Toast.makeText(
                                context,
                                context.getString(
                                    R.string.import_failed_with_error,
                                    result.exceptionOrNull()?.localizedMessage
                                        ?: context.getString(R.string.unknown_error)
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            },
            onDismiss = { pendingExportPackageImportUri = null }
        )
    }

    // ... Bottom of function ...

}


@Composable
fun PredictiveSimulationSettingsScreen(
    navController: NavController,
    viewModel: DashboardViewModel
) {
    val journalEnabled by viewModel.journalEnabled.collectAsStateWithLifecycle()
    val predictiveSimulationEnabled by viewModel.predictiveSimulationEnabled.collectAsStateWithLifecycle()
    val notificationChartPredictionEnabled by viewModel.predictiveSimulationNotificationChartEnabled.collectAsStateWithLifecycle()
    val trendMomentumEnabled by viewModel.predictionTrendMomentumEnabled.collectAsStateWithLifecycle()
    val modelProfile by viewModel.predictionModelProfile.collectAsStateWithLifecycle()
    val horizonMinutes by viewModel.predictionHorizonMinutes.collectAsStateWithLifecycle()
    val analysisEnabled by viewModel.predictionAnalysisEnabled.collectAsStateWithLifecycle()
    val adaptiveEnabled by viewModel.predictionAdaptiveEnabled.collectAsStateWithLifecycle()
    val analysisViewModel: PredictionAnalysisViewModel = viewModel()
    val analysisSnapshot by analysisViewModel.snapshot.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The model's state is read once per visit; it changes at most once a day.
    val adaptiveStatus = remember(adaptiveEnabled) {
        tk.glucodata.data.prediction.analysis.AdaptivePredictionStore.status(context)
    }
    LaunchedEffect(Unit) { analysisViewModel.refresh() }

    AppScaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.predictive_simulation_title),
                onNavigateBack = { navController.popBackStack() },
            )
        }
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.PREDICTION_MOMENTUM,
                SettingsSearchAnchors.PREDICTION_NOTIFICATION_CHART,
                SettingsSearchAnchors.PREDICTION_HORIZON,
                SettingsSearchAnchors.PREDICTION_RECORD,
                SettingsSearchAnchors.PREDICTION_ADAPTIVE,
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "master") {
                MasterSwitchCard(
                    title = stringResource(R.string.predictive_simulation_title),
                    subtitle = stringResource(R.string.predictive_simulation_summary),
                    checked = predictiveSimulationEnabled,
                    onCheckedChange = { viewModel.setPredictiveSimulationEnabled(it) },
                    icon = Symbols.ShowChartFilled,
                    iconTint = MaterialTheme.colorScheme.primary
                )
            }

            item(key = "behavior") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsSwitchItem(
                        title = stringResource(R.string.predictive_trend_momentum),
                        checked = trendMomentumEnabled,
                        onCheckedChange = { viewModel.setPredictionTrendMomentumEnabled(it) },
                        position = CardPosition.TOP,
                        enabled = predictiveSimulationEnabled,
                        searchAnchor = SettingsSearchAnchors.PREDICTION_MOMENTUM
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.predictive_notification_chart),
                        subtitle = stringResource(R.string.predictive_notification_chart_summary),
                        checked = notificationChartPredictionEnabled,
                        onCheckedChange = { viewModel.setPredictiveSimulationNotificationChartEnabled(it) },
                        position = CardPosition.BOTTOM,
                        enabled = predictiveSimulationEnabled,
                        searchAnchor = SettingsSearchAnchors.PREDICTION_NOTIFICATION_CHART
                    )
                }
            }

            item(key = "horizon") {
                PredictiveSimulationSettingsCard(
                    enabled = predictiveSimulationEnabled,
                    searchAnchor = SettingsSearchAnchors.PREDICTION_HORIZON,
                ) {
                    PredictiveSimulationParameterRow(
                        title = stringResource(R.string.predictive_forecast_horizon),
                        valueLabel = stringResource(R.string.predictive_horizon_value, horizonMinutes),
                        value = horizonMinutes.toFloat(),
                        valueRange = 30f..360f,
                        enabled = predictiveSimulationEnabled,
                        onValueChange = { viewModel.setPredictionHorizonMinutes(it.roundToInt()) }
                    )
                }
            }

            if (journalEnabled) {
                item(key = "model") {
                    SettingsItem(
                        title = stringResource(R.string.predictive_model_tuning),
                        subtitle = if (modelProfile.blocks.size == 1) {
                            stringResource(R.string.predictive_model_profile_summary_single)
                        } else {
                            stringResource(
                                R.string.predictive_model_profile_summary_count,
                                modelProfile.blocks.size
                            )
                        },
                        onClick = {
                            navController.navigate("settings/predictive-simulation/model-profile")
                        },
                        icon = Symbols.ScheduleFilled,
                        iconTint = MaterialTheme.colorScheme.secondary
                    )
                }
            }

            item(key = "analysis") {
                PredictionAnalysisSettingsGroup(
                    analysisEnabled = analysisEnabled,
                    onAnalysisEnabledChange = { viewModel.setPredictionAnalysisEnabled(it) },
                    accuracySummary = predictionAccuracySummary(analysisSnapshot, adaptiveEnabled),
                    onOpenAccuracy = { navController.navigate("settings/predictive-simulation/analysis") },
                    adaptiveEnabled = adaptiveEnabled,
                    adaptiveStatus = adaptiveStatus,
                    onAdaptiveEnabledChange = { viewModel.setPredictionAdaptiveEnabled(it) },
                    predictionEnabled = predictiveSimulationEnabled,
                )
            }
        }
    }
}

/**
 * Recording, its results, and the experimental adaptive forecast: one group, because the
 * accuracy screen is where the adaptive forecast earns its switch.
 */
@Composable
internal fun PredictionAnalysisSettingsGroup(
    analysisEnabled: Boolean,
    onAnalysisEnabledChange: (Boolean) -> Unit,
    accuracySummary: String,
    onOpenAccuracy: () -> Unit,
    adaptiveEnabled: Boolean,
    adaptiveStatus: tk.glucodata.data.prediction.analysis.AdaptivePredictionStore.Status,
    onAdaptiveEnabledChange: (Boolean) -> Unit,
    predictionEnabled: Boolean,
) {
    Column {
        SectionLabel(stringResource(R.string.prediction_analysis_section), topPadding = 12.dp)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SettingsSwitchItem(
                title = stringResource(R.string.prediction_analysis_record),
                subtitle = stringResource(R.string.prediction_analysis_record_summary),
                checked = analysisEnabled,
                onCheckedChange = onAnalysisEnabledChange,
                icon = Symbols.HistoryFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                searchAnchor = SettingsSearchAnchors.PREDICTION_RECORD,
            )
            SettingsItem(
                title = stringResource(R.string.prediction_analysis_accuracy),
                subtitle = accuracySummary,
                onClick = onOpenAccuracy,
                icon = Symbols.InsightsFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
            )
            SettingsSwitchItem(
                title = stringResource(R.string.prediction_adaptive_title),
                subtitle = when (adaptiveStatus) {
                    // Nothing learns while it is off, so "learning" would not be true yet.
                    is tk.glucodata.data.prediction.analysis.AdaptivePredictionStore.Status.Learning ->
                        stringResource(if (adaptiveEnabled) R.string.prediction_adaptive_learning else R.string.prediction_adaptive_summary)
                    is tk.glucodata.data.prediction.analysis.AdaptivePredictionStore.Status.NotBetter ->
                        stringResource(R.string.prediction_adaptive_not_better)
                    is tk.glucodata.data.prediction.analysis.AdaptivePredictionStore.Status.Ready -> {
                        val days = adaptiveStatus.trainingDays.roundToInt().coerceAtLeast(1)
                        pluralStringResource(R.plurals.prediction_adaptive_ready, days, days)
                    }
                },
                checked = adaptiveEnabled,
                onCheckedChange = onAdaptiveEnabledChange,
                icon = Symbols.AutoAwesomeFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                enabled = predictionEnabled,
                searchAnchor = SettingsSearchAnchors.PREDICTION_ADAPTIVE,
            )
        }
        Text(
            text = stringResource(R.string.prediction_adaptive_caption),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)
        )
    }
}

/** The accuracy row's subtitle: the 30-minute figure of the forecast on the chart, or why there is none. */
@Composable
private fun predictionAccuracySummary(
    snapshot: tk.glucodata.data.prediction.analysis.PredictionAnalysisSnapshot?,
    adaptiveShown: Boolean,
): String {
    val shown = if (adaptiveShown) tk.glucodata.data.prediction.analysis.ForecastModel.ADAPTIVE
    else tk.glucodata.data.prediction.analysis.ForecastModel.STANDARD
    val horizon = snapshot?.report?.model(shown)?.horizons?.firstOrNull { it.horizonMinutes == 30 }
    if (horizon == null || horizon.count < tk.glucodata.data.prediction.analysis.PredictionAccuracy.MIN_RELIABLE_COUNT) {
        return stringResource(R.string.prediction_analysis_accuracy_waiting)
    }
    val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
    val value = tk.glucodata.ui.util.GlucoseFormatter.formatFromMgDl(horizon.meanAbsoluteError, isMmol) + " " +
        stringResource(if (isMmol) R.string.unit_mmol else R.string.unit_mg)
    return stringResource(R.string.prediction_analysis_accuracy_summary, value)
}

@Composable
private fun PredictiveSimulationSettingsCard(
    enabled: Boolean,
    searchAnchor: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .settingsSearchAnchor(searchAnchor, cardShape(CardPosition.SINGLE))
            .alpha(if (enabled) 1f else 0.66f),
        shape = cardShape(CardPosition.SINGLE),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            content = content
        )
    }
}

@Composable
internal fun PredictiveSimulationParameterRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(SliderHeaderGap)
    ) {
        SliderHeader(label = title, value = valueLabel, enabled = enabled)
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled
        )
    }
}

// Components moved to tk.glucodata.ui.components.SettingsComponents.kt

// ============================================================================
// DIALOGS - M3 Expressive Style with proper layout
// ============================================================================

/**
 * How long a displayed value stays revisable — see
 * `tk.glucodata.data.ReadingDisplay.isSealedAt`. The choices are not evenly
 * spaced in hours, so the slider moves over their index: one stop per choice.
 * Nothing is applied until Save.
 */
@Composable
private fun SealGraceDialog(currentHours: Int, onSave: (Int) -> Unit, onDismiss: () -> Unit) {
    val choices = tk.glucodata.data.calibration.CalibrationManager.DISPLAY_SEAL_GRACE_HOURS_CHOICES
    var index by remember { mutableFloatStateOf(choices.indexOf(currentHours).coerceAtLeast(0).toFloat()) }
    val selectedHours = choices[index.roundToInt().coerceIn(0, choices.lastIndex)]
    val selectedDuration = pluralStringResource(R.plurals.duration_hours, selectedHours, selectedHours)
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                Text(
                    text = stringResource(R.string.freeze_displayed_values),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                Text(
                    text = stringResource(R.string.freeze_displayed_values_grace_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )
                Spacer(Modifier.height(16.dp))
                Column(modifier = Modifier.padding(horizontal = 24.dp)) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Text(
                            text = stringResource(R.string.freeze_displayed_values_after, selectedDuration),
                            style = MaterialTheme.typography.labelLargeEmphasized,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Slider(
                        value = index,
                        onValueChange = { index = it },
                        valueRange = 0f..choices.lastIndex.toFloat(),
                        steps = (choices.size - 2).coerceAtLeast(0),
                        modifier = Modifier.semantics { stateDescription = selectedDuration }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = pluralStringResource(R.plurals.duration_hours, choices.first(), choices.first()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = pluralStringResource(R.plurals.duration_hours, choices.last(), choices.last()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                        Text(stringResource(R.string.cancel))
                    }
                    TextButton(onClick = { onSave(selectedHours) }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                        Text(stringResource(R.string.save))
                    }
                }
            }
        }
    }
}

@Composable
private fun UnitPickerDialog(isMmol: Boolean, onSelect: (Int) -> Unit, onDismiss: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                Text(
                    text = stringResource(R.string.select_unit),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                listOf(stringResource(R.string.unit_mg) to 2, stringResource(R.string.unit_mmol) to 1).forEach { (label, value) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable { onSelect(value) }
                            .padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = (if (isMmol) 1 else 2) == value, onClick = null)
                        Spacer(Modifier.width(16.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
}

@Composable
private fun ThemePickerDialog(current: ThemeMode, onSelect: (ThemeMode) -> Unit, onDismiss: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                Text(
                    text = stringResource(R.string.choose_theme),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                ThemeMode.values().forEach { mode ->
                    val label = when(mode) { ThemeMode.SYSTEM -> stringResource(R.string.theme_system); ThemeMode.LIGHT -> stringResource(R.string.theme_light); ThemeMode.DARK -> stringResource(R.string.theme_dark) }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable { onSelect(mode) }
                            .padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = current == mode, onClick = null)
                        Spacer(Modifier.width(16.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
}

@Composable
internal fun SensorHandoverActionPickerDialog(
    currentAction: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        stringResource(R.string.sensor_handover_action_deactivate) to SensorHandoverRuntime.OLD_ACTION_DEACTIVATE,
        stringResource(R.string.sensor_handover_action_remove) to SensorHandoverRuntime.OLD_ACTION_REMOVE
    )
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                Text(
                    text = stringResource(R.string.sensor_handover_old_action_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                Text(
                    text = stringResource(R.string.sensor_handover_old_action_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                )
                options.forEach { (label, value) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable { onSelect(value) }
                            .padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = currentAction == value, onClick = null)
                        Spacer(Modifier.width(16.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
}

@Composable
internal fun PreviewWindowPickerDialog(
    currentMode: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        stringResource(R.string.preview_window_expanded_only) to 0,
        stringResource(R.string.preview_window_always) to 1,
        stringResource(R.string.preview_window_never) to 2
    )
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                Text(
                    text = stringResource(R.string.preview_window_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                Text(
                    text = stringResource(R.string.preview_window_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                )
                options.forEach { (label, value) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable { onSelect(value) }
                            .padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = currentMode == value, onClick = null)
                        Spacer(Modifier.width(16.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
}

@Composable
private fun ConfirmActionDialog(
    title: String,
    message: String,
    icon: ImageVector,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    isDestructive: Boolean = false,
    confirmLabel: String? = null
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(icon, null, tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) },
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (isDestructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors(),
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding
            ) { Text(confirmLabel ?: if (isDestructive) stringResource(R.string.delete) else stringResource(R.string.ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) } }
    )
}

/**
 * True when a currently active sensor is genuinely a Libre 2 / Libre 3.
 *
 * Deliberately does NOT reuse the native Libre check used for NFC readiness:
 * native `isLibre2()`/`isLibre3()` are defined by *exclusion* (anything that is
 * not AccuChek/Sibionics/Dexcom is reported as Libre), so Kotlin-driver sensors
 * such as Ottai — which have no native family flag but are mirrored into the
 * native glucose stream — come back as "Libre". Here we require a positive
 * LIBRE2/LIBRE3 kind and additionally drop any sensor claimed by a managed
 * Kotlin BLE driver.
 */
private fun hasActiveLibreSensorForLibreView(): Boolean = runCatching {
    Natives.activeSensors()?.filterNotNull().orEmpty().any { sensorId ->
        // Owned by a Kotlin BLE driver (Ottai, MQ, iCan, AiDex, Anytime, Sibionics) -> not Libre.
        val managed = runCatching { ManagedSensorRuntime.resolveDriver(sensorId) }.getOrNull()
        if (managed != null) return@any false
        val kind = runCatching {
            SensorSourceResolver.resolveSensorKind(sensorId, SensorSourceResolver.SENSOR_KIND_UNKNOWN)
        }.getOrDefault(SensorSourceResolver.SENSOR_KIND_UNKNOWN)
        kind == SensorSourceResolver.SENSOR_KIND_LIBRE2 || kind == SensorSourceResolver.SENSOR_KIND_LIBRE3
    }
}.getOrDefault(false)

/** True when a currently active sensor is a Dexcom. */
private fun hasActiveDexcomSensor(): Boolean = runCatching {
    Natives.activeSensors()?.filterNotNull().orEmpty().any { sensorId ->
        SensorSourceResolver.resolveSensorKind(sensorId, SensorSourceResolver.SENSOR_KIND_UNKNOWN) ==
            SensorSourceResolver.SENSOR_KIND_DEXCOM
    }
}.getOrDefault(false)

/** What Import offers in the file picker: JugglucoNG exports and history CSV/TSV files. */
private val importMimeTypes = arrayOf(
    "application/json",
    "application/gzip",
    "application/zstd",
    "text/*",
    "text/csv",
    "text/tab-separated-values",
    "*/*"
)

private fun hasActiveAiDexSensor(): Boolean = runCatching {
    Natives.activeSensors()?.filterNotNull().orEmpty().any { sensorId ->
        SensorSourceResolver.resolveSensorKind(sensorId, SensorSourceResolver.SENSOR_KIND_UNKNOWN) ==
            SensorSourceResolver.SENSOR_KIND_AIDEX
    }
}.getOrDefault(false)

private const val SETTINGS_SEARCH_SLOT_KEY = "search_slot"
private val SETTINGS_SEARCH_FIELD_FALLBACK_HEIGHT = 56.dp
private val PINNED_SEARCH_BOTTOM_GAP = 8.dp

internal data class PinnedSearchBarPlacement(
    val topPx: Int,
    val isPinned: Boolean,
)

/**
 * Computes the vertical placement of the Settings search bar and its masking backdrop.
 *
 * At rest, the bar tracks [slotOffsetPx] under the Settings title with zero backdrop.
 * Once the title scrolls off and the bar reaches [pinnedTopPx], it stays pinned and the
 * backdrop masks cards scrolling underneath so nothing peeks out above the search pill.
 */
internal fun computePinnedSearchBarPlacement(
    pinnedTopPx: Int,
    slotOffsetPx: Int?,
    titleBottomOffsetPx: Int?,
    firstVisibleItemIndex: Int,
): PinnedSearchBarPlacement {
    val offsetPx = slotOffsetPx ?: if (firstVisibleItemIndex == 0) titleBottomOffsetPx else null
    return PinnedSearchBarPlacement(
        topPx = pinnedTopPx + (offsetPx ?: 0).coerceAtLeast(0),
        isPinned = offsetPx?.let { it <= 0 } ?: (firstVisibleItemIndex > 0),
    )
}

@Composable
private fun PinnedSettingsSearchBar(
    listState: LazyListState,
    pinnedTop: Dp,
    query: String,
    onQueryChange: (String) -> Unit,
    measuredHeightPx: Int,
    onHeightMeasured: (Int) -> Unit,
) {
    val density = LocalDensity.current
    val pinnedTopPx = with(density) { pinnedTop.roundToPx() }
    val bottomGapPx = with(density) { PINNED_SEARCH_BOTTOM_GAP.toPx() }
    val fallbackHeightPx = with(density) { SETTINGS_SEARCH_FIELD_FALLBACK_HEIGHT.toPx() }
    val placementState = remember(listState, pinnedTopPx) {
        derivedStateOf {
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            val slotItem = visibleItems.firstOrNull { it.key == SETTINGS_SEARCH_SLOT_KEY }
            val titleItem = if (slotItem == null && listState.firstVisibleItemIndex == 0) {
                visibleItems.firstOrNull { it.key == "title" }
            } else {
                null
            }
            computePinnedSearchBarPlacement(
                pinnedTopPx = pinnedTopPx,
                slotOffsetPx = slotItem?.offset,
                titleBottomOffsetPx = titleItem?.let { it.offset + it.size },
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
            )
        }
    }
    val backdropColor = MaterialTheme.colorScheme.background

    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val placement = placementState.value
                if (!placement.isPinned) return@drawBehind
                val barHeightPx = if (measuredHeightPx > 0) measuredHeightPx.toFloat() else fallbackHeightPx
                // Cover underlapping cards with the same flat background as Settings.
                // Keep a small clean gap below the field instead of fading over card colors.
                val bottomPx = (placement.topPx + barHeightPx + bottomGapPx).coerceIn(0f, size.height)
                drawRect(color = backdropColor, size = Size(size.width, bottomPx))
            }
    )

    SettingsSearchField(
        query = query,
        onQueryChange = onQueryChange,
        modifier = Modifier
            .offset { IntOffset(0, placementState.value.topPx) }
            .padding(horizontal = TabScreenDefaults.Gutter)
            .onSizeChanged { onHeightMeasured(it.height) }
    )
}
