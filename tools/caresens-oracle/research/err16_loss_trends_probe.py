"""Isolate the error-16 loss-trend rules in mixed holdouts."""
import argparse
import gzip
from itertools import islice
from pathlib import Path
import struct

from combined_acceptance import mixed_cases
from err4_relative_loss_probe import at_input, prepare
from err16_state_probe import EARLY_PROFILE, PREFIX, Replay
from sc import REF, co, mf, np


TARGETS = ((610701, 16, 1722), (610701, 53, 2014), (610702, 53, 1831), (610702, 58, 2206))
PRIOR_WINDOW = slice(-23, None)
LATCH = 'err16_result_prev'
FIXTURE = Path(mf.OUT) / 'vendor-err16-loss-trends.bin.gz'


def trend_drop(name, reference):
    trend = PREFIX + 'trend_' + name + '_'
    return [(trend + field, PRIOR_WINDOW, -100.0) for field in ('diff', 'ratio')] + [
        (trend + field, Ellipsis, reference) for field in ('max', 'max_prev')]


def check(replay: Replay, changes, conditions, latched):
    output, debug, state = replay.step(changes)
    assert (debug['err16_condi'] @ (1 << np.arange(7))) == conditions, changes
    assert bool(output['errcode'] & 16) == latched, changes
    assert bool(state[LATCH]) == latched, changes


def text(value):
    data = value.encode('ascii')
    return struct.pack('<B', len(data)) + data


def fixture_case(replay, label, variants):
    params = tuple(float(replay.device[field][0]) for field in ('slope100', 'vref', 'eapp'))
    return (text(label) + struct.pack('<fffB', *params, len(variants)) + replay.state.tobytes()
            + replay.input.tobytes() + b''.join(variants))


def fixture_variant(replay, name, changes, conditions, latched):
    check(replay, changes, conditions, latched)
    before = replay.state.view(np.uint8)
    after = before.copy()
    edited = after.view(co.STATE)
    for field, slot, value in changes:
        edited[field][0, slot] = value
    # Encode only changed bytes so the variants share one original vendor checkpoint.
    offsets = np.flatnonzero(before != after)
    replacements = b''.join(struct.pack('<IB', offset, after[offset]) for offset in offsets)
    return text(name) + struct.pack('<BBH', conditions, latched, len(offsets)) + replacements


def holdout_input(seed, run, index):
    spec, _ = next(islice(mixed_cases(seed, run + 1), run, None))
    return at_input(*prepare(spec), index)


def verify_mode_bins(replay):
    for edits, mode, matches in (([(99, 400), (101, 400)], 100, 800),
                                 ([(121, 400), (99, 400)], 100, 400),
                                 ([(105, 800)], 110, 800), ([(-105, 800)], -110, 800)):
        history = np.concatenate([np.full(count, value) for value, count in edits])
        _, _, state = replay.step([(PREFIX + 'smooth', slice(-len(history) - 10, -10), history)])
        sequence = state['accu_seq'].astype(int)
        eligible = (sequence != 0) & (sequence[-1] - sequence <= 864) & np.isfinite(state[PREFIX + 'smooth'])
        assert state[PREFIX + 'trend_mode_value'] == mode
        assert np.isclose(state[PREFIX + 'trend_mode_proportion'][-1], matches / eligible.sum() * 100, atol=1e-10, rtol=0)


