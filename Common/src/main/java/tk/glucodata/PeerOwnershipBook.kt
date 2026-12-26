package tk.glucodata

/**
 * One source-scoped ownership receipt and lease for every lane. The explicit
 * route's acknowledged generation is authorization, not freshness: only a
 * generation proof or validated restore challenge binds it. Both requested
 * and opportunistic owners then use the same advancing-reading lease.
 *
 * The raw report remains a projection for known older wire peers. Their old
 * heartbeat contract cannot be interpreted as per-reading proof.
 */
internal class PeerOwnershipBook {
    data class Proof(val report: SensorOwnershipPolicy.PeerReport, val capable: Boolean, val remainingMs: Long,
        val checkNode: String? = null, val recordedGeneration: Long? = null)

    private data class Bound(val generation: Long, val sample: Long, val elapsed: Long)
    private data class Entry(
        val node: String?,
        val serial: String,
        val raw: SensorOwnershipPolicy.PeerReport? = null,
        val rawElapsed: Long = 0L,
        val rawNegativeSince: Long? = null,
        val rawNegativeWall: Long? = null,
        val highestSample: Long = 0L,
        val advancedAt: Long = 0L,
        val active: Boolean = false,
        val provisional: Boolean = false,
        val negativeSince: Long? = null,
        val bound: Bound? = null,
        val confirmedGeneration: Long? = null,
        val available: Boolean = true,
        val commonEvidence: Boolean = false,
        val commonStatusSeen: Boolean = false,
        val legacyStatusCurrent: Boolean = true,
    )

    private val entries = mutableListOf<Entry>()
    // The peer can negotiate before setup/ACK produces any lane receipt.
    // Losing discovery during that interval must not make its first delayed
    // generation proof use the old heartbeat contract.
    private val commonSources = mutableSetOf<String>()
    private fun find(node: String?, serial: String) = entries.indexOfFirst {
        it.node == node && SensorIdentity.matches(it.serial, serial)
    }
    private fun latest(node: String?, serial: String) = entries.getOrNull(find(node, serial))
    private fun put(index: Int, entry: Entry) {
        if (index >= 0) entries[index] = entry else entries.add(entry)
    }

    /** Negotiation controls what we may SEND, not how already-established
     * source evidence is interpreted. Only a fresh known-legacy status may
     * downgrade a lane; removing a peer must never lengthen its reading lease. */
    @Synchronized
    fun usesCommon(node: String, serial: String): Boolean =
        latest(node, serial)?.commonEvidence ?: (node in commonSources)

    @Synchronized
    fun establishCommon(node: String) {
        commonSources.add(node)
        entries.replaceAll { if (it.node == node && (!it.commonEvidence || it.legacyStatusCurrent))
            it.copy(commonEvidence = true, legacyStatusCurrent = false) else it }
    }

    // Ordinary ownership carries milliseconds, while the history wire carries
    // whole seconds. A change in that representation alone is not progress.
    private fun advances(sample: Long, highest: Long) =
        sample > 0L && (highest <= 0L || sample / 1000L > highest / 1000L)
    private fun sameSample(sample: Long, highest: Long) =
        sample > 0L && highest > 0L && sample / 1000L == highest / 1000L

