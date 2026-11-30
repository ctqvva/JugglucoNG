# CareSens Air open engine: offline baseline and handoff

**Combined Tasks 02–04 and 08, format 11.** PR #1041, branch
`t3/caresens-air-open-engine`.

The open Kotlin engine
(`Common/src/main/java/tk/glucodata/drivers/caresens/calibration/`)
reproduces the vendor's glucose, trend, history, contact rejection and
error bits 1, 2, 4, 16, 32 and 64 in the established test suites.
Discrete fields must match exactly; numerical tolerances and measured errors
are recorded in the combined audit. It processes clock-gap fills
autonomously. The vendor library stays authoritative in the driver,
and debug builds shadow-compare the two.

The task files retain the evidence and historical investigation notes.
The current acceptance scope and remaining release requirements are in the
[combined audit](acceptance-audit.md).

- `findings.md`: everything confirmed, rejected or untried, with the script behind each result.
- `device-parameters.md`: task 00's per-field, per-bit device block survey.
- [Combined acceptance audit](acceptance-audit.md) covers the integrated engine and release blockers.
- [Publication eligibility audit](publication-audit.md) records the historical Task 02 noise and relative-current-loss baseline.
- `../caresens-air-open-calibration.md`: the engine as implemented, verification, provenance.
- `../../tools/caresens-oracle/research/`: every experiment script, small datasets, the state offset map and dataset generators.

## Rules for every task

- **Black-box only.** Use inputs, outputs, the debug record and the state block, run through `tools/caresens-oracle`. No disassembly or decompilation of `libCALCULATION.so`, and no code from OpenCareSens-air (GPL, decompiled). See "Provenance" in the engine doc.
- **The library is never committed.** Supply it with `CARESENS_REFERENCE_LIB`.
- **Unit tests** need JDK 17: `./gradlew :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest`.
- **Exactness.** A rule enters the engine only when it is exact on the fixtures and the sweep. A partly decoded detector sets `exact = false` where its unknown part could act; it never raises a bit it cannot predict.
- **Out of scope:** driver wiring, BLE, JNI and UI. Whether errors withhold readings in the app is the owner's decision (see "Removing the library").

## Tasks

| # | Task | Bit / output | Status | Depends on |
|---|---|---|---|---|
| 00 | [Shared infrastructure](tasks/00-shared-infrastructure.md): device-parameter survey, per-bit sweep, engine conventions | all | complete; bits 8 and 128 unexercised | — |
| 01 | [Error 16](tasks/01-error-16.md), sensitivity / end of life | 16 | implemented in the open engine for empty calibration lists | 00, revised-current stage in 07, shared profile in 05 |
| 02 | [Error 1](tasks/02-error-1.md), noise, plus the noise break | 1, type 4 input | implemented and verified (`CareSensAirError1.kt`); 0 publication discrepancies, 0 bit-1 mismatches across 1,050 sweeps + clock-fill + stress | 00 A (`err1_*`), 00 C |
| 03 | [Error 2](tasks/03-error-2.md), sustained high | 2, type 4 input | both conditions, the recovery latch and rapid-rise delay implemented | 00 A (`err2_*`), 00 C |
| 04 | [Error 4 conditions 1–4](tasks/04-error-4-conditions.md) | 4 | all five conditions and the latch implemented | 00 C, 05 (raw delay flag) |
| 05 | [Data type 4](tasks/05-data-type-4.md) and the error 4 delay tests | type 4, sensitivity reference | raw low-signal delay, trend withholding and valid-current reference filter implemented | 02 (noise break), 03 (rapid-rise delay), 00 C |
| 06 | [Error 8](tasks/06-error-8.md) | 8 | never triggered | 00 A (`err345_*`) |
| 07 | [Error 128](tasks/07-error-128.md) | 128 | revised-current stage integrated; emitted bit never triggered | 00 A (`cal_noise`, `errcode_version`) |
| 08 | [Clock-gap filling and recovery](tasks/08-record-filling.md) after a 480–1379 s step | final sequences and post-fill calibration | complete through `f33d77632`. Verified without vendor-state injection | 00 B |
| 09 | [Takeover during dropouts](tasks/09-takeover-during-dropouts.md) | minute currents | fixed and covered by a vendor-state dropout fixture | — |

