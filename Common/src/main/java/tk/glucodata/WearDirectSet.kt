package tk.glucodata

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Direct is one global request. Every eligible lane must complete scoped setup
 * before the single atomic route snapshot can authorize the entire handover. */
internal object WearDirectSet {
    // Revision 1 (unreleased draft) cannot prove that a reading belongs to this activation.
    const val CAPABILITY = "direct-route-set-2"
    private const val PREFS = "wear_direct_set"
    private const val MAGIC = "directSet1"
    private const val MAX_LANES = 16
    private const val RETRY_MS = 60_000L
    private const val ACQUIRE_WINDOW_MS = 210_000L
    internal data class Snapshot(val generation: Long, val enabled: Boolean, val lanes: Map<String, Long>)
    internal data class Intent(val snapshot: Snapshot, val epoch: Long = snapshot.generation, val firstProofBaselines: Map<String, Long> = emptyMap(),
        val startedElapsed: Long = -1L)
    internal data class Return(val sensor: String, val token: Long)
    internal data class ReadingProof(val node: String, val generation: Long, val sensor: String, val sample: Long)
    private val worker = ConcurrentHashMap.newKeySet<String>()
    private val retries = ConcurrentHashMap.newKeySet<String>()
    private val returnRetries = ConcurrentHashMap.newKeySet<String>()
    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun phoneKey(node: String) = "phone.$node"
    private fun seenKey(node: String) = "seen.$node"
    private fun pendingKey(node: String) = "returns.$node"
    private fun canonical(id: String?) = SensorIdentity.canonicalSensorId(id)?.takeIf(SensorIdentity::isUsableSensorId)
    private fun valid(id: String) = SensorIdentity.isUsableSensorId(id) && id.toByteArray().size <= 242

