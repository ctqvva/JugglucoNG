package tk.glucodata.drivers.instara

data class InstaraReading(
    val raw: Float,
    val sequenceId: Int,
    val timestampMs: Long,
)

interface InstaraPublishSink {
    fun live(reading: InstaraReading)

    /** True when the batch was committed durably, so the cursor may advance past it. */
    fun history(readings: List<InstaraReading>): Boolean
}

/**
 * Turns session actions into storage calls, keeping the timestamp and sequence id the session
 * computed. One instance lives for the driver's lifetime so a retransmitted history frame cannot
 * publish a second copy of the same point after a reconnect.
 */
class InstaraActionRouter(private val sink: InstaraPublishSink) {

    private var lastStoredSequenceId: Int? = null
    private var lastLiveSequenceId: Int? = null

    /** First sequence of a batch that failed to store; later batches wait for its replay. */
    private var gapSequenceId: Int? = null

    fun route(actions: List<InstaraSession.Action>) {
        val readings = actions.filterIsInstance<InstaraSession.Action.PublishReading>()
        // History first: the native mirror window is opened by the first write and never moves
        // backwards, so a live reading written first would leave older history outside it.
        storeHistory(readings.filter { it.isHistory })
        readings.filterNot { it.isHistory }.forEach(::deliverLive)
    }

    private fun storeHistory(actions: List<InstaraSession.Action.PublishReading>) {
        if (actions.isEmpty()) return
        // Nothing past a failed batch may be stored: its cursor has to stay at the gap until
        // the sensor replays it, or the missing readings are skipped for good.
        gapSequenceId?.let { gap ->
            if (actions.minOf { it.sequenceId } > gap) return
        }
        val history = actions
            .filter { action -> lastStoredSequenceId?.let { action.sequenceId > it } ?: true }
            .map { InstaraReading(it.raw, it.sequenceId, it.timestampMs) }
        if (history.isEmpty()) return
        val accepted = sink.history(history)
        val lowest = history.minOf { it.sequenceId }
        val highest = history.maxOf { it.sequenceId }
        if (accepted) {
            val gap = gapSequenceId
            if (gap == null || (lowest <= gap && highest >= gap)) {
                gapSequenceId = null
                lastStoredSequenceId = highest
            }
        } else if (gapSequenceId == null || lowest < gapSequenceId!!) {
            gapSequenceId = lowest
        }
    }

    private fun deliverLive(action: InstaraSession.Action.PublishReading) {
        // Storage dedup must never suppress the live alert path: a retransmitted point
        // that history already stored still deserves one live delivery.
        if (lastLiveSequenceId == action.sequenceId) return
        lastLiveSequenceId = action.sequenceId
        sink.live(InstaraReading(action.raw, action.sequenceId, action.timestampMs))
    }
}
