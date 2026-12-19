package tk.glucodata.drivers.sibionics

import android.content.Context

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
        val shortCode = SibionicsRegistry.retainedShortCode(context, sensorId)
            ?.takeIf { it.isNotBlank() } ?: return null
        val sensitivity = SibionicsRegistry.loadAlgorithmSensitivityOverride(context, sensorId)
            ?: (if (variant == SibionicsConstants.Variant.SIBIONICS2) {
                SibionicsProbeSensitivity.tryDecode(SibionicsRegistry.loadProbeCode(context, sensorId))
            } else null)
            ?: SibionicsSensitivity.tryDecode(shortCode)
            ?: return null
        val selection = SibionicsRegistry.loadAlgorithmSelection(context, sensorId)

        val journalFile = SibionicsSampleJournal.fileFor(context, sensorId)
        if (!journalFile.isFile) return null
        val samples = runCatching { SibionicsSampleJournal(journalFile).exportSnapshot() }
            .getOrNull() ?: return null
        if (samples.any { it.variantId != variant.ordinal }) return null
        if (samples.zipWithNext().any { (a, b) -> b.timestampMs <= a.timestampMs }) return null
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
            // The display can fall back to a corrected raw value when the core
            // rejected this sample and still holds an older observation.
            val observation = replay.sensorObservations[position] ?: return@forEachIndexed
            if (observation.sensorAgeMinutes != sample.index) return@forEachIndexed
            val calibratedMmol = observation.calibratedMmol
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
}
