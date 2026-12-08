package tk.glucodata.ui

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.Duration
import java.time.Instant
import kotlin.math.ln1p
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.R
import tk.glucodata.LEGACY_HEALTH_CONNECT_EXERCISE_TITLE
import tk.glucodata.healthConnectExerciseLabel
import tk.glucodata.healthConnectExerciseTitle
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.ui.symbols.Symbols

private const val MINUTE_MS = 60_000L
internal val activityRibbonChipTop = 36.dp
internal val activityRibbonCenter = 96.dp
internal val activityRibbonBottom = activityRibbonCenter + 8.dp
internal val loggedActivityCenter = activityRibbonBottom + 8.dp
internal val loggedActivityBottom = loggedActivityCenter + 6.dp
internal val LocalActivityChartHistory = staticCompositionLocalOf<ActivityChartHistory?> { null }

internal fun JournalEntry.isRawHealthConnectStepBatch(): Boolean =
    type == JournalEntryType.ACTIVITY && source == JournalEntrySource.HEALTH_CONNECT &&
        originSource != JournalEntrySource.MANUAL && sourceRecordId?.startsWith("health_connect:steps:") == true

internal val JournalEntry.healthConnectExerciseId: String?
    get() = sourceRecordId?.takeIf {
        type == JournalEntryType.ACTIVITY && it.startsWith("health_connect:exercise:")
    }

internal fun JournalEntry.isRibbonExercise(): Boolean =
    healthConnectExerciseId != null && (durationMinutes ?: 0) > 0

internal val JournalChartMarker.activityEnd: Long?
    get() = durationMinutes?.takeIf { type == JournalEntryType.ACTIVITY && it > 0 }
        ?.let { timestamp + it * MINUTE_MS }

internal fun Density.activityMarkerRibbonY(marker: JournalChartMarker, chartHeight: Float): Float? {
    if (marker.activityEnd == null) return null
    val bottom = if (marker.activityFromHealthConnect) activityRibbonBottom else loggedActivityBottom
    if (bottom.toPx() > chartHeight) return null
    return (if (marker.activityFromHealthConnect) activityRibbonCenter else loggedActivityCenter).toPx()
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
            else -> entry.title.takeUnless { it.isBlank() || it == LEGACY_HEALTH_CONNECT_EXERCISE_TITLE } ?: type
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
internal fun rememberActivityChartHistory(enabled: Boolean): ActivityChartHistory? {
    if (!enabled) return null
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val history = remember { ActivityChartHistory() }
    LaunchedEffect(context, owner, history) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                coroutineScope {
                    launch { refreshChartSteps(context, history) }
                    launch { refreshChartExercises(context, history) }
                }
            } finally {
                history.stepsReadable.value = false
                history.exercisesReadable.value = false
            }
        }
    }
    return history
}

@Composable
internal fun rememberHealthConnectSteps(enabled: Boolean, center: Long, duration: Long): List<StepRibbonBucket> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val owner = LocalLifecycleOwner.current
    val days = activityStepDays(center, duration)
    // Both destinations can draw the cached data during a transition. Only
    // the resumed destination chooses which uncached pages to read next.
    LaunchedEffect(history, owner, days) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            history.requestSteps(days)
        }
    }
    val cached by history.steps.changes.collectAsStateWithLifecycle()
    val readable by history.stepsReadable.collectAsStateWithLifecycle()
    return remember(history, readable, days, cached) {
        if (readable) history.steps.buckets(days, cached) else emptyList()
    }
}

@Composable
internal fun rememberHealthConnectExercises(enabled: Boolean): List<RibbonExercise> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val readable by history.exercisesReadable.collectAsStateWithLifecycle()
    val exercises by history.exercises.collectAsStateWithLifecycle()
    return if (readable) exercises else emptyList()
}

