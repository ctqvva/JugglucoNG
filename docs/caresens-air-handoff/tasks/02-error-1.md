# Task 02: error 1 (noise) and its noise break

Error 1 is the noise detector. Its by-product, `err1_random_noise_temp_break`,
is half of data type 4 (task 05). This task owns both. Task 05 consumes the
noise break and must not decode it separately.

Setup and conventions: `00-shared-infrastructure.md`. Background:
`../findings.md`, section "Error 1".

## Goal

Exact `err1_result`, `err1_result_TD`, the error 1 latch, and `err1_random_noise_temp_break`.
All 1,341 remaining publication discrepancies in `publication_audit.py` originate from
58 episodes of `err1_result_TD` across six runs (`101/193`, `7/131`, `8/126`, `8/127`,
`8/134`, `9/41`), and seed `202/16` input 484 trend differs because of
`err1_random_noise_temp_break` on input 479 (`r = 478`, `seq = 1078`).

## Checkpoint (black-box recovery status)

Executable probe and stage-by-stage verifier:
`tools/caresens-oracle/research/err1_noise_probe.py`.

### 1. Per-accepted-record 180-minute buffers (verified exact)

On every accepted record, all three 180-slot buffers shift left by 5 (`[0:175] = prev[5:180]`)
and append 5 new values at `[175:180]`:

- `err1_time_1min[-5:]` = `[t - 240, t - 180, t - 120, t - 60, t]`
- `err1_inA_1min[-5:]` = `tran_inA_1min[0..4]` (`minuteCurrents`)
- `err1_SG_1min[-5:]` = `[vals[5], vals[11], vals[17], vals[23], vals[29]]` where
  `vals = blendWithPrevious(medians, previousMedians)` if blended else `medians`
  (0.0 when no LOESS output exists; verified to `5.3e-14`).

On rejected records (`data_type == 2`), all `err1_*` state is left untouched.

### 2. Part B — Ordinary noise, adaptive thresholds, contact-bad, noise break & latch (verified 0 mismatches)

Verified to **0 mismatches** across all 16 Part B state/debug fields on `202/16`, all six
publication-audit runs (`101/193`, `7/131`, `8/126`, `8/127`, `8/134`, `9/41`), and all eight
noisy `stress.py` transforms (`noise200`, `noise1000`, `alt`, `spike1`, `ramp_in_rec`,
`dropouts`, `halfrec`, `saw`) — >37,000 records total:

- **Warmup gate:** Part B only activates once `seq >= 24` (`seq > err1_seq[0] = 23`).
  Before `seq == 24`, outputs are `0` and 100-slot buffers / adaptive counters are untouched
  (only `err1_prev_last_1min_curr = m1[4]` and `prev_c5 = tran_inA_5min` track).
- **Consecutive accepted record (`seq >= 24 && seq == prev_seq + 1`):**
  - `err1_i_sse_d_mean`: let `pts = [err1_prev_last_1min_curr, m1[0], m1[1], m1[2], m1[3], m1[4]]`
    and `interp[6*mi + j] = pts[mi] * (1 - (j+1)/6) + pts[mi+1] * ((j+1)/6)` for `mi in 0..4, j in 0..5`.
    Then `err1_i_sse_d_mean = (1/30) * sum_{i=0..29} (tran_inA[i] - interp[i])^2` (raw `tran_inA`; exact to `3.5e-17`).
  - `err1_current_avg_diff = tran_inA_5min - prev_tran_inA_5min` (exact to `0.0`).
  - `err1_is_contact_bad`:
    `(tran_inA[1] - m1[0] < -0.5) && all(tran_inA[k] - tran_inA[k-1] > -0.5 for k in 2..29)`.
  - Shift `err1_is_contact_bad1h[100]`, `err1_i_sse_d_mean4h[100]`, `err1_current_avg_diff_prev[100]`
    left by 1 and append `(cb, sse, diff)`.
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
  - **`err1_random_noise_temp_break`:** `all(sse4h[-4:] >= 2.0)` (exact to 8 decimal places:
    `1.9999999 -> 0`, `2.0000000 -> 1`). Feeds `data_type == 4` and `err_delay_arr[7]`.
  - **`err1_result`:** `err1_result_prev || BranchA || BranchB`, where:
    - **Branch A:** `!isnan(ths) && count(sse4h[-48:] > ths) >= n1(ths)`,
      with `n1 = 43` (`ths < 0.05`), `40` (`0.05 <= ths < 0.1`), `37` (`0.1 <= ths < 0.5`),
      `34` (`ths >= 0.5`), strict `sse > ths`.
    - **Branch B:** `count(sse4h[-24:] > 3.0 && cb1h[-24:] == 0) >= 12`, strict `sse > 3.0`.
  - **`err1_result_prev`:** updated to `err1_result`.
