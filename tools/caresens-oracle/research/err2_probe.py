"""Black-box verification probe for CareSens Air Task 03 (error 2 & err2_delay_*).

Reproduces and checks all 17 vendor err2_* debug fields, bit 2 (errcode & 2),
and err2_delay_flag's contribution to data_type == 4 across:
  - 18 stress transforms at @500 and @600 (including high3 and sat)
  - development and holdout fixtures
  - randomized fresh, takeover, and clock-fill sweeps
  - controlled edge-case perturbations (slope100, gaps, rejections, late start,
    thresholds, and err2_* device-parameter invariance)
"""
import argparse
import math
import random
import sys

import numpy as np

from sc import REF, co, mf
import differential as df
import stress


def round_away(x: float) -> float:
    return math.floor(x + 0.5) if x >= 0.0 else math.ceil(x - 0.5)


def round_1e10(x: float) -> float:
    return round_away(x * 1.0e10)


class Error2Model:
    """Exact black-box model of vendor error 2 + err2_delay_* sub-system."""

    def __init__(self, slope100: float):
        self.slope100 = float(np.float32(slope100))
        self.count = 0
        self.accu_seq = np.zeros(100, dtype=np.int32)
        self.curr_5min = np.zeros(12, dtype=np.float64)
        self.glu_arr = np.full(12, np.nan, dtype=np.float64)
        self.time_arr = np.zeros(6, dtype=np.int64)

        # Core error 2 state
        self.cummax = math.nan
        self.cummax_foretime = np.zeros(100, dtype=np.float64)
        self.result_prev = 0

        # Error 2 delay state
        self.delay_flag_prev = np.zeros(575, dtype=np.uint8)
        self.delay_roc_prev = np.full(575, np.nan, dtype=np.float64)
        self.delay_slope_prev = np.full(575, np.nan, dtype=np.float64)
        self.delay_glu_prev = np.full(575, np.nan, dtype=np.float64)
        self.delay_roc_cummax = math.nan
        self.delay_slope_cummax = math.nan
        self.delay_glu_cummax = math.nan
        self.delay_pre_condi_prev = np.zeros(3, dtype=np.uint8)
        self.delay_revised_value = math.nan

    @classmethod
    def from_vendor_state(cls, st, slope100: float) -> "Error2Model":
        m = cls(slope100)
        m.count = int(st['idx'])
        m.accu_seq[:] = st['accu_seq'][-100:]
        m.curr_5min[:] = st['curr_avg_arr'][-12:]
        m.glu_arr[:] = st['err_glu_arr'][-12:]
        m.time_arr[:] = st['time_standard_arr'][-6:]

        m.cummax = float(st['err2_cummax'])
        m.cummax_foretime[:] = st['err2_cummax_foretime']
        m.result_prev = int(st['err2_result_prev'])

        m.delay_flag_prev[:] = st['err2_delay_flag_prev']
        m.delay_roc_prev[:] = st['err2_delay_roc_prev']
        m.delay_slope_prev[:] = st['err2_delay_slope_sharp_prev']
        m.delay_glu_prev[:] = st['err2_delay_glucosevalue_prev']
        m.delay_roc_cummax = float(st['err2_delay_roc_cummax_prev'])
        m.delay_slope_cummax = float(st['err2_delay_slope_cummax_prev'])
        m.delay_glu_cummax = float(st['err2_delay_glu_cummax_prev'])
        m.delay_pre_condi_prev[:] = st['err2_delay_pre_condi_prev']
        m.delay_revised_value = float(st['err2_delay_revised_value_prev'])
        return m

    @staticmethod
    def _trimmed_mean(arr: np.ndarray, flags: np.ndarray) -> float:
        sub = arr[:564]
        f = flags[:564]
        if int(np.sum(f == 0)) < 288:
            return math.nan
        valid = np.abs(sub[(f == 0) & (~np.isnan(sub))])
        n = len(valid)
        if n == 0:
            return math.nan
        sv = np.sort(valid)
        lo = max(0, int(round_away(n * 0.05)) - 1)
        hi = min(n - 1, max(lo, int(round_away(n * 0.95)) - 1))
        lo_r = round_1e10(float(sv[lo]))
        hi_r = round_1e10(float(sv[hi]))
        sel = [float(x) for x in sv if lo_r <= round_1e10(float(x)) <= hi_r]
        return float(sum(sel) / len(sel))

    def step_accepted(self, seq: int, time_s: int, current_5min: float, result_glucose: float):
        r_glu = round_away(result_glucose)
        prev_seq = int(self.accu_seq[-1]) if self.count > 0 else 0
        consecutive = (self.count > 0) and (seq == prev_seq + 1)

        # Views including current record (length 100 / 12 / 6)
        seqs = np.empty(100, dtype=np.int32)
        seqs[:-1] = self.accu_seq[1:]
        seqs[-1] = seq

        curr12 = np.empty(12, dtype=np.float64)
        curr12[:-1] = self.curr_5min[1:]
        curr12[-1] = current_5min

        glu12 = np.empty(12, dtype=np.float64)
        glu12[:-1] = self.glu_arr[1:]
        glu12[-1] = r_glu

        time6 = np.empty(6, dtype=np.int64)
        time6[:-1] = self.time_arr[1:]
        time6[-1] = time_s

        new_count = self.count + 1

        # ---- Part B: err2_delay_* ----
        g_valid = r_glu if r_glu >= 50.0 else math.nan
        roc = math.nan
        slope_sharp = math.nan
        if new_count >= 6:
            prev_g = glu12[-2]
            dt = (time_s - int(time6[-2])) & 0xffffffff
            if r_glu >= 50.0 and prev_g >= 50.0 and dt <= 600:
                if dt == 0:
                    if r_glu == prev_g:
                        roc = math.nan
                    else:
                        roc = math.copysign(math.inf, r_glu - prev_g)
                else:
                    roc = (r_glu - prev_g) / (dt / 60.0)

            span = (time_s - int(time6[0])) & 0xffffffff
            if span <= 3600:
                g6 = glu12[-6:]
                xs = []
                ys = []
                for k in range(6):
                    if not math.isnan(g6[k]) and g6[k] >= 50.0:
                        xs.append(float(k))
                        ys.append(float(g6[k]))
                if len(xs) >= 4:
                    mx = sum(xs) / len(xs)
                    my = sum(ys) / len(ys)
                    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
                    den = sum((x - mx) ** 2 for x in xs)
                    slope_sharp = num / den

        roc_tm = math.nan
        slp_tm = math.nan
        glu_tm = math.nan
        pre_condi = [0, 0, 0]
        delay_condi = [0, 0, 0]
        delay_flag = 0
        rev_val = self.delay_revised_value

        if new_count >= 576:
            unflagged = int(np.sum(self.delay_flag_prev[:564] == 0))
            if unflagged >= 288:
                if math.isnan(rev_val):
                    rev_val = g_valid
                roc_tm = self._trimmed_mean(self.delay_roc_prev, self.delay_flag_prev)
                slp_tm = self._trimmed_mean(self.delay_slope_prev, self.delay_flag_prev)
                glu_tm = self._trimmed_mean(self.delay_glu_prev, self.delay_flag_prev)

                prev_flg = int(self.delay_flag_prev[-1])
                slp_nonneg = 1 if (not math.isnan(slope_sharp) and slope_sharp >= 0.0) else 0
                if self.delay_pre_condi_prev[0]:
                    p0 = slp_nonneg
                else:
                    roc_tm_hit = (not math.isnan(roc) and not math.isnan(roc_tm) and roc >= 28.0 * roc_tm)
                    roc_cm_hit = (prev_flg == 1 and not math.isnan(roc) and not math.isnan(self.delay_roc_cummax) and roc >= 2.0 * self.delay_roc_cummax)
                    p0 = 1 if (roc_tm_hit or roc_cm_hit) else 0
                if self.delay_pre_condi_prev[1]:
                    p1 = slp_nonneg
                else:
                    slp_tm_hit = (not math.isnan(slope_sharp) and not math.isnan(slp_tm) and slope_sharp >= 18.0 * slp_tm)
                    slp_cm_hit = (prev_flg == 1 and not math.isnan(slope_sharp) and not math.isnan(self.delay_slope_cummax) and slope_sharp >= 2.0 * self.delay_slope_cummax)
                    p1 = 1 if (slp_tm_hit or slp_cm_hit) else 0
                if self.delay_pre_condi_prev[2]:
                    p2 = slp_nonneg
                else:
                    p2 = 1 if (not math.isnan(slope_sharp) and slope_sharp >= 5.0) else 0
                pre_condi = [p0, p1, p2]

                c0 = 1 if (p0 and p2) else 0
                c1 = 1 if (p1 and p2) else 0
                glu_tm_hit = (not math.isnan(g_valid) and not math.isnan(glu_tm) and g_valid >= 3.2 * glu_tm)
                glu_cm_hit = (prev_flg == 1 and not math.isnan(g_valid) and not math.isnan(self.delay_glu_cummax) and g_valid >= 1.6 * self.delay_glu_cummax)
                c2 = 1 if (glu_tm_hit or glu_cm_hit) else 0
                delay_condi = [c0, c1, c2]

                if prev_flg == 0:
                    if (c0 or c1) and c2:
                        delay_flag = 1
                        rev_val = g_valid
                    else:
                        delay_flag = 0
                else:
                    slp6 = list(self.delay_slope_prev[-5:]) + [slope_sharp]
                    glu6 = list(self.delay_glu_prev[-5:]) + [g_valid]
                    if math.isnan(self.delay_glu_prev[0]) or any(math.isnan(v) for v in slp6):
                        delay_flag = 0
                    elif all(v < 0.0 for v in slp6) and all((not math.isnan(g)) and g < 1.1 * rev_val for g in glu6):
                        delay_flag = 0
                    else:
                        delay_flag = 1
            else:
                rev_val = math.nan

        # Update delay cummaxes (frozen when delay_flag == 1 or prev_flag == 1)
        prev_flg_for_cm = int(self.delay_flag_prev[-1])
        if new_count >= 6 and delay_flag == 0 and prev_flg_for_cm == 0:
            if not math.isnan(roc):
                av = abs(roc)
                self.delay_roc_cummax = av if math.isnan(self.delay_roc_cummax) else max(self.delay_roc_cummax, av)
            if not math.isnan(slope_sharp):
                av = abs(slope_sharp)
                self.delay_slope_cummax = av if math.isnan(self.delay_slope_cummax) else max(self.delay_slope_cummax, av)
            if not math.isnan(g_valid):
                self.delay_glu_cummax = g_valid if math.isnan(self.delay_glu_cummax) else max(self.delay_glu_cummax, g_valid)

        # ---- Part A: Core error 2 ----
        crt_cv = math.nan
        crt_cur = [0, 0]
        crt_glu = [0, 0]
        condi = [0, 0]

        # Sequence consecutiveness over last 11 accepted records (seqs[-11..])
        consec_11 = (new_count >= 11) and all(int(seqs[-k]) - int(seqs[-k - 1]) == 1 for k in range(1, 11))
        # Sequence consecutiveness over last 5 accepted records (seqs[-5..])
        consec_5 = (new_count >= 5) and all(int(seqs[-k]) - int(seqs[-k - 1]) == 1 for k in range(1, 5))

        # CV and cummax active from seq >= 289 and acceptedCount >= 20
        if seq >= 289 and new_count >= 20:
            if consec_11:
                mean12 = float(np.mean(curr12))
                std12 = float(np.std(curr12, ddof=1))
                crt_cv = std12 / mean12 * 100.0
                if crt_cv < 10.0 and current_5min >= self.slope100:
                    if math.isnan(self.cummax):
                        self.cummax = current_5min
                    elif current_5min > self.cummax:
                        self.cummax = current_5min
            else:
                self.cummax = math.nan
        else:
            self.cummax = math.nan

        # Push cummax into foretime[100]
        ft = np.empty(100, dtype=np.float64)
        ft[:-1] = self.cummax_foretime[1:]
        ft[-1] = self.cummax

        # Condition 0 sub-criteria: active from seq >= 289 and acceptedCount >= 20 and consec_11
        ref_idx = -1
        if seq >= 289 and new_count >= 20 and consec_11:
            # Find newest entry in seqs[0..99] with seqs[k] > 0 and seqs[k] <= seq - 20
            for k in range(99, -1, -1):
                sk = int(seqs[k])
                if sk > 0 and sk <= seq - 20:
                    ref_idx = k
                    break
            if ref_idx >= 0:
                ref_cm = ft[ref_idx]
                if not math.isnan(ref_cm):
                    limit_cur0 = round_1e10(2.0 * ref_cm)
                    if all(round_1e10(float(v)) >= limit_cur0 for v in curr12):
                        crt_cur[0] = 1
                if all(not math.isnan(float(v)) and float(v) >= 800.0 for v in glu12):
                    crt_glu[0] = 1

        # Condition 1 sub-criteria: active from acceptedCount >= 6 and consec_5
        # Checks all entries in the last 6 accepted records with seq - accu_seq <= 5
        if new_count >= 6 and consec_5:
            # Find indices in last 6 accepted records whose seq >= seq - 5
            cur1_thr = 10.0 * self.slope100 + 2.0
            cur1_ok = True
            glu1_ok = True
            for offset in range(6):
                sk = int(seqs[99 - offset])
                if sk > 0 and seq - sk <= 5:
                    if curr12[11 - offset] < cur1_thr:
                        cur1_ok = False
                    g_val = glu12[11 - offset]
                    if math.isnan(g_val) or g_val < 1400.0:
                        glu1_ok = False
            crt_cur[1] = 1 if cur1_ok else 0
            crt_glu[1] = 1 if glu1_ok else 0

        condi[0] = 1 if (crt_cur[0] and crt_glu[0] and not math.isnan(crt_cv) and crt_cv < 10.0) else 0
        condi[1] = 1 if (crt_cur[1] and crt_glu[1]) else 0

        triggered = bool(condi[0] or condi[1])
        can_carry = consecutive and (ref_idx >= 0)
        bit2 = 1 if (triggered or (self.result_prev and can_carry)) else 0

        # Commit state updates
        self.count = new_count
        self.accu_seq = seqs
        self.curr_5min = curr12
        self.glu_arr = glu12
        self.time_arr = time6
        self.cummax_foretime = ft
        self.result_prev = bit2

        self.delay_flag_prev[:-1] = self.delay_flag_prev[1:]
        self.delay_flag_prev[-1] = delay_flag
        self.delay_roc_prev[:-1] = self.delay_roc_prev[1:]
        self.delay_roc_prev[-1] = roc
        self.delay_slope_prev[:-1] = self.delay_slope_prev[1:]
        self.delay_slope_prev[-1] = slope_sharp
        self.delay_glu_prev[:-1] = self.delay_glu_prev[1:]
        self.delay_glu_prev[-1] = g_valid
        self.delay_pre_condi_prev[:] = pre_condi
        self.delay_revised_value = rev_val

        return {
            'err2_delay_revised_value': rev_val,
            'err2_delay_roc': roc,
            'err2_delay_slope_sharp': slope_sharp,
            'err2_delay_roc_cummax': self.delay_roc_cummax,
            'err2_delay_roc_trimmed_mean': roc_tm,
            'err2_delay_slope_cummax': self.delay_slope_cummax,
            'err2_delay_slope_trimmed_mean': slp_tm,
            'err2_delay_glu_cummax': self.delay_glu_cummax,
            'err2_delay_glu_trimmed_mean': glu_tm,
            'err2_delay_pre_condi': pre_condi,
            'err2_delay_condi': delay_condi,
            'err2_delay_flag': delay_flag,
            'err2_cummax': self.cummax,
            'err2_crt_current': crt_cur,
            'err2_crt_glu': crt_glu,
            'err2_crt_cv': crt_cv,
            'err2_condi': condi,
            'bit2': bit2,
        }


