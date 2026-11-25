package tk.glucodata.drivers.futan

class FutanSession(
    private val sn: String,
    private val authKeyHex: String,
    private val mac: String,
    activationMs: Long,
    initialLastIndex: Int,
) {

    enum class Target { AUTH, SETTINGS, HISTORY }

    sealed class Action {
        data class Write(val target: Target, val bytes: ByteArray) : Action()
        data class RequestHistory(val start: Int, val count: Int) : Action()
        data class Record(val value: FutanProtocol.FutanRecord, val isHistory: Boolean) : Action()
        data class Battery(val percent: Int) : Action()
        data class Status(val text: String) : Action()
        object HistoryComplete : Action()
    }

    var isAuthorized: Boolean = false
        private set
    var activationMs: Long = activationMs
        private set
    var maxIndex: Int = 0
        private set
    var lastIndex: Int = initialLastIndex
        private set

    private val keyBytes: ByteArray? = hexToBytes(authKeyHex)

    fun onConnected(): List<Action> {
        val key = keyBytes ?: return listOf(Action.Status("invalid auth key"))
        return listOf(Action.Write(Target.AUTH, FutanProtocol.authCommand(key)))
    }

    fun onPacket(packet: FutanProtocol.Packet): List<Action> = when (packet) {
        FutanProtocol.Packet.AuthOk -> {
            isAuthorized = true
            settingsWrite(FutanProtocol.SUB_MAX_INDEX)
        }

        is FutanProtocol.Packet.AuthFailed -> listOf(Action.Status("auth rejected"))

        is FutanProtocol.Packet.Settings -> onSettings(packet)

        is FutanProtocol.Packet.Realtime -> {
            val record = decode(packet.ciphertext)
            if (record == null) emptyList() else {
                advance(record.order)
                listOf(Action.Record(record, false))
            }
        }

        is FutanProtocol.Packet.History -> {
            val actions = mutableListOf<Action>()
            packet.records.forEach { ciphertext ->
                val record = decode(ciphertext)
                if (record != null) {
                    advance(record.order)
                    actions += Action.Record(record, true)
                }
            }
            if (packet.last) actions += Action.HistoryComplete
            actions
        }
    }

    private fun onSettings(packet: FutanProtocol.Packet.Settings): List<Action> = when (packet.subcode) {
        FutanProtocol.SUB_MAX_INDEX -> {
            maxIndex = u16le(packet.params, 0)
            settingsWrite(FutanProtocol.SUB_BATTERY)
        }

        FutanProtocol.SUB_BATTERY -> {
            val battery = packet.params.firstOrNull()?.toInt()?.and(0xFF) ?: return emptyList()
            listOf(Action.Battery(battery)) + settingsWrite(FutanProtocol.SUB_STATE)
        }

        FutanProtocol.SUB_STATE -> settingsWrite(FutanProtocol.SUB_ACTIVATION_TIME)

        FutanProtocol.SUB_ACTIVATION_TIME -> {
            val seconds = u32le(packet.params, 0)
            if (seconds != 0L) activationMs = seconds * 1000L
            settingsWrite(FutanProtocol.SUB_READY_TIME)
        }

        FutanProtocol.SUB_READY_TIME -> settingsWrite(FutanProtocol.SUB_LATEST_INDEX)

        FutanProtocol.SUB_LATEST_INDEX -> {
            val latest = u16le(packet.params, 0)
            if (latest == 0xFFFF) emptyList() else listOf(
                Action.RequestHistory(nextStart(lastIndex), HISTORY_COUNT),
            )
        }

        else -> emptyList()
    }

    private fun advance(order: Int) {
        if (order > lastIndex) lastIndex = order
    }

    private fun decode(ciphertext: ByteArray): FutanProtocol.FutanRecord? {
        val key = keyBytes ?: return null
        return FutanProtocol.parseRecord(FutanProtocol.decryptRecord(FutanProtocol.deriveAesKey(key), ciphertext) ?: return null)
    }

    private fun settingsWrite(sub: Int): List<Action> =
        listOf(Action.Write(Target.SETTINGS, FutanProtocol.genericCommand(sub)))

    companion object {
        const val HISTORY_COUNT = 50

        fun nextStart(lastIndex: Int): Int = lastIndex + 1

        private fun hexToBytes(hex: String): ByteArray? {
            val trimmed = hex.trim()
            if (trimmed.length % 2 != 0) return null
            val out = ByteArray(trimmed.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(trimmed[i * 2], 16)
                val lo = Character.digit(trimmed[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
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