- **Non-consecutive accepted record (`seq >= 24`, gap):**
  - `sse = 0`, `diff = 0`, `cb = 0`, `rntb = 0`, `err1_result = 0`, and **`err1_result_prev = 0`** (clears latch).
  - 100-slot buffers still shift left by 1 and append `(0, 0.0, 0.0)`.
  - Adaptive threshold counters (`err1_n`, `err1_isfirst*`, `ths*`, `thd*`) are unchanged.
- **Bit-1 emission:** `error_code1 = (err1_result || err1_result_TD)` on accepted records,
  `0` on rejected records. `err1_result_TD` does **not** set `err1_result_prev`.
- **Device parameters:** Controlled `Replay` sweeps confirmed the vendor library ignores
  runtime modifications to `dev['err1_*']` and `dev['contact_*']` (compiled-in constants matching defaults).

### 3. Part A — Temporary-break detector (`err1_result_TD`) intermediate-stage models

| Stage | Recovered Rule | Verification on 6 Pub-Audit Runs (6,235 active records) |
|---|---|---|
| Activation gate | `idx >= 864 && 36 consecutive accu_seq && t1m[0] > 0 && (t1m[179]-t1m[0]) <= 11400 && all(diff(t1m) != 0)`. If false, TD skipped and `err1_result_TD = 0` (`past_range` unchanged). | **0** FP / **0** FN across >25,000 records |
| `m1` (`t1_max`) | Strict local maxima `i` in `1..177`: `inA[i] > inA[i-1] && inA[i] > inA[i+1]`. If `< 2`, stop (`m2 = 0`, `resTD = (sumTD >= 2 \|\| anyTD != 0)`). | Verified |
| `m2` (`t2_max`) | If `t1_max[0] <= 2`, `sh = t1_max`; else `sh[k] = argmax(inA[p-2..p+2])`. Let `w = floor(mean(SG) / 10.0)`, `thr2 = 0.02 * mean(SG)`. Keep `sh[0]`; drop `sh[k]` if `sh[k] == sh[k-1]` or (`sh[k] - sh[k-1] <= w && \|inA[sh[k]] - inA[sh[k-1]]\| < thr2`). | **0 / 6,235** mismatches |
| `m3` (`t3_max`) | `thr3 = 0.002 * mean(SG)`. Keep `p` in `t2_max` iff `p < 6 \|\| p > 174 \|\| any(\|inA[j]-inA[j-1]\| >= thr3 for j in p-5..p+5)`. | **0 / 6,235** mismatches |
| `t1` (`t1_trio`) | Adjacent peak pairs `(p1, v, p2)` with `v = argmin(inA[p1..p2])`. | **0 / 6,235** mismatches |
| `t2` (`t2_trio`) | Keep trios with `max(inA[p1]-inA[v], inA[p2]-inA[v]) >= thr2`. | **0 / 6,235** mismatches |
| `t3` (`t3_trio`) | Merges consecutive `L` (`d2 < thr2`) + `R` (`d1 < thr2`) trios when vertical separation is within `thr2` (exact valley choice & boundary under refinement; see below). | Open — see Remaining TD Discrepancies |
| `t6` (`t6_trio`) | Drops trios with `v == p1`; extends adjacent shared-peak trio (neighbor extension under refinement; see below). | **0** new count mismatches; neighbor extension open |
| `t7` & `t8` | `t8 == t7`. Drops `v == p2` or `(x + y - x*y) / (1 - x*y) < 0.10968708067307` on either side (`x = dt_small/(dt1+dt2)`, `y = d_small/d_large`). | **0** mismatches on `8/126` & `8/134`; `9/41 r=1692` high-count exception open |
| `t9` (`t9_trio`) | Keep trios with `t1m[p2] - t1m[p1] <= 1201` seconds (exact on synthetic & `8/134 r=1001`). | Exact threshold confirmed; depends on `t3`/`t6`/`t7` |
| `t10` (`t10_trio`) | Merges adjacent shared-peak one-sided (`L` or `R`) trios within `<= 1201s`, then keeps `min(d1, d2) >= 0.2 * slope100` (exact to 8 digits). | Weak-trio merge rule under refinement |
| `cnt` | `n - count_rising_edges(c)`, where `c[i] = (inA[T[i].v] > inA[T[i+1].v]) && (t1m[T[i+1].p2] - t1m[T[i].p1] <= 1201)`. | **31 / 31** on synthetic 2..6-trio chains |
| Latch / `resTD` | `cnt >= 5` -> `tb=0, cond=(0,1), anyTD=1`; else if `sum(past_range)==36` -> `tb=0, cond=(0,0)`; else if `cnt==4` -> `tb=1, cond=(prev_tb==0?1:0, 0), sumTD+=cond[0]`; else if `1<=cnt<=3 && prev_tb==1` -> `tb=1, cond=(0,0)`; else `tb=0, cond=(0,0)`. Shift `past_range[36]` left by 1, set `[35]=tb`. `resTD = (sumTD >= 2 \|\| anyTD != 0)`. | Verified on synthetic & targeted real records |

