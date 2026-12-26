package tk.glucodata

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tk.glucodata.drivers.ManagedBluetoothSensorDriver

enum class WearSensorClaimState(val wireValue: Int) {
    PHONE_OWNS(0),
    REQUESTING(1),
    CONNECTED(2);

    companion object {
        fun fromWireValue(value: Int): WearSensorClaimState? = entries.firstOrNull { it.wireValue == value }
    }
}

/** Last process-visible claim state reported by each remote watch. */
object WearSensorClaimStatus {
    private const val LOG_ID = "WearSensorClaimStatus"
    private const val REMOTE_STATUS_MAX_AGE_MS = 4L * 60L * 1000L

    private data class RemoteStatus(val state: WearSensorClaimState, val receivedAtMs: Long)

    private val remoteByNode = ConcurrentHashMap<String, RemoteStatus>()
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    @JvmStatic
    fun onRemoteStatus(nodeId: String?, data: ByteArray?) {
        if (Applic.isWearable || nodeId.isNullOrBlank() || data == null || data.isEmpty()) return
        if (WearDirectSet.onPhoneReply(nodeId, data)) { _revision.value += 1L; return }
        val state = WearSensorClaimState.fromWireValue(data[0].toInt()) ?: run {
            Log.w(LOG_ID, "Ignoring invalid watch claim state=${data[0].toInt()} node=$nodeId")
            return
        }
        // A passive heartbeat can never revoke a route. Only a RETURN for the
        // precise phone-authored generation can; an old return receives the
        // current authoritative command without altering the current route.
        val reply = WearRouteProtocol.decodeReply(data)
        if (reply != null) {
            when (reply.kind) {
                WearRouteProtocol.Kind.RETURN -> {
                    val returned = WearRoutingRequest.revokeFromWatch(nodeId, reply)
                    if (returned) {
                        if (!Natives.getusebluetooth() || SensorBluetooth.blueone?.bluetoothStarted != true)
                            Applic.app?.let { Applic.setbluetooth(it, true) }
                        SensorOwnershipRuntime.requestPhoneOwnership(reply.serial)
                    }
                    WearRoutingRequest.sendCurrent(nodeId, force = true)
                    if (!returned) return // stale return must not replace the newer claim's UI state
                }
                WearRouteProtocol.Kind.ACK -> if (!WearRoutingRequest.acknowledge(nodeId, reply)) return
            }
        } else if (data.size != 1) return // malformed/unknown control trailer is not a heartbeat
        val previous = remoteByNode.put(nodeId, RemoteStatus(state, System.currentTimeMillis()))?.state
        if (previous != state) {
            Log.i(LOG_ID, "watch claim state node=$nodeId ${previous ?: "unknown"} -> $state")
            _revision.value = _revision.value + 1L
        }
    }

    @JvmStatic
    fun remoteState(nodeId: String?): WearSensorClaimState? {
        if (nodeId.isNullOrBlank()) return null
        when (WearDirectSet.status(nodeId)) {
            WearDirectSet.STATUS_OFF -> return WearSensorClaimState.PHONE_OWNS
            WearDirectSet.STATUS_WATCH -> return WearSensorClaimState.CONNECTED
            WearDirectSet.STATUS_PENDING -> return WearSensorClaimState.REQUESTING
        }
        val status = remoteByNode[nodeId] ?: return null
        if (System.currentTimeMillis() - status.receivedAtMs <= REMOTE_STATUS_MAX_AGE_MS) {
            return status.state
        }
        remoteByNode.remove(nodeId, status)
        return null
    }
}

internal object WearSensorClaimPolicy {
    fun hasLocalOwnershipProof(
        targetSensorId: String?,
        callbackSerial: String?,
        hasLocallyConnectedGatt: Boolean,
        requestedAtMs: Long,
        localReadingSerial: String?,
        localReadingAcceptedAtMs: Long,
    ): Boolean {
        if (
            targetSensorId.isNullOrBlank() ||
            callbackSerial.isNullOrBlank() ||
            localReadingSerial.isNullOrBlank() ||
            !hasLocallyConnectedGatt ||
            requestedAtMs <= 0L ||
            localReadingAcceptedAtMs < requestedAtMs
        ) {
            return false
        }
        return SensorIdentity.matches(callbackSerial, targetSensorId) &&
            SensorIdentity.matches(localReadingSerial, targetSensorId) &&
            SensorIdentity.matches(localReadingSerial, callbackSerial)
    }
}

