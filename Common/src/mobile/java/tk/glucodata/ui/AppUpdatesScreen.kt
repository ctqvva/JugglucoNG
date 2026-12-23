@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui

import androidx.compose.material3.ButtonDefaults
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import tk.glucodata.BuildConfig
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.update.AppUpdateController
import tk.glucodata.update.AppUpdateUiState
import tk.glucodata.update.UpdateAutoCheckPolicy
import tk.glucodata.update.UpdateEligibility
import tk.glucodata.update.UpdateError
import tk.glucodata.update.UpdateSource
import tk.glucodata.update.UpdateStage
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.rememberDisplayDurationDays

/**
 * "App updates" — the detail screen behind the Data management entry.
 *
 * Ordered by how often each part is touched, not by narrative: version facts read at the top,
 * the status card and its one action in the middle where a thumb lands, preferences at the
 * bottom. Nothing on this screen happens without a tap.
 */
@Composable
fun AppUpdatesScreen(navController: NavController) {
    val context = LocalContext.current
    val state by AppUpdateController.state.collectAsStateWithLifecycle()
    var showSourceDialog by remember { mutableStateOf(false) }
    var showIntervalDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { AppUpdateController.initialize(context) }

    AppScaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.app_updates_title),
                onNavigateBack = { navController.popBackStack() },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (!state.supported) {
                Spacer(Modifier.height(8.dp))
                UnsupportedCard(state)
                SectionLabel(stringResource(R.string.app_updates_section_versions))
                InstalledVersionRow(CardPosition.SINGLE)
                return@Column
            }

//            // --- Versions -------------------------------------------------------------
//            SectionLabel(stringResource(R.string.app_updates_section_versions), topPadding = 12.dp)

            InstalledVersionRow(CardPosition.TOP)
            SettingsItem(
                title = stringResource(R.string.app_updates_latest_title),
                subtitle = state.available?.let { update ->
                    stringResource(
                        R.string.app_updates_latest_value,
                        update.versionName,
                        Formatter.formatShortFileSize(context, update.artifact.sizeBytes)
                    )
                } ?: stringResource(R.string.app_updates_latest_none),
                icon = Symbols.NewReleasesFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM
            )

            // --- Status and the action ------------------------------------------------
            // The card only appears when there is something to act on. "You're on the latest
            // version" does not need a container of its own — it is a caption under the button
            // that produced it, not a surface competing with the rest of the screen.
            val hasStatusCard = state.error != null ||
                state.available != null ||
                state.stage != UpdateStage.IDLE

            Spacer(Modifier.height(24.dp))

            if (hasStatusCard) {
                AppUpdateStatusCard(state = state, host = AppUpdateCardHost.SETTINGS)
                Spacer(Modifier.height(12.dp))
            }

            Spacer(Modifier.height(16.dp))

            CheckForUpdatesButton(
                checking = state.checking,
                // Downloading or installing is the primary action while a card offers it; the
                // check drops to the quieter treatment rather than competing with it.
                emphasised = !hasStatusCard,
                onClick = { AppUpdateController.checkNow(context) }
            )

            if (!hasStatusCard && !state.checking && state.lastCheckAtMillis > 0L) {
                Spacer(Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.app_updates_up_to_date_title) +
                        " · " + stringResource(R.string.app_updates_last_checked, state.lastCheckedLabel()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, start = 16.dp, end = 16.dp)
                )
            }
            Spacer(Modifier.height(16.dp))