def float_close(a, b, tol=1e-9):
    if math.isnan(a) and math.isnan(b):
        return True
    if math.isnan(a) or math.isnan(b):
        return False
    if math.isinf(a) and math.isinf(b):
        return (a > 0) == (b > 0)
    return abs(a - b) <= tol * max(1.0, abs(a), abs(b))


FLOAT_FIELDS = [
    'err2_delay_revised_value', 'err2_delay_roc', 'err2_delay_slope_sharp',
    'err2_delay_roc_cummax', 'err2_delay_roc_trimmed_mean',
    'err2_delay_slope_cummax', 'err2_delay_slope_trimmed_mean',
    'err2_delay_glu_cummax', 'err2_delay_glu_trimmed_mean',
    'err2_cummax', 'err2_crt_cv',
]
ARRAY_FIELDS = ['err2_delay_pre_condi', 'err2_delay_condi', 'err2_crt_current', 'err2_crt_glu', 'err2_condi']
SCALAR_FIELDS = ['err2_delay_flag', 'bit2']


def verify_run(label: str, device, recs, start_idx=None):
    """Run vendor library and compare every accepted output slot against Error2Model."""
    if start_idx is not None:
        c, o, g, _, snaps = REF.run(device, recs, snapshots=True)
        model = Error2Model.from_vendor_state(snaps[start_idx - 1], float(device['slope100'][0]))
        begin = start_idx
    else:
        c, o, g, _, _ = REF.run(device, recs)
        model = Error2Model(float(device['slope100'][0]))
        begin = 0

    mismatches = {}
    first_bad = None
    accepted_checked = 0
    bit2_vendor = 0
    dflag_vendor = 0

    for i in range(begin, len(recs)):
        cnt = int(c[i])
        for s_idx in range(cnt):
            out = o[i, s_idx]
            dbg = g[i, s_idx]
            dt = int(out['data_type'])
            err = int(out['errcode'])
            if dt == 2 or (err & 64):
                # Rejected record: bit 2 must be 0, state untouched
                if err & 2:
                    mismatches['reject_bit2'] = mismatches.get('reject_bit2', 0) + 1
                continue
            accepted_checked += 1
            v_bit2 = 1 if (err & 2) else 0
            bit2_vendor += v_bit2
            dflag_vendor += int(dbg['err2_delay_flag'])

            pred = model.step_accepted(
                seq=int(out['seq_number_final']),
                time_s=int(out['measurement_time_standard']),
                current_5min=float(dbg['tran_inA_5min']),
                result_glucose=float(out['result_glucose']),
            )

            # Also verify data_type == 4 identity!
            v_dt4 = 1 if (dt == 4) else 0
            p_dt4 = 1 if (int(dbg['err1_random_noise_temp_break']) or pred['err2_delay_flag'] or int(dbg['err4_delay_flag'])) else 0
            if v_dt4 != p_dt4:
                mismatches['dt4_identity'] = mismatches.get('dt4_identity', 0) + 1
                if first_bad is None:
                    first_bad = (label, i, s_idx, int(out['seq_number_final']), 'dt4_identity', v_dt4, p_dt4)

            for fn in FLOAT_FIELDS:
                v_val = float(dbg[fn])
                p_val = float(pred[fn])
                if not float_close(v_val, p_val):
                    mismatches[fn] = mismatches.get(fn, 0) + 1
                    if first_bad is None:
                        first_bad = (label, i, s_idx, int(out['seq_number_final']), fn, v_val, p_val)
            for fn in ARRAY_FIELDS:
                v_val = dbg[fn].tolist()
                p_val = pred[fn]
                if v_val != p_val:
                    mismatches[fn] = mismatches.get(fn, 0) + 1
                    if first_bad is None:
                        first_bad = (label, i, s_idx, int(out['seq_number_final']), fn, v_val, p_val)
            for fn in SCALAR_FIELDS:
                v_val = v_bit2 if fn == 'bit2' else int(dbg[fn])
                p_val = int(pred[fn])
                if v_val != p_val:
                    mismatches[fn] = mismatches.get(fn, 0) + 1
                    if first_bad is None:
                        first_bad = (label, i, s_idx, int(out['seq_number_final']), fn, v_val, p_val)

    return accepted_checked, bit2_vendor, dflag_vendor, mismatches, first_bad


