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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.FileProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.DateFormat
import java.util.Collections
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.webserver.WebServerCertificate
import tk.glucodata.Applic
import tk.glucodata.GoogleServices
import tk.glucodata.Natives
import tk.glucodata.NotificationForwardingSettings
import tk.glucodata.Notify
import tk.glucodata.PeriodicGlucoseUpdates
import tk.glucodata.R
import tk.glucodata.SuperGattCallback
import tk.glucodata.WatchInterop
import tk.glucodata.watchdrip
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsNavSwitchItem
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var wearNames by remember {
        mutableStateOf(
            if (wearConfigEnabled) WatchInterop.recentWearNodes().orEmpty()
                .filter { it.appReachable }.map { it.displayName } else emptyList()
        )
    }
    var garminName by remember { mutableStateOf<String?>(null) }

    // Only read live connection state while the overview is visible. Enabled
    // broadcast integrations do not imply a connected watch.
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            wearOsEnabled = WatchInterop.isWearOsEnabled()
            kerfstokEnabled = WatchInterop.isKerfstokEnabled()
        }
    }
    LaunchedEffect(lifecycle, wearConfigEnabled, kerfstokEnabled) {
        if (!wearConfigEnabled) wearNames = emptyList()
        if (!kerfstokEnabled) garminName = null
        if (!wearConfigEnabled && !kerfstokEnabled) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val (wear, garmin) = withContext(Dispatchers.IO) {
                    val names = if (wearConfigEnabled) WatchInterop.getWearNodes(null)
                        .filter { it.appReachable }.map { it.displayName } else emptyList()
                    val garmin = if (kerfstokEnabled) WatchInterop.connectedGarminWatchName() else null
                    names to garmin
                }
                wearNames = wear
                garminName = garmin
                delay(if ((wearConfigEnabled && wear.isEmpty()) ||
                    (kerfstokEnabled && garmin == null)) 3_000 else 15_000)
            }
        }
    }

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
                SettingsSearchAnchors.forRow(R.string.wear_os_title),
                SettingsSearchAnchors.forRow(R.string.watch_forwarding_title),
                SettingsSearchAnchors.forRow(R.string.watch_forwarding_interval_title),
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item("watch_transport_section") {
                WatchTransportOverview(
                    wearOsEnabled = wearOsEnabled,
                    gmsAvailable = gmsAvailable,
                    kerfstokEnabled = kerfstokEnabled,
                    watchdripEnabled = watchdripEnabled,
                    gadgetBridgeEnabled = gadgetBridgeEnabled,
                    wearNames = if (wearConfigEnabled) wearNames else emptyList(),
                    garminName = garminName.takeIf { kerfstokEnabled },
                    forwardingMode = forwardingMode,
                    onForwardingMode = { showForwardingModeDialog = true },
                    onForwardingInterval = { showForwardingIntervalDialog = true },
                    onWearToggle = { enabled ->
                        if (!gmsAvailable && enabled) {
                            Toast.makeText(context, R.string.watch_gms_unavailable_device, Toast.LENGTH_LONG).show()
                        } else if (WatchInterop.setWearOsEnabled(enabled)) {
                            wearOsEnabled = WatchInterop.isWearOsEnabled()
                        } else {
                            Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onWearOpen = {
                        if (wearOsEnabled || WatchInterop.setWearOsEnabled(true)) {
                            wearOsEnabled = true
                            navController.navigate("settings/watch/wearos-config")
                        } else {
                            Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onGarminToggle = { enabled ->
                        if (WatchInterop.setKerfstokEnabled(context, enabled)) {
                            kerfstokEnabled = enabled
                        } else {
                            Toast.makeText(context, R.string.wentwrong, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onGarminOpen = { navController.navigate("settings/watch/garmin-status") },
                    onWatchdripToggle = {
                        watchdripEnabled = it
                        Natives.setwatchdrip(it)
                        tk.glucodata.WearToggleSync.push()
                        watchdrip.set(it)
                    },
                    onGadgetBridgeToggle = {
                        gadgetBridgeEnabled = it
                        Natives.setgadgetbridge(it)
                        SuperGattCallback.doGadgetbridge = it
                        tk.glucodata.WearToggleSync.push()
                    },
                )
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
                stringResource(R.string.watch_help_garmin),
                stringResource(R.string.watch_help_forwarding)
            ),
            onDismiss = { showHelp = false }
        )
    }
}

@Composable
internal fun WatchTransportOverview(
    wearOsEnabled: Boolean,
    gmsAvailable: Boolean,
    kerfstokEnabled: Boolean,
    watchdripEnabled: Boolean,
    gadgetBridgeEnabled: Boolean,
    wearNames: List<String>,
    garminName: String?,
    forwardingMode: Int,
    onForwardingMode: () -> Unit,
    onForwardingInterval: () -> Unit,
    onWearToggle: (Boolean) -> Unit,
    onWearOpen: () -> Unit,
    onGarminToggle: (Boolean) -> Unit,
    onGarminOpen: () -> Unit,
    onWatchdripToggle: (Boolean) -> Unit,
    onGadgetBridgeToggle: (Boolean) -> Unit,
) {
    val names = wearNames + listOfNotNull(garminName)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WatchIllustration(
                connected = names.isNotEmpty(),
                symbol = if (names.isEmpty()) Symbols.WatchFilled else null,
            )
            if (names.isNotEmpty()) {
                Text(names.joinToString("\n"), style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (gmsAvailable) {
                SettingsNavSwitchItem(
                    title = stringResource(R.string.wear_os_title),
                    subtitle = stringResource(when {
                        wearNames.isNotEmpty() -> R.string.status_connected
                        wearOsEnabled -> R.string.wear_no_watch_connected_short
                        else -> R.string.wear_setup_watch
                    }),
                    icon = Symbols.WatchFilled,
                    iconTint = MaterialTheme.colorScheme.primary,
                    position = CardPosition.TOP,
                    searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_os_title),
                    checked = wearOsEnabled,
                    onCheckedChange = onWearToggle,
                    onClick = onWearOpen,
                )
            } else {
                SettingsSwitchItem(
                    title = stringResource(R.string.wear_os_title),
                    subtitle = stringResource(R.string.watch_gms_unavailable),
                    icon = Symbols.WatchFilled,
                    iconTint = MaterialTheme.colorScheme.primary,
                    position = CardPosition.TOP,
                    searchAnchor = SettingsSearchAnchors.forRow(R.string.wear_os_title),
                    checked = wearOsEnabled,
                    onCheckedChange = onWearToggle,
                )
            }
            SettingsNavSwitchItem(
                // ui-guardrails: allow text_property_literal - product name
                title = "Garmin Connect IQ",
                subtitle = stringResource(if (garminName != null) R.string.status_connected else R.string.watch_kerfstok_bridge),
                icon = Symbols.CheckCircleFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                checked = kerfstokEnabled,
                onCheckedChange = onGarminToggle,
                onClick = onGarminOpen,
            )
            SettingsSwitchItem(
                // ui-guardrails: allow text_property_literal - a product name, the same in every language
                title = "Watchdrip",
                checked = watchdripEnabled,
                icon = Symbols.WatchFilled,
                iconTint = MaterialTheme.colorScheme.tertiary,
                position = CardPosition.MIDDLE,
                onCheckedChange = onWatchdripToggle,
            )
            SettingsSwitchItem(
                // ui-guardrails: allow text_property_literal - a product name, the same in every language
                title = "GadgetBridge",
                checked = gadgetBridgeEnabled,
                icon = Symbols.HubFilled,
                iconTint = MaterialTheme.colorScheme.tertiary,
                position = CardPosition.MIDDLE,
                onCheckedChange = onGadgetBridgeToggle,
            )
            // Companion notification forwarding is another integration, not a separate section.
            val forwardingChoice = NotificationForwardingSettings.choice(forwardingMode)
            val intervalChosen = forwardingChoice == NotificationForwardingSettings.MODE_INTERVAL
            SettingsItem(
                title = stringResource(R.string.watch_forwarding_title),
                searchAnchor = SettingsSearchAnchors.forRow(R.string.watch_forwarding_title),
                subtitle = watchForwardingChoiceLabel(forwardingChoice),
                icon = Symbols.SendFilled,
                iconTint = MaterialTheme.colorScheme.tertiary,
                position = if (intervalChosen) CardPosition.MIDDLE else CardPosition.BOTTOM,
                animatePosition = true,
                onClick = onForwardingMode,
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
                    onClick = onForwardingInterval,
                )
            }
        }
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
fun GarminStatusScreen(navController: NavController) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val bridgeEnabled = WatchInterop.isKerfstokEnabled()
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
                        enabled = bridgeEnabled,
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
                        enabled = bridgeEnabled,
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
                        enabled = bridgeEnabled,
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
