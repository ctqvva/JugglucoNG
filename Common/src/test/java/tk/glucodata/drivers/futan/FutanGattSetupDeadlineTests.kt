package tk.glucodata.drivers.futan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FutanGattSetupDeadlineTests {
    private fun sourceOf(name: String): String {
        val relative = "src/main/java/tk/glucodata/drivers/futan/$name.kt"
        val candidates = listOf(File("Common", relative), File(relative), File("../Common", relative))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("$name.kt not found in ${candidates.map { it.path }}")
    }

    @Test
    fun setupDeadlineCoversDiscoveryAndAllNotificationSubscriptions() {
        val source = sourceOf("FutanBleManager")
        val connected = source.substringAfter("STATE_CONNECTED ->").substringBefore("STATE_DISCONNECTED ->")
        assertTrue(connected.indexOf("armGattSetupTimeout(gatt)") in 0 until connected.indexOf("gatt.discoverServices()"))
        val enableNext = source.substringAfter("private fun enableNextNotification(")
        val allSubscribed = enableNext.indexOf("notifyIndex >= NOTIFY_UUIDS.size")
        val completed = enableNext.indexOf("completeGattSetup(gatt)")
        val authenticate = enableNext.indexOf("session!!.onConnected()")
        assertTrue(allSubscribed >= 0 && completed > allSubscribed && authenticate > completed)
        assertFalse("a connected but silent GATT must not reset retry limits", connected.contains("failedAttempts = 0"))
    }

    @Test
    fun setupExpiryRetiresOnlyItsOwnGattAndDoesNotWaitForDisconnectCallback() {
        val source = sourceOf("FutanBleManager")
        val timeout = source.substringAfter("private fun armGattSetupTimeout(")
            .substringBefore("private fun cancelGattSetupTimeout(")
        val guard = timeout.indexOf("gattSetupTimeout !== this || mBluetoothGatt !== gatt")
        val retire = timeout.indexOf("retireTimedOutGatt(gatt,")
        assertTrue(guard >= 0 && retire > guard)
        assertTrue(timeout.contains("handler.postDelayed(timeout, GATT_SETUP_TIMEOUT_MS)"))
        val reset = source.substringAfter("private fun resetTransport()").substringBefore("override fun softDisconnect")
        assertTrue(reset.contains("cancelGattSetupTimeout()"))
        val close = source.substringAfter("override fun onClosingGattTransport()")
            .substringBefore("override fun onServicesDiscovered")
        assertTrue(close.contains("cancelGattSetupTimeout()"))
    }

    @Test
    fun protocolTimeoutsRetireCurrentTransportBeforeRetryAndKeepTheBudgetUntilHistoryCompletes() {
        val source = sourceOf("FutanBleManager")
        val retirement = source.substringAfter("private fun retireTimedOutGatt(")
            .substringBefore("private fun flushPendingAfterLinkLoss")
        val guard = retirement.indexOf("mBluetoothGatt !== gatt")
        val close = retirement.indexOf("closeGattTransport()")
        val reset = retirement.indexOf("resetTransport()")
        val retry = retirement.indexOf("recordFailedConnectAttempt(scheduleFastRetry = true")
        assertTrue(guard >= 0 && close > guard && reset > close && retry > reset)

        val write = source.substringAfter("private fun onWriteCompletionTimeout(")
            .substringBefore("private fun armHandshakeResponseTimeout(")
        val handshake = source.substringAfter("private fun onHandshakeResponseTimeout(")
            .substringBefore("private fun armHistoryResponseTimeout(")
        val history = source.substringAfter("FutanSession.Action.HistoryTimeout ->")
            .substringBefore("is FutanSession.Action.Interval")
        assertTrue(write.contains("retireTimedOutGatt(gatt,"))
        assertTrue(handshake.contains("retireTimedOutGatt(gatt,"))
        assertTrue(history.contains("retireTimedOutGatt(it,"))
        val setup = source.substringAfter("private fun completeGattSetup(")
            .substringBefore("private fun retireTimedOutGatt(")
        assertFalse(setup.contains("failedAttempts = 0"))
        val completed = source.substringAfter("FutanSession.Action.HistoryComplete ->")
            .substringBefore("private fun enqueue(")
        assertTrue(completed.indexOf("historyCompleted = true") in 0 until completed.indexOf("failedAttempts = 0"))
    }
}
