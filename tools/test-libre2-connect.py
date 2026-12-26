#!/usr/bin/env python3
"""Run production Libre 2 reconnect methods against a deterministic BLE/scheduler fake.
Android services and native sensor authentication are deliberately outside this test.
"""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
base = (root / 'Common/src/main/java/tk/glucodata/SuperGattCallback.java').read_text()
libre = (root / 'Common/src/main/java/tk/glucodata/Libre2GattCallback.java').read_text()


def method(source, signature):
    start = source.index(signature)
    brace = source.index('{', start)
    depth, end = 1, brace + 1
    while depth:
        if source[end] == '{':
            depth += 1
        elif source[end] == '}':
            depth -= 1
        end += 1
    return source[start:end]


def field(source, name, end):
    start = source.index(name)
    return source[start:source.index(end, start) + len(end)]


base_methods = '\n'.join(method(base, signature) for signature in [
    'private void connectionAttemptExpired(', 'protected final void watchConnectionAttempt(',
    'protected final synchronized boolean acceptConnectionAttemptCallback(',
    'private Runnable getConnectDevice(', 'public synchronized boolean connectDevice(',
    'private synchronized void markConnectRunnableStarted(', 'protected void pendingConnectEnded(',
    'private synchronized void clearPendingConnect(',
    'public final synchronized void closeGattTransport(', 'public synchronized void disconnect(',
    'public synchronized void setPause(', 'public void onConnectionStateChange(',
    'protected final synchronized void observeApplicationTransportState(', 'private void publishApplicationQuiescence(',
    'public void close()', 'protected void onClosingGattTransport(', 'protected boolean useAutoConnect(',
    'protected void onConnectionAttemptTimeout(',
    'public final boolean hasLocallyConnectedGatt(',
    'void setConStatus(int status)', 'void setConStatus(int status, boolean',
    'static String gattStatusText(', 'protected final void noteLossOfSignal(',
    'protected final void clearLossOfSignalState(', 'private boolean isNotificationSensor(',
    'protected final void recordEstablishedLinkDrop(',
    'public void requestRssi()', 'protected boolean isRssiLinkConnected(', 'private boolean canReadRssi(',
    'protected final void queueRssiRead(', 'public void onReadRemoteRssi(',
])
libre_methods = '\n'.join(method(libre, signature) for signature in [
    'protected boolean useAutoConnect(', 'protected long connectionAttemptTimeoutMillis(',
    'private boolean streaming(', 'private boolean acceptGattCallback(', 'private void cancelDisconnectDeadline(',
    'private void resetConnectionState(', 'private synchronized void retryAfterDisconnect(',
    'private synchronized void requestDisconnect(', 'public synchronized void disconnect(',
    'public synchronized boolean connectDevice(', 'public synchronized boolean reconnect(',
    'public synchronized void setPause(', 'public synchronized void onConnectionStateChange(',
    'public synchronized void onServicesDiscovered(', 'public synchronized void onDescriptorWrite(',
    'public synchronized void onCharacteristicWrite(', 'public synchronized void onCharacteristicChanged(',
    'protected boolean isRssiLinkConnected(', 'public synchronized void close()',
    'private Runnable forCurrentGatt(', 'private void runPendingBleStep(', 'private void endBLEHandler(',
    'private void streamPacketReceived(', 'private synchronized void streamSilent(',
    'private void logLinkEnd(', 'private void holdRelink(', 'protected void onClosingGattTransport(',
])

