package tk.glucodata

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the user asked each watch to do, as opposed to what the watch has since
 * proved it is doing. Each explicit route change has a durable phone-authored
 * revision; acknowledgements concern the command, not BLE ownership.
 */
object WearRoutingRequest {
    private const val PREFS = "wear_routing_request"
    private const val KEY_DIRECT = "direct."
    private const val KEY_ENTER = "enter."
    private const val KEY_SENSOR = "sensor."
    private const val KEY_GENERATION = "route.generation."
    private const val KEY_COMMAND_DIRECT = "route.direct."
    private const val KEY_COMMAND_SENSOR = "route.sensor."
    private const val KEY_ACK = "route.ack."
    private const val RETRY_MS = 60_000L
    private val retrying = ConcurrentHashMap.newKeySet<String>()
    private val lastHandshakeSendMs = ConcurrentHashMap<String, Long>()

    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class DirectSensorRoute(val nodeId: String, val legacyStop: Boolean = true)

    @JvmStatic fun directRequested(nodeId: String): Boolean = WearDirectSet.enabled(nodeId) ?: (prefs()?.getBoolean(KEY_DIRECT + nodeId, false) ?: false)
    @JvmStatic fun enterRequested(nodeId: String): Boolean = prefs()?.getBoolean(KEY_ENTER + nodeId, false) ?: false
    @JvmStatic fun assignedSensor(nodeId: String): String? = assignedSensors(nodeId).firstOrNull()
    internal fun assignedSensors(nodeId: String): Set<String> = WearDirectSet.assigned(nodeId) ?:
        setOfNotNull(prefs()?.getString(KEY_SENSOR + nodeId, null) ?: SensorIdentity.resolveMainSensor())
    internal fun effectiveAssignedSensors(nodeId: String): Set<String> = WearDirectSet.effectiveAssigned(nodeId) ?: assignedSensors(nodeId)
    /** Both set commit and legacy record serialize on this object. */
    internal fun assignedElsewhere(nodeId: String, serial: String): Boolean = directNodes().any { node ->
        node != nodeId && assignedSensors(node).any { SensorIdentity.matches(it, serial) }
    }
    internal fun recordEnterOnly(nodeId: String, enter: Boolean) { prefs()?.edit()?.putBoolean(KEY_ENTER + nodeId, enter)?.apply() }
    internal fun legacyGeneration(nodeId: String): Long = prefs()?.getLong(KEY_GENERATION + nodeId, 0L) ?: 0L
    internal fun legacyAssignedIfDirect(nodeId: String): String? = if (prefs()?.getBoolean(KEY_DIRECT + nodeId, false) == true)
        prefs()?.getString(KEY_SENSOR + nodeId, null) ?: SensorIdentity.resolveMainSensor() else null
    internal fun directNodes(): Set<String> = prefs()?.all.orEmpty().filter { (key, value) -> key.startsWith(KEY_DIRECT) && value == true }
        .keys.map { it.removePrefix(KEY_DIRECT) }.toSet() + WearDirectSet.phoneNodes().filter { WearDirectSet.enabled(it) == true }

    /** Migration: an old build persisted the route but no revision. Preserve it and give it an ID. */
    @Synchronized
    internal fun currentCommand(nodeId: String): WearRouteProtocol.Command? {
        if (WearDirectSet.phoneIntent(nodeId) != null) return null
        val shared = prefs() ?: return null
        val generation = shared.getLong(KEY_GENERATION + nodeId, 0L)
        val direct = directRequested(nodeId)
        val target = if (direct) assignedSensor(nodeId)?.let(SensorIdentity::canonicalSensorId) else shared.getString(KEY_COMMAND_SENSOR + nodeId, null)
        if (direct && !SensorIdentity.isUsableSensorId(target)) return null
        val modernOff = WearDirectSet.modernOffFloor(nodeId)
        if (generation <= 0L && !direct && modernOff <= 0L) return null
        val storedDirect = shared.getBoolean(KEY_COMMAND_DIRECT + nodeId, false)
        val storedTarget = shared.getString(KEY_COMMAND_SENSOR + nodeId, null)
        if (generation > modernOff && generation > 0L && storedDirect == direct && (!direct || storedTarget == target)) {
            return WearRouteProtocol.Command(generation, direct, storedTarget)
        }
        // Also notices a preference changed by a downgraded legacy phone; do not
        // reuse the old command revision for a new desired state.
        return writeRoute(nodeId, direct, enterRequested(nodeId), target, generation)
    }

