@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.net.nsd.NsdManager
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.net.InetSocketAddress
import java.nio.file.Files
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*
import tk.glucodata.BuildConfig
import tk.glucodata.R
import tk.glucodata.WatchInterop
import tk.glucodata.WearReceipts
import tk.glucodata.WearBuildInfo
import tk.glucodata.ui.components.*
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.update.UpdateError
import tk.glucodata.watchinstall.*

internal enum class WatchBuildComparison { Matching, Different, Newer, Unknown, NoMatchingApk }

internal fun compareWatchBuild(
    installed: WearBuildInfo?,
    expected: WearBuildInfo?,
): WatchBuildComparison = when {
    installed == null -> WatchBuildComparison.Unknown
    expected == null -> WatchBuildComparison.NoMatchingApk
    installed.versionCode > expected.versionCode -> WatchBuildComparison.Newer
    installed == expected -> WatchBuildComparison.Matching
    else -> WatchBuildComparison.Different
}

/** Installed watch: check first. Pairing is a separate, explicit install action. */
@Composable
internal fun InstalledWatchUpdates(
    nodeId: String, watchVersion: String?,
    onInstall: () -> Unit, pairingControls: @Composable (Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    var attempt by remember(nodeId) { mutableIntStateOf(0) }
    val result by produceState<WatchBuildComparison?>(null, nodeId, attempt) {
        value = null
        value = withContext(Dispatchers.IO) {
            val installed = try {
                withTimeoutOrNull(8_000) { WatchInterop.installedWatchBuild(nodeId) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
            if (installed == null) return@withContext WatchBuildComparison.Unknown
            val expected = try {
                withTimeoutOrNull(15_000) { WatchRelease.expectedBuild(context) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                return@withContext WatchBuildComparison.Unknown
            }
            compareWatchBuild(installed, expected)
        }
    }
    WatchUpdateContent(result, watchVersion, onInstall, { attempt++ }, pairingControls)
}

@Composable
internal fun WatchUpdateContent(
    result: WatchBuildComparison?, watchVersion: String?,
    onInstall: () -> Unit, onCheck: () -> Unit,
    pairingControls: @Composable (Boolean) -> Unit,
) {
    val statusText = stringResource(when (result) {
        null -> R.string.wear_checking_watch_build
        WatchBuildComparison.Matching -> R.string.wear_watch_build_matches
        WatchBuildComparison.Different -> R.string.wear_matching_watch_build_available
        WatchBuildComparison.Newer -> R.string.wear_watch_build_newer
        WatchBuildComparison.Unknown -> R.string.wear_watch_build_unverified
        WatchBuildComparison.NoMatchingApk -> R.string.wear_no_release
    })
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        WatchIllustration(true, if (result == WatchBuildComparison.Matching) Symbols.CheckCircleFilled else Symbols.SystemUpdateFilled,
            progress = if (result == null) 0 else null)
        val installOffered = result == WatchBuildComparison.Different || result == WatchBuildComparison.Unknown
        WearStatusCard {
            Text(statusText, style = MaterialTheme.typography.titleMedium)
            val displayedWatchVersion = if (result == WatchBuildComparison.Matching) BuildConfig.BASE_VERSION_NAME else watchVersion
            DeviceDetailTable(buildList {
                add(DeviceDetail(stringResource(R.string.wear_sheet_phone_version), BuildConfig.BASE_VERSION_NAME))
                if (displayedWatchVersion != null) {
                    add(DeviceDetail(stringResource(R.string.wear_sheet_watch_version), displayedWatchVersion))
                }
            })
            if (result != null) {
                Spacer(Modifier.height(4.dp))
                if (installOffered) InstallButton(R.string.wear_install_matching_build_action, action = onInstall)
                WearActionButton(R.string.app_updates_action_check, onClick = onCheck, outlined = installOffered)
            }
        }
        if (result != null) pairingControls(installOffered)
    }
}

// A single status/facts/actions panel, matching the device-card content inset.
@Composable
internal fun WearStatusCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun WearActionButton(
    title: Int, onClick: () -> Unit, enabled: Boolean = true, outlined: Boolean = false,
) {
    val size = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    if (outlined) {
        OutlinedButton(onClick = onClick, enabled = enabled, shapes = ButtonDefaults.shapes(), modifier = size) {
            Text(stringResource(title))
        }
    } else {
        FilledTonalButton(onClick = onClick, enabled = enabled, shapes = ButtonDefaults.shapes(), modifier = size) {
            Text(stringResource(title))
        }
    }
}

// Each visible prompt owns exactly one response, even before its worker
// starts awaiting it. A second tap cannot be consumed by the next attempt.
internal sealed interface InstallStep {
    data object Start : InstallStep
    data object Download : InstallStep
    class Ready : InstallStep {
        val proceed = CompletableDeferred<Unit>()
    }
    class Discover : InstallStep {
        var addresses by mutableStateOf(emptyList<InetSocketAddress>())
        val choice = CompletableDeferred<InetSocketAddress?>()
    }
    class Code(val endpoint: InetSocketAddress) : InstallStep {
        val response = CompletableDeferred<String?>()
    }
    data object Install : InstallStep
    class Done(val launched: Boolean, val pairing: WatchAdbPairingStore.Remembered?, val reused: Boolean) : InstallStep
    class Failed(val retry: Ready? = null, val detail: String? = null) : InstallStep
}

private suspend fun selectWatch(discovery: WatchDiscovery, prompt: InstallStep.Discover) = coroutineScope {
    val scan = launch { discovery.pairing { prompt.addresses = it } }
    try {
        prompt.choice.await()
    } finally {
        scan.cancel()
    }
}

@RequiresApi(31)
@Composable
internal fun WatchInstaller(
    version: String?, bundled: Boolean, pairingStore: WatchAdbPairingStore? = null,
    useRemembered: Boolean = false, onRefresh: () -> Unit, onDone: () -> Unit, onManual: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val refresh by rememberUpdatedState(onRefresh)
    var attempt by remember { mutableIntStateOf(0) }
    val initial = remember { InstallStep.Ready() }
    var step by remember { mutableStateOf<InstallStep>(when {
        useRemembered -> InstallStep.Download
        bundled -> initial
        else -> InstallStep.Start
    }) }
    var downloadError by remember { mutableStateOf<UpdateError?>(null) }
    var failure by remember { mutableIntStateOf(R.string.wear_no_release) }
    var progress by remember { mutableIntStateOf(0) }
    // Leaving setup cancels discovery, closes the transfer and removes this
    // attempt's private staging directory. Keep the newly paired identity only in RAM until the success screen asks.
    LaunchedEffect(attempt) {
        val reuse = useRemembered && attempt == 0
        if (attempt == 0 && !reuse) {
            if (!bundled) return@LaunchedEffect
            initial.proceed.await()
        }
        step = InstallStep.Download
        progress = 0
        downloadError = null
        failure = R.string.wear_no_release
        try {
            var launched = false
            var paired: WatchAdbPairingStore.Remembered? = null
            withContext(Dispatchers.IO) {
                val dir = Files.createTempDirectory(context.cacheDir.toPath(), "wear-").toFile()
                try {
                    val apk = WatchRelease.prepare(context, dir) { n, total ->
                        if (total > 0) progress = (100 * n / total).toInt()
                    } ?: throw IllegalStateException()
                    val discovery = WatchDiscovery(context.getSystemService(NsdManager::class.java)!!)
                    if (reuse) {
                        failure = R.string.wear_adb_saved_unavailable
                        val saved = pairingStore?.load() ?: throw IllegalStateException()
                        step = InstallStep.Install
                        launched = WirelessInstall.installRemembered(discovery, saved, apk) { n ->
                            progress = (100 * n / apk.length()).toInt()
                        }
                        return@withContext
                    }
                    var ready = if (!bundled || useRemembered) InstallStep.Ready() else null
                    ready?.let { step = it }
                    while (true) {
                        ready?.proceed?.await()
                        failure = R.string.wear_pair_again
                        try {
                            val addresses = InstallStep.Discover()
                            step = addresses
                            val endpoint = selectWatch(discovery, addresses) ?: continue
                            val prompt = InstallStep.Code(endpoint)
                            step = prompt
                            val code = prompt.response.await() ?: continue
                            progress = 0
                            step = InstallStep.Install
                            launched = WirelessInstall.install(discovery, endpoint, code, apk,
                                onPaired = { identity, guid, pin ->
                                    paired = WatchAdbPairingStore.Remembered(identity, guid, pin)
                                },
                            ) { n ->
                                failure = R.string.app_updates_error_install_failed
                                progress = (100 * n / apk.length()).toInt()
                            }
                            break
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            val cause = e as? WatchSetupFailure ?: WatchSetupFailure("PAIR DISCOVERY", e)
                            if (failure != R.string.app_updates_error_install_failed && cause.stage != "PAIR CODE") {
                                failure = R.string.status_connection_failed
                            }
                            // A retry requires an explicit action and a fresh code.
                            // Keep the verified APK scoped to this open screen.
                            ready = InstallStep.Ready()
                            step = InstallStep.Failed(ready, if (bundled) cause.diagnostic() else null)
                        }
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
            step = InstallStep.Done(launched, paired, reuse)
            refresh()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            downloadError = (e as? ReleaseFailure)?.reason
            step = InstallStep.Failed()
        }
    }

    Column(Modifier.fillMaxWidth().imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        WatchIllustration(false, when (step) {
            InstallStep.Start, InstallStep.Download -> Symbols.DownloadFilled
            InstallStep.Install -> Symbols.SystemUpdateFilled
            is InstallStep.Done -> Symbols.CheckCircleFilled
            else -> Symbols.WifiFilled
        }, progress = when (val phase = step) {
            InstallStep.Download, InstallStep.Install -> progress
            is InstallStep.Discover -> if (phase.addresses.isEmpty()) 0 else null
            else -> null
        })
        when (val current = step) {
            InstallStep.Start -> {
                if (version != null) {
                    DeviceDetailTable(listOf(
                        DeviceDetail(stringResource(R.string.wear_sheet_phone_version), BuildConfig.BASE_VERSION_NAME),
                        DeviceDetail(stringResource(R.string.wear_sheet_watch_version), version),
                    ))
                } else {
                    Text(stringResource(R.string.wear_sheet_watch_version), style = MaterialTheme.typography.headlineSmall)
                    Text(BuildConfig.BASE_VERSION_NAME, style = MaterialTheme.typography.bodyLarge)
                }
                SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_same_wifi))
                InstallButton(R.string.app_updates_action_download) { attempt++ }
            }
            is InstallStep.Ready -> {
                if (bundled) SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_same_wifi))
                WatchReady(current)
            }
            is InstallStep.Discover -> WatchAddresses(current)
            is InstallStep.Code -> WatchCode(current)
            InstallStep.Download, InstallStep.Install -> {
                val title = if (step == InstallStep.Download && bundled) R.string.loading_data
                    else if (step == InstallStep.Download) R.string.app_updates_downloading_title
                    else if (progress == 0) R.string.connecting else R.string.wear_install_on_watch
                Text(stringResource(title))
            }
            is InstallStep.Failed -> {
                Text(downloadError?.let { updateErrorText(it) } ?: stringResource(failure),
                    color = MaterialTheme.colorScheme.error)
                current.detail?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
                if (current.retry != null && failure == R.string.app_updates_error_install_failed) Text(stringResource(R.string.wear_disable_debug))
                InstallButton(if (failure == R.string.wear_adb_saved_unavailable) R.string.wear_adb_pair_again_action
                    else R.string.ottai_retry) {
                    if (current.retry != null) step = current.retry else attempt++
                }
            }
            is InstallStep.Done -> {
                Text(stringResource(R.string.wear_watch_app_installed), style = MaterialTheme.typography.headlineSmall)
                if (!current.launched) SetupStep(Symbols.WatchFilled, stringResource(R.string.wear_open_on_watch))
                PairingCompletion(current, pairingStore, onDone)
            }
        }
        if (step == InstallStep.Start || step is InstallStep.Failed || (bundled && step is InstallStep.Ready)) {
            TextButton(onClick = onManual, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.wear_use_installer))
            }
        }
    }
}

