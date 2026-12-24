package tk.glucodata.chart

import tk.glucodata.SensorIdentity

/**
 * Which sensor is the main sensor at a given minute.
 *
 * A sealed record names the sensor that supplied the displayed sample. Two
 * consecutive records from one sensor also describe the stroke between them
 * within the presentation gap limit. A faster peer must not become main
 * there just because it has extra samples. This never projects a glucose value.
 *
 * An explicit change of owner, a longer gap, an open end or a still-revisable
 * record ends that coverage. Outside it the ordinary history merge stands.
 *
 * Rendering, tooltips and anything else that wants to know "who is main here"
 * ask this and draw what it says — and where it says nothing, they draw what
 * they already were. Thickness and colour are how the chart happens to
 * visualise the answer; they are not the answer.
 *
 * Pure on purpose: the record and the clock are inputs, so the rule has exactly
 * one definition and a test for each branch.
 */
class MainSensorOwnership(
    /** A null owner marks an explicit record whose source row is unavailable. */
    private val recorded: Map<Long, String?>,
    private val nowMs: Long,
    /** The user's grace window; see [DEFAULT_SEAL_GRACE_MS]. */
    private val sealGraceMs: Long = DEFAULT_SEAL_GRACE_MS,
    private val windows: List<LongRange>? = null,
) {
    private val sealedOwners = recorded.filterKeys { it <= nowMs - sealGraceMs }

    /**
     * The sensor covering [timestampMs], or null where the record has
     * no opinion — inside the grace window, or outside recorded coverage.
     */
    fun mainSensorAt(timestampMs: Long): String? {
        if (windows != null && windows.none { timestampMs in it }) return null
        val minute = minuteOf(timestampMs)
        if (sealedOwners.isEmpty() || minute > nowMs - sealGraceMs) return null
        // An unresolved record must stop the search just like an explicit
        // handover, but cannot claim the surviving row for another sensor.
        if (minute in sealedOwners) return sealedOwners[minute]
        var left = minute - MINUTE_MS
        while (minute - left < MAX_SAMPLE_SPAN_MS && left !in sealedOwners) left -= MINUTE_MS
        val owner = sealedOwners[left] ?: return null
        var right = minute + MINUTE_MS
        while (right - left <= MAX_SAMPLE_SPAN_MS) {
            if (right in sealedOwners) {
                val next = sealedOwners[right] ?: return null
                return owner.takeIf { SensorIdentity.matches(it, next) }
            }
            right += MINUTE_MS
        }
        return null
    }

    /**
     * Whether [sensorSerial] is the recorded main sensor at [timestampMs].
     * Null where the record has no opinion; callers leave things as they are.
     */
    fun isMainAt(sensorSerial: String?, timestampMs: Long): Boolean? {
        val main = mainSensorAt(timestampMs) ?: return null
        val serial = sensorSerial?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return SensorIdentity.matches(serial, main)
    }

    /**
     * Whether [timestampMs] has an explicit sealed display record whose source
     * row was unavailable (recorded with a null owner to break coverage).
     */
    fun isUnresolvedAt(timestampMs: Long): Boolean {
        if (windows != null && windows.none { timestampMs in it }) return false
        val minute = minuteOf(timestampMs)
        return minute <= nowMs - sealGraceMs && minute in sealedOwners && sealedOwners[minute] == null
    }

    /** Whether the record has anything to say inside this window at all. */
    val hasRecordedOwnership: Boolean get() = recorded.isNotEmpty()

    // Clock movement alone does not change the rendered ownership. A newly
    // sealed record does, including when returning after the UI was stopped.
    override fun equals(other: Any?): Boolean =
        other is MainSensorOwnership &&
            other.sealedOwners == sealedOwners && other.windows == windows &&
            other.hasRecordedOwnership == hasRecordedOwnership

    override fun hashCode(): Int = 31 * (31 * sealedOwners.hashCode() + windows.hashCode()) + hasRecordedOwnership.hashCode()

    companion object {
        const val MINUTE_MS = 60_000L

        // Bound the stroke between presentations, not the driver's interval.
        // Five-minute buckets can retain minutes 3 and 9 of a three-minute
        // stream. Flooring a five-minute pair with a little drift can also
        // separate its minute keys by six. Keep this independent of today's
        // sensor settings and thinning, even if the chart joins longer gaps.
        const val MAX_SAMPLE_SPAN_MS = 6 * MINUTE_MS

        /**
         * How long a presented minute stays revisable before it is history,
         * unless the user picked another window (Settings → Keep displayed
         * values).
         *
         * Three hours. One was too short for the two things the window is for:
         * a fingerstick is often logged an hour or two after it was taken, and
         * its calibration should still move the line it was meant to correct;
         * and a passing state — calibration switched off, an algorithm rebuild,
         * a raw/auto switch — should be undone before it seals, not after.
         */
        const val DEFAULT_SEAL_GRACE_MS = 3L * 60L * 60L * 1000L

        /** The minute a timestamp belongs to. */
        fun minuteOf(timestampMs: Long): Long = (timestampMs / MINUTE_MS) * MINUTE_MS

        /** Nothing recorded: no opinion anywhere. */
        val NONE = MainSensorOwnership(emptyMap(), 0L)
    }
}
