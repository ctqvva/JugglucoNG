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

#pragma once
#include <condition_variable>
#include <string_view>
#include <thread>
// #include <pthread.h>
#include <vector>
#ifndef HAVE_NOPRCTL
#include <sys/prctl.h>
#endif
#include <signal.h>
#include <unistd.h>
// #include <sys/syscall.h>
#include <setjmp.h>
#include <stdlib.h>
#include <sys/socket.h>

#include "myfdsan.h"
#include <jni.h>
inline int mytag() { return 0; }

extern void setBlueMessage(int ident, bool val);
constexpr const char defaultport[]{
#ifdef RELEASEID
    "8795"
#else
    "9113"
#endif

};

#include "destruct.hpp"
#include "inout.hpp"
#include "net/Connect.hpp"
#include "net/TCPConnect.hpp"
#include "net/backup.hpp"
#include "net/netstuff.hpp"
#include "net/passhost.hpp"
#include "sensoren.hpp"

#include "settings/settings.hpp"

#include "mirrorerror.h"
#include "mirrorstatus.hpp"
#ifdef WEAROS_MESSAGES
extern bool wearmessages[];
#endif
/*
inline void closesock(int &sock) {
    if(sock>=0) {
        LOGGER("%d ",sock);
        ::shutdown(sock,SHUT_RDWR);
        sock=-1;
        }
    }
    */
#ifndef TESTMENU
#include <mutex>
extern std::mutex change_host_mutex;
#endif
extern Connect *connections[];
extern bool networkpresent;
class Backup;
extern Backup *backup;
extern void startReceiverThread(int allindex);
extern Sensoren *sensors;
extern Settings *settings;
typedef pid_t tid_t;
struct numspan {
  int start;
  int end;
};
constexpr const int maxchanged = 100;
struct changednums {
  int len;
  struct numspan changed[maxchanged];
  uint32_t lastmeal;
  senddata_t reserved[28];
  uint32_t lastlastpos;
  void clear() {
    len = 1;
    changed[0] = {};
    lastmeal = 0;
    lastlastpos = 0;
  }
};
int updatenums(crypt_t *, Connect *connect, struct changednums *nums, int ind);
inline static constexpr const char backupdat[] = "backup.dat";
inline static constexpr const char orbackup[] = "orbackup.dat";
extern int hostsocks[];
extern std::vector<int> sendsocks;
extern uint32_t lastuptodate[];

// extern int tmpsocks[maxallhosts][passhost_t::maxip];
extern std::vector<crypt_t *> crypts;
struct updateone {
  int ind;
  int allindex;
  int startsensors; // vanwaaraf sensors.dat updaten

  uint8_t backupupdated;
  uint8_t reserved1;
  uint16_t iobupdated;
  uint32_t updatesettings;

  int32_t firstsensor;
  uint32_t starttime;
  uint16_t starttimeindex;
  bool resetdevices;
  bool RESERVED;
  bool sendnums;
  bool sendstream;
  bool sendscans;
  bool restore : 4;

  bool blueWatch : 1;

  bool sendNight : 1;
  bool sendLibre : 1;
  bool sendjugglucoid : 1;
  uint16_t startSendCalibrate;
  uint8_t NotUsed[14];
  struct changednums nums[2];
  void setCalibrate(uint16_t sensorindex) {
    if (sensorindex < startSendCalibrate)
      startSendCalibrate = sensorindex;
  }
  void setindex(int index, int allin) {
    LOGGER("setindex(%d,%d)\n", index, allin);
    ind = index;
    allindex = allin;
  }
  void setcrypt(crypt_t *ctx) {
    if (crypts.size() > ind) {
      crypts[ind] = ctx;
    } else {
      LOGGER("setcrypt ind (%d) <=crypts.size() (%d) delete %p\n", ind,
             crypts.size(), ctx);
      delete ctx;
    }
  }

  crypt_t *getcrypt() const;

  template <typename Self> auto *getConnect(this Self &&self) {
    return connections[self.allindex];
  }
  int &getsock() const {
    auto *con = ((TCPConnect *)getConnect());
    if (!con) {
      static int minone = -1;
      return minone;
    }
    return con->getSenderSock();
  }
  void setsock(int val) const {
    if (auto *con = ((TCPConnect *)getConnect())) {
      con->setSenderSock(val);
    }
  }
  void open();
  void close() {
    auto *con = connections[allindex];
    if (con) {
      con->closeSenderConnection();
      LOGGER("updateone close(%d)\n", con->getSenderIdent());
    }
    if (crypt_t *ctx = getcrypt()) {
      ascon_aead_cleanup(ctx);
    }
  }

  // void     setbackupstarttime(const uint32_t starttime);
  int updatenumsOnly();
  int updatenums();
  int updatestreamu();
  int updatescansu();
  int update();
  int updateiob();
  int numbertypes();
  int sendCalibrate();
  int sendCloneIobSnapshot();
  int sendCloneJournalSnapshot();
};

#include "maxsendtohost.h"
struct updatedata {
  struct turnserver_t {
    static constexpr int maxhostname = 192;
    static constexpr int maxusername = 96;
    static constexpr int maxpassword = 128;
    char hostname[maxhostname];
    char username[maxusername];
    char password[maxpassword];
    uint16_t port;
    uint16_t reserved;

    void clear() {
      hostname[0] = '\0';
      username[0] = '\0';
      password[0] = '\0';
      port = 3478;
      reserved = 0;
    }
  };

  int32_t hostnr;
  uint32_t receive;
  // uint32_t update;
  char port[6];
  bool hasrestore;
  uint8_t sendnr;
  passhost_t allhosts[maxallhosts];
  updateone tosend[maxsendtohost];
  uint8_t NRturnserver;
  uint8_t reservedturn[3];
  turnserver_t turnserver[1];

  // sourcesOnly: only the hosts this phone receives data from.
  void wakesender(uintptr_t kind = 8 /*wakeall*/, bool sourcesOnly = false);
  void wakestreamsender();
};

static constexpr const uintptr_t wakestream = 1;
static constexpr const uintptr_t wakescan = 2;
static constexpr const uintptr_t wakenums = 4;
static constexpr const uintptr_t wakeall = 8;
static constexpr const uintptr_t wakestop = 16;
static constexpr const uintptr_t wakeother = 32;
static constexpr const uintptr_t wakeend = 64;
static constexpr const uintptr_t wakesend = 128;
static constexpr const uintptr_t wakereconnect = 256;
static constexpr const uintptr_t wakestreamsend = 512;
/* Journal treatments. Their own reason: they used to travel on wakenums, which is raised by
   the native number paths, so whether a dose reached Nightscout depended on a calibration or
   a backup happening to come along. */
static constexpr const uintptr_t waketreatments = 1024;
/* Explicit Clone history recovery. Recovery uses the normal per-host sender
   thread, but gets its own wake reason so a large transfer never masquerades
   as live glucose work. */
static constexpr const uintptr_t wakerecovery = 2048;

