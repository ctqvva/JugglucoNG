package tk.glucodata.ui

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.Duration
import java.time.Instant
import kotlin.math.ln1p
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS
private const val HISTORY_MS = 14 * DAY_MS
internal val activityRibbonTop = 44.dp

internal fun JournalEntry.isRawHealthConnectStepBatch(): Boolean =
    type == JournalEntryType.ACTIVITY && source == JournalEntrySource.HEALTH_CONNECT &&
        originSource != JournalEntrySource.MANUAL && sourceRecordId?.startsWith("health_connect:steps:") == true

internal val JournalEntry.healthConnectExerciseId: String?
    get() = sourceRecordId?.takeIf {
        type == JournalEntryType.ACTIVITY && it.startsWith("health_connect:exercise:")
    }

internal data class ActivityRibbonWindow(val start: Long, val end: Long, val bucketMinutes: Long)

internal fun activityRibbonWindow(center: Long, duration: Long): ActivityRibbonWindow {
    val quantum = when {
        duration <= 6 * HOUR_MS -> HOUR_MS
        duration <= DAY_MS -> 6 * HOUR_MS
        else -> DAY_MS
    }
    val start = (center - duration / 2).let { it - Math.floorMod(it, quantum) }
    val end = (center + duration / 2).let { it - Math.floorMod(it, quantum) + quantum }
    val bucketMinutes = when {
        duration <= 3 * HOUR_MS -> 1L
        duration <= 12 * HOUR_MS -> 5L
        duration <= 2 * DAY_MS -> 15L
        else -> 60L
    }
    return ActivityRibbonWindow(start, end, bucketMinutes)
}

internal data class StepRibbonBucket(val start: Long, val end: Long, val count: Long) {
    val stepsPerMinute: Double get() = count.toDouble() * MINUTE_MS / (end - start)
}

internal fun stepRibbonBucket(start: Long, end: Long, count: Long?): StepRibbonBucket? =
    count?.takeIf { it > 0 && end > start }?.let { StepRibbonBucket(start, end, it) }

internal data class RibbonExercise(
    val start: Long,
    val end: Long,
    val recordKey: String,
    val typeLabel: String,
    val title: String,
    val durationLabel: String,
)

internal data class ActivityRibbonData(
    val steps: List<StepRibbonBucket> = emptyList(),
    val exercises: List<RibbonExercise> = emptyList(),
)

@Composable
internal fun rememberHealthConnectRibbon(
    enabled: Boolean,
    center: Long,
    duration: Long,
): State<ActivityRibbonData> {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val window = activityRibbonWindow(center, duration)
    return produceState(ActivityRibbonData(), context, owner, enabled, window) {
        if (!enabled) {
            value = ActivityRibbonData()
            return@produceState
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(300L) // A pan or pinch can visit several windows before settling.
            while (isActive) {
                value = withContext(Dispatchers.IO) { readHealthConnectRibbon(context, window) }
                delay(2 * MINUTE_MS)
            }
        }
    }
}

private suspend fun readHealthConnectRibbon(context: Context, window: ActivityRibbonWindow): ActivityRibbonData {
    if (Build.VERSION.SDK_INT < 28) return ActivityRibbonData()
    val now = System.currentTimeMillis()
    val start = maxOf(window.start, now - HISTORY_MS)
    val end = minOf(window.end, now)
    if (start >= end) return ActivityRibbonData()
    val (client, granted) = readActivitySafely {
        if (HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
            return@readActivitySafely null
        }
        val client = HealthConnectClient.getOrCreate(context.applicationContext)
        client to client.permissionController.getGrantedPermissions()
    } ?: return ActivityRibbonData()

    val steps = if (HealthPermission.getReadPermission(StepsRecord::class) in granted) {
        readActivitySafely { readStepBuckets(client, start, end, window.bucketMinutes) }.orEmpty()
    } else {
        emptyList()
    }
    val exercises = if (HealthPermission.getReadPermission(ExerciseSessionRecord::class) in granted) {
        readActivitySafely { readExerciseIntervals(client, context, start, end, now - HISTORY_MS) }.orEmpty()
    } else {
        emptyList()
    }
    return ActivityRibbonData(steps, exercises)
}

internal suspend fun readStepBuckets(
    client: HealthConnectClient, start: Long, end: Long, bucketMinutes: Long,
): List<StepRibbonBucket> = client.aggregateGroupByDuration(
    AggregateGroupByDurationRequest(
        metrics = setOf(StepsRecord.COUNT_TOTAL),
        timeRangeFilter = TimeRangeFilter.between(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)),
        timeRangeSlicer = Duration.ofMinutes(bucketMinutes),
    ),
).mapNotNull { bucket ->
    stepRibbonBucket(
        maxOf(start, bucket.startTime.toEpochMilli()), minOf(end, bucket.endTime.toEpochMilli()),
        bucket.result[StepsRecord.COUNT_TOTAL],
    )
}

