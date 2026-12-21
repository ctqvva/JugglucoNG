package tk.glucodata.drivers.aidex

import android.content.Context

internal data class AiDexObservationSeries(val minuteToFactoryMgDl: Map<Long, Float>)

internal object AiDexObservationExport {
    fun observationsForExport(context: Context, sensorId: String): AiDexObservationSeries? {
        val journal = AiDexSourceJournalBackup.file(context.filesDir, sensorId)
        if (!journal.isFile) return null
        val samples = runCatching { AiDexSampleJournal.exportRecords(journal) }.getOrNull() ?: return null
        return AiDexObservationSeries(seriesOf(samples))
    }

    internal fun seriesOf(samples: Iterable<AiDexSourceSample>): Map<Long, Float> {
        val revisions = AiDexSampleJournal.latestRevisions(samples)
        // Origin precedence resolves revisions within a session only.
        samples.forEach { sample ->
            if (revisions[sample.minute]?.sessionStartMs != sample.sessionStartMs) {
                revisions.remove(sample.minute)
            }
        }
        return revisions.filterValues { it.factoryMgDl.isFinite() && it.factoryMgDl > 0f }
            .mapValues { it.value.factoryMgDl }
    }
}
