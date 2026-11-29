# CareSens Air: open calibration engine

`Common/src/main/java/tk/glucodata/drivers/caresens/calibration/` is an open
reimplementation of the glucose calculation that CareSens Air sensors
otherwise get from i-SENS' `air1_opcal4_algorithm` in `libCALCULATION.so`.
The Bluetooth driver (`AirGattCallback`, `air/java.cpp`) uses the vendor
library for app readings. Debug builds compare against the open engine.

## Status

| Part | Status |
|---|---|
| ADC to current, spike limiter, 90-sample robust loess, minute averaging | reproduced |
| Lot offset, drift correction (first ~6 days), temperature compensation | reproduced |
| Sensitivity-loss compensation after day 7 (high-pass, 4-day reference, diabetes level) | reproduced |
| Early-wear rescale (first 1.5 days), Kalman filter, warm-up blend, restarts | reproduced |
| History smoothing (the six values the app writes back), trend | reproduced |
| Contact rejection (data type 2), parameter error 64, timing error 32 | reproduced |
| Error 1 (noise), temporary break (TD), and noise break | reproduced (`CareSensAirError1.kt`: ordinary noise with adaptive thresholds, 180-minute TD detector, latch, and `err1_random_noise_temp_break`) |
| Error 2 (sustained high signal) and rapid-rise delay flag | reproduced (`CareSensAirError2.kt`: `condi[0..1]`, foretime cummax, latch, and `err2_delay_flag` type-4 input) |
| Error 4 (signal lost) | absolute and relative current loss and their shared latch reproduced; conditions 2–4 remain open |
| Error 16 (sensitivity loss), conditions and latch | reproduced for empty calibration lists, including revised current |
| Taking over a running sensor from the vendor library's state block | reproduced in both mixed takeover sweeps, including dropouts, error 1, and error 2 |
| Error checks 8, 128 | **not reproduced**; the engine never raises them (neither emitted in any tested scenario) |
| Low-signal flag (data type 4) | delay-flag (`D0`–`D4`, rapid-drop gate), `err1_random_noise_temp_break`, `err2_delay_flag`, 7-record trend suppression (`err_delay_arr`), and `[0.5, 50.0]` nA reference/init-current filter reproduced |
| Recovery after clock-gap filling (consecutive sequence, 480–1379 s) | autonomous synthesis, final sequence and measured-record continuation verified |
| Fingerstick calibration | not part of the engine; JugglucoNG never passes a calibration list |

"Reproduced" means equal to the vendor output to floating-point rounding
(about 1e-12 mg/dL), not "close". The vendor library stays in use until the
error checks are reproduced and the engine has run against real sensors.

The vendor withholds readings while any error is active, sometimes until the
end of the sensor. Error 16 occurs in four committed fixtures. The open engine
reports the bit in its result so that offline checks can measure publication
eligibility. The app still publishes from the vendor result.

### Detector behavior and remaining checks

Found with `tools/caresens-oracle` (triggers, state perturbation, bisection).
The details, rejected hypotheses and scripts are in
`docs/caresens-air-handoff/` (`findings.md`, one task per open item) and
`tools/caresens-oracle/research/`; they are not needed to run the engine.

- Error bits are evaluated per record. Ordinary error 1 and errors 2 and
  4 use consecutive latches. Error 1 also has a cumulative TD latch.
  Errors 16 and 32 stay set to the end (rejection can still emit bit 32).
  The [device-parameter survey](caresens-air-handoff/device-parameters.md)
  found no changes in the six exercised bits. Bits 8 and 128 never fired in
  the survey.
- **Error 16** (sensitivity, from day 6): two 12-tap
  filters over the last 12 accepted, consecutive records with weights
  .19204, .16522, .11845, .07161, .03473, .01187, .00419, .01187, .03473,
  .07161, .11845, .16522 (newest first): over rounded glucose ("plasma"), and
  over the noise-revised current × 100 / slope100 ("ISF"), both rounded.
  Three conditions fire without calibrations in the recorded tests. The
  engine shares the rounded-glucose history and diabetes profile with the
  delay tests. Revised current and error 16 use the pre-record profile.
  The delay tests use the updated profile. See the
  [Task 01 evidence](caresens-air-handoff/error-16-evidence.md).
