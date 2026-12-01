package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGs3V3ManagerPolicyTests {

    private class FakeTransport : SibionicsGs3V3Transport {
        var disconnected = false
        var closed = false

        override fun connect(address: String, onNotification: (ByteArray) -> Unit) = Unit

        override fun write(bytes: ByteArray, onWritten: (Boolean) -> Unit) = Unit

        override fun disconnect() {
            disconnected = true
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun stopSeamDisconnectsAndClosesTransport() {
        val transport = FakeTransport()

        SibionicsGs3V3ManagerPolicy.releaseTransport(transport)

        assertTrue(transport.disconnected)
        assertTrue(transport.closed)
    }

    @Test
    fun timeoutRunsOnlyForActiveNonStreamingSession() {
        assertTrue(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            true, false, SibionicsGs3V3Session.State.NEW,
        ))
        assertTrue(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            true, false, SibionicsGs3V3Session.State.AUTH,
        ))
        assertTrue(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            true, false, SibionicsGs3V3Session.State.INFO,
        ))
        assertFalse(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            true, false, SibionicsGs3V3Session.State.STREAMING,
        ))
        assertFalse(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            false, false, SibionicsGs3V3Session.State.AUTH,
        ))
        assertFalse(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            true, true, SibionicsGs3V3Session.State.AUTH,
        ))
        assertFalse(SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(
            true, true, SibionicsGs3V3Session.State.STREAMING,
        ))
    }

    @Test
    fun streamWatchdogExpiresOnlyIdleStreamingSessions() {
        val staleMs = SibionicsGs3V3BleManager.STREAM_STALE_MS
        assertTrue(SibionicsGs3V3ManagerPolicy.shouldExpireStream(
            SibionicsGs3V3Session.State.STREAMING, staleMs, staleMs,
        ))
        assertTrue(SibionicsGs3V3ManagerPolicy.shouldExpireStream(
            SibionicsGs3V3Session.State.STREAMING, staleMs + 1, staleMs,
        ))
        assertFalse(SibionicsGs3V3ManagerPolicy.shouldExpireStream(
            SibionicsGs3V3Session.State.STREAMING, staleMs - 1, staleMs,
        ))
        assertFalse(SibionicsGs3V3ManagerPolicy.shouldExpireStream(
            SibionicsGs3V3Session.State.STREAMING, 0, staleMs,
        ))
        listOf(
            SibionicsGs3V3Session.State.NEW,
            SibionicsGs3V3Session.State.AUTH,
            SibionicsGs3V3Session.State.INFO,
            SibionicsGs3V3Session.State.CLOCK,
            SibionicsGs3V3Session.State.READY,
            SibionicsGs3V3Session.State.ACTIVATE,
            SibionicsGs3V3Session.State.FAILED,
        ).forEach { state ->
            assertFalse(SibionicsGs3V3ManagerPolicy.shouldExpireStream(state, staleMs * 2, staleMs))
        }
    }
}
