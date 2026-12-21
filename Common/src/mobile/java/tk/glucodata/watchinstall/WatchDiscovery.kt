@file:Suppress("DEPRECATION") // resolveService is required on Android 12 and 13.

package tk.glucodata.watchinstall

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.IOException
import java.net.InetSocketAddress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

internal class WatchDiscovery(private val nsd: NsdManager) {
    suspend fun pairing() = discover("_adb-tls-pairing._tcp", null)
    suspend fun connect(guid: String, paired: InetSocketAddress): InetSocketAddress =
        discover("_adb-tls-connect._tcp", guid).also { check(it.address == paired.address) }

    // Only the endpoint displayed for confirmation may receive a pairing attempt.
    // After pairing, require the exact GUID returned inside the PAKE exchange.
    private suspend fun discover(type: String, guid: String?): InetSocketAddress = withTimeout(25_000) {
        val events = Channel<NsdServiceInfo>(1)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStopDiscoveryFailed(t: String, error: Int) = Unit
            override fun onStartDiscoveryFailed(t: String, error: Int) {
                events.close(IOException())
            }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.trim('.') == type && (guid == null || service.serviceName == guid)) {
                    events.trySend(service)
                }
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            val service = events.receive()
            val resolved = Channel<NsdServiceInfo>(1)
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                    resolved.close(IOException())
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    resolved.trySend(info)
                }
            })
            val info = resolved.receive()
            val host = checkNotNull(info.host)
            check(host.isSiteLocalAddress || host.isLinkLocalAddress)
            check(info.port in 1..65535)
            InetSocketAddress(host, info.port)
        } finally {
            events.close()
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }
}
