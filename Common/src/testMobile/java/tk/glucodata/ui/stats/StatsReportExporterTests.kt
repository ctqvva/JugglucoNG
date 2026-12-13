package tk.glucodata.ui.stats

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.theme.AppTypography
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StatsReportExporterTests {

    @get:Rule
    val compose = createComposeRule()

    // --------------------------------------------------------- pure math tests

    @Test
    fun legacyVisualStylesMigrateCleanly() {
        assertEquals(StatsReportExporter.PdfVisualStyle.CLINICAL, StatsReportExporter.PdfVisualStyle.fromPref("current"))
        assertEquals(StatsReportExporter.PdfVisualStyle.CLINICAL, StatsReportExporter.PdfVisualStyle.fromPref("minimal_swiss"))
        assertEquals(StatsReportExporter.PdfVisualStyle.CLINICAL, StatsReportExporter.PdfVisualStyle.fromPref("premium_dark_ink"))
        assertEquals(StatsReportExporter.PdfVisualStyle.EDITORIAL, StatsReportExporter.PdfVisualStyle.fromPref("medical_journal"))
        assertEquals(StatsReportExporter.PdfVisualStyle.EDITORIAL, StatsReportExporter.PdfVisualStyle.fromPref("elegant_typography"))
        assertEquals(StatsReportExporter.PdfVisualStyle.MONOCHROME, StatsReportExporter.PdfVisualStyle.fromPref("monochrome"))
        assertEquals(StatsReportExporter.PdfVisualStyle.CLINICAL, StatsReportExporter.PdfVisualStyle.fromPref(null))
    }

    @Test
    fun niceAxisTicksStayRoundedAndEncloseTargets() {
        val targets = StatsTargets(lowMgDl = 70f, highMgDl = 180f, veryLowMgDl = 54f, veryHighMgDl = 250f)

        val mgScale = StatsReportCharts.computeNiceAxisTicks(52f, 238f, targets, isMmol = false)
        assertTrue(mgScale.minMgDl <= 52f)
        assertTrue(mgScale.maxMgDl >= 238f)
        assertTrue(mgScale.ticksMgDl.size >= 4)
        mgScale.ticksMgDl.forEach { tick ->
            assertEquals("mg/dL ticks should be round multiples", 0f, tick % 10f, 0.01f)
        }

        val mmolScale = StatsReportCharts.computeNiceAxisTicks(54f, 171f, targets, isMmol = true)
        assertTrue(mmolScale.minMgDl <= 54f)
        assertTrue(mmolScale.maxMgDl >= 180f)
        assertTrue(mmolScale.ticksMgDl.size >= 4)
    }

    @Test
    fun agpWrapSpansFull24HourClock() {
        val bins = (0..23).map { h ->
            AgpHourBin(
                hour = h,
                p10MgDl = 75f + h,
                p25MgDl = 95f + h,
                medianMgDl = 120f + h,
                p75MgDl = 150f + h,
                p90MgDl = 185f + h,
                sampleCount = 100
            )
        }
        val wrapped = StatsReportCharts.wrapAgpBinsTo24Hours(bins)
        assertEquals(25, wrapped.size)
        assertEquals(0f, wrapped.first().hour, 0.001f)
        assertEquals(24f, wrapped.last().hour, 0.001f)
        assertEquals((120f + 143f) * 0.5f, wrapped.last().median!!, 0.01f)
    }

    @Test
    fun agpWrapOmitsHour24WhenHour23MissingAndSplitsGaps() {
        val partialBins = listOf(0, 1, 2, 10, 11).map { h ->
            AgpHourBin(hour = h, medianMgDl = 110f, sampleCount = 12)
        }
        val wrapped = StatsReportCharts.wrapAgpBinsTo24Hours(partialBins)
        assertEquals(5, wrapped.size)
        assertEquals(11f, wrapped.last().hour, 0.001f)

        val runs = StatsReportCharts.splitContiguousAgpRuns(wrapped)
        assertEquals(2, runs.size)
        assertEquals(3, runs[0].size)
        assertEquals(2, runs[1].size)
    }

    @Test
    fun clinicalTargetGoalMatchingRespectsCustomTargets() {
        val standardMg = StatsTargets(lowMgDl = 70f, highMgDl = 180f, veryLowMgDl = 54f, veryHighMgDl = 250f)
        assertTrue(StatsReportCharts.matchesClinicalTargetBand(standardMg))
        assertTrue(StatsReportCharts.matchesClinicalVeryLow(standardMg))
        assertTrue(StatsReportCharts.matchesClinicalVeryHigh(standardMg))

        // Standard mmol/L rounded equivalents (3.0 / 3.9 / 10.0 / 13.9 mmol/L)
        val standardMmol = StatsTargets(
            lowMgDl = 3.9f * 18.0182f,
            highMgDl = 10.0f * 18.0182f,
            veryLowMgDl = 3.0f * 18.0182f,
            veryHighMgDl = 13.9f * 18.0182f
        )
        assertTrue(StatsReportCharts.matchesClinicalTargetBand(standardMmol))
        assertTrue(StatsReportCharts.matchesClinicalVeryLow(standardMmol))
        assertTrue(StatsReportCharts.matchesClinicalVeryHigh(standardMmol))

        val customUpper = StatsTargets(lowMgDl = 70f, highMgDl = 250f, veryLowMgDl = 54f, veryHighMgDl = 300f)
        assertTrue(StatsReportCharts.matchesClinicalLow(customUpper))
        assertFalse(StatsReportCharts.matchesClinicalHigh(customUpper))
        assertFalse(StatsReportCharts.matchesClinicalTargetBand(customUpper))
        assertFalse(StatsReportCharts.matchesClinicalVeryHigh(customUpper))
    }

    @Test
    fun sharedFilenameUsesTheRequestedPeriodRatherThanCalendarDatesTouched() {
        val dir = File(".")
        val end = 1_800_000_000_000L
        val window = StatsDateRange(end - 14L * 86_400_000L + 1L, end)
        assertTrue(window.daySpan >= 14)
        val shared = StatsReportExporter.createUniqueShareFile(dir, 14, end).name
        val saved = StatsReportExporter.suggestedFileName(14)
        assertTrue(shared, shared.startsWith("JugglucoNG_AGP_14d_"))
        assertTrue(saved, saved.startsWith("JugglucoNG_AGP_14d_"))
    }

    @Test
    fun exportPreparationFailureAndExporterFailureBothReleaseBusyState() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val preparationError = IllegalStateException("prepare")
        val preparationResult = runStatsExport<Unit>({ transitions.add(it) }) { throw preparationError }
        assertEquals(preparationError, preparationResult.exceptionOrNull())
        assertEquals(listOf(true, false), transitions)

        transitions.clear()
        val writeError = java.io.IOException("write")
        val writeResult = runStatsExport<Unit>({ transitions.add(it) }) { Result.failure(writeError) }
        assertEquals(writeError, writeResult.exceptionOrNull())
        assertEquals(listOf(true, false), transitions)

        transitions.clear()
        val success = runStatsExport({ transitions.add(it) }) { Result.success("PDF") }
        assertEquals("PDF", success.getOrThrow())
        assertEquals(listOf(true, false), transitions)
    }

    @Test
    fun exportCancellationPropagatesAndReleasesBusyState() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val cancellation = CancellationException("cancelled")
        try {
            runStatsExport<Unit>({ transitions.add(it) }) { Result.failure(cancellation) }
            throw AssertionError("Cancellation must propagate")
        } catch (error: CancellationException) {
            assertEquals(cancellation, error)
        }
        assertEquals(listOf(true, false), transitions)
    }

    @Test
    fun shareCacheCreatesUniqueFilesAndRetainsRecentExports() {
        val dir = kotlin.io.path.createTempDirectory("agp_share_test").toFile()
        try {
            val now = 1_800_000_000_000L
            val first = StatsReportExporter.createUniqueShareFile(dir, 14, now).apply { writeText("a") }
            val second = StatsReportExporter.createUniqueShareFile(dir, 14, now).apply { writeText("b") }
            val stale = File(dir, "JugglucoNG_AGP_14d_2025-01-01_000000_old000.pdf").apply {
                writeText("old")
                setLastModified(now - 48L * 60 * 60 * 1000L)
            }
            first.setLastModified(now - 60_000L)
            second.setLastModified(now)

            assertFalse("Each share should get a distinct file path", first.name == second.name)
            StatsReportExporter.pruneStaleShareFiles(dir, keepFile = second, nowMillis = now)
            assertTrue("Recent prior share should remain readable", first.exists())
            assertTrue("Current share should exist", second.exists())
            assertFalse("Stale share older than 24h should be pruned", stale.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun gp(ts: Long, value: Float) = GlucosePoint(value = value, time = "", timestamp = ts)

    @Test
    fun splitReadingsByGapsBreaksAcrossSensorOutages() {
        val t0 = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        val readings = listOf(
            gp(t0, 110f),
            gp(t0 + 5 * 60_000L, 112f),
            gp(t0 + 10 * 60_000L, 115f),
            // 3-hour outage
            gp(t0 + 190 * 60_000L, 95f),
            gp(t0 + 195 * 60_000L, 92f)
        )
        val segments = StatsReportCharts.splitReadingsByGaps(readings, maxGapMillis = 25 * 60_000L)
        assertEquals(2, segments.size)
        assertEquals(3, segments[0].size)
        assertEquals(2, segments[1].size)
    }

    @Test
    fun exposureMetricsDoNotBridgeSensorGaps() {
        val t0 = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        // Two brief 20-minute lows separated by a 4-day sensor gap (must NOT count as one 96-hour episode!)
        val dayMs = 24L * 60 * 60_000L
        val readings = listOf(
            gp(t0, 62f),
            gp(t0 + 5 * 60_000L, 60f),
            gp(t0 + 10 * 60_000L, 58f),
            gp(t0 + 15 * 60_000L, 63f),
            // 4-day outage
            gp(t0 + 4 * dayMs, 61f),
            gp(t0 + 4 * dayMs + 5 * 60_000L, 59f),
            gp(t0 + 4 * dayMs + 10 * 60_000L, 60f),
            gp(t0 + 4 * dayMs + 15 * 60_000L, 64f)
        )
        val targets = StatsTargets()
        val rows = StatsReportCharts.computeThresholdExposures(
            readings = readings,
            targets = targets,
            cadenceMillis = 5 * 60_000L,
            windowDays = 2f,
            formatGlucose = { "${it.roundToInt()} mg/dL" }
        )
        val below70 = rows.first { it.isLow && it.thresholdMgDl == 70f }
        assertEquals(2, below70.totalEpisodes)
        assertTrue("Avg duration should be ~20 min, not bridged across 4 days: ${below70.avgDurationMinutes}", below70.avgDurationMinutes in 18f..25f)
        assertTrue("Hours per day should be < 1h/day, got ${below70.hoursPerDay}", below70.hoursPerDay < 1f)
    }

    @Test
    fun exposureEventsPerDayMatchesEpisodeSummaryWindowDenominator() {
        val dayMs = 24L * 60 * 60_000L
        // 14-day rolling window ending at noon spans 15 calendar dates
        val endMs = Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
        val startMs = endMs - 14L * dayMs + 1L
        val range = StatsDateRange(startMillis = startMs, endMillis = endMs)
        val targets = StatsTargets()
        val readings = mutableListOf<GlucosePoint>()
        var ts = startMs + 5 * 60_000L
        while (ts <= endMs) {
            val offsetMin = ((ts - startMs) / 60_000L) % (24L * 60L)
            // Inject one 25-minute low episode per 24h cycle
            val value = if (offsetMin in 60L..80L) 62f else 118f
            readings += gp(ts, value)
            ts += 5 * 60_000L
        }

        val coverage = StatsAnalytics.sensorCoverage(readings, range)
        assertTrue("Rolling 14d window ending at noon should span 15 calendar dates", coverage.daysWithData >= 15)
        val episodes = StatsAnalytics.detectEpisodes(readings, targets)
        val windowDays = coverage.windowDays.coerceAtLeast(1f)
        val lowSummary = StatsAnalytics.summarizeEpisodes(episodes, EpisodeKind.LOW, windowDays)
        val rows = StatsReportCharts.computeThresholdExposures(
            readings = readings,
            targets = targets,
            cadenceMillis = coverage.cadenceMillis,
            windowDays = windowDays,
            formatGlucose = { "${it.roundToInt()} mg/dL" }
        )
        val below70 = rows.first { it.isLow && it.thresholdMgDl == targets.lowMgDl }
        assertEquals(lowSummary.count, below70.totalEpisodes)
        assertEquals(lowSummary.perDay, below70.eventsPerDay, 0.001f)
    }

    // --------------------------------------------------- PDF generation tests

    @Test
    fun pdfGenerationWorksAcrossAllPresetsStylesPageSizesAndUnits() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stateMmol = buildSyntheticStatsUiState(daysCount = 14, unit = GlucoseUnit.MMOL)
        val stateMgdl = buildSyntheticStatsUiState(daysCount = 14, unit = GlucoseUnit.MGDL)
        val patient = StatsReportExporter.PatientInfo(
            name = "Alex Rivera",
            identifier = "MRN-48291",
            dateOfBirth = "1991-04-18",
            clinician = "Dr. Sarah Chen"
        )

        // 1-Page AGP preset must produce exactly 1 page
        val agpRenderer = StatsReportExporter.buildDocumentRenderer(
            context = context,
            uiState = stateMmol,
            reportDays = 14,
            patientInfo = patient,
            options = StatsReportExporter.ReportOptions.forPreset(
                StatsReportExporter.ReportPreset.AGP_SUMMARY,
                StatsReportExporter.PdfVisualStyle.CLINICAL,
                StatsReportExporter.PageSize.A4
            )
        )
        assertEquals(1, agpRenderer.pageCount)

        // Standard preset produces AGP + Patterns & Risk + 1 page of 14 Daily Profiles = 3 pages on A4
        val standardRenderer = StatsReportExporter.buildDocumentRenderer(
            context = context,
            uiState = stateMmol,
            reportDays = 14,
            patientInfo = patient,
            options = StatsReportExporter.ReportOptions.forPreset(
                StatsReportExporter.ReportPreset.STANDARD,
                StatsReportExporter.PdfVisualStyle.EDITORIAL,
                StatsReportExporter.PageSize.A4
            )
        )
        assertEquals(3, standardRenderer.pageCount)

        // Detailed preset on US Letter (6 rows = 12 profiles/page -> 2 profile pages) + Data Tables
        val detailedLetter = StatsReportExporter.buildDocumentRenderer(
            context = context,
            uiState = stateMgdl,
            reportDays = 14,
            patientInfo = null,
            options = StatsReportExporter.ReportOptions.forPreset(
                StatsReportExporter.ReportPreset.DETAILED,
                StatsReportExporter.PdfVisualStyle.MONOCHROME,
                StatsReportExporter.PageSize.LETTER
            )
        )
        assertEquals(5, detailedLetter.pageCount)

        // Verify every page renders crisp non-blank pixels across all 3 visual styles
        val dumpDir = (System.getenv("DUMP_REPORT_PREVIEWS") ?: System.getProperty("dumpReportPreviews"))
            ?.takeIf { it.isNotBlank() }?.let(::File)
        dumpDir?.mkdirs()

        StatsReportExporter.PdfVisualStyle.entries.forEach { style ->
            val opts = StatsReportExporter.ReportOptions.forPreset(
                StatsReportExporter.ReportPreset.DETAILED,
                style,
                StatsReportExporter.PageSize.A4
            )
            val renderer = StatsReportExporter.buildDocumentRenderer(context, stateMmol, 14, patient, opts)
            assertEquals(4, renderer.pageCount)
            for (p in 0 until renderer.pageCount) {
                val bmp = Bitmap.createBitmap(renderer.pageWidth, renderer.pageHeight, Bitmap.Config.ARGB_8888)
                renderer.renderPage(p, Canvas(bmp))
                val paperPixel = bmp.getPixel(4, 4)
                var inkPixels = 0
                for (y in 0 until bmp.height step 20) {
                    for (x in 0 until bmp.width step 20) {
                        if (bmp.getPixel(x, y) != paperPixel) inkPixels++
                    }
                }
                assertTrue("Page ${p + 1} for $style should render visible content", inkPixels > 120)
                if (dumpDir != null) {
                    FileOutputStream(File(dumpDir, "report_${style.prefValue}_p${p + 1}.png")).use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
                    }
                }
                bmp.recycle()
            }
        }

        // Also verify 1-Page AGP Summary and US Letter render cleanly
        val agpBmp = Bitmap.createBitmap(agpRenderer.pageWidth, agpRenderer.pageHeight, Bitmap.Config.ARGB_8888)
        agpRenderer.renderPage(0, Canvas(agpBmp))
        if (dumpDir != null) {
            FileOutputStream(File(dumpDir, "report_agp_1page.png")).use { out ->
                agpBmp.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
        }
        agpBmp.recycle()

        val letterBmp = Bitmap.createBitmap(detailedLetter.pageWidth, detailedLetter.pageHeight, Bitmap.Config.ARGB_8888)
        detailedLetter.renderPage(0, Canvas(letterBmp))
        letterBmp.recycle()
    }

    @Test
    fun pdfGenerationHandlesEmptyDataGracefully() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val emptyState = StatsUiState(
            selectedRange = StatsTimeRange.DAY_14,
            unit = GlucoseUnit.MMOL,
            isLoading = false,
            hasSensor = true,
            summary = StatsSummary(),
            readings = emptyList()
        )
        val renderer = StatsReportExporter.buildDocumentRenderer(
            context = context,
            uiState = emptyState,
            reportDays = 14,
            patientInfo = null,
            options = StatsReportExporter.ReportOptions.forPreset(StatsReportExporter.ReportPreset.DETAILED)
        )
        assertTrue(renderer.pageCount >= 1)
        for (p in 0 until renderer.pageCount) {
            val bmp = Bitmap.createBitmap(renderer.pageWidth, renderer.pageHeight, Bitmap.Config.ARGB_8888)
            renderer.renderPage(p, Canvas(bmp))
            bmp.recycle()
        }
    }

    // --------------------------------------------------- Export Sheet UI tests

    @Test
    fun exportSheetOmitsDeadUrlExportAndSupportsAllNewControls() {
        var savedRequest: StatsExportRequest? = null
        var sharedRequest: StatsExportRequest? = null

        compose.setContent {
            MaterialTheme(typography = AppTypography) {
                Surface {
                    Box(modifier = Modifier.width(400.dp).testTag("export_sheet_root")) {
                        StatsExportSheetContent(
                            initialDays = 14,
                            activeCustomRange = null,
                            initialOptions = StatsReportExporter.ReportOptions.forPreset(
                                StatsReportExporter.ReportPreset.STANDARD,
                                StatsReportExporter.PdfVisualStyle.CLINICAL,
                                StatsReportExporter.PageSize.A4
                            ),
                            initialPatientInfo = StatsReportExporter.PatientInfo(
                                name = "Alex Rivera",
                                identifier = "9000"
                            ),
                            isExporting = false,
                            onSavePdf = { savedRequest = it },
                            onSharePdf = { sharedRequest = it }
                        )
                    }
                }
            }
        }

        // Dead "URLs" text field must be completely gone
        compose.onNodeWithText("URLs").assertDoesNotExist()

        // Snapshot sheet visual if requested
        val dumpDir = (System.getenv("DUMP_REPORT_PREVIEWS") ?: System.getProperty("dumpReportPreviews"))
            ?.takeIf { it.isNotBlank() }?.let(::File)
        if (dumpDir != null) {
            dumpDir.mkdirs()
            val bmp = compose.onNodeWithTag("export_sheet_root").captureToImage().asAndroidBitmap()
            FileOutputStream(File(dumpDir, "export_sheet_collapsed.png")).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
        }

        // Select Custom period and type 45 days
        compose.onNodeWithText("Custom").performClick()
        compose.onNodeWithTag("export_custom_days_input").assertIsDisplayed().performTextReplacement("45")

        // Switch preset to Detailed, style to Print B&W, paper to US Letter
        compose.onNodeWithText("Detailed").performClick()
        compose.onNodeWithTag("export_style_monochrome").performClick()
        compose.onNodeWithText("US Letter").performScrollTo().performClick()

        // Expand patient info card
        compose.onNodeWithTag("export_patient_info_card").performScrollTo().performClick()
        compose.onNodeWithText("Care team").performScrollTo().assertIsDisplayed()

        // Expand customize sections card and verify checkboxes toggle cleanly
        compose.onNodeWithTag("export_customize_sections_card").performScrollTo().performClick()
        val tablesRow = compose.onNodeWithText("Hourly & daily data tables").performScrollTo()
        tablesRow.assertIsDisplayed()
        if (dumpDir != null) {
            val bmp = compose.onNodeWithTag("export_sheet_root").captureToImage().asAndroidBitmap()
            FileOutputStream(File(dumpDir, "export_sheet_sections.png")).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
        }
        tablesRow.performClick()

        // Trigger Save PDF and verify all chosen options propagated
        compose.onNodeWithTag("export_save_pdf_button").assertIsEnabled().performClick()
        val saved = requireNotNull(savedRequest)
        assertEquals(45, saved.reportDays)
        assertEquals(StatsReportExporter.ReportPreset.DETAILED, saved.options.preset)
        assertEquals(StatsReportExporter.PdfVisualStyle.MONOCHROME, saved.options.style)
        assertEquals(StatsReportExporter.PageSize.LETTER, saved.options.pageSize)
        assertFalse(saved.options.includeDataTables)
        assertEquals("Alex Rivera", saved.patientInfo?.name)

        // Trigger Share PDF
        compose.onNodeWithTag("export_share_pdf_button").assertIsEnabled().performClick()
        val shared = requireNotNull(sharedRequest)
        assertEquals(45, shared.reportDays)
        assertFalse(shared.options.style.prefValue.isEmpty())
    }

    @Test
    fun exportRequestSaverSurvivesRecreation() {
        val original = StatsExportRequest(
            reportDays = 30,
            customDateRange = StatsDateRange(1_700_000_000_000L, 1_702_592_000_000L),
            patientInfo = StatsReportExporter.PatientInfo(
                name = "Alex Rivera",
                identifier = "MRN-48291",
                dateOfBirth = "1991-04-18",
                clinician = "Dr. Chen"
            ),
            options = StatsReportExporter.ReportOptions(
                preset = StatsReportExporter.ReportPreset.DETAILED,
                style = StatsReportExporter.PdfVisualStyle.EDITORIAL,
                pageSize = StatsReportExporter.PageSize.LETTER,
                includePatternsAndRisk = true,
                includeDailyProfiles = false,
                includeDataTables = true,
                includeInsights = false,
                maxDailyProfileDays = 28
            )
        )
        val scope = androidx.compose.runtime.saveable.SaverScope { true }
        val saved = with(StatsExportRequestSaver) { scope.save(original) }
        val restored = StatsExportRequestSaver.restore(requireNotNull(saved))
        assertEquals(original, restored)

        val savedNull = with(StatsExportRequestSaver) { scope.save(null) }
        assertEquals(null, savedNull)
    }

    @Test
    fun emptyTirBarLeavesTrackNeutralInsteadOfPaintingVeryLow() {
        assertEquals(
            listOf(0f, 0f, 0f, 0f, 0f),
            StatsReportCharts.computeStackedSegmentLengths(listOf(0f, 0f, 0f, 0f, 0f), 240f)
        )
        val inRangeOnly = StatsReportCharts.computeStackedSegmentLengths(listOf(0f, 0f, 100f, 0f, 0f), 240f)
        assertEquals(0f, inRangeOnly[0], 0.01f)
        assertEquals(0f, inRangeOnly[1], 0.01f)
        assertEquals(240f, inRangeOnly[2], 0.01f)
        assertEquals(0f, inRangeOnly[3], 0.01f)
        assertEquals(0f, inRangeOnly[4], 0.01f)

        val context = ApplicationProvider.getApplicationContext<Application>()
        val palette = StatsReportExporter.resolvePalette(StatsReportExporter.PdfVisualStyle.CLINICAL)
        val typefaces = StatsReportExporter.resolveTypefaces(context, StatsReportExporter.PdfVisualStyle.CLINICAL)
        val bmp = Bitmap.createBitmap(560, 320, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(palette.paper)
        StatsReportCharts.drawTirDistributionBlock(
            canvas = Canvas(bmp),
            bounds = android.graphics.RectF(16f, 16f, 544f, 304f),
            tir = TimeInRangeBreakdown(),
            targets = StatsTargets(),
            palette = palette,
            typefaces = typefaces,
            bandLabels = listOf("Very high", "High", "In range", "Low", "Very low"),
            formatGlucose = { "${it.roundToInt()} mg/dL" },
            formatPercent = { "${it.roundToInt()}%" },
            formatDailyDuration = { "0m" },
            goalMetText = "Goal met",
            belowGoalText = "Below goal",
            belowSummaryText = "Below 0%",
            aboveSummaryText = "Above 0%"
        )
        // Center of the vertical TIR bar (left = 16, width = 42 -> x = 37; barTop = 20, barBottom = 264 -> y = 142)
        val barCenterPixel = bmp.getPixel(37, 142)
        assertEquals(
            "Empty TIR bar should stay neutral track color instead of painting Very Low",
            palette.surfaceSubtle,
            barCenterPixel
        )
        bmp.recycle()
    }

    @Test
    fun pageSizeUsesExactPostScriptPointsForA4AndLetter() {
        assertEquals(595, StatsReportExporter.PageSize.A4.widthPt)
        assertEquals(842, StatsReportExporter.PageSize.A4.heightPt)
        assertEquals(612, StatsReportExporter.PageSize.LETTER.widthPt)
        assertEquals(792, StatsReportExporter.PageSize.LETTER.heightPt)

        val context = ApplicationProvider.getApplicationContext<Application>()
        val state = buildSyntheticStatsUiState(daysCount = 7, unit = GlucoseUnit.MGDL)
        val letterRenderer = StatsReportExporter.buildDocumentRenderer(
            context = context,
            uiState = state,
            reportDays = 7,
            options = StatsReportExporter.ReportOptions.forPreset(
                StatsReportExporter.ReportPreset.AGP_SUMMARY,
                StatsReportExporter.PdfVisualStyle.CLINICAL,
                StatsReportExporter.PageSize.LETTER
            )
        )
        assertEquals(612, letterRenderer.pdfPageWidthPt)
        assertEquals(792, letterRenderer.pdfPageHeightPt)
        assertEquals(1275, letterRenderer.pageWidth)
        assertEquals(1650, letterRenderer.pageHeight)
    }

    // --------------------------------------------------- synthetic CGM fixture

    private fun buildSyntheticStatsUiState(daysCount: Int, unit: GlucoseUnit): StatsUiState {
        val zone = ZoneId.systemDefault()
        val endDate = LocalDate.of(2026, 12, 3)
        val startDate = endDate.minusDays((daysCount - 1).toLong())
        val targets = StatsTargets(lowMgDl = 70f, highMgDl = 180f, veryLowMgDl = 54f, veryHighMgDl = 250f)

        val readings = ArrayList<GlucosePoint>(daysCount * 288)
        for (d in 0 until daysCount) {
            val date = startDate.plusDays(d.toLong())
            val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val dayOffset = ((d * 17) % 25) - 10f
            for (step in 0 until 288) {
                // Inject a realistic 2-hour sensor gap on day 5 to test gap-aware profile drawing
                if (d == 5 && step in 120..144) continue
                val hour = step / 12f
                val circadian = 112f +
                    22f * sin(((hour - 8.5f) / 24f) * 2.0 * PI).toFloat() +
                    34f * kotlin.math.exp(-((hour - 13.5f) * (hour - 13.5f)) / 2.2f) +
                    42f * kotlin.math.exp(-((hour - 20.0f) * (hour - 20.0f)) / 2.6f) -
                    32f * kotlin.math.exp(-((hour - 3.5f) * (hour - 3.5f)) / 1.8f)
                val jitter = ((((d + 1) * 31 + step * 7) % 19) - 9).toFloat()
                // Add an occasional hypo dip on days 2 & 9 and post-dinner high on day 11
                val excursion = when {
                    (d == 2 || d == 9) && hour in 2.5f..4.2f -> -34f
                    d == 11 && hour in 19.2f..21.5f -> 68f
                    else -> 0f
                }
                val mgDl = (circadian + dayOffset + jitter + excursion).coerceIn(45f, 285f)
                readings += gp(dayStartMs + step * 5L * 60_000L, mgDl)
            }
        }

        val range = StatsDateRange(
            startMillis = startDate.atStartOfDay(zone).toInstant().toEpochMilli(),
            endMillis = endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        )
        val values = readings.map { it.value }
        val sortedVals = values.sorted()
        val avg = values.average().toFloat()
        val variance = values.fold(0.0) { acc, v -> val diff = v - avg; acc + diff * diff } / values.size
        val stdDev = sqrt(variance).toFloat()
        val cv = (stdDev / avg) * 100f
        val gmi = 3.31f + 0.02392f * avg
        val tir = StatsAnalytics.timeInRange(values, targets)
        val coverage = StatsAnalytics.sensorCoverage(readings, range)
        val episodes = StatsAnalytics.detectEpisodes(readings, targets)
        val lowEp = StatsAnalytics.summarizeEpisodes(episodes, EpisodeKind.LOW, daysCount.toFloat())
        val highEp = StatsAnalytics.summarizeEpisodes(episodes, EpisodeKind.HIGH, daysCount.toFloat())
        val agpBins = (0..23).map { hour ->
            val hv = readings.filter {
                Instant.ofEpochMilli(it.timestamp).atZone(zone).hour == hour
            }.map { it.value }.sorted()
            AgpHourBin(
                hour = hour,
                p10MgDl = StatsAnalytics.percentile(hv, 0.10f),
                p25MgDl = StatsAnalytics.percentile(hv, 0.25f),
                medianMgDl = StatsAnalytics.percentile(hv, 0.50f),
                p75MgDl = StatsAnalytics.percentile(hv, 0.75f),
                p90MgDl = StatsAnalytics.percentile(hv, 0.90f),
                sampleCount = hv.size
            )
        }
        val hourly = StatsAnalytics.hourlyStats(readings, targets)
        val days = StatsAnalytics.dayBreakdowns(readings, targets)
        val dailyStats = days.map { DailyStats(it.date, it.averageMgDl, it.tir.inRangePercent, it.readingCount) }
        val gri = StatsAnalytics.glycemiaRiskIndex(values, targets)
        val risk = StatsAnalytics.riskIndices(values)
        val dayParts = StatsAnalytics.dayPartStats(readings, targets)
        val weekdays = StatsAnalytics.weekdayStats(readings, targets)
        val previous = PeriodScalars(
            readingCount = readings.size,
            averageMgDl = avg + 5.5f,
            inRangePercent = (tir.inRangePercent - 3.4f).coerceAtLeast(0f),
            cvPercent = cv + 1.8f,
            griValue = gri.value + 4.2f
        )
        val comparison = StatsAnalytics.compare(StatsAnalytics.periodScalars(values, targets), previous)

        val parts = object : StatsSummaryParts {
            override val gvi = GviScore(value = 1.24f, stability = 78f)
            override val psg = PsgScore(baselineMgDl = avg, confidence = 86f)
            override val mageMgDl = StatsAnalytics.mage(readings)
            override val moddMgDl = StatsAnalytics.modd(readings)
            override val dawnRiseMgDl = StatsAnalytics.dawnRise(readings)
            override val bestStreakDays = StatsAnalytics.bestInRangeStreak(days)
            override val gri = gri
            override val risk = risk
            override val episodes = episodes
            override val lowEpisodes = lowEp
            override val highEpisodes = highEp
            override val dayParts = dayParts
            override val weekdays = weekdays
            override val days = days
            override val comparison = comparison
            override val agpByHour = agpBins
            override val hourlyStats = hourly
            override val dailyStats = dailyStats
            override val insights = listOf(
                StatsInsight(
                    title = "Overnight lows cluster 02:00–06:00",
                    message = "Most low episodes begin overnight before 06:00. Review evening basal or late bolus timing.",
                    severity = InsightSeverity.ATTENTION
                ),
                StatsInsight(
                    title = "Strong daytime stability",
                    message = "Time in range exceeded 70% with low glycemic variability across 12 of 14 days.",
                    severity = InsightSeverity.POSITIVE
                )
            )
        }

        val summary = StatsSummary(
            readingCount = readings.size,
            avgMgDl = avg,
            p25MgDl = StatsAnalytics.percentile(sortedVals, 0.25f),
            medianMgDl = StatsAnalytics.percentile(sortedVals, 0.50f),
            p75MgDl = StatsAnalytics.percentile(sortedVals, 0.75f),
            stdDevMgDl = stdDev,
            cvPercent = cv,
            gmiPercent = gmi,
            minMgDl = sortedVals.first(),
            maxMgDl = sortedVals.last(),
            firstTimestamp = readings.first().timestamp,
            lastTimestamp = readings.last().timestamp,
            tir = tir,
            tightRangePercent = StatsAnalytics.tightRangePercent(values, targets),
            coverage = coverage,
            parts = parts
        )

        return StatsUiState(
            selectedRange = StatsTimeRange.DAY_14,
            activeRange = range,
            availableRange = range,
            unit = unit,
            targets = targets,
            isLoading = false,
            hasSensor = true,
            summary = summary,
            readings = readings
        )
    }
}
