# CareSens Air combined acceptance audit

Task 02 (`945cef9d2`) is integrated with Task 08. The standard sweeps
pass, including the previously withheld noise records. Stress and clock-fill
holdouts still show publication gaps, so this is acceptance for
vendor-authoritative shadow testing only. App readings continue to use
`libCALCULATION.so`.

## Verified behavior

- **Processing order.** Revised current reads the previous accepted rounded
  glucose history and pre-record diabetes profile. Error 1 gets the current
  raw, minute and blended currents after Kalman, before the delay/trend
  FIFO. Its random-noise break feeds the same type-4 and trend gate as the
  low-signal tests. The delay stage updates the shared rounded-glucose and
  profile histories. Error 16 consumes the current revised value and the
  saved pre-record profile. Rejected records skip those accepted histories
  and emit no bit 1. Synthesized records take the accepted pipeline, with
  their own sample times and final sequences. Raw timing advances on
  measured inputs, including contact rejections.
- **Noise and detector state.** The committed black-box perturbations and
  the 16 ordinary-noise and 20 TD probe fields passed. The ordinary-noise
  latch survives rejection and clears on the next accepted sequence
  discontinuity. TD holds its cumulative count/flag across closed windows.
  When consecutive, in-window minute timestamps are equal, the vendor skips
  new trios but can emit its existing TD latch. The {10808/12, 20808/21}
  regressions confirm both cases around format-8 restart. The stress audit
  also corrected the early branch of error-16 condition 0 from sequence 1728
  to 865. A targeted probe verified the 864/865 boundary and the inclusive
  loss threshold. [Task 02](tasks/02-error-1.md) · [Error 16 evidence](error-16-evidence.md)
- **Restart and migration.** Format 8 persists the adaptive thresholds,
  noise histories, ordinary latch, TD histories and cumulative latch,
  alongside the previous accepted raw means, temperature and fill offset.
  Transient flags are recomputed for the next accepted record. Kotlin
  tests compare results and final serialized bytes across restarts and
  exercise vendor-state imports before and during noise, contact dropouts,
  relative-current loss and fills. Formats 2–7 can be read. Format 7 has
  fill inputs and lacks the error-1 state. Formats 2–6 also lack the prior
  raw means and temperature needed for an immediate fill, which can mark
  continuation inexact. Mid-wear migration needs a compatible vendor
  checkpoint, an authoritative replay from sensor start, or continued
  vendor use until the next sensor.

## Differential results

