// ZikiProtocol.kt — frame builders and parsers for the Ziki/BioeCare CGM protocol.
//
// Frames are little-endian for the flash query fields but big-endian for ADC
// samples, counters and calibration values. That mix is in the vendor SDK
// (CGMCommandTask) and is easy to get wrong, so every field is parsed here and
// covered by ZikiProtocolTests.

package tk.glucodata.drivers.ziki

object ZikiProtocol {

    data class Realtime(
        val adc: Int,
        val batteryRaw: Int,
        val temperatureRaw: Int,
        val index: Int,
    ) {
        val batteryMillivolts: Int
            get() = (batteryRaw / 4096f * 3600f).toInt()

        val temperatureCelsius: Float
            get() = temperatureRaw / 100f
    }

    data class FlashInfo(
        val queryPosition: Int,
        val totalPoints: Int,
    )

    data class FlashChunk(
        val position: Int,
        val samples: IntArray,
    )

    data class LocalInfo(
        val hasData: Boolean,
        val dataCount: Int,
        val packageCount: Int,
    )

    data class LocalChunk(
        val packageIndex: Int,
        val samples: IntArray,
    )

    data class Calibration(
        val k: Float,
        val b: Float,
    )

    fun inqFlashData(): ByteArray = byteArrayOf(
        ZikiConstants.HEADER_0.toByte(),
        ZikiConstants.HEADER_1.toByte(),
        ZikiConstants.CMD_INQ_FLASH_DATA.toByte(),
        0,
        0,
        0,
    )

    /** GET_DATA: the vendor command table calls this "get realtime data". */
    fun getRealtime(): ByteArray = byteArrayOf(
        ZikiConstants.HEADER_0.toByte(),
        ZikiConstants.HEADER_1.toByte(),
        ZikiConstants.CMD_GET_DATA.toByte(),
        0,
        0,
    )

