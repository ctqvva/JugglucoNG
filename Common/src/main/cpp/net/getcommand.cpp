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
/*      Fri Jan 27 12:38:18 CET 2023                                                 */


#include <sys/types.h>
#include <sys/socket.h>
#include <algorithm>
#include <limits>
#include <string.h>
#include <string>
#include <string_view>
#include <unistd.h>
#include <vector>
#include "comtypes.hpp"
#include "receive.hpp"
#include "passhost.hpp"
#include "makerandom.hpp"
#include "crypt.h"
#include "netstuff.hpp"
#include "datbackup.hpp"
#include "aligner.hpp"
#include "mirrorerror.h"

#define lerrortag(...) lerror("getcommands: " __VA_ARGS__)
#define LOGGERTAG(...) LOGGER("getcommands: " __VA_ARGS__)
#define LOGARTAG(...) LOGAR("getcommands: " __VA_ARGS__)
#define LOGSTRINGTAG(...) LOGSTRING("getcommands: " __VA_ARGS__)
#define flerrortag(...) flerror("getcommands: " __VA_ARGS__)

extern Backup *backup;
extern void        processglucosevalue(int sendindex,int newstart=-1);
extern void javaMirrorSyncSensor(const char *serial, bool forceFull, int cloneTransport,
                                 const char *cloneConnectionIdentity);
extern void javaMirrorSyncRecentSensor(const char *serial, int64_t anchorTimeMs,
                                       int cloneTransport,
                                       const char *cloneConnectionIdentity);
extern void javaMirrorSyncSensorWindow(const char *serial, int64_t startTimeMs,
                                       int cloneTransport,
                                       const char *cloneConnectionIdentity);
extern void javaMirrorReconcilePrimarySensor(const char *serial);
extern void javaImportMirrorCalibrationProfile(const char *serial, const char *json);
extern void javaImportCloneIobSnapshot(const char *json);
extern void javaImportCloneJournalSnapshot(const char *json, int transportCode);
extern bool javaReceiveCloneRecoveryRequest(const uint8_t *bytes, size_t size);
extern bool javaReadCloneRecoveryPullFile(const char *jobId, bool packageChunk, int64_t offset,
                                         int maximumBytes, std::vector<uint8_t> &out);
extern bool javaCloneRecoveryBridgeReady();
extern std::vector<uint8_t> javaExportCloneRecoveryCapabilities();
extern std::vector<uint8_t> javaExportCloneRecoveryStatus(const char *jobId);
extern bool javaReceiveCloneRecoveryManifest(const uint8_t *bytes, size_t size);
extern bool javaReceiveCloneRecoveryChunk(const char *jobId, int64_t offset,
                                          const uint8_t *bytes, size_t size);
extern bool javaReceiveCloneRecoveryCancel(const uint8_t *bytes, size_t size);
extern bool javaReceiveCloneRecoveryCommit(const uint8_t *bytes, size_t size,
                                           int transportCode);

//getdata filedata("/data/local/tmp/testdir");
getdata filedata;


 bool Connect::sendcrypt(crypt_t *ctx,uint8_t *data,int datalen) {
    constexpr int taglen=16;
    const int alllen=taglen+datalen;
    uint8_t buf[alllen];
    uint8_t *start=buf+taglen;
    size_t wrote= ascon_aead128a_encrypt_update(ctx, start,data ,datalen);
    ascon_aead128a_encrypt_final(ctx, start + wrote, buf, taglen);
    if(r_sendni(buf,sizeof(buf))!=sizeof(buf)) {
        flerrortag("sendcrypt send restartReceiver %d",getReceiverIdent());
        restartReceiver();
        return false;
        }
    return true;
    }

 bool Connect::openfile(crypt_t *ctx,const char *name) {
    int fp=filedata.open(name);
    LOGGERTAG("open(%s)=%d\n",name,fp);
    int16_t sfp=(int16_t)fp;
    int16_t sendfp[2]={sfp,static_cast<int16_t>(((uint16_t)0xFFFF)&(~sfp))};
    if(ctx) {
        if(!sendcrypt(ctx, reinterpret_cast<uint8_t*>(sendfp),sizeof(sendfp)))  {
            filedata.close(fp); 
            LOGGERTAG("openfile restartReceiver %d\n",getReceiverIdent());
            restartReceiver();
            return false;
            }

        }
    else  {
        if(r_sendni(sendfp,sizeof(sendfp))!=sizeof(sendfp)) {
            lerrortag("openfile send +restartReceiver %d\n");
            filedata.close(fp); 
            restartReceiver();
            return false;
            }
        }
    return true;
    }

void    backupbase(string_view basedir) {
    filedata.setpath(basedir);
    }

extern    bool backupnums(const struct numsend* innums);
//cmd han uint32_t uint32_t unsigned byte
//bool savedata(int fp,uint32_t offset, uint32_t len,const unsigned char *data) {

#include "aligner.hpp"
//int alignadd(int was,int bij) { return was+((bij+3)/4)*4; }
/*
int alignadd(int was,int bij) {
//    return was+aligner<4>((unsigned long)bij);
    return was+aligner<4>(bij);
    }
    */
#define addlen(x,y) x+=y
//s/it+=comlen/it=alignadd(it,comlen)/g
extern bool receivelastpos(const lastpos_t *data) ;

static bool savefileonce(const struct fileonce_t *gegs, int cloneTransport,
                         const char *cloneConnectionIdentity);

static std::string mirrorSensorSerial(int sendindex) {
    if(sendindex < 0 || !sensors) {
        return {};
    }
    if(SensorGlucoseData *hist = sensors->getSensorData(sendindex)) {
        if(const auto *serial = hist->shortsensorname(); serial && serial->data()[0]) {
            return serial->data();
        }
    }
    return {};
}

static std::string extractMirrorSensorSerial(std::string_view name) {
    static constexpr std::string_view sensorsPrefix = "sensors/";
    if (name.size() <= sensorsPrefix.size() || name.substr(0, sensorsPrefix.size()) != sensorsPrefix) {
        return {};
    }
    const auto rest = name.substr(sensorsPrefix.size());
    const auto slash = rest.find('/');
    if (slash == std::string_view::npos || slash == 0) {
        return {};
    }
    return std::string(rest.substr(0, slash));
}

static std::string mirrorSensorSerialForPath(std::string_view path, int sendindex) {
    if (std::string serial = extractMirrorSensorSerial(path); !serial.empty()) {
        return serial;
    }
    return mirrorSensorSerial(sendindex);
}

static void mirrorSyncSensorForPath(std::string_view path, int sendindex, bool forceFull,
                                    int cloneTransport,
                                    const char *cloneConnectionIdentity) {
    if (std::string serial = mirrorSensorSerialForPath(path, sendindex); !serial.empty()) {
        javaMirrorSyncSensor(serial.c_str(), forceFull, cloneTransport,
                             cloneConnectionIdentity);
    }
}

static bool mirrorPollHasExportableReading(const SensorGlucoseData *hist,
                                           const ScanData *el,
                                           bool libreLanes) {
    if (!el || el->t == 0) {
        return false;
    }
    if (el->valid()) {
        return true;
    }
    if (libreLanes) {
        return false;
    }
    const uint16_t rawVal = hist->getRawForPoll(el);
    return rawVal > 0 && el->id >= 0 &&
           el->t > 1598911200u && el->t < 2145909600u;
}

