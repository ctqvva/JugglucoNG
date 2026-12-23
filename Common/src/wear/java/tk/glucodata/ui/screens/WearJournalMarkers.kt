package tk.glucodata.ui.screens

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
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

/** Overlay lane centers inside the existing plot, above bottom controls. */
internal fun journalMarkerLaneCenters(
    plotTop: Float,
    plotBottom: Float,
    rowHeight: Float,
    bottomClearance: Float,
): List<Float> {
    if (rowHeight <= 0f || plotBottom <= plotTop) return emptyList()
    val bottom = (plotBottom - bottomClearance).coerceAtLeast(plotTop)
    val rows = ((bottom - plotTop) / rowHeight).toInt().coerceIn(0, 2)
    return List(rows) { bottom - rowHeight * (it + 0.5f) }
}

internal data class JournalMarkerPlacement(val anchorX: Float, val labelX: Float, val row: Int?)

/**
 * Overlay two small label lanes on the unchanged plot. A dot is always at the exact
 * event time; put its amount beside it instead of drawing a separate axis strip.
 * At dense zoom levels the dots remain even when a label cannot fit.
 */
internal fun layoutJournalMarkers(
    timestamps: List<Long>,
    labelWidths: List<Float>,
    start: Long,
    end: Long,
    width: Float,
    gap: Float,
    maxRows: Int = 2,
): List<JournalMarkerPlacement> {
    if (end <= start || width <= 0f) return emptyList()
    val occupied = List(maxRows.coerceIn(0, 2)) { mutableListOf<ClosedFloatingPointRange<Float>>() }
    return timestamps.zip(labelWidths).map { (time, labelWidth) ->
        val anchor = ((time - start).toDouble() / (end - start) * width).toFloat().coerceIn(0f, width)
        // Prefer text to the right of its dot, flipping at the right edge.
        val starts = listOf(anchor + gap, anchor - gap - labelWidth)
            .filter { it >= 0f && it + labelWidth <= width }
        var result: JournalMarkerPlacement? = null
        // Try the preferred side in either lane before flipping the label.
        for (startX in starts) {
            val endX = startX + labelWidth
            val span = minOf(startX, anchor)..maxOf(endX, anchor)
            val row = occupied.indexOfFirst { spans ->
                spans.none { span.start < it.endInclusive + gap && span.endInclusive + gap > it.start }
            }
            if (row >= 0) {
                occupied[row].add(span)
                result = JournalMarkerPlacement(anchor, startX + labelWidth / 2f, row)
                break
            }
        }
        result ?: JournalMarkerPlacement(anchor, anchor, null)
    }
}
