package tk.glucodata.drivers.ottai

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class ActivationBindingOperationsTests {
    private val operations = ActivationBindingOperations()
    private val activation = 1_794_840_000_000L
    private var pending = activation

    private fun finish(bind: () -> Boolean) =
        operations.finish({ pending == activation }, bind, { pending = 0L })

    private fun unbind(released: Boolean) =
        operations.unbind({ OttaiCloudClient.UnbindResult(released) }, { pending = 0L })

    @Test fun offlineAttemptCanRetryWithOriginalStart() {
        assertFalse(finish { false })
        assertEquals(activation, pending)
        assertTrue(finish { true })
        assertEquals(0L, pending)
    }

    @Test fun successfulUnbindSuppressesQueuedBind() {
        assertTrue(unbind(true).released)
        finish { error("Cancelled bind reached the server") }
    }

    @Test fun failedUnbindKeepsPendingActivation() {
        assertFalse(unbind(false).released)
        assertEquals(activation, pending)
    }

    @Test fun unbindWaitsForRunningBindAndLeavesSensorReleased() {
        val workers = Executors.newFixedThreadPool(2)
        val binding = CountDownLatch(1)
        val unbinding = CountDownLatch(1)
        val resumeBind = CountDownLatch(1)
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            val first = workers.submit {
                finish {
                    binding.countDown()
                    check(resumeBind.await(5, SECONDS))
                    calls.add("bind")
                    false
                }
            }
            assertTrue(binding.await(5, SECONDS))
            val second = workers.submit {
                unbinding.countDown()
                operations.unbind({
                    calls.add("unbind")
                    OttaiCloudClient.UnbindResult(true)
                }, { pending = 0L })
            }
            assertTrue(unbinding.await(5, SECONDS))
            resumeBind.countDown()
            first.get(5, SECONDS)
            second.get(5, SECONDS)
            assertEquals(listOf("bind", "unbind"), calls)
            finish { error("Old retry reached the server") }
        } finally {
            resumeBind.countDown()
            workers.shutdownNow()
        }
    }
}
