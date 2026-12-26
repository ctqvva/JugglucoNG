package tk.glucodata

import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import tk.glucodata.drivers.aidex.AiDexManagedSensorIdentityAdapter
import tk.glucodata.drivers.libre3.Libre3Persistence
import tk.glucodata.drivers.icanhealth.ICanHealthDriver
import tk.glucodata.drivers.sibionics.SibionicsBleManager
import tk.glucodata.drivers.sibionics.SibionicsPeerTimeline
import tk.glucodata.drivers.sibionics.SibionicsPeerTimes
import tk.glucodata.Log.doLog
import tk.glucodata.wear.WearHistoryRepair

/**
 * Wear Sync v2: the plan-of-record replacement for the legacy mirror tunnel.
 * One mechanism carries live values and history backfill in either direction:
 * the receiver asks for everything since a timestamp, the current owner answers
 * with ordered [time, auto*10, raw*10] chunks, and the receiver writes them
 * through its idempotent history path. Tail pushes use the same wire format, so
 * repeats are harmless. Optional history repair compares bounded per-sensor
 * coverage using the same request and chunk paths.
 *
 * Wire format (big-endian), version 1:
 *  request  (receiver→owner, SYNC2_REQ_PATH):  [u8 ver][i64 fromSec]
 *  chunk    (owner→receiver, SYNC2_CHUNK_PATH):
 *   [u8 ver][u8 flags bit0=final, bit4=live watch tail end][u16 count][u8 serialLen][serial utf8]
 *   [count × (i64 timeSec, i32 auto10, i32 raw10)]
 *  calibration (phone→watch, SYNC2_CAL_PATH): see [WearCalibrationPayload].
 *
 * The wire carries source readings. The calibration payload supplies both mode
 * configurations and the phone's fitting unit so the watch can reproduce the
 * same unit-sensitive calculation rather than applying a second approximation.
 */
object WearSync2 {
    private const val LOG_ID = "WearSync2"

    /** Bounds the message volume when several sensors are running at once. */
    private const val MAX_SERVED_SENSORS = WearHistoryRepair.MAX_SENSORS
    private const val VERSION = 1
    // Older v1 receivers ignore this previously unused bit. It annotates
    // the sender's final accepted local reading, not the overlapping history.
    private const val FLAG_WATCH_LIVE_END = 16
    private const val MAX_TRIPLES_PER_CHUNK = 360 // ~8.6KB; smaller messages survive better
    // After the triples: "L3GZ" and the Libre 3 grid the readings are dated on (Libre3LifeCount).
    // Earlier builds read exactly the triples and ignore it.
    private const val LIBRE3_GRID_TRAILER = 0x4C33475A
    // Optional sealed historical display trailer ("SDV1"): lets the phone carry frozen display
    // values (ReadingDisplay) without breaking older watches, which ignore trailing bytes.
    private const val SEALED_DISPLAY_TRAILER = 0x53445631
    private const val SEALED_FLAG_FREEZE_ENABLED = 1
    private const val SEALED_ENTRY_BYTES = 7 // u16 indexInChunk + i32 sealedMgdl10 + i8 viewMode
    private const val SOURCE_ORIGIN_TRAILER = 0x4F524731 // ORG1
    private const val REPAIR_TICKET_TRAILER = 0x48525431 // HRT1
    private const val ICAN_LIFECYCLE_TRAILER = 0x49434C31 // ICL1
    private const val TAIL_TRIPLES = 8
    private const val PUSH_THROTTLE_MS = 45_000L
    // A sensor runs for weeks; a 24h horizon meant the watch could never show
    // more than the last day no matter how often it synced.
    private const val BACKFILL_HORIZON_SEC = 14L * 24L * 3600L
    private const val INCREMENTAL_OVERLAP_SEC = 15L * 60L
    private const val REMOVAL_TOMBSTONE_MS = 10L * 60L * 1000L
    // A full horizon is ~9000 readings in 26 messages. It is worth sending when
    // the watch may be missing history, and pure waste otherwise — it was being
    // re-sent on every app open and every calibration edit.
    private const val DEEP_SERVE_MIN_INTERVAL_MS = 30L * 60L * 1000L
    private const val MGDL_PER_MMOL = 18.0182

    /** Context the arrow needs; matches what the display surfaces use. */
    private const val TREND_WINDOW_MS = 35L * 60L * 1000L

