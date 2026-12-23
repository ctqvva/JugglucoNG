package tk.glucodata.data.journal

import java.util.Locale
import tk.glucodata.WearJournalSync

/**
 * What the watch's journal screen shows for IOB / eIOB / COB, decided without any UI so the
 * visibility rules can be tested. The numbers are journal-derived ([WearJournalIob]) and are
 * labelled as such; they carry no risk colouring (#500).
 *
 * Archived-preset gap: a dose whose preset was archived afterwards still counts on the phone but
 * not here, so IOB can read low by that dose; see #500 before treating the figure as exact.
 *
 * Truncation: when the served list is at the phone's cap and its oldest entry is still inside the
 * activity horizon, older active entries may be missing, so the totals are unavailable (empty).
 *
 * Rules, mirroring the phone (`JournalCobState`, `JournalIobAccess.formatUnits`):
 * - by default zero-sized values are hidden; optional persistent readouts may show confirmed zero;
 * - unknown, truncated, disabled, or pending totals never become zero;
 * - whole numbers print without a decimal, everything else with one;
 * - COB is `null` when [WearJournalIob.cobGrams] cannot state it (a counted carb entry without
 *   absorption minutes), which hides it rather than showing 0;
 * - pending watch-only entries are not counted by the maths underneath, so they never appear here.
 */
data class WearJournalIobDisplay(
    val iob: String?,
    val eiob: String?,
    val cob: String?,
) {
    /** Nothing to show: the caller omits the whole block. */
    val isEmpty: Boolean get() = iob == null && eiob == null && cob == null

    companion object {
        private const val MIN_SHOWN = 0.05f

        fun of(
            journal: WearJournalSync.Journal,
            atMillis: Long,
            locale: Locale = Locale.getDefault(),
            showKnownZeros: Boolean = false,
        ): WearJournalIobDisplay {
            // A full served list may be missing an older, still-active dose or meal: show nothing
            // rather than a silently low total.
            if (!journal.enabled || journal.hasPendingDeletion || WearJournalIob.isPossiblyTruncated(journal, atMillis)) {
                return WearJournalIobDisplay(iob = null, eiob = null, cob = null)
            }
            // v1/v2 never carried per-dose curves. In v3 an empty curve is
            // intentional for a served non-counting preset, but without that
            // evidence (e.g. archived preset) it cannot establish a total.
            val unknownInsulin = showKnownZeros && journal.entries.any { entry ->
                entry.type == WearJournalSync.TYPE_INSULIN && !entry.pending &&
                    entry.timestampMs <= atMillis && entry.amount.isFinite() && entry.amount > 0f &&
                    entry.curveMinutes.size < 2 &&
                    (journal.wireVersion < 3 || journal.presets.none {
                        it.id == entry.presetId && it.curveMinutes.size < 2
                    })
            }
            val insulin = WearJournalIob.compute(journal, atMillis)
            fun display(value: Float): String? = format(value, locale)
                ?: "0".takeIf { showKnownZeros && value.isFinite() && value in 0f..<MIN_SHOWN }
            // The compact dashboard/complication readouts must not imply a
            // confirmed zero while a dose or meal is still waiting for the phone.
            // Keep the existing journal-only default visibility behavior.
            val pendingInsulin = showKnownZeros && journal.entries.any {
                it.pending && it.type == WearJournalSync.TYPE_INSULIN
            }
            val pendingCarbs = showKnownZeros && journal.entries.any {
                it.pending && it.type == WearJournalSync.TYPE_CARBS
            }
            return WearJournalIobDisplay(
                iob = if (pendingInsulin || unknownInsulin) null else display(insulin.iobUnits),
                eiob = if (pendingInsulin || unknownInsulin) null else display(insulin.eiobUnits),
                cob = if (pendingCarbs) null else WearJournalIob.cobGrams(journal, atMillis)?.let(::display),
            )
        }

        /**
         * A chart/dashboard readout is contextual, like the phone's: hide
         * inactive treatments and keep eIOB 0 only while insulin is still on
         * board. Reuse the strict availability checks for persistent slots;
         * missing, truncated or pending totals must not become partial values.
         */
        fun activeOnly(
            journal: WearJournalSync.Journal,
            atMillis: Long,
            locale: Locale = Locale.getDefault(),
        ): WearJournalIobDisplay {
            val result = of(journal, atMillis, locale, showKnownZeros = true)
            val insulinActive = result.iob?.let { it != "0" } == true ||
                result.eiob?.let { it != "0" } == true
            return result.copy(
                iob = result.iob.takeIf { insulinActive },
                eiob = result.eiob.takeIf { insulinActive },
                cob = result.cob?.takeUnless { it == "0" },
            )
        }

        /** The phone's rule: hidden below 0.05, no decimal on a whole number, else one decimal. */
        fun format(value: Float, locale: Locale): String? {
            if (!value.isFinite() || value < MIN_SHOWN) return null
            return if (value % 1f < MIN_SHOWN) {
                Math.round(value).toString()
            } else {
                String.format(locale, "%.1f", value)
            }
        }
    }
}
