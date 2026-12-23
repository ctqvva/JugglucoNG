package tk.glucodata.glucosecomplication

import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.SystemClock
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.PhotoImageComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.data.TimeRange
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.WearJournalSync
import tk.glucodata.data.journal.WearJournalIobDisplay
import tk.glucodata.util

internal enum class JournalComplicationMetric(
    val titleResource: Int,
    val labelResource: Int,
    val unitResource: Int,
    val previewValue: Float,
) {
    IOB(R.string.wear_complication_iob_short, R.string.notification_show_iob_title, R.string.unit_insulin_value, 1.2f),
    EIOB(R.string.wear_complication_eiob_short, R.string.journal_eiob_display_title, R.string.unit_insulin_value, 0.8f),
    COB(R.string.wear_complication_cob_short, R.string.notification_show_cob_title, R.string.unit_carbs_value, 15f),
    ;

    fun value(display: WearJournalIobDisplay): String? = when (this) {
        IOB -> display.iob
        EIOB -> display.eiob
        COB -> display.cob
    }
}

internal const val JOURNAL_COMPLICATION_FRESH_MS = 10 * 60_000L
internal const val JOURNAL_COMPLICATION_REQUEST_MS = 5 * 60_000L

internal data class JournalComplicationValue(val value: String, val validUntilMillis: Long)

/** One coherent, verified snapshot for all requested metrics. */
internal data class JournalComplicationSnapshotValues(
    val values: List<JournalComplicationValue?>,
    val validUntilMillis: Long?,
)

internal fun journalComplicationValues(
    metrics: List<JournalComplicationMetric>,
    snapshot: WearJournalSync.ComplicationSnapshot?,
    nowMillis: Long,
    locale: Locale,
): JournalComplicationSnapshotValues {
    val unavailable = JournalComplicationSnapshotValues(List(metrics.size) { null }, null)
    if (snapshot == null || !snapshot.journal.enabled || snapshot.journal.entries.any { it.pending }) return unavailable
    val age = nowMillis - snapshot.servedAtMillis
    if (age !in 0L until JOURNAL_COMPLICATION_FRESH_MS) return unavailable
    val display = WearJournalIobDisplay.of(snapshot.journal, nowMillis, locale, showKnownZeros = true)
    val expires = snapshot.servedAtMillis + JOURNAL_COMPLICATION_FRESH_MS
    val values = metrics.map { metric -> metric.value(display)?.let { JournalComplicationValue(it, expires) } }
    return JournalComplicationSnapshotValues(values, expires.takeIf { values.any { it != null } })
}

/** A valid-time range is anchored to the last actual phone serve, never the request time. */
internal fun journalComplicationValue(
    metric: JournalComplicationMetric,
    snapshot: WearJournalSync.ComplicationSnapshot?,
    nowMillis: Long,
    locale: Locale,
): JournalComplicationValue? = journalComplicationValues(listOf(metric), snapshot, nowMillis, locale).values.single()

/** Keep confirmed zero distinct from unavailable data, but do not draw inactive
 * carbs. Insulin zeros still have meaning for individually selected slots. */
internal fun visibleJournalComplicationValues(
    metrics: List<JournalComplicationMetric>, values: List<String?>,
): List<Pair<JournalComplicationMetric, String?>> =
    metrics.zip(values).filterNot { (metric, value) -> metric == JournalComplicationMetric.COB && value == "0" }

/** Transparent, native-aspect readout for the wider photo-image slots.
 * Keep metric names explicit: IOB and eIOB share the same unit but are not interchangeable. */
