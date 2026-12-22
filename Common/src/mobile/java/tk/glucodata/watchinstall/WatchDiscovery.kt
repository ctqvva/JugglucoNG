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

    // Only the authenticated GUID at the chosen watch's address may receive the APK.
    suspend fun connect(guid: String, paired: InetSocketAddress): InetSocketAddress = withTimeout(25_000) {
        val match = discover("_adb-tls-connect._tcp", guid).first { it.second?.address == paired.address }
        checkNotNull(match.second)
    }

    // A changed IP is allowed for a remembered watch. The service name only
    // locates a candidate; the TLS peer must still match our saved pin.
    suspend fun reconnect(guid: String): InetSocketAddress = withTimeout(12_000) {
        checkNotNull(discover("_adb-tls-connect._tcp", guid).first { it.second != null }.second)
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
                if (service.serviceType.trim('.') == type && (guid == null || service.serviceName == guid)) {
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