int processCloneRecoveryAction(int sendindex);
int resumeCloneRecoveryForHost(int allindex, int sendindex);

class Backup {

  Mmap<unsigned char> mapdata;

public:
  static constexpr const uintptr_t wakestream = ::wakestream;
  static constexpr const uintptr_t wakescan = ::wakescan;
  static constexpr const uintptr_t wakenums = ::wakenums;
  static constexpr const uintptr_t wakeall = ::wakeall;
  static constexpr const uintptr_t wakestop = ::wakestop;
  static constexpr const uintptr_t wakeother = ::wakeother;
  static constexpr const uintptr_t wakeend = ::wakeend;
  static constexpr const uintptr_t wakesend = ::wakesend;
  static constexpr const uintptr_t wakereconnect = ::wakereconnect;
  static constexpr const uintptr_t wakestreamsend = ::wakestreamsend;
  static constexpr const uintptr_t waketreatments = ::waketreatments;
  static constexpr const uintptr_t wakerecovery = ::wakerecovery;
  struct condvar_t {
    uintptr_t dobackup = 0;
    std::mutex backupmutex;
    std::condition_variable backupcond;

    void wakebackuponly(uintptr_t kind) {
      std::lock_guard<std::mutex> lck(backupmutex);
      dobackup = kind | (dobackup & (wakeend | wakestop));
      backupcond.notify_one();
    }
    void wakebackup(uintptr_t kind) {
      {
        std::lock_guard<std::mutex> lck(backupmutex);
        auto wasdo = dobackup;
        dobackup = dobackup | kind;
        if (wasdo) {
          LOGGER("wakebackup %lx  no-notify\n", kind);
          return;
        }

        LOGGER("wakebackup %lx notify\n", kind);
      }
      backupcond.notify_one();
    }
  };

  std::vector<condvar_t *> con_vars;
  // Guards handing a con_vars slot from one sender thread to the next:
  // startthread installing a condition, a worker checking that the slot is
  // still its own, and the end of a worker closing and clearing it. Pause and
  // resume reach startthread without change_host_mutex, so this is its own
  // lock.
  std::mutex slot_mutex;
  // Held by every wake for as long as it uses a condition, so the condition
  // can't be deleted under it. Only ever wraps a wake (a backupmutex), never
  // a connection: closing an ICE sender goes through libjuice, whose own
  // threads wake senders while holding its lock.
  // Changing con_vars takes slot_mutex and then wake_mutex; reading it takes
  // either. Order: change_host_mutex, slot_mutex, wake_mutex, a backupmutex.
  std::mutex wake_mutex;
  // Runs f on sender i's condition, if it has one, while it can't be deleted.
  template <typename F> bool withsender(int i, F &&f) {
    const std::lock_guard<std::mutex> wakeLock(wake_mutex);
    if (i < 0 || static_cast<size_t>(i) >= con_vars.size())
      return false;
    if (condvar_t *el = con_vars[i]) {
      f(el);
      return true;
    }
    return false;
  }
  bool hassender(int i) {
    return withsender(i, [](condvar_t *) {});
  }
  size_t senderslots() {
    const std::lock_guard<std::mutex> wakeLock(wake_mutex);
    return con_vars.size();
  }
  bool wakesender(int i, uintptr_t kind) {
    return withsender(i, [kind](condvar_t *el) { el->wakebackup(kind); });
  }
  bool stopsender(int i, uintptr_t kind) {
    return withsender(i, [kind](condvar_t *el) { el->wakebackuponly(kind); });
  }
  struct updatedata *getupdatedata() {
    return reinterpret_cast<struct updatedata *>(mapdata.data());
  }
  const struct updatedata *getupdatedata() const {
    return reinterpret_cast<const struct updatedata *>(mapdata.data());
  }

  bool getshouldaskfordata() {
    const int len = getupdatedata()->hostnr;
    for (int i = 0; i < len; i++) {
      if (getupdatedata()->allhosts[i].receivefrom == 3)
        return true;
    }
    return false;
  }

  bool shouldaskfordata;
#ifndef WEAROS
  void sendLibreNumbers() {
    const int len = getupdatedata()->hostnr;
    for (int i = 0; i < len; i++) {
      passhost_t *ph = getupdatedata()->allhosts + i;
      if (ph->wearos) {
        int index = ph->index;
        if (index >= 0) {
          getupdatedata()->tosend[index].sendLibre = true;
        }
      }
    }
  }
  void sendNightNumbers() {
    const int len = getupdatedata()->hostnr;
    for (int i = 0; i < len; i++) {
      passhost_t *ph = getupdatedata()->allhosts + i;
      if (ph->wearos) {
        int index = ph->index;
        if (index >= 0) {
          getupdatedata()->tosend[index].sendNight = true;
        }
      }
    }
  }

#endif
  void startactivereceivers() {
    const int len = getupdatedata()->hostnr;
    for (int i = 0; i < len; i++) {
      hostsocks[i] = -1;
      passhost_t *ph = getupdatedata()->allhosts + i;
      if (ph->activereceive && !ph->deactivated) {
        setactivereceive(i, ph);
      }
    }
  }

  void resetindices() {
    LOGGER("resetindices hostnr=%d sendnr=%d\n", getupdatedata()->hostnr,
           getupdatedata()->sendnr);
    int maxsend = -1;
    for (int i = 0; i < getupdatedata()->hostnr; i++) {
      const int si = getupdatedata()->allhosts[i].index;
      if (si > -1) {
        getupdatedata()->tosend[si].setindex(si, i);
        if (si > maxsend)
          maxsend = si;
      }
    }
    getupdatedata()->sendnr = maxsend + 1;
    LOGGER("sendnr=%d\n", getupdatedata()->sendnr);
  }

  Backup(std::string_view base);

  void resensordata(int sensor) {
    if (sensor < 0) {
      LOGGER("resensordata(%d)\n", sensor);
      return;
    }
    for (int i = 0; i < getupdatedata()->sendnr; i++) {
      auto &host = getupdatedata()->tosend[i];
      if (host.firstsensor > sensor)
        host.firstsensor = sensor;
    }
  };

  void resendResetDevices(bool updateone::*datatype = &updateone::sendscans) {
    const int nr = getupdatedata()->sendnr;
    LOGGER("resendResetDevices sendnr=%d\n", nr);
    for (int i = 0; i < nr; i++) {
      auto &host = getupdatedata()->tosend[i];
      if (host.*datatype) {
        LOGGER("%d resetdevices=true\n", i);
        host.resetdevices = true;
      }
    }
  }

  bool sendScans() const {
    for (int i = 0; i < getupdatedata()->sendnr; i++) {
      auto &host = getupdatedata()->tosend[i];
      if (host.sendscans)
        return true;
    }
    return false;
  }
  const char *getmyport() const { return getupdatedata()->port; }
  void startreceiver(bool always = false) {
    if (receiveractive() && !always)
      return;
    ::stopreceiver();
    ::startreceiver(getupdatedata()->port, getupdatedata()->allhosts,
                    getupdatedata()->hostnr);
  }
  void stopreceiver() {
    ::stopreceiver();
    for (int i = 0; i < getupdatedata()->hostnr; i++) {
      if (getupdatedata()->allhosts[i].receivefrom) {
        int sock = hostsocks[i];
        if (sock >= 0) {
          LOGGER("shutdown %d\n", sock);
          ::shutdown(sock, SHUT_RDWR);
        }
      }
    }
  }
  ~Backup() { wakebackuponly(wakestop | wakeend); }
#include <netdb.h>
#include <sys/socket.h>