@Composable
internal fun PairingCompletion(
    result: InstallStep.Done, store: WatchAdbPairingStore?, onDone: () -> Unit,
) {
    var busy by remember(result) { mutableStateOf(false) }
    var tornDown by remember(result) { mutableStateOf(false) }
    var failed by remember(result) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val canKeep = store != null && (result.pairing != null || result.reused)
    if (!canKeep || tornDown) {
        SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_disable_debug),
            stringResource(R.string.wear_adb_forget_on_watch))
        InstallButton(R.string.libre_setup_done, action = onDone)
        return
    }
    if (failed) Text(stringResource(R.string.wentwrong), color = MaterialTheme.colorScheme.error)
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.wear_adb_completion_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        FilledTonalButton(
            enabled = !busy,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            onClick = {
                if (result.reused) onDone() else scope.launch {
                    busy = true
                    val saved = withContext(Dispatchers.IO) {
                        val pairing = checkNotNull(result.pairing)
                        runCatching { store.save(pairing.identity, pairing.guid, pairing.pin) }.isSuccess
                    }
                    busy = false
                    if (saved) onDone() else failed = true
                }
            },
        ) { Text(stringResource(R.string.wear_adb_keep_updates)) }
        OutlinedButton(
            enabled = !busy,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            onClick = {
                scope.launch {
                    busy = true
                    val forgotten = withContext(Dispatchers.IO) { runCatching { store.forget() }.isSuccess }
                    busy = false
                    if (forgotten) tornDown = true else failed = true
                }
            },
        ) { Text(stringResource(R.string.wear_adb_tear_down)) }
    }
}

