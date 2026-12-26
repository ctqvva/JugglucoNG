@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.AutoSensorSwitch
import tk.glucodata.BuildConfig
import tk.glucodata.MessageSender
import tk.glucodata.R
import tk.glucodata.WatchInterop
import tk.glucodata.WatchInterop.WearNodeInfo
import tk.glucodata.WearProtocol
import tk.glucodata.WearDirectSet
import tk.glucodata.WearSensorClaimState
import tk.glucodata.WearSensorClaimStatus
import tk.glucodata.WearToggleSync
import tk.glucodata.ui.components.*
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.update.UpdateArtifacts
import tk.glucodata.watchinstall.WatchAdbPairingStore

// The switches express intent. Only a fresh claim can confirm a handoff.
internal val WearNodeInfo.directChecked: Boolean
    get() = if (globalDirectStatus != WearDirectSet.STATUS_LEGACY) globalDirectStatus != WearDirectSet.STATUS_OFF
        else directRequested || when (claimState) {
            null -> directSensorMode > 0
            else -> claimState != WearSensorClaimState.PHONE_OWNS
        }

private val WearNodeInfo.enterChecked get() = enterRequested || watchNumsMode > 0

internal val WearNodeInfo.sensorStatus: Int
    get() = when {
        // The current global intent overrides stale legacy/native reports.
        globalDirectStatus == WearDirectSet.STATUS_OFF -> R.string.unknown
        // A temporary proven local fallback keeps the Direct request enabled.
        globalDirectStatus != WearDirectSet.STATUS_LEGACY && directFallbackOnPhone -> R.string.wear_route_via_phone
        globalDirectStatus == WearDirectSet.STATUS_WATCH -> R.string.wear_claim_state_connected
        globalDirectStatus == WearDirectSet.STATUS_PENDING -> R.string.wear_claim_state_requesting
        // A newly accepted phone reading supersedes a stale legacy claim.
        directRequested && directFallbackOnPhone -> R.string.wear_route_via_phone
        claimState == WearSensorClaimState.CONNECTED -> R.string.wear_claim_state_connected
        claimState == WearSensorClaimState.REQUESTING || directPending -> R.string.wear_claim_state_requesting
        claimState == WearSensorClaimState.PHONE_OWNS -> R.string.wear_route_via_phone
        else -> R.string.unknown
    }

