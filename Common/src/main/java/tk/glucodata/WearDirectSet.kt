package tk.glucodata

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/** A full expected live sample interval plus connection/report slack. Do not
 * derive this from chart/backfill timestamps or shorten it near a sample boundary:
 * the new collector can miss the first slot while the old one releases. */
internal object DirectAcquisitionBudget {
    const val ACK_MS = 210_000L
    // READY predates the source ACK; this short local acceptance window is
    // never restarted on duplicate PREPARE, ACK, or grant.
    const val RELEASE_MS = 30_000L
    const val UNKNOWN_MINUTES = 5
    const val MIN_MS = 180_000L
    const val MAX_MS = 360_000L
    fun laneMs(minutes: Int): Long = maxOf(MIN_MS, (minutes.takeIf { it in 1..5 } ?: UNKNOWN_MINUTES) * 60_000L + 60_000L)
    // Watch elapsed starts at ACK send, phone elapsed at ACK receipt. An ACK may
    // arrive late; only the phone decides whether the particular lane timed out.
    const val WATCH_PROOF_MS = ACK_MS + MAX_MS
    // A cold phone needs a fresh ownership reply, not another sensor acquisition.
    const val RESTORE_MS = 60_000L
    fun validElapsed(start: Long, now: Long, budget: Long): Boolean = start >= 0L && now - start in 0 until budget
    fun yieldUntil(nowWall: Long, remainingMs: Long?, peerGone: Boolean): Long =
        if (!peerGone && remainingMs != null) nowWall + remainingMs else 0L
}

/** Direct is one global request. Every eligible lane must complete scoped setup
 * before the single atomic route snapshot can authorize the entire handover. */
internal object WearDirectSet {
    // Revision 1 (unreleased draft) cannot prove that a reading belongs to this activation.
    const val CAPABILITY = "direct-route-set-2"
    private const val PREFS = "wear_direct_set"
    private const val MAGIC = "directSet1"
    private const val MAX_LANES = 16
    private const val RETRY_MS = 60_000L
    internal data class Snapshot(val generation: Long, val enabled: Boolean, val lanes: Map<String, Long>,
        val releaseRequired: Boolean = false)
    internal data class Intent(val snapshot: Snapshot, val epoch: Long = snapshot.generation, val firstProofBaselines: Map<String, Long> = emptyMap(),
        val startedElapsed: Long = -1L, val ackElapsed: Long = -1L,
        val boot: String = "", val budgets: Map<String, Long> = emptyMap(),
        val provedSamples: Map<String, Long> = emptyMap(),
        val restoreUntil: Long = -1L, val restoreBoot: String = "", val readyToken: String = "",
        val releasedElapsed: Long = -1L, val grantAccepted: Boolean = false, val extendedLanes: Set<String> = emptySet())
    internal data class ReleaseGrant(val token: String, val delayMs: Long, val budgets: Map<String, Long>,
        val extended: Set<String> = emptySet(), val committed: Map<String, Long> = emptyMap())
    internal data class Return(val sensor: String, val token: Long)
    internal data class ReadingProof(val node: String, val generation: Long, val sensor: String, val sample: Long,
        val watchBoot: String = "")
    private val worker = ConcurrentHashMap.newKeySet<String>()
    private val retries = ConcurrentHashMap.newKeySet<String>()
    private val returnRetries = ConcurrentHashMap.newKeySet<String>()
    private val restoreWorkers = ConcurrentHashMap.newKeySet<Pair<String, Long>>()
    private data class RestoreProbe(val generation: Long, val nonce: String, val startedElapsed: Long)
    private val restoreProbes = ConcurrentHashMap<String, RestoreProbe>()
    private val progressSent = ConcurrentHashMap<Pair<Long, String>, Long>()
    private val revocationSent = ConcurrentHashMap<Pair<Long, String>, Long>()
    // Only needed if BOOT_COUNT is unavailable and a prior process/boot cannot
    // be identified. Anchor once for this route, not on every BLE gate query.
    private val uncertainSourceFences = ConcurrentHashMap<Triple<String, Long, String>, Long>()
    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    // Elapsed time survives process death, but not a device reboot. If BOOT_COUNT
    // is unavailable, an incomplete route can safely survive only this process.
    private val processMarker = UUID.randomUUID().toString()
    private fun bootMarker(): String = runCatching {
        "boot:${Settings.Global.getInt(requireNotNull(Applic.app).contentResolver, Settings.Global.BOOT_COUNT)}"
    }.getOrDefault(processMarker)
    /** Known BOOT_COUNT mismatch bounds the other device's original grant
     * by one max authority since this boot. If the OS cannot report boot
     * identity, conservatively anchor once at the first reconciliation of
     * this new process instead of treating its long uptime as elapsed grant. */
    private fun boundedFenceDeadline(oldBoot: String, currentBoot: String, saved: Long, now: Long): Long = when {
        oldBoot == currentBoot -> saved
        oldBoot.startsWith("boot:") && currentBoot.startsWith("boot:") -> DirectAcquisitionBudget.MAX_MS
        else -> now + DirectAcquisitionBudget.MAX_MS
    }
    private fun sourceFenceDeadline(node: String, generation: Long, oldBoot: String, boot: String, saved: Long, now: Long): Long =
        if (oldBoot == boot || oldBoot.startsWith("boot:") && boot.startsWith("boot:")) boundedFenceDeadline(oldBoot, boot, saved, now)
        else uncertainSourceFences.computeIfAbsent(Triple(node, generation, boot)) { now + DirectAcquisitionBudget.MAX_MS }

    private fun phoneKey(node: String) = "phone.$node"
    // Transport may be retired for a known older peer. Preserve the modern
    // OFF revision independently: a native legacy command carries no revision.
    private fun offKey(node: String) = "off.floor.$node"
    internal fun modernOffFloor(node: String): Long = maxOf(prefs()?.getLong(offKey(node), 0L) ?: 0L,
        phoneIntent(node)?.snapshot?.takeUnless { it.enabled }?.generation ?: 0L)
    private fun seenKey(node: String) = "seen.$node"
    internal fun watchModernSeen(node: String): Long = prefs()?.getLong(seenKey(node), 0L) ?: 0L
    private fun pendingKey(node: String) = "returns.$node"
    private fun canonical(id: String?) = SensorIdentity.canonicalSensorId(id)?.takeIf(SensorIdentity::isUsableSensorId)
    private fun valid(id: String) = SensorIdentity.isUsableSensorId(id) && id.toByteArray().size <= 242