### 4. Checkpoint TD mismatch baseline (`err1_noise_probe.py --td`, 6,235 active records)

| Run | Active | `m2..t2` | `t3` | `t6` | `t7`/`t8` | `t9` | `t10` | `cnt` | `resTD` |
|---|---|---|---|---|---|---|---|---|---|
| `101/193` | 773 | 0 | 8 (`r=4063`) | 8 | 106 (`r=941`) | 79 (`r=1156`) | 109 (`r=932`) | 112 | 18 (`r=1175`) |
| `7/131` | 708 | 0 | 0 | 0 | 9 (`r=1952`) | 5 (`r=1952`) | 36 (`r=1184`) | 35 | 0 |
| `8/126` | 1657 | 0 | 0 | 0 | 0 | 0 | 41 (`r=4052`) | 41 | 0 |
| `8/127` | 2239 | 0 | 46 (`r=1475`) | 26 | 245 (`r=934`) | 365 (`r=863`) | 218 (`r=909`) | 216 | 0 |
| `8/134` | 526 | 0 | 0 | 0 | 0 | 14 (`r=1628`) | 32 (`r=1124`) | 20 | 0 |
| `9/41` | 332 | 0 | 6 (`r=2175`) | 6 | 8 (`r=1692`) | 6 (`r=2175`) | 50 (`r=1245`) | 50 | 1 (`r=2169`) |

### 5. Remaining TD discrepancies to resolve (next investigation steps)

1. **`t3` (`L + R` merge gate & valley choice):**
   - Synthetic and `9/41 r=886` probes confirmed merging depends on vertical offset around `thr2`
     (not peak gap — `gap=100` still merged when flat, whereas `delta=0.05` on `r=886` stopped merging).
   - Need to pin down the exact comparison (`|inA[vR] - inA[vL]|` vs `|inA[p1R] - inA[p2L]|` vs
     `max(inA[p2L..p1R]) - min(inA[vL], inA[vR])`) and exact merged valley index (e.g., `101/193 r=941`,
     where picking `argmin` caused `t7` to drop the merged trio whereas vendor kept it through `t7` and dropped it at `t9`).
