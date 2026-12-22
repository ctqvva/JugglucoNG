@file:Suppress("DEPRECATION")

package tk.glucodata.watchinstall

import android.app.Application
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [WatchDiscoveryTests.Services::class])
class WatchDiscoveryTests {
    @Implements(NsdManager::class)
    class Services {
        companion object {
            var stopped = false
        }

        @Implementation
        fun discoverServices(type: String, protocol: Int, listener: NsdManager.DiscoveryListener) {
            assertEquals(NsdManager.PROTOCOL_DNS_SD, protocol)
            stopped = false
            fun service(id: String, address: Int) = NsdServiceInfo().apply {
                serviceType = "$type."
                serviceName = id
                host = InetAddress.getByName("192.168.1.$address")
                port = 37000 + address
            }
            val other = service("other", 2)
            listener.onServiceFound(other)
            listener.onServiceFound(service("unresolved", 4))
            listener.onServiceFound(service("watch", 3))
            if (type == "_adb-tls-connect._tcp") {
                listener.onServiceFound(service("watch (3)", 9)) // same GUID, wrong IP
                listener.onServiceFound(service("watch (2)", 3).apply { port = 35069 })
                listener.onServiceFound(service("watch impostor", 3))
            }
            listener.onServiceLost(other)
        }

        @Implementation
        fun resolveService(service: NsdServiceInfo, listener: NsdManager.ResolveListener) {
            if (service.serviceName == "unresolved") listener.onResolveFailed(service, 0)
            else listener.onServiceResolved(service)
        }

        @Implementation
        fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
            stopped = true
            listener.onDiscoveryStopped("_adb-tls-pairing._tcp")
        }
    }

    private val discovery get() = WatchDiscovery(RuntimeEnvironment.getApplication().getSystemService(NsdManager::class.java)!!)
    private val watch = InetSocketAddress("192.168.1.3", 37003)

    @Test fun resolvesMultipleServicesAndRemovesLostAddresses() = runBlocking {
        val updates = mutableListOf<List<InetSocketAddress>>()
        val finished = CompletableDeferred<Unit>()
        val scan = launch {
            discovery.pairing {
                updates.add(it)
                if (it == listOf(watch)) finished.complete(Unit)
            }
        }
        withTimeout(3000) { finished.await() }
        scan.cancelAndJoin()
        assertTrue(updates.contains(listOf(InetSocketAddress("192.168.1.2", 37002), watch)))
        assertTrue(Services.stopped)
    }

    @Test fun conflictRenamedServiceOnThePairedHostIsUsedAfterRefusal() = runBlocking {
        assertEquals(InetSocketAddress("192.168.1.3", 35069),
            withTimeout(3000) { discovery.connect("watch", watch, setOf(watch)) })
        assertTrue(Services.stopped)
    }

    @Test fun guidMatchesOnlyExactOrNumericConflictSuffixes() {
        for (name in listOf("watch", "watch (2)", "watch (10)")) assertTrue(matchesAdbGuid(name, "watch"))
        for (name in listOf("watch (1)", "watch (02)", "watch (x)", "watch2", "watch (2) extra", "watch impostor"))
            assertFalse(matchesAdbGuid(name, "watch"))
    }

    @Test fun connectionStillRequiresThePairedGuidAndHost() = runBlocking {
        assertEquals(watch, withTimeout(3000) { discovery.connect("watch", watch) })
        assertTrue(Services.stopped)
    }
}
