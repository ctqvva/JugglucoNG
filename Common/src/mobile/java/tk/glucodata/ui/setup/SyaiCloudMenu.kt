package tk.glucodata.ui.setup

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.ui.restricted.rememberFullModeGuard
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.scrollsUnderTopBar

private enum class CloudPage(val title: Int) {
    INVITATIONS(R.string.syai_invitations),
    REPORTS(R.string.syai_reports),
    HISTORY(R.string.syai_history),
}

@Composable
internal fun SyaiCloudMenu(bound: OttaiCloudClient.DeviceSummary?, enabled: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val fullModeGuard = rememberFullModeGuard()
    val owner = remember { OttaiCloudClient.syaiAccount(context) }
    var page by remember { mutableStateOf<CloudPage?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.syai_cloud), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(8.dp))
        if (owner == null) Text(stringResource(R.string.syai_sign_in))
        else CloudPage.entries.forEach { item ->
            SettingsItem(title = stringResource(item.title), onClick = if (enabled) ({ fullModeGuard { page = item } }) else null)
        }
    }
    if (owner == null) return
    when (page) {
        CloudPage.INVITATIONS -> SyaiInvitations(owner) { page = null }
        CloudPage.REPORTS -> SyaiReportList(owner) { page = null }
        CloudPage.HISTORY -> SyaiSensorHistory(owner, bound) { page = null }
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
