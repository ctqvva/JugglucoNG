# Reconstructing a stateful algorithm by black-box testing

This method applies to a deterministic calculation with a callable reference.
An exposed debug record or serialized state makes causal tests possible at
intermediate stages. With only input/output access, use controlled prefixes
and checkpoint/replay where the interface allows it. Record which conclusions
remain observational when an internal value cannot be independently varied.

## Build a reference harness

1. **Pin the reference and interface.** Record the binary digest, platform,
   factory/configuration values, input encoding, and output count. Check the
   field sizes, alignment, byte order and array lengths at the ABI boundary.
   A bad binding can create a convincing but false algorithm discrepancy.
   CareSens Air uses packed input/output/debug records and a naturally aligned
   state. The host runner observes both the measured output and any earlier
   synthesized outputs from the same call.
2. **Make cases replayable.** Record the generator version, seed and full
   parameters, physical units, timestamps, and the distinction between raw
   IDs, final sequence and accepted count. Save input digests and position
   the earliest divergence by one-based input and final sequence. Run both
   versions with the same prefix and, for a takeover, the same checkpoint.
3. **Check the harness with controls.** A copied, unedited checkpoint must
   replay exactly before an edited copy can support an inference. In this
   project the reference mutates its state buffer. Reusing a mutated buffer
   would silently change the prefix in the next trial. The device-parameter
   survey also ran matched controls for 212 single-element variations across
   nine scenarios. Its result covers the six exercised raw bits within
   those cases. [Oracle and ABI](../../tools/caresens-oracle/README.md) ·
   [Archived parameter survey](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/docs/caresens-air-handoff/device-parameters.md)

## Identify stages, then prove the rules

- **Drive each behavior into view.** Start with plausible ordinary traces,
  then deliberately trigger rare branches with steps, high plateaus,
  saturation, dropout, noise, and timing jumps. The early CareSens random
  survey rarely activated error detectors. The `high3` and `sat` transforms
  exposed both high-signal triggers and the long recovery latch even when
  glucose fell back into the publishable range. Compare onsets, releases,
  and latch carry separately. [Stress inputs](../../tools/caresens-oracle/research/stress.py) ·
  [Error-2 rules](tasks/03-error-2.md)
