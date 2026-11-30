/*
 * This file is part of JugglucoNG.
 *
 * JugglucoNG is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 */

package tk.glucodata.drivers.caresens.calibration

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Error 1 (noise / temporary-break) detector for CareSens Air.
 *
 * Models three coupled pieces observed in the reference library:
 *  - Part B ordinary noise detector (`err1_result`), including 100-slot buffers,
 *    288-record adaptive thresholds, `err1_is_contact_bad`, and consecutive latch.
 *  - Short-window random-noise temporary break (`err1_random_noise_temp_break`),
 *    which feeds `dataType == 4` and the 7-record trend-withholding FIFO.
 *  - Part A 180-minute temporary-break detector (`err1_result_TD`) and its latch
 *    (`err1_TD_temporary_break_flag_past_range`, `err1_sum_result_condition_TD`,
 *    `err1_any_result_condition_TD`).
 */
internal class CareSensAirError1 {
    // Part B adaptive thresholds and counters.
    var thSse1 = Double.NaN
    var thSse2 = Double.NaN
    var thSse = Double.NaN
    var thDiff1 = Double.NaN
    var thDiff2 = Double.NaN
    var thDiff = Double.NaN
    var n = 0
    var isFirst0 = false
    var isFirst1 = false
    var isFirst2 = false
    var prevLast1MinCurr = 0.0
    var prevTranInA5Min = 0.0

    // Part B 100-slot histories (newest last).
    val contactBad1h = BooleanArray(HISTORY_100)
    val sse4h = DoubleArray(HISTORY_100)
    val diffPrev = DoubleArray(HISTORY_100)

    // 180-minute (3-hour) 1-minute rolling buffers (newest last).
    val sg1Min = DoubleArray(WINDOW_180)
    val time1Min = LongArray(WINDOW_180)
    val inA1Min = DoubleArray(WINDOW_180)

    // Part B consecutive latch.
    var resultPrev = false

    // Part A (TD) persistent state.
    val tdPastRange = BooleanArray(TD_RANGE)
    var tdSumCond = 0
    var tdAnyCond = false
    val accuSeq = IntArray(TD_RANGE)

    // Per-accepted-record outputs (not persisted; recomputed on every accepted record).
    var randomNoiseTempBreak = false
    var resultPartB = false
    var resultTd = false

    val activeError: Boolean
        get() = resultPartB || resultTd

    fun update(
        currents: DoubleArray,
        minuteCurrents: DoubleArray,
        blended: DoubleArray,
        sampleTime: LongArray,
        current5Min: Double,
        seq: Int,
        acceptedCount: Int,
        consecutive: Boolean,
        slope100: Float,
        priorSequences: IntArray,
    ): Boolean {
        // Update trailing 36 accepted sequences and 180-minute rolling buffers.
        System.arraycopy(accuSeq, 1, accuSeq, 0, TD_RANGE - 1)
        accuSeq[TD_RANGE - 1] = seq

        System.arraycopy(time1Min, 5, time1Min, 0, WINDOW_180 - 5)
        System.arraycopy(inA1Min, 5, inA1Min, 0, WINDOW_180 - 5)
        System.arraycopy(sg1Min, 5, sg1Min, 0, WINDOW_180 - 5)
        for (m in 0 until 5) {
            val dst = WINDOW_180 - 5 + m
            time1Min[dst] = sampleTime[m * 6 + 5]
            inA1Min[dst] = minuteCurrents[m]
            sg1Min[dst] = blended[m * 6 + 5]
        }

        // Part B: ordinary noise and random-noise temporary break.
        updatePartB(currents, minuteCurrents, current5Min, seq, consecutive, priorSequences)
        prevLast1MinCurr = minuteCurrents[4]
        prevTranInA5Min = current5Min

        // Part A: 180-minute temporary-break (TD) detector.
        updateTd(acceptedCount, slope100.toDouble())

        return randomNoiseTempBreak
    }

