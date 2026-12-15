package tk.glucodata.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.animateBounds
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import sh.calvin.reorderable.ReorderableColumn
import tk.glucodata.MultiSensorSelection
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVisuals
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.util.readableOn
import tk.glucodata.ui.viewmodel.SensorViewModel

internal data class DashboardSensorControlsAnchor(
    val bounds: IntRect,
    val extendTowardEnd: Boolean,
    val containerColor: Color,
    val contentColor: Color
)

// Use the original top-anchored expansion spring for both the card edge and its body.
@Composable
internal fun rememberSensorCardExpansion(expanded: Boolean): State<Float> = animateFloatAsState(
    targetValue = if (expanded) 1f else 0f,
    animationSpec = ExpressiveMotion.defaultSpatial(),
    label = "SensorCardExpansion"
)

// Finish the corner transition before the body reaches the shared edge.
private const val SensorCardJoinPhase = 0.18f

internal fun sensorCardBottomCornerScale(progress: Float): Float =
    (1f - progress / SensorCardJoinPhase).coerceIn(0f, 1f)

private fun sensorControlsHeightFraction(progress: Float): Float =
    ((progress - SensorCardJoinPhase) / (1f - SensorCardJoinPhase)).coerceIn(0f, 1f)

/** Extends the visible card in the dashboard's own layout layer, above the chart. */
@Composable
internal fun BoxScope.DashboardSensorControlsOverlay(
    anchor: () -> DashboardSensorControlsAnchor?,
    origin: () -> IntOffset,
    expanded: Boolean,
    expansion: State<Float>,
    onDismiss: () -> Unit,
    content: @Composable (State<Float>, Color) -> Unit
) {
    if (!expanded && expansion.value <= 0f) return

    val geometry = anchor() ?: return
    val currentAnchor by rememberUpdatedState(anchor)
    val fromLeft = geometry.extendTowardEnd == (LocalLayoutDirection.current == LayoutDirection.Ltr)
    val shoulder = 8.dp
    var bodyHeight by remember { mutableIntStateOf(0) }
    val revealBottom = remember(expansion) {
        derivedStateOf {
            val fraction = sensorControlsHeightFraction(expansion.value)
            // Once open, scrolling can show partial rows at the viewport edge.
            if (fraction == 1f) Float.POSITIVE_INFINITY
            else (currentAnchor()?.bounds?.bottom ?: 0) + bodyHeight * fraction
        }
    }

    Box(Modifier.matchParentSize().zIndex(2f)) {
        if (expanded) {
            val closeLabel = stringResource(R.string.close)
            Box(
                Modifier.matchParentSize()
                    .clickable(interactionSource = null, indication = null, onClick = onDismiss)
                    .semantics { contentDescription = closeLabel }
            )
        }
        // Both the position and the joining contour read the live card geometry in their
        // respective phases. The expanding body's composition does not own the seam.
        Layout(
            modifier = Modifier.matchParentSize(),
            content = {
                Box(
                    Modifier.graphicsLayer {
                        val headerWidth = currentAnchor()?.bounds?.width?.toFloat() ?: size.width
                        val shoulderPx = shoulder.toPx()
                        val radiusPx = 16.dp.toPx()
                        shape = GenericShape { size, _ ->
                            sensorControlsOutline(size, headerWidth, shoulderPx, radiusPx, fromLeft)
                        }
                        clip = true
                    }.drawWithCache {
                        val shoulderPx = shoulder.toPx()
                        val radiusPx = 16.dp.toPx()
                        val outline = Path()
                        onDrawBehind {
                            val live = currentAnchor() ?: return@onDrawBehind
                            val height = size.height * sensorControlsHeightFraction(expansion.value)
                            if (height > 0f) {
                                outline.sensorControlsOutline(
                                    Size(size.width, height), live.bounds.width.toFloat(), shoulderPx, radiusPx, fromLeft
                                )
                                drawPath(outline, live.containerColor)
                            }
                        }
                    }
                        .onSizeChanged { bodyHeight = it.height }
                        .pointerInput(Unit) { detectTapGestures {} }
                ) {
                    CompositionLocalProvider(LocalContentColor provides geometry.contentColor) {
                        Box(
                            Modifier.fillMaxWidth()
                                .layout { measurable, constraints ->
                                    val stemWidth = currentAnchor()?.bounds?.width ?: constraints.maxWidth
                                    val offset = if (constraints.maxWidth > stemWidth) shoulder.roundToPx() else 0
                                    val content = measurable.measure(constraints.offset(vertical = -offset))
                                    layout(content.width, constraints.constrainHeight(content.height + offset)) {
                                        content.place(0, offset)
                                    }
                                }
                                .verticalScroll(rememberScrollState())
                        ) { content(revealBottom, geometry.containerColor) }
                    }
                }
            }
        ) { measurables, constraints ->
            val bounds = currentAnchor()?.bounds ?: geometry.bounds
            val root = origin()
            val left = bounds.left - root.x
            val right = bounds.right - root.x
            val top = bounds.bottom - root.y
            val room = if (fromLeft) constraints.maxWidth - left else right
            val width = maxOf(bounds.width, minOf(room - 12.dp.roundToPx(), 320.dp.roundToPx()))
            val height = (constraints.maxHeight - top).coerceIn(0, constraints.maxHeight)
            val panel = measurables.single().measure(Constraints(minWidth = width, maxWidth = width, maxHeight = height))
            layout(constraints.maxWidth, constraints.maxHeight) {
                panel.place(if (fromLeft) left else right - width, top)
            }
        }
    }
}

