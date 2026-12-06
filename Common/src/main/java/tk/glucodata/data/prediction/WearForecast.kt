package tk.glucodata.data.prediction

import java.nio.ByteBuffer

/** The request identifies the latest backing sample and the lanes actually drawn on Wear. */
data class WearForecastAnchor(
    val sensorId: String,
    val readingSecond: Long,
    val measuredAuto: Int,
    val viewMode: Int,
    val isMmol: Boolean,
    val calibration: Long,
    val displaySettings: Int,
    val shownAuto: Int,
    val shownRaw: Int,
) {
    fun isFresh(nowMs: Long, maxAgeMs: Long): Boolean =
        readingSecond in ((nowMs - maxAgeMs + 999) / 1000)..(nowMs / 1000)

    fun matchesReading(timestamp: Long, autoTenths: Int): Boolean {
        if (timestamp / 1000 != readingSecond || autoTenths <= 0) return false
        // WearSync2's native import passes autoTenths / 100f to JNI, which
        // truncates glucose * 10 to whole mg/dL. Match either backing store.
        val nativeTenths = (autoTenths / 100f * 10f).toInt() * 10
        return measuredAuto == autoTenths || measuredAuto == nativeTenths
    }

    fun matchesLane(timestamp: Long, value: Float, raw: Boolean): Boolean {
        val shown = if (raw) shownRaw else shownAuto
        val projected = tenthsMgdl(value, isMmol)
        // Allow one mg/dL for conversion through the whole-mg/dL native store.
        return timestamp / 1000 == readingSecond &&
            shown > 0 && projected > 0 && kotlin.math.abs(shown - projected) <= 10
    }

    companion object {
        private const val MGDL_PER_MMOL = 18.0182f

        fun tenthsMgdl(value: Float, isMmol: Boolean): Int {
            val mgdl = if (isMmol) value * MGDL_PER_MMOL else value
            return if (mgdl.isFinite() && mgdl > 0f && mgdl < 1000f) Math.round(mgdl * 10) else 0
        }

        fun fromTenthsMgdl(value: Int, isMmol: Boolean): Float =
            if (isMmol) value / 10f / MGDL_PER_MMOL else value / 10f
    }
}

internal data class WearForecastLines(
    val auto: List<GlucosePredictionPoint> = emptyList(),
    val raw: List<GlucosePredictionPoint> = emptyList(),
)

/** Versioned separately from existing glucose, calibration and preference messages. */
internal object WearForecast {
    const val PATH = "/forecast"
    const val CAPABILITY = "juggluco_phone_forecast_v1"
    private const val VERSION: Byte = 1
    private const val REQUEST_FIXED_BYTES = 29
    private const val MAX_SENSOR_BYTES = 255
    private const val MAX_POINTS = 73 // Baseline plus 6 hours at five-minute intervals.
    private const val MAX_OFFSET_SECONDS = 6 * 60 * 60
    private const val MAX_VALUE = 9_999

    fun encodeRequest(anchor: WearForecastAnchor): ByteArray {
        val sensor = anchor.sensorId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(REQUEST_FIXED_BYTES + sensor.size)
            .put(VERSION)
            .put(sensor.size.toByte())
            .put(sensor)
            .putLong(anchor.readingSecond)
            .putShort(anchor.measuredAuto.toShort())
            .put((anchor.viewMode or (if (anchor.isMmol) 4 else 0)).toByte())
            .putLong(anchor.calibration)
            .putInt(anchor.displaySettings)
            .putShort(anchor.shownAuto.toShort())
            .putShort(anchor.shownRaw.toShort())
            .array()
    }

