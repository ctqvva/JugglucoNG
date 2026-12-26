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
/*      Thu Mar 28 20:14:36 CET 2024                                                 */


package tk.glucodata;

import static android.app.PendingIntent.getBroadcast;
import static android.bluetooth.BluetoothDevice.BOND_BONDED;
import static android.bluetooth.BluetoothDevice.BOND_NONE;
import static android.bluetooth.BluetoothDevice.TRANSPORT_LE;
import static android.bluetooth.BluetoothGatt.GATT_SUCCESS;
import static android.content.Context.ALARM_SERVICE;
import static android.content.Context.POWER_SERVICE;
import static java.util.Objects.nonNull;
import static tk.glucodata.Applic.app;
import static tk.glucodata.Applic.isWearable;
import static tk.glucodata.Log.doLog;
import static tk.glucodata.Libre2GattCallback.showCharacter;
import static tk.glucodata.Natives.dexKnownSensor;
import static tk.glucodata.Natives.getalarmclock;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import     android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;


import androidx.annotation.NonNull;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static tk.glucodata.util.sleep;

public class DexGattCallback extends SuperGattCallback {
private static final long DEXCOM_WARMUP_MSEC = 30L * 60L * 1000L;
private static final long DEXCOM_WARMUP_RETRY_SLACK_MSEC = 15_000L;
private static final long DEXCOM_RESULT_WARMUP = 1L;
private static final long DEXCOM_RESULT_DISPLAY_ONLY = 2L;
private static final long DEXCOM_CONNECT_ATTEMPT_TIMEOUT_MS = 45_000L;
private static final long DEXCOM_RECONNECT_QUIET_MS = 5_000L;
// Short quiet waits avoid setAlarmClock() (which exits Doze and shows as the next alarm):
// use setExactAndAllowWhileIdle when battery-optimization exempt, or a timed partial wake
// lock otherwise (non-exempt deep Doze throttles allow-while-idle alarms to ~7/hr).
private static final long DEXCOM_SHORT_RECONNECT_MAX_MS = 7_000L;
private static final long DEXCOM_SHORT_RECONNECT_LOCK_SLACK_MS = 2_000L;
private PowerManager.WakeLock reconnectlock;
private long shortReconnectSeq;
private boolean shortReconnectPending;
private ScheduledFuture<?> shortReconnectFuture;
private static final String DEX_CONNECT_PREFS = "dex_connect";
private static final String DIRECT_CONNECT_UNREACHABLE_PREFIX = "direct_unreachable_";
private volatile boolean directConnectUnreachable;
private volatile String persistedDeviceName;
private volatile BluetoothGatt connectedAttempt;
private boolean known=false;
private int authSlot;
    public DexGattCallback(String SerialNumber, long dataptr) {
        super(SerialNumber, dataptr, 0x40);
        known=dexKnownSensor(dataptr);
        // A sensor paired before slots were selectable is paired on the mobile-app slot.
        if (dataptr != 0L && !DexcomBluetoothSlot.isPinned(SerialNumber) && Natives.isAuthenticated(dataptr))
            DexcomBluetoothSlot.pin(SerialNumber, DexcomBluetoothSlot.DEFAULT);
        authSlot = DexcomBluetoothSlot.isPinned(SerialNumber)
                ? DexcomBluetoothSlot.forSensor(SerialNumber)
                : DexcomBluetoothSlot.forNewPairings();
        // Dexcom's saved identity remains usable after process death. getnew=true in
        // the base constructor hides it until another scan sets scannedAddress.
        if (mActiveDeviceAddress == null)
            mActiveDeviceAddress = Natives.getDeviceAddress(dataptr, false);
        directConnectUnreachable = Applic.app.getSharedPreferences(DEX_CONNECT_PREFS, Context.MODE_PRIVATE)
                .getBoolean(DIRECT_CONNECT_UNREACHABLE_PREFIX + SerialNumber, false);
        persistedDeviceName = dataptr != 0L ? Natives.dexGetDeviceName(dataptr) : null;
        {if(doLog) {Log.d(LOG_ID, SerialNumber + " DexGattCallback(..)");};};
        showtime=6*60*1000L;
    }

    @Override public int getReadingIntervalMinutes() { return 5; }

    /** A G7/ONE+ connects for a few seconds per 5-minute reading, then hangs up. */
    @Override
    public boolean connectsPerReading() {
        return true;
    }

    @Override
    public String mygetDeviceName() {
        final var liveName = mDeviceName;
        if (liveName != null && !liveName.trim().isEmpty())
            return liveName;
        final var device = mActiveBluetoothDevice;
        if (device != null) {
            try {
                var name = device.getName();
                if (name != null && !name.trim().isEmpty())
                    return name;
            } catch (SecurityException ignored) {
                // Fall through to the persisted name when BLUETOOTH_CONNECT is missing.
            }
        }
        final var saved = persistedDeviceName;
        if (saved != null && !saved.trim().isEmpty())
            return saved;
        final var address = mActiveDeviceAddress;
        if (address != null)
            return address;
        return "?";
    }

