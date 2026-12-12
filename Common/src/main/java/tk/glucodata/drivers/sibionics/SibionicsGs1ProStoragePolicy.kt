package tk.glucodata.drivers.sibionics

/**
 * Pure storage/lane policy for the GS1 Pro driver: per-record lane validity,
 * delta-carried one-minute Auto, and decided-record progress. The BLE
 * manager owns IO (Room/native stores, live publication); this class owns
 * the decisions the hardware captures showed were defect-prone, so they
 * are unit-testable without Android.
 *
 * Glucose processing (vendor evidence, hypotheses marked):
 * - The vendor app displays `display_glucose` verbatim (65281→"--",
 *   65282→"Lo", 65283→"High", else mmol/L clamped 2.2–25.0) and feeds the
 *   decrypted `algorithm_glucose` — which repeats the last display value —
 *   to its forecast. It never decrypts or calibrates `current` in-app; it
 *   archives it raw. GS3 CN Java instead runs current/10 through a native
 *   algorithm context per minute.
 * - Whether GS1 Pro firmware internally runs a pipeline identical to GS1
 *   classic's exact V115G core remains a hypothesis (unproven). What is
 *   evidenced: display is the firmware's emitted calibrated output every
 *   fifth record (vendor app presents it directly; it tracks a reference
 *   GS1 within ~0.4 mmol/L in captures), while decrypted `current` is a
 *   per-minute intermediate biased up to +25% vs display.
 * - Per-minute Auto therefore reuses the established GS1-classic live
 *   mechanism ([SibionicsAlgorithmContext.liveValue]): Auto = decrypted
 *   current + delta, delta = (display − current) at the most recent valid
 *   display anchor *at or before* the record. At anchors Auto equals the
 *   firmware display verbatim. This assumes only that display is the
 *   firmware-calibrated value (directly evidenced above), not that the
 *   internal pipeline matches any particular core. No fitted factors, no
 *   repetition/interpolation of display values.
 * - Raw lane: decrypted `current` unmodified (one-minute intermediate),
 *   kept as the independent comparison series. Decrypted
 *   `algorithm_glucose` stays diagnostic-only.
 *
 * Anchor discipline:
 * - Anchors are (index, delta) pairs. A delta is applied only to records
 *   at or after its anchor index — never retrospectively to earlier
 *   records — and only within [MAX_CORRECTION_AGE_INDEXES]. The bound is
 *   3× the five-record display cadence: it tolerates two missed display
 *   ticks while bounding staleness error (observed delta drift between
 *   captures is ≲2 mmol/L×10 per 5 min, so 15 records caps drift exposure
 *   at roughly 0.6 mmol/L under observed drift rates). Older corrections
 *   are treated as absent (record stores Raw only).
 * - The persisted anchor is the newest one; older backfill anchors never
 *   overwrite it. In-session anchors are kept in a floor map so
 *   chronological, backfill and reconnect acquisitions evaluate the same
 *   records identically.
 *
 * Validity (per record, arrival-order independent):
 * - Both lanes require presentCstate==0 (GS3 EU record-level forwarding
 *   gate; capture shows 0 throughout, applied pending contrary evidence).
 * - Raw (decrypted current) additionally requires dstate==1: every warm-up
 *   record in captures carried dstate=2 (display sentinel, diverging
 *   algorithm output), every normal record dstate=1.
 * - Auto additionally requires a known anchor at or before the record
 *   within the age bound: before the first valid display of an activation
 *   there is no firmware calibration to anchor to, so Auto is absent
 *   (warm-up records store neither lane when dstate also blocks Raw).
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
    initialAnchorIndex: Int = -1,
    initialDelta10: Int? = null,
) {
    /** One storable record's lane values in mg/dL; null = lane absent here. */
    data class Decision(
        val index: Int,
        /** Auto lane value in mg/dL: firmware display at anchor records,
         *  delta-carried decrypted current between anchors; null when no
         *  anchor at-or-before (within age bound) is known yet or the
         *  carried value is implausible. */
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

    /** Anchors registered this session by record index: delta
     *  (display − current, mmol/L ×10) at each valid display record. */
    private val anchors = java.util.TreeMap<Int, Int>()

    /** Persisted resume anchor (index, delta), -1/null when never learned. */
    private val seedAnchorIndex: Int = initialAnchorIndex
    private val seedDelta10: Int? = initialDelta10

    /** Newest anchor index known (in-session or seed), -1 when none. */
    var newestAnchorIndex: Int = initialAnchorIndex
        private set

    /** Delta of the newest anchor, for persistence by the manager. */
    fun deltaAtNewestAnchor(): Int? =
        anchors[newestAnchorIndex] ?: seedDelta10.takeIf { newestAnchorIndex == seedAnchorIndex }

    /** True when the most recent [evaluate] registered an anchor newer than
     *  any previously known (the only case worth persisting). */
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
                if (rec.index > newestAnchorIndex) {
                    newestAnchorIndex = rec.index
                    anchorUpdated = true
                }
            }
            val autoMgdl = when {
                displayValid -> rec.displayGlucose.toMgdl()
                rawValid -> {
                    val delta = deltaFor(rec.index)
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

    /**
     * Delta applicable to [index]: the nearest anchor at or before it
     * (in-session floor anchor or the persisted seed), within
     * [MAX_CORRECTION_AGE_INDEXES]. A future anchor is never applied to an
     * earlier record.
     */
    private fun deltaFor(index: Int): Int? {
        var bestIndex = -1
        var bestDelta: Int? = null
        anchors.floorEntry(index)?.let { (anchorIndex, delta) ->
            bestIndex = anchorIndex
            bestDelta = delta
        }
        if (seedAnchorIndex in 0..index && seedAnchorIndex > bestIndex) {
            bestIndex = seedAnchorIndex
            bestDelta = seedDelta10
        }
        if (bestDelta == null || bestIndex < 0) return null
        return bestDelta.takeIf { index - bestIndex <= MAX_CORRECTION_AGE_INDEXES }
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

        /**
         * Maximum anchor age (records = minutes at 1/min cadence) for
         * delta carry: 3× the five-record display cadence. Tolerates two
         * missed display ticks; beyond it the correction is treated as
         * absent rather than extrapolated indefinitely.
         */
        const val MAX_CORRECTION_AGE_INDEXES = 15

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
