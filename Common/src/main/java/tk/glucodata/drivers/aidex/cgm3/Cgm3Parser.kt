// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3Parser.kt — Frame parsing for CGM3 status / broadcast / device-spec /
// notification payloads.
//
// Recovered from ARM64 disassembly of `Cgm3StatusParser::getStatus`,
// `Cgm3BroadcastParser::getBroadcast`, `Cgm3DeviceSpecParser::getDeviceSpec`
// and `Cgm3Parser::getCgm3NotificationEntity` (v1.16.1 libblecomm-lib.so),
// cross-checked against the decompiled entity field lists
// (`Cgm3StatusEntity`, `Cgm3BroadcastEntity`, …).
//
// Byte order: the native cursor is `InputByteStream`
// (`readUnsignedByte/readUnsignedShort/readByte`), which follows the Java
// `DataInputStream` convention, i.e. multi-byte fields are BIG-endian.
// This is marked TBD against one live sample (see `ByteOrder` note below).
// Full analysis: docs/aidex-g9-cgm3-protocol.md (5.3.3).

package tk.glucodata.drivers.aidex.cgm3

object Cgm3Parser {

    /**
     * Byte-order for multi-byte fields. Static RE indicates big-endian
     * (`InputByteStream`), with little-endian kept ready as a runtime fallback
     * until confirmed against a live G9 capture.
     */
    enum class ByteOrder { BIG_ENDIAN, LITTLE_ENDIAN }

    /** Parsed CGM3 status entity (≥6 B: u16, u16[2b flags + 14b value], u8, u8). */
    data class Status(
        val word0: Int,
        val flags2: Int,
        val value14: Int,
        val byte4: Int,
        val byte5: Int,
    )

    /**
     * One broadcast history entry: float channel (/10), 10-bit glucose +
     * 2-bit flags, trailing byte, validity (u16 != 0xFFFF).
     */
    data class BroadcastEntry(
        val channel: Float,
        val glucoseMgDl: Int,
        val flags: Int,
        val extra: Int,
        val isValid: Boolean,
    )

    /** Parsed CGM3 broadcast entity: 6-B status header + up to 2 entries. */
    data class Broadcast(
        val status: Status,
        val entries: List<BroadcastEntry>,
    )

    /** Parsed 23-B device-spec entity (structural field order). */
    data class DeviceSpec(
        val byte0: Int,
        val word1: Int,
        val word2: Int,
        val word3: Int,
        val byte6: Int,
        val byte7: Int,
        val word8: Int,
        val byte10: Int,
        val byte11: Int,
        val flag12: Int,
    )

    /** Parsed notification-config entity (structural field offsets). */
    data class Notification(
        val wordAt2: Int,
        val byteAt4: Int,
        val wordAt6: Int,
        val byteAt8: Int,
        val byteAt9: Int,
        val byteAt1: Int,
    )

    private class Cursor(
        private val data: ByteArray,
        private val byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
    ) {
        var pos: Int = 0
        val remaining: Int get() = data.size - pos
        fun u8(): Int {
            if (pos + 1 > data.size) throw IndexOutOfBoundsException("u8@$pos/${data.size}")
            return data[pos++].toInt() and 0xFF
        }
        fun s8(): Int {
            if (pos + 1 > data.size) throw IndexOutOfBoundsException("s8@$pos/${data.size}")
            return data[pos++].toInt()
        }
        fun isEnd(): Boolean = pos >= data.size
        fun u16(): Int {
            if (pos + 2 > data.size) throw IndexOutOfBoundsException("u16@$pos/${data.size}")
            val b0 = data[pos].toInt() and 0xFF
            val b1 = data[pos + 1].toInt() and 0xFF
            pos += 2
            return when (byteOrder) {
                ByteOrder.BIG_ENDIAN -> (b0 shl 8) or b1
                ByteOrder.LITTLE_ENDIAN -> b0 or (b1 shl 8)
            }
        }
    }