- **Trace the earliest intermediate difference.** Fit one stage at a time
  using simple inputs, then validate through the full pipeline. Impulses
  in the rounded glucose history identified the 12-tap plasma filter. An
  ordinary-current proxy appeared to predict ISF, but in a low-signal
  takeover it differed for 85 finite values. Changing only the revised
  current history changed ISF while type and ordinary current stayed the
  same. That isolated the input path and explained why smooth traces hid
  the mistake. [ISF input experiment](error-16-evidence.md#the-actual-isf-input) ·
  [Archived impulse experiment](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/tools/caresens-oracle/research/e213.py)
- **Change one candidate at a time.** Reconstruct a natural failing input
  and clone its pre-record state for each trial. Force each independent
  predicate across its boundary and hold the others fixed. The rapid-rise
  trace with conditions `[0,1,1]` disproved the original three-way AND.
  All eight combinations isolated `(c0 || c1) && c2`. For release, sweeping
  one NaN across the stored histories isolated glucose slot 0 before
  rotation and distinguished it from the separate recent slope check.
  Finite values on either side of 50 then ruled out a glucose-validity
  threshold at slot 0. [Rapid-rise probe](../../tools/caresens-oracle/research/err2_probe.py)
- **Measure boundary, clock and rounding semantics.** Test below, at and
  above each proposed threshold, including tie rounding and invalid values.
  Move a single offending sample across neighboring history slots, then
  insert a gap, rejection or fill to separate accepted count from sequence
  and time. Error 1's 48- and 24-step windows follow final sequence. Counting
  accepted records retained old SSE samples, causing false bit-1 latches
  after gaps. The probe also isolated a strict SSE threshold with a 0.001
  floor. [Noise probe](../../tools/caresens-oracle/research/err1_noise_probe.py)
- **Separate reference-state tests from autonomous tests.** Importing vendor
  histories isolates a decision rule. It can conceal a state update error
  upstream. Re-run from fresh state, import once and continue, serialize and
  restart, and cross a fill without further imports. A takeover during
  dropout caught a nonzero MAD cutoff tie when stored vendor currents met
  freshly converted samples. An isolated clock-fill test checks both the
  newest measured result and the state that influences later ones.
  [Dropout takeover](tasks/09-takeover-during-dropouts.md) ·
  [Autonomous fill replay](../../tools/caresens-oracle/research/autonomous_fill_replay.py)

A minimal experiment for an interface that accepts state uses this sequence:

```text
checkpoint = run(reference, prefix).state
control = step(reference, input, copy(checkpoint))
assert control matches the original replay at this input
for each candidate value, history slot or predicate combination:
    trial = copy(checkpoint)
    change only the selected field or controlled combination in trial
    observed = step(reference, input, trial)
    record input index, original and edited fields, trigger, latch and output
```

Then repeat with a different checkpoint where the same rule should apply.
Check interactions through a truth table when individual predicates may be
sufficient in combination. Promote a rule only after the predicted toggle
and the natural replay agree.

## Lessons from rejected approaches

| Initial approach | Why it failed and what resolved it |
|---|---|
| Fit conjunctions and decision trees to a single row of error-16 debug scalars | Many genuine transitions had no corresponding scalar threshold crossing. Replaying pre-record profiles and changing entire statistic windows isolated 24-record persistence and profile-specific gates. A mean-only rule still started the mature latch too early. The mode reference and minimum-loss alternative resolved that without missing real later failures. |
| Infer accumulator input from consecutive type-4 records | Type 4 correlated with low currents. Cross-testing flag and current independently showed that both sensitivity accumulators use the inclusive 0.5–50 nA current band. |
| Infer the three delay sources from the combined output type | A second flag can mask a wrong source, and an error bit can be latched while its trigger is clear. Compare raw triggers, latches, individual flags, overall type, and trend independently. |
| Stop at the first multi-output call, or reimport vendor state after every fill | Both can hide a continuation error. Fill samples advance the same state used by measured records. Compare subsequent measurements, offsets, accumulators and histories after autonomous filling. |
| Compare numbers by testing only `abs(a - b) > tolerance` | NaN makes the comparison false, and an infinite tolerance can hide an infinite actual result. Handle NaN and infinity explicitly, with infinity sign preserved, then apply the finite tolerance. |

[Archived scalar models](https://github.com/ctqvva/JugglucoNG/blob/34a35f29fe611ad95df63e95e45eefacbcc71ba9/docs/caresens-air-handoff/findings.md#error-16-sensitivity) ·
[Mode replay](../../tools/caresens-oracle/research/err16_loss_trends_probe.py) ·
[Delay and accumulator evidence](tasks/05-data-type-4.md)

## Turn evidence into a reproducible implementation

Write the rule with units, threshold inclusivity, update order, history size,
and rejection/gap handling. Keep both the minimal perturbation and a natural
regression fixture. Use a local prediction of each intermediate when it can
isolate the layer that fails. Compare externally visible decisions in both
directions, including cases where an otherwise valid number is withheld and
cases where a valid result is incorrectly suppressed. Match discrete values
exactly and choose numerical tolerances explicitly for each representation.

Evaluate on independent cases with distinct seeds, configurations and mixed
stress. Freeze the corpus, reference hash, commands, verdict and source hashes
when the acceptance goal is met. Archive the complete experiment history, but
ship only the production code and the files needed to reproduce that result.
State the limits using concrete observations. Here the offline suite covers a
pinned binary, synthetic input, and empty calibration lists. Full physical wear
and replacement of the authoritative calculation require their own evidence.
[Frozen acceptance criteria](acceptance-audit.md)
