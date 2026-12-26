@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Date
import kotlin.math.abs
import kotlinx.coroutines.delay
import tk.glucodata.R
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.ChartGap
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.components.CompactSheetDragHandle
import tk.glucodata.ui.components.StableModalBottomSheet
import tk.glucodata.ui.util.GlucoseFormatter
import tk.glucodata.ui.util.rememberDisplayDateFormat

/**
 * One meal and what glucose did after it. Read-only: editing stays in the
 * existing journal editor, reached through [onEdit] when editing is allowed.
 * [points] is the merged timeline around the meal in display units, or null
 * while it loads.
 */
@Composable
internal fun MealDetailSheet(
    entry: JournalEntry,
    points: List<GlucosePoint>?,
    unit: String,
    targetLow: Float,
    targetHigh: Float,
    canEdit: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Keyed by timestamp as well as id: an in-place edit of the meal time
    // must restart the clock, or the collecting/complete state would keep
    // being judged against the old meal time.
    var nowMs by remember(entry.id, entry.timestamp) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(entry.id, entry.timestamp) {
        // The response fills in as time passes; a sheet left open across the
        // 2 h mark should say so without being reopened.
        while (System.currentTimeMillis() < entry.timestamp + MealGlucoseResponses.THREE_HOURS_MS) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
        }
        nowMs = System.currentTimeMillis()
    }
    val isMmol = GlucoseFormatter.isMmol(unit)
    val timeFormat = rememberDisplayDateFormat(dateSkeleton = "", includeTime = true)
    val dateTimeFormat = rememberDisplayDateFormat()
    val response = remember(points, entry.timestamp, nowMs) {
        points?.let { MealGlucoseResponses.compute(it, entry.timestamp, nowMs) }
    }

    StableModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { CompactSheetDragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = entry.title.ifBlank { stringResource(R.string.mealname) },
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = dateTimeFormat.format(Date(entry.timestamp)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val macros = listOfNotNull(
                    entry.amount?.takeIf { it > 0f }?.let {
                        stringResource(R.string.food_carbs_value, formatGrams(it))
                    },
                    entry.proteinGrams?.takeIf { it > 0f }?.let {
                        stringResource(R.string.journal_food_protein_short, formatGrams(it))
                    },
                    entry.fatGrams?.takeIf { it > 0f }?.let {
                        stringResource(R.string.journal_food_fat_short, formatGrams(it))
                    },
                )
                if (macros.isNotEmpty()) {
                    Text(
                        text = macros.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                entry.note?.takeIf { it.isNotBlank() }?.let { note ->
                    Text(text = note, style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (response == null) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else {
                MealResponseValues(
                    response = response,
                    isMmol = isMmol,
                    unit = unit,
                    formatTime = { timeFormat.format(Date(it)) }
                )
                MealResponseChart(
                    response = response,
                    mealTimestamp = entry.timestamp,
                    targetLow = targetLow,
                    targetHigh = targetHigh
                )
                when (response.state) {
                    MealGlucoseResponse.State.NOT_ENOUGH_DATA -> MealResponseNote(
                        stringResource(R.string.meal_response_not_enough)
                    )
                    MealGlucoseResponse.State.COLLECTING -> MealResponseNote(
                        stringResource(R.string.meal_response_collecting)
                    )
                    MealGlucoseResponse.State.MISSING_VALUE -> MealResponseNote(
                        stringResource(R.string.meal_response_missing_note)
                    )
                    MealGlucoseResponse.State.COMPLETE -> Unit
                }
            }

            if (canEdit) {
                Button(onClick = onEdit, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.edit))
                }
            }
        }
    }
}

@Composable
private fun MealResponseValues(
    response: MealGlucoseResponse,
    isMmol: Boolean,
    unit: String,
    formatTime: (Long) -> String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        MealResponseCard(
            label = stringResource(R.string.meal_response_before),
            point = response.before,
            isMmol = isMmol,
            unit = unit,
            formatTime = formatTime,
            modifier = Modifier.weight(1f)
        )
        MealResponseCard(
            label = stringResource(R.string.meal_response_after_2h),
            point = response.afterTwoHours,
            isMmol = isMmol,
            unit = unit,
            formatTime = formatTime,
            modifier = Modifier.weight(1f)
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            modifier = Modifier.weight(1f),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.meal_response_difference),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = response.difference?.let { formatSigned(it, isMmol) }
                        ?: stringResource(R.string.meal_response_missing),
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = unit,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        MealResponseCard(
            label = stringResource(R.string.meal_response_peak),
            point = response.peak,
            isMmol = isMmol,
            unit = unit,
            formatTime = formatTime,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun MealResponseCard(
    label: String,
    point: GlucosePoint?,
    isMmol: Boolean,
    unit: String,
    formatTime: (Long) -> String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = point?.let { GlucoseFormatter.format(it.value, isMmol) }
                    ?: stringResource(R.string.meal_response_missing),
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                // The exact measurement time, always: an anchor reading may
                // sit up to 20 minutes from the moment it stands for.
                text = point?.let { "$unit · ${formatTime(it.timestamp)}" } ?: unit,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun MealResponseNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/**
 * The 0–3 h window: target band, hour markers, and the merged timeline's own
 * readings. Gaps break the line; a lone reading is a dot. Nothing is smoothed
 * or interpolated here — this is the record, not a prediction.
 */
@Composable
private fun MealResponseChart(
    response: MealGlucoseResponse,
    mealTimestamp: Long,
    targetLow: Float,
    targetHigh: Float,
) {
    val lineColor = journalTypeColor(JournalEntryType.CARBS)
    val bandColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val description = stringResource(R.string.meal_response_chart_desc)
    Column {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .semantics { contentDescription = description }
        ) {
            val points = response.chartPoints
            val values = points.map { it.value } + listOfNotNull(
                targetLow.takeIf { it.isFinite() && it > 0f },
                targetHigh.takeIf { it.isFinite() && it > 0f },
            )
            if (values.isEmpty()) return@Canvas
            val pad = ((values.max() - values.min()) * 0.15f).coerceAtLeast(0.5f)
            val yMin = values.min() - pad
            val yMax = values.max() + pad
            fun x(timestamp: Long): Float =
                ((timestamp - mealTimestamp).toFloat() / MealGlucoseResponses.THREE_HOURS_MS) * size.width
            fun y(value: Float): Float =
                size.height - ((value - yMin) / (yMax - yMin)) * size.height

            if (targetLow.isFinite() && targetHigh.isFinite() && targetHigh > targetLow) {
                drawRect(
                    color = bandColor,
                    topLeft = Offset(0f, y(targetHigh)),
                    size = Size(size.width, y(targetLow) - y(targetHigh))
                )
            }
            for (hour in 1..3) {
                val gx = x(mealTimestamp + hour * 60L * 60L * 1000L)
                drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
            }
            for (segment in MealGlucoseResponses.segments(points, ChartGap.THRESHOLD_MS)) {
                if (segment.size == 1) {
                    val point = segment.single()
                    drawCircle(lineColor, radius = 5f, center = Offset(x(point.timestamp), y(point.value)))
                } else {
                    val path = Path()
                    segment.forEachIndexed { index, point ->
                        val offset = Offset(x(point.timestamp), y(point.value))
                        if (index == 0) path.moveTo(offset.x, offset.y) else path.lineTo(offset.x, offset.y)
                    }
                    drawPath(
                        path = path,
                        color = lineColor,
                        style = Stroke(width = 5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
            response.peak?.let { peak ->
                drawCircle(
                    color = lineColor,
                    radius = 8f,
                    center = Offset(x(peak.timestamp), y(peak.value)),
                    style = Stroke(width = 3f)
                )
            }
        }
        // Labels sit on the same 0/1/2/3-hour coordinates as the chart
        // guides above them, not centred in equal boxes. The hour unit comes
        // from the localized duration string every shipped locale carries.
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(20.dp)) {
            for (hour in 0..3) {
                Text(
                    text = if (hour == 0) {
                        "0"
                    } else {
                        "+" + stringResource(R.string.stats_duration_hours, hour)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(AbsoluteAlignment.TopLeft)
                        .offset(x = maxWidth * hour / 3f)
                        .graphicsLayer {
                            // Centre on the guide; keep the endpoint labels
                            // inside the chart instead of hanging off it.
                            translationX = when (hour) {
                                0 -> 0f
                                3 -> -size.width.toFloat()
                                else -> -size.width / 2f
                            }
                        }
                )
            }
        }
    }
    Spacer(Modifier.height(0.dp))
}

private fun formatSigned(value: Float, isMmol: Boolean): String {
    val magnitude = GlucoseFormatter.format(abs(value), isMmol)
    return when {
        value > 0f -> "+$magnitude"
        value < 0f -> "−$magnitude"
        else -> magnitude
    }
}

private fun formatGrams(value: Float): String =
    if (value % 1f == 0f) value.toInt().toString() else String.format(java.util.Locale.getDefault(), "%.1f", value)