    private fun updatePartB(
        currents: DoubleArray,
        minuteCurrents: DoubleArray,
        current5Min: Double,
        seq: Int,
        consecutive: Boolean,
        priorSequences: IntArray,
    ) {
        if (seq < WARMUP_SEQ) {
            randomNoiseTempBreak = false
            resultPartB = false
            resultPrev = false
            return
        }
        if (!consecutive) {
            shift100(contactBad = false, sse = 0.0, diff = 0.0)
            randomNoiseTempBreak = false
            resultPartB = false
            resultPrev = false
            return
        }

        // SSE between raw 10-second currents and piecewise-linear interpolation of
        // [prevLast1MinCurr, minuteCurrents[0..4]] at 6 sub-steps per minute.
        var sseSum = 0.0
        for (m in 0 until 5) {
            val a = if (m == 0) prevLast1MinCurr else minuteCurrents[m - 1]
            val b = minuteCurrents[m]
            val step = (b - a) / 6.0
            val base = m * 6
            for (k in 0 until 6) {
                val interp = a + step * (k + 1)
                val d = currents[base + k] - interp
                sseSum += d * d
            }
        }
        val sse = sseSum / CareSensAirCalibration.SAMPLES
        val diff = current5Min - prevTranInA5Min

        var contactBad = (currents[1] - minuteCurrents[0]) < -CONTACT_BAD_DROP
        if (contactBad) {
            for (k in 2 until CareSensAirCalibration.SAMPLES) {
                if (!((currents[k] - currents[k - 1]) > -CONTACT_BAD_DROP)) {
                    contactBad = false
                    break
                }
            }
        }

        shift100(contactBad, sse, diff)

        // Adaptive 288-record thresholds.
        val absDiff = abs(diff)
        if (!isFirst0) {
            if (n == 0) {
                thSse1 = sse
                thDiff1 = absDiff
                n = 1
                thSse = thSse1
                thDiff = thDiff1
            } else if (n < ADAPTIVE_WINDOW) {
                thSse1 += sse
                thDiff1 += absDiff
                n++
                thSse = thSse1
                thDiff = thDiff1
            } else {
                thSse1 = (thSse1 / ADAPTIVE_WINDOW) * ADAPTIVE_MULT
                thDiff1 = (thDiff1 / ADAPTIVE_WINDOW) * ADAPTIVE_MULT
                thSse2 = thSse1
                thDiff2 = thDiff1
                thSse = thSse1
                thDiff = thDiff1
                isFirst0 = true
                isFirst1 = true
                isFirst2 = true
                n = 0
            }
        } else {
            if (isFirst2) {
                isFirst2 = false
                thSse1 = thSse
                thDiff1 = thDiff
                thSse2 = sse
                thDiff2 = absDiff
                n = 1
            } else if (n < ADAPTIVE_WINDOW) {
                thSse2 += sse
                thDiff2 += absDiff
                n++
            } else {
                thSse2 = (thSse2 / ADAPTIVE_WINDOW) * ADAPTIVE_MULT
                thDiff2 = (thDiff2 / ADAPTIVE_WINDOW) * ADAPTIVE_MULT
                thSse = if (thSse2 < thSse1) thSse2 else thSse1
                thDiff = if (thDiff2 < thDiff1) thDiff2 else thDiff1
                isFirst2 = true
                n = 0
            }
        }

        // Random-noise temporary break: last 4 consecutive SSE values >= 2.0.
        var rntb = true
        for (k in HISTORY_100 - 4 until HISTORY_100) {
            if (!(sse4h[k] >= RNTB_THRESHOLD)) {
                rntb = false
                break
            }
        }
        randomNoiseTempBreak = rntb

        fun inWindow(offset: Int, length: Int): Boolean {
            if (offset == 0) return true
            val prior = priorSequences[priorSequences.size - offset]
            return prior > 0 && seq - prior in 0 until length
        }

        // Branch A: count excesses over the last 48 final sequence numbers.
        var condA = false
        if (!thSse.isNaN()) {
            val n1 = when {
                thSse < 0.05 -> 43
                thSse < 0.1 -> 40
                thSse < 0.5 -> 37
                else -> 34
            }
            var above = 0
            val threshold = maxOf(thSse, 0.001)
            for (offset in 0 until 48) {
                if (inWindow(offset, 48) && sse4h[sse4h.lastIndex - offset] > threshold) above++
            }
            condA = above >= n1
        }

        // Branch B: severe non-contact noise over the last 24 final sequence numbers.
        var severe = 0
        for (offset in 0 until 24) {
            val k = sse4h.lastIndex - offset
            if (inWindow(offset, 24) && sse4h[k] > BRANCH_B_SSE && !contactBad1h[k]) severe++
        }
        val condB = severe >= BRANCH_B_COUNT

        resultPartB = resultPrev || condA || condB
        resultPrev = resultPartB
    }

