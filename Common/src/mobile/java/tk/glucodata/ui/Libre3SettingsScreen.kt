package tk.glucodata.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.drivers.libre3.Libre3Persistence
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar

/** Only local pairings make the driver relevant in general Settings. The wizard also opens it for setup. */
@Composable
internal fun rememberLibre3SettingsAvailable(context: Context): Boolean {
    val prefs = remember(context) { context.getSharedPreferences(Libre3Persistence.PREFS_NAME, Context.MODE_PRIVATE) }
    var available by remember(prefs) { mutableStateOf(Libre3Persistence.hasPairedSensors(context)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            available = Libre3Persistence.hasPairedSensors(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        available = Libre3Persistence.hasPairedSensors(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return available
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
