package tk.glucodata.drivers.futan

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure-Kotlin port of the Cofoe / Futan native `libalgorithm_shared.so` V2.1.16 pipeline
 * (`Futan 1.1.2.6` arm64-v8a / `可孚孚探 1.0.0.0` arm64-v8a) including its Java/JNI
 * `MyFullJni.nativeSequence` invocation and JSON state-serialization semantics.
 *
 * Serialization note (`ctx + 0x14`, JSON key `"trend_flag"`):
 * `V2.1.16` `process_sequence` contains a low-current streak override stored at `ctx + 0x14`.
 * `get_algorithm_var` serializes `ctx + 0x14` as `"trend_flag"`, but `set_algorithm_var` never
 * deserializes it back. Because `MyFullJni.nativeSequence` calls `init_algorithm_context` (which
 * zeroes `ctx + 0x14`) followed by `set_algorithm_var` on every step, that streak counter always
 * enters `process_sequence` as `0` in the shipping vendor apps and the low-current override is
 * dormant. This implementation matches the observable vendor application behavior rather than
 * inadvertently activating that dormant native branch.
 */
class FutanAlgorithm {
    private val state = FutanTables.grid.copyOf()
    private val scratch = DoubleArray(151)

    // moduleA state (10-element rolling current/temperature buffers and abnormal flags)
    private val maBuf1 = FloatArray(10)
    private val maBuf2 = FloatArray(10)
    private val maBuf3 = IntArray(10)
    private val maBuf4 = IntArray(10)
    private val maBuf5 = FloatArray(10)
    private val maBuf6 = FloatArray(10)
    private var maLastRawTemp = 0f

    // moduleB state (3-sample drop detector)
    private val mbBuf = FloatArray(3)
    private var mbFlagIndex = 0

    // moduleD state (12-sample temperature window feeding the 151-node thermal diffusion model)
    private var window = FloatArray(12) { 31.5f }

    // moduleE state (1D Kalman filter: Q=0.2 for order<=588, Q=0.8 for order>588, R=1.0)
    private var kalmanX = 0f
    private var kalmanP = 0f
    private var kalmanQ = 0.8f
    private var kalmanR = 1.0f

    // moduleG state (early-life low-glucose gain/offset compensation)
    private var gEnabled = true
    private val gBuf = FloatArray(5)
    private var gV2 = 0f
    private var gV3 = 0
    private var gV4 = 0f
    private var gV5 = 0
    private var gV6 = 0
    private var gV7 = 0
    private var gV8 = 0
    private var gV9 = 0
    private var gV10 = 0f
    private var gV11 = 0f
    private var gV12 = 0f
    private var gV13 = 100f

    // moduleH state (multi-day 20th-percentile drift compensation)
    private val mhBuf1 = FloatArray(14)
    private var mhVar2 = 1.0f
    private val mhBuf2 = FloatArray(288)
    private var mhVar3 = 0f
    private var mhVar4 = 0f

    // moduleJ state (RLS autoregressive lag-compensation predictor)
    private var mjPredH = 6
    private var mjMu = 0.3f
    private var mjLastAlarm = 0
    private var mjAlarmTh = 70
    private var mjShutoffAlarm = 12
    private var mjStep = 0
    private var mjStartup = 1
    private var mjAfterNan = 0
    private var mjAlarmFlag = 0
    private var mjP = 10.0f
    private var mjAhat = 1.0f
    private var mjPsi = 0f
    private val mjLastPred = FloatArray(6) { Float.NaN }

    // Last step flags returned by cofoe_sequence
    var lastAbnormalFlag: Int = 0
        private set
    var lastSensorInvalidFlag: Int = 0
        private set