/** Keeps the wing below the shared edge and rounds the bottom throughout the reveal. */
private fun Path.sensorControlsOutline(
    size: Size,
    headerWidth: Float,
    clearance: Float,
    corner: Float,
    fromLeft: Boolean
) {
    val width = size.width
    val height = size.height
    val stem = (width - headerWidth).coerceAtLeast(0f)
    val shoulder = if (stem > 0f) minOf(clearance, height) else 0f
    val radius = minOf(corner, width / 2f, (height - shoulder) / 2f)
    val outside = minOf(radius, stem / 2f)
    val inside = minOf(shoulder, stem - outside, radius)
    fun x(value: Float) = if (fromLeft) width - value else value

    rewind()
    moveTo(x(stem), 0f)
    lineTo(x(width), 0f)
    lineTo(x(width), height - radius)
    quadraticTo(x(width), height, x(width - radius), height)
    lineTo(x(radius), height)
    quadraticTo(x(0f), height, x(0f), height - radius)
    lineTo(x(0f), shoulder + outside)
    quadraticTo(x(0f), shoulder, x(outside), shoulder)
    lineTo(x(stem - inside), shoulder)
    quadraticTo(x(stem), shoulder, x(stem), shoulder - inside)
    close()
}

@Composable
internal fun DashboardSensorControls(
    availableIds: List<String>,
    revealBottom: State<Float>,
    containerColor: Color,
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
        },
        revealBottom = revealBottom,
        containerColor = containerColor
    )
}

internal data class DashboardSensorChoice(
    val serial: String,
    val name: String,
    val shown: Boolean,
    val colorArgb: Int,
    val customColor: Boolean = false
)

private class SensorMove(val serial: String, val previousOrder: List<String>)

private class SensorRowActions(
    val canToggle: Boolean,
    val showTwoMoveSlots: Boolean,
    val onMoveUp: (() -> Unit)?,
    val onMoveDown: (() -> Unit)?,
    val moveContentColor: Color
)

