#include "net/clarity/clarity.hpp"

#define setthreadname(buf) prctl(PR_SET_NAME, buf, 0, 0, 0)
/*#ifndef NOLOG
#define TESTGEN2 1
#endif       */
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
/*      Fri Jan 27 12:35:35 CET 2023 */

//
// Created by jka on 27-11-20.
//
#include <algorithm>
#include "healthconnectbackfill.hpp"
#include <cmath>
#include <cinttypes>
#include <future>
#include <jni.h>
#include <map>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string>
#include <sys/prctl.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>
extern "C" {
typedef void (*sighandler_t)(int);

sighandler_t bsd_signal(int signum, sighandler_t handler);
};
#define asignal signal
// #include <sys/syscall.h>
// #undef NOLOG
#include "fromjava.h"
#include "inout.hpp"
#include "libre2.hpp"
#include "libre2_imp/backend.hpp"
#include "logs.hpp"
#include "serial.hpp"
#include "streamdata.hpp"

#include "datbackup.hpp"
#include "error_codes.h"
#include "exchangetrend.hpp"
#include "settings/settings.hpp"

// extern string getstatus(JNIEnv *env, jobject thiz, const char *serial,time_t
// start,time_t lastread,time_t nu,bool endedearly) ;
void testserial(JNIEnv *env, jobject thiz);
#ifdef NDEBUG
#define EXTRA 50
#else
#define EXTRA 20
#endif
bool setbluetoothon = false;
extern void setusedsensors();
#include "debugclone.hpp"
extern int timestr(char *buf, time_t tim);
extern lastscan_t scantoshow;
// JNIEXPORT void JNICALL Java_tk_glucodata_Glucose_nfcdata(JNIEnv *env, jobject
// thiz, jbyteArray uid, jbyteArray info,jbyteArray data) { JNIEXPORT int
// JNICALL Java_tk_glucodata_Natives_nfcdata(JNIEnv *env, jclass thiz,
// jbyteArray uid, jbyteArray info,jbyteArray data) {
#if defined(SCANLOG) //|| defined(__arm__)

class scanlogger {
  int senslen;
  char buf[1024];
  const scandata *datptr;
  unsigned long issame;
  static constexpr const char rawin[]{"rawin.dat"};

public:
  void firstdata(const std::string_view sensordir, const scandata *datptr) {
    this->datptr = datptr;
    senslen = sensordir.length();
    //        buf=new char[senslen+30+EXTRA];
    time_t tim = datptr->gettime();
    memcpy(buf, sensordir.data(), senslen);
    buf[senslen++] = '/';
    senslen += timestr(buf + senslen, tim);
    mkdir(buf, 0700);
    buf[senslen++] = '/';
    memcpy(buf + senslen, rawin, sizeof(rawin));
    issame = *reinterpret_cast<unsigned long *>(datptr->data->data());
    writeall(buf, datptr->data->data(), datptr->data->size());
    const char infostr[]{"info.dat"};
    memcpy(buf + senslen, infostr, sizeof(infostr));
    writeall(buf, datptr->info->data(), datptr->info->size());
  }
  void lastdata() {
    const char raw[]{"raw.dat"};
    if (issame != *reinterpret_cast<unsigned long *>(datptr->data->data())) {
      memcpy(buf + senslen, raw, sizeof(raw));
      writeall(buf, datptr->data->data(), datptr->data->size());
    } else {
      buf[senslen] = '\0';
      int dir = open(buf, O_DIRECTORY | O_PATH);
      if (dir > 0) {
        if (renameat(dir, rawin, dir, raw) != 0) {
          lerror("renameat rawin.dat raw.dat");
        }
        close(dir);
      } else
        lerror(buf);
    }
    //       delete[] buf;
  }
};
#if defined(SCANLOG)
inline constexpr const static bool logscan = true;
#else
bool logscan = false;
#endif
#else

class scanlogger {
public:
  void firstdata(const std::string_view sensordir, const scandata *datptr) {}
  void lastdata() {}
};
#define logscan false
#endif
#ifdef LOGSCANRESULT
void AlgorithmResults::showresults(FILE *stream, scandata *dat) const {
  time_t nutime = dat->gettime();
  int nuid = glu->id;
  fprintf(stream, "History:\n");
  constexpr const int maxtim = 17;
  char buf[maxtim];
  jint len = hist->size();
  int uselen = std::min(history::num, len);
  for (int i = 0; i < uselen; i++) {
    const GlucoseValue *g = (*hist)[i];
    int gv = g->value;
    int id = g->id;
    time_t was = nutime - (nuid - id) * 60;
    uint16_t raw = dat->gethistoryglucose(i);

    showtime(&was, buf);
    fprintf(stream, "Glucose %d\t%.1f\t(%d\t%.1f)\t%d\t%d\t%s\n", gv,
            gv / convfactordL, (int)roundf(raw / 10.0), raw / 180.0, id,
            g->dataQuality, buf);
  }
  showtime(&nutime, buf);
  fputc('\n', stream);
  for (int i = 0; i < trend::num; i++) {
    uint16_t raw = dat->gettrendglucose(i);
    fprintf(stream, "%.1f ", raw / 180.0);
  }
  fprintf(stream, "\n%s Nu Glucose %.1f %s %f %d %d\n", buf,
          (float)glu->value / convfactordL, glu->trendstr(), glu->rate(), nuid,
          glu->dataQuality);
  fflush(stream);
}
static void logscanresult(const AlgorithmResults *alg) {
  extern pathconcat logbasedir;
  static pathconcat logfile(logbasedir, "uit.txt");
  if (mkdir(logbasedir.data(), 0700) && errno != EEXIST) {
    LOGGER("mkdir(%s) failed\n", logbasedir.data());
  } else {
    FILE *fp = fopen(logfile.data(), "a");
    alg->showresults(fp, datptr);
    fclose(fp);
  }
}
#else
#define logscanresult(alg)
#endif
pid_t nfcdatatid = 0;
thread_local jmp_buf jumpenv;
thread_local bool jumpenvset = false;
void usr2handler(int get) {
  int tid = syscall(SYS_gettid);
  LOGGER("handler: %d\n", tid);
  if (jumpenvset) {
    asignal(get, SIG_IGN);
    longjmp(jumpenv, tid);
  }
  LOGSTRING("no jump\n");
}

constexpr const int usesig = SIGUSR2;
void alarmhandler(int sig) {
#ifndef NOLOG
  pid_t tid = syscall(SYS_gettid);
  LOGGER("Alarm %d\n", tid);
#endif
  if (nfcdatatid != 0) {
    asignal(SIGALRM, SIG_IGN);
    pid_t grid = syscall(SYS_getpid);
    if (tgkill(grid, nfcdatatid, usesig))
      lerror("tgkill");
  }
}
// s/setthreadname(\([^);
extern void setstreaming(SensorGlucoseData *hist);
extern void wakeaftermin(const int waitmin);
// Added to a status without glucose (warm-up, reading error): the scan saved a rebuilt state,
// and no BLE stream exists for the sensor yet, so restart Bluetooth. ScanNfcV strips it.
constexpr const int restartBleFlag = 0x40 << 16;
extern "C" JNIEXPORT jint JNICALL fromjava(nfcdata)(JNIEnv *env, jclass thiz,
                                                    jbyteArray uid,
                                                    jbyteArray info,
                                                    jbyteArray data) {
  nfcdatatid = syscall(SYS_gettid);
  LOGGER("nfcdata %d\n", nfcdatatid);
  setthreadname("NFC");
  destruct dest([]() {
    nfcdatatid = 0;
    asignal(SIGALRM, SIG_IGN);
    asignal(usesig, SIG_IGN);
  });
  asignal(usesig, usr2handler);
  asignal(SIGALRM, alarmhandler);
  static const int waitsig = 60;
  alarm(waitsig);
  if (setjmp(jumpenv) == nfcdatatid) {
    LOGSTRING("after jump");
    return 12 << 16;
  }
  jumpenvset = true;

  LOGSTRING("voor Abbott:Abbott\n");
  time_t tim = time(nullptr);
  std::unique_ptr<scandata> unidatptr(new scandata(env, info, data, tim));
  scandata *datptr = unidatptr.get();
  Abbott ab(env, sensorbasedir, uid, datptr->info);
  LOGSTRING("Na Abbott:Abbott\n");
  if (ab.error()) {
    LOGSTRING("Error in Abbott::Abbott\n");
    return 11 << 16;
  }

  /*
      timevalues times= patchtimevalues(datptr->info) ;
      if(times.wear>0) {
          LOGGER("warmup=%d,wear=%d\n",times.warmup,times.wear);
          } */

  scanlogger logs;
#ifdef SCANLOG
  if (logscan) {
    logs.firstdata(ab.getsensordir(), datptr);
  }
#endif
  auto [alg, scanda] = ab.ProcessOne(datptr);
  // Abbott::scanresult_t
  //     const AlgorithmResults *alg; const ScanData *scanda;
  LOGSTRING("after ab.ProcessOne\n");
  if (logscan) {
    logs.lastdata();
  }
  LOGSTRING("after lastdata()\n");
  destruct _back([]() { backup->wakebackup(Backup::wakeall); });
  int ret = 2 << 16;
  if (alg == Initialized) {
    LOGSTRING("Initialized\n");
    const int min = datptr->getSensorAgeInMinutes();
    const bool enablestreaming =
        setbluetoothon || (ab.hist && !ab.hist->streamingIsEnabled());
    if (min < 60)
      ret = 5 << 16 | (60 - min) << 24;
    else
      ret = 7 << 16;
    if (enablestreaming)
      ret |= (0x80 << 16);

    sensor *senso = sensors->getsensor(ab.sensorindex);
    senso->initialized = true;
  } else {
    if (alg) {
      destruct _desalg(
          [alg = alg] { delete alg; }); //[alg] also works with g++ 13.1.1 , but
                                        // not with clang++ version 14.0.7
      LOGAR("alg!=null");
      if (scanda) {
        LOGSTRING("scanda\n");
        logscanresult(alg);
        int gluval = alg->currentglucose().getValue();
        if (gluval) {
          scantoshow = {ab.sensorindex, scanda, static_cast<uint32_t>(tim)};
          wakeaftermin(0);
          if (setbluetoothon || !ab.hist->streamingIsEnabled()) {
            return 8 << 16 | gluval;
            /*
        if(!waitstreaming()|| ((tim-ab.hist->beginscans()->gettime())>120)) {
            return 8<<16|gluval;
            }
        else   {
            if(!ab.hist->resetdevice) {
                ab.hist->resetdevice=true;
                return 9<<16|gluval;
                }
            } */
          }
          sensor *senso = sensors->getsensor(ab.sensorindex);
          if (senso->finished) {
            LOGAR("was finished");
            setstreaming(ab.hist); // NEEDED/
            setusedsensors();      // NEEDED
            senso->finished = 0;
            backup->resensordata(ab.sensorindex);
            return 8 << 16 | gluval;
          }
          if (ab.missingStateRebuilt) {
            // Without a usable state no BLE stream was created for this sensor; restart it
            // with the saved provisioning now that the scan rebuilt the state.
            LOGAR("state rebuilt, reset BLE");
            return 9 << 16 | gluval;
          }
          return gluval;
        }
        const int min = datptr->getSensorAgeInMinutes();
        if (min < 60) {
          sensor *senso = sensors->getsensor(ab.sensorindex);
          if (senso->finished) {
            LOGSTRING("was finished\n");
            setbluetoothon = true;
            senso->finished = 0;
            backup->resensordata(ab.sensorindex);
          }
          senso->initialized = true;
          const bool enablestreaming =
              setbluetoothon || (ab.hist && !ab.hist->streamingIsEnabled());
          ret = 5 << 16 | (60 - min) << 24;
          if (enablestreaming)
            ret |= (0x80 << 16);
          else if (ab.missingStateRebuilt)
            ret |= restartBleFlag;
          return ret;
        } else {
          sensor *senso = sensors->getsensor(ab.sensorindex);
          jlong ret;
          if (alg->removed) {
            LOGGER("%s was %d,set senso->finished=1;\n",
                   senso->shortsensorname()->data(), senso->finished);
            if (alg->getlsaDetected()) {
              ret = SAS_SENSOR_TERMINATED << 16;
            } else {
              ab.removestate();
              if (!senso->finished) {
                senso->finished = 1;
                setstreaming(ab.hist);
                setusedsensors();
                backup->resensordata(ab.sensorindex);
              }
              return SAS_SENSOR_REMOVED << 16;
            }

          } else {
            ret = 6 << 16;
            if (ab.missingStateRebuilt)
              ret |= restartBleFlag;
          }
          if (senso->finished) {
            LOGSTRING("was finished\n");
            setstreaming(ab.hist); // NEEDED/
            setusedsensors();      // NEEDED
            senso->finished = 0;
            backup->resensordata(ab.sensorindex);
          }
          return ret;
        }
      }
      ret = 4 << 16;
    } else {
      LOGAR("alg==null");
      // Only a verified, not yet started sensor (phase, checksums, ring pointers, age 0) is
      // activated; a zero age in unreadable data is not enough.
      if (libre2_imp::needs_activation(datptr->data))
        ret = 3 << 16;
    }
  }
  return ret;
}

// extern SensorGlucoseData  *usedhist;
// SensorGlucoseData  *usedhist;

extern Sensoren *sensors;

// #define fromjava(x) Java_tk_glucodata_Natives_ ##x
// extern data_t * unlockKeySensor(const SensorGlucoseData *usedhist) ;
extern data_t *unlockKeySensor(SensorGlucoseData *usedhist,
                               scanstate *stateptr);
// public static native long getdataptr(String sensorname);
// int  nusensornr=0,maxsens=4;; SensorGlucoseData ** nusensors=new
// SensorGlucoseData *[maxsens];
extern "C" JNIEXPORT jlong JNICALL fromjava(getsensorptr)(JNIEnv *env,
                                                          jclass cl,
                                                          jlong dataptr) {
  streamdata *sdata = reinterpret_cast<streamdata *>(dataptr);
  if (!sdata) {

    return 0LL;
  }
  return reinterpret_cast<jlong>(sdata->hist);
}
int resolveExportedMgdl(const SensorGlucoseData *sens, const ScanData *val,
                        const sensorname_t *sensorname);
extern "C" JNIEXPORT jlong JNICALL fromjava(streamfromSensorptr)(
    JNIEnv *env, jclass cl, jlong sensorptr, int pos) {
  if (!sensorptr) {
    return 0LL;
  }
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  const ScanData *start = sens->beginpolls();
  const int len = sens->pollcount();
  // Health Connect takes the value every other export sends: the native calibration, then the
  // user's view lane and calibration. It refuses a level above 50 mmol/L, and the whole batch
  // with it, so such a poll is passed over like an invalid one, also when finding the next.
  const auto exported = [sens](const ScanData *item) -> jlong {
    if (!item->valid())
      return 0;
    const int resolved = resolveExportedMgdl(sens, item, sens->shortsensorname());
    const jlong mgdL = resolved > 0 ? resolved : item->getmgdL();
    if (mgdL <= 900)
      return mgdL;
    LOGGER("streamfromSensorptr: %lld mg/dL at %u is above Health Connect's range\n", (long long)mgdL, item->gettime());
    return 0;
  };
  for (int i = pos; i < len; i++) {
    const ScanData *item = start + i;
    if (const jlong mgdL = exported(item)) {
      for (++i; i < len && !exported(start + i); i++)
        ;
      return ((jlong)item->gettime()) | (mgdL << 32 | ((jlong)i) << 48);
    }
  }
  // Nothing from pos on to export: time 0 (HealthConnection writes no record for it).
  return ((jlong)len) << 48;
}
extern "C" JNIEXPORT void JNICALL fromjava(setHidefromSensorptr)(
    JNIEnv *env, jclass cl, jlong sensorptr, jboolean hide) {
  if (!sensorptr) {
    return;
  }
  reinterpret_cast<SensorGlucoseData *>(sensorptr)->hide = hide;
}
extern "C" JNIEXPORT jboolean JNICALL
fromjava(getHidefromSensorptr)(JNIEnv *env, jclass cl, jlong sensorptr) {
  if (!sensorptr) {
    return false;
  }
  return reinterpret_cast<const SensorGlucoseData *>(sensorptr)->hide;
}

