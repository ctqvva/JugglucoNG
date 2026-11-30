#!/usr/bin/env python3
"""Black-box probe and stage-by-stage verification for CareSens Air Task 02 (error 1 / noise & TD).

Preserves all recovered Task 02 formulas and exact intermediate-stage models:

1. Per-accepted-record minute buffers (shift left by 5 on every accepted record):
   - err1_time_1min[180]: [t-240, t-180, t-120, t-60, t]
   - err1_inA_1min[180]:  tran_inA_1min[0..4] (minuteCurrents)
   - err1_SG_1min[180]:   [vals[5], vals[11], vals[17], vals[23], vals[29]] where vals is
     blendWithPrevious(medians, previousMedians) if blended else medians (0.0 when no loess)

2. Part B — Ordinary noise, contact-bad, adaptive thresholds, random-noise break, bit-1 latch:
   - Active on accepted records with seq >= 24 (after 2 h warmup, err1_seq[0] = 23):
     - Consecutive accepted (seq == prev_seq + 1):
       * err1_i_sse_d_mean = mean((tran_inA[0..29] - linear_interp([prev_last, m1[0..4]]))^2)
       * err1_current_avg_diff = tran_inA_5min - prev_tran_inA_5min
       * err1_is_contact_bad = (tran_inA[1] - m1[0] < -0.5) && all(tran_inA[k] - tran_inA[k-1] > -0.5 for k=2..29)
       * Shift err1_is_contact_bad1h[100], err1_i_sse_d_mean4h[100], err1_current_avg_diff_prev[100] left by 1
         and append (cb, sse, diff).
       * Adaptive thresholds over 288-record windows (err1_n_last = 288, err1_multi = {10, 10}):
         - First window (err1_isfirst0 == 0): accumulate sums into ths1 / thd1 for n = 1..288
           (ths = ths1, thd = thd1). On the 289th consecutive record (when n == 288 on entry):
           ths1 = ths2 = ths = (ths1 / 288) * 10, thd1 = thd2 = thd = (thd1 / 288) * 10,
           err1_isfirst0 = err1_isfirst1 = err1_isfirst2 = 1, n = 0 (current sample not added).
         - Subsequent windows (err1_isfirst0 == 1): if err1_isfirst2 == 1, reset err1_isfirst2 = 0,
           ths2 = sse, thd2 = |diff|, n = 1; else if n < 288, ths2 += sse, thd2 += |diff|, n += 1;
           else (n == 288): ths2 = (ths2 / 288) * 10, thd2 = (thd2 / 288) * 10,
           ths1 = ths = min(ths1, ths2), thd1 = thd = min(thd1, thd2), err1_isfirst2 = 1, n = 0.
       * err1_random_noise_temp_break = all(sse4h[-4:] >= 2.0)  (feeds data_type == 4)
       * err1_result = err1_result_prev || BranchA || BranchB, where:
         - BranchA: !isnan(ths) && count(sse4h[-48:] > ths) >= n1(ths),
           n1 = 43 (<0.05), 40 (<0.1), 37 (<0.5), 34 (>=0.5)
         - BranchB: count(sse4h[-24:] > 3.0 && cb1h[-24:] == 0) >= 12
       * err1_result_prev = err1_result
     - Non-consecutive accepted (seq >= 24, gap):
       * sse = 0, diff = 0, cb = 0, rntb = 0, err1_result = 0, err1_result_prev = 0 (latch clears!)
       * 100-slot buffers shift left by 1 and append (0, 0.0, 0.0); adaptive counters unchanged.
     - Rejected (data_type == 2):
       * All err1 state preserved untouched; outputs 0.
   - Emitted bit 1: (err1_result || err1_result_TD) on accepted records; 0 on rejected records.

3. Part A — Temporary-break detector (err1_result_TD), exact intermediate-stage model:
   - Activation gate: idx >= 864 && 36 consecutive accu_seq && t1m[0] > 0
     && (t1m[179] - t1m[0]) <= 11400.
     When false: shift a zero into past_range and return err1_result_TD = 0.
     In an active window, equal adjacent timestamps also skip trio evaluation
     and shift zero, but err1_result_TD still reflects the cumulative latch.
   - Stage m1 (t1_max): strict local maxima i in 1..177 (inA[i] > inA[i-1] && inA[i] > inA[i+1]).
     If len < 2: m2 = 0, err1_result_TD = (sumTD >= 2 || anyTD != 0).
   - Stage m2 (t2_max) [VERIFIED 0/6,235 mismatches across all 6 pub-audit runs]:
     * If t1_max[0] <= 2: sh = t1_max (skip 5-point shift); else sh[k] = argmax(inA[p-2..p+2]).
     * Let w = floor(mean(SG) / 10.0), thr2 = 0.02 * mean(SG).
     * Keep sh[0]; for k >= 1, drop sh[k] if sh[k] == sh[k-1] or
       (sh[k] - sh[k-1] <= w && |inA[sh[k]] - inA[sh[k-1]]| < thr2).
   - Stage m3 (t3_max) [VERIFIED 0/6,235 mismatches]:
     * thr3 = 0.002 * mean(SG). Keep p in t2_max iff p < 6 || p > 174 ||
       any(|inA[j] - inA[j-1]| >= thr3 for j in p-5..p+5).
   - Stage t1 (t1_trio) [VERIFIED 0/6,235 mismatches]:
     * Adjacent peak pairs (p1, v, p2) with v = argmin(inA[p1..p2]).
   - Stage t2 (t2_trio) [VERIFIED 0/6,235 mismatches]:
     * Keep trios with max(inA[p1]-inA[v], inA[p2]-inA[v]) >= thr2.
   - Stage t3 (t3_trio) [CHECKPOINT — under refinement]:
     * Merges consecutive L (d2 < thr2) + R (d1 < thr2) trios when vertical separation
       satisfies the thr2 merge gate (see remaining TD discrepancies in 02-error-1.md).
   - Stage t6 (t6_trio) [CHECKPOINT — count verified 0 new mismatches; neighbor extension under refinement]:
     * Drops trios with v == p1 (and extends adjacent shared-peak trio).
   - Stage t7 (t7_trio) & t8 [CHECKPOINT — asymmetry constant C = 0.10968708067307 exact to 12 digits]:
     * Drops trios with v == p2 or (x + y - x*y) / (1 - x*y) < 0.10968708067307 on either side
       (where x = dt_small / (dt1 + dt2), y = d_small / d_large); 9/41 r=1692 high-t6 exception open.
   - Stage t9 (t9_trio) [CHECKPOINT — exact threshold dt_s <= 1201s verified on synthetic & 8/134 r=1001]:
     * Keeps trios with t1m[p2] - t1m[p1] <= 1201 seconds.
   - Stage t10 (t10_trio) [CHECKPOINT — threshold 0.2 * slope100 exact to 8 digits; weak-trio merge open]:
     * Merges adjacent shared-peak one-sided trios within <= 1201s before checking d1, d2 >= 0.2 * slope100.
   - Stage cnt [VERIFIED 31/31 on synthetic chains]:
     * cnt = n - count_rising_edges(c), c[i] = (inA[T[i].v] > inA[T[i+1].v]) && (t1m[T[i+1].p2] - t1m[T[i].p1] <= 1201).
   - Stage latch (tb, cond[0..1], past_range[36], sumTD, anyTD, resTD):
     * cnt >= 5 -> tb=0, cond=(0,1), anyTD=1;
     * else if sum(past_range) == 36 -> tb=0, cond=(0,0);
     * else if cnt == 4 -> tb=1, cond=(prev_tb==0 ? 1 : 0, 0), sumTD += cond[0];
     * else if 1 <= cnt <= 3 && prev_tb == 1 -> tb=1, cond=(0,0);
     * else -> tb=0, cond=(0,0).
     * Shift past_range left by 1, set past_range[35] = tb; resTD = (sumTD >= 2 || anyTD != 0).
"""
import argparse
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)
PARENT = os.path.dirname(HERE)
if PARENT not in sys.path:
    sys.path.insert(0, PARENT)