static void mirrorSyncRecentSensorForPath(std::string_view path, int sendindex,
                                          int startpos, int cloneTransport,
                                          const char *cloneConnectionIdentity) {
    std::string serial = mirrorSensorSerialForPath(path, sendindex);
    if (serial.empty()) {
        return;
    }
    int64_t anchorTimeMs = 0;
    int64_t earliestUpdatedTimeMs = 0;
    if (sensors && sendindex >= 0) {
        if (SensorGlucoseData *hist = sensors->getSensorData(sendindex)) {
            const std::lock_guard<std::recursive_mutex> reading(
                SensorGlucoseData::pollWriteMutex());
            const bool libreLanes =
                hist->isLibre2() && !hist->isAiDex() && hist->hasLibrePatchInfo();
            const int count = hist->pollcount();
            const ScanData *begin = hist->beginpolls();
            if (begin && count > 0) {
                for (int i = count - 1; i >= 0; --i) {
                    if (!hist->validPollIndex(i)) {
                        continue;
                    }
                    const ScanData *el = begin + i;
                    if (mirrorPollHasExportableReading(hist, el, libreLanes)) {
                        anchorTimeMs = static_cast<int64_t>(el->t) * 1000LL;
                        break;
                    }
                }
                if (startpos >= 0) {
                    const int first = std::max(0, startpos);
                    for (int i = first; i < count; ++i) {
                        if (!hist->validPollIndex(i)) {
                            break;
                        }
                        const ScanData *el = begin + i;
                        if (mirrorPollHasExportableReading(hist, el, libreLanes)) {
                            earliestUpdatedTimeMs = static_cast<int64_t>(el->t) * 1000LL;
                            break;
                        }
                    }
                }
            }
        }
    }
    if (earliestUpdatedTimeMs > 0 &&
        (anchorTimeMs <= 0 || earliestUpdatedTimeMs < anchorTimeMs)) {
        const int64_t windowStartMs =
            earliestUpdatedTimeMs > 60000LL ? earliestUpdatedTimeMs - 60000LL : 0LL;
        javaMirrorSyncSensorWindow(serial.c_str(), windowStartMs, cloneTransport,
                                   cloneConnectionIdentity);
    } else if (anchorTimeMs > 0) {
        javaMirrorSyncRecentSensor(serial.c_str(), anchorTimeMs, cloneTransport,
                                   cloneConnectionIdentity);
    } else {
        javaMirrorSyncSensor(serial.c_str(), false, cloneTransport,
                             cloneConnectionIdentity);
    }
    // A live stream update identifies the sender's current Clone sensor.  The
    // receiver's own global current sensor (for example Nightscout) does not.
    javaMirrorReconcilePrimarySensor(serial.c_str());
}

static std::vector<std::pair<std::string, bool>> pendingMirrorSensorSyncs;

static void queueMirrorSyncSensorForPath(std::string_view path, bool forceFull) {
    std::string serial = extractMirrorSensorSerial(path);
    if (serial.empty()) {
        LOGGER("mirror: no serial in %.64s; nothing queued to mark as Clone\n",
               std::string(path).c_str());
        return;
    }
    LOGGER("mirror: queue Clone mark %s (forceFull=%d) from %.64s\n", serial.c_str(),
           forceFull, std::string(path).c_str());
    for (auto &entry : pendingMirrorSensorSyncs) {
        if (entry.first == serial) {
            entry.second = entry.second || forceFull;
            return;
        }
    }
    pendingMirrorSensorSyncs.emplace_back(std::move(serial), forceFull);
}

static void flushPendingMirrorSensorSyncs(int cloneTransport,
                                          const char *cloneConnectionIdentity) {
    // A sensor that never reaches this flush is never marked as a Clone record,
    // and SensorBluetooth then treats it as a local sensor to dial and guess a
    // vendor for. Say what actually got marked.
    LOGGER("mirror: flushing %zu queued Clone marks\n", pendingMirrorSensorSyncs.size());
    for (const auto &entry : pendingMirrorSensorSyncs) {
        LOGGER("mirror: marking %s as Clone\n", entry.first.c_str());
        javaMirrorSyncSensor(entry.first.c_str(), entry.second, cloneTransport,
                             cloneConnectionIdentity);
    }
    pendingMirrorSensorSyncs.clear();
}

static bool isMirrorSensorInfoPath(std::string_view path) {
    static constexpr std::string_view sensorsPrefix = "sensors/";
    static constexpr std::string_view infoSuffix = "/info.dat";
    return path.size() > (sensorsPrefix.size() + infoSuffix.size()) &&
           path.substr(0, sensorsPrefix.size()) == sensorsPrefix &&
           path.substr(path.size() - infoSuffix.size()) == infoSuffix;
}

static bool isMirrorSensorDataPath(std::string_view path) {
    static constexpr std::string_view sensorsPrefix = "sensors/";
    static constexpr std::string_view pollsSuffix = "/polls.dat";
    static constexpr std::string_view rawPollsSuffix = "/rawpolls.dat";
    static constexpr std::string_view tempPollsSuffix = "/temppolls.dat";
    if (path.size() <= sensorsPrefix.size() ||
        path.substr(0, sensorsPrefix.size()) != sensorsPrefix) {
        return false;
    }
    const bool isPolls =
        path.size() >= pollsSuffix.size() &&
        path.substr(path.size() - pollsSuffix.size()) == pollsSuffix;
    const bool isRawPolls =
        path.size() >= rawPollsSuffix.size() &&
        path.substr(path.size() - rawPollsSuffix.size()) == rawPollsSuffix;
    const bool isTempPolls =
        path.size() >= tempPollsSuffix.size() &&
        path.substr(path.size() - tempPollsSuffix.size()) == tempPollsSuffix;
    return isPolls || isRawPolls || isTempPolls;
}

// A mirrored polls.dat update is a contiguous run of minute slots, so the master also
// serialises the minutes it has no reading for: savepollallIDsonly() fills those with a
// ScanData that carries a timestamp and g==0, and rawpolls.dat with a raw of 0. Written
// through verbatim they replace whatever the follower already had in those slots -- its own
// Bluetooth stream, or an earlier and better range from the same master -- with a dash.
// Issue #166: a master that had dropped to NFC-only scanning wiped hours of the follower's
// live curve every time it scanned.
//
// So a hole never overwrites a reading. Everything else is untouched -- a real value from the
// master still wins over whatever the follower had, which is what keeps corrections
// propagating. The one thing this deliberately stops honouring is a master retracting a value
// it had already sent (prunestream(), which runs once per sensor at first open, normally
// before mirroring is up at all): showing a stale-but-real reading beats blanking a good one.
enum class PollRecordKind { none, scan, raw };

static PollRecordKind mirrorPollRecordKind(std::string_view path) {
    static constexpr std::string_view sensorsPrefix = "sensors/";
    static constexpr std::string_view pollsSuffix = "/polls.dat";
    static constexpr std::string_view rawPollsSuffix = "/rawpolls.dat";
    if (path.size() <= sensorsPrefix.size() ||
        path.substr(0, sensorsPrefix.size()) != sensorsPrefix) {
        return PollRecordKind::none;
    }
    if (path.size() >= rawPollsSuffix.size() &&
        path.substr(path.size() - rawPollsSuffix.size()) == rawPollsSuffix) {
        return PollRecordKind::raw;
    }
    if (path.size() >= pollsSuffix.size() &&
        path.substr(path.size() - pollsSuffix.size()) == pollsSuffix) {
        return PollRecordKind::scan;
    }
    return PollRecordKind::none;
}

// Returns true when merged holds the range to write instead of incoming.
template <typename Rec, typename IsHole>
static bool keepLocalWhereIncomingIsAHole(int fp, uint32_t offset, uint32_t len,
                                          const uint8_t *incoming,
                                          std::vector<uint8_t> &merged, IsHole isHole) {
    if (!len || (offset % sizeof(Rec)) || (len % sizeof(Rec))) {
        return false; // not on a record boundary: nothing safe to reason about
    }
    std::vector<uint8_t> local(len);
    const ssize_t got = ::pread(fp, local.data(), len, offset);
    if (got < static_cast<ssize_t>(sizeof(Rec))) {
        return false; // the follower has nothing stored here yet
    }
    const size_t records = static_cast<size_t>(got) / sizeof(Rec);
    merged.assign(incoming, incoming + len);
    Rec *out = reinterpret_cast<Rec *>(merged.data());
    const Rec *have = reinterpret_cast<const Rec *>(local.data());
    bool kept = false;
    for (size_t i = 0; i < records; ++i) {
        if (isHole(out[i]) && !isHole(have[i])) {
            out[i] = have[i];
            kept = true;
        }
    }
    if (!kept) {
        merged.clear();
    }
    return kept;
}