  static constexpr std::array<char, 17> zero{};
  const std::array<char, 17> getpass(int pos) const {
    if (getupdatedata()->allhosts[pos].haspass())
      return passback(getupdatedata()->allhosts[pos].pass);
    else
      return zero;
  }
  void getport(int pos, char *buf) {
    auto &host = getupdatedata()->allhosts[pos];
    const auto port = host.getport();
    if (port == 0 && !host.getActive())
      strcpy(buf, defaultport);
    else
      snprintf(buf, 6, "%d", port);
  }

  void addsize() {
    if (getupdatedata()->sendnr >= maxsendtohost) {
      const int newsendnr = getupdatedata()->sendnr + 1;
      int newlen = sizeof(updatedata) +
                   (newsendnr - maxsendtohost) * sizeof(struct updateone);
      int len = mapdata.size();
      if (newlen > len) {
        mapdata.extend(
            globalbasedir, backupdat,
            newlen); // Goes wrong because of existing pointers to old data
      }
    }
  }
  void deupdated() {
    for (int i = 0; i < getupdatedata()->sendnr; i++)
      if (getupdatedata()->tosend[i].backupupdated == 1)
        getupdatedata()->tosend[i].backupupdated = 0;
  }
  void deletestart(int sendindex) {
    for (int i = 0; i < (getupdatedata()->hostnr); i++) {
      auto &host = getupdatedata()->allhosts[i];
      if (!host.deactivated) {
        int sin = host.index;
        if (sin >= sendindex) {
          if (stopsender(sin, Backup::wakestop)) {
            const int sock = getupdatedata()->tosend[sin].getsock();
            LOGGER("called wakestop %d\n", sin);
            LOGGER(" shutdown %d\n", sock);
            ::shutdown(sock, SHUT_RDWR);
          }
        }
      }
    }
    if (--getupdatedata()->sendnr != sendindex) {
      int fromend = getupdatedata()->sendnr - sendindex;
      memmove(getupdatedata()->tosend + sendindex,
              getupdatedata()->tosend + sendindex + 1,
              fromend * sizeof(getupdatedata()->tosend[0]));
      delete crypts[sendindex];
      memmove(&crypts[sendindex], &crypts[sendindex + 1],
              fromend * sizeof(crypts[0]));
      crypts[getupdatedata()->sendnr] = nullptr;
      LOGGER("crypts[%d]=nullptr\n", getupdatedata()->sendnr);
    }
    stopsender(getupdatedata()->sendnr, Backup::wakestop | Backup::wakeend);
  }
  void deleteend(int sendindex) {
    for (int i = 0; i < backup->getupdatedata()->hostnr; i++) {
      const int sin = getupdatedata()->allhosts[i].index;
      if (sin > sendindex) {
        --getupdatedata()->allhosts[i].index;
        LOGGER("allhosts[%d].index=%d\n", i,
               getupdatedata()->allhosts[i].index);
      }
    }
  }
  void setindices(int start) {
    for (int i = start; i < getupdatedata()->hostnr; i++) {
      const int si = getupdatedata()->allhosts[i].index;
      if (si > -1) {
        getupdatedata()->tosend[si].setindex(si, i);
      }
    }
  }

  void deletehost(int index) {
    if (index >= getupdatedata()->hostnr)
      return;
    LOGGER("deletehost(%d)\n", index);
    auto &thehost = getupdatedata()->allhosts[index];
    if (thehost.activereceive) {
      endactivereceive(index);
    }
    if (getupdatedata()->allhosts[index].receivefrom) {
      int sock = hostsocks[index];
      if (sock >= 0) {
        LOGGER("%d: close(%d)\n", index, sock);
        ::shutdown(sock, SHUT_RDWR);
        // if(get_owner_tag(sock)==mytag())
        ::sockclose(sock);
        hostsocks[index] = -1;
      }
    }
    bool wasnet = networkpresent;
    networkpresent = false;
    const int sendindex = getupdatedata()->allhosts[index].index;
    if (sendindex >= 0) {
      deletestart(sendindex);
    }
    // The transport object belongs to the deleted host. Detached threads may
    // still hold it, so it is flagged and ended, never freed; libjuice teardown
    // can block, so it runs off the caller's (often the UI) thread.
    Connect *retired = connections[index];
    if (retired) {
      retired->setReceiverCommandsEnabled(false);
      retired->finish = true;
      std::thread([retired] { retired->endConnection(); }).detach();
    }
    if (--getupdatedata()->hostnr != index) {
      LOGGER("--hostnr %d\n", getupdatedata()->hostnr);
      int fromend = getupdatedata()->hostnr - index;
      memmove(getupdatedata()->allhosts + index,
              getupdatedata()->allhosts + index + 1,
              fromend * sizeof(getupdatedata()->allhosts[0]));
      memmove(hostsocks + index, hostsocks + index + 1,
              fromend * sizeof(hostsocks[0]));
      memmove(lastuptodate + index, lastuptodate + index + 1,
              fromend * sizeof(lastuptodate[0]));
      memmove(connections + index, connections + index + 1,
              fromend * sizeof(connections[0]));
      for (int i = index; i < getupdatedata()->hostnr; ++i) {
        if (connections[i])
          connections[i]->setindex(i);
      }
    }
    // The freed last slot keeps the retired object (after a shift it would
    // otherwise hold a copy of its live neighbour) until changehost replaces it.
    connections[getupdatedata()->hostnr] = retired;

    if (sendindex >= 0) {
      deupdated();
      deleteend(sendindex);
    }

    if (getupdatedata()->hostnr == 0) {
      getupdatedata()->sendnr = 0;
      stopreceiver();
    }
    setindices(index);
    if (!networkpresent)
      networkpresent = wasnet;
  }
  void clearhost(int index) {
    LOGGER("clearhost(%d)\n", index);
    updateone &host = getupdatedata()->tosend[index];
    if (int so = host.getsock(); so != -1) {
      LOGGER("shutdown(%d)\n", so);
      ::shutdown(so, SHUT_RDWR);
    }

    sensors->updateinit(index);

    host.startsensors = 0;
    host.firstsensor = 0;
    host.updatesettings = 0;
    host.startSendCalibrate = 0;
    host.backupupdated = 0;
    host.iobupdated = 0;
    host.starttime = 0;
    host.starttimeindex = UINT16_MAX;
    host.resetdevices = false;
    host.sendjugglucoid = false;

    host.blueWatch = false;
    host.sendNight = false;
    host.sendLibre = false;

    host.nums[0].clear();
    host.nums[1].clear();
    LOGGER("end clearhost nums[0].lastlastpos==%d nums[1].lastlastpos==%d\n",
           host.nums[0].lastlastpos, host.nums[1].lastlastpos);
  }
  void resetall() {
    if (getupdatedata()->sendnr > 0)
      deletestart(0);
    getupdatedata()->receive = 0;
    getupdatedata()->port[0] = '\0';
    getupdatedata()->sendnr = 0;
    getupdatedata()->hostnr = 0;
    int lenc = crypts.size();
    for (int i = 0; i < lenc; i++) {
      LOGGER("crypts[%d]=nullptr\n", i);
      delete crypts[i];
      crypts[i] = nullptr;
    }
    //    fill(crypts.begin(),crypts.end(),nullptr);
  }
  void changereceiver(int allindex, int index, const bool sendnums,
                      const bool sendstream, const bool sendscans,
                      const bool restore, const bool haspass,
                      const uint32_t starttime) {
    LOGGER("changereceiver(allindex=%d,index=%d,sendnums=%d,sendstream=%d,"
           "sendscans=%d,haspass=%d,starttime=%u) sendnr=%d\n",
           allindex, index, sendnums, sendstream, sendscans, haspass, starttime,
           getupdatedata()->sendnr);
    if (index == getupdatedata()->sendnr) {
      addsize();
      sendsocks.resize(getupdatedata()->sendnr + 1, -1);
      //        tmpsocks.resize(getupdatedata()->sendnr+1);
      crypts.resize(getupdatedata()->sendnr + 1, nullptr);
      clearhost(index);
      getupdatedata()->sendnr++;
      {
        const std::lock_guard<std::mutex> slotLock(slot_mutex);
        const std::lock_guard<std::mutex> wakeLock(wake_mutex);
        con_vars.resize(getupdatedata()->sendnr);
      }
    } else {
      stopsender(index, Backup::wakestop);
    }
    updateone &host = getupdatedata()->tosend[index];
    host.setindex(index, allindex);
    if (!starttime)
      host.starttime = 1;
    else {
      host.starttime = starttime;
      host.starttimeindex = UINT16_MAX;
    }
    host.sendnums = sendnums;
    host.sendstream = sendstream;
    host.sendscans = sendscans;
    host.restore = restore;
    if (int so = host.getsock(); so != -1) {
      LOGGER("shutdown(%d)\n", so);
      ::shutdown(so, SHUT_RDWR);
      //    host.setsock(-1);
    }
    crypt_t *oldcrypt = host.getcrypt();
    if (haspass) {
      if (!oldcrypt) {
        auto cry = new crypt_t;
        LOGGER("crypts[%d]=%p=new crypt\n", index, cry);
        host.setcrypt(cry);
      }
    } else {
      if (oldcrypt)
        delete oldcrypt;
      host.setcrypt(nullptr);
      LOGGER("crypts[%d]=nullptr\n", index);
    }
  }