    private fun shift100(contactBad: Boolean, sse: Double, diff: Double) {
        System.arraycopy(contactBad1h, 1, contactBad1h, 0, HISTORY_100 - 1)
        contactBad1h[HISTORY_100 - 1] = contactBad
        System.arraycopy(sse4h, 1, sse4h, 0, HISTORY_100 - 1)
        sse4h[HISTORY_100 - 1] = sse
        System.arraycopy(diffPrev, 1, diffPrev, 0, HISTORY_100 - 1)
        diffPrev[HISTORY_100 - 1] = diff
    }

    private fun pushTdPastRange(flag: Boolean) {
        System.arraycopy(tdPastRange, 1, tdPastRange, 0, TD_RANGE - 1)
        tdPastRange[TD_RANGE - 1] = flag
    }

    private fun updateTd(acceptedCount: Int, slope100: Double) {
        if (!tdGateOpen(acceptedCount)) {
            pushTdPastRange(false)
            resultTd = false
            return
        }
        // Equal adjacent timestamps prevent evaluating new trios, but an
        // already latched result still applies in a consecutive TD window.
        for (k in 1 until WINDOW_180) {
            if (time1Min[k] == time1Min[k - 1]) {
                pushTdPastRange(false)
                resultTd = tdSumCond >= 2 || tdAnyCond
                return
            }
        }

        var sgSum = 0.0
        for (v in sg1Min) sgSum += v
        val meanSg = sgSum / WINDOW_180
        val thr2 = 0.02 * meanSg
        val thr3 = 0.002 * meanSg

        // Stage m1: strict local maxima in 1..177.
        val t1Max = IntArray(MAX_PEAKS)
        var m1Count = 0
        for (i in 1..WINDOW_180 - 3) {
            val cur = inA1Min[i]
            if (cur > inA1Min[i - 1] && cur > inA1Min[i + 1]) {
                t1Max[m1Count++] = i
            }
        }
        if (m1Count < 2) {
            pushTdPastRange(false)
            resultTd = tdSumCond >= 2 || tdAnyCond
            return
        }

        // Stage m2: optional +-2 shift and close/small-step peak pruning.
        val shifted = IntArray(m1Count)
        if (t1Max[0] <= 2) {
            System.arraycopy(t1Max, 0, shifted, 0, m1Count)
        } else {
            for (k in 0 until m1Count) {
                val p = t1Max[k]
                var best = p - 2
                var bestVal = inA1Min[best]
                for (j in p - 1..p + 2) {
                    if (inA1Min[j] > bestVal) {
                        bestVal = inA1Min[j]
                        best = j
                    }
                }
                shifted[k] = best
            }
        }
        val w = (meanSg / 10.0).toInt()
        val t2Max = IntArray(m1Count)
        t2Max[0] = shifted[0]
        var m2Count = 1
        for (k in 1 until m1Count) {
            val cur = shifted[k]
            val prev = shifted[k - 1]
            if (cur == prev) continue
            if (cur - prev <= w && abs(inA1Min[cur] - inA1Min[prev]) < thr2) continue
            t2Max[m2Count++] = cur
        }

        // Stage m3: drop flat-neighbourhood interior peaks.
        val t3Max = IntArray(m2Count)
        var m3Count = 0
        for (k in 0 until m2Count) {
            val p = t2Max[k]
            var keep = p < 6 || p > 174
            if (!keep) {
                for (j in p - 5..p + 5) {
                    if (abs(inA1Min[j] - inA1Min[j - 1]) >= thr3) {
                        keep = true
                        break
                    }
                }
            }
            if (keep) t3Max[m3Count++] = p
        }

        // Stage t1 & t2: adjacent peak-valley-peak trios with max(d1, d2) >= thr2.
        val t2P1 = IntArray(m3Count)
        val t2V = IntArray(m3Count)
        val t2P2 = IntArray(m3Count)
        var t2Count = 0
        for (k in 0 until m3Count - 1) {
            val p1 = t3Max[k]
            val p2 = t3Max[k + 1]
            var v = p1
            var vVal = inA1Min[p1]
            for (j in p1 + 1..p2) {
                if (inA1Min[j] < vVal) {
                    vVal = inA1Min[j]
                    v = j
                }
            }
            val d1 = inA1Min[p1] - vVal
            val d2 = inA1Min[p2] - vVal
            if (maxOf(d1, d2) >= thr2) {
                t2P1[t2Count] = p1
                t2V[t2Count] = v
                t2P2[t2Count] = p2
                t2Count++
            }
        }

        // Stage t3: merge weak-right + weak-left adjacent pair when |inA[np1] - inA[p2]| < thr2.
        val t3P1 = IntArray(t2Count)
        val t3V = IntArray(t2Count)
        val t3P2 = IntArray(t2Count)
        var t3Count = 0
        var idx = 0
        while (idx < t2Count) {
            val p1 = t2P1[idx]
            val v = t2V[idx]
            val p2 = t2P2[idx]
            val d2 = inA1Min[p2] - inA1Min[v]
            if (idx + 1 < t2Count) {
                val np1 = t2P1[idx + 1]
                val nv = t2V[idx + 1]
                val np2 = t2P2[idx + 1]
                val nd1 = inA1Min[np1] - inA1Min[nv]
                if (d2 < thr2 && nd1 < thr2 && abs(inA1Min[np1] - inA1Min[p2]) < thr2) {
                    t3P1[t3Count] = p1
                    t3V[t3Count] = nv
                    t3P2[t3Count] = np2
                    t3Count++
                    idx += 2
                    continue
                }
            }
            t3P1[t3Count] = p1
            t3V[t3Count] = v
            t3P2[t3Count] = p2
            t3Count++
            idx++
        }

        // Stage t4/t5: extend weak right/left peak to adjacent trio's peak when >= thr2 higher.
        for (i in 0 until t3Count) {
            if (i + 1 < t3Count) {
                val p2 = t3P2[i]
                val np1 = t3P1[i + 1]
                if ((inA1Min[p2] - inA1Min[t3V[i]]) < thr2 && (inA1Min[np1] - inA1Min[p2]) >= thr2) {
                    t3P2[i] = np1
                }
            }
            if (i > 0) {
                val p1 = t3P1[i]
                val pp2 = t3P2[i - 1]
                if ((inA1Min[p1] - inA1Min[t3V[i]]) < thr2 && (inA1Min[pp2] - inA1Min[p1]) >= thr2) {
                    t3P1[i] = pp2
                }
            }
        }

        // Stage t6: drop v == p1; if immediately preceded by a non-(v == p1) trio, extend its p2.
        val isVp1 = BooleanArray(t3Count) { t3V[it] == t3P1[it] }
        val t6P1 = IntArray(t3Count)
        val t6V = IntArray(t3Count)
        val t6P2 = IntArray(t3Count)
        var t6Count = 0
        for (i in 0 until t3Count) {
            if (isVp1[i]) {
                if (i > 0 && !isVp1[i - 1] && t6Count > 0) {
                    t6P2[t6Count - 1] = t3P2[i]
                }
            } else {
                t6P1[t6Count] = t3P1[i]
                t6V[t6Count] = t3V[i]
                t6P2[t6Count] = t3P2[i]
                t6Count++
            }
        }

        // Stage t7: drop v == p2 or asymmetric trio with (x + y - xy) / (1 - xy) < C_T7_ASYM.
        val t7P1 = IntArray(t6Count)
        val t7V = IntArray(t6Count)
        val t7P2 = IntArray(t6Count)
        var t7Count = 0
        for (i in 0 until t6Count) {
            val p1 = t6P1[i]
            val v = t6V[i]
            val p2 = t6P2[i]
            if (v == p2 || v == p1) continue
            val d1 = inA1Min[p1] - inA1Min[v]
            val d2 = inA1Min[p2] - inA1Min[v]
            if (d1 <= 0.0 && d2 <= 0.0) continue
            val dt1 = (time1Min[v] - time1Min[p1]).toDouble()
            val dt2 = (time1Min[p2] - time1Min[v]).toDouble()
            var drop = false
            if (d2 > 0.0 && d1 < d2) {
                val x = dt1 / (dt1 + dt2)
                val y = d1 / d2
                if ((x + y - x * y) / (1.0 - x * y) < C_T7_ASYM) drop = true
            }
            if (d1 > 0.0 && d2 < d1) {
                val x = dt2 / (dt1 + dt2)
                val y = d2 / d1
                if ((x + y - x * y) / (1.0 - x * y) < C_T7_ASYM) drop = true
            }
            if (!drop) {
                t7P1[t7Count] = p1
                t7V[t7Count] = v
                t7P2[t7Count] = p2
                t7Count++
            }
        }

        if (t7Count == 0) {
            pushTdPastRange(false)
            resultTd = tdSumCond >= 2 || tdAnyCond
            return
        }

        // Stage t8: for adjacent shared-peak trios with span <= 1205 s, extend left trio's p2 and take deeper valley.
        val t8P1 = t7P1.copyOf(t7Count)
        val t8V = t7V.copyOf(t7Count)
        val t8P2 = t7P2.copyOf(t7Count)
        for (i in 0 until t7Count - 1) {
            if (t7P2[i] == t7P1[i + 1] && (time1Min[t7P2[i + 1]] - time1Min[t7P1[i]]) <= TD_T8_SPAN_SECONDS) {
                t8P2[i] = t7P2[i + 1]
                t8V[i] = if (inA1Min[t7V[i]] <= inA1Min[t7V[i + 1]]) t7V[i] else t7V[i + 1]
            }
        }

        // Stage t9 (span <= 1201 s) & Stage t10 (both drops >= 0.2 * slope100).
        val thr10 = 0.2 * slope100
        val t10P1 = IntArray(t7Count)
        val t10V = IntArray(t7Count)
        val t10P2 = IntArray(t7Count)
        var t10Count = 0
        for (i in 0 until t7Count) {
            val p1 = t8P1[i]
            val v = t8V[i]
            val p2 = t8P2[i]
            if ((time1Min[p2] - time1Min[p1]) <= TD_T9_SPAN_SECONDS &&
                (inA1Min[p1] - inA1Min[v]) >= thr10 &&
                (inA1Min[p2] - inA1Min[v]) >= thr10
            ) {
                t10P1[t10Count] = p1
                t10V[t10Count] = v
                t10P2[t10Count] = p2
                t10Count++
            }
        }

        // Stage cnt: t10Count - rising edges of c[j].
        val cnt = if (t10Count <= 1) {
            t10Count
        } else {
            var rising = 0
            var prevC = false
            for (j in 0 until t10Count - 1) {
                val c = inA1Min[t10V[j]] >= inA1Min[t10V[j + 1]] &&
                    ((time1Min[t10P2[j + 1]] - time1Min[t10P1[j]]) <= TD_T9_SPAN_SECONDS ||
                        t10P1[j + 1] < t10P2[j])
                if (c && !prevC) rising++
                prevC = c
            }
            t10Count - rising
        }

        // TD latch and temporary-break state machine.
        val prevTb = tdPastRange[TD_RANGE - 1]
        var allOnes = true
        for (flag in tdPastRange) {
            if (!flag) {
                allOnes = false
                break
            }
        }
        val tb: Boolean
        if (cnt >= 5) {
            tb = false
            tdAnyCond = true
        } else if (allOnes) {
            tb = false
        } else if (cnt == 4) {
            tb = true
            if (!prevTb) tdSumCond++
        } else if (prevTb) {
            tb = true
        } else {
            tb = false
        }
        pushTdPastRange(tb)
        resultTd = tdSumCond >= 2 || tdAnyCond
    }

