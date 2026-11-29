# Task 08: recovery after clock-gap filling

Setup and conventions: `00-shared-infrastructure.md`. Background:
`../findings.md`, section "Record filling".

## Output geometry

An accepted transmitter input consecutive with the previous accepted raw
sequence can produce up to three inserted records. The last output
corresponds to the transmitter input.

| Transmitter time step (s) | Inserted records | Output times relative to current input (s) |
|---|---:|---|
| 480–779 | 1 | −300, 0 |
| 780–1079 | 2 | −600, −300, 0 |
| 1080–1379 | 3 | −900, −600, −300, 0 |

The first inserted record is 180–479 s after the last accepted input.
Steps of 479 and 1380 s, missing raw sequence numbers and contact
rejections produce no insertion in the controlled tests. A rejection
keeps the previous accepted input and sequence unchanged.

Every output within a call has the same `seq_number_original`. Its
`seq_number_final` is the raw input sequence plus the existing cumulative
offset plus the output slot. The inserted records carry data-type flag `0x01`,
which can overlap the low-signal flag to give type 5. The state increments
`cumul_sum` by the number inserted and `idx` by the number accepted.
`accu_seq` holds final sequences. The accepted fill trigger
(`seq_prev`, `time_prev`) and timing detector
(`err32_prev_seq`, `err32_prev_time`) track transmitter inputs. The contact
rejection marker `prev_contact_err_algo_seq` uses final sequence numbers.

## Effect on subsequent calibration

The probe flattens a filled call into consecutive ordinary inputs using
the vendor's emitted ADCs, temperatures, timestamps and final sequences.
The eleven controlled replays matched later measured-record glucose,
trend, error bits and the tested histories. The accepted count, recent
currents, Kalman and warmup, smoothing and rounded glucose, error-4
minima, revised-current history, error-16 latch and day-seven reference
accumulators all matched. Internal sample timestamps and raw transmitter
bookkeeping can differ from a flattened replay.

Changing only the interpolated ADCs to a linear bridge changes real
glucose and trend. A fill at raw sequence 865 left the reference-current
sum 0.103 nA different after 59 subsequent inputs. In seed 101 run 278,
adding a 600 s jump at input 23 yields an 895 s step. The linear bridge
changes subsequent real glucose by up to 8.65 mg/dL, trend by up to
0.400 mg/dL/min, and misses the vendor's bit-4 latch on 75 records
starting at input 26, raw sequence 1525. This makes the bridge unsuitable
for parity. Autonomous parity requires the
effective synthesized inputs and timing behavior, or an equivalent
calibration state transition.

The probe also puts a jump at input 2 of that run. Even with vendor ADCs,
the flattened replay differs by about 0.00049 mg/dL on later measured
readings. Use the full vendor checkpoint when measuring recovery from
jittered or overlapping sample times.

## Recovery in the open engine

The engine uses the final sequence for calibration, the accepted
histories and emitted results. It uses the raw transmitter sequence for
timing-error detection and the clock-gap trigger. The vendor-state
import restores the offset from `cumul_sum` at byte 88 and restores
history from the final-sequence fields. The first measured input after a
fill can use the imported state immediately, including in the debug
shadow that imports state before every input.

The engine tracks the inserted sequence offset without generating
interpolated readings. When it encounters a fill without a subsequent
vendor checkpoint, that input and all later values carry
`exact = false`. A fixed waiting period cannot restore cumulative
reference sums or latches. State format 6 persists the offset and
uncertainty, including across restart. Formats 2–5 initialize the new
fields to zero offset and no pending fill. A pre-format-6 checkpoint from
after a fill needs to be replaced with vendor state.

Trend is withheld when any of the six intervals in its seven-reading
window is at most 180 s. This matters at the lower filling boundaries of
480, 780 and 1080 s, when the first inserted interval is exactly 180 s.
The probe changes each timestamp interval independently and verifies
the inclusive boundary. The vendor remains the application's reading
source.

## Verification

- Development fixture `clock-fill-boundaries` covers two fills in the same
  wear at 480 and 1080 s. It exercises cumulative offsets of one and
  four, restart after both fills, and the short-interval trend gate.
