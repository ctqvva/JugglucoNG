#!/usr/bin/env python3
"""Execute Dexcom's production recovery methods against deterministic Android fakes."""
from pathlib import Path
import re
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
source = (root / 'Common/src/dex/java/tk/glucodata/DexGattCallback.java').read_text()
roster_source = (root / 'Common/src/main/java/tk/glucodata/SensorBluetooth.java').read_text()
base = (root / 'Common/src/main/java/tk/glucodata/SuperGattCallback.java').read_text()
slot_source = (root / 'Common/src/main/java/tk/glucodata/DexcomBluetoothSlot.java').read_text()
# The real slot store, compiled against the fake preferences below.
slot_class = re.sub(r'^(package|import) [^\n]*\n', '', slot_source, flags=re.M)
slot_class = re.sub(r'\bSharedPreferences\b', 'Prefs', slot_class).replace('public final class', 'final class')


def method(signature, source=source):
    start = source.index(signature)
    # Java comments and literals can contain unmatched braces.
    masked = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
                    lambda match: ' ' * len(match.group()), source)
    end = masked.index('{', start) + 1
    depth = 1
    while depth:
        if masked[end] == '{': depth += 1
        elif masked[end] == '}': depth -= 1
        end += 1
    return re.sub(r'@SuppressLint\([^)]*\)|@NonNull\s*', '', source[start:end])


