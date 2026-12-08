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
}
