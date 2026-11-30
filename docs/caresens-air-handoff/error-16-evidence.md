# Error 16 sensitivity loss

This detector consumes the rounded 12-tap ISF series and the saved pre-record
profile. The latest 12 accepted inputs must have consecutive final sequences
for the plasma and ISF values to be usable. Plasma filters rounded post-Kalman
glucose. ISF filters `revisedCurrent × 100 / slope100`. Round the filter
outputs, with ties away from zero. The kernel is newest first and recorded in
[`err16lib.py`](../../tools/caresens-oracle/research/err16lib.py).

A condition sets the bit-16 latch for the wear. Rejected records omit bit 16
while preserving the latch. For early condition 0, starting at sequence 865
and before the mature mean reference fills, require mean loss of at least
70 points and 70% against the early reference. Both early and mature paths
use the last 24 accepted records with consecutive final sequences. Mature
condition 1 can fire for profiles 0–2 on an absolute loss of at least 50 and
a falling mean fit (slope below −5) or short minimum fit (below −15),
respectively, with R² greater than 0.8. Each gate must hold across the window.

For mature profiles 3–4, condition 0 requires minimum loss ≥50 points and
50% and mean loss ≥40 points and 40%. Condition 2 requires both trends to
lose ≥20 points and 20%, the 40-minute time guard, and steady rate >60% or
steady rate >50% rising by more than 50 points and 50%. For profiles 5–6,
condition 0 adds the time guard, steady rate >5%, and either a long minimum
fit with rounded slope below −10 and R² >0.8 or the flat fit described
below. Condition 2 additionally needs a falling long minimum fit
(rounded slope below −7 with R² >0.8) or a flat one (rounded |slope| <4 and
R² >0.9). The default profile uses mean loss ≥50 for condition 0, or mean
loss ≥35 with the steady-rate rise and time guard for condition 2. Losses
in this paragraph require both absolute and percentage comparisons unless
specified otherwise. The exact predicates and boundary rounding are in
[`CareSensAirError16.kt`](../../Common/src/main/java/tk/glucodata/drivers/caresens/calibration/CareSensAirError16.kt)
and [`err16_rules.py`](../../tools/caresens-oracle/research/err16_rules.py).

## Recovered statistics and condition inputs

```sh
python3 tools/caresens-oracle/research/err16_statistics.py
python3 tools/caresens-oracle/research/err16_state_probe.py --profiles 123 2017
python3 tools/caresens-oracle/research/err16_state_probe.py --profiles 0 2018
python3 tools/caresens-oracle/research/err16_rules.py --fixtures
```

The mature calculations matched 5,186 accepted records on the lot-2
sensitivity-loss fixture and the lot-1 holdout. The rate statistic is the
range of the newest seven ISF points. The steady percentage counts rates at
most 1 among available rates in the newest 289 entries. The minimum trend
chooses the 10th percentile by rounded one-based rank. Mean trend averages
all values between the 20th and 80th percentile bounds, including ties.
If both bounds are equal, it averages the whole window.
Minimum trend regressions use the newest 12 points sampled every third
slot and up to 73 points sampled every twelfth slot. Mean trend regression
uses the newest 24 points sampled every twelfth slot. Slopes are per day.

The condition rules consume the newest 24 entries in those statistic
histories. Their branches depend on the **pre-record** value of
`diabetes_before_7days_flag` at state offset 10914. In run 123 at sequence
2017, the flag is 6 on entry and 1 on return, and condition 2 fires. Replaying
the same input with flag 1 on entry fires condition 1. The time guard used
by condition 2 and one condition-0 branch compares the current time with
the ISF time six accepted records earlier, with a 40-minute upper limit.
Changing only that history point past the limit suppresses the condition.

After applying the measured long-slope rounding, the direct rule comparison
matched every condition in the 160 decay specs and the committed fixture
specs. In decay run 84 at sequence 3852, the vendor's slope test changes
state at a half-step of 5e−11 away from the decimal threshold. Conditions
3–6 stayed clear throughout the empty-list runs. Their activation with
nonempty lists remains uncharacterized. The direct rule comparison uses
vendor statistic histories, so its result covers the decision rules.

### ISF mode and mature loss conditions

The mixed holdouts after Task 03 exposed a missing input to condition 0
at 610701/16 input 1722, 610701/53 input 2014 and 610702/53 input 1831.
At 610702/58 input 2206 the first difference is condition **2**. Its
alternative path uses the same missing history. The probe replays every
input from an unchanged vendor checkpoint, then changes only the
relevant pre-record fields and reads each condition separately from bit
16. Raising the prior latch alone preserves bit 16 with all conditions
clear. Raising the mode or minimum loss alone can activate a condition
with the prior latch clear.

The most frequent ISF bin comes from the same final-sequence window as
the minimum and mean trends. Round finite ISFs to the nearest multiple
of 10, with ties away from zero, then choose the lowest bin among bins
with equal counts. The mode proportion is the winning count divided by
the finite sample count, expressed as a percentage. The reference uses
the same running maximum and three-day freeze as the minimum trend.

The mature profiles 0–2 require the following losses on every one of
the newest 24 accepted records, including the current record. An
additional trend is required if each of those records has a rounded
mode proportion above 10%. A proportion at or below 10%, or a NaN,
permits the mean-only path. Values at the loss thresholds pass after
rounding to ten decimal places.

| Condition | Required mean loss | Additional loss with a prevalent mode |
|---|---|---|
| 0 | At least 50 ISF points and 50% | Mode at least 50 points and 50%, or minimum at least 50 points and 40% |
| 2 | At least 35 ISF points and 35% | Mode at least 25 points and 25%, or minimum at least 20 points and 20% |

Condition 2 keeps its existing time and steady-rate gates. Condition 1
and the early, pre-reference condition-0 branch retain their existing
rules. A later positive example at 610701/16 input 1752 loses condition 0
when a mode drop is perturbed just above its threshold, while condition 2
still raises bit 16. At independent holdout 610711/11 input 4293, profiles
5 and 6 can also use a flat long minimum fit for mature condition 0.
All 24 rounded slopes must have magnitude strictly below 6 and all
rounded R² values must exceed 0.9. The other gates, including steady
rate above 5, still apply.

Format 11 saves the mode reference, candidates, proportion and loss
histories. Vendor-state import derives them from the existing offset map.
Format 10 remains readable. An active format-10 or older checkpoint needs
a vendor checkpoint or a replay from sensor start for exact mode-aware
continuation.

```sh
python3 tools/caresens-oracle/research/err16_loss_trends_probe.py
python3 tools/caresens-oracle/research/err16_loss_trends_probe.py --write-fixture
```

## The actual ISF input

The [source perturbation script](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/tools/caresens-oracle/research/err16_isf_source.py) is archived.

The ISF kernel reads the current history at vendor offset 48888,
`err128_CGM_c_noise_revised_value[36]`. The ordinary five-minute current is
often numerically identical to this input, which explained the earlier
matches. On fresh sweep seed 101, run 61, the ordinary current gives 85
different ISF values out of 2,453 finite values. The revised current gives
zero differences. In a replay of input 104 (sequence 1603), changing only
the preceding revised currents changes ISF from 82 to 16 while the output
data type and ordinary five-minute current stay the same.

The revision is active on sequences 1600–1603 in that trace, including
a type-0 interval. It is absent on a later type-4 interval. Bit 128 stays
clear. The [revised-current specification](tasks/07-error-128.md) describes
the independently reconstructed input stage.
