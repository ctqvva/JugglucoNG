@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import tk.glucodata.SensorVisuals
import tk.glucodata.ui.components.ConnectedButtonShapes
import tk.glucodata.ui.components.DeviceHeaderButtonDefaults
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

@Composable
internal fun PreviousSensorsScreen(onBack: () -> Unit, onHistory: (String) -> Unit) {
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
    val colorRevision by SensorVisuals.colorRevision.collectAsStateWithLifecycle()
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
                        onHistory = { onHistory(sensor.id) },
                        color = remember(sensor.id, colorRevision) { Color(SensorVisuals.colorArgb(sensor.id)) },
                        onColor = { argb ->
                            perform(R.string.error) {
                                SensorVisuals.setColorOverride(sensor.id, argb)
                                UiRefreshBus.requestDataRefresh()
                                tk.glucodata.Notify.scheduleDataChangedRefresh()
                            }
                        },
                    )
                }
            }
        }
    }

    removing?.let { sensor ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.remove_sensor_history)) },
            text = { Text(stringResource(R.string.previous_sensor_delete_confirm, tk.glucodata.SensorDisplayName.stripManagedPrefix(sensor.id))) },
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
    onHistory: () -> Unit,
    color: Color,
    onColor: (Int?) -> Unit,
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
    val identity by produceState<HistorySensorIdentity?>(null, sensor.id) {
        value = withContext(Dispatchers.IO) { historySensorIdentity(sensor.id) }
    }
    var pickingColor by remember { mutableStateOf(false) }
    if (pickingColor) {
        val pinned = remember(sensor.id) { SensorVisuals.colorOverrideArgb(sensor.id) }
        ExpressiveColorPickerDialog(
            title = stringResource(R.string.sensor_color_title),
            initialColor = color.toArgb(),
            showOpacity = false,
            onDismiss = { pickingColor = false },
            onReset = if (pinned == null) null else ({ onColor(null); pickingColor = false }),
            onConfirm = { onColor(it or 0xFF000000.toInt()); pickingColor = false },
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp)) {
            val compact = maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.2f
            val nameControl: @Composable (Modifier) -> Unit = { modifier ->
                SensorIdentityControl(
                    name = identity?.name ?: tk.glucodata.SensorDisplayName.stripManagedPrefix(sensor.id),
                    selected = visible, selectable = true, color = color,
                    selectionDescription = stringResource(R.string.previous_sensor_visible),
                    onToggle = { onVisibility(!visible) }, onPickColor = { pickingColor = true },
                    toggleEnabled = enabled, colorEnabled = enabled, animateSelection = true,
                    backdropColor = colors.surfaceContainerHigh, modifier = modifier,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SensorModelBadge(
                        identity?.badge ?: tk.glucodata.SensorBadge("", ""),
                        identity?.vendor ?: tk.glucodata.SensorVendor.UNKNOWN, color,
                    )
                    if (compact) Text(dates, Modifier.weight(1f), style = type.bodyMedium, color = colors.onSurfaceVariant)
                    else nameControl(Modifier.weight(1f))
                    val delete = stringResource(R.string.remove_sensor_history)
                    IconButtonTooltip(delete) {
                        FilledTonalIconButton(
                            onClick = onRemove, enabled = enabled,
                            modifier = Modifier.size(DeviceHeaderButtonDefaults.Width, DeviceHeaderButtonDefaults.Height),
                            shapes = IconButtonDefaults.shapes(shape = DeviceHeaderButtonDefaults.Shape),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = colors.surfaceContainer, contentColor = colors.error,
                            ),
                        ) { Icon(Symbols.DeleteFilled, delete) }
                    }
                }
                if (compact) nameControl(Modifier.fillMaxWidth())
                else Text(dates, Modifier.padding(horizontal = 4.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                PreviousSensorActions(sensor.readings, enabled, onExport, onHistory)
            }
        }
    }
}