- Development fixture `clock-fill-before-relative-loss` tests the 895 s
  gap near an error-4 trigger. Recovery matches 4,295 vendor bit-4 outputs.
- Independent `holdout-clock-fill-day-seven` uses different factory
  parameters, falling sensitivity, stepped temperature, and 811 and
  1345 s gaps spanning the day-seven transition.

The three fixtures compare 4,858 inputs after five filled calls. Two
40-run sweeps compare another 42,346 post-fill inputs after 54 filled
calls, including random mid-wear takeover. Across these runs, checkpoint
recovery matches the compared glucose, trend, history and modelled
error bits, including 2,290 vendor error-16 outputs. There are zero raw
bit-4 mismatches and zero vendor-withheld records passing the open
engine's publication gate in these comparisons. The autonomous run on
the three fixtures preserves final sequences and flags all 4,858
subsequent inputs as inexact.

## Reproduce

```sh
python3 tools/caresens-oracle/research/record_filling_probe.py
python3 tools/caresens-oracle/make_fixtures.py --fixture clock-fill-boundaries --fixture clock-fill-before-relative-loss --fixture holdout-clock-fill-day-seven
python3 tools/caresens-oracle/differential.py --fixture clock-fill-boundaries --fixture clock-fill-before-relative-loss --fixture holdout-clock-fill-day-seven --recover-after-fill
python3 tools/caresens-oracle/differential.py --clock-fill-sweep --seed 10808 --runs 40 --recover-after-fill
python3 tools/caresens-oracle/differential.py --clock-fill-sweep --seed 10809 --runs 40 --recover-after-fill --import-state
python3 -m unittest discover -s tools/caresens-oracle -p test_differential.py
```

The probe checks every integer step from 479 to 1380 s, then compares
flattened and approximate replays. It requires the pinned reference in
[Task 00](00-shared-infrastructure.md). The differential checks final
sequence and the inexact flag on multi-output inputs. It compares
subsequent measured inputs with the same bit exclusions as before.
Omit `--recover-after-fill` to see the autonomous comparison fail on
unresolved fill history.

## Existing interpolation research

The [autonomous fill probe](../../../tools/caresens-oracle/research/autonomous_fill_probe.py)
recovers a compact cubic from the four block responses. For each raw
input, samples more than two sample standard deviations from the
whole-record mean are replaced with that mean before obtaining the
10-sample block means. The three previous block means and first current
block mean then enter linearly.

Let `a,b,c` be the previous means, `d` the current mean, `L = gap − 200`,
and `u = sampleOffset + 50`, with offsets measured from the previous
record's end. The measured slope at the third support is
`(L * ((a − c) − 6.4 * (b − c)) + (69800/L) * (d − c)) / (440*L + 69800)`.
For `B = u²(3L − u)/(2L³)`, the interpolated ADC is
`c + (d − c)*B + slope*(u − L*B)`. The output adds 0.5, truncates
toward zero and keeps the low 16 bits.

A single first inserted record uses ten-second samples when its
interval is at least 300 s. For shorter intervals, its fractional
sample offsets divide the interval into 30 equal steps. When several
records are inserted, the first grid starts after
`max(0, firstInterval − 290)` and divides the remaining interval into
30 steps. Later grids use fixed ten-second steps. The stored timestamps
round to whole seconds. Temperature is linear in the inserted record's
end time, stored to hundredths of a degree.

The controlled basis fit spans every gap. An independent waveform
corpus matched all 1,944,000 synthesized integer ADCs, 64,800
temperatures and every stored sample timestamp that the state retains.

The historical probe scripts below remain useful for the original
measurements.

The [findings](../findings.md#record-filling) and `research/e89.py` through
`e104.py` cover the interpolant. The four input features are three
previous 10-sample means and the first current 10-sample mean. The
responses in `fillB.npy` reject natural, not-a-knot and clamped splines,
Lagrange cubics, PCHIP and Akima. The fit has a gap-dependent slope and
zero curvature at the right endpoint.
