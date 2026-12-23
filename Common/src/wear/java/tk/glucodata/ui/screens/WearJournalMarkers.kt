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

/** The time strip shows only confirmed, supported journal entries at their recorded times. */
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

internal data class JournalMarkerPlacement(val anchorX: Float, val labelX: Float, val row: Int?)

/**
 * Keep each event tick at its exact time. Labels may use a second row to avoid collisions;
 * at dense zoom levels the ticks remain even when a label cannot fit.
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
    val rightEdges = FloatArray(maxRows.coerceIn(0, 2)) { -gap }
    return timestamps.zip(labelWidths).map { (time, labelWidth) ->
        val anchor = ((time - start).toDouble() / (end - start) * width).toFloat().coerceIn(0f, width)
        val halfWidth = labelWidth / 2f
        val labelX = if (labelWidth <= width) anchor.coerceIn(halfWidth, width - halfWidth) else anchor
        val row = rightEdges.indices.firstOrNull {
            labelWidth <= width && labelX - halfWidth >= rightEdges[it] + gap
        }
        if (row != null) rightEdges[row] = labelX + halfWidth
        JournalMarkerPlacement(anchor, labelX, row)
    }
}
