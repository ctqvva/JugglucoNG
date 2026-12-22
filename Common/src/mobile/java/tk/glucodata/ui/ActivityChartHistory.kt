package tk.glucodata.ui

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.HealthConnectBloodPressureSample
import tk.glucodata.RestingPulseCandidate

private const val DEFAULT_BLOOD_PRESSURE_WINDOW_MS = 30L * 86_400_000L

/** A single chart history owner above the Dashboard and Journal destinations. */
internal class ActivityChartHistory {
    val steps = ActivityStepCache()
    val stepsReadable = MutableStateFlow(false)
    val exercises = MutableStateFlow<List<RibbonExercise>>(emptyList())
    val exercisesReadable = MutableStateFlow(false)

    private val stepDays = MutableStateFlow<List<ActivityStepDay>>(emptyList())
    private val viewportChanged = Channel<Unit>(Channel.CONFLATED)

    fun requestSteps(days: List<ActivityStepDay>) {
        if (stepDays.value == days) return
        stepDays.value = days
        viewportChanged.trySend(Unit)
    }

    suspend fun refreshRequestedSteps(
        now: Long,
        read: suspend (start: Long, end: Long, bucketMinutes: Long) -> List<StepRibbonBucket>?,
    ) {
        viewportChanged.tryReceive()
        val requested = stepDays.value
        // Retain an in-flight day across a pan, then skip prefetches for the old viewport.
        steps.refresh(requested, now, isCurrent = { stepDays.value == requested }, read = read)
    }

    suspend fun awaitNextStepRefresh() {
        withTimeoutOrNull(ACTIVITY_REFRESH_MS) { viewportChanged.receive() }
    }

    // Heart rate has its own days and its own wake-up, so a heart rate pan does not
    // re-read steps and the steps path stays as it was.
    val heartRate = HeartRateCache()
    val heartRateReadable = MutableStateFlow(false)
    val latestHeartRate = MutableStateFlow<HeartRateSample?>(null)
    val restingHeartRate = MutableStateFlow<List<HeartRateSample>>(emptyList())
    val restingHeartRateCandidates = MutableStateFlow<List<RestingPulseCandidate>>(emptyList())
    val restingHeartRateReadable = MutableStateFlow(false)
    private val restingHeartRateRange = MutableStateFlow<Pair<Long, Long>?>(null)
    private val restingHeartRateChanged = Channel<Unit>(Channel.CONFLATED)
    private val heartRateDays = MutableStateFlow<List<ActivityStepDay>>(emptyList())
    private val heartRateViewportChanged = Channel<Unit>(Channel.CONFLATED)

    fun requestRestingHeartRateRange(startMillis: Long, endMillis: Long) {
        if (endMillis <= startMillis) return
        val current = restingHeartRateRange.value
        val expanded = if (current == null) {
            startMillis to endMillis
        } else {
            minOf(current.first, startMillis) to maxOf(current.second, endMillis)
        }
        if (expanded == current) return
        restingHeartRateRange.value = expanded
        restingHeartRateChanged.trySend(Unit)
    }

    fun currentRestingHeartRateRange(now: Long): Pair<Long, Long> {
        restingHeartRateChanged.tryReceive()
        val defaultStart = (now - DEFAULT_BLOOD_PRESSURE_WINDOW_MS).coerceAtLeast(0L)
        val requested = restingHeartRateRange.value ?: return defaultStart to now
        return minOf(requested.first, defaultStart).coerceAtLeast(0L) to maxOf(requested.second, now)
    }

    suspend fun awaitNextRestingHeartRateRefresh() {
        withTimeoutOrNull(ACTIVITY_REFRESH_MS) { restingHeartRateChanged.receive() }
    }

    fun requestHeartRate(days: List<ActivityStepDay>) {
        if (heartRateDays.value == days) return
        heartRateDays.value = days
        heartRateViewportChanged.trySend(Unit)
    }

    suspend fun refreshRequestedHeartRate(
        now: Long,
        read: suspend (start: Long, end: Long, bucketMinutes: Long) -> List<HeartRateBucket>?,
    ) {
        heartRateViewportChanged.tryReceive()
        val requested = heartRateDays.value
        heartRate.refresh(requested, now, isCurrent = { heartRateDays.value == requested }, read = read)
    }

    suspend fun awaitNextHeartRateRefresh() {
        withTimeoutOrNull(ACTIVITY_REFRESH_MS) { heartRateViewportChanged.receive() }
    }

    // Blood pressure is read live and read-only from Health Connect over the active
    // range (at least the last 30 days), refreshing on viewport changes and resume so
    // corrections and deletions in Health Connect appear without keeping a Room copy.
    val bloodPressure = MutableStateFlow<List<HealthConnectBloodPressureSample>>(emptyList())
    val bloodPressureReadable = MutableStateFlow(false)
    private val bloodPressureRange = MutableStateFlow<Pair<Long, Long>?>(null)
    private val bloodPressureChanged = Channel<Unit>(Channel.CONFLATED)

    fun requestBloodPressureRange(startMillis: Long, endMillis: Long) {
        if (endMillis <= startMillis) return
        val current = bloodPressureRange.value
        val expanded = if (current == null) {
            startMillis to endMillis
        } else {
            minOf(current.first, startMillis) to maxOf(current.second, endMillis)
        }
        if (expanded == current) return
        bloodPressureRange.value = expanded
        bloodPressureChanged.trySend(Unit)
    }

    fun currentBloodPressureRange(now: Long): Pair<Long, Long> {
        bloodPressureChanged.tryReceive()
        val defaultStart = (now - DEFAULT_BLOOD_PRESSURE_WINDOW_MS).coerceAtLeast(0L)
        val requested = bloodPressureRange.value ?: return defaultStart to now
        return minOf(requested.first, defaultStart).coerceAtLeast(0L) to maxOf(requested.second, now)
    }

    suspend fun awaitNextBloodPressureRefresh() {
        withTimeoutOrNull(ACTIVITY_REFRESH_MS) { bloodPressureChanged.receive() }
    }
}