def run_suite(args):
    total_acc = 0
    total_bit2 = 0
    total_dflg = 0
    total_mm = {}
    first_bads = []

    def check(label, device, recs, start_idx=None):
        nonlocal total_acc, total_bit2, total_dflg
        acc, b2, dfg, mm, fb = verify_run(label, device, recs, start_idx)
        total_acc += acc
        total_bit2 += b2
        total_dflg += dfg
        for k, v in mm.items():
            total_mm[k] = total_mm.get(k, 0) + v
        if fb is not None:
            first_bads.append(fb)

    if args.stress or args.all:
        d = co.default_device()
        for start_at in (500, 600):
            for nm in stress.NAMES:
                seq, t, adc, T = stress.base()
                x = stress.tf(nm, adc, start_at, start_at + 200)
                check(f'stress:{nm}@{start_at}', d, co.records(seq, t, x.astype('u2'), T))
        # Also test high3 & sat across multiple slope100 values and vendor-state takeover!
        for sl in (2.5, 3.5226, 5.0, 7.0, 9.0):
            d_sl = co.default_device(); d_sl['slope100'][0] = sl
            for nm in ('high3', 'sat'):
                seq, t, adc, T = stress.base()
                x = stress.tf(nm, adc, 600, 800)
                recs = co.records(seq, t, x.astype('u2'), T)
                check(f'stress:{nm}@600_sl{sl}', d_sl, recs)
                check(f'takeover:{nm}@600_sl{sl}', d_sl, recs, start_idx=610)

    if args.fixtures or args.all:
        for name, spec in (mf.DEVELOPMENT | mf.HOLDOUT).items():
            d = co.default_device()
            for k in ('slope100', 'vref', 'eapp'):
                if k in spec:
                    d[k][0] = spec[k]
            seq, t, adc, T = df.scenarios.generate(**{k: v for k, v in spec.items() if k not in ('slope100', 'vref', 'eapp')})
            recs = co.records(seq, t, np.asarray(adc, dtype='u2'), T)
            check(f'fixture:{name}', d, recs)

    if args.sweeps or args.all:
        for seed, runs, takeover, cf in [
            (101, 60, False, False),
            (7, 40, True, False),
            (101, 40, False, True),
        ]:
            rng = random.Random(seed)
            for r in range(runs):
                spec = df.random_spec(rng, clock_fill=cf)
                start = rng.randrange(2, spec['readings'] - 10) if takeover else None
                d = co.default_device()
                for k in ('slope100', 'vref', 'eapp'):
                    if k in spec:
                        d[k][0] = spec[k]
                seq, t, adc, T = df.scenarios.generate(**{k: v for k, v in spec.items() if k not in ('slope100', 'vref', 'eapp')})
                recs = co.records(seq, t, np.asarray(adc, dtype='u2'), T)
                check(f'sweep:{seed}/{r}', d, recs, start_idx=start)

    print(f'Checked {total_acc:,} accepted outputs (vendor bit2={total_bit2:,}, delay_flag={total_dflg:,})')
    print(f'Mismatches by field: {total_mm}')
    for fb in first_bads[:15]:
        print('  FIRST BAD:', fb)
    return 1 if total_mm else 0