//            // --- Preferences ---------------------------------------------------------
//            SectionLabel(stringResource(R.string.app_updates_section_preferences))

            SettingsSwitchItem(
                title = stringResource(R.string.app_updates_auto_title),
                searchAnchor = SettingsSearchAnchors.forRow(R.string.app_updates_auto_title),
                subtitle = stringResource(R.string.app_updates_auto_desc),
                checked = state.autoCheckEnabled,
                icon = Symbols.NotificationsActiveFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.TOP,
                onCheckedChange = { AppUpdateController.setAutoCheckEnabled(context, it) }
            )
            SettingsItem(
                title = stringResource(R.string.interval),
                subtitle = rememberDisplayDurationDays(state.autoCheckIntervalHours / 24),
                searchAnchor = SettingsSearchAnchors.forRow(R.string.interval),
                icon = Symbols.ScheduleFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.MIDDLE,
                onClick = { showIntervalDialog = true },
            )
            SettingsItem(
                title = stringResource(R.string.app_updates_source_title),
                searchAnchor = SettingsSearchAnchors.forRow(R.string.app_updates_source_title),
                subtitle = state.updateSource,
                icon = Symbols.LinkFilled,
                iconTint = MaterialTheme.colorScheme.secondary,
                position = CardPosition.BOTTOM,
                onClick = { showSourceDialog = true }
            )

            val notes = state.available?.notes?.trim().orEmpty()
            if (notes.isNotEmpty()) {
                SectionLabel(stringResource(R.string.app_updates_notes_title))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        text = notes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }

    if (showIntervalDialog) {
        AlertDialog(
            onDismissRequest = { showIntervalDialog = false },
            title = { Text(stringResource(R.string.interval)) },
            text = {
                Column(Modifier.selectableGroup()) {
                    UpdateAutoCheckPolicy.INTERVAL_HOURS.forEach { hours ->
                        val selected = state.autoCheckIntervalHours == hours
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected = selected, role = Role.RadioButton, onClick = {
                                    AppUpdateController.setAutoCheckIntervalHours(context, hours)
                                    showIntervalDialog = false
                                }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(16.dp))
                            Text(rememberDisplayDurationDays(hours / 24))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showIntervalDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showSourceDialog) {
        UpdateSourceDialog(
            current = state.updateSource,
            isDefault = state.isDefaultUpdateSource,
            onSave = {
                AppUpdateController.setUpdateSource(context, it)
                showSourceDialog = false
            },
            onDismiss = { showSourceDialog = false }
        )
    }
}

/**
 * The screen's action, in the same shape as every other full-width action in this app
 * (Nightscout's "Test connection" / "Send now"): 56 dp tall, icon, 10 dp, label. An action is a
 * button — rendering it as a settings row makes it look like a destination and gives it a
 * chevron's worth of affordance instead of a button's.
 */
@Composable
private fun CheckForUpdatesButton(
    checking: Boolean,
    emphasised: Boolean,
    onClick: () -> Unit
) {
    val modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = 56.dp)
    val content: @Composable RowScope.() -> Unit = {
        if (checking) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.app_updates_state_checking))
        } else {
            Icon(Symbols.RefreshFilled, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.app_updates_action_check))
        }
    }
    if (emphasised) {
        Button(onClick = onClick, enabled = !checking, modifier = modifier, content = content, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.ContentPadding)
    } else {
        OutlinedButton(onClick = onClick, enabled = !checking, modifier = modifier, content = content, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.ContentPadding)
    }
}

@Composable
private fun UnsupportedCard(state: AppUpdateUiState) {
    val context = LocalContext.current
    when (state.blocker) {
        UpdateEligibility.Blocker.MANAGED_BY_STORE -> {
            val installer = remember(context) {
                UpdateEligibility.installerPackage(context).orEmpty()
            }
            AppUpdateCard(
                accent = MaterialTheme.colorScheme.secondary,
                title = stringResource(R.string.app_updates_unsupported_store_title),
                body = stringResource(R.string.app_updates_unsupported_store_body, installer),
                icon = Symbols.StorefrontFilled
            )
        }

        else -> AppUpdateCard(
            accent = MaterialTheme.colorScheme.secondary,
            title = stringResource(R.string.app_updates_unsupported_debug_title),
            body = stringResource(R.string.app_updates_unsupported_debug_body),
            icon = Symbols.DeveloperModeFilled
        )
    }
}

@Composable
private fun InstalledVersionRow(position: CardPosition) {
    SettingsItem(
        title = stringResource(R.string.app_updates_installed_title),
        subtitle = stringResource(
            R.string.app_updates_installed_value,
            BuildConfig.BASE_VERSION_NAME,
            BuildConfig.VERSION_CODE
        ),
        icon = Symbols.SmartphoneFilled,
        iconTint = MaterialTheme.colorScheme.secondary,
        position = position
    )
}

/** Lets a fork or mirror be followed instead of the default project. */
@Composable
private fun UpdateSourceDialog(
    current: String,
    isDefault: Boolean,
    onSave: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(current) { mutableStateOf(current) }
    val valid = UpdateSource.isValid(text)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.app_updates_source_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    isError = text.isNotBlank() && !valid,
                    supportingText = {
                        Text(
                            if (text.isNotBlank() && !valid) {
                                stringResource(R.string.app_updates_source_invalid)
                            } else {
                                stringResource(R.string.app_updates_source_help)
                            }
                        )
                    },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = ImeAction.Done
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                if (!isDefault) {
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = { onSave(null) }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                        Text(stringResource(R.string.app_updates_source_reset))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onSave(text) }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                Text(stringResource(R.string.app_updates_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun AppUpdateUiState.lastCheckedLabel(): String =
    if (lastCheckAtMillis > 0L) {
        DateUtils.getRelativeTimeSpanString(
            lastCheckAtMillis,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS
        ).toString()
    } else {
        stringResource(R.string.app_updates_never_checked)
    }