internal fun journalComplicationBitmap(rows: List<Pair<String, String>>, plex: Typeface): Bitmap {
    require(rows.size in 2..3)
    val width = 256
    val height = 132
    val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val boldFace = Typeface.create(plex, Typeface.BOLD)
    val rowHeight = if (rows.size == 3) 39f else 52f
    val top = (height - rowHeight * rows.size) / 2f
    val labelSize = if (rows.size == 3) 28f else 30f
    val amountSize = if (rows.size == 3) 36f else 40f
    // Keep the label/amount columns together as one centered group instead
    // of pinning them to opposite edges of the slot. No tile/background.
    paint.typeface = plex
    paint.textSize = labelSize
    val labelWidth = rows.maxOf { paint.measureText(it.first) }.coerceAtMost(80f)
    paint.typeface = boldFace
    paint.textSize = amountSize
    val amountWidth = rows.maxOf { paint.measureText(it.second) }.coerceAtMost(126f)
    val gap = 16f
    val left = (width - labelWidth - gap - amountWidth) / 2f
    val amountLeft = left + labelWidth + gap
    rows.forEachIndexed { index, (label, amount) ->
        val center = top + rowHeight * (index + 0.5f)
        fun draw(text: String, x: Float, maxWidth: Float, size: Float, color: Int, bold: Boolean, align: Paint.Align) {
            paint.typeface = if (bold) boldFace else plex
            paint.textSize = size
            paint.color = color
            paint.textAlign = align
            val measured = paint.measureText(text)
            if (measured > maxWidth) paint.textSize *= maxWidth / measured
            val baseline = center - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(text, x, baseline, paint)
        }
        draw(label, left, labelWidth, labelSize, 0xffb0bec5.toInt(), false, Paint.Align.LEFT)
        draw(amount, amountLeft, amountWidth, amountSize, 0xfff5f6f7.toInt(), true, Paint.Align.LEFT)
    }
    return image
}

/** The optional providers share one request window, with no background polling loop. */
internal class JournalComplicationRequestThrottle {
    private val inFlight = Mutex()
    private var lastRequestAt: Long? = null

    /** Do not consume the window until a real transport send succeeds. */
    suspend fun request(nowElapsedMillis: () -> Long, send: suspend () -> Boolean): Boolean {
        if (!inFlight.tryLock()) return false
        try {
            val now = nowElapsedMillis()
            if (lastRequestAt?.let { now - it in 0L until JOURNAL_COMPLICATION_REQUEST_MS } == true) return false
            if (!send()) return false
            lastRequestAt = nowElapsedMillis()
            return true
        } finally {
            inFlight.unlock()
        }
    }
}

/**
 * Optional user-selected journal totals. The system requests updates only for
 * configured slots; phone serves and local pending changes request a redraw.
 * No risk colouring or glucose-derived calculation is applied here.
 */