    fun beginSequence() {
        maBuf1.fill(0f)
        maBuf2.fill(0f)
        maBuf3.fill(0)
        maBuf4.fill(0)
        maBuf5.fill(0f)
        maBuf6.fill(0f)
        maLastRawTemp = 0f

        mbBuf.fill(0f)
        mbFlagIndex = 0

        window = FloatArray(12) { 31.5f }

        kalmanX = 0f
        kalmanP = 0f
        kalmanQ = 0.8f
        kalmanR = 1.0f

        gEnabled = true
        gBuf.fill(0f)
        gV2 = 0f
        gV3 = 0
        gV4 = 0f
        gV5 = 0
        gV6 = 0
        gV7 = 0
        gV8 = 0
        gV9 = 0
        gV10 = 0f
        gV11 = 0f
        gV12 = 0f
        gV13 = 100f

        mhBuf1.fill(0f)
        mhVar2 = 1.0f
        mhBuf2.fill(0f)
        mhVar3 = 0f
        mhVar4 = 0f

        mjPredH = 6
        mjMu = 0.3f
        mjLastAlarm = 0
        mjAlarmTh = 70
        mjShutoffAlarm = 12
        mjStep = 0
        mjStartup = 1
        mjAfterNan = 0
        mjAlarmFlag = 0
        mjP = 10.0f
        mjAhat = 1.0f
        mjPsi = 0f
        mjLastPred.fill(Float.NaN)

        lastAbnormalFlag = 0
        lastSensorInvalidFlag = 0
    }

    fun resetAll() {
        FutanTables.grid.copyInto(state)
        beginSequence()
    }

    /**
     * Re-anchors gap-sensitive state after a sensor-confirmed permanent gap ending at [toOrder]
     * (0-based BLE order): resets the RLS predictor so it cannot extrapolate across stale samples,
     * clears stale pre-gap current-jump buffers, and retires early-life moduleG past order 600.
     */
    fun onPermanentGap(toOrder: Int) {
        predictionReset()
        kalmanX = 0f
        kalmanP = 0f
        maBuf1.fill(0f)
        maBuf3.fill(0)
        maBuf5.fill(0f)
        if (toOrder + 1 >= 600) {
            gEnabled = false
        }
    }

    data class Snapshot(
        val state: DoubleArray,
        val window: FloatArray,
        val kalmanX: Float,
        val kalmanP: Float,
        val kalmanQ: Float,
        val kalmanR: Float,
        val gEnabled: Boolean,
        val gBuf: FloatArray,
        val gV2: Float,
        val gV3: Int,
        val gV4: Float,
        val gV5: Int,
        val gV6: Int,
        val gV7: Int,
        val gV8: Int,
        val gV9: Int,
        val gV10: Float,
        val gV11: Float,
        val gV12: Float,
        val gV13: Float,
        val maBuf1: FloatArray,
        val maBuf2: FloatArray,
        val maBuf3: IntArray,
        val maBuf4: IntArray,
        val maBuf5: FloatArray,
        val maBuf6: FloatArray,
        val maLastRawTemp: Float,
        val mbBuf: FloatArray,
        val mbFlagIndex: Int,
        val mhBuf1: FloatArray,
        val mhVar2: Float,
        val mhBuf2: FloatArray,
        val mhVar3: Float,
        val mhVar4: Float,
        val mjPredH: Int,
        val mjMu: Float,
        val mjLastAlarm: Int,
        val mjAlarmTh: Int,
        val mjShutoffAlarm: Int,
        val mjStep: Int,
        val mjStartup: Int,
        val mjAfterNan: Int,
        val mjAlarmFlag: Int,
        val mjP: Float,
        val mjAhat: Float,
        val mjPsi: Float,
        val mjLastPred: FloatArray,
        val lastAbnormalFlag: Int,
        val lastSensorInvalidFlag: Int,
    )

    fun snapshot(): Snapshot = Snapshot(
        state = state.copyOf(),
        window = window.copyOf(),
        kalmanX = kalmanX,
        kalmanP = kalmanP,
        kalmanQ = kalmanQ,
        kalmanR = kalmanR,
        gEnabled = gEnabled,
        gBuf = gBuf.copyOf(),
        gV2 = gV2,
        gV3 = gV3,
        gV4 = gV4,
        gV5 = gV5,
        gV6 = gV6,
        gV7 = gV7,
        gV8 = gV8,
        gV9 = gV9,
        gV10 = gV10,
        gV11 = gV11,
        gV12 = gV12,
        gV13 = gV13,
        maBuf1 = maBuf1.copyOf(),
        maBuf2 = maBuf2.copyOf(),
        maBuf3 = maBuf3.copyOf(),
        maBuf4 = maBuf4.copyOf(),
        maBuf5 = maBuf5.copyOf(),
        maBuf6 = maBuf6.copyOf(),
        maLastRawTemp = maLastRawTemp,
        mbBuf = mbBuf.copyOf(),
        mbFlagIndex = mbFlagIndex,
        mhBuf1 = mhBuf1.copyOf(),
        mhVar2 = mhVar2,
        mhBuf2 = mhBuf2.copyOf(),
        mhVar3 = mhVar3,
        mhVar4 = mhVar4,
        mjPredH = mjPredH,
        mjMu = mjMu,
        mjLastAlarm = mjLastAlarm,
        mjAlarmTh = mjAlarmTh,
        mjShutoffAlarm = mjShutoffAlarm,
        mjStep = mjStep,
        mjStartup = mjStartup,
        mjAfterNan = mjAfterNan,
        mjAlarmFlag = mjAlarmFlag,
        mjP = mjP,
        mjAhat = mjAhat,
        mjPsi = mjPsi,
        mjLastPred = mjLastPred.copyOf(),
        lastAbnormalFlag = lastAbnormalFlag,
        lastSensorInvalidFlag = lastSensorInvalidFlag,
    )