    /** Record intent before transmitting; a peer can reply before the send Task completes. */
    @Synchronized
    internal fun record(nodeId: String, direct: Boolean, enter: Boolean, sensorId: String? = null): WearRouteProtocol.Command? {
        WearDirectSetup.cancel(nodeId)
        val shared = prefs() ?: return null
        val old = currentCommand(nodeId)
        val target = if (direct) SensorIdentity.canonicalSensorId(sensorId ?: assignedSensor(nodeId)) else old?.serial ?: sensorId
        if (direct && (!SensorIdentity.isUsableSensorId(target) || assignedElsewhere(nodeId, target!!) ||
            WearDirectSet.phoneAcquisitionFenceUntil(target) > 0L)) return null
        if (old == null && !direct) {
            shared.edit().putBoolean(KEY_DIRECT + nodeId, false).putBoolean(KEY_ENTER + nodeId, enter).remove(KEY_SENSOR + nodeId).apply()
            return null
        }
        if (old != null && old.direct == direct && (!direct || old.serial == target)) {
            shared.edit().putBoolean(KEY_ENTER + nodeId, enter).apply()
            return old
        }
        return writeRoute(nodeId, direct, enter, target, old?.generation ?: shared.getLong(KEY_GENERATION + nodeId, 0L))
    }

    private fun writeRoute(nodeId: String, direct: Boolean, enter: Boolean, target: String?, previous: Long): WearRouteProtocol.Command? {
        val shared = prefs() ?: return null
        val generation = WearRouteProtocol.nextGeneration(maxOf(previous, WearDirectSet.modernOffFloor(nodeId)), System.currentTimeMillis())
        val editor = shared.edit().putBoolean(KEY_DIRECT + nodeId, direct).putBoolean(KEY_ENTER + nodeId, enter)
            .putLong(KEY_GENERATION + nodeId, generation).putBoolean(KEY_COMMAND_DIRECT + nodeId, direct)
            .putString(KEY_COMMAND_SENSOR + nodeId, target).remove(KEY_ACK + nodeId)
        if (direct) editor.putString(KEY_SENSOR + nodeId, target) else editor.remove(KEY_SENSOR + nodeId)
        // This revision must survive a process restart before the peer can accept it.
        return if (editor.commit()) WearRouteProtocol.Command(generation, direct, target) else null
    }

    /**
     * Both settings UIs and the native legacy control use this transaction.
     * Persist the authoritative route before sending any netinfo or command.
     * The injected operations keep BLE/transport outside the persistence test.
     */
    internal fun applyPreparedRoute(
        nodeId: String,
        direct: Boolean,
        enter: Boolean,
        setupTarget: String?,
        forceSend: Boolean = false,
        mayApply: () -> Boolean = { true },
        sendNetInfo: () -> Unit,
        sendRoute: (WearRouteProtocol.Command) -> Boolean,
        onChanged: (Boolean, String?) -> Unit,
    ): Boolean {
        val (changed, target, command) = synchronized(this) {
            if (!mayApply()) return false
            val wasDirect = directRequested(nodeId)
            val previousTarget = assignedSensor(nodeId)
            val target = if (direct) setupTarget ?: if (wasDirect) previousTarget else SensorIdentity.resolveMainSensor() else previousTarget
            val changed = direct != wasDirect || (direct && !SensorIdentity.matches(target, previousTarget))
            val command = record(nodeId, direct, enter, target) ?: if (forceSend && !direct) stopCommand(nodeId) else null
            if ((changed || forceSend) && command == null) return false
            Triple(changed, target, command)
        }
        sendNetInfo()
        val delivered = if ((changed || forceSend) && command != null) sendRoute(command) else true
        if (changed || (forceSend && !direct)) onChanged(direct, target)
        return delivered
    }

