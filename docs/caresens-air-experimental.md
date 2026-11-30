# Experimental managed CareSens Air driver

The managed driver uses Kotlin for the CareSens Air GATT handshake, raw record parsing, persistent cursor and calibration. It reuses the existing QR setup, Android Bluetooth transport and Juggluco sensor identity, history and live delivery. Calibration is the accepted engine from [PR #1041](https://github.com/ctqvva/JugglucoNG/pull/1041). Its [functional specification](caresens-air-handoff/README.md) and [frozen acceptance criteria](caresens-air-handoff/acceptance-audit.md) also govern this integration.

Ordinary release builds use the Java/C++ collector and vendor calibration. The managed path is an opt-in debug experiment pending physical validation. Neither the Kotlin path nor a standalone build requires an external Java engine or a calibration binary.

## Build and select the collector

Build the isolated Mobile and Wear APKs from the checkout root.

```sh
./gradlew --offline :Common:assembleMobileDebug :Common:assembleWearDebug \
  -PcareSensAirStandalone=true
```

Set up the Android SDK, NDK, JDK and Gradle cache first. Remove `--offline` if Gradle needs to populate its dependency cache. The default build includes `arm64-v8a` and `armeabi-v7a`. The APKs end in `-caresens-standalone.apk` and use application ID `tk.glucodata.ng.debug.caresens`. Their JNI packaging excludes `libCALCULATION.so` for every selected ABI. A separately installed app has its own Android data directory.

For a same-package upgrade of the ordinary debug app, use `-PcareSensAirManaged=true` in place of `-PcareSensAirStandalone=true`, keeping the same signing key. This is the path for testing migration against existing data accessible to that app. After selection, the sensor's app-private directory keeps that debug installation on the managed collector across process restarts and subsequent ordinary debug builds. Trace messages use the `CareSensAirManaged` tag.

## Existing sensors and restart

The migration keeps the existing sensor ID, PIN, Bluetooth address and readings. It verifies the connected transmitter serial before loading state. The initial import reads the legacy `sensorInfo` and `generated` files without opening the vendor library or writing to either file. The native reader checks the file sizes, factory and state start times, cadence, raw and final cursors and native history edge before handing the snapshot to the Kotlin engine. Kotlin checks the finite factory coefficients against the accepted engine's supported range. The [state format documentation](caresens-air-handoff/state-format.md) describes the vendor-state import. The raw `seq_prev` controls the next BLE request; the final output sequence can be higher after clock fills.

If the checkpoint is missing or fails those checks, the driver reads factory data again over BLE and requests the contiguous raw stream starting at sequence 1. It retains the start time already associated with the sensor. If the transmitter cannot resend the missing prefix, the driver keeps requesting from the last contiguous raw cursor and withholds new output until continuity is established. Previously stored glucose values alone cannot initialize the calibration state. A retired private-engine journal is left intact; the new collector uses the native checkpoint or transmitter replay.

After import or fresh factory setup, the driver stores a config and raw journal bound to the sensor and engine in app-private storage. The journal retains the raw packet, receive time and resolved measurement time. An append is flushed before advancing the raw cursor. On restart it imports the saved baseline and replays the journal. It retries an incomplete final append and rejects a complete entry that fails its checksum or sequence check. A retained legacy history edge suppresses both poll publication and smoothing rewrites through that edge. For later samples, the managed path calls the shared native history writer with the same IDs and 0.1 mg/dL precision.

## Deliberate differences from the legacy driver

- The managed path verifies the full transmitter serial before pairing. Missing required GATT attributes and a wrong serial reject that candidate address. Transport failures can retry. Software versions are compared numerically. Like the legacy path, it tries to clear the verified bond when the transmitter rejects the key, resets or ends the sensor. Bond removal depends on Android exposing the operation.
- A factory transfer must pass CRC before the managed path persists it. It supports the full legacy inline CRC and the shorter checksummed transfer when it contains the supported v2+ parameters. C0 start time and coefficients retain their separate provenance.
- Duplicate records cannot advance the journal. An ahead sequence ends the current exchange and the next request starts at the last contiguous raw cursor. A transmitter error is journaled without entering calibration. A withheld frame still counts as contact with the sensor for the shared reconnect logic. An implausible sensor time can only be reconstructed for history using the sensor start and five-minute cadence.
- Earlier accepted records from a backfill go to history. Only a fresh, sensor-timestamped, publishable tail can reach current readings and alerts. A withheld tail blocks promotion of an earlier reading during replay. The live-delivery watermark suppresses completed replays. A process death after delivery and before writing the watermark can repeat the same live delivery.

## Offline verification

The [oracle setup](../tools/caresens-oracle/README.md#setup-and-reproduction) describes the local arm64 reference binary and Python, NumPy, Kotlin and JDK setup. The reference SHA-256 is `0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`. It is used by the host verification only.

```sh
export CARESENS_REFERENCE_LIB=/absolute/path/to/arm64-v8a/libCALCULATION.so
python3 tools/caresens-oracle/managed_driver_replay.py
python3 tools/test-air-driver.py library
python3 tools/test-air-driver.py gatt
./gradlew --offline :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
python3 tools/caresens-oracle/acceptance_baseline.py \
  --output /absolute/path/to/new-baseline-run --jobs 3
```

The Android tests use the same simulated GATT peer with the actual Java and Kotlin callbacks. They compare discovery, subscription, registration, authentication, start/factory exchange, record requests and backfill ordering across a restart. Additional managed cases cover PIN handoff and a rejected bond, wrong peers, duplicate and ahead records, prefix replay after migration, and history versus live delivery. Android transport and JNI calls in these tests use test doubles.

The host replay drives the production C++ C5 parser, history writer and migration guard with the pinned vendor engine. It sends byte-identical packets through the Kotlin parser, session, journal and engine. The paired comparisons check raw cursor continuity, final sequence, timestamp, data type, raw error mask, two-way publication eligibility, glucose, trend and history values and IDs. The host substitutes the Android poll/result plumbing and checks legacy smoothing rewrites separately. Floating-point comparisons require equal NaN placement and an absolute tolerance of `1e-7` for finite glucose, history and trend. Cases use the existing calibration scenarios plus injected transmitter errors.

| Replay | C5 inputs | Eligible | Resumed from a vendor checkpoint |
|---|---:|---:|---:|
| Normal life | 4,320 | 4,320 | 3,455 |
| Clock-fill boundaries | 180 | 180 | 98 |
| Error-2 plateau | 1,500 | 500 | 780 |
| Transmitter errors | 1,200 | 1,197 | 600 |

Each case also restarts after more input. The clock-fill case exercised two multi-output records and verifies that pickup uses the raw sequence even when the output sequence has moved ahead.

At driver revision `c890ad6f3`, each standalone variant passed all 14 focused GATT and session tests. Both APKs contained the two expected `libg.so` binaries. APK entry inspection and `llvm-readelf --dynamic` confirmed the vendor library was absent from the APKs and from the ELF dependency lists. A packaging control with the actual arm64 reference installed as a Gradle input retained the exact vendor bytes in ordinary debug APKs and excluded them from standalone APKs.

All 30 frozen checks passed. The run started at `f127fa514d574d4cb0ad37fed52126af9c182b88`. The fingerprinted sources stayed unchanged, and the full Android task ran after the bond recovery change and its test landed at `c890ad6f3`. Mobile reported 6,524 tests with one skip, and Wear reported 4,664 with nine skips. Both reported zero failures or errors.

All 16 combined cohort summaries match the accepted archive field for field. Across the 2,787,798 measured inputs in the [frozen report](caresens-air-handoff/acceptance-audit.md#final-combined-results), there were zero raw-mask, publication, data-type, delay-flag, glucose or trend differences above the documented gates. This includes all three mixed seeds and specifically zero rapid-rise or trend differences on seed 610711.

## Outstanding physical evidence

There was no physical sensor available. The remaining checks are Android BLE timing and pairing on a real phone and watch, factory frame shapes and transfer boundaries across transmitter firmware, and how much raw history a transmitter actually resends after an interruption or upgrade. Fresh activations using pre-v2 factory parameters need compatible captured data before enablement. Migration was checked against states emitted by the pinned library and synthetic stored history. The app has yet to exercise a same-package upgrade from a real active session with its on-device legacy files. Live delivery and history consumers were exercised through simulated callbacks and test stores; alerts and downstream synchronization still need observation on an actual installation.
