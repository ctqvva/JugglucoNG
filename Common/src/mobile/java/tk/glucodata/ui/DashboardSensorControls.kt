package tk.glucodata.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.animateBounds
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import sh.calvin.reorderable.ReorderableColumn
import tk.glucodata.MultiSensorSelection
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVisuals
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.viewmodel.SensorViewModel

internal data class DashboardSensorControlsAnchor(
    val bounds: IntRect,
    val extendTowardEnd: Boolean,
    val shape: RoundedCornerShape,
    val containerColor: Color,
    val contentColor: Color
)

/** Extends the visible card in the dashboard's own layout layer, above the chart. */
@Composable
internal fun BoxScope.DashboardSensorControlsOverlay(
    anchor: () -> DashboardSensorControlsAnchor?,
    origin: () -> IntOffset,
    expanded: Boolean,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val expansion = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "SensorCardExpansion"
    )
    if (!expanded && expansion.value <= 0f) return

    val geometry = anchor() ?: return
    val root = origin()
    val fromLeft = geometry.extendTowardEnd == (LocalLayoutDirection.current == LayoutDirection.Ltr)
    BoxWithConstraints(Modifier.matchParentSize().zIndex(2f), contentAlignment = AbsoluteAlignment.TopLeft) {
        val density = LocalDensity.current
        val bounds = geometry.bounds
        val left = bounds.left - root.x
        val right = bounds.right - root.x
        val top = bounds.bottom - root.y
        val shoulder = 8.dp
        val widthPx = with(density) {
            val room = if (fromLeft) constraints.maxWidth - left else right
            maxOf(bounds.width, minOf(room - 12.dp.roundToPx(), 320.dp.roundToPx()))
        }
        val panelX = if (fromLeft) left else right - widthPx
        val availableHeight = with(density) { (constraints.maxHeight - top).coerceAtLeast(0).toDp() }
        val controlsShape = remember(bounds.width, fromLeft, density) {
            GenericShape { size, _ ->
                if (size.height > 0f) {
                    with(density) {
                        sensorCardOutline(size, bounds.width.toFloat(), 1f, 0f, 0f, shoulder.toPx(), 16.dp.toPx(), fromLeft)
                    }
                }
            }
        }
        if (expanded) {
            val closeLabel = stringResource(R.string.close)
            Box(
                Modifier.matchParentSize()
                    .clickable(interactionSource = null, indication = null, onClick = onDismiss)
                    .semantics { contentDescription = closeLabel }
            )
        }
        Box(
            Modifier.absoluteOffset { IntOffset(panelX, top) }
                .width(with(density) { widthPx.toDp() })
                .drawWithCache {
                    val header = Size(bounds.width.toFloat(), bounds.height.toFloat())
                    val collapsedOutline = geometry.shape.createOutline(header, layoutDirection, this)
                    val collapsedPath = Path().apply {
                        addOutline(collapsedOutline)
                        translate(Offset((left - panelX).toFloat(), -header.height))
                    }
                    val corners = (collapsedOutline as? Outline.Rounded)?.roundRect
                    val leftRadius = corners?.bottomLeftCornerRadius?.x ?: 0f
                    val rightRadius = corners?.bottomRightCornerRadius?.x ?: 0f
                    val innerRadius = if (fromLeft) rightRadius else leftRadius
                    val outerRadius = if (fromLeft) leftRadius else rightRadius
                    val shoulderPx = shoulder.toPx()
                    val radiusPx = 16.dp.toPx()
                    val outline = Path()
                    onDrawBehind {
                        val fraction = expansion.value.coerceIn(0f, 1f)
                        if (fraction > 0f && size.height > 0f) {
                            outline.sensorCardOutline(
                                size, header.width, fraction, innerRadius, outerRadius, shoulderPx, radiusPx, fromLeft
                            )
                            // The live header underneath already draws the collapsed portion,
                            // including the progress fill and the sensor readouts.
                            clipPath(collapsedPath, ClipOp.Difference) {
                                drawPath(outline, geometry.containerColor)
                            }
                        }
                    }
                }
                .clip(controlsShape)
                .heightIn(max = availableHeight)
                .pointerInput(Unit) { detectTapGestures {} }
        ) {
            CompositionLocalProvider(LocalContentColor provides geometry.contentColor) {
                Box(
                    Modifier.fillMaxWidth()
                        .graphicsLayer {
                            // Bring in the whole control group once its surface can hold it.
                            val rise = shoulder.toPx()
                            val remaining = size.height * (1f - expansion.value.coerceIn(0f, 1f))
                            translationY = -remaining.coerceAtMost(rise)
                            alpha = (1f - remaining / rise).coerceIn(0f, 1f)
                        }
                        .padding(top = if (widthPx > bounds.width) shoulder else 0.dp)
                        .verticalScroll(rememberScrollState())
                ) { content() }
            }
        }
    }
}