import numpy as np
from err16_replay import sweep_case
from err16_state_probe import Replay
from sc import REF, co, mf, scenarios
import stress


C_T7_ASYM = 0.10968708067307

PUB_AUDIT_RUNS = [
    ("101/193", 101, 193, False),
    ("7/131", 7, 131, True),
    ("8/126", 8, 126, True),
    ("8/127", 8, 127, True),
    ("8/134", 8, 134, True),
    ("9/41", 9, 41, True),
]

NOISY_STRESS_NAMES = [
    "noise200", "noise1000", "alt", "spike1",
    "ramp_in_rec", "dropouts", "halfrec", "saw",
]


def make_device(spec):
    dev = co.default_device()
    for f in ("slope100", "vref", "eapp"):
        dev[f] = spec.get(f, scenarios.DEFAULTS[f])
    return dev


def run_spec(spec):
    dev = make_device(spec)
    inputs = co.records(*scenarios.generate(**spec))
    count, out, dbg, _, states = REF.run(dev, inputs, snapshots=True)
    return dev, inputs, count, out[:, 0], dbg[:, 0], states


# ---------------------------------------------------------------------------
# Part B model (exact — 0 mismatches across all 16 fields on tested corpus)
# ---------------------------------------------------------------------------

def part_b_n1_threshold(ths):
    if ths < 0.05:
        return 43
    if ths < 0.1:
        return 40
    if ths < 0.5:
        return 37
    return 34


