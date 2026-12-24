package tk.glucodata.ui

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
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
import tk.glucodata.inferredHealthConnectWorkoutIntensity
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.ui.symbols.Symbols

private const val MINUTE_MS = 60_000L
private const val ACTIVITY_DAY_MS = 86_400_000L
internal val activityRibbonChipTop = 36.dp
internal val activityRibbonCenter = 96.dp
internal val activityRibbonBottom = activityRibbonCenter + 8.dp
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

/**
 * A local edit marks the entire row as manual, not necessarily its effort. For a provider
 * workout, only a value differing from the original provider's default proves a saved effort.
 * Missing provider evidence (or a saved value equal to its default) stays neutral.
 */
internal fun JournalEntry.loggedActivityIntensity(original: RibbonExercise? = null): JournalIntensity? {
    if (type != JournalEntryType.ACTIVITY ||
        source != JournalEntrySource.MANUAL && originSource != JournalEntrySource.MANUAL) return null
    val workoutId = healthConnectExerciseId ?: return intensity
    val duration = original?.takeIf { it.entryId == null && it.recordKey == workoutId }
        ?.let { it.end - it.start }?.takeIf { it > 0L } ?: return null
    val minutes = (duration / MINUTE_MS).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    return intensity?.takeUnless { it == inferredHealthConnectWorkoutIntensity(minutes) }
}

internal val JournalChartMarker.activityEnd: Long?
    get() = when {
        type != JournalEntryType.ACTIVITY -> null
        durationMinutes == null -> activeEndMillis?.takeIf { it > timestamp }
        else -> durationMinutes.takeIf { it > 0 }?.let { timestamp + it * MINUTE_MS }
    }

/** Keep duration-backed activity controls visible after their real start scrolls offscreen. */
internal fun JournalChartMarker.chipAnchorTime(
    viewportStart: Long,
    viewportEnd: Long,
    reach: Long,
): Long? {
    if (type == JournalEntryType.TEMP_BASAL) return null
    if (timestamp < viewportStart && (activityEnd ?: Long.MIN_VALUE) > viewportStart) {
        return viewportStart
    }
    return timestamp.takeIf { it in (viewportStart - reach)..(viewportEnd + reach) }
}

internal fun Density.activityMarkerRibbonY(marker: JournalChartMarker, chartHeight: Float): Float? {
    if (marker.activityEnd == null || activityRibbonBottom.toPx() > chartHeight) return null
    return activityRibbonCenter.toPx()
}

internal data class ActivityRibbonInterval(
    val start: Long,
    val end: Long,
    val intensity: JournalIntensity? = null,
)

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
    val loggedIntensity: JournalIntensity? = null,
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
            formatDuration(minutes), entry.id, session?.exerciseType, entry.loggedActivityIntensity(session),
        )
    }
    return sessions.values.sortedBy { it.start }
}

internal fun activityChartRouteVisible(route: String?): Boolean =
    route == "dashboard" || route == "journal" || route == "history" || route == "settings/journal/history"

@Composable
internal fun rememberActivityChartHistory(
    enabled: Boolean,
    chartVisible: Boolean,
    heartRate: Boolean = false,
    bloodPressure: Boolean = false,
    restingHeartRate: Boolean = false,
): ActivityChartHistory? {
    if (!enabled && !heartRate && !bloodPressure && !restingHeartRate) return null
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val history = remember { ActivityChartHistory() }
    LaunchedEffect(context, owner, history, enabled, chartVisible, heartRate, bloodPressure, restingHeartRate) {
        if (!chartVisible) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                coroutineScope {
                    if (enabled) {
                        launch { refreshChartSteps(context, history) }
                        launch { refreshChartExercises(context, history) }
                    } else {
                        history.stepsReadable.value = false
                        history.exercisesReadable.value = false
                        history.steps.clear()
                        history.exercises.value = emptyList()
                    }
                    if (heartRate) {
                        launch { refreshChartHeartRate(context, history) }
                    } else {
                        history.heartRateReadable.value = false
                        history.heartRate.clear()
                        history.latestHeartRate.value = null
                    }
                    if (bloodPressure) {
                        launch { refreshChartBloodPressure(context, history) }
                    } else {
                        history.bloodPressureReadable.value = false
                        history.bloodPressure.value = emptyList()
                    }
                    if (restingHeartRate) {
                        launch { refreshChartRestingHeartRate(context, history) }
                    } else {
                        history.restingHeartRateReadable.value = false
                        history.restingHeartRate.value = emptyList()
                        history.restingHeartRateCandidates.value = emptyList()
                    }
                }
            } finally {
                history.stepsReadable.value = false
                history.heartRateReadable.value = false
                history.bloodPressureReadable.value = false
                history.restingHeartRateReadable.value = false
                history.exercisesReadable.value = false
            }
        }
    }
    return history
}

