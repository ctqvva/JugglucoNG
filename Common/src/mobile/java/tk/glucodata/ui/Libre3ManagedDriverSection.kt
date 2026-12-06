package tk.glucodata.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.LibreViewAccountState
import tk.glucodata.R
import tk.glucodata.drivers.libre3.Libre3IdentityProvisioning
import tk.glucodata.drivers.libre3.Libre3IdentitySource
import tk.glucodata.drivers.libre3.Libre3ManagedNfc
import tk.glucodata.drivers.libre3.Libre3Persistence
import tk.glucodata.drivers.libre3.Libre3ReceiverId
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.ExpandableSettingsCard
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.symbols.Symbols

@Composable
internal fun Libre3ManagedDriverSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var showCredentials by rememberSaveable { mutableStateOf(false) }
    var showCustomSource by rememberSaveable { mutableStateOf(false) }
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    var customSource by remember { mutableStateOf(Libre3Persistence.customIdentitySource(context)) }
    val buildSource = remember { Libre3Persistence.buildIdentitySource }
    val source = customSource ?: buildSource

    var labels by remember { mutableStateOf<List<String>?>(null) }
    var selectedVersion by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        val (version, installedLabels) = withContext(Dispatchers.IO) {
            val identities = Libre3Persistence.loadIdentities(context)
            val version = Libre3Persistence.selectedIdentityVersion(context)
            version to identities.map { identity -> version?.let { identity.label.removePrefix("$it/") } ?: identity.label }
        }
        selectedVersion = version
        labels = installedLabels
    }

    var useAccountReceiver by remember {
        mutableStateOf(Libre3Persistence.getReceiverSource(context) == Libre3Persistence.RECEIVER_FROM_LIBREVIEW_ACCOUNT)
    }
    var receiver by remember { mutableStateOf<Long?>(null) }
    var receiverSaveFailed by remember { mutableStateOf(false) }
    val accountRevision by LibreViewAccountState.revision.collectAsStateWithLifecycle()
    LaunchedEffect(useAccountReceiver, reload, if (useAccountReceiver) accountRevision else 0L) {
        val result = withContext(Dispatchers.IO) { runCatching { Libre3ManagedNfc.receiverId(context) } }
        receiver = result.getOrNull()
        receiverSaveFailed = result.isFailure
    }
    val receiverSubtitle = when (val id = receiver) {
        null -> if (receiverSaveFailed) stringResource(R.string.libre3_managed_receiver_save_failed)
            else stringResource(R.string.loading_data)
        0L -> stringResource(R.string.libre3_managed_receiver_none)
        else -> stringResource(
            if (useAccountReceiver) R.string.libre3_managed_receiver_desc else R.string.libre3_managed_receiver_own,
            Libre3ReceiverId.toWireHex(id),
        )
    }

    fun changeCredentials(action: () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(action) }
            result.onSuccess { message ->
                if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }.onFailure {
                val message = context.getString(R.string.libre3_managed_identity_import_failed, it.message ?: it.javaClass.simpleName)
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
            reload++
            busy = false
        }
    }

    fun download(sourceToUse: Libre3IdentitySource) {
        val revision = Libre3Persistence.credentialRevision(context)
        changeCredentials {
            val count = Libre3Persistence.provisionIdentities(context, sourceToUse, revision).size
            context.getString(R.string.libre3_managed_identity_imported, count)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val revision = Libre3Persistence.credentialRevision(context)
        changeCredentials {
            val bytes = context.contentResolver.openInputStream(uri)?.use { Libre3IdentityProvisioning.readBounded(it) }
                ?: error(context.getString(R.string.unable_to_open_source_file))
            val count = Libre3Persistence.importIdentities(context, bytes, revision).size
            context.getString(R.string.libre3_managed_identity_imported, count)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SettingsSwitchItem(
            searchAnchor = SettingsSearchAnchors.forRow(R.string.libre3_managed_receiver_account),
            title = stringResource(R.string.libre3_managed_receiver_account),
            subtitle = receiverSubtitle,
            checked = useAccountReceiver,
            onCheckedChange = {
                useAccountReceiver = it
                receiver = null
                receiverSaveFailed = false
                Libre3Persistence.setReceiverSource(
                    context,
                    if (it) Libre3Persistence.RECEIVER_FROM_LIBREVIEW_ACCOUNT else Libre3Persistence.RECEIVER_OWN,
                )
            },
            icon = Symbols.KeyFilled,
            iconTint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(R.string.libre3_managed_receiver_help),
            modifier = Modifier.padding(start = 68.dp, end = 16.dp, top = 4.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (receiverSaveFailed) {
            TextButton(
                onClick = { reload++ },
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding,
            ) { Text(stringResource(R.string.ottai_retry)) }
        }
    }

    val installedLabels = labels
    val installed = !installedLabels.isNullOrEmpty()
    ExpandableSettingsCard(
        title = stringResource(R.string.libre3_managed_credentials),
        summary = stringResource(when {
            installedLabels == null || busy -> R.string.loading_data
            installed -> R.string.libre3_managed_identity_ready
            else -> R.string.libre3_managed_identity_none
        }),
        icon = if (installed) Symbols.VerifiedUserFilled else Symbols.ShieldFilled,
        expanded = showCredentials,
        onExpandedChange = { showCredentials = it },
        position = CardPosition.SINGLE,
        iconTint = MaterialTheme.colorScheme.secondary,
    ) {
        Text(
            text = stringResource(R.string.libre3_managed_identity_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!installedLabels.isNullOrEmpty()) {
            Text(
                text = stringResource(R.string.libre3_managed_identity_list, selectedVersion.orEmpty(), installedLabels.joinToString()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column {
            if (source != null) {
                TextButton(
                    onClick = { download(source) },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Icon(Symbols.DownloadFilled, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.libre3_managed_identity_download))
                }
            }
            TextButton(
                onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding,
            ) {
                Icon(Symbols.FolderOpenFilled, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.libre3_managed_identity_import))
            }
            TextButton(
                onClick = { showCustomSource = true },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding,
            ) {
                Icon(Symbols.TuneFilled, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.libre3_managed_source_title))
            }
            if (installed) {
                TextButton(
                    onClick = { confirmRemove = true },
                    enabled = !busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Icon(Symbols.DeleteFilled, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.libre3_managed_identity_remove))
                }
            }
        }
    }

    if (showCustomSource) {
        Libre3IdentitySourceDialog(
            customSource = customSource,
            effectiveSource = source,
            onDismiss = { showCustomSource = false },
            onSave = {
                Libre3Persistence.setCustomIdentitySource(context, it)
                customSource = it
                showCustomSource = false
                if (it != null) download(it)
            },
        )
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            icon = { Icon(Symbols.DeleteFilled, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(stringResource(R.string.libre3_managed_remove_title)) },
            text = { Text(stringResource(R.string.libre3_managed_remove_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        changeCredentials {
                            Libre3Persistence.clearIdentities(context)
                            null
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.libre3_managed_identity_remove)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRemove = false },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun Libre3IdentitySourceDialog(
    customSource: Libre3IdentitySource?,
    effectiveSource: Libre3IdentitySource?,
    onDismiss: () -> Unit,
    onSave: (Libre3IdentitySource?) -> Unit,
) {
    var url by rememberSaveable { mutableStateOf(customSource?.urls?.firstOrNull().orEmpty()) }
    var digest by rememberSaveable { mutableStateOf(customSource?.sha256.orEmpty()) }
    var showError by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.libre3_managed_source_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (effectiveSource != null) {
                    Text(
                        stringResource(
                            R.string.libre3_managed_identity_source,
                            effectiveSource.version,
                            effectiveSource.sha256.take(12),
                            effectiveSource.urls.mapNotNull { runCatching { java.net.URL(it).host }.getOrNull() }.joinToString(),
                        ),
                    )
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        showError = false
                    },
                    label = { Text(stringResource(R.string.libre3_managed_source_url)) },
                    singleLine = true,
                    isError = showError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = digest,
                    onValueChange = {
                        digest = it
                        showError = false
                    },
                    label = { Text(stringResource(R.string.libre3_managed_source_digest)) },
                    singleLine = true,
                    isError = showError,
                    supportingText = if (showError) {
                        { Text(stringResource(R.string.libre3_managed_source_invalid)) }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (customSource != null) {
                    TextButton(
                        onClick = { onSave(null) },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.TextButtonContentPadding,
                    ) { Text(stringResource(R.string.app_updates_source_reset)) }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val source = Libre3IdentitySource.custom(url.trim(), digest.trim())
                    if (source == null) showError = true else onSave(source)
                },
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding,
            ) { Text(stringResource(R.string.libre3_managed_source_save)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding,
            ) { Text(stringResource(R.string.cancel)) }
        },
    )
}