    private fun frame(s: Snapshot) = JSONObject().put("kind", "route").put("generation", s.generation)
        .put("enabled", s.enabled).put("lanes", JSONObject(s.lanes))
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
        Snapshot(generation, enabled, lanes)
    }.getOrNull()
    private fun wire(first: Int, json: JSONObject): ByteArray = byteArrayOf(first.toByte()) +
        json.put("protocol", MAGIC).toString().toByteArray(Charsets.UTF_8)
    private fun parse(data: ByteArray?): JSONObject? = runCatching {
        if (data == null || data.size !in 3..8192 || data[1] != '{'.code.toByte()) return null
        JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).takeIf { it.optString("protocol") == MAGIC }
    }.getOrNull()
    fun isFrame(data: ByteArray?) = parse(data) != null
    internal fun encode(s: Snapshot) = wire(if (s.enabled) 1 else 0, frame(s))
    internal fun decode(data: ByteArray?): Snapshot? = parse(data)?.let(::decodeFrame)?.takeIf {
        data!![0].toInt() == (if (it.enabled) 1 else 0) &&
            // Empty ON is only a local preparation state, never a route.
            (!it.enabled || (it.lanes.isNotEmpty() && it.lanes.values.all { token -> token == it.generation }))
    }
    private fun ack(s: Snapshot) = wire(0, JSONObject().put("kind", "ack").put("route", frame(s)))
    private fun returnWire(r: Return) = wire(0, JSONObject().put("kind", "return").put("sensor", r.sensor).put("token", r.token))

    internal fun phoneIntent(node: String): Intent? = runCatching {
        val root = JSONObject(prefs()?.getString(phoneKey(node), null) ?: return null)
        val snapshot = decodeFrame(root) ?: return null
        val values = root.optJSONObject("firstProofBaselines")
        val baselines = snapshot.lanes.keys.associateWith { values?.optLong(it, 0L)?.coerceAtLeast(0L) ?: 0L }
        Intent(snapshot, root.optLong("epoch", snapshot.generation), baselines, root.optLong("startedElapsed", -1L))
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
    @Synchronized internal fun acknowledge(node: String, snapshot: Snapshot): Boolean {
        if (phoneIntent(node)?.snapshot != snapshot) return false
        return prefs()?.edit()?.putLong("ack.$node", snapshot.generation)
            ?.putString("ack.snapshot.$node", frame(snapshot).toString())?.commit() == true
    }

    private fun savePhone(node: String, state: Intent): Boolean = prefs()?.edit()?.putString(phoneKey(node),
        frame(state.snapshot).put("epoch", state.epoch).put("startedElapsed", state.startedElapsed).put("firstProofBaselines", JSONObject(state.firstProofBaselines)).toString())
        ?.remove("ack.$node")?.remove("ack.snapshot.$node")
        ?.remove("acquired.$node")?.commit() == true
    private fun next(s: Snapshot?, now: Long = System.currentTimeMillis()) = WearRouteProtocol.nextGeneration(s?.generation ?: 0L, now)
    internal fun begin(node: String, enabled: Boolean): Intent? = synchronized(WearRoutingRequest) { synchronized(this) {
        val previous = phoneIntent(node)
        if (previous?.snapshot?.enabled == enabled) return previous
        val state = Intent(Snapshot(next(previous?.snapshot), enabled, emptyMap()))
        WearDirectSetup.cancel(node)
        state.takeIf { savePhone(node, it) }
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
            val intent = (if (migrating != null) migrationIntent(node, migrating) else begin(node, true)) ?: return false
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
                val sent = sender.sendDirectSetRoute(node, encode(existing))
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
            val baselines = required.associateWith { SensorOwnershipRuntime.peerReadingProofSample(it, node) }
            val snapshot = commitPreparedAll(node, epoch, prepared, baselines, migrating) ?: return fail()
            attemptEpoch = epoch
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
            required.any { WearRoutingRequest.assignedElsewhere(node, it) }) return null
        val generation = next(state.snapshot)
        val snapshot = Snapshot(generation, true, required.associateWith { generation })
        // Preserve the pre-activation proof boundary across process death.
        // This is local comparison metadata only, never part of the wire route.
        state.copy(snapshot = snapshot, startedElapsed = SystemClock.elapsedRealtime(), firstProofBaselines = required.associateWith { baselines[it]?.coerceAtLeast(0L) ?: 0L })
            .takeIf { savePhone(node, it) }?.snapshot
    } }

    /** Abort only the still-current global activation, without parking or
     * excluding the sensor that failed. The OFF tombstone supersedes every lane. */
    internal fun abortGlobal(node: String, epoch: Long): Boolean {
        val lanes = synchronized(WearRoutingRequest) { synchronized(this) {
            val state = phoneIntent(node) ?: return false
            if (!state.snapshot.enabled || state.epoch != epoch) return false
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

    /** The phone's existing ownership decision is the first fallback
     * boundary. Never extend that deadline or retain the sibling Direct lane. */
    internal fun abortOnPhoneFallback(node: String, serial: String, generation: Long, phoneShouldRead: Boolean): Boolean {
        val state = phoneIntent(node) ?: return false
        if (!phoneShouldRead || state.snapshot.generation != generation ||
            effectiveAssigned(node)?.any { SensorIdentity.matches(it, serial) } != true) return false
        return abortGlobal(node, state.epoch)
    }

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

    internal fun recordActivationProof(node: String, intent: Intent): Boolean = recordAcquired(node, intent.snapshot) { id ->
        intent.startedElapsed >= 0L && SensorOwnershipRuntime.hasFreshPeerReadingProof(id, node, intent.startedElapsed, intent.firstProofBaselines[id] ?: 0L, intent.snapshot.generation)
    }

    /** Same bounded acquisition window as before, but success is all-or-none.
     * A stale receipt from before this attempt cannot establish ownership. */
    private fun monitorGlobal(node: String, intent: Intent) {
        val (snapshot, epoch, _, startedElapsed) = intent
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (phoneIntent(node)?.epoch == epoch && enabled(node) == true) {
                    if (snapshot.lanes.keys != eligibleLanes().toSet() || !MessageSender.outgoingAllowed()) {
                        abortGlobal(node, epoch); break
                    }
                    if (recordActivationProof(node, intent)) break
                    if (!acquiring(startedElapsed)) { abortGlobal(node, epoch); break }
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
            intent?.let { abortGlobal(node, it.epoch) }
            worker.remove(node)
            return
        }
        if (acquisitionCompleted(node, intent.snapshot)) {
            worker.remove(node)
            return
        }
        monitorGlobal(node, intent)
    }
    /** Revisions order commands. Only local elapsed time bounds a pending activation. */
    private fun acquiring(start: Long): Boolean =
        start >= 0L && SystemClock.elapsedRealtime() - start in 0 until ACQUIRE_WINDOW_MS

    /** Capture the watch route at local acceptance, never later when the IO task runs.
     * A retained sample, ordinary heartbeat, or delayed previous-generation report is not proof. */
    @Synchronized internal fun readingProof(serial: String, previous: Long, sample: Long): ReadingProof? {
        if (sample <= previous || !acquiring(prefs()?.getLong("watch.startElapsed", -1L) ?: -1L)) return null
        val node = watchNode() ?: return null
        val route = watchSnapshot()?.takeIf(::watchActivated) ?: return null
        val lane = route.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        return ReadingProof(node, route.generation, lane, sample)
    }
    internal fun proofFrame(p: ReadingProof): ByteArray = wire(0, JSONObject().put("kind", "proof")
        .put("generation", p.generation).put("sensor", p.sensor).put("sample", p.sample))
    fun sendProof(p: ReadingProof) {
        MessageSender.scope.launch(Dispatchers.IO) {
            if (watchNode() == p.node && watchSnapshot()?.generation == p.generation &&
                SensorOwnershipRuntime.hasFreshLocalReadingProof(p.sensor))
                MessageSender.getMessageSender()?.sendDirectSetReply(p.node, proofFrame(p))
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
                SensorOwnershipRuntime.hasFreshPeerReadingProof(it, node = node)
            }) STATUS_WATCH else STATUS_PENDING
    }

    fun tickPhone() {
        if (!Applic.isWearable) phoneNodes().forEach { node -> if (enabled(node) == true) ensurePrepared(node) }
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
        if (prefs()?.edit()?.remove(phoneKey(node))?.remove("ack.$node")?.remove("ack.snapshot.$node")?.remove("acquired.$node")?.commit() != true) return
        // The older wire cannot express the global route. Return all lanes;
        // a new deliberate legacy request uses the existing legacy path.
        WearRoutingRequest.record(node, false, WearRoutingRequest.enterRequested(node), null)
        previous.snapshot.lanes.keys.forEach { SensorOwnershipRuntime.requestPhoneOwnership(it, true) }
    } }

    fun onPeerAvailable(node: String) {
        if (Applic.isWearable) {
            if (watchNode() == node) {
                watchSnapshot()?.takeIf { it.enabled && !watchActivated(it) }?.let { sendWatchAck(node, it) }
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
        // The global ON intent may be pending locally during scoped setup;
        // never send an empty ON before the complete batch commits.
        if (snapshot.enabled && snapshot.lanes.isEmpty()) return
        // An incoming framed Return proves even a pre-upgrade peer can decode OFF.
        if (WearProtocol.directSetCapability(node) != true && !(replyingToSetReturn && !snapshot.enabled)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            if (phoneIntent(node)?.snapshot == snapshot) MessageSender.getMessageSender()?.sendDirectSetRoute(node, encode(snapshot))
        }
        scheduleRetry(node)
    }
    fun scheduleRetry(node: String) {
        if (WearProtocol.directSetCapability(node) != true || !retries.add(node)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (MessageSender.outgoingAllowed()) {
                    delay(RETRY_MS)
                    val snapshot = phoneIntent(node)?.snapshot ?: break
                    if ((snapshot.enabled && snapshot.lanes.isEmpty()) || prefs()?.getLong("ack.$node", 0L) == snapshot.generation ||
                        MessageSender.getMessageSender()?.nodes?.any { it.id == node } != true || WearProtocol.directSetCapability(node) != true) break
                    MessageSender.getMessageSender()?.sendDirectSetRoute(node, encode(snapshot))
                }
            } finally {
                retries.remove(node)
                val snapshot = phoneIntent(node)?.snapshot
                if (snapshot != null && (!snapshot.enabled || snapshot.lanes.isNotEmpty()) &&
                    prefs()?.getLong("ack.$node", 0L) != snapshot.generation && MessageSender.outgoingAllowed() && WearProtocol.directSetCapability(node) == true &&
                    MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) scheduleRetry(node)
            }
        }
    }
    fun onPhoneReply(node: String, data: ByteArray?): Boolean {
        val root = parse(data) ?: return false
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return true
        when (root.optString("kind")) {
            "ack" -> {
                val report = root.optJSONObject("route")?.let(::decodeFrame)
                if (report != null && acknowledge(node, report))
                    SensorOwnershipRuntime.onDirectRouteChangedSet(acceptedOnPhone = report.lanes.keys)
            }
            "proof" -> {
                val state = phoneIntent(node) ?: return true
                val id = root.optString("sensor")
                val generation = root.optLong("generation")
                val sample = root.optLong("sample")
                if (state.snapshot.lanes[id] == generation && acquiring(state.startedElapsed) &&
                    sample > (state.firstProofBaselines[id] ?: 0L))
                    SensorOwnershipRuntime.onDirectReadingProof(node, id, sample, generation)
            }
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
        savePhone(node, Intent(Snapshot(WearRouteProtocol.nextGeneration(token, System.currentTimeMillis()), false, emptyMap())))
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
    @Synchronized internal fun activateWatch(node: String, snapshot: Snapshot): Boolean {
        if (!snapshot.enabled || watchNode() != node || watchSnapshot() != snapshot || watchActivated(snapshot)) return false
        return prefs()?.edit()?.putLong("watch.active", snapshot.generation)
            ?.putLong("watch.startElapsed", SystemClock.elapsedRealtime())?.commit() == true
    }
    internal fun watchPrefers(serial: String): Boolean? = watchSnapshot()?.let { snapshot ->
        watchActivated(snapshot) && snapshot.lanes.keys.any { SensorIdentity.matches(it, serial) }
    }
    internal fun newer(current: Snapshot?, incoming: Snapshot, seen: Long): Boolean =
        incoming.generation > seen || (incoming.generation == seen && current == incoming)
    fun watchApply(node: String, data: ByteArray?): Boolean {
        val incoming = decode(data) ?: return false
        if (!Applic.isWearable || node.isBlank()) return false
        val previous: Snapshot?
        synchronized(this) {
            val shared = prefs() ?: return false
            previous = watchSnapshot()?.takeIf { watchNode() == node }
            val seen = shared.getLong(seenKey(node), 0)
            if (!newer(previous, incoming, seen)) return false
            if (previous != incoming) {
                val pending = shared.getStringSet(pendingKey(node), emptySet()).orEmpty().filter { value ->
                    val id = value.substringBeforeLast('|'); val token = value.substringAfterLast('|').toLongOrNull()
                    incoming.lanes[id] == token
                }.toSet()
                if (!shared.edit().putString("watch.node", node).putString("watch.snapshot", frame(incoming).toString())
                        .putLong(seenKey(node), incoming.generation).putStringSet(pendingKey(node), pending)
                        .remove("watch.active").commit()) return false
            }
        }
        val changed = previous != incoming
        val removed = if (changed) (previous?.lanes?.keys ?: setOfNotNull(WearSensorClaim.legacyTargetIfDirect())) - incoming.lanes.keys else emptySet()
        if (changed) WearSensorClaim.stopLegacyMonitorForSet()
        if (changed && !incoming.enabled) {
            // OFF does not wait for acknowledgement; cancel every Direct lane now.
            SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
            AutoSensorSwitch.keepWatchRadioArmed("direct route set off")
            UiRefreshBus.requestStatusRefresh()
        }
        sendWatchAck(node, incoming, removed)
        retryReturns(node)
        return true
    }
    private fun sendWatchAck(node: String, incoming: Snapshot, removed: Set<String> = emptySet()) {
        MessageSender.scope.launch(Dispatchers.IO) {
            if (watchNode() != node || watchSnapshot() != incoming) return@launch
            if (MessageSender.getMessageSender()?.sendDirectSetReply(node, ack(incoming)) != true || !incoming.enabled) return@launch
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
    fun returnWatch(serial: String): Boolean {
        val node = watchNode() ?: return false
        val snapshot = watchSnapshot() ?: return false
        val id = snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return false
        val token = snapshot.lanes.getValue(id)
        val shared = prefs() ?: return false
        val pending = shared.getStringSet(pendingKey(node), emptySet()).orEmpty() + "$id|$token"
        if (!shared.edit().putStringSet(pendingKey(node), pending).commit()) return false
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
