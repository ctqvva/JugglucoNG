# Raw low-signal delay and data type 4

### 1. Sensitivity-reference and initial-value current filter

- Contrary to the earlier `e277.py` hypothesis (which correlated with pairs of
  `data_type == 4` records on a dropout trace), controlled state and input
  perturbations (`err4_delay_probe.py --perturbations`) proved that both
  `sum_curr_for_mdc` / `sum_curr_cnt_for_mdc` (`seq 865..2016`) and
  `sum_curr_for_init_value` / `sum_curr_cnt_for_init_value` (`seq 5..24`) are
  **independent** of `data_type == 4`, `err4_delay_flag`, `slope100`, and
  `lot_type`.
- Both accumulators include a record if and only if:
  `0.5 <= corrected_re_current <= 50.0` (nA).

### 2. Wear phases and `diabetes_before_7days_flag` (`b7`)

- `b7` (vendor state offset `10914`) is updated **before** `D0`–`D4` on every
  accepted record using the 12-tap FIR rounded-glucose filter (`err16_CGM_plasma`,
  independent of `err128` revised current) and the day-7 level when `seq >= 2017`
  and `diabetesCount > 288`.
- The three delay-test phases are:
  - **Phase 1 (`seq < 865`):** `D0`, `D3` active.
  - **Phase 2 (`seq >= 865 && !(seq >= 2017 && b7 >= 4)`):** `D0`, `D1`, `D2`, `D3` active.
  - **Phase 3 (`seq >= 2017 && b7 >= 4`):** `D3`, `D4` active.
- This resolves the late-start phase mystery (`e284.py`): after `seq = 2017`,
  runs with `b7 < 4` (including `b7 = 0` when day 3–7 had `<= 288` samples and
  the early accumulator has not yet tripped to `6`, or day-7 level `1..3`)
  remain in Phase 2 instead of switching to Phase 3.

### 3. Delay tests `D0`–`D4`

Let `rawmax = max(tran_inA[0..29])`, `prev_rawmax` = previous accepted record's
`rawmax`, `consecutive = (count > 0 && accu_seq[-1] == seq - 1)`,
`rR = roundAwayFromZero(result_glucose)`, and `t5 = tran_inA_5min` (trimmed
mean of the 5 minute currents before lot-offset subtraction):

| Test | Exact rule | Active phase |
|---|---|---|
| D0 | `consecutive && max(rawmax, prev_rawmax) < 1.1` | Phase 1, Phase 2 (`!phase3`) |
| D1 | `rR < 40 && rawmax < 1.5` | Phase 2 |
| D2 | `rR < 40 && rawmax < 3.0 && rawmax * 100.0 / slope100 < 60.0` | Phase 2 |
| D3 | `rR < 20 || t5 < 0.4` | Phase 1, Phase 2, Phase 3 (all) |
| D4 | `rR < 30 || (rawmax < 0.8 && rawmax * 100.0 / slope100 < 20.0)` | Phase 3 |

### 4. `err4_delay_condi` → `err4_delay_flag` rapid-drop gate

`err4_delay_flag` is **not** simply `any(D0..D4)` for `seq >= 865`:

- If `!any(D0..D4)`: `err4_delay_flag = 0`.
- Else if `seq < 865 || idx == 0 || prev_err4_delay_flag == 1`: `err4_delay_flag = 1`.
- Else (`seq >= 865`, `idx > 0`, `prev_err4_delay_flag == 0`): count prior accepted
  records `n_win` with `accu_seq > 0 && (seq - accu_seq) <= 23` (2-hour window):
  - If `n_win >= 21`: `err4_delay_flag = 1` iff some consecutive pair `(g[k-1], g[k])`
    in the `n_win` prior rounded glucoses followed by `rR` satisfies
    `g[k-1] - g[k] >= 40.0 && g[k] < 100.0`.
  - Else (`n_win < 21`): `err4_delay_flag = 1` iff `D3 == 1 && err_glu_arr[-1] - rR > 50.0`
    (no `< 100` ceiling).

### 5. `data_type == 4` and trend withholding (`err_delay_arr[7]`)

- `data_type == 4` iff raw low-signal delay, [rapid-rise delay](03-error-2.md), or noise break is set in the normal accepted pipeline.
- `err_delay_arr` (vendor offset `17132`, 7 bytes) is a 7-record FIFO of
  `data_type == 4` on accepted records, aligned with history slots `3..9`.
- `trend` is withheld (`100.0`) whenever any entry of `err_delay_arr[0..6]` is `1`.

## Evidence

The [archived delay probe](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/tools/caresens-oracle/research/err4_delay_probe.py)
verified the input rules and their effect on sensitivity compensation. The
frozen runner compares the low-signal flag and both other delay sources.