    fun decodeRequest(data: ByteArray): WearForecastAnchor? {
        if (data.size !in (REQUEST_FIXED_BYTES + 1)..(REQUEST_FIXED_BYTES + MAX_SENSOR_BYTES)) return null
        val buffer = ByteBuffer.wrap(data)
        if (buffer.get() != VERSION) return null
        val sensorLength = buffer.get().toInt() and 0xff
        if (sensorLength != data.size - REQUEST_FIXED_BYTES) return null
        val sensor = ByteArray(sensorLength).also { buffer.get(it) }.toString(Charsets.UTF_8)
        val second = buffer.long
        val measuredAuto = buffer.short.toInt()
        val mode = buffer.get().toInt()
        val calibration = buffer.long
        val displaySettings = buffer.int
        val shownAuto = buffer.short.toInt()
        val shownRaw = buffer.short.toInt()
        if (sensor.isBlank() || second !in 1..Long.MAX_VALUE / 1000 - MAX_OFFSET_SECONDS || mode !in 0..7 ||
            measuredAuto !in 1..MAX_VALUE || shownAuto !in 0..MAX_VALUE || shownRaw !in 0..MAX_VALUE
        ) return null
        return WearForecastAnchor(sensor, second, measuredAuto, mode and 3, mode and 4 != 0,
            calibration, displaySettings, shownAuto, shownRaw)
    }

    // RPC already ties the reply to its request. Repeat neither the sensor nor the timestamp.
    // The chart only uses time and value, so each point takes four bytes.
    fun encodeReply(anchor: WearForecastAnchor, lines: WearForecastLines): ByteArray {
        val buffer = ByteBuffer.allocate(3 + 2 * MAX_POINTS * 4).put(VERSION)
        writeLane(buffer, anchor, lines.auto, raw = false)
        writeLane(buffer, anchor, lines.raw, raw = true)
        return buffer.array().copyOf(buffer.position())
    }

    private fun writeLane(
        buffer: ByteBuffer, anchor: WearForecastAnchor, points: List<GlucosePredictionPoint>, raw: Boolean,
    ) {
        val first = points.firstOrNull()
        if (points.size !in 2..MAX_POINTS || first == null || !anchor.matchesLane(first.timestamp, first.value, raw)) {
            buffer.put(0)
            return
        }
        val offsets = points.map { (it.timestamp - first.timestamp) / 1000 }
        val values = points.map { WearForecastAnchor.tenthsMgdl(it.value, anchor.isMmol) }
        if (offsets.last() !in 1..MAX_OFFSET_SECONDS.toLong() ||
            offsets.zipWithNext().any { (a, b) -> a >= b } || values.any { it !in 1..MAX_VALUE }
        ) {
            buffer.put(0)
            return
        }
        buffer.put(points.size.toByte())
        offsets.zip(values).forEach { (offset, value) ->
            buffer.putShort(offset.toShort()).putShort(value.toShort())
        }
    }

    fun decodeReply(data: ByteArray, anchor: WearForecastAnchor): WearForecastLines? {
        if (data.size !in 3..(3 + 2 * MAX_POINTS * 4)) return null
        val buffer = ByteBuffer.wrap(data)
        if (buffer.get() != VERSION) return null
        val auto = readLane(buffer, anchor, raw = false) ?: return null
        val raw = readLane(buffer, anchor, raw = true) ?: return null
        return WearForecastLines(auto, raw).takeIf { !buffer.hasRemaining() }
    }

    private fun readLane(
        buffer: ByteBuffer, anchor: WearForecastAnchor, raw: Boolean,
    ): List<GlucosePredictionPoint>? {
        if (!buffer.hasRemaining()) return null
        val count = buffer.get().toInt()
        if (count == 0) return emptyList()
        if (count !in 2..MAX_POINTS || buffer.remaining() < count * 4) return null
        var lastOffset = -1
        return List(count) { index ->
            val offset = buffer.short.toInt()
            val value = buffer.short.toInt()
            if (offset !in (lastOffset + 1)..MAX_OFFSET_SECONDS || value !in 1..MAX_VALUE) return null
            val timestamp = (anchor.readingSecond + offset) * 1000
            val displayValue = WearForecastAnchor.fromTenthsMgdl(value, anchor.isMmol)
            if (index == 0 && (offset != 0 || !anchor.matchesLane(timestamp, displayValue, raw))) return null
            lastOffset = offset
            GlucosePredictionPoint(timestamp, displayValue, confidence = Float.NaN)
        }
    }
}
