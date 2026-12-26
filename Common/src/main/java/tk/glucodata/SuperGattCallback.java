/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Jan 27 15:31:05 CET 2023                                                 */

package tk.glucodata;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.annotation.Keep;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import tk.glucodata.drivers.ManagedBluetoothSensorDriver;
import tk.glucodata.share.DexcomShareSettings;
import tk.glucodata.share.DexcomShareUploader;

import static android.bluetooth.BluetoothDevice.BOND_BONDED;
import static android.bluetooth.BluetoothDevice.BOND_BONDING;
import static android.bluetooth.BluetoothDevice.BOND_NONE;
import static android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_BALANCED;
import static android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_HIGH;
import static android.bluetooth.BluetoothGatt.GATT_SUCCESS;
import static android.bluetooth.BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
import static android.bluetooth.BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
import static java.util.Objects.isNull;
import static tk.glucodata.Applic.DontTalk;
import static tk.glucodata.Applic.app;
import static tk.glucodata.Applic.isWearable;
import static tk.glucodata.Applic.mgdLmult;
import static tk.glucodata.Log.doLog;
import static tk.glucodata.Log.showbytes;
import static tk.glucodata.Natives.thresholdchange;
import static tk.glucodata.SensorBluetooth.blueone;

public abstract class SuperGattCallback extends BluetoothGattCallback {
    volatile protected boolean stop = false;
    private volatile boolean retired;
    public static boolean doWearInt = false;
    public static boolean doGadgetbridge = false;
    private static final String LOG_ID = "SuperGattCallback";
    static final private int use_priority = CONNECTION_PRIORITY_HIGH;
    static boolean autoconnect = false;
    volatile String mDeviceName = null;

    protected static final UUID mCharacteristicConfigDescriptor = UUID
            .fromString("00002902-0000-1000-8000-00805f9b34fb");