    static private byte[] lencode(int which, int code) {
        byte[] output = new byte[6];
        output[0] = 0x0b;
        output[1] = (byte) which;
        for (int i = 0; i < 4; i++) {
            output[i + 2] = (byte) (0xFF & (code >> (i * 8)));
        }
        return output;
    }
    private int phase = -1;
    private static final int RoundStart = 0;
    private static final int Round1 = RoundStart + 1;
    private static final int Round2 = Round1 + 1;
    private static final int Round3 = Round2 + 1;
    private static final int RequestAuth = Round3 + 1;
    private static final int ChallengeReply = RequestAuth + 1;
    private static final int SendCertificate0 = ChallengeReply + 1;
    private static final int SendCertificate1 = SendCertificate0 + 1;
    private static final int SendCertificate2 = SendCertificate1 + 1;
    private static final int SendKeyChallenge = SendCertificate2 + 1;
    private static final int SendKeyChallengeOut = SendKeyChallenge + 1;
    private static final int GetData = SendKeyChallengeOut + 1;

private void docmd0(BluetoothGatt bluetoothGatt) {
     // A full pairing claims the slot; from here on this sensor keeps it.
     DexcomBluetoothSlot.pinIfUnset(SerialNumber, authSlot);
     certinbufiter = 0;
     certinbuf=new byte[160];
     phase = Round1;
     cmd(bluetoothGatt,0x0);
   }
    @SuppressLint("MissingPermission")
    @Override // android.bluetooth.BluetoothGattCallback
    public synchronized void onDescriptorWrite(BluetoothGatt bluetoothGatt, BluetoothGattDescriptor bluetoothGattDescriptor, int status) {
        if (stop || bluetoothGatt != mBluetoothGatt) return;
        super.onDescriptorWrite(bluetoothGatt, bluetoothGattDescriptor, status);
        BluetoothGattCharacteristic characteristic = bluetoothGattDescriptor.getCharacteristic();
        if (doLog) {
            byte[] value = bluetoothGattDescriptor.getValue();
            {if(doLog){Log.showbytes("onDescriptorWrite char: " + characteristic.getUuid().toString() + " desc: " + bluetoothGattDescriptor.getUuid().toString() + " status=" + status, value);};}
        }
       if(characteristic.equals(charact[2])) {
             {if(doLog) {Log.i(LOG_ID, SerialNumber + " backfill notifications status=" + status);};};
             if(status == BluetoothGatt.GATT_SUCCESS)
                backfilled = true;
            askbackfill();
            return;
            }
        if(status == BluetoothGatt.GATT_SUCCESS) {
            if (characteristic.equals(charact[3])) {
                has_service = true;
                tryer(()->enableIndication(bluetoothGatt, charact[1]));
                return;
            } 
         if(characteristic.equals(charact[0])) {
               final byte[] com={0x4E}; ///Ask for glucose
               charact[0].setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
               write(0,com);  
               return;
               }
         if(phase <RequestAuth) {
             {if(doLog) {Log.i(LOG_ID, "Last id");};};
             if(bonded&&Natives.isAuthenticated(dataptr)) {
                 phase = RequestAuth;
                 requestAuth();
             } else {
               docmd0(bluetoothGatt);
                 //Applic.scheduler.schedule(() -> { cmd(bluetoothGatt, 0x0); }, 500, TimeUnit.MILLISECONDS);
//                             postDelayed(()->cmd(0x0),200);
             }
             return;
            }
        } else {
            byte[] value = bluetoothGattDescriptor.getValue();
            var mess = "onDescriptorWrite failed "+value[0];
            handshake = mess;
            wrotepass[1] = System.currentTimeMillis();
            Log.e(LOG_ID, mess);
            enableGattDescriptor(bluetoothGatt,  characteristic ,value);
             }
//            disconnect();
    }
  private boolean bonded=false;

//private long connectedtime=0L;
//private ArrayList<String> triedsensors=new ArrayList<>();

private static PowerManager.WakeLock getwakelock() {
      return ((PowerManager) Applic.app.getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Juggluco::Dexcom");
      }
private PowerManager.WakeLock wakelock=null;

private void getlock() {
    wakelock=getwakelock();
    wakelock.acquire();
    {if(doLog) {Log.i(LOG_ID,"getlock");};};
    }
private synchronized void releaselock() {
    var lock=wakelock;
    if(lock!=null) {
        wakelock=null;
        lock.release();
        {if(doLog) {Log.i(LOG_ID,"releaselock");};};
        }
   } 
private int triedinvain=0;

private boolean connected=false;
    private void preferBackgroundConnect(String why) {
        if (directConnectUnreachable) return;
        directConnectUnreachable = true;
        Applic.app.getSharedPreferences(DEX_CONNECT_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(DIRECT_CONNECT_UNREACHABLE_PREFIX + SerialNumber, true).apply();
        if (doLog) Log.i(LOG_ID, SerialNumber + " prefer background connect: " + why);
    }

    @Override
    protected boolean useAutoConnect() {
        return super.useAutoConnect() || directConnectUnreachable;
    }

    @Override
    protected long connectionAttemptTimeoutMillis() {
        // A background attempt needs to survive until the next five-minute advert.
        // LossOfSensorAlarm remains responsible for recovery if it never connects.
        return useAutoConnect() ? 0L : DEXCOM_CONNECT_ATTEMPT_TIMEOUT_MS;
    }

    @Override
    protected void onConnectionAttemptTimeout() {
        preferBackgroundConnect("silent direct connect");
    }

    @Override
    public synchronized boolean connectDevice(long delayMillis) {
        if (stop || dataptr == 0L || CloneSensorRegistry.isCloneSensor(SerialNumber)
                || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return false;
        if (delayMillis > 0L && delayMillis <= DEXCOM_SHORT_RECONNECT_MAX_MS) {
            if (canUseIdleAlarmForShortReconnect()) {
                cancelShortReconnect();
                final PendingIntent scheduled = setIdleAlarm(
                        SystemClock.elapsedRealtime() + delayMillis, onalarm, SerialNumber);
                if (scheduled != null) {
                    onalarm = scheduled;
                    return true;
                }
            }
            waitShortReconnect(delayMillis);
            return true;
        }
        cancelShortReconnect();
        if (delayMillis > 0L) {
            // An executor timer cannot wake a suspended CPU, and its pending latch
            // would prevent an alarm/scan from requesting an immediate connection.
            onalarm = setalarm(System.currentTimeMillis() + delayMillis, onalarm, SerialNumber);
            if (onalarm != null) return true;
            // Keep recovery queued if the OS refuses the wakeup alarm.
            return super.connectDevice(0L);
        }
        final boolean fromAlarm = onalarm != null;
        cancelalarm();
        if (fromAlarm)
            acquireReconnectLock(DEXCOM_SHORT_RECONNECT_LOCK_SLACK_MS);
        final boolean scheduled = super.connectDevice(0L);
        if (fromAlarm && !connectScheduled())
            releaseReconnectLock();
        return scheduled;
    }

    private static boolean canUseIdleAlarmForShortReconnect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M)
            return false;
        try {
            final PowerManager pm = (PowerManager) Applic.app.getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(Applic.app.getPackageName());
        } catch (Throwable e) {
            Log.stack(LOG_ID, "canUseIdleAlarmForShortReconnect", e);
            return false;
        }
    }

    private void acquireReconnectLock(long timeoutMs) {
        if (reconnectlock == null) {
            reconnectlock = ((PowerManager) Applic.app.getSystemService(POWER_SERVICE))
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Juggluco::DexcomReconnect");
            reconnectlock.setReferenceCounted(false);
        }
        reconnectlock.acquire(timeoutMs);
    }

    private void waitShortReconnect(long delayMillis) {
        cancelalarm();
        if (shortReconnectFuture != null) {
            shortReconnectFuture.cancel(false);
            shortReconnectFuture = null;
        }
        acquireReconnectLock(delayMillis + DEXCOM_SHORT_RECONNECT_LOCK_SLACK_MS);
        final long seq = ++shortReconnectSeq;
        shortReconnectPending = true;
        shortReconnectFuture = Applic.scheduler.schedule(
                () -> runShortReconnect(seq), delayMillis, TimeUnit.MILLISECONDS);
    }

    private void runShortReconnect(long seq) {
        final boolean handled;
        synchronized (this) {
            if (!shortReconnectPending || seq != shortReconnectSeq) return;
            shortReconnectPending = false;
            shortReconnectFuture = null;
            handled = stop || connectDevice(0L);
            if (!shortReconnectPending && !connectScheduled())
                releaseReconnectLock();
        }
        if (!handled) {
            final var sensorbluetooth = SensorBluetooth.blueone;
            if (sensorbluetooth != null)
                sensorbluetooth.connectToActiveDevice(this, 0L);
        }
    }

    @Override
    protected synchronized void pendingConnectEnded() {
        if (!shortReconnectPending)
            releaseReconnectLock();
    }

    private synchronized void cancelShortReconnect() {
        ++shortReconnectSeq;
        if (shortReconnectFuture != null) {
            shortReconnectFuture.cancel(false);
            shortReconnectFuture = null;
        }
        if (!shortReconnectPending) return;
        shortReconnectPending = false;
        releaseReconnectLock();
    }

    private synchronized void releaseReconnectLock() {
        final var lock = reconnectlock;
        if (lock != null && lock.isHeld())
            lock.release();
    }

    @Override
    public synchronized void setPause(boolean pause) {
        super.setPause(pause);
        if (pause) {
            cancelalarm();
            cancelShortReconnect();
            releaseReconnectLock();
            releaselock();
        }
    }

    @SuppressLint("MissingPermission")
    @Override
    public synchronized void onConnectionStateChange(BluetoothGatt bluetoothGatt, int status, int newState) {
        observeApplicationTransportState(bluetoothGatt, newState);
        noteFirstGattCallback("onConnectionStateChange", bluetoothGatt);
        if (bluetoothGatt != mBluetoothGatt) return;
        if (stop) {
            releaselock();
            {if(doLog) {Log.i(LOG_ID, "onConnectionStateChange stop==true");};};
            return;
        }
        if (!acceptConnectionAttemptCallback(bluetoothGatt, newState)) return;
        long tim = System.currentTimeMillis();
        final var bondstate = bluetoothGatt.getDevice().getBondState();
        if (doLog) {
                final String[] state = {"DISCONNECTED", "CONNECTING", "CONNECTED", "DISCONNECTING"};
                {if(doLog) {Log.i(LOG_ID, SerialNumber + " onConnectionStateChange, status:" + status + ", state: " + (newState < state.length ? state[newState] : newState) + " bondstate=" + bondstate);};};

        }
        if(newState == BluetoothProfile.STATE_CONNECTED) {
          connectedAttempt = bluetoothGatt;
          if(bondstate == BluetoothDevice.BOND_BONDING) {
              {if(doLog) {Log.i(LOG_ID, "wait BOND_BONDING");};};
              }
          else {
            if(bondstate == BOND_NONE || bondstate == BOND_BONDED) {
                 constatchange[0] = tim;
                 if((tim-datatime)<60000) {
                     return;
                     }
                  connected=true;
                  getlock();
                  bonded=bondstate== BOND_BONDED;
                  if(!bluetoothGatt.discoverServices()) {
                         final String mess="bluetoothGatt.discoverServices()  failed";
                         Log.e(LOG_ID, mess);
                         handshake = mess;
                         wrotepass[1] = tim;
                         disconnect();
                        }    

            } else {
                Log.e(LOG_ID, "getBondState() returns unknown state " + bondstate);
                disconnect();
                }
            }
        } else {
            setConStatus(status);
            constatchange[1] = tim;
            if(bondstate == BluetoothDevice.BOND_BONDING) {
                   {if(doLog) {Log.i(LOG_ID, "BOND_BONDING");};};
                   }
            if(newState == BluetoothProfile.STATE_DISCONNECTED) {
              final boolean reachedSensor = connectedAttempt == bluetoothGatt;
              // A failed direct dial between adverts does not invalidate the address.
              // Status 133 is the older stacks' generic connect failure.
              if (!reachedSensor
                      && (status == BluetoothGatt.GATT_CONNECTION_TIMEOUT || status == 133))
                  preferBackgroundConnect("connect failed status=" + status);
              connectedAttempt = null;
              if(!stop) {
                  // A live link dropping before the first reading does not by
                  // itself mean pairing failed. Keep the bond for the next slot;
                  // retain bounded recovery after repeated empty sessions,
                  // including authentication failures before the data phase.
                  if(reachedSensor) {
                      if(!removedBond && datatime==0
                              && triedinvain>(isWearable?1:4)) {
                          {if(doLog) {Log.i(LOG_ID,"tried too often "+triedinvain);};};
                          unbond();
                          triedinvain=-10;
                      } else if(datatime==0) {
                          ++triedinvain;
                      }
                  } else if(!known){
                      if(phase==GetData&&!removedBond) {
                          unbond();
                          }
                     else {
                        if(isWearable) {
                            if(connected) {
                                   if(foundtime>0L&&(foundtime+8*60*1000L)<tim) {
                                      {if(doLog) {Log.i(LOG_ID,"takes too long "+(tim-foundtime));};};
                                      unbond();
                                      }
                                }
                            }
                         if(foundtime!=0L&&(foundtime+15*60*1000L)<tim)  {
                            {if(doLog) {Log.i(LOG_ID,"try new address");};};
                            searchforDeviceAddress();
                            }
                          }
                     }
                  else {
                    if(datatime==0&&connected) {
                          if(phase==GetData&&!removedBond&&(tim-Natives.lastglucosetime())>60*60*1000L) {
                                    unbond();
                             }
                          else {
                            if(triedinvain>(isWearable?1:4)) {
                                {if(doLog) {Log.i(LOG_ID,"tried too often "+triedinvain);};};
                                unbond();
                                triedinvain=-10;
                               } 
                            else {
                                ++triedinvain;
                                }
                              }
                        }
                    }
                  close();
                  var sensorbluetooth = SensorBluetooth.blueone;
                  if (sensorbluetooth != null) {
                    if(justdata) {
                        // After a data response the sensor is quiet until its next slot.
                        preferBackgroundConnect("data response received");
                        Applic.wakemirrors();
                        final long alreadywaited = tim - datatime;
                        if(lastDataInvalidDuringWarmup) {
                            long stillwait = lastWarmupRetryAt - tim;
                            {if(doLog) {Log.i(LOG_ID, "warmup alreadywaited=" + alreadywaited + " stillwait=" + stillwait);};};
                            if(stillwait < 0L)
                                stillwait = 0L;
                            sensorbluetooth.connectToActiveDevice(this, stillwait);
                        }
                        else if(getalarmclock()) {
                            // Slot timing follows the sample; the quiet period follows reception.
                            final long sinceSample = sampletime > 0L ? tim - sampletime : alreadywaited;
                            final long mmsectimebetween = 5 * 60 * 1000;
                            long stillwait = mmsectimebetween - sinceSample - 27500;
                            {if(doLog) {Log.i(LOG_ID, "justdata=" + justdata + " sinceSample=" + sinceSample + " stillwait=" + stillwait);};};
                            sensorbluetooth.connectToActiveDevice(this, Math.max(DEXCOM_RECONNECT_QUIET_MS, stillwait));
                        } else {
                            long stillwait = 7000 - alreadywaited;
                            {if(doLog) {Log.i(LOG_ID, "alreadywaited=" + alreadywaited + " stillwait=" + stillwait);};};
                            sensorbluetooth.connectToActiveDevice(this, Math.max(DEXCOM_RECONNECT_QUIET_MS, stillwait));
                        }
                    }
                    else if(reachedSensor) {
                        // Give a closing live link time to settle before reconnecting.
                        // Reaching the sensor does not indicate a failed direct dial.
                        sensorbluetooth.connectToActiveDevice(this, DEXCOM_RECONNECT_QUIET_MS);
                    }
                    else {
                            {if(doLog) {Log.i(LOG_ID,"connect direct");};};
                            sensorbluetooth.connectToActiveDevice(this,0);
                            }
                     }
                 }
               else {
                  close();
                  }
             }          
          releaselock();
          connected=false;
         }
      justdata=false;
    }


    static private final UUID serviceUUID = UUID.fromString("f8083532-849e-531c-c594-30f1f86a4ea5");

    static private final UUID[] charuuid = {UUID.fromString("f8083534-849e-531c-c594-30f1f86a4ea5"),

            UUID.fromString("f8083535-849e-531c-c594-30f1f86a4ea5"),

            UUID.fromString("f8083536-849e-531c-c594-30f1f86a4ea5"),

            UUID.fromString("f8083538-849e-531c-c594-30f1f86a4ea5")};


    private final BluetoothGattCharacteristic[] charact = new BluetoothGattCharacteristic[charuuid.length];
    private boolean has_service = false;

    private boolean discover(BluetoothGatt bluetoothGatt) {
        {if(doLog) {Log.i(LOG_ID, "discover");};};
        BluetoothGattService service = bluetoothGatt.getService(serviceUUID);
        if (service == null) {
            var mess = "getService(serviceUUID)==null";
            {if(doLog) {Log.i(LOG_ID, mess);};};
            handshake = mess;
            wrotepass[1] = System.currentTimeMillis();
            return false;
        }
        final var len = charuuid.length;
        for (int i = 0; i < len; i++) {
            var uuid = charuuid[i];
            charact[i] = service.getCharacteristic(uuid);
            if (charact[i] == null) {
                var mess = "getCharacteristic(" + uuid + ")==null";
                {if(doLog) {Log.i(LOG_ID, mess);};};
                wrotepass[1] = System.currentTimeMillis();
                return false;
            } else {
                {if(doLog) {Log.i(LOG_ID, i + ": getCharacteristic(" + uuid + ")");};};
            }
           }
         enableNotification(bluetoothGatt, charact[3]);
//       Applic.scheduler.schedule(() -> { enableNotification(bluetoothGatt, charact[3]); }, 200, TimeUnit.MILLISECONDS);
        return true;
    }


    @Override // android.bluetooth.BluetoothGattCallback
    public synchronized void onServicesDiscovered(BluetoothGatt bluetoothGatt, int status) {
        if (stop || bluetoothGatt != mBluetoothGatt) return;
        {if(doLog) {Log.i(LOG_ID, "BLE onServicesDiscovered invoked, status: " + status);};};
        if (status == GATT_SUCCESS) {
                if(!discover(bluetoothGatt)) 
                  disconnect();
                return;
        }

        disconnect();
    }


private void sendcerts() {
    Applic.scheduler.schedule(this::sendcertthread, 0, TimeUnit.MILLISECONDS);
   }

//private String ownDeviceName;
private boolean newcertificates=false;
private void sendcertthread() {
   for(startpacket=0; startpacket <packet.length;) {
        sleep(40);
        var oldstart = startpacket;
        startpacket += 20;
        if(startpacket > packet.length) startpacket = packet.length;
        {if(doLog) {Log.i(LOG_ID,"writenext until "+startpacket);};};
        if(!write(3, Arrays.copyOfRange(packet, oldstart, startpacket))) {
            if(!connected)
                return;
            startpacket = oldstart;
          }
      }
    if(phase >= Round1 && phase < Round3) {
       certinbufiter = 0;
       sleep(40);
       cmd(mBluetoothGatt, phase++);
        return;
    } else {
        switch(++phase) {
           case SendKeyChallengeOut: {
               final byte[] sendchal={0x0d, 0x00, 0x02};
               if(!write(1, sendchal)) {
                  sleep(2);
                  write(1, sendchal);
                  }
               return;
              }
           case RequestAuth: {
               newcertificates=true;
               sleep(40);
               requestAuth();
               return;
            }
          case SendCertificate2: {
             sleep(40);
             askcertificate(SendCertificate2);
             return;
             }
          case  SendKeyChallenge: {
               sleep(40);
                sendkeychallenge();
                return;
                }
          }

    }
      }
    @Override
    public void onCharacteristicWrite(BluetoothGatt bluetoothGatt, BluetoothGattCharacteristic bluetoothGattCharacteristic, int status) {
//        {if(doLog) {Log.d(LOG_ID, bluetoothGatt.getDevice().getAddress() + " onCharacteristicWrite, status:" + status + " UUID:" + bluetoothGattCharacteristic.getUuid().toString());};};
        showCharacter("onCharacteristicWrite " + bluetoothGatt.getDevice().getAddress() + " status:" + status + " ", bluetoothGattCharacteristic);
    }

    @SuppressWarnings("unused")
    public void onConnectionUpdated(BluetoothGatt gatt, int interval, int latency, int timeout, int status) {
        {if(doLog) {Log.i(LOG_ID, "onConnectionUpdated interval=" + interval + " latency=" + latency + " timeout=" + timeout + " status=" + status);};};
    }


    private void requestAuth() {
        {if(doLog) {Log.i(LOG_ID,"requestAuth() slot="+authSlot);};};
        Random.fillbytes(random8);
        var uit = new byte[10];
        System.arraycopy(random8, 0, uit, 1, random8.length);
        uit[0] = (byte) 0x02;
        uit[9] = (byte) authSlot;
        charact[1].setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        tryer(()->write(1, uit));
      }

private final byte[] random8 = new byte[8];

private    byte[] certinbuf;
private    int certinbufiter = 0;



private    int certsize = 0x10000;

    static private boolean equalpart(byte[] one, byte[] two, int twofrom) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return Arrays.equals(one, 0, one.length, two, twofrom, twofrom + one.length);
        } else {
            final int len = one.length;
            if ((two.length - twofrom) < len)
                return false;
            for (int i = 0; i < len; i++) {
                if (one[i] != two[i + twofrom])
                    return false;
            }
            return true;
        }
    }