private suspend fun readExerciseIntervals(
    client: HealthConnectClient, context: Context, start: Long, end: Long, historyStart: Long,
): List<RibbonExercise> {
    val range = TimeRangeFilter.between(
        Instant.ofEpochMilli(maxOf(historyStart, start - DAY_MS)), Instant.ofEpochMilli(end),
    )
    val sessions = mutableListOf<RibbonExercise>()
    var pageToken: String? = null
    do {
        val page = client.readRecords(ReadRecordsRequest(ExerciseSessionRecord::class, range, pageToken = pageToken))
        for (session in page.records) {
            val from = session.startTime.toEpochMilli()
            val until = session.endTime.toEpochMilli()
            if (from >= end || until <= start || from >= until) continue
            val type = context.getString(exerciseRibbonLabel(session.exerciseType))
            val title = session.title?.trim()?.takeIf(String::isNotEmpty) ?: type
            val id = session.metadata.id.ifBlank { "$from:$until" }
            val duration = context.getString(R.string.minutes_short_format, ((until - from) / MINUTE_MS).coerceAtLeast(1).toInt())
            sessions += RibbonExercise(from, until, "health_connect:exercise:$id", type, title, duration)
        }
        val next = page.pageToken?.takeIf(String::isNotEmpty)
        check(next == null || next != pageToken) { "Health Connect exercise page token did not advance" }
        pageToken = next
    } while (pageToken != null)
    return sessions.sortedBy { it.start }
}

private suspend fun <T> readActivitySafely(read: suspend () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    tk.glucodata.Log.i("ActivityRibbon", "Health Connect read failed: ${failure.javaClass.simpleName}")
    null
}

internal fun exerciseRibbonLabel(type: Int): Int = when (type) {
    ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> R.string.activity_ribbon_walking
    ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL ->
        R.string.activity_ribbon_running
    ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY ->
        R.string.activity_ribbon_cycling
    ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER, ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL ->
        R.string.activity_ribbon_swimming
    ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING ->
        R.string.activity_ribbon_strength
    else -> R.string.activity_ribbon_workout
}

internal fun DrawScope.drawActivityRibbon(
    ribbon: ActivityRibbonData,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    chartHeight: Float,
    color: Color,
    label: android.graphics.Paint,
    timeToX: (Long) -> Float,
) {
    val top = activityRibbonTop.toPx()
    val outlineHeight = 16.dp.toPx()
    if (top + outlineHeight > chartHeight) return
    val centerY = top + outlineHeight / 2f
    for (bucket in ribbon.steps) {
        if (bucket.end <= viewportStart || bucket.start >= viewportEnd) continue
        val left = timeToX(bucket.start).coerceIn(0f, dataWidth)
        val right = timeToX(bucket.end).coerceIn(left, dataWidth)
        val thickness = (ln1p(bucket.stepsPerMinute) * 2.2).toFloat().coerceIn(1f, 12f).dp.toPx()
        drawRoundRect(
            color.copy(alpha = 0.26f), Offset(left, centerY - thickness / 2f),
            Size(right - left, thickness), CornerRadius(minOf(right - left, thickness) / 2f),
        )
    }

    var lastLabelRight = 0f
    for (exercise in ribbon.exercises) {
        if (exercise.end <= viewportStart || exercise.start >= viewportEnd) continue
        val left = timeToX(exercise.start).coerceIn(0f, dataWidth)
        val right = timeToX(exercise.end).coerceIn(left, dataWidth)
        val width = right - left
        if (width <= 1.dp.toPx()) continue
        val rawLeft = timeToX(exercise.start)
        val rawWidth = timeToX(exercise.end) - rawLeft
        clipRect(right = dataWidth, bottom = chartHeight) {
            drawRoundRect(
                color.copy(alpha = 0.56f), Offset(rawLeft, top), Size(rawWidth, outlineHeight),
                CornerRadius(minOf(rawWidth, outlineHeight) / 2f), style = Stroke(1.dp.toPx()),
            )
        }

        val pad = 8.dp.toPx()
        val available = width - 2 * pad
        val full = "${exercise.title} · ${exercise.durationLabel}"
        val typed = "${exercise.typeLabel} · ${exercise.durationLabel}"
        val text = when {
            label.measureText(full) <= available -> full
            label.measureText(typed) <= available -> typed
            label.measureText(exercise.typeLabel) <= available -> exercise.typeLabel
            else -> continue
        }
        val centerX = (left + right) / 2f
        val halfWidth = label.measureText(text) / 2f
        if (centerX - halfWidth < lastLabelRight) continue
        drawContext.canvas.nativeCanvas.drawText(
            text, centerX, centerY - (label.ascent() + label.descent()) / 2f, label,
        )
        lastLabelRight = centerX + halfWidth + pad
    }
}