    fun restore(snapshot: Snapshot) {
        snapshot.state.copyInto(state)
        snapshot.window.copyInto(window)
        kalmanX = snapshot.kalmanX
        kalmanP = snapshot.kalmanP
        kalmanQ = snapshot.kalmanQ
        kalmanR = snapshot.kalmanR
        gEnabled = snapshot.gEnabled
        snapshot.gBuf.copyInto(gBuf)
        gV2 = snapshot.gV2
        gV3 = snapshot.gV3
        gV4 = snapshot.gV4
        gV5 = snapshot.gV5
        gV6 = snapshot.gV6
        gV7 = snapshot.gV7
        gV8 = snapshot.gV8
        gV9 = snapshot.gV9
        gV10 = snapshot.gV10
        gV11 = snapshot.gV11
        gV12 = snapshot.gV12
        gV13 = snapshot.gV13
        snapshot.maBuf1.copyInto(maBuf1)
        snapshot.maBuf2.copyInto(maBuf2)
        snapshot.maBuf3.copyInto(maBuf3)
        snapshot.maBuf4.copyInto(maBuf4)
        snapshot.maBuf5.copyInto(maBuf5)
        snapshot.maBuf6.copyInto(maBuf6)
        maLastRawTemp = snapshot.maLastRawTemp
        snapshot.mbBuf.copyInto(mbBuf)
        mbFlagIndex = snapshot.mbFlagIndex
        snapshot.mhBuf1.copyInto(mhBuf1)
        mhVar2 = snapshot.mhVar2
        snapshot.mhBuf2.copyInto(mhBuf2)
        mhVar3 = snapshot.mhVar3
        mhVar4 = snapshot.mhVar4
        mjPredH = snapshot.mjPredH
        mjMu = snapshot.mjMu
        mjLastAlarm = snapshot.mjLastAlarm
        mjAlarmTh = snapshot.mjAlarmTh
        mjShutoffAlarm = snapshot.mjShutoffAlarm
        mjStep = snapshot.mjStep
        mjStartup = snapshot.mjStartup
        mjAfterNan = snapshot.mjAfterNan
        mjAlarmFlag = snapshot.mjAlarmFlag
        mjP = snapshot.mjP
        mjAhat = snapshot.mjAhat
        mjPsi = snapshot.mjPsi
        snapshot.mjLastPred.copyInto(mjLastPred)
        lastAbnormalFlag = snapshot.lastAbnormalFlag
        lastSensorInvalidFlag = snapshot.lastSensorInvalidFlag
    }

