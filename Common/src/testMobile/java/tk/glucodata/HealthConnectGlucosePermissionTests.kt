package tk.glucodata

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthConnectGlucosePermissionTests {
    @Test fun replacementActivityRetriesCancelledLookupOnTheSameExporterAndPromptsOnlyOnce() = runBlocking {
        withTimeout(5_000) {
            val lookupStarted = CompletableDeferred<Unit>()
            var lookups = 0
            val exporter = exporter {
                if (++lookups == 1) {
                    lookupStarted.complete(Unit)
                    awaitCancellation()
                }
                emptySet()
            }
            val requests = mutableListOf<Set<String>>()
            val requester = HealthPermissionRequester { requests.add(it) }
            val oldActivity = launch {
                exporter.initializeGlucosePermission { error("Destroyed activity must not launch a prompt") }
            }
            lookupStarted.await()
            val newActivity = launch(start = CoroutineStart.UNDISPATCHED) {
                exporter.initializeGlucosePermission(requester)
            }
            oldActivity.cancelAndJoin()
            newActivity.join()

            // Health Connect still reports no grant after the user declines.
            repeat(3) { exporter.initializeGlucosePermission(requester) }
            assertEquals(2, lookups)
            assertEquals(listOf(setOf(HealthConnection.WRITE_GLUCOSE)), requests)
        }
    }

    @Test fun failedLaunchAllowsAnotherActivityToCompleteSetup() = runBlocking {
        var lookups = 0
        val exporter = exporter {
            lookups++
            emptySet()
        }
        val failedLaunch = IllegalStateException("Activity stopped before launch")
        val result = runCatching { exporter.initializeGlucosePermission { throw failedLaunch } }
        assertEquals(failedLaunch, result.exceptionOrNull())

        var requests = 0
        repeat(2) { exporter.initializeGlucosePermission { requests++ } }
        assertEquals(2, lookups)
        assertEquals(1, requests)
    }

    private fun exporter(readGrants: suspend () -> Set<String>): HealthConnection {
        val permissionController = object : PermissionController {
            override suspend fun getGrantedPermissions() = readGrants()
            override suspend fun revokeAllPermissions() = error("Unexpected permission revocation")
        }
        val client = Proxy.newProxyInstance(
            HealthConnectClient::class.java.classLoader,
            arrayOf(HealthConnectClient::class.java),
        ) { _, method, _ ->
            check(method.name == "getPermissionController")
            permissionController
        } as HealthConnectClient
        return HealthConnection(client)
    }
}
