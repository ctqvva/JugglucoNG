@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.net.nsd.NsdManager
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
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

// Keep the verified version code even if the exact APK does not match.
internal data class WatchBuildCheck(
    val comparison: WatchBuildComparison,
    val installedVersionCode: Int? = null,
)

internal fun displayedWatchRelease(
    comparison: WatchBuildComparison?,
    reportedRelease: String?,
    installedVersionCode: Int?,
): String? = when {
    comparison == WatchBuildComparison.Matching -> BuildConfig.BASE_VERSION_NAME
    !reportedRelease.isNullOrBlank() -> reportedRelease
    // Common/build.gradle uses one base version code for the phone and watch;
    // Wear adds 1,000,000. Nightlies of the same release can have different hashes.
    installedVersionCode == BuildConfig.VERSION_CODE + 1_000_000 -> BuildConfig.BASE_VERSION_NAME
    else -> null
}

internal data class WatchBuildPreview(val nodeId: String, val check: WatchBuildCheck, val observedAtMs: Long) {
    fun isRecent(node: String, nowMs: Long): Boolean =
        nodeId == node && nowMs - observedAtMs in 0L..15_000L
}

/** Installed watch: check first. Pairing is a separate, explicit install action. */
@Composable
internal fun InstalledWatchUpdates(
    nodeId: String, watchVersion: String?,
    preview: WatchBuildPreview?, onChecked: (WatchBuildPreview) -> Unit,
    pairingReady: Boolean,
    onInstall: () -> Unit, pairingControls: @Composable (Boolean, Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val recent = remember(nodeId) {
        preview?.takeIf { it.isRecent(nodeId, android.os.SystemClock.elapsedRealtime()) }
    }
    var attempt by remember(nodeId) { mutableIntStateOf(0) }
    var result by remember(nodeId) { mutableStateOf(preview?.takeIf { it.nodeId == nodeId }?.check) }
    var checking by remember(nodeId) { mutableStateOf(recent == null) }
    val reportChecked by rememberUpdatedState(onChecked)
    LaunchedEffect(nodeId, attempt) {
        // A quick return from the same overview need not flash the entire
        // checking state again. User's Check now always performs a fresh read.
        if (attempt == 0 && recent != null) return@LaunchedEffect
        checking = true
        try {
            val next = withContext(Dispatchers.IO) {
                val installed = try {
                    withTimeoutOrNull(8_000) { WatchInterop.installedWatchBuild(nodeId) }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                if (installed == null) return@withContext WatchBuildCheck(WatchBuildComparison.Unknown)
                val expected = try {
                    withTimeoutOrNull(15_000) { WatchRelease.expectedBuild(context) }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    return@withContext WatchBuildCheck(WatchBuildComparison.Unknown, installed.versionCode)
                }
                WatchBuildCheck(compareWatchBuild(installed, expected), installed.versionCode)
            }
            result = next
            reportChecked(WatchBuildPreview(nodeId, next, android.os.SystemClock.elapsedRealtime()))
        } finally {
            checking = false
        }
    }
    WatchUpdateContent(result?.comparison, watchVersion, onInstall, { attempt++ },
        installedVersionCode = result?.installedVersionCode, checking = checking, installEnabled = pairingReady) { offered ->
        pairingControls(offered, checking)
    }
}

@Composable
internal fun WatchUpdateContent(
    result: WatchBuildComparison?, watchVersion: String?,
    onInstall: () -> Unit, onCheck: () -> Unit,
    installedVersionCode: Int? = null,
    checking: Boolean = result == null,
    installEnabled: Boolean = true,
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
            progress = if (checking) 0 else null)
        val installOffered = result == WatchBuildComparison.Different || result == WatchBuildComparison.Unknown
        Text(statusText, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val unknown = stringResource(R.string.unknown)
            val displayedWatchVersion = displayedWatchRelease(result, watchVersion, installedVersionCode)
                ?: installedVersionCode?.let { "$unknown ($it)" } ?: unknown
            DeviceDetailTable(listOf(
                DeviceDetail(stringResource(R.string.wear_sheet_phone_version), BuildConfig.BASE_VERSION_NAME),
                DeviceDetail(stringResource(R.string.wear_sheet_watch_version), displayedWatchVersion),
            ))
        }
        if (result != null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (installOffered) Button(
                    enabled = !checking && installEnabled,
                    onClick = onInstall, shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.SystemUpdateFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.wear_install_matching_build_action))
                }
                TextButton(onClick = onCheck, enabled = !checking,
                    shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Icon(Symbols.RefreshFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.app_updates_action_check))
                }
            }
            pairingControls(installOffered)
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
    var retrySaved by remember { mutableStateOf(useRemembered) }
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
        val reuse = retrySaved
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
                        progress = 0
                        step = InstallStep.Install
                        launched = WirelessInstall.installRemembered(discovery, saved, apk,
                            verifiedPin = { endpoint ->
                                withTimeoutOrNull(5_000) {
                                    WatchInterop.verifiedAdbPin(checkNotNull(pairingStore).nodeId, endpoint)
                                }
                            },
                            onRotatedPin = { pin -> paired = saved.copy(pin = pin) },
                        ) { n ->
                            if (n > 0) failure = R.string.app_updates_error_install_failed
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
            step = InstallStep.Failed(detail = if (bundled) (e as? WatchSetupFailure)?.diagnostic() else null)
        }
    }

    Column(Modifier.fillMaxWidth().imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
        WatchIllustration(false, when (step) {
            InstallStep.Start, InstallStep.Download -> Symbols.DownloadFilled
            InstallStep.Install -> Symbols.SystemUpdateFilled
            is InstallStep.Done -> Symbols.CheckCircleFilled
            is InstallStep.Failed -> Symbols.InfoFilled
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
                    Text(stringResource(R.string.wear_sheet_watch_version), style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(BuildConfig.BASE_VERSION_NAME, style = MaterialTheme.typography.bodyMedium)
                }
                SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_same_wifi))
                Button(onClick = { attempt++ }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = ButtonDefaults.ContentPadding) {
                    Icon(Symbols.DownloadFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.app_updates_action_download))
                }
            }
            is InstallStep.Ready -> {
                if (bundled) SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_same_wifi))
                WatchReady(current)
            }
            is InstallStep.Discover -> WatchAddresses(current)
            is InstallStep.Code -> WatchCode(current)
            InstallStep.Download, InstallStep.Install -> {
                WatchProgressTitle(current, progress, bundled)
            }
            is InstallStep.Failed -> {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(if (failure == R.string.wear_adb_saved_unavailable || failure == R.string.status_connection_failed) R.string.status_connection_failed else R.string.wentwrong),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleLarge)
                    if (downloadError != null || failure != R.string.status_connection_failed) {
                        Text(downloadError?.let { updateErrorText(it) } ?: stringResource(failure),
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    current.detail?.let {
                        Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (current.retry != null && failure == R.string.app_updates_error_install_failed) Text(stringResource(R.string.wear_disable_debug))
                Button(
                    onClick = { if (current.retry != null) step = current.retry else attempt++ },
                    shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.RefreshFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.ottai_retry))
                }
                if (retrySaved && failure == R.string.wear_adb_saved_unavailable) {
                    OutlinedButton(
                        onClick = { retrySaved = false; attempt++ },
                        shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        contentPadding = ButtonDefaults.ContentPadding,
                    ) {
                        Icon(Symbols.LinkFilled, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.wear_adb_pair_again_action))
                    }
                }
            }
            is InstallStep.Done -> {
                Text(
                    stringResource(R.string.wear_watch_app_installed),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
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
    var confirmForget by remember(result) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val canKeep = store != null && (result.pairing != null || result.reused)
    val hadSavedPairing by produceState<Boolean?>(if (result.reused) true else null, result, store) {
        value = result.reused || withContext(Dispatchers.IO) { store?.load() != null }
    }
    fun finishWithoutSaving() {
        if (hadSavedPairing != true) {
            // A fresh pairing has not written credentials yet.
            tornDown = true
            return
        }
        scope.launch {
            busy = true
            val forgotten = withContext(Dispatchers.IO) { runCatching { store?.forget() }.isSuccess }
            busy = false
            if (forgotten) tornDown = true else failed = true
        }
    }
    if (!canKeep || tornDown) {
        SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_disable_debug),
            stringResource(R.string.wear_adb_forget_on_watch))
        Button(onClick = onDone, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            contentPadding = ButtonDefaults.ContentPadding) {
            Text(stringResource(R.string.libre_setup_done))
        }
        return
    }
    if (failed) Text(stringResource(R.string.wentwrong), color = MaterialTheme.colorScheme.error)
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.wear_adb_completion_description),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        FilledTonalButton(
            enabled = !busy,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            onClick = {
                if (result.reused && result.pairing == null) onDone() else scope.launch {
                    busy = true
                    val saved = withContext(Dispatchers.IO) {
                        val pairing = checkNotNull(result.pairing)
                        runCatching { store.save(pairing.identity, pairing.guid, pairing.pin) }.isSuccess
                    }
                    busy = false
                    if (saved) onDone() else failed = true
                }
            },
            contentPadding = ButtonDefaults.ContentPadding,
        ) {
            Icon(Symbols.CheckFilled, null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.wear_adb_keep_updates))
        }
        OutlinedButton(
            enabled = !busy && hadSavedPairing != null,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            onClick = {
                if (hadSavedPairing == true) confirmForget = true else finishWithoutSaving()
            },
            contentPadding = ButtonDefaults.ContentPadding,
        ) {
            Icon(Symbols.LinkOffFilled, null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.wear_adb_tear_down))
        }
    }
    if (confirmForget) ForgetWatchPairingDialog(
        onDismiss = { confirmForget = false },
        onConfirm = { confirmForget = false; finishWithoutSaving() },
    )
}