methods = '\n'.join(method(s) for s in [
    'public DexGattCallback(', 'private void preferBackgroundConnect(',
    'protected boolean useAutoConnect(', 'protected long connectionAttemptTimeoutMillis(',
    'protected void onConnectionAttemptTimeout(', 'public synchronized boolean connectDevice(',
    'private static boolean canUseIdleAlarmForShortReconnect(', 'private void acquireReconnectLock(',
    'private void waitShortReconnect(', 'private void runShortReconnect(',
    'protected synchronized void pendingConnectEnded(', 'private synchronized void cancelShortReconnect(',
    'private synchronized void releaseReconnectLock(',
    'public synchronized void setPause(', 'public synchronized void free(',
    'public synchronized void bonded(',
    'public synchronized void onConnectionStateChange(', 'public synchronized void close(',
    'static private PendingIntent mkintents(', 'static  PendingIntent  setalarm(',
    'static PendingIntent setIdleAlarm(', 'private void cancelalarm(',
    'public synchronized void onDescriptorWrite(', 'public synchronized void onServicesDiscovered(',
    'public synchronized void onCharacteristicChanged(' if 'public synchronized void onCharacteristicChanged(' in source
    else 'public void onCharacteristicChanged(',
    'private static PowerManager.WakeLock getwakelock(', 'private void getlock(',
    'private synchronized void releaselock(' if 'private synchronized void releaselock(' in source
    else 'private void releaselock(',
    'private void authenticate(', 'static private boolean equalpart(',
    'static boolean    createBond(', 'private void resetCerts(', 'private void resetconnect(',
    'private    void getdata(', 'private long warmupMsec(', 'private boolean isWarmupReading(', 'private static String hexBytes(',
    'private void docmd0(', 'private void requestAuth(', 'public int getAuthSlot(',
    'public synchronized boolean changeAuthSlot(', 'public String mygetDeviceName(',
])
fields = source[source.index('private static final long DEXCOM_WARMUP_MSEC'):source.index('    public DexGattCallback(')]
phase_start = source.index('private int phase =')
phase_end = source.index(';', source.index('private static final int GetData', phase_start)) + 1
fields += source[phase_start:phase_end]
bond_start = source.index('private static final byte[][] bondBytes')
fields += source[bond_start:source.index(';', bond_start) + 1]
roster_field = re.search(r'public static final \w+<SuperGattCallback> gattcallbacks = new \w+<>\(\);', roster_source).group()
roster_methods = method('public static ArrayList<SuperGattCallback> mygatts()', roster_source)
body = r'''
package tk.glucodata;
import java.util.*;
import java.util.concurrent.*;
import java.lang.reflect.Method;
import static java.util.Objects.nonNull;
class System {
    static long now=1_760_000_000_000L;
    static long currentTimeMillis(){return now;}
    static long nanoTime(){return java.lang.System.nanoTime();}
    static void arraycopy(Object a,int ai,Object b,int bi,int n){java.lang.System.arraycopy(a,ai,b,bi,n);}
    static final java.io.PrintStream out=java.lang.System.out;
}
class SystemClock {
    static long elapsed=500_000L;
    static long elapsedRealtime(){return elapsed;}
}
class SuperGattCallback {
    static boolean defaultAuto, alarmClock, doLog=false, isWearable=false;
    static final String LOG_ID="test", ALARM_SERVICE="alarm", POWER_SERVICE="power";
    static final int BOND_NONE=10, BOND_BONDED=12;
    boolean stop, removedBond, connected, bonded, justdata, lastDataInvalidDuringWarmup, backfilled, has_service;
    long dataptr, showtime, foundtime, datatime, sampletime, lastWarmupRetryAt, sensorstartmsec;
    int triedinvain, payloadCalls, unbondCalls, certsize, startpacket;
    boolean newcertificates;byte[] packet;
    byte[] certinbuf, lastWrite;int certinbufiter;
    static final int TRANSPORT_LE=2;
    static final int GATT_SUCCESS=0;
    BluetoothGattCharacteristic[] charact={new BluetoothGattCharacteristic(),new BluetoothGattCharacteristic(),new BluetoothGattCharacteristic(),new BluetoothGattCharacteristic()};
    String SerialNumber, mActiveDeviceAddress, handshake;
    volatile String mDeviceName;
    long[] constatchange={0,0}, wrotepass={0,0};
    BluetoothGatt mBluetoothGatt;BluetoothDevice mActiveBluetoothDevice=new BluetoothDevice();
    int directCalls, closes, rescans, disconnects, dataCommands;
    boolean scheduledConnect;
    static Applic app=Applic.app;
    long executorDelay=-1;
    SuperGattCallback(String serial,long ptr,int gen){SerialNumber=serial;dataptr=ptr;mActiveDeviceAddress=Natives.getDeviceAddress(ptr,true);}
    protected boolean useAutoConnect(){return defaultAuto;}
    protected long connectionAttemptTimeoutMillis(){return 0;}
    protected void onConnectionAttemptTimeout(){}
    protected synchronized boolean connectScheduled(){return scheduledConnect;}
    protected void pendingConnectEnded(){}
    public synchronized boolean connectDevice(long delay){
        directCalls++;executorDelay=delay;mBluetoothGatt=new BluetoothGatt();return true;
    }
    public void close(){closes++;mBluetoothGatt=null;}
    public void setPause(boolean pause){stop=pause;}
    public void onConnectionStateChange(BluetoothGatt g,int status,int state){}
    public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status){}
    public void onServicesDiscovered(BluetoothGatt g,int status){}
    public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value){}
    boolean discover(BluetoothGatt g){payloadCalls++;return true;}
    void tryer(Runnable r){r.run();}void enableIndication(BluetoothGatt g,BluetoothGattCharacteristic c){}
    void askbackfill(){}void syncBackfillToRoom(){}void noteBackfillRecords(byte[] v){}void write(int which,byte[] value){lastWrite=value;}
    void cmd(BluetoothGatt g,int num){}
    void enableGattDescriptor(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value){}
    void getcert(byte[] v){payloadCalls++;}void handleGlucoseResult(long res,long time){
        payloadCalls++;
        lastPublishedTime=time;
        if(publicationEntered!=null){
            if(!Thread.holdsLock(this))throw new AssertionError("native processing lost callback monitor");
            publicationEntered.countDown();
            try{if(!publicationContinue.await(5,TimeUnit.SECONDS))throw new AssertionError("publication gate timed out");}
            catch(InterruptedException e){throw new AssertionError(e);}
            SensorBluetooth.mygatts();
            if(dataptr==0)throw new AssertionError("native pointer freed during reading");
        }
    }
    long lastPublishedTime;
    static CountDownLatch publicationEntered,publicationContinue;
    synchronized void free(){setPause(true);close();dataptr=0;}
    boolean acceptConnectionAttemptCallback(BluetoothGatt g,int state){return g==mBluetoothGatt&&!stop;}
    boolean connectPending;
    // PRODUCTION_QUIESCENCE
    void noteFirstGattCallback(String s,BluetoothGatt g){}
    void disconnect(){disconnects++;}
    void bonded(){}void getdatacmd(){dataCommands++;}void disablenotification(BluetoothGatt g,BluetoothGattCharacteristic c){}
    void searchforDeviceAddress(){rescans++;mActiveDeviceAddress=null;}
    void unbond(){unbondCalls++;removedBond=true;} void setConStatus(int status){}
    int certificateRequests;void askcertificate(int phase){certificateRequests++;}void sendcerts(){}void saveDeviceName(){}
    static boolean dexKnownSensor(long p){return true;} static boolean getalarmclock(){return alarmClock;}
    static PendingIntent getBroadcast(Context c,int id,Intent i,int flags){return new PendingIntent(i.action);}
}
class BluetoothProfile {static final int STATE_CONNECTED=2,STATE_CONNECTING=1,STATE_DISCONNECTED=0;}
class BluetoothDevice {static final int BOND_BONDING=11;String name;boolean denyConnect;int getBondState(){return 12;}boolean createBond(){return true;}String getName(){if(denyConnect)throw new SecurityException("no BLUETOOTH_CONNECT");return name;}}
class BluetoothGatt {static final int GATT_CONNECTION_TIMEOUT=147,GATT_SUCCESS=0;BluetoothDevice getDevice(){return new BluetoothDevice();}int discoveries;boolean discoveryResult=true;boolean discoverServices(){if(!Thread.holdsLock(PowerManager.owner))throw new AssertionError("discovery outside callback monitor");discoveries++;return discoveryResult;}}
class BluetoothGattCharacteristic {static final int WRITE_TYPE_DEFAULT=2;void setWriteType(int t){}UUID getUuid(){return UUID.randomUUID();}}
class BluetoothGattDescriptor {BluetoothGattCharacteristic characteristic;BluetoothGattDescriptor(BluetoothGattCharacteristic c){characteristic=c;}BluetoothGattCharacteristic getCharacteristic(){return characteristic;}byte[] getValue(){return new byte[]{0};}UUID getUuid(){return UUID.randomUUID();}}
class Build {static class VERSION {static int SDK_INT=36;}static class VERSION_CODES {static int M=23,P=28,S=31,TIRAMISU=33;}}
class android {static class os {static class Build extends tk.glucodata.Build {}}}
class CloneSensorRegistry {static boolean clone;static boolean isCloneSensor(String s){return clone;}}
class SensorOwnershipRuntime {static boolean blocked;static boolean blocksLocalConnection(String s){return blocked;}static void onSourceTransportQuiescenceChanged(String s){}}
class Natives {
    static String stored="F0:00:00:00:00:01";
    static long lastGlucose=-1;static boolean aesSuccess=true;static int resets;
    static long sampleAge, result=100, packetStatus;static boolean saveName;
    static boolean dexcomProcessData(long ptr,byte[] value,long[] timeres){
        timeres[0]-=sampleAge;timeres[1]=result;timeres[2]=packetStatus;return saveName;
    }
    static long getSensorStartmsec(long ptr){return 0;}
    static int warmupMinutes=30;
    static int getSensorWarmupMinutes(long ptr){return warmupMinutes;}
    static void dexEndBackfill(long ptr){}
    static String savedDeviceName;
    static String getDeviceAddress(long p,boolean fresh){return fresh?null:stored;}
    static String dexGetDeviceName(long p){return savedDeviceName;}
    static long lastglucosetime(){return lastGlucose<0?System.currentTimeMillis():lastGlucose;}
    static boolean authenticated=true;
    static boolean isAuthenticated(long p){return authenticated;}static boolean dexbackfill(long p,byte[] v){return false;}
    static boolean dex8AES(long p,byte[] input,int from,byte[] output,int to){
        if(input.length<from+8)throw new AssertionError("JNI AES input would read beyond packet");
        if(!aesSuccess)return false;
        Arrays.fill(output,to,to+8,(byte)0x53);return true;
    }
    static void dexResetKeys(long p){resets++;}
    static int getDexCertSize(byte[] v){return 0;}static byte[] dexChallenger(byte[] v){return v;}
}
class Random {static void fillbytes(byte[] b){Arrays.fill(b,(byte)0x11);}}
class Log {static void i(String a,String b){}static void d(String a,String b){}static void e(String a,String b){}static void stack(String a,String b,Throwable t){}static void showbytes(String s,byte[] v){}}
class Uri {static Uri parse(String s){return new Uri();}}
class R {static class raw {static int bonded=1;}}
class Ringtone {void setLooping(boolean b){}void play(){}}
class RingtoneManager {static Ringtone getRingtone(Context c,Uri u){return new Ringtone();}}
class Context {String getPackageName(){return "test";}static final int MODE_PRIVATE=0;Object getSystemService(String s){return s.equals("power")?Applic.power:Applic.alarms;}}
class PowerManager {
    static final int PARTIAL_WAKE_LOCK=1;
    static Object owner;static int releases;
    boolean ignoringBatteryOptimizations;
    List<WakeLock> created=new ArrayList<>();
    boolean isIgnoringBatteryOptimizations(String pkg){return ignoringBatteryOptimizations;}
    WakeLock newWakeLock(int level,String tag){WakeLock w=new WakeLock();created.add(w);return w;}
    static class WakeLock {
        boolean held, referenceCounted=true;long timeout;
        void setReferenceCounted(boolean r){referenceCounted=r;}
        boolean isHeld(){return held;}
        void acquire(){held=true;timeout=0;}
        void acquire(long ms){held=true;timeout=ms;}
        void release(){
            if(!Thread.holdsLock(owner))throw new AssertionError("wake lock released outside callback monitor");
            if(!held)throw new AssertionError("wake lock released twice");
            held=false;releases++;
        }
    }
}
class Intent {String action;Intent(Context c,Class<?> cls){}void setAction(String s){action=s;}}
class ConnectReceiver {}
class PendingIntent {static final int FLAG_IMMUTABLE=1;String serial;PendingIntent(String s){serial=s;}}
class AlarmManager {
    static final int RTC_WAKEUP=0, ELAPSED_REALTIME_WAKEUP=2;
    boolean refused, idleRefused, canScheduleExact=true;int scheduled, idleScheduled, cancelled, idleType;long at;PendingIntent pending;
    static class AlarmClockInfo {long at;AlarmClockInfo(long a,PendingIntent p){at=a;}}
    void setAlarmClock(AlarmClockInfo info,PendingIntent p){if(refused)throw new SecurityException();scheduled++;at=info.at;pending=p;}
    boolean canScheduleExactAlarms(){return canScheduleExact;}
    void setExactAndAllowWhileIdle(int type,long triggerAt,PendingIntent p){if(idleRefused)throw new SecurityException();idleScheduled++;idleType=type;at=triggerAt;pending=p;}
    void cancel(PendingIntent p){cancelled++;if(p==pending)pending=null;}
}
class Prefs {
    Map<String,Boolean> values=new HashMap<>();
    Map<String,Integer> ints=new HashMap<>();
    boolean getBoolean(String key,boolean fallback){return values.getOrDefault(key,fallback);}
    int getInt(String key,int fallback){return ints.getOrDefault(key,fallback);}
    boolean contains(String key){return values.containsKey(key)||ints.containsKey(key);}
    Prefs edit(){return this;}Prefs putBoolean(String key,boolean v){values.put(key,v);return this;}
    Prefs putInt(String key,int v){ints.put(key,v);return this;}void apply(){}
}
'''+slot_class+r'''
class Applic extends Context {
    static boolean isWearable;static Applic app=new Applic();static Prefs prefs=new Prefs();static AlarmManager alarms=new AlarmManager();
    static PowerManager power=new PowerManager();
    static class Scheduled implements ScheduledFuture<Object> {
        final Runnable task;final long delayMs;boolean cancelled;
        Scheduled(Runnable r,long d){task=r;delayMs=d;}
        public boolean cancel(boolean mayInterrupt){cancelled=true;return true;}
        public boolean isCancelled(){return cancelled;}
        public boolean isDone(){return cancelled;}
        public Object get(){return null;}
        public Object get(long t,TimeUnit u){return null;}
        public long getDelay(TimeUnit u){return delayMs;}
        public int compareTo(Delayed o){return 0;}
    }
    static class Scheduler {
        List<Scheduled> queued=new ArrayList<>();
        ScheduledFuture<?> schedule(Runnable r,long delay,TimeUnit unit){
            Scheduled s=new Scheduled(r,unit.toMillis(delay));queued.add(s);return s;
        }
        void runLast(){Scheduled s=queued.remove(queued.size()-1);s.task.run();}
        void clear(){queued.clear();}
    }
    static Scheduler scheduler=new Scheduler();
    void redraw(){}
    static List<Runnable> ui=new ArrayList<>();static void RunOnUiThread(Runnable r){ui.add(r);}
    static void runUi(){for(Runnable r:new ArrayList<>(ui))r.run();ui.clear();}
    Prefs getSharedPreferences(String s,int mode){return prefs;}static void wakemirrors(){}
}
class SensorBluetooth {
    static SensorBluetooth blueone=new SensorBluetooth();
'''+roster_field+roster_methods+r'''
    void connectToActiveDevice(SuperGattCallback cb,long delay){cb.connectDevice(delay);}
}
public class DexGattCallback extends SuperGattCallback {
    PendingIntent onalarm;static int alarmrequest=14;
    private PowerManager.WakeLock wakelock;
    private final byte[] random8=new byte[8];
'''+fields+methods+r'''
    static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
    static DexGattCallback fresh(){
        Applic.prefs=new Prefs();Applic.alarms=new AlarmManager();
        Applic.power=new PowerManager();Applic.scheduler.clear();PowerManager.releases=0;Applic.ui.clear();
        defaultAuto=false;alarmClock=false;isWearable=false;CloneSensorRegistry.clone=false;SensorOwnershipRuntime.blocked=false;
        Natives.lastGlucose=-1;Natives.aesSuccess=true;Natives.resets=0;Natives.authenticated=true;
        Natives.sampleAge=0;Natives.result=100;Natives.saveName=false;Natives.packetStatus=0;System.now=1_760_000_000_000L;
        Natives.warmupMinutes=30;
        DexGattCallback cb=new DexGattCallback("sensor-A",1);PowerManager.owner=cb;cb.connectDevice(0);return cb;
    }
    static boolean waitsUnderLock(DexGattCallback cb,long delayMs){
        return Applic.alarms.pending==null&&cb.shortReconnectPending
            &&!Applic.scheduler.queued.isEmpty()
            &&Applic.scheduler.queued.get(Applic.scheduler.queued.size()-1).delayMs==delayMs
            &&cb.reconnectlock!=null&&cb.reconnectlock.held&&!cb.reconnectlock.referenceCounted
            &&cb.reconnectlock.timeout==delayMs+2000;
    }
    static boolean waitsOnIdleAlarm(DexGattCallback cb,long delayMs){
        return Applic.alarms.scheduled==0&&Applic.alarms.idleScheduled==1
            &&Applic.alarms.idleType==AlarmManager.ELAPSED_REALTIME_WAKEUP&&Applic.alarms.pending!=null
            &&Applic.alarms.at==SystemClock.elapsedRealtime()+delayMs&&!cb.shortReconnectPending
            &&(cb.reconnectlock==null||!cb.reconnectlock.held);
    }
    static boolean shortWaitEnded(DexGattCallback cb){
        return cb.reconnectlock==null||!cb.reconnectlock.held;
    }
    static void publicationAndTeardownFinish(boolean remove) throws Exception {
        final DexGattCallback cb=fresh();
        final BluetoothGatt current=cb.mBluetoothGatt;
        SensorBluetooth.gattcallbacks.clear();SensorBluetooth.gattcallbacks.add(cb);
        publicationEntered=new CountDownLatch(1);publicationContinue=new CountDownLatch(1);
        final CountDownLatch teardownStarted=new CountDownLatch(1),finished=new CountDownLatch(2);
        final List<Throwable> errors=Collections.synchronizedList(new ArrayList<>());
        Thread reading=new Thread(()->{
            try{cb.onCharacteristicChanged(current,cb.charact[0],new byte[]{0x4e});}
            catch(Throwable e){errors.add(e);}finally{finished.countDown();}
        });
        Thread teardown=new Thread(()->{
            teardownStarted.countDown();
            try{synchronized(SensorBluetooth.gattcallbacks){
                if(remove){cb.free();SensorBluetooth.gattcallbacks.remove(cb);}else cb.setPause(true);
            }}
            catch(Throwable e){errors.add(e);}finally{finished.countDown();}
        });
        reading.setDaemon(true);teardown.setDaemon(true);
        reading.start();check(publicationEntered.await(2,TimeUnit.SECONDS),"reading did not reach publication");
        teardown.start();check(teardownStarted.await(2,TimeUnit.SECONDS),"teardown did not start");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(teardown.getState()!=Thread.State.BLOCKED&&System.nanoTime()<deadline)Thread.sleep(1);
        check(teardown.getState()==Thread.State.BLOCKED,"teardown did not contend with reading");
        CountDownLatch snapshotRead=new CountDownLatch(1);
        Thread reader=new Thread(()->{
            try{check(SensorBluetooth.mygatts().contains(cb),"snapshot lost current callback");}
            catch(Throwable e){errors.add(e);}finally{snapshotRead.countDown();}
        });
        reader.setDaemon(true);reader.start();
        boolean readable=snapshotRead.await(2,TimeUnit.SECONDS);
        publicationContinue.countDown();
        check(readable,"UI roster snapshot blocked behind reading/teardown");
        check(finished.await(2,TimeUnit.SECONDS),"reading/teardown lock inversion deadlocked");
        check(errors.isEmpty(),"concurrent reading failure: "+errors);
        check(cb.payloadCalls==1&&cb.stop,"reading or teardown lost");
        check(SensorBluetooth.mygatts().contains(cb)!=remove,"teardown lost roster membership update");
        cb.onCharacteristicChanged(current,cb.charact[0],new byte[]{0x4e});
        check(cb.payloadCalls==1,"paused/removed callback published again");
        publicationEntered=null;publicationContinue=null;
        SensorBluetooth.gattcallbacks.clear();
    }
    static void stableRosterSnapshots() {
        DexGattCallback first=fresh(),second=fresh();
        SensorBluetooth.gattcallbacks.clear();SensorBluetooth.gattcallbacks.add(first);
        ArrayList<SuperGattCallback> snapshot=SensorBluetooth.mygatts();
        Iterator<SuperGattCallback> iterator=SensorBluetooth.gattcallbacks.iterator();
        SensorBluetooth.gattcallbacks.remove(first);SensorBluetooth.gattcallbacks.add(second);
        check(snapshot.size()==1&&snapshot.get(0)==first,"roster snapshot changed after mutation");
        check(iterator.next()==first&&!iterator.hasNext(),"roster iteration changed after mutation");
        snapshot.clear();check(SensorBluetooth.mygatts().get(0)==second,"snapshot mutated live roster");
        SensorBluetooth.gattcallbacks.clear();
    }
    static void emptySession(DexGattCallback cb) {
        if(cb.mBluetoothGatt==null) {System.now+=5000;cb.connectDevice(0);}
        BluetoothGatt gatt=cb.mBluetoothGatt;
        cb.onConnectionStateChange(gatt,0,BluetoothProfile.STATE_CONNECTED);
        cb.phase=GetData;
        cb.onConnectionStateChange(gatt,19,BluetoothProfile.STATE_DISCONNECTED);
    }
    static void preservesBondBeforeFirstReading() {
        for(boolean known:new boolean[]{false,true}) {
            DexGattCallback cb=fresh();cb.known=known;Natives.lastGlucose=0;
            emptySession(cb);
            check(cb.unbondCalls==0,"first live-link disconnect before BG erased bond (known="+known+")");
            check(cb.triedinvain==1&&cb.mActiveDeviceAddress.equals(Natives.stored),"empty session lost retry count or address");
        }
        for(boolean wear:new boolean[]{false,true}) {
            DexGattCallback cb=fresh();cb.known=false;isWearable=wear;
            int sessions=wear?3:6;
            for(int i=1;i<=sessions;i++) {
                emptySession(cb);
                check(cb.unbondCalls==(i==sessions?1:0),"empty-session bond recovery fired too early or never fired");
            }
            check(cb.removedBond&&cb.triedinvain==-10,"bond recovery did not reset retry state");
        }
        for(boolean wear:new boolean[]{false,true}) {
            DexGattCallback cb=fresh();cb.known=true;isWearable=wear;
            int sessions=wear?3:6;
            for(int i=1;i<=sessions;i++) {
                if(cb.mBluetoothGatt==null) {System.now+=5000;cb.connectDevice(0);}
                BluetoothGatt gatt=cb.mBluetoothGatt;
                cb.onConnectionStateChange(gatt,0,2);cb.phase=ChallengeReply;
                cb.onCharacteristicChanged(gatt,cb.charact[1],new byte[]{0x05,0,3});
                check(Natives.resets==i&&cb.disconnects==i,"bond rejection did not reset keys/disconnect");
                cb.onConnectionStateChange(gatt,19,0);
                check(cb.unbondCalls==(i==sessions?1:0),"repeated pre-data bond failures did not recover within bounds");
            }
        }
        DexGattCallback cb=fresh();cb.datatime=System.currentTimeMillis();cb.triedinvain=100;Natives.lastGlucose=0;
        emptySession(cb);check(cb.unbondCalls==0&&cb.triedinvain==100,"sensor with readings lost its bond");
        cb=fresh();cb.known=false;cb.triedinvain=5;
        cb.onConnectionStateChange(cb.mBluetoothGatt,147,0);
        check(cb.unbondCalls==0&&cb.triedinvain==5&&cb.useAutoConnect(),"failed dial counted as an empty live session");
        cb=fresh();BluetoothGatt old=cb.mBluetoothGatt;cb.onConnectionStateChange(old,0,2);
        cb.close();cb.connectDevice(0);cb.phase=GetData;
        cb.onConnectionStateChange(old,19,0);
        check(cb.unbondCalls==0&&cb.triedinvain==0,"retired disconnect altered bond recovery");
        cb=fresh();cb.triedinvain=100;Natives.lastGlucose=0;old=cb.mBluetoothGatt;
        cb.onConnectionStateChange(old,0,2);cb.close();cb.connectDevice(0);
        cb.onConnectionStateChange(cb.mBluetoothGatt,147,0);
        check(cb.unbondCalls==0&&cb.triedinvain==100,"missing old disconnect let a failed dial erase the bond");
    }
    static void recognizesVerifiedSensor() {
        byte[] response=new byte[17];Arrays.fill(response,1,9,(byte)0x53);
        DexGattCallback cb=fresh();cb.known=false;cb.phase=RequestAuth;
        cb.onCharacteristicChanged(cb.mBluetoothGatt,cb.charact[1],response);
        check(cb.known&&cb.phase==ChallengeReply,"verified sensor stayed unknown until first BG");
        cb=fresh();cb.known=false;cb.phase=RequestAuth;response[1]^=1;
        cb.onCharacteristicChanged(cb.mBluetoothGatt,cb.charact[1],response);
        check(!cb.known&&Natives.resets==1&&cb.disconnects==1,"mismatched challenge established identity");
        cb=fresh();cb.known=false;cb.phase=RequestAuth;Natives.aesSuccess=false;
        cb.onCharacteristicChanged(cb.mBluetoothGatt,cb.charact[1],new byte[17]);
        check(!cb.known&&Natives.resets==1&&cb.disconnects==1,"failed native AES established identity");
        Arrays.fill(response,1,9,(byte)0x53);
        for(int length:new int[]{0,8,9,16}) {
            cb=fresh();cb.known=false;cb.phase=RequestAuth;
            cb.onCharacteristicChanged(cb.mBluetoothGatt,cb.charact[1],Arrays.copyOf(response,length));
            check(!cb.known&&Natives.resets==1&&cb.disconnects==1,"truncated challenge established identity");
        }
    }
    static void quietReconnectsRespectReceptionAndSampleTime() {
        for(boolean wear:new boolean[]{false,true}) {
            DexGattCallback cb=fresh();isWearable=wear;
            BluetoothGatt gatt=cb.mBluetoothGatt;
            cb.onConnectionStateChange(gatt,0,2);
            long received=System.now;Natives.sampleAge=120000;
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            check(cb.datatime==received&&cb.sampletime==received-120000,"response/sample clocks were mixed");
            check(cb.lastPublishedTime==received-120000,"published glucose lost its actual timestamp");
            cb.onConnectionStateChange(gatt,19,0);
            check(waitsUnderLock(cb,7000)&&cb.directCalls==1,"old sample caused immediate post-reading reconnect");
            check(cb.useAutoConnect()&&cb.wakelock==null,"post-reading policy/wake lock regressed");
            cb.connectDevice(0);gatt=cb.mBluetoothGatt;
            cb.onConnectionStateChange(gatt,0,2);
            check(!cb.connected&&cb.wakelock==null,"old sample bypassed recent-response guard");
            cb.onConnectionStateChange(gatt,19,0);
            check(waitsUnderLock(cb,5000)&&cb.directCalls==2,"recent-response link loss redialled immediately");

            cb=fresh();isWearable=wear;gatt=cb.mBluetoothGatt;
            cb.onConnectionStateChange(gatt,0,2);Natives.sampleAge=120000;
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            System.now+=10000;cb.onConnectionStateChange(gatt,19,0);
            check(waitsUnderLock(cb,5000)&&cb.directCalls==1,"elapsed quiet period bypassed reconnect floor");

            cb=fresh();isWearable=wear;alarmClock=true;gatt=cb.mBluetoothGatt;
            Natives.sampleAge=120000;cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(Applic.alarms.at==System.now+152500,"next-slot alarm followed reception instead of sample age");

            cb=fresh();isWearable=wear;alarmClock=true;gatt=cb.mBluetoothGatt;
            Natives.sampleAge=120000;Natives.result=0;Natives.packetStatus=2;
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(cb.lastPublishedTime==0,"display-only packet published glucose");
            check(Applic.alarms.at==System.now+152500,"display-only packet lost next-slot timing");

            cb=fresh();isWearable=wear;alarmClock=true;gatt=cb.mBluetoothGatt;
            Natives.sampleAge=280000;cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(waitsUnderLock(cb,5000),"past slot alarm bypassed reconnect floor");

            cb=fresh();isWearable=wear;alarmClock=true;gatt=cb.mBluetoothGatt;
            cb.datatime=System.now;cb.justdata=true;cb.sampletime=0;
            cb.onConnectionStateChange(gatt,19,0);
            check(Applic.alarms.at==System.now+272500,"missing sample time lost reception fallback");

            cb=fresh();isWearable=wear;gatt=cb.mBluetoothGatt;
            cb.onConnectionStateChange(gatt,0,2);cb.onConnectionStateChange(gatt,19,0);
            check(waitsUnderLock(cb,5000)&&cb.directCalls==1&&!cb.useAutoConnect(),"empty live session redialled immediately or changed direct policy");
            cb.setPause(true);
            check(shortWaitEnded(cb)&&Applic.alarms.pending==null,"pause retained empty-session reconnect wait");

            cb=fresh();isWearable=wear;gatt=cb.mBluetoothGatt;
            cb.onConnectionStateChange(gatt,133,0);
            check(cb.directCalls==2&&Applic.alarms.scheduled==0&&cb.useAutoConnect(),"failed dial acquired a quiet delay");

            cb=fresh();isWearable=wear;gatt=cb.mBluetoothGatt;
            Natives.result=0;Natives.packetStatus=1;cb.sensorstartmsec=System.now-600000;
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(Applic.alarms.at==cb.sensorstartmsec+1800000+15000,"warmup timing was replaced with quiet delay");
            // A 15-day G7 warms up for 62 minutes; a reading past the old 30-minute
            // window is still warm-up and must not be scheduled as the next slot.
            cb=fresh();gatt=cb.mBluetoothGatt;
            Natives.result=0;Natives.packetStatus=1;Natives.warmupMinutes=62;cb.sensorstartmsec=System.now-40*60000;
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(Applic.alarms.at==cb.sensorstartmsec+62*60000+15000,"15-day warmup window ignored");

            cb=fresh();gatt=cb.mBluetoothGatt;
            Natives.result=0;Natives.warmupMinutes=62;cb.sensorstartmsec=System.now-40*60000;
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(waitsUnderLock(cb,7000),"sensor failure delayed reconnect until warmup ended");
        }
    }
    static void shortReconnectWaits() {
        for(boolean wear:new boolean[]{false,true}) {
            // Non-exempt: short wait runs under bounded partial wake lock, never setAlarmClock.
            DexGattCallback cb=fresh();isWearable=wear;cb.close();
            int calls=cb.directCalls;
            check(cb.connectDevice(5000)&&waitsUnderLock(cb,5000)&&Applic.alarms.scheduled==0&&Applic.alarms.idleScheduled==0,"non-exempt 5s wait did not use timed wake lock");
            cb.scheduledConnect=true;
            Applic.scheduler.runLast();
            check(cb.directCalls==calls+1&&cb.reconnectlock.held,"lock released before async connect ended");
            cb.scheduledConnect=false;cb.pendingConnectEnded();
            check(shortWaitEnded(cb),"pendingConnectEnded did not release short-wait lock");

            // Superseded short wait cancels previous ScheduledFuture and ignores stale runnable.
            cb=fresh();isWearable=wear;cb.close();calls=cb.directCalls;
            cb.connectDevice(5000);
            Applic.Scheduled first=Applic.scheduler.queued.get(0);
            cb.connectDevice(6000);
            check(first.cancelled,"superseded short-wait future was not cancelled");
            first.task.run();
            check(cb.directCalls==calls&&cb.reconnectlock.held,"stale short-wait runnable fired");
            cb.free();
            check(shortWaitEnded(cb)&&!cb.shortReconnectPending,"free() leaked short-wait lock");

            // Long delay replaces short wait and releases short-wait lock.
            cb=fresh();isWearable=wear;cb.close();
            cb.connectDevice(5000);
            cb.connectDevice(300000);
            check(shortWaitEnded(cb)&&Applic.alarms.scheduled==1&&Applic.alarms.at==System.now+300000,"long delay did not replace short wait");
        }
    }
    static void idleAlarmShortReconnects() {
        for(boolean wear:new boolean[]{false,true}) {
            // Exempt post-reading quiet wait sleeps on setExactAndAllowWhileIdle without holding a wake lock.
            DexGattCallback cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;
            BluetoothGatt gatt=cb.mBluetoothGatt;
            cb.onConnectionStateChange(gatt,0,2);
            cb.onCharacteristicChanged(gatt,cb.charact[0],new byte[]{0x4e});
            cb.onConnectionStateChange(gatt,19,0);
            check(waitsOnIdleAlarm(cb,7000)&&Applic.power.created.size()==1,"exempt post-reading quiet wait held a wake lock or used an alarm clock");

            // Alarm fires with an async scheduled connect: acquires short handoff lock, releases in pendingConnectEnded().
            int calls=cb.directCalls;cb.scheduledConnect=true;
            check(cb.connectDevice(0)&&cb.directCalls==calls+1&&Applic.alarms.pending==null,"idle alarm connect did not dial");
            check(cb.reconnectlock!=null&&cb.reconnectlock.held&&cb.reconnectlock.timeout==2000,"alarm handoff did not protect async connect");
            cb.scheduledConnect=false;cb.pendingConnectEnded();
            check(shortWaitEnded(cb),"pendingConnectEnded did not release alarm handoff lock");

            // Alarm fires and completes synchronously (not scheduled): releases handoff lock immediately.
            cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;cb.close();
            cb.connectDevice(5000);check(waitsOnIdleAlarm(cb,5000),"5s exempt wait did not use idle alarm");
            cb.scheduledConnect=false;cb.connectDevice(0);
            check(shortWaitEnded(cb)&&Applic.alarms.pending==null,"synchronous alarm connect kept handoff lock");

            // Exact idle alarm refused: falls back to partial wake lock and cancels any prior alarm.
            cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;cb.close();
            cb.connectDevice(300000);check(Applic.alarms.scheduled==1&&Applic.alarms.pending!=null,"setup long alarm failed");
            Applic.alarms.idleRefused=true;
            cb.connectDevice(5000);
            check(waitsUnderLock(cb,5000)&&Applic.alarms.pending==null,"refused idle alarm did not fall back or left old alarm");

            // API 31+ exact-alarm permission denied: falls back without calling setExactAndAllowWhileIdle.
            cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;cb.close();
            Applic.alarms.canScheduleExact=false;
            cb.connectDevice(5000);
            check(waitsUnderLock(cb,5000)&&Applic.alarms.idleScheduled==0,"denied exact-alarm permission attempted idle alarm");

            // Pause and long alarm cancel the idle alarm and release any handoff lock.
            cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;cb.close();
            cb.connectDevice(5000);cb.setPause(true);
            check(Applic.alarms.pending==null&&shortWaitEnded(cb),"pause kept idle alarm");

            cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;cb.close();
            cb.connectDevice(5000);cb.connectDevice(300000);
            check(Applic.alarms.scheduled==1&&Applic.alarms.at==System.now+300000,"long delay did not replace idle alarm");

            // Pre-M never calls setExactAndAllowWhileIdle.
            int savedSdk=Build.VERSION.SDK_INT;
            try {
                Build.VERSION.SDK_INT=22;
                cb=fresh();isWearable=wear;Applic.power.ignoringBatteryOptimizations=true;cb.close();
                cb.connectDevice(5000);
                check(waitsUnderLock(cb,5000)&&Applic.alarms.idleScheduled==0,"pre-M attempted idle alarm");
            } finally {Build.VERSION.SDK_INT=savedSdk;}
        }
    }
    static byte requestedSlot(DexGattCallback cb){
        cb.lastWrite=null;cb.requestAuth();
        check(cb.lastWrite!=null&&cb.lastWrite.length==10&&cb.lastWrite[0]==0x02,"auth request lost its 0x02 opcode/shape");
        return cb.lastWrite[9];
    }
    static void authSlots() {
        DexGattCallback cb=fresh();
        check(requestedSlot(cb)==0x02&&DexcomBluetoothSlot.forSensor("sensor-A")==2,"default auth request left slot 2");

        // A sensor already paired before slots existed stays on slot 2 whatever new pairings use.
        Applic.prefs=new Prefs();DexcomBluetoothSlot.setForNewPairings(3);
        cb=new DexGattCallback("legacy",5);
        check(requestedSlot(cb)==0x02&&DexcomBluetoothSlot.isPinned("legacy"),"paired sensor moved to the new-pairing slot");

        // A new sensor takes the chosen slot and keeps it once its pairing starts.
        Applic.prefs=new Prefs();Natives.authenticated=false;DexcomBluetoothSlot.setForNewPairings(3);
        cb=new DexGattCallback("new",6);
        check(cb.getAuthSlot()==3&&!DexcomBluetoothSlot.isPinned("new"),"new sensor slot pinned before pairing");
        cb.docmd0(cb.mBluetoothGatt);
        check(DexcomBluetoothSlot.forSensor("new")==3&&requestedSlot(cb)==0x03,"new pairing did not claim slot 3");
        DexcomBluetoothSlot.setForNewPairings(1);
        check(new DexGattCallback("new",6).getAuthSlot()==3,"later new-pairing choice moved a paired sensor");

        // Moving slots drops the old key and bond, once.
        int resets=Natives.resets,unbonds=cb.unbondCalls;
        check(cb.changeAuthSlot(1)&&cb.getAuthSlot()==1&&DexcomBluetoothSlot.forSensor("new")==1,"slot change not applied");
        check(Natives.resets==resets+1&&cb.unbondCalls==unbonds+1,"slot change kept the old slot's key or bond");
        check(requestedSlot(cb)==0x01,"auth request ignored the changed slot");
        check(!cb.changeAuthSlot(1)&&!cb.changeAuthSlot(0)&&!cb.changeAuthSlot(4),"no-op or invalid slot change reset pairing");
        check(Natives.resets==resets+1&&cb.getAuthSlot()==1,"rejected slot change touched state");
        Applic.prefs.ints.put("auth_slot_bad",9);
        check(DexcomBluetoothSlot.forSensor("bad")==2,"corrupt stored slot was sent to the sensor");

        // A watch pairs new sensors on the watch slot; ones it already paired stay put.
        Applic.isWearable=true;
        try {
            Applic.prefs=new Prefs();Natives.authenticated=false;
            check(new DexGattCallback("watch-new",7).getAuthSlot()==3,"watch paired a new sensor off the watch slot");
            Applic.prefs=new Prefs();Natives.authenticated=true;
            check(new DexGattCallback("watch-paired",8).getAuthSlot()==2,"watch moved an already paired sensor");
        } finally {Applic.isWearable=false;Natives.authenticated=true;}

        // A paused disconnect never reaches close(); the slot change must reset the session.
        cb=fresh();cb.phase=GetData;cb.setPause(true);
        check(cb.changeAuthSlot(3)&&cb.phase==-1&&cb.mBluetoothGatt==null,"slot change kept the old session's phase");
    }
    static int[] challengeReply(int slot,int auth,int bond,boolean androidBonded,boolean newPairing){
        DexGattCallback cb=fresh();Applic.prefs=new Prefs();
        DexcomBluetoothSlot.pin("sensor-A",slot);cb=new DexGattCallback("sensor-A",1);
        cb.phase=ChallengeReply;cb.bonded=androidBonded;cb.newcertificates=newPairing;
        int resets=Natives.resets;
        cb.authenticate(new byte[]{0x05,(byte)auth,(byte)bond});
        return new int[]{Natives.resets-resets,cb.certificateRequests,cb.dataCommands};
    }
    static void challengeReplies() {
        // Slot 2 keeps its old rules: a fresh pairing goes on to certificates.
        check(Arrays.equals(challengeReply(2,0,2,false,true),new int[]{0,1,0}),"slot 2 fresh pairing stopped");
        check(Arrays.equals(challengeReply(2,1,2,true,true),new int[]{0,0,1}),"slot 2 bonded shortcut lost");
        check(Arrays.equals(challengeReply(2,0,2,false,false),new int[]{1,0,0}),"slot 2 unauthenticated reconnect continued");
        // Slot 3: without auth==1 stop; a fresh pairing exchanges certificates despite a bond.
        check(Arrays.equals(challengeReply(3,0,2,false,true),new int[]{1,0,0}),"slot 3 sent certificates without auth");
        check(Arrays.equals(challengeReply(3,1,2,true,true),new int[]{0,1,0}),"slot 3 fresh pairing reused another slot's bond");
        check(Arrays.equals(challengeReply(3,1,2,true,false),new int[]{0,0,1}),"slot 3 reconnect lost bonded shortcut");
        check(Arrays.equals(challengeReply(3,1,1,false,true),new int[]{0,0,1}),"slot 3 bonded sensor not read");
    }
    public static void main(String[] args) throws Exception {
        DexGattCallback cb=fresh();BluetoothGatt first=cb.mBluetoothGatt;
        check(cb.mActiveDeviceAddress.equals(Natives.stored),"process startup lost saved address");
        check(!cb.useAutoConnect()&&cb.connectionAttemptTimeoutMillis()==45000,"initial direct attempt policy");
        cb.onConnectionStateChange(first,147,0);
        check(cb.useAutoConnect()&&cb.connectionAttemptTimeoutMillis()==0,"timeout did not switch to background");
        check(cb.rescans==0&&cb.mActiveDeviceAddress.equals(Natives.stored),"timeout discarded identity");
        check(new DexGattCallback("sensor-A",1).useAutoConnect(),"process restart forgot mode");
        check(!new DexGattCallback("sensor-B",2).useAutoConnect(),"mode leaked across sensors");
        BluetoothGatt current=cb.mBluetoothGatt;int calls=cb.directCalls, releases=PowerManager.releases;
        cb.onConnectionStateChange(first,147,0);cb.onConnectionStateChange(first,0,2);
        check(cb.mBluetoothGatt==current&&cb.directCalls==calls&&PowerManager.releases==releases,"retired callback changed live attempt");
        cb.onServicesDiscovered(first,0);cb.onDescriptorWrite(first,new BluetoothGattDescriptor(cb.charact[3]),0);cb.onCharacteristicChanged(first,cb.charact[0],new byte[0]);
        check(cb.payloadCalls==0&&!cb.has_service,"retired payload callback mutated new session");
        cb.onServicesDiscovered(current,0);cb.onCharacteristicChanged(current,cb.charact[0],new byte[]{0x4e});check(cb.payloadCalls==2,"current payload callback rejected");
        cb=fresh();cb.onConnectionAttemptTimeout();check(cb.useAutoConnect(),"silent direct attempt did not fall back");
        cb=fresh();cb.onConnectionStateChange(cb.mBluetoothGatt,133,0);check(cb.useAutoConnect(),"legacy failure did not fall back");
        cb=fresh();first=cb.mBluetoothGatt;cb.onConnectionStateChange(first,0,2);cb.onConnectionStateChange(first,147,0);
        check(!cb.useAutoConnect(),"connected link loss treated as failed direct dial");
        cb=fresh();first=cb.mBluetoothGatt;cb.datatime=System.currentTimeMillis();cb.onConnectionStateChange(first,0,2);cb.onConnectionStateChange(first,147,0);
        check(!cb.useAutoConnect(),"recent-reading early return forgot connected attempt");
        cb=fresh();first=cb.mBluetoothGatt;cb.onConnectionStateChange(first,0,2);cb.close();cb.connectDevice(0);cb.onConnectionStateChange(cb.mBluetoothGatt,147,0);
        check(cb.useAutoConnect(),"missing old disconnect prevented new-attempt fallback");
        cb=fresh();first=cb.mBluetoothGatt;cb.datatime=System.currentTimeMillis();cb.justdata=true;cb.onConnectionStateChange(first,19,0);
        check(cb.useAutoConnect()&&waitsUnderLock(cb,7000)&&cb.directCalls==1,"data reconnect did not use short quiet wait");
        cb=fresh();first=cb.mBluetoothGatt;cb.justdata=true;cb.lastDataInvalidDuringWarmup=true;cb.lastWarmupRetryAt=System.currentTimeMillis()+600000;cb.onConnectionStateChange(first,19,0);
        check(Applic.alarms.scheduled==1&&cb.directCalls==1,"warmup used executor timer");
        cb=fresh();cb.close();calls=cb.directCalls;cb.connectDevice(300000);
        check(Applic.alarms.scheduled==1&&cb.directCalls==calls,"delayed connect set executor latch");
        cb.connectDevice(0);check(cb.directCalls==calls+1&&Applic.alarms.pending==null,"alarm blocked immediate recovery");
        cb=fresh();Applic.alarms.refused=true;cb.connectDevice(300000);check(cb.executorDelay==0&&cb.directCalls==2,"alarm denial left no retry");
        cb=fresh();cb.stop=true;check(!cb.connectDevice(300000)&&Applic.alarms.scheduled==0,"paused sensor scheduled alarm");
        cb=fresh();cb.connectDevice(300000);cb.setPause(true);check(Applic.alarms.pending==null&&!cb.connectDevice(0),"pause retained wakeup alarm");
        cb=fresh();cb.dataptr=0;check(!cb.connectDevice(300000),"removed sensor scheduled alarm");
        cb=fresh();CloneSensorRegistry.clone=true;check(!cb.connectDevice(300000),"clone sensor scheduled alarm");
        cb=fresh();SensorOwnershipRuntime.blocked=true;check(!cb.connectDevice(300000),"released sensor scheduled alarm");
        cb=fresh();defaultAuto=true;check(cb.useAutoConnect()&&cb.connectionAttemptTimeoutMillis()==0,"application background setting ignored");
        cb=fresh();first=cb.mBluetoothGatt;cb.onConnectionStateChange(first,0,2);
        PowerManager.WakeLock firstLock=cb.wakelock;check(firstLock.held,"connection did not acquire wake lock");
        cb.close();check(!firstLock.held&&cb.wakelock==null&&PowerManager.releases==1,"Bluetooth-off close leaked wake lock");
        cb.close();check(PowerManager.releases==1,"repeated close released wake lock twice");
        cb.connectDevice(0);current=cb.mBluetoothGatt;cb.onConnectionStateChange(current,0,2);
        PowerManager.WakeLock nextLock=cb.wakelock;
        cb.onConnectionStateChange(first,0,0);check(nextLock.held&&cb.wakelock==nextLock,"retired disconnect released replacement wake lock");
        cb.onConnectionStateChange(current,19,0);check(!nextLock.held&&PowerManager.releases==2,"normal disconnect leaked/double-released wake lock");
        cb=fresh();cb.onConnectionStateChange(cb.mBluetoothGatt,0,2);firstLock=cb.wakelock;cb.setPause(true);
        check(!firstLock.held&&cb.wakelock==null,"pause leaked wake lock");
        cb.close();check(PowerManager.releases==1,"close after pause released twice");
        cb=fresh();current=cb.mBluetoothGatt;cb.bonded();check(cb.dataCommands==1&&current.discoveries==0,"bonded discovery not queued");
        Applic.runUi();check(current.discoveries==1,"current bonded discovery skipped");
        cb=fresh();first=cb.mBluetoothGatt;cb.bonded();cb.close();Applic.runUi();
        check(first.discoveries==0&&cb.disconnects==0,"queued discovery used closed GATT");
        cb=fresh();first=cb.mBluetoothGatt;cb.bonded();cb.close();cb.connectDevice(0);current=cb.mBluetoothGatt;Applic.runUi();
        check(first.discoveries==0&&current.discoveries==0&&cb.disconnects==0,"queued discovery used replacement GATT");
        cb=fresh();current=cb.mBluetoothGatt;cb.bonded();cb.setPause(true);Applic.runUi();check(current.discoveries==0,"queued discovery ignored pause");
        cb=fresh();cb.close();cb.bonded();Applic.runUi();check(cb.dataCommands==0,"bonded without GATT tried command");
        cb=fresh();cb.mActiveBluetoothDevice=null;cb.bonded();check(Applic.ui.isEmpty(),"bonded without device queued discovery");
        cb=fresh();current=cb.mBluetoothGatt;current.discoveryResult=false;cb.bonded();Applic.runUi();check(cb.disconnects==1,"current discovery failure lost recovery");
        publicationAndTeardownFinish(false);publicationAndTeardownFinish(true);stableRosterSnapshots();
        preservesBondBeforeFirstReading();recognizesVerifiedSensor();quietReconnectsRespectReceptionAndSampleTime();
        shortReconnectWaits();idleAlarmShortReconnects();
        authSlots();
        challengeReplies();
        // mygetDeviceName: persisted name after restart, blank mDeviceName ignored, SecurityException never leaks.
        Natives.savedDeviceName="DXCMAA";
        DexGattCallback named=new DexGattCallback("sensor-N",9);
        named.mActiveBluetoothDevice=null;
        check("DXCMAA".equals(named.mygetDeviceName()),"persisted name not used before first connect");
        named.mDeviceName="   ";
        check("DXCMAA".equals(named.mygetDeviceName()),"blank mDeviceName hid persisted name");
        named.mActiveBluetoothDevice=new BluetoothDevice();named.mActiveBluetoothDevice.denyConnect=true;
        check("DXCMAA".equals(named.mygetDeviceName()),"SecurityException broke persisted name fallback");
        Natives.savedDeviceName=null;
        DexGattCallback unnamed=new DexGattCallback("sensor-U",10);
        unnamed.mActiveBluetoothDevice=new BluetoothDevice();unnamed.mActiveBluetoothDevice.denyConnect=true;
        check(Natives.stored.equals(unnamed.mygetDeviceName()),"SecurityException leaked when persisted name absent");
        unnamed.mActiveDeviceAddress=null;
        check("?".equals(unnamed.mygetDeviceName()),"missing address did not fall back to ?");
        System.out.println("PASS: Dexcom recovery, quiet/slot timing, auth slots, bond/challenge guards, callback lifecycle, concurrent publication/teardown and nonblocking roster snapshots");
    }
}
'''
with tempfile.TemporaryDirectory(prefix='dexcom-connect-') as directory:
    directory = Path(directory)
    java = directory / 'DexGattCallback.java'
    quiescence = base[base.index('private final GattApplicationQuiescence<BluetoothGatt>'):base.index('private volatile boolean connectPending')]
    quiescence += '\n'.join(method(signature, base) for signature in [
        'protected final synchronized void observeApplicationTransportState(', 'private void publishApplicationQuiescence('])
    java.write_text(body.replace('// PRODUCTION_QUIESCENCE', quiescence))
    subprocess.run(['javac', '-d', str(directory), str(java),
                    str(root / 'Common/src/main/java/tk/glucodata/GattApplicationQuiescence.java')], check=True)
    subprocess.run(['java', '-cp', str(directory), 'tk.glucodata.DexGattCallback'], check=True)