    private val executor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "WearSync2").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val lastServedMs = AtomicLong(0L)
    private val lastServedChunkCount = AtomicLong(0L)
    private val calibrationWireRevision = AtomicLong(0L)
    // Only the sync executor touches these.
    private var lastDeepServeMs = 0L
    private var lastDeepAttemptMs = 0L
    private val pendingSealSyncFromSec = AtomicLong(Long.MAX_VALUE)
    private val sealSyncScheduled = AtomicBoolean(false)
    private val liveTailQueue = WearTailPushCoalescer(PUSH_THROTTLE_MS, MAX_SERVED_SENSORS)
    private val watchLiveReceipts = WearLiveReadingReceipts { serial ->
        (SensorIdentity.canonicalSensorId(serial) ?: serial).lowercase(java.util.Locale.ROOT)
    }

    internal fun watchReadingArrivalMs(serial: String?, sampleMs: Long): Long? =
        watchLiveReceipts.arrivalFor(serial, sampleMs)
    private val removalTombstones = ConcurrentHashMap<String, Long>()
    // Accessed only by the sync executor.
    private var pendingRepair: Pair<String, WearHistoryRepair.Exchange>? = null
    private var repairPeer: String? = null
    private var repairContinuation: ScheduledFuture<*>? = null
    private val repairScheduled = AtomicBoolean(false)

    private class RepairReply(val nodeId: String, val request: WearHistoryRepair.Exchange) {
        val offered = LinkedHashMap<String, Set<Long>>()
    }

    // ---- phone side ----

    /** Called by the existing main reading dispatch (including its external follower path). */
    @JvmStatic
    fun pushTail(serial: String?, sampleMs: Long) {
        val id = serial?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        // Discovery is asynchronous. Keep the latest accepted lanes for a
        // temporarily absent peer without sending while the user disabled
        // the companion. Each offer expires at its own original deadline.
        if (!wearCompanionEnabled() || !MessageSender.outgoingAllowed()) return
        val delay = liveTailQueue.offer(
            (SensorIdentity.canonicalSensorId(id) ?: id), sampleMs, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            minOf(Notify.glucosetimeout, TAIL_TRIPLES * 60_000L),
        ) ?: return
        scheduleLiveTail(delay)
    }

    /** A secondary sensor can own local acquisition without owning alarms or exchange outputs. */
    @JvmStatic
    fun pushLocalTail(serial: String?, sampleMs: Long) {
        val id = serial?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        // This is transport, not another live publication. A replay, virtual
        // follower or a peer import cannot establish local receipt/ownership.
        if (!SensorOwnershipRuntime.readsLocally(id) ||
            !SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(id, sampleMs / 1000L, 2 * PUSH_THROTTLE_MS)
        ) return
        pushTail(id, sampleMs)
    }

    private fun scheduleLiveTail(delayMs: Long) {
        executor.schedule({
            val wake = liveTailQueue.wake(SystemClock.elapsedRealtime())
            wake.delayMs?.let(::scheduleLiveTail)
            if (wake.attempts.isNotEmpty()) sendLiveTail(wake.attempts)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun sendLiveTail(attempts: List<WearTailPushCoalescer.Attempt>) {
        val settled = HashSet<WearTailPushCoalescer.Attempt>()
        var rosterServed = false
        try {
            if (!wearCompanionEnabled() || !MessageSender.outgoingAllowed()) {
                settled += attempts
                return
            }
            if (MessageSender.getMessageSender() == null || MessageSender.historyPeerUnreachable()) return
            val pending = attempts.filter { liveTailQueue.isCurrent(it, SystemClock.elapsedRealtime()) }
            if (pending.isEmpty()) return
            settled += pending.filter { isRemovedForRepair(it.serial) }
            val ready = pending.filterNot { it in settled }
            if (ready.isEmpty()) return

            val includeRoster = ready.any { it.includeRoster }
            val byLane = ready.groupBy { liveTailKey(it.serial) }
            val primary = runCatching { SensorIdentity.resolveMainSensor() }.getOrNull()
            val primaryKey = primary?.let(::liveTailKey)
            val serials = serveSerials(includeWarmupICan = true, offered = ready.map { it.serial },
                includeRoster = includeRoster, primary = primary)
            rosterServed = includeRoster && primaryKey == null
            for (serial in serials) {
                val key = liveTailKey(serial)
                val offered = byLane[key].orEmpty()
                val current = offered.filter { liveTailQueue.beginTransport(it, SystemClock.elapsedRealtime()) }
                if (offered.isNotEmpty() && current.isEmpty()) continue
                val completed = runCatching {
                    serveSensorSince(serial, tailStartSec(), liveTail = true,
                        requiredWireSeconds = current.mapTo(HashSet()) { it.wireSec })
                }.onFailure { Log.stack(LOG_ID, "pushTail", it) }.getOrDefault(false)
                if (completed) settled += current
                if (includeRoster && key == primaryKey) rosterServed = completed
            }
            if (!Applic.isWearable) SensorDisplayName.pushIfChanged()
        } catch (e: Throwable) {
            Log.stack(LOG_ID, "pushTail", e)
        } finally {
            liveTailQueue.complete(attempts, settled, rosterServed, SystemClock.elapsedRealtime())?.let(::scheduleLiveTail)
        }
    }

    private fun liveTailKey(serial: String): String =
        (SensorIdentity.canonicalSensorId(serial) ?: serial).lowercase(java.util.Locale.ROOT)

    internal fun lastTailOfferForTests(serial: String): Long = liveTailQueue.lastOfferForTests(SensorIdentity.canonicalSensorId(serial) ?: serial)

    /** Tell the watch a sensor was removed on the phone. */
    @JvmStatic
    fun pushRemoval(serial: String?) {
        if (Applic.isWearable || serial.isNullOrBlank() || !wearCompanionEnabled()) return
        executor.execute {
            runCatching {
                val serialBytes = serial.toByteArray(Charsets.UTF_8)
                val buf = ByteBuffer.allocate(2 + serialBytes.size)
                buf.put(VERSION.toByte())
                buf.put(serialBytes.size.toByte())
                buf.put(serialBytes)
                MessageSender.sendSyncMessage(WearMessagePath.SYNC2_REMOVE, buf.array())
                SensorDisplayName.pushIfChanged()
                if (doLog) Log.i(LOG_ID, "pushed removal of $serial")
            }.onFailure { Log.stack(LOG_ID, "pushRemoval", it) }
        }
    }

    /** Watch side: mirror a phone-side sensor removal. */
    @JvmStatic
    fun onRemove(data: ByteArray?) {
        executor.execute {
            runCatching {
                val buf = ByteBuffer.wrap(data ?: return@execute)
                if (buf.get().toInt() != VERSION) return@execute
                val len = buf.get().toInt() and 0xFF
                val serialBytes = ByteArray(len); buf.get(serialBytes)
                val serial = String(serialBytes, Charsets.UTF_8)
                if (serial.isEmpty()) return@execute
                removeSensorRecord(serial)
            }.onFailure { Log.stack(LOG_ID, "onRemove", it) }
        }
    }

    /**
     * Drops a sensor the watch holds on its own.
     *
     * A sensor the watch connected to directly after a handoff exists nowhere
     * else, so the phone can never tell it to go away — the only way to be rid of
     * it was to clear the watch app's data.
     */
    @JvmStatic
    fun forgetSensorLocally(serial: String?) {
        val target = serial?.trim().orEmpty()
        if (target.isEmpty()) return
        executor.execute {
            runCatching {
                Log.i(LOG_ID, "forgetting $target on this device")
                removeSensorRecord(target)
            }.onFailure { Log.stack(LOG_ID, "forgetSensorLocally", it) }
        }
    }

    private fun removeSensorRecord(serial: String) {
        run {
            run {
                // Resolve this while the managed record still exists; after it
                // is removed, a native short alias (for example P225043JMV)
                // can no longer be related back to SIBI:P225043JMV safely.
                val removedWasCurrent = SensorIdentity.matches(SensorIdentity.resolveMainSensor(), serial)
                removalTombstones[removalKey(serial)] = System.currentTimeMillis()
                WearSealedDisplayStore.clearSensor(serial)
                WearICanLifecycleStore.clear(Applic.app, serial)
                tk.glucodata.drivers.ManagedSensorIdentityRegistry.removePersistedSensor(Applic.app, serial)
                // removePersistedSensor finishes the managed driver's native
                // mirror. Remove any live callback as well, then reconcile so
                // neither the Sensors screen nor dashboard can retain it.
                SensorBluetooth.sensorEnded(serial)
                runCatching {
                    if (removedWasCurrent || SensorIdentity.matches(Natives.lastsensorname(), serial)) {
                        val replacement = SensorBluetooth.resolveReplacementSensorSerial(serial)
                        SensorBluetooth.setCurrentSensorSelection(replacement ?: "")
                    }
                }
                SensorBluetooth.updateDevices()
                UiRefreshBus.requestSyncedDataRefresh()
                if (doLog) Log.i(LOG_ID, "removed $serial")
            }
        }
    }

    /** Serve the full backfill horizon (fresh-watch bootstrap). */
    @JvmStatic
    fun serveAll() {
        // Fresh-watch bootstrap: always worth it.
        executor.execute {
            runCatching {
                if (!wearCompanionEnabled()) return@execute
                serveDeep(force = true, fromSec = sanitizeFrom(0L))
            }.onFailure { Log.stack(LOG_ID, "serveAll", it) }
        }
    }

    /** Re-send both the calibration state and the calibrated full horizon after a phone edit. */
    @JvmStatic
    fun onCalibrationChanged() {
        if (Applic.isWearable) return
        executor.execute {
            runCatching {
                if (!wearCompanionEnabled()) return@execute
                // Calibration changes every stored value, so the horizon does
                // have to go again — but not once per keystroke of an edit.
                if (!serveDeep(force = false, fromSec = sanitizeFrom(0L))) serveSince(tailStartSec())
            }.onFailure { Log.stack(LOG_ID, "onCalibrationChanged", it) }
        }
    }

    /**
     * Re-send sealed display state from [fromSec] forward after freeze, seal-grace, or
     * recorded-display invalidation changes on the phone.
     *
     * Repeated edits coalesce into a single serve covering the earliest affected minute,
     * live tail pushes interleave between chunks so fresh glucose readings are not stalled,
     * and any mid-transfer drop stays pending so the watch's next routine `SYNC2_REQ`
     * automatically recovers the remaining seal updates.
     */
    @JvmStatic
    @JvmOverloads
    fun onSealPolicyChanged(fromSec: Long = 0L) {
        if (Applic.isWearable) return
        recordPendingSealSync(fromSec)
        schedulePendingSealSync()
    }

    internal fun recordPendingSealSync(fromSec: Long): Long {
        val sanitized = sanitizeFrom(fromSec)
        return pendingSealSyncFromSec.updateAndGet { current -> minOf(current, sanitized) }
    }

    internal fun pendingSealSyncFromSecForTests(): Long = pendingSealSyncFromSec.get()

    internal fun clearPendingSealSyncForTests() {
        pendingSealSyncFromSec.set(Long.MAX_VALUE)
        sealSyncScheduled.set(false)
        liveTailQueue.clearForTests()
    }

    private fun schedulePendingSealSync() {
        if (!sealSyncScheduled.compareAndSet(false, true)) return
        executor.execute { drainPendingSealSync() }
    }

    private fun drainPendingSealSync() {
        var failed = false
        try {
            while (true) {
                val target = pendingSealSyncFromSec.getAndSet(Long.MAX_VALUE)
                if (target == Long.MAX_VALUE) break
                if (!wearCompanionEnabled()) break
                val completed = runCatching {
                    serveSince(target, allowTailInterleave = true)
                }.onFailure { Log.stack(LOG_ID, "onSealPolicyChanged", it) }.getOrDefault(false)
                if (!completed) {
                    failed = true
                    pendingSealSyncFromSec.updateAndGet { current -> minOf(current, target) }
                    break
                }
            }
        } finally {
            sealSyncScheduled.set(false)
            if (!failed && pendingSealSyncFromSec.get() != Long.MAX_VALUE) {
                schedulePendingSealSync()
            }
        }
    }

    /** Handle an incoming request from the watch. */
    @JvmStatic
    fun onRequest(data: ByteArray?, nodeId: String? = null): Boolean {
        // The optional byte after the start asks for the full horizon even when one went
        // out less than DEEP_SERVE_MIN_INTERVAL_MS ago; a request without it is the older,
        // shorter form. The only sender is a watch that has just moved its mirrored copy of
        // a Dexcom aside (ManagedSensorHandoff), so it is a one-off, not a way round the
        // throttle: it costs one extra full serve (~9000 readings, ~26 messages) and
        // restarts the spacing window like any other full serve.
        val (fromSec, force) = runCatching {
            val buf = ByteBuffer.wrap(data ?: return false)
            if (buf.get().toInt() != VERSION) return false
            val from = buf.long
            val forced = buf.hasRemaining() && buf.get().toInt() != 0
            if (buf.hasRemaining()) {
                val request = WearHistoryRepair.decode(buf) ?: return true
                if (nodeId != null) {
                    MessageSender.noteWearHistoryRequester(nodeId)
                    executor.execute {
                        runCatching { serveRepair(nodeId, request) }.onFailure { Log.stack(LOG_ID, "serveRepair", it) }
                    }
                }
                return true
            }
            from to forced
        }.getOrNull() ?: return false
        nodeId?.let(MessageSender::noteWearHistoryRequester)
        executor.execute {
            runCatching {
                val pendingSeal = pendingSealSyncFromSec.getAndSet(Long.MAX_VALUE)
                val hasPendingSeal = pendingSeal != Long.MAX_VALUE
                if (hasPendingSeal) {
                    val effectiveFrom = minOf(sanitizeFrom(fromSec), pendingSeal)
                    val completed = serveSince(effectiveFrom, allowTailInterleave = true)
                    if (!completed) {
                        pendingSealSyncFromSec.updateAndGet { current -> minOf(current, pendingSeal) }
                    }
                    return@runCatching
                }
                val requestedHorizon = fromSec <= System.currentTimeMillis() / 1000L - BACKFILL_HORIZON_SEC + 60L
                val from = sanitizeFrom(fromSec)
                if (!requestedHorizon) serveSince(from)
                else if (!serveDeep(force, from)) serveSince(tailStartSec())
            }.onFailure { Log.stack(LOG_ID, "onRequest", it) }
        }
        return false
    }

    private fun tailStartSec(): Long = System.currentTimeMillis() / 1000L - TAIL_TRIPLES * 60L

    private fun sanitizeFrom(fromSec: Long): Long {
        val floor = System.currentTimeMillis() / 1000L - BACKFILL_HORIZON_SEC
        return fromSec.coerceAtLeast(floor)
    }

    /** Returns true if a deep transfer was attempted, whether or not it completed. */
    private fun serveDeep(force: Boolean, fromSec: Long): Boolean {
        if (!allowDeepServe(force)) return false
        lastDeepAttemptMs = System.currentTimeMillis()
        if (serveSince(fromSec, allowTailInterleave = true)) {
            lastDeepServeMs = System.currentTimeMillis()
        }
        return true
    }

    private fun allowDeepServe(force: Boolean): Boolean {
        val allowed = deepServeAllowed(
            System.currentTimeMillis(), lastDeepAttemptMs, lastDeepServeMs, force,
        )
        if (!allowed && doLog) Log.i(LOG_ID, "deep serve cooling down")
        return allowed
    }

    internal fun deepServeAllowed(nowMs: Long, lastAttemptMs: Long, lastCompleteMs: Long, force: Boolean): Boolean =
        force || (
            (lastCompleteMs == 0L || nowMs - lastCompleteMs >= DEEP_SERVE_MIN_INTERVAL_MS) &&
                (lastAttemptMs == 0L || nowMs - lastAttemptMs >= 60_000L)
            )

    /**
     * Whether there is a companion to serve at all.
     *
     * A serve is not cheap: a Room history read over the whole horizon, a calibration pass across
     * every point, then up to 56 chunk messages spaced 400 ms apart. All of it ran on every
     * reading dispatch regardless of whether Wear OS was switched on, because the only thing that
     * knew — [MessageSender.sendSyncMessage] returning false with no transport — is the last call
     * made. A 2026-08-07 trace on a phone that never enabled the companion has 71 serves, one of
     * them 20145 triples: about 22 s of executor work and 56 dropped messages, once a minute.
     */
    private fun wearCompanionEnabled(): Boolean =
        runCatching { Applic.useWearos() }.getOrDefault(false)

    /**
     * Every sensor worth sending, freshest first.
     *
     * Only the phone's "main" sensor used to be served, so with two sensors
     * running the watch could never see the other one at all — and if the main
     * one happened to be the stale one, the watch sat on an hour-old reading
     * while the live sensor was never mentioned.
     */
    private fun serveSerials(
        includeWarmupICan: Boolean = false, offered: List<String> = emptyList(), includeRoster: Boolean = true,
        primary: String? = runCatching { SensorIdentity.resolveMainSensor() }.getOrNull(),
    ): List<String> {
        val byKey = LinkedHashMap<String, String>()
        fun add(candidate: String?): String? {
            val serial = candidate?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return null
            val canonical = SensorIdentity.canonicalSensorId(serial) ?: serial
            val key = canonical.lowercase(java.util.Locale.ROOT)
            byKey.putIfAbsent(key, canonical)
            return key
        }
        val primaryKey = primary?.let(::add)
        runCatching { Natives.activeSensors() }.getOrNull()?.forEach(::add)
        runCatching { Natives.lastsensorname() }.getOrNull()?.let(::add)
        if (includeWarmupICan && !Applic.isWearable) {
            // An activated iCan may not have produced a native poll yet. It still
            // has lifecycle metadata to share, without making up a reading.
            SensorBluetooth.mygatts().filter { it is ICanHealthDriver }.forEach { add(it.SerialNumber) }
        }
        if (offered.isEmpty()) return byKey.values.take(MAX_SERVED_SENSORS)
        // Reserve capacity for exactly the lanes whose accepted events woke us;
        // their durable history need not appear in the native active roster.
        // Keep normal wire order for included roster lanes: legacy receivers can
        // adopt the first sensor when they don't have a selection yet.
        val requested = offered.filterNot(::isRemovedForRepair).mapNotNull(::add)
        // Preserve the actual primary even when four secondary offers compete
        // for the radio batch. Unserved offers stay pending for the next wake.
        // Subsequent retries after the initial primary transfer contain only
        // their unsent lanes; never replay successful siblings just to retry.
        val selected = (if (includeRoster) listOfNotNull(primaryKey) + requested + byKey.keys else requested)
            .distinct().take(MAX_SERVED_SENSORS).toSet()
        return byKey.filterKeys { it in selected }.values.toList()
    }

    private fun repairSerials(window: WearHistoryRepair.Window): List<String> =
        (Natives.wearHistorySensors(window.start, window.end).orEmpty().toList() + serveSerials())
            .filter { SensorIdentity.isUsableSensorId(it) }
            .map { SensorIdentity.canonicalSensorId(it) ?: it }
            .distinctBy { it.lowercase() }
            .filterNot(::isAiDexForRepair)
            .filterNot(::isRemovedForRepair)
            .take(MAX_SERVED_SENSORS)

    private fun isAiDexForRepair(serial: String): Boolean =
        AiDexManagedSensorIdentityAdapter.isManagedSensorId(serial) ||
            AiDexManagedSensorIdentityAdapter.isManagedSensorId(Natives.resolveFullSensorName(serial))

    private fun isRemovedForRepair(serial: String): Boolean =
        shouldIgnoreRemovedSensor(serial) ||
            Natives.sensorRemovedByFullName(Natives.resolveFullSensorName(serial) ?: serial)

    private fun serveRepair(nodeId: String, request: WearHistoryRepair.Exchange) {
        val now = System.currentTimeMillis() / 1000L
        if (!wearCompanionEnabled() || request.window.start < sanitizeFrom(0L) || request.window.end > now) return
        val reply = RepairReply(nodeId, request)
        // A live tail may pass a missed chunk. The receipt only lists samples
        // offered by this request, and the watch checks its store independently.
        for (serial in repairSerials(request.window)) {
            if (!serveSensorSince(serial, request.window.start, allowTailInterleave = true, repair = reply)) return
        }
        val body = WearHistoryRepair.encode(request.copy(stamps = reply.offered, firstWritable = emptyMap()))
        MessageSender.sendHistoryRepairTo(
            nodeId, WearMessagePath.SYNC2_CHUNK,
            byteArrayOf(VERSION.toByte(), WearHistoryRepair.FLAG_RECEIPT.toByte(), 0, 0, 0) + body,
        )
    }

    private fun serveSince(
        fromSec: Long, allowTailInterleave: Boolean = false,
    ): Boolean {
        if (!wearCompanionEnabled()) return false
        val serials = serveSerials(includeWarmupICan = true)
        if (serials.isEmpty()) return true
        var allCompleted = true
        serials.forEach { serial ->
            if (!serveSensorSince(serial, fromSec, allowTailInterleave)) {
                allCompleted = false
            }
        }
        if (!Applic.isWearable) SensorDisplayName.pushIfChanged()
        return allCompleted
    }

    private fun serveSensorSince(
        serial: String,
        fromSec: Long,
        allowTailInterleave: Boolean = false,
        repair: RepairReply? = null,
        liveTail: Boolean = false,
        requiredWireSeconds: Set<Long> = emptySet(),
    ): Boolean {
        // Calibrations live on the phone; the watch must not echo back the
        // anchors it was given or the two would fight over the revision.
        // The regular request still carries calibration. Repair uses the
        // exact same source lanes and only adds missing samples.
        if (!Applic.isWearable && repair == null) sendCalibration(serial)
        // Serve the phone's authoritative Room-backed source lanes, not only the
        // native stream. For a managed driver native storage can begin after
        // Room history, which otherwise truncates the watch chart. Calibration
        // remains a display operation and is reproduced from the payload.
        val includeSealedTrailer = !Applic.isWearable
        val freezeEnabled = includeSealedTrailer && CalibrationAccess.shouldFreezeDisplayedValues()
        val latestTailTimeMs = if (liveTail) WearLiveTimeWindow.latestAllowedMs(System.currentTimeMillis()) else Long.MAX_VALUE
        var points = runCatching { NotificationHistorySource.getRawHistory(fromSec * 1000L, serial) }
            .getOrElse { if (repair != null) throw it else emptyList() }
            .filter { it.timestamp in 1L..latestTailTimeMs && GlucoseValuePlausibility.isPlausibleMgdl(it.value) }
            .sortedBy { it.timestamp }
        if (repair != null) {
            val missing = repair.request.missing(serial, points.asSequence().map { it.timestamp / 1000L })
            if (missing.isEmpty()) return true
            if (missing.size > WearHistoryRepair.MAX_STAMPS) return false
            repair.offered[serial] = missing
            points = points.filter { it.timestamp / 1000L in missing }.distinctBy { it.timestamp / 1000L }
            if (!sendCalibration(serial, repair.nodeId)) return false
        }
        // When display freezing is switched off, a single chunk with freezeEnabled=false clears
        // all seals on the watch even if the sensor has been quiet past the short tail window.
        if (points.isEmpty() && repair == null && includeSealedTrailer && !freezeEnabled) {
            val floorSec = sanitizeFrom(0L)
            if (fromSec > floorSec) {
                points = runCatching {
                    NotificationHistorySource.getRawHistory(floorSec * 1000L, serial)
                }.getOrDefault(emptyList())
                    .filter { it.timestamp in 1L..latestTailTimeMs && GlucoseValuePlausibility.isPlausibleMgdl(it.value) }
                    .sortedBy { it.timestamp }
                    .takeLast(1)
            }
        }
        val iCanLifecycle = if (repair == null) runCatching { WearICanLifecycleStore.phoneSnapshot(serial) }.getOrNull() else null
        if (points.isEmpty()) {
            // Warm-up, or an active sensor with no samples in the bounded history
            // window. The optional lifecycle trailer does not need a glucose row.
            if (iCanLifecycle == null) return requiredWireSeconds.isEmpty()
            return MessageSender.sendSyncMessageAwait(
                WearMessagePath.SYNC2_CHUNK, encodeICanLifecycleOnlyChunk(serial, iCanLifecycle), timeoutSeconds = 5L,
            ) && requiredWireSeconds.isEmpty()
        }
        // Preserve the source precision on the wire. The earlier display-unit
        // snap was not a measured fix: native storage still stores whole mg/dL,
        // so snapping to 1.80182 mg/dL steps changed the calibration input
        // without preserving that step after ingest.
        fun wireValue(mgdl: Float): Long = Math.round(mgdl * 10.0)
        val triples = LongArray(points.size * 3)
        val sealedMgdl10 = if (includeSealedTrailer) IntArray(points.size) else null
        val sealedViewModes = if (includeSealedTrailer) ByteArray(points.size) else null
        points.forEachIndexed { i, point ->
            triples[i * 3] = point.timestamp / 1000L
            triples[i * 3 + 1] = wireValue(point.value)
            triples[i * 3 + 2] = point.rawValue
                .takeIf { GlucoseValuePlausibility.isPlausibleMgdl(it) }
                ?.let { wireValue(it) } ?: 0L
            if (includeSealedTrailer && sealedMgdl10 != null && sealedViewModes != null) {
                val sealed = point.sealedDisplayValue
                if (freezeEnabled && GlucoseValuePlausibility.isPlausibleMgdl(sealed)) {
                    sealedMgdl10[i] = wireValue(sealed).toInt()
                    sealedViewModes[i] = point.sealedDisplayViewMode.toByte()
                } else {
                    sealedMgdl10[i] = 0
                    sealedViewModes[i] = -1
                }
            }
        }
        val libre3Grid = Applic.app?.let { runCatching { Libre3Persistence.historyGrid(it, serial) }.getOrDefault(0L) } ?: 0L
        val sourceOrigin = if (Applic.isWearable) 0L else Natives.getWearStreamOrigin(serial)
        // Annotate only exact source rows known by the BLE driver, not timestamps
        // inferred from a mirrored chart or the sensor activation date.
        val canonical = SensorIdentity.canonicalSensorId(serial) ?: serial
        val sibionicsTimes = if (repair == null && SensorOwnershipRuntime.readsLocally(canonical)) runCatching {
            SensorBluetooth.mygatts()?.filterIsInstance<SibionicsBleManager>()
                ?.singleOrNull { it.SerialNumber == canonical }
                ?.wearSequenceTimes(points.mapTo(HashSet()) { it.timestamp / 1000L })
        }.getOrNull() else null
        val total = points.size
        var index = 0
        var chunks = 0L
        var completed = true
        while (index < total) {
            val count = minOf(MAX_TRIPLES_PER_CHUNK, total - index)
            val final = index + count >= total
            // Oldest first, with transport completion awaited. If the link
            // drops, stop here. A successful transport send still needs to
            // reach the watch store, which the repair round checks separately.
            if (!sendChunk(
                    serial, triples, index, count, final, libre3Grid, includeSealedTrailer,
                    freezeEnabled, sealedMgdl10, sealedViewModes, sourceOrigin, repair,
                    iCanLifecycle = iCanLifecycle,
                    sibionicsTimes = sibionicsTimes,
                    watchLiveEnd = liveTail && final &&
                        !SensorOwnershipRuntime.hasStoodDown(serial) &&
                        SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(
                            serial, triples[(index + count - 1) * 3], 2 * PUSH_THROTTLE_MS,
                        ),
                )
            ) {
                Log.w(LOG_ID, "history send stopped for $serial at $index/$total")
                completed = false
                break
            }
            chunks++
            index += count
            if (allowTailInterleave && !final) {
                val ready = liveTailQueue.takeReady(SystemClock.elapsedRealtime())
                if (ready.isNotEmpty()) sendLiveTail(ready)
            }
        }
        if (repair == null) {
            lastServedChunkCount.set(chunks)
            lastServedMs.set(System.currentTimeMillis())
        }
        if (doLog) Log.i(LOG_ID, "served $total triples for $serial since $fromSec completed=$completed")
        // An empty/older durable store does not fulfil a newer accepted
        // offer. Retry the history lookup without inventing timestamps.
        return completed && (requiredWireSeconds.isEmpty() ||
            requiredWireSeconds.all { required -> points.any { it.timestamp / 1000L == required } })
    }

    data class ServeStatus(val lastServedMs: Long, val lastChunkCount: Long)

    @JvmStatic
    fun serveStatus(): ServeStatus = ServeStatus(lastServedMs.get(), lastServedChunkCount.get())

    internal data class SealedWireEntry(
        val indexInChunk: Int,
        val mgdl10: Int,
        val viewMode: Int,
    )

    internal data class DecodedChunkTrailers(
        val libre3Grid: Long,
        val hasSealedTrailer: Boolean,
        val freezeEnabled: Boolean,
        val sealedEntries: List<SealedWireEntry>,
        val sourceOrigin: Long = 0L,
        val repairTicket: Long = 0L,
        val iCanLifecycle: WearICanLifecycle? = null,
        val sibionicsTimes: SibionicsPeerTimes? = null,
    )

    private fun sendChunk(
        serial: String,
        triples: LongArray,
        offset: Int,
        count: Int,
        final: Boolean,
        libre3Grid: Long,
        includeSealedTrailer: Boolean,
        freezeEnabled: Boolean,
        sealedMgdl10: IntArray?,
        sealedViewModes: ByteArray?,
        sourceOrigin: Long,
        repair: RepairReply?,
        watchLiveEnd: Boolean = false,
        iCanLifecycle: WearICanLifecycle? = null,
        sibionicsTimes: SibionicsPeerTimes? = null,
    ): Boolean {
        val data = encodeChunk(
            serial, triples, offset, count, final, libre3Grid, includeSealedTrailer, freezeEnabled,
            sealedMgdl10, sealedViewModes, sourceOrigin, repair?.request?.ticket ?: 0L,
            advertiseRepair = !Applic.isWearable && repair == null,
            watchLiveEnd = watchLiveEnd,
            iCanLifecycle = iCanLifecycle,
            sibionicsTimes = sibionicsTimes,
        )
        return if (repair == null) MessageSender.sendSyncMessageAwait(
            WearMessagePath.SYNC2_CHUNK, data, timeoutSeconds = 5L,
        ) else MessageSender.sendHistoryRepairTo(repair.nodeId, WearMessagePath.SYNC2_CHUNK, data)
    }

    /** Version 1 peers already ignore ordinary zero-count chunks. */
    internal fun encodeICanLifecycleOnlyChunk(serial: String, lifecycle: WearICanLifecycle): ByteArray = encodeChunk(
        serial = serial, triples = LongArray(0), offset = 0, count = 0, final = true,
        libre3Grid = 0L, includeSealedTrailer = false, freezeEnabled = false,
        sealedMgdl10 = null, sealedViewModes = null, iCanLifecycle = lifecycle,
    )

    internal fun encodeChunk(
        serial: String,
        triples: LongArray,
        offset: Int,
        count: Int,
        final: Boolean,
        libre3Grid: Long,
    ): ByteArray = encodeChunk(
        serial = serial,
        triples = triples,
        offset = offset,
        count = count,
        final = final,
        libre3Grid = libre3Grid,
        includeSealedTrailer = false,
        freezeEnabled = false,
        sealedMgdl10 = null,
        sealedViewModes = null,
    )

    internal fun encodeChunk(
        serial: String,
        triples: LongArray,
        offset: Int,
        count: Int,
        final: Boolean,
        libre3Grid: Long,
        includeSealedTrailer: Boolean,
        freezeEnabled: Boolean,
        sealedMgdl10: IntArray?,
        sealedViewModes: ByteArray?,
        sourceOrigin: Long = 0L,
        repairTicket: Long = 0L,
        advertiseRepair: Boolean = false,
        watchLiveEnd: Boolean = false,
        iCanLifecycle: WearICanLifecycle? = null,
        sibionicsTimes: SibionicsPeerTimes? = null,
    ): ByteArray {
        val canonical = SensorIdentity.canonicalSensorId(serial) ?: serial
        val serialBytes = canonical.toByteArray(Charsets.UTF_8)
        val libre3TrailerBytes = if (libre3Grid > 0L) 12 else 0
        var sealedCount = 0
        if (includeSealedTrailer && freezeEnabled && sealedMgdl10 != null) {
            for (i in 0 until count) {
                val idx = offset + i
                if (idx < sealedMgdl10.size && sealedMgdl10[idx] > 0) sealedCount++
            }
        }
        val sealedTrailerBytes = if (includeSealedTrailer) 4 + 1 + 2 + sealedCount * SEALED_ENTRY_BYTES else 0
        val originBytes = if (sourceOrigin > 0L) 12 else 0
        val ticketBytes = if (repairTicket != 0L) 12 else 0
        val lifecycleBytes = if (iCanLifecycle != null) 20 else 0
        val sequenceTrailer = SibionicsPeerTimeline.encode(sibionicsTimes, triples, offset, count)
        val buf = ByteBuffer.allocate(5 + serialBytes.size + count * 16 + libre3TrailerBytes + sealedTrailerBytes + originBytes + ticketBytes + lifecycleBytes + sequenceTrailer.size)
        buf.put(VERSION.toByte())
        val flags = (if (final) 1 else 0) or
            (if (repairTicket != 0L) WearHistoryRepair.FLAG_REPAIR else 0) or
            (if (advertiseRepair) WearHistoryRepair.FLAG_REPAIR_CAPABLE else 0) or
            (if (watchLiveEnd && final && count > 0 && repairTicket == 0L) FLAG_WATCH_LIVE_END else 0)
        buf.put(flags.toByte())
        buf.putShort(count.toShort())
        buf.put(serialBytes.size.toByte())
        buf.put(serialBytes)
        for (i in 0 until count) {
            val base = (offset + i) * 3
            val timeSec = triples[base]
            buf.putLong(timeSec)
            // Both lanes travel uncalibrated. The phone used to correct them on
            // the way out, which meant the watch could not calibrate anything it
            // read itself — so a handoff dropped straight back to raw values.
            // Now native holds raw on both devices and each corrects at display
            // time with the same shared maths.
            buf.putInt(triples[base + 1].toInt())
            val raw10 = triples[base + 2].toInt()
            buf.putInt(if (GlucoseValuePlausibility.isPlausibleMgdl(raw10 / 10f)) raw10 else 0)
        }
        // Keep the Libre 3 grid trailer first so older watches still locate it at trailerAt.
        if (libre3Grid > 0L) buf.putInt(LIBRE3_GRID_TRAILER).putLong(libre3Grid)
        if (includeSealedTrailer) {
            buf.putInt(SEALED_DISPLAY_TRAILER)
            buf.put((if (freezeEnabled) SEALED_FLAG_FREEZE_ENABLED else 0).toByte())
            buf.putShort(sealedCount.toShort())
            if (freezeEnabled && sealedMgdl10 != null && sealedViewModes != null) {
                for (i in 0 until count) {
                    val idx = offset + i
                    val mgdl10 = if (idx < sealedMgdl10.size) sealedMgdl10[idx] else 0
                    if (mgdl10 > 0) {
                        buf.putShort(i.toShort())
                        buf.putInt(mgdl10)
                        buf.put(if (idx < sealedViewModes.size) sealedViewModes[idx] else (-1).toByte())
                    }
                }
            }
        }
        if (sourceOrigin > 0L) buf.putInt(SOURCE_ORIGIN_TRAILER).putLong(sourceOrigin)
        if (repairTicket != 0L) buf.putInt(REPAIR_TICKET_TRAILER).putLong(repairTicket)
        // Last so existing peers still decode every earlier trailer.
        if (iCanLifecycle != null) buf.putInt(ICAN_LIFECYCLE_TRAILER).putLong(iCanLifecycle.startMs).putLong(iCanLifecycle.expectedEndMs)
        // New optional trailer remains after all existing fields for older peers.
        buf.put(sequenceTrailer)
        return buf.array()
    }

    internal fun decodeTrailers(buf: ByteBuffer, trailerStart: Int, count: Int): DecodedChunkTrailers {
        var pos = trailerStart
        var libre3Grid = 0L
        var hasSealedTrailer = false
        var freezeEnabled = false
        var sealedEntries: List<SealedWireEntry> = emptyList()
        var sourceOrigin = 0L
        var repairTicket = 0L
        var iCanLifecycle: WearICanLifecycle? = null
        var sibionicsTimes: SibionicsPeerTimes? = null
        while (pos + 4 <= buf.limit()) {
            when (buf.getInt(pos)) {
                LIBRE3_GRID_TRAILER -> {
                    if (pos + 12 > buf.limit()) break
                    libre3Grid = buf.getLong(pos + 4)
                    pos += 12
                }
                SEALED_DISPLAY_TRAILER -> {
                    if (pos + 7 > buf.limit()) break
                    val flags = buf.get(pos + 4).toInt() and 0xFF
                    val sealedCount = buf.getShort(pos + 5).toInt() and 0xFFFF
                    val end = pos + 7 + sealedCount * SEALED_ENTRY_BYTES
                    if (end > buf.limit()) break
                    hasSealedTrailer = true
                    freezeEnabled = (flags and SEALED_FLAG_FREEZE_ENABLED) != 0
                    val entries = ArrayList<SealedWireEntry>(sealedCount)
                    var entryPos = pos + 7
                    for (i in 0 until sealedCount) {
                        val indexInChunk = buf.getShort(entryPos).toInt() and 0xFFFF
                        val mgdl10 = buf.getInt(entryPos + 2)
                        val viewMode = buf.get(entryPos + 6).toInt()
                        if (indexInChunk < count && mgdl10 > 0) {
                            entries.add(SealedWireEntry(indexInChunk, mgdl10, viewMode))
                        }
                        entryPos += SEALED_ENTRY_BYTES
                    }
                    sealedEntries = entries
                    pos = end
                }
                SOURCE_ORIGIN_TRAILER, REPAIR_TICKET_TRAILER -> {
                    if (pos + 12 > buf.limit()) break
                    val value = buf.getLong(pos + 4)
                    if (buf.getInt(pos) == SOURCE_ORIGIN_TRAILER) sourceOrigin = value
                    else repairTicket = value
                    pos += 12
                }
                ICAN_LIFECYCLE_TRAILER -> {
                    if (pos + 20 > buf.limit()) break
                    iCanLifecycle = WearICanLifecycle.validated(buf.getLong(pos + 4), buf.getLong(pos + 12))
                    pos += 20
                }
                SibionicsPeerTimeline.TRAILER -> {
                    sibionicsTimes = SibionicsPeerTimeline.decode(buf, pos, trailerStart - count * 16, count)
                    break // this optional trailer is always last
                }
                else -> break
            }
        }
        return DecodedChunkTrailers(
            libre3Grid = libre3Grid,
            hasSealedTrailer = hasSealedTrailer,
            freezeEnabled = freezeEnabled,
            sealedEntries = sealedEntries,
            sourceOrigin = sourceOrigin,
            repairTicket = repairTicket,
            iCanLifecycle = iCanLifecycle,
            sibionicsTimes = sibionicsTimes,
        )
    }


    /** Canonical storage name, so an alias cannot create a parallel record. */
    private fun existingSensorNameFor(serial: String): String? =
        SensorIdentity.canonicalSensorId(serial)

    private fun sendCalibration(serial: String, nodeId: String? = null): Boolean {
        // Never publish "no calibration" off the back of a failed load: the watch
        // corrects its own readings from these anchors now, so an empty set it
        // persists would show raw values until something changed.
        if (!CalibrationAccess.isCalibrationStateLoaded()) {
            Log.w(LOG_ID, "skipping calibration serve for $serial: calibrations not loaded yet")
            return false
        }
        val revision = calibrationWireRevision.updateAndGet { previous ->
            maxOf(System.currentTimeMillis(), previous + 1L)
        }
        val data = WearCalibrationPayload.encode(calibrationPayload(serial, revision))
        return if (nodeId == null) MessageSender.sendHistoryCalibration(data)
        else MessageSender.sendHistoryRepairTo(nodeId, WearMessagePath.SYNC2_CAL, data)
    }

    internal fun calibrationPayload(serial: String, revision: Long): WearCalibrationPayload =
        WearCalibrationPayload(
            sensorId = serial,
            revision = revision,
            valuesPrecalibrated = false,
            hideInitialWhenCalibrated = CalibrationAccess.shouldHideInitialWhenCalibrated(),
            overwriteSensorValues = CalibrationAccess.shouldOverwriteSensorValues(),
            // A managed driver that folds the calibration into its own algorithm
            // (Sibionics STOCK_CALIBRATED) already shipped a corrected value in
            // the chunk above, and CalibrationManager.getCalibratedValue returns
            // it untouched here. Say so, or the watch applies the fit a second
            // time and shows a lower number than the phone for the same reading.
            autoIntegratedByDriver = integratesUserCalibration(serial, false),
            rawIntegratedByDriver = integratesUserCalibration(serial, true),
            tuning = CalibrationAccess.tuningForMode(false),
            rawTuning = CalibrationAccess.tuningForMode(true),
            sourceUnitMgdlPerUnit = if (Applic.unit == 1) MGDL_PER_MMOL else 1.0,
            auto = WearCalibrationMode(canonicalAnchors(serial, false)),
            raw = WearCalibrationMode(canonicalAnchors(serial, true)),
            // Only for a lane the driver integrates: these are the anchors the
            // phone's own evaluation fits against, rebased onto the stock values
            // behind them, so the watch's driver produces the same numbers when
            // it is the one holding the sensor.
            autoIntegration = WearCalibrationMode(canonicalIntegrationAnchors(serial, false)),
            rawIntegration = WearCalibrationMode(canonicalIntegrationAnchors(serial, true)),
        )

    private fun integratesUserCalibration(serial: String, isRawMode: Boolean): Boolean =
        runCatching {
            tk.glucodata.drivers.ManagedSensorRuntime.integratesUserCalibration(serial, isRawMode)
        }.getOrDefault(false)

    private fun canonicalIntegrationAnchors(serial: String, isRawMode: Boolean): DoubleArray {
        if (!integratesUserCalibration(serial, isRawMode)) return DoubleArray(0)
        return toCanonical(CalibrationAccess.getIntegratedCalibrationAnchors(serial, isRawMode))
    }

    private fun canonicalAnchors(serial: String, isRawMode: Boolean): DoubleArray =
        toCanonical(CalibrationAccess.getActiveCalibrationAnchors(serial, isRawMode))

    private fun toCanonical(anchors: DoubleArray): DoubleArray {
        if (Applic.unit != 1) return anchors
        return anchors.copyOf().also { canonical ->
            for (index in canonical.indices step 3) {
                canonical[index] *= MGDL_PER_MMOL
                canonical[index + 1] *= MGDL_PER_MMOL
            }
        }
    }

    // ---- watch side ----

    /**
     * Ask the phone for what we are missing. [deep] asks for the whole horizon
     * (app open, empty store); the routine path only asks for the tail, so a
     * fortnight of readings is not re-sent — and re-decoded — every few
     * minutes on a watch battery. The phone also spaces its full serves out;
     * [force] is for a watch that has just thrown its stored copy away and so
     * needs the whole horizon whatever the phone sent last.
     */
    @JvmStatic
    @JvmOverloads
    fun requestSync(deep: Boolean = false, force: Boolean = false) {
        executor.execute {
            runCatching {
                val nowSec = System.currentTimeMillis() / 1000L
                val lastSec = runCatching { Natives.lastglucosetime() }.getOrDefault(0L)
                val fromSec = incrementalFromSec(nowSec, lastSec, deep)
                val buf = ByteBuffer.allocate(10)
                buf.put(VERSION.toByte())
                buf.putLong(fromSec)
                buf.put((if (force) 1 else 0).toByte())
                MessageSender.sendSyncMessage(WearMessagePath.SYNC2_REQ, buf.array())
                if (doLog) Log.i(LOG_ID, "requested sync from $fromSec")
            }.onFailure { Log.stack(LOG_ID, "requestSync", it) }
        }
    }

    internal fun incrementalFromSec(nowSec: Long, lastSec: Long, deep: Boolean): Long {
        val floor = nowSec - BACKFILL_HORIZON_SEC
        return if (deep || lastSec <= 0L) floor
        else (lastSec - INCREMENTAL_OVERLAP_SEC).coerceIn(floor, nowSec)
    }

    /** A standard handshake already runs after routine sync requests and on reconnect. */
    internal fun onPhoneProtocol(nodeId: String, data: ByteArray?) {
        if (WearProtocol.supportsHistoryRepair(data)) {
            scheduleRepairFor(nodeId)
        } else {
            executor.execute { if (repairPeer == nodeId) stopRepair() }
        }
    }

    internal fun onRepairPeersChanged(reachableIds: Set<String>) {
        executor.execute {
            if (repairPeer?.let { it !in reachableIds } == true) stopRepair()
        }
    }

    private fun stopRepair() {
        repairContinuation?.cancel(false)
        repairContinuation = null
        pendingRepair = null
        repairPeer = null
    }

    private fun canRepairWith(nodeId: String): Boolean {
        return Applic.isWearable && wearCompanionEnabled() && MessageSender.outgoingAllowed() &&
            MessageSender.isWearTransportAvailable() &&
            MessageSender.getMessageSender()?.nodes?.any { it.id == nodeId } == true
    }

    private fun scheduleRepairFor(nodeId: String) {
        if (!repairScheduled.compareAndSet(false, true)) return
        executor.execute {
            try {
                if (!canRepairWith(nodeId)) return@execute
                val nodes = MessageSender.getMessageSender()?.nodes.orEmpty()
                val current = repairPrefs()?.getString("phone", null)
                if (current != nodeId && nodes.any { it.id == current }) return@execute
                if (repairPeer != nodeId) stopRepair()
                repairPeer = nodeId
                requestRepair(nodeId)
            } catch (failure: Exception) {
                Log.stack(LOG_ID, "requestRepair", failure)
            } finally {
                repairScheduled.set(false)
            }
        }
    }

    private fun repairPrefs() = Applic.app?.getSharedPreferences("wear_history_repair", 0)

    private fun loadRepairProgress(nodeId: String): WearHistoryRepair.Progress {
        val prefs = repairPrefs() ?: return WearHistoryRepair.Progress()
        if (prefs.getString("phone", null) != nodeId) return WearHistoryRepair.Progress()
        return WearHistoryRepair.Progress(
            prefs.getLong("end", 0L), prefs.getInt("remaining", 0),
            prefs.getLong("retryAt", 0L), prefs.getInt("attempts", 0),
        )
    }

    private fun saveRepairProgress(nodeId: String, progress: WearHistoryRepair.Progress): Boolean {
        val saved = repairPrefs()?.edit()
            ?.putString("phone", nodeId)
            ?.putLong("end", progress.end)
            ?.putInt("remaining", progress.remaining)
            ?.putLong("retryAt", progress.retryAt)
            ?.putInt("attempts", progress.attempts)
            ?.commit()
        if (saved == false) Log.w(LOG_ID, "could not save Wear history repair progress")
        return saved == true
    }

    private fun storedStamps(serial: String, window: WearHistoryRepair.Window): Set<Long> =
        NotificationHistorySource.getRawHistory(window.start * 1000L, serial).asSequence()
            .filter { GlucoseValuePlausibility.isPlausibleMgdl(it.value) }
            .map { it.timestamp / 1000L }
            .filter { it in window }
            .toSet()

    private fun scheduleRepairContinuation(nodeId: String, progress: WearHistoryRepair.Progress, now: Long) {
        repairContinuation?.cancel(false)
        // A sweep is finite. A later handshake or phone tail can start the next
        // one after its cooldown. Delays run on the existing process executor.
        repairContinuation = if (progress.remaining > 0) {
            executor.schedule({
                repairContinuation = null
                if (repairPeer == nodeId && canRepairWith(nodeId)) {
                    runCatching { requestRepair(nodeId, continuing = true) }
                        .onFailure { Log.stack(LOG_ID, "continue repair", it) }
                } else {
                    stopRepair()
                }
            }, (progress.retryAt - now).coerceAtLeast(0L), TimeUnit.SECONDS)
        } else null
    }

    private fun requestRepair(nodeId: String, continuing: Boolean = false) {
        val now = System.currentTimeMillis() / 1000L
        val saved = loadRepairProgress(nodeId)
        val progress = saved.ready(now, now - INCREMENTAL_OVERLAP_SEC)
        if (progress == null) {
            if (repairContinuation == null && saved.retryAt > now) scheduleRepairContinuation(nodeId, saved, now)
            return
        }
        if (progress.retryAt > now) {
            // Exhausted this window's budget. Continue with the next window
            // while the same phone is reachable and the sweep is still active.
            pendingRepair = null
            if (saveRepairProgress(nodeId, progress)) scheduleRepairContinuation(nodeId, progress, now)
            return
        }
        // A timer for a window that aged out must not start a new sweep.
        if (continuing && progress.window != saved.window) {
            stopRepair()
            return
        }
        val window = progress.window
        val serials = repairSerials(window)
        val coverage = serials.associateWith { storedStamps(it, window) }
        val floor = serials.associateWith { serial ->
            if (SensorOwnershipRuntime.readsLocally(serial) && !SensorIdentity.usesNativeDirectStreamShell(serial)) {
                window.end + 1L
            } else {
                val origin = Natives.getWearStreamOrigin(serial)
                origin.coerceIn(window.start, window.end + 1L)
            }
        }
        val request = WearHistoryRepair.Exchange(UUID.randomUUID().mostSignificantBits, window, coverage, floor)
        // The v1 prefix asks an older phone for a tail-sized range if it does
        // receive the extension, e.g. after the phone app was downgraded.
        val data = ByteBuffer.allocate(10).put(VERSION.toByte()).putLong(now - TAIL_TRIPLES * 60L).put(0).array() +
            WearHistoryRepair.encode(request)
        if (!canRepairWith(nodeId)) {
            stopRepair()
            return
        }
        val attempted = progress.attempted(now)
        if (!saveRepairProgress(nodeId, attempted)) return
        // A transport timeout can still be followed by a response.
        pendingRepair = nodeId to request
        scheduleRepairContinuation(nodeId, attempted, now)
        val delivered = MessageSender.sendHistoryRepairTo(nodeId, WearMessagePath.SYNC2_REQ, data)
        if (doLog) Log.i(LOG_ID, "history repair request transport=$delivered")
    }

    private fun acceptRepairReceipt(nodeId: String?, buf: ByteBuffer) {
        val pending = pendingRepair ?: return
        val receipt = WearHistoryRepair.decode(buf) ?: return
        if (nodeId != pending.first || receipt.ticket != pending.second.ticket || receipt.window != pending.second.window) return
        if (!canRepairWith(pending.first)) {
            stopRepair()
            return
        }
        // A phone with an earlier repair implementation may still offer AiDex.
        val offered = receipt.copy(stamps = receipt.stamps.filterKeys { !isAiDexForRepair(it) })
        if (!offered.isStored(::storedStamps)) {
            if (doLog) Log.i(LOG_ID, "history repair receipt still has missing samples")
            return
        }
        val progress = loadRepairProgress(pending.first)
        if (progress.window == receipt.window) {
            val now = System.currentTimeMillis() / 1000L
            val next = progress.advance(now)
            if (saveRepairProgress(pending.first, next)) scheduleRepairContinuation(pending.first, next, now)
        }
        pendingRepair = null
    }

    private fun isLibre2NativeSensor(serial: String): Boolean {
        // Managed direct-stream shells can also report kind 2 by elimination.
        if (SensorIdentity.usesNativeDirectStreamShell(serial)) return false
        val snapshot = Natives.getSensorUiSnapshot(serial) ?: return false
        return snapshot.size >= 6 && snapshot[0] == 2L && snapshot[5] == 0L
    }

    /** Ingest a chunk into this device's history storage. */
    @JvmStatic
    fun onChunk(data: ByteArray?, nodeId: String? = null) {
        executor.execute { handleChunkNow(data, nodeId = nodeId) }
    }

    internal fun handleChunkNow(data: ByteArray?, readsLocallyOverride: Boolean? = null, nodeId: String? = null) {
        runCatching {
            if (!Applic.isWearable && !wearCompanionEnabled()) {
                return@runCatching
            }
            val buf = ByteBuffer.wrap(data ?: return)
            if (buf.get().toInt() != VERSION) return
            val flags = buf.get().toInt()
            if (flags == WearHistoryRepair.FLAG_RECEIPT) {
                // Zero-count chunk header lets an older watch skip a delayed receipt.
                if (Applic.isWearable && buf.short.toInt() == 0 && buf.get().toInt() == 0) {
                    acceptRepairReceipt(nodeId, buf)
                }
                return
            }
            val final = flags and 1 != 0
            val repair = flags and WearHistoryRepair.FLAG_REPAIR != 0
            val count = buf.short.toInt() and 0xFFFF
            val serialLen = buf.get().toInt() and 0xFF
            val serialBytes = ByteArray(serialLen); buf.get(serialBytes)
            val wireSerial = String(serialBytes, Charsets.UTF_8)
            if (!SensorIdentity.isUsableSensorId(wireSerial)) return
            // One physical sensor is spelled several ways — the full serial
            // and a short native alias — and creating a store for whichever
            // spelling happened to arrive gave the watch a second, empty
            // sensor record that then won the display and showed "No data".
            // Everything lands on the record this device already has.
            val serial = existingSensorNameFor(wireSerial) ?: wireSerial
            if (shouldIgnoreRemovedSensor(serial)) {
                if (doLog) Log.i(LOG_ID, "ignored stale chunk for removed sensor $serial")
                return
            }
            // A Libre 3 whose readings the two devices date on different grids keeps two
            // histories: merged, minute L from there would overwrite another minute here.
            val triplesStart = buf.position()
            val trailerAt = triplesStart + count * 16
            if (trailerAt > buf.limit()) return
            val trailers = decodeTrailers(buf, trailerAt, count)
            if (count == 0) {
                // Metadata-only ordinary chunks cannot create a native history shell,
                // change current sensor selection, write samples, or start repair.
                if (Applic.isWearable && final && !repair &&
                    !(readsLocallyOverride ?: SensorOwnershipRuntime.readsLocally(serial))
                ) {
                    trailers.iCanLifecycle?.let { lifecycle ->
                        val context = Applic.app
                        if (WearICanLifecycleStore.update(context, wireSerial, lifecycle)) {
                            UiRefreshBus.requestSyncedDataRefresh()
                        }
                    }
                }
                return
            }
            if (repair) {
                val pending = pendingRepair ?: return
                if (nodeId != pending.first || trailers.repairTicket != pending.second.ticket || !canRepairWith(pending.first)) return
                if ((0 until count).any { buf.getLong(triplesStart + 16 * it) !in pending.second.window }) return
                if (isAiDexForRepair(serial) || isRemovedForRepair(serial)) return
            }
            val peerLibre3Grid = trailers.libre3Grid
            val context = Applic.app
            if (context != null && !Libre3Persistence.acceptsPeerHistory(context, serial, peerLibre3Grid)) {
                if (doLog) Log.i(LOG_ID, "ignored chunk for $serial: another Libre 3 timestamp grid")
                return
            }
            // A capable sender marks the exact final row it accepted live.
            // Observe that proof even while we collect locally, without changing
            // either the local sample or the durable-publication boundary below.
            if (final && !repair && nodeId != null && flags and FLAG_WATCH_LIVE_END != 0) {
                val end = triplesStart + (count - 1) * 16
                val endSec = buf.getLong(end)
                if (endSec in 1..Long.MAX_VALUE / 1000L &&
                    GlucoseValuePlausibility.isPlausibleMgdl(buf.getInt(end + 8) / 10f)) {
                    SensorOwnershipRuntime.notePeerLiveEnd(nodeId, serial, endSec * 1000L)
                }
            }
            // Tail pushes also drive recovery if the normal loss alarm is not
            // running. Run after this chunk has had a chance to reach storage.
            if (Applic.isWearable && !repair && nodeId != null &&
                flags and WearHistoryRepair.FLAG_REPAIR_CAPABLE != 0
            ) {
                scheduleRepairFor(nodeId)
            }
            // Apply phone-authored sealed display values before the localOwner sample guard:
            // even a watch directly reading its sensor (e.g. Dexcom G7/ONE+) must mirror phone
            // seal updates and freeze-off clears while keeping its own local glucose samples.
            val sealedChanged = if (Applic.isWearable && trailers.hasSealedTrailer) {
                applySealedTrailerFromChunk(
                    serial = serial,
                    buf = buf,
                    triplesStart = triplesStart,
                    count = count,
                    trailers = trailers,
                    persistNow = repair || final || !trailers.freezeEnabled,
                    sparse = repair,
                )
            } else {
                false
            }
            // A managed watch can acquire live readings before its phone
            // history arrives. Ownership does not imply a complete store.
            // Native provenance, not today's connection proof, decides if
            // this watch's history must be protected. Keep phone/native
            // echo guards (Libre BLE cursors and Dexcom's Room lane).
            val localOwner = readsLocallyOverride ?: SensorOwnershipRuntime.readsLocally(serial)
            val managedWatchImport = Applic.isWearable &&
                SensorIdentity.usesNativeDirectStreamShell(serial)
            if (localOwner && !managedWatchImport) {
                if (sealedChanged) UiRefreshBus.requestSyncedDataRefresh()
                if (doLog) Log.i(LOG_ID, "ignored chunk for $serial: this device is reading it (sealedChanged=$sealedChanged)")
                return
            }
            // Libre 2's Abbott BLE IDs are not elapsed minutes. Importing
            // minute-derived IDs into its phone polls advances the live BLE
            // cursor and rejects real readings when ownership returns.
            // The phone keeps synced data in Room; Wear needs native history.
            val mirrorNative = Applic.isWearable || !isLibre2NativeSensor(serial)
            var written = 0
            var endDecoded = false
            val stamps = LongArray(count)
            val values = FloatArray(count)
            val raws = FloatArray(count)
            val nativeSecs = LongArray(count)
            val nativeValues = FloatArray(count)
            for (i in 0 until count) {
                val t = buf.long
                val auto10 = buf.int
                val raw10 = buf.int
                if (t !in 1L..(Long.MAX_VALUE / 1000L) || auto10 <= 0) continue
                if (i == count - 1) endDecoded = GlucoseValuePlausibility.isPlausibleMgdl(auto10 / 10f)
                val rawMgdl = if (raw10 > 0) raw10 / 10f else 0f
                // Native multiplies its glucose argument by 10. Raw is plain mg/dL.
                nativeSecs[written] = t
                nativeValues[written] = auto10 / 100f
                stamps[written] = t * 1000L
                values[written] = auto10 / 10f
                raws[written] = rawMgdl
                written++
            }
            // The peer is the acquisition owner here. Save only session-matched
            // index/time evidence; do not touch the BLE cursor, algorithm, or readings.
            if (written > 0 && !localOwner && !repair && context != null) {
                trailers.sibionicsTimes?.let { times ->
                    runCatching {
                        val id = SibionicsPeerTimeline.matchingLocalSession(context, wireSerial, times.sessionStartMs)
                        if (id != null && id == serial) {
                            SibionicsPeerTimeline.record(SibionicsPeerTimeline.fileFor(context, id, times.sessionStartMs), times, System.currentTimeMillis())
                        }
                    }.onFailure { Log.stack(LOG_ID, "store Sibionics index timestamps", it) }
                }
            }
            // Capture the phone's own lane before native import can move it. Receiving our
            // last local sample back is not a new reading even if Room is still catching up.
            val liveCandidate = !Applic.isWearable && final && !repair && endDecoded &&
                flags and FLAG_WATCH_LIVE_END != 0 && isFreshWatchEnd(stamps[written - 1]) &&
                advancesPhoneNativeLane(serial, nativeSecs[written - 1])
            var nativeStored = 0
            if (written > 0 && mirrorNative) {
                val sourceOrigin = if (Applic.isWearable) peerShellOrigin(trailers.sourceOrigin, nativeSecs[0]) else 0L
                nativeStored = Natives.importWearGlucoseStreamBatchWithRawTemp(
                    nativeSecs.copyOf(written),
                    nativeValues.copyOf(written),
                    raws.copyOf(written),
                    FloatArray(written),
                    serial,
                    localOwner,
                    sourceOrigin,
                    repair,
                )
                if (doLog) Log.i(LOG_ID, "native stored $nativeStored/$written for $serial managedWatchImport=$managedWatchImport")
            }
            // The phone reads its history from Room and never looks at native,
            // so readings taken over by the watch landed somewhere the phone
            // does not display. Put them where the phone actually looks.
            if (Applic.isWearable && nativeStored > 0 && nodeId != null) {
                WearReceipts.history(nodeId, System.currentTimeMillis())
            }
            if (written > 0 && !Applic.isWearable) {
                val newest = written - 1
                val ts = stamps.copyOf(written)
                val mgdl = values.copyOf(written)
                val raw = raws.copyOf(written)
                // 1.3.4 watches mark an exact accepted local end. Unmarked v1 peers,
                // overlapping history, and recovery have no proof of a new live value.
                val advanced = if (liveCandidate) {
                    HistoryRepositoryAccess.storeWatchTailBlocking(serial, ts, mgdl, raw)
                } else null
                if (advanced == null) HistorySyncAccess.storeSensorHistoryBatchAsync(serial, ts, mgdl, raw)
                if (advanced == true && isFreshWatchEnd(ts[newest]) &&
                    !(readsLocallyOverride ?: SensorOwnershipRuntime.readsLocally(serial))) {
                    watchLiveReceipts.note(serial, ts[newest], System.currentTimeMillis())
                    emitExchangeOutputsForSyncedReading(serial, ts[newest], mgdl[newest], raw[newest])
                }
                // Independent of live eligibility and primary selection: native storage
                // can gain historical samples from any lane even when the end is a replay.
                if (nativeStored > 0) NightscoutUploadWake.afterHistoryNativeWrite("wear-sync2", ts[newest])
            }
            if (Applic.isWearable && written > 0 && !localOwner && !repair) {
                // Store actual lifecycle independently of the bounded history shell origin.
                trailers.iCanLifecycle?.let { WearICanLifecycleStore.update(context, wireSerial, it) }
            }
            if (written > 0) {
                // The receiver follows the mirrored selection, not the
                // sensor this chunk happens to carry: with two sensors
                // served in turn, moving the current slot to each chunk's
                // sensor made every surface flip between them. With no
                // selection yet the served sensor is adopted, so a watch
                // still gets off a dead sensor after a swap ("No data"
                // with fresh chunks landing in the new one).
                if (!localOwner && !repair) WearSensorSelectionSync.alignCurrentSensor(fallback = serial)
            }
            if ((!repair && written > 0) || nativeStored > 0 || sealedChanged) UiRefreshBus.requestSyncedDataRefresh()
            if (doLog) Log.i(LOG_ID, "ingested $written/$count triples for $serial final=$final")
        }.onFailure { Log.stack(LOG_ID, "onChunk", it) }
    }

    private fun advancesPhoneNativeLane(serial: String, endSec: Long): Boolean = runCatching {
        val previous = Natives.lastglucoseForSensor(serial) ?: return@runCatching true
        val latestSec = CurrentGlucoseSource.normalizeTimeMillis(previous.time) / 1000L
        if (latestSec < endSec) return@runCatching true
        val latestLiveSec = WearLiveTimeWindow.latestAllowedMs(System.currentTimeMillis()) / 1000L
        if (latestSec <= latestLiveSec) return@runCatching false
        // Clock correction can leave a retained future tip. Check the actual in-time lane,
        // including the candidate second (JNI start is exclusive), before accepting a new end.
        val rows = Natives.getGlucoseHistoryForSensor(serial, endSec - 1L) ?: return@runCatching false
        if (rows.isEmpty() || rows.size % 3 != 0) return@runCatching false
        val indices = rows.indices step 3
        indices.any { rows[it] == latestSec } && indices.none { rows[it] in endSec..latestLiveSec && rows[it + 1] > 0L }
    }.getOrDefault(false)

    private fun isFreshWatchEnd(timeMs: Long): Boolean =
        WearLiveTimeWindow.isFresh(timeMs, System.currentTimeMillis(), Notify.glucosetimeout)

    private fun peerShellOrigin(sourceOrigin: Long, firstSec: Long): Long {
        // A newly mirrored shell needs room before a tail-first delivery, but
        // an old sensor must not consume its poll capacity before the first
        // write. Use whole five-minute periods to preserve the sender's phase,
        // or the first accepted sample's phase when the hint is unavailable.
        // Native applies this hint only when initializing an origin.
        val repairFloor = System.currentTimeMillis() / 1000L -
            WearHistoryRepair.HORIZON_SEC - INCREMENTAL_OVERLAP_SEC - WearHistoryRepair.WINDOW_SEC
        val reserveFrom = repairFloor.coerceIn(1L, firstSec)
        return if (sourceOrigin in 1..firstSec) {
            sourceOrigin + ((reserveFrom - sourceOrigin).coerceAtLeast(0L) / 300L) * 300L
        } else {
            (reserveFrom - (300L - (firstSec - reserveFrom) % 300L) % 300L).coerceAtLeast(1L)
        }
    }

    internal fun applySealedTrailerFromChunk(
        serial: String,
        buf: ByteBuffer,
        triplesStart: Int,
        count: Int,
        trailers: DecodedChunkTrailers,
        persistNow: Boolean = true,
        sparse: Boolean = false,
    ): Boolean {
        if (!trailers.hasSealedTrailer || count <= 0) return false
        var minMinute = Long.MAX_VALUE
        var maxMinute = 0L
        var validCount = 0
        val coveredMinutes = if (sparse) HashSet<Long>() else null
        for (i in 0 until count) {
            val base = triplesStart + i * 16
            val t = buf.getLong(base)
            val auto10 = buf.getInt(base + 8)
            if (t <= 0L || auto10 <= 0) continue
            val minute = t / 60L
            coveredMinutes?.add(minute)
            if (minute < minMinute) minMinute = minute
            if (minute > maxMinute) maxMinute = minute
            validCount++
        }
        if (validCount == 0 && trailers.freezeEnabled) return false
        val sealedByMinute = HashMap<Long, WearSealedDisplayStore.Entry>(trailers.sealedEntries.size)
        trailers.sealedEntries.forEach { entry ->
            val sec = buf.getLong(triplesStart + entry.indexInChunk * 16)
            val mgdl = entry.mgdl10 / 10f
            if (sec > 0L && GlucoseValuePlausibility.isPlausibleMgdl(mgdl)) {
                sealedByMinute[sec / 60L] = WearSealedDisplayStore.Entry(mgdl, entry.viewMode)
            }
        }
        return WearSealedDisplayStore.applyChunk(
            serial = serial,
            fromMinute = if (minMinute <= maxMinute) minMinute else 0L,
            toMinute = maxMinute,
            freezeEnabled = trailers.freezeEnabled,
            sealedByMinute = sealedByMinute,
            persistNow = persistNow,
            coveredMinutes = coveredMinutes,
        )
    }

    /**
     * Runs the newest synced reading through the same outbound path a locally
     * read one takes: Nightscout and LibreView through numdata, the outbound
     * API, the widget, and the xDrip / Gadgetbridge / WearInt
     * broadcasts.
     *
     * While the watch holds the sensor the phone's BLE callback never fires, so
     * every one of those silently stopped for the duration — the phone kept
     * displaying readings it was no longer forwarding anywhere. Alarms and
     * notifications are deliberately not included: the device that read the
     * sensor has already raised them.
     *
     * @param valueMgdl the reading in mg/dL, as the chunk carries it.
     */
    private fun emitExchangeOutputsForSyncedReading(
        serial: String,
        timestampMs: Long,
        valueMgdl: Float,
        rawMgdl: Float,
    ) {
        if (Applic.isWearable || timestampMs <= 0L || !valueMgdl.isFinite() || valueMgdl <= 0f) return
        runCatching {
            // Match local dispatch: single-value exchange destinations belong to the
            // phone's selected primary, not whichever sensor's tail arrived last.
            // Resolve without preferring the incoming serial, so an unselected lane
            // cannot promote itself. Per-sensor storage and the native Nightscout
            // uploader are deliberately independent of this gate.
            val main = SensorIdentity.resolveMainSensor()?.takeIf { it.isNotBlank() } ?: return@runCatching
            if (!SensorIdentity.matches(serial, main)) return@runCatching
            val isMmol = Applic.unit == 1
            val displayValue =
                if (isMmol) (valueMgdl / MGDL_PER_MMOL).toFloat() else valueMgdl
            // The arrow the exchange targets carry has to come from the series,
            // not the single reading; the payload resolver falls back to this.
            val rate = runCatching {
                val from = timestampMs - TREND_WINDOW_MS
                val window = NotificationHistorySource
                    .getDisplayHistory(from, isMmol, serial)
                    .filter { it.timestamp in from..timestampMs }
                if (window.size >= 2) TrendAccess.calculateVelocity(window, false, isMmol) else Float.NaN
            }.getOrDefault(Float.NaN).takeIf { it.isFinite() } ?: 0f
            val primaryText = String.format(Applic.usedlocale, Notify.pureglucoseformat, displayValue)
            val sensorStartMs = runCatching {
                val ptr = Natives.getdataptr(serial)
                if (ptr != 0L) Natives.getSensorStartmsec(ptr) else 0L
            }.getOrDefault(0L)
            val rawDisplay = if (GlucoseValuePlausibility.isPlausibleMgdl(rawMgdl)) {
                if (isMmol) (rawMgdl / MGDL_PER_MMOL).toFloat() else rawMgdl
            } else Float.NaN
            // Preserve this sensor's generation metadata, without borrowing its cached sample.
            val generation = runCatching { Natives.lastglucoseForSensor(serial)?.sensorgen2 }.getOrNull() ?: 0
            val accepted = CurrentGlucoseSource.Snapshot.of(
                LiveReadingLanes.stock(displayValue, rawDisplay), timestampMs, "", rate, serial, generation, 0, "wear",
            )
            SuperGattCallback.emitExchangeOutputs(
                serial,
                displayValue,
                rate,
                0,
                timestampMs,
                sensorStartMs,
                timestampMs / 1000L,
                accepted.sensorGen,
                primaryText,
                // The peer's exact committed event, never a cached local current or a new outbound tail.
                false,
                accepted,
            )
        }.onFailure { Log.stack(LOG_ID, "emitExchangeOutputsForSyncedReading", it) }
    }

    @JvmStatic
    fun onCalibration(data: ByteArray?) {
        if (!Applic.isWearable) return
        val payload = WearCalibrationPayload.decode(data) ?: run {
            Log.w(LOG_ID, "ignored malformed sync2 calibration payload")
            return
        }
        SyncedWearCalibrationProvider.update(payload)
        if (doLog) {
            Log.i(
                LOG_ID,
                "received calibration for ${payload.sensorId}: " +
                    "auto=${payload.auto.anchorsMgdl.size / 3} raw=${payload.raw.anchorsMgdl.size / 3}",
            )
        }
    }

    private fun removalKey(serial: String): String = serial.trim().uppercase()

    private fun shouldIgnoreRemovedSensor(serial: String): Boolean {
        val key = removalKey(serial)
        val removedAt = removalTombstones[key] ?: return false
        val persistedAgain = runCatching {
            tk.glucodata.drivers.ManagedSensorIdentityRegistry.persistedSensorIds(Applic.app)
                .any { SensorIdentity.matches(it, serial) }
        }.getOrDefault(false)
        if (persistedAgain || System.currentTimeMillis() - removedAt > REMOVAL_TOMBSTONE_MS) {
            removalTombstones.remove(key, removedAt)
            return false
        }
        return true
    }
}