private void askcertificate(int pha) {
      {if(doLog) {Log.i(LOG_ID,"askcertificate("+pha+")");};};
         phase = pha;
         final int index= pha-SendCertificate1;
         certinbufiter = 0;
         int len = certs[index].length;
         certsize = len;
         certinbuf = new byte[len];
         byte[] code = lencode(index, len);
         tryer(()->write(1, code)); 
         }
private void saveDeviceName() {
         final var aname=mDeviceName;
         {if(doLog) {Log.i(LOG_ID,"deviceName ="+aname);};};
         if(aname!=null && !aname.trim().isEmpty()) {
             Natives.dexSaveDeviceName(dataptr,aname);
             persistedDeviceName = aname;
             this.known=true;
             SensorDisplayName.pushIfChanged();
             }
         }
static boolean    createBond(BluetoothDevice device) {
    //if(Build.VERSION.SDK_INT<26) 
    {
        try {
            Method method = device.getClass().getMethod("createBond", int.class);
            return (boolean) method.invoke(device, TRANSPORT_LE);
        } catch (Throwable e) {
            Log.stack(LOG_ID, "invoke createBond", e);
        }
    }
   return device.createBond() ;
   }
 private static final byte[][] bondBytes = {{(byte) 0x06, (byte) 0x19}, 
 {(byte) 0xFF, (byte) 0x06, (byte) 0x01},
            {(byte) 0x06, (byte) 0x00}};