    /**
     * Runs one step of `V2.1.16` `cofoe_sequence` matching `MyFullJni.nativeSequence`.
     *
     * Note: `V2.1.16` `init_algorithm_context` hardcodes `p = 1.05f` (`VENDOR_P`); callers
     * pass `VENDOR_P` by default and `p` is enforced to `VENDOR_P` unless explicitly overridden
     * for diagnostic testing.
     */
    fun sequence(
        adc: FloatArray,
        temperatureC: Float,
        k: Float,
        b: Float,
        order: Int,
        p: Float = VENDOR_P,
    ): Float {
        // V2.1.16 init_algorithm_context enforces p = 1.05f when called from nativeSequence;
        // work = k * effectiveP (moduleC_fun returns work).
        val work = k * p
        val pre = preprocessAdc(adc)
        val (filteredPre, filteredTemp, abnormal) = moduleA(order, pre, b, temperatureC, work)
        val compensatedPre = moduleD(filteredPre, filteredTemp)
        val rawGlucose = moduleM(compensatedPre, b, work)
        val kalmanOut = moduleE(order, rawGlucose)
        val gOut = moduleG(order, kalmanOut)
        val hOut = moduleH(order, gOut)
        val invalid = moduleB(order, hOut)

        // Dynamic moduleJ forgetting factor mu based on 14-day moduleH 20th-percentile mean > 3.9
        var sumAbove = 0f
        var countAbove = 0
        for (i in 0 until 14) {
            val v = mhBuf1[i]
            if (v > 3.9f) {
                sumAbove += v
                countAbove++
            }
        }
        val avgAbove = if (countAbove >= 1) sumAbove / countAbove.toFloat() else 0f
        mjMu = if (countAbove >= 1 && hOut >= avgAbove * 1.2f && hOut <= avgAbove * 1.7f) {
            0.6f
        } else {
            0.3f
        }

        // process_sequence passes maBuf3[9] (current-step current abnormal flag) to moduleJ_fun
        var out = moduleJ(order, hOut, maBuf3[9])
        lastAbnormalFlag = abnormal
        lastSensorInvalidFlag = invalid

        // V2.1.16 post-processing: readings below 5.5 mmol/L are scaled by 1.08 in double precision
        if (out.toDouble() < 5.5) {
            out = (out.toDouble() * 1.08).toFloat()
        }
        return abs(out.toDouble()).toFloat()
    }

    private data class ModuleAOutput(
        val filteredPre: Float,
        val filteredTemp: Float,
        val abnormalFlag: Int,
    )

    private fun moduleA(
        order: Int,
        pre: Float,
        b: Float,
        temperatureC: Float,
        work: Float,
    ): ModuleAOutput {
        moduleAFun1(order, pre, b, work)
        moduleAFun2(order, temperatureC)
        var sum3 = 0
        var sum4 = 0
        for (i in 0 until 10) {
            sum3 += maBuf3[i]
            sum4 += maBuf4[i]
        }
        val abnormal = if (sum3 >= 5 || sum4 >= 5) 1 else 0
        return ModuleAOutput(maBuf5[9], maBuf6[9], abnormal)
    }

    private fun moduleAFun1(order: Int, pre: Float, b: Float, work: Float) {
        var outPre = pre
        var flag = 0
        val est = (pre - b) / work
        for (i in 0 until 9) {
            maBuf1[i] = maBuf1[i + 1]
            maBuf3[i] = maBuf3[i + 1]
            maBuf5[i] = maBuf5[i + 1]
        }
        maBuf1[9] = est
        maBuf5[9] = pre
        if (order <= 9) return

        if (est.toDouble() < 1.0) {
            flag = 1
            outPre = (1.0 * work.toDouble()).toFloat()
        } else if (est.toDouble() > 30.0) {
            flag = 1
            outPre = (30.0 * work.toDouble()).toFloat()
        }

        val prevEst = maBuf1[8]
        if (prevEst == 0f && maBuf5[8] == 0f) {
            maBuf5[9] = outPre
            maBuf3[9] = flag
            return
        }
        val diff = abs((est - prevEst).toDouble()).toFloat()
        val rel = diff / prevEst
        if (diff.toDouble() > 4.0 || (rel.toDouble() > 0.35 && est >= 1.5f)) {
            flag = 1
            for (j in 8 downTo 2) {
                if (maBuf3[j] != 1) {
                    outPre = maBuf5[j]
                    break
                }
                if (j == 2) {
                    outPre = maBuf5[1]
                }
            }
        }
        maBuf5[9] = outPre
        maBuf3[9] = flag
    }

