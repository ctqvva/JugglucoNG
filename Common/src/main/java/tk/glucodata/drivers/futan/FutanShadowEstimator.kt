package tk.glucodata.drivers.futan

import java.util.TreeMap

/**
 * Strictly causal intermediate glucose estimator (`A2_rollBlend`) for sub-5-minute Futan updates.
 *
 * - Never mutates the authoritative [FutanAlgorithm] state, persisted snapshots, or history.
 * - Anchors exclusively to committed post-warmup authoritative 5-minute records.
 * - Builds a causal 20-sample rolling ADC window aligned to the sensor's 15-second sample grid,
 *   capping each poll's trailing span to [MAX_FILL_SLOTS] (4 slots = 20% of the window) so
 *   [FutanAlgorithm.preprocessAdc] retains single-sample spike immunity across 15s..180s intervals.
 * - Executes a single non-committing shadow step from the authoritative snapshot with live
 *   `SUB_CURRENT` temperature passed into V2.1.16's `moduleD` thermal diffusion model, then blends
 *   linearly by elapsed fraction `(1 - frac) * y_auth + frac * y_shadow`.
 * - Stops producing estimates once [AUTHORITATIVE_INTERVAL_MS] (5 minutes) has elapsed without a
 *   new authoritative record so stale `SUB_CURRENT` polls cannot mask loss of authoritative data.
 */
internal class FutanShadowEstimator {

    data class Anchor(
        val order: Int,
        val recordTimestampMs: Long,
        val receivedAtMs: Long,
        val authoritativeMmol: Float,
        val temperatureC: Float,
        val adc20: FloatArray,
        val snapshot: FutanAlgorithm.Snapshot,
        val k: Float,
        val b: Float,
        val p: Float,
    )

    data class Estimate(
        val timestampMs: Long,
        val mmol: Float,
        val mgdl: Float,
        val shadowMmol: Float,
        val elapsedMs: Long,
        val blendFraction: Float,
        val slot: Int,
        val sampleCount: Int,
    )

    sealed class EstimateResult {
        data class Accepted(val estimate: Estimate) : EstimateResult()
        data class Rejected(val reason: String) : EstimateResult()
    }

    private val shadowAlgorithm = FutanAlgorithm()
    private val observedBySlot = TreeMap<Int, Float>()
    private var anchor: Anchor? = null
    private var lastEstimateTimestampMs: Long = 0L

    fun hasAnchor(): Boolean = anchor != null

    fun anchorOrder(): Int = anchor?.order ?: -1

    fun clear() {
        anchor = null
        observedBySlot.clear()
        lastEstimateTimestampMs = 0L
    }

    fun onAuthoritativeRecord(newAnchor: Anchor) {
        if (newAnchor.order < FutanPublish.FIRST_PUBLISHED_ORDER ||
            newAnchor.order >= FutanPublish.MAX_VALIDATED_ORDER - 1 ||
            newAnchor.adc20.size != ADC_WINDOW_SIZE ||
            !newAnchor.authoritativeMmol.isFinite() ||
            newAnchor.authoritativeMmol <= 0f ||
            newAnchor.authoritativeMmol > MAX_VALID_MMOL ||
            newAnchor.recordTimestampMs <= 0L ||
            newAnchor.receivedAtMs <= 0L
        ) {
            return
        }
        anchor = newAnchor.copy(adc20 = newAnchor.adc20.copyOf())
        observedBySlot.clear()
        lastEstimateTimestampMs = newAnchor.recordTimestampMs
    }

    fun estimate(sample: FutanProtocol.FutanCurrentSample, nowMs: Long): Estimate? =
        (evaluate(sample, nowMs) as? EstimateResult.Accepted)?.estimate

