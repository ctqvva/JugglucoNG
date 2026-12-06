/*      This file is part of Juggluco, an Android app to receive and display */
/*      glucose values from Freestyle Libre 2 and 3 sensors. */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com> */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify */
/*      it under the terms of the GNU General Public License as published */
/*      by the Free Software Foundation, either version 3 of the License, or */
/*      (at your option) any later version. */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. */
/*      See the GNU General Public License for more details. */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>. */
/*                                                                                   */
/*      Fri Jan 27 12:35:09 CET 2023 */

// #ifndef GLUCOSEHISTORY_H
// #define GLUCOSEHISTORY_H
#pragma once
// #include <filesystem>

#include <errno.h>
#include <fcntl.h>
#include <fstream>
#include <math.h>
#include <span>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>

#include <algorithm>
#include <assert.h>
#include <atomic>
#include <climits>
#include <limits>
#include <mutex>
#include <stdint.h>
#include <unistd.h>

// #include "myArray.hpp"
/*
inline int getpagesize(void) {
  return sysconf(_SC_PAGESIZE);
} */
#include "config.h"

#include "inout.hpp"
#include "wearhistoryorigin.hpp"
#include "nightscouthistoryprogress.hpp"

#include "net/backup.hpp"
#include "net/passhost.hpp"
#include "net/Connect.hpp"
#include "nfcdata.hpp"
// namespace fs = std::filesystem;
#include "destruct.hpp"
#include "gltype.hpp"
// #include "datbackup.hpp"
#include "calibrate/CaliPara.hpp"
#include "maxsendtohost.h"
#include "settings/settings.hpp"
#include "timevalues.h"
#include "dexcom/ScanIdentity.hpp"
inline constexpr const int youngsensorsecs = 2 * 60 * 60;
inline constexpr const char rawstream[] = "rawstream.dat";
#include <string_view>
extern std::string_view globalbasedir;
// string basedir(FILEDIR);

extern int writeStartime(crypt_t *pass, Connect *connect, const int sensorindex);
extern int getgetsendnr();

constexpr const int maxcaliNr = 50;
constexpr int maxdays = 46;

constexpr const int maxdaysAccu = 15;
constexpr const int maxdaysAir = 16;
// Sensor kind of CareSens Air: stream libreversion, getSensorgen2() and the UI
// kind. Upstream Juggluco uses 0x30, which is already AiDex's UI kind here.
inline constexpr const int careSensAirKind = 0x60;

// CareSens Air keeps two files next to info.dat: the sensor's calibration
// parameters as read over BLE, and the vendor algorithm's running state.
inline constexpr const char sensorInfoStr[] = "sensorInfo";
inline constexpr const char generatedStr[] = "generated";

// The CareSens Air QR payload in the canonical form PhotoScan hands to native:
// GS 01 <gtin> 17 <expiry> 21 <serial> GS 240 <pin> GS 250 <sensor code>.
// A code without AI 01 uses zero-filled GTIN storage; it is not sensor identity.
// The record is stored verbatim in Info::airData; the BLE pairing PIN is read
// back from it at a fixed offset, so the layout must not change.
struct careSenseAirScan_t {
  char start[3];
  char gtin[14];
  char tus17[2];
  char expiry[6];
  char tus21[2];
  char serial[12];
  char start2[4];
  char pinCode[6];
  char start3[4];
  char sensorCode[16];
};
static_assert(sizeof(careSenseAirScan_t) == 69);

constexpr const int stdMaxDaysSI = 24;
constexpr const int maxdaysSI =

#ifdef TESTLONGSI
    maxdays;
#else
    stdMaxDaysSI;
#endif
constexpr int maxminutes = maxdays * 24 * 60;
constexpr const int maxSIhours =
#ifdef TESTLONGSI
    maxdaysSI * 60 * 60 * 24;
#else
    572;
#endif

namespace pollstorage {
template <typename HasTimestamp>
constexpr size_t recoverCount(uint32_t storedCount, size_t capacity,
                              HasTimestamp hasTimestamp) {
  size_t recovered = std::min<size_t>(storedCount, capacity);
  while (recovered > 0 && !hasTimestamp(recovered - 1))
    --recovered;
  return recovered;
}

constexpr uint16_t recoverStart(uint16_t storedStart, size_t recoveredCount) {
  return recoveredCount == 0
             ? 0
             : static_cast<uint16_t>(
                   std::min<size_t>(storedStart, recoveredCount - 1));
}

// Issue #137 persisted 34,816 while the old Sibionics map held 34,320
// records. A larger replacement map must stop at the last durable record.
static_assert(recoverCount(34816, maxminutes,
                           [](size_t index) { return index < 34320; }) == 34320);
static_assert(recoverStart(40000, 34320) == 34319);
} // namespace pollstorage

/*constexpr const int maxSIhours=
#ifndef NOLOG
maxdaysSI*24
#else
572
#endif
; */

#ifdef SKIPTRIEDOFTEN
typedef std::array<char, 18> address_t;
#endif
struct ScanData {
  uint32_t t;
  int32_t id;
  int32_t g;
  int32_t tr;
  float ch;
  // Stored in the formerly unused high half of the glucose word. The record
  // stays 20 bytes, including over Clone. Legacy records have no marker and
  // keep their stock meaning even alongside newly written final values.
  static constexpr int32_t resolvedGlucoseFlag = 0x10000;
  bool hasResolvedGlucose() const { return (g & resolvedGlucoseFlag) != 0; }
  void setmgdL(uint16_t value) { g = value | (g & resolvedGlucoseFlag); }
  uint16_t getmgdL() const { return g; };
  float getmmolL() const { return getmgdL() / convfactordL; };
  uint16_t getsputnik() const { return getmgdL() * 10; };
  float getchange() const { return ch; }
  uint32_t gettime() const { return t; };
  uint32_t getid() const { return id; };
  bool valid(int pos = 1) const {
    if (pos && !t) {
      ScanData *ht = const_cast<ScanData *>(this);
      const ScanData *prev = ht - 1;
      ht->t = prev->t;
      return false;
    }
    // return
    // g&&g>38&&g<502&&id>=0&&id<maxminutes&&t>1598911200u&&t<2145909600u;
    return getmgdL() && getmgdL() < 552 && id >= 0 && id < maxminutes && t > 1598911200u &&
           t < 2145909600u;
  }
  bool current(int pos = 1) const { return valid(pos) && !isnan(ch); }
  float inappunit() const { return ::gconvert(getmgdL() * 10); }
};

struct RawData {
  uint16_t raw;
};

struct CurData {
  const ScanData *data;
  const int startpos, endpos;
  CurData(const ScanData *data, const ScanData *startdat,
          const ScanData *enddat)
      : data(data), startpos(startdat - data), endpos(enddat - data) {};
  const ScanData *startall() const { return data; }
  const ScanData *begin() const { return data + startpos; }
  const ScanData *end() const { return data + endpos; }
};
struct Glucose {
  uint32_t time;
  uint16_t id;
  uint16_t glu[];
  uint16_t getraw() const { return glu[0]; };
  uint16_t getsputnik() const { return glu[1]; };
  uint16_t getmgdL() const { return glu[1] / 10; };
  uint32_t gettime() const { return time; };
  uint32_t getid() const { return id; };
  float inappunit() const { return ::gconvert(getsputnik()); }
  bool isStreamed() const { return glu[2] & 0x4000; }
  void setStreamed() { glu[2] |= 0x4000; }
  /*
bool isLibreSend() const {
  return glu[2]&0x8000;
  }
void setLibreSend()  {
  glu[2]|=0x8000;
  }
void unSetLibreSend() {
  glu[2]&=~0x8000;
  }
  */
  bool valid() const {
    return glu[1] && glu[1] > 380 && glu[1] < 5020 && id >= 0 &&
           time > 1598911200u && time < 2145909600u;
  }
};

class SensorGlucoseData {
  bool haserror = false;
  string sensordir;
  // The directory's last component, NUL-padded, when it is shorter than a
  // short name; see shortsensorname().
  std::array<char, 12> paddedshortname = padshortname(sensordir);
  // inline static  const string basedir{FILEDIR};
public:
  WearHistoryOrigin wearHistoryOrigin;
  struct updatestate {
    uint32_t scanstart;
    uint32_t histstart;
    uint32_t streamstart;
    uint32_t rawstreamstart;
    bool sendbluetoothOn : 1;
    bool sendstreaming : 1;
    bool changedstreamstart : 1;
    bool changedhistorystart : 1;
    bool sendKAuth : 1;
    bool sendhiststart : 1;
    bool siScan : 1;
    bool siStream : 1;
  };
  static inline constexpr const int deviceaddresslen = 18;
  struct Info {
    uint32_t starttime;
    uint32_t lastscantime;
    int32_t starthistory;
    int32_t endhistory; // In one past last pos.
    uint32_t scancount;
    uint16_t startid;
    uint16_t interval;
    uint16_t pollstart;
    uint8_t dupl : 7;
    bool dexcom : 1;
    uint8_t days : 7;
    bool sibionics : 1;
    union {
      uint32_t pin;
      struct {
        uint16_t warmup;
        uint16_t wearduration;
      };
    };
    uint16_t lastLifeCountReceived;
    uint16_t lastHistoricLifeCountReceivedPos;
    union {
      struct {
        int len;
        signed char data[8];
      } ident;
      struct {
        uint16_t wearduration2;
        uint8_t warmup2;
        // AiDex uses its serial for identity. These bytes are the Libre
        // ident payload on Libre records and the BLE activation on AiDex.
        uint32_t aidexSessionStart;
      };
      // Air alone uses askEarlier; its wear/warmup live in the first union.
      struct { // Do not read wearduration2/warmup2 for an Air sensor.
        uint16_t askEarlier;
      };
    };
    union {
      struct { // Libre 2
        struct {
          int len;
          signed char data[6];
          int16_t extra;
        } info;
        struct {
          uint32_t bluestart;
          union {
            struct {
              int len; // Libre 2 EU
              signed char data[6];
              uint8_t sensorgenDONTUSE;
              bool reserved2;
            } blueinfo;
            uint8_t streamingAuthenticationData[12]; // Libre 2 US
          };
        };
      };
      struct { // Sibionics
        char siBlueToothNum[9];
        bool notchinese : 1;
        uint8_t siType : 2; // 0: EU, 1:HemaToxic
        char siBetween : 4;
        bool reset : 1;
        uint8_t siDeviceNamelen;
        char8_t siToken;
        char8_t siDeviceName[16];
      };
      struct { // Dexcom g7
        std::array<uint8_t, 16> sharedKey;
        char DexDeviceName[12];
      };
    };
    uint32_t pollcount;
    double pollinterval;
    uint32_t lockcount;
    int8_t streamingIsEnabled;
    int8_t patchState;
    uint16_t autoResetDays : 8;
    // Which managed driver family owns this shell: Ottai, Anytime, MQ, iCan...
    // The native ladder cannot tell those apart -- anything not flagged
    // Sibionics, Dexcom, Accu-Chek or AiDex is Libre 2 by elimination -- and a
    // phone receiving the sensor over Clone has no driver record to ask. The
    // family travels in info.dat with everything else. 0 is unknown, which is
    // what every shell written before this field existed reads as. Codes are
    // ManagedSensorUiFamily.nativeCode on the Kotlin side. These are the low
    // three bits; managedFamilyHigh below is the fourth. Read and write the
    // code through managedFamilyCode()/setManagedFamilyCode().
    uint16_t managedFamily : 3;
    uint16_t aidex : 1;
    uint16_t useCustomCalibration : 1;
    uint16_t autoResetAlgorithm : 1;
    uint16_t accuChek : 1;
    bool auth12 : 1;
    char deviceaddress[deviceaddresslen];
    uint16_t libreviewScan;
    uint8_t customCalIndex; // 0=12H, 1=1D, 2=2D, 3=3D, 4=5D, 5=7D, 6=10D,
                            // 7=14D, 8=18D, 9=MAX

    // Upstream Juggluco keeps its air flag elsewhere; that bit is
    // autoResetAlgorithm here, so CareSens Air takes a reserved bit.
    bool air : 1;
    // Fourth bit of the managed family code (was reserved, so every existing
    // info.dat reads 0 here). Codes 0-7 are unchanged; 8-15 set this bit, and a
    // phone running an older build sees only code & 7: 8 is unknown, but 9
    // aliases MQ, 10 AiDex, etc. Clone peers need the four-bit family support.
    uint8_t managedFamilyHigh : 1;
    // Set only by generic shell initialization. Existing files read zero.
    uint8_t temporaryStreamStart : 1;
    // WearSync2 has always indexed mirror windows by elapsed whole minutes.
    // Locally initialized AiDex windows retain the driver's nearest-minute grid.
    uint8_t aidexMirrorGrid : 1;
    uint8_t aidexSlotPolicyKnown : 1;

    void setStreamStart(uint32_t start) {
      starttime = start;
      temporaryStreamStart = false;
    }

    static constexpr unsigned maxManagedFamilyCode = 15;
    unsigned managedFamilyCode() const {
      return managedFamily | (static_cast<unsigned>(managedFamilyHigh) << 3);
    }
    void setManagedFamilyCode(unsigned code) {
      managedFamily = code & 7u;
      managedFamilyHigh = (code >> 3) & 1u;
    }
    // CLEAN REFACTOR: Use timestamp instead of bool for reset mode.
    // 0 = not in reset mode. Non-zero = timestamp when reset mode started.
    // Auto-expires after 30 min or when gap closes.
    uint32_t resetModeStartTime;

    bool streamHistoryDONtuse : 1;

    bool realHistory : 1;
    bool newscan : 1;

    bool sendsensorstart : 1;
    bool libreviewsendall : 1;
    uint16_t libreviewnotsend : 14;
    bool prunedstream : 1;
    bool putsensor : 1;
    updatestate update[std::max(maxsendtohost, 8)];
    union {
      uint8_t kAuth[149];
      struct {
        careSenseAirScan_t airData;
        char8_t reservedAir[149 - sizeof(careSenseAirScan_t)];
      } __attribute__((packed));
      struct {
        uint32_t siIdlen;
        char8_t siId[68];
        char8_t reservedS[77];
      } __attribute__((packed)); // sizeof=4 element and non multiple of 4
    };
    bool haskAuth;
    uint16_t nightiter;
    uint32_t libreCurrentIter;
    int16_t scanoff;
    uint16_t endStreamhistory;
    uint16_t startedwithStreamhistory;
    uint16_t libreviewnotsendHistory;
    union {
      struct {
        bool oldsendLibre[15 * 24 * 4];
        uint16_t oldhealthconnectiter;
      };
      struct {
        bool sendLibre[20 * 24 * 4];
        uint16_t healthconnectiter;
        uint16_t broadcastfrom;
      };
      //    uint16_t oldbroadcastfrom;
      //   uint32_t oldlibreStarttime;
    }; // end union
    uint32_t libreStarttime;
    uint32_t viewMode;
    uint32_t lastCalResetTime; // Timestamp of last auto-calibration reset
    CaliPara caliPara[maxcaliNr];
    uint32_t caliNr;
    uint32_t caliUpdated[std::max(maxsendtohost, 8)];

    uint32_t lastCalibrated() const {
      if (!caliNr)
        return 0;
      return caliPara[caliNr - 1].time;
    }
    int caliPosAfter(const uint32_t time) {
      const uint32_t nr = caliNr;
      if (!nr) {
        LOGGER("caliPosAfter(%u) no calibrators\n", time);
        return 0;
      }
      const CaliPara *first = caliPara;
      extern const CaliPara *getCaliBefore(const CaliPara *first,
                                           const CaliPara *end, uint32_t time);
      if (const CaliPara *cali = getCaliBefore(first, first + nr, time)) {
        int pos = cali - first + 1;
        LOGGER("caliPosAfter(%u)=%d\n", time, pos);
        return pos;
      }
      LOGGER("caliPosAfter(%u) no calibrator before time\n", time);
      return 0;
    }
    void updateCaliTime(int ind, const uint32_t time) {
      caliUpdated[ind] = caliPosAfter(time);
    }

    void updateCaliUpdated(uint32_t val) {
      const int maxind = getgetsendnr();
      if (maxind > 0) {
        for (int i = 0; i < maxind; ++i) {
          auto &el = caliUpdated[i];
          if (val < el)
            el = val;
        }
      }
    }

    int addCali(uint32_t tim, float weight, double a, double b) {
      if (caliNr < maxcaliNr) {
        LOGGER("%d addCali(%u,%f,%f)\n", caliNr, tim, a, b);
        int it = caliNr - 1;
        for (; it >= 0 && caliPara[it].time >= tim; --it)
          ;
        ++it;
        if (it < caliNr) {
          if (caliPara[it].time != tim) {
            memmove(caliPara + it + 1, caliPara + it,
                    (caliNr - it) * sizeof(caliPara[0]));
            ++caliNr;
          } else {
            int it2 = it + 1;
            for (; it2 < caliNr && caliPara[it2].time == tim; ++it2)
              ;
            --it2;
            if (it2 > it) { // Remove duplicates
              int len = it2 - it;
              memmove(caliPara + it + 1, caliPara + it2 + 1,
                      len * sizeof(caliPara[0]));
              caliNr -= len;
            }
          }
          updateCaliUpdated(it);
        } else {
          ++caliNr;
        }

        caliPara[it] = {tim, weight, a, b};
        return it;
      } else {
        LOGGER("Can't add %d==maxcaliNr addCali(%u,%f,%f)\n", caliNr, tim, a,
               b);
        return -1;
      }
    }