    private fun moduleAFun2(order: Int, temperatureC: Float) {
        var outTemp = temperatureC
        var flag = 0
        var allOutOfRange = 1
        for (i in 0 until 9) {
            maBuf2[i] = maBuf2[i + 1]
            maBuf4[i] = maBuf4[i + 1]
            maBuf6[i] = maBuf6[i + 1]
            if (maBuf2[i] < 45f && maBuf2[i] > 10f) {
                allOutOfRange = 0
            }
        }
        maBuf2[9] = temperatureC
        maBuf6[9] = temperatureC
        maLastRawTemp = maBuf2[8]
        if (maBuf2[9] < 45f && maBuf2[9] > 10f) {
            allOutOfRange = 0
        }

        if (order > 9) {
            if (temperatureC < 10f || temperatureC > 45f) {
                flag = 1
            }
            if (abs((temperatureC - maBuf2[8]).toDouble()) > 10.0) {
                flag = 1
            }
            if (flag == 1) {
                outTemp = maBuf6[8]
            } else {
                val d1 = maBuf2[9] - maLastRawTemp
                if (abs(d1.toDouble()) > 6.0) {
                    val d2 = maLastRawTemp - maBuf2[7]
                    if (abs(d2.toDouble()) > 6.0 && ((d1 > 0f && d2 > 0f) || (d1 < 0f && d2 < 0f))) {
                        maBuf2[8] = maLastRawTemp
                    } else {
                        outTemp = maBuf2[8]
                    }
                }
            }
            if (allOutOfRange != 0) {
                outTemp = 31.5f
            }
            maBuf6[9] = outTemp
            maBuf4[9] = flag
        }

        if (temperatureC.toDouble() < 1.0) {
            maBuf6[9] = 31.5f
            maBuf4[9] = flag
        }
    }

    private fun moduleD(pre: Float, temperatureC: Float): Float {
        for (i in 0 until 11) window[i] = window[i + 1]
        window[11] = temperatureC
        runSimu()
        val stat = (state[59] - 1.0).coerceIn(27.0, 38.0)
        val exp = 32.3f - stat.toFloat()
        val ratio = 1.0930000534057617f.pow(exp)
        return pre * ratio
    }

    private fun moduleM(d: Float, b: Float, work: Float): Float = (d - b) / work

    private fun runSimu() {
        for (o in 1..11) {
            val prev = window[o - 1].toDouble()
            val cur = window[o].toDouble()
            for (i in 1..10) {
                val weight = i * 0.1
                val x = weight * cur + prev * (1.0 - weight)
                val increment = (37.0 - x) * 0.10327022375215146 * 0.1
                for (j in 0 until 151) scratch[j] = state[j] + increment
                val matrix = FutanTables.matrix
                var row = 0
                while (row < 151) {
                    val base = row * 151
                    var sum = 0.0
                    for (j in 0 until 151) sum += matrix[base + j] * scratch[j]
                    state[row] = sum
                    row++
                }
                state[0] = x
                state[150] = 37.0
            }
        }
    }

    private fun moduleE(order: Int, value: Float): Float {
        kalmanQ = if (order <= 588) 0.2f else 0.8f
        kalmanR = 1.0f
        if (order > 1 && !(kalmanX == 0f && kalmanP == 0f)) {
            val gain = kalmanP / (kalmanP + kalmanR)
            val next = kalmanX + gain * (value - kalmanX)
            kalmanP = (1f - gain) * kalmanP + kalmanQ
            kalmanX = next
        } else {
            kalmanX = value
        }
        return kalmanX
    }

    private fun moduleG(order: Int, value: Float): Float {
        if (!gEnabled) return value
        for (i in 0..3) gBuf[i] = gBuf[i + 1]
        gBuf[4] = value
        if (order >= 6) {
            if (value > gV12) gV12 = value
            if (value < gV13) gV13 = value
        }
        var result = if (order in 12 until 588) {
            moduleGInner(order, value)
        } else {
            value
        }
        if (order == 288) {
            val disabled = if (gV12 > 9f) gV13.toDouble() > 3.9 else gV13.toDouble() > 3.0
            if (disabled) gEnabled = false
        } else if (order in 588..600) {
            if (gV4.toDouble() > 1e-6) gV4 = moduleGDecay(gV4, 588, order, 0.9f)
            if (gV2.toDouble() < -1e-6) gV2 = moduleGDecay(gV2, 588, order, 0.9f)
            result = gV4 + result / (gV2 + 1f)
        }
        if (order == 600) gEnabled = false
        val previous = gV11
        if (previous > 0f &&
            abs((result - previous).toDouble() + 1e-6) / (previous.toDouble() + 1e-6) > 0.3 &&
            abs((result - value).toDouble()) > 2.0
        ) {
            result = (result + previous) / 2f
        }
        gV11 = result
        return result
    }