def verify_part_b_run(tag, out, dbg, st):
    cb1h = np.zeros(100, dtype=np.uint8)
    sse4h = np.zeros(100, dtype=float)
    diffp = np.zeros(100, dtype=float)
    n = 0
    f0 = f1 = f2 = 0
    ths1 = ths2 = ths = np.nan
    thd1 = thd2 = thd = np.nan
    prev_last = 0.0
    prev_c5 = 0.0
    prev_seq = -1
    res_prev = 0

    keys = (
        "sse", "diff", "cb", "n", "f012",
        "ths1", "ths2", "ths", "thd1", "thd2", "thd",
        "cb1h", "sse4h", "diffp", "rntb", "res",
    )
    mism = {k: [] for k in keys}

    for r in range(len(out)):
        o = out[r]
        d = dbg[r]
        s = st[r]
        if int(o["data_type"]) == 2:
            continue

        seq = int(o["seq_number_final"])
        c30 = d["tran_inA"].astype(float)
        m1 = d["tran_inA_1min"].astype(float)
        c5 = float(d["tran_inA_5min"])
        consec = (prev_seq >= 0 and seq == prev_seq + 1)

        if seq >= 24 and consec:
            pts = np.concatenate([[prev_last], m1])
            interp = np.array(
                [pts[mi] * (1.0 - (j + 1) / 6.0) + pts[mi + 1] * ((j + 1) / 6.0)
                 for mi in range(5) for j in range(6)]
            )
            sse = float(np.mean((c30 - interp) ** 2))
            diff = c5 - prev_c5
            cb = 1 if (c30[1] - m1[0] < -0.5 and np.all(np.diff(c30[1:]) > -0.5)) else 0

            cb1h[:-1] = cb1h[1:]
            cb1h[99] = cb
            sse4h[:-1] = sse4h[1:]
            sse4h[99] = sse
            diffp[:-1] = diffp[1:]
            diffp[99] = diff

            if f0 == 0:
                if n == 0:
                    ths1 = sse
                    thd1 = abs(diff)
                    n = 1
                    ths = ths1
                    thd = thd1
                elif n < 288:
                    ths1 += sse
                    thd1 += abs(diff)
                    n += 1
                    ths = ths1
                    thd = thd1
                else:
                    ths1 = (ths1 / 288.0) * 10.0
                    thd1 = (thd1 / 288.0) * 10.0
                    ths2 = ths1
                    thd2 = thd1
                    ths = ths1
                    thd = thd1
                    f0 = f1 = f2 = 1
                    n = 0
            else:
                if f2 == 1:
                    f2 = 0
                    ths1 = ths
                    thd1 = thd
                    ths2 = sse
                    thd2 = abs(diff)
                    n = 1
                elif n < 288:
                    ths2 += sse
                    thd2 += abs(diff)
                    n += 1
                else:
                    ths2 = (ths2 / 288.0) * 10.0
                    thd2 = (thd2 / 288.0) * 10.0
                    if ths2 < ths1:
                        ths = ths2
                    else:
                        ths = ths1
                    if thd2 < thd1:
                        thd = thd2
                    else:
                        thd = thd1
                    f2 = 1
                    n = 0

            rntb = 1 if np.all(sse4h[-4:] >= 2.0) else 0
            n1 = part_b_n1_threshold(ths) if not np.isnan(ths) else 43
            recent = s['accu_seq'][-48:].astype(int)
            age = seq - recent
            cond_a = int(np.sum((recent > 0) & (age >= 0) & (age < 48) &
                                (sse4h[-48:] > np.maximum(ths, 0.001)))) >= n1
            cond_b = int(np.sum((recent[-24:] > 0) & (age[-24:] >= 0) & (age[-24:] < 24) &
                                (sse4h[-24:] > 3.0) & (cb1h[-24:] == 0))) >= 12
            res = 1 if (res_prev or cond_a or cond_b) else 0
            res_prev = res
        elif seq >= 24:
            sse = 0.0
            diff = 0.0
            cb = 0
            rntb = 0
            res = 0
            res_prev = 0
            cb1h[:-1] = cb1h[1:]
            cb1h[99] = 0
            sse4h[:-1] = sse4h[1:]
            sse4h[99] = 0.0
            diffp[:-1] = diffp[1:]
            diffp[99] = 0.0
        else:
            sse = 0.0
            diff = 0.0
            cb = 0
            rntb = 0
            res = 0
            res_prev = 0

        prev_last = float(m1[4])
        prev_c5 = c5
        prev_seq = seq

        if abs(sse - float(d["err1_i_sse_d_mean"])) > 1e-9:
            mism["sse"].append((r, sse, float(d["err1_i_sse_d_mean"])))
        if abs(diff - float(d["err1_current_avg_diff"])) > 1e-9:
            mism["diff"].append((r, diff, float(d["err1_current_avg_diff"])))
        if cb != int(d["err1_is_contact_bad"]):
            mism["cb"].append((r, cb, int(d["err1_is_contact_bad"])))
        if n != int(s["err1_n"]):
            mism["n"].append((r, n, int(s["err1_n"])))
        actual_f = (int(s["err1_isfirst0"]), int(s["err1_isfirst1"]), int(s["err1_isfirst2"]))
        if (f0, f1, f2) != actual_f:
            mism["f012"].append((r, (f0, f1, f2), actual_f))
        for k, pv, av in (
            ("ths1", ths1, float(s["err1_th_sse_d_mean1"])),
            ("ths2", ths2, float(s["err1_th_sse_d_mean2"])),
            ("ths", ths, float(s["err1_th_sse_d_mean"])),
            ("thd1", thd1, float(s["err1_th_diff1"])),
            ("thd2", thd2, float(s["err1_th_diff2"])),
            ("thd", thd, float(s["err1_th_diff"])),
        ):
            if not ((np.isnan(pv) and np.isnan(av)) or abs(pv - av) < 1e-9):
                mism[k].append((r, pv, av))
        if not np.array_equal(cb1h, s["err1_is_contact_bad1h"]):
            mism["cb1h"].append((r, int(cb1h[-1]), int(s["err1_is_contact_bad1h"][-1])))
        if not np.allclose(sse4h, s["err1_i_sse_d_mean4h"], atol=1e-9, rtol=1e-9, equal_nan=True):
            mism["sse4h"].append((r, sse4h[-1], float(s["err1_i_sse_d_mean4h"][-1])))
        if not np.allclose(diffp, s["err1_current_avg_diff_prev"], atol=1e-9, rtol=1e-9, equal_nan=True):
            mism["diffp"].append((r, diffp[-1], float(s["err1_current_avg_diff_prev"][-1])))
        if rntb != int(d["err1_random_noise_temp_break"]):
            mism["rntb"].append((r, rntb, int(d["err1_random_noise_temp_break"])))
        if res != int(d["err1_result"]):
            mism["res"].append((r, res, int(d["err1_result"])))

    return mism