- **Error 2** (sustained high signal, [Task 03](caresens-air-handoff/tasks/03-error-2.md))
  combines two conditions and a rapid-rise delay flag: condition 0 (`seq >= 289`,
  `acceptedCount >= 20`, 11 consecutive accepted sequences, foretime entry at
  `accu_seq <= seq - 20`, all 12 recent 5-minute currents `>= 2 * foretimeCummax`
  at `1e-10` rounding, all 12 rounded glucoses `>= 800`, and 12-record CV% `< 10`),
  condition 1 (`acceptedCount >= 6`, 5 consecutive accepted sequences, 6-record
  window currents `>= 10 * slope100 + 2` and rounded glucoses `>= 1400`), and a
  consecutive latch that carries while in the active condition-0 window. Its
  575-record `err2_delay_*` sub-system (`acceptedCount >= 576`, `>= 288`
  unflagged history slots) sets `err2_delay_flag`, feeding data type 4 and trend
  withholding.
- **Error 1** (noise) combines two sub-detectors from [Task 02](caresens-air-handoff/tasks/02-error-1.md):
  an ordinary noise detector (`seq >= 24`, piecewise-linear 10 s SSE with
  adaptive thresholds over 48 qualifying records, plus a 24-record severe-noise branch excluding
  contact-bad drops) whose consecutive latch clears on sequence gaps, and a 180-minute
  temporary-break (TD) trio detector (`acceptedCount >= 864`) with a 36-record latch.
  Its short-window random-noise temporary break (`all(sse4h[-4:] >= 2.0)`) feeds data
  type 4 and the 7-record trend-withholding FIFO.
- **Errors 8 and 128**: no input found that emits either bit. The engine
  runs the revised-current stage as an input to error 16. This stage was
  verified against 2.37 million accepted vendor records before integration.

## How it was verified

The reference is the arm64 `libCALCULATION.so` the app ships
(sha256 `0bc4e28b…02d4cf`), run in-process on an arm64 Mac by
`tools/caresens-oracle`. It is supplied locally and never committed.

- **Fixtures** (`Common/src/test/resources/caresens`): vendor outputs
  for 34 scenarios with regenerated inputs, including four 15-day wears (both lot types,
  varying temperature, sensitivity loss), sustained lows and highs, fast
  swings, temperature steps, gaps with clock jitter, contact spikes, a clock
  jump, start in the middle of a wear, warm-up, invalid factory values, signal
  dropouts, error-1 noise break and temporary-break episodes, error-2
  `high3`/`sat` plateaus and a `slope100 = 5.2` holdout with `err2_delay_flag`,
  and a separate holdout set with other seeds and factory values that was not used
  while writing the engine (it found two of the rules below). The unit test
  checks glucose, trend, history, factory glucose, sequence, rejections and
  the reproduced error bits on every record, and that state survives a
  save/restore anywhere and can be taken over from the vendor's state block.
  Error 4 has a fixture covering takeover and restart before the relative
  loss trigger and during the latch, error 1 has fixtures covering
  `err1_random_noise_temp_break`, TD episodes, restart, and takeover, and
  error 2 has fixtures covering onset, `err2_delay_flag`, recovery latch,
  restart, and vendor-state takeover (`vendor-err2`).
  Format 5 adds the relative loss history
  to the revised-current and error-16 histories added in format 4.
  Format 6 persists the fill sequence offset and unresolved-fill flag.
  Format 7 adds the accepted input used for the next fill.
  Format 8 persists the error-1 buffers, adaptive thresholds, and TD state.
  Format 9 persists the error-2 foretime cummax, latch, and 575-record
  `err2_delay_*` histories.
  Formats 2–8 remain readable and initialize newly added state to defaults.
