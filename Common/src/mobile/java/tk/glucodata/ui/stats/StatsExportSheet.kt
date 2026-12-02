@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.stats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.components.AdaptiveButtonRow
import tk.glucodata.ui.components.CompactSheetDragHandle
import tk.glucodata.ui.components.StableModalBottomSheet
import tk.glucodata.ui.components.StyledSwitch
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ConnectedButtonGroup
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class StatsExportRequest(
    val reportDays: Int,
    val customDateRange: StatsDateRange?,
    val patientInfo: StatsReportExporter.PatientInfo?,
    val options: StatsReportExporter.ReportOptions
)

/**
 * Preserves a pending Save-PDF request across Activity recreation while the system
 * SAF document picker is open.
 */
internal val StatsExportRequestSaver: Saver<StatsExportRequest?, Any> = listSaver(
    save = { req ->
        if (req == null) {
            emptyList()
        } else {
            listOf(
                req.reportDays,
                req.customDateRange?.startMillis,
                req.customDateRange?.endMillis,
                req.patientInfo?.name,
                req.patientInfo?.identifier,
                req.patientInfo?.dateOfBirth,
                req.patientInfo?.clinician,
                req.options.preset.prefValue,
                req.options.style.prefValue,
                req.options.pageSize.prefValue,
                req.options.includePatternsAndRisk,
                req.options.includeDailyProfiles,
                req.options.includeDataTables,
                req.options.includeInsights,
                req.options.maxDailyProfileDays
            )
        }
    },
    restore = { list ->
        if (list.size < 15) {
            null
        } else {
            val start = list[1] as? Long
            val end = list[2] as? Long
            val range = if (start != null && end != null) StatsDateRange(start, end) else null
            val patient = StatsReportExporter.PatientInfo(
                name = (list[3] as? String).orEmpty(),
                identifier = (list[4] as? String).orEmpty(),
                dateOfBirth = (list[5] as? String).orEmpty(),
                clinician = (list[6] as? String).orEmpty()
            ).takeIf { it.hasContent() }
            StatsExportRequest(
                reportDays = (list[0] as? Int) ?: 14,
                customDateRange = range,
                patientInfo = patient,
                options = StatsReportExporter.ReportOptions(
                    preset = StatsReportExporter.ReportPreset.fromPref(list[7] as? String),
                    style = StatsReportExporter.PdfVisualStyle.fromPref(list[8] as? String),
                    pageSize = StatsReportExporter.PageSize.fromPref(list[9] as? String),
                    includePatternsAndRisk = (list[10] as? Boolean) ?: true,
                    includeDailyProfiles = (list[11] as? Boolean) ?: true,
                    includeDataTables = (list[12] as? Boolean) ?: false,
                    includeInsights = (list[13] as? Boolean) ?: true,
                    maxDailyProfileDays = (list[14] as? Int) ?: 14
                )
            )
        }
    }
)

private sealed interface ExportPeriodChoice {
    data class PresetDays(val days: Int, val labelResId: Int) : ExportPeriodChoice
    data object CustomDays : ExportPeriodChoice
}

