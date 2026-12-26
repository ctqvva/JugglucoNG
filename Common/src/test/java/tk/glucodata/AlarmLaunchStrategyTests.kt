package tk.glucodata

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmLaunchStrategyTests {

    @Test
    fun interactiveDeviceUsesDirectLaunchOnly() {
        assertTrue(AlarmLaunchStrategy.shouldAttemptDirectStart())
        assertFalse(AlarmLaunchStrategy.shouldQueueBackup(true))
    }

    @Test
    fun lockedDeviceAttemptsDirectLaunchAndQueuesBackup() {
        assertTrue(AlarmLaunchStrategy.shouldAttemptDirectStart())
        assertTrue(AlarmLaunchStrategy.shouldQueueBackup(false))
    }

    private fun reliable(front: Boolean, unlocked: Boolean, overlay: Boolean, wear: Boolean = false, sdk: Int = 34) =
        AlarmLaunchStrategy.isDirectStartReliable(front, unlocked, wear, sdk, overlay)

    @Test
    fun anotherAppInFrontNeedsTheOverlayPermission() {
        assertFalse(reliable(front = false, unlocked = true, overlay = false))
        assertTrue(reliable(front = false, unlocked = true, overlay = true))
    }

    @Test
    fun ourOwnScreenInFrontNeedsNoPermission() {
        assertTrue(reliable(front = true, unlocked = true, overlay = false))
        assertTrue(reliable(front = true, unlocked = true, overlay = true))
    }

    @Test
    fun lockedPhoneIsNeverTrustedToADirectStart() {
        assertFalse(reliable(front = false, unlocked = false, overlay = false))
        assertFalse(reliable(front = false, unlocked = false, overlay = true))
    }

    @Test
    fun backgroundStartsWereAllowedBeforeAndroid10() {
        assertTrue(reliable(front = false, unlocked = true, overlay = false, sdk = 28))
        assertFalse(reliable(front = false, unlocked = true, overlay = false, sdk = 29))
    }

    @Test
    fun watchKeepsItsOwnRule() {
        assertTrue(reliable(front = false, unlocked = true, overlay = false, wear = true))
        assertTrue(AlarmLaunchStrategy.isWindowExpected(true, false, true))
    }

    @Test
    fun phoneNotificationIsNotHeldBackForAnUnreliableStart() {
        // startActivity() and the queue both report success although Android may drop the window.
        val expected = AlarmLaunchStrategy.isWindowExpected(true, false, false)
        assertFalse(expected)
        assertTrue(AlertDeliveryPolicy.shouldPostAlertNotification(AlertDeliveryPolicy.SYSTEM_ALARM, expected))
        assertTrue(AlarmLaunchStrategy.isWindowExpected(true, true, false))
        assertFalse(AlarmLaunchStrategy.isWindowExpected(false, true, false))
    }
}