    private fun moduleGDecay(current: Float, startOrder: Int, order: Int, factor: Float): Float =
        if (order - startOrder > 24) 0f else current * factor

    private fun moduleGInner(order: Int, value: Float): Float {
        var fitted = value / (1.0f + gV2) + gV4
        val v10 = gV10
        if (gV6 == 0) {
            if (value.toDouble() < 3.5) {
                if (v10 < 0.4f) gV2 = -0.2f
            } else if (value.toDouble() < 3.9) {
                if (v10 < -0.8f) gV2 = -0.15f
                else if (v10 < 0.4f) gV2 = -0.1f
            } else if (value.toDouble() < 4.4) {
                if (v10 < -0.8f) gV2 = -0.1f
                else if (v10 < 0.4f) gV2 = -0.05f
            }
            if (gV2.toDouble() < -1e-6) {
                gV3 = 1
                gV6 = 0
            }
        }
        if (gV3 == 1 && gV8 == 0) {
            when {
                fitted.toDouble() < 3.0 -> {
                    fitted = (fitted.toDouble() + 1.0).toFloat()
                    gV4 = (gV4.toDouble() + 1.0).toFloat()
                }
                fitted.toDouble() < 3.5 -> {
                    fitted = (fitted.toDouble() + 0.7).toFloat()
                    gV4 = (gV4.toDouble() + 0.7).toFloat()
                }
                fitted.toDouble() < 4.0 -> {
                    fitted = (fitted.toDouble() + 0.5).toFloat()
                    gV4 = (gV4.toDouble() + 0.5).toFloat()
                }
            }
            if (fitted.toDouble() > 5.5 && gV4.toDouble() > 1.5) gV4 = 1.5f
            if (fitted.toDouble() > 7.8 && gV4 > 1.0f) gV4 = 1.0f
            if (gV4.toDouble() > 1e-6) {
                gV5 = 1
                gV8 = 0
            }
        }
        var midCount = 0
        var low = gBuf[0]
        var high = gBuf[0]
        for (i in 0 until 5) {
            val item = gBuf[i]
            if (item > 4.5f && item <= 7.7f) midCount++
            if (item > high) high = item
            if (item < low) low = item
        }
        var lowCount = 0
        for (i in 0 until 5) {
            if (gBuf[i].toDouble() <= 4.5) lowCount++
        }
        if (order > 144 && midCount == 5 && (high - low) < 0.15f && gV6 == 0 && gV3 == 1) {
            gV3 = 0
            gV6 = 1
            gV8 = 1
            gV7 = order
            gV9 = order
        }
        if (order > 144 && lowCount >= 3 && gV6 == 1) {
            gV6 = 0
            gV8 = 0
            gV7 = order
            gV9 = order
            gV4 = (gV4.toDouble() + 0.3).toFloat()
        }
        if (gV8 == 1) {
            gV4 = moduleGDecay(gV4, gV9, order, 0.95f)
        }
        if (gV6 == 1) {
            gV2 = moduleGDecay(gV2, gV7, order, 0.95f)
        }
        if (gV4.toDouble() > 2.0) gV4 = 2.0f
        return fitted
    }

    private fun moduleH(order: Int, value: Float): Float {
        val day = order / 288
        if (order <= 288) {
            if (order >= 1) mhBuf2[order - 1] = value
        } else {
            for (i in 0 until 287) mhBuf2[i] = mhBuf2[i + 1]
            mhBuf2[287] = value
        }
        if (order > 0 && order % 288 == 0) {
            val q = quantile(mhBuf2, 288, 0.2f)
            val idx = day - 1
            if (idx in mhBuf1.indices) mhBuf1[idx] = q
            if (order == 2016) {
                val window5 = FloatArray(5) { mhBuf1[2 + it] }
                mhVar3 = calcStd(window5, 5)
                mhVar4 = calcMean(window5, 5)
                return value
            }
        }
        if (order < 2017) return value
        if (order % 288 == 0 && day in 4..14) {
            if (mhBuf1[day - 1].toDouble() < 5.5) {
                val last4 = FloatArray(4) { mhBuf1[day - 4 + it] }
                val x = floatArrayOf(1f, 2f, 3f, 4f)
                val (slope, _) = linearFittingXY(x, last4, 4)
                val delta = last4[3] - mhVar4
                val decreasing = last4[2] < last4[1] && last4[3] < last4[2]
                if (delta < -2.0f * mhVar3 && slope < -0.2f && decreasing) {
                    val prev = mhVar2
                    var candidate = last4[3] / mhVar4
                    if (candidate < prev * 0.9f) candidate = prev * 0.9f
                    if (candidate > prev) candidate = prev
                    mhVar2 = candidate
                }
            }
            if (mhVar2.toDouble() > 1.0) mhVar2 = 1.0f
            if (mhVar2.toDouble() < 0.6) mhVar2 = 0.6f
        }
        return value / mhVar2
    }

