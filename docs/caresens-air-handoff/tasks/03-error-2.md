# Task 03: error 2 (sustained high signal)

Setup and conventions: `00-shared-infrastructure.md`. Background:
`../findings.md`, section "Error 2".

## Status

Implemented in the open Kotlin engine (`CareSensAirError2.kt`,
`CareSensAirCalibration.kt`, `CareSensAirCalibrationState.kt` format 9,
`CareSensAirVendorState.read`), with `ERROR_HIGH` (bit 2) added to
`modelledErrors` and `differential.py` `MODELLED`, new high-plateau and
holdout fixtures (`err2-high3-plateau`, `err2-sat-plateau`,
`holdout-err2-slope-delay`, `vendor-err2`), unit tests
(`CareSensAirError2Test.kt`, `CareSensAirReferenceFixtureTest.kt`), and
the black-box verification probe (`tools/caresens-oracle/research/err2_probe.py`).

## Recovered specification (black-box)

Verified against `libCALCULATION.so` (SHA-256
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`) with
**0 mismatches** across all 17 `err2_*` debug fields, bit 2, and the
`data_type == 4` identity over 372,836 accepted outputs (16,686 vendor
bit-2 outputs, 2,024 `err2_delay_flag` outputs) and all controlled
perturbations (`err2_probe.py`).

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
      - If `!prevFlag`: sets `1` iff `c0 && c1 && c2` (capturing `revised_value = g_valid`).
      - If `prevFlag`: clears to `0` iff any of the 6 recent `slope_sharp`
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

- `tools/caresens-oracle/research/err2_probe.py --all`:
  - Controlled perturbations: **0 failures** (6 full edge-case replays exact).
  - 17-field `err2_*` debug + bit-2 + `data_type == 4` parity across stress,
    fixtures, and sweeps: **0 mismatches** over **372,836** accepted outputs
    (**16,686** vendor bit-2 outputs, **2,024** `err2_delay_flag` outputs).
  - 60-run randomized Kotlin high-signal holdout (60,435 inputs, fresh +
    takeover + clock-fill across `high3`/`sat` and random `slope100`):
    **7,736** vendor bit-2 outputs, **1,528** `err2_delay_flag` outputs,
    **0 `raw_bit2_diff`**, **0 `dt_diff`**, **0 `withheld`**.
  - **Unrelated pre-existing Error 1 holdout discrepancy (out of Task 03 scope):**
    run 24 (`seed=379152905`, `slope100=7.91744`, `gap_permille=15`, `high3@600`,
    input 699) emits engine bit 1 (`err=1`) while vendor emits `err=0`
    (`suppressed=14` over inputs 699–712; bit 2 and `data_type` match on every
    record). Error 1 (`CareSensAirError1.kt`) was intentionally left untouched.
- Mobile & Wear unit tests (post-final edit):
  `./gradlew --offline :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest` — **PASS**.
- Oracle unit tests (post-final edit):
  `python3 -m unittest discover -s tools/caresens-oracle` — **7/7 OK**.
- Full `combined_acceptance.py` sweeps (stress, fixtures, 1,050 standard, and
  280 clock-fill) passed with 0 bit-2 diffs prior to the final two holdout
  edge-case fixes (`unflagged >= 288` delay cap and `canCarryLatch = consecutive && refIdx >= 0`)
  and should be re-run after this checkpoint (see `../acceptance-audit.md` for
  exact commands).