private boolean removedBond=false;
 private void authenticate(byte[] value) {
    final var bondstate = mActiveBluetoothDevice.getBondState();
     if(bondstate!=BOND_BONDED) {
        {if(doLog) {Log.i(LOG_ID,"authenticate bondstate="+bondstate);};};
           for(var b : bondBytes) {
               if(Arrays.equals(b, value)) {
                   {if(doLog) {Log.i(LOG_ID,"createBond");};};
//                   if(mActiveBluetoothDevice.createBond()) {
                   if(createBond(mActiveBluetoothDevice)) {
                        {if(doLog) {Log.i(LOG_ID,"createBond success");};};
                   }
                   else
                        {if(doLog) {Log.i(LOG_ID,"createBond failure");};};
                   break;
                  }
              }
           }
        switch (phase) {
            case RequestAuth: { 
                byte[] aes = new byte[8];
                {if(doLog){Log.showbytes("random8 ", random8);};}
                boolean aesSu = Natives.dex8AES(dataptr, random8, 0, aes, 0);
                {if(doLog){Log.showbytes("dex8AES ", aes);};}
                {if(doLog){Log.showbytes("value ", value);};}
                // The echo and sensor challenge are eight bytes each, after
                // the opcode. Native AES below reads eight bytes at offset nine.
                boolean verified = aesSu && value.length >= 17 && equalpart(aes, value, 1);
                {if(doLog) {Log.i(LOG_ID,  SerialNumber +" "+ mActiveDeviceAddress + " dex8AES =" + aesSu + (verified ? " verified" : " not verified"));};};
                if(verified) known=true;
               if(!verified) {
                  handshake = "dex8AES different";
                  wrotepass[1] = System.currentTimeMillis();
                  if(!known&&(!isWearable||removedBond)){
                    searchforDeviceAddress();
                    }
                  else {
                      if(isWearable) {
                        if(!removedBond) {
                            if(datatime==0L)
                                   unbond();
                               }
                         }
                       }
                  resetCerts();
                  return;
                  }  
                ++phase; //          state = ChallengeReply;
                byte[] dataaes = new byte[9];
                Natives.dex8AES(dataptr, value, 9, dataaes, 1);
                dataaes[0] = 0x04;
                {if(doLog){Log.showbytes("dex8AES data ", dataaes);};}
                tryer(()-> write(1, dataaes));
                }
            ;
            break;
            case ChallengeReply: {
                int auth = 0, bond = 0;
                if(value.length >= 3 && value[0] == (byte) 0x05) {
                    auth = value[1];
                    bond = value[2];
                }
               {if(doLog) {Log.i(LOG_ID,"authenticate ChallengeReply auth="+auth+" bond="+bond);};};
                if(bond == 3)   {
                  handshake = "bond==3";
                  wrotepass[1] = System.currentTimeMillis();
                  resetCerts();
                  return;
                  }
                boolean isbonded = bond == 1;
                // Seen on a watch pairing on slot 3: there, certificates sent without
                // auth==1 only make the sensor hang up, and a fresh pairing exchanges
                // certificates even when Android kept a bond made for another slot.
                final boolean watchSlot = authSlot == DexcomBluetoothSlot.SMART_WATCH;

                if((watchSlot||!newcertificates)&&auth != 1) {
                    handshake = "auth != 1";
                    wrotepass[1] = System.currentTimeMillis();
                    resetCerts();
                } else {
                    if(auth==1&&isbonded||(bonded&&bond==2&&!(watchSlot&&newcertificates))) {
                        getdatacmd();
                    } else {
                        askcertificate(SendCertificate1);
                    }
                }

            }
            ;
            break;
            case SendCertificate1:
            case SendCertificate2: {
               final int from1=phase-SendCertificate1;
               certsize = Natives.getDexCertSize(value);
               {if(doLog) {Log.i(LOG_ID,"authenticate SendCertificate"+(from1+1)+" size="+certsize);};};
                if(certsize < 0) {
                    handshake = "certsize < 0";
                    wrotepass[1] = System.currentTimeMillis();
                     resetCerts();
                }   
                }
            ;
            break;
            case SendKeyChallenge: {
                startpacket = 0;
                packet = Natives.dexChallenger(value);
                sendcerts();
            }
            ;
            break;
            case SendKeyChallengeOut: {
               {if(doLog) {Log.i(LOG_ID,"authenticate SendKeyChallengeOut");};};
                saveDeviceName();
                phase = GetData; 
                write(1, new byte[]{0x06, 0x19});
                break;
            }
            default:  {
               final byte[] connect={(byte) 0x06, (byte) 0x01};
               if(Arrays.equals( value,connect) || (phase==GetData&&mActiveBluetoothDevice.getBondState()==BOND_BONDED)) {
                  getdatacmd();
                  return;
                  }
               else
                  {if(doLog) {Log.i(LOG_ID,"authenticate do nothing");};};
                  }


        }
    }

private void tryer(Supplier<Boolean> worked) {
            if(worked.get())
                return;
            Applic.scheduler.schedule(() -> { 
                 for(int i=0;i<16;i++) {
                      if(!connected) {
                           {if(doLog) {Log.i(LOG_ID,"tryer stops not connected");};};
                          return;
                          }
                      if(worked.get()) return; 
                      sleep(20) ;
                     } }, 20, TimeUnit.MILLISECONDS);
            }
private    void getdatacmd() {
    {if(doLog) {Log.i(LOG_ID,"getdatacmd");};};
     wrotepass[0] = System.currentTimeMillis();
     phase = GetData;
     //   enableIndication(mBluetoothGatt, charact[0]);
     var gatt=mBluetoothGatt;
     if(gatt==null) {
         return;
         }
      tryer(()-> {return enableNotification(gatt, charact[0]);});
      /*
     if(!enableNotification(gatt, charact[0])) {
            Applic.scheduler.schedule(() -> { 
                 for(int i=0;i<5;i++) {
                      if(!connected) return;
                      if(enableNotification(gatt, charact[0])) return; 
                      sleep(20) ;
                     } }, 20, TimeUnit.MILLISECONDS);
            } */
    }

    void getcert(byte[] value) {
        System.arraycopy(value, 0, certinbuf, certinbufiter, value.length);
        certinbufiter += value.length;
        {if(doLog) {Log.i(LOG_ID,"getcert +"+value.length+"="+certinbufiter);};};
        switch (phase) {
            case Round1:
            case Round2:
            case Round3: {
                if (certinbufiter == 160) {
                    int fromround1=phase-Round1;
                    Natives.dexPutPubKey(dataptr, fromround1, certinbuf);
                    if (phase < Round3)
                        sendpacket(fromround1);
                    else {
                        packet = Natives.makeRound3bytes(dataptr);
                        startpacket = 0;
                        sendcerts();
                        return;
                    }
                }
            }
            ;
            break;
            case SendCertificate1:
            case SendCertificate2: {
                if(certinbufiter >= certsize) {
                   {if(doLog) {Log.i(LOG_ID,"SendCertificate"+(phase-SendCertificate1+1)+" full");};};
                      startpacket = 0;
                      packet = certs[phase-SendCertificate1];
                      sendcerts();
                    } 
            }
            ;
            break;
            case SendKeyChallenge: {
                if (certinbufiter == 64) {
                    {if(doLog) {Log.i(LOG_ID, "SendKeyChallenge: received all");};};
                }
            }
            ;
        }
    }

    private void sendkeychallenge() {
       phase = SendKeyChallenge;
       {if(doLog) {Log.i(LOG_ID,"sendkeychallenge");};};
        certinbufiter = 0;
        certinbuf = new byte[64];
        byte[] buf = new byte[17];
        Random.fillbytes(buf);
        buf[0] = 0x0c;
        write(1, buf);
    }
private boolean justdata=false;
// Reception time drives the quiet period and recent-response guard.
private long datatime=0L;
// Native decoding adjusts this timestamp for sample age; use it only for slot timing.
private long sampletime=0L;
private boolean lastDataInvalidDuringWarmup=false;
private long lastWarmupRetryAt=0L;
/**
 * Warm-up length of this sensor: 62 minutes for a 15-day G7, and 30 minutes for
 * a 10-day one (the value every 10-day record has carried). The native record
 * stores it per sensor, so the retry follows that window instead of one
 * constant; when native reports 0 the 30-minute fallback applies.
 */
private long warmupMsec() {
    final int minutes = dataptr == 0L ? 0 : Natives.getSensorWarmupMinutes(dataptr);
    return minutes > 0 ? minutes * 60_000L : DEXCOM_WARMUP_MSEC;
}
private boolean isWarmupReading(long readingTimeMsec, boolean warmingUp) {
        if (!warmingUp) {
            return false;
        }
        final long refreshedStart = Natives.getSensorStartmsec(dataptr);
        if (refreshedStart > 0L) {
            sensorstartmsec = refreshedStart;
        }
        return sensorstartmsec > 0L && readingTimeMsec > 0L && (readingTimeMsec - sensorstartmsec) < warmupMsec();
    }
