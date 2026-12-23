package tk.glucodata.ui.screens

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayDataState
import tk.glucodata.GlucosePoint
import tk.glucodata.Natives
import tk.glucodata.NotificationHistorySource
import tk.glucodata.NotificationMultiSensorSource
import tk.glucodata.R
import tk.glucodata.TrendAccess
import tk.glucodata.UiRefreshBus
import tk.glucodata.WearJournalSync
import tk.glucodata.data.journal.WearJournalIobDisplay
import tk.glucodata.sensorReadingAge
import tk.glucodata.ui.WearGlucoseStore
import tk.glucodata.ui.WearNavigationRow
import tk.glucodata.ui.components.TrendArrowCanvas

private const val TICK_MS = 30_000L

// Resolved for the selection's primary, not for whatever native calls current:
// with two sensors syncing the latter changed with every chunk.
private fun currentSnapshot(): CurrentDisplaySource.Snapshot? =
    runCatching {
        CurrentDisplaySource.resolveCurrent(
            preferredSensorId = tk.glucodata.ui.WearSensorSelection.resolve(),
        )
    }.getOrNull()

private fun sensorPresent(): Boolean = runCatching {
    Natives.activeSensors()?.isNotEmpty() == true
}.getOrDefault(false)

/**
 * The band colour for an alarm's value, or null while it is in range so the
 * caller keeps its own neutral tone. An alarm is worth colouring outright —
 * unlike the routine readouts, which follow the phone's value-colour setting.
 */
internal fun glucoseColor(snapshot: CurrentDisplaySource.Snapshot): Color? =
    tk.glucodata.ui.WearGlucoseColors.bandColorOrNull(snapshot.primaryValue, snapshot.isMmol)

/** The lane a view mode shows first, which is what a colour rule must judge. */
internal fun primaryLaneValue(point: GlucosePoint, viewMode: Int): Float =
    if (viewMode == 1 || viewMode == 3) {
        point.rawValue.takeIf { it.isFinite() && it > 0f } ?: point.value
    } else {
        point.value
    }

/**
 * Trend velocity for each of [rows], measured over the ~35 minutes of [history]
 * leading up to that reading — the same window the hero uses, so a row's arrow
 * and the hero's agree on the newest reading.
 *
 * The sweep itself is in tk.glucodata.TrendWindows, where it can be tested;
 * the wear source set is not on the unit-test classpath.
 */
internal fun rowVelocities(
    history: List<GlucosePoint>,
    rows: List<GlucosePoint>,
    useRaw: Boolean,
    isMmol: Boolean,
): Map<Long, Float> = tk.glucodata.TrendWindows.velocities(history, rows, useRaw, isMmol)

internal fun trendArrow(rate: Float): String = runCatching {
    when (Natives.getxDripTrendName(rate)) {
        "DoubleUp" -> "↑↑"
        "SingleUp" -> "↑"
        "FortyFiveUp" -> "↗"
        "Flat" -> "→"
        "FortyFiveDown" -> "↘"
        "SingleDown" -> "↓"
        "DoubleDown" -> "↓↓"
        else -> ""
    }
}.getOrDefault("")

