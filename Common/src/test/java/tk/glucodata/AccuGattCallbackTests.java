package tk.glucodata;

import static android.bluetooth.BluetoothProfile.STATE_CONNECTED;
import static android.bluetooth.BluetoothProfile.STATE_DISCONNECTED;
import static org.junit.Assert.*;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattService;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, application = AccuGattCallbackTests.TestApp.class,
        shadows = {AccuGattCallbackTests.NativeStub.class, AccuGattCallbackTests.Radio.class})
public class AccuGattCallbackTests {
    public static class TestApp extends Applic {
        @Override public void onCreate() {}
    }

    @Implements(value = Natives.class, callThroughByDefault = false)
    public static class NativeStub {
        @Implementation public static void __staticInitializer__() {}
    }

    @Implements(value = BluetoothGatt.class, callThroughByDefault = false)
    public static class Radio {
        int reconnects;
        int discoveries;
        boolean accepted = true;
        boolean discoveryAccepted = true;
        boolean closed;
        boolean disconnected;
        @Implementation public BluetoothDevice getDevice() {
            return BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:01");
        }
        @Implementation public List<BluetoothGattService> getServices() { return List.of(); }
        @Implementation public boolean discoverServices() { discoveries++; return discoveryAccepted; }
        @Implementation public boolean connect() { reconnects++; return accepted; }
        @Implementation public void disconnect() { disconnected = true; }
        @Implementation public void close() { closed = true; }
    }

    private static class Driver extends AccuGattCallback {
        int replacements;
        Runnable pendingRetry;
        @Override void scheduleRetry(Runnable retry) { pendingRetry = retry; }
        Driver() { super("SYNTHETIC01", 1L); }
        @Override public boolean connectDevice(long delayMillis) { replacements++; return true; }
    }

    private final boolean originalMode = SuperGattCallback.autoconnect;
    private Driver driver;
    private BluetoothGatt gatt;
    private Radio radio;

    @Before public void start() {
        Applic.app = (Applic) RuntimeEnvironment.getApplication();
        SuperGattCallback.autoconnect = true;
        driver = new Driver();
        gatt = Shadow.newInstanceOf(BluetoothGatt.class);
        radio = Shadow.extract(gatt);
        driver.mBluetoothGatt = gatt;
        driver.watchConnectionAttempt(gatt);
    }

    @After public void stop() {
        SuperGattCallback.autoconnect = originalMode;
        driver.close();
    }

    private Object watchedAttempt() throws Exception {
        var deadline = SuperGattCallback.class.getDeclaredField("connectDeadline");
        deadline.setAccessible(true);
        var current = GattConnectDeadline.class.getDeclaredField("current");
        current.setAccessible(true);
        return current.get(deadline.get(driver));
    }

    @Test public void silencePastOneReadingIntervalReplacesTheTransport() throws Exception {
        long timeout = driver.connectionAttemptTimeoutMillis();
        assertTrue(timeout > 300_000 && timeout < driver.showtime);
        assertSame(gatt, watchedAttempt());
        var expire = SuperGattCallback.class.getDeclaredMethod("connectionAttemptExpired", BluetoothGatt.class);
        expire.setAccessible(true);
        synchronized (driver) { expire.invoke(driver, gatt); }
        assertTrue(radio.closed);
        assertNull(watchedAttempt());
        assertEquals(1, driver.replacements);
    }

    @Test public void expiredSilenceDropsTheCachedAddressForTheScanner() throws Exception {
        // The sensor rotates its resolvable private address, so a retry that redials the
        // cached one waits on an address the sensor no longer advertises. The replacement
        // attempt must go back through the scanner, which only happens when the cached
        // address is gone, and the stale device handle must go with it: checkdevice()
        // stops the shared scanner once every callback has a device.
        driver.mActiveDeviceAddress = "AA:BB:CC:DD:EE:9F";
        driver.mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:9F");
        var expire = SuperGattCallback.class.getDeclaredMethod("connectionAttemptExpired", BluetoothGatt.class);
        expire.setAccessible(true);
        synchronized (driver) { expire.invoke(driver, gatt); }
        assertTrue(radio.closed);
        assertNull(driver.mActiveDeviceAddress);
        assertNull(driver.mActiveBluetoothDevice);
        assertEquals(1, driver.replacements);
    }

