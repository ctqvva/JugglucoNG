package tk.glucodata.ui

import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.animateBounds
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LookaheadScope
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
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.viewmodel.SensorViewModel

/** The controls stay below the sensor card and overlay the chart. */
@Composable
internal fun DashboardSensorControlsOverlay(
    anchor: IntRect,
    expanded: Boolean,
    extendTowardEnd: Boolean,
    containerColor: Color,
    contentColor: Color,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = expanded
    if (!expanded && !transition.currentState && transition.isIdle) return

    val density = LocalDensity.current
    val windowSize = LocalWindowInfo.current.containerSize
    val fromLeft = extendTowardEnd == (LocalLayoutDirection.current == LayoutDirection.Ltr)
    val gap = with(density) { 8.dp.roundToPx() }
    val (width, availableHeight) = with(density) {
        val edge = 12.dp.roundToPx()
        val room = if (fromLeft) windowSize.width - anchor.left else anchor.right
        minOf((room - edge).coerceAtLeast(anchor.width), 320.dp.roundToPx()).toDp() to
            (windowSize.height - anchor.bottom - gap - edge).coerceAtLeast(0).toDp()
    }
    val position = remember(extendTowardEnd, gap) { SensorControlsPosition(extendTowardEnd, gap) }
    val properties = if (expanded) {
        PopupProperties(focusable = true)
    } else {
        PopupProperties(flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    Popup(position, onDismissRequest = onDismiss, properties = properties) {
        AnimatedVisibility(
            visibleState = transition,
            enter = fadeIn(ExpressiveMotion.defaultEffects()) +
                slideInVertically(ExpressiveMotion.defaultSpatial()) { gap },
            exit = fadeOut(ExpressiveMotion.fastEffects()) +
                slideOutVertically(ExpressiveMotion.fastSpatial()) { gap }
        ) {
            Surface(
                modifier = Modifier.width(width),
                shape = MaterialTheme.shapes.large,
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

private class SensorControlsPosition(
    private val extendTowardEnd: Boolean,
    private val gap: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val fromLeft = extendTowardEnd == (layoutDirection == LayoutDirection.Ltr)
        val left = if (fromLeft) anchorBounds.left else anchorBounds.right - popupContentSize.width
        return IntOffset(left, anchorBounds.bottom + gap)
    }
}

@Composable
internal fun DashboardSensorControls(
    availableIds: List<String>,
    status: String?,
    viewModel: SensorViewModel = viewModel()
) {
    val sensors by viewModel.sensors.collectAsStateWithLifecycle()
    val colorRevision by SensorVisuals.colorRevision.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        viewModel.startPolling()
        onDispose { viewModel.stopPolling() }
    }

    val visible = remember(availableIds, sensors, colorRevision) {
        val colors = SensorVisuals.distinctColorArgbMap(sensors.map { it.serial })
        sensors.filter { sensor -> availableIds.any { SensorIdentity.matches(it, sensor.serial) } }
            .map { sensor ->
                DashboardSensorChoice(
                    serial = sensor.serial,
                    name = sensor.displayName.ifBlank { sensor.serial },
                    shown = sensor.isSelectedForDisplay,
                    colorArgb = colors.entries.firstOrNull { SensorIdentity.matches(it.key, sensor.serial) }?.value
                        ?: SensorVisuals.colorArgb(sensor.serial),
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
    val currentOrder by rememberUpdatedState(visible)
    var colorSensorId by remember { mutableStateOf<String?>(null) }
    val view = LocalView.current
    val moveUp = stringResource(R.string.food_move_up)
    val moveDown = stringResource(R.string.food_move_down)
    fun move(from: Int, to: Int) {
        val source = currentOrder.getOrNull(from) ?: return
        val target = currentOrder.getOrNull(to)?.takeIf { it.shown }
            ?: currentOrder.lastOrNull { it.shown } ?: return
        if (!source.shown || source.serial == target.serial) return
        onReorder(source.serial, target.serial)
    }

    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val onColorClick: (String) -> Unit = { colorSensorId = it }
        if (visible.isEmpty()) {
            Text(stringResource(R.string.loading_data), style = MaterialTheme.typography.bodyMedium)
        }
        LookaheadScope {
            ReorderableColumn(
                list = visible,
                onSettle = ::move,
                onMove = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) },
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) { index, sensor, dragging ->
                key(sensor.serial) {
                    ReorderableItem {
                        val shownIndex = shown.indexOfFirst { it.serial == sensor.serial }
                        val canDrag = sensor.shown && shown.size > 1
                        val actions = buildList {
                            if (canDrag && shownIndex > 0) add(CustomAccessibilityAction(moveUp) {
                                move(index, visible.indexOf(shown[shownIndex - 1])); true
                            })
                            if (canDrag && shownIndex < shown.lastIndex) add(CustomAccessibilityAction(moveDown) {
                                move(index, visible.indexOf(shown[shownIndex + 1])); true
                            })
                        }
                        DashboardSensorControlRow(
                            sensor = sensor,
                            canToggle = !sensor.shown || shown.size > 1,
                            onToggle = onToggle,
                            onColorClick = onColorClick,
                            dragHandle = if (canDrag) Modifier.draggableHandle(
                                onDragStarted = { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                            ).semantics {
                                contentDescription = sensor.name
                                customActions = actions
                            } else null,
                            modifier = if (dragging) Modifier else Modifier.animateBounds(
                                lookaheadScope = this@LookaheadScope,
                                boundsTransform = BoundsTransform { _, _ -> ExpressiveMotion.defaultSpatial() }
                            )
                        )
                    }
                }
            }
        }
        if (!status.isNullOrBlank()) {
            Text(status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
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
    modifier: Modifier = Modifier
) {
    val handleAlpha by animateFloatAsState(
        if (dragHandle != null) 1f else 0f, ExpressiveMotion.defaultEffects(), label = "SensorDragHandle"
    )
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box((dragHandle ?: Modifier).size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                Symbols.DragHandleFilled, contentDescription = null,
                modifier = Modifier.size(20.dp).graphicsLayer { alpha = handleAlpha }
            )
        }
        SensorIdentityControl(
            name = sensor.name,
            selected = sensor.shown,
            selectable = true,
            toggleEnabled = canToggle,
            animateSelection = true,
            color = Color(sensor.colorArgb),
            onToggle = { onToggle(sensor.serial) },
            onPickColor = { onColorClick(sensor.serial) },
            modifier = Modifier.weight(1f)
        )
    }
}