def run_perturbations():
    """Controlled black-box perturbation suite verifying every threshold and invariant."""
    d = co.default_device()
    V = float(d['vref'][0]); E = float(d['eapp'][0])
    def to_adc(c): return int(round((c / 100.0 + E) * 40950.0 / V))
    def reject_rec():
        r = np.full(30, 5000, dtype=int); r[0] = 30000; return r

    failures = []
    def check_eq(name, got, want):
        if got != want:
            failures.append(f'{name}: got {got!r}, want {want!r}')

    seq, t, x, T = stress.base()

    # 1. Device-parameter invariance near thresholds
    x_hi = x[:540].copy(); x_hi[500:530] = to_adc(40.0)
    r_hi = co.records(seq[:540], t[:540], x_hi.astype('u2'), T[:540])
    _, o0, g0, _, _ = REF.run(d, r_hi)
    for field, val in [
        ('err2_start_seq', 600), ('err2_glu', 1200.0), ('err2_multi', 5),
        ('err2_ycept', 10.0), ('err2_alpha', 10.0), ('err2_cummax', 5),
        ('err2_cv', [1.0, 0.05, 1.0]), ('err2_seq', [5, 5, 2]),
    ]:
        d_mod = co.default_device(); d_mod[field][0] = val
        _, o1, g1, _, _ = REF.run(d_mod, r_hi)
        check_eq(f'dev_invariance:{field}', int(o1[515,0]['errcode'] & 2), int(o0[515,0]['errcode'] & 2))
        check_eq(f'dev_invariance_condi:{field}', g1[515,0]['err2_condi'].tolist(), g0[515,0]['err2_condi'].tolist())

    # 2. Exact crt_current[1] threshold = 10 * slope100 + 2 across slope100 values
    for sl in (3.5, 5.0, 7.0):
        d_sl = co.default_device(); d_sl['slope100'][0] = sl
        thr = 10.0 * sl + 2.0
        x_q = x[:530].copy(); x_q[500:530] = to_adc(thr + 1.0)
        r_q = co.records(seq[:530], t[:530], x_q.astype('u2'), T[:530])
        _, _, _, st_q, _ = REF.run(d_sl, r_q[:520])
        for eps, want in ((-1e-12, 0), (0.0, 1)):
            s2 = st_q.copy(); s2['curr_avg_arr'][0, -6:] = thr + eps
            _, _, g2, _, _ = REF.run(d_sl, r_q[520:521], state=s2)
            check_eq(f'cur1_thr_sl{sl}_eps{eps}', int(g2[0,0]['err2_crt_current'][1]), want)

    # 3. Exact crt_glu[0] >= 800 and crt_glu[1] >= 1400 on rounded glucose
    for thr, idx, base_c in ((800, 0, 27.344), (1400, 1, 47.338)):
        for off, want in ((-0.01, 0), (0.01, 1)):
            x_g = x[:530].copy(); x_g[500:530] = to_adc(base_c + off)
            _, og, gg, _, _ = REF.run(d, co.records(seq[:530], t[:530], x_g.astype('u2'), T[:530]))
            r_val = round_away(float(og[515, 0]['result_glucose']))
            check_eq(f'glu{idx}_thr{thr}_off{off}', int(gg[515, 0]['err2_crt_glu'][idx]), int(r_val >= thr))

    # 4. Exact rejection & gap latch behavior (including duplicate seq after rejection)
    x_r = x[:550].copy(); x_r[500:525] = to_adc(40.0); x_r[540] = reject_rec()
    # Normal rejection -> next seq skips 541 -> latch clears
    _, or1, _, _, sr1 = REF.run(d, co.records(seq[:550], t[:550], x_r.astype('u2'), T[:550]), snapshots=True)
    check_eq('reject_dt2', int(or1[540, 0]['data_type']), 2)
    check_eq('reject_emits_0', int(or1[540, 0]['errcode'] & 2), 0)
    check_eq('reject_keeps_prev', int(sr1['err2_result_prev'][540]), 1)
    check_eq('post_reject_gap_clears', int(or1[541, 0]['errcode'] & 2), 0)
    # Rejection followed by same seq (consecutive to last accepted) -> latch survives!
    seq_dup = seq[:550].copy(); seq_dup[541:] -= 1
    _, or2, _, _, _ = REF.run(d, co.records(seq_dup, t[:550], x_r.astype('u2'), T[:550]))
    check_eq('post_reject_same_seq_keeps', int(or2[541, 0]['errcode'] & 2), 2)

    # 5. Latch-carry requires seq >= 289 and consec11; delay_flag caps at 288 records (unflagged >= 288)
    # 5a. Early condi[1] (seq < 289) does NOT latch once condi[1] clears
    x_e = x[:60].copy(); x_e[10:22] = to_adc(140.0)
    _, oe, ge, _, _ = REF.run(d, co.records(seq[:60], t[:60], x_e.astype('u2'), T[:60]))
    check_eq('early_cond1_fires', int(oe[16, 0]['errcode'] & 2), 2)
    check_eq('early_cond1_unlatched_after_drop', int(oe[23, 0]['errcode'] & 2), 0)
    # 5b. Continuous err2_delay_flag releases once unflagged entries in [0..563] drop below 288
    x_cap = x[:920].copy(); x_cap[600:920] = to_adc(28.0)
    _, ocap, gcap, _, _ = REF.run(d, co.records(seq[:920], t[:920], x_cap.astype('u2'), T[:920]))
    check_eq('delay_cap_active_at_287', int(gcap[887, 0]['err2_delay_flag']), 1)
    check_eq('delay_cap_releases_at_288', int(gcap[888, 0]['err2_delay_flag']), 0)
    check_eq('delay_cap_dt0_at_288', int(ocap[888, 0]['data_type']), 0)

    # 6. Late start + gap + error-2 model parity on edge-case runs
    edge_cases = []
    edge_cases.append(('early_cond1_no_latch', d, co.records(seq[:60], t[:60], x_e.astype('u2'), T[:60])))
    edge_cases.append(('delay_288_cap', d, co.records(seq[:920], t[:920], x_cap.astype('u2'), T[:920])))
    # Late start at seq=500 with high plateau
    s_l = seq[:60] + 499; x_l = x[:60].copy(); x_l[:] = to_adc(140.0)
    edge_cases.append(('late_start_500_sat', d, co.records(s_l, t[:60], x_l.astype('u2'), T[:60])))
    # Gap +500 inside plateau
    s_g = seq[:560].copy(); t_g = t[:560].copy(); x_g = x[:560].copy()
    x_g[510:560] = to_adc(30.0); s_g[510:] += 500; t_g[510:] += 500 * 300
    edge_cases.append(('gap500_plateau', d, co.records(s_g, t_g, x_g.astype('u2'), T[:560])))
    # Two err2_delay_flag episodes + decreasing ramp release
    x_d = x[:680].copy(); x_d[600:605] = to_adc(30.0)
    for k in range(30): x_d[640 + k] = to_adc(35.0 - 0.1 * k)
    edge_cases.append(('two_delay_episodes', d, co.records(seq[:680], t[:680], x_d.astype('u2'), T[:680])))
    # Contact rejection during active err2_delay_flag and err2 latch
    x_rd = stress.tf('high3', x[:650], 600, 650); x_rd[615] = reject_rec()
    edge_cases.append(('reject_during_err2_and_delay', d, co.records(seq[:650], t[:650], x_rd.astype('u2'), T[:650])))

    for lbl, dev, recs in edge_cases:
        _, _, _, mm, fb = verify_run(lbl, dev, recs)
        if mm:
            failures.append(f'{lbl}: {mm} first={fb}')

    if failures:
        print('PERTURBATION FAILURES:')
        for f in failures:
            print(' ', f)
        return 1
    print(f'All controlled perturbations passed (0 failures, {len(edge_cases)} full edge-case replays exact).')
    return 0