# ---------------------------------------------------------------------------
# Part A / TD intermediate-stage model (checkpoint)
# ---------------------------------------------------------------------------

def td_step_checkpoint(inA, SG, t1m, accu_seq_36, idx, slope100, past_range, sumTD, anyTD):
    """Evaluate all intermediate TD stages on a single accepted record."""
    pr = past_range.copy()
    gate = (
        idx >= 864
        and len(accu_seq_36) == 36
        and bool(np.all(np.diff(accu_seq_36.astype(np.int64)) == 1))
        and int(t1m[0]) > 0
        and (int(t1m[179]) - int(t1m[0])) <= 11400
    )
    repeated_time = bool(np.any(np.diff(t1m.astype(np.int64)) == 0))
    if not gate or repeated_time:
        pr[:-1] = pr[1:]
        pr[35] = 0
        return dict(
            active=False, m2=0, m3=0, t1=0, t2=0, t3=0, t6=0, t7=0, t8=0, t9=0, t10=0,
            cnt=0, tb=0, cond0=0, cond1=0, past_range=pr,
            sumTD=sumTD, anyTD=anyTD, resTD=int(gate and (sumTD >= 2 or anyTD != 0)),
            time_trio=(0, 0, 0), val_trio=(0.0, 0.0, 0.0),
        )

    mean_sg = float(np.mean(SG))
    thr2 = 0.02 * mean_sg
    thr3 = 0.002 * mean_sg

    # Stage m1: strict local maxima in 1..177
    t1_max = [i for i in range(1, 178) if inA[i] > inA[i - 1] and inA[i] > inA[i + 1]]
    if len(t1_max) < 2:
        pr[:-1] = pr[1:]
        pr[35] = 0
        res_td = 1 if (sumTD >= 2 or anyTD != 0) else 0
        return dict(
            active=True, m2=0, m3=0, t1=0, t2=0, t3=0, t6=0, t7=0, t8=0, t9=0, t10=0,
            cnt=0, tb=0, cond0=0, cond1=0, past_range=pr,
            sumTD=sumTD, anyTD=anyTD, resTD=res_td,
            time_trio=(0, 0, 0), val_trio=(0.0, 0.0, 0.0),
        )

    # Stage m2 (t2_max): 0/6,235 mismatches
    if t1_max[0] <= 2:
        sh = list(t1_max)
    else:
        sh = [p - 2 + int(np.argmax(inA[p - 2:p + 3])) for p in t1_max]
    w = int(mean_sg / 10.0)
    t2_max = [sh[0]]
    for k in range(1, len(sh)):
        if sh[k] == sh[k - 1]:
            continue
        if sh[k] - sh[k - 1] <= w and abs(inA[sh[k]] - inA[sh[k - 1]]) < thr2:
            continue
        t2_max.append(sh[k])

    # Stage m3 (t3_max): 0/6,235 mismatches
    t3_max = [
        p for p in t2_max
        if p < 6 or p > 174 or any(abs(inA[j] - inA[j - 1]) >= thr3 for j in range(p - 5, p + 6))
    ]

    # Stage t1 (t1_trio): 0/6,235 mismatches
    t1_trios = [
        [t3_max[k], t3_max[k] + int(np.argmin(inA[t3_max[k]:t3_max[k + 1] + 1])), t3_max[k + 1]]
        for k in range(len(t3_max) - 1)
    ]

    # Stage t2 (t2_trio): 0/6,235 mismatches
    t2_trios = [
        tr for tr in t1_trios
        if max(inA[tr[0]] - inA[tr[1]], inA[tr[2]] - inA[tr[1]]) >= thr2
    ]

    # Stage t3 (t3_trio): merges L (d2 < thr2) + R (nd1 < thr2) when |inA[np1] - inA[p2]| < thr2, keeping v = nv
    t3_trios = []
    i = 0
    while i < len(t2_trios):
        p1, v, p2 = t2_trios[i]
        d2 = inA[p2] - inA[v]
        if i + 1 < len(t2_trios):
            np1, nv, np2 = t2_trios[i + 1]
            nd1 = inA[np1] - inA[nv]
            if d2 < thr2 and nd1 < thr2 and abs(inA[np1] - inA[p2]) < thr2:
                t3_trios.append([p1, nv, np2])
                i += 2
                continue
        t3_trios.append([p1, v, p2])
        i += 1

    # Stage t4/t5: extend weak right/left peak to adjacent trio's peak when >= thr2 higher
    trs = [tr[:] for tr in t3_trios]
    for i in range(len(trs)):
        p1, v, p2 = trs[i]
        if i + 1 < len(trs):
            np1 = trs[i + 1][0]
            if (inA[p2] - inA[v]) < thr2 and (inA[np1] - inA[p2]) >= thr2:
                trs[i][2] = np1
        if i > 0:
            pp2 = trs[i - 1][2]
            if (inA[p1] - inA[v]) < thr2 and (inA[pp2] - inA[p1]) >= thr2:
                trs[i][0] = pp2

    # Stage t6 (t6_trio): drop v == p1; if immediately preceded by a non-(v==p1) trio, extend its p2 to tr[2]
    is_vp1 = [tr[1] == tr[0] for tr in trs]
    t6_trios = []
    for i, tr in enumerate(trs):
        if is_vp1[i]:
            if i > 0 and not is_vp1[i - 1] and t6_trios:
                t6_trios[-1][2] = tr[2]
        else:
            t6_trios.append(tr[:])

    # Stage t7: drops v == p2 or asymmetry C = (x+y-xy)/(1-xy) < C_T7_ASYM (allowing negative d1/d2 on smaller side)
    t7_trios = []
    for p1, v, p2 in t6_trios:
        if v == p2 or v == p1:
            continue
        dt1_s = float(int(t1m[v]) - int(t1m[p1]))
        dt2_s = float(int(t1m[p2]) - int(t1m[v]))
        d1 = float(inA[p1] - inA[v])
        d2 = float(inA[p2] - inA[v])
        if d1 <= 0.0 and d2 <= 0.0:
            continue
        drop = False
        if d2 > 0.0 and d1 < d2:
            x = dt1_s / (dt1_s + dt2_s)
            y = d1 / d2
            if (x + y - x * y) / (1.0 - x * y) < C_T7_ASYM:
                drop = True
        if d1 > 0.0 and d2 < d1:
            x = dt2_s / (dt1_s + dt2_s)
            y = d2 / d1
            if (x + y - x * y) / (1.0 - x * y) < C_T7_ASYM:
                drop = True
        if not drop:
            t7_trios.append([p1, v, p2])

    if not t7_trios:
        pr[:-1] = pr[1:]
        pr[35] = 0
        res_td = 1 if (sumTD >= 2 or anyTD != 0) else 0
        return dict(
            active=True,
            m2=len(t2_max), m3=len(t3_max),
            t1=len(t1_trios), t2=len(t2_trios), t3=len(t3_trios),
            t6=len(t6_trios), t7=0, t8=0, t9=0, t10=0, cnt=0,
            tb=0, cond0=0, cond1=0, past_range=pr,
            sumTD=sumTD, anyTD=anyTD, resTD=res_td,
            time_trio=(0, 0, 0), val_trio=(0.0, 0.0, 0.0),
        )

    # Stage t8: for adjacent shared-peak trios with span <= 1205s, extend left trio's p2 to right p2 and take deeper valley
    t8_trios = [tr[:] for tr in t7_trios]
    for i in range(len(t7_trios) - 1):
        if t7_trios[i][2] == t7_trios[i + 1][0] and (int(t1m[t7_trios[i + 1][2]]) - int(t1m[t7_trios[i][0]])) <= 1205:
            p1, vL, _ = t7_trios[i]
            _, vR, pR = t7_trios[i + 1]
            t8_trios[i][2] = pR
            t8_trios[i][1] = vL if inA[vL] <= inA[vR] else vR

    # Stage t9: t1m[p2] - t1m[p1] <= 1201s
    t9_trios = [tr for tr in t8_trios if (int(t1m[tr[2]]) - int(t1m[tr[0]])) <= 1201]

    # Stage t10: both drops >= 0.2 * slope100
    thr10 = 0.2 * slope100
    t10_trios = [
        tr for tr in t9_trios
        if (inA[tr[0]] - inA[tr[1]]) >= thr10 and (inA[tr[2]] - inA[tr[1]]) >= thr10
    ]

    # Stage cnt: n - rising_edges(c)
    n = len(t10_trios)
    if n <= 1:
        cnt = n
    else:
        c = [
            (inA[t10_trios[j][1]] >= inA[t10_trios[j + 1][1]])
            and (
                (int(t1m[t10_trios[j + 1][2]]) - int(t1m[t10_trios[j][0]])) <= 1201
                or t10_trios[j + 1][0] < t10_trios[j][2]
            )
            for j in range(n - 1)
        ]
        cnt = n - sum(1 for j in range(n - 1) if c[j] and (j == 0 or not c[j - 1]))

    # Latch & state machine
    prev_tb = int(pr[35])
    all_ones = (int(np.sum(pr)) == 36)
    n_sum = sumTD
    n_any = anyTD
    if cnt >= 5:
        tb = 0
        cond0 = 0
        cond1 = 1
        n_any = 1
    else:
        cond1 = 0
        if all_ones:
            tb = 0
            cond0 = 0
        elif cnt == 4:
            tb = 1
            cond0 = 1 if prev_tb == 0 else 0
            if cond0 == 1:
                n_sum += 1
        elif prev_tb == 1:
            tb = 1
            cond0 = 0
        else:
            tb = 0
            cond0 = 0
    pr[:-1] = pr[1:]
    pr[35] = tb
    res_td = 1 if (n_sum >= 2 or n_any != 0) else 0

    if t10_trios:
        last = t10_trios[-1]
        time_trio = (int(t1m[last[0]]), int(t1m[last[1]]), int(t1m[last[2]]))
        val_trio = (float(inA[last[0]]), float(inA[last[1]]), float(inA[last[2]]))
    else:
        time_trio = (0, 0, 0)
        val_trio = (0.0, 0.0, 0.0)

    return dict(
        active=True,
        m2=len(t2_max), m3=len(t3_max),
        t1=len(t1_trios), t2=len(t2_trios), t3=len(t3_trios),
        t6=len(t6_trios), t7=len(t7_trios), t8=len(t8_trios),
        t9=len(t9_trios), t10=len(t10_trios), cnt=cnt,
        tb=tb, cond0=cond0, cond1=cond1, past_range=pr,
        sumTD=n_sum, anyTD=n_any, resTD=res_td,
        time_trio=time_trio, val_trio=val_trio,
    )