    private fun moduleB(order: Int, value: Float): Int {
        mbBuf[0] = mbBuf[1]
        mbBuf[1] = mbBuf[2]
        mbBuf[2] = value
        val d1 = mbBuf[2] - mbBuf[1]
        val d2 = mbBuf[1] - mbBuf[0]
        val ratio = (d1.toDouble() / (d2.toDouble() + 1e-6)).toFloat()
        if (order - mbFlagIndex > 3 &&
            order > 12 &&
            d1.toDouble() < -0.556 &&
            (ratio.toDouble() > 1.5 || d2 > 0f)
        ) {
            mbFlagIndex = order
            return 1
        }
        return 0
    }

    private fun moduleJ(order: Int, value: Float, currentAbnormalFlag: Int): Float {
        if (currentAbnormalFlag != 0) return value
        val mgdl = (value.toDouble() * 18.0).toFloat()
        val preds = FloatArray(mjPredH)
        predictionPredictList(mgdl, preds)
        mjAlarmFlag = 0
        for (i in 0 until mjPredH) {
            val v = mjLastPred[i]
            mjLastPred[i] = if (v.isNaN()) 0f else roundHalfAwayFromZero(v.toDouble()).toFloat()
        }
        mjAlarmFlag = predictionHasAlarm()
        var out = (mgdl.toDouble() / 18.0).toFloat()
        if (!preds[0].isNaN() && preds[0].toDouble() >= 0.0) {
            val chosen = if (mjMu < 0.4f) preds[0] else preds[1]
            out = (chosen.toDouble() / 18.0).toFloat()
        }
        if (order <= 11) {
            out = value
        }
        return out
    }

    private fun predictionReset() {
        mjLastAlarm = 0
        mjStep = 0
        mjAfterNan = 0
        mjP = 10.0f
        mjAhat = 1.0f
        mjPsi = 0f
        mjStartup = 1
        mjLastPred.fill(Float.NaN)
    }

    private fun predictionPredictList(valueMgdl: Float, outPreds: FloatArray) {
        mjStep++
        if (valueMgdl.isNaN()) {
            mjAfterNan = 1
            predictionReset()
            outPreds.fill(Float.NaN)
            return
        }
        if (mjStartup != 0) {
            mjPsi = valueMgdl
            if (mjAfterNan != 0) {
                mjAfterNan = 0
                mjStartup--
                outPreds.fill(Float.NaN)
                return
            }
        }
        val denom = mjPsi * mjP * mjPsi + mjMu
        val gain = (mjP * mjPsi) / denom
        val pNum = mjP - (mjP * mjPsi * mjPsi * mjP) / denom
        var nextP = (pNum.toDouble() * (1.0 / mjMu.toDouble())).toFloat()
        nextP = (roundHalfAwayFromZero(nextP.toDouble() * 1_000_000.0) / 1_000_000.0).toFloat()
        mjP = nextP
        val err = valueMgdl - mjPsi * mjAhat
        mjAhat = mjAhat + gain * err
        mjPsi = valueMgdl
        var cur = mjPsi
        for (i in 0 until mjPredH) {
            cur = mjAhat * cur
            outPreds[i] = cur
        }
        if (mjStartup != 0) {
            mjStartup--
            outPreds.fill(Float.NaN)
        } else {
            for (i in 0 until mjPredH) mjLastPred[i] = outPreds[i]
        }
    }

