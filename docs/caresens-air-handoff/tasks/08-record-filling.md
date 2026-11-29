# Task 08: recovery after clock-gap filling

**Complete through `f33d77632`.** Autonomous filling and subsequent
measured-record calibration have been verified without vendor-state
injection. The [combined acceptance audit](../acceptance-audit.md)
rechecked autonomous filling after Task 02 integration.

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

With a jump at input 2, a flattened replay using vendor ADCs still
differs by about 0.00049 mg/dL on later measured readings. This case
established that the sample timing must be reproduced independently.

## Recovery in the open engine

The engine inserts the reconstructed ADCs, temperatures and sample-time
grids before the measured input, advancing calibration, detector and
accepted-record histories through the usual path. Spike continuity uses
the compressed sample grid. Median blending uses the nominal record
start minus the previous end time. This distinction accounts for
differences in the first synthetic record near a 900 s gap.

The engine uses the final sequence for calibration, accepted histories
and results. The fill trigger and timing-error detector use raw
transmitter sequences. The actual input is contact-checked before
insertion. When filling takes the final sequence across the contact
check's startup threshold, the engine stores the raw sequence as the
threshold count. Only the newest measured result is returned.

Trend is withheld when any of the six intervals in its seven-reading
window is at most 180 s. This matters at the lower filling boundaries of
480, 780 and 1080 s, when the first inserted interval is exactly 180 s.
The probe changes each timestamp interval independently and verifies
the inclusive boundary. The vendor remains the application's reading
source.

## Legacy-checkpoint migration

State format 7 persists the three filtered block means and temperature
from the previous accepted input, along with the fill offset and
uncertainty flag. Formats 2–6 remain readable and lack those fill inputs.
If a clock jump requires filling before a new accepted record supplies
them, that output and the subsequent continuation are inexact.

Before relying on the open engine for an exact mid-wear handoff from
formats 2–6, import the authoritative vendor state at the handoff
boundary and persist the resulting format-7 checkpoint. The importer
reconstructs the fill inputs from `adc_prev` and `temp_prev` and
restores the offset from `cumul_sum`. Apply the same requirement to any
checkpoint with unresolved fill history. With no authoritative checkpoint
available, keep the current sensor on the vendor path and defer the
handoff to the next sensor start.

## Verification

- Development fixture `clock-fill-boundaries` covers two fills in the same
  wear at 480 and 1080 s. It exercises cumulative offsets of one and
  four, restart after both fills, and the short-interval trend gate.
- Development fixture `clock-fill-before-relative-loss` tests the 895 s
  gap near an error-4 trigger. Recovery matches 4,295 vendor bit-4 outputs.
- Independent `holdout-clock-fill-day-seven` uses different factory
  parameters, falling sensitivity, stepped temperature, and 811 and
  1345 s gaps spanning the day-seven transition.
- Independent `holdout-clock-fill-early-jitter` starts filling during
  warmup and introduces a second jump under clock jitter.

The fixture sets compare the measured output at the filled call and all
subsequent inputs without importing vendor state. The restart tests save
and restore the engine immediately before and after both fills in the
boundary and day-seven fixtures. The separate vendor-import regression
also covers taking over after one fill and autonomously processing the
next.

The autonomous replay compares initialization and sensitivity-reference
sums and counts, raw timing sequence, accepted count and cumulative
offset. It compares modelled error-4 conditions, the delay conditions,
error-16 conditions and the emitted latches. The historical
`--recover-after-fill` comparison remains available as a separate
checkpoint-recovery experiment.

| Corpus | Fills | Inputs from first fill onward | Vendor bit-16 outputs | Failing runs |
|---|---:|---:|---:|---:|
| Four fixtures | 7 | 5,222 | 0 | 0 |
| Development seed 10808, 40 runs | 35 | 33,161 | 0 | 0 |
| Holdout seed 20808, 60 runs | 52 | 48,558 | 1,509 | 0 |
| Independent seed 340281, 60 runs | 52 | 51,205 | 776 | 0 |

All 138,000 inputs after filled calls matched the numerical and modelled
detector checks. The measured output on each of the 146 filled calls
matched as well. No post-fill bit-4 differences or publication gaps were
observed in these runs.

## Reproduce

```sh
python3 tools/caresens-oracle/research/record_filling_probe.py
python3 tools/caresens-oracle/research/autonomous_fill_probe.py --engine
python3 tools/caresens-oracle/make_fixtures.py --fixture holdout-clock-fill-early-jitter
python3 tools/caresens-oracle/research/autonomous_fill_replay.py
python3 tools/caresens-oracle/research/autonomous_fill_replay.py --seed 10808 --runs 40
python3 tools/caresens-oracle/research/autonomous_fill_replay.py --seed 20808 --runs 60
python3 tools/caresens-oracle/research/autonomous_fill_replay.py --seed 340281 --runs 60
python3 -m unittest discover -s tools/caresens-oracle -p test_differential.py
```

The probes require the pinned reference in
[Task 00](00-shared-infrastructure.md). The standard differential
compares the last output of each multi-output call. It uses the existing
bit exclusions and fails for inexact continuation.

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

A single inserted record uses ten-second samples when its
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
The production Kotlin synthesizer matched the oracle directly on all
32,400 independent waveform pairs.
Half-integer ADCs and half-hundredth temperatures were checked at every
gap as separate rounding cases.

The historical probe scripts below remain useful for the original
measurements.

The [findings](../findings.md#record-filling) and `research/e89.py` through
`e104.py` cover the interpolant. The four input features are three
previous 10-sample means and the first current 10-sample mean. The
responses in `fillB.npy` reject natural, not-a-knot and clamped splines,
Lagrange cubics, PCHIP and Akima. The fit has a gap-dependent slope and
zero curvature at the right endpoint.