/** Watch-only, process-local ownership claim for direct managed-sensor routing. */
object WearSensorClaim {
    private const val LOG_ID = "WearSensorClaim"
    private const val CLAIM_TIMEOUT_MS = 3L * 60L * 1000L
    private const val POLL_MS = 2_000L

    /**
     * While the watch owns the sensor it re-publishes that fact this often. The
     * phone gives up its own Bluetooth only for as long as these keep arriving,
     * so a watch that goes out of range or loses power lets the phone take the
     * sensor back instead of leaving nobody reading it.
     */
    const val OWNERSHIP_HEARTBEAT_MS = 60_000L

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "WearSensorClaim").apply { isDaemon = true }
    }

    @Volatile private var directRequested = false
    @Volatile private var acquisitionDeferred = false
    @Volatile private var state = WearSensorClaimState.PHONE_OWNS
    @Volatile private var requestedAtMs = 0L
    @Volatile private var localReadingSerial: String? = null
    @Volatile private var localReadingAcceptedAtMs = 0L
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()
    private var lastWaitingReason = ""
    private var monitor: ScheduledFuture<*>? = null
    private var heartbeat: ScheduledFuture<*>? = null

    @JvmStatic
    @JvmOverloads
    fun setDirectRequested(enabled: Boolean, sensorId: String? = null) {
        changeDirectRequested(enabled, sensorId)
    }

    /** Apply a route and its durable revision in one preference commit before acknowledging. */
    @Synchronized
    private fun changeDirectRequested(
        enabled: Boolean,
        sensorId: String?,
        routeEdit: (android.content.SharedPreferences.Editor.() -> Unit)? = null,
    ): Boolean {
        if (!Applic.isWearable) return false
        val previousTarget = targetSensor()
        val wasRequested = isDirectRequested()
        val target = if (enabled) sensorId?.takeIf(SensorIdentity::isUsableSensorId) ?: previousTarget else null
        val unchanged = enabled == directRequested && enabled == wasRequested &&
            (!enabled || (target != null && previousTarget != null && SensorIdentity.matches(target, previousTarget)))
        if (unchanged && routeEdit == null) return true
        if (!storeDirectRequested(enabled, target, routeEdit)) return false
        // Equal desired state, even in a newer command, must not restart a working acquisition.
        if (unchanged) return true
        directRequested = enabled
        acquisitionDeferred = false
        requestedAtMs = if (enabled) System.currentTimeMillis() else 0L
        clearLocalReadingLocked()
        lastWaitingReason = ""
        monitor?.cancel(false)
        monitor = null
        transitionLocked(
            if (enabled) WearSensorClaimState.REQUESTING else WearSensorClaimState.PHONE_OWNS,
            if (enabled) "direct mode requested; waiting for local GATT + local reading"
            else "direct mode disabled",
        )
        if (enabled) scheduleMonitorLocked()
        SensorOwnershipRuntime.onDirectRouteChanged(
            returnFromWatch = previousTarget.takeIf { wasRequested && !enabled && AutoSensorSwitch.isEnabled() },
        )
        publishState()
        return true
    }

    /** The receiver applies radio changes only for an accepted command, never a delayed or duplicate one. */
    @Synchronized
    internal fun onRouteMessage(nodeId: String, data: ByteArray?): Boolean? {
        if (!Applic.isWearable || nodeId.isBlank()) return null
        if (WearDirectSet.isFrame(data)) { WearDirectSet.watchApply(nodeId, data); return null }
        val route = WearRouteProtocol.decodeCommand(data)
        val legacy = if (route == null) WearRouteProtocol.decodeLegacyCommand(data) ?: return null else null
        // The global route's seen generation survives transport retirement.
        // Reject stale legacy ON *before* clearing the modern snapshot; an old
        // identical legacy command could otherwise restore its old ON intent.
        val modernSeen = WearDirectSet.watchModernSeen(nodeId)
        if (route != null && route.generation <= modernSeen || legacy == true && modernSeen > 0L) return null
        if (WearDirectSet.watchSnapshot() != null) {
            if (WearDirectSet.watchNode() != nodeId || WearProtocol.directSetCapability(nodeId) != false) return null
            WearDirectSet.clearWatchForLegacy(nodeId)
        }
        val shared = claimPrefs() ?: return null
        val existing = currentRoute()?.takeIf { it.first == nodeId }?.second
        if (route == null) {
            val command = legacy ?: return null
            // After a versioned assignment, an old unversioned packet has no
            // ordering information. Accept it only from a peer that explicitly
            // negotiated the old capability (e.g. intentional app downgrade).
            if (existing != null && WearProtocol.supportsRouteControl(nodeId) != false) return null
            return command.takeIf {
                changeDirectRequested(command, null) {
                    remove(KEY_ROUTE_NODE).remove(KEY_ROUTE_GENERATION).remove(KEY_ROUTE_DIRECT)
                        .remove(KEY_ROUTE_SENSOR).remove(KEY_PENDING_RETURN)
                }
            }
        }
        if (route.serial != null && !SensorIdentity.isUsableSensorId(route.serial)) return null
        val highest = shared.getLong(KEY_SEEN + nodeId, 0L)
        val pending = shared.getLong(KEY_PENDING_RETURN, 0L).takeIf { existing?.generation == it }
        when (WearRouteProtocol.classify(existing, highest, route, pending)) {
            WearRouteProtocol.Disposition.IGNORE -> return null
            WearRouteProtocol.Disposition.RESEND_RETURN -> {
                // The watch can receive this retry before startup restoration;
                // persisted ON must come back without cancelling its pending return.
                val restore = route.direct && !directRequested && changeDirectRequested(true, route.serial)
                onRoutePeerAvailable(nodeId)
                return true.takeIf { restore }
            }
            WearRouteProtocol.Disposition.ACKNOWLEDGE -> {
                val restore = route.direct && !directRequested && changeDirectRequested(true, route.serial)
                acknowledgeRoute(nodeId, route)
                return true.takeIf { restore }
            }
            WearRouteProtocol.Disposition.APPLY -> Unit
        }
        if (!changeDirectRequested(route.direct, route.serial) {
            putString(KEY_ROUTE_NODE, nodeId).putLong(KEY_ROUTE_GENERATION, route.generation)
                .putBoolean(KEY_ROUTE_DIRECT, route.direct).putString(KEY_ROUTE_SENSOR, route.serial)
                .putLong(KEY_SEEN + nodeId, route.generation).remove(KEY_PENDING_RETURN)
        }) return null
        returnRetry?.cancel(false)
        returnRetry = null
        acknowledgeRoute(nodeId, route)
        return route.direct
    }

    /** Reset persistent direct intent before native defaults can disarm the
     * radio. A delayed reset cannot override a newer explicit assignment. */
    @Synchronized
    internal fun onDefaultsMessage(nodeId: String, data: ByteArray?): Boolean {
        if (!Applic.isWearable || nodeId.isBlank()) return false
        if (WearDirectSet.isFrame(data)) return WearDirectSet.decode(data)?.enabled == false && WearDirectSet.watchApply(nodeId, data)
        if (WearDirectSet.watchSnapshot() != null && WearProtocol.directSetCapability(nodeId) != false) return false
        val shared = claimPrefs() ?: return false
        val current = currentRoute()?.takeIf { it.first == nodeId }?.second
        if (!WearRouteProtocol.acceptsDefaults(data, current, shared.getLong(KEY_SEEN + nodeId, 0L),
                WearProtocol.supportsRouteControl(nodeId) == false)) return false
        val command = WearRouteProtocol.decodeCommand(data)
        if (command != null && command == current) {
            // OFF was already applied, but native defaults still need to run.
            return !isDirectRequested()
        }
        return onRouteMessage(nodeId, data) == false
    }

    private fun acknowledgeRoute(nodeId: String, command: WearRouteProtocol.Command) {
        MessageSender.scope.launch {
            if (currentRoute() == (nodeId to command) && claimPrefs()?.getLong(KEY_PENDING_RETURN, 0L) != command.generation) MessageSender.getMessageSender()?.sendDirectRouteReply(nodeId,
                WearRouteProtocol.Reply(command.generation, WearRouteProtocol.Kind.ACK, command.direct, command.serial))
        }
    }

    /** The watch UI, unlike a passive status change, returns an exact assignment. */
    @Synchronized
    @JvmOverloads fun returnToPhone(serial: String? = null) {
        if (WearDirectSet.watchSnapshot() != null) {
            serial?.let { WearDirectSet.returnWatch(it) }; return
        }
        val target = targetSensor() ?: return
        val current = currentRoute()?.takeIf { it.second.direct && SensorIdentity.matches(it.second.serial, target) }
        // An accepted versioned assignment stays authoritative until replaced, regardless
        // of a later capability announcement. Do not yield on an unacknowledged return.
        val versioned = current != null
        when (WearRouteProtocol.classifyReturn(versioned, MessageSender.getMessageSender()?.nodes.orEmpty().isNotEmpty())) {
            WearRouteProtocol.ReturnDisposition.WAIT_FOR_ACK -> {
                val (node, command) = current ?: return
                // No phone acknowledgement yet. Keep acquisition alive even
                // if Auto is OFF or the phone left the network. A newer OFF
                // completes the return; retries never renew a BLE yield window.
                if (claimPrefs()?.edit()?.putLong(KEY_PENDING_RETURN, command.generation)?.commit() == true)
                    onRoutePeerAvailable(node)
            }
            WearRouteProtocol.ReturnDisposition.LEGACY_CONNECTED -> {
                // Old phone has no route acknowledgement. Retain its original
                // connected-peer behavior; never stop a live watch while offline.
                if (changeDirectRequested(false, null) {
                    remove(KEY_ROUTE_NODE).remove(KEY_ROUTE_GENERATION).remove(KEY_ROUTE_DIRECT)
                        .remove(KEY_ROUTE_SENSOR).remove(KEY_PENDING_RETURN)
                } && !AutoSensorSwitch.isEnabled()) Applic.app?.let { Applic.setbluetooth(it, false) }
            }
            WearRouteProtocol.ReturnDisposition.KEEP_READING -> Unit
        }
    }

    private var returnRetry: ScheduledFuture<*>? = null

    /** Persisted pending returns are re-sent on discovery/handshake and while the
     * peer is reachable. Retry traffic never renews the bounded BLE yield window. */
    @Synchronized
    internal fun onRoutePeerAvailable(nodeId: String) {
        if (WearDirectSet.watchSnapshot() != null) { WearDirectSet.onPeerAvailable(nodeId); return }
        if (!Applic.isWearable || WearProtocol.supportsRouteControl(nodeId) == false) return
        val current = currentRoute()?.takeIf { it.first == nodeId }?.second ?: return
        if (claimPrefs()?.getLong(KEY_PENDING_RETURN, 0L) != current.generation) return
        MessageSender.scope.launch {
            if (currentRoute() != (nodeId to current) || claimPrefs()?.getLong(KEY_PENDING_RETURN, 0L) != current.generation) return@launch
            MessageSender.getMessageSender()?.sendDirectRouteReply(nodeId,
                WearRouteProtocol.Reply(current.generation, WearRouteProtocol.Kind.RETURN, false, current.serial))
        }
        if (returnRetry != null) return
        returnRetry = executor.schedule({
            synchronized(this) { returnRetry = null }
            if (MessageSender.getMessageSender()?.nodes?.any { it.id == nodeId } == true) onRoutePeerAvailable(nodeId)
        }, OWNERSHIP_HEARTBEAT_MS, TimeUnit.MILLISECONDS)
    }

    @JvmStatic
    fun netInfoValue(): Int =
        if (Applic.isWearable && WearDirectSet.watchSnapshot() == null && state == WearSensorClaimState.CONNECTED) 1 else -1

    @JvmStatic
    fun currentState(): WearSensorClaimState = WearDirectSet.watchSnapshot()?.let { route ->
        if (route.lanes.isEmpty()) WearSensorClaimState.PHONE_OWNS
        else if (WearDirectSet.watchActivated(route) && route.lanes.keys.all { SensorOwnershipRuntime.hasFreshLocalReadingProof(it) }) WearSensorClaimState.CONNECTED
        else WearSensorClaimState.REQUESTING
    } ?: state
    fun stateForSensor(serial: String?): WearSensorClaimState = if (WearDirectSet.watchSnapshot() != null) {
        if (serial != null && prefersSensor(serial)) {
            if (SensorOwnershipRuntime.hasFreshLocalReadingProof(serial)) WearSensorClaimState.CONNECTED else WearSensorClaimState.REQUESTING
        } else WearSensorClaimState.PHONE_OWNS
    } else state

    @JvmStatic
    fun currentStateValue(): Int = currentState().wireValue

    /**
     * Called only by a local sensor driver's accepted live-reading callback.
     * WearSync2/store hydration must never call this.
     */
    @JvmStatic
    fun onLocalReadingAccepted(serial: String?, sampleTimeMs: Long = 0L) {
        if (!Applic.isWearable || serial.isNullOrBlank() || SensorOwnershipRuntime.hasStoodDown(serial)) return
        if (WearDirectSet.watchSnapshot() != null) return
        if (!directRequested || acquisitionDeferred || state == WearSensorClaimState.CONNECTED || !prefersSensor(serial)) return
        val acceptedAtMs = System.currentTimeMillis()
        synchronized(this) {
            if (
                !directRequested || acquisitionDeferred ||
                state == WearSensorClaimState.CONNECTED ||
                acceptedAtMs < requestedAtMs
            ) {
                return
            }
            localReadingSerial = serial
            localReadingAcceptedAtMs = acceptedAtMs
            Log.i(
                LOG_ID,
                "local reading evidence serial=$serial sample=$sampleTimeMs acceptedAt=$acceptedAtMs " +
                    "requestedAt=$requestedAtMs",
            )
        }
        checkClaim()
    }

    /** Runtime yielded this particular Direct lane for the phone's recovery.
     * Keep durable user intent while reporting the actual acquisition phase. */
    internal fun onAcquisitionDeferred(serial: String, deferred: Boolean) {
        if (WearDirectSet.watchSnapshot() != null) { UiRefreshBus.requestStatusRefresh(); return }
        if (!Applic.isWearable || !prefersSensor(serial)) return
        synchronized(this) {
            if (!directRequested || acquisitionDeferred == deferred) return
            acquisitionDeferred = deferred
            clearLocalReadingLocked()
            monitor?.cancel(false)
            monitor = null
            requestedAtMs = System.currentTimeMillis()
            transitionLocked(
                if (deferred) WearSensorClaimState.PHONE_OWNS else WearSensorClaimState.REQUESTING,
                if (deferred) "direct acquisition timed out; allowing phone recovery"
                else "direct acquisition retry",
            )
            if (!deferred) scheduleMonitorLocked()
        }
        publishState()
    }

    /** Called directly from the local Android GATT callback/transport close path. */
    @JvmStatic
    fun onLocalGattDisconnected(serial: String?) {
        if (WearDirectSet.watchSnapshot() != null) return
        if (!Applic.isWearable || serial.isNullOrBlank()) return
        val activeSensor = targetSensor()
        if (activeSensor != null && !SensorIdentity.matches(activeSensor, serial)) return

        var publish = false
        synchronized(this) {
            if (!directRequested || acquisitionDeferred) return
            val wasConnected = state == WearSensorClaimState.CONNECTED
            if (wasConnected) {
                requestedAtMs = System.currentTimeMillis()
            }
            clearLocalReadingLocked()
            lastWaitingReason = ""
            transitionLocked(
                WearSensorClaimState.REQUESTING,
                if (wasConnected) "local GATT disconnected; released claim and restarted scan window"
                else "local GATT disconnected while requesting",
            )
            scheduleMonitorLocked()
            publish = true
        }
        if (publish) publishState()
    }

    private fun checkClaim() {
        if (WearDirectSet.watchSnapshot() != null) return
        val requestStart: Long
        val readingSerial: String?
        val readingAcceptedAt: Long
        synchronized(this) {
            if (!directRequested || acquisitionDeferred || state == WearSensorClaimState.CONNECTED) return
            requestStart = requestedAtMs
            readingSerial = localReadingSerial
            readingAcceptedAt = localReadingAcceptedAtMs
        }

        if (System.currentTimeMillis() - requestStart >= CLAIM_TIMEOUT_MS) {
            synchronized(this) {
                if (!directRequested || requestedAtMs != requestStart) return
                // Stop polling, not the user's request. A receiver on a 3-minute
                // cadence can deliver its first live reading just after this deadline.
                monitor?.cancel(false)
                monitor = null
            }
        }

        val sensorId = targetSensor()
        if (sensorId.isNullOrBlank()) {
            logWaiting("no active sensor identity")
            return
        }
        val callback = SensorBluetooth.mygatts()
            ?.firstOrNull { candidate ->
                candidate is ManagedBluetoothSensorDriver &&
                    SensorIdentity.matches(candidate.SerialNumber, sensorId)
            }
        if (callback == null) {
            logWaiting("no matching local managed GATT callback for $sensorId")
            return
        }
        if (!callback.hasLocallyConnectedGatt()) {
            logWaiting("matching callback has no locally connected GATT")
            return
        }
        if (!WearSensorClaimPolicy.hasLocalOwnershipProof(
                targetSensorId = sensorId,
                callbackSerial = callback.SerialNumber,
                hasLocallyConnectedGatt = true,
                requestedAtMs = requestStart,
                localReadingSerial = readingSerial,
                localReadingAcceptedAtMs = readingAcceptedAt,
            )
        ) {
            logWaiting("local GATT connected; waiting for its accepted live reading")
            return
        }

        synchronized(this) {
            if (
                !directRequested || acquisitionDeferred ||
                requestedAtMs != requestStart ||
                state == WearSensorClaimState.CONNECTED ||
                !callback.hasLocallyConnectedGatt()
            ) {
                return
            }
            monitor?.cancel(false)
            monitor = null
            lastWaitingReason = ""
            transitionLocked(
                WearSensorClaimState.CONNECTED,
                "matching local GATT connected and accepted local reading from ${callback.SerialNumber}",
            )
        }
        publishState()
    }

    @Synchronized
    private fun logWaiting(reason: String) {
        if (lastWaitingReason == reason) return
        lastWaitingReason = reason
        Log.i(LOG_ID, "claim remains REQUESTING: $reason")
    }

    private fun clearLocalReadingLocked() {
        localReadingSerial = null
        localReadingAcceptedAtMs = 0L
    }

    private fun scheduleMonitorLocked() {
        if (monitor?.isDone == false) return
        monitor = executor.scheduleWithFixedDelay(::checkClaim, 0L, POLL_MS, TimeUnit.MILLISECONDS)
    }

    private fun transitionLocked(next: WearSensorClaimState, reason: String) {
        val previous = state
        state = next
        if (previous == next) {
            Log.i(LOG_ID, "watch sensor claim remains $next: $reason")
        } else {
            Log.i(LOG_ID, "watch sensor claim $previous -> $next: $reason")
            _revision.value = _revision.value + 1L
        }
    }

    private const val PREFS = "wear_sensor_claim"
    private const val KEY_DIRECT_REQUESTED = "direct_requested"

    private const val KEY_TARGET_SENSOR = "target_sensor"
    private const val KEY_ROUTE_NODE = "route_node"
    private const val KEY_ROUTE_GENERATION = "route_generation"
    private const val KEY_ROUTE_DIRECT = "route_direct"
    private const val KEY_ROUTE_SENSOR = "route_sensor"
    private const val KEY_PENDING_RETURN = "pending_return_generation"
    private const val KEY_SEEN = "route_seen."

    private fun claimPrefs() = Applic.app?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)

    private fun currentRoute(): Pair<String, WearRouteProtocol.Command>? {
        val shared = claimPrefs() ?: return null
        val node = shared.getString(KEY_ROUTE_NODE, null) ?: return null
        val generation = shared.getLong(KEY_ROUTE_GENERATION, 0L).takeIf { it > 0L } ?: return null
        return node to WearRouteProtocol.Command(generation, shared.getBoolean(KEY_ROUTE_DIRECT, false), shared.getString(KEY_ROUTE_SENSOR, null))
    }

    private fun targetSensor(): String? = runCatching {
        Applic.app?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            ?.getString(KEY_TARGET_SENSOR, null) ?: SensorIdentity.resolveMainSensor()
    }.getOrNull()

    @Synchronized internal fun stopLegacyMonitorForSet() {
        directRequested = false
        monitor?.cancel(false); monitor = null
        heartbeat?.cancel(false); heartbeat = null
        clearLocalReadingLocked()
        claimPrefs()?.edit()?.putBoolean(KEY_DIRECT_REQUESTED, false)?.apply()
    }

    internal fun legacyTargetIfDirect(): String? = if (directRequested || claimPrefs()?.getBoolean(KEY_DIRECT_REQUESTED, false) == true)
        targetSensor() else null

    fun prefersSensor(serial: String): Boolean =
        WearDirectSet.watchPrefers(serial) ?: (isDirectRequested() && targetSensor()?.let { SensorIdentity.matches(serial, it) } == true)

    private fun storeDirectRequested(enabled: Boolean, sensorId: String?, routeEdit: (android.content.SharedPreferences.Editor.() -> Unit)?): Boolean =
        runCatching {
            val editor = claimPrefs()?.edit()?.putBoolean(KEY_DIRECT_REQUESTED, enabled)?.putString(KEY_TARGET_SENSOR, sensorId)
                ?: return false
            if (routeEdit == null) { editor.apply(); true }
            else { editor.routeEdit(); editor.commit() }
        }.getOrDefault(false)

    /**
     * Re-arms direct mode after the watch app restarts.
     *
     * The request used to live only in this process, and Bluetooth was only
     * turned on by the phone's /bluetooth message. So a handoff worked until the
     * watch app was restarted — or the watch rebooted — and then the watch
     * quietly stopped scanning for the sensor it was supposed to own, with
     * nothing on either screen saying so.
     */
    /** The persisted user intent: has this watch been told to take the sensor. */
    @JvmStatic
    fun isDirectRequested(): Boolean {
        if (!Applic.isWearable) return false
        WearDirectSet.watchSnapshot()?.let { return WearDirectSet.watchActivated(it) }
        if (directRequested) return true
        return runCatching {
            Applic.app?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                ?.getBoolean(KEY_DIRECT_REQUESTED, false)
        }.getOrNull() ?: false
    }

    @JvmStatic
    fun restoreOnStart() {
        if (!Applic.isWearable) return
        if (WearDirectSet.watchSnapshot() != null) {
            WearDirectSet.watchNode()?.let { WearDirectSet.onPeerAvailable(it) }
            AutoSensorSwitch.keepWatchRadioArmed("restore direct set")
            SensorOwnershipRuntime.onDirectRouteChangedSet()
            return
        }
        val wanted = runCatching {
            Applic.app?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                ?.getBoolean(KEY_DIRECT_REQUESTED, false)
        }.getOrNull() ?: false
        // A return remains pending across reboot even though direct is disabled.
        currentRoute()?.first?.let { node ->
            if (MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) onRoutePeerAvailable(node)
        }
        if (!wanted) return
        Log.i(LOG_ID, "restoring direct sensor mode after restart")
        setDirectRequested(true)
        val context = MainActivity.thisone ?: Applic.app ?: return
        runCatching { Applic.setbluetooth(context, true) }
            .onFailure { Log.stack(LOG_ID, "restoreOnStart setbluetooth", it) }
    }

    private fun publishState() {
        MessageSender.sendSensorClaimStatus()
        MessageSender.sendnetinfo()
        syncHeartbeat()
    }

    /** Runs only while this watch holds the sensor. */
    private fun syncHeartbeat() {
        synchronized(this) {
            val wanted = state == WearSensorClaimState.CONNECTED
            if (!wanted) {
                heartbeat?.cancel(false)
                heartbeat = null
                return
            }
            if (heartbeat != null) return
            heartbeat = runCatching {
                executor.scheduleWithFixedDelay(
                    ::publishOwnershipHeartbeat,
                    OWNERSHIP_HEARTBEAT_MS,
                    OWNERSHIP_HEARTBEAT_MS,
                    TimeUnit.MILLISECONDS,
                )
            }.getOrNull()
        }
    }

    private fun publishOwnershipHeartbeat() {
        if (state != WearSensorClaimState.CONNECTED) {
            syncHeartbeat()
            return
        }
        runCatching { MessageSender.sendSensorClaimStatus() }
    }
}