- **Randomised sweep** (`tools/caresens-oracle/differential.py`): random factory
  values over the whole accepted range, noise, glucose shapes, temperature
  modes, gaps, jitter, clock jumps, spikes, sensitivity loss and start
  sequence and signal dropouts. Latest sweeps with Task 02 integrated (`MODELLED = 1 | 4 | 16 | 32 | 64`):
  - **Fresh runs**, seeds 101 and 202 (300 runs each, 1,099,980 inputs): **0 of 600 differ** (including seed 202 run 16, record 484), **0** usable records not claimed exact, **0** raw bit-1 mismatches (906 vendor bit-1 outputs).
  - **Runs taking over vendor state** at a random record, seeds 7 and 8 (150 runs each, 329,550 inputs): **0 of 300 differ**, **0** usable records not claimed exact, **0** raw bit-1 mismatches (2,736 vendor bit-1 outputs).
  - **Independent holdout sweeps**, fresh seed 303 (100 runs, 168,220 inputs) and takeover seed 9 (50 runs, 50,171 inputs): **0 of 150 differ**, **0** usable records not claimed exact, **0** raw bit-1 mismatches (63 vendor bit-1 outputs).
  - **Clock-gap recovery** synthesizes the internal records and measures
    the resulting calibration against the vendor without importing its
    state (`--clock-fill-sweep --runs 100 --seed 101`: **0 of 100 differ**,
    2,323 vendor bit-1 outputs, **0** raw bit-1 mismatches in both autonomous
    and `--recover-after-fill` modes). See the [Task 08 fixtures and sweeps](caresens-air-handoff/tasks/08-record-filling.md).

  Two rules were found this way after the fixtures passed: the diabetes level
  thresholds and the unit of the timing-error window.

  The updated [task 00 sweep](caresens-air-handoff/tasks/00-shared-infrastructure.md)
  reports all eight bits and vendor-withheld, engine-publication-eligible
  inputs, including those withheld by bit 16. Bits 1, 4, 16, 32 and 64 affect
  the default bit verdict. Inexact
  records remain in the bit and publication counts, but are excluded from
  exact numerical checks. On multi-output calls, the sweep compares the
  measured output and continues through later inputs. Vendor-checkpoint
  recovery is also available for comparison.
  The sweep scores bit 4 except during vendor latch episodes attributable
  to unimplemented conditions 2–4. The raw bit-4 comparison and the
  publication gate include those episodes. The
  [combined acceptance audit](caresens-air-handoff/acceptance-audit.md)
  reports both directions of publication eligibility.
  All 29,744 vendor bit-16 outputs and all 3,705 vendor bit-1 outputs in the
  standard 1,050-run sweep matched, with zero publication-eligible
  engine outputs on those records. The
  [detector replay](caresens-air-handoff/error-16-evidence.md#calibration-engine-integration)
  also verifies condition bits and targeted vendor-state takeover.
  The [publication audit](caresens-air-handoff/publication-audit.md)
  records **0 remaining publication discrepancies** across all 1,050 runs
  after Task 04 (5,275 bit-4 gaps) and Task 02 (1,341 bit-1 gaps).
- **Intermediates**: the harness compares minute currents, corrected current,
  factory glucose, rescaled glucose, history and trend separately, so a
  difference points at the stage that causes it.

Remaining known differences: the sample current (step 1) agrees with the
reference to a few units in the last place (±4 ulp over 13 500 samples), not
bit for bit; the operation order the vendor uses was not found. Identical ADC
values still give identical currents, so the spike limiter's equality tests
agree; a decision exactly on its threshold (to 1e-15) could go either way. None
was seen in the last 900 runs. When taking over vendor state, the previous
record's samples are recomputed from the ADC values the state keeps, because
mixing the two roundings did flip the limiter once.

### Real-sensor check

Debug builds call `CareSensAirOpenCalibrationShadow` after each vendor call.
The engine imports the pre-record vendor state and compares the newest
measured output, including when the vendor returned multiple outputs.
It logs output count, raw masks, publication, numerical values and history
differences under `CareSensAirOpen`, with a summary every 288 calls.
Full-wear logs and autonomous replay of captured sensor records are still
needed. [Combined acceptance audit](caresens-air-handoff/acceptance-audit.md)

## Provenance and licence

The engine was derived by black-box testing of the vendor library through the
interface the app already uses, declared in `air/air.hpp` (inherited from
upstream Juggluco): its inputs, outputs, the 1 579-byte debug record and the
117 312-byte state record. Inputs and states were set, perturbed and compared
against the outputs and intermediates; constants were measured, not copied.

- No disassembly or decompilation was used for this engine. An earlier review
  produced a disassembly listing; only its function names and instruction
  counts were looked at before it was deleted. A decompiler run was blocked
  before it started, and the download was deleted.
- No code or tables were taken from the vendor library or from
  OpenCareSens-air (GPL-2.0, and itself based on decompiled code). That
  project's temperature formula had been read during the earlier review; the
  engine's temperature compensation was measured independently and differs
  from it.
- The fixtures contain vendor outputs for synthetic inputs, as test vectors.
- The code is GPL-3.0-or-later like the rest of the app.

Black-box study of a program's behaviour to learn its underlying ideas is
what EU Directive 2009/24/EC art. 5(3) permits, and functional rules and
constants are not protected expression. This is a description of what was
done, not legal advice; whether to ship it is the maintainer's decision.

## Algorithm

All currents in nA, glucose in mg/dL. `seq` is the transmitter's sequence
number (one record per 5 minutes), `t` its time in seconds.

1. **Current.** `(adc × vref / 40950 − eapp) × 100` for each of the 30 samples
   (10 s apart). Lot type 2 if `eapp < 0.075`. Factory values outside
   slope100 2.5–8.1, vref 1.4–1.6, eapp 0.0385–0.11295 give error 64.
2. **Contact rejection**, once the number of accepted records reaches the
   first sequence number of 6 or more: the record is dropped (data type 2) if its
   maximum is in the first two samples, exceeds 1.2× the mean of the others,
   the standard deviation of all 30 is 1.5× that without the maximum and its
   larger neighbour, and less than 1.1× that without the minimum.
3. **Spike limiter** (only for the next sequence number): each sample is
   compared with the median of itself and the five before (raw, or cleaned
   when four of the last six were limited). Scale 1.486 × MAD, or
   1.253314 × mean absolute deviation when MAD is 0. A sample more than
   1.5 scale from the median becomes the previous cleaned sample ± scale; after
   five identical samples it must also differ by more than 0.0036.
4. **Smoothing.** From the third record, linear loess over the last 90 samples
   (tricube on the 87 nearest, three fits with bisquare weights at 6 × median
   residual), when they span less than 898 s. Then per minute: moving median
   over [i−3, i+2], a (−1, 4, 7, 8, 7, 4, −1)/28 kernel continuing the
   previous record's last three medians (if it ended less than 18 s before),
   and the mean without minimum and maximum. The record's current is the
   trimmed mean of its five minutes, minus 0.7 (lot 1) or 0.243 (lot 2).
5. **Sensitivity loss.** A high-pass `y = 0.99891 (x − x₋₁) + 0.99782 y₋₁`
   from seq 24 (starting from the mean of seq 5–24, counting only records with
   `0.5 <= corrected <= 50.0` nA). Reference: mean current over seq 865–2016
   within the same `0.5 <= corrected <= 50.0` nA band. At seq 2017 a level is
   set from the glucose of that window (more than 288 values within 40–600): 6
   if over 5 % below 70 or CV over 36 %; 5 or 4 if over 60 or 30 % above 180; 3
   if at least 15 % above 180 or CV over 30 %; 1 if under 5 % above 180 and CV
   at most 20 %; else 2. Factor 1.0, 0.95, 0.85, 0.80, 0.75 for levels 1–5;
   none for 6. While the low-passed current is below factor × reference, it is
   raised by `min(1, (seq − 2016)/288) × (factor × reference − low-passed)`.
6. **Drift** below seq 1829: divide by
   `min(1, 0.92319967 + 4.76441685e-5 s + 5.39473347e-9 s² − 4.63640418e-12 s³)`.
7. **Factory glucose** `current × 100 / slope100 / r` with
   `r = clamp(0.0328 T̄ − 0.118, 0.882, 1.134)`, T̄ the mean of the temperatures
   of the last four sequence numbers (missing ones left out).
8. **Early-wear rescale** below 180: `+ 30 (1 − g/180)(1 − g/385)`, full to
   seq 288, fading to 0 at 432.
9. **Kalman filter** `x = A x + K (z − (A x)₀)` with
   A = [[e^−½, 1−e^−½, 0], [0, 1, 1], [0, 0, 1]], K = (0.6729, 1.761, 0.1279);
   output `w x₁ + (1 − w) z`, w = (n−1)/24 since the last restart. Restarts on
   the first record, seq < 10, a gap over 1500 s (1080 s after a rejected
   record), or a rate over 5 mg/dL/min unless the previous three rates average
   over 1 in the same direction; after such a jump it stays restarted until
   six records in a row change by at most 3 mg/dL/min.
10. **History.** The last ten values; when consecutive times are all under
    600 s apart, the six behind the newest are smoothed with
    (−1.6, 2.7, 6.6, 5.6, 5.4, 3.9, −1.6)/21 (newest repeated at the end).
11. **Trend** `(h₉ − h₃) / minutes`, none if they are over 35 minutes apart,
    any interval is at most 180 s, a value is outside 40–500, or any of the
    newest 7 accepted records (`err_delay_arr`) had data type 4. If the
    magnitude exceeds 1 mg/dL/min but the last step goes the other
    way, the last step's rate if the step before also did, else 0.
12. **Low-signal flag (data type 4).** `err4_delay_flag || err2_delay_flag || noiseBreak`, where
    `err4_delay_flag` evaluates D0–D4 across three phases (`seq < 865`;
    `seq >= 865` with `seq < 2017 || b7 < 4`; `seq >= 2017 && b7 >= 4`, using
    pre-D updated `diabetes_before_7days_flag`) gated from `seq >= 865` by a
    2-hour rapid-drop check (`>= 40` mg/dL ending `< 100` when `>= 21` prior
    records lie within 23 sequence steps, else `D3` with single-step drop
    `> 50` mg/dL, bypassed when `idx == 0` or the previous record was flagged).
13. **Error 4**, signal lost: over the last four accepted records with
    consecutive sequence numbers, the highest raw 10 s current is below
    0.5 nA and below 0.1 × slope100 (before seq 865), or below 0.7 nA and
    0.2 × slope100 (from seq 865). It stays set while the following records
    are accepted and consecutive; a rejected record or a missed sequence
    number clears it (errors 1 and 2 behave the same; error 16 and 32 stay).
    Condition 1 checks relative loss from sequence 865 using ordinary
    five-minute currents within five sequence steps, at least two first
    differences ≤ −1 nA and the cumulative minimum at or before
    `seq - 24`. It shares the same latch.
    See [Task 04](caresens-air-handoff/tasks/04-error-4-conditions.md) for
    the remaining conditions and the black-box evidence.
14. **Timing error 32**, latched: an interruption (consecutive sequence, time
    step ≥ 23 min) four times within 864 records, ≥ 60 min twice, or ≥ 10 h
    once. The window counts accepted records (the record's index + 1, also
    for a rejected record), not sequence numbers.
15. **Error 1** (noise & temporary break): on accepted records, rolls three
    180-minute 1-minute buffers (`time`, `inA`, `SG`) by 5 samples. From
    `seq >= 24`, Part B computes 30-sample piecewise-linear SSE against the
    minute currents, `contactBad`, 288-record adaptive thresholds,
    `err1_random_noise_temp_break` (`all(sse4h[-4:] >= 2.0)`, feeding data
    type 4), and ordinary noise (`BranchA || BranchB`, latched on consecutive
    records and cleared on gaps). From `acceptedCount >= 864` with 36
    consecutive accepted sequences and valid timestamps (`span <= 11400` s),
    Part A (`TD`) detects peak-valley-peak temporary breaks across stages
    `m1`–`m3` and `t1`–`t10`, counts non-overlapping episodes, and latches on
    two 4-trio episodes or one ≥ 5-trio episode. See
    [Task 02](caresens-air-handoff/tasks/02-error-1.md).
16. **Error 2** (sustained high signal & rapid-rise delay flag): on accepted
    records, tracks 100-record `accu_seq` and `err2_cummax_foretime`, 12-record
    5-minute currents, and 575-record `err2_delay_*` histories. Condition 0
    (`seq >= 289`, `acceptedCount >= 20`, 11 consecutive accepted sequences,
    foretime entry at `accu_seq <= seq - 20`) requires all 12 recent currents
    `>= 2 * foretimeCummax` (`1e-10` rounded), all 12 rounded glucoses
    `>= 800`, and 12-record CV% `< 10`. Condition 1 (`acceptedCount >= 6`,
    5 consecutive accepted sequences) requires all recent currents in the
    6-record window with `seq - accu_seq <= 5` to be `>= 10 * slope100 + 2`
    and rounded glucoses `>= 1400`. The latch carries across consecutive
    accepted records while in the active condition-0 window. From
    `acceptedCount >= 576` with `>= 288` unflagged slots in `[0..563]`,
    `err2_delay_flag` triggers on 5%–95% trimmed-mean `roc`/`slope`/`glucose`
    thresholds with `slope >= 0` hysteresis and feeds data type 4 and trend
    withholding. See [Task 03](caresens-air-handoff/tasks/03-error-2.md).

## Running the harness

```
CARESENS_REFERENCE_LIB=/path/to/arm64-v8a/libCALCULATION.so tools/caresens-oracle/make_fixtures.py
CARESENS_REFERENCE_LIB=... tools/caresens-oracle/differential.py --runs 200
CARESENS_REFERENCE_LIB=... tools/caresens-oracle/differential.py --runs 100 --import-state
```

The experiment scripts behind the findings are in
`tools/caresens-oracle/research/` (see its README for setup and datasets).

The library is the one `scripts/restore-build-inputs.sh` places in
`Common/src/main/jniLibs/arm64-v8a/`. The loader needs an arm64 host
(Apple silicon or arm64 Linux), Python 3 with numpy, a C compiler, and for
`differential.py` kotlinc and a JDK.
