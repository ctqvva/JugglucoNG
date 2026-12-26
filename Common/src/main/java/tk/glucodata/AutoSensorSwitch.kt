package tk.glucodata

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import tk.glucodata.drivers.ManagedSensorIdentityRegistry

/**
 * "Whichever device can reach the sensor reads it."
 *
 * [SensorOwnershipRuntime] has always been able to arbitrate this: each device
 * announces whether it holds a sensor, and stands down when the other one is the
 * one getting readings. What was missing was the watch ever being in a position
 * to take part. Its Bluetooth is armed only by the phone's explicit "Direct
 * sensor on watch" handover, so until the user performed that handover the watch
 * never scanned, and the arbitration had exactly one candidate.
 *
 * This switch arms the watch without assigning the sensor to it. The watch scans
 * and connects only when the arbitration says the phone is not reading — so the
 * phone keeps the sensor whenever it can reach it, and the watch picks it up
 * when the phone cannot, in either direction and without the user touching
 * anything.
 *
 * It is deliberately independent of the direct-sensor handover: with both on,
 * the watch is the assigned owner and the phone still takes the sensor back the
 * moment the watch stops being reachable, rather than waiting out the peer
 * silence timeout.
 */
object AutoSensorSwitch {
    private const val LOG_ID = "AutoSensorSwitch"
    private const val PREFS = "tk.glucodata_preferences"

    /** Phone-owned; mirrored to the watch by [WearToggleSync]. */
    const val PREF_KEY = "wear_auto_sensor_switch"

    /** [WearToggleSync] scope-`p` id for the mirrored copy. */
    const val TOGGLE_ID = "autoswitch"

    @JvmStatic
    fun isEnabled(): Boolean = runCatching {
        Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.getBoolean(PREF_KEY, false)
    }.getOrNull() ?: false

    /** An explicit off decision supersedes automatic (not explicit Direct) claims, including
     * a claim cached before the companion disappeared. Absence of the preference preserves
     * compatibility with old implicit/standalone routing. */
    internal fun explicitlyDisabled(): Boolean = runCatching {
        val prefs = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs?.contains(PREF_KEY) == true && !prefs.getBoolean(PREF_KEY, false)
    }.getOrDefault(false)

