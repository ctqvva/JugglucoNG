package tk.glucodata

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class SensorHandoffUiState {
    NONE,
    HANDING_TO_WATCH,
    STREAMING_FROM_WATCH,
}

/** A saved callback can survive a stand-down racing the UI read; never treat
 * that receipt as a successful fallback once the local ownership gate closed.
 */
internal fun hasConfirmedPhoneFallback(
    localOwner: Boolean,
    sampleTimeMs: Long?,
    receivedAtMs: Long?,
    nowMs: Long,
    freshForMs: Long,
): Boolean = localOwner && sampleTimeMs != null && sampleTimeMs > 0L && receivedAtMs != null &&
    nowMs - receivedAtMs in 0L..freshForMs && nowMs - sampleTimeMs in -15_000L..freshForMs

/** Legacy native netinfo reports 1 only for a recent, confirmed direct route on this node. */
internal fun shouldRestorePhoneCompanionRadio(previouslyEnabled: Boolean, recentNativeRoute: Int): Boolean =
    previouslyEnabled || recentNativeRoute == 1

internal fun resolveSensorHandoffUiState(
    companionEnabled: Boolean,
    releasedLocally: Boolean,
    peerOwns: Boolean,
    peerReportFresh: Boolean,
    peerHasReading: Boolean,
): SensorHandoffUiState = when {
    !companionEnabled -> SensorHandoffUiState.NONE
    !releasedLocally -> SensorHandoffUiState.NONE
    peerOwns && peerReportFresh && peerHasReading -> SensorHandoffUiState.STREAMING_FROM_WATCH
    else -> SensorHandoffUiState.HANDING_TO_WATCH
}

/** Every lane of the acknowledged global Direct set prefers the watch;
 * no per-lane fallback lease may veto it. Auto still governs unassigned lanes. */
internal fun globalSetWatchIntent(ordinary: SensorOwnershipPolicy.Intent, autoEnabled: Boolean): SensorOwnershipPolicy.Intent =
    if (ordinary == SensorOwnershipPolicy.Intent.PREFER || autoEnabled)
        ordinary else SensorOwnershipPolicy.Intent.NEVER

internal fun resolveSensorOwnershipIntent(
    isWearable: Boolean,
    companionEnabled: Boolean,
    directRequested: Boolean,
    assignedToWatch: Boolean,
): SensorOwnershipPolicy.Intent = when {
    isWearable && directRequested -> SensorOwnershipPolicy.Intent.PREFER
    isWearable -> SensorOwnershipPolicy.Intent.TAKE
    companionEnabled && assignedToWatch -> SensorOwnershipPolicy.Intent.YIELD
    else -> SensorOwnershipPolicy.Intent.TAKE
}

/** Manual automatic handback temporarily prefers the phone for that lane;
 * an explicit assignment to the watch always takes precedence. */
internal fun phoneReturnIntent(ordinary: SensorOwnershipPolicy.Intent, untilMs: Long?, nowMs: Long): SensorOwnershipPolicy.Intent =
    if (ordinary == SensorOwnershipPolicy.Intent.TAKE && untilMs != null && untilMs > nowMs)
        SensorOwnershipPolicy.Intent.PREFER else ordinary

/**
 * Whether the other device should be treated as gone rather than merely quiet.
 *
 * Only automatic switching acts on this: it is the one mode where the peer
 * leaving has to be noticed within a minute rather than within the silence
 * timeout, because nobody is coming to press a button.
 *
 * @param undiscoverableForMs how long capability discovery has reported no peer,
 *   or a negative value while it is finding one.
 */
internal fun resolvePeerGone(
    autoSwitchEnabled: Boolean,
    undiscoverableForMs: Long,
    graceMs: Long,
): Boolean {
    if (!autoSwitchEnabled) return false
    // Discovery alone decides, and only after its grace. A send that did not
    // land used to count as the peer gone on the spot; a busy or dozing Data
    // Layer drops one without the peer going anywhere, and an empty capability
    // snapshot can be just as brief, so neither may skip the grace: acting early
    // pulled a device onto a sensor the peer was still reading.
    return undiscoverableForMs >= 0L && undiscoverableForMs >= graceMs
}

/** A failed explicit return remains distinct from ordinary standby until the
 * phone proves it accepted a new reading. Closing the yield window alone is
 * not enough: a connected phone with no new sample may still advertise owns. */
internal enum class WatchReturnPhase { WAITING, FALLBACK, COMPLETE }

internal fun watchReturnPhase(startMs: Long, nowMs: Long, windowMs: Long, peerGone: Boolean,
    peer: SensorOwnershipPolicy.PeerReport?, previousPeerSampleMs: Long?, alreadyFailed: Boolean = false): WatchReturnPhase = when {
    // Compare peer timestamps only, never the phone clock to the watch clock.
    !peerGone && peer?.owns == true && peer.receivedAtMs > startMs && previousPeerSampleMs != null &&
        peer.lastReadingMs > previousPeerSampleMs -> WatchReturnPhase.COMPLETE
    alreadyFailed || peerGone || nowMs - startMs !in 0 until windowMs -> WatchReturnPhase.FALLBACK
    else -> WatchReturnPhase.WAITING
}

/**
 * When the peer stopped owning a sensor it had owned, after a new report.
 *
 * A single owns=false announcement can be the peer's own reconnect taking a
 * moment rather than it actually letting go of the sensor: acting on it in the
 * same tick pulled a device that could not even reach the sensor into a
 * multi-minute connectGatt() storm over a blip the peer recovered from on its
 * own a few seconds later. So a peer that WAS reading gets a short grace before
 * its "I let go" is believed.
 *
 * Only a peer that was reading. An owns=false from a peer never seen owning the
 * sensor is the plain truth, and debouncing it as if it were a blip invented an
 * owner: two devices starting up idle each held the other's first "I don't have
 * it" as "I have it" for the window, and both stood down from a sensor neither
 * was reading.
 *
 * @param previousOwns what the peer said last time, or null if nothing yet.
 * @param currentFalseSinceMs the window already running, if any.
 * @return when the grace window started, or null when there is none.
 */
internal fun resolvePeerStandDownStart(
    previousOwns: Boolean?,
    reportOwns: Boolean,
    currentFalseSinceMs: Long?,
    nowMs: Long,
): Long? {
    if (reportOwns) return null
    if (previousOwns == true) return currentFalseSinceMs ?: nowMs
    return currentFalseSinceMs
}

/**
 * Whether the peer's owns=false is believed yet; see [resolvePeerStandDownStart].
 * With no grace window running there is nothing to wait for.
 */
internal fun resolvePeerStandDownConfirmed(
    falseSinceMs: Long?,
    nowMs: Long,
    confirmMs: Long,
): Boolean = falseSinceMs == null || nowMs - falseSinceMs >= confirmMs

/**
 * Whether this device can show that it is the one reading a sensor.
 *
 * "Has a GATT connection" was the whole test before, which was wrong both ways.
 * A Dexcom G7 connects for a few seconds per five-minute reading, so the phone
 * reading one announced "not mine" most of the time; every flip woke the watch,
 * and history the watch echoed back was accepted as if someone else were reading
 * it (#767). And a link that stayed up while delivering nothing kept the other
 * device off the sensor for as long as the link lasted.
 *
 * @param lastLocalReadingSeenAtMs this device's clock when a local driver last
 *   accepted a live reading, since the sensor was last released here; null when
 *   none has been. Synced or imported history never sets it.
 */
internal fun resolveLocalOwnershipProof(
    released: Boolean,
    gattConnected: Boolean,
    connectsPerReading: Boolean,
    lastLocalReadingSeenAtMs: Long?,
    nowMs: Long,
    perReadingFreshMs: Long,
    connectedStaleMs: Long,
): Boolean {
    if (released) return false
    val sinceReading = lastLocalReadingSeenAtMs?.let { nowMs - it }
    if (connectsPerReading) {
        // Hanging up between readings is normal; missing two of them is not.
        return sinceReading != null && sinceReading <= perReadingFreshMs
    }
    if (!gattConnected) return false
    // Connected but nothing accepted yet: pairing, warm-up, a new sensor. The
    // link is the only evidence there can be, and the other device could not
    // connect to a one-client sensor anyway.
    if (sinceReading == null) return true
    return sinceReading <= connectedStaleMs
}

/** An explicit watch preference is not an unlimited BLE acquisition attempt.
 * While the phone is reachable, give a failed acquisition a bounded phone-only
 * recovery period. Once the phone proves a reading, wait for a real stand-down
 * before retrying. An unreachable phone must never keep the watch paused. */
internal enum class DirectWatchPhase { ACQUIRING, OWNED, PHONE_FALLBACK }
internal data class DirectWatchLease(
    val phase: DirectWatchPhase,
    val startedAtMs: Long,
    val phoneSampleBaselineMs: Long,
    val phoneProved: Boolean = false,
    val lastPhoneAdvanceAtMs: Long? = null,
)

internal fun resolveDirectWatchLease(
    previous: DirectWatchLease?,
    nowMs: Long,
    windowMs: Long,
    peerAvailable: Boolean,
    peer: SensorOwnershipPolicy.PeerReport?,
    localHasReadingProof: Boolean,
    peerProofWindowMs: Long = 11L * 60_000L,
): DirectWatchLease {
    val peerSample = peer?.lastReadingMs?.coerceAtLeast(0L) ?: 0L
    if (localHasReadingProof) return DirectWatchLease(DirectWatchPhase.OWNED, nowMs, peerSample)
    fun acquiring() = DirectWatchLease(DirectWatchPhase.ACQUIRING, nowMs, peerSample)
    val existing = previous?.takeUnless { nowMs < it.startedAtMs } ?: return acquiring()
    if (!peerAvailable) return if (existing.phase != DirectWatchPhase.ACQUIRING) acquiring() else existing
    // A repeated pre-attempt phone sample is not evidence that the fallback
    // has worked. Compare only readings from the same peer, never its clock
    // against ours. Genuine progress after release keeps the phone's lane.
    val advancingPhoneProof = peer?.hasReadingProof == true &&
        peerSample > existing.phoneSampleBaselineMs && peer.receivedAtMs >= existing.startedAtMs
    // Once the watch loses previously proven ownership, the phone's completed
    // yield window is already spent. Give it the same exclusive recovery period
    // instead of starting another competing watch attempt.
    if (existing.phase == DirectWatchPhase.OWNED) {
        return DirectWatchLease(DirectWatchPhase.PHONE_FALLBACK, nowMs, peerSample)
    }
    return when (existing.phase) {
        DirectWatchPhase.ACQUIRING -> if (nowMs - existing.startedAtMs >= windowMs) {
            DirectWatchLease(DirectWatchPhase.PHONE_FALLBACK, nowMs,
                maxOf(existing.phoneSampleBaselineMs, peerSample), advancingPhoneProof,
                peer?.receivedAtMs?.takeIf { advancingPhoneProof })
        } else existing
        DirectWatchPhase.PHONE_FALLBACK -> when {
            advancingPhoneProof -> existing.copy(phoneProved = true, phoneSampleBaselineMs = peerSample,
                lastPhoneAdvanceAtMs = peer?.receivedAtMs)
            // Discovery can lag after the phone goes away. A silent report or
            // an endlessly repeated old sample must not keep the watch idle.
            existing.phoneProved && (peer == null || !peer.owns ||
                existing.lastPhoneAdvanceAtMs?.let { nowMs - it >= peerProofWindowMs } != false) -> acquiring()
            !existing.phoneProved && nowMs - existing.startedAtMs >= windowMs -> acquiring()
            else -> existing
        }
        DirectWatchPhase.OWNED -> acquiring()
    }
}

internal fun directWatchLeaseDeadline(lease: DirectWatchLease, windowMs: Long, peerProofWindowMs: Long): Long =
    when {
        lease.phase == DirectWatchPhase.OWNED -> 0L
        lease.phoneProved -> lease.lastPhoneAdvanceAtMs?.plus(peerProofWindowMs) ?: 0L
        else -> lease.startedAtMs + windowMs
    }

