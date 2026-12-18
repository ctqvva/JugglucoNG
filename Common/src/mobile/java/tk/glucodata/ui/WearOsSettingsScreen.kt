@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.AutoSensorSwitch
import tk.glucodata.BuildConfig
import tk.glucodata.MessageSender
import tk.glucodata.R
import tk.glucodata.WatchInterop
import tk.glucodata.WearSensorClaimState
import tk.glucodata.WearSensorClaimStatus
import tk.glucodata.WearToggleSync
import tk.glucodata.ui.components.AdaptiveButtonRow
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.DeviceCardDefaults
import tk.glucodata.ui.components.DeviceDetail
import tk.glucodata.ui.components.DeviceDetailTable
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.StableModalBottomSheet
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.rememberSensorReadingAgeText
import tk.glucodata.update.AppUpdateSettings

internal enum class WearVersionStatus {
    APP_MISSING,
    PROTOCOL_MISMATCH,
    MATCHING,
    MISMATCH,
    UNKNOWN,
}

internal enum class WearHistoryStatus {
    UP_TO_DATE,
    LIVE_ONLY,
    NOT_SYNCED,
}

internal enum class WearSettingsSyncStatus {
    SYNCHRONIZED,
    PENDING,
}

internal enum class WearSensorRouteStatus {
    DIRECT_ON_WATCH,
    SWITCHING_TO_WATCH,
    VIA_PHONE_AUTO,
    VIA_PHONE,
}

internal fun deriveWearVersionStatus(
    node: WatchInterop.WearNodeInfo?,
    phoneVersionName: String = BuildConfig.VERSION_NAME,
    phoneVersionCode: Int = BuildConfig.VERSION_CODE,
): WearVersionStatus {
    if (node == null) return WearVersionStatus.UNKNOWN
    if (!node.appInstalled) return WearVersionStatus.APP_MISSING
    if (!node.protocolMatches) return WearVersionStatus.PROTOCOL_MISMATCH
    val watchVersion = node.appVersion?.trim().orEmpty()
    val watchCode = node.versionCode
    if (watchVersion.isEmpty() && watchCode == null) return WearVersionStatus.UNKNOWN
    val versionMatches = watchVersion.isNotEmpty() && watchVersion == phoneVersionName.trim()
    val codeMatches = watchCode != null && phoneVersionCode > 0 && watchCode == phoneVersionCode
    return if (versionMatches || codeMatches) WearVersionStatus.MATCHING else WearVersionStatus.MISMATCH
}

internal fun deriveWearHistoryStatus(syncStatus: WatchInterop.WearSyncStatus): WearHistoryStatus = when {
    syncStatus.lastHistorySyncMs > 0L -> WearHistoryStatus.UP_TO_DATE
    syncStatus.lastGlucoseSyncMs > 0L || syncStatus.lastServedMs > 0L -> WearHistoryStatus.LIVE_ONLY
    else -> WearHistoryStatus.NOT_SYNCED
}

internal fun deriveWearSettingsSyncStatus(syncStatus: WatchInterop.WearSyncStatus): WearSettingsSyncStatus =
    if (syncStatus.lastSettingsSyncMs > 0L && syncStatus.lastAlertsSyncMs > 0L) {
        WearSettingsSyncStatus.SYNCHRONIZED
    } else {
        WearSettingsSyncStatus.PENDING
    }

internal fun deriveWearSensorRouteStatus(
    node: WatchInterop.WearNodeInfo?,
    directOnWatch: Boolean,
    autoSwitch: Boolean,
): WearSensorRouteStatus = when {
    node?.claimState == WearSensorClaimState.CONNECTED -> WearSensorRouteStatus.DIRECT_ON_WATCH
    directOnWatch && node?.directPending == true -> WearSensorRouteStatus.SWITCHING_TO_WATCH
    autoSwitch -> WearSensorRouteStatus.VIA_PHONE_AUTO
    else -> WearSensorRouteStatus.VIA_PHONE
}