    fun evaluate(sample: FutanProtocol.FutanCurrentSample, nowMs: Long): EstimateResult {
        if (sample.glucoseAdc <= 0) return EstimateResult.Rejected("zero_adc")
        val adc = sample.glucoseAdc * 0.01f
        if (!adc.isFinite() || adc <= MIN_VALID_ADC || adc >= MAX_VALID_ADC) {
            return EstimateResult.Rejected("adc_out_of_range")
        }

        val current = anchor ?: return EstimateResult.Rejected("no_anchor")
        if (sample.orderNumber != current.order) return EstimateResult.Rejected("order_mismatch")

        val elapsedMs = nowMs - current.receivedAtMs
        if (elapsedMs < MIN_ESTIMATE_ELAPSED_MS) return EstimateResult.Rejected("elapsed_too_early")
        if (elapsedMs >= AUTHORITATIVE_INTERVAL_MS) return EstimateResult.Rejected("elapsed_expired")

        val rawTemp = sample.tempAdc * 0.01f
        val tempC = if (rawTemp.isFinite() && rawTemp in MIN_VALID_TEMP_C..MAX_VALID_TEMP_C) {
            rawTemp
        } else {
            current.temperatureC
        }

        val slot = ((elapsedMs - 1L) / SLOT_DURATION_MS).toInt().coerceIn(0, ADC_WINDOW_SIZE - 1)
        val previousSlotValue = observedBySlot[slot]
        fun reject(reason: String): EstimateResult.Rejected {
            if (previousSlotValue == null) observedBySlot.remove(slot) else observedBySlot[slot] = previousSlotValue
            return EstimateResult.Rejected(reason)
        }
        observedBySlot[slot] = adc

        val rollingWindow = buildRollingWindow(current.adc20, observedBySlot, slot)
        shadowAlgorithm.restore(current.snapshot)
        val nextNativeOrder = (current.order + 1) + 1
        val shadowMmol = shadowAlgorithm.sequence(
            adc = rollingWindow,
            temperatureC = tempC,
            k = current.k,
            b = current.b,
            order = nextNativeOrder,
            p = current.p,
        )
        if (!shadowMmol.isFinite() || shadowMmol <= 0f || shadowMmol > MAX_VALID_MMOL) {
            return reject("invalid_shadow_output")
        }

        val shadowSnapshot = shadowAlgorithm.snapshot()
        // Reject shadow steps that introduce a new current abnormality (anchor clean -> shadow
        // abnormal), any temperature abnormality (maBuf4[9]), or a clean -> abnormal aggregate
        // flag transition. When an early-life low-current sensor is already operating in the
        // clamped regime (anchor maBuf3[9] == 1), steady shadow tracking remains accepted.
        // Deliberately do NOT reject on moduleB's rapid-drop flag (lastSensorInvalidFlag), which
        // fires during genuine rapid declines and does not indicate an invalid sensor.
        val newCurrentAbnormality = current.snapshot.maBuf3[9] == 0 && shadowSnapshot.maBuf3[9] != 0
        val tempAbnormality = shadowSnapshot.maBuf4[9] != 0
        val aggregateAbnormalTransition =
            current.snapshot.lastAbnormalFlag == 0 && shadowAlgorithm.lastAbnormalFlag != 0
        if (newCurrentAbnormality || tempAbnormality || aggregateAbnormalTransition) {
            return reject("shadow_abnormal")
        }

        // Guard early-life moduleG discrete step boosts/clamps (orders 12..587: gV4 jumps of
        // +0.3/+0.5/+0.7/+1.0 or sharp clamps, or large gV2 jump <= -0.15) so a tiny boundary
        // fluctuation in shadow ADC cannot emit a false +0.5..+1.0 mmol/L jump before the
        // authoritative 5-minute record confirms the transition. Gentle -0.05/-0.10 gain nudges
        // and smooth decay (gV6/gV8 or orders 588..600) remain accepted.
        if (nextNativeOrder in FutanPublish.FIRST_PUBLISHED_ORDER until MODULE_G_DECAY_START_ORDER) {
            val gV4Delta = shadowSnapshot.gV4 - current.snapshot.gV4
            val gV2Delta = shadowSnapshot.gV2 - current.snapshot.gV2
            if (kotlin.math.abs(gV4Delta) >= MODULE_G_OFFSET_STEP_THRESHOLD ||
                gV2Delta <= -MODULE_G_GAIN_STEP_THRESHOLD
            ) {
                return reject("module_g_discontinuity")
            }
        }

        val frac = (elapsedMs.toDouble() / AUTHORITATIVE_INTERVAL_MS.toDouble()).coerceIn(0.0, 1.0).toFloat()
        val blendedMmol = (1f - frac) * current.authoritativeMmol + frac * shadowMmol
        if (!blendedMmol.isFinite() || blendedMmol <= 0f || blendedMmol > MAX_VALID_MMOL) {
            return reject("invalid_blended_output")
        }

        // Keep estimate timestamps strictly monotonic, never in the future, and strictly below
        // `anchor.recordTimestampMs + 300s` so the next authoritative 5-minute record is never
        // rejected as out-of-order even when sensor RTC lags behind phone wall clock.
        val maxAllowedTs = minOf(nowMs, current.recordTimestampMs + AUTHORITATIVE_INTERVAL_MS - NEXT_RECORD_MARGIN_MS)
        val minAllowedTs = maxOf(current.recordTimestampMs, lastEstimateTimestampMs) + 1L
        if (minAllowedTs > maxAllowedTs) return reject("timestamp_out_of_window")
        val desiredTs = current.recordTimestampMs + elapsedMs
        val estimateTs = desiredTs.coerceIn(minAllowedTs, maxAllowedTs)
        lastEstimateTimestampMs = estimateTs

        return EstimateResult.Accepted(
            Estimate(
                timestampMs = estimateTs,
                mmol = blendedMmol,
                mgdl = blendedMmol * FutanPublish.MGDL_PER_MMOL,
                shadowMmol = shadowMmol,
                elapsedMs = elapsedMs,
                blendFraction = frac,
                slot = slot,
                sampleCount = observedBySlot.size,
            ),
        )
    }

