@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import tk.glucodata.ui.util.formatUiPercent

import tk.glucodata.ui.components.IconButtonTooltip
import androidx.compose.material3.IconButtonDefaults
import android.view.HapticFeedbackConstants
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tk.glucodata.ui.FontScaleCap
import tk.glucodata.R
import tk.glucodata.RemoteIobSnapshot
import tk.glucodata.UiRefreshBus
import kotlinx.coroutines.delay
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalFood
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.journal.JournalActiveInsulinSummary
import tk.glucodata.data.journal.JournalIobCalculator
import tk.glucodata.ui.ChartViewportSnapshot
import tk.glucodata.ui.DashboardChartSection
import tk.glucodata.ui.components.StatusBarScrollScrim
import tk.glucodata.ui.components.TabScreenDefaults
import tk.glucodata.ui.isRawHealthConnectStepBatch
import tk.glucodata.ui.isRibbonExercise
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.JournalTimelineRow
import tk.glucodata.ui.ReadingRow
import tk.glucodata.ui.ChartDataBounds
import tk.glucodata.ui.TimeRange
import tk.glucodata.data.TimelineExtents
import tk.glucodata.ui.viewmodel.JournalGlucoseAnchor
import tk.glucodata.ui.ascendingByTimestamp
import tk.glucodata.ui.rowTrendHistory
import tk.glucodata.ui.uniqueRowKeys
import tk.glucodata.ui.util.ConnectedButtonGroup
import tk.glucodata.ui.util.createDisplayDateFormat
import tk.glucodata.ui.util.rememberDisplayDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.components.scrollsUnderTopBar

private data class JournalLedgerItem(
    val timestamp: Long,
    val entries: List<JournalEntry>,
    val point: GlucosePoint?,
    /** What the row's arrow regresses over; see [rowTrendHistory]. Empty without a reading. */
    val trendHistory: List<GlucosePoint> = emptyList()
)

private data class JournalDateSection(
    val date: LocalDate,
    val label: String,
    val items: List<JournalLedgerItem>,
    /** One stable LazyColumn key per item; see [uniqueRowKeys]. */
    val keys: List<String>
)

