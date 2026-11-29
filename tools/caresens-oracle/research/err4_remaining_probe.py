"""Reproduce the remaining error-4 rules using the pinned black-box oracle."""
import argparse
from collections import Counter
from itertools import islice
import random

from sc import REF, co, mf, np
from craft import adc_for
import differential as df
from err4_relative_loss_probe import CURRENT, MINIMUM, RANGE, SEQUENCE, at_input, prepare
from err16_state_probe import Replay
from publication_audit import SUITES
from stress import base as stress_base


MIN_DIFF = 'err4_min_diff_prev'
GLUCOSE = 'err_glu_arr'
DELAY = 'err4_delay_flag_arr'


def clock_case(seed, index):
    rng = random.Random(seed)
    specs = (df.random_spec(rng, clock_fill=True) for _ in range(index + 1))
    return next(islice(specs, index, None))


def flags(replay, *changes):
    return tuple(replay.step(changes)[1]['err4_condi'][2:].tolist())


def dropped_slots(replay, field, ages, value):
    history = np.zeros_like(replay.state[field][0])
    history[-np.asarray(ages)] = value
    return field, Ellipsis, history


def perturbations():
    dev, records = prepare(clock_case(20808, 24))
    assert flags(at_input(dev, records, 35)) == (0, 1, 1)
    replay = at_input(dev, records, 41)
    assert flags(replay) == (1, 1, 1)
    seq = int(replay.input['seq_number'][0])
    dense = replay.state[SEQUENCE][0].copy()
    dense[-60:] = np.arange(seq - 60, seq)
    base = ((SEQUENCE, Ellipsis, dense), (CURRENT, Ellipsis, 0.1),
            (MINIMUM, Ellipsis, 10.0), (MIN_DIFF, Ellipsis, 0.0),
            (GLUCOSE, Ellipsis, 0.0), (RANGE, Ellipsis, -2.0), (DELAY, Ellipsis, 1))

    # All three tests share the final-sequence gate, regardless of accepted count.
    for end in (864, 865):
        shifted = records[:41].copy()
        shifted['seq_number'] = shifted['seq_number'].astype(int) + end - seq
        assert flags(at_input(dev, shifted, 41)) == (int(end == 865),) * 3
    assert flags(replay, *base, ('idx', Ellipsis, 400)) == (1, 1, 1)
    for age in (1, 2, 3):
        assert flags(replay, *base, (SEQUENCE, -age, seq - 3)) == (1, 1, 1)
        assert flags(replay, *base, (SEQUENCE, -age, seq - 4)) == (0, 0, 0)

    # Last 11 steps for conditions 2/3 and last 9 for condition 4.
    for age in (9, 10, 11, 12):
        expected = (int(age > 11), int(age > 11), int(age > 9))
        assert flags(replay, *base, (CURRENT, -age, 11.0)) == expected
    for oldest in (8, 9, 10, 11):
        sequence = dense.copy()
        # An older prefix ending before the window is irrelevant to sample count.
        sequence[:-oldest] = np.maximum(sequence[:-oldest].astype(int) - 16, 0)
        assert flags(replay, *base, (SEQUENCE, Ellipsis, sequence)) == (int(oldest >= 9), int(oldest >= 9), 1)
    sparse = dense.copy()
    sparse[-60:-6] -= 10
    assert flags(replay, *base, (SEQUENCE, Ellipsis, sparse)) == (0, 0, 0)
    sparse = dense.copy()
    sparse[-60:-7] -= 10
    assert flags(replay, *base, (SEQUENCE, Ellipsis, sparse)) == (0, 0, 1)

    # A missing boundary sequence moves the reference one accepted slot back.
    for age, suppressed in ((24, (0, 1, 0)), (36, (1, 0, 1))):
        assert flags(replay, *base, (MINIMUM, -age, 0.0)) == suppressed
        missing = dense.copy()
        missing[:-age + 1] = np.maximum(missing[:-age + 1].astype(int) - 1, 0)
        assert flags(replay, *base, (SEQUENCE, Ellipsis, missing), (MINIMUM, -age, 0.0)) == suppressed
        assert flags(replay, *base, (SEQUENCE, Ellipsis, missing), (MINIMUM, -age + 1, 0.0)) == (1, 1, 1)
    for limit, at_limit, above in ((3.0, (1, 1, 1), (1, 0, 1)),
                                   (5.0, (1, 0, 1), (0, 0, 0))):
        assert flags(replay, *base, (CURRENT, -1, limit)) == at_limit
        assert flags(replay, *base, (CURRENT, -1, limit + 1e-11)) == above

    # Condition 2 counts a strict decrease in the cumulative minimum.
    for first, count, want in ((11, 6, 1), (12, 5, 1), (12, 6, 0), (18, 6, 0), (19, 6, 1)):
        change = dropped_slots(replay, MIN_DIFF, range(first, first + count), -1e-11)
        assert flags(replay, *base, change) == (want, 1, 1)

    # Condition 4 uses one strict drop anywhere from age 0 through age 23.
    current = replay.step()[1]['tran_inA_5min']
    for age in (0, 1, 23, 24):
        for value in (-1.00000000001, -1.0):
            change = (dropped_slots(replay, RANGE, [age], value) if age else
                      (CURRENT, -1, current - value))
            assert flags(replay, *base, (RANGE, Ellipsis, 0.0), change) == (
                1, 1, int(age <= 23 and value < -1.0),
            )
    # Rounded current glucose is -15 in this capture. Sum includes it.
    for total in (199.99999999999, 200.0):
        assert flags(replay, *base, (GLUCOSE, -1, total + 15.0)) == (1, 1, int(total < 200))
    assert flags(replay, *base, (GLUCOSE, -1, np.nan)) == (1, 1, 0)
    assert flags(replay, *base, (GLUCOSE, -10, np.nan)) == (1, 1, 1)
    for age in (2, 9, 10):
        assert flags(replay, *base, (DELAY, -age, 0)) == (1, 1, int(age > 9))
    # Both inputs emit type 4 from noise. Only the one with the independent
    # raw delay flag can trigger condition 4.
    for amplitude, expected in ((1.0, 0), (1.6, 1)):
        stronger = replay.input.copy()
        raw_currents = 3 + amplitude * np.tile([1.0, -1.0], 15)
        stronger['workout'] = np.rint(
            (raw_currents / 100 + float(dev['eapp'][0])) * 40950 / float(dev['vref'][0]),
        ).astype('u2')
        out, debug, _ = Replay(dev, replay.state, stronger).step((
            *base, ('err1_i_sse_d_mean4h', Ellipsis, 10.0),
        ))
        assert debug['tran_inA_5min'] <= 5.0 and out['result_glucose'] < 200.0
        assert debug['err1_random_noise_temp_break'] and out['data_type'] == 4
        assert debug['err4_delay_flag'] == debug['err4_condi'][4] == expected

    # Each condition can start bit 4 with every other condition and the
    # prior latch clear.
    clear_ranges = (RANGE, Ellipsis, 0.0)
    no_24_step_reference = (MINIMUM, -24, 0.0)
    no_36_step_reference = (MINIMUM, -36, 0.0)
    for condition, changes in (
        (2, (clear_ranges, no_36_step_reference)),
        (3, (clear_ranges, no_24_step_reference)),
        (4, (no_36_step_reference, dropped_slots(replay, MIN_DIFF, range(12, 18), -0.1),
             dropped_slots(replay, RANGE, [23], -2.0))),
    ):
        result, debug, _ = replay.step((*base, ('err4_result_prev', Ellipsis, 0), *changes))
        assert np.flatnonzero(debug['err4_condi']).tolist() == [condition]
        assert result['errcode'] & 4

    # Vary the candidate device fields against all three active conditions.
    for field in ('err345_seq4', 'err345_seq5', 'err345_min', 'err345_filtered',
                  'err345_md', 'err345_n_md', 'err345_range', 'err345_n_range'):
        for value in (0, 100):
            changed = dev.copy()
            changed[field] = value
            assert flags(Replay(changed, replay.state, replay.input)) == (1, 1, 1)
    print('Condition 2–4 onset, thresholds, history windows, missing reference and device probes passed')


