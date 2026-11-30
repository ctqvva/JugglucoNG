# CareSens Air calibration

The Kotlin engine reconstructs the observed behavior of i-SENS'
`air1_opcal4_algorithm`. The Android driver publishes the vendor library's
measured result. Debug builds run the Kotlin engine on a copy of the
pre-call vendor state and log differences under `CareSensAirOpen`.

## Calculation architecture

`CareSensAirCalibration.process` validates factory parameters, maps raw to
final sequence, and checks contact before processing current. A measured
contact rejection can advance timing independently of the accepted history.
If a consecutive input arrives across a fillable clock gap, the engine
synthesizes up to three intermediate records, applies the accepted pipeline
to each, then returns the measured result. The native driver allocates room
for all four vendor outputs and selects the newest. [Clock-gap specification](caresens-air-handoff/tasks/08-record-filling.md)

The accepted pipeline converts ADC samples to current, limits spikes, smooths
and reduces to minute and five-minute currents. It applies sensitivity,
drift and temperature compensation, rescale and Kalman filtering. After
Kalman, error 4 takes its pre-rotation inputs, revised current reads the
previous glucose history and profile, and errors 1 and 2 evaluate the
record. The delay stage updates its profile and the shared trend FIFO.
Error 4 finishes with the raw low-signal flag. Error 16 receives revised
current and the saved pre-record profile. Glucose history and trend are
then produced, and the accepted sequence, time, and count advance.

| Behavior | Recovered specification |
|---|---|
| Noise, bit 1 | Ordinary noise, adaptive SSE thresholds, temporary breaks, and the independent noise-break flag. [Error 1](caresens-air-handoff/tasks/02-error-1.md) |
| Sustained high signal, bit 2 | Both onset conditions and the recovery latch. The separate rapid-rise flag starts on `(c0 \|\| c1) && c2` and can release on NaN in the oldest pre-rotation glucose slot. [Error 2](caresens-air-handoff/tasks/03-error-2.md) |
| Signal loss, bit 4 | Raw-current and four history-dependent conditions with a consecutive latch. Condition 4 reads the raw low-signal flag. [Error 4](caresens-air-handoff/tasks/04-error-4-conditions.md) |
| Sensitivity loss, bit 16 | The rounded 12-tap ISF filter, mode/minimum/mean trends, three observed trigger conditions and the permanent latch. [Error 16](caresens-air-handoff/error-16-evidence.md) |
| Timing, bit 32 | Permanent timing latch over windows indexed by accepted count. |
| Factory validation, bit 64 | Factory parameter bounds, evaluated before record processing. [Factory inputs and survey](caresens-air-handoff/device-parameters.md) |
| Data type 4 | Noise break, rapid rise and raw low signal are three independent inputs to the trend FIFO. [Delay rules](caresens-air-handoff/tasks/05-data-type-4.md) |
| Revised-current stage | Supplies the ISF filter, including on some type-0 records. [Current revision](caresens-air-handoff/tasks/07-error-128.md) |

[State format 11 and migration](caresens-air-handoff/state-format.md) describes
checkpoints, compatibility and vendor takeover.

## Algorithm

All currents in nA, glucose in mg/dL. `seq` is the transmitter's sequence
number (one record per 5 minutes), `t` its time in seconds.

1. **Current.** `(adc × vref / 40950 − eapp) × 100` for each of the 30 samples
   (10 s apart). Lot type 2 if `eapp < 0.075`. Factory values outside
   slope100 2.5–8.1, vref 1.4–1.6, eapp 0.0385–0.11295 give error 64.
2. **Contact rejection**, once the number of accepted records reaches the raw
   sequence at which the final sequence first reached 6: the record is dropped (data type 2) if its
   maximum is in the first two samples, exceeds 1.2× the mean of the others,
   the sample standard deviation of all 30 is strictly above 1.5× that
   without the maximum and its larger available neighbour, and strictly
   below 1.1× that without the minimum.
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
   set from the previous accepted glucose sampled on each input of that
   window (more than 288 values within 40–600): 6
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
   output `w x₁ + (1 − w) z`, w = min(1, (n−1)/24) since the last restart. Restarts on
   the first record, seq < 10, a gap over 1500 s (1080 s after a rejected
   record), or a rate over 5 mg/dL/min unless the previous three rates average
   over 1 in the same direction; after such a jump it stays restarted until
   six records in a row change by at most 3 mg/dL/min.
10. **History.** The last ten values; when adjacent times are all under
    600 s apart, the six behind the newest are smoothed with
    (−1.6, 2.7, 6.6, 5.6, 5.4, 3.9, −1.6)/21 (newest repeated at the end).
