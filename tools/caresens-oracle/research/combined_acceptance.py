"""Audit every measured output, including raw masks and both publication gates."""
import argparse
import json
from pathlib import Path
from collections import Counter, defaultdict
import random

from sc import REF, co, mf, np
import differential as df
from publication_audit import SUITES
import stress


def mixed_cases(seed, runs):
    """New high-signal runs with noise, dropouts, repeated fills and late decay."""
    rng = random.Random(seed)
    for index in range(runs):
        spec = df.random_spec(rng, clock_fill=True)
        spec.update(
            readings=rng.choice((2500, 4320)), start=rng.choice((1, 30, 300)),
            lo=70, hi=230, noise=rng.choice((12, 35, 70, 110)),
            dropout_permille=rng.choice((1, 3, 6)), dropout_min=2, dropout_max=12,
            gap_permille=rng.choice((0, 3, 7)), gap_max=rng.choice((1, 2, 8)),
            jitter=rng.choice((0, 7, 25)), spike_permille=rng.choice((0, 5, 12)),
            decay=rng.choice((0.4, 0.6, 0.8)), stress_at=rng.randrange(570, 960),
            stress_len=rng.choice((40, 140, 220)), stress_mode=rng.choice(('high3', 'sat')),
            clock_jump_at=rng.randrange(150, 480), clock_jump=rng.choice((240, 480, 900)),
            clock_jump2_at=rng.randrange(1750, 2120), clock_jump2=rng.choice((240, 600, 1000)),
        )
        start = rng.randrange(spec['stress_at'] - 15, spec['stress_at'] + spec['stress_len']) if index % 3 == 1 else None
        yield spec, start


def scenarios(args, jar):
    if args.suite == 'stress':
        for name in stress.NAMES:
            seq, time, adc, temp = stress.base()
            recs = co.records(seq, time, stress.tf(name, adc, 500, 700).astype('u2'), temp)
            device = co.default_device()
            count, out, debug, _, _ = REF.run(device, recs)
            params = tuple(float(device[key][0]) for key in ('slope100', 'vref', 'eapp'))
            yield name, None, (df.run_engine(jar, params, recs), df.measured_outputs(out, count),
                               df.measured_outputs(debug, count), count)
    elif args.suite == 'fixtures':
        for name, spec in (mf.DEVELOPMENT | mf.HOLDOUT).items():
            yield name, None, df.replay(REF, jar, spec)
    else:
        seed = int(args.suite)
        runs, takeover = SUITES.get(seed, (60, False))
        rng = random.Random(seed)
        runs = runs if args.runs is None else args.runs
        def standard_cases():
            for _ in range(runs):
                spec = df.random_spec(rng, clock_fill=args.clock_fill)
                start = rng.randrange(2, spec['readings'] - 10) if takeover else None
                yield spec, start

        cases = mixed_cases(seed, runs) if args.mixed else standard_cases()
        for run, (spec, start) in enumerate(cases):
            if args.run is None or run == args.run:
                yield f'{seed}/{run}', start, df.replay(REF, jar, spec, start)


