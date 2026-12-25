#!/usr/bin/env python3
"""Run production Clone calibration and journal delivery over an in-memory wire."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def between(path, start, end):
    text = (ROOT / path).read_text()
    offset = text.index(start)
    return text[offset:text.index(end, offset)]


def main():
    sender = between('Common/src/main/cpp/net/sendcommands.cpp',
                     'int Connect::pushMirrorCalibrationProfile(', 'bool Connect::sendBlueWatch(')
    receiver = between('Common/src/main/cpp/net/getcommand.cpp',
                       'static bool sendMirrorCalibrationProfile(', 'static std::string collectFileOncePayload(')
    code = r'''
#include <cassert>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <vector>
#include "net/MirrorCalibrationExchange.hpp"
#include "net/CloneAcknowledgedDelivery.hpp"
using senddata_t = uint8_t;
using crypt_t = int;
constexpr uint16_t saskfile = 15;
struct askfile { uint16_t com, namelen; uint32_t off, len; char name[]; };
struct dataonly { int32_t len; uint8_t data[]; };
template<int alignment> int aligner(int n) { return (n + alignment - 1) & ~(alignment - 1); }
template<int alignment, class T> struct ardeleter {
    void operator()(T *p) const { ::operator delete[](p, std::align_val_t(alignment)); }
};
struct FrameDelete { void operator()(dataonly *p) const { ::operator delete(p); } };
using dataonlyptr = std::unique_ptr<dataonly, FrameDelete>;
std::string receiverProfile, replacement, imported, importedId;
std::string javaExportCalibrationProfile(const char *) { return receiverProfile; }
void javaImportMirrorCalibrationProfile(const char *id, const char *json) {
    importedId = id; imported = json;
}
struct TestClock {
    using time_point = std::chrono::steady_clock::time_point;
    inline static time_point time{};
    static time_point now() { return time; }
};
struct Connect {
    CloneAcknowledgedDelivery<64, 16 * 1024, 15 * 60, TestClock> cloneCalibrationProfiles;
    CloneSessionCooldown<256, TestClock> cloneCalibrationPulls;
    CloneAcknowledgedDelivery<1, static_cast<size_t>(INT32_MAX)> cloneJournalSnapshot;
    std::vector<std::pair<std::string, std::string>> writes;
    bool resetDuringWrite = false, reconnectDuringWrite = false;
    bool resetDuringRead = false;
    void resetCloneDeliveryCaches() {
        cloneCalibrationProfiles.reset();
        cloneCalibrationPulls.reset();
        cloneJournalSnapshot.reset();
    }
    int pushCloneJournalSnapshot(crypt_t *, std::string_view);
    bool ice = true, failApply = false, failPush = false;
    std::string applied;
    std::vector<uint8_t> wire;
    int requests = 0;
    bool oldPeer = false, failWrite = false, failRead = false;
    bool retireDuringRead = false, reconnectDuringRead = false;
    bool disconnectDuringProbe = false, connected = true;
    std::atomic_bool receiverCommandsEnabled{true};
    std::mutex receiverCommandsMutex;
    uint64_t generation = 1;
    uint64_t senderConnectionGeneration() const { return generation; }
    bool isConnectedSender() const { return connected; }
    bool isICE() const { return ice; }
    int pushMirrorCalibrationProfile(crypt_t *, std::string_view, std::string_view);
    bool senddata(crypt_t *, int offset, const senddata_t *data,
                  int bytes, std::string_view path) {
        assert(offset == 0 && (isMirrorCalibrationProfilePath(path) || path == "mirror/journal.json"));
        if (resetDuringWrite) resetCloneDeliveryCaches();
        if (reconnectDuringWrite) ++generation;
        writes.emplace_back(path, std::string(reinterpret_cast<const char *>(data), bytes));
        if (failPush) return false;
        if (!failApply) applied = writes.back().second;
        return true;
    }
    int pullMirrorCalibrationProfile(crypt_t *, std::string_view, bool = true);
    bool s_noacksendcommand(crypt_t *, const uint8_t *, int);
    bool r_noacksendcommand(crypt_t *, const uint8_t *frame, int bytes) {
        wire.assign(frame, frame + bytes); return true;
    }
    dataonlyptr receivedataonly_s(crypt_t *, int length) {
        if (failRead) return dataonlyptr(nullptr);
        if (length == 0 && disconnectDuringProbe) connected = false;
        if (length > 0 && resetDuringRead) resetCloneDeliveryCaches();
        if (length > 0 && retireDuringRead) receiverCommandsEnabled.store(false);
        if (length > 0 && reconnectDuringRead) ++generation;
        assert(wire.size() == static_cast<size_t>(aligner<4>(sizeof(dataonly) + length)));
        auto *frame = static_cast<dataonly *>(::operator new(wire.size()));
        memcpy(frame, wire.data(), wire.size());
        return dataonlyptr(frame);
    }
};
'''
    code += receiver + sender + r'''
bool Connect::s_noacksendcommand(crypt_t *pass, const uint8_t *command, int bytes) {
    if (failWrite) return false;
    ++requests;
    auto *ask = reinterpret_cast<const askfile *>(command);
    assert(ask->com == saskfile && ask->off == 0);
    assert(bytes == aligner<4>(sizeof(askfile) + ask->namelen));
    assert(ask->name[ask->namelen - 1] == 0);
    if (oldPeer) {
        wire.assign(aligner<4>(sizeof(dataonly) + ask->len), 0);
        return true;
    }
    if (requests == 2 && !replacement.empty()) receiverProfile = replacement;
    return sendMirrorCalibrationProfile(this, pass, ask->name, ask->off, ask->len);
}
int main() {
    const std::string id = "SIBI:0683013AQT9";
    const std::string path = "mirror/calibration/" + id + ".json";
    receiverProfile = R"({"revision":20,"calibrations":[{"userValue":7}]})";
    Connect con;
    assert(con.pullMirrorCalibrationProfile(nullptr, id) == 1);
    assert(con.requests == 2 && importedId == id && imported == receiverProfile);

    imported.clear();
    Connect old; old.oldPeer = true;
    assert(old.pullMirrorCalibrationProfile(nullptr, id) == 2);
    assert(old.requests == 1 && imported.empty());

    Connect failed; failed.failWrite = true;
    assert(failed.pullMirrorCalibrationProfile(nullptr, id) == 0);
    failed.failWrite = false; failed.failRead = true;
    assert(failed.pullMirrorCalibrationProfile(nullptr, id) == 0);
    failed.failRead = false;
    assert(failed.pullMirrorCalibrationProfile(nullptr, id) == 1);

    imported.clear();
    Connect retired; retired.retireDuringRead = true;
    assert(retired.pullMirrorCalibrationProfile(nullptr, id) == 2);
    assert(imported.empty());
    Connect reconnected; reconnected.reconnectDuringRead = true;
    assert(reconnected.pullMirrorCalibrationProfile(nullptr, id) == 2);
    assert(imported.empty());

    imported.clear();
    receiverProfile = R"({"revision":20,"calibrations":[]})";
    replacement = R"({"revision":21,"calibrations":[{"userValue":8}]})";
    Connect grows;
    assert(grows.pullMirrorCalibrationProfile(nullptr, id) == 2);
    assert(imported.empty()); // never import a truncated, concurrently edited profile
    replacement.clear();
    assert(grows.pullMirrorCalibrationProfile(nullptr, id) == 1);
    assert(imported == receiverProfile);

    imported.clear();
    receiverProfile = std::string(mirrorCalibrationMaximumBytes + 1, 'x');
    Connect huge;
    assert(huge.pullMirrorCalibrationProfile(nullptr, id) == 2);
    assert(huge.requests == 1 && imported.empty());
    Connect invalid;
    assert(invalid.pullMirrorCalibrationProfile(nullptr, "../other") == 2);
    assert(invalid.requests == 0);
    assert(!sendMirrorCalibrationProfile(&invalid, nullptr, path, 1, 0));
    assert(!sendMirrorCalibrationProfile(&invalid, nullptr, path, 0, mirrorCalibrationMaximumBytes + 1));

    assert(isMirrorCalibrationProfilePath(path));
    assert(!isMirrorCalibrationProfilePath("mirror/calibration/.json"));
    assert(!isMirrorCalibrationProfilePath("mirror/calibration/../outside.json"));
    assert(!isMirrorCalibrationProfilePath("mirror/calibration/..json"));
    assert(mirrorCalibrationResponseLength(100, 0, 0) == 100);
    assert(mirrorCalibrationResponseLength(100, 0, 99) == -1);
    assert(mirrorCalibrationResponseLength(100, 0, 120) == 100);

    // GlucyScope / older peers still use the same path and fileOnce bytes,
    // answer no profile to the pull, and benefit without a peer upgrade.
    const std::string original = R"({"revision":20,"calibrations":[{"userValue":7}]})";
    const std::string edit = R"({"revision":20,"calibrations":[{"userValue":8}]})";
    const std::string deletion = R"({"revision":21,"calibrations":[]})";
    assert(original.size() == edit.size());
    assert(old.pushMirrorCalibrationProfile(nullptr, path, original) == 1);
    assert(old.pushMirrorCalibrationProfile(nullptr, path, original) == 2);
    assert(old.writes.size() == 1 && old.writes.back().first == path && old.applied == original);
    // Repeated pull probes against an older peer stay within the session cooldown.
    assert(old.pullMirrorCalibrationProfile(nullptr, id) == 2 && old.requests == 1);
    TestClock::time += std::chrono::seconds(mirrorCalibrationActivePullSeconds);
    assert(old.pullMirrorCalibrationProfile(nullptr, id) == 2 && old.requests == 2);
    assert(old.pushMirrorCalibrationProfile(nullptr, path, edit) == 1);
    assert(old.applied == edit);
    assert(old.pushMirrorCalibrationProfile(nullptr, path, deletion) == 1);
    assert(old.applied == deletion);
    ++old.generation;
    assert(old.pushMirrorCalibrationProfile(nullptr, path, deletion) == 1);
    assert(old.pullMirrorCalibrationProfile(nullptr, id) == 2 && old.requests == 3);
    old.resetCloneDeliveryCaches();
    assert(old.pushMirrorCalibrationProfile(nullptr, path, deletion) == 1);
    assert(old.pushMirrorCalibrationProfile(nullptr, path, deletion) == 2);
    assert(old.pullMirrorCalibrationProfile(nullptr, id) == 2 && old.requests == 4);

    // An ACK can occur even if the importer could not apply the JSON. Retry
    // on the next ordinary sync at/after the bounded refresh time.
    Connect transportOnly;
    transportOnly.failApply = true;
    assert(transportOnly.pushMirrorCalibrationProfile(nullptr, path, deletion) == 1);
    assert(transportOnly.applied.empty());
    transportOnly.failApply = false;
    TestClock::time += std::chrono::seconds(899);
    assert(transportOnly.pushMirrorCalibrationProfile(nullptr, path, deletion) == 2);
    TestClock::time += std::chrono::seconds(1);
    assert(transportOnly.pushMirrorCalibrationProfile(nullptr, path, deletion) == 1);
    assert(transportOnly.applied == deletion);
    transportOnly.failPush = true;
    assert(transportOnly.pushMirrorCalibrationProfile(nullptr, path, edit) == 0);
    transportOnly.failPush = false;
    // Do not suppress the old payload after a changed write partly failed.
    assert(transportOnly.pushMirrorCalibrationProfile(nullptr, path, deletion) == 1);

    // A cached outbound profile must not prevent a new remote import,
    // including profiles from peers predating the revision field.
    Connect both;
    assert(both.pushMirrorCalibrationProfile(nullptr, path, original) == 1);
    assert(both.pushMirrorCalibrationProfile(nullptr, path, original) == 2);
    receiverProfile = R"({"calibrations":[{"timestamp":5,"userValue":8}]})";
    assert(both.pullMirrorCalibrationProfile(nullptr, id) == 1);
    assert(both.requests == 2 && imported == receiverProfile);
    // Active sensor pulls stay throttled within their cooldown, then re-pull.
    receiverProfile = deletion;
    TestClock::time += std::chrono::seconds(mirrorCalibrationActivePullSeconds - 1);
    assert(both.pullMirrorCalibrationProfile(nullptr, id) == 2 && both.requests == 2);
    TestClock::time += std::chrono::seconds(1);
    assert(both.pullMirrorCalibrationProfile(nullptr, id) == 1 && both.requests == 4 && imported == deletion);

    // Retired sensor pulls use the longer 15-minute session cooldown, while
    // re-activating or reconnecting/resetting pulls immediately.
    Connect retiredPull;
    receiverProfile = original;
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && retiredPull.requests == 2);
    TestClock::time += std::chrono::seconds(mirrorCalibrationActivePullSeconds);
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 2 && retiredPull.requests == 2);
    TestClock::time += std::chrono::seconds(mirrorCalibrationRetiredPullSeconds - mirrorCalibrationActivePullSeconds - 1);
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 2 && retiredPull.requests == 2);
    TestClock::time += std::chrono::seconds(1);
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && retiredPull.requests == 4);
    // A sensor that becomes active again honors the shorter active cooldown.
    TestClock::time += std::chrono::seconds(mirrorCalibrationActivePullSeconds);
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, true) == 1 && retiredPull.requests == 6);
    // Cache reset during an in-flight pull must not suppress the next pull.
    retiredPull.resetCloneDeliveryCaches();
    retiredPull.resetDuringRead = true;
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && retiredPull.requests == 8);
    retiredPull.resetDuringRead = false;
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && retiredPull.requests == 10);
    // Reconnect clears the retired pull cooldown immediately.
    ++retiredPull.generation;
    assert(retiredPull.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && retiredPull.requests == 12);
    // Disconnecting during a size-0 probe must not cache the probe.
    Connect droppedProbe;
    droppedProbe.oldPeer = true;
    droppedProbe.disconnectDuringProbe = true;
    assert(droppedProbe.pullMirrorCalibrationProfile(nullptr, id, false) == 2 && droppedProbe.requests == 1);
    droppedProbe.disconnectDuringProbe = false;
    droppedProbe.connected = true;
    assert(droppedProbe.pullMirrorCalibrationProfile(nullptr, id, false) == 2 && droppedProbe.requests == 2);

    Connect journal;
    assert(journal.pushCloneJournalSnapshot(nullptr, original) == 1);
    assert(journal.pushCloneJournalSnapshot(nullptr, original) == 2);
    assert(journal.writes.size() == 1 && journal.writes.back().first == "mirror/journal.json");
    journal.failPush = true;
    assert(journal.pushCloneJournalSnapshot(nullptr, edit) == 0);
    journal.failPush = false;
    assert(journal.pushCloneJournalSnapshot(nullptr, edit) == 1);
    ++journal.generation; // Peer restart increments the logical sender generation.
    assert(journal.pushCloneJournalSnapshot(nullptr, edit) == 1);
    assert(journal.pushCloneJournalSnapshot(nullptr, edit) == 2);
    journal.resetCloneDeliveryCaches(); // Explicit resync on the same connection.
    assert(journal.pushCloneJournalSnapshot(nullptr, edit) == 1);
    journal.reconnectDuringWrite = true;
    assert(journal.pushCloneJournalSnapshot(nullptr, deletion) == 1);
    journal.reconnectDuringWrite = false;
    assert(journal.pushCloneJournalSnapshot(nullptr, deletion) == 1);
    journal.resetDuringWrite = true;
    assert(journal.pushCloneJournalSnapshot(nullptr, original) == 1);
    journal.resetDuringWrite = false;
    assert(journal.pushCloneJournalSnapshot(nullptr, original) == 1);
    Connect differentPeer; // Never reuse a previous host-slot cache.
    assert(differentPeer.pushCloneJournalSnapshot(nullptr, original) == 1);

    Connect tcp; tcp.ice = false;
    assert(tcp.pushMirrorCalibrationProfile(nullptr, path, original) == 1);
    assert(tcp.pushMirrorCalibrationProfile(nullptr, path, original) == 1);
    assert(tcp.writes.size() == 2);
    receiverProfile = original;
    assert(tcp.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && tcp.requests == 2);
    assert(tcp.pullMirrorCalibrationProfile(nullptr, id, false) == 1 && tcp.requests == 4);
}
'''
    with tempfile.TemporaryDirectory(prefix='mirror-calibration-return-') as tmp:
        path = Path(tmp)
        (path / 'test.cpp').write_text(code)
        subprocess.run(['c++', '-std=c++20', '-I', str(ROOT / 'Common/src/main/cpp'),
                        str(path / 'test.cpp'), '-o', str(path / 'test')], check=True)
        subprocess.run([str(path / 'test')], check=True)
    print('Mirror calibration and journal delivery tests passed')


if __name__ == '__main__':
    main()
