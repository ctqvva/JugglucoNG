#!/usr/bin/env python3
"""Exercise production native mirror classification, calibration and export bodies.

Uses the production on-disk ScanData layout, writer and reader bodies. JNI and
calibration arithmetic are stand-ins. Includes a legacy file reopened after a
partial page rewrite and a byte-for-byte Clone-style copy.
Owner backfill executes the production JNI batch body, preserves local samples
and races with live writes using the production poll-write lock.
"""
import argparse
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / "Common/src/main/cpp"


def extract(path, signature, ref=None):
    if ref:
        source = subprocess.check_output(
            ["git", "show", f"{ref}:Common/src/main/cpp/{path}"], cwd=ROOT, text=True,
        )
    else:
        source = (CPP / path).read_text()
    # Upload functions contain braces in JSON/raw strings and comments.
    masked = re.sub(
        r'R"([^ ()\\\t\r\n]{0,16})\(.*?\)\1"|"(?:\\.|[^"\\])*"|'
        r"'(?:\\.|[^'\\])*'|//[^\n]*|/\*.*?\*/",
        lambda match: " " * len(match.group()), source, flags=re.DOTALL,
    )
    start = source.index(signature)
    end = masked.index("{", start) + 1
    depth = 1
    while depth:
        depth += (masked[end] == "{") - (masked[end] == "}")
        end += 1
    return source[start:end]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--consumer-ref")
    parser.add_argument("--trend-ref", help="Negative control for native rate derivation")
    parser.add_argument("--smoothing-ref", help="Negative control for resolved upload smoothing")
    args = parser.parse_args()
    code = r'''
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <climits>
#include <charconv>
#include <span>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <fstream>
#include <filesystem>
#include <mutex>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <thread>
#include <vector>
using namespace std;
/* WEAR_HISTORY_ORIGIN */
/* NIGHTSCOUT_HISTORY */
#define LOGGER(...) ((void)0)
#define LOGAR(...) ((void)0)
#define LOGSTRING(...) ((void)0)
#define JNIEXPORT
#define JNICALL
#define JNI_TRUE true
#define JNI_FALSE false
#define fromjava(name) name
using jboolean = bool;
using jclass = void*;
using jmethodID = void*;
using jlong = int64_t;
using jstring = const char*;
using jint = int;
using jsize = int;
using jlongArray = vector<jlong>*;
using jfloatArray = vector<float>*;
using jintArray = vector<int>*;
#define JNI_ABORT 2
using sensorname_t = array<char, 11>;
struct CaliPara { uint32_t time = 1; };
constexpr float convfactordL = 180.182f;
constexpr int maxminutes = 100000;
float gconvert(int value) { return value; }
/* SCANDATA */;
struct Info {
    unsigned family = 0;
    unsigned managedFamilyCode() const { return family; }
    uint32_t caliNr = 1, viewMode = 0, starttime = 1760000000, pollcount = 0, pollstart = 0;
    uint32_t lastscantime = 0, scancount = 0, endStreamhistory = 0;
    uint32_t aidexSessionStart = 0;
    uint32_t libreCurrentIter = 0;
    int32_t endhistory = 0;
    uint16_t startedwithStreamhistory = 0, interval = 0, warmup = 0, wearduration = 0, wearduration2 = 0;
    uint16_t healthconnectiter = 0, nightiter = 0, lastLifeCountReceived = 0, lastHistoricLifeCountReceivedPos = 0;
    uint16_t broadcastfrom = 0;
    struct {
        uint32_t streamstart = 0, rawstreamstart = 0;
        bool changedstreamstart = false, sendstreaming = false;
    } update[2];
    uint8_t days = 0, dupl = 0;
    double pollinterval = 0;
    struct { int len; } ident{}, info{};
    bool temporaryStreamStart = false, aidex = false, aidexMirrorGrid = false, aidexSlotPolicyKnown = false;
    CaliPara caliPara[1];
    /* SET STREAM START */
};
template<class T> struct Readall : vector<T> {
    explicit Readall(const char *filename) {
        ifstream input(filename, ios::binary);
        this->assign(istreambuf_iterator<char>(input), istreambuf_iterator<char>());
    }
};
void writeall(const char *filename, const void *data, size_t size) {
    ofstream output(filename, ios::binary);
    output.write(static_cast<const char *>(data), size);
}
constexpr int maxdays = 30;
struct SensorGlucoseData {
    static constexpr uint16_t defaultinterval = 900;
    /* INIT INFO FILE */
    /* TEMPORARY STREAM ORIGIN */
    /* SESSION START */
    /* AIDEX POLL SLOT */
    /* NEWEST POLL TIME */
    /* REBASE DIRECT STREAM WINDOW */
    static recursive_mutex &pollWriteMutex() { static recursive_mutex lock; return lock; }
    // Whether the calling thread holds the poll write lock: it is a recursive mutex,
    // so only another thread's failed try_lock can tell.
    static bool lockHeld() {
        bool taken = false;
        thread([&] { taken = pollWriteMutex().try_lock(); if (taken) pollWriteMutex().unlock(); }).join();
        return !taken;
    }
    string id;
    WearHistoryOrigin wearHistoryOrigin;
    NightscoutHistoryProgress nightscoutHistoryProgress;
    string_view getsensordir() const { return id; }
    Info info;
    // While watching, every read of the poll state counts as made with or without the lock.
    mutable bool watching = false;
    mutable int readsHeld = 0, readsUnheld = 0;
    void noteRead() const {
        if (watching) ++(lockHeld() ? readsHeld : readsUnheld);
    }
    string_view sensid() const { return id; }
    const Info *getinfo() const { return &info; }
    bool error() const { return false; }
    uint32_t getstarttime() const { return info.starttime; }
    sensorname_t alias{};
    const sensorname_t *shortsensorname() const { return &alias; }
    size_t capacity = 12;
    ScanData polls[128]{};
    const ScanData *beginpolls() const { return polls; }
    ScanData *getPollsData() { noteRead(); return polls; }
    const ScanData *getPollsData() const { noteRead(); return polls; }
    struct RawData { uint16_t raw; } rawpolls[128]{};
    uint16_t temppolls[128]{};
    const RawData *getRawPollsData() const { noteRead(); return rawpolls; }
    int getTempForPoll(int) const { noteRead(); return 0; }
    bool validPollIndex(int i) const { return i >= 0 && i < capacity; }
    bool dex = false;
    bool libre2Patch = false;
    int dexSlot = -1;
    int sensorIndex = 0;
    bool isDexcom() const { return dex; }
    bool isAiDex() const { return info.aidex; }
    bool isSibionics() const { return false; }
    bool isAccuChek() const { return false; }
    bool isAir() const { return false; }
    bool isLibre3() const { return false; }
    bool isMirrorShell() const { return !dex && !libre2Patch && !isAiDex(); }
    bool isLibre2() const { return libre2Patch; }
    bool hasLibrePatchInfo() const { return libre2Patch; }
    void clearSensorError() {}
    int maxstreampos() const { return capacity; }
    int dexSlotFor(uint32_t) const { noteRead(); return dexSlot; }
    bool hasStreamID(int i) const { noteRead(); return polls[i].getmgdL() > 0; }
    int getRawForPoll(const ScanData *poll) const {
        const auto index = poll - polls;
        return index >= 0 && index < (ptrdiff_t)size(polls) ? rawpolls[index].raw : 0;
    }
    size_t pollStorageCapacity() const { return capacity; }
    int pollcount() const { noteRead(); return info.pollcount; }
    void backstream(int) {}
    void backhistory(int) {}
    Info *getinfo() { return &info; }
    /* CLASSIFICATION */
    /* WRITERS */
};
struct Settings {
    bool DoCalibrate = false;
    bool CalibratePast = false;
    Settings *data() { return this; }
} storage;
Settings *settings = &storage;
int nativeCalls = 0;
double calibrateValue(const CaliPara &, uint32_t, double value) {
    ++nativeCalls;
    return value + 15;
}
struct JNIEnv {
    int javaCalls = 0;
    int javaOffset = 15;
    float javaScale = 1;
    bool ExceptionCheck() { return false; }
    void ExceptionClear() {}
    jmethodID GetStaticMethodID(jclass, const char *, const char *) { return (void*)1; }
    jstring NewStringUTF(const char *id) { return id; }
    void DeleteLocalRef(jstring) {}
    const char *GetStringUTFChars(jstring id, void *) { return id; }
    void ReleaseStringUTFChars(jstring, const char *) {}
    template<class T> int GetArrayLength(vector<T> *array) { return array->size(); }
    jlong *GetLongArrayElements(jlongArray array, void *) { return array->data(); }
    float *GetFloatArrayElements(jfloatArray array, void *) { return array->data(); }
    void GetIntArrayRegion(jintArray array, int first, int n, int *out) { copy_n(array->begin() + first, n, out); }
    void ReleaseLongArrayElements(jlongArray, jlong *, int) {}
    void ReleaseFloatArrayElements(jfloatArray, float *, int) {}
    // NightscoutCalibration: raw-primary view modes export the raw lane (mmol/L x10), then the
    // lane's calibration applies.
    int CallStaticIntMethod(jclass, jmethodID, jstring, int viewMode, int value, int raw, jlong) {
        ++javaCalls;
        const int selected = (viewMode == 1 || viewMode == 3) && raw > 0 ? (int)lround(raw * 1.80182) : value;
        return (int)lround(selected * javaScale) + javaOffset;
    }
} env;
JNIEnv *getenv() { return &env; }
jclass exportvalueclass = (void*)1;
bool ensureexportvalueclass(JNIEnv *) { return true; }
void copyfixedsensorname(char *out, size_t size, const sensorname_t *name) {
    snprintf(out, size, "%.*s", 11, name->data());
}
'''
    code = code.replace("/* SCANDATA */", extract("SensorGlucoseData.hpp", "struct ScanData"))
    for token, signature in (
            ("SET STREAM START", "void setStreamStart("),
            ("INIT INFO FILE", "static void initInfoFile("),
            ("TEMPORARY STREAM ORIGIN", "bool hasTemporaryStreamOrigin() const"),
            ("SESSION START", "uint32_t getSessionStarttime() const"),
            ("AIDEX POLL SLOT", "int aidexPollSlot("),
            ("NEWEST POLL TIME", "uint32_t newestPollTime() const"),
            ("REBASE DIRECT STREAM WINDOW", "void rebaseDirectStreamWindow(")):
        code = code.replace(f"/* {token} */", extract("SensorGlucoseData.hpp", signature))
    code = code.replace("/* NIGHTSCOUT_HISTORY */", "\n".join(
        (CPP / name).read_text().replace("#pragma once", "")
        for name in ("nightscouthistoryprogress.hpp", "net/watchserver/nightscoutbacklog.hpp")
    ))
    code = code.replace("/* WRITERS */", "\n".join(
        "template <int secs>\n" + extract("SensorGlucoseData.hpp", signature)
        for signature in ["int savepollallIDsonlyQuiet(", "bool savepollallIDsQuiet("]
    ) + r"""
    template<int secs, class... Args> bool savepollallIDs(Args... args) {
        return savepollallIDsQuiet<secs>(args...);
    }
    """)
    code += r"""
using jfloat = float;
using RawData = SensorGlucoseData::RawData;
bool backup = false;
void syncListStarttime(SensorGlucoseData *, uint32_t) {}
SensorGlucoseData *batchSensor = nullptr;
SensorGlucoseData *unregisteredSensor = nullptr;
struct Sensors {
    struct Sensor {
        uint32_t starttime = 0;
        void reactivateFromData() {}
    } sensor;
    Sensor *getsensor(int) { return &sensor; }
    void setSensorStarttime(int, uint32_t starttime) { sensor.starttime = starttime; }
    int sensorindexshort(const char *id) { return getSensorData(id) ? 0 : -1; }
    SensorGlucoseData *getSensorData(int index) { return index == 0 ? batchSensor : nullptr; }
    SensorGlucoseData *getSensorData(const char *id) {
        return batchSensor && batchSensor->id == id ? batchSensor : nullptr;
    }
    SensorGlucoseData *gethistshort(const char *id) {
        return string_view(id) == "legacy-alias" ? batchSensor : nullptr;
    }
    int addsensor(string_view id) {
        assert(unregisteredSensor && unregisteredSensor->id == id && id.starts_with("X-"));
        batchSensor = unregisteredSensor;
        unregisteredSensor = nullptr;
        const auto infoPath = batchSensor->id + "/info.dat";
        SensorGlucoseData::initInfoFile(infoPath.c_str());
        ifstream(infoPath, ios::binary).read(reinterpret_cast<char *>(&batchSensor->info), sizeof(Info));
        batchSensor->info.aidex = true;
        sensor.starttime = batchSensor->getstarttime();
        return 0;
    }
} sensorStore;
Sensors *sensors = &sensorStore;
int shellEnsures = 0, seeds = 0, streamings = 0;
size_t shellMinimumRecords = 0;
SensorGlucoseData *ensureDirectStreamShellForId(const char *, uint32_t start,
                                               size_t minimumRecords = 0) {
    ++shellEnsures;
    shellMinimumRecords = minimumRecords;
    // Sensoren::ensureDirectStreamShell also applies the requested earlier
    // origin before ensureSensorShellInternal sees the resulting shell.
    if (batchSensor && start && !batchSensor->dex &&
        (batchSensor->hasTemporaryStreamOrigin() || !batchSensor->info.starttime || start <= batchSensor->info.starttime)) {
        if (batchSensor->hasTemporaryStreamOrigin()) sensorStore.sensor.starttime = start;
        batchSensor->info.setStreamStart(start);
    }
    return batchSensor;
}
bool isManagedDirectStreamSensorId(JNIEnv *, const char *id) {
    return string_view(id).starts_with("SIBI:");
}
void seedDirectStreamStateIfMissing(SensorGlucoseData *, time_t) { ++seeds; }
void setstreaming(SensorGlucoseData *) { ++streamings; }
bool streamHistory() { return false; }
struct streamdata {
    streamdata(int index, SensorGlucoseData *hist) : sensorindex(index), hist(hist) {}
    int sensorindex;
    SensorGlucoseData *hist;
    bool good() const { return true; }
};
using aidexstream = streamdata;
using accustream = streamdata;
using airstream = streamdata;
using libre2stream = streamdata;
using libre3stream = streamdata;
"""
    trend = (CPP / "exchangetrend.hpp").read_text() if not args.trend_ref else subprocess.check_output(
        ["git", "show", f"{args.trend_ref}:Common/src/main/cpp/exchangetrend.hpp"], cwd=ROOT, text=True,
    )
    trend = trend[trend.index("static constexpr const uint32_t minderivegapsecs"):]
    if args.trend_ref:
        # Keep an older helper callable from the new ingest path. Its original
        # predecessor selection still runs, ignoring the supplied representation.
        trend = trend.replace("const int curmgdl, const uint32_t curtime) {\n  if (!polls",
                              "const int curmgdl, const uint32_t curtime, bool resolved = false) {\n  if (!polls")
    code += trend
    code = code.replace("/* CLASSIFICATION */",
        extract("SensorGlucoseData.hpp", "bool hasResolvedGlucose()", args.consumer_ref)
        if args.consumer_ref else "")
    def reader(path, signature):
        body = extract(path, signature, args.consumer_ref)
        # Adapt old scalar entry-point arity; their original decisions remain intact.
        if args.consumer_ref and signature in (
                "int resolveExportedMgdlAt(", "static int getNightscoutCalibrationOverrideForItem("):
            brace = body.index("{")
            head, tail = body[:brace].rstrip(), body[brace:]
            body = head[:-1] + ",bool primaryIsResolved=false) " + tail
        return body
    code += (CPP / "healthconnectbackfill.hpp").read_text().replace('#pragma once', '')
    code += "\nstatic HealthConnectBackfillProgress healthConnectBackfillProgress;\n"
    code += extract("g.cpp", "void invalidateHealthConnectPollBatch(")
    code += extract("net/libreview/libreview.hpp", "constexpr const char *trendName(")
    code += extract("g.cpp", "static int compactRawMgdl(")
    code += extract("g.cpp", "static bool storeGlucoseStreamSample(")
    code += "\njint " + extract("g.cpp", "fromjava(healthConnectfromSensorptr)(")
    code += extract("g.cpp", 'extern "C" JNIEXPORT jboolean JNICALL fromjava(healthConnectWritten)(')
    code += "\nstatic nightscout_backlog::RecentUploads<2> recentNightUploads;\n"
    for signature in ("static NightscoutHistoryProgress::Batch beginNightHistory(",
                      "static bool nightHistoryChanged(", "static void advanceNightiter("):
        code += extract("net/watchserver/uploader.cpp", signature)
    code += "\njint " + extract("g.cpp", "fromjava(getSensorManagedFamilyFromSensorptr)(")
    code = code.replace("/* WEAR_HISTORY_ORIGIN */", (CPP / "wearhistoryorigin.hpp").read_text().replace('#pragma once', ''))
    code += "\n#define WEAROS\n"
    code += extract("g.cpp", 'extern "C" JNIEXPORT jlong JNICALL fromjava(getdataptr)(')
    code += extract("g.cpp", "static SensorGlucoseData *findSensorByName(")
    code += extract("g.cpp", 'extern "C" JNIEXPORT jlong JNICALL fromjava(getWearStreamOrigin)(')
    code += extract("g.cpp", 'extern "C" JNIEXPORT jlong JNICALL fromjava(getSensorStartmsec)(')
    code += extract("aidex/java.cpp", 'extern "C" JNIEXPORT void JNICALL fromjava(aidexSetStartTime)(')
    code += extract("aidex/java.cpp", 'static bool prepareAidexStore(')
    code += extract("aidex/java.cpp", 'static bool aidexStoreIndexInRange(')
    code += extract("aidex/java.cpp", 'extern "C" JNIEXPORT void JNICALL fromjava(aidexStoreHistoryData)(')
    code += extract("g.cpp", "static bool addGlucoseStreamInternal(")
    code += extract("g.cpp", "static jlong ensureSensorShellInternal(const char *str, jlong startTimeSec,\n                                       size_t minimumRecords) {")
    code += extract("g.cpp", "static jint addGlucoseStreamBatchWithRawTempInternal(")
    code += extract("g.cpp", 'extern "C" JNIEXPORT jint JNICALL fromjava(importWearGlucoseStreamBatchWithRawTemp)(')
    code += extract("g.cpp", 'extern "C" JNIEXPORT jint JNICALL fromjava(addGlucoseStreamBatchWithRawTemp)(')
    code += "\n#undef WEAROS\n"
    for signature in [
        "double calibrateValue(const CaliPara &cali ,const ScanData &el)",
        "const CaliPara *getCaliBefore(",
        "double     calibrateNowNoCheck(const SensorGlucoseData *sens,const uint32_t time,",
        "double     calibrateONE(const SensorGlucoseData *sens,const uint32_t time,",
        "double     calibrateNowNoCheck(const SensorGlucoseData *sens,const ScanData &value) {",
        "double     calibrateONE(const SensorGlucoseData *sens,const ScanData &value) {",
        "double     calibrateONEtest(",
        "std::pair<const ScanData*,const ScanData*>      makecalibrated(",
        "std::pair<const ScanData*,const ScanData*>      makecalibratedback(",
    ]:
        code += reader("calibrate/calculate.cpp", signature) + "\n"
    code += reader("net/watchserver/common.cpp", "int resolveExportedMgdlAt(")
    code += reader("net/watchserver/common.cpp", "int resolveExportedMgdl(")
    code += reader("net/watchserver/uploader.cpp", "static int getNightscoutCalibrationOverrideForItem(").replace("nightscoutcalibrationclass", "exportvalueclass")
    code += "\nstatic int uploadSmoothingSeconds=600;\n"
    code += "template <class Getvalue>\n" + extract("net/watchserver/uploader.cpp", "static int smoothPollWindow(")
    code += extract("net/watchserver/uploader.cpp", "static int smoothedUploadMgdl(", args.smoothing_ref)
    code += extract("net/watchserver/uploader.cpp", "static int smoothedUploadRaw(")
    code += extract("net/watchserver/uploader.cpp", "static int uploadValueMgdl(")
    code += extract("net/watchserver/uploader.cpp", "static float uploadChange(")
    code += "\nstatic int uploadIntervalSeconds=0;\n"
    code += extract("net/watchserver/uploader.cpp", "static bool isThinnedOutUpload(")
    code += "\ntemplate <class T, size_t N>\n" + extract("net/watchserver/common.hpp", "inline static constexpr void addar(")
    for signature in ["inline double getdelta(", "inline std::string_view fixedsensorview(",
                      "inline void addjsonuint(", "inline void addjsonint(",
                      "inline void addjsonpadded2(", "inline void addjsonpadded3(",
                      "inline void addjsonfixed3(", "inline int addNightscoutDateString(",
                      "inline void addjsonescaped("]:
        code += extract("net/watchserver/common.hpp", signature)
    code += extract("net/watchserver/common.cpp", "int mksgvidentifier(")
    code += '\n#define DOUBLETHRESHOLD 3.0f\n#define NOT_DETERMINED ""\n'
    for signature in ["int getdeltaindex(float rate) {", "std::string_view getdeltanamefromindex(int index) {",
                      "std::string_view getdeltaname(float rate) {"]:
        code += extract("glucose.cpp", signature)
    code += "\ntemplate <class T>\n" + extract("net/watchserver/uploader.cpp", "int mkuploaditem(")
    code += r'''
ScanData serializedV3;
char *writev3entry(char *out, const ScanData *value, const sensorname_t *, bool,
                   const std::string_view &) {
    serializedV3 = *value;
    return out;
}
'''
    code += extract("net/watchserver/uploader.cpp", "static const char *writeNightscoutV3UploadEntry(")
    code += r'''
int main() {
    {
        SensorGlucoseData libre3{"libre3"};
        libre3.capacity = 128;
        libre3.info.family = 9;
        libre3.info.pollcount = 101;
        libre3.info.pollstart = 100;
        libre3.info.healthconnectiter = 101;
        const auto ptr = reinterpret_cast<jlong>(&libre3);
        const auto start = libre3.getstarttime();
        // Export identity comes from retained native history, not deletable pairing records.
        assert(getSensorManagedFamilyFromSensorptr(&env, nullptr, ptr) == 9);
        assert(getSensorManagedFamilyFromSensorptr(&env, nullptr, 0) == 0);
        // Exporting live first must not permanently hide an older recovered minute.
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+50*60, 12, 0, 0, false, false, true, nullptr));
        assert(libre3.info.healthconnectiter == 50);
        assert((healthConnectfromSensorptr(&env, nullptr, ptr) & 0xffff) == 50);
        assert(healthConnectWritten(&env, nullptr, ptr, 101));
        assert(libre3.info.healthconnectiter == 101);
        // Replaying an occupied slot does not cause an endless export rewind.
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+50*60, 12, 0, 0, false, false, true, nullptr));
        assert(libre3.info.healthconnectiter == 101);
        // A clinical minute can replace a gap filler already exported to Health Connect.
        libre3.info.nightiter = 101;
        const auto inFlight = beginNightHistory(&libre3, 0);
        NightscoutHistoryProgress::takeWindowRevisit();
        recentNightUploads.remember(0, start+50*60, 0);
        recentNightUploads.remember(1, start+50*60, 0);
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+50*60+12, 14, 0, 0, false, false, true, nullptr));
        assert(libre3.info.healthconnectiter == 50);
        assert(libre3.getPollsData()[50].getmgdL() == 140);
        assert(libre3.getPollsData()[50].gettime() == start+50*60);
        assert(nightHistoryChanged(&libre3, inFlight));
        assert(NightscoutHistoryProgress::takeWindowRevisit());
        advanceNightiter(&libre3, inFlight, 101);
        assert(libre3.info.nightiter == 50);
        const auto replay = beginNightHistory(&libre3, 0);
        assert(replay.start == 50 && replay.clearRecent);
        assert(!recentNightUploads.covered(0, start+50*60));
        assert(recentNightUploads.covered(1, start+50*60));
        assert((healthConnectfromSensorptr(&env, nullptr, ptr) & 0xffff) == 50);
        // Identical replay must not invalidate an in-flight correction export.
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+50*60, 14, 0, 0, false, false, true, nullptr));
        assert(healthConnectWritten(&env, nullptr, ptr, 101));
        assert(!nightHistoryChanged(&libre3, replay));
        advanceNightiter(&libre3, replay, 101);
        assert(libre3.info.nightiter == 101);
        // A second correction arriving during an export invalidates its old snapshot.
        libre3.info.healthconnectiter = 50;
        healthConnectfromSensorptr(&env, nullptr, ptr);
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+50*60, 15, 0, 0, false, false, true, nullptr));
        assert(!healthConnectWritten(&env, nullptr, ptr, 101));
        assert(libre3.info.healthconnectiter == 50);
        healthConnectfromSensorptr(&env, nullptr, ptr);
        assert(healthConnectWritten(&env, nullptr, ptr, 101));
        // The gap may be ahead of the cursor but already skipped by serialization.
        libre3.info.healthconnectiter = 20;
        healthConnectfromSensorptr(&env, nullptr, ptr);
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+30*60, 12, 0, 0, false, false, true, nullptr));
        assert(!healthConnectWritten(&env, nullptr, ptr, 101));
        assert(libre3.info.healthconnectiter == 20);
        healthConnectfromSensorptr(&env, nullptr, ptr);
        assert(healthConnectWritten(&env, nullptr, ptr, 101));
        // A late acknowledgement must not overwrite a rewind behind its start.
        libre3.info.healthconnectiter = 80;
        healthConnectfromSensorptr(&env, nullptr, ptr);
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+40*60, 12, 0, 0, false, false, true, nullptr));
        assert(!healthConnectWritten(&env, nullptr, ptr, 101));
        assert(libre3.info.healthconnectiter == 40);
        // Only the in-flight guard is volatile: the lower durable cursor survives restart.
        healthConnectBackfillProgress = HealthConnectBackfillProgress{};
        assert((healthConnectfromSensorptr(&env, nullptr, ptr) & 0xffff) == 40);
        assert(healthConnectWritten(&env, nullptr, ptr, 101));
        // The new rewind policy is limited to the Libre 3 managed family.
        libre3.info.family = 0;
        assert(getSensorManagedFamilyFromSensorptr(&env, nullptr, ptr) == 0);
        assert(storeGlucoseStreamSample(&libre3, "libre3", start+10*60, 12, 0, 0, false, false, true, nullptr));
        assert(libre3.info.healthconnectiter == 101);
    }

    static_assert(sizeof(ScanData) == 20);
    {
        // What LibreView is sent for a minute is the class the sensor gave it in its live frame.
        SensorGlucoseData libre3{"libre3trend"};
        libre3.capacity = 128;
        libre3.info.family = 9;
        batchSensor = &libre3;
        const jlong start = libre3.getstarttime();
        const auto trendOf = [&](int slot) { return string(trendName(libre3.getPollsData()[slot].tr)); };
        vector<jlong> times; vector<float> values, zeros(8); vector<int> trends;
        for (int i = 0; i < 8; ++i) {
            times.push_back(start + (50 + i) * 60);
            // Flat values: a class derived from them could only be Stable or unknown.
            values.push_back(12);
            trends.push_back(i);
        }
        assert(addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &zeros, &zeros,
                    libre3.id.c_str(), false, false, false, &trends) == 8);
        const string names[] = {"Undetermined", "FallingQuickly", "Falling", "Stable", "Rising",
                                "RisingQuickly", "Undetermined", "Undetermined"};
        const auto keepsClasses = [&] {
            for (int i = 0; i < 8; ++i)
                assert(trendOf(50 + i) == names[i]);
        };
        keepsClasses();
        // The same minutes replayed, and corrected, without a class.
        assert(addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &zeros, &zeros,
                    libre3.id.c_str(), false) == 8);
        keepsClasses();
        for (auto &value : values) value = 14;
        assert(addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &zeros, &zeros,
                    libre3.id.c_str(), false) == 8);
        assert(libre3.getPollsData()[51].getmgdL() == 140);
        keepsClasses();
        // A recovered minute never had one.
        assert(storeGlucoseStreamSample(&libre3, "libre3", start + 60*60, 12, 0, 0, false, false, true, nullptr));
        assert(trendOf(60) == "Undetermined");
        // A live frame overrides the class an earlier copy of the minute carried.
        assert(storeGlucoseStreamSample(&libre3, "libre3", start + 51*60, 14, 0, 0, false, false, true,
                                        nullptr, false, false, false, 5));
        assert(trendOf(51) == "RisingQuickly");
        for (int bad : {-1, 6, 7, 1000})
            assert(string(trendName(bad)) == "Undetermined");
        vector<int> tooFew{1};
        assert(addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &zeros, &zeros,
                    libre3.id.c_str(), false, false, false, &tooFew) == 0);
        batchSensor = nullptr;
    }
    {
        // A Libre 3 replays minutes it already sent. Dated on the grid they were stored under,
        // every replay leaves each minute's own value in its own slot; dated a minute later (an
        // earlier build's sensor read back under the newer life count rule), a replay of minute
        // L takes L + 1's slot and overwrites its value.
        SensorGlucoseData libre3{"libre3grid"};
        libre3.capacity = 128;
        libre3.info.family = 9;
        batchSensor = &libre3;
        const jlong start = libre3.getstarttime();
        vector<jlong> times; vector<float> values, zeros(6);
        for (int i = 0; i < 6; ++i) {
            times.push_back(start + (50 + i) * 60);
            values.push_back(10.0f + 1.5f * i); // 100, 115, ... mg/dL: neighbours differ
        }
        const auto slotsHold = [&](const vector<float> &expected) {
            for (int i = 0; i < 6; ++i) {
                assert(libre3.getPollsData()[50 + i].getmgdL() == static_cast<int>(expected[i] * 10));
                assert(libre3.getPollsData()[50 + i].gettime() == static_cast<uint32_t>(times[i]));
            }
        };
        assert(addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &zeros, &zeros,
                    libre3.id.c_str(), false) == 6);
        slotsHold(values);
        for (int replay = 0; replay < 2; ++replay) {
            addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &zeros, &zeros, libre3.id.c_str(), false);
            slotsHold(values);
        }
        vector<jlong> shifted;
        for (const auto time : times) shifted.push_back(time + 60);
        addGlucoseStreamBatchWithRawTempInternal(&env, &shifted, &values, &zeros, &zeros, libre3.id.c_str(), false);
        assert(libre3.getPollsData()[51].getmgdL() == 100); // minute 50's value in minute 51
        assert(libre3.getPollsData()[51].gettime() == static_cast<uint32_t>(times[1]));
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData managed{"SIBI:0111801JGS9"};
        filesystem::create_directory(managed.id);
        batchSensor = &managed;
        const uint32_t start = managed.getstarttime();
        // The watch already received its own live reading in slot 8. A phone
        // chunk overlaps it, fills older gaps and carries an out-of-window row.
        assert(addGlucoseStreamInternal(&env, start + 8*60, 14.5f, 150, 36,
                                        managed.id.c_str(), true, true));
        shellEnsures = seeds = streamings = 0;
        managed.rawpolls[8].raw = 83;
        managed.temppolls[8] = 360;
        const ScanData local = managed.polls[8];
        vector<jlong> times{start - 60, start + 2*60, start + 8*60, start + 13*60};
        vector<float> values{9, 10, 20, 21}, raws{90, 100, 200, 210}, temps{0, 0, 0, 0};
        // The reader must not observe a stale slot check outside the live lock.
        managed.watching = true;
        // Disconnected: ownership proof is false. Reopening the provenance
        // object also models process restart before the delayed older chunk.
        managed.wearHistoryOrigin = WearHistoryOrigin{};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                                                     &raws, &temps, managed.id.c_str(), false, 0, false) == 1);
        managed.watching = false;
        assert(managed.readsHeld > 0 && managed.readsUnheld == 0);
        assert(managed.polls[2].getmgdL() == 100);
        assert(!memcmp(&local, &managed.polls[8], sizeof(local)));
        assert(managed.rawpolls[8].raw == 83 && managed.temppolls[8] == 360);
        assert(managed.getstarttime() == start && managed.pollcount() == 9);
        assert(managed.polls[0].getmgdL() == 0);
        assert(shellEnsures == 0 && seeds == 0 && streamings == 0);
        // Replay, including a native alias, is a no-op.
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                                                     &raws, &temps, "legacy-alias", false, 0, false) == 0);
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                                                     &raws, &temps, "unknown", true, 0, false) == 0);
        assert(shellEnsures == 0);
        // A subsequent local sample/algorithm rebuild can replace a filled gap.
        assert(storeGlucoseStreamSample(&managed, managed.id.c_str(), start + 2*60,
                                        12.3f, 120, 35, true, true, true, nullptr));
        assert(managed.polls[2].getmgdL() == 123);
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                                                     &raws, &temps, managed.id.c_str(), true, 0, false) == 0);
        assert(managed.polls[2].getmgdL() == 123);
        // Whichever thread gets the slot first, the local driver wins. Both
        // use the production writer and the same recursive poll-write lock.
        vector<jlong> racingTimes{start + 3*60};
        vector<float> racingValues{10}, racingRaws{100}, racingTemps{0};
        for (int attempt = 0; attempt < 100; ++attempt) {
            managed.polls[3] = {};
            thread peer([&] {
                importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &racingTimes,
                    &racingValues, &racingRaws, &racingTemps, managed.id.c_str(), false, 0, false);
            });
            thread live([&] {
                assert(storeGlucoseStreamSample(&managed, managed.id.c_str(), start + 3*60,
                                               20.f, 200, 36, true, true, true, nullptr));
            });
            peer.join(); live.join();
            assert(managed.polls[3].getmgdL() == 200);
        }
        managed.info.starttime = 0;
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                                                     &raws, &temps, managed.id.c_str(), false, 0, false) == 0);
        assert(managed.getstarttime() == 0);
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData peer{"SIBI:peer-only"};
        filesystem::create_directory(peer.id);
        peer.capacity = 128;
        batchSensor = &peer;
        const uint32_t start = peer.getstarttime();
        vector<jlong> times{start + 3600};
        vector<float> values{10}, raws{100}, temps{0};
        // A fresh watch that has only mirrored retains normal phone revisions.
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, peer.id.c_str(), false, 0, false) == 1);
        peer.wearHistoryOrigin = WearHistoryOrigin{};
        values[0] = 12;
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, peer.id.c_str(), false, 0, false) == 1);
        assert(peer.polls[60].getmgdL() == 120);
        // Takeover: the actual driver batch writer persists local provenance.
        times[0] += 60;
        values[0] = 17.1f;
        temps[0] = 36;
        assert(addGlucoseStreamBatchWithRawTempInternal(&env, &times, &values, &raws,
                    &temps, peer.id.c_str(), false) == 1);
        const ScanData local = peer.polls[61];
        peer.rawpolls[61].raw = 89;
        const auto localTemp = peer.temppolls[61];
        // Disconnect + process restart; no live ownership proof is supplied.
        peer.wearHistoryOrigin = WearHistoryOrigin{};
        const auto ensures = shellEnsures;
        times = {start - 60, start + 120, start + 3660};
        values = {9, 10, 20}; raws = {90, 100, 200}; temps = {0, 0, 0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, peer.id.c_str(), false, 0, false) == 1);
        assert(shellEnsures == ensures && peer.getstarttime() == start);
        assert(!memcmp(&local, &peer.polls[61], sizeof(local)));
        assert(peer.rawpolls[61].raw == 89 && peer.temppolls[61] == localTemp);
        assert(peer.polls[2].getmgdL() == 100);
        // Reconnect and accept another local reading on the same time grid.
        assert(addGlucoseStreamInternal(&env, start + 3720, 17.2f, 162, 37,
                    peer.id.c_str(), true, true));
        assert(peer.getstarttime() == start && peer.polls[62].getmgdL() == 172);
        assert(!memcmp(&local, &peer.polls[61], sizeof(local)));
        assert(peer.rawpolls[61].raw == 89 && peer.temppolls[61] == localTemp);
        // A pre-upgrade local store may lack the provenance sidecar. A pending
        // ordinary chunk and a repair after handoff still protect its sample.
        remove((peer.id + "/wear-history-origin").c_str());
        peer.wearHistoryOrigin = WearHistoryOrigin{};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, peer.id.c_str(), false, 0, false) == 0);
        assert(peer.getstarttime() == start && shellEnsures == ensures + 1);
        times = {start + 240, start + 3660};
        values = {11, 20}; raws = {110, 200}; temps = {0, 0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, peer.id.c_str(), false, start - 60, true) == 1);
        assert(peer.polls[4].getmgdL() == 110 && peer.getstarttime() == start);
        assert(!memcmp(&local, &peer.polls[61], sizeof(local)));
        assert(peer.rawpolls[61].raw == 89 && peer.temppolls[61] == localTemp);
        assert(!filesystem::exists(peer.id + "/wear-history-origin"));
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData legacyMirror{"0D1234ABC"};
        filesystem::create_directory(legacyMirror.id);
        legacyMirror.capacity = 128;
        batchSensor = &legacyMirror;
        const auto start = legacyMirror.getstarttime();
        const auto slot = 60;
        vector<jlong> times{start + slot * 60};
        vector<float> values{14.9f}, raws{141}, temps{0};
        // Ordinary WearSync2's original JNI entry point wrote this phone
        // fill-in when the watch had no local driver for the sensor.
        assert(addGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, legacyMirror.id.c_str()) == 1);
        assert(legacyMirror.polls[slot].getmgdL() == 149);
        assert(!filesystem::exists(legacyMirror.id + "/wear-history-origin"));
        values[0] = 11.2f;
        raws[0] = 107;
        // The late clinical minute replaces the five-minute fill-in at the
        // same timestamp. An optional repair can never perform this revision.
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, legacyMirror.id.c_str(), false, start, true) == 0);
        assert(legacyMirror.polls[slot].getmgdL() == 149);
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, legacyMirror.id.c_str(), false, start - 60, false) == 1);
        assert(legacyMirror.polls[slot].getmgdL() == 112 && legacyMirror.polls[slot].t == times[0]);
        assert(legacyMirror.rawpolls[slot].raw == compactRawMgdl(107));
        assert(legacyMirror.pollcount() == slot + 1 && legacyMirror.getstarttime() == start);
        assert(!filesystem::exists(legacyMirror.id + "/wear-history-origin"));
        legacyMirror.info.family = 9;
        values[0] = 15;
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, legacyMirror.id.c_str(), false, start, false) == 0);
        assert(legacyMirror.polls[slot].getmgdL() == 112);
        legacyMirror.info.family = 0;
        // Even a plain shell must honor a persisted transition to local history.
        assert(legacyMirror.wearHistoryOrigin.markLocal(legacyMirror.id));
        legacyMirror.wearHistoryOrigin = WearHistoryOrigin{};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, legacyMirror.id.c_str(), false, start, false) == 0);
        assert(legacyMirror.polls[slot].getmgdL() == 112);
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData mirror{"0Dtail-first"};
        filesystem::create_directory(mirror.id);
        batchSensor = &mirror;
        const uint32_t origin = mirror.getstarttime();
        mirror.info.starttime = 0;
        mirror.capacity = 128;
        vector<jlong> times{origin + 3607};
        vector<float> values{14}, raws{145}, temps{0};
        // A tail-first import reserves the sender's phase for later repair.
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, mirror.id.c_str(), false, origin, false) == 1);
        assert(shellMinimumRecords == (15 * 24 * 60) + 60);
        assert(mirror.getstarttime() == origin && mirror.polls[60].t == times[0]);
        const auto tail = mirror.polls[60];
        // An ordinary partial backfill from an older peer comes in without
        // an origin hint. Its first rows would move the start and overwrite
        // slot 0 or the tail before the remaining chunks could arrive.
        times = {origin - 3600, origin - 1, origin, origin + 7 * 60};
        values = {8, 9, 10, 11}; raws = {80, 90, 100, 110}; temps = {0, 0, 0, 0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, mirror.id.c_str(), false, 0, false) == 2);
        assert(mirror.getstarttime() == origin && mirror.pollcount() == 61);
        assert(mirror.polls[0].t == origin && mirror.polls[0].getmgdL() == 100);
        assert(mirror.polls[7].t == times[3] && mirror.polls[7].getmgdL() == 110);
        assert(!memcmp(&tail, &mirror.polls[60], sizeof(tail)));
        times = {origin - 7}; values = {8}; raws = {80}; temps = {0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, mirror.id.c_str(), false, origin - 60, false) == 0);
        assert(mirror.polls[0].t == origin && mirror.polls[0].getmgdL() == 100);
        assert(!memcmp(&tail, &mirror.polls[60], sizeof(tail)));

        const auto ensures = shellEnsures;
        times = {origin - 7, origin + 127, origin + 3607};
        values = {8, 11, 12}; raws = {80, 110, 120}; temps = {0, 0, 0};
        // An older request from a different origin cannot rebase or replace
        // the established store. Only the missing, addressable slot lands.
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, mirror.id.c_str(), false, origin - 60, true) == 1);
        assert(shellEnsures == ensures && mirror.getstarttime() == origin);
        assert(mirror.polls[0].getmgdL() == 100 && mirror.polls[2].t == times[1]);
        assert(mirror.polls[2].getmgdL() == 110 && mirror.rawpolls[2].raw > 0);
        assert(!memcmp(&tail, &mirror.polls[60], sizeof(tail)));
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, mirror.id.c_str(), false, origin, true) == 0);
        mirror.libre2Patch = true;
        times = {origin + 187}; values = {12}; raws = {120}; temps = {0};
        // A real Libre 2 record has an Abbott ID grid, even while disconnected.
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, mirror.id.c_str(), false, origin, true) == 0);
        assert(mirror.polls[3].getmgdL() == 0);
        batchSensor = nullptr;
    }
    for (const bool repairOnly : {false, true}) {
        SensorGlucoseData aidex{repairOnly ? "X-repair" : "X-ordinary"};
        filesystem::create_directory(aidex.id);
        aidex.capacity = 128;
        unregisteredSensor = &aidex;
        // Fresh AiDex setup reaches addsensor via the real getdataptr path.
        const auto ptr = getdataptr(&env, nullptr, aidex.id.c_str());
        assert(ptr && batchSensor == &aidex && aidex.isAiDex());
        assert(aidex.getstarttime() > 0 && aidex.hasTemporaryStreamOrigin());
        assert(getWearStreamOrigin(&env, nullptr, aidex.id.c_str()) == 0);
        const jlong origin = aidex.getstarttime() - 3 * 3600;
        vector<jlong> times{origin + 60};
        vector<float> values{12}, raws{112}, temps{0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, origin, repairOnly) == 1);
        assert(!aidex.hasTemporaryStreamOrigin() && aidex.getstarttime() == origin);
        assert(sensorStore.sensor.starttime == origin && aidex.polls[1].getmgdL() == 120);
        assert(getWearStreamOrigin(&env, nullptr, aidex.id.c_str()) == origin);
        assert(!filesystem::exists(aidex.id + "/wear-history-origin"));
        // Older sync after setup cannot shift the origin or replace occupied slots.
        times = {origin - 1, origin + 60}; values = {8, 10}; raws = {80, 90}; temps = {0, 0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, origin - 3600, false) == 0);
        assert(aidex.getstarttime() == origin && aidex.polls[0].g == 0 && aidex.polls[1].getmgdL() == 120);
        delete reinterpret_cast<streamdata *>(ptr);
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData aidex{"X-anchored"};
        filesystem::create_directory(aidex.id);
        unregisteredSensor = &aidex;
        const auto ptr = getdataptr(&env, nullptr, aidex.id.c_str());
        assert(ptr && aidex.hasTemporaryStreamOrigin());
        const jlong authoritative = aidex.getstarttime();
        // Same second as allocation, but explicitly reported by the driver.
        aidexSetStartTime(&env, nullptr, ptr, authoritative * 1000, true);
        assert(!aidex.hasTemporaryStreamOrigin() && aidex.pollcount() == 0);
        assert(getWearStreamOrigin(&env, nullptr, aidex.id.c_str()) == authoritative);
        vector<jlong> times{authoritative - 60, authoritative + 60};
        vector<float> values{8, 12}, raws{80, 112}, temps{0, 0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, authoritative - 3600, true) == 1);
        assert(aidex.getstarttime() == authoritative && aidex.polls[0].g == 0 && aidex.polls[1].getmgdL() == 120);
        // A downgraded writer can leave the bit behind when populating a grid.
        aidex.info.temporaryStreamStart = true;
        assert(!aidex.hasTemporaryStreamOrigin());
        assert(getWearStreamOrigin(&env, nullptr, aidex.id.c_str()) == authoritative);
        delete reinterpret_cast<streamdata *>(ptr);
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData aidex{"X-clipped"};
        filesystem::create_directory(aidex.id);
        aidex.capacity = 128;
        unregisteredSensor = &aidex;
        const auto ptr = getdataptr(&env, nullptr, aidex.id.c_str());
        assert(ptr && aidex.hasTemporaryStreamOrigin());
        const jlong origin = aidex.getstarttime() - 78 * 3600;
        const jlong activation = origin - 30 * 60;
        const jlong tailTime = origin + 90 * 60;
        const jlong missingTime = tailTime - 30 * 60;
        vector<jlong> times{tailTime};
        vector<float> values{12}, raws{112}, temps{0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, origin, false) == 1);
        const auto tail = aidex.polls[90];
        assert(tail.t == tailTime && aidex.polls[60].g == 0);

        aidexSetStartTime(&env, nullptr, ptr, activation * 1000, true);
        assert(getSensorStartmsec(&env, nullptr, ptr) == activation * 1000);
        assert(getWearStreamOrigin(&env, nullptr, aidex.id.c_str()) == origin);
        // Changing starttime to activation would send this repair to the tail's slot.
        times = {missingTime}; values = {14};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, activation, true) == 1);
        assert(aidex.polls[60].t == missingTime && aidex.polls[60].getmgdL() == 140);
        assert(!memcmp(&tail, &aidex.polls[90], sizeof(tail)));

        // A corrected origin can put both sources 40 seconds off the poll
        // phase. Replaying a mirrored minute must not overwrite its neighbor.
        const auto corrected = origin + 75 * 60 + 40;
        times = {corrected, corrected + 60}; values = {12, 14}; raws = {110, 125}; temps = {0, 0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, origin, true) == 2);
        const auto neighbor = aidex.polls[76];
        // The previous writer already populated these floor slots but left no policy bits.
        aidex.info.aidexMirrorGrid = false;
        aidex.info.aidexSlotPolicyKnown = false;
        aidexStoreHistoryData(&env, nullptr, ptr, corrected * 1000, 122, 114);
        assert(aidex.info.aidexMirrorGrid && aidex.info.aidexSlotPolicyKnown);
        assert(aidex.polls[75].t == corrected && aidex.polls[75].getmgdL() == 122);
        assert(!memcmp(&neighbor, &aidex.polls[76], sizeof(neighbor)));

        // Local backfill and a repeated BLE start report share the stable grid.
        aidexStoreHistoryData(&env, nullptr, ptr, (origin - 60) * 1000, 170, 160);
        assert(aidex.pollcount() == 91 && aidex.polls[91].g == 0);
        aidexStoreHistoryData(&env, nullptr, ptr, (tailTime + 60) * 1000, 135, 125);
        aidexSetStartTime(&env, nullptr, ptr, activation * 1000, true);
        assert(aidex.polls[91].t == tailTime + 60 && aidex.polls[91].getmgdL() == 135);
        assert(aidex.getstarttime() == origin);
        const auto nextSession = tailTime + 3600;
        aidexSetStartTime(&env, nullptr, ptr, nextSession * 1000, true);
        assert(aidex.pollcount() == 0 && getSensorStartmsec(&env, nullptr, ptr) == nextSession * 1000);
        assert(getWearStreamOrigin(&env, nullptr, aidex.id.c_str()) == nextSession);
        delete reinterpret_cast<streamdata *>(ptr);
        batchSensor = nullptr;
    }
    {
        SensorGlucoseData aidex{"X-restart"};
        filesystem::create_directory(aidex.id);
        aidex.capacity = 128;
        unregisteredSensor = &aidex;
        const auto ptr = getdataptr(&env, nullptr, aidex.id.c_str());
        assert(ptr);
        const jlong oldStart = aidex.getstarttime() - 3 * 3600;
        aidexSetStartTime(&env, nullptr, ptr, oldStart * 1000, true);
        const jlong newStart = oldStart + 114 * 60 + 20;
        // Phone supplies a tail from the new session before BLE confirms it.
        vector<jlong> times{oldStart + 114 * 60, newStart + 4 * 60, newStart + 6 * 60};
        vector<float> values{10, 12, 14}, raws{90, 110, 125}, temps{0, 36, 37};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, oldStart, false) == 3);
        const auto raw = aidex.rawpolls[120].raw;
        const auto temp = aidex.temppolls[120];
        aidex.info.healthconnectiter = 119;
        aidex.info.nightiter = 120;
        const auto sensorPtr = reinterpret_cast<jlong>(&aidex);
        healthConnectfromSensorptr(&env, nullptr, sensorPtr);
        const auto nightBatch = aidex.nightscoutHistoryProgress.begin(aidex.info.nightiter);

        aidexSetStartTime(&env, nullptr, ptr, newStart * 1000, false);
        assert(aidex.getstarttime() == oldStart && getSensorStartmsec(&env, nullptr, ptr) == oldStart * 1000);
        aidexSetStartTime(&env, nullptr, ptr, newStart * 1000, true);
        assert(getSensorStartmsec(&env, nullptr, ptr) == newStart * 1000);
        assert(aidex.getstarttime() == oldStart + 114 * 60 && sensorStore.sensor.starttime == aidex.getstarttime());
        assert(aidex.pollcount() == 7 && aidex.info.pollstart == 4 && aidex.polls[0].g == 0);
        assert(aidex.polls[4].t == times[1] && aidex.polls[4].id == 4 && aidex.polls[4].getmgdL() == 120);
        assert(aidex.polls[6].t == times[2] && aidex.polls[6].id == 6 && aidex.polls[6].getmgdL() == 140);
        assert(aidex.rawpolls[6].raw == raw && aidex.temppolls[6] == temp && aidex.polls[120].g == 0);
        assert(aidex.info.healthconnectiter == 5 && !healthConnectWritten(&env, nullptr, sensorPtr, 121));
        assert(aidex.info.nightiter == 6 && aidex.nightscoutHistoryProgress.changed(nightBatch));

        // The hole is still eligible for repair, and BLE can write beyond the old window.
        times = {newStart + 5 * 60}; values = {13}; raws = {117}; temps = {0};
        assert(importWearGlucoseStreamBatchWithRawTemp(&env, nullptr, &times, &values,
                    &raws, &temps, aidex.id.c_str(), false, oldStart, true) == 1);
        const auto later = newStart + 26 * 60;
        aidexStoreHistoryData(&env, nullptr, ptr, later * 1000, 155, 140);
        aidexSetStartTime(&env, nullptr, ptr, newStart * 1000, true);
        assert(aidex.polls[5].t == times[0] && aidex.polls[5].getmgdL() == 130);
        assert(aidex.pollcount() == 27 && aidex.polls[26].t == later && aidex.polls[26].getmgdL() == 155);
        healthConnectBackfillProgress.begin(&aidex, 0, 0);
        delete reinterpret_cast<streamdata *>(ptr);
        batchSensor = nullptr;
    }
    {
        // Dexcom: the writer stores at the slot the store picks, on the
        // 5-minute grid, and never replaces a slot the sensor already filled.
        const uint32_t t0 = 1760000000;
        SensorGlucoseData dexcom{"DEX-123456789ABC"};
        dexcom.dex = true;
        dexcom.polls[0] = {t0, 0, 100, 0, 0};
        dexcom.polls[1] = {t0 + 300, 1, 105, 0, 0};
        dexcom.info.pollcount = 2;
        // The writer reads the store (slot, what the slot holds, the end) and then
        // writes it. All of that has to happen under the poll write lock, or a slot
        // repair on another instance runs between the read and the write.
        const auto store = [&](uint32_t t, float glucose) {
            dexcom.watching = true;
            dexcom.readsHeld = dexcom.readsUnheld = 0;
            const bool stored = storeGlucoseStreamSample(&dexcom, dexcom.id.c_str(), t, glucose, 0, 0,
                                                         true, true, true, nullptr, true);
            dexcom.watching = false;
            assert(dexcom.readsHeld >= 3 && dexcom.readsUnheld == 0);
            assert(!SensorGlucoseData::lockHeld());
            return stored;
        };
        dexcom.dexSlot = 1;
        assert(!store(t0 + 420, 13));
        assert(dexcom.polls[1].getmgdL() == 105 && dexcom.pollcount() == 2);
        dexcom.dexSlot = 4;
        assert(store(t0 + 1210, 13));
        assert(dexcom.pollcount() == 5);
        assert(dexcom.polls[4].id == 4 && dexcom.polls[4].t == t0 + 1210 && dexcom.polls[4].getmgdL() == 130);
        assert(dexcom.polls[3].id == 3 && !dexcom.polls[3].g && dexcom.polls[3].t == t0 + 910);
        assert(dexcom.polls[2].id == 2 && !dexcom.polls[2].g && dexcom.polls[2].t == t0 + 610);
        dexcom.dexSlot = 3; // a missed slot below the end is filled
        assert(store(t0 + 905, 12));
        assert(dexcom.polls[3].getmgdL() == 120 && dexcom.pollcount() == 5);
    }
    // Old storage contains automatic glucose, with no representation marker.
    struct LegacyScan { uint32_t t; int32_t id, g, tr; float ch; };
    static_assert(sizeof(LegacyScan) == sizeof(ScanData));
    const uint32_t start = 1760000000;
    LegacyScan old[]{{start, 0, 115, 0, 0}, {start+60, 1, 115, 0, 0}, {start+120, 2, 115, 0, 0}};
    const char *filename = "polls.dat";
    { ofstream file(filename, ios::binary); file.write((char*)old, sizeof(old)); }
    SensorGlucoseData source{"API-123456789ABC"};
    { ifstream file(filename, ios::binary); file.read((char*)source.polls, sizeof(old)); }
    source.info.pollcount = 3;
    assert(!source.polls[0].hasResolvedGlucose());
    // Only the recent page is rewritten. The historical automatic value remains.
    assert(storeGlucoseStreamSample(&source, source.id.c_str(), start+120, 13, 0, 0,
                                   true, true, true, nullptr, true));
    assert(source.polls[2].hasResolvedGlucose());
    { ofstream file(filename, ios::binary); file.write((char*)source.polls, sizeof(old)); }
    memset(source.polls, 0, sizeof(source.polls));
    { ifstream file(filename, ios::binary); file.read((char*)source.polls, sizeof(old)); }
    assert(!source.polls[0].hasResolvedGlucose() && source.polls[0].getmgdL() == 115);
    assert(source.polls[2].hasResolvedGlucose() && source.polls[2].getmgdL() == 130);
    for (const char *id : {"API-123456789ABC", "NSF-23456789ABCD", "MQF-3456789ABCDE", "BLE-stock"}) {
        source.id = id; // IDs never determine a supplied value's representation.
        for (bool nativeEnabled : {false, true}) {
            storage.DoCalibrate = nativeEnabled;
            env.javaOffset = nativeEnabled ? 0 : 15;
            for (int index = 0; index < 3; ++index) {
                env.javaCalls = nativeCalls = 0;
                assert(resolveExportedMgdl(&source, &source.polls[index], source.shortsensorname()) == 130);
                assert(index == 2 ? (env.javaCalls == 0 && nativeCalls == 0) :
                                   (env.javaCalls == 1 && nativeCalls == (nativeEnabled ? 1 : 0)));
            }
        }
        // Same sensor, different representations supplied to calibration.
        assert(calibrateNowNoCheck(&source, source.polls[0]) == 130);
        assert(calibrateONE(&source, source.polls[0]) == 130);
        assert(isnan(calibrateNowNoCheck(&source, source.polls[2])));
        assert(isnan(calibrateONE(&source, source.polls[2])));
        assert(calibrateONE(&source, start, 115) == 130);
        ScanData output[3]{};
        assert(makecalibrated(&source, source.polls, output, 3, true).first == output);
        for (const auto &sample : output) assert(sample.getmgdL() == 130);
        assert(makecalibratedback(&source, source.polls, output, 3, true).first == output);
        for (const auto &sample : output) assert(sample.getmgdL() == 130);
    }
    // Clone transports the same bytes, not a sensor-wide flag.
    SensorGlucoseData receiver{"API-123456789ABC"};
    memcpy(receiver.polls, source.polls, sizeof(source.polls));
    assert(!receiver.polls[0].hasResolvedGlucose() && receiver.polls[2].hasResolvedGlucose());
    env.javaOffset = 15;
    storage.DoCalibrate = false;
    for (const auto &sample : span<const ScanData>(receiver.polls, 3))
        assert(resolveExportedMgdl(&receiver, &sample, receiver.shortsensorname()) == 130);
    assert(smoothedUploadMgdl(span<const ScanData>(source.polls), 0) == 115);
    assert(smoothedUploadMgdl(span<const ScanData>(source.polls), 2) == 0);
    auto smoothed = source.polls[2];
    smoothed.setmgdL(132);
    assert(smoothed.valid(0) && smoothed.hasResolvedGlucose() && smoothed.getmgdL() == 132);
    assert(smoothed.getsputnik() == 1320);
    assert(getNightscoutCalibrationOverrideForItem(&source, "alias", 130, 80, start*1000LL, true) == 130);
    assert(getNightscoutCalibrationOverrideForItem(&source, "alias", 115, 0, start*1000LL, false) == 130);
    // An automatic rewrite explicitly clears the final marker on just that slot.
    assert(storeGlucoseStreamSample(&source, source.id.c_str(), start+120, 11.5, 0, 0,
                                   true, true, true, nullptr, false));
    assert(!source.polls[2].hasResolvedGlucose() && source.polls[2].getmgdL() == 115);

    // A partial API page changes representation, not glucose. Never save +3/min
    // by comparing final 130 to the legacy automatic 115 five minutes earlier.
    SensorGlucoseData rateSource{"API-rate"};
    rateSource.info.pollcount = 1;
    rateSource.polls[0] = {start, 0, 115, 0, NAN};
    assert(storeGlucoseStreamSample(&rateSource, rateSource.id.c_str(), start+300, 13, 0, 0,
                                   true, true, true, nullptr, true));
    assert(isnan(rateSource.polls[5].getchange()));
    auto rateData = span<const ScanData>(rateSource.polls, 12);
    assert(isnan(derivechangefrompolls(rateData, 5)));
    assert(isnan(effectivechange(rateData, 5, rateSource.polls[5])));
    char payload[2048]{};
    auto size = mkuploaditem(&rateSource, payload, rateSource.shortsensorname(), rateSource.polls[5], rateData, 5, false);
    string firstPayload(payload, size);
    assert(firstPayload.find("\"direction\":\"\"") != string::npos);
    assert(firstPayload.find("\"delta\":0.000") != string::npos);
    // Once a final predecessor is old enough, a stable final feed is flat.
    assert(storeGlucoseStreamSample(&rateSource, rateSource.id.c_str(), start+600, 13, 0, 0,
                                   true, true, true, nullptr, true));
    assert(rateSource.polls[10].getchange() == 0);
    assert(derivechangefrompolls(rateData, 10) == 0);
    // The same rule applies when stock values arrive after resolved values.
    assert(storeGlucoseStreamSample(&rateSource, rateSource.id.c_str(), start+660, 11.5, 0, 0,
                                   true, true, true, nullptr, false));
    assert(rateSource.polls[11].getchange() == 0);
    SensorGlucoseData stockSource{"BLE-stock-rate"};
    stockSource.info.pollcount = 1;
    stockSource.polls[0] = {start, 0, 115, 0, NAN};
    assert(storeGlucoseStreamSample(&stockSource, stockSource.id.c_str(), start+300, 13, 0, 0,
                                   true, true, true, nullptr, false));
    assert(stockSource.polls[5].getchange() == 3);
    // A nearer point of the wrong representation cannot hide a matching one.
    rateSource.polls[0].g = 130 | ScanData::resolvedGlucoseFlag;
    rateSource.polls[5].g = 115;
    rateSource.polls[10].ch = NAN;
    assert(derivechangefrompolls(rateData, 10) == 0);

    // Supplied final glucose must stay 130 even when its 100/130/100
    // neighbourhood would smooth to 110. Exercise both production upload paths.
    SensorGlucoseData uploadSource{"API-upload"};
    for (int i = 0; i < 3; ++i)
        uploadSource.polls[i] = {start + uint32_t(i)*300, i,
            (i == 1 ? 130 : 100) | ScanData::resolvedGlucoseFlag, 0, NAN};
    auto uploadData = span<const ScanData>(uploadSource.polls, 3);
    assert(smoothedUploadMgdl(uploadData, 1) == 0);
    for (bool nativeEnabled : {false, true}) {
        storage.DoCalibrate = nativeEnabled;
        env.javaCalls = nativeCalls = 0;
        size = mkuploaditem(&uploadSource, payload, uploadSource.shortsensorname(), uploadSource.polls[1], uploadData, 1, false);
        assert(string(payload, size).find("\"sgv\":130,") != string::npos);
        writeNightscoutV3UploadEntry(payload, &uploadSource, uploadSource.shortsensorname(), &uploadSource.polls[1], uploadData, 1);
        assert(serializedV3.getmgdL() == 130);
        assert(env.javaCalls == 0 && nativeCalls == 0);
    }
    // Stock readings still use the configured exchange smoother.
    for (auto &sample : uploadSource.polls) sample.g &= 0xffff;
    assert(smoothedUploadMgdl(uploadData, 1) == 110);
    for (bool nativeEnabled : {false, true}) {
        storage.DoCalibrate = nativeEnabled;
        env.javaOffset = nativeEnabled ? 0 : 15;
        size = mkuploaditem(&uploadSource, payload, uploadSource.shortsensorname(), uploadSource.polls[1], uploadData, 1, false);
        assert(string(payload, size).find("\"sgv\":125,") != string::npos);
        writeNightscoutV3UploadEntry(payload, &uploadSource, uploadSource.shortsensorname(), &uploadSource.polls[1], uploadData, 1);
        assert(serializedV3.getmgdL() == 125);
    }
    // Discussion #843: a noisy 1-minute stream rising 1 mg/dL a minute. The rate derived from two
    // unsmoothed readings four minutes apart points down, while the smoothed values it is sent
    // with keep rising. With smoothing on, the rate follows the smoothed values.
    SensorGlucoseData noisy{"SIBI:noisy"};
    for (int i = 0; i < 12; ++i)
        noisy.polls[i] = {start + uint32_t(i)*60, i, 140 + i + array{0, 5, -5}[i % 3], 0, NAN};
    auto noisyData = span<const ScanData>(noisy.polls, 12);
    // The rate as uploaded: from the same values as the sgv.
    const auto noisyChange = [&] {
        return uploadChange(&noisy, "noisy", noisyData, 11, uploadValueMgdl(&noisy, "noisy", noisyData, 11));
    };
    assert(effectivechange(noisyData, 11, noisy.polls[11]) < -1.0f);
    assert(noisyChange() > 0.5f);
    storage.DoCalibrate = false;
    size = mkuploaditem(&noisy, payload, noisy.shortsensorname(), noisy.polls[11], noisyData, 11, false);
    assert(string(payload, size).find("Down") == string::npos);
    writeNightscoutV3UploadEntry(payload, &noisy, noisy.shortsensorname(), &noisy.polls[11], noisyData, 11);
    assert(serializedV3.getchange() > 0.5f);
    // A driver rate is replaced too: it is no more the smoothed series' rate than a derived one.
    noisy.polls[11].ch = -2.75f;
    assert(noisyChange() > 0.5f);
    // Smoothing off for sent readings: the stored rate goes out as before.
    uploadSmoothingSeconds = 0;
    assert(noisyChange() == -2.75f);
    noisy.polls[11].ch = NAN;
    assert(noisyChange() == effectivechange(noisyData, 11, noisy.polls[11]));
    uploadSmoothingSeconds = 600;
    // Raw-primary view modes upload the raw lane, so the arrow follows it: flat Auto, rising Raw.
    for (int i = 0; i < 12; ++i) {
        noisy.polls[i].g = 140;
        noisy.rawpolls[i].raw = 78 + i; // mmol/L x10: 7.8 rising 0.1 (1.8 mg/dL) a minute
    }
    assert(fabs(noisyChange()) < 0.01f);
    noisy.info.viewMode = 1;
    const float rawRate = noisyChange();
    assert(rawRate > 1.5f);
    size = mkuploaditem(&noisy, payload, noisy.shortsensorname(), noisy.polls[11], noisyData, 11, false);
    assert(string(payload, size).find("\"direction\":\"Flat\"") == string::npos);
    // The rate is the calibrated sgv's: a lane calibration steeper by half steepens it by half.
    env.javaScale = 1.5f;
    assert(fabs(noisyChange() - 1.5f * rawRate) < 0.3f);
    env.javaScale = 1;
    noisy.info.viewMode = 0;
    for (int i = 0; i < 12; ++i) {
        noisy.polls[i].g = 140 + i + array{0, 5, -5}[i % 3];
        noisy.rawpolls[i].raw = 0;
    }

    // "Fewer readings" for sent readings: the first reading of each 5-minute interval, on the
    // reading's own clock, exactly as ExchangeUpdateGate thins every other output.
    for (int i = 0; i < 12; ++i) assert(!isThinnedOutUpload(noisyData, i));
    uploadIntervalSeconds = 300;
    int sent = 0;
    for (int i = 0; i < 12; ++i) {
        const bool firstOfInterval = i == 0 || noisy.polls[i].t / 300 != noisy.polls[i - 1].t / 300;
        assert(isThinnedOutUpload(noisyData, i) == !firstOfInterval);
        sent += !isThinnedOutUpload(noisyData, i);
    }
    assert(sent == 3);
    // An empty slot does not count as a reading sent in its interval.
    const auto firstKept = noisy.polls[2];
    assert(noisy.polls[2].t / 300 == noisy.polls[3].t / 300 && isThinnedOutUpload(noisyData, 3));
    noisy.polls[2].g = 0;
    assert(!isThinnedOutUpload(noisyData, 3));
    noisy.polls[2].t = 0;
    assert(!isThinnedOutUpload(noisyData, 3));
    noisy.polls[2] = firstKept;
    uploadIntervalSeconds = 0;

    remove(filename);
    puts("Owner backfill, persisted mirror, representation-safe trend, final V1/V3 export and calibration checks passed");
}
'''
    with tempfile.TemporaryDirectory(prefix="resolved-glucose-") as directory:
        source = Path(directory) / "test.cpp"
        binary = Path(directory) / "test"
        source.write_text(code)
        subprocess.run(shlex.split(os.environ.get("CXX", "c++")) + [
            "-std=c++20", "-pthread", str(source), "-o", str(binary),
        ], check=True)
        subprocess.run([str(binary)], cwd=directory, check=True)


if __name__ == "__main__":
    main()
