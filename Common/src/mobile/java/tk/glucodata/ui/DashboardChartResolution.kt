package tk.glucodata.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Everything the chart derives from its data before it can draw: the
 * smoothed primary series, the smoothed peer series, and the resolved model.
 *
 * Kept together because they must agree — the draw path indexes [renderData]
 * and asks [chartModel] for the value at that point's timestamp — so they are
 * only ever swapped in as one.
 */
internal class ChartResolution(
    val renderData: List<GlucosePoint>,
    val peerChartSeries: List<PeerSensorChartSeries>,
    val chartModel: tk.glucodata.chart.HistoryChartModel,
    val inputs: ChartResolutionInputs? = null,
)

/**
 * The inputs a resolution is built from. Lists are compared by identity: the
 * timeline is tens of thousands of points, and a structural comparison on every
 * recomposition would cost about what the resolution itself does.
 */
internal class ChartResolutionInputs(
    val safeData: List<GlucosePoint>,
    val multiSensorDisplay: MultiSensorDisplayData,
    val graphSmoothingMinutes: Int,
    val graphCollapseMinutes: Int,
    val mainSensorOwnership: tk.glucodata.chart.MainSensorOwnership,
    val calibrationRevision: Long,
    val viewMode: Int,
    val hasCalibration: Boolean,
    val hideInitialWhenCalibrated: Boolean,
    val primarySerial: String?,
    val primaryColorArgb: Int,
    val isMmol: Boolean = true,
    val settlingDisplay: Boolean = false,
    val selectionRevision: Long = -1L,
    val historyCalibrationGraceMs: Long? = null,
) {
/** A settling or stale selection snapshot cannot replace the current chart. */
fun isCoherent(): Boolean =
    !settlingDisplay && (
        primarySerial == null || (
            multiSensorDisplay.primarySeries?.let {
                tk.glucodata.SensorIdentity.matches(it.sensorId, primarySerial)
            } != false &&
            multiSensorDisplay.series.none {
                tk.glucodata.SensorIdentity.matches(it.sensorId, primarySerial)
            }
        )
    )

    fun sameAs(other: ChartResolutionInputs): Boolean =
        safeData === other.safeData &&
            multiSensorDisplay === other.multiSensorDisplay &&
            graphSmoothingMinutes == other.graphSmoothingMinutes &&
            graphCollapseMinutes == other.graphCollapseMinutes &&
            mainSensorOwnership === other.mainSensorOwnership &&
            calibrationRevision == other.calibrationRevision &&
            selectionRevision == other.selectionRevision &&
            settlingDisplay == other.settlingDisplay &&
            historyCalibrationGraceMs == other.historyCalibrationGraceMs &&
            viewMode == other.viewMode &&
            hasCalibration == other.hasCalibration &&
            hideInitialWhenCalibrated == other.hideInitialWhenCalibrated &&
            primarySerial == other.primarySerial &&
            isMmol == other.isMmol &&
            primaryColorArgb == other.primaryColorArgb
}

/**
 * Selection is independent of the source of the newest merged reading.
 * The history-only chart can still infer its identity when no selection was supplied.
 */
internal fun chartPrimaryIdentity(
    selectedPrimary: String?,
    selectedHistory: MultiSensorDisplayData,
    mergedHistory: List<GlucosePoint>,
): String? = selectedPrimary?.takeIf { it.isNotBlank() }
    ?: selectedHistory.primarySeries?.sensorId?.takeIf { it.isNotBlank() }
    ?: mergedHistory.lastOrNull()?.sensorSerial

/** Two recent charts survive tab navigation; only exactly matching inputs are reusable. */
internal class ChartResolutionCache {
    private val entries = ArrayList<Pair<ChartResolutionInputs, ChartResolution>>(2)

    fun get(inputs: ChartResolutionInputs): ChartResolution? =
        entries.firstOrNull { inputs.sameAs(it.first) }?.second

    fun resolveCurrent(
        inputs: ChartResolutionInputs,
        isCurrent: () -> Boolean,
        resolve: (ChartResolutionInputs) -> ChartResolution,
    ): ChartResolution? {
        if (!isCurrent()) return null
        return get(inputs) ?: resolve(inputs).takeIf { isCurrent() }?.also { put(inputs, it) }
    }

    fun put(inputs: ChartResolutionInputs, resolution: ChartResolution) {
        entries.removeAll { inputs.sameAs(it.first) }
        entries.add(0, inputs to resolution)
        if (entries.size > 2) entries.removeAt(entries.lastIndex)
    }
}