    private fun tdGateOpen(acceptedCount: Int): Boolean {
        if (acceptedCount < TD_MIN_ACCEPTED) return false
        for (k in 1 until TD_RANGE) {
            if (accuSeq[k] - accuSeq[k - 1] != 1) return false
        }
        val firstTime = time1Min[0]
        if (firstTime <= 0L) return false
        return time1Min[WINDOW_180 - 1] - firstTime <= TD_MAX_WINDOW_SECONDS
    }

    fun write(o: DataOutputStream) {
        o.writeDouble(thSse1)
        o.writeDouble(thSse2)
        o.writeDouble(thSse)
        o.writeDouble(thDiff1)
        o.writeDouble(thDiff2)
        o.writeDouble(thDiff)
        o.writeInt(n)
        o.writeBoolean(isFirst0)
        o.writeBoolean(isFirst1)
        o.writeBoolean(isFirst2)
        o.writeDouble(prevLast1MinCurr)
        o.writeDouble(prevTranInA5Min)
        for (b in contactBad1h) o.writeBoolean(b)
        for (v in sse4h) o.writeDouble(v)
        for (v in diffPrev) o.writeDouble(v)
        for (v in sg1Min) o.writeDouble(v)
        for (t in time1Min) o.writeLong(t)
        for (v in inA1Min) o.writeDouble(v)
        o.writeBoolean(resultPrev)
        for (b in tdPastRange) o.writeBoolean(b)
        o.writeInt(tdSumCond)
        o.writeBoolean(tdAnyCond)
        for (s in accuSeq) o.writeInt(s)
    }

