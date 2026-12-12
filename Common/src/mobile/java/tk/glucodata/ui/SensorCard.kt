@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package tk.glucodata.ui

import tk.glucodata.ui.components.IconButtonTooltip
import android.text.format.DateUtils
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import tk.glucodata.ui.components.DeviceHeaderButtonDefaults
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.*
import tk.glucodata.ui.components.ConnectedButtonShapes
import tk.glucodata.ui.components.StyledSwitch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.Crossfade
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import tk.glucodata.ui.restricted.sensorLifeFill
import androidx.compose.ui.draw.clip
import tk.glucodata.ui.util.ConnectedButtonGroup
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.util.inDisplayUnit
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState

import tk.glucodata.CurrentDisplaySource
import tk.glucodata.BLE_ERROR_CARD_WINDOW_MS
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.ui.components.SliderHeader
import tk.glucodata.ui.components.SliderHeaderGap
import tk.glucodata.SensorDisplayName
import tk.glucodata.SensorHandoffUiState
import tk.glucodata.SensorVendor
import tk.glucodata.SensorVisuals
import tk.glucodata.SensorBadge
import tk.glucodata.sensorBadge
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.HistoryRepository
import tk.glucodata.drivers.ManagedSensorCalibrationSource
import tk.glucodata.drivers.anytime.AnytimeCalibrationPolicy
import tk.glucodata.drivers.sibionics.SibionicsSensitivity
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Icon
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.CompactSheetDragHandle
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.StableModalBottomSheet
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import java.util.Locale

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import tk.glucodata.ui.symbols.Symbols

private fun formatSibionicsSensitivity(value: Float): String =
    String.format(Locale.getDefault(), "%.2f", value)

private val SensorBadgeWidth = 50.dp
private val SensorBadgeHeight = 40.dp

/** The name pill and the button beside it are one height, so the header reads as one line. */
private val SensorHeaderControlSize = DeviceHeaderButtonDefaults.Height

/**
 * One badge line, sized down until it fits the tile rather than being clipped or ellipsized.
 */
@Composable
private fun BadgeLabel(
    text: String,
    sizes: List<TextUnit>,
    weight: FontWeight,
    color: Color,
    maxWidth: Dp,
) {
    val measurer = rememberTextMeasurer()
    val base = MaterialTheme.typography.labelSmall
    val density = LocalDensity.current
    val maxWidthPx = with(density) { maxWidth.roundToPx() }
    // The weight is part of the measured style: drawn heavier than measured, the label
    // overflows the tile it was sized to fit.
    val style = remember(text, sizes, maxWidthPx, base, weight) {
        val candidates = sizes.map {
            base.copy(fontSize = it, lineHeight = it * 1.2f, letterSpacing = 0.4.sp, fontWeight = weight)
        }
        candidates.firstOrNull { candidate ->
            measurer.measure(text, candidate, softWrap = false).size.width <= maxWidthPx
        } ?: candidates.last()
    }
    Text(
        text = text,
        style = style,
        color = color,
        maxLines = 1,
        softWrap = false,
    )
}

/**
 * Vendor tile: brand and model on one line where they fit — "SIBI 2", "LIBRE 3" — and stacked
 * only when they do not, so a one-character model never gets a row of its own. Fixed width so
 * every card's name starts on the same x, tinted with the sensor's colour.
 */
@Composable
internal fun SensorModelBadge(
    badge: SensorBadge,
    vendor: SensorVendor,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val vendorName = stringResource(vendor.labelRes)
    val innerWidth = SensorBadgeWidth - 8.dp
    Box(
        modifier = modifier
            .size(width = SensorBadgeWidth, height = SensorBadgeHeight)
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.16f))
            .clearAndSetSemantics { contentDescription = vendorName },
        contentAlignment = Alignment.Center,
    ) {
        when {
            badge.brand.isEmpty() -> Icon(
                imageVector = Symbols.SensorsFilled,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(20.dp),
            )
            !badge.stacked -> BadgeLabel(
                text = badge.inlineText,
                sizes = listOf(12.sp, 11.sp, 10.sp, 9.sp),
                weight = FontWeight.Black,
                color = color,
                maxWidth = innerWidth,
            )
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                BadgeLabel(
                    text = badge.brand,
                    sizes = listOf(9.sp, 8.sp),
                    weight = FontWeight.Bold,
                    color = color,
                    maxWidth = innerWidth,
                )
                BadgeLabel(
                    text = badge.model,
                    sizes = listOf(12.sp, 11.sp, 10.sp),
                    weight = FontWeight.Black,
                    color = color,
                    maxWidth = innerWidth,
                )
            }
        }
    }
}

/**
 * The sensor's name lives inside its own control: the check on the left decides whether this
 * sensor feeds the rest of the app — chart, notifications, reading row, outputs — and the
 * split-off segment on the right opens its colour.
 */
@Composable
internal fun SensorIdentityControl(
    name: String,
    selected: Boolean,
    selectable: Boolean,
    color: Color,
    onToggle: () -> Unit,
    onPickColor: () -> Unit,
    colorPickable: Boolean = true,
    life: tk.glucodata.ui.restricted.SensorLife? = null,
    modifier: Modifier = Modifier,
    toggleEnabled: Boolean = true,
    animateSelection: Boolean = false,
    backdropColor: Color = Color.Unspecified,
) {
    val targetBackground = when {
        life != null -> life.containerColor
        !selectable -> MaterialTheme.colorScheme.surfaceContainer
        selected -> color.copy(alpha = 0.18f)
        else -> MaterialTheme.colorScheme.surfaceDim.copy(alpha = 0.5f)
    }
    val leadBackground = if (animateSelection) {
        animateColorAsState(targetBackground, tk.glucodata.ui.util.ExpressiveMotion.defaultEffects(), label = "SensorSelectionTone").value
    } else targetBackground
    val accent = if (animateSelection) {
        animateColorAsState(color, tk.glucodata.ui.util.ExpressiveMotion.defaultEffects(), label = "SensorAccent").value
    } else color
    val nameFill = if (backdropColor.isSpecified) leadBackground.compositeOver(backdropColor) else leadBackground
    Row(modifier = modifier.height(SensorHeaderControlSize), verticalAlignment = Alignment.CenterVertically) {
        val leadShape = if (colorPickable) ConnectedButtonShapes.Leading else CircleShape
        val selectionLabel = if (selectable) {
            stringResource(if (selected) R.string.sensor_display_selected else R.string.sensor_display_select)
        } else null
        val namePadding = PaddingValues(start = 12.dp, end = if (life != null) 16.dp else 12.dp)
        val nameContent: @Composable RowScope.() -> Unit = {
            if (selectionLabel != null) {
                if (animateSelection) {
                    Crossfade(
                        targetState = selected,
                        animationSpec = tk.glucodata.ui.util.ExpressiveMotion.defaultEffects(),
                        modifier = Modifier.size(20.dp).semantics { contentDescription = selectionLabel },
                        label = "SensorSelectionCheck"
                    ) { checked ->
                        Icon(
                            if (checked) Symbols.CheckCircleFilled else Symbols.RadioButtonUncheckedFilled,
                            contentDescription = null,
                            tint = if (checked) accent else accent.copy(alpha = 0.55f)
                        )
                    }
                } else {
                    Icon(
                        if (selected) Symbols.CheckCircleFilled else Symbols.RadioButtonUncheckedFilled,
                        contentDescription = selectionLabel,
                        tint = if (selected) accent else accent.copy(alpha = 0.55f),
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }
            SensorNameText(
                name = name,
                muted = selectable && !selected,
                modifier = Modifier.weight(1f, fill = life != null),
            )
            if (life != null) {
                Spacer(modifier = Modifier.width(8.dp))
                tk.glucodata.ui.restricted.SensorLifeDays(life)
            }
        }
        val nameModifier = Modifier.weight(1f).fillMaxHeight()
        if (selectable) {
            // Keep the existing identity shape, with the same press shape as the pairing action.
            val pressedShape = if (colorPickable) {
                SplitButtonDefaults.leadingButtonShapesFor(SensorHeaderControlSize).pressedShape
                    ?: ConnectedButtonShapes.LeadingPressed
            } else {
                RoundedCornerShape(8.dp)
            }
            ToggleButton(
                checked = selected,
                onCheckedChange = { onToggle() },
                enabled = toggleEnabled,
                modifier = nameModifier,
                shapes = ToggleButtonShapes(
                    shape = leadShape,
                    checkedShape = leadShape,
                    pressedShape = pressedShape,
                ),
                colors = ToggleButtonDefaults.colors(
                    containerColor = nameFill,
                    checkedContainerColor = nameFill,
                    disabledContainerColor = nameFill,
                ),
                elevation = null,
                contentPadding = namePadding,
            ) {
                // Short names keep the same leading inset as names that fill the segment.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    content = nameContent,
                )
            }
        } else {
            Row(
                modifier = nameModifier
                    .clip(leadShape)
                    .background(nameFill)
                    .then(if (life != null) Modifier.sensorLifeFill(life) else Modifier)
                    .padding(namePadding),
                verticalAlignment = Alignment.CenterVertically,
                content = nameContent,
            )
        }
        if (colorPickable) {
            val tint = accent.copy(alpha = 0.12f)
            val colorFill = if (backdropColor.isSpecified) tint.compositeOver(backdropColor) else tint
            Spacer(modifier = Modifier.width(2.dp))
            val colorLabel = stringResource(R.string.sensor_color_title)
            IconButtonTooltip(colorLabel) {
                FilledIconButton(
                    onClick = onPickColor,
                    modifier = Modifier.width(40.dp).fillMaxHeight(),
                    shapes = IconButtonDefaults.shapes(
                        shape = ConnectedButtonShapes.Trailing,
                        pressedShape = SplitButtonDefaults.trailingButtonShapesFor(SensorHeaderControlSize).pressedShape,
                    ),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = colorFill,
                        contentColor = accent,
                    ),
                ) {
                    Icon(Symbols.ShowChartFilled, colorLabel, Modifier.size(18.dp))
                }
            }
        }
    }
}

/**
 * The serial is the card's identity, so it steps down a couple of sizes to stay whole rather
 * than ellipsizing the moment the controls beside it need room.
 */
@Composable
private fun SensorNameText(
    name: String,
    muted: Boolean,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    // Theme roles only: the condensed title while it fits, then the emphasized 16sp one.
    val typography = MaterialTheme.typography
    val candidates = listOf(typography.titleLarge, typography.titleMediumEmphasized)
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier) {
        val availablePx = with(density) { maxWidth.roundToPx() }
        val style = remember(name, availablePx, candidates) {
            candidates.firstOrNull { candidate ->
                measurer.measure(name, candidate, softWrap = false).size.width <= availablePx
            } ?: candidates.last()
        }
        Text(
            text = name,
            style = style,
            color = if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}


internal fun bleErrorEventTimeForDisplay(eventAtMs: Long, nowMs: Long): Long? {
    if (eventAtMs <= 0L) return null
    val clamped = eventAtMs.coerceAtMost(nowMs)
    return clamped.takeIf { nowMs - it <= BLE_ERROR_CARD_WINDOW_MS }
}

internal fun bleErrorValue(status: String, relativeAge: CharSequence?): String {
    val age = relativeAge?.toString()?.trim().orEmpty()
    return if (age.isEmpty()) status else "$status · $age"
}

/**
 * The card's label and value pairs as one table: label at the start, value at the end. A value
 * too long for its line wraps inside the value column, its lines kept to the end edge, so one
 * long figure no longer turns the whole list into a column. Only when a label and the longest
 * word of its value cannot share a line (large font sizes) does every value go under its label;
 * the two are never mixed in one list. Children come in pairs: a label, then its value. The
 * content is told which of the two it is in, so values can align to match.
 */
@Composable
private fun SensorDetailList(modifier: Modifier = Modifier, content: @Composable (table: Boolean) -> Unit) {
    var table by remember { mutableStateOf(true) }
    androidx.compose.ui.layout.Layout(content = { content(table) }, modifier = modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val gap = 12.dp.roundToPx()
        val pairs = measurables.chunked(2).filter { it.size == 2 }
        val labelWidths = pairs.map { (label, _) -> label.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity) }
        val fits = pairs.indices.all { i ->
            labelWidths[i] <= width / 2 &&
                labelWidths[i] + gap + pairs[i][1].minIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity) <= width
        }
        if (fits != table) table = fits
        val loose = androidx.compose.ui.unit.Constraints(maxWidth = width)
        val placed = pairs.mapIndexed { i, (label, value) ->
            val labelPlaceable = label.measure(loose)
            val valueConstraints = if (fits) {
                androidx.compose.ui.unit.Constraints(maxWidth = (width - labelWidths[i] - gap).coerceAtLeast(0))
            } else {
                loose
            }
            labelPlaceable to value.measure(valueConstraints)
        }
        val rowGap = (if (fits) 8.dp else 12.dp).roundToPx()
        val stackGap = 2.dp.roundToPx()
        val heights = placed.map { (label, value) ->
            if (fits) maxOf(label.height, value.height) else label.height + stackGap + value.height
        }
        val height = heights.sum() + rowGap * (heights.size - 1).coerceAtLeast(0)
        layout(width, height) {
            var y = 0
            placed.forEach { (label, value) ->
                if (fits) {
                    // The label sits on the value's first line: on its baseline when both
                    // report one, else centred on a single-line value.
                    val labelBase = label[androidx.compose.ui.layout.FirstBaseline]
                    val valueBase = value[androidx.compose.ui.layout.FirstBaseline]
                    val labelY = if (labelBase != androidx.compose.ui.layout.AlignmentLine.Unspecified &&
                        valueBase != androidx.compose.ui.layout.AlignmentLine.Unspecified
                    ) {
                        valueBase - labelBase
                    } else {
                        (value.height - label.height) / 2
                    }
                    val top = minOf(0, labelY)
                    label.placeRelative(0, y + labelY - top)
                    value.placeRelative(width - value.width, y - top)
                } else {
                    label.placeRelative(0, y)
                    value.placeRelative(0, y + label.height + stackGap)
                }
                y += if (fits) maxOf(label.height, value.height) else label.height + stackGap + value.height
                y += rowGap
            }
        }
    }
}

