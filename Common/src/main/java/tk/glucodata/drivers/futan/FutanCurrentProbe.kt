package tk.glucodata.drivers.futan

import android.content.Context
import android.content.SharedPreferences
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.abs

/**
 * Minimal, opt-in diagnostic probe for the verified vendor `SUB_CURRENT (0x0B)` read command.
 *
 * Strictly isolated from clinical processing:
 * - Stored in its own local SharedPreferences file (`tk.glucodata_futan_diag_prefs`), OFF by
 *   default, and excluded from `tk.glucodata_futan_prefs` phone/watch handoff.
 * - Polls only at a bounded interval and for a bounded number of requests per connection.
 * - Observes and correlates `SUB_CURRENT` responses against ordinary 5-minute records in logs
 *   only; never feeds [FutanAlgorithm], never publishes glucose, and never alters calibration.
 */
object FutanCurrentProbe {

    const val DIAG_PREFS_NAME = "tk.glucodata_futan_diag_prefs"
    const val KEY_ENABLED = "sub_current_probe_enabled"
    const val KEY_INTERVAL_MS = "sub_current_probe_interval_ms"
    const val KEY_MAX_POLLS = "sub_current_probe_max_polls"

    // TEMPORARY TEST BUILD OVERRIDE (DO NOT MERGE): 30s cadence x 30 polls = 15 min capture.
    const val DEFAULT_ENABLED = true

    const val MIN_INTERVAL_MS = 30_000L
    const val DEFAULT_INTERVAL_MS = 30_000L
    const val MAX_INTERVAL_MS = 300_000L
    const val RESPONSE_TIMEOUT_MS = 10_000L

    const val DEFAULT_MAX_POLLS = 30
    const val MAX_ALLOWED_POLLS = 30
    const val MAX_RETAINED_SAMPLES = 32

    private const val ADC_MATCH_TOLERANCE = 0.0051f

    data class CapturedSample(
        val receivedAtMs: Long,
        val sample: FutanProtocol.FutanCurrentSample,
    )

    data class SampleObservation(
        val responseCount: Int,
        val maxPolls: Int,
        val receivedAtMs: Long,
        val rttMs: Long,
        val sample: FutanProtocol.FutanCurrentSample,
        /** `null` = first probe for this order, `true` = glucoseAdc changed within same order, `false` = unchanged. */
        val changedWithinOrder: Boolean?,
        val logLine: String,
    )

    data class RecordCorrelation(
        val order: Int,
        val isHistory: Boolean,
        val sameOrderProbeCount: Int,
        val prevOrderProbeCount: Int,
        val matchedProbeCount: Int,
        val matchedAdcIndices: List<Int>,
        val logLine: String,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(DIAG_PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun getIntervalMs(context: Context): Long =
        prefs(context).getLong(KEY_INTERVAL_MS, DEFAULT_INTERVAL_MS)
            .coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    fun getMaxPolls(context: Context): Int =
        prefs(context).getInt(KEY_MAX_POLLS, DEFAULT_MAX_POLLS)
            .coerceIn(1, MAX_ALLOWED_POLLS)

    fun setEnabled(
        context: Context,
        enabled: Boolean,
        intervalMs: Long = DEFAULT_INTERVAL_MS,
        maxPolls: Int = DEFAULT_MAX_POLLS,
    ) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putLong(KEY_INTERVAL_MS, intervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS))
            .putInt(KEY_MAX_POLLS, maxPolls.coerceIn(1, MAX_ALLOWED_POLLS))
            .apply()
    }