    bool removeCaliPos(int pos) {
      if (pos >= caliNr) {
        LOGGER("removeCaliPos(%d) >= caliNr(%d)\n", pos, caliNr);
        return false;
      }
      --caliNr;
      if (pos < caliNr) {
        LOGGER("removeCaliPos(%d) move new CaliNr=%d\n", pos, caliNr);
        memmove(caliPara + pos, caliPara + pos + 1,
                sizeof(caliPara[0]) * (caliNr - pos));
        updateCaliUpdated(pos);
      } else {
        LOGGER("removeCaliPos(%d) last\n", pos);
      }
      return true;
    }
    int removeCali(uint32_t tim) {
      CaliPara *last = caliPara + caliNr - 1;
      if (last->time == tim) {
        LOGGER("removeCali(%u) last\n", tim);
        do {
          --caliNr;
        } while (caliNr > 0 && caliPara[caliNr - 1].time == tim);
        return caliNr;
      }
      for (CaliPara *iter = last - 1; iter >= caliPara; --iter) {
        if (iter->time > tim)
          continue;
        if (iter->time == tim) {
          CaliPara *first = iter - 1;
          while (first >= caliPara && first->time == tim)
            --first;
          const int rmlen = iter - first;
          ++first;
          const int removedpos = first - caliPara;
          LOGGER("removeCali(%u) pos %d len=%d\n", tim, removedpos, rmlen);
          memmove(first, first + rmlen,
                  reinterpret_cast<uint8_t *>(last) -
                      reinterpret_cast<uint8_t *>(iter));
          caliNr -= rmlen;
          updateCaliUpdated(removedpos);
          return removedpos;
        }
        LOGGER("removeCali(%u) not found\n", tim);
        return iter - caliPara + 1;
      }
      return 0;
    }

    void clearLibreSendEnd(int start) {
      const int len = (int)sizeof(sendLibre) - start * sizeof(sendLibre[0]);
      LOGGER("clearLibreSendEnd(%d) sizeof(sendLibre)=%d len=%d\n", start,
             sizeof(sendLibre), len);
      if (len > 0)
        bzero(sendLibre + start, len);
    }
    void clearLibreSendAll() { bzero(sendLibre, sizeof(sendLibre)); }
    bool isLibreSend(int pos) const { return sendLibre[pos]; }
    void setLibreSend(int pos) { sendLibre[pos] = true; }
    void unSetLibreSend(int pos) { sendLibre[pos] = false; }

    bool infowrong() const {
      if (days < 10 || days > maxdays)
        return true;
      if (starttime < 1583013600)
        return true;
      if (!dupl)
        return true;
      return false;
    }

    void setauth(const uint8_t *authin, int len) {
      int newlen = std::min(len, 12);
      memcpy(streamingAuthenticationData, authin, newlen);
      if (newlen == 12)
        auth12 = true;
      else
        auth12 = false;
    }
    std::span<const uint8_t> getauth() const {
      return {streamingAuthenticationData,
              static_cast<size_t>((auth12 ? 12 : 10))};
    }
  };

  static void initInfoFile(const char *filename, uint8_t days = 14,
                           uint8_t dupl = 3,
                           uint16_t interval = defaultinterval) {
    struct stat st;
    if (stat(filename, &st) == 0 && st.st_size >= sizeof(Info)) {
      Readall<uint8_t> inf(filename);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->starttime > 1000000000 && in->days >= 10 && in->dupl > 0)
          return;
      }
    }
    Info inf = {0};
    inf.days = days;
    inf.dupl = dupl;
    inf.interval = interval;
    inf.starttime = time(nullptr);
    inf.lastscantime = inf.starttime;
    inf.temporaryStreamStart = true;
    inf.warmup = 60;
    inf.wearduration =
        static_cast<uint16_t>((days ? days : static_cast<uint8_t>(14)) * 24 *
                              60);
    inf.lastLifeCountReceived = 1;
    inf.lastHistoricLifeCountReceivedPos = 12;
    inf.pollinterval = 60.5752;
    inf.ident.len = 8;
    inf.info.len = 6;
    writeall(filename, &inf, sizeof(inf));
  }

  inline static const int blocksize = sysconf(_SC_PAGESIZE);

private:
  static constexpr uint16_t defaultinterval = 15 * 60;
  // pathconcat sensordir;
  // pathconcat scanfile;
  Mmap<unsigned char> meminfo;
  int getelsize() const {
    auto *info = getinfo();
    if (!info)
      return 0;
    return sizeof(uint32_t) + (info->dupl + 1) * sizeof(uint16_t);
  }
  Mmap<uint8_t> historydata;

  const size_t scansize;
  Mmap<ScanData> scans, polls;
  Mmap<RawData> rawpolls;
  Mmap<uint16_t> temppolls; // temperature in 0.1°C units, separate file to
                            // avoid rawpolls migration
  Mmap<std::array<uint16_t, 16>> trends;
  // static constexpr int getinfo()->dupl=3,days=15;
  const int historybytes(int perhour = 4) {
    if (!getinfo()) {
      LOGGER("%s historybytes no getinfo\n", shortsensorname()->data());
      haserror = true;
      return 0;
    }
    const auto elsize = getelsize();
    LOGAR("historybytes");
    if (isSibionics())
      return 4 * elsize;
    //   if(isDexcom()) return 4*elsize;
    // Reserve both supported Dexcom geometries before any pointer is handed to
    // a driver. A rescan can correct an old 10-day record without remapping it.
    const auto days = isDexcom()
                          ? std::max<int>(getinfo()->days, dexcom::maximumStorageDays)
                          : getinfo()->days;
    if (elsize < 10 || elsize > 20 || days < 10 || days > maxdays) {
      LOGGER("%s: historybytes error elsize=%d days=%d\n",
             shortsensorname()->data(), elsize, days);
      haserror = true;
      return 0;
    }
    int res = elsize * days * 24 * perhour;
    LOGGER("historybytes %d\n", res);
    return res;
  }
  /*
inline int getstartpos() {
  return getinfo()->startpos;
  }
inline void setstartpos(int pos) {
  getinfo()->startpos=pos;
  }
  */
public:
  bool resetdevice = false;

  std::mutex mutex;
  NightscoutHistoryProgress nightscoutHistoryProgress;
  // Serializes every write to the poll arrays and their count with the Dexcom
  // slot repair, which rewrites slots and cuts the count from a snapshot: a
  // sample stored meanwhile would be hidden or overwritten. Shared by all
  // instances, since several may map the same files. Recursive because
  // savepollallIDs wraps savepollallIDsonly. A leaf lock: nothing else is
  // acquired while it is held.
  static std::recursive_mutex &pollWriteMutex() {
    static std::recursive_mutex lock;
    return lock;
  }
  int getsensorgen() const {
    //    return getinfo()->blueinfo.sensorgen;
    const data_t *info = getpatchinfo();
    if (!info->length())
      return 0;
    return getgeneration((const char *)info->data());
  }
  bool useLibre2rootcheck() const {
    const int gen = getsensorgen();
    if (gen > 2)
      return false;
    auto *info = getinfo();
    return info && (gen == 2 || info->wearduration > 20160);
  }
  void setsensorgen() {
    /*    extern void setlastGen(int gen);
        const data_t *info=getpatchinfo();
        getinfo()->blueinfo.sensorgen=getgeneration((const char *)info->data());
     */
  }
  int getSensorgen2() const {
    if (isDexcom())
      return 0x40;
    if (isSibionics())
      return 0x10;
    if (isAccuChek())
      return 0x20;
    if (isAir())
      return careSensAirKind;
    auto *info = getinfo();
    if (info && info->interval == interval5)
      return 3;
    return 2;
  }
  char *deviceaddress() {
    auto *info = getinfo();
    return info ? info->deviceaddress : nullptr;
  }
#ifdef JUGGLUCO_APP
#ifdef SKIPTRIEDOFTEN
  std::vector<address_t> usedAddresses;
  uint32_t usedAddressesTime;
  uint32_t lastNewMatch = 0;
#endif
#endif
  const char *deviceaddress() const {
    auto *info = getinfo();
    return info ? info->deviceaddress : nullptr;
  }
  const int glucosebytes() const { return getelsize(); }
  const ScanData *getPollsData() const { return polls.data(); }
  const RawData *getRawPollsData() const { return rawpolls.data(); }
  uint16_t getRawForPoll(const ScanData *poll) const {
    if (!poll)
      return 0;
    const ptrdiff_t idx = poll - polls.data();
    if (idx >= 0 && idx < (ptrdiff_t)polls.size())
      return rawpolls[idx].raw;
    return 0;
  }
  const uint16_t *getTempPollsData() const { return temppolls.data(); }
  uint16_t getTempForPoll(int idx) const {
    if (idx >= 0 && idx < (ptrdiff_t)temppolls.size())
      return temppolls[idx];
    return 0;
  }
  bool waiting = true;
  const int32_t maxpos() const {
    if (isSibionics()) {
      return maxSIhours * perhour();
    }
    auto *info = getinfo();
    return info ? (info->days * 24 * perhour()) : 0;
  }

  int streamperhour() const {
    if (isAccuChek() || isDexcom() || isAir())
      return 12;
    else
      return 60;
  }
  int32_t maxstreampos() const {
    if (haserror)
      return 24 * 24 * 60;
    if (isSibionics1()) {
      return maxSIhours * streamperhour();
    }
    auto *info = getinfo();
    if (!info)
      return 0;
    auto days = info->days;
    if (days < 15 && !isDexcom())
      days = 15;
    return days * 24 * streamperhour();
  }
  int32_t pollStorageSize(size_t minimumRecords = 0) const {
    const auto *info = getinfo();
    const std::string_view path(sensordir.data(), sensordir.size());
    const size_t leafOffset = path.find_last_of('/') == std::string_view::npos
                                  ? 0
                                  : path.find_last_of('/') + 1;
    const bool managedSibionics =
        path.substr(leafOffset).starts_with("SIBI:");
    // Legacy Sibionics reset cycles keep appending to the same poll store.
    // Managed Sibionics shells also need to reach their day-22 reset without
    // changing the native shell's lifecycle metadata.
    const bool sibionics = (info && info->sibionics) || managedSibionics;
    const bool dexcomSensor = info && info->dexcom;
    const size_t defaultRecords =
        sibionics ? static_cast<size_t>(maxminutes)
                  : dexcomSensor ? static_cast<size_t>(dexcom::maximumStorageDays * 24 * 12)
                  : static_cast<size_t>(std::max(maxstreampos(), 0));
    // A sensor that negotiates a life longer than its shell geometry — Ottai's
    // 15-day rating extending to 28/30 — outgrows the poll map mid-wear:
    // maxstreampos() stops at info->days (floor 15), so on day 15 lifeCount
    // reaches pollStorageCapacity(), validPollIndex() starts refusing, and every
    // live write is dropped without a trace. setSensorWearDays deliberately
    // leaves info->days alone because an already-open mapping cannot move, so
    // take the negotiated duration into account here instead: storage geometry
    // is only ever recomputed in the constructor, where extending the file is
    // safe and repairPollMetadata() preserves the records already written.
    const size_t wearRecords =
        (!sibionics && !dexcomSensor && info && info->wearduration2)
            ? (static_cast<size_t>(info->wearduration2) *
               static_cast<size_t>(std::max(streamperhour(), 1))) /
                  60u
            : 0u;
    return static_cast<int32_t>(
        std::min(std::max({defaultRecords, wearRecords, minimumRecords,
                     // Grow earlier Libre 3 preview files only in the constructor. Existing
                     // mapped pointers stay valid for their entire process lifetime.
                     info && info->managedFamilyCode() == 9u ? size_t{32 * 24 * 60} : size_t{0}}),
                 static_cast<size_t>(std::numeric_limits<int32_t>::max())));
  }
  size_t pollStorageCapacity() const {
    if (!polls.data() || !rawpolls.data() || !temppolls.data())
      return 0;
    return std::min({polls.size(), rawpolls.size(), temppolls.size()});
  }
  bool validPollIndex(int64_t index) const {
    return index >= 0 &&
           static_cast<uint64_t>(index) < pollStorageCapacity();
  }
  int streamingIsEnabled() const {
    auto *info = getinfo();
    return info ? info->streamingIsEnabled : 0;
  }
  void setbluetoothOn(int val) {
    auto *info = getinfo();
    if (info)
      info->streamingIsEnabled = val;
  }
  uint32_t getfirsttime() const {
    if (isLibre() || isAir()) {
      uint32_t locfirstpos = getstarthistory() + 1;
      for (int pos = locfirstpos, end = std::min(getAllendhistory(), maxpos());
           pos < end; pos++) {
        int16_t id = getid(pos);
        uint32_t tim = timeatpos(pos);
        if (id && tim)
          return tim;
      }
      LOGGER("%s: no history\n", shortsensorname()->data());
    }

    return firstpolltime();
  }
  /*void checkhistory(std::ostream &os) {
      int interval=getinterval();
      int minhistinterval=interval/60;
      uint32_t locfirstpos=getstarthistory()+1;
      int som=0;
      for(int
     pos=locfirstpos,end=std::min(getAllendhistory(),maxpos()),loclastpos=locfirstpos;pos<end;pos++)
     { int16_t id =getid(pos); uint32_t nu=timeatpos(pos); if(id&&nu) { auto
     prevtime=timeatpos(loclastpos); if(prevtime) { if(int64_t
     times=pos-loclastpos;times!=0) { uint32_t totdif=nu-(int64_t)prevtime-
     times*interval; int dif= totdif/times; som+=totdif; if(abs(dif)>60) {
                          os<<dif<<" difference at pos "<<pos;
                          if(times>1)
                              os<<times<<" times"<<std::endl;
                          else
                              os<<std::endl;
                          }
                      }
                  }
              if(id!=pos*minhistinterval)
                  os<<"pos="<<pos<<"id="<<id<<"!="<<pos*minhistinterval<<std::endl;
              loclastpos    =pos;
              }
          }

      os<<"total difference: "<<som<<" seconds "<<som/60.0<<"
     minutes"<<std::endl;

      }
     */
  int getinterval() const {
    auto *info = getinfo();
    if (info && info->interval)
      return info->interval;
    return defaultinterval;
  }
  int getmininterval() const { return getinterval() / 60; }

  const int perhour() const { return 60 / getmininterval(); }
  int getweardurationMIN() const {
    auto *info = getinfo();
    if (!info)
      return 14 * 24 * 60;
    // A managed Libre 3 shell is a Libre 2 by elimination, but its wear is in
    // wearduration2 (setWearDays). Until that is written the field still holds
    // ident.len, which it shares storage with, and the shell's own 14 days hold.
    const bool negotiated = isManagedLibre3() && info->wearduration2 >= 24 * 60;
    const int wear = !negotiated && (isLibre2() || isDexcom() || isAccuChek() || isAir())
                         ? info->wearduration
                         : info->wearduration2;
    if (isAiDex()) {
      if (wear)
        return wear;
      if (info->days >= 10 && info->days <= maxdays)
        return info->days * 24 * 60;
      return 15 * 24 * 60;
    }
    if (wear)
      return wear;
    return 14 * 24 * 60;
  }
  int getweardurationSEC() const { return getweardurationMIN() * 60; }

  int getDexWearMinutes() const {
    const auto *info = getinfo();
    return info && info->wearduration == dexcom::wearMinutes(15)
               ? dexcom::wearMinutes(15) : dexcom::wearMinutes(10);
  }
  int getmaxdexcount() const { return dexcom::maximumCount(getDexWearMinutes()); }
  int getDexMaxSecs() const { return dexcom::maximumSeconds(getDexWearMinutes()); }

  int getWarmupMIN() const {
    auto *info = getinfo();
    if (!info)
      return 60;
    if (isDexcom()) {
      // A record saved before the 15-day window was known still stores 30;
      // derive the model's warm-up from the stored wear duration.
      const int stored = info->warmup ? info->warmup : 60;
      return dexcom::upgradedWarmupMinutes(stored, getDexWearMinutes());
    }
    const int warmup = (isLibre2() || isAccuChek() || isAir())
                           ? info->warmup
                           : info->warmup2;
    if (warmup)
      return warmup;
    return 60;
  }
  int getWarmupSEC() const { return getWarmupMIN() * 60; }
  uint32_t officialendtime() const {
    return getSessionStarttime() + getweardurationSEC();
  }
  int expectedWearDuration() const {
    if (isSibionics()) {
      if (getinfo()->notchinese) {
        switch (siSubtype()) {
        case 1:
          return 1966080;
        default:
          return 1972800;
        }
      };
      return (maxSIhours * 60 - 19) * 60;
    }
    if (isLibre3() || isManagedLibre3() || isAccuChek() || isAir())
      return getweardurationSEC();
    return getweardurationSEC() + 12 * 60 * 60;
  }
  uint32_t expectedEndTime() const {
    return getSessionStarttime() + expectedWearDuration();
  }

  uint32_t getmaxtime() const {
    auto *info = getinfo();
    if (!info)
      return 0;
#if 1
    const int hours = isSibionics1()
                          ? maxSIhours
                          : ((isAccuChek() ? maxdaysAccu : info->days) * 24);
#else
    const int hours =
        isSibionics1() ? maxSIhours
                       : ((isAccuChek() ? maxdaysAccu : info->days + 1) * 24);
#endif
    // info->days is the shell's storage geometry — 14 for a direct-stream
    // shell seeded before its lifetime was known — while a longer activated
    // lifetime only ever lands in wearduration2 (setSensorWearDays). Where the
    // two disagree the longer one is the real end; otherwise checkinfo()
    // retires a 28-day sensor on day 14 and it silently leaves the watch feed.
    // Only AiDex, Libre3 and direct-stream shells carry wearduration2, and for
    // the first two it never exceeds days*24*60, so this is a no-op there.
    int minutes =
        std::max(hours * 60, static_cast<int>(info->wearduration2));
    // A day past the rated wear, as mkdatabase3's records have it: the sensor
    // decides when it stops, and its last minutes arrive after its nominal end.
    // Without this checkinfo() retires a sensor that is still sending.
    if (isManagedLibre3())
      minutes += 24 * 60;
    uint32_t maxtime = minutes * 60 + getSessionStarttime();

    // ARCHITECTURAL FIX: Support Custom Calibration for aged sensors.
    // If user enabled Custom Calibration (index != 0), we allow the sensor to
    // remain active even if physically expired, to enable history backfill and
    // analysis.
    if (info->useCustomCalibration) {
      time_t now = ::time(nullptr);
      if (maxtime < now) {
        // Sensor is expired but Custom Cal is active. Extend logical life.
        return (uint32_t)now + 7 * 24 * 3600;
      }
    }
    return maxtime;
  }
  uint32_t getstarttime() const {
    auto *info = getinfo();
    return info ? info->starttime : 0;
  }
  uint32_t getSessionStarttime() const {
    const auto *info = getinfo();
    if (!info)
      return 0;
    return info->aidex && info->aidexSessionStart ? info->aidexSessionStart : info->starttime;
  }
  int32_t getstarthistory() const {
    auto *info = getinfo();
    return info ? info->starthistory : 0;
  }
  inline void setstarthistory(int pos) {
    LOGGER("setstarthistory(%d)\n", pos);
    auto *info = getinfo();
    if (info && pos != info->starthistory) {
      info->starthistory = pos;
      setsendhiststart();
    }
  }
  /*
int32_t getendhistory() const {
  return getinfo()->endhistory;
  } */
  int32_t getAllendhistory() const {
    return std::max(getStreamendhistory(), getScanendhistory());
  }
  int getStreamendhistory() const { return getinfo()->endStreamhistory; }
  int getScanendhistory() const { return getinfo()->endhistory; }
  uint32_t getlasttime() const { return timeatpos(getAllendhistory() - 1); }
  inline int getlastpos(int pos) {
    if (pos < getinfo()->starthistory)
      getinfo()->starthistory = pos;
    return getinfo()->endhistory;
  }
  inline void setendhistory(int pos) { getinfo()->endhistory = pos; }
  inline void setendStreamhistory(int pos) {
    getinfo()->endStreamhistory = pos;
  }
  inline void setendScanhistory(int pos) { getinfo()->endhistory = pos; }

  inline const uint8_t *elstart(int pos) const {
    return &historydata[pos * getelsize()];
  }
  inline uint8_t *elstart(int pos) { return &historydata[pos * getelsize()]; }

  Glucose *getglucose(int pos) {
    return reinterpret_cast<Glucose *>(&historydata[pos * getelsize()]);
  };

  const Glucose *getglucose(int pos) const {
    return reinterpret_cast<const Glucose *>(&historydata[pos * getelsize()]);
  };

  template <int N>
  void saveel(int pos, time_t tin, uint16_t id, uint16_t const (&glu)[N]) {
    int idpos = int(round(id / (double)getmininterval()));
    if (pos != idpos) {
      LOGGER("GLU: saveel %d!=%d\n", pos, idpos);
      return;
    }
    Glucose *item = getglucose(pos);
    uint32_t newtime = static_cast<uint32_t>(tin);
    *item = {.time = newtime, .id = id};
    memcpy(item->glu, glu, N * sizeof(*glu));
  }

  bool savenewhistory(int pos, int lifeCount, uint16_t mgL) {
    /*
        if(!timelastcurrent) {
             return false;
             } */
    Glucose *item = getglucose(pos);
    if (item->id == lifeCount && item->glu[1] == mgL) {

#ifndef NOLOG
      const auto wastime = lifeCount2time(lifeCount);
      LOGGER("savenewhistory(%d,%d,%.1f) known %s", pos, lifeCount,
             mgL / convfactor, ctime(&wastime));
#endif
      return false;
    }
    const auto wastime = lifeCount2time(lifeCount);
    item->time = wastime;
    item->id = lifeCount;
    item->glu[1] = mgL;
    LOGGER("savenewhistory(%d,%d,%.1f) %s", pos, lifeCount, mgL / convfactor,
           ctime(&wastime));
    //        saveel(pos,wastime,lifeCount, {0,mgL});
    return true;
  }