    /**
     * Parse a status payload (≥6 B). Layout: u16, u16, u8, u8; the second
     * u16 splits into 2 flag bits (`>> 14`) and a 14-bit value (`& 0x3FFF`).
     */
    fun parseStatus(
        data: ByteArray,
        byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
    ): Status? = runCatching {
        val c = Cursor(data, byteOrder)
        if (c.remaining < 6) return null
        val w0 = c.u16()
        val w1 = c.u16()
        Status(
            word0 = w0,
            flags2 = (w1 shr 14) and 0x03,
            value14 = w1 and 0x3FFF,
            byte4 = c.u8(),
            byte5 = c.u8(),
        )
    }.getOrNull()

    /**
     * Parse a broadcast payload: 1 skipped byte, then the 6-B status header,
     * then up to 2 entries. Entry 0 is full (s8 -> float /10, u16 ->
     * glucose&0x3FF + flags, u8); entry 1+ carries no trend byte
     * (channel 0.0, u16, u8) -- mirrored exactly from
     * `Cgm3BroadcastParser::getBroadcast` (the trend float is only decoded
     * when the entry index is 0). The loop also stops when word0-index < 1.
     */
    fun parseBroadcast(
        data: ByteArray,
        byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
    ): Broadcast? = runCatching {
        val c = Cursor(data, byteOrder)
        if (c.remaining < 7) return null
        c.u8() // leading byte skipped by the vendor parser
        val status = parseStatus(data.copyOfRange(c.pos, data.size), byteOrder) ?: return null
        c.pos += 6
        val word0 = status.word0
        val entries = ArrayList<BroadcastEntry>(2)
        var index = 0
        while (!c.isEnd() && word0 - index >= 1 && (index and 0xFF) <= 1) {
            val channel = if (index == 0) {
                if (c.remaining < 4) break
                c.s8() / 10.0f
            } else {
                if (c.remaining < 3) break
                0.0f
            }
            val raw = c.u16()
            val extra = c.u8()
            entries.add(
                BroadcastEntry(
                    channel = channel,
                    glucoseMgDl = raw and Cgm3Opcodes.GLUCOSE_MASK_10BIT,
                    flags = (raw shr 10) and 0x03,
                    extra = extra,
                    isValid = raw != Cgm3Opcodes.SENTINEL_BROADCAST,
                ),
            )
            index++
        }
        Broadcast(status, entries)
    }.getOrNull()

    /**
     * Parse the 14-B device-spec payload:
     * `[u8, u16, u16, u16, u8, u8, u16, u8, u8, u8&1]`
     * (1+2+2+2+1+1+2+1+1+1 bytes, entity offsets +8..+0x16).
     */
    fun parseDeviceSpec(
        data: ByteArray,
        byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
    ): DeviceSpec? = runCatching {
        val c = Cursor(data, byteOrder)
        if (c.remaining < 14) return null
        DeviceSpec(
            byte0 = c.u8(),
            word1 = c.u16(),
            word2 = c.u16(),
            word3 = c.u16(),
            byte6 = c.u8(),
            byte7 = c.u8(),
            word8 = c.u16(),
            byte10 = c.u8(),
            byte11 = c.u8(),
            flag12 = c.u8() and 0x01,
        )
    }.getOrNull()

    /** Parsed start-time payload (`0x01` response: `[year u16, mon, day, h, m, s, tzQ, dstQ]`). */
    data class StartTime(
        val year: Int,
        val month: Int,
        val day: Int,
        val hour: Int,
        val minute: Int,
        val second: Int,
        val tzQuarters: Int,
        val dstQuarters: Int,
        val byteOrder: ByteOrder,
    ) {
        val isAllZeros: Boolean =
            year == 0 && month == 0 && day == 0 && hour == 0 && minute == 0 && second == 0

        fun toEpochMillis(): Long? {
            if (isAllZeros || year !in 2020..2099 || month !in 1..12 || day !in 1..31) return null
            if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
            val offsetMinutes = (tzQuarters + dstQuarters) * 15
            val tz = java.util.SimpleTimeZone(offsetMinutes * 60_000, "CGM3")
            val cal = java.util.Calendar.getInstance(tz)
            cal.clear()
            cal.set(year, month - 1, day, hour, minute, second)
            return cal.timeInMillis
        }
    }

