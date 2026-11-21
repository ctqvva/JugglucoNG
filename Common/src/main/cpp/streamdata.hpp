#pragma once
#include "SensorGlucoseData.hpp"
#include "sensoren.hpp"
extern Sensoren *sensors;

struct streamdata {
  int libreversion;
  int sensorindex;
  SensorGlucoseData *hist;
  streamdata(int libreversion, int sensorindex, SensorGlucoseData *sens)
      : libreversion(libreversion), sensorindex(sensorindex), hist(sens) {
    // Reference counting: prevents removeunused() from deleting sensors with
    // active streams
    if (hist)
      hist->incUsage();
  }
  streamdata(int libreversion, int sensorindex)
      : streamdata(libreversion, sensorindex,
                   sensors->getSensorData(sensorindex)) {}
  streamdata(int libreversion, const char *sensorname)
      : streamdata(libreversion, sensors->sensorindex(sensorname)) {}
  virtual bool good() const { return true; };
  virtual ~streamdata() {
    // Reference counting: decrements when stream is destroyed
    if (hist)
      hist->decUsage();
  };
};
struct libre3stream : streamdata {
  libre3stream(int sensindex, SensorGlucoseData *sens)
      : streamdata(3, sensindex, sens) {};
};
#ifdef DEXCOM
struct accustream : streamdata {
  accustream(int sensindex, SensorGlucoseData *sens)
      : streamdata(0x20, sensindex, sens) {};
};

#include "air/air.hpp"
#include <memory>
#include <sys/stat.h>
#include <vector>
// Maps one T from dir/name. A missing or short file is a sensor seen for the
// first time; it starts from T's member defaults rather than zeros.
template <typename T>
inline Mmap<T> mmapWithDefaults(std::string_view dir, std::string_view name) {
  const pathconcat path(dir, name);
  struct stat st;
  const bool fresh = stat(path, &st) != 0 || st.st_size < (off_t)sizeof(T);
  Mmap<T> map(path, 1);
  if (fresh && map.data())
    *map.data() = T{};
  return map;
}
struct LegacyAirCalculation {
  Mmap<DeviceInfo3Obj> sensorInfo;
  Mmap<air1_opcal4_arguments_t> generated;
  explicit LegacyAirCalculation(std::string_view directory)
      : sensorInfo(mmapWithDefaults<DeviceInfo3Obj>(directory, sensorInfoStr)),
        generated(directory, generatedStr, 1) {}
};
struct airstream : streamdata {
  int tmpiter = 0;
  int tmptot = 0;
  int ininfo = 0;
  int errors = 0;
  // Too large for the JNI thread's stack. The library writes one output and
  // one debug record per record it processes, and processes up to four when
  // it fills records it considers missed.
  static constexpr int maxOutputs = 4;
  air_input input;
  air1_opcal4_output_t output[maxOutputs];
  air1_opcal4_debug_t debug[maxOutputs];
  // Debug-build comparison with the open engine, see airProcessData.
  std::vector<uint8_t> shadowState;
  int shadowCount = 0;
  airstream(int sensindex, SensorGlucoseData *sens)
      : streamdata(careSensAirKind, sensindex, sens) {}
  // Only the legacy JNI operations call this, under AirGattCallback's nativeLock.
  LegacyAirCalculation &legacy() {
    if (!calculation)
      calculation = std::make_unique<LegacyAirCalculation>(hist->getsensordir());
    return *calculation;
  }
  bool setNumberNew(int nr);

private:
  std::unique_ptr<LegacyAirCalculation> calculation;
};
#endif
struct aidexstream : streamdata {
  aidexstream(int sensindex, SensorGlucoseData *sens)
      : streamdata(0x100, sensindex, sens) {};
};
#ifdef SIBIONICS
#include "sibionics/SiContext.hpp"
struct sistream : streamdata {
  SiContext sicontext;
  sistream(int sensindex, SensorGlucoseData *sens)
      : streamdata(0x10, sensindex, sens), sicontext(sens) {};
};
#endif

#ifdef DEXCOM
#include "dexcom/DexContext.hpp"
struct dexcomstream : streamdata {

  DexContext dexcontext;
  dexcomstream(int sensindex, SensorGlucoseData *sens)
      : streamdata(0x40, sensindex, sens), dexcontext(sens) {};
};
#endif
