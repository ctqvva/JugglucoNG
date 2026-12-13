# CareSens Air frozen offline acceptance baseline

The frozen corpus `caresens-air-format11-v1` was sealed in the integrated
format-11 research revision `34a35f29f`. The
[archive tag](https://github.com/ctqvva/JugglucoNG/tree/34a35f29fe611ad95df63e95e45eefacbcc71ba9)
preserves that tree and its complete command logs and research data. The
merge preparation retained the same runner, corpus, production code and
fixture payloads and passed all 30 checks at `dfc42a1ba386a824008e9b5acae3651800cbfd15`.
All 16 combined JSON cohort summaries, including the separate 20808/24
replay, match the archived results field for field.
At the frozen revision the app used the vendor library for readings.
The [managed collector report](../caresens-air-experimental.md) covers the later production cutover.

The [calculation specification](../caresens-air-open-calibration.md) gives
pipeline order and recovered rules. [State format 11](state-format.md)
explains version compatibility, restart and authoritative migration. The
[oracle setup](../../tools/caresens-oracle/README.md) includes the full
transitive dependency map.

## Final combined results

Reference SHA-256:
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`.
The audit compares the newest measured result for every input and continues
autonomously after fills. Raw masks are compared in full, including rejected
inputs; all six implemented bits (1, 2, 4, 16, 32, 64) are scored without
detector-specific exclusions. Emitted bits 8 and 128 remain unobserved.

On every accepted measured output it separately compares the noise break,
rapid-rise flag and raw low-signal flag, plus the seven exposed error-16
condition slots. Data type and sequence are checked for all measured outputs.
Numerical checks cover minute currents and, on outputs marked exact,
corrected current, factory/rescaled glucose, glucose, six history values
and trend. NaNs and infinities are distinguished. Any inexact accepted
measurement fails the acceptance run.

Publication eligibility is evaluated independently in both directions:
output present, zero error mask and glucose strictly between 35 and 505
mg/dL, before app duplicate-ID and timestamp checks. Type 4 still contributes
to trend withholding independently of the publication gate.

| Corpus | Runs | Measured inputs | Raw mask differences | Vendor withheld / engine eligible | Vendor eligible / engine suppressed |
|---|---:|---:|---:|---:|---:|
| Standard fresh/takeover, six seeds | 1,050 | 1,647,921 | 0 | 0 | 0 |
| Development and holdout fixtures | 38 | 82,270 | 0 | 0 | 0 |
| Autonomous clock-fill, four seeds | 280 | 488,120 | 0 | 0 | 0 |
| High-signal and noise stress | 18 | 27,000 | 0 | 0 | 0 |
| Mixed 610701 | 60 | 170,761 | 0 | 0 | 0 |
| Mixed 610702 | 60 | 187,858 | 0 | 0 | 0 |
| Mixed 610711 | 60 | 183,868 | 0 | 0 | 0 |
| **Total** | **1,566** | **2,787,798** | **0** | **0** | **0** |

All cohorts also have **zero** data-type, noise-break, rapid-rise flag,
raw low-signal flag, glucose, trend and error-16 trigger-mask differences.
There are zero inexact accepted measurements. The table excludes the
separately repeated 20808/24 regression and the supporting detector probes.

Across the table, 2,773,316 accepted valid-factory glucose
outputs were compared. Maximum absolute glucose error was
`8.3224449554109015e-10` mg/dL, below
the `1e-7` mg/dL absolute glucose tolerance. Trend uses `1e-7` mg/dL/min,
and minute and corrected currents use `1e-9` nA. Discrete outputs must match exactly.
The committed fixture payloads store single-precision expected values. The
fixture comparator accepts finite values within `1e-4 × max(1, |actual|)`,
matching NaNs, and matching infinities of the same sign. The regression
exercises every pairing of a finite value, NaN, +∞ and −∞, plus finite
values inside and outside the tolerance.

The four clock-fill sweeps cover 246 fill calls, 433 synthesized records
and 215,107 subsequent measured inputs. The separate autonomous state
replays verify sensitivity sums/counts, timing, fill bookkeeping, accepted
counts and detector conditions without vendor-state injection after fills.

## Mixed holdouts and closed discrepancies

All three mixed seeds contain high signals, noise, dropouts, sequence gaps,
clock jumps and late sensitivity loss. Their 180 runs include 60 vendor-state
takeovers, 542,487 measured inputs, 297 fill calls, 583 synthesized records,
438,344 later measured inputs and 3,270 rejections. All 77,735 vendor bit-16
outputs and all 35,664 nonzero accepted error-16 trigger masks match.

| Mixed seed | Vendor rapid-rise flags | Rapid-rise differences | Noise-break differences | Low-signal differences | Type differences | Trend differences |
|---|---:|---:|---:|---:|---:|---:|
| 610701 | 2,843 | 0 | 0 | 0 | 0 | 0 |
| 610702 | 3,892 | 0 | 0 | 0 | 0 | 0 |
| 610711 | 3,447 | 0 | 0 | 0 | 0 | 0 |

The **789 rapid-rise flag and 191 trend discrepancies in seed 610711 are
resolved**. These are the counts reported at error-16 checkpoint `876a454b1`;
that same fixed cohort now has zero of either difference. The former 2,028
flag and 341 trend differences across 610701/610702 are also closed, with
no error-mask or publication discrepancy introduced.

The rapid-rise onset is `(c0 || c1) && c2`. An active episode also releases
when pre-rotation glucose history slot 0 is NaN. That release test does not
prevent a new onset. The established negative-slope/glucose release and
unflagged-history cap remain. Both source checkpoints and all history-slot
boundaries are covered by 3,496 controlled state checks and natural-input
fixtures, including vendor takeover and restart. [Task 03](tasks/03-error-2.md)

The ISF mode/minimum alternatives and mature flat-fit branch close all 283
former raw bit-16 differences and 204 false publication suppressions from
`efc74a04f`. Format 11 preserves the new mode reference, candidates,
proportions and both loss histories, with vendor-state import and byte-for-byte
restart checks. It is unchanged from `876a454b1`.
[Error-16 evidence](error-16-evidence.md#isf-mode-and-mature-loss-conditions)

The earlier 1,512 vendor-withheld high-signal recovery readings remain
withheld by bit 2, and the eight former 20808/24 publication gaps remain
closed. The committed error-1 sequence-window and SSE-floor regressions
also pass. No exclusions or untriggered detector investigations were added.

## Supporting checks

All supporting commands exited successfully:

- Error-2 `--all`: six full edge-case replays and 382,354 accepted outputs
  with zero debug-field/bit-2/type mismatches (20,452 vendor bit-2 outputs,
  2,375 rapid-rise flags). Its separate 60-run Kotlin high-signal holdout
  checks 60,435 inputs, including 7,736 bit-2 and 1,528 rapid-rise outputs,
  with zero raw-mask, type or publication differences in either direction.
- Rapid-rise branch regression: all 3,496 controlled state checks pass.
- Error-1 `--all`: all controlled, ordinary-noise and TD stage checks pass.
- Error-16 early boundary, mature loss-trend/mode/rounding/latch checks and
  existing decay/fixture rules all pass. Condition hits are
  `[5517, 10868, 14461, 0, 0, 0, 0]`, with no missed or extra triggers.
- All four dedicated autonomous fill-state replay commands and the
  separately repeated 20808/24 combined regression pass.
- Seven Python oracle unit tests and both native loader/GATT tests pass.
- Full mobile unit suite: 6,371 tests, 1 skipped, zero failures/errors.
  Full Wear suite: 4,575 tests, 9 skipped, zero failures/errors.
  The non-finite fixture regression passed in both variants.
  These cover format-11 persistence, both version-9 layouts, ISF mode
  histories, vendor-state takeover and rapid-rise transition restarts.

The [run record](verification/merge-preparation.json) contains the exact
command arguments, tested revision, source and log hashes, per-cohort
results, and the mobile and Wear unit test totals. The runner emits text
logs and a manifest on every replay. This run used an arm64 Mac, Python
3.9.6 with NumPy 2.0.2, JBR 17.0.14, and Gradle 9.8.0 with Android SDK
37.1 and build tools 37.0.0.

## Shadow comparator and release requirements

The debug shadow imports pre-call vendor state and compares the returned
count and newest measured result. It checks raw masks, publication
gates, sequence, type, glucose, trend and six history values. Packed
fixtures exercise a four-output fill, a high-signal delay and an
in-range bit-2 recovery, including mismatched counts, values, type and
publication. Finite values, NaN and infinities are distinguished.
Inexact or unavailable measurements are counted separately. The native
driver's per-sensor lock protects the buffers, the JNI bindings are
initialized thread-safely, and summary counters are synchronized
across sensors. Autonomous continuation and synthesized inputs are
covered by offline replay.

The results cover synthetic and host tests. A future vendor cutover
requires full physical wears, shadow evidence, autonomous replay against
captured inputs and vendor outputs, supported factory blocks and migration
validation. The measured-reading milestone covers the newest output, with
floating-point tolerances and an empty calibration list.

## Frozen scope and reproduction

The frozen baseline fixes the seeds, specs, run counts, scoring and reference
digest in `tools/caresens-oracle/acceptance_baseline.py`. A concrete failing
input, captured vendor mismatch, physical-sensor evidence or a new request
defines the scope of any future investigation.

Use the pinned setup in [Task 00](tasks/00-shared-infrastructure.md), then:

```sh
python3 tools/caresens-oracle/acceptance_baseline.py \
  --output /abs/path/to/a/new-run-directory --jobs 3
```

The output directory must be new. The runner executes the fixed 30 commands,
compiles the common engine CLI once, and records logs, cohort JSON, source
fingerprints, reference digest, revision and exit statuses. The accepted
research run's [original manifest](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/docs/caresens-air-handoff/verification/offline-format11-v1/manifest.json)
records the earlier execution and its interrupted attempts.