  void setcrypt(passhost_t *host) {
    const int ind = host->index;
    if (crypts.size() > ind && ind >= 0) {
      if (!crypts[ind]) {
        auto cry = new crypt_t;
        LOGGER("crypts[%d]=%p=new crypt\n", ind, cry);
        crypts[ind] = cry;
      }
    }
  }

  static constexpr const std::array<uint8_t, 16> remix = {
      0x19, 0xED, 0xA0, 0x4A, 0x94, 0x9D, 0x0C, 0xD7,
      0x82, 0x4A, 0x74, 0xA9, 0x0E, 0x71, 0x84, 0x8B};
  //,0x87,0x7F,0x0F,0xD7,0xA8,0xEE,0x8C,0xD7,0x80
  static void setpass(std::array<uint8_t, 16> &passuit,
                      const string_view passin) {
    int len = passin.size();
    if (!len) {
      passuit = {};
      return;
    }
    if (len > 16)
      len = 16;
    for (int i = 0; i < len; i++) {
      passuit[i] = passin[i] ^ remix[i];
    }
    for (int i = len; i < 16; i++)
      passuit[i] = remix[i];
  }

  static const std::array<char, 17>
  passback(const std::array<uint8_t, 16> &passin) {
    std::array<char, 17> plain;
    for (int i = 0; i < passin.size(); i++) {
      plain[i] = passin[i] ^ remix[i];
    }
    plain[16] = '\0';
    return plain;
  }

  void resethost(passhost_t &ph) {
    LOGGER("resethost(%s)\n", ph.getnameif());
    if (ph.index >= 0) {
      int tohost = ph.index;
      if (auto *connect = getupdatedata()->tosend[tohost].getConnect()) {
        connect->resetCloneDeliveryCaches();
      }
      clearhost(tohost);
    }
  }
  void resethost(int index) {
    if (index < getupdatedata()->hostnr) {
      resethost(getupdatedata()->allhosts[index]);
    }
  }
  /*
  void resethost(int index) {
      if(index<getupdatedata()->hostnr&&getupdatedata()->allhosts[index].index>=0)
  {  //Fout?? int tohost=getupdatedata()->allhosts[index].index;
          clearhost(tohost);
          }
      } */

  int jsetips(const char *port, JNIEnv *env, const jobjectArray jar,
              const int len, struct sockaddr_in6 *connect, const int lmaxip) {
    LOGGER("jsetips len=%d\n", len);

    int uselen = std::min(lmaxip, len);
    for (int i = 0; i < uselen; i++) {
      jstring jname = (jstring)env->GetObjectArrayElement(jar, i);
      int namelen = env->GetStringUTFLength(jname);
      char name[namelen + 1];

      jint jnamelen = env->GetStringLength(jname);
      env->GetStringUTFRegion(jname, 0, jnamelen, name);
      name[namelen] = '\0';
      int start = 0;
      for (; start < namelen && name[start] == ' '; ++start) {
      }
      if (start >= namelen) {
        LOGGER("no ip '%s'\n", name);
        return -1;
      }
      if (start) {
        memmove(name, name + start, namelen + 1 - start);
        namelen -= start;
      }
      for (int last = namelen - 1; last >= 0 && name[last] == ' '; --last) {
        name[last] = '\0';
      }
      if (!getaddr(name, port, connect + i))
        return -1;
    }
    return uselen;
  }
  int setips(const char *port, const char **names, const int len,
             struct sockaddr_in6 *connect, const int lmaxip) {
    int uselen = std::min(lmaxip, len);
    for (int i = 0; i < uselen; i++) {
      LOGGER("setip %s\n", names[i]);
      if (!getaddr(names[i], port, connect + i)) {
        LOGGER("getaddr(%s,%s,...) failed\n", names[i], port);
        return -1;
      }
    }
    return uselen;
  }
  /*
     case -1: mess="Port should between 1024 and 65535";break;
                              case -2: mess="Error parsing ip";break;
              */