static SensorGlucoseData *findSensorByName(JNIEnv *env, jstring jsensor) {
  if (!jsensor || !sensors) {
    return nullptr;
  }
  const char *sensorChars = env->GetStringUTFChars(jsensor, nullptr);
  if (!sensorChars) {
    return nullptr;
  }
  SensorGlucoseData *sens = sensors->getSensorData(sensorChars);
  if (!sens) {
    sens = sensors->gethistshort(sensorChars);
  }
  if (!sens) {
    LOGGER("ERROR: %s unknown sensor\n", sensorChars);
  }
  env->ReleaseStringUTFChars(jsensor, sensorChars);
  return sens;
}

static jint sensorKindForUi(const SensorGlucoseData *sens) {
  if (!sens) {
    return -1;
  }
  if (sens->isSibionics()) {
    return 0x10;
  }
  if (sens->isAccuChek()) {
    return 0x20;
  }
  if (sens->isAir()) {
    return careSensAirKind;
  }
  if (sens->isAiDex()) {
    return 0x30;
  }
  if (sens->isDexcom()) {
    return 0x40;
  }
  if (sens->isLibre3()) {
    return 3;
  }
  if (sens->isLibre2()) {
    return 2;
  }
  return 0;
}

static HealthConnectBackfillProgress healthConnectBackfillProgress;

extern "C" JNIEXPORT void JNICALL fromjava(healthConnectReset)(JNIEnv *env,
                                                               jclass cl) {
  sensors->onallsensors([](SensorGlucoseData *sens) {
    std::lock_guard<std::recursive_mutex> writing(SensorGlucoseData::pollWriteMutex());
    auto *info = sens->getinfo();
    info->healthconnectiter = info->pollstart;
    if (info->managedFamilyCode() == 9u || info->managedFamilyCode() == 5u)
      healthConnectBackfillProgress.rewind(sens, info->pollstart, info->healthconnectiter);
  });
}
extern "C" JNIEXPORT jint JNICALL
fromjava(healthConnectfromSensorptr)(JNIEnv *env, jclass cl, jlong sensorptr) {
  LOGGER("healthConnectfromSensorptr(%p)\n", sensorptr);
  if (!sensorptr) {
    return 0;
  }
  std::lock_guard<std::recursive_mutex> writing(SensorGlucoseData::pollWriteMutex());
  auto *hist = reinterpret_cast<SensorGlucoseData *>(sensorptr);
  auto *info = hist->getinfo();
  int start = info->healthconnectiter;
  if (!start) {
    info->healthconnectiter = start = info->pollstart;
  }
  if (info->managedFamilyCode() == 9u || info->managedFamilyCode() == 5u)
    healthConnectBackfillProgress.begin(hist, start, info->pollcount);
  auto res = start | ((int)info->pollcount << 16);
  LOGGER("healthConnectfromSensorptr=%x\n", res);
  return res;
}
extern "C" JNIEXPORT jboolean JNICALL fromjava(healthConnectWritten)(
    JNIEnv *env, jclass cl, jlong sensorptr, jint pos) {
  if (!sensorptr) {
    return JNI_FALSE;
  }
  std::lock_guard<std::recursive_mutex> writing(SensorGlucoseData::pollWriteMutex());
  auto *hist = reinterpret_cast<SensorGlucoseData *>(sensorptr);
  auto *info = hist->getinfo();
  if (info->managedFamilyCode() == 9u || info->managedFamilyCode() == 5u)
    return healthConnectBackfillProgress.acknowledge(hist, pos, info->healthconnectiter)
               ? JNI_TRUE : JNI_FALSE;
  info->healthconnectiter = pos;
  return JNI_TRUE;
}
extern "C" JNIEXPORT jlong JNICALL fromjava(getSensorStartmsec)(JNIEnv *env,
                                                                jclass cl,
                                                                jlong dataptr) {
  if (!dataptr)
    return 0LL;
  const streamdata *sdata = reinterpret_cast<const streamdata *>(dataptr);
  return sdata->hist->getstarttime() * 1000LL;
}
extern "C" JNIEXPORT jint JNICALL
fromjava(getSensorWarmupMinutes)(JNIEnv *env, jclass cl, jlong dataptr) {
  const auto *stream = reinterpret_cast<const streamdata *>(dataptr);
  return stream && stream->hist ? stream->hist->getWarmupMIN() : 0;
}
extern "C" JNIEXPORT jlong JNICALL
fromjava(getSensorStartmsecFromSensorptr)(JNIEnv *env, jclass cl,
                                          jlong sensorptr) {
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  if (!sens)
    return 0LL;
  return sens->getstarttime() * 1000LL;
}
extern "C" JNIEXPORT jint JNICALL
fromjava(getSensorWarmupMinutesByName)(JNIEnv *env, jclass cl,
                                       jstring jsensor) {
  if (!sensors || !jsensor)
    return 0;
  const char *name = env->GetStringUTFChars(jsensor, nullptr);
  if (!name)
    return 0;
  const int index = sensors->sensorindexshort(name);
  env->ReleaseStringUTFChars(jsensor, name);
  if (index < 0)
    return 0;
  const SensorGlucoseData *sens = sensors->getSensorData(index);
  return sens ? sens->getWarmupMIN() : 0;
}
extern "C" JNIEXPORT jint JNICALL
fromjava(getSensorManagedFamilyFromSensorptr)(JNIEnv *env, jclass cl,
                                             jlong sensorptr) {
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  const auto *info = sens ? sens->getinfo() : nullptr;
  return info ? static_cast<jint>(info->managedFamilyCode()) : 0;
}
// Kept from the removed proprietary Libre 3 driver: iCan reads the life counts, and moving
// a sensor to the Kotlin Libre 3 driver reads the BLE PIN its NFC scan stored.
extern "C" JNIEXPORT jint JNICALL fromjava(getlastLifeCountReceived)(JNIEnv *env, jclass thiz,jlong sensorptr) {
	if(SensorGlucoseData *sens=reinterpret_cast<SensorGlucoseData *>(sensorptr)) {
		return sens->getinfo()->lastLifeCountReceived;
		}
	return 0;
	}
extern "C" JNIEXPORT jint JNICALL fromjava(getlastHistoricLifeCountReceived)(JNIEnv *env, jclass thiz,jlong sensorptr) {
	if(SensorGlucoseData *sens=reinterpret_cast<SensorGlucoseData *>(sensorptr)) {
		int lastpos=sens->getinfo()->lastHistoricLifeCountReceivedPos;
		if(!lastpos)
			return 0;
		Glucose *item=sens->getglucose(lastpos);
		return item->id;
		}
	return 0;
	}
extern "C" JNIEXPORT jbyteArray JNICALL fromjava(getpin)(JNIEnv *env, jclass thiz,jlong sensorptr) {
	SensorGlucoseData *sens=reinterpret_cast<SensorGlucoseData *>(sensorptr);
	if(!sens) {
		LOGAR("getpin sensorptr==null");
		return nullptr;
		}
	const jbyte *pin=reinterpret_cast<const jbyte *>(&sens->getinfo()->pin);
	constexpr const int pinlen=4; 
	jbyteArray uit=env->NewByteArray(pinlen);
	env->SetByteArrayRegion(uit, 0, pinlen,pin);
	return uit;
	}
extern "C" JNIEXPORT void JNICALL fromjava(updateUsedSensors)(JNIEnv *env,
                                                              jclass cl) {
  setusedsensors();
}

static void finishsensor(SensorGlucoseData *sensorptr, int sensorindex) {
  LOGGER("finishSensor %s\n", sensorptr->showsensorname().data());
  sensors->finishsensor(sensorindex);
  setstreaming(sensorptr);
  setusedsensors();
  backup->wakebackup(Backup::wakeall);
}
extern "C" JNIEXPORT void JNICALL fromjava(finishSensor)(JNIEnv *env, jclass cl,
                                                         jlong dataptr) {
  streamdata *sdata = reinterpret_cast<streamdata *>(dataptr);
  if (!sdata) {
    LOGAR("finishSensor dataptr=null");
    return;
  }
  SensorGlucoseData *sensorptr = sdata->hist;
  int sensorindex = sdata->sensorindex;
  finishsensor(sensorptr, sensorindex);
}

static std::vector<int> sensorIndicesFromId(JNIEnv *env, jstring jsensor) {
  if (!sensors || !jsensor)
    return {};
  const char *sensorChars = env->GetStringUTFChars(jsensor, nullptr);
  if (!sensorChars)
    return {};
  const auto sensorindices =
      sensors->sensorindices(std::string_view(sensorChars));
  env->ReleaseStringUTFChars(jsensor, sensorChars);
  return sensorindices;
}

extern "C" JNIEXPORT jboolean JNICALL
fromjava(removeSensorById)(JNIEnv *env, jclass cl, jstring jsensor) {
  const auto sensorindices = sensorIndicesFromId(env, jsensor);
  if (sensorindices.empty()) {
    LOGAR("removeSensorById unknown sensor");
    return JNI_FALSE;
  }
  bool removedAll = true;
  for (const int sensorindex : sensorindices) {
    SensorGlucoseData *sensorptr = sensors->getSensorData(sensorindex);
    LOGGER("removeSensorById %s index=%d of %zu\n",
           sensors->getsensor(sensorindex)->showsensorname(), sensorindex,
           sensorindices.size());
    if (!sensors->removesensor(sensorindex)) {
      removedAll = false;
      continue;
    }
    if (sensorptr)
      setstreaming(sensorptr);
    if (!sensors->getsensor(sensorindex)->wasRemovedByUser())
      removedAll = false;
  }
  setusedsensors();
  if (backup)
    backup->wakebackup(Backup::wakeall);
  return removedAll ? JNI_TRUE : JNI_FALSE;
}

// Whether every native slot holding this id was finished or removed by the user.
// An id native has no slot for is not finished: it is a source that lives outside
// native, such as a Nightscout follower.
extern "C" JNIEXPORT jboolean JNICALL
fromjava(sensorFinishedById)(JNIEnv *env, jclass cl, jstring jsensor) {
  const auto sensorindices = sensorIndicesFromId(env, jsensor);
  if (sensorindices.empty())
    return JNI_FALSE;
  for (const int sensorindex : sensorindices) {
    if (!sensors->getsensor(sensorindex)->finished)
      return JNI_FALSE;
  }
  return JNI_TRUE;
}

// Retires a managed driver's native mirror shell by its full id. Unlike
// removeSensorById this only marks the slot finished, so data written after
// the same sensor is added again revives it. finishfromSensorptr cannot stand
// in: it resolves the slot from the last 16 characters of the directory, which
// misses ids shorter than 16 such as Ottai's 12-hex cloud id.
extern "C" JNIEXPORT jboolean JNICALL
fromjava(finishSensorById)(JNIEnv *env, jclass cl, jstring jsensor) {
  const auto sensorindices = sensorIndicesFromId(env, jsensor);
  if (sensorindices.empty()) {
    LOGAR("finishSensorById unknown sensor");
    return JNI_FALSE;
  }
  for (const int sensorindex : sensorindices) {
    LOGGER("finishSensorById %s index=%d of %zu\n",
           sensors->getsensor(sensorindex)->showsensorname(), sensorindex,
           sensorindices.size());
    sensors->finishsensor(sensorindex);
    if (SensorGlucoseData *sensorptr = sensors->getSensorData(sensorindex))
      setstreaming(sensorptr);
  }
  setusedsensors();
  if (backup)
    backup->wakebackup(Backup::wakeall);
  return JNI_TRUE;
}

// Brings a managed driver's native mirror shell back by its full id, for a
// driver that has no dataptr to pass to unfinishSensor (Medtrum). Data written
// to a slot revives it only when it was finished, not when it was removed by
// the user; a driver that is streaming again under the same id has to say so.
extern "C" JNIEXPORT jboolean JNICALL
fromjava(unfinishSensorById)(JNIEnv *env, jclass cl, jstring jsensor) {
  const auto sensorindices = sensorIndicesFromId(env, jsensor);
  if (sensorindices.empty()) {
    LOGAR("unfinishSensorById unknown sensor");
    return JNI_FALSE;
  }
  for (const int sensorindex : sensorindices) {
    LOGGER("unfinishSensorById %s index=%d of %zu\n",
           sensors->getsensor(sensorindex)->showsensorname(), sensorindex,
           sensorindices.size());
    sensors->unfinishsensor(sensorindex);
    if (SensorGlucoseData *sensorptr = sensors->getSensorData(sensorindex))
      setstreaming(sensorptr);
  }
  setusedsensors();
  if (backup)
    backup->wakebackup(Backup::wakeall);
  return JNI_TRUE;
}

static int sensorIndexFromFullName(JNIEnv *env, jstring jsensor) {
  if (!sensors || !jsensor)
    return -1;
  const char *name = env->GetStringUTFChars(jsensor, nullptr);
  if (!name)
    return -1;
  const int index = sensors->sensorindex(name);
  env->ReleaseStringUTFChars(jsensor, name);
  return index;
}

