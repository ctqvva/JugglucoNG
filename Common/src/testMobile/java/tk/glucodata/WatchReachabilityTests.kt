package tk.glucodata

import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class WatchReachabilityTests {
    @Test fun historyCanReplyToVerifiedRequesterWhileCapabilitiesAreEmpty() {
        assertEquals(listOf("requester"), MessageSender.historyTargets(emptyList(), "requester"))
        assertTrue(MessageSender.historyTargets(emptyList(), null).isEmpty())
        assertEquals(listOf("advertised"), MessageSender.historyTargets(listOf("advertised"), "requester"))
    }

    @Test fun aFreshReplyCanBridgeMissingCapabilityForOnlyTheSelectedWatch() = runBlocking {
        val both = setOf("first", "second")
        val found = WatchInterop.reachableApps(both, setOf("first"), "second") {
            assertEquals("second", it)
            WearReceipts.Status()
        }
        assertEquals(both, found)
        assertTrue(WatchInterop.reachableApps(both, emptySet(), "second") { null }.isEmpty())
        assertTrue(WatchInterop.reachableApps(both, emptySet(), "second") { throw IOException() }.isEmpty())
        assertEquals(both, WatchInterop.reachableApps(both, both, "first") { throw AssertionError() })
        assertTrue(WatchInterop.reachableApps(both, emptySet(), null) { throw AssertionError() }.isEmpty())
        assertTrue(WatchInterop.reachableApps(both, emptySet(), "gone") { throw AssertionError() }.isEmpty())
    }

    @Test fun singleWatchCanRespondAndLeavingTheScreenCancelsTheProbe() = runBlocking {
        val only = setOf("one")
        assertEquals(only, WatchInterop.reachableApps(only, emptySet(), null) { WearReceipts.Status() })
        assertNull(withTimeoutOrNull(100) {
            WatchInterop.reachableApps(only, emptySet(), null) { awaitCancellation() }
        })
    }
}