  void endactivereceive(int allindex) {
    LOGGER("endactivereceive(%d)\n", allindex);
    extern std::vector<condvar_t *> active_receive;
    passhost_t *ph = getupdatedata()->allhosts + allindex;
    if (ph->activereceive) {
      if (!ph->deactivated) {
        if (auto actrec = active_receive[ph->activereceive - 1])
          actrec->wakebackup(Backup::wakeend);
      }
      ph->activereceive = 0;
      LOGGER("endactivereceive(%d) shutdown(%d)\n", allindex,
             hostsocks[allindex]);
      ::shutdown(hostsocks[allindex], SHUT_RDWR);
    }
  }
  void setactivereceive(int allindex, passhost_t *ph, bool startthread = true) {
    extern std::vector<condvar_t *> active_receive;
    active_receive.push_back(new condvar_t);
    ph->activereceive = active_receive.size();
    LOGGER("setactivereceive allindex=%d nr=%d\n", allindex, ph->activereceive);

    if (startthread) {
      void activereceivethread(int allindex, passhost_t *pass);
      std::thread the(activereceivethread, allindex, ph);
      the.detach();
    }
  }

  int changehost(int index, JNIEnv *env, jobjectArray jnames, int nr,
                 bool detect, string_view port, const bool sendnums,
                 const bool sendstream, const bool sendscans,
                 const bool restore, const bool receive, const bool activeonly,
                 string_view pass, uint32_t starttime, bool passiveonly,
                 const char *label = nullptr, const bool testip = true,
                 bool startthreads = true, bool hashostname = false) {
    const int hostnr = getupdatedata()->hostnr;
    LOGGER(
        "hostnr=%d "
        "changehost(%d,sendnums=%d,sendstream=%d,sendscans=%d,receive=%d,"
        "activeonly=%d,passiveonly=%d,label=%s port=%s nr=%d hashostname=%d\n",
        hostnr, index, sendnums, sendstream, sendscans, receive, activeonly,
        passiveonly, label, port.data(), nr, hashostname);
    if (index < 0)
      index = hostnr;
    if (index >= maxallhosts) {
      LOGAR("changehost: index>=maxallhosts");
      return -3;
    }
    const bool receiveactive = receive && activeonly;
    if (port.data() == nullptr || port.size() == 0) {
      port = {defaultport, sizeof(defaultport) - 1};
    } else {
      if (port.size() > 5) {
        LOGAR("changehost: port.size()>5)");
        return -1;
      }
    }
    int portint = atoi(port.data());
    if (portint > 65535 || portint <= 0) {
      LOGGER("port out of range %d\n", portint);
      return -1;
    }

    struct oldnet {
      bool wasnet = networkpresent;
      oldnet() { networkpresent = false; }
      ~oldnet() {
        if (!networkpresent)
          networkpresent = wasnet;
      };
    };
    struct oldnet desnet;
    const bool newhost = (index == hostnr);
    const bool sendto = sendnums || sendstream || sendscans;
    const bool reconnect = (receive && !passiveonly) || (sendto && !activeonly);
    int tohost;
    bool newthread = false;
    const bool dontopen = sendto && passiveonly;
    int lmaxip = passhost_t::maxip - (label ? 1 : 0);
    auto &thehost = getupdatedata()->allhosts[index];
    LOGGER("changehost newhost=%d thehost.index=%d\n", newhost, thehost.index);
    if (sendto) {
      if (newhost || thehost.index == -1) { // Fout??
        tohost = getupdatedata()->sendnr;
        if (tohost >= maxsendtohost) {
          LOGGER("changehost: tohost(%d)>=maxsendtohost(%d)\n", tohost,
                 maxsendtohost);
          // getupdatedata()->sendnr=std::min(maxsendtohost,hostnr);
          return -4;
        }
        thehost.index = tohost;
        newthread = true;
      } else {
        tohost = thehost.index;
      }

      changereceiver(index, tohost, sendnums, sendstream, sendscans, restore,
                     pass.size(), starttime);
      thehost.sendpassive = dontopen;
    } else {
      tohost = 0;
      thehost.sendpassive = false;
      int sendindex = thehost.index;
      if (!newhost) {
        if (sendindex >= 0) {
          deletestart(sendindex);
          thehost.index = -1;
          deleteend(sendindex);
          setindices(index);
        }
      }
      thehost.index = -1;
    }

    thehost.side = false;
    thehost.ICE = false;

    if (!newhost && thehost.activereceive)
      endactivereceive(index);
    int res;
    if (hashostname) {
      thehost.hostname = true;
      if (env) {
        jstring jhostname = (jstring)env->GetObjectArrayElement(jnames, 0);
        if (!jhostname) {
          LOGAR("no hostname");
          if (newhost && sendto) {
            --getupdatedata()->sendnr;
          }
          return -8;
        }
        int namelen = env->GetStringUTFLength(jhostname);

        if (namelen >=
            passhost_t::hostnamedata::maxhostname) { // terminanting zero
          LOGGER("supplied name too long %d>%d\n", namelen,
                 passhost_t::hostnamedata::maxhostname);
          if (newhost && sendto) {
            --getupdatedata()->sendnr;
          }
          return -5;
        }

        jint jnamelen = env->GetStringLength(jhostname);

        char *hostname = thehost.gethostname();

        env->GetStringUTFRegion(jhostname, 0, jnamelen, hostname);
        hostname[namelen] = '\0';
      } else {
        LOGAR("What to do with hashostname with env=null?");
        if (newhost && sendto) {
          --getupdatedata()->sendnr;
        }
        return -6;
      }
      thehost.setportwithhostname(portint);
      res = thehost.nr = 1;
      detect = false;
    } else {
      thehost.hostname = false;
      res = thehost.nr =
          env ? jsetips(port.data(), env, jnames, nr, thehost.ips, lmaxip)
              : setips(port.data(), (const char **)jnames, nr, thehost.ips,
                       lmaxip);
    }
    int ret = index;
    if (res < 0) {
      LOGGER("changehost res(%d)<0", res);
      thehost.nr = 0;
      ret = -2;
    }
    if (detect) {
      if (res < lmaxip) {
        thehost.detect = true;
        thehost.ips[res] = {.sin6_family = AF_INET6,
                            .sin6_port = htons(atoi(port.data())),
                            .sin6_addr = noaddress};
      } else
        thehost.detect = false;
    } else {
      if (!hashostname && res == 0 && !(passiveonly && !testip)) {
        LOGAR("res==0&&!(passiveonly&&!testip))");
        ret = -2;
      }
      thehost.detect = false;
    }
    if (label) {
      thehost.setname(label);
    } else
      thehost.hasname = false;
    thehost.noip = !testip;
    lastuptodate[index] = 0;
    /*
    Receive           reconnect    receivefrom:
    true        true           3
    true          false          2
    false        true          1
    false          false          0
    */
    thehost.receivefrom =
        receive ? (reconnect ? 3 : 2) : ((sendto & reconnect) ? 1 : 0);
    LOGGER("changehost receivefrom=%d\n", thehost.receivefrom);
    setpass(thehost.pass, pass);
    thehost.deactivated = false;

    if (newhost) {
      ++(getupdatedata()->hostnr);
      thehost.wearos = false;
      LOGGER("new host %s ++hostnr=%d\n", thehost.getnameif(),
             getupdatedata()->hostnr);
      thehost.newconnection = true;
    } else {
      LOGGER("wearos(%d)=%d\n", index, thehost.wearos);
    }

    deupdated();

    closesocksone(index, getupdatedata()->allhosts + index);
    // A slot freed by deletehost still holds the deleted host's retired object.
    if (newhost && (!connections[index] || connections[index]->finish))
      connections[index] = new TCPConnect(index);
    if (startthreads) {
      if (newthread)
        startthread(index, tohost);
      if (!activeonly)
        startreceiver(false);
    }
    LOGGER("activereceive was=%d nu=%d\n", thehost.activereceive,
           receiveactive);
    if (receiveactive) {
      setactivereceive(index, getupdatedata()->allhosts + index, startthreads);
    } else
      thehost.activereceive = 0;

    shouldaskfordata = getshouldaskfordata();
#ifdef WEAROS_MESSAGES
    extern void clearnetworkcache();
    clearnetworkcache();
#endif
    LOGGER("changehost=%d\n", ret);
    return ret;
  }