    fun read(i: DataInputStream) {
        thSse1 = i.readDouble()
        thSse2 = i.readDouble()
        thSse = i.readDouble()
        thDiff1 = i.readDouble()
        thDiff2 = i.readDouble()
        thDiff = i.readDouble()
        n = i.readInt()
        isFirst0 = i.readBoolean()
        isFirst1 = i.readBoolean()
        isFirst2 = i.readBoolean()
        prevLast1MinCurr = i.readDouble()
        prevTranInA5Min = i.readDouble()
        for (k in contactBad1h.indices) contactBad1h[k] = i.readBoolean()
        for (k in sse4h.indices) sse4h[k] = i.readDouble()
        for (k in diffPrev.indices) diffPrev[k] = i.readDouble()
        for (k in sg1Min.indices) sg1Min[k] = i.readDouble()
        for (k in time1Min.indices) time1Min[k] = i.readLong()
        for (k in inA1Min.indices) inA1Min[k] = i.readDouble()
        resultPrev = i.readBoolean()
        for (k in tdPastRange.indices) tdPastRange[k] = i.readBoolean()
        tdSumCond = i.readInt()
        tdAnyCond = i.readBoolean()
        for (k in accuSeq.indices) accuSeq[k] = i.readInt()
        randomNoiseTempBreak = false
        resultPartB = false
        resultTd = false
    }

