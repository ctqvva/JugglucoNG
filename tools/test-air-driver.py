#!/usr/bin/env python3
"""Run archived CareSens legacy methods and current managed JNI with injected failures.

This verifies retry and transport ownership, not the vendor glucose algorithm
or Android pairing. Requires a host C++ compiler and a JDK.
"""
from pathlib import Path
import os
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
LEGACY = ROOT / 'tools/caresens-oracle/legacy'


def method(source, signature, after=0):
    start = source.index(signature, after)
    brace = source.index('{', start)
    depth, end = 1, brace + 1
    while depth:
        if source[end] == '{':
            depth += 1
        elif source[end] == '}':
            depth -= 1
        end += 1
    return source[start:end]


def run(command):
    subprocess.run(command, check=True, timeout=45)


def library(directory, shared=False):
    source = (ROOT / 'Common/src/main/cpp/air/java.cpp').read_text()
    legacy = (LEGACY / 'air-driver.inc').read_text()
    layout = (LEGACY / 'stream-layout.inc').read_text()
    batch = method(legacy, 'bool airstream::setNumberNew(')
    loader = legacy[legacy.index('typedef unsigned char (*air1_opcal4_algorithm_t)'):
                    legacy.index('bool airstream::setNumberNew(')]
    process = method(legacy, 'static jlong airProcessData(', legacy.index('// Returns 0:'))
    history = method(source, 'static void airsavehistory(')
    checkpoint = method(source, 'static bool validAirCheckpoint(')
    scan = method((ROOT / 'Common/src/main/cpp/SensorGlucoseData.hpp').read_text(), 'struct careSenseAirScan_t {')
    qr_serial = method(source, 'extern "C" JNIEXPORT jbyteArray JNICALL fromjava(airGetQrSerial)(')
    managed_publish = method(source, 'extern "C" JNIEXPORT jlong JNICALL fromjava(airManagedPublish)(')
    factory = (
        source[source.index('static bool applyAirFactoryHeader('):
               source.index('extern "C" JNIEXPORT jbyteArray JNICALL fromjava(airGetPin)(')]
        + legacy[legacy.index('struct SensorInfo {'):]
    )
    managed_history = method(source, 'extern "C" JNIEXPORT void JNICALL fromjava(airManagedSaveHistory)(')
    error_report = method(source, 'extern "C" JNIEXPORT void JNICALL fromjava(airManagedReportError)(')
    fixture = r'''
#include <algorithm>
#include <array>
#include <atomic>
#include <cstring>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <ctime>
#include <memory>
#include <mutex>
#include <string_view>
#include <thread>
#include <vector>
#include "air.hpp"
#define NOLOG
#define LOGGER(...) ((void)0)
#define LOGAR(...) ((void)0)
using jbyte = signed char;
using jlong = int64_t;
using jint = int;
using jfloat = float;
using jboolean = bool;
using jdouble = double;
using jbyteArray = std::vector<jbyte> *;
using jintArray = std::vector<jint> *;
using jdoubleArray = std::vector<jdouble> *;
struct JNIEnv {
  template<class T> int GetArrayLength(std::vector<T> *values) { return values->size(); }
  template<class T> void copy(std::vector<T> *values, int from, int count, T *out) {
    std::copy_n(values->data() + from, count, out);
  }
  void GetIntArrayRegion(jintArray values, int from, int count, jint *out) { copy(values, from, count, out); }
  void GetDoubleArrayRegion(jdoubleArray values, int from, int count, jdouble *out) { copy(values, from, count, out); }
  void GetByteArrayRegion(jbyteArray values, int from, int count, jbyte *out) { copy(values, from, count, out); }
  bool ExceptionCheck() const { return false; }
};
struct CritAr {
  jbyteArray bytes;
  CritAr(JNIEnv *, jbyteArray data) : bytes(data) {}
  const jbyte *data() const { return bytes->data(); }
};
static jbyteArray byteArray(JNIEnv *, const void *data, int size) {
  auto *bytes = static_cast<const jbyte *>(data);
  return new std::vector<jbyte>(bytes, bytes + size);
}
using jclass = void *;
#define JNIEXPORT
#define JNICALL
#define fromjava(name) name
constexpr int maxdaysAir = 16, maxbluetoothage = 330;
struct ScanData {
  int id = 0, glucose = 0;
  uint32_t time = 0;
  float rate = 0;
  int getid() const { return id; }
  uint32_t gettime() const { return time; }
  int getmgdL() const { return glucose; }
  float getchange() const { return rate; }
};
struct Glucose {
  uint32_t time = 0;
  int id = 0;
  int glu[2]{};
};
// PRODUCTION_SCAN
struct SensorGlucoseData {
  struct Info { int askEarlier = 0; uint32_t starttime = 1; careSenseAirScan_t airData{}; } info;
  int cursor = 0, sensorIndex = 0;
  bool sensorerror = false;
  uint32_t sensorErrorTime = 0, receivehistory = 0;
  ScanData last;
  std::array<Glucose, maxdaysAir * 288 + 1> history{};
  int startHistory = 0, endHistory = 0;
  int maxpos() const { return history.size(); }
  Glucose *getglucose(int id) { return &history.at(id); }
  int getstarthistory() const { return startHistory; }
  void setstarthistory(int value) { startHistory = value; }
  int getScanendhistory() const { return endHistory; }
  void setendhistory(int value) { endHistory = value; }
  void backhistory(int) {}
  Info *getinfo() { return &info; }
  const Info *getinfo() const { return &info; }
  int getLastAir() const { return cursor; }
  void setLastAir(int n) { cursor = n; }
  const ScanData *lastpoll() const { return last.id ? &last : nullptr; }
  bool savestreamonly(uint32_t stamp, int id, int glucose, int, float rate) {
    if (last.id >= id)
      return false;
    last = {id, glucose, stamp, rate};
    return true;
  }
  const char *showsensorname() const { return ""; }
  std::string_view getsensordir() const { return ""; }
};
constexpr int careSensAirKind = 0x60;
constexpr char sensorInfoStr[] = "sensorInfo", generatedStr[] = "generated";
static std::atomic<int> mappings{0};
template<class T> struct Mmap {
  T value{};
  Mmap(std::string_view, std::string_view, int) { ++mappings; }
  T *data() { return &value; }
};
template<class T> Mmap<T> mmapWithDefaults(std::string_view dir, std::string_view name) {
  return Mmap<T>(dir,name,1);
}
struct streamdata {
  SensorGlucoseData *hist;
  streamdata(int, int, SensorGlucoseData *s) : hist(s) {}
};
// PRODUCTION_LAYOUT
// PRODUCTION_BATCH
static int opens = 0, closes = 0;
static std::atomic_bool airShadow{false};
// Sequence 20 stands for a clock jump: the vendor library then fills missed
// records and writes up to four outputs and debug records.
unsigned char algorithm(air1_opcal4_device_info_t *, air1_opcal4_cgm_input_t *in,
    air1_opcal4_cal_list_t *, air1_opcal4_arguments_t *, air1_opcal4_output_t *out,
    air1_opcal4_debug_t *debug) {
  const int n = in->seq_number == 20 ? 4 : 1;
  for (int i = 0; i < n; ++i) {
    out[i].result_glucose = n == 1 ? 125 : 100 + 10 * i;
    out[i].seq_number_final = in->seq_number - (n - 1 - i);
    out[i].measurement_time_standard = in->measurement_time_standard;
    debug[i].seq_number_final = out[i].seq_number_final;
  }
  return n;
}
void *openlib(std::string_view name) {
  assert(name == "/libCALCULATION.so");
  return ++opens == 1 ? nullptr : reinterpret_cast<void *>(1);
}
const char *dlerror() { return "injected failure"; }
int dlclose(void *) { ++closes; return 0; }
void *dlsym(void *, const char *) {
  return opens == 2 ? nullptr : reinterpret_cast<void *>(&algorithm);
}
static std::atomic<int> livePublications{0};
jlong publishStoredGlucose(SensorGlucoseData *, uint32_t, int glucose, float) {
  ++livePublications;
  return glucose * 10;
}
jlong mkres(SensorGlucoseData *sensor, uint32_t now, uint32_t stamp, int id, int glucose, int trend, float change) {
  if (!sensor->savestreamonly(stamp, id, glucose, trend, change))
    return 0;
  return now - stamp < maxbluetoothage ? publishStoredGlucose(sensor, stamp, glucose, change) : 1;
}
struct updateone { int sendstream; };
struct Backup { enum { wakestream }; void wakebackup(int) {} void resendResetDevices(int updateone::*) {} };
static Backup backupInstance;
static Backup *backup = &backupInstance;
static SensorGlucoseData *managedAirSensor(jlong ptr) { return reinterpret_cast<SensorGlucoseData *>(ptr); }
int rate2changeindex(float) { return 3; }
// PRODUCTION_HISTORY
// PRODUCTION_CHECKPOINT
void showm(const m *) {}
// PRODUCTION_LOADER
// PRODUCTION_PROCESS
// PRODUCTION_QR_SERIAL
// PRODUCTION_MANAGED_PUBLICATION
// PRODUCTION_MANAGED_HISTORY
// PRODUCTION_ERROR_REPORT
struct SensorDirectory {
  SensorGlucoseData::Info info;
  SensorGlucoseData::Info *getsensor(int) { return &info; }
  void setindices() {}
};
static SensorDirectory directoryInstance;
static SensorDirectory *sensors = &directoryInstance;
// PRODUCTION_FACTORY
jlong sample(airstream &stream, int sequence) {
  AirData data{};
  data.reg0 = 0xC5; data.reg1 = 1; data.sequenceNumber = sequence;
  data.time = 1800000000; data.temperature = 3300;
  jlong time = 1800000000000LL;
  return airProcessData(&stream, reinterpret_cast<const jbyte *>(&data), sizeof(data), &time);
}
static DeviceInfo3Obj factoryParity(const std::vector<jbyte> &wire, std::vector<int> sizes) {
  JNIEnv env;
  SensorGlucoseData sensor;
  airstream stream(0, &sensor);
  const auto pointer = reinterpret_cast<jlong>(&stream);
  airSaveStartSensor(&env, nullptr, pointer, .10067f, 1.49594f, 1'800);
  int position = 0;
  for (size_t i = 0; i < sizes.size(); ++i) {
    std::vector<jbyte> frame{static_cast<jbyte>(0xc2), static_cast<jbyte>(i == 0 ? 1 : 2)};
    frame.insert(frame.end(), wire.begin() + position, wire.begin() + position + sizes[i]);
    if (i == 0) assert(airSaveSensorInfo(&env, nullptr, pointer, &frame));
    else airSaveSensorInfo2(&env, nullptr, pointer, &frame);
    position += sizes[i];
  }
  auto payload = wire;
  std::unique_ptr<std::vector<jbyte>> managed(
      airBuildManagedFactory(&env, nullptr, sensor.info.starttime, .10067f, 1.49594f, &payload, &sizes));
  assert(managed && managed->size() == 446);
  const auto &legacy = *stream.legacy().sensorInfo.data();
  assert(std::memcmp(&legacy, managed->data(), 446) == 0);
  return legacy;
}

int main() {
  SensorGlucoseData sensor;
  airstream stream(0, &sensor);
  assert(mappings == 0);
  assert(stream.setNumberNew(1) && mappings == 0);
  assert(sample(stream, 7) == 0 && sensor.cursor == 0 && sensor.sensorerror);
  assert(sample(stream, 7) == 0 && sensor.cursor == 0 && closes == 1);
  assert(mappings == 0);
  assert(sample(stream, 7) == 1250 && sensor.cursor == 7 && opens == 3);
  assert(sample(stream, 8) == 1250 && sensor.cursor == 8 && opens == 3);
  // Filled records: all four fit, and the newest is the one reported.
  assert(sample(stream, 20) == 1300 && sensor.cursor == 20);
  airShadow = true;
  assert(sample(stream, 21) == 1250 && stream.shadowCount == 1);
  assert(stream.shadowState.size() == sizeof(air1_opcal4_arguments_t));
  airShadow = false;
  assert(mappings == 2);
  std::vector<std::thread> workers;
  for (int i = 0; i < 8; ++i) workers.emplace_back([] {
    SensorGlucoseData other;
    airstream otherStream(0, &other);
    assert(sample(otherStream, 9) == 1250 && other.cursor == 9);
  });
  for (auto &worker : workers) worker.join();
  assert(opens == 3 && closes == 1);

  SensorGlucoseData recovering;
  const auto ptr = reinterpret_cast<jlong>(&recovering);
  std::memcpy(recovering.info.airData.serial, "SYNTHETIC123", 12);
  std::memcpy(recovering.info.airData.start2, "X240", 4);
  std::unique_ptr<std::vector<jbyte>> serial(airGetQrSerial(nullptr, nullptr, ptr));
  assert(serial && serial->size() == 12 && std::memcmp(serial->data(), "SYNTHETIC123", 12) == 0);
  assert(!airGetQrSerial(nullptr, nullptr, 0));
  const auto now = time(nullptr) - 10;
  const auto previouslyPublished = livePublications.load();
  assert(airManagedPublish(nullptr, nullptr, ptr, 1, now, 125, 0, false) == 1);
  assert(airManagedPublish(nullptr, nullptr, ptr, 1, now + 1, 125, 0, true) == 1);
  assert(airManagedPublish(nullptr, nullptr, ptr, 1, now, 126, 0, true) == 1);
  assert(livePublications == previouslyPublished);
  assert(airManagedPublish(nullptr, nullptr, ptr, 1, now, 125, 0, true) == 1250);
  assert(livePublications == previouslyPublished + 1 && recovering.last.getid() == 5);
  assert(airManagedPublish(nullptr, nullptr, ptr, 2, now - 700, 122, 0, true) == 1);
  assert(airManagedPublish(nullptr, nullptr, ptr, 2, now - 700, 122, 0, true) == 1);
  assert(livePublications == previouslyPublished + 1);

  JNIEnv env;
  airManagedReportError(&env, nullptr, ptr, now);
  assert(recovering.sensorerror && recovering.sensorErrorTime == now);
  std::vector<jint> ids{1, 2, 4, 0, 0, 0};
  std::vector<jdouble> values{108.25, 109.45, 200., 0., 0., 0.};
  airManagedSaveHistory(&env, nullptr, ptr, 3, now, 110.44, &ids, &values);
  assert(recovering.history[1].glu[1] == 1083 && recovering.history[1].time == now - 600);
  assert(recovering.history[2].glu[1] == 1095 && recovering.history[2].id == 10);
  assert(recovering.history[3].glu[1] == 1104 && recovering.history[4].id == 0);

  std::vector<jbyte> wire(726);
  for (int i = 0; i < 726; ++i) wire[i] = i % 127;
  wire[71] = 3;
  const float transferredVref = 1.52f, transferredEapp = 0.09f;
  const uint32_t transferredStart = 1700000123;
  std::memcpy(wire.data() + 434, &transferredVref, 4);
  std::memcpy(wire.data() + 438, &transferredEapp, 4);
  std::memcpy(wire.data() + 442, &transferredStart, 4);
  const auto full = factoryParity(wire, {72, 157, 205, 292});
  assert(full.vref == transferredVref && full.eapp == transferredEapp && full.sensor_start_time == transferredStart);
  const auto shortBlock = factoryParity(wire, {72, 112, 91, 78});
  assert(shortBlock.vref == 1.49594f && shortBlock.eapp == .10067f && shortBlock.stabilizationInterval == 1800);
  factoryParity(wire, {74, 100, 105, 205, 242});
  wire[71] = 1;
  factoryParity(wire, {72, 202, 125, 327});
}
'''
    if shared:
        fixture += r"""
struct LegacyDriver {
  SensorGlucoseData sensor;
  std::unique_ptr<airstream> stream = std::make_unique<airstream>(0, &sensor);
};
extern "C" LegacyDriver *air_test_open(const void *factory, air1_opcal4_algorithm_t reference) {
  auto *driver = new LegacyDriver;
  air1_opcal4_algorithm = reference;
  std::memcpy(driver->stream->legacy().sensorInfo.data(), factory, sizeof(DeviceInfo3Obj));
  driver->sensor.info.starttime = driver->stream->legacy().sensorInfo.data()->sensor_start_time;
  airShadow = true;
  return driver;
}
extern "C" void air_test_restart(LegacyDriver *driver) {
  auto next = std::make_unique<airstream>(0, &driver->sensor);
  *next->legacy().sensorInfo.data() = *driver->stream->legacy().sensorInfo.data();
  *next->legacy().generated.data() = *driver->stream->legacy().generated.data();
  driver->stream = std::move(next);
}
extern "C" bool air_test_state(LegacyDriver *driver, void *destination) {
  auto &store = driver->sensor;
  auto &factory = *driver->stream->legacy().sensorInfo.data();
  auto &state = *driver->stream->legacy().generated.data();
  if (!validAirCheckpoint(factory, state, store.info.starttime, store.getLastAir(), store.lastpoll()))
    return false;
  assert(!validAirCheckpoint(factory, state, 0, store.getLastAir(), store.lastpoll()));
  assert(!validAirCheckpoint(factory, state, store.info.starttime, 0, store.lastpoll()));
  std::memcpy(destination, &state, sizeof(state));
  return true;
}
extern "C" jlong air_test_frame(LegacyDriver *driver, const jbyte *data, int size,
                               jlong received, air1_opcal4_output_t *output, int *count) {
  auto *stream = driver->stream.get();
  stream->shadowCount = 0;
  jlong time = received * 1000;
  const auto result = airProcessData(stream, data, size, &time);
  *count = stream->shadowCount;
  if (*count > 0) *output = stream->output[*count - 1];
  return result;
}
extern "C" int air_test_history(LegacyDriver *driver, int sequence) {
  return driver->sensor.getglucose(sequence)->glu[1];
}
extern "C" void air_test_managed_history(LegacyDriver *driver, int sequence, jlong stamp, double glucose,
                                         const int *ids, const double *values) {
  JNIEnv env;
  std::vector<jint> sequenceIds(ids, ids + 6);
  std::vector<jdouble> history(values, values + 6);
  airManagedSaveHistory(&env, nullptr, reinterpret_cast<jlong>(&driver->sensor), sequence, stamp, glucose,
                        &sequenceIds, &history);
}
extern "C" uint32_t air_test_history_time(LegacyDriver *driver, int sequence) {
  return driver->sensor.getglucose(sequence)->time;
}
extern "C" void air_test_close(LegacyDriver *driver) { delete driver; }
"""
    cpp = directory / 'library.cpp'
    cpp.write_text(fixture.replace('// PRODUCTION_LAYOUT', layout).replace('// PRODUCTION_BATCH', batch)
                   .replace('// PRODUCTION_LOADER', loader).replace('// PRODUCTION_PROCESS', process)
                   .replace('// PRODUCTION_SCAN', scan + ';').replace('// PRODUCTION_QR_SERIAL', qr_serial)
                   .replace('// PRODUCTION_MANAGED_PUBLICATION', managed_publish)
                   .replace('// PRODUCTION_CHECKPOINT', checkpoint)
                   .replace('// PRODUCTION_HISTORY', history).replace('// PRODUCTION_FACTORY', factory)
                   .replace('// PRODUCTION_MANAGED_HISTORY', managed_history)
                   .replace('// PRODUCTION_ERROR_REPORT', error_report))
    binary = directory / ('library.so' if shared else 'library')
    flags = ['-shared', '-fPIC'] if shared else []
    run([os.environ.get('CXX', 'c++'), '-std=c++17', '-pthread', *flags,
         '-I', str(ROOT / 'Common/src/main/cpp/air'), str(cpp), '-o', str(binary)])
    if shared:
        return binary
    run([str(binary)])
    print('Air library: legacy loader, cursor preservation, concurrent sensors, live recovery, factory bytes and managed history passed')


