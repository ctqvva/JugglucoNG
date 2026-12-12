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

// Native storage, factory parsing and checkpoint import for the managed CareSens Air collector.
#if defined(SIBIONICS) && defined(DEXCOM)
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <fstream>
#include <memory>
#include <stdint.h>
#include <jni.h>
#include "logs.hpp"
#include "streamdata.hpp"
#include "fromjava.h"
#include "air.hpp"
#include "glucose.hpp"
#include "datbackup.hpp"

extern jlong mkres(SensorGlucoseData *sens, uint32_t timsec, uint32_t eventTime,
                   int min, int mgdL, int abbotttrend, float change);
extern jlong publishStoredGlucose(SensorGlucoseData *sens, uint32_t eventTime,
                                 int mgdL, float change);
extern int rate2changeindex(float rate);
static jbyteArray byteArray(JNIEnv *env, const void *data, int len) {
  if (env->ExceptionCheck()) return nullptr;
  jbyteArray out = env->NewByteArray(len);
  if (out) env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte *>(data));
  return out;
}
static void airsavehistory(SensorGlucoseData *sens,
                           const air1_opcal4_output_t &output) {
  const int lastid = output.seq_number_final;
  const uint32_t lasttime = output.measurement_time_standard;
  // History is mapped for maxpos() slots.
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

// Apply the original transmitter chunk rules to the managed factory block.
static_assert(sizeof(DeviceInfo3Obj) == 446);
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

extern "C" JNIEXPORT jbyteArray JNICALL fromjava(airGetQrSerial)(
    JNIEnv *env, jclass, jlong dataptr) {
  const auto *sensor = managedAirSensor(dataptr);
  const auto *info = sensor ? sensor->getinfo() : nullptr;
  return info ? byteArray(env, info->airData.serial, sizeof(info->airData.serial)) : nullptr;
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
