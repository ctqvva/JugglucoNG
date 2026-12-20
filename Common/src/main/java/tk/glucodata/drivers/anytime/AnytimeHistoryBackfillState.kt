package tk.glucodata.drivers.anytime

import tk.glucodata.drivers.VirtualGlucoseSensorBridge

internal class AnytimeHistoryCaughtUpCooldown(
    private val cooldownMs: Long,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var caughtUpNextRequestId: Int = -1
    private var caughtUpAtMs: Long = 0L

    @Synchronized
    fun markCaughtUp(nextRequestId: Int) {
        caughtUpNextRequestId = nextRequestId.coerceAtLeast(0)
        caughtUpAtMs = nowMs()
    }

    @Synchronized
    fun clearIfNewerData(glucoseId: Int) {
        val caughtUpNext = caughtUpNextRequestId
        if (caughtUpNext >= 0 && glucoseId >= caughtUpNext) {
            clear()
        }
    }

    @Synchronized
    fun clear() {
        caughtUpNextRequestId = -1
        caughtUpAtMs = 0L
    }

    @Synchronized
    fun shouldSuppressBackfill(
        startId: Int,
        stopBeforeId: Int,
        reason: String,
        lastGlucoseId: Int,
    ): Boolean {
        if (reason.startsWith("user-requested")) return false
        val caughtUpNext = caughtUpNextRequestId
        if (caughtUpNext < 0 || stopBeforeId != Int.MAX_VALUE) return false
        if (startId < caughtUpNext) return false
        if (lastGlucoseId >= caughtUpNext) return false
        val elapsed = nowMs() - caughtUpAtMs
        return elapsed in 0 until cooldownMs
    }
}

internal fun sanitizeRestoredGlucoseId(
    persistedLastId: Int,
    cachedRawMaxId: Int,
    rollbackThreshold: Int,
): Int {
    if (persistedLastId < 0) return persistedLastId
    if (cachedRawMaxId < 0) return persistedLastId
    return if (liveIdLooksRolledBack(
            liveId = cachedRawMaxId,
            previousMaxId = persistedLastId,
            rollbackThreshold = rollbackThreshold,
        )
    ) {
        cachedRawMaxId
    } else {
        persistedLastId
    }
}

internal fun liveIdLooksRolledBack(
    liveId: Int,
    previousMaxId: Int,
    rollbackThreshold: Int,
): Boolean =
    liveId >= 0 &&
            previousMaxId >= 0 &&
            liveId + rollbackThreshold.coerceAtLeast(0) < previousMaxId

/**
 * Whether a live id should move the timeline anchor.
 *
 * The anchor is ours alone -- the transmitter sends an id, never a time -- and we turn one
 * into the other with `start = arrival - id * interval`. While ids advance each cadence the
 * two move together and the start holds still. Once a sensor stops advancing, as a CT5 does
 * after INFO_COMPLETE_END, `arrival` keeps moving while `id` does not, so re-anchoring on
 * every repeat walks the stored start forward for as long as the sensor keeps transmitting.
 * That is what dated a block of pulled history to the wrong evening.
 *
 * Keyed on the previous highest id, which a genuine restart resets to -1, so a re-activation
 * anchors from its own first id exactly as before.
 */
internal fun shouldReanchorTimeline(
    liveId: Int,
    previousMaxId: Int,
    haveTimelineStart: Boolean,
): Boolean = liveId >= 0 && (!haveTimelineStart || liveId > previousMaxId)

/**
 * The timeline anchor to start a process with.
 *
 * [shouldReanchorTimeline] treats a missing anchor as "bootstrap, take whatever the
 * first live id says". That is right for a new sensor and wrong after a restart: the
 * anchor used to live only in memory, so every process start re-anchored on the first
 * push, and a transmitter repeating an id it had already sent walked the stored sensor
 * start forward by however long the app had been down.
 *
 * The sensor start is the fallback for installs that predate the persisted anchor, and
 * only when an id has been seen before — without one there is nothing the anchor could
 * have been derived from.
 */