private    void getdata(byte[] value) {
        final long timmsec = System.currentTimeMillis();
        switch (value[0]) {
            case 0x4E: {
                justdata=true;
                long[] timeres={timmsec,0L,0L};
                final boolean savename=Natives.dexcomProcessData(dataptr, value, timeres);
                final long res= timeres[1];
                final long newtime= timeres[0];
                final long status = timeres[2];
                if(doLog) {
                    final int glumgL = (int) (res & 0xFFFFFFFFL);
                    Log.i(LOG_ID, "dexcomProcessData newtime="+newtime+" res="+res+" "+glumgL/18+" mg/dL "+(glumgL/180.0)+ " mmol/L");                  
                    }
                lastDataInvalidDuringWarmup = isWarmupReading(newtime, status == DEXCOM_RESULT_WARMUP);
                if (lastDataInvalidDuringWarmup) {
                    lastWarmupRetryAt = sensorstartmsec + warmupMsec() + DEXCOM_WARMUP_RETRY_SLACK_MSEC;
                    if(doLog) {
                        Log.i(LOG_ID, "Dexcom reading is still in warmup window; next retry at=" + lastWarmupRetryAt);
                    }
                }
                if (status != DEXCOM_RESULT_DISPLAY_ONLY) {
                    handleGlucoseResult(res, newtime);
                }
                Applic.scheduler.schedule(()->{
                  if(connected) askbackfill();}, 10, TimeUnit.MILLISECONDS);
                datatime=timmsec;
                sampletime=newtime;
                if(savename) saveDeviceName();
            };break;
           case 0x59:{
              {if(doLog) {Log.i(LOG_ID, SerialNumber + " backfill response " + hexBytes(value));};};
              Applic.app.redraw();
              Natives.dexEndBackfill(dataptr);
              syncBackfillToRoom();
              break;
              }
           default: {
//            mBluetoothGatt.readRemoteRssi();

//            Applic.scheduler.schedule(() -> { byte[] wrong={0x09}; write(0,wrong); }, 60, TimeUnit.SECONDS);
//TEST

            break;
              }
        }
    }

    @Override // android.bluetooth.BluetoothGattCallback
    public void onCharacteristicChanged(@NonNull BluetoothGatt gatt, @NonNull BluetoothGattCharacteristic bluetoothGattCharacteristic, @NonNull byte[] value) {
        // Keep the native pointer alive through processing and publication.
        // Roster readers use snapshots, so publication need not take the roster
        // monitor held by teardown while it waits for this callback to finish.
        synchronized (this) {
            if (stop || gatt != mBluetoothGatt) return;
            if(doLog)
                {if(doLog){Log.showbytes("DexGattCallback onCharacteristicChanged UUID: " + bluetoothGattCharacteristic.getUuid().toString(), value);};}
            if (bluetoothGattCharacteristic.equals(charact[2])) {
                final boolean saved = Natives.dexbackfill(dataptr, value);
                if (saved) noteBackfillRecords(value);
                {if(doLog) {Log.i(LOG_ID, SerialNumber + " backfill " + value.length + " bytes saved=" + saved + " " + hexBytes(value));};};
                return;
            }

            if (bluetoothGattCharacteristic.equals(charact[3])) {
                getcert(value);
            } else if (bluetoothGattCharacteristic.equals(charact[1])) {
                authenticate(value);
            } else if (bluetoothGattCharacteristic.equals(charact[0])) {
                getdata(value);
            }
        }
    }

    @Override // android.bluetooth.BluetoothGattCallback
    public void onCharacteristicChanged(BluetoothGatt bluetoothGatt, BluetoothGattCharacteristic bluetoothGattCharacteristic) {
        {if(doLog) {Log.i(LOG_ID, "onCharacteristicChanged/2");};};
        onCharacteristicChanged(bluetoothGatt, bluetoothGattCharacteristic, bluetoothGattCharacteristic.getValue());
    }

 private void resetCerts() {
        Natives.dexResetKeys(dataptr);
         disconnect();
//        docmd0(mBluetoothGatt);
    }

public int getAuthSlot() {
    return authSlot;
    }

/** The sensor's 4-digit pairing code, or null when it is not stored. */
public String getPairingCode() {
    return dataptr == 0L ? null : Natives.dexPairingCode(dataptr);
    }

/**
 * Moves this sensor to another slot. The key and bond belong to the old slot, so both are
 * dropped and the next connection pairs again from the stored sensor code, as a new sensor
 * does. Call while paused: a paused disconnect never reaches close(), so the old session's
 * handshake phase is reset here, or the next connection would skip pairing.
 */
public synchronized boolean changeAuthSlot(int slot) {
    if (!DexcomBluetoothSlot.isValid(slot) || slot == authSlot) return false;
    {if(doLog) {Log.i(LOG_ID, SerialNumber + " changeAuthSlot " + authSlot + " -> " + slot);};};
    close();
    DexcomBluetoothSlot.pin(SerialNumber, slot);
    authSlot = slot;
    if (dataptr != 0L) Natives.dexResetKeys(dataptr);
    unbond();
    return true;
    }


    @Override
    protected boolean isRssiLinkConnected(BluetoothGatt gatt) {
        return connectedAttempt == gatt;
    }


   @Override 
   public void onCharacteristicRead(BluetoothGatt bluetoothGatt, BluetoothGattCharacteristic bluetoothGattCharacteristic, int status) {
   switch(status) {
    case GATT_SUCCESS: 
            {if(doLog) {Log.i(LOG_ID, "onCharacteristicRead success");};};
        return;
    case BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION:
            {if(doLog) {Log.i(LOG_ID, "onCharacteristicRead GATT_INSUFFICIENT_AUTHENTICATION");};};
            return;
    default:
            Log.e(LOG_ID, "onCharacteristicRead "+bluetoothGattCharacteristic.getUuid()+ " status="+ status);
            return;
        }
    }
    @Override
    public boolean matchDeviceName(String aname, String address) {
//      if(triedsensors.contains(address)) return false;
        return Natives.dexCandidate(dataptr,aname,address);
        }

    private void unbond() {
        var device = mActiveBluetoothDevice;
        if (device == null) {
            var bluetoothGatt = mBluetoothGatt;
            if (bluetoothGatt != null)
                device = bluetoothGatt.getDevice();
            if (device == null) {
                Log.e(LOG_ID, "device==null");
                return;
            }
        }
        try {
            Method method = device.getClass().getMethod("removeBond", (Class[]) null);
            var result = (boolean) method.invoke(device, (Object[]) null);
            if (result) {
                removedBond=true;
                {if(doLog) {Log.i(LOG_ID, "Removed bond");};};
            }
            return;
        } catch (Throwable e) {
            Log.stack(LOG_ID, "ERROR: could not remove bond", e);
        }
    }

    @Override
    public synchronized void free() {
        releaselock();
        cancelalarm();
        cancelShortReconnect();
        releaseReconnectLock();
        unbond();
        super.free();
    }

    static private final UUID ScanServiceUUID = UUID.fromString("0000febc-0000-1000-8000-00805f9b34fb");

    @Override
    public UUID getService() {
        return ScanServiceUUID;
    }

    @Override
    public synchronized void bonded() {
        final BluetoothGatt expectedGatt = mBluetoothGatt;
        if (stop || expectedGatt == null || mActiveBluetoothDevice == null) return;
        final var bondstate = mActiveBluetoothDevice.getBondState();
        switch(bondstate) {
            case BluetoothDevice.BOND_BONDING: {
                {if(doLog) {Log.i(LOG_ID,"bonding");};};
                /*
                if(Build.VERSION.SDK_INT < 26) {
                    final var device = mActiveBluetoothDevice;
                    if(device != null) {
                       try {
                        device.setPairingConfirmation(true);
                        }
                        catch(Throwable th) {
                            Log.stack(LOG_ID,"setPairingConfirmation(true)",th);
                            }
                        }
                    else {
                        Log.e(LOG_ID,"bonded mActiveBluetoothDevice==null");
                        }
                     } */
                    try {
                        if(Build.VERSION.SDK_INT >=26) {
                                var uristr = "android.resource://" + app.getPackageName() + "/" + R.raw.bonded;
                                Uri uri = Uri.parse(uristr);
                                Ringtone ring = RingtoneManager.getRingtone(app, uri);
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    ring.setLooping(false);
                                }
                                ring.play();
                                }
                       // Applic.scheduler.schedule(ring::stop, 5, TimeUnit.SECONDS);
                       disablenotification(mBluetoothGatt,charact[1]); charact[1]=null;
                       disablenotification(mBluetoothGatt,charact[3]); charact[3]=null;

                    } catch (Throwable th) {
                        Log.stack(LOG_ID, "bonded sound", th);
                   }
                };break;
            case  BOND_BONDED:  {
                {if(doLog) {Log.i(LOG_ID,"bonded");};};
                getdatacmd();
                if(!has_service) {
                    Applic.RunOnUiThread(() -> {
                        synchronized (DexGattCallback.this) {
                            if (stop || expectedGatt != mBluetoothGatt) return;
                            if (!expectedGatt.discoverServices()) {
                                Log.e(LOG_ID, "bonded(): bluetoothGatt.discoverServices()  failed");
                                disconnect();
                            }
                        }
                        });
                    }
                };break;
        }
    }

    private boolean write(int nr, byte[] data) {
        return writer(mBluetoothGatt, nr, data);
    }

    private boolean writer(BluetoothGatt mBluetoothGatt, int nr, byte[] data) {
        final var cha = charact[nr];

        if (!cha.setValue(data)) {
            {if(doLog){Log.showbytes(LOG_ID + ": " +charuuid[nr].toString() + " cha.setValue failed", data);};}
            return false;
        }
        if (!mBluetoothGatt.writeCharacteristic(cha)) {
            {if(doLog){Log.showbytes(LOG_ID + ": " +charuuid[nr].toString()  + " writeCharacteristic failed", data);};}
            return false;
        }
        {if(doLog){Log.showbytes(LOG_ID + " writeCharacteristic: " + charuuid[nr].toString(), data);};}
        return true;
    }


    void cmd(BluetoothGatt gatt, int num) {
        {if(doLog) {Log.i(LOG_ID, "cmd(" + num + ")");};};
        charact[1].setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        writer(gatt, 1, new byte[]{(byte) 0xA, (byte) num});
    }

 private boolean sendpacket(int num) {
        if ((packet = Natives.makeRound12bytes(dataptr, num)) == null) {
            resetCerts();
            return false;
        }
        startpacket = 0;
        charact[3].setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        sendcerts();
        return true;
    }

 private    byte[] packet = null;
 private   int startpacket = 0;
 private boolean backfilled = false;

    private  void askbackfill() {
       if(!backfilled) { //but backfilled always false
            tryer(()->enableNotification(mBluetoothGatt, charact[2]));
            }
       else  {
         final var cmd = Natives.getDexbackfillcmd(dataptr);
         if(cmd != null) {
            noteBackfill(cmd);
            tryer(()-> write(0, cmd));
          }
         else if(doLog) {
            final int[] state = Natives.dexBackfillState(dataptr);
            Log.i(LOG_ID, SerialNumber + " backfill not requested"
                    + (state == null ? "" : ", received up to #" + state[0] + " of #" + state[1]));
            }
       }
    }