@Composable
internal fun StatsExportSheet(
    initialDays: Int,
    activeCustomRange: StatsDateRange?,
    initialOptions: StatsReportExporter.ReportOptions,
    initialPatientInfo: StatsReportExporter.PatientInfo,
    isExporting: Boolean,
    onDismiss: () -> Unit,
    onSavePdf: (StatsExportRequest) -> Unit,
    onSharePdf: (StatsExportRequest) -> Unit
) {
    StableModalBottomSheet(
        onDismissRequest = { if (!isExporting) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        adaptiveHeight = true,
        dragHandle = { CompactSheetDragHandle() }
    ) {
        StatsExportSheetContent(
            initialDays = initialDays,
            activeCustomRange = activeCustomRange,
            initialOptions = initialOptions,
            initialPatientInfo = initialPatientInfo,
            isExporting = isExporting,
            onSavePdf = onSavePdf,
            onSharePdf = onSharePdf
        )
    }
}

@Composable
internal fun StatsExportSheetContent(
    initialDays: Int,
    activeCustomRange: StatsDateRange?,
    initialOptions: StatsReportExporter.ReportOptions,
    initialPatientInfo: StatsReportExporter.PatientInfo,
    isExporting: Boolean,
    onSavePdf: (StatsExportRequest) -> Unit,
    onSharePdf: (StatsExportRequest) -> Unit,
    modifier: Modifier = Modifier
) {
    val presetChoices = remember {
        listOf(
            ExportPeriodChoice.PresetDays(7, R.string.range_7d),
            ExportPeriodChoice.PresetDays(14, R.string.range_14d),
            ExportPeriodChoice.PresetDays(30, R.string.range_30d),
            ExportPeriodChoice.PresetDays(90, R.string.range_90d),
            ExportPeriodChoice.CustomDays
        )
    }

    var useActiveRange by rememberSaveable { mutableStateOf(activeCustomRange != null) }
    var customDaysMode by rememberSaveable {
        mutableStateOf(activeCustomRange == null && initialDays !in listOf(7, 14, 30, 90))
    }
    var daysInput by rememberSaveable { mutableStateOf(initialDays.coerceIn(1, 365).toString()) }

    var presetPref by rememberSaveable { mutableStateOf(initialOptions.preset.prefValue) }
    var stylePref by rememberSaveable { mutableStateOf(initialOptions.style.prefValue) }
    var pageSizePref by rememberSaveable { mutableStateOf(initialOptions.pageSize.prefValue) }
    var includePatternsAndRisk by rememberSaveable { mutableStateOf(initialOptions.includePatternsAndRisk) }
    var includeDailyProfiles by rememberSaveable { mutableStateOf(initialOptions.includeDailyProfiles) }
    var includeDataTables by rememberSaveable { mutableStateOf(initialOptions.includeDataTables) }
    var includeInsights by rememberSaveable { mutableStateOf(initialOptions.includeInsights) }

    var patientName by rememberSaveable { mutableStateOf(initialPatientInfo.name) }
    var patientId by rememberSaveable { mutableStateOf(initialPatientInfo.identifier) }
    var patientDob by rememberSaveable { mutableStateOf(initialPatientInfo.dateOfBirth) }
    var patientClinician by rememberSaveable { mutableStateOf(initialPatientInfo.clinician) }

    var patientExpanded by rememberSaveable { mutableStateOf(false) }
    var sectionsExpanded by rememberSaveable { mutableStateOf(false) }

    val selectedPreset = StatsReportExporter.ReportPreset.fromPref(presetPref)
    val selectedStyle = StatsReportExporter.PdfVisualStyle.fromPref(stylePref)
    val selectedPageSize = StatsReportExporter.PageSize.fromPref(pageSizePref)
    val parsedDays = daysInput.toIntOrNull()?.coerceIn(1, 365)
    val effectiveDays = if (useActiveRange && activeCustomRange != null) {
        activeCustomRange.daySpan.coerceAtLeast(1)
    } else {
        parsedDays
    }

    val selectedPeriodOption: ExportPeriodChoice? = when {
        useActiveRange && activeCustomRange != null -> null
        customDaysMode -> ExportPeriodChoice.CustomDays
        else -> presetChoices.filterIsInstance<ExportPeriodChoice.PresetDays>().firstOrNull { it.days == parsedDays }
    }

    fun applyPreset(preset: StatsReportExporter.ReportPreset) {
        presetPref = preset.prefValue
        val defaults = StatsReportExporter.ReportOptions.forPreset(preset, selectedStyle, selectedPageSize)
        includePatternsAndRisk = defaults.includePatternsAndRisk
        includeDailyProfiles = defaults.includeDailyProfiles
        includeDataTables = defaults.includeDataTables
        includeInsights = defaults.includeInsights
    }

    fun buildRequest(): StatsExportRequest? {
        val days = effectiveDays ?: return null
        val info = StatsReportExporter.PatientInfo(
            name = patientName.trim(),
            identifier = patientId.trim(),
            dateOfBirth = patientDob.trim(),
            clinician = patientClinician.trim()
        ).takeIf { it.hasContent() }
        val maxDailyDays = if (selectedPreset == StatsReportExporter.ReportPreset.DETAILED) 28 else 14
        val options = StatsReportExporter.ReportOptions(
            preset = selectedPreset,
            style = selectedStyle,
            pageSize = selectedPageSize,
            includePatternsAndRisk = includePatternsAndRisk,
            includeDailyProfiles = includeDailyProfiles,
            includeDataTables = includeDataTables,
            includeInsights = includeInsights,
            maxDailyProfileDays = maxDailyDays
        )
        return StatsExportRequest(
            reportDays = days,
            customDateRange = if (useActiveRange) activeCustomRange else null,
            patientInfo = info,
            options = options
        )
    }

    val activeRangeSpanText = remember(activeCustomRange) {
        activeCustomRange?.let { range ->
            val zone = ZoneId.systemDefault()
            val fmt = DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())
            val start = Instant.ofEpochMilli(range.startMillis).atZone(zone).toLocalDate().format(fmt)
            val end = Instant.ofEpochMilli(range.endMillis).atZone(zone).toLocalDate().format(fmt)
            if (start == end) start else "$start – $end"
        }
    }

    val presetLabel = stringResource(selectedPreset.labelResId)
    val pageSizeLabel = stringResource(selectedPageSize.labelResId)
    val headerSubtitle = when {
        useActiveRange && activeRangeSpanText != null ->
            stringResource(R.string.report_export_subtitle_range, activeRangeSpanText, presetLabel, pageSizeLabel)
        effectiveDays != null ->
            stringResource(R.string.report_export_subtitle_days, effectiveDays, presetLabel, pageSizeLabel)
        else ->
            "$presetLabel · $pageSizeLabel"
    }

    val enabledSectionsCount = listOf(
        includePatternsAndRisk,
        includeDailyProfiles,
        includeDataTables,
        includeInsights
    ).count { it }

    val patientIdLabel = stringResource(R.string.patient_id_label)
    val patientSummary = listOfNotNull(
        patientName.trim().takeIf { it.isNotEmpty() },
        patientId.trim().takeIf { it.isNotEmpty() }?.let { "$patientIdLabel: $it" },
        patientClinician.trim().takeIf { it.isNotEmpty() }
    ).joinToString(" · ")

    Column(
        modifier = modifier
            .fillMaxWidth()
            .imePadding()
    ) {
        // Pinned Header
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.report_export_title),
                style = MaterialTheme.typography.headlineSmallEmphasized
            )
            Text(
                text = headerSubtitle,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Scrollable Options Body
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Report Period
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.report_period_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )

                if (activeCustomRange != null && activeRangeSpanText != null) {
                    FilterChip(
                        selected = useActiveRange,
                        onClick = {
                            useActiveRange = !useActiveRange
                            if (useActiveRange) customDaysMode = false
                        },
                        label = {
                            Text(
                                text = stringResource(R.string.report_period_use_active, activeRangeSpanText),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (useActiveRange) Symbols.CheckFilled else Symbols.DateRangeFilled,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    )
                }

                val customLabel = stringResource(R.string.report_period_custom)
                val choiceLabels = presetChoices.associateWith { choice ->
                    when (choice) {
                        is ExportPeriodChoice.PresetDays -> stringResource(choice.labelResId)
                        ExportPeriodChoice.CustomDays -> customLabel
                    }
                }
                ConnectedButtonGroup(
                    options = presetChoices,
                    selectedOption = selectedPeriodOption,
                    onOptionSelected = { choice ->
                        useActiveRange = false
                        when (choice) {
                            is ExportPeriodChoice.PresetDays -> {
                                customDaysMode = false
                                daysInput = choice.days.toString()
                            }
                            ExportPeriodChoice.CustomDays -> {
                                customDaysMode = true
                            }
                        }
                    },
                    labelText = { choice -> choiceLabels[choice].orEmpty() },
                    label = { choice ->
                        Text(
                            text = choiceLabels[choice].orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    itemHeight = 38.dp,
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                )

                AnimatedVisibility(
                    visible = customDaysMode && !useActiveRange,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    OutlinedTextField(
                        value = daysInput,
                        onValueChange = { value ->
                            daysInput = value.filter { it.isDigit() }.take(3)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .testTag("export_custom_days_input"),
                        label = { Text(stringResource(R.string.days_to_export)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        )
                    )
                }
            }

            // 2. Report Depth Preset
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.report_preset_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                val presets = remember { StatsReportExporter.ReportPreset.entries.toList() }
                val presetLabels = presets.associateWith { stringResource(it.labelResId) }
                ConnectedButtonGroup(
                    options = presets,
                    selectedOption = selectedPreset,
                    onOptionSelected = ::applyPreset,
                    labelText = { presetLabels[it].orEmpty() },
                    label = { preset ->
                        Text(
                            text = presetLabels[preset].orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    itemHeight = 38.dp,
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = stringResource(selectedPreset.descResId),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }

            // 3. Visual Style (3 equal-width tactile cards, never clipped!)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.report_style_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                ReportVisualStyleSelector(
                    selectedStyle = selectedStyle,
                    onStyleSelected = { stylePref = it.prefValue },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 4. Paper Size inline row
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.report_paper_size),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(end = 12.dp)
                    )
                    val sizes = remember { StatsReportExporter.PageSize.entries.toList() }
                    val sizeLabels = sizes.associateWith { stringResource(it.labelResId) }
                    ConnectedButtonGroup(
                        options = sizes,
                        selectedOption = selectedPageSize,
                        onOptionSelected = { pageSizePref = it.prefValue },
                        labelText = { sizeLabels[it].orEmpty() },
                        label = { size ->
                            Text(
                                text = sizeLabels[size].orEmpty(),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        itemHeight = 34.dp,
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.width(184.dp)
                    )
                }
            }

            // 5. Collapsible Patient Information Card
            CollapsibleSheetCard(
                icon = Symbols.PersonFilled,
                title = stringResource(R.string.report_patient_information),
                subtitle = patientSummary.ifEmpty { stringResource(R.string.patient_info_optional) },
                expanded = patientExpanded,
                onToggle = { patientExpanded = !patientExpanded },
                modifier = Modifier.testTag("export_patient_info_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = patientName,
                        onValueChange = { patientName = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.patient_name_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        value = patientId,
                        onValueChange = { patientId = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.patient_id_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        value = patientDob,
                        onValueChange = { patientDob = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.patient_dob_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        value = patientClinician,
                        onValueChange = { patientClinician = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.patient_clinician_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
                    )
                }
            }

            // 6. Collapsible Customize Sections Card
            CollapsibleSheetCard(
                icon = Symbols.TuneFilled,
                title = stringResource(R.string.report_customize_sections),
                subtitle = stringResource(R.string.report_sections_summary_count, enabledSectionsCount, 4),
                expanded = sectionsExpanded,
                onToggle = { sectionsExpanded = !sectionsExpanded },
                modifier = Modifier.testTag("export_customize_sections_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                ) {
                    SectionToggleRow(
                        label = stringResource(R.string.report_section_patterns_risk),
                        checked = includePatternsAndRisk,
                        onCheckedChange = { includePatternsAndRisk = it }
                    )
                    SectionToggleRow(
                        label = stringResource(R.string.report_section_daily_profiles),
                        checked = includeDailyProfiles,
                        onCheckedChange = { includeDailyProfiles = it }
                    )
                    SectionToggleRow(
                        label = stringResource(R.string.report_section_data_tables),
                        checked = includeDataTables,
                        onCheckedChange = { includeDataTables = it }
                    )
                    SectionToggleRow(
                        label = stringResource(R.string.report_section_insights),
                        checked = includeInsights,
                        onCheckedChange = { includeInsights = it }
                    )
                }
            }
        }

        // Pinned Action Bar
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            val canExport = !isExporting && effectiveDays != null
            AdaptiveButtonRow(
                modifier = Modifier.fillMaxWidth(),
                spacing = 12.dp
            ) {
                FilledTonalButton(
                    onClick = { buildRequest()?.let(onSavePdf) },
                    enabled = canExport,
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                    modifier = Modifier.testTag("export_save_pdf_button")
                ) {
                    Icon(
                        imageVector = Symbols.DownloadFilled,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.report_action_save_pdf))
                }
                Button(
                    onClick = { buildRequest()?.let(onSharePdf) },
                    enabled = canExport,
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                    modifier = Modifier.testTag("export_share_pdf_button")
                ) {
                    if (isExporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.report_generating))
                    } else {
                        Icon(
                            imageVector = Symbols.ShareFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.report_action_share_pdf))
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportVisualStyleSelector(
    selectedStyle: StatsReportExporter.PdfVisualStyle,
    onStyleSelected: (StatsReportExporter.PdfVisualStyle) -> Unit,
    modifier: Modifier = Modifier
) {
    val styles = remember { StatsReportExporter.PdfVisualStyle.entries.toList() }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        styles.forEach { style ->
            val selected = style == selectedStyle
            val swatch = remember(style) { StatsReportExporter.swatch(style) }
            Surface(
                onClick = { onStyleSelected(style) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("export_style_${style.prefValue}"),
                shape = RoundedCornerShape(16.dp),
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                border = if (selected) {
                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                } else {
                    null
                }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Crisp miniature AGP page preview reflecting the real PDF design
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(swatch.paper))
                    ) {
                        val accentColor = Color(swatch.accent)
                        val inkColor = Color(swatch.ink)
                        val bandColor = Color(swatch.targetBand)
                        Canvas(modifier = Modifier.matchParentSize()) {
                            val pad = 6.dp.toPx()
                            val w = size.width - pad * 2f
                            // Top accent masthead bar
                            drawRect(
                                color = accentColor,
                                topLeft = Offset(pad, pad),
                                size = Size(w, 2.5.dp.toPx())
                            )
                            // Masthead title bar
                            drawRoundRect(
                                color = inkColor.copy(alpha = 0.85f),
                                topLeft = Offset(pad, pad + 6.dp.toPx()),
                                size = Size(w * 0.56f, 3.5.dp.toPx()),
                                cornerRadius = CornerRadius(2f, 2f)
                            )
                            // Tiny vertical TIR bar on right
                            val tirLeft = size.width - pad - 5.dp.toPx()
                            drawRoundRect(
                                color = bandColor.copy(alpha = if (swatch.isMonochrome) 0.55f else 0.9f),
                                topLeft = Offset(tirLeft, pad + 6.dp.toPx()),
                                size = Size(5.dp.toPx(), 13.dp.toPx()),
                                cornerRadius = CornerRadius(2f, 2f)
                            )
                            // Miniature AGP chart target band + smooth median curve
                            val chartTop = pad + 23.dp.toPx()
                            val chartBottom = size.height - pad
                            val chartH = (chartBottom - chartTop).coerceAtLeast(8f)
                            drawRect(
                                color = bandColor.copy(alpha = if (swatch.isMonochrome) 0.14f else 0.18f),
                                topLeft = Offset(pad, chartTop + chartH * 0.25f),
                                size = Size(w, chartH * 0.5f)
                            )
                            val curve = Path().apply {
                                moveTo(pad, chartTop + chartH * 0.62f)
                                cubicTo(
                                    pad + w * 0.30f, chartTop + chartH * 0.30f,
                                    pad + w * 0.65f, chartTop + chartH * 0.72f,
                                    pad + w, chartTop + chartH * 0.42f
                                )
                            }
                            drawPath(
                                path = curve,
                                color = accentColor,
                                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }
                        if (selected) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp)
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Symbols.CheckFilled,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(11.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(style.labelResId),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun CollapsibleSheetCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = if (expanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SectionToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = { onCheckedChange(!checked) }
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        )
        StyledSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            interactionSource = interactionSource
        )
    }
}
