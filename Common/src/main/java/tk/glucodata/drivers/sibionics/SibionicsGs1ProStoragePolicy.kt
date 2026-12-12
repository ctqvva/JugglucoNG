package tk.glucodata.drivers.sibionics

/**
 * Pure storage/lane policy for the GS1 Pro driver: per-record lane validity,
 * delta-carried one-minute Auto, and decided-record progress. The BLE
 * manager owns IO (Room/native stores, live publication); this class owns
 * the decisions the hardware captures showed were defect-prone, so they
 * are unit-testable without Android.
 *
 * Glucose processing (vendor evidence):
 * - Firmware runs the vendor pipeline (chemical -> sensitivity/ESA
 *   compensation -> display filtering) and emits `display_glucose` every
 *   fifth record; the vendor app shows exactly that value and feeds the
 *   (identical) decrypted algorithm field to its forecast. GS1 classic
 *   JugglucoNG reproduces the same pipeline in-process and produces its
 *   per-minute Auto as raw + lastDelta, where lastDelta is the pipeline's
 *   correction at its most recent five-minute output
 *   ([SibionicsAlgorithmContext] liveValue).
 * - GS1 Pro firmware already runs that pipeline on-sensor, so its display
 *   field is the candidate anchor: per-minute Auto = decrypted `current`
 *   + delta, delta = (display - current) at the most recent valid display
 *   record at or before this index. No fitted correction factors, no
 *   repetition or interpolation of display values. Decrypted current on
 *   its own biases up to +25% vs display (2026-12-12 captures); the delta
 *   is what the vendor pipeline's calibration/sensitivity/ESA stages
 *   contribute, refreshed every five minutes.
 * - Raw lane: decrypted `current` unmodified (one-minute intermediate),
 *   kept as the independent comparison series. Decrypted
 *   `algorithm_glucose` repeats the last display value; diagnostic-only.
 *
 * Validity (per record, arrival-order independent):
 * - Both lanes require presentCstate==0 (GS3 EU record-level forwarding
 *   gate; capture shows 0 throughout, applied pending contrary evidence).
 * - Raw (decrypted current) additionally requires dstate==1: every warm-up
 *   record in captures carried dstate=2 (display sentinel, diverging
 *   algorithm output), every normal record dstate=1.
 * - Auto additionally requires a known delta anchor at or before the
 *   record (or the persisted latest delta as resume fallback): before the
 *   first valid display of an activation there is no firmware calibration
 *   to anchor to, so Auto is absent (warm-up records store neither lane
 *   when dstate also blocks Raw).
 * - Both lanes and the delta-carried Auto result require the plausible
 *   glucose range (see [RANGE]).
 *
 * Progress (watermark) is separated from stored-glucose validity:
 * - Records invalid in both lanes are decided immediately (no IO).
 * - Storable records are decided only when the manager commits storage
 *   success ([commitStored]); a storage failure leaves the watermark
 *   behind so the restarted session re-requests the same indexes.
 */
internal class SibionicsGs1ProStoragePolicy(
    initialWatermark: Int = 0,
    initialDelta10: Int? = null,
) {
    /** One storable record's lane values in mg/dL; null = lane absent here. */
    data class Decision(
        val index: Int,
        /** Auto lane value in mg/dL: firmware display at anchor records,
         *  delta-carried decrypted current between anchors; null when no
         *  anchor is known yet or the carried value is implausible. */
        val autoMgdl: Float?,
        /** Raw lane value (decrypted current, unmodified) in mg/dL. */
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

    /** Display anchors by record index: delta (display - current, mmol/L
     *  x10) at each valid display record. Floor lookup gives the delta a
     *  record inherits, so backfill below a live-learned anchor is not
     *  polluted by it. */
    private val anchors = java.util.TreeMap<Int, Int>()

    /** Latest delta overall (mmol/L x10); resume fallback when no anchor
     *  at or before a record is known in this session. */
    var latestDelta10: Int? = initialDelta10
        private set

    /** True when the most recent [evaluate] registered a newer anchor. */
    var anchorUpdated: Boolean = false
        private set

    private val decidedAboveWatermark = mutableSetOf<Int>()

    fun evaluate(records: List<SibionicsV3Protocol.Message.GsRecord>): List<Decision> {
        anchorUpdated = false
        val decisions = ArrayList<Decision>()
        for (rec in records.sortedBy { it.index }) {
            if (rec.index <= watermark) continue
            val displayValid = rec.displayGlucose in RANGE && rec.presentCstate == 0
            val currentDecoded = decryptGlucoseField(rec.current)
            val rawValid = currentDecoded in RANGE && rec.presentCstate == 0 && rec.dstate == 1
            if (displayValid && rawValid) {
                val delta = rec.displayGlucose - currentDecoded
                anchors[rec.index] = delta
                latestDelta10 = delta
                anchorUpdated = true
            }
            val autoMgdl = when {
                displayValid -> rec.displayGlucose.toMgdl()
                rawValid -> {
                    val delta = anchors.floorEntry(rec.index)?.value ?: latestDelta10
                    val carried = if (delta != null) currentDecoded + delta else null
                    if (carried != null && carried in RANGE) carried.toMgdl() else null
                }
                else -> null
            }
            val rawMgdl = if (rawValid) currentDecoded.toMgdl() else null
            if (autoMgdl != null || rawMgdl != null) {
                decisions += Decision(
                    index = rec.index,
                    autoMgdl = autoMgdl,
                    rawMgdl = rawMgdl,
                    tempC = (rec.temp / 10f).takeIf { it in -20f..80f } ?: 0f,
                )
            } else {
                // Invalid in both lanes: no firmware anchor/value to store.
                // Decided now, no storage IO involved.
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