    class SessionTracker(
        val maxPolls: Int = DEFAULT_MAX_POLLS,
    ) {
        private val cappedMaxPolls = maxPolls.coerceIn(1, MAX_ALLOWED_POLLS)
        private val recent = ArrayDeque<CapturedSample>(MAX_RETAINED_SAMPLES)

        var pollsSent: Int = 0
            private set
        var responsesReceived: Int = 0
            private set
        var timeoutsCount: Int = 0
            private set
        var requestInFlight: Boolean = false
            private set
        var requestSentAtMs: Long = 0L
            private set

        fun isBudgetExhausted(): Boolean = pollsSent >= cappedMaxPolls

        fun canPoll(): Boolean = !requestInFlight && !isBudgetExhausted()

        fun notePollSent(nowMs: Long = 0L): Int {
            check(!requestInFlight) { "SUB_CURRENT probe request already in flight" }
            check(!isBudgetExhausted()) { "SUB_CURRENT probe poll budget exhausted" }
            requestInFlight = true
            requestSentAtMs = nowMs
            pollsSent++
            return pollsSent
        }

        fun onPollTimeout(nowMs: Long): String? {
            if (!requestInFlight) return null
            val elapsedMs = if (requestSentAtMs > 0L) (nowMs - requestSentAtMs).coerceAtLeast(0L) else -1L
            requestInFlight = false
            requestSentAtMs = 0L
            timeoutsCount++
            return String.format(
                Locale.US,
                "subCurrentProbe timeout poll=%d/%d timeouts=%d elapsedMs=%d t=%d",
                pollsSent,
                cappedMaxPolls,
                timeoutsCount,
                elapsedMs,
                nowMs,
            )
        }

        fun onCurrentSample(nowMs: Long, sample: FutanProtocol.FutanCurrentSample): SampleObservation {
            val rttMs = if (requestInFlight && requestSentAtMs > 0L) {
                (nowMs - requestSentAtMs).coerceAtLeast(0L)
            } else {
                -1L
            }
            requestInFlight = false
            requestSentAtMs = 0L
            val priorSameOrder = recent.filter { it.sample.orderNumber == sample.orderNumber }
            val changedWithinOrder = when {
                priorSameOrder.isEmpty() -> null
                priorSameOrder.any { it.sample.glucoseAdc != sample.glucoseAdc } -> true
                else -> false
            }
            if (recent.size >= MAX_RETAINED_SAMPLES) recent.pollFirst()
            recent.addLast(CapturedSample(nowMs, sample))
            responsesReceived++

            val changedLabel = when (changedWithinOrder) {
                null -> "first"
                true -> "true"
                false -> "false"
            }
            val logLine = String.format(
                Locale.US,
                "subCurrentProbe resp=%d/%d t=%d rttMs=%d order=%d state=%d battery=%d tempAdc=%d glucoseAdc=%d changedWithinOrder=%s",
                responsesReceived,
                cappedMaxPolls,
                nowMs,
                rttMs,
                sample.orderNumber,
                sample.state,
                sample.battery,
                sample.tempAdc,
                sample.glucoseAdc,
                changedLabel,
            )
            return SampleObservation(
                responseCount = responsesReceived,
                maxPolls = cappedMaxPolls,
                receivedAtMs = nowMs,
                rttMs = rttMs,
                sample = sample,
                changedWithinOrder = changedWithinOrder,
                logLine = logLine,
            )
        }

        fun onFiveMinuteRecord(
            nowMs: Long,
            record: FutanProtocol.FutanRecord,
            isHistory: Boolean,
        ): RecordCorrelation {
            val sameOrder = recent.filter { it.sample.orderNumber == record.order }
            val prevOrder = recent.filter { it.sample.orderNumber == record.order - 1 }
            val candidates = sameOrder + prevOrder
            var matchedProbes = 0
            val matchedIndices = LinkedHashSet<Int>()
            for (captured in candidates) {
                val scaled = captured.sample.glucoseAdc * 0.01f
                var hit = false
                for (i in record.adc.indices) {
                    if (abs(record.adc[i] - scaled) <= ADC_MATCH_TOLERANCE) {
                        matchedIndices += i
                        hit = true
                    }
                }
                if (hit) matchedProbes++
            }
            val adc20 = record.adc.joinToString(",") { String.format(Locale.US, "%.2f", it) }
            val logLine = String.format(
                Locale.US,
                "subCurrentProbe record t=%d order=%d isHistory=%s tempC=%.2f sameOrderProbes=%d prevOrderProbes=%d matchedProbes=%d/%d matchedIndices=%s adc20=[%s]",
                nowMs,
                record.order,
                isHistory,
                record.temperatureC,
                sameOrder.size,
                prevOrder.size,
                matchedProbes,
                candidates.size,
                matchedIndices.toList(),
                adc20,
            )
            return RecordCorrelation(
                order = record.order,
                isHistory = isHistory,
                sameOrderProbeCount = sameOrder.size,
                prevOrderProbeCount = prevOrder.size,
                matchedProbeCount = matchedProbes,
                matchedAdcIndices = matchedIndices.toList(),
                logLine = logLine,
            )
        }
    }
}