def kotlin_holdout_cases(seed=104103, runs=60):
    rng = random.Random(seed)
    for idx in range(runs):
        takeover = (idx % 3 == 1)
        clock_fill = (idx % 3 == 2)
        spec = dict(
            seed=rng.randrange(1, 10 ** 9),
            readings=rng.choice([900, 1200, 1500]),
            start=rng.choice([1, 1, 1, 40, 300]),
            slope100=rng.uniform(2.6, 8.0),
            vref=rng.uniform(1.41, 1.59),
            eapp=rng.uniform(0.04, 0.112),
            lo=rng.choice([70, 80, 90]),
            hi=rng.choice([180, 210, 250]),
            knot_min=rng.choice([20, 30, 60]),
            knot_max=rng.choice([60, 120]),
            noise=rng.choice([5, 12, 25]),
            temp_mode=rng.choice(['const', 'vary']),
            temp_lo=rng.randrange(3200, 3500),
            temp_hi=rng.randrange(3500, 3750),
            gap_permille=rng.choice([0, 0, 5, 15]),
            gap_max=rng.choice([1, 3, 12]),
            spike_permille=rng.choice([0, 0, 5, 15]),
            stress_at=rng.choice([100, 500, 600, 650]),
            stress_len=rng.choice([20, 60, 200]),
            stress_mode=rng.choice(['high3', 'sat']),
        )
        if clock_fill:
            spec['clock_jump_at'] = rng.randrange(50, spec['readings'] - 50)
            spec['clock_jump'] = rng.choice([480, 600, 780, 1079])
        start = rng.randrange(max(2, spec['stress_at'] - 10), min(spec['readings'] - 20, spec['stress_at'] + spec['stress_len'] + 30)) if takeover else None
        yield spec, start


