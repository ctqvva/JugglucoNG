package tk.glucodata.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import sh.calvin.reorderable.ReorderableColumn
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVisuals
import tk.glucodata.UiRefreshBus
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.viewmodel.SensorViewModel

/** Replaces the sensor card with the close target and opens its controls over the chart. */
@Composable
internal fun DashboardSensorControlsOverlay(
    anchor: IntRect,
    anchorShape: RoundedCornerShape,
    extendTowardEnd: Boolean,
    containerColor: Color,
    contentColor: Color,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val windowSize = LocalWindowInfo.current.containerSize
    val fromLeft = extendTowardEnd == (LocalLayoutDirection.current == LayoutDirection.Ltr)
    val (width, availableHeight) = with(density) {
        val edge = 12.dp.roundToPx()
        val room = if (fromLeft) windowSize.width - anchor.left else anchor.right
        val widthPx = maxOf(anchor.width, minOf(room - edge, 320.dp.roundToPx()))
        widthPx.toDp() to (windowSize.height - anchor.bottom - edge).coerceAtLeast(0).toDp()
    }
    val closeWidth = with(density) { anchor.width.toDp() }
    val closeHeight = with(density) { anchor.height.toDp() }
    val zero = CornerSize(0.dp)
    val round = MaterialTheme.shapes.large
    val bodyShape = if (extendTowardEnd) round.copy(topStart = zero) else round.copy(topEnd = zero)
    val position = remember(extendTowardEnd) { SensorControlsPosition(extendTowardEnd) }
    val dismiss by rememberUpdatedState(onDismiss)

    Popup(position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        val opening = remember { MutableTransitionState(false).apply { targetState = true } }
        Column(Modifier.width(width)) {
            Box(Modifier.fillMaxWidth().height(closeHeight)) {
                // This empty part of the popup is still over the glucose card.
                Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { dismiss() } })
                Surface(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(if (extendTowardEnd) Alignment.CenterStart else Alignment.CenterEnd)
                        .size(closeWidth, closeHeight),
                    shape = anchorShape.copy(bottomStart = zero, bottomEnd = zero),
                    color = containerColor,
                    contentColor = contentColor
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Symbols.CloseFilled, stringResource(R.string.close), modifier = Modifier.size(24.dp))
                    }
                }
            }
            AnimatedVisibility(
                visibleState = opening,
                enter = expandVertically(ExpressiveMotion.defaultSpatial(), expandFrom = Alignment.Top)
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = bodyShape,
                    color = containerColor,
                    contentColor = contentColor
                ) {
                    Box(Modifier.heightIn(max = availableHeight).verticalScroll(rememberScrollState())) {
                        content()
                    }
                }
            }
        }
    }
}

private class SensorControlsPosition(private val extendTowardEnd: Boolean) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val fromLeft = extendTowardEnd == (layoutDirection == LayoutDirection.Ltr)
        val left = if (fromLeft) anchorBounds.left else anchorBounds.right - popupContentSize.width
        return IntOffset(left, anchorBounds.top)
    }
}

@Composable
internal fun DashboardSensorControls(
    availableIds: List<String>,
    status: String?,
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
        visible, status,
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

    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
            verticalArrangement = Arrangement.spacedBy(4.dp)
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
                DashboardSensorControlRow(
                    sensor, canToggle = shown.isNotEmpty(), onToggle, onColorClick,
                    reserveDragHandle = shown.size > 1
                )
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
    dragHandle: Modifier? = null,
    reserveDragHandle: Boolean = dragHandle != null
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (reserveDragHandle) {
            Box(
                (dragHandle ?: Modifier).size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                if (dragHandle != null) {
                    Icon(Symbols.DragHandleFilled, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        }
        SensorIdentityControl(
            name = sensor.name,
            selected = sensor.shown,
            selectable = true,
            toggleEnabled = canToggle,
            color = Color(sensor.colorArgb),
            onToggle = { onToggle(sensor.serial) },
            onPickColor = { onColorClick(sensor.serial) },
            modifier = Modifier.weight(1f)
        )
    }
}
