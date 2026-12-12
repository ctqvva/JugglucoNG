package tk.glucodata.drivers.sibionics

/**
 * Pure storage/lane policy for the GS1 Pro driver: per-record lane validity,
 * delta-carried one-minute Auto, decided-record progress, and pending
 * reconstruction revisions. The BLE manager owns IO (Room/native stores,
 * live publication); this class owns the decisions the hardware captures
 * and review rounds showed were defect-prone, so they are unit-testable
 * without Android.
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
 *   firmware-calibrated output (directly evidenced above), not that the
 *   internal pipeline matches any particular core. No fitted correction
 *   factors, no repetition/interpolation of display values.
 * - Raw lane: decrypted `current` unmodified (one-minute intermediate),
 *   kept as the independent comparison series. Decrypted
 *   `algorithm_glucose` stays diagnostic-only.
 *
 * Anchor discipline (deterministic reconstruction):
 * - Anchors are (index, delta) pairs. A delta applies only to records at
 *   or after its anchor index — never retrospectively to earlier records —
 *   and only within [MAX_CORRECTION_AGE_INDEXES] (three display ticks:
 *   tolerates two missed ticks, beyond which the correction is treated
 *   as absent rather than extrapolated).
 * - Evaluation is a pure function of the record set plus the anchor set:
 *   anchors are discovered from the records themselves in index order, so
 *   chronological, backfill-first and live-first delivery of the same
 *   records converge to identical stored Auto/Raw values. When a late
 *   anchor lands at-or-before previously evaluated records, those records
 *   are re-evaluated and emitted as *revisions* (the manager overwrites
 *   their rows; stores are idempotent by timestamp/slot).
 * - Reconstruction state is separated into evaluated, pending and
 *   committed: a revision stays pending until the manager confirms its
 *   storage succeeded ([commitStored]), is persisted by the manager for
 *   retry across reconnect/restart, and blocks watermark advance while
 *   unresolved. The persisted anchor is the floor anchor at the watermark
 *   — the only one resumed delivery needs, since later anchors are
 *   re-discovered in index order and earlier ones cannot affect future
 *   records.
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
 * - Records the manager cannot timestamp yet (phone-clock rollback making
 *   the sensor-clock sample time look future-dated) are simply not
 *   committed: they stay undecided and are re-delivered after reconnect
 *   once the phone clock is corrected. Temporarily invalid phone time
 *   must never be recorded as permanently invalid sensor data.
 */