def gatt(directory):
    air = (LEGACY / 'AirGattCallback.java').read_text()
    base = (ROOT / 'Common/src/main/java/tk/glucodata/SuperGattCallback.java').read_text()
    base_methods = '\n'.join(method(base, signature) for signature in [
        'protected final synchronized boolean acceptConnectionAttemptCallback(',
        'public void onConnectionStateChange(', 'public final boolean hasLocallyConnectedGatt(',
        'protected final synchronized void observeApplicationTransportState(', 'private void publishApplicationQuiescence('])
    quiescence_fields = base[base.index('private final GattApplicationQuiescence<BluetoothGatt>'):base.index('private volatile boolean connectPending')]
    air_methods = '\n'.join(method(air, signature) for signature in [
        'private boolean isCurrentGatt(', 'private synchronized void enableNotificationIfCurrent(',
        'public void onConnectionStateChange(',
        'public void onServicesDiscovered(',
        'public void onCharacteristicWrite(',
        'public void onCharacteristicChanged(',
        'public void onMtuChanged(',
        'private void afterReads(', 'private void enableDataOrBond(',
        'public void onDescriptorWrite(', 'private synchronized void writeAppIdIfCurrent('])
    fixture = r'''
package tk.glucodata;
import java.util.*;
import java.util.concurrent.TimeUnit;
@interface NonNull {}
class BluetoothProfile { static final int STATE_CONNECTED = 2, STATE_CONNECTING = 1, STATE_DISCONNECTED = 0; }
class BluetoothDevice {
  int bonds, bondState;
  int getBondState() { return bondState; }
  boolean createBond() { ++bonds; return true; }
  String getAddress() { return "synthetic"; }
}
class BluetoothGatt {
  static final int GATT_SUCCESS = 0;
  int closes, reconnects, mtus, discovers, notifications, writes;
  final BluetoothDevice device = new BluetoothDevice();
  void writeCharacteristic(BluetoothGattCharacteristic c) { ++writes; }
  BluetoothDevice getDevice() { return device; }
  void close() { ++closes; }
  void connect() { ++reconnects; }
  void requestMtu(int size) { ++mtus; }
  void discoverServices() { ++discovers; }
}
class BluetoothGattCharacteristic {
  final String uuid;
  BluetoothGattCharacteristic(String uuid) { this.uuid = uuid; }
  UUID getUuid() { return UUID.fromString(uuid); }
  void setWriteType(int type) {}
  void setValue(byte[] value) {}
}
class BluetoothGattDescriptor {
  final BluetoothGattCharacteristic characteristic;
  BluetoothGattDescriptor(BluetoothGattCharacteristic c) { characteristic = c; }
  BluetoothGattCharacteristic getCharacteristic() { return characteristic; }
  UUID getUuid() { return characteristic.getUuid(); }
  byte[] getValue() { return new byte[0]; }
}
class PendingIntent {}
class Log {
  static void i(String tag, String text) {} static void e(String tag, String text) {}
  static void showbytes(String tag, byte[] bytes) {}
}
class WearSensorClaim { static int disconnects; static void onLocalGattDisconnected(String s) { ++disconnects; } }
class SensorOwnershipRuntime { static void onSourceTransportQuiescenceChanged(String serial) {} }
class Applic {
  static final Scheduler scheduler = new Scheduler();
  static void postDelayed(Runnable r, long delay) { scheduler.jobs.add(r); }
  static class Scheduler {
    final List<Runnable> jobs = new ArrayList<>();
    void schedule(Runnable r, long delay, TimeUnit unit) { jobs.add(r); }
    void drain() { var pending = new ArrayList<>(jobs); jobs.clear(); pending.forEach(Runnable::run); }
  }
}
class SensorBluetooth {
  static final SensorBluetooth blueone = new SensorBluetooth();
  int connects;
  void connectToActiveDevice(Object cb, int delay) { ++connects; }
}
class PlatformCallback { public void onConnectionStateChange(BluetoothGatt g, int status, int state) {} }
class SuperGattCallback extends PlatformCallback {
  static final String LOG_ID = "test";
  boolean stop, autoconnect;
  long dataptr = 1;
  String SerialNumber = "synthetic";
  BluetoothGatt mBluetoothGatt, locallyConnectedGatt;
  BluetoothDevice mActiveBluetoothDevice;
  long[] constatchange = new long[2], wrotepass = new long[2];
  int stateChanges;
  static class Deadline { void completed(BluetoothGatt g) {} }
  final Deadline connectDeadline = new Deadline();
  void noteFirstGattCallback(String name, BluetoothGatt g) {}
  void setConStatus(int status) { ++stateChanges; }
  void disconnect() {}
  void enableNotification(BluetoothGatt g, BluetoothGattCharacteristic c) { ++g.notifications; }
  boolean connectPending;
  // PRODUCTION_QUIESCENCE_FIELDS
  // PRODUCTION_BASE
}
class AirGattCallback extends SuperGattCallback {
  static final boolean doLog = false;
  static final int GATT_SUCCESS = 0, BOND_BONDED = 12, GATT_INSUFFICIENT_AUTHENTICATION = 5, WRITE_TYPE_NO_RESPONSE = 1;
  boolean unusedSensor;
  volatile int connectionEpoch;
  static final String LOG_ID = "test", UUIDchar11 = "00000000-0000-0000-0000-000000000001",
      UUIDchar21 = "00000000-0000-0000-0000-000000000002", UUIDchar22 = "00000000-0000-0000-0000-000000000003";
  long datatime;
  PendingIntent onalarm;
  boolean receiveNotes = true;
  String swRevision = "1.5";
  final BluetoothGattCharacteristic charact11 = new BluetoothGattCharacteristic(UUIDchar11),
      charact21 = new BluetoothGattCharacteristic(UUIDchar21), charact22 = new BluetoothGattCharacteristic(UUIDchar22);
  int resets, frames, discoveries;
  void resetValues() { ++resets; }
  boolean discover(BluetoothGatt g) { ++discoveries; return true; }
  void writeAuthIfCurrent(BluetoothGatt g, int epoch) {}
  void onChar11Changed(BluetoothGatt g, byte[] bytes) { ++frames; }
  void onChar21Changed(BluetoothGattCharacteristic c, BluetoothGatt g, byte[] bytes) { ++frames; }
  void onChar22Changed(BluetoothGatt g, byte[] bytes) { ++frames; }
  void showCharacter(String tag, BluetoothGattCharacteristic c) {}
  static boolean getalarmclock() { return false; }
  static PendingIntent setalarm(long t, PendingIntent p, String s) { return p; }
  // PRODUCTION_AIR
  static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
  public static void main(String[] args) {
    AirGattCallback cb = new AirGattCallback();
    BluetoothGatt old = new BluetoothGatt(), current = new BluetoothGatt();
    cb.mBluetoothGatt = current;
    cb.mActiveBluetoothDevice = current.device;
    cb.onConnectionStateChange(current, 0, BluetoothProfile.STATE_CONNECTED);
    check(cb.hasLocallyConnectedGatt() && current.mtus == 1, "current connection records local ownership");
    cb.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED);
    check(cb.mBluetoothGatt == current && cb.resets == 0 && SensorBluetooth.blueone.connects == 0,
          "retired disconnect must preserve replacement and avoid reconnect");
    cb.onMtuChanged(old, 512, 0);
    cb.onServicesDiscovered(old, 0);
    cb.onCharacteristicWrite(old, cb.charact11, 1);
    cb.onCharacteristicChanged(old, cb.charact11, new byte[]{1});
    check(old.discovers == 0 && cb.discoveries == 0 && cb.receiveNotes && cb.frames == 0,
          "retired callbacks cannot progress protocol or process glucose");
    cb.onCharacteristicChanged(current, cb.charact11, new byte[]{1});
    check(cb.frames == 1, "current notification still reaches record processing");
    cb.afterReads(current);
    cb.mBluetoothGatt = old;
    Applic.scheduler.drain();
    check(current.notifications == 0, "retired delayed CCCD write must be ignored");
    cb.mBluetoothGatt = current;
    cb.enableDataOrBond(current);
    cb.stop = true;
    Applic.scheduler.drain();
    check(current.device.bonds == 0, "stop cancels delayed bond");
    cb.stop = false;
    cb.enableDataOrBond(current);
    Applic.scheduler.drain();
    check(current.device.bonds == 1, "current delayed bond still runs");
    cb.afterReads(current);
    Applic.scheduler.drain();
    check(current.notifications == 1, "current delayed CCCD write still runs");
    cb.dataptr = 0;
    cb.onCharacteristicChanged(current, cb.charact11, new byte[]{1});
    check(cb.frames == 1, "freed native pointer must not receive notifications");
    cb.dataptr = 1;
    cb.onConnectionStateChange(current, 0, BluetoothProfile.STATE_DISCONNECTED);
    check(current.closes == 1 && cb.mBluetoothGatt == null && !cb.hasLocallyConnectedGatt()
          && WearSensorClaim.disconnects == 1 && SensorBluetooth.blueone.connects == 1,
          "current disconnect clears local ownership and retains normal reconnect");
    BluetoothGatt next = new BluetoothGatt();
    cb.mBluetoothGatt = next;
    cb.onDescriptorWrite(next, new BluetoothGattDescriptor(cb.charact22), 0);
    check(next.writes == 0 && !cb.receiveNotes, "app-ID write waits off the callback thread");
    cb.mBluetoothGatt = old;
    Applic.scheduler.drain();
    check(next.writes == 0, "retired delayed app-ID write must be ignored");
    cb.mBluetoothGatt = next;
    cb.onDescriptorWrite(next, new BluetoothGattDescriptor(cb.charact22), 0);
    Applic.scheduler.drain();
    check(next.writes == 1, "current delayed app-ID write still runs");
    cb.onDescriptorWrite(next, new BluetoothGattDescriptor(cb.charact22), 0);
    cb.autoconnect = true;
    cb.onConnectionStateChange(next, 0, BluetoothProfile.STATE_DISCONNECTED);
    cb.onConnectionStateChange(next, 0, BluetoothProfile.STATE_CONNECTED);
    Applic.scheduler.drain();
    check(next.reconnects == 1 && next.writes == 1,
          "a write scheduled before an auto-connect reconnect on the same GATT is dropped");
    System.out.println("Air GATT: retired callbacks, local ownership, delayed work and freed pointer passed");
  }
}
'''
    # The base helper spells the framework constants with their qualified name.
    base_methods = base_methods.replace('android.bluetooth.BluetoothProfile.', 'BluetoothProfile.')
    java = directory / 'AirGattCallback.java'
    java.write_text(fixture.replace('// PRODUCTION_BASE', base_methods).replace('// PRODUCTION_QUIESCENCE_FIELDS', quiescence_fields).replace('// PRODUCTION_AIR', air_methods))
    run(['javac', '-d', str(directory), str(java),
         str(ROOT / 'Common/src/main/java/tk/glucodata/GattApplicationQuiescence.java')])
    run(['java', '-cp', str(directory), 'tk.glucodata.AirGattCallback'])


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='air-regression-') as temporary:
        directory = Path(temporary)
        {'library': library, 'gatt': gatt}[sys.argv[1]](directory)
