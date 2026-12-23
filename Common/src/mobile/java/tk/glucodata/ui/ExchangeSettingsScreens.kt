@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package tk.glucodata.ui

import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import androidx.compose.foundation.lazy.rememberLazyListState
import tk.glucodata.ui.components.AdaptiveButtonRow
import tk.glucodata.ui.components.IconButtonTooltip
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ButtonDefaults
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.DateFormat
import java.util.Collections
import java.util.Date
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.webserver.WebServerCertificate
import tk.glucodata.Applic
import tk.glucodata.AutoSensorSwitch
import tk.glucodata.WearToggleSync
import tk.glucodata.WearPrefsSync
import tk.glucodata.MessageSender
import tk.glucodata.settings.KEY_AUTO_SWITCH_TAKEOVER_MINUTES
import tk.glucodata.settings.KEY_OWNERSHIP_FRESH_MINUTES
import tk.glucodata.settings.SettingsRegistry
import tk.glucodata.GoogleServices
import tk.glucodata.Natives
import tk.glucodata.NotificationForwardingSettings
import tk.glucodata.Notify
import tk.glucodata.PeriodicGlucoseUpdates
import tk.glucodata.R
import tk.glucodata.SuperGattCallback
import tk.glucodata.WatchInterop
import tk.glucodata.WearSensorClaimState
import tk.glucodata.WearSensorClaimStatus
import tk.glucodata.watchdrip
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsControlsCard
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSlider
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.StyledSwitch
import tk.glucodata.ui.components.cardShape
import androidx.compose.foundation.text.KeyboardActions
import tk.glucodata.ui.symbols.Symbols

@Composable
fun WatchSettingsScreen(navController: NavController) {
    val context = LocalContext.current

    var watchdripEnabled by rememberSaveable { mutableStateOf(Natives.getwatchdrip()) }
    var gadgetBridgeEnabled by rememberSaveable { mutableStateOf(Natives.getgadgetbridge()) }
    var wearOsEnabled by rememberSaveable { mutableStateOf(WatchInterop.isWearOsEnabled()) }
    var kerfstokEnabled by rememberSaveable { mutableStateOf(Natives.getusegarmin()) }
    var forwardingMode by rememberSaveable { mutableIntStateOf(NotificationForwardingSettings.mode(context)) }
    var showForwardingModeDialog by rememberSaveable { mutableStateOf(false) }
    var showForwardingIntervalDialog by rememberSaveable { mutableStateOf(false) }
    val applyForwardingMode: (Int) -> Unit = { mode ->
        if (mode != forwardingMode) {
            forwardingMode = mode
            NotificationForwardingSettings.setMode(context, mode)
            // Periodic modes send the current reading right away.
            PeriodicGlucoseUpdates.onSettingChanged(mode > 0)
            Notify.showoldglucose()
        }
    }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    val gmsAvailable = remember { GoogleServices.isPlayServicesAvailable(Applic.app) }
    val wearConfigEnabled = wearOsEnabled && gmsAvailable
    val garminStatusEnabled = kerfstokEnabled

    AppScaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.watches),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    IconButtonTooltip(stringResource(R.string.helpname)) {
                        IconButton(onClick = { showHelp = true }, shapes = IconButtonDefaults.shapes()) {
                            Icon(Symbols.InfoFilled, contentDescription = stringResource(R.string.helpname))
                        }
                    }
                },
            )
        }
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.forRow(R.string.watch_forwarding_title),
                SettingsSearchAnchors.forRow(R.string.watch_forwarding_interval_title),
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item("watch_transport_section") {
                SectionLabel(stringResource(R.string.watch_transport_section), topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsSwitchItem(
                        // ui-guardrails: allow text_property_literal - a product name, the same in every language
                        title = "Watchdrip",
                        checked = watchdripEnabled,
                        icon = Symbols.WatchFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.TOP,
                        onCheckedChange = {
                            watchdripEnabled = it
                            Natives.setwatchdrip(it)
                            tk.glucodata.WearToggleSync.push()
                            watchdrip.set(it)
                        }
                    )
                    SettingsSwitchItem(
                        // ui-guardrails: allow text_property_literal - a product name, the same in every language
                        title = "GadgetBridge",
                        checked = gadgetBridgeEnabled,
                        icon = Symbols.HubFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.BOTTOM,
                        onCheckedChange = {
                            gadgetBridgeEnabled = it
                            Natives.setgadgetbridge(it)
                            SuperGattCallback.doGadgetbridge = it
                            // The watch mirrors these switches; tell it now
                            // rather than leave it a cycle behind.
                            tk.glucodata.WearToggleSync.push()
                        }
                    )
                }
            }

            item("watch_wearos_section") {
                SectionLabel("WearOS", topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsSwitchItem(
                        // ui-guardrails: allow text_property_literal - a product name, the same in every language
                        title = "WearOS",
                        subtitle = if (gmsAvailable) stringResource(R.string.watch_wearos_enable_desc) else stringResource(R.string.watch_gms_unavailable),
                        checked = wearOsEnabled,
                        icon = Symbols.WatchFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.TOP,
                        onCheckedChange = { enabled ->
                            if (!gmsAvailable && enabled) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.watch_gms_unavailable_device),
                                    Toast.LENGTH_LONG
                                ).show()
                                return@SettingsSwitchItem
                            }
                            if (WatchInterop.setWearOsEnabled(enabled)) {
                                wearOsEnabled = WatchInterop.isWearOsEnabled()
                            } else {
                                Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                    SettingsItem(
                        title = stringResource(R.string.config),
                        subtitle = if (wearConfigEnabled) {
                            stringResource(R.string.watch_wearos_config_desc)
                        } else {
                            stringResource(R.string.watch_wearos_config_disabled)
                        },
                        icon = Symbols.SettingsFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.BOTTOM,
                        modifier = Modifier.alpha(if (wearConfigEnabled) 1f else 0.55f),
                        onClick = if (wearConfigEnabled) {
                            { navController.navigate("settings/watch/wearos-config") }
                        } else {
                            null
                        }
                    )
                }
            }

            item("watch_garmin_section") {
                SectionLabel("Garmin", topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsSwitchItem(
                        // ui-guardrails: allow text_property_literal - a product name, the same in every language
                        title = "Garmin Connect IQ",
                        subtitle = stringResource(R.string.watch_kerfstok_bridge),
                        checked = kerfstokEnabled,
                        icon = Symbols.CheckCircleFilled,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        position = CardPosition.TOP,
                        onCheckedChange = { enabled ->
                            if (WatchInterop.setKerfstokEnabled(context, enabled)) {
                                kerfstokEnabled = enabled
                            } else {
                                Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                    SettingsItem(
                        title = stringResource(R.string.status),
                        subtitle = if (garminStatusEnabled) {
                            stringResource(R.string.watch_garmin_status_desc)
                        } else {
                            stringResource(R.string.watch_garmin_enable_hint)
                        },
                        icon = Symbols.LinkFilled,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        position = CardPosition.BOTTOM,
                        modifier = Modifier.alpha(if (garminStatusEnabled) 1f else 0.55f),
                        onClick = if (garminStatusEnabled) {
                            { navController.navigate("settings/watch/garmin-status") }
                        } else {
                            null
                        }
                    )
                }
            }

            // What watch and band companion apps get to read from the phone notification.
            item("watch_forwarding_section") {
                SectionLabel(stringResource(R.string.watch_forwarding_section), topPadding = 0.dp)
                val forwardingChoice = NotificationForwardingSettings.choice(forwardingMode)
                val intervalChosen = forwardingChoice == NotificationForwardingSettings.MODE_INTERVAL
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsItem(
                        title = stringResource(R.string.watch_forwarding_title),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.watch_forwarding_title),
                        subtitle = watchForwardingChoiceLabel(forwardingChoice),
                        icon = Symbols.SendFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = if (intervalChosen) CardPosition.TOP else CardPosition.SINGLE,
                        animatePosition = true,
                        onClick = { showForwardingModeDialog = true }
                    )
                    if (intervalChosen) {
                        SettingsItem(
                            title = stringResource(R.string.watch_forwarding_interval_title),
                            searchAnchor = SettingsSearchAnchors.forRow(R.string.watch_forwarding_interval_title),
                            subtitle = pluralStringResource(R.plurals.watch_forwarding_minutes, forwardingMode, forwardingMode),
                            icon = Symbols.TimerFilled,
                            iconTint = MaterialTheme.colorScheme.tertiary,
                            position = CardPosition.BOTTOM,
                            animatePosition = true,
                            onClick = { showForwardingIntervalDialog = true }
                        )
                    }
                }
            }
        }
    }
    if (showForwardingModeDialog) {
        val choice = NotificationForwardingSettings.choice(forwardingMode)
        WatchForwardingPickerDialog(
            title = stringResource(R.string.watch_forwarding_title),
            options = NotificationForwardingSettings.MODE_CHOICES.map { watchForwardingChoiceLabel(it) to it },
            selected = choice,
            onSelect = {
                showForwardingModeDialog = false
                applyForwardingMode(NotificationForwardingSettings.modeForChoice(context, it))
            },
            onDismiss = { showForwardingModeDialog = false }
        )
    }
    if (showForwardingIntervalDialog) {
        WatchForwardingPickerDialog(
            title = stringResource(R.string.watch_forwarding_interval_title),
            options = NotificationForwardingSettings.INTERVAL_CHOICES.map {
                pluralStringResource(R.plurals.watch_forwarding_minutes, it, it) to it
            },
            selected = forwardingMode,
            onSelect = {
                showForwardingIntervalDialog = false
                applyForwardingMode(it)
            },
            onDismiss = { showForwardingIntervalDialog = false }
        )
    }
    if (showHelp) {
        InAppHelpDialog(
            title = stringResource(R.string.watches),
            lines = listOf(
                stringResource(R.string.watch_help_wearos),
                stringResource(R.string.watch_help_config),
                stringResource(R.string.watch_help_garmin),
                stringResource(R.string.watch_help_forwarding)
            ),
            onDismiss = { showHelp = false }
        )
    }
}