@Composable
private fun rememberActivityUtcDayNumber(owner: androidx.lifecycle.LifecycleOwner): State<Long> {
    val dayState = remember { mutableLongStateOf(Math.floorDiv(System.currentTimeMillis(), ACTIVITY_DAY_MS)) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val now = System.currentTimeMillis()
                val day = Math.floorDiv(now, ACTIVITY_DAY_MS)
                dayState.longValue = day
                val nextBoundaryMs = ((day + 1L) * ACTIVITY_DAY_MS - now).coerceAtLeast(1_000L)
                delay(nextBoundaryMs)
            }
        }
    }
    return dayState
}

@Composable
internal fun rememberHealthConnectSteps(
    enabled: Boolean,
    centerState: State<Long>,
    durationState: State<Long>,
): List<StepRibbonBucket> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val owner = LocalLifecycleOwner.current
    val currentDayState = rememberActivityUtcDayNumber(owner)
    val days by remember(centerState, durationState, currentDayState) {
        derivedStateOf {
            // Observe day rollover so charts left open across UTC midnight refresh today's pages.
            currentDayState.value
            activityStepDays(centerState.value, durationState.value)
        }
    }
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
internal fun rememberHealthConnectHeartRate(
    enabled: Boolean,
    centerState: State<Long>,
    durationState: State<Long>,
): List<HeartRateBucket> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val owner = LocalLifecycleOwner.current
    val currentDayState = rememberActivityUtcDayNumber(owner)
    val days by remember(centerState, durationState, currentDayState) {
        derivedStateOf {
            currentDayState.value
            heartRateDays(centerState.value, durationState.value)
        }
    }
    LaunchedEffect(history, owner, days) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            history.requestHeartRate(days)
        }
    }
    val cached by history.heartRate.changes.collectAsStateWithLifecycle()
    val readable by history.heartRateReadable.collectAsStateWithLifecycle()
    return remember(history, readable, days, cached) {
        if (readable) history.heartRate.buckets(days, cached) else emptyList()
    }
}

@Composable
internal fun rememberHealthConnectHeartRate(enabled: Boolean, center: Long, duration: Long): List<HeartRateBucket> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val owner = LocalLifecycleOwner.current
    val days = heartRateDays(center, duration)
    LaunchedEffect(history, owner, days) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            history.requestHeartRate(days)
        }
    }
    val cached by history.heartRate.changes.collectAsStateWithLifecycle()
    val readable by history.heartRateReadable.collectAsStateWithLifecycle()
    return remember(history, readable, days, cached) {
        if (readable) history.heartRate.buckets(days, cached) else emptyList()
    }
}

@Composable
internal fun rememberLatestHeartRate(enabled: Boolean): HeartRateSample? {
    if (!enabled) return null
    val history = LocalActivityChartHistory.current ?: return null
    val readable by history.heartRateReadable.collectAsStateWithLifecycle()
    val latest by history.latestHeartRate.collectAsStateWithLifecycle()
    return if (readable) latest else null
}

