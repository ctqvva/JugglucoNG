# Task 04: error 4 conditions 1–4

Conditions 0–4 are implemented in `CareSensAirError4.kt` and share the
error-4 latch. The measured-output differential checks each condition and
the emitted bit separately.

See the [oracle setup](00-shared-infrastructure.md) and [frozen acceptance report](../acceptance-audit.md).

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

The [archived publication audit](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/docs/caresens-air-handoff/publication-audit.md) identified the six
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

## Confirmed conditions 2–4

These conditions use the same ordinary five-minute current as condition
1. All three activate at final sequence 865. Each of the three newest
prior accepted sequences must be in `[seq - 3, seq]`. Window boundaries
below count final sequence steps and include the current record where
specified. A reference lookup selects the latest accepted cumulative
minimum at or before the boundary.

| Condition | Current window and limit | Additional requirements |
|---|---|---|
| 2 | At least 10 inputs in `[seq - 11, seq]`, all at most 50% of the minimum at `seq - 24`. | Fewer than six negative changes in the cumulative minimum in `[seq - 23, seq - 12]`. |
| 3 | At least 10 inputs in `[seq - 11, seq]`, all at most 30% of the minimum at `seq - 36`. | No separate minimum-change or delay test. |
| 4 | At least eight inputs in `[seq - 9, seq]`, all at most 50% of the minimum at `seq - 24`. | The sum of the rounded glucose values in that same window is strictly below 200. At least one ordinary five-minute current difference in `[seq - 23, seq]` is strictly below −1 nA. Each input in the short window, including the current input, has its raw `err4_delay_flag` set. |

The current limits are inclusive and use the unrounded current. The
minimum-change, current-drop and glucose-sum comparisons are strict.
At a missing reference boundary, the probes verify that lookup uses the
preceding available record. Changes to the candidate `err345_*` fields
left all three active conditions unchanged on the pinned reference.

Perturbations of seed 20808 run 24 establish that each condition can
start the latch with the other four conditions and the prior latch
clear. Input 35 first sets 3 and 4. Input 41 separately sets 2, 3 and 4.
The latch withholds the eight recovery readings at inputs 42–49
(241.04–360.68 mg/dL) and clears at the sequence gap on input 50.
Fresh holdout 303/7 shows why condition 4 must check the raw delay flags.
At input 248 the currents, glucose sum and drop qualify, while the raw
delay window does not. Perturbing the delay history isolates that
dependency from condition 0 and from the final data-type-4 flag, which
can also come from Task 02 noise break.

## State and continuation

The detector reads pre-record `delaySequence` and `delayGlucose` before
the delay stage rotates them. It evaluates the latch after that stage
supplies the current raw delay flag. Rejection clears the latch without
rotating any of these accepted histories. Synthesized inputs take the
same path as measured inputs.

Format 9 keeps the existing format-5 payload and appends the additional
history. The complete detector uses 11 prior currents, 23 current
differences, 36 cumulative minima (with 12 sequence slots supplementing
the 24 shared slots), 23 minimum differences and nine raw delay flags.
Vendor import reads their aligned tails from `accu_seq` (1610),
`curr_avg_arr` (3936), `err4_min_prev` (43216), `err4_range_prev`
(45528), `err4_min_diff_prev` (45936), and `err4_delay_flag_arr` (48248).
The existing latch is at 48824. A format-8 checkpoint preserves the
latch and condition-1 history, but cannot reconstruct the longer
pre-record history. For exact mid-wear migration use a compatible
vendor checkpoint or replay from the first accepted input.

The `late-start-relative-loss` fixture reproduces seed 101 run 278.
Takeover and restart points after inputs 24, 25 and 27 cover the next
trigger, continuation on a record with no new trigger, and a later
reassertion. The condition replay compares the trigger directly, then
checks the latch and publication gate separately.

## Verification of the original condition-1 work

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

At that checkpoint the remaining standard-sweep publication
discrepancies had mask `0x01`. Task 02 subsequently closed them.

## Verification after completing conditions 2–4

All compared condition flags and raw bit-4 outputs matched in these
replays. There were zero error-4 publication discrepancies in either
direction. The new fixture also passes Mobile and Wear restart checks
before both onsets, during the latch, across its clearing gap, and around
the later fill.

| Corpus | Measured inputs |
|---|---:|
| Standard fresh and takeover sweeps, 1,050 runs | 1,647,921 |
| Existing autonomous clock-fill sweeps, 280 runs | 488,120 |
| Committed development and holdout fixtures, 32 runs | 69,750 |
| 20808/24 fresh and seven vendor-state continuations | 9,190 |
| Independent fill holdouts, seeds 404862 and 404863, 200 runs | 293,022 |
| Independent low-current plateaus and takeover suffixes | 29,032 |

The independent fill holdouts contain 29 condition-2, 39 condition-3
and 35 condition-4 activations. The plateau tests exercise all three
with condition 0 clear. The shared comparison now scores bit 4
throughout fresh replay, takeover, and filling.

## Reproduce

Set up the pinned reference and JDK as in [Task 00](00-shared-infrastructure.md).

```sh
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --perturbations
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --targets
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --fixtures
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --seed 101 --seed 202 --seed 7 --seed 8 --seed 303 --seed 9
python3 tools/caresens-oracle/research/err4_relative_loss_probe.py --seed 104103 --seed 104104
python3 tools/caresens-oracle/research/combined_acceptance.py 20808 --clock-fill --run 24
python3 tools/caresens-oracle/make_fixtures.py --fixture err4-sustained-loss-clock-fill
./gradlew :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
```

The full conditions 2–4 perturbation sweep is in the [archived probe](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/tools/caresens-oracle/research/err4_remaining_probe.py). The frozen suite reruns the 20808/24 regression and checks every error-4 condition.