    /**
     * Writes the setting on this device and brings its radio into line.
     *
     * Called on the phone when the user flips the switch, and on the watch when
     * the mirrored value arrives.
     */
    @JvmStatic
    fun setEnabled(enabled: Boolean) {
        val changed = isEnabled() != enabled
        runCatching {
            Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                ?.edit()
                ?.putBoolean(PREF_KEY, enabled)
                ?.apply()
        }.onFailure { Log.stack(LOG_ID, "persist($enabled)", it) }
        if (!Applic.isWearable && changed) {
            // Cancel our own standby transaction, never an explicit Direct one.
            synchronized(WearRoutingRequest) {
                WearDirectSetup.cancelStandby()
                scheduledNodes.clear()
                failedAt.clear()
                if (enabled) {
                    // Fresh explicit enable re-prepares every eligible lane, even
                    // if Auto was switched off less than an hour ago.
                    Applic.app?.getSharedPreferences(PROVISION_PREFS, Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
                }
            }
        }
        Log.i(LOG_ID, "automatic sensor switching $enabled")
        applyRadioState(enabled)
        SensorOwnershipRuntime.onAutoSwitchChanged()
        UiRefreshBus.requestStatusRefresh()
    }

    /**
     * Re-arms the watch after the app restarts, next to
     * [WearSensorClaim.restoreOnStart]. Without this the setting survives but
     * the scanning it enables does not, which is the failure mode direct mode
     * already had: the switch reads "on" and nothing is listening.
     */
    @JvmStatic
    fun restoreOnStart() {
        if (!Applic.isWearable || !isEnabled()) return
        Log.i(LOG_ID, "re-arming automatic sensor switching after restart")
        applyRadioState(true)
    }

    /**
     * Watch: bring the radio back if something below this setting turned it off.
     *
     * Native netinfo writes `nobluetooth=true` on the watch at every handshake in
     * which the phone says it is reading the sensor (watch/netinfo.cpp,
     * setmynetinfo). The `/bluetooth` guard in MessageReceiver never sees that
     * write. Under automatic switching it is exactly wrong: the next
     * `updateDevices` then tears the watch's drivers down, and when the phone
     * later loses the sensor the watch has nothing left to take it with. The
     * switch still reads "on" on both screens.
     *
     * Only acts on a disarmed radio, so a healthy one is never restarted.
     */
    @JvmStatic
    fun keepWatchRadioArmed(reason: String) {
        if (!Applic.isWearable || (!isEnabled() && !WearSensorClaim.isDirectRequested())) return
        if (runCatching { Natives.getusebluetooth() }.getOrDefault(true) && SensorBluetooth.blueone?.bluetoothStarted == true) return
        Log.i(LOG_ID, "re-arming watch Bluetooth for sensor routing ($reason)")
        if (SensorBluetooth.blueone?.bluetoothStarted == true) {
            // Drivers still running: restoring the flag is all that is needed,
            // and a full start would kick every connection.
            runCatching { Natives.setusebluetooth(true) }
                .onFailure { Log.stack(LOG_ID, "setusebluetooth(true)", it) }
        } else {
            // Torn down, or only the records-only holder updateDevices builds
            // while Bluetooth is off: that one never scans, so start properly.
            applyRadioState(true)
        }
    }

    private const val PROVISION_PREFS = "wear_auto_switch_provisioned"
    /** Time between successful refreshes. Missing/negative application
     * receipts are not refresh successes; retry promptly on the next sync. */
    private const val PROVISION_REFRESH_MS = 60L * 60L * 1000L
    private const val FAILURE_RETRY_MS = 30_000L
    private val scheduledNodes = ConcurrentHashMap<String, Any>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val provisionExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "AutoSensorSwitchSetup").apply { isDaemon = true }
    }

    /** Revalidate a known watch's setup once at actual discovery/reunion, not
     * on every protocol or sync handshake. The watch may have been reset or
     * replaced while unreachable. Wait for the new capability response. */
    internal fun onPeerReachable(nodeId: String) {
        if (Applic.isWearable || !isEnabled()) return
        synchronized(WearRoutingRequest) {
            WearDirectSetup.cancelStandby(nodeId)
            scheduledNodes.remove(nodeId)
            val prefixes = listOf(cachePrefix(nodeId, true), cachePrefix(nodeId, false))
            val prefs = Applic.app?.getSharedPreferences(PROVISION_PREFS, Context.MODE_PRIVATE)
            if (prefs != null) prefs.edit().apply {
                prefs.all.keys.filter { key -> prefixes.any { key.startsWith(it) } }.forEach { remove(it) }
            }.apply()
            failedAt.keys.removeAll { key -> prefixes.any { key.startsWith(it) } }
            failedAt.remove("capability.$nodeId")
        }
    }

    @JvmStatic
    fun provisionIfNeeded(nodeId: String?) {
        if (Applic.isWearable || nodeId.isNullOrBlank() || !isEnabled()) return
        enqueueProvision(nodeId, mayRun = { retry ->
            isEnabled() && MessageSender.outgoingAllowed() && !WearRoutingRequest.directRequested(nodeId) &&
                (!retry || MessageSender.getMessageSender()?.nodes.orEmpty().any { it.id == nodeId })
        }, run = {
            runCatching { provisionNow(nodeId) }.onFailure { Log.stack(LOG_ID, "provision $nodeId", it) }.getOrDefault(false)
        }, schedule = { job, delayMs ->
            provisionExecutor.schedule(job, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        })
    }

    /** At most two failure-only, coalesced attempts after a normal sync. No
     * additional wake when setup is ready, Direct takes precedence or the peer
     * leaves; ordinary sync/reconnect remains the long-term retry trigger. */
    internal fun enqueueProvision(nodeId: String, mayRun: (Boolean) -> Boolean,
                                  run: () -> Boolean, schedule: (Runnable, Long) -> Unit,
                                  attempt: Int = 0) {
        val ticket = Any()
        if (scheduledNodes.putIfAbsent(nodeId, ticket) != null) return
        try {
            schedule(Runnable {
                val retry: Boolean
                val stillCurrent: Boolean
                try {
                    retry = scheduledNodes[nodeId] === ticket && mayRun(attempt > 0) && run()
                } finally { stillCurrent = scheduledNodes.remove(nodeId, ticket) }
                if (stillCurrent && retry && attempt < 2 && mayRun(true))
                    enqueueProvision(nodeId, mayRun, run, schedule, attempt + 1)
            }, if (attempt == 0) 0L else FAILURE_RETRY_MS)
        } catch (th: Throwable) {
            scheduledNodes.remove(nodeId, ticket)
            throw th
        }
    }

    internal data class ProvisionLane(val sensor: String, val managed: Boolean, val dexcom: Boolean,
                                      val phoneReads: Boolean, val peerReads: Boolean, val stoodDown: Boolean = false)

    /** Testable boundary at the real Data Layer setup transaction, not at a
     * synthetic ownership report. */
    internal interface ProvisionTransport {
        fun capability(): Boolean?
        fun requestCapability() {}
        fun send(payload: ByteArray): Boolean
        fun prepare(request: WearDirectSetup.Pending, payload: ByteArray): Boolean
    }

    internal fun eligibleProvisionLanes(context: Context): List<ProvisionLane> {
        // Same physical acquisition roster used by Direct: the selected
        // display sensor is not the eligibility criterion for a BLE lane.
        val ids = WearDirectSet.eligibleLanes()
        val persisted = ManagedSensorIdentityRegistry.persistedSensorIds(context)
        return ids.map { id -> ProvisionLane(id,
            persisted.any { SensorIdentity.matches(it, id) }, DexcomWatchSetup.canSendToWatch(id),
            SensorOwnershipRuntime.readsLocally(id), SensorOwnershipRuntime.peerReportsOwning(id),
            SensorOwnershipRuntime.hasStoodDown(id)) }
    }

    private fun provisionNow(nodeId: String): Boolean {
        val context = Applic.app ?: return false
        val main = SensorIdentity.resolveMainSensor()
        fun lanes() = eligibleProvisionLanes(context)
        val sender = MessageSender.getMessageSender() ?: return false
        return provisionNow(context, nodeId, main, ::lanes, object : ProvisionTransport {
            override fun capability() = WearProtocol.directSetupCapability(nodeId)
            override fun requestCapability() = MessageSender.requestProtocol(nodeId)
            override fun send(payload: ByteArray) = sender.sendSensorHandoff(nodeId, payload, timeoutSeconds = 5L)
            override fun prepare(request: WearDirectSetup.Pending, payload: ByteArray) =
                WearDirectSetup.awaitApplication(sender, request, payload, allowNativeLegacy = false,
                    canContinue = { isEnabled() && !WearRoutingRequest.directRequested(nodeId) &&
                        lanes().any { SensorIdentity.matches(it.sensor, request.ticket.sensor) && canSource(it) } })
        })
    }

    internal fun provisionNow(context: Context, nodeId: String, main: String?,
                              lanes: () -> List<ProvisionLane>, transport: ProvisionTransport,
                              nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isEnabled() || WearRoutingRequest.directRequested(nodeId) || lanes().none(::canSource)) return false
        val capability = transport.capability()
        if (capability == null) {
            // Silence cannot distinguish an old peer from a current one.
            // Let the handshake discover support before choosing the wire.
            if (retryDue("capability.$nodeId", nowMs)) {
                failedAt["capability.$nodeId"] = nowMs
                transport.requestCapability()
            }
            return true
        }
        failedAt.remove("capability.$nodeId")
        failedAt.entries.removeAll { nowMs - it.value !in 0L..PROVISION_REFRESH_MS }
        val prefs = context.getSharedPreferences(PROVISION_PREFS, Context.MODE_PRIVATE)
        fun stillEligible(sensor: String): Boolean = isEnabled() && !WearRoutingRequest.directRequested(nodeId) &&
            transport.capability() == capability && lanes().any { SensorIdentity.matches(it.sensor, sensor) && canSource(it) }
        var needsRetry = false
        for (candidate in lanes()) {
            if (!canSource(candidate) || !stillEligible(candidate.sensor)) continue
            val sensor = SensorIdentity.canonicalSensorId(candidate.sensor) ?: continue
            val isMain = main != null && SensorIdentity.matches(sensor, main)
            // Old watches have no scoped-application receipt. Preserve their
            // historical setup format: v1 primary (including Dexcom), managed
            // v2 standby for other lanes. No unscoped secondary Dexcom import.
            if (!capability && !isMain && !candidate.managed) continue
            val key = cachePrefix(nodeId, capability) + sensor
            val lastAt = prefs.getLong(key, 0L)
            if (lastAt > 0L && (!candidate.phoneReads || nowMs - lastAt in 0 until PROVISION_REFRESH_MS)) continue
            if (!retryDue(key, nowMs)) {
                needsRetry = true
                continue
            }
            // Existing strict transaction is only setup. The actual Direct
            // route has its own intent, exact lane set, epoch and activation.
            // Auto neither writes that intent nor cancels somebody else's work.
            val request = WearDirectSetup.tryBeginStandby(nodeId, sensor) ?: continue
            try {
                if (!stillEligible(sensor)) continue
                val success = runCatching {
                    val payload = if (capability || isMain)
                        ManagedSensorHandoff.forSelectedSensor(context, sensor, refresh = lastAt > 0L)
                    else ManagedSensorHandoff.createStandbyPayload(context, sensor)
                    if (capability) transport.prepare(request, payload) else transport.send(payload)
                }.onFailure { Log.stack(LOG_ID, "standby setup", it) }.getOrDefault(false)
                // After a receipt, recheck cancellation and current roster.
                // A late response cannot mark a disabled/superseded setup ready.
                synchronized(WearRoutingRequest) {
                    if (!WearDirectSetup.current(request) || !stillEligible(sensor)) return@synchronized
                    if (success) {
                        prefs.edit().putLong(key, nowMs).apply()
                        failedAt.remove(key)
                    } else {
                        failedAt[key] = nowMs
                        needsRetry = true
                    }
                }
            } finally { WearDirectSetup.finish(request) }
        }
        return needsRetry
    }

    /** Source an initial setup from the phone's eligible lane, including
     * warm-up; never overwrite a sensor this phone released to its peer. */
    private fun canSource(lane: ProvisionLane): Boolean = SensorIdentity.isUsableSensorId(lane.sensor) &&
        (lane.managed || lane.dexcom) && !lane.peerReads && !lane.stoodDown

    /** Length-prefix the opaque node ID: invalidating a reconnect must not
     * erase another node merely because its ID shares a textual prefix. */
    private fun cachePrefix(nodeId: String, verified: Boolean): String =
        "${if (verified) "applied" else "legacySent"}.${nodeId.length}:$nodeId."

    private fun retryDue(key: String, nowMs: Long): Boolean =
        failedAt[key]?.let { nowMs - it !in 0 until FAILURE_RETRY_MS } ?: true

    /**
     * Arming is watch-only. The phone's Bluetooth is driven by its own sensors
     * and by the handover protocol, and must not be switched off here: turning
     * this setting off means "stop taking the sensor automatically", not "stop
     * reading the sensors you own".
     */
    private fun applyRadioState(enabled: Boolean) {
        if (!Applic.isWearable) return
        // A watch that is the assigned direct owner keeps scanning regardless;
        // WearSensorClaim owns that case and must not be undone here.
        if (!enabled && WearSensorClaim.isDirectRequested()) return
        val context = MainActivity.thisone ?: Applic.app ?: return
        runCatching { Applic.setbluetooth(context, enabled) }
            .onFailure { Log.stack(LOG_ID, "setbluetooth($enabled)", it) }
    }
}