@Composable
fun WearOsConfigScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initialPreview = remember {
        if (WatchInterop.isWearOsEnabled()) WatchInterop.recentWearNodes()?.takeIf { it.isNotEmpty() } else null
    }
    var nodes by remember { mutableStateOf(initialPreview) }
    var selectedId by rememberSaveable {
        mutableStateOf((initialPreview?.firstOrNull { it.appReachable } ?: initialPreview?.firstOrNull())?.id)
    }
    var automatic by remember { mutableStateOf(AutoSensorSwitch.isEnabled()) }
    var busy by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(initialPreview != null) }
    var refresh by remember { mutableIntStateOf(0) }
    val revision by WearSensorClaimStatus.revision.collectAsStateWithLifecycle()
    val reports by WearProtocol.peerReports.collectAsStateWithLifecycle()
    val available = remember { WatchInterop.isGooglePlayServicesAvailable() }
    var enabled by remember { mutableStateOf(available && WatchInterop.isWearOsEnabled()) }

    // A missing capability may require a read-only app probe. Never start
    // sync or a sensor handoff as a side effect of viewing this screen.
    LaunchedEffect(lifecycle, enabled, revision, reports, refresh, busy, selectedId) {
        if (busy) return@LaunchedEffect
        if (!enabled) {
            refreshing = false
            nodes = emptyList()
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val latest = withContext(Dispatchers.IO) { WatchInterop.getWearNodes(selectedId) }
                nodes = latest
                if (latest.none { it.id == selectedId }) {
                    selectedId = (latest.firstOrNull { it.appReachable } ?: latest.firstOrNull())?.id
                }
                automatic = AutoSensorSwitch.isEnabled()
                refreshing = false
                // Keep discovery responsive when the watch is absent or its
                // app is unreachable, without repeatedly forcing a transport sync.
                // The normal slower cadence resumes as soon as it is reachable.
                delay(if (latest.any { it.id == selectedId && it.appReachable }) 15_000 else 3_000)
            }
        }
    }

    val node = nodes?.firstOrNull { it.id == selectedId }
    fun runAction(notify: Boolean = false, action: () -> Boolean) {
        if (busy || refreshing) return
        busy = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { action() }
                if (!ok || notify) {
                    Toast.makeText(context, if (ok) R.string.wear_request_queued else R.string.wentwrong, Toast.LENGTH_SHORT).show()
                }
            } finally {
                refresh++
                refreshing = true
                busy = false
            }
        }
    }

    WearOsContent(
        nodes = nodes, selected = node, peer = reports[selectedId], automatic = automatic,
        enabled = enabled, busy = busy || refreshing,
        onBack = { navController.popBackStack() },
        onEnable = if (available) {
            {
                if (WatchInterop.setWearOsEnabled(true)) enabled = true
                else Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show()
            }
        } else null,
        onRefresh = {
            runAction {
                WatchInterop.refreshWearNodes()
                true
            }
        },
        onSelect = { selectedId = it },
        onAlerts = { navController.navigate("settings/alerts") },
        onSync = { if (node != null) runAction(notify = true) { WatchInterop.syncWearNow(node.id) } },
        onRestart = { if (node != null) runAction(notify = true) { WatchInterop.startWearApp(node.id, node.isGalaxy) } },
        onReset = { if (node != null) runAction(notify = true) { WatchInterop.applyWearDefaults(node.id, node.isGalaxy) } },
        onAutomatic = { checked ->
            if (!checked && node?.appReachable != true) {
                // Off must survive Back even when no watch is reachable.
                AutoSensorSwitch.setEnabled(false)
                automatic = false
                MessageSender.scope.launch { WearToggleSync.push() }
            } else if (node != null) {
                runAction { WatchInterop.setAutoSensorSwitch(node.id, checked) }
            }
        },
        onDirect = { checked ->
            if (node != null) runAction {
                WatchInterop.applyStandaloneSensorMode(node.id, node.isGalaxy, checked, node.enterChecked)
            }
        },
        onEnter = { checked ->
            if (node != null) runAction {
                WatchInterop.applyWearNodeRouting(node.id, node.isGalaxy, node.directChecked, checked)
            }
        },
    )
}