    @Test public void connectionCancelsDeadlineAndInPlaceReconnectRearmsIt() throws Exception {
        driver.onConnectionStateChange(gatt, 0, STATE_CONNECTED);
        assertNull(watchedAttempt());
        assertEquals(1, radio.discoveries);
        driver.onConnectionStateChange(gatt, 0, STATE_DISCONNECTED);
        assertEquals(1, radio.reconnects);
        assertSame(gatt, watchedAttempt());
        driver.onConnectionStateChange(gatt, 0, STATE_CONNECTED);
        assertNull(watchedAttempt());
        assertEquals(2, radio.discoveries);
        assertFalse(radio.closed);
    }

    @Test public void queuedDiscoveryRetryCannotCrossReconnectOnSameGatt() {
        radio.discoveryAccepted = false;
        driver.onConnectionStateChange(gatt, 0, STATE_CONNECTED);
        Runnable oldRetry = driver.pendingRetry;
        assertNotNull(oldRetry);

        driver.onConnectionStateChange(gatt, 0, STATE_DISCONNECTED);
        driver.onConnectionStateChange(gatt, 0, STATE_CONNECTED);
        Runnable currentRetry = driver.pendingRetry;
        assertNotSame(oldRetry, currentRetry);
        assertEquals(2, radio.discoveries);

        radio.discoveryAccepted = true;
        oldRetry.run();
        assertEquals(2, radio.discoveries);
        currentRetry.run();
        assertEquals(3, radio.discoveries);
    }

    @Test public void rejectedReconnectStartsFresh() throws Exception {
        radio.accepted = false;
        driver.onConnectionStateChange(gatt, 0, STATE_DISCONNECTED);
        assertTrue(radio.closed);
        assertNull(watchedAttempt());
        assertEquals(1, driver.replacements);
    }

    @Test public void retiredCallbacksCannotCancelReplacementOrRestartOldGatt() throws Exception {
        driver.close();
        var replacement = Shadow.newInstanceOf(BluetoothGatt.class);
        driver.mBluetoothGatt = replacement;
        driver.watchConnectionAttempt(replacement);
        driver.onConnectionStateChange(gatt, 0, STATE_DISCONNECTED);
        driver.onConnectionStateChange(gatt, 0, STATE_CONNECTED);
        driver.onServicesDiscovered(gatt, BluetoothGatt.GATT_FAILURE);
        assertSame(replacement, watchedAttempt());
        driver.onConnectionStateChange(replacement, 0, STATE_CONNECTED);
        driver.onServicesDiscovered(gatt, BluetoothGatt.GATT_FAILURE);
        Radio active = Shadow.extract(replacement);
        assertFalse(active.disconnected);
        assertTrue(driver.isRssiLinkConnected(replacement));
        assertEquals(0, radio.reconnects);
        assertEquals(0, radio.discoveries);
    }

    @Test public void directConnectDoesNotWaitAnEntireReadingInterval() throws Exception {
        SuperGattCallback.autoconnect = false;
        driver.watchConnectionAttempt(gatt);
        long timeout = driver.connectionAttemptTimeoutMillis();
        assertTrue(timeout > 30_000 && timeout <= 60_000);
        assertSame(gatt, watchedAttempt());
        driver.onConnectionStateChange(gatt, 0, STATE_CONNECTED);
        assertNull(watchedAttempt());
    }

    @Test public void pausedDriverCannotRestart() throws Exception {
        driver.setPause(true);
        driver.onConnectionStateChange(gatt, 0, STATE_DISCONNECTED);
        assertNull(watchedAttempt());
        assertEquals(0, radio.reconnects);
        assertEquals(0, driver.replacements);
    }
}
