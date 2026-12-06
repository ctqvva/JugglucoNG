// SPDX-License-Identifier: GPL-3.0-or-later
// Legacy native driver functions from e87b3e36a. Compiled only by the host regression harness.
// Based on upstream Juggluco 11.3, copyright Jaap Korthals Altes.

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
