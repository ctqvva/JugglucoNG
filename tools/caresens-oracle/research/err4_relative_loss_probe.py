"""Perturb the pinned reference and compare the autonomous error-4 condition 1."""
import argparse
from collections import Counter
from itertools import islice

from sc import REF, co, mf, np, scenarios
import differential as df
from err16_replay import sweep_case, sweep_cases
from err16_state_probe import Replay
from publication_audit import SUITES


# (sweep seed, run, one-based trigger input, sequence)
TARGETS = ((101, 278, 25, 1524), (101, 16, 190, 1689), (202, 73, 32, 1531),
           (202, 122, 67, 1566), (202, 202, 25, 1524), (8, 95, 478, 2128))
HOLDOUTS = {104103: (80, False), 104104: (50, True)}
CURRENT = 'curr_avg_arr'
MINIMUM = 'err4_min_prev'
RANGE = 'err4_range_prev'
SEQUENCE = 'accu_seq'


def prepare(spec):
    device = co.default_device()
    for field in ('slope100', 'vref', 'eapp'):
        device[field] = spec.get(field, scenarios.DEFAULTS[field])
    return device, co.records(*scenarios.generate(**spec))


def at_input(device, inputs, index):
    _, _, _, state, _ = REF.run(device, inputs[:index - 1])
    return Replay(device, state, inputs[index - 1:index])


def condition(replay, *changes):
    return bool(replay.step(changes)[1]['err4_condi'][1])


def perturbations():
    for seed, run, index, seq in TARGETS:
        spec, _ = sweep_case(seed, run, SUITES[seed][1])
        device, inputs = prepare(spec)
        replay = at_input(device, inputs, index)
        assert replay.input['seq_number'][0] == seq
        assert condition(replay)
        seqs = replay.state[SEQUENCE][0]
        offset = int(np.flatnonzero(seqs <= seq - 24)[-1]) - len(seqs)
        assert offset == (-12 if seed == 8 else -24)
        assert not condition(replay, (MINIMUM, offset, 0.0))
        assert condition(replay, (MINIMUM, Ellipsis, 0.0), (MINIMUM, offset, 100.0))
        assert not condition(replay, (RANGE, Ellipsis, 0.0))
        assert condition(replay, ('err4_min_diff_prev', Ellipsis, np.nan))
        assert condition(replay, ('err4_inA', Ellipsis, 10.0))
        for slot in range(-5, 0):
            assert not condition(replay, (CURRENT, slot, 100.0))
        print(f'seed {seed} run {run} input {index} seq {seq}: reference slot {offset}')

    spec, _ = sweep_case(101, 278, False)
    device, inputs = prepare(spec)
    replay = at_input(device, inputs, 25)
    base = ((CURRENT, slice(-5, None), 0.0), (MINIMUM, -24, 100.0), (RANGE, Ellipsis, 0.0))
    # Any two drops in the six records, including the current difference.
    assert not condition(replay, *base, (RANGE, -5, -1.0))
    assert condition(replay, *base, (RANGE, -5, -1.0), (RANGE, -1, -1.0))
    assert not condition(replay, *base, (RANGE, -6, -1.0), (RANGE, -1, -1.0))
    assert condition(replay, *base, (CURRENT, -1, 30.0), (RANGE, -5, -1.0))
    assert not condition(replay, *base, (RANGE, -5, -1.0), (RANGE, -1, -0.99999999994))
    assert condition(replay, *base, (RANGE, -5, -1.0), (RANGE, -1, -0.99999999996))
    # Operands are rounded separately to ten decimal places.
    drops = ((RANGE, -5, -2.0), (RANGE, -1, -2.0))
    assert condition(replay, *base, *drops, (CURRENT, -2, 20.00000000004), (MINIMUM, -24, 19.99999999996))
    assert not condition(replay, *base, *drops, (CURRENT, -2, 20.000000000051), (MINIMUM, -24, 20.000000000049))
    # The three prior sequence numbers must be in [seq - 3, seq].
    for slot in (-3, -2, -1):
        assert condition(replay, *base, *drops, (SEQUENCE, slot, 1521))
        assert not condition(replay, *base, *drops, (SEQUENCE, slot, 1520))
        assert not condition(replay, *base, *drops, (SEQUENCE, slot, 1525))
    # A gap older than seq - 3 shortens the current/difference window.
    assert not condition(replay, *base, *drops, (SEQUENCE, -5, 1518))
    assert condition(replay, *base, (RANGE, -4, -2.0), (RANGE, -1, -2.0), (SEQUENCE, -5, 1518))
    assert condition(replay, *base, *drops, (SEQUENCE, -5, 1518), (RANGE, -4, -2.0), (CURRENT, -5, 200.0))

    # First eligible absolute sequence, and lookup when seq - 24 is missing.
    for end in (864, 865, 2017, 3024):
        window = inputs[:25].copy()
        window['seq_number'] = np.arange(end - 24, end + 1)
        assert condition(at_input(device, window, 25), *base, *drops) == (end >= 865)
    replay = at_input(device, inputs, 48)
    seq = int(replay.input['seq_number'][0])
    shifted_reference = ((SEQUENCE, -24, seq - 23), (MINIMUM, Ellipsis, 0.0))
    assert condition(replay, *base, *drops, *shifted_reference, (MINIMUM, -25, 100.0))
    assert not condition(replay, *base, *drops, *shifted_reference, (MINIMUM, -24, 100.0))

    # Lowering only the newest stored minimum persists it in the next slot.
    for previous in (0.5, 100.0):
        _, debug, state = replay.step(((MINIMUM, -1, previous),))
        expected = min(previous, debug['tran_inA_5min'])
        assert debug['err4_min'] == expected == state[MINIMUM][-1]
    spec, _ = sweep_case(101, 0, False)
    device, inputs = prepare(spec)
    count, output, debug, _, _ = REF.run(device, inputs)
    accepted = (count == 1) & (output[:, 0]['data_type'] != 2) & ((output[:, 0]['errcode'] & 64) == 0)
    trace = debug[accepted, 0]
    current = trace['tran_inA_5min']
    assert np.array_equal(trace['err4_min'], np.minimum.accumulate(current))
    assert trace[289]['err4_min'] < current[1:290].min()
    print('Condition 1 perturbations passed')


