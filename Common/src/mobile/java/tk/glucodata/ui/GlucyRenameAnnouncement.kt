package tk.glucodata.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.brand.GlucyRenameAnnouncement

/** Returns a dismissal action while the one-time upgrade notice is eligible. */
@Composable
internal fun rememberGlucyRenameAnnouncement(): (() -> Unit)? {
    val context = LocalContext.current.applicationContext
    var visible by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context) {
        visible = withContext(Dispatchers.IO) { GlucyRenameAnnouncement.shouldShow(context) }
    }
    if (!visible) return null
    return {
        GlucyRenameAnnouncement.dismiss(context)
        visible = false
    }
}

@Composable
internal fun DashboardGlucyRenameAnnouncement(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    AppUpdateCard(
        accent = MaterialTheme.colorScheme.primary,
        title = stringResource(R.string.glucy_rename_title),
        body = stringResource(R.string.glucy_rename_body),
        modifier = modifier,
        onDismiss = onDismiss,
        elevated = true,
    ) {
        AppUpdateTextAction(label = "glucy.org", onClick = {
            runCatching { uriHandler.openUri("https://glucy.org/") }
        })
        AppUpdateFilledAction(stringResource(R.string.ok), MaterialTheme.colorScheme.primary, onDismiss)
    }
}
