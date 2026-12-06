# Futan CGM — managed BLE driver + pure-Kotlin algorithm

Date: 2026-11-24
Status: scope approved, implementation pending

## Intent and why

The user wants a new managed BLE driver for the **Futan** CGM sensor in JugglucoNG, following the
structure of PR #1011 (Instara G1). The vendor app `com.cofoebiotech.fulltime.global` v1.0.0.3
was obtained as `Futan_1.0.0.3_APKPure.xapk` and decompiled statically with jadx. No physical
sensor, capture or vendor account is available. Therefore the driver must be verifiable offline
with unit tests and must not claim hardware validation.

The work is explicitly staged: **phase 1 = skeleton** (wire protocol, state machine, wiring,
tests), **phase 2 = pure-Kotlin glucose algorithm port** validated against a Unicorn oracle, then
the rest (UI onboarding, telemetry, full lifecycle, hardware validation). The user approved the
port track on 2026-11-24: the vendor `.so` must not ship in the final app.

## Critical finding that shapes the scope

**The glucose value is not present in any notification.** The device sends 20 raw ADC values,
temperature, battery and timestamps in an AES-CTR-encrypted 56-byte record. The vendor app calls
`MyFullJni.nativeSequence(adc[20], median, order, k, b, temperature, p)` in
`libfulltime-lib.so`/`libalgorithm_shared.so` to compute mmol/L from those values
(`PROTOCOL.md §6.3`, evidence `GlucoseRecord.java:88-106`, `MyFullJni.java:31-35`).

Consequences:

- Phase 1 publishes **no glucose** into the app's reading funnel. A driver that published raw ADC
  as glucose would be actively dangerous.
- Phase 1 models a decrypted record as `FutanRawRecord` (order, state, battery, temperature,
  ADC[20], timestamp) and keeps it behind a pure-Kotlin `FutanPublishSink`-style seam.
- Phase 2 ports the algorithm to pure Kotlin and validates it against a Unicorn oracle. No vendor
  `.so` is shipped and no algorithm is guessed: every ported function is differentially tested
  against the shipped binary. This is OQ-6's resolution, not an unresolved blocker.

## Goals (phase 1)

- Fully recover and encode the wire protocol that static analysis supports: UUIDs, frame builders,
  CRC-16/CCITT-FALSE, notification parsers, AES key derivation + CTR decryption, decrypted-record
  parser, settings/auth subcodes.
- Add a pure state machine `FutanSession` reproducing the vendor handshake/subcode walk and history
  cursor logic, emitting declarative actions rather than touching Android APIs.
- Add `FutanPersistence` (SN, MAC, activation time, last index, interval) with bounded validation.
- Wire the identity layer so the app can recognise a persisted Futan sensor: family, sensor kind,
  vendor/type/badge/source mappings, `ManagedSensorIdentityRegistry`, source resolver.
- Add a minimal `FutanBleManager` that connects by MAC, discovers services, enables the five
  notify characteristics, authenticates, walks the subcode sequence and routes notifications into
  the session. It stores no readings and publishes no glucose.
- Unit-test the codec, key derivation, record parse, state machine and wiring without hardware.
- Compile mobile and wear; keep the architecture gate green.

## Non-goals (phase 2 or later)

- No glucose computation, no `processExternalCurrentReading`, no Room/native mirror writes.
- No setup wizard, UI entry points, translated strings, or sensor art changes. (Two default-locale
  string resources are unavoidable because the vendor/type enums require a label resource; see
  `Builder-check resolutions`.)
- No firmware update, clear-history, time-write or factory-reset flows beyond what the handshake
  strictly requires (activation-time write is a stub action, not implemented in BLE manager).
- No reconnect/backoff/pause hardening beyond a single disconnect-and-stop policy.
- No native/JNI code, no vendor `.so` in the repository.
- No cloud/account API and no claims about real-sensor behaviour.

## Anti-goals

