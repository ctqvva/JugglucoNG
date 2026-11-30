// SPDX-License-Identifier: GPL-3.0-or-later
// Legacy stream layout from e87b3e36a, used by the development oracle harness only.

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
