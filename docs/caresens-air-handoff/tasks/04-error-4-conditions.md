# Task 04: error 4 conditions 1–4

Conditions 0 and 1 are implemented in `CareSensAirError4.kt` and share the
error-4 latch. Conditions 2–4 remain open.

Setup and conventions: `00-shared-infrastructure.md`. Background:
`../findings.md`, section "Error 4".

The delay tests D0–D4 (`err4_delay_condi`) belong to Task 05. Both tasks
use the same accepted sequence history. Task 04 owns `err4_min_prev`,
`err4_range_prev` and `err4_min_diff_prev`. Task 05 owns `err4_delay_flag_arr`.

## Confirmed condition 1

Use the ordinary five-minute current before lot offset, sensitivity
compensation or error-128 revision. For each accepted input:

1. From sequence 865, require the three most recent accepted sequence
   numbers to lie in `[seq - 3, seq]`.
2. Find the newest prior accepted record at or before `seq - 24`.
   Its cumulative minimum five-minute current is the reference. The
   unused history has a zero reference.
3. Count up to five prior accepted records in `[seq - 5, seq]`. Their
   five-minute currents and the current record must all be at most the
   reference. At least two first differences in that window must be
   at most −1 nA. The differences are against the previous
   accepted record, including across gaps. Both comparisons are inclusive
   and round each operand to ten decimal places first.
4. Advance the accepted history after the test. The minimum is cumulative
   from the first accepted input. The first difference starts at NaN.

Condition 0 or 1 can start the existing latch. Consecutive accepted
records carry it after the triggering condition clears. Rejection clears
the latch and leaves the accepted history in place. A sequence gap clears
the latch unless a condition triggers again.

The [publication audit](../publication-audit.md) identified the six
original onsets. On seed 101 run 278, input 25 at sequence 1524 reads the
24th prior minimum. Clearing only that slot stops the trigger. Restoring
only that slot to a high value restores it. On seed 8 run 95, sequences
2108–2119 are missing. The trigger at sequence 2128 uses the minimum at
sequence 2104, only 12 accepted records back. Perturbing the exact target
sequence away from `seq - 24` selects the preceding available record.
Perturbations also established the two-drop count, the input-inclusive
window, the phase boundary at 865, and the ten-place rounding. A ratio
against a past-day maximum, median or mean does not describe this rule.
The absolute raw maximum belongs to condition 0.

## State and continuation

The engine stores the five prior five-minute currents and differences and
24 prior cumulative minima. It reads the matching pre-record
`delaySequence` before the delay stage rotates that history. Vendor
import restores the tails of `curr_avg_arr[865]` (3936),
`err4_range_prev[51]` (45528), `err4_min_prev[289]` (43216) and the
existing latch at 48824. Format 5 appends the three history arrays. Formats
2–4 retain their existing latch and initialize the new histories from
subsequent inputs. To recover the cumulative minimum for a sensor already
in use, import vendor state or replay from the first accepted input.

The `late-start-relative-loss` fixture reproduces seed 101 run 278.
Takeover and restart points after inputs 24, 25 and 27 cover the next
trigger, continuation on a record with no new trigger, and a later
reassertion. The condition replay compares the trigger directly, then
checks the latch and publication gate separately.

## Verification

All six publication targets agree in fresh replay, before-trigger
takeover and active-latch takeover. The 19 targeted continuations
include the original seed 8 takeover at input 70. Seed 101 run 278
matches all 4,296 vendor bit-4 records. The 23 committed fixture cases
also agree.

| Sweep seeds | Runs | Compared inputs | Vendor condition-1 hits | Condition-1 and raw bit-4 mismatches | Vendor-withheld records passing the engine gate |
|---|---:|---:|---:|---:|---:|
| 101, 202 fresh | 600 | 1,099,980 | 44 | 0 | 280 |
| 7, 8 takeover | 300 | 329,550 | 2 | 0 | 1,039 |
| 303 fresh, 9 takeover | 150 | 218,391 | 3 | 0 | 22 |
| 104103 fresh, 104104 takeover | 130 | 203,425 | 2 | 0 | 336 |

Every remaining publication discrepancy has exact mask `0x01` (Task
02). No vendor-eligible record was blocked by bit 4. The standard
differential still reports the Task 02 noise-break trend difference in
seed 202 run 16 at input 484. Its existing bit-4 exclusion is unchanged.
The condition-1 replay checks each trigger independently and reports
raw bit-4 differences across the full pre-fill comparison range.

## Reproduce

Set up the pinned reference and JDK as in [Task 00](00-shared-infrastructure.md).

```sh
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --perturbations
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --targets
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --fixtures
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --seed 101 --seed 202 --seed 7 --seed 8 --seed 303 --seed 9
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --seed 104103 --seed 104104
python3 tools/caresens-oracle/make_fixtures.py --fixture late-start-relative-loss
./gradlew :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
```

## Remaining conditions

- **Conditions 2 and 3:** negative-current tests observed on sustained very low signals (ADC scaled ×0.25 or ×0.4). Their limits scale with the level before the plateau (e254). In those plateau tests, condition 0 had already fired.
- **Combined audit:** seed 20808, run 24, first differs at input 35 with conditions 3 and 4 set. At input 41, conditions 2, 3 and 4 are all set and conditions 0 and 1 are clear. Eight subsequent readings pass the engine's publication gate. This trace confirms condition 4 can fire and that the conditions can affect publication collectively. It does not isolate the individual triggers. See the [acceptance audit](../acceptance-audit.md).
- **Device parameters.** The survey (e237) found no error-4 dependency.
  The remaining candidates are the `err345_*` defaults for filtered and
  minimum current, `md`, `n_md` and the sequence tables.

If conditions 2–4 prove relevant to publication, test plateaus that go
negative while the raw maximum stays above condition 0's limit. Alternate
high and negative samples within a record and bisect against the
pre-plateau level. A range collapse or sustained minimum difference may
help isolate condition 4 if it fires. The old late-start corpus remains
reproducible with `research/e285.py` (`random.Random(9)`, 120 runs).