- Publishing raw ADC as a glucose value.
- Hard-coding an unconfirmed unit, SN→hex derivation, or IV length as "verified".
- Inventing a history ACK: the vendor sends none; completion is the `[5]&1` last-frame bit.
- Copying the known lifecycle defects from PR #1011 into the new manager.

## Constraints and evidence

Static source of truth: `PROTOCOL.md` in private temp
(`/private/var/folders/wh/0bz40mys3llb9f7smhc16xt00000gn/T/opencode/futan-recon/PROTOCOL.md`),
derived from jadx output at `…/futan-recon/jadx/sources/`. It is **not** copied into the repo —
it contains vendor implementation detail and no personal data, but it is analysis working material.
Protocol traceability lives there and in this document; production code carries no comments.

### BLE layout

| Purpose | Service | Characteristic |
|---|---|---|
| Settings notify | `180A` | `2AAC` |
| Device-state notify | `180A` | `2AAE` |
| Settings write (generic commands, SN) | `180A` | `2AAB` |
| Time / activation write | `180A` | `2AAD` |
| Auth notify / write | `181E` | `2AA5` / `2AA4` |
| Realtime notify | `181F` | `2AA7` |
| History notify / request write | `181F` | `2AA9` / `2AA8` |
| CCCD | — | `2902` |

Discovery filters: connect by MAC; name prefix `CB/CC/SB/SC`; `RSSI > -90`. No advertised-service
filter was found (OQ-2).

### Frames

- Generic command: `02 07 4A <sub:u8> 03 <CRC16_LO> <CRC16_HI>` written to `2AAB`.
- Auth: `02 13 2A <authKey:8> 01 <encSlice:4> 03 <CRC16>` written to `2AA4`.
- History request: `02 0A 3D <start LE16> <count LE16> 03 <CRC16>` written to `2AA8`.
- CRC-16/CCITT-FALSE: poly `0x1021`, init `0xFFFF`, non-reflected, no final XOR, over all bytes
  except the final two; appended little-endian.
- Realtime notify (`2AA7`): `[0]=0x02`, `[2]=0x3C`, `[3..58]` = 56-byte ciphertext,
  `[59..60]` = CRC16.
- History notify (`2AA9`): `[0]=0x02`, `[2]=0x3D`, `[3]` = record count, `[5]&1` = last frame,
  records at `6 + i*52` (56 for the alternate generation), CRC16 at the end. No host ACK.
- Settings/device-state/auth notify: short frames, subcode at `[3]`, parameters from `[5]`.

### Handshake (vendor subcode walk)

Enable `2AAC`/`2AAE`/`2AA5` → send auth → auth notify `[3]==0` → `02` (max index) → `03`
(battery) → `01` (device state) → `11` (activation time; if zero, phase 2 writes it) → `0D`
(ready time) → `0C` (latest index) → open `2AA7`/`2AA9` → stream.
Settings subcodes 1/2/3/4/5/7/8/9/11/12/13/14/16/17 are parsed into typed state; only the ones the
walk needs are acted upon in phase 1.

### Decryption / record layout

Key derivation from auth key (8 bytes) + slice (default `AABBCCDD`) with Caesar shift `(3,6)` of
`"cofoCGM"` and XOR (PROTOCOL §6.1); AES-128-CTR, IV from a 31-zero hex literal → **15 bytes**,
which stock JCE rejects (OQ-1). Phase 1 isolates IV construction in one function, pads to 16 bytes
behind a named constant, and pins the behaviour with a test; it does not claim the vendor's
provider behaviour.

Decrypted record (LE): `[0..1]` order, `[2..3]` state, `[4..5]` battery, `[6..7]` temperature
×0.01, `[8..47]` 20×u16 ADC ×0.01, `[48..51]` unix seconds (realtime) or 8-byte date form
(history). `order > 4043` is dirty data and is dropped.

## Decisions (builder calls, not user choices)