static bool mergeMirrorPollHoles(std::string_view path, int fp, uint32_t offset, uint32_t len,
                                 const uint8_t *incoming, std::vector<uint8_t> &merged) {
    switch (mirrorPollRecordKind(path)) {
    case PollRecordKind::scan:
        return keepLocalWhereIncomingIsAHole<ScanData>(
            fp, offset, len, incoming, merged,
            [](const ScanData &rec) { return rec.g == 0; });
    case PollRecordKind::raw:
        return keepLocalWhereIncomingIsAHole<RawData>(
            fp, offset, len, incoming, merged,
            [](const RawData &rec) { return rec.raw == 0; });
    case PollRecordKind::none:
        break;
    }
    return false;
}

#include "MirrorCalibrationExchange.hpp"
static constexpr std::string_view mirrorIobSnapshotPath = "mirror/iob.json";
static constexpr std::string_view mirrorJournalSnapshotPath = "mirror/journal.json";
static constexpr std::string_view cloneRecoveryPrefix = "mirror/backfill/";
static constexpr std::string_view cloneRecoveryCapabilityPath =
    "mirror/backfill/capabilities-v1";
static constexpr std::string_view cloneRecoveryJobsPrefix =
    "mirror/backfill/jobs/";
static constexpr size_t cloneRecoveryJobIdLength = 32;
static constexpr uint32_t cloneRecoveryMaximumControlBytes = 256U * 1024U;
static constexpr uint32_t cloneRecoveryMaximumChunkBytes = 256U * 1024U;
static constexpr uint32_t cloneRecoveryMaximumPackageBytes = 512U * 1024U * 1024U;

enum class CloneRecoveryPathKind {
    none,
    invalid,
    capabilities,
    request,
    manifest,
    package,
    status,
    commit,
    cancel,
};

struct ValidatedFileOnce {
    std::string_view path;
    const uint8_t *payload = nullptr;
    size_t payloadBytes = 0;
    size_t structuredBytes = 0;
};

static bool isCloneRecoveryNamespace(std::string_view path) {
    return path.size() >= cloneRecoveryPrefix.size() &&
           path.substr(0, cloneRecoveryPrefix.size()) == cloneRecoveryPrefix;
}

static bool isCloneRecoveryJobId(std::string_view jobId) {
    if (jobId.size() != cloneRecoveryJobIdLength) {
        return false;
    }
    return std::all_of(jobId.begin(), jobId.end(), [](char value) {
        return (value >= '0' && value <= '9') || (value >= 'a' && value <= 'f');
    });
}

static CloneRecoveryPathKind classifyCloneRecoveryPath(std::string_view path) {
    if (!isCloneRecoveryNamespace(path)) {
        return CloneRecoveryPathKind::none;
    }
    if (path == cloneRecoveryCapabilityPath) {
        return CloneRecoveryPathKind::capabilities;
    }
    if (path.size() <= cloneRecoveryJobsPrefix.size() ||
        path.substr(0, cloneRecoveryJobsPrefix.size()) != cloneRecoveryJobsPrefix) {
        return CloneRecoveryPathKind::invalid;
    }
    const std::string_view remainder = path.substr(cloneRecoveryJobsPrefix.size());
    if (remainder.size() <= cloneRecoveryJobIdLength ||
        !isCloneRecoveryJobId(remainder.substr(0, cloneRecoveryJobIdLength)) ||
        remainder[cloneRecoveryJobIdLength] != '/') {
        return CloneRecoveryPathKind::invalid;
    }
    const std::string_view filename = remainder.substr(cloneRecoveryJobIdLength + 1);
    if (filename == "request.json") return CloneRecoveryPathKind::request;
    if (filename == "manifest.json") return CloneRecoveryPathKind::manifest;
    if (filename == "package.jsonl.gz") return CloneRecoveryPathKind::package;
    if (filename == "status.json") return CloneRecoveryPathKind::status;
    if (filename == "commit.json") return CloneRecoveryPathKind::commit;
    if (filename == "cancel.json") return CloneRecoveryPathKind::cancel;
    return CloneRecoveryPathKind::invalid;
}

static std::string cloneRecoveryJobId(std::string_view path) {
    const auto start = cloneRecoveryJobsPrefix.size();
    if (path.size() < start + cloneRecoveryJobIdLength) {
        return {};
    }
    const std::string_view jobId = path.substr(start, cloneRecoveryJobIdLength);
    return isCloneRecoveryJobId(jobId) ? std::string(jobId) : std::string();
}

static bool isAuthenticatedCloneRecovery(const passhost_t *host,
                                         const crypt_t *ctx,
                                         CloneRecoveryPathKind kind) {
    if (kind == CloneRecoveryPathKind::none) {
        return true;
    }
    if (kind == CloneRecoveryPathKind::invalid || !host || !host->haspass() || !ctx) {
        LOGARTAG("reject unauthenticated or malformed Clone recovery path");
        return false;
    }
    return true;
}

static bool validateFileOnce(const fileonce_t *command, size_t commandBytes,
                             ValidatedFileOnce &out) {
    if (!command || commandBytes < sizeof(fileonce_t) || command->nr == 0 ||
        command->totlen <= 0 || static_cast<size_t>(command->totlen) != commandBytes) {
        return false;
    }
    const size_t segmentCount = command->nr;
    if (segmentCount >
        (commandBytes - sizeof(fileonce_t)) / sizeof(datel)) {
        return false;
    }
    const size_t descriptorBytes = segmentCount * sizeof(datel);
    const size_t pathOffset = sizeof(fileonce_t) + descriptorBytes;
    const size_t pathBytes = command->namelen;
    if (pathBytes == 0 || pathBytes > commandBytes - pathOffset) {
        return false;
    }
    const char *pathStart = reinterpret_cast<const char *>(
        reinterpret_cast<const uint8_t *>(command) + pathOffset);
    if (pathStart[pathBytes - 1] != '\0' ||
        std::char_traits<char>::find(pathStart, pathBytes - 1, '\0')) {
        return false;
    }
    size_t payloadBytes = 0;
    for (size_t index = 0; index < segmentCount; ++index) {
        const datel &segment = command->gegs[index];
        if (segment.off < 0 || segment.len < 0 ||
            static_cast<uint64_t>(segment.off) + static_cast<uint64_t>(segment.len) >
                static_cast<uint64_t>(std::numeric_limits<int32_t>::max()) ||
            static_cast<size_t>(segment.len) >
                commandBytes - pathOffset - pathBytes - payloadBytes) {
            return false;
        }
        payloadBytes += static_cast<size_t>(segment.len);
    }
    out.path = std::string_view(pathStart, pathBytes - 1);
    out.payload = reinterpret_cast<const uint8_t *>(command) + pathOffset + pathBytes;
    out.payloadBytes = payloadBytes;
    out.structuredBytes = pathOffset + pathBytes + payloadBytes;
    return true;
}

static bool validateCloneRecoveryRead(CloneRecoveryPathKind kind, uint32_t offset,
                                      uint32_t length) {
    switch (kind) {
    case CloneRecoveryPathKind::capabilities:
    case CloneRecoveryPathKind::status:
    case CloneRecoveryPathKind::manifest:
        return length <= 64U * 1024U && offset <= cloneRecoveryMaximumControlBytes &&
               length <= cloneRecoveryMaximumControlBytes - offset;
    case CloneRecoveryPathKind::package:
        return length > 0 && length <= 64U * 1024U && offset <= cloneRecoveryMaximumPackageBytes &&
               length <= cloneRecoveryMaximumPackageBytes - offset;
    default:
        return false;
    }
}