def verify_td_run(tag, seed, run_idx, takeover):
    spec, _ = sweep_case(seed, run_idx, takeover)
    dev, inp, _, out, dbg, st = run_spec(spec)
    sl = float(dev["slope100"].item())
    keys = (
        "m2", "m3", "t1", "t2", "t3", "t6", "t7", "t8", "t9", "t10",
        "cnt", "tb", "cond0", "cond1", "pr", "sumTD", "anyTD", "resTD",
        "time_trio", "val_trio",
    )
    mism = {k: [] for k in keys}
    n_active = 0
    for r in range(1, len(inp)):
        if int(out[r]["data_type"]) == 2:
            continue
        prev_st = st[r - 1]
        cur_st = st[r]
        d = dbg[r]
        pred = td_step_checkpoint(
            cur_st["err1_inA_1min"], cur_st["err1_SG_1min"], cur_st["err1_time_1min"],
            cur_st["accu_seq"][-36:], int(cur_st["idx"]), sl,
            prev_st["err1_TD_temporary_break_flag_past_range"],
            int(prev_st["err1_sum_result_condition_TD"]),
            int(prev_st["err1_any_result_condition_TD"]),
        )
        if pred["active"]:
            n_active += 1
        checks = (
            ("m2", pred["m2"], int(d["err1_length_t2_max"])),
            ("m3", pred["m3"], int(d["err1_length_t3_max"])),
            ("t1", pred["t1"], int(d["err1_length_t1_trio"])),
            ("t2", pred["t2"], int(d["err1_length_t2_trio"])),
            ("t3", pred["t3"], int(d["err1_length_t3_trio"])),
            ("t6", pred["t6"], int(d["err1_length_t6_trio"])),
            ("t7", pred["t7"], int(d["err1_length_t7_trio"])),
            ("t8", pred["t8"], int(d["err1_length_t8_trio"])),
            ("t9", pred["t9"], int(d["err1_length_t9_trio"])),
            ("t10", pred["t10"], int(d["err1_length_t10_trio"])),
            ("cnt", pred["cnt"], int(d["err1_TD_count"])),
            ("tb", pred["tb"], int(d["err1_TD_temporary_break_flag"])),
            ("cond0", pred["cond0"], int(d["err1_result_condition_TD"][0])),
            ("cond1", pred["cond1"], int(d["err1_result_condition_TD"][1])),
            ("sumTD", pred["sumTD"], int(cur_st["err1_sum_result_condition_TD"])),
            ("anyTD", pred["anyTD"], int(cur_st["err1_any_result_condition_TD"])),
            ("resTD", pred["resTD"], int(d["err1_result_TD"])),
        )
        for k, pv, av in checks:
            if pv != av:
                mism[k].append((r, pv, av))
        if not np.array_equal(pred["past_range"], cur_st["err1_TD_temporary_break_flag_past_range"]):
            mism["pr"].append((r, int(pred["past_range"][-1]), int(cur_st["err1_TD_temporary_break_flag_past_range"][-1])))
        ref_tt = tuple(int(x) for x in d["err1_TD_time_trio"])
        if pred["time_trio"] != ref_tt:
            mism["time_trio"].append((r, pred["time_trio"], ref_tt))
        ref_vt = tuple(float(x) for x in d["err1_TD_value_trio"])
        if any(abs(a - b) > 1e-9 for a, b in zip(pred["val_trio"], ref_vt)):
            mism["val_trio"].append((r, pred["val_trio"], ref_vt))
    return n_active, mism