#ifdef DEXCOM
  void saveDexFuture(int frompos, uint32_t fromtime,
                     int mgdL) { // 20 minutes later
    if (mgdL > 401 || mgdL < 39) {
      LOGGER("saveDexFuture %d invalid %d mg/dL\n", frompos, mgdL);
      return;
    }
    constexpr const int minfuture = 10;
    const int pos = frompos + minfuture / 5;
#ifdef NOLOG
    const uint32_t
#else
    const time_t
#endif
        wastime = fromtime + minfuture * 60;

    Glucose *item = getglucose(pos);
    item->time = wastime;
    item->id = pos;
    item->glu[1] = mgdL * 10;
    setendhistory(pos + 1);

    LOGGER("saveDexFuture %d %.1f  %s", pos, (mgdL * 10) / convfactor,
           ctime(&wastime));
  }
#endif

  uint32_t timeatpos(int pos) const {
    const Glucose *gl = getglucose(pos);
    if (!gl->valid())
      return 0;
    return gl->gettime();
    ;
    //    return *((const uint32_t *)elstart(pos));
  }
  uint32_t rawglucose(int pos) const {
    return *(
        (const uint16_t *)(elstart(pos) + sizeof(uint32_t) + sizeof(uint16_t)));
  }
  uint32_t sputnikglucose(int pos) const {
    return *((const uint16_t *)(elstart(pos) + sizeof(uint32_t) +
                                2 * sizeof(uint16_t)));
  }
  //    uint8_t *memstart=&historydata[pos*getelsize()];

  int gettimepos(uint32_t time) const {
    return (int)round(((double)time - getinfo()->starttime) /
                      getinfo()->interval);
  }
  int getfirstnotbeforetime(uint32_t time) const {
    const int pos = gettimepos(time);
    int newpos = pos;
    const int start = getstarthistory();
    const int end = getAllendhistory();
    if (newpos < start) {
      newpos = start;
    } else {
      if (newpos > end) {
        if (end <= 0)
          newpos = 0;
        else
          newpos = end - 1;
      }
    }
    LOGGER("getfirstnotbeforetime start=%d end=%d newpos=%d\n", start, end,
           newpos);
    for (; newpos > start; --newpos) {
      const Glucose *gl = getglucose(newpos);
      if (!gl->valid())
        continue;
      if (gl->gettime() < time)
        break;
    }
    for (; newpos < end; ++newpos) {
      const Glucose *gl = getglucose(newpos);
      if (!gl->valid())
        continue;
      if (gl->gettime() >= time)
        break;
    }
#ifndef NOLOG
    LOGGER("getfirstnotbeforetime newpos=%d\n", newpos);
    time_t tim = time;
    time_t gltime;
    const Glucose *gl;
    if (newpos < end && (gl = getglucose(newpos)) && gl->valid())
      gltime = gl->gettime();
    else
      gltime = 0;
    char glbuf[27], buf[27];
    LOGGER("getfirstnotbeforetime pos=%d newpos=%d time=%.24s lastbefore %s",
           pos, newpos, ctime_r(&gltime, glbuf), ctime_r(&tim, buf));
#endif
    return newpos;
  }

  uint16_t getatpos(int pos, int field) const {
    const uint16_t *d = (const uint16_t *)(historydata + pos * getelsize());
    return d[field];
  }
  uint16_t getid(int pos) const {
    if (pos <= 0) {
      return 0;
    }
    return getatpos(pos, 2);
  }
  static constexpr int glinel = 6;
  uint16_t &glucose(int pos, int kind) {
    uint16_t *glus = (uint16_t *)(historydata + pos * getelsize() + glinel);
    return glus[kind];
  }

  static float tommolL(uint16_t raw) { return (float)raw / convfactor; }
  void dumpdata(std::ostream &os, uint32_t locfirstpos, uint32_t loclastpos) {
    os << std::fixed << std::setprecision(1);
    for (auto pos = locfirstpos; pos < loclastpos; pos++) {
      os << timeatpos(pos) << "\t" << getid(pos) << "\t" << sputnikglucose(pos)
         << "\t" << rawglucose(pos) << std::endl;
    }
  }
  void exporttsv(const char *file) {
    std::ofstream uit(file);
    dumpdata(uit, getstarthistory(), getAllendhistory());
    uit.close();
  }

  bool infowrong() const { return getinfo()->infowrong(); }

public:
  static inline constexpr uint32_t bluestartunknown = 97812u;
  void setnobluetooth() { getinfo()->bluestart = bluestartunknown; }
  bool hasbluetooth() const { return getinfo()->bluestart != bluestartunknown; }
  bool canusestreaming() const {
    return isAccuChek() || isSibionics() || isLibre3() || isAir() ||
           hasbluetooth() || isDexcom();
    //    return  hasbluetooth();
  }
  const std::string_view othershortsensorname() const {
    if (isManagedLibre3())
      return sensid();
    if (isSibionics()) {
      if (siSubtype() != 3) {
        const char *name = (char *)&getinfo()->siToken;
        if (*name)
          return {name, 11};
      }
    } else {
      if (isDexcom()) {
        return {sensordir.data() + sensordir.length() - 12, 12};
      }
    }
    return {sensordir.data() + sensordir.length() - 11, 11};
  }
  [[nodiscard]] const std::array<uint8_t, 4> getDexPin() const {
    return *reinterpret_cast<const std::array<uint8_t, 4> *>(
        sensordir.data() + sensordir.length() - 4);
  }
  [[nodiscard]] std::string_view sensid() const {
    size_t last_slash = sensordir.find_last_of('/');
    if (last_slash != std::string::npos) {
      return std::string_view(sensordir.data() + last_slash + 1,
                              sensordir.length() - last_slash - 1);
    }
    return sensordir;
  }
  typedef std::array<char, 11> sensorname_t;
  static std::array<char, 12> padshortname(std::string_view dir) {
    std::array<char, 12> out{};
    const size_t slash = dir.find_last_of('/');
    const std::string_view id =
        slash == std::string_view::npos ? dir : dir.substr(slash + 1);
    if (id.size() < sizeof(sensorname_t))
      std::copy(id.begin(), id.end(), out.begin());
    return out;
  }
  [[nodiscard]] const sensorname_t *shortsensorname() const {
    std::string_view sid = sensid();
    if (sid.length() >= 2 && sid[0] == 'X' && sid[1] == '-') {
      return reinterpret_cast<const sensorname_t *>(sid.data());
    }
    // The open Libre 3 driver names its shell by the nine-character serial.
    // The path's last 11 characters would be "s/0D1234ABC", which the web
    // server's ids, Clone's serial and the Java name getters all passed on.
    if (paddedshortname[0] && getinfo() && isManagedLibre3())
      return reinterpret_cast<const sensorname_t *>(paddedshortname.data());
    return reinterpret_cast<const sensorname_t *>(sensordir.data() +
                                                  sensordir.length() - 11);
  }
  typedef std::array<char, 16> longsensorname_t;
  [[nodiscard]] const longsensorname_t *sensorname() const {
    return reinterpret_cast<const longsensorname_t *>(sensordir.data() +
                                                      sensordir.length() - 16);
  }
  [[nodiscard]] std::string_view showsensorname() const {
    if (!isSibionics()) {
      if (isLibre3())
        return std::string_view(sensordir.data() + sensordir.length() - 9, 9);
      if (isAiDex() || isManagedLibre3())
        return sensid();
      if (isAir())
        return std::string_view(sensordir.data() + sensordir.length() - 12, 12);
    }
    std::string_view sid = sensid();
    if (sid.length() == 11)
      return sid;
    return std::string_view(shortsensorname()->data(), 11);
  }
  /*
static int getgeneration(const char *info) {
  return 2;
  } */
  static int getgeneration(const char *info) {
    const int i = info[2] >> 4;
    const int i2 = info[2] & 0xF;
    if (i == 3) {
      if (i2 < 9) {
        return 1;
      }
      return 2;
    } else if (i == 7) {
      if (i2 < 4) {
        return 1;
      }
      return 2;
    }
    return 0;
  }

  static bool mkdatabase(string_view sensordir, time_t start, const char *uid,
                         const char *infodat, const timevalues *timesptr,
                         uint8_t dupl = 3, uint32_t bluestart = 0,
                         const char *blueinfo = nullptr,
                         uint16_t secinterval = defaultinterval) {
    const uint16_t wear = timesptr->wear;
    const uint8_t days = wear / (60 * 24) + 1;

    LOGGER("mkdatabase %s,%s", sensordir.data(), ctime(&start));
    int gen = getgeneration(infodat);
    //    pathconcat  sensordir{basedir,sensorid};
    mkdir(sensordir.data(), 0700);
    //    string_view prob{sensordir};
    pathconcat infoname(sensordir, infopdat);
    if (access(infoname, F_OK) != -1) {
      Readall<uint8_t> inf(infoname);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->starttime > 1590000000 && in->dupl > 0 && in->info.len == 6)
          return false;
      }
    }
    Info inf{.starttime = (uint32_t)start,
             .lastscantime = inf.starttime,
             .starthistory = 0,
             .endhistory = 0,
             .scancount = 0,
             .startid = 0,
             .interval = secinterval,
             .dupl = dupl,
             .days = days,
             .warmup = timesptr->warmup,
             .wearduration = wear,
             .pollcount = 0,
             .lockcount = 0,
             .resetModeStartTime = 0};
    inf.ident.len = 8;
    //        memcpy(&inf.ident.data,uid,8);
    memcpy(inf.ident.data, uid, 8);
    inf.info.len = 6;
    memcpy(inf.info.data, infodat, 6);

    inf.bluestart = bluestart ? bluestart : start;
    //    inf.blueinfo.sensorgen=gen;
    if (gen != 2) {
      inf.blueinfo.len = 6;
      if (blueinfo)
        memcpy(inf.blueinfo.data, blueinfo, 6);
      else {
        memcpy(inf.blueinfo.data, infodat, 4);
        inf.blueinfo.data[4] = 0;
        inf.blueinfo.data[5] = 0;
      }
    }
    writeall(infoname, &inf, sizeof(inf));
    settings->data()->haslibre2 = true;
    return true;
  }
  /*
  E007-0M0063KNUJ0
  E07A-XX068ZMRF18
  E07A-000T3YL1R50
  */
  bool isSibionics() const { return getinfo()->sibionics; }
  bool isSibionics1() const {
    return isSibionics() && !(getinfo()->notchinese && siSubtype() == 3);
  }
  bool isSibionics2() const {
    return isSibionics() && getinfo()->notchinese && siSubtype() == 3;
  }

  // ===== RESET MODE API (Single Point of Control) =====
  // Enter reset mode - call when starting custom cal reset
  void enterResetMode() {
    getinfo()->resetModeStartTime = (uint32_t)time(nullptr);
    LOGSTRING("Reset mode entered\n");
  }

  // Exit reset mode - call on factory reset or explicit clear
  void exitResetMode() {
    getinfo()->resetModeStartTime = 0;
    LOGSTRING("Reset mode exited\n");
  }

  // Check if in reset mode.
  // Reset mode is cleared ONLY by:
  //   1. exitResetMode() called explicitly from eu.cpp/process.cpp when
  //      savestream() stores data with a timestamp near current time
  //   2. 30-minute timeout fallback (prevents permanent stuck state)
  //
  // Previously this also auto-cleared when lastused() was within 5 min of
  // now ("gap-close" heuristic). That was wrong because SiContext::reset()
  // does NOT zero pollcount, so getlastpolltime() returns the OLD pre-reset
  // entry's recent timestamp, causing isInResetMode() to auto-clear
  // immediately while replay is still in progress.
  bool isInResetMode() const {
    uint32_t start = getinfo()->resetModeStartTime;
    if (!start)
      return false;

    // Edit 84: Timeout fallback — prevent permanent stuck state.
    // Native mode replay of 18K+ points completes in seconds. If reset mode
    // has been active for >30 minutes, something went wrong (cascade/race).
    // Clear it so the sensor can resume normal operation.
    time_t now = time(nullptr);
    time_t elapsed = now - start;
    if (elapsed > 30 * 60) {
      const_cast<Info *>(getinfo())->resetModeStartTime = 0;
      LOGSTRING("Reset mode auto-expired (30 min timeout)\n");
      return false;
    }

    return true;
  }
  // ===== END RESET MODE API =====

  bool isDexcom() const { return getinfo()->dexcom; }
  bool isLibre3() const {
    return !isAccuChek() && !isSibionics() && !isDexcom() && !isAir() &&
           (getinfo()->interval == interval5);
  }
  bool isLibre2() const {
    return !(isAccuChek() || isSibionics() || isDexcom() || isAir() ||
             getinfo()->interval == interval5);
  }
  // The open Libre 3 driver writes a managed stream shell (family 9), not the
  // removed proprietary driver's five-minute record, so isLibre3() is false
  // for it and isLibre2() true by elimination. LibreView asks the two below,
  // which keep such a sensor on the Libre 3 upload.
  static constexpr unsigned managedLibre3Family = 9u;
  bool isManagedLibre3() const {
    return !isLibre3() && getinfo()->managedFamilyCode() == managedLibre3Family;
  }
  bool libreviewLibre3() const { return isLibre3() || isManagedLibre3(); }
  bool libreviewLibre2() const { return isLibre2() && !isManagedLibre3(); }
  // The activation (Unix seconds) the Kotlin driver counts lifeCount from. A
  // managed Libre 3 never takes the Libre 2 upload, the only other user of
  // libreStarttime, so the field holds it (setManagedLibre3Activation).
  uint32_t managedLibre3Activation() const {
    return isManagedLibre3() ? getinfo()->libreStarttime : 0u;
  }
  // The stored minute at this sensor lifeCount, or nullptr.
  const ScanData *managedLibre3Minute(int lifeCount) const {
    const uint32_t activation = managedLibre3Activation();
    const uint32_t start = getinfo()->starttime;
    if (!activation || !start || lifeCount < 0)
      return nullptr;
    const uint32_t time = activation + static_cast<uint32_t>(lifeCount) * 60u;
    if (time < start)
      return nullptr;
    const int index = static_cast<int>((time - start) / 60u);
    if (index < static_cast<int>(getinfo()->pollstart) || index >= pollcount())
      return nullptr;
    const ScanData *el = beginpolls() + index;
    if (!el->valid(0))
      return nullptr;
    const uint32_t stored = el->gettime();
    if (stored + 30u < time || stored > time + 30u)
      return nullptr;
    return el;
  }
  uint32_t newestPollTime() const {
    const ScanData *first = beginpolls();
    for (int index = pollcount() - 1, low = std::max<int>(getinfo()->pollstart, index - 60);
         index >= low; --index) {
      if (first[index].valid(0))
        return first[index].gettime();
    }
    return 0u;
  }
  bool isLibre() const {
    return !(isSibionics() || isDexcom() || isAccuChek() || isAir());
  }
  // A Libre 1/2 keeps the patch info it gave over NFC at activation. A
  // managed driver's direct stream shell (Ottai, Anytime, Medtrum, iCan, a
  // follower...) is Libre 2 by elimination, but its patch info is all zero.
  bool hasLibrePatchInfo() const {
    for (const signed char byte : getinfo()->info.data) {
      if (byte != 0)
        return true;
    }
    return false;
  }
  // The plain record a watch builds for a phone's sensor from mirrored
  // readings alone: no driver of its own and nothing but polls. Anything with
  // a driver flag, patch info, scans or history belongs to a sensor this
  // device really holds.
  bool isMirrorShell() const {
    const auto *info = getinfo();
    return info && isLibre2() && !isAiDex() && !hasLibrePatchInfo() &&
           !info->scancount && !info->endhistory;
  }
  bool hasTemporaryStreamOrigin() const {
    const auto *info = getinfo();
    // An older writer can change the origin without clearing the new bit.
    // Retain every populated grid and any origin that no longer matches the
    // shell's initialization timestamp.
    return info && info->temporaryStreamStart &&
           info->starttime == info->lastscantime && !info->pollcount &&
           !info->pollstart && !info->scancount && !info->endhistory &&
           !info->endStreamhistory && !isDexcom() && !isSibionics() &&
           !isAccuChek() && !isAir() && !isLibre3() && !hasLibrePatchInfo();
  }
  bool isAccuChek() const { return getinfo()->accuChek; }
  bool isAiDex() const { return getinfo()->aidex; }
  int aidexPollSlot(uint32_t timestamp) {
    auto *info = getinfo();
    if (!info->aidexSlotPolicyKnown) {
      // Older records lack the policy bit. Only a sample in the second half
      // of a minute can distinguish the mirror and driver grids.
      bool floorSlots = false;
      bool nearestSlots = false;
      for (int index = info->pollstart, count = pollcount(); index < count; ++index) {
        const auto &sample = polls[index];
        if (sample.getmgdL() <= 0 || sample.t < info->starttime)
          continue;
        const auto elapsed = sample.t - info->starttime;
        if (elapsed % 60 >= 30) {
          const int minute = elapsed / 60;
          floorSlots |= minute == index;
          nearestSlots |= minute + 1 == index;
        }
      }
      info->aidexMirrorGrid = floorSlots && !nearestSlots;
      info->aidexSlotPolicyKnown = true;
    }
    const auto elapsed = static_cast<uint64_t>(timestamp - info->starttime);
    return (elapsed + (info->aidexMirrorGrid ? 0 : 30)) / 60;
  }
  bool isAir() const { return getinfo()->air; }
  int streaminterval() const {
    const int res = (isDexcom() || isAccuChek() || isAir()) ? 5 : 1;
    return res;
  }
  /*
bool libreviewable() const {
  return !isLibre3()&&pollcount();
  } */

  static constexpr uint16_t interval5 = 5 * 60;