/** The container of the card's quiet buttons (Pause, the link pill), apart from its labels. */
@Composable
private fun sensorQuietButtonContainer(): Color = MaterialTheme.colorScheme.surfaceDim.copy(alpha = 0.5f)

private enum class SensorLinkState { UP, WAITING, SEARCHING, DOWN }

/**
 * The Bluetooth link at a glance. Up: the sign with three waves leaving it, as many lit as the
 * signal is strong, and a tap puts the figure they are drawn from beside it for a moment.
 * Searching (no link yet, the driver connecting): the waves light one after another.
 * Waiting (warming up and the like): the sign with its waves unlit. Down: the struck-through
 * sign on the error container. It is a chip the size of the reading chip at the line's other end.
 */
/**
 * The status line beside the reading. One line while it fits; when it does not, a trailing
 * "(qualifier)" drops to a supporting line under the state ("Connected" over "Broadcast
 * fallback"), a status without one wraps between its words, and a single word shrinks on its
 * line rather than break inside itself.
 */
@Composable
private fun SensorStatusText(status: String, color: Color, modifier: Modifier = Modifier) {
    var stacked by remember(status) { mutableStateOf(false) }
    val open = status.lastIndexOf(" (")
    val split = if (open > 0 && status.endsWith(")")) {
        status.substring(0, open) to status.substring(open + 2, status.length - 1)
            .replaceFirstChar { it.titlecase() }
    } else {
        null
    }
    if (!stacked) {
        Text(
            text = status,
            style = MaterialTheme.typography.titleSmall,
            color = color,
            maxLines = 1,
            softWrap = false,
            onTextLayout = { if (it.hasVisualOverflow) stacked = true },
            modifier = modifier,
        )
    } else if (split != null) {
        Column(modifier = modifier) {
            Text(
                text = split.first,
                style = MaterialTheme.typography.titleSmall,
                color = color,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Text(
                text = split.second,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    } else if (status.none { it.isWhitespace() }) {
        // One word ("Подключено") has nowhere to wrap but mid-word: it steps down a size on
        // its one line instead, and only past the smallest size loses its end.
        val maxSize = MaterialTheme.typography.titleSmall.fontSize
        val minSize = MaterialTheme.typography.labelMedium.fontSize
        val density = LocalDensity.current
        val autoSize = remember(minSize, maxSize, density) {
            tk.glucodata.ui.util.LargestFittingSize(
                tk.glucodata.ui.util.labelSizes(
                    largest = maxSize,
                    default = maxSize,
                    smallest = minSize,
                    density = density,
                )
            )
        }
        Text(
            text = status,
            style = MaterialTheme.typography.titleSmall,
            color = color,
            autoSize = autoSize,
            maxLines = 1,
            softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = modifier,
        )
    } else {
        // Several words wrap between them, into two lines of about even length.
        Text(
            text = status,
            style = MaterialTheme.typography.titleSmall.copy(lineBreak = androidx.compose.ui.text.style.LineBreak.Heading),
            color = color,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

@Composable
private fun SensorLinkMark(state: SensorLinkState, rssi: Int?, accent: Color, modifier: Modifier = Modifier) {
    val down = state == SensorLinkState.DOWN
    // The sensor's own colour, as on its name: down keeps the error colours.
    val color = if (down) MaterialTheme.colorScheme.onErrorContainer else accent
    val waves = when {
        state != SensorLinkState.UP || rssi == null -> 0
        rssi >= -65 -> 3
        rssi >= -80 -> 2
        else -> 1
    }
    val figure = if (state == SensorLinkState.UP && rssi != null) stringResource(R.string.ottai_rssi_dbm, rssi) else null
    var showFigure by remember { mutableStateOf(false) }
    LaunchedEffect(showFigure) {
        if (showFigure) {
            kotlinx.coroutines.delay(4_000L)
            showFigure = false
        }
    }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val interacting = figure != null && (pressed || hovered)
    val corner by animateDpAsState(
        targetValue = if (interacting) 8.dp else 16.dp,
        animationSpec = ExpressiveMotion.fastEffects(),
        label = "signalButtonCorner",
    )
    val tap = if (figure != null) {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            role = Role.Button,
        ) { showFigure = !showFigure }
    } else {
        Modifier
    }
    // The reading chip's own shape, height and padding: the line's two ends are a pair. When a
    // tap shows the figure it is a button, so it wears the Pause button's container above it
    // rather than the reading chip's, which is only a label.
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(corner),
        color = when {
            down -> MaterialTheme.colorScheme.errorContainer
            figure != null -> sensorQuietButtonContainer()
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        contentColor = color,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                // Named where it is tapped, so the button is not announced without a label.
                .semantics { contentDescription = figure ?: "" }
                .then(tap)
                .heightIn(min = 32.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedVisibility(
                visible = figure != null && (showFigure || interacting),
                enter = expandHorizontally(MaterialTheme.motionScheme.defaultSpatialSpec(), expandFrom = Alignment.End) +
                    fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                exit = shrinkHorizontally(MaterialTheme.motionScheme.fastSpatialSpec(), shrinkTowards = Alignment.End) +
                    fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                Text(
                    text = figure.orEmpty(),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = if (down) color else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
            val unlit = MaterialTheme.colorScheme.outlineVariant
            // The sign names what the waves measure, so it is the smaller of the two.
            Icon(
                imageVector = if (down) Symbols.BluetoothDisabledFilled else Symbols.BluetoothFilled,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(if (down) 16.dp else 12.dp),
            )
            if (state == SensorLinkState.SEARCHING) {
                SearchingSignalWaves(color = color)
            }
            if (!down && state != SensorLinkState.SEARCHING) {
                // Waves leaving the sign, nearest first: as many lit as the signal is strong.
                androidx.compose.foundation.Canvas(modifier = Modifier.size(width = 12.dp, height = 20.dp)) {
                    val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
                    val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
                        width = 1.5.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                    val centerX = if (rtl) size.width + 2.dp.toPx() else -2.dp.toPx()
                    for (wave in 0 until 3) {
                        val radius = (5 + wave * 4).dp.toPx()
                        drawArc(
                            color = if (wave < waves) color else unlit,
                            startAngle = if (rtl) 140f else -40f,
                            sweepAngle = 80f,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(centerX - radius, size.height / 2f - radius),
                            size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
                            style = stroke,
                        )
                    }
                }
            }
        }
    }
}


@Composable
private fun SensorCurrentValueChip(
    snapshot: CurrentDisplaySource.Snapshot,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.widthIn(max = 220.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = snapshot.primaryStr,
                style = MaterialTheme.typography.titleSmallEmphasized.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            snapshot.secondaryStr?.let { secondary ->
                Text(
                    text = " · $secondary",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            tk.glucodata.ui.util.SensorReadingAgeLabel(
                readingMillis = snapshot.timeMillis,
                iconTint = accentColor.copy(alpha = 0.82f),
                textColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
//            Spacer(modifier = Modifier.width(8.dp))
//            Icon(
//                imageVector = getTrendIcon(snapshot.rate),
//                contentDescription = null,
//                tint = accentColor,
//                modifier = Modifier.size(16.dp)
//            )
        }
    }
}

/**
 * When the sensor's wear ends, for the lifetime fill and the restricted card's dates: AiDex
 * trusts its official end, the others their expected end, and without either the rated
 * wear (AiDex by model, 15 days) or 14 days from the start.
 */
internal fun tk.glucodata.ui.viewmodel.SensorInfo.lifetimeEndMs(): Long = when {
    isAidex && officialEndMs > 0 -> officialEndMs
    !isAidex && expectedEndMs > 0 -> expectedEndMs
    officialEndMs > 0 -> officialEndMs
    isAidex -> {
        val days = tk.glucodata.drivers.aidex.native.protocol.AiDexWearProfile
            .ratedDays(vendorModel) ?: 15
        startMs + (days.toLong() * 24 * 3600 * 1000)
    }
    else -> startMs + (14L * 24 * 3600 * 1000)
}

@Composable
fun SensorCard(
    sensor: tk.glucodata.ui.viewmodel.SensorInfo,
    viewModel: tk.glucodata.ui.viewmodel.SensorViewModel,
    sensorCount: Int = 1,
    onNavigateToMqAccount: () -> Unit = {},
    /**
     * Restricted mode: the same card with only what describes the sensor — name, status,
     * newest reading, the dashboard's day of wear and fill, start and end — and no controls, except Disconnect when
     * [allowDisconnect] (the adult allowed sensor changes).
     */
    restricted: Boolean = false,
    allowDisconnect: Boolean = false,
) {
    val context = LocalContext.current
    var showTerminateDialog by remember { mutableStateOf(false) }
    var unbindAiDexChecked by remember(sensor.serial, sensor.isVendorPaired) {
        mutableStateOf(sensor.isVendorPaired)
    }
    var showForgetDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showDexcomSlotDialog by remember { mutableStateOf(false) }
    // Edit 79: showClearDialog removed — restart algorithm now in Sibionics Calibration bottom sheet
    var showClearAllDialog by remember { mutableStateOf(false) }
    var showUnifiedResetDialog by remember { mutableStateOf(false) }
    var keepAutoCalChecked by remember { mutableStateOf(false) }
    var showReconnectDialog by remember { mutableStateOf(false) }
    var showWipeDialog by remember { mutableStateOf(false) }
    var wipeDataChecked by remember { mutableStateOf(false) }
    var rePairChecked by remember { mutableStateOf(false) }
    var removeHistoryChecked by remember { mutableStateOf(false) }
    // Ottai: Disconnect keeps the credentials and the account binding unless this is chosen.
    var forgetOttaiChecked by remember { mutableStateOf(false) }

    // Sibionics Calibration Bottom Sheet
    var showSibionicsCalSheet by remember { mutableStateOf(false) }
    var showAiDexAlgorithmSheet by remember { mutableStateOf(false) }
    var showFutanUpdateIntervalSheet by remember { mutableStateOf(false) }
    var showColorSheet by remember { mutableStateOf(false) }

    // AiDex Maintenance Dialogs
    var showAiDexClearDialog by remember { mutableStateOf(false) }
    var showSensorCalibrateDialog by remember { mutableStateOf(false) }
    var showAnytimeClearCalibrationDialog by remember { mutableStateOf(false) }
    var showAnytimeHistoryDialog by remember { mutableStateOf(false) }
    var showAnytimeCredentialBackupDialog by remember { mutableStateOf(false) }
    var showAiDexUnpairDialog by remember { mutableStateOf(false) }
    var showAiDexKeyBackupDialog by remember { mutableStateOf(false) }
    var showAiDexKeyDeleteConfirm by remember { mutableStateOf(false) }
    var showMqRestoreSheet by remember { mutableStateOf(false) }
    var showMqCalibrationSheet by remember { mutableStateOf(false) }
    var connectionLogExpanded by remember(sensor.serial) { mutableStateOf(false) }
    var calibrationInputText by remember { mutableStateOf("") }
    var mqCalibrationInputText by remember { mutableStateOf("") }
    var mqQrInput by remember(context, sensor.serial) {
        mutableStateOf(tk.glucodata.drivers.mq.MQRegistry.loadQrContent(context, sensor.serial).orEmpty())
    }
    var aiDexBiasChecked by remember(sensor.serial, sensor.resetCompensationActive) { mutableStateOf(sensor.resetCompensationActive) }
    // Edit 78: resetBiasChecked removed — bias toggle now lives in the bottom sheet as an independent switch

    // The sensor's identity colour: the one the user picked, or the palette hue assigned
    // to its serial — a lone sensor included, so the card is coloured the same way whether
    // or not a second sensor is on the list. The dashboard trace is what withholds the
    // hash colour (it would cost the range bands); the card has no such reason.
    val sensorTint = sensor.color

    val scope = rememberCoroutineScope() // Fix: Add missing scope
    var pendingAnytimeCredentialBackup by remember { mutableStateOf<String?>(null) }
    val anytimeCredentialExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val payload = pendingAnytimeCredentialBackup
        pendingAnytimeCredentialBackup = null
        if (uri != null && payload != null) {
            scope.launch {
                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                            writer.write(payload)
                        } ?: error("No output stream")
                    }.isSuccess
                }
                android.widget.Toast.makeText(
                    context,
                    if (saved) R.string.export_successful else R.string.export_failed,
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }
    var pendingAiDexKeyBackup by remember { mutableStateOf<String?>(null) }
    // Restricted again with a full-card dialog or sheet still open (the app came back after
    // the grace): close it, since its controls need full mode.
    LaunchedEffect(restricted) {
        if (!restricted) return@LaunchedEffect
        showTerminateDialog = false
        showForgetDialog = false
        showResetDialog = false
        showDexcomSlotDialog = false
        showClearAllDialog = false
        showUnifiedResetDialog = false
        showReconnectDialog = false
        showWipeDialog = false
        showSibionicsCalSheet = false
        showAiDexAlgorithmSheet = false
        showFutanUpdateIntervalSheet = false
        showColorSheet = false
        showAiDexClearDialog = false
        showSensorCalibrateDialog = false
        showAnytimeClearCalibrationDialog = false
        showAnytimeHistoryDialog = false
        showAnytimeCredentialBackupDialog = false
        showAiDexUnpairDialog = false
        showAiDexKeyBackupDialog = false
        showAiDexKeyDeleteConfirm = false
        showMqRestoreSheet = false
        showMqCalibrationSheet = false
        pendingAnytimeCredentialBackup = null
        pendingAiDexKeyBackup = null
    }
    val aiDexKeyExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val payload = pendingAiDexKeyBackup
        pendingAiDexKeyBackup = null
        if (uri != null && payload != null) {
            scope.launch {
                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                            writer.write(payload)
                        } ?: error("No output stream")
                    }.isSuccess
                }
                android.widget.Toast.makeText(
                    context,
                    if (saved) R.string.aidex_pairing_key_saved else R.string.export_failed,
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }
    // Restore a pairing-key backup for this sensor. The vault keys by serial, so a file for a
    // different sensor is refused here rather than silently filed away. On success the driver
    // reloads the key and reconnects with it.
    val aiDexKeyImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val message = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val payload = runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    }.getOrNull() ?: return@withContext R.string.aidex_pairing_key_restore_failed
                    val record = tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyBackup.decode(payload)
                        ?: return@withContext R.string.aidex_pairing_key_restore_failed
                    val thisSerial = tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyBackup
                        .canonicalBareSerial(sensor.serial)
                    if (record.bareSerial != thisSerial) return@withContext R.string.aidex_pairing_key_restore_failed
                    when (tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault.importPayload(context, payload)) {
                        tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault.ImportResult.SAVED,
                        tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault.ImportResult.ALREADY_PRESENT -> {
                            viewModel.rePairAiDexSensor(sensor.serial)
                            R.string.aidex_pairing_key_restored
                        }
                        tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault.ImportResult.CONFLICT ->
                            R.string.aidex_pairing_key_conflict
                        tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault.ImportResult.INVALID ->
                            R.string.aidex_pairing_key_restore_failed
                    }
                }
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    // Edit 74: Removed LocalContext.current that was added in Edit 73 for Toasts (rejected by user).
    // Status feedback now goes through getDetailedBleStatus() via vendorActionStatus field.

    // Edit 68b: AiDex disconnect button now uses terminateSensor (destructive) instead of
    // disconnectSensor (soft). The old soft-disconnect left zombie "is finished" entries —
    // bond/keys preserved, prefs not cleaned, sensor reappeared. terminateSensor calls
    // forgetVendor() + removeAiDexFromPrefs() + finishSensor() + sensorEnded() = full cleanup.
    if (showAnytimeCredentialBackupDialog) {
        AlertDialog(
            onDismissRequest = { showAnytimeCredentialBackupDialog = false },
            title = { Text(stringResource(R.string.anytime_credentials_backup)) },
            text = { Text(stringResource(R.string.anytime_credentials_backup_warning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val payload = tk.glucodata.drivers.anytime.AnytimeRegistry
                            .exportCt5Credentials(context, sensor.serial)
                        showAnytimeCredentialBackupDialog = false
                        if (payload == null) {
                            android.widget.Toast.makeText(
                                context,
                                R.string.export_failed,
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        } else {
                            pendingAnytimeCredentialBackup = payload
                            val safeId = sensor.serial.filter(Char::isLetterOrDigit)
                                .ifBlank { "CT5" }
                            anytimeCredentialExportLauncher.launch(
                                "JugglucoNG-Anytime-$safeId.json"
                            )
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) { Text(stringResource(R.string.export)) }
            },
            dismissButton = {
                TextButton(onClick = { showAnytimeCredentialBackupDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (showAnytimeHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showAnytimeHistoryDialog = false },
            title = { Text(stringResource(R.string.streamhistory)) },
            text = { Text(stringResource(R.string.anytime_history_fetch_warning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.requestAnytimeHistory(sensor.serial)
                        showAnytimeHistoryDialog = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) { Text(stringResource(R.string.streamhistory)) }
            },
            dismissButton = {
                TextButton(onClick = { showAnytimeHistoryDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (showTerminateDialog) {
        if (sensor.isAidex) {
            AlertDialog(
                onDismissRequest = {
                    showTerminateDialog = false
                    unbindAiDexChecked = sensor.isVendorPaired
                },
                title = { Text(stringResource(R.string.disconnect_sensor_title)) },
                text = {
                    Column {
                        Text(
                            text = stringResource(R.string.disconnect_sensor_aidex_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (sensor.isVendorPaired) {
                            Spacer(modifier = Modifier.height(16.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.large)
                                    .toggleable(
                                        value = unbindAiDexChecked,
                                        role = Role.Switch,
                                        onValueChange = { unbindAiDexChecked = it }
                                    )
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.unbind_sensor),
                                        style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = stringResource(R.string.unbind_sensor_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                StyledSwitch(
                                    checked = unbindAiDexChecked,
                                    onCheckedChange = null
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.disconnectAiDexSensor(sensor.serial, unbindAiDexChecked && sensor.isVendorPaired)
                        showTerminateDialog = false
                        unbindAiDexChecked = sensor.isVendorPaired
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.disconnect)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showTerminateDialog = false
                        unbindAiDexChecked = sensor.isVendorPaired
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            )
        } else {
            // Legacy sensors: destructive terminate
            AlertDialog(
                onDismissRequest = {
                    showTerminateDialog = false
                    removeHistoryChecked = false
                    forgetOttaiChecked = false
                },
                title = { Text(stringResource(R.string.disconnect_sensor_title)) },
                text = {
                    Column {
                        Text(stringResource(R.string.disconnect_sensor_desc))
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = removeHistoryChecked,
                                onCheckedChange = { removeHistoryChecked = it }
                            )
                            Text(stringResource(R.string.remove_sensor_history))
                        }
                        if (sensor.vendor == SensorVendor.OTTAI) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.large)
                                    .toggleable(
                                        value = forgetOttaiChecked,
                                        role = Role.Checkbox,
                                        onValueChange = { forgetOttaiChecked = it }
                                    ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = forgetOttaiChecked,
                                    onCheckedChange = null,
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.ottai_disconnect_forget_unbind))
                                    Text(
                                        text = stringResource(R.string.ottai_disconnect_forget_unbind_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val removed = if (sensor.vendor == SensorVendor.OTTAI) {
                            viewModel.disconnectOttaiSensor(sensor.serial, removeHistoryChecked, forgetOttaiChecked)
                        } else {
                            viewModel.terminateSensor(sensor.serial, removeHistoryChecked)
                        }
                        showTerminateDialog = false
                        removeHistoryChecked = false
                        forgetOttaiChecked = false
                        if (!removed) {
                            android.widget.Toast.makeText(
                                context,
                                context.getString(R.string.disconnect_sensor_failed),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.disconnect)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showTerminateDialog = false
                        removeHistoryChecked = false
                        forgetOttaiChecked = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            )
        }
    }

    if (showReconnectDialog) {
        AlertDialog(
            onDismissRequest = {
                showReconnectDialog = false
                wipeDataChecked = false
                rePairChecked = false
            },
            title = { Text(stringResource(R.string.reconnect_sensor_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.reconnect_sensor_desc))
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = wipeDataChecked,
                            onCheckedChange = { wipeDataChecked = it }
                        )
                        Text(stringResource(R.string.wipe_data))
                    }
                    if (sensor.isIcan) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = rePairChecked,
                                onCheckedChange = { rePairChecked = it }
                            )
                            Text(stringResource(R.string.ican_reset_bluetooth_binding))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (sensor.isIcan && rePairChecked) {
                        viewModel.rePairSensor(sensor.serial)
                    } else {
                        viewModel.reconnectSensor(sensor.serial, wipeDataChecked)
                    }
                    showReconnectDialog = false
                    wipeDataChecked = false
                    rePairChecked = false
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.reconnect)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showReconnectDialog = false
                    wipeDataChecked = false
                    rePairChecked = false
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // Edit 62d: Forget/Disconnect dialog — for AiDex, this is the destructive "Disconnect" path
    // that wipes vendor keys, disconnects, and removes from list.
    if (showForgetDialog) {
        if (sensor.isAidex) {
            AlertDialog(
                onDismissRequest = { showForgetDialog = false },
                title = { Text(stringResource(R.string.disconnect_sensor_title)) },
                text = { Text(stringResource(R.string.remove_sensor_desc)) },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.forgetSensor(sensor.serial)
                        showForgetDialog = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.disconnect)) }
                },
                dismissButton = {
                    TextButton(onClick = { showForgetDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            )
        } else {
            AlertDialog(
                onDismissRequest = { showForgetDialog = false },
                title = { Text(stringResource(R.string.forget_sensor_title)) },
                text = { Text(stringResource(R.string.forget_sensor_desc)) },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.forgetSensor(sensor.serial)
                        showForgetDialog = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.forget)) }
                },
                dismissButton = {
                    TextButton(onClick = { showForgetDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
                }
            )
        }
    }

    if (showDexcomSlotDialog) {
        tk.glucodata.ui.setup.DexcomBluetoothSlotDialog(
            currentSlot = sensor.dexcomBluetoothSlot,
            onDismiss = { showDexcomSlotDialog = false },
            onConfirm = { slot ->
                showDexcomSlotDialog = false
                viewModel.setDexcomBluetoothSlot(sensor.serial, slot)
            }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = {
                Text(
                    stringResource(
                        if (sensor.isAnytime) R.string.anytime_restart_title
                        else R.string.reset_sensor_title
                    )
                )
            },
            text = {
                Text(
                    stringResource(
                        when {
                            sensor.isAnytime -> R.string.anytime_restart_warning
                            sensor.isSibionics2 -> R.string.reset_sensor_desc
                            else -> R.string.unified_reset_desc
                        }
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.resetSensor(sensor.serial)
                    showResetDialog = false
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(
                        stringResource(
                            if (sensor.isAnytime) R.string.anytime_restart_action
                            else R.string.reset_sensor
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showAnytimeClearCalibrationDialog) {
        AlertDialog(
            onDismissRequest = { showAnytimeClearCalibrationDialog = false },
            title = { Text(stringResource(R.string.clear_calibrations_title)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearManagedSensorCalibration(sensor.serial)
                    showAnytimeClearCalibrationDialog = false
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.clear)) }
            },
            dismissButton = {
                TextButton(onClick = { showAnytimeClearCalibrationDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // Edit 79: showClearDialog AlertDialog removed — restart algorithm now lives
    // inside the Sibionics Calibration bottom sheet as a destructive action card.

    if (showUnifiedResetDialog) {
        AlertDialog(
            onDismissRequest = { 
                showUnifiedResetDialog = false
                keepAutoCalChecked = false 
            },
            title = { Text(stringResource(R.string.reset_sensor_title)) },
            text = { 
                Column {
                    Text(stringResource(R.string.unified_reset_desc))
                    if (sensor.dataptr != 0L) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable { keepAutoCalChecked = !keepAutoCalChecked }
                        ) {
                            Checkbox(
                                checked = keepAutoCalChecked,
                                onCheckedChange = { keepAutoCalChecked = it }
                            )
                            Text(stringResource(R.string.keep_auto_calibration))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (sensor.dataptr == 0L || keepAutoCalChecked) {
                        viewModel.resetSensor(sensor.serial)  // Hardware reset only
                    } else {
                        viewModel.clearAll(sensor.serial)     // Full reset
                    }
                    showUnifiedResetDialog = false
                    keepAutoCalChecked = false
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.reset_sensor)) }
            },
            dismissButton = {
                TextButton(onClick = { 
                    showUnifiedResetDialog = false 
                    keepAutoCalChecked = false
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showWipeDialog) {
        AlertDialog(
            onDismissRequest = { showWipeDialog = false },
            title = { Text(stringResource(R.string.wipe_sensor_data_title)) },
            text = { Text(stringResource(R.string.wipe_sensor_data_desc)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.wipeSensorData(sensor.serial)
                        showWipeDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Text(stringResource(R.string.wipe_data))
                }
            },
            dismissButton = {
                TextButton(onClick = { showWipeDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // Edit 78: AiDex Reset & Bias Correction bottom sheet — replaces old AlertDialog.
    // Matches the destructive-action-sheet pattern from DashboardClearOptionsBottomSheet.
    if (showAiDexClearDialog) {
        @OptIn(ExperimentalMaterial3Api::class)
        StableModalBottomSheet(
            onDismissRequest = { showAiDexClearDialog = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp)
            ) {
                Text(
                    stringResource(R.string.reset_correction_title),
                    style = MaterialTheme.typography.headlineSmallEmphasized,)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    stringResource(R.string.reset_correction_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(24.dp))

                // --- Bias Correction toggle ---
                Surface(
                    onClick = {
                        aiDexBiasChecked = !aiDexBiasChecked
                        if (aiDexBiasChecked) {
                            viewModel.enableAiDexBiasCompensation(sensor.serial)
                        } else {
                            viewModel.disableAiDexBiasCompensation(sensor.serial)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Symbols.TuneFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.bias_correction),
                                style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (sensor.resetCompensationActive && sensor.resetCompensationStatus.isNotEmpty())
                                    sensor.resetCompensationStatus
                                else if (aiDexBiasChecked && sensor.resetCompensationStatus.isNotEmpty())
                                    sensor.resetCompensationStatus
                                else
                                    stringResource(R.string.bias_correction_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (aiDexBiasChecked)
                                    MaterialTheme.colorScheme.tertiary
                                else
                                    MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        StyledSwitch(
                            checked = aiDexBiasChecked,
                            onCheckedChange = {
                                aiDexBiasChecked = it
                                if (it) {
                                    viewModel.enableAiDexBiasCompensation(sensor.serial)
                                } else {
                                    viewModel.disableAiDexBiasCompensation(sensor.serial)
                                }
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // --- Hardware Reset action ---
                if (sensor.supportsHardwareReset) Surface(
                    onClick = {
                        viewModel.resetAiDexSensor(sensor.serial, enableBiasCompensation = aiDexBiasChecked)
                        showAiDexClearDialog = false
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Symbols.RestartAltFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.hardware_reset),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                            Text(
                                stringResource(R.string.hardware_reset_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                TextButton(
                    onClick = { showAiDexClearDialog = false },
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) { Text(stringResource(R.string.cancel)) }
            }
        }
    }

    if (showColorSheet) {
        val pinnedColor = remember(sensor.serial) {
            SensorVisuals.colorOverrideArgb(sensor.serial)
        }
        ExpressiveColorPickerDialog(
            title = stringResource(R.string.sensor_color_title),
            initialColor = sensorTint.toArgb(),
            showOpacity = false,
            onDismiss = { showColorSheet = false },
            onReset = if (pinnedColor != null) {
                {
                    viewModel.setSensorColor(sensor.serial, null)
                    showColorSheet = false
                }
            } else {
                null
            },
            onConfirm = { picked ->
                viewModel.setSensorColor(sensor.serial, picked or 0xFF000000.toInt())
                showColorSheet = false
            },
        )
    }

    if (showAiDexAlgorithmSheet && sensor.isAidex && sensor.viewMode != 1) {
        AiDexAlgorithmSheet(sensor.serial, sensor.customCalIndex,
            onSelect = { viewModel.setAiDexAlgorithmMode(sensor.serial, it) },
            onDismiss = { showAiDexAlgorithmSheet = false })
    }

    if (showFutanUpdateIntervalSheet && sensor.isFutan) {
        @OptIn(ExperimentalMaterial3Api::class)
        StableModalBottomSheet(
            onDismissRequest = { showFutanUpdateIntervalSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { CompactSheetDragHandle() },
        ) {
            var selectedIntervalSeconds by remember(sensor.serial, sensor.updateIntervalSeconds) {
                mutableIntStateOf(
                    tk.glucodata.drivers.futan.FutanUpdateInterval
                        .fromSeconds(sensor.updateIntervalSeconds)
                        .seconds,
                )
            }
            val intervalOptions = listOf(
                Triple(
                    tk.glucodata.drivers.futan.FutanUpdateInterval.SEC_15,
                    R.string.futan_update_interval_15s,
                    R.string.futan_update_interval_estimated_desc,
                ),
                Triple(
                    tk.glucodata.drivers.futan.FutanUpdateInterval.SEC_30,
                    R.string.futan_update_interval_30s,
                    R.string.futan_update_interval_estimated_desc,
                ),
                Triple(
                    tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_1,
                    R.string.futan_update_interval_1m,
                    R.string.futan_update_interval_estimated_desc,
                ),
                Triple(
                    tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_2,
                    R.string.futan_update_interval_2m,
                    R.string.futan_update_interval_estimated_desc,
                ),
                Triple(
                    tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_3,
                    R.string.futan_update_interval_3m,
                    R.string.futan_update_interval_estimated_desc,
                ),
                Triple(
                    tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_5,
                    R.string.futan_update_interval_5m,
                    R.string.futan_update_interval_5m_desc,
                ),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp),
            ) {
                Text(
                    text = stringResource(R.string.futan_update_interval_title),
                    style = MaterialTheme.typography.headlineSmallEmphasized,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.futan_update_interval_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    intervalOptions.forEachIndexed { index, (option, titleRes, subtitleRes) ->
                        val selected = selectedIntervalSeconds == option.seconds
                        val shape = when (index) {
                            0 -> RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
                            intervalOptions.lastIndex -> RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
                            else -> RoundedCornerShape(4.dp)
                        }
                        Surface(
                            shape = shape,
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selected,
                                        onClick = {
                                            if (selectedIntervalSeconds != option.seconds) {
                                                selectedIntervalSeconds = option.seconds
                                                viewModel.setFutanUpdateInterval(sensor.serial, option.seconds)
                                            }
                                        },
                                        role = Role.RadioButton,
                                    )
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(titleRes),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        text = stringResource(subtitleRes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                RadioButton(selected = selected, onClick = null)
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = { showFutanUpdateIntervalSheet = false },
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) { Text(stringResource(R.string.close)) }
            }
        }
    }

    // Independent, immediately applied sensor-algorithm features.
    if (showSibionicsCalSheet && sensor.isSibionics && sensor.viewMode != 1) {
        @OptIn(ExperimentalMaterial3Api::class)
        StableModalBottomSheet(
            onDismissRequest = { showSibionicsCalSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { CompactSheetDragHandle() }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp)
            ) {
                Text(
                    stringResource(R.string.auto_calibration_mode),
                    style = MaterialTheme.typography.headlineSmallEmphasized,)
                Spacer(modifier = Modifier.height(16.dp))

                // Bit 0 is calibration; bits 1-3 are the model. The model mask
                // widened from 6 to 14 when Adaptive V2 was added at base 8.
                var algorithmFeatures by remember(sensor.customCalIndex) {
                    mutableIntStateOf(sensor.customCalIndex.coerceIn(0, 15))
                }

                fun setCalibration(enabled: Boolean) {
                    val updated = if (enabled) algorithmFeatures or 1 else algorithmFeatures and 1.inv()
                    if (algorithmFeatures == updated) return
                    algorithmFeatures = updated
                    viewModel.setSibionicsAlgorithmMode(sensor.serial, updated)
                }

                fun setAlgorithm(modelBase: Int) {
                    val updated = modelBase or (algorithmFeatures and 1)
                    if (algorithmFeatures == updated) return
                    algorithmFeatures = updated
                    viewModel.setSibionicsAlgorithmMode(sensor.serial, updated)
                }



                val algorithmOptions = listOf(
                    Triple(0, R.string.sibionics_stock_algorithm_desc, R.string.sibionics_stock_model_detail),
                    Triple(6, R.string.sibionics_responsive_algorithm, R.string.sibionics_responsive_algorithm_desc),
                    Triple(4, R.string.sibionics_balanced_algorithm, R.string.sibionics_balanced_algorithm_desc),
                    Triple(2, R.string.sibionics_state_algorithm, R.string.sibionics_state_algorithm_desc),
                    Triple(8, R.string.sibionics_adaptive_v2, R.string.sibionics_adaptive_v2_desc),
                )
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    algorithmOptions.forEachIndexed { index, (modelBase, titleRes, subtitleRes) ->
                        val selected = algorithmFeatures and 14 == modelBase
                        val shape = when (index) {
                            0 -> RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
                            algorithmOptions.lastIndex -> RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
                            else -> RoundedCornerShape(4.dp)
                        }
                        Surface(
                            shape = shape,
                            color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                                else MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selected,
                                        onClick = { setAlgorithm(modelBase) },
                                        role = Role.RadioButton,
                                    )
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        stringResource(titleRes),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        stringResource(subtitleRes),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                RadioButton(selected = selected, onClick = null)
                            }
                        }
                    }
                }

                if (sensor.algorithmSensitivity.isFinite() &&
                    sensor.automaticAlgorithmSensitivity.isFinite()
                ) {
                    var sensitivityDraft by remember(
                        sensor.serial,
                        sensor.algorithmSensitivity,
                    ) {
                        mutableFloatStateOf(
                            sensor.algorithmSensitivity.coerceIn(
                                SibionicsSensitivity.MIN_SENSITIVITY,
                                SibionicsSensitivity.MAX_SENSITIVITY,
                            ),
                        )
                    }
                    var sensitivityOverridden by remember(
                        sensor.serial,
                        sensor.hasAlgorithmSensitivityOverride,
                    ) {
                        mutableStateOf(sensor.hasAlgorithmSensitivityOverride)
                    }

                    Spacer(modifier = Modifier.height(20.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                    ) {
                        SliderHeader(
                            label = stringResource(R.string.sibionics_sensitivity),
                            value = formatSibionicsSensitivity(sensitivityDraft),
                            supportingText = stringResource(
                                R.string.sibionics_sensor_sensitivity,
                                formatSibionicsSensitivity(sensor.automaticAlgorithmSensitivity),
                            ),
                        )
                        Spacer(Modifier.height(SliderHeaderGap))
                        Slider(
                            value = sensitivityDraft,
                            onValueChange = {
                                sensitivityDraft = (it * 100f).roundToInt() / 100f
                            },
                            onValueChangeFinished = {
                                sensitivityOverridden = true
                                viewModel.setSibionicsAlgorithmSensitivity(
                                    sensor.serial,
                                    sensitivityDraft,
                                )
                            },
                            valueRange = SibionicsSensitivity.MIN_SENSITIVITY..
                                SibionicsSensitivity.MAX_SENSITIVITY,
                        )
                        if (sensitivityOverridden) {
                            TextButton(
                                onClick = {
                                    sensitivityDraft = sensor.automaticAlgorithmSensitivity
                                    sensitivityOverridden = false
                                    viewModel.setSibionicsAlgorithmSensitivity(sensor.serial, null)
                                },
                                modifier = Modifier.align(Alignment.End),
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = ButtonDefaults.TextButtonContentPadding,
                            ) {
                                Text(stringResource(R.string.sibionics_use_sensor_sensitivity))
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Adaptive V2 is the only model that reports a credible
                // interval, so the ribbon control only exists when it is
                // selected. The two switches then form one visual group.
                val showsUncertainty = algorithmFeatures and 14 == 8
                SettingsSwitchItem(
                    title = stringResource(R.string.calibration),
                    subtitle = stringResource(R.string.sibionics_stock_algorithm_detail),
                    subtitleStyle = MaterialTheme.typography.bodySmall,
                    checked = algorithmFeatures and 1 != 0,
                    onCheckedChange = ::setCalibration,
                    icon = Symbols.ScienceFilled,
                    iconTint = MaterialTheme.colorScheme.primary,
                    position = if (showsUncertainty) CardPosition.TOP else CardPosition.SINGLE,
                    // Its bottom edge has to travel from a lone card to the head
                    // of a pair while the ribbon row is still opening below it.
                    animatePosition = true,
                )

                var ribbonEnabled by remember {
                    mutableStateOf(GlucoseUncertaintyDisplay.isRibbonEnabled(context))
                }
                AnimatedVisibility(
                    visible = showsUncertainty,
                    enter = expandVertically(
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                            visibilityThreshold = IntSize.VisibilityThreshold,
                        ),
                        expandFrom = Alignment.Top,
                    ) + fadeIn(animationSpec = tween(durationMillis = 150, delayMillis = 50)),
                    exit = shrinkVertically(
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                            visibilityThreshold = IntSize.VisibilityThreshold,
                        ),
                        shrinkTowards = Alignment.Top,
                    ) + fadeOut(animationSpec = tween(durationMillis = 100)),
                ) {
                    // The 2dp group gap lives inside the transition so it
                    // collapses with the row instead of leaving a stray sliver
                    // under the calibration card.
                    Column {
                        Spacer(modifier = Modifier.height(2.dp))
                        SettingsSwitchItem(
                            title = stringResource(R.string.sibionics_uncertainty_ribbon),
                            subtitle = stringResource(R.string.sibionics_uncertainty_ribbon_desc),
                            subtitleStyle = MaterialTheme.typography.bodySmall,
                            checked = ribbonEnabled,
                            onCheckedChange = { enabled ->
                                ribbonEnabled = enabled
                                // Display only: the estimate and its interval are
                                // still computed and stored, so the value details
                                // keep working and turning it back on needs no
                                // rebuild.
                                GlucoseUncertaintyDisplay.setRibbonEnabled(context, enabled)
                            },
                            icon = Symbols.InsightsFilled,
                            iconTint = MaterialTheme.colorScheme.tertiary,
                            position = CardPosition.BOTTOM,
                        )
                    }
                }
//
//                Spacer(modifier = Modifier.height(24.dp))
//                Text(
//                    stringResource(R.string.sibionics_glucose_model),
//                    style = MaterialTheme.typography.titleMedium,
//                    color = MaterialTheme.colorScheme.primary,
//                )
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = { showSibionicsCalSheet = false },
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) { Text(stringResource(R.string.close)) }
            }
        }
    }

    if (showSensorCalibrateDialog) {
        AlertDialog(
            onDismissRequest = {
                showSensorCalibrateDialog = false
                calibrationInputText = ""
            },
            title = { Text(stringResource(R.string.calibrate_sensor_title)) },
            text = {
                val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
                val unitLabel = if (isMmol) "mmol/L" else "mg/dL"
                Column {
                    Text(stringResource(R.string.calibrate_sensor_desc, unitLabel))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.calibrate_sensor_timing_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = calibrationInputText,
                        onValueChange = { newVal ->
                            calibrationInputText = if (isMmol) {
                                // Allow digits and one decimal point
                                newVal.filter { c -> c.isDigit() || c == '.' }
                                    .let { s ->
                                        val dotIndex = s.indexOf('.')
                                        if (dotIndex >= 0) s.substring(0, dotIndex + 1) + s.substring(dotIndex + 1).replace(".", "")
                                        else s
                                    }
                            } else {
                                newVal.filter { c -> c.isDigit() }
                            }
                        },
                        label = { Text(stringResource(R.string.glucose_with_unit, unitLabel)) },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = if (isMmol)
                                androidx.compose.ui.text.input.KeyboardType.Decimal
                            else
                                androidx.compose.ui.text.input.KeyboardType.Number
                        ),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
                val inputValue = calibrationInputText.toFloatOrNull()
                val glucoseMgDl = inputValue?.let {
                    (if (isMmol) tk.glucodata.ui.util.GlucoseFormatter.mmolToMg(it) else it).roundToInt()
                }
                val isValid = glucoseMgDl != null && glucoseMgDl in 30..500
                TextButton(
                    onClick = {
                        if (glucoseMgDl != null && isValid) {
                            if (sensor.isAidex) {
                                viewModel.calibrateAiDexSensor(sensor.serial, glucoseMgDl)
                            } else {
                                viewModel.calibrateManagedSensor(sensor.serial, glucoseMgDl)
                            }
                            showSensorCalibrateDialog = false
                            calibrationInputText = ""
                        }
                    },
                    enabled = isValid,
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) { Text(stringResource(R.string.calibrate_action)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showSensorCalibrateDialog = false
                    calibrationInputText = ""
                },
                    shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showMqRestoreSheet) {
        @OptIn(ExperimentalMaterial3Api::class)
        StableModalBottomSheet(
            onDismissRequest = { showMqRestoreSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            val savedAccountState = remember(showMqRestoreSheet) {
                tk.glucodata.drivers.mq.MQRegistry.loadAccountState(context)
            }
            val accountSubtitle = when {
                savedAccountState.hasToken -> stringResource(R.string.mq_account_status_signed_in)
                savedAccountState.hasCredentials -> stringResource(R.string.mq_account_status_saved)
                else -> stringResource(R.string.mq_account_linked_desc)
            }
            val canAttemptVendorRestore = mqQrInput.isNotBlank() || savedAccountState.hasCredentials || savedAccountState.hasToken
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp)
            ) {
                Text(
                    text = stringResource(R.string.mq_bootstrap_dialog_title),
                    style = MaterialTheme.typography.headlineSmallEmphasized,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.mq_bootstrap_dialog_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(20.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = mqQrInput,
                    onValueChange = { mqQrInput = it.trim().uppercase(java.util.Locale.US) },
                    label = { Text(stringResource(R.string.scan_sensor_qr)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
                SettingsItem(
                    title = stringResource(R.string.mq_account_title),
                    subtitle = accountSubtitle,
                    icon = Symbols.CloudFilled,
                    iconTint = MaterialTheme.colorScheme.primary,
                    position = CardPosition.SINGLE,
                    onClick = {
                        showMqRestoreSheet = false
                        onNavigateToMqAccount()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        viewModel.fetchMqBootstrap(
                            sensor.serial,
                            mqQrInput,
                        )
                    },
                    enabled = canAttemptVendorRestore,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Text(stringResource(R.string.mq_fetch_calibration_action))
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(
                    onClick = { showMqRestoreSheet = false },
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }

    if (showMqCalibrationSheet) {
        @OptIn(ExperimentalMaterial3Api::class)
        StableModalBottomSheet(
            onDismissRequest = {
                showMqCalibrationSheet = false
                mqCalibrationInputText = ""
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
            val unitLabel = if (isMmol) "mmol/L" else "mg/dL"
            val inputValue = mqCalibrationInputText.toFloatOrNull()
            val glucoseMgDl = inputValue?.let {
                (if (isMmol) tk.glucodata.ui.util.GlucoseFormatter.mmolToMg(it) else it).toInt()
            }
            val canCalibrate = sensor.isVendorConnected && glucoseMgDl != null && glucoseMgDl in 30..500
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp)
            ) {
                Text(
                    text = stringResource(R.string.mq_manual_calibration_title),
                    style = MaterialTheme.typography.headlineSmallEmphasized,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.mq_manual_calibration_desc, unitLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(20.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = mqCalibrationInputText,
                    onValueChange = { newVal ->
                        mqCalibrationInputText = if (isMmol) {
                            newVal.filter { c -> c.isDigit() || c == '.' }
                                .let { s ->
                                    val dotIndex = s.indexOf('.')
                                    if (dotIndex >= 0) {
                                        s.substring(0, dotIndex + 1) + s.substring(dotIndex + 1).replace(".", "")
                                    } else {
                                        s
                                    }
                                }
                        } else {
                            newVal.filter { c -> c.isDigit() }
                        }
                    },
                    label = { Text(stringResource(R.string.glucose_with_unit, unitLabel)) },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = if (isMmol) {
                            androidx.compose.ui.text.input.KeyboardType.Decimal
                        } else {
                            androidx.compose.ui.text.input.KeyboardType.Number
                        }
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(
                    onClick = {
                        if (glucoseMgDl != null && canCalibrate) {
                            viewModel.calibrateManagedSensor(sensor.serial, glucoseMgDl)
                            showMqCalibrationSheet = false
                            mqCalibrationInputText = ""
                        }
                    },
                    enabled = canCalibrate,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Text(stringResource(R.string.calibrate_action))
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(
                    onClick = {
                        showMqCalibrationSheet = false
                        mqCalibrationInputText = ""
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }

    if (showAiDexKeyBackupDialog) {
        AlertDialog(
            onDismissRequest = { showAiDexKeyBackupDialog = false },
            title = { Text(stringResource(R.string.aidex_pairing_key_backup)) },
            text = { Text(stringResource(R.string.aidex_pairing_key_backup_warning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val payload = tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault
                            .exportPayload(context, sensor.serial)
                        showAiDexKeyBackupDialog = false
                        if (payload == null) {
                            android.widget.Toast.makeText(
                                context,
                                R.string.aidex_pairing_key_unavailable,
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        } else {
                            pendingAiDexKeyBackup = payload
                            val bareSerial = tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyBackup
                                .canonicalBareSerial(sensor.serial)
                            aiDexKeyExportLauncher.launch("JugglucoNG-AiDex-$bareSerial.aidexkey")
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) { Text(stringResource(R.string.export)) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Left: force-remove a key that unpair can no longer clear on its own.
                    TextButton(
                        onClick = {
                            showAiDexKeyBackupDialog = false
                            showAiDexKeyDeleteConfirm = true
                        },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.TextButtonContentPadding
                    ) { Text(stringResource(R.string.aidex_pairing_key_delete)) }
                    TextButton(onClick = { showAiDexKeyBackupDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }

    if (showAiDexKeyDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showAiDexKeyDeleteConfirm = false },
            title = { Text(stringResource(R.string.aidex_pairing_key_delete)) },
            text = { Text(stringResource(R.string.aidex_pairing_key_delete_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAiDexKeyDeleteConfirm = false
                        viewModel.forgetAiDexPairKey(sensor.serial)
                        android.widget.Toast.makeText(
                            context,
                            R.string.aidex_pairing_key_deleted,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) { Text(stringResource(R.string.aidex_pairing_key_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showAiDexKeyDeleteConfirm = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (showAiDexUnpairDialog) {
        AlertDialog(
            onDismissRequest = { showAiDexUnpairDialog = false },
            title = { Text(stringResource(R.string.unpair_sensor_title)) },
            text = { Text(stringResource(R.string.unpair_sensor_desc)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.unpairAiDexSensor(sensor.serial)
                        showAiDexUnpairDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) { Text(stringResource(R.string.unpair)) }
            },
            dismissButton = {
                TextButton(onClick = { showAiDexUnpairDialog = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    val isLocallyStreaming = sensor.streaming
    val isLocallyEnabled = isSensorLocallyEnabled(sensor.streaming, sensor.paused)
    val isHandedOff = sensor.handoffUiState != SensorHandoffUiState.NONE
    val refreshRevision by UiRefreshBus.revision.collectAsStateWithLifecycle(initialValue = 0L)
    val latestPersistedReading by remember(sensor.serial) {
        HistoryRepository().getLatestReadingFlowForSensor(sensor.serial)
    }.collectAsStateWithLifecycle(initialValue = null)
    val currentSnapshot = remember(
        refreshRevision,
        sensor.serial,
        sensor.viewMode,
        latestPersistedReading,
    ) {
        val freshSnapshot = CurrentDisplaySource.resolveCurrent(
            maxAgeMillis = Notify.glucosetimeout,
            preferredSensorId = sensor.serial
        )?.takeIf { snapshot ->
            abs(System.currentTimeMillis() - snapshot.timeMillis) <= Notify.glucosetimeout &&
                snapshot.primaryStr.isNotBlank()
        }
        // Room holds mg/dL; resolveIncomingReading() takes display units. Unconverted,
        // a mmol/L user saw "66,0" or "118,8" whenever this was the newest source.
        val persistedSnapshot = latestPersistedReading?.inDisplayUnit(tk.glucodata.ui.util.GlucoseFormatter.isMmolApp())?.let { point ->
            val value = point.value.takeIf { it.isFinite() && it > 0.1f }
                ?: point.rawValue.takeIf { it.isFinite() && it > 0.1f }
                ?: return@let null
            CurrentDisplaySource.resolveIncomingReading(
                liveNumericValue = value,
                rate = point.rate ?: Float.NaN,
                targetTimeMillis = point.timestamp,
                preferredSensorId = sensor.serial,
                source = "sensor-card-history",
            )?.takeIf { it.primaryStr.isNotBlank() }
        }
        listOfNotNull(freshSnapshot, persistedSnapshot).maxByOrNull { it.timeMillis }
    }
    var cloneHealthNowMillis by remember(sensor.serial) {
        mutableStateOf(System.currentTimeMillis())
    }
    LaunchedEffect(sensor.serial, sensor.isCloneSource) {
        while (sensor.isCloneSource) {
            cloneHealthNowMillis = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val cloneHasRecentData = !sensor.isCloneSource || currentSnapshot?.let { snapshot ->
        abs(cloneHealthNowMillis - snapshot.timeMillis) <= Notify.glucosetimeout
    } == true
    val reportedCloneTransport = if (sensor.isCloneSource) {
        tk.glucodata.CloneSensorRegistry.liveTransportForSensor(sensor.serial)
    } else {
        null
    }
    val cloneHealth = tk.glucodata.CloneSensorHealthPolicy.resolve(
        hasRecentData = cloneHasRecentData,
        transport = reportedCloneTransport,
    )
    val cloneTransport = tk.glucodata.CloneTransportPresentation.sensorTransport(
        cloneHealth.liveTransport,
    )
    // A watch-owned sensor is operational even though this phone's local BLE
    // callback is deliberately paused. A Clone record, however, is only
    // healthy while readings are actually arriving; transport connectivity by
    // itself must not make a silent Clone look enabled.
    val isStreaming = when {
        sensor.isCloneSource -> cloneHealth.isReceiving
        else -> isLocallyStreaming || isHandedOff
    }
    // Visual Feedback: Darken card when disconnected/paused
    val containerColor = if (isStreaming) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    val contentAlpha = if (isStreaming) 1f else 0.9f
    var bleErrorNow by remember(sensor.connectionStatusAtMs) {
        mutableLongStateOf(System.currentTimeMillis())
    }
    LaunchedEffect(sensor.connectionStatusAtMs) {
        while (sensor.connectionStatusAtMs > 0L) {
            bleErrorNow = System.currentTimeMillis()
            val remaining = BLE_ERROR_CARD_WINDOW_MS -
                (bleErrorNow - sensor.connectionStatusAtMs).coerceAtLeast(0L)
            if (remaining < 0L) break
            delay(min(60_000L, remaining + 1L).coerceAtLeast(1_000L))
        }
    }


    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 0.dp, vertical = 4.dp), 
        colors = CardDefaults.cardColors(containerColor = containerColor),
        shape = RoundedCornerShape(28.dp) 
    ) {
        // The lifetime fill is not on the card itself: it lives in the name's pill
        // (restricted) or the wear bar above the dates (full card).
        Box(modifier = Modifier.fillMaxSize()) {
            // Content layer with the colour indicator
            Row(modifier = Modifier.fillMaxWidth().padding(0.dp).alpha(contentAlpha)) {
                // Color indicator bar - shows sensor's assigned color
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .fillMaxHeight()
                        .background(
                            sensorTint.copy(alpha = if (sensor.isActive) 1f else 0.4f),
                            RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp)
                        )
                )

                Column(modifier = Modifier.padding(16.dp).weight(1f)) {
                    // Says what the play button undid, in the same word the drivers use.
                    val pausedText = stringResource(R.string.sensor_status_paused)

                    val title = SensorDisplayName.serialLabel(sensor.sensorType, sensor.serial)
                        ?: sensor.displayName.ifBlank { sensor.serial }
                    val badge = remember(sensor.vendor, sensor.sensorType, sensor.vendorModel, sensor.vendorBrand) {
                        sensorBadge(sensor.vendor, sensor.sensorType, sensor.vendorModel, sensor.vendorBrand)
                    }
                    val canToggleEnabled = sensorCount > 1
                    // Null when the start is unset: nothing about the wear is shown then.
                    val life = tk.glucodata.ui.restricted.sensorLife(sensor)

                    // Identity and the controls that belong to it stay together on the left; the
                    // pause button is the one thing pinned to the far edge.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // A Clone record is identified the way every other card is: the
                        // model tile and the name, with the display check inside the name
                        // control. Two cards that both read "Clone" told the user nothing;
                        // the route they arrive by belongs on the status line, not in the
                        // title.
                        SensorModelBadge(
                            badge = badge,
                            vendor = sensor.vendor,
                            color = sensorTint,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        SensorIdentityControl(
                            name = title,
                            selected = sensor.isSelectedForDisplay,
                            selectable = canToggleEnabled && !restricted,
                            color = sensorTint,
                            onToggle = { viewModel.toggleDisplaySelection(sensor.serial) },
                            onPickColor = { showColorSheet = true },
                            colorPickable = !restricted,
                            // Restricted, the pill has the room for the day of wear; with the
                            // colour and pause controls beside it, the wear bar below carries it.
                            life = life?.takeIf { restricted },
                            modifier = Modifier.weight(1f),
                        )
                        val cloneWithoutControl = sensor.isCloneSource && !sensor.canTakeOverClone
                        if (!cloneWithoutControl && !restricted) {
                            Spacer(modifier = Modifier.width(8.dp))
                        }

                        if (restricted) {
                            // No controls here: the day of wear is inside the name's pill.
                        } else if (isHandedOff && !sensor.isCloneSource) {
                            IconButtonTooltip(stringResource(R.string.return_sensor_to_phone)) {
                                // A filled icon button, not a background behind a plain one: the
                                // container itself takes the press shape.
                                FilledIconButton(
                                    onClick = { viewModel.returnSensorToPhone(sensor.serial) },
                                    modifier = Modifier.size(DeviceHeaderButtonDefaults.Width, DeviceHeaderButtonDefaults.Height),
                                    shapes = IconButtonDefaults.shapes(shape = DeviceHeaderButtonDefaults.Shape),
                                    colors = IconButtonDefaults.filledIconButtonColors(
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ),
                                ) {
                                    Icon(
                                        imageVector = Symbols.PhoneAndroidFilled,
                                        contentDescription = stringResource(R.string.return_sensor_to_phone),
                                        modifier = Modifier.size(24.dp),
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                        } else if (cloneWithoutControl) {
                            // Nothing this phone could read it with: no button.
                        } else if (sensor.isCloneSource || sensor.isCloneTakenOver) {
                            // Nothing to pause on a sensor another phone is wearing. The slot
                            // moves the sensor between the sender and this phone instead, as
                            // the watch's take-over does. The watch's return comes first: a
                            // taken-over sensor sitting on the watch has to come back here
                            // before it can go back to the sender.
                            val label = stringResource(
                                if (sensor.isCloneSource) R.string.clone_take_over_sensor
                                else R.string.clone_return_sensor_to_sender
                            )
                            IconButtonTooltip(label) {
                                FilledIconButton(
                                    onClick = {
                                        if (sensor.isCloneSource) {
                                            viewModel.takeOverCloneSensor(sensor.serial)
                                        } else {
                                            viewModel.handBackCloneSensor(sensor.serial)
                                        }
                                    },
                                    modifier = Modifier.size(DeviceHeaderButtonDefaults.Width, DeviceHeaderButtonDefaults.Height),
                                    shapes = IconButtonDefaults.shapes(shape = DeviceHeaderButtonDefaults.Shape),
                                    colors = IconButtonDefaults.filledIconButtonColors(
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ),
                                ) {
                                    Icon(
                                        imageVector = if (sensor.isCloneSource) Symbols.BluetoothFilled else Symbols.SwapHorizFilled,
                                        contentDescription = label,
                                        modifier = Modifier.size(24.dp),
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                        } else {
                            // Show Pause while running, Play once stopped. A paused sensor gets
                            // the accent container so the way back to streaming is the loud thing.
                            IconButtonTooltip(
                                stringResource(if (isLocallyEnabled) R.string.sensor_pause_streaming else R.string.sensor_resume_streaming)
                            ) {
                                FilledIconButton(
                                    onClick = {
                                        if (isLocallyEnabled) {
                                            android.util.Log.d("SensorCard", "Pause button clicked for: ${sensor.serial}")
                                            viewModel.disconnectSensor(sensor.serial)
                                        } else {
                                            android.util.Log.d("SensorCard", "Play button clicked for: ${sensor.serial}")
                                            viewModel.reconnectSensor(sensor.serial, false)
                                        }
                                    },
                                    modifier = Modifier.size(DeviceHeaderButtonDefaults.Width, DeviceHeaderButtonDefaults.Height),
                                    shapes = IconButtonDefaults.shapes(shape = DeviceHeaderButtonDefaults.Shape),
                                    colors = IconButtonDefaults.filledIconButtonColors(
                                        containerColor = if (isLocallyEnabled) {
                                            sensorQuietButtonContainer()
                                        } else {
                                            MaterialTheme.colorScheme.primaryContainer
                                        },
                                    ),
                                ) {
                                    Icon(
                                        imageVector = if (isLocallyEnabled) Symbols.PauseFilled else Symbols.PlayArrowFilled,
                                        contentDescription = stringResource(
                                            if (isLocallyEnabled) R.string.sensor_pause_streaming
                                            else R.string.sensor_resume_streaming
                                        ),
                                        modifier = Modifier.size(24.dp),
                                        tint = if (isLocallyEnabled) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // One status line, not two: a paused sensor's last connection state is stale
                    // trivia, so the paused label takes the slot instead of sitting in the header
                    // repeating what the play button already says.
                    val sensorStatusText = when {
                        sensor.isCloneSource && !cloneHasRecentData -> stringResource(R.string.nodata)
                        !sensor.isCloneSource && !isHandedOff && !isLocallyEnabled -> pausedText
                        // statusTextRes only knows connected from reconnecting, and
                        // it reads the ICE generation, which is unknown often enough
                        // that a Clone showing a reading from thirty seconds ago still
                        // claimed to be reconnecting. What the line is for is whether
                        // readings are arriving, and the stale check above already
                        // answers that; the route itself has its own row.
                        sensor.isCloneSource ->
                            stringResource(R.string.clone_transport_connected)
                        sensor.detailedStatus.isNotEmpty() -> sensor.detailedStatus
                        sensor.connectionStatus.isNotEmpty() -> sensor.connectionStatus
                        else -> null
                    }
                    // A sensor the phone has not reached for a while turns the whole line into
                    // what to do about it; one that is linked but silent swaps its stale value
                    // for how long it has been waiting.
                    val reachState = rememberSensorReach(sensor.serial, currentSnapshot?.timeMillis ?: 0L)
                    val outOfReach = !sensor.isCloneSource && reachState.reach == tk.glucodata.drivers.SensorReach.OUT_OF_REACH
                    val quiet = !sensor.isCloneSource && reachState.reach == tk.glucodata.drivers.SensorReach.QUIET
                    val reachFadeIn = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
                    val reachFadeOut = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
                    val reachResize = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntSize>()
                    if (currentSnapshot != null || sensorStatusText != null || outOfReach) {
                        Spacer(modifier = Modifier.height(12.dp))
                        AnimatedContent(
                            targetState = outOfReach,
                            transitionSpec = {
                                (fadeIn(reachFadeIn) togetherWith fadeOut(reachFadeOut))
                                    .using(SizeTransform(clip = false) { _, _ -> reachResize })
                            },
                            label = "sensorReachLine",
                        ) { lost ->
                        if (lost) {
                            // The line's two chips grown to one height: how long since the last
                            // reading (not the stale value), and the Bluetooth chip spread over
                            // the status text.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(androidx.compose.foundation.layout.IntrinsicSize.Min),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (reachState.lastReadingMs > 0L) {
                                    SensorSilenceAgeChip(
                                        lastReadingMs = reachState.lastReadingMs,
                                        accentColor = sensorTint,
                                        modifier = Modifier.fillMaxHeight(),
                                    )
                                }
                                SensorOutOfReachChip(
                                    state = reachState,
                                    host = SensorReachPromptHost.SENSOR_CARD,
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                )
                            }
                        } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            currentSnapshot?.let { snapshot ->
                                AnimatedContent(
                                    targetState = quiet,
                                    transitionSpec = {
                                        (fadeIn(reachFadeIn) togetherWith fadeOut(reachFadeOut))
                                            .using(SizeTransform(clip = false) { _, _ -> reachResize })
                                    },
                                    label = "sensorReadingChip",
                                ) { waiting ->
                                    if (waiting) {
                                        SensorQuietChip(lastReadingMs = snapshot.timeMillis)
                                    } else {
                                        SensorCurrentValueChip(
                                            snapshot = snapshot,
                                            accentColor = sensorTint
                                        )
                                    }
                                }
                            }
                            if (sensor.isCloneSource) {
                                CloneSourceMark(
                                    transport = cloneTransport,
                                    showLabel = false,
                                    tint = if (cloneHasRecentData) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                    iconSize = 18.dp,
                                )
                            }
                            (if (quiet) stringResource(R.string.sensor_waiting_for_reading) else sensorStatusText)?.let { status ->
                                SensorStatusText(
                                    status = status,
                                    color = if (sensor.isCloneSource && !cloneHasRecentData) {
                                        MaterialTheme.colorScheme.error
                                    } else if (isStreaming) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else if (!sensor.isCloneSource && !isHandedOff && isLocallyEnabled && (
                                            status.equals(stringResource(R.string.status_disconnected), ignoreCase = true) ||
                                                status.equals(stringResource(R.string.lossofsignal), ignoreCase = true)
                                            )
                                    ) {
                                        // A dead link says so in the error colour, as its mark does.
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            } ?: Spacer(modifier = Modifier.weight(1f))
                            // The link itself, at the far end of the line: up with its signal
                            // level, down, or neither yet. Only for a sensor this phone's own
                            // radio reads and has not been told to leave alone.
                            if (!restricted && !sensor.isCloneSource && !isHandedOff && isLocallyEnabled) {
                                // The driver's own word wins: an enabled sensor counts as
                                // streaming even while its link is down.
                                val linkDown = sensorStatusText != null && (
                                    sensorStatusText.equals(stringResource(R.string.status_disconnected), ignoreCase = true) ||
                                        sensorStatusText.equals(stringResource(R.string.lossofsignal), ignoreCase = true)
                                    )
                                SensorLinkMark(
                                    state = when {
                                        linkDown -> SensorLinkState.DOWN
                                        // Between links the last signal level is history, not signal.
                                        reachState.linkUp == false -> SensorLinkState.SEARCHING
                                        isStreaming -> SensorLinkState.UP
                                        else -> SensorLinkState.WAITING
                                    },
                                    rssi = sensor.rssi.takeIf { it in -120..-1 },
                                    accent = sensorTint,
                                )
                            }
                        }
                        }
                        }
                    }
//                } // Close Column (content)
//                } // Close Column (content)
//            } // Close Row (color indicator wrapper)
//            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (!restricted) {
            // The wear bar, Started and Ends sit on top of the details as one stacked group.
            if (life != null) {
                Spacer(modifier = Modifier.height(16.dp))
                tk.glucodata.ui.restricted.SensorWear(life)
                Spacer(modifier = Modifier.height(2.dp))
            } else {
                Spacer(modifier = Modifier.height(16.dp))
            }
            // Open stays open: the choice is kept across sensors and restarts.
            val detailsExpanded = SensorCardDetails.expanded(context, sensor.serial)
            val setDetailsExpanded = { expanded: Boolean -> SensorCardDetails.setExpanded(context, sensor.serial, expanded) }
            // Open, the rows sit a step back from the line they came out of.
            val detailsColor by animateColorAsState(
                targetValue = if (detailsExpanded) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer,
                animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                label = "sensorDetailsColor",
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = if (life != null) {
                    RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
                } else {
                    RoundedCornerShape(12.dp)
                },
                color = detailsColor,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    // The details are reference material, so they stay folded behind one line
                    // that names the sensor's model and firmware until someone asks for them.
                    val detailSummary = listOf(
                        sensor.vendorModel,
                        sensor.vendorFirmware.let {
                            if (it.isEmpty() || it.startsWith("v", ignoreCase = true)) it else "v$it"
                        },
                    ).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { sensor.deviceAddress }
                    // The one figure worth seeing without opening: how much battery is left.
                    val batterySummary = when {
                        sensor.batteryPercent >= 0 -> "${sensor.batteryPercent}%"
                        sensor.batteryMillivolts > 0 -> String.format(java.util.Locale.getDefault(), "%.2f V", sensor.batteryMillivolts / 1000.0)
                        else -> null
                    }
                    val detailsFadeIn = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
                    val detailsFadeOut = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
                    val detailsResize = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntSize>()
                    // The line and the rows are one thing in two states: the line turns into the
                    // rows in place, and a tap anywhere on the rows turns them back.
                    AnimatedContent(
                        targetState = detailsExpanded,
                        transitionSpec = {
                            fadeIn(detailsFadeIn)
                                .togetherWith(fadeOut(detailsFadeOut))
                                .using(androidx.compose.animation.SizeTransform(clip = true) { _, _ -> detailsResize })
                        },
                        contentAlignment = Alignment.TopStart,
                        label = "sensorDetails",
                    ) { detailsOpen ->
                    if (!detailsOpen) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { setDetailsExpanded(true) }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Symbols.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = detailSummary,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (batterySummary != null) {
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.sensor_battery_voltage),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = batterySummary,
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Icon(
                            imageVector = Symbols.ExpandMoreFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    } else {
                    SensorDetailList(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { setDetailsExpanded(false) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    ) { table ->
                        // Clean Label-Value rows. In the table a wrapped value keeps to the end edge.
                        val labelStyle = MaterialTheme.typography.labelMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val valueStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = if (table) androidx.compose.ui.text.style.TextAlign.End else androidx.compose.ui.text.style.TextAlign.Start,
                            // Balanced: a wrapped value splits into lines of about even length
                            // instead of a full line and a stray word.
                            lineBreak = androidx.compose.ui.text.style.LineBreak.Heading,
                        )
                        var batteryRefreshAnimation by remember(sensor.serial) { mutableIntStateOf(0) }

                        @Composable
                        fun DataRow(
                            label: String,
                            value: String,
                            onClick: (() -> Unit)? = null,
                            valueAnimationKey: Int? = null,
                        ) {
                            // A pair: the label, then its value. A tappable row answers on both.
                            val tap = if (onClick != null) {
                                Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = onClick,
                                )
                            } else {
                                Modifier
                            }
                            Text(
                                text = label,
                                style = labelStyle,
                                modifier = tap,
                            )
                            if (valueAnimationKey == null) {
                                Text(
                                    text = value,
                                    style = valueStyle,
                                    modifier = tap,
                                )
                            } else {
                                AnimatedContent(
                                    targetState = value to valueAnimationKey,
                                    transitionSpec = {
                                        (fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 3 })
                                            .togetherWith(
                                                fadeOut(tween(120)) + slideOutVertically(tween(120)) { -it / 3 },
                                            )
                                    },
                                    label = "sensorBatteryValue",
                                    modifier = tap,
                                ) { (animatedValue, _) ->
                                    Text(text = animatedValue, style = valueStyle)
                                }
                            }
                        }

                        val connectedStatus = stringResource(R.string.status_connected)
                        val errorEventAt = bleErrorEventTimeForDisplay(
                            sensor.connectionStatusAtMs,
                            bleErrorNow,
                        )
                        // A Clone record's link health is the mirror's, not this radio's;
                        // a BLE error here would be the sending phone's to show.
                        if (!sensor.isCloneSource &&
                            errorEventAt != null &&
                            sensor.connectionStatus.isNotEmpty() &&
                            !sensor.connectionStatus.equals(connectedStatus, ignoreCase = true)
                        ) {
                            DataRow(
                                stringResource(R.string.last_ble_error),
                                bleErrorValue(
                                    sensor.connectionStatus,
                                    DateUtils.getRelativeTimeSpanString(
                                        errorEventAt,
                                        bleErrorNow,
                                        DateUtils.MINUTE_IN_MILLIS,
                                    ),
                                ),
                            )
                        } else if (!sensor.isCloneSource &&
                            sensor.connectionStatusAtMs <= 0L &&
                            sensor.connectionStatus.isNotEmpty() &&
                            !sensor.connectionStatus.equals(connectedStatus, ignoreCase = true)
                        ) {
                            // Managed drivers can publish a current diagnostic status without an
                            // event timestamp. Keep that live status; only timestamped history ages
                            // off after the one-hour card window.
                            DataRow(stringResource(R.string.last_ble_status), sensor.connectionStatus)
                        }
                        if (sensor.isSensorExpired) {
                            run {
                                Text(stringResource(R.string.status), style = labelStyle)
                                Text(
                                    stringResource(R.string.sensor_expired_text),
                                    style = MaterialTheme.typography.bodyMediumEmphasized.copy(
                                        color = MaterialTheme.colorScheme.error
                                    )
                                )
                            }
                        }

                        if (!sensor.isCloneSource && sensor.sensorErrorCode != 0) {
                            DataRow(
                                stringResource(R.string.sensor_error_code),
                                sensor.sensorErrorCode.toString(),
                            )
                        }
                        // The tiles above the block say when the sensor started and ends, how long is
                        // left and which day of wear this is. A row is kept only for an end date the
                        // tiles do not show; with no usable start there are no tiles, and the sensor's
                        // own figures stay as rows.
                        val officialEndText = when {
                            sensor.officialEndMs > 0 -> formatSensorTime(sensor.officialEndMs.toString())
                            sensor.officialEnd.isNotEmpty() -> formatSensorTime(sensor.officialEnd)
                            else -> null
                        }
                        val expectedEndText = when {
                            sensor.expectedEndMs > 0 -> formatSensorTime(sensor.expectedEndMs.toString())
                            sensor.expectedEnd.isNotEmpty() -> formatSensorTime(sensor.expectedEnd)
                            else -> null
                        }
                        val tileEndText = life?.let { formatSensorTime(it.endMs.toString()) }
                        if (officialEndText != null && officialEndText != tileEndText) {
                            DataRow(stringResource(R.string.sensor_ends_officially), officialEndText)
                        }
                        if (expectedEndText != null && expectedEndText != officialEndText && expectedEndText != tileEndText) {
                            DataRow(stringResource(R.string.sensor_expected_end), expectedEndText)
                        }
                        if (life == null) {
                            if (sensor.sensorRemainingHours >= 0) {
                                val remainText = when {
                                    sensor.isSensorExpired -> stringResource(R.string.expired)
                                    sensor.sensorRemainingHours <= 0 -> stringResource(R.string.expired)
                                    // The row is labelled "Remaining", so the value is just the duration.
                                    sensor.sensorRemainingHours <= 24 -> stringResource(R.string.sensor_age_hours, sensor.sensorRemainingHours)
                                    else -> {
                                        val days = sensor.sensorRemainingHours / 24
                                        val hours = sensor.sensorRemainingHours % 24
                                        stringResource(R.string.days_hours_remaining, days, hours)
                                    }
                                }
                                val remainColor = when {
                                    sensor.isSensorExpired || sensor.sensorRemainingHours <= 0 -> MaterialTheme.colorScheme.error
                                    sensor.sensorRemainingHours <= 24 -> MaterialTheme.colorScheme.error
                                    sensor.sensorRemainingHours <= 48 -> MaterialTheme.colorScheme.tertiary
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                run {
                                    Text(stringResource(R.string.sensor_life), style = labelStyle)
                                    Text(
                                        remainText,
                                        style = (if (sensor.sensorRemainingHours <= 24) MaterialTheme.typography.bodyMediumEmphasized else valueStyle)
                                            .copy(color = remainColor)
                                    )
                                }
                            }

                            if (sensor.sensorAgeHours >= 0) {
                                val ageText = if (sensor.sensorAgeHours < 24) {
                                    stringResource(R.string.sensor_age_hours, sensor.sensorAgeHours)
                                } else {
                                    val days = sensor.sensorAgeHours / 24
                                    val hours = sensor.sensorAgeHours % 24
                                    stringResource(R.string.sensor_age_days_hours, days, hours)
                                }
                                DataRow(stringResource(R.string.sensor_age), ageText)
                            }
                        }

                        if (sensor.isAnytime && sensor.batteryMillivolts > 0) {
                            // Anytime: surface both percent and voltage — voltage is the
                            // health-critical metric (low-battery cutoff is 4.05 V on CT3).
                            val voltsText = String.format(java.util.Locale.getDefault(), "%.2f V", sensor.batteryMillivolts / 1000.0)
                            val combined = if (sensor.batteryPercent >= 0) {
                                "${sensor.batteryPercent}% · $voltsText"
                            } else {
                                voltsText
                            }
                            DataRow(stringResource(R.string.sensor_battery_voltage), combined)
                        } else if (sensor.batteryPercent >= 0) {
                            val refreshBattery = if (sensor.isSibionics && sensor.isVendorConnected) {
                                {
                                    if (viewModel.refreshSensorBattery(sensor.serial)) {
                                        batteryRefreshAnimation++
                                    }
                                }
                            } else {
                                null
                            }
                            DataRow(
                                label = stringResource(R.string.sensor_battery_voltage),
                                value = "${sensor.batteryPercent}%",
                                onClick = refreshBattery,
                                valueAnimationKey = if (sensor.isSibionics) batteryRefreshAnimation else null,
                            )
                        } else if (sensor.batteryMillivolts > 0) {
                            DataRow(stringResource(R.string.sensor_battery_voltage), String.format(java.util.Locale.getDefault(), "%.3f V", sensor.batteryMillivolts / 1000.0))
                        }

                        if (sensor.vendorModel.isNotEmpty()) {
                            DataRow(stringResource(R.string.model), sensor.vendorModel)
                        }
                        if (sensor.sensorDetailTelemetry.isNotBlank()) {
                            DataRow(
                                stringResource(if (sensor.isIcan) R.string.ican_calibration_marker else R.string.anytime_sensor_telemetry),
                                sensor.sensorDetailTelemetry
                            )
                        }
                        if (sensor.isIcan && sensor.factoryCalibrationInstalled != null) {
                            DataRow(
                                stringResource(R.string.ican_calibration_status),
                                stringResource(
                                    if (sensor.factoryCalibrationInstalled == true) {
                                        R.string.ican_calibration_installed
                                    } else {
                                        R.string.ican_calibration_not_installed
                                    }
                                )
                            )
                        }
                        if (sensor.vendorFirmware.isNotEmpty()) {
                            val firmwareText = if (sensor.vendorFirmware.startsWith("v", ignoreCase = true)) {
                                sensor.vendorFirmware
                            } else {
                                "v${sensor.vendorFirmware}"
                            }
                            DataRow(stringResource(R.string.firmware), firmwareText)
                        }
                        if (sensor.dexcomPairingCode.isNotEmpty()) {
                            DataRow(stringResource(R.string.dexcom_pairing_code), sensor.dexcomPairingCode)
                        }
                        // A mirrored sensor may never have resolved an address on this phone;
                        // a row saying "Unknown" is a row saying nothing.
                        if (!(sensor.isCloneSource && sensor.deviceAddress.equals("Unknown", ignoreCase = true))) {
                            DataRow(stringResource(R.string.sensor_address), sensor.deviceAddress)
                        }
                    }
                    }
                    }

                    // Inset and softened: this separates two parts of one card, and at full
                    // strength edge to edge it read as a rule between two cards instead.
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { connectionLogExpanded = !connectionLogExpanded }
                            // A whole-width row that only toggles one thing can afford the list
                            // item's own height, and it is the easiest thing on the card to hit.
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Symbols.HistoryFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.sensor_connection_log),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = Symbols.ExpandMoreFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(20.dp)
                                .rotate(if (connectionLogExpanded) 180f else 0f),
                        )
                    }
                    AnimatedVisibility(
                        visible = connectionLogExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        // The taller header already spaces the log off the rows above, so the
                        // gap that matters is the one under it -- and Copy/Share bring their own.
                        Box(modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 4.dp)) {
                            SensorTraceLog(sensor)
                        }
                    }

                }
            }
            Spacer(modifier = Modifier.height(16.dp))

            // Edit 79 rev: Sensor Data Mode — ConnectedButtonGroup
            // Libre 1/2 export their two lanes as Stream (Auto) and the sensor's own
            // 15-minute History (Raw), so the same four modes switch between them.
            val isLibreStreamHistory = sensor.hasLibreHistoryLane
            if (sensor.isSibionics || sensor.supportsDisplayModes || isLibreStreamHistory) {
                Text(
                    stringResource(R.string.data_mode),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(16.dp))
                val modeLabels = if (isLibreStreamHistory) listOf(
                    stringResource(R.string.streamname),
                    stringResource(R.string.historyname),
                    stringResource(R.string.stream_history_mode),
                    stringResource(R.string.history_stream_mode)
                ) else listOf(
                    stringResource(R.string.auto),
                    stringResource(R.string.raw),
                    stringResource(R.string.auto_raw),
                    stringResource(R.string.raw_auto)
                )
                ConnectedButtonGroup(
                    options = modeLabels.indices.toList(),
                    selectedOption = sensor.viewMode,
                    onOptionSelected = { viewModel.setCalibrationMode(sensor.serial, it) },
                    labelText = { modeLabels[it] },
                    label = {
                        Text(
                            text = modeLabels[it],
                            maxLines = 1,
                            softWrap = false,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedContentColor = MaterialTheme.colorScheme.onPrimary,
                    unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurface
                )
                if (isLibreStreamHistory) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.libre_history_mode_caption),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(20.dp))

                // Both managed algorithms replace the Auto lane; pure Raw hides this entry.
                if ((sensor.isSibionics || sensor.isAidex) && sensor.viewMode != 1) {
                    val calibrationEnabled = sensor.customCalIndex and 1 != 0
                    val baseAlgorithm = if (sensor.isAidex) stringResource(
                        if (sensor.customCalIndex and 8 != 0) R.string.sibionics_adaptive_v2 else R.string.aidex_stock_calibration
                    ) else stringResource(
                        when (sensor.customCalIndex and 14) {
                            2 -> R.string.sibionics_state_algorithm
                            4 -> R.string.sibionics_balanced_algorithm
                            6 -> R.string.sibionics_responsive_algorithm
                            8 -> R.string.sibionics_adaptive_v2
                            else -> R.string.sibionics_stock_algorithm_desc
                        }
                    )
                    val calSubtitle = if (calibrationEnabled) {
                        "$baseAlgorithm • ${stringResource(R.string.calibration)}"
                    } else baseAlgorithm
                    FilledTonalButton(
                        onClick = {
                            if (sensor.isAidex) showAiDexAlgorithmSheet = true else showSibionicsCalSheet = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(
                            shape = RoundedCornerShape(12.dp),
                            pressedShape = RoundedCornerShape(8.dp),
                        ),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Symbols.TuneFilled,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.auto_calibration_mode),
                                    style = MaterialTheme.typography.titleMedium)
                                Text(
                                    calSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (sensor.customCalIndex != 0) MaterialTheme.colorScheme.tertiary
                                           else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Icon(
                                imageVector = Symbols.KeyboardArrowRightFilled,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
//                    Spacer(modifier = Modifier.height(8.dp))
                }
            }

            if (sensor.isFutan) {
                val activeInterval = tk.glucodata.drivers.futan.FutanUpdateInterval
                    .fromSeconds(sensor.updateIntervalSeconds)
                val intervalLabel = stringResource(
                    when (activeInterval) {
                        tk.glucodata.drivers.futan.FutanUpdateInterval.SEC_15 -> R.string.futan_update_interval_15s
                        tk.glucodata.drivers.futan.FutanUpdateInterval.SEC_30 -> R.string.futan_update_interval_30s
                        tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_1 -> R.string.futan_update_interval_1m
                        tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_2 -> R.string.futan_update_interval_2m
                        tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_3 -> R.string.futan_update_interval_3m
                        tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_5 -> R.string.futan_update_interval_5m
                    },
                )
                Surface(
                    onClick = { showFutanUpdateIntervalSheet = true },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Symbols.ScheduleFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.futan_update_interval_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = intervalLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (activeInterval != tk.glucodata.drivers.futan.FutanUpdateInterval.MIN_5) {
                                    MaterialTheme.colorScheme.tertiary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Icon(
                            imageVector = Symbols.KeyboardArrowRightFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }


            // Edit 79: Auto-calibration and auto-reset controls moved to Sibionics Calibration bottom sheet.

            // --- ACTION BUTTONS (Always Visible) ---
            Spacer(modifier = Modifier.height(8.dp))

            // AiDex: Calibration history list, then Calibrate button, then Reset | Pair/Unpair row
            if (sensor.isAidex) {

                // Full-width Calibrate button — disabled when vendor BLE is not connected
                val canCalibrate = sensor.isVendorConnected
                FilledTonalButton(
                    onClick = { showSensorCalibrateDialog = true },
                    enabled = canCalibrate,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.BloodtypeFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (canCalibrate) stringResource(R.string.calibrate_action) else stringResource(R.string.calibrate_connect_first),
                        // The disabled label is a sentence; at larger text it wraps rather than
                        // being cut off mid-word.
                        maxLines = 2,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                // Calibration history — show previous calibrations from the sensor
                if (sensor.vendorCalibrations.isNotEmpty()) {
                    val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
                    val calDateFormat = java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.getDefault())
                    val calCount = sensor.vendorCalibrations.size
                    val collapsible = calCount > 3
                    var calExpanded by rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
                    // Newest first — reverse so most recent calibrations appear at the top
//                    val allCalsReversed = sensor.vendorCalibrations()
                    val visibleCals = if (collapsible && !calExpanded) {
                        sensor.vendorCalibrations.take(3)
                    } else {
                        sensor.vendorCalibrations
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        tonalElevation = 1.dp
                    ) {
                        Column(
                            modifier = Modifier.animateContentSize()
                        ) {
                            visibleCals.forEachIndexed { idx, cal ->
                                // Divider between rows, but NOT after the last visible row
                                if (idx > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                }
                                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val displayGlucose = tk.glucodata.ui.util.GlucoseFormatter.formatFromMgDl(
                                            cal.referenceGlucoseMgDl.toFloat(),
                                            isMmol
                                        )
                                        Text(
                                            text = displayGlucose,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        val timeText = if (cal.timestampMs > 0) {
                                            calDateFormat.format(java.util.Date(cal.timestampMs))
                                        } else {
                                            "${cal.timeOffsetMinutes}m"
                                        }
                                        Text(
                                            text = timeText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.padding(top = 2.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.calibration_cf_value, "%.2f".format(cal.cf)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = stringResource(R.string.calibration_offset_value, "%.2f".format(cal.offset)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            // Expand/collapse at BOTTOM — no extra padding, rounded bottom corners
                            if (collapsible) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
                                        .clickable { calExpanded = !calExpanded }
                                        .heightIn(min = 48.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (calExpanded) {
                                            stringResource(R.string.show_less)
                                        } else {
                                            stringResource(R.string.show_all_count, calCount)
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = if (calExpanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Edit 78: Bias correction toggle moved to the Reset & Correction bottom sheet.
                // No inline toggle here — it was clipped by the card container and had
                // touch target issues. Users access it via the Reset button now.


                // Edit 74: Reset (left, smaller) | Unpair/Pair (right, takes the rest)
                // Unpair/Pair is more important — it's the primary action for AiDex sensor management.
                tk.glucodata.ui.components.AdaptiveButtonRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    lastFills = true
                ) {
                    // Edit 78: Reset button — opens bottom sheet. Shows tertiary tint when
                    // bias correction is active so the user knows something is going on.
                    // Firmware 1.8.3+ refuses the reset; the button stays only while a bias
                    // correction is running, so it can still be switched off.
                    if (sensor.supportsHardwareReset || sensor.resetCompensationActive) FilledTonalButton(
                        onClick = { showAiDexClearDialog = true },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (sensor.resetCompensationActive)
                                MaterialTheme.colorScheme.tertiaryContainer
                            else
                                MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = if (sensor.resetCompensationActive)
                                MaterialTheme.colorScheme.onTertiaryContainer
                            else
                                MaterialTheme.colorScheme.onSecondaryContainer
                        ),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(
                            imageVector = Symbols.RestartAltFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            if (sensor.resetCompensationActive) stringResource(R.string.correcting) else stringResource(R.string.resettitle),
                            maxLines = 1
                        )
                    }
                    // Pair / Unpair split button — right (weight 1f, prominent). Its trailing
                    // half is the pairing-key backup, coloured by whether a verified key is held.
                    val hasExportablePairKey = remember(sensor.serial, sensor.isVendorPaired) {
                        tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault
                            .exportPayload(context, sensor.serial) != null
                    }
                    AiDexPairSplitButton(
                        paired = sensor.isVendorPaired,
                        keyHeld = hasExportablePairKey,
                        onLeadingClick = {
                            if (sensor.isVendorPaired) {
                                showAiDexUnpairDialog = true
                            } else {
                                viewModel.rePairAiDexSensor(sensor.serial)
                            }
                        },
                        onKeyClick = {
                            if (hasExportablePairKey) {
                                showAiDexKeyBackupDialog = true
                            } else {
                                aiDexKeyImportLauncher.launch(arrayOf("text/plain", "application/octet-stream"))
                            }
                        },
                    )
                }
            }

            // Row 1: Unified Reset Button (Sibionics only - full width, styled like "Previous calibrations")
            if (sensor.isSibionics) {
                FilledTonalButton(
                    onClick = { showUnifiedResetDialog = true },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.SettingsBackupRestoreFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.reset_sensor))
                }

                if (sensor.isSibionics2) {
                    val isAutoResetEnabled = sensor.autoResetDays in 1..22
                    var daysValue by remember(sensor.serial, sensor.autoResetDays) {
                        mutableIntStateOf(sensor.autoResetDays.takeIf { it in 1..22 } ?: 22)
                    }
                    fun setAutoResetEnabled(enabled: Boolean) {
                        viewModel.setAutoResetDays(sensor.serial, if (enabled) daysValue else 300)
                    }
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                // The content column starts after the 4 dp sensor rail and has
                                // another 16 dp inset. Expand asymmetrically through both while
                                // keeping the row contents on the original 20/16 dp grid.
                                .requiredWidth(maxWidth + 36.dp)
                                .offset(x = (-2).dp)
                                .toggleable(
                                    value = isAutoResetEnabled,
                                    role = Role.Switch,
                                    onValueChange = ::setAutoResetEnabled,
                                )
                                .heightIn(min = 56.dp)
                                .padding(start = 20.dp, end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Long labels (de: "Automatisches Zurücksetzen") wrap to a second
                            // line instead of pushing the stepper onto its own row.
                            Text(
                                text = stringResource(R.string.auto_reset_title),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            )
                            if (isAutoResetEnabled) {
                                Surface(
                                    shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.padding(end = 8.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 2.dp),
                                    ) {
                                        IconButtonTooltip(stringResource(R.string.outbound_api_decrease_value)) {
                                            IconButton(
                                                onClick = {
                                                    if (daysValue > 1) {
                                                        daysValue--
                                                        viewModel.setAutoResetDays(sensor.serial, daysValue)
                                                    }
                                                },
                                                enabled = daysValue > 1,
                                                modifier = Modifier.size(40.dp),
                                                shapes = IconButtonDefaults.shapes(),
                                            ) {
                                                Icon(
                                                    imageVector = Symbols.RemoveFilled,
                                                    contentDescription = stringResource(R.string.outbound_api_decrease_value),
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                        Surface(
                                            shape = MaterialTheme.shapes.medium,
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.auto_reset_days, daysValue),
                                                style = MaterialTheme.typography.labelLargeEmphasized,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            )
                                        }
                                        IconButtonTooltip(stringResource(R.string.outbound_api_increase_value)) {
                                            IconButton(
                                                onClick = {
                                                    if (daysValue < 22) {
                                                        daysValue++
                                                        viewModel.setAutoResetDays(sensor.serial, daysValue)
                                                    }
                                                },
                                                enabled = daysValue < 22,
                                                modifier = Modifier.size(40.dp),
                                                shapes = IconButtonDefaults.shapes(),
                                            ) {
                                                Icon(
                                                    imageVector = Symbols.AddFilled,
                                                    contentDescription = stringResource(R.string.outbound_api_increase_value),
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            StyledSwitch(
                                checked = isAutoResetEnabled,
                                onCheckedChange = null,
                            )
                        }
                    }
                }
            }

            if (sensor.isMq) {
                FilledTonalButton(
                    onClick = { showMqRestoreSheet = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.SettingsBackupRestoreFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.mq_fetch_calibration_action))
                }
                FilledTonalButton(
                    onClick = { showMqCalibrationSheet = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.EditFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.mq_manual_calibration_title))
                }
            }

            if (sensor.isMedtrum && sensor.supportsManualCalibration) {
                FilledTonalButton(
                    onClick = { showSensorCalibrateDialog = true },
                    enabled = sensor.isVendorConnected,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.BloodtypeFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (sensor.isVendorConnected) {
                            stringResource(R.string.calibrate_action)
                        } else {
                            stringResource(R.string.calibrate_connect_first)
                        },
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }

            if (sensor.isAnytime && sensor.supportsManualCalibration) {
                val warmupComplete = AnytimeCalibrationPolicy.canAcceptManualCalibration(sensor.sensorAgeHours)
                val canCalibrate = sensor.isVendorConnected && warmupComplete
                FilledTonalButton(
                    onClick = { showSensorCalibrateDialog = true },
                    enabled = canCalibrate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.BloodtypeFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = when {
                            !sensor.isVendorConnected -> stringResource(R.string.calibrate_connect_first)
                            !warmupComplete -> stringResource(R.string.calibrate_after_24h)
                            else -> stringResource(R.string.calibrate_action)
                        },
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }

                if (sensor.vendorCalibrations.any { it.source == ManagedSensorCalibrationSource.ANYTIME }) {
                    val isMmol = tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
                    val calDateFormat = java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.getDefault())
                    val anytimeCals = sensor.vendorCalibrations
                        .filter { it.source == ManagedSensorCalibrationSource.ANYTIME }
                    val calCount = anytimeCals.size
                    val collapsible = calCount > 3
                    var calExpanded by rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
                    val visibleCals = if (collapsible && !calExpanded) {
                        anytimeCals.take(3)
                    } else {
                        anytimeCals
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        tonalElevation = 1.dp
                    ) {
                        Column(modifier = Modifier.animateContentSize()) {
                            Text(
                                text = stringResource(R.string.previous_calibrations),
                                style = MaterialTheme.typography.labelMediumEmphasized,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                            visibleCals.forEachIndexed { idx, cal ->
                                if (idx > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                }
                                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val displayGlucose = tk.glucodata.ui.util.GlucoseFormatter.formatFromMgDl(
                                            cal.referenceGlucoseMgDl.toFloat(),
                                            isMmol
                                        )
                                        Text(
                                            text = displayGlucose,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        val timeText = if (cal.timestampMs > 0) {
                                            calDateFormat.format(java.util.Date(cal.timestampMs))
                                        } else {
                                            stringResource(R.string.anytime_calibration_target_reading, cal.index)
                                        }
                                        Text(
                                            text = timeText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.padding(top = 2.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.anytime_calibration_target_reading, cal.index),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = if (cal.appliedGlucoseId > 0) {
                                                stringResource(R.string.anytime_calibration_applied_reading, cal.appliedGlucoseId)
                                            } else {
                                                stringResource(R.string.anytime_calibration_pending_record)
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (cal.outputGlucoseMgDl > 0) {
                                        Text(
                                            text = stringResource(
                                                R.string.anytime_calibration_algorithm_output,
                                                tk.glucodata.ui.util.GlucoseFormatter.formatFromMgDl(
                                                    cal.outputGlucoseMgDl.toFloat(),
                                                    isMmol
                                                )
                                            ),
                                            modifier = Modifier.padding(top = 2.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            if (collapsible) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
                                        .clickable { calExpanded = !calExpanded }
                                        .heightIn(min = 48.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (calExpanded) {
                                            stringResource(R.string.show_less)
                                        } else {
                                            stringResource(R.string.show_all_count, calCount)
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = if (calExpanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (sensor.supportsClearCalibration) {
                    FilledTonalButton(
                        onClick = { showAnytimeClearCalibrationDialog = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        ),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(
                            imageVector = Symbols.DeleteFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.clear_calibrations_title),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (sensor.isAnytime) {
                val hasExportableCredentials = tk.glucodata.drivers.anytime.AnytimeRegistry
                    .exportCt5Credentials(context, sensor.serial) != null
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { showResetDialog = true },
                        enabled = sensor.isVendorConnected && sensor.supportsHardwareReset,
                        modifier = Modifier
                            .heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = Symbols.RestartAltFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.anytime_restart_action),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = { showAnytimeHistoryDialog = true },
                        enabled = sensor.isVendorConnected,
                        modifier = Modifier
                            .heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = Symbols.HistoryFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.anytime_history_action),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = { showAnytimeCredentialBackupDialog = true },
                        enabled = hasExportableCredentials,
                        modifier = Modifier
                            .heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = Symbols.KeyFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.export),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (!sensor.isAnytime && !sensor.isAidex && !sensor.isSibionics && sensor.supportsHardwareReset) {
                FilledTonalButton(
                    onClick = { showResetDialog = true },
                    enabled = sensor.isVendorConnected,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.SettingsBackupRestoreFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.reset_sensor))
                }
            }

            // The slot is this phone's own pairing; a Clone record or a sensor the watch
            // is reading has none here to move.
            if (sensor.dexcomBluetoothSlot != 0 && !sensor.isCloneSource &&
                sensor.handoffUiState == tk.glucodata.SensorHandoffUiState.NONE
            ) {
                FilledTonalButton(
                    onClick = { showDexcomSlotDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    ),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Icon(
                        imageVector = Symbols.BluetoothFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(
                            R.string.dexcom_slot_button,
                            tk.glucodata.ui.setup.dexcomSlotShortLabel(sensor.dexcomBluetoothSlot)
                        ),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }

            // Reconnect and Disconnect drive this device's own radio, which a Clone
            // record does not have: the sensor is on the sending phone. Offering them
            // here only invites two phones onto one transmitter.
            if (!sensor.isCloneSource) {
                // Disconnect is the action this row is for, so it takes the width and the
                // label. Reconnect is the occasional one: an icon at the start, named by its
                // tooltip. AiDex-specific behaviour is handled in the dialogs.
                val reconnectLabel = stringResource(R.string.reconnect)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButtonTooltip(reconnectLabel) {
                        FilledTonalButton(
                            onClick = { showReconnectDialog = true },
                            modifier = Modifier.width(56.dp),
                            shapes = ButtonDefaults.shapes(shape = ConnectedButtonShapes.Leading, pressedShape = ConnectedButtonShapes.LeadingPressed),
                            contentPadding = PaddingValues(0.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        ) {
                            Icon(
                                imageVector = Symbols.BluetoothConnectedFilled,
                                contentDescription = reconnectLabel,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    FilledTonalButton(
                        onClick = { showTerminateDialog = true },
                        modifier = Modifier.weight(1f),
                        shapes = ButtonDefaults.shapes(shape = ConnectedButtonShapes.Trailing, pressedShape = ConnectedButtonShapes.TrailingPressed),
                        contentPadding = ButtonDefaults.ContentPadding,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        )
                    ) {
                        Icon(
                            imageVector = Symbols.DeleteForeverFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.disconnect),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                }
            }
            } else {
                tk.glucodata.ui.restricted.RestrictedSensorDetails(
                    sensor = sensor,
                    life = life,
                    viewModel = viewModel,
                    allowDisconnect = allowDisconnect,
                )
            }
            }
        }
    }
}
}

/**
 * The pair/unpair split button. Both halves share one container, as a split button does; the
 * trailing key glyph alone carries state: the app's in-range green while a verified key is held
 * (tap: back it up), error while none is (tap: restore one from a backup file). The trailing
 * half is an action of its own, not a menu, so it uses the plain-click [SplitButtonDefaults.TrailingButton].
 */
@Composable
private fun AiDexPairSplitButton(
    paired: Boolean,
    keyHeld: Boolean,
    onLeadingClick: () -> Unit,
    onKeyClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = if (paired) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer
    val onContainer = if (paired) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer
    val keyHeldColor = Color(tk.glucodata.GlucoseRangeColors.inRange(tk.glucodata.ui.isAppInDarkTheme()))
    val keyTint by animateColorAsState(
        targetValue = if (keyHeld) keyHeldColor else MaterialTheme.colorScheme.error,
        label = "aidexKeyTint"
    )
    val height = SplitButtonDefaults.SmallContainerHeight

    SplitButtonLayout(
        modifier = modifier,
        leadingButton = {
            SplitButtonDefaults.TonalLeadingButton(
                onClick = onLeadingClick,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = container,
                    contentColor = onContainer,
                ),
            ) {
                Icon(
                    imageVector = if (paired) Symbols.LinkOffFilled else Symbols.LinkFilled,
                    contentDescription = null,
                    modifier = Modifier.size(SplitButtonDefaults.leadingButtonIconSizeFor(height)),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(if (paired) R.string.unpair else R.string.pair), maxLines = 1)
            }
        },
        trailingButton = {
            val keyLabel = stringResource(
                if (keyHeld) R.string.aidex_pairing_key_backup else R.string.aidex_restore_pairing_key
            )
            IconButtonTooltip(keyLabel) {
                SplitButtonDefaults.TrailingButton(
                    onClick = onKeyClick,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = container,
                        contentColor = keyTint,
                    ),
                    elevation = ButtonDefaults.filledTonalButtonElevation(),
                ) {
                    Icon(
                        imageVector = if (keyHeld) Symbols.KeyFilled else Symbols.KeyOffFilled,
                        contentDescription = keyLabel,
                        modifier = Modifier.size(SplitButtonDefaults.trailingButtonIconSizeFor(height)),
                    )
                }
            }
        },
    )
}
