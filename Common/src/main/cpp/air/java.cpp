/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2, Libre 3, Dexcom G7/ONE+,              */
/*      Sibionics GS1Sb and Accu-Chek SmartGuide sensors.                            */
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
/*      Tue Jan 06 12:49:00 CET 2026                                                 */

// CareSens Air, ported from upstream Juggluco 11.3 (air/java.cpp).
// Glucose comes from i-SENS' air1_opcal4_algorithm in libCALCULATION.so,
// which is not part of this repository and has to be packaged in jniLibs.
#if defined(SIBIONICS) && defined(DEXCOM)
#include <dlfcn.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <charconv>
#include <cmath>
#include <cstring>
#include <fstream>
#include <mutex>
#include <stdint.h>
#include <jni.h>
#include "logs.hpp"
#include "streamdata.hpp"
#include "fromjava.h"
#include "air.hpp"
#include "jniclass.hpp"
#include "glucose.hpp"
#include "datbackup.hpp"

extern void *openlib(std::string_view libname);

extern jlong mkres(SensorGlucoseData *sens, uint32_t timsec, uint32_t eventTime,
                   int min, int mgdL, int abbotttrend, float change);
extern jlong publishStoredGlucose(SensorGlucoseData *sens, uint32_t eventTime,
                                 int mgdL, float change);
extern int rate2changeindex(float rate);
typedef unsigned char (*air1_opcal4_algorithm_t)(
    air1_opcal4_device_info_t *, air1_opcal4_cgm_input_t *,
    air1_opcal4_cal_list_t *, air1_opcal4_arguments_t *, air1_opcal4_output_t *,
    air1_opcal4_debug_t *);
static air1_opcal4_algorithm_t air1_opcal4_algorithm;
static bool getlibfuncs() {
  // Several Air sensors can request the library concurrently. Cache success,
  // but let the next record retry a failed load or symbol lookup.
  static std::mutex mutex;
  const std::lock_guard lock(mutex);
  if (air1_opcal4_algorithm)
    return true;
  std::string_view libcal{"/libCALCULATION.so"};
  void *handle = openlib(libcal);
  if (!handle) {
    LOGGER("dlopen %s failed: %s\n", libcal.data(), dlerror());
    return false;
  }
  constexpr const char str[] = "air1_opcal4_algorithm";
  air1_opcal4_algorithm = (air1_opcal4_algorithm_t)dlsym(handle, str);
  if (!air1_opcal4_algorithm) {
    LOGGER("dlsym %s failed: %s\n", str, dlerror());
    dlclose(handle);
    return false;
  }
  return true;
}
bool airstream::setNumberNew(int nr) {
  LOGGER("airstream::setNumberNew(%s,%d)\n", hist->showsensorname().data(), nr);
  tmpiter = 0;
  tmptot = nr;
  ininfo = 0;
  return true;
}
extern "C" JNIEXPORT jint JNICALL fromjava(airGetLast)(JNIEnv *env, jclass cl,
                                                       jlong dataptr) {
  const airstream *sdata = reinterpret_cast<const airstream *>(dataptr);
  const SensorGlucoseData *sens = sdata->hist;
  if (!sens) {
    LOGAR("airGetLast SensorGlucoseData==null");
    return -1;
  }
  int res = sens->getLastAir();
  if (res > 0)
    res -= sens->getinfo()->askEarlier;
  LOGGER("airGetLast()=%d askEarlier=%d\n", res, sens->getinfo()->askEarlier);
  return res;
}