def run_kotlin_holdout(seed: int = 104103, runs: int = 60):
    """Independent high-signal holdout verifying the Kotlin engine vs vendor.

    Covers fresh, vendor-state takeover, and clock-fill high-signal scenarios
    across random slope100/vref/eapp, gaps, contact spikes, high3/sat
    episodes both before and after seq 289 and seq 576, checking raw bit-2
    parity, data_type == 4, trend, glucose, and bidirectional publication
    eligibility.
    """
    jar = df.engine_jar()
    total_inputs = 0
    vendor_bit2 = 0
    raw_bit2_diff = 0
    raw_mask_diff = 0
    withheld = 0
    suppressed = 0
    scored_fail = 0
    vendor_dflag = 0
    dt_diff = 0

    for idx, (spec, start) in enumerate(kotlin_holdout_cases(seed, runs)):
        actual, output, debug, count = df.replay(REF, jar, spec, start)
        begin = start or 0
        band = slice(begin, None)
        o, g = output[band], debug[band]
        cnt = count[band]
        res = df.compare_records(actual, o, g, cnt, df.MODELLED, continue_after_fill=True)
        total_inputs += len(cnt)
        vb2 = (o['errcode'] & 2) != 0
        eb2 = (actual['error'] & 2) != 0
        vendor_bit2 += int(vb2.sum())
        vendor_dflag += int(g['err2_delay_flag'].sum())
        raw_bit2_diff += int((vb2 != eb2).sum())
        raw_mask_diff += int((o['errcode'] != actual['error']).sum())
        dt_diff += int((o['data_type'] != actual['type']).sum())
        v_ok, e_ok = df.publication_eligibility(actual, o, cnt)
        withheld += int((e_ok & ~v_ok).sum())
        suppressed += int((v_ok & ~e_ok).sum())
        if res.first:
            scored_fail += 1
            print(f"HOLDOUT FAIL run {idx} (takeover={start}, fill={'clock_jump_at' in spec}): {res.first} spec={spec}")

    print(
        f'Kotlin high-signal holdout ({runs} runs, {total_inputs:,} inputs): '
        f'vendor_bit2={vendor_bit2:,}, vendor_err2_delay={vendor_dflag:,}, '
        f'raw_bit2_diff={raw_bit2_diff}, raw_mask_diff={raw_mask_diff}, dt_diff={dt_diff}, '
        f'withheld={withheld}, suppressed={suppressed}, scored_fail={scored_fail}'
    )
    return int(bool(raw_mask_diff or dt_diff or withheld or suppressed or scored_fail))