/* Backfill lands in native storage only. The app's history (Room) copies a few
   minutes behind each live reading, and its catch-up sync starts from Room's newest
   row, which the reading before the backfill has already moved past. So once the
   sensor has finished, or the link drops mid-transfer, copy from where the
   requested window starts (#767, as Libre 3 #620). */
private long backfillRoomSyncFromMsec=0L;
private static int littleEndianInt(byte[] b,int at) {
    return (b[at]&0xFF)|((b[at+1]&0xFF)<<8)|((b[at+2]&0xFF)<<16)|(b[at+3]<<24);
    }
private synchronized void noteBackfill(byte[] cmd) {
    // 0x59, then the window's start and end in little-endian seconds since sensor start.
    if(cmd.length<9)
        return;
    final int startSecs=littleEndianInt(cmd,1);
    {if(doLog) {
        final long sensorStart=Natives.getSensorStartmsec(dataptr)/1000L;
        Log.i(LOG_ID, SerialNumber + " backfill request " + (sensorStart+startSecs) + "-" + (sensorStart+littleEndianInt(cmd,5)));
        }};
    noteBackfillFrom(startSecs);
    }
/* The G7 also streams backfill without our request once its notifications are on
   (xDrip4iOS never sends 0x59 for G7). Records saved that way can close the gap
   before getDexbackfillcmd runs, so it asks for nothing; copy them all the same. */
private synchronized void noteBackfillRecords(byte[] records) {
    int earliest=Integer.MAX_VALUE;
    for(int at=0;at+9<=records.length;at+=9) {
        final int secs=littleEndianInt(records,at);
        if(secs>=0&&secs<earliest)
            earliest=secs;
        }
    if(earliest!=Integer.MAX_VALUE)
        noteBackfillFrom(earliest);
    }
private void noteBackfillFrom(int startSecs) {
    final long sensorStartMsec=Natives.getSensorStartmsec(dataptr);
    if(sensorStartMsec<=0L)
        return;
    final long fromMsec=sensorStartMsec+(startSecs-5*60)*1000L;
    if(backfillRoomSyncFromMsec==0L||fromMsec<backfillRoomSyncFromMsec)
        backfillRoomSyncFromMsec=fromMsec;
    }
private static String hexBytes(byte[] value) {
    final StringBuilder sb=new StringBuilder(value.length*2);
    for(byte b:value)
        sb.append(String.format("%02X",b&0xFF));
    return sb.toString();
    }