static void airsavehistory(SensorGlucoseData *sens,
                           const air1_opcal4_output_t &output) {
  const int lastid = output.seq_number_final;
  const uint32_t lasttime = output.measurement_time_standard;
  // The ids come from the vendor library; history is mapped for maxpos() slots.
  const int maxid = sens->maxpos();
  const auto inhistory = [maxid](int id) { return id > 0 && id < maxid; };

  int firstid = 0, endhistory = 0;
  for (int i = 0; i < 6; ++i) {
    const int id = output.smooth_seq[i];
    const double mgdL = output.smooth_result_glucose[i];
    if (inhistory(id) && mgdL > 0.0) {
      if (!firstid)
        firstid = id;
      const uint32_t time = (id - lastid) * 5 * 60 + lasttime;
      Glucose *item = sens->getglucose(id);
      item->time = time;
      const auto lifeCount = id * 5;
      item->id = lifeCount;
      const auto mgL = std::round(mgdL * 10.0);
      item->glu[1] = mgL;
#ifndef NOLOG
      time_t wastime = time;
      LOGGER("airsavehistory(%d,%d,%.1f) %s", id, lifeCount, mgL / convfactor,
             ctime(&wastime));
#endif
      endhistory = id;
    }
  }
  {
    const double mgdLdouble = output.result_glucose;
    if (inhistory(lastid) && mgdLdouble > 0.0) {
      const int mgL = std::round(mgdLdouble * 10.0);
      Glucose *item = sens->getglucose(lastid);
      item->time = lasttime;
      const auto lifeCount = lastid * 5;
      item->id = lifeCount;
      item->glu[1] = mgL;
#ifndef NOLOG
      time_t wastime = lasttime;
      LOGGER("airsavehistory(%d,%d,%.1f) %s", lastid, lifeCount,
             mgL / convfactor, ctime(&wastime));
#endif
      endhistory = lastid;
      if (!firstid)
        firstid = lastid;
    }
  }
  if (firstid) {
    if (sens->getstarthistory() <= 0) {
      int i = firstid - 1;
      for (; i > 0 && sens->getglucose(i)->id; --i)
        ;
      sens->setstarthistory(i + 1);
    }
    ++endhistory;
    if (endhistory > sens->getScanendhistory())
      sens->setendhistory(endhistory);
    sens->backhistory(firstid);
  };
}

template <typename T>
static char *printarray(char *ptr, char *end, const T *numbers, const int len) {
  for (int i = 0; i < (len - 1); ++i) {
    auto res = std::to_chars(ptr, end, numbers[i]);
    ptr = res.ptr;
    *ptr++ = ',';
    *ptr++ = ' ';
  };
  auto res = std::to_chars(ptr, end, numbers[len - 1]);
  *res.ptr = '\0';
  return res.ptr;
}
static void showm(const m *mptr) {
#ifndef NOLOG
  time_t time = mptr->measurement_time;
  constexpr int maxbuf = 400;
  char buf[maxbuf];
  char *endbuf = buf + maxbuf;
  int endpos =
      snprintf(buf, maxbuf, "m seq_num %d temperature %.1f unixtime=%lu: ",
               mptr->sequence_number, mptr->temperature, (unsigned long)time);
  const std::array<uint16_t, 30> glucose_array = mptr->glucose_array;
  char *end = printarray(buf + endpos, endbuf, glucose_array.data(), 30);
  *end++ = ' ';
  ctime_r(&time, end);
  LOGGERN(buf, end - buf + 24);
#endif
}
static jlong airProcessData(airstream *sdata, const jbyte *indata, int arlen,
                            jlong *timeres);