# ---------------------------------------------------------------------------
# Controlled black-box perturbation assertions
# ---------------------------------------------------------------------------

def verify_post_gap_noise_windows():
    spec = mf.DEVELOPMENT['err1-noise-window-after-gaps']
    dev, inputs, _, _, _, states = run_spec(spec)
    replay = Replay(dev, states[698:699], inputs[699:700])
    history, threshold = 'err1_i_sse_d_mean4h', 'err1_th_sse_d_mean'
    sequence = int(inputs[699]['seq_number'])
    dense = replay.state['accu_seq'][0].copy()
    dense[-50:] = np.arange(sequence - 50, sequence)

    def result(*changes):
        return bool(replay.step((('err1_result_prev', Ellipsis, 0), *changes))[1]['err1_result'])

    assert not result()
    assert result(('accu_seq', Ellipsis, dense))
    for window, required, limit, sse in ((48, 43, 0.03, 0.2), (24, 12, 10.0, 4.0)):
        values = np.zeros(100)
        values[-(required - 1):] = sse
        values[1 - window] = sse
        aged = dense.copy()
        aged[-50:2 - window] -= 1
        changes = ((history, Ellipsis, values), (threshold, Ellipsis, limit))
        assert result(*changes, ('accu_seq', Ellipsis, dense))
        assert not result(*changes, ('accu_seq', Ellipsis, aged))
    for sse, want in ((0.001, False), (0.0010000000001, True)):
        assert result((history, Ellipsis, sse), (threshold, Ellipsis, 0.0)) == want
    print('  [PASS] Post-gap Branch A/B sequence windows and strict 0.001 SSE floor')


