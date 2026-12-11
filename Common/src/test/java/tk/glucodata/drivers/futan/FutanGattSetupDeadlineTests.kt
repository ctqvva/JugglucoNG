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
        val retire = timeout.indexOf("closeGattTransport()")
        val retry = timeout.indexOf("handler.postDelayed(reconnectRunnable")
            .takeIf { it >= 0 } ?: timeout.indexOf("recordFailedConnectAttempt(scheduleFastRetry = true")
        assertTrue(guard >= 0 && retire > guard && retry > retire)
        assertTrue(timeout.contains("handler.postDelayed(timeout, GATT_SETUP_TIMEOUT_MS)"))
        val reset = source.substringAfter("private fun resetTransport()").substringBefore("override fun softDisconnect")
        assertTrue(reset.contains("cancelGattSetupTimeout()"))
        val close = source.substringAfter("override fun onClosingGattTransport()")
            .substringBefore("override fun onServicesDiscovered")
        assertTrue(close.contains("cancelGattSetupTimeout()"))
    }
}