    fun restoreVendor(b: ByteBuffer, hasAccepted: Boolean) {
        fun u8(o: Int) = b.get(o).toInt() and 0xff
        fun u16(o: Int) = b.getShort(o).toInt() and 0xffff
        fun u32(o: Int) = b.getInt(o).toLong() and 0xffffffffL
        fun f64(o: Int) = b.getDouble(o)

        thSse1 = f64(19448)
        thSse2 = f64(19456)
        thSse = f64(19464)
        thDiff1 = f64(19472)
        thDiff2 = f64(19480)
        thDiff = f64(19488)
        n = u16(19496)
        isFirst0 = u8(19498) != 0
        isFirst1 = u8(19499) != 0
        isFirst2 = u8(19500) != 0
        prevLast1MinCurr = f64(19504)
        for (k in 0 until HISTORY_100) contactBad1h[k] = u8(19512 + k) != 0
        for (k in 0 until HISTORY_100) sse4h[k] = f64(19616 + 8 * k)
        for (k in 0 until HISTORY_100) diffPrev[k] = f64(20416 + 8 * k)
        for (k in 0 until WINDOW_180) sg1Min[k] = f64(21216 + 8 * k)
        for (k in 0 until WINDOW_180) time1Min[k] = u32(22656 + 4 * k)
        for (k in 0 until WINDOW_180) inA1Min[k] = f64(23376 + 8 * k)
        resultPrev = u8(24816) != 0
        for (k in 0 until TD_RANGE) tdPastRange[k] = u8(24817 + k) != 0
        tdSumCond = u16(24854)
        tdAnyCond = u8(24856) != 0
        for (k in 0 until TD_RANGE) accuSeq[k] = u16(1610 + 2 * (829 + k))
        prevTranInA5Min = if (hasAccepted) {
            CareSensAirCalibration.trimmedMean(inA1Min.copyOfRange(WINDOW_180 - 5, WINDOW_180))
        } else {
            0.0
        }
        randomNoiseTempBreak = false
        resultPartB = false
        resultTd = false
    }

