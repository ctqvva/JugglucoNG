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
offset plus the output slot. The inserted records carry data-type bit 1,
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
starting at input 26, raw sequence 1525. A stateless approximation
therefore cannot be claimed equivalent. Autonomous parity requires the
effective synthesized inputs and timing behavior, or an equivalent
calibration state transition.

The exploratory flattening also found residual numerical differences of
up to 0.006 mg/dL in selected jittered steps even with vendor ADCs.
Use the full vendor checkpoint when measuring recovery. The flattened
replay alone does not model the fill-specific handling of sample times.

## Reproduce

```sh
python3 tools/caresens-oracle/research/record_filling_probe.py
```

The probe checks every integer step from 479 to 1380 s, then compares
flattened and approximate replays. It requires the pinned reference in
[Task 00](00-shared-infrastructure.md).

## Existing interpolation research

The [findings](../findings.md#record-filling) and `research/e89.py` through
`e104.py` cover the interpolant. The four input features are three
previous 10-sample means and the first current 10-sample mean. The
responses in `fillB.npy` reject natural, not-a-knot and clamped splines,
Lagrange cubics, PCHIP and Akima. The fit has a gap-dependent slope and
zero curvature at the right endpoint. The exact arithmetic remains open.