extern "C" JNIEXPORT jboolean JNICALL
fromjava(sensorRemovedByFullName)(JNIEnv *env, jclass cl, jstring jsensor) {
  const int index = sensorIndexFromFullName(env, jsensor);
  return index >= 0 && sensors->getsensor(index)->wasRemovedByUser() ? JNI_TRUE
                                                                  : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
fromjava(setSensorRemovedByFullName)(JNIEnv *env, jclass cl, jstring jsensor,
                                    jboolean removed) {
  const int index = sensorIndexFromFullName(env, jsensor);
  if (index < 0 || sensors->getsensor(index)->wasRemovedByUser() == removed)
    return;
  if (removed)
    sensors->removesensor(index);
  else
    sensors->unfinishsensor(index);
  if (SensorGlucoseData *sensorptr = sensors->getSensorData(index))
    setstreaming(sensorptr);
  setusedsensors();
  if (backup)
    backup->wakebackup(Backup::wakeall);
}

static void unfinishsensor(SensorGlucoseData *sensorptr, int sensorindex) {
  LOGGER("unfinishSensor %s\n", sensorptr->showsensorname().data());
  sensors->unfinishsensor(sensorindex);
  setusedsensors();
}
extern "C" JNIEXPORT void JNICALL fromjava(unfinishSensor)(JNIEnv *env,
                                                           jclass cl,
                                                           jlong dataptr) {
  streamdata *sdata = reinterpret_cast<streamdata *>(dataptr);
  if (!sdata) {
    LOGAR("unfinishSensor dataptr=null");
    return;
  }
  SensorGlucoseData *sensorptr = sdata->hist;
  int sensorindex = sdata->sensorindex;
  unfinishsensor(sensorptr, sensorindex);
}

extern bool streamHistory();
#ifdef SIBIONICS
extern bool siInit(bool);
#endif
extern "C" JNIEXPORT jlong JNICALL fromjava(str2sensorptr)(JNIEnv *env,
                                                           jclass cl,
                                                           jstring jsensor) {
  if (!sensors) {
    LOGAR("ERROR: sensors==null");
    return 0LL;
  }
  const char *sensorChars = env->GetStringUTFChars(jsensor, nullptr);
  if (sensorChars == nullptr)
    return 0LL;

  int sensorindex = sensors->sensorindexshort(sensorChars);
  if (sensorindex < 0) {
    LOGGER("ERROR: %s unknown sensor\n", sensorChars);
    env->ReleaseStringUTFChars(jsensor, sensorChars);
    return 0LL;
  }
  SensorGlucoseData *sens = sensors->getSensorData(sensorindex);
  sens->clearSensorError();
  env->ReleaseStringUTFChars(jsensor, sensorChars);
  return reinterpret_cast<jlong>(sens);
}

extern "C" JNIEXPORT jlong JNICALL fromjava(getSensorEndData)(JNIEnv *env,
                                                              jclass cl,
                                                              jstring jsensor) {
  if (!sensors) {
    LOGAR("ERROR: sensors==null");
    return 0LL;
  }
  const char *sensorChars = env->GetStringUTFChars(jsensor, nullptr);
  if (sensorChars == nullptr)
    return 0LL;

  const SensorGlucoseData *sens = sensors->gethistshort(sensorChars);
  if (sens == nullptr) {
    LOGGER("ERROR: %s unknown sensor addr\n", sensorChars);
    env->ReleaseStringUTFChars(jsensor, sensorChars);
    return 0LL;
  }
  env->ReleaseStringUTFChars(jsensor, sensorChars);
  jlong show = (!(sens->pollcount() && sens->isLibre3() > 0));
  return sens->expectedEndTime() | show << 32;
}
static SensorGlucoseData *ensureDirectStreamShellForId(const char *sensorId,
                                                       uint32_t startTimeSec,
                                                       size_t minimumRecords = 0);
static void seedDirectStreamStateIfMissing(SensorGlucoseData *hist,
                                           time_t timestamp);
static void syncListStarttime(SensorGlucoseData *hist, uint32_t start);
static bool isManagedDirectStreamSensorId(JNIEnv *env, const char *sensorId);
extern "C" JNIEXPORT jlong JNICALL fromjava(getdataptr)(JNIEnv *env, jclass cl,
                                                        jstring jsensor) {
  if (!jsensor) {
    LOGAR("ERROR: getdataptr jsensor==null");
    return 0LL;
  }
  if (!sensors) {
    LOGAR("ERROR: sensors==null");
    return 0LL;
  }

  const char *sensor_chars = env->GetStringUTFChars(jsensor, nullptr);
  if (!sensor_chars) {
    return 0LL;
  }
  std::string_view sensor(sensor_chars);
  bool managedDirectStreamId = false;

  int sensorindex = sensors->sensorindexshort(sensor_chars);
  SensorGlucoseData *sens = nullptr;
  if (sensorindex >= 0) {
    sens = sensors->getSensorData(sensorindex);
  }
  if (!sens) {
    managedDirectStreamId = isManagedDirectStreamSensorId(env, sensor_chars);
    if (managedDirectStreamId) {
      sens = ensureDirectStreamShellForId(sensor_chars, 0);
      if (sens) {
        sensorindex = sens->sensorIndex;
      }
    }
  }
  if (!sens && sensorindex < 0) {
    if (sensor.length() >= 2 && sensor.substr(0, 2) == "X-") {
      sensorindex = sensors->addsensor(sensor);
      if (sensorindex >= 0) {
        sens = sensors->getSensorData(sensorindex);
      }
    } else {
      LOGGER("ERROR: %.*s unknown sensor\n", (int)sensor.length(),
             sensor.data());
      env->ReleaseStringUTFChars(jsensor, sensor_chars);
      return 0LL;
    }
  }

  if (!sens && sensorindex >= 0) {
    sens = sensors->getSensorData(sensorindex);
  }
  if (!sens) {
    LOGGER("ERROR: getSensorData(%d) returns null\n", sensorindex);
    env->ReleaseStringUTFChars(jsensor, sensor_chars);
    return 0LL;
  }
  sens->clearSensorError();
  auto makeStreamData = [&]() -> streamdata * {
    streamdata *candidate = nullptr;
#ifdef SIBIONICS
    if (sens->isSibionics()) {
      LOGGER("getdataptr(%.*s) isSibionics notchinese=%d\n",
             (int)sensor.length(), sensor.data(), sens->notchinese());
      if (!siInit(sens->notchinese())) {
        LOGAR("siInit()==false");
        return nullptr;
      }
      candidate = new sistream(sensorindex, sens);
    } else
#endif
    {
#ifdef DEXCOM
      if (sens->isDexcom()) {
        LOGGER("getdataptr(%.*s) Dexcom\n", (int)sensor.length(),
               sensor.data());
        candidate = new dexcomstream(sensorindex, sens);
      } else
#endif
      {
        if (sens->isLibre3()) {
          LOGGER("getdataptr(%.*s) Libre3\n", (int)sensor.length(),
                 sensor.data());
          candidate = new libre3stream(sensorindex, sens);
        } else {
          if (sens->isAccuChek()) {
            LOGGER("getdataptr(%.*s) AccuChek\n", (int)sensor.length(),
                   sensor.data());
            candidate = new accustream(sensorindex, sens);
          } else if (sens->isAir()) {
            LOGGER("getdataptr(%.*s) Air\n", (int)sensor.length(),
                   sensor.data());
            candidate = new airstream(sensorindex, sens);
          } else if (sens->isAiDex()) {
            LOGGER("getdataptr(%.*s) AiDex\n", (int)sensor.length(),
                   sensor.data());
            candidate = new aidexstream(sensorindex, sens);
          } else {
            LOGGER("getdataptr(%.*s) Libre2\n", (int)sensor.length(),
                   sensor.data());
            candidate = new libre2stream(sensorindex, sens);
            if (streamHistory()) {
              if (!sens->getinfo()->startedwithStreamhistory) {
                sens->getinfo()->startedwithStreamhistory =
                    std::max(sens->getinfo()->endhistory, 1);
              }
            }
          }
        }
      }
    }
    return candidate;
  };

  streamdata *data = makeStreamData();

  if (data && data->good()) {
    env->ReleaseStringUTFChars(jsensor, sensor_chars);
    LOGGER("getdataptr()=%p sens=%p\n", data, sens);
    return reinterpret_cast<jlong>(data);
  }

  if (data) {
    LOGSTRING("getdataptr(): !data->good()\n");
    delete data;
  } else {
    LOGSTRING("getdataptr(): data==null\n");
  }

  if (!managedDirectStreamId) {
    managedDirectStreamId = isManagedDirectStreamSensorId(env, sensor_chars);
  }
  if (managedDirectStreamId) {
    seedDirectStreamStateIfMissing(sens, time(nullptr));
    data = makeStreamData();
    if (data && data->good()) {
      env->ReleaseStringUTFChars(jsensor, sensor_chars);
      LOGGER("getdataptr() retry=%p sens=%p\n", data, sens);
      return reinterpret_cast<jlong>(data);
    }
    if (data) {
      LOGSTRING("getdataptr(): retry !data->good()\n");
      delete data;
    } else {
      LOGSTRING("getdataptr(): retry data==null\n");
    }
  }

  env->ReleaseStringUTFChars(jsensor, sensor_chars);
  return 0LL;
}
extern "C" JNIEXPORT void JNICALL fromjava(freedataptr)(JNIEnv *envin,
                                                        jclass cl,
                                                        jlong dataptr) {
  LOGGER("freedataptr(%p)\n", dataptr);
  streamdata *sdata = reinterpret_cast<streamdata *>(dataptr);
  delete sdata;
}
extern "C" JNIEXPORT jboolean JNICALL
fromjava(askstreamingEnabled)(JNIEnv *env, jclass cl, jlong dataptr) {
  if (!dataptr)
    return false;
  return reinterpret_cast<streamdata *>(dataptr)->hist->streamingIsEnabled() ==
         1;
}

#ifdef SKIPTRIEDOFTEN
#ifdef NOLOG
static constexpr const int DEXTRYADDRESSSECS = 60 * 15;
#else
static constexpr const int DEXTRYADDRESSSECS = 60 * 5;
#endif
#endif
extern "C" JNIEXPORT void JNICALL fromjava(setDeviceAddress)(
    JNIEnv *env, jclass cl, jlong dataptr, jstring jdeviceAddress) {
  if (!dataptr)
    return;
  SensorGlucoseData *usedhist = reinterpret_cast<streamdata *>(dataptr)->hist;
  if (!usedhist)
    return;
  char *deviceaddress = usedhist->deviceaddress();
  if (!jdeviceAddress) {
    deviceaddress[0] = '\0';
  } else {
    const jint getlen = std::min(env->GetStringUTFLength(jdeviceAddress), 17);
    env->GetStringUTFRegion(jdeviceAddress, 0, getlen, deviceaddress);
    deviceaddress[getlen] = '\0';
    usedhist->scannedAddress = true;

#ifdef SKIPTRIEDOFTEN
    if (usedhist->isDexcom()) {
      auto &usedAddresses = usedhist->usedAddresses;
      if (usedAddresses.empty() ||
          memcmp(usedAddresses.back().data(), deviceaddress, getlen + 1)) {
        uint32_t now = time(nullptr);
        const auto &newel = *reinterpret_cast<const address_t *>(deviceaddress);
        if (!usedAddresses.empty() && now < usedhist->usedAddressesTime) {
          usedAddresses.back() = newel;
        } else
          usedAddresses.emplace_back(newel);
        usedhist->usedAddressesTime = now + DEXTRYADDRESSSECS;
      }
    }
#endif
  }
  LOGGER("setDeviceAddress(%s)\n", deviceaddress);
}
extern "C" JNIEXPORT int JNICALL
fromjava(getSensorptrLibreVersion)(JNIEnv *envin, jclass cl, jlong sensorptr) {
  const SensorGlucoseData *sens =
      reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  if (!sens) {
    return -1;
  }
  if (sens->isSibionics()) {
    return 0x10;
  }
  if (sens->isDexcom()) {
    return 0x40;
  }
  if (sens->isLibre3()) {
    return 3;
  }
  if (sens->isLibre3()) {
    return 2;
  }
  return 0;
}
extern "C" JNIEXPORT int JNICALL fromjava(getLibreVersion)(JNIEnv *envin,
                                                           jclass cl,
                                                           jlong dataptr) {
  if (!dataptr)
    return 0;
  streamdata *sdata = reinterpret_cast<streamdata *>(dataptr);
  return sdata->libreversion;
}
extern "C" JNIEXPORT jstring JNICALL fromjava(getSensorName)(JNIEnv *envin,
                                                             jclass cl,
                                                             jlong dataptr) {
  if (!dataptr)
    return nullptr;
  const SensorGlucoseData *usedhist =
      reinterpret_cast<streamdata *>(dataptr)->hist;
  if (!usedhist)
    return nullptr;
  const char *name = usedhist->shortsensorname()->data();
  LOGGER("getSensorName()=%s\n", name);
  return envin->NewStringUTF(name);
}
extern "C" JNIEXPORT jstring JNICALL fromjava(sensorptr2str)(JNIEnv *envin,
                                                             jclass cl,
                                                             jlong sensorptr) {
  if (!sensorptr)
    return nullptr;
  const SensorGlucoseData *usedhist =
      reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  const char *name = usedhist->shortsensorname()->data();
  LOGGER("getSensorName()=%s\n", name);
  return envin->NewStringUTF(name);
}

extern "C" JNIEXPORT jstring JNICALL fromjava(resolveFullSensorName)(
    JNIEnv *envin, jclass cl, jstring sensorId) {
  if (!sensors || !sensorId)
    return nullptr;
  const char *str = envin->GetStringUTFChars(sensorId, nullptr);
  if (!str)
    return nullptr;

  int ind = sensors->sensorindex(str);
  if (ind < 0) {
    ind = sensors->sensorindexshort(str);
  }
  if (ind < 0) {
    envin->ReleaseStringUTFChars(sensorId, str);
    return nullptr;
  }

  const sensor *sens = sensors->getsensor(ind);
  const char *name = sens ? sens->fullname().data() : nullptr;
  jstring result = (name && name[0]) ? envin->NewStringUTF(name) : nullptr;
  envin->ReleaseStringUTFChars(sensorId, str);
  return result;
}

extern "C" JNIEXPORT jint JNICALL fromjava(getSensorIndex)(
    JNIEnv *envin, jclass cl, jstring sensorId) {
  if (!sensors || !sensorId)
    return -1;
  const char *str = envin->GetStringUTFChars(sensorId, nullptr);
  if (!str)
    return -1;

  int ind = sensors->sensorindex(str);
  if (ind < 0) {
    ind = sensors->sensorindexshort(str);
  }
  envin->ReleaseStringUTFChars(sensorId, str);
  return ind;
}

extern "C" JNIEXPORT jint JNICALL fromjava(getSensorIndexFromDataPtr)(
    JNIEnv *envin, jclass cl, jlong dataptr) {
  const streamdata *sdata = reinterpret_cast<const streamdata *>(dataptr);
  return sdata ? sdata->sensorindex : -1;
}

/*
extern "C" JNIEXPORT jstring JNICALL   fromjava(getUsedSensorName)(JNIEnv
*envin, jclass cl,jlong dataptr) { if(!dataptr) return nullptr; const
SensorGlucoseData *usedhist=reinterpret_cast<streamdata *>(dataptr)->hist ;
 if(!usedhist)
     return nullptr;
 const char *name=usedhist->shortsensorname()->data();
 LOGGER("getSensorName()=%s\n",name);
 return envin->NewStringUTF(name);
 }
extern "C" JNIEXPORT jstring JNICALL   fromjava(getShowSensorName)(JNIEnv
*envin, jclass cl,jlong dataptr) { if(!dataptr) return nullptr; const
SensorGlucoseData *usedhist=reinterpret_cast<streamdata *>(dataptr)->hist ;
 if(!usedhist)
     return nullptr;
 const char *name=usedhist->showsensorname()->data();
 LOGGER("getShowSensorName()=%s\n",name);
 return envin->NewStringUTF(name);
 } */

extern "C" JNIEXPORT jstring JNICALL fromjava(getDeviceAddress)(
    JNIEnv *envin, jclass cl, jlong dataptr, jboolean getnew) {
  LOGGER("getDeviceAddress(%p,%d)\n", dataptr, getnew);
  if (!dataptr) {
    LOGAR("getDeviceAddress(null)");
    return nullptr;
  }
  const SensorGlucoseData *usedhist =
      reinterpret_cast<streamdata *>(dataptr)->hist;
  if (!usedhist) {
    LOGAR("getDeviceAddress() usedhist==null");
    return nullptr;
  }
  const char *address = usedhist->deviceaddress();
  if (!*address) {
    LOGAR("deviceaddress()==null");
    return nullptr;
  }
  if (usedhist->isAccuChek() ||
      (getnew && !usedhist->scannedAddress && !usedhist->isLibre() &&
       !usedhist->isAiDex())) {
    LOGAR("getDeviceAddress() !libre getnew");
    return nullptr;
  }
  LOGGER("getDeviceAddress()=%s\n", address);
  return envin->NewStringUTF(address);
}
#include "strconcat.hpp"
extern strconcat getsensortext(const SensorGlucoseData *hist);
extern "C" JNIEXPORT jstring JNICALL
fromjava(getSensorStatusByName)(JNIEnv *envin, jclass cl, jstring jsensor) {
  const SensorGlucoseData *usedhist = findSensorByName(envin, jsensor);
  if (!usedhist)
    return envin->NewStringUTF("");
  return envin->NewStringUTF(getsensortext(usedhist).data());
}
extern "C" JNIEXPORT jlongArray JNICALL
fromjava(getSensorUiSnapshot)(JNIEnv *env, jclass cl, jstring jsensor) {
  const SensorGlucoseData *sens = findSensorByName(env, jsensor);
  if (!sens) {
    return nullptr;
  }
  const auto *info = sens->getinfo();
  // [5] is the managed driver family: the kind in [0] is Libre 2 by
  // elimination for every shell a Kotlin driver writes into.
  // [6] is the persisted managed-driver wear duration in minutes, not
  // the generic native end-time estimate or the size of the poll store.
  const jlong values[7]{
      static_cast<jlong>(sensorKindForUi(sens)),
      static_cast<jlong>(info ? info->viewMode : 0),
      static_cast<jlong>(sens->getstarttime()) * 1000LL,
      static_cast<jlong>(sens->expectedEndTime()) * 1000LL,
      static_cast<jlong>(sens->officialendtime()) * 1000LL,
      static_cast<jlong>(info ? info->managedFamilyCode() : 0),
      static_cast<jlong>(info && info->managedFamilyCode() ? info->wearduration2 : 0)};
  jlongArray result = env->NewLongArray(7);
  if (!result) {
    return nullptr;
  }
  env->SetLongArrayRegion(result, 0, 7, values);
  return result;
}

extern "C" JNIEXPORT jlong JNICALL fromjava(getWearStreamOrigin)(
    JNIEnv *env, jclass cl, jstring jsensor) {
  const std::lock_guard<std::recursive_mutex> reading(SensorGlucoseData::pollWriteMutex());
  const auto *hist = findSensorByName(env, jsensor);
  return hist && !hist->error() && !hist->hasTemporaryStreamOrigin()
             ? hist->getstarttime() : 0;
}
extern "C" JNIEXPORT jstring JNICALL fromjava(getsensortext)(JNIEnv *envin,
                                                             jclass cl,
                                                             jlong dataptr) {
  if (!dataptr)
    return envin->NewStringUTF("");
  const streamdata *str = reinterpret_cast<const streamdata *>(dataptr);
  const SensorGlucoseData *usedhist = str->hist;
  if (!usedhist)
    return envin->NewStringUTF("");
  return envin->NewStringUTF(getsensortext(usedhist).data());
}

extern "C" JNIEXPORT jint JNICALL fromjava(getSensorErrorCode)(JNIEnv *envin,
                                                              jclass cl,
                                                              jlong dataptr) {
  if (!dataptr) return 0;
  const streamdata *str = reinterpret_cast<const streamdata *>(dataptr);
  const SensorGlucoseData *usedhist = str->hist;
  return usedhist ? static_cast<jint>(usedhist->sensorErrorCode) : 0;
}

extern "C" JNIEXPORT void JNICALL fromjava(resetbluetooth)(JNIEnv *envin,
                                                           jclass cl,
                                                           jlong dataptr) {
  if (!dataptr)
    return;
  SensorGlucoseData *usedhist = reinterpret_cast<streamdata *>(dataptr)->hist;
  if (!usedhist)
    return;
  //    if(!usedhist->bluetoothfirst()||!waitstreaming())
  usedhist->setbluetoothOn(0);
  if (!backup)
    return;
  int maxint = backup->getupdatedata()->sendnr;
  LOGGER("resetbluetooth %d\n", maxint);
  usedhist->sendbluetoothOn(maxint);
  backup->wakebackup(Backup::wakestream);
}

extern "C" JNIEXPORT jbyteArray JNICALL
fromjava(sensorUnlockKey)(JNIEnv *envin, jclass cl, jlong dataptr) {
  streamdata *const streamptr = reinterpret_cast<streamdata *>(dataptr);
  LOGGER("sensorUnlockKey %p\n", streamptr);
  setthreadname("sensorUnlockKey");
  if (!dataptr) {
    return nullptr;
  }
  if (streamptr->libreversion != 2) {
    LOGGER("libreversion=%d\n", streamptr->libreversion);
    return nullptr;
  }
  scanstate state;
  if (data_t *key = unlockKeySensor(streamptr->hist, &state)) {
    const int uitlen = key->size();
    jbyteArray uit = envin->NewByteArray(uitlen);
    envin->SetByteArrayRegion(uit, 0, uitlen, key->data());
    //        data_t::deleteex(key); //IN map don't delete
    return uit;
  }
  LOGAR("unlockKeySensor==null");
  return nullptr;
}
extern "C" JNIEXPORT jbyteArray JNICALL
fromjava(getsensorident)(JNIEnv *envin, jclass cl, jlong dataptr) {
  streamdata *streamptr = reinterpret_cast<streamdata *>(dataptr);
  if (!dataptr)
    return nullptr;
  if (streamptr->libreversion != 2)
    return nullptr;
  SensorGlucoseData *usedhist = streamptr->hist;
  if (!usedhist)
    return nullptr;
  jbyteArray uit = envin->NewByteArray(8);
  envin->SetByteArrayRegion(uit, 0, 8, usedhist->getsensorident()->data());
  return uit;
}
extern "C" JNIEXPORT jint JNICALL fromjava(getsensorgen)(JNIEnv *envin,
                                                         jclass cl,
                                                         jlong dataptr) {
  streamdata *const streamptr = reinterpret_cast<streamdata *>(dataptr);
  if (!dataptr)
    return -1;
  const SensorGlucoseData *usedhist = streamptr->hist;
  if (!usedhist)
    return -1;
  return usedhist->getsensorgen();
}

extern "C" JNIEXPORT jbyteArray JNICALL fromjava(
    getstreamingAuthenticationData)(JNIEnv *envin, jclass cl, jlong dataptr) {
  streamdata *const streamptr = reinterpret_cast<streamdata *>(dataptr);
  LOGGER("getstreamingAuthenticationData %p\n", streamptr);
  setthreadname("getstreamingAuthenticationData");
  if (!dataptr)
    return nullptr;
  if (streamptr->libreversion != 2)
    return nullptr;
  const SensorGlucoseData *usedhist = streamptr->hist;
  if (!usedhist)
    return nullptr;
  const auto auth = usedhist->getinfo()->getauth();
  const auto authlen = auth.size();
  jbyteArray uit = envin->NewByteArray(authlen);
  envin->SetByteArrayRegion(uit, 0, authlen, (const jbyte *)auth.data());
  return uit;
}
/*
extern time_t *glucosetime;
extern float *glucoserate;
//extern  float *glucose;
extern  uint32_t *glucose;
//typedef const char **sensorname;
typedef const sensorname_t *constcharptr_t;
extern constcharptr_t *sensorname;
*/

// extern streams_t laststream;
// extern data_t *fromjbyteArray(JNIEnv *env,jbyteArray jar,jint len=-1) ;
constexpr const jlong isHighest = 4LL << 48;
constexpr const jlong isHigh = 6LL << 48;
constexpr const jlong isLow = 7LL << 48;
constexpr const jlong isAgain = 3LL << 48;
constexpr const jlong isLowest = 5LL << 48;

constexpr const jlong isVeryHigh = 16LL << 48;
constexpr const jlong isVeryLow = 17LL << 48;

constexpr const jlong isPreHigh = 18LL << 48;
constexpr const jlong isPreLow = 19LL << 48;

#include "gluconfig.hpp"
extern void setbuffer(char *);

static void savestate(libre2stream *sdata) {
  if (sdata->state->map.size() < 4 * 4096)
    return;
  string_view sensordir = sdata->hist->getsensordir();
  const auto *lastpo = sdata->hist->lastpoll();
  auto name = scanstate::makefilename(sensordir, lastpo->gettime());
  auto *state = sdata->state->map.data();
  writeall(name.data(), state, sdata->state->map.size() * sizeof(state[0]));

  const char *old;
  {
    std::lock_guard<std::mutex> lock(sdata->hist->mutex);

    old = getpreviousstate(sensordir).data();
    scanstate::makelink(name);
  }
  delete[] name.data();
  unlink(old);
  delete[] old;
}

static jlong getalarmonly(const uint32_t mgL, float drate,
                          const SensorGlucoseData *hist) {
  auto res =
      mgL < glucoselowestmgL
          ? isLowest
          : (mgL > (hist->getmaxmgdL() * 10)
                 ? isHighest
                 : (settings->veryhighAlarm(mgL)
                        ? isVeryHigh
                        : (settings->highAlarm(mgL)
                               ? isHigh
                               : (settings->verylowAlarm(mgL)
                                      ? isVeryLow
                                      : (settings->lowAlarm(mgL)
                                             ? isLow
                                             : (settings->prelowAlarm(mgL,
                                                                      drate)
                                                    ? isPreLow
                                                    : (settings->prehighAlarm(
                                                           mgL, drate)
                                                           ? isPreHigh
                                                           : (settings->availableAlarm() &&
                                                                      hist->waiting
                                                                  ? isAgain
                                                                  : 0))))))));
  return res;
}
int getalarmcode(const uint32_t mgL, float drate, SensorGlucoseData *hist) {
  int res = getalarmonly(mgL, drate, hist) >> 48;
  hist->waiting = false;
  return res;
}
float threshold(float drate) { return glnearnull(drate) ? 0.0f : drate; }
extern "C" JNIEXPORT jfloat JNICALL fromjava(thresholdchange)(JNIEnv *envin,
                                                              jclass cl,
                                                              jfloat drate) {
  return threshold(drate);
}

extern double calibrateNow(const SensorGlucoseData *sens, const uint32_t time,
                           const double value);
static jlong glucoselong(uint32_t nu, uint32_t glval, float drate,
                         const SensorGlucoseData *hist) {
  if (!glval)
    return 0LL;
  // Rate x1000 in 16 bits; 0x8000 means no rate, which
  // SuperGattCallback.packedRate reads back as NaN. Converting a NaN rate
  // directly is undefined, so it never reaches roundl.
  const jlong rate =
      std::isnan(drate)
          ? jlong{0x8000}
          : std::clamp<jlong>(roundl(((long double)drate) * 1000LL), -0x7FFF,
                              0x7FFF);

  const double cali = calibrateNow(hist, nu, glval);
  uint32_t mgL;
  if (!isnan(cali)) {
    mgL = (uint32_t)round(cali * 10.0);
  } else
    mgL = glval * 10;

  const jlong alarmcode = getalarmonly(mgL, drate, hist);
  const jlong res = (rate & 0xFFFF) << 32 | alarmcode | mgL;
  LOGGER("glucoselong=%" PRId64 "\n", res);
  return res;
}
// extern const SensorGlucoseData * getlaststream(const uint32_t);
extern std::pair<const SensorGlucoseData *, int>
getlaststream(const uint32_t nu);
extern "C" JNIEXPORT jlongArray JNICALL fromjava(getlastGlucose)(JNIEnv *env,
                                                                 jclass cl) {
  auto nu = time(nullptr);
  if (const auto [hist, _] = getlaststream(nu); hist) {
    const ScanData *poll = hist->lastValidStream();
    if (poll) {
      jlong uit[2];
      uit[0] = poll->gettime();
      uit[1] = glucoselong(poll->gettime(), poll->getmgdL(), poll->getchange(),
                           hist);
      jlongArray juit = env->NewLongArray(2);
      env->SetLongArrayRegion(juit, 0, 2, uit);
      return juit;
    }
  }
  return nullptr;
}

extern "C" JNIEXPORT void JNICALL fromjava(addGlucoseInjection)(
    JNIEnv *env, jclass cl, jlong timestamp, jfloat glucose, jstring sensorId) {
  if (!sensors || !sensorId)
    return;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return;

  if (timestamp > 0) {
    int ind = -1;
    auto *list = sensors->sensorlist();
    if (list) {
      ind = sensors->sensorindexshort(str);
      if (ind < 0) {
        ind = sensors->addsensor(std::string_view(str));
      }
    }

    if (ind >= 0) {
      if (SensorGlucoseData *hist = sensors->getSensorData(ind)) {
        if (hist->error()) {
          env->ReleaseStringUTFChars(sensorId, str);
          return;
        }

        auto *info = hist->getinfo();
        if (!info) {
          env->ReleaseStringUTFChars(sensorId, str);
          return;
        }

        uint32_t start = hist->getstarttime();
        if (!start && timestamp > 3600) {
          start = timestamp - 3600;
          info->starttime = start;
          syncListStarttime(hist, start);
        }

        int lifeCount = 0;
        if (start > 0 && timestamp >= start) {
          lifeCount = (timestamp - start) / 60;
        }

        uint16_t mgVal = (uint16_t)(glucose * 10.0f);
        int pos = hist->getScanendhistory();

        if (pos >= 0 && pos < hist->maxpos()) {
          hist->savenewhistory(pos, lifeCount, mgVal);
        }

        setstreaming(hist);
      }
    }
  }
  env->ReleaseStringUTFChars(sensorId, str);
}

static SensorGlucoseData *ensureDirectStreamShellForId(const char *sensorId,
                                                       uint32_t startTimeSec,
                                                       size_t minimumRecords) {
  if (!sensors || !sensorId || !sensorId[0]) {
    return nullptr;
  }
  return sensors->ensureDirectStreamShell(std::string_view(sensorId),
                                          startTimeSec, minimumRecords);
}

static bool isManagedDirectStreamSensorId(JNIEnv *env, const char *sensorId) {
  if (!env || !sensorId || !sensorId[0]) {
    return false;
  }
  static jclass sensorIdentityClass = nullptr;
  static jmethodID usesNativeDirectStreamShellMethod = nullptr;
  if (!sensorIdentityClass) {
    jclass localClass = env->FindClass("tk/glucodata/SensorIdentity");
    if (!localClass) {
      LOGSTRING("FindClass(tk/glucodata/SensorIdentity) failed\n");
      env->ExceptionClear();
      return false;
    }
    sensorIdentityClass = reinterpret_cast<jclass>(env->NewGlobalRef(localClass));
    env->DeleteLocalRef(localClass);
    if (!sensorIdentityClass) {
      return false;
    }
  }
  if (!usesNativeDirectStreamShellMethod) {
    usesNativeDirectStreamShellMethod = env->GetStaticMethodID(
        sensorIdentityClass, "usesNativeDirectStreamShell",
        "(Ljava/lang/String;)Z");
    if (!usesNativeDirectStreamShellMethod) {
      LOGSTRING("GetStaticMethodID(SensorIdentity.usesNativeDirectStreamShell) failed\n");
      env->ExceptionClear();
      return false;
    }
  }
  jstring jsensor = env->NewStringUTF(sensorId);
  if (!jsensor) {
    return false;
  }
  const jboolean managed = env->CallStaticBooleanMethod(
      sensorIdentityClass, usesNativeDirectStreamShellMethod, jsensor);
  env->DeleteLocalRef(jsensor);
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return false;
  }
  return managed == JNI_TRUE;
}

