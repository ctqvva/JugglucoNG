# CareSens Air combined acceptance audit

PR #1041 integrates Task 03 through `522cc7a0a` with Task 04 through
`fe5c6fb50`. The combined engine closes the high-signal publication gap
from the earlier audit and the error-1 regression from Task 03. The
format-11 follow-up closes the mixed-holdout error-16 differences.
Rapid-rise commits `c0164aa67` and `3281a42db` are now integrated.
The established combined suite is being rerun before freezing the offline baseline.
Physical validation remains open. App
readings still come from `libCALCULATION.so`.

## Processing and state

- Revised current reads the previous accepted rounded-glucose history and
  pre-record diabetes profile. Error 1 and error 2 evaluate the current
  record after Kalman and before the delay/trend stage. The noise break,
  high-signal rapid-rise delay and raw low-signal delay independently set
  the type-4 bit and feed the shared trend FIFO. Error-4 condition 4 sees
  only the current raw low-signal delay, with its separate raw flag
  history. The error-4 start step reads the pre-record histories, and its
  finish step updates the latch. Error 16 consumes revised current and
  the saved pre-record profile.
- Rejected records leave the accepted detector histories intact and emit
  neither bit 1 nor bit 2. A subsequent accepted sequence discontinuity
  clears the ordinary noise latch and breaks the error-2 recovery latch.
  TD keeps its cumulative count/flag across closed windows. In-window
  equal minute timestamps skip new trios and can still emit the existing
  TD latch. Synthesized records use their own times and final sequences
  and take the regular accepted pipeline. Measured rejections still
  advance the raw timing bookkeeping.
- Format 11 appends the error-16 mode history and its reference state.
  Format 10 added error-2 state after the PR's format-9 error-4 history.
  The version-9 reader requires the PR layout's exact remaining length,
  so the incompatible, unreleased Task 03 version 9 is rejected. Formats
  2–10 from the PR are readable. Format 10 lacks the mode history needed
  for exact continuation. Checkpoints before format 10 also lack the
  error-2 continuation state, before 9 lack the longer error-4 histories,
  before 8 lack error-1 state, and before 7 lack prior raw means and
  temperature needed for an immediate autonomous fill. Legacy format
  readability does not establish exact continuation. Mid-wear migration
  requires a compatible vendor checkpoint or an authoritative replay from
  sensor start. Switching at the next sensor start also avoids this gap.
- The restart tests compare outputs and final serialized bytes. Vendor
  imports cover active high-signal latches, rapid-rise delay, dropout,
  relative and sustained loss, and fills. They include direct checks for
  both format-9 payloads. The four-output fill shadow test remains in
  place. Packed vendor responses also check high-signal-only type 4 and
  an otherwise publishable recovery reading withheld by bit 2.

The seed-379152905 error-1 regression showed that the 48- and 24-step
noise windows follow final sequence after a gap. Counting accepted
records instead reused stale noise samples. Controlled perturbations
confirmed the window boundaries and the 0.001 SSE threshold floor. The
old engine emitted false bit 1 at one-based inputs 700–724, suppressing
14 in-range readings at inputs 711–724. The new regression verifies
fresh replay, restart and vendor-state takeover against the pinned
reference. [Task 02](tasks/02-error-1.md)

## Final differential results

