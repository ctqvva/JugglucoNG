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

struct airstream : streamdata {
  airstream(int sensindex, SensorGlucoseData *sens)
      : streamdata(careSensAirKind, sensindex, sens) {}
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