/** The state of one sensor's handover window; see [resolveYieldWindow]. */
internal data class SensorYieldWindow(
    /** When the current handover attempt began, or null to forget it. */
    val startedAtMs: Long?,
    /** Stay off the sensor until this time; 0 means read it. */
    val deadlineMs: Long,
    /** `%s` stands for the sensor. Null when nothing changed worth saying. */
    val logMessage: String? = null,
    val completed: Boolean = false,
)

/**
 * Until when this device stays off a sensor it has assigned to the peer.
 *
 * A sensor that serves one client at a time cannot be handed over any other
 * way: the peer can never get a reading — and so can never claim ownership —
 * while this device holds the connection. So the handover is a bounded window
 * of standing aside, retried periodically if the peer does not take it.
 *
 * [peerGone] short-circuits all of that. Yielding to a device that is not there
 * only loses readings, and it is what let an assigned-but-absent watch keep the
 * phone off its own sensor.
 */
internal fun resolveYieldWindow(
    intent: SensorOwnershipPolicy.Intent,
    peerOwns: Boolean,
    peerGone: Boolean,
    startedAtMs: Long?,
    nowMs: Long,
    windowMs: Long,
    retryIntervalMs: Long,
    completed: Boolean = false,
): SensorYieldWindow {
    if (intent != SensorOwnershipPolicy.Intent.YIELD || peerGone) {
        return SensorYieldWindow(startedAtMs = null, deadlineMs = 0L)
    }
    // The peer has it: no window needed, the normal rules apply. Record when
    // that was, rather than forgetting the handover happened — otherwise the
    // moment the peer loses the sensor looks like a fresh handover and opens
    // a new window, so a watch dropping its connection put the phone into a
    // blackout instead of straight back onto the sensor.
    if (peerOwns) return SensorYieldWindow(startedAtMs = nowMs, deadlineMs = 0L, completed = true)
    if (startedAtMs == null) {
        return SensorYieldWindow(
            startedAtMs = nowMs,
            deadlineMs = nowMs + windowMs,
            logMessage = "handing %s to the watch: standing down for ${windowMs / 1000}s",
        )
    }
    if (!completed && nowMs < startedAtMs + windowMs) {
        return SensorYieldWindow(startedAtMs = startedAtMs, deadlineMs = startedAtMs + windowMs)
    }
    if (nowMs >= startedAtMs + retryIntervalMs) {
        return SensorYieldWindow(
            startedAtMs = nowMs,
            deadlineMs = nowMs + windowMs,
            logMessage = "offering %s to the watch again",
        )
    }
    // Window spent and the peer did not take it: read it ourselves again.
    return SensorYieldWindow(startedAtMs = startedAtMs, deadlineMs = 0L, completed = completed)
}

/**
 * Keeps exactly one device reading each sensor, and hands it over when that
 * device stops being able to.
 *
 * Both ends run this. Each announces, once a minute and whenever something
 * changes, whether it currently holds a sensor and how recent its newest reading
 * is; each then applies [SensorOwnershipPolicy] and either keeps its connection
 * or stands down. Releasing is per sensor — pausing that sensor's driver, the
 * same way the phone's own pause button does — because tearing down Bluetooth
 * wholesale would drop every other sensor with it.
 *
 * Nothing here is destructive: a released sensor keeps its record, its history
 * and its calibration, and resuming is a reconnect.
 */
object SensorOwnershipRuntime {
    private const val LOG_ID = "SensorOwnership"

    // Off by default. A local "adb shell setprop log.tag.GlucyHandoff VERBOSE"
    // enables provenance checks without logging measurements, addresses, IDs
    // or sample timestamps. No new control or remotely accessible endpoint.
    private fun traceLocalRoute(event: String, serial: String, owns: Boolean) {
        if (!android.util.Log.isLoggable("GlucyHandoff", android.util.Log.VERBOSE)) return
        runCatching {
            val family = tk.glucodata.drivers.ManagedSensorIdentityRegistry.resolvePersistedFamily(serial)?.name ?: "OTHER"
            val assigned = if (Applic.isWearable) WearSensorClaim.prefersSensor(serial) else assignedToWatch(serial)
            // Ordinary Log.v calls are compiled out of signed release builds.
            android.util.Log.println(android.util.Log.VERBOSE, "GlucyHandoff", "event=$event family=$family owns=$owns assignedToWatch=$assigned")
        }
    }

    /** How often each device says what it is holding. */
    private const val ANNOUNCE_INTERVAL_MS = 60_000L

    /**
     * How often an unchanged ownership state is repeated. Long, because every
     * one of these wakes the peer out of doze, and a change is sent at once.
     */
    private const val ANNOUNCE_HEARTBEAT_MS = 15L * 60_000L

    /** Three missed announcements before the peer counts as gone. */
    // Must outlast the heartbeat, or a quiet-but-present peer looks gone.
    private const val PEER_SILENT_AFTER_MS = 2L * ANNOUNCE_HEARTBEAT_MS + 60_000L

    /**
     * Heartbeat used while automatic switching is on.
     *
     * Half an hour of silence is a reasonable price for battery when ownership
     * only ever changes because the user asked it to. It is not when the point
     * of the setting is that the other device takes over on its own: a watch
     * left at home would keep the phone off its sensor for the whole timeout.
     * The user opted into the extra traffic by turning the switch on.
     */
    private const val AUTO_SWITCH_HEARTBEAT_MS = 5L * 60_000L
    private const val AUTO_SWITCH_PEER_SILENT_AFTER_MS = 2L * AUTO_SWITCH_HEARTBEAT_MS + 60_000L

    /** How long discovery must find no peer before that counts as it leaving. */
    private const val PEER_UNDISCOVERABLE_GRACE_MS = 30_000L

    /**
     * How long a peer's owns=false report must persist before it is believed.
     *
     * Short enough that a genuine handover is barely delayed — well under the
     * ~60s reading cadence — but long enough to outlast the peer's own
     * reconnect blips, which is what a live handoff storm turned out to be.
     * See [resolvePeerStandDownStart].
     */
    private const val PEER_STOOD_DOWN_CONFIRM_MS = 15_000L

    /**
     * How long the phone lets go for, when the user hands a sensor to the watch.
     *
     * This window is the one time neither device is reading, so it is kept as
     * short as a handover allows. It was briefly widened to six minutes after a
     * watch took three and a half to connect; that doubled the outage whenever
     * the watch could not take the sensor at all, which is the more common case
     * and the more costly one. A handover that needs longer than this should be
     * fixed by having the watch say it is actively scanning, not by making the
     * gap bigger.
     */
    private const val YIELD_WINDOW_MS = 3L * 60L * 1000L

    /** After a failed handover, how long before offering the watch another go. */
    internal const val YIELD_RETRY_INTERVAL_MS = 15L * 60L * 1000L

    /**
     * How long a connect-per-reading sensor (Dexcom G7/ONE+, one reading per five
     * minutes) still counts as ours after its last accepted reading: two missed
     * readings and a minute of slack.
     */
    private const val PER_READING_OWNERSHIP_FRESH_MS = 11L * 60_000L

    /**
     * How long a connected sensor that has stopped delivering readings still
     * counts as ours. Long, because handing over is the bigger disruption: this
     * is for a link that is up and dead, not for a slow minute.
     */
    private const val CONNECTED_OWNERSHIP_STALE_MS = 20L * 60_000L

    /**
     * Longest the ownership probe may block the arbitration thread. The default
     * send wait is a minute per watch, and discovery-grace and stand-down
     * deadlines queue behind it on this executor.
     */
    private const val PROBE_SEND_TIMEOUT_SECONDS = 5L