def mixed_case(seed, run):
    # Reuse the audit's deterministic generator without running its combined audit.
    from combined_acceptance import mixed_cases
    return list(mixed_cases(seed, run + 1))[-1]


def delay_checkpoint(run, input_number):
    spec, _ = mixed_case(610701, run)
    full = dict(df.scenarios.DEFAULTS, **spec)
    device = co.default_device()
    for key in ('slope100', 'vref', 'eapp'):
        device[key][0] = full[key]
    seq, time, adc, temp = df.scenarios.generate(**spec)
    recs = co.records(seq, time, np.asarray(adc, dtype='u2'), temp)
    _, _, _, state, _ = REF.run(device, recs[:input_number - 1])
    return device, recs[input_number - 1:input_number], state


def run_delay_branches():
    """Isolate onset truth table and release history slots at the two audit failures.

    Every call reuses an identical pre-call checkpoint and changes only the named
    state fields. No vendor binary, disassembly, or opaque checkpoint is committed.
    """
    import itertools
    assert REF.sha256 in co.KNOWN_REFERENCE, REF.sha256
    checks = 0

    def evaluate(device, record, state):
        count, output, debug, _, _ = REF.run(device, record, state=state.copy())
        assert int(count[0]) == 1
        g = debug[0, 0]
        # Also check the independent Python model on each perturbed checkpoint.
        model = Error2Model.from_vendor_state(state[0], float(device['slope100'][0]))
        pred = model.step_accepted(int(output[0, 0]['seq_number_final']),
                                   int(output[0, 0]['measurement_time_standard']),
                                   float(g['tran_inA_5min']), float(output[0, 0]['result_glucose']))
        assert pred['err2_delay_flag'] == int(g['err2_delay_flag']), (pred, g)
        assert float_close(pred['err2_delay_revised_value'], float(g['err2_delay_revised_value']))
        return g

    for run, input_number in ((35, 575), (3, 911)):
        device, record, state = delay_checkpoint(run, input_number)
        base = evaluate(device, record, state)
        expected = 1 if run == 35 else 0
        assert int(base['err2_delay_flag']) == expected
        print(f'610701/{run} input {input_number}: conditions={base["err2_delay_condi"].tolist()}, '
              f'flag={int(base["err2_delay_flag"])}')
        checks += 1

        # Force each condition independently through its own history/precondition.
        # Current slope remains positive; historical means exclude the last 11 slots.
        for c0, c1, c2 in itertools.product((0, 1), repeat=3):
            for oldest_nan in (False, True):
                s = state.copy()
                s['err2_delay_flag_prev'][0, -1] = 0
                s['err2_delay_pre_condi_prev'][0] = [c0, c1, 1]
                s['err2_delay_roc_prev'][0] = 10000.0
                s['err2_delay_slope_sharp_prev'][0] = 10000.0
                s['err2_delay_glucosevalue_prev'][0] = 100.0 if c2 else 10000.0
                if oldest_nan:
                    s['err2_delay_glucosevalue_prev'][0, 0] = math.nan
                g = evaluate(device, record, s)
                assert g['err2_delay_condi'].tolist() == [c0, c1, c2]
                assert int(g['err2_delay_flag']) == int((c0 or c1) and c2)
                checks += 1

        # Finite values below the valid-glucose floor still permit continuation.
        for value in (-1.0, 0.0, 1.0, 49.0, 50.0, 1000.0):
            s = state.copy()
            s['err2_delay_flag_prev'][0, -1] = 1
            s['err2_delay_glucosevalue_prev'][0] = 1000.0
            s['err2_delay_slope_sharp_prev'][0] = 1.0
            s['err2_delay_glucosevalue_prev'][0, 0] = value
            assert int(evaluate(device, record, s)['err2_delay_flag']) == 1
            checks += 1

        # Exhaustive one-slot NaNs distinguish pre-rotation slot 0 from its
        # neighbors, current/recent glucose validity, ROC and recent slope checks.
        for field in ('err2_delay_glucosevalue_prev', 'err2_delay_slope_sharp_prev', 'err2_delay_roc_prev'):
            for slot in range(575):
                s = state.copy()
                s['err2_delay_flag_prev'][0, -1] = 1
                s['err2_delay_glucosevalue_prev'][0] = 1000.0
                s['err2_delay_slope_sharp_prev'][0] = 1.0
                s[field][0, slot] = math.nan
                expected_release = ((field == 'err2_delay_glucosevalue_prev' and slot == 0) or
                                    (field == 'err2_delay_slope_sharp_prev' and slot >= 570))
                got = int(evaluate(device, record, s)['err2_delay_flag'])
                assert got == int(not expected_release), (run, field, slot, got)
                checks += 1
    print(f'Delay branch perturbations: {checks:,} checks passed.')
    return 0