@Composable
internal fun ForgetWatchPairingDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wear_adb_forget)) },
        text = { Text(stringResource(R.string.wear_adb_forget_confirmation)) },
        confirmButton = {
            TextButton(onClick = onConfirm, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.forget), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
internal fun WatchReady(prompt: InstallStep.Ready) {
    SetupStep(Symbols.TuneFilled, stringResource(R.string.wear_wireless_debug), stringResource(R.string.wear_developer_options))
    SetupStep(Symbols.WatchFilled, stringResource(R.string.wear_pair_new))
    Button(onClick = { prompt.proceed.complete(Unit) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = ButtonDefaults.ContentPadding) {
        Text(stringResource(R.string.continue_action))
    }
}

@Composable
internal fun WatchProgressTitle(step: InstallStep, progress: Int, bundled: Boolean) {
    val title = when {
        step == InstallStep.Download && bundled -> R.string.loading_data
        step == InstallStep.Download -> R.string.app_updates_downloading_title
        progress == 0 -> R.string.connecting
        else -> R.string.wear_installing
    }
    Text(stringResource(title), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
}

@Composable
internal fun WatchAddresses(prompt: InstallStep.Discover) {
    val addresses = prompt.addresses
    if (addresses.isEmpty()) {
        Text(stringResource(R.string.scanning_devices),
            style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.wear_same_wifi),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Text(
                listOf(
                    stringResource(R.string.wear_developer_options),
                    stringResource(R.string.wear_wireless_debug),
                    stringResource(R.string.wear_pair_new),
                ).joinToString("\n"),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        addresses.forEachIndexed { index, endpoint ->
            key(endpoint) {
                SettingsItem(
                    title = endpoint.displayAddress(),
                    icon = Symbols.WatchFilled,
                    position = when {
                        addresses.size == 1 -> CardPosition.SINGLE
                        index == 0 -> CardPosition.TOP
                        index == addresses.lastIndex -> CardPosition.BOTTOM
                        else -> CardPosition.MIDDLE
                    },
                    onClick = { if (endpoint in prompt.addresses) prompt.choice.complete(endpoint) },
                )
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
    TextButton(onClick = onClick, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
        Icon(Symbols.RefreshFilled, null, Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.refresh))
    }
}

@Composable
internal fun WatchCode(prompt: InstallStep.Code) {
    var code by remember(prompt) { mutableStateOf("") }
    Text(prompt.endpoint.displayAddress(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    OutlinedTextField(
        value = code, onValueChange = { value -> if (value.length <= 6 && value.all { it in '0'..'9' }) code = value },
        singleLine = true, label = { Text(stringResource(R.string.dexcom_pairing_code)) },
        textStyle = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.Center),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = { if (prompt.response.complete(code)) code = "" },
        enabled = code.length == 6, shapes = ButtonDefaults.shapes(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), contentPadding = ButtonDefaults.ContentPadding,
    ) { Text(stringResource(R.string.wear_install_on_watch)) }
    RescanButton { prompt.response.complete(null) }
}

@Composable
internal fun rememberWatchDeliveryDetails(nodeId: String, busy: Boolean): List<DeviceDetail> {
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
    return listOf(
        DeviceDetail(stringResource(R.string.clone_history_glucose), time(status?.history)),
        DeviceDetail(stringResource(R.string.settings), time(status?.settings)),
        DeviceDetail(stringResource(R.string.alarms), time(status?.alarms)),
    )
}