@Composable
fun JournalScreen(
    glucoseHistory: List<GlucosePoint>,
    selectionRevision: Long,
    unit: String,
    viewMode: Int,
    graphLow: Float,
    graphHigh: Float,
    targetLow: Float,
    targetHigh: Float,
    graphSmoothingMinutes: Int,
    graphCollapseMinutes: Int,
    previewWindowMode: Int,
    calibrations: List<tk.glucodata.data.calibration.CalibrationEntity>,
    journalEntries: List<JournalEntry>,
    journalTempBasals: List<JournalEntry>,
    journalInsulinPresets: List<JournalInsulinPreset>,
    journalFoods: List<JournalFood>,
    healthConnectActivityEnabled: Boolean = false,
    bloodPressureEnabled: Boolean = false,
    heartRateView: tk.glucodata.ui.HeartRateChartView = tk.glucodata.ui.HeartRateChartView.OFF,
    restingHeartRateEnabled: Boolean = false,
    sensorId: String?,
    onPointClick: ((GlucosePoint) -> Unit)?,
    onJournalEntryClick: ((JournalEntry) -> Unit)?,
    onAddJournalEntry: (Long, JournalEntryType?, Float?, Float?) -> Unit,
    onOpenFoodLibrary: () -> Unit,
    onOpenInsulinLibrary: () -> Unit,
    modifier: Modifier = Modifier,
    showTitle: Boolean = true,
    useStatusBarsPadding: Boolean = true,
    bottomContentPadding: Dp = 104.dp,
    showEiob: Boolean = true,
    chartRangeColors: Boolean = false,
    quickAddAlwaysNow: Boolean = false,
    /**
     * The reading each entry sits on, keyed by entry timestamp — see
     * [JournalGlucoseAnchors]. [glucoseHistory] is only the stretch loaded
     * around the chart, so the ledger cannot find its readings there; null
     * falls back to searching it, for callers that still pass the whole list.
     */
    glucoseAnchors: Map<Long, JournalGlucoseAnchor>? = null,
    /** The whole store's ends; see HistoryBrowseScreen. */
    timelineExtents: TimelineExtents? = null,
    onVisibleRangeChanged: ((startMs: Long, endMs: Long) -> Unit)? = null
) {
    val view = LocalView.current
    val sortedHistory = remember(glucoseHistory) { glucoseHistory.ascendingByTimestamp() }
    val presetsById = remember(journalInsulinPresets) { journalInsulinPresets.associateBy { it.id } }
    val foodsById = remember(journalFoods) { journalFoods.associateBy { it.id } }
    var selectedChartRange by rememberSaveable { mutableStateOf(TimeRange.H3) }
    var viewportSnapshot by remember { mutableStateOf<ChartViewportSnapshot?>(null) }
    var selectedTypeFilters by rememberSaveable {
        mutableStateOf(JournalEntryType.displayRowTypes.map { it.name })
    }
    var chartActionTimestamp by rememberSaveable { mutableStateOf<Long?>(null) }
    // Where the chart draws the tapped time's dot, for the journal menu to grow from.
    val chartActionAnchor = remember { tk.glucodata.ui.ChartActionAnchor() }
    var chartActionDisplayValue by remember { mutableStateOf<Float?>(null) }
    var chartActionAmountFraction by remember { mutableStateOf<Float?>(null) }
    // Not saveable: leaving the screen by any route closes the menu, as it did the popup.
    var fabExpanded by remember { mutableStateOf(false) }

    val rawSelectedTypes = remember(selectedTypeFilters) {
        selectedTypeFilters.mapNotNull { name ->
            runCatching { JournalEntryType.valueOf(name) }.getOrNull()
        }
    }
    val visibleRowTypes = remember(bloodPressureEnabled) {
        if (bloodPressureEnabled) JournalEntryType.displayRowTypes else JournalEntryType.journalRowTypes
    }
    val selectedTypes = remember(rawSelectedTypes, visibleRowTypes) {
        rawSelectedTypes.filter { it in visibleRowTypes }
    }
    val displayEntries = remember(journalEntries) { journalEntries.filterNot { it.isRawHealthConnectStepBatch() } }
    val hasInsulinHistory = remember(displayEntries) { displayEntries.any { it.type == JournalEntryType.INSULIN } }
    val filteredEntries = remember(displayEntries, selectedTypes) {
        displayEntries.filter { it.type in selectedTypes }
    }
    val healthConnectExerciseEntries = remember(filteredEntries) {
        filteredEntries.filter { it.isRibbonExercise() }
    }
    val sectionLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val sectionTimeZone = java.util.TimeZone.getDefault()
    val sections = remember(filteredEntries, sortedHistory, glucoseAnchors, sectionLocale, sectionTimeZone) {
        buildJournalSections(filteredEntries, sortedHistory, glucoseAnchors, sectionLocale, sectionTimeZone)
    }
    // Not keyed on the history: the markers do not depend on it, and keying on
    // it rebuilt them — and so recomposed the chart — on every new reading.
    val markerContext = androidx.compose.ui.platform.LocalContext.current
    val markerLocales = androidx.compose.ui.platform.LocalConfiguration.current.locales
    val markers = remember(filteredEntries, presetsById, foodsById, unit, markerContext, markerLocales) {
        buildJournalChartMarkers(filteredEntries, presetsById, unit, foodsById, context = markerContext)
    }
    val entriesById = remember(filteredEntries) { filteredEntries.associateBy { it.id } }
    val selectedPointTimestamp = viewportSnapshot?.selectedPoint?.timestamp
    val selectedDisplayGlucose = viewportSnapshot?.selectedPoint?.value

    fun clearChartAction() {
        chartActionTimestamp = null
        chartActionDisplayValue = null
        chartActionAmountFraction = null
    }

    val topInset = if (useStatusBarsPadding) TabScreenDefaults.statusBarTopInset() else 0.dp
    val listState = rememberLazyListState().scrollsUnderTopBar()
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = if (useStatusBarsPadding) {
                    topInset + TabScreenDefaults.topPaddingForInset(topInset)
                } else if (showTitle) {
                    16.dp
                } else {
                    8.dp
                },
                bottom = bottomContentPadding
            )
        ) {
            if (showTitle) {
                item(key = "journal-title") {
                    JournalHeader(
                        onOpenFoodLibrary = onOpenFoodLibrary,
                        onOpenInsulinLibrary = onOpenInsulinLibrary
                    )
                }
            }

            item(key = "journal-metrics") {
                JournalMetricsPanel(
                    entries = displayEntries,
                    tempBasals = journalTempBasals,
                    presetsById = presetsById,
                    showEiob = showEiob
                )
            }

            item(key = "journal-chart") {
                Spacer(modifier = Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (showTitle) 324.dp else 348.dp)
                ) {
                    FontScaleCap {
                        DashboardChartSection(
                            modifier = Modifier.matchParentSize(),
                            appChartRangeColors = chartRangeColors,
                            glucoseHistory = sortedHistory,
                            selectionRevision = selectionRevision,
                            dataBounds = timelineExtents?.let { ChartDataBounds(it.earliestMs, it.latestMs) },
                            onVisibleRangeChanged = onVisibleRangeChanged,
                            journalMarkers = markers,
                            healthConnectActivity = healthConnectActivityEnabled && JournalEntryType.ACTIVITY in selectedTypes,
                            heartRateView = heartRateView,
                            restingHeartRateEnabled = restingHeartRateEnabled,
                            healthConnectExerciseEntries = healthConnectExerciseEntries,
                            graphSmoothingMinutes = graphSmoothingMinutes,
                            graphCollapseMinutes = graphCollapseMinutes,
                            previewWindowMode = previewWindowMode,
                            graphLow = graphLow,
                            graphHigh = graphHigh,
                            targetLow = targetLow,
                            targetHigh = targetHigh,
                            unit = unit,
                            viewMode = viewMode,
                            calibrations = calibrations,
                            onTimeRangeSelected = { selectedChartRange = it },
                            selectedTimeRange = selectedChartRange,
                            isExpanded = false,
                            expandedProgress = 0f,
                            onToggleExpanded = null,
                            onPointClick = {
                                clearChartAction()
                                onPointClick?.invoke(it)
                            },
                            onCalibrationClick = null,
                            onTimelineTap = { suggestion ->
                                if (chartActionTimestamp != null && !suggestion.forceMenu) {
                                    clearChartAction()
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                } else {
                                    chartActionTimestamp = suggestion.timestamp
                                    chartActionDisplayValue = suggestion.suggestedDisplayGlucose
                                    chartActionAmountFraction = suggestion.normalizedYFraction
                                    view.performHapticFeedback(
                                        if (suggestion.forceMenu) HapticFeedbackConstants.LONG_PRESS
                                        else HapticFeedbackConstants.CLOCK_TICK
                                    )
                                }
                            },
                            journalActionTimestamp = chartActionTimestamp,
                            journalActionDisplayValue = chartActionDisplayValue,
                            journalActionAnchor = chartActionAnchor,
                            onDismissJournalAction = { clearChartAction() },
                            onJournalMarkerClick = { entryId ->
                                entriesById[entryId]?.let { onJournalEntryClick?.invoke(it) }
                            },
                            onViewportSnapshotChanged = { viewportSnapshot = it }
                        )
                    }

                    JournalFloatingActionMenu(
                        selectedTimestamp = chartActionTimestamp,
                        anchor = chartActionAnchor,
                        onDismissRequest = { clearChartAction() },
                        onTypeSelected = { type, actionTimestamp ->
                            onAddJournalEntry(
                                actionTimestamp,
                                type,
                                chartActionDisplayValue,
                                chartActionAmountFraction
                            )
                            clearChartAction()
                            fabExpanded = false
                        }
                    )
                }
            }

            item(key = "journal-filter") {
                Spacer(modifier = Modifier.height(12.dp))
                JournalTypeFilter(
                    includeInsulin = LocalJournalInsulinUi.current.enabled || hasInsulinHistory,
                    includeBloodPressure = bloodPressureEnabled,
                    selectedTypes = selectedTypes,
                    onToggle = { type ->
                        selectedTypeFilters = if (type in rawSelectedTypes) {
                            rawSelectedTypes.filterNot { it == type }.map { it.name }
                        } else {
                            (rawSelectedTypes + type).map { it.name }
                        }
                        clearChartAction()
                    }
                )
            }

            if (sections.isEmpty()) {
                item(key = "journal-empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.journal_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                sections.forEachIndexed { sectionIndex, section ->
                    item(key = "journal-date-${section.date.toEpochDay()}") {
                        Text(
                            text = section.label,
                            modifier = Modifier.padding(
                                start = 16.dp,
                                top = if (sectionIndex == 0) 12.dp else 16.dp,
                                bottom = 8.dp
                            ),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    itemsIndexed(
                        items = section.items,
                        key = { index, _ -> section.keys[index] }
                    ) { index, item ->
                        val point = item.point
                        if (point != null) {
                            ReadingRow(
                                point = point,
                                unit = unit,
                                viewMode = viewMode,
                                index = 0,
                                totalCount = section.items.size,
                                history = item.trendHistory,
                                sensorId = sensorId,
                                calibrations = calibrations,
                                journalEntries = item.entries,
                                journalPresetsById = presetsById,
                                journalFoodsById = foodsById,
                                journalChipExpanded = true,
                                onJournalEntryClick = onJournalEntryClick,
                                highlightLeadRow = false,
                                showLeadingAction = false,
                                onLeadingActionClick = {
                                    onAddJournalEntry(item.timestamp, selectedTypes.singleOrNull()?.takeIf { it in JournalEntryType.journalRowTypes }, point.value, null)
                                },
                                isGroupStart = index == 0,
                                isGroupEnd = index == section.items.lastIndex,
                                dividerHorizontalInset = 0.dp,
                                onValueClick = {
                                    onAddJournalEntry(item.timestamp, selectedTypes.singleOrNull()?.takeIf { it in JournalEntryType.journalRowTypes }, point.value, null)
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            JournalTimelineRow(
                                timestamp = item.timestamp,
                                unit = unit,
                                journalEntries = item.entries,
                                journalPresetsById = presetsById,
                                journalFoodsById = foodsById,
                                onJournalEntryClick = onJournalEntryClick,
                                onAddJournalEntry = {
                                    onAddJournalEntry(item.timestamp, selectedTypes.singleOrNull()?.takeIf { it in JournalEntryType.journalRowTypes }, null, null)
                                },
                                index = index,
                                totalCount = section.items.size,
                                dividerHorizontalInset = 0.dp,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }

        if (useStatusBarsPadding) {
            StatusBarScrollScrim(
                scrollableState = listState,
                topInset = topInset,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }

        JournalExpandableFab(
            expanded = fabExpanded,
            onExpandedChange = {
                fabExpanded = it
                if (it) clearChartAction()
            },
            onTypeSelected = { type ->
                onAddJournalEntry(
                    journalQuickAddTimestamp(selectedPointTimestamp, System.currentTimeMillis(), quickAddAlwaysNow),
                    type,
                    selectedDisplayGlucose.takeIf { type == JournalEntryType.FINGERSTICK && !quickAddAlwaysNow },
                    null
                )
            },
            modifier = Modifier.align(Alignment.BottomEnd)
        )
    }
}

/**
 * Timestamp seed for quick-add entries created without an explicit chart selection.
 * Tapping "+" means "log something happening now"; the last known reading or journal
 * entry can lag minutes behind wall clock (e.g. right after resume, before the data
 * flows re-emit) and must never seed the entry. Backdating stays an explicit act:
 * selecting a chart point or using the timeline/long-press menus.
 *
 * [alwaysNow] is the opt-in journal setting: the "+" button seeds wall-clock now
 * even while a chart point is selected — a selection can silently outlive a resume
 * or tab switch, and users who only ever log in the moment never want it as a seed.
 * Backdating then goes through the editor's time field or the chart/timeline menus.
 */
internal fun journalQuickAddTimestamp(
    selectedPointTimestamp: Long?,
    nowMillis: Long,
    alwaysNow: Boolean = false
): Long =
    if (alwaysNow) nowMillis else selectedPointTimestamp ?: nowMillis

@Composable
private fun JournalHeader(
    onOpenFoodLibrary: () -> Unit,
    onOpenInsulinLibrary: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 24.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.journal_title),
            modifier = Modifier
                .weight(1f)
                .padding(start = 16.dp),
            style = MaterialTheme.typography.displaySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButtonTooltip(stringResource(R.string.journal_food_library)) {
                IconButton(onClick = onOpenFoodLibrary, modifier = Modifier.size(40.dp), shapes = IconButtonDefaults.shapes()) {
                    Icon(
                        imageVector = Symbols.RestaurantFilled,
                        contentDescription = stringResource(R.string.journal_food_library),
                        tint = journalTypeColor(JournalEntryType.CARBS)
                    )
                }
            }
            if (LocalJournalInsulinUi.current.enabled) {
                IconButtonTooltip(stringResource(R.string.journal_insulin_library)) {
                    IconButton(onClick = onOpenInsulinLibrary, modifier = Modifier.size(40.dp), shapes = IconButtonDefaults.shapes()) {
                        Icon(
                            imageVector = Symbols.VaccinesFilled,
                            contentDescription = stringResource(R.string.journal_insulin_library),
                            tint = journalTypeColor(JournalEntryType.INSULIN)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun JournalMetricsPanel(
    tempBasals: List<JournalEntry>,
    entries: List<JournalEntry>,
    presetsById: Map<Long, JournalInsulinPreset>,
    showEiob: Boolean
) {
    // Tick the clock so IOB/eIOB keep decaying while the screen stays open
    // (mirrors the dashboard's journalNow ticker).
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(entries) {
        nowMillis = System.currentTimeMillis()
        while (true) {
            delay(30_000L)
            nowMillis = System.currentTimeMillis()
        }
    }
    val zone = remember { ZoneId.systemDefault() }
    val startOfDayMillis = remember(nowMillis, zone) {
        LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    val todaysEntries = remember(entries, startOfDayMillis, nowMillis) {
        entries.filter { it.timestamp in startOfDayMillis..nowMillis }
    }
    val localActiveInsulin = remember(entries, presetsById, nowMillis) {
        JournalIobCalculator.buildActiveInsulinSummary(entries, presetsById, nowMillis)
    }
    // Mirrors the dashboard chip and every outbound surface. A received or
    // cleared Clone snapshot updates immediately; the ticker retires stale
    // remote state on its own.
    val iobRefreshRevision by UiRefreshBus.revision.collectAsStateWithLifecycle(initialValue = 0L)
    val remoteInsulin = remember(nowMillis, iobRefreshRevision) {
        RemoteIobSnapshot.fresh(nowMillis)
    }
    val activeInsulin = remember(localActiveInsulin, remoteInsulin) {
        when {
            remoteInsulin == null -> localActiveInsulin
            localActiveInsulin == null && remoteInsulin.iobUnits < 0.005f -> null
            else -> (localActiveInsulin ?: JournalActiveInsulinSummary(0, 0f, 0, null)).copy(
                iobUnits = remoteInsulin.iobUnits,
                eiobUnits = remoteInsulin.eiobUnits.takeIf { it.isFinite() }
                    ?: localActiveInsulin?.eiobUnits ?: 0f
            )
        }
    }
    val activeInsulinFromRemote = remoteInsulin != null && activeInsulin != null
    val cobGrams = rememberJournalCob(nowMillis, entries)
    val iobUnits = activeInsulin?.iobUnits?.coerceAtLeast(0f) ?: 0f
    val eiobUnits = activeInsulin?.eiobUnits?.coerceAtLeast(0f) ?: 0f
    val activeUntilFormatter = rememberDisplayDateFormat(dateSkeleton = "")
    val quantityLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val eiobText = if (showEiob) {
        stringResource(R.string.journal_metric_eiob, formatJournalIob(eiobUnits, quantityLocale))
    } else {
        null
    }
    val untilText = activeInsulin?.activeUntil?.let { endingAt ->
        stringResource(R.string.journal_active_insulin_until, activeUntilFormatter.format(Date(endingAt)))
    }
    val activeInsulinDetail = if (activeInsulin == null) {
        stringResource(R.string.journal_no_active_insulin)
    } else {
        listOfNotNull(eiobText, untilText).joinToString(" · ")
            .ifEmpty { stringResource(R.string.journal_active_now_percent, formatUiPercent(activeInsulin.weightedActivityPercent.toFloat())) }
    }
    val foodToday = todaysEntries
        .filter { it.type == JournalEntryType.CARBS }
        .sumOf { (it.amount ?: 0f).toDouble() }
        .toFloat()
    val insulinToday = todaysEntries
        .filter { it.type == JournalEntryType.INSULIN }
        .sumOf { (it.amount ?: 0f).toDouble() }
        .toFloat()
    val activityMinutesToday = todaysEntries
        .filter { it.type == JournalEntryType.ACTIVITY }
        .sumOf { (it.durationMinutes ?: 0).toInt() }

    val showInsulin = LocalJournalInsulinUi.current.showMetrics(
        hasInsulinToday = todaysEntries.any { it.type == JournalEntryType.INSULIN },
        tempBasals = tempBasals,
        today = startOfDayMillis..nowMillis,
        localIob = localActiveInsulin?.iobUnits ?: 0f,
        remoteIob = remoteInsulin?.iobUnits ?: 0f
    )
    @Composable
    fun androidx.compose.foundation.layout.RowScope.ActivityCard() {
        JournalMetricCard(
            title = stringResource(R.string.journal_metric_activity_today),
            value = stringResource(R.string.minutes_short_format, activityMinutesToday),
            detail = stringResource(R.string.journal_type_activity),
            icon = Symbols.DirectionsRunFilled,
            type = JournalEntryType.ACTIVITY,
            modifier = Modifier.weight(1f)
        )
    }

    var iobDetailsExpanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showInsulin) {
                JournalMetricCard(
                    title = stringResource(R.string.journal_metric_iob),
                    value = stringResource(R.string.unit_insulin_value, formatJournalIob(iobUnits, quantityLocale)),
                    detail = activeInsulinDetail,
                    icon = Symbols.VaccinesFilled,
                    type = JournalEntryType.INSULIN,
                    modifier = Modifier.weight(1f),
                    onClick = if (activeInsulin != null) {
                        { iobDetailsExpanded = !iobDetailsExpanded }
                    } else {
                        null
                    }
                )
            }
            JournalMetricCard(
                title = stringResource(R.string.journal_type_food),
                value = stringResource(
                    R.string.unit_carbs_value,
                    formatJournalMetric(foodToday, wholeNumber = true, locale = quantityLocale)
                ),
                detail = listOfNotNull(
                    cobGrams?.let { grams ->
                        stringResource(
                            R.string.journal_cob_value,
                            stringResource(R.string.unit_carbs_value, formatJournalMetric(grams, locale = quantityLocale))
                        )
                    },
                    stringResource(
                        R.string.journal_events_today,
                        todaysEntries.count { it.type == JournalEntryType.CARBS }
                    )
                ).joinToString(" · "),
                icon = Symbols.RestaurantFilled,
                type = JournalEntryType.CARBS,
                modifier = Modifier.weight(1f)
            )
            if (!showInsulin) ActivityCard()
        }
        AnimatedVisibility(visible = showInsulin && iobDetailsExpanded && activeInsulin != null) {
            activeInsulin?.let { summary ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = journalTypeSelectedContainerColor(
                        JournalEntryType.INSULIN,
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    ).copy(alpha = 0.68f)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = buildString {
                                append(
                                    stringResource(
                                        R.string.journal_iob_expanded,
                                        formatJournalIob(summary.iobUnits.coerceAtLeast(0f), quantityLocale)
                                    )
                                )
                                if (showEiob) {
                                    append(" · ")
                                    append(
                                        stringResource(
                                            R.string.journal_eiob_expanded,
                                            formatJournalIob(summary.eiobUnits.coerceAtLeast(0f), quantityLocale)
                                        )
                                    )
                                }
                            },
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(
                                R.string.journal_active_insulin_summary,
                                summary.activeEntryCount,
                                formatJournalDose(summary.totalUnits, quantityLocale),
                                formatUiPercent(summary.weightedActivityPercent.toFloat())
                            ),
                            style = MaterialTheme.typography.titleSmall
                        )
                        summary.activeUntil?.let { endingAt ->
                            Text(
                                text = stringResource(
                                    R.string.journal_active_insulin_until,
                                    activeUntilFormatter.format(Date(endingAt))
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (activeInsulinFromRemote) {
                            Text(
                                text = stringResource(R.string.journal_iob_source_remote),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
        if (showInsulin) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JournalMetricCard(
                    title = stringResource(R.string.journal_metric_insulin_today),
                    value = stringResource(R.string.unit_insulin_value, formatJournalDose(insulinToday, quantityLocale)),
                    detail = stringResource(R.string.journal_type_insulin),
                    icon = Symbols.VaccinesFilled,
                    type = JournalEntryType.INSULIN,
                    modifier = Modifier.weight(1f)
                )
                ActivityCard()
            }
        }
    }
}

@Composable
private fun JournalMetricCard(
    title: String,
    value: String,
    detail: String,
    icon: ImageVector,
    type: JournalEntryType,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val tint = journalTypeColor(type)
    Surface(
        onClick = onClick ?: {},
        enabled = onClick != null,
        modifier = modifier.heightIn(min = 74.dp),
        shape = RoundedCornerShape(16.dp),
        color = journalTypeSelectedContainerColor(
            type,
            MaterialTheme.colorScheme.surfaceContainerHighest
        ).copy(alpha = 0.68f),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                modifier = Modifier.size(34.dp),
                shape = RoundedCornerShape(12.dp),
                color = tint.copy(alpha = 0.18f)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMediumEmphasized.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun JournalTypeFilter(
    includeInsulin: Boolean,
    includeBloodPressure: Boolean,
    selectedTypes: List<JournalEntryType>,
    onToggle: (JournalEntryType) -> Unit
) {
    val selectedContainerBase = MaterialTheme.colorScheme.surfaceContainerHigh
    val selectedContentColor = MaterialTheme.colorScheme.onSurface
    val unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f)
    val unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
    val baseTypes = if (includeBloodPressure) {
        JournalEntryType.displayRowTypes
    } else {
        JournalEntryType.journalRowTypes
    }
    ConnectedButtonGroup(
        options = if (includeInsulin) baseTypes else baseTypes - JournalEntryType.INSULIN,
        selectedOptions = selectedTypes,
        multiSelect = true,
        onOptionSelected = onToggle,
        label = { },
        icon = { it.journalActionIcon() },
        iconOnly = true,
        modifier = Modifier.fillMaxWidth(),
        itemHeight = 44.dp,
        spacing = 3.dp,
        selectedContainerColorFor = { type ->
            journalTypeSelectedContainerColor(type, selectedContainerBase)
        },
        selectedContentColorFor = { selectedContentColor },
        iconTint = { type, _ -> journalTypeColor(type) },
        unselectedContainerColor = unselectedContainerColor,
        unselectedContentColor = unselectedContentColor
    )
}

private fun buildJournalSections(
    entries: List<JournalEntry>,
    points: List<GlucosePoint>,
    anchors: Map<Long, JournalGlucoseAnchor>?,
    locale: Locale,
    timeZone: java.util.TimeZone,
): List<JournalDateSection> {
    if (entries.isEmpty()) return emptyList()
    val formatter = createDisplayDateFormat("MMMd", null, locale, timeZone)
    val zone = ZoneId.systemDefault()
    val items = entries
        .groupBy { it.timestamp }
        .map { (timestamp, groupedEntries) ->
            val anchor = anchors?.get(timestamp)
            val point = if (anchors != null) anchor?.point else findClosestPoint(points, timestamp)
            JournalLedgerItem(
                timestamp = timestamp,
                entries = groupedEntries.sortedByDescending { it.timestamp },
                point = point,
                trendHistory = when {
                    point == null -> emptyList()
                    anchors != null -> anchor?.trendHistory.orEmpty()
                    else -> rowTrendHistory(points, point.timestamp)
                }
            )
        }
        .sortedByDescending { it.timestamp }
    // Keys are unique across the whole list, not per section: LazyColumn requires it.
    val keys = uniqueRowKeys(items.map { "${it.timestamp}-${it.entries.joinToString(",") { entry -> entry.id.toString() }}" })
    return items
        .foldIndexed(mutableListOf<JournalDateSectionBuilder>()) { index, sections, item ->
            val date = Instant.ofEpochMilli(item.timestamp).atZone(zone).toLocalDate()
            val section = sections.lastOrNull()?.takeIf { it.date == date }
                ?: JournalDateSectionBuilder(
                    date = date,
                    label = formatter.format(Date(item.timestamp))
                ).also(sections::add)
            section.items.add(item)
            section.keys.add(keys[index])
            sections
        }
        .map { builder ->
            JournalDateSection(
                date = builder.date,
                label = builder.label,
                items = builder.items.toList(),
                keys = builder.keys.toList()
            )
        }
}

private fun findClosestPoint(
    points: List<GlucosePoint>,
    timestamp: Long,
    maxDistanceMillis: Long = 20L * 60L * 1000L
): GlucosePoint? {
    if (points.isEmpty()) return null
    val insertionIndex = points.binarySearchBy(timestamp) { it.timestamp }
        .let { if (it >= 0) it else (-it - 1) }
        .coerceIn(0, points.lastIndex)
    var closestPoint: GlucosePoint? = null
    var closestDistance = Long.MAX_VALUE
    for (candidateIndex in maxOf(0, insertionIndex - 1)..minOf(points.lastIndex, insertionIndex + 1)) {
        val candidate = points[candidateIndex]
        val distance = kotlin.math.abs(candidate.timestamp - timestamp)
        if (distance < closestDistance) {
            closestPoint = candidate
            closestDistance = distance
        }
    }
    return closestPoint.takeIf { closestDistance <= maxDistanceMillis }
}

/** Doses are entered in 0.1 U or finer steps, so a total keeps its decimals (10.5 stays 10.5). */
internal fun formatJournalDose(value: Float, locale: Locale = Locale.getDefault()): String =
    java.text.DecimalFormat("0.##", java.text.DecimalFormatSymbols(locale)).format(value.toDouble())

/** Insulin on board is a small fractional quantity; one decimal at every size, never whole units. */
internal fun formatJournalIob(value: Float, locale: Locale = Locale.getDefault()): String =
    String.format(locale, "%.1f", value)

private fun formatJournalMetric(value: Float, wholeNumber: Boolean = false, locale: Locale): String {
    val pattern = when {
        wholeNumber -> "%.0f"
        kotlin.math.abs(value) >= 10f -> "%.0f"
        else -> "%.1f"
    }
    return String.format(locale, pattern, value)
}

private class JournalDateSectionBuilder(
    val date: LocalDate,
    val label: String,
    val items: MutableList<JournalLedgerItem> = mutableListOf(),
    val keys: MutableList<String> = mutableListOf()
)