## Final combined acceptance audit

The [combined audit](acceptance-audit.md) covers the integrated format-11
engine, including ISF mode histories, both rapid-rise branch fixes and
autonomous filling. All 30 established checks pass on tested revision
`fa73c591051398828fba82d7980f074734e39032`; baseline
`caresens-air-format11-v1` is frozen. All three mixed seeds match raw masks,
both publication gates, data type, all delay sources, glucose and trend.
The vendor remains the source of app readings.

## Offline acceptance scope

The fixed suite is `tools/caresens-oracle/acceptance_baseline.py`, baseline
`caresens-air-format11-v1`. It reuses the six established standard seeds,
committed fixtures, stress transforms, four clock-fill seeds, targeted
regressions and exactly 60 runs for each mixed seed 610701, 610702 and
610711. No new random cohort or threshold search is added.

The integrated suite passed and is frozen as the offline baseline.
Further investigation needs a concrete failing input, captured vendor
mismatch, physical-sensor evidence, or an explicit new request. Do not
reopen emitted bits 8/128 or generate additional open-ended synthetic
investigations just because they remain untriggered. Existing research
scripts and historical task goals are evidence, not instructions to resume
those investigations. The vendor remains authoritative.

Reproduction and [immutable run evidence](verification/offline-format11-v1/manifest.json)
are linked from the combined audit. The manifest pins the integration and
source hashes; later report/handoff commits change no accepted engine code.
Format 11 preserves the mode reference, candidates, proportions and both
loss histories; format-10 readability does not restore those histories.

## Shared dependencies and how to avoid conflicts

**1. Device block (task 00 A, one owner, first).** The transmitter overwrites the device block, `err*` thresholds included.

- The [survey](device-parameters.md) found no change in emitted bits 1, 2, 4, 16, 32 and 64 across the tested cases. It could not establish dependencies for bits 8 and 128.
- Detector tasks can use the existing factory parameter API. Revisit device-block plumbing together if a new triggering case demonstrates a dependency.

**2. Latch and hook points.** Ordinary error 1 and errors 2 and 4 use a
consecutive latch. Error 1 also has a separate cumulative TD latch.
Errors 16 and 32 latch permanently.

- Task 00 C provides the shared latch, accepted and rejected hooks in `CareSensAirCalibration.process`, and the common `detectorErrors` mask.
- Detector tasks add one call and one OR term each, in their own file.

**3. State serialisation.** `CareSensAirCalibrationState` has one `VERSION`.

- Each task appends its own field group and bumps the version on merge. The second merger renumbers its bump.
- Each task imports only its own fields in `CareSensAirVendorState.read`.
- Offsets are in `tools/caresens-oracle/research/state-offsets.txt`.

**4. Error 4 state is split between two tasks.**

| Task | Owns |
|---|---|
| 04 | `err4_min_prev`, `err4_range_prev`, `err4_min_diff_prev` (conditions 1–4). Condition 4 reads Task 05's raw delay flag. |
| 05 | `err4_delay_flag_arr` and the `mdc` reference fields (D tests, type 4) |

Both keep `err4_inA` / condition 0 as they are.

**5. Data type 4 has three inputs.**

- The noise break from Task 02, the rapid-rise delay from Task 03 and the
  raw low-signal delay from Task 05 feed the same trend FIFO.
- Error-4 condition 4 uses only the raw low-signal delay and its history.