    private fun frame(s: Snapshot) = JSONObject().put("kind", "route").put("generation", s.generation)
        .put("enabled", s.enabled).put("lanes", JSONObject(s.lanes)).apply {
            if (s.releaseRequired) put("releaseRequired", true)
        }
    private fun decodeFrame(root: JSONObject): Snapshot? = runCatching {
        if (root.optString("kind") != "route" || root.opt("enabled") !is Boolean) return null
        val generation = root.optLong("generation", 0)
        val enabled = root.getBoolean("enabled")
        val values = root.optJSONObject("lanes") ?: return null
        if (generation <= 0 || values.length() > MAX_LANES || (!enabled && values.length() != 0)) return null
        val lanes = values.keys().asSequence().associateWith { key ->
            val token = values.optLong(key, 0)
            if (!valid(key) || token <= 0 || token > generation) return null
            token
        }
        val cooperative = root.opt("releaseRequired")?.let { it as? Boolean ?: return null } ?: false
        if (!enabled && cooperative) return null
        Snapshot(generation, enabled, lanes, cooperative)
    }.getOrNull()
    private fun wire(first: Int, json: JSONObject): ByteArray = byteArrayOf(first.toByte()) +
        json.put("protocol", MAGIC).toString().toByteArray(Charsets.UTF_8)
    private fun parse(data: ByteArray?): JSONObject? = runCatching {
        if (data == null || data.size !in 3..8192 || data[1] != '{'.code.toByte()) return null
        JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).takeIf { it.optString("protocol") == MAGIC }
    }.getOrNull()
    fun isFrame(data: ByteArray?) = parse(data) != null
    private fun grantJson(grant: ReleaseGrant) = JSONObject().put("token", grant.token).put("delayMs", grant.delayMs)
        .put("budgets", JSONObject(grant.budgets)).put("extended", org.json.JSONArray(grant.extended.toList()))
        .put("committed", JSONObject(grant.committed))
    private fun validReadyToken(token: String) = token.length in 1..64 && token.all { it.isLetterOrDigit() || it == '-' }
    private fun parseGrant(s: Snapshot, root: JSONObject): ReleaseGrant? = runCatching {
        if (!s.releaseRequired || !s.enabled) return null
        val token = root.optString("token").takeIf(::validReadyToken) ?: return null
        val delay = root.optLong("delayMs", -1L).takeIf { it in 0 until DirectAcquisitionBudget.RELEASE_MS } ?: return null
        val values = root.optJSONObject("budgets") ?: return null
        if (values.keys().asSequence().toSet() != s.lanes.keys) return null
        val budgets = s.lanes.keys.associateWith { id -> values.optLong(id).takeIf {
            it in DirectAcquisitionBudget.MIN_MS..DirectAcquisitionBudget.MAX_MS
        } ?: return null }
        val items = root.optJSONArray("extended") ?: return null
        val extended = (0 until items.length()).map { items.optString(it) }.toSet()
        if (!s.lanes.keys.containsAll(extended)) return null
        val valuesCommitted = root.optJSONObject("committed") ?: JSONObject()
        if (!s.lanes.keys.containsAll(valuesCommitted.keys().asSequence().toSet())) return null
        val committed = valuesCommitted.keys().asSequence().associateWith { id ->
            valuesCommitted.optLong(id).takeIf { it > 0L } ?: return null
        }
        ReleaseGrant(token, delay, budgets, extended, committed)
    }.getOrNull()
    internal fun encode(s: Snapshot, refresh: String? = null, grant: ReleaseGrant? = null) =
        wire(if (s.enabled) 1 else 0, frame(s).apply {
            if (refresh != null) put("refresh", refresh)
            if (grant != null) put("releaseGrant", grantJson(grant))
        })
    internal fun decode(data: ByteArray?): Snapshot? = parse(data)?.let(::decodeFrame)?.takeIf {
        data!![0].toInt() == (if (it.enabled) 1 else 0) &&
            // Empty ON is only a local preparation state, never a route.
            (!it.enabled || (it.lanes.isNotEmpty() && it.lanes.values.all { token -> token == it.generation }))
    }
    internal fun ack(s: Snapshot, refresh: String? = null, samples: Map<String, Long> = emptyMap(),
        ready: String? = null, granted: Boolean = false) =
        wire(0, JSONObject().put("kind", "ack").put("route", frame(s)).apply {
            if (refresh != null) put("refresh", refresh).put("samples", JSONObject(samples))
            if (ready != null) put("ready", ready).put("granted", granted)
        })
    private fun returnWire(r: Return) = wire(0, JSONObject().put("kind", "return").put("sensor", r.sensor).put("token", r.token))

    internal fun phoneIntent(node: String): Intent? = decodePhoneIntent(prefs()?.getString(phoneKey(node), null))
    private fun decodePhoneIntent(value: String?): Intent? = runCatching {
        val root = JSONObject(value ?: return null)
        val snapshot = decodeFrame(root) ?: return null
        val values = root.optJSONObject("firstProofBaselines")
        val baselines = snapshot.lanes.keys.associateWith { values?.optLong(it, 0L)?.coerceAtLeast(0L) ?: 0L }
        val savedBudgets = root.optJSONObject("budgets")
        val budgets = snapshot.lanes.keys.associateWith { id ->
            savedBudgets?.optLong(id, DirectAcquisitionBudget.MAX_MS)?.takeIf {
                it in DirectAcquisitionBudget.MIN_MS..DirectAcquisitionBudget.MAX_MS
            } ?: DirectAcquisitionBudget.MAX_MS
        }
        val proof = root.optJSONObject("provedSamples")
        val proved = snapshot.lanes.keys.mapNotNull { id ->
            proof?.optLong(id, 0L)?.takeIf { it > baselines.getValue(id) }?.let { id to it }
        }.toMap()
        Intent(snapshot, root.optLong("epoch", snapshot.generation), baselines, root.optLong("startedElapsed", -1L),
            root.optLong("ackElapsed", -1L), root.optString("boot"), budgets, proved,
            root.optLong("restoreUntil", -1L), root.optString("restoreBoot"), root.optString("readyToken"),
            root.optLong("releasedElapsed", -1L), root.optBoolean("grantAccepted"),
            root.optJSONArray("extendedLanes")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it in snapshot.lanes }.toSet() }.orEmpty())
    }.getOrNull()
    internal fun phoneNodes(): Set<String> = prefs()?.all?.keys.orEmpty().filter { it.startsWith("phone.") }
        .map { it.removePrefix("phone.") }.toSet()
    internal fun assigned(node: String): Set<String>? = phoneIntent(node)?.snapshot?.lanes?.keys
    internal fun enabled(node: String): Boolean? = phoneIntent(node)?.snapshot?.enabled
    /** A partial or outdated acknowledgement authorizes no lane. */
    internal fun acknowledgedLanes(desired: Snapshot, acknowledged: Snapshot?): Set<String> =
        if (desired.enabled && desired == acknowledged) desired.lanes.keys else emptySet()
    internal fun effectiveAssigned(node: String): Set<String>? {
        val desired = phoneIntent(node)?.snapshot ?: return null
        val acknowledged = runCatching { decodeFrame(JSONObject(prefs()?.getString("ack.snapshot.$node", null) ?: "{}")) }.getOrNull()
        return acknowledgedLanes(desired, acknowledged)
    }
    fun effectiveNodeFor(serial: String): String? = phoneNodes().firstOrNull { node ->
        effectiveAssigned(node)?.any { SensorIdentity.matches(it, serial) } == true
    }
    /** A queued Return belongs to the old route, not a subsequently committed
     * generation (even before its ACK). Do not clear the new lane's peer proof.
     * Serialize the small state mutation with route and proof commits. */
    @Synchronized internal fun runIfNoCommittedLane(serial: String, action: () -> Unit): Boolean {
        if (phoneNodes().any { node -> phoneIntent(node)?.snapshot?.let { route ->
                route.enabled && route.lanes.keys.any { SensorIdentity.matches(it, serial) }
            } == true }) return false
        action()
        return true
    }

    @Synchronized internal fun acknowledge(node: String, snapshot: Snapshot, ready: String? = null, granted: Boolean = false): Boolean {
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return false
        val now = SystemClock.elapsedRealtime()
        if (snapshot.releaseRequired && (ready == null || !validReadyToken(ready) ||
                state.readyToken.isNotEmpty() && state.readyToken != ready || granted && state.releasedElapsed < 0L)) return false
        val next = if (snapshot.enabled && state.ackElapsed < 0L) {
            if (state.boot != bootMarker() || !DirectAcquisitionBudget.validElapsed(state.startedElapsed, now, DirectAcquisitionBudget.ACK_MS)) return false
            state.copy(ackElapsed = now, readyToken = ready.orEmpty())
        } else if (snapshot.releaseRequired && granted) state.copy(grantAccepted = true) else state
        // The first complete ACK opens the acquisition budget. A repeat is not
        // a new attempt, and the phone cannot release before this commit.
        return prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.putLong("ack.$node", snapshot.generation)
            ?.putString("ack.snapshot.$node", frame(snapshot).toString())?.commit() == true
    }

    private fun phoneFrame(state: Intent): String = frame(state.snapshot).put("epoch", state.epoch)
        .put("startedElapsed", state.startedElapsed).put("ackElapsed", state.ackElapsed).put("boot", state.boot)
        .put("firstProofBaselines", JSONObject(state.firstProofBaselines)).put("budgets", JSONObject(state.budgets))
        .put("provedSamples", JSONObject(state.provedSamples))
        .put("restoreUntil", state.restoreUntil).put("restoreBoot", state.restoreBoot)
        .put("readyToken", state.readyToken).put("releasedElapsed", state.releasedElapsed)
        .put("grantAccepted", state.grantAccepted).put("extendedLanes", org.json.JSONArray(state.extendedLanes.toList())).toString()

    /** Source holds each possibly consumed initial grant until its actual
     * original authority expires, or the exact target application confirms
     * revocation. Admission TTL alone cannot fence an already active target. */
    private fun grantHoldFrame(node: String, state: Intent, offGeneration: Long): String? {
        if (!state.snapshot.releaseRequired || state.releasedElapsed < 0L) return null
        val now = SystemClock.elapsedRealtime()
        val boot = bootMarker()
        val deadlines = state.snapshot.lanes.keys.mapNotNull { lane ->
            val until = sourceFenceDeadline(node, state.snapshot.generation, state.boot, boot, now + remaining(state, lane, now), now)
            (until.takeIf { it > now })?.let { lane to it }
        }.toMap()
        if (deadlines.isEmpty()) return null
        return JSONObject().put("boot", boot).put("off", offGeneration)
            .put("generation", state.snapshot.generation).put("ready", state.readyToken)
            .put("deadlines", JSONObject(deadlines)).toString()
    }
    private fun grantHold(node: String): JSONObject? = runCatching {
        JSONObject(prefs()?.getString("grant.hold.$node", null) ?: return null)
    }.getOrNull()
    private fun grantHoldUntil(node: String, serial: String? = null): Long = grantHold(node)?.let { root ->
        holdDeadline(node, root, serial, bootMarker(), SystemClock.elapsedRealtime())
    } ?: 0L

    private fun holdDeadline(node: String, root: JSONObject, serial: String?, boot: String, now: Long): Long {
        val lanes = root.optJSONObject("deadlines") ?: return 0L
        return lanes.keys().asSequence().filter { serial == null || SensorIdentity.matches(it, serial) }
            .map { sourceFenceDeadline(node, root.optLong("generation"), root.optString("boot"), boot, lanes.optLong(it, 0L), now) }
            .filter { it > now }.maxOrNull() ?: 0L
    }
    internal fun phoneGrantHoldUntil(serial: String): Long = prefs()?.all?.keys.orEmpty().asSequence()
        .filter { it.startsWith("grant.hold.") }.maxOfOrNull { grantHoldUntil(it.removePrefix("grant.hold."), serial) } ?: 0L

    /** A cold source has not yet reconstructed its callback release cohort,
     * but the persisted grant can already be in use at the target. Read both
     * live grant and canceled hold from ONE preference snapshot: OFF moves the
     * authority into its hold atomically, so a connection cannot slip between
     * the two reads. No route/driver monitor, no I/O beyond local prefs. */
    internal fun phoneAcquisitionFenceUntil(serial: String): Long {
        val values = prefs()?.all.orEmpty()
        val boot = bootMarker()
        val now = SystemClock.elapsedRealtime()
        return values.entries.maxOfOrNull { (key, value) ->
            when {
                key.startsWith("grant.hold.") -> runCatching {
                    holdDeadline(key.removePrefix("grant.hold."), JSONObject(value as? String ?: "{}"), serial, boot, now)
                }.getOrDefault(0L)
                key.startsWith("phone.") -> {
                    val state = decodePhoneIntent(value as? String)
                    val lane = state?.snapshot?.takeIf { it.enabled && it.releaseRequired && state.releasedElapsed >= 0L }
                        ?.lanes?.keys?.firstOrNull { SensorIdentity.matches(it, serial) && it !in state.provedSamples }
                    if (state == null || lane == null) 0L else sourceFenceDeadline(key.removePrefix("phone."),
                        state.snapshot.generation, state.boot, boot, now + remaining(state, lane, now), now).takeIf { it > now } ?: 0L
                }
                else -> 0L
            }
        } ?: 0L
    }

    /** Reconciliation at the expiry removes spent fences, so an unrelated
     * later reboot cannot recreate a hold that already ended. */
    private fun normalizeFence(root: JSONObject, sourceNode: String? = null): Boolean {
        val lanes = root.optJSONObject("deadlines") ?: return false
        val boot = bootMarker()
        val oldBoot = root.optString("boot")
        val now = SystemClock.elapsedRealtime()
        var changed = oldBoot != boot
        for (lane in lanes.keys().asSequence().toList()) {
            val old = lanes.optLong(lane, 0L)
            val until = if (sourceNode == null) boundedFenceDeadline(oldBoot, boot, old, now)
                else sourceFenceDeadline(sourceNode, root.optLong("generation"), oldBoot, boot, old, now)
            if (until <= now) { lanes.remove(lane); changed = true }
            else if (until != old) { lanes.put(lane, until); changed = true }
        }
        if (changed) root.put("boot", boot)
        return changed
    }

    internal fun expirePhoneGrantHolds() {
        val shared = prefs() ?: return
        val keys = shared.all.keys.filter { it.startsWith("grant.hold.") }
        if (keys.isEmpty()) return
        synchronized(this) {
            val edit = shared.edit()
            var changed = false
            for (key in keys) {
                val root = grantHold(key.removePrefix("grant.hold.")) ?: continue
                if (!normalizeFence(root, key.removePrefix("grant.hold."))) continue
                changed = true
                if (root.optJSONObject("deadlines")?.length() == 0) edit.remove(key)
                else edit.putString(key, root.toString())
            }
            if (changed) edit.commit()
        }
    }

    @Synchronized private fun acceptRevocation(node: String, off: Long, generation: Long, token: String, lane: String): Boolean {
        val current = phoneIntent(node)?.snapshot ?: return false
        if (current.enabled || current.generation != off) return false
        val hold = grantHold(node) ?: return false
        val deadlines = hold.optJSONObject("deadlines") ?: return false
        if (hold.optLong("off") != off || hold.optLong("generation") != generation ||
            hold.optString("ready") != token || !deadlines.has(lane)) return false
        deadlines.remove(lane)
        return prefs()?.edit()?.apply {
            if (deadlines.length() == 0) remove("grant.hold.$node")
            else putString("grant.hold.$node", hold.toString())
        }?.commit() == true
    }

    private fun savePhone(node: String, state: Intent, hold: String? = null): Boolean = prefs()?.edit()?.putString(phoneKey(node), phoneFrame(state))
        ?.remove("ack.$node")?.remove("ack.snapshot.$node")
        ?.remove("acquired.$node")?.apply {
            if (hold != null) putString("grant.hold.$node", hold)
            if (!state.snapshot.enabled) putLong(offKey(node), maxOf(modernOffFloor(node), state.snapshot.generation))
        }?.commit() == true
    private fun next(node: String, s: Snapshot?, now: Long = System.currentTimeMillis()) = WearRouteProtocol.nextGeneration(
        maxOf(s?.generation ?: 0L, modernOffFloor(node), WearRoutingRequest.legacyGeneration(node)), now)
    internal fun begin(node: String, enabled: Boolean): Intent? = synchronized(WearRoutingRequest) { synchronized(this) {
        val previous = phoneIntent(node)
        if (previous?.snapshot?.enabled == enabled) return previous
        if (enabled && grantHoldUntil(node) > 0L) return null
        val state = Intent(Snapshot(next(node, previous?.snapshot), enabled, emptyMap()))
        WearDirectSetup.cancel(node)
        state.takeIf { savePhone(node, it, if (!enabled && previous != null) grantHoldFrame(node, previous, state.snapshot.generation) else null) }
    } }
    /** New peer capability is explicit, never inferred from silence. */
    fun negotiate(node: String): Boolean? {
        var known = WearProtocol.directSetCapability(node)
        if (known == null) {
            MessageSender.requestProtocol(node)
            val until = SystemClock.elapsedRealtime() + 3_000
            while (known == null && SystemClock.elapsedRealtime() < until) {
                Thread.sleep(100)
                known = WearProtocol.directSetCapability(node)
            }
        }
        return known
    }
    fun apply(sender: MessageSender, node: String, on: Boolean, enter: Boolean, mayApply: () -> Boolean,
              netInfo: () -> ByteArray?, migrating: WearRouteProtocol.Command? = null): Boolean {
        if (!mayApply()) return false
        val info = netInfo()
        if (on && info == null && migrating == null) return false
        if (!mayApply()) return false
        val previous = phoneIntent(node)
        val legacy = WearRoutingRequest.legacyAssignedIfDirect(node)
        if (!on) {
            val state = begin(node, false) ?: return false
            WearRoutingRequest.recordEnterOnly(node, enter)
            info?.let { sender.sendnetinfo(node, it) }
            (previous?.snapshot?.lanes?.keys.orEmpty() + listOfNotNull(legacy)).forEach { SensorOwnershipRuntime.requestPhoneOwnership(it, true) }
            val sent = sender.sendDirectSetRoute(node, encode(state.snapshot))
            scheduleRetry(node)
            SensorOwnershipRuntime.onDirectRouteChangedSet()
            return sent
        }
        if (!worker.add(node)) return false
        var monitorStarted = false
        var attemptEpoch: Long? = null
        try {
            // Preserve the legacy route until the entire replacement batch is ready.
            val intent = synchronized(WearRoutingRequest) {
                // The native legacy request has no generation: recheck its
                // authorization in the same transaction that writes a new ON.
                if (!mayApply()) return false
                if (migrating != null) migrationIntent(node, migrating) else begin(node, true)
            } ?: return false
            val epoch = intent.epoch
            if (migrating == null) attemptEpoch = epoch
            fun current() = mayApply() && (if (migrating != null) migrationIntent(node, migrating) != null else phoneIntent(node)?.epoch == epoch)
            fun fail(): Boolean { attemptEpoch?.let { abortGlobal(node, it) }; return false }
            if (migrating == null) WearRoutingRequest.recordEnterOnly(node, enter)
            info?.let { sender.sendnetinfo(node, it) }
            if (!current()) return fail()
            val existing = intent.snapshot
            val required = eligibleLanes().toSet()
            if (!validBatch(required) || required.any { WearRoutingRequest.assignedElsewhere(node, it) }) {
                return fail()
            }
            // An amounts-only settings action must not restart a working global route.
            if (existing.lanes.isNotEmpty()) {
                if (existing.lanes.keys != required) return fail()
                if (existing.releaseRequired && WearProtocol.cooperativeReleaseCapability(node) != true) {
                    sendCurrent(node); return false
                }
                val sent = sender.sendDirectSetRoute(node, outgoingFrame(node, intent))
                scheduleRetry(node)
                return sent
            }
            val context = Applic.app ?: return fail()
            val prepared = ArrayList<WearDirectSetup.Pending>()
            for (id in required) {
                if (!current()) return fail()
                val request = WearDirectSetup.begin(node, id, epoch) ?: return fail()
                try {
                    val payload = ManagedSensorHandoff.forSelectedSensor(context, id)
                    if (!WearDirectSetup.awaitApplication(sender, request, payload, allowNativeLegacy = false)) {
                        return fail()
                    }
                    prepared += request
                } finally { WearDirectSetup.finish(request) }
            }
            if (!current()) return fail()
            if (WearProtocol.cooperativeReleaseCapability(node) == null) return fail()
            val baselines = required.associateWith { SensorOwnershipRuntime.peerReadingProofSample(it, node) }
            val snapshot = commitPreparedAll(node, epoch, prepared, baselines, migrating) ?: return fail()
            attemptEpoch = epoch
            if (snapshot.releaseRequired && WearProtocol.cooperativeReleaseCapability(node) != true) return fail()
            if (!sender.sendDirectSetRoute(node, encode(snapshot))) { abortGlobal(node, epoch); return false }
            scheduleRetry(node)
            SensorOwnershipRuntime.onDirectRouteChangedSet()
            val committed = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return false
            monitorStarted = true
            monitorGlobal(node, committed)
            return true
        } catch (th: Throwable) {
            attemptEpoch?.let { abortGlobal(node, it) }
            Log.stack("WearDirectSet", "global Direct preparation", th)
            return false
        } finally { if (!monitorStarted) worker.remove(node) }
    }

    private fun migrationIntent(node: String, command: WearRouteProtocol.Command): Intent? =
        if (command.direct && phoneIntent(node) == null && WearRoutingRequest.currentCommand(node) == command)
            Intent(Snapshot(command.generation, true, emptyMap())) else null

    private fun validBatch(ids: Set<String>) = ids.isNotEmpty() && ids.size <= MAX_LANES && ids.all(::valid)

    /** Exact scoped application receipts are bound to this intent epoch. The
     * actual current eligible set is rechecked after preparation, so no partial
     * roster can become Direct even if sensors change during setup. */
    internal fun commitPreparedAll(node: String, epoch: Long, prepared: List<WearDirectSetup.Pending>,
        baselines: Map<String, Long> = emptyMap(), migrating: WearRouteProtocol.Command? = null,
        eligible: () -> Set<String> = { eligibleLanes().toSet() }): Snapshot? = synchronized(WearRoutingRequest) { synchronized(this) {
        val state = (if (migrating == null) phoneIntent(node) else migrationIntent(node, migrating)) ?: return null
        val required = eligible()
        val supplied = prepared.map { it.ticket.sensor }.toSet()
        if (!state.snapshot.enabled || state.epoch != epoch || state.snapshot.lanes.isNotEmpty() ||
            !validBatch(required) || supplied != required || prepared.size != required.size ||
            (migrating != null && required.none { SensorIdentity.matches(it, migrating.serial) }) ||
            prepared.any { it.nodeId != node || it.routeEpoch != epoch || it.result.get() != true } ||
            required.any { WearRoutingRequest.assignedElsewhere(node, it) || phoneGrantHoldUntil(it) > 0L }) return null
        val generation = next(node, state.snapshot)
        val snapshot = Snapshot(generation, true, required.associateWith { generation }, WearProtocol.supportsCooperativeRelease(node))
        // Preserve the pre-activation proof boundary across process death.
        // This is local comparison metadata only, never part of the wire route.
        val budgets = required.associateWith { id -> DirectAcquisitionBudget.laneMs(runCatching {
            SensorBluetooth.mygatts().firstOrNull { SensorIdentity.matches(it.SerialNumber, id) }?.readingIntervalMinutes ?: 0
        }.getOrDefault(0)) }
        state.copy(snapshot = snapshot, startedElapsed = SystemClock.elapsedRealtime(), boot = bootMarker(), budgets = budgets,
            firstProofBaselines = required.associateWith { baselines[it]?.coerceAtLeast(0L) ?: 0L })
            .takeIf { savePhone(node, it) }?.snapshot
    } }

    /** Abort only the still-current global activation, without parking or
     * excluding the sensor that failed. The OFF tombstone supersedes every lane. */
    internal fun abortGlobal(node: String, epoch: Long, stillFailed: (Intent) -> Boolean = { true }): Boolean {
        val lanes = synchronized(WearRoutingRequest) { synchronized(this) {
            val state = phoneIntent(node) ?: return false
            if (!state.snapshot.enabled || state.epoch != epoch || !stillFailed(state)) return false
            begin(node, false) ?: return false
            state.snapshot.lanes.keys
        } }
        lanes.forEach { SensorOwnershipRuntime.requestPhoneOwnership(it, true) }
        Log.w("WearDirectSet", "global Direct acquisition/return ended; returning all sensors to phone")
        sendCurrent(node)
        SensorOwnershipRuntime.onDirectRouteChangedSet()
        UiRefreshBus.requestStatusRefresh()
        return true
    }

    /** Initial setup and first-acquisition budget remain all-or-none. A lane
     * that has already proved acquisition may fall back temporarily while a
     * slower sibling is still acquiring. Only explicit Return/OFF (or the
     * known legacy status contract) ends an already acquired request. */
    internal fun abortOnPhoneFallback(node: String, serial: String, generation: Long, phoneShouldRead: Boolean): Boolean {
        val state = phoneIntent(node) ?: return false
        if (!phoneShouldRead) return false
        return abortGlobal(node, state.epoch) { current ->
            current.snapshot.generation == generation &&
                effectiveAssigned(node)?.any { SensorIdentity.matches(it, serial) } == true &&
                (!acquiredLane(node, current, serial) ||
                    SensorOwnershipRuntime.confirmedDirectStandDown(node, serial, generation))
        }
    }

    private fun acquiredLane(node: String, state: Intent, serial: String): Boolean =
        acquisitionCompleted(node, state.snapshot) || state.provedSamples.keys.any { SensorIdentity.matches(it, serial) }

    internal fun acquiredLaneGeneration(node: String, serial: String, generation: Long): Boolean =
        phoneIntent(node)?.let { it.snapshot.generation == generation &&
            effectiveAssigned(node)?.any { id -> SensorIdentity.matches(id, serial) } == true && acquiredLane(node, it, serial) } == true

    internal fun globalAcquired(snapshot: Snapshot, acknowledged: Set<String>, proof: (String) -> Boolean): Boolean =
        snapshot.enabled && snapshot.lanes.isNotEmpty() && acknowledged == snapshot.lanes.keys && snapshot.lanes.keys.all(proof)

    /** Once all fresh proofs establish this exact generation, subsequent loss
     * is handled by the ownership runtime's normal peer-loss/fallback policy.
     * Do not restart the first-acquisition deadline every heartbeat. */
    @Synchronized internal fun recordAcquired(node: String, snapshot: Snapshot, proof: (String) -> Boolean): Boolean {
        if (phoneIntent(node)?.snapshot != snapshot || !globalAcquired(snapshot, effectiveAssigned(node).orEmpty(), proof)) return false
        return prefs()?.edit()?.putLong("acquired.$node", snapshot.generation)?.commit() == true
    }
    internal fun acquisitionCompleted(node: String, snapshot: Snapshot): Boolean =
        snapshot.enabled && snapshot == phoneIntent(node)?.snapshot &&
            prefs()?.getLong("acquired.$node", 0L) == snapshot.generation &&
            effectiveAssigned(node) == snapshot.lanes.keys

    /** First acquisition is a durable fact about this exact generation, not a
     * current ownership report. Once proven, a lane is governed by ordinary
     * peer-loss policy while another, slower lane is still acquiring. */
    @Synchronized internal fun recordActivationProof(node: String, intent: Intent): Boolean {
        val current = phoneIntent(node)?.takeIf { it.snapshot == intent.snapshot } ?: return false
        if (current.boot != bootMarker()) return false
        return recordAcquired(node, current.snapshot) { it in current.provedSamples }
    }

    private fun remaining(state: Intent, id: String, now: Long): Long {
        if (state.boot != bootMarker() || state.ackElapsed < 0L || now < state.ackElapsed) return 0L
        val budget = state.budgets[id] ?: DirectAcquisitionBudget.MAX_MS
        if (!state.snapshot.releaseRequired) return (budget - (now - state.ackElapsed)).coerceAtLeast(0L)
        val hard = state.ackElapsed + DirectAcquisitionBudget.MAX_MS
        val deadline = when {
            state.releasedElapsed < 0L -> state.ackElapsed + DirectAcquisitionBudget.RELEASE_MS
            id in state.extendedLanes -> hard
            else -> minOf(hard, state.releasedElapsed + budget)
        }
        return (deadline - now).coerceAtLeast(0L)
    }

    /** null: this process has established the lane's generation (ordinary loss/fallback policy).
     * Zero: expired. A restored proof gets only a short, durable refresh window,
     * never another acquisition budget. */
    @Synchronized internal fun pendingLaneRemaining(node: String, serial: String, generation: Long): Long? {
        val state = phoneIntent(node)?.takeIf { it.snapshot.generation == generation } ?: return null
        val id = state.snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        val now = SystemClock.elapsedRealtime()
        if (!acquisitionCompleted(node, state.snapshot) && id !in state.provedSamples)
            return remaining(state, id, now)
        if (SensorOwnershipRuntime.confirmedDirectGeneration(node, id, generation)) return null
        val restored = beginRestore(node, state, now) ?: return 0L
        val left = restoreRemaining(restored, now)
        if (left > 0L) refreshRestored(node, restored.snapshot)
        return left
    }

    private fun beginRestore(node: String, state: Intent, now: Long = SystemClock.elapsedRealtime()): Intent? {
        // Keep the original deadline even across repeated process restarts.
        if (state.restoreUntil >= 0L) return state
        val unproved = if (acquisitionCompleted(node, state.snapshot)) emptySet()
            else state.snapshot.lanes.keys - state.provedSamples.keys
        val budget = minOf(DirectAcquisitionBudget.RESTORE_MS, unproved.minOfOrNull { remaining(state, it, now) } ?: Long.MAX_VALUE)
        val next = state.copy(restoreUntil = now + budget, restoreBoot = bootMarker())
        return next.takeIf { prefs()?.edit()?.putString(phoneKey(node), phoneFrame(it))?.commit() == true }
    }

    /** Discovery can precede Bluetooth.start(), which only sets bluetoothStarted
     * after restoring callbacks. A completed assignment cannot infer removal
     * from an uninitialized roster, even after fallback. This does not open a
     * hold or retry window. Incomplete acquisition keeps its original deadline;
     * once initialized, actual roster changes still revoke Direct. */
    @Synchronized private fun waitForColdRoster(node: String, snapshot: Snapshot): Boolean {
        if (SensorBluetooth.blueone?.bluetoothStarted == true) return false
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return false
        if (acquisitionCompleted(node, snapshot)) return true
        val proven = state.provedSamples.keys
        // A cold process may have acknowledged the route without receiving
        // its first proof yet. The already-running acquisition clock still
        // bounds callback restoration; do not treat an empty proof map as OFF.
        if (proven.isEmpty()) {
            if (effectiveAssigned(node) != snapshot.lanes.keys || acquisitionExpired(state)) return false
        } else if (state.restoreUntil < 0L && proven.all {
                SensorOwnershipRuntime.confirmedDirectGeneration(node, it, snapshot.generation)
            }) return false
        val restored = beginRestore(node, state) ?: return false
        if (restoreRemaining(restored) == 0L) return false
        refreshRestored(node, snapshot)
        return true
    }

    /** Recovery after an actual temporary phone fallback needs fresh selected
     * ownership, not a second yield window. Reuse the refresh transaction with
     * the hold already expired; ordinary fresh selected reports may also resolve it. */
    @Synchronized internal fun requestAcquiredRefresh(node: String, generation: Long) {
        val state = phoneIntent(node)?.takeIf { it.snapshot.generation == generation } ?: return
        if (state.restoreUntil >= 0L || !acquisitionCompleted(node, state.snapshot)) return
        val next = state.copy(restoreUntil = SystemClock.elapsedRealtime(), restoreBoot = bootMarker())
        if (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.commit() == true) restoreProbes.remove(node)
    }

    private fun restoreRemaining(state: Intent, now: Long = SystemClock.elapsedRealtime()): Long =
        if (state.restoreBoot == bootMarker()) (state.restoreUntil - now).coerceIn(0L, DirectAcquisitionBudget.RESTORE_MS) else 0L

    /** Recovery after an acquired route's wait expires can confirm ownership,
     * but must never delay phone collection again. Bound the challenge itself
     * so a delayed reply from an old disconnected period cannot refresh it. */
    @Synchronized internal fun restoreFrame(node: String, snapshot: Snapshot): ByteArray? {
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot && it.restoreUntil >= 0L } ?: return null
        if (restoreRemaining(state) == 0L && !acquisitionCompleted(node, snapshot)) return null
        val now = SystemClock.elapsedRealtime()
        val probe = restoreProbes[node]?.takeIf {
            it.generation == snapshot.generation && DirectAcquisitionBudget.validElapsed(it.startedElapsed, now, DirectAcquisitionBudget.RESTORE_MS)
        } ?: RestoreProbe(snapshot.generation, UUID.randomUUID().toString(), now).also { restoreProbes[node] = it }
        return encode(snapshot, probe.nonce)
    }

    private fun refreshRestored(node: String, snapshot: Snapshot) {
        val key = node to snapshot.generation
        if (!restoreWorkers.add(key)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (MessageSender.outgoingAllowed()) {
                    val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: break
                    if (restoreRemaining(state) == 0L) break
                    val frame = restoreFrame(node, snapshot) ?: break
                    MessageSender.getMessageSender()?.sendDirectSetRoute(node, frame)
                    delay(5_000)
                }
            } finally {
                restoreWorkers.remove(key)
                val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot }
                if (state != null && state.restoreUntil >= 0L && restoreRemaining(state) == 0L) {
                    // There may be no callback yet to schedule reconciliation.
                    ensurePrepared(node)
                    SensorOwnershipRuntime.onDirectRouteChangedSet()
                }
            }
        }
    }

    /** The watch must echo this process's challenge for the exact route. A
     * heartbeat or a delayed response from before this probe cannot confirm
     * ownership. Refresh never counts toward missing first-acquisition proof. */
    @Synchronized private fun acceptRestored(node: String, snapshot: Snapshot, reply: JSONObject) {
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return
        if (state.restoreUntil < 0L || (restoreRemaining(state) == 0L && !acquisitionCompleted(node, snapshot))) return
        val probe = restoreProbes[node] ?: return
        if (probe.generation != snapshot.generation || reply.optString("refresh") != probe.nonce ||
            !DirectAcquisitionBudget.validElapsed(probe.startedElapsed, SystemClock.elapsedRealtime(), DirectAcquisitionBudget.RESTORE_MS)) return
        val samples = reply.optJSONObject("samples") ?: return
        var restored = state
        for (id in snapshot.lanes.keys) {
            if (id !in state.provedSamples && !acquisitionCompleted(node, snapshot)) continue
            if (SensorOwnershipRuntime.hasCurrentDirectReport(node, id, snapshot.generation)) continue
            val sample = samples.optLong(id)
            if (sample <= 0L || sample < (state.provedSamples[id] ?: 0L)) continue
            if (!SensorOwnershipRuntime.onDirectReadingProof(node, id, sample, snapshot.generation, restored = true) &&
                SensorOwnershipRuntime.usesCommonPeerEvidence(node, id)) continue
            restored = restored.copy(provedSamples = restored.provedSamples + (id to sample))
        }
        clearRestoreIfConfirmed(node, restored)

    }

    private fun clearRestoreIfConfirmed(node: String, state: Intent) {
        if (state.restoreUntil < 0L) return
        val proven = if (acquisitionCompleted(node, state.snapshot)) state.snapshot.lanes.keys else state.provedSamples.keys
        val next = if (state.snapshot.lanes.keys == eligibleLanes().toSet() &&
            proven.all { SensorOwnershipRuntime.hasCurrentDirectReport(node, it, state.snapshot.generation) })
            state.copy(restoreUntil = -1L, restoreBoot = "") else state
        if (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.commit() == true && next.restoreUntil < 0L)
            restoreProbes.remove(node)
    }

    internal fun acquisitionExpired(state: Intent, now: Long = SystemClock.elapsedRealtime()): Boolean {
        if (state.boot != bootMarker()) return true
        if (state.ackElapsed < 0L) return !DirectAcquisitionBudget.validElapsed(state.startedElapsed, now, DirectAcquisitionBudget.ACK_MS)
        val unproved = state.snapshot.lanes.keys - state.provedSamples.keys
        if (unproved.isNotEmpty()) return unproved.any { remaining(state, it, now) == 0L }
        // If saving the final complete generation repeatedly failed, do not
        // leave this request pending indefinitely after every lane had a chance.
        return state.snapshot.lanes.keys.all { remaining(state, it, now) == 0L }
    }

    @Synchronized private fun acquisitionExpired(node: String, snapshot: Snapshot): Boolean =
        phoneIntent(node)?.takeIf { it.snapshot == snapshot }?.let { acquisitionExpired(it) } ?: false

    /** Called only for a generation-tagged accepted local Watch sample. Do
     * not promote a history-only/old report to a proof or latch a late packet. */
    @Synchronized internal fun acceptActivationProof(node: String, id: String, generation: Long, sample: Long): Boolean {
        val state = phoneIntent(node) ?: return false
        val now = SystemClock.elapsedRealtime()
        if (state.snapshot.lanes[id] != generation || state.boot != bootMarker() ||
            sample <= (state.firstProofBaselines[id] ?: 0L) || sample <= (state.provedSamples[id] ?: 0L)) return false
        // A delayed packet from before a phone restart is not a response to
        // this process. An already-proved lane must refresh its current state.
        if ((id in state.provedSamples || acquisitionCompleted(node, state.snapshot)) &&
            !SensorOwnershipRuntime.confirmedDirectGeneration(node, id, generation)) return false
        if (state.snapshot.releaseRequired && state.releasedElapsed < 0L) return false
        val timely = if (state.ackElapsed < 0L) DirectAcquisitionBudget.validElapsed(state.startedElapsed, now, DirectAcquisitionBudget.ACK_MS)
            else remaining(state, id, now) > 0L
        if (!timely) return false
        // Bind acquisition before exposing its durable first-proof bit. A newer
        // current receipt or a negative may already be present, in which case
        // the historical first proof must not change current availability.
        if (!SensorOwnershipRuntime.onDirectReadingProof(node, id, sample, generation) &&
            SensorOwnershipRuntime.usesCommonPeerEvidence(node, id)) return false
        // A proved lane stays proved; remember its greatest accepted sample so
        // a duplicate or reordered older proof cannot refresh current ownership.
        val next = state.copy(provedSamples = state.provedSamples + (id to sample))
        if (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.commit() != true) return false
        clearRestoreIfConfirmed(node, next)
        return true
    }

    /** Same bounded acquisition window as before, but success is all-or-none.
     * A stale receipt from before this attempt cannot establish ownership. */
    /** The phone's READY commit is not a release grant. The arbitration
     * executor must first block and actually relinquish every matching source
     * transport. Check outside the route monitor (driver callbacks may take
     * their own monitor), then compare the exact generation before saving. */
    internal fun tryReleaseGrant(node: String): Boolean {
        val observed = phoneIntent(node)?.takeIf { it.snapshot.releaseRequired && it.snapshot.enabled &&
            it.ackElapsed >= 0L && it.releasedElapsed < 0L } ?: return false
        if (!observed.snapshot.lanes.keys.all(SensorOwnershipRuntime::sourceLaneQuiescedForHandoff)) return false
        val released = synchronized(this) {
            val state = phoneIntent(node)?.takeIf { it.snapshot == observed.snapshot && it.readyToken == observed.readyToken &&
                it.releasedElapsed < 0L && it.boot == bootMarker() } ?: return false
            val now = SystemClock.elapsedRealtime()
            if (!MessageSender.outgoingAllowed() || WearProtocol.cooperativeReleaseCapability(node) != true ||
                !state.snapshot.lanes.keys.all { SensorOwnershipRuntime.hasStoodDown(it) && phoneGrantHoldUntil(it) == 0L } ||
                !DirectAcquisitionBudget.validElapsed(state.ackElapsed, now, DirectAcquisitionBudget.RELEASE_MS)) return false
            state.copy(releasedElapsed = now).takeIf { prefs()?.edit()?.putString(phoneKey(node), phoneFrame(it))?.commit() == true }
        } ?: return false
        if (phoneIntent(node)?.snapshot == released.snapshot) sendCurrent(node)
        return true
    }

    private fun releaseGrant(state: Intent): ReleaseGrant? = if (state.snapshot.releaseRequired && state.releasedElapsed >= 0L)
        ReleaseGrant(state.readyToken, state.releasedElapsed - state.ackElapsed, state.budgets, state.extendedLanes, state.provedSamples) else null

    /** A cold phone must re-establish its local release gate before resending
     * an initial grant. A previously acquired route can use its existing restore
     * probe; duplicate grant frames cannot activate a new token. */
    private fun outgoingFrame(node: String, state: Intent, refresh: String? = null): ByteArray {
        val grant = releaseGrant(state)?.takeIf {
            state.boot == bootMarker() && (acquisitionCompleted(node, state.snapshot) ||
                state.snapshot.lanes.keys.filterNot { lane -> lane in state.provedSamples }.all(SensorOwnershipRuntime::sourceLaneQuiescedForHandoff))
        }
        return encode(state.snapshot, refresh, grant)
    }

    private fun acceptProgress(node: String, id: String, generation: Long, token: String): Boolean {
        val observed = phoneIntent(node) ?: return false
        if (!SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(id)) return false
        synchronized(this) {
            val state = phoneIntent(node)?.takeIf { it.snapshot == observed.snapshot && it.snapshot.releaseRequired &&
                it.snapshot.lanes[id] == generation && it.readyToken == token && it.releasedElapsed >= 0L &&
                id !in it.provedSamples && remaining(it, id, SystemClock.elapsedRealtime()) > 0L } ?: return false
            if (!SensorOwnershipRuntime.hasStoodDown(id)) return false
            if (id !in state.extendedLanes && prefs()?.edit()?.putString(phoneKey(node),
                    phoneFrame(state.copy(extendedLanes = state.extendedLanes + id)))?.commit() != true) return false
        }
        // One real transport-progress report permits the driver's ordinary
        // recovery within the original six-minute absolute cap. Duplicate
        // reports/frames never move that cap or reopen a retired lane.
        sendCurrent(node)
        return true
    }

    private fun monitorGlobal(node: String, intent: Intent) {
        val (snapshot, epoch) = intent
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (phoneIntent(node)?.epoch == epoch && enabled(node) == true) {
                    if (acquisitionCompleted(node, snapshot)) break
                    if (!MessageSender.outgoingAllowed()) { abortGlobal(node, epoch); break }
                    if (snapshot.lanes.keys != eligibleLanes().toSet()) {
                        if (waitForColdRoster(node, snapshot)) { delay(1_000); continue }
                        abortGlobal(node, epoch); break
                    }
                    if (recordActivationProof(node, intent)) break
                    if (phoneIntent(node)?.snapshot != snapshot) break
                    if (snapshot.releaseRequired) tryReleaseGrant(node)
                    if (acquisitionExpired(node, snapshot)) { abortGlobal(node, epoch); break }
                    delay(1_000)
                }
            } finally { worker.remove(node) }
        }
    }

    /** Reconnect/process-restart checks never enroll a missing lane alone.
     * Either the exact complete set is proven or the global request ends. */
    fun ensurePrepared(node: String) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed() || WearProtocol.directSetCapability(node) != true ||
            enabled(node) != true || !worker.add(node)) return
        val intent = phoneIntent(node)
        if (intent == null || intent.snapshot.lanes.keys != eligibleLanes().toSet() || intent.snapshot.lanes.isEmpty()) {
            if (intent != null && !waitForColdRoster(node, intent.snapshot)) abortGlobal(node, intent.epoch)
            worker.remove(node)
            return
        }
        synchronized(this) {
            phoneIntent(node)?.takeIf { it.snapshot == intent.snapshot }?.let { clearRestoreIfConfirmed(node, it) }
        }
        if (acquisitionCompleted(node, intent.snapshot)) {
            worker.remove(node)
            return
        }
        monitorGlobal(node, intent)
    }
    /** Capture the watch route at local acceptance, never later when the IO task runs.
     * A retained sample, ordinary heartbeat, or delayed previous-generation report is not proof. */
    @Synchronized internal fun readingProof(serial: String, previous: Long, sample: Long): ReadingProof? {
        val shared = prefs() ?: return null
        if (sample <= previous) return null
        val node = watchNode() ?: return null
        val route = watchSnapshot()?.takeIf(::watchActivated) ?: return null
        val lane = route.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        if (route.releaseRequired && !watchLaneAuthorized(route, lane)) return null
        val boot = refreshWatchProofClock(node, route) ?: return null
        if (!DirectAcquisitionBudget.validElapsed(shared.getLong("watch.startElapsed", -1L),
                SystemClock.elapsedRealtime(), DirectAcquisitionBudget.WATCH_PROOF_MS)) return null
        if (route.releaseRequired) {
            val samples = localProofSamples()
            // Durable local acceptance is not yet a source commit. The echo
            // below must name a sample accepted by this exact watch route.
            if (!shared.edit().putString("watch.localProofSamples", samples.put(lane, sample).toString()).commit()) return null
        }
        return ReadingProof(node, route.generation, lane, sample, boot)
    }
    internal fun proofFrame(p: ReadingProof): ByteArray = wire(0, JSONObject().put("kind", "proof")
        .put("generation", p.generation).put("sensor", p.sensor).put("sample", p.sample))
    internal suspend fun deliverProof(p: ReadingProof,
        localFresh: () -> Boolean = { SensorOwnershipRuntime.canRetryLocalReadingProof(p.sensor, p.sample) },
        send: (ByteArray) -> Boolean, wait: suspend () -> Unit) {
        val payload = proofFrame(p)
        while (watchNode() == p.node && watchSnapshot()?.let { route ->
                route.generation == p.generation && watchActivated(route) && p.sensor in route.lanes &&
                    (!route.releaseRequired || watchLaneAuthorized(route, p.sensor))
            } == true && p.watchBoot == bootMarker() && prefs()?.getString("watch.boot", "") == p.watchBoot &&
            DirectAcquisitionBudget.validElapsed(prefs()?.getLong("watch.startElapsed", -1L) ?: -1L,
                SystemClock.elapsedRealtime(), DirectAcquisitionBudget.WATCH_PROOF_MS) && localFresh()) {
            val sent = send(payload)
            val route = watchSnapshot()
            val initial = route?.releaseRequired == true && p.sensor !in prefs()?.getStringSet("watch.localProved", emptySet()).orEmpty()
            if (sent && !initial) return
            wait()
        }
    }
    fun sendProof(p: ReadingProof) {
        MessageSender.scope.launch(Dispatchers.IO) {
            deliverProof(p, send = { MessageSender.getMessageSender()?.sendDirectSetReply(p.node, it) == true },
                wait = { delay(5_000) })
        }
    }

    internal fun eligibleLanes(): List<String> {
        val primary = canonical(SensorIdentity.resolveMainSensor())
        return SensorBluetooth.mygatts().asSequence().filter { cb ->
            cb.usesBluetoothDiscovery() && (!cb.pauseRequested() || SensorOwnershipRuntime.hasStoodDown(cb.SerialNumber)) &&
                !CloneSensorRegistry.isCloneSensor(cb.SerialNumber)
        }.mapNotNull { canonical(it.SerialNumber) }.distinct().sortedBy { it != primary }.toList()
    }
    /** Never present a partially acquired global request as connected. */
    const val STATUS_LEGACY = 0
    const val STATUS_OFF = 1
    const val STATUS_WATCH = 2
    const val STATUS_PENDING = 3
    fun status(node: String): Int {
        val route = phoneIntent(node)?.snapshot ?: return STATUS_LEGACY
        if (!route.enabled) return STATUS_OFF
        return if (route.lanes.keys == eligibleLanes().toSet() && acquisitionCompleted(node, route) &&
            globalAcquired(route, effectiveAssigned(node).orEmpty()) {
                SensorOwnershipRuntime.confirmedDirectGeneration(node, it, route.generation) &&
                    SensorOwnershipRuntime.hasFreshPeerReadingProof(it, node = node) &&
                    SensorOwnershipRuntime.hasStoodDown(it)
            }) STATUS_WATCH else STATUS_PENDING
    }

    fun tickPhone() {
        if (!Applic.isWearable) phoneNodes().forEach { node ->
            if (enabled(node) != true) return@forEach
            ensurePrepared(node)
            // While the phone is temporarily reading, retry a lost reconnect
            // probe on the existing ownership tick only when the selected node is reachable.
            val state = phoneIntent(node) ?: return@forEach
            if (state.restoreUntil >= 0L && restoreRemaining(state) == 0L && acquisitionCompleted(node, state.snapshot) &&
                state.snapshot.lanes.keys.any { !SensorOwnershipRuntime.hasCurrentDirectReport(node, it, state.snapshot.generation) } &&
                MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) sendCurrent(node)
        }
    }
    /** Returning any lane of a global Direct request must stop the whole
     * request. A stale token still cannot revoke a later activation. */
    fun returnGlobalForSensor(node: String, serial: String, token: Long? = null): Boolean {
        val state = phoneIntent(node) ?: return false
        if (!state.snapshot.enabled) return false
        val id = state.snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) }
        if (token != null && (id == null || id != serial || state.snapshot.lanes[id] != token)) return false
        if (id == null && (token != null || (canonical(serial) ?: return false) !in eligibleLanes())) return false
        return abortGlobal(node, state.epoch)
    }
    fun stopPayload(node: String): ByteArray? {
        if (WearProtocol.directSetCapability(node) == false) { dropForLegacy(node); return null }
        val previous = phoneIntent(node) ?: return null
        val state = begin(node, false) ?: return null
        previous.snapshot.lanes.keys.forEach { SensorOwnershipRuntime.requestPhoneOwnership(it, true) }
        SensorOwnershipRuntime.onDirectRouteChangedSet()
        return encode(state.snapshot)
    }
    /** Explicit downgrade: the old wire can express just one lane. Do not retain
     * additional assignments that the downgraded peer cannot acknowledge. */
    fun dropForLegacy(node: String) = synchronized(WearRoutingRequest) { synchronized(this) {
        if (WearProtocol.directSetCapability(node) != false) return
        val previous = phoneIntent(node) ?: return
        WearDirectSetup.cancel(node)
        val offFloor = if (previous.snapshot.enabled) next(node, previous.snapshot) else modernOffFloor(node)
        if (prefs()?.edit()?.remove(phoneKey(node))?.remove("ack.$node")?.remove("ack.snapshot.$node")?.remove("acquired.$node")
                ?.putLong(offKey(node), offFloor)
                ?.apply { grantHoldFrame(node, previous, 0L)?.let { putString("grant.hold.$node", it) } }?.commit() != true) return
        // The older wire cannot express the global route. Return all lanes;
        // a new deliberate legacy request uses the existing legacy path.
        WearRoutingRequest.record(node, false, WearRoutingRequest.enterRequested(node), null)
        previous.snapshot.lanes.keys.forEach { SensorOwnershipRuntime.requestPhoneOwnership(it, true) }
    } }

    fun onPeerAvailable(node: String) {
        if (Applic.isWearable) {
            if (watchNode() == node) {
                watchSnapshot()?.takeIf { it.enabled }?.let { route ->
                    if (watchActivated(route)) refreshWatchProofClock(node, route)
                    else sendWatchAck(node, route)
                }
                retryExpiredWatchAcquisition()
                retryReturns(node)
            }
        } else if (WearProtocol.directSetCapability(node) == true) {
            resumePhoneRoute(node) { command ->
                WearRoutingRequest.sendCurrent(node)
                MessageSender.scope.launch(Dispatchers.IO) {
                    MessageSender.getMessageSender()?.let { sender ->
                        apply(sender, node, true, WearRoutingRequest.enterRequested(node),
                            mayApply = { WearProtocol.directSetCapability(node) == true && MessageSender.outgoingAllowed() },
                            netInfo = { null }, migrating = command)
                    }
                }
            }
        }
    }
    internal fun resumePhoneRoute(node: String, prepareLegacy: (WearRouteProtocol.Command) -> Unit) {
        if (phoneIntent(node) != null) { sendCurrent(node); ensurePrepared(node) }
        else WearRoutingRequest.currentCommand(node)?.takeIf { it.direct }?.let(prepareLegacy)
    }
    fun sendCurrent(node: String, replyingToSetReturn: Boolean = false) {
        val snapshot = phoneIntent(node)?.snapshot ?: return
        if (snapshot.releaseRequired) when (WearProtocol.cooperativeReleaseCapability(node)) {
            false -> { phoneIntent(node)?.let { abortGlobal(node, it.epoch) }; return }
            null -> { MessageSender.requestProtocol(node); return }
            true -> Unit
        }
        // The global ON intent may be pending locally during scoped setup;
        // never send an empty ON before the complete batch commits.
        if (snapshot.enabled && snapshot.lanes.isEmpty()) return
        // An incoming framed Return proves even a pre-upgrade peer can decode OFF.
        if (WearProtocol.directSetCapability(node) != true && !(replyingToSetReturn && !snapshot.enabled)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            val current = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return@launch
            val frame = if (snapshot.releaseRequired && !acquisitionCompleted(node, snapshot) && current.releasedElapsed >= 0L)
                outgoingFrame(node, current) else restoreFrame(node, snapshot) ?: outgoingFrame(node, current)
            MessageSender.getMessageSender()?.sendDirectSetRoute(node, frame)
        }
        scheduleRetry(node)
    }
    fun scheduleRetry(node: String) {
        if (WearProtocol.directSetCapability(node) != true || !retries.add(node)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (MessageSender.outgoingAllowed()) {
                    val pending = phoneIntent(node) ?: break
                    delay(if (pending.snapshot.releaseRequired || grantHoldUntil(node) > 0L) 5_000L else RETRY_MS)
                    val state = phoneIntent(node) ?: break
                    val snapshot = state.snapshot
                    if (!needsRouteRetry(node, state) || MessageSender.getMessageSender()?.nodes?.any { it.id == node } != true ||
                        WearProtocol.directSetCapability(node) != true) break
                    if (snapshot.releaseRequired) when (WearProtocol.cooperativeReleaseCapability(node)) {
                        false -> { abortGlobal(node, state.epoch); break }
                        null -> { MessageSender.requestProtocol(node); continue }
                        true -> Unit
                    }
                    MessageSender.getMessageSender()?.sendDirectSetRoute(node, outgoingFrame(node, state))
                }
            } finally {
                retries.remove(node)
                val state = phoneIntent(node)
                if (state != null && needsRouteRetry(node, state) && MessageSender.outgoingAllowed() && WearProtocol.directSetCapability(node) == true &&
                    MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) scheduleRetry(node)
            }
        }
    }
    private fun needsRouteRetry(node: String, state: Intent): Boolean {
        val snapshot = state.snapshot
        if (snapshot.enabled && snapshot.lanes.isEmpty()) return false
        if (!snapshot.releaseRequired) return grantHoldUntil(node) > 0L || prefs()?.getLong("ack.$node", 0L) != snapshot.generation
        if (state.ackElapsed < 0L) return !acquisitionExpired(state)
        // Retry READY/grant during the actual acceptance window. A lost grant
        // ACK after that is ambiguous, not permission to re-open the source
        // while the target's unproved acquisition authority remains valid.
        return !state.grantAccepted && !acquisitionCompleted(node, snapshot) &&
            DirectAcquisitionBudget.validElapsed(state.ackElapsed, SystemClock.elapsedRealtime(), DirectAcquisitionBudget.RELEASE_MS)
    }

    fun onPhoneReply(node: String, data: ByteArray?): Boolean {
        val root = parse(data) ?: return false
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return true
        when (root.optString("kind")) {
            "ack" -> {
                val report = root.optJSONObject("route")?.let(::decodeFrame)
                if (report != null && acknowledge(node, report, root.optString("ready").takeIf { it.isNotBlank() }, root.optBoolean("granted"))) {
                    acceptRestored(node, report, root)
                    SensorOwnershipRuntime.onDirectRouteChangedSet(acceptedOnPhone = report.lanes.keys)
                }
            }
            "proof" -> {
                val lane = root.optString("sensor"); val generation = root.optLong("generation"); val sample = root.optLong("sample")
                acceptActivationProof(node, lane, generation, sample)
                // A transport-successful proof can be dropped at either app.
                // Echo the exact durable commit, also for a duplicate retry.
                val state = phoneIntent(node)
                if (state?.snapshot?.releaseRequired == true && state.snapshot.lanes[lane] == generation &&
                    sample > (state.firstProofBaselines[lane] ?: 0L) && (state.provedSamples[lane] ?: 0L) >= sample &&
                    WearProtocol.supportsCooperativeRelease(node)) MessageSender.scope.launch(Dispatchers.IO) {
                    val current = phoneIntent(node)?.takeIf { it.snapshot == state.snapshot } ?: return@launch
                    MessageSender.getMessageSender()?.sendDirectSetRoute(node, outgoingFrame(node, current))
                }
            }
            "revoked" -> if (acceptRevocation(node, root.optLong("off"), root.optLong("generation"),
                    root.optString("ready"), root.optString("sensor"))) SensorOwnershipRuntime.onDirectRouteChangedSet()
            "progress" -> acceptProgress(node, root.optString("sensor"), root.optLong("generation"), root.optString("ready"))
            "return" -> {
                val id = root.optString("sensor")
                val token = root.optLong("token", 0)
                acceptReturn(node, id, token)
                sendCurrent(node, replyingToSetReturn = valid(id) && token in 1 until Long.MAX_VALUE)
            }
        }
        return true
    }

    /** A reset phone has no route to revoke, but an orphaned watch needs a strictly newer
     * OFF tombstone. Never replace a live legacy route or a newer/pending global activation. */
    internal fun acceptReturn(node: String, id: String, token: Long): Boolean = synchronized(WearRoutingRequest) {
        if (!valid(id) || token !in 1 until Long.MAX_VALUE) return false
        val current = phoneIntent(node)?.snapshot
        if (current?.enabled == true) return returnGlobalForSensor(node, id, token)
        if ((current == null && WearRoutingRequest.directRequested(node)) ||
            (current != null && current.generation > token)) return false
        savePhone(node, Intent(Snapshot(WearRouteProtocol.nextGeneration(
            maxOf(token, modernOffFloor(node), WearRoutingRequest.legacyGeneration(node)), System.currentTimeMillis()), false, emptyMap())))
    }

    fun watchNode(): String? = prefs()?.getString("watch.node", null)
    internal fun watchSnapshot(): Snapshot? = runCatching {
        decodeFrame(JSONObject(prefs()?.getString("watch.snapshot", null) ?: return null))
    }.getOrNull()
    /** Persist the received route before sending its exact ACK, but do not
     * expose PREFER/radio acquisition to the periodic runtime before the
     * acknowledgement send succeeded. A retry or reconnect can activate it. */
    internal fun watchActivated(snapshot: Snapshot): Boolean = snapshot.enabled && watchSnapshot() == snapshot &&
        prefs()?.getLong("watch.active", 0L) == snapshot.generation
    /** The persisted, delivered ACK remains authorization across reboot, even
     * when the phone is unavailable. Rebase only the watch-local emission
     * window, never the phone's acquisition deadline or the route revision. */
    @Synchronized private fun refreshWatchProofClock(node: String, snapshot: Snapshot): String? {
        val shared = prefs() ?: return null
        if (watchNode() != node || !watchActivated(snapshot)) return null
        val boot = bootMarker()
        if (shared.getString("watch.boot", "") != boot &&
            !shared.edit().putString("watch.boot", boot).putLong("watch.startElapsed", SystemClock.elapsedRealtime()).commit()) return null
        return boot
    }

    @Synchronized internal fun activateWatch(node: String, snapshot: Snapshot): Boolean {
        // Legacy peers retain their original ACK transport contract. A new
        // cooperative generation can only activate via its explicit grant.
        if (snapshot.releaseRequired || !snapshot.enabled || watchNode() != node || watchSnapshot() != snapshot) return false
        if (watchActivated(snapshot)) {
            refreshWatchProofClock(node, snapshot)
            return false // same ACK does not activate again or reopen the window within this boot
        }
        return prefs()?.edit()?.putLong("watch.active", snapshot.generation)
            ?.putLong("watch.startElapsed", SystemClock.elapsedRealtime())?.putString("watch.boot", bootMarker())?.commit() == true
    }
    private fun localProofSamples(): JSONObject = runCatching {
        JSONObject(prefs()?.getString("watch.localProofSamples", "{}") ?: "{}")
    }.getOrDefault(JSONObject())

    private fun watchStoredGrant(snapshot: Snapshot): ReleaseGrant? = runCatching {
        parseGrant(snapshot, JSONObject(prefs()?.getString("watch.grant", null) ?: return null))
    }.getOrNull()

    private fun readyWindowValid(): Boolean {
        val shared = prefs() ?: return false
        return shared.getString("watch.readyBoot", "") == bootMarker() &&
            DirectAcquisitionBudget.validElapsed(shared.getLong("watch.readyElapsed", -1L), SystemClock.elapsedRealtime(), DirectAcquisitionBudget.RELEASE_MS)
    }

    /** The target's own READY clock began before the source received ACK. Add
     * the source's bounded *relative* confirmed-release delay, not its clock.
     * This guarantees unproved target authority expires no later than the
     * matching source's deadline, even when OFF is lost. */
    private fun watchLaneDeadline(snapshot: Snapshot, lane: String, grant: ReleaseGrant): Long {
        val shared = prefs() ?: return 0L
        if (!watchActivated(snapshot) || shared.getString("watch.readyBoot", "") != bootMarker()) return 0L
        val ready = shared.getLong("watch.readyElapsed", -1L)
        if (ready < 0L) return 0L
        val budget = if (lane in grant.extended) DirectAcquisitionBudget.MAX_MS
            else minOf(DirectAcquisitionBudget.MAX_MS, grant.delayMs + (grant.budgets[lane] ?: return 0L))
        return ready + budget
    }

    private fun watchLaneAuthorized(snapshot: Snapshot, lane: String): Boolean {
        if (!watchActivated(snapshot)) return false
        if (!snapshot.releaseRequired) return true
        if (prefs()?.getStringSet("watch.localProved", emptySet()).orEmpty().contains(lane)) return true
        val grant = watchStoredGrant(snapshot) ?: return false
        return SystemClock.elapsedRealtime() < watchLaneDeadline(snapshot, lane, grant)
    }

    internal fun watchPrefers(serial: String): Boolean? = watchSnapshot()?.let { snapshot ->
        snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) }?.let { watchLaneAuthorized(snapshot, it) } ?: false
    }
    /** A previously proven local owner keeps collecting during PREPARE; a new
     * physical acquisition must wait for the grant. Auto may still act on
     * actual peer loss using its ordinary advancing-lease policy. */
    internal fun watchPendingLocalOwner(serial: String): Boolean {
        val route = watchSnapshot()?.takeIf { it.releaseRequired && it.enabled && !watchActivated(it) && readyWindowValid() } ?: return false
        return route.lanes.keys.any { id -> SensorIdentity.matches(id, serial) &&
            id in prefs()?.getStringSet("watch.existingOwners", emptySet()).orEmpty() }
    }
    internal fun watchPrepareExpired(serial: String): Boolean = watchSnapshot()?.let { route ->
        route.releaseRequired && route.enabled && !watchActivated(route) && !readyWindowValid() &&
            route.lanes.keys.any { SensorIdentity.matches(it, serial) }
    } == true

    internal fun watchBlocksAcquisition(serial: String): Boolean {
        val route = watchSnapshot()?.takeIf { it.releaseRequired && it.enabled } ?: return false
        val lane = route.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return false
        return !watchLaneAuthorized(route, lane) && !watchPendingLocalOwner(serial)
    }
    internal fun watchAcquisitionDeadline(serial: String): Long? {
        val route = watchSnapshot()?.takeIf { it.releaseRequired && it.enabled } ?: return null
        val lane = route.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        if (!watchActivated(route)) return (prefs()?.getLong("watch.readyElapsed", -1L) ?: -1L)
            .takeIf { readyWindowValid() }?.plus(DirectAcquisitionBudget.RELEASE_MS)
        if (lane in prefs()?.getStringSet("watch.localProved", emptySet()).orEmpty()) return null
        return watchStoredGrant(route)?.let { watchLaneDeadline(route, lane, it) }
    }

    /** Observed real local GATT contact, never a glucose receipt. It permits
     * one bounded recovery window, not a steady-state ownership proof. */
    fun reportWatchAcquisitionProgress(serial: String) {
        val node = watchNode() ?: return
        val route = watchSnapshot()?.takeIf { it.releaseRequired && watchActivated(it) } ?: return
        val lane = route.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return
        val grant = watchStoredGrant(route) ?: return
        if (!watchLaneAuthorized(route, lane) || lane in grant.extended || lane in prefs()?.getStringSet("watch.localProved", emptySet()).orEmpty()) return
        val key = route.generation to lane
        val now = SystemClock.elapsedRealtime()
        if (progressSent[key]?.let { now - it in 0 until 5_000L } == true) return
        progressSent[key] = now
        val payload = wire(0, JSONObject().put("kind", "progress").put("generation", route.generation)
            .put("sensor", lane).put("ready", grant.token))
        MessageSender.scope.launch(Dispatchers.IO) {
            if (watchNode() == node && watchSnapshot() == route && watchLaneAuthorized(route, lane))
                MessageSender.getMessageSender()?.sendDirectSetReply(node, payload)
        }
    }

    /** Only an exact current PREPARE's nonce may consume its one release grant.
     * A stale/off/replaced or boot-expired pending frame may never re-enable a
     * lane. An extension acknowledges actual GATT progress at most once. */
    @Synchronized private fun acceptWatchGrant(node: String, snapshot: Snapshot, grant: ReleaseGrant): Boolean? {
        val shared = prefs() ?: return null
        if (watchNode() != node || watchSnapshot() != snapshot || shared.getString("watch.readyToken", "") != grant.token) return null
        val old = watchStoredGrant(snapshot)
        if (old != null) {
            if (!watchActivated(snapshot) || old.token != grant.token || old.delayMs != grant.delayMs || old.budgets != grant.budgets) return null
            val extended = old.extended + grant.extended.filter { lane -> watchLaneAuthorized(snapshot, lane) }
            val local = localProofSamples()
            val accepted = grant.committed.filter { (lane, sample) ->
                watchLaneAuthorized(snapshot, lane) && sample in 1..local.optLong(lane, 0L)
            }
            val committed = old.committed + accepted.mapValues { (lane, sample) -> maxOf(old.committed[lane] ?: 0L, sample) }
            if ((extended != old.extended || committed != old.committed) && !shared.edit()
                    .putString("watch.grant", grantJson(old.copy(extended = extended, committed = committed)).toString())
                    .putStringSet("watch.localProved", committed.keys).commit()) return null
            return false
        }
        if (!readyWindowValid() || watchActivated(snapshot)) return null
        // A grant's first delivery cannot carry a recovery extension: the
        // target had not yet begun acquisition for this generation.
        if (grant.extended.isNotEmpty() || grant.committed.isNotEmpty()) return null
        return if (shared.edit().putString("watch.grant", grantJson(grant).toString())
                .putLong("watch.active", snapshot.generation).putLong("watch.startElapsed", SystemClock.elapsedRealtime())
                .putString("watch.boot", bootMarker()).commit()) true else null
    }
    /** OFF is still the existing route tombstone. Preserve the old acquisition
     * identity before replacing it so the source can distinguish app release
     * from mere OFF delivery, even on duplicate OFF or process restart. */
    private fun watchRevocationFrame(node: String, previous: Snapshot?, off: Snapshot): String? {
        if (previous?.releaseRequired != true || off.enabled) return null
        val shared = prefs() ?: return null
        val token = shared.getString("watch.readyToken", null) ?: return null
        val grant = watchStoredGrant(previous)
        val ready = shared.getLong("watch.readyElapsed", -1L)
        val boot = bootMarker()
        val oldBoot = shared.getString("watch.readyBoot", "").orEmpty()
        val now = SystemClock.elapsedRealtime()
        val deadlines = previous.lanes.keys.associateWith { lane ->
            boundedFenceDeadline(oldBoot, boot, grant?.let { watchLaneDeadline(previous, lane, it) }
                ?: (ready + DirectAcquisitionBudget.MAX_MS), now)
        }
        return JSONObject().put("node", node).put("off", off.generation).put("generation", previous.generation)
            .put("ready", token).put("boot", boot).put("deadlines", JSONObject(deadlines)).toString()
    }

    private fun watchRevocation(): JSONObject? = runCatching {
        val root = JSONObject(prefs()?.getString("watch.revocation", null) ?: return null)
        root.takeIf { watchNode() == it.optString("node") && watchSnapshot()?.let { off ->
            !off.enabled && off.generation == it.optLong("off")
        } == true }
    }.getOrNull()

    internal fun watchRevocationDeadline(serial: String): Long? {
        val root = watchRevocation() ?: return null
        val lanes = root.optJSONObject("deadlines") ?: return null
        val lane = lanes.keys().asSequence().firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        val now = SystemClock.elapsedRealtime()
        return boundedFenceDeadline(root.optString("boot"), bootMarker(), lanes.optLong(lane, 0L), now).takeIf { it > now }
    }

    internal fun revokedWire(off: Long, generation: Long, token: String, lane: String) = wire(0,
        JSONObject().put("kind", "revoked").put("off", off).put("generation", generation).put("ready", token).put("sensor", lane))

    /** Source-side callback completion is reused when the watch relinquishes.
     * This never waits on the callback monitor or runs transport under route
     * synchronization. Source retries the exact OFF if the reply is lost. */
    internal fun tryWatchRevocations() {
        val revoked = synchronized(this) {
            val root = watchRevocation() ?: return
            if (normalizeFence(root)) {
                if (root.optJSONObject("deadlines")?.length() == 0) { prefs()?.edit()?.remove("watch.revocation")?.commit(); return }
                if (prefs()?.edit()?.putString("watch.revocation", root.toString())?.commit() != true) return
            }
            root
        }
        val node = revoked.optString("node")
        val off = revoked.optLong("off")
        val generation = revoked.optLong("generation")
        val token = revoked.optString("ready")
        val lanes = revoked.optJSONObject("deadlines") ?: return
        val now = SystemClock.elapsedRealtime()
        val active = lanes.keys().asSequence().filter { watchRevocationDeadline(it) != null }.toList()
        if (active.isEmpty()) {
            synchronized(this) {
                if (watchRevocation()?.optLong("off") == off) prefs()?.edit()?.remove("watch.revocation")?.commit()
            }
            return
        }
        active.forEach { lane ->
            if (!SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(lane)) return@forEach
            val key = off to lane
            if (revocationSent.putIfAbsent(key, now) != null) return@forEach
            MessageSender.scope.launch(Dispatchers.IO) {
                if (watchRevocation()?.optLong("off") != off || !SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(lane) ||
                    MessageSender.getMessageSender()?.sendDirectSetReply(node, revokedWire(off, generation, token, lane)) != true)
                    revocationSent.remove(key, now)
            }
        }
    }

    /** Completing the ordinary handback from a fresh selected phone proof can
     * end the local fence before the original acquisition deadline. */
    @Synchronized internal fun finishWatchRevocation(serial: String) {
        val root = watchRevocation() ?: return
        val lanes = root.optJSONObject("deadlines") ?: return
        val lane = lanes.keys().asSequence().firstOrNull { SensorIdentity.matches(it, serial) } ?: return
        lanes.remove(lane)
        prefs()?.edit()?.apply {
            if (lanes.length() == 0) remove("watch.revocation") else putString("watch.revocation", root.toString())
        }?.commit()
    }

    internal fun newer(current: Snapshot?, incoming: Snapshot, seen: Long): Boolean =
        incoming.generation > seen || (incoming.generation == seen && current == incoming)
    fun watchApply(node: String, data: ByteArray?): Boolean {
        val incoming = decode(data) ?: return false
        if (!Applic.isWearable || node.isBlank()) return false
        val root = parse(data) ?: return false
        val grant = if (root.has("releaseGrant")) parseGrant(incoming, root.optJSONObject("releaseGrant") ?: return false) ?: return false else null
        val existingOwners = if (incoming.releaseRequired && grant == null && (watchSnapshot() != incoming || watchNode() != node))
            incoming.lanes.keys.filter(SensorOwnershipRuntime::hasFreshLocalReadingProof).toSet() else emptySet()
        val previous: Snapshot?
        synchronized(this) {
            val shared = prefs() ?: return false
            previous = watchSnapshot()?.takeIf { watchNode() == node }
            val seen = shared.getLong(seenKey(node), 0)
            if (!newer(previous, incoming, seen)) return false
            if (previous != incoming) {
                if (grant != null) return false // no matching PREPARE/READY on this target
                val pending = shared.getStringSet(pendingKey(node), emptySet()).orEmpty().filter { value ->
                    val id = value.substringBeforeLast('|'); val token = value.substringAfterLast('|').toLongOrNull()
                    incoming.lanes[id] == token
                }.toSet()
                val revocation = watchRevocationFrame(node, previous, incoming)
                if (!shared.edit().putString("watch.node", node).putString("watch.snapshot", frame(incoming).toString())
                        .putLong(seenKey(node), incoming.generation).putStringSet(pendingKey(node), pending)
                        .remove("watch.active").remove("watch.grant").remove("watch.localProved").remove("watch.localProofSamples").remove("watch.existingOwners")
                        .remove("watch.readyToken").remove("watch.readyElapsed").remove("watch.readyBoot").apply {
                            if (revocation != null) putString("watch.revocation", revocation) else remove("watch.revocation")
                            if (incoming.releaseRequired) putString("watch.readyToken", UUID.randomUUID().toString())
                                .putLong("watch.readyElapsed", SystemClock.elapsedRealtime()).putString("watch.readyBoot", bootMarker())
                                .putStringSet("watch.existingOwners", existingOwners)
                        }.commit()) return false
            }
        }
        val changed = previous != incoming
        val removed = if (changed) (previous?.lanes?.keys ?: setOfNotNull(WearSensorClaim.legacyTargetIfDirect())) - incoming.lanes.keys else emptySet()
        if (changed) {
            progressSent.clear()
            revocationSent.clear()
            WearSensorClaim.stopLegacyMonitorForSet()
        }
        if (changed && !incoming.enabled) {
            // OFF does not wait for acknowledgement; cancel every Direct lane now.
            SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
            AutoSensorSwitch.keepWatchRadioArmed("direct route set off")
            UiRefreshBus.requestStatusRefresh()
        }
        if (grant != null) {
            val newlyActivated = acceptWatchGrant(node, incoming, grant) ?: return false
            SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
            if (newlyActivated) AutoSensorSwitch.keepWatchRadioArmed("direct release grant")
            UiRefreshBus.requestStatusRefresh()
        } else if (changed && incoming.releaseRequired || !incoming.enabled && watchRevocation() != null) {
            // A duplicate OFF is the source retrying a lost application reply.
            if (!incoming.enabled) revocationSent.keys.removeAll { it.first == incoming.generation }
            SensorOwnershipRuntime.onDirectRouteChangedSet()
        }
        val refresh = root.optString("refresh").takeIf { it.length in 1..64 }
        sendWatchAck(node, incoming, removed, refresh)
        retryExpiredWatchAcquisition()
        retryReturns(node)
        return true
    }
    internal fun watchAckFrame(node: String, incoming: Snapshot, refresh: String?): ByteArray? {
        if (watchNode() != node || watchSnapshot() != incoming) return null
        val samples = if (refresh != null && watchActivated(incoming)) incoming.lanes.keys.mapNotNull { id ->
            SensorOwnershipRuntime.freshLocalReadingSample(id, strict = WearProtocol.supportsOwnershipLease(node))?.let { id to it }
        }.toMap() else emptyMap()
        if (incoming.releaseRequired) {
            if (!watchActivated(incoming) && !readyWindowValid()) return null
            val token = prefs()?.getString("watch.readyToken", null) ?: return null
            return ack(incoming, refresh, samples, token, watchActivated(incoming))
        }
        return ack(incoming, refresh, samples)
    }

    private fun sendWatchAck(node: String, incoming: Snapshot, removed: Set<String> = emptySet(), refresh: String? = null) {
        MessageSender.scope.launch(Dispatchers.IO) {
            val reply = watchAckFrame(node, incoming, refresh) ?: return@launch
            if (MessageSender.getMessageSender()?.sendDirectSetReply(node, reply) != true || !incoming.enabled || incoming.releaseRequired) return@launch
            MessageReceiver.runNativeOp("activate global Direct set") {
                // The native slot is serialized with route messages. A later
                // OFF/replacement supersedes this exact pending activation.
                if (activateWatch(node, incoming)) {
                    SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
                    AutoSensorSwitch.keepWatchRadioArmed("direct route set")
                    UiRefreshBus.requestStatusRefresh()
                }
            }
        }
    }
    /** A transport success on the initial proof is not the final source commit.
     * If that echo misses the hard grant deadline, the watch must NOT reopen
     * it. Persist the existing generation-bound global Return instead. This
     * also terminates a source that already believes its acquisition complete.
     * Revisiting the same route on reconnect cannot strand an enabled request.
     */
    internal fun retryExpiredWatchAcquisition() {
        val node = synchronized(this) {
            val currentNode = watchNode() ?: return
            val route = watchSnapshot()?.takeIf { it.releaseRequired && watchActivated(it) } ?: return
            if (watchStoredGrant(route) == null) return
            val expired = route.lanes.keys.firstOrNull { !watchLaneAuthorized(route, it) } ?: return
            if (!queueWatchReturn(currentNode, route, expired)) return
            currentNode
        }
        retryReturns(node)
    }

    private fun queueWatchReturn(node: String, snapshot: Snapshot, id: String): Boolean {
        val token = snapshot.lanes[id] ?: return false
        val shared = prefs() ?: return false
        val pending = shared.getStringSet(pendingKey(node), emptySet()).orEmpty()
        val entry = "$id|$token"
        return entry in pending || shared.edit().putStringSet(pendingKey(node), pending + entry).commit()
    }

    fun returnWatch(serial: String): Boolean {
        val node = synchronized(this) {
            val target = watchNode() ?: return false
            val snapshot = watchSnapshot() ?: return false
            val id = snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return false
            if (!queueWatchReturn(target, snapshot, id)) return false
            target
        }
        retryReturns(node)
        return true
    }
    private fun retryReturns(node: String) {
        if (!returnRetries.add(node)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (watchNode() == node && MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) {
                    val pending = prefs()?.getStringSet(pendingKey(node), emptySet()).orEmpty()
                    if (pending.isEmpty()) break
                    pending.forEach { value ->
                        val token = value.substringAfterLast('|').toLongOrNull() ?: return@forEach
                        val id = value.substringBeforeLast('|')
                        MessageSender.getMessageSender()?.sendDirectSetReply(node, returnWire(Return(id, token)))
                    }
                    delay(RETRY_MS)
                }
            } finally { returnRetries.remove(node) }
        }
    }
    fun clearWatchForLegacy(node: String) {
        if (watchNode() != node || WearProtocol.directSetCapability(node) != false) return
        val removed = watchSnapshot()?.lanes?.keys.orEmpty()
        prefs()?.edit()?.remove("watch.snapshot")?.remove("watch.node")?.remove("watch.active")?.remove(pendingKey(node))?.commit()
        SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
    }
}
