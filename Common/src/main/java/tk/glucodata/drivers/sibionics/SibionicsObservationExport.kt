package tk.glucodata.drivers.sibionics

import android.content.Context
import java.io.File
import java.security.MessageDigest

internal data class SibionicsObservationSeries(
    val timestampMsToMgdl: Map<Long, Float>,
    val algorithmSelection: SibionicsAlgorithmSelection,
    val variant: SibionicsConstants.Variant,
    val shortCode: String,
    val sensitivity: Float,
)

/**
 * Read-only stock observations for the export package.
 *
 * The exported observation is the vendor's calibrated pre-filter stream, not
 * the selected/adaptive display value: it comes from the same throwaway stock
 * replay the display rebuild starts from, never from a live driver context.
 */
internal object SibionicsObservationExport {
    fun observationsForExport(context: Context, sensorId: String): SibionicsObservationSeries? {
        val record = SibionicsRegistry.findRecord(context, sensorId)
        val retainedVariant = SibionicsRegistry.retainedVariant(context, sensorId)
        // An archive with neither a record nor a retained type is unknown;
        // replaying it with the EU default would invent a configuration.
        if (record == null && retainedVariant == null) return null
        // loadVariant() heals prefs when record and cache disagree, which an
        // export must not do. This resolves the same value without writing.
        val variant = SibionicsVariantLock.lockedVariant(record?.variant, retainedVariant)
        val shortCode = SibionicsRegistry.loadShortCode(context, sensorId)
        val sensitivity = SibionicsRegistry.loadAlgorithmSensitivityOverride(context, sensorId)
            ?: SibionicsSensitivity.sensitivityFor(
                shortCode,
                variant,
                SibionicsRegistry.loadProbeCode(context, sensorId),
            )
        val selection = SibionicsRegistry.loadAlgorithmSelection(context, sensorId)

        val journalFile = sampleJournalFile(context, sensorId)
        if (!journalFile.isFile) return null
        // Reading a journal through its own class can repair it (truncate a torn
        // tail, compact) on the live file, under a lock the driver does not share.
        // The export promised read-only, so it reads a copy instead.
        val samples = readJournalCopy(context, journalFile) {
            SibionicsSampleJournal(it).snapshot()
        }?.filter { it.variantId == variant.ordinal } ?: return null
        // A restart mid-journal reuses indices; replaying across that boundary
        // advances the stock state with samples from another session.
        if (!SibionicsAlgorithmRebuilder.isContiguousFromSensorStart(samples)) return null

        val replay = SibionicsAlgorithmRebuilder.replayStock(
            sensorId = sensorId,
            sourceSamples = samples,
            variant = variant,
            shortCode = shortCode,
            sensitivity = sensitivity,
        )
        val observations = LinkedHashMap<Long, Float>(replay.validSources.size)
        replay.validSources.forEachIndexed { position, sample ->
            val calibratedMmol = replay.sensorObservations[position]?.calibratedMmol
                ?: return@forEachIndexed
            val mgdl = calibratedMmol * SibionicsConstants.MGDL_PER_MMOLL
            if (calibratedMmol.isFinite() && calibratedMmol > 0f && mgdl.isFinite()) {
                observations[sample.timestampMs] = mgdl
            }
        }
        return SibionicsObservationSeries(
            timestampMsToMgdl = observations,
            algorithmSelection = selection,
            variant = variant,
            shortCode = shortCode,
            sensitivity = sensitivity,
        )
    }

    private fun sampleJournalFile(context: Context, sensorId: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sensorId.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return File(context.filesDir, "sibionics-managed/$digest/source-samples-v1.bin")
    }

    private fun <T> readJournalCopy(context: Context, journal: File, read: (File) -> T): T? =
        runCatching {
            File.createTempFile("sibionics-obs", ".bin", context.cacheDir).let { copy ->
                try {
                    journal.copyTo(copy, overwrite = true)
                    read(copy)
                } finally {
                    copy.delete()
                }
            }
        }.getOrNull()
}
