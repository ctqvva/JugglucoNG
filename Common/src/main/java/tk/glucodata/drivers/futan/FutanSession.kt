package tk.glucodata.drivers.futan

class FutanSession(
    private val sn: String,
    private val authKeyHex: String,
    private val mac: String,
    activationMs: Long,
    initialLastIndex: Int,
    private val requestPortableSerial: Boolean = true,
) {

    enum class Target { AUTH, SETTINGS, HISTORY }

    sealed class Action {
        data class Write(val target: Target, val bytes: ByteArray) : Action()
        data class RequestHistory(val start: Int, val count: Int) : Action()
        data class Record(val value: FutanProtocol.FutanRecord, val isHistory: Boolean) : Action()
        data class Battery(val percent: Int) : Action()
        data class Activation(val ms: Long) : Action()
        data class Status(val text: String) : Action()
        data class Interval(val seconds: Int) : Action()
        data class Calibration(val calibration: FutanCalibration) : Action()
        data class GapUnrecoverable(val fromOrder: Int, val toOrder: Int) : Action()
        object AuthRejected : Action()
        object HistoryComplete : Action()
    }

    var isAuthorized: Boolean = false
        private set
    var activationMs: Long = activationMs
        private set
    var maxIndex: Int = 0
        private set
    /** Session-local received history cursor; never authoritative for algorithm persistence. */
    var lastIndex: Int = initialLastIndex
        private set
    /** Highest record order (history or live) received over BLE in this session. */
    var receivedOrder: Int = initialLastIndex
        private set
    /** Highest advertised sensor index we are paginating history toward. */
    var latestAdvertisedIndex: Int = -1
        private set
    var historyInFlight: Boolean = false
        private set

    private var lastSeenOrder: Int = initialLastIndex
    private var historyTargetIndex: Int = -1
    private var historyBatchStart: Int = -1
    private var historyBatchMinOrder: Int = Int.MAX_VALUE
    private var historyBatchMaxOrder: Int = -1
    private var historyBatchReceivedCount: Int = 0
    private var historyGapEndOrder: Int = -1
    private val gapRequestAttempts = HashMap<Int, Int>()
    private val prefixRetryAttempts = HashMap<Int, Int>()
    private var expectedSettingsSubcode: Int? = null
    private val handshakeAdvanced = HashSet<Int>()
    private var authFailed: Boolean = false
    private val keyBytes: ByteArray? = hexToBytes(authKeyHex)
    private val aesKey: ByteArray? = keyBytes?.let { FutanProtocol.deriveAesKey(it) }

    fun onConnected(): List<Action> {
        isAuthorized = false
        authFailed = false
        historyInFlight = false
        historyTargetIndex = -1
        latestAdvertisedIndex = -1
        historyBatchStart = -1
        historyBatchMinOrder = Int.MAX_VALUE
        historyBatchMaxOrder = -1
        historyBatchReceivedCount = 0
        historyGapEndOrder = -1
        gapRequestAttempts.clear()
        prefixRetryAttempts.clear()
        expectedSettingsSubcode = null
        handshakeAdvanced.clear()
        val key = keyBytes ?: return listOf(Action.Status("invalid auth key"))
        return listOf(Action.Write(Target.AUTH, FutanProtocol.authCommand(key)))
    }

    fun onProcessedOrderAdvanced(processedOrder: Int) {
        val iter = gapRequestAttempts.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().key <= processedOrder) iter.remove()
        }
        val retries = prefixRetryAttempts.entries.iterator()
        while (retries.hasNext()) {
            if (retries.next().key <= processedOrder) retries.remove()
        }
    }

    fun requestMissingHistory(startOrder: Int, endOrder: Int): List<Action> {
        if (!isAuthorized || authFailed || historyInFlight) return emptyList()
        if (startOrder < 0 || startOrder > FutanProtocol.MAX_ORDER || endOrder < startOrder) return emptyList()
        val attempts = gapRequestAttempts[startOrder] ?: 0
        if (attempts >= MAX_GAP_REQUEST_ATTEMPTS) return emptyList()
        gapRequestAttempts[startOrder] = attempts + 1
        val cappedEnd = endOrder.coerceAtMost(FutanProtocol.MAX_ORDER)
        if (cappedEnd > historyTargetIndex) historyTargetIndex = cappedEnd
        return startHistoryBatch(startOrder, gapEndOrder = cappedEnd)
    }

    fun onPacket(packet: FutanProtocol.Packet): List<Action> = when (packet) {
        FutanProtocol.Packet.AuthOk -> {
            if (isAuthorized) {
                emptyList()
            } else {
                isAuthorized = true
                if (requestPortableSerial) settingsWrite(FutanProtocol.SUB_SN)
                else settingsWrite(FutanProtocol.SUB_MAX_INDEX)
            }
        }

        is FutanProtocol.Packet.AuthFailed -> {
            isAuthorized = false
            authFailed = true
            historyInFlight = false
            listOf(Action.Status("auth rejected"), Action.AuthRejected)
        }

        is FutanProtocol.Packet.Settings ->
            if (!isAuthorized || authFailed) emptyList() else onSettings(packet)

        is FutanProtocol.Packet.Realtime -> {
            if (!isAuthorized || authFailed) emptyList() else {
                val record = decode(packet.ciphertext, isHistory = false)
                if (record == null) emptyList() else {
                    if (record.order > lastSeenOrder) lastSeenOrder = record.order
                    if (record.order > receivedOrder) receivedOrder = record.order
                    listOf(Action.Record(record, false))
                }
            }
        }

        is FutanProtocol.Packet.History -> {
            if (!isAuthorized || authFailed) return emptyList()
            val actions = mutableListOf<Action>()
            packet.records.forEach { ciphertext ->
                val record = decode(ciphertext, isHistory = true)
                if (record != null) {
                    advance(record.order)
                    if (record.order < historyBatchMinOrder) historyBatchMinOrder = record.order
                    if (record.order > historyBatchMaxOrder) historyBatchMaxOrder = record.order
                    historyBatchReceivedCount++
                    actions += Action.Record(record, true)
                }
            }
            if (packet.last) {
                val batchStart = historyBatchStart
                val batchMin = historyBatchMinOrder
                val batchMax = historyBatchMaxOrder
                val batchCount = historyBatchReceivedCount
                val gapEnd = historyGapEndOrder
                historyInFlight = false
                historyGapEndOrder = -1

                var retryingPrefix = false
                if (batchCount > 0 && batchStart >= 0 && batchMin > batchStart) {
                    // Never declare an order absent that an earlier reply in this recovery
                    // already delivered: keep the lowest gap end seen since the retries began.
                    val confirmedEnd = if (gapEnd >= batchStart) minOf(batchMin - 1, gapEnd) else batchMin - 1
                    val attempts = (prefixRetryAttempts[batchStart] ?: 0) + 1
                    prefixRetryAttempts[batchStart] = attempts
                    if (attempts < MAX_GAP_REQUEST_ATTEMPTS) {
                        // A lost packet looks exactly like a deleted prefix. Retry the missing
                        // orders before declaring them absent so recoverable history survives.
                        actions += startHistoryBatch(batchStart, gapEndOrder = confirmedEnd)
                        retryingPrefix = true
                    } else {
                        // Sensor returned history starting strictly after the requested index
                        // across all bounded retries: [batchStart .. confirmedEnd] are gone.
                        actions += Action.GapUnrecoverable(batchStart, confirmedEnd)
                    }
                } else if (batchCount == 0 && gapEnd >= batchStart && batchStart >= 0 &&
                    (gapRequestAttempts[batchStart] ?: 0) >= MAX_GAP_REQUEST_ATTEMPTS
                ) {
                    // The empty replies only cover the requested window, so probe the rest of
                    // the gap separately instead of declaring it all absent at once.
                    actions += Action.GapUnrecoverable(
                        batchStart,
                        minOf(gapEnd, batchStart + HISTORY_COUNT - 1),
                    )
                }

                if (!retryingPrefix) {
                    val madeProgress = batchCount > 0 && batchMax >= batchStart
                    val nextBatchStart = batchMax + 1
                    if (madeProgress && historyTargetIndex >= 0 && nextBatchStart <= historyTargetIndex &&
                        nextBatchStart <= FutanProtocol.MAX_ORDER
                    ) {
                        actions += startHistoryBatch(nextBatchStart)
                    } else {
                        actions += Action.HistoryComplete
                    }
                }
            }
            actions
        }
    }

    private fun onSettings(packet: FutanProtocol.Packet.Settings): List<Action> {
        val minimum = when (packet.subcode) {
            FutanProtocol.SUB_MAX_INDEX -> 2
            FutanProtocol.SUB_BATTERY -> 1
            FutanProtocol.SUB_STATE -> 1
            FutanProtocol.SUB_ACTIVATION_TIME -> 4
            SUB_ACTIVATION_LEGACY_TIME -> 8
            FutanProtocol.SUB_READY_TIME -> 2
            FutanProtocol.SUB_LATEST_INDEX -> 2
            FutanProtocol.SUB_INTERVAL -> 2
            FutanProtocol.SUB_SN -> 0
            else -> 0
        }
        if (packet.params.size < minimum) return emptyList()
        return onSettingsValid(packet)
    }

    private fun onSettingsValid(packet: FutanProtocol.Packet.Settings): List<Action> = when (packet.subcode) {
        FutanProtocol.SUB_MAX_INDEX -> {
            maxIndex = u16le(packet.params, 0)
            if (shouldAdvanceHandshake(FutanProtocol.SUB_MAX_INDEX, allowOutOfOrder = true)) {
                settingsWrite(FutanProtocol.SUB_BATTERY)
            } else {
                emptyList()
            }
        }

        FutanProtocol.SUB_BATTERY -> {
            val battery = packet.params.firstOrNull()?.toInt()?.and(0xFF) ?: return emptyList()
            val next = if (shouldAdvanceHandshake(FutanProtocol.SUB_BATTERY)) {
                settingsWrite(FutanProtocol.SUB_STATE)
            } else {
                emptyList()
            }
            listOf(Action.Battery(battery)) + next
        }

        FutanProtocol.SUB_STATE ->
            if (shouldAdvanceHandshake(FutanProtocol.SUB_STATE)) {
                settingsWrite(FutanProtocol.SUB_ACTIVATION_TIME)
            } else {
                emptyList()
            }

        FutanProtocol.SUB_ACTIVATION_TIME -> {
            val seconds = u32le(packet.params, 0)
            val actions = mutableListOf<Action>()
            if (seconds != 0L) {
                activationMs = seconds * 1000L
                actions += Action.Activation(activationMs)
            }
            if (shouldAdvanceHandshake(FutanProtocol.SUB_ACTIVATION_TIME)) {
                actions += settingsWrite(FutanProtocol.SUB_READY_TIME)
            }
            actions
        }

        SUB_ACTIVATION_LEGACY_TIME -> {
            val year = u16le(packet.params, 0)
            val month = packet.params.getOrElse(2) { 1 }.toInt() and 0xFF
            val day = packet.params.getOrElse(3) { 1 }.toInt() and 0xFF
            val hour = packet.params.getOrElse(4) { 0 }.toInt() and 0xFF
            val minute = packet.params.getOrElse(5) { 0 }.toInt() and 0xFF
            val second = packet.params.getOrElse(6) { 0 }.toInt() and 0xFF
            val tz = packet.params.getOrElse(7) { 0 }.toInt() and 0xFF
            val actions = mutableListOf<Action>()
            if (year in 2000..2100 && month in 1..12 && day in 1..31 && hour < 24 && minute < 60 && second < 60) {
                val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT"))
                calendar.clear()
                calendar.set(year, month - 1, day, hour, minute, second)
                activationMs = calendar.timeInMillis - tz * 3_600_000L
                actions += Action.Activation(activationMs)
            }
            if (shouldAdvanceHandshake(FutanProtocol.SUB_ACTIVATION_TIME)) {
                actions += settingsWrite(FutanProtocol.SUB_READY_TIME)
            }
            actions
        }

        FutanProtocol.SUB_READY_TIME ->
            if (shouldAdvanceHandshake(FutanProtocol.SUB_READY_TIME)) {
                settingsWrite(FutanProtocol.SUB_LATEST_INDEX)
            } else {
                emptyList()
            }

        FutanProtocol.SUB_LATEST_INDEX -> {
            val latest = u16le(packet.params, 0)
            if (latest == 0xFFFF || !shouldAdvanceHandshake(FutanProtocol.SUB_LATEST_INDEX, allowOutOfOrder = true)) {
                emptyList()
            } else {
                val cappedLatest = latest.coerceAtMost(FutanProtocol.MAX_ORDER)
                latestAdvertisedIndex = cappedLatest
                if (cappedLatest > historyTargetIndex) historyTargetIndex = cappedLatest
                if (historyInFlight) {
                    // Keep the advertised extent for the batch that is already running;
                    // its completion resumes pagination toward this target.
                    emptyList()
                } else {
                    val start = nextStart(lastIndex)
                    if (start <= historyTargetIndex && start <= FutanProtocol.MAX_ORDER) {
                        startHistoryBatch(start)
                    } else {
                        listOf(Action.HistoryComplete)
                    }
                }
            }
        }

        FutanProtocol.SUB_INTERVAL -> {
            val seconds = u16le(packet.params, 0)
            if (seconds in 1..3_600) listOf(Action.Interval(seconds)) else emptyList()
        }

        FutanProtocol.SUB_SN -> {
            val psn = String(packet.params, Charsets.US_ASCII).trimEnd('\u0003', '\u0000').trim()
            val calibration = FutanCalibration.fromSn(psn)
            val actions = mutableListOf<Action>()
            if (calibration != null) actions += Action.Calibration(calibration)
            if (shouldAdvanceHandshake(FutanProtocol.SUB_SN, allowOutOfOrder = true)) {
                actions += settingsWrite(FutanProtocol.SUB_MAX_INDEX)
            }
            actions
        }

        else -> emptyList()
    }

    private fun shouldAdvanceHandshake(stepSubcode: Int, allowOutOfOrder: Boolean = false): Boolean {
        if (stepSubcode in handshakeAdvanced) return false
        if (expectedSettingsSubcode != stepSubcode && !allowOutOfOrder) return false
        handshakeAdvanced.add(stepSubcode)
        if (expectedSettingsSubcode == stepSubcode) expectedSettingsSubcode = null
        return true
    }

    private fun startHistoryBatch(start: Int, gapEndOrder: Int = -1): List<Action> {
        historyInFlight = true
        historyBatchStart = start
        historyBatchMinOrder = Int.MAX_VALUE
        historyBatchMaxOrder = -1
        historyBatchReceivedCount = 0
        historyGapEndOrder = gapEndOrder
        return listOf(Action.RequestHistory(start, HISTORY_COUNT))
    }

    private fun advance(order: Int) {
        if (order > lastIndex) lastIndex = order
        if (order > receivedOrder) receivedOrder = order
    }

    private fun decode(ciphertext: ByteArray, isHistory: Boolean): FutanProtocol.FutanRecord? {
        val key = aesKey ?: return null
        val plain = FutanProtocol.decryptRecord(key, ciphertext) ?: return null
        val eightByteTimestamp = isHistory && ciphertext.size == 56
        return FutanProtocol.parseRecord(plain, eightByteTimestamp)
    }

    private fun settingsWrite(sub: Int): List<Action> {
        expectedSettingsSubcode = sub
        return listOf(Action.Write(Target.SETTINGS, FutanProtocol.genericCommand(sub)))
    }

    companion object {
        const val HISTORY_COUNT = 50
        const val MAX_GAP_REQUEST_ATTEMPTS = 3
        private const val SUB_ACTIVATION_LEGACY_TIME = 0x05

        fun nextStart(lastIndex: Int): Int = maxOf(0, lastIndex + 1)

        private fun hexToBytes(hex: String): ByteArray? {
            val trimmed = hex.trim()
            if (trimmed.length != 16) return null
            if (!trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            val out = ByteArray(8)
            for (i in out.indices) {
                val hi = Character.digit(trimmed[i * 2], 16)
                val lo = Character.digit(trimmed[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun u16le(bytes: ByteArray, offset: Int): Int =
            (bytes.getOrElse(offset) { 0 }.toInt() and 0xFF) or
                ((bytes.getOrElse(offset + 1) { 0 }.toInt() and 0xFF) shl 8)

        private fun u32le(bytes: ByteArray, offset: Int): Long =
            (0 until 4).fold(0L) { acc, i -> acc or ((bytes.getOrElse(offset + i) { 0 }.toInt() and 0xFF).toLong() shl (8 * i)) }
    }
}