def compare(jar, name, data, start=None):
    engine, output, debug, count = data
    begin = start or 0
    want = debug[begin:]['err4_condi'].astype(bool)
    vendor = output[begin:]
    count = count[begin:]
    have = (engine['loss_conditions'][:, None] & (1 << np.arange(5))) != 0
    vendor_bit4, engine_bit4 = (vendor['errcode'] & 4) != 0, (engine['error'] & 4) != 0
    vendor_ok, engine_ok = df.publication_eligibility(engine, vendor, count)
    comparison = Counter(inputs=len(count), fills=int((count > 1).sum()), bit4=int(vendor_bit4.sum()))
    for bit in range(5):
        comparison[f'C{bit}'] = int(want[:, bit].sum())
    diffs = {f'C{bit}_diff': want[:, bit] != have[:, bit] for bit in range(5)}
    diffs.update(bit4_diff=vendor_bit4 != engine_bit4,
                 err4_withheld=engine_ok & ~vendor_ok & vendor_bit4,
                 err4_suppressed=vendor_ok & ~engine_ok & engine_bit4)
    for label, bad in diffs.items():
        comparison[label] = int(bad.sum())
        if bad.any():
            i = int(np.flatnonzero(bad)[0])
            print(f'{name}: {label} at input {begin+i+1}, final sequence {engine["seq"][i]} '
                  f'({bad.sum()} records), vendor {want[i].astype(int).tolist()}, engine {have[i].astype(int).tolist()}')
    return comparison