internal fun restoredTimelineStartMs(
    persistedTimelineStartMs: Long,
    persistedSensorStartMs: Long,
    persistedLastGlucoseId: Int,
): Long = when {
    persistedTimelineStartMs > 0L -> persistedTimelineStartMs
    persistedSensorStartMs > 0L && persistedLastGlucoseId >= 0 -> persistedSensorStartMs
    else -> 0L
}

/**
 * Legacy families use the profile record count as a hard history boundary.
 * CT5 does not: live ids can continue beyond the vendor's nominal 7695-record
 * horizon, and a finite CT5 repair is already bounded by its live id.
 */
internal fun shouldStopAtProfileHistoryEnd(
    family: AnytimeConstants.Family,
    nextId: Int,
    profileEndNumber: Int,
): Boolean =
    family != AnytimeConstants.Family.CT5 &&
        profileEndNumber > 0 &&
        nextId >= profileEndNumber

internal data class AnytimePendingHistoryRoomImport(
    val glucoseId: Int,
    val source: AnytimeAlgorithm.Source,
    val priority: Int,
    val rawMgdl: Float,
    val temperatureC: Float,
    val reading: VirtualGlucoseSensorBridge.Reading,
)

internal class AnytimeHistoryRoomImportBuffer {
    private val pending = LinkedHashMap<Int, AnytimePendingHistoryRoomImport>()
    private val seenPriorities = HashMap<Int, Int>()

    @Synchronized
    fun queue(sampleMs: Long, result: AnytimeAlgorithm.Result): Boolean {
        val raw = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl
        val priority = sourcePriority(result.source)
        return queueInternal(
            sampleMs = sampleMs,
            glucoseId = result.glucoseId,
            source = result.source,
            priority = priority,
            glucoseMgdl = result.mgdl,
            rawMgdl = raw,
            temperatureC = result.temperatureC,
        )
    }

    @Synchronized
    fun queueRawOnly(sampleMs: Long, result: AnytimeAlgorithm.Result): Boolean {
        val raw = if (result.rawMgdl.isNaN()) result.mgdl else result.rawMgdl
        if (!raw.isFinite() || raw <= 0f) return false
        return queueInternal(
            sampleMs = sampleMs,
            glucoseId = result.glucoseId,
            source = result.source,
            priority = RAW_ONLY_PRIORITY,
            glucoseMgdl = Float.NaN,
            rawMgdl = raw,
            temperatureC = result.temperatureC,
        )
    }

    private fun queueInternal(
        sampleMs: Long,
        glucoseId: Int,
        source: AnytimeAlgorithm.Source,
        priority: Int,
        glucoseMgdl: Float,
        rawMgdl: Float,
        temperatureC: Float,
    ): Boolean {
        val seenPriority = seenPriorities[glucoseId]
        val pendingPriority = pending[glucoseId]?.priority
        val bestKnownPriority = maxOf(seenPriority ?: NO_PRIORITY, pendingPriority ?: NO_PRIORITY)
        if (bestKnownPriority >= priority) return false

        pending[glucoseId] = AnytimePendingHistoryRoomImport(
            glucoseId = glucoseId,
            source = source,
            priority = priority,
            rawMgdl = rawMgdl,
            temperatureC = temperatureC,
            reading = VirtualGlucoseSensorBridge.Reading(
                timestampMs = sampleMs,
                glucoseMgdl = glucoseMgdl,
                rawMgdl = rawMgdl,
            ),
        )
        return true
    }

    @Synchronized
    fun clear() {
        pending.clear()
        seenPriorities.clear()
    }

    @Synchronized
    fun drain(): List<AnytimePendingHistoryRoomImport> {
        if (pending.isEmpty()) return emptyList()
        return pending.values.toList().also {
            pending.clear()
        }
    }

    @Synchronized
    fun markImported(imports: List<AnytimePendingHistoryRoomImport>) {
        imports.forEach { item ->
            val previousPriority = seenPriorities[item.glucoseId] ?: 0
            if (item.priority > previousPriority) {
                seenPriorities[item.glucoseId] = item.priority
            }
        }
    }

