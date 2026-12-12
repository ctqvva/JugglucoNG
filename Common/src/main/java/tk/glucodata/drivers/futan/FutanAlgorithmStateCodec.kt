package tk.glucodata.drivers.futan

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs

/**
 * Binary Base64 codec for the full V2.1.16 [FutanAlgorithm.Snapshot].
 *
 * Uses magic `CSA2` (`0x43534132`), deliberately incompatible with the legacy experimental
 * `CSA1` (`v1`) snapshot format so older snapshots decode as `null` and trigger full
 * chronological reconstruction instead of partial restoration.
 */
object FutanAlgorithmStateCodec {

    data class SavedState(
        val lastOrder: Int,
        val snapshot: FutanAlgorithm.Snapshot,
    )

    private const val MAGIC_V2 = 0x43534132
    private const val GRID = 151
    private const val WINDOW = 12
    private const val GBUF = 5
    private const val MABUF = 10
    private const val MBBUF = 3
    private const val MHBUF1 = 14
    private const val MHBUF2 = 288
    private const val MJ_PRED = 6

    private const val SIZE =
        4 + // magic
            4 + // lastOrder
            GRID * 8 + // state
            WINDOW * 4 + // window
            4 * 4 + // kalmanX, kalmanP, kalmanQ, kalmanR
            1 + // gEnabled
            GBUF * 4 + // gBuf
            12 * 4 + // gV2..gV13
            6 * MABUF * 4 + // maBuf1..6
            4 + // maLastRawTemp
            MBBUF * 4 + // mbBuf
            4 + // mbFlagIndex
            MHBUF1 * 4 + // mhBuf1
            4 + // mhVar2
            MHBUF2 * 4 + // mhBuf2
            2 * 4 + // mhVar3, mhVar4
            12 * 4 + // mjPredH..mjPsi
            MJ_PRED * 4 + // mjLastPred
            2 * 4 // lastAbnormalFlag, lastSensorInvalidFlag

    fun encode(state: SavedState): String {
        val s = state.snapshot
        require(s.state.size == GRID) { "invalid state grid size ${s.state.size}" }
        require(s.window.size == WINDOW) { "invalid window size ${s.window.size}" }
        require(s.gBuf.size == GBUF) { "invalid gBuf size ${s.gBuf.size}" }
        require(s.maBuf1.size == MABUF && s.maBuf2.size == MABUF && s.maBuf3.size == MABUF &&
            s.maBuf4.size == MABUF && s.maBuf5.size == MABUF && s.maBuf6.size == MABUF) { "invalid maBuf size" }
        require(s.mbBuf.size == MBBUF) { "invalid mbBuf size ${s.mbBuf.size}" }
        require(s.mhBuf1.size == MHBUF1) { "invalid mhBuf1 size ${s.mhBuf1.size}" }
        require(s.mhBuf2.size == MHBUF2) { "invalid mhBuf2 size ${s.mhBuf2.size}" }
        require(s.mjLastPred.size == MJ_PRED) { "invalid mjLastPred size ${s.mjLastPred.size}" }

        val buffer = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(MAGIC_V2)
        buffer.putInt(state.lastOrder)
        for (value in s.state) buffer.putDouble(value)
        for (value in s.window) buffer.putFloat(value)
        buffer.putFloat(s.kalmanX)
        buffer.putFloat(s.kalmanP)
        buffer.putFloat(s.kalmanQ)
        buffer.putFloat(s.kalmanR)
        buffer.put(if (s.gEnabled) 1 else 0)
        for (value in s.gBuf) buffer.putFloat(value)
        buffer.putFloat(s.gV2)
        buffer.putInt(s.gV3)
        buffer.putFloat(s.gV4)
        buffer.putInt(s.gV5)
        buffer.putInt(s.gV6)
        buffer.putInt(s.gV7)
        buffer.putInt(s.gV8)
        buffer.putInt(s.gV9)
        buffer.putFloat(s.gV10)
        buffer.putFloat(s.gV11)
        buffer.putFloat(s.gV12)
        buffer.putFloat(s.gV13)

        for (value in s.maBuf1) buffer.putFloat(value)
        for (value in s.maBuf2) buffer.putFloat(value)
        for (value in s.maBuf3) buffer.putInt(value)
        for (value in s.maBuf4) buffer.putInt(value)
        for (value in s.maBuf5) buffer.putFloat(value)
        for (value in s.maBuf6) buffer.putFloat(value)
        buffer.putFloat(s.maLastRawTemp)

        for (value in s.mbBuf) buffer.putFloat(value)
        buffer.putInt(s.mbFlagIndex)

        for (value in s.mhBuf1) buffer.putFloat(value)
        buffer.putFloat(s.mhVar2)
        for (value in s.mhBuf2) buffer.putFloat(value)
        buffer.putFloat(s.mhVar3)
        buffer.putFloat(s.mhVar4)

        buffer.putInt(s.mjPredH)
        buffer.putFloat(s.mjMu)
        buffer.putInt(s.mjLastAlarm)
        buffer.putInt(s.mjAlarmTh)
        buffer.putInt(s.mjShutoffAlarm)
        buffer.putInt(s.mjStep)
        buffer.putInt(s.mjStartup)
        buffer.putInt(s.mjAfterNan)
        buffer.putInt(s.mjAlarmFlag)
        buffer.putFloat(s.mjP)
        buffer.putFloat(s.mjAhat)
        buffer.putFloat(s.mjPsi)
        for (value in s.mjLastPred) buffer.putInt(java.lang.Float.floatToRawIntBits(value))

        buffer.putInt(s.lastAbnormalFlag)
        buffer.putInt(s.lastSensorInvalidFlag)
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decode(text: String): SavedState? {
        if (text.isEmpty()) return null
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != SIZE) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buffer.int != MAGIC_V2) return null
        val lastOrder = buffer.int
        if (lastOrder < -1 || lastOrder > FutanProtocol.MAX_ORDER) return null