@Composable
private fun PreviousSensorActions(count: Int, enabled: Boolean, onExport: () -> Unit, onHistory: () -> Unit) {
    val export = stringResource(R.string.export)
    val readings = stringResource(R.string.stats_metric_readings, count)
    val history = stringResource(R.string.historyname)
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        fun width(text: String) = with(density) { measurer.measure(text, style, softWrap = false).size.width.toDp() }
        val exportWidth = width(export) + 56.dp
        val showExport = exportWidth + 112.dp <= maxWidth
        val firstWidth = if (showExport) maxOf(exportWidth, maxWidth * 0.38f) else 56.dp
        val fullCount = width(readings) + 58.dp <= maxWidth - firstWidth
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            FilledTonalButton(
                onClick = onExport, enabled = enabled, modifier = Modifier.width(firstWidth),
                shapes = ButtonDefaults.shapes(ConnectedButtonShapes.Leading, ConnectedButtonShapes.LeadingPressed),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) {
                Icon(Symbols.DownloadFilled, if (showExport) null else export, Modifier.size(ButtonDefaults.IconSize))
                if (showExport) {
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(export)
                }
            }
            FilledTonalButton(
                onClick = onHistory, enabled = enabled,
                modifier = Modifier.weight(1f).semantics { contentDescription = "$history, $readings" },
                shapes = ButtonDefaults.shapes(ConnectedButtonShapes.Trailing, ConnectedButtonShapes.TrailingPressed),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) {
                Icon(Symbols.HistoryFilled, null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(if (fullCount) readings else java.text.NumberFormat.getIntegerInstance().format(count))
            }
        }
    }
}

@Composable
internal fun PreviousSensorHistory(
    dashboard: tk.glucodata.ui.viewmodel.DashboardViewModel,
    id: String,
    onBack: () -> Unit,
) {
    val points by remember(id, dashboard) { dashboard.previousSensorHistory(id) }
        .collectAsStateWithLifecycle(initialValue = null)
    val identity by produceState<HistorySensorIdentity?>(null, id) {
        value = withContext(Dispatchers.IO) { historySensorIdentity(id) }
    }
    val title = identity?.label ?: tk.glucodata.SensorDisplayName.stripManagedPrefix(id)
    val history = points?.second
    if (history.isNullOrEmpty()) {
        AppScaffold(topBar = { AppTopBar(title, onBack) }) { padding ->
            Box(Modifier.padding(padding).padding(16.dp)) {
                if (history == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Text(stringResource(R.string.no_data_available))
            }
        }
        return
    }
    val unit = checkNotNull(points).first
    val low by dashboard.graphLow.collectAsStateWithLifecycle()
    val high by dashboard.graphHigh.collectAsStateWithLifecycle()
    val targetLow by dashboard.targetLow.collectAsStateWithLifecycle()
    val targetHigh by dashboard.targetHigh.collectAsStateWithLifecycle()
    val preview by dashboard.previewWindowMode.collectAsStateWithLifecycle()
    val colors by dashboard.glucoseAppChartRangeColorsEnabled.collectAsStateWithLifecycle()
    val delta by dashboard.dashboardRowsShowDelta.collectAsStateWithLifecycle()
    val interval by dashboard.deltaIntervalMinutes.collectAsStateWithLifecycle()
    val calibrations by tk.glucodata.data.calibration.CalibrationManager.calibrations.collectAsStateWithLifecycle()
    val context = LocalContext.current
    HistoryBrowseScreen(
        glucoseHistory = history,
        selectionRevision = -1L,
        unit = unit,
        sensorId = id,
        viewMode = remember(id) { tk.glucodata.CurrentDisplaySource.resolveViewModeForSensor(id) },
        graphLow = low, graphHigh = high, targetLow = targetLow, targetHigh = targetHigh,
        graphSmoothingMinutes = remember { tk.glucodata.DataSmoothing.graphSmoothingMinutes(context) },
        evaluationSmoothingMinutes = remember { tk.glucodata.DataSmoothing.localSmoothingMinutes(context) },
        graphCollapseMinutes = remember { tk.glucodata.DataSmoothing.graphCollapseMinutes(context) },
        previewWindowMode = preview,
        calibrations = calibrations.filter { SensorIdentity.matches(it.sensorId, id) },
        title = title, onBack = onBack, chartRangeColors = colors,
        showRowDelta = delta, deltaIntervalMinutes = interval,
        showTransferActions = false, previousSensor = true,
    )
}