    fun getFlashData(position: Int, count: Int, payloadLengthByte: Int = 0): ByteArray {
        val start = position.coerceAtLeast(0)
        val length = count.coerceIn(1, ZikiConstants.FLASH_CHUNK_SIZE)
        return byteArrayOf(
            ZikiConstants.HEADER_0.toByte(),
            ZikiConstants.HEADER_1.toByte(),
            ZikiConstants.CMD_GET_FLASH_DATA.toByte(),
            (payloadLengthByte and 0xFF).toByte(),
            (start and 0xFF).toByte(),
            ((start ushr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
            ((length ushr 8) and 0xFF).toByte(),
        )
    }

    fun hasHeader(data: ByteArray): Boolean =
        data.size >= 2 &&
            u8(data[0]) == ZikiConstants.HEADER_0 &&
            u8(data[1]) == ZikiConstants.HEADER_1

    /** Complete frame length for a buffered notification starting at [offset], or null. */
    fun expectedFrameLength(data: ByteArray, offset: Int = 0): Int? {
        if (data.size - offset < 3) return null
        if (u8(data[offset]) != ZikiConstants.HEADER_0 ||
            u8(data[offset + 1]) != ZikiConstants.HEADER_1
        ) {
            return null
        }
        return when (u8(data[offset + 2])) {
            ZikiConstants.CMD_GET_DATA -> ZikiConstants.REALTIME_FRAME_LENGTH
            ZikiConstants.CMD_INQ_LOCAL_DATA -> 9
            ZikiConstants.CMD_GET_LOCAL_DATA -> {
                val remaining = data.size - offset
                if (remaining < 7) return null
                7 + 2 * be16(data[offset + 5], data[offset + 6])
            }
            ZikiConstants.CMD_INQ_FLASH_DATA -> 8
            ZikiConstants.CMD_GET_FLASH_DATA -> {
                val remaining = data.size - offset
                if (remaining < 8) return null
                8 + 2 * le16(data[offset + 6], data[offset + 7])
            }
            ZikiConstants.CMD_GET_CGM_PARA -> 9
            else -> null
        }
    }

    fun parseRealtime(data: ByteArray): Realtime? {
        if (data.size < ZikiConstants.REALTIME_FRAME_LENGTH || !hasHeader(data)) return null
        if (u8(data[2]) != ZikiConstants.CMD_GET_DATA) return null
        return Realtime(
            adc = be16(data[4], data[5]),
            batteryRaw = be16(data[8], data[9]),
            temperatureRaw = be16(data[10], data[11]),
            index = be16(data[12], data[13]),
        )
    }

    /** 0x03: data[4] has-data flag, data[5..6] count, data[7..8] package count. */
    fun parseLocalInfo(data: ByteArray): LocalInfo? {
        if (data.size < 9 || !hasHeader(data)) return null
        if (u8(data[2]) != ZikiConstants.CMD_INQ_LOCAL_DATA) return null
        return LocalInfo(
            hasData = u8(data[4]) == 1,
            dataCount = be16(data[5], data[6]),
            packageCount = be16(data[7], data[8]),
        )
    }

    /** 0x04: data[3..4] package index, data[5..6] valid count, data[7..] ADC pairs. */
    fun parseLocalChunk(data: ByteArray): LocalChunk? {
        if (data.size < 7 || !hasHeader(data)) return null
        if (u8(data[2]) != ZikiConstants.CMD_GET_LOCAL_DATA) return null
        val packageIndex = be16(data[3], data[4])
        val valid = be16(data[5], data[6])
        if (valid <= 0 || data.size < 7 + 2 * valid) return null
        val samples = IntArray(valid) { i ->
            be16(data[7 + 2 * i], data[8 + 2 * i])
        }
        return LocalChunk(packageIndex, samples)
    }

    /** 0x09: data[4..5] query position, data[6..7] total points, both little-endian (vendor SDK). */
    fun parseFlashInfo(data: ByteArray): FlashInfo? {
        if (data.size < 8 || !hasHeader(data)) return null
        if (u8(data[2]) != ZikiConstants.CMD_INQ_FLASH_DATA) return null
        return FlashInfo(
            queryPosition = le16(data[4], data[5]),
            totalPoints = le16(data[6], data[7]),
        )
    }

    /** 0x0A: data[4..5] position, data[6..7] count, both little-endian; ADC words big-endian. */
    fun parseFlashChunk(data: ByteArray): FlashChunk? {
        if (data.size < 8 || !hasHeader(data)) return null
        if (u8(data[2]) != ZikiConstants.CMD_GET_FLASH_DATA) return null
        val position = le16(data[4], data[5])
        val count = le16(data[6], data[7])
        if (count <= 0 || data.size < 8 + 2 * count) return null
        val samples = IntArray(count) { i ->
            be16(data[8 + 2 * i], data[9 + 2 * i])
        }
        return FlashChunk(position, samples)
    }

    /**
     * 0x0C: 16-bit K at data[3..4] and 16-bit B at data[5..6], both big-endian.
     * The vendor SDK divides by 65536 after shifting into the high half, which is
     * arithmetically the same as reading the big-endian uint16. B is negated.
     * The value is only trusted when it lands in the same order of magnitude as
     * the shipped defaults; the vendor parser itself is not exercised anywhere.
     */
    fun parseCalibration(data: ByteArray): Calibration? {
        if (data.size < 7 || !hasHeader(data)) return null
        if (u8(data[2]) != ZikiConstants.CMD_GET_CGM_PARA) return null
        val k = be16(data[3], data[4]).toFloat()
        val b = -be16(data[5], data[6]).toFloat()
        if (!k.isFinite() || !b.isFinite()) return null
        if (k <= 0.1f || k > 100f || kotlin.math.abs(b) > 100f) return null
        return Calibration(k, b)
    }

    /** Index of the oldest sample of a flash dump whose newest sample is [newestIndex]. */
    fun indexForPosition(position: Int, totalPoints: Int): Int = position

    fun timestampForIndex(index: Int, totalPoints: Int, newestAtMs: Long): Long =
        newestAtMs - (totalPoints - 1 - index).toLong() * ZikiConstants.READING_INTERVAL_MINUTES * 60_000L

    private fun u8(value: Byte): Int = value.toInt() and 0xFF

    private fun be16(high: Byte, low: Byte): Int = (u8(high) shl 8) or u8(low)

    private fun le16(low: Byte, high: Byte): Int = u8(low) or (u8(high) shl 8)
}