    protected static final UUID mCharacteristicUUID_BLELogin = UUID.fromString("0000f001-0000-1000-8000-00805f9b34fb");
    protected static final UUID mCharacteristicUUID_CompositeRawData = UUID
            .fromString("0000f002-0000-1000-8000-00805f9b34fb");
    public static final UUID LIBRE3_DATA_SERVICE = UUID.fromString("089810cc-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID SIG_SERVICE_DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    public static final UUID LIBRE3_SECURITY_SERVICE = UUID.fromString("0898203a-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_DEBUG_SERVICE = UUID.fromString("08982400-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_BLE_LOGIN = UUID.fromString("0000f001-0000-1000-8000-00805f9b34fb");
    public static final UUID LIBRE3_CHAR_PATCH_CONTROL = UUID.fromString("08981338-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_PATCH_STATUS = UUID.fromString("08981482-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_EVENT_LOG = UUID.fromString("08981bee-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_GLUCOSE_DATA = UUID.fromString("0898177a-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_HISTORIC_DATA = UUID.fromString("0898195a-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_CLINICAL_DATA = UUID.fromString("08981ab8-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_CHAR_FACTORY_DATA = UUID.fromString("08981d24-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_SEC_CHAR_COMMAND_RESPONSE = UUID.fromString("08982198-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_SEC_CHAR_CHALLENGE_DATA = UUID.fromString("089822ce-ef89-11e9-81b4-2a2ae2dbcce4");
    public static final UUID LIBRE3_SEC_CHAR_CERT_DATA = UUID.fromString("089823fa-ef89-11e9-81b4-2a2ae2dbcce4");
    // private final UUID mCharacteristicUUID_ManufacturerNameString =
    // UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb");
    // private final UUID mCharacteristicUUID_SerialNumberString =
    // UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb");
    // private final UUID mSIGDeviceInfoServiceUUID =
    // UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    public final long starttime = System.currentTimeMillis();
    public long connectTime = 0L;
    public String SerialNumber;
    public String mActiveDeviceAddress;
    public long dataptr = 0L;
    public BluetoothDevice mActiveBluetoothDevice;
    long foundtime = 0L;
    protected volatile BluetoothGatt mBluetoothGatt;
    private volatile BluetoothGatt locallyConnectedGatt;
    // Serialised by this callback's monitor, including actual connectGatt and retirement.
    private final GattApplicationQuiescence<BluetoothGatt> applicationQuiescence = new GattApplicationQuiescence<>();
    // Publish only completed application-release evidence. Arbitration polls
    // without waiting for the driver monitor or a Bluetooth call to return.
    private static final class ApplicationReleaseSnapshot {
        final BluetoothGatt current;
        ApplicationReleaseSnapshot(BluetoothGatt current) { this.current = current; }
    }
    private volatile ApplicationReleaseSnapshot applicationReleaseSnapshot;
    private volatile boolean connectPending = false;
    private volatile ScheduledFuture<?> pendingConnectFuture = null;
    /** connectGatt() timestamp of the attempt now in flight, cleared by the first callback the
     * stack delivers for it. Zero means "already reported", so a live connection pays one
     * volatile read per callback and nothing else. */
    private volatile long connectGattAtMs = 0L;
    private final GattConnectDeadline<BluetoothGatt> connectDeadline = new GattConnectDeadline<>(
            this, (task, delay) -> {
                final ScheduledFuture<?> future = Applic.scheduler.schedule(task, delay, TimeUnit.MILLISECONDS);
                return () -> future.cancel(false);
            }, this::connectionAttemptExpired);

    /** Opt in only for drivers whose silent connect failure is covered by this deadline. */
    protected long connectionAttemptTimeoutMillis() { return 0L; }

    /** Let an opted-in driver adjust its retry policy after a silent connect attempt. */
    protected void onConnectionAttemptTimeout() { }

    protected final void watchConnectionAttempt(BluetoothGatt attempt) {
        synchronized (this) {
            if (mBluetoothGatt != attempt || stop) return;
            final long timeout = connectionAttemptTimeoutMillis();
            if (timeout > 0L) connectDeadline.arm(attempt, timeout);
        }
    }

    private void connectionAttemptExpired(BluetoothGatt attempt) {
        // The deadline holds this callback's monitor, also used for GATT replacement.
        if (mBluetoothGatt != attempt || stop || (dataptr == 0L && !allowConnectWithoutDataptr())
                || CloneSensorRegistry.isCloneSensor(SerialNumber)
                || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return;
        Log.i(LOG_ID, SerialNumber + " no connection result before deadline; retrying");
        onConnectionAttemptTimeout();
        closeGattTransport();
        connectDevice(0);
    }

    protected final synchronized boolean acceptConnectionAttemptCallback(BluetoothGatt gatt, int state) {
        if (gatt != mBluetoothGatt) {
            Log.i(LOG_ID, SerialNumber + " ignore retired connection callback");
            return false;
        }
        if (state == android.bluetooth.BluetoothProfile.STATE_CONNECTED
                || state == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
            connectDeadline.completed(gatt);
        }
        return !stop;
    }

    boolean superseded = false;
    public final int sensorgen;
    public volatile int readrssi = 9999;
    protected long sensorstartmsec;

    protected SuperGattCallback(String SerialNumber, long dataptr, int gen) {
        this.SerialNumber = SerialNumber;
        this.dataptr = dataptr;
        mActiveDeviceAddress = Natives.getDeviceAddress(dataptr, true);
        sensorstartmsec = Natives.getSensorStartmsec(dataptr);
        sensorgen = gen;
        {
            if (doLog) {
                Log.i(LOG_ID, "new SuperGattCallback " + SerialNumber + " "
                        + ((mActiveDeviceAddress != null) ? mActiveDeviceAddress : "null"));
            }
            ;
        }
        ;
    }

    @Override
    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
        observeApplicationTransportState(gatt, newState);
        if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
            locallyConnectedGatt = gatt;
        } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED
                && locallyConnectedGatt == gatt) {
            locallyConnectedGatt = null;
            WearSensorClaim.onLocalGattDisconnected(SerialNumber);
        }
    }

    /** Every physical driver's Android connection callback calls this before
     * its own stale/paused dispatch guards. The existing driver's connected
     * state and protocol cleanup remain independently owned by that driver. */
    protected final synchronized void observeApplicationTransportState(BluetoothGatt gatt, int state) {
        applicationReleaseSnapshot = null;
        final boolean changed = applicationQuiescence.observe(mBluetoothGatt, gatt,
                state == BluetoothProfile.STATE_DISCONNECTED,
                state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING);
        publishApplicationQuiescence();
        if (changed) SensorOwnershipRuntime.onSourceTransportQuiescenceChanged(SerialNumber);
    }

    /** Shared acquisition gate for the few drivers that reuse an Android GATT
     * client rather than scheduling connectGatt(). Check under the same monitor
     * as setPause and source application release. */
    protected final synchronized boolean reconnectCurrentGatt(BluetoothGatt gatt) {
        if (gatt == null || gatt != mBluetoothGatt || stop || retired
                || CloneSensorRegistry.isCloneSensor(SerialNumber)
                || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return false;
        applicationReleaseSnapshot = null;
        applicationQuiescence.connectionStarting(gatt);
        return gatt.connect();
    }

    /** Driver-owned non-GATT work (for example a private advertisement scan).
     * Ordinary shared scan dispatch and queued connectGatt already check the
     * lane's release gate. Never stop another sensor's shared scan. */
    protected void quiesceAuxiliaryAcquisition() { }

    /** Called after arbitration closes the lane's logical connection/receipt
     * gate. Pause and cancel work first, then use the driver's normal
     * nonterminal disconnect path. Completion is queried separately. */
    public final synchronized void beginApplicationRelease() {
        applicationReleaseSnapshot = null;
        applicationQuiescence.begin(mBluetoothGatt, !stop);
        try {
            setPause(true);
            quiesceAuxiliaryAcquisition();
            applicationQuiescence.localWorkQuiesced();
            disconnect();
        } finally {
            publishApplicationQuiescence();
        }
    }

    /** Called under this callback's monitor, including from terminal callbacks. */
    private void publishApplicationQuiescence() {
        final BluetoothGatt current = mBluetoothGatt;
        applicationReleaseSnapshot = applicationQuiescence.ready(current, stop, connectPending)
                ? new ApplicationReleaseSnapshot(current) : null;
    }

    public final boolean applicationReleaseComplete() {
        final ApplicationReleaseSnapshot evidence = applicationReleaseSnapshot;
        final BluetoothGatt current = mBluetoothGatt;
        return evidence != null && stop && !connectPending
                && (current == null || current == evidence.current)
                && evidence == applicationReleaseSnapshot;
    }

    /** Clear this release's evidence and restore only a pause it introduced. */
    public final synchronized boolean finishApplicationRelease() {
        applicationReleaseSnapshot = null;
        return applicationQuiescence.ownsPauseAndEnd();
    }

    /**
     * True only when this process received STATE_CONNECTED for the callback's
     * current Android GATT object. Persisted/synced driver state cannot set it.
     */
    public final boolean hasLocallyConnectedGatt() {
        final BluetoothGatt current = mBluetoothGatt;
        return current != null && locallyConnectedGatt == current;
    }

    /**
     * Mark a live reading accepted by this local BLE callback.
     *
     * Every ownership claim this device can make hangs off this one point: the
     * watch handoff, the sensor-ownership runtime, and Clone. Clone belongs here
     * rather than at the Libre callback alone, because a managed driver holding
     * a sensor over its own connection owns it just as completely, and a serial
     * left flagged as a Clone stops looking like the local sensor it is.
     */
    protected final void markLocalReadingAccepted(long sampleTimeMs) {
        // The shared receipt gate rejects invalid/duplicate samples and work
        // arriving while the lane is released or the physical adapter is off.
        // Only a new accepted measurement renews acquisition/loss evidence;
        // callers still own their independent storage and display handling.
        if (stop || retired || !SensorOwnershipRuntime.noteLocalReading(SerialNumber, sampleTimeMs)) return;
        WearSensorClaim.onLocalReadingAccepted(SerialNumber, sampleTimeMs);
        // charcha[0] is the shared "last successful glucose" slot, read by
        // shouldreconnect() and by connectionStatusOutdated() to tell a stale "Loss of
        // signal" label from a current one. The classic drivers set it from their own
        // onCharacteristicChanged; a managed driver publishes through
        // processExternalCurrentReading and never reached that line, so for those
        // sensors the slot stayed 0 and both checks read every session as if no reading
        // had ever arrived.
        charcha[0] = sampleTimeMs;
        // A reading proves a reported loss of signal is over. The timestamp above already
        // marks the old event as history for the UI; without clearing the literal the
        // diagnostic screen keeps reporting a loss that ended days ago.
        clearLossOfSignalState();
        // A reading imported over Clone is published through this same callback,
        // so accepting one is not proof this device read the sensor. Only a GATT
        // this process actually connected is, and without that check a mirrored
        // sensor cleared its own Clone flag on every import.
        if (hasLocallyConnectedGatt()) {
            CloneSensorRegistry.markLocalSensor(SerialNumber);
        }
    }

    public synchronized void disconnect() {
        connectDeadline.cancel();
        clearPendingConnect();
        final var thegatt = mBluetoothGatt;
        if (thegatt != null) {
            {
                if (doLog) {
                    Log.i(LOG_ID, "Disconnect");
                }
                ;
            }
            ;
            thegatt.disconnect();
        } else {
            {
                if (doLog) {
                    Log.i(LOG_ID, "Disconnect mBluetoothGatt==null");
                }
                ;
            }
            ;
        }
    }

    /**
     * True while something has paused this driver: the user, Clone, a handover
     * release, or teardown. Automatic switching reads it so it does not resume a
     * sensor that someone else paused.
     */
    public final boolean pauseRequested() {
        return stop;
    }

    /**
     * Whether this sensor connects only to deliver each reading and hangs up in
     * between. For those, "no connection right now" is the normal state, and
     * ownership has to be judged by recent readings instead.
     */
    public boolean connectsPerReading() {
        return false;
    }

    /** Declared interval of accepted live samples, not history rows or BLE polling. Zero is unknown. */
    public int getReadingIntervalMinutes() { return 0; }

    public synchronized void setPause(boolean pause) {
        if (!pause && retired) return;
        if (!pause) {
            applicationReleaseSnapshot = null;
            applicationQuiescence.ownsPauseAndEnd();
        }
        this.stop = pause;
        if (pause) {
            connectDeadline.cancel();
            clearPendingConnect();
        }
        if (doLog)
            Log.i(LOG_ID, "setPause " + pause);
    }

    protected final boolean isRetired() {
        return retired;
    }

    /** Permanently stops this callback instance before its transport or native data is released. */
    protected final synchronized void retireCallback() {
        retired = true;
        stop = true;
        connectDeadline.cancel();
        clearPendingConnect();
    }

    /**
     * Record the shared "Loss of signal" state. Extracted so a driver that recovers the
     * link its own way still reports it the same to the UI and the error history.
     */
    protected final void noteLossOfSignal(long now) {
        synchronized (lossStateLock) {
            final long wallNow = System.currentTimeMillis();
            constatstatusstr = SIGNAL_LOSS_STATUS;
            constatchange[1] = now;
            if (!lossRecorded) {
                lossRecorded = true;
                BleErrorHistory.record(SerialNumber, SIGNAL_LOSS_STATUS, wallNow);
            }
            if (!lossNotified && isNotificationSensor() && Applic.app != null) {
                // A status-only notification, not the optional audible loss alarm: users
                // comparing with the official app expect to see the outage even when the
                // alarm is switched off. A secondary sensor must not replace the reading of
                // the sensor that owns the ongoing notification.
                lossNotified = true;
                final long lastReading = charcha[0] != 0L ? charcha[0]
                        : (lastfoundL != 0L ? lastfoundL : Natives.lastglucosetime());
                Notify.notifySignalLoss(lastReading);
            }
            Log.i(LOG_ID, SerialNumber + " loss of signal, last reading "
                    + (charcha[0] == 0L ? "never" : (wallNow - charcha[0]) / 1000 + "s ago"));
        }
    }

    /** Clear a matching callback's loss label when an external/managed reading recovers it. */
    private static void clearCallbackLossState(String sensorSerial) {
        if (sensorSerial == null || sensorSerial.isEmpty()) return;
        for (SuperGattCallback cb : SensorBluetooth.gattcallbacks) {
            if (cb != null && cb.SerialNumber != null
                    && SensorIdentity.matches(cb.SerialNumber, sensorSerial)) {
                cb.clearLossOfSignalState();
                return;
            }
        }
    }

    /** A complete packet, or a valid reading, ends the outage that the latch describes. */
    protected final void clearLossOfSignalState() {
        synchronized (lossStateLock) {
            final String status = constatstatusstr;
            final boolean hadLossLabel = SIGNAL_LOSS_STATUS.equals(status);
            final boolean hadLoss = hadLossLabel || lossRecorded || lossNotified;
            // A GATT callback may have published a different status concurrently.
            if (hadLossLabel) CONNECTION_STATUS.compareAndSet(this, status, "");
            lossRecorded = false;
            lossNotified = false;
            if (Notify.hasSignalLoss() && isNotificationSensor()) Notify.clearSignalLoss();
            if (hadLoss) Log.i(LOG_ID, SerialNumber + " loss of signal cleared");
        }
    }

    /**
     * A main-sensor switch retires the displayed loss, but the previous owner's callback
     * may still be in the same outage. Let every callback post again on its next loss
     * check; the history entry stays latched so it is not duplicated.
     */
    static void resetLossNotificationLatches() {
        for (SuperGattCallback cb : SensorBluetooth.gattcallbacks) {
            if (cb != null) cb.lossNotified = false;
        }
    }

    /**
     * Selecting a sensor that is already in an outage must show that outage now, not wait
     * for its next periodic loss check. The caller has already made this sensor main.
     */
    static void repostLossForSelectedSensor(String serial) {
        if (serial == null || serial.isEmpty()) return;
        for (SuperGattCallback cb : SensorBluetooth.gattcallbacks) {
            if (cb == null || cb.SerialNumber == null
                    || !SensorIdentity.matches(cb.SerialNumber, serial)) continue;
            synchronized (cb.lossStateLock) {
                if (!SIGNAL_LOSS_STATUS.equals(cb.constatstatusstr)) return;
                cb.lossNotified = true;
                final long lastReading = cb.charcha[0] != 0L ? cb.charcha[0]
                        : (lastfoundL != 0L ? lastfoundL : Natives.lastglucosetime());
                Notify.notifySignalLoss(lastReading);
                return;
            }
        }
    }

    private boolean isNotificationSensor() {
        try {
            final String main = Natives.lastsensorname();
            return main != null && SerialNumber != null && SensorIdentity.matches(SerialNumber, main);
        } catch (Throwable t) {
            Log.stack(LOG_ID, SerialNumber + " isNotificationSensor", t);
            return false;
        }
    }

    /**
     * A frame arrived from the sensor that carried no usable glucose.
     *
     * charcha[1] is the shared "last failed glucose attempt" slot and the only thing
     * holding {@link #reconnect} back, so a driver that decodes its own frames has to
     * report this or a sensor talking on schedule without producing readings looks, to
     * the loss-of-signal alarm, exactly like a sensor that has gone silent.
     */
    protected final void noteLiveFrameWithoutReading(long whenMs) {
        charcha[1] = whenMs;
    }

    public boolean reconnect(long now) {
        final var old = now - showtime + 20;
        if (charcha[1] < old && connectTime < (now - 60 * 1000)) {
            try {
                if (doLog) {
                    Log.i(LOG_ID, "reconnect " + SerialNumber);
                }
                ;
                noteLossOfSignal(now);
                final var thegatt = mBluetoothGatt;
                if (thegatt != null) {
                    thegatt.disconnect();
                }
            } catch (Throwable th) {
                Log.stack(LOG_ID, "reconnect", th);
            } finally {
                return connectDevice(0);
            }
        }
        return true;
    }

    /** Human-readable name for the Android GATT status codes seen on a sensor link. */
    static String gattStatusText(int status) {
        switch (status) {
            case BluetoothGatt.GATT_SUCCESS: return "success";
            case 8: return "link timeout";
            case 19: return "peer terminated the link";
            case 22: return "local host terminated the link";
            case 133: return "GATT error";
            case 147: return "connection attempt failed";
            default: return "GATT status " + status;
        }
    }

    void setConStatus(int status) {
        setConStatus(status, true);
    }

    /** Record a drop of an established link whose callback carried no error code. */
    protected final void recordEstablishedLinkDrop(int status) {
        BleErrorHistory.record(SerialNumber, "Status=" + status, System.currentTimeMillis());
    }

    /**
     * @param durable keep the event in {@link BleErrorHistory}. A connection attempt that
     *                the driver immediately retries is transport chatter: it is worth
     *                showing while it happens, but not as the sensor's last BLE error for
     *                the next hour after the retry succeeded.
     */
    void setConStatus(int status, boolean durable) {
        if (status == BluetoothGatt.GATT_SUCCESS) {
            // A successful connection retires the transport failure that preceded it.
            final String current = constatstatusstr;
            if (current.startsWith("Status=")) CONNECTION_STATUS.compareAndSet(this, current, "");
            return;
        }
        final String statusText = "Status=" + status;
        constatstatusstr = statusText;
        if (durable) {
            BleErrorHistory.record(SerialNumber, statusText, System.currentTimeMillis());
        }
    }

    void shouldreconnect(long now) {
        final var old = now - showtime + 20;
        if (starttime < old && charcha[0] < old && connectTime < (now - 60 * 1000))
            reconnect(old);
    }

    long[] constatchange = { 0L, 0L };
    @Keep // Accessed by CONNECTION_STATUS.
    public volatile String constatstatusstr = "";
    private static final String SIGNAL_LOSS_STATUS = "Loss of signal";
    private static final AtomicReferenceFieldUpdater<SuperGattCallback, String> CONNECTION_STATUS =
            AtomicReferenceFieldUpdater.newUpdater(SuperGattCallback.class, String.class, "constatstatusstr");
    // The alert runtime can replay a cached reading while a live GATT callback
    // holds this callback's transport monitor and is about to enter the runtime.
    // Loss state must be serialized independently of the transport monitor.
    private final Object lossStateLock = new Object();
    private boolean lossRecorded = false;
    private volatile boolean lossNotified = false;
    public String handshake = "";
    long[] wrotepass = { 0L, 0L };
    long[] charcha = { 0L, 0L };

    static final long thefuture = 0x7FFFFFFFFFFFFFFFL;
    // static long oldtime = thefuture;

    long showtime = Notify.glucosetimeout;
    static long lastfoundL = 0L;

    private static final Object realtimeReadingOrderLock = new Object();
    private static String realtimeReadingSensorId = null;
    private static long realtimeReadingTimeMs = 0L;

    private static final java.util.Map<String, Long> rollbackNativeMarks = new java.util.HashMap<>();

    // Only a driver that independently confirmed a backward wall-clock step calls this.
    // Keep ordering new live events, but disregard the old native timestamp until caught up.
    protected static void resetRealtimeAfterRollback(String sensorId, long nowMs) {
        synchronized (realtimeReadingOrderLock) {
            if (realtimeReadingSensorId != null && SensorIdentity.matches(sensorId, realtimeReadingSensorId)
                    && realtimeReadingTimeMs > nowMs) {
                realtimeReadingTimeMs = 0L;
            }
            rollbackNativeMarks.remove(sensorId);
            try {
                String main = Natives.lastsensorname();
                if (main != null && SensorIdentity.matches(sensorId, main)) {
                    long previous = Natives.lastglucosetime();
                    if (previous > nowMs) rollbackNativeMarks.put(sensorId, previous);
                }
            } catch (Throwable error) {
                Log.stack(LOG_ID, "resetRealtimeAfterRollback", error);
            }
        }
    }

    static long lastfound() {
        return lastfoundL;
    }

    private static boolean acceptRealtimeReading(String sensorId, long readingTimeMs) {
        synchronized (realtimeReadingOrderLock) {
            final boolean sameInMemorySensor = realtimeReadingSensorId != null
                    && SensorIdentity.matches(sensorId, realtimeReadingSensorId);
            final long inMemoryHighWaterMs = sameInMemorySensor ? realtimeReadingTimeMs : 0L;

            long nativeHighWaterMs = 0L;
            try {
                final String nativeMainSensor = Natives.lastsensorname();
                if (nativeMainSensor != null && SensorIdentity.matches(sensorId, nativeMainSensor)) {
                    nativeHighWaterMs = Natives.lastglucosetime();
                }
            } catch (Throwable error) {
                Log.stack(LOG_ID, "acceptRealtimeReading", error);
            }

            final Long rollbackNativeMark = rollbackNativeMarks.get(sensorId);
            if (rollbackNativeMark != null) {
                if (readingTimeMs >= rollbackNativeMark) {
                    rollbackNativeMarks.remove(sensorId);
                } else if (nativeHighWaterMs == rollbackNativeMark) {
                    nativeHighWaterMs = 0L;
                }
            }
            if (!RealtimeReadingPolicy.shouldDispatch(readingTimeMs, inMemoryHighWaterMs, nativeHighWaterMs)) {
                if (doLog) {
                    Log.w(LOG_ID, "Ignoring stale realtime callback sensor=" + sensorId
                            + " time=" + readingTimeMs
                            + " inMemoryHighWater=" + inMemoryHighWaterMs
                            + " nativeHighWater=" + nativeHighWaterMs);
                }
                return false;
            }

            realtimeReadingSensorId = sensorId;
            realtimeReadingTimeMs = Math.max(readingTimeMs, inMemoryHighWaterMs);
            return true;
        }
    }

    private static long[] nextalarm = new long[10];

    static public void writealarmsuspension(int kind, short wa) {
        short prevsus = Natives.readalarmsuspension(kind);
        if (prevsus != wa) {
            Natives.writealarmsuspension(kind, wa);
            int versch = wa - prevsus;
            nextalarm[kind] += versch * 60;
        }
    }

    // New methods to handle scan data
    public void onScanResult(android.bluetooth.le.ScanResult result) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            android.bluetooth.le.ScanRecord record = result.getScanRecord();
            if (record != null) {
                byte[] bytes = record.getBytes();
                if (bytes != null)
                    onScanRecord(bytes);
            }
        }
    }

    /** Optional metadata match for advertisements without a usable local name. */
    public boolean matchScanResult(ScanResult result) {
        return false;
    }

    public void onScanRecord(byte[] scanRecord) {
        // Default empty implementation
    }

    // Optional pre-replay sync hook for drivers that can actively request
    // latest pending sensor data (Sibionics FF30 path).
    public boolean requestLatestDataForReplay() {
        return false;
    }

    protected boolean allowConnectWithoutDataptr() {
        if (this instanceof ManagedBluetoothSensorDriver managed) {
            try {
                return managed.canConnectWithoutDataptr();
            } catch (Throwable th) {
                Log.stack(LOG_ID, SerialNumber + " allowConnectWithoutDataptr", th);
            }
        }
        return false;
    }

    static final int mininterval = 55;
    static long nexttime = 0L; // secs
    /**
     * The alarm handler, typed to the shared base class so nothing in src/main names a
     * flavour class. The instance comes from GlucoseAlarmsAccess; null before the first
     * call site asks for it, and on a flavour that registered none.
     */
    public static tk.glucodata.GlucoseAlarmHandler glucosealarms = null;
    public static notGlucose previousglucose = null;
    static float previousglucosevalue = 0.0f;
    /** What {@link #previousglucosevalue} was made of; see {@link LiveReadingLanes}. */
    static volatile LiveReadingLanes previousglucosereading = null;
    public static String previousglucosesensorid = null;
    private static final ExchangeOutputPolicy exchangeOutputPolicy = new ExchangeOutputPolicy();

    static public void initAlarmTalk() {
        if (glucosealarms == null)
            glucosealarms = GlucoseAlarmsAccess.create(Applic.app);
        if (!DontTalk) {
            Talker.getvalues();
            // Only (re)create the shared Talker/TextToSpeech if none exists yet, or if the
            // existing one is demonstrably dead. This watchdog fires roughly every
            // glucosetimeout while a sensor/data-loss condition persists (potentially dozens of
            // times per hour), and unconditionally recreating the engine here was
            // destroying+rebuilding the SAME talker instance the normal periodic announcer
            // speaks through - silencing announcements for the whole outage and sometimes
            // leaving the engine mid-reinit exactly when data resumed. Confirmed in traces:
            // LossOfSensorAlarm onReceive -> new TextToSpeech -> onInit repeating every ~60s,
            // zero successful speaks for the entire outage, including stretches where fresh
            // glucose readings kept arriving the whole time.
            if (Talker.shouldtalk()) {
                // istalking() alone only proves the object reference is non-null; it says
                // nothing about whether the underlying TextToSpeech is actually bound. A talker
                // that has racked up repeated real speak failures (see Talker.needsReinit()) is
                // just as dead as a null one and needs the same recreate.
                //
                // `talker` is a plain static field that endtalk() can null from another thread
                // at any time - read it into a local once so the null-check and the
                // needsReinit() call see the same reference.
                final Talker currentTalker = talker;
                if (currentTalker == null) {
                    newtalker(null);
                } else if (!recreateForHealth(currentTalker)) {
                    // This is also the profile-switch hook (Talker.config, Settings alarm
                    // profiles, NumAlarm's scheduled switch): voice speed, pitch and speaker
                    // are per profile, and getvalues() above just reloaded them. The old
                    // unconditional recreate applied them via onInit; now that the engine is
                    // kept, push them into it here.
                    currentTalker.setvalues();
                    currentTalker.setvoice();
                    if (doLog)
                        Log.i(LOG_ID, "initAlarmTalk: talker already active, applied values");
                }
            }
        }
    }

    // When the last health-driven recreate happened (0 = never). Health recreates are
    // rate-limited by SpeakHealth.RECREATE_FLOOR_MS so a TTS service that never binds is not
    // reconstructed every couple of readings forever.
    private static volatile long lastHealthRecreateMs = 0L;

    /**
     * Recreate {@code current} if it reports itself dead and the floor since the last such
     * recreate has elapsed. Returns true when a recreate happened.
     */
    static boolean recreateForHealth(Talker current) {
        if (!current.needsReinit())
            return false;
        final long now = System.currentTimeMillis();
        if (!SpeakHealth.recreateAllowed(lastHealthRecreateMs, now)) {
            if (doLog)
                Log.i(LOG_ID, "talker needsReinit but recreate floor not elapsed, keeping it");
            return false;
        }
        lastHealthRecreateMs = now;
        newtalker(null);
        return true;
    }

    static Talker talker;
    // volatile: flipped from the settings/UI thread, read on the BLE callback thread.
    static volatile boolean dotalk = false;

    static void newtalker(Context context) {
        if (!DontTalk) {
            if (talker != null)
                talker.destruct();
            talker = new Talker(context);
        }
    }

    static void endtalk() {
        if (!DontTalk) {
            dotalk = false;
            if (talker != null) {
                talker.destruct();
                talker = null;
            }
        }
    }

    private static boolean isStandardGlucoseAlertCode(int alarm) {
        return alarm == 4 || alarm == 5 || alarm == 6 || alarm == 7 || alarm == 16 || alarm == 17 || alarm == 18
                || alarm == 19;
    }

    /**
     * Publish without storing: stock lanes need display resolution; resolved values are final.
     *
     * There is deliberately no bare-float overload. One existed and took its value as
     * resolved, so every driver that handed over the sensor's own number (AiDEX,
     * Sibionics, Ottai) skipped software calibration on the notification and the
     * alerts while the chart applied it (#479). A caller has to say which it holds.
     */
    public static void processExternalCurrentReading(String sensorSerial, LiveReadingLanes reading, float rate,
            long timmsec, int sensorgen) {
        processExternalCurrentReading(sensorSerial, reading, rate, timmsec, sensorgen, 0L);
    }

    /** Managed drivers with a known activation preserve it for the exchange feeds. */
    public static void processExternalCurrentReading(String sensorSerial, LiveReadingLanes reading, float rate,
            long timmsec, int sensorgen, long sensorStartMs) {
        if (reading == null || !reading.getHasValue() || timmsec <= 0L) {
            return;
        }
        final String resolvedSensorSerial = (sensorSerial != null && !sensorSerial.isEmpty())
                ? sensorSerial
                : Natives.lastsensorname();
        final float glucoseValue;
        if (reading.isResolved()) {
            glucoseValue = reading.getResolvedValue();
        } else {
            // These are the known incoming lanes. Room may still contain only the
            // previous minute while the driver's asynchronous write is pending.
            final var display = CurrentDisplaySource.resolveIncomingReading(reading, rate, timmsec,
                    resolvedSensorSerial, sensorgen, 0, "external-current",
                    DisplayTrendSource.TREND_WINDOW_MS, true);
            if (display != null) {
                glucoseValue = display.getPrimaryValue();
            } else {
                // Resolution failing is no reason to withhold the reading: publish the
                // sensor's own number, as the bare-float path always did.
                glucoseValue = stockPrimaryValue(reading);
                if (!Float.isFinite(glucoseValue) || glucoseValue <= 0f) {
                    return;
                }
                Log.w(LOG_ID, "processExternalCurrentReading: display resolution failed for "
                        + resolvedSensorSerial + "; publishing the stock value");
            }
        }
        if (glucosealarms == null) {
            glucosealarms = GlucoseAlarmsAccess.create(Applic.app);
        }
        final int mgdlValue = Math.round(glucoseValue * (Applic.unit == 1 ? mgdLmult : 1.0f));
        dowithglucose(resolvedSensorSerial, mgdlValue, glucoseValue, rate, 0, timmsec,
                sensorStartMs, Notify.glucosetimeout, sensorgen, reading);
    }

    private static float stockPrimaryValue(LiveReadingLanes reading) {
        final float auto = reading.getStockAuto();
        return (Float.isFinite(auto) && auto > 0.1f) ? auto : reading.getStockRaw();
    }

    private static long[] loadRecentSensorHistory(String sensorSerial, long startTimeSec) {
        long[] history = null;
        if (sensorSerial != null && !sensorSerial.isEmpty()
                && !SensorIdentity.shouldUseNativeHistorySync(sensorSerial)) {
            return null;
        }
        if (sensorSerial != null && !sensorSerial.isEmpty()) {
            try {
                history = Natives.getGlucoseHistoryForSensor(sensorSerial, startTimeSec);
            } catch (Throwable ignored) {
                history = null;
            }
            if ((history == null || history.length == 0) && sensorSerial.startsWith("X-") && sensorSerial.length() > 2) {
                try {
                    history = Natives.getGlucoseHistoryForSensor(sensorSerial.substring(2), startTimeSec);
                } catch (Throwable ignored) {
                    history = null;
                }
            }
        }
        if (history == null || history.length == 0) {
            final String current = SensorIdentity.resolveMainSensor();
            if (current != null && !current.isEmpty() && !SensorIdentity.shouldUseNativeHistorySync(current)) {
                return null;
            }
            try {
                history = Natives.getGlucoseHistory(startTimeSec);
            } catch (Throwable ignored) {
                history = null;
            }
        }
        return history;
    }

    private static final class SensorHistoryMatch {
        final long timestampMs;
        final float rawMgdl;

        SensorHistoryMatch(long timestampMs, float rawMgdl) {
            this.timestampMs = timestampMs;
            this.rawMgdl = rawMgdl;
        }
    }

    private static final long LIVE_HISTORY_MATCH_WINDOW_SEC = 60L;

    private static SensorHistoryMatch findSensorHistoryMatchNear(String sensorSerial, long timeSec) {
        long[] history = loadRecentSensorHistory(sensorSerial, timeSec - (LIVE_HISTORY_MATCH_WINDOW_SEC + 30L));
        if (history == null) {
            return null;
        }
        SensorHistoryMatch bestMatch = null;
        long bestDelta = Long.MAX_VALUE;
        for (int i = 0; i < history.length; i += 3) {
            if (i + 2 >= history.length)
                break;
            long hTime = history[i];
            long delta = Math.abs(hTime - timeSec);
            if (delta <= LIVE_HISTORY_MATCH_WINDOW_SEC && delta < bestDelta) {
                long rawVal = history[i + 2];
                float rawMgdl = rawVal > 0 ? (float) rawVal / 10.0f : Float.NaN;
                bestMatch = new SensorHistoryMatch(hTime * 1000L, rawMgdl);
                bestDelta = delta;
            }
        }
        return bestMatch;
    }

    private static float findRawMgdlNear(String sensorSerial, long timeSec) {
        final SensorHistoryMatch match = findSensorHistoryMatchNear(sensorSerial, timeSec);
        return match != null ? match.rawMgdl : Float.NaN;
    }

    private static boolean shouldUseRawAsPrimary(int viewMode) {
        // Mode 2 is Auto+Raw, not Raw-primary. Live publishing must only
        // substitute the primary value when raw is actually the primary lane.
        return viewMode == 1 || viewMode == 3;
    }

    private static boolean shouldStoreRawLane(int viewMode) {
        return viewMode == 1 || viewMode == 2 || viewMode == 3;
    }

    private static final long ROOM_MINUTE_BUCKET_MS = 60_000L;

    private static void storeLiveReadingInRoom(String sensorSerial, long timmsec, float autoMgdl, float rawMgdl,
            float rate) {
        if (sensorSerial == null || sensorSerial.isEmpty() || timmsec <= 0L) {
            return;
        }
        if ((!Float.isFinite(autoMgdl) || autoMgdl <= 0f) && (!Float.isFinite(rawMgdl) || rawMgdl <= 0f)) {
            return;
        }
        final SensorHistoryMatch match = findSensorHistoryMatchNear(sensorSerial, timmsec / 1000L);
        long storedTimestamp = match != null && match.timestampMs > 0L
                ? match.timestampMs
                : (timmsec / 1000L) * 1000L;
        if (match == null || match.timestampMs <= 0L) {
            final long latestRoomTimestamp = HistorySyncAccess.getLatestTimestampForSensor(sensorSerial);
            if (latestRoomTimestamp > 0L
                    && (latestRoomTimestamp / ROOM_MINUTE_BUCKET_MS) == (storedTimestamp / ROOM_MINUTE_BUCKET_MS)) {
                storedTimestamp = latestRoomTimestamp;
            }
        }
        final float storedAuto = (Float.isFinite(autoMgdl) && autoMgdl > 0f) ? autoMgdl : 0f;
        final float matchedRaw = match != null ? match.rawMgdl : Float.NaN;
        final float storedRaw = (Float.isFinite(rawMgdl) && rawMgdl > 0f)
                ? rawMgdl
                : ((Float.isFinite(matchedRaw) && matchedRaw > 0f) ? matchedRaw : 0f);
        HistorySyncAccess.storeCurrentReadingAsync(storedTimestamp, storedAuto, storedRaw, rate, sensorSerial);
    }

    private static void syncLegacyRoomHistoryAfterLive(String sensorSerial, long timmsec) {
        if (sensorSerial == null || sensorSerial.isEmpty() || timmsec <= 0L) {
            return;
        }
        HistorySyncAccess.syncRecentSensorFromNative(sensorSerial, timmsec);
    }

    static void dowithglucose(String SerialNumber, int mgdl, float gl, float rate, int alarm, long timmsec,
            long sensorstartmsec, long showtime, int sensorgen) {
        dowithglucose(SerialNumber, mgdl, gl, rate, alarm, timmsec, sensorstartmsec, showtime, sensorgen,
                LiveReadingLanes.stock(gl, Float.NaN));
    }

    /**
     * @param reading what {@code gl} was made of. {@code gl} itself is what the user
     *                is shown; the alert engines resolve {@code reading} instead,
     *                because CurrentDisplaySource calibrates what it is given and
     *                {@code gl} may already be calibrated (#431).
     */
    static void dowithglucose(String SerialNumber, int mgdl, float gl, float rate, int alarm, long timmsec,
            long sensorstartmsec, long showtime, int sensorgen, LiveReadingLanes reading) {

        if (gl == 0.0)
            return;
        if (glucosealarms == null) {
            Log.e(LOG_ID, "glucosealarms==null");
            return;
        }

        // Multi-sensor fix: Check if this sensor is the user-selected main sensor.
        // Non-main sensors still store data (already done before this call), but should
        // NOT trigger notifications, alarms, broadcasts, or exchange data — those should
        // only reflect the main sensor's values to avoid confusing switching behavior.
        boolean isMainSensor = true;
        // Only a resolver that named this sensor may make it the selection; the fail-open
        // defaults below let a reading through, they do not prove it is the main sensor.
        boolean resolvedAsMain = false;
        String resolvedMainName = null;
        try {
            resolvedMainName = SensorIdentity.resolveLiveMainSensor(SerialNumber);
            if (resolvedMainName != null && !resolvedMainName.isEmpty() && SerialNumber != null) {
                isMainSensor = SensorIdentity.matches(SerialNumber, resolvedMainName);
                resolvedAsMain = isMainSensor;
            }
        } catch (Throwable t) {
            // If we can't determine main sensor, default to allowing (safety)
            isMainSensor = true;
        }
        if (!isMainSensor && SensorIdentity.isGhostMainSensor(resolvedMainName)) {
            // The main sensor was removed but its callback lingered. Rebuild the roster and
            // resolve again regardless of the return value: it reports whether a connection
            // was started, not whether the roster changed.
            SensorBluetooth.reconcileGhostMainSensor();
            try {
                resolvedMainName = SensorIdentity.resolveLiveMainSensor(SerialNumber);
                resolvedAsMain = resolvedMainName != null && !resolvedMainName.isEmpty()
                        && SensorIdentity.matches(SerialNumber, resolvedMainName);
                isMainSensor = resolvedMainName == null || resolvedMainName.isEmpty() || resolvedAsMain;
            } catch (Throwable t) {
                resolvedAsMain = false;
                isMainSensor = true;
            }
        }
        if (!isMainSensor) {
            if (doLog) {
                // Reuse the resolution above. Re-calling resolveLiveMainSensor here
                // just to build the message doubled a per-reading JNI sweep
                // (Natives.activeSensors + mygatts) for every non-main reading.
                Log.i(LOG_ID, "Multi-sensor: Skipping notifications/broadcasts for non-main sensor "
                        + SerialNumber + " (liveMain=" + resolvedMainName
                        + ", selectedMain=" + Natives.lastsensorname() + ")");
            }
            // Local presentation ages independently of the primary's loss alarm.
            // Wear history is internal transport, not a notification or external
            // glucose output. Both devices need locally acquired secondary data.
            WearSync2.pushLocalTail(SerialNumber, timmsec);
            if (NotificationRefreshPolicy.isFresh(timmsec, System.currentTimeMillis(), Notify.glucosetimeout)) {
                GlucoseUpdateBroadcaster.armFreshnessDeadline(timmsec);
            }
            Applic.updatescreen();
            UiRefreshBus.requestDataRefresh();
            return;
        }
        // History/replay rows are already persisted before this method. They must not
        // move notifications, glucose alerts, or the signal-loss deadline backwards.
        if (!acceptRealtimeReading(SerialNumber, timmsec)) {
            Applic.updatescreen();
            UiRefreshBus.requestDataRefresh();
            return;
        }
        // Only an accepted main-sensor reading ends a loss warning. A historical or
        // out-of-order sample was rejected above and must not hide an active outage.
        clearCallbackLossState(SerialNumber);
        Notify.clearSignalLoss();

        // A managed main sensor's native mirror may only now exist (first reading after
        // selection), and a main re-added after removal has no selection at all. Native
        // current must follow it for the web server and watch value. Only after the
        // reading is accepted: a delayed or replayed callback must not pick the selection.
        try {
            if (CurrentSensorSelection.followMainReading(SerialNumber, resolvedAsMain) && doLog) {
                Log.i(LOG_ID, "No sensor selected; main reading adopted " + SerialNumber);
            }
        } catch (Throwable t) {
            Log.stack(LOG_ID, "followMainReading", t);
        }

        glucosealarms.setagealarm(timmsec, showtime);
        GlucoseUpdateBroadcaster.armFreshnessDeadline(timmsec);
        final var alertEvaluation = tk.glucodata.alerts.AlertRuntimeManager.INSTANCE.onNewReading(SerialNumber,
                reading, rate, timmsec, sensorgen);
        final boolean runtimeHandledStandardGlucoseAlert = alertEvaluation.getStandardGlucoseAlertHandled();
        final boolean glucoseAlertStarted = alertEvaluation.getStandardGlucoseAlertStarted();
        final long tim = timmsec / 1000L;
        boolean waiting = false;
        var sglucose = new notGlucose(timmsec, String.format(Applic.usedlocale, Notify.pureglucoseformat, gl), rate,
                sensorgen);
        previousglucose = sglucose;
        previousglucosereading = reading;
        previousglucosevalue = gl;
        previousglucosesensorid = SerialNumber;
        final var fview = Floating.floatview;
        // MainActivity.showmessage=null;
        final boolean alarmSpeechStarted = glucoseAlertStarted && !DontTalk
                && VoiceAudioTrigger.isAlarmSpeechEnabled(Applic.app);
        if (alarmSpeechStarted)
            Talker.nexttime = 0L;
        if (fview != null)
            fview.postInvalidate();

        try {

            if (runtimeHandledStandardGlucoseAlert) {
                if (isStandardGlucoseAlertCode(alarm)) {
                    if (doLog) {
                        Log.i(LOG_ID, "Ignoring native standard glucose alarm code " + alarm
                                + "; AlertRuntimeManager owns glucose alert decisions");
                    }
                    alarm = 0;
                }
            } else if (isStandardGlucoseAlertCode(alarm)) {
                if (doLog) {
                    Log.i(LOG_ID, "Ignoring native standard glucose alarm code " + alarm
                            + "; AlertRuntimeManager owns glucose alert decisions");
                }
                alarm = 0;
                Notify.onenot.normalglucose(sglucose, gl, rate, false);
            } else {
                switch (alarm) {
                    case 3:
                        waiting = true;
                    default:
                        Notify.onenot.normalglucose(sglucose, gl, rate, waiting);
                }
            }
            ;
        } catch (Throwable e) {
            Log.stack(LOG_ID, SerialNumber, e);
        }
        CustomAlertAccess.checkAndTrigger(Applic.app, reading, rate, timmsec, SerialNumber, sensorgen);
        // Opt-in forecast recording; returns at once and records off this thread.
        PredictionAnalysisAccess.onRealtimeReading(SerialNumber, timmsec);
        {
            if (doLog) {
                Log.v(LOG_ID, SerialNumber + " " + tim + " glucose=" + gl + " " + rate);
            }
            ;
        }
        ;

        Applic.updatescreen();
        UiRefreshBus.requestImmediateDataRefresh();

        if (!DontTalk) {
            final boolean autoVoiceActive = VoiceAudioTrigger.refreshAndCheckReadingSpeech(Applic.app);
            final boolean sessionPaused = VoiceAudioTrigger.isSessionPaused(Applic.app);
            if (!sessionPaused && (dotalk || autoVoiceActive) && !alarmSpeechStarted) {
                // `talker` is a plain static field that endtalk() can null from another thread
                // between the dotalk check and the deref - read it into a local once.
                final Talker currentTalker = talker;
                if (currentTalker == null) {
                    Log.e(LOG_ID, "periodic-speak-gate: dotalk set but no talker - creating");
                    newtalker(null);
                } else if (recreateForHealth(currentTalker)) {
                    // Heal a talker that is non-null but actually dead (e.g. the shared
                    // TextToSpeech got unbound by a com.google.android.tts update and never
                    // reconnected) here, on the normal announce cadence, rather than waiting on
                    // the much rarer LossOfSensorAlarm watchdog in initAlarmTalk() to notice.
                    //
                    // Skip speaking this cycle: the replacement's TextToSpeech binds
                    // asynchronously (onInit), so speaking immediately would very likely fail
                    // while it is still initializing. The next reading (normally ~1 minute
                    // later) finds a bound engine and speaks normally. If the recreate floor
                    // blocked the recreate we fall through and keep trying to speak: a refused
                    // utterance costs nothing, and a success resets the health counter.
                    Log.e(LOG_ID, "periodic-speak-gate: talker needsReinit, recreated"
                            + " and skipping speak this cycle");
                } else {
                    // Speak the calibrated display value (same source as the display,
                    // notifications, and alarm speech) rather than the raw native value.
                    final CurrentDisplaySource.Snapshot speakcurrent =
                            CurrentDisplaySource.resolveCurrent(Notify.glucosetimeout);
                    final long speakTimeMs = speakcurrent != null ? speakcurrent.getTimeMillis() : timmsec;
                    currentTalker.selspeak(speakcurrent != null
                            ? GlucoseSpeech.format(Applic.app,speakcurrent)
                            : GlucoseSpeech.format(Applic.app,sglucose.value,sglucose.rate), speakTimeMs);
                }
            }
        }
        emitExchangeOutputs(SerialNumber, gl, rate, alarm, timmsec, sensorstartmsec, tim, sensorgen,
                sglucose.value, true, null);
    }

    /**
     * Every outbound use of a reading: broadcasts, the outbound API, Nightscout
     * and LibreView through numdata, the widget, and the xDrip / Gadgetbridge /
     * WearInt targets.
     *
     * Split out of {@link #dowithglucose} so a reading that arrived from the
     * watch can travel exactly the same way. When the watch holds the sensor the
     * phone's BLE callback never runs, so none of this fired and every exchange
     * target silently stopped for as long as the watch owned the sensor.
     *
     * Deliberately excludes alarms, notifications and speech: those are wired
     * into dowithglucose and stay there, so mirroring a reading cannot produce a
     * second alarm for one the other device has already handled.
     *
     * @param pushToPeer false for a reading that came from the peer, so it is
     *                   not immediately sent back to the device it came from.
     */
    static void emitExchangeOutputs(String SerialNumber, float gl, float rate, int alarm, long timmsec,
            long sensorstartmsec, long tim, int sensorgen, String primaryText, boolean pushToPeer,
            CurrentGlucoseSource.Snapshot acceptedPeerReading) {
        final Applic app = Applic.app;
        if (app == null)
            return;
        final boolean shouldBroadcastMinuteUpdate = tim > nexttime;
        final boolean outboundApiEnabled = OutboundApiSettings.isEnabled(app);
        // Credentials and the pending queue live on the phone, so the watch never sends.
        final boolean dexcomShareEnabled = !isWearable && DexcomShareSettings.isEnabled(app);
        final boolean followerFeedEnabled = !isWearable && XdripFollowerSend.isEnabled(app);
        final boolean loopFeedEnabled = Natives.getxbroadcast() || (!isWearable && Natives.getlibrelinkused());
        final boolean shouldResolveExchangePayload =
                Natives.getJugglucobroadcast()
                || outboundApiEnabled
                || dexcomShareEnabled
                || (shouldBroadcastMinuteUpdate && (
                        loopFeedEnabled
                        || followerFeedEnabled
                        || doWearInt
                        || doGadgetbridge));
        final ExchangeGlucosePayload exchangePayload = shouldResolveExchangePayload
                ? ExchangeGlucosePayload.resolve(SerialNumber, gl, rate, timmsec, sensorgen, primaryText, acceptedPeerReading)
                : null;
        if (acceptedPeerReading != null && shouldResolveExchangePayload && exchangePayload == null) return;
        // "Collapse into chunks" thins how often every exchange destination is fed, including the
        // xDrip/xInfuus loop feed AAPS doses from. The payload is always the newest reading under
        // its own timestamp, never the last point of a completed chunk (see ExchangeUpdateGate).
        final int exchangeIntervalMinutes = DataSmoothing.exchangeThrottleIntervalMinutes(app);
        final ExchangeOutputPolicy.Decision exchangeOutputDecision = exchangeOutputPolicy.decide(
                exchangePayload != null ? exchangePayload.getSensorId() : null,
                exchangePayload != null ? exchangePayload.getTimeMillis() : 0L,
                exchangeIntervalMinutes,
                shouldBroadcastMinuteUpdate,
                Natives.getJugglucobroadcast(),
                outboundApiEnabled,
                !isWearable && doWearInt,
                !isWearable && doGadgetbridge,
                loopFeedEnabled,
                dexcomShareEnabled,
                followerFeedEnabled);
        // The loop feed shares the same payload JUGGLUCO/OUTBOUND_API get: it is resolved from the
        // same gl/rate/timmsec this call received, so reusing it can never carry a stale timestamp.
        final ExchangeGlucosePayload loopFeedPayload = exchangeOutputDecision.getSendLoopFeed()
                ? exchangePayload
                : null;

        if (exchangeOutputDecision.getSendJuggluco())
            JugglucoSend.broadcastglucose(SerialNumber, exchangePayload, alarm);
        if (exchangeOutputDecision.getSendOutboundApi())
            OutboundApi.enqueueGlucose(
                    exchangePayload.getSensorId(),
                    exchangePayload.getPrimaryText(),
                    exchangePayload.getPrimaryDisplayValue(),
                    exchangePayload.getPrimaryMgdl(),
                    exchangePayload.getRate(),
                    exchangePayload.getTimeMillis(),
                    exchangePayload.getSensorGen(),
                    exchangePayload.getAutoValue(),
                    exchangePayload.getAutoMgdl(),
                    exchangePayload.getRawValue(),
                    exchangePayload.getTrendIndex(),
                    exchangePayload.getTrendName(),
                    exchangePayload.getTrendRate(),
                    alarm);
        // Share wants the mg/dL value, never the display value, which may be mmol/L.
        if (exchangeOutputDecision.getSendDexcomShare())
            DexcomShareUploader.onLiveReading(
                    exchangePayload.getSensorId(),
                    exchangePayload.getPrimaryMgdl(),
                    exchangePayload.getTrendIndex(),
                    exchangePayload.getTimeMillis());
        // Readings travel to whichever device is not holding the sensor, so the
        // watch pushes too when it is the one reading. A reading that arrived
        // from the peer is not sent straight back.
        if (pushToPeer)
            WearSync2.pushTail(SerialNumber, timmsec);
        if (!isWearable) {
            app.numdata.sendglucose(SerialNumber, tim, gl, thresholdchange(rate), alarm | 0x10);
            GlucoseWidget.update();
            // Keep the webserver's /pebble IOB in step with the journal,
            // independent of whether any broadcast target is configured.
            JournalIobAccess.pushWatchserver(System.currentTimeMillis());
        }
        if (shouldBroadcastMinuteUpdate) {
            nexttime = tim + mininterval;
            if (!isWearable) {
                if (Natives.getlibrelinkused() && loopFeedPayload != null)
                    XInfuus.sendGlucoseBroadcast(loopFeedPayload.getSensorId(), loopFeedPayload.getPrimaryMgdl(), loopFeedPayload.getRate(), loopFeedPayload.getTimeMillis(), sensorstartmsec);
                if (exchangeOutputDecision.getSendXdripFollower())
                    XdripFollowerSend.broadcastGlucose(app, exchangePayload);
            }
            if (Natives.getxbroadcast() && loopFeedPayload != null) {
                if (doLog)
                    Log.i(LOG_ID, "xdrip send intervalMin=" + DataSmoothing.exchangeThrottleIntervalMinutes(app)
                            + " smoothMin=" + DataSmoothing.getMinutes(app)
                            + " targets=" + DataSmoothing.targets(app)
                            + " payloadAgeMs=" + (System.currentTimeMillis() - loopFeedPayload.getTimeMillis()));
                SendLikexDrip.broadcastglucose(loopFeedPayload, sensorstartmsec);
                XdripBackfill.recordLiveSent(loopFeedPayload.getSensorId(), loopFeedPayload.getTimeMillis(),
                        loopFeedPayload.getSensorGen(), sensorstartmsec);
            }
            if (!isWearable) {
                if (exchangeOutputDecision.getSendWearInt())
                    tk.glucodata.WearInt.sendglucose(exchangePayload, alarm);

                if (exchangeOutputDecision.getSendGadgetbridge())
                    Gadgetbridge.sendglucose(exchangePayload);
            }
        }

    }

    boolean stopHealth = false;
    // Set once a callback has claimed the export: with !stopHealth it marks the last claimer, so
    // a callback added later that never exports does not hold the export.
    private boolean ownsHealth = false;
    // A sensor whose last reading is older than this no longer holds the Health Connect export.
    private static final long HEALTH_OWNER_STALE_MS = 15 * 60 * 1000L;
    private static final Object HEALTH_OWNER_LOCK = new Object();

    private boolean dohealth(SuperGattCallback one) {
        if (!isWearable) {
            var blue = blueone;
            if (blue == null)
                return true; // false?
            final var gatts = blue.gattcallbacks;
            // One claim at a time: two sensors taking over from a silent owner on their own
            // threads would otherwise both pass the check and both keep the export. A leaf lock:
            // nothing below takes another.
            synchronized (HEALTH_OWNER_LOCK) {
                // A newly registered callback has never been marked stopHealth. Check
                // the current owner on every claim, including the first after setup.
                if (hasLiveHealthOwner(gatts, one))
                    return false;
                for (var el : gatts) {
                    if (el != one) {
                        el.stopHealth = true;
                        el.ownsHealth = false;
                    }
                }
                stopHealth = false;
                ownsHealth = true;
                return true;
            }
        } else {
            return false;
        }
    }

    private static boolean hasLiveHealthOwner(Iterable<SuperGattCallback> gatts, SuperGattCallback one) {
        final long now = System.currentTimeMillis();
        for (var el : gatts) {
            if (el != one && el.ownsHealth && !el.stopHealth && !el.stop && el.charcha[0] > now - HEALTH_OWNER_STALE_MS)
                return true;
        }
        return false;
    }

    /**
     * The native record this callback's readings land in, or 0 if it has none.
     * Drivers that write by name and keep no dataptr (iCan) override this.
     */
    protected long nativeSensorPtr() {
        return Natives.getsensorptr(dataptr);
    }

    protected final void exportToHealthConnect() {
        if (isWearable || !Natives.gethealthConnect() || Build.VERSION.SDK_INT < 28) {
            return;
        }
        final long sensorptr = nativeSensorPtr();
        // Checked before dohealth(): claiming the export for a sensor with nothing to hand over
        // would stop every other sensor from exporting.
        if (sensorptr == 0L) return;
        var health = HealthConnectAccess.get();
        if (health == null) return;
        synchronized (HEALTH_OWNER_LOCK) {
            if (dohealth(this)) health.writeAll(sensorptr, SerialNumber);
        }
    }

    /** Export recovered records without claiming or changing live export ownership. */
    protected final void exportHistoryToHealthConnect() {
        if (isWearable || !Natives.gethealthConnect() || Build.VERSION.SDK_INT < 28) return;
        final long sensorptr = nativeSensorPtr();
        var health = HealthConnectAccess.get();
        if (sensorptr != 0L && health != null) health.writeAll(sensorptr, SerialNumber);
    }

    /** Finish the accepted live path for a managed driver that publishes explicit lanes. */
    protected final void completeManagedLiveReading(long timestampMs) {
        markLocalReadingAccepted(timestampMs);
        // Some managed drivers establish their local receipt only after the
        // display callback. At this point the live sample has been stored.
        WearSync2.pushLocalTail(SerialNumber, timestampMs);
        charcha[0] = timestampMs;
        exportToHealthConnect();
        SensorBluetooth.othersworking(this, timestampMs);
    }

    protected void handleGlucoseResult(long res, long timmsec) {
        handleGlucoseResultInternal(res, timmsec, 0, Float.NaN);
    }

    /** Rate (mg/dL per minute) packed by native glucoselong; NaN when the sensor gave none. */
    static float packedRate(long res) {
        final short ratein = (short) ((res >> 32) & 0xFFFFL);
        return ratein == Short.MIN_VALUE ? Float.NaN : ratein / 1000.0f;
    }

    protected void handleGlucoseResult(long res, long timmsec, float preferredRawMgdl) {
        handleGlucoseResultInternal(res, timmsec, 0, preferredRawMgdl);
    }

    private void handleGlucoseResultInternal(long res, long timmsec, int retryCount, float preferredRawMgdl) {
        // int glumgdl = (int) (res & 0xFFFFFFFFL);
        int glumgL = (int) (res & 0xFFFFFFFFL);
        int alarm = (int) ((res >> 48) & 0xFFL);
        float rate = packedRate(res);
        final boolean liveRoomStorage = this instanceof ManagedBluetoothSensorDriver managed
                && managed.managesLiveRoomStorage()
                && SerialNumber != null
                && !SerialNumber.isEmpty();

        // Check viewMode early - RAW modes may have data even when calibrated glucose is 0
        int viewMode = Natives.getViewMode(dataptr);
        boolean isRawMode = (viewMode == 1 || viewMode == 3);
        // Applied unless the driver has already folded the user's calibration
        // into the value itself — see LiveCalibrationPolicy. Managing its own
        // Room rows is not the same thing.
        final boolean shouldApplyGenericLiveCalibration = LiveCalibrationPolicy.appliesGenericCalibration(
                this instanceof ManagedBluetoothSensorDriver managed && managed.integratesUserCalibration(isRawMode));
        boolean shouldUseRawAsPrimary = shouldUseRawAsPrimary(viewMode);
        boolean hasPreferredRawLane = Float.isFinite(preferredRawMgdl) && preferredRawMgdl > 0f;
        boolean shouldStoreRawLane = hasPreferredRawLane || shouldStoreRawLane(viewMode);

        // In RAW mode with zero calibrated glucose, try to get raw from history
        // This handles warmup period where algorithm returns 0 but raw data exists
        if (glumgL == 0 && isRawMode) {
            long timeSec = timmsec / 1000L;
            final float rawMgdl = (Float.isFinite(preferredRawMgdl) && preferredRawMgdl > 0f)
                    ? preferredRawMgdl
                    : findRawMgdlNear(SerialNumber, timeSec);
            if (Float.isFinite(rawMgdl) && rawMgdl > 0f) {
                // Found raw value - use it even though calibrated is 0
                int mgdlToUse = (int) Math.round(rawMgdl);
                float glucoseToUse = rawMgdl;
                if (Applic.unit == 1) {
                    glucoseToUse = glucoseToUse / (float) mgdLmult;
                }
                if (liveRoomStorage) {
                    storeLiveReadingInRoom(SerialNumber, timmsec, 0f, rawMgdl, rate);
                } else {
                    syncLegacyRoomHistoryAfterLive(SerialNumber, timmsec);
                }
                final LiveReadingLanes reading = LiveReadingLanes.stock(Float.NaN, glucoseToUse);
                if (shouldApplyGenericLiveCalibration) {
                    glucoseToUse = CalibrationAccess.getCalibratedValue(glucoseToUse, timmsec, true, false, SerialNumber);
                    mgdlToUse = (int) Math.round(glucoseToUse * (Applic.unit == 1 ? mgdLmult : 1.0f));
                }

                if (doLog) {
                    Log.i(LOG_ID, "RAW mode during warmup: using raw=" + glucoseToUse + " mgdl=" + mgdlToUse);
                }

                markLocalReadingAccepted(timmsec);
                dowithglucose(SerialNumber, mgdlToUse, glucoseToUse, rate, alarm, timmsec, sensorstartmsec, showtime,
                        sensorgen, reading);
                charcha[0] = timmsec;

                exportToHealthConnect();
                SensorBluetooth.othersworking(this, timmsec);
                return;
            }
            // No raw found yet - retry if possible
            if (retryCount < 3) {
                if (doLog) {
                    Log.i(LOG_ID, "RAW mode: no raw value found, retrying (" + (retryCount + 1) + "/3)...");
                }
                Applic.scheduler.schedule(
                        () -> handleGlucoseResultInternal(res, timmsec, retryCount + 1, preferredRawMgdl),
                        200,
                        TimeUnit.MILLISECONDS);
                return;
            }
        }

        if (glumgL != 0) {
            if (doLog) {
                Log.i(LOG_ID, SerialNumber + " alarm=" + alarm);
            }
            ;

            final float gl = Applic.unit == 1 ? glumgL / (mgdLmult * 10.0f) : glumgL / 10.0f;

            // LOGIC TO USE RAW VALUE IF VIEWMODE SPECIES SO
            float glucoseToUse = gl;
            int mgdlToUse = (int) Math.round(glumgL / 10.0f);
            final float autoMgdl = glumgL / 10.0f;
            float rawMgdl = Float.NaN;

            if (shouldStoreRawLane) {
                long timeSec = timmsec / 1000L;
                rawMgdl = (Float.isFinite(preferredRawMgdl) && preferredRawMgdl > 0f)
                        ? preferredRawMgdl
                        : findRawMgdlNear(SerialNumber, timeSec);
                boolean found = Float.isFinite(rawMgdl) && rawMgdl > 0f;
                if (shouldUseRawAsPrimary && found) {
                    mgdlToUse = (int) Math.round(rawMgdl);
                    float glVal = rawMgdl;
                    if (Applic.unit == 1) {
                        glVal = glVal / (float) mgdLmult;
                    }
                    glucoseToUse = glVal;
                    if (doLog) {
                        Log.i(LOG_ID, "Using RAW value: " + glucoseToUse + " (mgdl: " + mgdlToUse + ")");
                    }
                }
                if (shouldUseRawAsPrimary && !found && retryCount < 3) {
                    if (doLog) {
                        Log.i(LOG_ID, "History lookup failed, retrying (" + (retryCount + 1) + "/3)...");
                    }
                    Applic.scheduler.schedule(() -> handleGlucoseResultInternal(res, timmsec, retryCount + 1, preferredRawMgdl), 200,
                            TimeUnit.MILLISECONDS);
                    return;
                }
            }

            if (liveRoomStorage) {
                storeLiveReadingInRoom(SerialNumber, timmsec, autoMgdl, rawMgdl, rate);
            } else {
                syncLegacyRoomHistoryAfterLive(SerialNumber, timmsec);
            }

            final LiveReadingLanes reading = LiveReadingLanes.stock(gl, Float.isFinite(rawMgdl) && rawMgdl > 0f
                    ? (Applic.unit == 1 ? rawMgdl / (float) mgdLmult : rawMgdl)
                    : Float.NaN);
            if (shouldApplyGenericLiveCalibration) {
                glucoseToUse = CalibrationAccess.getCalibratedValue(glucoseToUse, timmsec, isRawMode, false, SerialNumber);
                mgdlToUse = (int) Math.round(glucoseToUse * (Applic.unit == 1 ? mgdLmult : 1.0f));
            }

            markLocalReadingAccepted(timmsec);
            dowithglucose(SerialNumber, mgdlToUse, glucoseToUse, rate, alarm, timmsec, sensorstartmsec, showtime,
                    sensorgen, reading);

            charcha[0] = timmsec;

            exportToHealthConnect();
            SensorBluetooth.othersworking(this, timmsec);
        } else {
            {
                if (doLog) {
                    Log.i(LOG_ID, SerialNumber + " onCharacteristicChanged: Glucose failed");
                }
                ;
            }
            ;
            charcha[1] = timmsec;
        }
    }

    public void searchforDeviceAddress() {
        {
            if (doLog) {
                Log.i(LOG_ID, SerialNumber + " searchforDeviceAddress()");
            }
            ;
        }
        ;
        // setDeviceAddress(null);
        foundtime = 0L;
        mActiveDeviceAddress = null;
    }

    String getinfo() {
        if (dataptr == 0L) return "";
        return localizeSensorStatus(Natives.getsensortext(dataptr));
    }

    /** Localize the native status literals used by the sensor-info screens. */
    static String localizeSensorStatus(String text) {
        if (text == null || text.isEmpty()) return "";
        final tk.glucodata.ui.LegacySensorStatusText kind =
                tk.glucodata.ui.LegacySensorStatusPolicyKt.classifyLegacySensorStatus(text);
        if (kind == tk.glucodata.ui.LegacySensorStatusText.Other) return text;
        final android.content.Context app = Applic.app;
        if (app == null) return text;
        if (kind == tk.glucodata.ui.LegacySensorStatusText.SensorError) {
            return app.getString(tk.glucodata.R.string.sensor_error);
        }
        if (kind == tk.glucodata.ui.LegacySensorStatusText.ReplaceSensor) {
            return app.getString(tk.glucodata.R.string.sensor_replace);
        }
        if (kind == tk.glucodata.ui.LegacySensorStatusText.ScanSensor) {
            return app.getString(tk.glucodata.R.string.sensor_scan_needed);
        }
        if (kind == tk.glucodata.ui.LegacySensorStatusText.SensorEnded) {
            return app.getString(tk.glucodata.R.string.sensor_ended);
        }
        if (kind == tk.glucodata.ui.LegacySensorStatusText.WarmingUp) {
            return app.getString(tk.glucodata.R.string.sensor_warming_up);
        }
        return text;
    }

    public long resetdataptr() {
        if (constatchange[1] < constatchange[0]) {
            constatchange[1] = System.currentTimeMillis();
            constatstatusstr = "resetdataptr";
        }
        Natives.freedataptr(dataptr);
        close();
        dataptr = Natives.getdataptr(SerialNumber);
        mActiveDeviceAddress = Natives.getDeviceAddress(dataptr, true);
        return dataptr;
    }

    public void setDevice(BluetoothDevice device) {

        mActiveBluetoothDevice = device;
        if (device != null) {
            String address = device.getAddress();
            {
                if (doLog) {
                    Log.i(LOG_ID, SerialNumber + " setDevice(" + address + ")");
                }
                ;
            }
            ;
            setDeviceAddress(address);
        } else {
            {
                if (doLog) {
                    Log.i(LOG_ID, SerialNumber + " setDevice(null)");
                }
                ;
            }
            ;
            setDeviceAddress(null);
        }
    }

    public void setDeviceAddress(String address) {
        {
            if (doLog) {
                Log.i(LOG_ID, SerialNumber + " " + "setDeviceAddress(" + address + ")");
            }
            ;
        }
        ;
        mActiveDeviceAddress = address;
        Natives.setDeviceAddress(dataptr, address);
    }

    /**
     * Drop a callback object without releasing its native data. Used when a callback turns
     * out to be a duplicate of a live one: both were resolved from the same sensor, so they
     * share a dataptr, and {@link #free()} would hand the running callback's
     * SensorGlucoseData back to the allocator — taking that sensor's history with it.
     */
    synchronized void discard() {
        retireCallback();
        if (doLog) {
            Log.i(LOG_ID, "discard " + SerialNumber);
        }
        close();
        dataptr = 0L;
    }

    synchronized void free() {
        retireCallback();
        {
            if (doLog) {
                Log.i(LOG_ID, "free " + SerialNumber);
            }
            ;
        }
        ;
        close();
        releaseNativeData();
        // sensorbluetooth=null;
    }

    /** Free the native wrapper. A driver that writes to it from another thread guards this. */
    protected void releaseNativeData() {
        Natives.freedataptr(dataptr);
        dataptr = 0L;
    }

    public boolean streamingEnabled() {// TODO: libre3?
        return Natives.askstreamingEnabled(dataptr);
    }

    public void finishSensor() {
        Natives.finishSensor(dataptr);
    }

    public void close() {
        closeGattTransport();
    }

    /** A GATT is about to be closed, whichever entry point closes it. */
    protected void onClosingGattTransport() { }

    /** Close only the current Android GATT transport, without invoking a
     * managed driver's terminal close override. */
    public final synchronized void closeGattTransport() {
        applicationReleaseSnapshot = null;
        connectDeadline.cancel();
        clearPendingConnect();
        {
            if (doLog) {
                Log.i(LOG_ID, "close " + SerialNumber);
            }
            ;
        }
        ;
        var tmpgatt = mBluetoothGatt;
        mBluetoothGatt = null;
        if (tmpgatt != null) {
            boolean clientClosed = false;
            try {
                onClosingGattTransport();
                if (locallyConnectedGatt == tmpgatt) {
                    locallyConnectedGatt = null;
                    WearSensorClaim.onLocalGattDisconnected(SerialNumber);
                }
                try { tmpgatt.disconnect(); }
                finally {
                    tmpgatt.close();
                    clientClosed = true;
                }
            } catch (Throwable se) {
                var mess = se.getMessage();
                mess = mess == null ? "" : mess;
                String uit = ((Build.VERSION.SDK_INT > 30)
                        ? Applic.getContext().getString(R.string.turn_on_nearby_devices_permission)
                        : mess);
                Applic.Toaster(uit);
                Log.stack(LOG_ID, SerialNumber + " " + "BluetoothGatt.close()", se);
            } finally {
                final boolean changed = applicationQuiescence.retired(tmpgatt, clientClosed);
                publishApplicationQuiescence();
                if (changed) SensorOwnershipRuntime.onSourceTransportQuiescenceChanged(SerialNumber);
            }
        } else {
            {
                if (doLog) {
                    Log.i(LOG_ID, "close mBluetoothGatt==null");
                }
                ;
            }
            ;
            publishApplicationQuiescence();
        }

    }

    /**
     * Connect mode for this sensor's GATT connections.
     * <p>
     * The backing field is one application-wide static that the {@link SensorBluetooth}
     * constructor overwrites from {@code Natives.getAndroid13()}, so until this hook existed a
     * driver had no say at all: every one of the 103 connect attempts logged during the
     * 2026-08-01 jamming storm (52 + 51, two Ottai sensors) used autoConnect=true and not one
     * used false. Whether a direct connect would do better on any particular peripheral was
     * unmeasured — see {@link #noteFirstGattCallback} for the number that would decide it — so
     * every driver inherited the user's setting here.
     * <p>
     * The Anytime driver is the one exception, and only because that number came in: a CT5 told
     * to go low-power is unreachable between its 3-minute pushes, where a direct connect can only
     * spend Android's 30-second timer and report status 147. It overrides this to fall back to
     * autoConnect once an attempt has actually timed out; every other driver still has nothing
     * deciding between the modes and keeps inheriting the setting.
     */
    protected boolean useAutoConnect() {
        return autoconnect;
    }

    private void armConnectCallbackLatency() {
        connectGattAtMs = System.currentTimeMillis();
    }

    /**
     * Time from connectGatt() to the first callback the stack delivered for that attempt, and the
     * mode it was asked for. Comparing autoConnect=true against false needs this number and the
     * app has never recorded it: the 2026-08-01 logs show how long an outage lasted but not how
     * long a connect took to produce its first sign of life, which is the part the two modes
     * differ in.
     * <p>
     * Subclasses have to call this from their own onConnectionStateChange — that is in practice
     * the first callback of an attempt, and no driver except AiDex chains to super, so the base
     * class cannot funnel it. They call it first, above their own staleness guards, so the gatt
     * is taken here instead: a late callback from a retired GATT belongs to an earlier attempt,
     * and letting it consume the timestamp would publish its age against the attempt in flight —
     * corrupting exactly the number this exists to collect, in the drivers with the most
     * retired-GATT churn. A null mBluetoothGatt is the window between connectGatt() returning and
     * the driver storing it, and that attempt IS the one being timed.
     */
    protected final void noteFirstGattCallback(String which, BluetoothGatt gatt) {
        final long started = connectGattAtMs;
        if (started == 0L)
            return;
        final BluetoothGatt current = mBluetoothGatt;
        if (current != null && gatt != null && gatt != current)
            return;
        connectGattAtMs = 0L;
        if (doLog) {
            Log.i(LOG_ID, SerialNumber + " first GATT callback " + which + " "
                    + (System.currentTimeMillis() - started) + "ms after connectGatt autoConnect="
                    + useAutoConnect());
        }
    }

    private Runnable getConnectDevice() {
        var cb = this;
        if (cb.mBluetoothGatt != null) {
            // FIX: mBluetoothGatt != null does NOT mean "connected" - it means
            // "we have a GATT object reference". After disconnect(), mBluetoothGatt
            // stays non-null even though the connection is dead. Force close any
            // stale reference to allow reconnection (fixes Sibionics 1 CN reconnect bug).
            if (doLog)
                Log.d(LOG_ID, SerialNumber + " getConnectDevice: clearing stale mBluetoothGatt");
            closeGattTransport();
        }
        if (cb.mActiveDeviceAddress == null || cb.mActiveBluetoothDevice == null) {
            {
                if (doLog) {
                    Log.i(LOG_ID, SerialNumber + " " + "cb.mActiveBluetoothDevice == null");
                }
            }
            if (blueone != null) {
                blueone.scanStarter(0);
            }
            foundtime = 0L;
            return null;
        }
        return () -> {
            synchronized (cb) {
            markConnectRunnableStarted();
            try {
            {
                if (doLog) {
                    Log.i(LOG_ID, "getConnectDevice Runnable " + SerialNumber);
                }
                ;
            }
            ;
            if (stop || CloneSensorRegistry.isCloneSensor(SerialNumber)
                    || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)
                    || (dataptr == 0L && !allowConnectWithoutDataptr())) {
                if (doLog) {
                    Log.i(LOG_ID, SerialNumber + " getConnectDevice: cancelled (stop=" + stop
                            + ", clone=" + CloneSensorRegistry.isCloneSensor(SerialNumber)
                            + ", ownershipReleased=" + SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)
                            + ", dataptr=" + dataptr + ")");
                }
                return;
            }
            var device = cb.mActiveBluetoothDevice;
            var sensorbluetooth = blueone;
            if (sensorbluetooth == null) {
                Log.e(LOG_ID, SerialNumber + " " + "sensorbluetooth==null");
                return;
            }
            if (!sensorbluetooth.bluetoothIsEnabled()) {
                Log.e(LOG_ID, SerialNumber + " " + "!sensorbluetooth.bluetoothIsEnabled()");
                return;
            }
            if (device == null) {
                Log.e(LOG_ID, SerialNumber + " " + "device==null");
                return;
            }

            if (cb.mBluetoothGatt != null) {
                {
                    if (doLog) {
                        Log.d(LOG_ID, SerialNumber + " cb.mBluetoothGatt!=null");
                    }
                    ;
                }
                ;
                return;
            }
            var devname = device.getName();
            if (devname != null)
                mDeviceName = devname;
            if (doLog) {
                {
                    if (doLog) {
                        Log.d(LOG_ID, SerialNumber + " Try connection to " + device.getAddress() + " " + devname
                                + " autoconnect=" + cb.useAutoConnect());
                    }
                    ;
                }
                ;
            }
            try {
                cb.armConnectCallbackLatency();
                if (isWearable) {
                    cb.mBluetoothGatt = device.connectGatt(Applic.app, cb.useAutoConnect(), cb,
                            BluetoothDevice.TRANSPORT_LE);
                    cb.setGattOptions(cb.mBluetoothGatt);
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        cb.mBluetoothGatt = device.connectGatt(Applic.app, cb.useAutoConnect(), cb,
                                BluetoothDevice.TRANSPORT_LE);
                    } else {
                        cb.mBluetoothGatt = device.connectGatt(Applic.app, cb.useAutoConnect(), cb);
                    }
                }

                watchConnectionAttempt(cb.mBluetoothGatt);
                // requestConnectionPriority() needs an established connection (and registered
                // clientIf); drivers apply setpriority() once STATE_CONNECTED arrives.
                {
                    if (doLog) {
                        Log.i(LOG_ID, SerialNumber + " after connectGatt =" + cb.mBluetoothGatt);
                    }
                    ;
                }
                ;
                // cb.mBluetoothGatt.connect();
                connectTime = System.currentTimeMillis();
            } catch (SecurityException se) {
                var mess = se.getMessage();
                mess = mess == null ? "" : mess;
                String uit = ((Build.VERSION.SDK_INT > 30)
                        ? Applic.getContext().getString(R.string.turn_on_nearby_devices_permission)
                        : mess);
                Applic.Toaster(uit);

                Log.stack(LOG_ID, SerialNumber + " " + "connectGatt", se);
            } catch (Throwable e) {
                Log.stack(LOG_ID, SerialNumber + " " + "connectGatt", e);

            }
            } finally {
                clearPendingConnect();
            }
            }
        };
    }

