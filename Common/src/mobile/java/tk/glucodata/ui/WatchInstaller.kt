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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.net.InetSocketAddress
import java.nio.file.Files
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import tk.glucodata.BuildConfig
import tk.glucodata.R
import tk.glucodata.WatchInterop
import tk.glucodata.WearReceipts
import tk.glucodata.ui.components.*
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.update.UpdateError
import tk.glucodata.watchinstall.*

private enum class Step { Start, Download, Ready, Discover, Code, Install, Done, Failed }

@RequiresApi(31)
@Composable
internal fun WatchInstaller(version: String?, onRefresh: () -> Unit, onDone: () -> Unit, onManual: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val refresh by rememberUpdatedState(onRefresh)
    var attempt by remember { mutableIntStateOf(0) }
    var step by remember { mutableStateOf(Step.Start) }
    var downloadError by remember { mutableStateOf<UpdateError?>(null) }
    var failure by remember { mutableIntStateOf(R.string.wear_no_release) }
    var progress by remember { mutableIntStateOf(0) }
    var address by remember { mutableStateOf<InetSocketAddress?>(null) }
    val ready = remember(attempt) { Channel<Unit>() }
    var prepared by remember { mutableStateOf(false) }
    val submit = remember(attempt) { Channel<String>() }

    // Leaving setup cancels discovery, closes the transfer and removes this
    // attempt's private staging directory. Neither code nor key is saved.
    LaunchedEffect(attempt) {
        if (attempt == 0) return@LaunchedEffect
        step = Step.Download
        progress = 0
        downloadError = null
        failure = R.string.wear_no_release
        try {
            withContext(Dispatchers.IO) {
                val dir = Files.createTempDirectory(context.cacheDir.toPath(), "wear-").toFile()
                try {
                    val apk = WatchRelease.download(context, dir) { n, total ->
                        if (total > 0) progress = (100 * n / total).toInt()
                    } ?: throw IllegalStateException()
                    prepared = true
                    step = Step.Ready
                    val discovery = WatchDiscovery(context.getSystemService(NsdManager::class.java)!!)
                    while (true) {
                        ready.receive()
                        failure = R.string.wear_pair_again
                        try {
                            step = Step.Discover
                            val endpoint = discovery.pairing()
                            address = endpoint
                            step = Step.Code
                            val code = submit.receive()
                            progress = 0
                            step = Step.Install
                            WirelessInstall.install(discovery, endpoint, code, apk) { n ->
                                failure = R.string.app_updates_error_install_failed
                                progress = (100 * n / apk.length()).toInt()
                            }
                            break
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                            // A retry requires an explicit action and a fresh code.
                            // Keep the verified APK scoped to this open screen.
                            step = Step.Failed
                        }
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
            step = Step.Done
            refresh()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            prepared = false
            downloadError = (e as? ReleaseFailure)?.reason
            step = Step.Failed
        } finally {
            ready.cancel()
            submit.cancel()
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        WatchIllustration(false, when (step) {
            Step.Start, Step.Download -> Symbols.DownloadFilled
            Step.Install -> Symbols.SystemUpdateFilled
            Step.Done -> Symbols.WatchFilled
            else -> Symbols.WifiFilled
        })
        when (step) {
            Step.Start -> {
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
            Step.Ready -> {
                SetupStep(Symbols.TuneFilled, stringResource(R.string.wear_wireless_debug), stringResource(R.string.wear_developer_options))
                SetupStep(Symbols.WatchFilled, stringResource(R.string.wear_pair_new))
                InstallButton(R.string.continue_action) { ready.trySend(Unit) }
            }
            Step.Discover -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.scanning_devices))
                Text(stringResource(R.string.wear_pair_new))
            }
            Step.Code -> WatchCode(checkNotNull(address)) { submit.trySend(it) }
            Step.Download, Step.Install -> {
                val title = if (step == Step.Download) R.string.app_updates_downloading_title
                    else if (progress == 0) R.string.connecting else R.string.wear_install_on_watch
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
                if (progress in 1..99) LinearProgressIndicator({ progress / 100f }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Step.Failed -> {
                Text(downloadError?.let { updateErrorText(it) } ?: stringResource(failure),
                    color = MaterialTheme.colorScheme.error)
                if (prepared && failure != R.string.wear_pair_again) Text(stringResource(R.string.wear_disable_debug))
                InstallButton(R.string.ottai_retry) {
                    if (prepared) step = Step.Ready else attempt++
                }
            }
            Step.Done -> {
                Text(stringResource(R.string.ican_calibration_installed), style = MaterialTheme.typography.headlineSmall)
                SetupStep(Symbols.WifiFilled, stringResource(R.string.wear_disable_debug))
                SetupStep(Symbols.WatchFilled, stringResource(R.string.wear_open_on_watch))
                InstallButton(R.string.libre_setup_done, action = onDone)
            }
        }
        if (step == Step.Start || step == Step.Failed) {
            TextButton(onClick = onManual, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.wear_use_installer))
            }
        } else if (step != Step.Done) {
            TextButton(onClick = onDone, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}

@Composable
internal fun WatchCode(endpoint: InetSocketAddress, submit: (String) -> Unit) {
    var code by remember(endpoint) { mutableStateOf("") }
    Text(stringResource(R.string.wear_check_address), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    Text(endpoint.toString().removePrefix("/"), style = MaterialTheme.typography.titleLarge)
    OutlinedTextField(
        value = code, onValueChange = { value -> if (value.length <= 6 && value.all { it in '0'..'9' }) code = value },
        singleLine = true, label = { Text(stringResource(R.string.dexcom_pairing_code)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        modifier = Modifier.fillMaxWidth(),
    )
    InstallButton(R.string.wear_install_on_watch, enabled = code.length == 6) {
        submit(code)
        code = ""
    }
}

@Composable
private fun InstallButton(title: Int, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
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