    internal fun applyRouting(
        sender: MessageSender, nodeId: String, netInfo: ByteArray, direct: Boolean,
        enter: Boolean, setupTarget: String?, forceSend: Boolean = false,
        mayApply: () -> Boolean = { true },
    ): Boolean = runCatching {
        applyPreparedRoute(nodeId, direct, enter, setupTarget, forceSend, mayApply,
            sendNetInfo = { sender.sendnetinfo(nodeId, netInfo) },
            sendRoute = { sender.sendDirectRoute(nodeId, it).also { scheduleRetry(nodeId) } },
            onChanged = { onWatch, sensor ->
                if (onWatch) SensorOwnershipRuntime.onDirectRouteChanged()
                else {
                    SensorOwnershipRuntime.requestPhoneOwnership(sensor)
                    // Only re-arm a stopped radio, never restart an unrelated
                    // currently reading lane for this sensor's Return.
                    if (!Natives.getusebluetooth() || SensorBluetooth.blueone?.bluetoothStarted != true) {
                        (MainActivity.thisone ?: Applic.app)?.let { Applic.setbluetooth(it, true) }
                    }
                }
            },
        )
    }.getOrDefault(false)

    internal fun legacySingleTarget(eligible: List<String>, requested: String?): String? =
        eligible.singleOrNull()?.takeIf { requested == null || SensorIdentity.matches(it, requested) }

    /** All explicit Direct entry points wait for setup application receipts
     * when supported. A global pending preference authorizes no ownership until
     * every selected setup and the complete route ACK succeed. OFF cancels the
     * exact pending action; a late receipt cannot start an obsolete route. */
    internal fun applySetupAndRoute(
        sender: MessageSender, nodeId: String, direct: Boolean, enter: Boolean,
        setupTarget: String? = null, forceSend: Boolean = false,
        mayApply: () -> Boolean = { true }, netInfo: () -> ByteArray?,
    ): Boolean {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return false
        val setCapability = if (!direct && WearDirectSet.phoneIntent(nodeId) != null) true else WearDirectSet.negotiate(nodeId)
        if (setCapability == true) return WearDirectSet.apply(sender, nodeId, direct, enter, mayApply, netInfo)
        if (setCapability == null && direct) return false
        // The older wire names one target only. Never silently turn a global
        // multi-sensor request into a partial route; a single eligible sensor
        // can still use the bounded legacy path.
        WearDirectSet.dropForLegacy(nodeId)
        val request = synchronized(this) {
            if (!mayApply()) return false
            if (direct) {
                val target = legacySingleTarget(WearDirectSet.eligibleLanes(), setupTarget) ?: return false
                WearDirectSetup.begin(nodeId, target) ?: return false
            } else {
                WearDirectSetup.cancel(nodeId)
                null
            }
        }
        try {
            if (request != null) {
                val context = Applic.app ?: return false
                val payload = ManagedSensorHandoff.forSelectedSensor(context, request.ticket.sensor)
                if (!WearDirectSetup.awaitApplication(sender, request, payload)) return false
            }
            val info = netInfo() ?: return false
            return applyRouting(sender, nodeId, info, direct, enter, request?.ticket?.sensor,
                forceSend = forceSend,
                mayApply = { mayApply() && (request == null || WearDirectSetup.current(request)) })
        } finally { request?.let(WearDirectSetup::finish) }
    }

    private val legacyRequestSequence = java.util.concurrent.atomic.AtomicLong()
    private val latestLegacyRequest = ConcurrentHashMap<String, Long>()