    companion object {
        internal const val HISTORY_100 = 100
        internal const val WINDOW_180 = 180
        internal const val TD_RANGE = 36
        private const val MAX_PEAKS = 90
        private const val WARMUP_SEQ = 24
        private const val ADAPTIVE_WINDOW = 288
        private const val ADAPTIVE_MULT = 10.0
        private const val CONTACT_BAD_DROP = 0.5
        private const val RNTB_THRESHOLD = 2.0
        private const val BRANCH_B_SSE = 3.0
        private const val BRANCH_B_COUNT = 12
        private const val TD_MIN_ACCEPTED = 864
        private const val TD_MAX_WINDOW_SECONDS = 11400L
        private const val TD_T8_SPAN_SECONDS = 1205L
        private const val TD_T9_SPAN_SECONDS = 1201L
        internal const val C_T7_ASYM = 0.10968708067307

        // Exact serialized size in bytes, used by version-compatibility tests.
        internal const val SERIALIZED_BYTES =
            8 * Double.SIZE_BYTES +        // thSse1..thDiff, prevLast1MinCurr, prevTranInA5Min
                Int.SIZE_BYTES +           // n
                3 +                        // isFirst0..2
                HISTORY_100 +              // contactBad1h
                HISTORY_100 * Double.SIZE_BYTES + // sse4h
                HISTORY_100 * Double.SIZE_BYTES + // diffPrev
                WINDOW_180 * Double.SIZE_BYTES +  // sg1Min
                WINDOW_180 * Long.SIZE_BYTES +    // time1Min
                WINDOW_180 * Double.SIZE_BYTES +  // inA1Min
                1 +                        // resultPrev
                TD_RANGE +                 // tdPastRange
                Int.SIZE_BYTES +           // tdSumCond
                1 +                        // tdAnyCond
                TD_RANGE * Int.SIZE_BYTES  // accuSeq
    }
}
