# Task 02: error 1 (noise) and its noise break

Error 1 is the noise detector. Its by-product, `err1_random_noise_temp_break`,
is half of data type 4 (task 05). This task owns both. Task 05 consumes the
noise break and does not decode it separately.

See the [oracle setup](00-shared-infrastructure.md) and [frozen acceptance report](../acceptance-audit.md).

## Status: implemented and verified (0 discrepancies)

Implemented in `CareSensAirError1.kt`, wired into `CareSensAirCalibration.kt`
(`ERROR_NOISE = 1`, autonomous `noiseBreak` into `CareSensAirDelayFlag.update` and
`dataType == 4`, keeping `@JvmOverloads fun process(record: Record, noiseBreak: Boolean = false)`
backward-compatible), `CareSensAirCalibrationState.kt` (`VERSION = 8`, reading versions `2..8`,
importing offsets `19448..24856` and trailing `accu_seq[829..864]` in `CareSensAirVendorState.read`),
`CareSensAirOpenCalibrationShadow.kt`, `CareSensAirReferenceFixtureTest.kt`, and
`tools/caresens-oracle/differential.py` (`MODELLED = 1 | 4 | 16 | 32 | 64`).

Executable black-box probe and stage-by-stage verifier:
`tools/caresens-oracle/research/err1_noise_probe.py`.

## Recovered specification

### 1. Per-accepted-record 180-minute buffers

On every accepted record (including synthesized clock-fill records), all three 180-slot buffers
shift left by 5 (`[0:175] = prev[5:180]`) and append 5 new values at `[175:180]`:

- `err1_time_1min[-5:]` = `sampleTime[5, 11, 17, 23, 29]` (equals `[t-240, t-180, t-120, t-60, t]` on nominal records and the compressed minute grid on the first clock-fill record)
- `err1_inA_1min[-5:]` = `tran_inA_1min[0..4]` (`minuteCurrents`)
- `err1_SG_1min[-5:]` = `blended[5, 11, 17, 23, 29]` where `blended = blendWithPrevious(medians, previousMedians)` if blended else `medians`

On rejected records (`data_type == 2`), all `err1_*` state is left untouched and bit 1 is `0`.

### 2. Part B — Ordinary noise, adaptive thresholds, contact-bad, noise break & latch

- **Warmup gate:** Part B activates once `seq >= 24` (`seq > err1_seq[0] = 23`).
  Before `seq == 24`, outputs are `0` and 100-slot buffers / adaptive counters are untouched
  (only `err1_prev_last_1min_curr = minute[4]` and `prev_tran_inA_5min = current5Min` track).
- **Consecutive accepted record (`seq >= 24 && consecutive`):**
  - `err1_i_sse_d_mean`: piecewise-linear interpolation of `[err1_prev_last_1min_curr, minute[0..4]]`
    at 6 sub-steps per minute (`interp[6*m + j] = a + (b - a) * (j + 1) / 6`),
    `sse = (1/30) * sum_{i=0..29} (currents[i] - interp[i])^2` (exact to `3.5e-17`).
  - `err1_current_avg_diff = current5Min - prev_tran_inA_5min` (exact to `0.0`).
  - `err1_is_contact_bad`:
    `(currents[1] - minute[0] < -0.5) && all(currents[k] - currents[k-1] > -0.5 for k in 2..29)`.
  - Shift `err1_is_contact_bad1h[100]`, `err1_i_sse_d_mean4h[100]`, `err1_current_avg_diff_prev[100]`
    left by 1 and append `(contactBad, sse, diff)`.
  - **Adaptive thresholds** (`err1_n_last = 288`, `err1_multi = {10, 10}`):
    - Initial 288-sample window (`err1_isfirst0 == 0`):
      - `n == 0`: `ths1 = sse`, `thd1 = |diff|`, `n = 1`, `ths = ths1`, `thd = thd1`.
      - `1 <= n < 288`: `ths1 += sse`, `thd1 += |diff|`, `n += 1`, `ths = ths1`, `thd = thd1`.
      - `n == 288`: `ths1 = ths2 = ths = (ths1 / 288) * 10`, `thd1 = thd2 = thd = (thd1 / 288) * 10`,
        `err1_isfirst0 = err1_isfirst1 = err1_isfirst2 = 1`, `n = 0` (current sample not accumulated).
    - Subsequent 288-sample windows (`err1_isfirst0 == 1`):
      - `err1_isfirst2 == 1`: `err1_isfirst2 = 0`, `ths1 = ths`, `thd1 = thd`, `ths2 = sse`, `thd2 = |diff|`, `n = 1`.
      - `n < 288`: `ths2 += sse`, `thd2 += |diff|`, `n += 1`.
      - `n == 288`: `ths2 = (ths2 / 288) * 10`, `thd2 = (thd2 / 288) * 10`,
        `ths = min(ths1, ths2)`, `thd = min(thd1, thd2)`, `err1_isfirst2 = 1`, `n = 0`.
  - **`err1_random_noise_temp_break`:** `all(sse4h[-4:] >= 2.0)` (exact boundary:
    `1.9999999 -> 0`, `2.0000000 -> 1`). Feeds `data_type == 4` and `err_delay_arr[7]`.
  - **`err1_result`:** `err1_result_prev || BranchA || BranchB`:
    - **Branch A:** `!isnan(ths) && count(sse > max(ths, 0.001)) >= n1(ths)`
      over accepted inputs in `[seq - 47, seq]`,
      with `n1 = 43` (`ths < 0.05`), `40` (`0.05 <= ths < 0.1`), `37` (`0.1 <= ths < 0.5`),
      `34` (`ths >= 0.5`).
    - **Branch B:** `count(sse > 3.0 && contactBad == 0) >= 12` over accepted
      inputs in `[seq - 23, seq]`.
  - **`err1_result_prev`:** updated to `err1_result`.
