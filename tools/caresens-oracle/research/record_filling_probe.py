"""Probe the vendor's clock-gap outputs and their effect on later real records."""
from sc import REF, co, np, scenarios
from err16_replay import sweep_case


SETTINGS = dict(seed=8, readings=100, temp_mode='vary', temp_lo=3200, temp_hi=3750,
                lo=60, hi=320, knot_min=4, knot_max=15)
GAP_STEPS = (480, 600, 779, 780, 900, 1080, 1200, 1379)


def inputs(start=1, at=40, step=300):
    records = co.records(*scenarios.generate(start=start, **SETTINGS))
    times = records['measurement_time_standard'][at:]
    times[:] = times.astype(np.int64) + step - 300
    return records


def geometry(device):
    records = inputs()
    _, _, _, state, _ = REF.run(device, records[:40])
    previous = records[39]
    time = int(previous['measurement_time_standard'])
    seq = int(previous['seq_number']) + 1
    for step in range(479, 1381):
        record = records[40:41].copy()
        record['measurement_time_standard'] = time + step
        count, output, debug, after, _ = REF.run(device, record, state=state.copy())
        filled = (step - 180) // 300 if 480 <= step < 1380 else 0
        assert count[0] == filled + 1, step
        emitted = output[0, :count[0]]
        np.testing.assert_array_equal(emitted['seq_number_original'], np.full(filled + 1, seq))
        np.testing.assert_array_equal(emitted['seq_number_final'], np.arange(seq, seq + filled + 1))
        np.testing.assert_array_equal(emitted['measurement_time_standard'],
                                      time + step - 300 * np.arange(filled, -1, -1))
        np.testing.assert_array_equal(emitted['data_type'], [1] * filled + [0])
        assert after['cumul_sum'][0] == filled
        assert after['idx'][0] - state['idx'][0] == filled + 1
        assert after['seq_prev'][0] == after['err32_prev_seq'][0] == seq
        assert after['accu_seq'][0, -1] == seq + filled
        if step in (479, 480, 779, 780, 1079, 1080, 1379, 1380):
            print(step, 's:', list(zip(emitted['seq_number_final'].tolist(),
                                       (emitted['measurement_time_standard'] - time).tolist())))
    # Rejection bypasses filling. The next raw sequence is then discontinuous
    # relative to the last accepted record. A sequence gap also bypasses filling.
    rejected = inputs(step=780)
    rejected['workout'][40, 0] = int(rejected['workout'][40, 0] * 1.6)
    counts, output, _, after, _ = REF.run(device, rejected[40:42], state=state.copy())
    np.testing.assert_array_equal(counts, [1, 1])
    np.testing.assert_array_equal(output[:, 0]['data_type'], [2, 0])
    assert after['cumul_sum'][0] == 0
    missing = inputs(step=780)[40:41].copy()
    missing['seq_number'] += 1
    counts, _, _, _, _ = REF.run(device, missing, state=state.copy())
    assert counts[0] == 1
    # A rejection after a fill keeps the accepted raw sequence and records
    # the rejection using the offset-adjusted final sequence.
    after_fill = inputs(step=780)
    after_fill['workout'][41, 0] = int(after_fill['workout'][41, 0] * 1.6)
    counts, output, _, rejected_state, _ = REF.run(device, after_fill[40:42], state=state.copy())
    np.testing.assert_array_equal(counts, [3, 1])
    assert output[1, 0]['data_type'] == 2 and output[1, 0]['seq_number_final'] == seq + 3
    assert rejected_state['seq_prev'][0] == seq
    assert rejected_state['err32_prev_seq'][0] == seq + 1
    assert rejected_state['prev_contact_err_algo_seq'][0] == seq + 3
    # The early contact guard uses the final sequence to enter its phase
    # but saves the raw sequence as the accepted-count threshold.
    early = inputs(at=2, step=1080)
    counts, output, _, after, _ = REF.run(device, early[:3])
    assert counts[-1] == 4 and output[-1, 3]['seq_number_final'] == 6
    assert after['contact_err_start_seq'][0] == 3


