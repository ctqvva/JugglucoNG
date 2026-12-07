package tk.glucodata.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import tk.glucodata.R
import tk.glucodata.ui.components.AccountPasswordField
import tk.glucodata.ui.components.AdaptiveTrailingRow
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

@Composable
fun ICanHealthCloudSettingsScreen(navController: NavController) {
    val model: ICanHealthCloudViewModel = viewModel()
    val state by model.state.collectAsStateWithLifecycle()
    ICanHealthCloudSettingsContent(
        state = state,
        onBack = { navController.popBackStack() },
        onAccount = model::accountChanged,
        onPassword = model::passwordChanged,
        onSignIn = model::signIn,
        onSignOut = model::signOut,
        onEnabled = model::setEnabled,
        onSyncNow = model::syncNow,
        onFollowers = { navController.navigate("settings/ican-health/followers") },
    )
}

@Composable
internal fun ICanHealthCloudSettingsContent(
    state: ICanHealthCloudUiState,
    onBack: () -> Unit = {},
    onAccount: (String) -> Unit = {},
    onPassword: (String) -> Unit = {},
    onSignIn: () -> Unit = {},
    onSignOut: () -> Unit = {},
    onEnabled: (Boolean) -> Unit = {},
    onSyncNow: () -> Unit = {},
    onFollowers: () -> Unit = {},
) {
    AppScaffold(contentWindowInsets = WindowInsets(0.dp), topBar = {
        AppTopBar(
            title = stringResource(R.string.ican_health_settings_title),
            onNavigateBack = onBack,
        )
    }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(horizontal = 16.dp)
                .padding(top = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            MasterSwitchCard(
                title = stringResource(R.string.ican_health_title),
                subtitle = stringResource(R.string.ican_health_active_desc),
                checked = state.enabled,
                onCheckedChange = onEnabled,
                icon = Symbols.CloudUploadFilled,
                enabled = state.signedIn && !state.busy,
            )

            if (state.signedIn) {
                SignedInAccount(state, onSignOut)
            }

            UploadStatusCard(state, onSyncNow)

            state.error?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            state.notice?.let { notice ->
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (!state.signedIn) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SectionLabel(
                        text = stringResource(R.string.ican_health_section_account),
                        topPadding = 0.dp,
                    )
                    OutlinedTextField(
                        value = state.account,
                        onValueChange = onAccount,
                        label = { Text(stringResource(R.string.ican_health_account)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !state.busy,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Email,
                            autoCorrectEnabled = false,
                        ),
                    )
                    AccountPasswordField(
                        value = state.password,
                        onValueChange = onPassword,
                        enabled = !state.busy,
                        onDone = onSignIn,
                    )
                    Button(
                        onClick = onSignIn,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                        enabled = state.canSignIn,
                    ) {
                        if (state.busy) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            stringResource(
                                if (state.busy) R.string.ican_health_signing_in else R.string.ican_health_sign_in,
                            ),
                        )
                    }
                }
            } else {
                SettingsItem(
                    title = stringResource(R.string.ican_health_manage_followers),
                    subtitle = stringResource(R.string.ican_health_manage_followers_desc),
                    icon = Symbols.GroupFilled,
                    onClick = onFollowers,
                )
            }
        }
    }
}

@Composable
private fun SignedInAccount(state: ICanHealthCloudUiState, onSignOut: () -> Unit) {
    AdaptiveTrailingRow(
        modifier = Modifier.fillMaxWidth(),
        trailingContent = {
            OutlinedButton(
                onClick = onSignOut,
                shapes = ButtonDefaults.shapes(),
                enabled = !state.busy,
            ) {
                Text(stringResource(R.string.ican_health_sign_out))
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(icon = Symbols.AccountCircleFilled, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(state.account, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.ican_health_logged_in),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun UploadStatusCard(state: ICanHealthCloudUiState, onSyncNow: () -> Unit) {
    val timestamp = if (state.lastSyncMs > 0L) {
        DateFormat.getDateTimeInstance(
            DateFormat.SHORT, DateFormat.SHORT, Locale.getDefault(),
        ).format(Date(state.lastSyncMs))
    } else {
        ""
    }
    val pending = stringResource(R.string.ican_health_status_pending, state.pending)
    val lastUpload = if (timestamp.isNotEmpty()) {
        stringResource(R.string.ican_health_last_sync, timestamp)
    } else {
        ""
    }
    val status = when {
        !state.signedIn -> stringResource(R.string.ican_health_status_auth_required)
        !state.enabled -> stringResource(R.string.ican_health_status_paused)
        state.pending > 0 -> pending
        lastUpload.isNotEmpty() -> lastUpload
        else -> stringResource(R.string.ican_health_status_never)
    }
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.ican_health_status_title),
                style = MaterialTheme.typography.titleMediumEmphasized,
            )
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (state.signedIn && state.pending > 0 && status != pending) {
                Text(
                    text = pending,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (lastUpload.isNotEmpty() && status != lastUpload) {
                Text(
                    text = lastUpload,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.lastError.isNotBlank()) {
                Text(
                    text = stringResource(R.string.ican_health_status_error, state.lastError),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (state.signedIn && state.enabled) {
                Spacer(Modifier.height(8.dp))
                FilledTonalButton(
                    onClick = onSyncNow,
                    enabled = !state.busy && !state.syncing && state.pending > 0,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 56.dp),
                ) {
                    if (state.syncing) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.ican_health_sync_now))
                }
            }
        }
    }
}
