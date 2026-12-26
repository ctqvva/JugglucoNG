/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Jan 27 15:31:05 CET 2023                                                 */

package tk.glucodata

//import androidx.activity.Context
//import androidx.lifecycle.Lifecycle
//import androidx.lifecycle.lifecycleScope
import android.content.Context
import androidx.annotation.Keep
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import tk.glucodata.Applic.JUGGLUCOIDENT;
import tk.glucodata.Applic.isWearable
import tk.glucodata.Log.doLog
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

//import tk.glucodata.Applic.messagesender

class MessageSender(val activity: Context):CapabilityClient.OnCapabilityChangedListener {
    private val messageClient by lazy { Wearable.getMessageClient(activity) }
    internal suspend fun requestForecast(nodeId: String, data: ByteArray): ByteArray =
        messageClient.sendRequest(nodeId, tk.glucodata.data.prediction.WearForecast.PATH, data).await()

    internal suspend fun watchReceipts(nodeId: String): WearReceipts.Status? {
        if (isWearable || !outgoingAllowed()) return null
        return WearReceipts.decode(messageClient.sendRequest(nodeId, WearReceipts.PATH, byteArrayOf()).await())
    }

    internal suspend fun watchBuildInfo(nodeId: String): WearBuildInfo? {
        if (isWearable || !outgoingAllowed()) return null
        return WearBuildInfo.decode(messageClient.sendRequest(nodeId, WearReceipts.PATH, WearBuildInfo.request()).await())
    }