    /**
     * Parse a `GET_START_TIME (0x01)` payload (9 bytes, after opcode/status stripped).
     * Auto-detects LE vs BE year to handle either wire convention safely.
     */
    fun parseStartTime(payload: ByteArray): StartTime? {
        if (payload.size < 9) return null
        val yLe = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        val yBe = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val month = payload[2].toInt() and 0xFF
        val day = payload[3].toInt() and 0xFF
        val hour = payload[4].toInt() and 0xFF
        val minute = payload[5].toInt() and 0xFF
        val second = payload[6].toInt() and 0xFF
        val tzQ = payload[7].toInt()
        val dstQ = payload[8].toInt()
        if (yLe == 0 && month == 0 && day == 0 && hour == 0 && minute == 0 && second == 0) {
            return StartTime(0, 0, 0, 0, 0, 0, tzQ, dstQ, ByteOrder.LITTLE_ENDIAN)
        }
        val (year, order) = when {
            yLe in 2020..2099 -> yLe to ByteOrder.LITTLE_ENDIAN
            yBe in 2020..2099 -> yBe to ByteOrder.BIG_ENDIAN
            else -> return null
        }
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        return StartTime(year, month, day, hour, minute, second, tzQ, dstQ, order)
    }

    /** Parsed history range (`0x08` response). */
    data class HistoryRange(
        val startOffsetMinutes: Int,
        val endOffsetMinutes: Int,
        val byteOrder: ByteOrder,
    )

    /** Parse `GET_HISTORY_RANGE (0x08)` payload (≥4 bytes: two u16 minute offsets). */
    fun parseHistoryRange(payload: ByteArray): HistoryRange? {
        if (payload.size < 4) return null
        val maxReasonableOffset = 30 * 24 * 60 // 30 days
        val startLe = u16LE(payload, 0)
        val endLe = u16LE(payload, 2)
        if (endLe in startLe..maxReasonableOffset && endLe > 0) {
            return HistoryRange(startLe, endLe, ByteOrder.LITTLE_ENDIAN)
        }
        val startBe = u16BE(payload, 0)
        val endBe = u16BE(payload, 2)
        if (endBe in startBe..maxReasonableOffset && endBe > 0) {
            return HistoryRange(startBe, endBe, ByteOrder.BIG_ENDIAN)
        }
        return null
    }

    /** One decoded history entry from `0x09` (2-byte X-family-compatible row hypothesis). */
    data class HistoryEntry(
        val timeOffsetMinutes: Int,
        val glucoseMgDl: Int,
        val isValid: Boolean,
    )

    /**
     * Best-effort 2-byte history row parser for `GET_HISTORIES (0x09)` payload
     * (after opcode/status and CRC stripped). Reuses the AiDEX X row shape
     * (`startOffset u16 + N * 2-byte rows`) pending live capture confirmation.
     */
    fun parseHistoryEntries(
        payload: ByteArray,
        byteOrder: ByteOrder = ByteOrder.LITTLE_ENDIAN,
    ): List<HistoryEntry> {
        if (payload.size < 4) return emptyList()
        val startOffset = if (byteOrder == ByteOrder.LITTLE_ENDIAN) u16LE(payload, 0) else u16BE(payload, 0)
        val count = (payload.size - 2) / 2
        if (count <= 0) return emptyList()
        return (0 until count).map { i ->
            val off = 2 + i * 2
            val raw = if (byteOrder == ByteOrder.LITTLE_ENDIAN) u16LE(payload, off) else u16BE(payload, off)
            val glucose = raw and Cgm3Opcodes.GLUCOSE_MASK_10BIT
            val valid = raw != Cgm3Opcodes.SENTINEL_BROADCAST &&
                glucose != 0x03FF &&
                glucose in Cgm3Opcodes.MIN_VALID_GLUCOSE_MGDL..Cgm3Opcodes.MAX_VALID_GLUCOSE_MGDL
            HistoryEntry(
                timeOffsetMinutes = startOffset + i,
                glucoseMgDl = glucose,
                isValid = valid,
            )
        }
    }