def key_counts(counter, vendor, engine, where):
    encoded = vendor[where].astype(int) * 65536 + engine[where].astype(int)
    keys, counts = np.unique(encoded, return_counts=True)
    counter.update({(int(key // 65536), int(key % 65536)): int(n) for key, n in zip(keys, counts)})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('suite', help='sweep seed, fixtures or stress')
    parser.add_argument('--clock-fill', action='store_true')
    parser.add_argument('--mixed', action='store_true', help='generate mixed stress and clock-fill holdouts')
    parser.add_argument('--runs', type=int)
    parser.add_argument('--json', type=Path, help='write the complete acceptance summary as JSON')
    parser.add_argument('--run', type=int, help='single run index within a seeded suite')
    args = parser.parse_args()
    if REF.sha256 not in co.KNOWN_REFERENCE:
        parser.error(f'unexpected reference SHA-256: {REF.sha256}')
    jar = df.engine_jar()
    summary, raw, withheld, suppressed, vendor_masks = (Counter() for _ in range(5))
    first_stages = Counter()
    missing = np.zeros(len(df.BITS), dtype=int)
    extra = missing.copy()
    scored = missing.copy()
    glucose = defaultdict(list)
    maximum_glucose_difference = 0.0
    for name, start, (actual, output, debug, count) in scenarios(args, jar):
        begin = start or 0
        band = slice(begin, None)
        o, g = output[band], debug[band]
        count = count[band]
        result = df.compare_records(actual, o, g, count, df.MODELLED, continue_after_fill=True)
        accepted = (count > 0) & (o['data_type'] != 2) & ((o['errcode'] & 64) == 0)
        delay_diffs = actual['signal_delay_flags'] ^ (g['err4_delay_flag'] | (g['err2_delay_flag'] << 1))
        conditions16 = g['err16_condi'] @ (1 << np.arange(7))
        condition16_diffs = accepted & (conditions16 != actual['error16_conditions'])
        exact = accepted & (actual['exact'] == 1)
        glucose_diffs = exact & ~np.isclose(actual['glucose'], o['result_glucose'], rtol=0, atol=1e-7, equal_nan=True)
        finite_glucose = exact & np.isfinite(actual['glucose']) & np.isfinite(o['result_glucose'])
        if finite_glucose.any():
            maximum_glucose_difference = max(maximum_glucose_difference, float(np.max(np.abs(
                actual['glucose'][finite_glucose] - o['result_glucose'][finite_glucose]))))
        summary.update(runs=1, inputs=len(count), multi_output=result.after_fill,
                       synthesized=int(np.maximum(count.astype(int) - 1, 0).sum()),
                       post_fill=result.post_fill, inexact=result.inexact,
                       rejected=int((o['data_type'] == 2).sum()),
                       high_delay=int(g['err2_delay_flag'].sum()), low_delay=int(g['err4_delay_flag'].sum()),
                       noise_delay=int(g['err1_random_noise_temp_break'].sum()),
                       noise_delay_diff=int((accepted & (actual['noise_break'] != g['err1_random_noise_temp_break'])).sum()),
                       glucose_compared=int(exact.sum()), glucose_diff=int(glucose_diffs.sum()),
                       error16_conditions=int(np.count_nonzero(accepted & (conditions16 != 0))),
                       error16_condition_diff=int(condition16_diffs.sum()),
                       high_delay_diff=int((accepted & ((delay_diffs & 2) != 0)).sum()),
                       low_delay_diff=int((accepted & ((delay_diffs & 1) != 0)).sum()),
                       type_diff=int((actual['type'] != o['data_type']).sum()),
                       trend_diff=int((accepted & (actual['exact'] == 1) & ~np.isclose(
                           actual['trend'], o['trendrate'], rtol=0, atol=1e-7, equal_nan=True)).sum()))
        v, a = o['errcode'], actual['error']
        vendor_keys, vendor_counts = np.unique(v, return_counts=True)
        vendor_masks.update({int(key): int(n) for key, n in zip(vendor_keys, vendor_counts)})
        bits = np.array(df.BITS)
        missing += (((v & ~a)[:, None] & bits) != 0).sum(axis=0)
        extra += (((a & ~v)[:, None] & bits) != 0).sum(axis=0)
        scored += result.scored_mismatches
        mismatched = v != a
        key_counts(raw, v, a, mismatched)
        if condition16_diffs.any():
            i = np.flatnonzero(condition16_diffs)[0]
            print(f'{name} first error-16 trigger difference: input {i + begin + 1}, '
                  f'sequence {o["seq_number_final"][i]}, condition masks '
                  f'({conditions16[i]}, {actual["error16_conditions"][i]})')
        if mismatched.any():
            i = np.flatnonzero(mismatched)[0]
            print(f'{name} first raw mask difference: input {i + begin + 1}, '
                  f'sequence {o["seq_number_final"][i]}, masks ({v[i]}, {a[i]}), '
                  f'error-2 conditions {g["err2_condi"][i].tolist()}, '
                  f'error-4 conditions {g["err4_condi"][i].tolist()}, '
                  f'error-16 conditions vendor {g["err16_condi"][i].tolist()}, '
                  f'engine mask {actual["error16_conditions"][i]}')
        vendor_ok, engine_ok = df.publication_eligibility(actual, o, count)
        for label, where, tally, values in (
            ('withheld', engine_ok & ~vendor_ok, withheld, actual['glucose']),
            ('suppressed', vendor_ok & ~engine_ok, suppressed, o['result_glucose']),
        ):
            if not where.any():
                continue
            key_counts(tally, v, a, where)
            pairs = Counter()
            key_counts(pairs, v, a, where)
            summary[f'{label}_runs'] += 1
            glucose[label].extend(values[where].tolist())
            indices = np.flatnonzero(where)
            print(f'{name} {label}: {dict(sorted(pairs.items()))}, input {indices[0] + begin + 1}–'
                  f'{indices[-1] + begin + 1}, eligible glucose {values[where].min():.6f}–{values[where].max():.6f}')
        if result.first:
            field, i = result.first
            first_stages[field] += 1
            print(f'{name} first difference: {field}, input {i + begin + 1}, '
                  f'sequence {o["seq_number_final"][i]}, masks ({v[i]}, {a[i]}), '
                  f'noise vendor ({g["err1_result"][i]}, {g["err1_result_TD"][i]}, '
                  f'{g["err1_random_noise_temp_break"][i]}), engine ({actual["noise_result"][i]}, '
                  f'{actual["noise_td"][i]}, {actual["noise_break"][i]})')
    print(dict(summary))
    print(f'First scored differences by stage: {dict(first_stages)}')
    print(f'Vendor masks: {dict(sorted(vendor_masks.items()))}')
    print(f'Raw differing (vendor, engine) masks: {dict(sorted(raw.items()))}')
    print(f'Bits: {df.BITS}\nVendor-only: {missing.tolist()}\nEngine-only: {extra.tolist()}\nScored: {scored.tolist()}')
    for label, tally in (('withheld', withheld), ('suppressed', suppressed)):
        values = glucose[label]
        span = f', eligible glucose {min(values):.6f}–{max(values):.6f}' if values else ''
        print(f'{label}: {sum(tally.values())}, mask pairs {dict(sorted(tally.items()))}{span}')
    failures = ('inexact', 'error16_condition_diff', 'noise_delay_diff', 'high_delay_diff',
                'low_delay_diff', 'type_diff', 'glucose_diff', 'trend_diff')
    failed = bool(first_stages or raw or withheld or suppressed or any(summary[key] for key in failures))
    print(f'Maximum absolute glucose difference: {maximum_glucose_difference:.17g} mg/dL')
    if args.json:
        args.json.write_text(json.dumps(dict(
            reference_sha256=REF.sha256, summary=dict(summary), first_stages=dict(first_stages),
            vendor_masks=dict(sorted(vendor_masks.items())),
            raw_mask_differences=[dict(vendor=v, engine=e, count=n) for (v, e), n in sorted(raw.items())],
            bits=df.BITS, vendor_only=missing.tolist(), engine_only=extra.tolist(), scored=scored.tolist(),
            withheld=sum(withheld.values()), suppressed=sum(suppressed.values()),
            maximum_absolute_glucose_difference=maximum_glucose_difference, passed=not failed,
        ), indent=2) + '\n')
    return int(failed)


if __name__ == '__main__':
    raise SystemExit(main())