        val grid = DoubleArray(GRID) { readDouble(buffer) ?: return null }
        val window = FloatArray(WINDOW) { readFloat(buffer) ?: return null }
        val kalmanX = readFloat(buffer) ?: return null
        val kalmanP = readFloat(buffer) ?: return null
        val kalmanQ = readFloat(buffer)?.takeIf { it > 0f } ?: return null
        val kalmanR = readFloat(buffer)?.takeIf { it > 0f } ?: return null
        val enabled = buffer.get()
        if (enabled != 0.toByte() && enabled != 1.toByte()) return null
        val gBuf = FloatArray(GBUF) { readFloat(buffer) ?: return null }
        val gV2 = readFloat(buffer) ?: return null
        val gV3 = readCount(buffer) ?: return null
        val gV4 = readFloat(buffer) ?: return null
        val gV5 = readCount(buffer) ?: return null
        val gV6 = readCount(buffer) ?: return null
        val gV7 = readCount(buffer) ?: return null
        val gV8 = readCount(buffer) ?: return null
        val gV9 = readCount(buffer) ?: return null
        val gV10 = readFloat(buffer) ?: return null
        val gV11 = readFloat(buffer) ?: return null
        val gV12 = readFloat(buffer) ?: return null
        val gV13 = readFloat(buffer) ?: return null

        val maBuf1 = FloatArray(MABUF) { readFloat(buffer) ?: return null }
        val maBuf2 = FloatArray(MABUF) { readFloat(buffer) ?: return null }
        val maBuf3 = IntArray(MABUF) { readFlag(buffer) ?: return null }
        val maBuf4 = IntArray(MABUF) { readFlag(buffer) ?: return null }
        val maBuf5 = FloatArray(MABUF) { readWideFloat(buffer) ?: return null }
        val maBuf6 = FloatArray(MABUF) { readWideFloat(buffer) ?: return null }
        val maLastRawTemp = readWideFloat(buffer) ?: return null

        val mbBuf = FloatArray(MBBUF) { readFloat(buffer) ?: return null }
        val mbFlagIndex = readIntInRange(buffer, 0, 10_000) ?: return null

        val mhBuf1 = FloatArray(MHBUF1) { readFloat(buffer) ?: return null }
        val mhVar2 = readFloat(buffer)?.takeIf { it in 0.1f..10f } ?: return null
        val mhBuf2 = FloatArray(MHBUF2) { readFloat(buffer) ?: return null }
        val mhVar3 = readFloat(buffer) ?: return null
        val mhVar4 = readFloat(buffer) ?: return null