    private fun sourcePriority(source: AnytimeAlgorithm.Source): Int = when (source) {
        AnytimeAlgorithm.Source.NATIVE -> 3
        AnytimeAlgorithm.Source.NATIVE_PORT -> 3
        AnytimeAlgorithm.Source.MODEL -> 2
        AnytimeAlgorithm.Source.LINEAR -> 1
    }

    private companion object {
        private const val NO_PRIORITY = -1
        private const val RAW_ONLY_PRIORITY = 0
    }
}

// ---- CT5-specific history state ----
//
// CT5 Auto glucose is computed by the transmitter, so CT5 history exists only to
// fill real gaps in the stored series. It has nothing to do with the contiguous
// raw prefix that the CT3/CT4 vendor JNI algorithm needs, and must never trigger
// a 0..current replay just because `rawAlgorithmWindow` is empty.

/**
 * Tag carried by history write frames.
 *
 * Built and matched through these helpers on purpose: the tag once gained a
 * `,count=N` suffix while the guards still tested `startsWith("pullGlucose(backfill)")`,
 * so a failed history write stopped being recognised as optional and tore down a
 * healthy GATT instead. Keep construction and matching in one place.
 */
internal const val ANYTIME_BACKFILL_WRITE_TAG_PREFIX = "pullGlucose(backfill"

internal fun anytimeBackfillWriteTag(count: Int): String = "pullGlucose(backfill,count=$count)"

internal fun isAnytimeBackfillWriteTag(tag: String): Boolean =
    tag.startsWith(ANYTIME_BACKFILL_WRITE_TAG_PREFIX)

/**
 * True when a CT5 history request may go out: the streaming session has held
 * together long enough to be worth risking an optional write on, and the single
 * GATT write slot is free.
 */
internal fun isCt5HistoryLinkSettled(
    streamingSinceMs: Long,
    nowMs: Long,
    settleMs: Long,
    writeInFlight: Boolean,
): Boolean {
    if (writeInFlight) return false
    if (streamingSinceMs <= 0L) return false
    return nowMs - streamingSinceMs >= settleMs
}

/** Inclusive-start / exclusive-end glucose id range. */
internal data class AnytimeIdRange(val fromId: Int, val stopBeforeId: Int) {
    val count: Int get() = (stopBeforeId - fromId).coerceAtLeast(0)
    val isEmpty: Boolean get() = count <= 0

    override fun toString(): String =
        if (isEmpty) "<empty>" else "$fromId..${stopBeforeId - 1}"
}

/**
 * Missing ids between the newest record we hold and a newly arrived live id.
 * Returns null when nothing is missing (the live id is the expected next one, a
 * repeat, or older).
 *
 * Family-neutral: every Anytime generation advances one id per reading, so a
 * hole is only ever visible as a jump in the live id. CT-14 needs this as much as
 * CT5 does — the 2026-10-27 trace went 1946 -> 1956 after a 30-minute freeze and
 * nothing asked for 1947..1955, because reconnect backfill starts at
 * lastGlucoseId + 1 and the transmitter calls that "caught up".
 *
 *   last stored/live = 288, next live = 291  ->  289..290
 *
 * `maxRecords` caps one repair so a very long outage cannot turn a reconnect
 * into a full-session replay; the newest part of the gap wins, and anything
 * older than the cap simply stays a gap.
 */
internal fun anytimeReconnectGap(
    highestKnownId: Int,
    liveId: Int,
    maxRecords: Int,
): AnytimeIdRange? {
    if (highestKnownId < 0 || liveId <= 0) return null
    if (liveId <= highestKnownId + 1) return null
    val stopBeforeId = liveId
    val fromId = maxOf(highestKnownId + 1, stopBeforeId - maxRecords.coerceAtLeast(1))
    val range = AnytimeIdRange(fromId, stopBeforeId)
    return range.takeUnless { it.isEmpty }
}