#ifdef LIBRE3
  static bool mkdatabase3(string_view sensordir, time_t start, uint32_t pin,
                          const char *address, uint16_t warmup,
                          uint16_t wearduration) {
    LOGGER("mkdatabase3 warmup=%d wearduration=%d %s,%s", warmup, wearduration,
           sensordir.data(), ctime(&start));
    mkdir(sensordir.data(), 0700);
    pathconcat infoname(sensordir, infopdat);
    if (access(infoname, F_OK) != -1) {
      Readall<uint8_t> inf(infoname);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->starttime > 1590000000 && in->dupl > 0 &&
            in->interval == interval5)
          return false;
      }
    }
    constexpr const int minperday = 60 * 24;
    const uint8_t days = (wearduration + minperday - 1) / minperday + 1;
    LOGGER("mkdatabase days=%d\n", days);
    Info inf{.starttime = (uint32_t)start,
             .lastscantime = (uint32_t)time(nullptr),
             .starthistory = 0,
             .endhistory = 0,
             .scancount = 0,
             .startid = 0,
             .interval = interval5,
             .dupl = 3,
             .days = days,
             .pin = pin,
             .lastLifeCountReceived = 1,
             .wearduration2 = wearduration,
             .warmup2 = static_cast<uint8_t>(warmup),
             .pollcount = 0,
             .lockcount = 0};
    if (address)
      strcpy(inf.deviceaddress, address);
    else
      inf.deviceaddress[0] = '\0';

    writeall(infoname, &inf, sizeof(inf));

    settings->data()->haslibre3 = true;

    return true;
  }
#endif
#ifdef SIBIONICS
  static bool mkdatabaseSI(string_view sensordir, string_view sensorgegs,
                           uint32_t now, bool hasnum) {
    LOGGER("mkdatabaseSI %s,%s\n", sensordir.data(), sensorgegs.data());
    mkdir(sensordir.data(), 0700);
    pathconcat infoname(sensordir, infopdat);
    if (access(infoname, F_OK) != -1) {
      Readall<uint8_t> inf(infoname);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->pollcount && in->starttime > 1700000000 && in->dupl > 0 &&
            in->sibionics)
          return false;
      }
    }
    uint32_t start = now;
    // TODO other days
    //  const bool sib2=sensorgegs.size()==59;

    Info inf{.starttime = (uint32_t)start,
             .lastscantime = (uint32_t)start,
             .starthistory = 0,
             .endhistory = 0,
             .scancount = 0,
             .startid = 0,
             .interval = interval5,
             .dupl = 3,
             .days = maxdaysSI,
             .sibionics = true,
             .lastLifeCountReceived = 0,
             .siType = 0,
             .pollcount = 0,
             .pollinterval = 88.0,
             .lockcount = 1,
             .autoResetDays = 20};
    inf.siIdlen = sensorgegs.size();
    memcpy(inf.siId, sensorgegs.data(), inf.siIdlen);
    if (hasnum) {
      memcpy(inf.siBlueToothNum, sensordir.end() - 11, 8);
    } else {
      memcpy(inf.siBlueToothNum, &sensorgegs[28], 8);
    }
    inf.siBlueToothNum[8] = '\0';
    LOGGER("siBlueToothNum=%s\n", inf.siBlueToothNum);

    writeall(infoname, &inf, sizeof(inf));

    return true;
  }
#endif
  static bool mkdatabaseAccu(string_view sensordir, string_view sensorgegs,
                             uint32_t now) {
    LOGGER("mkdatabaseAccu %s,%s\n", sensordir.data(), sensorgegs.data());
    mkdir(sensordir.data(), 0700);
    pathconcat infoname(sensordir, infopdat);
    if (access(infoname, F_OK) != -1) {
      Readall<uint8_t> inf(infoname);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->pollcount && in->starttime > 1700000000 && in->dupl > 0 &&
            in->accuChek)
          return false;
      }
    }
    uint32_t start = now;
    //    Info
    //    inf{.starttime=(uint32_t)0,.lastscantime=(uint32_t)start,.starthistory=0,.endhistory=0,.scancount=0,.startid=0,.interval=interval5,.dupl=3,.days=maxdaysAccu
    //    ,.warmup=60,.wearduration=20160,.lastLifeCountReceived=1,.accuChek=true,.pollcount=0};
    Info inf{.starttime = (uint32_t)start,
             .lastscantime = (uint32_t)start,
             .starthistory = 0,
             .endhistory = 0,
             .scancount = 0,
             .startid = 0,
             .interval = interval5,
             .dupl = 3,
             .days = maxdaysAccu,
             .warmup = 60,
             .wearduration = 20160,
             .lastLifeCountReceived = 1,
             .pollcount = 0,
             .accuChek = true};
    inf.siIdlen = sensorgegs.size();
    memcpy(inf.siId, sensorgegs.data(), inf.siIdlen);
    writeall(infoname, &inf, sizeof(inf));

    return true;
  };
  static bool mkdatabaseAir(string_view sensordir, const careSenseAirScan_t &scan,
                            uint32_t now) {
    LOGGER("mkdatabaseAir %s\n", sensordir.data());
    mkdir(sensordir.data(), 0700);
    pathconcat infoname(sensordir, infopdat);
    if (access(infoname, F_OK) != -1) {
      Readall<uint8_t> inf(infoname);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->pollcount && in->starttime > 1700000000 && in->dupl > 0 &&
            in->air)
          return false;
      }
    }
    Info inf{.starttime = now,
             .lastscantime = now,
             .starthistory = 0,
             .endhistory = 0,
             .scancount = 0,
             .startid = 0,
             .interval = interval5,
             .dupl = 3,
             .days = maxdaysAir,
             .warmup = 30,
             .wearduration = 21600,
             .lastLifeCountReceived = 1,
             .pollcount = 0,
             .lockcount = 0,
             .air = true};
    inf.airData = scan;
    writeall(infoname, &inf, sizeof(inf));
    return true;
  }

#ifdef DEXCOM
  // sensorStart: when the sensor was started, if another device that read it
  // knows; 0 when unknown, and the first reading sets it. Every slot index is
  // counted from it.
  static bool mkdatabaseDex(string_view sensordir, string_view sensorgegs,
                            uint32_t now, int wearDays = 10,
                            uint32_t sensorStart = 0) {
    if ((wearDays != 10 && wearDays != 15) || sensorgegs.size() > sizeof(Info::siId))
      return false;
    LOGGER("mkdatabaseDex %s payload length=%zu\n", sensordir.data(), sensorgegs.size());
    mkdir(sensordir.data(), 0700);
    pathconcat infoname(sensordir, infopdat);
    if (access(infoname, F_OK) != -1) {
      Readall<uint8_t> inf(infoname);
      if (inf.data() && inf.size() >= sizeof(Info)) {
        const Info *in = reinterpret_cast<const Info *>(inf.data());
        if (in->pollcount && in->starttime > 1700000000 && in->dupl > 0 &&
            in->dexcom)
          return false;
      }
    }
    const uint32_t start =
        sensorStart && sensorStart <= now ? sensorStart : now;
    Info inf{.starttime = start,
             .lastscantime = now,
             .starthistory = 0,
             .endhistory = 0,
             .scancount = 0,
             .startid = 0,
             .interval = interval5,
             .dupl = 3,
             .dexcom = true,
             .days = static_cast<uint8_t>(wearDays + 2),
             .warmup = static_cast<uint16_t>(dexcom::warmupMinutes(wearDays)),
             .wearduration = static_cast<uint16_t>(dexcom::wearMinutes(wearDays)),
             .lastLifeCountReceived = 1,
             .pollcount = 0};
    inf.siIdlen = sensorgegs.size();
    memcpy(inf.siId, sensorgegs.data(), inf.siIdlen);
    if (!writeall(infoname, &inf, sizeof(inf))) {
      unlink(infoname); // a truncated info.dat must not read as a record
      return false;
    }

    //        settings->data()->balanced_priority=false;
    //       settings->data()->android13=true;
    return true;
  }

#endif
  /*
bool bluetoothfirst() const {
  return !getinfo()->blueinfo.data[4]&&!getinfo()->blueinfo.data[5];
  }*/
  const std::pair<uint32_t, const data_t *> getbluedata() const {
    if (getinfo()->bluestart == 0)
      return {getinfo()->starttime,
              reinterpret_cast<const data_t *>(&getinfo()->info)};

    return {getinfo()->bluestart,
            reinterpret_cast<const data_t *>(&getinfo()->blueinfo)};
  }
  static constexpr char blueback[] = "bluetooth.bak";
  bool setbluetooth(uint32_t start, const signed char *infoin) {
    pathconcat backup(sensordir, blueback);
    Create file(backup.data());
    if (file < 0)
      return false;
    if (write(file, &getinfo()->bluestart, 4) != 4 ||
        write(file, getinfo()->blueinfo.data, 6) != 6)
      return false;
    getinfo()->bluestart = start;
    getinfo()->blueinfo.len = 6;
    memcpy(getinfo()->blueinfo.data, infoin, 6);
    return true;
  }
  bool bluetoothback() {
    Readall all(blueback);
    const char *data = all.data();
    if (!data)
      return false;
    unlink(blueback);
    memcpy(&getinfo()->bluestart, data, 4);
    memcpy(getinfo()->blueinfo.data, data + 4, 6);
    return true;
  }

  std::atomic<int> usage_count{0};
  void incUsage() {
    usage_count++;
    LOGGER("incUsage %p count=%d\n", this, usage_count.load());
  }
  void decUsage() {
    usage_count--;
    LOGGER("decUsage %p count=%d\n", this, usage_count.load());
  }

  bool unused() const {
    if (usage_count > 0) {
      LOGGER("unused() false usage_count=%d\n", usage_count.load());
      return false;
    }
    const auto *info = getinfo();
    if (info) {
      const int un = (info->pollcount == 0 && info->scancount == 0 &&
                      info->endhistory == 0);
      LOGGER("unused()=%d\n", un);
      return un;
    }
    LOGGER("unused %p->getinfo()==null\n", this);
    return false;
  }
  bool canscan() const { return isLibre2(); }

private:
  size_t maxscansize() {
    if (!getinfo()) {
      LOGGER("%s: maxscansize()  getinfo()==null", shortsensorname()->data());
      haserror = true;
      return 0;
    }
    if (!canscan())
      return 4;
    const int days = std::max((int)getinfo()->days, 15);
    const int scanblocks = ceil((40 * days * sizeof(ScanData)) / blocksize);
    int used = getinfo()->scancount * sizeof(ScanData);
    int past = getAllendhistory() - getinfo()->starthistory;
    int take;
    int maxp = maxpos();
    if (maxp < past)
      maxp += 24 * perhour();
    if (used <= 0 || past <= 0 ||
        (take = ceil((maxp + (maxp - past) * .2) * used /
                     ((double)past * blocksize))) < scanblocks)
      take = scanblocks;
    LOGGER("blocksize=%d take=%d used=%d maxp=%d\n", blocksize, take, used,
           maxp);
    return take * blocksize / sizeof(ScanData);
  }