def run_perturbation_assertions():
    print("=== Controlled black-box perturbation assertions ===")
    verify_post_gap_noise_windows()
    sp202, _ = sweep_case(202, 16, False)
    dev202, inp202, _, out202, dbg202, st202 = run_spec(sp202)

    # 1. rntb exact >= 2.0 boundary on 202/16 r=478
    rep478 = Replay(dev202, st202[477:478], inp202[478:479])
    _, g_lo, _ = rep478.step([("err1_i_sse_d_mean4h", 97, 1.999999), ("err1_i_sse_d_mean4h", 98, 2.0), ("err1_i_sse_d_mean4h", 99, 2.0)])
    _, g_hi, _ = rep478.step([("err1_i_sse_d_mean4h", 97, 2.0), ("err1_i_sse_d_mean4h", 98, 2.0), ("err1_i_sse_d_mean4h", 99, 2.0)])
    assert int(g_lo["err1_random_noise_temp_break"]) == 0, "rntb must be 0 below 2.0"
    assert int(g_hi["err1_random_noise_temp_break"]) == 1, "rntb must be 1 at 2.0"
    print("  [PASS] err1_random_noise_temp_break: exact >= 2.0 over last 4 sse slots")

    # 2. Branch A n1 step thresholds (0.05, 0.1, 0.5) & strict > ths
    rep470 = Replay(dev202, st202[469:470], inp202[470:471])
    for ths_b, cnt_hi in ((0.05, 40), (0.1, 37), (0.5, 34)):
        s_lo = np.zeros(100)
        cur_exc = 1 if 0.01634 > (ths_b - 1e-6) else 0
        s_lo[100 - (cnt_hi - cur_exc):] = ths_b + 0.5
        _, g0, _ = rep470.step([("err1_i_sse_d_mean4h", Ellipsis, s_lo), ("err1_th_sse_d_mean", Ellipsis, ths_b - 1e-6), ("err1_result_prev", Ellipsis, 0)])
        _, g1, _ = rep470.step([("err1_i_sse_d_mean4h", Ellipsis, s_lo), ("err1_th_sse_d_mean", Ellipsis, ths_b), ("err1_result_prev", Ellipsis, 0)])
        assert int(g0["err1_result"]) == 0 and int(g1["err1_result"]) == 1, f"Branch A boundary failed at {ths_b}"
    s_eq = np.zeros(100)
    s_eq[100 - 40:] = 0.08
    _, geq, _ = rep470.step([("err1_i_sse_d_mean4h", Ellipsis, s_eq), ("err1_th_sse_d_mean", Ellipsis, 0.08), ("err1_result_prev", Ellipsis, 0)])
    assert int(geq["err1_result"]) == 0, "Branch A must use strict > ths"
    print("  [PASS] Branch A: n1 = {43, 40, 37, 34} at {0.05, 0.1, 0.5} with strict sse > ths")

    # 3. Branch B exact window (24 records) and strict > 3.0 & cb == 0
    s_b_out = np.zeros(100); s_b_out[89:100] = 4.0; s_b_out[76] = 4.0
    s_b_in = np.zeros(100); s_b_in[89:100] = 4.0; s_b_in[77] = 4.0
    s_b_eq = np.zeros(100); s_b_eq[88:100] = 3.0
    _, g_out, _ = rep470.step([("err1_i_sse_d_mean4h", Ellipsis, s_b_out), ("err1_is_contact_bad1h", Ellipsis, np.zeros(100, dtype=np.uint8)), ("err1_th_sse_d_mean", Ellipsis, 10.0), ("err1_result_prev", Ellipsis, 0)])
    _, g_in, _ = rep470.step([("err1_i_sse_d_mean4h", Ellipsis, s_b_in), ("err1_is_contact_bad1h", Ellipsis, np.zeros(100, dtype=np.uint8)), ("err1_th_sse_d_mean", Ellipsis, 10.0), ("err1_result_prev", Ellipsis, 0)])
    _, g_beq, _ = rep470.step([("err1_i_sse_d_mean4h", Ellipsis, s_b_eq), ("err1_is_contact_bad1h", Ellipsis, np.zeros(100, dtype=np.uint8)), ("err1_th_sse_d_mean", Ellipsis, 10.0), ("err1_result_prev", Ellipsis, 0)])
    assert int(g_out["err1_result"]) == 0 and int(g_in["err1_result"]) == 1 and int(g_beq["err1_result"]) == 0
    print("  [PASS] Branch B: >= 12 of (sse > 3.0 && cb == 0) in 24-record window")

    # 4. Latch on reject (preserved, output 0), gap (cleared, output 0), consecutive (preserved, output 1)
    for rc, exp_b1, exp_next in ((606, 0, 1), (607, 0, 0), (608, 1, 1)):
        o, g, s = Replay(dev202, st202[rc - 1:rc], inp202[rc:rc + 1]).step([("err1_result_prev", Ellipsis, 1)])
        assert (int(o["errcode"]) & 1) == exp_b1 and int(s["err1_result_prev"]) == exp_next
    print("  [PASS] Latch: preserved on reject (dt=2), cleared on gap, emitted on consecutive")

    # 5. TD t9 exact <= 1201s & t7 asymmetry constant C_T7_ASYM
    sp193, _ = sweep_case(101, 193, False)
    dev193, inp193, _, _, _, st193 = run_spec(sp193)
    r_syn = 1175
    t_now_s = int(inp193[r_syn]["measurement_time_standard"])
    t_prev_s = np.array([t_now_s - 10740 - 300 + 60 * i for i in range(180)], dtype=np.uint32)
    adc10 = int(round((0.1 + float(dev193["eapp"].item())) * 40950.0 / float(dev193["vref"].item())))
    rec10 = inp193[r_syn:r_syn + 1].copy()
    rec10["workout"][0, :] = adc10
    rep_syn = Replay(dev193, st193[r_syn - 1:r_syn], rec10)
    _, g_tmp, _ = rep_syn.step()
    c10 = float(g_tmp["tran_inA"][0])

    def run_syn(buf, sg_val=10.0, t_arr=None):
        in_arr = np.full(180, c10)
        in_arr[5:180] = buf
        _, g, _ = rep_syn.step([
            ("err1_time_1min", Ellipsis, t_prev_s if t_arr is None else t_arr),
            ("err1_SG_1min", Ellipsis, np.full(180, sg_val)),
            ("err1_inA_1min", Ellipsis, in_arr),
            ("prev_outlier_removed_curr", Ellipsis, c10),
            ("prev_mov_median_curr", Ellipsis, c10),
            ("prev_current", Ellipsis, c10),
            ("prev_new_i_sig", Ellipsis, c10),
        ])
        return g

    b_t9 = np.full(175, 10.0)
    b_t9[50] = 20.0; b_t9[60] = 10.0; b_t9[70] = 20.0
    for k in range(51, 60):
        b_t9[k] = 20.0 - (k - 50)
    for k in range(61, 70):
        b_t9[k] = 10.0 + (k - 60)
    for dt_s, exp in ((1201, 1), (1202, 0)):
        tm = t_prev_s.copy().astype(np.int64)
        tm[:51 + 5] += (tm[70 + 5] - dt_s) - tm[50 + 5]
        g = run_syn(b_t9, t_arr=tm.astype(np.uint32))
        assert int(g["err1_length_t9_trio"]) == exp, f"t9 failed at dt_s={dt_s}"
    print("  [PASS] TD t9: exact <= 1201 seconds (1201 -> pass, 1202 -> drop)")

    # t7 asymmetry constant C_T7_ASYM on dt=(1, 10)
    p1, v, p2 = 50, 51, 61
    x = 1.0 / 11.0
    y_crit = (C_T7_ASYM - x) / (1.0 - x + C_T7_ASYM * x)
    for mult, exp in ((0.999, 0), (1.001, 1)):
        b_t7 = np.full(175, 5.0)
        b_t7[p1] = 10.0 + 20.0 * y_crit * mult
        b_t7[v] = 10.0
        b_t7[p2] = 30.0
        for k in range(v + 1, p2):
            b_t7[k] = 10.0 + 0.001 * (k - v)
        g = run_syn(b_t7)
        assert int(g["err1_length_t7_trio"]) == exp, f"t7 asymmetry failed at mult={mult}"
    print(f"  [PASS] TD t7: exact asymmetry threshold C = {C_T7_ASYM:.14f}")