def compare(jar, name, spec, start):
    engine, output, debug, count = df.replay(REF, jar, spec, start)
    begin = start or 0
    band = slice(begin, None)
    before_fill = df.before_first_fill(count[band])
    vendor, dbg = output[band], debug[band]
    want = dbg['err4_condi'][:, 1] != 0
    have = engine['relative_loss'] != 0
    cond_diff = before_fill & (want != have)
    vendor_low = (vendor['errcode'] & 4) != 0
    engine_low = (engine['error'] & 4) != 0
    # Independently check the latch wherever conditions 0 and 1 account for it.
    # The shared differential's existing scoring and exclusion are unchanged.
    other_conditions = np.maximum.accumulate(debug['err4_condi'][:, 2:].any(1))[band]
    latch_diff = before_fill & ~other_conditions & (vendor_low != engine_low)
    unsafe = df.withheld_publication(engine, vendor, count[band], before_fill)
    vendor_eligible = ((count[band] > 0) & (vendor['errcode'] == 0)
                       & (vendor['result_glucose'] > 35) & (vendor['result_glucose'] < 505))
    blocked = before_fill & vendor_eligible & engine_low
    for label, diff in (('condition', cond_diff), ('latch', latch_diff),
                        ('error-4 withheld publication', unsafe & vendor_low), ('eligible blocked by error 4', blocked)):
        if diff.any():
            first = int(np.flatnonzero(diff)[0])
            print(f'{name}: {label} at input {begin + first + 1}, seq {engine["seq"][first]} '
                  f'({diff.sum()} records)')
    legacy_exclusion = np.maximum.accumulate(debug['err4_condi'][:, 1:].any(1))[band]
    comparison = df.compare_records(engine, vendor, dbg, count[band], legacy_exclusion, df.MODELLED)
    if comparison.first:
        stage, index = comparison.first
        print(f'{name}: standard comparison first differs at {stage}, input {begin + index + 1}')
    return Counter(
        runs=1, inputs=int(before_fill.sum()), trigger_runs=int((before_fill & want).any()),
        triggers=int((before_fill & want).sum()), condition_mismatches=int(cond_diff.sum()),
        bit4_mismatches=int((before_fill & (vendor_low != engine_low)).sum()), latch_mismatches=int(latch_diff.sum()),
        withheld=int(unsafe.sum()), withheld_bit4=int((unsafe & vendor_low).sum()), blocked_bit4=int(blocked.sum()),
        standard_differing_runs=int(comparison.first is not None),
    ), Counter(vendor['errcode'][unsafe].tolist())


def verify(label, jar, cases):
    counts = Counter()
    withheld_masks = Counter()
    for name, spec, start in cases:
        result, masks = compare(jar, name, spec, start)
        counts.update(result)
        withheld_masks.update(masks)
    print(f'{label}: {dict(counts)}, withheld masks {dict(sorted(withheld_masks.items()))}', flush=True)
    return any(counts[k] for k in ('condition_mismatches', 'latch_mismatches', 'withheld_bit4', 'blocked_bit4'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument('--perturbations', action='store_true')
    modes.add_argument('--targets', action='store_true')
    modes.add_argument('--fixtures', action='store_true')
    modes.add_argument('--seed', type=int, choices=(*SUITES, *HOLDOUTS), action='append')
    args = parser.parse_args()
    if REF.sha256 not in co.KNOWN_REFERENCE:
        parser.error(f'unexpected reference SHA-256: {REF.sha256}')
    print(f'Reference SHA-256: {REF.sha256}', flush=True)
    if args.perturbations:
        perturbations()
        return 0
    jar = df.engine_jar()
    if args.targets:
        cases = []
        for seed, run, onset, _ in TARGETS:
            spec, start = sweep_case(seed, run, SUITES[seed][1])
            cases.extend((f'{seed}/{run} after {after}', spec, after) for after in
                         dict.fromkeys((None, start, onset - 1, onset)))
        return int(verify('targets', jar, cases))
    if args.fixtures:
        return int(verify('fixtures', jar, ((name, spec, None) for name, spec in
                                           (mf.DEVELOPMENT | mf.HOLDOUT).items())))
    failed = False
    for seed in args.seed:
        runs, takeover = (SUITES | HOLDOUTS)[seed]
        failed |= verify(str(seed), jar, islice(sweep_cases(seed, takeover), runs))
    return int(failed)


if __name__ == '__main__':
    raise SystemExit(main())