    @Synchronized
    fun note(node: String?, serial: String, report: SensorOwnershipPolicy.PeerReport,
             elapsed: Long = android.os.SystemClock.elapsedRealtime(), generation: Long? = null,
             strict: Boolean = false, restored: Boolean = false, cadenceMs: Long = Long.MAX_VALUE,
             commonStatus: Boolean = false, legacyStatus: Boolean = false): Boolean {
        if (node != null && (strict || commonStatus)) establishCommon(node)
        val index = find(node, serial)
        val current = entries.getOrNull(index) ?: Entry(node, serial, commonEvidence = node?.let { usesCommon(it, serial) } == true)
        val commonSeen = current.commonStatusSeen || (generation == null && commonStatus)
        val legacyWord = generation == null && legacyStatus && !commonStatus && !commonSeen
        val commonEvidence = (strict || commonStatus || current.commonEvidence) && !legacyWord
        val sample = report.lastReadingMs.coerceAtLeast(0L)
        val advancing = report.owns && advances(sample, current.highestSample)
        val same = sameSample(sample, current.highestSample)
        val olderNegative = !report.owns && sample > 0L &&
            sample / 1000L < current.highestSample / 1000L

        // The route has already validated the first-acquisition frame's
        // generation, baseline and deadline. It may arrive after an ordinary
        // negative for the same sample or a newer live tail. Keep that durable
        // fact without reviving unavailable evidence, renewing a lease, or
        // replacing the current report. Restore challenges are different:
        // they must still prove a currently fresh receipt.
        val existingFresh = same && current.negativeSince == null &&
            elapsed - current.advancedAt in 0L until cadenceMs
        if (commonEvidence && generation != null && !advancing) {
            if (!report.hasReadingProof) return false
            if (!restored) {
                val provedAt = if (existingFresh && current.active && current.available) current.advancedAt else elapsed
                put(index, current.copy(bound = Bound(generation, sample, provedAt), confirmedGeneration = generation,
                    commonEvidence = true, legacyStatusCurrent = false))
                return true
            }
            if (!existingFresh) return false
        }

        // The first actual legacy word after downgrade/rejoin starts its own
        // grace. Never inherit a stale common availability negative's onset.
        val startLegacy = legacyWord && (current.commonEvidence || !current.legacyStatusCurrent)
        val rawSince = if (startLegacy && !report.owns) elapsed
            else resolvePeerStandDownStart(current.raw?.owns, report.owns, current.rawNegativeSince, elapsed)
        val rawWall = if (startLegacy && !report.owns) report.receivedAtMs
            else resolvePeerStandDownStart(current.raw?.owns, report.owns, current.rawNegativeWall, report.receivedAtMs)
        var next = current.copy(raw = report, rawElapsed = elapsed, rawNegativeSince = rawSince, rawNegativeWall = rawWall,
            commonEvidence = commonEvidence, commonStatusSeen = commonSeen,
            legacyStatusCurrent = if (generation == null) !commonSeen && !commonEvidence else current.legacyStatusCurrent)
        next = when {
            olderNegative -> next
            !report.owns -> next.copy(
                highestSample = maxOf(next.highestSample, sample),
                negativeSince = if (next.active || next.provisional || next.confirmedGeneration != null)
                    next.negativeSince ?: elapsed else next.negativeSince,
            )
            advancing -> next.copy(highestSample = sample, advancedAt = elapsed, active = true,
                provisional = false, negativeSince = null)
            commonEvidence && generation != null && restored && existingFresh ->
                next.copy(active = true, provisional = false)
            sample == 0L && next.highestSample == 0L && next.negativeSince == null ->
                next.copy(active = false, provisional = true, advancedAt = elapsed)
            // Preserve a more precise spelling of the same accepted timestamp
            // for activation baselines without changing its lease or availability.
            report.owns && same && sample > next.highestSample -> next.copy(highestSample = sample)
            else -> next
        }
        val bound = when {
            commonEvidence && olderNegative -> current.bound
            !report.hasReadingProof -> null
            generation != null -> Bound(generation, sample, if (commonEvidence) next.advancedAt else elapsed)
            else -> current.bound
        }
        put(index, next.copy(
            bound = bound, confirmedGeneration = generation ?: current.confirmedGeneration,
            available = current.available || !commonEvidence || advancing || generation != null ||
                (!report.owns && !olderNegative) || next.provisional,
        ))
        // Downgrade only from actual post-handshake old status, not from an
        // absent capability. Other established common lanes retain their own
        // evidence until they too receive such a status.
        if (node != null && legacyWord && entries.none { it.node == node && it.commonEvidence })
            commonSources.remove(node)
        return true
    }

    @Synchronized
    fun noteLiveEnd(node: String, serial: String, sampleMs: Long, elapsed: Long, commonNegotiated: Boolean): Boolean {
        if (commonNegotiated) establishCommon(node)
        val index = find(node, serial)
        val current = entries.getOrNull(index) ?: Entry(node, serial, commonEvidence = commonNegotiated || usesCommon(node, serial))
        if (!advances(sampleMs, current.highestSample)) return false
        put(index, current.copy(highestSample = sampleMs, advancedAt = elapsed, active = true,
            provisional = false, negativeSince = null, available = true))
        return true
    }