    private fun predictionHasAlarm(): Int {
        var alarmed = false
        if (mjStep - mjLastAlarm > mjShutoffAlarm || mjStep <= mjShutoffAlarm) {
            for (i in 0 until mjPredH) {
                val v = mjLastPred[i]
                if (!v.isNaN() && v < mjAlarmTh.toFloat()) {
                    alarmed = true
                    break
                }
            }
        }
        if (alarmed) mjLastAlarm = mjStep
        return if (alarmed) 1 else 0
    }

    companion object {
        /** Vendor V2.1.16 algorithm version string and effective sensitivity multiplier `p`. */
        const val ALGORITHM_VERSION = "V2.1.16"
        const val VENDOR_P = 1.05f

        /** Matches vendor Java `GlucoseRecord` 1-decimal HALF_UP display rounding. */
        fun roundDisplayMmol(value: Float): Double =
            BigDecimal(value.toString()).setScale(1, RoundingMode.HALF_UP).toDouble()

        fun preprocessAdc(values: FloatArray): Float {
            if (values.isEmpty()) return 0f
            val filtered = FloatArray(values.size)
            var count = 0
            for (v in values) {
                if (v > 0.5f && v < 50f) {
                    filtered[count++] = v
                }
            }
            if (count == 0) {
                return if (values[values.size - 1] >= 50f) 50f else 0f
            }
            val mean = calcMean(filtered, count)
            val std = calcStd(filtered, count)
            if ((std.toDouble() / (mean.toDouble() + 1e-6)).toFloat() < 0.025f) return mean
            val second = FloatArray(count)
            var secondCount = 0
            for (i in 0 until count) {
                if (abs(filtered[i] - mean) < std) second[secondCount++] = filtered[i]
            }
            if (secondCount == 0) return 0f
            val (slope, intercept) = linearFitting(second, secondCount)
            if (abs(slope) <= 0.025f) return calcMean(second, secondCount)
            val fitted = slope * (secondCount - 1).toFloat() + intercept
            return if (fitted < 1f || !(fitted <= 50f)) second[secondCount - 1] else fitted
        }

        private fun quantile(values: FloatArray, count: Int, q: Float): Float {
            if (count <= 0) return 0f
            val copy = values.copyOf(count)
            copy.sort()
            var index = ceil((q * (count - 1).toFloat()).toDouble()).toInt()
            if (index >= count) index = count - 1
            if (index < 0) index = 0
            return copy[index]
        }

        private fun roundHalfAwayFromZero(x: Double): Double {
            if (x.isNaN() || x.isInfinite()) return x
            return if (x >= 0.0) floor(x + 0.5) else ceil(x - 0.5)
        }

        private fun calcMean(values: FloatArray, count: Int): Float {
            var sum = 0f
            for (i in 0 until count) sum += values[i]
            return sum / count.toFloat()
        }

        private fun calcStd(values: FloatArray, count: Int): Float {
            if (count < 1) return 0f
            var sum = 0f
            for (i in 0 until count) sum += values[i]
            val mean = sum / count.toFloat()
            var squares = 0f
            for (i in 0 until count) {
                val diff = values[i] - mean
                squares += diff * diff
            }
            return sqrt(squares / count.toFloat())
        }

        private fun linearFitting(values: FloatArray, count: Int): Pair<Float, Float> {
            val x = FloatArray(count) { it.toFloat() }
            return linearFittingXY(x, values, count)
        }

        private fun linearFittingXY(x: FloatArray, y: FloatArray, count: Int): Pair<Float, Float> {
            var sx2 = 0f
            var sxy = 0f
            var sy = 0f
            var sx = 0f
            for (i in 0 until count) {
                val xi = x[i]
                val yi = y[i]
                sx2 += xi * xi
                sxy += xi * yi
                sy += yi
                sx += xi
            }
            val n = count.toFloat()
            val slope = (n * sxy - sy * sx) / (n * sx2 - sx * sx)
            val intercept = sy / n - (sx / n) * slope
            return slope to intercept
        }

        fun trend(records: List<Float>): Int {
            if (records.isEmpty()) return -1
            val n = records.size
            if (n < 3) return 0
            val delta = (records[n - 1] - records[n - 3]) / 10f
            if (abs(delta) < 0.055f) return 1
            if (delta > 0f) return if (delta <= 0.105f) 2 else 3
            return if (delta >= -0.105f) 4 else 5
        }
    }
}