// Debug builds hand every record, the vendor state before it and the
// vendor's outputs to the open engine for a one-record comparison. The
// vendor result stays authoritative.
static std::atomic_bool airShadow{false};
extern "C" JNIEXPORT void JNICALL fromjava(airSetOpenCalibrationShadow)(
    JNIEnv *env, jclass cl, jboolean on) {
  airShadow.store(on, std::memory_order_relaxed);
}
static jbyteArray byteArray(JNIEnv *env, const void *data, int len) {
  if (env->ExceptionCheck()) return nullptr;
  jbyteArray out = env->NewByteArray(len);
  if (out) env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte *>(data));
  return out;
}
static void shadowCheck(JNIEnv *env, airstream *sdata) {
  struct ShadowBinding {
    jclass clazz;
    jmethodID check;
  };
  static const ShadowBinding binding = [env]() -> ShadowBinding {
    jclass local = env->FindClass("tk/glucodata/drivers/caresens/calibration/CareSensAirOpenCalibrationShadow");
    jmethodID check = local ? env->GetStaticMethodID(local, "check", "([B[B[B[BI)V") : nullptr;
    jclass clazz = check ? reinterpret_cast<jclass>(env->NewGlobalRef(local)) : nullptr;
    if (local) env->DeleteLocalRef(local);
    if (env->ExceptionCheck()) {
      env->ExceptionDescribe();
      env->ExceptionClear();
    }
    return {clazz, check};
  }();
  if (!binding.clazz) return;
  const int count = sdata->shadowCount;
  jbyteArray device = byteArray(env, sdata->legacy().sensorInfo.data(), sizeof(air1_opcal4_device_info_t));
  jbyteArray state = byteArray(env, sdata->shadowState.data(), sdata->shadowState.size());
  jbyteArray input = byteArray(env, &sdata->input.cgm_input, sizeof(air1_opcal4_cgm_input_t));
  jbyteArray outputs = byteArray(env, sdata->output, std::min(count, airstream::maxOutputs) * sizeof(air1_opcal4_output_t));
  if (device && state && input && outputs)
    env->CallStaticVoidMethod(binding.clazz, binding.check, device, state, input, outputs, count);
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
  for (jbyteArray a : {device, state, input, outputs})
    if (a) env->DeleteLocalRef(a);
}
extern "C" JNIEXPORT jlong JNICALL fromjava(airProcessData)(
    JNIEnv *env, jclass cl, jlong dataptr, jbyteArray value,
    jlongArray jtimeres) {
  if (!value) {
    LOGAR("airProcessData value==null");
    return 1LL;
  }
  const auto arlen = env->GetArrayLength(value);
  if (arlen < 4) {
    LOGGER("airProcessData size  value %d < 4\n", arlen);
    return 1LL;
  }

  airstream *sdata = reinterpret_cast<airstream *>(dataptr);
  sdata->shadowCount = -1;
  jlong result;
  {
    CritArSave<jlong> timeres(env, jtimeres);
    const CritAr bluedata(env, value);
    result = airProcessData(sdata, bluedata.data(), arlen, timeres.data());
  }
  // Java may only be called once the critical arrays are released.
  if (sdata->shadowCount >= 0) shadowCheck(env, sdata);
  return result;
}
// Returns 0: no glucose (sensor error), 1: ignore, 2: disconnect,
// 3: ask the number of records, otherwise the glucoseback() result.
static jlong airProcessData(airstream *sdata, const jbyte *indata, int arlen,
                            jlong *timeres) {
  SensorGlucoseData *sens = sdata->hist;
  if (!sens) {
    LOGAR("airProcessData SensorGlucoseData==null");
    return 1LL;
  }
  if (arlen < 2)
    return 1LL;
  const AirData *air = reinterpret_cast<const AirData *>(indata);
  if (air->reg1 != 1) {
    LOGGER("airProcessData second byte %d not 1\n", air->reg1);
    return 1LL;
  }
  const jlong msec = timeres[0];
  const uint32_t nowsec = msec / 1000LL;
  if (air->reg0 == 0xC4) {
    if (arlen < 4)
      return 1LL;
    const int newrecords = air->numRecords;
    sdata->setNumberNew(newrecords);
    if (!newrecords) {
      if (const ScanData *last = sens->lastpoll()) {
        const int lastid = sens->getLastAir();
        const int dataid = last->getid() / 5;
        const int errortime = (lastid - dataid) * 5 * 60;
        const int waiting = nowsec - last->gettime() - errortime;
        LOGGER("getLastAir()=%d dataid=%d now=%u lastime=%u errortime=%d "
               "waiting=%d\n",
               lastid, dataid, nowsec, last->gettime(), errortime, waiting);
        if (waiting > 62 * 5) {
          ++sens->getinfo()->askEarlier;
          LOGGER("newrecords=0 set askEarlier=%d\n",
                 sens->getinfo()->askEarlier);
          return 2LL;
        }
      }
    }
    return 3LL;
  }
  if (air->reg0 != 0xC5) {
    LOGGER("airProcessData first byte %d not 197\n", air->reg0);
    return 1LL;
  }
  if (arlen < (int)sizeof(AirData)) {
    LOGGER("airProcessData size  value %d < AirData %d\n", arlen,
           (int)sizeof(AirData));
    return 1LL;
  }
  ++sdata->tmpiter;
  if (!air->deviceErrorCode) {
    if (!getlibfuncs()) {
      // Keep the last sequence number where it is: once the library is
      // installed, the transmitter resends these records.
      LOGAR("airProcessData: libCALCULATION.so missing, no glucose");
      sens->sensorerror = true;
      sens->sensorErrorTime = nowsec;
      return 0LL;
    }
    auto mtime = air->time;
    if (mtime < 31532400) {
      if (sdata->tmptot > 1)
        mtime = nowsec - (sdata->tmptot - sdata->tmpiter) * 300;
      else
        mtime = nowsec;
    }
    const int idnow = air->sequenceNumber;
    auto &calculation = sdata->legacy();
    air_input &input = sdata->input;
    input = {.data = {.sequence_number = static_cast<uint16_t>(idnow),
                      .measurement_time = mtime,
                      .glucose_array = air->glucose_array,
                      .temperature = air->temperature / 100.0}};
    for (int i = 0; i < airstream::maxOutputs; ++i) {
      sdata->output[i] = {};
      sdata->debug[i] = {};
    }
    showm(&input.data);

    DeviceInfo3Obj *deviceInfo = calculation.sensorInfo.data();
    const bool compareShadow = airShadow.load(std::memory_order_relaxed);
    if (compareShadow) {
      const auto *state = reinterpret_cast<const uint8_t *>(calculation.generated.data());
      sdata->shadowState.assign(state, state + sizeof(air1_opcal4_arguments_t));
    }

    const unsigned char res = air1_opcal4_algorithm(
        reinterpret_cast<air1_opcal4_device_info_t *>(deviceInfo),
        &input.cgm_input, &input.empty, calculation.generated.data(), sdata->output,
        sdata->debug);
    if (compareShadow) sdata->shadowCount = res;
    // After filling missed records the newest output is the last one.
    const int used = std::clamp<int>(res, 1, airstream::maxOutputs);
    const air1_opcal4_output_t &output = sdata->output[used - 1];
    const double mgdLdouble = output.result_glucose;

    if (res && !output.errcode) {
      const int mgdL = std::round(mgdLdouble);
      double trendrate = output.trendrate;
      if (trendrate > 99.0)
        trendrate = NAN;
      const int abbotttrend = rate2changeindex(trendrate);
      const int id = output.seq_number_final * 5;
      const uint32_t time = output.measurement_time_standard;
#ifndef NOLOG
      time_t tim = time;
      const char *label =
          abbotttrend < 6 ? GlucoseNow::trendString[abbotttrend] : "Error";
      LOGGER("airProcessData: nr=%d id=%d glucose=%.1f mg/dL %.1f mmol/L "
             "trendrate=%.2f %s (%d) %u  %s",
             output.seq_number_final, id, mgdLdouble, mgdLdouble / 18.0,
             trendrate, label, abbotttrend, time, ctime(&tim));
#endif
      if (mgdLdouble > 35.0 && mgdLdouble < 505.0) {
        auto res = mkres(sens, nowsec, time, id, mgdL, abbotttrend, trendrate);
        if (!res) {
          if (mgdL) {
            if (sens->getinfo()->askEarlier)
              --sens->getinfo()->askEarlier;

            LOGGER("set askEarlier=%d\n", sens->getinfo()->askEarlier);
            res = 2LL;
          }
        }
        airsavehistory(sens, output);
        timeres[0] = time * 1000LL;
        sens->setLastAir(output.seq_number_final);
        return res;
      }
    }
    sens->setLastAir(idnow);
    LOGGER("airProcessData: air1_opcal4_algorithm id=%d res=%d "
           "output.errcode=%d\n",
           idnow, (int)res, output.errcode);
  } else {
    LOGGER("airProcessData: air->deviceErrorCode=%d\n", air->deviceErrorCode);
  }
  sens->sensorerror = true;
  sens->sensorErrorTime = nowsec;
  return 0LL;
}
struct SensorInfo {
  uint8_t reg[2];
  uint8_t sensorVersion;
  float ycept;
  float slope100;
  float slope;
  float r2;
  float t90;
  float slope_ratio;
  char lot[10];
  char sensor_id[12];
  char expiration[6];
  uint16_t stabilizationInterval;
  uint16_t cgmDataInterval;
  uint16_t bleAdvInterval;
  uint8_t bleAdvDuration;
  uint8_t age;
  uint16_t allowedList;
  float maxGlucose;
  float minGlucose;
  uint8_t mCLibraryVersion;
} __attribute__((packed));

