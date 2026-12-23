package tk.glucodata.ui.screens

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import tk.glucodata.WearJournalSync

/** Display-only watch preference. It does not affect the journal or forecasting. */
internal class WearJournalChartSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "wear_chart_display", Context.MODE_PRIVATE,
    )

    fun current(): Boolean = prefs.getBoolean("show_journal", true)

    val visible = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "show_journal") trySend(current())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(current())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun setVisible(visible: Boolean) {
        prefs.edit().putBoolean("show_journal", visible).apply()
    }
}

/** Show only confirmed, supported journal entries at their recorded times. */
internal fun visibleJournalEntries(
    journal: WearJournalSync.Journal,
    showJournal: Boolean,
    start: Long,
    end: Long,
): List<WearJournalSync.Entry> {
    if (!showJournal || !journal.enabled || end <= start) return emptyList()
    return journal.entries
        .filter { !it.pending && it.timestampMs in start..end &&
            it.type in WearJournalSync.TYPE_INSULIN..WearJournalSync.TYPE_NOTE }
        .sortedBy { it.timestampMs }
}

/** Match the phone's semantic journal palette, not the glucose range palette. */
internal fun journalMarkerColor(type: Int): Color = when (type) {
    WearJournalSync.TYPE_INSULIN -> Color(0xFF4F78A8)
    WearJournalSync.TYPE_CARBS -> Color(0xFF5F8B5D)
    WearJournalSync.TYPE_FINGERSTICK -> Color(0xFF9D5A54)
    WearJournalSync.TYPE_ACTIVITY -> Color(0xFFA66D39)
    else -> Color(0xFF79639A)
}

/** Mirror the phone's treatment marker height policy without inventing glucose
 * values. Insulin, and entries without a known chart value, sit on a low rail.
 * The watch does not currently receive activity intensity or fingerstick value. */
internal fun journalEventY(
    entry: WearJournalSync.Entry, plotTop: Float, plotBottom: Float, edge: Float,
): Float {
    val height = (plotBottom - plotTop).coerceAtLeast(0f)
    val rail = (plotBottom - edge).coerceAtLeast(plotTop)
    val fraction = when (entry.type) {
        WearJournalSync.TYPE_CARBS -> entry.amount.takeIf { it.isFinite() && it >= 0f }
            ?.let { 0.18f + (it / 80f).coerceIn(0f, 1f) * 0.62f }
        WearJournalSync.TYPE_ACTIVITY -> 0.42f // phone's default when intensity is unknown
        WearJournalSync.TYPE_NOTE -> 0.32f
        else -> null
    }
    return fraction?.let { (plotBottom - it * height).coerceIn((plotTop + edge).coerceAtMost(rail), rail) } ?: rail
}

internal data class JournalMarkerPlacement(val anchor: Offset, val chip: Rect?)

/** The anchor never moves with the label. Prefer a short diagonal stem and a
 * compact pill above the event, flip or stagger it only to avoid collisions.
 * Dense entries retain their actual event dots even if a pill will not fit. */
internal fun layoutJournalMarkers(
    anchors: List<Offset>,
    widths: List<Float>,
    chipHeight: Float,
    plot: Rect,
    gap: Float,
    trace: List<Offset> = emptyList(),
    excluded: List<Rect> = emptyList(),
): List<JournalMarkerPlacement> {
    val occupied = excluded.toMutableList()
    return anchors.zip(widths).map { (anchor, width) ->
        if (width > plot.width || chipHeight > plot.height || width <= 0f || chipHeight <= 0f) {
            JournalMarkerPlacement(anchor, null)
        } else {
            // The candidates near the event are preferred; left and right
            // flip at the edge, with a second lane only when needed.
            val lefts = listOf(anchor.x + gap, anchor.x - gap - width, anchor.x - width / 2f)
                .map { it.coerceIn(plot.left, plot.right - width) }.distinct()
            val tops = listOf(
                anchor.y - gap - chipHeight,
                anchor.y + gap,
                anchor.y - 2 * gap - 2 * chipHeight,
                anchor.y + 2 * gap + chipHeight,
            ).map { it.coerceIn(plot.top, plot.bottom - chipHeight) }.distinct()
            val chip = tops.asSequence().flatMap { top ->
                lefts.asSequence().map { left -> Rect(left, top, left + width, top + chipHeight) }
            }.firstOrNull { candidate ->
                val padded = Rect(candidate.left - gap / 2, candidate.top - gap / 2,
                    candidate.right + gap / 2, candidate.bottom + gap / 2)
                occupied.none { it.overlaps(padded) } &&
                    anchors.none { padded.contains(it) } &&
                    trace.none { padded.contains(it) }
            }
            if (chip != null) occupied.add(chip)
            JournalMarkerPlacement(anchor, chip)
        }
    }
}