/** CT5 spelling of [anytimeReconnectGap], kept for the call sites that predate it. */
internal fun ct5ReconnectGap(
    highestKnownId: Int,
    liveId: Int,
    maxRecords: Int,
): AnytimeIdRange? = anytimeReconnectGap(highestKnownId, liveId, maxRecords)

/**
 * Reconnect catch-up before a new live push has established the newest id.
 *
 * A clock estimate ahead of every observed record names an already-due id,
 * whose push may have been missed during the outage. Include that id: unlike
 * [ct5ReconnectGap]'s liveId, it has not just arrived on the live path. Keep the
 * exclusive boundary when the estimate is backed by an observed current frame
 * (including a repeated final id or a frame carrying no glucose).
 */
internal fun ct5ReconnectCatchupGap(
    highestKnownId: Int,
    lastObservedId: Int,
    expectedCurrentId: Int,
    maxRecords: Int,
): AnytimeIdRange? {
    if (expectedCurrentId < 0 || expectedCurrentId == Int.MAX_VALUE) return null
    val stopBeforeId = if (expectedCurrentId > lastObservedId) expectedCurrentId + 1 else expectedCurrentId
    return ct5ReconnectGap(highestKnownId, stopBeforeId, maxRecords)
}

/**
 * What a finished gap pass still owes.
 *
 * A live id that jumps again during the pass widens the pending envelope past
 * the range the pass was started with. `100 -> 103` repaired, `103 -> 105`
 * arriving mid-pass, and 104 was never requested: clearing the envelope on
 * completion would drop it. Returns null when the pass covered everything that
 * is still owed.
 */
internal fun gapRemainder(
    runStopBeforeId: Int,
    reachedId: Int,
    pendingFromId: Int,
    pendingStopBeforeId: Int,
): AnytimeIdRange? {
    if (pendingFromId < 0 || pendingStopBeforeId <= pendingFromId) return null
    val fromId = maxOf(pendingFromId, runStopBeforeId, reachedId)
    if (fromId >= pendingStopBeforeId) return null
    return AnytimeIdRange(fromId, pendingStopBeforeId)
}

/** True when a running pass already asks for every id in `[fromId, stopBeforeId)`. */
internal fun backfillCoversRange(
    nextRequestId: Int,
    stopBeforeId: Int,
    fromId: Int,
    gapStopBeforeId: Int,
): Boolean = nextRequestId <= fromId && stopBeforeId >= gapStopBeforeId

/**
 * Bounded CT2/CT-14 pulls (`ct2-gap`, manual `user-requested`) ask for ids
 * already known to lie behind a received live push. A `0x47` id=`0xFFFF`
 * sentinel for one id therefore does not prove that newer ids before
 * [stopBeforeId] are absent, whereas an unbounded forward pull must still stop.
 */
internal fun shouldAdvancePastCt2EndOfHistory(
    isCt2: Boolean,
    stopBeforeId: Int,
): Boolean = isCt2 && stopBeforeId != Int.MAX_VALUE

internal enum class Ct2EndOfHistoryAction {
    /** Advance past the requested id and continue the bounded pull. */
    ADVANCE,
    /** Pause and remember the pull until the next GATT session because a timeout made answers ambiguous. */
    PAUSE_AMBIGUOUS,
    /** Ignore a late sentinel that arrived after a timeout already released the pull slot. */
    IGNORE_LATE,
    /** Use the legacy unbounded or non-CT2 empty-response stop path. */
    FALL_THROUGH_EMPTY,
}

/**
 * Decide how to handle a `0x47 id=0xFFFF` sentinel on CT2. Because the sentinel
 * does not echo the requested id, once any CT2 pull times out on the current
 * GATT session, a later sentinel cannot be attributed safely to the current id.
 */