// Accessed on the composition/main dispatcher only. No Context or resolver is retained.
private val recentChartResolutions = ChartResolutionCache()

private fun cachedOrResolve(
    inputs: ChartResolutionInputs,
    resolve: (ChartResolutionInputs) -> ChartResolution,
): ChartResolution? = recentChartResolutions.resolveCurrent(
    inputs,
    isCurrent = { tk.glucodata.data.calibration.CalibrationManager.canPresent(inputs.calibrationRevision) },
    resolve = resolve,
)

/**
 * Resolves the chart off the main thread, keeping the last resolution on
 * screen until the next one is ready.
 *
 * Smoothing and the model builder are each a pass over the list the chart is
 * handed — the stretches loaded around its viewport, see
 * GlucoseRepository.getMergedWindowFlowRaw, and before that the whole store.
 * Run inside `remember` they were a main-thread pass per emission, once a
 * minute. The first resolution is still synchronous, so the chart's first
 * frame is the same frame it always was; only the updates move.
 *
 * [inputs] must be the same instance while nothing changed — build it with
 * `remember` keyed on its parts. The effect is keyed on it, so a change of
 * inputs while a resolution is in flight abandons the stale computation, and
 * a recomposition that changes nothing (a viewport animation, a tick of the
 * age colour) leaves the in-flight one alone.
 */
private class ChartResolutionHolder(
    var resolvedFor: ChartResolutionInputs?,
    var resolution: ChartResolution,
)

/** A resolution that reaches the live edge, for [tk.glucodata.ReadingPipelineTrace]; browsing older stretches is not traced. */
private fun traceLiveEdge(inputs: ChartResolutionInputs, tookMs: Long, restarts: Int) {
    val newest = inputs.safeData.lastOrNull()?.timestamp ?: return
    if (System.currentTimeMillis() - newest > 10 * 60_000L) return
    tk.glucodata.ReadingPipelineTrace.chartResolved(newest, tookMs, restarts)
}

@Composable
internal fun rememberChartResolution(
    inputs: ChartResolutionInputs,
    resolve: (ChartResolutionInputs) -> ChartResolution,
): ChartResolution {
    // A plain holder rather than state, so the synchronous path below can
    // replace the resolution during composition without writing a state that
    // this same composition has already read; the async path bumps
    // [asyncRevision] to be recomposed.
    val holder = remember {
        val initial = if (inputs.isCoherent()) cachedOrResolve(inputs, resolve) else null
        ChartResolutionHolder(
            inputs.takeIf { initial != null },
            initial ?: ChartResolution(emptyList(), emptyList(), tk.glucodata.chart.HistoryChartModel.EMPTY),
        )
    }
    var asyncRevision by remember { mutableStateOf(0) }
    // Diagnostics: inputs that restarted the resolution before it could publish.
    val restarts = remember { intArrayOf(0) }
    // The first frame *with data* is the one that matters, and it is still
    // resolved in composition: a chart that composed empty — the history
    // screen waiting for a range to load — draws its first readings in the
    // frame they arrive, not a resolution later.
    if (inputs.isCoherent() && holder.resolvedFor?.sameAs(inputs) != true &&
        holder.resolution.renderData.isEmpty() && inputs.safeData.isNotEmpty()
    ) {
        cachedOrResolve(inputs, resolve)?.let {
            holder.resolution = it
            holder.resolvedFor = inputs
        }
    }
    LaunchedEffect(inputs) {
        if (!inputs.isCoherent() || holder.resolvedFor?.sameAs(inputs) == true) return@LaunchedEffect
        restarts[0]++
        val startedMs = android.os.SystemClock.elapsedRealtime()
        val resolution = recentChartResolutions.get(inputs)
            ?: withContext(Dispatchers.Default) { resolve(inputs) }
        // A calibration may have changed during the background build, before
        // Compose has observed it and cancelled this effect.
        if (!tk.glucodata.data.calibration.CalibrationManager.canPresent(inputs.calibrationRevision)) {
            return@LaunchedEffect
        }
        recentChartResolutions.put(inputs, resolution)
        traceLiveEdge(inputs, android.os.SystemClock.elapsedRealtime() - startedMs, restarts[0] - 1)
        restarts[0] = 0
        holder.resolution = resolution
        holder.resolvedFor = inputs
        asyncRevision++
    }
    return remember(asyncRevision, holder.resolution) { holder.resolution }
}
