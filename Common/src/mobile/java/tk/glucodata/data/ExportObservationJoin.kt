package tk.glucodata.data

import android.content.Context
import tk.glucodata.Log
import tk.glucodata.SensorIdentity
import tk.glucodata.drivers.aidex.AiDexObservationExport
import tk.glucodata.drivers.aidex.AiDexObservationSeries
import tk.glucodata.drivers.sibionics.SibionicsObservationExport
import tk.glucodata.drivers.sibionics.SibionicsObservationSeries

internal data class ExportedObservation(
    val mgdl: Float,
    val stage: String,
    val provenance: String,
    val algorithm: String,
)

/**
 * Joins exported readings to the vendor observations their driver retained.
 *
 * Read-only research data: a missing journal or a failing provider only omits
 * the observation, it never fails the export or touches operational history.
 */
internal class ExportObservationJoin(private val context: Context) {
    private sealed interface SensorSeries {
        data class Sibionics(val series: SibionicsObservationSeries) : SensorSeries
        data class AiDex(val series: AiDexObservationSeries) : SensorSeries
    }

    // History pages are chronological. Keep overlapping sensors hot without
    // retaining every past session's full observation map until export ends.
    private val seriesBySerial = object : LinkedHashMap<String, SensorSeries?>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SensorSeries?>): Boolean =
            size > 4
    }

    fun observationFor(reading: HistoryReading): ExportedObservation? {
        val serial = reading.sensorSerial
        val series = if (seriesBySerial.containsKey(serial)) {
            seriesBySerial[serial]
        } else {
            resolve(serial).also { seriesBySerial[serial] = it }
        }
        return when (series) {
            is SensorSeries.Sibionics -> series.series.timestampMsToMgdl[reading.timestamp]?.let { mgdl ->
                ExportedObservation(
                    mgdl = mgdl,
                    stage = STAGE,
                    provenance = "reconstructed",
                    // The value is the stock replay's output regardless of the
                    // sensor's selected algorithm; labeling it with the
                    // selection would misattribute the number.
                    algorithm = "stock-replay/${series.series.variant.id}",
                )
            }
            is SensorSeries.AiDex -> series.series.minuteToFactoryMgDl[reading.timestamp / MINUTE_MS]?.let { mgdl ->
                ExportedObservation(
                    mgdl = mgdl,
                    stage = STAGE,
                    provenance = "retained",
                    algorithm = "stock-factory",
                )
            }
            null -> null
        }
    }

    private fun resolve(serial: String): SensorSeries? {
        // Room stores its own serial; the driver journals are keyed by the app's id.
        val canonical = runCatching { SensorIdentity.resolveAppSensorId(serial) }.getOrNull()
        for (candidate in linkedSetOf(serial, canonical ?: serial)) {
            lookup("Sibionics") { SibionicsObservationExport.observationsForExport(context, candidate) }
                ?.let { return SensorSeries.Sibionics(it) }
            lookup("AiDex") { AiDexObservationExport.observationsForExport(context, candidate) }
                ?.let { return SensorSeries.AiDex(it) }
        }
        return null
    }

    private inline fun <T> lookup(name: String, call: () -> T?): T? = runCatching(call)
        .onFailure { Log.w(TAG, "$name observations unavailable for export: ${it.message}") }
        .getOrNull()

    private companion object {
        const val TAG = "ExportObservation"
        const val STAGE = "vendor-calibrated-observation"
        const val MINUTE_MS = 60_000L
    }
}
