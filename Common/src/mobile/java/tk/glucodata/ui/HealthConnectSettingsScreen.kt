@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import tk.glucodata.ui.components.AdaptiveButtonRow
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.findActivity
import tk.glucodata.ui.viewmodel.DashboardViewModel

/**
 * Dedicated Health Connect settings:
 * - Non-invasive master switch at the top to pause all active integrations and restore the
 *   previous selection on resume (individual switches remain directly toggleable at all times).
 * - State-aware action buttons (`Sync now`, `Permissions`, or a single `Filled` recovery button
 *   only when permissions or a provider update are required).
 * - Directionally distinct Export (`primary`, outbound) and Import (`tertiary`, inbound) groups.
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

    val anyEnabled = glucoseExportEnabled || activityImportEnabled || weightImportEnabled || heartRateEnabled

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
                heartRateImport = heartRateEnabled,
            )
            HealthConnectSettings.savePausedSnapshot(context, snapshot)
            pausedSnapshot = snapshot.takeUnless { it.isEmpty }
            if (glucoseExportEnabled) {
                HealthConnectSettings.setGlucoseExportEnabled(activity, false)
                glucoseExportEnabled = false
            }
            if (activityImportEnabled) viewModel.setJournalHealthConnectActivityEnabled(false)
            if (weightImportEnabled) viewModel.setJournalHealthConnectWeightEnabled(false)
            if (heartRateEnabled) viewModel.setHeartRateEnabled(false)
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
            if (restore.heartRateImport && !heartRateEnabled) {
                viewModel.setHeartRateEnabled(true)
            }
            refreshTick++
        }
    }

    val effectiveStatus = if (statusLoaded) {
        permissionState.connectionStatus(
            glucoseExport = glucoseExportEnabled,
            activityImport = activityImportEnabled,
            weightImport = weightImportEnabled,
            heartRateImport = heartRateEnabled,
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
            heartRateImport = heartRateEnabled,
        )
    } else {
        emptySet()
    }

    val canSyncNow = statusLoaded && permissionState.isAvailable && (
        (activityImportEnabled && permissionState.activityGranted) ||
            (weightImportEnabled && permissionState.readWeightGranted)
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
        anyEnabled && (activityImportEnabled || weightImportEnabled) && statusLoaded -> when {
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
                                Icon(Symbols.SettingsFilled, contentDescription = null)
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
                SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE,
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
                item(key = "actions") {
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { HealthConnectSettings.openProviderStore(activity) },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.health_connect_update_action))
                    }
                }
            } else if (permissionState.isAvailable) {
                item(key = "actions") {
                    Spacer(Modifier.height(12.dp))
                    AdaptiveButtonRow(
                        modifier = Modifier.fillMaxWidth(),
                        spacing = 8.dp,
                    ) {
                        if (effectiveStatus == HealthConnectConnectionStatus.PERMISSIONS_NEEDED) {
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
                            ) {
                                Text(stringResource(R.string.health_connect_grant_permissions))
                            }
                        } else if (canSyncNow) {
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
                        ) {
                            Icon(
                                imageVector = Symbols.VerifiedUserFilled,
                                contentDescription = null,
                                modifier = Modifier.size(ButtonDefaults.IconSize),
                            )
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text(stringResource(R.string.health_connect_permissions_action))
                        }
                    }
                }
            }

            item(key = "export_header") {
                HealthConnectDirectionHeader(
                    icon = Symbols.UploadFilled,
                    title = stringResource(R.string.health_connect_direction_export_title),
                    description = stringResource(R.string.health_connect_direction_export_desc),
                    tint = exportTint,
                )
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

            item(key = "import_header") {
                HealthConnectDirectionHeader(
                    icon = Symbols.DownloadFilled,
                    title = stringResource(R.string.health_connect_direction_import_title),
                    description = stringResource(R.string.health_connect_direction_import_desc),
                    tint = importTint,
                )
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
                val heartRatePermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    heartRateEnabled &&
                    !permissionState.readHeartRateGranted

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
                        title = stringResource(R.string.health_connect_import_heart_rate_title),
                        subtitle = heartRateSubtitle,
                        checked = heartRateEnabled,
                        enabled = permissionState.isAvailable || heartRateEnabled,
                        icon = Symbols.FavoriteFilled,
                        iconTint = importTint,
                        position = CardPosition.BOTTOM,
                        searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE,
                        onCheckedChange = { enabled ->
                            clearPausedSnapshot()
                            viewModel.setHeartRateEnabled(enabled)
                            refreshTick++
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthConnectDirectionHeader(
    icon: ImageVector,
    title: String,
    description: String,
    tint: Color,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = tint,
            )
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
