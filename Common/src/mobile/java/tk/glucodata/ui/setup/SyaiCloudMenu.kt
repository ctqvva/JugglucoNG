package tk.glucodata.ui.setup

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.OttaiConstants
import tk.glucodata.drivers.ottai.OttaiRegistry
import tk.glucodata.drivers.ottai.SyaiUploadStatus
import tk.glucodata.drivers.ottai.SyaiUploadTarget
import tk.glucodata.drivers.ottai.SyaiUploader
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.restricted.rememberFullModeGuard
import tk.glucodata.ui.symbols.Symbols

internal fun syaiCloudOwner(context: Context): String? =
    OttaiCloudClient.syaiAccount(context)?.takeIf { OttaiRegistry.loadGlucoseSecretKey(context).isNotBlank() }

private enum class CloudPage(val title: Int) {
    INVITATIONS(R.string.syai_invitations),
    REPORTS(R.string.syai_reports),
    HISTORY(R.string.syai_history),
}

@Composable
internal fun SyaiCloudScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val owner = remember { syaiCloudOwner(context) }
    var devices by remember { mutableStateOf<List<OttaiCloudClient.DeviceSummary>?>(null) }
    LaunchedEffect(owner) {
        if (owner == null) {
            onBack()
            return@LaunchedEffect
        }
        // Setup already has this list. A direct Settings visit needs the same binding information.
        val result = withContext(Dispatchers.IO) {
            if (RestrictedMode.isLocked() || syaiCloudOwner(context) != owner) return@withContext null
            runCatching { OttaiCloudClient.accountDevices(context) }.getOrNull()
        }
        if (syaiCloudOwner(context) != owner) onBack()
        else devices = result?.takeIf { it.failure == null }?.devices
    }
    AppScaffold(contentWindowInsets = WindowInsets(0.dp), topBar = {
        AppTopBar(stringResource(R.string.syai_cloud), onBack)
    }) { padding ->
        if (owner != null) SyaiCloudContent(devices, Modifier.padding(padding))
    }
}

@Composable
internal fun SyaiCloudContent(
    devices: List<OttaiCloudClient.DeviceSummary>?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val owner = remember { syaiCloudOwner(context) } ?: return
    val fullModeGuard = rememberFullModeGuard()
    var page by remember { mutableStateOf<CloudPage?>(null) }
    val targets = remember(owner, devices) {
        val session = OttaiRegistry.cloudSession(context)
        val sensors = OttaiRegistry.persistedRecords(context).map { it.sensorId } +
            devices.orEmpty().filter { it.isActive }.map { it.mac }
        sensors.map(OttaiConstants::canonicalSensorId).distinct()
            .filter(OttaiConstants::looksLikeMac)
            .map { SyaiUploadTarget(it, owner) }.filter { it.matches(session) }
    }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState().scrollsUnderTopBar())
            .padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 32.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            IconTile(icon = Symbols.AccountCircleFilled, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                val login = remember(owner) { OttaiRegistry.loadAccountLogin(context).ifBlank { owner } }
                Text(login, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.ottai_already_signed_in),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CloudPage.entries.forEachIndexed { index, item ->
                SettingsItem(
                    title = stringResource(item.title),
                    icon = when (item) {
                        CloudPage.INVITATIONS -> Symbols.GroupFilled
                        CloudPage.REPORTS -> Symbols.BarChartFilled
                        CloudPage.HISTORY -> Symbols.HistoryFilled
                    },
                    iconTint = MaterialTheme.colorScheme.secondary,
                    position = ottaiRowPosition(index, CloudPage.entries.size),
                    onClick = { fullModeGuard { page = item } },
                )
            }
        }
        if (targets.isNotEmpty()) {
            SectionLabel(stringResource(R.string.upload))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                targets.forEachIndexed { index, target ->
                    key(target.key) {
                        var enabled by remember { mutableStateOf(target.enabled(context)) }
                        val subtitle = if (!enabled) null else {
                            val status by SyaiUploader.status(context, target).collectAsStateWithLifecycle()
                            LaunchedEffect(target.key) { SyaiUploader.resume(context, target.sensorId) }
                            stringResource(when (status) {
                                SyaiUploadStatus.WAITING -> R.string.nightscout_status_waiting
                                SyaiUploadStatus.SENT -> R.string.lumiflex_sync_up_to_date
                                SyaiUploadStatus.ERROR -> R.string.lumiflex_sync_error
                                SyaiUploadStatus.UNBOUND -> R.string.ottai_status_needs_cloud_bind
                            })
                        }
                        SettingsSwitchItem(
                            title = stringResource(R.string.syai_upload_glucose, target.sensorId),
                            subtitle = subtitle,
                            checked = enabled,
                            position = ottaiRowPosition(index, targets.size),
                            onCheckedChange = { checked ->
                                fullModeGuard {
                                    OttaiRegistry.setUploadEnabled(context, target, checked)
                                    enabled = target.enabled(context)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
    when (page) {
        CloudPage.INVITATIONS -> SyaiInvitations(owner) { page = null }
        CloudPage.REPORTS -> SyaiReportList(owner) { page = null }
        CloudPage.HISTORY -> SyaiSensorHistory(owner, devices?.firstOrNull { it.boundToAccount == true }) { page = null }
        null -> Unit
    }
}

internal class CloudOperation(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableIntStateOf(0)
        private set

    fun <T> run(fallback: Int, request: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            try {
                // A confirmation can outlive the unlock, as can preparing a PDF for sharing.
                val result = withContext(Dispatchers.IO) {
                    check(!RestrictedMode.isLocked())
                    request()
                }
                busy = false
                if (!RestrictedMode.isLocked()) done(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                busy = false
                error = when ((e as? OttaiCloudClient.SyaiFailure)?.code) {
                    "FileNotFound", "ReportGenerateFailed" -> R.string.syai_unavailable
                    "account" -> R.string.syai_sign_in
                    "User_NotExist" -> R.string.mq_follower_account_not_found
                    "LINK_INVITE_ALREADY_EXIST" -> R.string.syai_duplicate
                    "LINK_INVITE_ALREADY_MAX" -> R.string.syai_limit
                    else -> fallback
                }
            }
        }
    }
}

@Composable
internal fun rememberCloudOperation(): CloudOperation {
    val scope = rememberCoroutineScope()
    return remember(scope) { CloudOperation(scope) }
}

@Composable
internal fun SyaiDialog(title: Int, operation: CloudOperation, back: () -> Unit,
                        content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = back, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        AppScaffold(topBar = { AppTopBar(title = stringResource(title), onNavigateBack = back) }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                if (operation.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (operation.error != 0) Text(stringResource(operation.error),
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState().scrollsUnderTopBar()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
    }
}