@Composable
internal fun WatchReady(prompt: InstallStep.Ready) {
    SetupStep(Symbols.TuneFilled, stringResource(R.string.wear_wireless_debug), stringResource(R.string.wear_developer_options))
    SetupStep(Symbols.WatchFilled, stringResource(R.string.wear_pair_new))
    InstallButton(R.string.continue_action) { prompt.proceed.complete(Unit) }
}

@Composable
internal fun WatchAddresses(prompt: InstallStep.Discover) {
    val addresses = prompt.addresses
    if (addresses.isEmpty()) {
        Text(stringResource(R.string.scanning_devices))
        Text(stringResource(R.string.wear_pair_new))
        return
    }
    Text(stringResource(R.string.wear_check_address), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        addresses.forEach { endpoint ->
            key(endpoint) {
                OutlinedButton(
                    onClick = { if (endpoint in prompt.addresses) prompt.choice.complete(endpoint) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) { Text(endpoint.displayAddress()) }
            }
        }
    }
    RescanButton { prompt.choice.complete(null) }
}

private fun InetSocketAddress.displayAddress(): String {
    val host = address.hostAddress.orEmpty()
    return if (':' in host) "[$host]:$port" else "$host:$port"
}

@Composable
private fun RescanButton(onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        Icon(Symbols.RefreshFilled, null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.refresh))
    }
}

