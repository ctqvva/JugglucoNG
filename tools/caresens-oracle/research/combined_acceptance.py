"""Audit every measured output, including raw masks and both publication gates."""
import argparse
from collections import Counter, defaultdict
import random

from sc import REF, co, mf, np
import differential as df
from publication_audit import SUITES
import stress


def scenarios(args, jar):
    if args.suite == 'stress':
        for name in stress.NAMES:
            seq, time, adc, temp = stress.base()
            recs = co.records(seq, time, stress.tf(name, adc, 500, 700).astype('u2'), temp)
            device = co.default_device()
            count, out, debug, _, _ = REF.run(device, recs)
            params = tuple(float(device[key][0]) for key in ('slope100', 'vref', 'eapp'))
            yield name, None, (df.run_engine(jar, params, recs), out, debug, count)
    elif args.suite == 'fixtures':
        for name, spec in (mf.DEVELOPMENT | mf.HOLDOUT).items():
            yield name, None, df.replay(REF, jar, spec, trace_slots=True)
    else:
        seed = int(args.suite)
        runs, takeover = SUITES.get(seed, (60, False))
        rng = random.Random(seed)
        for run in range(runs if args.runs is None else args.runs):
            spec = df.random_spec(rng, clock_fill=args.clock_fill)
            start = rng.randrange(2, spec['readings'] - 10) if takeover else None
            if args.run is None or run == args.run:
                yield f'{seed}/{run}', start, df.replay(REF, jar, spec, start, trace_slots=True)


def key_counts(counter, vendor, engine, where):
    encoded = vendor[where].astype(int) * 65536 + engine[where].astype(int)
    keys, counts = np.unique(encoded, return_counts=True)
    counter.update({(int(key // 65536), int(key % 65536)): int(n) for key, n in zip(keys, counts)})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('suite', help='sweep seed, fixtures or stress')
    parser.add_argument('--clock-fill', action='store_true')
    parser.add_argument('--runs', type=int)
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
    for name, start, (actual, slots, traces, count) in scenarios(args, jar):
        begin = start or 0
        band = slice(begin, None)
        o = df.measured_outputs(slots, count)[band]
        g = df.measured_outputs(traces, count)[band]
        known_exception = df.error4_exclusions(slots, traces, count)[band]
        historical_exception = np.maximum.accumulate(df.measured_outputs(traces, count)['err4_condi'][:, 1:].any(1))[band]
        count = count[band]
        result = df.compare_records(actual, o, g, count, known_exception, df.MODELLED, continue_after_fill=True)
        summary.update(runs=1, inputs=len(count), multi_output=result.after_fill,
                       synthesized=int(np.maximum(count.astype(int) - 1, 0).sum()),
                       post_fill=result.post_fill, inexact=result.inexact,
                       bit4_exclusion=result.excluded_error4, old_bit4_exclusion=int(historical_exception.sum()))
        v, a = o['errcode'], actual['error']
        vendor_keys, vendor_counts = np.unique(v, return_counts=True)
        vendor_masks.update({int(key): int(n) for key, n in zip(vendor_keys, vendor_counts)})
        bits = np.array(df.BITS)
        missing += (((v & ~a)[:, None] & bits) != 0).sum(axis=0)
        extra += (((a & ~v)[:, None] & bits) != 0).sum(axis=0)
        scored += result.scored_mismatches
        mismatched = v != a
        key_counts(raw, v, a, mismatched)
        if mismatched.any():
            i = np.flatnonzero(mismatched)[0]
            print(f'{name} first raw mask difference: input {i + begin + 1}, '
                  f'sequence {o["seq_number_final"][i]}, masks ({v[i]}, {a[i]}), '
                  f'error-2 conditions {g["err2_condi"][i].tolist()}, '
                  f'error-4 conditions {g["err4_condi"][i].tolist()}')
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
    return int(bool(first_stages))


if __name__ == '__main__':
    raise SystemExit(main())
