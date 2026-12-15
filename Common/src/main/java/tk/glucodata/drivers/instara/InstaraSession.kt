package tk.glucodata.drivers.instara

class InstaraSession(
    private val sn: String,
    private val activationMs: Long,
    private val intervalMs: Long,
    private val historyCursor: Int = 0,
) {
    private var samplingIntervalMs: Long = intervalMs
    sealed class Action {
        data class Send(val bytes: ByteArray, val delayMs: Long = 0) : Action()
        data class PublishReading(
            val raw: Float,
            val sequenceId: Int,
            val timestampMs: Long,
            val isHistory: Boolean = false,
        ) : Action()
        data class PublishBattery(val percent: Int) : Action()
        data class StatusChanged(val text: String) : Action()
        object HistoryComplete : Action()
    }

    var isAuthorized: Boolean = false
        private set
    var historyComplete: Boolean = false
        private set
    var currentSequenceId: Int = 0
        private set

    private var expectedFrames = 0
    private var receivedFrames = 0
    private var pendingHistory: MutableList<Action.PublishReading>? = null
    private var bufferHistory: Boolean? = null
    private var historyOriginMs: Long? = null

    fun onConnected(): List<Action> {
        isAuthorized = false
        historyComplete = false
        currentSequenceId = 0
        expectedFrames = 0
        receivedFrames = 0
        pendingHistory = null
        bufferHistory = null
        historyOriginMs = null
        return emptyList()
    }

    fun onPacket(packet: InstaraProtocol.Packet): List<Action> = when (packet) {
        is InstaraProtocol.Packet.Handshake -> listOf(
            Action.Send(InstaraProtocol.ack(InstaraProtocol.RSP_HANDSHAKE)),
            Action.Send(
                InstaraProtocol.frame(InstaraProtocol.CMD_SN, sn.toByteArray(Charsets.US_ASCII)),
                delayMs = 100L,
            ),
        )

        is InstaraProtocol.Packet.SnAuth -> {
            if (!packet.ok) {
                isAuthorized = false
                listOf(Action.StatusChanged("SN rejected"))
            } else {
                isAuthorized = true
                val minutes = (samplingIntervalMs / 60_000L).coerceIn(1L, 255L).toInt()
                listOf(
                    Action.Send(InstaraProtocol.frame(InstaraProtocol.CMD_USE_TIME, byteArrayOf(DEFAULT_USE_TIME_DAYS.toByte()))),
                    Action.Send(InstaraProtocol.frame(InstaraProtocol.CMD_SET_DURATION, u16Bytes(minutes))),
                    Action.Send(InstaraProtocol.frame(InstaraProtocol.CMD_SEQUENCE, u16Bytes(historyCursor))),
                )
            }
        }

        is InstaraProtocol.Packet.Realtime -> {
            if (!isAuthorized) return emptyList()
            currentSequenceId = packet.sequenceId
            val nowMs = System.currentTimeMillis()
            val actions = mutableListOf<Action>(
                Action.Send(InstaraProtocol.ack(InstaraProtocol.RSP_BLOOD)),
                Action.PublishReading(packet.glucoseRaw, packet.sequenceId, nowMs),
            )
            flushPendingHistory(nowMs, packet.sequenceId, actions)
            actions
        }

        is InstaraProtocol.Packet.HistoryHeader -> {
            expectedFrames = packet.frameCount
            receivedFrames = 0
            historyComplete = false
            pendingHistory = null
            bufferHistory = null
            historyOriginMs = null
            emptyList()
        }

        is InstaraProtocol.Packet.HistoryPayload -> {
            if (!isAuthorized) return emptyList()
            val nowMs = System.currentTimeMillis()
            val actions = mutableListOf<Action>(Action.Send(InstaraProtocol.ack(InstaraProtocol.RSP_HISTORY)))
            val readings = packet.values.mapIndexed { index, value ->
                val seq = packet.startSequenceId + index
                Action.PublishReading(
                    value,
                    seq,
                    timestampFor(activationMs, seq, samplingIntervalMs, nowMs),
                    isHistory = true,
                )
            }
            val buffering = bufferHistory ?: (
                activationMs <= 0L ||
                    readings.any { activationMs + it.sequenceId.toLong() * samplingIntervalMs > nowMs }
                ).also { bufferHistory = it }
            if (buffering) {
                val pending = pendingHistory ?: mutableListOf<Action.PublishReading>().also {
                    pendingHistory = it
                }
                readings.forEach { pending += it.copy(timestampMs = 0L) }
            } else {
                actions += readings
            }
            currentSequenceId = packet.startSequenceId + packet.values.size - 1
            receivedFrames++
            if (expectedFrames > 0 && receivedFrames >= expectedFrames) {
                historyComplete = true
                flushPendingHistory(nowMs, null, actions)
                actions += Action.HistoryComplete
            }
            actions
        }

        is InstaraProtocol.Packet.Duration -> {
            if (packet.minutes in 1..255) samplingIntervalMs = packet.minutes.toLong() * 60_000L
            emptyList()
        }

        is InstaraProtocol.Packet.Battery -> listOf(
            Action.Send(InstaraProtocol.ack(InstaraProtocol.RSP_BATTERY)),
            Action.PublishBattery(packet.percent),
        )

        is InstaraProtocol.Packet.Simple ->
            if (InstaraProtocol.needsAck(packet.cmd)) {
                listOf(Action.Send(InstaraProtocol.ack(packet.cmd)))
            } else {
                emptyList()
            }

        else -> emptyList()
    }

    private fun flushPendingHistory(
        nowMs: Long,
        anchorSequenceId: Int?,
        actions: MutableList<Action>,
    ) {
        val pending = pendingHistory ?: return
        if (pending.isEmpty()) {
            pendingHistory = null
            return
        }
        // One origin per download: a later frame must not be re-dated from its own highest
        // sequence (that would move it forward to "now").
        val origin = historyOriginMs ?: run {
            // Without a realtime anchor the newest sample would have to be assumed to be "now",
            // which presents stale history as current. Keep it pending until an anchor arrives.
            val newest = anchorSequenceId?.coerceAtLeast(pending.maxOf { it.sequenceId }) ?: return
            (nowMs - newest.toLong() * samplingIntervalMs).also { historyOriginMs = it }
        }
        pendingHistory = null
        pending.forEach { reading ->
            actions += reading.copy(
                timestampMs = (origin + reading.sequenceId.toLong() * samplingIntervalMs)
                    .coerceAtMost(nowMs),
            )
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_MIN = 5
        const val MGDL_PER_MMOL = 18.0182f
        private const val DEFAULT_USE_TIME_DAYS = 14

        fun mmolToMgdl(mmol: Float): Float = mmol * MGDL_PER_MMOL

        fun timestampFor(activationMs: Long, sequenceId: Int, intervalMs: Long, nowMs: Long): Long {
            if (activationMs <= 0L) return nowMs
            val start = activationMs.coerceAtMost(nowMs)
            return (start + sequenceId.toLong() * intervalMs).coerceIn(start, nowMs)
        }

        fun dedupBySequenceId(readings: List<Pair<Int, Float>>): List<Pair<Int, Float>> {
            val seen = HashSet<Int>()
            return readings.filter { seen.add(it.first) }
        }

        private fun u16Bytes(value: Int): ByteArray =
            byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
    }
}