def main():
    ap = argparse.ArgumentParser(description="Task 02 (error 1 / noise & TD) black-box probe and verifier")
    ap.add_argument("--part-b", action="store_true", help="Verify Part B across 202/16, 6 pub-audit runs, and 8 stress runs")
    ap.add_argument("--td", action="store_true", help="Verify TD intermediate stages across all 6 pub-audit runs")
    ap.add_argument("--perturb", action="store_true", help="Run controlled black-box perturbation assertions")
    ap.add_argument("--all", action="store_true", help="Run all checks (default if no flag given)")
    args = ap.parse_args()

    run_all = args.all or not (args.part_b or args.td or args.perturb)

    if run_all or args.perturb:
        run_perturbation_assertions()

    if run_all or args.part_b:
        print("\n=== Part B corpus verification (16 fields) ===")
        all_ok = True
        for tag, seed, ri, tk in [("202/16", 202, 16, False)] + PUB_AUDIT_RUNS:
            sp, _ = sweep_case(seed, ri, tk)
            _, _, _, oo, dd, ss = run_spec(sp)
            mism = verify_part_b_run(tag, oo, dd, ss)
            bad = {k: len(v) for k, v in mism.items() if v}
            if bad:
                all_ok = False
                print(f"  {tag:16s}: FAIL {bad}")
            else:
                print(f"  {tag:16s}: ALL 0 MISMATCHES ({len(oo)} records)")
        seq_b, t_b, adc_b, T_b = stress.base()
        dev_s = co.default_device()
        for nm in NOISY_STRESS_NAMES:
            x = stress.tf(nm, adc_b, 500, 700, random=np.random.default_rng(1))
            _, oo, dd, _, ss = REF.run(dev_s, co.records(seq_b, t_b, x.astype("u2"), T_b), snapshots=True)
            mism = verify_part_b_run("stress:" + nm, oo[:, 0], dd[:, 0], ss)
            bad = {k: len(v) for k, v in mism.items() if v}
            if bad:
                all_ok = False
                print(f"  stress:{nm:9s}: FAIL {bad}")
            else:
                print(f"  stress:{nm:9s}: ALL 0 MISMATCHES ({len(oo)} records)")
        assert all_ok, "Part B corpus verification had mismatches"

    if run_all or args.td:
        print("\n=== TD stage-by-stage verification (20 fields, 6 pub-audit runs) ===")
        all_td_ok = True
        for tag, seed, ri, tk in PUB_AUDIT_RUNS:
            n_act, mism = verify_td_run(tag, seed, ri, tk)
            summary = " ".join(f"{k}:{len(v)}" for k, v in mism.items() if v)
            if summary:
                all_td_ok = False
            print(f"  {tag:8s} (active={n_act:4d}): {summary if summary else 'ALL 0 MISMATCHES!'}")
            for k in ("m2", "m3", "t1", "t2", "t3", "t6", "t7", "t9", "t10", "cnt", "resTD", "time_trio", "val_trio"):
                if mism[k]:
                    print(f"      {k:9s} ({len(mism[k]):3d}): first3={mism[k][:3]}")
        assert all_td_ok, "TD corpus verification had mismatches"


if __name__ == "__main__":
    main()
