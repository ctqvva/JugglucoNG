package tk.glucodata.glucosecomplication

import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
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

/** A valid-time range is anchored to the last actual phone serve, never the request time. */
internal fun journalComplicationValue(
    metric: JournalComplicationMetric,
    snapshot: WearJournalSync.ComplicationSnapshot?,
    nowMillis: Long,
    locale: Locale,
): JournalComplicationValue? {
    if (snapshot == null || !snapshot.journal.enabled || snapshot.journal.entries.any { it.pending }) return null
    val age = nowMillis - snapshot.servedAtMillis
    if (age !in 0L until JOURNAL_COMPLICATION_FRESH_MS) return null
    val display = WearJournalIobDisplay.of(snapshot.journal, nowMillis, locale, showKnownZeros = true)
    val value = metric.value(display) ?: return null
    return JournalComplicationValue(value, snapshot.servedAtMillis + JOURNAL_COMPLICATION_FRESH_MS)
}

/** The three optional providers share one request window, with no background polling loop. */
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
    private val metric: JournalComplicationMetric,
) : SuspendingComplicationDataSourceService() {
    private fun localizedContext(): Context {
        val locale = runCatching { util.getlocale() }.getOrNull() ?: resources.configuration.locales[0]
        return createConfigurationContext(Configuration(resources.configuration).apply { setLocale(locale) })
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        val context = localizedContext()
        return build(context, type, WearJournalIobDisplay.format(metric.previewValue, context.resources.configuration.locales[0]), null)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val now = System.currentTimeMillis()
        val snapshot = WearJournalSync.complicationSnapshot()
        if (snapshot == null || now - snapshot.servedAtMillis !in 0L until JOURNAL_COMPLICATION_REQUEST_MS) {
            requestThrottle.request(SystemClock::elapsedRealtime, WearJournalSync::requestComplicationSync)
        }
        val context = localizedContext()
        val value = journalComplicationValue(metric, snapshot, now, context.resources.configuration.locales[0])
        return build(context, request.complicationType, value?.value, value?.validUntilMillis)
    }

    private fun build(context: Context, type: ComplicationType, value: String?, validUntilMillis: Long?): ComplicationData? {
        val title = PlainComplicationText.Builder(context.getString(metric.titleResource)).build()
        val formatted = value?.let { context.getString(metric.unitResource, it) } ?: "—"
        val text = PlainComplicationText.Builder(formatted).build()
        val description = PlainComplicationText.Builder(
            "${context.getString(R.string.journal_title)}: ${context.getString(metric.labelResource)}, ${if (value == null) context.getString(R.string.novalue) else formatted}",
        ).build()
        val tap = GlucoseComplicationData.tapAction()
        val validity = validUntilMillis?.let { TimeRange.before(Instant.ofEpochMilli(it)) } ?: TimeRange.ALWAYS
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(text, description)
                .setTitle(title).setTapAction(tap).setValidTimeRange(validity).build()
            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(text, description)
                .setTitle(title).setTapAction(tap).setValidTimeRange(validity).build()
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
