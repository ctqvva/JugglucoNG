package tk.glucodata.drivers.futan

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs

object FutanAlgorithmStateCodec {

    data class SavedState(
        val lastOrder: Int,
        val snapshot: FutanAlgorithm.Snapshot,
    )

    private const val MAGIC = 0x43534131
    private const val GRID = 151
    private const val WINDOW = 12
    private const val GBUF = 5
    private const val SIZE = 4 + 4 + GRID * 8 + WINDOW * 4 + 8 + 1 + GBUF * 4 + 24 + 24

    fun encode(state: SavedState): String {
        val buffer = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(MAGIC)
        buffer.putInt(state.lastOrder)
        val snapshot = state.snapshot
        for (value in snapshot.state) buffer.putDouble(value)
        for (value in snapshot.window) buffer.putFloat(value)
        buffer.putFloat(snapshot.kalmanX)
        buffer.putFloat(snapshot.kalmanP)
        buffer.put(if (snapshot.gEnabled) 1 else 0)
        for (value in snapshot.gBuf) buffer.putFloat(value)
        buffer.putFloat(snapshot.gV2)
        buffer.putInt(snapshot.gV3)
        buffer.putFloat(snapshot.gV4)
        buffer.putInt(snapshot.gV5)
        buffer.putInt(snapshot.gV6)
        buffer.putInt(snapshot.gV7)
        buffer.putInt(snapshot.gV8)
        buffer.putInt(snapshot.gV9)
        buffer.putFloat(snapshot.gV10)
        buffer.putFloat(snapshot.gV11)
        buffer.putFloat(snapshot.gV12)
        buffer.putFloat(snapshot.gV13)
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decode(text: String): SavedState? {
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != SIZE) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buffer.int != MAGIC) return null
        val lastOrder = buffer.int
        if (lastOrder < -1 || lastOrder > FutanProtocol.MAX_ORDER) return null

        val grid = DoubleArray(GRID) { readDouble(buffer) ?: return null }
        val window = FloatArray(WINDOW) { readFloat(buffer) ?: return null }
        val kalmanX = readFloat(buffer) ?: return null
        val kalmanP = readFloat(buffer) ?: return null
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
        if (buffer.hasRemaining()) return null

        return SavedState(
            lastOrder,
            FutanAlgorithm.Snapshot(
                grid, window, kalmanX, kalmanP, enabled == 1.toByte(), gBuf,
                gV2, gV3, gV4, gV5, gV6, gV7, gV8, gV9, gV10, gV11, gV12, gV13,
            ),
        )
    }

    private fun readDouble(buffer: ByteBuffer): Double? {
        val value = buffer.double
        return value.takeIf { it.isFinite() && abs(it) <= 1000.0 }
    }

    private fun readFloat(buffer: ByteBuffer): Float? {
        val value = buffer.float
        return value.takeIf { it.isFinite() && abs(it) <= 1000f }
    }

    private fun readCount(buffer: ByteBuffer): Int? {
        val value = buffer.int
        return value.takeIf { it in -1..5000 }
    }
}