internal fun ct2EndOfHistoryAction(
    isCt2: Boolean,
    push: Boolean,
    backfillActive: Boolean,
    pullInFlight: Boolean,
    pullStartId: Int,
    stopBeforeId: Int,
    sentinelAnswerAmbiguous: Boolean,
): Ct2EndOfHistoryAction {
    if (push || !backfillActive || !isCt2) return Ct2EndOfHistoryAction.FALL_THROUGH_EMPTY
    if (!pullInFlight) return Ct2EndOfHistoryAction.IGNORE_LATE
    if (pullStartId < 0 || stopBeforeId == Int.MAX_VALUE) {
        return Ct2EndOfHistoryAction.FALL_THROUGH_EMPTY
    }
    return if (sentinelAnswerAmbiguous) {
        Ct2EndOfHistoryAction.PAUSE_AMBIGUOUS
    } else {
        Ct2EndOfHistoryAction.ADVANCE
    }
}

/** True when a reconnect should resume an unfinished CT2 manual backfill cursor. */
internal fun shouldResumeCt2ManualBackfill(
    isCt2: Boolean,
    interruptedFromId: Int,
    manualNextStopBefore: Int,
): Boolean = isCt2 && interruptedFromId < 0 && manualNextStopBefore > 0

/**
 * True when a non-push CT2 `0x47` record matches the currently in-flight pull
 * request. A late duplicate reply for an earlier id may still be imported, but
 * must not release the active pull slot, advance `historyLastPulledId`, or
 * double-count progress across chunk boundaries.
 */
internal fun isCt2PullRecordForActiveRequest(
    isCt2: Boolean,
    backfillActive: Boolean,
    pullInFlight: Boolean,
    pullStartId: Int,
    recordId: Int,
): Boolean {
    if (!isCt2 || !backfillActive) return true
    return pullInFlight && pullStartId >= 0 && recordId == pullStartId
}

internal enum class Ct2ManualBackfillContinuation {
    /** Active chunk completed; start the next older chunk (or finish if none remain). */
    START_NEXT_CHUNK,
    /** Disconnected or aborted before finishing the chunk; preserve state and stop for now. */
    PRESERVE_AND_STOP,
    /** Manager stopped or hit the sentinel cap; clear manual state and stop. */
    CLEAR_AND_STOP,
}

/** Decide whether a finishing CT2 manual chunk should advance, pause, or clear. */
internal fun ct2ManualBackfillContinuation(
    stopped: Boolean,
    streaming: Boolean,
    rangeCompleted: Boolean,
    hitSentinelCap: Boolean,
): Ct2ManualBackfillContinuation = when {
    stopped || hitSentinelCap -> Ct2ManualBackfillContinuation.CLEAR_AND_STOP
    !streaming || !rangeCompleted -> Ct2ManualBackfillContinuation.PRESERVE_AND_STOP
    else -> Ct2ManualBackfillContinuation.START_NEXT_CHUNK
}

/** True when automatic CT2 gap repair is allowed to start on the current session. */
internal fun shouldStartCt2GapRepair(
    isCt2: Boolean,
    streaming: Boolean,
    pausedForSession: Boolean,
    fromId: Int,
    stopBeforeId: Int,
): Boolean = isCt2 && streaming && !pausedForSession && fromId >= 0 && stopBeforeId > fromId

/**
 * Next ascending CT2 manual-backfill chunk within `[0, stopBeforeId)`, choosing
 * the newest contiguous missing run first (capped to [maxRecords]) so a recent
 * outage is checked before old unservable holes such as id 5.
 *
 * Reuses [ct5NewestMissingRange] so each emitted `0x55` chunk still walks
 * strictly ascending, matching captured CT-14 traffic.
 */
internal fun nextCt2ManualBackfillChunk(
    stopBeforeId: Int,
    cachedIds: Set<Int>,
    maxRecords: Int,
): AnytimeIdRange? = ct5NewestMissingRange(
    pendingFromId = 0,
    pendingStopBeforeId = stopBeforeId,
    cachedIds = cachedIds,
    maxRecords = maxRecords,
)