def test_continuation(device, records, step, at=40, expected_bit4_differences=0):
    _, _, _, pre, _ = REF.run(device, records[:at])
    count, output, debug, _, snapshots = REF.run(device, records[at:], state=pre.copy(), snapshots=True)
    n = int(count[0])
    assert n > 1 and np.all(count[1:] == 1)
    expected, trace = output[:, 0].copy(), debug[:, 0].copy()
    expected[0], trace[0] = output[0, n - 1], debug[0, n - 1]
    emitted = output[0, :n]
    bridge = co.records(emitted['seq_number_final'], emitted['measurement_time_standard'],
                        emitted['workout'], debug[0, :n]['temperature'])
    future = records[at + 1:].copy()
    future['seq_number'] += n - 1

    def replay(batch):
        counts, out, dbg, _, states = REF.run(device, np.r_[batch, future], state=pre.copy(), snapshots=True)
        np.testing.assert_array_equal(counts, np.ones(len(counts)))
        return out[n - 1:, 0], dbg[n - 1:, 0], states[n - 1:]

    out, dbg, reconstructed = replay(bridge)
    # Timeline bookkeeping legitimately differs between a filled call and a
    # flattened replay. Compare calibration and detector state by field.
    for field in ('result_glucose', 'trendrate', 'smooth_result_glucose', 'errcode', 'seq_number_final'):
        np.testing.assert_array_equal(out[field], expected[field])
    for field in ('tran_inA_1min', 'tran_inA_5min', 'out_iir', 'init_cg', 'out_rescale',
                  'err4_condi', 'err4_delay_condi', 'err16_condi'):
        np.testing.assert_array_equal(dbg[field], trace[field])
    for field in ('idx', 'accu_seq', 'curr_avg_arr', 'out_kalman', 'warmup_cnt',
                  'smooth_sig_in', 'smooth_time_in', 'err_glu_arr', 'err4_min_prev', 'err4_range_prev',
                  'err4_result_prev', 'err4_delay_flag_arr', 'err_delay_arr',
                  'err128_CGM_c_noise_revised_value', 'err16_dt_arr', 'err16_CGM_plasma',
                  'err16_CGM_ISF_smooth', 'err16_result_prev', 'diabetes_cnt_idx',
                  'sum_curr_for_mdc', 'sum_curr_cnt_for_mdc'):
        np.testing.assert_array_equal(reconstructed[field], snapshots[field])

    # Preserve all timestamps, sequences and measured inputs. Change only the
    # synthesized ADCs, keeping their vendor temperatures to isolate the ADC effect.
    approximate = bridge.copy()
    previous = records[at - 1]
    for record in approximate[:-1]:
        fraction = (int(record['measurement_time_standard']) - int(previous['measurement_time_standard'])) / step
        record['workout'] = np.rint(previous['workout'].mean() * (1 - fraction)
                                   + records[at]['workout'][:10].mean() * fraction)
    different, _, approx_state = replay(approximate)
    glucose = abs(different['result_glucose'][1:] - expected['result_glucose'][1:])
    trend = abs(different['trendrate'][1:] - expected['trendrate'][1:])
    bit4 = ((different['errcode'][1:] ^ expected['errcode'][1:]) & 4) != 0
    assert bit4.sum() == expected_bit4_differences
    first_bit4 = np.flatnonzero(bit4)
    suffix = f', first bit-4 difference raw seq {records[at + 1 + first_bit4[0]]["seq_number"]}' if len(first_bit4) else ''
    print(f'raw seq {records[at]["seq_number"]}, step {step}, synthesized {n - 1}: '
          f'later max glucose delta {glucose.max():.6g} mg/dL, trend {trend.max():.6g} mg/dL/min; '
          f'final reference-current sum delta {abs(approx_state[-1]["sum_curr_for_mdc"] - snapshots[-1]["sum_curr_for_mdc"]):.6g}; '
          f'bit-4 differences {bit4.sum()}{suffix}')
    assert glucose.max() > 1e-7


def trend_window(device):
    records = inputs(step=600)
    _, _, _, state, _ = REF.run(device, records[:41])
    now = int(records[41]['measurement_time_standard'])
    for slot in range(6):
        for interval in (179, 180, 181, 300, 600):
            changed = state.copy()
            intervals = np.full(6, 290)
            intervals[slot] = interval
            changed['time_standard_arr'][0, -6:] = now - np.cumsum(intervals[::-1])[::-1]
            _, output, _, _, _ = REF.run(device, records[41:42], state=changed)
            assert (output[0, 0]['trendrate'] == 100.0) == (interval <= 180), (slot, interval)
    print('Trend is withheld for an interval of at most 180 s in any of its six positions.')


def jittered_replay(device, records):
    """Show that replaying only emitted ADCs is insufficient at some jittered gaps."""
    records = records.copy()
    records['measurement_time_standard'][1:] += 600
    _, _, _, state, _ = REF.run(device, records[:1])
    counts, output, debug, _, _ = REF.run(device, records[1:], state=state.copy())
    n = int(counts[0])
    assert n == 3
    emitted = output[0, :n]
    bridge = co.records(emitted['seq_number_final'], emitted['measurement_time_standard'],
                        emitted['workout'], debug[0, :n]['temperature'])
    future = records[2:].copy()
    future['seq_number'] += n - 1
    _, out, _, _, _ = REF.run(device, np.r_[bridge, future], state=state)
    delta = abs(out[n:, 0]['result_glucose'] - output[1:, 0]['result_glucose']).max()
    assert 1e-7 < delta < 0.006
    print(f'Jittered fill at raw seq {records[1]["seq_number"]}: later glucose delta {delta:.6g} mg/dL with vendor ADCs')


def main():
    if REF.sha256 not in co.KNOWN_REFERENCE:
        raise SystemExit(f'unexpected reference SHA-256: {REF.sha256}')
    print(f'Reference SHA-256: {REF.sha256}')
    device = co.default_device()
    geometry(device)
    trend_window(device)
    for step in GAP_STEPS:
        test_continuation(device, inputs(step=step), step)
    for start in (825, 1975):
        test_continuation(device, inputs(start=start, step=1080), 1080)
    spec, _ = sweep_case(101, 278, False)
    for field in ('slope100', 'vref', 'eapp'):
        device[field] = spec[field]
    records = co.records(*scenarios.generate(**spec))[:100]
    jittered_replay(device, records)
    at = 22
    records['measurement_time_standard'][at:] += 600
    step = int(np.diff(records['measurement_time_standard'][at - 1:at + 1])[0])
    test_continuation(device, records, step, at, expected_bit4_differences=75)
    print('Exact sample replay matched subsequent real outputs and selected state fields.')


if __name__ == '__main__':
    main()