private synchronized void syncBackfillToRoom() {
    final long fromMsec=backfillRoomSyncFromMsec;
    if(fromMsec==0L)
        return;
    backfillRoomSyncFromMsec=0L;
    {if(doLog) {Log.i(LOG_ID, SerialNumber + " backfill done, Room sync from "+fromMsec);};};
    HistorySyncAccess.syncSensorWindowFromNative(SerialNumber,fromMsec);
    }


    static private final String LOG_ID = "DexGattCallback";


    static private final byte[][] certs =
            {{(byte) 0x30, (byte) 0x82, (byte) 0x01, (byte) 0xEA, (byte) 0x30, (byte) 0x82, (byte) 0x01, (byte) 0x8F, (byte) 0xA0, (byte) 0x03, (byte) 0x02, (byte) 0x01, (byte) 0x02, (byte) 0x02, (byte) 0x14, (byte) 0x2F, (byte) 0x3C, (byte) 0x52, (byte) 0xB6, (byte) 0xEB, (byte) 0x08, (byte) 0x70, (byte) 0x10, (byte) 0x46, (byte) 0xD4, (byte) 0x5D, (byte) 0x78, (byte) 0xCE, (byte) 0x81, (byte) 0x78, (byte) 0x4C, (byte) 0x9D, (byte) 0xFE, (byte) 0x52, (byte) 0x40, (byte) 0x30, (byte) 0x0A, (byte) 0x06, (byte) 0x08, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x04, (byte) 0x03, (byte) 0x02, (byte) 0x30, (byte) 0x13, (byte) 0x31, (byte) 0x11, (byte) 0x30, (byte) 0x0F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x04, (byte) 0x03, (byte) 0x0C, (byte) 0x08, (byte) 0x44, (byte) 0x45, (byte) 0x58, (byte) 0x30, (byte) 0x30, (byte) 0x50, (byte) 0x47, (byte) 0x31, (byte) 0x30, (byte) 0x1E, (byte) 0x17, (byte) 0x0D, (byte) 0x32, (byte) 0x30, (byte) 0x31, (byte) 0x30, (byte) 0x33, (byte) 0x30, (byte) 0x31, (byte) 0x35, (byte) 0x35, (byte) 0x39, (byte) 0x30, (byte) 0x34, (byte) 0x5A, (byte) 0x17, (byte) 0x0D, (byte) 0x33, (byte) 0x35, (byte) 0x31, (byte) 0x30, (byte) 0x32, (byte) 0x37, (byte) 0x31, (byte) 0x35, (byte) 0x35, (byte) 0x39, (byte) 0x30, (byte) 0x34, (byte) 0x5A, (byte) 0x30, (byte) 0x13, (byte) 0x31, (byte) 0x11, (byte) 0x30, (byte) 0x0F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x04, (byte) 0x03, (byte) 0x0C, (byte) 0x08, (byte) 0x44, (byte) 0x45, (byte) 0x58, (byte) 0x30, (byte) 0x33, (byte) 0x50, (byte) 0x47, (byte) 0x31, (byte) 0x30, (byte) 0x59, (byte) 0x30, (byte) 0x13, (byte) 0x06, (byte) 0x07, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x02, (byte) 0x01, (byte) 0x06, (byte) 0x08, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x03, (byte) 0x01, (byte) 0x07, (byte) 0x03, (byte) 0x42, (byte) 0x00, (byte) 0x04, (byte) 0xFB, (byte) 0x1A, (byte) 0xCA, (byte) 0x21, (byte) 0xD8, (byte) 0xAE, (byte) 0xEC, (byte) 0x9A, (byte) 0x4E, (byte) 0xB5, (byte) 0x1F, (byte) 0x85, (byte) 0x30, (byte) 0x49, (byte) 0x53, (byte) 0xD9, (byte) 0x77, (byte) 0xA1, (byte) 0xAD, (byte) 0x56, (byte) 0x97, (byte) 0x99, (byte) 0x25, (byte) 0x0F, (byte) 0xF8, (byte) 0x63, (byte) 0x98, (byte) 0x7F, (byte) 0x42, (byte) 0xA3, (byte) 0xCD, (byte) 0x9F, (byte) 0xA4, (byte) 0xFF, (byte) 0x57, (byte) 0x1E, (byte) 0xB5, (byte) 0x68, (byte) 0xBC, (byte) 0x6C, (byte) 0x39, (byte) 0x62, (byte) 0x77, (byte) 0xC3, (byte) 0xDC, (byte) 0xB5, (byte) 0x1D, (byte) 0xED, (byte) 0xAE, (byte) 0xE8, (byte) 0x55, (byte) 0x13, (byte) 0xC8, (byte) 0x0A, (byte) 0x5C, (byte) 0x44, (byte) 0x35, (byte) 0x53, (byte) 0x8A, (byte) 0x19, (byte) 0xF5, (byte) 0xA9, (byte) 0x63, (byte) 0x48, (byte) 0xA3, (byte) 0x81, (byte) 0xC0, (byte) 0x30, (byte) 0x81, (byte) 0xBD, (byte) 0x30, (byte) 0x0F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x13, (byte) 0x01, (byte) 0x01, (byte) 0xFF, (byte) 0x04, (byte) 0x05, (byte) 0x30, (byte) 0x03, (byte) 0x01, (byte) 0x01, (byte) 0xFF, (byte) 0x30, (byte) 0x1F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x23, (byte) 0x04, (byte) 0x18, (byte) 0x30, (byte) 0x16, (byte) 0x80, (byte) 0x14, (byte) 0x9E, (byte) 0x0F, (byte) 0x1E, (byte) 0x36, (byte) 0xF3, (byte) 0xF2, (byte) 0x76, (byte) 0xA7, (byte) 0x01, (byte) 0xFE, (byte) 0x8E, (byte) 0x88, (byte) 0x3A, (byte) 0x6E, (byte) 0x26, (byte) 0xA6, (byte) 0x35, (byte) 0xBD, (byte) 0x6A, (byte) 0xFC, (byte) 0x30, (byte) 0x5A, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x1F, (byte) 0x04, (byte) 0x53, (byte) 0x30, (byte) 0x51, (byte) 0x30, (byte) 0x4F, (byte) 0xA0, (byte) 0x34, (byte) 0xA0, (byte) 0x32, (byte) 0x86, (byte) 0x30, (byte) 0x68, (byte) 0x74, (byte) 0x74, (byte) 0x70, (byte) 0x3A, (byte) 0x2F, (byte) 0x2F, (byte) 0x63, (byte) 0x72, (byte) 0x6C, (byte) 0x2E, (byte) 0x64, (byte) 0x70, (byte) 0x2E, (byte) 0x73, (byte) 0x61, (byte) 0x61, (byte) 0x73, (byte) 0x2E, (byte) 0x70, (byte) 0x72, (byte) 0x69, (byte) 0x6D, (byte) 0x65, (byte) 0x6B, (byte) 0x65, (byte) 0x79, (byte) 0x2E, (byte) 0x63, (byte) 0x6F, (byte) 0x6D, (byte) 0x2F, (byte) 0x63, (byte) 0x72, (byte) 0x6C, (byte) 0x2F, (byte) 0x44, (byte) 0x45, (byte) 0x58, (byte) 0x30, (byte) 0x30, (byte) 0x50, (byte) 0x47, (byte) 0x31, (byte) 0x2E, (byte) 0x63, (byte) 0x72, (byte) 0x6C, (byte) 0xA2, (byte) 0x17, (byte) 0xA4, (byte) 0x15, (byte) 0x30, (byte) 0x13, (byte) 0x31, (byte) 0x11, (byte) 0x30, (byte) 0x0F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x04, (byte) 0x03, (byte) 0x0C, (byte) 0x08, (byte) 0x44, (byte) 0x45, (byte) 0x58, (byte) 0x30, (byte) 0x30, (byte) 0x50, (byte) 0x47, (byte) 0x31, (byte) 0x30, (byte) 0x1D, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x0E, (byte) 0x04, (byte) 0x16, (byte) 0x04, (byte) 0x14, (byte) 0x88, (byte) 0xF6, (byte) 0x1E, (byte) 0x81, (byte) 0xBC, (byte) 0x4B, (byte) 0x17, (byte) 0xF0, (byte) 0x5C, (byte) 0x6B, (byte) 0x1B, (byte) 0xE2, (byte) 0x99, (byte) 0x1D, (byte) 0x60, (byte) 0x08, (byte) 0x7C, (byte) 0xCE, (byte) 0xDD, (byte) 0x79, (byte) 0x30, (byte) 0x0E, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x0F, (byte) 0x01, (byte) 0x01, (byte) 0xFF, (byte) 0x04, (byte) 0x04, (byte) 0x03, (byte) 0x02, (byte) 0x01, (byte) 0x86, (byte) 0x30, (byte) 0x0A, (byte) 0x06, (byte) 0x08, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x04, (byte) 0x03, (byte) 0x02, (byte) 0x03, (byte) 0x49, (byte) 0x00, (byte) 0x30, (byte) 0x46, (byte) 0x02, (byte) 0x21, (byte) 0x00, (byte) 0xAA, (byte) 0x69, (byte) 0xCD, (byte) 0x89, (byte) 0x7E, (byte) 0xC6, (byte) 0x63, (byte) 0xAF, (byte) 0x5F, (byte) 0x9E, (byte) 0x15, (byte) 0x81, (byte) 0x87, (byte) 0xDF, (byte) 0x68, (byte) 0x51, (byte) 0xFF, (byte) 0x07, (byte) 0x56, (byte) 0xF0, (byte) 0x0C, (byte) 0x40, (byte) 0x16, (byte) 0x24, (byte) 0x56, (byte) 0x4F, (byte) 0x81, (byte) 0xA1, (byte) 0x9F, (byte) 0x5A, (byte) 0x07, (byte) 0x85, (byte) 0x02, (byte) 0x21, (byte) 0x00, (byte) 0xDA, (byte) 0xEB, (byte) 0xB9, (byte) 0xFD, (byte) 0xB1, (byte) 0x63, (byte) 0xB7, (byte) 0x31, (byte) 0xEB, (byte) 0x06, (byte) 0x61, (byte) 0xF1, (byte) 0xC0, (byte) 0xA1, (byte) 0x93, (byte) 0x28, (byte) 0x71, (byte) 0xA5, (byte) 0x0E, (byte) 0x39, (byte) 0x9A, (byte) 0xD1, (byte) 0xC6, (byte) 0xF5, (byte) 0x19, (byte) 0xEA, (byte) 0xBD, (byte) 0x4C, (byte) 0x9E, (byte) 0x7B, (byte) 0xA0, (byte) 0x13},

                    {(byte) 0x30, (byte) 0x82, (byte) 0x01, (byte) 0xCD, (byte) 0x30, (byte) 0x82, (byte) 0x01, (byte) 0x74, (byte) 0xA0, (byte) 0x03, (byte) 0x02, (byte) 0x01, (byte) 0x02, (byte) 0x02, (byte) 0x14, (byte) 0x19, (byte) 0x05, (byte) 0x2F, (byte) 0xCC, (byte) 0x17, (byte) 0x53, (byte) 0x0B, (byte) 0xFA, (byte) 0x56, (byte) 0xE4, (byte) 0x9D, (byte) 0xCA, (byte) 0xFC, (byte) 0xDA, (byte) 0xCF, (byte) 0x85, (byte) 0x3C, (byte) 0xE5, (byte) 0xBA, (byte) 0x73, (byte) 0x30, (byte) 0x0A, (byte) 0x06, (byte) 0x08, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x04, (byte) 0x03, (byte) 0x02, (byte) 0x30, (byte) 0x13, (byte) 0x31, (byte) 0x11, (byte) 0x30, (byte) 0x0F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x04, (byte) 0x03, (byte) 0x0C, (byte) 0x08, (byte) 0x44, (byte) 0x45, (byte) 0x58, (byte) 0x30, (byte) 0x33, (byte) 0x50, (byte) 0x47, (byte) 0x31, (byte) 0x30, (byte) 0x1E, (byte) 0x17, (byte) 0x0D, (byte) 0x32, (byte) 0x33, (byte) 0x30, (byte) 0x34, (byte) 0x31, (byte) 0x34, (byte) 0x31, (byte) 0x30, (byte) 0x32, (byte) 0x38, (byte) 0x31, (byte) 0x34, (byte) 0x5A, (byte) 0x17, (byte) 0x0D, (byte) 0x32, (byte) 0x35, (byte) 0x30, (byte) 0x34, (byte) 0x31, (byte) 0x33, (byte) 0x31, (byte) 0x30, (byte) 0x32, (byte) 0x38, (byte) 0x31, (byte) 0x33, (byte) 0x5A, (byte) 0x30, (byte) 0x3A, (byte) 0x31, (byte) 0x38, (byte) 0x30, (byte) 0x36, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x04, (byte) 0x03, (byte) 0x0C, (byte) 0x2F, (byte) 0x30, (byte) 0x31, (byte) 0x2C, (byte) 0x30, (byte) 0x30, (byte) 0x30, (byte) 0x30, (byte) 0x2C, (byte) 0x30, (byte) 0x33, (byte) 0x30, (byte) 0x30, (byte) 0x4C, (byte) 0x51, (byte) 0x45, (byte) 0x43, (byte) 0x43, (byte) 0x7A, (byte) 0x41, (byte) 0x42, (byte) 0x41, (byte) 0x77, (byte) 0x41, (byte) 0x41, (byte) 0x2C, (byte) 0x63, (byte) 0x69, (byte) 0x6F, (byte) 0x69, (byte) 0x65, (byte) 0x33, (byte) 0x56, (byte) 0x62, (byte) 0x51, (byte) 0x32, (byte) 0x68, (byte) 0x6C, (byte) 0x5A, (byte) 0x4D, (byte) 0x6A, (byte) 0x64, (byte) 0x55, (byte) 0x6D, (byte) 0x35, (byte) 0x72, (byte) 0x67, (byte) 0x41, (byte) 0x30, (byte) 0x59, (byte) 0x30, (byte) 0x13, (byte) 0x06, (byte) 0x07, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x02, (byte) 0x01, (byte) 0x06, (byte) 0x08, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x03, (byte) 0x01, (byte) 0x07, (byte) 0x03, (byte) 0x42, (byte) 0x00, (byte) 0x04, (byte) 0x51, (byte) 0x18, (byte) 0xC3, (byte) 0x5E, (byte) 0x9E, (byte) 0x41, (byte) 0xE7, (byte) 0xE0, (byte) 0x65, (byte) 0x4F, (byte) 0xEE, (byte) 0x80, (byte) 0x1C, (byte) 0x52, (byte) 0xA9, (byte) 0xC5, (byte) 0xDF, (byte) 0xC5, (byte) 0x10, (byte) 0xEF, (byte) 0x09, (byte) 0x59, (byte) 0x7D, (byte) 0x5C, (byte) 0xCA, (byte) 0x84, (byte) 0x61, (byte) 0xE4, (byte) 0xAF, (byte) 0x9C, (byte) 0x66, (byte) 0x67, (byte) 0x14, (byte) 0x83, (byte) 0x4F, (byte) 0x2B, (byte) 0xC9, (byte) 0x03, (byte) 0xF1, (byte) 0x6F, (byte) 0xAB, (byte) 0xFC, (byte) 0x45, (byte) 0x75, (byte) 0x5B, (byte) 0x01, (byte) 0x83, (byte) 0xF1, (byte) 0xA0, (byte) 0x97, (byte) 0x45, (byte) 0xCD, (byte) 0xFF, (byte) 0xCB, (byte) 0x4E, (byte) 0x2F, (byte) 0x79, (byte) 0x9E, (byte) 0x50, (byte) 0xBE, (byte) 0xD9, (byte) 0xA6, (byte) 0xB5, (byte) 0x8C, (byte) 0xA3, (byte) 0x7F, (byte) 0x30, (byte) 0x7D, (byte) 0x30, (byte) 0x0C, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x13, (byte) 0x01, (byte) 0x01, (byte) 0xFF, (byte) 0x04, (byte) 0x02, (byte) 0x30, (byte) 0x00, (byte) 0x30, (byte) 0x1F, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x23, (byte) 0x04, (byte) 0x18, (byte) 0x30, (byte) 0x16, (byte) 0x80, (byte) 0x14, (byte) 0x88, (byte) 0xF6, (byte) 0x1E, (byte) 0x81, (byte) 0xBC, (byte) 0x4B, (byte) 0x17, (byte) 0xF0, (byte) 0x5C, (byte) 0x6B, (byte) 0x1B, (byte) 0xE2, (byte) 0x99, (byte) 0x1D, (byte) 0x60, (byte) 0x08, (byte) 0x7C, (byte) 0xCE, (byte) 0xDD, (byte) 0x79, (byte) 0x30, (byte) 0x1D, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x25, (byte) 0x04, (byte) 0x16, (byte) 0x30, (byte) 0x14, (byte) 0x06, (byte) 0x08, (byte) 0x2B, (byte) 0x06, (byte) 0x01, (byte) 0x05, (byte) 0x05, (byte) 0x07, (byte) 0x03, (byte) 0x02, (byte) 0x06, (byte) 0x08, (byte) 0x2B, (byte) 0x06, (byte) 0x01, (byte) 0x05, (byte) 0x05, (byte) 0x07, (byte) 0x03, (byte) 0x01, (byte) 0x30, (byte) 0x1D, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x0E, (byte) 0x04, (byte) 0x16, (byte) 0x04, (byte) 0x14, (byte) 0xD3, (byte) 0x09, (byte) 0xE7, (byte) 0x5C, (byte) 0x07, (byte) 0x25, (byte) 0x41, (byte) 0x2D, (byte) 0x7A, (byte) 0x79, (byte) 0x22, (byte) 0xE3, (byte) 0xAA, (byte) 0xCF, (byte) 0xB2, (byte) 0x7F, (byte) 0x7E, (byte) 0xBD, (byte) 0x6B, (byte) 0xE0, (byte) 0x30, (byte) 0x0E, (byte) 0x06, (byte) 0x03, (byte) 0x55, (byte) 0x1D, (byte) 0x0F, (byte) 0x01, (byte) 0x01, (byte) 0xFF, (byte) 0x04, (byte) 0x04, (byte) 0x03, (byte) 0x02, (byte) 0x05, (byte) 0xA0, (byte) 0x30, (byte) 0x0A, (byte) 0x06, (byte) 0x08, (byte) 0x2A, (byte) 0x86, (byte) 0x48, (byte) 0xCE, (byte) 0x3D, (byte) 0x04, (byte) 0x03, (byte) 0x02, (byte) 0x03, (byte) 0x47, (byte) 0x00, (byte) 0x30, (byte) 0x44, (byte) 0x02, (byte) 0x20, (byte) 0x48, (byte) 0xD4, (byte) 0x86, (byte) 0x8C, (byte) 0xF3, (byte) 0x93, (byte) 0xD9, (byte) 0x04, (byte) 0x41, (byte) 0x01, (byte) 0xB6, (byte) 0xF0, (byte) 0x7F, (byte) 0xD6, (byte) 0x8D, (byte) 0x7F, (byte) 0x06, (byte) 0x42, (byte) 0x80, (byte) 0x5F, (byte) 0x85, (byte) 0xDA, (byte) 0x74, (byte) 0xE2, (byte) 0xFE, (byte) 0x9D, (byte) 0xE8, (byte) 0xDD, (byte) 0x35, (byte) 0x07, (byte) 0xF0, (byte) 0x27, (byte) 0x02, (byte) 0x20, (byte) 0x1C, (byte) 0xD1, (byte) 0xBF, (byte) 0x7C, (byte) 0x6C, (byte) 0x7E, (byte) 0xDD, (byte) 0x59, (byte) 0x43, (byte) 0x5E, (byte) 0x32, (byte) 0x49, (byte) 0x25, (byte) 0xFC, (byte) 0xF0, (byte) 0xEB, (byte) 0xB3, (byte) 0xCA, (byte) 0xE2, (byte) 0x11, (byte) 0x0D, (byte) 0x79, (byte) 0x40, (byte) 0x7C, (byte) 0x77, (byte) 0xAA, (byte) 0x3B, (byte) 0x93, (byte) 0xB7, (byte) 0xBC, (byte) 0x04, (byte) 0xCB}

            };