abstract class JournalComplicationDataSourceService internal constructor(
    private vararg val metrics: JournalComplicationMetric,
) : SuspendingComplicationDataSourceService() {
    private fun localizedContext(): Context {
        val locale = runCatching { util.getlocale() }.getOrNull() ?: resources.configuration.locales[0]
        return createConfigurationContext(Configuration(resources.configuration).apply { setLocale(locale) })
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        val context = localizedContext()
        return build(context, type, metrics.map { WearJournalIobDisplay.format(it.previewValue, context.resources.configuration.locales[0]) }, null)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val now = System.currentTimeMillis()
        val snapshot = WearJournalSync.complicationSnapshot()
        if (snapshot == null || now - snapshot.servedAtMillis !in 0L until JOURNAL_COMPLICATION_REQUEST_MS) {
            requestThrottle.request(SystemClock::elapsedRealtime, WearJournalSync::requestComplicationSync)
        }
        val context = localizedContext()
        val values = journalComplicationValues(metrics.toList(), snapshot, now, context.resources.configuration.locales[0])
        return build(context, request.complicationType, values.values.map { it?.value }, values.validUntilMillis)
    }

    private fun build(context: Context, type: ComplicationType, values: List<String?>, validUntilMillis: Long?): ComplicationData? {
        val formatted = metrics.zip(values).map { (metric, value) ->
            value?.let { context.getString(metric.unitResource, it) } ?: "—"
        }
        val description = PlainComplicationText.Builder(
            metrics.zip(values).zip(formatted).joinToString("; ") { (pair, amount) ->
                val (metric, value) = pair
                "${context.getString(metric.labelResource)}: ${if (value == null) context.getString(R.string.novalue) else amount}"
            },
        ).build()
        val tap = GlucoseComplicationData.tapAction()
        val validity = validUntilMillis?.let { TimeRange.before(Instant.ofEpochMilli(it)) } ?: TimeRange.ALWAYS
        if (metrics.size > 1) {
            val rows = visibleJournalComplicationValues(metrics.toList(), values).map { (metric, value) ->
                context.getString(metric.titleResource) to (value?.let { context.getString(metric.unitResource, it) } ?: "—")
            }
            // The picker can choose LONG_TEXT even on a slot that accepts
            // images. Provide both a readable generic fallback (explicit
            // separators, since WFF can flatten line breaks) and the bitmap.
            if (type !in setOf(ComplicationType.PHOTO_IMAGE, ComplicationType.SMALL_IMAGE, ComplicationType.LONG_TEXT)) return null
            val icon = Icon.createWithBitmap(journalComplicationBitmap(rows, context.resources.getFont(R.font.ibm_plex_sans_var)))
            val small = SmallImage.Builder(icon, SmallImageType.PHOTO).build()
            return when (type) {
                ComplicationType.LONG_TEXT -> {
                    val text = PlainComplicationText.Builder(rows.joinToString(" · ") { (label, amount) -> "$label $amount" }).build()
                    // Stable, language-neutral acronym title lets our bundled
                    // face select the associated bitmap instead of flat text.
                    val title = PlainComplicationText.Builder(context.getString(
                        if (metrics.size == 3) R.string.wear_complication_all_totals else R.string.wear_complication_insulin_totals,
                    )).build()
                    LongTextComplicationData.Builder(text, description)
                        .setTitle(title).setSmallImage(small).setTapAction(tap).setValidTimeRange(validity).build()
                }
                ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                    small, description,
                ).setTapAction(tap).setValidTimeRange(validity).build()
                ComplicationType.PHOTO_IMAGE -> PhotoImageComplicationData.Builder(icon, description)
                    .setTapAction(tap).setValidTimeRange(validity).build()
                else -> null
            }
        }
        val metric = metrics.single()
        // A nonempty whitespace text clears an existing reading without
        // presenting NO_DATA (unknown) or a zero. The selected slot and its
        // freshness deadline remain intact; the next real COB redraws it.
        val text = PlainComplicationText.Builder(
            if (visibleJournalComplicationValues(metrics.toList(), values).isEmpty()) " " else formatted.single(),
        ).build()
        // Grams distinguish COB on its own; distinguish the two insulin measures explicitly.
        val title = PlainComplicationText.Builder(context.getString(metric.titleResource)).build()
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(text, description)
                .apply { if (metric != JournalComplicationMetric.COB) setTitle(title) }
                .setTapAction(tap).setValidTimeRange(validity).build()
            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(text, description)
                .apply { if (metric != JournalComplicationMetric.COB) setTitle(title) }
                .setTapAction(tap).setValidTimeRange(validity).build()
            else -> null
        }
    }

    companion object {
        private val requestThrottle = JournalComplicationRequestThrottle()

        /** Wake the selected providers via the standard system update requester. */
        fun updateAll() {
            val context = Applic.app ?: return
            listOf(
                JournalIobDataSourceService::class.java,
                JournalEffectiveIobDataSourceService::class.java,
                JournalCobDataSourceService::class.java,
                JournalInsulinTotalsDataSourceService::class.java,
                JournalAllTotalsDataSourceService::class.java,
            ).forEach { provider ->
                runCatching {
                    ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, provider)).requestUpdateAll()
                }
            }
        }
    }
}

class JournalIobDataSourceService : JournalComplicationDataSourceService(JournalComplicationMetric.IOB)
class JournalEffectiveIobDataSourceService : JournalComplicationDataSourceService(JournalComplicationMetric.EIOB)
class JournalCobDataSourceService : JournalComplicationDataSourceService(JournalComplicationMetric.COB)

class JournalInsulinTotalsDataSourceService : JournalComplicationDataSourceService(
    JournalComplicationMetric.IOB, JournalComplicationMetric.EIOB,
)
class JournalAllTotalsDataSourceService : JournalComplicationDataSourceService(
    JournalComplicationMetric.IOB, JournalComplicationMetric.EIOB, JournalComplicationMetric.COB,
)