Reference SHA-256
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`.
The audit compares the newest measured output for each input and
continues after fills. It checks type 4 and its three inputs separately,
and checks the error-16 trigger mask independently of the latch. Raw
mask counts include every measured output, and all six implemented bits
(1, 2, 4, 16, 32, 64) are scored without detector-specific exclusions.
The publication comparison requires an output, zero error mask and
glucose strictly between 35 and 505 mg/dL. It precedes the app's duplicate
ID and timestamp checks.

| Corpus | Measured inputs | Raw mask differences (vendor → engine) | Vendor withheld, engine eligible | Vendor eligible, engine suppressed |
|---|---:|---|---:|---:|
| Standard fresh and takeover, 1,050 runs | 1,647,921 | 0 | 0 | 0 |
| Development and holdout fixtures, 36 runs | 75,450 | 0 | 0 | 0 |
| Autonomous clock-fill, four sweeps, 280 runs | 488,120 | 0 | 0 | 0 |
| High-signal and noise stress, 18 transforms | 27,000 | 0 | 0 | 0 |
| Task 03 high-signal holdout, 60 runs | 60,435 | 0 | 0 | 0 |
| Mixed holdout 610701, 60 runs | 170,761 | 0 | 0 | 0 |
| Mixed holdout 610702, 60 runs | 187,858 | 0 | 0 | 0 |
| Independent mixed holdout 610711, 60 runs | 183,868 | 0 | 0 | 0 |

The established clock sweeps checked 246 fill calls, 433 synthesized
records and 215,107 later measured outputs. The dedicated autonomous
state replay verified initial and reference sensitivity accumulators,
timing, fill bookkeeping, accepted counts and detector conditions after
filling without vendor-state injection. The suites reported zero
inexact measured results. Task 03's post-fix probe passed six black-box
edge-case replays and compared 17 debug fields, bit 2 and data type over
375,539 accepted outputs (16,686 bit-2 outputs, 2,112 rapid-rise delays).
Its separate Kotlin holdout reproduced all 7,736 bit-2 outputs and 1,528
rapid-rise delays. The 1,512 unsafe high-signal publication decisions
from the earlier stress audit are gone. Task 04's eight former
publication discrepancies at 20808/24 also remain closed, with
unconditional scoring of raw bit 4 and its five conditions.

### Mixed holdouts

The mixed runs combine high signals, noise, dropout bursts, sequence
gaps, clock jumps and late sensitivity loss. Sixty of the 180 runs
begin the Kotlin replay at a vendor-state checkpoint near the
high-signal episode. The cohorts exercised 297 fill calls, 583
synthesized records and 438,344 later measured outputs. The error-16
trigger mask matched on every accepted measured output, including
35,664 outputs where at least one condition was active. All 77,735
vendor bit-16 outputs matched, with zero additional bit-16 outputs and
zero publication discrepancies in either direction.

| Historical first false bit-16 output at `efc74a04f` | Final sequence | First divergent condition | Former vendor-eligible outputs suppressed |
|---|---:|---:|---:|
| 610701/16, input 1722 | 2032 | 0 | 30 |
| 610701/53, input 2014 | 2018 | 0 | 137 |
| 610702/53, input 1831 | 2133 | 0 | 37 |
| 610702/58, input 2206 | 2282 | 2 | 0 |

All 204 false suppressions and all 283 raw bit-16 differences are
closed. The original trigger became active prematurely when the mode
of the recent ISFs was sufficiently prevalent and neither the mode
nor the minimum trend had fallen enough. A minimum-only gate would
have missed real vendor failures later in the same runs. Controlled
pre-record perturbations verified the alternative mode path, the
minimum path, the 24-record window, and the rounding boundaries.
The fourth case uses condition 2 and the same mode history. The
independent seed also exercised the flat long-minimum fit path in
condition 0 for the higher diabetes profiles. [Error 16 evidence](error-16-evidence.md#isf-mode-and-mature-loss-conditions)

At the pre-integration error-16 checkpoint `876a454b1`, the two original
mixed seeds had 2,028 rapid-rise flag and 341 trend differences. Seed
610711 had 789 flag and 191 trend differences. The integrated rapid-rise
fix uses `(c0 || c1) && c2` for onset and also releases an active episode
when pre-rotation glucose history slot 0 is NaN. These rules passed 3,496
controlled state perturbations in Task 03; the final combined rerun is pending.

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

The offline mobile and Wear unit suites, seven oracle unit tests, and
host native library loader and GATT tests passed.

Before removing the library, resolve or independently validate protection
for the rapid-rise trend differences, then repeat the bidirectional audit. Validate supported factory blocks
and full physical wears, including an autonomous replay against captured
inputs and vendor outputs, and verify the migration route. The current
results are synthetic or host test results. No physical sensor was
tested. Emitted bits 8 and 128 were unobserved. This audit did not
investigate their reachability further. The upstream revised-current
stage is already implemented and feeds error 16. Publishing synthesized
historical readings and bit-exact floating-point results are optional
for the measured-reading milestone. Fingerstick-list parity remains
outside the current driver path.

## Reproduction

Use the pinned reference setup in [Task 00](tasks/00-shared-infrastructure.md).

```sh
oracle=tools/caresens-oracle
for suite in 101 202 303 7 8 9 fixtures stress; do
    python3 "$oracle/research/combined_acceptance.py" "$suite"
done
python3 "$oracle/research/err2_probe.py" --all
python3 "$oracle/research/combined_acceptance.py" 101 --clock-fill --runs 100
for seed in 10808 20808 340281; do
    python3 "$oracle/research/combined_acceptance.py" "$seed" --clock-fill --runs 60
    python3 "$oracle/research/autonomous_fill_replay.py" --seed "$seed" --runs 60
done
python3 "$oracle/research/combined_acceptance.py" 20808 --clock-fill --run 24
python3 "$oracle/research/autonomous_fill_replay.py"
python3 "$oracle/research/err1_noise_probe.py" --all
python3 "$oracle/research/err16_history_probe.py" --early-stress-boundary
python3 "$oracle/research/err16_loss_trends_probe.py"
python3 "$oracle/research/err16_rules.py" --fixtures
for seed in 610701 610702 610711; do
    python3 "$oracle/research/combined_acceptance.py" "$seed" --mixed --runs 60
done
python3 -m unittest discover -s "$oracle"
python3 tools/test-air-driver.py library
python3 tools/test-air-driver.py gatt
./gradlew --offline :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
```