private void resetconnect() {
   {if(doLog) {Log.i(LOG_ID,"resetconnect");};};
   certsize = 0x10000;
   bonded=false;
   phase=-1;
   has_service=false;
   backfilled = false;
   newcertificates=false;
   var gatt=mBluetoothGatt;
   if(nonNull(gatt)) {
      for(final BluetoothGattCharacteristic ch : charact) {
          disablenotification(gatt, ch);
          }
      }
   }
@Override
public synchronized void close() {
   // Retired GATT callbacks are ignored, so teardown owns releasing this lock.
   releaselock();
   // A transfer cut off by the disconnect still saved what arrived.
   syncBackfillToRoom();
   connected = false;
   connectedAttempt = null;
   resetconnect();
   super.close();
   }



static private PendingIntent mkintents(Context context,String id,int alarmrequest) {
       final int alarmflags;
       if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
               alarmflags = PendingIntent.FLAG_IMMUTABLE;
               }
       else
                alarmflags = 0;
       Intent alarmintent = new Intent(context, ConnectReceiver.class);
       alarmintent.setAction(id);
       return getBroadcast(context, alarmrequest++, alarmintent, alarmflags);
     }
private PendingIntent onalarm=null;
static private int alarmrequest=14;
static  PendingIntent  setalarm(long alarmtime,PendingIntent onalarm,String SerialNumber) {
    try {
            Context context=Applic.app;
            if(onalarm==null)
               onalarm= mkintents(context,SerialNumber,alarmrequest);
            {if(doLog) {Log.i(LOG_ID,"setalarm "+alarmtime);};};
            AlarmManager manager= (AlarmManager) context.getSystemService(ALARM_SERVICE);
            manager.setAlarmClock(new AlarmManager.AlarmClockInfo(alarmtime, onalarm), onalarm);
            return onalarm;
            }
       catch(Throwable e) {
           Log.stack(LOG_ID,"setalarm", e);
           return null;
           }
    finally {
        {if(doLog) {Log.i(LOG_ID,"after setalarm");};};
        }
    }
static PendingIntent setIdleAlarm(long elapsedAt, PendingIntent onalarm, String SerialNumber) {
    try {
        Context context = Applic.app;
        if (onalarm == null)
            onalarm = mkintents(context, SerialNumber, alarmrequest);
        {if(doLog) {Log.i(LOG_ID, "setIdleAlarm " + elapsedAt);};};
        AlarmManager manager = (AlarmManager) context.getSystemService(ALARM_SERVICE);
        if (manager == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedAt, onalarm);
            return onalarm;
        }
        return null;
    } catch (Throwable e) {
        Log.stack(LOG_ID, "setIdleAlarm", e);
        return null;
    } finally {
        {if(doLog) {Log.i(LOG_ID, "after setIdleAlarm");};};
    }
}
private void cancelalarm() {
    if(onalarm!=null) {
        {if(doLog) {Log.i(LOG_ID,"cancelalarm");};};
        AlarmManager manager= (AlarmManager) Applic.app.getSystemService(ALARM_SERVICE);
        manager.cancel(onalarm);
        onalarm=null;//TODO: ?????
        }
    }
@Override
public void searchforDeviceAddress() {
    triedinvain=0;
    removedBond=false;
    super.searchforDeviceAddress();
    }
}