public:
  Info *getinfo() { return reinterpret_cast<Info *>(meminfo.data()); }
  const Info *getinfo() const {
    return reinterpret_cast<const Info *>(meminfo.data());
  }
  void updateCaliTime(int ind, const uint32_t time) {
    getinfo()->updateCaliTime(ind, time);
  }

private:
  int specstart;
  static constexpr const char infopdat[] = "info.dat";
  pathconcat polluit;
  pathconcat rawpolluit;
  pathconcat temppolluit;
  pathconcat infopath;
  pathconcat updateinfopath;
  pathconcat histpath;
  pathconcat scanpath;
  pathconcat trendspath;

  static constexpr const char trendsdat[] = "trends.dat";
  int initialHistoryBytes() {
    auto *info = getinfo();
    if (!info) { haserror = true; return 0; }
    if (info->dexcom && info->siIdlen <= sizeof(info->siId)) {
      // Recover 15-day metadata from a barcode stored by an older app. Do this
      // before constructing history/poll maps, preserving their existing data.
      const auto scan = dexcom::parseScan(std::string_view(
          reinterpret_cast<const char *>(info->siId), info->siIdlen));
      if (scan) {
        info->wearduration = std::max<uint16_t>(info->wearduration,
            static_cast<uint16_t>(dexcom::wearMinutes(scan->days)));
        info->days = std::max<uint8_t>(info->days, scan->days + 2);
      }
    }
    return historybytes(perhour());
  }
  SensorGlucoseData(string_view sensordir, int spec, string_view baseuit,
                    int sensorindex, size_t minimumPollRecords = 0)
      : sensordir(sensordir), meminfo(sensordir, infopdat, sizeof(struct Info)),
        historydata(sensordir, "data.dat", initialHistoryBytes()),
        scansize(maxscansize()), scans(sensordir, "current.dat", scansize),
        polls(sensordir, "polls.dat", pollStorageSize(minimumPollRecords)),
        rawpolls(sensordir, "rawpolls.dat",
                 pollStorageSize(minimumPollRecords)),
        temppolls(sensordir, "temppolls.dat",
                  pollStorageSize(minimumPollRecords)),
        trends(sensordir, trendsdat, scansize), specstart(spec),
        polluit(baseuit, "polls.dat"), rawpolluit(baseuit, "rawpolls.dat"),
        temppolluit(baseuit, "temppolls.dat"), infopath(baseuit, infopdat),
        updateinfopath(baseuit, "updateinfo.dat"),
        histpath(baseuit, "data.dat"), scanpath(baseuit, "current.dat"),
        trendspath(baseuit, trendsdat), statefile(sensordir, "state.json"),
        binstatefile(sensordir, "state.bin")

#ifdef SIHISTORY
        ,
        statefile3(sensordir, "state3.json")
#endif
        ,
        sensorIndex(sensorindex) {
    LOGGER("%p=SensorGlucoseData(%s)\n", this, baseuit.data());
    if (error()) {
      LOGGER("SensorGlucoseData %s %s Error\n", sensordir.data(),
             baseuit.data());
      return;
    }
    repairPollMetadata();
    if (isDexcom())
      repairDexcomMinuteSlots();
    if (isSibionics2())
      getinfo()->days = 45;
    if (const ScanData *last = lastpoll()) {
      if (last->g) {
        lastlifecount = last->id;
        ;
        timelastcurrent = last->t;
        LOGGER("lastlifecount=%d %s", lastlifecount, ctime(&timelastcurrent));
      }
      int start = getinfo()->pollstart;
      if ((start + 1) < pollcount()) {
        if (!polls[start].t)
          polls[start].t = polls[start + 1].t - 60;

      } else {
        if (!polls[start].t) {
          getinfo()->pollcount = std::max(start, 0);
        }
      }
    }
    if (!(isAccuChek() || isSibionics() || isDexcom() || isAir())) {
      LOGGER("getinfo()->lastHistoricLifeCountReceivedPos=%d\n",
             getinfo()->lastHistoricLifeCountReceivedPos);
      if (!getinfo()->lastHistoricLifeCountReceivedPos)
        getinfo()->lastHistoricLifeCountReceivedPos = 12;
      LOGGER("SensorGlucoseData %s %s scansize=%zu\n", sensordir.data(),
             scanpath.data(), scansize);
      if (getinfo()->pollinterval < 58.6 || getinfo()->pollinterval > 62.6)
        getinfo()->pollinterval = 60.5752;
      if (!getinfo()->prunedstream) {
        prunedata();
        getinfo()->prunedstream = true;
      }
    }
  }

public:
  // Slider indices: 0=12H, 1=1D, 2=2D, 3=3D, 4=5D, 5=7D, 6=10D, 7=14D, 8=18D,
  // 9=MAX
  static int getCustomCalHours(uint8_t index) {
    switch (index) {
    case 0:
      return 12;
    case 1:
      return 24;
    case 2:
      return 48;
    case 3:
      return 72;
    case 4:
      return 120; // 5 days
    case 5:
      return 168; // 7 days
    case 6:
      return 240; // 10 days
    case 7:
      return 336; // 14 days
    case 8:
      return 432; // 18 days
    case 9:
      return 0; // MAX — sentinel: replay all available data
    default:
      return 24;
    }
  }
  template <typename T> std::string_view absToRel(T &absname) {
    const auto start = globalbasedir.size() + 1;
    return std::string_view{absname.data() + start, absname.size() - start};
  }
  /*
std::string_view relstatefile() {
   return absToRel(statefile);
   }
*/
  /*
template <typename T>
const char * absToRel(T absname) {
  const int start=globalbasedir.size()+1;
  return absname.data()+start;
  }
const char * relstatefile() {
  return absToRel(statefile);
  } */
  pathconcat statefile;
  pathconcat binstatefile;
  const int sensorIndex;

#ifdef SIHISTORY
  pathconcat statefile3;
#endif

  SensorGlucoseData(string_view sensin, int specin, int sensorindex)
      : SensorGlucoseData(
            sensin, specin,
            std::string_view(sensin.data() + specin, sensin.size() - specin),
            sensorindex) {}
  SensorGlucoseData(string_view sensin, int specin, int sensorindex,
                    size_t minimumPollRecords)
      : SensorGlucoseData(
            sensin, specin,
            std::string_view(sensin.data() + specin, sensin.size() - specin),
            sensorindex, minimumPollRecords) {}

public:
  struct DirectStreamCapacity {
    size_t minimumRecords;
  };

  SensorGlucoseData(string_view sensin, int sensorindex)
      : SensorGlucoseData(sensin, globalbasedir.size() + 1, sensorindex) {}
  SensorGlucoseData(string_view sensin, int sensorindex,
                    DirectStreamCapacity capacity)
      : SensorGlucoseData(sensin, globalbasedir.size() + 1, sensorindex,
                          capacity.minimumRecords) {}
  void setMirrorRemoteBase(std::string_view baseuit) {
    if (baseuit.empty())
      return;
    const std::string_view current = polluit;
    if (current.size() > baseuit.size() &&
        current.substr(0, baseuit.size()) == baseuit &&
        current[baseuit.size()] == '/') {
      return;
    }
    polluit = pathconcat(baseuit, "polls.dat");
    rawpolluit = pathconcat(baseuit, "rawpolls.dat");
    temppolluit = pathconcat(baseuit, "temppolls.dat");
    infopath = pathconcat(baseuit, infopdat);
    updateinfopath = pathconcat(baseuit, "updateinfo.dat");
    histpath = pathconcat(baseuit, "data.dat");
    scanpath = pathconcat(baseuit, "current.dat");
    trendspath = pathconcat(baseuit, trendsdat);
  }
  // bool haserror=false;
  bool error() const {
    if (!haserror && meminfo.data() && historydata.data() && polls.data() &&
        rawpolls.data() && temppolls.data() &&
        (!canscan() || (scans.data() && trends.data())))
      return false;
    return true;
  }

private:
  void repairPollMetadata() {
    auto *info = getinfo();
    const size_t capacity = pollStorageCapacity();
    if (!info || !polls.data() || capacity == 0)
      return;

    const uint32_t storedCount = info->pollcount;
    // Extending an old undersized file creates a zero-filled tail. Entries
    // beyond the former mapping were never durably written, even when the
    // corrupted count says otherwise, so retain only the last timed record.
    const size_t recoveredCount = pollstorage::recoverCount(
        storedCount, capacity,
        [this](size_t index) { return polls[index].t != 0; });

    const uint16_t storedStart = info->pollstart;
    const uint16_t recoveredStart =
        pollstorage::recoverStart(storedStart, recoveredCount);
    if (storedCount != recoveredCount || storedStart != recoveredStart) {
      LOGGER("repairPollMetadata count=%u->%zu start=%u->%u capacity=%zu\n",
             storedCount, recoveredCount, storedStart, recoveredStart,
             capacity);
      info->pollcount = static_cast<uint32_t>(recoveredCount);
      info->pollstart = recoveredStart;
      for (auto &up : info->update) {
        up.streamstart =
            std::min<uint32_t>(up.streamstart, info->pollcount);
        up.rawstreamstart =
            std::min<uint32_t>(up.rawstreamstart, info->pollcount);
      }
    }
  }

