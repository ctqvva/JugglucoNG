package tk.glucodata.drivers.sibionics

/**
 * Pure storage/lane policy for the GS1 Pro driver: per-record lane validity
 * and decided-record progress. The BLE manager owns IO (Room/native stores,
 * live publication); this class owns the decisions the hardware captures
 * showed were defect-prone, so they are unit-testable without Android.
 *
 * Lane sources (hardware 2026-12-12/13, spec §13.1):
 * - Auto (default): `display_glucose`, the firmware-processed official
 *   value, valid every fifth record. It tracks a reference GS1 within
 *   ~0.4 mmol/L in the capture; decrypted current biased +2.4 mmol/L.
 * - Raw (secondary series): decrypted `current`, an independently computed
 *   one-minute value (AES-layered at +4) with a substantial upward offset
 *   vs display — retained per-minute for comparison and as a possible
 *   future calibration-algorithm input, never substituted into Auto.
 * - Decrypted `algorithm_glucose` repeats the last display value and stays
 *   diagnostic-only.
 *
 * Validity (per record, arrival-order independent):
 * - Both lanes require presentCstate==0 (GS3 EU record-level forwarding
 *   gate; capture shows 0 throughout, applied pending contrary evidence).
 * - Raw (decrypted current) additionally requires dstate==1 (normal device
 *   state): in the captures every warm-up record carried dstate=2 with
 *   display sentinel and diverging algorithm output, every normal record
 *   dstate=1. Range alone admitted plausible-looking warm-up values in the
 *   intermediate field, so dstate gates it. Display (Auto) needs no dstate
 *   gate: its sentinel already excludes warm-up minutes.
 * - Both lanes require the plausible glucose range (see [RANGE]), not
 *   merely below the sentinel space.
 * - A record preceding the first valid display is NOT deferred: normal-state
 *   records before the first five-minute display tick are legitimate
 *   one-minute Auto values (warm-up is the dstate signal, not display
 *   arrival). Nothing is deferred indefinitely.
 *
 * Progress (watermark) is separated from stored-glucose validity:
 * - Records invalid for either lane are decided immediately (no IO).
 * - Storable records are decided only when the manager commits storage
 *   success ([commitStored]); a storage failure leaves the watermark
 *   behind so the restarted session re-requests the same indexes.
 */
internal class SibionicsGs1ProStoragePolicy(
    initialWatermark: Int = 0,
) {
    /** One storable record's lane values in mg/dL; null = lane absent here. */
    data class Decision(
        val index: Int,
        /** Auto lane value (display field) in mg/dL, null when absent. */
        val autoMgdl: Float?,
        /** Raw lane value (decrypted current) in mg/dL, null when absent. */
        val rawMgdl: Float?,
        val tempC: Float,
    ) {
        /** Row-model fallbacks: a missing lane stores 0 (absent), never the
         *  other lane's value substituted in. */
        val storedAutoMgdl: Float get() = autoMgdl ?: 0f
        val storedRawMgdl: Float get() = rawMgdl ?: 0f
    }

    /** Contiguous decided watermark: every index <= watermark is decided
     *  (stored successfully or intentionally invalid). */
    var watermark: Int = initialWatermark.coerceAtLeast(0)
        private set

    private val decidedAboveWatermark = mutableSetOf<Int>()

    fun evaluate(records: List<SibionicsV3Protocol.Message.GsRecord>): List<Decision> {
        val decisions = ArrayList<Decision>()
        for (rec in records.sortedBy { it.index }) {
            if (rec.index <= watermark) continue
            val displayValid = rec.displayGlucose in RANGE && rec.presentCstate == 0
            val currentDecoded = decryptGlucoseField(rec.current)
            val rawValid = currentDecoded in RANGE && rec.presentCstate == 0 && rec.dstate == 1
            if (displayValid || rawValid) {
                decisions += Decision(
                    index = rec.index,
                    autoMgdl = if (displayValid) rec.displayGlucose.toMgdl() else null,
                    rawMgdl = if (rawValid) currentDecoded.toMgdl() else null,
                    tempC = (rec.temp / 10f).takeIf { it in -20f..80f } ?: 0f,
                )
            } else {
                // Invalid in both lanes for record-local firmware reasons:
                // decided now, no storage IO involved.
                decidedAboveWatermark.add(rec.index)
            }
        }
        advanceWatermark()
        return decisions
    }

    /** Storage succeeded for [indexes]: decide them and advance. */
    fun commitStored(indexes: Collection<Int>) {
        decidedAboveWatermark.addAll(indexes)
        advanceWatermark()
    }

    private fun advanceWatermark() {
        while (decidedAboveWatermark.remove(watermark + 1)) watermark++
    }

    private fun Int.toMgdl(): Float = this / 10f * SibionicsConstants.MGDL_PER_MMOLL

    companion object {
        /**
         * Plausible glucose range in mmol/L ×10: 1.0–30.0 mmol/L
         * (≈18–540 mg/dL, inside the native poll validity cap of
         * 552 mg/dL). This is a plausibility check, not merely the
         * sentinel exclusion (`< 0xFF00` alone would admit 6527 mmol/L).
         */
        val RANGE: IntRange = 10..300

        /** AES-OFB glucose layer (spec §10.1) on a little-endian u16 field. */
        fun decryptGlucoseField(value: Int): Int {
            val bytes = byteArrayOf(
                (value and 0xFF).toByte(),
                ((value shr 8) and 0xFF).toByte(),
            )
            val decoded = SibionicsV3Protocol.decryptAlgorithmGlucose(bytes)
            return (decoded[0].toInt() and 0xFF) or ((decoded[1].toInt() and 0xFF) shl 8)
        }
    }
}
