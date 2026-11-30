# CareSens Air frozen offline acceptance baseline

The integrated format-11 engine combines error-16 commit `876a454b1` and
rapid-rise commits `c0164aa67` / `3281a42db` in merge `5c8cf363d`.
The tested engine and audit revision is `fa73c591051398828fba82d7980f074734e39032` (use the full SHA in
[the manifest](verification/offline-format11-v1/manifest.json)). Subsequent
report/handoff commits change no engine, audit, regression or corpus files;
the manifest fingerprints those files independently of documentation.

All 30 established checks passed. Baseline `caresens-air-format11-v1` is
**frozen** as the offline acceptance baseline on 2026-11-30. The app still uses
`libCALCULATION.so`; the vendor remains authoritative.

## Processing and state

- Revised current reads the previous accepted rounded-glucose history and
  pre-record diabetes profile. Error 1 and error 2 evaluate the current
  record after Kalman and before the delay/trend stage. The noise break,
  high-signal rapid-rise delay and raw low-signal delay independently set
  the type-4 bit and feed the shared trend FIFO. Error-4 condition 4 sees
  only the current raw low-signal delay, with its separate raw flag
  history. The error-4 start step reads the pre-record histories, and its
  finish step updates the latch. Error 16 consumes revised current and
  the saved pre-record profile.
- Rejected records leave the accepted detector histories intact and emit
  neither bit 1 nor bit 2. A subsequent accepted sequence discontinuity
  clears the ordinary noise latch and breaks the error-2 recovery latch.
  TD keeps its cumulative count/flag across closed windows. In-window
  equal minute timestamps skip new trios and can still emit the existing
  TD latch. Synthesized records use their own times and final sequences
  and take the regular accepted pipeline. Measured rejections still
  advance the raw timing bookkeeping.
- Format 11 appends the error-16 mode history and its reference state.
  Format 10 added error-2 state after the PR's format-9 error-4 history.
  The version-9 reader requires the PR layout's exact remaining length,
  so the incompatible, unreleased Task 03 version 9 is rejected. Formats
  2–10 from the PR are readable. Format 10 lacks the mode history needed
  for exact continuation. Checkpoints before format 10 also lack the
  error-2 continuation state, before 9 lack the longer error-4 histories,
  before 8 lack error-1 state, and before 7 lack prior raw means and
  temperature needed for an immediate autonomous fill. Legacy format
  readability does not establish exact continuation. Mid-wear migration
  requires a compatible vendor checkpoint or an authoritative replay from
  sensor start. Switching at the next sensor start also avoids this gap.
- The restart tests compare outputs and final serialized bytes. Vendor
  imports cover active high-signal latches, rapid-rise delay, dropout,
  relative and sustained loss, and fills. They include direct checks for
  both format-9 payloads. The four-output fill shadow test remains in
  place. Packed vendor responses also check high-signal-only type 4 and
  an otherwise publishable recovery reading withheld by bit 2.

The seed-379152905 error-1 regression showed that the 48- and 24-step
noise windows follow final sequence after a gap. Counting accepted
records instead reused stale noise samples. Controlled perturbations
confirmed the window boundaries and the 0.001 SSE threshold floor. The
old engine emitted false bit 1 at one-based inputs 700–724, suppressing
14 in-range readings at inputs 711–724. The new regression verifies
fresh replay, restart and vendor-state takeover against the pinned
reference. [Task 02](tasks/02-error-1.md)

## Final combined results