public:

  void prunestream();
  void prunescans();

  void prunedata();
  void prunescansonly();
  void setlastscantime(uint32_t tim) { getinfo()->lastscantime = tim; }
  uint32_t getlastscantime() const { return getinfo()->lastscantime; }
  /*
uint32_t getlastpolltime() const {
  uint32_t last=(pollcount()>0)?lastpoll()->t:0;
  return last;
  }
uint32_t getlastpolltime() const {
  const auto stream=lastpoll();
  if(!stream)
      return 0;
  return stream->t;
  }
  */

  uint32_t getlastpolltime() const {
    const ScanData *start = polls.data();
    if (!start)
      return 0;
    const int first =
        std::min<int>(getinfo()->pollstart, std::max(pollcount() - 1, 0));
    for (int i = pollcount() - 1; i >= first; --i) {
      if (start[i].valid(i))
        return start[i].t;
    }
    return 0;
  }
  uint32_t firstpolltime() const {
    const ScanData *start = polls.data();
    if (!start)
      return UINT32_MAX;
    const int first = std::min<int>(getinfo()->pollstart, pollcount());
    for (int i = first; i < pollcount(); i++)
      if (start[i].valid(i))
        return start[i].t;
    return UINT32_MAX;
  }
  int scancount() const { return getinfo()->scancount; }
  int pollcount() const {
    const auto *info = getinfo();
    if (!info)
      return 0;
    return static_cast<int>(
        std::min<size_t>(info->pollcount, pollStorageCapacity()));
  }
  std::array<uint16_t, 16> &gettrendsbuf(int index) { return trends[index]; }
  const std::array<uint16_t, 16> &gettrendsbuf(int index) const {
    return trends[index];
  }
  void savetrend(const nfcdata *scan, std::array<uint16_t, 16> &trendbuf) {
    for (int i = 0; i < trend::num; i++)
      trendbuf[i] = scan->getglucose<trend>(i);
  }

  void saveglucose(const nfcdata *nfc, time_t tim, int id, int glu, int trend,
                   float change) {
    savetrend(nfc, gettrendsbuf(scancount()));
    if (saveglucosedata(scans, getinfo()->scancount, tim, id, glu, trend,
                        change, 0))
      setlastscantime(tim);
  }

  bool savepoll(time_t tim, int id, int glu, int trend, float change,
                int raw = 0) {
    if (pollcount()) {
      int count = pollcount() - 1;
      int previd = polls[count].id;
      if (previd >= id) {
        LOGGER("GLU: duplicate id: previd=%d id=%d\n", previd, id);
        return false;
      }
      uint32_t prevt = polls[count].t;
      uint32_t predict = prevt + (id - previd) * getinfo()->pollinterval;
      const int verschil = tim - predict;
      if (verschil > 3 * 60) {
        LOGGER("GLU: oldvalue: pollinterval=%f %d prev=%d savepoll %d nu=%lu, "
               "%d  versch=%d %s",
               getinfo()->pollinterval, previd, prevt, id, tim, glu, verschil,
               ctime(&tim));
      } else {
        constexpr const double weight = 0.9;
        double af = (double)(tim - prevt) / (id - previd);
        getinfo()->pollinterval =
            weight * getinfo()->pollinterval + (1.0 - weight) * af;
      }
    }
    return saveglucosedata(polls, getinfo()->pollcount, tim, id, glu, trend,
                           change, raw);
  }

  bool savestreamonly(time_t tim, int id, int glu, int trend, float change,
                      int raw = 0, uint16_t temp = 0) {
    if (pollcount()) {
      const int prev = pollcount() - 1;
      if (polls[prev].id >= id)
        return false;
    }
    return saveglucosedata(polls, getinfo()->pollcount, tim, id, glu, trend,
                           change, raw, temp);
  }

  void savestream(time_t tim, int id, int glu, int trend, float change,
                  int raw = 0, uint16_t temp = 0) {
    if (isInResetMode()) {
      // In reset mode, use special insert logic that doesn't corrupt history
      saveStreamAgain(tim, id, glu, trend, change, raw, temp);
      return;
    } else {
      saveglucosedata(polls, getinfo()->pollcount, tim, id, glu, trend, change,
                      raw, temp);
    }
  }

  bool saveStreamAgain(time_t tim, int id, int glu, int trend, float change,
                       int raw = 0, uint16_t temp = 0) {
    auto *info = getinfo();
    const size_t capacity = pollStorageCapacity();
    if (!info || capacity == 0)
      return true;
    int index = id - 5;
    if (index < 0) {
      return true;
    }
    if (static_cast<size_t>(index) >= capacity) {
      LOGGER("saveStreamAgain id=%d index=%d exceeds capacity=%zu\n", id,
             index, capacity);
      return true;
    }
    while (index > 0 && polls[index].id > id)
      --index;
    const size_t count = std::min<size_t>(info->pollcount, capacity);
    while (static_cast<size_t>(index) < count && polls[index].id < id) {
      ++index;
    }
    if (static_cast<size_t>(index) >= capacity) {
      LOGGER("saveStreamAgain id=%d resolved index=%d exceeds capacity=%zu\n",
             id, index, capacity);
      return true;
    }
    polls[index] = {static_cast<uint32_t>(tim), id, (int32_t)glu, trend,
                    change};
    rawpolls[index] = {(uint16_t)raw};
    temppolls[index] = temp;
    const int newCount = index + 1;
    if (newCount < info->pollcount) {
      return true;
    }
    info->pollcount = newCount;
    return false;
  }
  bool saveglucosedata(Mmap<ScanData> &streamscans, uint32_t &count, time_t tim,
                       int id, int glu, int trend, float change, int raw = 0,
                       uint16_t temp = 0) {
    const size_t capacity =
        &streamscans == &polls ? pollStorageCapacity() : streamscans.size();
    if (count >= capacity) {
      LOGGER("saveglucosedata count=%u exceeds capacity=%zu id=%d\n", count,
             capacity, id);
      return false;
    }
    streamscans[count] = {static_cast<uint32_t>(tim), id, (int32_t)glu, trend,
                          change};
    if (&streamscans == &polls) {
      rawpolls[count] = {(uint16_t)raw};
      temppolls[count] = temp;
    }
    count++;
    return true;
  }
  bool hasStreamID(const int id) const {
    if (!validPollIndex(id))
      return false;
    return polls[id].id == id && polls[id].g;
  }
  // A Dexcom slot is (sensor seconds)/300, so a reading stored at id was taken
  // in [start+id*300, start+id*300+300); allow some clock drift either side.
  // Readings written at minute indices (#767) do not fit their slot.
  bool dexTimeFitsSlot(const int id, const int64_t t) const {
    const int64_t slotstart =
        static_cast<int64_t>(getstarttime()) + static_cast<int64_t>(id) * 300;
    return t && t >= slotstart - 300 && t < slotstart + 600;
  }
  bool dexSlotTimeFits(const int id) const {
    return hasStreamID(id) && dexTimeFitsSlot(id, getstream(id)->gettime());
  }
  // Slot of a Dexcom reading taken at tim. The sensor reads on a fixed
  // 5-minute grid, so a copy timed by another device's clock (the watch) goes
  // to the nearest grid point of the readings already here; plain division
  // put a copy timed a little late into the next slot, as if that reading had
  // arrived (#767). Without such a reading, plain division.
  int dexSlotFor(const uint32_t tim) const {
    const int64_t start = getstarttime();
    const int64_t secs = static_cast<int64_t>(tim) - start;
    if (!start || secs < 0)
      return -1;
    int ref = getinfo()->lastLifeCountReceived;
    if (!dexSlotTimeFits(ref))
      for (ref = pollcount() - 1; ref >= 0 && !dexSlotTimeFits(ref); --ref)
        ;
    if (ref < 0)
      return static_cast<int>(secs / 300);
    const int64_t phase = static_cast<int64_t>(getstream(ref)->gettime()) -
                          start - static_cast<int64_t>(ref) * 300;
    const int64_t snapped = secs - phase + 150;
    return snapped < 0 ? 0 : static_cast<int>(snapped / 300);
  }
  // The newest slot holding a reading timed within it, or -1: what another
  // device taking this sensor over lines its copies up with (dexPeerAnchor).
  int dexAnchorSlot() const {
    const int count = pollcount();
    for (int id = count - 1; id >= 0 && id >= count - 600; --id)
      if (dexSlotTimeFits(id))
        return id;
    return -1;
  }
  // A fresh record for a sensor another device has been reading takes that
  // device's newest reading in its slot. dexSlotFor then places every copy it
  // is sent on the sensor's grid. Without it the first copy is placed by
  // plain division, and a copy timed a little early by the sender's clock
  // (which drifts from the sensor's) goes one slot back, and the copies after
  // it follow, one slot off the sensor's own readings.
  bool takeDexcomPeerAnchor(uint32_t start, int slot, uint32_t tim, int glu,
                            int trend, float change) {
    const std::lock_guard<std::recursive_mutex> writing(pollWriteMutex());
    if (pollcount() || getstarttime() != start || slot < 0 ||
        !dexTimeFitsSlot(slot, tim))
      return false;
    return savepollallIDs<300>(tim, slot, glu, trend, change);
  }
  // Before #767 was fixed, readings mirrored from the paired watch were
  // stored here at minute indices, padding the stream days past the live
  // slot. Its end then held an old copy: the backfill window came out empty
  // and the last reading stayed stuck. Move each copy into its own slot when
  // the sensor left that slot empty, drop it when the slot has the sensor's
  // own reading, and end the stream at the newest reading left. Entries
  // timed neither by slot nor by minute are kept as they are.
  // Every step can be repeated: a copy is cleared only after it has moved, and
  // the metadata is checked on each load, so an interrupted run finishes on
  // the next one.
  void repairDexcomMinuteSlots() {
    const std::lock_guard<std::recursive_mutex> repairing(pollWriteMutex());
    auto *info = getinfo();
    const int64_t start = getstarttime();
    const int count =
        std::min<int64_t>(pollcount(), static_cast<int64_t>(pollStorageCapacity()));
    if (!info || !start || count <= 0)
      return;
    int moved = 0, dropped = 0, first = -1, end = 0, lowestMoved = count;
    const auto keep = [&first, &end](const int i) {
      end = std::max(end, i + 1);
      if (first < 0 || i < first)
        first = i;
    };
    for (int i = 0; i < count; ++i) {
      const ScanData el = polls[i];
      const int64_t secs = static_cast<int64_t>(el.t) - start;
      const bool slotTimed = dexTimeFitsSlot(i, el.t);
      const bool minuteTimed = i >= 5 && secs >= int64_t{i} * 60 - 300 &&
                               secs <= int64_t{i} * 60 + 300;
      if (!el.g) {
        if (el.t && !slotTimed) {
          if (minuteTimed) // padding; lookups by time need it in order
            polls[i].t = static_cast<uint32_t>(start + int64_t{i} * 300);
          else
            end = i + 1;
        }
        continue;
      }
      if (el.id != i || slotTimed || !minuteTimed) {
        keep(i);
        continue;
      }
      const int slot = dexSlotFor(el.t);
      if (slot >= 0 && slot < i && !hasStreamID(slot)) {
        polls[slot] = {el.t, slot, el.g, el.tr, el.ch};
        rawpolls[slot] = rawpolls[i];
        temppolls[slot] = temppolls[i];
        if (slot < info->pollstart)
          info->pollstart = slot;
        keep(slot);
        lowestMoved = std::min(lowestMoved, slot);
        ++moved;
      } else
        ++dropped;
      polls[i] = {static_cast<uint32_t>(start + int64_t{i} * 300), i, 0, 0, 0};
      rawpolls[i] = {0};
      temppolls[i] = 0;
    }
    if (moved || dropped || end < count)
      LOGGER("repairDexcomMinuteSlots moved=%d dropped=%d count=%d->%d\n", moved,
             dropped, count, end);
    if (end < count)
      info->pollcount = end;
    if (info->pollstart >= end)
      info->pollstart = std::max(first, 0);
    // A cursor past the end says nothing about what was received: walk it up
    // again from the first reading, so missed slots are still asked for.
    if (info->lastLifeCountReceived >= end) {
      info->lastLifeCountReceived = std::max(first, 0);
      consecutivelifecount();
    }
    // A backup that already sent past a slot a copy moved into has to send
    // from there again; one sent past the new end restarts at the end. A
    // finished run leaves no copy to move, so later loads keep the cursors.
    const uint32_t resend = std::min(lowestMoved, end);
    for (auto &up : info->update) {
      up.streamstart = std::min<uint32_t>(up.streamstart, resend);
      up.rawstreamstart = std::min<uint32_t>(up.rawstreamstart, resend);
    }
  }
  template <int secs>
  int savepollallIDsonly(time_t tim, const int id, int glu, int trend,
                         float change, int raw = 0, uint16_t temp = 0) {
    const std::lock_guard<std::recursive_mutex> writing(pollWriteMutex());
    const size_t capacity = pollStorageCapacity();
    if (id < 0 || static_cast<size_t>(id) >= capacity) {
      LOGGER("savepollallIDsonly id=%d exceeds capacity=%zu\n", id, capacity);
      return -1;
    }
    int count = pollcount();
    if (count < id) {
      LOGGER("savepollallIDsonly count=%d<id=%d\n", count, id);
      const uint32_t startiter = tim - (id - count) * secs;
      if constexpr (secs == 60) {
        if (!count && !isAiDex()) {
          LOGAR("savepollallIDsonly !count");
          const auto starttime = getinfo()->starttime;
          if (starttime > startiter || (startiter - starttime) > 60 * 60) {
            const uint32_t newstart = startiter - 80;
            getinfo()->starttime = newstart;
            LOGGER("new start=%d\n", newstart);
          }
        }
      }
      for (uint32_t timiter = startiter; count < id; ++count, timiter += secs) {
        if (!polls[count].t || polls[count].id != count) {
          polls[count] = {timiter, count, 0, 0, 0};
          rawpolls[count] = {0};
          temppolls[count] = 0;
        }
      }
      if (!count) {
        getinfo()->pollstart = id;
      }
    }
    LOGGER("count=%d savepollallIDsonly(%lu,%d,%.1f,%d,%.1f) %s", count, tim,
           id, glu / convfactordL, trend, change, ctime(&tim));
    polls[id] = {static_cast<uint32_t>(tim), id, (int32_t)glu, trend, change};
    rawpolls[id] = {(uint16_t)raw};
    temppolls[id] = temp;
    return count;
  }
  template <int secs>
  int savepollallIDsonlyQuiet(time_t tim, const int id, int glu, int trend,
                              float change, int raw = 0, uint16_t temp = 0) {
    const std::lock_guard<std::recursive_mutex> writing(pollWriteMutex());
    const size_t capacity = pollStorageCapacity();
    if (id < 0 || static_cast<size_t>(id) >= capacity)
      return -1;
    int count = pollcount();
    if (count < id) {
      const uint32_t startiter = tim - (id - count) * secs;
      if constexpr (secs == 60) {
        if (!count && !isAiDex()) {
          const auto starttime = getinfo()->starttime;
          if (starttime > startiter || (startiter - starttime) > 60 * 60) {
            getinfo()->starttime = startiter - 80;
          }
        }
      }
      for (uint32_t timiter = startiter; count < id; ++count, timiter += secs) {
        if (!polls[count].t || polls[count].id != count) {
          polls[count] = {timiter, count, 0, 0, 0};
          rawpolls[count] = {0};
          temppolls[count] = 0;
        }
      }
      if (!count) {
        getinfo()->pollstart = id;
      }
    }
    polls[id] = {static_cast<uint32_t>(tim), id, (int32_t)glu, trend, change};
    rawpolls[id] = {(uint16_t)raw};
    temppolls[id] = temp;
    return count;
  }
  template <int secs>
  bool savepollallIDs(time_t tim, const int id, int glu, int trend,
                      float change, int raw = 0, uint16_t temp = 0) {
    const std::lock_guard<std::recursive_mutex> writing(pollWriteMutex());
    int count =
        savepollallIDsonly<secs>(tim, id, glu, trend, change, raw, temp);
    if (count < 0)
      return false;
    if (id == count)
      getinfo()->pollcount = id + 1;
    else {
      if (id < getinfo()->pollstart)
        getinfo()->pollstart = id;
    }
    return true;
  }
  template <int secs>
  bool savepollallIDsQuiet(time_t tim, const int id, int glu, int trend,
                           float change, int raw = 0, uint16_t temp = 0) {
    const std::lock_guard<std::recursive_mutex> writing(pollWriteMutex());
    int count =
        savepollallIDsonlyQuiet<secs>(tim, id, glu, trend, change, raw, temp);
    if (count < 0)
      return false;
    if (id == count)
      getinfo()->pollcount = id + 1;
    else {
      if (id < getinfo()->pollstart)
        getinfo()->pollstart = id;
    }
    return true;
  }

  void consecutivelifecount() {
    const int pos = getinfo()->lastLifeCountReceived;
    const int count = pollcount();
    for (int i = pos + 1; i < count; i++) {
      if (!polls[i].g && !isnan(polls[i].ch)) {
        getinfo()->lastLifeCountReceived = i - 1;
        LOGGER("consecutivelifecount1 getinfo()->lastLifeCountReceived=%d\n",
               i - 1);
        return;
      }
    }
    const int newrec = count - 1;
    if (newrec > 0)
      getinfo()->lastLifeCountReceived = newrec;
    LOGGER(
        "consecutivelifecount2 getinfo()->lastLifeCountReceived=%d (was %d)\n",
        newrec, pos);
  }
  void fastupdatelifecount(int fastcount) {
    if (getinfo()->lastLifeCountReceived < fastcount) {
      getinfo()->lastLifeCountReceived = fastcount;
      LOGGER("fastupdatelifecount getinfo()->lastLifeCountReceived=%d\n",
             fastcount);
    }
  }
  void consecutivehistorylifecount() {
    const int pos = getinfo()->lastHistoricLifeCountReceivedPos;
    const int count = getScanendhistory();
#ifndef NOLOG
    destruct _des([pos, count, this] {
      LOGGER(
          "consecutivehistorylifecount() lastHistoricLifeCountReceivedPos=%d "
          "getendhistory=%d  new lastHistoricLifeCountReceivedPos=%d\n",
          pos, count, getinfo()->lastHistoricLifeCountReceivedPos);
    });
#endif
    for (int i = pos + 1; i < count; i++) {
      Glucose *item = getglucose(i);
      if (!item->id) {
        getinfo()->lastHistoricLifeCountReceivedPos = i - 1;
        return;
      }
    }
    int newrec = count - 1;
    if (newrec > 0)
      getinfo()->lastHistoricLifeCountReceivedPos = newrec;
  }
  void updateHistsorylifecount(int newpos) {
    if (getinfo()->lastHistoricLifeCountReceivedPos < newpos) {
      getinfo()->lastHistoricLifeCountReceivedPos = newpos;
    }
    LOGGER(" updateHistsorylifecount(%d) "
           "getinfo()->lastHistoricLifeCountReceivedPos=%d\n",
           newpos, getinfo()->lastHistoricLifeCountReceivedPos);
  }

  const std::span<const ScanData> getScandata() const {
    return std::span<const ScanData>(scans.data(), scancount());
  }
  const ScanData *beginscans() const { return scans.data(); }
  const ScanData *beginpolls() const { return polls.data(); }
  std::span<const ScanData> getPolldata() const {
    const int count = pollcount();
    const int start = std::min<int>(getinfo()->pollstart, count);
    return std::span<const ScanData>(polls.data() + start, count - start);
  }

  const ScanData *lastscan() const {
    const ScanData *start = scans.data();
    for (int i = scancount() - 1; i >= 0; i--) {
      const ScanData *sc = start + i;
      if (sc->g)
        return sc;
    }
    return nullptr;
  }
  const ScanData *lastpoll() const {
    const auto polc = pollcount();
    if (polls.data() && polc > 0)
      return polls.data() + polc - 1;
    return nullptr;
  }
  const ScanData *lastValidStream() const {
    for (int i = pollcount() - 1; i >= 0; --i) {
      const ScanData *el = polls.data() + i;
      if (el->valid())
        return el;
    }
    return nullptr;
  }
  const ScanData *getscan(int ind) const { return scans.data() + ind; }
  const ScanData *getstream(int ind) const { return polls.data() + ind; }
  static void exportscans(const char *file, int count, const ScanData *scans) {
    std::ofstream uit(file);
    for (int i = 0; i < count; i++) {
      const ScanData &scan = scans[i];
      uit << scan.t << "\t" << scan.id << '\t' << scan.getmgdL() << '\t' << scan.tr
          << '\t' << scan.ch << std::endl;
    }
    uit.close();
  }

  void exportscans(const char *file) const {
    exportscans(file, getinfo()->scancount, scans.data());
  }
  void exportpolls(const char *file) const {
    exportscans(file, pollcount(), polls.data());
  }
  int nextlock() { return getinfo()->lockcount++; }
  void setlock(uint32_t lock) { getinfo()->lockcount = lock; }
  const string &getsensordir() const { return sensordir; }

  // --- Polls backup/restore for custom calibration ---