  int changeICEhost(const char *ICElabel, int index, const bool sendnums,
                    const bool sendstream, const bool sendscans,
                    const bool receive, string_view pass, uint32_t starttime,
                    const char *label = nullptr, bool side = false,
                    bool startthreads = true);

  bool isreceiving() const {
    const auto nr = getupdatedata()->hostnr;
    const passhost_t *host = getupdatedata()->allhosts;
    bool receives = false;
    for (int i = 0; i < nr; i++) {
      if (host[i].receivefrom & 2) {
        auto ind = host[i].index;
        if (ind < 0 || !getupdatedata()->tosend[ind].sendstream)
          receives = true;
      }
    }
    return receives;
  }

  // Close the per-connection command gate without waiting for an in-flight
  // command or tearing down libjuice. The UI uses this as the immediate half
  // of Clone disable before the blocking teardown runs on a worker thread.
  void prepareHostDeactivation(int index) {
    if (index < 0 || index >= getupdatedata()->hostnr)
      return;
    if (Connect *connection = connections[index])
      connection->setReceiverCommandsEnabled(false);
  }

  void deactivateHost(int index, bool deactive) {
    LOGGER("deactivateHost(%d,%d)\n", index, deactive);
    if (index >= getupdatedata()->hostnr)
      return;
    auto &host = getupdatedata()->allhosts[index];

    if (host.deactivated == deactive)
      return;
    if (host.wearos)
      setBlueMessage(index, false);
    Connect *connection = connections[index];
    if (deactive && connection)
      connection->setReceiverCommandsEnabled(false);
    host.deactivated = deactive;
    if (deactive) {
      if (host.ICE && connection) {
        // ICE owns a separate receiver loop and no classic host socket. End
        // its current agent now; the loop parks on host.deactivated.
        connection->endConnection();
      }
      if (host.activereceive) {
        LOGGER("stop active receive     shutdown(%d)\n", hostsocks[index]);
        extern std::vector<condvar_t *> active_receive;
        active_receive[host.activereceive - 1]->wakebackup(Backup::wakeend);
        ::shutdown(hostsocks[index], SHUT_RDWR);
      } else {
        if (host.receivefrom) {
          int sock = hostsocks[index];
          if (sock >= 0) {
            LOGGER("%d: close(%d)\n", index, sock);
            ::shutdown(sock, SHUT_RDWR);
            //             if(get_owner_tag(sock)==mytag())
            ::sockclose(sock);
            hostsocks[index] = -1;
          }
        }
      }
      int sin = host.index;
      if (sin >= 0) {
        const int sock = getupdatedata()->tosend[sin].getsock();
        LOGGER(" shutdown %d\n", sock);
        stopsender(sin, Backup::wakestop | Backup::wakeend);
        ::shutdown(sock, SHUT_RDWR);
      }

      // Transport shutdown prevents new input. Waiting here makes the native
      // disable call a quiescence boundary for a command already in interpret().
      if (connection)
        connection->waitForReceiverCommandsIdle();

    } else {
      if (connection)
        connection->setReceiverCommandsEnabled(true);
      if (host.ICE)
        startReceiverThread(index);
      if (host.index >= 0)
        startthread(index, host.index);
      if (host.activereceive) {
        setactivereceive(index, &host);
      }
    }
  }
  void notupdatedsettings() { wakebackup(wakeall); }
  struct changednums *getnums(int hostindex, int numindex) {
    return getupdatedata()->tosend[hostindex].nums + numindex;
  }
  int gethostnr() const { return getupdatedata()->hostnr; }
  int getsendhostnr() const { return getupdatedata()->sendnr; }
  // int histnr=0;
  // SensorGlucoseData *backuphist=nullptr;
  // static constexpr const uintptr_t wakereopen=1;

  void closeallsocks() {
    LOGAR("closeallsocks");
    for (int i = 0; i < getupdatedata()->hostnr; i++) {
      if (auto *con = connections[i]) {
        LOGGER("connection %d endConnection()\n", i);
        con->endConnection();
      }
    }
    for (int i = 0; i < getupdatedata()->hostnr; i++) {
      LOGGER("hostsock %d shutdown(%d)\n", i, hostsocks[i]);
      ::shutdown(hostsocks[i], SHUT_RDWR);
    }
    for (int i = 0; i < getupdatedata()->sendnr; i++) {
      if (sendsocks[i] >= 0) {
        LOGGER("send %d shutdown(%d)\n", i, sendsocks[i]);
        ::shutdown(sendsocks[i], SHUT_RDWR);
      } else
        LOGGER("sendsock[%d]==-1\n", i);
    }
  }
  void closesocksone(int allindex, passhost_t *host) {
    LOGGER("closesocksone %d\n", allindex);
    int sock = hostsocks[allindex];
    if (sock >= 0) {
      hostsocks[allindex] = -1;
      ::shutdown(sock, SHUT_RDWR);
    }
    int ind = host->index;
    if (ind >= 0 && ind < (int)sendsocks.size()) {
      int ssock = sendsocks[ind];
      if (ssock >= 0) {
        sendsocks[ind] = -1;
        LOGGER("send %d shutdown(%d)\n", ind, ssock);
        ::shutdown(ssock, SHUT_RDWR);
      } else
        LOGGER("sendsock[%d]==-1\n", ind);
    }
  }
  bool sendwakesender(int h) {
    LOGGER("sendwakesender(%d)\n", h);
    updateone &shost = getupdatedata()->tosend[h];
    shost.close();
    shost.open();
    if (auto *con = shost.getConnect()) {
      if (con->finish) {
        LOGGER("sendwakesender: %d finish\n", h);
        return false;
      }
      if (con->allindex != shost.allindex) {
        LOGGER("sendwakesender %d allindex different\n", h);
        return false;
      }
      return con->sendbackup(shost.getcrypt());
    }
    LOGAR("sendwakesender shost.getConnect()==null");
    return false;
  }

