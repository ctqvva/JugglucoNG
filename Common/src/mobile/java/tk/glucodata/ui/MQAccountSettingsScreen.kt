@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui

import tk.glucodata.ui.components.AdaptiveButtonRow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.drivers.mq.MQAuthCredentials
import tk.glucodata.drivers.mq.MQCloudClient
import tk.glucodata.drivers.mq.MQRegistry
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols

@Composable
fun MQAccountSettingsScreen(navController: NavController) {
    MQAccountSettingsContent(
        onBack = { navController.popBackStack() },
        onNavigateToFollower = { navController.navigate("settings/mq-follower") },
    )
}

@Composable
fun MQAccountSettingsContent(
    onBack: () -> Unit,
    onNavigateToFollower: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialAccountState = remember { MQRegistry.loadAccountState(context) }

    var phone by rememberSaveable { mutableStateOf(initialAccountState.phone) }
    var password by rememberSaveable { mutableStateOf(initialAccountState.password) }
    var apiBaseUrl by rememberSaveable { mutableStateOf(initialAccountState.apiBaseUrl) }
    var cloudSyncEnabled by rememberSaveable {
        mutableStateOf(MQRegistry.isCloudSyncEnabled(context))
    }
    var authToken by rememberSaveable { mutableStateOf(initialAccountState.authToken.orEmpty()) }
    var statusText by rememberSaveable { mutableStateOf("") }
    var busyAction by remember { mutableStateOf<String?>(null) }
    val followerEnabled = MQRegistry.isFollowerEnabled(context)
    val followerAccount = remember { MQRegistry.loadFollowerAccount(context) }

    val hasCredentials = phone.isNotBlank() && password.isNotBlank()
    val hasAuthToken = authToken.isNotBlank()
    val isBusy = busyAction != null

    val signInLabel = stringResource(R.string.mq_account_sign_in_action)
    val checkSessionLabel = stringResource(R.string.mq_account_check_session_action)
    val signOutLabel = stringResource(R.string.mq_account_sign_out_action)

    fun persistAccountState() {
        MQRegistry.saveAccountState(
            context = context,
            phone = phone,
            password = password,
            apiBaseUrl = apiBaseUrl,
        )
        MQRegistry.saveCloudSyncEnabled(context, cloudSyncEnabled)
        authToken = MQRegistry.loadAccountState(context).authToken.orEmpty()
    }

    fun setResultMessage(message: String?, fallbackRes: Int) {
        statusText = message?.takeIf { it.isNotBlank() } ?: context.getString(fallbackRes)
    }

    suspend fun runCloudAction(actionLabel: String, block: suspend () -> Unit) {
        busyAction = actionLabel
        try {
            persistAccountState()
            block()
        } finally {
            busyAction = null
        }
    }

    DisposableEffect(Unit) {
        onDispose { persistAccountState() }
    }

    AppScaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.mq_account_title),
                onNavigateBack = onBack,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            AccountStatusCard(
                hasAuthToken = hasAuthToken,
                hasCredentials = hasCredentials,
                phone = phone,
                cloudSyncEnabled = cloudSyncEnabled,
                followerEnabled = followerEnabled,
                followerAccount = followerAccount,
                busyAction = busyAction,
                statusText = statusText,
            )

            // ---- Account credentials ----
            SectionLabel(
                text = stringResource(R.string.mq_account_section_credentials),
                topPadding = 0.dp,
            )

            MQAccountFields(
                phone = phone,
                onPhoneChange = { phone = it },
                password = password,
                onPasswordChange = { password = it },
                apiBaseUrl = apiBaseUrl,
                onApiBaseUrlChange = { apiBaseUrl = it },
                supportingText = stringResource(R.string.mq_account_desc),
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    scope.launch {
                        runCloudAction(signInLabel) {
                            val result = withContext(Dispatchers.IO) {
                                MQCloudClient.signInWithPassword(
                                    context = context,
                                    credentials = MQAuthCredentials(
                                        account = phone.trim(),
                                        password = password,
                                    ),
                                )
                            }
                            if (result.success) {
                                MQRegistry.saveAuthToken(context, result.token)
                                authToken = result.token.orEmpty()
                            }
                            setResultMessage(result.message, R.string.mq_account_sign_in_action)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = hasCredentials && !isBusy,
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.ContentPadding,
            ) {
                Text(signInLabel)
            }

            // ---- Session actions (only when signed in / have credentials) ----
            if (hasAuthToken || hasCredentials) {
                SectionLabel(
                    text = stringResource(R.string.mq_account_section_session),
                    topPadding = 8.dp,
                )
                AdaptiveButtonRow(
                    modifier = Modifier.fillMaxWidth(),
                    spacing = 12.dp,
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCloudAction(checkSessionLabel) {
                                    val result = withContext(Dispatchers.IO) {
                                        MQCloudClient.checkToken(
                                            context = context,
                                            authToken = authToken,
                                        )
                                    }
                                    setResultMessage(
                                        result.message,
                                        if (result.isValid) {
                                            R.string.mq_account_session_valid
                                        } else {
                                            R.string.mq_account_session_invalid
                                        },
                                    )
                                }
                            }
                        },
                        enabled = hasAuthToken && !isBusy,
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                    ) { Text(checkSessionLabel) }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCloudAction(signOutLabel) {
                                    val result = withContext(Dispatchers.IO) {
                                        if (hasAuthToken && phone.isNotBlank()) {
                                            MQCloudClient.logout(
                                                context = context,
                                                phone = phone.trim(),
                                                authToken = authToken,
                                            )
                                        } else {
                                            tk.glucodata.drivers.mq.MQCloudActionResult(success = true)
                                        }
                                    }
                                    MQRegistry.clearAuthToken(context)
                                    authToken = ""
                                    setResultMessage(result.message, R.string.mq_account_sign_out_action)
                                }
                            }
                        },
                        enabled = (hasAuthToken || hasCredentials) && !isBusy,
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding,
                    ) { Text(signOutLabel) }
                }
            }

            // ---- Cloud sync ----
            SectionLabel(
                text = stringResource(R.string.mq_account_section_sync),
                topPadding = 8.dp,
            )

            MasterSwitchCard(
                title = stringResource(R.string.mq_sync_title),
                subtitle = stringResource(R.string.mq_sync_desc),
                checked = cloudSyncEnabled,
                onCheckedChange = { enabled ->
                    cloudSyncEnabled = enabled
                    MQRegistry.saveCloudSyncEnabled(context, enabled)
                },
                icon = Symbols.CloudFilled,
            )

            // ---- Followers (link to follower screen) ----
            SectionLabel(
                text = stringResource(R.string.mq_account_section_followers),
                topPadding = 8.dp,
            )

            val followerSubtitle = when {
                followerEnabled && followerAccount.isNotBlank() ->
                    stringResource(R.string.mq_followers_summary_following, followerAccount)
                followerEnabled -> stringResource(R.string.mq_follower_enabled_summary)
                else -> stringResource(R.string.mq_follower_settings_subtitle)
            }
            SettingsItem(
                title = stringResource(R.string.mq_follower_settings_title),
                subtitle = followerSubtitle,
                icon = Symbols.PeopleAltFilled,
                iconTint = MaterialTheme.colorScheme.primary,
                position = CardPosition.SINGLE,
                onClick = onNavigateToFollower,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AccountStatusCard(
    hasAuthToken: Boolean,
    hasCredentials: Boolean,
    phone: String,
    cloudSyncEnabled: Boolean,
    followerEnabled: Boolean,
    followerAccount: String,
    busyAction: String?,
    statusText: String,
) {
    val visuals = when {
        hasAuthToken -> StatusVisuals(
            icon = Symbols.CheckCircleFilled,
            summaryRes = R.string.mq_account_status_signed_in,
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        hasCredentials -> StatusVisuals(
            icon = Symbols.CloudFilled,
            summaryRes = R.string.mq_account_status_saved,
            container = MaterialTheme.colorScheme.secondaryContainer,
            content = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        else -> StatusVisuals(
            icon = Symbols.Error,
            summaryRes = R.string.mq_account_status_missing,
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
        )
    }

    val secondary = buildList {
        phone.trim().takeIf { it.isNotEmpty() }?.let(::add)
        add(
            if (cloudSyncEnabled) stringResource(R.string.mq_sync_enabled_summary)
            else stringResource(R.string.mq_sync_disabled_summary)
        )
        add(
            if (followerEnabled) {
                if (followerAccount.isNotBlank()) {
                    stringResource(R.string.mq_followers_summary_following, followerAccount)
                } else stringResource(R.string.mq_follower_enabled_summary)
            } else stringResource(R.string.mq_follower_disabled_summary)
        )
    }.joinToString(" · ")

    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = visuals.container),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = visuals.icon,
                contentDescription = null,
                tint = visuals.content,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(visuals.summaryRes),
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = visuals.content,
                )
                Text(
                    text = secondary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = visuals.content.copy(alpha = 0.78f),
                )
                if (busyAction != null) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = visuals.content,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = busyAction,
                            style = MaterialTheme.typography.bodySmall,
                            color = visuals.content.copy(alpha = 0.78f),
                        )
                    }
                } else if (statusText.isNotBlank()) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = visuals.content.copy(alpha = 0.78f),
                    )
                }
            }
        }
    }
}

private data class StatusVisuals(
    val icon: ImageVector,
    val summaryRes: Int,
    val container: androidx.compose.ui.graphics.Color,
    val content: androidx.compose.ui.graphics.Color,
)