        val mjPredH = readIntInRange(buffer, 1, MJ_PRED) ?: return null
        val mjMu = readFloat(buffer)?.takeIf { it in 0f..1f } ?: return null
        val mjLastAlarm = readIntInRange(buffer, 0, 10_000) ?: return null
        val mjAlarmTh = readIntInRange(buffer, 0, 1_000) ?: return null
        val mjShutoffAlarm = readIntInRange(buffer, 0, 1_000) ?: return null
        val mjStep = readIntInRange(buffer, 0, 10_000) ?: return null
        val mjStartup = readFlag(buffer) ?: return null
        val mjAfterNan = readFlag(buffer) ?: return null
        val mjAlarmFlag = readFlag(buffer) ?: return null
        val mjP = readFiniteFloat(buffer) ?: return null
        val mjAhat = readFiniteFloat(buffer) ?: return null
        val mjPsi = readFiniteFloat(buffer) ?: return null
        val mjLastPred = FloatArray(MJ_PRED) {
            val v = java.lang.Float.intBitsToFloat(buffer.int)
            if (!v.isNaN() && (!v.isFinite() || abs(v) > 100_000f)) return null
            v
        }

        val lastAbnormalFlag = readFlag(buffer) ?: return null
        val lastSensorInvalidFlag = readFlag(buffer) ?: return null

        if (buffer.hasRemaining()) return null

        return SavedState(
            lastOrder = lastOrder,
            snapshot = FutanAlgorithm.Snapshot(
                state = grid,
                window = window,
                kalmanX = kalmanX,
                kalmanP = kalmanP,
                kalmanQ = kalmanQ,
                kalmanR = kalmanR,
                gEnabled = enabled == 1.toByte(),
                gBuf = gBuf,
                gV2 = gV2,
                gV3 = gV3,
                gV4 = gV4,
                gV5 = gV5,
                gV6 = gV6,
                gV7 = gV7,
                gV8 = gV8,
                gV9 = gV9,
                gV10 = gV10,
                gV11 = gV11,
                gV12 = gV12,
                gV13 = gV13,
                maBuf1 = maBuf1,
                maBuf2 = maBuf2,
                maBuf3 = maBuf3,
                maBuf4 = maBuf4,
                maBuf5 = maBuf5,
                maBuf6 = maBuf6,
                maLastRawTemp = maLastRawTemp,
                mbBuf = mbBuf,
                mbFlagIndex = mbFlagIndex,
                mhBuf1 = mhBuf1,
                mhVar2 = mhVar2,
                mhBuf2 = mhBuf2,
                mhVar3 = mhVar3,
                mhVar4 = mhVar4,
                mjPredH = mjPredH,
                mjMu = mjMu,
                mjLastAlarm = mjLastAlarm,
                mjAlarmTh = mjAlarmTh,
                mjShutoffAlarm = mjShutoffAlarm,
                mjStep = mjStep,
                mjStartup = mjStartup,
                mjAfterNan = mjAfterNan,
                mjAlarmFlag = mjAlarmFlag,
                mjP = mjP,
                mjAhat = mjAhat,
                mjPsi = mjPsi,
                mjLastPred = mjLastPred,
                lastAbnormalFlag = lastAbnormalFlag,
                lastSensorInvalidFlag = lastSensorInvalidFlag,
            ),
        )
    }

    private fun readDouble(buffer: ByteBuffer): Double? {
        val value = buffer.double
        return value.takeIf { it.isFinite() && abs(it) <= 1000.0 }
    }

    private fun readFloat(buffer: ByteBuffer): Float? {
        val value = buffer.float
        return value.takeIf { it.isFinite() && abs(it) <= 10_000f }
    }

    private fun readWideFloat(buffer: ByteBuffer): Float? {
        val value = buffer.float
        return value.takeIf { it.isFinite() && abs(it) <= 1_000_000f }
    }

    private fun readFiniteFloat(buffer: ByteBuffer): Float? {
        val value = buffer.float
        return value.takeIf { it.isFinite() }
    }

    private fun readCount(buffer: ByteBuffer): Int? {
        val value = buffer.int
        return value.takeIf { it in -1..5000 }
    }

    private fun readFlag(buffer: ByteBuffer): Int? {
        val value = buffer.int
        return value.takeIf { it == 0 || it == 1 }
    }

    private fun readIntInRange(buffer: ByteBuffer, min: Int, max: Int): Int? {
        val value = buffer.int
        return value.takeIf { it in min..max }
    }
}
