package tk.glucodata.drivers.icanhealth

import android.content.Context

/** Display-only original-history telemetry; never rewrites the glucose stream. */
object ICanTemperatureStore {
    private const val PREFS = "ICanTemperaturePrefs"
    private const val LIMIT = 10_000
    data class Sample(val timestampMs: Long, val temperatureC: Float)

    private fun decode(raw: String): List<Sample> = raw.split(';').mapNotNull { token ->
        val parts = token.split(',')
        if (parts.size != 2) return@mapNotNull null
        val timestamp = parts[0].toLongOrNull() ?: return@mapNotNull null
        val temperature = (parts[1].toIntOrNull() ?: return@mapNotNull null) / 10f
        if (timestamp <= 0L || temperature <= 0f || temperature >= 80f) null
        else Sample(timestamp, temperature)
    }

    @Synchronized
    fun append(context: Context, sensorId: String, records: List<Sample>) {
        if (sensorId.isBlank() || records.isEmpty()) return
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val key = ICanHealthConstants.canonicalSensorId(sensorId)
            val merged = (decode(prefs.getString(key, "").orEmpty()) + records)
                .filter { it.timestampMs > 0L && it.temperatureC.isFinite() && it.temperatureC > 0f && it.temperatureC < 80f }
                .associateBy { it.timestampMs }.values.sortedBy { it.timestampMs }.takeLast(LIMIT)
            prefs.edit().putString(key, merged.joinToString(";") {
                "${it.timestampMs},${Math.round(it.temperatureC * 10f)}"
            }).apply()
        }
    }

    @Synchronized
    fun load(context: Context, sensorId: String): List<Sample> = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val matching = prefs.all.filterKeys {
            ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(it, sensorId)
        }
        // Never mix two physical sensors that happen to share an alias.
        val exact = matching[ICanHealthConstants.canonicalSensorId(sensorId)]
        decode((exact ?: matching.values.singleOrNull()) as? String ?: "")
    }.getOrDefault(emptyList())
}