    internal suspend fun watchAdbPin(nodeId: String, endpoint: java.net.InetSocketAddress): String? {
        if (isWearable || !outgoingAllowed()) return null
        val request = WearAdbPeerProof.request(endpoint) ?: return null
        return try {
            WearAdbPeerProof.decodePin(messageClient.sendRequest(nodeId, WearReceipts.PATH, request).await())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    /**
     * A selected journal complication can run before capability discovery finishes.
     * Await discovery directly instead of consuming its request window on a dropped
     * fire-and-forget message. Do not change the normal history/ownership discovery.
     */
    internal suspend fun sendJournalComplicationRequest(data: ByteArray): Boolean {
        if (!isWearable || !outgoingAllowed() || wearableApiUnavailable) return false
        return try {
            withTimeoutOrNull(8_000L) {
                val peers = nodes?.takeIf { it.isNotEmpty() }
                    ?: capabilityClient.getCapability(JUGGLUCOIDENT, CapabilityClient.FILTER_REACHABLE).await().nodes
                for (peer in peers) {
                    try {
                        messageClient.sendMessage(peer.id, WearMessagePath.SYNC2_JOURNAL_REQ.wire, data).await()
                        return@withTimeoutOrNull true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A different reachable phone peer may still accept the request.
                    }
                }
                false
            } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private val capabilityClient by lazy { Wearable.getCapabilityClient(activity) }
    private val nodeClient by lazy { Wearable.getNodeClient(activity) }
    public val localnodeall by lazy { Tasks.await(nodeClient.localNode) }
    public val localnode by lazy { localnodeall.id }
    public val galaxywatch by lazy {
        isGalaxy(localnodeall) }

    @Volatile var nodes: Set<Node>? = null
    // A valid request arrived through Play Services from this app's Wear peer.
    // The capability list may lag first install. This fallback is for history
    // only: do not prime the ownership/hand-off cache from a sync request.
    private val historyPeer = AtomicReference<String?>(null)

    private fun historyTargets(): List<String> =
        historyTargets(nodes.orEmpty().map { it.id }, historyPeer.get())

    private fun sendHistoryTo(nodeId: String, path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
        val sent = nameSendMessageResult(nodeId, path, data, timeoutSeconds)
        if (!sent) historyPeer.compareAndSet(nodeId, null)
        return sent
    }
    private var nexttimes:LongArray?=null

    private fun setnodes(ns:Set<Node>) {
        val previous = nodes
        val wasEmpty = previous?.isEmpty()
        nodes = ns
        val len: Int = nodes?.size ?: 0
        nexttimes = LongArray(len)
        // Discovery is the earliest and most certain word on whether the other
        // device is still there; ownership arbitration reacts to it at once
        // rather than waiting for its next announcement to fail.
        if (wasEmpty != ns.isEmpty()) {
            runCatching { SensorOwnershipRuntime.onPeerReachabilityChanged(!ns.isEmpty()) }
        }
        ns.forEach { WearAlertSync.pushTo(it.id) }
        val previousIds = previous.orEmpty().mapTo(HashSet()) { it.id }
        val reachableIds = ns.mapTo(HashSet()) { it.id }
        if (previousIds != reachableIds) {
            SensorOwnershipRuntime.onOwnershipPeersChanged(previousIds - reachableIds, reachableIds - previousIds)
            if (isWearable) {
                WearSync2.onRepairPeersChanged(reachableIds)
                // Pull from the last local reading on discovery and reconnect,
                // even if the watch activity was already open. The ordinary
                // request also refreshes prefs, toggles and alarm configuration.
                if ((reachableIds - previousIds).isNotEmpty()) WearSync2.requestSync()
            }
            // Negotiate along with discovery traffic, including when the phone
            // re-enables sync and a watch reading locally has no history request.
            for (id in reachableIds - previousIds) {
                if (!isWearable) {
                    WearProtocol.invalidateDirectSetupCapability(id)
                    AutoSensorSwitch.onPeerReachable(id)
                }
                nameSendMessage(id, WearMessagePath.PROTOCOL, WearProtocol.handshake(requestReply = true))
                if (isWearable) WearSensorClaim.onRoutePeerAvailable(id)
                else WearRoutingRequest.onPeerAvailable(id, reconnected = true)
            }
        }
        sendnetinfo();
    }
    public fun nulltimes() {
        nexttimes?.fill(0L)
    }
var nodesbusy=false
suspend fun findWearDevicesWithApp() {
    if (wearableApiUnavailable) {
        Log.d(LOG_ID, "findWearDevicesWithApp skipped: Wearable.API unavailable")
        return
    }
    Log.i(LOG_ID,"start findWearDevicesWithApp nodesbusy=$nodesbusy")
    if(nodesbusy)
        return;
    nodesbusy=true;
    try {
        val capabilityInfo = capabilityClient.getCapability( JUGGLUCOIDENT, CapabilityClient.FILTER_REACHABLE).await()
        setnodes(capabilityInfo.nodes)
        Log.d(LOG_ID, "Capable Nodes: $nodes")
        Natives.isGalaxyWatch(galaxywatch)
    } catch (cancellationException: CancellationException) {
        throw cancellationException
    } catch (th: Throwable) {
        if (th is ApiException && th.statusCode == API_UNAVAILABLE_STATUS) {
            markWearableApiUnavailable("findWearDevicesWithApp", th)
        } else {
            Thread.currentThread().setName("Devices$findIter")
            ++findIter
            Log.stack(LOG_ID, "findDev",th)
        }
    }
    finally {
        Log.i(LOG_ID,"end findWearDevicesWithApp nodesbusy=false")
        nodesbusy=false
    }
    }

public fun finddevices() {
     if (wearableApiUnavailable) {
         Log.w(LOG_ID, "finddevices skipped: Wearable.API unavailable")
         return
     }
     if (!GoogleServices.isPlayServicesAvailable(activity)) {
         Log.w(LOG_ID, "finddevices skipped: Google Play Services unavailable")
         return
     }
     val sender=this
     scope.launch {
      findWearDevicesWithApp()
      }
     try {
         Wearable.getCapabilityClient(activity).addListener(sender, JUGGLUCOIDENT)
     } catch (th: Throwable) {
         if (th is ApiException && th.statusCode == API_UNAVAILABLE_STATUS) {
             markWearableApiUnavailable("addCapabilityListener", th)
         } else {
             Log.stack(LOG_ID, "addCapabilityListener", th)
         }
     }
     }

  init {
      finddevices()
      }

/*
    public fun startActivity() {
    val data=Natives.bytesettings()
      sendmessage(WearMessagePath.START, data)
    } */

public fun startWearOSActivity(nodeName:String) {
    val data=Natives.bytesettings()
    nameSendMessage(nodeName,WearMessagePath.START,data)
    }
public fun toDefaults(node:Node) {
    WearRoutingRequest.clear(node.id)
    val setOff = WearDirectSet.stopPayload(node.id)
    val off = if (setOff == null) WearRoutingRequest.stopCommand(node.id) else null
    val payload = setOff ?: if (off?.direct == false) WearRouteProtocol.encode(off) else byteArrayOf(0)
    nodeSendmessage(node,WearMessagePath.DEFAULTS,payload)
    // Retry the OFF even if the native defaults message does not arrive.
    if (off != null) WearRoutingRequest.scheduleRetry(node.id) else if (setOff != null) WearDirectSet.scheduleRetry(node.id)
    }
/*
private fun startnodedetection(context: Context):String? {
    Wearable.getCapabilityClient(context).addListener( this,JUGGLUCOIDENT )
    val capabilityInfo: CapabilityInfo = Tasks.await(capabilityClient.getCapability( JUGGLUCOIDENT, CapabilityClient.FILTER_REACHABLE))
    return pickBestNodeId(capabilityInfo.nodes)
}
*/
//private var transcriptionNodeId: String? = null

override fun onCapabilityChanged(cap: CapabilityInfo) {
        scope.launch {
            setnodes(cap.nodes)
        }
    }
    private fun sendmessage(messagePath: WearMessagePath,data:ByteArray) {
        val path = messagePath.wire
            if (!outgoingAllowed()) {
                if (doLog) { Log.i(LOG_ID, "sendmessage($messagePath) skipped: companion disabled") }
                return
            }
            try {
        when {
            nodes == null -> {
                Log.d(LOG_ID, "sendmessage nodes=null")
                scope.launch {
                findWearDevicesWithApp()
                }
            }
            nodes?.isEmpty() == true -> {
                Log.d(LOG_ID, "sendmessage nodes.isEmpty")
            }
            else -> {
                    nodes?.map { node ->
                        scope.launch {
                            Log.i(LOG_ID, "sendMessage(${node.id} ${node.displayName}, $path,)")
                            try {
                                messageClient.sendMessage(node.id, path, data)
                            } catch (th: Throwable) {
                                Log.stack(LOG_ID, th);
                            }
                           }
                        }
                    Log.d(LOG_ID, "Starting requests sent successfully")
                }
            }
            } catch (exception: Exception) {
                Log.d(LOG_ID, "Starting activity failed: $exception")
        }
    }
private fun nameSendMessage(name:String, messagePath: WearMessagePath, data:ByteArray) {
        val path = messagePath.wire
    if (!outgoingAllowed()) {
        if (doLog) { Log.i(LOG_ID, "nameSendMessage($messagePath) skipped: companion disabled") }
        return
    }
    scope.launch {
        Log.i(LOG_ID, "start sendNameMessage($name $path,... )")
        try {
            messageClient.sendMessage(name, path, data)
             }
        catch (th: Throwable) { Log.stack(LOG_ID, th); }
        finally{
            Log.i(LOG_ID,"after sendNameMessage($name $path,... )")
            }
        }
    }
private fun nameSendMessageResult(name:String, messagePath: WearMessagePath, data:ByteArray, timeoutSeconds: Long = 60L):Boolean {
        val path = messagePath.wire
        if (!outgoingAllowed()) {
            if (doLog) { Log.i(LOG_ID, "nameSendMessageResult($messagePath) skipped: companion disabled") }
            return false
        }
        try {
//            val len=data.size
//            val timeout:Long= (len / 20L).coerceAtMost(1L)
            val timeout:Long= timeoutSeconds
        val res=Tasks.await(messageClient.sendMessage(name, path, data),timeout,TimeUnit.SECONDS)
        Log.i(LOG_ID,"nameSendMessageResult "+res)
        return true
        }
        catch (th: Throwable) {
                Log.stack(LOG_ID, th)
            return false
        }

    }

private fun nodeSendmessage(node:Node,messagePath: WearMessagePath,data:ByteArray) {
    nameSendMessage(node.id,messagePath,data);
    }

    public fun sendnetinfo(data:ByteArray) {
    sendmessage(WearMessagePath.NETINFO,data);
        }
    public fun sendnetinfo( node:Node,data:ByteArray) {
    nodeSendmessage(node,WearMessagePath.NETINFO,data);
        }
    public fun sendnetinfo( node:String,data:ByteArray) {
        nameSendMessage(node,WearMessagePath.NETINFO,data);
        }
    /** Broadcasts the glucose colour scheme so the watch paints what the phone does. */
    public fun sendGlucoseColors(data:ByteArray) {
        sendmessage(WearMessagePath.GLUCOSE_COLORS,data)
     }
    public fun sendGlucoseColors(nodeName:String,data:ByteArray) {
        nameSendMessage(nodeName,WearMessagePath.GLUCOSE_COLORS,data)
     }
    /** Phone: reports the state of the on/off switches the watch can operate. */
    public fun sendToggleState(data:ByteArray) {
        sendmessage(WearMessagePath.TOGGLES,data)
     }
    public fun sendToggleState(nodeName:String,data:ByteArray) {
        nameSendMessage(nodeName,WearMessagePath.TOGGLES,data)
     }
    /** Phone: mirrors full built-in alert configs (thresholds, sound/delivery, evaluation). */
    public fun sendAlertConfig(data:ByteArray) {
        sendmessage(WearMessagePath.ALERT_CONFIG,data)
     }
    public fun sendAlertConfig(nodeName:String,data:ByteArray) {
        nameSendMessage(nodeName,WearMessagePath.ALERT_CONFIG,data)
     }
    /** Watch: asks the phone to flip a switch. */
    public fun sendToggleCommand(data:ByteArray) {
        sendmessage(WearMessagePath.TOGGLES_SET,data)
     }
    /** Watch: asks the phone for the current state of every switch. */
    public fun requestToggles() {
        sendmessage(WearMessagePath.TOGGLES_REQ, byteArrayOf(1))
     }
    /** Watch: asks the phone to change its sensor selection (primary, or shown/hidden). */
    public fun sendMainSensorCommand(data:ByteArray) {
        sendmessage(WearMessagePath.DISPLAY_PREFS_MAINSENSOR,data)
     }
    /** Watch: asks the phone for the display preferences and colour scheme. */
    public fun requestWearPrefs() {
        sendmessage(WearMessagePath.DISPLAY_PREFS_REQ, byteArrayOf(1))
     }
    /** Broadcasts the mirrored display preferences (smoothing, prediction). */
    public fun sendWearPrefs(data:ByteArray) {
        sendmessage(WearMessagePath.DISPLAY_PREFS,data)
     }
    public fun sendWearPrefs(nodeName:String,data:ByteArray) {
        nameSendMessage(nodeName,WearMessagePath.DISPLAY_PREFS,data)
     }
    public fun sendbluetooth( node:Node,on:Boolean) {
         sendbluetooth( node.id,on);
     }
    public fun sendbluetooth( name:String,on:Boolean) {
        sendbool(WearMessagePath.BLUETOOTH,name,on)
     }
    // Capable peers use one complete, explicitly acknowledged route set.
    internal fun sendDirectSetRoute(name: String, data: ByteArray): Boolean =
        nameSendMessageResult(name, WearMessagePath.BLUETOOTH, data, timeoutSeconds = 5L)
    internal fun sendDirectSetReply(name: String, data: ByteArray): Boolean =
        nameSendMessageResult(name, WearMessagePath.SENSOR_CLAIM_STATUS, data, timeoutSeconds = 5L)
    // Legacy single-sensor peers use a named route (older releases consume byte zero).
    internal fun sendDirectRoute(name: String, command: WearRouteProtocol.Command): Boolean =
        nameSendMessageResult(name, WearMessagePath.BLUETOOTH, WearRouteProtocol.encode(command), timeoutSeconds = 5L)

    internal fun sendAutoReturn(name: String, frame: WearRouteProtocol.AutoReturn): Boolean =
        nameSendMessageResult(name, WearMessagePath.SYNC2_RETURN, WearRouteProtocol.encodeAutoReturn(frame), timeoutSeconds = 5L)

    internal fun sendDirectRouteReply(name: String, reply: WearRouteProtocol.Reply): Boolean =
        nameSendMessageResult(name, WearMessagePath.SENSOR_CLAIM_STATUS,
            WearRouteProtocol.encodeReply(WearSensorClaim.currentStateValue(), reply), timeoutSeconds = 5L)
    @JvmOverloads
    public fun sendSensorHandoff(name:String, data:ByteArray, timeoutSeconds: Long = 60L): Boolean {
        return nameSendMessageResult(name, WearMessagePath.SENSOR_HANDOFF, data, timeoutSeconds = timeoutSeconds)
     }
    private fun sendOnmessages( node:String,on:Boolean) {
        if(doLog) {Log.i(LOG_ID,"sendNameMessageOn($node,$on)");}
        sendbool(WearMessagePath.MESSAGES,node,on)
        }
     /*
    public fun sendbluetooth(on:Boolean) {
    sendbool(WearMessagePath.BLUETOOTH,on)
     }
    public fun sendbool(String messagePath,on:Boolean) {
        val onbyte:Byte=if(on) 1;else 0;
        val onar:ByteArray= byteArrayOf(onbyte)
    sendmessage(messagePath,onar)
     } */
    public fun sendbool( messagePath: WearMessagePath,nodeName:String,on:Boolean) {
        val onbyte:Byte=if(on) 1;else 0;
        val onar:ByteArray= byteArrayOf(onbyte)
       nameSendMessage(nodeName,messagePath,onar)
     }

   public fun     findnodeid(id:String):Int {
       val nods=nodes
       if(nods==null)
           return -1
        val num = nods.size
        var it = 0
        while(true) {
            if (it == num) {
                Log.e(LOG_ID, "Can't find $id")
                return -1;
            }
            var othernode = nods.elementAt(it)
            if (id == othernode.getId()) {
               return it;
            }
            it++
        }
    }

companion object {
    private var findIter=0;
    private const val LOG_ID = "MessageSender"
    private const val API_UNAVAILABLE_STATUS = 17
    private const val WEAR_API_UNAVAILABLE_LOG_INTERVAL_MS = 60_000L
    val scope = CoroutineScope(Dispatchers.IO+SupervisorJob()  )
    private var messagesender: MessageSender? = null
    @Volatile private var wearableApiUnavailable = false
    @Volatile private var wearableApiUnavailableLoggedAt = 0L
    private val lastNetInfoExchangeMs = AtomicLong(0L)

    @JvmStatic
    fun markNetInfoExchanged() {
        lastNetInfoExchangeMs.set(System.currentTimeMillis())
    }

    @JvmStatic
    fun sendSensorClaimStatus() {
        if (!isWearable) return
        messagesender?.sendmessage(WearMessagePath.SENSOR_CLAIM_STATUS, byteArrayOf(WearSensorClaim.currentStateValue().toByte()))
    }

    @JvmStatic
    fun lastNetInfoExchangeMs(): Long = lastNetInfoExchangeMs.get()

    /**
     * Whether discovery currently finds no peer running this app.
     *
     * False when nothing has been discovered yet — an empty answer only counts
     * once a discovery has actually run, otherwise every start would look like
     * the other device had vanished.
     */
    @JvmStatic
    fun peerUnreachable(): Boolean {
        val sender = messagesender ?: return false
        val known = sender.nodes ?: return false
        return known.isEmpty()
    }

    private fun markWearableApiUnavailable(where: String, th: Throwable?) {
        wearableApiUnavailable = true
        messagesender?.nodes = emptySet()
        messagesender?.nexttimes = LongArray(0)
        if (isWearable) WearSync2.onRepairPeersChanged(emptySet())
        val now = System.currentTimeMillis()
        if (now - wearableApiUnavailableLoggedAt >= WEAR_API_UNAVAILABLE_LOG_INTERVAL_MS) {
            val detail = th?.message ?: "API_UNAVAILABLE"
            Log.w(LOG_ID, "$where: Wearable.API unavailable ($detail). Wear transport disabled for this app run.")
            wearableApiUnavailableLoggedAt = now
        }
    }

    @JvmStatic
    fun isWearTransportAvailable(): Boolean = !wearableApiUnavailable

    @Volatile private var companionEnabled: Boolean? = null
    @Volatile private var companionEnabledAt = 0L
    private const val COMPANION_STATE_TTL_MS = 10_000L

    /**
     * Outgoing wear traffic is only allowed while the user has the companion
     * switched on. Disabling it used to turn off the receiver component alone,
     * so the phone kept streaming into a channel the user had closed.
     *
     * The answer is cached: this sits on every send, and the underlying
     * component lookup is a binder round trip.
     */
    @JvmStatic
    fun outgoingAllowed(): Boolean {
        if (isWearable) return true
        val now = System.currentTimeMillis()
        val cached = companionEnabled
        if (cached != null && now - companionEnabledAt < COMPANION_STATE_TTL_MS) return cached
        val fresh = try { Applic.useWearos() } catch (_: Throwable) { false }
        companionEnabled = fresh
        companionEnabledAt = now
        return fresh
    }

    /** Called when the user flips the companion switch, so the gate is instant. */
    @JvmStatic
    fun onCompanionEnabledChanged(enabled: Boolean) {
        companionEnabled = enabled
        companionEnabledAt = System.currentTimeMillis()
        if (!enabled) shutdownwearos()
        syncNativeWearTransportState(enabled)
        SensorOwnershipRuntime.onCompanionEnabledChanged(enabled)
    }

    /**
     * One fail-safe message is allowed while shutting the companion down: tell
     * a directly connected watch to release sensor BLE. This bypasses the normal
     * outgoing gate deliberately, because that gate is being closed by the same
     * user action.
     */
    @JvmStatic
    fun sendDirectSensorStop(nodeId: String): Boolean {
        if (isWearable || nodeId.isBlank()) return false
        val context = Applic.app ?: return false
        if (!GoogleServices.isPlayServicesAvailable(context)) return false
        return runCatching {
            // The caller may have already revoked the route, or be recovering
            // stale disabled-companion prefs. Persist the OFF revision first.
            val setOff = WearDirectSet.stopPayload(nodeId)
            val off = if (setOff == null) WearRoutingRequest.stopCommand(nodeId) else null
            val payload = setOff ?: if (off?.direct == false) WearRouteProtocol.encode(off) else byteArrayOf(0)
            Wearable.getMessageClient(context)
                .sendMessage(nodeId, WearMessagePath.BLUETOOTH.wire, payload)
                .addOnFailureListener { th ->
                    Log.stack(LOG_ID, "stop direct sensor on $nodeId", th)
                }
            if (outgoingAllowed() && off != null) WearRoutingRequest.scheduleRetry(nodeId)
            if (outgoingAllowed() && setOff != null) WearDirectSet.scheduleRetry(nodeId)
            true
        }.onFailure { th ->
            Log.stack(LOG_ID, "queue direct sensor stop on $nodeId", th)
        }.getOrDefault(false)
    }

    /**
     * The native mirror owns a persisted host for each Wear node. Disabling the
     * Java receiver alone leaves those hosts active across process restart, so
     * they continue opening TCP/Data Layer pumps even though WearOS is off.
     */
    @JvmStatic
    fun syncNativeWearTransportState(enabled: Boolean) {
        runCatching {
            repeat(Natives.backuphostNr()) { index ->
                if (Natives.isWearOS(index)) {
                    Natives.setHostDeactivated(index, !enabled)
                }
            }
        }.onFailure { Log.stack(LOG_ID, "sync native Wear transport enabled=$enabled", it) }
    }

    /** Drops the transport so nothing is left holding nodes or streaming. */
    @JvmStatic
    fun shutdownwearos() {
        val sender = messagesender ?: return
        messagesender = null
        if (isWearable) WearSync2.onRepairPeersChanged(emptySet())
        runCatching {
            sender.nodes = emptySet()
            sender.nexttimes = LongArray(0)
        }
        Log.i(LOG_ID, "wear transport shut down: companion switched off")
    }
    @JvmStatic
    public fun getMessageSender(): MessageSender? {
        return messagesender
    }

    private var nodenames: Array<String>? = null
    fun getNodeName(ident: Int): String {
        if (nodenames == null)
            throw NullPointerException("getNodeName nodenames==null")
        else
            return nodenames!!.get(ident)
    }
    @JvmStatic
    public fun sendaskforstart() {
        val sender = messagesender ?: return
        val ar = byteArrayOf(0);
        sender.sendmessage(WearMessagePath.ASKFORSTART, ar)
        // Advertise the protocol version on the same handshake, so the phone can answer with its
        // own and both sides can see a mismatched build (plan §6 Q2). A missed report is harmless:
        // each managed message also carries its own version.
        sender.sendmessage(WearMessagePath.PROTOCOL, WearProtocol.handshake())
      }

    /** Advertises this build's protocol version (plan §6 Q2). */
    @JvmStatic
    public fun sendProtocol() {
        val sender = messagesender ?: return
        sender.sendmessage(WearMessagePath.PROTOCOL, WearProtocol.handshake())
    }

    /** Advertises this build's protocol version to one peer. */
    @JvmStatic
    public fun sendProtocol(nodeName: String?) {
        val target = nodeName ?: return
        val sender = messagesender ?: return
        sender.nameSendMessage(target, WearMessagePath.PROTOCOL, WearProtocol.handshake())
    }

    /** Re-negotiate a peer after process restart or a missed discovery report. */
    internal fun requestProtocol(nodeId: String) {
        messagesender?.nameSendMessage(nodeId, WearMessagePath.PROTOCOL,
            WearProtocol.handshake(requestReply = true))
    }

    /** Called while the companion transport can still notify connected watches. */
    internal fun withdrawHistoryRepairCapability() {
        val sender = messagesender ?: return
        val payload = WearProtocol.versionLine().toByteArray(Charsets.UTF_8)
        for (node in sender.nodes.orEmpty()) {
            sender.nameSendMessage(node.id, WearMessagePath.PROTOCOL, payload)
        }
    }

    @JvmStatic
    public fun sendAlertAcknowledgement(nodeId: String?, data: ByteArray) {
        if (!outgoingAllowed()) return
        val sender = messagesender ?: return
        val targets = nodeId?.let { listOf(it) } ?: sender.nodes?.map { it.id }.orEmpty()
        if (targets.isEmpty()) {
            sender.finddevices() // Discovery replays the persisted action.
            return
        }
        targets.forEach { target ->
            scope.launch {
                repeat(3) { attempt ->
                    try {
                        withTimeout(5_000) {
                            sender.messageClient.sendMessage(target, WearMessagePath.ALERT_ACK.wire, data).await()
                        }
                        return@launch
                    } catch (timeout: TimeoutCancellationException) {
                        Log.w(LOG_ID, "alert acknowledgement timed out for $target")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        Log.stack(LOG_ID, "alert acknowledgement to $target", failure)
                    }
                    if (attempt < 2) delay(1_000)
                }
            }
        }
    }

    // Watch → phone: relay a fingerstick calibration (mg/dL) to the side that
    // owns the BLE connection in companion mode.
    @JvmStatic
    public fun sendcalibrate(glucoseMgDl: Int) {
        val sender = messagesender ?: return
        val data = java.nio.ByteBuffer.allocate(4).putInt(glucoseMgDl).array()
        sender.sendmessage(WearMessagePath.CALIBRATE, data)
    }

    @JvmStatic
    public fun sendsensorhandoff(nodeId: String, data: ByteArray): Boolean {
        val sender = messagesender ?: return false
        return sender.sendSensorHandoff(nodeId, data)
    }

    @JvmStatic
    public fun sendwake() {
        val sender = messagesender ?: return
        val ar = byteArrayOf(0);
        sender.sendmessage(WearMessagePath.WAKE, ar)
    }

    @JvmStatic
    public fun sendwakestream() {
        val sender = messagesender ?: return
        val ar = byteArrayOf(0);
        sender.sendmessage(WearMessagePath.WAKESTREAM, ar)
    }

    @JvmStatic
    /** @return false when there is no wear transport to send through. */
    public fun sendSyncMessage(messagePath: WearMessagePath, data: ByteArray): Boolean {
        val sender = messagesender ?: return false
        sender.sendmessage(messagePath, data)
        return true
    }

    internal fun noteWearHistoryRequester(nodeId: String) {
        if (nodeId.isNotBlank() && outgoingAllowed()) messagesender?.historyPeer?.set(nodeId)
    }

    internal fun historyTargets(advertised: List<String>, requester: String?): List<String> =
        if (advertised.isNotEmpty()) advertised else listOfNotNull(requester)

    internal fun historyPeerUnreachable(): Boolean {
        val sender = messagesender ?: return false
        return sender.nodes != null && sender.historyTargets().isEmpty()
    }

    internal fun sendHistoryCalibration(data: ByteArray): Boolean {
        val sender = messagesender ?: return false
        if (!outgoingAllowed()) return false
        val advertised = sender.nodes
        if (!advertised.isNullOrEmpty()) return sendSyncMessage(WearMessagePath.SYNC2_CAL, data)
        val requester = sender.historyPeer.get() ?: return false
        return sender.sendHistoryTo(requester, WearMessagePath.SYNC2_CAL, data, timeoutSeconds = 5L)
    }

    /** Discovered ownership peers only; history requesters are not route evidence. */
    @JvmStatic fun ownershipTargets(): Set<String> =
        messagesender?.nodes.orEmpty().mapTo(HashSet()) { it.id }

    /** Best-effort, one-shot verification before an existing deadline. Do not
     * await Tasks (one unreachable node must not block other sensors' checks).
     * Submission or transport success is never evidence of ownership. */
    @JvmStatic fun sendOwnershipCheckTo(node: String, data: ByteArray) {
        val sender = messagesender ?: return
        if (!outgoingAllowed() || sender.nodes?.any { it.id == node } != true) return
        runCatching { sender.messageClient.sendMessage(node, WearMessagePath.SYNC2_OWN.wire, data) }
            .onFailure { Log.stack(LOG_ID, "ownership check", it) }
    }

    /** Unlike the broadcast helper, report the actual targeted transport result. */
    @JvmStatic fun sendOwnershipReportTo(node: String, data: ByteArray, timeoutSeconds: Long): Boolean {
        val sender = messagesender ?: return false
        if (!outgoingAllowed() || sender.nodes?.any { it.id == node } != true) return false
        return sender.nameSendMessageResult(node, WearMessagePath.SYNC2_OWN, data, timeoutSeconds)
    }

    /**
     * Ordered history transport. Completion of sendMessage is awaited before
     * the next chunk is submitted, so a deep backfill cannot turn into dozens
     * of concurrent best-effort sends that arrive out of order or disappear.
     */
    @JvmStatic
    public fun sendSyncMessageAwait(messagePath: WearMessagePath, data: ByteArray, timeoutSeconds: Long = 60L): Boolean {
        if (!outgoingAllowed()) return false
        val sender = messagesender ?: return false
        if (messagePath == WearMessagePath.SYNC2_CHUNK) {
            val targets = sender.historyTargets()
            return targets.isNotEmpty() && targets.all {
                sender.sendHistoryTo(it, messagePath, data, timeoutSeconds)
            }
        }
        val targets = sender.nodes?.takeIf { it.isNotEmpty() } ?: return false
        return targets.all { node -> sender.nameSendMessageResult(node.id, messagePath, data, timeoutSeconds = timeoutSeconds) }
    }

    internal fun sendHistoryRepairTo(nodeId: String, path: WearMessagePath, data: ByteArray): Boolean {
        if (!outgoingAllowed()) return false
        val sender = messagesender ?: return false
        if (sender.nodes?.any { it.id == nodeId } != true && sender.historyPeer.get() != nodeId) return false
        return sender.sendHistoryTo(nodeId, path, data, timeoutSeconds = 5L)
    }

    @Keep
    @JvmStatic
    public fun sendDatawithName(ident: String, data: ByteArray): Boolean {
        if (!Applic.isWearable) {
            // Wear v2 (d12ce176b): the watch ingests nothing over /data; WearSync2 owns the
            // companion's store. Every byte that would leave here for a wear peer is a dead
            // letter, so drop it before it reaches the radio. Report success: the native
            // sender must keep treating the tunnel as healthy, or a "failure" turns into
            // reconnect churn (see the open→teardown note in netinfo.cpp).
            if (doLog) Log.i(LOG_ID, "dropped /data for $ident: dead letter (Wear v2)")
            return true
        }
        val sender = messagesender ?: return false
    if(doLog) {Log.i(LOG_ID,"start sendDatawithName $ident");}
        val res=sender.nameSendMessageResult(ident, WearMessagePath.DATA, data)
    if(doLog) {Log.i(LOG_ID,"end sendDatawithName $ident");}
    return res;
    }

    public fun watchBluetooth(act:MainActivity,sensor:Boolean,nums:Boolean) {
        val sender = messagesender
        if (sender == null) {
            Log.e(LOG_ID, "sendData messagesender==null")
            return
            }
        if(sender.localnode==null) {
             Log.d(LOG_ID,"localnode==null")
             return
             }
        val name=sender.localnode;
        Natives.watchBluetooth(name,sensor,nums);
        }

    @Keep
    @JvmStatic
    public fun sendData(data: ByteArray): Boolean {
        val sender = messagesender
        if (sender == null) {
            Log.e(LOG_ID, "sendData messagesender==null")
            return false
        }
        val nodes = sender.nodes
        if (nodes == null) {
            Log.e(LOG_ID, "sendData nodes==null")
                scope.launch {
                sender.findWearDevicesWithApp()
                }
            return false;
        }
        if (nodes.isEmpty()) {
            Log.e(LOG_ID, "sendData nodes.isEmpty()")
            return false
        }
    Log.i(LOG_ID,"start sendData")
        val res=sender.nameSendMessageResult(nodes.elementAt(0).id, WearMessagePath.DATA, data)
    Log.i(LOG_ID,"end sendData "+res)
    return res;
    }

    @Keep
    @JvmStatic
    public fun sendNameMessageOn(ident: String, on: Boolean) {
        val sender = messagesender
        if (sender == null) {
            Log.e(LOG_ID, "messagesender==null")
            return
        }
        return sender.sendOnmessages(ident, on);
    }

    @Keep
    @JvmStatic
    public fun sendMessageOn(on: Boolean) {
        val sender = messagesender
        if (sender == null) {
            Log.e(LOG_ID, "sendMessageOn messagesender==null")
            return
        }
        val nodes = sender.nodes
        if (nodes == null) {
            Log.e(LOG_ID, "sendMessageOn nodes==null")
                scope.launch {
                sender.findWearDevicesWithApp()
                }
            return
        }
        if (nodes.isEmpty()) {
            Log.e(LOG_ID, "sendMessageOn nodes.isEmpty()")
            return
        }

        return sendNameMessageOn(nodes.elementAt(0).id, on)
    }
/*
@Keep
@JvmStatic
public fun sendDatawithInt(ident: Int, data: ByteArray) {
        try {
        messagesender?.nameSendMessage(getNodeName(ident), WearMessagePath.DATA, data)
        } catch (th: Throwable) {
        Log.stack(LOG_ID, "sendData $ident", th);
        }
    } */

    @JvmStatic
    public fun initwearos(app: Context) {
        wearableApiUnavailable = false
        wearableApiUnavailableLoggedAt = 0L
        if (!GoogleServices.isPlayServicesAvailable(app)) {
            Log.w(LOG_ID, "initwearos skipped: Google Play Services unavailable")
            messagesender = null
            return
        }
        if(doLog) {Log.i(LOG_ID, "before new MessageSender");}
        try {
            messagesender = MessageSender(app)
        } catch (th: Throwable) {
            messagesender = null
            Log.stack(LOG_ID, "initwearos", th)
        }
//    {if(doLog) {Log.i(LOG_ID,"before sendnetinfo");};};
//    sendnetinfo();
    }

    @JvmStatic
    public fun cansend(): Boolean {
        if (wearableApiUnavailable) {
            return false
        }
        val sender: MessageSender? = messagesender
        if (sender == null) {
            Log.e(LOG_ID, "messagesender==null");
            return false
        }
        val tmp = sender.nodes
        if (tmp == null || tmp.isEmpty()) {
            Log.e(LOG_ID, "no sender.nodes");
            return false
        }
        return true
    }

    private const val netwait = (1000).toLong()

    private fun inargsendnetinfo(id: String) {
        if(doLog) {Log.i(LOG_ID,"sendnetinfo($id)");}
        if (wearableApiUnavailable) {
            Log.d(LOG_ID, "sendnetinfo($id) skipped: Wearable.API unavailable")
            return
        }
        if(!cansend()) {
            Log.i(LOG_ID, "!cansend()")
                return
            }
            if(messagesender==null) {
                Log.e(LOG_ID, "no messagesender")
                return
            }
            val sender:MessageSender = messagesender as MessageSender

            val nodes = sender.nodes
        if(nodes == null || nodes.isEmpty()) {
               Log.e(LOG_ID,"no nodes")
                scope.launch {
                sender.findWearDevicesWithApp()
                }
            return
        }
            val times = sender.nexttimes
            if(times==null) {
                Log.e(LOG_ID,"times=null")
                scope.launch {
                    sender.findWearDevicesWithApp()
                }
                return;
            }
            val it= sender.findnodeid(id)
            if(it<0||it>=times.size) {
                  Log.e(LOG_ID,"nodenum ($it) >= times.size || >0 (${times.size})");
                  scope.launch {
                      sender.findWearDevicesWithApp()
                   }
                return;
                }
            var  othernode=nodes.elementAt(it)
            val nu = System.currentTimeMillis()
            if(times!![it] > nu) {
                Log.i(LOG_ID,"times!![it] > nu) it=$id times!![it]=${times!![it]} nu=$nu ")
                return
                }
            if(sender.localnode==null) {
                Log.d(LOG_ID,"localnode==null")
                    return
                }
            val netinfo: ByteArray?
            // watchHasSensor: 1 = watch owns the sensor, -1 = it does not,
            // 0 = keep whatever was persisted. The watch must never claim the
            // sensor unless it actually holds a live BLE connection: the phone
            // reacts to watchsensor=1 by setting nobluetooth=true and
            // sendstream=false (netinfo.cpp), i.e. it drops its own sensor AND
            // stops feeding the watch. A stale persisted flag (0) therefore
            // strands both devices with no data.
            netinfo = if(isWearable) { Natives.getmynetinfo(sender.localnode, true, WearSensorClaim.netInfoValue(),true,0) } else { Natives.getmynetinfo(id, false, 0, isGalaxy(othernode),0) }
            if(netinfo == null) {
                Log.e(LOG_ID,"netinfo=null")
                return
                }
            if(doLog) {Log.i(LOG_ID, "sender.sendnetinfo($id, netinfo)");};
            sender.sendnetinfo(id, netinfo)
            markNetInfoExchanged()
            times[it] = nu + netwait
        }

        @JvmStatic     public fun sendnetinfo(id: String) {
        scope.launch {
                inargsendnetinfo(id)
            }
        }
    private fun insendnetinfo() {
        Log.i(LOG_ID,"sendnetinfo()")
        if (wearableApiUnavailable) {
            Log.d(LOG_ID, "sendnetinfo skipped: Wearable.API unavailable")
            return
        }

            val nu = System.currentTimeMillis()
            if (!cansend()) {
                Log.i(LOG_ID, "!cansend()")
                return
            }
            val sender = messagesender ?: return
            val nodes = sender.nodes
            if (nodes == null || nodes.isEmpty())  {
                scope.launch {
                sender.findWearDevicesWithApp()
                }
                return
            }
            val times = sender.nexttimes
            val nextnetinfo = nu + netwait
            val num = nodes.size
            for(i in 0 until num) {
                val node: Node = nodes.elementAt(i)
                if(times!![i] < nu) {
                    val name = if (isWearable) sender.localnode else node.id
                    if(name==null) {
                        Log.d(LOG_ID,"name=null")
                        continue
                        }
                    val watchSensor = if (isWearable) WearSensorClaim.netInfoValue() else 0
                    val netinfo = Natives.getmynetinfo(name, isWearable, watchSensor, isGalaxy(node),0) ?: continue
                    sender.sendnetinfo(node, netinfo)
                    markNetInfoExchanged()
                    times[i] = nextnetinfo
                } else {
                    Log.i(LOG_ID, "sendnetinfo already done " + node.id)
                  }
              }
            if (isWearable) {
                sender.sendmessage(
                    WearMessagePath.SENSOR_CLAIM_STATUS,
                    byteArrayOf(WearSensorClaim.currentStateValue().toByte()),
                )
            }
        }
      @JvmStatic    public fun sendnetinfo() {
        scope.launch {
                insendnetinfo()
            }
        }
     @JvmStatic
     public fun isGalaxy(node:Node): Boolean {
         val name=node.getDisplayName()
         val res= name.startsWith("Galaxy Watch")
         Log.i(LOG_ID,"isGalaxy($name)=$res")
         if(Applic.ALLGALAXY)
                return true;
         return res;
       }

     @JvmStatic
     public fun reinit() {
        if (wearableApiUnavailable) {
            Log.i(LOG_ID, "reinit skipped: Wearable.API unavailable")
            return
        }
        Log.i(LOG_ID,"reinit")
        Natives.resetnetwork()
        getMessageSender()?.nulltimes()
        sendnetinfo()
        }
    }

}