  bool sendwakestreamsender(int h) {
    LOGGER("sendwakestreamsender(%d)\n", h);
    updateone &shost = getupdatedata()->tosend[h];
    shost.close();
    shost.open();
    if (auto *con = shost.getConnect()) {
      if (con->finish) {
        LOGGER("sendwakestreamsender: %d finish\n", h);
        return false;
      }
      if (con->allindex != shost.allindex) {
        LOGGER("sendwakestreamsender %d allindex different\n", h);
        return false;
      }
      return con->sendwakeupstream(shost.getcrypt());
    }
    LOGAR("sendwakestreamsender shost.getConnect()==null");
    return false;
  }
  /*
extern int updateproc(condvar_t *varsptr,uintptr_t cond,updateone &shost,int
(updateone::*proc)( )) ; extern void    endbackupthread(int h) ; extern void
doupdates(const uintptr_t current,const int h) ; extern void lockwait(uintptr_t
&current,int h) ; extern void        notpassive(uintptr_t current,int
sendindex); extern bool doend(int sendindex); */
  void backupthread(int allindex, int sendindex, condvar_t *const own) {
#ifndef NOLOG
    auto &host = getupdatedata()->tosend[sendindex];
#endif
    LOGGER("%d backupthread, wearos=%d own=%p sock=%i %p\n", allindex,
           getupdatedata()->allhosts[allindex].wearos, own,
           host.getsock(), host.getcrypt());
    //    const int sendindex=getupdatedata()->allhosts[allindex].index;
    const bool passive = getupdatedata()->allhosts[allindex].sendpassive;

    auto &status = mirrorstatus[allindex].sender;
    status.start();
    destruct _dest([&status] { status.stop(); });
    {
      constexpr int maxbuf = 15;
      char buf[maxbuf];
      snprintf(buf, maxbuf, "send %d", sendindex);
      LOGGER("%s\n", buf);
#ifndef HAVE_NOPRCTL
      prctl(PR_SET_NAME, buf, 0, 0, 0);
#endif
    }
    uintptr_t current = 0;
    // Every fifth stream wake of this host runs the full update instead.
    // Counted per sender thread: a function static was shared, unlocked,
    // by every host's thread.
    int streamwakes = 0;
    // [own] is this thread's condition, made for it by startthread. The slot
    // can be handed to a newer thread (a host deleted and another added, or
    // paused and resumed) before this one has seen its end flag, even before
    // this one has started; reading the slot instead would let two threads
    // share, or end by deleting, the newer thread's condition.
    if (resumeCloneRecoveryForHost(allindex, sendindex) == 1) {
      own->wakebackup(wakerecovery);
    }
    while (true) {
      if (doend(sendindex, own))
        return;
      if (!own->dobackup) {
        status.locked = true;
        lockwait(current, sendindex, own);
        status.locked = false;
      }
      if (doend(sendindex, own))
        return;
      current = own->dobackup;
      own->dobackup = 0;
      if (!passive) {
        notpassive(current, sendindex);
      }
      // A stream wake also carrying other flags (reconnect, nums) counts too,
      // and keeps those flags when it becomes the full update.
      if ((current & wakestream) && !(current & wakeall) &&
          streamwakes++ % 5 == 4) {
        current = (current & ~wakestream) | wakeall;
      }
      doupdates(current, sendindex, own);
    }
  }

  void notpassive(uintptr_t current, int sendindex) {
    if (current & wakereconnect) {
      getupdatedata()->tosend[sendindex].close();
      getupdatedata()->tosend[sendindex].open();
    }
    if (current & wakesend) {
      sendwakesender(sendindex);
    }
    if (current & wakestreamsend) {
      sendwakestreamsender(sendindex);
    }
  }
  bool doend(int sendindex, condvar_t *own) {
    const condvar_t *var;
    {
      const std::lock_guard<std::mutex> slotLock(slot_mutex);
      var = sendindex < con_vars.size() ? con_vars[sendindex] : nullptr;
    }
    LOGGER("doend: con_vars=%p own=%p\n", var, own);
    if (var != own || (own->dobackup & wakeend)) {
      endbackupthread(sendindex, own);
      return true;
    }
    return false;
  }

  int updateproc(condvar_t *varsptr, uintptr_t cond, updateone &shost,
                 int (updateone::*proc)()) {
    if (varsptr->dobackup & wakestop)
      return 0;
    if (cond) {
      int res = (shost.*proc)();
      if (!res) {
        auto *pass = backup->getupdatedata()->allhosts + shost.allindex;
        savemessage(pass, "Send failed");
        //    if(!pass->sendpassive)
        shost.close();
        if (
#ifdef WEAROS_MESSAGES
            (!pass->wearos || !wearmessages[shost.allindex]) &&
#endif
            pass->sendpassive)
          return 0;
        if (varsptr->dobackup & wakestop)
          return 0;
        shost.open();
        if (varsptr->dobackup & wakestop) {
          shost.close();
          return 0;
        }
        res = (shost.*proc)();
        if (!res)
          shost.close();
      }
      return res;
    } else
      return 2;
  }

  void endbackupthread(int h, condvar_t *own) {
    const int sendnr = getupdatedata()->sendnr;
    LOGGER("%d:sendnr=%d end backupthread own=%p\n", h, sendnr, own);
#ifndef TESTMENU
    const std::lock_guard<std::mutex> lock(change_host_mutex);
#endif
    // Held to the end: a resume must not install a new condition between this
    // check and the slot being closed and cleared.
    const std::lock_guard<std::mutex> slotLock(slot_mutex);
    if (h >= con_vars.size() || con_vars[h] != own) {
      // The slot already belongs to a newer thread: its connection and its
      // condition are that thread's. Only this thread's own condition goes.
      LOGGER("endbackupthread %d: slot taken over, leaving it\n", h);
      delete own;
      return;
    }

    if (h < sendnr) {
      getupdatedata()->tosend[h].close();
    } else {
      LOGGER("endbackupthread h(%d)>sendnr(%d)\n", h, sendnr);
    }
    if (h < con_vars.size()) {
      const std::lock_guard<std::mutex> wakeLock(wake_mutex);
      delete con_vars[h];
      con_vars[h] = nullptr;
    } else {
      LOGGER("endbackupthread h(%d)>con_vars.size()(%d)\n", h, con_vars.size());
    }
    LOGAR("after delete con_vars[h]");
  }

