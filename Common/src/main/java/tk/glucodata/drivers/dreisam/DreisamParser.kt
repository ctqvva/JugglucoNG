package tk.glucodata.drivers.dreisam

import java.util.Calendar
import java.util.Locale
import tk.glucodata.drivers.VirtualGlucoseSensorBridge

data class DreisamReading(
    val timestampMs: Long,
    val raw: Int,
    val mmol: Float,
)

data class DreisamHeartbeat(
    val runtimeMinutes: Int,
    val index: Int,
    val raw: Int,
    val reading: DreisamReading,
)

data class DreisamHistoryPage(
    val totalIndex: Int,
    val startIndex: Int,
    val sampleCount: Int,
    val readings: List<DreisamReading>,
)

object DreisamParser {
    fun heartbeat(frame: ByteArray, coefficients: DreisamCoefficients): DreisamHeartbeat? {
        if (frame.size < 13) return null
        val runtime = DreisamProtocol.u16(frame, 4)
        val index = DreisamProtocol.u16(frame, 6)
        val raw = DreisamProtocol.u16(frame, 10)
        val mmol = if (raw == 0) Float.NaN else DreisamCalibration.glucose(raw, coefficients)
        val timestamp = System.currentTimeMillis()
        return DreisamHeartbeat(
            runtimeMinutes = runtime,
            index = index,
            raw = raw,
            reading = DreisamReading(timestamp, raw, mmol),
        )
    }

    fun deviceTimeSec(frame: ByteArray): Long {
        val millis = parseDeviceTime(frame) ?: return 0L
        return millis / 1000L
    }

    fun runtimeMinutes(frame: ByteArray): Int =
        if (frame.size >= 12) DreisamProtocol.u16(frame, 10) else 0

    fun history(
        frame: ByteArray,
        coefficients: DreisamCoefficients,
        activationMs: Long?,
    ): DreisamHistoryPage? {
        if (frame.size < 15) return null
        val totalIndex = DreisamProtocol.u16(frame, 10)
        val startIndex = DreisamProtocol.u16(frame, 12)
        val count = frame[14].toInt() and 0xff
        if (frame.size < 15 + count * 2) return null
        val resolvedStart = DreisamSessionPolicy.normalizeIndex(startIndex)
        val anchorMs = activationMs ?: run {
            val deviceTimeMs = (parseDeviceTime(frame) ?: 0L)
            deviceTimeMs - (resolvedStart + count - 2L).coerceAtLeast(0L) * DreisamConstants.READING_INTERVAL_MS
        }
        val readings = mutableListOf<DreisamReading>()
        for (index in 0 until count) {
            val raw = DreisamProtocol.u16(frame, 15 + index * 2)
            val mmol = if (raw == 0) Float.NaN else DreisamCalibration.glucose(raw, coefficients)
            readings += DreisamReading(
                timestampMs = anchorMs + (resolvedStart + index - 1L) * DreisamConstants.READING_INTERVAL_MS,
                raw = raw,
                mmol = mmol,
            )
        }
        return DreisamHistoryPage(totalIndex, resolvedStart, count, readings)
    }

    private fun parseDeviceTime(frame: ByteArray): Long? {
        if (frame.size < 10) return null
        val year = (frame[4].toInt() and 0xff) + 2000
        val month = frame[5].toInt() and 0xff
        val day = frame[6].toInt() and 0xff
        if (year < 2000 || month !in 1..12 || day !in 1..31) return null
        val calendar = Calendar.getInstance(Locale.US)
        calendar.clear()
        calendar.set(
            year,
            month - 1,
            day,
            frame[7].toInt() and 0xff,
            frame[8].toInt() and 0xff,
            frame[9].toInt() and 0xff,
        )
        return calendar.timeInMillis
    }

    fun bridgeReading(reading: DreisamReading): VirtualGlucoseSensorBridge.Reading =
        VirtualGlucoseSensorBridge.Reading(
            timestampMs = reading.timestampMs,
            glucoseMgdl = reading.mmol * DreisamConstants.MMOL_TO_MGDL,
        )
}
