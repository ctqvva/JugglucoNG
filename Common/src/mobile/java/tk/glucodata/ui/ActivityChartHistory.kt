package tk.glucodata.ui

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull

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
    val restingHeartRateReadable = MutableStateFlow(false)
    private val heartRateDays = MutableStateFlow<List<ActivityStepDay>>(emptyList())
    private val heartRateViewportChanged = Channel<Unit>(Channel.CONFLATED)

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
}