/** Count missing glucose ids inside `[fromId, stopBeforeId)`. */
internal fun countMissingIds(
    fromId: Int,
    stopBeforeId: Int,
    cachedIds: Set<Int>,
): Int {
    if (fromId < 0 || stopBeforeId <= fromId) return 0
    var missing = 0
    for (id in fromId until stopBeforeId) {
        if (id !in cachedIds) missing++
    }
    return missing
}

/**
 * What is still owed from a persisted gap.
 *
 * Only ids **inside** the range count as progress. This is the whole point:
 * a newer live id says nothing about whether the hole was filled. Measuring
 * progress with the global "highest id seen" watermark silently discarded every
 * gap the instant the next 3-minute push arrived — a hole was detected, recorded,
 * held for the settle window, and then dropped without ever being requested.
 *
 * @param highestImportedInRange highest id imported that lies inside the gap,
 *        or -1 when none of it has been filled yet.
 */
internal fun ct5RemainingGap(
    pendingFromId: Int,
    pendingStopBeforeId: Int,
    highestImportedInRange: Int,
): AnytimeIdRange? {
    if (pendingFromId < 0 || pendingStopBeforeId <= pendingFromId) return null
    val resumeFrom = if (highestImportedInRange in pendingFromId until pendingStopBeforeId) {
        highestImportedInRange + 1
    } else {
        pendingFromId
    }
    if (resumeFrom >= pendingStopBeforeId) return null
    return AnytimeIdRange(resumeFrom, pendingStopBeforeId)
}

/**
 * Shrink an outstanding gap as batches land, so a second interruption resumes
 * mid-range instead of restarting the repair. Ids outside the gap are ignored.
 */
internal fun ct5GapAfterBatch(
    pendingFromId: Int,
    pendingStopBeforeId: Int,
    maxImportedId: Int,
): AnytimeIdRange? = ct5RemainingGap(pendingFromId, pendingStopBeforeId, maxImportedId)

/**
 * Merge a newly found gap into the outstanding one. Ranges are merged rather than
 * queued, so a flaky stretch cannot grow an unbounded backlog; `maxRecords` keeps
 * the merged range from turning into a session replay.
 */
internal fun ct5MergeGap(
    currentFromId: Int,
    currentStopBeforeId: Int,
    newFromId: Int,
    newStopBeforeId: Int,
    maxRecords: Int,
): AnytimeIdRange? {
    if (newFromId < 0 || newStopBeforeId <= newFromId) {
        return if (currentFromId < 0 || currentStopBeforeId <= currentFromId) {
            null
        } else {
            AnytimeIdRange(currentFromId, currentStopBeforeId)
        }
    }
    val hasCurrent = currentFromId >= 0 && currentStopBeforeId > currentFromId
    val from = if (hasCurrent) minOf(currentFromId, newFromId) else newFromId
    val stopBefore = if (hasCurrent) maxOf(currentStopBeforeId, newStopBeforeId) else newStopBeforeId
    val capped = maxOf(from, stopBefore - maxRecords.coerceAtLeast(1))
    if (capped >= stopBefore) return null
    return AnytimeIdRange(capped, stopBefore)
}

/** Smallest envelope that still contains every actually missing id. */
internal fun ct5MissingEnvelope(
    pendingFromId: Int,
    pendingStopBeforeId: Int,
    cachedIds: Set<Int>,
): AnytimeIdRange? {
    if (pendingFromId < 0 || pendingStopBeforeId <= pendingFromId) return null
    var firstMissing = -1
    var lastMissing = -1
    for (id in pendingFromId until pendingStopBeforeId) {
        if (id !in cachedIds) {
            if (firstMissing < 0) firstMissing = id
            lastMissing = id
        }
    }
    if (firstMissing < 0) return null
    return AnytimeIdRange(firstMissing, lastMissing + 1)
}

/**
 * Newest contiguous missing run inside a persisted gap envelope.
 *
 * A flaky CT5 can miss one reading every few pushes. Treating those sparse holes
 * as one continuous range made an old timeout block every fresh repair. Work
 * backwards so the live edge is repaired first, while the envelope still keeps
 * the older holes durable for later passes.
 */