@Composable
internal fun WearOsContent(
    nodes: List<WearNodeInfo>?,
    selected: WearNodeInfo?,
    peer: WearProtocol.Peer?,
    automatic: Boolean,
    enabled: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    onAlerts: () -> Unit,
    onSync: () -> Unit,
    onRestart: () -> Unit,
    onReset: () -> Unit,
    onAutomatic: (Boolean) -> Unit,
    onDirect: (Boolean) -> Unit,
    onEnter: (Boolean) -> Unit,
    applicationId: String = BuildConfig.APPLICATION_ID,
    onEnable: (() -> Unit)? = null,
) {
    val connected = enabled && selected?.appReachable == true
    val canChange = connected && !busy
    val mismatch = connected && peer != null && peer.protocol != WearProtocol.VERSION
    var reset by remember(selected?.id, connected) { mutableStateOf(false) }
    var page by rememberSaveable {
        mutableStateOf(
            if (SettingsSearchReveal.isPending(SettingsSearchAnchors.forRow(R.string.wear_auto_sensor_switch)))
                WatchPage.Advanced else WatchPage.Overview
        )
    }
    var buildPreview by remember(selected?.id) { mutableStateOf<WatchBuildPreview?>(null) }
    fun back() {
        if (page == WatchPage.Overview) onBack() else page = WatchPage.Overview
    }
    BackHandler(enabled = page != WatchPage.Overview) { back() }
    AppScaffold(
        topBar = {
            AppTopBar(
                title = stringResource(when (page) {
                    WatchPage.Overview -> R.string.wear_os_title
                    WatchPage.Setup -> if (connected) R.string.wear_updates_title else R.string.wear_setup_watch
                    WatchPage.Advanced -> R.string.advanced_title
                }),
                onNavigateBack = ::back,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            key(page) {
                Column(
                    modifier = Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                        .padding(start = 16.dp, end = 16.dp, top = if (page == WatchPage.Setup) 24.dp else 16.dp, bottom = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(if (page == WatchPage.Setup) 24.dp else 16.dp),
                ) {
                    when (page) {
                        WatchPage.Overview -> {
                            WatchIdentity(nodes, selected, enabled, mismatch, onSelect)
                            if (connected) {
                                val direct = selected.directChecked
                                val directColor by animateColorAsState(
                                    if (direct) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                                    animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                                    label = "directWatchSensorContainer",
                                )
                                SettingsSwitchItem(
                                    title = stringResource(R.string.wear_direct_sensor_on_watch),
                                    subtitle = selected.sensorStatus.takeUnless { it == R.string.unknown }?.let { stringResource(it) },
                                    checked = direct,
                                    onCheckedChange = onDirect,
                                    enabled = canChange,
                                    icon = Symbols.SensorsFilled,
                                    iconTint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.switchState(direct),
                                    searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_direct_sensor_on_watch),
                                    containerColor = directColor,
                                )
                                SettingsItem(
                                    title = stringResource(R.string.wear_updates_title),
                                    subtitle = if (mismatch) stringResource(R.string.wear_updates_protocol_mismatch)
                                        else peer?.release ?: stringResource(R.string.wear_check_watch_build),
                                    searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_updates_title),
                                    icon = Symbols.SystemUpdateFilled,
                                    iconTint = MaterialTheme.colorScheme.primary,
                                    onClick = { page = WatchPage.Setup },
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    SettingsItem(
                                        title = stringResource(R.string.wear_alarms_title),
                                        icon = Symbols.NotificationsFilled,
                                        iconTint = MaterialTheme.colorScheme.secondary,
                                        position = CardPosition.TOP,
                                        onClick = onAlerts,
                                    )
                                    val enter = selected.enterChecked
                                    SettingsSwitchItem(
                                        title = stringResource(R.string.watch_enter_amounts),
                                        checked = enter,
                                        enabled = canChange,
                                        onCheckedChange = onEnter,
                                        icon = Symbols.EditFilled,
                                        iconTint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.switchState(enter),
                                        searchAnchor = SettingsSearchAnchors.forRow(R.string.watch_enter_amounts),
                                        position = CardPosition.BOTTOM,
                                    )
                                }
                                SettingsItem(
                                    title = stringResource(R.string.advanced_title),
                                    icon = Symbols.TuneFilled,
                                    iconTint = MaterialTheme.colorScheme.primary,
                                    onClick = { page = WatchPage.Advanced },
                                )
                            } else if (nodes != null && enabled) {
                                Button(
                                    onClick = { page = WatchPage.Setup },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .settingsSearchAnchor(SettingsSearchAnchors.forRow(R.string.wear_updates_title)),
                                    shapes = ButtonDefaults.shapes(),
                                    contentPadding = ButtonDefaults.ContentPadding,
                                ) {
                                    Icon(Symbols.WatchFilled, null, Modifier.size(ButtonDefaults.IconSize))
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(stringResource(R.string.wear_setup_watch))
                                }
                            }
                            if (!enabled && onEnable != null) {
                                Button(onClick = onEnable, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text(stringResource(R.string.watch_wearos_enable_desc))
                                }
                            }
                            if (!connected && automatic) {
                                AutomaticSwitch(automatic, !busy, onAutomatic)
                            }
                        }
                        WatchPage.Setup -> WatchSetup(
                                connected, selected?.id, peer?.release?.takeIf { connected },
                                applicationId, { buildPreview = null; onRefresh() },
                                singleDetectedNode = nodes?.singleOrNull()?.id == selected?.id && selected != null,
                                buildPreview = buildPreview,
                                onBuildChecked = { buildPreview = it },
                            ) { back() }
                        WatchPage.Advanced -> {
                            AutomaticSwitch(automatic, canChange || (automatic && !busy), onAutomatic)
                            val receipts = if (connected) rememberWatchDeliveryDetails(selected.id, busy) else emptyList()
                            DeviceCard(
                                title = selected?.displayName ?: stringResource(if (nodes == null) R.string.scanning_devices else R.string.watch_none_found),
                                active = connected,
                                status = stringResource(if (connected) R.string.wear_last_received else R.string.wear_no_watch_connected_short),
                                glance = receipts + listOfNotNull(selected?.let {
                                    DeviceDetail(stringResource(R.string.wear_detail_node_id), it.id)
                                }),
                                actions = listOf(
                                    DeviceAction(stringResource(R.string.refresh), Symbols.RefreshFilled, onRefresh, enabled = enabled && !busy),
                                    DeviceAction(stringResource(R.string.watch_sync_now), Symbols.SyncFilled, onSync, enabled = canChange),
                                ),
                                extra = {
                                    if (selected != null) {
                                        Spacer(Modifier.height(8.dp))
                                        AdaptiveButtonRow(Modifier.fillMaxWidth()) {
                                            OutlinedButton(
                                                onClick = onRestart, enabled = canChange, shapes = ButtonDefaults.shapes(),
                                                contentPadding = ButtonDefaults.ContentPadding,
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) {
                                                Icon(Symbols.RestartAltFilled, null, Modifier.size(ButtonDefaults.IconSize))
                                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                                Text(stringResource(R.string.watch_restart_app))
                                            }
                                            OutlinedButton(
                                                onClick = { reset = true }, enabled = canChange, shapes = ButtonDefaults.shapes(),
                                                contentPadding = ButtonDefaults.ContentPadding,
                                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) {
                                                Icon(Symbols.SettingsBackupRestoreFilled, null, Modifier.size(ButtonDefaults.IconSize))
                                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                                Text(stringResource(R.string.watch_send_defaults))
                                            }
                                        }
                                    }
                                },
                            )
                            DeviceCard(
                                title = stringResource(R.string.wear_phone_activity),
                                active = enabled,
                                glance = rememberPhoneActivityDetails(),
                                actions = emptyList(),
                            )
                        }
                    }
                }
            }
            if (busy || nodes == null) {
                LinearWavyProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth())
            }
        }
    }
    if (reset && selected != null) {
        AlertDialog(
            onDismissRequest = { reset = false },
            title = { Text(selected.displayName) },
            text = { Text(stringResource(R.string.wear_reset_defaults_confirm)) },
            confirmButton = {
                TextButton(onClick = { reset = false; onReset() }, enabled = canChange, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.resetname), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { reset = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private fun Modifier.switchState(checked: Boolean) = semantics {
    role = Role.Switch
    toggleableState = ToggleableState(checked)
}

@Composable
private fun AutomaticSwitch(
    automatic: Boolean,
    enabled: Boolean,
    onAutomatic: (Boolean) -> Unit,
    position: CardPosition = CardPosition.SINGLE,
) {
    SettingsSwitchItem(
        title = stringResource(R.string.wear_auto_sensor_switch),
        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_auto_sensor_switch),
        checked = automatic,
        enabled = enabled,
        onCheckedChange = onAutomatic,
        icon = Symbols.SwapHorizFilled,
        iconTint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.switchState(automatic),
        position = position,
    )
}

private enum class WatchPage { Overview, Setup, Advanced }

@Composable
private fun WatchIdentity(
    nodes: List<WearNodeInfo>?,
    selected: WearNodeInfo?,
    enabled: Boolean,
    mismatch: Boolean,
    onSelect: (String) -> Unit,
) {
    val connected = enabled && selected?.appReachable == true
    var choosing by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WatchIllustration(connected, progress = if (enabled && !connected) 0 else null)
        val name = selected?.displayName ?: stringResource(when {
            !enabled -> R.string.watch_wearos_config_disabled
            nodes == null -> R.string.scanning_devices
            else -> R.string.watch_none_found
        })
        if (nodes != null && nodes.size > 1) {
            Box {
                TextButton(onClick = { choosing = true }, shapes = ButtonDefaults.shapes()) {
                    Text(name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f, fill = false))
                    Icon(Symbols.ExpandMoreFilled, stringResource(R.string.wear_watches_section))
                }
                DropdownMenuPopup(expanded = choosing, onDismissRequest = { choosing = false }) {
                    DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                        nodes.forEach { node ->
                            DropdownMenuItem(
                                text = { Text(node.displayName) },
                                leadingIcon = {
                                    Icon(if (selected?.id == node.id) Symbols.CheckCircleFilled else Symbols.WatchFilled, null)
                                },
                                onClick = { choosing = false; onSelect(node.id) },
                            )
                        }
                    }
                }
            }
        } else {
            Text(name, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        }
        if (enabled && nodes != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val color = when {
                    mismatch -> MaterialTheme.colorScheme.error
                    connected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                if (connected) Icon(
                    if (mismatch) Symbols.InfoFilled else Symbols.CheckCircleFilled,
                    null, Modifier.size(20.dp), tint = color,
                )
                Text(
                    stringResource(when {
                        mismatch -> R.string.wear_status_protocol_mismatch
                        connected -> R.string.status_connected
                        selected != null -> R.string.wear_no_watch_connected_short
                        else -> R.string.wear_open_on_watch
                    }),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = color,
                )
            }
        }
    }
}

private enum class WatchRing { Hidden, Indeterminate, Determinate }
private sealed interface WatchFace {
    data class Glyph(val symbol: ImageVector) : WatchFace
    data object Percentage : WatchFace
}

/** Show the state of the companion link without simulating a glucose reading. */
@Composable
internal fun WatchIllustration(connected: Boolean, symbol: ImageVector? = null, progress: Int? = null) {
    val colors = MaterialTheme.colorScheme
    val accent by animateColorAsState(
        if (connected) colors.primary else colors.onSurfaceVariant,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "watchConnectionColor",
    )
    Box(Modifier.size(112.dp, 136.dp).testTag("watch-illustration"), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val scale = size.width / 112f
            fun band(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color) {
                drawRoundRect(color, Offset(x * scale, y * scale), Size(w * scale, h * scale), CornerRadius(r * scale))
            }
            band(28f, 0f, 56f, 136f, 12f, colors.secondaryContainer)
            band(32f, 0f, 48f, 136f, 8f, colors.secondary.copy(alpha = 0.18f))
            band(100f, 44f, 8f, 16f, 4f, colors.outline)
            band(100f, 76f, 8f, 16f, 4f, colors.outline)
            drawCircle(colors.outline, 50f * scale)
            drawCircle(colors.onSurfaceVariant, 48f * scale)
            drawCircle(colors.surfaceContainerHigh, 44f * scale)
            repeat(12) { mark ->
                rotate(mark * 30f) {
                    val major = mark % 3 == 0
                    drawLine(
                        if (major) accent else colors.outlineVariant,
                        Offset(center.x, center.y - 38f * scale),
                        Offset(center.x, center.y - (if (major) 34f else 36f) * scale),
                        strokeWidth = 2f * scale, cap = StrokeCap.Round,
                    )
                }
            }
        }
        val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        val determinate = progress != null && progress > 0
        val lastProgress = remember { mutableIntStateOf(progress?.coerceIn(0, 100) ?: 0) }
        if (determinate) SideEffect { lastProgress.intValue = progress!!.coerceIn(0, 100) }
        val percent = if (determinate) progress!!.coerceIn(0, 100) else lastProgress.intValue
        val animatedProgress by animateFloatAsState(
            percent / 100f,
            animationSpec = effects,
            label = "wearInstallProgress",
        )
        // The illustration stays fixed. Transition only the face and ring,
        // never the entire screen, and never restart a fade on every percentage.
        Crossfade(
            targetState = when {
                progress == null -> WatchRing.Hidden
                determinate -> WatchRing.Determinate
                else -> WatchRing.Indeterminate
            },
            modifier = Modifier.size(92.dp),
            animationSpec = effects,
            label = "watchProgressRing",
        ) { mode ->
            when (mode) {
                WatchRing.Hidden -> Spacer(Modifier.fillMaxSize())
                WatchRing.Indeterminate -> CircularProgressIndicator(modifier = Modifier.fillMaxSize())
                WatchRing.Determinate -> CircularProgressIndicator(
                    progress = { animatedProgress }, modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Crossfade(
            targetState = if (determinate) WatchFace.Percentage else WatchFace.Glyph(
                symbol ?: if (connected) Symbols.LinkFilled else Symbols.BluetoothSearchingFilled
            ),
            modifier = Modifier.size(64.dp),
            animationSpec = effects,
            label = "watchFace",
        ) { face ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                when (face) {
                    WatchFace.Percentage -> Text(
                        stringResource(R.string.percentage_format, percent),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    is WatchFace.Glyph -> Icon(face.symbol, null, Modifier.size(40.dp), tint = accent)
                }
            }
        }
    }
}

// Named releases and nightlies use different prefixes. Both end with
// the same Wear variant suffix. Debug packages require a local build.
internal fun watchApkSuffix(applicationId: String): String? {
    val tokens = UpdateArtifacts.expectedTokens(applicationId) ?: return null
    if ("dub2" in tokens) return null // No public Wear DUB2 asset.
    return if ("dub" in tokens) "-wear-dub.apk" else "-wear.apk"
}

internal fun pairingTargetAfterDiscovery(pinned: String?, candidate: String?, singleDetectedNode: Boolean): String? =
    pinned ?: candidate?.takeIf { singleDetectedNode }

@Composable
private fun WatchSetup(
    connected: Boolean, nodeId: String?, watchVersion: String?, applicationId: String,
    onRefresh: () -> Unit, singleDetectedNode: Boolean,
    buildPreview: WatchBuildPreview?, onBuildChecked: (WatchBuildPreview) -> Unit,
    onDone: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val suffix = watchApkSuffix(applicationId)
    var manual by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }
    var reusePairing by remember { mutableStateOf(false) }
    var pairingRevision by remember { mutableIntStateOf(0) }
    val openedForInstalledWatch = remember { connected }
    val scope = rememberCoroutineScope()
    val canPair = android.os.Build.VERSION.SDK_INT >= 31
    val currentStore = remember(nodeId, context) {
        nodeId?.takeIf { canPair }?.let { WatchAdbPairingStore(context.applicationContext, it) }
    }
    // Hold the selected watch fixed for an explicit install, even if its app
    // becomes temporarily unreachable while it is being replaced.
    var pairingTarget by remember { mutableStateOf(nodeId) }
    // First-time setup can start before Play Services discovers the watch.
    // Accept a single newly identified node, never switch an already latched
    // pairing target, and never guess between several candidate watches.
    LaunchedEffect(nodeId, singleDetectedNode, openedForInstalledWatch) {
        if (!openedForInstalledWatch) {
            pairingTarget = pairingTargetAfterDiscovery(pairingTarget, nodeId, singleDetectedNode)
        }
    }
    val selectedStore = remember(pairingTarget, context) {
        pairingTarget?.takeIf { canPair }?.let { WatchAdbPairingStore(context.applicationContext, it) }
    }
    var forgetStore by remember { mutableStateOf<WatchAdbPairingStore?>(null) }
    val pairingSaved by produceState<Boolean?>(null, currentStore, pairingRevision) {
        value = withContext(Dispatchers.IO) { currentStore?.load() != null }
    }
    fun beginInstall(reuse: Boolean) {
        pairingTarget = nodeId
        reusePairing = reuse
        installing = true
    }
    if (openedForInstalledWatch && nodeId != null && !installing) {
        InstalledWatchUpdates(nodeId, watchVersion, preview = buildPreview, onChecked = onBuildChecked,
            pairingReady = !canPair || pairingSaved != null,
            onInstall = { beginInstall(pairingSaved == true) }) { installOffered, checking ->
            if (canPair && pairingSaved != null && (pairingSaved == true || !installOffered)) Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                HorizontalDivider()
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.wear_adb_manage), style = MaterialTheme.typography.titleLarge)
                    if (pairingSaved == false) Text(
                        stringResource(R.string.wear_adb_management_description),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = { beginInstall(false) }, shapes = ButtonDefaults.shapes(),
                    enabled = !checking,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.LinkFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(if (pairingSaved == true) R.string.wear_adb_pair_again_action else R.string.wear_adb_pair_action))
                }
                if (pairingSaved == true) OutlinedButton(
                    onClick = { forgetStore = currentStore },
                    enabled = !checking,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.LinkOffFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.wear_adb_forget))
                }
            }
        }
        forgetStore?.let { target ->
            ForgetWatchPairingDialog(
                onDismiss = { forgetStore = null },
                onConfirm = {
                    forgetStore = null
                    scope.launch {
                        val done = withContext(Dispatchers.IO) { runCatching { target.forget() }.isSuccess }
                        if (!done) Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show()
                        pairingRevision++
                    }
                },
            )
        }
        return
    }
    val bundled = BuildConfig.BUNDLED_WATCH && applicationId == BuildConfig.APPLICATION_ID
    if (!manual && (bundled || suffix != null) && android.os.Build.VERSION.SDK_INT >= 31) {
        WatchInstaller(
            watchVersion, bundled, pairingStore = selectedStore, useRemembered = reusePairing,
            onRefresh = onRefresh, onDone = onDone, onManual = { manual = true },
        )
        return
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        if (watchVersion != null) {
            DeviceDetailTable(listOf(
                DeviceDetail(stringResource(R.string.wear_sheet_phone_version), BuildConfig.BASE_VERSION_NAME),
                DeviceDetail(stringResource(R.string.wear_sheet_watch_version), watchVersion),
            ))
        }
        SetupStep(
            Symbols.DownloadFilled,
            stringResource(when {
                suffix != null -> R.string.app_updates_action_download
                applicationId.endsWith(".debug") -> R.string.wear_debug_apk
                else -> R.string.wear_matching_build
            }),
            if (suffix == null) null else "${BuildConfig.BASE_VERSION_NAME}  ·  *$suffix",
        ) {
            if (suffix != null) {
                FilledTonalButton(
                    onClick = {
                        try {
                            uriHandler.openUri("https://github.com/${BuildConfig.UPDATE_REPO}/releases")
                        } catch (_: IllegalArgumentException) {
                            Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show()
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(Symbols.OpenInNewFilled, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.wear_releases))
                }
            }
        }
        SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_wireless_debug), stringResource(R.string.wear_developer_options))
        SetupStep(Symbols.SystemUpdateFilled, stringResource(R.string.wear_install_on_watch), stringResource(R.string.wear_use_installer))
        SetupStep(Symbols.WatchFilled, stringResource(R.string.wear_open_on_watch))
    }
}

@Composable
internal fun SetupStep(icon: ImageVector, title: String, hint: String? = null, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(IconTileDefaults.Gap), verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon = icon, tint = MaterialTheme.colorScheme.primary)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            action()
        }
    }
}

@Composable
private fun rememberPhoneActivityDetails(): List<DeviceDetail> {
    // Serve counters include partial transfers and live tails across all watches.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember { mutableStateOf(WatchInterop.getWearSyncStatus()) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                status = WatchInterop.getWearSyncStatus()
                delay(2_000)
            }
        }
    }
    val formatter = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val unknown = stringResource(R.string.unknown)
    fun time(ms: Long) = if (ms > 0) formatter.format(Date(ms)) else unknown
    val attempt = time(status.lastServedMs)
    return listOf(
        DeviceDetail(
            stringResource(R.string.wear_history_attempt),
            if (status.lastChunkCount > 0) stringResource(R.string.wear_detail_history_chunks, attempt, status.lastChunkCount) else attempt,
        ),
        DeviceDetail(stringResource(R.string.wear_detail_network_info), time(status.lastNetInfoExchangeMs)),
    )
}
