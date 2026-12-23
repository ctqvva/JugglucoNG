package tk.glucodata

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorOwnershipAiDexLinkTests {
    private val now = 1_800_000_000_000L
    private val staleAfter = 5L * 60L * 1000L

    @Test
    fun takesGattWhenBroadcastOnlyAndReadingsAreStale() {
        assertTrue(
            shouldTakeAiDexGattAfterBroadcastOnly(
                broadcastOnly = true,
                lastReadingAtMs = now - staleAfter,
                nowMs = now,
                staleAfterMs = staleAfter,
            ),
        )
    }

    @Test
    fun takesGattWhenBroadcastOnlyAndNoReadingHasArrived() {
        assertTrue(
            shouldTakeAiDexGattAfterBroadcastOnly(
                broadcastOnly = true,
                lastReadingAtMs = 0L,
                nowMs = now,
                staleAfterMs = staleAfter,
            ),
        )
    }

    @Test
    fun leavesFreshBroadcastsAlone() {
        assertFalse(
            shouldTakeAiDexGattAfterBroadcastOnly(
                broadcastOnly = true,
                lastReadingAtMs = now - 30_000L,
                nowMs = now,
                staleAfterMs = staleAfter,
            ),
        )
    }

    @Test
    fun doesNotForceGattWhenAlreadyOffBroadcastOnly() {
        assertFalse(
            shouldTakeAiDexGattAfterBroadcastOnly(
                broadcastOnly = false,
                lastReadingAtMs = 0L,
                nowMs = now,
                staleAfterMs = staleAfter,
            ),
        )
    }

    @Test
    fun yieldKeepsAiDexBroadcastsAndTakeBackClearsBroadcastOnly() {
        val runtime = source("Common/src/main/java/tk/glucodata/SensorOwnershipRuntime.kt")
        val release = section(runtime, "private fun release(serial: String)", "private fun resume(")
        val resume = section(runtime, "private fun resume(serial: String", "private fun nudge(")
        val nudge = section(runtime, "private fun nudge(serial: String)", "private fun resumeReleasedSensors(")

        assertTrue(release.contains("aidex.setBroadcastOnlyConnection(true)"))
        assertTrue(resume.contains("takeLocalLink(gatt)"))
        assertTrue(runtime.contains("aidex.setBroadcastOnlyConnection(false)"))
        assertTrue(nudge.contains("shouldTakeAiDexGattAfterBroadcastOnly"))
        assertTrue(nudge.contains("aidex.setBroadcastOnlyConnection(false)"))
        val phoneTake = section(runtime, "fun requestPhoneOwnership(", "fun onPeerReport(")
        assertTrue(phoneTake.contains("takeLocalLink(gatt)"))
    }

    @Test
    fun broadcastOnlyAiDexOwnershipFollowsRecentReadings() {
        val manager = source(
            "Common/src/main/java/tk/glucodata/drivers/aidex/native/ble/AiDexBleManager.kt",
        )
        assertTrue(manager.contains("override fun connectsPerReading(): Boolean = reconnect.isBroadcastOnlyMode"))
    }

    @Test
    fun ownershipPauseDoesNotFreezeBroadcastOnlyScans() {
        val manager = source(
            "Common/src/main/java/tk/glucodata/drivers/aidex/native/ble/AiDexBleManager.kt",
        )
        assertTrue(manager.contains("private fun broadcastScansBlocked(): Boolean"))
        assertTrue(manager.contains("if (reconnect.isBroadcastOnlyMode) _isPaused else stop"))
        val enableBroadcast = section(
            manager,
            "override fun setBroadcastOnlyConnection(enabled: Boolean)",
            "override fun supportsResetAction(",
        )
        assertTrue(enableBroadcast.contains("softDisconnect()"))
        assertTrue(enableBroadcast.contains("_isPaused = false"))
        val stopScan = section(manager, "private fun stopBroadcastScan(", "private fun cancelBroadcastScan(")
        val schedule = section(manager, "private fun scheduleBroadcastScan(", "private fun isPhaseLocked(")
        val alarm = section(manager, "internal fun handleBroadcastScanAlarm(", "private fun startBroadcastScan(")
        assertTrue(stopScan.contains("!broadcastScansBlocked()"))
        assertTrue(schedule.contains("broadcastScansBlocked()"))
        assertTrue(alarm.contains("broadcastScansBlocked()"))
        assertFalse(stopScan.contains("keepContinuousScanning && !stop"))
    }

    private fun source(path: String): String =
        File(repoRoot(), path).readText()
            .replace(Regex("(?s)/\\*.*?\\*/"), " ")
            .replace(Regex("(?m)//.*$"), " ")
            .replace(Regex("\\s+"), " ")

    private fun section(source: String, start: String, end: String): String {
        val at = source.indexOf(start)
        assertTrue("missing: $start", at >= 0)
        val stop = source.indexOf(end, at + start.length)
        assertTrue("missing: $end", stop >= 0)
        return source.substring(at, stop)
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/java/tk/glucodata/SuperGattCallback.java").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("Common/src not found from ${System.getProperty("user.dir")}")
    }
}