static void seedDirectStreamStateIfMissing(SensorGlucoseData *hist,
                                           time_t timestamp) {
  if (!hist) {
    return;
  }
  const string_view sensordir = hist->getsensordir();
  auto prevstate = getpreviousstate(sensordir);
  const bool hasstate = prevstate.data() != nullptr;
  delete[] prevstate.data();
  if (hasstate) {
    return;
  }
  const time_t stateTime = timestamp > 0 ? timestamp : time(nullptr);
  scanstate seeded(defaultscanstate);
  if (data_t *mess = seeded.alloc(1)) {
    mess->buf[0] = 0;
    seeded.setpos(MESS, mess);
    auto name = scanstate::makefilename(sensordir, stateTime);
    auto *state = seeded.map.data();
    writeall(name.data(), state, seeded.map.size() * sizeof(state[0]));
    scanstate::makelink(name);
    delete[] name.data();
  }
}

static void syncListStarttime(SensorGlucoseData *hist, uint32_t start) {
  if (!hist || !sensors || !Sensoren::validSensorStarttime(start))
    return;
  sensors->setSensorStarttime(hist->sensorIndex, start);
}

static int compactRawMgdl(jfloat rawGlucose) {
  if (rawGlucose <= 0.0f)
    return 0;
  constexpr float mgdlToMmol = 1.0f / 18.0182f;
  return (int)roundf(rawGlucose * mgdlToMmol * 10.0f);
}