@Composable
internal fun DashboardSensorControlsContent(
    visible: List<DashboardSensorChoice>,
    onReorder: (String, String) -> Unit,
    onToggle: (String) -> Unit,
    onColorChange: (String, Int?) -> Unit,
    revealBottom: State<Float>? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer
) {
    val shown = visible.filter { it.shown }
    val currentOrder by rememberUpdatedState(visible)
    val reorder by rememberUpdatedState(onReorder)
    val toggle by rememberUpdatedState(onToggle)
    val backdrop by rememberUpdatedState(containerColor)
    // Pass the live panel foreground through movable row content, not a cached icon default.
    val moveContentColor = sensorMoveForeground(LocalContentColor.current, containerColor, MaterialTheme.colorScheme.onSurface)
    var colorSensorId by remember { mutableStateOf<String?>(null) }
    var lastMove by remember { mutableStateOf<SensorMove?>(null) }
    var orderBeforeDrop by remember { mutableStateOf<List<String>?>(null) }
    val serialOrder = visible.map { it.serial }
    val applyingDrop = orderBeforeDrop?.let { it != serialOrder } == true
    // Clear the transient backing after the authoritative order arrives and settles.
    val pendingMove = lastMove
    LaunchedEffect(pendingMove, serialOrder) {
        if (pendingMove != null) {
            delay(if (pendingMove.previousOrder != serialOrder) 320L else 2_000L)
            if (lastMove === pendingMove) lastMove = null
        }
    }
    SideEffect {
        if (applyingDrop) orderBeforeDrop = null
    }
    val placementMotion = remember {
        BoundsTransform { _, _ ->
            // ReorderableColumn already moves and settles rows during a drag.
            if (lastMove != null) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 800f) else snap()
        }
    }
    val view = LocalView.current
    val moveUp = stringResource(R.string.food_move_up)
    val moveDown = stringResource(R.string.food_move_down)
    fun move(from: Int, to: Int, fromArrow: Boolean = false) {
        val source = currentOrder.getOrNull(from) ?: return
        val target = currentOrder.getOrNull(to) ?: return
        if (source.serial == target.serial) return
        lastMove = if (fromArrow) SensorMove(source.serial, currentOrder.map { it.serial }) else null
        orderBeforeDrop = if (fromArrow) null else currentOrder.map { it.serial }
        reorder(source.serial, target.serial)
    }

    // The 40 dp button sits inside a 48 dp target. Match its visible inset to the end chip.
    Column(
        Modifier.fillMaxWidth().padding(start = 8.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (visible.isEmpty()) {
            Text(
                stringResource(R.string.loading_data),
                modifier = Modifier.revealSensorControl(revealBottom),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        LookaheadScope {
            val serials = serialOrder.toSet()
            val rows = remember(serials) {
                serials.associateWith {
                    // The drag slots are positional. Carry the row's layout and arrow state
                    // with the sensor so the same nodes can animate into the next slot.
                    movableContentOf<SensorRowActions, DashboardSensorChoice, Modifier, Modifier> {
                        actions, sensor, dragHandle, modifier ->
                        DashboardSensorControlRow(
                            sensor = sensor,
                            actions = actions,
                            onToggle = { toggle(sensor.serial) },
                            onColorClick = { colorSensorId = sensor.serial },
                            backdropColor = backdrop,
                            dragHandle = dragHandle,
                            modifier = modifier
                        )
                    }
                }
            }
            ReorderableColumn(
                list = visible,
                onSettle = { from, to -> move(from, to) },
                onMove = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) },
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) { index, sensor, dragging ->
                key(sensor.serial) {
                    val feedback = lastMove?.takeIf { it.serial == sensor.serial }
                    ReorderableItem(Modifier.zIndex(if (feedback == null) 0f else 0.5f)) {
                        val canMoveUp = index > 0
                        val canMoveDown = index < visible.lastIndex
                        val canDrag = visible.size > 1
                        val onMoveUp = if (canMoveUp) ({ move(index, index - 1, fromArrow = true) }) else null
                        val onMoveDown = if (canMoveDown) ({ move(index, index + 1, fromArrow = true) }) else null
                        val actions = buildList {
                            if (onMoveUp != null) add(CustomAccessibilityAction(moveUp) { onMoveUp(); true })
                            if (onMoveDown != null) add(CustomAccessibilityAction(moveDown) { onMoveDown(); true })
                        }
                        rows.getValue(sensor.serial)(
                            SensorRowActions(
                                canToggle = !sensor.shown || shown.size > 1,
                                showTwoMoveSlots = visible.size > 2,
                                onMoveUp = onMoveUp,
                                onMoveDown = onMoveDown,
                                moveContentColor = moveContentColor
                            ),
                            sensor,
                            if (canDrag) Modifier.draggableHandle(
                                onDragStarted = {
                                    lastMove = null
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                }
                            ).semantics {
                                contentDescription = sensor.name
                                customActions = actions
                            } else Modifier,
                            // Reset Lookahead's old slots when the settled drag order arrives.
                            (if (dragging || applyingDrop) Modifier else Modifier.animateBounds(
                                lookaheadScope = this@LookaheadScope,
                                boundsTransform = placementMotion
                            ))
                                .revealSensorControl(revealBottom)
                                // Only the foreground row needs a backing during a tap swap.
                                .then(if (feedback == null) Modifier else Modifier.clip(RoundedCornerShape(20.dp)).background(containerColor))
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

/** Fade each whole row as the moving bottom edge passes it. */
@Composable
private fun Modifier.revealSensorControl(revealBottom: State<Float>?): Modifier {
    if (revealBottom == null) return this
    var rowBottom by remember { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    return onGloballyPositioned { rowBottom = it.positionInWindow().y + it.size.height }
        .graphicsLayer {
            val edge = revealBottom.value
            alpha = if (edge == Float.POSITIVE_INFINITY) 1f else ((edge - rowBottom) / 8.dp.toPx()).coerceIn(0f, 1f)
        }
}

@Composable
private fun DashboardSensorControlRow(
    sensor: DashboardSensorChoice,
    actions: SensorRowActions,
    onToggle: () -> Unit,
    onColorClick: () -> Unit,
    backdropColor: Color,
    dragHandle: Modifier,
    modifier: Modifier
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(dragHandle, verticalAlignment = Alignment.CenterVertically) {
            val up = actions.onMoveUp
            val down = actions.onMoveDown
            if (actions.showTwoMoveSlots) {
                SensorMoveSlot(-1, actions.moveContentColor, up)
                SensorMoveSlot(1, actions.moveContentColor, down)
            } else {
                val onClick = up ?: down
                if (onClick != null) {
                    SensorMoveButton(if (up != null) -1 else 1, actions.moveContentColor, onClick)
                }
            }
        }
        SensorIdentityControl(
            name = sensor.name,
            selected = sensor.shown,
            selectable = true,
            toggleEnabled = actions.canToggle,
            animateSelection = true,
            color = Color(sensor.colorArgb),
            onToggle = onToggle,
            onPickColor = onColorClick,
            // Keep the fill inside the two control shapes when rows pass each other.
            backdropColor = backdropColor,
            modifier = Modifier.weight(1f)
        )
    }
}

/** Reorder arrows belong to the sensor panel, not the global neutral surface. */
internal fun sensorMoveForeground(preferred: Color, backdrop: Color, fallback: Color): Color =
    preferred.readableOn(backdrop, fallback, minRatio = 3f)

@Composable
private fun SensorMoveSlot(step: Int, contentColor: Color, onClick: (() -> Unit)?) {
    if (onClick == null) Box(Modifier.size(48.dp))
    else SensorMoveButton(step, contentColor, onClick)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SensorMoveButton(
    step: Int,
    contentColor: Color,
    onClick: () -> Unit,
) {
    // The row already travels to its new slot; a second rotation spring obscures
    // the current action during the swap.
    val targetAngle = if (step < 0) 0f else 180f
    val label = stringResource(if (step < 0) R.string.food_move_up else R.string.food_move_down)
    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = label },
        shapes = IconButtonDefaults.shapes(),
        colors = IconButtonDefaults.iconButtonColors(contentColor = contentColor),
    ) {
        Icon(
            Symbols.ArrowUpwardFilled,
            contentDescription = null,
            modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = targetAngle },
            tint = contentColor,
        )
    }
}