def run_mixed_holdouts():
    """Task-03-only replay: raw bit 2, delay, type and trend, continuing after fills.

    Report complete masks/publication gates without changing scoring exclusions or
    attempting to fix the separately owned error-16 discrepancies.
    """
    from collections import Counter
    from combined_acceptance import mixed_cases
    assert REF.sha256 in co.KNOWN_REFERENCE, REF.sha256
    jar = df.engine_jar()
    failed = False
    for seed in (610701, 610702):
        summary = Counter()
        for run, (spec, start) in enumerate(mixed_cases(seed, 60)):
            actual, output, debug, count = df.replay(REF, jar, spec, start)
            begin = start or 0
            o, g, cnt = output[begin:], debug[begin:], count[begin:]
            accepted = (cnt > 0) & (o['data_type'] != 2) & ((o['errcode'] & 64) == 0)
            diffs = {
                'bit2_diff': ((actual['error'] ^ o['errcode']) & 2) != 0,
                'delay_diff': accepted & (((actual['signal_delay_flags'] >> 1) & 1) != g['err2_delay_flag']),
                'type_diff': actual['type'] != o['data_type'],
                'trend_diff': accepted & ~np.isclose(actual['trend'], o['trendrate'], rtol=0, atol=1e-7, equal_nan=True),
            }
            for field, where in diffs.items():
                summary[field] += int(where.sum())
                if where.any():
                    failed = True
                    i = int(np.flatnonzero(where)[0])
                    print(f'{seed}/{run}: {field}={int(where.sum())}, first input {begin + i + 1}')
            v_ok, e_ok = df.publication_eligibility(actual, o, cnt)
            summary.update(runs=1, takeovers=int(start is not None), inputs=len(cnt),
                           rejected=int((o['data_type'] == 2).sum()),
                           fills=int((cnt > 1).sum()), synthesized=int(np.maximum(cnt.astype(int) - 1, 0).sum()),
                           vendor_bit2=int(((o['errcode'] & 2) != 0).sum()),
                           vendor_delay=int(g['err2_delay_flag'].sum()),
                           raw_mask_diff=int((actual['error'] != o['errcode']).sum()),
                           withheld=int((e_ok & ~v_ok).sum()), suppressed=int((v_ok & ~e_ok).sum()),
                           inexact=int((accepted & (actual['exact'] != 1)).sum()))
        print(f'Task 03 mixed {seed}: {dict(summary)}', flush=True)
    return int(failed)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--stress', action='store_true')
    p.add_argument('--fixtures', action='store_true')
    p.add_argument('--sweeps', action='store_true')
    p.add_argument('--perturbations', action='store_true')
    p.add_argument('--kotlin-holdout', action='store_true')
    p.add_argument('--delay-branches', action='store_true')
    p.add_argument('--mixed-holdouts', action='store_true')
    p.add_argument('--all', action='store_true')
    args = p.parse_args()
    if not (args.stress or args.fixtures or args.sweeps or args.perturbations or args.kotlin_holdout or args.delay_branches or args.mixed_holdouts or args.all):
        args.stress = True
    rc = 0
    if args.delay_branches:
        rc |= run_delay_branches()
    if args.mixed_holdouts:
        rc |= run_mixed_holdouts()
    if args.perturbations or args.all:
        rc |= run_perturbations()
    if args.stress or args.fixtures or args.sweeps or args.all:
        rc |= run_suite(args)
    if args.kotlin_holdout or args.all:
        rc |= run_kotlin_holdout()
    raise SystemExit(rc)


if __name__ == '__main__':
    main()