    @Synchronized
    fun proof(
        serial: String, nowMs: Long, elapsed: Long, cadenceMs: Long, legacyTimeout: Long,
        standDownGrace: Long, established: Boolean, capable: (String) -> Boolean,
        source: String? = null, generation: Long? = null,
    ): Proof? = entries.asSequence().filter {
        it.available && SensorIdentity.matches(it.serial, serial) &&
            (source == null || it.node == source) &&
            (generation == null || it.confirmedGeneration == generation)
    }.mapNotNull { entry ->
        val advancing = entry.commonEvidence || entry.node?.let(capable) == true
        val negativeSince = if (advancing) entry.negativeSince else entry.rawNegativeSince
        val graceRemaining = negativeSince?.let { standDownGrace - (elapsed - it) } ?: Long.MAX_VALUE
        if (graceRemaining <= 0L) return@mapNotNull null
        val (sample, seen, timeout) = if (advancing) {
            if (!entry.active && (!entry.provisional || established)) return@mapNotNull null
            Triple(if (entry.active) entry.highestSample else 0L, entry.advancedAt,
                if (entry.active) cadenceMs else legacyTimeout)
        } else {
            val report = entry.raw ?: return@mapNotNull null
            if (!report.owns && negativeSince == null) return@mapNotNull null
            if (report.owns && !report.hasReadingProof && established) return@mapNotNull null
            Triple(report.lastReadingMs, entry.rawElapsed, legacyTimeout)
        }
        val age = elapsed - seen
        if (age < 0L || age >= timeout) return@mapNotNull null
        Proof(SensorOwnershipPolicy.PeerReport(true, sample, nowMs - age), advancing,
            minOf(timeout - age, graceRemaining), entry.node.takeIf { advancing && entry.active && negativeSince == null }, entry.confirmedGeneration)
    }.maxWithOrNull(compareBy<Proof> { it.report.lastReadingMs }.thenBy { it.report.receivedAtMs })

    /** Compare and renew within the SAME source-lane transaction. A negative,
     * retirement, newer sample or binding between parsing and application wins.
     * This recovered receipt never changes the compatibility status projection
     * outside the book or binds a new route. */
    @Synchronized
    fun noteChecked(serial: String, expected: OwnershipLeaseCheck.Scope, report: SensorOwnershipPolicy.PeerReport,
                    seen: Long, cadence: Long, clock: () -> Long = android.os.SystemClock::elapsedRealtime): Boolean {
        val current = latest(expected.node, serial) ?: return false
        val now = clock()
        if (!report.owns || !advances(report.lastReadingMs, expected.sample) || !current.available ||
            !current.active || !current.commonEvidence || current.negativeSince != null ||
            current.confirmedGeneration != expected.recordedGeneration ||
            (expected.generation != 0L && expected.generation != current.confirmedGeneration) ||
            current.highestSample != expected.sample || expected.until - cadence != current.advancedAt ||
            seen <= current.advancedAt || seen > now || now >= expected.until || now - seen >= cadence) return false
        return note(expected.node, serial, report, elapsed = seen, strict = true, cadenceMs = cadence, commonStatus = true)
    }

    @Synchronized
    fun fresh(node: String, serial: String, afterElapsed: Long, baseline: Long, timeout: Long,
              nowElapsed: Long, generation: Long? = null, strict: Boolean = false,
              cadenceMs: Long = timeout): Boolean {
        val entry = latest(node, serial)?.takeIf { it.available } ?: return false
        fun valid(sample: Long, elapsed: Long, budget: Long) =
            sample > baseline && elapsed >= afterElapsed && nowElapsed - elapsed in 0L..budget
        if (strict) {
            if (!entry.active || entry.negativeSince != null || entry.highestSample <= baseline ||
                entry.advancedAt < afterElapsed || nowElapsed - entry.advancedAt !in 0L until cadenceMs) return false
            return generation == null || entry.bound?.let { it.generation == generation &&
                it.sample > baseline && it.elapsed >= afterElapsed } == true
        }
        val report = entry.raw?.takeIf { it.hasReadingProof } ?: return false
        if (generation == null) return valid(report.lastReadingMs, entry.rawElapsed, timeout)
        return entry.bound?.let { it.generation == generation && valid(it.sample, it.elapsed, timeout) } == true
    }