static bool validateCloneRecoveryWrite(CloneRecoveryPathKind kind,
                                       const fileonce_t *command,
                                       const ValidatedFileOnce &view) {
    const size_t expectedWireBytes = (view.structuredBytes + 3U) & ~size_t{3U};
    if (command->nr != 1 || view.payloadBytes == 0 ||
        view.payloadBytes != static_cast<size_t>(command->gegs[0].len) ||
        command->dowith != 0 || expectedWireBytes != static_cast<size_t>(command->totlen)) {
        return false;
    }
    const uint32_t offset = static_cast<uint32_t>(command->gegs[0].off);
    switch (kind) {
    case CloneRecoveryPathKind::request:
    case CloneRecoveryPathKind::manifest:
    case CloneRecoveryPathKind::commit:
    case CloneRecoveryPathKind::cancel:
        return offset == 0 && view.payloadBytes <= cloneRecoveryMaximumControlBytes;
    case CloneRecoveryPathKind::package:
        return offset <= cloneRecoveryMaximumPackageBytes &&
               view.payloadBytes <= cloneRecoveryMaximumChunkBytes &&
               view.payloadBytes <= cloneRecoveryMaximumPackageBytes - offset;
    default:
        return false;
    }
}

static bool sendCloneRecoveryVirtualFile(Connect *connect, crypt_t *ctx,
                                         CloneRecoveryPathKind kind,
                                         std::string_view path, uint32_t offset,
                                         uint32_t length) {
    std::vector<uint8_t> content;
    bool paged = false;
    bool found = false;
    switch (kind) {
    case CloneRecoveryPathKind::capabilities:
        content = javaExportCloneRecoveryCapabilities();
        break;
    case CloneRecoveryPathKind::status: {
        const std::string jobId = cloneRecoveryJobId(path);
        if (!jobId.empty()) {
            content = javaExportCloneRecoveryStatus(jobId.c_str());
        }
        break;
    }
    case CloneRecoveryPathKind::manifest:
    case CloneRecoveryPathKind::package: {
        const std::string jobId = cloneRecoveryJobId(path);
        found = !jobId.empty() && javaReadCloneRecoveryPullFile(jobId.c_str(),
            kind == CloneRecoveryPathKind::package, offset, length, content);
        paged = true;
        break;
    }
    default:
        return false;
    }

    const size_t responseBytes = sizeof(dataonly) + static_cast<size_t>(length);
    if (responseBytes > static_cast<size_t>(std::numeric_limits<int>::max())) {
        return false;
    }
    const int wireBytes = aligner<alignof(dataonly)>(
        static_cast<int>(responseBytes));
    std::unique_ptr<senddata_t[], ardeleter<4, senddata_t>> response(
        new (std::align_val_t(4), std::nothrow) senddata_t[wireBytes],
        ardeleter<4, senddata_t>());
    dataonly *data = reinterpret_cast<dataonly *>(response.get());
    if (!data) {
        return false;
    }
    memset(data, 0, wireBytes);
    data->len = -1;
    if (paged ? found : !content.empty()) {
        const size_t start = paged ? 0 : std::min(static_cast<size_t>(offset), content.size());
        const size_t count = std::min(static_cast<size_t>(length),
                                      content.size() - start);
        if (count > 0) {
            memcpy(data->data, content.data() + start, count);
        }
        data->len = static_cast<int32_t>(count);
    }
    return connect->r_noacksendcommand(ctx, response.get(), wireBytes);
}

static bool saveCloneRecoveryVirtualFile(CloneRecoveryPathKind kind,
                                         const fileonce_t *command,
                                         const ValidatedFileOnce &view,
                                         int cloneTransport) {
    switch (kind) {
    case CloneRecoveryPathKind::request:
        return javaReceiveCloneRecoveryRequest(view.payload, view.payloadBytes);
    case CloneRecoveryPathKind::manifest:
        return javaReceiveCloneRecoveryManifest(view.payload, view.payloadBytes);
    case CloneRecoveryPathKind::package: {
        const std::string jobId = cloneRecoveryJobId(view.path);
        return !jobId.empty() && javaReceiveCloneRecoveryChunk(
            jobId.c_str(), command->gegs[0].off, view.payload, view.payloadBytes);
    }
    case CloneRecoveryPathKind::commit:
        return javaReceiveCloneRecoveryCommit(view.payload, view.payloadBytes,
                                              cloneTransport);
    case CloneRecoveryPathKind::cancel:
        return javaReceiveCloneRecoveryCancel(view.payload, view.payloadBytes);
    default:
        return false;
    }
}

static std::string extractMirrorCalibrationSerial(std::string_view name) {
    if (!isMirrorCalibrationProfilePath(name)) {
        return {};
    }
    const auto start = mirrorCalibrationPrefix.size();
    const auto len = name.size() - start - mirrorCalibrationSuffix.size();
    return std::string(name.substr(start, len));
}

static bool sendMirrorCalibrationProfile(Connect *connect, crypt_t *ctx,
                                          std::string_view path, uint32_t offset,
                                          uint32_t length) {
    if (length > mirrorCalibrationMaximumBytes || offset != 0) return false;
    const auto serial = mirrorCalibrationSerial(path);
    if (serial.empty()) return false;
    extern std::string javaExportCalibrationProfile(const char *);
    const std::string id(serial);
    // Read the live accepted profile, not the last file received from the
    // master: that file may have been rejected because our local edit is newer.
    const std::string json = javaExportCalibrationProfile(id.c_str());
    const int wireBytes = aligner<alignof(dataonly)>(sizeof(dataonly) + length);
    std::unique_ptr<senddata_t[], ardeleter<4, senddata_t>> response(
        new (std::align_val_t(4), std::nothrow) senddata_t[wireBytes],
        ardeleter<4, senddata_t>());
    if (!response) return false;
    memset(response.get(), 0, wireBytes);
    auto *data = reinterpret_cast<dataonly *>(response.get());
    data->len = mirrorCalibrationResponseLength(json.size(), offset, length);
    if (length > 0 && data->len > 0)
        memcpy(data->data, json.data(), data->len);
    return connect->r_noacksendcommand(ctx, response.get(), wireBytes);
}

static std::string collectFileOncePayload(const struct fileonce_t *gegs,
                                          const uint8_t *payloadStart) {
    size_t total = 0;
    for (int i = 0; i < gegs->nr; ++i) {
        total = std::max(total,
                         static_cast<size_t>(gegs->gegs[i].off) +
                             static_cast<size_t>(gegs->gegs[i].len));
    }
    std::string payload(total, '\0');
    const uint8_t *ptr = payloadStart;
    for (int i = 0; i < gegs->nr; ++i) {
        memcpy(payload.data() + gegs->gegs[i].off, ptr, gegs->gegs[i].len);
        ptr += gegs->gegs[i].len;
    }
    return payload;
}


extern bool javaUpdateDevices();
static bool updateDevices() {
    LOGAR("before deletelast()");
    sensors->deletelast();
    LOGAR("after deletelast()");
    sensors->setindices();
    backup->resendResetDevices();
    sendstartsensors(sensors->last());

    return  javaUpdateDevices();
    }

/*
bool Connect::r_noacksendcommandonly(const unsigned char *buf,int buflen) {
        return noacksendcommand<&Connect::r_sendni,&Connect::getReceiverIdent>(buf, buflen);
        }
*/
/*
bool Connect::s_sendcommandpass(ascon_aead_ctx_t *ctx,const unsigned char *buf,int buflen,bool askack) {
        return gensendcommandpass<&Connect::s_noacksendcommandonly>(ctx,buf, buflen, askack?&Connect::getack:nullptr);
        } */