- Family `FUTAN(10)` in `ManagedSensorUiFamily`: `9` is taken by the still-open PR #1011, so `10`
  avoids a collision; 0..15 fits the 4-bit native field.
- Sensor kind `SENSOR_KIND_FUTAN = MANAGED_KIND_BASE | 10` (`0x100A`).
- Vendor `FUTAN`, type name `FUTAN_CGM`, badge `FT`; source label `"Futan"`.
- Sensor id = the 14-character SN string, validated as bounded printable ASCII. Auth uses a
  14-char SN plus a separate 8-byte key input; the SN→hex derivation is explicitly unresolved
  (OQ-3), so the wizard/API takes the hex key material as a separate field in phase 2. Phase 1
  persistence stores both `sn` and `authKeyHex`, and the manager refuses to authenticate if either
  is missing rather than guessing.
- SN/keys are secret-like material: never logged, never committed, placeholders only in tests.
- `SENSOR_GEN = 0`, the same value every managed driver uses.
- No native code; `libfulltime-lib.so` is never extracted into the repo.

### Builder-check resolutions

A fresh builder review raised three questions. All are settled here as builder calls; none need a
user decision because phase 1 has no user-visible surface.

1. **History cursor.** No reading store exists, so the vendor's gap detection cannot be reproduced.
   Phase 1 uses a strictly monotonic cursor: `start = lastIndex + 1`, `count` bounded by a single
   constant (50), advance on each accepted record, completion on `[5]&1`, and persist `lastIndex`
   on completion. A reconnect re-requests from the persisted cursor. No gap scan, no DB.
2. **Seeding.** `FutanRegistry.addSensor(context, sn, authKeyHex, mac, activationMs?)` is the
   internal seeding entry point for tests and the future wizard. Phase 1 does no scanning and has
   no UI; the manager refuses to authenticate if SN, auth key hex or MAC is missing.
3. **Labels.** `SensorVendor.FUTAN` and `SensorTypeName.FUTAN_CGM` need a `labelRes`. Add exactly two
   entries to the default `values/strings.xml` only; all other locales fall back to the default.
   No translated strings are added, and nothing displays them in phase 1, so the fallback is
   harmless. Translations belong to phase 2's UI onboarding.

## Pure-Kotlin algorithm track (approved)

Binaries extracted from `config.armeabi_v7a.apk` into private temp (never in the repo):

- `libfulltime-lib.so` (8396 B) is a thin JNI shim. `Java_…_nativeSequence` at `0xf5c` calls
  `cofoe_sequence`; `nativeTrend` at `0x16a0` calls `trend_flag`.
- `libalgorithm_shared.so` (224472 B) is stripped but **keeps its dynamic symbol table with
  meaningful names**: `cofoe_sequence`, `process_sequence`, `process_glucose_sequence`,
  `moduleA_fun1..3`, `moduleB_fun`, `moduleC_fun`, `moduleD_fun`, `moduleE_fun`, `moduleG_fun`,
  `moduleH_fun`, `moduleJ_fun`, `moduleM_fun`, `moduleT_fun`, `trend_flag`, `linear_fitting`,
  `quantile`, `calc_mean/std`, plus `init_module*_context` and `set_algorithm_var` for global state.
- `cblas_dgemv` is imported from OpenBLAS. Only the call sites on the glucose path matter; if it is
  on that path, the single matrix-vector multiply is reimplemented in Kotlin rather than porting
  OpenBLAS.

Tooling already present: Ghidra headless
(`/opt/homebrew/opt/ghidra/libexec/support/analyzeHeadless`), radare2 6.1.4, and Unicorn 2.1.4 with
`pyelftools` in `~/Projects/Dia/anytime-native/venv`. The proven pattern is
`~/Projects/Dia/anytime-native/emu_ct3.py`: emulate the shipped kernel on synthetic inputs, stub
libc imports, and compare the Kotlin port sample-by-sample (CT3 reached 200/200 exact matches).

Steps:

1. Create the private RE workspace `~/Projects/Dia/futan-native/`; copy the two `.so` files there.
   Nothing from it is committed.
2. Ghidra headless decompile `cofoe_sequence` and its transitive callees to C pseudocode. Separate
   the glucose path from prediction/cJSON/UI helpers. Record function addresses and signatures.
3. Build an ARM32 Unicorn oracle calling `cofoe_sequence` with synthetic input sequences
   (20 ADC values, temperature, k/b, previous median, order, `p = 1.1f`). Stub libc imports
   (`malloc/free/memcpy/memmove/memset/log/pow/powf/round/roundf/ceilf/floor/fmax/fmin/qsort`).
   Because the algorithm is stateful (`init_module*_context`, `set_algorithm_var`, previous
   median), the oracle replays sequences, not isolated samples.
4. Port each glucose-path function to `FutanAlgorithm.kt` in pure Kotlin, adding a differential test
   that feeds the same vectors to the Kotlin code and to a recorded oracle output file.
5. Only when the port matches the oracle, remove `FutanRawRecord`-only publication and route the
   computed mmol/L through the standard app funnel.

Acceptance: a recorded vector set (private temp, generated by the oracle) with exact expected
outputs; the Kotlin test must reproduce all of them. No real sensor required for this gate. A real
sensor session remains the final sanity check, not the port's correctness gate.

## File plan

Create under `Common/src/main/java/tk/glucodata/drivers/futan/`:

- `FutanProtocol.kt` — UUIDs, subcodes, CRC-16, frame builders, notify parsers, AES key derivation
  + CTR decrypt, decrypted-record parser, `FutanRawRecord`, trend codes. Pure Kotlin.
- `FutanSession.kt` — connection/auth/subcode/history state machine and declarative `Action`s.
- `FutanPersistence.kt` — SN, auth key hex, MAC, activation time, interval, last index.
- `FutanDriver.kt` — `interface : ManagedBluetoothSensorDriver, ManagedSensorMaintenanceDriver`,
  UI snapshot with serial/address/status (no glucose).
- `FutanIdentityAdapter.kt` — `ManagedSensorIdentityAdapter`.
- `FutanRegistry.kt` — `addSensor`, `findDriver`, retire stale drivers.
- `FutanBleManager.kt` — minimal GATT FSM: MAC scan match, connect, discover, enable 5 CCCDs,
  auth write, subcode writes, notify routing into the session, raw-record sink. No reading storage.
- `FutanPublish.kt` — `FutanRawRecord` sink interface and a no-op/in-memory sink for tests.
- `FutanAlgorithm.kt` — phase 2, pure-Kotlin port of the glucose path, added only after the oracle
  differential gate is green.

Modify: `ManagedBluetoothSensorDriver.kt`, `ManagedSensorIdentityRegistry.kt`,
`SensorSourceResolver.java`, `SensorVendor.kt`, and `res/values/strings.xml` (two default-locale
labels only).

Tests under `Common/src/test/java/tk/glucodata/drivers/futan/`:
`FutanProtocolTests` (CRC vector, frame builders, notify parsers, key derivation pinned literal,
record parse, dirty-order rejection), `FutanSessionTests` (handshake order, auth failure, subcode
responses, history completion), `FutanPersistenceTests`, plus `FutanWiringTests` for family/kind/
vendor/registry mappings.

## Verification

- `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.futan.*"`
- `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.FutanWiringTests"`
- `./gradlew :Common:testWearDebugUnitTest`
- `./gradlew :Common:assembleMobileDebug :Common:assembleWearDebug -PjugglucoAbi=arm64-v8a`
- Confirm no new strings/UI entry points exist yet (phase 1 deliberately has none).
- Phase 2: recorded oracle vectors reproduced exactly by `FutanAlgorithm.kt`.

## Open questions