def verify(jar, suite, runs, clock_fill, takeover):
    totals = Counter()
    if suite == 'targets':
        spec = clock_case(20808, 24)
        for start in (None, 34, 35, 40, 41, 49, 1305, 1306):
            totals.update(compare(jar, f'20808/24 after {start}',
                                  df.replay(REF, jar, spec, start), start))
    elif suite == 'fixtures':
        for name, spec in (mf.DEVELOPMENT | mf.HOLDOUT).items():
            totals.update(compare(jar, name, df.replay(REF, jar, spec)))
    elif suite == 'plateaus':
        device = co.default_device()
        params = tuple(float(device[key][0]) for key in ('slope100', 'vref', 'eapp'))
        for begin, temperature in ((825, 32.0), (911, 34.0), (1250, 38.0)):
            for level in (-0.1, 0.14, 0.31, 0.73):
                seq, time, adc, temp = stress_base()
                end = begin + 80
                adc[begin:end] = adc_for(level)
                adc[begin:end, ::6] = adc_for(level + 0.9)
                temp[begin:end] = temperature
                inputs = co.records(seq, time, adc, temp)
                count, out, debug, _, snaps = REF.run(device, inputs, snapshots=True)
                for start in (None, begin + 11, end - 1):
                    initial = None if start is None else snaps[start - 1:start]
                    engine = df.run_engine(jar, params, inputs[start or 0:], initial)
                    totals.update(compare(jar, f'plateau/{begin}/{level} after {start}', (
                        engine, df.measured_outputs(out, count), df.measured_outputs(debug, count), count,
                    ), start))
    else:
        seed = int(suite)
        rng = random.Random(seed)
        default_runs, default_takeover = SUITES.get(seed, (100, False))
        for index in range(default_runs if runs is None else runs):
            spec = df.random_spec(rng, clock_fill=clock_fill)
            start = rng.randrange(2, spec['readings'] - 10) if takeover or default_takeover else None
            totals.update(compare(jar, f'{seed}/{index}', df.replay(REF, jar, spec, start), start))
    print(f'{suite}: {dict(totals)}')
    return any(value for key, value in totals.items() if key.endswith('_diff') or key.startswith('err4_'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--perturbations', action='store_true')
    parser.add_argument('--suite', action='append', help='targets, fixtures, plateaus, or a sweep seed')
    parser.add_argument('--runs', type=int)
    parser.add_argument('--clock-fill', action='store_true')
    parser.add_argument('--takeover', action='store_true')
    args = parser.parse_args()
    if REF.sha256 not in co.KNOWN_REFERENCE:
        parser.error(f'unexpected reference SHA-256: {REF.sha256}')
    if args.perturbations:
        perturbations()
    if args.suite:
        jar = df.engine_jar()
        return int(any([verify(jar, suite, args.runs, args.clock_fill, args.takeover) for suite in args.suite]))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