- **Non-consecutive accepted record (`seq >= 24`, gap):**
  - `sse = 0`, `diff = 0`, `cb = 0`, `rntb = 0`, `err1_result = 0`, and **`err1_result_prev = 0`** (clears latch).
  - 100-slot buffers shift left by 1 and append `(0, 0.0, 0.0)`. Adaptive threshold counters are unchanged.
- **Bit-1 emission:** `error_code1 = (err1_result || err1_result_TD)` on accepted records,
  `0` on rejected records. `err1_result_TD` does **not** set `err1_result_prev`.
- **Device parameters:** Controlled `Replay` sweeps confirmed the vendor library ignores
  runtime modifications to `dev['err1_*']` and `dev['contact_*']` (compiled-in constants).

### 3. Part A — 180-minute temporary-break detector (`err1_result_TD`)

All 20 intermediate and output TD fields (`m2`, `m3`, `t1`, `t2`, `t3`, `t6`, `t7`, `t8`, `t9`,
`t10`, `cnt`, `tb`, `cond0`, `cond1`, `past_range`, `sumTD`, `anyTD`, `resTD`, `time_trio`,
`val_trio`) match **0 / 6,235** active records across all six publication-audit runs:

| Stage | Exact Rule |
|---|---|
| Activation gate | `acceptedCount >= 864 && 36 consecutive accu_seq && t1m[0] > 0 && (t1m[179] - t1m[0]) <= 11400`. If false, shift `0` into `past_range[36]` and return `err1_result_TD = 0`. If open and adjacent minute timestamps are equal, skip trio evaluation and shift `0`, but emit the existing cumulative result `sumTD >= 2 \|\| anyTD != 0`. |
| `m1` (`t1_max`) | Strict local maxima `i` in `1..177`: `inA[i] > inA[i-1] && inA[i] > inA[i+1]`. If `< 2`: shift `0` into `past_range` and return `resTD = (sumTD >= 2 \|\| anyTD != 0)`. |
| `m2` (`t2_max`) | If `t1_max[0] <= 2`, `sh = t1_max`; else `sh[k] = argmax(inA[p-2..p+2])`. Let `w = int(mean(SG) / 10.0)`, `thr2 = 0.02 * mean(SG)`. Keep `sh[0]`; drop `sh[k]` if `sh[k] == sh[k-1]` or (`sh[k] - sh[k-1] <= w && \|inA[sh[k]] - inA[sh[k-1]]\| < thr2`). |
| `m3` (`t3_max`) | `thr3 = 0.002 * mean(SG)`. Keep `p` in `t2_max` iff `p < 6 \|\| p > 174 \|\| any(\|inA[j] - inA[j-1]\| >= thr3 for j in p-5..p+5)`. |
| `t1` (`t1_trio`) | Adjacent peak pairs `(p1, v, p2)` with `v = argmin(inA[p1..p2])`. |
| `t2` (`t2_trio`) | Keep trios with `max(inA[p1] - inA[v], inA[p2] - inA[v]) >= thr2`. |
| `t3` (`t3_trio`) | Merge consecutive `L` (`d2 < thr2`) + `R` (`nd1 < thr2`) when `\|inA[np1] - inA[p2]\| < thr2`, keeping `(p1, nv, np2)`. |
| `t4`/`t5` (in-place) | For each trio `i`: if `i + 1 < len` and `inA[p2] - inA[v] < thr2 && inA[np1] - inA[p2] >= thr2`, set `p2 = np1`; if `i > 0` and `inA[p1] - inA[v] < thr2 && inA[pp2] - inA[p1] >= thr2`, set `p1 = pp2`. |
| `t6` (`t6_trio`) | Drop trios with `v == p1`. When `i > 0` and trio `i - 1` did not have `v == p1`, extend the previous kept trio's `p2` to `tr[i].p2`. |
| `t7` (`t7_trio`) | Drop `v == p2`, `v == p1`, `d1 <= 0 && d2 <= 0`, or asymmetry `(x + y - x*y) / (1 - x*y) < 0.10968708067307` on the smaller-drop side (`x = dt_small / (dt1 + dt2)`, `y = d_small / d_large`, signed). If `t7` is empty: shift `0` into `past_range` and return `resTD = (sumTD >= 2 \|\| anyTD != 0)`. |
| `t8` (`t8_trio`) | Copy `t7`; for each `i` with shared peak `t7[i].p2 == t7[i+1].p1` and `t1m[t7[i+1].p2] - t1m[t7[i].p1] <= 1205` s, set `t8[i].p2 = t7[i+1].p2` and `t8[i].v = argmin(inA[vL], inA[vR])`. |
| `t9` (`t9_trio`) | Keep trios with `t1m[p2] - t1m[p1] <= 1201` s. |
| `t10` (`t10_trio`) | Keep trios with `inA[p1] - inA[v] >= 0.2 * slope100 && inA[p2] - inA[v] >= 0.2 * slope100`. |
| `cnt` | `n - count_rising_edges(c)` where `c[j] = (inA[v_j] >= inA[v_{j+1}]) && (t1m[p2_{j+1}] - t1m[p1_j] <= 1201 \|\| p1_{j+1} < p2_j)`. |
| Latch / `resTD` | `cnt >= 5 -> tb = 0, cond = (0, 1), anyTD = 1`; else if `all(past_range == 1) -> tb = 0, cond = (0, 0)`; else if `cnt == 4 -> tb = 1, cond = (prev_tb == 0 ? 1 : 0, 0), sumTD += cond[0]`; else if `prev_tb == 1 -> tb = 1, cond = (0, 0)`; else `tb = 0, cond = (0, 0)`. Shift `tb` into `past_range[36]`. `resTD = (sumTD >= 2 \|\| anyTD != 0)`. |

