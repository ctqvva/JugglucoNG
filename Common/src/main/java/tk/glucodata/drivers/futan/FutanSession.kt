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
        object AuthRejected : Action()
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

    private var lastSeenOrder: Int = initialLastIndex
    private var authFailed: Boolean = false
    private val keyBytes: ByteArray? = hexToBytes(authKeyHex)
    private val aesKey: ByteArray? = keyBytes?.let { FutanProtocol.deriveAesKey(it) }

    fun onConnected(): List<Action> {
        isAuthorized = false
        authFailed = false
        val key = keyBytes ?: return listOf(Action.Status("invalid auth key"))
        return listOf(Action.Write(Target.AUTH, FutanProtocol.authCommand(key)))
    }

    fun onPacket(packet: FutanProtocol.Packet): List<Action> = when (packet) {
        FutanProtocol.Packet.AuthOk -> {
            isAuthorized = true
            if (requestPortableSerial) settingsWrite(FutanProtocol.SUB_SN)
            else settingsWrite(FutanProtocol.SUB_MAX_INDEX)
        }

        is FutanProtocol.Packet.AuthFailed -> {
            isAuthorized = false
            authFailed = true
            listOf(Action.Status("auth rejected"), Action.AuthRejected)
        }

        is FutanProtocol.Packet.Settings ->
            if (!isAuthorized || authFailed) emptyList() else onSettings(packet)

        is FutanProtocol.Packet.Realtime -> {
            if (!isAuthorized || authFailed) emptyList() else {
                val record = decode(packet.ciphertext, isHistory = false)
                if (record == null) emptyList() else {
                    if (record.order > lastSeenOrder) lastSeenOrder = record.order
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
                    actions += Action.Record(record, true)
                }
            }
            if (packet.last) actions += Action.HistoryComplete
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
            settingsWrite(FutanProtocol.SUB_BATTERY)
        }

        FutanProtocol.SUB_BATTERY -> {
            val battery = packet.params.firstOrNull()?.toInt()?.and(0xFF) ?: return emptyList()
            listOf(Action.Battery(battery)) + settingsWrite(FutanProtocol.SUB_STATE)
        }

        FutanProtocol.SUB_STATE -> settingsWrite(FutanProtocol.SUB_ACTIVATION_TIME)

        FutanProtocol.SUB_ACTIVATION_TIME -> {
            val seconds = u32le(packet.params, 0)
            val actions = mutableListOf<Action>()
            if (seconds != 0L) {
                activationMs = seconds * 1000L
                actions += Action.Activation(activationMs)
            }
            actions + settingsWrite(FutanProtocol.SUB_READY_TIME)
        }

        SUB_ACTIVATION_LEGACY_TIME -> {
            val year = u16le(packet.params, 0)
            val month = packet.params.getOrElse(2) { 1 }.toInt() and 0xFF
            val day = packet.params.getOrElse(3) { 1 }.toInt() and 0xFF
            val hour = packet.params.getOrElse(4) { 0 }.toInt() and 0xFF
            val minute = packet.params.getOrElse(5) { 0 }.toInt() and 0xFF
            val second = packet.params.getOrElse(6) { 0 }.toInt() and 0xFF
            val tz = packet.params.getOrElse(7) { 0 }.toInt() and 0xFF
            if (year in 2000..2100 && month in 1..12 && day in 1..31 && hour < 24 && minute < 60 && second < 60) {
                val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT"))
                calendar.clear()
                calendar.set(year, month - 1, day, hour, minute, second)
                activationMs = calendar.timeInMillis - tz * 3_600_000L
                return listOf(Action.Activation(activationMs)) + settingsWrite(FutanProtocol.SUB_READY_TIME)
            }
            settingsWrite(FutanProtocol.SUB_READY_TIME)
        }

        FutanProtocol.SUB_READY_TIME -> settingsWrite(FutanProtocol.SUB_LATEST_INDEX)

        FutanProtocol.SUB_LATEST_INDEX -> {
            val latest = u16le(packet.params, 0)
            if (latest == 0xFFFF) emptyList() else listOf(
                Action.RequestHistory(nextStart(lastIndex), HISTORY_COUNT),
            )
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
            actions + settingsWrite(FutanProtocol.SUB_MAX_INDEX)
        }

        else -> emptyList()
    }

    private fun advance(order: Int) {
        if (order > lastIndex) lastIndex = order
    }

    private fun decode(ciphertext: ByteArray, isHistory: Boolean): FutanProtocol.FutanRecord? {
        val key = aesKey ?: return null
        val plain = FutanProtocol.decryptRecord(key, ciphertext) ?: return null
        val eightByteTimestamp = isHistory && ciphertext.size == 56
        return FutanProtocol.parseRecord(plain, eightByteTimestamp)
    }

    private fun settingsWrite(sub: Int): List<Action> =
        listOf(Action.Write(Target.SETTINGS, FutanProtocol.genericCommand(sub)))

    companion object {
        const val HISTORY_COUNT = 50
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