OQ-1 IV length; OQ-2 unknown notification bytes; OQ-3 SN→hex derivation — resolved below; OQ-4 auth
key slice origin; OQ-5 no history ACK; OQ-6 algorithm port — resolved by the pure-Kotlin oracle track
above; OQ-7 realtime frame length; OQ-8 52 vs 56-byte generations; OQ-9 two skipped decompilation
methods. Full evidence in `PROTOCOL.md`.

### OQ-3 resolution (2026-11-29)

The vendor stores `save_Device_Params` as an 8+ character **decimal** string: `k` is the first four
digits × 0.001 and `b` is the remaining digits × 0.001, both HALF_DOWN-rounded to three decimals.
For the 14-character sensor SN used by this driver the vendor takes the SN's **last eight digits**
(`y0`/`x0` while the stored serial number is <= 14 chars). Longer scan codes use a different branch:
`z0` zero-pads the decimal value of `parseInt(sn[10..16], 32)` to eight chars, while `x0` subtracts
`parseInt(sn[4..10], 16)` first. A 14-character SN passed to `z0` throws. The derivation was
reconstructed from the decompiled vendor app and confirmed on-device by reflectively invoking the
vendor's real static methods under `app_process32` with synthetic SNs (no real sensor data).
`FutanCalibration.fromSn` implements the 14-character path; the two long-code paths are preserved as
`fromLongScanCode`/`fromLongSensorCode` and pinned by on-device literals in unit tests.

## What is left to the builder

A separate plan covers implementation in this order: phase 1 skeleton, then the oracle harness and
Kotlin port, then — after both are green — the user-visible integration (setup wizard + UI + all
locales, telemetry surfaces, full reconnect/pause lifecycle) and one real sensor session to close
the remaining open questions.

## Phase 2 completion (2026-11-29)

The algorithm is a pure-Kotlin port validated differentially against the shipped
`libalgorithm_shared.so` on-device (NDK armv7a harness, not Unicorn — Unicorn cannot execute the
Thumb-2 VFP path). Four synthetic fixtures live in `Common/src/test/resources/futan/`:

- `vectors.json` — original 40 sequences x 12 steps, kept as a compatibility fixture (480 steps).
- `vectors-long.json` — 40 sequences x 60 contiguous native orders 1..60 (2400 steps).
- `vectors-orders.json` — 40 sequences x 140 sampled steps covering the moduleG/H thresholds
  180, 288, 588..600, 2016 and 4030..4044 (5600 steps).
- `vectors-contiguous.json` — 2 sequences replayed over **every** native order 1..4044 without
  gaps (8088 steps), so the long-horizon state trajectory of a complete sensor session is
  differentially covered, not just the branch thresholds.
- `vectors-levels.json` — 40 sequences x 173 steps with k/b spanning glucose levels 0..8.3 mmol/L,
  exercising the fitted-value branches including the >5.5 clamp (6920 steps).

`gstate.json` pins 41 direct `moduleG_fun` calls on crafted contexts (stable-window entry at
order 150, per-step decay, exit at order 153, order-180 disable and the >5.5 clamp), replayed by
`FutanAlgorithmGStateTests`. Worst observed output deviation across all fixtures is below 2e-5
mmol/L, which is the oracle JSON's 6-decimal rounding tolerance; the publication bound is
`FutanPublish.MAX_VALIDATED_ORDER = 4044` (native order = raw order + 1, matching
`FutanProtocol.MAX_ORDER`). Orders beyond that bound are dropped, never approximated.

No vendor `.so` is shipped. Simu state (151-point grid + 151x151 row-stochastic matrix) is emitted
as numeric Kotlin literals in `FutanTables.kt`; the moduleG long-horizon state machine is in
`FutanAlgorithm.kt`. Hardware validation remains outstanding.

## LO/HI display policy — decision (2026-11-29)