/** Extends the card's lower outline before widening its shoulder below the glucose card. */
private fun Path.sensorCardOutline(
    size: Size,
    headerWidth: Float,
    fraction: Float,
    innerRadius: Float,
    outerRadius: Float,
    clearance: Float,
    corner: Float,
    fromLeft: Boolean
) {
    val right = size.width
    val bottom = size.height * fraction
    val stem = (right - headerWidth).coerceAtLeast(0f)
    val shoulderStart = minOf(maxOf(innerRadius, corner) + clearance, size.height / 3f)
    val spread = ((bottom - shoulderStart) / (size.height - shoulderStart)).coerceIn(0f, 1f)
    val wing = stem * spread
    val left = stem - wing
    val shoulder = minOf(clearance, bottom / 3f, wing)
    val inside = minOf(shoulder, wing / 2f)
    val outside = minOf(corner, wing - inside, (bottom - shoulder) / 3f)
    val top = -maxOf(innerRadius, outerRadius)
    val leftCorner = lerp(innerRadius, corner, fraction)
        .coerceAtMost(if (wing > 0f) bottom - shoulder - outside else headerWidth / 2f)
    val rightCorner = lerp(outerRadius, corner, fraction).coerceAtMost(headerWidth / 2f)
    // Control point distance for a cubic approximation of a quarter circle.
    val arc = 0.5522848f
    fun x(value: Float) = if (fromLeft) right - value else value

    rewind()
    moveTo(x(stem), top)
    lineTo(x(right), top)
    lineTo(x(right), bottom - rightCorner)
    cubicTo(
        x(right), bottom - rightCorner * (1f - arc),
        x(right - rightCorner * (1f - arc)), bottom,
        x(right - rightCorner), bottom
    )
    lineTo(x(left + leftCorner), bottom)
    cubicTo(
        x(left + leftCorner * (1f - arc)), bottom,
        x(left), bottom - leftCorner * (1f - arc),
        x(left), bottom - leftCorner
    )
    if (wing > 0f) {
        lineTo(x(left), shoulder + outside)
        quadraticTo(x(left), shoulder, x(left + outside), shoulder)
        lineTo(x(stem - inside), shoulder)
        quadraticTo(x(stem), shoulder, x(stem), shoulder - inside)
    }
    close()
}

@Composable
internal fun DashboardSensorControls(
    availableIds: List<String>,
    viewModel: SensorViewModel = viewModel()
) {
    val sensors by viewModel.sensors.collectAsStateWithLifecycle()
    val colorRevision by SensorVisuals.colorRevision.collectAsStateWithLifecycle()
    val orderRevision by MultiSensorSelection.dashboardOrderRevision.collectAsStateWithLifecycle()
    val selectionRevision by MultiSensorSelection.revision.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        viewModel.startPolling()
        onDispose { viewModel.stopPolling() }
    }

    val visible = remember(availableIds, sensors, colorRevision, orderRevision, selectionRevision) {
        val selected = MultiSensorSelection.selectedAvailable(availableIds, SensorIdentity.resolveMainSensor())
        val colors = SensorVisuals.distinctColorArgbMap(availableIds)
        MultiSensorSelection.dashboardOrder(availableIds, selected).map { serial ->
            val sensor = sensors.firstOrNull { SensorIdentity.matches(it.serial, serial) }
            DashboardSensorChoice(
                serial = serial,
                name = sensor?.displayName?.ifBlank { serial } ?: serial,
                shown = selected.any { SensorIdentity.matches(it, serial) },
                colorArgb = colors.entries.firstOrNull { SensorIdentity.matches(it.key, serial) }?.value
                    ?: SensorVisuals.colorArgb(serial),
                customColor = SensorVisuals.colorOverrideArgb(serial) != null
            )
        }
    }
    DashboardSensorControlsContent(
        visible,
        onReorder = { serial, target ->
            if (!RestrictedMode.current().locked) viewModel.moveDashboardSensor(serial, target, availableIds)
        },
        onToggle = { serial ->
            if (!RestrictedMode.current().locked) viewModel.toggleDashboardSensor(serial, availableIds)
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
        val target = currentOrder.getOrNull(to) ?: return
        if (source.serial == target.serial) return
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
                        val canMoveUp = index > 0
                        val canMoveDown = index < visible.lastIndex
                        val canDrag = visible.size > 1
                        val actions = buildList {
                            if (canMoveUp) add(CustomAccessibilityAction(moveUp) { move(index, index - 1); true })
                            if (canMoveDown) add(CustomAccessibilityAction(moveDown) { move(index, index + 1); true })
                        }
                        DashboardSensorControlRow(
                            sensor = sensor,
                            canToggle = !sensor.shown || shown.size > 1,
                            onToggle = onToggle,
                            onColorClick = onColorClick,
                            showTwoMoveSlots = visible.size > 2,
                            onMoveUp = if (canMoveUp) ({ move(index, index - 1) }) else null,
                            onMoveDown = if (canMoveDown) ({ move(index, index + 1) }) else null,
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DashboardSensorControlRow(
    sensor: DashboardSensorChoice,
    canToggle: Boolean,
    onToggle: (String) -> Unit,
    onColorClick: (String) -> Unit,
    showTwoMoveSlots: Boolean,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    dragHandle: Modifier? = null,
    modifier: Modifier = Modifier
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(dragHandle ?: Modifier, verticalAlignment = Alignment.CenterVertically) {
            if (onMoveUp != null) {
                IconButton(onClick = onMoveUp, shapes = IconButtonDefaults.shapes()) {
                    Icon(Symbols.ArrowUpwardFilled, stringResource(R.string.food_move_up), Modifier.size(18.dp))
                }
            } else if (showTwoMoveSlots) {
                Box(Modifier.size(48.dp))
            }
            if (onMoveDown != null) {
                IconButton(onClick = onMoveDown, shapes = IconButtonDefaults.shapes()) {
                    Icon(Symbols.ArrowDownwardFilled, stringResource(R.string.food_move_down), Modifier.size(18.dp))
                }
            } else if (showTwoMoveSlots) {
                Box(Modifier.size(48.dp))
            }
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