def verify():
    fixtures = []
    for seed, run, index in TARGETS:
        replay = holdout_input(seed, run, index)
        label = f'{seed}/{run} input {index}'
        variants = []

        def capture(name, changes, conditions, latched):
            variants.append(fixture_variant(replay, name, changes, conditions, latched))

        assert replay.state[EARLY_PROFILE][0] == 2 and replay.state[LATCH][0] == 0
        capture('unaltered', [], 0, False)
        check(replay, trend_drop('mean', 10000.0), 0, False)
        is_condition2 = (seed, run) == (610702, 58)
        trigger = 4 if is_condition2 else 1
        capture('minimum drop', trend_drop('min', 10000.0), trigger, True)
        capture('mode drop', trend_drop('mode', 10000.0), trigger, True)
        if (seed, run) == (610701, 16):
            capture('prior latch only', [(LATCH, Ellipsis, 1)], 0, True)
            verify_mode_bins(replay)

        proportion = PREFIX + 'trend_mode_proportion'
        capture('mode proportion at boundary', [(proportion, -23, 10.0 + 5e-11)], trigger, True)
        check(replay, [(proportion, -23, 10.0 + 5.1e-11)], 0, False)
        check(replay, [(proportion, -24, 0.0)], 0, False)
        check(replay, [(proportion, -1, np.nan)], trigger, True)
        for suffix in ('diff', 'ratio'):
            threshold = 25 if is_condition2 else 50
            before = trend_drop('mode', 10000.0)
            field = PREFIX + 'trend_mode_' + suffix
            check(replay, [*before, (field, -1, 5e-11 - threshold)], trigger, True)
            check(replay, [*before, (field, -1, 5.1e-11 - threshold)], 0, False)

        # Keep the other metrics above the required drop, then weaken only one slot.
        qualifying = trend_drop('min', 10000.0) + trend_drop('mean', 10000.0)
        if is_condition2:
            metrics = (('min_diff', 20), ('min_ratio', 20), ('mean_diff', 35), ('mean_ratio', 35))
        else:
            metrics = (('min_diff', 50), ('min_ratio', 40), ('mean_diff', 50), ('mean_ratio', 50))
        for field, threshold in metrics:
            name = PREFIX + 'trend_' + field
            for profile in (0, 1, 2):
                before = [*qualifying, (EARLY_PROFILE, Ellipsis, profile)]
                for epsilon, passes in ((0.0, True), (5e-11, True), (5.1e-11, False), (np.nan, False)):
                    output, debug, _ = replay.step([*before, (name, -1, epsilon - threshold)])
                    assert bool(debug['err16_condi'][2 if is_condition2 else 0]) == passes, (label, field, epsilon)
                    if not passes:
                        assert not (output['errcode'] & 16), (label, field, epsilon)

        field = PREFIX + 'trend_min_ratio'
        hit = 5 if is_condition2 else 1
        check(replay, [*qualifying, (field, -24, 0.0)], hit, True)
        capture('weak oldest included slot', [*qualifying, (field, -23, 0.0)], 0, False)
        strong_current = trend_drop('min', 10000.0)
        weak_current = trend_drop('min', 99.0)
        check(replay, strong_current, trigger, True)
        check(replay, weak_current, 0, False)
        _, profile100, _ = replay.step([*qualifying, (EARLY_PROFILE, Ellipsis, 100), (field, -1, 0.0)])
        assert profile100['err16_condi'][2 if is_condition2 else 0]
        fixtures.append(fixture_case(replay, label, variants))
        print(f'{label}: verified condition {2 if is_condition2 else 0} mode, minimum trend, rounding, window and latch')

    replay = holdout_input(610701, 16, 1752)
    variants = [fixture_variant(replay, 'natural onset', [], 5, True)]
    for field in ('diff', 'ratio'):
        mode = PREFIX + 'trend_mode_' + field
        check(replay, [(mode, -23, 5e-11 - 50.0)], 5, True)
        variants.append(fixture_variant(replay, f'mode {field} below threshold', [(mode, -23, 5.1e-11 - 50.0)], 4, True))
    fixtures.append(fixture_case(replay, '610701/16 input 1752', variants))
    print('610701/16 input 1752: verified the later natural condition-0 onset through the mode')

    replay = holdout_input(610711, 11, 4293)
    slope = PREFIX + 'trend_min_slope2'
    fit = PREFIX + 'trend_min_rsq2'
    variants = [fixture_variant(replay, 'natural onset', [], 1, True)]
    for profile in (5, 6):
        before = [(EARLY_PROFILE, Ellipsis, profile)]
        for sign in (-1.0, 1.0):
            check(replay, [*before, (slope, -23, sign * (6.0 - 5.1e-11))], 1, True)
            check(replay, [*before, (slope, -23, sign * (6.0 - 5e-11))], 0, False)
        check(replay, [*before, (fit, -23, 0.9 + 5e-11)], 1, True)
        variants.append(fixture_variant(replay, f'profile {profile} fit below threshold',
                                        [*before, (fit, -23, 0.9 + 4.9e-11)], 0, False))
    fixtures.append(fixture_case(replay, '610711/11 input 4293', variants))
    print('610711/11 input 4293: verified the flat, high-R² condition-0 branch for profiles 5 and 6')
    return fixtures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--write-fixture', action='store_true')
    args = parser.parse_args()
    if REF.sha256 not in co.KNOWN_REFERENCE:
        parser.error(f'unexpected reference SHA-256: {REF.sha256}')
    fixtures = verify()
    if args.write_fixture:
        FIXTURE.write_bytes(gzip.compress(struct.pack('<I', len(fixtures)) + b''.join(fixtures), mtime=0))
        print(f'Wrote {len(fixtures)} replay cases with vendor checkpoints to {FIXTURE.name}')


if __name__ == '__main__':
    main()
