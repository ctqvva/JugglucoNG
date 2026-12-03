package tk.glucodata.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tk.glucodata.R
import tk.glucodata.drivers.libre3.Libre3Persistence
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar

/** Only local pairings make the driver relevant in general Settings. The wizard also opens it for setup. */
@Composable
internal fun rememberLibre3SettingsAvailable(context: Context): Boolean {
    val pairedSensors = remember(context) { Libre3Persistence.observePairedSensors(context) }
    val initiallyPaired = remember(context) { Libre3Persistence.hasPairedSensors(context) }
    return pairedSensors.collectAsStateWithLifecycle(initialValue = initiallyPaired).value
}

@Composable
fun Libre3SettingsScreen(onBack: () -> Unit) {
    AppScaffold(topBar = {
        AppTopBar(title = stringResource(R.string.libre3_managed_title), onNavigateBack = onBack)
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Libre3ManagedDriverSection()
        }
    }
}
