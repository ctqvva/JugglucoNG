package tk.glucodata.drivers.aidex

import android.content.Context

internal data class AiDexObservationSeries(val minuteToFactoryMgDl: Map<Long, Float>)

internal object AiDexObservationExport {
    fun observationsForExport(context: Context, sensorId: String): AiDexObservationSeries? {
        val journal = AiDexSourceJournalBackup.file(context.filesDir, sensorId)
        if (!journal.isFile) return null
        return AiDexObservationSeries(seriesOf(AiDexSampleJournal(journal).snapshot()))
    }

    internal fun seriesOf(samples: Iterable<AiDexSourceSample>): Map<Long, Float> {
        val values = LinkedHashMap<Long, Float>()
        samples.forEach { sample ->
            val factory = sample.factoryMgDl
            if (factory.isFinite() && factory > 0f) values[sample.minute] = factory
        }
        return values
    }
}