extern bool setBlueWatch(passhost_t *host,int sensor,int nums) ;


 std::pair<int,int> Connect::interpret(passhost_t *host,crypt_t *ctx,senddata_t *datain,int len) {
    // Disabling a host closes this gate before tearing down its transport, then
    // waits on this mutex. Once deactivateHost() returns, no command that began
    // on the old connection can still mutate native sensor state or Java state.
    std::lock_guard<std::mutex> commandLock(receiverCommandsMutex);
    if (!host || host->deactivated ||
        !receiverCommandsEnabled.load(std::memory_order_acquire)) {
        LOGARTAG("interpret: reject data from deactivated host");
        return {-1,0};
        }
    const std::string cloneConnectionIdentity =
        host->ICE ? std::string(host->getICEname()) : std::string();

LOGGERTAG("interpret len=%d \n",len);
for(int it=0;it<len;) {
    int comlen;
    if((len-it)<2) {
        comlen=sizeof(sendack);
        addlen(it,comlen);
        return {it,comlen};
        }
    senddata_t *data=datain+it;
    uint16_t *us=reinterpret_cast<uint16_t*>(data),command=*us;
    LOGGERTAG("%d com=%s (%d) %d\n",getReceiverIdent(),command<size(comlabels)?comlabels[command]:"error",command,it);
 
    bool ret=false;
    if(!(host->receivefrom&2)&&command!=sBlueWatch&&command!=sbackupstop&&command!=swakeupstream&&command!=sbackup&&command!=sack)  {

      savemessage(host,"Other side sends, but I am not configured to receive");
        LOGARTAG("interpret: I don't receive from  this host");
        return {-1,0};
        }

        
    switch(command) {
        case sack: {
            comlen=sizeof(sendack);
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            if(r_sendni(&ackres,sizeof(ackres))!=sizeof(ackres)) 
                return {-1,0};
            LOGARTAG("ack send");
            ret=true;
            };break;
        case sopen: 
            {
            struct fileopen *com=reinterpret_cast<fileopen *>(data);
            comlen=sizeof(struct fileopen)+com->len+1;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            ret=openfile(ctx,com->name);
            break;};
        case smklen: 
            comlen=sizeof(struct mklen);
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            ret=filedata.mkfile(us[1], reinterpret_cast<uint32_t *>(data)[1]);;break;
        case snumnr: {
            comlen=sizeof(lastpos_t);
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            ret=receivelastpos(reinterpret_cast<const lastpos_t *>(data));
            };break;
        case snuminit: {
            comlen=sizeof(numinit);
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            bool backupnuminit(const numinit *numst) ;

            ret=backupnuminit(reinterpret_cast<const numinit *>(data));
            };break;
        case snums: {
            numsend *numgeg=reinterpret_cast<numsend *>(data);
            comlen=numgeg->totlen;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            ret=backupnums(numgeg);
            };break;
        case swrite: 
            {
            struct offwrite *wcom=reinterpret_cast<struct offwrite*>(data);
            comlen=sizeof(struct offwrite)+wcom->len;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            LOGARTAG("swrite");
            ret= filedata.savedata(wcom->han,wcom->off,wcom->len,wcom->data);
            };break;
        case sclose: comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            ret= filedata.close(us[1]);
            break;
        case sglucose:
            {comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            struct renderstruct *rend=reinterpret_cast<struct renderstruct*>(data);
                processglucosevalue(rend->type);
            ret=true;
            }
            break;
#ifdef            JUGGLUCO_APP
            case sBlueWatch:
                {comlen=sizeof(bluewatchstruct);
                addlen(it,comlen);
                if(it>len) {
                    return {it,comlen};
                    }
                const struct bluewatchstruct *bluewatch=reinterpret_cast<const struct bluewatchstruct*>(data);
                ret=setBlueWatch(host,bluewatch->stream,bluewatch->nums);
                }
                break;
#endif
            case sStartSendCalibrate:
                {comlen=sizeof(uint16_t_arg_struct);
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            const uint16_t_arg_struct *stru=reinterpret_cast<const uint16_t_arg_struct*>(data);
                    extern void setCalibrates(uint16_t sensorindex) ;
                        setCalibrates(stru->arg);
            ret=true;
            }
                        break;
        case srender:
            {comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            struct renderstruct *rend=reinterpret_cast<struct renderstruct*>(data);
            if(rend->type)
                backup->wakebackup(rend->type);
            else
                backup->wakebackup();
            extern void render(); 
            render();
            ret=true;
            }
            break;
        case suptodate: comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            void uptodate(passhost_t *);
            uptodate(host);
            ret=true;
            break;
        case sresetdevices: {
            comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
extern                bool updateDevices() ;
            flushPendingMirrorSensorSyncs(cloneTransportCode(),
                                          cloneConnectionIdentity.c_str());
            // Mark imported records as Clone before Java rebuilds the callback
            // roster.  Primary Clone selection is driven by live stream data,
            // not by the receiver's global current-sensor field.
            ret=updateDevices();
            LOGGERTAG("updateDevices=%d\n",ret);
            };break;
        case sbackup: 
            ret=true;
        case sbackupstop: 
            comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            extern void wakeupall();
            LOGGER("getcommands wakeupall %d\n",command);
            wakeupall();
            break;
        case swakeupstream: 
            ret=true;
            comlen=4;
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }

            extern void wakeupstream();
            wakeupstream();
            break;
        case saskfile:
            {
            const int commandStart = it;
            const int minimumBytes = sizeof(askfile);
            if (len - commandStart < minimumBytes) {
                return {commandStart + minimumBytes, minimumBytes};
                }
            const askfile *ask = reinterpret_cast<const askfile *>(data);
            if (ask->namelen == 0 ||
                static_cast<uint64_t>(minimumBytes) + ask->namelen >
                    static_cast<uint64_t>(std::numeric_limits<int>::max())) {
                LOGARTAG("invalid askfile name length");
                return {-1,0};
                }
            comlen = minimumBytes + ask->namelen;
            if (len - commandStart < comlen) {
                return {commandStart + comlen, comlen};
                }
            if (ask->name[ask->namelen - 1] != '\0' ||
                std::char_traits<char>::find(ask->name, ask->namelen - 1, '\0')) {
                LOGARTAG("unterminated askfile path");
                return {-1,0};
                }
            const std::string_view path(ask->name, ask->namelen - 1);
            const CloneRecoveryPathKind recoveryKind = classifyCloneRecoveryPath(path);
            if (!isAuthenticatedCloneRecovery(host, ctx, recoveryKind) ||
                (recoveryKind != CloneRecoveryPathKind::none &&
                 (!javaCloneRecoveryBridgeReady() ||
                  !validateCloneRecoveryRead(recoveryKind, ask->off, ask->len)))) {
                return {-1,0};
                }
            it += comlen;
            if (isMirrorCalibrationProfilePath(path)) {
                ret = sendMirrorCalibrationProfile(this, ctx, path, ask->off, ask->len);
                break;
                }
            if (recoveryKind != CloneRecoveryPathKind::none) {
                ret = sendCloneRecoveryVirtualFile(this, ctx, recoveryKind, path,
                                                   ask->off, ask->len);
                break;
                }
            ret=sendfile(ctx,ask->name,ask->off,ask->len);
            };
            break;
        case sasklastnum:{
            comlen=sizeof(asklastnum);
            addlen(it,comlen);
            if(it>len) {
                return {it,comlen};
                }
            const asklastnum *asklast=reinterpret_cast<const asklastnum *>(data);
            int sendlastnum(const int dbase);
            int last=sendlastnum(asklast->dbase);
            if(last<0)
                return {-1,0};
            ret=r_noacksendcommand(ctx, reinterpret_cast<uint8_t*>(&last),sizeof(last)) ;
            }; break;

        case sfileonce:
            {
            LOGARTAG("fileonce");
            const int commandStart = it;
            if (len - commandStart < static_cast<int>(sizeof(fileonce_t))) {
                return {commandStart + static_cast<int>(sizeof(fileonce_t)),
                        static_cast<int>(sizeof(fileonce_t))};
                }
            const fileonce_t *gegs = reinterpret_cast<const fileonce_t *>(data);
            if (gegs->totlen < static_cast<int32_t>(sizeof(fileonce_t))) {
                LOGARTAG("invalid fileonce total length");
                return {-1,0};
                }
            comlen = gegs->totlen;
            if (len - commandStart < comlen) {
                return {commandStart + comlen, comlen};
                }
            ValidatedFileOnce validated;
            if (!validateFileOnce(gegs, static_cast<size_t>(comlen), validated)) {
                LOGARTAG("invalid fileonce structure");
                return {-1,0};
                }
            const CloneRecoveryPathKind recoveryKind =
                classifyCloneRecoveryPath(validated.path);
            if (!isAuthenticatedCloneRecovery(host, ctx, recoveryKind) ||
                (recoveryKind != CloneRecoveryPathKind::none &&
                 (!javaCloneRecoveryBridgeReady() ||
                  !validateCloneRecoveryWrite(recoveryKind, gegs, validated)))) {
                return {-1,0};
                }
            it += comlen;
            if (recoveryKind != CloneRecoveryPathKind::none) {
                ret = saveCloneRecoveryVirtualFile(recoveryKind, gegs, validated,
                                                   cloneTransportCode());
                break;
                }
            ret=savefileonce(gegs, cloneTransportCode(),
                             cloneConnectionIdentity.c_str());
            } break;
        default:;
        }
    if(!ret)
        return {-1,0};
    it=aligner<4>(it);
    }
