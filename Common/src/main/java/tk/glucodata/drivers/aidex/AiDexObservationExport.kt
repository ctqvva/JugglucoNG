package tk.glucodata.drivers.aidex

import android.content.Context
import java.io.File

internal data class AiDexObservationSeries(val minuteToFactoryMgDl: Map<Long, Float>)

internal object AiDexObservationExport {
    fun observationsForExport(context: Context, sensorId: String): AiDexObservationSeries? {
        val journal = AiDexSourceJournalBackup.file(context.filesDir, sensorId)
        if (!journal.isFile) return null
        // Reading through the journal's own class can quarantine (rename) or
        // truncate the live file without the driver's listener firing; the
        // export reads a copy so the original stays untouched. A quarantine
        // renames the copy, so the listener deletes the moved file too.
        val samples = readJournalCopy(context, journal) { copy ->
            AiDexSampleJournal(copy)
                .also { journalCopy -> journalCopy.quarantineListener = { moved, _ -> moved.delete() } }
                .snapshot()
        } ?: return null
        return AiDexObservationSeries(seriesOf(samples))
    }

    internal fun seriesOf(samples: Iterable<AiDexSourceSample>): Map<Long, Float> {
        val values = LinkedHashMap<Long, Float>()
        samples.forEach { sample ->
            val factory = sample.factoryMgDl
            if (factory.isFinite() && factory > 0f) values[sample.minute] = factory
        }
        return values
    }

    private fun <T> readJournalCopy(context: Context, journal: File, read: (File) -> T): T? =
        runCatching {
            File.createTempFile("aidex-obs", ".bin", context.cacheDir).let { copy ->
                try {
                    journal.copyTo(copy, overwrite = true)
                    read(copy)
                } finally {
                    copy.delete()
                }
            }
        }.getOrNull()
}
