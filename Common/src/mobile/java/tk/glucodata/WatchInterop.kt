package tk.glucodata

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.View
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.nums.AllData
import tk.glucodata.nums.AllDataAccess
import java.util.concurrent.TimeUnit

object WatchInterop {
    data class WearSyncStatus(
        val lastServedMs: Long,
        val lastChunkCount: Long,
        val lastNetInfoExchangeMs: Long
    )
    data class WearNodeInfo(
        val id: String,
        val displayName: String,
        val isGalaxy: Boolean,
        val directSensorMode: Int,
        val claimState: WearSensorClaimState?,
        val watchNumsMode: Int,
        val appReachable: Boolean,
        /** What the user asked for, which the watch may not have honoured yet. */
        val directRequested: Boolean = false,
        val enterRequested: Boolean = false,
        val directFallbackOnPhone: Boolean = false,
    ) {
        /** True while the request is outstanding: asked for, not yet claimed. */
        val directPending: Boolean
            get() = directRequested && !directFallbackOnPhone && claimState != WearSensorClaimState.CONNECTED
    }

    // A view-only, short-lived snapshot for navigation continuity. A screen
    // using it must still read reachability before enabling transport actions.
    internal data class WearNodesPreview(val nodes: List<WearNodeInfo>, val observedAtMs: Long) {
        fun recent(nowMs: Long): List<WearNodeInfo>? =
            nodes.takeIf { nowMs - observedAtMs in 0L..15_000L }
    }

    @Volatile private var wearNodesPreview: WearNodesPreview? = null

    internal fun recentWearNodes(): List<WearNodeInfo>? =
        wearNodesPreview?.recent(android.os.SystemClock.elapsedRealtime())

    data class GarminSnapshot(
        val sdkReady: Boolean,
        val registered: Boolean,
        val sendEnabled: Boolean,
        val waitingQueue: Boolean,
        val sendTimeMs: Long,
        val receivedTimeMs: Long,
        val sendStatus: String
    )

    @JvmStatic
    fun isGooglePlayServicesAvailable(): Boolean = GoogleServices.isPlayServicesAvailable(Applic.app)

    @JvmStatic
    fun isWearOsEnabled(): Boolean = Applic.useWearos()

