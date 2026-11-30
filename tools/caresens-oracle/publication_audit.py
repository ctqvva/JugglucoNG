#!/usr/bin/env python3
"""Export vendor-withheld, open-engine-eligible records from the PR #1041 sweep."""
import argparse
from collections import Counter
import csv
from pathlib import Path
import random

import numpy as np

import caresens_oracle as co
import differential as df


# The same six suites and call order as the published differential results.
SUITES = {101: (300, False), 202: (300, False), 7: (150, True), 8: (150, True),
          303: (100, False), 9: (50, True)}
FIELDS = (
    'seed', 'run', 'takeover_after', 'input', 'seq', 'vendor_mask', 'engine_mask',
    'vendor_glucose', 'engine_glucose', 'vendor_type', 'engine_type',
    'err1_result', 'noise_break', 'err1_onset_input', 'err1_onset_seq',
    'err1_onset_result', 'err1_onset_noise_break', 'err1_onset_td', 'err1_onset_td_conditions',
    'err4_onset_input', 'err4_onset_seq', 'err4_onset_current',
    'err4_onset_conditions', 'err4_current_conditions', 'err2_conditions', 'err8_conditions',
)


def conditions(flags):
    return '+'.join(str(index) for index in np.flatnonzero(flags))


def episode_onsets(output, bit):
    active = (output['errcode'] & bit) != 0
    consecutive = np.r_[False, np.diff(output['seq_number_final'].astype(int)) == 1]
    start = active & ~(np.r_[False, active[:-1]] & consecutive)
    return np.where(active, np.maximum.accumulate(np.where(start, np.arange(len(active)), -1)), -1)


def audit_run(ref, jar, seed, run, spec, start):
    engine, output, debug, count = df.replay(ref, jar, spec, start)
    begin = start or 0
    band = slice(begin, None)
    before_fill = df.before_first_fill(count[band])
    eligible = df.withheld_publication(engine, output[band], count[band], before_fill)
    emitted = output['errcode'][band][before_fill & (count[band] > 0)]
    masks, totals = np.unique(emitted[emitted != 0], return_counts=True)
    return audit_rows(seed, run, start, engine, output, debug, eligible), dict(zip(masks.tolist(), totals.tolist()))


def audit_rows(seed, run, start, engine, output, debug, eligible):
    if not eligible.any():
        return
    # Find the onset of the currently emitted error episodes using the full
    # prefix, including records before takeover. Keep onset and current flags
    # separate so a latched reading is not counted as a fresh trigger.
    noise_onset = episode_onsets(output, 1)
    loss_onset = episode_onsets(output, 4)
    for j in np.flatnonzero(eligible):
        i = (start or 0) + j
        o, g, k = output[i], debug[i], engine[j]
        row = dict(seed=seed, run=run, takeover_after=start, input=i + 1, seq=int(o['seq_number_final']),
                   vendor_mask=int(o['errcode']), engine_mask=int(k['error']),
                   vendor_glucose=float(o['result_glucose']), engine_glucose=float(k['glucose']),
                   vendor_type=int(o['data_type']), engine_type=int(k['type']), err1_result=int(g['err1_result']),
                   noise_break=int(g['err1_random_noise_temp_break']), err4_current_conditions=conditions(g['err4_condi']),
                   err2_conditions=conditions(g['err2_condi']), err8_conditions=conditions(g['err8_condi']))
        if noise_onset[i] >= 0:
            first = noise_onset[i]
            trigger = debug[first]
            row.update(err1_onset_input=first + 1, err1_onset_seq=int(output[first]['seq_number_final']),
                       err1_onset_result=int(trigger['err1_result']),
                       err1_onset_noise_break=int(trigger['err1_random_noise_temp_break']),
                       err1_onset_td=int(trigger['err1_result_TD']),
                       err1_onset_td_conditions=conditions(trigger['err1_result_condition_TD']))
        if loss_onset[i] >= 0:
            first = loss_onset[i]
            row.update(err4_onset_input=first + 1, err4_onset_seq=int(output[first]['seq_number_final']),
                       err4_onset_current=float(debug[first]['tran_inA_5min']),
                       err4_onset_conditions=conditions(debug[first]['err4_condi']))
        yield row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('csv', type=Path, help='write one row per publication discrepancy')
    parser.add_argument('--seed', action='append', type=int, choices=SUITES, help='limit to one or more of the published suites')
    args = parser.parse_args()
    ref = co.Reference()
    if ref.sha256 not in co.KNOWN_REFERENCE:
        parser.error(f'unexpected reference SHA-256: {ref.sha256}')
    print(f'Reference SHA-256: {ref.sha256}', flush=True)
    jar = df.engine_jar()
    with args.csv.open('w', newline='') as stream:
        writer = csv.DictWriter(stream, FIELDS)
        writer.writeheader()
        for seed in args.seed or SUITES:
            runs, takeover = SUITES[seed]
            rng = random.Random(seed)
            masks = Counter()
            vendor_masks = Counter()
            affected = 0
            for run in range(runs):
                spec = df.random_spec(rng)
                start = rng.randrange(2, spec['readings'] - 10) if takeover else None
                differences, vendor = audit_run(ref, jar, seed, run, spec, start)
                rows = list(differences)
                writer.writerows(rows)
                masks.update(row['vendor_mask'] for row in rows)
                vendor_masks.update(vendor)
                affected += bool(rows)
            print(f'{seed}: {affected}/{runs} affected runs, {sum(masks.values())} records, masks {dict(sorted(masks.items()))}', flush=True)
            print(f'{seed}: vendor emitted masks before filling {dict(sorted(vendor_masks.items()))}', flush=True)


if __name__ == '__main__':
    main()
