# Futan CGM Driver + Pure-Kotlin Algorithm Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a managed BLE driver for the Futan CGM sensor, plus a pure-Kotlin port of the vendor glucose algorithm validated against the shipped `.so` via a Unicorn oracle, with no vendor native library shipped.

**Architecture:** Wire protocol and session state machine are pure Kotlin (testable offline), then a thin `SuperGattCallback` manager routes BLE events into them. The algorithm port is a separate pure-Kotlin function on ADC data, gated by differential tests against a recorded Unicorn oracle; only after it matches does the manager publish glucose. UI onboarding/telemetry stay out of this plan.

**Tech Stack:** Kotlin, JUnit 4, Android BLE (`SuperGattCallback`), Gradle `:Common` with flavours, AES/CTR (JCE), Ghidra headless, radare2, Unicorn 2.1.4 (Python) for the oracle.

**Spec:** `docs/superpowers/specs/2026-11-24-futan-driver-design.md`. Protocol evidence: private `…/futan-recon/PROTOCOL.md` (not in repo).

## Global Constraints

- Work in the isolated worktree `.worktrees/futan-driver` (branch `feat/futan-driver`, base `origin/main` `17ca373b5`).
- No vendor `.so`, RE artifact, log, capture, real SN/MAC/key or personal data in the repository.
- Production code carries no comments. Test code names and assertions carry the intent.
- Family code `FUTAN(10)` (9 belongs to open PR #1011); sensor kind `MANAGED_KIND_BASE | 10`.
- No user-visible UI strings beyond two default-locale enum labels.
- Test tasks: `:Common:testMobileDebugUnitTest` / `:Common:testWearDebugUnitTest` (plain `testDebugUnitTest` is ambiguous).
- No commits or pushes without explicit user request; each task's commit step is a template, not an instruction to execute now.
- Do not touch `libjuice` submodule or existing dirty files in the main checkout.

## Review Focus

- **Malformed/short notifications** (length guard and CRC): a truncated frame must be dropped, never parsed into a record. Pinned in `FutanProtocolTests.malformedAndBadCrcNotificationsAreDropped`.
- **Wrong generation / 52-byte record**: history must parse both 52- and 56-byte records; 8-byte date form only for the 56-byte variant. Pinned in `FutanProtocolTests.parsesBothRecordSizes` and `FutanAlgorithmTests.vectorSetCoversBothRecordSizes`.
- **Dirty order numbers > 4043**: must be rejected, never fed to the algorithm. Pinned in `FutanProtocolTests.dirtyOrderIsRejected`.
- **Auth failure**: no subcode writes after a failed auth notification. Pinned in `FutanSessionTests.authFailureStopsHandshake`.
- **History cursor monotonicity across reconnect**: never replay from 0 unless no cursor is stored; last-frame bit ends the download. Pinned in `FutanSessionTests.historyCursorAdvancesAndCompletes`.
- **Algorithm state**: median/context must be threaded through a sequence, not recomputed per sample. Pinned in `FutanAlgorithmTests.oracleVectorsReplaySequences`.
- **Secret material**: SN/auth key hex never logged. Pinned by source scan in `FutanWiringTests.noSecretLoggingInFutanPackage`.

---

### Task 1: Protocol codec — CRC and command builders

**Files:**
- Create: `Common/src/main/java/tk/glucodata/drivers/futan/FutanProtocol.kt`
- Test: `Common/src/test/java/tk/glucodata/drivers/futan/FutanProtocolTests.kt`

**Interfaces:**
- Consumes: nothing.
- Produces: `object FutanProtocol` with `val SETTINGS_SERVICE_UUID/AUTH_SERVICE_UUID/GLUCOSE_SERVICE_UUID`, the nine characteristic UUIDs (`SETTINGS_WRITE_UUID`, `SETTINGS_NOTIFY_UUID`, `DEVICE_STATE_NOTIFY_UUID`, `AUTH_WRITE_UUID`, `AUTH_NOTIFY_UUID`, `REALTIME_NOTIFY_UUID`, `HISTORY_NOTIFY_UUID`, `HISTORY_WRITE_UUID`, `CCCD_UUID`); `const val SUB_*` subcodes; `fun crc16(bytes: ByteArray): Int`; `fun genericCommand(sub: Int): ByteArray`; `fun authCommand(authKey: ByteArray, keySlice: ByteArray = DEFAULT_KEY_SLICE): ByteArray`; `fun historyRequest(start: Int, count: Int): ByteArray`.

- [ ] **Step 1: Write the failing test**

```kotlin
@Test fun crc16MatchesCcittFalseVector() { assertEquals(0x29B1, FutanProtocol.crc16("123456789".toByteArray())) }
@Test fun genericCommandLayout() { /* 02 07 4A 0C 03 crc_lo crc_hi; assert all 7 bytes incl. CRC */ }
@Test fun authCommandLayout() { /* 02 13 2A + 8 key bytes + 01 + 4 slice bytes + 03 + CRC; size 17 */ }
@Test fun historyRequestIsLittleEndian() { /* start=0x1234,count=0x0002 -> bytes[3..6] = 34 12 02 00 */ }
```

- [ ] **Step 2: Run to verify failure** — `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.futan.FutanProtocolTests"` → FAIL, unresolved reference.
- [ ] **Step 3: Implement** the CRC (poly `0x1021`, init `0xFFFF`, non-reflected, no final XOR) and the three builders. CRC is appended little-endian; frame sizes 7 / 17 / 9.
- [ ] **Step 4: Run to verify pass** — same command → PASS.
- [ ] **Step 5: Commit** (template only) — `git add … && git commit -m "feat(futan): protocol CRC and command builders"`.

### Task 2: Protocol parsers — notifications and records

**Files:** Modify `FutanProtocol.kt`, `FutanProtocolTests.kt`.

**Interfaces:**
- Consumes: `FutanProtocol.crc16` from Task 1.
- Produces: `sealed class Packet { object AuthOk; data class AuthFailed(val code: Int); data class Settings(val subcode: Int, val params: ByteArray); data class Realtime(val ciphertext: ByteArray); data class History(val records: List<ByteArray>, val last: Boolean) }`; `fun parseNotification(data: ByteArray): Packet?` (routes by `[2]` marker: `0x3C` realtime, `0x3D` history; otherwise short-frame subcode at `[3]`, `[3]==0` on auth notify → `AuthOk`); `data class FutanRecord(val order: Int, val state: Int, val battery: Int, val temperatureC: Float, val adc: FloatArray, val timestampMs: Long)`; `fun parseRecord(bytes: ByteArray, eightByteTimestamp: Boolean): FutanRecord?`; `const val MAX_ORDER = 4043`.

- [ ] **Step 1: Write failing tests**

```kotlin
@Test fun parsesRealtimeAndRejectsBadCrc() { /* frame [0]=02,[2]=3C,56 bytes at 3..58,CRC at 59..60; flip CRC -> null */ }
@Test fun parsesHistoryFrames() { /* [2]=3D,[3]=2 records,[5]&1 last; record stride 52 and 56 */ }
@Test fun parsesBothRecordSizes() { /* LE order/state/battery/temp; 20 ADC at 8..47; 4-byte unix seconds vs 8-byte date */ }
@Test fun dirtyOrderIsRejected() { /* order 4044 -> null */ }
@Test fun malformedAndBadCrcNotificationsAreDropped() { /* size<5, wrong marker, bad CRC -> null */ }
```

- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement** parsers. Realtime CRC covers bytes `[0..58]`; history CRC covers all but last two. `[3]==0` with an auth-sized frame → `AuthOk`, other values → `AuthFailed`. Records: LE u16 order/state/battery, temp u16 × 0.01, 20 ADC u16 × 0.01 rounded to 2 decimals, timestamp u32 LE seconds ×1000 (4-byte) or 8-byte date `[48..49]` year, `[50]` month−1, `[51]` day, `[52]` hour, `[53]` min, `[54]` sec, `[55]` TZ hour → epoch via `Calendar`.
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit** (template only).

### Task 3: Protocol crypto — key derivation and record decryption

**Files:** Modify `FutanProtocol.kt`, `FutanProtocolTests.kt`.

**Interfaces:**
- Consumes: nothing new.
- Produces: `fun deriveAesKey(authKey: ByteArray, keySlice: ByteArray = DEFAULT_KEY_SLICE): ByteArray` (16 bytes); `fun decryptRecord(key: ByteArray, ciphertext: ByteArray): ByteArray?`; `const val DEFAULT_KEY_SLICE_HEX = "AABBCCDD"`; `val IV: ByteArray` (16 zero bytes — vendor literal is 31 hex zeros = 15 bytes; isolated here and recorded as OQ-1).

- [ ] **Step 1: Write failing tests**

```kotlin
@Test fun keyDerivationMatchesPinnedVector() {
  // authKey = 01..08, slice = AABBCCDD -> even sum -> shifts 11/13, order [1,3,5,7,0,2,4,6]
  // base = "pbbsrNRX"; expected AES key =
  // 72 66 75 6A 73 4D 57 5F 72 66 75 6A 73 4D 57 5F
}
@Test fun oddSumUsesAlternateByteOrder() { /* authKey with odd sum -> [0,2,4,6,1,3,5,7], shifts from slice[0]/slice[2] */ }
@Test fun decryptRoundTrip() { /* encrypt known bytes with deriveAesKey + IV, decrypt -> same bytes */ }
```

- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement** Caesar shift over `"cofoeCGM"` uppercase/lowercase letters independently, XOR with reordered key, duplicate 8→16; `Cipher.getInstance("AES/CTR/NoPadding")` with the 16-byte zero IV.
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit** (template only).

### Task 4: Session state machine

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/futan/FutanSession.kt`
- Test `Common/src/test/java/tk/glucodata/drivers/futan/FutanSessionTests.kt`

**Interfaces:**
- Consumes: `FutanProtocol.{genericCommand, authCommand, historyRequest, Packet, MAX_ORDER}` and `FutanRecord`.
- Produces: `enum class Target { AUTH, SETTINGS, HISTORY }`; `class FutanSession(sn: String, authKeyHex: String, mac: String, activationMs: Long, lastIndex: Int)` with `sealed class Action { data class Write(val target: Target, val bytes: ByteArray); data class RequestHistory(val start: Int, val count: Int); data class Record(val value: FutanRecord, val isHistory: Boolean); data class Battery(val percent: Int); data class Status(val text: String); object HistoryComplete }`; `fun onConnected(): List<Action>`; `fun onPacket(packet: FutanProtocol.Packet): List<Action>`; `val isAuthorized: Boolean`; `companion object { const val HISTORY_COUNT = 50; fun nextStart(lastIndex: Int): Int = lastIndex + 1 }`.

- [ ] **Step 1: Write failing tests**

```kotlin
@Test fun authFrameIsFirstAction() { /* onConnected -> single Write(AUTH) containing authCommand */ }
@Test fun handshakeFollowsVendorSubcodeOrder() { /* AuthOk -> 02; Settings(2) -> 03; Settings(3) -> 01; Settings(1) -> 11; Settings(17) -> 0D; Settings(13) -> 0C */ }
@Test fun authFailureStopsHandshake() { /* AuthFailed -> no Write actions, status emitted */ }
@Test fun settingsBatteryAndActivationAreParsed() { /* Settings(3) params -> Battery; Settings(17) -> stored activation */ }
@Test fun historyCursorAdvancesAndCompletes() { /* RequestHistory(start=lastIndex+1,50); each History last=false -> Record isHistory; last=true -> HistoryComplete */ }
@Test fun dirtyOrderDoesNotAdvanceCursor() { /* record order > MAX_ORDER ignored */ }
```

- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement** the state machine: states `NEW/AUTH_SENT/AUTHORIZED/BOOTSTRAP/READY/HISTORY`. No Android imports, no time calls. Subcode actions are `Write(SETTINGS, genericCommand(sub))`.
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit** (template only).

### Task 5: Persistence, family/source/vendor wiring

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/futan/FutanPersistence.kt`
- Modify `Common/src/main/java/tk/glucodata/drivers/ManagedBluetoothSensorDriver.kt`, `ManagedSensorIdentityRegistry.kt`, `SensorSourceResolver.java`, `SensorVendor.kt`, `Common/src/main/res/values/strings.xml`
- Test `Common/src/test/java/tk/glucodata/FutanWiringTests.kt`, `Common/src/test/java/tk/glucodata/drivers/futan/FutanPersistenceTests.kt`

**Interfaces:**
- Consumes: nothing new.
- Produces: `object FutanPersistence` with `isValidSn`, `canonicalSensorId`, `get/setSerialNumber`, `get/setAuthKeyHex`, `get/setLastBtAddress`, `get/setActivationMs`, `get/setLastIndex`, `clear`; `ManagedSensorUiFamily.FUTAN` with `nativeCode == 10`; `SensorSourceResolver.SENSOR_KIND_FUTAN`; `SensorVendor.FUTAN`; `SensorTypeName.FUTAN_CGM`.

- [ ] **Step 1: Write failing tests** (assert family code 10 and round-trip; kind mapping; source label `"Futan"`; vendor/type mapping; identity registry contains FUTAN; SN validation 14 printable chars, shorter/blank rejected; `noSecretLoggingInFutanPackage` source scan).
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement** prefs keys prefixed `futan_`; add enum entries and `when` branches in all four wiring files; add `sensor_vendor_futan` / `sensor_type_futan` to default `values/strings.xml` only.
- [ ] **Step 4: Run to verify pass** — new tests plus existing `ManagedSensorFamilyTests`/`SensorVendorTests`.
- [ ] **Step 5: Commit** (template only).

### Task 6: Driver, identity adapter, registry, BLE manager (no glucose publication)

**Files:**
- Create `FutanDriver.kt`, `FutanIdentityAdapter.kt`, `FutanRegistry.kt`, `FutanPublish.kt`, `FutanBleManager.kt` under the futan package.
- Test `Common/src/test/java/tk/glucodata/drivers/futan/FutanTransportTests.kt`

**Interfaces:**
- Consumes: all of Tasks 1–5.
- Produces: `FutanRegistry.addSensor(context, sn: String, authKeyHex: String, mac: String, activationMs: Long? = null): String?`; `FutanBleManager(serial, dataptr) : SuperGattCallback(..., 0), FutanDriver`; `FutanRawRecord` sink with a no-op implementation; `isAuthorized()`, `matchesManagedSensorId`.

- [ ] **Step 1: Write failing tests** (registry rejects invalid SN/key/MAC; manager matches sensor id; transport invariants: no `processExternalCurrentReading`, no `HistorySyncAccess` call, no native mirror call in the package — source scan).
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement** the manager following `InstaraBleManager` structure: scan match by MAC + name prefix (`CB/CC/SB/SC`) + RSSI > −90; discover `180A/181E/181F`; enable the five notify characteristics; auth write to `2AA4`; route notifications to `FutanSession`; write actions to the right characteristic; no reading storage, no publish. Retire stale drivers; finish native shell by SN on terminate.
- [ ] **Step 4: Run to verify pass** — focused tests, then `:Common:compileMobileDebugKotlin` and `:Common:compileWearDebugKotlin`.
- [ ] **Step 5: Commit** (template only).

### Task 7: Oracle harness and pseudocode (outside the repo)

**Files (private temp only, never committed):** `~/Projects/Dia/futan-native/` — copy of the two `.so`, Ghidra project, `oracle.py`, `vectors.json`, `decomp/*.c`.

**Interfaces:**
- Consumes: extracted `.so` files at `…/futan-recon/so/lib/armeabi-v7a/`.
- Produces: `vectors.json` — array of `{ "inputs": { "adc": [20 floats], "temperature": float, "k": float, "b": float, "median": string, "order": int, "p": float }, "expected": float }` with at least 200 sequences (not isolated samples); `decomp/glucose_path.c` with the named functions on the `cofoe_sequence` path.

- [ ] **Step 1: Set up** private workspace, copy `.so`, run Ghidra headless with JDK 21; decompile `cofoe_sequence` (`0x2ec08`), `process_sequence` (`0x2ead0`), `process_glucose_sequence` (`0x2ebb0`) and their callees.
- [ ] **Step 2: Build the ARM32 Unicorn oracle** using the `emu_ct3.py` pattern: map the ELF, set up stack/heap/TLS, stub libc imports (`malloc/free/memcpy/memmove/memset/log/pow/powf/round/roundf/ceilf/floor/fmax/fmin/qsort`) and `cblas_dgemv` if reached; call `init_algorithm_context` / `set_algorithm_var` with k/b; replay each sequence through `cofoe_sequence`; record `expected`.
- [ ] **Step 3: Verify oracle determinism** — run `vectors.json` twice, byte-identical expected values.
- [ ] **Step 4: No commit** — this task's entire output stays outside the repository.

### Task 8: Pure-Kotlin algorithm port with differential tests

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/futan/FutanAlgorithm.kt`
- Create `Common/src/test/java/tk/glucodata/drivers/futan/FutanAlgorithmTests.kt`
- Fixture: `Common/src/test/resources/futan/vectors.json` — a sanitized copy of the oracle's synthetic vectors (no real sensor data).

**Interfaces:**
- Consumes: `FutanProtocol.FutanRecord` and the oracle vector format.
- Produces: `object FutanAlgorithm { fun sequence(adc: FloatArray, temperatureC: Float, k: Float, b: Float, median: String?, order: Int, p: Float = 1.1f): Float }` (mmol/L) and `fun trend(records: List<Float>): Int`.

- [ ] **Step 1: Write the failing differential test** — load `vectors.json`, call `FutanAlgorithm.sequence`, assert each output equals `expected` within the oracle's float tolerance.
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Port the glucose path function by function** from `decomp/glucose_path.c`, modelling global context as an explicit Kotlin object and threading `median` across the sequence. Do not port cJSON/prediction/BLAS helpers unless the glucose path calls them.
- [ ] **Step 4: Run to verify all vectors pass.** Iterate port ↔ oracle until 200/200.
- [ ] **Step 5: Commit** (template only).

### Task 9: Publish path after the port is validated

**Files:** Modify `FutanBleManager.kt`, `FutanPublish.kt`, `FutanAlgorithmTests.kt`.

**Interfaces:**
- Consumes: `FutanAlgorithm.sequence` (validated), `FutanRecord`.
- Produces: a publish sink that converts mmol/L → mg/dL, calls `HistorySyncAccess.storeCurrentReadingAsync`, `VirtualGlucoseSensorBridge.mirrorToNative`, and `SuperGattCallback.processExternalCurrentReading` with `LiveReadingLanes.stock`.

- [ ] **Step 1: Write failing tests** — unit-test conversion and the record→reading mapping; source scan that the publish path is only reachable from the validated algorithm.
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Wire the sink** into the manager's record handling; keep raw ADC records as the test seam.
- [ ] **Step 4: Run to verify pass** — focused tests, full `:Common:testMobileDebugUnitTest` and `:Common:testWearDebugUnitTest`, then both `assemble{Mobile,Wear}Debug -PjugglucoAbi=arm64-v8a`.
- [ ] **Step 5: Commit** (template only).

## Self-review notes

- Spec coverage: protocol, session, persistence, wiring, BLE skeleton, oracle port, publish integration — all mapped to tasks. UI onboarding, translations, telemetry and hardware validation are explicitly deferred to a later plan.
- Type consistency: `FutanRecord`, `FutanProtocol.Packet`, `FutanSession.Action`, `FutanAlgorithm.sequence` are each defined once and used with the same names downstream.
- Independent deliverables: Tasks 1–6 produce a green, buildable skeleton; Tasks 7–8 produce a validated pure-Kotlin algorithm; Task 9 joins them.

## Execution note — phase 2 extension (2026-11-29)

Task 8 was extended after the first review: the 12-order fixture could not validate the
moduleG long-horizon corrections. On-device NDK harnesses (`harness-long`, `harness-orders`,
`harness-levels`, `harness-gstate`, `harness-contiguous`, all outside the repository) generated five
synthetic fixtures (21 688 differential steps in total, including an unbroken 1..4044 replay for
two sequences) plus 41 crafted moduleG state calls. TDD found the first
divergence at native order 13 and each subsequent branch was ported and re-validated. Task 9's
publication gate now covers native orders 1..4044; the dropped-order rule is pinned by
`FutanPublishTests.ordersBeyondValidatedEnvelopeAreRejected`.

## Final handoff status (2026-11-29)

All implementation tasks in this plan are complete. Three items were closed as documented
decisions rather than extra code:

- **LO/HI display policy:** no Futan-specific clamp; the app-wide clamp/alarm behaviour is the
  single source of truth and raw values reach storage/exchange unchanged. Rationale and vendor
  evidence are in the design spec's "LO/HI display policy" section.
- **Algorithm state across restart:** persisted and restored for continuity; this deliberately
  differs from the vendor's fresh-process grid reset, for which no oracle exists. Caveat recorded
  in the design spec's "Algorithm state across app restart" section.
- **Real-sensor validation:** impossible without hardware and not fabricated. The validated
  envelope (static RE + on-device oracle, 21,688 differential steps, every native order 1..4044,
  synthetic-SN calibration validation) and the remaining hardware checklist are in the design
  spec's "Real-sensor validation boundary" section. The driver stays marked experimental.