    /** Reconnect delay when taking a sensor back, in ms. */
    private const val RESUME_DELAY_MS = 200L

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "SensorOwnership").apply { isDaemon = true }
    }

    private val peerReports = ConcurrentHashMap<String, SensorOwnershipPolicy.PeerReport>()
    /** Serials as the peer spells them, so we can answer about sensors we lack. */
    private val peerSerials = ConcurrentHashMap<String, String>()
    private val peerProofs = PeerOwnershipBook()
    // Distinguish an already-streaming sensor from a newly started warm-up. These
    // observations NEVER establish current ownership; they only classify whether a
    // GATT-only report can legitimately mean warm-up rather than failed acquisition.
    private val establishedLanes = ConcurrentHashMap.newKeySet<String>()
    private val localReadings = ConcurrentHashMap<String, Long>()
    /**
     * This device's clock when a local driver last accepted a live reading.
     * [localReadings] keeps the sample time, which is the sensor's idea of when
     * and only fit for comparing with the peer; freshness is judged on this.
     * Cleared on release, so a device taking a sensor back has to prove it anew.
     */
    internal data class LocalReadingReceipt(val sampleTimeMs: Long, val arrivalTimeMs: Long,
        val arrivalElapsedMs: Long = android.os.SystemClock.elapsedRealtime())
    private val localReadingSeenAt = ConcurrentHashMap<String, LocalReadingReceipt>()
    // One short critical section for receipt admission, release/resume and
    // adapter invalidation. Never call driver, route or transport code here.
    private val receiptLock = Any()
    private val lastAcceptedLocalSamples = HashMap<String, Long>()
    @Volatile private var localBluetoothUnavailable = false
    private val releaseState = SensorOwnershipReleaseState(::key)
    // Keep the exact callback cohort even if a roster rebuild retires it while
    // the release is pending. Removing a callback reference does not prove its
    // transport was detached. This remains separate from the logical gate.
    private class SourceLaneRelease(val callbacks: List<SuperGattCallback>)
    private val sourceLaneReleases = ConcurrentHashMap<String, SourceLaneRelease>()
    private val yieldWindows = ConcurrentHashMap<String, SensorYieldWindow>()
    // One explicit hand-back to the phone. Auto still takes over if the phone cannot collect.
    private data class ReturnWindow(val sensor: String, val startMs: Long, val peerSampleMs: Long?, val failed: Boolean = false)
    private val returningToPhone = mutableMapOf<String, ReturnWindow>() // ownership executor only
    private val phoneReturnUntil = mutableMapOf<String, Long>() // per lane, bounded, not a Direct preference

    /** When a peer that was reading a sensor said it stopped; see [resolvePeerStandDownStart]. */
    private val peerOwnsFalseSinceMs = ConcurrentHashMap<String, Long>()

    /** Sensors already reported as having no local driver, so it is said once. */
    private val driverlessReported = java.util.Collections.newSetFromMap(
        ConcurrentHashMap<String, Boolean>(),
    )

    /** When discovery first came back empty; 0 while the peer is being found. */
    @Volatile private var peerUndiscoverableSince = 0L

    @Volatile private var started = false

    private fun key(serial: String): String =
        (runCatching { SensorIdentity.canonicalSensorId(serial) }.getOrNull() ?: serial).lowercase()

    private fun hasEstablishedLane(serial: String): Boolean {
        val id = key(serial)
        if (establishedLanes.any { SensorIdentity.matches(it, serial) }) return true
        // Cold process while the peer is away: a retained or mirrored sample may
        // identify an already-streaming lane, but is not a local acceptance receipt.
        val known = runCatching {
            SensorIdentity.resolveNativeHistorySensorNames(serial).any { name ->
                Natives.lastglucoseForSensor(name)?.let {
                    it.time > 0L && SensorIdentity.matches(it.sensorid, serial)
                } == true
            }
        }.getOrDefault(false)
        if (known) establishedLanes.add(id)
        return known
    }

    /** Starts announcing and reconciling. Safe to call repeatedly. */
    @JvmStatic
    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        executor.scheduleWithFixedDelay(
            { runCatching { announceAndReconcile() }.onFailure { Log.stack(LOG_ID, "tick", it) } },
            5_000L,
            ANNOUNCE_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
        if (!Applic.isWearable && !MessageSender.outgoingAllowed()) {
            executor.execute {
                runCatching { recoverDisabledCompanionRouting() }
                    .onFailure { Log.stack(LOG_ID, "recover disabled companion routing", it) }
            }
        }
        Log.i(LOG_ID, "sensor ownership arbitration started")
    }

    /** A local driver accepted a reading — the evidence that we hold a sensor.
     * Only a new, sane sample renews the proof; replays maintain no new lease. */
    @JvmStatic
    fun noteLocalReading(serial: String?, timestampMs: Long): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        val now = System.currentTimeMillis()
        // Use the existing ownership freshness envelope, not the dashboard's
        // shorter display timeout. Never turn a missing timestamp into "now".
        if (!WearLiveTimeWindow.isFresh(timestampMs, now, CONNECTED_OWNERSHIP_STALE_MS) || cooperativeAcquisitionBlocked(target)) return false
        val id = key(target)
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val previous = synchronized(receiptLock) {
            // Atomically reject a queued notification racing the release/adapter
            // transition. The previous high-water survives both, even though
            // the active proof does not: re-delivery cannot reacquire the lane.
            if (localBluetoothUnavailable || releaseState.isReleasedKey(id)) return false
            val prior = localReadingSeenAt[id]
            val high = maxOf(lastAcceptedLocalSamples[id] ?: 0L, prior?.sampleTimeMs ?: 0L)
            if (timestampMs <= high) return false
            lastAcceptedLocalSamples[id] = timestampMs
            establishedLanes.add(id)
            localReadings[id] = timestampMs
            localReadingSeenAt[id] = LocalReadingReceipt(timestampMs, now, elapsed)
            prior
        }
        traceLocalRoute("local-live", target, owns = true)
        // First reading since a release, or after the proof had gone stale,
        // changes what we would announce, so say so now rather than at the tick.
        val autoUnassigned = autoSwitchEnabled() && intentFor(target, true) == SensorOwnershipPolicy.Intent.TAKE
        val peers = MessageSender.ownershipTargets()
        val leasePeer = peers.any(WearProtocol::supportsOwnershipLease) ||
            (autoUnassigned && peers.any(WearProtocol::supportsAutoReadingLease))
        val wasStale = previous == null || now - previous.arrivalTimeMs > PER_READING_OWNERSHIP_FRESH_MS ||
            ((autoUnassigned || leasePeer) &&
                elapsed - previous.arrivalElapsedMs !in 0L until ownershipCadenceMs(target))
        if (Applic.isWearable && canRetryLocalReadingProof(target, timestampMs))
            WearDirectSet.readingProof(target, previous?.sampleTimeMs ?: 0L, timestampMs)?.let(WearDirectSet::sendProof)
        if (wasStale) executor.execute { runCatching { announceAndReconcile() } }
        else if (leasePeer) executor.execute { runCatching { announceOwnership(target) } }
        return true
    }

    /** Physical adapter OFF or a logically disarmed BLE transport is not a
     * routine per-reading disconnect. Invalidate receipts before teardown;
     * rearming collecting transport never restores its old proof. */
    @JvmStatic
    fun onLocalBluetoothStateChanged(enabled: Boolean) {
        val changed = synchronized(receiptLock) {
            val stateChanged = localBluetoothUnavailable == enabled
            localBluetoothUnavailable = !enabled
            if (!enabled) {
                localReadingSeenAt.clear()
                localReadings.clear()
            }
            stateChanged
        }
        if (changed && started) executor.execute { runCatching { announce() } }
    }

    /** Wear's wire drops milliseconds; do not identify a different row in the same minute. */
    internal fun hasRecentLocalReadingAtWireTime(serial: String, sampleSec: Long, maxAgeMs: Long): Boolean {
        val id = key(serial)
        return synchronized(receiptLock) {
            if (localBluetoothUnavailable || releaseState.isReleasedKey(id)) return false
            val receipt = localReadingSeenAt[id] ?: return false
            receipt.sampleTimeMs / 1000L == sampleSec &&
                System.currentTimeMillis() - receipt.arrivalTimeMs in 0L..maxAgeMs
        }
    }

    /** Setup ACK may bypass transfer only for actual fresh local acquisition,
     * not the provisional GATT-only warmup/connection ownership word. */
    internal fun hasFreshLocalReadingProof(serial: String): Boolean = freshLocalReadingSample(serial) != null

    internal fun freshLocalReadingSample(serial: String, strict: Boolean = false): Long? {
        val receipt = localReadingSeenAt[key(serial)] ?: return null
        if (strict && android.os.SystemClock.elapsedRealtime() - receipt.arrivalElapsedMs !in 0L until ownershipCadenceMs(serial))
            return null
        val perReading = SensorBluetooth.mygatts().any { SensorIdentity.matches(it.SerialNumber, serial) && it.connectsPerReading() }
        val freshFor = if (perReading) PER_READING_OWNERSHIP_FRESH_MS else CONNECTED_OWNERSHIP_STALE_MS
        if (!hasConfirmedPhoneFallback(readsLocally(serial), receipt.sampleTimeMs, receipt.arrivalTimeMs,
                System.currentTimeMillis(), freshFor)) return null
        val id = key(serial)
        return synchronized(receiptLock) {
            receipt.sampleTimeMs.takeIf { !localBluetoothUnavailable && !releaseState.isReleasedKey(id) &&
                localReadingSeenAt[id] === receipt }
        }
    }

    /** Acquisition proof was captured on the accepted-reading callback. A
     * transient GATT disconnect cannot erase that fact; the route's original
     * deadline bounds retries. A release or any superseding receipt invalidates it. */
    internal fun canRetryLocalReadingProof(serial: String, sample: Long): Boolean {
        val id = key(serial)
        return synchronized(receiptLock) {
            sample > 0L && !localBluetoothUnavailable && !releaseState.isReleasedKey(id) &&
                localReadingSeenAt[id]?.sampleTimeMs == sample
        }
    }

    /** Receipt for the same reading, allowing Room's minute-aligned timestamp. */
    internal fun localReadingArrivalMs(serial: String?, sampleTimeMs: Long): Long? {
        val id = serial?.takeIf { it.isNotBlank() } ?: return null
        return localReadingSeenAt[key(id)]
            ?.takeIf { it.sampleTimeMs / 60_000L == sampleTimeMs / 60_000L }
            ?.arrivalTimeMs
    }

    /**
     * Whether this device is the one reading [serial] right now. Readings that
     * arrive over the Data Layer for a sensor we hold ourselves cannot replace
     * local samples. WearSync2 may fill missing managed-watch history slots.
     */
    @JvmStatic
    fun readsLocally(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        if (releaseState.isReleased(target)) return false
        return holdsSensor(target)
    }

    /**
     * True when this device deliberately let a sensor go to the other one.
     *
     * Distinct from simply having no connection: a driver that briefly drops out
     * is still the authority on its own last reading, whereas one we stood down
     * from is holding a value that stopped being current the moment we released.
     */
    @JvmStatic
    fun hasStoodDown(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        return releaseState.isReleased(target)
    }

    /** A reachable, explicitly coordinated target may not acquire while its
     * READY/grant is pending or expired. Auto's existing autonomous lease
     * remains available when the peer is actually gone; no new Auto wire. */
    private fun cooperativeAcquisitionBlocked(serial: String): Boolean = if (Applic.isWearable) {
        WearDirectSet.watchRevocationDeadline(serial) != null ||
            WearDirectSet.watchBlocksAcquisition(serial) && !(autoSwitchEnabled() && (peerGone(true) || WearDirectSet.watchPrepareExpired(serial)))
    } else WearDirectSet.phoneAcquisitionFenceUntil(serial) > 0L

    /** Hard gate consulted at every route to connectGatt while the peer owns it. */
    @JvmStatic
    fun blocksLocalConnection(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        return releaseState.isReleased(target) || cooperativeAcquisitionBlocked(target)
    }

    /** Phone-side status only: the requested watch lane is back on the phone.
     * A GATT connection by itself is not evidence that the fallback succeeded.
     * Release clears local receipts; a new handover window clears this status.
     */
    fun directFallbackOnPhone(nodeId: String): Boolean {
        if (Applic.isWearable || !WearRoutingRequest.directRequested(nodeId)) return false
        val lanes = WearRoutingRequest.assignedSensors(nodeId)
        if (lanes.isEmpty()) return false
        return lanes.all(::hasFreshLocalReadingProof)
    }

    /** Watch presentation may use its peer's proven route, but a peer status is
     * never a replacement for a received glucose sample. Do not compare clocks.
     */
    fun peerPhoneCollects(serial: String): Boolean {
        if (!Applic.isWearable || readsLocally(serial)) return false
        val source = WearDirectSet.watchNode()?.takeIf { WearDirectSet.watchSnapshot() != null }
        val now = System.currentTimeMillis()
        if (autoSwitchEnabled() && !WearSensorClaim.prefersSensor(serial)) {
            return !peerGone(true) && autoPeerProof(serial, now)?.report?.hasReadingProof == true
        }
        val peer = (if (source == null) peerReportFor(serial) else directCurrentReport(source, serial, null, now, 0L)) ?: return false
        val timeout = if (autoSwitchEnabled()) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        return peer.hasReadingProof && System.currentTimeMillis() - peer.receivedAtMs in 0L..timeout
    }

    /** Phone UI state for the deliberate gap and the subsequent watch-owned stream. */
    @JvmStatic
    fun handoffUiState(serial: String?): SensorHandoffUiState {
        if (Applic.isWearable) return SensorHandoffUiState.NONE
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) }
            ?: return SensorHandoffUiState.NONE
        val companionEnabled = MessageSender.outgoingAllowed()
        if (!companionEnabled) return SensorHandoffUiState.NONE
        val now = System.currentTimeMillis()
        val source = WearDirectSet.effectiveNodeFor(target)
        val autoSwitch = autoSwitchEnabled()
        val peer = when {
            source != null -> directCurrentReport(source, target, WearDirectSet.phoneIntent(source)?.snapshot?.generation, now, 0L)
            autoSwitch && !assignedToWatch(target) -> autoPeerProof(target, now)?.report
            else -> peerReportFor(target)
        }
        // A watch that discovery can no longer find is not streaming to us,
        // whatever its last report said; saying otherwise is what "it kept
        // trying to receive data from the watch" looked like on screen.
        val peerGone = peerGone(autoSwitch)
        val silentAfter = if (autoSwitch) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        return resolveSensorHandoffUiState(
            companionEnabled = companionEnabled,
            releasedLocally = releaseState.isReleased(target),
            peerOwns = peer?.owns == true,
            peerReportFresh = !peerGone && peer != null && now - peer.receivedAtMs <= silentAfter,
            peerHasReading = peer != null && peer.lastReadingMs > 0L,
        )
    }

    /**
     * The global companion switch is an ownership boundary, not only a transport
     * preference. When it goes off, stale routing and peer reports must not keep
     * the phone released from its sensor.
     */
    @JvmStatic
    fun onCompanionEnabledChanged(enabled: Boolean) {
        if (Applic.isWearable) return
        executor.execute {
            runCatching {
                if (!enabled) {
                    ownershipOutbox.clear()
                    peerReports.clear()
                    peerProofs.clear()
                    peerSerials.clear()
                    peerOwnsFalseSinceMs.clear()
                    yieldWindows.clear()
                    resumeReleasedSensors("WearOS companion disabled")
                }
                reconcile()
                UiRefreshBus.requestStatusRefresh()
            }.onFailure { Log.stack(LOG_ID, "companion enabled=$enabled", it) }
        }
    }

    /** The phone's Auto switch takes effect even when the previous watch owner
     * cannot receive the toggle. Do not clear generation-bound Direct proofs. */
    internal fun onAutoSwitchChanged() {
        executor.execute {
            runCatching {
                // Only the ordinary arbitration below may resume a released lane:
                // an acknowledged Direct route can become active concurrently.
                if (!autoSwitchEnabled()) {
                    ownershipOutbox.clear()
                    lastAnnouncedAt.clear() // publish OFF/return outcome even if Auto send failed
                }
                announceAndReconcile()
                UiRefreshBus.requestStatusRefresh()
            }.onFailure { Log.stack(LOG_ID, "automatic switching changed", it) }
        }
    }

    /** User explicitly revoked a handoff from the sensor card. */
    @JvmStatic
    @JvmOverloads
    fun requestPhoneOwnership(serial: String?, preferTemporarily: Boolean = false) {
        if (Applic.isWearable) return
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        executor.execute {
            runCatching {
                if (!WearDirectSet.runIfNoCommittedLane(target) {
                    forgetPeerReport(target)
                    yieldWindows.remove(key(target))
                    if (preferTemporarily) phoneReturnUntil[key(target)] = System.currentTimeMillis() + YIELD_WINDOW_MS
                    else phoneReturnUntil.remove(key(target))
                }) return@runCatching
                if (releaseState.isReleased(target)) {
                    resume(target, "requested on phone")
                } else if (!holdsSensor(target)) {
                    findGatt(target)?.let { gatt ->
                        gatt.setPause(false)
                        gatt.connectDevice(RESUME_DELAY_MS)
                    }
                }
                UiRefreshBus.requestStatusRefresh()
            }.onFailure { Log.stack(LOG_ID, "requestPhoneOwnership($target)", it) }
        }
    }

    /** Reconcile a user change now, not at the next minute tick. */
    @JvmStatic
    fun onDirectRouteChanged(returnFromWatch: String? = null) {
        executor.execute {
            runCatching {
                if (Applic.isWearable) {
                    directWatchLeases.clear()
                    // A later explicit Direct assignment wins for its sensor,
                    // without cancelling an unrelated automatic handback.
                    returningToPhone.entries.removeAll { WearSensorClaim.prefersSensor(it.value.sensor) }
                    returnFromWatch?.takeIf { it.isNotBlank() }?.let {
                        returningToPhone[key(it)] = ReturnWindow(it, System.currentTimeMillis(), peerReportFor(it)?.lastReadingMs)
                    }
                }
                reconcile()
                announce()
            }.onFailure { Log.stack(LOG_ID, "direct route change", it) }
        }
    }

    /** Reconcile the complete set; a global return with Auto enabled uses the
     * existing bounded handback window for every formerly assigned lane. */
    internal fun onDirectRouteChangedSet(removed: Set<String> = emptySet(), acceptedOnPhone: Set<String> = emptySet()) {
        executor.execute {
            runCatching {
                if (Applic.isWearable) {
                    directWatchLeases.keys.removeAll { !WearSensorClaim.prefersSensor(it) }
                    returningToPhone.entries.removeAll { WearSensorClaim.prefersSensor(it.value.sensor) }
                    if (autoSwitchEnabled()) removed.forEach { id -> returningToPhone[key(id)] = ReturnWindow(id,
                        System.currentTimeMillis(), peerReportFor(id)?.lastReadingMs) }
                } else acceptedOnPhone.forEach { id ->
                    // A deliberate acknowledged new global route supersedes a prior return.
                    if (WearDirectSet.effectiveNodeFor(id) != null) phoneReturnUntil.remove(key(id))
                }
                reconcile(); announce()
                if (!Applic.isWearable) WearDirectSet.phoneNodes().forEach { WearDirectSet.tryReleaseGrant(it) }
            }.onFailure { Log.stack(LOG_ID, "direct set change", it) }
        }
    }

    /** Receive-side contract remains strict across discovery/handshake gaps;
     * capability negotiation is still required for new outgoing wire forms. */
    internal fun usesCommonPeerEvidence(node: String, serial: String): Boolean =
        WearProtocol.supportsOwnershipLease(node) || peerProofs.usesCommon(node, serial)

    /** Strict source-bound proof for complete Direct acquisition; bare GATT
     * and old peer samples do not establish a successful activation. */
    internal fun hasFreshPeerReadingProof(serial: String, node: String, afterElapsed: Long = 0L, baseline: Long = 0L, generation: Long? = null): Boolean {
        val timeout = if (autoSwitchEnabled()) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        return peerProofs.fresh(node, serial, afterElapsed, baseline, timeout, android.os.SystemClock.elapsedRealtime(), generation,
            strict = usesCommonPeerEvidence(node, serial), cadenceMs = ownershipCadenceMs(serial))
    }
    internal fun confirmedDirectGeneration(node: String, serial: String, generation: Long): Boolean =
        peerProofs.confirmed(node, serial, generation)

    internal fun hasCurrentDirectReport(node: String, serial: String, generation: Long): Boolean =
        peerProofs.current(node, serial, generation)

    internal fun confirmedDirectStandDown(node: String, serial: String, generation: Long): Boolean {
        val auto = autoSwitchEnabled()
        if (peerGone(auto) || WearProtocol.ownershipLeaseCapability(node) != false || usesCommonPeerEvidence(node, serial)) return false
        val timeout = if (auto) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        return peerProofs.confirmedLegacyStandDown(node, serial, generation, System.currentTimeMillis(),
            PEER_STOOD_DOWN_CONFIRM_MS, timeout)
    }

    internal fun peerReadingProofSample(serial: String, node: String? = null): Long =
        if (node != null && usesCommonPeerEvidence(node, serial)) peerProofs.watermark(node, serial)
        else (if (node == null) peerReportFor(serial) else peerProofs.get(node, serial, System.currentTimeMillis()))?.lastReadingMs ?: 0L

    /** A phone-side return for an automatically acquired lane has no Direct
     * preference to revoke. Yield this sensor only, never the watch's radio. */
    internal fun requestAutomaticWatchReturn(serial: String) {
        if (!Applic.isWearable || !SensorIdentity.isUsableSensorId(serial)) return
        executor.execute {
            runCatching {
                if (!autoSwitchEnabled() || WearSensorClaim.prefersSensor(serial) || findGatt(serial) == null) return@runCatching
                returningToPhone[key(serial)] = ReturnWindow(serial, System.currentTimeMillis(), peerReportFor(serial)?.lastReadingMs)
                reconcile()
                announce()
            }.onFailure { Log.stack(LOG_ID, "automatic handback", it) }
        }
    }

    /** Newer builds arbitrate each sensor independently. A legacy netinfo claim
     * must not globally switch off the phone radio while a second driver is active. */
    @JvmStatic
    fun keepPhoneRadioArmed(nodeId: String): Boolean {
        if (Applic.isWearable) return false
        if (!WearRoutingRequest.directRequested(nodeId)) return false
        // Even a single-lane phone must remain capable of recovering from a
        // missing watch when the user explicitly enabled automatic switching.
        if (AutoSensorSwitch.isEnabled() || WearProtocol.supportsRouteControl(nodeId) == true) return true
        val target = WearRoutingRequest.assignedSensor(nodeId) ?: return false
        return runCatching { SensorBluetooth.mygatts()?.any {
            SensorIdentity.isUsableSensorId(it.SerialNumber) && (!it.pauseRequested() || hasStoodDown(it.SerialNumber)) &&
                !SensorIdentity.matches(it.SerialNumber, target)
        } == true }.getOrDefault(false)
    }

    /** The peer told us what it is holding. */
    @JvmStatic @JvmOverloads
    fun onPeerReport(data: ByteArray?, sourceNode: String? = null) {
        val check = OwnershipLeaseCheck.decode(data)
        if (check != null) {
            if (sourceNode != null && SensorIdentity.isUsableSensorId(check.lane)) executor.execute {
                runCatching { onLeaseCheck(sourceNode, check) }.onFailure { Log.stack(LOG_ID, "ownership check", it) }
            }
            return
        }
        val frame = decodeOwnershipFrame(data) ?: return
        acceptPeerReport(frame.report, sourceNode, null, commonStatus = frame.commonStatus)
    }

    internal fun onDirectReadingProof(node: String, serial: String, sample: Long, generation: Long, restored: Boolean = false): Boolean =
        acceptPeerReport(Triple(serial, true, sample), node, generation, restored)

    private fun acceptPeerReport(report: Triple<String, Boolean, Long>, sourceNode: String?, generation: Long?,
                                 restored: Boolean = false, commonStatus: Boolean = false): Boolean {
        if (!Applic.isWearable && !MessageSender.outgoingAllowed()) return false
        val now = System.currentTimeMillis()
        val proof = SensorOwnershipPolicy.PeerReport(owns = report.second, lastReadingMs = report.third, receivedAtMs = now)
        val negotiated = sourceNode?.let(WearProtocol::ownershipLeaseCapability)
        if (!peerProofs.note(sourceNode, report.first, proof, generation = generation,
                strict = negotiated == true, restored = restored, cadenceMs = ownershipCadenceMs(report.first),
                commonStatus = commonStatus, legacyStatus = negotiated == false)) return false
        val id = key(report.first)
        if (report.third > 0L) establishedLanes.add(id)
        // A historical first-acquisition fact does not replace the ordinary
        // compatibility projection either (a newer report may have won).
        if (generation != null && !peerProofs.isCurrentRaw(sourceNode, report.first, proof)) {
            executor.execute { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "reconcile", it) } }
            return true
        }
        // Before storing: the previous word may have come under another spelling.
        val previousOwns = peerReportFor(report.first)?.owns
        val falseSince = resolvePeerStandDownStart(
            previousOwns = previousOwns,
            reportOwns = report.second,
            currentFalseSinceMs = standDownSinceFor(report.first),
            nowMs = now,
        )
        if (falseSince == null) forgetStandDown(report.first) else peerOwnsFalseSinceMs[id] = falseSince
        peerSerials[id] = report.first
        // Compatibility projection for old implicit/single-lane peers only.
        peerReports[id] = proof
        if (Log.doLog) {
            Log.i(LOG_ID, "peer holds ${report.first}=${report.second} newest=${report.third}")
        }
        executor.execute { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "reconcile", it) } }
        if (falseSince != null) {
            // An unchanged owns=false is only repeated at the heartbeat, and the
            // tick is a minute: reconcile again when the confirmation window
            // closes, so a real hand-back waits the window and not the tick.
            runCatching {
                executor.schedule(
                    { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "stand-down reconcile", it) } },
                    PEER_STOOD_DOWN_CONFIRM_MS + 1_000L,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
        return true
    }

    private fun ownershipCadenceMs(serial: String) =
        PeerOwnershipBook.durationMs(findGatt(serial)?.readingIntervalMinutes ?: 0)

    private fun autoPeerProof(serial: String, now: Long, elapsed: Long = android.os.SystemClock.elapsedRealtime()) = peerProofs.proof(
        serial, now, elapsed,
        ownershipCadenceMs(serial),
        AUTO_SWITCH_PEER_SILENT_AFTER_MS, PEER_STOOD_DOWN_CONFIRM_MS,
        hasEstablishedLane(serial), WearProtocol::supportsAutoReadingLease,
    )

    private fun directCurrentProof(node: String, serial: String, generation: Long?, now: Long, elapsed: Long,
                                   grace: Long) = peerProofs.proof(
        serial, now, elapsed, ownershipCadenceMs(serial),
        if (autoSwitchEnabled()) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS,
        grace, hasEstablishedLane(serial), WearProtocol::supportsOwnershipLease,
        source = node, generation = generation,
    )

    private fun directCurrentReport(node: String, serial: String, generation: Long?, now: Long,
                                    grace: Long): SensorOwnershipPolicy.PeerReport? =
        if (usesCommonPeerEvidence(node, serial))
            directCurrentProof(node, serial, generation, now, android.os.SystemClock.elapsedRealtime(), grace)?.report
        else peerProofs.get(node, serial, now, grace)

    /** Only the sender's accepted, advancing final live tail is evidence of
     * actual acquisition. It is not a local sample or a durable receiver write,
     * and cannot authorize a Direct generation. */
    internal fun notePeerLiveEnd(node: String, serial: String, sampleMs: Long) {
        val common = usesCommonPeerEvidence(node, serial)
        if (!common && !WearProtocol.supportsAutoReadingLease(node)) return
        val now = System.currentTimeMillis()
        if (!WearLiveTimeWindow.isFresh(sampleMs, now, ownershipCadenceMs(serial))) return
        if (!peerProofs.noteLiveEnd(node, serial, sampleMs, android.os.SystemClock.elapsedRealtime(),
                commonNegotiated = WearProtocol.supportsOwnershipLease(node))) return
        establishedLanes.add(key(serial))
        if ((autoSwitchEnabled() && intentFor(serial, true) == SensorOwnershipPolicy.Intent.TAKE) ||
            (common && !Applic.isWearable && WearDirectSet.effectiveNodeFor(serial) == node)
        ) executor.execute {
            runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "peer proof reconcile", it) }
        }
    }

    /**
     * The peer's report for a sensor, matched by identity rather than by an
     * exact key.
     *
     * A device spells a sensor differently depending on what it knows about it —
     * the watch answered about "6CA04230E260" until it took the sensor, then
     * switched to the short alias "230E260". Keyed lookups missed from that
     * moment on, so the phone never heard that the handover had succeeded, gave
     * up and took the sensor back.
     */
    private fun peerReportFor(serial: String): SensorOwnershipPolicy.PeerReport? {
        val exact = peerReports[key(serial)]
        return peerSerials.entries
            .asSequence()
            .filter { (_, spelling) -> SensorIdentity.matches(spelling, serial) }
            .mapNotNull { (id, _) -> peerReports[id] }
            // Several spellings of one sensor: trust the most recent word.
            .plus(listOfNotNull(exact)).maxByOrNull { it.receivedAtMs }
    }

    /**
     * [peerReportFor], with a peer that was reading the sensor and has just said
     * it let go still served as owning it until [PEER_STOOD_DOWN_CONFIRM_MS] has
     * passed; see [resolvePeerStandDownStart]. Its receivedAtMs and lastReadingMs
     * stay current, so the peer does not start looking silent from an older one.
     */
    private fun confirmedPeerReportFor(serial: String, nowMs: Long): SensorOwnershipPolicy.PeerReport? {
        val raw = peerReportFor(serial) ?: run {
            forgetStandDown(serial)
            return null
        }
        if (raw.owns) return raw
        val since = standDownSinceFor(serial)
        if (resolvePeerStandDownConfirmed(since, nowMs, PEER_STOOD_DOWN_CONFIRM_MS)) {
            if (since != null) forgetStandDown(serial)
            return raw
        }
        return raw.copy(owns = true)
    }

    /** The running stand-down window for any spelling of [serial]. */
    private fun standDownSinceFor(serial: String): Long? {
        peerOwnsFalseSinceMs[key(serial)]?.let { return it }
        return peerSerials.entries
            .asSequence()
            .filter { (_, spelling) -> SensorIdentity.matches(spelling, serial) }
            .mapNotNull { (id, _) -> peerOwnsFalseSinceMs[id] }
            .maxOrNull()
    }

    private fun forgetStandDown(serial: String) {
        peerOwnsFalseSinceMs.remove(key(serial))
        peerSerials.entries
            .filter { (_, spelling) -> SensorIdentity.matches(spelling, serial) }
            .forEach { (id, _) -> peerOwnsFalseSinceMs.remove(id) }
    }

    private fun announceAndReconcile() {
        // Publish the post-release state on this pass: otherwise the watch
        // loses up to a minute of the phone's bounded acquisition window.
        reconcile()
        announce()
        WearDirectSet.tickPhone()
    }

    /** Legacy status is change/heartbeat driven. Negotiated ownership leases
     * need each advancing accepted sample while this lane is in Direct or Auto;
     * a steady true/true status cannot renew a remote cadence-based deadline. */
    private fun announce() = announceOwnership(null)

    private fun announceOwnership(acceptedLane: String?) {
        if (!MessageSender.outgoingAllowed()) return
        val now = System.currentTimeMillis()
        val autoSwitch = autoSwitchEnabled()
        val heartbeat = if (autoSwitch) AUTO_SWITCH_HEARTBEAT_MS else ANNOUNCE_HEARTBEAT_MS
        // The ownership outbox retries per discovered peer and lane; its serial
        // worker may wait on transport without delaying arbitration.
        val serials = if (acceptedLane == null) sensors() else listOf(acceptedLane)
        val nodes = MessageSender.ownershipTargets()
        val targeted = autoSwitch || nodes.any(WearProtocol::supportsOwnershipLease)
        if (acceptedLane == null) {
            if (targeted) ownershipOutbox.retain(nodes, serials.mapTo(HashSet(), ::key))
            else ownershipOutbox.clear()
        }
        serials.forEach { serial ->
            val id = key(serial)
            val automatic = autoSwitch && intentFor(serial, companionEnabled = true) == SensorOwnershipPolicy.Intent.TAKE
            val directNode = if (!targeted) null else if (Applic.isWearable)
                WearDirectSet.watchNode()?.takeIf { WearDirectSet.watchPrefers(serial) == true }
            else WearDirectSet.effectiveNodeFor(serial)
            if (acceptedLane != null && !automatic && directNode == null) return@forEach
            val contact = holdsSensor(serial, now)
            // All driver/identity lookups precede the final receipt snapshot.
            // The lane may have released, lost its radio, or resumed while
            // those lookups ran; neither GATT contact nor an old captured
            // receipt can make that new acquisition proven.
            val established = targeted && hasEstablishedLane(serial)
            val freshness = if (targeted) ownershipCadenceMs(serial) else 0L
            fun currentWord(common: Boolean, autoCapable: Boolean): LocalOwnershipWord = synchronized(receiptLock) {
                val available = !localBluetoothUnavailable && !releaseState.isReleasedKey(id)
                val receipt = localReadingSeenAt[id].takeIf { available }
                val newest = receipt?.sampleTimeMs ?: 0L
                val establishedNow = established || id in establishedLanes
                // A GATT-only established lane is contact, not acquisition.
                val owns = contact && available && !(automatic && newest <= 0L && establishedNow)
                val freshReceipt = receipt != null &&
                    android.os.SystemClock.elapsedRealtime() - receipt.arrivalElapsedMs in 0L until freshness
                val wireOwns = if (common) {
                    contact && available && (if (newest > 0L) freshReceipt else !establishedNow)
                } else owns && (!automatic || newest <= 0L || !autoCapable || freshReceipt)
                // Form each immutable word while validity is held. Never block
                // the receipt lock with peer capability or transport work.
                LocalOwnershipWord(owns, wireOwns, newest, encode(serial, wireOwns, newest, commonStatus = common))
            }
            var word = currentWord(common = false, autoCapable = false)
            traceLocalRoute("status", serial, word.owns)
            val previous = lastAnnounced[id]
            val dueForHeartbeat = now - (lastAnnouncedAt[id] ?: 0L) >= heartbeat
            if (targeted) {
                // Both kinds of requested ownership require the same current
                // receipt for a negotiated common peer. Known old peers keep
                // their earlier contract, and each target gets a fresh snapshot.
                nodes.forEach { node ->
                    val common = WearProtocol.supportsOwnershipLease(node)
                    val autoCapable = WearProtocol.supportsAutoReadingLease(node)
                    val renewsLease = (common && node == directNode) || (automatic && autoCapable)
                    if (acceptedLane == null || renewsLease) {
                        word = currentWord(common, autoCapable)
                        val renewalSample = if (renewsLease && word.wireOwns) word.sample else 0L
                        ownershipOutbox.offer(node, id, word.wireOwns to (word.sample > 0L), word.payload, heartbeat, renewalSample)
                    }
                }
            } else if (acceptedLane == null && (previous != (word.owns to (word.sample > 0L)) || dueForHeartbeat)) {
                word = currentWord(common = false, autoCapable = false)
                MessageSender.sendSyncMessage(WearMessagePath.SYNC2_OWN, word.payload)
            } else return@forEach
            // Observed local state (also the legacy send cache); actual
            // per-node successful-send heartbeat lives solely in its outbox.
            if (acceptedLane == null) {
                lastAnnounced[id] = word.owns to (word.sample > 0L)
                lastAnnouncedAt[id] = now
            }
        }
    }

    private data class LocalOwnershipWord(val owns: Boolean, val wireOwns: Boolean,
        val sample: Long, val payload: ByteArray)

    private fun autoSwitchEnabled(): Boolean =
        runCatching { AutoSensorSwitch.isEnabled() }.getOrDefault(false)

    /**
     * How long discovery has reported no peer, or -1 while it is finding one.
     *
     * The grace period applied to this keeps a blip in capability discovery from
     * being read as the other device leaving: acting on it hands the sensor
     * over, and an assigned owner coming straight back opens a fresh stand-down
     * window. Half a minute is far below the timeouts this replaces and far
     * above any momentary gap.
     */
    private fun undiscoverableForMs(): Long {
        val unreachable = runCatching { MessageSender.peerUnreachable() }.getOrDefault(false)
        if (!unreachable) {
            peerUndiscoverableSince = 0L
            return -1L
        }
        val since = peerUndiscoverableSince
        if (since == 0L) {
            peerUndiscoverableSince = System.currentTimeMillis()
            return 0L
        }
        return System.currentTimeMillis() - since
    }

    private fun peerGone(autoSwitch: Boolean): Boolean = resolvePeerGone(
        autoSwitchEnabled = autoSwitch,
        undiscoverableForMs = undiscoverableForMs(),
        graceMs = PEER_UNDISCOVERABLE_GRACE_MS,
    )

    /**
     * Capability discovery found, or stopped finding, the other device. This is
     * the fastest honest word we get on it leaving — the phone otherwise sat
     * released from a sensor for the whole handover window while discovery had
     * been reporting no watch at all for a minute.
     */
    @JvmStatic
    fun onPeerReachabilityChanged(reachable: Boolean) {
        if (!started) return
        Log.i(LOG_ID, "peer ${if (reachable) "discovered" else "no longer discoverable"}")
        if (reachable) {
            peerUndiscoverableSince = 0L
        } else if (peerUndiscoverableSince == 0L) {
            peerUndiscoverableSince = System.currentTimeMillis()
        }
        executor.execute {
            runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "reachability reconcile", it) }
        }
        if (reachable) return
        // Reconcile again once the grace has run out; nothing else is due to
        // happen until the minute tick, and the point is not to wait for it.
        runCatching {
            executor.schedule(
                { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "grace reconcile", it) } },
                PEER_UNDISCOVERABLE_GRACE_MS + 1_000L,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private val ownershipSendWorker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "OwnershipTransport").apply { isDaemon = true }
    }
    private val ownershipOutbox = OwnershipReportOutbox(
        now = android.os.SystemClock::elapsedRealtime,
        schedule = { delay, task -> ownershipSendWorker.schedule({ task() }, delay, TimeUnit.MILLISECONDS) },
        send = { node, payload -> MessageSender.sendOwnershipReportTo(node, payload, PROBE_SEND_TIMEOUT_SECONDS) },
    )

    private val leaseChecks = OwnershipLeaseCheck() // reconciliation executor only

    private fun PeerOwnershipBook.Proof.checkScope(generation: Long, elapsed: Long) =
        checkNode?.takeIf(WearProtocol::supportsOwnershipLease)?.let {
            OwnershipLeaseCheck.Scope(it, generation, report.lastReadingMs, elapsed + remainingMs, recordedGeneration)
        }

    /** Route intent is not freshness. Zero means an unassigned Auto lane, not
     * an invitation to switch a Direct route or adopt a different watch. */
    private fun matchesCheckRoute(node: String, lane: String, generation: Long): Boolean {
        val directNode = if (Applic.isWearable)
            WearDirectSet.watchNode()?.takeIf { WearDirectSet.watchPrefers(lane) == true }
        else WearDirectSet.effectiveNodeFor(lane)
        return if (generation == 0L) directNode == null && autoSwitchEnabled() &&
            intentFor(lane, true) == SensorOwnershipPolicy.Intent.TAKE
        else directNode == node && generation == (if (Applic.isWearable) WearDirectSet.watchSnapshot()?.generation
            else WearDirectSet.phoneIntent(node)?.snapshot?.generation)
    }

    private fun onLeaseCheck(node: String, frame: OwnershipLeaseCheck.Frame) {
        if (!MessageSender.outgoingAllowed() || node !in MessageSender.ownershipTargets() ||
            !WearProtocol.supportsOwnershipLease(node) || !matchesCheckRoute(node, frame.lane, frame.generation)) return
        val lane = sensors().firstOrNull { SensorIdentity.matches(it, frame.lane) } ?: return
        val id = key(lane)
        val now = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (frame.answer != 0L) {
            if (!releaseState.isReleased(lane)) return
            val proof = if (frame.generation == 0L) autoPeerProof(lane, now, elapsed)
                else directCurrentProof(node, lane, frame.generation, now, elapsed, 0L)
            val current = proof?.checkScope(frame.generation, elapsed) ?: return
            val cadence = ownershipCadenceMs(lane)
            val seen = leaseChecks.observedAt(id, node, frame, current, elapsed, cadence) ?: return
            if (peerProofs.noteChecked(lane, current, SensorOwnershipPolicy.PeerReport(true, frame.answer, now), seen, cadence))
                reconcile()
            return
        }
        // Reply only with a real, newer, fresh local receipt; a stale sample,
        // mirrored data, GATT contact, or an unanswered query is not a renewal.
        if (cooperativeAcquisitionBlocked(lane) || !holdsSensor(lane, now)) return
        val cadence = ownershipCadenceMs(lane)
        val answer = synchronized(receiptLock) {
            if (localBluetoothUnavailable || releaseState.isReleasedKey(id)) return
            val receipt = localReadingSeenAt[id] ?: return
            val age = android.os.SystemClock.elapsedRealtime() - receipt.arrivalElapsedMs
            if (age !in 0L until cadence || receipt.sampleTimeMs / 1000L <= frame.baseline / 1000L) return
            OwnershipLeaseCheck.encode(frame.copy(answer = receipt.sampleTimeMs, ageMs = age))
        }
        MessageSender.sendOwnershipCheckTo(node, answer)
    }

    /** A rediscovered peer needs the current snapshot, not a cached successful
     * send from before the gap. This does not alter any Direct route. */
    internal fun onOwnershipPeersChanged(removed: Set<String>, added: Set<String>) {
        val previouslyCommon = added.any(WearProtocol::supportsOwnershipLease)
        (removed + added).forEach { node ->
            if (WearProtocol.supportsOwnershipLease(node)) peerProofs.establishCommon(node)
            WearProtocol.invalidateOwnershipLeaseCapability(node)
            WearProtocol.invalidateCooperativeReleaseCapability(node)
            peerProofs.resetStatusSemantics(node)
        }
        ownershipOutbox.forgetNodes(removed + added)
        if (added.isNotEmpty() && started && (autoSwitchEnabled() || previouslyCommon)) executor.execute {
            runCatching { announce() }.onFailure { Log.stack(LOG_ID, "ownership rejoin", it) }
        }
    }

    /** Re-emit the current word when capability negotiation changes the
     * per-peer wire contract; do not wait for an old broadcast heartbeat. */
    internal fun onOwnershipCapabilityChanged(node: String, previouslyCommon: Boolean? = null) {
        if (WearProtocol.supportsOwnershipLease(node)) peerProofs.establishCommon(node)
        else if (previouslyCommon == true) peerProofs.resetStatusSemantics(node)
        ownershipOutbox.forgetNodes(setOf(node))
        if (started) executor.execute {
            runCatching {
                lastAnnouncedAt.clear()
                announceAndReconcile()
            }.onFailure { Log.stack(LOG_ID, "ownership capability", it) }
        }
    }

    /** What was last put on the wire per sensor, so a repeat stays silent. */
    private val lastAnnounced = ConcurrentHashMap<String, Pair<Boolean, Boolean>>()
    private val lastAnnouncedAt = ConcurrentHashMap<String, Long>()

    // Owned by the reconciliation executor, never the BLE callback threads.
    private val directWatchLeases = mutableMapOf<String, DirectWatchLease>()
    private val scheduledReconcileDeadlines = mutableMapOf<String, Long>()

    private fun reconcileAt(lane: String, deadlineMs: Long, nowMs: Long) {
        if (deadlineMs <= nowMs) {
            scheduledReconcileDeadlines.remove(lane)
            return
        }
        if (scheduledReconcileDeadlines[lane] == deadlineMs) return
        scheduledReconcileDeadlines[lane] = deadlineMs
        executor.schedule({
            if (scheduledReconcileDeadlines[lane] == deadlineMs) {
                scheduledReconcileDeadlines.remove(lane)
                runCatching { announceAndReconcile() }
                    .onFailure { Log.stack(LOG_ID, "acquisition deadline", it) }
            }
        }, deadlineMs - nowMs, TimeUnit.MILLISECONDS)
    }

    private fun reconcile() {
        val now = System.currentTimeMillis()
        val companionEnabled = Applic.isWearable || MessageSender.outgoingAllowed()
        val autoSwitch = autoSwitchEnabled()
        val autoExplicitlyOff = !autoSwitch && AutoSensorSwitch.explicitlyDisabled()
        // The watch can only take a sensor over with its radio armed, and the
        // native handshake disarms it every time the phone says it is reading.
        if (Applic.isWearable && autoSwitch) {
            // On the native slot, not this executor: setmynetinfo writes the
            // same flag there and is not re-entrant.
            MessageReceiver.runNativeOp("keep watch radio armed") {
                AutoSensorSwitch.keepWatchRadioArmed("reconcile")
            }
        }
        // Automatic switching is the one mode that acts on the peer being gone
        // rather than merely quiet, so an undeliverable announcement retires its
        // report at once instead of waiting out the silence timeout.
        val peerGone = peerGone(autoSwitch)
        if (autoSwitch && peerGone) peerProofs.retireClaims()
        val peerSilentAfterMs =
            if (autoSwitch) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        if (!autoSwitch) returningToPhone.clear()
        directWatchLeases.keys.removeAll { id ->
            !Applic.isWearable || !WearSensorClaim.prefersSensor(id)
        }
        phoneReturnUntil.entries.removeAll { it.value <= now }
        val phases = mutableMapOf<String, WatchReturnPhase>()
        val iterator = returningToPhone.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val window = entry.value
            val proof = autoPeerProof(window.sensor, now)?.report
            val phase = watchReturnPhase(window.startMs, now, YIELD_WINDOW_MS, peerGone, proof,
                window.peerSampleMs, window.failed)
            if (phase == WatchReturnPhase.COMPLETE || WearSensorClaim.prefersSensor(window.sensor)) {
                if (phase == WatchReturnPhase.COMPLETE && WearDirectSet.watchRevocationDeadline(window.sensor) != null) {
                    val selected = WearDirectSet.watchNode()?.let { directCurrentReport(it, window.sensor, null, now, 0L) }
                    if (watchReturnPhase(window.startMs, now, YIELD_WINDOW_MS, peerGone, selected, window.peerSampleMs) == WatchReturnPhase.COMPLETE)
                        WearDirectSet.finishWatchRevocation(window.sensor)
                }
                iterator.remove()
            }
            else {
                entry.setValue(window.copy(peerSampleMs = window.peerSampleMs ?: proof?.lastReadingMs,
                    failed = phase == WatchReturnPhase.FALLBACK))
                phases[entry.key] = phase
            }
        }
        val candidates = sensors().toMutableList()
        if (!Applic.isWearable && autoExplicitlyOff) {
            // A released Auto lane can outlast a temporarily empty callback roster.
            // Re-evaluate the ordinary route at its normal decision boundary rather
            // than forcibly resuming a lane against a newly acknowledged Direct set.
            releaseState.releasedSerials().filterNot(::assignedToWatch).forEach { serial ->
                if (candidates.none { SensorIdentity.matches(it, serial) }) candidates.add(serial)
            }
        }
        leaseChecks.retain(candidates.mapTo(HashSet(), ::key))
        candidates.forEach { serial ->
            val id = key(serial)
            if (!Applic.isWearable) {
                val holdUntil = WearDirectSet.phoneGrantHoldUntil(serial)
                if (holdUntil > 0L) {
                    if (!releaseState.isReleased(serial)) release(serial)
                    reconcileAt("grant-hold:$id", holdUntil, android.os.SystemClock.elapsedRealtime())
                    return@forEach
                }
            }
            val returning = returningToPhone[id] ?: returningToPhone.values.firstOrNull { SensorIdentity.matches(serial, it.sensor) }
            val returnPhase = returning?.let { phases[key(it.sensor)] }
            // After a failed handback, allow reacquisition of this sensor even
            // if the phone still repeats its pre-return/connection-only claim.
            val explicitNode = if (Applic.isWearable) WearDirectSet.watchNode()?.takeIf { WearDirectSet.watchPrefers(serial) == true }
                else WearDirectSet.effectiveNodeFor(serial)
            val globalGeneration = if (Applic.isWearable) null else explicitNode?.let { WearDirectSet.phoneIntent(it)?.snapshot?.generation }
            val peer = if (companionEnabled && !peerGone && returnPhase != WatchReturnPhase.FALLBACK) {
                if (explicitNode != null) peerProofs.get(explicitNode, serial, now, PEER_STOOD_DOWN_CONFIRM_MS)
                else confirmedPeerReportFor(serial, now)
            } else null
            val returnUntil = returning?.takeIf { returnPhase == WatchReturnPhase.WAITING }?.let { it.startMs + YIELD_WINDOW_MS }
            val ordinaryIntent = intentFor(serial, companionEnabled)
            val unassigned = ordinaryIntent == SensorOwnershipPolicy.Intent.TAKE && explicitNode == null
            val autoElapsed = android.os.SystemClock.elapsedRealtime()
            val automaticProof = if (unassigned && autoSwitch && companionEnabled &&
                !peerGone && returnPhase != WatchReturnPhase.FALLBACK) autoPeerProof(serial, now, autoElapsed) else null
            val automaticPeer = when {
                unassigned && autoExplicitlyOff && !Applic.isWearable -> null
                unassigned && autoSwitch -> automaticProof?.report
                else -> peer
            }
            val directSet = if (Applic.isWearable) WearDirectSet.watchSnapshot() else null
            val holds = holdsSensor(serial, now)
            val intent = if (Applic.isWearable && cooperativeAcquisitionBlocked(serial)) SensorOwnershipPolicy.Intent.NEVER
                         else if (returnUntil != null) SensorOwnershipPolicy.Intent.YIELD
                         else if (!Applic.isWearable) phoneReturnIntent(ordinaryIntent, phoneReturnUntil[id], now)
                         else if (WearDirectSet.watchPendingLocalOwner(serial)) SensorOwnershipPolicy.Intent.PREFER
                         else if (directSet != null) globalSetWatchIntent(ordinaryIntent, autoSwitch)
                         else if (ordinaryIntent == SensorOwnershipPolicy.Intent.PREFER) {
                             // Retain the legacy single-lane lease only for older peers. An available phone gets
                             // a genuine recovery window even before its first sample.
                             val currentPeer = peer?.takeIf { now - it.receivedAtMs in 0L..peerSilentAfterMs }
                             val reachable = undiscoverableForMs() < PEER_UNDISCOVERABLE_GRACE_MS &&
                                 (currentPeer != null || MessageSender.getMessageSender()?.nodes.orEmpty().isNotEmpty())
                             val lease = resolveDirectWatchLease(
                                 directWatchLeases[id], now, YIELD_WINDOW_MS, reachable, currentPeer,
                                 holds && localReadingSeenAt[id] != null, peerSilentAfterMs,
                             )
                             directWatchLeases[id] = lease
                             reconcileAt("watch:$id", directWatchLeaseDeadline(lease, YIELD_WINDOW_MS, peerSilentAfterMs), now)
                             val deferred = lease.phase == DirectWatchPhase.PHONE_FALLBACK
                             WearSensorClaim.onAcquisitionDeferred(serial, deferred)
                             if (deferred) SensorOwnershipPolicy.Intent.NEVER else ordinaryIntent
                         } else ordinaryIntent
            val globalPending = if (!Applic.isWearable && explicitNode != null && globalGeneration != null &&
                intent == SensorOwnershipPolicy.Intent.YIELD) WearDirectSet.pendingLaneRemaining(explicitNode, serial, globalGeneration) else null
            if (globalPending == 0L && explicitNode != null && globalGeneration != null) {
                // Even a retained pre-route peer report cannot pass the initial
                // deadline. The phone returns the entire assignment atomically.
                if (WearDirectSet.abortOnPhoneFallback(explicitNode, serial, globalGeneration, true) ||
                    !WearDirectSet.acquiredLaneGeneration(explicitNode, serial, globalGeneration)) return@forEach
                // An acquired route's expired cold refresh permits local recovery,
                // but an unconfirmed cached claim cannot delay it any further.
            }
            // A generation proof publishes current peer ownership before it
            // commits the durable first-proof bit under the route monitor.
            // Re-read that peer AFTER pendingLaneRemaining: reconciliation may
            // have captured a pre-proof null above and then observed a newly
            // proved lane, which would otherwise return a successful Direct set.
            val globalYield = !Applic.isWearable && explicitNode != null && globalGeneration != null &&
                intent == SensorOwnershipPolicy.Intent.YIELD
            val decisionNow = if (globalYield) System.currentTimeMillis() else now
            // Grace may keep an already-yielded phone off briefly. It must not
            // stand a collecting phone down again on an explicit negative.
            val decisionGrace = if (releaseState.isReleased(serial)) PEER_STOOD_DOWN_CONFIRM_MS else 0L
            val decisionElapsed = android.os.SystemClock.elapsedRealtime()
            val strictDirect = globalYield && usesCommonPeerEvidence(explicitNode!!, serial)
            val directAlreadyAuthorized = globalYield && companionEnabled && !peerGone &&
                peerProofs.confirmed(explicitNode!!, serial, globalGeneration!!)
            val directProof = if (strictDirect && directAlreadyAuthorized)
                directCurrentProof(explicitNode!!, serial, globalGeneration, decisionNow, decisionElapsed, decisionGrace) else null
            val decisionPeer = if (globalYield) {
                if (strictDirect) directProof?.report
                else if (directAlreadyAuthorized) peerProofs.get(explicitNode!!, serial, decisionNow, decisionGrace) else null
            } else automaticPeer
            // One ongoing lease deadline per lane regardless of who requested it.
            // Initial route ACK/acquisition still uses the separate phase budget.
            val leaseDeadline = directProof?.let { decisionElapsed + it.remainingMs }
                ?: automaticProof?.let { autoElapsed + it.remainingMs } ?: decisionElapsed
            reconcileAt("lease:$id", leaseDeadline, decisionElapsed)
            // A pending global lane uses the route's elapsed budget, not the
            // legacy wall-clock yield timer. A proven lane resumes ordinary
            // ownership-loss arbitration and never reopens initial acquisition.
            val effectiveYield = if (globalYield) {
                yieldWindows.remove(id)
                DirectAcquisitionBudget.yieldUntil(decisionNow, globalPending, peerGone).also {
                    reconcileAt("global:$id", it, decisionNow)
                }
            } else returnUntil ?: yieldDeadline(id, intent, peer, now, peerGone)
            var shouldRead = SensorOwnershipPolicy.shouldReadLocally(
                isPhone = !Applic.isWearable,
                intent = intent,
                localHasConnection = holds,
                localLastReadingMs = (localReadings[id] ?: 0L).let {
                    // Both ends compare on the same second-resolution wire grid.
                    if (automaticProof?.capable == true) it / 1000L * 1000L else it
                },
                peer = if (automaticProof?.capable == true && decisionPeer?.lastReadingMs?.let { it > 0 } == true)
                    decisionPeer.copy(lastReadingMs = maxOf(1L, decisionPeer.lastReadingMs / 1000L * 1000L)) else decisionPeer,
                nowMs = decisionNow,
                peerSilentAfterMs = peerSilentAfterMs,
                yieldUntilMs = effectiveYield,
            )
            if (!Applic.isWearable && intent == SensorOwnershipPolicy.Intent.YIELD && explicitNode != null &&
                globalGeneration != null && shouldRead) {
                if (WearDirectSet.abortOnPhoneFallback(explicitNode, serial, globalGeneration, true) ||
                    !WearDirectSet.acquiredLaneGeneration(explicitNode, serial, globalGeneration)) return@forEach
                // The watch can keep collecting while the phone is away. Resume
                // locally without revoking Direct, then yield on selected-peer proof.
                // Re-read after the route decision in case a reunion raced fallback.
                if (!peerGone && peerProofs.confirmed(explicitNode, serial, globalGeneration)) {
                    val current = directCurrentReport(explicitNode, serial, globalGeneration, System.currentTimeMillis(), decisionGrace)
                    if (current?.hasReadingProof == true &&
                        System.currentTimeMillis() - current.receivedAtMs in 0L..peerSilentAfterMs) shouldRead = false
                }
                if (shouldRead) {
                    if (peerProofs.awaitNextReport(explicitNode, serial, globalGeneration,
                            peerGone, System.currentTimeMillis(), peerSilentAfterMs,
                            strict = strictDirect, cadenceMs = ownershipCadenceMs(serial))) {
                        WearDirectSet.requestAcquiredRefresh(explicitNode, globalGeneration)
                    } else if (!peerGone) {
                        val current = directCurrentReport(explicitNode, serial, globalGeneration, System.currentTimeMillis(), decisionGrace)
                        if (current?.hasReadingProof == true &&
                            System.currentTimeMillis() - current.receivedAtMs in 0L..peerSilentAfterMs) shouldRead = false
                    }
                }
            }
            if (Applic.isWearable) WearDirectSet.watchAcquisitionDeadline(serial)?.let { deadline ->
                reconcileAt("watch-grant:$id", deadline, android.os.SystemClock.elapsedRealtime())
                if (findGatt(serial)?.hasLocallyConnectedGatt() == true) WearDirectSet.reportWatchAcquisitionProgress(serial)
            }
            val revocationDeadline = if (Applic.isWearable) WearDirectSet.watchRevocationDeadline(serial) else null
            revocationDeadline?.let { reconcileAt("watch-revoke:$id", it, android.os.SystemClock.elapsedRealtime()) }
            val released = releaseState.isReleased(serial)
            when {
                // An existing user/Clone pause is not a release performed by
                // ordinary automatic arbitration. Marking it as ours would make
                // a later resume clear the user's pause (including Auto off/on).
                !shouldRead && !released && unassigned && revocationDeadline == null && findGatt(serial)?.pauseRequested() == true -> Unit
                !shouldRead && !released -> release(serial)
                shouldRead && released -> resume(serial)
                // Should be reading it, never stood down from it, and has no
                // connection. Reconnecting only ever happened on the way back
                // from a release, so a device that was armed while the sensor
                // was simply not its own sat here doing nothing at all.
                shouldRead && autoSwitch && !holds -> nudge(serial)
            }
            val scope = if (!shouldRead && releaseState.isReleased(serial)) {
                if (globalYield) directProof?.checkScope(globalGeneration!!, decisionElapsed)
                else automaticProof?.checkScope(0L, autoElapsed)
            } else null
            val plan = leaseChecks.plan(id, serial, scope, decisionElapsed)
            reconcileAt("lease-check:$id", plan.checkAt, decisionElapsed)
            if (scope != null && plan.send != null && android.os.SystemClock.elapsedRealtime() < scope.until)
                MessageSender.sendOwnershipCheckTo(scope.node, OwnershipLeaseCheck.encode(plan.send))
        }
        if (Applic.isWearable) {
            WearDirectSet.retryExpiredWatchAcquisition()
            WearDirectSet.tryWatchRevocations()
        } else WearDirectSet.expirePhoneGrantHolds()
    }

    /**
     * What this device should do with a sensor.
     *
     * The watch always takes what it can: with no assignment it only ends up
     * reading a sensor the phone has stopped reading, which is the automatic
     * "whichever device can reach it" behaviour. The phone stands aside only
     * where the user has actually assigned the sensor to the watch.
     */
    private fun intentFor(serial: String, companionEnabled: Boolean): SensorOwnershipPolicy.Intent =
        resolveSensorOwnershipIntent(
            isWearable = Applic.isWearable,
            companionEnabled = companionEnabled,
            directRequested = Applic.isWearable && WearSensorClaim.prefersSensor(serial),
            assignedToWatch = !Applic.isWearable && assignedToWatch(serial),
        )

    /**
     * Until when this device stays off the sensor.
     *
     * The window opens when the handover starts and closes once it expires; if
     * the watch took the sensor in the meantime the ordinary rules keep the phone
     * off anyway. A failed global Direct set ends the entire request; only the
     * bounded legacy route retains its original periodic retry behavior.
     */
    private fun yieldDeadline(
        id: String,
        intent: SensorOwnershipPolicy.Intent,
        peer: SensorOwnershipPolicy.PeerReport?,
        now: Long,
        peerGone: Boolean = false,
    ): Long {
        val previous = yieldWindows[id]
        val window = resolveYieldWindow(
            intent = intent,
            peerOwns = peer?.hasReadingProof == true,
            peerGone = peerGone,
            startedAtMs = previous?.startedAtMs,
            completed = previous?.completed == true,
            nowMs = now,
            windowMs = YIELD_WINDOW_MS,
            retryIntervalMs = YIELD_RETRY_INTERVAL_MS,
        )
        if (window.startedAtMs == null) yieldWindows.remove(id) else yieldWindows[id] = window
        reconcileAt("phone:$id", window.deadlineMs, now)
        window.logMessage?.let { Log.i(LOG_ID, it.replace("%s", id)) }
        return window.deadlineMs
    }

    /** Whether the user has assigned the sensor to the watch, read from prefs. */
    private fun assignedToWatch(serial: String): Boolean = runCatching {
        WearRoutingRequest.directNodes().any { node -> WearRoutingRequest.effectiveAssignedSensors(node).any { SensorIdentity.matches(it, serial) } }
    }.getOrDefault(false)

    /**
     * Upgrade recovery for builds that switched Wear off but left a direct
     * assignment and a paused driver behind. A stale direct request is the
     * evidence that this pause belonged to handoff; ordinary user-paused
     * sensors are left alone.
     */
    private fun recoverDisabledCompanionRouting() {
        if (Applic.isWearable || MessageSender.outgoingAllowed()) return
        val context = Applic.app ?: return
        val prefs = context.getSharedPreferences(
            "wear_routing_request",
            android.content.Context.MODE_PRIVATE,
        )
        val directNodes = WearRoutingRequest.directNodes().filter { it.isNotBlank() }
        if (directNodes.isEmpty()) return

        val assignedSensors = directNodes.flatMap(WearRoutingRequest::assignedSensors).distinctBy(::key)
        directNodes.forEach { nodeId -> MessageSender.sendDirectSensorStop(nodeId) }
        val editor = prefs.edit()
        directNodes.forEach { nodeId ->
            editor.putBoolean("direct.$nodeId", false)
            editor.remove("sensor.$nodeId")
        }
        editor.apply()

        peerReports.clear()
        peerProofs.clear()
        peerSerials.clear()
        peerOwnsFalseSinceMs.clear()
        yieldWindows.clear()
        assignedSensors.forEach { serial ->
            val id = key(serial)
            synchronized(receiptLock) {
                releaseState.resumeKey(id)
                sourceLaneReleases.remove(id)
            }
            findGatt(serial)?.let { gatt ->
                gatt.finishApplicationRelease()
                gatt.setPause(false)
            }
        }
        Applic.setbluetooth(context, true)
        UiRefreshBus.requestStatusRefresh()
        Log.i(
            LOG_ID,
            "recovered ${assignedSensors.size} phone sensor(s) from stale disabled-Wear routing",
        )
    }

    private fun release(serial: String) {
        // Mark first. A callback may be created after this reconciliation; it
        // must still be unable to connect.
        val id = key(serial)
        synchronized(receiptLock) {
            releaseState.releaseKey(id)
            // Old readings prove nothing about holding it later; retain only
            // the sample high-water so a retransmission cannot count as new.
            localReadingSeenAt.remove(id)
            localReadings.remove(id)
        }
        Log.i(LOG_ID, "standing down from $serial: the other device is reading it")
        val callbacks = matchingPhysicalCallbacks(serial)
        if (callbacks.isNullOrEmpty()) {
            // Legacy nonphysical/absent drivers retain their old pause path;
            // they cannot certify a physical source release for handoff.
            findGatt(serial)?.let { gatt ->
                runCatching { gatt.setPause(true); gatt.disconnect() }
                    .onFailure { Log.stack(LOG_ID, "release($serial)", it) }
            }
            return
        }
        // Don't expose the cohort until each release attempt has run. A
        // terminal callback during one attempt cannot authorize another.
        sourceLaneReleases.remove(id)
        callbacks.forEach { gatt ->
            runCatching { gatt.beginApplicationRelease() }
                .onFailure { Log.stack(LOG_ID, "release($serial)", it) }
        }
        sourceLaneReleases[id] = SourceLaneRelease(callbacks)
    }

    private fun matchingPhysicalCallbacks(serial: String): List<SuperGattCallback>? = runCatching {
        SensorBluetooth.mygatts().filter { it.usesBluetoothDiscovery() && SensorIdentity.matches(it.SerialNumber, serial) }
    }.getOrNull()

    /** Scoped source application release, not evidence that the remote radio
     * or another app has dropped its connection. A later roster/route change
     * must not make an earlier transport release appear to authorize it. */
    internal fun sourceLaneQuiescedForHandoff(serial: String): Boolean {
        val id = key(serial)
        if (!releaseState.isReleasedKey(id)) return false
        val release = sourceLaneReleases[id] ?: return false
        val current = matchingPhysicalCallbacks(serial) ?: return false
        if (current.any { callback -> release.callbacks.none { it === callback } }) return false
        return release.callbacks.isNotEmpty() && release.callbacks.all { it.applicationReleaseComplete() } &&
            sourceLaneReleases[id] === release && releaseState.isReleasedKey(id)
    }

    /** Called under a driver monitor; never acquire a route/registry lock here. */
    @JvmStatic
    fun onSourceTransportQuiescenceChanged(serial: String) {
        if (started) executor.execute { runCatching {
            if (hasStoodDown(serial)) reconcile()
        }.onFailure { Log.stack(LOG_ID, "source quiescence", it) } }
    }

    private fun resume(serial: String, reason: String = "the other device is no longer reading it") {
        val id = key(serial)
        if (!Applic.isWearable) {
            val until = WearDirectSet.phoneAcquisitionFenceUntil(serial)
            if (until > 0L) {
                reconcileAt("grant-hold:$id", until, android.os.SystemClock.elapsedRealtime())
                return
            }
        }
        val sourceRelease = synchronized(receiptLock) {
            releaseState.resumeKey(id)
            sourceLaneReleases.remove(id)
        }
        if (!Applic.isWearable && autoSwitchEnabled() && assignedToWatch(serial) &&
            !runCatching { Natives.getusebluetooth() }.getOrDefault(true)
        ) {
            // Recover a disabled native radio left by an older build’s direct
            // claim, but only on the actual transition back to this phone.
            MessageReceiver.runNativeOp("restore phone radio for hand-back") {
                if (autoSwitchEnabled() && assignedToWatch(serial) && !Natives.getusebluetooth() &&
                    !releaseState.isReleased(serial)) Applic.app?.let { Applic.setbluetooth(it, true) }
            }
        }
        val callbacks = if (sourceRelease != null) matchingPhysicalCallbacks(serial).orEmpty()
            else listOfNotNull(findGatt(serial))
        if (callbacks.isEmpty()) {
            // Nothing to reconnect: this device has no driver for the sensor, so
            // arbitration handing it over here achieves nothing. On a watch that
            // means Bluetooth was never brought up, or the sensor's record never
            // arrived — both of which look exactly like "it just stalled".
            Log.w(LOG_ID, "cannot take $serial back ($reason): no local driver for it")
            return
        }
        Log.i(LOG_ID, "taking $serial back: $reason")
        callbacks.forEach { gatt ->
            runCatching {
                val ownsPause = if (sourceRelease != null) gatt.finishApplicationRelease() else true
                // Don't undo a manual pause on another callback with the same identity.
                if (ownsPause || !gatt.pauseRequested()) {
                    gatt.setPause(false)
                    gatt.connectDevice(RESUME_DELAY_MS)
                }
            }.onFailure { Log.stack(LOG_ID, "resume($serial)", it) }
        }
    }

    /**
     * Ask an idle driver to try the sensor again.
     *
     * SuperGattCallback.reconnect rate-limits itself — it does nothing while a
     * connection attempt is less than a minute old or a reading is still fresh —
     * so this is safe to call from every reconciliation.
     */
    private fun nudge(serial: String) {
        val gatt = findGatt(serial)
        if (gatt == null) {
            // Nothing here can read this sensor: on a watch that means Bluetooth
            // never came up or the sensor's record never arrived. Said once per
            // sensor — every reconciliation hits this for a sensor only the peer
            // has a driver for, and it filled a trace with 205 copies.
            if (driverlessReported.add(key(serial))) {
                Log.w(LOG_ID, "should be reading $serial but there is no local driver for it")
            }
            return
        }
        driverlessReported.remove(key(serial))
        // Paused, and not by us (a release goes through resume()): the user's
        // pause button, Clone, or a sensor being torn down. Automatic switching
        // used to clear that pause on its next pass and connect anyway.
        if (gatt.pauseRequested()) return
        // Already linked: reconnect() would only tear down a working connection.
        if (gatt.hasLocallyConnectedGatt()) return
        runCatching {
            gatt.reconnect(System.currentTimeMillis())
        }.onFailure { Log.stack(LOG_ID, "nudge($serial)", it) }
    }

    private fun resumeReleasedSensors(reason: String) {
        val releasedByKey = LinkedHashMap<String, String>()
        releaseState.releasedSerials().forEach { serial -> releasedByKey[key(serial)] = serial }
        sensors().forEach { serial ->
            if (releaseState.isReleased(serial)) releasedByKey[key(serial)] = serial
        }
        releasedByKey.values.forEach { resume(it, reason) }
    }

    private fun forgetPeerReport(serial: String) {
        peerProofs.forget(serial)
        val matchingKeys = peerSerials.entries
            .filter { (id, spelling) -> id == key(serial) || SensorIdentity.matches(spelling, serial) }
            .map { it.key }
            .toMutableSet()
        matchingKeys.add(key(serial))
        matchingKeys.forEach { id ->
            peerReports.remove(id)
            peerSerials.remove(id)
            peerOwnsFalseSinceMs.remove(id)
        }
    }

    /**
     * Every sensor either device might be reading.
     *
     * Deriving this from local connections alone meant a device with no driver
     * for a sensor said nothing about it at all — and silence is what the other
     * side treats as "gone", so the peer could never learn the difference
     * between "I do not hold it" and "I am not here". Both ends therefore answer
     * about the union: what they hold, what the store knows, and whatever the
     * peer has mentioned.
     */
    private fun sensors(): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        fun add(candidate: String?) {
            val serial = candidate?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
            if (seen.add(key(serial))) out.add(serial)
        }
        runCatching {
            SensorBluetooth.mygatts()?.forEach { add(it.SerialNumber) }
        }
        runCatching { Natives.activeSensors() }.getOrNull()?.forEach(::add)
        peerSerials.values.forEach(::add)
        return out
    }

    private fun findGatt(serial: String): SuperGattCallback? = runCatching {
        SensorBluetooth.mygatts()?.firstOrNull { SensorIdentity.matches(it.SerialNumber, serial) }
    }.getOrNull()

    /** Whether the peer currently says it is reading [serial]. */
    @JvmStatic
    fun peerReportsOwning(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        val now = System.currentTimeMillis()
        val unassigned = intentFor(target, true) == SensorOwnershipPolicy.Intent.TAKE
        if (autoSwitchEnabled() && unassigned) {
            return !peerGone(true) && autoPeerProof(target, now) != null
        }
        val peer = peerReportFor(target) ?: return false
        val silentAfter = if (autoSwitchEnabled()) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        if (now - peer.receivedAtMs > silentAfter) return false
        // Inside the stand-down grace the peer still counts as reading it, the
        // same as arbitration treats it (read-only: no window is consumed here).
        return peer.owns ||
            !resolvePeerStandDownConfirmed(standDownSinceFor(target), now, PEER_STOOD_DOWN_CONFIRM_MS)
    }

    /** See [resolveLocalOwnershipProof]. */
    private fun holdsSensor(serial: String, nowMs: Long = System.currentTimeMillis()): Boolean = runCatching {
        if (localBluetoothUnavailable) return@runCatching false
        val matching = SensorBluetooth.mygatts()
            ?.filter { SensorIdentity.matches(it.SerialNumber, serial) }
            .orEmpty()
        if (matching.isEmpty()) return@runCatching false
        resolveLocalOwnershipProof(
            released = releaseState.isReleased(serial),
            gattConnected = matching.any { it.hasLocallyConnectedGatt() },
            connectsPerReading = matching.any { it.connectsPerReading() },
            lastLocalReadingSeenAtMs = localReadingSeenAt[key(serial)]?.arrivalTimeMs,
            nowMs = nowMs,
            perReadingFreshMs = PER_READING_OWNERSHIP_FRESH_MS,
            connectedStaleMs = CONNECTED_OWNERSHIP_STALE_MS,
        )
    }.getOrDefault(false)

    // ---------------------------------------------------------------- wire

    private const val VERSION = 1

    // The existing v1 decoder permits trailing bytes. Send this optional
    // availability-only marker solely to negotiated common peers. It prevents
    // asymmetric capability negotiation from misreading a modern negative as
    // an explicit legacy stand-down.
    private const val COMMON_STATUS_MARKER: Byte = 0x43
    private data class OwnershipFrame(val report: Triple<String, Boolean, Long>, val commonStatus: Boolean)

    private fun encode(serial: String, owns: Boolean, lastReadingMs: Long, commonStatus: Boolean = false): ByteArray {
        val serialBytes = serial.toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(1 + 1 + 1 + serialBytes.size + 8 + if (commonStatus) 1 else 0)
            .put(VERSION.toByte())
            .put(if (owns) 1 else 0)
            .put(serialBytes.size.toByte())
            .put(serialBytes)
            .putLong(lastReadingMs)
            .apply { if (commonStatus) put(COMMON_STATUS_MARKER) }
            .array()
    }

    /** [serial, owns, lastReadingMs], or null when malformed. */
    internal fun decode(data: ByteArray?): Triple<String, Boolean, Long>? = decodeOwnershipFrame(data)?.report

    private fun decodeOwnershipFrame(data: ByteArray?): OwnershipFrame? {
        val bytes = data ?: return null
        if (bytes.size < 11) return null
        val buffer = ByteBuffer.wrap(bytes)
        if (buffer.get().toInt() != VERSION) return null
        val owns = buffer.get().toInt() != 0
        val length = buffer.get().toInt() and 0xFF
        if (length == 0 || buffer.remaining() < length + 8) return null
        val serialBytes = ByteArray(length)
        buffer.get(serialBytes)
        val serial = String(serialBytes, StandardCharsets.UTF_8)
        if (!SensorIdentity.isUsableSensorId(serial)) return null
        val sample = buffer.long
        // Unknown v1 extensions must not be interpreted as legacy Return.
        return OwnershipFrame(Triple(serial, owns, sample), buffer.hasRemaining())
    }
}
