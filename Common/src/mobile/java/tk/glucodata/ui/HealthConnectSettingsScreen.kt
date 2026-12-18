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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import tk.glucodata.HealthConnectPermissionState
import tk.glucodata.HealthConnectSdkState
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.IconTileDefaults
import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.findActivity
import tk.glucodata.ui.viewmodel.DashboardViewModel

/**
 * Dedicated Health Connect settings: live SDK/permission status, export and import data-access
 * toggles, manual activity sync, and a direct link to system Health Connect permissions.
 * Chart presentation options (such as heart rate line/strip/tooltip) stay in Dashboard & charts.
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
    val heartRateChartView by viewModel.heartRateChartView.collectAsStateWithLifecycle()
    val heartRateEnabled = heartRateChartView != HeartRateChartView.OFF

    var glucoseExportEnabled by rememberSaveable {
        mutableStateOf(HealthConnectSettings.glucoseExportEnabled())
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

    val effectiveStatus = if (statusLoaded) {
        permissionState.connectionStatus(
            glucoseExport = glucoseExportEnabled,
            activityImport = activityImportEnabled,
            heartRateImport = heartRateEnabled,
        )
    } else if (glucoseExportEnabled || activityImportEnabled || heartRateEnabled) {
        HealthConnectConnectionStatus.CONNECTED
    } else {
        HealthConnectConnectionStatus.NOT_CONNECTED
    }

    val missingToRequest = if (statusLoaded) {
        permissionState.permissionsToRequest(
            glucoseExport = glucoseExportEnabled,
            activityImport = activityImportEnabled,
            heartRateImport = heartRateEnabled,
        )
    } else {
        emptySet()
    }

    val showSyncNow = statusLoaded &&
        permissionState.isAvailable &&
        activityImportEnabled &&
        permissionState.activityGranted

    val dataTint = MaterialTheme.colorScheme.tertiary
    val systemTint = MaterialTheme.colorScheme.secondary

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
                SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE,
                SettingsSearchAnchors.HEALTH_CONNECT_PERMISSIONS,
            ),
        )

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
        ) {
            item(key = "status") {
                HealthConnectStatusCard(
                    status = effectiveStatus,
                    onGrantPermissions = {
                        val launched = HealthConnectSettings.requestPermissions(activity, missingToRequest)
                        if (!launched && !HealthConnectSettings.openPermissions(context)) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.health_connect_unavailable_toast),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    onUpdateProvider = {
                        HealthConnectSettings.openProviderStore(activity)
                    },
                )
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
                    iconTint = dataTint,
                    position = CardPosition.SINGLE,
                    searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_GLUCOSE_EXPORT,
                    onCheckedChange = { enabled ->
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
                val heartRatePermissionMissing = statusLoaded &&
                    permissionState.isAvailable &&
                    heartRateEnabled &&
                    !permissionState.readHeartRateGranted

                val activitySubtitle = when {
                    activityPermissionMissing -> stringResource(R.string.health_connect_activity_permission_needed)
                    activityImportEnabled && !journalEnabled -> stringResource(R.string.health_connect_activity_journal_off)
                    else -> stringResource(R.string.journal_import_health_activity_desc)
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
                        iconTint = dataTint,
                        position = CardPosition.TOP,
                        searchAnchor = SettingsSearchAnchors.JOURNAL_HEALTH_ACTIVITY,
                        onCheckedChange = { enabled ->
                            viewModel.setJournalHealthConnectActivityEnabled(enabled)
                            refreshTick++
                        },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.health_connect_import_heart_rate_title),
                        subtitle = heartRateSubtitle,
                        checked = heartRateEnabled,
                        enabled = permissionState.isAvailable || heartRateEnabled,
                        icon = Symbols.FavoriteFilled,
                        iconTint = dataTint,
                        position = CardPosition.BOTTOM,
                        searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE,
                        onCheckedChange = { enabled ->
                            viewModel.setHeartRateEnabled(enabled)
                            refreshTick++
                        },
                    )
                }
            }

            item(key = "permissions_label") {
                SectionLabel(stringResource(R.string.health_connect_section_permissions))
            }
            item(key = "permissions") {
                val syncSubtitle = when {
                    permissionState.readBackgroundGranted ->
                        stringResource(R.string.health_connect_sync_background_active)
                    permissionState.supportsBackgroundRead ->
                        stringResource(R.string.health_connect_sync_foreground_only)
                    else ->
                        stringResource(R.string.health_connect_sync_when_open)
                }
                val permissionsSubtitle = when {
                    statusLoaded && permissionState.isAvailable && permissionState.grantedCount > 0 ->
                        stringResource(
                            R.string.health_connect_permissions_granted_count,
                            permissionState.grantedCount,
                            permissionState.totalKnownPermissions,
                        )
                    else ->
                        stringResource(R.string.health_connect_manage_permissions_desc)
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (showSyncNow) {
                        SettingsItem(
                            title = stringResource(R.string.health_connect_sync_now_title),
                            subtitle = syncSubtitle,
                            icon = Symbols.SyncFilled,
                            iconTint = systemTint,
                            position = CardPosition.TOP,
                            onClick = {
                                if (HealthConnectSettings.syncActivityNow(activity)) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.health_connect_sync_started),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        )
                    }
                    SettingsItem(
                        title = stringResource(R.string.health_connect_manage_permissions_title),
                        subtitle = permissionsSubtitle,
                        icon = Symbols.VerifiedUserFilled,
                        iconTint = systemTint,
                        position = if (showSyncNow) CardPosition.BOTTOM else CardPosition.SINGLE,
                        searchAnchor = SettingsSearchAnchors.HEALTH_CONNECT_PERMISSIONS,
                        trailingContent = {
                            Icon(
                                imageVector = Symbols.OpenInNewFilled,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = {
                            if (!HealthConnectSettings.openPermissions(context)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.health_connect_unavailable_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthConnectStatusCard(
    status: HealthConnectConnectionStatus,
    onGrantPermissions: () -> Unit,
    onUpdateProvider: () -> Unit,
) {
    val statusTint = when (status) {
        HealthConnectConnectionStatus.CONNECTED -> StatusPalette.success()
        HealthConnectConnectionStatus.PERMISSIONS_NEEDED,
        HealthConnectConnectionStatus.UPDATE_REQUIRED -> StatusPalette.warning()
        HealthConnectConnectionStatus.NOT_CONNECTED,
        HealthConnectConnectionStatus.UNAVAILABLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val title = when (status) {
        HealthConnectConnectionStatus.CONNECTED -> stringResource(R.string.health_connect_status_connected)
        HealthConnectConnectionStatus.PERMISSIONS_NEEDED -> stringResource(R.string.health_connect_status_permissions_needed)
        HealthConnectConnectionStatus.UPDATE_REQUIRED -> stringResource(R.string.health_connect_status_update_required)
        HealthConnectConnectionStatus.UNAVAILABLE -> stringResource(R.string.health_connect_status_unavailable)
        HealthConnectConnectionStatus.NOT_CONNECTED -> stringResource(R.string.health_connect_status_not_connected)
    }

    val subtitle = when (status) {
        HealthConnectConnectionStatus.CONNECTED ->
            stringResource(R.string.health_connect_status_connected_desc)
        HealthConnectConnectionStatus.PERMISSIONS_NEEDED ->
            stringResource(R.string.health_connect_status_permissions_needed_desc)
        HealthConnectConnectionStatus.UPDATE_REQUIRED ->
            stringResource(R.string.health_connect_status_update_required_desc)
        HealthConnectConnectionStatus.UNAVAILABLE ->
            stringResource(R.string.health_connect_status_unavailable_desc)
        HealthConnectConnectionStatus.NOT_CONNECTED ->
            stringResource(R.string.health_connect_status_not_connected_desc)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(
                    icon = Symbols.HealthAndSafetyFilled,
                    tint = statusTint,
                    containerColor = statusTint.copy(alpha = IconTileDefaults.ContainerAlpha),
                )
                Spacer(Modifier.width(IconTileDefaults.Gap))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            if (status == HealthConnectConnectionStatus.PERMISSIONS_NEEDED) {
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onGrantPermissions,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.health_connect_grant_permissions))
                }
            } else if (status == HealthConnectConnectionStatus.UPDATE_REQUIRED) {
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onUpdateProvider,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.health_connect_update_action))
                }
            }
        }
    }
}