internal fun wearReleasesPageUrl(updateSourceUrl: String): String {
    val trimmed = updateSourceUrl.trim().trimEnd('/')
    val apiPrefix = "https://api.github.com/repos/"
    if (trimmed.startsWith(apiPrefix, ignoreCase = true)) {
        val rest = trimmed.substring(apiPrefix.length).removeSuffix("/releases")
        if (rest.isNotEmpty()) return "https://github.com/$rest/releases"
    }
    if (trimmed.startsWith("https://github.com/", ignoreCase = true) && !trimmed.endsWith("/releases", ignoreCase = true)) {
        return "$trimmed/releases"
    }
    return trimmed
}

/**
 * Wear OS operational status and configuration screen.
 *
 * Tier 2 (operational): shows the connected watch's real sync, version, and sensor-routing
 * state in one calm card, exposes immediate-persistence routing settings below, and keeps
 * maintenance actions in the top-bar overflow menu.
 */
@Composable
fun WearOsConfigScreen(navController: NavController) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    var nodes by remember { mutableStateOf<List<WatchInterop.WearNodeInfo>>(emptyList()) }
    var selectedNodeId by rememberSaveable { mutableStateOf("") }
    var directOnWatch by rememberSaveable { mutableStateOf(false) }
    var enterOnWatch by rememberSaveable { mutableStateOf(false) }
    var autoSwitch by rememberSaveable { mutableStateOf(AutoSensorSwitch.isEnabled()) }
    var refreshingNodes by remember { mutableStateOf(false) }
    var syncingNow by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf(WatchInterop.getWearSyncStatus()) }
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showInstallSheet by rememberSaveable { mutableStateOf(false) }
    var showResetDefaultsDialog by rememberSaveable { mutableStateOf(false) }
    val claimRevision by WearSensorClaimStatus.revision.collectAsStateWithLifecycle()

    fun applyNodes(latest: List<WatchInterop.WearNodeInfo>) {
        nodes = latest
        if (latest.none { it.id == selectedNodeId }) {
            selectedNodeId = latest.firstOrNull { it.appInstalled }?.id ?: latest.firstOrNull()?.id ?: ""
        }
    }

    suspend fun refreshNodesNow() {
        refreshingNodes = true
        try {
            val latest = withContext(Dispatchers.IO) {
                WatchInterop.refreshWearNodes()
                WatchInterop.getWearNodes()
            }
            applyNodes(latest)
            syncStatus = WatchInterop.getWearSyncStatus()
            autoSwitch = AutoSensorSwitch.isEnabled()
        } finally {
            refreshingNodes = false
        }
    }

    fun refreshNodes() {
        scope.launch { refreshNodesNow() }
    }

    LaunchedEffect(claimRevision) {
        refreshNodesNow()
    }

    LaunchedEffect(selectedNodeId, nodes) {
        val selected = nodes.firstOrNull { it.id == selectedNodeId } ?: return@LaunchedEffect
        directOnWatch = when {
            selected.directRequested -> true
            selected.claimState != null -> selected.claimState != WearSensorClaimState.PHONE_OWNS
            selected.directSensorMode >= 0 -> selected.directSensorMode > 0
            else -> false
        }
        enterOnWatch = when {
            selected.enterRequested -> true
            selected.watchNumsMode >= 0 -> selected.watchNumsMode > 0
            else -> false
        }
    }

    val selected = nodes.firstOrNull { it.id == selectedNodeId }
    val selectedAppInstalled = selected?.appInstalled == true
    val canSetDirect = selectedAppInstalled
    val canChangeAutoSwitch = autoSwitch || (selected != null && canSetDirect)
    val canSetNums = selectedAppInstalled
    val versionStatus = deriveWearVersionStatus(selected)
    val historyStatus = deriveWearHistoryStatus(syncStatus)
    val settingsSyncStatus = deriveWearSettingsSyncStatus(syncStatus)
    val sensorRouteStatus = deriveWearSensorRouteStatus(selected, directOnWatch, autoSwitch)

    fun updateDirectRouting(enabled: Boolean) {
        directOnWatch = enabled
        val node = selected ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                if (enabled) {
                    WatchInterop.applyStandaloneSensorMode(
                        node.id,
                        node.isGalaxy,
                        directOnWatch = true,
                        enterOnWatch = enterOnWatch,
                    )
                } else {
                    WatchInterop.applyWearNodeRouting(
                        node.id,
                        node.isGalaxy,
                        directOnWatch = false,
                        enterOnWatch = enterOnWatch,
                    )
                }
            }
            if (!ok) {
                directOnWatch = !enabled
                Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
            }
            refreshNodesNow()
        }
    }

    fun updateAutoSwitch(enabled: Boolean) {
        autoSwitch = enabled
        val node = selected
        if (node == null) {
            if (!enabled) {
                AutoSensorSwitch.setEnabled(false)
                MessageSender.scope.launch { WearToggleSync.push() }
            }
            return
        }
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                WatchInterop.setAutoSensorSwitch(node.id, enabled)
            }
            if (!ok) {
                Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
            }
            refreshNodesNow()
        }
    }

    fun updateEnterOnWatch(enabled: Boolean) {
        enterOnWatch = enabled
        val node = selected ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                WatchInterop.applyWearNodeRouting(
                    node.id,
                    node.isGalaxy,
                    directOnWatch = directOnWatch,
                    enterOnWatch = enabled,
                )
            }
            if (!ok) {
                enterOnWatch = !enabled
                Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
            }
            refreshNodesNow()
        }
    }

    fun triggerSyncNow() {
        val node = selected ?: return
        if (syncingNow) return
        scope.launch {
            syncingNow = true
            try {
                val ok = withContext(Dispatchers.IO) {
                    val routingOk = WatchInterop.applyStandaloneSensorMode(
                        node.id,
                        node.isGalaxy,
                        directOnWatch,
                        enterOnWatch,
                    )
                    routingOk && WatchInterop.syncWearNow()
                }
                Toast.makeText(
                    context,
                    context.getString(if (ok) R.string.wear_sync_requested else R.string.wentwrong),
                    Toast.LENGTH_SHORT,
                ).show()
                refreshNodesNow()
            } finally {
                syncingNow = false
            }
        }
    }

    fun timeStatus(timeMs: Long): String = if (timeMs <= 0L) {
        context.getString(R.string.never)
    } else {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timeMs))
    }

    AppScaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.wear_os_title),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    IconButtonTooltip(stringResource(R.string.refresh)) {
                        IconButton(
                            onClick = { refreshNodes() },
                            enabled = !refreshingNodes,
                            shapes = IconButtonDefaults.shapes(),
                        ) {
                            Icon(Symbols.RefreshFilled, contentDescription = stringResource(R.string.refresh))
                        }
                    }
                    Box {
                        IconButtonTooltip(stringResource(R.string.wear_more_options)) {
                            IconButton(
                                onClick = { showOverflowMenu = true },
                                shapes = IconButtonDefaults.shapes(),
                            ) {
                                Icon(
                                    Symbols.MoreHorizFilled,
                                    contentDescription = stringResource(R.string.wear_more_options),
                                )
                            }
                        }
                        DropdownMenuPopup(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.watch_restart_app)) },
                                    leadingIcon = {
                                        Icon(Symbols.RestartAltFilled, contentDescription = null)
                                    },
                                    enabled = selectedAppInstalled,
                                    onClick = {
                                        showOverflowMenu = false
                                        val node = selected ?: return@DropdownMenuItem
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                WatchInterop.startWearApp(node.id, node.isGalaxy)
                                            }
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    if (ok) R.string.wear_restart_command_sent else R.string.wentwrong,
                                                ),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.watch_send_defaults)) },
                                    leadingIcon = {
                                        Icon(Symbols.SettingsFilled, contentDescription = null)
                                    },
                                    enabled = selectedAppInstalled,
                                    onClick = {
                                        showOverflowMenu = false
                                        showResetDefaultsDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.wear_install_watch_app)) },
                                    leadingIcon = {
                                        Icon(Symbols.SystemUpdateFilled, contentDescription = null)
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        showInstallSheet = true
                                    },
                                )
                            }
                        }
                    }
                },
                below = {
                    if (refreshingNodes || syncingNow) {
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                },
            )
        },
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.forRow(R.string.wear_auto_sensor_switch),
                SettingsSearchAnchors.forRow(R.string.wear_direct_sensor_on_watch),
                SettingsSearchAnchors.forRow(R.string.watch_enter_amounts),
            ),
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (nodes.size > 1) {
                item("wear_watch_switcher") {
                    SectionLabel(stringResource(R.string.wear_watches_section), topPadding = 0.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        nodes.forEachIndexed { index, node ->
                            val isSelected = node.id == selectedNodeId
                            val position = when (index) {
                                0 -> CardPosition.TOP
                                nodes.lastIndex -> CardPosition.BOTTOM
                                else -> CardPosition.MIDDLE
                            }
                            SettingsItem(
                                title = node.displayName,
                                subtitle = stringResource(
                                    if (node.appInstalled) R.string.wear_status_connected else R.string.wear_watch_app_missing,
                                ),
                                icon = if (node.isGalaxy) Symbols.WatchFilled else Symbols.DevicesFilled,
                                iconTint = when {
                                    !node.appInstalled -> MaterialTheme.colorScheme.error
                                    isSelected -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                position = position,
                                onClick = { selectedNodeId = node.id },
                                trailingContent = {
                                    if (isSelected) {
                                        Icon(
                                            Symbols.CheckCircleFilled,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }

            item("wear_hero_card") {
                if (selected == null) {
                    WearEmptyWatchCard(
                        refreshing = refreshingNodes,
                        onRefresh = { refreshNodes() },
                        onInstallGuide = { showInstallSheet = true },
                    )
                } else {
                    WearWatchStatusCard(
                        node = selected,
                        syncStatus = syncStatus,
                        versionStatus = versionStatus,
                        historyStatus = historyStatus,
                        settingsSyncStatus = settingsSyncStatus,
                        sensorRouteStatus = sensorRouteStatus,
                        detailsExpanded = detailsExpanded,
                        onDetailsExpandedChange = { detailsExpanded = it },
                        syncing = syncingNow,
                        onSyncNow = { triggerSyncNow() },
                        onInstallWatchApp = { showInstallSheet = true },
                        formatTimestamp = ::timeStatus,
                    )
                }
            }

            item("wear_companion_group") {
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val updatesSubtitle = when (versionStatus) {
                        WearVersionStatus.APP_MISSING -> stringResource(R.string.wear_updates_install_desc)
                        WearVersionStatus.PROTOCOL_MISMATCH -> stringResource(R.string.wear_updates_protocol_mismatch)
                        WearVersionStatus.MATCHING -> stringResource(
                            R.string.wear_updates_matching,
                            BuildConfig.VERSION_NAME,
                        )
                        WearVersionStatus.MISMATCH -> stringResource(
                            R.string.wear_updates_mismatch,
                            BuildConfig.VERSION_NAME,
                            selected?.appVersion ?: stringResource(R.string.wear_version_unknown),
                        )
                        WearVersionStatus.UNKNOWN -> stringResource(
                            R.string.wear_updates_unknown,
                            BuildConfig.VERSION_NAME,
                        )
                    }
                    val updatesTint = when (versionStatus) {
                        WearVersionStatus.APP_MISSING, WearVersionStatus.PROTOCOL_MISMATCH -> MaterialTheme.colorScheme.error
                        WearVersionStatus.MISMATCH -> StatusPalette.warning()
                        else -> MaterialTheme.colorScheme.primary
                    }
                    SettingsItem(
                        title = stringResource(R.string.wear_updates_title),
                        subtitle = updatesSubtitle,
                        icon = Symbols.SystemUpdateFilled,
                        iconTint = updatesTint,
                        position = CardPosition.TOP,
                        onClick = { showInstallSheet = true },
                    )
                    SettingsItem(
                        title = stringResource(R.string.wear_alarms_title),
                        subtitle = stringResource(
                            if (settingsSyncStatus == WearSettingsSyncStatus.SYNCHRONIZED) {
                                R.string.wear_alarms_synced_desc
                            } else {
                                R.string.wear_alarms_desc
                            },
                        ),
                        icon = Symbols.NotificationsActiveFilled,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        position = CardPosition.BOTTOM,
                        onClick = { navController.navigate("settings/alerts") },
                    )
                }
            }

            item("wear_sensor_connection") {
                SectionLabel(stringResource(R.string.wear_sensor_connection_section))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val handoffPhase = when (sensorRouteStatus) {
                        WearSensorRouteStatus.DIRECT_ON_WATCH -> stringResource(R.string.wear_claim_state_connected)
                        WearSensorRouteStatus.SWITCHING_TO_WATCH -> stringResource(R.string.wear_claim_state_requesting)
                        WearSensorRouteStatus.VIA_PHONE_AUTO, WearSensorRouteStatus.VIA_PHONE ->
                            stringResource(R.string.wear_claim_state_phone_owns)
                    }
                    SettingsSwitchItem(
                        title = stringResource(R.string.wear_auto_sensor_switch),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_auto_sensor_switch),
                        subtitle = stringResource(
                            if (autoSwitch) {
                                R.string.wear_auto_sensor_switch_on_desc
                            } else {
                                R.string.wear_auto_sensor_switch_off_desc
                            },
                        ),
                        checked = autoSwitch,
                        enabled = canChangeAutoSwitch,
                        icon = Symbols.SwapHorizFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.TOP,
                        onCheckedChange = { updateAutoSwitch(it) },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.wear_direct_sensor_on_watch),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_direct_sensor_on_watch),
                        subtitle = stringResource(
                            R.string.wear_direct_sensor_subtitle_with_phase,
                            stringResource(
                                if (directOnWatch) {
                                    R.string.wear_direct_sensor_watch_desc
                                } else {
                                    R.string.wear_direct_sensor_phone_desc
                                },
                            ),
                            handoffPhase,
                        ),
                        checked = directOnWatch,
                        enabled = selected != null && canSetDirect,
                        icon = if (directOnWatch) Symbols.WatchFilled else Symbols.PhoneAndroidFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.MIDDLE,
                        onCheckedChange = { updateDirectRouting(it) },
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.watch_enter_amounts),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.watch_enter_amounts),
                        subtitle = stringResource(
                            if (enterOnWatch) {
                                R.string.watch_enter_amounts_on
                            } else {
                                R.string.watch_enter_amounts_off
                            },
                        ),
                        checked = enterOnWatch,
                        enabled = selected != null && canSetNums,
                        icon = Symbols.EditFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.BOTTOM,
                        onCheckedChange = { updateEnterOnWatch(it) },
                    )
                }
            }

            item("wear_setup_another") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TextButton(
                        onClick = { showInstallSheet = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.TextButtonContentPadding,
                    ) {
                        Icon(Symbols.AddFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(
                                if (nodes.isEmpty()) R.string.wear_setup_watch else R.string.wear_setup_another_watch,
                            ),
                        )
                    }
                }
            }
        }
    }

    if (showInstallSheet) {
        WearInstallAndUpdatesSheet(
            node = selected,
            versionStatus = versionStatus,
            onDownloadWatchApk = {
                val url = wearReleasesPageUrl(AppUpdateSettings.updateSource(context))
                runCatching { uriHandler.openUri(url) }.onFailure {
                    Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
                }
            },
            onOpenAppUpdates = {
                showInstallSheet = false
                navController.navigate("settings/app-updates")
            },
            onDismiss = { showInstallSheet = false },
        )
    }

    if (showResetDefaultsDialog) {
        AlertDialog(
            onDismissRequest = { showResetDefaultsDialog = false },
            title = { Text(stringResource(R.string.watch_send_defaults)) },
            text = { Text(stringResource(R.string.wear_reset_defaults_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDefaultsDialog = false
                        val node = selected ?: return@TextButton
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                WatchInterop.applyWearDefaults(node.id, node.isGalaxy)
                            }
                            Toast.makeText(
                                context,
                                context.getString(
                                    if (ok) R.string.wear_defaults_sent else R.string.wentwrong,
                                ),
                                Toast.LENGTH_SHORT,
                            ).show()
                            refreshNodesNow()
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(stringResource(R.string.watch_send_defaults))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showResetDefaultsDialog = false },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun WearEmptyWatchCard(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onInstallGuide: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = DeviceCardDefaults.Shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(
                    icon = Symbols.WatchFilled,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.watch_none_found),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.wear_empty_watch_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            AdaptiveButtonRow(modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    onClick = onRefresh,
                    enabled = !refreshing,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.RefreshFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.refresh))
                }
                OutlinedButton(
                    onClick = onInstallGuide,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.SystemUpdateFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.wear_install_watch_app))
                }
            }
        }
    }
}