private:
  static bool copyFile(const char *src, const char *dst) {
    int srcfd = open(src, O_RDONLY);
    if (srcfd < 0) {
      LOGGER("copyFile: open(%s) failed: %s\n", src, strerror(errno));
      return false;
    }
    int dstfd = open(dst, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (dstfd < 0) {
      LOGGER("copyFile: create(%s) failed: %s\n", dst, strerror(errno));
      close(srcfd);
      return false;
    }
    char buf[65536];
    ssize_t n;
    bool ok = true;
    while ((n = read(srcfd, buf, sizeof(buf))) > 0) {
      if (write(dstfd, buf, n) != n) {
        LOGGER("copyFile: write(%s) failed: %s\n", dst, strerror(errno));
        ok = false;
        break;
      }
    }
    close(srcfd);
    close(dstfd);
    return ok;
  }

public:
  enum RestorePollsResult : int {
    RESTORE_OK = 0,
    RESTORE_NO_BACKUP = 1,
    RESTORE_STALE_BACKUP = 2,
    RESTORE_COPY_FAIL = 3
  };

  static const char *restorePollsResultName(int code) {
    switch (code) {
    case RESTORE_OK:
      return "OK";
    case RESTORE_NO_BACKUP:
      return "NO_BACKUP";
    case RESTORE_STALE_BACKUP:
      return "STALE_BACKUP";
    case RESTORE_COPY_FAIL:
      return "COPY_FAIL";
    default:
      return "UNKNOWN";
    }
  }

  bool hasBackupPolls() const {
    pathconcat bakpath(sensordir, "polls.dat.bak");
    return access(bakpath.data(), F_OK) == 0;
  }

  // Backup polls.dat, state.bin, state.json, and pollinterval before custom
  // cal replay. Only creates backup once — won't overwrite existing backup.
  bool backupPolls() {
    if (hasBackupPolls()) {
      LOGSTRING("backupPolls: backup already exists, skipping\n");
      return true;
    }
    // Flush polls mmap to disk
    if (polls.data()) {
      msync(polls.data(), polls.count() * sizeof(ScanData), MS_SYNC);
    }
    // Backup polls.dat
    pathconcat srcPolls(sensordir, "polls.dat");
    pathconcat bakPolls(sensordir, "polls.dat.bak");
    if (!copyFile(srcPolls.data(), bakPolls.data())) {
      LOGSTRING("backupPolls: polls.dat copy failed\n");
      return false;
    }
    // Backup state.bin (binState — algorithm accumulated state)
    pathconcat srcBin(sensordir, "state.bin");
    pathconcat bakBin(sensordir, "state.bin.bak");
    if (access(srcBin.data(), F_OK) == 0) {
      copyFile(srcBin.data(), bakBin.data());
    }
    // Backup state.json
    pathconcat srcJson(sensordir, "state.json");
    pathconcat bakJson(sensordir, "state.json.bak");
    if (access(srcJson.data(), F_OK) == 0) {
      copyFile(srcJson.data(), bakJson.data());
    }
    // Backup pollinterval
    auto *info = getinfo();
    if (info) {
      pathconcat pipath(sensordir, "pollinterval.bak");
      writeall(pipath.data(), &info->pollinterval, sizeof(info->pollinterval));
    }
    LOGSTRING("backupPolls: full backup created successfully\n");
    return true;
  }

  // Restore all backed-up files: polls.dat, state.bin, state.json,
  // pollinterval. After this, algorithm state matches what it was before any
  // custom cal replay.
  int restorePollsWithReason() {
    if (!hasBackupPolls()) {
      LOGSTRING("restorePolls: no backup found\n");
      return RESTORE_NO_BACKUP;
    }
    pathconcat bakPolls(sensordir, "polls.dat.bak");

    // Do not reject "old" backups based on file mtime.
    // OFF transition expects deterministic restoration of the native baseline;
    // higher-level sync will reconcile any newer points after restore.

    // Restore polls.dat
    pathconcat dstPolls(sensordir, "polls.dat");
    if (!copyFile(bakPolls.data(), dstPolls.data())) {
      LOGSTRING("restorePolls: polls.dat restore failed\n");
      return RESTORE_COPY_FAIL;
    }
    // Invalidate mmap pages so in-memory data reflects restored file
    if (polls.data()) {
      msync(polls.data(), polls.count() * sizeof(ScanData), MS_INVALIDATE);
    }
    // Restore state.bin (binState)
    pathconcat bakBin(sensordir, "state.bin.bak");
    pathconcat dstBin(sensordir, "state.bin");
    if (access(bakBin.data(), F_OK) == 0) {
      copyFile(bakBin.data(), dstBin.data());
      LOGSTRING("restorePolls: state.bin restored\n");
    }
    // Restore state.json
    pathconcat bakJson(sensordir, "state.json.bak");
    pathconcat dstJson(sensordir, "state.json");
    if (access(bakJson.data(), F_OK) == 0) {
      copyFile(bakJson.data(), dstJson.data());
    }
    // Restore pollinterval
    auto *info = getinfo();
    if (info) {
      pathconcat pipath(sensordir, "pollinterval.bak");
      double pi;
      if (readfile(pipath.data(), &pi, sizeof(pi)) == sizeof(pi)) {
        info->pollinterval = pi;
        LOGGER("restorePolls: pollinterval restored to %f\n", pi);
      }
    }
    LOGSTRING("restorePolls: full restore completed successfully\n");
    return RESTORE_OK;
  }

  bool restorePolls() { return restorePollsWithReason() == RESTORE_OK; }

  void removeBackupPolls() {
    pathconcat p1(sensordir, "polls.dat.bak");
    pathconcat p2(sensordir, "pollinterval.bak");
    pathconcat p3(sensordir, "state.bin.bak");
    pathconcat p4(sensordir, "state.json.bak");
    unlink(p1.data());
    unlink(p2.data());
    unlink(p3.data());
    unlink(p4.data());
    LOGSTRING("removeBackupPolls: all backup files removed\n");
  }
  // --- End polls backup/restore ---

  void removeoldstates() {
    extern void removeoldstates(const std::string_view dirin);
    removeoldstates(sensordir);
  }
  const data_t *getpatchinfo() const {
    return reinterpret_cast<const data_t *>(&getinfo()->info);
  }
  const data_t *getsensorident() const {
    return reinterpret_cast<const data_t *>(&getinfo()->ident);
  }
  uint32_t lastused() const {
    uint32_t last = getlastpolltime();
    if (last < getlastscantime())
      return getlastscantime();
    return last;
  }

  void updateinit(const int ind) {
    getinfo()->update[ind] = {};
    getinfo()->caliUpdated[ind] = {};
  }

  static const ScanData *firstnotless(std::span<const ScanData> dat,
                                      const uint32_t start) {
    const ScanData *scan = &dat[0];
    const ScanData *endscan = &dat.end()[0];
    const ScanData scanst{.t = start};
    auto comp = [](const ScanData &el, const ScanData &se) {
      return el.t < se.t;
    };
    return std::lower_bound(scan, endscan, scanst, comp);
  }
  static CurData curInperiod(std::span<const ScanData> dat,
                             const uint32_t starttime, const uint32_t endtime) {
    const ScanData *scan = &dat[0];
    const ScanData *endscan = &dat.end()[0];
    auto comp = [](const ScanData &el, const ScanData &se) {
      return el.t < se.t;
    };
    ScanData scanst{.t = starttime};
    auto first = std::lower_bound(scan, endscan, scanst, comp);
    if (first == endscan)
      return {scan, endscan, endscan};
    scanst.t = endtime;
    return {scan, first, std::lower_bound(first, endscan, scanst, comp)};
  }
  CurData streamInperiod(const uint32_t starttime,
                         const uint32_t endtime) const {
    return curInperiod(getPolldata(), starttime, endtime);
  }
  CurData scanInperiod(const uint32_t starttime, const uint32_t endtime) const {
    return curInperiod(getScandata(), starttime, endtime);
  }

  dataonlyptr getfromfile(crypt_t *pass, Connect *connect, std::string_view filename,
                          int offset, int asklen) {
    const int pathlen = filename.size() + 1;
    constexpr const int ali = alignof(struct askfile);
    const int comlen = ((sizeof(askfile) + (pathlen + ali - 1)) / ali) * ali;
    alignas(ali) uint8_t buf[comlen];
    struct askfile *ask = reinterpret_cast<askfile *>(buf);
    ask->com = saskfile;
    ask->off = offset;
    ask->len = asklen;

    ask->namelen = pathlen;

    LOGGER("GLU: getfromfile(sock=%d %s offset=%d asklen=%d comlen=%d)\n", connect->getSenderIdent(),
           filename.data(), offset, asklen, comlen);
    memcpy(ask->name, filename.data(), pathlen);
    if (!connect->s_noacksendcommand(pass, buf, comlen)) {
      LOGAR("GLU:  !noacksendcommand");
      return dataonlyptr(nullptr);
    }
    return connect->receivedataonly_s(pass, asklen);
  };

  int posearlier(int pos, uint32_t starttime) {
#ifndef NOLOG
    time_t timt = starttime;
    LOGGER("postearlier %d %s", pos, ctime(&timt));
#endif
    for (int i = pos - 1; i >= 0; i--) { // CHANGED
      if (uint32_t tim = timeatpos(i)) {
        if (tim <= starttime) {
          LOGGER("pos=%d\n", i + 1);
          return i + 1;
        } else {
          LOGAR("pos=-1?");
          return -1;
        }
      }
    }
    LOGAR("pos=0");
    return 0;
  }

  int getbackuptimestream(uint32_t starttime) {
    decltype(auto) poldat = getPolldata();
    int pos = firstnotless(poldat, starttime) - beginpolls();
    LOGGER("GLU: getbackuptimestream pos=%d\n", pos);
    return pos;
  }
  int getbackuptimescan(uint32_t starttime) {
    decltype(auto) scandat = getScandata();
    int pos = firstnotless(scandat, starttime) - &scandat[0];
    LOGGER("GLU: getbackuptimescan pos=%d\n", pos);
    return pos;
  }
  /*
bool setbackuptimes(crypt_t *pass,int sock,int ind,uint32_t starttime) {
  const int pathlen=infopath.size()+1;
  constexpr const int ali=alignof(struct askfile);
  const int comlen=((sizeof(askfile)+(pathlen+ali-1))/ali)*ali;
  const int totlen=sizeof(askfile)+(pathlen);
  const int comlen2=(ali-totlen%ali)+totlen;
  assert(comlen==comlen2);
  alignas(ali) uint8_t buf[comlen];
  struct askfile *ask=reinterpret_cast<askfile *>(buf);
  const int asklen= offsetof(Info,pollinterval);
  ask->com=saskfile;ask->off=0;ask->len=asklen;
  memcpy(ask->name,infopath.data(),pathlen);
  if(!noacksendcommand(pass,sock,buf,comlen) ) {
      return false;
      }
     dataonlyptr res=receivedata(sock,pass, asklen) ;

  } */
  uint32_t getbackuptimehistory(uint32_t starttime) {
    int pos = gettimepos(starttime);
    const int endpos = getAllendhistory();
    const int first = getstarthistory();
    if (pos < first)
      pos = first;
    else {
      if (pos > endpos)
        pos = endpos;
      else {
        while (pos > first && timeatpos(pos) > starttime) {
          LOGSTRING("GLU:  > \n");
          pos--;
        }
        while (pos < endpos && timeatpos(pos) < starttime) {
          LOGSTRING("GLU:  < \n");
          pos++;
        }
      }
    }
#ifndef NOLOG
    time_t tim = starttime;
    LOGGER("GLU: getbackuptimehistory pos=%d %s", pos, ctime(&tim));
#endif
    return pos;
  }
  /*
void setbackuptime(int ind,uint32_t starttime) {
   setbackuptimestream(ind,starttime)  ;
   setbackuptimescan(ind,starttime)  ;
   setbackuptimehistory(ind,starttime)  ;
   }
   */
  void backhistory(int pos);
  void backcalibrated(int pos, bool history);
  void backstream(int pos);

  bool setbackuptime(crypt_t *pass, Connect *connect, int ind, uint32_t starttime) {

    constexpr const int asklen = offsetof(Info, pollinterval);
    constexpr const int minlen = offsetof(Info, pollcount);
    LOGGER("GLU: %s setbackuptime %u asklen=%d\n", shortsensorname()->data(),
           starttime, asklen);
    auto dontdestroy = getfromfile(pass, connect, infopath, 0, asklen);
    dataonly *dat = dontdestroy.get();
    if (dat == nullptr) {
      LOGSTRING("GLU: ==nullptr\n");
      return false;
    }

    LOGGER("GLU: len=%d\n", dat->len);

    if (dat->len >= minlen) {
      const Info *infothere = reinterpret_cast<const Info *>(dat->data);
      if (getinfo()->update[ind].scanstart == 0) {
        uint32_t scantime = infothere->lastscantime;
        uint32_t scanend = infothere->scancount;
#ifndef NOLOG
        uint32_t scanstart =
#endif
            getinfo()->update[ind].scanstart =
                (scantime < starttime) ? scanend : getbackuptimescan(starttime);
        LOGGER("GLU: scanstart=%d scancount=%d\n", scanstart, scanend);
      } else {
        LOGGER("GLU scanstart=%d\n", getinfo()->update[ind].scanstart);
      }
      if (getinfo()->update[ind].histstart ==
          0) { // TODO why only when it is zero?
        // Why not just the from the position with that time here?
        // Why get it when it is not used?
        uint32_t histend = infothere->endhistory;
        int histpos;

#ifndef NOLOG
        uint32_t histstart =
#endif
            getinfo()->update[ind].histstart =
                (histpos = posearlier(histend, starttime) >= 0)
                    ? histpos
                    : getbackuptimehistory(starttime);

        LOGGER("GLU: hist start=%d endhistory=%d\n", histstart, histend);
      } else {
        LOGGER("GLU histstart=%d\n", getinfo()->update[ind].histstart);
      }
      if (getinfo()->update[ind].streamstart == 0) {
#ifndef NOLOG
        uint32_t streamend = (dat->len < asklen) ? 0 : infothere->pollcount;
#endif
#ifndef NOLOG
        uint32_t streamstart =
#endif
            getinfo()->update[ind].streamstart = getbackuptimestream(starttime);
        LOGGER("GLU: %s streamstart=%d streamend=%d\n", showsensorname().data(),
               streamstart, streamend);
      } else {
        LOGGER("GLU: %s streamstart=%d\n", showsensorname().data(),
               getinfo()->update[ind].streamstart);
      }
    }
    return true;
  }

  // constexpr const int streamupdatebit=1<<15;
  static uint16_t streamupdatecmd(int sensindex) {
    return sensindex < 0 ? 0 : (streamupdatebit | sensindex);
  }

  void setupdatechange(int maxind, uint32_t updatestate::*member,
                       uint32_t value) {
    auto *info = getinfo();
    if (!info)
      return;
    updatestate *up = info->update;
    for (int i = 0; i < maxind; i++) {
      if (up[i].*member > value)
        up[i].*member = value;
    }
  }
  void setstarthistback(int maxint, uint32_t histchange) {
    setupdatechange(maxint, &updatestate::histstart, histchange);
  }
  void setrawstreamstart(int maxint, uint32_t newvalue) {
    setupdatechange(maxint, &updatestate::rawstreamstart, newvalue);
  }
  /*
  DOESN"T work with bitfield members
  template <typename VALUE_T>
  void setupdatevalue(int maxind,uint32_t updatestate::*member,VALUE_T value ) {
      updatestate  *up= getinfo()->update;
      for(int i=0;i<maxind;i++) {
                      up[i].*member=value;
          }
      } */

  void setsendstreaming(int maxind) {
    auto *info = getinfo();
    if (!info)
      return;
    updatestate *up = info->update;
    for (int i = 0; i < maxind; i++) {
      up[i].sendstreaming = true;
    }
  }
  void setsendKAuth(int maxind) {
    updatestate *up = getinfo()->update;
    for (int i = 0; i < maxind; i++) {
      up[i].sendKAuth = true;
    }
  }

  void rebaseDirectStreamWindow(uint32_t starttime, uint32_t retainFrom = 0) {
    auto *info = getinfo();
    if (!info || !starttime)
      return;

    const int64_t shiftMinutes =
        (static_cast<int64_t>(starttime) - info->starttime) / 60;
    int first = 0;
    int end = 0;
    if (retainFrom && shiftMinutes > 0 && shiftMinutes < pollcount()) {
      // Move only towards lower indices. Keep the existing minute phase so
      // every surviving timestamp maps to its old slot minus the same shift.
      const int count = pollcount();
      for (int from = shiftMinutes; from < count; ++from) {
        const int to = from - shiftMinutes;
        const auto scan = polls[from];
        if (scan.getmgdL() > 0 && scan.t >= retainFrom) {
          polls[to] = scan;
          polls[to].id = to;
          rawpolls[to] = rawpolls[from];
          temppolls[to] = temppolls[from];
          if (!end)
            first = to;
          end = to + 1;
        } else {
          polls[to] = {};
          rawpolls[to] = {};
          temppolls[to] = 0;
        }
      }
      if (end)
        starttime = info->starttime + shiftMinutes * 60;
    }

    // The Health Connect cursor is a poll index, and direct-stream indices
    // count minutes from starttime. Left alone it points into the old window:
    // past pollcount the export stalls, and once pollcount catches up it
    // resumes there, skipping every reading refilled below it. Carry the
    // cursor to the same minute in the new window instead; resetting it
    // would re-send what was already exported, and Health Connect keeps
    // duplicates. 0 (a window that starts past the cursor) means "from
    // pollstart", i.e. everything in the new window is still to export.
    if (const int cursor = info->healthconnectiter; cursor > 0) {
      const int64_t moved = cursor - shiftMinutes;
      info->healthconnectiter = static_cast<uint16_t>(
          std::clamp<int64_t>(moved, 0, UINT16_MAX));
    }

    info->setStreamStart(starttime);
    info->pollcount = end;
    info->pollstart = first;
    info->lastHistoricLifeCountReceivedPos = 12;

    auto clearTail = [end](auto &lane) {
      if (auto *data = std::data(lane))
        std::fill(data + end, data + std::size(lane), std::remove_reference_t<decltype(*data)>{});
    };
    clearTail(polls);
    clearTail(rawpolls);
    clearTail(temppolls);

    if (retainFrom && shiftMinutes > 0) {
      const auto shiftCursor = [shiftMinutes](int64_t cursor) {
        return std::max<int64_t>(0, cursor - shiftMinutes);
      };
      const auto upload = __atomic_load_n(&info->nightiter, __ATOMIC_RELAXED);
      nightscoutHistoryProgress.rewind(shiftCursor(upload), info->nightiter);
      info->broadcastfrom = shiftCursor(info->broadcastfrom);
      info->libreCurrentIter = shiftCursor(info->libreCurrentIter);
    }

    for (auto &up : info->update) {
      up.streamstart = 0;
      up.rawstreamstart = 0;
      up.changedstreamstart = true;
      up.sendstreaming = true;
    }
  }

  void sendbluetoothOn(int maxind) {
    updatestate *up = getinfo()->update;
    for (int i = 0; i < maxind; i++) {
      up[i].sendbluetoothOn = true;
    }
  }

  void setsiScan(int maxind) {
    updatestate *up = getinfo()->update;
    for (int i = 0; i < maxind; i++) {
      up[i].siScan = false;
    }
  }

  int updateKAuth(crypt_t *pass, Connect *connect, int ind);
  void setsendhiststart() {
    const int maxind = getgetsendnr();
    updatestate *up = getinfo()->update;
    for (int i = 0; i < maxind; i++) {
      up[i].sendhiststart = true;
    }
  }
  /*
  sendscan:
  0: don't send history
  1: also via stream
  2: also via scan
  */
private:
  int sendSistate(const pathconcat *sfile, crypt_t *pass, Connect *connect) {
    const char *statename = sfile->data();
    Readall<unsigned char> stateBytes(statename);
    if (!stateBytes.data() || !stateBytes.size()) {
      LOGGER("GLU: %s doesn't exist\n", statename);
      return 2;
    }
    const auto relstate = absToRel(*sfile);
    LOGGER("statefile=%s\n", statename);
    if (!connect->senddata(pass, 0, stateBytes.data(), stateBytes.size(),
                  relstate)) {
      LOGGER("GLU: senddata %s failed\n", relstate.data());
      return 0;
    }
    return 1;
  }

public:
  int sendSibionicsState(crypt_t *pass, Connect *connect, int ind) {
    int waslock = getinfo()->lockcount;
    if (getinfo()->update[ind].rawstreamstart < waslock) {
      int res = sendSistate(&binstatefile, pass, connect);
      /*
      if(res==2) {
          res=sendSistate(&statefile,pass,sock);
         } */
      if (res == 1) {
        getinfo()->update[ind].rawstreamstart = waslock;
      }
      return res;
    }
    return 2;
  }

  int updatestream(crypt_t *pass, Connect *connect, int ind, int sensindex,
                   int sendscan) {
    getinfo()->update[ind].changedstreamstart = false;
    int streamstart = getinfo()->update[ind].streamstart;
    LOGGER(
        "updatestream sock=%d ind=%d sensindex=%d streamstart=%d sendscan=%d\n",
        connect->getSenderIdent(), ind, sensindex, streamstart, sendscan);
    struct {
      uint32_t pollcount;
      double pollinterval;
      uint32_t lockcount;
      uint8_t streamingIsEnabled;
    } pollinfo;
    constexpr const int off = offsetof(Info, pollcount);
    constexpr const int len = offsetof(Info, streamingIsEnabled) +
                              sizeof(Info::streamingIsEnabled) - off;
    memcpy(&pollinfo, meminfo.data() + off, len);
    const int streamend =
        std::min<int>(pollinfo.pollcount, pollStorageCapacity());
    if (streamstart < streamend) {
      const struct ScanData *startstreambuf = polls.data();
      const uint16_t cmd = streamupdatecmd(sensindex);
#ifndef NOLOG
      const struct ScanData *fn = startstreambuf + streamstart;
      time_t tim = fn->t;
      LOGGER("GLU: streamstart=%d streamend=%d %s %.1f (%d) dowith=%d %s",
             streamstart, streamend, polluit.data(), fn->getmgdL() / convfactordL,
             fn->getmgdL(), cmd, ctime(&tim));
#endif

      if (!connect->senddata(pass, streamstart, startstreambuf + streamstart,
                    startstreambuf + streamend, polluit)) {
        LOGSTRING("GLU: senddata polls.dat failed\n");
        return 0;
      }

      // Send rawpolls.dat (raw sensor values) for the same range
      {
        const struct RawData *rawbuf = rawpolls.data();
        if (rawbuf) {
          if (!connect->senddata(pass, streamstart, rawbuf + streamstart,
                        rawbuf + streamend, rawpolluit)) {
            LOGSTRING("GLU: senddata rawpolls.dat failed\n");
            return 0;
          }
        }
      }

      // Send temppolls.dat (temperature values) for the same range
      {
        const uint16_t *tempbuf = temppolls.data();
        if (tempbuf) {
          if (!connect->senddata(pass, streamstart, tempbuf + streamstart,
                        tempbuf + streamend, temppolluit)) {
            LOGSTRING("GLU: senddata temppolls.dat failed\n");
            return 0;
          }
        }
      }

      struct {
        uint16_t endStreamhistory;
        uint16_t startedwithStreamhistory;
      } endinfo;
      std::vector<subdata> vect;
      bool wrotehistory = false;
      const bool sendhiststart = getinfo()->update[ind].sendhiststart;
      switch (sendscan) {
      case 1: {
        memcpy(&endinfo, &getinfo()->endStreamhistory, sizeof(endinfo));
        int res = newsendhistory(pass, connect, ind, sensindex, true,
                                 endinfo.endStreamhistory);
        switch (res) {
        case 0:
          return 0;
        case 1: {
          wrotehistory = true;
          vect.reserve(3 + sendhiststart);
          break;
        };
        default:
          vect.reserve(2 + sendhiststart);
        };
      }; break;
      case 2: {
        memcpy(&endinfo, &getinfo()->endStreamhistory, sizeof(endinfo));
        int res = oldsendhistory(pass, connect, ind, sensindex, false,
                                 endinfo.endStreamhistory);
        switch (res) {
        case 0:
          return 0;
        case 1: {
          wrotehistory = true;
          vect.reserve(3 + sendhiststart);
          break;
        };
        default:
          vect.reserve(2 + sendhiststart);
        };
        break;
      }
      default:
        vect.reserve(2);
        break;
      };
      vect.push_back({reinterpret_cast<uint8_t *>(&pollinfo), off, len});
      bool updateStarttime = false;
      if (isSibionics()) {
        if (!getinfo()->update[ind].siStream && pollcount() > 0 &&
            getinfo()->siDeviceName[0] && getinfo()->deviceaddress[0] &&
            getinfo()->siDeviceNamelen > 3) {
          updateStarttime = true;
          LOGAR("updateStream send starttime, deviceName and deviceAddress");
          vect.push_back(
              {reinterpret_cast<const senddata_t *>(&getinfo()->starttime),
               offsetof(Info, starttime), 4});
          vect.push_back({reinterpret_cast<const senddata_t *>(
                              &getinfo()->siDeviceNamelen - 1),
                          offsetof(Info, siDeviceNamelen) - 1, 19});
          vect.push_back(
              {reinterpret_cast<const senddata_t *>(getinfo()->deviceaddress),
               offsetof(Info, deviceaddress), deviceaddresslen});
        }
      } else {
        // CareSens Air's sensor start comes from the transmitter, as with
        // Accu-Chek. Upstream also mirrors the sensorInfo file so a follower
        // can take over the algorithm; that sync is not ported.
        if (isAccuChek() || isAir()) {
          if (!getinfo()->update[ind].siStream && pollcount()) {
            updateStarttime = true;
            LOGAR("updateStream send starttime");
            vect.push_back(
                {reinterpret_cast<const senddata_t *>(&getinfo()->starttime),
                 offsetof(Info, starttime), 4});
          }
        } else {
          if (isDexcom() && !getinfo()->update[ind].siStream && pollcount()) {
            updateStarttime = true;
            LOGAR("updateStream send starttime");
            vect.push_back(
                {reinterpret_cast<const senddata_t *>(&getinfo()->starttime),
                 offsetof(Info, starttime), 4});
            vect.push_back(
                {reinterpret_cast<const senddata_t *>(getinfo()->DexDeviceName),
                 offsetof(Info, DexDeviceName), 12});
            vect.push_back(
                {reinterpret_cast<const senddata_t *>(getinfo()->deviceaddress),
                 offsetof(Info, deviceaddress), deviceaddresslen});
          }
        }
        if (wrotehistory) {
          vect.push_back({reinterpret_cast<const senddata_t *>(&endinfo),
                          offsetof(Info, endStreamhistory), sizeof(endinfo)});
        }
      }
      if (sendhiststart) {
        vect.push_back(
            {reinterpret_cast<const senddata_t *>(&getinfo()->starthistory),
             offsetof(Info, starthistory), sizeof(getinfo()->starthistory)});
      }

      vect.push_back(
          {reinterpret_cast<const senddata_t *>(&getinfo()->broadcastfrom),
           offsetof(Info, broadcastfrom), sizeof(getinfo()->broadcastfrom)});
      if (!connect->senddata(pass, vect, infopath, cmd,
                    reinterpret_cast<const uint8_t *>(&streamstart),
                    sizeof(streamstart))) {
        LOGSTRING("GLU: senddata info.data failed\n");
        return 0;
      }
      if (updateStarttime) {
        if (!writeStartime(pass, connect, sensindex)) {
          return 0;
        }
        getinfo()->update[ind].siStream = true;
      }

      if (!getinfo()->update[ind].changedstreamstart) {
        LOGGER("streamstart=%d\n", streamend);
        getinfo()->update[ind].streamstart = streamend;

      } else {
        LOGSTRING("startchanged\n");
      }
      if (sendhiststart)
        getinfo()->update[ind].sendhiststart = false;
      if (isLibre3() || isDexcom() || isAir()) {
        int endhistory = getScanendhistory();
        if (oldsendhistory(pass, connect, ind, sensindex, true, endhistory))
          return 1;
        return 0;
      }

      return 1;
    } else {
      if (getinfo()->update[ind].sendbluetoothOn) {
        constexpr const int offset = offsetof(Info, streamingIsEnabled);
        if (!connect->senddata(pass, offset, meminfo.data() + offset, 1,
                      infopath)) {
          LOGSTRING("GLU: senddata bluetoothON info.data failed\n");
          return 0;
        }
        getinfo()->update[ind].sendbluetoothOn = false;
        return 1;
      }
    }
    return 2;
  }

private:
  int sendhistoryinfo(crypt_t *pass, Connect *connect, int sensorindex,
                      uint32_t histstart, uint32_t endhistory);
  // int sendhistory(crypt_t *pass,int sock,int ind,int sendindex,bool) ;
  int oldsendhistory(crypt_t *pass, Connect *connect, int ind, int sensorindex,
                     bool sendinfo, int histend);
  int newsendhistory(crypt_t *pass, Connect *connect, int ind, int sensorindex,
                     bool sendStream, int histend);

public:
  int updatescan(crypt_t *pass, Connect *connect, int ind, int sensorindex, bool,
                 int sendstream);
  int updatescanalg(crypt_t *pass, Connect *connect, int ind, int sensorindex,
                    int alsostream) {
    return updatescan(pass, connect, ind, sensorindex, false, alsostream) & 3;
  }
  int lastlifecount = 0;
  time_t timelastcurrent = 0;
  time_t lifeCount2time(uint32_t lifecount) {
    time_t uit;
    if (lastlifecount) {
      uit = timelastcurrent - 60LL * (lastlifecount - (int64_t)lifecount);
    } else {
      uit = getstarttime() + 60LL * (lifecount + 1);
    }
    LOGGER("timelastcurrent=%ld lastlifecount=%d "
           "lifeCount2time(lifecount=%d)=%lld\n",
           timelastcurrent, lastlifecount, lifecount, uit);
    return uit;
  }

  bool sensorerror = false;
  uint32_t sensorErrorTime = 0;
  uint32_t sensorErrorStart = 0;
  uint32_t sensorErrorCode = 0;
  uint32_t sensorErrorFrames = 0;
  uint32_t lastPacketTime = 0;
  bool persistentSensorError = false;
  bool replacesensor = false;
  bool dexcomWarmingUp = false;
  // Libre 2 frames arrive, but there is no saved state to read them with until an NFC scan.
  bool awaitsScan = false;

  bool receivingPackets(uint32_t nu) const {
    return lastPacketTime && nu >= lastPacketTime && (nu - lastPacketTime) < (10 * 60);
  }
  bool isScanNeeded(uint32_t nu) const { return awaitsScan && receivingPackets(nu); }

  /**
   * Start or refresh an error episode. Libre 2 errors are kept until a valid reading
   * clears them; ten minutes of continuous failure marks the sensor for replacement.
   */
  void setSensorError(uint32_t nu, uint32_t code = 0) {
    // A packet after a long silent gap starts a new episode; otherwise the first bad
    // frame after a ten-minute link loss would immediately claim the sensor is finished.
    const bool staleEpisode =
        sensorerror &&
        (nu < sensorErrorTime || (nu - sensorErrorTime) >= (10 * 60));
    if (!sensorerror || staleEpisode) {
      sensorErrorStart = nu;
      sensorErrorCode = code;
      sensorErrorFrames = 0;
      replacesensor = false;
    } else if (code) {
      sensorErrorCode = code;
    }
    sensorerror = true;
    sensorErrorTime = nu;
    ++sensorErrorFrames;
    persistentSensorError = true;
    if (sensorErrorStart && nu >= sensorErrorStart &&
        (nu - sensorErrorStart) >= 10 * 60) {
      replacesensor = true;
    }
  }

  void clearSensorError() {
    sensorerror = false;
    sensorErrorTime = 0;
    sensorErrorStart = 0;
    sensorErrorCode = 0;
    sensorErrorFrames = 0;
    persistentSensorError = false;
    replacesensor = false;
    dexcomWarmingUp = false;
  }

  // A lone frame without a value is a gap, not a sensor error: the error shows once three
  // received frames in a row had none. Frames that never arrived do not count.
  static constexpr uint32_t sensorErrorShowFrames = 3;
  bool hasSensorError(uint32_t nu) const {
    if (!sensorerror) return false;
    if (persistentSensorError) {
      if (sensorErrorFrames < sensorErrorShowFrames)
        return false;
      // Keep the error until a valid reading, but do not mask a link that stopped
      // delivering frames: after ten minutes without a packet, no connection is the
      // truthful state.
      return lastPacketTime == 0 || nu < lastPacketTime ||
             (nu - lastPacketTime) < (10 * 60);
    }
    return (nu - sensorErrorTime) < (60 * (isDexcom() ? 15 : 10));
  }

  bool isDexcomWarmingUp(uint32_t now) const {
    if (!dexcomWarmingUp) return false;
    // The driver may intentionally wait until the warm-up ends to reconnect.
    const uint32_t start = getstarttime();
    return (start && now >= start &&
            now - start < static_cast<uint32_t>(getWarmupSEC())) ||
           hasSensorError(now);
  }

  std::vector<int> viewed;
  int getSiIndex() const { return getinfo()->lockcount; }
  void setSiIndex(int index) { getinfo()->lockcount = index; }
  // Air alone uses lockcount as its algorithm cursor; never call SI accessors on it.
  int getLastAir() const { return getinfo()->lockcount; }
  void setLastAir(int index) { getinfo()->lockcount = index; }

  uint32_t receivehistory = 0;
  int retried = 0;
  bool scannedAddress = false;
  void setbroadcastfrom(int br) {
    LOGGER("setbroadcastfrom(%d)\n", br);
    getinfo()->broadcastfrom = br;
  }
  int getbroadcastfrom() const { return getinfo()->broadcastfrom; }

  void setNotchinese() {
    if (isSibionics()) {
      getinfo()->notchinese = true;
      LOGAR("setNotchinese()");
    }
  }
  bool notchinese() const { return isSibionics() && getinfo()->notchinese; }
  uint8_t siSubtype() const { return getinfo()->siType; }
  int previousstream = -1;

public:
  int getmaxmgdL() const {
    if (isDexcom() || isAccuChek())
      return 400;
    if (isSibionics())
      return 450;
    return 500;
  }
  int getminmgdL() const { return 40; }
  void setSiAdd2Index(int32_t add) {
    setstarthistory(add);
    //        getinfo()->starthistory=add;
  }
  int siAddedIndex(int index) const { return index + getinfo()->starthistory; }

  void resetSiIndex();

  int updateCali(crypt_t *pass, Connect *connect, int ind, int sensorindex) {
    uint32_t wascaliNr = getinfo()->caliNr;
    uint32_t updatefrom = getinfo()->caliUpdated[ind];
    if (updatefrom == wascaliNr)
      return 2;
    std::vector<subdata> vect;
    if (updatefrom < wascaliNr) {
      vect.reserve(2);
      int caliStart =
          offsetof(Info, caliPara) + sizeof(Info::caliPara[0]) * updatefrom;
      int caliEnd =
          offsetof(Info, caliPara) + sizeof(Info::caliPara[0]) * wascaliNr;

      vect.push_back(
          {meminfo.data() + caliStart, caliStart, caliEnd - caliStart});
    } else {
      vect.reserve(1);
    }
    vect.push_back({reinterpret_cast<const senddata_t *>(&wascaliNr),
                    offsetof(Info, caliNr), 4});
    const uint16_t calibratedstartcmd = startcalibratedupdate | sensorindex;
    if (!connect->senddata(pass, vect, infopath, calibratedstartcmd,
                  reinterpret_cast<const uint8_t *>(&updatefrom),
                  sizeof(updatefrom))) {
      LOGAR("updateCali: senddata info.data failed");
      return 0;
    }
    LOGGER("updateCali sock=%d ind=%d sensorindex=%d caliNR=%u updatefrom=%u\n",
           connect->getSenderIdent(), ind, sensorindex, wascaliNr, updatefrom);
    getinfo()->caliUpdated[ind] = wascaliNr;
    return 1;
  }
  int addCali(uint32_t tim, float weight, double a, double b) {
    return getinfo()->addCali(tim, weight, a, b);
  }
  int removeCali(uint32_t tim) { return getinfo()->removeCali(tim); }
  bool hide = false;

  int getLastIndex() const {
    if (const ScanData *last = lastValidStream()) {
      return last->getid();
    }
    return -1;
  }

  bool hasData(uint32_t nu) const {
    if (isAccuChek()) {
      if (pollcount() >= 4000)
        return false;
    } else {
      if (isDexcom()) {
        if (pollcount() >= getmaxdexcount())
          return false;
      } else if (isAir()) {
        if (pollcount() > 4320)
          return false;
      } else {
        /*
           if(isLibre3()) {
                  if(pollcount()>=getinfo()->wearduration2)
                      return false;
                  }
            else
            */
        {
          return false;
        }
      }
    }
    const uint32_t diff = nu - lastused();
    const bool res = diff < youngsensorsecs;
    LOGGER("hasData nu=%d lastused=%d diff=%d return=%d\n", nu, lastused(),
           diff, res);
    return res;
  }
  //         return
  //         ((isAccuChek()&&pollcount()<4000)||(isDexcom()&&pollcount()<maxdexcount))&&
  //         (nu-lastused())< youngsensorsecs
};

struct lastscan_t {
  int sensorindex;
  const ScanData *scan;
  uint32_t showtime;
};
// #endif