return {0,0};
}
#include <algorithm>
//constexpr std::align_val_t maxalign=static_cast<std::align_val_t>( std::max({alignof(struct fileopen), alignof(struct mklen ), alignof(struct offwrite )})) ;
//constexpr std::align_val_t maxalign( std::max({alignof(struct fileopen), alignof(struct mklen ), alignof(struct offwrite )})) ;

constexpr std::align_val_t maxalign=std::align_val_t( std::max({alignof(struct fileopen), alignof(struct mklen ), alignof(struct offwrite )})) ;
 
struct senddata_deleter { // deleter
    void operator() (senddata_t *ptr) {
    operator delete[] (ptr, maxalign);
    }
};
 
bool    Connect::getcommandsnopass(passhost_t *host) {
    int allindex=gethostindex(host);
    auto &status=mirrorstatus[allindex].receive;
    status.running(true);
    destruct _dest([&status]{status.running(false);});

    LOGGER("getcommandsnopass sock=%d\n",getReceiverIdent());
    int start=0;
    int maxcom =1024*1024;
    std::unique_ptr<senddata_t[],senddata_deleter> ptr(new (maxalign,std::nothrow) senddata_t [maxcom],senddata_deleter());

    senddata_t *com=ptr.get();
    if(!com) {
        sleep(1);
        return false;
        }

    while(true) {
        LOGARTAG("voor recv");
        int len=r_recvni(com+start,maxcom-start);
        LOGGERTAG("getReceiverIdent()=%d recv len=%d\n",getReceiverIdent(),len);
        switch(len) { 
            case 0: {
                LOGGERTAG("closed getReceiverIdent()=%d\n",getReceiverIdent());
                return false;
                };
            case -1: {
                flerrortag("recv getReceiverIdent()=%d\n",getReceiverIdent());
                return false;
                }
            default:
                int totlen=start+len;
                status.ininterpret=true;
                auto [last,comlen]=interpret(host,nullptr,com,totlen);
                status.ininterpret=false;
                LOGGERTAG("[%d,%d]=interpret\n",last,comlen);
                if(last) {
                    if(last<0) {
                        if(comlen==0)
                            return false;
                        return true;
                        }
                    int was=last-comlen;    
                    start=totlen-was;
                    if(comlen>maxcom) {
                        senddata_t *oldcom=com;
                        maxcom=comlen;
                        com=new (maxalign,std::nothrow) senddata_t [maxcom];
                        if(!com) {
                            sleep(1);
                            return false;
                            }
                        memcpy(com,oldcom+was,start);
                        ptr.reset(com);
                        }
                    else  {
                        if(was)  
                            memmove(com,com+was,start);
                        }
                    }
                else   {
                    start=0;
                    }
            }
        }
    
    }
#include "crypt.h"


 int Connect::interpretcommands(passhost_t *host,crypt_t *ctx,senddata_t *com,int totlen) {
    auto [last,comlen]=interpret(host,ctx,com,totlen);
    if(last<0) {
        if(comlen==0)
            return 2;
        return 1;
        }
    if(last>0) {
        LOGGERTAG("Strange error last>0 %d\n",last);
        return 2;
        }
    return 0;
    }
constexpr int MAXDATA=1024*1024*256;

 bool Connect::getcom( passhost_t *host,ascon_aead_ctx_t *ctx) {
    int allindex=gethostindex(host);
    auto &status=mirrorstatus[allindex].receive;
    status.running(true);
    destruct _dest([&status]{status.running(false);});



    while(true) {
        LOGAR("getcom");
        constexpr const int taglen=16;
        uint8_t tag[taglen];
        if(int getlen=r_recvni(tag,taglen);getlen!=taglen) {
            LOGGERTAG("recv tag %d\n",getlen);
            return false;
            }
        LOGARTAG("got tag");
        constexpr int testlen=16;
        senddata_t start[testlen];
        const int len1=r_recvni(start,testlen);
        switch(len1) {
            case 0: {
            LOGARTAG("recv==0");
            return false;
            };
            case -1: {
                flerrortag("error recv, restartReceiver %d\n",getReceiverIdent());
                restartReceiver();
                return false;
                }
            };
        constexpr int maxcom =1024*1024;
        std::unique_ptr<senddata_t[],senddata_deleter> ptruit(new (maxalign,std::nothrow) senddata_t [maxcom],senddata_deleter());
        senddata_t *uit=ptruit.get();
        if(!uit) {
            sleep(1);
            return false;
            }
        int res= ascon_aead128a_decrypt_update(ctx, uit, start, testlen);
        constexpr int intlen=sizeof(int);
        if(res<intlen)  {
         savemessage(host,"1: Encrypted with a different password?");
            LOGGERTAG("ascon_aead128a_decrypt_update(...%d)=%d\n",len1,res);
            return false;
            }
        const int datlen=*reinterpret_cast<int *>(uit);
        LOGGERTAG("datlen=%d\n",datlen);
        if(datlen<0||datlen>MAXDATA) {
         savemessage(host,"2: Encrypted with a different password?");
            LOGGERTAG("strange datasize=%d\n",datlen);
            return false;
            }
        const int intdatlen=datlen+sizeof(int);
        const int totlen=(intdatlen<16?16:intdatlen);
        if(totlen>maxcom) {
            senddata_t *newbuf= new (maxalign,std::nothrow) senddata_t [totlen];
            if(!uit) {
            savemessage(host,"Out of Memory?");
                sleep(1);
                return false;
                }
            memcpy(newbuf,uit,res);
            uit=newbuf;
            ptruit.reset(uit);
            }    
        const int bijlen=totlen-testlen;
        uint8_t *incrypt=new(std::nothrow) uint8_t[bijlen];
        if(!incrypt) {
         savemessage(host,"Out of Memory?");
            sleep(1);
            return false;
            }
        
        std::unique_ptr<uint8_t[] > deltoo(incrypt);
        int len=0;
        LOGARTAG("voor recv");
        for(;len<bijlen;) {
            int bij=r_recvni(incrypt+len,bijlen-len);
            switch(bij) {
                case 0: {
                LOGARTAG("2: recv==0");
                return false;
                };
                case -1: {
                    lerrortag("2: recv");
                    return false;
                    }
                }
            len+=bij;
            }
        LOGARTAG("voor ascon_aead128a_decrypt_update");
        if(totlen>testlen)
            res+= ascon_aead128a_decrypt_update(ctx, uit+res, incrypt, bijlen);
        bool is_tag_valid;
        res += ascon_aead128a_decrypt_final( ctx,uit+res, &is_tag_valid, tag, taglen);
        if(!is_tag_valid) {        
         savemessage(host,"3: Encrypted with a different password");
            LOGARTAG("ascon_aead128a_decrypt_final returns invalid");
            return false;
            }
        else
            LOGARTAG("ascon_aead128a_decrypt_final valid");
        status.ininterpret=true;
        if(int res=interpretcommands(host,ctx,uit+intlen,datlen)) {
            if(res==1)
                return true;
            return false;
            }
        status.ininterpret=false;
        }    
    }

