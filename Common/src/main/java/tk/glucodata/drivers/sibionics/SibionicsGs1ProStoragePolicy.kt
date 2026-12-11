package tk.glucodata.drivers.sibionics

/**
 * Pure storage/lane policy for the GS1 Pro driver: per-record lane validity,
 * warm-up gating, and decided-record progress. The BLE manager owns IO
 * (Room/native stores, live publication); this class owns the decisions the
 * hardware captures showed were defect-prone, so they are unit-testable
 * without Android.
 *
 * Lane sources (hardware 2026-12-12, spec §13.1):
 * - Auto (one-minute default): decrypted `current` ("finished glucose" per
 *   the vendor parser, AES-layered at +4 like GS3 CN).
 * - Raw (secondary series): `display_glucose`, valid every fifth record.
 * - Decrypted `algorithm_glucose` repeats the last display value and stays
 *   diagnostic-only.
 *
 * Validity:
 * - presentCstate gates both lanes (GS3 EU forwarding practice; the capture
 *   shows 0 throughout, so this never fired there — record-level firmware
 *   validity flag, applied record-wide pending contrary evidence [hw]).
 * - Auto additionally requires dstate==1 (normal device state): in the
 *   capture every warm-up record carried dstate=2 and every normal record
 *   dstate=1, perfectly correlated with display/algorithm coherence.
 * - Auto additionally requires the learned warm-up boundary: the minimum
 *   index with a valid display value ever observed for this activation
 *   (the firmware's warm-up-end signal). Range-plausible currentDecoded
 *   values during warm-up are NOT trusted on range alone.
 *
 * Progress (watermark) is separated from stored-glucose validity:
 * - Records invalid for threshold-independent reasons (range, presentCstate,
 *   dstate) are *decided* immediately — the watermark advances over them
 *   with no storage IO involved.
 * - Records invalid only because they sit below the learned warm-up
 *   boundary (or before any boundary was learned) are *deferred*: not
 *   stored, not decided. Arrival order must never make a high live-learned
 *   boundary permanent — the boundary only ever decreases (minimum), and
 *   deferred records are re-fetched after a reconnect once it drops.
 * - Storable records are decided only when the manager commits storage
 *   success ([commitStored]); a storage failure leaves the watermark
 *   behind so the restarted session re-requests the same indexes.
 */
internal class SibionicsGs1ProStoragePolicy(
    initialWatermark: Int = 0,
    initialFirstDisplayIndex: Int = -1,
) {
    /** One storable record's lane values in mg/dL; null = lane absent here. */
    data class Decision(
        val index: Int,
        val autoMgdl: Float?,
        val displayMgdl: Float?,
        val tempC: Float,
    ) {
        /** Row-model fallbacks: a missing lane stores 0 (absent), never the
         *  other lane's value substituted in. */
        val storedAutoMgdl: Float get() = autoMgdl ?: 0f
        val storedDisplayMgdl: Float get() = displayMgdl ?: 0f
    }

    /** Contiguous decided watermark: every index <= watermark is decided
     *  (stored successfully or intentionally invalid). */
    var watermark: Int = initialWatermark.coerceAtLeast(0)
        private set

    /** Minimum display-valid index observed for this activation, -1 until
     *  learned. Only ever decreases. */
    var firstDisplayIndex: Int = initialFirstDisplayIndex
        private set

    /** True when the most recent [evaluate] lowered [firstDisplayIndex]
     *  below a previously known boundary. */
    var thresholdLowered: Boolean = false
        private set

    /** Indexes deferred by the warm-up boundary (re-fetched on reconnect). */
    val deferredIndexes: Set<Int> get() = deferred.toSet()
    val hasDeferred: Boolean get() = deferred.isNotEmpty()

    private val decidedAboveWatermark = mutableSetOf<Int>()
    private val deferred = mutableSetOf<Int>()

    fun evaluate(records: List<SibionicsV3Protocol.Message.GsRecord>): List<Decision> {
        thresholdLowered = false
        val decisions = ArrayList<Decision>()
        for (rec in records.sortedBy { it.index }) {
            if (rec.index <= watermark) continue
            val displayValid = rec.displayGlucose in RANGE && rec.presentCstate == 0
            if (displayValid && (firstDisplayIndex < 0 || rec.index < firstDisplayIndex)) {
                if (firstDisplayIndex >= 0) thresholdLowered = true
                firstDisplayIndex = rec.index
            }
            val currentDecoded = decryptGlucoseField(rec.current)
            val currentRangeValid = currentDecoded in RANGE && rec.presentCstate == 0 && rec.dstate == 1
            val autoValid = currentRangeValid &&
                firstDisplayIndex >= 0 && rec.index >= firstDisplayIndex
            when {
                autoValid || displayValid -> {
                    deferred.remove(rec.index)
                    decisions += Decision(
                        index = rec.index,
                        autoMgdl = if (autoValid) currentDecoded.toMgdl() else null,
                        displayMgdl = if (displayValid) rec.displayGlucose.toMgdl() else null,
                        tempC = (rec.temp / 10f).takeIf { it in -20f..80f } ?: 0f,
                    )
                }
                currentRangeValid -> {
                    // Plausible finished glucose blocked only by the warm-up
                    // boundary (or no boundary learned yet): defer, do not
                    // decide — a later-lowered boundary must not strand it.
                    deferred.add(rec.index)
                }
                else -> {
                    // Invalid for threshold-independent reasons: decided now.
                    deferred.remove(rec.index)
                    decidedAboveWatermark.add(rec.index)
                }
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
        /** Plausible glucose range in mmol/L ×10 (GS3 EU forwarding gate). */
        val RANGE: IntRange = 10 until 0xFF00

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
