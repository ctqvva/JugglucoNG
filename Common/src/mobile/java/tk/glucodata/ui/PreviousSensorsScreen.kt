@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.HistorySync
import tk.glucodata.data.PreviousSensor
import tk.glucodata.data.PreviousSensors
import tk.glucodata.ui.components.AdaptiveButtonRow
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.StyledSwitch
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

@Composable
internal fun PreviousSensorsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val repository = remember { HistoryRepository(context.applicationContext) }
    val sensors by remember {
        repository.previousSensors().catch {
            snackbar.showSnackbar(context.getString(R.string.error))
            emit(emptyList())
        }
    }.collectAsStateWithLifecycle(initialValue = null)
    val hidden by PreviousSensors.hidden.collectAsStateWithLifecycle()
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<PreviousSensor?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun perform(failure: Int, action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snackbar.showSnackbar(context.getString(failure))
            } finally {
                busy = false
            }
        }
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val id = exporting
        exporting = null
        if (uri != null) perform(R.string.export_failed) {
            val sensor = checkNotNull(repository.previousSensors().first().find { it.id == id })
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                repository.exportPreviousSensor(sensor, it)
            }
        }
    }

    AppScaffold(
        topBar = { AppTopBar(stringResource(R.string.previous_sensors), onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val entries = sensors
        LazyColumn(
            state = rememberLazyListState().scrollsUnderTopBar(),
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (entries == null) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            } else if (entries.isEmpty()) {
                item { Text(stringResource(R.string.no_data_available), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else {
                items(entries, key = { it.id }) { sensor ->
                    PreviousSensorCard(
                        sensor, hidden.none { SensorIdentity.matches(it, sensor.id) }, !busy,
                        onVisibility = { PreviousSensors.setVisible(sensor, it) },
                        onExport = {
                            exporting = sensor.id
                            save.launch("sensor-history.csv")
                        },
                        onRemove = { removing = sensor },
                    )
                }
            }
        }
    }

    removing?.let { sensor ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.remove_sensor_history)) },
            text = { Text(stringResource(R.string.previous_sensor_delete_confirm, sensor.id)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        removing = null
                        perform(R.string.error) {
                            withContext(kotlinx.coroutines.NonCancellable) {
                                HistorySync.catchUpThen { repository.removePreviousSensor(sensor) }
                                PreviousSensors.setVisible(sensor, true)
                                UiRefreshBus.requestDataRefresh()
                            }
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { removing = null },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
internal fun PreviousSensorCard(
    sensor: PreviousSensor,
    visible: Boolean,
    enabled: Boolean,
    onVisibility: (Boolean) -> Unit,
    onExport: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val context = LocalContext.current
    val dates = remember(sensor, context) {
        DateUtils.formatDateRange(
            context, sensor.firstMs, sensor.lastMs,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH,
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.surfaceContainer,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(sensor.id, style = type.titleLarge)
            Text(dates, style = type.bodyMedium, color = colors.onSurfaceVariant)
            Text(stringResource(R.string.stats_metric_readings, sensor.readings), style = type.labelLarge)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(visible, enabled = enabled, role = Role.Switch, onValueChange = onVisibility),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.previous_sensor_visible), Modifier.weight(1f), style = type.bodyLarge)
                StyledSwitch(checked = visible, onCheckedChange = null, enabled = enabled)
            }
            AdaptiveButtonRow {
                FilledTonalButton(
                    onClick = onExport, enabled = enabled, shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(Symbols.DownloadFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.export))
                }
                TextButton(
                    onClick = onRemove, enabled = enabled, shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Icon(Symbols.DeleteFilled, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.remove_sensor_history))
                }
            }
        }
    }
}
