# Task 03: error 2 (sustained high signal)

Setup and conventions: `00-shared-infrastructure.md`. Background:
`../findings.md`, section "Error 2".

## Status

Implemented in the open Kotlin engine (`CareSensAirError2.kt`,
`CareSensAirCalibration.kt`, `CareSensAirCalibrationState.kt` format 11 (error-2 payload added in format 10),
`CareSensAirVendorState.read`), with `ERROR_HIGH` (bit 2) added to
`modelledErrors` and `differential.py` `MODELLED`, new high-plateau and
holdout fixtures (`err2-high3-plateau`, `err2-sat-plateau`,
`holdout-err2-slope-delay`, `vendor-err2`), unit tests
(`CareSensAirError2Test.kt`, `CareSensAirReferenceFixtureTest.kt`), and
the black-box verification probe (`tools/caresens-oracle/research/err2_probe.py`).

## Recovered specification (black-box)

Verified against `libCALCULATION.so` (SHA-256
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`) with zero mismatches in the original targeted and standard probes. The
core bit-2 rule also agrees in the combined mixed holdouts. The mixed-holdout rapid-rise onset and release branches are recovered below.
The rules describe the implemented model. See the
[combined audit](../acceptance-audit.md) for the counterexamples and
current cutover requirements.

### Common rules & device parameters

- **Device parameters `err2_*`:** Controlled perturbations confirmed that
  runtime edits to `dev['err2_start_seq']`, `err2_glu`, `err2_multi`,
  `err2_ycept`, `err2_alpha`, `err2_cummax`, `err2_cv`, and `err2_seq`
  have no effect even at exact threshold boundaries.
- **Rejected records (`data_type == 2` or error 64):** Emit bit 2 = `0`
  and leave all 13 `err2_*` state fields completely untouched.

### Core error 2 (`err2_condi[0..1]` and latch)

Let `seqs` be the last 100 accepted `accu_seq` (newest last), `curr12` be
the last 12 accepted `tran_inA_5min`, and `glu12` be the last 12 accepted
rounded glucoses (`roundAwayFromZero(result_glucose)`). Let `consec11` be
true when the last 11 accepted sequences strictly increment by 1, and
`consec5` when the last 5 accepted sequences strictly increment by 1.
Let `slope100` be the float32 device parameter promoted to IEEE double.

- **CV & `err2_cummax`:**
  - Active iff `seq >= 289 && acceptedCount >= 20 && consec11`.
  - `err2_crt_cv` = sample CV% (`ddof = 1`, `std / mean * 100`) of `curr12`.
  - When `err2_crt_cv < 10.0 && current5Min >= slope100`, `err2_cummax`
    updates to `max(err2_cummax, current5Min)` (or `current5Min` if NaN).
  - Outside `seq >= 289 && acceptedCount >= 20 && consec11`, `err2_cummax`
    resets to `NaN` (`err2_crt_cv = NaN`).
  - Every accepted record shifts `err2_cummax_foretime[100]` left by 1 and
    appends `err2_cummax`.
- **Condition 0 (`err2_condi[0]`):**
  - Active iff `seq >= 289 && acceptedCount >= 20 && consec11 && refIdx >= 0`,
    where `refIdx` is the newest index in `seqs[0..99]` with
    `seqs[k] > 0 && seqs[k] <= seq - 20`.
  - `err2_crt_current[0]`: `!foretime[refIdx].isNaN()` and all 12 entries of
    `curr12` satisfy `roundAway(v * 1e10) >= roundAway(2.0 * foretime[refIdx] * 1e10)`.
  - `err2_crt_glu[0]`: all 12 entries of `glu12` are `>= 800.0`.
  - `err2_condi[0] = crt_current[0] && crt_glu[0] && crt_cv < 10.0`.
- **Condition 1 (`err2_condi[1]`):**
  - Active even before `seq 289`, whenever `acceptedCount >= 6 && consec5`.
  - Over all entries in the last 6 accepted records (`offset in 0..5`) with
    `sk > 0 && seq - sk <= 5`:
    - `err2_crt_current[1]`: all have `curr5Min >= 10.0 * slope100 + 2.0`.
    - `err2_crt_glu[1]`: all have rounded glucose `>= 1400.0`.
  - `err2_condi[1] = crt_current[1] && crt_glu[1]`.
- **Latch (`err2_result_prev`):**
  - `canCarryLatch = consecutive && (seq >= 289 && acceptedCount >= 20 && consec11 && refIdx >= 0)`.
  - `latched = (condi[0] || condi[1]) || (prevLatched && canCarryLatch)`.
  - Before `seq 289` or with `< 11` consecutive accepted records, `condi[1]`
    emits bit 2 while active and drops immediately once `condi[1]` clears.
  - Inside the condition-0 window, either condition latches across recovery
    until a sequence gap or normal contact rejection breaks consecutiveness.
    A contact rejection followed by an accepted record reusing the same
    sequence number preserves consecutiveness and the latch.

### Rapid-rise delay sub-system (`err2_delay_*`)

- **Valid glucose:** `g_valid = r_glu` if `r_glu >= 50.0` else `NaN`
  (pushed into `err2_delay_glucosevalue_prev[575]`).
- **Per-record kinematics (from `acceptedCount >= 6`):**
  - `err2_delay_roc`: `(g_valid - prev_g) / (dt / 60.0)` when both
    `>= 50.0` and unsigned 32-bit `dt <= 600` (IEEE `±Inf`/`NaN` at
    `dt == 0`), else `NaN`.
  - `err2_delay_slope_sharp`: if unsigned 32-bit `time[i] - time[i-5] <= 3600`,
    OLS slope of valid (`>= 50.0`) points in the 6-record window at
    `x = 0..5` requiring `>= 4` valid points; else `NaN`.
- **Delay gate (from `acceptedCount >= 576`):**
  - Count `unflagged` entries equal to `0` in `err2_delay_flag_prev[0..563]`
    (oldest 564 entries, excluding newest 11).
  - If `unflagged < 288`: skip delay evaluation (`trimmed_mean = NaN`,
    `pre_condi = [0, 0, 0]`, `delay_condi = [0, 0, 0]`, `delay_flag = 0`,
    `revised_value = NaN`). This caps any continuous `delay_flag == 1`
    episode at 288 records (24 hours).
  - If `unflagged >= 288`:
    - If `revised_value.isNaN()`, initialize to `g_valid`.
    - **Trimmed means** (`roc`, `slope`, `glu`): take `abs` of finite entries
      in `[0..563]` where `flag_prev == 0`, sort, pick
      `loIdx = max(0, roundAway(n * 0.05) - 1)` and
      `hiIdx = min(n - 1, max(loIdx, roundAway(n * 0.95) - 1))`, keep all
      entries with `round1e10(v)` in `[round1e10(sv[loIdx]), round1e10(sv[hiIdx])]`,
      and average them.
    - **Hysteresis `pre_condi[0..2]`** (`slpNonNeg = !slope.isNaN() && slope >= 0.0`):
      - `p0`: `slpNonNeg` if `pre_prev[0]` else `(roc >= 28 * rocTm) || (prevFlag && roc >= 2 * rocCummax)`
      - `p1`: `slpNonNeg` if `pre_prev[1]` else `(slope >= 18 * slpTm) || (prevFlag && slope >= 2 * slpCummax)`
      - `p2`: `slpNonNeg` if `pre_prev[2]` else `(slope >= 5.0)`
    - **`delay_condi[0..2]`:** `c0 = p0 && p2`, `c1 = p1 && p2`,
      `c2 = (g_valid >= 3.2 * gluTm) || (prevFlag && g_valid >= 1.6 * gluCummax)`.
    - **`err2_delay_flag`:**
      - If `!prevFlag`: sets `1` iff `(c0 || c1) && c2` (capturing `revised_value = g_valid`).
      - If `prevFlag`: clears to `0` iff **pre-rotation**
        `err2_delay_glucosevalue_prev[0]` is `NaN`, any of the 6 recent `slope_sharp`
        values is `NaN`, or all 6 are `< 0.0` AND all 6 recent valid glucoses
        are finite `>= 50.0` and `< 1.1 * revised_value`; else stays `1`.
- **Cumulative maxima:** `delay_{roc,slope,glu}_cummax` update from
  `acceptedCount >= 6` only when `!delay_flag && !prevFlag`, tracking
  `max(abs(roc))`, `max(abs(slope_sharp))`, and `max(g_valid)`.
- **`data_type == 4` integration:** `data_type == 4` is
  `err1_random_noise_temp_break || err2_delay_flag || err4_delay_flag`
  and feeds `err_delay_arr[7]` trend withholding.

## State offsets (imported in `CareSensAirVendorState.read`)

| Field | Offset |
|---|---|
| `time_standard_arr[288]` | 456 |
| `accu_seq[865]` | 1610 |
| `curr_avg_arr[865]` | 3936 |
| `err2_delay_flag_prev[575]` | 24858 |
| `err2_delay_roc_prev[575]`, `err2_delay_slope_sharp_prev[575]`, `err2_delay_glucosevalue_prev[575]` | 25440, 30040, 34640 |
| `err2_delay_roc/slope/glu_cummax_prev` | 39240–39263 |
| `err2_delay_pre_condi_prev[3]` | 39264 |
| `err2_delay_revised_value_prev` | 39272 |
| `err2_cummax` | 39280 |
| `err2_cummax_foretime[100]` | 39288 |
| `err2_result_prev` | 40088 |

## Verification & reproduction

Run `python3 tools/caresens-oracle/research/err2_probe.py --all` with
the pinned reference. On the integrated format-10 engine:

- Six controlled edge-case replays passed. The 17-field debug, bit-2 and
  data-type checks matched across 375,539 accepted outputs, including
  16,686 bit-2 outputs and 2,112 rapid-rise delay outputs.
- The randomized Kotlin high-signal holdout matched across 60 runs and
  60,435 inputs, including 7,736 bit-2 outputs and 1,528 rapid-rise
  delays. Both publication gates matched.
- The former error-1 discrepancy in holdout run 24 (scenario seed
  `379152905`) was fixed in the integrated engine. See
  [Task 02](02-error-1.md) for the sequence-window rule and the fresh,
  restart and takeover regression.
- Full post-fix standard, fixture, clock-fill and stress results, plus
  the new mixed holdout limitations, are in the
  [combined audit](../acceptance-audit.md).


## Mixed-holdout delay branch recovery (2026-11-30)

Starting at integrated checkpoint `efc74a04f`, controlled one-call replays
use the exact pre-record vendor state at 610701/35 input 575 and 610701/3
input 911. `err2_probe.py --delay-branches` regenerates both checkpoints
from their specs; no proprietary library or opaque research checkpoint is
needed in the repository. Reference digest is pinned above.

- **Onset:** 610701/35 input 575 has conditions `[0,1,1]` and activates.
  Independently forcing all eight combinations confirms
  `(c0 || c1) && c2`, including `[1,0,1]`. Repeating with oldest glucose
  `NaN` gives the same onset truth table. Onset captures current rounded
  glucose as the revised value.
- **Release:** 610701/3 input 911 has finite positive recent slopes,
  conditions `[1,1,1]`, an active previous flag and a `NaN` in oldest
  pre-rotation glucose slot 0. Replacing only that slot with a finite
  value keeps the flag active. With otherwise finite glucose history and
  positive slope history, injecting one `NaN` at every position of all
  three 575-entry histories isolates releases to glucose slot 0 and
  slope slots 570–574. ROC history NaNs do not release it. Both source
  checkpoints give the same results. The current slope remains part of
  the established six-slope release test.
- Values `-1`, `0`, `1`, `49`, `50`, and `1000` at glucose slot 0 permit
  continuation: this is specifically a NaN test, not valid-glucose
  gating. It applies only to continuation, before history rotation.
- The 3,496 controlled checks include an independent Python model check
  on each mutated checkpoint. The core detector and latch are unchanged.

Rejected rules: all three onset conditions required; both rate conditions
required; glucose condition alone sufficient; release based only on recent
slopes; testing slot 1 after rotation instead of pre-rotation slot 0;
requiring oldest glucose >=50; and applying the oldest-glucose release
check to new onset. The previously recovered negative-slope/glucose
release and 288-unflagged-entry cap remain in place.

Natural-input regression fixtures `err2-delay-either-rate` and
`err2-delay-oldest-glucose` preserve the complete original mixed specs.
Vendor checkpoints immediately before/after both transitions test takeover;
format-10 restart tests cover the same boundaries. No additional state layout change
is required by the rapid-rise fix. The final integrated baseline retains
format 11 and the separate error-16 ISF mode histories. The Task 03 branch changed no error-16 implementation or scoring exclusions.
The later integrated baseline includes error-16 commit `876a454b1`; see the
[final combined audit](../acceptance-audit.md) for its results.

Verification at implementation commit `c0164aa67`:

- Mixed seeds 610701/610702: 120 runs, 358,619 measured inputs, 40 takeovers,
  198 fill calls and 383 synthesized records. Zero raw bit-2, rapid-rise
  flag, data-type or trend mismatches; no inexact accepted measurements.
- Vendor bit-2 counts: 29,469 / 31,429; rapid-rise counts: 2,843 / 3,892.
  In this historical Task-03-only checkpoint, full-mask publication counts remained unchanged: zero withheld/eligible
  discrepancies and 167 / 37 vendor-eligible suppressions from the separate
  error-16 issue. This task's scoped probe reports those counts without
  altering the combined audit or its exclusions.
- Existing error-2 stress checks: 73,120 accepted outputs, 14,464 vendor
  bit-2 outputs, 1,955 rapid-rise flags, no field mismatches. Six existing
  full edge-case replays also passed.
- Mobile unit suite: 6,369 tests, one skipped, no failures. Wear targeted
  error-2 and reference-fixture classes: 37 tests, no failures or skips.
  Seven Python oracle unit tests passed.

Scoped verification (does not run the full combined acceptance audit):

```sh
python3 tools/caresens-oracle/research/err2_probe.py --delay-branches --mixed-holdouts
python3 tools/caresens-oracle/make_fixtures.py \
  --fixture err2-delay-either-rate --fixture err2-delay-oldest-glucose
./gradlew --offline :Common:testMobileDebugUnitTest \
  --tests '*CareSensAirError2Test' --tests '*CareSensAirReferenceFixtureTest' \
  :Common:testWearDebugUnitTest \
  --tests '*CareSensAirError2Test' --tests '*CareSensAirReferenceFixtureTest'
```


## Final integrated offline baseline

The format-11 integration at `fa73c591051398828fba82d7980f074734e39032`
includes error-16 commit `876a454b1` and both rapid-rise commits. All 30
established checks passed and baseline `caresens-air-format11-v1` is frozen.
All three mixed seeds (610701, 610702, 610711) now have zero raw-mask,
publication, type, delay-source, glucose or trend differences. In particular,
seed 610711's former 789 rapid-rise flag and 191 trend discrepancies are
resolved. The preceding Task-03-only results are historical; the
[combined audit](../acceptance-audit.md) and its manifest are authoritative
for the integrated result. Format 11 and ISF mode histories are preserved.
