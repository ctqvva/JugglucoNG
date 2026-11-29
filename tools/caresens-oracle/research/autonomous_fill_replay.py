"""Compare measured outputs, accumulator states and detector conditions after autonomous fills."""
import argparse
import random

from sc import REF, co, mf, np, scenarios
import differential as df


FIXTURES = ('clock-fill-boundaries', 'clock-fill-before-relative-loss',
            'holdout-clock-fill-day-seven', 'holdout-clock-fill-early-jitter')
STATE_FIELDS = {
    'initial_sum': 'sum_curr_for_init_value',
    'initial_count': 'sum_curr_cnt_for_init_value',
    'reference_sum': 'sum_curr_for_mdc',
    'reference_count': 'sum_curr_cnt_for_mdc',
    'accepted_count': 'idx',
    'fill_offset': 'cumul_sum',
    'timing_seq': 'err32_prev_seq',
}


def compare(jar, name, spec):
    p = dict(scenarios.DEFAULTS, **spec)
    parameters = tuple(p[k] for k in ('slope100', 'vref', 'eapp'))
    device = co.default_device()
    for field, value in zip(('slope100', 'vref', 'eapp'), parameters):
        device[field] = value
    inputs = co.records(*scenarios.generate(**spec))
    count, output, debug, _, snapshots = REF.run(device, inputs, snapshots=True)
    indexes = np.arange(len(inputs))
    slot = np.maximum(count, 1) - 1
    vendor, debug = output[indexes, slot], debug[indexes, slot]
    actual = df.run_engine(jar, parameters, inputs)
    after_fill = np.cumsum(count > 1) != 0
    accepted = (count != 0) & (vendor['data_type'] != 2) & ((vendor['errcode'] & 64) == 0)
    if not after_fill.any():
        return 0, 0, 0, 0, 0, 0
    expected = {key: snapshots[field] for key, field in STATE_FIELDS.items()}
    expected['absolute_loss'] = debug['err4_condi'][:, 0]
    expected['relative_loss'] = debug['err4_condi'][:, 1]
    for label, field in (('delay_conditions', 'err4_delay_condi'), ('error16_conditions', 'err16_condi')):
        bits = 1 << np.arange(debug[field].shape[1])
        expected[label] = debug[field] @ bits
    failed = False
    for field, values in expected.items():
        relevant = after_fill if field in STATE_FIELDS else after_fill & accepted
        diff = relevant & ~np.isclose(actual[field], values, atol=1e-9, rtol=0, equal_nan=True)
        if diff.any():
            i = int(np.flatnonzero(diff)[0])
            print(f'{name}: {field} differs at input {i + 1}, raw seq {inputs[i]["seq_number"]}: '
                  f'{actual[field][i]} vs {values[i]} ({diff.sum()} inputs)')
            failed = True
    other = np.maximum.accumulate(debug['err4_condi'][:, 1:].any(1))
    result = df.compare_records(actual, vendor, debug, count, other, df.MODELLED, continue_after_fill=True)
    if result.first:
        print(f'{name}: differential failure at {result.first[0]}, input {result.first[1] + 1}')
        failed = True
    low_diff = after_fill & (((actual['error'] ^ vendor['errcode']) & 4) != 0)
    pending_low = np.maximum.accumulate(debug['err4_condi'][:, 2:].any(1))
    if (low_diff & ~pending_low).any():
        print(f'{name}: bit 4 differs without a condition 2–4 onset')
        failed = True
    withheld = df.withheld_publication(actual, vendor, count, after_fill)
    if withheld.any():
        masks, counts = np.unique(vendor['errcode'][withheld], return_counts=True)
        print(f'{name}: post-fill publication gaps by vendor mask {dict(zip(masks.tolist(), counts.tolist()))}')
    return (int((count > 1).sum()), int(after_fill.sum()), int(failed), int(withheld.sum()),
            int((after_fill & ((vendor['errcode'] & 16) != 0)).sum()), int(low_diff.sum()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--seed', type=int, help='use an independent randomized clock-fill sweep')
    parser.add_argument('--runs', type=int, default=40)
    args = parser.parse_args()
    if REF.sha256 not in co.KNOWN_REFERENCE:
        parser.error(f'unexpected reference SHA-256: {REF.sha256}')
    jar = df.engine_jar()
    if args.seed is None:
        fixtures = mf.DEVELOPMENT | mf.HOLDOUT
        cases = ((name, fixtures[name]) for name in FIXTURES)
    else:
        rng = random.Random(args.seed)
        cases = ((f'run {i}', df.random_spec(rng, clock_fill=True)) for i in range(args.runs))
    totals = np.zeros(6, dtype=int)
    for name, spec in cases:
        totals += compare(jar, name, spec)
    fills, inputs, failures, withheld, bit16, bit4_diff = totals
    print(f'{fills} fills, {inputs} inputs from first fill onward, {failures} failing runs, '
          f'{withheld} vendor-withheld inputs eligible in engine, {bit16} vendor bit-16 outputs after filling')
    print(f'{bit4_diff} raw bit-4 differences after filling')
    return int(failures != 0)


if __name__ == '__main__':
    raise SystemExit(main())
