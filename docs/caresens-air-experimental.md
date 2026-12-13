# CareSens Air managed collector

The managed driver uses Kotlin for the CareSens Air GATT handshake, raw record parsing, persistent cursor and calibration. It reuses the existing QR setup, Android Bluetooth transport and Juggluco sensor identity, history and live delivery. Calibration is the accepted engine from [PR #1041](https://github.com/ctqvva/JugglucoNG/pull/1041). Its [functional specification](caresens-air-handoff/README.md) and [frozen acceptance criteria](caresens-air-handoff/acceptance-audit.md) also govern this integration.

Ordinary Mobile and Wear builds use the managed collector. The proprietary calculation library and legacy execution code have been removed from the app. Offline verification covers calibration, the BLE protocol and migration. Physical CareSens Air use is still experimental pending phone and watch testing with a sensor.

## Build and diagnostics

Build the normal release APKs from the checkout root with the Android SDK, NDK and JDK configured.

```sh
scripts/restore-build-inputs.sh
./gradlew --offline :Common:assembleMobileRelease :Common:assembleWearRelease
```

The default build includes `arm64-v8a` and `armeabi-v7a`. Both paths for `libCALCULATION.so` are retired in the distribution manifest, which also excludes stale local copies from APK packaging. The normal application ID and signing requirements apply. A same-package, same-signing-key update can read the installed sensor files. Earlier isolated experimental APKs lived in a separate Android data directory.

Release builds include the `CareSensAirManaged` sensor trace for Bluetooth, storage and calculation diagnostics. Sensor status also displays persistent gaps and whether the collector initialized through enrollment, migration or journal recovery.

## Existing sensors and restart

The migration keeps the existing sensor ID, PIN, Bluetooth address and readings. It verifies the connected transmitter serial before loading state. The initial import reads the legacy `sensorInfo` and `generated` files without opening the vendor library or writing to either file. The native reader checks the file sizes, state start time against the saved factory or native start, raw and final cursors, and native history edge before handing the snapshot to the Kotlin engine. Kotlin checks the finite factory coefficients against the accepted engine's supported range. The [state format documentation](caresens-air-handoff/state-format.md) describes the vendor-state import. The raw `seq_prev` controls the next BLE request; the final output sequence can be higher after clock fills.

If the checkpoint is missing or fails those checks, the driver reads factory data again over BLE and requests raw records starting at sequence 1. It keeps the native sensor start separate from the factory clock. If a gap persists on two requests from the same cursor, the driver accepts the earliest sequence in the retry batch. This applies even when the transmitter's retention window moves between requests. If no raw records are available, the collector keeps polling and waits for a record it can use.

When the earliest record is mid-wear and no checkpoint or earlier record established the engine, initialization uses the original sequence, timestamp and samples with the same empty calculation state used by the legacy path. When a valid prefix or checkpoint already exists, the engine keeps that state across the gap. Calibration and publication still apply their existing validity checks. Late initialization matches the vendor starting from the same records. Missing input means the state can differ from an uninterrupted full wear. A retired private-engine journal is left intact.

After import or fresh factory setup, the driver stores a config and raw journal bound to the sensor and engine. The journal retains the raw packet, receive time and the exact measurement timestamp passed into calibration. Calculation and journal sync precede cursor advancement and external publication. After a process restart, the driver replays once from the saved baseline. The reader checks legacy CSR1 and CSR2 journals before upgrading to CSR3, which records forward gaps using the original raw sequence numbers. Sensor status identifies the first missing range and whether collection began through enrollment, migration, or journal recovery. This diagnostic survives process restart.

Ordinary GATT disconnects retain the same calculation state and pending batch tail. An incomplete or bad-checksum final entry is truncated and requested again. Invalid journal headers, incorrect configuration bindings, structurally invalid records and other proven corruption are moved aside, with up to two retained copies per sensor. This includes records with guessed timestamps from the earlier experiment. Transient read failures follow storage retry. Recovery again prefers a compatible checkpoint or complete raw prefix before allowing late initialization. Storage and calculation errors have distinct sensor status messages. A calculation exception leaves the failing raw record uncommitted so the collector can retry it from the durable cursor.

A retained legacy history edge suppresses both poll publication and smoothing rewrites through that edge. Native history is written before the corresponding poll row. On restart the native poll tail avoids replaying stored writes, while a fresh pending tail can still go through live delivery. For new readings, the shared native history writer uses the same IDs and 0.1 mg/dL precision.

If a disconnect interrupts publication after a raw record has become durable, the next verified connection replays the journal before requesting newer records. After an explicit empty reply more than 310 seconds after the last journaled measurement, the next request can step back by one sequence, up to two total. The durable cursor and duplicate filtering still govern calibration. A newly accepted record restores requests to the durable cursor.

## Deliberate differences from the legacy driver

- The native sensor ID combines four expiry digits with the 12-byte QR serial. The Bluetooth callback can receive only the last 11 characters. The collector reads the complete QR serial from the active stream’s stored scan, compares it with characteristic `c4de8544` after trimming trailing NULs, and authenticates with the verified BLE value. [Issue #534](https://github.com/ctqvva/JugglucoNG/issues/534#issuecomment-7647615839) shows the short callback name and repeated failures before pairing. The trace omits the characteristic bytes, so the exact wire representation still needs hardware confirmation.
- The collector verifies the full transmitter serial before pairing. Only a successful read of a different, well-formed serial excludes that address. Discovery failures and missing GATT attributes retry with backoff. Numeric software revisions use numeric comparison. Other strings use the legacy comparison. As in the legacy path, unusual QC flags are logged and only a reported key-check failure clears the verified bond. A short reply without a complete QC/key pair can still continue.
- Registration and already-bonded data subscriptions keep their legacy 100 ms pauses. An explicit positive registration rejection switches subsequent attempts to the already-used flag. The on-disk registration marker still requires success.
- The factory transfer must pass CRC. The managed path accepts the full legacy inline CRC and the established short-transfer variant. The managed JNI uses the legacy native factory initialization and per-frame copy rules, including bytes 434–445. The C0 clock still controls native sensor identity/history scheduling while transferred bytes may replace the packed factory clock.
- Duplicate frames cannot mutate calibration. A batch can fill an out-of-order hole before closing. A frame with a transmitter error is journaled and reported to native sensor status without entering calibration.
- A transmitter time at or above the legacy epoch sentinel goes into calibration unchanged. Earlier values use the legacy C4 count, C5 batch index and receipt-time calculation. Live delivery independently applies the native age gate. Only the latest publishable batch tail can reach current readings and alerts. Acquisition follows recent transmitter record timing even when calibration withholds glucose.
- With the existing alarm-clock setting enabled, CareSens uses the app's wake-capable reconnect alarm. The executor handles delays when the setting is off or alarm setup fails. A planned disconnect keeps phone/Wear ownership while the last accepted local reading is fresh. If readings stop long enough for that proof to expire, the peer can take over. Standing down cancels any pending reconnect.
- A newer clock accompanying only already-consumed sequences is reported as a possible transmitter reset. The collector keeps its durable data until it can establish the recording epoch. A transmitter end notification allows the current batch to drain and does not finish the native sensor on its own. The live publication watermark suppresses completed replays. A process death after delivery and before that watermark can repeat a delivery.

## Offline verification

At the production cutover, restoration from the checksum-pinned 1.2.3-Alpha APK supplied all eight active JNI inputs and skipped both CareSens libraries. The ordinary Mobile and Wear release builds succeeded. APK inspection confirmed the normal non-debuggable package, all eight pinned library hashes and `libg.so` in both ARM ABIs. The APKs retained the managed diagnostics and checkpoint import JNI, with no legacy Java collector, `libCALCULATION.so` entry or native dependency on it.

On cutover revision `709ba0908`, Mobile and Wear each passed 108 focused tests with no skips. Both host driver harnesses and all 104 distribution tests passed. Replaying the pinned vendor matched 7,794 wire inputs, 5,283 checkpoint continuations and 1,000 cold late-start inputs. The three frozen mixed runs for seeds 610701, 610702 and 610711 reproduced their archived JSON summaries byte for byte. Seed 610711 again reported zero rapid-rise flag and trend differences. The full 30-check acceptance result below is the earlier frozen run.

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

The Android tests drive the managed Kotlin GATT callback, including the legacy wire commands for activation and restart. The host GATT harness exercises the archived Java callback methods. The managed tests exercise the reconnect scheduler through a simulated radio opener, including missing attributes, storage recovery and an unexpected disconnect with a pending reading. They cover record counts, out-of-order records, duplicates, complete replay after a gap, and bounded late initialization for enrollment, migration without a usable checkpoint, and corruption recovery. They check that publication and smoothing preserve the old history boundary after restart. Additional regressions cover calculation-error retry, quarantine retention and reset diagnostics. Invalid magic, configuration binding and persisted sequence numbers each exercise quarantine and reconnection. Live delivery and the Room history-window entry point are observed at their shared Android integration seams.

The host runs the native legacy C0/C2 factory JNI functions and managed configuration JNI function against the same fixture bytes and compares all 446 bytes. It covers different continuation boundaries, legacy header versions, and overwritten and preserved start fields. Wire replay also calls the managed JNI history writer and compares the resulting timestamps and 0.1 mg/dL values against actual legacy native history writes. The host substitutes the native storage and Android side effects. The pinned algorithm is invoked through the archived legacy C5 path.

| Replay | C5 inputs | Eligible | Fresh by the native age rule | Resumed from a vendor checkpoint |
|---|---:|---:|---:|---:|
| Normal life | 4,320 | 4,320 | 4,320 | 3,455 |
| Clock-fill boundaries | 180 | 180 | 180 | 98 |
| Error-2 plateau | 1,500 | 500 | 500 | 780 |
| Transmitter errors | 1,200 | 1,197 | 1,197 | 600 |
| Ordered gaps | 234 | 234 | 234 | 134 |
| Delayed backfill and clock fallback | 360 | 360 | 30 | 216 |

Across these cases, 7,794 packets and 5,283 checkpoint continuations matched for final sequence, time, data type, raw mask, eligible glucose, trend and history. The clock-fill case generated two multi-output calls. The 360-record backfill had 30 C4 batches, 60 sentinel-time C5 frames and 330 age-withheld live candidates. The host restart timed a 4,310-record journal replay separately from append and Android I/O.

The second Opus follow-up also passed 1,000 cold late-start inputs against the legacy C5 path with empty vendor state. One suffix begins at sequence 1200 with no existing history and the other begins at sequence 1500 with an existing publication edge. The paired calculation results matched for both cases, including 524 eligible and 476 withheld inputs. Managed journal restart reproduced the continuation in each case. This comparison covers the same retained suffix on both paths, while the Android regressions test preservation of previously published glucose and smoothing. The follow-up passed all 50 focused CareSens and native history ownership tests on each of Mobile and Wear, plus both native driver harnesses.

The Opus follow-up measured 290 ms for that restart on the arm64 development host with JDK 17. This measures journal read and calibration replay. It does not measure Android flash writes, background contention or BLE latency.

The focused standalone Gradle run passed 51 Mobile and 45 Wear tests with no skips. It included the CareSens driver suites and shared native-history ownership tests, plus the Mobile alert episode tests. Both standalone APKs bundled `libg.so` for arm64-v8a and armeabi-v7a. ZIP and ELF inspection found no `libCALCULATION.so` entry or dynamic dependency.

| Opus finding at `e695b1257` | Offline acceptance |
|---|---|
| 1. Reconnect dispatch | The managed scheduler reaches the radio opener and brings a replacement simulated GATT through discovery after backoff. |
| 2. Address rejection | Missing service and registration attributes leave the address eligible. A successful read of a different serial rejects it. |
| 3. Raw gaps | Tests exercise in-batch repair, retry from the durable cursor, and persisted continuation with established or newly initialized state. |
| 4. Factory overlay | Both JNI paths produce identical 446-byte blocks across full, short, uneven and pre-v2 fixtures. The full fixture asserts distinct values at 434–445. |
| 5. Protocol compatibility | Tests cover trailing C5 bytes, short app info and nonnumeric revisions. Nonstandard QC is logged using the legacy distinction from key failure. |
| 6. Timestamp behavior | Native replay delivers matching timestamps and masks with delayed delivery and legacy C4/C5 fallback. Unit coverage preserves a future sensor clock for calibration. |
| 7. Journal replay on disconnect | An unexpected disconnect reconnects with one engine instance and the durable cursor. Process restart exercises native tail deduplication separately. |
| 8. Cadence during withholding | A transmitter-error C5 keeps the normal cadence and does not call the live delivery seam. |
| 9. Storage and sensor status | Tests cover short and bad-CRC tails, interior corruption, quarantine and scheduled recovery, and the native sensor-error flag and timestamp. |

In the original integration at `c890ad6f3`, each standalone variant passed all 14 focused GATT and session tests. Both APKs contained the two expected `libg.so` binaries. APK entry inspection and `llvm-readelf --dynamic` confirmed the vendor library was absent from the APKs and from the ELF dependency lists. A packaging control with the actual arm64 reference installed as a Gradle input retained the exact vendor bytes in ordinary debug APKs and excluded them from standalone APKs.

All 30 frozen checks passed. The run started at `f127fa514d574d4cb0ad37fed52126af9c182b88`. The fingerprinted sources stayed unchanged, and the full Android task ran after the bond recovery change and its test landed at `c890ad6f3`. Mobile reported 6,524 tests with one skip, and Wear reported 4,664 with nine skips. Both reported zero failures or errors.

All 16 combined cohort summaries match the accepted archive field for field. Across the 2,787,798 measured inputs in the [frozen report](caresens-air-handoff/acceptance-audit.md#final-combined-results), there were zero raw-mask, publication, data-type, delay-flag, glucose or trend differences above the documented gates. This includes all three mixed seeds and specifically zero rapid-rise or trend differences on seed 610711.

The Opus follow-up keeps the accepted Kotlin calibration sources, corpus runner and golden fixtures byte-for-byte unchanged. The new evidence is collector integration replay and focused tests. The full frozen result above remains the calibration baseline.

## Outstanding physical evidence

There was no physical sensor available. The remaining checks are Android BLE timing and pairing on a real phone and watch, factory frame shapes and transfer boundaries across transmitter firmware, and how much raw history a transmitter actually resends after an interruption or upgrade. Factory versions below v2 now use the legacy native transfer rules. Their actual factory blocks and the resulting calibration still need capture-based validation during physical validation. Migration was checked against states emitted by the pinned library and synthetic stored history. The app has yet to exercise a same-package upgrade from a real active session with its on-device legacy files. Live delivery and history consumers were exercised through simulated callbacks and test stores; alerts and downstream synchronization still need observation on an actual installation.