internal class SibionicsGs1ProStoragePolicy(
    initialWatermark: Int = 0,
    seededAnchors: Map<Int, Int> = emptyMap(),
    seededPendingRevisions: Map<Int, Decision> = emptyMap(),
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

    /** Outcome of one [evaluate] call: newly storable records, plus
     *  revisions for previously evaluated records whose Auto changed
     *  because a late anchor landed at-or-before them. */
    data class EvaluationResult(
        val decisions: List<Decision>,
        val revisions: List<Decision>,
    )

    /** Contiguous decided watermark: every index <= watermark is decided
     *  (stored successfully or intentionally invalid) and has no pending
     *  revision. */
    var watermark: Int = initialWatermark.coerceAtLeast(0)
        private set

    /** Anchors by record index: delta (display − current, mmol/L ×10) at
     *  each valid display record. Seeded with the persisted floor anchor. */
    private val anchors = java.util.TreeMap<Int, Int>().apply { putAll(seededAnchors) }

    /** Newest anchor index known, -1 when none. */
    val newestAnchorIndex: Int get() = anchors.keys.maxOrNull() ?: -1

    /** Delta of the newest anchor, if any. */
    fun deltaAtNewestAnchor(): Int? = anchors[newestAnchorIndex]

    /** True when the most recent [evaluate] registered any new anchor. */
    var anchorsChanged: Boolean = false
        private set

    /**
     * The (index, delta) pair worth persisting: the floor anchor at the
     * watermark. It is the only anchor resumed delivery needs — later
     * anchors are re-discovered in index order, and earlier ones cannot
     * affect future records. Null when no anchor is at-or-before the
     * watermark.
     */
    fun persistableAnchor(): Pair<Int, Int>? =
        anchors.floorEntry(watermark)?.let { it.key to it.value }

    /** Full anchor map snapshot (persistence/tests). */
    fun anchorsSnapshot(): Map<Int, Int> = anchors.toMap()

    /** Revisions emitted but not yet confirmed stored, by record index.
     *  Persisted by the manager (with watermark + floor anchor in one
     *  write) so failed revision writes retry after reconnect/restart. */
    val pendingRevisions: Map<Int, Decision> get() = pendingByIndex.toMap()
    private val pendingByIndex = java.util.TreeMap<Int, Decision>().apply {
        putAll(seededPendingRevisions)
    }

    private val decidedAboveWatermark = mutableSetOf<Int>()

    /** Last emitted Auto per index (decisions and revisions). */
    private val emittedAutoByIndex = mutableMapOf<Int, Float?>()

    /** Auto values confirmed stored (or decided-invalid). Revision diffing
     *  compares recomputation against this, never against mere emission,
     *  so an unconfirmed revision re-emits until committed. */
    private val committedAutoByIndex = mutableMapOf<Int, Float?>()

    /** Evaluated record inputs retained for revision, pruned to a window
     *  behind the watermark. Bounded by sensor life in the worst case;
     *  the window keeps memory proportional to delivery disorder. */
    private val recordsByIndex = java.util.TreeMap<Int, SibionicsV3Protocol.Message.GsRecord>()

    fun evaluate(records: List<SibionicsV3Protocol.Message.GsRecord>): EvaluationResult {
        anchorsChanged = false
        val decisions = ArrayList<Decision>()
        val batchIndexes = mutableSetOf<Int>()
        val newAnchorIndexes = ArrayList<Int>()
        for (rec in records.sortedBy { it.index }) {
            if (rec.index <= watermark) continue
            batchIndexes.add(rec.index)
            recordsByIndex[rec.index] = rec
            val displayValid = rec.displayGlucose in RANGE && rec.presentCstate == 0
            val currentDecoded = decryptGlucoseField(rec.current)
            val rawValid = currentDecoded in RANGE && rec.presentCstate == 0 && rec.dstate == 1
            if (displayValid && rawValid) {
                val delta = rec.displayGlucose - currentDecoded
                if (anchors[rec.index] != delta) {
                    anchors[rec.index] = delta
                    anchorsChanged = true
                    newAnchorIndexes.add(rec.index)
                }
            }
            val autoMgdl = computeAuto(rec, displayValid, rawValid, currentDecoded)
            val rawMgdl = if (rawValid) currentDecoded.toMgdl() else null
            if (autoMgdl != null || rawMgdl != null) {
                val decision = Decision(rec.index, autoMgdl, rawMgdl, tempOf(rec))
                decisions += decision
                emittedAutoByIndex[rec.index] = autoMgdl
            } else {
                // Invalid in both lanes: no firmware anchor/value to store.
                // Decided now (committed-invalid), no storage IO involved.
                decidedAboveWatermark.add(rec.index)
                committedAutoByIndex[rec.index] = null
                emittedAutoByIndex[rec.index] = null
            }
        }
        advanceWatermark()

        // Revision pass: anchors registered by this batch may be the floor
        // anchor for records evaluated in earlier batches (live-first
        // delivery). Recompute those against committed state and emit any
        // change as a pending revision (including null -> value, the
        // reconstruction of previously missing Auto).
        val revisions = ArrayList<Decision>()
        if (newAnchorIndexes.isNotEmpty()) {
            val affected = java.util.TreeSet<Int>()
            for (anchorIndex in newAnchorIndexes) {
                val nextAnchor = anchors.higherKey(anchorIndex) ?: Int.MAX_VALUE
                affected.addAll(recordsByIndex.subMap(anchorIndex, nextAnchor).keys)
            }
            for (index in affected) {
                if (index in batchIndexes) continue
                val rec = recordsByIndex[index] ?: continue
                val recomputed = computeAutoFromRecord(rec)
                val committed = committedAutoByIndex[index]
                val pending = pendingByIndex[index]
                if (recomputed != committed && recomputed != pending?.autoMgdl) {
                    val revision = Decision(
                        index = index,
                        autoMgdl = recomputed,
                        rawMgdl = if (isRawValid(rec)) decryptGlucoseField(rec.current).toMgdl() else null,
                        tempC = tempOf(rec),
                    )
                    pendingByIndex[index] = revision
                    emittedAutoByIndex[index] = recomputed
                    revisions += revision
                }
            }
        }
        pruneRecordCache()
        return EvaluationResult(decisions, revisions)
    }

    /**
     * Storage succeeded for exactly these [decisions]: mark their exact
     * values committed (never a later-emitted value for the same index),
     * clear any matching pending revision, and advance the watermark over
     * contiguous decided indexes with no unresolved revision. Callers must
     * pass the decision objects whose values were actually stored.
     */
    fun commitStored(decisions: Collection<Decision>) {
        for (decision in decisions) {
            val index = decision.index
            val pending = pendingByIndex[index]
            if (pending == null || pending.autoMgdl == decision.autoMgdl) {
                pendingByIndex.remove(index)
            }
            committedAutoByIndex[index] = decision.autoMgdl
            emittedAutoByIndex[index] = decision.autoMgdl
            decidedAboveWatermark.add(index)
        }
        advanceWatermark()
    }

    /** Pending revision decisions in index order (manager retry set). */
    fun pendingRevisionDecisions(): List<Decision> = pendingByIndex.values.toList()

    private fun computeAuto(
        rec: SibionicsV3Protocol.Message.GsRecord,
        displayValid: Boolean,
        rawValid: Boolean,
        currentDecoded: Int,
    ): Float? = when {
        displayValid -> rec.displayGlucose.toMgdl()
        rawValid -> {
            val delta = deltaFor(rec.index)
            val carried = if (delta != null) currentDecoded + delta else null
            if (carried != null && carried in RANGE) carried.toMgdl() else null
        }
        else -> null
    }

    private fun computeAutoFromRecord(rec: SibionicsV3Protocol.Message.GsRecord): Float? {
        val displayValid = rec.displayGlucose in RANGE && rec.presentCstate == 0
        val currentDecoded = decryptGlucoseField(rec.current)
        return computeAuto(rec, displayValid, isRawValid(rec, currentDecoded), currentDecoded)
    }

    private fun isRawValid(rec: SibionicsV3Protocol.Message.GsRecord): Boolean =
        isRawValid(rec, decryptGlucoseField(rec.current))

    private fun isRawValid(rec: SibionicsV3Protocol.Message.GsRecord, currentDecoded: Int): Boolean =
        currentDecoded in RANGE && rec.presentCstate == 0 && rec.dstate == 1

    private fun tempOf(rec: SibionicsV3Protocol.Message.GsRecord): Float =
        (rec.temp / 10f).takeIf { it in -20f..80f } ?: 0f

    /**
     * Delta applicable to [index]: the nearest anchor at or before it,
     * within [MAX_CORRECTION_AGE_INDEXES]. A future anchor is never
     * applied to an earlier record.
     */
    private fun deltaFor(index: Int): Int? {
        val floor = anchors.floorEntry(index) ?: return null
        return floor.value.takeIf { index - floor.key <= MAX_CORRECTION_AGE_INDEXES }
    }

    private fun advanceWatermark() {
        while (true) {
            val next = watermark + 1
            if (next !in decidedAboveWatermark || next in pendingByIndex) break
            decidedAboveWatermark.remove(next)
            watermark = next
        }
    }

    private fun pruneRecordCache() {
        // Revision only matters for records not yet superseded by a nearer
        // anchor; retaining a bounded window behind the watermark keeps
        // memory proportional to delivery disorder, not sensor life.
        val cutoff = watermark - RECONSTRUCTION_WINDOW
        while (recordsByIndex.isNotEmpty() && recordsByIndex.firstKey() < cutoff) {
            val evicted = recordsByIndex.pollFirstEntry().key
            emittedAutoByIndex.remove(evicted)
            committedAutoByIndex.remove(evicted)
        }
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
         * delta carry: three display ticks, tolerating two missed ticks;
         * beyond it the correction is treated as absent rather than
         * extrapolated indefinitely.
         */
        const val MAX_CORRECTION_AGE_INDEXES = 15

        /** Records retained behind the watermark for revision on late
         *  anchor arrival (delivery-disorder window). */
        const val RECONSTRUCTION_WINDOW = 10_000

        /** Maximum sample age for live publication (historical recovery
         *  stores history without publishing stale values as current). */
        const val LIVE_PUBLISH_MAX_AGE_MS = 120_000L

        fun isFreshForLivePublish(sampleMs: Long, arrivalMs: Long): Boolean =
            (arrivalMs - sampleMs) in 0..LIVE_PUBLISH_MAX_AGE_MS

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
