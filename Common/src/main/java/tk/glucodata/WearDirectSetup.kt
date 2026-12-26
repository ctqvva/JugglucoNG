package tk.glucodata

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Scoped lane setup application receipt, shared by explicit Direct and Auto
 * standby. Transport success is not application success, and setup alone
 * never authorizes a route. No new message path or legacy framing change. */
internal object WearDirectSetup {
    const val CAPABILITY = "direct-setup-ack:1"
    private const val REQUEST = "directSetupRequest"
    private const val ACK = "directSetupAck"
    private const val PREFS = "wear_direct_setup"
    private const val NEGOTIATE_MS = 3_000L
    private const val SEND_TIMEOUT_SECONDS = 5L
    private const val ACK_WAIT_MS = 4_000L
    private const val ATTEMPTS = 3

    internal data class Ticket(val generation: Long, val sensor: String)
    internal data class Receipt(val ticket: Ticket, val applied: Boolean)
    internal class Pending(val nodeId: String, val ticket: Ticket, val routeEpoch: Long? = null,
                           val standby: Boolean = false) {
        val result = AtomicReference<Boolean>()
        val signal = CountDownLatch(1)
    }
    private val pending = ConcurrentHashMap<String, Pending>()
    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Called under the route monitor, before starting any transfer. */
    @Synchronized
    fun begin(nodeId: String, serial: String, routeEpoch: Long? = null): Pending? =
        beginLocked(nodeId, serial, routeEpoch, standby = false)

    /** A standby refresh may not supersede a user-requested Direct setup. It
     * uses the same generation sequence so an old in-flight frame cannot
     * subsequently overwrite newer setup on the receiver. */
    internal fun tryBeginStandby(nodeId: String, serial: String): Pending? = synchronized(WearRoutingRequest) {
        synchronized(this) {
            if (pending.containsKey(nodeId) || WearRoutingRequest.directRequested(nodeId)) null
            else beginLocked(nodeId, serial, null, standby = true)
        }
    }

    private fun beginLocked(nodeId: String, serial: String, routeEpoch: Long?, standby: Boolean): Pending? {
        val sensor = SensorIdentity.canonicalSensorId(serial)?.takeIf(SensorIdentity::isUsableSensorId) ?: return null
        val shared = prefs() ?: return null
        val key = "generation.$nodeId"
        val generation = WearRouteProtocol.nextGeneration(shared.getLong(key, 0), System.currentTimeMillis())
        if (!shared.edit().putLong(key, generation).commit()) return null
        val next = Pending(nodeId, Ticket(generation, sensor), routeEpoch, standby)
        pending.put(nodeId, next)?.signal?.countDown()
        return next
    }

    fun current(request: Pending): Boolean = pending[request.nodeId] === request
    fun finish(request: Pending) { if (pending.remove(request.nodeId, request)) request.signal.countDown() }
    fun cancel(nodeId: String) { pending.remove(nodeId)?.signal?.countDown() }
    fun cancelSensor(serial: String) {
        pending.values.filter { SensorIdentity.matches(it.ticket.sensor, serial) }.forEach(::finish)
    }
    fun cancelAll() { pending.values.toList().forEach(::finish) }
    fun cancelStandby(nodeId: String? = null) {
        pending.values.filter { it.standby && (nodeId == null || it.nodeId == nodeId) }.forEach(::finish)
    }

    private fun encodeTicket(ticket: Ticket) = JSONObject().put("generation", ticket.generation).put("sensor", ticket.sensor)
    private fun parseTicket(value: JSONObject?): Ticket? {
        val generation = value?.optLong("generation", 0) ?: return null
        val sensor = value.optString("sensor", "")
        return Ticket(generation, sensor).takeIf { generation > 0 && SensorIdentity.isUsableSensorId(sensor) }
    }
    internal fun requestPayload(payload: ByteArray, ticket: Ticket): ByteArray =
        JSONObject(payload.toString(Charsets.UTF_8)).put(REQUEST, encodeTicket(ticket)).toString().toByteArray()
    internal fun receiptPayload(receipt: Receipt): ByteArray =
        JSONObject().put(ACK, encodeTicket(receipt.ticket).put("applied", receipt.applied)).toString().toByteArray()
    internal fun decodeReceipt(data: ByteArray?): Receipt? = runCatching {
        val obj = JSONObject(data?.toString(Charsets.UTF_8) ?: return null).optJSONObject(ACK) ?: return null
        if (!obj.has("applied") || obj.opt("applied") !is Boolean) return null
        Receipt(parseTicket(obj) ?: return null, obj.getBoolean("applied"))
    }.getOrNull()

    internal fun acceptReceipt(nodeId: String, receipt: Receipt): Boolean {
        val request = pending[nodeId] ?: return false
        if (request.ticket != receipt.ticket) return false
        if (!request.result.compareAndSet(null, receipt.applied)) return false
        request.signal.countDown()
        return true
    }