    companion object {
        const val AUTHORITATIVE_INTERVAL_MS = 300_000L
        const val SLOT_DURATION_MS = 15_000L
        const val ADC_WINDOW_SIZE = 20
        const val MAX_FILL_SLOTS = 4
        const val MIN_ESTIMATE_ELAPSED_MS = 5_000L
        const val NEXT_RECORD_MARGIN_MS = 1_000L
        const val MIN_VALID_ADC = 0.5f
        const val MAX_VALID_ADC = 50f
        const val MIN_VALID_TEMP_C = 10f
        const val MAX_VALID_TEMP_C = 45f
        const val MAX_VALID_MMOL = 40f
        const val MODULE_G_DECAY_START_ORDER = 588
        const val MODULE_G_OFFSET_STEP_THRESHOLD = 0.25f
        const val MODULE_G_GAIN_STEP_THRESHOLD = 0.15f

        /**
         * Builds a strictly causal 20-sample rolling ADC window from [anchorAdc20] (previous
         * 5-minute record) and [observedBySlot] up to [currentSlot].
         *
         * Each observed poll fills at most [MAX_FILL_SLOTS] (4 slots = 20% of the window) back
         * toward the prior poll, preserving `preprocessAdc` single-sample spike rejection across
         * 15s..180s intervals while allowing real 60s/120s/180s transitions to register.
         */
        internal fun buildRollingWindow(
            anchorAdc20: FloatArray,
            observedBySlot: Map<Int, Float>,
            currentSlot: Int,
        ): FloatArray {
            val clampedSlot = currentSlot.coerceIn(0, ADC_WINDOW_SIZE - 1)
            val newSlots = (clampedSlot + 1).coerceIn(1, ADC_WINDOW_SIZE)
            val win = FloatArray(ADC_WINDOW_SIZE)
            val keep = ADC_WINDOW_SIZE - newSlots
            if (keep > 0) {
                System.arraycopy(anchorAdc20, newSlots, win, 0, keep)
            }
            val anchorTail = anchorAdc20[ADC_WINDOW_SIZE - 1]
            for (i in keep until ADC_WINDOW_SIZE) {
                win[i] = anchorTail
            }

            var prevSlot = -1
            var prevVal = anchorTail
            val sortedSlots = observedBySlot.keys.sorted()
            for (slot in sortedSlots) {
                if (slot > clampedSlot) break
                val value = observedBySlot[slot] ?: continue
                val fillFrom = maxOf(prevSlot + 1, slot - (MAX_FILL_SLOTS - 1))
                if (prevSlot >= 0) {
                    for (f in (prevSlot + 1) until fillFrom) {
                        win[keep + f] = prevVal
                    }
                }
                for (f in fillFrom..slot) {
                    win[keep + f] = value
                }
                prevSlot = slot
                prevVal = value
            }
            if (prevSlot in 0 until clampedSlot) {
                for (f in (prevSlot + 1)..clampedSlot) {
                    win[keep + f] = prevVal
                }
            }
            return win
        }
    }
}
