#!/usr/bin/env python3
"""Exercise production sender/JNI bodies with transport and native-index stubs."""
import argparse
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-ref', help='Run against a git revision as a negative control')
    args = parser.parse_args()

    def source(path):
        if args.source_ref:
            return subprocess.check_output(['git', 'show', f'{args.source_ref}:{path}'], cwd=ROOT, text=True)
        return (ROOT / path).read_text()

    sender = source('Common/src/main/cpp/sensoren.hpp')
    sender = sender[sender.index('  int sendCalibrates('):sender.index('  int update(', sender.index('  int sendCalibrates('))]
    backup_hpp = source('Common/src/main/cpp/datbackup.hpp')
    doupdates = backup_hpp[backup_hpp.index('  void doupdates('):backup_hpp.index('  void lockwait(', backup_hpp.index('  void doupdates('))]
    request = source('Common/src/main/cpp/calibrate/java.cpp')
    request = request[request.index('extern "C" JNIEXPORT void JNICALL fromjava(requestMirrorCalibrationSync)'):]
    code = r'''
#include <algorithm>
#include <cassert>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <functional>
#include <limits>
#include <mutex>
#include <string>
#include <utility>
#include <vector>
#define LOGGER(...) ((void)0)
using senddata_t = unsigned char;
using crypt_t = int;
std::mutex caliMutex;
std::vector<std::string> roomIds;
std::vector<std::string> javaMirrorCalibrationSensorIds() { return roomIds; }
std::string unexportableId;
std::string javaExportCalibrationProfile(const char *id) {
    return id == unexportableId ? std::string{} : std::string("profile:") + id;
}
struct Connect {
    std::vector<std::string> paths;
    std::vector<std::string> pulled;
    std::vector<std::pair<std::string, bool>> pulledWithActivity;
    bool fail = false, skipCachedPush = false, failPull = false;
    std::function<void()> onPull;
    int pullMirrorCalibrationProfile(crypt_t *, std::string_view id, bool active = true) {
        pulled.emplace_back(id);
        pulledWithActivity.emplace_back(std::string(id), active);
        if (onPull) {
            auto cb = std::move(onPull);
            onPull = nullptr;
            cb();
        }
        return failPull ? 0 : 1;
    }
    int pushMirrorCalibrationProfile(crypt_t *pass, const std::string &path, const std::string &json) {
        if (skipCachedPush) return 2;
        return senddata(pass, 0, reinterpret_cast<const senddata_t *>(json.data()), json.size(), path);
    }
    bool senddata(crypt_t *, int, const senddata_t *, int, const std::string &path) {
        if (fail) return false;
        paths.push_back(path);
        return true;
    }
};
struct SensorGlucoseData {
    bool fail = false;
    bool err = false;
    uint32_t maxTime = 0;
    std::vector<int> *updatedSlots = nullptr;
    int updateCali(crypt_t *, Connect *, int, int sindex) {
        if (updatedSlots) updatedSlots->push_back(sindex);
        return fail ? 0 : 2;
    }
    bool error() const { return err; }
    uint32_t getmaxtime(bool = true) const { return maxTime; }
};
struct Sensor {
    std::string id;
    uint8_t finished = 0;
    uint32_t maxTime = std::numeric_limits<uint32_t>::max();
    bool hole = false;
    uint32_t recordMaxTime = 0;
    // Simulates self-healed sensors.dat slot where only name[0] was zeroed
    // while trailing bytes from the previous serial remain intact.
    bool clearedWithStaleTail = false;
    bool transientLoadFailure = false;
    char rawName[17]{};
    void initName() {
        std::memset(rawName, 0, sizeof(rawName));
        if (clearedWithStaleTail) {
            std::string full = id.starts_with("X-") ? id : ("E007-" + id);
            std::strncpy(rawName, full.c_str(), 16);
            rawName[0] = '\0';
        } else if (!hole) {
            std::string full = id.starts_with("X-") ? id : ("E007-" + id);
            std::strncpy(rawName, full.c_str(), 16);
        }
    }
    const char *shortsensorname_chars() const {
        if (rawName[0] == 'X' && rawName[1] == '-') return rawName;
        return rawName + 5;
    }
    uint32_t maxtime() const { return maxTime; }
};
struct Sensoren {
    std::vector<Sensor> native;
    SensorGlucoseData data;
    std::vector<int> nativeCaliUpdates;
    int last() { return static_cast<int>(native.size()) - 1; }
    void prepareNames() {
        for (auto &s : native) s.initName();
    }
    bool populatedSensorSlot(int index) const {
        return index >= 0 && index < static_cast<int>(native.size()) && native[index].rawName[0] != '\0';
    }
    SensorGlucoseData *getSensorData(int index) {
        if (index < 0 || index > last() || native[index].hole || native[index].clearedWithStaleTail) return nullptr;
        if (native[index].transientLoadFailure) {
            native[index].transientLoadFailure = false;
            return nullptr;
        }
        data.maxTime = native[index].recordMaxTime;
        data.updatedSlots = &nativeCaliUpdates;
        return &data;
    }
    Sensor *getsensor(int index) { return &native.at(index); }
    int sensorindex(const std::string &id) {
        for (int i = 0; i <= last(); ++i) if (populatedSensorSlot(i) && id == "FULL-" + native[i].id) return i;
        return -1;
    }
    int sensorindexshort(const std::string &id) {
        for (int i = 0; i <= last(); ++i) if (populatedSensorSlot(i) && id == native[i].id) return i;
        return -1;
    }
    void alignMirrorRemoteBase(SensorGlucoseData *, int) {}
'''
    code += sender + r'''
};
#define JNIEXPORT
#define JNICALL
#define fromjava(name) name
using jclass = void *;
using jstring = const char *;
struct JNIEnv {
    const char *GetStringUTFChars(jstring id, void *) { return id; }
    void ReleaseStringUTFChars(jstring, const char *) {}
};
struct Index {
    int found = -1;
    int sensorindexshort(const char *) { return found; }
    int sensorindex(const char *) { return found; }
};
Index *sensors = nullptr;
int wakes = 0, marked = -1;
void setCalibrates(uint16_t index) { marked = index; }
void wakeupall() { ++wakes; }
struct FakeRenderConnect {
    std::vector<uint16_t> renders;
    void sendrender(crypt_t *, uint16_t type) { renders.push_back(type); }
};
struct condvar_t {
    std::vector<uintptr_t> wakes;
    void wakebackup(uintptr_t kind) { wakes.push_back(kind); }
};
struct updateone {
    std::vector<std::string> calls;
    FakeRenderConnect con;
    FakeRenderConnect *getConnect() { return &con; }
    crypt_t *getcrypt() { return nullptr; }
    int updatenums() { calls.emplace_back("updatenums"); return 1; }
    int updatestreamu() { calls.emplace_back("updatestreamu"); return 1; }
    int updatescansu() { calls.emplace_back("updatescansu"); return 1; }
    int update() { calls.emplace_back("update"); return 1; }
};
struct FakeUpdateData {
    updateone tosend[1];
};
struct BackupHarness {
    static constexpr uintptr_t wakestream = 1;
    static constexpr uintptr_t wakescan = 2;
    static constexpr uintptr_t wakenums = 4;
    static constexpr uintptr_t wakeall = 8;
    static constexpr uintptr_t wakereconnect = 16;
    static constexpr uintptr_t wakerecovery = 64;
    FakeUpdateData data;
    FakeUpdateData *getupdatedata() { return &data; }
    int updateproc(condvar_t *, uintptr_t cond, updateone &shost, int (updateone::*proc)()) {
        return cond ? (shost.*proc)() : 2;
    }
    int processCloneRecoveryAction(int) { return 0; }
'''
    code += doupdates + r'''
};
'''
    code += request + r'''
int main() {
    Sensoren store;
    Connect con;
    uint16_t cursor = 0;
    roomIds = {"AA:BB:CC:DD:EE:FF"};
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.paths == std::vector<std::string>{"mirror/calibration/AA:BB:CC:DD:EE:FF.json"});
    assert(con.pulled == std::vector<std::string>{"AA:BB:CC:DD:EE:FF"});
    assert(cursor == 0); // no -1 wrapping when the native index is empty

    store.native = {{"OLD"}, {"LATEST"}};
    store.prepareNames();
    con.paths.clear();
    cursor = 1;
    roomIds = {"DELETED", "LATEST"};
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.paths == (std::vector<std::string>{"mirror/calibration/DELETED.json", "mirror/calibration/LATEST.json", "mirror/calibration/OLD.json"}));
    assert(cursor == 1);

    con.paths.clear();
    roomIds = {"FULL-LATEST"};
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.paths == (std::vector<std::string>{"mirror/calibration/FULL-LATEST.json", "mirror/calibration/OLD.json"}));

    con.paths.clear();
    roomIds.clear();
    cursor = 0;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.paths == (std::vector<std::string>{"mirror/calibration/OLD.json", "mirror/calibration/LATEST.json"}));
    assert(cursor == 1); // legacy native profiles remain supported

    con.fail = true;
    cursor = 0;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) == 0);
    assert(cursor == 0); // retries must still include earlier native profiles
    con.fail = false;
    con.paths.clear();
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.paths.size() == 2);

    con.paths.clear();
    con.pulled.clear();
    roomIds.clear();
    cursor = 1;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.pulled == (std::vector<std::string>{"OLD", "LATEST"}));

    con.paths.clear();
    con.pulled.clear();
    con.skipCachedPush = true;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) == 2);
    assert(con.paths.empty());
    assert(con.pulled == (std::vector<std::string>{"OLD", "LATEST"}));
    con.failPull = true;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) == 0);
    con.skipCachedPush = false;
    con.failPull = false;
    con.pulled.clear();
    unexportableId = "OLD";
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.paths == std::vector<std::string>{"mirror/calibration/LATEST.json"});
    assert(con.pulled == (std::vector<std::string>{"OLD", "LATEST"}));

    con.paths.clear();
    store.native.clear();
    roomIds = {"../escape", "nested/id", "..", "bad\\id"};
    cursor = 9;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) == 2);
    assert(con.paths.empty());

    // Activity classification for pull throttling: active native, long-wear
    // native past the 14.5-day roster default, and Room-only sensors stay
    // active; finished or expired native sensors are retired; hole slots do
    // not abort the calibration pass.
    const uint32_t now = static_cast<uint32_t>(time(nullptr));
    unexportableId.clear();
    store.native = {
        {"FINISHED", 1, now + 3600, false, now + 3600},
        {"EXPIRED", 0, now - 3600, false, now - 60},
        {"LONGWEAR", 0, now - 3600, false, now + 3600},
        {"ACTIVE", 0, now + 3600, false, now + 3600},
        {"", 0, 0, true, 0},
    };
    store.prepareNames();
    roomIds = {"ROOM-ONLY"};
    con.paths.clear();
    con.pulled.clear();
    con.pulledWithActivity.clear();
    cursor = 0;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.pulledWithActivity == (std::vector<std::pair<std::string, bool>>{
        {"ROOM-ONLY", true},
        {"FINISHED", false},
        {"EXPIRED", false},
        {"LONGWEAR", true},
        {"ACTIVE", true},
    }));

    // P1: A one-shot null load failure on a populated non-last slot must not
    // advance startSendCalibrate past it, while later slots still run and the
    // next wake revisits the failed slot without another calibration edit.
    store.native = {
        {"SLOT0", 0, now + 3600, false, now + 3600, false, true},
        {"SLOT1", 0, now + 3600, false, now + 3600, false, false},
    };
    store.prepareNames();
    store.nativeCaliUpdates.clear();
    roomIds.clear();
    con.paths.clear();
    con.pulled.clear();
    cursor = 0;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(store.nativeCaliUpdates == std::vector<int>{1});
    assert(cursor == 0); // retained earliest failed populated slot
    store.nativeCaliUpdates.clear();
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(store.nativeCaliUpdates == (std::vector<int>{0, 1}));
    assert(cursor == 1); // advanced once slot 0 succeeded

    // P2: Cleared middle slots whose name[0] == '\0' still have nonzero
    // trailing bytes (e.g. from E007-STALE or X-22222G3B78) must not leak
    // stale or truncated serials into return discovery, while independently
    // supplied Room IDs remain untouched.
    store.native = {
        {"KEEP0", 0, now + 3600, false, now + 3600, false, false},
        {"STALE12345", 0, now + 3600, false, now + 3600, true, false},
        {"X-22222G3B78", 0, now + 3600, false, now + 3600, true, false},
        {"KEEP3", 0, now + 3600, false, now + 3600, false, false},
    };
    store.prepareNames();
    roomIds = {"ROOM-INDEP"};
    con.paths.clear();
    con.pulled.clear();
    cursor = 0;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(con.pulled == (std::vector<std::string>{"ROOM-INDEP", "KEEP0", "KEEP3"}));
    assert(cursor == 3); // cleared holes do not pin the cursor

    // P2 (roster growth during profile exchange): two sensors appended while a
    // profile pull is in flight must not be skipped by advancing past lastsens.
    store.native = {
        {"BASE0", 0, now + 3600, false, now + 3600, false, false},
    };
    store.prepareNames();
    store.nativeCaliUpdates.clear();
    roomIds.clear();
    con.paths.clear();
    con.pulled.clear();
    con.onPull = [&]() {
        store.native.push_back({"ADDED1", 0, now + 3600, false, now + 3600, false, false});
        store.native.push_back({"ADDED2", 0, now + 3600, false, now + 3600, false, false});
        store.prepareNames();
    };
    cursor = 0;
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(store.nativeCaliUpdates == std::vector<int>{0});
    assert(cursor == 0); // capped at visited lastsens (0), not grown last() (2)
    store.nativeCaliUpdates.clear();
    assert(store.sendCalibrates(nullptr, &con, 0, cursor) & 1);
    assert(store.nativeCaliUpdates == (std::vector<int>{0, 1, 2}));
    assert(cursor == 2);

    JNIEnv env;
    requestMirrorCalibrationSync(&env, nullptr, "ROOM-ONLY");
    assert(wakes == 1 && marked == -1);
    Index index;
    sensors = &index;
    requestMirrorCalibrationSync(&env, nullptr, "ROOM-ONLY");
    assert(wakes == 2 && marked == -1);
    index.found = 3;
    requestMirrorCalibrationSync(&env, nullptr, "NATIVE");
    assert(wakes == 3 && marked == 3);
    requestMirrorCalibrationSync(&env, nullptr, nullptr);
    assert(wakes == 3);

    // Combined wakes must deliver live glucose before numbers/calibrations and
    // must not run a duplicate updatenums()/sendCalibrate() ahead of wakeall.
    BackupHarness harness;
    condvar_t cv;
    harness.doupdates(BackupHarness::wakenums | BackupHarness::wakeall, 0, &cv);
    assert(harness.data.tosend[0].calls == std::vector<std::string>{"update"});
    assert(harness.data.tosend[0].con.renders == std::vector<uint16_t>{BackupHarness::wakeall});

    harness.data.tosend[0].calls.clear();
    harness.data.tosend[0].con.renders.clear();
    harness.doupdates(BackupHarness::wakenums | BackupHarness::wakestream | BackupHarness::wakescan, 0, &cv);
    assert(harness.data.tosend[0].calls == (std::vector<std::string>{"updatestreamu", "updatescansu", "updatenums"}));
    assert(harness.data.tosend[0].con.renders == std::vector<uint16_t>{
        BackupHarness::wakestream | BackupHarness::wakescan | BackupHarness::wakenums});

    harness.data.tosend[0].calls.clear();
    harness.data.tosend[0].con.renders.clear();
    harness.doupdates(BackupHarness::wakenums, 0, &cv);
    assert(harness.data.tosend[0].calls == std::vector<std::string>{"updatenums"});
    assert(harness.data.tosend[0].con.renders == std::vector<uint16_t>{BackupHarness::wakenums});
}
'''
    with tempfile.TemporaryDirectory(prefix='mirror-calibration-test-') as tmp:
        path = Path(tmp)
        (path / 'test.cpp').write_text(code)
        subprocess.run(['c++', '-std=c++20', str(path / 'test.cpp'), '-o', str(path / 'test')], check=True)
        subprocess.run([str(path / 'test')], check=True)
    print('Mirror calibration native transfer tests passed')


if __name__ == '__main__':
    main()
