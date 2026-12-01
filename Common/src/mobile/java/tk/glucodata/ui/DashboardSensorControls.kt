package tk.glucodata.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import sh.calvin.reorderable.ReorderableColumn
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVisuals
import tk.glucodata.UiRefreshBus
import tk.glucodata.ui.components.AdaptiveTrailingRow
import tk.glucodata.ui.components.StyledSwitch
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.viewmodel.SensorViewModel

@Composable
internal fun DashboardSensorControls(
    availableIds: List<String>,
    status: String?,
    onOpenSensors: () -> Unit,
    viewModel: SensorViewModel = viewModel()
) {
    val sensors by viewModel.sensors.collectAsStateWithLifecycle()
    val sensorRefresh by UiRefreshBus.revision.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        viewModel.startPolling()
        onDispose { viewModel.stopPolling() }
    }

    val visible = remember(availableIds, sensors, sensorRefresh) {
        sensors.filter { sensor -> availableIds.any { SensorIdentity.matches(it, sensor.serial) } }
            .map { sensor ->
                DashboardSensorChoice(
                    serial = sensor.serial,
                    name = sensor.displayName.ifBlank { sensor.serial },
                    shown = sensor.isSelectedForDisplay,
                    colorArgb = sensor.assignedColorArgb,
                    customColor = SensorVisuals.colorOverrideArgb(sensor.serial) != null
                )
            }
    }
    DashboardSensorControlsContent(
        visible, status, onOpenSensors,
        onReorder = { serial, target ->
            if (!RestrictedMode.current().locked) viewModel.moveDisplaySensor(serial, target)
        },
        onToggle = { serial ->
            if (!RestrictedMode.current().locked) viewModel.toggleDisplaySelection(serial)
        },
        onColorChange = { serial, argb ->
            if (!RestrictedMode.current().locked) viewModel.setSensorColor(serial, argb)
        }
    )
}

internal data class DashboardSensorChoice(
    val serial: String,
    val name: String,
    val shown: Boolean,
    val colorArgb: Int,
    val customColor: Boolean = false
)

@Composable
internal fun DashboardSensorControlsContent(
    visible: List<DashboardSensorChoice>,
    status: String?,
    onOpenSensors: () -> Unit,
    onReorder: (String, String) -> Unit,
    onToggle: (String) -> Unit,
    onColorChange: (String, Int?) -> Unit
) {
    val shown = visible.filter { it.shown }
    val currentOrder by rememberUpdatedState(shown)
    var colorSensorId by remember { mutableStateOf<String?>(null) }
    val view = LocalView.current
    val moveUp = stringResource(R.string.food_move_up)
    val moveDown = stringResource(R.string.food_move_down)
    fun move(from: Int, to: Int) {
        val source = currentOrder.getOrNull(from) ?: return
        val target = currentOrder.getOrNull(to) ?: return
        onReorder(source.serial, target.serial)
    }

    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.sensors_title),
                style = MaterialTheme.typography.titleMediumEmphasized,
                modifier = Modifier.weight(1f).semantics { heading() }
            )
            IconButton(onClick = onOpenSensors, shapes = IconButtonDefaults.shapes()) {
                Icon(Symbols.OpenInNewFilled, stringResource(R.string.sensors_title))
            }
        }
        if (!status.isNullOrBlank()) {
            Text(status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 8.dp))
        }
        val onColorClick: (String) -> Unit = { colorSensorId = it }
        if (visible.isEmpty()) {
            Text(stringResource(R.string.loading_data), style = MaterialTheme.typography.bodyMedium)
        }
        ReorderableColumn(
            list = shown,
            onSettle = ::move,
            onMove = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) },
            verticalArrangement = Arrangement.Top
        ) { index, sensor, _ ->
            key(sensor.serial) {
                ReorderableItem {
                    val actions = buildList {
                        if (index > 0) add(CustomAccessibilityAction(moveUp) { move(index, index - 1); true })
                        if (index < shown.lastIndex) add(CustomAccessibilityAction(moveDown) { move(index, index + 1); true })
                    }
                    DashboardSensorControlRow(
                        sensor = sensor,
                        canToggle = shown.size > 1,
                        onToggle = onToggle,
                        onColorClick = onColorClick,
                        dragHandle = if (shown.size > 1) {
                            Modifier.draggableHandle(
                                onDragStarted = { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                            ).semantics {
                                contentDescription = sensor.name
                                customActions = actions
                            }
                        } else null
                    )
                }
            }
        }
        visible.filterNot { it.shown }.forEach { sensor ->
            key(sensor.serial) {
                DashboardSensorControlRow(sensor, canToggle = shown.isNotEmpty(), onToggle, onColorClick)
            }
        }
    }
    visible.firstOrNull { it.serial == colorSensorId }?.let { sensor ->
        ExpressiveColorPickerDialog(
            title = stringResource(R.string.sensor_color_title),
            initialColor = sensor.colorArgb,
            showOpacity = false,
            onDismiss = { colorSensorId = null },
            onReset = if (!sensor.customColor) null else {
                {
                    onColorChange(sensor.serial, null)
                    colorSensorId = null
                }
            },
            onConfirm = {
                onColorChange(sensor.serial, it or 0xFF000000.toInt())
                colorSensorId = null
            }
        )
    }
}

@Composable
private fun DashboardSensorControlRow(
    sensor: DashboardSensorChoice,
    canToggle: Boolean,
    onToggle: (String) -> Unit,
    onColorClick: (String) -> Unit,
    dragHandle: Modifier? = null
) {
    Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AdaptiveTrailingRow(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (dragHandle != null) {
                        Box(dragHandle.size(48.dp), contentAlignment = Alignment.Center) {
                            Icon(Symbols.DragHandleFilled, contentDescription = null)
                        }
                    }
                    IconButton(onClick = { onColorClick(sensor.serial) }, shapes = IconButtonDefaults.shapes()) {
                        Icon(Symbols.PaletteFilled, stringResource(R.string.sensor_color_title), tint = Color(sensor.colorArgb))
                    }
                    StyledSwitch(
                        checked = sensor.shown,
                        onCheckedChange = { onToggle(sensor.serial) },
                        enabled = canToggle,
                        modifier = Modifier.semantics { contentDescription = sensor.name }
                    )
                }
            }
        ) {
            Text(sensor.name, style = MaterialTheme.typography.labelLarge)
        }
    }
}