    fun onPhoneReceipt(nodeId: String, data: ByteArray?) {
        decodeReceipt(data)?.let { acceptReceipt(nodeId, it) }
    }

    /** Called on a background route worker. A known old peer retains the
     * transport-only setup path. Unknown capability must not be mistaken for
     * old: negotiate briefly then fail closed, leaving the phone reading. */
    fun awaitApplication(sender: MessageSender, request: Pending, payload: ByteArray, allowNativeLegacy: Boolean = true,
                         canContinue: () -> Boolean = { true }): Boolean {
        val node = request.nodeId
        if (!current(request) || !canContinue()) return false
        var capable = WearProtocol.directSetupCapability(node)
        if (capable == null) {
            MessageSender.requestProtocol(node)
            val until = SystemClock.elapsedRealtime() + NEGOTIATE_MS
            while (current(request) && canContinue() && capable == null && SystemClock.elapsedRealtime() < until) {
                Thread.sleep(100)
                capable = WearProtocol.directSetupCapability(node)
            }
        }
        return awaitKnownCapability(request, payload, capable,
            allowed = { MessageSender.outgoingAllowed() && canContinue() },
            send = { sender.sendSensorHandoff(node, it, SEND_TIMEOUT_SECONDS) },
            wait = { request.signal.await(ACK_WAIT_MS, TimeUnit.MILLISECONDS) }, allowNativeLegacy = allowNativeLegacy)
    }

    /** The actual bounded retry logic, separated from transport/wait for deterministic tests. */
    internal fun awaitKnownCapability(request: Pending, payload: ByteArray, capable: Boolean?,
                                      allowed: () -> Boolean, send: (ByteArray) -> Boolean,
                                      wait: () -> Unit, allowNativeLegacy: Boolean = true): Boolean {
        if (!current(request) || !allowed() || capable == null) return false
        if (!capable) return allowNativeLegacy && send(payload) && current(request)
        if (allowNativeLegacy && ManagedSensorHandoff.nativeOnlyLegacyRoute(payload, request.ticket.sensor))
            return send(payload) && current(request)
        val wire = requestPayload(payload, request.ticket)
        repeat(ATTEMPTS) {
            if (!current(request) || !allowed()) return false
            request.result.get()?.let { return it && current(request) }
            send(wire)
            wait()
            request.result.get()?.let { return it && current(request) }
        }
        return false
    }

    /** Run only on the watch's serialized native-operation dispatcher. A
     * duplicate receives its durable result, never replays setup. A reset
     * between apply and receipt may retry, but cannot activate a route itself. */
    internal fun applyReceived(context: Context, nodeId: String, data: ByteArray, ticket: Ticket,
                               ready: () -> Boolean = { true }, apply: () -> Boolean): Receipt? {
        val shared = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = "received.$nodeId."
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        synchronized(this) {
            val highest = shared.getLong(prefix + "generation", 0L)
            if (ticket.generation < highest) return null
            if (ticket.generation == highest) {
                if (ticket.sensor != shared.getString(prefix + "sensor", null) ||
                    digest != shared.getString(prefix + "digest", null)) return null
                if (shared.contains(prefix + "applied"))
                    return Receipt(ticket, shared.getBoolean(prefix + "applied", false) && ready())
            }
            // Persist identity before application; if killed before the outcome,
            // a retried identical request can safely continue.
            if (!shared.edit().putLong(prefix + "generation", ticket.generation)
                    .putString(prefix + "sensor", ticket.sensor).putString(prefix + "digest", digest)
                    .remove(prefix + "applied").commit()) return null
            val applied = runCatching(apply).getOrDefault(false)
            if (!shared.edit().putBoolean(prefix + "applied", applied).commit()) return null
            return Receipt(ticket, applied)
        }
    }

    /** True means the payload was an acknowledged scoped setup request, even
     * a malformed one. It must not fall through to the permissive legacy path. */
    fun onWatchRequest(context: Context, nodeId: String, data: ByteArray?): Boolean {
        val root = runCatching { JSONObject(data?.toString(Charsets.UTF_8) ?: return false) }.getOrNull() ?: return false
        if (!root.has(REQUEST)) return false
        val ticket = parseTicket(root.optJSONObject(REQUEST)) ?: return true
        if (nodeId.isBlank()) return true
        MessageReceiver.runNativeOp("direct setup receipt") {
            val receipt = applyReceived(context, nodeId, data!!, ticket,
                ready = { ManagedSensorHandoff.directReceiptReady(context, data, ticket.sensor) }) {
                ManagedSensorHandoff.applyIncomingForDirect(context, data, ticket.sensor)
            } ?: return@runNativeOp
            MessageSender.scope.launch {
                MessageSender.getMessageSender()?.sendSensorHandoff(nodeId, receiptPayload(receipt), SEND_TIMEOUT_SECONDS)
            }
        }
        return true
    }
}
