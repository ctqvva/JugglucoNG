@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.HealthConnectConnectionStatus
import tk.glucodata.HealthConnectPauseSnapshot
import tk.glucodata.HealthConnectPermissionState
import tk.glucodata.HealthConnectSdkState
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.findActivity
import tk.glucodata.ui.viewmodel.DashboardViewModel

/**
 * Dedicated Health Connect settings:
 * - Non-invasive master switch at the top to pause all active integrations and restore the
 *   previous selection on resume (individual switches remain directly toggleable at all times).
 * - Full-width 56dp recovery CTA only when permissions or a provider update are needed.
 * - Standard Export and Import switch groups, with a section-scoped `Sync now` button under
 *   Import and a 56dp full-width `Manage permissions` OutlinedButton at the bottom.
 * Chart presentation options (heart rate line/strip/tooltip) remain in Dashboard & charts.
 */
@Composable
fun HealthConnectSettingsScreen(
    navController: NavController,
    viewModel: DashboardViewModel,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current

    val journalEnabled by viewModel.journalEnabled.collectAsStateWithLifecycle()
    val activityImportEnabled by viewModel.journalHealthConnectActivityEnabled.collectAsStateWithLifecycle()
    val weightImportEnabled by viewModel.journalHealthConnectWeightEnabled.collectAsStateWithLifecycle()
    val bloodPressureImportEnabled by viewModel.journalHealthConnectBloodPressureEnabled.collectAsStateWithLifecycle()
    val restingHeartRateEnabled by viewModel.journalHealthConnectRestingHeartRateEnabled.collectAsStateWithLifecycle()
    val heartRateChartView by viewModel.heartRateChartView.collectAsStateWithLifecycle()
    val heartRateEnabled = heartRateChartView != HeartRateChartView.OFF

    var glucoseExportEnabled by rememberSaveable {
        mutableStateOf(HealthConnectSettings.glucoseExportEnabled())
    }
    var pausedSnapshot by remember {
        mutableStateOf(HealthConnectSettings.loadPausedSnapshot(context))
    }
    var refreshTick by remember { mutableIntStateOf(0) }
    var permissionState by remember {
        mutableStateOf(
            HealthConnectPermissionState(
                sdkState = if (HealthConnectSettings.isSupported) {
                    HealthConnectSdkState.AVAILABLE
                } else {
                    HealthConnectSdkState.UNSUPPORTED
                }
            )
        )
    }
    var statusLoaded by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                glucoseExportEnabled = HealthConnectSettings.glucoseExportEnabled()
                pausedSnapshot = HealthConnectSettings.loadPausedSnapshot(context)
                viewModel.refreshHeartRatePermission()
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(context, refreshTick) {
        permissionState = withContext(Dispatchers.IO) {
            HealthConnectSettings.readPermissionState(context)
        }
        statusLoaded = true
    }

    val anyEnabled = glucoseExportEnabled || activityImportEnabled || weightImportEnabled ||
        bloodPressureImportEnabled || heartRateEnabled || restingHeartRateEnabled

    fun clearPausedSnapshot() {
        if (pausedSnapshot != null) {
            HealthConnectSettings.clearPausedSnapshot(context)
            pausedSnapshot = null
        }
    }

    fun onMasterToggle(enabled: Boolean) {
        if (!enabled) {
            val snapshot = HealthConnectPauseSnapshot(
                glucoseExport = glucoseExportEnabled,
                activityImport = activityImportEnabled,
                weightImport = weightImportEnabled,
                bloodPressureImport = bloodPressureImportEnabled,
                heartRateImport = heartRateEnabled,
                restingHeartRateImport = restingHeartRateEnabled,
            )
            HealthConnectSettings.savePausedSnapshot(context, snapshot)
            pausedSnapshot = snapshot.takeUnless { it.isEmpty }
            if (glucoseExportEnabled) {
                HealthConnectSettings.setGlucoseExportEnabled(activity, false)
                glucoseExportEnabled = false
            }
            if (activityImportEnabled) viewModel.setJournalHealthConnectActivityEnabled(false)
            if (weightImportEnabled) viewModel.setJournalHealthConnectWeightEnabled(false)
            if (bloodPressureImportEnabled) viewModel.setJournalHealthConnectBloodPressureEnabled(false)
            if (heartRateEnabled) viewModel.setHeartRateEnabled(false)
            if (restingHeartRateEnabled) viewModel.setJournalHealthConnectRestingHeartRateEnabled(false)
            refreshTick++
        } else {
            val restore = pausedSnapshot ?: return
            HealthConnectSettings.clearPausedSnapshot(context)
            pausedSnapshot = null
            if (restore.glucoseExport && !glucoseExportEnabled) {
                HealthConnectSettings.setGlucoseExportEnabled(activity, true)
                glucoseExportEnabled = true
            }
            if (restore.activityImport && !activityImportEnabled) {
                viewModel.setJournalHealthConnectActivityEnabled(true)
            }
            if (restore.weightImport && !weightImportEnabled) {
                viewModel.setJournalHealthConnectWeightEnabled(true)
            }
            if (restore.bloodPressureImport && !bloodPressureImportEnabled) {
                viewModel.setJournalHealthConnectBloodPressureEnabled(true)
            }
            if (restore.heartRateImport && !heartRateEnabled) {
                viewModel.setHeartRateEnabled(true)
            }
            if (restore.restingHeartRateImport && !restingHeartRateEnabled) {
                viewModel.setJournalHealthConnectRestingHeartRateEnabled(true)
            }
            refreshTick++
        }
    }

    val effectiveStatus = if (statusLoaded) {
        permissionState.connectionStatus(
            glucoseExport = glucoseExportEnabled,
            activityImport = activityImportEnabled,
            weightImport = weightImportEnabled,
            bloodPressureImport = bloodPressureImportEnabled,
            heartRateImport = heartRateEnabled,
            restingHeartRateImport = restingHeartRateEnabled,
        )
    } else if (anyEnabled) {
        HealthConnectConnectionStatus.CONNECTED
    } else {
        HealthConnectConnectionStatus.NOT_CONNECTED
    }

    val missingToRequest = if (statusLoaded) {
        permissionState.permissionsToRequest(
            glucoseExport = glucoseExportEnabled,
            activityImport = activityImportEnabled,
            weightImport = weightImportEnabled,
            bloodPressureImport = bloodPressureImportEnabled,
            heartRateImport = heartRateEnabled,
            restingHeartRateImport = restingHeartRateEnabled,
        )
    } else {
        emptySet()
    }

    val canSyncNow = statusLoaded && permissionState.isAvailable && (
        (activityImportEnabled && permissionState.activityGranted) ||
            (weightImportEnabled && permissionState.readWeightGranted) ||
            (bloodPressureImportEnabled && permissionState.readBloodPressureGranted)
        )

    val exportTint = MaterialTheme.colorScheme.primary
    val importTint = MaterialTheme.colorScheme.tertiary

    val masterTitle = when {
        effectiveStatus == HealthConnectConnectionStatus.UPDATE_REQUIRED ->
            stringResource(R.string.health_connect_status_update_required)
        effectiveStatus == HealthConnectConnectionStatus.UNAVAILABLE ->
            stringResource(R.string.health_connect_status_unavailable)
        effectiveStatus == HealthConnectConnectionStatus.PERMISSIONS_NEEDED ->
            stringResource(R.string.health_connect_status_permissions_needed)
        anyEnabled ->
            stringResource(R.string.health_connect_status_connected)
        pausedSnapshot != null ->
            stringResource(R.string.health_connect_status_paused)
        else ->
            stringResource(R.string.health_connect_status_not_connected)
    }

    val masterSubtitle = when {
        effectiveStatus == HealthConnectConnectionStatus.UPDATE_REQUIRED ->
            stringResource(R.string.health_connect_status_update_required_desc)
        effectiveStatus == HealthConnectConnectionStatus.UNAVAILABLE ->
            stringResource(R.string.health_connect_status_unavailable_desc)
        effectiveStatus == HealthConnectConnectionStatus.PERMISSIONS_NEEDED ->
            stringResource(R.string.health_connect_status_permissions_needed_desc)
        anyEnabled && (activityImportEnabled || weightImportEnabled || bloodPressureImportEnabled) && statusLoaded -> when {
            permissionState.readBackgroundGranted ->
                stringResource(R.string.health_connect_sync_background_active)
            permissionState.supportsBackgroundRead ->
                stringResource(R.string.health_connect_sync_foreground_only)
            else ->
                stringResource(R.string.health_connect_sync_when_open)
        }
        anyEnabled ->
            stringResource(R.string.health_connect_status_connected_desc)
        pausedSnapshot != null ->
            stringResource(R.string.health_connect_status_paused_desc)
        else ->
            stringResource(R.string.health_connect_status_not_connected_desc)
    }

    val masterIconTint = when (effectiveStatus) {
        HealthConnectConnectionStatus.PERMISSIONS_NEEDED,
        HealthConnectConnectionStatus.UPDATE_REQUIRED -> StatusPalette.warning()
        HealthConnectConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.primary
        HealthConnectConnectionStatus.NOT_CONNECTED,
        HealthConnectConnectionStatus.UNAVAILABLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    AppScaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.health_connect_title),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    if (permissionState.isAvailable) {
                        IconButtonTooltip(stringResource(R.string.health_connect_open_settings)) {
                            IconButton(
                                onClick = {
                                    if (!HealthConnectSettings.openSettings(context)) {
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.health_connect_unavailable_toast),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                },
                                shapes = IconButtonDefaults.shapes(),
                            ) {
                                Icon(
                                    Symbols.SettingsFilled,
                                    contentDescription = stringResource(R.string.health_connect_open_settings),
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.HEALTH_CONNECT_GLUCOSE_EXPORT,
                SettingsSearchAnchors.JOURNAL_HEALTH_ACTIVITY,
                SettingsSearchAnchors.JOURNAL_HEALTH_WEIGHT,
                SettingsSearchAnchors.JOURNAL_HEALTH_BLOOD_PRESSURE,
                SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE,
                SettingsSearchAnchors.HEALTH_CONNECT_RESTING_HEART_RATE,
            ),
        )

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
        ) {
            item(key = "master") {
                MasterSwitchCard(
                    title = masterTitle,
                    subtitle = masterSubtitle,
                    checked = anyEnabled,
                    onCheckedChange = ::onMasterToggle,
                    icon = Symbols.HealthAndSafetyFilled,
                    iconTint = masterIconTint,
                    enabled = permissionState.isAvailable && (anyEnabled || pausedSnapshot != null),
                )
            }

            if (effectiveStatus == HealthConnectConnectionStatus.UPDATE_REQUIRED) {
                item(key = "recovery") {
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { HealthConnectSettings.openProviderStore(activity) },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    ) {
                        Text(stringResource(R.string.health_connect_update_action))
                    }
                }
            } else if (effectiveStatus == HealthConnectConnectionStatus.PERMISSIONS_NEEDED) {
                item(key = "recovery") {
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = {
                            val launched = HealthConnectSettings.requestPermissions(activity, missingToRequest)
                            if (!launched && !HealthConnectSettings.openPermissions(context)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.health_connect_unavailable_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    ) {
                        Text(stringResource(R.string.health_connect_grant_permissions))
                    }
                }
            }

            item(key = "export_label") {
                SectionLabel(stringResource(R.string.health_connect_section_export))
            }
            item(key = "export") {
                val glucosePermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    glucoseExportEnabled &&
                    !permissionState.writeGlucoseGranted
                SettingsSwitchItem(
                    title = stringResource(R.string.health_connect_export_glucose_title),
                    subtitle = stringResource(
                        if (glucosePermissionMissing) {
                            R.string.health_connect_export_glucose_permission_needed
                        } else {
                            R.string.health_connect_export_glucose_desc
                        }
                    ),
                    checked = glucoseExportEnabled,
                    enabled = permissionState.isAvailable || glucoseExportEnabled,
                    icon = Symbols.WaterDropFilled,
                    iconTint = exportTint,
                    position = CardPosition.SINGLE,
                    searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_GLUCOSE_EXPORT,
                    onCheckedChange = { enabled ->
                        clearPausedSnapshot()
                        HealthConnectSettings.setGlucoseExportEnabled(activity, enabled)
                        glucoseExportEnabled = enabled
                        refreshTick++
                    },
                )
            }

            item(key = "import_label") {
                SectionLabel(stringResource(R.string.health_connect_section_import))
            }
            item(key = "import") {
                val activityPermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    activityImportEnabled &&
                    !permissionState.activityGranted
                val weightPermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    weightImportEnabled &&
                    !permissionState.readWeightGranted
                val bloodPressurePermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    bloodPressureImportEnabled &&
                    !permissionState.readBloodPressureGranted
                val heartRatePermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    heartRateEnabled &&
                    !permissionState.readHeartRateGranted
                val restingHeartRatePermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    restingHeartRateEnabled &&
                    !permissionState.readRestingHeartRateGranted

                val activitySubtitle = when {
                    activityPermissionMissing -> stringResource(R.string.health_connect_activity_permission_needed)
                    activityImportEnabled && !journalEnabled -> stringResource(R.string.health_connect_activity_journal_off)
                    else -> stringResource(R.string.journal_import_health_activity_desc)
                }

                val weightSubtitle = when {
                    weightPermissionMissing -> stringResource(R.string.health_connect_weight_permission_needed)
                    weightImportEnabled && !journalEnabled -> stringResource(R.string.health_connect_weight_journal_off)
                    else -> stringResource(R.string.journal_import_health_weight_desc)
                }

                val bloodPressureSubtitle = when {
                    bloodPressurePermissionMissing -> stringResource(R.string.health_connect_blood_pressure_permission_needed)
                    bloodPressureImportEnabled && !journalEnabled -> stringResource(R.string.health_connect_blood_pressure_journal_off)
                    else -> stringResource(R.string.health_connect_import_blood_pressure_desc)
                }

                val heartRateStyleLabel = when (heartRateChartView) {
                    HeartRateChartView.LINE -> stringResource(R.string.heart_rate_chart_line)
                    HeartRateChartView.STRIP -> stringResource(R.string.heart_rate_chart_strip)
                    HeartRateChartView.TOOLTIP -> stringResource(R.string.heart_rate_chart_tooltip)
                    HeartRateChartView.OFF -> ""
                }
                val heartRateSubtitle = when {
                    heartRatePermissionMissing -> stringResource(R.string.heart_rate_chart_permission_needed)
                    heartRateEnabled -> stringResource(R.string.health_connect_heart_rate_chart_summary, heartRateStyleLabel)
                    else -> stringResource(R.string.heart_rate_chart_desc)
                }

                val restingHeartRateSubtitle = when {
                    restingHeartRatePermissionMissing ->
                        stringResource(R.string.health_connect_resting_heart_rate_permission_needed)
                    else ->
                        stringResource(R.string.health_connect_import_resting_heart_rate_desc)
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsSwitchItem(
                        title = stringResource(R.string.health_connect_import_activity_title),
                        subtitle = activitySubtitle,
                        checked = activityImportEnabled,
                        enabled = permissionState.isAvailable || activityImportEnabled,
                        icon = Symbols.DirectionsRunFilled,
                        iconTint = importTint,
                        position = CardPosition.TOP,
                        searchAnchor = SettingsSearchAnchors.JOURNAL_HEALTH_ACTIVITY,
                        onCheckedChange = { enabled ->
                            clearPausedSnapshot()
                            viewModel.setJournalHealthConnectActivityEnabled(enabled)
                            refreshTick++
                        },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.health_connect_import_weight_title),
                        subtitle = weightSubtitle,
                        checked = weightImportEnabled,
                        enabled = permissionState.isAvailable || weightImportEnabled,
                        icon = Symbols.MonitorWeightFilled,
                        iconTint = importTint,
                        position = CardPosition.MIDDLE,
                        searchAnchor = SettingsSearchAnchors.JOURNAL_HEALTH_WEIGHT,
                        onCheckedChange = { enabled ->
                            clearPausedSnapshot()
                            viewModel.setJournalHealthConnectWeightEnabled(enabled)
                            refreshTick++
                        },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.health_connect_import_blood_pressure_title),
                        subtitle = bloodPressureSubtitle,
                        checked = bloodPressureImportEnabled,
                        enabled = permissionState.isAvailable || bloodPressureImportEnabled,
                        icon = Symbols.SpeedFilled,
                        iconTint = importTint,
                        position = CardPosition.MIDDLE,
                        searchAnchor = SettingsSearchAnchors.JOURNAL_HEALTH_BLOOD_PRESSURE,
                        onCheckedChange = { enabled ->
                            clearPausedSnapshot()
                            viewModel.setJournalHealthConnectBloodPressureEnabled(enabled)
                            refreshTick++
                        },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.health_connect_import_heart_rate_title),
                        subtitle = heartRateSubtitle,
                        checked = heartRateEnabled,
                        enabled = permissionState.isAvailable || heartRateEnabled,
                        icon = Symbols.FavoriteFilled,
                        iconTint = importTint,
                        position = CardPosition.MIDDLE,
                        searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE,
                        onCheckedChange = { enabled ->
                            clearPausedSnapshot()
                            viewModel.setHeartRateEnabled(enabled)
                            refreshTick++
                        },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.health_connect_import_resting_heart_rate_title),
                        subtitle = restingHeartRateSubtitle,
                        checked = restingHeartRateEnabled,
                        enabled = permissionState.isAvailable || restingHeartRateEnabled,
                        icon = Symbols.FavoriteFilled,
                        iconTint = importTint,
                        position = CardPosition.BOTTOM,
                        searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_RESTING_HEART_RATE,
                        onCheckedChange = { enabled ->
                            clearPausedSnapshot()
                            viewModel.setJournalHealthConnectRestingHeartRateEnabled(enabled)
                            refreshTick++
                        },
                    )
                }
            }

            if (canSyncNow) {
                item(key = "sync_now") {
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(
                        onClick = {
                            if (HealthConnectSettings.syncNow(activity)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.health_connect_sync_started),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(
                            imageVector = Symbols.SyncFilled,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.health_connect_sync_now_action))
                    }
                }
            }

            if (permissionState.isAvailable) {
                item(key = "manage_permissions") {
                    Spacer(Modifier.height(24.dp))
                    val permissionsLabel = if (statusLoaded && permissionState.grantedCount > 0) {
                        stringResource(
                            R.string.health_connect_manage_permissions_with_count,
                            permissionState.grantedCount,
                            permissionState.totalKnownPermissions,
                        )
                    } else {
                        stringResource(R.string.health_connect_manage_permissions_title)
                    }
                    OutlinedButton(
                        onClick = {
                            if (!HealthConnectSettings.openPermissions(context)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.health_connect_unavailable_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    ) {
                        Icon(
                            imageVector = Symbols.VerifiedUserFilled,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(permissionsLabel)
                    }
                }
            }
        }
    }
}