static bool storeGlucoseStreamSample(SensorGlucoseData *hist, const char *sensorId,
                                     jlong timestamp, jfloat glucose,
                                     jfloat rawGlucose, jfloat temperatureC,
                                     bool overwriteRaw, bool overwriteTemp,
                                     bool quiet, int *rewindFrom, bool primaryIsResolved = false,
                                     bool onlyIfMissing = false, bool localSource = false,
                                     int trend = 0, bool recordWearPrecision = false) {
  if (!hist || hist->error() || timestamp <= 0)
    return false;
  auto *info = hist->getinfo();
  if (!info)
    return false;

  std::unique_lock<std::recursive_mutex> writing(SensorGlucoseData::pollWriteMutex());
  uint32_t start = info->starttime;
  // Gap-only writes require an existing grid. A sample before that grid must
  // not land in slot 0.
  if (onlyIfMissing && (!start || timestamp < start))
    return false;
  if (!start && timestamp > 3600) {
    start = timestamp - 3600;
    info->setStreamStart(start);
    syncListStarttime(hist, start);
  }

  // Dexcom stores one reading per 5-minute sensor slot, not per minute.
  // Readings mirrored from the watch at minute indices ran the stream end far
  // past the live slot, so no backfill was requested any more (#767).
  const bool dexslots = hist->isDexcom();
  int lifeCount = 0;
  if (start > 0 && timestamp >= start)
    lifeCount = dexslots ? hist->dexSlotFor(timestamp)
                         : (timestamp - start) / 60;
  const float scaledMg = glucose * 10.0f;
  uint16_t mgVal = (std::isfinite(scaledMg) && scaledMg > 0.0f)
      ? static_cast<uint16_t>(std::min(roundf(scaledMg), static_cast<float>(UINT16_MAX)))
      : 0u;
  // ScanData::valid() requires getmgdL() < 552. Valid sub-552 inputs such as
  // 551.5..551.9 mg/dL previously truncated to 551 and must not round up into
  // the invalid 552 sentinel.
  if (mgVal == 552u && scaledMg < 552.0f)
    mgVal = 551u;
  const float scaledAuto10 = glucose * 100.0f;
  const uint16_t autoMgdl10 =
      (mgVal > 0 && std::isfinite(scaledAuto10) && scaledAuto10 > 0.0f)
          ? static_cast<uint16_t>(
                std::min(roundf(scaledAuto10), static_cast<float>(UINT16_MAX)))
          : 0u;

  if (!hist->validPollIndex(lifeCount)) {
    // Capacity failures remain loud even for a bulk reconciliation: unlike a
    // successful duplicate write, this is lost medical data.
    LOGGER("%s: live reading at %lld DROPPED, lifeCount=%lld outside poll "
           "capacity=%zu (starttime=%u)\n",
           sensorId, (long long)timestamp, (long long)lifeCount,
           hist->pollStorageCapacity(), start);
    return false;
  }

  int preservedRaw = 0;
  uint16_t preservedTemp = 0;
  const int storedGlucose = mgVal | (primaryIsResolved ? ScanData::resolvedGlucoseFlag : 0);
  const ScanData *pollsbuf = hist->getPollsData();
  const bool fillsPollGap = pollsbuf && pollsbuf[lifeCount].g <= 0;
  const bool changesPollGlucose = pollsbuf && pollsbuf[lifeCount].g != storedGlucose;
  const bool managedLibre3 = info->managedFamilyCode() == 9u;
  const bool changesEarlierLibre3Slot =
      managedLibre3 && changesPollGlucose && lifeCount < hist->pollcount();
  // Check and write under the same lock as the live driver. Filtering a chunk
  // in Kotlin first would still let a live write be overwritten between them.
  if (onlyIfMissing && !fillsPollGap)
    return false;
  // The driver's own reading for a slot wins; a mirrored copy only fills a
  // slot it missed.
  if (dexslots && lifeCount < hist->pollcount() && !fillsPollGap)
    return false;
  // Nightscout keys uploads by timestamp. Keep the original identity when a
  // newer clinical value replaces a Libre 3 reading in the same minute slot.
  if (managedLibre3 && pollsbuf && !fillsPollGap && pollsbuf[lifeCount].gettime())
    timestamp = pollsbuf[lifeCount].gettime();
  if (hist->hasStreamID(lifeCount)) {
    const RawData *rawbuf = hist->getRawPollsData();
    if (rawbuf)
      preservedRaw = rawbuf[lifeCount].raw;
    preservedTemp = hist->getTempForPoll(lifeCount);
  }
  uint16_t rawMgdl10 = 0;
  if (overwriteRaw && std::isfinite(rawGlucose) && rawGlucose > 0.0f) {
    preservedRaw = compactRawMgdl(rawGlucose);
    if (preservedRaw > 0) {
      const float scaledRaw10 = rawGlucose * 10.0f;
      if (std::isfinite(scaledRaw10) && scaledRaw10 > 0.0f) {
        rawMgdl10 = static_cast<uint16_t>(
            std::min(roundf(scaledRaw10), static_cast<float>(UINT16_MAX)));
      }
    }
  }
  if (overwriteTemp && temperatureC > 0.0f)
    preservedTemp = static_cast<uint16_t>(temperatureC * 10.0f);

  // The sensor classified this minute once, in its live frame. A backfilled or
  // mirrored copy of the minute carries no class and must not erase it.
  if (managedLibre3)
    trend = keptTrendClass(trend, pollsbuf ? pollsbuf + lifeCount : nullptr, fillsPollGap);

  const float change = derivechangeforsample(hist->getPollsData(), 0, lifeCount,
                                             mgVal, timestamp, primaryIsResolved);
  // Persist before the sample, under the same lock as peer imports. A process
  // restart or temporary disconnect must not turn local history into peer data.
  if (localSource && !hist->wearHistoryOrigin.markLocal(hist->getsensordir())) {
    LOGGER("cannot persist local Wear history provenance for %s\n", sensorId);
    return false;
  }
  const bool stored =
      dexslots ? (quiet ? hist->savepollallIDsQuiet<300>(
                              timestamp, lifeCount, storedGlucose, trend, change,
                              preservedRaw, preservedTemp)
                        : hist->savepollallIDs<300>(timestamp, lifeCount,
                                                    storedGlucose, trend, change,
                                                    preservedRaw, preservedTemp))
      : quiet ? hist->savepollallIDsQuiet<60>(timestamp, lifeCount, storedGlucose,
                                              trend, change, preservedRaw,
                                              preservedTemp)
              : hist->savepollallIDs<60>(timestamp, lifeCount, storedGlucose, trend,
                                         change, preservedRaw, preservedTemp);
  if (stored && recordWearPrecision && (autoMgdl10 > 0 || rawMgdl10 > 0)) {
    hist->wearSyncedPrecision.set(hist->getsensordir(),
                                  hist->pollStorageCapacity(), lifeCount,
                                  static_cast<uint32_t>(timestamp),
                                  autoMgdl10, rawMgdl10);
  }
  if (stored && changesPollGlucose && (managedLibre3 || info->managedFamilyCode() == 5u))
    healthConnectBackfillProgress.rewind(hist, lifeCount, info->healthconnectiter);
  if (stored && lifeCount <= UINT16_MAX) {
    if (changesEarlierLibre3Slot)
      hist->nightscoutHistoryProgress.rewind(static_cast<uint16_t>(lifeCount), info->nightiter);
    else if (fillsPollGap)
      NightscoutHistoryProgress::lowerCursor(static_cast<uint16_t>(lifeCount), info->nightiter);
  }
  writing.unlock();
  if (!stored)
    return false;

  if (backup) {
    if (rewindFrom) {
      *rewindFrom = *rewindFrom < 0 ? lifeCount : std::min(*rewindFrom, lifeCount);
    } else {
      hist->backstream(lifeCount);
      hist->backhistory(lifeCount);
    }
  }
  return true;
}