@Composable
fun MainScreen(
    onOpenSettings: () -> Unit,
    onOpenSensor: () -> Unit,
    onOpenReadings: () -> Unit,
    onOpenCalibrations: () -> Unit,
    onOpenJournal: () -> Unit = {},
    onCalibrateReading: (GlucosePoint) -> Unit = {},
    onAddJournalAt: ((GlucosePoint) -> Unit)? = null,
) {
    var snapshot by remember { mutableStateOf(currentSnapshot()) }
    var revision by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var chartRangeIndex by remember { mutableIntStateOf(DEFAULT_DASHBOARD_RANGE_INDEX) }
    var chartOwnsDrag by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        WearGlucoseStore.start()
        launch {
            UiRefreshBus.revision.collect {
                revision = it
                snapshot = currentSnapshot()
                now = System.currentTimeMillis()
            }
        }
        while (true) { delay(TICK_MS); snapshot = currentSnapshot(); now = System.currentTimeMillis() }
    }

    // Readings come from the shared snapshot: the home list used to run its own
    // main-thread history read on every refresh, on top of the chart's.
    val storeSnapshot by WearGlucoseStore.snapshot.collectAsState()
    val isMmol = storeSnapshot.isMmol
    val viewMode = storeSnapshot.viewMode
    val recent = remember(storeSnapshot) { WearGlucoseStore.recent(count = 6) }
    val newestReading = recent.firstOrNull()
    val deltaContext = LocalContext.current
    val deltaSettings = remember(deltaContext) { tk.glucodata.settings.DisplayDeltaSettings(deltaContext) }
    val deltaState by deltaSettings.state.collectAsState(tk.glucodata.settings.DisplayDeltaSettings.State())
    val showDelta = deltaState.wearEnabled
    val deltaText by androidx.compose.runtime.key(storeSnapshot, deltaState, isMmol) {
        androidx.compose.runtime.produceState("") {
            value = ""
            if (showDelta && newestReading != null && !storeSnapshot.sensorId.isNullOrBlank()) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val history = NotificationHistorySource.getDisplayHistory(
                        newestReading.timestamp - 20 * 60_000L, isMmol, storeSnapshot.sensorId
                    )
                    tk.glucodata.DisplayDeltaSource.format(
                        true, history, storeSnapshot.sensorId, newestReading.timestamp, viewMode, isMmol,
                        deltaState.intervalMinutes,
                        System.currentTimeMillis(), tk.glucodata.Notify.glucosetimeout
                    )
                }
            }
        }
    }
    // One pass over the shared history gives every row its own arrow, instead of
    // each row walking the snapshot again on the main thread.
    val velocities = remember(storeSnapshot, recent, isMmol) {
        rowVelocities(storeSnapshot.readings, recent, storeSnapshot.isRawMode, isMmol)
    }
    val rowPeers = remember(storeSnapshot, recent, isMmol) {
        readingPeers(recent, storeSnapshot.peers, isMmol)
    }
    val primaryIdentity = remember(storeSnapshot.sensorId, storeSnapshot.peers) {
        if (storeSnapshot.peers.isEmpty()) null
        else tk.glucodata.ui.WearSensorSelection.colorOf(storeSnapshot.sensorId)
    }
    // The other shown sensors' newest readings, for the hero's peer chips.
    val peerReadings = remember(storeSnapshot, isMmol, now / TICK_MS) {
        peerReadings(storeSnapshot.peers, isMmol, now)
    }

    val journal by WearJournalSync.journal.collectAsState()
    val journalSettings = remember(deltaContext) { WearJournalChartSettings(deltaContext) }
    val showJournal by journalSettings.visible.collectAsState(journalSettings.current())
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val journalActivity = remember(journal, showJournal, now / 60_000L, locale) {
        if (!showJournal || !journal.enabled || journal.entries.none {
                !it.pending && it.type in WearJournalSync.TYPE_INSULIN..WearJournalSync.TYPE_CARBS
            }) null
        else WearJournalIobDisplay.activeOnly(journal, System.currentTimeMillis(), locale)
            .takeUnless { it.isEmpty }
    }

    ScreenScaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            contentPadding = PaddingValues(top = 34.dp, bottom = 28.dp),
            userScrollEnabled = !chartOwnsDrag,
        ) {
            item {
                val snap = snapshot
                val status = DisplayDataState.resolve(
                    sensorPresent = sensorPresent() || snap != null || newestReading != null,
                    currentTimestampMillis = newestReading?.timestamp ?: 0L,
                    latestHistoryTimestampMillis = 0L,
                    nowMillis = now,
                )
                // The chart IS the first screen: it takes the entire viewport
                // and the hero floats over it instead of stacking above.
                Box(Modifier.fillParentMaxHeight(0.86f).fillMaxWidth()) {
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    // Where the hero actually ends, measured rather than guessed,
                    // so the scrub chip butts straight against it instead of
                    // landing over the curve at a hand-tuned offset.
                    var heroBottom by remember { mutableStateOf(HERO_TOP_OFFSET) }
                    InteractiveWearChartPanel(
                        initialRangeIndex = DEFAULT_DASHBOARD_RANGE_INDEX,
                        requestInitialFocus = false,
                        rangeIndexOverride = chartRangeIndex,
                        showRangeOverlay = true,
                        onRangeIndexChange = { chartRangeIndex = it },
                        onGestureOwnership = { chartOwnsDrag = it },
                        // The scrub chip acts on the reading it shows, the same
                        // way the hero and the rows act on theirs.
                        onSelectedReadingClick = onCalibrateReading,
                        headlineTopPadding = heroBottom,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (newestReading != null && status.isFresh) {
                        // Measure the value and compact totals together for the
                        // scrub chip, but do not paint one large chart scrim.
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset(y = -HERO_TOP_OFFSET)
                                .onSizeChanged {
                                    heroBottom = with(density) {
                                        (it.height.toDp() - HERO_TOP_OFFSET).coerceAtLeast(0.dp)
                                    }
                                },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            HeroWithJournalTotals(journalActivity) {
                                HeroCard(
                                    point = newestReading,
                                    isMmol = isMmol,
                                    viewMode = viewMode,
                                    stale = status.isStale,
                                    deltaText = if (showDelta && status.isFresh) deltaText else "",
                                    sensorId = storeSnapshot.sensorId,
                                    velocity = velocities[newestReading.timestamp] ?: 0f,
                                    peers = peerReadings,
                                    useJournalGutters = journalActivity != null,
                                    onClick = { onCalibrateReading(newestReading) },
                                    onPeerClick = { tk.glucodata.ui.WearSensorSelection.makePrimary(it) },
                                )
                            }
                        }
                    } else {
                        Column(
                            Modifier
                                .align(Alignment.TopCenter)
                                .onSizeChanged {
                                    heroBottom = with(density) { it.height.toDp() }
                                }
                                .padding(top = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Column(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.65f))
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    when {
                                        status.isStale && peerReadings.isNotEmpty() ->
                                            NotificationMultiSensorSource.UNAVAILABLE_VALUE + " " +
                                                sensorReadingAge(now, status.latestTimestampMillis).format(LocalContext.current)
                                        status.isStale -> tk.glucodata.Notify.staleReadingStatus(status.latestTimestampMillis)
                                        status.kind == DisplayDataState.Kind.NO_SENSOR -> stringResource(R.string.no_sensor_title)
                                        else -> stringResource(R.string.nodata)
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center,
                                )
                                if (peerReadings.isNotEmpty()) {
                                    HeroPeerStrip(
                                        peers = peerReadings,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                        onPeerClick = { tk.glucodata.ui.WearSensorSelection.makePrimary(it) },
                                    )
                                }
                            }
                            journalActivity?.let { HeroJournalTotals(it) }
                        }
                    }
                }
            }
            if (recent.isNotEmpty()) {
                items(recent, key = { it.timestamp }) { point ->
                    ReadingRow(
                        point = point,
                        isMmol = isMmol,
                        viewMode = viewMode,
                        velocity = velocities[point.timestamp] ?: 0f,
                        peers = rowPeers[point.timestamp].orEmpty(),
                        primaryColorArgb = primaryIdentity,
                        // Tapping a reading acts on that reading, as on the
                        // phone: it calibrates against it, or edits the
                        // calibration it already carries.
                        onClick = { onCalibrateReading(point) },
                        onAddJournal = onAddJournalAt
                            ?.takeIf { ReadingActions.journalAvailable() }
                            ?.let { add -> { add(point) } },
                        modifier = Modifier.padding(horizontal = 18.dp),
                    )
                }
                // The phone puts History under the readings; same here.
                item {
                    Box(Modifier.padding(horizontal = 18.dp)) {
                        WearNavigationRow(stringResource(R.string.historyname), onClick = onOpenReadings)
                    }
                }
            }
            item {
                SensorCard(
                    snapshot?.sensorId,
                    revision,
                    now,
                    onOpenSensor,
                    modifier = Modifier.padding(horizontal = 18.dp),
                )
            }
            item {
                Box(Modifier.padding(horizontal = 18.dp)) {
                    WearNavigationRow(stringResource(R.string.calibration), onClick = onOpenCalibrations)
                }
            }
            // Only offered when the phone reports the journal as enabled, so the
            // row never leads to a screen that can do nothing.
            if (ReadingActions.journalAvailable()) {
                item {
                    Box(Modifier.padding(horizontal = 18.dp)) {
                        WearNavigationRow(stringResource(R.string.journal_title), onClick = onOpenJournal)
                    }
                }
            }
            item {
                Box(Modifier.padding(horizontal = 18.dp)) {
                    WearNavigationRow(stringResource(R.string.settings), onClick = onOpenSettings)
                }
            }
        }
    }
}

