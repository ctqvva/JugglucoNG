package tk.glucodata.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import tk.glucodata.R
import tk.glucodata.share.ican.FollowerFriends
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.cardShape
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

@Composable
fun ICanHealthCloudFollowersScreen(navController: NavController) {
    val model: ICanHealthCloudFollowersViewModel = viewModel()
    val state by model.state.collectAsStateWithLifecycle()
    ICanHealthCloudFollowersContent(
        state = state,
        onBack = { navController.popBackStack() },
        actions = ICanFollowerActions(
            refresh = model::refresh,
            email = model::emailChanged,
            phone = model::phoneChanged,
            areaCode = model::areaCodeChanged,
            name = model::nameChanged,
            invite = model::invite,
            remove = model::remove,
        ),
    )
}

internal class ICanFollowerActions(
    val refresh: () -> Unit = {},
    val email: (String) -> Unit = {},
    val phone: (String) -> Unit = {},
    val areaCode: (String) -> Unit = {},
    val name: (String) -> Unit = {},
    val invite: () -> Unit = {},
    val remove: (String) -> Unit = {},
)

@Composable
internal fun ICanHealthCloudFollowersContent(
    state: ICanHealthCloudFollowersUiState,
    onBack: () -> Unit = {},
    actions: ICanFollowerActions = ICanFollowerActions(),
) {
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    val loadingLabel = stringResource(R.string.ican_health_followers_loading)
    AppScaffold(contentWindowInsets = WindowInsets(0.dp), topBar = {
        AppTopBar(
            title = stringResource(R.string.ican_health_followers_title),
            onNavigateBack = onBack,
            actions = {
                IconButtonTooltip(stringResource(R.string.refresh)) {
                    IconButton(
                        onClick = actions.refresh,
                        enabled = !state.blocked,
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(Symbols.RefreshFilled, stringResource(R.string.refresh))
                    }
                }
            },
        )
    }) { padding ->
        LazyColumn(
            state = rememberLazyListState().scrollsUnderTopBar(),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .testTag("ican-followers-list"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "invite") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionLabel(
                        text = stringResource(R.string.ican_health_invite_follower),
                        topPadding = 0.dp,
                    )
                    OutlinedTextField(
                        value = state.email,
                        onValueChange = actions.email,
                        label = { Text(stringResource(R.string.ican_health_follower_email)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !state.blocked,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Email,
                            autoCorrectEnabled = false,
                        ),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = state.areaCode,
                            onValueChange = actions.areaCode,
                            label = { Text(stringResource(R.string.ican_health_area_code)) },
                            modifier = Modifier.width(112.dp),
                            singleLine = true,
                            enabled = !state.blocked,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        )
                        OutlinedTextField(
                            value = state.phone,
                            onValueChange = actions.phone,
                            label = { Text(stringResource(R.string.ican_health_follower_phone)) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            enabled = !state.blocked,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        )
                    }
                    OutlinedTextField(
                        value = state.name,
                        onValueChange = actions.name,
                        label = { Text(stringResource(R.string.ican_health_follower_name)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !state.blocked,
                    )
                    Button(
                        onClick = actions.invite,
                        enabled = state.canInvite,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .testTag("ican-invite"),
                    ) {
                        if (state.operation == ICanFollowerOperation.INVITE) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        } else {
                            Icon(Symbols.PersonAddFilled, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.ican_health_send_invite))
                    }
                    state.notice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    state.error?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            item(key = "followers-title") {
                SectionLabel(text = stringResource(R.string.ican_health_followers))
            }

            if (state.loading) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(48.dp)
                                .semantics { contentDescription = loadingLabel },
                        )
                    }
                }
            } else if (state.loadFailed && state.followers.isEmpty()) {
                item(key = "retry") {
                    FilledTonalButton(
                        onClick = actions.refresh,
                        enabled = !state.blocked,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    ) {
                        Text(stringResource(R.string.clone_history_try_again))
                    }
                }
            } else if (state.followers.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(R.string.ican_health_followers_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                itemsIndexed(
                    state.followers,
                    key = { index, follower -> follower.id.ifBlank { "ican-follower-$index" } },
                ) { _, follower ->
                    FollowerCard(
                        follower = follower,
                        removing = state.operation == ICanFollowerOperation.REMOVE &&
                            state.removalId == follower.id,
                        enabled = !state.blocked,
                        onRemove = { removeId = follower.id },
                    )
                }
            }
        }
    }

    val removing = state.followers.find { it.id == removeId }
    if (removing != null) {
        AlertDialog(
            onDismissRequest = { removeId = null },
            modifier = Modifier.testTag("ican-follower-remove-confirm"),
            title = { Text(stringResource(R.string.ican_health_remove_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.ican_health_remove_confirm_message,
                        followerLabel(removing),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        removeId = null
                        actions.remove(removing.id)
                    },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.ican_health_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { removeId = null }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun FollowerCard(
    follower: FollowerFriends,
    removing: Boolean,
    enabled: Boolean,
    onRemove: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ican-follower-${follower.id}"),
        shape = cardShape(CardPosition.SINGLE, radius = 16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconTile(icon = Symbols.PersonFilled, tint = MaterialTheme.colorScheme.tertiary)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(followerLabel(follower), style = MaterialTheme.typography.titleMedium)
                val contact = followerContact(follower)
                if (contact.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = contact,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val status = follower.status.ifBlank {
                    follower.followerStatusName.ifBlank { follower.followerStatus }
                }
                if (status.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.ican_health_follower_status, status),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButtonTooltip(stringResource(R.string.ican_health_remove)) {
                IconButton(
                    onClick = onRemove,
                    enabled = enabled && !removing,
                    shapes = IconButtonDefaults.shapes(),
                ) {
                    if (removing) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Symbols.DeleteFilled, stringResource(R.string.ican_health_remove))
                    }
                }
            }
        }
    }
}

private fun followerLabel(follower: FollowerFriends): String =
    follower.sharerName.ifBlank {
        follower.email.ifBlank { follower.phone.ifBlank { follower.id } }
    }

private fun followerContact(follower: FollowerFriends): String {
    val phone = listOf(follower.phoneAreaCode, follower.phone)
        .filter { it.isNotBlank() }
        .joinToString(" ")
    return listOf(follower.email, phone)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" · ")
}