    /**
     * Planned storage + cursor update for one decoded history page:
     * - [usable] holds valid rows whose timestamp is within the acceptable clock horizon.
     * - [cursorOffset] is the highest decoded offset before the first unstored future-dated
     *   valid row (null if the very first row was an unstored valid row).
     * - [stoppedAtFuture] is true when any valid row on the page was skipped as future-dated.
     */
    data class HistoryPagePlan(
        val usable: List<Pair<HistoryEntry, Long>>,
        val cursorOffset: Int?,
        val stoppedAtFuture: Boolean,
    )

    /**
     * Partition a decoded history page into storable rows and the safe monotonic cursor.
     * Advances across stored valid rows and decoded invalid/sentinel rows, but stops
     * strictly before the first valid row whose timestamp exceeds `nowMs + 5 min` so
     * clock-skewed valid readings are never permanently skipped.
     */
    fun planHistoryPage(
        entries: List<HistoryEntry>,
        sensorStartMs: Long,
        nowMs: Long,
    ): HistoryPagePlan {
        if (entries.isEmpty() || sensorStartMs <= 0L) {
            return HistoryPagePlan(emptyList(), null, false)
        }
        val horizonMs = nowMs + 5L * 60_000L
        val usable = ArrayList<Pair<HistoryEntry, Long>>(entries.size)
        var cursorOffset: Int? = null
        var stoppedAtFuture = false
        for (entry in entries) {
            if (!entry.isValid) {
                if (!stoppedAtFuture) {
                    cursorOffset = entry.timeOffsetMinutes
                }
                continue
            }
            val ts = sensorStartMs + entry.timeOffsetMinutes.toLong() * 60_000L
            if (ts > horizonMs) {
                stoppedAtFuture = true
                break
            }
            usable.add(entry to ts)
            cursorOffset = entry.timeOffsetMinutes
        }
        return HistoryPagePlan(usable, cursorOffset, stoppedAtFuture)
    }

    /**
     * Decoded live glucose reading from an F003 notification or passive broadcast.
     * [decoder] identifies which layout matched so live diagnostic logs show
     * immediately whether BE broadcast, LE broadcast, or X-style 17-B F003 landed.
     */
    data class LiveGlucoseReading(
        val glucoseMgDl: Float,
        val trend: Float,
        val timeOffsetMinutes: Int,
        val decoder: String,
    )