// Shared by the legacy JNI handlers and the managed, CRC-verified transfer.
static_assert(sizeof(SensorInfo) == 74 && sizeof(DeviceInfo3Obj) == 446);
static bool applyAirFactoryHeader(DeviceInfo3Obj &factory, int &offset,
                                  const uint8_t *payload, int size) {
  if (size < 72)
    return false;
  offset = 0;
  if (payload[71] >= 2) {
    std::memcpy(&factory, payload, 72);
    factory.stabilizationInterval = 1800;
    offset = 72;
  }
  return true;
}

static bool applyAirFactoryContinuation(DeviceInfo3Obj &factory, int &offset,
                                        const uint8_t *payload, int size) {
  const int limit = factory.cLibraryVersion >= 2 ? (offset == 72 ? 157 : 205) : (offset ? 125 : 202);
  const int count = std::min({limit, size, static_cast<int>(sizeof(factory)) - offset});
  if (count <= 0)
    return false;
  std::memcpy(reinterpret_cast<uint8_t *>(&factory) + offset, payload, count);
  offset += count;
  return true;
}

static void setAirFactoryStart(DeviceInfo3Obj &factory, uint32_t start, float eapp, float vref) {
  factory.sensor_start_time = start;
  factory.eapp = eapp;
  factory.vref = vref;
}

