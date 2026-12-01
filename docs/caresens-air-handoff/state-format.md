# Calibration state format 11 and migration

Each open-engine checkpoint represents one sensor. The first field is the
big-endian 32-bit version written by `DataOutputStream`. The remainder is
ordered scalars and fixed-size arrays. `CareSensAirCalibrationState.toBytes`
and `fromBytes` define their order and types. A checkpoint contains the
filter state, accepted sequence and timing state, detector histories, latches,
fill state and rolling glucose history. Factory parameters are supplied
separately and must belong to the same sensor.

| Version | State added or replaced |
|---|---|
| 2 | Core calibration, timing and early trend flags |
| 3 | Delay sequences, glucose/plasma histories, raw low-signal flag and profile accumulators |
| 4 | Revised current and error-16 statistics and latch |
| 5 | Error-4 relative-current loss |
| 6 | Fill sequence offset and unresolved-fill flag |
| 7 | Three previous accepted filtered raw block means and the previous temperature |
| 8 | Error-1 minute buffers, adaptive noise thresholds, TD history and latch |
| 9 | Extended error-4 histories for conditions 2–4 |
| 10 | Error-2 current and rapid-rise histories and latch |
| 11 | Error-16 ISF mode reference, candidate, proportion and loss histories |

Format 11 appends a 7,508-byte mode block to format 10. The block contains
the reference count (`Int`), reference maximum (`Double`), 865 reference
candidates, 24 mode proportions, 24 absolute losses, and 24 percentage
losses (each array element a `Double`). The stored loss fields are signed
changes relative to the reference. The format-9 reader checks the exact
length of the error-4 tail to reject the incompatible experimental
format-9 payload that used the same version number for error 2. Readers
reject unsupported versions, truncated input and trailing bytes.

## Vendor state import

`CareSensAirVendorState.read` takes the naturally aligned, little-endian
117,312-byte vendor block for the same sensor and factory parameters. Its
ABI and offsets are distinct from the open serialized checkpoint. The
[vendor layout](../../tools/caresens-oracle/research/state-offsets.txt) is
regenerable from `air.hpp`. The importer reads the mode count, proportion,
absolute change, percentage change, maximum and candidates from vendor byte
offsets 86896, 86920, 87208, 87496, 87784 and 87792, respectively. For
persisted 36-slot change/proportion vectors, it imports the newest 24 slots.

The importer reconstructs the prior raw sample currents from `adc_prev` to
keep the rounding used on either side of spike-limit equality tests. It
also reconstructs the prior fill means, reads `temp_prev`, restores the fill
offset from `cumul_sum`, and resumes filters, detector state and trend
history. The import boundary is immediately after the last processed input
and before the first input to be processed by the open engine.

## Continuation requirements

- A complete format-11 checkpoint can resume with the next record. Restart
  tests check exact continuation and compare final serialized bytes.
- Versions 2–10 are readable with defaults for absent fields. For example,
  format 10 lacks ISF mode histories, format 9 lacks error-2 history, and
  formats before 7 lack the input needed to synthesize an immediate fill.
  When the immediate fill input is missing, the engine advances sequence
  bookkeeping and records unresolved fill, so the affected continuation
  is inexact.
- Exact migration mid-wear requires a compatible authoritative vendor
  checkpoint at that boundary, or a replay from sensor start using ordered
  captured inputs and the correct factory block. An unresolved fill history
  also requires authoritative state or replay. With neither available, keep
  using the vendor for that sensor and validate a new sensor start.

Regression fixtures exercise vendor import before and after delay transitions,
mid-dropout, during loss latches, and around fills. The app's shadow uses a
pre-call vendor snapshot for each comparison. The autonomous state regressions
exercise the different property of continuing through fills independently.