# Fields and all lifecycle/entry-point methods above come from production sources.
# Only Android/JNI calls and the glucose/authentication payload handlers are fake.
java = r'''
package tk.glucodata;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import android.bluetooth.BluetoothProfile;
import static java.util.Objects.nonNull;

class SuperGattCallback {
    static boolean doLog=false, isWearable=false, autoconnect=true;
    static final int GATT_SUCCESS=0;
    static final String LOG_ID="test";
    boolean stop, connectPending;
    private volatile boolean retired;
    private static final String SIGNAL_LOSS_STATUS="Loss of signal";
    private static final AtomicReferenceFieldUpdater<SuperGattCallback, String> statusUpdater =
        AtomicReferenceFieldUpdater.newUpdater(SuperGattCallback.class, String.class, "constatstatusstr");
    static Runnable beforeStatusCompareAndSet = () -> {};
    private static final ConnectionStatusUpdater CONNECTION_STATUS = new ConnectionStatusUpdater();
    private static class ConnectionStatusUpdater {
        boolean compareAndSet(SuperGattCallback callback, String current, String replacement) {
            beforeStatusCompareAndSet.run();
            return statusUpdater.compareAndSet(callback, current, replacement);
        }
    }
    private final Object lossStateLock=new Object();
    private boolean lossRecorded=false;
    private volatile boolean lossNotified=false;
    static long lastfoundL=0L;
    long dataptr=1L, foundtime, connectTime, showtime=60_000L;
    long[] charcha={0L,0L}, constatchange={0L,0L}, wrotepass={0L,0L};
    String SerialNumber="synthetic", mActiveDeviceAddress="fake", mDeviceName, handshake;
    volatile String constatstatusstr="";
    int sensorgen=1, readrssi=9999;
    BluetoothGatt mBluetoothGatt, locallyConnectedGatt;
    BluetoothDevice mActiveBluetoothDevice=new BluetoothDevice();
    ScheduledFuture<?> pendingConnectFuture;
    static SensorBluetooth blueone=new SensorBluetooth();
    static class SensorBluetooth {
        static SensorBluetooth blueone=SuperGattCallback.blueone;
        boolean enabled=true; boolean bluetoothIsEnabled(){return enabled;} void scanStarter(int delay){}
    }
    static class CloneSensorRegistry { static boolean clone; static boolean isCloneSensor(String s){return clone;} }
    static class SensorOwnershipRuntime { static boolean blocked; static boolean blocksLocalConnection(String s){return blocked;} static void onSourceTransportQuiescenceChanged(String s){} }
    static class WearSensorClaim { static int releases; static void onLocalGattDisconnected(String s){releases++;} }
    static class Natives { static int resets; static void resetbluetooth(long ptr){resets++;} static long lastglucosetime(){return 0L;} static String lastsensorname(){return "synthetic";} }
    static class SensorIdentity { static boolean matches(String a,String b){return a!=null&&a.equals(b);} }
    static class Notify {
        static int signalLoss;
        static void notifySignalLoss(long lastReadingMillis){signalLoss++;}
        static boolean hasSignalLoss(){return false;}
        static void clearSignalLoss(){}
    }
    static class SystemClock { static long elapsedRealtime(){return Applic.scheduler.now;} }
    static class Build { static class VERSION { static int SDK_INT=37; } static class VERSION_CODES { static int M=23; } }
    static class R { static class string { static int turn_on_nearby_devices_permission=0; } }
    static class Log {
        static List<String> lines=new ArrayList<>();
        static void i(String a,String b){lines.add(b);} static void d(String a,String b){} static void e(String a,String b){}
        static void stack(String a,String b,Throwable t){throw new AssertionError(b,t);}
    }
    static class BleErrorHistory {
        static List<String> events=new ArrayList<>();
        static void record(String sensor,String status,long at){events.add(status);}
    }
    static class BluetoothGatt {
        static final int GATT_SUCCESS=0;
        int closed, disconnected, discoveries, writes, rssiReads; boolean discoverySucceeds=true;
        void disconnect(){disconnected++;} void close(){closed++;}
        boolean discoverServices(){discoveries++;return discoverySucceeds;}
        boolean readRemoteRssi(){rssiReads++;return true;}
        BluetoothDevice getDevice(){return new BluetoothDevice();}
        BluetoothGattService getService(UUID u){return new BluetoothGattService();}
        boolean setCharacteristicNotification(BluetoothGattCharacteristic c,boolean v){return true;}
        boolean writeDescriptor(BluetoothGattDescriptor d){writes++;return true;}
    }
    static class BluetoothDevice {
        static int TRANSPORT_LE=2; int calls; List<Boolean> modes=new ArrayList<>();
        List<BluetoothGatt> gatts=new ArrayList<>();
        String getName(){return "fake";} String getAddress(){return "fake";}
        BluetoothGatt connectGatt(Object app,boolean auto,SuperGattCallback cb,int... transport){
            check(gatts.stream().allMatch(g->g.closed==1),"connectGatt before old transport closed");
            calls++;modes.add(auto);BluetoothGatt g=new BluetoothGatt();gatts.add(g);return g;
        }
    }
    static class BluetoothGattCharacteristic {
        static final UUID RAW=UUID.randomUUID();
        UUID getUuid(){return RAW;} byte[] getValue(){return new byte[46];}
        BluetoothGattDescriptor getDescriptor(UUID u){return new BluetoothGattDescriptor();}
    }
    static class BluetoothGattDescriptor {
        static byte[] ENABLE_NOTIFICATION_VALUE={1,0};
        boolean setValue(byte[] v){return true;}
        BluetoothGattCharacteristic getCharacteristic(){return new BluetoothGattCharacteristic();}
    }
    static class BluetoothGattService {
        BluetoothGattCharacteristic getCharacteristic(UUID u){return new BluetoothGattCharacteristic();}
    }
    static class Applic {
        static final Applic app=new Applic(); static Scheduler scheduler;
        static Applic getContext(){return app;} String getString(int id){return "";}
        static void Toaster(String s){} static void Toaster(int id){} static boolean mayscan(){return true;}
        Handler getHandler(){return new Handler();}
    }
    static class Handler { void removeCallbacks(Runnable task){} }
    static class Scheduler extends ScheduledThreadPoolExecutor {
        long now; List<Job> jobs=new ArrayList<>();
        Scheduler(){super(1);}
        public void execute(Runnable r){schedule(r,0,TimeUnit.MILLISECONDS);}
        public ScheduledFuture<?> schedule(Runnable r,long delay,TimeUnit unit){Job j=new Job(r,now+unit.toMillis(delay));jobs.add(j);return j;}
        void advance(long delta){long target=now+delta;while(true){Job j=jobs.stream().filter(x->!x.done&&x.at<=target).min(Comparator.comparingLong(x->x.at)).orElse(null);if(j==null)break;now=j.at;j.fire();}now=target;}
        Job last(){return jobs.get(jobs.size()-1);}
    }
    static class Job implements ScheduledFuture<Object> {
        Runnable task; long at; boolean done,cancelled;
        Job(Runnable r,long a){task=r;at=a;}
        void fire(){done=true;if(!cancelled)task.run();}
        public boolean cancel(boolean interrupt){cancelled=true;done=true;return true;}
        public boolean isCancelled(){return cancelled;}public boolean isDone(){return done;}
        public Object get(){return null;}public Object get(long t,TimeUnit u){return null;}
        public long getDelay(TimeUnit u){return 0;}public int compareTo(Delayed d){return 0;}
    }
    protected long connectionAttemptTimeoutMillis(){return 0L;}
    boolean allowConnectWithoutDataptr(){return false;}
    void armConnectCallbackLatency(){} void noteFirstGattCallback(String s,BluetoothGatt g){}
    int priorityRequests;
    void setpriority(BluetoothGatt g){priorityRequests++;} void setGattOptions(BluetoothGatt g){}
    void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int s){}
    void disablenotification(BluetoothGatt g,BluetoothGattCharacteristic c){}
    static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
'''
java += field(base, 'private final GattApplicationQuiescence<BluetoothGatt>', 'private volatile ApplicationReleaseSnapshot applicationReleaseSnapshot;')
java += field(base, 'private final GattConnectDeadline<BluetoothGatt> connectDeadline', '}, this::connectionAttemptExpired);')
java += field(base, 'private static final long RSSI_CALLBACK_TIMEOUT_MS', ';')
java += field(base, 'private static final RssiReadQueue<BluetoothGatt> rssiReads', 'TimeUnit.MILLISECONDS));')
java += '\n' + base_methods + '\n}\nclass Libre2GattCallback extends SuperGattCallback {\n'
java += field(libre, 'private final GattConnectDeadline<BluetoothGatt> disconnectDeadline', '}, this::retryAfterDisconnect);')
java += field(libre, 'private static final long STREAM_SILENCE_MILLIS', ';')
java += field(libre, 'private final GattConnectDeadline<BluetoothGatt> streamDeadline', '}, this::streamSilent);')
java += field(libre, 'private long linkConnectedAt', ';') + field(libre, 'private int linkPackets', ';')
java += field(libre, 'private static final long RELINK_DELAY_MILLIS', ';') + field(libre, 'private boolean linkWasUp', ';')
java += field(libre, 'private long relinkNotBefore', ';')
java += r'''
    BluetoothGatt disconnectingGatt;
    long reconnectDelayMillis;
    boolean connected, pack1, pack2, justenablednotification, failedbefore;
    int conphase, BLELoginposted, frames, logins, consecutiveConnectFailures;
    long bleLoginGeneration;
    Runnable mBLELoginHandler;
    BluetoothGattCharacteristic BLELogincharacteristic, CompositeRawDatacharacteristic, characteristic;
    static UUID mADCCustomServiceUUID=UUID.randomUUID(), mCharacteristicConfigDescriptor=UUID.randomUUID();
    static UUID mCharacteristicUUID_CompositeRawData=BluetoothGattCharacteristic.RAW, mCharacteristicUUID_BLELogin=UUID.randomUUID();
    boolean m2831x(){logins++;conphase=1;return true;}
    void writeBLELogin(){logins++;conphase=2;}
    void phase2(byte[] value){logins++;} void phase3(byte[] value){logins++;} void closeManagedGen2(){}
    void oldonCharacteristicChanged(byte[] value){frames++;streamPacketReceived();}
    static void showCharacter(String s,BluetoothGattCharacteristic c){}
'''
java += libre_methods
java += r'''
    static Libre2GattCallback fresh(){
        Applic.scheduler=new Scheduler();CloneSensorRegistry.clone=false;SensorOwnershipRuntime.blocked=false;
        Log.lines.clear();
        Natives.resets=0;WearSensorClaim.releases=0;
        Libre2GattCallback cb=new Libre2GattCallback();cb.connectDevice(0);Applic.scheduler.advance(0);
        check(cb.mActiveBluetoothDevice.calls==1,"initial connect");
        check(!cb.mActiveBluetoothDevice.modes.get(0),"Libre 2 inherited global autoConnect=true");
        check(cb.priorityRequests==0,"setpriority called before STATE_CONNECTED");
        return cb;
    }
    static void ignoredCallbacks(Libre2GattCallback cb,BluetoothGatt retired){
        BluetoothGatt current=cb.mBluetoothGatt;int calls=cb.mActiveBluetoothDevice.calls;
        String status=cb.constatstatusstr;long lost=cb.constatchange[1];
        cb.onConnectionStateChange(retired,0,2);cb.onConnectionStateChange(retired,19,0);
        cb.onServicesDiscovered(retired,0);cb.onDescriptorWrite(retired,null,133);
        cb.onCharacteristicWrite(retired,null,0);cb.onCharacteristicChanged(retired,null);
        cb.onReadRemoteRssi(retired,-12,0);
        check(cb.mBluetoothGatt==current&&cb.mActiveBluetoothDevice.calls==calls,"retired callback disturbed replacement");
        check(cb.frames==0&&cb.logins==0&&cb.readrssi==9999,"retired payload callback acted");
        check(Objects.equals(status,cb.constatstatusstr)&&lost==cb.constatchange[1],"retired callback changed status");
        check(Natives.resets==0,"retired status 19 reset authentication");
    }
    public static void main(String[] args){
        // The reported trace: repeated ~30s failures, then a healthy streaming connection.
        Libre2GattCallback cb=fresh();BluetoothGatt old=null;
        BleErrorHistory.events.clear();
        for(int status:new int[]{8,147,147,133,19}){
            old=cb.mBluetoothGatt;Applic.scheduler.advance(30_000);
            cb.onConnectionStateChange(old,status,0);
            check(old.closed==1&&cb.mBluetoothGatt==null,"disconnect did not retire old GATT");
            Applic.scheduler.advance(0);ignoredCallbacks(cb,old);
        }
        check(cb.mActiveBluetoothDevice.calls==6,"failed attempts did not each get a fresh transport");
        check(cb.mActiveBluetoothDevice.modes.stream().noneMatch(Boolean::booleanValue),"reconnect used autoConnect");
        check(BleErrorHistory.events.isEmpty(),"retrying connect attempts were persisted as BLE errors");
        check("Status=19".equals(cb.constatstatusstr),"last attempt status was not kept live");
        BluetoothGatt current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        check(cb.constatstatusstr.isEmpty(),"successful connect did not retire the stale transport status");
        cb.onServicesDiscovered(current,0);cb.onCharacteristicChanged(current,new BluetoothGattCharacteristic());
        check(current.discoveries==1&&cb.logins==1&&cb.frames==1,"healthy streaming did not resume");
        for(int minute=0;minute<6;minute++){Applic.scheduler.advance(60_000);cb.onCharacteristicChanged(current,new BluetoothGattCharacteristic());}
        check(cb.mBluetoothGatt==current&&current.disconnected==0,"healthy connection expired");

        // #798: an old loss alarm ran six seconds after a successful minute reading.
        // reconnectall calls reconnect(now) directly, without shouldreconnect's glucose guard.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        long alarmNow=cb.connectTime+3_000_000L;
        cb.charcha[0]=alarmNow-6_000L;
        cb.reconnect(alarmNow);
        check(current.disconnected==0&&cb.mBluetoothGatt==current,
                "loss alarm disconnected a healthy stream six seconds after glucose");
        check(!"Loss of signal".equals(cb.constatstatusstr),"healthy stream recorded a false loss");
        // A recent frame without glucose also keeps the existing no-reading protection.
        cb.charcha[0]=0;cb.charcha[1]=alarmNow-6_000L;cb.reconnect(alarmNow);
        check(current.disconnected==0,"loss alarm disconnected a sensor reporting no glucose");
        // Both kinds of progress must become stale before the periodic fallback recovers it.
        cb.charcha[0]=cb.charcha[1]=alarmNow-cb.showtime-1_000L;cb.reconnect(alarmNow);
        check(current.disconnected==1,"stale stream no longer gets periodic recovery");

        // Ownership's idle nudge unpauses and calls reconnect directly. A recent
        // reading from the retired session must not keep a disconnected driver idle.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        long nudgeNow=cb.connectTime+90_000L;
        cb.charcha[0]=nudgeNow-6_000L;
        cb.setPause(true);cb.close();cb.setPause(false);
        check(!cb.hasLocallyConnectedGatt(),"closed handoff retained a local connection");
        // close() hung up a link that was up, so the nudge waits out the relink delay.
        cb.reconnect(nudgeNow);Applic.scheduler.advance(RELINK_DELAY_MILLIS);
        check(cb.mActiveBluetoothDevice.calls==2,
                "recent glucose suppressed idle ownership nudge after unpause");
        // A GATT reference whose attempt never connected is not a healthy link either.
        cb=fresh();current=cb.mBluetoothGatt;
        nudgeNow=cb.connectTime+90_000L;cb.charcha[0]=nudgeNow-6_000L;
        cb.reconnect(nudgeNow);Applic.scheduler.advance(2_000);
        check(current.closed==1&&cb.mActiveBluetoothDevice.calls==2,
                "recent glucose suppressed recovery of a never-connected GATT");

        // #773: a real status-8 loss ten seconds after glucose must still recover.
        // Short CONNECTED/status-19 links can fail before discovery for many attempts.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        cb.charcha[0]=System.currentTimeMillis()-10_000L;
        cb.onConnectionStateChange(current,8,0);Applic.scheduler.advance(0);
        check(current.closed==1&&cb.mActiveBluetoothDevice.calls==2,
                "recent glucose suppressed recovery from a real link loss");
        for(int attempt=0;attempt<24;attempt++){
            old=cb.mBluetoothGatt;Applic.scheduler.advance(30_000);
            cb.onConnectionStateChange(old,147,0);Applic.scheduler.advance(0);
            check(old.closed==1,"pre-discovery timeout retained the old GATT");
            old=cb.mBluetoothGatt;Applic.scheduler.advance(26_000);
            cb.onConnectionStateChange(old,0,2);Applic.scheduler.advance(3_000);
            cb.onConnectionStateChange(old,19,0);Applic.scheduler.advance(0);
            check(old.closed==1,"short connected link retained the old GATT");
        }
        check(cb.mActiveBluetoothDevice.calls==50&&cb.logins==0&&cb.frames==0,
                "pre-discovery retry sequence fabricated login or packet progress");

        // ColorOS delivered CONNECTED twice for one GATT, causing two discoveries.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        cb.sensorgen=2;cb.onServicesDiscovered(current,0);cb.onDescriptorWrite(current,null,0);
        check(cb.conphase==2,"test handshake did not reach challenge phase");
        int startedLogins=cb.logins;
        cb.mBLELoginHandler=cb.forCurrentGatt(()->{});
        Runnable pendingLogin=cb.mBLELoginHandler;
        doLog=true;
        Applic.scheduler.advance(1_000);cb.onConnectionStateChange(current,0,2);
        check(current.discoveries==1,"duplicate CONNECTED restarted service discovery");
        check(cb.mBLELoginHandler==pendingLogin&&cb.conphase==2,
                "duplicate CONNECTED cancelled an in-flight login retry");
        // Independently duplicate service results must not reset phase 2 back to phase 1.
        cb.onServicesDiscovered(current,0);
        doLog=false;
        check(cb.logins==startedLogins&&cb.conphase==2,
                "duplicate discovery restarted the security handshake");
        check(Log.lines.stream().anyMatch(s->s.contains("ignoring duplicate CONNECTED"))
                &&Log.lines.stream().anyMatch(s->s.contains("ignoring duplicate service discovery, phase=2")),
                "ignored duplicate callbacks disappeared from recorded diagnostics");
        // A duplicate must not move the original silence deadline later.
        Applic.scheduler.advance(149_000);
        check(current.disconnected==1,"duplicate CONNECTED extended the handshake deadline");
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        cb.sensorgen=2;cb.onServicesDiscovered(current,0);cb.onServicesDiscovered(current,133);
        check(current.disconnected==1,"active handshake hid a service-discovery failure");

        // 2026-11-20 trace: the challenge arrived before Android confirmed the challenge
        // request, so the login write was refused as busy. It must go out on that confirmation,
        // not 100 ms later, and a confirmation without a refused step sends nothing.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        cb.sensorgen=2;cb.onServicesDiscovered(current,0);cb.onDescriptorWrite(current,null,0);
        final Libre2GattCallback busy=cb;final int[] sent={0};
        busy.mBLELoginHandler=busy.forCurrentGatt(()->{sent[0]++;busy.BLELoginposted=0;busy.mBLELoginHandler=null;});
        busy.BLELoginposted=1;Runnable dispatched=busy.mBLELoginHandler;
        busy.onCharacteristicWrite(current,new BluetoothGattCharacteristic(),0);
        check(sent[0]==1,"refused login write waited for its timed retry");
        // A timed retry already dispatched before removeCallbacks() must not send it again.
        dispatched.run();
        check(sent[0]==1,"dispatched retry repeated a completed login step");
        busy.onCharacteristicWrite(current,new BluetoothGattCharacteristic(),0);
        busy.mBLELoginHandler=busy.forCurrentGatt(()->sent[0]++);busy.BLELoginposted=0;
        busy.onDescriptorWrite(current,null,0);
        check(sent[0]==1,"write confirmation sent a step that was never refused");

        // A drop of an established link is a real outage and stays in history; a failed
        // connect attempt above is only live status.
        cb=fresh();BleErrorHistory.events.clear();current=cb.mBluetoothGatt;
        cb.onConnectionStateChange(current,0,2);cb.onServicesDiscovered(current,0);
        cb.onCharacteristicChanged(current,new BluetoothGattCharacteristic());
        cb.onConnectionStateChange(current,8,0);
        check(BleErrorHistory.events.equals(List.of("Status=8")),"established-link drop was not recorded");

        // A loss report wins if it arrives after success has inspected the old transport status.
        SuperGattCallback statusCallback = new SuperGattCallback();
        BleErrorHistory.events.clear();
        statusCallback.setConStatus(8);
        beforeStatusCompareAndSet = () -> statusCallback.noteLossOfSignal(System.currentTimeMillis());
        try {
            statusCallback.setConStatus(BluetoothGatt.GATT_SUCCESS);
        } finally {
            beforeStatusCompareAndSet = () -> {};
        }
        check("Loss of signal".equals(statusCallback.constatstatusstr),"success cleared a newer loss status");
        check(BleErrorHistory.events.equals(List.of("Status=8", "Loss of signal")),
            "transport failure and loss report did not retain their own history entries");

        // A CONNECTED link that stops streaming is retired through the same fresh-GATT path.
        cb=fresh();BleErrorHistory.events.clear();Notify.signalLoss=0;current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.onServicesDiscovered(current,0);
        cb.onCharacteristicChanged(current,new BluetoothGattCharacteristic());
        Applic.scheduler.advance(100_000);cb.requestRssi();Applic.scheduler.advance(0);
        check(current.rssiReads==1,"connected link did not request RSSI");
        cb.onReadRemoteRssi(current,-70,0);
        check(cb.readrssi==-70,"current RSSI callback was not recorded");
        Applic.scheduler.advance(49_999);check(current.disconnected==0,"stream watchdog early or RSSI extended it");
        Applic.scheduler.advance(1);
        check(current.disconnected==1&&"Loss of signal".equals(cb.constatstatusstr),"silent stream not recovered");
        check(BleErrorHistory.events.equals(List.of("Loss of signal")),"real stream loss was not recorded once");
        check(Notify.signalLoss==1,"signal-loss notification was not posted once");
        cb.noteLossOfSignal(System.currentTimeMillis());
        check(Notify.signalLoss==1,"signal-loss notification repeated for the same outage");
        cb.onConnectionStateChange(current,8,0);Applic.scheduler.advance(0);
        check(BleErrorHistory.events.equals(List.of("Loss of signal")),"disconnect code replaced the loss-of-signal event");
        check(current.closed==1&&cb.mActiveBluetoothDevice.calls==1,"reconnected before the old link could drop");
        Applic.scheduler.advance(RELINK_DELAY_MILLIS);
        check(cb.mActiveBluetoothDevice.calls==2&&cb.mBluetoothGatt!=current,"silent stream got no fresh GATT");
        BluetoothGatt fresh=cb.mBluetoothGatt;cb.onConnectionStateChange(fresh,0,2);
        for(int minute=0;minute<5;minute++){Applic.scheduler.advance(60_000);cb.onCharacteristicChanged(fresh,new BluetoothGattCharacteristic());}
        check(fresh.disconnected==0&&cb.mBluetoothGatt==fresh&&cb.mActiveBluetoothDevice.calls==2,"retired stream deadline acted on replacement");

        // Tester trace 2026-11-21: app start and adding a Sibionics sensor called connectDevice on a
        // streaming link; the restart reconnected within milliseconds and never logged in again.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.onServicesDiscovered(current,0);
        cb.onCharacteristicChanged(current,new BluetoothGattCharacteristic());
        Applic.scheduler.advance(60_000);check(cb.connectDevice(0),"connect request on a streaming link refused");
        check(current.disconnected==0&&cb.mBluetoothGatt==current&&cb.mActiveBluetoothDevice.calls==1,"connect request restarted a streaming link");
        // A link without a frame is still restarted, but only after the old link had time to drop.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.onServicesDiscovered(current,0);
        cb.connectDevice(0);check(current.disconnected==1,"handshaking link not restarted");
        cb.onConnectionStateChange(current,0,0);Applic.scheduler.advance(RELINK_DELAY_MILLIS-1);
        check(current.closed==1&&cb.mActiveBluetoothDevice.calls==1,"own hang-up reconnected onto the old link");
        Applic.scheduler.advance(1);check(cb.mActiveBluetoothDevice.calls==2,"own hang-up never reconnected");
        // A drop the sensor or the radio reported needs no wait.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        cb.onConnectionStateChange(current,8,0);Applic.scheduler.advance(0);
        check(cb.mActiveBluetoothDevice.calls==2,"remote drop waited for the relink delay");
        // Manual Reconnect pauses first, so DISCONNECTED takes the stop -> close() path, then
        // resumes after 500 ms and asks for a connect 200 ms later. The wait still holds.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.onServicesDiscovered(current,0);
        cb.onCharacteristicChanged(current,new BluetoothGattCharacteristic());
        cb.setPause(true);cb.disconnect();cb.onConnectionStateChange(current,0,0);
        check(current.closed==1,"paused hang-up not closed");
        Applic.scheduler.advance(500);cb.setPause(false);cb.connectDevice(200);
        Applic.scheduler.advance(RELINK_DELAY_MILLIS-501);
        check(cb.mActiveBluetoothDevice.calls==1,"manual reconnect skipped the relink delay");
        Applic.scheduler.advance(1);check(cb.mActiveBluetoothDevice.calls==2,"manual reconnect never connected");
        // A failed sensor removal pauses, closes only the transport, resumes and connects at once.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        cb.setPause(true);cb.closeGattTransport();check(current.closed==1,"transport not closed");
        cb.setPause(false);cb.connectDevice(0);
        Applic.scheduler.advance(RELINK_DELAY_MILLIS-1);
        check(cb.mActiveBluetoothDevice.calls==1,"direct transport close skipped the relink delay");
        Applic.scheduler.advance(1);check(cb.mActiveBluetoothDevice.calls==2,"direct transport close never reconnected");
        // A connect attempt that never came up has no link to wait for.
        cb=fresh();cb.setPause(true);cb.closeGattTransport();cb.setPause(false);cb.connectDevice(0);
        Applic.scheduler.advance(0);check(cb.mActiveBluetoothDevice.calls==2,"unconnected transport close waited");

        // A handshake that stalls after CONNECTED is bounded by the same deadline.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.onServicesDiscovered(current,0);
        Applic.scheduler.advance(150_000);check(current.disconnected==1,"stalled handshake not recovered");
        Applic.scheduler.advance(2_000);check(current.closed==1&&cb.mActiveBluetoothDevice.calls==1,"stalled handshake reconnected onto the old link");
        Applic.scheduler.advance(RELINK_DELAY_MILLIS);check(cb.mActiveBluetoothDevice.calls==2,"stalled handshake got no fresh GATT");

        // Pause and close cancel it.
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.setPause(true);
        Applic.scheduler.advance(600_000);check(current.disconnected<=1&&cb.mActiveBluetoothDevice.calls==1&&!"Loss of signal".equals(cb.constatstatusstr),"paused link hit stream watchdog");
        cb=fresh();current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);cb.close();
        Applic.scheduler.advance(600_000);check(cb.mActiveBluetoothDevice.calls==1&&!"Loss of signal".equals(cb.constatstatusstr),"closed link hit stream watchdog");

        // Periodic recovery waits for DISCONNECTED and duplicate requests do not extend the fallback.
        cb=fresh();old=cb.mBluetoothGatt;cb.onConnectionStateChange(old,0,2);
        check(cb.reconnect(cb.connectTime+60_001),"periodic reconnect rejected");
        check(old.closed==0&&old.disconnected==1&&cb.mActiveBluetoothDevice.calls==1,"reconnect closed before DISCONNECTED");
        Job fallback=Applic.scheduler.last();Applic.scheduler.advance(1_000);cb.connectDevice(0);cb.disconnect();
        check(old.disconnected==1,"duplicate disconnect request");
        cb.onConnectionStateChange(old,0,2);check(old.discoveries==1,"late connected result restarted login while disconnecting");
        cb.onServicesDiscovered(old,0);cb.onCharacteristicChanged(old,null);
        Applic.scheduler.advance(999);check(old.closed==0,"fallback early");
        Applic.scheduler.advance(1);check(old.closed==1&&cb.mActiveBluetoothDevice.calls==1,"missing DISCONNECTED did not close after 2s");
        Applic.scheduler.advance(RELINK_DELAY_MILLIS);check(cb.mActiveBluetoothDevice.calls==2,"missing DISCONNECTED did not recover");
        ignoredCallbacks(cb,old);current=cb.mBluetoothGatt;fallback.task.run();
        check(cb.mBluetoothGatt==current&&cb.mActiveBluetoothDevice.calls==2,"dispatched fallback disturbed replacement");

        // Delivered DISCONNECTED cancels fallback, respects requested delay, and clears packet/login state.
        cb=fresh();old=cb.mBluetoothGatt;cb.conphase=4;cb.pack1=cb.pack2=true;
        cb.BLELogincharacteristic=new BluetoothGattCharacteristic();cb.connectDevice(500);
        fallback=Applic.scheduler.last();cb.onConnectionStateChange(old,0,0);
        check(cb.conphase==0&&!cb.pack1&&!cb.pack2&&cb.BLELogincharacteristic==null,"old handshake/packet state survived");
        Applic.scheduler.advance(499);check(cb.mActiveBluetoothDevice.calls==1,"connect delay ignored");
        Applic.scheduler.advance(1);check(cb.mActiveBluetoothDevice.calls==2,"delayed fresh connect missing");
        fallback.task.run();check(cb.mActiveBluetoothDevice.calls==2,"cancelled fallback retried twice");

        // Diagnostic disconnect/connect requests must retain the later requested delay.
        cb=fresh();old=cb.mBluetoothGatt;cb.disconnect();fallback=Applic.scheduler.last();
        cb.connectDevice(100);
        check(Applic.scheduler.last()==fallback&&old.disconnected==1,"delay update restarted disconnect");
        cb.onConnectionStateChange(old,0,0);
        Applic.scheduler.advance(99);check(cb.mActiveBluetoothDevice.calls==1,"diagnostic reconnect delay ignored");
        Applic.scheduler.advance(1);check(cb.mActiveBluetoothDevice.calls==2,"diagnostic reconnect missing");
        fallback.task.run();check(cb.mActiveBluetoothDevice.calls==2,"diagnostic fallback retried twice");

        // Later resume requests update the delay without moving the original 2s fallback.
        cb=fresh();old=cb.mBluetoothGatt;cb.disconnect();fallback=Applic.scheduler.last();
        Applic.scheduler.advance(1_000);cb.connectDevice(500);
        Applic.scheduler.advance(500);cb.connectDevice(750);
        check(Applic.scheduler.last()==fallback&&old.disconnected==1,"resume extended disconnect deadline");
        Applic.scheduler.advance(499);check(old.closed==0,"updated-delay fallback early");
        Applic.scheduler.advance(1);
        check(old.closed==1&&cb.mActiveBluetoothDevice.calls==1,"fallback ignored updated reconnect delay");
        Applic.scheduler.advance(749);check(cb.mActiveBluetoothDevice.calls==1,"latest reconnect delay ignored");
        Applic.scheduler.advance(1);check(cb.mActiveBluetoothDevice.calls==2,"updated reconnect missing");
        ignoredCallbacks(cb,old);fallback.task.run();
        check(cb.mActiveBluetoothDevice.calls==2,"updated-delay fallback retried twice");

        // A silent connection result retains the shared deadline; intermediate states do not cancel it.
        cb=fresh();old=cb.mBluetoothGatt;cb.onConnectionStateChange(old,0,1);
        Applic.scheduler.advance(119_999);check(old.closed==0,"connection deadline early");
        Applic.scheduler.advance(1);check(old.closed==1&&cb.mActiveBluetoothDevice.calls==2,"silent connect never recovered");
        ignoredCallbacks(cb,old);

        // Service/descriptor failures use the bounded path too.
        cb=fresh();old=cb.mBluetoothGatt;old.discoverySucceeds=false;cb.onConnectionStateChange(old,0,2);
        Applic.scheduler.advance(2_000+RELINK_DELAY_MILLIS);check(old.closed==1&&cb.mActiveBluetoothDevice.calls==2,"discovery failure stuck");
        cb=fresh();old=cb.mBluetoothGatt;cb.onDescriptorWrite(old,null,133);
        Applic.scheduler.advance(2_000);check(old.closed==1&&cb.mActiveBluetoothDevice.calls==2,"descriptor failure stuck");
        cb=fresh();old=cb.mBluetoothGatt;cb.justenablednotification=true;cb.onConnectionStateChange(old,19,0);
        check(Natives.resets==1&&!cb.justenablednotification,"existing status 19 auth policy lost");

        // close, pause, removal and ownership changes cannot resurrect a local sensor.
        cb=fresh();cb.disconnect();fallback=Applic.scheduler.last();cb.close();fallback.task.run();
        Applic.scheduler.advance(120_000);check(cb.mActiveBluetoothDevice.calls==1,"close resurrected sensor");
        cb=fresh();cb.disconnect();fallback=Applic.scheduler.last();cb.setPause(true);cb.setPause(false);fallback.task.run();
        Applic.scheduler.advance(120_000);check(cb.mActiveBluetoothDevice.calls==1,"pause/resume resurrected cancelled disconnect");
        cb=fresh();old=cb.mBluetoothGatt;cb.disconnect();cb.setPause(true);cb.onConnectionStateChange(old,0,0);
        Applic.scheduler.advance(120_000);check(old.closed==1&&cb.mActiveBluetoothDevice.calls==1,"paused callback reopened sensor");
        for(int guard=0;guard<3;guard++){
            cb=fresh();old=cb.mBluetoothGatt;cb.disconnect();
            if(guard==0)cb.dataptr=0;else if(guard==1)CloneSensorRegistry.clone=true;else SensorOwnershipRuntime.blocked=true;
            Applic.scheduler.advance(120_000);check(old.closed==1&&cb.mActiveBluetoothDevice.calls==1,"fallback ignored stop/ownership guard");
            cb=fresh();if(guard==0)cb.dataptr=0;else if(guard==1)CloneSensorRegistry.clone=true;else SensorOwnershipRuntime.blocked=true;
            Applic.scheduler.advance(120_000);check(cb.mActiveBluetoothDevice.calls==1,"connect deadline ignored removal/ownership");
        }
        cb=fresh();cb.close();cb.connectDevice(0);cb.setPause(true);Applic.scheduler.advance(0);
        check(cb.mActiveBluetoothDevice.calls==1,"queued connect ignored pause");
        cb=fresh();cb.close();cb.connectDevice(500);cb.disconnect();Applic.scheduler.advance(120_000);
        check(cb.mActiveBluetoothDevice.calls==1,"disconnect without GATT failed to cancel queued connect");
        cb=fresh();old=cb.mBluetoothGatt;cb.setPause(true);cb.disconnect();Applic.scheduler.advance(120_000);
        check(old.closed==1&&cb.mActiveBluetoothDevice.calls==1,"disconnect after pause failed to retire transport");

        // Handler retries already dispatched before cancellation are tied to their original GATT.
        // Production code stores each step in mBLELoginHandler, as these tests do.
        cb=fresh();old=cb.mBluetoothGatt;int[] retries={0};Runnable login=cb.mBLELoginHandler=cb.forCurrentGatt(()->retries[0]++);
        login.run();check(retries[0]==1,"current login retry rejected");
        cb.disconnect();login.run();check(retries[0]==1,"login ran while disconnecting");
        cb.onConnectionStateChange(old,0,0);Applic.scheduler.advance(0);login.run();
        check(retries[0]==1,"retired login retry acted on fresh transport");
        cb.onConnectionStateChange(cb.mBluetoothGatt,0,2);cb.disconnect();Applic.scheduler.advance(2_000);
        check(WearSensorClaim.releases==1,"local connection claim survived retirement");
        cb=fresh();login=cb.mBLELoginHandler=cb.forCurrentGatt(()->retries[0]++);cb.setPause(true);cb.setPause(false);login.run();
        check(retries[0]==1,"cancelled login ran after pause/resume on the same GATT");
        login=cb.forCurrentGatt(()->retries[0]++);Runnable replacement=cb.mBLELoginHandler=cb.forCurrentGatt(()->retries[0]++);
        login.run();check(retries[0]==1,"superseded login ran on the same GATT");
        replacement.run();check(retries[0]==2,"replacement login rejected");
        System.out.println("PASS: Libre 2 fresh-GATT recovery, healthy-alarm guard, duplicate callbacks, stream watchdog, callback isolation, deadlines, cancellation, ownership and login retries");
    }
}
'''
with tempfile.TemporaryDirectory(prefix='libre2-connect-') as directory:
    directory = Path(directory)
    (directory / 'Libre2GattCallback.java').write_text(java)
    (directory / 'BluetoothProfile.java').write_text(
        'package android.bluetooth; public class BluetoothProfile {'
        'public static final int STATE_CONNECTED=2,STATE_CONNECTING=1,STATE_DISCONNECTED=0;}')
    subprocess.run(['javac', '-d', str(directory), str(directory / 'Libre2GattCallback.java'),
                    str(directory / 'BluetoothProfile.java'),
                    str(root / 'Common/src/main/java/tk/glucodata/GattApplicationQuiescence.java'),
                    str(root / 'Common/src/main/java/tk/glucodata/GattConnectDeadline.java'),
                    str(root / 'Common/src/main/java/tk/glucodata/RssiReadQueue.java')], check=True)
    subprocess.run(['java', '-cp', str(directory), 'tk.glucodata.Libre2GattCallback'], check=True)