@Composable
private fun WearWatchStatusCard(
    node: WatchInterop.WearNodeInfo,
    syncStatus: WatchInterop.WearSyncStatus,
    versionStatus: WearVersionStatus,
    historyStatus: WearHistoryStatus,
    settingsSyncStatus: WearSettingsSyncStatus,
    sensorRouteStatus: WearSensorRouteStatus,
    detailsExpanded: Boolean,
    onDetailsExpandedChange: (Boolean) -> Unit,
    syncing: Boolean,
    onSyncNow: () -> Unit,
    onInstallWatchApp: () -> Unit,
    formatTimestamp: (Long) -> String,
) {
    val successColor = StatusPalette.success()
    val warningColor = StatusPalette.warning()
    val errorColor = MaterialTheme.colorScheme.error

    val statusTint = when {
        !node.appInstalled || !node.protocolMatches -> errorColor
        versionStatus == WearVersionStatus.MISMATCH -> warningColor
        else -> successColor
    }
    val statusIcon = when {
        !node.appInstalled || !node.protocolMatches || versionStatus == WearVersionStatus.MISMATCH -> Symbols.WarningFilled
        else -> Symbols.CheckCircleFilled
    }
    val statusText = when {
        !node.appInstalled -> stringResource(R.string.wear_watch_app_missing)
        !node.protocolMatches -> stringResource(R.string.wear_status_protocol_mismatch)
        else -> stringResource(R.string.wear_status_connected)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = DeviceCardDefaults.Shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(
                    icon = if (node.isGalaxy) Symbols.WatchFilled else Symbols.DevicesFilled,
                    tint = if (node.appInstalled) MaterialTheme.colorScheme.primary else errorColor,
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = node.displayName,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = statusTint,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = statusTint,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val versionLine = node.appVersion?.let {
                        stringResource(R.string.wear_app_version_caption, it)
                    }
                    if (versionLine != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = versionLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (!node.appInstalled) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.wear_watch_app_missing_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onInstallWatchApp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.SystemUpdateFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.wear_install_watch_app))
                }
            } else {
                Spacer(Modifier.height(12.dp))
                val lastGlucoseLabel = if (syncStatus.lastGlucoseSyncMs > 0L) {
                    rememberSensorReadingAgeText(syncStatus.lastGlucoseSyncMs)
                } else {
                    stringResource(R.string.wear_not_synced_yet)
                }
                val historyDetail = when (historyStatus) {
                    WearHistoryStatus.UP_TO_DATE -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_history),
                        value = stringResource(R.string.wear_fact_up_to_date),
                        valueColor = successColor,
                    )
                    WearHistoryStatus.LIVE_ONLY -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_history),
                        value = stringResource(R.string.wear_fact_live_only),
                    )
                    WearHistoryStatus.NOT_SYNCED -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_history),
                        value = stringResource(R.string.wear_not_synced_yet),
                        valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val settingsDetail = when (settingsSyncStatus) {
                    WearSettingsSyncStatus.SYNCHRONIZED -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_settings_alarms),
                        value = stringResource(R.string.wear_fact_synchronized),
                        valueColor = successColor,
                    )
                    WearSettingsSyncStatus.PENDING -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_settings_alarms),
                        value = stringResource(R.string.wear_fact_waiting_sync),
                        valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val sensorRouteDetail = when (sensorRouteStatus) {
                    WearSensorRouteStatus.DIRECT_ON_WATCH -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_sensor_connection),
                        value = stringResource(R.string.wear_route_direct_watch),
                        valueColor = successColor,
                    )
                    WearSensorRouteStatus.SWITCHING_TO_WATCH -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_sensor_connection),
                        value = stringResource(R.string.wear_route_switching_watch),
                        valueColor = warningColor,
                    )
                    WearSensorRouteStatus.VIA_PHONE_AUTO -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_sensor_connection),
                        value = stringResource(R.string.wear_route_via_phone_auto),
                    )
                    WearSensorRouteStatus.VIA_PHONE -> DeviceDetail(
                        label = stringResource(R.string.wear_fact_sensor_connection),
                        value = stringResource(R.string.wear_route_via_phone),
                    )
                }

                val glance = listOf(
                    DeviceDetail(
                        label = stringResource(R.string.wear_fact_last_glucose),
                        value = lastGlucoseLabel,
                        valueColor = if (syncStatus.lastGlucoseSyncMs > 0L) null else MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    historyDetail,
                    settingsDetail,
                    sensorRouteDetail,
                )

                val historyServedValue = if (syncStatus.lastServedMs > 0L && syncStatus.lastChunkCount > 0L) {
                    stringResource(
                        R.string.wear_detail_history_chunks,
                        formatTimestamp(syncStatus.lastServedMs),
                        syncStatus.lastChunkCount,
                    )
                } else {
                    formatTimestamp(syncStatus.lastServedMs)
                }
                val technicalDetails = listOf(
                    DeviceDetail(
                        label = stringResource(R.string.wear_detail_node_id),
                        value = node.id,
                    ),
                    DeviceDetail(
                        label = stringResource(R.string.wear_detail_watch_version),
                        value = node.appVersion ?: stringResource(R.string.wear_version_unknown),
                    ),
                    DeviceDetail(
                        label = stringResource(R.string.wear_detail_history_served),
                        value = historyServedValue,
                    ),
                    DeviceDetail(
                        label = stringResource(R.string.wear_detail_network_info),
                        value = formatTimestamp(syncStatus.lastNetInfoExchangeMs),
                    ),
                )

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { onDetailsExpandedChange(!detailsExpanded) }
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                    ) {
                        DeviceDetailTable(glance)
                        AnimatedVisibility(visible = detailsExpanded) {
                            Column(modifier = Modifier.padding(top = 8.dp)) {
                                DeviceDetailTable(technicalDetails)
                            }
                        }
                        val turn by animateFloatAsState(
                            targetValue = if (detailsExpanded) 180f else 0f,
                            label = "wear_facts_chevron",
                        )
                        Icon(
                            imageVector = Symbols.ExpandMoreFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .padding(top = 4.dp)
                                .size(20.dp)
                                .graphicsLayer { rotationZ = turn },
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
                FilledTonalButton(
                    onClick = onSyncNow,
                    enabled = !syncing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.SyncFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.watch_sync_now))
                }
            }
        }
    }
}