static bool addGlucoseStreamInternal(JNIEnv *env, jlong timestamp, jfloat glucose,
                                     jfloat rawGlucose, jfloat temperatureC,
                                     jstring sensorId, bool overwriteRaw,
                                     bool overwriteTemp) {
  if (!sensors || !sensorId)
    return false;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return false;

  bool stored = false;
  bool localSource = false;
#ifdef WEAROS
  localSource = isManagedDirectStreamSensorId(env, str);
#endif
  if (timestamp > 0) {
    if (SensorGlucoseData *hist = ensureDirectStreamShellForId(str, 0)) {
      seedDirectStreamStateIfMissing(hist, timestamp);
      stored = storeGlucoseStreamSample(
          hist, str, timestamp, glucose, rawGlucose, temperatureC,
          overwriteRaw, overwriteTemp, false, nullptr, false, false, localSource);
      if (stored)
        setstreaming(hist);
    }
  }
  env->ReleaseStringUTFChars(sensorId, str);
  return stored;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(addGlucoseStream)(
    JNIEnv *env, jclass cl, jlong timestamp, jfloat glucose, jstring sensorId) {
  return addGlucoseStreamInternal(env, timestamp, glucose, 0.0f, 0.0f, sensorId,
                                  false, false)
             ? JNI_TRUE
             : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(addGlucoseStreamWithTemp)(
    JNIEnv *env, jclass cl, jlong timestamp, jfloat glucose, jfloat temperatureC,
    jstring sensorId) {
  return addGlucoseStreamInternal(env, timestamp, glucose, 0.0f, temperatureC,
                                  sensorId, false, true)
             ? JNI_TRUE
             : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL fromjava(addGlucoseStreamBatchWithTemp)(
    JNIEnv *env, jclass cl, jlongArray timestamps, jfloatArray glucoses,
    jfloatArray temperatures, jstring sensorId) {
  if (!sensors || !timestamps || !glucoses || !temperatures || !sensorId)
    return 0;
  const jsize count = env->GetArrayLength(timestamps);
  if (count <= 0 || env->GetArrayLength(glucoses) != count ||
      env->GetArrayLength(temperatures) != count)
    return 0;

  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  jlong *timeValues = env->GetLongArrayElements(timestamps, nullptr);
  jfloat *glucoseValues = env->GetFloatArrayElements(glucoses, nullptr);
  jfloat *temperatureValues = env->GetFloatArrayElements(temperatures, nullptr);
  if (!str || !timeValues || !glucoseValues || !temperatureValues) {
    if (temperatureValues)
      env->ReleaseFloatArrayElements(temperatures, temperatureValues, JNI_ABORT);
    if (glucoseValues)
      env->ReleaseFloatArrayElements(glucoses, glucoseValues, JNI_ABORT);
    if (timeValues)
      env->ReleaseLongArrayElements(timestamps, timeValues, JNI_ABORT);
    if (str)
      env->ReleaseStringUTFChars(sensorId, str);
    return 0;
  }

  jint stored = 0;
  bool localSource = false;
#ifdef WEAROS
  localSource = isManagedDirectStreamSensorId(env, str);
#endif
  jlong firstTimestamp = 0;
  for (jsize index = 0; index < count && firstTimestamp <= 0; ++index)
    firstTimestamp = timeValues[index];
  if (SensorGlucoseData *hist = ensureDirectStreamShellForId(str, 0)) {
    seedDirectStreamStateIfMissing(hist, firstTimestamp);
    int rewindFrom = -1;
    for (jsize index = 0; index < count; ++index) {
      if (storeGlucoseStreamSample(
              hist, str, timeValues[index], glucoseValues[index], 0.0f,
              temperatureValues[index], false, true, true, &rewindFrom,
              false, false, localSource)) {
        ++stored;
      }
    }
    if (rewindFrom >= 0 && backup) {
      hist->backstream(rewindFrom);
      hist->backhistory(rewindFrom);
    }
    if (stored > 0)
      setstreaming(hist);
  }

  env->ReleaseFloatArrayElements(temperatures, temperatureValues, JNI_ABORT);
  env->ReleaseFloatArrayElements(glucoses, glucoseValues, JNI_ABORT);
  env->ReleaseLongArrayElements(timestamps, timeValues, JNI_ABORT);
  env->ReleaseStringUTFChars(sensorId, str);
  return stored;
}

// Raw-carrying sibling of addGlucoseStreamBatchWithTemp, for drivers whose
// history mirror is minute-index-addressed and idempotent (Sibionics, Anytime).
// The point of the batch form is what happens *around* the loop, not the loop:
// one shell resolve, one seedDirectStreamStateIfMissing (stat + read + alloc),
// quiet writes that skip the per-sample LOGGER, a single backstream/backhistory
// rewind from the lowest index touched, and one setstreaming. Mirroring a
// 4867-sample history one call at a time cost all of that per reading.
static jlong ensureSensorShellInternal(const char *str, jlong startTimeSec,
                                       size_t minimumRecords);

static jint addGlucoseStreamBatchWithRawTempInternal(
    JNIEnv *env, jlongArray timestamps, jfloatArray glucoses,
    jfloatArray raws, jfloatArray temperatures, jstring sensorId, bool primaryIsResolved,
    bool wearPeerImport = false, bool forceOnlyMissing = false,
    jintArray trends = nullptr, jlong sourceOrigin = 0, bool repairOnly = false) {
  if (!sensors || !timestamps || !glucoses || !raws || !temperatures ||
      !sensorId)
    return 0;
  const jsize count = env->GetArrayLength(timestamps);
  if (count <= 0 || env->GetArrayLength(glucoses) != count ||
      env->GetArrayLength(raws) != count ||
      env->GetArrayLength(temperatures) != count ||
      (trends && env->GetArrayLength(trends) != count))
    return 0;

  std::vector<jint> trendValues;
  if (trends) {
    trendValues.resize(count);
    env->GetIntArrayRegion(trends, 0, count, trendValues.data());
  }
  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  jlong *timeValues = env->GetLongArrayElements(timestamps, nullptr);
  jfloat *glucoseValues = env->GetFloatArrayElements(glucoses, nullptr);
  jfloat *rawValues = env->GetFloatArrayElements(raws, nullptr);
  jfloat *temperatureValues = env->GetFloatArrayElements(temperatures, nullptr);
  if (!str || !timeValues || !glucoseValues || !rawValues ||
      !temperatureValues) {
    if (temperatureValues)
      env->ReleaseFloatArrayElements(temperatures, temperatureValues, JNI_ABORT);
    if (rawValues)
      env->ReleaseFloatArrayElements(raws, rawValues, JNI_ABORT);
    if (glucoseValues)
      env->ReleaseFloatArrayElements(glucoses, glucoseValues, JNI_ABORT);
    if (timeValues)
      env->ReleaseLongArrayElements(timestamps, timeValues, JNI_ABORT);
    if (str)
      env->ReleaseStringUTFChars(sensorId, str);
    return 0;
  }

  jint stored = 0;
  jlong firstTimestamp = 0;
  for (jsize index = 0; index < count && firstTimestamp <= 0; ++index)
    firstTimestamp = timeValues[index];
  // Classification, shell initialization and import are atomic with local
  // writes. A Kotlin ownership check followed by a JNI write leaves a race.
  std::unique_lock<std::recursive_mutex> importing(SensorGlucoseData::pollWriteMutex(),
                                                  std::defer_lock);
  bool protectLocalHistory = forceOnlyMissing;
  bool localSource = false;
  bool recordWearPrecision = false;
#ifdef WEAROS
  const bool managed = isManagedDirectStreamSensorId(env, str);
  localSource = !wearPeerImport && managed;
  recordWearPrecision = wearPeerImport;
#endif
  SensorGlucoseData *hist = nullptr;
  if (wearPeerImport) {
    importing.lock();
    hist = sensors->getSensorData(str);
    if (!hist)
      hist = sensors->gethistshort(str);
    if (hist && hist->error())
      hist = nullptr;
    const bool aidex = hist ? hist->isAiDex() : std::string_view(str).starts_with("X-");
    const bool hasSamples = hist && hist->pollcount() > 0;
    const bool temporaryOrigin = hist && hist->hasTemporaryStreamOrigin();
    const jlong establishedOrigin = hist && !temporaryOrigin ? hist->getstarttime() : 0;
#ifdef WEAROS
    if (hist) {
      const bool legacyMirror = !managed && hist->isMirrorShell() &&
                                hist->getinfo()->managedFamilyCode() == 0;
      protectLocalHistory |= hist->wearHistoryOrigin.protectsExisting(
          hist->getsensordir(), hasSamples, legacyMirror);
    }
#endif
    // Abbott BLE IDs are not elapsed-minute indices. A populated store with
    // no origin also has no grid on which this writer can safely place data.
    // AiDex BLE can reset its origin and rounds slots differently from this
    // writer. Keep optional repair off its grid and let pending local setup
    // establish its own origin before accepting ordinary history.
    if ((hist && hist->isLibre2() && hist->hasLibrePatchInfo()) ||
        (hasSamples && !establishedOrigin) ||
        (aidex && (repairOnly || (temporaryOrigin && protectLocalHistory)))) {
      hist = nullptr;
    } else if ((!protectLocalHistory || temporaryOrigin) && firstTimestamp > 0 &&
               (!repairOnly || !establishedOrigin)) {
      // The sender's hint and the fallback are only for new origins. Passing
      // an older origin to the shell initializer would reindex existing polls.
      const jlong originHint = aidex ? 0 : sourceOrigin;
      const jlong start = establishedOrigin ? establishedOrigin
          : originHint > 0 && originHint <= firstTimestamp ? originHint
          : std::max<jlong>(1, firstTimestamp - 3600);
      // A fresh generic mirror normally has at least 15 days of minute slots.
      // Reserving history before its first tail must leave it comparable
      // headroom for future live samples. Existing mappings never resize here.
      size_t minimumRecords = 0;
      if (!establishedOrigin && originHint > 0 && firstTimestamp - start > 3600) {
        const auto reservedMinutes = std::min<jlong>((firstTimestamp - start) / 60, 4 * 24 * 60);
        minimumRecords = 15 * 24 * 60 + static_cast<size_t>(reservedMinutes);
      }
      hist = reinterpret_cast<SensorGlucoseData *>(ensureSensorShellInternal(
          str, start, minimumRecords));
#ifdef WEAROS
      // Preserve unknown provenance on legacy mirrors, even when their shape
      // permits revisions. A populated store is never relabeled peer-only.
      // A pre-created temporary shell can be waiting for its local driver.
      // Receiving its first history does not prove that the store is peer-only.
      if (hist && !protectLocalHistory && !hasSamples && !temporaryOrigin &&
          !hist->wearHistoryOrigin.markPeerOnly(hist->getsensordir())) {
        LOGGER("cannot persist peer-only Wear history provenance for %s\n", str);
        hist = nullptr;
      }
#endif
    }
  } else {
    hist = ensureDirectStreamShellForId(str, 0);
  }
  if (hist) {
    if (!protectLocalHistory)
      seedDirectStreamStateIfMissing(hist, firstTimestamp);
    int rewindFrom = -1;
    for (jsize index = 0; index < count; ++index) {
      // The shell's existing grid is authoritative. A sample before its
      // origin cannot be represented without remapping existing samples.
      if (wearPeerImport && timeValues[index] < hist->getstarttime())
        continue;
      if (storeGlucoseStreamSample(
              hist, str, timeValues[index], glucoseValues[index],
              rawValues[index], temperatureValues[index], true, true, true,
              &rewindFrom, primaryIsResolved, protectLocalHistory || repairOnly, localSource,
              trends ? trendValues[index] : 0, recordWearPrecision)) {
        ++stored;
      }
    }
    if (rewindFrom >= 0 && backup) {
      hist->backstream(rewindFrom);
      hist->backhistory(rewindFrom);
    }
    if (stored > 0 && !protectLocalHistory)
      setstreaming(hist);
    if (!protectLocalHistory && !repairOnly && stored < count) {
      LOGGER("native mirror %s stored=%d/%d start=%u polls=%d capacity=%zu\n",
             str, stored, count, hist->getstarttime(), hist->pollcount(),
             hist->pollStorageCapacity());
    }
  }

  env->ReleaseFloatArrayElements(temperatures, temperatureValues, JNI_ABORT);
  env->ReleaseFloatArrayElements(raws, rawValues, JNI_ABORT);
  env->ReleaseFloatArrayElements(glucoses, glucoseValues, JNI_ABORT);
  env->ReleaseLongArrayElements(timestamps, timeValues, JNI_ABORT);
  env->ReleaseStringUTFChars(sensorId, str);
  return stored;
}

extern "C" JNIEXPORT jint JNICALL fromjava(importWearGlucoseStreamBatchWithRawTemp)(
    JNIEnv *env, jclass, jlongArray timestamps, jfloatArray glucoses,
    jfloatArray raws, jfloatArray temperatures, jstring sensorId, jboolean localOwner,
    jlong sourceOrigin, jboolean repairOnly) {
  return addGlucoseStreamBatchWithRawTempInternal(env, timestamps, glucoses, raws,
                                                 temperatures, sensorId, false, true, localOwner,
                                                 nullptr, sourceOrigin, repairOnly);
}

extern "C" JNIEXPORT jint JNICALL fromjava(addGlucoseStreamBatchWithRawTemp)(
    JNIEnv *env, jclass, jlongArray timestamps, jfloatArray glucoses,
    jfloatArray raws, jfloatArray temperatures, jstring sensorId) {
  return addGlucoseStreamBatchWithRawTempInternal(env, timestamps, glucoses, raws,
                                                 temperatures, sensorId, false);
}

extern "C" JNIEXPORT jint JNICALL fromjava(addGlucoseStreamBatchWithTrend)(
    JNIEnv *env, jclass, jlongArray timestamps, jfloatArray glucoses,
    jfloatArray raws, jfloatArray temperatures, jintArray trends, jstring sensorId) {
  return addGlucoseStreamBatchWithRawTempInternal(env, timestamps, glucoses, raws,
                                                 temperatures, sensorId, false, false,
                                                 false, trends);
}

extern "C" JNIEXPORT jint JNICALL fromjava(addResolvedGlucoseStreamBatchWithRawTemp)(
    JNIEnv *env, jclass, jlongArray timestamps, jfloatArray glucoses,
    jfloatArray raws, jfloatArray temperatures, jstring sensorId) {
  return addGlucoseStreamBatchWithRawTempInternal(env, timestamps, glucoses, raws,
                                                 temperatures, sensorId, true);
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(addGlucoseStreamWithRawTemp)(
    JNIEnv *env, jclass cl, jlong timestamp, jfloat glucose, jfloat rawGlucose,
    jfloat temperatureC, jstring sensorId) {
  return addGlucoseStreamInternal(env, timestamp, glucose, rawGlucose,
                                  temperatureC, sensorId, true, true)
             ? JNI_TRUE
             : JNI_FALSE;
}

static jlong ensureSensorShellInternal(const char *str, jlong startTimeSec,
                                       size_t minimumRecords) {
  const std::lock_guard<std::recursive_mutex> writing(SensorGlucoseData::pollWriteMutex());
  SensorGlucoseData *hist =
      ensureDirectStreamShellForId(str, static_cast<uint32_t>(startTimeSec),
                                   minimumRecords);
  if (!hist || hist->error()) {
    return 0LL;
  }
  seedDirectStreamStateIfMissing(hist, static_cast<time_t>(startTimeSec));

  hist->clearSensorError();
  const int ind = hist->sensorIndex;
  // A Dexcom's slots are counted from the start the sensor reported; the
  // guess WearSync2 passes (first mirrored reading minus an hour) must not
  // move it, or mirrored and direct readings land on different slots.
  if (hist->isDexcom())
    startTimeSec = 0;
  if (auto *sens = sensors->getsensor(ind)) {
    sens->reactivateFromData();
    if (startTimeSec > 0 &&
        (sens->starttime == 0 ||
         static_cast<uint32_t>(startTimeSec) < sens->starttime)) {
      sens->starttime = static_cast<uint32_t>(startTimeSec);
    }
  }
  if (auto *info = hist->getinfo()) {
    if (startTimeSec > 0 &&
        (info->starttime == 0 ||
         static_cast<uint32_t>(startTimeSec) < info->starttime)) {
      info->setStreamStart(static_cast<uint32_t>(startTimeSec));
      syncListStarttime(hist, static_cast<uint32_t>(startTimeSec));
    }
  }

  return reinterpret_cast<jlong>(hist);
}

extern "C" JNIEXPORT jlong JNICALL fromjava(ensureSensorShell)(
    JNIEnv *env, jclass cl, jstring sensorId, jlong startTimeSec) {
  if (!sensors || !sensorId)
    return 0LL;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return 0LL;
  const jlong result = ensureSensorShellInternal(str, startTimeSec, 0);
  env->ReleaseStringUTFChars(sensorId, str);
  return result;
}

extern "C" JNIEXPORT jlong JNICALL fromjava(ensureSensorShellWithCapacity)(
    JNIEnv *env, jclass cl, jstring sensorId, jlong startTimeSec,
    jint minimumRecords) {
  if (!sensors || !sensorId || minimumRecords <= 0)
    return 0LL;
  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  if (!str)
    return 0LL;
  const jlong result = ensureSensorShellInternal(
      str, startTimeSec, static_cast<size_t>(minimumRecords));
  env->ReleaseStringUTFChars(sensorId, str);
  return result;
}

// Set the wear duration (days) for a direct-stream sensor (e.g. Ottai) by id. The
// AiDex helper aidexSetWearDays takes an aidexstream* and cannot be reused here —
// direct-stream sensors are plain SensorGlucoseData*. Writes info->wearduration2
// (minutes) so officialendtime()/expectedEndTime() and getmaxtime() reflect the
// real activated life.
extern "C" JNIEXPORT void JNICALL fromjava(setSensorWearDays)(
    JNIEnv *env, jclass cl, jstring sensorId, jint days) {
  // wearduration2 is uint16_t minutes, so past 45 days the product wraps into a
  // lifetime shorter than the sensor's; a garbage value must not land at all.
  constexpr const jint maxweardays = 0xFFFF / (24 * 60);
  if (!sensors || !sensorId || days <= 0 || days > maxweardays)
    return;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return;
  sensors->setWearDays(str, days);
  env->ReleaseStringUTFChars(sensorId, str);
}

// Record which managed driver family owns a direct-stream shell, so a phone that
// only receives the sensor over Clone can still say what it is. Written by the
// driver that holds the sensor; read anywhere a dataptr is in hand.
extern "C" JNIEXPORT void JNICALL fromjava(setSensorManagedFamily)(
    JNIEnv *env, jclass cl, jstring sensorId, jint code) {
  if (!sensors || !sensorId || code < 0 ||
      code > static_cast<jint>(SensorGlucoseData::Info::maxManagedFamilyCode))
    return;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return;
  if (SensorGlucoseData *hist = ensureDirectStreamShellForId(str, 0)) {
    if (!hist->error()) {
      if (auto *info = hist->getinfo()) {
        if (info->managedFamilyCode() != static_cast<unsigned>(code)) {
          info->setManagedFamilyCode(static_cast<unsigned>(code));
          LOGGER("setSensorManagedFamily: %s family=%d\n", str, code);
        }
      }
    }
  }
  env->ReleaseStringUTFChars(sensorId, str);
}

// The activation the Libre 3 driver counts lifeCount from, so the LibreView
// upload can number five-minute history the way the sensor does. Only a
// managed Libre 3 shell takes it (SensorGlucoseData::managedLibre3Activation).
extern "C" JNIEXPORT void JNICALL fromjava(setManagedLibre3Activation)(
    JNIEnv *env, jclass cl, jstring sensorId, jlong activationSec) {
  if (!sensors || !sensorId || activationSec <= 0 || activationSec > UINT32_MAX)
    return;
  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  if (!str)
    return;
  if (SensorGlucoseData *hist = sensors->getSensorData(str)) {
    if (!hist->error() && hist->isManagedLibre3()) {
      auto *info = hist->getinfo();
      if (info->libreStarttime != static_cast<uint32_t>(activationSec)) {
        info->libreStarttime = static_cast<uint32_t>(activationSec);
        LOGGER("setManagedLibre3Activation: %s %lld\n", str, (long long)activationSec);
      }
    }
  }
  env->ReleaseStringUTFChars(sensorId, str);
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(setSensorViewMode)(
    JNIEnv *env, jclass cl, jstring sensorId, jint mode) {
  if (!sensors || !sensorId || mode < 0 || mode > 3)
    return JNI_FALSE;
  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  if (!str)
    return JNI_FALSE;
  // Exact identity only: do not create a shell or change a sensor sharing a suffix.
  const int index = sensors->sensorindex(str);
  env->ReleaseStringUTFChars(sensorId, str);
  auto *hist = index >= 0 ? sensors->getSensorData(index) : nullptr;
  if (!hist || hist->error() || !hist->getinfo())
    return JNI_FALSE;
  hist->getinfo()->viewMode = mode;
  return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL fromjava(getSensorManagedFamily)(
    JNIEnv *env, jclass cl, jlong dataptr) {
  if (!dataptr)
    return 0;
  const SensorGlucoseData *hist = reinterpret_cast<streamdata *>(dataptr)->hist;
  if (!hist)
    return 0;
  const auto *info = hist->getinfo();
  return info ? static_cast<jint>(info->managedFamilyCode()) : 0;
}

extern "C" JNIEXPORT jint JNICALL fromjava(getSensorStreamCapacity)(
    JNIEnv *env, jclass cl, jstring sensorId) {
  if (!sensors || !sensorId) return 0;
  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  if (!str) return 0;
  // Use the writer's lookup order. Managed callbacks can pass the native
  // short name returned by activeSensors(), not just the full directory name.
  auto *hist = sensors->getSensorData(str);
  if (!hist)
    hist = sensors->gethistshort(str);
  env->ReleaseStringUTFChars(sensorId, str);
  return hist && !hist->error() ? static_cast<jint>(hist->pollStorageCapacity()) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(hasSensorStreamCapacity)(
    JNIEnv *env, jclass cl, jstring sensorId, jint minimumRecords) {
  if (!sensors || !sensorId || minimumRecords <= 0)
    return JNI_FALSE;
  const char *str = env->GetStringUTFChars(sensorId, nullptr);
  if (!str)
    return JNI_FALSE;
  SensorGlucoseData *hist = ensureDirectStreamShellForId(str, 0);
  const bool usable = hist && !hist->error();
  const bool ready = usable &&
      hist->pollStorageCapacity() >= static_cast<size_t>(minimumRecords);
  if (!ready) {
    LOGGER("native stream capacity unavailable for %s: required=%d capacity=%zu "
           "start=%u polls=%d\n", str, minimumRecords,
           usable ? hist->pollStorageCapacity() : 0,
           usable ? hist->getstarttime() : 0, usable ? hist->pollcount() : 0);
  }
  env->ReleaseStringUTFChars(sensorId, str);
  return ready ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL fromjava(rebaseDirectStreamWindow)(
    JNIEnv *env, jclass cl, jstring sensorId, jlong startTimeSec) {
  if (!sensors || !sensorId || startTimeSec <= 0)
    return;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return;

  if (SensorGlucoseData *hist =
          ensureDirectStreamShellForId(str, static_cast<uint32_t>(startTimeSec))) {
    seedDirectStreamStateIfMissing(hist, static_cast<time_t>(startTimeSec));
    if (!hist->error()) {
      hist->rebaseDirectStreamWindow(static_cast<uint32_t>(startTimeSec));
      syncListStarttime(hist, static_cast<uint32_t>(startTimeSec));
    }
  }

  env->ReleaseStringUTFChars(sensorId, str);
}

extern "C" JNIEXPORT void JNICALL
fromjava(addRawGlucoseStream)(JNIEnv *env, jclass cl, jlong timestamp,
                              jfloat rawGlucose, jstring sensorId) {
  if (!sensors || !sensorId)
    return;
  const char *str = env->GetStringUTFChars(sensorId, NULL);
  if (!str)
    return;

  if (timestamp > 0) {
    if (SensorGlucoseData *hist = ensureDirectStreamShellForId(str, 0)) {
      if (hist->error()) {
        env->ReleaseStringUTFChars(sensorId, str);
        return;
      }
      seedDirectStreamStateIfMissing(hist, timestamp);
      auto *info = hist->getinfo();
      if (!info) {
        env->ReleaseStringUTFChars(sensorId, str);
        return;
      }

      uint32_t start = info->starttime;
      if (!start && timestamp > 3600) {
        start = timestamp - 3600;
        info->starttime = start;
        syncListStarttime(hist, start);
      }

      int lifeCount = 0;
      if (start > 0 && timestamp >= start) {
        lifeCount = (timestamp - start) / 60;
      }

      if (hist->validPollIndex(lifeCount) && hist->hasStreamID(lifeCount)) {
        const ScanData &preserved = hist->getPollsData()[lifeCount];
        int preservedAuto = preserved.g;
        uint16_t preservedTemp = hist->getTempForPoll(lifeCount);
        int rawVal = 0;
        if (rawGlucose > 0) {
          rawVal = compactRawMgdl(rawGlucose);
        } else {
          const RawData *rawbuf = hist->getRawPollsData();
          if (rawbuf) {
            rawVal = rawbuf[lifeCount].raw;
          }
        }
        // See addGlucoseStreamInternal(): derive rather than storing a fake flat 0.0f.
        const float change = derivechangeforsample(hist->getPollsData(), 0, lifeCount,
                                                   preserved.getmgdL(), timestamp,
                                                   preserved.hasResolvedGlucose());
        hist->savepollallIDs<60>(timestamp, lifeCount, preservedAuto, 0, change,
                                 rawVal, preservedTemp);
        if (backup) {
          // See addGlucoseStream(): raw-lane rewrites need the same mirror
          // resend range so follower Room data can be corrected too.
          hist->backstream(lifeCount);
          hist->backhistory(lifeCount);
        }
        setstreaming(hist);
      }
    }
  }
  env->ReleaseStringUTFChars(sensorId, str);
}

extern double calibrateNow(const SensorGlucoseData *sens,
                           const ScanData &value);

using HistorySamples = std::map<jlong, std::pair<jlong, jlong>>;

// Libre 1/2 keep two signals: the minute BLE stream in polls and the sensor's
// own 15-minute history (FRAM via NFC, or the history values a BLE packet
// carries) in historydata -- Abbott's smoothed answer, ~16 minutes late. They
// are exported as the two lanes Data mode switches between: Auto is the
// stream, Raw is the history, paired by the sensor's minute id. Libre has no
// other raw lane here. AiDex native shells are Libre 2 by elimination;
// exclude them.
static bool hasLibreHistoryLane(const SensorGlucoseData *hist) {
  // Managed drivers' shells keep their own raw lane in rawpolls.
  return hist->isLibre2() && !hist->isAiDex() && hist->hasLibrePatchInfo();
}

// A history point with a stream reading this close on *both* sides is
// covered by the stream. Anywhere else it is the Auto line's only answer: in a
// stream gap, which is what NFC-only use and BLE dropouts need, and at a gap's
// edge, where dropping it would leave the line's last stream reading and the
// next history point further apart than the chart's 17-minute gap rule.
static constexpr uint32_t kStreamCoversHistorySec = 5 * 60;

static std::vector<uint32_t> streamTimes(const SensorGlucoseData *hist) {
  std::vector<uint32_t> times;
  for (const auto &item : hist->getPolldata()) {
    if (item.valid())
      times.push_back(item.t);
  }
  std::sort(times.begin(), times.end());
  return times;
}

static bool coveredByStream(const std::vector<uint32_t> &times, uint32_t t) {
  // First stream reading at or after t, and the last one at or before it.
  const auto after = std::lower_bound(times.begin(), times.end(), t);
  if (after != times.end() && *after == t)
    return true;
  const bool coveredAfter =
      after != times.end() && *after - t <= kStreamCoversHistorySec;
  const bool coveredBefore =
      after != times.begin() && t - *(after - 1) <= kStreamCoversHistorySec;
  return coveredBefore && coveredAfter;
}

// The stored history value in JNI units (mg/dL * 10), through the same native
// calibration appendPollHistory gives the stream, so the two lanes differ by
// what the sensor reported rather than by which of them was calibrated.
static jlong calibratedHistoryValue(const SensorGlucoseData *hist,
                                    const Glucose *item) {
  const double cali =
      calibrateNow(hist, item->gettime(), item->getsputnik() / 10.0);
  return !isnan(cali) ? (jlong)(cali * 10) : (jlong)item->getsputnik();
}

// Minute ids that hold a valid stream reading, ascending.
static std::vector<int> streamIds(const SensorGlucoseData *hist) {
  std::vector<int> ids;
  for (const auto &item : hist->getPolldata()) {
    if (item.valid())
      ids.push_back(item.id);
  }
  std::sort(ids.begin(), ids.end());
  return ids;
}

// Clock minutes (time / 60) that hold a valid stream reading, ascending. Room
// keeps one row per clock minute, so a history value with no stream reading at
// its own id but one in its clock minute -- the two writers' second offsets
// differ -- has to ride on that reading's row or one of the two lanes is lost.
static std::vector<uint32_t> streamClockMinutes(const SensorGlucoseData *hist) {
  std::vector<uint32_t> minutes;
  for (const auto &item : hist->getPolldata()) {
    if (item.valid())
      minutes.push_back(item.t / 60);
  }
  std::sort(minutes.begin(), minutes.end());
  return minutes;
}

// Each stream reading's History: the value stored for its own minute id, or
// else one stored for a missed id that lands in its clock minute.
struct LibreHistoryPairs {
  std::map<int, jlong> byId;
  std::map<uint32_t, jlong> byClockMinute;
};

static LibreHistoryPairs historyPairs(const SensorGlucoseData *hist) {
  LibreHistoryPairs pairs;
  const std::vector<int> streamed = streamIds(hist);
  const int start = std::max(0, hist->getstarthistory());
  const int end = std::min(hist->getAllendhistory(), hist->maxpos());
  for (int pos = start; pos < end; ++pos) {
    const Glucose *item = hist->getglucose(pos);
    if (!item->valid())
      continue;
    const jlong value = calibratedHistoryValue(hist, item);
    if (std::binary_search(streamed.begin(), streamed.end(), (int)item->getid()))
      pairs.byId[(int)item->getid()] = value;
    else
      pairs.byClockMinute[item->gettime() / 60] = value;
  }
  return pairs;
}

// Compose reads Room, while Libre NFC history is stored in historydata rather
// than polls. Export that 15-minute history so an NFC scan can populate the
// dashboard instead of only reaching native followers/LibreView. For Libre
// 1/2 a value whose minute id or clock minute the stream also has is exported
// with that stream reading (see appendPollHistory); the rest carry the history
// in the Raw lane, and in the Auto lane too where no stream reading is near
// enough to stand for it.
static void appendStoredHistory(const SensorGlucoseData *hist, jlong starttime,
                                HistorySamples &samples) {
  // Dexcom historydata contains saveDexFuture forecasts, including forecasts
  // whose timestamps are now in the past. Actual readings/backfill live in polls.
  // Keep this independent of the graph's prediction visibility setting.
  if (hist->isDexcom())
    return;

  const bool libreLanes = hasLibreHistoryLane(hist);
  const std::vector<uint32_t> stream =
      libreLanes ? streamTimes(hist) : std::vector<uint32_t>{};
  const std::vector<int> streamed =
      libreLanes ? streamIds(hist) : std::vector<int>{};
  const std::vector<uint32_t> streamMinutes =
      libreLanes ? streamClockMinutes(hist) : std::vector<uint32_t>{};
  const int start = std::max(0, hist->getstarthistory());
  const int end = std::min(hist->getAllendhistory(), hist->maxpos());
  for (int pos = start; pos < end; ++pos) {
    const Glucose *item = hist->getglucose(pos);
    if (!item->valid() || item->gettime() <= starttime)
      continue;
    if (!libreLanes) {
      samples[item->gettime()] = {(jlong)item->getsputnik(), 0};
      continue;
    }
    if (std::binary_search(streamed.begin(), streamed.end(),
                           (int)item->getid()) ||
        std::binary_search(streamMinutes.begin(), streamMinutes.end(),
                           item->gettime() / 60))
      continue;
    const jlong value = calibratedHistoryValue(hist, item);
    const bool covered = coveredByStream(stream, item->gettime());
    samples[item->gettime()] = {covered ? 0 : value, value};
  }
}

static bool rawOnlyPollValid(const ScanData &item, uint16_t rawVal,
                             jlong starttime) {
  return rawVal > 0 && item.t > starttime && item.id >= 0 &&
         item.t > 1598911200u && item.t < 2145909600u;
}

static void appendPollHistory(const SensorGlucoseData *hist, jlong starttime,
                              HistorySamples &samples) {
  static const double convfactordL = 18.0182;
  // Libre 1/2: the Raw lane is the sensor's history at the poll's own minute.
  // rawpolls holds only the uncompensated NFC trend minutes (saveScanTrend),
  // which are neither the stream nor the history and stay out of both lanes.
  const bool libreLanes = hasLibreHistoryLane(hist);
  const LibreHistoryPairs history =
      libreLanes ? historyPairs(hist) : LibreHistoryPairs{};

  // Snapshot polls, rawpolls, and optional Wear peer precision atomically under
  // pollWriteMutex() (leaf lock), then run calibrateNow() outside the lock.
  struct PollSnapshotItem {
    ScanData item;
    uint16_t rawVal;
    WearPrecisionEntry precision;
    bool autoValid;
  };
  std::vector<PollSnapshotItem> snapshot;
  {
    const std::lock_guard<std::recursive_mutex> reading(
        SensorGlucoseData::pollWriteMutex());
    auto polls = hist->getPolldata();
    const ScanData *pollsBase = hist->beginpolls();
    const bool hasWearPrecision =
        hist->wearSyncedPrecision.openExisting(hist->getsensordir());
    for (const auto &item : polls) {
      const uint16_t rawVal = libreLanes ? 0 : hist->getRawForPoll(&item);
      const bool autoValid = item.valid();
      if ((!autoValid || item.t <= starttime) &&
          !rawOnlyPollValid(item, rawVal, starttime)) {
        continue;
      }
      WearPrecisionEntry precision{0, 0, 0};
      if (hasWearPrecision && pollsBase) {
        const ptrdiff_t slot = &item - pollsBase;
        if (slot >= 0) {
          precision = hist->wearSyncedPrecision.readSlot(static_cast<int>(slot));
        }
      }
      snapshot.push_back({item, rawVal, precision, autoValid});
    }
  }

  for (const auto &snap : snapshot) {
    const ScanData &item = snap.item;
    const uint16_t rawVal = snap.rawVal;
    const bool autoValid = snap.autoValid;

    jlong valAuto = 0;
    if (autoValid) {
      double cali = calibrateNow(hist, item);
      if (!isnan(cali)) {
        valAuto = (jlong)(cali * 10);
      } else if (WearSyncedPrecision::matchesAuto(snap.precision, item.t,
                                                  item.getmgdL())) {
        valAuto = (jlong)snap.precision.autoMgdl10;
      } else {
        valAuto = (jlong)item.getmgdL() * 10;
      }
    }

    jlong valRaw = rawVal > 0 ? (jlong)(rawVal * convfactordL) : 0;
    if (libreLanes) {
      valRaw = 0;
      if (autoValid) {
        const auto byId = history.byId.find(item.id);
        const auto byMinute = history.byClockMinute.find(item.t / 60);
        if (byId != history.byId.end())
          valRaw = byId->second;
        else if (byMinute != history.byClockMinute.end())
          valRaw = byMinute->second;
      }
    } else if (rawVal > 0 &&
               WearSyncedPrecision::matchesRaw(snap.precision, item.t, rawVal,
                                               convfactordL)) {
      valRaw = (jlong)snap.precision.rawMgdl10;
    }

    // BLE polls are the highest-resolution source and win exact timestamp
    // collisions with NFC history or scans.
    samples[item.t] = {valAuto, valRaw};
  }
}

static void appendScanHistory(const SensorGlucoseData *hist, jlong starttime,
                              HistorySamples &samples) {
  const auto scans = hist->getScandata();
  const bool libreLanes = hasLibreHistoryLane(hist);
  for (const auto &item : scans) {
    if (!item.valid() || item.t <= starttime)
      continue;

    const double cali = calibrateNow(hist, item);
    const jlong valAuto = !isnan(cali) ? (jlong)(cali * 10) : (jlong)item.getmgdL() * 10;

    // Scans have no dedicated raw lane like rawpolls.dat. Assignment is
    // intentional: a scan is a newer source than the periodic history point.
    // Libre 1/2: Room keeps one row per clock minute, so a history value
    // appendStoredHistory left in the scan's minute rides on the scan row,
    // or Room would keep one of the two and lose the other lane.
    jlong valRaw = 0;
    if (libreLanes) {
      const jlong minuteStart = (jlong)(item.t / 60) * 60;
      for (auto it = samples.lower_bound(minuteStart);
           it != samples.end() && it->first < minuteStart + 60;) {
        if (it->second.second > 0) {
          valRaw = it->second.second;
          it = samples.erase(it);
        } else {
          ++it;
        }
      }
    }
    samples[item.t] = {valAuto, valRaw};
  }
}

static jlongArray historySamplesToJava(JNIEnv *env,
                                       const HistorySamples &samples) {
  if (samples.empty())
    return nullptr;

  std::vector<jlong> result;
  result.reserve(samples.size() * 3);
  for (const auto &[time, values] : samples) {
    result.push_back(time);
    result.push_back(values.first);
    result.push_back(values.second);
  }

  jlongArray jresult = env->NewLongArray(result.size());
  env->SetLongArrayRegion(jresult, 0, result.size(), result.data());
  return jresult;
}

extern "C" JNIEXPORT jlongArray JNICALL
fromjava(getGlucoseHistory)(JNIEnv *env, jclass cl, jlong starttime) {
  // Use the user-selected main sensor instead of getlaststream() which picks
  // whichever sensor updated most recently — causing cross-sensor
  // contamination.
  const int mainIdx = sensors->infoblockptr()->current;
  const SensorGlucoseData *hist =
      (mainIdx >= 0) ? sensors->getSensorData(mainIdx) : nullptr;

  if (!hist)
    return nullptr;

  HistorySamples samples;
  appendStoredHistory(hist, starttime, samples);
  appendScanHistory(hist, starttime, samples);
  appendPollHistory(hist, starttime, samples);
  return historySamplesToJava(env, samples);
}

/**
 * Multi-sensor variant: get glucose history for a SPECIFIC sensor by its short
 * name. Unlike getGlucoseHistory() which always reads infoblockptr()->current,
 * this allows the Kotlin layer to sync ALL sensors into Room DB individually.
 *
 * Returns the same format: [time_sec, auto_mgdl*10, raw_mgdl*10, ...]
 * Returns an empty array when the record was opened but holds no samples
 * in the window, and null only when the sensor is not found or its files
 * cannot be opened/mapped — callers must not read a failed open as a
 * genuinely empty history.
 */
extern "C" JNIEXPORT jlongArray JNICALL fromjava(getGlucoseHistoryForSensor)(
    JNIEnv *env, jclass cl, jstring sensorName, jlong starttime) {
  if (!sensorName)
    return nullptr;

  const char *name = env->GetStringUTFChars(sensorName, NULL);
  if (!name)
    return nullptr;

  // Try full name first, then short name
  SensorGlucoseData *hist = sensors->getSensorData(name);
  if (!hist)
    hist = sensors->gethistshort(name);

  env->ReleaseStringUTFChars(sensorName, name);

  if (!hist)
    return nullptr;

  HistorySamples samples;
  appendStoredHistory(hist, starttime, samples);
  appendScanHistory(hist, starttime, samples);
  appendPollHistory(hist, starttime, samples);
  if (samples.empty())
    return env->NewLongArray(0);
  return historySamplesToJava(env, samples);
}

/**
 * The sensor's own history as a lane of its own: [time_sec, mgdl*10, ...],
 * every stored point after [starttime], whether or not the stream covers it.
 * Null for anything but a Libre 1/2 with history.
 */
extern "C" JNIEXPORT jlongArray JNICALL fromjava(getSensorHistoryLane)(
    JNIEnv *env, jclass cl, jstring sensorName, jlong starttime) {
  if (!sensors || !sensorName)
    return nullptr;

  const char *name = env->GetStringUTFChars(sensorName, NULL);
  if (!name)
    return nullptr;

  const SensorGlucoseData *hist = sensors->getSensorData(name);
  if (!hist)
    hist = sensors->gethistshort(name);

  env->ReleaseStringUTFChars(sensorName, name);

  if (!hist || hist->error() || !hasLibreHistoryLane(hist))
    return nullptr;

  std::vector<jlong> result;
  const int start = std::max(0, hist->getstarthistory());
  const int end = std::min(hist->getAllendhistory(), hist->maxpos());
  if (end > start)
    result.reserve((end - start) * 2);
  for (int pos = start; pos < end; ++pos) {
    const Glucose *item = hist->getglucose(pos);
    if (!item->valid() || item->gettime() <= starttime)
      continue;
    result.push_back(item->gettime());
    result.push_back(calibratedHistoryValue(hist, item));
  }
  if (result.empty())
    return nullptr;

  jlongArray jresult = env->NewLongArray(result.size());
  if (jresult)
    env->SetLongArrayRegion(jresult, 0, result.size(), result.data());
  return jresult;
}

// Whether the sensor's two lanes are its Stream and its own History -- the
// question the export answers -- for a card that cannot tell a Libre received
// over Clone from anything else.
extern "C" JNIEXPORT jboolean JNICALL fromjava(hasSensorHistoryLane)(
    JNIEnv *env, jclass cl, jlong dataptr) {
  if (!dataptr)
    return false;
  const SensorGlucoseData *hist = reinterpret_cast<streamdata *>(dataptr)->hist;
  return hist && !hist->error() && hasLibreHistoryLane(hist);
}

jlong glucoseback(uint32_t nu, uint32_t glval, float drate,
                  SensorGlucoseData *hist) {
  if (!glval)
    return 0LL;
  hist->setbluetoothOn(1);
  auto res = glucoselong(nu, glval, drate, hist);
  hist->waiting = false;
  return res;
}

extern void wakeuploader();

extern void wakestreamuploader();
extern void wakelibrecurrent();
static void wakelibreviewwithcurrent() {
#if !defined(WEAROS) && !defined(TESTMENU)
  if (settings->data()->LibreCurrentOnly) {
    LOGAR("wakelibrecurrent()");
    wakelibrecurrent();
  } else {
    LOGAR("!LibreCurrentOnly");
  }
#endif
}
void wakewithcurrent() {
  wakeclarity();
  wakestreamuploader();
  wakelibreviewwithcurrent();
}
// A managed driver's live reading, for LibreView's "send each current reading".
extern "C" JNIEXPORT void JNICALL
fromjava(wakeLibreviewForLiveReading)(JNIEnv *env, jclass cl) {
  wakelibreviewwithcurrent();
}
extern "C" JNIEXPORT jlong JNICALL fromjava(processTooth)(
    JNIEnv *envin, jclass cl, jlong dataptr, jbyteArray bluetoothdata) {
  //    setbuffer(mystatus);
  setthreadname("processTooth");
  LOGGER("processTooth %ld\n", syscall(SYS_gettid));
  libre2stream *sdata = reinterpret_cast<libre2stream *>(dataptr);

  //    jint index=sdata->index;
  data_t *bluedata = fromjbyteArray(envin, bluetoothdata);
  uint32_t nu = time(NULL);
  sdata->hist->lastPacketTime = nu;
#ifndef NORAWSTREAM
  const struct iovec iov[2]{
      {reinterpret_cast<void *>(&nu), sizeof(nu)},
      {reinterpret_cast<void *>(bluedata->data()), (size_t)bluedata->size()}};
  writev(sdata->blueuit, iov, 2);
  /*  write(sdata->blueuit,reinterpret_cast<const char *>(&nu),sizeof(nu));
    write(sdata->blueuit,bluedata->data(),bluedata->size()); */
#endif
  //    scanstate *newstate=new scanstate(sdata->hist->getsensordir(),nu);
  scanstate *newstate = new scanstate(defaultscanstate);
  const AlgorithmResults *algres = sdata->processTooth(bluedata, newstate, nu);

  data_t::deleteex(bluedata);
  //    delete newstate;
  if (algres == ALGDUP_VALUE) {
    delete newstate;
    return 1LL;
  }
  if (algres == ALGNO_VALUE) {
    // Accepted frame without a current value: processTooth saved its history and the error.
    sdata->setstate(newstate);
    backup->wakebackup(Backup::wakestream);
    return 0LL;
  }
  if (algres) {
    destruct _algdes([algres] { delete algres; });
    constexpr unsigned waittime = 60 * 60;
    static time_t savetime = nu + waittime;
    sdata->setstate(newstate);
    if (nu > savetime) {
      savestate(sdata);
      savetime = nu + waittime;
    }
    decltype(auto) gluc = algres->currentglucose();
    const uint32_t glval = gluc.getValue();
    const float drate = gluc.rate();
    if (jlong res = glucoseback(nu, glval, drate, sdata->hist)) {
      sensor *senso = sensors->getsensor(sdata->sensorindex);
      sdata->hist->clearSensorError();
      if (senso->finished) {
        LOGGER("processTooth finished=%d\n", senso->finished);
        if (senso->reactivateFromData())
          backup->resensordata(sdata->sensorindex);
      }

      backup->wakebackup(Backup::wakestream);
      wakewithcurrent();

      return res;
    }
  } else
    delete newstate;
  // A refused frame (no usable state, checksum or time check) says nothing about the sensor.
  // processTooth counts the sensor's own errors, after the warm-up, and the end of its wear.
  return 0LL;
}

/*
extern "C" JNIEXPORT void JNICALL   fromjava(backupstream)(JNIEnv *envin, jclass
cl,jlong dataptr) { streamdata *sdata=reinterpret_cast<streamdata *>(dataptr);
backup->updatestream(sdata->hist);
}
*/

extern "C" JNIEXPORT void JNICALL fromjava(setcurrentsensor)(JNIEnv *envin,
                                                             jclass cl,
                                                             jstring name) {
  if (!name)
    return;
  const char *str = envin->GetStringUTFChars(name, NULL);
  if (str) {
    sensors->setCurrentSensor(str);
    envin->ReleaseStringUTFChars(name, str);
  }
}

extern "C" JNIEXPORT jstring JNICALL fromjava(lastsensorname)(JNIEnv *envin,
                                                              jclass cl) {
  if (const auto *name = sensors->shortsensorname()->data()) {
    return envin->NewStringUTF(name);
  }
  return nullptr;
}
extern "C" JNIEXPORT jstring JNICALL fromjava(currentsensorname)(JNIEnv *envin,
                                                                 jclass cl) {
  if (!sensors)
    return nullptr;
  if (const char *name = sensors->currentshortsensorname_chars(); name && *name)
    return envin->NewStringUTF(name);
  return nullptr;
}
extern "C" JNIEXPORT jlong JNICALL fromjava(laststarttime)(JNIEnv *envin,
                                                           jclass cl) {
  return sensors->laststarttime();
}

extern "C" JNIEXPORT jlong JNICALL fromjava(getSensorEndTime)(
    JNIEnv *env, jclass cl, jlong dataptr, jboolean official) {
  if (!dataptr)
    return 0;
  const streamdata *sdata = reinterpret_cast<const streamdata *>(dataptr);
  const SensorGlucoseData *sens = sdata->hist;

  if (!sens)
    return 0;

  if (official) {
    return (jlong)sens->officialendtime() * 1000L;
  } else {
    return (jlong)sens->expectedEndTime() * 1000L;
  }
}
extern "C" JNIEXPORT jlong JNICALL
fromjava(getSensorEndTimeFromSensorptr)(JNIEnv *env, jclass cl, jlong sensorptr,
                                        jboolean official) {
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  if (!sens)
    return 0;

  if (official) {
    return (jlong)sens->officialendtime() * 1000L;
  } else {
    return (jlong)sens->expectedEndTime() * 1000L;
  }
}

extern std::vector<int> usedsensors;
extern void setusedsensors();
extern std::vector<int> usedsensorssnapshot();
extern jclass JNIString;

static jobjectArray sensorNamesToJavaArray(JNIEnv *env,
                                           const std::vector<std::string> &names) {
  jobjectArray sensjar = env->NewObjectArray(names.size(), JNIString, nullptr);
  for (int i = 0; i < static_cast<int>(names.size()); i++) {
    jstring name = env->NewStringUTF(names[i].c_str());
    if (name) {
      env->SetObjectArrayElement(sensjar, i, name);
      env->DeleteLocalRef(name);
    }
  }
  return sensjar;
}

// Unlike activeSensors(), this also includes a recently ended sensor when
// the request covers history from before a sensor change.
extern "C" JNIEXPORT jobjectArray JNICALL fromjava(wearHistorySensors)(
    JNIEnv *env, jclass, jlong afterSec, jlong throughSec) {
  std::vector<std::string> names;
  if (!sensors)
    return sensorNamesToJavaArray(env, names);
  for (int i = sensors->last(); i >= 0 && names.size() < 4; --i) {
    const auto *record = sensors->getsensor(i);
    if (record->wasRemovedByUser() || record->starttime > throughSec ||
        sensors->sensorDirectoryMissing(i))
      continue;
    const auto *history = sensors->getSensorData(i);
    if (!history || history->error())
      continue;
    auto latest = history->lastused();
    if (history->getAllendhistory() > 0)
      latest = std::max(latest, history->getlasttime());
    if (latest > afterSec)
      names.emplace_back(record->fullname());
  }
  return sensorNamesToJavaArray(env, names);
}

/*
extern "C" JNIEXPORT jboolean  JNICALL   fromjava(hasSibionics)(JNIEnv *env,
jclass cl) { setusedsensors(); const int len= usedsensors.size(); for(int
i=0;i<len;i++) { const int index=usedsensors[i]; if(sensors->isSibionics(index))
            return true;
          }
   return false;
    }  */
extern bool hasGlucoseMeters();
extern "C" JNIEXPORT jboolean JNICALL fromjava(hasNeedScan)(JNIEnv *env,
                                                            jclass cl) {
  const auto active = usedsensorssnapshot();
  for (const int index : active) {
    if (sensors->needsScan(index))
      return true;
  }
  return hasGlucoseMeters();
}
#ifndef WEAROS
extern "C" JNIEXPORT jlongArray JNICALL fromjava(activeSensorPtrs)(JNIEnv *env,
                                                                   jclass cl) {
  const auto active = usedsensorssnapshot();
  const int len = active.size();
  std::vector<jlong> longar(len);
  LOGGER("activeSensorPtrs  len=%d\n", len);
  for (int i = 0; i < len; i++) {
    int index = active[i];
    const SensorGlucoseData *sens = sensors->getSensorData(index);
    longar[i] = reinterpret_cast<jlong>(sens);
  }
  jlongArray ptrAr = env->NewLongArray(len);
  if (len > 0)
    env->SetLongArrayRegion(ptrAr, 0, len, longar.data());
  return ptrAr;
}

extern "C" JNIEXPORT jstring JNICALL
fromjava(namefromSensorptr)(JNIEnv *env, jclass cl, jlong sensorptr) {
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  return env->NewStringUTF(sens->shortsensorname()->data());
}

extern "C" JNIEXPORT jstring JNICALL
fromjava(sensortextfromSensorptr)(JNIEnv *envin, jclass cl, jlong sensorptr) {
  if (!sensorptr)
    return envin->NewStringUTF("");
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  if (!sens)
    return envin->NewStringUTF("");
  return envin->NewStringUTF(getsensortext(sens).data());
}
extern "C" JNIEXPORT jint JNICALL
fromjava(getViewModeFromSensorptr)(JNIEnv *env, jclass cl, jlong sensorptr) {
  const auto *sens = reinterpret_cast<const SensorGlucoseData *>(sensorptr);
  if (!sens)
    return 0;
  const auto *info = sens->getinfo();
  return info ? info->viewMode : 0;
}

extern "C" JNIEXPORT void JNICALL
fromjava(finishfromSensorptr)(JNIEnv *env, jclass cl, jlong sensorptr) {
  auto *sens = reinterpret_cast<SensorGlucoseData *>(sensorptr);
  const int sensorindex = sensors->sensorindex(sens->sensorname()->data());
  finishsensor(sens, sensorindex);
}
#endif
// Why activeSensors leaves this sensor out, for the log when its driver is
// removed (#872).
extern std::string usedsensorreason(int ind);
extern "C" JNIEXPORT jstring JNICALL fromjava(activeSensorReason)(JNIEnv *env,
                                                                  jclass cl,
                                                                  jstring jname) {
  if (!sensors || !jname)
    return nullptr;
  const char *name = env->GetStringUTFChars(jname, nullptr);
  if (!name)
    return nullptr;
  int ind = sensors->sensorindexshort(name);
  if (ind < 0)
    ind = sensors->sensorindex(name);
  env->ReleaseStringUTFChars(jname, name);
  if (ind < 0)
    return env->NewStringUTF("not a native sensor");
  std::string why = usedsensorreason(ind);
  if (sensors->sensorDirectoryMissing(ind))
    why += ", directory missing";
  return env->NewStringUTF(why.c_str());
}
#ifdef LIBRE3
extern "C" JNIEXPORT jobjectArray JNICALL fromjava(activeSensors)(JNIEnv *env,
                                                                  jclass cl) {
  const auto active = usedsensorssnapshot();
  std::vector<std::string> names;
  names.reserve(active.size());
  for (const int index : active) {
    if (sensors->sensorDirectoryMissing(index))
      continue;
    const char *name = sensors->shortsensorname_chars(index);
    if (name)
      names.emplace_back(name);
  }
  return sensorNamesToJavaArray(env, names);
}
#else
extern "C" JNIEXPORT jobjectArray JNICALL fromjava(activeSensors)(JNIEnv *env,
                                                                  jclass cl) {
  const auto active = usedsensorssnapshot();
  std::vector<std::string> names;
  names.reserve(active.size());
  for (const int index : active) {
    if (sensors->sensorDirectoryMissing(index))
      continue;
    const SensorGlucoseData *sens = sensors->getSensorData(index);
    const char *name = sensors->shortsensorname_chars(index);
    if (sens && !sens->isLibre3() && name)
      names.emplace_back(name);
  }
  return sensorNamesToJavaArray(env, names);
}
#endif

// extern "C" JNIEXPORT void JNICALL   fromjava(saveState)(JNIEnv *envin, jclass
// cl,jlong dataptr) {

/*
extern "C" JNIEXPORT void JNICALL   fromjava(setwaiting)(JNIEnv *envin, jclass
cl,jlong dataptr,jboolean val) { streamdata *sdata=reinterpret_cast<streamdata
*>(dataptr); SensorGlucoseData *usedhist=sdata->hist ; usedhist->waiting=val;
    }
extern "C" JNIEXPORT jboolean JNICALL   fromjava(iswaiting)(JNIEnv *envin,
jclass cl,jlong dataptr) { if(!settings->availableAlarm()) return false; else {
        streamdata *sdata=reinterpret_cast<streamdata *>(dataptr);
        const SensorGlucoseData *usedhist=sdata->hist ;
        return usedhist->waiting;
        }
    }
    */

#if defined(__aarch64__)
#define archstring "arm64-v8a"
#elif defined(__x86_64__)
#define archstring "x86_64"
#elif defined(__i386__)
#define archstring "x86"
#else // defined(__arm__)
#define archstring "armeabi-v7a"
#endif

extern "C" JNIEXPORT jstring JNICALL fromjava(getCPUarch)(JNIEnv *env,
                                                          jclass cl) {
  return env->NewStringUTF(archstring);
}

/*
#include "destruct.hpp"

extern "C" JNIEXPORT jstring  JNICALL   fromjava(chmod)(JNIEnv *env, jclass
cl,jstring filename,jint mode) { const char *str = env->GetStringUTFChars(
filename, NULL); if (str == nullptr) return nullptr; destruct
dest([filename,str,env]() {env->ReleaseStringUTFChars(filename, str);});
    if(chmod(str,mode)!=0) {
        const int errn=errno;
        return env->NewStringUTF(strerror(errn));
        }
    return nullptr;
    }

extern "C" JNIEXPORT void  JNICALL   fromjava(startbackup)(JNIEnv *env, jclass
cl) { if(backup ) { setthreadname( "Backup"); backup->backupthread();
        }
    }*/

extern "C" JNIEXPORT jboolean JNICALL fromjava(sameSensor)(JNIEnv *env,
                                                           jclass _cl,
                                                           jlong one,
                                                           jlong two) {
  if (one == 0LL || two == 0LL)
    return false;
  streamdata *sone = reinterpret_cast<streamdata *>(one);
  streamdata *stwo = reinterpret_cast<streamdata *>(two);
  if (sone->sensorindex == stwo->sensorindex)
    return true;
  return false;
}
void setstreaming(SensorGlucoseData *hist) {
  LOGSTRING("setstreaming(SensorGlucoseData)\n");
  if (!backup)
    return;
  int maxint = backup->getupdatedata()->sendnr;
  if (maxint > maxsendtohost) {
    maxint = maxsendtohost;
    backup->getupdatedata()->sendnr = maxint;
  }
  if (maxint > 0)
    hist->setsendstreaming(maxint);
}
void sendKAuth(SensorGlucoseData *hist) {
  LOGSTRING("setsendKauth(SensorGlucoseData)\n");
  if (!backup)
    return;
  int maxint = backup->getupdatedata()->sendnr;
  hist->setsendKAuth(maxint);
}

void sendsiScan(SensorGlucoseData *hist) {
  int maxint = backup->getupdatedata()->sendnr;
  hist->setsiScan(maxint);
}

void sendstreaming(SensorGlucoseData *hist) {
  setstreaming(hist);
  backup->wakebackup(Backup::wakeall);
}

extern "C" JNIEXPORT void JNICALL fromjava(reenableStreaming)(JNIEnv *env,
                                                              jclass _cl) {
  setbluetoothon = true;
}


extern "C" JNIEXPORT jboolean JNICALL fromjava(hasstreamed)(JNIEnv *env,
                                                            jclass _cl) {
  if (sensors)
    return sensors->hasstream();
  return false;
}
extern "C" JNIEXPORT jboolean JNICALL fromjava(hasscans)(JNIEnv *env,
                                                         jclass _cl) {
  if (sensors)
    return sensors->hasscans();
  return false;
}

extern std::string_view getdeltaname(float rate);
extern "C" JNIEXPORT jstring JNICALL fromjava(getxDripTrendName)(JNIEnv *envin,
                                                                 jclass cl,
                                                                 jfloat rate) {
  return envin->NewStringUTF(getdeltaname(rate).data());
}
extern "C" JNIEXPORT jint JNICALL fromjava(getinfogen)(JNIEnv *env, jclass _cl,
                                                       jbyteArray jinfo) {
  jsize lens = env->GetArrayLength(jinfo);
  char info[lens];
  env->GetByteArrayRegion(jinfo, 0, lens, reinterpret_cast<jbyte *>(info));
  int gen = SensorGlucoseData::getgeneration(info);

#ifndef NOLOG
  const char label[] = "getinfogen ";
  auto labellen = sizeof(label) - 1;
  int totlen = labellen + lens * 3 + 4;
  char mess[totlen];
  memcpy(mess, label, labellen);
  int pos = labellen;
  for (int i = 0; i < lens; i++) {
    pos += sprintf(mess + pos, "%02X ", info[i]);
  }
  pos += sprintf(mess + pos, "=%d", gen);
  LOGGERN(mess, pos);
#endif

  return gen;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(hasData)(JNIEnv *env,
                                                        jclass _cl) {
  return sensors->last() >= 0 || settings->getlabelcount() > 0;
}

extern "C" JNIEXPORT jboolean JNICALL
fromjava(optionStreamHistory)(JNIEnv *env, jclass cl, jlong dataptr) {
#if defined(__aarch64__)
  return false;
#else
  const streamdata *sdata = reinterpret_cast<const streamdata *>(dataptr);
  if (!sdata) {
    return !settings->data()->nobluetooth;
  }
  if (sdata->libreversion >= 2)
    return false;
  const SensorGlucoseData *sensorptr = sdata->hist;
  return !sensorptr->useLibre2rootcheck();
#endif
}
