package tk.glucodata

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A bounded, acknowledged return of a single automatic lane, independent of
 * the persisted Direct route. Old watches ignore this dedicated capability. */
internal object WearAutoReturn {
    private const val PREFS = "wear_auto_return"
    private const val RETRY_MS = 15_000L
    private const val WINDOW_MS = 180_000L
    private data class Pending(val frame: WearRouteProtocol.AutoReturn, val excluded: Set<String>,
        val acknowledged: MutableSet<String> = ConcurrentHashMap.newKeySet())
    private val pending = ConcurrentHashMap<String, Pending>()
    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun request(sensor: String, excluded: Set<String>) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return
        val serial = SensorIdentity.canonicalSensorId(sensor)?.takeIf(SensorIdentity::isUsableSensorId) ?: return
        val shared = prefs() ?: return
        val generation = WearRouteProtocol.nextGeneration(shared.getLong("generation", 0), System.currentTimeMillis())
        if (!shared.edit().putLong("generation", generation).commit()) return
        val request = Pending(WearRouteProtocol.AutoReturn(generation, serial), excluded)
        pending[serial] = request
        val start = android.os.SystemClock.elapsedRealtime()
        MessageSender.scope.launch {
            try {
                while (pending[serial] === request && MessageSender.outgoingAllowed() && AutoSensorSwitch.isEnabled() &&
                    android.os.SystemClock.elapsedRealtime() - start < WINDOW_MS) {
                    val sender = MessageSender.getMessageSender()
                    val peers = sender?.nodes.orEmpty().filter { it.id !in request.excluded }
                    // A phone restart clears only this process's negotiation
                    // cache. Ask unknown peers explicitly within the existing
                    // bounded retry window rather than skipping them forever.
                    val unknown = peers.filter { WearProtocol.autoReturnCapability(it.id) == null }
                    unknown.forEach { MessageSender.requestProtocol(it.id) }
                    val targets = peers.filter { WearProtocol.supportsAutoReturn(it.id) }
                    if (unknown.isEmpty() && targets.isNotEmpty() && targets.all { it.id in request.acknowledged }) break
                    targets.filter { it.id !in request.acknowledged }.forEach { node ->
                        if (pending[serial] === request && android.os.SystemClock.elapsedRealtime() - start < WINDOW_MS)
                            sender?.sendAutoReturn(node.id, request.frame)
                    }
                    delay(RETRY_MS)
                }
            } finally { pending.remove(serial, request) }
        }
    }

    @Synchronized
    fun onMessage(nodeId: String, data: ByteArray?) {
        if (nodeId.isBlank()) return
        val frame = WearRouteProtocol.decodeAutoReturn(data) ?: return
        if (!SensorIdentity.isUsableSensorId(frame.serial)) return
        if (!Applic.isWearable) {
            val request = pending[frame.serial] ?: return
            if (nodeId !in request.excluded && WearRouteProtocol.matchesAutoReturnAck(request.frame, frame))
                request.acknowledged.add(nodeId)
            return
        }
        if (frame.ack) return
        val shared = prefs() ?: return
        val key = "seen.$nodeId.${SensorIdentity.canonicalSensorId(frame.serial) ?: frame.serial}"
        val highest = shared.getLong(key, 0)
        val disposition = WearRouteProtocol.classifyAutoReturn(frame.generation, highest,
            WearSensorClaim.prefersSensor(frame.serial) || !AutoSensorSwitch.isEnabled())
        if (disposition == WearRouteProtocol.AutoReturnDisposition.IGNORE) return
        if (frame.generation > highest && !shared.edit().putLong(key, frame.generation).commit()) return
        // The generation is durable before accepting; retransmitted requests
        // only receive ACK, and cannot restart the yield window after expiry.
        if (disposition == WearRouteProtocol.AutoReturnDisposition.APPLY)
            SensorOwnershipRuntime.requestAutomaticWatchReturn(frame.serial)
        MessageSender.scope.launch { MessageSender.getMessageSender()?.sendAutoReturn(nodeId, frame.copy(ack = true)) }
    }
}
