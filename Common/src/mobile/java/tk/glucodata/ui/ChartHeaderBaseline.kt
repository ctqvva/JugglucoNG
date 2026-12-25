package tk.glucodata.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp

/** The date keeps its existing position; all top-of-plot labels follow its text baseline. */
@Composable
internal fun chartHeaderTextBaseline(date: String, backdropAlpha: Float): Float {
    val density = LocalDensity.current
    val heightPx = with(density) { 32.dp.roundToPx() }
    val style = MaterialTheme.typography.labelLarge
    val textMeasurer = rememberTextMeasurer()
    val baselineOffsetPx = remember(date, style, heightPx, textMeasurer) {
        val text = textMeasurer.measure(
            text = date,
            style = style,
            constraints = Constraints(maxHeight = heightPx),
            maxLines = 1,
            softWrap = false
        )
        (heightPx - text.size.height) / 2f + text.firstBaseline
    }
    return with(density) { lerp(16.dp, 0.dp, backdropAlpha).toPx() } + baselineOffsetPx
}

/** Use the laid-out first line, including padding, whether the state chip has one or many rows. */
internal fun Modifier.chartHeaderBaseline(baselinePx: Int): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val firstBaseline = placeable[FirstBaseline]
    layout(placeable.width, placeable.height) {
        placeable.placeRelative(0, baselinePx - firstBaseline)
    }
}

/** Prefer the full local date, then the short weekday and month, then a numeric date.
 * Keep the full spoken date even when the visible label needs to be compact. */
@Composable
internal fun ChartHeaderDateText(dates: List<String>, availableWidth: Dp) {
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val widthPx = with(LocalDensity.current) { availableWidth.roundToPx() }
    val label = remember(dates, widthPx, style, measurer) {
        dates.firstOrNull { measurer.measure(it, style, softWrap = false).size.width <= widthPx }
            ?: dates.last()
    }
    Text(
        text = label,
        modifier = Modifier.clearAndSetSemantics { contentDescription = dates.first() },
        style = style,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        softWrap = false
    )
}