internal fun ct5NewestMissingRange(
    pendingFromId: Int,
    pendingStopBeforeId: Int,
    cachedIds: Set<Int>,
    maxRecords: Int,
): AnytimeIdRange? {
    if (pendingFromId < 0 || pendingStopBeforeId <= pendingFromId) return null
    var endInclusive = pendingStopBeforeId - 1
    while (endInclusive >= pendingFromId && endInclusive in cachedIds) endInclusive--
    if (endInclusive < pendingFromId) return null

    val oldestAllowed = maxOf(pendingFromId, endInclusive - maxRecords.coerceAtLeast(1) + 1)
    var start = endInclusive
    while (start > oldestAllowed && start - 1 !in cachedIds) start--
    return AnytimeIdRange(start, endInclusive + 1)
}

/**
 * True when a shared loss-of-signal alarm should be ignored because the current
 * streaming session is too young to have received its next scheduled push.
 *
 * The alarm is armed from the previous reading's timestamp, so after a recovery
 * it can fire against a link that is working perfectly and has simply not
 * reached the sensor's next 3-minute slot.
 */
internal fun shouldDeferLossOfSignalReconnect(
    streamingSinceMs: Long,
    nowMs: Long,
    graceMs: Long,
): Boolean = isWithinWindow(streamingSinceMs, nowMs, graceMs)

/**
 * True when the sensor has been heard from inside [withinMs].
 *
 * The shared alarm is armed from the last *reading*, so a sensor pushing on cadence
 * without producing glucose — a terminated CT5 does this for days — reads to it as
 * silence, and it tears down a working link. A decoded push is proof the link works
 * whether or not it carried a reading.
 */
internal fun hasRecentSensorData(
    lastSensorDataAtMs: Long,
    nowMs: Long,
    withinMs: Long,
): Boolean = isWithinWindow(lastSensorDataAtMs, nowMs, withinMs)

private fun isWithinWindow(sinceMs: Long, nowMs: Long, windowMs: Long): Boolean {
    if (sinceMs <= 0L) return false
    return (nowMs - sinceMs) in 0 until windowMs
}

/**
 * Per-GATT-session health of the CT5 0x37 pull.
 *
 * A history timeout is transient. The 2026-08-17 hardware trace timed out on the
 * `60..74` request three seconds before the connection itself died with GATT
 * status 147 — the pull did not become unsupported at id 60, the link was going
 * away. So timeouts get bounded retries within a connection and the whole thing
 * resets on the next successful GATT session; nothing is ever disabled for the
 * lifetime of the manager or the process.
 */
internal class AnytimeCt5HistoryHealth(
    private val maxTimeoutsPerConnection: Int,
    private val retryBackoffMs: Long,
) {
    private var timeoutsThisConnection: Int = 0
    private var pausedThisConnection: Boolean = false

    @Synchronized
    fun onGattSessionStarted() {
        timeoutsThisConnection = 0
        pausedThisConnection = false
    }

    /** Any successful series response proves the pull path still works. */
    @Synchronized
    fun onSeriesReceived() {
        timeoutsThisConnection = 0
    }

    @Synchronized
    fun isPausedForThisConnection(): Boolean = pausedThisConnection

    @Synchronized
    fun pauseForThisConnection() {
        pausedThisConnection = true
    }

    @Synchronized
    fun timeoutCount(): Int = timeoutsThisConnection

    /**
     * @return backoff before the next attempt, or null when this connection has
     *         used up its retries and history should wait for a new GATT session.
     */
    @Synchronized
    fun onTimeout(): Long? {
        timeoutsThisConnection++
        if (timeoutsThisConnection >= maxTimeoutsPerConnection) {
            pausedThisConnection = true
            return null
        }
        return retryBackoffMs * timeoutsThisConnection
    }
}

/**
 * One-line accounting for a CT5 history batch, so a repair logs
 * "CT5 history 289..290 received: 0 existing, 2 inserted, 0 warm-up" instead of
 * one line per already-present point.
 */