@Composable
private fun SensorCard(
    sensorId: String?,
    revision: Long,
    now: Long,
    onOpenSensor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val id = sensorId
        ?: runCatching { Natives.lastsensorname() }.getOrNull().takeUnless { it.isNullOrEmpty() }
        ?: return
    val sensor = remember(id, now / 60_000L) { loadWearSensorPresentation(id, now) }
    // Keep the 30-day history lookup inside loadWearSensorPresentation on its
    // 1-minute cadence, while refreshing the label immediately when WearPrefsSync
    // or a live BLE name update bumps UiRefreshBus.revision.
    val displayName = remember(id, revision, sensor.displayName) {
        tk.glucodata.SensorDisplayName.resolve(id)
    }
    val progressColor = when {
        (sensor.lifecycleProgress ?: 0f) >= 0.95f -> MaterialTheme.colorScheme.error
        (sensor.lifecycleProgress ?: 0f) >= 0.80f -> MaterialTheme.colorScheme.tertiary
        else -> Color(0xFF66BB6A)
    }
    val edgeTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val signalText = sensor.rssi?.let { "$it dBm" }
        ?: compactReadingAge(sensor.lastReadingMs, now)
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .drawBehind {
                val edgeWidth = 5.dp.toPx()
                drawRect(edgeTrackColor, size = Size(edgeWidth, size.height))
                sensor.lifecycleProgress?.let { progress ->
                    val fillHeight = size.height * progress.coerceIn(0f, 1f)
                    drawRect(
                        progressColor,
                        topLeft = Offset(0f, size.height - fillHeight),
                        size = Size(edgeWidth, fillHeight),
                    )
                }
            }
            .clickable(onClick = onOpenSensor)
            .padding(start = 17.dp, end = 13.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                displayName,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            sensor.dayValueText.takeIf { it.isNotEmpty() }?.let { dayValue ->
                Text(
                    stringResource(R.string.wear_sensor_day_format, dayValue),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            signalText?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReadingRow(
    point: GlucosePoint,
    isMmol: Boolean,
    viewMode: Int,
    velocity: Float,
    onClick: () -> Unit,
    peers: List<WearReadingPeer> = emptyList(),
    primaryColorArgb: Int? = null,
    onAddJournal: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val formatter = remember(context) { DateFormat.getTimeFormat(context) }
    val action = remember(point.timestamp) { ReadingActions.resolve(point.timestamp) }
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    formatter.format(Date(point.timestamp)),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Sits just right of the time, where the phone's rows put it:
                // the row calibrates, the "+" logs against that reading.
                if (onAddJournal != null) {
                    Box(
                        Modifier
                            .padding(start = 4.dp)
                            .size(20.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable(onClick = onAddJournal),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "+",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            // A reading that already carries a calibration shows it, so tapping
            // is understood as editing rather than adding another.
            if (action.hasCalibration) {
                Text(
                    formatWearGlucose(
                        if (isMmol) action.calibrationUserValueMgdl / 18.0182f
                        else action.calibrationUserValueMgdl,
                        isMmol,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        ReadingValues(point, viewMode, isMmol, velocity, peers, primaryColorArgb)
    }
}

/**
 * A reading rendered in the sensor's view mode: the auto lane, the raw lane, or
 * both as "4,4 · 3,1" with the secondary lane subdued, exactly as the phone
 * draws it. Values arrive from [tk.glucodata.ui.WearGlucoseStore] already
 * calibrated, so no correction is applied a second time here.
 */
@Composable
internal fun WearGlucoseValue(
    point: GlucosePoint,
    isMmol: Boolean,
    viewMode: Int,
    style: androidx.compose.ui.text.TextStyle,
    primaryColor: Color,
    modifier: Modifier = Modifier,
) {
    val dvs = remember(point.timestamp, point.value, point.rawValue, viewMode, isMmol) {
        tk.glucodata.ui.DisplayValueResolver.resolve(
            autoValue = point.value,
            rawValue = point.rawValue,
            viewMode = viewMode,
            isMmol = isMmol,
        )
    }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
    Text(
        text = tk.glucodata.ui.buildGlucoseString(
            dvs = dvs,
            primaryColor = primaryColor,
            secondaryColor = secondary,
            unitColor = secondary.copy(alpha = 0.6f),
            tertiaryColor = secondary.copy(alpha = 0.55f),
        ),
        // Time, value and arrow have to share a narrow round screen; wrapping a
        // two-lane value onto a second line would break the row's rhythm.
        style = style,
        maxLines = 1,
        modifier = modifier,
    )
}

/**
 * Row-sized style for a reading. A second lane roughly doubles the width the
 * value needs, so the dual modes step down one size rather than crowd out the
 * arrow; a single lane keeps the row's usual [singleLane] size.
 */
@Composable
internal fun readingValueStyle(
    viewMode: Int,
    singleLane: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium,
    dualLane: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
): androidx.compose.ui.text.TextStyle =
    if (viewMode == 2 || viewMode == 3) dualLane else singleLane

/** How far the hero is lifted above the chart's top edge. */
internal val HERO_TOP_OFFSET = 18.dp

/** Inline the common two-sensor case without truncating wide raw/auto or large-font layouts. */
internal fun heroFitsInline(screenWidthDp: Int, fontScale: Float, peerCount: Int, hasExtraLane: Boolean): Boolean =
    peerCount == 1 && !hasExtraLane && screenWidthDp / fontScale.coerceAtLeast(1f) >= 176f

@Composable
internal fun HeroCard(
    point: GlucosePoint,
    isMmol: Boolean,
    viewMode: Int,
    stale: Boolean,
    sensorId: String?,
    velocity: Float,
    peers: List<PeerReading> = emptyList(),
    deltaText: String = "",
    useJournalGutters: Boolean = false,
    onClick: (() -> Unit)? = null,
    onPeerClick: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val primaryValue = remember(point.value, point.rawValue, viewMode) {
        primaryLaneValue(point, viewMode)
    }
    val neutral = MaterialTheme.colorScheme.onSurface
    val identity = Color(tk.glucodata.SensorVisuals.primaryValueColor(
        neutral.toArgb(), sensorId, tk.glucodata.ui.WearSensorSelection.selected(),
    ))
    val valueColor = if (stale) MaterialTheme.colorScheme.onSurfaceVariant else
        if (tk.glucodata.ui.WearGlucoseColors.valueRangeColorsEnabled())
            tk.glucodata.ui.WearGlucoseColors.valueColor(primaryValue, isMmol, neutral)
        else identity
    val scrim = MaterialTheme.colorScheme.background.copy(alpha = 0.60f)
    val tint = tk.glucodata.ui.WearGlucoseColors.heroTint(primaryValue, isMmol, isFresh = !stale)
    val background = tint?.let { (tone, fraction) ->
        androidx.compose.ui.graphics.lerp(scrim, tone.copy(alpha = scrim.alpha), fraction)
    } ?: scrim
    val dvs = remember(point.timestamp, point.value, point.rawValue, viewMode, isMmol) {
        tk.glucodata.ui.DisplayValueResolver.resolve(
            autoValue = point.value,
            rawValue = point.rawValue,
            viewMode = viewMode,
            isMmol = isMmol,
        )
    }
    val extraLanes = listOfNotNull(dvs.secondaryStr, dvs.tertiaryStr)
    val inlinePeer = heroFitsInline(
        androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp,
        androidx.compose.ui.platform.LocalDensity.current.fontScale,
        peers.size,
        extraLanes.isNotEmpty() || peers.any { it.secondaryStr != null },
    )
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(background)
            .padding(
                horizontal = when {
                    inlinePeer -> 8.dp
                    useJournalGutters && peers.isEmpty() && extraLanes.isEmpty() -> 0.dp
                    else -> 12.dp
                },
                vertical = 2.dp,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                // Clip the press indication to the reading, not to a rectangle
                // over the entire hero. The peer remains an independent target.
                modifier = if (onClick != null) Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onClick)
                    .padding(horizontal = 3.dp).heightIn(min = 40.dp)
                else Modifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    dvs.primaryStr,
                    style = MaterialTheme.typography.displayLarge.copy(
                        fontSize = if (inlinePeer) 34.sp else 44.sp,
                        lineHeight = if (inlinePeer) 40.sp else 52.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = valueColor,
                    maxLines = 1,
                )
                if (extraLanes.isNotEmpty()) {
                    Column(
                        Modifier.padding(start = 5.dp),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        extraLanes.forEachIndexed { index, lane ->
                            Text(
                                lane,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                    .copy(alpha = if (index == 0) 0.85f else 0.6f),
                                maxLines = 1,
                            )
                        }
                    }
                }
                TrendArrowCanvas(
                    velocity = velocity,
                    pulseKey = point.timestamp,
                    modifier = Modifier.size(if (inlinePeer) 22.dp else 28.dp).padding(start = 4.dp),
                    color = valueColor,
                )
            }
            if (inlinePeer) {
                HeroPeerStrip(peers, neutral, onPeerClick, prominent = true)
            }
        }
        if (!stale && deltaText.isNotEmpty()) {
            Text(deltaText, style = MaterialTheme.typography.labelMedium, color = valueColor)
        }
        if (peers.isNotEmpty() && !inlinePeer) {
            HeroPeerStrip(
                peers = peers,
                contentColor = neutral,
                onPeerClick = onPeerClick,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
    }
}

private fun journalTotalLabels(activity: WearJournalIobDisplay) = listOfNotNull(
    activity.iob?.let { Triple(R.string.wear_complication_iob_short, it, R.string.unit_insulin_value) },
    activity.eiob?.let { Triple(R.string.wear_complication_eiob_short, it, R.string.unit_insulin_value) },
    activity.cob?.let { Triple(R.string.wear_complication_cob_short, it, R.string.unit_carbs_value) },
)

/** Local layout to actual screen coordinates, including ScalingLazyColumn's
 * translation and scale. The full chip rectangle must fit the round bezel. */
internal data class HeroJournalScreen(
    val originX: Float, val originY: Float, val scaleX: Float, val scaleY: Float,
    val width: Int, val height: Int, val round: Boolean,
) {
    fun contains(x: Int, y: Int, w: Int, h: Int, margin: Int): Boolean {
        val x0 = originX + x * scaleX
        val x1 = originX + (x + w) * scaleX
        val y0 = originY + y * scaleY
        val y1 = originY + (y + h) * scaleY
        val inset = margin * maxOf(scaleX, scaleY)
        if (!round) return x0 >= inset && y0 >= inset && x1 <= width - inset && y1 <= height - inset
        val dx = maxOf(kotlin.math.abs(x0 - width / 2f), kotlin.math.abs(x1 - width / 2f))
        val dy = maxOf(kotlin.math.abs(y0 - height / 2f), kotlin.math.abs(y1 - height / 2f))
        val r = minOf(width, height) / 2f - inset
        return r > 0 && dx * dx + dy * dy <= r * r
    }
}

/** Find the first safe position, moving downward rather than pushing the chart
 * away. If the stack won't fit next to the hero, use the centered fallback. */
internal fun heroJournalSideY(
    screen: HeroJournalScreen, x: Int, width: Int, height: Int,
    preferredY: Int, maxY: Int, margin: Int,
): Int? = (preferredY..maxY).firstOrNull { y -> screen.contains(x, y, width, height, margin) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeroWithJournalTotals(activity: WearJournalIobDisplay?, hero: @Composable () -> Unit) {
    val labels = activity?.let(::journalTotalLabels).orEmpty()
    if (labels.isEmpty()) {
        hero()
        return
    }
    // Place around the measured value, not around an assumed text width. On a
    // single-sensor face the side shoulders frequently have room. A wide
    // multisensor/delta/large-font hero falls back to compact chips below it.
    val round = androidx.compose.ui.platform.LocalConfiguration.current.isScreenRound
    var screen by remember(round) { mutableStateOf<HeroJournalScreen?>(null) }
    Layout(content = {
        hero()
        labels.forEach { (label, value, unit) -> JournalTotalChip(label, value, unit) }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            labels.forEach { (label, value, unit) -> JournalTotalChip(label, value, unit, inline = true) }
        }
    }, modifier = Modifier.fillMaxWidth().onGloballyPositioned { coords ->
        val origin = coords.localToRoot(Offset.Zero)
        val corner = coords.localToRoot(Offset(coords.size.width.toFloat(), coords.size.height.toFloat()))
        val root = coords.findRootCoordinates().size
        if (coords.size.width > 0 && coords.size.height > 0 && root.width > 0 && root.height > 0) {
            screen = HeroJournalScreen(
                origin.x, origin.y,
                (corner.x - origin.x) / coords.size.width,
                (corner.y - origin.y) / coords.size.height,
                root.width, root.height, round,
            )
        }
    }) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val primary = measurables.first().measure(loose)
        val chips = measurables.drop(1).dropLast(1).map { it.measure(loose) }
        val width = constraints.maxWidth
        val gap = 3.dp.roundToPx()
        val left = chips.take(if (chips.size > 1) (chips.size + 1) / 2 else 0)
        val right = chips.drop(left.size)
        fun stackWidth(stack: List<androidx.compose.ui.layout.Placeable>) = stack.maxOfOrNull { it.width } ?: 0
        fun stackHeight(stack: List<androidx.compose.ui.layout.Placeable>) =
            stack.sumOf { it.height } + gap * (stack.size - 1).coerceAtLeast(0)
        val heroX = (width - primary.width) / 2
        val leftX = heroX - gap - stackWidth(left)
        val rightX = heroX + primary.width + gap
        // Treat both shoulders as one aligned group, lowering their shared
        // center only as needed for the real circular edge. Hero scrim padding
        // is removed for single-lane journal cases, not the glucose text size.
        val leftH = stackHeight(left)
        val rightH = stackHeight(right)
        val tallest = maxOf(leftH, rightH)
        val preferredCenter = maxOf(primary.height / 2, (tallest + 1) / 2)
        val maxCenter = primary.height + 24.dp.roundToPx() - (tallest + 1) / 2
        fun fitsAt(stack: List<androidx.compose.ui.layout.Placeable>, x: Int, h: Int, center: Int): Boolean {
            if (stack.isEmpty()) return true
            val w = stackWidth(stack)
            return x >= 0 && x + w <= width && screen?.contains(
                x, center - h / 2, w, h, 4.dp.roundToPx(),
            ) == true
        }
        val center = (preferredCenter..maxCenter).firstOrNull {
            fitsAt(left, leftX, leftH, it) && fitsAt(right, rightX, rightH, it)
        }
        val leftY = center?.let { it - leftH / 2 }
        val rightY = center?.let { it - rightH / 2 }
        if (leftY != null && rightY != null) {
            val totalHeight = maxOf(primary.height, leftY + stackHeight(left), rightY + stackHeight(right))
            layout(width, totalHeight.coerceIn(constraints.minHeight, constraints.maxHeight)) {
                primary.place(heroX, 0)
                fun placeStack(stack: List<androidx.compose.ui.layout.Placeable>, centerX: Int, startY: Int) {
                    var y = startY
                    stack.forEach { chip ->
                        chip.place(centerX - chip.width / 2, y)
                        y += chip.height + gap
                    }
                }
                placeStack(left, leftX + stackWidth(left) / 2, leftY)
                placeStack(right, rightX + stackWidth(right) / 2, rightY)
            }
        } else {
            // Wide hero: a single compact horizontal row, each metric's
            // label beside its amount. Wrap only when the actual width/font
            // scale requires it. This overlay never reduces the chart.
            val y = primary.height + gap
            val row = measurables.last().measure(loose.copy(
                maxWidth = (width - 2 * 15.dp.roundToPx()).coerceAtLeast(1),
            ))
            val x = (width - row.width) / 2
            val top = screen?.let {
                heroJournalSideY(it, x, row.width, row.height, y, y + 12.dp.roundToPx(), 4.dp.roundToPx())
            } ?: y
            layout(width, (top + row.height).coerceIn(constraints.minHeight, constraints.maxHeight)) {
                primary.place((width - primary.width) / 2, 0)
                row.place(x, top)
            }
        }
    }
}

/** Journal-derived context only; neither range colour nor a dosing recommendation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeroJournalTotals(activity: WearJournalIobDisplay) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp),
    ) {
        journalTotalLabels(activity).forEach { (label, value, unit) -> JournalTotalChip(label, value, unit) }
    }
}

@Composable
private fun JournalTotalChip(label: Int, value: String, unit: Int, inline: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val amount = stringResource(unit, value)
    val ink = buildAnnotatedString {
        append(amount)
        val start = amount.indexOf(value)
        if (start >= 0) {
            addStyle(SpanStyle(color = scheme.onSurface, fontWeight = FontWeight.SemiBold),
                start, start + value.length)
        }
    }
    val chip = Modifier
        .clip(RoundedCornerShape(8.dp))
        .background(scheme.surfaceContainerHigh.copy(alpha = 0.24f))
        .padding(horizontal = 3.dp, vertical = 1.dp)
    val labelContent: @Composable () -> Unit = {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 8.sp, lineHeight = 9.sp, fontWeight = FontWeight.Normal,
            ),
            color = scheme.onSurfaceVariant.copy(alpha = 0.77f),
            maxLines = 1,
        )
    }
    val amountContent: @Composable () -> Unit = {
        Text(
            text = ink,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
            color = scheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
    if (inline) {
        Row(chip, verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            labelContent()
            amountContent()
        }
    } else {
        Column(chip, horizontalAlignment = Alignment.CenterHorizontally) {
            labelContent()
            amountContent()
        }
    }
}

/** A peer's newest reading, for a chip in the hero. */
internal data class PeerReading(
    val sensorId: String,
    val primaryStr: String,
    val secondaryStr: String?,
    val velocity: Float,
    val colorArgb: Int,
)

/**
 * The newest reading of each peer that has one inside the staleness window,
 * formatted in that peer's own view mode.
 */
internal fun peerReadings(
    peers: List<WearGlucoseStore.PeerSeries>,
    isMmol: Boolean,
    now: Long,
): List<PeerReading> = peers.mapNotNull { peer ->
    val newest = peer.readings.lastOrNull() ?: return@mapNotNull null
    if (now - newest.timestamp >= tk.glucodata.Notify.glucosetimeout) return@mapNotNull null
    val dvs = tk.glucodata.ui.DisplayValueResolver.resolve(
        autoValue = newest.value,
        rawValue = newest.rawValue,
        viewMode = peer.viewMode,
        isMmol = isMmol,
    )
    val velocity = rowVelocities(peer.readings, listOf(newest), peer.isRawMode, isMmol)[newest.timestamp] ?: 0f
    PeerReading(peer.sensorId, dvs.primaryStr, dvs.secondaryStr, velocity, peer.colorArgb)
}

/**
 * Compact per-peer chips: the tinted value (and second lane when the peer's
 * mode has one) and a small arrow. The phone's hero has the same strip,
 * and tapping a chip there makes that sensor the primary; here too.
 */
@Composable
private fun HeroPeerStrip(
    peers: List<PeerReading>,
    contentColor: Color,
    onPeerClick: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    prominent: Boolean = false,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        peers.forEach { peer ->
            val identity = Color(peer.colorArgb)
            val textColor = androidx.compose.ui.graphics.lerp(
                contentColor,
                identity,
                tk.glucodata.SensorVisuals.PEER_TEXT_BLEND,
            )
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(identity.copy(alpha = 0.14f))
                    .then(
                        onPeerClick?.let { act -> Modifier.clickable { act(peer.sensorId) } } ?: Modifier,
                    )
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    peer.primaryStr,
                    style = if (prominent) MaterialTheme.typography.titleLarge.copy(
                        fontSize = 21.sp, lineHeight = 26.sp,
                        fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum",
                    ) else MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = textColor,
                    maxLines = 1,
                )
                peer.secondaryStr?.let { secondary ->
                    Text(
                        " · $secondary",
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = textColor.copy(alpha = 0.72f),
                        maxLines = 1,
                    )
                }
                TrendArrowCanvas(
                    velocity = peer.velocity,
                    pulseKey = null,
                    modifier = Modifier.size(if (prominent) 18.dp else 12.dp).padding(start = 3.dp),
                    color = textColor,
                )
            }
        }
    }
}