private suspend fun refreshChartSteps(context: Context, history: ActivityChartHistory) {
    while (true) {
        // A denied permission clears cached data. A failed check can be retried.
        val access = withContext(Dispatchers.IO) {
            readActivitySafely { Result.success(context.activityReader(StepsRecord::class)) }
        }
        if (access != null) {
            val client = access.getOrNull()
            history.stepsReadable.value = client != null
            if (client == null) {
                history.steps.clear()
                delay(ACTIVITY_REFRESH_MS)
                continue
            }
            history.refreshRequestedSteps(System.currentTimeMillis()) { start, end, size ->
                withTimeoutOrNull(4_000L) {
                    withContext(Dispatchers.IO) {
                        readActivitySafely { readStepBuckets(client, start, end, size) }
                    }
                }
            }
        }
        history.awaitNextStepRefresh()
    }
}

private suspend fun refreshChartExercises(context: Context, history: ActivityChartHistory) {
    while (true) {
        val access = withContext(Dispatchers.IO) {
            readActivitySafely { Result.success(context.activityReader(ExerciseSessionRecord::class)) }
        }
        if (access != null) {
            val client = access.getOrNull()
            history.exercisesReadable.value = client != null
            if (client == null) {
                history.exercises.value = emptyList()
            } else {
                val sessions = withTimeoutOrNull(4_000L) {
                    withContext(Dispatchers.IO) {
                        readActivitySafely {
                            val now = System.currentTimeMillis()
                            readExerciseIntervals(client, context, now - ACTIVITY_HISTORY_MS, now)
                        }
                    }
                }
                if (sessions != null) history.exercises.value = sessions
            }
        }
        delay(ACTIVITY_REFRESH_MS)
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
            val type = context.getString(healthConnectExerciseLabel(session.exerciseType))
            val title = session.healthConnectExerciseTitle(context)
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

internal fun exerciseRibbonIcon(type: Int?): ImageVector = when (type?.let(::healthConnectExerciseLabel)) {
    R.string.activity_ribbon_walking -> Symbols.DirectionsWalkFilled
    R.string.activity_ribbon_cycling -> Symbols.DirectionsBikeFilled
    R.string.activity_ribbon_swimming -> Symbols.PoolFilled
    R.string.activity_ribbon_strength -> Symbols.FitnessCenterFilled
    else -> Symbols.DirectionsRunFilled
}

internal fun DrawScope.drawActivityRibbon(
    steps: List<List<StepRibbonBucket>>,
    intervals: List<Pair<Long, Long>>,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    chartHeight: Float,
    color: Color,
    timeToX: (Long) -> Float,
) {
    if (activityRibbonBottom.toPx() > chartHeight) return
    val stepY = activityRibbonCenter.toPx()
    clipRect(right = dataWidth, bottom = chartHeight) {
        for ((start, end) in intervals) {
            if (end <= viewportStart || start >= viewportEnd) continue
            drawLine(
                color.copy(alpha = 0.30f),
                Offset(timeToX(start), stepY),
                Offset(timeToX(end), stepY),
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

internal fun JournalIntensity?.activityStrokeCount(): Int = when (this) {
    null -> 0
    JournalIntensity.LIGHT -> 1
    JournalIntensity.MODERATE -> 2
    JournalIntensity.INTENSE -> 3
}

internal fun DrawScope.drawLoggedActivity(
    startX: Float,
    endX: Float,
    y: Float,
    dataWidth: Float,
    color: Color,
    intensity: JournalIntensity?,
) {
    clipRect(right = dataWidth) {
        val strokes = intensity.activityStrokeCount()
        if (strokes == 0) {
            if (startX in 0f..dataWidth) drawCircle(color, 3.dp.toPx(), Offset(startX, y))
        } else {
            // Separate tracks encode a logged category. The measured step trace
            // keeps its own shape and step-rate scale above these tracks.
            repeat(strokes) { index ->
                val trackY = y + (index - (strokes - 1) / 2f) * 4.dp.toPx()
                drawLine(
                    color.copy(alpha = 0.60f), Offset(startX, trackY), Offset(endX, trackY),
                    strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round,
                )
            }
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