2. **`t6` neighbor extension when dropping `v == p1`:**
   - Count matches 0/6,235, but `7/131 r=1952` (`(4,6,11) + (11,11,89)` -> `(4,6,89)` dropped by `t7`) and
     `101/193 r=1156` (`(136,136,149) + (149,150,169)` -> `(136,150,169)` dropped by `t9`) show `t6`
     rewrites the adjacent shared-peak trio's endpoint when removing a `v == p1` trio. Need exact
     left-vs-right precedence and whether `t7` (`v == p2`) has a symmetric rewrite.
3. **`t7` high-count exception (`9/41 r=1692`):**
   - On `9/41 r=1692`, `(94, 104, 105)` has `C = 0.10309 < 0.109687` yet survives `t7` (`t6=9 -> t7=9`)
     even when `inA[94]` is raised to `20.0` (`C = 0.091`); raising `SG` from `4.7` (`t6=9`) to `5.0`
     (`t6=8`) or flattening peaks before `94` (`t6=4`) or after `105` (`t6=6`) immediately makes `t7`
     drop it (`t6 - t7 = 1`). Investigate why `t6 = 9` skipped/altered dropping `t2[6]`.
4. **`t10` weak-trio merge before `0.2 * slope100` check:**
   - Confirmed on `8/126 r=4052` (`(103,109,111) + (111,114,119) -> (103,109,119)`, raising `t10` from 4 to 5),
     `7/131 r=1184` (`(55,59,61) + (61,64,69) -> (55,59,69)` and `(69,70,74) + (74,79,80) -> (69,70,80)`,
     lowering `t10` from 3 to 2), and `101/193 r=933` (`(159,160,164) + (164,166,169) -> (159,160,169)`).
   - Need to pin down exact merge conditions, chaining/direction, and valley selection across all 6 runs
     until every TD field (`m2..resTD`) reaches 0/6,235 mismatches.

## State

| Field | Offset |
|---|---|
| `err1_th_sse_d_mean1/2`, `err1_th_sse_d_mean`, `err1_th_diff1/2`, `err1_th_diff` | 19448–19495 |
| `err1_n`, `err1_isfirst0..2` | 19496–19500 |
| `err1_prev_last_1min_curr` | 19504 |
| `err1_is_contact_bad1h[100]` | 19512 |
| `err1_i_sse_d_mean4h[100]` | 19616 |
| `err1_current_avg_diff_prev[100]` | 20416 |
| `err1_SG_1min[180]`, `err1_time_1min[180]`, `err1_inA_1min[180]` | 21216, 22656, 23376 |
| `err1_result_prev` | 24816 |
| `err1_TD_temporary_break_flag_past_range[36]`, `err1_sum_result_condition_TD`, `err1_any_result_condition_TD` | 24817–24856 |

Debug (989–1112): `err1_i_sse_d_mean`, the thresholds, `err1_is_contact_bad`,
`err1_current_avg_diff`, `err1_length_t*_max/trio`, `err1_result_TD`,
`err1_result_condition_TD[2]`, `err1_TD_*`.

## Implementation and tests (pending TD completion)

- Add `CareSensAirError1.kt` (task 00 C), and import the fields listed above (`CareSensAirCalibrationState.VERSION` 7 -> 8).
- Expose `noiseBreak` (`err1_random_noise_temp_break`) to `CareSensAirDelayFlag.update(...)` and `dataType` (`DATA_TYPE_LOW_SIGNAL = 4`).
- Add bit 1 (`ERROR_NOISE = 1`) to `modelledErrors` (`CareSensAirReferenceFixtureTest.kt`), `CareSensAirOpenCalibrationShadow.kt`, and `MODELLED` (`differential.py`).
- Add `CareSensAirError1Test.kt` and noisy / holdout fixture(s).