  void doupdates(const uintptr_t current, const int h, condvar_t *own) {
    int didnums = 0, didstream = 0, didscans = 0, didupdate = 0;
    // Live glucose streams and scans precede wakenums (which runs
    // sendCalibrate()). When wakeall is also pending, skip the separate
    // wakenums branch because update() already sends numbers, then glucose,
    // then calibrations.
    const uintptr_t numsCond = (current & wakeall) ? 0 : (current & wakenums);
    (didstream = updateproc(own, current & wakestream,
                            getupdatedata()->tosend[h],
                            &updateone::updatestreamu)) &&
        (didscans = updateproc(own, current & wakescan,
                               getupdatedata()->tosend[h],
                               &updateone::updatescansu)) &&
        (didnums = updateproc(own, numsCond, getupdatedata()->tosend[h],
                              &updateone::updatenums)) &&
        (didupdate = updateproc(own, current & wakeall,
                                getupdatedata()->tosend[h],
                                &updateone::update));
    const uint16_t command =
        ((didnums & 1) ? wakenums : 0) | (didstream & 1 ? wakestream : 0) |
        (didscans & 1 ? wakescan : 0) | (didupdate & 1 ? wakeall : 0);
    if (command) {
      if (auto *con = getupdatedata()->tosend[h].getConnect()) {
        con->sendrender(getupdatedata()->tosend[h].getcrypt(), command);
      }
    }
    /* Live stream updates, scans, numbers and normal metadata always run
       first. Exactly one recovery transaction may follow, then Java decides
       whether to schedule another wake now or later. */
    if (current & (wakerecovery | wakereconnect | wakeall)) {
      if (processCloneRecoveryAction(h) == 1) {
        own->wakebackup(wakerecovery);
      }
    }
  }
  void lockwait(uintptr_t &current, int h, condvar_t *own) {
    LOGGER("%d before lock\n", h);
    std::unique_lock<std::mutex> lck(own->backupmutex);
    own->dobackup = own->dobackup & ~current;
    own->backupcond.wait(lck, [own] { return own->dobackup; });
    current = own->dobackup;
    LOGGER("%d after lock sock=%d\n", h, getupdatedata()->tosend[h].getsock());
  }

  // void streambackup(int index) { wakebackup(wakestream); }
  typedef std::conditional<sizeof(unsigned long) == sizeof(uintptr_t),
                           unsigned long, uintptr_t>::type myuintptr_t;
  // TO get rid of stupid clang++ warnings, that I shouldnt specify %lx  even if
  // sizeof(long)==sizeof(int)

  void wakebackuponly(myuintptr_t kind = wakeall) {
    LOGGER("start wakebackuponly %lx\n", kind);
    const std::lock_guard<std::mutex> wakeLock(wake_mutex);
    int nr;
    if (getupdatedata()->sendnr > con_vars.size()) {
      nr = con_vars.size();
      LOGGER("ERROR getupdatedata()->sendnr>con_vars.size() %d %d\n",
             getupdatedata()->sendnr, nr);
    } else
      nr = getupdatedata()->sendnr;
    for (int i = 0; i < nr; i++) {
      auto *el = con_vars[i];
      if (el)
        el->wakebackuponly(kind);
    }
    LOGAR(" end wakebackuponly");
  }
  void wakebackup(myuintptr_t kind = wakeall) {
    LOGGER("start wakebackup %lx\n", kind);
    wakeeach([kind](int) { return kind; });
  }
  // kindfor(i): what to wake sender i with.
  template <typename KindFor> void wakeeach(KindFor kindfor) {
    const std::lock_guard<std::mutex> wakeLock(wake_mutex);
    int nr;
    if (getupdatedata()->sendnr > con_vars.size()) {
      nr = con_vars.size();
      LOGGER("ERROR getupdatedata()->sendnr>con_vars.size() %d %d\n",
             getupdatedata()->sendnr, nr);
    } else
      nr = getupdatedata()->sendnr;
    for (int i = 0; i < nr; i++) {
      auto *el = con_vars[i];
      if (el) {
        bool doe;
        if (networkpresent) {
          doe = true;
        } else {
          const auto &here = getupdatedata()->tosend[i];
          const int index = here.allindex;
          const auto &host = getupdatedata()->allhosts[index];
          if (host.wearos) {
            LOGAR("networkabsent wearos->wake");
            doe = true;
          } else {
            LOGAR("networkabsent !wearos");
            doe = false;
          }
        }
        if (doe) {
          LOGGER("host %d wake\n", i);
          el->wakebackup(kindfor(i));
        }
      }
    }
    LOGAR(" end wakebackup");
  }
  static void startthread(int allindex, int sendindex) {
    LOGGER("in startthread %d %d\n", allindex, sendindex);
    // The new condition goes to its thread directly, not through the slot.
    auto *own = new condvar_t;
    {
      const std::lock_guard<std::mutex> slotLock(backup->slot_mutex);
      const std::lock_guard<std::mutex> wakeLock(backup->wake_mutex);
      backup->con_vars[sendindex] = own;
    }
    std::thread back(&Backup::backupthread, backup, allindex, sendindex, own);
    back.detach();
  }
  static void startbackup(std::string_view globalbasedir) {
    LOGAR("startbackup");
    backup = new (std::nothrow) Backup(globalbasedir);
    if (backup) {
      const int maxsend = backup->getupdatedata()->sendnr;
      const int hostnr = backup->getupdatedata()->hostnr;
      for (int i = 0; i < hostnr; i++) {
        auto &host = backup->getupdatedata()->allhosts[i];
        int index = host.index;
        LOGGER("index=%d\n", index);
        if (index >= maxsend) {
          LOGGER("allhosts[i].index %d >= %d sendnr\n", index, maxsend);
          host.index = -1;
        } else {
          if (index >= 0) {
            if (host.deactivated) {
              LOGGER("deactivated %d %d\n", i, index);
            } else {
              LOGGER("startthread %d %d\n", i, index);
              startthread(i, index);
            }
          } else {
            LOGAR(" no start");
          }
        }
        // changeICEhost() starts this companion thread when an ICE entry is
        // created or edited. Restore the same lifecycle after process startup;
        // receiver-only Clone entries have no sender index and otherwise stay
        // at Phase::Start until an unrelated network change wakes them.
        if (host.ICE && !host.deactivated) {
          startReceiverThread(i);
        }
      }

      extern void showbackup();
      showbackup();
    }
  }
  bool hassendnum() {
    auto sendnr = getupdatedata()->sendnr;
    for (int i = 0; i < sendnr; i++) {
      if (getupdatedata()->tosend[i].sendnums)
        return true;
    }
    return false;
  }
  /*void updatestream(SensorGlucoseData *hist) {
      int nrh= getupdatedata()->hostnr;
      if(!nrh)
          return;
      for( int h=0;h<nrh;h++) {
          if(!hist->updatestream(getupdatedata()->tosend[h].sock,h)) {
              getupdatedata()->tosend[h].close();
              getupdatedata()->tosend[h].sock=-1;
                    wakebackup(wakereopen);
              }
            }
     }*/

  friend int updateone::update();
  inline std::span<passhost_t> getHosts() {
    return {
        getupdatedata()->allhosts,
        static_cast<std::span<passhost_t>::size_type>(getupdatedata()->hostnr)};
  }
};

// extern void wakebackup(int kind=1);

extern void startbackup(std::string_view globalbasedir);

inline std::span<passhost_t> getBackupHosts() { return backup->getHosts(); }
inline int gethostindex(const passhost_t *host) {
  return host - getBackupHosts().data();
}