    /**
     * Try decoding a decrypted F003 frame or passive broadcast payload into a plausible
     * glucose reading (`20..500 mg/dL`). Tries:
     * 1. CGM3 broadcast layout (big-endian)
     * 2. CGM3 broadcast layout (little-endian)
     * 3. 17-byte X-family F003 data frame (`bytes[4..5]` u16LE offset, `bytes[6..7]` u16LE & 0x3FF)
     */
    fun parseLiveFrame(data: ByteArray): LiveGlucoseReading? {
        // 1. CGM3 Broadcast (big-endian)
        parseBroadcast(data, ByteOrder.BIG_ENDIAN)?.let { bc ->
            bc.entries.firstOrNull {
                it.isValid && it.glucoseMgDl in Cgm3Opcodes.MIN_VALID_GLUCOSE_MGDL..Cgm3Opcodes.MAX_VALID_GLUCOSE_MGDL
            }?.let { entry ->
                return LiveGlucoseReading(
                    glucoseMgDl = entry.glucoseMgDl.toFloat(),
                    trend = entry.channel,
                    timeOffsetMinutes = bc.status.word0,
                    decoder = "cgm3-broadcast-be",
                )
            }
        }
        // 2. CGM3 Broadcast (little-endian fallback)
        parseBroadcast(data, ByteOrder.LITTLE_ENDIAN)?.let { bc ->
            bc.entries.firstOrNull {
                it.isValid && it.glucoseMgDl in Cgm3Opcodes.MIN_VALID_GLUCOSE_MGDL..Cgm3Opcodes.MAX_VALID_GLUCOSE_MGDL
            }?.let { entry ->
                return LiveGlucoseReading(
                    glucoseMgDl = entry.glucoseMgDl.toFloat(),
                    trend = entry.channel,
                    timeOffsetMinutes = bc.status.word0,
                    decoder = "cgm3-broadcast-le",
                )
            }
        }
        // 3. 17-byte X-compatible F003 frame fallback
        if (data.size == Cgm3Opcodes.SHORT_FRAME_17) {
            val offsetMin = u16LE(data, 4)
            val packed = u16LE(data, 6)
            val rawGlucose = packed and Cgm3Opcodes.GLUCOSE_MASK_10BIT
            if (packed != Cgm3Opcodes.SENTINEL_BROADCAST &&
                rawGlucose != 0x03FF &&
                rawGlucose in Cgm3Opcodes.MIN_VALID_GLUCOSE_MGDL..Cgm3Opcodes.MAX_VALID_GLUCOSE_MGDL
            ) {
                return LiveGlucoseReading(
                    glucoseMgDl = rawGlucose.toFloat(),
                    trend = Float.NaN,
                    timeOffsetMinutes = offsetMin,
                    decoder = "aidex-x-f003-17b",
                )
            }
        }
        return null
    }

    /**
     * Resolve the timestamp for a live F003 reading using the probe's start time and
     * minute offset when known; rejects timestamps more than 5 minutes in the future.
     * Falls back to [nowMs] only while [sensorStartMs] is still unknown (0).
     */
    fun resolveLiveTimestampMs(
        sensorStartMs: Long,
        timeOffsetMinutes: Int,
        nowMs: Long,
    ): Long? {
        if (sensorStartMs > 0L && timeOffsetMinutes > 0) {
            val ts = sensorStartMs + timeOffsetMinutes.toLong() * 60_000L
            if (ts > nowMs + 5 * 60_000L || ts < sensorStartMs) return null
            return ts
        }
        return if (sensorStartMs <= 0L) nowMs else null
    }

    /** Extract a printable ASCII probe serial from a `GET_SENSOR_SN (0x02)` payload, if present. */
    fun parseSensorSnResponse(payload: ByteArray): String? {
        if (payload.isEmpty()) return null
        val text = buildString {
            for (b in payload) {
                val c = b.toInt() and 0xFF
                if (c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A || c == '-'.code) {
                    append(c.toChar())
                } else if (isNotEmpty()) {
                    break
                }
            }
        }
        return text.takeIf { it.length >= 8 }
    }

    /** Format bytes as compact uppercase hex for key-safe diagnostic logs. */
    fun hexSummary(data: ByteArray, maxBytes: Int = 32): String {
        val count = minOf(data.size, maxBytes)
        val hex = (0 until count).joinToString(" ") { i ->
            "%02X".format(java.util.Locale.ROOT, data[i].toInt() and 0xFF)
        }
        return if (data.size > maxBytes) "$hex …(${data.size}B)" else "$hex (${data.size}B)"
    }

    private fun u16LE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun u16BE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    /**
     * History (`0x09`/`0x0A`) and calibration (`0x0C`) row layouts are NOT
     * recovered statically — the row decoders live behind `LongAttribute`
     * chunking and entity builders that need one live sample to pin down.
     * The vendor reuses `AidexXHistoryEntity`/`AidexXRawHistoryEntity` shapes
     * when saving Cgm3 histories, so `parseHistoryEntries` above uses the X
     * row format as its initial hypothesis.
     */
    object HistoryRows {
        const val TODO_CAPTURE_LIVE_SAMPLE = true
    }
}
