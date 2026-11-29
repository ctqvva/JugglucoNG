# CareSens Air open engine: handoff for independent agents

**Implementation through `f33d77632`.** PR #1041, branch
`t3/caresens-air-open-engine`.

The open Kotlin engine
(`Common/src/main/java/tk/glucodata/drivers/caresens/calibration/`)
reproduces the vendor's glucose, trend, history, contact rejection and
errors 4 (conditions 0 and 1), 16, 32 and 64 in the verified cases.
Equal means within floating-point rounding. It processes clock-gap fills
autonomously. The vendor library stays authoritative in the driver,
and debug builds shadow-compare the two.

What is missing is listed below. Each item has a self-contained specification
in `tasks/`.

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
| 03 | [Error 2](tasks/03-error-2.md), sustained high | 2, type 4 input | implemented and verified (`CareSensAirError2.kt`); 0 mismatches on 17 debug fields (372,836 outputs); closes `high3`/`sat` recovery publication gaps | 00 A (`err2_*`), 00 C |
| 04 | [Error 4 conditions 1–4](tasks/04-error-4-conditions.md) | 4 | conditions 0 and 1 and their latch implemented | 00 C |
| 05 | [Data type 4](tasks/05-data-type-4.md) and the error 4 delay tests | type 4, sensitivity reference | delay-flag, trend-withholding, valid-current reference filter, and Task 02 `noiseBreak` implemented (`CareSensAirDelayFlag.kt`, `CareSensAirError1.kt`) | 02 (noise break), 00 C |
| 06 | [Error 8](tasks/06-error-8.md) | 8 | never triggered | 00 A (`err345_*`) |
| 07 | [Error 128](tasks/07-error-128.md) | 128 | revised-current stage integrated; emitted bit never triggered | 00 A (`cal_noise`, `errcode_version`) |
| 08 | [Clock-gap filling and recovery](tasks/08-record-filling.md) after a 480–1379 s step | final sequences and post-fill calibration | complete through `f33d77632`. Verified without vendor-state injection | 00 B |
| 09 | [Takeover during dropouts](tasks/09-takeover-during-dropouts.md) | minute currents | fixed and covered by a vendor-state dropout fixture | — |

## Final combined acceptance audit

Task 02 is integrated, including the noise-break input used by Task 05.
The [combined audit](acceptance-audit.md) documents verified behavior,
remaining error-2 and error-4 publication gaps, and the requirements for
removing the library. The vendor remains the source of app readings.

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
| 04 | `err4_min_prev`, `err4_range_prev`, `err4_min_diff_prev` (conditions 1–4) |
| 05 | `err4_delay_flag_arr` and the `mdc` reference fields (D tests, type 4) |

Both keep `err4_inA` / condition 0 as they are.

**5. Data type 4 takes one input from task 02.**

- The noise break (`err1_random_noise_temp_break`) is decoded only in task 02.
- Task 05 consumes it through one per-record boolean.
- Until task 02 lands, task 05 keeps the noise half inexact.

**6. Legacy-checkpoint migration.** An exact mid-wear handoff from a
format 2–6 checkpoint requires importing authoritative vendor state at
the handoff boundary and saving it in format 7. The earlier formats
lack the preceding input for an immediate fill. A checkpoint with
unresolved fill history also requires a fresh authoritative import.
See the [Task 08 migration requirement](tasks/08-record-filling.md#legacy-checkpoint-migration).

**7. Clock-gap recovery uses the existing single-result API.** The engine
processes up to three synthesized records internally and returns the
measured result. The vendor may return up to four outputs per input.

**8. Sweep and fixtures.**

- `differential.py` comparison logic belongs to task 00 B. Use `--modelled` while developing a detector. Update the default `MODELLED` constant and its corresponding test mask when the detector lands.
  - `other_low` belongs to task 04.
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
| Lost signal (4) | absolute and relative current loss implemented | cover the remaining conditions 2–4 publication gap and validate latch persistence in real-sensor shadow runs. [Combined audit](acceptance-audit.md) |
| Transmitter clock faults (32) | exact | done |
| Sensitivity loss / end of life (16) | reproduced for empty calibration lists | implemented and checked in synthetic replays; real-sensor shadow evidence remains required. |
| Noise (1) | reproduced (`CareSensAirError1.kt`: ordinary noise, adaptive thresholds, temporary break TD, and latch) | implemented and verified in synthetic sweeps (0 publication discrepancies, 0 bit-1 mismatches); real-sensor shadow evidence remains required |
| Sustained excessive signal (2) | reproduced (`CareSensAirError2.kt`: `condi[0..1]`, latch, and `err2_delay_flag` type-4 input) | implemented and verified in synthetic stress/fixture/holdout replays (closes all 1,512 `high3`/`sat` recovery gaps); real-sensor shadow evidence remains required |
| Low-signal trend suppression (type 4) | delay-flag, `[0.5, 50.0]` nA reference filter, Task 02 `err1_random_noise_temp_break`, and Task 03 `err2_delay_flag` exact | done (resolves seed 202/16 input 484 trend, high-signal rapid-rise `data_type == 4`, and all 73.9 mg/dL post-day-7 reference shifts) |
| Takeover of running sensors | vendor-state takeover sweeps pass | require a compatible checkpoint or authoritative replay when switching mid-wear, including for older open checkpoints. Otherwise switch at the next sensor start. |
| Real-sensor evidence | none | **required.** A tester's debug-build shadow log over a full wear (logcat tag `CareSensAirOpen`), including the device block the transmitter sent. |

### Optional: vendor parity only

- **Emitted bits 8 and 128.** Neither bit appeared in the tests. Error-16
  vendor parity still needs the upstream revised-current behavior from
  Task 07, independently of whether bit 128 is emitted. Evaluate supported
  transmitter-supplied blocks before relying on the absence of either bit.
- **Publishing inserted historical readings** is optional. The engine processes the synthesized inputs internally so later measured readings retain calibration and detector parity. [Task 08](tasks/08-record-filling.md)
- Exact formulas for error-4 conditions 2–4 if an independently validated
  protection covers the observed publication gaps.
- Bit-exact sample currents (±4 ulp today).

### Decisions for the owner, not for agents

- Whether the open engine withholds readings for its own protections (errors 16 and 1) the way the vendor does, or publishes them flagged. The project's standing rule is not to stop publishing readings on inference.
- Whether an own detector, where exact parity stays out of reach, is acceptable for errors 16 and 1.
