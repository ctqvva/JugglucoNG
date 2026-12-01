package tk.glucodata.drivers.sibionics.gs3

private fun u8(byte: Byte): Int = byte.toInt() and 0xFF

private fun u16(bytes: ByteArray, offset: Int): Int =
    u8(bytes[offset]) or (u8(bytes[offset + 1]) shl 8)

// 16-byte little-endian record: 0 temperature, 2 dump, 4 current, 6 display,
// 8 algorithm (XOR-masked), 10/11 state bitfields, 12 CE, 14 RE.
// SibionicsKit Protocol/SibionicsRecord.swift:3-40,56-111.
data class SibionicsGs3V3Record(
    val index: Int,
    val temperatureRaw: Int,
    val dumpRaw: Int,
    val currentRaw: Int,
    val displayGlucoseRaw: Int,
    val algorithmGlucoseRaw: Int,
    val trend: Int,
    val presentCState: Boolean,
    val algorithmCState: Int,
    val tstate: Int,
    val dstate: Int,
    val ceRaw: Int,
    val reRaw: Int,
) {
    // Values >= 0xFF00 are sentinels; 0xFF01 is "no result".
    // SibionicsKit Protocol/SibionicsRecord.swift:56-111.
    val hasGlucose: Boolean get() = displayGlucoseRaw < 0xFF00

    // SibionicsKit Protocol/SibionicsRecord.swift:56-111, Protocol/SibionicsRecord.swift:120-203.
    val mmol: Double? get() = if (hasGlucose) displayGlucoseRaw / 10.0 else null
    val mgdl: Double? get() = mmol?.times(SibionicsGs3V3Constants.MGDL_PER_MMOLL)

    companion object {
        // The algorithm value is diagnostics only; the display value is the one forwarded.
        // SibionicsKit Protocol/SibionicsRecord.swift:22-40.
        fun decode(bytes: ByteArray, index: Int): SibionicsGs3V3Record? {
            if (bytes.size < 16) return null
            val byte10 = u8(bytes[10])
            val byte11 = u8(bytes[11])
            return SibionicsGs3V3Record(
                index = index,
                temperatureRaw = u16(bytes, 0),
                dumpRaw = u16(bytes, 2),
                currentRaw = u16(bytes, 4),
                displayGlucoseRaw = u16(bytes, 6),
                algorithmGlucoseRaw = u16(bytes, 8) xor SibionicsGs3V3Constants.GLUCOSE_MASK,
                trend = byte10 and 0x07,
                presentCState = byte10 and 0x08 != 0,
                algorithmCState = (byte10 shr 4) and 0x0F,
                tstate = byte11 and 0x03,
                dstate = (byte11 shr 2) and 0x07,
                ceRaw = u16(bytes, 12),
                reRaw = u16(bytes, 14),
            )
        }
    }
}

// [count u8][start u16le][16-byte record × count][tail u16le]. A zero count ends the
// batch regardless of trailing bytes; the tail is parsed but not interpreted.
// SibionicsKit Protocol/SibionicsRecord.swift:120-203, Protocol/SibionicsReply.swift:27-46.
object SibionicsGs3V3Page {
    data class Page(
        val cmd: Int,
        val startIndex: Int,
        val records: List<SibionicsGs3V3Record>,
        val tail: Int?,
    )

    fun parse(plain: ByteArray): Page? {
        val frame = SibionicsGs3V3Frame.parse(plain) ?: return null
        val cmd = frame.cmd
        if (cmd != SibionicsGs3V3Constants.CMD_DATA_LIVE &&
            cmd != SibionicsGs3V3Constants.CMD_DATA_CACHED &&
            cmd != SibionicsGs3V3Constants.CMD_DATA_HISTORY
        ) return null

        val payload = frame.payload
        if (payload.isEmpty()) return null
        val count = u8(payload[0])
        if (count == 0) return Page(cmd, 0, emptyList(), null)

        val recordsOffset = 3
        val tailOffset = recordsOffset + 16 * count
        if (payload.size < tailOffset + 2) return null

        val startIndex = u16(payload, 1)
        val records = ArrayList<SibionicsGs3V3Record>(count)
        for (i in 0 until count) {
            val recordOffset = recordsOffset + 16 * i
            val record = SibionicsGs3V3Record.decode(
                payload.copyOfRange(recordOffset, recordOffset + 16),
                startIndex + i,
            ) ?: return null
            records.add(record)
        }
        return Page(cmd, startIndex, records, u16(payload, tailOffset))
    }
}

// Record time = activatedAt + index × 60 s; warmup and wear only gate forwarding.
// One in five one-minute records carries a value; index is the global sequence number.
// SibionicsKit Sensor/SibionicsSensorMonitor.swift:289-325, Services/CGMManager+Ingest.swift:5-7,86-92.
object SibionicsGs3V3Forwarding {
    fun shouldForward(record: SibionicsGs3V3Record, activatedAtMs: Long, nowMs: Long): Boolean {
        if (!record.hasGlucose || record.displayGlucoseRaw < 10 || record.presentCState) return false
        if (record.index % 5 != 0) return false
        val recordTimeMs = activatedAtMs + record.index.toLong() * 60_000L
        if (recordTimeMs > nowMs) return false
        return activatedAtMs + SibionicsGs3V3Constants.WARMUP_MS <= recordTimeMs &&
            recordTimeMs < activatedAtMs + SibionicsGs3V3Constants.WEAR_MS
    }
}