static bool buildManagedAirFactory(DeviceInfo3Obj &factory, uint32_t start, float eapp, float vref,
                                    const uint8_t *payload, int size, const int *chunks, int count) {
  if (count <= 0 || chunks[0] < 72 || chunks[0] > size)
    return false;
  setAirFactoryStart(factory, start, eapp, vref);
  int offset = 0;
  if (!applyAirFactoryHeader(factory, offset, payload, chunks[0]))
    return false;
  for (int index = 1, pos = chunks[0]; index < count; ++index) {
    const int length = chunks[index];
    if (length < 0 || length > size - pos)
      return false;
    applyAirFactoryContinuation(factory, offset, payload + pos, length);
    pos += length;
  }
  return true;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(airSaveSensorInfo)(
    JNIEnv *env, jclass, jlong dataptr, jbyteArray value) {
  auto *stream = reinterpret_cast<airstream *>(dataptr);
  if (!value || !stream->hist || env->GetArrayLength(value) < sizeof(SensorInfo))
    return false;
  const CritAr bytes(env, value);
  const auto *data = reinterpret_cast<const uint8_t *>(bytes.data());
  if (data[0] != 0xC2 || data[1] != 1)
    return false;
  if (data[73] < 2) {
    stream->ininfo = 0;
    return true;
  }
  return applyAirFactoryHeader(*stream->legacy().sensorInfo.data(), stream->ininfo,
                               data + 2, sizeof(SensorInfo) - 2);
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(airSaveSensorInfo2)(
    JNIEnv *env, jclass, jlong dataptr, jbyteArray value) {
  auto *stream = reinterpret_cast<airstream *>(dataptr);
  if (!value || !stream->hist)
    return false;
  const int size = env->GetArrayLength(value);
  if (size < 2)
    return false;
  const CritAr bytes(env, value);
  const auto *data = reinterpret_cast<const uint8_t *>(bytes.data());
  if (data[0] != 0xC2 || data[1] != 2)
    return false;
  return applyAirFactoryContinuation(*stream->legacy().sensorInfo.data(), stream->ininfo, data + 2, size - 2);
}

extern "C" JNIEXPORT jbyteArray JNICALL fromjava(airBuildManagedFactory)(
    JNIEnv *env, jclass, jlong start, jfloat eapp, jfloat vref, jbyteArray wire, jintArray sizes) {
  if (start <= 0 || start > UINT32_MAX || !wire || !sizes)
    return nullptr;
  const int count = env->GetArrayLength(sizes);
  const int length = env->GetArrayLength(wire);
  if (count <= 0 || count > 655 || length < 72 || length > 726)
    return nullptr;
  DeviceInfo3Obj factory{};
  std::array<jint, 655> chunks;
  env->GetIntArrayRegion(sizes, 0, count, chunks.data());
  std::array<jbyte, 726> payload;
  env->GetByteArrayRegion(wire, 0, length, payload.data());
  if (env->ExceptionCheck() || !buildManagedAirFactory(factory, start, eapp, vref,
        reinterpret_cast<const uint8_t *>(payload.data()), length, chunks.data(), count))
    return nullptr;
  return byteArray(env, &factory, sizeof(factory));
}

extern "C" JNIEXPORT void JNICALL fromjava(airSaveStartSensor)(
    JNIEnv *env, jclass cl, jlong dataptr, jfloat eapp, jfloat vref,
    jint elapsedSecs) {
  airstream *sdata = reinterpret_cast<airstream *>(dataptr);
  SensorGlucoseData *sens = sdata->hist;
  if (!sens) {
    LOGAR("airSaveStartSensor SensorGlucoseData==null");
    return;
  }
  DeviceInfo3Obj *sensorinfo = sdata->legacy().sensorInfo.data();
  const uint32_t sensorstart = time(nullptr) - elapsedSecs;
  setAirFactoryStart(*sensorinfo, sensorstart, eapp, vref);
  const uint32_t wasstart = sens->getinfo()->starttime;
  sens->getinfo()->starttime = sensorstart;
#ifndef NOLOG
  time_t time = sensorstart;
  LOGGER("airSaveStartSensor eapp=%f vref=%f elapsedSeconds=%d starttime=%u %s",
         eapp, vref, elapsedSecs, sensorstart, ctime(&time));
#endif
  if (abs((int)(wasstart - sensorstart)) > 30) {
    const int sensorindex = sens->sensorIndex;
    sensors->getsensor(sensorindex)->starttime = sensorstart;
    sensors->setindices();
    backup->resendResetDevices(&updateone::sendstream);
  }
}
extern "C" JNIEXPORT jbyteArray JNICALL fromjava(airGetPin)(JNIEnv *env,
                                                           jclass cl,
                                                           jlong dataptr) {
  auto *stream = reinterpret_cast<streamdata *>(dataptr);
  auto *sens = stream && stream->libreversion == careSensAirKind ? stream->hist : nullptr;
  if (!sens) {
    LOGAR("airGetPin SensorGlucoseData==null");
    return nullptr;
  }
  constexpr const int pinlen = sizeof(careSenseAirScan_t::pinCode);
  jbyteArray uit = env->NewByteArray(pinlen);
  env->SetByteArrayRegion(
      uit, 0, pinlen,
      reinterpret_cast<const jbyte *>(sens->getinfo()->airData.pinCode));
  LOGGER("airGetPin(%p)\n", (void *)dataptr);
  return uit;
}

// The Kotlin collector owns calibration and its raw cursor. These entry points
// only use the existing native CareSens identity, clock and poll storage.
static SensorGlucoseData *managedAirSensor(jlong dataptr) {
  auto *stream = reinterpret_cast<streamdata *>(dataptr);
  return stream && stream->libreversion == careSensAirKind ? stream->hist : nullptr;
}

extern "C" JNIEXPORT jlong JNICALL fromjava(airManagedExistingStart)(
    JNIEnv *, jclass, jlong dataptr) {
  const auto *sensor = managedAirSensor(dataptr);
  return sensor && (sensor->getLastAir() > 0 || sensor->pollcount() > 0)
      ? sensor->getinfo()->starttime : 0;
}

extern "C" JNIEXPORT jint JNICALL fromjava(airManagedExistingTail)(
    JNIEnv *, jclass, jlong dataptr) {
  const auto *sensor = managedAirSensor(dataptr);
  const auto *last = sensor ? sensor->lastpoll() : nullptr;
  return last ? last->getid() / 5 : 0;
}

template <typename T>
static bool readAirFile(std::string_view directory, std::string_view name, T &out) {
  std::ifstream input(std::string(directory) + "/" + std::string(name), std::ios::binary);
  return bool(input.read(reinterpret_cast<char *>(&out), sizeof(out))) &&
      input.peek() == std::char_traits<char>::eof();
}

static bool validAirCheckpoint(const DeviceInfo3Obj &factory, const air1_opcal4_arguments_t &state,
                               uint32_t start, int cursor, const ScanData *last) {
  const int finalSeq = state.seq_prev + state.cumul_sum;
  return start && (state.sensor_start_time == start ||
      state.sensor_start_time == factory.sensor_start_time) && state.idx > 0 && state.idx <= finalSeq &&
      state.seq_prev > 0 && state.args_seq == state.seq_prev &&
      finalSeq <= maxdaysAir * 288 && state.accu_seq[864] == finalSeq &&
      state.prev_contact_err_algo_seq <= finalSeq && state.time_prev >= start &&
      state.time_prev - start <= maxdaysAir * 86400 &&
      (cursor == finalSeq || cursor == state.seq_prev) &&
      (!last || (last->getid() <= finalSeq * 5 && last->gettime() <= state.time_prev));
}

// Read existing mappings without creating, resetting, or invoking the vendor engine.
extern "C" JNIEXPORT jbyteArray JNICALL fromjava(airManagedLegacyCheckpoint)(
    JNIEnv *env, jclass, jlong dataptr) {
  const auto *sensor = managedAirSensor(dataptr);
  if (!sensor || sensor->getLastAir() <= 0)
    return nullptr;
  DeviceInfo3Obj factory;
  auto state = std::make_unique<air1_opcal4_arguments_t>();
  const auto dir = sensor->getsensordir();
  if (!readAirFile(dir, sensorInfoStr, factory) ||
      !readAirFile(dir, generatedStr, *state))
    return nullptr;
  if (!validAirCheckpoint(factory, *state, sensor->getinfo()->starttime,
                          sensor->getLastAir(), sensor->lastpoll()))
    return nullptr;
  static_assert(sizeof(factory) == 446 && sizeof(*state) == 117312);
  const auto result = env->NewByteArray(sizeof(factory) + sizeof(*state));
  if (result) {
    env->SetByteArrayRegion(result, 0, sizeof(factory), reinterpret_cast<const jbyte *>(&factory));
    env->SetByteArrayRegion(result, sizeof(factory), sizeof(*state), reinterpret_cast<const jbyte *>(state.get()));
  }
  return result;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(airManagedSetStart)(
    JNIEnv *, jclass, jlong dataptr, jlong start) {
  auto *sensor = managedAirSensor(dataptr);
  if (!sensor || start <= 0 || start > UINT32_MAX)
    return false;
  const auto sensorStart = static_cast<uint32_t>(start);
  if (sensor->getinfo()->starttime == sensorStart)
    return true;
  if (sensor->getLastAir() != 0 || sensor->pollcount() != 0 ||
      !sensors->setSensorStarttime(sensor->sensorIndex, sensorStart))
    return false;
  sensor->getinfo()->starttime = sensorStart;
  backup->resendResetDevices(&updateone::sendstream);
  return true;
}

extern "C" JNIEXPORT void JNICALL fromjava(airManagedReportError)(
    JNIEnv *, jclass, jlong dataptr, jlong received) {
  if (auto *sensor = managedAirSensor(dataptr); sensor && received > 0 && received <= UINT32_MAX) {
    sensor->sensorerror = true;
    sensor->sensorErrorTime = received;
  }
}

// 0: failed, 1: stored as history or sequence already present, other: live glucose response.
extern "C" JNIEXPORT jlong JNICALL fromjava(airManagedPublish)(
    JNIEnv *, jclass, jlong dataptr, jint sequence, jlong timestamp,
    jint glucose, jfloat rate, jboolean live) {
  auto *sensor = managedAirSensor(dataptr);
  if (!sensor || sequence <= 0 || sequence > maxdaysAir * 288 ||
      timestamp <= 0 || timestamp > UINT32_MAX ||
      glucose < 35 || glucose > 505)
    return 0;
  const int id = sequence * 5;
  const auto now = static_cast<uint32_t>(time(nullptr));
  const auto sample = static_cast<uint32_t>(timestamp);
  const bool fresh = live && sample <= now && now - sample < maxbluetoothage;
  if (const auto *last = sensor->lastpoll(); last && last->getid() >= id) {
    // A crash can leave the stream row on disk before the Java live handler
    // and its journal watermark. Retry only the exact, still-fresh tail.
    if (fresh && last->getid() == id && last->gettime() == sample &&
        last->getmgdL() == glucose) {
      const auto result = publishStoredGlucose(sensor, sample, glucose, last->getchange());
      backup->wakebackup(Backup::wakestream);
      return result;
    }
    return 1;
  }
  const int trend = rate2changeindex(rate);
  if (fresh)
    return mkres(sensor, now, sample, id, glucose, trend, rate);
  if (!sensor->savestreamonly(sample, id, glucose, trend, rate))
    return 0;
  sensor->receivehistory = now;
  backup->wakebackup(Backup::wakestream);
  return 1;
}

extern "C" JNIEXPORT void JNICALL fromjava(airManagedSaveHistory)(
    JNIEnv *env, jclass, jlong dataptr, jint sequence, jlong timestamp,
    jdouble glucose, jintArray ids, jdoubleArray values) {
  auto *sensor = managedAirSensor(dataptr);
  if (!sensor || sequence <= 0 || sequence > maxdaysAir * 288 ||
      timestamp <= 0 || timestamp > UINT32_MAX ||
      !(glucose > 35.0 && glucose < 505.0) || !ids || !values ||
      env->GetArrayLength(ids) != 6 || env->GetArrayLength(values) != 6)
    return;
  jint historyIds[6]{};
  air1_opcal4_output_t output{};
  double history[6]{};
  env->GetIntArrayRegion(ids, 0, 6, historyIds);
  env->GetDoubleArrayRegion(values, 0, 6, history);
  if (env->ExceptionCheck())
    return;
  output.seq_number_final = sequence;
  output.measurement_time_standard = timestamp;
  output.result_glucose = glucose;
  for (int i = 0; i < 6; ++i) {
    if (historyIds[i] > 0 && historyIds[i] < sequence && std::isfinite(history[i])) {
      output.smooth_seq[i] = historyIds[i];
      output.smooth_result_glucose[i] = history[i];
    }
  }
  airsavehistory(sensor, output);
}

#endif