    @Synchronized
    fun confirmed(node: String, serial: String, generation: Long): Boolean =
        latest(node, serial)?.confirmedGeneration == generation

    @Synchronized
    fun current(node: String, serial: String, generation: Long): Boolean =
        latest(node, serial)?.let { it.confirmedGeneration == generation && it.available } == true

    /** A fallback retires current availability but preserves generation
     * authorization and the sample watermark. */
    @Synchronized
    fun awaitNextReport(node: String, serial: String, generation: Long, peerGone: Boolean,
                        now: Long, timeout: Long, strict: Boolean = false,
                        elapsed: Long = android.os.SystemClock.elapsedRealtime(), cadenceMs: Long = timeout): Boolean {
        val index = find(node, serial)
        val entry = entries.getOrNull(index)?.takeIf { it.confirmedGeneration == generation } ?: return true
        val keep = if (strict) {
            entry.negativeSince?.let { elapsed - it in 0L..timeout } == true ||
                (entry.active && elapsed - entry.advancedAt in 0L until cadenceMs)
        } else entry.raw?.let { now - it.receivedAtMs in 0L..timeout && (!it.owns || it.hasReadingProof) } == true
        if (entry.available && !peerGone && keep) return false
        put(index, entry.retired())
        return true
    }

    /** Only an established legacy wire peer could use ordinary status to end
     * Direct. Modern availability negatives never express user intent. */
    @Synchronized
    fun confirmedLegacyStandDown(node: String, serial: String, generation: Long, now: Long, graceMs: Long, timeout: Long): Boolean =
        latest(node, serial)?.let {
            it.available && it.confirmedGeneration == generation && it.legacyStatusCurrent && !it.commonEvidence && !it.commonStatusSeen &&
                it.raw?.let { raw -> !raw.owns && it.rawNegativeWall != null &&
                    now - raw.receivedAtMs in 0L..timeout && resolvePeerStandDownConfirmed(it.rawNegativeWall, now, graceMs) } == true
        } == true

    @Synchronized
    fun isCurrentRaw(node: String?, serial: String, report: SensorOwnershipPolicy.PeerReport): Boolean =
        latest(node, serial)?.raw === report

    /** Require a post-reconnect legacy status before using the old contract;
     * neither capability renegotiation nor discovery retires the receipt. */
    @Synchronized
    fun resetStatusSemantics(node: String) {
        entries.replaceAll { if (it.node == node) it.copy(commonStatusSeen = false, legacyStatusCurrent = false) else it }
    }

    /** Legacy route projection only. */
    @Synchronized
    fun get(node: String, serial: String, now: Long, graceMs: Long = 0L): SensorOwnershipPolicy.PeerReport? {
        val entry = latest(node, serial)?.takeIf { it.available } ?: return null
        val raw = entry.raw ?: return null
        return if (!raw.owns && graceMs > 0 && !resolvePeerStandDownConfirmed(entry.rawNegativeWall, now, graceMs))
            raw.copy(owns = true) else raw
    }

    @Synchronized fun watermark(node: String, serial: String): Long = latest(node, serial)?.highestSample ?: 0L

    private fun Entry.retired() = copy(available = false, active = false, provisional = false, negativeSince = null)

    @Synchronized fun retireClaims() { entries.replaceAll { it.retired() } }

    /** Manual Return forgets availability/binding, never a prior acceptance. */
    @Synchronized fun forget(serial: String) {
        entries.replaceAll {
            if (SensorIdentity.matches(it.serial, serial)) it.retired().copy(raw = null, rawNegativeSince = null,
                rawNegativeWall = null, bound = null, confirmedGeneration = null) else it
        }
    }

    @Synchronized fun clear() {
        entries.clear()
        commonSources.clear()
    }

    companion object {
        fun durationMs(minutes: Int) =
            (minutes.takeIf { it in 1..5 } ?: DirectAcquisitionBudget.UNKNOWN_MINUTES) * 60_000L + 60_000L
    }
}
