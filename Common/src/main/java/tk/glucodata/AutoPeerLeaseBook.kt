package tk.glucodata

/**
 * Auto follows the peer actually accepting samples, not its connectivity or an
 * indefinitely refreshed ownership heartbeat. The optional protocol capability
 * makes this safe with older peers that do not mark accepted live tails.
 */
internal class AutoPeerLeaseBook {
    data class Proof(val report: SensorOwnershipPolicy.PeerReport, val capable: Boolean, val remainingMs: Long)

    private data class Entry(
        val node: String?,
        val serial: String,
        val raw: SensorOwnershipPolicy.PeerReport?,
        val rawElapsed: Long,
        val rawNegativeSince: Long?,
        val highestSample: Long = 0L,
        val advancedAt: Long = 0L,
        val active: Boolean = false,
        val provisional: Boolean = false,
        val negativeSince: Long? = null,
    )

    private val entries = mutableListOf<Entry>()

    private fun find(node: String?, serial: String) = entries.indexOfFirst {
        it.node == node && SensorIdentity.matches(it.serial, serial)
    }

    private fun update(node: String?, serial: String, transform: (Entry) -> Entry): Boolean {
        val index = find(node, serial)
        val current = entries.getOrNull(index) ?: Entry(node, serial, null, 0L, null)
        val updated = transform(current)
        if (index >= 0) entries[index] = updated else entries.add(updated)
        return current != updated
    }

    @Synchronized
    fun noteReport(node: String?, serial: String, report: SensorOwnershipPolicy.PeerReport, elapsed: Long) =
        update(node, serial) { current ->
            val rawSince = resolvePeerStandDownStart(
                current.raw?.owns, report.owns, current.rawNegativeSince, elapsed,
            )
            val next = current.copy(raw = report, rawElapsed = elapsed, rawNegativeSince = rawSince)
            val sample = report.lastReadingMs / 1000L * 1000L
            when {
                // An older timestamped negative can be a reordered delivery
                // from before a new accepted source sample. A zero-sample
                // stand-down is valid after actual release clears its receipt.
                !report.owns && sample > 0L && sample < next.highestSample -> next
                !report.owns -> next.copy(
                    highestSample = maxOf(next.highestSample, sample),
                    // A repeated negative never restarts its grace; a negative
                    // from an unrelated node cannot modify this lane's proof.
                    negativeSince = if (next.active || next.provisional) next.negativeSince ?: elapsed else next.negativeSince,
                )
                sample > next.highestSample -> next.copy(highestSample = sample, advancedAt = elapsed,
                    active = true, provisional = false, negativeSince = null)
                sample == 0L && next.highestSample == 0L && next.negativeSince == null ->
                    next.copy(active = false, provisional = true, advancedAt = elapsed)
                // The same or older reading is not another acceptance. This
                // also prevents an older positive from undoing stand-down.
                else -> next
            }
        }

    @Synchronized
    fun noteLiveEnd(node: String, serial: String, sampleMs: Long, elapsed: Long) =
        update(node, serial) { current ->
            val sample = sampleMs / 1000L * 1000L
            if (sample <= current.highestSample) current
            else current.copy(highestSample = sample, advancedAt = elapsed, active = true,
                provisional = false, negativeSince = null)
        }

    @Synchronized
    fun proof(
        serial: String, nowMs: Long, elapsed: Long, cadenceMs: Long, legacyTimeout: Long,
        standDownGrace: Long, established: Boolean, capable: (String) -> Boolean,
    ): Proof? = entries.asSequence().filter { SensorIdentity.matches(it.serial, serial) }
        .mapNotNull { entry ->
            val advancing = entry.node?.let(capable) == true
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
            // Expose local receipt time to the common policy. Never use another
            // device's wall clock to decide how long the lease has been alive.
            Proof(SensorOwnershipPolicy.PeerReport(true, sample, nowMs - age), advancing,
                minOf(timeout - age, graceRemaining))
        }
        .maxWithOrNull(compareBy<Proof> { it.report.lastReadingMs }.thenBy { it.report.receivedAtMs })

    /** A confirmed transport loss cannot later restore a paused lane from the
     * cached pre-gap claim. Keep the high-water mark to reject stale repeats. */
    private fun Entry.retired() = copy(raw = null, rawNegativeSince = null, active = false,
        provisional = false, negativeSince = null)

    @Synchronized
    fun retireClaims() {
        entries.replaceAll { it.retired() }
    }

    /** Manual Return forgets availability, not the sample watermark. A
     * genuinely newer reading or a different sensor is still eligible. */
    @Synchronized
    fun retireLane(serial: String) {
        entries.replaceAll { if (SensorIdentity.matches(it.serial, serial)) it.retired() else it }
    }

    @Synchronized
    fun clear() { entries.clear() }

    companion object {
        // Use the driver's declared cadence (same validated 1..5 minute range
        // as Direct acquisition), one missed reading plus 60 seconds of slack.
        // An unknown cadence is conservatively treated as a five-minute lane.
        fun durationMs(minutes: Int) =
            (minutes.takeIf { it in 1..5 } ?: DirectAcquisitionBudget.UNKNOWN_MINUTES) * 60_000L + 60_000L
    }
}