@Composable
private fun WearInstallAndUpdatesSheet(
    node: WatchInterop.WearNodeInfo?,
    versionStatus: WearVersionStatus,
    onDownloadWatchApk: () -> Unit,
    onOpenAppUpdates: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val needsInstallOrUpdate = versionStatus == WearVersionStatus.APP_MISSING ||
        versionStatus == WearVersionStatus.MISMATCH ||
        versionStatus == WearVersionStatus.PROTOCOL_MISMATCH
    val successColor = StatusPalette.success()
    val warningColor = StatusPalette.warning()

    StableModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.wear_updates_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.wear_install_sheet_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(16.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    val watchVersionLabel = when {
                        node == null -> stringResource(R.string.wear_no_watch_connected_short)
                        !node.appInstalled -> stringResource(R.string.wear_watch_app_missing)
                        node.appVersion != null -> node.appVersion
                        else -> stringResource(R.string.wear_version_unknown)
                    }
                    val watchVersionColor = when (versionStatus) {
                        WearVersionStatus.MATCHING -> successColor
                        WearVersionStatus.MISMATCH -> warningColor
                        WearVersionStatus.APP_MISSING, WearVersionStatus.PROTOCOL_MISMATCH -> MaterialTheme.colorScheme.error
                        WearVersionStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    DeviceDetailTable(
                        listOf(
                            DeviceDetail(
                                label = stringResource(R.string.wear_sheet_phone_version),
                                value = BuildConfig.VERSION_NAME,
                            ),
                            DeviceDetail(
                                label = stringResource(R.string.wear_sheet_watch_version),
                                value = watchVersionLabel,
                                valueColor = watchVersionColor,
                            ),
                        ),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.wear_install_steps_heading),
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.wear_install_steps_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(24.dp))
            if (needsInstallOrUpdate) {
                Button(
                    onClick = onDownloadWatchApk,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.OpenInNewFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.wear_download_watch_apk))
                }
            } else {
                FilledTonalButton(
                    onClick = onDownloadWatchApk,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.OpenInNewFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.wear_download_watch_apk))
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onOpenAppUpdates,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.ContentPadding,
            ) {
                Text(stringResource(R.string.app_updates_title))
            }
        }
    }
}
