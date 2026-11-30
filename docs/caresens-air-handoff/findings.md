# CareSens Air: research findings (status 2026-11-30)

This file lists everything learned about the vendor library
(`libCALCULATION.so`, `air1_opcal4_algorithm`), for the parts the open engine
does not reproduce yet. Every result comes from black-box runs. Script names
refer to `tools/caresens-oracle/research/`; the raw notebook is
`checkpoint-2026-11-27.md` there. "Exact" means 0 mismatches on the stated data.

Field names and offsets come from `Common/src/main/cpp/air/air.hpp`; the full
map is `tools/caresens-oracle/research/state-offsets.txt` (regenerate with
`python3 state_map.py`). Abbreviations used below:

| Name | Meaning |
|---|---|
| raw | the 30 per-record 10 s currents (`tran_inA`, before the spike limiter) |
| rawmax | the maximum of raw for one record |
| 5min | `tran_inA_5min`, the record current before the lot offset |
| R | `result_glucose` |
| init | `init_cg`, factory glucose |
| seq | the transmitter sequence number |
| accepted | not data type 2 (contact rejection) and not error 64 |

## Common mechanisms

Confirmed:

- **Evaluation.** Every detector is evaluated on every record; the debug
  record shows each one's conditions (`err4_condi`, `err16_condi`, …) turning
  on and off. The error bit is a latch over those conditions.
- **Latch, errors 1, 2 and 4** (e267, e268, e269). The bit is
  `cond || (previous bit && record consecutive (seq = previous + 1) && accepted)`.
  - A rejected record reports 0 for these bits and preserves accepted detector
    state. A following accepted sequence gap clears the consecutive latch.
  - A sequence gap clears it; error 2 also requires its active condition-0
    history window to carry the recovery latch.
  - A time jump with a consecutive sequence keeps it.
  - State: `err1_result_prev` 24816, `err2_result_prev` 40088, `err4_result_prev` 48824.
- **Latch, error 16.** Permanent once any `err16_condi` is 1 (`err16_result_prev` 117280). A rejected record reports 0 for that record only.
- **Latch, error 32.** Permanent, and also reported on rejected records. Implemented.
- **Shared glucose buffer.** `err_glu_arr[288]` (offset 17144) holds round(R) for the last 288 records (24 h), with `time_standard_arr[288]` (456) alongside. It is filled per record (e209, e210). It feeds error 16's plasma filter; whether the other detectors read it was not tested.
- **`err_delay_arr[7]`** (17132) exists; not studied.
- **Device block.** The transmitter overwrites the whole device block from its BLE info packets: `airSaveSensorInfo2` in `air/java.cpp` copies 125–205 bytes into `DeviceInfo3Obj`. That block carries `err1_*`, `err2_*`, `err345_*`, `err6_*` and `err32_*` parameters (defaults in `DeviceInfo2Obj`). Real sensors may therefore send non-default thresholds.
  - The prior targeted probes for errors 4 and 32 (e237, e230) found no effect.
  - The [task 00 survey](device-parameters.md) found no changes in emitted bits 1, 2, 4, 16, 32 and 64 across 89 field elements. Bits 8 and 128 stayed inactive, so their dependencies remain unknown.
  - The defaults match measured thresholds in several places:
    - `err2_glu = 800` (the error 2 glucose limit)
    - `err2_cv[0] = 10` (the error 2 CV limit)
    - `err2_seq[1] = 11` (error 2 fires on about the 11th record)
    - `err345_raw = {0.1, 0.5, 0.2, 0.7}` (error 4 condition 0)
    - `err345_seq1[1] = 576`, `err345_seq3[1] = 864` (phase boundaries)

  Treat the remaining `err*` defaults as candidate thresholds.

## Error 16 (sensitivity)

Confirmed:

- **Format-11 integration:** the ISF mode reference, candidates, proportions
  and loss histories are persisted and imported. Mode/minimum alternatives
  and the mature flat-fit branch were recovered through `876a454b1`. The
  current decision rules are in [error-16 evidence](error-16-evidence.md#isf-mode-and-mature-loss-conditions);
  the [combined audit](acceptance-audit.md) is authoritative for acceptance.
- **Inputs** (e213, e214, e220, e222 and the [source experiment](error-16-evidence.md#the-actual-isf-input)):
  - `W` = .19203786935092992, .16522460111444, .11844988518211, .0716100935714, .03473077453465, .01186996852659, .00419148479069, .01186996852659, .03473077453465, .0716100935714, .11844988518211, .16522460111444 (newest first, sum 1; `err16lib.py`).
  - `P` (`err16_CGM_plasma`) = round(Σ W·round(R)) over the last 12 accepted records.
  - `ISF` (`err16_CGM_ISF_smooth`) = round(Σ W·revised current·100/slope100). Black-box replay identifies the revised-current history at offset 48888 from the error-128 path. It differs from the ordinary 5-minute current on low-signal recovery records.
  - Both are NaN unless those 12 records have consecutive sequence numbers; on rejected records the debug shows 0.
  - P is not affected by the history smoothing (`smooth_sig_in`).
  - Direct perturbation identifies the revised-current array as the filter input. The earlier tests on regular signals could not establish whether stages upstream of that array depend on glucose.
- **Update cadence** (e201): on a gapless run from sequence 1, plasma and ISF
  first become finite at sequence 12. Other statistics can begin updating at:

  | Statistic | From seq |
  |---|---|
  | `roc_value` | 871 |
  | `trend_min`, `trend_mode`, `trend_mean` | 692 |
  | `*_max` | 865 / 889 |
  | `roc_steady`, `roc_min` | 1101 |
  | mean slope and rsq | 968 |

- **Conditions.** Only conditions 0, 1 and 2 fired on empty-list replay.
  They use 24 consecutive accepted sequence numbers, the corresponding
  statistic histories and the pre-record diabetes profile. Condition 0 can
  also fire on the early mean reference from sequence 1728. The Kotlin
  engine now runs the detector and generates revised current independently.
  [Task 01 evidence](error-16-evidence.md) gives the update windows,
  thresholds and replay results.
- **Where it fires** (`err_survey.py`, `err_survey.json`): naturally in 7 of 268 runs:
  - fixtures `life-lot2-sensitivity-loss` (first record 2637), `holdout-life-other-lot1` (1893) and `holdout-late-takeover-lows` (1948)
  - random runs 67, 101 and 175 of the survey
  - with signal transforms (`stress.py`): `step_down` (1031), `slow_drop`, `sat`

Rejected:

- Simple AND rules over the exposed debug scalars do not separate the three conditions:
  - greedy AND (`rules.py`, run interactively on `err16_ds.npz`)
  - pairwise thresholds (e227)
  - CART trees (`cart.py`, run interactively)
  - hand-built conjunctions for condition 1 (e229)

  The best partial fits are below. Their odd split points (−30.2, −29.5) suggest non-exposed or previous-record values.
  - condition 1 ≈ `trend_mean_ratio` ≤ ~−30 ∧ `trend_mean_rsq` ≥ 0.8 ∧ `trend_mean_slope` ≤ −5 ∧ `trend_mean_max(_early)` ≤ ~182 ∧ `trend_mean_diff` ≤ ~−51
  - condition 2 ≈ `roc_steady` ≥ ~52 ∧ `trend_mean_ratio` ≤ ~−20 ∧ `trend_min_ratio` ≤ ~−20
  - condition 0 ≈ `trend_min_ratio` ≤ −45.5 ∧ `trend_mean_diff` ≤ −77.8 …
- Many transitions in `err16_tr.pkl` coincide with no threshold crossing of any exposed scalar.

Still open:

- Conditions 3–6 stayed inactive with empty lists. The state names (`err16_cal_cons_*`, `err16_cal_day_*`) and `err6_cal_*` point at user calibrations. Their behavior with a calibration list remains unknown.

## Error 4 (signal lost) and the delay flags

Confirmed and implemented:

- **Condition 0** (c0m4.py on `c0runs.pkl`, 80 noisy-dropout runs, 0 false positives / 0 false negatives). m = max raw over the last 4 accepted records with consecutive sequence numbers. The condition is:
  - seq < 865: m < 0.5 ∧ m·100/slope100 < 10
  - seq ≥ 865: m < 0.7 ∧ m·100/slope100 < 20
- **Condition 1** (relative current loss). From sequence 865, accepted
  five-minute currents within five sequence steps must stay at or below the cumulative
  minimum from the newest accepted sequence at or before `seq - 24`.
  At least two current differences in that window must be ≤ −1 nA, and
  the three prior accepted sequence numbers must be within three
  sequence steps. The [Task 04 probe](tasks/04-error-4-conditions.md)
  documents rounding, state import and continuation of the latch.
- **State.**
  - `err4_inA[390]` (40096): raw of the last 13 records, per accepted record.
  - `err4_min_prev[289]`, `err4_range_prev[51]`, `err4_min_diff_prev[289]`.
  - `err4_delay_flag_arr[576]` (48248).
  - Debug `err4_min` = running minimum of 5min; `err4_range` = 5min[i] − 5min[i−1]; `err4_min_diff` = min − min_prev.

Rejected (condition 0):

- The last 4 sequence slots, with a missing or rejected slot giving false (e265). Superseded: the vendor counts per accepted record.
- One threshold pair for the whole wear: the apparent hysteresis was the phase at seq 865.
- The variants in `c0m4.py`'s `L` dictionary: mean-max, ISF < 25 or < 30.

Conditions 2–4 were isolated on holdout 20808/24. Conditions 2 and 3 compare
the current window to 50% and 30% of the cumulative minimum at 24 and 36
sequence steps back, respectively. Condition 2 also counts older minimum
drops. Condition 4 uses the shorter reference, a recent glucose sum,
a current drop, and the raw delay flag across a short window. The
implemented conditions reproduce the independent latch at input 41 and
withhold inputs 42–49. [Task 04 evidence](tasks/04-error-4-conditions.md)

The delay tests D0–D4, the `err4_delay_condi` → `err4_delay_flag` rapid-drop gate, and the sensitivity-reference current band are confirmed and implemented (`CareSensAirDelayFlag.kt`, `CareSensAirCalibration.kt`, `CareSensAirCalibrationState.kt`, verified by `err4_delay_probe.py` with 0 mismatches across 1,231 runs / 2,374,726 accepted records):

- **Phases** (controlled by `seq` and pre-D updated `diabetes_before_7days_flag` `b7`, offset 10914):
  - Phase 1 (`seq < 865`): D0, D3.
  - Phase 2 (`seq >= 865 && !(seq >= 2017 && b7 >= 4)`): D0, D1, D2, D3 (resolves the `e284.py` late-start phase mystery: runs with `b7 < 4` remain in Phase 2 past `seq = 2017`).
  - Phase 3 (`seq >= 2017 && b7 >= 4`): D3, D4.
- **Tests** (`rR = roundAwayFromZero(result_glucose)`, `t5 = tran_inA_5min`, `consecutive = idx > 0 && accu_seq[-1] == seq - 1`):

  | Test | Exact rule | Active phase |
  |---|---|---|
  | D0 | `consecutive && max(rawmax, prev_rawmax) < 1.1` | Phase 1, Phase 2 |
  | D1 | `rR < 40 && rawmax < 1.5` | Phase 2 |
  | D2 | `rR < 40 && rawmax < 3.0 && rawmax * 100 / slope100 < 60` | Phase 2 |
  | D3 | `rR < 20 \|\| t5 < 0.4` | All |
  | D4 | `rR < 30 \|\| (rawmax < 0.8 && rawmax * 100 / slope100 < 20)` | Phase 3 |

- **Gate (`err4_delay_condi` → `err4_delay_flag`):** when `any(D0..D4)` holds:
  - If `seq < 865 || idx == 0 || prev_err4_delay_flag == 1`: `err4_delay_flag = 1`.
  - Else count prior accepted records `n_win` with `accu_seq > 0 && seq - accu_seq <= 23`:
    - If `n_win >= 21`: requires a consecutive rounded-glucose drop `g[k-1] - g[k] >= 40` ending at `g[k] < 100` in the `n_win` prior entries plus `rR`.
    - Else (`n_win < 21`): requires `D3 && err_glu_arr[-1] - rR > 50` (no `< 100` ceiling).

Rejected (D tests): D0 = 5min < 1.1, D1 = 5min < 1.5, and the assumption `err4_delay_flag == any(err4_delay_condi[0..4])` (superseded by the `seq >= 865` rapid-drop gate above).

## Data type 4 (low-signal flag)

Confirmed and implemented (`err4_delay_probe.py`, `CareSensAirDelayFlag.kt`, `CareSensAirCalibration.kt`; 0 mismatches across 1,231 runs / 2,374,726 accepted records):

- **Definition** (`e248`, `err4_delay_probe.py`, `err1_noise_probe.py`, `err2_probe.py`): `data_type 4 = err1_random_noise_temp_break || err2_delay_flag || err4_delay_flag`. `CareSensAirCalibration.process(record, noiseBreak = false)` computes `err1_random_noise_temp_break` via `CareSensAirError1` and `err2_delay_flag` via `CareSensAirError2` autonomously, ORing them with `err4_delay_flag` and the optional `noiseBreak` hook.
- **Trend.** `err_delay_arr[7]` (offset `17132`) is a 7-record FIFO of `data_type == 4` on accepted records, aligned with history slots 3–9. Any `1` in `err_delay_arr[0..6]` withholds `trend` (`100.0`).
- **Sensitivity reference and initial high-pass mean** (disproves `e277.py`'s type-4 pair hypothesis): both `sum_curr_for_mdc` / `sum_curr_cnt_for_mdc` (`seq 865..2016`) and `sum_curr_for_init_value` / `sum_curr_cnt_for_init_value` (`seq 5..24`) filter strictly by `0.5 <= corrected_re_current <= 50.0` nA, independent of `data_type == 4`, `slope100`, and `lot_type`.
- **Glucose accuracy impact (`err4_delay_probe.py --glucose-impact`):** before applying the `[0.5, 50.0]` filter, 71/1,071 runs (81,536/755,272 post-day-7 records, 10.8 %) had glucose discrepancies up to −73.91 mg/dL (seed 202 run 214; seed 202 run 127 had 2,310/2,310 post-day-7 records shifted by up to −0.309 mg/dL from 3 skipped records). After the fix, 0/1,071 runs and 0/755,272 post-day-7 records differ (`> 1e-7 mg/dL`).
- **Stand-ins removed:** `maybeLowFlag`, `historyMaybeFlagged` and `referenceMaybeFlagged` are removed, and Task 02 resolves the final `err1_random_noise_temp_break` trend difference (fresh sweep seed 202, run 16, record 484).

Rejected: `e277.py`'s hypothesis that `sum_curr_for_mdc` skips consecutive `data_type == 4` pairs; the first superset (`rawMax < 3 || R < 40 || init < 40`).

## Error 2 (high signal)

Confirmed and implemented (`err2_probe.py`, `CareSensAirError2.kt`, `CareSensAirCalibrationState.kt` format 10). See [Task 03](tasks/03-error-2.md).

- **Core conditions (`err2_condi[0..1]`):**
  - `err2_crt_cv` and `err2_cummax` are active when `seq >= 289`, `acceptedCount >= 20`, and the last 11 accepted sequences are consecutive (`consec11`); otherwise `err2_cummax` resets to `NaN`. `err2_crt_cv` is the 12-record sample CV% (`ddof=1`) of `tran_inA_5min`, and `err2_cummax` tracks `max(current5Min)` whenever `crt_cv < 10.0 && current5Min >= slope100`. Every accepted record appends `err2_cummax` to `err2_cummax_foretime[100]`.
  - **Condition 0:** active when `seq >= 289 && acceptedCount >= 20 && consec11` and a foretime entry exists at `accu_seq <= seq - 20`. Requires all 12 recent `tran_inA_5min >= 2 * foretime[refIdx]` (compared at `1e-10` rounding), all 12 recent rounded glucoses `>= 800`, and `crt_cv < 10.0`.
  - **Condition 1:** active even before `seq 289` when `acceptedCount >= 6` and the last 5 accepted sequences are consecutive (`consec5`). Over entries in the last 6 accepted records with `seq - accu_seq <= 5`, requires `tran_inA_5min >= 10 * slope100 + 2` and rounded glucose `>= 1400`.
  - **Latch (`err2_result_prev`):** carries across consecutive accepted records only when inside the active condition-0 window (`seq >= 289 && acceptedCount >= 20 && consec11 && refIdx >= 0`). Rejected records emit bit 2 = `0` and leave all 13 `err2_*` state fields untouched; a subsequent accepted record reusing the rejected sequence number preserves the latch.
- **Delay sub-system (`err2_delay_*`):** from `acceptedCount >= 6`, computes `roc` (`dt <= 600` s) and 6-point OLS `slope_sharp` (`span <= 3600` s, `>= 4` valid glucoses `>= 50`). From `acceptedCount >= 576`, requires `>= 288` unflagged (`0`) entries in `err2_delay_flag_prev[0..563]` (capping any continuous delay episode at 288 records), computes 5%–95% value-inclusive trimmed means of `abs` over unflagged entries in `[0..563]`, applies `slope_sharp >= 0` hysteresis on `pre_condi[0..2]` (`roc >= 28*rocTm`, `slope >= 18*slpTm`, `slope >= 5.0`), sets `err2_delay_flag` when `(c0 || c1) && c2` (with the glucose condition defined in Task 03), and releases when pre-rotation glucose history slot 0 is `NaN`, any of the 6 recent slopes is `NaN`, or all 6 are `< 0` with all 6 recent valid glucoses `< 1.1 * revised_value`. Feeds `data_type == 4` and `err_delay_arr[7]`.
- **Device parameters:** Controlled perturbations confirmed all `err2_*` device fields are ignored even at exact threshold boundaries.
- **Verification:** All 17 `err2_*` debug fields, bit 2, and the type-4
  check matched over 375,539 accepted outputs in `err2_probe.py`.
  The final format-11 integration reproduces raw masks, both publication
  gates, all three delay sources, type, glucose and trend across all three
  mixed cohorts (542,487 measured inputs), after 3,496 controlled
  onset/release perturbations. The formula above describes the implementation. [Combined audit](acceptance-audit.md)

## Error 1 (noise) and the noise break

Confirmed and implemented (`err1_noise_probe.py`, `CareSensAirError1.kt`, `CareSensAirCalibration.kt`, `CareSensAirCalibrationState.kt` format 8; see [Task 02](tasks/02-error-1.md)):

- **180-minute buffers:** On every accepted record (including clock-fill records), `err1_time_1min[180]` appends `sampleTime[5, 11, 17, 23, 29]`, `err1_inA_1min[180]` appends `minuteCurrents[0..4]`, and `err1_SG_1min[180]` appends `blended[5, 11, 17, 23, 29]`. Rejected records leave all `err1_*` state untouched.
- **Part B (ordinary noise & noise break, `seq >= 24`):**
  - On consecutive accepted records, `err1_i_sse_d_mean` is the mean squared error over the 30 raw 10 s currents against 6-step piecewise-linear interpolation of `[err1_prev_last_1min_curr, minuteCurrents[0..4]]`; `err1_is_contact_bad` is `(currents[1] - minute[0] < -0.5) && all(currents[k] - currents[k-1] > -0.5 for k in 2..29)`.
  - 288-record adaptive thresholds (`err1_th_sse_d_mean*`, `err1_th_diff*`) compute `10 × mean` over consecutive windows and track `min(prev, curr)`.
  - `err1_random_noise_temp_break` is `all(err1_i_sse_d_mean4h[-4:] >= 2.0)` (exact boundary `1.9999999 -> 0`, `2.0000000 -> 1`). Feeds `data_type == 4` and `err_delay_arr[7]`, resolving seed `202/16` input 484 trend.
  - `err1_result = err1_result_prev || BranchA || BranchB`: Branch A counts `sse > max(thSse, 0.001)` in 48 final sequence numbers against `n1 = {43, 40, 37, 34}` at `{0.05, 0.1, 0.5}`; Branch B counts `sse > 3.0 && !contactBad` in 24 final sequence numbers `>= 12`. A sequence gap clears the latch. Rejected records preserve the latch and emit bit 1 = `0`.
- **Part A (180-minute temporary-break detector `err1_result_TD`):**
  - Active when `acceptedCount >= 864`, 36 consecutive `accu_seq`, `time1Min[0] > 0`, `span <= 11400` s, and no duplicate `time1Min`.
  - Runs stages `m1`–`m3` (peak finding, `+-2` shift, `w = int(mean(SG)/10)`, `thr2 = 0.02 * mean(SG)`, `thr3 = 0.002 * mean(SG)`), `t1`–`t10` (trio formation, weak-pair merge, `t4`/`t5` peak extension, `t6` `v == p1` drop + previous-trio extension, `t7` asymmetry `(x + y - xy)/(1 - xy) < 0.10968708067307`, `t8` shared-peak extension `<= 1205` s with deeper valley, `t9` `<= 1201` s, `t10` drops `>= 0.2 * slope100`), `cnt` rising-edge overlap deduplication, and the 36-record `past_range` / `sumTD >= 2 || anyTD` latch.
  - Emits bit 1 as `(err1_result || err1_result_TD)` on accepted records (`0` on rejected). `err1_result_TD` does not set `err1_result_prev`.
- **Device parameters:** Controlled `Replay` sweeps confirmed runtime edits to `dev['err1_*']` and `dev['contact_*']` are ignored by the vendor library.
- **Verification:** **0 mismatches** across 16 Part B fields (15 runs, >37,000 records) and 20 TD fields (6 pub-audit runs, 6,235 active records); **0 / 1,050** publication discrepancies (`publication_audit.py`, down from 1,341); **0 differ / 0 raw bit-1 mismatches** across all 1,050 standard sweep runs, 200 clock-fill sweep runs (autonomous + recover-after-fill), and all 18 `stress.py` transforms.

## Errors 8 and 128

No input was found that emits bit 8 or bit 128 (`stress.py`, `stress2.py`).
`err8_condi[2]` and bit 128 stayed 0 throughout. What was tried for bit emission:

- all 18 signal transforms
- temperatures 10–50 °C, 0 °C, −5 °C, NaN, and alternating 30/38 °C
- a sequence wrap at 65535
- the clock going backwards
- a duplicate sequence number
- a start at seq 4000

Confirmed for the **error-128 revised-current stage** (`err128_revised_current_probe.py`,
`Error128RevisedCurrent.kt`; 0 mismatches across 2,374,726 accepted records and
1,894 active records over 1,231 runs including fixtures, decay corpus, 900 mixed
runs and 150 independent holdout runs):

- **State:** `err128_flag_prev[40]` (48826), `err128_normal_prev` (48872),
  `err128_revised_value_prev` (48880), `err128_CGM_c_noise_revised_value[36]` (48888).
  Rejected records (`data_type == 2` or error 64) leave all four fields unchanged.
- **Gate:** active only when `idx >= 36` (prior accepted records) and pre-record
  `diabetes_before_7days_flag` is in `{0, 1, 2}`. Otherwise `err128_flag = 0`,
  `err128_normal = NaN`, and `err128_revised_value = tran_inA_5min`.
- **Onset (`err128_flag_prev[39] == 0`):** fires when the 11 prior accepted
  records satisfy `accu_seq[-11] != 0`, `1 <= seq - accu_seq[-11] <= 11`, none
  exceeds `120.0` mg/dL, at least 9 of their 10 consecutive intervals have
  `dt != 0` and `|Δg / (dt / 60)| < 0.8` mg/dL/min, and the current step has
  `dt != 0` and `(g - err_glu_arr[-1]) / (dt / 60) < -2.5` mg/dL/min (using
  rounded glucose `err_glu_arr` and unsigned 32-bit `dt`). Onset sets
  `err128_normal = err_glu_arr[-1]` and holds `err128_revised_value_prev`.
- **Persistence (`err128_flag_prev[39] == 1`):** stays active (holding
  `err128_normal_prev` and `err128_revised_value_prev`) iff `err128_flag_prev[4] == 0`
  (36 accepted records ago), `|seq - accu_seq[-1]| <= 3`, and
  `!(g >= 80.0 || g >= err128_normal_prev)`.
- **Update:** on every accepted record, `err128_flag_prev` shifts left by 1 and
  appends `err128_flag`, `err128_CGM_c_noise_revised_value` shifts left by 1 and
  appends `err128_revised_value`, and the `*_prev` scalars store the new values.
- **Device parameters:** `cal_noise`, `errcode_version` and `sensor_version`
  perturbations did not affect revised-current activation or values.

State (error 8): only `err8_result_prev` (48825).

Not explored:

- bit-8 and bit-128 emission with state perturbation (`err8_result_prev`),
  `err345_filtered/min/range/md` gates, or calibration-list input

## Record filling

Confirmed (commit 99eb5936d; legacy harness, e89–e109):

- **When.** With a consecutive sequence number and a time step of 480–1379 s, `air1_opcal4_algorithm` writes up to four outputs and debug records for one input, filling the missed slots.
  - It returns the count; the oracle gives each input four slots (`count[i]`).
  - The app now has room for four (native fix); before, it overran by about 4.7 KB.
- **Synthesised samples.** The filled ADC samples (`workout` of the filled outputs) are a **linear** function of the inputs (superposition holds).
  - They depend on the three 10-sample block means of the previous record and on the first block of the current record.
  - The current record's samples 10–29 have no effect.
  - The unit responses are measured to about 1e-5 (e98, `fillB.npy` from that script).

Rejected interpolants: none reproduce the unit responses.

- a cubic spline through the block means at −250, −150, −50 and 350 s (or shifted by 5 s), with natural, not-a-knot, clamped or ((1,0),(2,0)) ends (e98)
- a cubic Lagrange polynomial through the same means, and PCHIP- or Akima-type end slopes, tried interactively (no script kept)

The right end has zero curvature. The slope at −50 s is a combination of the three secants, with weights about −0.163, 0.879 and 0.284, which depend on the gap (e104 prints them for gaps 480–1379).

[Task 08](tasks/08-record-filling.md) verifies the output counts,
cumulative sequence offset, sample timing and the interpolated ADC
formula. Autonomous replay exercises the resulting calibration and
detector state. A simplified ADC bridge changes real glucose and can
miss an error-4 latch.

## Other open differences

- **Takeover during dropouts.** In run 99 of the import sweep with seed 7 (spec seed 121379890, started from vendor state after record 1120), the minute currents differ at record 1425. Not investigated. Reproduce:
  ```
  python3 differential.py --runs 100 --seed 7 --import-state
  ```
  then `dg.py` on that spec.
- **Sample current.** ADC to current agrees to ±4 ulp, not bit for bit (`e184.py`, `e186.py` tried fma and operation-order variants). A spike-limiter decision exactly on its threshold could flip; none was seen in 900 runs.

## Reproduction commands

```
export CARESENS_REFERENCE_LIB=/abs/path/arm64-v8a/libCALCULATION.so
export JAVA_HOME=/path/to/jdk17
cd tools/caresens-oracle
python3 differential.py --runs 300 --seed 101          # fresh sweep (also --seed 202)
python3 differential.py --runs 150 --seed 7 --import-state   # takeover sweep (also --seed 8)
cd research
python3 stress.py           # trigger table for 18 transforms
python3 stress2.py          # err8/err128 search: temperature, sequence, clock
python3 err_survey.py       # bits over fixtures + 250 random specs -> err_survey.json
python3 e226.py; python3 e228.py   # err16 datasets
python3 e273.py; python3 c0m4.py   # err4 condition 0 dataset and model score
python3 e248.py             # data type 4 identity check
python3 e267.py; python3 e268.py; python3 e269.py   # latch rules
python3 dg.py "<spec dict>" <record>   # vendor vs engine around one record
```

Last sweep results after Task 02 (`MODELLED = 1 | 4 | 16 | 32 | 64`):

- **Fresh**, seeds 101 and 202 (300 runs each, 1,099,980 inputs): **0 of 600 differ**, **0** usable records not claimed exact, **0** raw bit-1 mismatches (906 vendor bit-1 outputs), **0** publication discrepancies (including seed 202 run 16 input 484).
- **Takeover**, seeds 7 and 8 (150 runs each, 329,550 inputs): **0 of 300 differ**, **0** usable records not claimed exact, **0** raw bit-1 mismatches (2,736 vendor bit-1 outputs), **0** publication discrepancies.
- **Holdout**, fresh seed 303 (100 runs, 168,220 inputs) and takeover seed 9 (50 runs, 50,171 inputs): **0 of 150 differ**, **0** usable records not claimed exact, **0** raw bit-1 mismatches (63 vendor bit-1 outputs), **0** publication discrepancies.
- **Clock-fill sweep**, seed 101 (100 runs, 163,400 inputs, 88 filled runs, 2,323 vendor bit-1 outputs): **0 of 100 differ** in both autonomous and `--recover-after-fill` modes, **0** raw bit-1 mismatches.

**Historical sweep exclusions at Task 05 completion:**

- errors 1, 2, 8, 16 and 128 (only bits 4, 32 and 64 are compared)
- readings the vendor withholds under them
- records where the engine says `exact = false`
- everything from the first filled record on
- bit 4 from the first record where an err4 condition other than 0 fired