The oracle uses the shipped arm64 reference, SHA-256
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`.
Comparison covers the newest measured result from each call, including
calls with fills and later results. It checks the full data type,
ordinary noise, TD and the noise-break flag separately. The native
publication gate requires a result, zero mask and glucose strictly
between 35 and 505 mg/dL. These counts precede app storage checks for
duplicate IDs and timestamps.

| Corpus | Measured inputs | Raw mask discrepancies (vendor → engine) | Vendor withheld, engine eligible | Vendor eligible, engine suppressed |
|---|---:|---|---:|---:|
| Standard fresh and vendor-state takeover, 1,050 runs | 1,647,921 | 0 | 0 | 0 |
| Development and holdout fixtures, 31 runs | 68,250 | 0 | 0 | 0 |
| Autonomous clock-fill, four sweeps, 280 runs | 488,120 | 11 (`4 → 0`) | 8 | 0 |
| 18 stress transforms | 27,000 | 1,898 (`2 → 0`), 86 (`18 → 16`) | 1,512 | 0 |

In the clock-fill sweeps 246 calls synthesized 433 internal records, and
215,107 subsequent measured outputs were compared. The dedicated
autonomous state replay checked initial and reference sensitivity
accumulators, timing/fill bookkeeping, accepted counts and modeled
error-4, delay and error-16 conditions after filling. The fixture set
includes repeated filling, day-seven transitions, restarts and takeover.
There were zero inexact measured records and zero scored differences in
the table. The nonzero raw differences remain visible in both the raw
count and publication audit.

The historical bit-4 exclusion started at any condition 1–4 and lasted
for the run. It hid 78,458 standard sweep inputs from bit-4 scoring.
The current exclusion applies only while a vendor bit-4 episode is
attributable to conditions 2–4, follows the synthesized and takeover
prefix slots, and ends when a modeled condition fires or the latch clears.
It excludes zero standard inputs and the 11 affected holdout inputs for
bit-4 scoring only.

## Remaining reliability requirements

| Condition | Evidence and consequence |
|---|---|
| **Error 2** | `high3` at input 512 and `sat` at input 506 start the vendor latch. It stays set into glucose recovery: 800 and 712 otherwise eligible outputs remain after the error-16 fix, spanning 75.38–220.05 mg/dL. The 86 overlapping `0x12` outputs are now withheld by the engine's error 16. An out-of-range filter is insufficient. Implement or independently validate an equivalent protection for the recovery interval before cutover. |
| **Error 4 conditions 2–4** | Clock-fill holdout seed 20808 run 24 is a late-start run. Conditions 3 and 4 first diverge at input 35. A later episode starts at input 41, with all three unimplemented conditions set and 0 and 1 clear. The engine would allow inputs 42–49 (241.04–360.68 mg/dL) before the next gap. This is an independent publication failure before that run's first fill. Isolate the relevant trigger or validate an equivalent protection before cutover. |
| **Emitted errors 8 and 128** | Neither emitted in this audit or the existing temperature, duplicate sequence, rollover and clock stress probes. That does not establish reachability on transmitter-supplied device blocks. Bit 128's revised-current stage is already implemented and materially affects error 16. |

Before removing the library, close the two demonstrated publication gaps
and repeat the bidirectional audit, validate the supported factory blocks
with physical sensors across complete wears, and validate a migration
route or switch at the next sensor start. Also run an autonomous replay
against captured sensor inputs and vendor outputs. Historical fill
publication and bit-exact floating-point arithmetic are optional for the
measured-reading milestone. Fingerstick-list parity is outside the
current driver path, which passes an empty list.

## Debug shadow

The comparator now checks the actual output count and the newest
measured output on multi-output calls. It reports raw masks, both
publication gates, sequence, data type, glucose, trend and the six
history entries. It distinguishes finite values, NaN and infinities.
Inexact or unavailable measurements are counted separately. The
per-sensor native lock already protects each driver's input/state/output
buffers. Native enablement is sampled once per call, JNI bindings have
thread-safe initialization, and the log counters are synchronized across
sensors. The shadow imports a fresh vendor checkpoint per call. The
synthetic output prefix and autonomous wear-long behavior are covered by
offline replay. The Android arm64 NDK syntax check and host native
loader/GATT tests passed. No physical sensor or on-device timing
measurement was available for the audit.

## Reproduction

Use the reference setup in [Task 00](tasks/00-shared-infrastructure.md).

```sh
oracle=tools/caresens-oracle
for suite in 101 202 303 7 8 9 fixtures stress; do
    python3 "$oracle/research/combined_acceptance.py" "$suite"
done
python3 "$oracle/research/combined_acceptance.py" 101 --clock-fill --runs 100
for seed in 10808 20808 340281; do
    python3 "$oracle/research/combined_acceptance.py" "$seed" --clock-fill --runs 60
    python3 "$oracle/research/autonomous_fill_replay.py" --seed "$seed" --runs 60
done
python3 "$oracle/research/combined_acceptance.py" 20808 --clock-fill --run 24
python3 "$oracle/research/autonomous_fill_replay.py"
python3 "$oracle/research/err1_noise_probe.py" --all
python3 "$oracle/research/err16_history_probe.py" --early-stress-boundary
python3 -m unittest discover -s "$oracle"
python3 tools/test-air-driver.py library
python3 tools/test-air-driver.py gatt
./gradlew --offline :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
```