The vendor app additionally clamps displayed values below 2.0 mmol/L to `LO` and above
25.0 mmol/L to `HI` (static decompilation of the vendor's `GlucoseRecord.java`, ~lines 200-217).
This is a display convention of the vendor UI, not part of the BLE protocol or the glucose
algorithm.

**Decision: keep the app-wide clamp/alarm behaviour; do not add a Futan-specific LO/HI clamp.**
`FutanPublish` emits the algorithm's numeric mmol/L and its ×18 mg/dL unchanged to
`HistorySyncAccess`, `VirtualGlucoseSensorBridge` and
`SuperGattCallback.processExternalCurrentReading`. Range rendering and low/high alerts remain
with the app's existing thresholds, alert engine and notification channels
(`GlucoseRangeColors`, `AlertRuntimeManager`, `Notify`), so a Futan reading obeys the user's
configured thresholds exactly like any other sensor. No driver code substitutes `LO`/`HI`,
and no raw value sent to storage or exchange is altered.

Reasoning: in a medical app a sensor-specific hard clamp would hide the measured number behind
the app's configurable thresholds, could suppress or duplicate low/high alerts when a user's
threshold lies inside the vendor's clamp window, and would create a second source of truth for
out-of-range handling. The earlier review deliberately left this to the existing app clamp.
`FutanPublish.map` only rejects non-finite or physiologically implausible values (`<= 0` or
`> 40` mmol/L) before publication and rolls back the algorithm snapshot on rejection; that is
data validation, not a display clamp. Consequence: the vendor's exact `LO`/`HI` glyphs are not
reproduced. If product later requires them, that must be an app-wide display-layer decision,
not a mutation inside this driver.

## Algorithm state across app restart (I6 caveat)

`FutanAlgorithmStateCodec` serialises the complete `FutanAlgorithm.Snapshot` (grid state,
long-horizon moduleG state, Kalman state and last order) into a versioned little-endian Base64
string. `FutanPersistence` binds it to the sensor SN, clears it on sensor change, and
`FutanAppSink` restores it at construction and commits it after every accepted reading. Corrupt
or truncated state is rejected and a fresh algorithm is used; if persistence fails, the sink
rolls back algorithm state and last order and skips publication.

**Caveat:** the vendor reinitialises its simu grid state when its process restarts. Restoring the
evolved state deliberately continues the session across an app restart instead of mirroring that
reset. There is no oracle for the restart case, so this is a continuity choice, not a
differentially validated claim about vendor restart behaviour.

## Real-sensor validation boundary — experimental driver

Validated without hardware:

- Static RE of the vendor app and `libalgorithm_shared.so`; no vendor `.so` is shipped.
- On-device oracle: an NDK armv7a harness `dlopen`s the shipped library (Unicorn cannot execute
  its Thumb-2 VFP path). Synthetic fixtures total 21,688 differential steps: 480 (original),
  2400 (orders 1..60), 5600 (threshold sampling), 6920 (glucose levels) and 8088 (two sequences
  replaying **every** native order 1..4044 without gaps), plus 41 crafted `moduleG_fun` state
  calls. Worst observed deviation is below 2e-5 mmol/L, the oracle JSON's 6-decimal rounding
  tolerance. `FutanPublish.MAX_VALIDATED_ORDER = 4044`; beyond it readings are dropped, never
  approximated.
- SN→k/b derivation validated dynamically on-device by reflectively invoking the vendor's real
  static methods with synthetic SNs; the resulting literals are pinned in unit tests.
- Protocol/session/persistence/wiring/publish tests, full mobile and wear unit suites, and both
  debug APK assemblies.

Still requires a physical Futan sensor and is explicitly **not** validated here:

- Radio protocol timing: connection intervals, notification cadence, reconnect/backoff behaviour.
- Notification MTU fragmentation behaviour for 56-byte encrypted records.
- Pairing/authentication with a real sensor and real auth-key material (all capture so far used
  synthetic values under an on-device harness).
- Actual glucose accuracy against a reference instrument. The differential oracle proves parity
  with the shipped library, not clinical accuracy.

Status: **experimental**. No real-sensor session has been performed; no claims about real-sensor
behaviour are made, and this wording must be carried into any PR or release note.