template<Connect::recvni_type recvni,Connect::getIdent_type getIdent>
 unique_al<4> Connect::receivedatanopassalg(const int totlen) {
    LOGGERTAG("receivedatanopass(%d,%d)\n",(this->*getIdent)(),totlen);
    uint8_t *buf=new(std::align_val_t(4),std::nothrow) uint8_t[totlen];
    if(!buf) {
        sleep(1);
        return unique_al<4>(nullptr);
        }
    unique_al<4> destructptr(buf,ardeleter<4,uint8_t>());
    for(int took=0,bij;took<totlen;took+=bij) {
        bij=(this->*recvni)(buf+took,totlen-took);
        switch(bij) {
            case -1:lerrortag("recv");return unique_al<4>(nullptr);
            case 0:LOGARTAG("recv==0"); return unique_al<4>(nullptr);


            };
        }
    return destructptr;
    }
    /*
 unique_al<4> Connect::receivedatanopass_r(const int totlen) {
    return receivedatanopassalg<&Connect::r_recvni,&Connect::getReceiverIdent>( totlen);
    }
 unique_al<4> Connect::receivedatanopass_s(const int totlen) {
    return receivedatanopassalg<&Connect::s_recvni,&Connect::getSenderIdent>( totlen);
    }
*/
dataonlyptr Connect::receivedataonly_s(crypt_t *ctx,const int len) {
     int totlen=aligner<alignof(dataonly)>(sizeof(dataonly)+len);
    auto dat=receivedata_s(ctx, totlen) ;
    dataonlyptr destructptr(reinterpret_cast<dataonly*>(dat.get()),arcastdeleter<4,dataonly>());
    dat.release();
    return destructptr;
    }
template<Connect::recvni_type recvni,Connect::getIdent_type getIdent>
unique_al<4>  Connect::receivedatapass_alg(crypt_t *ctx,int messlen) {
    int havelen=sizeof(int)+messlen;
    const int takelen= (havelen<16)?16:havelen;
    constexpr int taglen=16;
    int totlen=taglen+takelen;

    uint8_t *buf=new(std::align_val_t(4),std::nothrow) uint8_t[totlen];
    if(!buf) {
        sleep(1);
        return unique_al<4>(nullptr);
        }
    unique_al<4> destructptr(buf,ardeleter<4,uint8_t>());
    uint8_t *start=buf+taglen;
    if(int len=(this->*recvni)(buf,totlen);len!=totlen) {
        flerrortag("recv(%d,,%d)!=%d",(this->*getIdent)(),totlen,len);
        return unique_al<4>(nullptr);
        }
    uint8_t *tmpbuf=new(std::align_val_t(4),std::nothrow) uint8_t[takelen];
    if(!tmpbuf) {
        sleep(1);
        return unique_al<4>(nullptr);
        }
    unique_al<4> dtmpbuf(tmpbuf,ardeleter<4,uint8_t>());
    int res=ascon_aead128a_decrypt_update(ctx, tmpbuf, start, takelen);
    bool is_tag_valid;
    res += ascon_aead128a_decrypt_final( ctx,tmpbuf+res, &is_tag_valid, buf, taglen);
    if(!is_tag_valid) {        
        LOGARTAG("ascon_aead128a_decrypt_final returns invalid tag");
        return unique_al<4>(nullptr);
        }

    uint8_t *uit=new(std::align_val_t(4),std::nothrow) uint8_t[messlen];
    if(!uit) {
        sleep(1);
        return unique_al<4>(nullptr);
        }
    unique_al<4> uitu(uit,ardeleter<4,uint8_t>());
    memcpy(uit,tmpbuf+sizeof(int),messlen);
    return uitu;
    }
    /*(
unique_al<4>  Connect::receivedatapass_r(crypt_t *ctx,int messlen) {
    return Connect::receivedatapass_alg<&Connect::r_recvni,&Connect::getReceiverIdent>(crypt_t *ctx,int messlen) ;
    }
unique_al<4>  Connect::receivedatapass_s(crypt_t *ctx,int messlen) {
    return Connect::receivedatapass_alg<&Connect::s_recvni,&Connect::getSenderIdent>(crypt_t *ctx,int messlen) ;
    } 
unique_al<4> Connect::receivedata_r( crypt_t *ctx,const int len) {
    if(ctx==nullptr) 
        return receivedatanopass_r(len);
    else return receivedatapass_r( ctx, len) ;
    }
unique_al<4> Connect::receivedata_s( crypt_t *ctx,const int len) {
    if(ctx==nullptr) 
        return receivedatanopass_s(len);
    else return receivedatapass_s( ctx, len) ;
    }
inline void show(uint8_t *dat,int len) {
    for(int i=0;i<len;i++)
        fprintf(stderr,"%x ",dat[i]);
    fprintf(stderr,"\n");
    }
    */

bool    Connect::receivepassinit(passhost_t *host,ascon_aead_ctx_t *ctx) {
    LOGGERTAG("getReceiverIdent()=%d receivepassinit %s\n",getReceiverIdent(),host->getnameif());
    constexpr int takelen=8;
    uint8_t nonce[ASCON_AEAD_NONCE_LEN];
    int len=r_recvni(nonce,takelen);
    if(len!=takelen) {
        if(len<0) 
            flerrortag("receivepassinit: recv %d",len);
        else {
            LOGGERTAG("receivepassinit: recv()=%d!=%d\n",len,takelen);
            }
        return false;
        }
    
    constexpr int makelen=ASCON_AEAD_NONCE_LEN-takelen;
    uint8_t *makestart=nonce+takelen;
       makerandom(makestart, makelen);    
       if((len=r_sendni(makestart,makelen))!=makelen) {
         if(len<=0) {
            flerrortag("receivepassinit send=%d",len);
            }
        else
            LOGGERTAG("receivepassinit send=%d != %d",len,makelen);
        return false;
        }
    if(ctx) {
        ascon_aead128a_init(ctx, host->pass.data(),nonce);    
        }
    else {
        LOGAR("ctx==null");
        }
    LOGGERTAG("end getReceiverIdent()=%d receivepassinit\n",getReceiverIdent());
    return true;
    }



 bool    Connect::getcommandspassinit(passhost_t *host) {
    ascon_aead_ctx_t ctx;
    if(!receivepassinit(host,&ctx)) 
        return false;  //NO cleanup, because no init
    const bool ret=getcom(host,&ctx) ;
    ascon_aead_cleanup(&ctx);
    return ret;
    }
bool    Connect::getcommands(passhost_t *host) {
      LOGGERTAG("getcommands(%d)\n",getReceiverIdent());
    if(host->haspass())
        return getcommandspassinit(host);
    else {
        return getcommandsnopass(host);
        }
    }
bool    Connect::activegetcommands(passhost_t *host,crypt_t *ctx) {
    if(ctx) {
        bool res=getcom(host,ctx);
        ascon_aead_cleanup(ctx);
        return res;
        }
    return getcommandsnopass(host);
    }

static std::pair<int,int> getstartinfo(const struct fileonce_t *gegs,const uint8_t *start) {
    const uint8_t *buf= reinterpret_cast<const uint8_t*>(gegs);
    int tothier= aligner<4>(start-buf);
    int over=gegs->totlen-tothier;
    int startpos=over==sizeof(int)?*reinterpret_cast<const int *>(buf+tothier):-1;
    int sendindex=gegs->dowith&0x3FFF;
    LOGGERTAG("tothier=%d totlen=%d startpos=%d sendindex=%d\n",tothier,gegs->totlen,startpos,sendindex);
    return {sendindex,startpos};
    }    
struct Caliback {
    int sensorindex;
    uint32_t updatefrom;
    bool history;
    };
