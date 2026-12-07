package tk.glucodata.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.math.ln1p
import kotlin.math.roundToInt
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.R
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.symbols.Symbols

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS
private const val HISTORY_MS = 14 * DAY_MS
private val ribbonTop = 44.dp
private val ribbonHeight = 36.dp
private val ribbonTouchSize = 48.dp

internal fun JournalEntry.isRawHealthConnectStepBatch(): Boolean =
    type == JournalEntryType.ACTIVITY && source == JournalEntrySource.HEALTH_CONNECT &&
        originSource != JournalEntrySource.MANUAL && sourceRecordId?.startsWith("health_connect:steps:") == true

internal val JournalEntry.healthConnectExerciseId: String?
    get() = sourceRecordId?.takeIf {
        type == JournalEntryType.ACTIVITY && it.startsWith("health_connect:exercise:")
    }

internal fun JournalEntry.isRibbonExercise(): Boolean =
    healthConnectExerciseId != null && (durationMinutes ?: 0) > 0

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

internal fun stepRibbonRuns(buckets: List<StepRibbonBucket>): List<List<StepRibbonBucket>> {
    val runs = mutableListOf<MutableList<StepRibbonBucket>>()
    for (bucket in buckets.sortedBy { it.start }) {
        val run = runs.lastOrNull()
        if (run != null && run.last().end == bucket.start) {
            run += bucket
        } else {
            runs += mutableListOf(bucket)
        }
    }
    return runs
}

internal fun stepRibbonHeight(stepsPerMinute: Double): Float =
    (ln1p(stepsPerMinute / 12.0) * 5).toFloat().coerceIn(2f, 16f)

internal data class RibbonExercise(
    val start: Long,
    val end: Long,
    val recordKey: String,
    val typeLabel: String,
    val title: String,
    val durationLabel: String,
    val entryId: Long? = null,
    val exerciseType: Int? = null,
) {
    val label: String get() = "$title · $durationLabel"
}

internal fun mergeRibbonExercises(
    provider: List<RibbonExercise>,
    entries: List<JournalEntry>,
    workout: String,
    formatDuration: (Int) -> String,
): List<RibbonExercise> {
    val sessions = provider.associateByTo(mutableMapOf()) { it.recordKey }
    for (entry in entries) {
        val id = entry.healthConnectExerciseId ?: continue
        val minutes = entry.durationMinutes?.takeIf { it > 0 } ?: continue
        val session = sessions[id]
        val type = session?.typeLabel ?: workout
        val title = when {
            entry.originSource == JournalEntrySource.MANUAL -> entry.title.ifBlank { type }
            session != null -> session.title
            else -> entry.title.takeUnless { it.isBlank() || it == "Health activity" } ?: type
        }
        // Use the journal interval while linked so a provider refresh can enrich the
        // label without moving the workout, and local edits stay visible after refresh.
        sessions[id] = RibbonExercise(
            entry.timestamp, entry.timestamp + minutes * MINUTE_MS, id, type, title,
            formatDuration(minutes), entry.id, session?.exerciseType,
        )
    }
    return sessions.values.sortedBy { it.start }
}

@Composable
internal fun rememberHealthConnectSteps(
    enabled: Boolean,
    center: Long,
    duration: Long,
): State<List<StepRibbonBucket>> {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val window = activityRibbonWindow(center, duration)
    return produceState(emptyList(), context, owner, enabled, window) {
        if (!enabled) {
            value = emptyList()
            return@produceState
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(300L) // A pan or pinch can visit several windows before settling.
            while (isActive) {
                val steps = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val start = maxOf(window.start, now - HISTORY_MS)
                    val end = minOf(window.end, now)
                    if (start >= end) return@withContext emptyList()
                    readActivitySafely {
                        val client = context.activityReader(StepsRecord::class) ?: return@readActivitySafely emptyList()
                        readStepBuckets(client, start, end, window.bucketMinutes)
                    }
                }
                if (steps != null) value = steps
                delay(2 * MINUTE_MS)
            }
        }
    }
}

