package tk.glucodata.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

private const val HEART_RATE_HISTORICAL_REFRESH_MS = 10 * 60_000L

/**
 * In-memory day slices of heart rate, shared by the Dashboard and Journal. It has the same
 * shape and refresh rules as [ActivityStepCache]; the two stay separate so this change does
 * not touch the steps path.
 */
internal class HeartRateCache {
    data class Page(val buckets: List<HeartRateBucket>, val readAt: Long, val end: Long)

    private val lock = Mutex()
    private val pages = MutableStateFlow<Map<ActivityStepDay, Page>>(emptyMap())
    val changes = pages.asStateFlow()

    suspend fun refresh(
        days: List<ActivityStepDay>,
        now: Long,
        isCurrent: () -> Boolean = { true },
        read: suspend (start: Long, end: Long, bucketMinutes: Long) -> List<HeartRateBucket>?,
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
                val freshness = if (old?.end == day.end) HEART_RATE_HISTORICAL_REFRESH_MS else ACTIVITY_REFRESH_MS
                if (old != null && now - old.readAt in 0 until freshness) return@withLock
                val buckets = read(start, end, day.bucketMinutes) ?: return@withLock
                pages.value += day to Page(buckets, now, end)
            }
        }
    }

    suspend fun clear() = lock.withLock { pages.value = emptyMap() }

    fun buckets(days: List<ActivityStepDay>, snapshot: Map<ActivityStepDay, Page> = pages.value): List<HeartRateBucket> {
        return days.flatMap { day ->
            val page = snapshot[day] ?: snapshot.entries
                .filter { it.key.start == day.start }
                .minByOrNull { abs(it.key.bucketMinutes - day.bucketMinutes) }?.value
            page?.buckets.orEmpty()
        }
    }
}