static Caliback  getcaliinfo(const struct fileonce_t *gegs,const uint8_t *start) {
    int sendindex=gegs->dowith&0x3FFF;
    const uint8_t *buf= reinterpret_cast<const uint8_t*>(gegs);
    int tothier= aligner<4>(start-buf);
    const uint8_t *data=buf+tothier;
    int over=gegs->totlen-tothier;
    if(over==sizeof(CaliUpdateFrom)) {
        const CaliUpdateFrom *from=reinterpret_cast<const CaliUpdateFrom *>(data);
        LOGGER("getcaliinfo CaliUpdateFrom sensorindex=%d startpos=%d history=%d\n",sendindex,
        from->updatefrom,from->history);
        return {sendindex, from->updatefrom,from->history};
        }
    int startpos=over==sizeof(int)?*reinterpret_cast<const int *>(data):-1;
    LOGGERTAG("getcaliinfo OLD tothier=%d totlen=%d startpos=%d sendindex=%d\n",tothier,gegs->totlen,startpos,sendindex);
    return {sendindex,(uint32_t)startpos,0};
    }    
void sethistorystart(int,int);
void setcalibratedstart(int,int,bool);
#ifdef WEAROS
#include "curve/jugglucotext.hpp"
 extern void setInitText(const char *message);
static bool startedreceiving() {
       setInitText(usedtext->receivingdata.data());
       return true;
   }
#endif
/*
#include        <filesystem>
#include "strsepconcat.hpp"
*/
static bool savefileonce(const struct fileonce_t *gegs, int cloneTransport,
                         const char *cloneConnectionIdentity) {
    const int nr=gegs->nr;
    const uint8_t *start=reinterpret_cast<const uint8_t*>(&gegs->gegs[nr]);
    const char *name=reinterpret_cast<const char *>(start);
    const std::string_view namesv{name};
    int fp=filedata.open(name);
    LOGGERTAG("savefileonce %s %d show=%d\n",name,nr, (gegs->dowith&startcalibratedupdate));
    if(fp<0)
        return false;
    const uint8_t *payloadStart;
    {
    destruct des([fp](){filedata.close(fp);});
    start+=(gegs->namelen);
    payloadStart = start;
    std::vector<uint8_t> merged;
    for(int i=0;i<nr;i++) {
        const uint8_t *towrite=start;
        if(mergeMirrorPollHoles(namesv,fp,gegs->gegs[i].off,gegs->gegs[i].len,start,merged)) {
            LOGGERTAG("%s: kept local readings where the mirror sent holes\n",name);
            towrite=merged.data();
            }
        if(!filedata.savedata(fp,gegs->gegs[i].off,gegs->gegs[i].len,towrite)) {
            LOGARTAG("savedata failed");
            return false;
            }
        start+=gegs->gegs[i].len;
        }
//    fdatasync(fp);
    }
    if((gegs->dowith&startcalibratedupdate)==startcalibratedupdate) {
        const auto [sendindex,startpos,history]= getcaliinfo(gegs,start);
        setcalibratedstart(sendindex,startpos,history);
        mirrorSyncSensorForPath(namesv, sendindex, true, cloneTransport,
                                cloneConnectionIdentity);
/*
        int namelen=gegs->namelen-1;
        pathconcat fullpathin{filedata.getbase(),std::string_view(name,namelen)};
        strsepconcat fullpathout{"",fullpathin,"tmp"};
        const auto copyOptions = std::filesystem::copy_options::overwrite_existing;
        std::error_code errorcode;
        std::filesystem::path in(fullpathin.begin(),fullpathin.end());
        std::filesystem::path out(fullpathout.begin(),fullpathout.end());
        std::filesystem::copy_file(in,out,copyOptions,errorcode );
        LOGGER("copy_file %s %s\n",fullpathin.data(),fullpathout.data()); */
        }
     else {
        if((gegs->dowith&streamupdatebit)==streamupdatebit) {
                const auto [sendindex,startpos]=getstartinfo(gegs,start);
                processglucosevalue(sendindex,startpos);
                mirrorSyncRecentSensorForPath(namesv, sendindex, startpos, cloneTransport,
                                              cloneConnectionIdentity);

                }
        else {
                if((gegs->dowith&starthistoryupdate)==starthistoryupdate) {
                        const auto [sendindex,startpos]=getstartinfo(gegs,start);
                        sethistorystart(sendindex,startpos);
                        mirrorSyncSensorForPath(namesv, sendindex, true, cloneTransport,
                                                cloneConnectionIdentity);
                        }
             }
        }
    if (isMirrorCalibrationProfilePath(namesv)) {
        std::string serial = extractMirrorCalibrationSerial(namesv);
        std::string json = collectFileOncePayload(gegs, payloadStart);
        if (!json.empty()) {
            javaImportMirrorCalibrationProfile(
                serial.empty() ? nullptr : serial.c_str(),
                json.c_str());
        }
    }
    if (namesv == mirrorIobSnapshotPath) {
        std::string json = collectFileOncePayload(gegs, payloadStart);
        if (!json.empty()) {
            javaImportCloneIobSnapshot(json.c_str());
        }
    }
    if (namesv == mirrorJournalSnapshotPath) {
        std::string json = collectFileOncePayload(gegs, payloadStart);
        if (!json.empty()) {
            javaImportCloneJournalSnapshot(json.c_str(), cloneTransport);
        }
    }
    if (isMirrorSensorInfoPath(namesv) || isMirrorSensorDataPath(namesv)) {
        queueMirrorSyncSensorForPath(namesv, isMirrorSensorDataPath(namesv));
    }
    // Some mirror sessions do not follow sensors.dat with sresetdevices. Mark
    // queued records now so SensorBluetooth never treats them as local BLE.
    // Do not derive a sender primary here: incremental writes commonly contain
    // only one 32-byte sensor record and leave the receiver's own current field
    // untouched.
    if (namesv == "sensors/sensors.dat") {
        flushPendingMirrorSensorSyncs(cloneTransport, cloneConnectionIdentity);
    }
    LOGARTAG("savedata success");
#ifdef WEAROS
   static const bool res=startedreceiving();
#endif
    return true;
    }

#include "receive.hpp"
bool Connect::sendfile(crypt_t *pass,const char *filename,uint32_t off,uint32_t len) {
    LOGGERTAG("sendfile %s %u %u ",filename,off,len);
     int totlen=aligner<alignof(dataonly)>(sizeof(dataonly)+len);
    std::unique_ptr<senddata_t[],ardeleter<4,senddata_t>> destructptr(new(std::align_val_t(4),std::nothrow) senddata_t[totlen],ardeleter<4,senddata_t>());
    struct dataonly* data=reinterpret_cast<struct dataonly*>(destructptr.get());
    if(!data) {
        sleep(1);
        return false;
        }
    // The response frame always has the requested wire size, even when the
    // source file is shorter. Do not send allocator contents in the unused tail.
    memset(data, 0, totlen);
extern getdata filedata;
    int fp=filedata.openread(filename),got=-4;

    if(fp>=0&&(off==0||(got=lseek(fp,off,SEEK_SET))==off)) {
        errno=0;
        data->len=read(fp,data->data,len);
        if(len!=data->len)
            flerrortag("read(%d)=%d",len,data->len);
        }
    else {
        flerrortag("fp=%d got=%d\n",fp,got);
        data->len=-1;
        }
    filedata.close(fp);
    return r_noacksendcommand(pass,destructptr.get(),totlen);
    }

/*
bool turnreceiver(int sock,passhost_t *hostptr,crypt_t *ctxptr) {
    if(ctxptr) {
        bool ret=getcom(sock, hostptr,ctxptr);
        ascon_aead_cleanup(ctxptr);
        return ret;
        }
    else {
        if(getcommandsnopass(sock,hostptr) )
            return true;
        }
    return false;
    }
    */
#ifdef MAIN
void render() {}
void remakenums() {}
#endif