    private synchronized void markConnectRunnableStarted() {
        pendingConnectFuture = null;
    }

    protected synchronized boolean connectScheduled() {
        return connectPending;
    }

    /** Hook for subclasses holding a handoff wake lock across a scheduled connect. */
    protected void pendingConnectEnded() {
    }

    private synchronized void clearPendingConnect() {
        final boolean wasPending = connectPending;
        connectPending = false;
        if (pendingConnectFuture != null) {
            pendingConnectFuture.cancel(false);
            pendingConnectFuture = null;
        }
        if (wasPending) {
            pendingConnectEnded();
        }
    }

    public synchronized boolean connectDevice(long delayMillis) {
        if (doLog) {
            Log.i(LOG_ID, "connectDevice(" + delayMillis + ") " + SerialNumber);
        }
        ;
        if (stop || CloneSensorRegistry.isCloneSensor(SerialNumber)
                || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)
                || (dataptr == 0L && !allowConnectWithoutDataptr())) {
            return false;
        }
        if (connectPending) {
            if (doLog) {
                Log.i(LOG_ID, "connectDevice skipped, connect already pending for " + SerialNumber);
            }
            return true;
        }
        Runnable connect = getConnectDevice();
        if (connect == null)
            return false;
        connectPending = true;
        pendingConnectFuture = Applic.scheduler.schedule(connect, delayMillis, TimeUnit.MILLISECONDS);
        /*
         * if(delayMillis>0)
         * Applic.app.getHandler().postDelayed(connect, delayMillis);
         * else
         * Applic.app.getHandler().post(connect);
         */
        return true;
    }

    private boolean used_priority = false;

    @SuppressLint("MissingPermission")
    protected void setpriority(BluetoothGatt bluegatt) {
        if (bluegatt != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                if (Natives.getpriority()) {
                    bluegatt.requestConnectionPriority(use_priority);
                    {
                        if (doLog) {
                            Log.i(LOG_ID, "requestConnectionPriority HIGH");
                        }
                        ;
                    }
                    ;
                    used_priority = true;
                } else {
                    if (used_priority) {
                        bluegatt.requestConnectionPriority(CONNECTION_PRIORITY_BALANCED);
                        {
                            if (doLog) {
                                Log.i(LOG_ID, "requestConnectionPriority LOW");
                            }
                            ;
                        }
                        ;
                        used_priority = false;
                    }
                }
            }
        } else {
            Log.e(LOG_ID, SerialNumber + " " + "setpriority BluetoothGatt==null");
        }
    }

    /**
     * Hidden framework callback (BluetoothGattCallback#onConnectionUpdated, present since
     * Android O but absent from the SDK stubs — hence no @Override). The stack invokes it
     * after every LL connection-parameter update, including ones the peripheral requested,
     * so it is the only signal that a sensor renegotiated away from the fast interval the
     * app asked for. Signature must stay exactly this for runtime dispatch to bind.
     *
     * No compiled call site reaches it, so R8 deleted it outright from every release build ever
     * shipped -- the framework called it 210 times into app1 and 207 into app2 during the
     * 2026-08-01 storm and not one "conn params" line was written. @Keep plus the matching rule
     * in proguard-rules.my; both, because the rule can drift and the annotation cannot.
     */
    @Keep
    public void onConnectionUpdated(BluetoothGatt gatt, int interval, int latency, int timeout, int status) {
        noteFirstGattCallback("onConnectionUpdated", gatt);
        onConnectionParamsUpdated(gatt, interval, latency, timeout, status);
    }

    /** SDK-visible relay of the hidden onConnectionUpdated; drivers override this one. */
    public void onConnectionParamsUpdated(BluetoothGatt gatt, int interval, int latency, int timeout, int status) {
    }

    boolean disableNoCheck(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        gatt.setCharacteristicNotification(ch, false);
        BluetoothGattDescriptor descriptor = ch.getDescriptor(mCharacteristicConfigDescriptor);
        if (!descriptor.setValue(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)) {
            Log.e(LOG_ID, SerialNumber + " " + "descriptor.setValue())  failed");
            return false;
        }
        return gatt.writeDescriptor(descriptor);
    }

    boolean disablenotification(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        if (isNull(gatt)) {
            return false;
        }
        if (isNull(ch))
            return false;
        try {
            return disableNoCheck(gatt, ch);
        } catch (Throwable th) {
            Log.stack(LOG_ID, "disablenotification", th);
            return false;
        }
    }

    protected final boolean enableNotification(BluetoothGatt bluetoothGatt1,
            BluetoothGattCharacteristic bluetoothGattCharacteristic) {
        return enableNotificationnote(SerialNumber, bluetoothGatt1, bluetoothGattCharacteristic);
    }

    protected final boolean enableIndication(BluetoothGatt bluetoothGatt1,
            BluetoothGattCharacteristic bluetoothGattCharacteristic) {
        return enableIndicationnote(SerialNumber, bluetoothGatt1, bluetoothGattCharacteristic);
    }

    static boolean enableNotificationnote(String note, BluetoothGatt bluetoothGatt1,
            BluetoothGattCharacteristic bluetoothGattCharacteristic) {
        return enableGattDescriptornote(note, bluetoothGatt1, bluetoothGattCharacteristic, ENABLE_NOTIFICATION_VALUE);
    }

    static boolean enableIndicationnote(String note, BluetoothGatt bluetoothGatt1,
            BluetoothGattCharacteristic bluetoothGattCharacteristic) {
        return enableGattDescriptornote(note, bluetoothGatt1, bluetoothGattCharacteristic, ENABLE_INDICATION_VALUE);
    }

    protected boolean enableGattDescriptor(BluetoothGatt bluetoothGatt1,
            BluetoothGattCharacteristic bluetoothGattCharacteristic, byte[] type) {
        return enableGattDescriptornote(SerialNumber, bluetoothGatt1, bluetoothGattCharacteristic, type);
    }

    @SuppressLint("MissingPermission")
    static boolean enableGattDescriptornote(String note, BluetoothGatt bluetoothGatt1,
            BluetoothGattCharacteristic bluetoothGattCharacteristic, byte[] type) {
        try {
            BluetoothGattDescriptor descriptor = bluetoothGattCharacteristic
                    .getDescriptor(mCharacteristicConfigDescriptor);
            if (!descriptor.setValue(type)) {
                Log.e(LOG_ID, note + " " + "descriptor.setValue())  failed");
                return false;
            }
            final int originalWriteType = bluetoothGattCharacteristic.getWriteType();
            bluetoothGattCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            var success = bluetoothGatt1.writeDescriptor(descriptor);
            bluetoothGattCharacteristic.setWriteType(originalWriteType);
            if (!success) {
                Log.e(LOG_ID, note + " " + "bluetoothGatt1.writeDescriptor(descriptor))  failed");
                return success;
            }
            if (doLog) {
                showbytes(LOG_ID + " " + note + " " + "enableNotification ", type);
            }
            ;
            if (!bluetoothGatt1.setCharacteristicNotification(bluetoothGattCharacteristic, type[0] != 0)) {
                Log.e(LOG_ID, note + " " + "setCharacteristicNotification("
                        + bluetoothGattCharacteristic.getUuid().toString() + ",true) failed");
                return false;
            }
            return success;
        } catch (Throwable th) {
            Log.stack(LOG_ID, "enableGattDescriptor", th);
            return false;
        }
    }

    protected final boolean asknotification(BluetoothGattCharacteristic charac) {
        return enableNotification(mBluetoothGatt, charac);
    }

    public boolean matchDeviceName(String deviceName, String address) {
        return false;
    }

    public UUID getService() {
        return null;
    }

    /**
     * False for sources that never use a Bluetooth device, such as network followers. The
     * shared scan neither filters for them nor waits for them to be found.
     */
    public boolean usesBluetoothDiscovery() {
        return true;
    }

    public void bonded() {
    }

    /**
     * ACTION_PAIRING_REQUEST for this callback's device. Return true after answering it
     * (setPin), so the system pairing dialog is suppressed.
     */
    public boolean pairingRequest() {
        return false;
    }

    public String mygetDeviceName() {
        if (mDeviceName != null)
            return mDeviceName;
        final var device = mActiveBluetoothDevice;
        if (device != null) {
            var name = device.getName();
            if (name != null)
                return name;
        }
        if (mActiveDeviceAddress != null)
            return mActiveDeviceAddress;
        return "?";
    }

    public void setGattOptions(BluetoothGatt gatt) {
        {
            if (doLog) {
                Log.i(LOG_ID, "setGattOptions(BluetoothGatt gatt) empty");
            }
            ;
        }
        ;
    }

    @Override
    public void onPhyUpdate(BluetoothGatt gatt, int txPhy, int rxPhy, int status) {
        noteFirstGattCallback("onPhyUpdate", gatt);
        {
            if (doLog) {
                Log.i(LOG_ID, "onPhyUpdate txPhy=" + txPhy + " rxPhy=" + rxPhy + " status=" + status);
            }
            ;
        }
        ;
    }

    private static final long RSSI_CALLBACK_TIMEOUT_MS = 5_000L;
    private static final RssiReadQueue<BluetoothGatt> rssiReads = new RssiReadQueue<>(
            work -> Applic.scheduler.execute(work),
            timeout -> Applic.scheduler.schedule(timeout, RSSI_CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS));

    /** The Sensors screen requests optional telemetry. Drivers with their own cadence can opt out. */
    public void requestRssi() {
        queueRssiRead(mBluetoothGatt);
    }

    /** Legacy callbacks that track their own BLE connection override this check. */
    protected boolean isRssiLinkConnected(BluetoothGatt gatt) {
        return locallyConnectedGatt == gatt;
    }

    private boolean canReadRssi(BluetoothGatt gatt) {
        return gatt != null && !stop && mBluetoothGatt == gatt && isRssiLinkConnected(gatt);
    }

    protected final void queueRssiRead(BluetoothGatt gatt) {
        if (!canReadRssi(gatt)) return;
        rssiReads.request(gatt, () -> {
            // The link may have turned over while another sensor was being sampled.
            if (!canReadRssi(gatt)) return false;
            try {
                if (gatt.readRemoteRssi()) return true;
                if (doLog) Log.i(LOG_ID, SerialNumber + " RSSI read rejected by Android");
            } catch (RuntimeException error) {
                if (doLog) Log.stack(LOG_ID, SerialNumber + " RSSI request failed", error);
            }
            return false;
        }, () -> {
            if (doLog && canReadRssi(gatt)) Log.i(LOG_ID, SerialNumber + " RSSI callback timed out");
        });
    }

    /** The phone's RSSI sample is telemetry and does not establish sensor liveness. */
    @Override
    public void onReadRemoteRssi(BluetoothGatt gatt, int rssi, int status) {
        rssiReads.onResult(gatt);
        if (!canReadRssi(gatt)) return;
        if (status == GATT_SUCCESS) readrssi = rssi;
        if (doLog) Log.i(LOG_ID, SerialNumber + " onReadRemoteRssi rssi=" + rssi + " status=" + status);
    }

    static public String bondString(int bonded) {
        return switch (bonded) {
            case BOND_NONE -> "BOND_NONE";
            case BOND_BONDING -> "BOND_BONDING";
            case BOND_BONDED -> "BOND_BONDED";
            case BluetoothDevice.ERROR -> "BOND ERROR";
            default -> "BOND Unknown";
        };
    }
}
