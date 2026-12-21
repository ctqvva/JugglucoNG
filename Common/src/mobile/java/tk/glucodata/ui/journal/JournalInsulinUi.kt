package tk.glucodata.ui.journal

import androidx.compose.runtime.compositionLocalOf
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType

/** Presentation only. Never filter the presets or entries used for history or IOB. */
internal data class JournalInsulinUi(val enabled: Boolean, val hasActivePreset: Boolean) {
    val canAdd get() = enabled && hasActivePreset

    fun actions(order: List<JournalEntryType>) =
        if (canAdd) order else order.filterNot { it == JournalEntryType.INSULIN }

    fun initialType(requested: JournalEntryType) =
        if (!canAdd && requested == JournalEntryType.INSULIN) JournalEntryType.CARBS else requested

    fun showMetrics(
        hasInsulinToday: Boolean,
        localIob: Float,
        remoteIob: Float,
        tempBasals: List<JournalEntry>,
        today: LongRange
    ) = enabled || hasInsulinToday || localIob > 0f || remoteIob > 0f ||
        tempBasals.any { it.timestamp in today }
}

internal val LocalJournalInsulinUi = compositionLocalOf { JournalInsulinUi(true, true) }