## Verification results

Task 03 Kotlin holdout run 24 (scenario seed 379152905) exposed the
accepted-record window bug. On one-based input 700 the old rule counted
45 SSE excesses in the accepted tail. Only 42 were inside the vendor's
final-sequence window, below the required 43. The old latch falsely
emitted bit 1 on inputs 700–724 and suppressed the 14 in-range readings
at inputs 711–724. The regression fixture covers fresh replay, restart
and vendor takeover. The probe moves a qualifying sample across each
window boundary and verifies the strict comparison at the 0.001 floor.

| Verification | Scope | Result |
|---|---|---|
| `err1_noise_probe.py --all` | 6 perturbation assertions; 16 Part B fields across 15 runs (>37,000 records); 20 TD fields across 6 pub-audit runs (6,235 active records) | **0 mismatches** |
| `publication_audit.py` | All 1,050 sweeps (`101×300`, `202×300`, `303×100` fresh; `7×150`, `8×150`, `9×50` takeover) | **0 / 1,050 affected runs, 0 discrepancies** (down from 1,341) |
| `differential.py` (standard 1,050 runs) | 1,647,921 measured inputs, 3,705 vendor bit-1 outputs (including `202/16` input 484 trend) | **0 differ, 0 raw bit-1 mismatches, 0 inexact, 0 withheld** |
| `differential.py --clock-fill-sweep` (seed 101, 100 runs) | 163,400 inputs, 88 filled runs, 2,323 vendor bit-1 outputs (both autonomous and `--recover-after-fill`) | **0 differ, 0 raw bit-1 mismatches, 0 inexact** |
| `stress.py` (18 transforms vs Kotlin engine) | 27,000 stress records, 7,774 vendor bit-1 outputs, 2,320 `data_type == 4` outputs | **0 bit-1 mismatches, 0 `data_type == 4` mismatches** |
| Unit & fixture tests | `CareSensAirError1Test.kt`, 29 fixtures (`err1-noise-break`, `err1-temporary-break`, `vendor-err1-td.bin.gz`), Mobile + Wear unit tests | **All passing** |

The [combined audit](../acceptance-audit.md) added two clock-fill regressions
for the equal-minute-timestamp case. Seed 10808 run 12 first diverged at input
2598, after filling at input 1257. The vendor continued emitting an existing
TD result. Seed 20808 run 21, input 1207, showed that evaluating trios with
equal minute timestamps can create a false episode. The vendor's intermediate
trio counts stayed zero in both windows. Both regressions cover format-8
restart around the jitter and the fill.

## State offsets imported in `CareSensAirVendorState.read`

| Field | Offset |
|---|---|
| `accu_seq[829..864]` | `1610 + 2 * (829 + k)` |
| `err1_th_sse_d_mean1/2`, `err1_th_sse_d_mean`, `err1_th_diff1/2`, `err1_th_diff` | 19448–19495 |
| `err1_n`, `err1_isfirst0..2` | 19496–19500 |
| `err1_prev_last_1min_curr` | 19504 |
| `err1_is_contact_bad1h[100]` | 19512 |
| `err1_i_sse_d_mean4h[100]` | 19616 |
| `err1_current_avg_diff_prev[100]` | 20416 |
| `err1_SG_1min[180]`, `err1_time_1min[180]`, `err1_inA_1min[180]` | 21216, 22656, 23376 |
| `err1_result_prev` | 24816 |
| `err1_TD_temporary_break_flag_past_range[36]`, `err1_sum_result_condition_TD`, `err1_any_result_condition_TD` | 24817–24856 |