@Composable
internal fun WatchCode(prompt: InstallStep.Code) {
    var code by remember(prompt) { mutableStateOf("") }
    Text(stringResource(R.string.wear_check_address), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    Text(prompt.endpoint.displayAddress(), style = MaterialTheme.typography.titleLarge)
    OutlinedTextField(
        value = code, onValueChange = { value -> if (value.length <= 6 && value.all { it in '0'..'9' }) code = value },
        singleLine = true, label = { Text(stringResource(R.string.dexcom_pairing_code)) },
        textStyle = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.Center),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
    InstallButton(R.string.wear_install_on_watch, enabled = code.length == 6) {
        if (prompt.response.complete(code)) code = ""
    }
    RescanButton { prompt.response.complete(null) }
}

@Composable
private fun InstallButton(title: Int, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        Text(stringResource(title))
    }
}

@Composable
internal fun WatchDelivery(nodeId: String, busy: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(nodeId) { mutableStateOf<WearReceipts.Status?>(null) }
    LaunchedEffect(nodeId, busy, lifecycle) {
        if (!busy) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Read only while viewing diagnostics. A lost reply is unknown.
            while (true) {
                status = try {
                    withTimeoutOrNull(5_000) { withContext(Dispatchers.IO) { WatchInterop.receipts(nodeId) } }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                delay(15_000)
            }
        }
    }
    val formatter = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val unknown = stringResource(R.string.unknown)
    fun time(ms: Long?) = if (ms != null && ms > 0) formatter.format(Date(ms)) else unknown
    Text(stringResource(R.string.wear_last_received), style = MaterialTheme.typography.titleMedium)
    DeviceDetailTable(listOf(
        DeviceDetail(stringResource(R.string.clone_history_glucose), time(status?.history)),
        DeviceDetail(stringResource(R.string.settings), time(status?.settings)),
        DeviceDetail(stringResource(R.string.alarms), time(status?.alarms)),
    ))
}