internal class AnytimeCt5HistoryBatchTally {
    var inserted: Int = 0
        private set
    var existing: Int = 0
        private set
    var warmup: Int = 0
        private set
    var liveRace: Int = 0
        private set

    fun countInserted() { inserted++ }
    fun countExisting() { existing++ }
    fun countWarmup() { warmup++ }
    fun countLiveRace() { liveRace++ }

    val total: Int get() = inserted + existing + warmup + liveRace

    fun describe(firstId: Int, lastId: Int): String = buildString {
        append("CT5 history ").append(firstId).append("..").append(lastId)
        append(" received: ").append(existing).append(" existing, ")
        append(inserted).append(" inserted, ")
        append(warmup).append(" warm-up/no-glucose")
        if (liveRace > 0) append(", ").append(liveRace).append(" superseded by live")
    }
}

internal data class AnytimeCt5GapFailureSnapshot(
    val fromId: Int,
    val stopBeforeId: Int,
    val failures: Int,
)

/**
 * Bounds automatic repair of a range the transmitter repeatedly cannot serve.
 * One failure is recorded only after a GATT session exhausts its own retries.
 */
internal class AnytimeCt5GapFailureTracker(
    private val maxFailedSessions: Int,
    restored: AnytimeCt5GapFailureSnapshot? = null,
) {
    private var snapshot: AnytimeCt5GapFailureSnapshot? = restored

    @Synchronized
    fun onFailedSession(range: AnytimeIdRange): AnytimeIdRange? {
        val previous = snapshot
        val failures = if (previous?.fromId == range.fromId && previous.stopBeforeId == range.stopBeforeId) {
            previous.failures + 1
        } else {
            1
        }
        snapshot = AnytimeCt5GapFailureSnapshot(range.fromId, range.stopBeforeId, failures)
        if (failures < maxFailedSessions.coerceAtLeast(1)) return null
        snapshot = null
        return range
    }

    @Synchronized
    fun onProgress(receivedIds: Collection<Int>) {
        val current = snapshot ?: return
        if (receivedIds.any { it in current.fromId until current.stopBeforeId }) snapshot = null
    }

    @Synchronized fun clear() {
        snapshot = null
    }

    @Synchronized fun snapshot(): AnytimeCt5GapFailureSnapshot? = snapshot
}

/** A response releases only the request it actually answers; live pushes are unsolicited. */
internal fun anytimeResponseMatchesRequest(requestOpcode: Byte, responseOpcode: Byte): Boolean =
    when (requestOpcode) {
        AnytimeConstants.TX_SET_DATE, 0x04.toByte() ->
            responseOpcode == AnytimeConstants.RX_SET_DATE_ACK_A ||
                    responseOpcode == AnytimeConstants.RX_SET_DATE_ACK_B
        // CT2 pull answers 0x55 with a different opcode (0x47). Without this the
        // protocol response slot never cleared on a pull response, so the write
        // queue stalled until the 8s history-pull timeout cleared it on every record.
        AnytimeConstants.TX_CT2_PULL_GLUCOSE ->
            responseOpcode == AnytimeConstants.RX_CT2_PULL_RESPONSE
        else -> requestOpcode == responseOpcode
    }

internal enum class AnytimeGattWritePriority {
    LIVE_ACK,
    CONTROL,
    GAP_HISTORY,
    BULK_HISTORY,
}

internal fun anytimeGattWritePriority(tag: String, historyReason: String): AnytimeGattWritePriority = when {
    tag == "ct5-pushAck" -> AnytimeGattWritePriority.LIVE_ACK
    !isAnytimeBackfillWriteTag(tag) -> AnytimeGattWritePriority.CONTROL
    historyReason.startsWith("ct5-gap") || historyReason.startsWith("ct5-reconnect-catchup") ->
        AnytimeGattWritePriority.GAP_HISTORY
    else -> AnytimeGattWritePriority.BULK_HISTORY
}