    /** The old dialog closes on OK. Keep provisioning/transport off its UI thread
     * and ensure a superseded, slow setup cannot publish a later ON command. */
    @JvmStatic
    fun applyLegacySettings(nodeId: String, galaxy: Boolean, direct: Boolean, enter: Boolean) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return
        val sender = MessageSender.getMessageSender() ?: return
        val token = synchronized(this) {
            WearDirectSetup.cancel(nodeId)
            legacyRequestSequence.incrementAndGet().also { latestLegacyRequest[nodeId] = it }
        }
        MessageSender.scope.launch {
            try {
                applySetupAndRoute(sender, nodeId, direct, enter, forceSend = true,
                    mayApply = { latestLegacyRequest[nodeId] == token },
                    netInfo = { Natives.getmynetinfo(nodeId, true, -1, galaxy, if (enter) 1 else -1) })
            } catch (th: Throwable) {
                Log.stack("WearRoutingRequest", "legacy route", th)
            } finally { latestLegacyRequest.remove(nodeId, token) }
        }
    }

    /** Retain the Java/JNI entry ABI used by native setBlueWatch. The native
     * sender persists and retries its unversioned ON across disconnects. Once
     * a modern OFF exists, that ON is indistinguishable from an obsolete retry.
     * Acknowledge consumption (retire native blueWatch), never create a new
     * assignment; an explicit newer phone/versioned command remains possible. */
    @JvmStatic
    fun applyNativeLegacyRouting(nodeId: String, netInfo: ByteArray?, direct: Boolean): Boolean {
        if (Applic.isWearable || netInfo == null || !MessageSender.outgoingAllowed()) return false
        fun fenced() = direct && WearDirectSet.modernOffFloor(nodeId) > 0L
        fun consumeIfFenced(): Boolean {
            if (!fenced()) return false
            if (WearDirectSet.phoneIntent(nodeId) != null) WearDirectSet.sendCurrent(nodeId)
            else sendCurrent(nodeId, force = true)
            return true
        }
        if (consumeIfFenced()) return true
        val sender = MessageSender.getMessageSender() ?: return false
        val applied = runCatching {
            applySetupAndRoute(sender, nodeId, direct, enterRequested(nodeId), forceSend = true,
                mayApply = { !fenced() }, netInfo = { netInfo })
        }.getOrDefault(false)
        return consumeIfFenced() || applied
    }

    /** A return must name the exact current assignment, not just the same sensor. */
    @Synchronized
    internal fun revokeFromWatch(nodeId: String, reply: WearRouteProtocol.Reply): Boolean {
        if (reply.kind != WearRouteProtocol.Kind.RETURN || !SensorIdentity.isUsableSensorId(reply.serial)) return false
        val current = currentCommand(nodeId)
        if (current == null) {
            // Phone prefs were cleared or this watch once held a legacy route.
            // The authoritative state is OFF. Reply with a newer OFF revision
            // so the watch is not stuck waiting forever, but do not claim a
            // successful targeted revocation of a route we do not possess.
            if (!directRequested(nodeId) && reply.generation in 1 until Long.MAX_VALUE) {
                writeRoute(nodeId, false, enterRequested(nodeId), reply.serial, reply.generation)
            }
            return false
        }
        if (!WearRouteProtocol.matchesReply(current, reply)) return false
        return record(nodeId, false, enterRequested(nodeId), current.serial)?.direct == false
    }

    @Synchronized
    internal fun acknowledge(nodeId: String, reply: WearRouteProtocol.Reply): Boolean {
        val current = currentCommand(nodeId) ?: return false
        if (reply.kind != WearRouteProtocol.Kind.ACK || !WearRouteProtocol.matchesReply(current, reply)) return false
        prefs()?.edit()?.putLong(KEY_ACK + nodeId, current.generation)?.apply()
        return true
    }

    private fun acknowledged(nodeId: String, generation: Long): Boolean = prefs()?.getLong(KEY_ACK + nodeId, 0L) == generation

    /** The current command is also the return acknowledgement: a newer OFF revision
     * supersedes any delayed ON for the returned assignment. A stale return receives
     * the current command without changing it. */
    internal fun sendCurrent(nodeId: String, force: Boolean = false) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return
        val current = currentCommand(nodeId) ?: return
        if (!force && acknowledged(nodeId, current.generation)) return
        MessageSender.scope.launch {
            if (!MessageSender.outgoingAllowed() || currentCommand(nodeId) != current) return@launch
            MessageSender.getMessageSender()?.sendDirectRoute(nodeId, current)
        }
        scheduleRetry(nodeId)
    }

    /** New peers can acknowledge and therefore receive idempotent retries. Old
     * watches only get the actual user command, not repeated monitor resets. */
    internal fun onPeerAvailable(nodeId: String, reconnected: Boolean = false) {
        if (WearProtocol.directSetCapability(nodeId) == true &&
            (WearDirectSet.phoneIntent(nodeId) != null || legacyAssignedIfDirect(nodeId) != null)) {
            WearDirectSet.onPeerAvailable(nodeId); return
        }
        if (WearProtocol.directSetCapability(nodeId) == false) WearDirectSet.dropForLegacy(nodeId)
        val supported = WearProtocol.supportsRouteControl(nodeId) ?: return
        // Legacy watches cannot acknowledge; resend only on discovery, never in
        // the periodic retry loop. New watches can safely receive a repeated
        // command on a fresh handshake (e.g. app data was cleared).
        if (!supported && !reconnected) return
        val now = System.currentTimeMillis()
        val previous = lastHandshakeSendMs.put(nodeId, now)
        if (previous != null && now - previous in 0 until 5_000L) return
        sendCurrent(nodeId, force = reconnected)
    }

    internal fun scheduleRetry(nodeId: String) {
        if (WearProtocol.supportsRouteControl(nodeId) != true || !retrying.add(nodeId)) return
        MessageSender.scope.launch {
            try {
                while (MessageSender.outgoingAllowed() && WearProtocol.supportsRouteControl(nodeId) == true) {
                    delay(RETRY_MS)
                    val command = currentCommand(nodeId) ?: break
                    if (acknowledged(nodeId, command.generation) || !MessageSender.outgoingAllowed() ||
                        WearProtocol.supportsRouteControl(nodeId) != true) break
                    val sender = MessageSender.getMessageSender() ?: break
                    if (sender.nodes?.any { it.id == nodeId } != true) break // discovery/handshake re-arms on reconnect
                    sender.sendDirectRoute(nodeId, command)
                }
            } finally {
                retrying.remove(nodeId)
                // A new command can be recorded just while the old ack ends this
                // loop. Recheck after relinquishing the per-node retry slot.
                val pending = currentCommand(nodeId)
                if (pending != null && !acknowledged(nodeId, pending.generation) && MessageSender.outgoingAllowed() &&
                    MessageSender.getMessageSender()?.nodes?.any { it.id == nodeId } == true) scheduleRetry(nodeId)
            }
        }
    }

    /** An explicit global/direct stop is a command even when no assignment was
     * recorded locally (e.g. migrated prefs); never emit an unordered stop when possible. */
    @Synchronized
    internal fun stopCommand(nodeId: String): WearRouteProtocol.Command? {
        WearDirectSetup.cancel(nodeId)
        val current = currentCommand(nodeId)
        if (current != null) return if (current.direct) record(nodeId, false, enterRequested(nodeId), current.serial) else current
        return writeRoute(nodeId, false, enterRequested(nodeId), null, prefs()?.getLong(KEY_GENERATION + nodeId, 0L) ?: 0L)
    }

    /** Revoke every direct route for [serial]; leave a durable OFF tombstone. */
    @JvmStatic @Synchronized fun revokeSensor(serial: String): List<DirectSensorRoute> {
        WearDirectSetup.cancelSensor(serial)
        val setRoutes = WearDirectSet.phoneNodes().filter { WearDirectSet.returnGlobalForSensor(it, serial) }.map { DirectSensorRoute(it, false) }
        return setRoutes + revokeMatching { assigned -> SensorIdentity.matches(assigned, serial) }
    }
    @JvmStatic @Synchronized fun revokeAllDirectSensors(): List<DirectSensorRoute> {
        WearDirectSetup.cancelAll()
        val setRoutes = WearDirectSet.phoneNodes().filter { WearDirectSet.enabled(it) == true }.map { node ->
            WearDirectSet.stopPayload(node); DirectSensorRoute(node)
        }
        return setRoutes + revokeMatching { true }
    }

    @Synchronized
    private fun revokeMatching(matches: (String) -> Boolean): List<DirectSensorRoute> {
        val shared = prefs() ?: return emptyList()
        val routes = shared.all.entries.asSequence().filter { (key, value) -> key.startsWith(KEY_DIRECT) && value == true }
            .mapNotNull { (key, _) ->
                val nodeId = key.removePrefix(KEY_DIRECT).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (WearDirectSet.phoneIntent(nodeId) != null) return@mapNotNull null
                val assigned = assignedSensor(nodeId) ?: ""
                if (!matches(assigned)) return@mapNotNull null
                DirectSensorRoute(nodeId)
            }.toList()
        return routes.filter { route -> record(route.nodeId, false, enterRequested(route.nodeId), assignedSensor(route.nodeId))?.direct == false }
    }

    /** Defaults invalidate the current assignment but must never erase its generation. */
    @JvmStatic @Synchronized fun clear(nodeId: String) {
        if (WearDirectSet.phoneIntent(nodeId) != null) WearDirectSet.stopPayload(nodeId)
        else record(nodeId, false, false, assignedSensor(nodeId))
        prefs()?.edit()?.remove(KEY_ENTER + nodeId)?.apply()
    }
}
