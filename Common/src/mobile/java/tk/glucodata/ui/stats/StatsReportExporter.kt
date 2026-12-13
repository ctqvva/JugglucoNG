package tk.glucodata.ui.stats

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.GlucoseRangeColors
import tk.glucodata.R
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.util.GlucoseFormatter
import tk.glucodata.ui.util.formatDisplayDurationDays
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object StatsReportExporter {
    private const val TAG = "StatsReportExporter"
    private const val SHARE_CACHE_DIR = "exports"
    private const val SHARE_FILE_PREFIX = "JugglucoNG_AGP_"
    private const val SHARE_CACHE_MAX_AGE_MS = 24L * 60 * 60 * 1000L
    private const val SHARE_CACHE_MAX_FILES = 10

    enum class PdfVisualStyle(
        val prefValue: String,
        @param:StringRes val labelResId: Int
    ) {
        CLINICAL("clinical", R.string.report_style_clinical),
        EDITORIAL("editorial", R.string.report_style_editorial),
        MONOCHROME("monochrome", R.string.report_style_monochrome);

        companion object {
            fun fromPref(raw: String?): PdfVisualStyle = when (raw) {
                "clinical", "current", "minimal_swiss", "premium_dark_ink" -> CLINICAL
                "editorial", "medical_journal", "elegant_typography" -> EDITORIAL
                "monochrome" -> MONOCHROME
                else -> CLINICAL
            }
        }
    }

    enum class ReportPreset(
        val prefValue: String,
        @param:StringRes val labelResId: Int,
        @param:StringRes val descResId: Int
    ) {
        AGP_SUMMARY("agp_summary", R.string.report_preset_agp, R.string.report_preset_agp_desc),
        STANDARD("standard", R.string.report_preset_standard, R.string.report_preset_standard_desc),
        DETAILED("detailed", R.string.report_preset_detailed, R.string.report_preset_detailed_desc);

        companion object {
            fun fromPref(raw: String?): ReportPreset =
                entries.firstOrNull { it.prefValue == raw } ?: STANDARD
        }
    }

    enum class PageSize(
        val prefValue: String,
        /** Physical PDF page width in PostScript points (1/72 inch). */
        val widthPt: Int,
        /** Physical PDF page height in PostScript points (1/72 inch). */
        val heightPt: Int,
        /** Logical 150-DPI canvas width used for vector layout coordinates. */
        val layoutWidth: Int,
        /** Logical 150-DPI canvas height used for vector layout coordinates. */
        val layoutHeight: Int,
        @param:StringRes val labelResId: Int
    ) {
        A4("a4", 595, 842, 1240, 1754, R.string.report_paper_a4),
        LETTER("letter", 612, 792, 1275, 1650, R.string.report_paper_letter);

        companion object {
            fun fromPref(raw: String?): PageSize =
                entries.firstOrNull { it.prefValue == raw } ?: A4
        }
    }

    data class ReportOptions(
        val preset: ReportPreset = ReportPreset.STANDARD,
        val style: PdfVisualStyle = PdfVisualStyle.CLINICAL,
        val pageSize: PageSize = PageSize.A4,
        val includePatternsAndRisk: Boolean = true,
        val includeDailyProfiles: Boolean = true,
        val includeDataTables: Boolean = false,
        val includeInsights: Boolean = true,
        val maxDailyProfileDays: Int = 14
    ) {
        companion object {
            fun forPreset(
                preset: ReportPreset,
                style: PdfVisualStyle = PdfVisualStyle.CLINICAL,
                pageSize: PageSize = PageSize.A4
            ): ReportOptions = when (preset) {
                ReportPreset.AGP_SUMMARY -> ReportOptions(
                    preset = preset,
                    style = style,
                    pageSize = pageSize,
                    includePatternsAndRisk = false,
                    includeDailyProfiles = false,
                    includeDataTables = false,
                    includeInsights = true,
                    maxDailyProfileDays = 0
                )
                ReportPreset.STANDARD -> ReportOptions(
                    preset = preset,
                    style = style,
                    pageSize = pageSize,
                    includePatternsAndRisk = true,
                    includeDailyProfiles = true,
                    includeDataTables = false,
                    includeInsights = true,
                    maxDailyProfileDays = 14
                )
                ReportPreset.DETAILED -> ReportOptions(
                    preset = preset,
                    style = style,
                    pageSize = pageSize,
                    includePatternsAndRisk = true,
                    includeDailyProfiles = true,
                    includeDataTables = true,
                    includeInsights = true,
                    maxDailyProfileDays = 28
                )
            }
        }
    }

    /** Preview colours read by the Export bottom sheet so swatches stay in sync with PDFs. */
    data class PdfStyleSwatch(
        val paper: Int,
        val surface: Int,
        val ink: Int,
        val accent: Int,
        val headerBlock: Int,
        val targetBand: Int,
        val isMonochrome: Boolean,
        val usesSerif: Boolean
    )

    fun swatch(style: PdfVisualStyle): PdfStyleSwatch {
        val p = resolvePalette(style)
        val previewPaper = when (style) {
            PdfVisualStyle.EDITORIAL -> Color.rgb(245, 238, 224)
            else -> p.paper
        }
        val headerBlock = when (style) {
            PdfVisualStyle.CLINICAL -> p.tirInRange
            PdfVisualStyle.EDITORIAL -> Color.rgb(184, 126, 86)
            PdfVisualStyle.MONOCHROME -> Color.rgb(122, 122, 122)
        }
        return PdfStyleSwatch(
            paper = previewPaper,
            surface = p.surface,
            ink = p.ink,
            accent = p.accent,
            headerBlock = headerBlock,
            targetBand = p.tirInRange,
            isMonochrome = p.isMonochrome,
            usesSerif = style == PdfVisualStyle.EDITORIAL
        )
    }

    data class PatientInfo(
        val name: String = "",
        val identifier: String = "",
        val dateOfBirth: String = "",
        val clinician: String = ""
    ) {
        fun hasContent(): Boolean =
            name.isNotBlank() || identifier.isNotBlank() || dateOfBirth.isNotBlank() || clinician.isNotBlank()

        fun sanitized(): PatientInfo = copy(
            name = name.trim(),
            identifier = identifier.trim(),
            dateOfBirth = dateOfBirth.trim(),
            clinician = clinician.trim()
        )
    }

    fun suggestedFileName(reportDays: Int, dateRange: StatsDateRange? = null): String {
        val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val span = (dateRange?.daySpan ?: reportDays).coerceAtLeast(1)
        return "${SHARE_FILE_PREFIX}${span}d_${dateStamp}.pdf"
    }

    suspend fun exportComprehensivePdf(
        context: Context,
        uri: Uri,
        uiState: StatsUiState,
        reportDays: Int = uiState.selectedRange?.days?.takeIf { it > 0 }
            ?: uiState.activeRange?.daySpan?.takeIf { it > 0 }
            ?: 14,
        patientInfo: PatientInfo? = null,
        options: ReportOptions = ReportOptions()
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val renderer = buildDocumentRenderer(
                context = context,
                uiState = uiState,
                reportDays = reportDays,
                patientInfo = patientInfo,
                options = options
            )
            context.contentResolver.openOutputStream(uri)?.use { out ->
                writePdf(renderer, out)
            } ?: throw IOException("Unable to open destination file")
        }.onFailure {
            Log.e(TAG, "exportComprehensivePdf failed", it)
        }
    }

    /**
     * Generates the PDF into a unique file inside `cacheDir/exports/` so earlier shared
     * drafts/viewers keep their URI intact, pruning only exports older than 24 hours (or
     * beyond the newest [SHARE_CACHE_MAX_FILES] files).
     */
    suspend fun exportPdfToShareCache(
        context: Context,
        uiState: StatsUiState,
        reportDays: Int,
        patientInfo: PatientInfo? = null,
        options: ReportOptions = ReportOptions()
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val renderer = buildDocumentRenderer(
                context = context,
                uiState = uiState,
                reportDays = reportDays,
                patientInfo = patientInfo,
                options = options
            )
            val cacheDir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
            // Rolling windows can touch N+1 calendar dates. Use the same requested
            // period as the report header and Save PDF filename.
            val targetFile = createUniqueShareFile(cacheDir, reportDays)
            FileOutputStream(targetFile).use { out -> writePdf(renderer, out) }
            pruneStaleShareFiles(cacheDir, keepFile = targetFile)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        }.onFailure {
            Log.e(TAG, "exportPdfToShareCache failed", it)
        }
    }

    internal fun createUniqueShareFile(
        cacheDir: File,
        reportDays: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): File {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date(nowMillis))
        val span = reportDays.coerceAtLeast(1)
        val nonce = java.util.UUID.randomUUID().toString().substring(0, 6)
        return File(cacheDir, "${SHARE_FILE_PREFIX}${span}d_${stamp}_${nonce}.pdf")
    }

    internal fun pruneStaleShareFiles(
        cacheDir: File,
        keepFile: File? = null,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val existing = cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith(SHARE_FILE_PREFIX) && file.name.endsWith(".pdf")
        }?.sortedByDescending { it.lastModified() } ?: return

        val cutoff = nowMillis - SHARE_CACHE_MAX_AGE_MS
        existing.forEachIndexed { index, file ->
            if (keepFile != null && file.absolutePath == keepFile.absolutePath) return@forEachIndexed
            val tooOld = file.lastModified() < cutoff
            val overQuota = index >= SHARE_CACHE_MAX_FILES
            if (tooOld || overQuota) {
                runCatching { file.delete() }
            }
        }
    }

    internal fun writePdf(renderer: ReportDocumentRenderer, outputStream: OutputStream) {
        val doc = PdfDocument()
        try {
            val scaleX = renderer.pdfPageWidthPt.toFloat() / renderer.pageWidth.toFloat()
            val scaleY = renderer.pdfPageHeightPt.toFloat() / renderer.pageHeight.toFloat()
            for (index in 0 until renderer.pageCount) {
                val info = PdfDocument.PageInfo.Builder(
                    renderer.pdfPageWidthPt,
                    renderer.pdfPageHeightPt,
                    index + 1
                ).create()
                val page = doc.startPage(info)
                page.canvas.save()
                page.canvas.scale(scaleX, scaleY)
                renderer.renderPage(index, page.canvas)
                page.canvas.restore()
                doc.finishPage(page)
            }
            doc.writeTo(outputStream)
        } finally {
            doc.close()
        }
    }

    // --------------------------------------------------------- theme & fonts

    internal fun resolvePalette(style: PdfVisualStyle): ReportRenderPalette {
        val tirVeryLow = GlucoseRangeColors.veryLow(false)
        val tirLow = GlucoseRangeColors.low(false)
        val tirInRange = GlucoseRangeColors.inRange(false)
        val tirHigh = GlucoseRangeColors.high(false)
        val tirVeryHigh = GlucoseRangeColors.veryHigh(false)

        return when (style) {
            PdfVisualStyle.CLINICAL -> ReportRenderPalette(
                isMonochrome = false,
                paper = Color.WHITE,
                surface = Color.WHITE,
                surfaceSubtle = Color.rgb(246, 248, 250),
                ink = Color.rgb(17, 24, 39),
                inkSecondary = Color.rgb(65, 76, 94),
                inkMuted = Color.rgb(107, 114, 128),
                rule = Color.rgb(226, 232, 240),
                ruleStrong = Color.rgb(198, 207, 220),
                accent = Color.rgb(24, 78, 119),
                accentSoft = Color.argb(24, 24, 78, 119),
                agpMedian = Color.rgb(18, 63, 102),
                agpIqrFill = Color.argb(66, 37, 99, 155),
                agpOuterFill = Color.argb(26, 37, 99, 155),
                agpOuterStroke = Color.argb(145, 37, 99, 155),
                targetBandFill = Color.argb(28, Color.red(tirInRange), Color.green(tirInRange), Color.blue(tirInRange)),
                targetLine = tirInRange,
                tirVeryLow = tirVeryLow,
                tirLow = tirLow,
                tirInRange = tirInRange,
                tirHigh = tirHigh,
                tirVeryHigh = tirVeryHigh,
                positive = tirInRange,
                attention = Color.rgb(186, 108, 18),
                caution = tirVeryLow
            )

            PdfVisualStyle.EDITORIAL -> ReportRenderPalette(
                isMonochrome = false,
                paper = Color.rgb(250, 248, 244),
                surface = Color.rgb(255, 254, 251),
                surfaceSubtle = Color.rgb(243, 240, 233),
                ink = Color.rgb(28, 32, 38),
                inkSecondary = Color.rgb(74, 80, 88),
                inkMuted = Color.rgb(116, 119, 124),
                rule = Color.rgb(224, 219, 209),
                ruleStrong = Color.rgb(194, 188, 177),
                accent = Color.rgb(31, 78, 95),
                accentSoft = Color.argb(24, 31, 78, 95),
                agpMedian = Color.rgb(26, 68, 82),
                agpIqrFill = Color.argb(62, 39, 98, 116),
                agpOuterFill = Color.argb(24, 39, 98, 116),
                agpOuterStroke = Color.argb(140, 39, 98, 116),
                targetBandFill = Color.argb(26, Color.red(tirInRange), Color.green(tirInRange), Color.blue(tirInRange)),
                targetLine = Color.rgb(44, 116, 86),
                tirVeryLow = tirVeryLow,
                tirLow = tirLow,
                tirInRange = tirInRange,
                tirHigh = tirHigh,
                tirVeryHigh = tirVeryHigh,
                positive = Color.rgb(44, 116, 86),
                attention = Color.rgb(168, 102, 28),
                caution = Color.rgb(168, 48, 48)
            )

            PdfVisualStyle.MONOCHROME -> ReportRenderPalette(
                isMonochrome = true,
                paper = Color.WHITE,
                surface = Color.WHITE,
                surfaceSubtle = Color.rgb(243, 244, 246),
                ink = Color.rgb(12, 12, 12),
                inkSecondary = Color.rgb(55, 55, 55),
                inkMuted = Color.rgb(104, 104, 104),
                rule = Color.rgb(212, 212, 212),
                ruleStrong = Color.rgb(148, 148, 148),
                accent = Color.rgb(18, 18, 18),
                accentSoft = Color.argb(22, 18, 18, 18),
                agpMedian = Color.rgb(12, 12, 12),
                agpIqrFill = Color.argb(62, 40, 40, 40),
                agpOuterFill = Color.argb(24, 40, 40, 40),
                agpOuterStroke = Color.rgb(88, 88, 88),
                targetBandFill = Color.argb(20, 0, 0, 0),
                targetLine = Color.rgb(72, 72, 72),
                tirVeryLow = Color.rgb(26, 26, 26),
                tirLow = Color.rgb(86, 86, 86),
                tirInRange = Color.rgb(168, 168, 168),
                tirHigh = Color.rgb(118, 118, 118),
                tirVeryHigh = Color.rgb(48, 48, 48),
                positive = Color.rgb(28, 28, 28),
                attention = Color.rgb(68, 68, 68),
                caution = Color.rgb(12, 12, 12)
            )
        }
    }

    internal fun resolveTypefaces(context: Context, style: PdfVisualStyle): ReportTypefaces {
        val sansBase = runCatching { ResourcesCompat.getFont(context, R.font.ibm_plex_sans_var) }
            .onFailure { Log.w(TAG, "Unable to load ibm_plex_sans_var, using system sans-serif", it) }
            .getOrNull()
            ?: Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)

        fun weighted(base: Typeface, weight: Int, boldFallback: Boolean): Typeface =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(base, weight, false)
            } else {
                Typeface.create(base, if (boldFallback) Typeface.BOLD else Typeface.NORMAL)
            }

        val bodyRegular = weighted(sansBase, 400, boldFallback = false)
        val bodyMedium = weighted(sansBase, 500, boldFallback = false)
        val bodyBold = weighted(sansBase, 700, boldFallback = true)

        val serifBold = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        return if (style == PdfVisualStyle.EDITORIAL) {
            ReportTypefaces(
                displayBold = serifBold,
                headingBold = serifBold,
                bodyRegular = bodyRegular,
                bodyMedium = bodyMedium,
                bodyBold = bodyBold
            )
        } else {
            ReportTypefaces(
                displayBold = bodyBold,
                headingBold = weighted(sansBase, 600, boldFallback = true),
                bodyRegular = bodyRegular,
                bodyMedium = bodyMedium,
                bodyBold = bodyBold
            )
        }
    }

    // --------------------------------------------------- page plan & renderer

    internal sealed class ReportPageSpec {
        data object AgpSummary : ReportPageSpec()
        data object PatternsAndRisk : ReportPageSpec()
        data class DailyProfiles(
            val entries: List<Pair<LocalDate, List<GlucosePoint>>>,
            val totalDaysWithData: Int,
            val displayedDays: Int,
            val rowsPerPage: Int
        ) : ReportPageSpec()

        data class DataTablesLead(
            val dailySlice: List<DayBreakdown>,
            val totalDays: Int
        ) : ReportPageSpec()

        data class DailyLogContinuation(
            val dailySlice: List<DayBreakdown>,
            val totalDays: Int
        ) : ReportPageSpec()
    }

    internal class ReportDocumentRenderer(
        private val context: Context,
        private val uiState: StatsUiState,
        private val reportWindowDays: Int,
        private val patientInfo: PatientInfo?,
        private val options: ReportOptions,
        private val palette: ReportRenderPalette,
        private val typefaces: ReportTypefaces,
        val pages: List<ReportPageSpec>
    ) {
        val pageWidth: Int = options.pageSize.layoutWidth
        val pageHeight: Int = options.pageSize.layoutHeight
        val pdfPageWidthPt: Int = options.pageSize.widthPt
        val pdfPageHeightPt: Int = options.pageSize.heightPt
        val pageCount: Int = pages.size

        private val marginX = 64f
        private val marginTop = 52f
        private val footerTopY = pageHeight - 54f
        private val contentBottomLimit = footerTopY - 22f
        private val contentLeft = marginX
        private val contentRight = pageWidth - marginX
        private val contentWidth = contentRight - contentLeft

        private val summary = uiState.summary
        private val isMmol = uiState.unit == GlucoseUnit.MMOL
        private val unitLabel = context.getString(if (isMmol) R.string.unit_mmol else R.string.unit_mg)
        private val displayLocale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        private val generatedAt = SimpleDateFormat("MMM d, yyyy · HH:mm", displayLocale).format(Date())
        private val generatedShort = SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(displayLocale, "yMMMd"), displayLocale).format(Date())
        private val zone = ZoneId.systemDefault()
        private val dayHeaderFmt = localizedStatsDateFormatter("MMMEd", displayLocale)
        private val shortDateFmt = localizedStatsDateFormatter("yMMMd", displayLocale)
        private val isoDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

        private val windowSpanText: String = buildWindowSpanText()
        private val daysByDate: Map<LocalDate, DayBreakdown> = summary.days.associateBy { it.date }
        private val cadenceMinutes: Int = (summary.coverage.cadenceMillis / 60_000L).toInt().coerceIn(1, 15)

        private fun buildWindowSpanText(): String {
            val startMs = uiState.activeRange?.startMillis?.takeIf { it > 0L }
                ?: summary.firstTimestamp.takeIf { it > 0L }
            val endMs = uiState.activeRange?.endMillis?.takeIf { it > 0L }
                ?: summary.lastTimestamp.takeIf { it > 0L }
            if (startMs == null || endMs == null) return formatReportDays(reportWindowDays)
            val startDate = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
            val endDate = Instant.ofEpochMilli(endMs).atZone(zone).toLocalDate()
            return if (startDate == endDate) {
                startDate.format(shortDateFmt)
            } else {
                "${startDate.format(shortDateFmt)} – ${endDate.format(shortDateFmt)}"
            }
        }

        private fun formatReportDays(days: Int): String =
            formatDisplayDurationDays(days, context.resources.configuration.locales[0] ?: Locale.getDefault())

        private fun cleanStr(@StringRes resId: Int, vararg args: Any): String {
            val raw = if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
            return raw.replace("%%", "%")
        }

        private fun formatGlucose(mgDl: Float, withUnit: Boolean = false): String {
            val num = if (isMmol) {
                String.format(displayLocale, "%.1f", GlucoseFormatter.mgToMmol(mgDl))
            } else {
                mgDl.roundToInt().toString()
            }
            return if (withUnit) "$num $unitLabel" else num
        }

        private fun formatDeltaGlucose(deltaMgDl: Float): String {
            val sign = if (deltaMgDl > 0f) "+" else if (deltaMgDl < 0f) "−" else ""
            val mag = abs(deltaMgDl)
            val formatted = if (isMmol) {
                String.format(displayLocale, "%.1f", GlucoseFormatter.mgToMmol(mag))
            } else {
                mag.roundToInt().toString()
            }
            return "$sign$formatted"
        }

        private fun formatPercent(value: Float, decimals: Int = 1): String =
            formatLocalePercent(value, fractionDigits = decimals, locale = displayLocale)

        private fun formatDailyDuration(percent: Float): String {
            val totalMin = (24f * 60f * (percent.coerceIn(0f, 100f) / 100f)).roundToInt().coerceAtLeast(0)
            return cleanStr(R.string.report_avg_per_day, formatMinutes(totalMin))
        }

        private fun formatMinutes(minutes: Int): String {
            val clamped = minutes.coerceAtLeast(0)
            val h = clamped / 60
            val m = clamped % 60
            return when {
                h == 0 -> cleanStr(R.string.stats_duration_minutes, m)
                m == 0 -> cleanStr(R.string.stats_duration_hours, h)
                else -> cleanStr(R.string.stats_duration_hours_minutes, h, m)
            }
        }

        private fun paint(
            typeface: Typeface,
            size: Float,
            color: Int,
            align: Paint.Align = Paint.Align.LEFT
        ): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = size
            this.color = color
            textAlign = align
            fontFeatureSettings = "tnum"
        }

        private fun fitSingleLine(text: String, maxWidth: Float, paint: Paint): String {
            if (text.isBlank() || paint.measureText(text) <= maxWidth) return text
            val ellipsis = "…"
            var end = text.length
            while (end > 0 && paint.measureText(text.substring(0, end) + ellipsis) > maxWidth) {
                end--
            }
            return if (end <= 0) ellipsis else text.substring(0, end).trimEnd() + ellipsis
        }

        private fun wrapTextLines(text: String, maxWidth: Float, paint: Paint, maxLines: Int = Int.MAX_VALUE): List<String> {
            val clean = text.trim()
            if (clean.isEmpty() || maxLines <= 0) return emptyList()
            val words = clean.split(Regex("\\s+"))
            val lines = mutableListOf<String>()
            var current = ""
            for (word in words) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (paint.measureText(candidate) <= maxWidth) {
                    current = candidate
                } else {
                    if (current.isNotEmpty()) {
                        lines += current
                        if (lines.size == maxLines) {
                            lines[lines.lastIndex] = fitSingleLine(lines.last() + "…", maxWidth, paint)
                            return lines
                        }
                    }
                    current = word
                }
            }
            if (current.isNotEmpty()) lines += current
            if (lines.size > maxLines) {
                val trimmed = lines.take(maxLines).toMutableList()
                trimmed[trimmed.lastIndex] = fitSingleLine(trimmed.last() + "…", maxWidth, paint)
                return trimmed
            }
            return lines
        }

        fun renderPage(pageIndex: Int, canvas: Canvas) {
            val pageNum = pageIndex + 1
            // Fill clean paper canvas
            canvas.drawRect(0f, 0f, pageWidth.toFloat(), pageHeight.toFloat(), Paint().apply {
                style = Paint.Style.FILL
                color = palette.paper
            })

            when (val spec = pages[pageIndex]) {
                is ReportPageSpec.AgpSummary -> renderAgpSummaryPage(canvas, pageNum)
                is ReportPageSpec.PatternsAndRisk -> renderPatternsAndRiskPage(canvas, pageNum)
                is ReportPageSpec.DailyProfiles -> renderDailyProfilesPage(canvas, pageNum, spec)
                is ReportPageSpec.DataTablesLead -> renderDataTablesLeadPage(canvas, pageNum, spec)
                is ReportPageSpec.DailyLogContinuation -> renderDailyLogContinuationPage(canvas, pageNum, spec)
            }

            drawFooter(canvas, pageNum)
        }

        // ----------------------------------------------- masthead & chrome

        private fun drawPage1Masthead(canvas: Canvas): Float {
            // Crisp top accent bar across content width
            val topRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = palette.accent
            }
            canvas.drawRect(contentLeft, marginTop, contentRight, marginTop + 3.5f, topRulePaint)

            val topY = marginTop + 20f
            val hasPatient = patientInfo?.hasContent() == true
            val rightColW = 350f
            val leftColMaxW = contentWidth - rightColW - 28f

            // Left column: Kicker, Primary Title, Date Window Metadata
            val kickerPaint = paint(typefaces.bodyBold, 11.5f, palette.accent).apply {
                letterSpacing = 0.08f
            }
            canvas.drawText(cleanStr(R.string.report_kicker), contentLeft, topY + 6f, kickerPaint)

            val headlineText = if (hasPatient && patientInfo!!.name.isNotBlank()) {
                patientInfo.name
            } else {
                cleanStr(R.string.report_page1_title)
            }
            val titlePaint = paint(typefaces.displayBold, 31f, palette.ink)
            canvas.drawText(fitSingleLine(headlineText, leftColMaxW, titlePaint), contentLeft, topY + 42f, titlePaint)

            val formattedReadings = NumberFormat.getIntegerInstance(displayLocale).format(summary.readingCount)
            val metaLine = cleanStr(
                R.string.report_masthead_meta,
                windowSpanText,
                reportWindowDays,
                formattedReadings,
                unitLabel
            )
            val metaPaint = paint(typefaces.bodyRegular, 14f, palette.inkSecondary)
            canvas.drawText(fitSingleLine(metaLine, leftColMaxW, metaPaint), contentLeft, topY + 66f, metaPaint)

            // Secondary subtle line when patient name is headline
            val subInfoText = if (hasPatient && patientInfo!!.name.isNotBlank()) {
                "${cleanStr(R.string.report_page1_title)}  ·  ${cleanStr(R.string.report_target_low_high)}: ${formatGlucose(uiState.targets.lowMgDl)}–${formatGlucose(uiState.targets.highMgDl, true)}"
            } else {
                "${cleanStr(R.string.report_target_low_high)}: ${formatGlucose(uiState.targets.lowMgDl)}–${formatGlucose(uiState.targets.highMgDl, true)}  ·  ${cleanStr(R.string.report_generated_at, generatedAt)}"
            }
            val subInfoPaint = paint(typefaces.bodyRegular, 13f, palette.inkMuted)
            canvas.drawText(fitSingleLine(subInfoText, leftColMaxW, subInfoPaint), contentLeft, topY + 86f, subInfoPaint)

            // Right column: vertical hairline divider + aligned Patient / Metadata block
            val rightColLeft = contentRight - rightColW
            val vRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 1f; color = palette.rule
            }
            val rightRows = buildList {
                if (hasPatient) {
                    val info = patientInfo!!
                    if (info.identifier.isNotBlank()) add(cleanStr(R.string.patient_id_label) to info.identifier)
                    if (info.dateOfBirth.isNotBlank()) add(cleanStr(R.string.patient_dob_label) to info.dateOfBirth)
                    if (info.clinician.isNotBlank()) add(cleanStr(R.string.patient_clinician_label) to info.clinician)
                    add(cleanStr(R.string.report_generated_at, "").trim() to generatedShort)
                } else {
                    add(cleanStr(R.string.report_data_density) to formatPercent(summary.coverage.percent, decimals = 0))
                    add(cleanStr(R.string.report_target_low_high) to "${formatGlucose(uiState.targets.lowMgDl)}–${formatGlucose(uiState.targets.highMgDl)}")
                    add(cleanStr(R.string.report_generated_at, "").trim() to generatedShort)
                }
            }.take(4)

            val rightRowStep = 21f
            val rightStartY = topY + 14f
            canvas.drawLine(rightColLeft - 16f, topY - 4f, rightColLeft - 16f, topY + max(86f, rightRows.size * rightRowStep + 4f), vRulePaint)

            val keyPaint = paint(typefaces.bodyMedium, 12.5f, palette.inkMuted)
            val valPaint = paint(typefaces.bodyBold, 13f, palette.ink, Paint.Align.RIGHT)
            rightRows.forEachIndexed { idx, (k, v) ->
                val ry = rightStartY + idx * rightRowStep
                canvas.drawText(fitSingleLine(k, 140f, keyPaint), rightColLeft, ry, keyPaint)
                canvas.drawText(fitSingleLine(v, rightColW - 144f, valPaint), contentRight, ry, valPaint)
            }

            val bottomY = topY + max(96f, rightRows.size * rightRowStep + 14f)
            canvas.drawLine(contentLeft, bottomY, contentRight, bottomY, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 1.2f; color = palette.ruleStrong
            })
            return bottomY + 18f
        }

        private fun drawRunningHeader(canvas: Canvas, sectionTitle: String, pageNum: Int): Float {
            val topRule = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.accent }
            canvas.drawRect(contentLeft, marginTop, contentRight, marginTop + 2.5f, topRule)

            val yText = marginTop + 26f
            val titlePaint = paint(typefaces.headingBold, 18f, palette.ink)
            val rightMeta = "${cleanStr(R.string.report_generated_at, generatedShort)}  ·  ${cleanStr(R.string.report_page_of, pageNum, pageCount)}"
            val rightPaint = paint(typefaces.bodyRegular, 12.5f, palette.inkMuted, Paint.Align.RIGHT)
            val rightW = rightPaint.measureText(rightMeta)
            canvas.drawText(rightMeta, contentRight, yText, rightPaint)

            val leftSuffix = buildString {
                append("  ·  ")
                append(windowSpanText)
                if (!patientInfo?.name.isNullOrBlank()) {
                    append("  ·  ")
                    append(patientInfo!!.name)
                }
            }
            val maxLeftW = contentWidth - rightW - 24f
            val titleW = titlePaint.measureText(sectionTitle)
            canvas.drawText(fitSingleLine(sectionTitle, maxLeftW, titlePaint), contentLeft, yText, titlePaint)
            if (titleW + 12f < maxLeftW) {
                val subPaint = paint(typefaces.bodyRegular, 12.5f, palette.inkMuted)
                canvas.drawText(
                    fitSingleLine(leftSuffix, maxLeftW - titleW, subPaint),
                    contentLeft + titleW,
                    yText,
                    subPaint
                )
            }

            val lineY = marginTop + 38f
            canvas.drawLine(contentLeft, lineY, contentRight, lineY, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 1f; color = palette.ruleStrong
            })
            return lineY + 18f
        }

        private fun drawSectionHeading(
            canvas: Canvas,
            title: String,
            left: Float,
            right: Float,
            topY: Float,
            rightNote: String? = null
        ): Float {
            val titlePaint = paint(typefaces.headingBold, 15.5f, palette.ink)
            val notePaint = paint(typefaces.bodyRegular, 12f, palette.inkMuted, Paint.Align.RIGHT)
            val noteW = if (rightNote != null) notePaint.measureText(rightNote) + 12f else 0f
            canvas.drawText(fitSingleLine(title, right - left - noteW, titlePaint), left, topY + 14f, titlePaint)
            if (!rightNote.isNullOrBlank()) {
                canvas.drawText(rightNote, right, topY + 13f, notePaint)
            }
            val ruleY = topY + 22f
            canvas.drawLine(left, ruleY, right, ruleY, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 1f; color = palette.rule
            })
            return ruleY + 10f
        }

        private fun drawFooter(canvas: Canvas, pageNum: Int) {
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 0.8f; color = palette.ruleStrong
            }
            canvas.drawLine(contentLeft, footerTopY, contentRight, footerTopY, rulePaint)
            val leftText = "${cleanStr(R.string.app_name)} · ${cleanStr(R.string.report_page1_title)} · ${cleanStr(R.string.report_target_low_high)} ${formatGlucose(uiState.targets.lowMgDl)}–${formatGlucose(uiState.targets.highMgDl, true)}"
            val footerPaint = paint(typefaces.bodyRegular, 11.5f, palette.inkMuted)
            val pageText = cleanStr(R.string.report_page_of, pageNum, pageCount)
            val pagePaint = paint(typefaces.bodyMedium, 11.5f, palette.inkSecondary, Paint.Align.RIGHT)
            val pageW = pagePaint.measureText(pageText)
            canvas.drawText(fitSingleLine(leftText, contentWidth - pageW - 20f, footerPaint), contentLeft, footerTopY + 19f, footerPaint)
            canvas.drawText(pageText, contentRight, footerTopY + 19f, pagePaint)
        }

        // ----------------------------------------------- PAGE 1: AGP SUMMARY

        private fun renderAgpSummaryPage(canvas: Canvas, pageNum: Int) {
            var y = drawPage1Masthead(canvas)

            // Top Two-Column Clinical Dashboard (Metrics on Left, Time in Ranges on Right)
            val colGap = 28f
            val leftColW = contentWidth * 0.50f
            val rightColLeft = contentLeft + leftColW + colGap
            val dashboardHeight = if (options.pageSize == PageSize.LETTER) 292f else 336f

            // Left column: Glucose Metrics & Sensor Activity
            val leftBodyTop = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_glucose_metrics_heading),
                contentLeft,
                contentLeft + leftColW,
                y,
                rightNote = summary.comparison?.let { cleanStr(R.string.report_vs_prior, reportWindowDays) }
            )
            drawExecutiveMetricsTable(
                canvas = canvas,
                bounds = RectF(contentLeft, leftBodyTop, contentLeft + leftColW, y + dashboardHeight)
            )

            // Right column: IDC Time in Ranges
            val rightBodyTop = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_tir_distribution),
                rightColLeft,
                contentRight,
                y,
                rightNote = if (StatsReportCharts.matchesClinicalTargetBand(uiState.targets)) {
                    cleanStr(R.string.report_tir_target)
                } else {
                    null
                }
            )
            StatsReportCharts.drawTirDistributionBlock(
                canvas = canvas,
                locale = displayLocale,
                bounds = RectF(rightColLeft, rightBodyTop, contentRight, y + dashboardHeight),
                tir = summary.tir,
                targets = uiState.targets,
                palette = palette,
                typefaces = typefaces,
                formatGlucose = { formatGlucose(it, withUnit = false) },
                formatPercent = { formatPercent(it, decimals = 1) },
                formatDailyDuration = ::formatDailyDuration,
                bandLabels = listOf(
                    cleanStr(R.string.very_high),
                    cleanStr(R.string.high),
                    cleanStr(R.string.in_range),
                    cleanStr(R.string.low),
                    cleanStr(R.string.very_low)
                ),
                goalMetText = cleanStr(R.string.report_goal_met),
                belowGoalText = cleanStr(R.string.report_below_goal),
                belowSummaryText = cleanStr(R.string.report_below_duration, formatDailyDuration(summary.tir.belowRangePercent)),
                aboveSummaryText = cleanStr(R.string.report_above_duration, formatDailyDuration(summary.tir.aboveRangePercent))
            )

            y += dashboardHeight + 24f

            // Compute remaining space cleanly so AGP + 24h Exposure + Bottom notes fill both A4 and Letter cleanly!
            val showInlineInsights = !options.includePatternsAndRisk && options.includeInsights && summary.insights.isNotEmpty()
            val bottomBlockHeight = if (showInlineInsights) 120f else 34f
            val exposureBlockHeight = if (options.pageSize == PageSize.LETTER) 124f else 156f
            val agpSectionHeadingH = 34f
            val exposureHeadingH = 34f
            val agpChartHeight = (contentBottomLimit - y - agpSectionHeadingH - exposureHeadingH - exposureBlockHeight - bottomBlockHeight - 36f)
                .coerceIn(360f, 760f)

            // Middle Hero: 24-Hour Ambulatory Glucose Profile
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_agp_section_title),
                contentLeft,
                contentRight,
                y,
                rightNote = unitLabel
            )
            StatsReportCharts.drawAgp24hChart(
                canvas = canvas,
                bounds = RectF(contentLeft, y, contentRight, y + agpChartHeight),
                bins = summary.agpByHour,
                targets = uiState.targets,
                isMmol = isMmol,
                palette = palette,
                typefaces = typefaces,
                formatGlucose = { formatGlucose(it, withUnit = false) },
                dayPartLabels = listOf(
                    cleanStr(R.string.daypart_night),
                    cleanStr(R.string.daypart_morning),
                    cleanStr(R.string.daypart_afternoon),
                    cleanStr(R.string.daypart_evening)
                ),
                legendTarget = cleanStr(R.string.gmi_target),
                legendOuter = cleanStr(R.string.report_p10_p90),
                legendIqr = cleanStr(R.string.report_iqr_short),
                legendMedian = cleanStr(R.string.median),
                emptyText = cleanStr(R.string.report_not_enough_agp)
            )
            y += agpChartHeight + 18f

            // 24-Hour Exposure Ribbon directly aligned with AGP clock axis!
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_hourly_exposure_title),
                contentLeft,
                contentRight,
                y
            )
            StatsReportCharts.drawHourlyExposureRibbonChart(
                canvas = canvas,
                locale = displayLocale,
                bounds = RectF(contentLeft, y, contentRight, y + exposureBlockHeight),
                hourlyStats = summary.hourlyStats,
                palette = palette,
                typefaces = typefaces
            )
            y += exposureBlockHeight + 12f

            // Bottom strip: Inline insights for 1-Page AGP preset, plus crisp consensus reference line
            if (showInlineInsights) {
                val insightBoxRect = RectF(contentLeft, y, contentRight, min(contentBottomLimit - 22f, y + 88f))
                drawCompactInsightsStrip(canvas, insightBoxRect, summary.insights.take(2))
                y = insightBoxRect.bottom + 8f
            }

            val refPaint = paint(typefaces.bodyRegular, 11.5f, palette.inkMuted)
            val refText = cleanStr(R.string.report_agp_consensus_body)
            val refLines = wrapTextLines(refText, contentWidth, refPaint, maxLines = 2)
            var refY = min(y + 14f, contentBottomLimit - (refLines.size - 1) * 15f)
            refLines.forEach { line ->
                canvas.drawText(line, contentLeft, refY, refPaint)
                refY += 15f
            }
        }

        private fun drawExecutiveMetricsTable(canvas: Canvas, bounds: RectF) {
            data class MetricRow(
                val label: String,
                val sublabel: String,
                val value: String,
                val delta: String? = null,
                val toneColor: Int? = null
            )

            val comp = summary.comparison
            val (tightLow, tightHigh) = StatsAnalytics.tightRangeBounds(uiState.targets)
            val gmiStatusColor = when {
                palette.isMonochrome -> null
                summary.gmiPercent <= GmiBand.TARGET_PERCENT -> palette.positive
                summary.gmiPercent < GmiBand.WELL_ABOVE_TARGET_PERCENT -> palette.attention
                else -> palette.caution
            }
            val cvStatusColor = when {
                palette.isMonochrome -> null
                summary.cvPercent <= 36f -> palette.positive
                else -> palette.attention
            }

            val rows = listOf(
                MetricRow(
                    label = cleanStr(R.string.average_glucose),
                    sublabel = "${cleanStr(R.string.median)} ${formatGlucose(summary.medianMgDl, true)}",
                    value = formatGlucose(summary.avgMgDl, true),
                    delta = comp?.let { formatDeltaGlucose(it.averageDelta) }
                ),
                MetricRow(
                    label = cleanStr(R.string.a1c_gmi_label),
                    sublabel = "${cleanStr(R.string.report_estimated_a1c)} · < ${formatPercent(GmiBand.TARGET_PERCENT, 1)}",
                    value = formatPercent(summary.gmiPercent, 1),
                    toneColor = gmiStatusColor
                ),
                MetricRow(
                    label = "${cleanStr(R.string.variability)} (${cleanStr(R.string.cv)})",
                    sublabel = "${cleanStr(R.string.std_dev_short)} ${formatGlucose(summary.stdDevMgDl, true)} · ≤ ${formatPercent(36f, 0)}",
                    value = formatPercent(summary.cvPercent, 1),
                    delta = comp?.let { (if (it.cvDelta >= 0f) "+" else "") + formatPercent(it.cvDelta, 1) },
                    toneColor = cvStatusColor
                ),
                MetricRow(
                    label = cleanStr(R.string.stats_tight_range),
                    sublabel = "${formatGlucose(tightLow)}–${formatGlucose(tightHigh, true)}",
                    value = formatPercent(summary.tightRangePercent, 1)
                ),
                MetricRow(
                    label = cleanStr(R.string.gri_title),
                    sublabel = cleanStr(summary.gri.zone.labelResId),
                    value = summary.gri.value.roundToInt().toString(),
                    delta = comp?.let { String.format(displayLocale, "%+.0f", it.griDelta) }
                ),
                MetricRow(
                    label = cleanStr(R.string.report_data_density),
                    sublabel = cleanStr(
                        R.string.report_sensor_active_detail,
                        summary.coverage.daysWithData,
                        reportWindowDays,
                        cadenceMinutes
                    ),
                    value = formatPercent(summary.coverage.percent, 0)
                )
            )

            val rowH = (bounds.height() / rows.size.toFloat()).coerceIn(36f, 48f)
            val labelPaint = paint(typefaces.bodyBold, 14.5f, palette.ink)
            val subPaint = paint(typefaces.bodyRegular, 12.2f, palette.inkMuted)
            val valPaint = paint(typefaces.bodyBold, 18f, palette.ink, Paint.Align.RIGHT)
            val deltaPaint = paint(typefaces.bodyMedium, 11.5f, palette.inkSecondary, Paint.Align.RIGHT)
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 0.8f; color = palette.rule
            }

            rows.forEachIndexed { idx, row ->
                val rowTop = bounds.top + idx * rowH
                val cy = rowTop + rowH * 0.5f
                if (idx > 0) {
                    canvas.drawLine(bounds.left, rowTop, bounds.right, rowTop, rulePaint)
                }

                // Subtle vertical status pip if clinical tone applies
                var textLeft = bounds.left
                if (row.toneColor != null) {
                    val pip = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = row.toneColor }
                    canvas.drawRoundRect(RectF(bounds.left, rowTop + 9f, bounds.left + 3.5f, rowTop + rowH - 9f), 2f, 2f, pip)
                    textLeft = bounds.left + 11f
                }

                val valueW = valPaint.measureText(row.value)
                val maxLabelW = (bounds.right - textLeft - valueW - 22f).coerceAtLeast(120f)
                canvas.drawText(fitSingleLine(row.label, maxLabelW, labelPaint), textLeft, cy - 2.5f, labelPaint)
                canvas.drawText(fitSingleLine(row.sublabel, maxLabelW, subPaint), textLeft, cy + 13.5f, subPaint)

                if (row.delta != null) {
                    canvas.drawText(row.value, bounds.right, cy + 1f, valPaint)
                    canvas.drawText(row.delta, bounds.right, cy + 15.5f, deltaPaint)
                } else {
                    canvas.drawText(row.value, bounds.right, cy + 6f, valPaint)
                }
            }
        }

        private fun drawCompactInsightsStrip(canvas: Canvas, bounds: RectF, insights: List<StatsInsight>) {
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.9f; color = palette.rule }
            canvas.drawRoundRect(bounds, 5f, 5f, bg)
            canvas.drawRoundRect(bounds, 5f, 5f, border)

            val padX = 14f
            val colW = if (insights.size > 1) (bounds.width() - padX * 3f) * 0.5f else bounds.width() - padX * 2f
            val titlePaint = paint(typefaces.bodyBold, 13f, palette.ink)
            val bodyPaint = paint(typefaces.bodyRegular, 12f, palette.inkSecondary)

            insights.forEachIndexed { idx, insight ->
                val x = bounds.left + padX + idx * (colW + padX)
                val tone = insightColor(insight.severity)
                canvas.drawRoundRect(
                    RectF(x, bounds.top + 11f, x + 3.5f, bounds.bottom - 11f),
                    2f,
                    2f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = tone }
                )
                val textLeft = x + 11f
                val maxW = colW - 12f
                canvas.drawText(fitSingleLine(insight.title, maxW, titlePaint), textLeft, bounds.top + 24f, titlePaint)
                val lines = wrapTextLines(insight.message, maxW, bodyPaint, maxLines = 2)
                var ly = bounds.top + 42f
                lines.forEach { line ->
                    canvas.drawText(line, textLeft, ly, bodyPaint)
                    ly += 16f
                }
            }
        }

        // ----------------------------------------- PAGE 2: PATTERNS & RISK

        private fun renderPatternsAndRiskPage(canvas: Canvas, pageNum: Int) {
            var y = drawRunningHeader(canvas, cleanStr(R.string.report_page2_title), pageNum)

            // 1) Daily Mean Glucose & Min-Max Range + Aligned Daily TIR Strip
            val trendHeight = if (options.pageSize == PageSize.LETTER) 284f else 356f
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_daily_average_trend),
                contentLeft,
                contentRight,
                y,
                rightNote = "${cleanStr(R.string.report_min_max_short)} · $unitLabel"
            )
            StatsReportCharts.drawDailyTrendCompositeChart(
                canvas = canvas,
                locale = displayLocale,
                bounds = RectF(contentLeft, y, contentRight, y + trendHeight),
                days = summary.days,
                targets = uiState.targets,
                isMmol = isMmol,
                palette = palette,
                typefaces = typefaces,
                formatGlucose = { formatGlucose(it, withUnit = false) },
                tirStripLabel = cleanStr(R.string.tir),
                emptyText = cleanStr(R.string.report_not_enough_daily_trend)
            )
            y += trendHeight + 22f

            // 2) Two-Column Patterns: Time of Day & Day of Week
            val colGap = 28f
            val halfW = (contentWidth - colGap) * 0.5f
            val rightLeft = contentLeft + halfW + colGap
            val patternsHeight = if (options.pageSize == PageSize.LETTER) 232f else 274f

            val dayPartBodyTop = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_day_parts_heading),
                contentLeft,
                contentLeft + halfW,
                y,
                rightNote = "${cleanStr(R.string.tir)} · ${cleanStr(R.string.average_glucose)}"
            )
            val dayPartItems = summary.dayParts.map { dp ->
                HorizontalTirRowItem(
                    label = cleanStr(dp.part.labelResId),
                    averageText = formatGlucose(dp.averageMgDl, false),
                    tir = dp.tir,
                    sampleCount = dp.readingCount
                )
            }
            StatsReportCharts.drawHorizontalTirRows(
                canvas = canvas,
                bounds = RectF(contentLeft, dayPartBodyTop + 4f, contentLeft + halfW, y + patternsHeight),
                items = dayPartItems,
                palette = palette,
                typefaces = typefaces,
                formatPercent = { formatPercent(it, 0) }
            )

            val weekdayBodyTop = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_weekdays_heading),
                rightLeft,
                contentRight,
                y,
                rightNote = "${cleanStr(R.string.tir)} · ${cleanStr(R.string.average_glucose)}"
            )
            val weekdayItems = summary.weekdays.map { wd ->
                HorizontalTirRowItem(
                    label = wd.dayOfWeek.getDisplayName(TextStyle.SHORT, displayLocale),
                    averageText = formatGlucose(wd.averageMgDl, false),
                    tir = wd.tir,
                    sampleCount = wd.readingCount
                )
            }
            StatsReportCharts.drawHorizontalTirRows(
                canvas = canvas,
                bounds = RectF(rightLeft, weekdayBodyTop + 4f, contentRight, y + patternsHeight),
                items = weekdayItems,
                palette = palette,
                typefaces = typefaces,
                formatPercent = { formatPercent(it, 0) }
            )

            y += patternsHeight + 22f

            // 3) Two-Column Deep Analytics: Variability & Stability (Left) + Risk & Episodes (Right)
            val analyticsHeight = if (options.pageSize == PageSize.LETTER) 326f else 372f

            val leftMetricsTop = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_detailed_metrics),
                contentLeft,
                contentLeft + halfW,
                y
            )
            drawDetailedVariabilityTable(
                canvas = canvas,
                bounds = RectF(contentLeft, leftMetricsTop, contentLeft + halfW, y + analyticsHeight)
            )

            val rightRiskTop = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_risk_episodes_heading),
                rightLeft,
                contentRight,
                y
            )
            drawRiskAndEpisodesPanel(
                canvas = canvas,
                bounds = RectF(rightLeft, rightRiskTop, contentRight, y + analyticsHeight)
            )

            y += analyticsHeight + 22f

            // 4) Clinical Insights & Consensus Reference (cleanly bounded above footer)
            if (options.includeInsights && y + 70f < contentBottomLimit) {
                y = drawSectionHeading(
                    canvas,
                    cleanStr(R.string.report_clinical_insights),
                    contentLeft,
                    contentRight,
                    y
                )
                drawInsightsBlock(canvas, RectF(contentLeft, y, contentRight, contentBottomLimit))
            }
        }

        private fun drawDetailedVariabilityTable(canvas: Canvas, bounds: RectF) {
            val rows = listOf(
                "${cleanStr(R.string.median)} / ${cleanStr(R.string.iqr)}" to
                    "${formatGlucose(summary.medianMgDl)} (${formatGlucose(summary.p25MgDl)}–${formatGlucose(summary.p75MgDl)}) $unitLabel",
                cleanStr(R.string.report_std_deviation) to formatGlucose(summary.stdDevMgDl, true),
                cleanStr(R.string.stats_metric_mage) to if (summary.mageMgDl > 0f) formatGlucose(summary.mageMgDl, true) else "—",
                cleanStr(R.string.stats_metric_modd) to if (summary.moddMgDl > 0f) formatGlucose(summary.moddMgDl, true) else "—",
                cleanStr(R.string.stats_metric_dawn) to if (summary.dawnRiseMgDl != 0f) formatDeltaGlucose(summary.dawnRiseMgDl) + " $unitLabel" else "—",
                cleanStr(R.string.gvi) to String.format(displayLocale, "%.2f · %s %s", summary.gvi.value, cleanStr(R.string.stability), formatPercent(summary.gvi.stability, 0)),
                cleanStr(R.string.report_psg_baseline) to "${formatGlucose(summary.psg.baselineMgDl, true)} (${formatPercent(summary.psg.confidence, 0)})",
                cleanStr(R.string.report_min_max_glucose) to "${formatGlucose(summary.minMgDl)} – ${formatGlucose(summary.maxMgDl, true)}",
                cleanStr(R.string.stats_metric_streak) to "${summary.bestStreakDays} ${cleanStr(R.string.stats_metric_streak_meta)}",
                cleanStr(R.string.report_very_low_high) to "< ${formatGlucose(uiState.targets.veryLowMgDl)} / > ${formatGlucose(uiState.targets.veryHighMgDl, true)}"
            )

            val rowH = (bounds.height() / rows.size.toFloat()).coerceIn(24f, 32f)
            val labelPaint = paint(typefaces.bodyRegular, 13.5f, palette.inkSecondary)
            val valuePaint = paint(typefaces.bodyBold, 13.5f, palette.ink, Paint.Align.RIGHT)
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 0.7f; color = palette.rule
            }

            rows.forEachIndexed { idx, (label, value) ->
                val rowTop = bounds.top + idx * rowH
                if (idx > 0) canvas.drawLine(bounds.left, rowTop, bounds.right, rowTop, rulePaint)
                val valW = valuePaint.measureText(value)
                val textY = rowTop + rowH * 0.65f
                canvas.drawText(fitSingleLine(label, bounds.width() - valW - 14f, labelPaint), bounds.left, textY, labelPaint)
                canvas.drawText(value, bounds.right, textY, valuePaint)
            }
        }

        private fun drawRiskAndEpisodesPanel(canvas: Canvas, bounds: RectF) {
            var y = bounds.top

            // GRI header + gauge
            val griHeaderPaint = paint(typefaces.bodyBold, 15f, palette.ink)
            val griScoreText = "${cleanStr(R.string.gri_short)} ${summary.gri.value.roundToInt()} · ${cleanStr(summary.gri.zone.labelResId)}"
            canvas.drawText(griScoreText, bounds.left, y + 14f, griHeaderPaint)
            y += 22f

            val gaugeH = 74f
            StatsReportCharts.drawGriGauge(
                canvas = canvas,
                bounds = RectF(bounds.left, y, bounds.right, y + gaugeH),
                gri = summary.gri,
                palette = palette,
                typefaces = typefaces,
                lowLabel = cleanStr(R.string.gri_from_lows, String.format(displayLocale, "%.0f", summary.gri.hypoComponent)),
                highLabel = cleanStr(R.string.gri_from_highs, String.format(displayLocale, "%.0f", summary.gri.hyperComponent))
            )
            y += gaugeH + 14f

            // LBGI / HBGI side-by-side chips
            val riskBoxGap = 12f
            val riskBoxW = (bounds.width() - riskBoxGap) * 0.5f
            val riskBoxH = 54f
            drawRiskIndexBox(
                canvas = canvas,
                rect = RectF(bounds.left, y, bounds.left + riskBoxW, y + riskBoxH),
                label = cleanStr(R.string.lbgi),
                value = String.format(displayLocale, "%.2f", summary.risk.lbgi),
                rating = lbgiRating(summary.risk.lbgi)
            )
            drawRiskIndexBox(
                canvas = canvas,
                rect = RectF(bounds.left + riskBoxW + riskBoxGap, y, bounds.right, y + riskBoxH),
                label = cleanStr(R.string.hbgi),
                value = String.format(displayLocale, "%.2f", summary.risk.hbgi),
                rating = hbgiRating(summary.risk.hbgi)
            )
            y += riskBoxH + 16f

            // Discrete Episodes (≥15 min) compact summary
            val epTitlePaint = paint(typefaces.bodyBold, 13.5f, palette.ink)
            val epSubPaint = paint(typefaces.bodyRegular, 11.5f, palette.inkMuted, Paint.Align.RIGHT)
            canvas.drawText(cleanStr(R.string.episodes_title), bounds.left, y + 13f, epTitlePaint)
            canvas.drawText(cleanStr(R.string.episodes_subtitle), bounds.right, y + 12f, epSubPaint)
            y += 20f

            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 0.8f; color = palette.rule
            }
            canvas.drawLine(bounds.left, y, bounds.right, y, rulePaint)
            y += 10f

            drawEpisodeSummaryRow(canvas, bounds.left, bounds.right, y, cleanStr(R.string.episodes_lows), summary.lowEpisodes, palette.tirVeryLow)
            y += 48f
            canvas.drawLine(bounds.left, y - 6f, bounds.right, y - 6f, rulePaint)
            drawEpisodeSummaryRow(canvas, bounds.left, bounds.right, y + 2f, cleanStr(R.string.episodes_highs), summary.highEpisodes, palette.tirHigh)
        }

        private fun drawRiskIndexBox(canvas: Canvas, rect: RectF, label: String, value: String, rating: String) {
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f; color = palette.rule }
            canvas.drawRoundRect(rect, 5f, 5f, bg)
            canvas.drawRoundRect(rect, 5f, 5f, border)

            canvas.drawText(label, rect.left + 12f, rect.top + 20f, paint(typefaces.bodyMedium, 12.5f, palette.inkMuted))
            canvas.drawText(rating, rect.left + 12f, rect.top + 39f, paint(typefaces.bodyRegular, 12f, palette.inkSecondary))
            canvas.drawText(value, rect.right - 12f, rect.top + 36f, paint(typefaces.bodyBold, 21f, palette.ink, Paint.Align.RIGHT))
        }

        private fun lbgiRating(lbgi: Float): String = when {
            lbgi < 2.5f -> cleanStr(R.string.report_risk_low)
            lbgi <= 5.0f -> cleanStr(R.string.report_risk_moderate)
            else -> cleanStr(R.string.report_risk_high)
        }

        private fun hbgiRating(hbgi: Float): String = when {
            hbgi < 4.5f -> cleanStr(R.string.report_risk_low)
            hbgi <= 9.0f -> cleanStr(R.string.report_risk_moderate)
            else -> cleanStr(R.string.report_risk_high)
        }

        private fun drawEpisodeSummaryRow(
            canvas: Canvas,
            left: Float,
            right: Float,
            top: Float,
            kindLabel: String,
            ep: EpisodeSummary,
            accent: Int
        ) {
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = accent }
            canvas.drawCircle(left + 5f, top + 9f, 4.5f, dot)

            val kindPaint = paint(typefaces.bodyBold, 14f, palette.ink)
            val detailPaint = paint(typefaces.bodyRegular, 12f, palette.inkSecondary)
            val countPaint = paint(typefaces.bodyBold, 14.5f, palette.ink, Paint.Align.RIGHT)

            canvas.drawText(kindLabel, left + 16f, top + 14f, kindPaint)

            if (ep.count == 0) {
                canvas.drawText(cleanStr(R.string.episodes_none), right, top + 14f, paint(typefaces.bodyRegular, 13f, palette.inkMuted, Paint.Align.RIGHT))
                return
            }

            val perDayStr = String.format(displayLocale, "%.1f", ep.perDay)
            val countHeadline = "${ep.count} (${cleanStr(R.string.report_avg_per_day, perDayStr)})" +
                if (ep.severeCount > 0) " · ${cleanStr(R.string.episodes_severe_count, ep.severeCount)}" else ""
            canvas.drawText(countHeadline, right, top + 14f, countPaint)

            val peakStart = String.format(Locale.US, "%02d:00", ep.busiestBlockStartHour)
            val peakEnd = String.format(Locale.US, "%02d:00", (ep.busiestBlockStartHour + 4) % 24)
            val meta = "${cleanStr(R.string.episodes_typical)} ${formatMinutes(ep.medianDurationMinutes)}  ·  " +
                "${cleanStr(R.string.episodes_longest)} ${formatMinutes(ep.longestDurationMinutes)}  ·  " +
                "${cleanStr(R.string.episodes_total)} ${formatMinutes(ep.totalMinutes)}  ·  " +
                cleanStr(R.string.episodes_peak_window, peakStart, peakEnd)
            canvas.drawText(fitSingleLine(meta, right - left - 16f, detailPaint), left + 16f, top + 33f, detailPaint)
        }

        private fun drawInsightsBlock(canvas: Canvas, bounds: RectF) {
            val insights = summary.insights.ifEmpty {
                listOf(
                    StatsInsight(
                        cleanStr(R.string.report_no_generated_insights_title),
                        cleanStr(R.string.report_no_generated_insights_message),
                        InsightSeverity.POSITIVE
                    )
                )
            }

            // Render in a clean 2-column grid when >= 2 insights, single column otherwise
            val colGap = 24f
            val twoCols = insights.size >= 2
            val colW = if (twoCols) (bounds.width() - colGap) * 0.5f else bounds.width()
            val titlePaint = paint(typefaces.bodyBold, 13.5f, palette.ink)
            val bodyPaint = paint(typefaces.bodyRegular, 12.2f, palette.inkSecondary)

            var y = bounds.top
            val pairs = if (twoCols) insights.chunked(2) else insights.map { listOf(it) }
            for (row in pairs) {
                val measuredLines = row.map { wrapTextLines(it.message, colW - 14f, bodyPaint, maxLines = 3) }
                val maxLines = measuredLines.maxOfOrNull { it.size } ?: 1
                val rowH = 22f + maxLines * 16.5f + 12f
                if (y + rowH > bounds.bottom) break

                row.forEachIndexed { colIdx, insight ->
                    val x = bounds.left + colIdx * (colW + colGap)
                    val tone = insightColor(insight.severity)
                    canvas.drawRoundRect(
                        RectF(x, y + 3f, x + 3.5f, y + rowH - 12f),
                        2f,
                        2f,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = tone }
                    )
                    canvas.drawText(fitSingleLine(insight.title, colW - 14f, titlePaint), x + 12f, y + 15f, titlePaint)
                    var ly = y + 33f
                    measuredLines[colIdx].forEach { line ->
                        canvas.drawText(line, x + 12f, ly, bodyPaint)
                        ly += 16.5f
                    }
                }
                y += rowH
            }
        }

        private fun insightColor(severity: InsightSeverity): Int = when (severity) {
            InsightSeverity.POSITIVE -> palette.positive
            InsightSeverity.ATTENTION -> palette.attention
            InsightSeverity.CAUTION -> palette.caution
        }

        // ----------------------------------- PAGE 3+: DAILY GLUCOSE PROFILES

        private fun renderDailyProfilesPage(canvas: Canvas, pageNum: Int, spec: ReportPageSpec.DailyProfiles) {
            var y = drawRunningHeader(canvas, cleanStr(R.string.report_page4_title), pageNum)

            val subtitleNote = if (spec.totalDaysWithData > spec.displayedDays) {
                cleanStr(R.string.report_showing_latest_days, spec.displayedDays, spec.totalDaysWithData)
            } else {
                cleanStr(R.string.report_page4_subtitle)
            }
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_daily_glucose_profiles),
                contentLeft,
                contentRight,
                y,
                rightNote = subtitleNote
            )

            val colGap = 16f
            val rowGap = 12f
            val colW = (contentWidth - colGap) * 0.5f
            val availableH = contentBottomLimit - y
            val rowH = ((availableH - rowGap * (spec.rowsPerPage - 1)) / spec.rowsPerPage.toFloat()).coerceIn(155f, 212f)

            spec.entries.forEachIndexed { idx, (date, readings) ->
                val row = idx / 2
                val col = idx % 2
                val left = contentLeft + col * (colW + colGap)
                val top = y + row * (rowH + rowGap)
                if (top + rowH > contentBottomLimit + 2f) return@forEachIndexed

                StatsReportCharts.drawDailyMiniProfileCard(
                    canvas = canvas,
                    bounds = RectF(left, top, left + colW, top + rowH),
                    dayLabel = date.format(dayHeaderFmt),
                    dayReadings = readings,
                    dayBreakdown = daysByDate[date],
                    targets = uiState.targets,
                    cadenceMillis = summary.coverage.cadenceMillis,
                    isMmol = isMmol,
                    palette = palette,
                    typefaces = typefaces,
                    formatGlucose = { formatGlucose(it, false) },
                    formatPercent = { formatPercent(it, 0) },
                    noReadingsText = cleanStr(R.string.report_no_readings_day)
                )
            }
        }

        // ------------------------------------------ APPENDIX: DATA TABLES

        private fun renderDataTablesLeadPage(canvas: Canvas, pageNum: Int, spec: ReportPageSpec.DataTablesLead) {
            var y = drawRunningHeader(canvas, cleanStr(R.string.report_page3_title), pageNum)

            // 1) Compact 2-Column (12+12) Hourly AGP Table
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_hourly_agp_table),
                contentLeft,
                contentRight,
                y,
                rightNote = unitLabel
            )
            y = drawCompactHourlyAgpTable(canvas, y) + 20f

            // 2) Clinical Threshold Exposure Table (gap-aware, >=15 min episodes)
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_hypo_hyper_events),
                contentLeft,
                contentRight,
                y,
                rightNote = unitLabel
            )
            y = drawThresholdExposureTable(canvas, y) + 20f

            // 3) Daily Outcomes Log (first page slice)
            if (spec.dailySlice.isNotEmpty() && y + 80f < contentBottomLimit) {
                y = drawSectionHeading(
                    canvas,
                    cleanStr(R.string.report_daily_outcomes_table),
                    contentLeft,
                    contentRight,
                    y,
                    rightNote = "${formatReportDays(spec.totalDays)} · $unitLabel"
                )
                drawDailyOutcomesTable(canvas, y, spec.dailySlice)
            }
        }

        private fun renderDailyLogContinuationPage(
            canvas: Canvas,
            pageNum: Int,
            spec: ReportPageSpec.DailyLogContinuation
        ) {
            var y = drawRunningHeader(canvas, cleanStr(R.string.report_daily_outcomes_table), pageNum)
            y = drawSectionHeading(
                canvas,
                cleanStr(R.string.report_daily_outcomes_table),
                contentLeft,
                contentRight,
                y,
                rightNote = "${formatReportDays(spec.totalDays)} · $unitLabel"
            )
            drawDailyOutcomesTable(canvas, y, spec.dailySlice)
        }

        private fun drawCompactHourlyAgpTable(canvas: Canvas, startY: Float): Float {
            val binsByHour = summary.agpByHour.associateBy { it.hour }
            val hourlyTirByHour = summary.hourlyStats.associateBy { it.hour }
            if (binsByHour.isEmpty()) {
                canvas.drawText(cleanStr(R.string.report_no_hourly_agp), contentLeft, startY + 18f, paint(typefaces.bodyRegular, 13.5f, palette.inkMuted))
                return startY + 34f
            }

            val colGap = 20f
            val halfW = (contentWidth - colGap) * 0.5f
            val headerH = 26f
            val rowH = 24f
            val headerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
            val altBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(120, Color.red(palette.surfaceSubtle), Color.green(palette.surfaceSubtle), Color.blue(palette.surfaceSubtle)) }
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.7f; color = palette.rule }
            val hdrPaintL = paint(typefaces.bodyBold, 11.5f, palette.inkSecondary, Paint.Align.LEFT)
            val hdrPaintR = paint(typefaces.bodyBold, 11.5f, palette.inkSecondary, Paint.Align.RIGHT)
            val cellL = paint(typefaces.bodyMedium, 12f, palette.ink, Paint.Align.LEFT)
            val cellR = paint(typefaces.bodyRegular, 12f, palette.inkSecondary, Paint.Align.RIGHT)
            val cellBoldR = paint(typefaces.bodyBold, 12f, palette.ink, Paint.Align.RIGHT)

            for (half in 0..1) {
                val left = contentLeft + half * (halfW + colGap)
                val right = left + halfW
                val xHour = left + 8f
                val xN = left + halfW * 0.25f
                val xMed = left + halfW * 0.40f
                val xIqr = left + halfW * 0.62f
                val xOuter = left + halfW * 0.84f
                val xTir = right - 8f

                // Header
                canvas.drawRoundRect(RectF(left, startY, right, startY + headerH), 4f, 4f, headerBg)
                val hy = startY + 17.5f
                canvas.drawText(cleanStr(R.string.report_hour), xHour, hy, hdrPaintL)
                canvas.drawText(cleanStr(R.string.report_samples), xN, hy, hdrPaintR)
                canvas.drawText(cleanStr(R.string.median), xMed, hy, hdrPaintR)
                canvas.drawText(cleanStr(R.string.report_iqr), xIqr, hy, hdrPaintR)
                canvas.drawText("P10–P90", xOuter, hy, hdrPaintR)
                canvas.drawText(cleanStr(R.string.tir), xTir, hy, hdrPaintR)

                for (i in 0 until 12) {
                    val hour = half * 12 + i
                    val ry = startY + headerH + i * rowH
                    if (i % 2 == 1) {
                        canvas.drawRect(left, ry, right, ry + rowH, altBg)
                    }
                    val bin = binsByHour[hour]
                    val hStat = hourlyTirByHour[hour]
                    val textY = ry + 16.5f
                    canvas.drawText(String.format(Locale.US, "%02d:00", hour), xHour, textY, cellL)
                    if (bin != null && bin.sampleCount > 0) {
                        val iqr = if (bin.p25MgDl != null && bin.p75MgDl != null) {
                            "${formatGlucose(bin.p25MgDl)}–${formatGlucose(bin.p75MgDl)}"
                        } else "—"
                        val outer = if (bin.p10MgDl != null && bin.p90MgDl != null) {
                            "${formatGlucose(bin.p10MgDl)}–${formatGlucose(bin.p90MgDl)}"
                        } else "—"
                        canvas.drawText(bin.sampleCount.toString(), xN, textY, cellR)
                        canvas.drawText(bin.medianMgDl?.let { formatGlucose(it) } ?: "—", xMed, textY, cellBoldR)
                        canvas.drawText(iqr, xIqr, textY, cellR)
                        canvas.drawText(outer, xOuter, textY, cellR)
                        canvas.drawText(hStat?.takeIf { it.sampleCount > 0 }?.let { formatPercent(it.tir.inRangePercent, 0) } ?: "—", xTir, textY, cellBoldR)
                    } else {
                        canvas.drawText("0", xN, textY, cellR)
                        canvas.drawText("—", xMed, textY, cellR)
                        canvas.drawText("—", xIqr, textY, cellR)
                        canvas.drawText("—", xOuter, textY, cellR)
                        canvas.drawText("—", xTir, textY, cellR)
                    }
                }
                canvas.drawLine(left, startY + headerH + 12 * rowH, right, startY + headerH + 12 * rowH, rulePaint)
            }
            return startY + headerH + 12 * rowH
        }

        private fun drawThresholdExposureTable(canvas: Canvas, startY: Float): Float {
            val windowDays = summary.coverage.windowDays.coerceAtLeast(1f)
            val rows = StatsReportCharts.computeThresholdExposures(
                readings = uiState.readings,
                targets = uiState.targets,
                cadenceMillis = summary.coverage.cadenceMillis,
                windowDays = windowDays,
                formatGlucose = { formatGlucose(it, true) }
            )
            if (rows.isEmpty()) return startY + 24f

            val headerH = 26f
            val rowH = 26f
            val headerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
            val altBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(120, Color.red(palette.surfaceSubtle), Color.green(palette.surfaceSubtle), Color.blue(palette.surfaceSubtle)) }
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.7f; color = palette.rule }

            val xThresh = contentLeft + 10f
            val xTotal = contentLeft + contentWidth * 0.42f
            val xEventsDay = contentLeft + contentWidth * 0.60f
            val xHoursDay = contentLeft + contentWidth * 0.79f
            val xAvgDur = contentRight - 10f

            canvas.drawRoundRect(RectF(contentLeft, startY, contentRight, startY + headerH), 4f, 4f, headerBg)
            val hdrL = paint(typefaces.bodyBold, 12f, palette.inkSecondary, Paint.Align.LEFT)
            val hdrR = paint(typefaces.bodyBold, 12f, palette.inkSecondary, Paint.Align.RIGHT)
            val hy = startY + 17.5f
            canvas.drawText(cleanStr(R.string.threshold), xThresh, hy, hdrL)
            canvas.drawText(cleanStr(R.string.episodes_title), xTotal, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_events_per_day), xEventsDay, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_hours_per_day), xHoursDay, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_avg_duration_h), xAvgDur, hy, hdrR)

            val valL = paint(typefaces.bodyBold, 12.5f, palette.ink, Paint.Align.LEFT)
            val valR = paint(typefaces.bodyRegular, 12.5f, palette.inkSecondary, Paint.Align.RIGHT)
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

            rows.forEachIndexed { idx, row ->
                val ry = startY + headerH + idx * rowH
                if (idx % 2 == 1) canvas.drawRect(contentLeft, ry, contentRight, ry + rowH, altBg)
                val ty = ry + 17.5f
                dotPaint.color = if (row.isLow) palette.tirVeryLow else palette.tirHigh
                canvas.drawCircle(xThresh + 4f, ry + rowH * 0.5f, 3.8f, dotPaint)
                canvas.drawText(row.thresholdLabel, xThresh + 14f, ty, valL)
                canvas.drawText(row.totalEpisodes.toString(), xTotal, ty, valR)
                canvas.drawText(String.format(displayLocale, "%.2f", row.eventsPerDay), xEventsDay, ty, valR)
                canvas.drawText(String.format(displayLocale, "%.2f", row.hoursPerDay), xHoursDay, ty, valR)
                val durText = if (row.totalEpisodes > 0) formatMinutes(row.avgDurationMinutes.roundToInt()) else "—"
                canvas.drawText(durText, xAvgDur, ty, valR)
            }
            val endY = startY + headerH + rows.size * rowH
            canvas.drawLine(contentLeft, endY, contentRight, endY, rulePaint)
            return endY
        }

        private fun drawDailyOutcomesTable(canvas: Canvas, startY: Float, rows: List<DayBreakdown>): Float {
            val headerH = 26f
            val rowH = 26f
            val headerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
            val altBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(120, Color.red(palette.surfaceSubtle), Color.green(palette.surfaceSubtle), Color.blue(palette.surfaceSubtle)) }
            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.7f; color = palette.rule }

            val xDate = contentLeft + 10f
            val xAvg = contentLeft + contentWidth * 0.25f
            val xMinMax = contentLeft + contentWidth * 0.42f
            val xBarLeft = contentLeft + contentWidth * 0.47f
            val xBarRight = contentLeft + contentWidth * 0.61f
            val xTir = contentLeft + contentWidth * 0.70f
            val xLow = contentLeft + contentWidth * 0.78f
            val xHigh = contentLeft + contentWidth * 0.86f
            val xActive = contentLeft + contentWidth * 0.93f
            val xReadings = contentRight - 8f

            canvas.drawRoundRect(RectF(contentLeft, startY, contentRight, startY + headerH), 4f, 4f, headerBg)
            val hdrL = paint(typefaces.bodyBold, 11.5f, palette.inkSecondary, Paint.Align.LEFT)
            val hdrR = paint(typefaces.bodyBold, 11.5f, palette.inkSecondary, Paint.Align.RIGHT)
            val hy = startY + 17.5f
            canvas.drawText(cleanStr(R.string.date), xDate, hy, hdrL)
            canvas.drawText(cleanStr(R.string.average_glucose), xAvg, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_min_max_short), xMinMax, hy, hdrR)
            canvas.drawText(cleanStr(R.string.tir), xTir, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_low_short), xLow, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_high_short), xHigh, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_active_pct), xActive, hy, hdrR)
            canvas.drawText(cleanStr(R.string.report_samples), xReadings, hy, hdrR)

            val cellL = paint(typefaces.bodyMedium, 12f, palette.ink, Paint.Align.LEFT)
            val cellR = paint(typefaces.bodyRegular, 12f, palette.inkSecondary, Paint.Align.RIGHT)
            val cellBoldR = paint(typefaces.bodyBold, 12f, palette.ink, Paint.Align.RIGHT)

            rows.forEachIndexed { idx, day ->
                val ry = startY + headerH + idx * rowH
                if (ry + rowH > contentBottomLimit + 2f) return@forEachIndexed
                if (idx % 2 == 1) canvas.drawRect(contentLeft, ry, contentRight, ry + rowH, altBg)
                val ty = ry + 17.5f
                canvas.drawText(day.date.format(isoDateFmt), xDate, ty, cellL)
                canvas.drawText(formatGlucose(day.averageMgDl, false), xAvg, ty, cellBoldR)
                canvas.drawText("${formatGlucose(day.minMgDl)}–${formatGlucose(day.maxMgDl)}", xMinMax, ty, cellR)
                StatsReportCharts.drawMiniInlineTirBar(
                    canvas,
                    RectF(xBarLeft, ry + 9f, xBarRight, ry + 17f),
                    day.tir,
                    palette
                )
                canvas.drawText(formatPercent(day.tir.inRangePercent, 1), xTir, ty, cellBoldR)
                canvas.drawText(formatPercent(day.tir.belowRangePercent, 1), xLow, ty, cellR)
                canvas.drawText(formatPercent(day.tir.aboveRangePercent, 1), xHigh, ty, cellR)
                canvas.drawText(formatPercent(day.coveragePercent, 0), xActive, ty, cellR)
                canvas.drawText(day.readingCount.toString(), xReadings, ty, cellR)
            }
            val endY = startY + headerH + rows.size * rowH
            canvas.drawLine(contentLeft, endY, contentRight, endY, rulePaint)
            return endY
        }
    }

    internal fun buildDocumentRenderer(
        context: Context,
        uiState: StatsUiState,
        reportDays: Int,
        patientInfo: PatientInfo? = null,
        options: ReportOptions = ReportOptions()
    ): ReportDocumentRenderer {
        val windowDays = reportDays.coerceAtLeast(1)
        val palette = resolvePalette(options.style)
        val typefaces = resolveTypefaces(context, options.style)
        val sanitizedPatient = patientInfo?.sanitized()?.takeIf { it.hasContent() }

        val pages = mutableListOf<ReportPageSpec>()
        // Page 1: Always Executive Clinical AGP Summary
        pages += ReportPageSpec.AgpSummary

        // Page 2: Patterns, Variability, Risk & Insights
        if (options.includePatternsAndRisk) {
            pages += ReportPageSpec.PatternsAndRisk
        }

        // Daily Glucose Profiles (paginated 2-column grid)
        if (options.includeDailyProfiles && uiState.readings.isNotEmpty()) {
            val zone = ZoneId.systemDefault()
            val allGrouped = uiState.readings
                .groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate() }
                .toSortedMap()
                .entries
                .map { it.key to it.value }
            val cap = options.maxDailyProfileDays.coerceIn(2, 28)
            val recent = allGrouped.takeLast(cap).reversed()
            val rowsPerPage = if (options.pageSize == PageSize.LETTER) 6 else 7
            val perPage = rowsPerPage * 2
            recent.chunked(perPage).forEach { chunk ->
                pages += ReportPageSpec.DailyProfiles(
                    entries = chunk,
                    totalDaysWithData = allGrouped.size,
                    displayedDays = recent.size,
                    rowsPerPage = rowsPerPage
                )
            }
        }

        // Appendix: Hourly AGP + Threshold Exposure + Auto-Paginated Daily Log
        if (options.includeDataTables) {
            val dailySorted = uiState.summary.days.sortedByDescending { it.date }
            val leadDailyCapacity = if (options.pageSize == PageSize.LETTER) 15 else 20
            val contDailyCapacity = if (options.pageSize == PageSize.LETTER) 50 else 54
            val firstSlice = dailySorted.take(leadDailyCapacity)
            pages += ReportPageSpec.DataTablesLead(
                dailySlice = firstSlice,
                totalDays = dailySorted.size
            )
            val remaining = dailySorted.drop(leadDailyCapacity)
            remaining.chunked(contDailyCapacity).forEach { chunk ->
                pages += ReportPageSpec.DailyLogContinuation(
                    dailySlice = chunk,
                    totalDays = dailySorted.size
                )
            }
        }

        return ReportDocumentRenderer(
            context = context,
            uiState = uiState,
            reportWindowDays = windowDays,
            patientInfo = sanitizedPatient,
            options = options,
            palette = palette,
            typefaces = typefaces,
            pages = pages
        )
    }
}