11. **Trend** `(h₉ − h₃) / minutes` from the 12th accepted record, with
    sentinel 100 if the window spans more than 35 minutes, any interval is
    at most 180 s, any glucose in the seven slots is outside 40–500, or any
    of the seven accepted records had data type 4 (`err_delay_arr`). If the
    magnitude exceeds 1 mg/dL/min but the last step has a different sign,
    use the last step's rate if the step before also has a different sign,
    otherwise return 0.
12. **Trend delay (data type 4).** `err4_delay_flag || err2_delay_flag || noiseBreak`, where
    `err4_delay_flag` evaluates D0–D4 across three phases (`seq < 865`;
    `seq >= 865` with `seq < 2017 || b7 < 4`; `seq >= 2017 && b7 >= 4`, using
    pre-D updated `diabetes_before_7days_flag`) gated from `seq >= 865` by a
    2-hour rapid-drop check (`>= 40` mg/dL ending `< 100` when `>= 21` prior
    records lie within 23 sequence steps, else `D3` with single-step drop
    `> 50` mg/dL, bypassed when `idx == 0` or the previous record was flagged).
13. **Error 4**, signal lost: over the last four accepted records with
    consecutive sequence numbers, the highest raw 10 s current is below
    0.5 nA and below 0.1 × slope100 (before seq 865), or below 0.7 nA and
    0.2 × slope100 (from seq 865). The latch carries on consecutive accepted
    records. Contact rejection clears the latch and raw-window count. A
    sequence gap prevents carry. Any new trigger can start a fresh latch.
    Condition 1 checks relative loss from sequence 865 using ordinary
    five-minute currents within five sequence steps, at least two first
    differences ≤ −1 nA and the cumulative minimum at or before
    `seq - 24`. Conditions 2–4 use older cumulative minima and recent
    current windows. Condition 4 also uses the rounded glucose sum and
    raw delay flags. [Task 04 rules and evidence](caresens-air-handoff/tasks/04-error-4-conditions.md)
14. **Timing error 32**, latched: an interruption (consecutive sequence, time
    step ≥ 23 min) four times within 864 records, ≥ 60 min twice, or ≥ 10 h
    once. The window uses the accepted-record count plus one as the input
    index, including when a measured input is rejected.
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

## Verification and release limits

The [frozen offline acceptance report](caresens-air-handoff/acceptance-audit.md)
defines the corpus, reference SHA-256, tolerances and pass criteria. The
[oracle guide](../tools/caresens-oracle/README.md) gives the runnable setup
and the dependencies behind each check. The suite includes fresh,
serialized restart, and vendor takeover regressions and continues through
clock fills. Results cover the observed outputs of the pinned ARM64 reference
on the specified corpus.

Sample current can differ by a few units in the last place. The importer
recomputes previous currents from the stored ADC values for a consistent
conversion path across takeover. The dropout regression also covers a
nonzero-MAD equality decision affected by a few units of rounding. [Takeover regression](caresens-air-handoff/tasks/09-takeover-during-dropouts.md)

Emitted bits 8 and 128 and error-16 conditions 3–6 were unobserved in the
established empty-calibration corpus. Fingerstick-list behavior, new binary
versions, alternate factory blocks and full physical wears require separate
evidence. Physical validation should include full-wear input capture, replay
against the vendor reference, and migration validation. The [managed collector
report](caresens-air-experimental.md) covers the production cutover and the
remaining physical test cases.

## Source provenance

The ABI comes from upstream Juggluco's `Common/src/main/cpp/air/air.hpp`.
The reconstruction used the declared input, output, debug and state records,
with synthetic inputs, controlled state changes and differential comparisons.
The Kotlin implementation uses measured rules and constants. Fixtures contain
vendor outputs and checkpoint data for synthetic inputs. The vendor binary
is supplied separately for optional host-side verification.

No disassembled or decompiled algorithm code or tables were incorporated. An
earlier review looked at function names and instruction counts in a listing
that was then deleted. A prior review also read the OpenCareSens-air
project's temperature formula. The implemented formula was derived and
checked independently against the reference. The Kotlin code is GPL-3.0-or-later
like the rest of the app.

The [black-box method](caresens-air-handoff/black-box-methodology.md) documents
how the rules were isolated. The complete research history, including rejected
models, is at [the accepted research archive](https://github.com/ctqvva/JugglucoNG/tree/34a35f29fe611ad95df63e95e45eefacbcc71ba9).