@Composable
internal fun rememberHealthConnectRestingHeartRate(enabled: Boolean): List<HeartRateSample> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val readable by history.restingHeartRateReadable.collectAsStateWithLifecycle()
    val samples by history.restingHeartRate.collectAsStateWithLifecycle()
    return if (readable) samples else emptyList()
}

@Composable
internal fun rememberHealthConnectExercises(enabled: Boolean): List<RibbonExercise> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val readable by history.exercisesReadable.collectAsStateWithLifecycle()
    val exercises by history.exercises.collectAsStateWithLifecycle()
    return if (readable) exercises else emptyList()
}

@Composable
internal fun rememberHealthConnectBloodPressure(
    enabled: Boolean,
    pairRestingPulse: Boolean = false,
): List<tk.glucodata.HealthConnectBloodPressureSample> {
    if (!enabled) return emptyList()
    val history = LocalActivityChartHistory.current ?: return emptyList()
    val readable by history.bloodPressureReadable.collectAsStateWithLifecycle()
    val samples by history.bloodPressure.collectAsStateWithLifecycle()
    val restingReadable by history.restingHeartRateReadable.collectAsStateWithLifecycle()
    val restingCandidates by history.restingHeartRateCandidates.collectAsStateWithLifecycle()
    return remember(readable, samples, pairRestingPulse, restingReadable, restingCandidates) {
        if (!readable) {
            emptyList()
        } else if (pairRestingPulse && restingReadable) {
            tk.glucodata.pairRestingPulsesToBloodPressure(samples, restingCandidates)
        } else {
            samples
        }
    }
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

private suspend fun refreshChartHeartRate(context: Context, history: ActivityChartHistory) {
    while (true) {
        // The same rules as steps: a denied permission clears the cache, a failed check retries.
        val access = withContext(Dispatchers.IO) {
            readActivitySafely { Result.success(context.activityReader(HeartRateRecord::class)) }
        }
        if (access != null) {
            val client = access.getOrNull()
            history.heartRateReadable.value = client != null
            if (client == null) {
                history.heartRate.clear()
                history.latestHeartRate.value = null
                delay(ACTIVITY_REFRESH_MS)
                continue
            }
            // A failed or timed-out read keeps the last value; a read with no sample in the last
            // day clears it.
            val latest = withTimeoutOrNull(4_000L) {
                withContext(Dispatchers.IO) {
                    readActivitySafely {
                        Result.success(tk.glucodata.readNewestHeartRateSample(client, System.currentTimeMillis()))
                    }
                }
            }
            if (latest != null) history.latestHeartRate.value = latest.getOrNull()
            history.refreshRequestedHeartRate(System.currentTimeMillis()) { start, end, size ->
                withTimeoutOrNull(4_000L) {
                    withContext(Dispatchers.IO) {
                        readActivitySafely { tk.glucodata.readHeartRateBuckets(client, start, end, size) }
                    }
                }
            }
        }
        history.awaitNextHeartRateRefresh()
    }
}

private suspend fun refreshChartBloodPressure(context: Context, history: ActivityChartHistory) {
    while (true) {
        val access = withContext(Dispatchers.IO) {
            readActivitySafely { Result.success(context.activityReader(BloodPressureRecord::class)) }
        }
        if (access != null) {
            val client = access.getOrNull()
            history.bloodPressureReadable.value = client != null
            if (client == null) {
                history.bloodPressure.value = emptyList()
                delay(ACTIVITY_REFRESH_MS)
                continue
            }
            val (start, end) = history.currentBloodPressureRange(System.currentTimeMillis())
            val samples = withTimeoutOrNull(4_000L) {
                withContext(Dispatchers.IO) {
                    readActivitySafely {
                        Result.success(tk.glucodata.readBloodPressureSamples(client, context, start, end))
                    }
                }
            }
            if (samples != null) history.bloodPressure.value = samples.getOrNull().orEmpty()
        }
        history.awaitNextBloodPressureRefresh()
    }
}

private suspend fun refreshChartRestingHeartRate(context: Context, history: ActivityChartHistory) {
    while (true) {
        val access = withContext(Dispatchers.IO) {
            readActivitySafely { Result.success(context.activityReader(RestingHeartRateRecord::class)) }
        }
        if (access != null) {
            val client = access.getOrNull()
            history.restingHeartRateReadable.value = client != null
            if (client == null) {
                history.restingHeartRate.value = emptyList()
                history.restingHeartRateCandidates.value = emptyList()
                delay(ACTIVITY_REFRESH_MS)
                continue
            }
            val (start, end) = history.currentRestingHeartRateRange(System.currentTimeMillis())
            // Pad by ±60 s so cuff pulses recorded right around window boundaries pair cleanly.
            val paddedStart = (start - 60_000L).coerceAtLeast(0L)
            val paddedEnd = end + 60_000L
            val candidates = withTimeoutOrNull(4_000L) {
                withContext(Dispatchers.IO) {
                    readActivitySafely {
                        Result.success(tk.glucodata.readRestingHeartRateCandidates(client, paddedStart, paddedEnd))
                    }
                }
            }
            if (candidates != null) {
                val list = candidates.getOrNull().orEmpty()
                history.restingHeartRateCandidates.value = list
                history.restingHeartRate.value = list.map { HeartRateSample(it.timeMillis, it.bpm) }
            }
        }
        history.awaitNextRestingHeartRateRefresh()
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

// These symbols communicate logged effort, not a sensor-detected workout type.
internal fun activityChipIcon(exerciseType: Int?, intensity: JournalIntensity?): ImageVector =
    if (exerciseType != null) exerciseRibbonIcon(exerciseType) else when (intensity) {
        JournalIntensity.LIGHT -> Symbols.DirectionsWalkFilled
        JournalIntensity.MODERATE -> Symbols.SpeedFilled
        JournalIntensity.INTENSE, null -> Symbols.DirectionsRunFilled
    }

internal fun activityDurationHeight(intensity: JournalIntensity?) = when (intensity) {
    null -> 3.dp
    JournalIntensity.LIGHT -> 5.dp
    JournalIntensity.MODERATE -> 8.dp
    JournalIntensity.INTENSE -> 11.dp
}

/** Use the nearest part of the interval, not necessarily its start, as the label's anchor. */
internal fun activityConnectorX(
    intervalStart: Float, intervalEnd: Float, chipLeft: Float, chipRight: Float, inset: Float,
): Pair<Float, Float> {
    val chipCenter = (chipLeft + chipRight) / 2f
    val safeInset = inset.coerceAtMost((chipRight - chipLeft) / 2f)
    val ribbonX = chipCenter.coerceIn(intervalStart, intervalEnd.coerceAtLeast(intervalStart))
    val chipX = ribbonX.coerceIn(chipLeft + safeInset, chipRight - safeInset)
    return ribbonX to chipX
}

internal fun DrawScope.drawActivityRibbon(
    steps: List<List<StepRibbonBucket>>,
    intervals: List<ActivityRibbonInterval>,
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
        for ((start, end, intensity) in intervals) {
            if (end <= viewportStart || start >= viewportEnd) continue
            drawActivityDuration(timeToX(start), timeToX(end), stepY, color, intensity)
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

internal fun DrawScope.drawActivityDuration(
    startX: Float,
    endX: Float,
    y: Float,
    color: Color,
    intensity: JournalIntensity?,
) {
    // Logged effort is a uniform rounded band; only measured steps have a changing contour.
    val width = endX - startX
    if (width <= 0f) return
    val height = activityDurationHeight(intensity).toPx()
    val alpha = when (intensity) {
        null -> 0.30f
        JournalIntensity.LIGHT -> 0.44f
        JournalIntensity.MODERATE -> 0.54f
        JournalIntensity.INTENSE -> 0.64f
    }
    val radius = minOf(width, height) / 2f
    drawRoundRect(
        color = color.copy(alpha = alpha),
        topLeft = Offset(startX, y - height / 2f),
        size = Size(width, height),
        cornerRadius = CornerRadius(radius),
    )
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