    @JvmStatic
    fun setWearOsEnabled(enabled: Boolean): Boolean {
        wearNodesPreview = null
        val app = Applic.app ?: return false
        return try {
            val pm = app.packageManager
            val receiver = ComponentName(app, MessageReceiver::class.java)
            val revokedRoutes = if (enabled) {
                emptyList()
            } else {
                MessageSender.withdrawHistoryRepairCapability()
                // Send the stop while the transport is still allowed. Disabling
                // the component first used to strand the watch on sensor BLE.
                WearRoutingRequest.revokeAllDirectSensors().also { routes ->
                    routes.forEach { route -> MessageSender.sendDirectSensorStop(route.nodeId) }
                }
            }
            val targetState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            pm.setComponentEnabledSetting(receiver, targetState, PackageManager.DONT_KILL_APP)
            // Tell the transport straight away: the component state it would
            // otherwise read back is cached, and until this call the phone kept
            // streaming after the user switched the companion off.
            MessageSender.onCompanionEnabledChanged(enabled)
            if (enabled) {
                MessageSender.initwearos(app)
                MessageSender.getMessageSender()?.finddevices()
                Natives.networkpresent()
            } else if (revokedRoutes.isNotEmpty()) {
                // Direct routing had turned local collection off. Restore it as
                // part of the same user action that disabled the companion.
                Applic.setbluetooth(app, true)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun refreshWearNodes() {
        getWearMessageSender()?.finddevices()
    }

    @JvmStatic
    fun getWearSyncStatus(): WearSyncStatus {
        val serve = WearSync2.serveStatus()
        return WearSyncStatus(
            lastServedMs = serve.lastServedMs,
            lastChunkCount = serve.lastChunkCount,
            lastNetInfoExchangeMs = MessageSender.lastNetInfoExchangeMs()
        )
    }

    internal suspend fun installedWatchBuild(nodeId: String) = getWearMessageSender()?.watchBuildInfo(nodeId)

    internal suspend fun verifiedAdbPin(nodeId: String, endpoint: java.net.InetSocketAddress): String? =
        getWearMessageSender()?.watchAdbPin(nodeId, endpoint)

    internal suspend fun receipts(nodeId: String) = getWearMessageSender()?.watchReceipts(nodeId)

    @JvmStatic
    fun syncWearNow(nodeId: String): Boolean {
        if (!isWearOsEnabled() || getWearMessageSender() == null) return false
        WearPrefsSync.pushTo(nodeId)
        WearToggleSync.pushTo(nodeId)
        WearAlertConfigSync.pushTo(nodeId)
        WearAlertSync.pushTo(nodeId)
        GlucoseColorSync.pushTo(nodeId)
        WearSync2.serveAll()
        MessageSender.sendnetinfo()
        return true
    }

    internal suspend fun getWearNodes(selectedId: String?): List<WearNodeInfo> {
        // This screen reports reachability. The sender cache can outlive a
        // disconnect, and a missing capability does not prove an uninstall.
        val appNodes = getWearNodesWithApp()
        val nodesById = LinkedHashMap<String, Node>()
        getConnectedWearNodes().forEach { node -> nodesById[node.id] = node }
        appNodes.forEach { node -> nodesById[node.id] = node }
        val appNodeIds = reachableApps(nodesById.keys, appNodes.mapTo(HashSet()) { it.id }, selectedId, ::receipts)

        val nodes = nodesById.values.map { node ->
            val id = node.id
            val appReachable = id in appNodeIds
            WearNodeInfo(
                id = id,
                displayName = node.displayName ?: id,
                isGalaxy = MessageSender.isGalaxy(node),
                directSensorMode = if (appReachable) try { Natives.directsensorwatch(id) } catch (_: Throwable) { -1 } else -1,
                claimState = WearSensorClaimStatus.remoteState(id),
                watchNumsMode = if (appReachable) try { Natives.hasWatchNums(id) } catch (_: Throwable) { -1 } else -1,
                appReachable = appReachable,
                directRequested = WearRoutingRequest.directRequested(id),
                enterRequested = WearRoutingRequest.enterRequested(id),
                directFallbackOnPhone = SensorOwnershipRuntime.directFallbackOnPhone(id),
            )
        }
        currentCoroutineContext().ensureActive()
        wearNodesPreview = WearNodesPreview(nodes, android.os.SystemClock.elapsedRealtime())
        return nodes
    }

    // Play Services can take time to publish a new app's capability. Only
    // a fresh reply from this exact node can fill the gap for this refresh.
    internal suspend fun reachableApps(
        connected: Set<String>,
        advertised: Set<String>,
        selectedId: String?,
        request: suspend (String) -> WearReceipts.Status?,
    ): Set<String> {
        val id = selectedId ?: connected.singleOrNull() ?: return advertised
        if (id !in connected || id in advertised) return advertised
        val reply = try {
            withTimeoutOrNull(2_000) { request(id) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        return if (reply == null) advertised else advertised + id
    }

    private fun getConnectedWearNodes(): List<Node> {
        val app = Applic.app ?: return emptyList()
        if (!GoogleServices.isPlayServicesAvailable(app)) return emptyList()
        return try {
            Tasks.await(Wearable.getNodeClient(app).connectedNodes, 2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun getWearNodesWithApp(): List<Node> {
        val app = Applic.app ?: return emptyList()
        if (!GoogleServices.isPlayServicesAvailable(app)) return emptyList()
        return try {
            Tasks.await(
                Wearable.getCapabilityClient(app).getCapability(Applic.JUGGLUCOIDENT, CapabilityClient.FILTER_REACHABLE),
                2,
                TimeUnit.SECONDS
            ).nodes.toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun getWearMessageSender(): MessageSender? {
        MessageSender.getMessageSender()?.let { return it }
        val app = Applic.app ?: return null
        if (!isWearOsEnabled()) return null
        MessageSender.initwearos(app)
        return MessageSender.getMessageSender()
    }

    @JvmStatic
    @JvmOverloads
    fun applyWearNodeRouting(nodeId: String, isGalaxy: Boolean, directOnWatch: Boolean, enterOnWatch: Boolean, setupTarget: String? = null): Boolean {
        val netInfo = try {
            Natives.getmynetinfo(
                nodeId,
                true,
                // This is only a request. Keep the phone streaming until the
                // watch later proves local BLE ownership with watchsensor=1.
                -1,
                isGalaxy,
                if (enterOnWatch) 1 else -1
            )
        } catch (_: Throwable) {
            null
        } ?: return false

        val sender = getWearMessageSender() ?: return false
        return try {
            val changed = directOnWatch != WearRoutingRequest.directRequested(nodeId)
            val target = if (changed && directOnWatch) setupTarget ?: SensorIdentity.resolveMainSensor() else WearRoutingRequest.assignedSensor(nodeId)
            // An incoming claim/netinfo can beat the send Task's return. Persist
            // the authoritative route before sending either message.
            val command = WearRoutingRequest.record(nodeId, directOnWatch, enterOnWatch, target)
            if (changed && command == null) return false
            sender.sendnetinfo(nodeId, netInfo)
            val delivered = if (changed && command != null) {
                sender.sendDirectRoute(nodeId, command).also { WearRoutingRequest.scheduleRetry(nodeId) }
            } else true
            if (changed) {
                if (directOnWatch) SensorOwnershipRuntime.onDirectRouteChanged()
                else SensorOwnershipRuntime.requestPhoneOwnership(target)
            }
            // Keep phone BLE alive during handoff. The watch will claim ownership
            // in its own netinfo only after a connected driver accepts a reading;
            // that existing protocol response then disables phone BLE. Turning
            // direct mode off can safely resume phone BLE immediately.
            if (changed && !directOnWatch) {
                val context = MainActivity.thisone ?: Applic.app ?: return false
                Applic.setbluetooth(context, true)
            }
            delivered
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Turns automatic sensor switching on or off and gives the watch what it
     * needs to act on it.
     *
     * The watch can only take a sensor it knows about, so enabling this sends
     * the same managed-sensor payload a direct handover sends — the record, its
     * auth material and its view mode. Unlike a handover it assigns nothing: the
     * phone keeps reading, and [SensorOwnershipRuntime] decides who reads next.
     */
    @JvmStatic
    fun setAutoSensorSwitch(nodeId: String, enabled: Boolean): Boolean {
        AutoSensorSwitch.setEnabled(enabled)
        val sender = getWearMessageSender() ?: return false
        if (enabled) {
            val context = Applic.app ?: MainActivity.thisone ?: return false
            val selected = SensorIdentity.resolveMainSensor()
            if (selected != null) {
                val payload = ManagedSensorHandoff.forSelectedSensor(context, selected)
                if (!sender.sendSensorHandoff(nodeId, payload)) {
                    // Retry at the next handshake; still mirror the setting.
                    WearToggleSync.push()
                    return false
                }
                AutoSensorSwitch.recordProvisioned(nodeId, selected)
            }
            AutoSensorSwitch.provisionIfNeeded(nodeId)
        }
        WearToggleSync.push()
        return true
    }

    @JvmStatic
    fun applyStandaloneSensorMode(nodeId: String, isGalaxy: Boolean, directOnWatch: Boolean, enterOnWatch: Boolean): Boolean {
        val sender = getWearMessageSender() ?: return false
        val selected = if (directOnWatch) {
            (if (WearRoutingRequest.directRequested(nodeId)) WearRoutingRequest.assignedSensor(nodeId)
             else SensorIdentity.resolveMainSensor()) ?: return false
        } else null
        if (selected != null) {
            val context = Applic.app ?: MainActivity.thisone ?: return false
            val payload = ManagedSensorHandoff.forSelectedSensor(context, selected)
            if (!sender.sendSensorHandoff(nodeId, payload)) return false
        }
        return applyWearNodeRouting(nodeId, isGalaxy, directOnWatch, enterOnWatch, selected)
    }

    /** Revoke this sensor's watch route and reconnect it on the phone. */
    @JvmStatic
    fun returnSensorToPhone(serial: String): Boolean {
        val app = Applic.app ?: return false
        return try {
            val routes = WearRoutingRequest.revokeSensor(serial)
            routes.forEach { route -> MessageSender.sendDirectSensorStop(route.nodeId) }
            val auto = AutoSensorSwitch.isEnabled()
            SensorOwnershipRuntime.requestPhoneOwnership(serial, preferTemporarily = auto)
            if (!Natives.getusebluetooth() || SensorBluetooth.blueone?.bluetoothStarted != true)
                Applic.setbluetooth(app, true)
            if (auto) WearAutoReturn.request(serial, routes.map { it.nodeId }.toSet())
            true
        } catch (th: Throwable) {
            Log.stack("WatchInterop", "returnSensorToPhone($serial)", th)
            false
        }
    }

    @JvmStatic
    fun applyWearDefaults(nodeId: String, isGalaxy: Boolean): Boolean {
        val sender = getWearMessageSender() ?: return false
        val node: Node = sender.nodes?.firstOrNull { it.id == nodeId }
            ?: getWearNodesWithApp().firstOrNull { it.id == nodeId }
            ?: getConnectedWearNodes().firstOrNull { it.id == nodeId }
            ?: return false
        return try {
            sender.toDefaults(node)
            Natives.setWearosdefaults(nodeId, isGalaxy)
            MessageSender.sendDirectSensorStop(nodeId)
            val context = MainActivity.thisone ?: Applic.app ?: return false
            Applic.setbluetooth(context, true)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun startWearApp(nodeId: String, isGalaxy: Boolean): Boolean {
        val sender = getWearMessageSender() ?: return false
        return try {
            Natives.resetbylabel(nodeId, isGalaxy)
            sender.startWearOSActivity(nodeId)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * The phone's numbers hub as its concrete class. Applic.numdata is a NumberDataHub now,
     * because shared code holds it in a field; this file is phone-only and reads phone-only
     * state the interface does not describe, so it casts once here rather than widening the
     * interface. Null when the phone's instance is not registered, which every caller here
     * already handles.
     */
    private fun allData(): AllData? = AllDataAccess.phone()

    /** Cached status of the selected Garmin device, not just the bridge toggle. */
    internal fun connectedGarminWatchName(): String? {
        val data = allData() ?: return null
        return runCatching {
            if (!data.sdkready() || !data.usewatch) return@runCatching null
            val device = data.devices?.getOrNull(data.devused) ?: return@runCatching null
            if (device.status != com.garmin.android.connectiq.IQDevice.IQDeviceStatus.CONNECTED) return@runCatching null
            device.friendlyName?.takeIf { it.isNotBlank() } ?: "Garmin Connect IQ"
        }.getOrNull()
    }

    @JvmStatic
    fun getGarminSnapshot(): GarminSnapshot {
        // The concrete class, not the NumberDataHub: this reads phone-only state the
        // interface does not describe (sdkready, reinit, sync, nextmessage, ...), and the
        // snapshot is written defensively anyway -- a null here is a handled state, which
        // is why the cast is safe and the interface stays the size shared code needs.
        val data: AllData? = allData()
        if (data == null) {
            return GarminSnapshot(
                sdkReady = false,
                registered = false,
                sendEnabled = false,
                waitingQueue = false,
                sendTimeMs = 0L,
                receivedTimeMs = 0L,
                sendStatus = "N/A"
            )
        }
        return GarminSnapshot(
            sdkReady = try { data.sdkready() } catch (_: Throwable) { false },
            registered = try { data.usewatch } catch (_: Throwable) { false },
            sendEnabled = try { data.sendtowatch } catch (_: Throwable) { false },
            waitingQueue = try { data.waiting() } catch (_: Throwable) { false },
            sendTimeMs = try { data.sendtime } catch (_: Throwable) { 0L },
            receivedTimeMs = try { data.receivedmessage } catch (_: Throwable) { 0L },
            sendStatus = try { data.sendstatus?.name ?: "N/A" } catch (_: Throwable) { "N/A" }
        )
    }

    @JvmStatic
    fun reinitGarmin(): Boolean {
        val app = Applic.app ?: return false
        val data = allData() ?: return false
        return try {
            data.reinit(MainActivity.thisone ?: app)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun syncGarmin(): Boolean {
        val data = allData() ?: return false
        return try {
            data.sync()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun sendGarminQueueNext(): Boolean {
        val data = allData() ?: return false
        return try {
            data.nextmessage()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun isKerfstokEnabled(): Boolean = Natives.getusegarmin()

    @JvmStatic
    fun setKerfstokEnabled(context: Context, enabled: Boolean): Boolean {
        val app = Applic.app ?: return false
        val wasEnabled = try { Natives.getusegarmin() } catch (_: Throwable) { false }
        return try {
            Natives.setusegarmin(enabled)
            val data = allData()
            if (enabled && !wasEnabled) {
                data?.reinit(context)
            } else if (!enabled && wasEnabled) {
                Natives.sethasgarmin(false)
                data?.stop()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun isKerfstokDarkMode(): Boolean = Natives.getkerfstokblack()

    @JvmStatic
    fun setKerfstokDarkMode(enabled: Boolean) {
        Natives.setkerfstokblack(enabled)
        try { allData()?.setcolor(enabled) } catch (_: Throwable) {}
    }

    @JvmStatic
    fun openKerfstokStore(context: Context): Boolean {
        val url = "https://apps.garmin.com/en-US/apps/b6348ccc-86d8-4780-8013-d9e19fed5260"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun importCertificateFile(context: Context, uri: Uri, outputFileName: String): String? {
        val app = Applic.app ?: context.applicationContext
        val outputFile = app.getFileStreamPath(outputFileName)
        return try {
            var total = 0
            app.contentResolver.openInputStream(uri)?.use { input ->
                app.openFileOutput(outputFileName, Context.MODE_PRIVATE).use { output ->
                    val buffer = ByteArray(2 * 4096)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            } ?: return "Unable to open selected file"
            if (total < 50) {
                outputFile.delete()
                "Selected file is too small"
            } else {
                null
            }
        } catch (t: Throwable) {
            outputFile.delete()
            t.message ?: "Failed to import certificate file"
        }
    }
}
