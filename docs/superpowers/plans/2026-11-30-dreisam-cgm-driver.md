# Dreisam CGM Driver Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a managed BLE driver for the Dreisam CGM transmitter to JugglucoNG, from the decompiled vendor app.

**Architecture:** Pure-Kotlin protocol/calibration/parser objects in `src/main` publish through `VirtualGlucoseSensorBridge`; a managed callback owns the BLE session and history cursor; the identity adapter and family seams make the sensor restorable and brandable. Phone-only activation.

**Tech Stack:** Kotlin, Android BLE (`BluetoothGatt`), `org.json`, JUnit 4 JVM tests, AGP flavours `mobileDebug`/`wearDebug`.

**Spec:** `docs/superpowers/specs/2026-11-30-dreisam-cgm-driver-design.md`

## Global Constraints

- Family code `DREISAM(11)`, kind `MANAGED_KIND_BASE | 11`; 9/10 are claimed elsewhere.
- Driver code in `Common/src/main/java/tk/glucodata/drivers/dreisam/`; settings only in `src/mobile`.
- No vendor code copy, no `.so`, no real codes/serials/MACs in repo; synthetic vectors only.
- Values are mmol/L clamped 2..30; publish via `GlucoseReadingSource.DREISAM` + `nativeFamily = DREISAM`.
- Task names: `testMobileDebugUnitTest` / `testWearDebugUnitTest` (never bare `testDebugUnitTest`).
- One flavour/build per Gradle invocation with `--max-workers=1`.

## Review Focus

- Short/corrupt BLE frames: parser must return null, never throw — tests in Task 1.
- Sensor code with non-decimal exponent letters (`A`-`F`, `G`-`V`): Task 1 oracle vectors.
- 2-byte values in vendor frames are little-endian: Task 1 endianness test.
- History index `0` must be sent as `1`; short page ends the backfill: Task 3 test.
- Phone-only activation — no second BLE session from Wear: Task 4 wiring test.

---

### Task 1: Protocol, calibration and parser (DONE in this session)

**Files:** `DreisamConstants.kt`, `DreisamProtocol.kt`, `DreisamCalibration.kt`, `DreisamParser.kt` (new),
`DreisamProtocolTests.kt`, `DreisamCalibrationTests.kt`, `DreisamParserTests.kt` (new).

**Interfaces:** `DreisamProtocol.frame(cmd,payload?,version)` / `parse(frame) -> DreisamFrame?` /
`u16(frame,offset)` / `u16Bytes(value)`; `DreisamCalibration.fromCode(code) -> DreisamCoefficients?` /
`glucose(raw,coeffs) -> Float`; `DreisamParser.heartbeat(frame,coeffs)` / `history(frame,coeffs)`.

- [x] Frame codec v0/v1, little-endian u16, checksum and short-frame guards.
- [x] Sensor-code coefficient decode validated against an on-device `app_process64 + DexClassLoader`
      oracle invoking the vendor `r8.x.a(String)` on 10 synthetic codes.
- [x] Heartbeat/history parsers with 2–30 mmol/L clamp and 180 s spacing.
- [x] **Verification:** focused mobile tests green; full `:Common:testMobileDebugUnitTest` green
      (2026-11-30, 2m47s). Calibration matched the vendor oracle on 10 synthetic codes.

### Task 2: Identity, registry and family seams

**Files:** `DreisamRegistry.kt`, `DreisamIdentityAdapter.kt` (new); modify
`ManagedBluetoothSensorDriver.kt`, `SensorSourceResolver.java`, `SensorVendor.kt`,
`GlucoseReadingSource.kt`, `ManagedSensorIdentityRegistry.kt`, `AndroidManifest.xml`,
`ManagedSensorFamilyTests.kt`, `SensorVendorTests.kt`, `SensorSourceResolverTests.java`.

**Interfaces:** `DreisamRegistry.loadConfig(context)`, `saveCode(...)`, `sensorIdFor(code,serial)`,
`persistedSensorIds`, `createRestoredCallback`; `DreisamIdentityAdapter` implements `ManagedSensorIdentityAdapter`.

- [x] Add family/vendor/type/source values and the three exhaustive `SensorSourceResolver` switches.
- [x] Register the adapter in `ManagedSensorIdentityRegistry.all` (no poll receiver: BLE notifications
      drive the session; no alarm wake path in v1).
- [x] Unit-test family code 11, kind resolution, badge/vendor mapping, source string, stable sensor id.
- [x] Verify: focused and full mobile unit tests green.

### Task 3: BLE manager and publication

**Files:** `DreisamBleManager.kt`, `DreisamPollReceiver.kt`, `DreisamSessionPolicy.kt` (new).

**Interfaces:** manager constructor `(serial, code, dataptr)`; `connectDevice`, `onFrame`,
`updateCode`, `terminateManagedSensor`; publishes via `VirtualGlucoseSensorBridge`.

- [x] Scan/filter by `FFE0`; connect, subscribe `FFE4`, read serial `2A25`.
- [x] Handshake `0x81 → 0x01 → 0x90 → 0x0A → 0x83`; persist algorithm key/protocol version.
- [x] Heartbeat publish (3-min raw) and paged history (start 1, 70 per page, advance/stop rules).
- [x] Session policy: index advance, phone-only guard, no publish before calibration is known.
      Retry/backoff is deliberately absent in v1 — BLE reconnect is handled by the app's generic path.
- [x] Review fixes: queue GATT writes, derive activation time from `0x81`, advance history by raw
      sample count, resume from a persisted index, mirror to native, terminate callbacks on forget.
- [x] Unit-test index sequencing and session decisions with synthetic frames.
- [x] Verify: full mobile suite and `assembleMobileDebug -PjugglucoAbi=arm64-v8a` green; wear suite
      re-run pending after review fixes.

### Task 4: Settings and strings

**Files:** `DreisamSettingsScreen.kt` (new, `src/mobile`); modify `MainNavigation.kt`,
`ExpressiveSettingsScreen.kt`, `SettingsSearchIndex.kt`, canonical `strings.xml`.

- [x] Code entry, save, "forget sensor" action, settings row and search index entry.
- [x] No `Natives.*` from the composable (avoids architecture allow-list changes).
- [x] Canonical English strings only; not added to `SettingsCopyLocalizationTests` list.
- [x] Verify: full mobile test suite green (includes settings-search coverage).

### Task 5: Full verification and review

- [x] `:Common:testMobileDebugUnitTest` and `:Common:testWearDebugUnitTest` (separate invocations, green).
- [x] `assembleMobileDebug -PjugglucoAbi=arm64-v8a` green. `assembleWearDebug`/release not run.
- [x] Fresh-builder review completed; all Critical/High findings fixed and re-verified.
- [x] Live-hardware checklist recorded in the spec's Open items (no transmitter in this session).
- [ ] Commit and push to fork only on explicit user request.