**6. Legacy-checkpoint migration.** An exact mid-wear handoff from a
checkpoint missing detector or fill histories requires authoritative
vendor state or replay from sensor start. Format 11 adds the error-16 mode history after the format-10 error-2
state. The PR's format-9 layout is readable. The incompatible
experimental Task 03 format-9 payload is rejected.
See the [Task 08 migration requirement](tasks/08-record-filling.md#legacy-checkpoint-migration).

**7. Clock-gap recovery uses the existing single-result API.** The engine
processes up to three synthesized records internally and returns the
measured result. The vendor may return up to four outputs per input.

**8. Sweep and fixtures.**

- `differential.py` comparison logic belongs to task 00 B. Use `--modelled` while developing a detector. Update the default `MODELLED` constant and its corresponding test mask when the detector lands.
  - Score all five error-4 conditions and the raw bit separately.
  - Task 08 compares measured inputs after fills. Historical audit scripts keep their pre-fill cohort.
- Fixtures: add new names; never change existing specs. Regenerate only the new files and `index.txt`.

**9. Revised current.** Task 07 owns the current-revision stage. Task 01
consumes its per-record current for the ISF filter. The stage can revise
current on a type-0 record while bit 128 stays clear.

**10. Docs.** Each task updates its own row in the status table of `../caresens-air-open-calibration.md` and its section in `findings.md`.

Tasks 01, 02, 03, 04, 06, 07, 08 and 09 can be investigated in parallel; their
investigation needs only the harness. Engine changes should land after task
00 C, and task 05 after task 02.

## Removing the library: minimum requirements

The driver withholds a reading whenever the vendor's `errcode` is non-zero
(`air/java.cpp`, `if (res && !output.errcode)`), and the vendor often keeps
an error set to the end of the sensor. Removing the library means choosing,
per error, between vendor parity and an equivalent protection of our own.

### Necessary: reliability protections

Without these, the open engine would show values the vendor deliberately
suppresses for physical reasons.

| Protection | Today | Minimum to remove the library |
|---|---|---|
| Invalid factory values (64) | exact | done |
| Sensor-contact rejection (type 2) | exact | done |
| Lost signal (4) | all five conditions implemented and the eight holdout publication gaps closed | validate latch persistence in real-sensor shadow runs. [Combined audit](acceptance-audit.md) |
| Transmitter clock faults (32) | exact | done |
| Sensitivity loss / end of life (16) | reproduced for empty calibration lists | mixed holdouts match both publication gates. Validate physical wears. [Combined audit](acceptance-audit.md) |
| Noise (1) | reproduced (`CareSensAirError1.kt`: ordinary noise, adaptive thresholds, temporary break TD, and latch) | implemented and verified in synthetic sweeps (0 publication discrepancies, 0 bit-1 mismatches); real-sensor shadow evidence remains required |
| Sustained excessive signal (2) | implemented, including the latch that withholds in-range recovery readings | validate in real-sensor shadow runs |
| Trend suppression (type 4) | low-signal delay, rapid-rise delay, and noise break all feed the trend FIFO | mixed-holdout delay gaps closed by Task 03 follow-up; validate physical wears |
| Takeover of running sensors | vendor-state takeover sweeps pass | require a compatible checkpoint or authoritative replay when switching mid-wear, including for older open checkpoints. Otherwise switch at the next sensor start. |
| Real-sensor evidence | none | **required.** A tester's debug-build shadow log over a full wear (logcat tag `CareSensAirOpen`), including the device block the transmitter sent. |

### Optional: vendor parity only

- **Emitted bits 8 and 128.** Neither bit appeared in the tests. Error-16
  vendor parity still needs the upstream revised-current behavior from
  Task 07, independently of whether bit 128 is emitted. Evaluate supported
  transmitter-supplied blocks before relying on the absence of either bit.
- **Publishing inserted historical readings** is optional. The engine processes the synthesized inputs internally so later measured readings retain calibration and detector parity. [Task 08](tasks/08-record-filling.md)
- Bit-exact sample currents (±4 ulp today).

### Decisions for the owner, not for agents

- Whether the open engine withholds readings for its own protections (errors 16 and 1) the way the vendor does, or publishes them flagged. The project's standing rule is not to stop publishing readings on inference.
- Whether an own detector, where exact parity stays out of reach, is acceptable for errors 16 and 1.