Reference SHA-256:
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`.
The audit compares the newest measured result for every input and continues
autonomously after fills. Raw masks are compared in full, including rejected
inputs; all six implemented bits (1, 2, 4, 16, 32, 64) are scored without
detector-specific exclusions. Emitted bits 8 and 128 remain unobserved.

On every accepted measured output it separately compares the noise break,
rapid-rise flag and raw low-signal flag, plus the seven exposed error-16
condition slots. Data type and sequence are checked for all measured outputs.
Numerical checks cover minute currents and, on outputs marked exact,
corrected current, factory/rescaled glucose, glucose, six history values
and trend. NaNs and infinities are distinguished. Any inexact accepted
measurement fails the acceptance run.

Publication eligibility is evaluated independently in both directions:
output present, zero error mask and glucose strictly between 35 and 505
mg/dL, before app duplicate-ID and timestamp checks. Type 4 still contributes
to trend withholding; it does not by itself reject publication.

| Corpus | Runs | Measured inputs | Raw mask differences | Vendor withheld / engine eligible | Vendor eligible / engine suppressed |
|---|---:|---:|---:|---:|---:|
| Standard fresh/takeover, six seeds | 1,050 | 1,647,921 | 0 | 0 | 0 |
| Development and holdout fixtures | 38 | 82,270 | 0 | 0 | 0 |
| Autonomous clock-fill, four seeds | 280 | 488,120 | 0 | 0 | 0 |
| High-signal and noise stress | 18 | 27,000 | 0 | 0 | 0 |
| Mixed 610701 | 60 | 170,761 | 0 | 0 | 0 |
| Mixed 610702 | 60 | 187,858 | 0 | 0 | 0 |
| Mixed 610711 | 60 | 183,868 | 0 | 0 | 0 |
| **Total** | **1,566** | **2,787,798** | **0** | **0** | **0** |

All cohorts also have **zero** data-type, noise-break, rapid-rise flag,
raw low-signal flag, glucose, trend and error-16 trigger-mask differences.
There are zero inexact accepted measurements. The table excludes the
separately repeated 20808/24 regression and the supporting detector probes.

Across the table, 2,773,316 accepted valid-factory glucose
outputs were compared. Maximum absolute glucose error was
`8.3224449554109015e-10` mg/dL, below
the `1e-7` mg/dL absolute glucose/trend tolerance. Minute and corrected
current tolerances are `1e-9` nA; discrete outputs must match exactly.

The four clock-fill sweeps cover 246 fill calls, 433 synthesized records
and 215,107 subsequent measured inputs. The separate autonomous state
replays verify sensitivity sums/counts, timing, fill bookkeeping, accepted
counts and detector conditions without vendor-state injection after fills.

## Mixed holdouts and closed discrepancies

All three mixed seeds contain high signals, noise, dropouts, sequence gaps,
clock jumps and late sensitivity loss. Their 180 runs include 60 vendor-state
takeovers, 542,487 measured inputs, 297 fill calls, 583 synthesized records,
438,344 later measured inputs and 3,270 rejections. All 77,735 vendor bit-16
outputs and all 35,664 nonzero accepted error-16 trigger masks match.

| Mixed seed | Vendor rapid-rise flags | Rapid-rise differences | Noise-break differences | Low-signal differences | Type differences | Trend differences |
|---|---:|---:|---:|---:|---:|---:|
| 610701 | 2,843 | 0 | 0 | 0 | 0 | 0 |
| 610702 | 3,892 | 0 | 0 | 0 | 0 | 0 |
| 610711 | 3,447 | 0 | 0 | 0 | 0 | 0 |

The **789 rapid-rise flag and 191 trend discrepancies in seed 610711 are
resolved**. These are the counts reported at error-16 checkpoint `876a454b1`;
that same fixed cohort now has zero of either difference. The former 2,028
flag and 341 trend differences across 610701/610702 are also closed, with
no error-mask or publication discrepancy introduced.

The rapid-rise onset is `(c0 || c1) && c2`. An active episode also releases
when pre-rotation glucose history slot 0 is NaN. That release test does not
prevent a new onset. The established negative-slope/glucose release and
unflagged-history cap remain. Both source checkpoints and all history-slot
boundaries are covered by 3,496 controlled state checks and natural-input
fixtures, including vendor takeover and restart. [Task 03](tasks/03-error-2.md)

The ISF mode/minimum alternatives and mature flat-fit branch close all 283
former raw bit-16 differences and 204 false publication suppressions from
`efc74a04f`. Format 11 preserves the new mode reference, candidates,
proportions and both loss histories, with vendor-state import and byte-for-byte
restart checks. It is unchanged from `876a454b1`.
[Error-16 evidence](error-16-evidence.md#isf-mode-and-mature-loss-conditions)

The earlier 1,512 vendor-withheld high-signal recovery readings remain
withheld by bit 2, and the eight former 20808/24 publication gaps remain
closed. The committed error-1 sequence-window and SSE-floor regressions
also pass. No exclusions or untriggered detector investigations were added.

## Supporting checks

All supporting commands exited successfully:

- Error-2 `--all`: six full edge-case replays and 382,354 accepted outputs
  with zero debug-field/bit-2/type mismatches (20,452 vendor bit-2 outputs,
  2,375 rapid-rise flags). Its separate 60-run Kotlin high-signal holdout
  checks 60,435 inputs, including 7,736 bit-2 and 1,528 rapid-rise outputs,
  with zero raw-mask, type or publication differences in either direction.
- Rapid-rise branch regression: all 3,496 controlled state checks pass.
- Error-1 `--all`: all controlled, ordinary-noise and TD stage checks pass.
- Error-16 early boundary, mature loss-trend/mode/rounding/latch checks and
  existing decay/fixture rules all pass. Condition hits are
  `[5517, 10868, 14461, 0, 0, 0, 0]`, with no missed or extra triggers.
- All four dedicated autonomous fill-state replay commands and the
  separately repeated 20808/24 combined regression pass.
- Seven Python oracle unit tests and both native loader/GATT tests pass.
- Full mobile unit suite: 6,370 tests, one skipped, zero failures/errors.
  Full Wear suite: 4,574 tests, nine skipped, zero failures/errors.
  These cover format-11 persistence, both version-9 layouts, ISF mode
  histories, vendor-state takeover and rapid-rise transition restarts.

Exact commands, exit statuses, logs and hashes are in the manifest.
`unit-results.json` records the JUnit counts and CareSens class summaries.

## Shadow comparator and release requirements

The debug shadow imports pre-call vendor state and compares the returned
count and newest measured result. It checks raw masks, publication
gates, sequence, type, glucose, trend and six history values. Packed
fixtures exercise a four-output fill, a high-signal delay and an
in-range bit-2 recovery, including mismatched counts, values, type and
publication. Finite values, NaN and infinities are distinguished.
Inexact or unavailable measurements are counted separately. The native
driver's per-sensor lock protects the buffers, the JNI bindings are
initialized thread-safely, and summary counters are synchronized
across sensors. Autonomous continuation and synthesized inputs are
covered by offline replay.

Before replacing the vendor library, validate supported factory blocks and
full physical wears, including shadow evidence, autonomous replay against
captured inputs/vendor outputs and the migration route. These are synthetic
or host results; no physical sensor was tested. Offline acceptance does not
establish those release requirements. Publishing synthesized historical
readings and bit-exact floating-point values remain outside this measured
reading milestone; fingerstick-list parity is outside the current driver path.

## Frozen scope and reproduction

The established suite is frozen after all 30 checks passed. Preserve the
fixed seeds, specs, run counts, scoring and reference digest in
`tools/caresens-oracle/acceptance_baseline.py`. New investigation requires a
concrete failing input, captured vendor mismatch, physical-sensor evidence
or an explicit new request. Do not start open-ended synthetic investigations
or reopen untriggered bits 8/128 solely because they remain unobserved.

Use the pinned setup in [Task 00](tasks/00-shared-infrastructure.md), then:

```sh
python3 tools/caresens-oracle/acceptance_baseline.py \
  --output /abs/path/to/a/new-run-directory --jobs 3
```

The output directory must be new. The runner executes the fixed 30 commands,
compiles the common engine CLI once, and records logs, combined JSON summaries,
source fingerprints, reference digest, revision and exit statuses. It never
adds random cohorts. The committed [manifest](verification/offline-format11-v1/manifest.json)
and adjacent logs/JSON are the evidence for this integration. An interrupted
attempt retained 27 successful checks; only its three unfinished checks were
resumed after verifying completed log hashes and source files against the
tested revision. The manifest identifies those interrupted logs separately.
