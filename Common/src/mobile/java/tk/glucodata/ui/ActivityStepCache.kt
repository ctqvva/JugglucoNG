package tk.glucodata.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

internal const val ACTIVITY_HISTORY_MS = 14 * 86_400_000L
internal const val ACTIVITY_REFRESH_MS = 120_000L
private const val DAY_MS = 86_400_000L
private const val HISTORICAL_REFRESH_MS = 10 * 60_000L

internal data class ActivityStepDay(val start: Long, val bucketMinutes: Long) {
    val end: Long get() = start + DAY_MS
}

internal fun activityStepDays(center: Long, duration: Long, now: Long = System.currentTimeMillis()): List<ActivityStepDay> {
    val bucketMinutes = when {
        duration <= 3 * 3_600_000L -> 1L
        duration <= 12 * 3_600_000L -> 5L
        duration <= 2 * DAY_MS -> 15L
        else -> 60L
    }
    val start = maxOf(center - duration / 2, now - ACTIVITY_HISTORY_MS)
    val end = minOf(center + duration / 2, now)
    if (start >= end) return emptyList()
    fun dayStart(time: Long) = Math.floorDiv(time, DAY_MS) * DAY_MS
    val first = dayStart(start)
    val last = dayStart(end - 1)
    return buildList {
        for (day in first..last step DAY_MS) add(ActivityStepDay(day, bucketMinutes))
        if (first > dayStart(now - ACTIVITY_HISTORY_MS)) add(ActivityStepDay(first - DAY_MS, bucketMinutes))
        if (last < dayStart(now)) add(ActivityStepDay(last + DAY_MS, bucketMinutes))
    }
}

/** In-memory day slices shared by the Dashboard and Journal. */
internal class ActivityStepCache {
    data class Page(val buckets: List<StepRibbonBucket>, val readAt: Long, val end: Long)

    private val lock = Mutex()
    private val pages = MutableStateFlow<Map<ActivityStepDay, Page>>(emptyMap())
    val changes = pages.asStateFlow()

    suspend fun refresh(
        days: List<ActivityStepDay>,
        now: Long,
        isCurrent: () -> Boolean = { true },
        read: suspend (start: Long, end: Long, bucketMinutes: Long) -> List<StepRibbonBucket>?,
    ) {
        val oldest = now - ACTIVITY_HISTORY_MS
        lock.withLock {
            pages.value = pages.value.filterKeys { it.end > oldest }
        }
        for (day in days) {
            if (!isCurrent()) return
            val start = maxOf(day.start, oldest)
            val end = minOf(day.end, now)
            if (start >= end) continue
            lock.withLock {
                val old = pages.value[day]
                val freshness = if (old?.end == day.end) HISTORICAL_REFRESH_MS else ACTIVITY_REFRESH_MS
                if (old != null && now - old.readAt in 0 until freshness) return@withLock
                val buckets = read(start, end, day.bucketMinutes) ?: return@withLock
                pages.value += day to Page(buckets, now, end)
            }
        }
    }

    suspend fun clear() = lock.withLock { pages.value = emptyMap() }

    fun buckets(days: List<ActivityStepDay>, snapshot: Map<ActivityStepDay, Page> = pages.value): List<StepRibbonBucket> {
        return days.flatMap { day ->
            val page = snapshot[day] ?: snapshot.entries
                .filter { it.key.start == day.start }
                .minByOrNull { abs(it.key.bucketMinutes - day.bucketMinutes) }?.value
            page?.buckets.orEmpty()
        }
    }
}
