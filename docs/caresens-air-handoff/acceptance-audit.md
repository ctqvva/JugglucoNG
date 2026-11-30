# CareSens Air combined acceptance audit

PR #1041 integrates Task 03 through `522cc7a0a` with Task 04 through
`fe5c6fb50`. The combined engine closes the high-signal publication gap
from the earlier audit and the error-1 regression from Task 03. The
established suites pass. At integrated checkpoint `efc74a04f`, the new mixed
holdouts expose rapid-rise delay and error-16 differences that block replacing the vendor engine. The
scoped Task 03 follow-up below closes the delay differences; this document
does not claim a new full combined acceptance audit. App
readings still come from `libCALCULATION.so`.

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
- Format 10 appends error-2 state after the PR's format-9 error-4 history.
  The version-9 reader requires the PR layout's exact remaining length,
  so the incompatible, unreleased Task 03 version 9 is rejected. Formats
  2–9 from the PR are readable. Checkpoints before format 10 lack the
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
fresh, format-10 restart and vendor-state takeover against the pinned
reference. [Task 02](tasks/02-error-1.md)

## Final differential results

Reference SHA-256
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`.
The audit compares the newest measured output for each input, checks
type 4 and its three sources separately, and continues after fills. Raw
mask counts include every measured output, and all six implemented bits
(1, 2, 4, 16, 32, 64) are scored without detector-specific exclusions.
The publication comparison requires an output, zero error mask and
glucose strictly between 35 and 505 mg/dL. It precedes the app's duplicate
ID and timestamp checks.

| Corpus | Measured inputs | Raw mask differences (vendor → engine) | Vendor withheld, engine eligible | Vendor eligible, engine suppressed |
|---|---:|---|---:|---:|
| Standard fresh and takeover, 1,050 runs | 1,647,921 | 0 | 0 | 0 |
| Development and holdout fixtures, 36 runs | 75,450 | 0 | 0 | 0 |
| Autonomous clock-fill, four sweeps, 280 runs | 488,120 | 0 | 0 | 0 |
| High-signal and noise stress, 18 transforms | 27,000 | 0 | 0 | 0 |
| Task 03 high-signal holdout, 60 runs | 60,435 | 0 | 0 | 0 |
| New mixed holdout 610701, 60 runs | 170,761 | 176 (`0 → 16`) | 0 | 167 |
| New mixed holdout 610702, 60 runs | 187,858 | 37 (`0 → 16`), 70 (`4 → 20`) | 0 | 37 |

The established clock sweeps checked 246 fill calls, 433 synthesized
records and 215,107 later measured outputs. The dedicated autonomous
state replay verified initial and reference sensitivity accumulators,
timing, fill bookkeeping, accepted counts and detector conditions after
filling without vendor-state injection. The suites reported zero
inexact measured results. Task 03's post-fix probe passed six black-box
edge-case replays and compared 17 debug fields, bit 2 and data type over
375,539 accepted outputs (16,686 bit-2 outputs, 2,112 rapid-rise delays).
Its separate Kotlin holdout reproduced all 7,736 bit-2 outputs and 1,528
rapid-rise delays. The 1,512 unsafe high-signal publication decisions
from the earlier stress audit are gone. Task 04's eight former
publication discrepancies at 20808/24 also remain closed, with
unconditional scoring of raw bit 4 and its five conditions.

### New mixed holdouts

Both seeds combine high signals, noise, dropout bursts, sequence gaps,
clock jumps and late sensitivity loss. Forty of the 120 runs begin the
Kotlin replay at a vendor-state checkpoint near the high-signal episode.
The cohorts exercised 198 fill calls, 383 synthesized records, 288,180
later measured outputs and 2,135 rejected inputs. In these runs, bits 1,
2, 4, 32 and 64 matched. The rapid-rise flag differed on 2,028 outputs
independently of the bit-2 latch. There were 2,023 data-type differences
and 341 measured trend differences. At 610701/35 input 575 the vendor
raises the flag with delay conditions `[0,1,1]`. At 610701/3 input 911 it
clears an already active flag despite finite recent slopes. These
examples identify uncovered cases in onset and release, respectively.
The scoped Task 03 follow-up below recovers these two branches.

| First false bit-16 output | Final sequence | Vendor → engine mask | Vendor-eligible inputs suppressed |
|---|---:|---|---:|
| 610701/16, input 1722 | 2032 | `0 → 16` | 30 |
| 610701/53, input 2014 | 2018 | `0 → 16` | 137 |
| 610702/53, input 1831 | 2133 | `0 → 16` | 37 |
| 610702/58, input 2206 | 2282 | `4 → 20` | 0 |

The 204 wrongly suppressed readings span 94.30–141.06 mg/dL. Seventy
further bit-16 differences overlap bit 4, so the vendor already withholds
them. Nine further `0 → 16` differences fall outside the publication
range. The first divergence is the open error-16 condition 0, upstream
of the latch. The inspected ISF statistics matched. Changing the stored
diabetes profile did not resolve the condition discrepancy. The audit
returns a failure status for these cohorts and preserves the same
comparison rules.

## Scoped Task 03 follow-up (2026-11-30)

Only the rapid-rise onset and release branches changed from `efc74a04f`.
Onset requires `(c0 || c1) && c2`. An existing episode also releases when
`err2_delay_glucosevalue_prev[0]` is `NaN` **before rotation**; this test
does not prevent a new onset. The established recent-slope release and
unflagged-history cap are retained. The core bit-2 detector, state layout,
other detectors, vendor authority and comparison exclusions are unchanged.
[Controlled evidence and rejected alternatives](tasks/03-error-2.md#mixed-holdout-delay-branch-recovery-2026-11-30)

`err2_probe.py --delay-branches` passed 3,496 checkpoint perturbations.
`err2_probe.py --mixed-holdouts` replays both complete cohorts with
Task-03-specific checks and separately reports complete-mask publication
results; it does not invoke `combined_acceptance.py` or change its scoring.

| Cohort | Measured inputs | Vendor bit-2 outputs | Vendor rapid-rise flags | Bit-2 / rapid-rise / type / trend differences |
|---|---:|---:|---:|---|
| 610701, 60 runs | 170,761 | 29,469 | 2,843 | 0 / 0 / 0 / 0 |
| 610702, 60 runs | 187,858 | 31,429 | 3,892 | 0 / 0 / 0 / 0 |

These replays include 40 vendor-state takeovers, 198 fill calls, 383
synthesized records and 2,135 rejections, continuing autonomously after
fills. All accepted measured outputs remain marked exact. Complete-mask
and publication differences remain at the integrated checkpoint's counts:
176 raw mask differences / 167 suppressed readings for 610701, and 107 /
37 for 610702; neither cohort has vendor-withheld/engine-eligible readings.
Error 16 remains separately owned and unresolved in this branch.

The natural regression fixtures preserve the exact original mixed specs;
takeover and format-10 restart checks straddle both transitions. The existing
error-2 perturbations passed six full edge-case replays; stress checks matched
all error-2 fields over 73,120 accepted outputs (14,464 bit-2 outputs and
1,955 rapid-rise flags). Seven oracle unit tests also passed. The mobile
unit suite passed 6,369 tests (one skipped); the two targeted Wear classes
passed all 37 tests. These include both new natural fixtures, vendor-state
takeover and format-10 restart at both transitions. No full
combined acceptance audit or physical wear was performed for this follow-up.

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

The offline mobile and Wear unit suites, seven oracle unit tests, and
host native library loader and GATT tests passed.

Before removing the library, resolve or independently validate protection
for the mixed error-16 suppressions,
then repeat the bidirectional audit. Validate supported factory blocks
and full physical wears, including an autonomous replay against captured
inputs and vendor outputs, and verify the migration route. The current
results are synthetic or host test results. No physical sensor was
tested. Emitted bits 8 and 128 were unobserved. This audit did not
investigate their reachability further. The upstream revised-current
stage is already implemented and feeds error 16. Publishing synthesized
historical readings and bit-exact floating-point results are optional
for the measured-reading milestone. Fingerstick-list parity remains
outside the current driver path.

## Reproduction

Use the pinned reference setup in [Task 00](tasks/00-shared-infrastructure.md).

```sh
oracle=tools/caresens-oracle
for suite in 101 202 303 7 8 9 fixtures stress; do
    python3 "$oracle/research/combined_acceptance.py" "$suite"
done
python3 "$oracle/research/err2_probe.py" --all
python3 "$oracle/research/combined_acceptance.py" 101 --clock-fill --runs 100
for seed in 10808 20808 340281; do
    python3 "$oracle/research/combined_acceptance.py" "$seed" --clock-fill --runs 60
    python3 "$oracle/research/autonomous_fill_replay.py" --seed "$seed" --runs 60
done
python3 "$oracle/research/combined_acceptance.py" 20808 --clock-fill --run 24
python3 "$oracle/research/autonomous_fill_replay.py"
python3 "$oracle/research/err1_noise_probe.py" --all
python3 "$oracle/research/err16_history_probe.py" --early-stress-boundary
for seed in 610701 610702; do
    python3 "$oracle/research/combined_acceptance.py" "$seed" --mixed --runs 60
done
python3 -m unittest discover -s "$oracle"
python3 tools/test-air-driver.py library
python3 tools/test-air-driver.py gatt
./gradlew --offline :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
```