@Composable
private fun watchForwardingChoiceLabel(choice: Int): String = stringResource(
    when (choice) {
        NotificationForwardingSettings.MODE_STANDARD_TEXT -> R.string.watch_forwarding_standard
        NotificationForwardingSettings.MODE_EVERY_READING -> R.string.watch_forwarding_every_reading
        NotificationForwardingSettings.MODE_INTERVAL -> R.string.watch_forwarding_interval
        else -> R.string.watch_forwarding_alarms_only
    }
)

@Composable
private fun WatchForwardingPickerDialog(
    title: String,
    options: List<Pair<String, Int>>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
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
                        RadioButton(selected = selected == value, onClick = null)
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
fun WearOsConfigScreen(navController: NavController) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    var nodes by remember { mutableStateOf<List<WatchInterop.WearNodeInfo>>(emptyList()) }
    var selectedNodeId by rememberSaveable { mutableStateOf("") }
    var directOnWatch by rememberSaveable { mutableStateOf(false) }
    var enterOnWatch by rememberSaveable { mutableStateOf(false) }
    // Phone-owned and not part of a node's routing, so it is read straight from
    // the setting rather than seeded from what a watch has confirmed.
    var autoSwitch by rememberSaveable { mutableStateOf(AutoSensorSwitch.isEnabled()) }
    var ownershipFreshMinutes by rememberSaveable {
        mutableStateOf(SettingsRegistry.OWNERSHIP_FRESH_MINUTES.readIntClamped(context))
    }
    var autoSwitchTakeoverMinutes by rememberSaveable {
        mutableStateOf(SettingsRegistry.AUTO_SWITCH_TAKEOVER_MINUTES.readIntClamped(context))
    }
    var refreshingNodes by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf(WatchInterop.getWearSyncStatus()) }
    val claimRevision by WearSensorClaimStatus.revision.collectAsStateWithLifecycle()

    fun applyNodes(latest: List<WatchInterop.WearNodeInfo>) {
        nodes = latest
        if (latest.none { it.id == selectedNodeId }) {
            selectedNodeId = latest.firstOrNull()?.id ?: ""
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
            // The watch can flip this too, and a saved copy outlives the screen.
            autoSwitch = AutoSensorSwitch.isEnabled()
        } finally {
            refreshingNodes = false
        }
    }

    fun refreshNodes() {
        scope.launch {
            refreshNodesNow()
        }
    }

    LaunchedEffect(claimRevision) {
        refreshNodesNow()
    }

    // Seed the switches from what the user asked for, not from what the watch
    // has confirmed. Direct routing is a two-phase handoff — the watch only
    // claims the sensor after a connected driver accepts a reading — so binding
    // to the confirmed state made every toggle spring straight back to off.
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
    // Having the app on the watch is the only real precondition. Requiring a
    // known native host first was circular: applying the routing is what creates
    // that host, so both switches sat greyed out forever on a fresh pairing.
    val canSetDirect = selectedAppInstalled
    // Off is always reachable, so a watch that is gone cannot pin it on.
    val canChangeAutoSwitch = autoSwitch || (selected != null && canSetDirect)
    val canSetNums = selectedAppInstalled
    // Both directions apply immediately. Turning direct mode on used to change
    // nothing until "Sync now" was pressed, and the state was overwritten by the
    // next refresh before the user got there.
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
            // Turning it off is a phone setting and needs no selected watch.
            // Broadcast it anyway: discovery may simply not have finished, and
            // a reachable watch must not stay armed until its next sync.
            // Turning it on does need one, to send the sensor's setup to.
            if (!enabled) {
                // Stored now, not from a coroutine: this screen's scope dies on
                // back, and a cancelled launch would leave it switched on. The
                // broadcast goes on the app-wide scope for the same reason.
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
                // The setting itself is applied on the phone either way; only
                // the push to the watch can fail, and it retries at the next
                // handshake. Say so rather than springing the switch back.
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
    fun timeStatus(timeMs: Long): String = if (timeMs <= 0L) {
        context.getString(R.string.never)
    } else {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timeMs))
    }

    // Written on drag end, not per tick: every write would ship the whole
    // mirrored payload to the watches, and a minute of dragging would queue
    // them all.
    fun persistOwnershipFreshMinutes() {
        val prefs = SettingsRegistry.OWNERSHIP_FRESH_MINUTES.prefs(context) ?: return
        if (prefs.getInt(KEY_OWNERSHIP_FRESH_MINUTES, -1) == ownershipFreshMinutes) return
        prefs.edit()
            .putInt(KEY_OWNERSHIP_FRESH_MINUTES, ownershipFreshMinutes)
            .apply()
        MessageSender.scope.launch { WearPrefsSync.push() }
    }

    fun persistAutoSwitchTakeoverMinutes() {
        val prefs = SettingsRegistry.AUTO_SWITCH_TAKEOVER_MINUTES.prefs(context) ?: return
        if (prefs.getInt(KEY_AUTO_SWITCH_TAKEOVER_MINUTES, -1) == autoSwitchTakeoverMinutes) return
        prefs.edit()
            .putInt(KEY_AUTO_SWITCH_TAKEOVER_MINUTES, autoSwitchTakeoverMinutes)
            .apply()
        MessageSender.scope.launch { WearPrefsSync.push() }
    }

    AppScaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.wearos_config_title),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    IconButtonTooltip(stringResource(R.string.refresh)) {
                        IconButton(onClick = { refreshNodes() }, enabled = !refreshingNodes, shapes = IconButtonDefaults.shapes()) {
                            Icon(Symbols.RefreshFilled, contentDescription = stringResource(R.string.refresh))
                        }
                    }
                },
            )
        }
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.forRow(R.string.wear_auto_sensor_switch),
                SettingsSearchAnchors.forRow(R.string.wear_direct_sensor_on_watch),
                SettingsSearchAnchors.forRow(R.string.watch_enter_amounts),
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item("wear_nodes") {
                SectionLabel(stringResource(R.string.watch_status_section), topPadding = 0.dp)
                if (nodes.isEmpty()) {
                    SettingsItem(
                        title = stringResource(R.string.watch_none_found),
                        subtitle = stringResource(R.string.watch_none_found_hint),
                        icon = Symbols.BluetoothSearchingFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        nodes.forEachIndexed { index, node ->
                            val position = when {
                                nodes.size == 1 -> CardPosition.SINGLE
                                index == 0 -> CardPosition.TOP
                                index == nodes.lastIndex -> CardPosition.BOTTOM
                                else -> CardPosition.MIDDLE
                            }
                            val isSelected = node.id == selectedNodeId
                            val appStatus = if (node.appInstalled) {
                                stringResource(R.string.watchappinstalled)
                            } else {
                                stringResource(R.string.wear_watch_app_missing)
                            }
                            val liveStatus = if (isSelected) {
                                val chunks = syncStatus.lastChunkCount
                                val claimStatus = when (node.claimState) {
                                    WearSensorClaimState.PHONE_OWNS -> stringResource(R.string.wear_claim_state_phone_owns)
                                    WearSensorClaimState.REQUESTING -> stringResource(R.string.wear_claim_state_requesting)
                                    WearSensorClaimState.CONNECTED -> stringResource(R.string.wear_claim_state_connected)
                                    null -> null
                                }
                                "\nHistory served: ${timeStatus(syncStatus.lastServedMs)}${if (chunks > 0) " ($chunks chunks)" else ""}" +
                                    "\nNetwork info: ${timeStatus(syncStatus.lastNetInfoExchangeMs)}" +
                                    (claimStatus?.let { "\n$it" } ?: "")
                            } else ""
                            val appSubtitle = if (node.appInstalled) {
                                "$appStatus • ${node.id}$liveStatus"
                            } else {
                                "$appStatus • ${node.id}\n${stringResource(R.string.wear_watch_app_missing_hint)}"
                            }
                            SettingsItem(
                                title = node.displayName,
                                subtitle = appSubtitle,
                                icon = if (node.isGalaxy) Symbols.WatchFilled else Symbols.DevicesFilled,
                                iconTint = when {
                                    !node.appInstalled -> MaterialTheme.colorScheme.error
                                    isSelected -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.tertiary
                                },
                                position = position,
                                onClick = { selectedNodeId = node.id },
                                trailingContent = {
                                    if (isSelected) {
                                        Icon(
                                            Symbols.CheckCircleFilled,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            )
                        }
                    }
                }
            }

            item("wear_routing") {
                SectionLabel(stringResource(R.string.watch_routing_section), topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // Say which phase the handoff is in, so a switch that is on
                    // while the phone still owns Bluetooth reads as "waiting",
                    // not as "broken".
                    val handoffPhase = when {
                        selected?.claimState == WearSensorClaimState.CONNECTED ->
                            stringResource(R.string.wear_claim_state_connected)
                        directOnWatch && selected?.directPending == true ->
                            stringResource(R.string.wear_claim_state_requesting)
                        else -> stringResource(R.string.wear_claim_state_phone_owns)
                    }
                    SettingsItem(
                        title = stringResource(R.string.wear_auto_sensor_switch),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_auto_sensor_switch),
                        subtitle = if (autoSwitch) {
                            stringResource(R.string.wear_auto_sensor_switch_on_desc)
                        } else {
                            stringResource(R.string.wear_auto_sensor_switch_off_desc)
                        },
                        icon = Symbols.SwapHorizFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.TOP,
                        onClick = if (canChangeAutoSwitch) {
                            { updateAutoSwitch(!autoSwitch) }
                        } else {
                            null
                        },
                        trailingContent = {
                            StyledSwitch(
                                checked = autoSwitch,
                                onCheckedChange = if (canChangeAutoSwitch) {
                                    { updateAutoSwitch(it) }
                                } else {
                                    null
                                },
                                enabled = canChangeAutoSwitch
                            )
                        }
                    )
                    SettingsItem(
                        title = stringResource(R.string.wear_direct_sensor_on_watch),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_direct_sensor_on_watch),
                        subtitle = (if (directOnWatch) {
                            stringResource(R.string.wear_direct_sensor_watch_desc)
                        } else {
                            stringResource(R.string.wear_direct_sensor_phone_desc)
                        }) + "\n" + handoffPhase,
                        icon = if (directOnWatch) Symbols.WatchFilled else Symbols.PhoneAndroidFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.MIDDLE,
                        onClick = if (selected != null && canSetDirect) {
                            { updateDirectRouting(!directOnWatch) }
                        } else {
                            null
                        },
                        trailingContent = {
                            StyledSwitch(
                                checked = directOnWatch,
                                onCheckedChange = if (selected != null && canSetDirect) {
                                    { updateDirectRouting(it) }
                                } else {
                                    null
                                },
                                enabled = selected != null && canSetDirect
                            )
                        }
                    )
                    SettingsItem(
                        title = stringResource(R.string.watch_enter_amounts),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.watch_enter_amounts),
                        subtitle = if (enterOnWatch) {
                            stringResource(R.string.watch_enter_amounts_on)
                        } else {
                            stringResource(R.string.watch_enter_amounts_off)
                        },
                        icon = Symbols.EditFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.BOTTOM,
                        onClick = if (selected != null && canSetNums) {
                            { updateEnterOnWatch(!enterOnWatch) }
                        } else {
                            null
                        },
                        trailingContent = {
                            StyledSwitch(
                                checked = enterOnWatch,
                                onCheckedChange = if (selected != null && canSetNums) {
                                    { updateEnterOnWatch(it) }
                                } else {
                                    null
                                },
                                enabled = selected != null && canSetNums
                            )
                        }
                    )
                }
            }

            item("wear_ownership_fresh") {
                SectionLabel(stringResource(R.string.wear_ownership_fresh_section), topPadding = 0.dp)
                SettingsControlsCard {
                    SettingsSlider(
                        title = stringResource(R.string.wear_ownership_fresh_minutes),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_ownership_fresh_minutes),
                        valueText = stringResource(R.string.minutes_short_format, ownershipFreshMinutes),
                        value = ownershipFreshMinutes.toFloat(),
                        onValueChange = { ownershipFreshMinutes = it.roundToInt() },
                        onValueChangeFinished = { persistOwnershipFreshMinutes() },
                        range = 1f..30f,
                        steps = 28,
                    )
                    Text(
                        text = stringResource(R.string.wear_ownership_fresh_minutes_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SettingsSlider(
                        title = stringResource(R.string.wear_auto_switch_takeover_minutes),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_auto_switch_takeover_minutes),
                        valueText = stringResource(R.string.minutes_short_format, autoSwitchTakeoverMinutes),
                        value = autoSwitchTakeoverMinutes.toFloat(),
                        onValueChange = { autoSwitchTakeoverMinutes = it.roundToInt() },
                        onValueChangeFinished = { persistAutoSwitchTakeoverMinutes() },
                        range = 1f..30f,
                        steps = 28,
                    )
                    Text(
                        text = stringResource(R.string.wear_auto_switch_takeover_minutes_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item("wear_actions") {
                SectionLabel(stringResource(R.string.actions_section), topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            if (selected == null) {
                                Toast.makeText(context, context.getString(R.string.watch_none_selected), Toast.LENGTH_SHORT).show()
                            } else {
                                scope.launch {
                                    val routingOk = withContext(Dispatchers.IO) {
                                        WatchInterop.applyStandaloneSensorMode(selected.id, selected.isGalaxy, directOnWatch, enterOnWatch)
                                    }
                                    val ok = routingOk && WatchInterop.syncWearNow()
                                    Toast.makeText(
                                        context,
                                        if (ok) context.getString(R.string.saved) else context.getString(R.string.wentwrong),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    refreshNodes()
                                }
                            }
                        },
                        enabled = selectedAppInstalled,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                    ) {
                        Icon(Symbols.SyncFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.watch_sync_now))
                    }
                    OutlinedButton(
                        onClick = {
                            if (selected == null) {
                                Toast.makeText(context, context.getString(R.string.watch_none_selected), Toast.LENGTH_SHORT).show()
                            } else {
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        WatchInterop.startWearApp(selected.id, selected.isGalaxy)
                                    }
                                    Toast.makeText(
                                        context,
                                        if (ok) "Restart command sent to watch" else context.getString(R.string.wentwrong),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                        enabled = selectedAppInstalled,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                    ) {
                        Icon(Symbols.RefreshFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.watch_restart_app))
                    }
                    OutlinedButton(
                        onClick = {
                            if (selected == null) {
                                Toast.makeText(context, context.getString(R.string.watch_none_selected), Toast.LENGTH_SHORT).show()
                            } else {
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        WatchInterop.applyWearDefaults(selected.id, selected.isGalaxy)
                                    }
                                    Toast.makeText(
                                        context,
                                        if (ok) "Defaults sent" else context.getString(R.string.wentwrong),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                        enabled = selectedAppInstalled,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                    ) {
                        Icon(Symbols.SettingsFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.watch_send_defaults))
                    }
                    TextButton(
                        onClick = { uriHandler.openUri("https://www.juggluco.nl/JugglucoWearOS/intro/index.html") },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.TextButtonContentPadding,
                    ) {
                        Text(stringResource(R.string.helpname))
                    }
                }
            }
        }
    }
}

@Composable
fun GarminStatusScreen(navController: NavController) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var snapshot by remember { mutableStateOf(WatchInterop.getGarminSnapshot()) }
    var kerfstokDark by rememberSaveable { mutableStateOf(WatchInterop.isKerfstokDarkMode()) }

    fun refreshSnapshot() {
        snapshot = WatchInterop.getGarminSnapshot()
        kerfstokDark = WatchInterop.isKerfstokDarkMode()
    }

    AppScaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.garmin_status_title),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    IconButtonTooltip(stringResource(R.string.refresh)) {
                        IconButton(onClick = { refreshSnapshot() }, shapes = IconButtonDefaults.shapes()) {
                            Icon(Symbols.RefreshFilled, contentDescription = stringResource(R.string.refresh))
                        }
                    }
                },
            )
        }
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.forRow(R.string.darkmode),
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item("garmin_status") {
                SectionLabel(stringResource(R.string.garmin_state_section), topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsItem(
                        title = stringResource(R.string.garmin_sdk_ready),
                        subtitle = if (snapshot.sdkReady) stringResource(R.string.answer_yes) else stringResource(R.string.answer_no),
                        icon = Symbols.CheckCircleFilled,
                        iconTint = if (snapshot.sdkReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        position = CardPosition.TOP
                    )
                    SettingsItem(
                        title = stringResource(R.string.garmin_registered),
                        subtitle = if (snapshot.registered) stringResource(R.string.answer_yes) else stringResource(R.string.answer_no),
                        icon = Symbols.LinkFilled,
                        iconTint = if (snapshot.registered) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        position = CardPosition.MIDDLE
                    )
                    SettingsItem(
                        title = stringResource(R.string.garmin_last_send),
                        subtitle = "${formatEpoch(snapshot.sendTimeMs, stringResource(R.string.never))} · ${snapshot.sendStatus}",
                        icon = Symbols.SyncFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.MIDDLE
                    )
                    SettingsItem(
                        title = stringResource(R.string.garmin_last_received),
                        subtitle = formatEpoch(snapshot.receivedTimeMs, stringResource(R.string.never)),
                        icon = Symbols.CheckCircleFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.MIDDLE
                    )
                    SettingsItem(
                        title = stringResource(R.string.garmin_queued_messages),
                        subtitle = if (snapshot.waitingQueue) stringResource(R.string.garmin_queue_waiting) else stringResource(R.string.garmin_queue_empty),
                        icon = Symbols.HubFilled,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        position = CardPosition.BOTTOM
                    )
                }
            }

            item("garmin_actions") {
                SectionLabel(stringResource(R.string.actions_section), topPadding = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val ok = WatchInterop.reinitGarmin()
                            Toast.makeText(
                                context,
                                if (ok) "Reinit requested" else context.getString(R.string.wentwrong),
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshSnapshot()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.RefreshFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.reinit))
                    }
                    OutlinedButton(
                        onClick = {
                            val ok = WatchInterop.syncGarmin()
                            Toast.makeText(
                                context,
                                if (ok) "Sync requested" else context.getString(R.string.wentwrong),
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshSnapshot()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.SyncFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.sync))
                    }
                    OutlinedButton(
                        onClick = {
                            val ok = WatchInterop.sendGarminQueueNext()
                            Toast.makeText(
                                context,
                                if (ok) "Sent next queued message" else context.getString(R.string.wentwrong),
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshSnapshot()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.PlayArrowFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.sendqueue))
                    }
                    SettingsSwitchItem(
                        title = stringResource(R.string.darkmode),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.darkmode),
                        subtitle = stringResource(R.string.kerfstok_watch_ui),
                        checked = kerfstokDark,
                        icon = Symbols.ShieldFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        onCheckedChange = {
                            kerfstokDark = it
                            WatchInterop.setKerfstokDarkMode(it)
                        }
                    )
                    OutlinedButton(
                        onClick = {
                            val ok = WatchInterop.openKerfstokStore(context)
                            if (!ok) {
                                Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.OpenInNewFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.getkerfstok))
                    }
                    OutlinedButton(
                        onClick = { uriHandler.openUri("https://www.juggluco.nl/Jugglucohelp/garminconfig.html") },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.InfoFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.helpname))
                    }
                }
            }
        }
    }
}

