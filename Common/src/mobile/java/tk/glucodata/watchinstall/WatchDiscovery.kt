@file:Suppress("DEPRECATION") // resolveService is required on Android 12 and 13.

package tk.glucodata.watchinstall

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.IOException
import java.net.InetSocketAddress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal class WatchDiscovery(private val nsd: NsdManager) {
    // Keep listening while the user compares addresses. Android can advertise
    // several unrelated pairing services on the same network.
    suspend fun pairing(onChange: (List<InetSocketAddress>) -> Unit) {
        val candidates = linkedMapOf<String, InetSocketAddress>()
        withTimeoutOrNull(25_000) {
            discover("_adb-tls-pairing._tcp").collect { (name, endpoint) ->
                if (endpoint == null) candidates.remove(name) else candidates[name] = endpoint
                onChange(candidates.values.distinct())
            }
        }
        // Keep the last list selectable when discovery times out.
        if (candidates.isEmpty()) throw IOException()
    }

    // Android may rename a duplicate DNS-SD instance to "GUID (2)" while
    // a stale announcement for the original GUID still exists. Accept only
    // this conflict suffix; fresh pairing still pins the selected IP.
    suspend fun connect(guid: String, paired: InetSocketAddress, avoid: Set<InetSocketAddress> = emptySet()): InetSocketAddress =
        findConnect(guid, paired.address, avoid, 25_000)

    // Remembered pairing permits IP changes. installAt checks the saved TLS pin
    // or the authorized-client-key signal for an adbd process restart.
    suspend fun reconnect(guid: String, avoid: Set<InetSocketAddress> = emptySet()): InetSocketAddress =
        findConnect(guid, null, avoid, 12_000)

    private suspend fun findConnect(
        guid: String, host: java.net.InetAddress?, avoid: Set<InetSocketAddress>, timeout: Long,
    ): InetSocketAddress = withTimeout(timeout) {
        suspend fun first(skip: Set<InetSocketAddress>): InetSocketAddress {
            val match = discover("_adb-tls-connect._tcp", guid).first { (_, endpoint) ->
                endpoint != null && (host == null || endpoint.address == host) && endpoint !in skip
            }
            return checkNotNull(match.second)
        }
        // Prefer a different endpoint after connection refusal. If the
        // original listener has simply started late, allow it again.
        if (avoid.isEmpty()) first(emptySet())
        else withTimeoutOrNull(2_500) { first(avoid) } ?: first(emptySet())
    }

    private fun discover(type: String, guid: String? = null) = flow {
        // Queue announcements while resolving serially on older Android versions.
        val events = Channel<Pair<NsdServiceInfo, Boolean>>(Channel.BUFFERED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStopDiscoveryFailed(t: String, error: Int) = Unit
            override fun onStartDiscoveryFailed(t: String, error: Int) {
                events.close(IOException())
            }
            override fun onServiceLost(service: NsdServiceInfo) = enqueue(service, false)
            override fun onServiceFound(service: NsdServiceInfo) = enqueue(service, true)

            private fun enqueue(service: NsdServiceInfo, found: Boolean) {
                if (service.serviceType.trim('.') == type && (guid == null || matchesAdbGuid(service.serviceName, guid))) {
                    if (events.trySend(service to found).isFailure) events.close(IOException())
                }
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            while (true) {
                val (service, found) = events.receive()
                val endpoint = if (found) resolve(service) else null
                emit(service.serviceName to endpoint)
            }
        } finally {
            events.cancel()
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private suspend fun resolve(service: NsdServiceInfo): InetSocketAddress? {
        val resolved = Channel<NsdServiceInfo?>(1)
        nsd.resolveService(service, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                resolved.trySend(null)
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                resolved.trySend(info)
            }
        })
        val info = resolved.receive() ?: return null
        val host = info.host ?: return null
        if ((!host.isSiteLocalAddress && !host.isLinkLocalAddress) || info.port !in 1..65535) return null
        return InetSocketAddress(host, info.port)
    }
}

/** Match the exact authenticated instance name or a DNS-SD collision rename. */
internal fun matchesAdbGuid(name: String, guid: String): Boolean {
    if (name == guid) return true
    if (!name.startsWith("$guid (") || !name.endsWith(")")) return false
    val suffix = name.substring(guid.length + 2, name.length - 1)
    return suffix.isNotEmpty() && suffix.first() in '1'..'9' &&
        suffix.all { it in '0'..'9' } && (suffix.toIntOrNull() ?: 0) >= 2
}