/** A panned or zoomed chart must never replace a workout's title with a placeholder. */
@Composable
internal fun rememberHealthConnectExercises(enabled: Boolean): State<List<RibbonExercise>?> {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    return key(enabled) {
        produceState<List<RibbonExercise>?>(null, context, owner) {
            if (!enabled) return@produceState
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    val sessions = withTimeoutOrNull(4_000L) {
                        withContext(Dispatchers.IO) {
                            readActivitySafely {
                                val client = context.activityReader(ExerciseSessionRecord::class)
                                    ?: return@readActivitySafely emptyList()
                                val now = System.currentTimeMillis()
                                readExerciseIntervals(client, context, now - HISTORY_MS, now)
                            }
                        }
                    }
                    if (sessions != null) value = sessions
                    else if (value == null) value = emptyList()
                    delay(2 * MINUTE_MS)
                }
            }
        }
    }
}

private suspend fun Context.activityReader(type: KClass<out Record>): HealthConnectClient? {
    if (Build.VERSION.SDK_INT < 28 || HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
        return null
    }
    val client = HealthConnectClient.getOrCreate(applicationContext)
    return client.takeIf { HealthPermission.getReadPermission(type) in it.permissionController.getGrantedPermissions() }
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
    client: HealthConnectClient, context: Context, start: Long, end: Long,
): List<RibbonExercise> {
    val range = TimeRangeFilter.between(
        Instant.ofEpochMilli(start), Instant.ofEpochMilli(end),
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
            sessions += RibbonExercise(from, until, "health_connect:exercise:$id", type, title, duration, exerciseType = session.exerciseType)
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

internal fun exerciseRibbonIcon(type: Int?): ImageVector = when (type?.let(::exerciseRibbonLabel)) {
    R.string.activity_ribbon_walking -> Symbols.DirectionsWalkFilled
    R.string.activity_ribbon_cycling -> Symbols.DirectionsBikeFilled
    R.string.activity_ribbon_swimming -> Symbols.PoolFilled
    R.string.activity_ribbon_strength -> Symbols.FitnessCenterFilled
    else -> Symbols.DirectionsRunFilled
}

internal fun DrawScope.drawActivityRibbon(
    steps: List<List<StepRibbonBucket>>,
    exercises: List<RibbonExercise>,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    chartHeight: Float,
    color: Color,
    timeToX: (Long) -> Float,
) {
    val top = ribbonTop.toPx()
    if (top + ribbonHeight.toPx() > chartHeight) return
    val stepY = top + 32.dp.toPx()
    clipRect(right = dataWidth, bottom = chartHeight) {
        for (exercise in exercises) {
            if (exercise.end <= viewportStart || exercise.start >= viewportEnd) continue
            drawLine(
                color.copy(alpha = 0.30f),
                Offset(timeToX(exercise.start), stepY),
                Offset(timeToX(exercise.end), stepY),
                strokeWidth = 3.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
        val path = Path()
        for (run in steps) {
            if (run.last().end <= viewportStart || run.first().start >= viewportEnd) continue
            // Include the adjacent off-screen samples so panning doesn't change the contour.
            val first = run.indexOfFirst { it.end > viewportStart }.let { (it - 1).coerceAtLeast(0) }
            val after = run.indexOfFirst { it.start >= viewportEnd }
            val last = if (after < 0) run.lastIndex else after
            path.rewind()
            path.moveTo(timeToX(run[first].start), stepY)
            path.traceStepEdge(run, first..last, stepY, -1, density, timeToX)
            path.traceStepEdge(run, last downTo first, stepY, 1, density, timeToX)
            path.close()
            drawPath(path, color.copy(alpha = 0.38f))
        }
    }
}

/** Interpolate bucket heights on one edge, with rounded ends inside the measured interval. */
private fun Path.traceStepEdge(
    run: List<StepRibbonBucket>,
    indices: IntProgression,
    centerY: Float,
    direction: Int,
    density: Float,
    timeToX: (Long) -> Float,
) {
    val forward = direction < 0
    val startBucket = run[indices.first]
    var x = timeToX(if (forward) startBucket.start else startBucket.end)
    var y = centerY
    for (index in indices) {
        val bucket = run[index]
        val nextX = timeToX(bucket.start + (bucket.end - bucket.start) / 2)
        val nextY = centerY + direction * stepRibbonHeight(bucket.stepsPerMinute) * density / 2f
        val midX = (x + nextX) / 2f
        if (index == indices.first) {
            cubicTo(x, nextY * 0.55f + centerY * 0.45f, midX, nextY, nextX, nextY)
        } else {
            cubicTo(midX, y, midX, nextY, nextX, nextY)
        }
        x = nextX
        y = nextY
    }
    val endBucket = run[indices.last]
    val endX = timeToX(if (forward) endBucket.end else endBucket.start)
    cubicTo((x + endX) / 2f, y, endX, (y + centerY) / 2f, endX, centerY)
}

internal data class RibbonTouchTarget(
    val left: Float,
    val right: Float,
    val exercises: List<RibbonExercise>,
)

internal fun ribbonTouchTargets(
    exercises: List<RibbonExercise>,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    minWidth: (RibbonExercise) -> Float,
    timeToX: (Long) -> Float,
): List<RibbonTouchTarget> {
    val targets = exercises.mapNotNull { exercise ->
        if (exercise.entryId == null || exercise.end <= viewportStart || exercise.start >= viewportEnd) {
            return@mapNotNull null
        }
        val minimum = minOf(minWidth(exercise), dataWidth)
        val left = timeToX(exercise.start).coerceIn(0f, dataWidth)
        val right = timeToX(exercise.end).coerceIn(left, dataWidth)
        val width = (right - left).coerceAtLeast(minimum)
        val touchLeft = ((left + right - width) / 2f).coerceIn(0f, dataWidth - width)
        RibbonTouchTarget(touchLeft, touchLeft + width, listOf(exercise))
    }.sortedBy { it.left }

    val groups = mutableListOf<RibbonTouchTarget>()
    for (target in targets) {
        val previous = groups.lastOrNull()
        if (previous != null && target.left < previous.right) {
            groups[groups.lastIndex] = previous.copy(
                right = maxOf(previous.right, target.right),
                exercises = (previous.exercises + target.exercises).sortedBy { it.start },
            )
        } else {
            groups += target
        }
    }
    return groups
}

@Composable
internal fun ActivityRibbonTargets(
    exercises: List<RibbonExercise>,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    viewportDuration: Float,
    chartHeight: Float,
    color: Color,
    activePointerIds: MutableSet<PointerId>,
    chipWidth: (String) -> Float,
    onExerciseClick: (Long) -> Unit,
) {
    val density = LocalDensity.current
    val touchTop = ribbonTop - 8.dp
    val touchWidth = with(density) { ribbonTouchSize.toPx() }
    if (with(density) { (ribbonTop + ribbonHeight).toPx() } > chartHeight) return

    val timeToX = { time: Long -> ((time - viewportStart).toFloat() / viewportDuration) * dataWidth }
    val minimumWidth = { exercise: RibbonExercise -> maxOf(touchWidth, chipWidth(exercise.label)) }
    for (target in ribbonTouchTargets(exercises, viewportStart, viewportEnd, dataWidth, minimumWidth, timeToX)) {
        key(target.exercises.map { it.recordKey }) {
            var menuOpen by remember { mutableStateOf(false) }
            val exercise = target.exercises.first()
            val entryId = requireNotNull(exercise.entryId)
            val width = chipWidth(exercise.label).coerceAtMost(dataWidth)
            val left = ((target.left + target.right - maxOf(width, touchWidth)) / 2f).coerceAtLeast(0f)
            Box(
                Modifier
                    .zIndex(1f)
                    .absoluteOffset { IntOffset(left.roundToInt(), touchTop.roundToPx()) },
            ) {
                JournalMarkerChip(
                    marker = JournalChartMarker(
                        entryId, exercise.start, JournalEntryType.ACTIVITY, exercise.title,
                        color.toArgb(), badgeText = "", detailText = exercise.label,
                    ),
                    widthPx = width,
                    label = exercise.label,
                    icon = exerciseRibbonIcon(exercise.exerciseType),
                    stackCount = target.exercises.size,
                    activePointerIds = activePointerIds,
                    modifier = Modifier.semantics { contentDescription = exercise.label },
                    onClick = {
                        if (target.exercises.size == 1) onExerciseClick(entryId) else menuOpen = true
                    },
                )
                if (menuOpen) {
                    val context = LocalContext.current
                    val timeFormat = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
                    DropdownMenu(expanded = true, onDismissRequest = { menuOpen = false }) {
                        for (exercise in target.exercises) {
                            DropdownMenuItem(
                                text = { Text("${timeFormat.format(Date(exercise.start))} · ${exercise.label}") },
                                onClick = {
                                    menuOpen = false
                                    exercise.entryId?.let(onExerciseClick)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