/**
 * The accurate type for a PEM file, and the one Android's certificate installer
 * registers for -- so a shared certificate can be opened and trusted directly on
 * the receiving device rather than only saved.
 */
private const val PEM_MIME_TYPE = "application/x-pem-file"

@Composable
fun WebServerSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    var active by rememberSaveable { mutableStateOf(Natives.getusexdripwebserver()) }
    var shareTreatments by rememberSaveable { mutableStateOf(Natives.getsaytreatments()) }
    var localOnly by rememberSaveable { mutableStateOf(Natives.getXdripServerLocal()) }
    var apiSecret by rememberSaveable { mutableStateOf(Natives.getApiSecret() ?: "") }
    var showSecret by rememberSaveable { mutableStateOf(false) }
    var sslEnabled by rememberSaveable { mutableStateOf(Natives.getuseSSL()) }
    var sslExpanded by rememberSaveable { mutableStateOf(sslEnabled) }
    var httpPortText by rememberSaveable { mutableStateOf(Natives.getxdripport().toString()) }
    var sslPortText by rememberSaveable { mutableStateOf(Natives.getsslport().toString()) }
    var intervalText by rememberSaveable { mutableStateOf(Natives.getinterval().toString()) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var certificate by remember { mutableStateOf(WebServerCertificate.installed(context)) }
    var generatingCertificate by remember { mutableStateOf(false) }
    var showCertificateImport by rememberSaveable { mutableStateOf(false) }
    var showCertificateExport by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val privateKeyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val error = WatchInterop.importCertificateFile(context, uri, "privkey.pem")
        if (error != null) {
            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(context, context.getString(R.string.saved), Toast.LENGTH_SHORT).show()
            WebServerCertificate.clearSelfSignedMarker(context)
            certificate = WebServerCertificate.installed(context)
            if (sslEnabled) {
                val sslError = Natives.setuseSSL(true)
                if (sslError != null) Toast.makeText(context, sslError, Toast.LENGTH_LONG).show()
            }
        }
    }
    val fullChainPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val error = WatchInterop.importCertificateFile(context, uri, "fullchain.pem")
        if (error != null) {
            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(context, context.getString(R.string.saved), Toast.LENGTH_SHORT).show()
            WebServerCertificate.clearSelfSignedMarker(context)
            certificate = WebServerCertificate.installed(context)
            if (sslEnabled) {
                val sslError = Natives.setuseSSL(true)
                if (sslError != null) Toast.makeText(context, sslError, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun applyCurrentInputs(showErrors: Boolean): Boolean {
        val key = apiSecret.trim()
        if (key.length >= 80) {
            if (showErrors) {
                Toast.makeText(context, "$key${context.getString(R.string.toolongsecret)}80", Toast.LENGTH_LONG).show()
            }
            return false
        }

        val httpPort = httpPortText.toIntOrNull()
        if (httpPort == null) {
            if (showErrors) {
                Toast.makeText(context, "$httpPortText${context.getString(R.string.invalidport)}", Toast.LENGTH_LONG).show()
            }
            return false
        }
        val port = sslPortText.toIntOrNull()
        if (port == null) {
            if (showErrors) {
                Toast.makeText(context, "$sslPortText${context.getString(R.string.invalidport)}", Toast.LENGTH_LONG).show()
            }
            return false
        }
        val receivePort = Natives.getreceiveport().toIntOrNull()
        if (receivePort != null && (port == receivePort || httpPort == receivePort)) {
            if (showErrors) {
                Toast.makeText(context, context.getString(R.string.nomirrorport), Toast.LENGTH_LONG).show()
            }
            return false
        }
        // The two servers listen at the same time, so they cannot share a port.
        // This used to compare against the literal 17580 because that was the
        // only value the HTTP server could ever have.
        if (port == httpPort) {
            if (showErrors) {
                Toast.makeText(context, context.getString(R.string.nohttpport), Toast.LENGTH_LONG).show()
            }
            return false
        }
        if (port !in 1024..65535 || httpPort !in 1024..65535) {
            if (showErrors) {
                Toast.makeText(context, context.getString(R.string.portrange), Toast.LENGTH_LONG).show()
            }
            return false
        }

        val interval = intervalText.toIntOrNull()
        if (interval == null || interval <= 0) {
            if (showErrors) {
                Toast.makeText(context, context.getString(R.string.invalid_interval), Toast.LENGTH_LONG).show()
            }
            return false
        }

        Natives.setApiSecret(key)
        if (port != Natives.getsslport()) {
            Natives.setsslport(port)
        }
        // Rebinds a running server, so only call it when the value moved.
        if (httpPort != Natives.getxdripport()) {
            Natives.setxdripport(httpPort)
        }
        Natives.setinterval(interval)
        Natives.setXdripServerLocal(localOnly)

        if (sslEnabled) {
            val sslError = Natives.setuseSSL(true)
            if (sslError != null) {
                if (showErrors) {
                    Toast.makeText(context, sslError, Toast.LENGTH_LONG).show()
                }
                return false
            }
        }

        return true
    }

    fun buildBaseUrl(host: String): String {
        val scheme = if (sslEnabled) "https" else "http"
        val port = if (sslEnabled) {
            sslPortText.toIntOrNull() ?: Natives.getsslport()
        } else {
            httpPortText.toIntOrNull() ?: Natives.getxdripport()
        }
        val key = apiSecret.trim()
        val keyPrefix = if (key.isEmpty()) "" else "$key/"
        return "$scheme://$host:$port/$keyPrefix"
    }

    /**
     * Writes a fresh self-signed pair, then hands the server back to whatever
     * state it was in. Key generation is slow enough to be visible, so it runs
     * off the main thread and the switch is held disabled meanwhile.
     */
    fun generateCertificate(thenEnableSsl: Boolean) {
        if (generatingCertificate) return
        generatingCertificate = true
        scope.launch {
            val error = withContext(Dispatchers.IO) { WebServerCertificate.generate(context) }
            certificate = WebServerCertificate.installed(context)
            generatingCertificate = false
            if (error != null) {
                Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                return@launch
            }
            Toast.makeText(context, context.getString(R.string.webserver_cert_created), Toast.LENGTH_SHORT).show()
            // A running server holds the old certificate open; re-enabling is
            // what makes it read the new one.
            if (thenEnableSsl || sslEnabled) {
                val sslError = Natives.setuseSSL(true)
                if (sslError != null) {
                    Toast.makeText(context, sslError, Toast.LENGTH_LONG).show()
                } else {
                    sslEnabled = true
                }
            }
        }
    }

    fun setSslEnabled(enabled: Boolean) {
        // Turning HTTPS on used to fail unless the user had already side-loaded
        // two PEM files. Nothing about wanting encrypted traffic implies owning
        // a certificate, so make one.
        if (enabled && !WebServerCertificate.hasCertificate(context)) {
            sslExpanded = true
            generateCertificate(thenEnableSsl = true)
            return
        }
        val err = Natives.setuseSSL(enabled)
        if (err != null) {
            Toast.makeText(context, err, Toast.LENGTH_LONG).show()
        } else {
            sslEnabled = enabled
            if (enabled) {
                sslExpanded = true
            }
        }
    }

    fun openUrl(url: String) {
        if (!applyCurrentInputs(showErrors = true)) return
        uriHandler.openUri(url)
    }

    /**
     * Hands the PEMs to the share sheet, which is both halves of what people
     * want here: send it to the other device, or save it to Files as a backup.
     */
    fun exportCertificate(includePrivateKey: Boolean) {
        showCertificateExport = false
        val staged = WebServerCertificate.stageForExport(context, includePrivateKey)
        if (staged.isEmpty()) {
            Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_LONG).show()
            return
        }
        val uris = ArrayList<Uri>(
            staged.map {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
            }
        )
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = PEM_MIME_TYPE
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = PEM_MIME_TYPE
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }.apply { addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        runCatching {
            context.startActivity(
                Intent.createChooser(intent, context.getString(R.string.webserver_cert_export))
            )
        }.onFailure {
            Toast.makeText(context, context.getString(R.string.wentwrong), Toast.LENGTH_LONG).show()
        }
    }

    fun shareUrl(url: String) {
        if (!applyCurrentInputs(showErrors = true)) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.sendto)))
    }

    val localBaseUrl = remember(apiSecret, sslEnabled, sslPortText, httpPortText) { buildBaseUrl("127.0.0.1") }
    val lanHost = remember(apiSecret, sslEnabled, sslPortText, httpPortText) { findLocalIpv4Address() }
    val lanBaseUrl = remember(lanHost, apiSecret, sslEnabled, sslPortText, httpPortText) {
        lanHost?.let { buildBaseUrl(it) }
    }
    val primaryUrl = if (localOnly) localBaseUrl else (lanBaseUrl ?: localBaseUrl)
    val rootUrl = primaryUrl
    val currentUrl = remember(primaryUrl) { "${primaryUrl}api/v1/entries/current" }
    val entriesUrl = remember(primaryUrl) { "${primaryUrl}api/v1/entries?count=36" }
    val reportUrl = remember(primaryUrl) { "${primaryUrl}x/report" }
    val childEnabled = active
    val childAlpha = if (childEnabled) 1f else 0.58f

    AppScaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.webserver),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    IconButtonTooltip(stringResource(R.string.helpname)) {
                        IconButton(onClick = { showHelp = true }, shapes = IconButtonDefaults.shapes()) {
                            Icon(Symbols.InfoFilled, contentDescription = stringResource(R.string.helpname))
                        }
                    }
                },
            )
        }
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        RevealSettingsSearchAnchor(
            listState,
            setOf(
                SettingsSearchAnchors.forRow(R.string.webserver_share_treatments),
                SettingsSearchAnchors.forRow(R.string.localonly),
                SettingsSearchAnchors.forRow(R.string.port),
                SettingsSearchAnchors.forRow(R.string.usessl),
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item("web_master") {
                MasterSwitchCard(
                    title = stringResource(R.string.active),
                    subtitle = if (active) stringResource(R.string.webserver_running) else stringResource(R.string.webserver_paused),
                    checked = active,
                    onCheckedChange = {
                        active = it
                        Natives.setusexdripwebserver(it)
                    },
                    icon = Symbols.LanguageFilled
                )
            }

            item("web_treatments") {
                SettingsSwitchItem(
                    title = stringResource(R.string.webserver_share_treatments),
                    searchAnchor = SettingsSearchAnchors.forRow(R.string.webserver_share_treatments),
                    subtitle = stringResource(R.string.webserver_share_treatments_desc),
                    checked = shareTreatments,
                    position = CardPosition.SINGLE,
                    enabled = childEnabled,
                    modifier = Modifier.alpha(childAlpha),
                    onCheckedChange = {
                        Natives.setsaytreatments(it)
                        shareTreatments = it
                    }
                )
            }

            item("web_secret") {
                OutlinedTextField(
                    value = apiSecret,
                    onValueChange = {
                        apiSecret = it
                        if (it.trim().length < 80) {
                            Natives.setApiSecret(it.trim())
                        }
                    },
                    enabled = childEnabled,
                    label = { Text(stringResource(R.string.secret)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(childAlpha),
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { applyCurrentInputs(showErrors = true) }
                    ),
                    trailingIcon = {
                        IconButtonTooltip(if (showSecret) stringResource(R.string.hide_password) else stringResource(R.string.show_password)) {
                            IconButton(enabled = childEnabled, onClick = { showSecret = !showSecret }, shapes = IconButtonDefaults.shapes()) {
                                Icon(
                                    imageVector = if (showSecret) Symbols.VisibilityFilled else Symbols.VisibilityOffFilled,
                                    contentDescription = if (showSecret) stringResource(R.string.hide_password) else stringResource(R.string.show_password)
                                )
                            }
                        }
                    }
                )
            }

            item("web_network_group") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(childAlpha),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    SettingsSwitchItem(
                        title = stringResource(R.string.localonly),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.localonly),
                        subtitle = stringResource(R.string.webserver_local_only_desc),
                        checked = localOnly,
                        icon = Symbols.DevicesFilled,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        position = CardPosition.TOP,
                        enabled = childEnabled,
                        onCheckedChange = {
                            localOnly = it
                            Natives.setXdripServerLocal(it)
                        }
                    )

                    SettingsItem(
                        title = stringResource(R.string.port),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.port),
                        icon = Symbols.SettingsEthernetFilled,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        position = CardPosition.MIDDLE,
                        trailingContent = {
                            OutlinedTextField(
                                value = httpPortText,
                                onValueChange = { httpPortText = it },
                                enabled = childEnabled,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium,
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { applyCurrentInputs(showErrors = true) }
                                ),
                                modifier = Modifier
                                    .width(96.dp)
                                    .heightIn(min = 52.dp)
                            )
                        }
                    )

                    SettingsItem(
                        title = stringResource(R.string.usessl),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.usessl),
                        subtitle = stringResource(R.string.webserver_https_subtitle),
                        icon = Symbols.LockFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.MIDDLE,
                        onClick = if (childEnabled) ({ sslExpanded = !sslExpanded }) else null,
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (sslExpanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.width(8.dp))
                                StyledSwitch(
                                    checked = sslEnabled,
                                    onCheckedChange = if (childEnabled) ({ setSslEnabled(it) }) else null,
                                    enabled = childEnabled
                                )
                            }
                        }
                    )

                    AnimatedVisibility(visible = sslExpanded) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = cardShape(CardPosition.MIDDLE),
                            color = MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val installed = certificate
                                // Loopback-only means no LAN name is in play, so
                                // a certificate that omits this phone's address
                                // is not a problem worth raising.
                                val lanAddress = lanHost?.takeIf { !localOnly }
                                val status = WebServerCertificate.statusOf(
                                    installed = installed,
                                    lanAddress = lanAddress,
                                    nowMillis = System.currentTimeMillis(),
                                )
                                val needsAttention = status == WebServerCertificate.Status.ADDRESS_CHANGED ||
                                    status == WebServerCertificate.Status.EXPIRED

                                Text(
                                    text = when {
                                        generatingCertificate ->
                                            stringResource(R.string.webserver_cert_generating)
                                        needsAttention ->
                                            stringResource(R.string.webserver_cert_needs_update)
                                        else -> stringResource(R.string.webserver_certificate)
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (needsAttention && !generatingCertificate) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )

                                if (!generatingCertificate) {
                                    Text(
                                        text = when {
                                            installed == null -> stringResource(R.string.webserver_cert_none)
                                            status == WebServerCertificate.Status.EXPIRED ->
                                                stringResource(R.string.webserver_cert_expired)
                                            status == WebServerCertificate.Status.ADDRESS_CHANGED ->
                                                stringResource(
                                                    R.string.webserver_cert_address_changed,
                                                    lanAddress.orEmpty()
                                                )
                                            installed.selfSigned ->
                                                stringResource(R.string.webserver_cert_selfsigned)
                                            else -> stringResource(R.string.webserver_cert_custom)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (needsAttention) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }

                                if (installed != null && !generatingCertificate) {
                                    // The names the certificate actually answers
                                    // to. Spelling them out is what gives
                                    // Regenerate a meaning the user can act on:
                                    // remake this for the addresses I have now.
                                    if (installed.hostnames.isNotEmpty()) {
                                        Text(
                                            text = installed.hostnames.joinToString(", "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (status != WebServerCertificate.Status.EXPIRED) {
                                        Text(
                                            text = stringResource(
                                                R.string.webserver_cert_expires,
                                                formatExpiryDate(installed.notAfterMillis)
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val primaryLabel = stringResource(
                                        when (status) {
                                            WebServerCertificate.Status.MISSING ->
                                                R.string.webserver_cert_generate
                                            WebServerCertificate.Status.ADDRESS_CHANGED,
                                            WebServerCertificate.Status.EXPIRED ->
                                                R.string.webserver_cert_update
                                            else -> R.string.webserver_cert_regenerate
                                        }
                                    )
                                    val onPrimary = { generateCertificate(thenEnableSsl = false) }
                                    val primaryEnabled = childEnabled && !generatingCertificate
                                    // Filled only while something is actually
                                    // wrong; the rest of the time reissuing is
                                    // just one of three equal options.
                                    if (needsAttention) {
                                        Button(
                                            onClick = onPrimary,
                                            enabled = primaryEnabled,
                                            modifier = Modifier.weight(1f),
                                            shapes = ButtonDefaults.shapes(),
                                            contentPadding = ButtonDefaults.ContentPadding
                                        ) { Text(primaryLabel) }
                                    } else {
                                        FilledTonalButton(
                                            onClick = onPrimary,
                                            enabled = primaryEnabled,
                                            modifier = Modifier.weight(1f),
                                            shapes = ButtonDefaults.shapes(),
                                            contentPadding = ButtonDefaults.ContentPadding
                                        ) { Text(primaryLabel) }
                                    }
                                    OutlinedButton(
                                        onClick = { showCertificateExport = true },
                                        enabled = primaryEnabled && installed != null,
                                        modifier = Modifier.weight(1f),
                                        shapes = ButtonDefaults.shapes(),
                                        contentPadding = ButtonDefaults.ContentPadding
                                    ) { Text(stringResource(R.string.webserver_cert_export)) }
                                    OutlinedButton(
                                        onClick = { showCertificateImport = true },
                                        enabled = primaryEnabled,
                                        modifier = Modifier.weight(1f),
                                        shapes = ButtonDefaults.shapes(),
                                        contentPadding = ButtonDefaults.ContentPadding
                                    ) { Text(stringResource(R.string.webserver_cert_import)) }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.ssl_port),
                                        style = MaterialTheme.typography.labelLarge,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = sslPortText,
                                        onValueChange = { sslPortText = it },
                                        enabled = childEnabled,
                                        singleLine = true,
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            keyboardType = KeyboardType.Number,
                                            imeAction = ImeAction.Done
                                        ),
                                        keyboardActions = KeyboardActions(
                                            onDone = { applyCurrentInputs(showErrors = true) }
                                        ),
                                        modifier = Modifier
                                            .width(96.dp)
                                            .heightIn(min = 52.dp)
                                    )
                                }
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (childEnabled) 1f else 0.6f),
                        shape = cardShape(CardPosition.BOTTOM),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                modifier = Modifier
                                    .width(40.dp)
                                    .height(40.dp),
                                shape = cardShape(CardPosition.SINGLE),
                                color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Symbols.AccessTimeFilled,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.interval),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = intervalText,
                                onValueChange = { intervalText = it },
                                enabled = childEnabled,
                                modifier = Modifier
                                    .width(82.dp)
                                    .heightIn(min = 52.dp),
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium,
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { applyCurrentInputs(showErrors = true) }
                                )
                            )
                        }
                    }
                }
            }

            item("web_url_card") {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(childAlpha),
                    shape = cardShape(CardPosition.SINGLE),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = rootUrl,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (childEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.clickable(enabled = childEnabled) { openUrl(rootUrl) }
                                )
                                if (!localOnly && lanBaseUrl == null) {
                                    Text(
                                        text = stringResource(R.string.webserver_wifi_unavailable),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else if (!localOnly) {
                                    Text(
                                        text = stringResource(R.string.webserver_loopback, localBaseUrl),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            IconButtonTooltip(stringResource(R.string.sendto)) {
                                IconButton(
                                    enabled = childEnabled,
                                    onClick = { shareUrl(rootUrl) },
                                    shapes = IconButtonDefaults.shapes()
                                ) {
                                    Icon(Symbols.ShareFilled, contentDescription = stringResource(R.string.sendto))
                                }
                            }
                        }

                        AdaptiveButtonRow {
                            OutlinedButton(
                                onClick = { openUrl(currentUrl) },
                                enabled = childEnabled,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = ButtonDefaults.ContentPadding
                            ) { Text(stringResource(R.string.webserver_endpoint_current)) }
                            OutlinedButton(
                                onClick = { openUrl(entriesUrl) },
                                enabled = childEnabled,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = ButtonDefaults.ContentPadding
                            ) { Text(stringResource(R.string.webserver_endpoint_entries)) }
                            OutlinedButton(
                                onClick = { openUrl(reportUrl) },
                                enabled = childEnabled,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = ButtonDefaults.ContentPadding
                            ) { Text(stringResource(R.string.webserver_endpoint_report)) }
                        }
                    }
                }
            }
        }
    }
    if (showCertificateExport) {
        AlertDialog(
            onDismissRequest = { showCertificateExport = false },
            title = { Text(stringResource(R.string.webserver_cert_export)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.webserver_cert_export_hint),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedButton(
                        onClick = { exportCertificate(includePrivateKey = false) },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.ShieldFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.webserver_cert_export_certificate))
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = { exportCertificate(includePrivateKey = true) },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.KeyFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.webserver_cert_export_with_key))
                    }
                    Text(
                        text = stringResource(R.string.webserver_cert_export_key_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showCertificateExport = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
    if (showCertificateImport) {
        AlertDialog(
            onDismissRequest = { showCertificateImport = false },
            title = { Text(stringResource(R.string.webserver_cert_import)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.webserver_cert_import_hint),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedButton(
                        onClick = { privateKeyPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.KeyFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.privatekey))
                    }
                    OutlinedButton(
                        onClick = { fullChainPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.ShieldFilled, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.fullchain))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCertificateImport = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text(stringResource(R.string.webserver)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.webserver_help_endpoints))
                    Text(stringResource(R.string.webserver_help_paths))
                    Text(stringResource(R.string.webserver_help_local))
                    Text(stringResource(R.string.webserver_help_ssl))
                }
            },
            confirmButton = {
                TextButton(onClick = { showHelp = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.close))
                }
            },
            dismissButton = {
                TextButton(onClick = { uriHandler.openUri("https://www.juggluco.nl/Juggluco/webserver.html") }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.helpname))
                }
            }
        )
    }
}

@Composable
private fun InAppHelpDialog(
    title: String,
    lines: List<String>,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                lines.forEach { line ->
                    Text(
                        text = "• $line",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

private fun findLocalIpv4Address(): String? {
    return try {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
        interfaces
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull()
            ?.hostAddress
    } catch (_: Throwable) {
        null
    }
}

/**
 * Date only. A certificate expires two years out, so the time of day it happens
 * is noise -- unlike [formatEpoch], whose other callers are showing when the
 * mirror last sent or received.
 */
private fun formatExpiryDate(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return try {
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(epochMs))
    } catch (_: Throwable) {
        ""
    }
}

private fun formatEpoch(epochMs: Long, never: String): String {
    if (epochMs <= 0L) return never
    return try {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochMs))
    } catch (_: Throwable) {
        never
    }
}
