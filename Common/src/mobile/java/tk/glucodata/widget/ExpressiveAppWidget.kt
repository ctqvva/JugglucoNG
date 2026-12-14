package tk.glucodata.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayTrendSource
import tk.glucodata.GlucosePoint
import tk.glucodata.GlucoseUpdateBroadcaster
import tk.glucodata.MainActivity
import tk.glucodata.NotificationChartDrawer
import tk.glucodata.NotificationChartModelSource
import tk.glucodata.NotificationMultiSensorSource
import tk.glucodata.Notify
import tk.glucodata.SensorVisuals
import tk.glucodata.WidgetDisplaySource
import tk.glucodata.ui.util.GlucoseFormatter

class ExpressiveAppWidget : GlanceAppWidget() {
    private companion object {
        val CardGap = 10.dp
        val DividerHeight = 3.dp
        val DividerInset = 26.dp
        const val ChartReservedHeightDp = 122f
        const val ReadingSizeMultiplier = 1.10f
    }

    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val initialTick = ExpressiveWidgetReceiver.refreshes.value
        val initialState = withContext(Dispatchers.IO) { loadWidgetState(context) }

        provideContent {
            GlanceTheme {
                val tick by ExpressiveWidgetReceiver.refreshes.collectAsState()
                val state by produceState(initialValue = initialState, key1 = tick) {
                    if (tick != initialTick) {
                        value = withContext(Dispatchers.IO) { loadWidgetState(context) }
                    }
                }
                WidgetContent(
                    currentDisplay = state.currentDisplay,
                    unavailableText = state.unavailableText,
                    deltaText = state.deltaText,
                    history = state.history,
                    activeSensorSerial = state.activeSensorSerial,
                    viewMode = state.viewMode,
                    hasCalibration = state.hasCalibration,
                    peers = state.peers,
                    selectedSensorIds = state.selectedSensorIds,
                    peerSeries = state.peerSeries,
                    chartModel = state.chartModel
                )
            }
        }
    }

    private data class WidgetState(
        val currentDisplay: CurrentDisplaySource.Snapshot?,
        val unavailableText: String,
        val deltaText: String,
        val history: List<GlucosePoint>,
        val activeSensorSerial: String?,
        val viewMode: Int,
        val hasCalibration: Boolean,
        val peers: List<NotificationChartDrawer.ValueItem>,
        val selectedSensorIds: List<String?>,
        val peerSeries: List<NotificationChartDrawer.PeerSeries>,
        val chartModel: tk.glucodata.chart.HistoryChartModel?
    )

    private fun loadWidgetState(context: Context): WidgetState {
        val activeSensorSerial = WidgetDisplaySource.resolveActiveSensorSerial()
        val currentDisplay = WidgetDisplaySource.resolveWidgetSnapshot(preferredSensorId = activeSensorSerial)
        val start = (System.currentTimeMillis() - WidgetDisplaySource.CHART_WINDOW_MS).coerceAtLeast(0L)
        val isMmol = GlucoseFormatter.isMmolApp()
        val chartSensorSerial = currentDisplay?.sensorId ?: activeSensorSerial
        val measuredHistory = WidgetDisplaySource.loadMeasuredHistory(start, isMmol, chartSensorSerial)
        val chartHistory = DisplayTrendSource.augmentHistory(measuredHistory, currentDisplay, chartSensorSerial, start)
        val resolvedDisplay = WidgetDisplaySource.resolveDisplaySnapshot(currentDisplay, chartHistory, activeSensorSerial)
        val viewMode = resolvedDisplay?.viewMode ?: WidgetDisplaySource.resolveViewMode(activeSensorSerial)
        val dataState = WidgetDisplaySource.resolveDataState(resolvedDisplay, chartHistory, activeSensorSerial)
        val hasCalibration = WidgetDisplaySource.hasCalibration(activeSensorSerial, viewMode)
        if (dataState.isFresh) {
            GlucoseUpdateBroadcaster.armFreshnessDeadline(dataState.latestTimestampMillis)
        }
        val peerCurrents = NotificationMultiSensorSource.peerCurrents(Notify.glucosetimeout, activeSensorSerial)
        peerCurrents.forEach { it.snapshot?.let { reading ->
            GlucoseUpdateBroadcaster.armFreshnessDeadline(reading.timeMillis)
        } }
        val peerSeries = NotificationMultiSensorSource.peerSeries(peerCurrents, start, isMmol)
        val chartModel = NotificationChartModelSource.build(
            context, chartHistory, activeSensorSerial, viewMode, hasCalibration, peerSeries, start,
        )
        val latestReadingMillis = NotificationMultiSensorSource.latestReadingMillis(
            activeSensorSerial, dataState.latestTimestampMillis
        )
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val deltaText = tk.glucodata.DisplayDeltaSource.format(
            dataState.isFresh && prefs.getBoolean(tk.glucodata.DisplayDeltaSource.DASHBOARD_ENABLED, false),
            measuredHistory, chartSensorSerial, resolvedDisplay?.timeMillis ?: 0L, viewMode,
            isMmol,
            prefs.getInt(tk.glucodata.DisplayDeltaSource.INTERVAL, tk.glucodata.GlucoseDelta.DEFAULT_INTERVAL_MINUTES),
            System.currentTimeMillis(), Notify.glucosetimeout
        )
        return WidgetState(
            currentDisplay = resolvedDisplay?.takeIf { dataState.isFresh },
            unavailableText = WidgetDisplaySource.unavailableValue(context, latestReadingMillis),
            deltaText = deltaText,
            history = chartHistory,
            activeSensorSerial = activeSensorSerial,
            viewMode = viewMode,
            hasCalibration = hasCalibration,
            peers = WidgetDisplaySource.peerValueItems(context, peerCurrents),
            selectedSensorIds = listOf(activeSensorSerial) + peerCurrents.map { it.sensorId },
            peerSeries = peerSeries,
            chartModel = chartModel
        )
    }

    @Composable
    private fun WidgetContent(
        currentDisplay: CurrentDisplaySource.Snapshot?,
        unavailableText: String,
        deltaText: String,
        history: List<GlucosePoint>,
        activeSensorSerial: String?,
        viewMode: Int,
        hasCalibration: Boolean,
        peers: List<NotificationChartDrawer.ValueItem>,
        selectedSensorIds: List<String?>,
        peerSeries: List<NotificationChartDrawer.PeerSeries>,
        chartModel: tk.glucodata.chart.HistoryChartModel?
    ) {
        val context = LocalContext.current
        val size = LocalSize.current
        val prefs = remember(context) {
            context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        }

        val isMmol = GlucoseFormatter.isMmolApp()
        val fontSize = prefs.getFloat("notification_font_size", 1.0f) * ReadingSizeMultiplier
        val fontWeight = prefs.getInt("notification_font_weight", 400)
        val useSystemFont = prefs.getInt("notification_font_family", 0) == 1
        val showArrow = prefs.getBoolean("notification_show_arrow", true)
        val arrowScale = prefs.getFloat("notification_arrow_size", 1.0f)

        val displayValue = currentDisplay?.primaryValue ?: 0f
        val sensorColorRevision by SensorVisuals.colorRevision.collectAsState()
        val glucoseColor = remember(context, displayValue, isMmol, currentDisplay?.sensorId,
            selectedSensorIds, sensorColorRevision) {
            val neutral = NotificationChartDrawer.getGlucoseColor(context, displayValue, isMmol)
            SensorVisuals.primaryValueColor(neutral, currentDisplay?.sensorId, selectedSensorIds)
        }
        val valueText = currentDisplay?.fullFormatted ?: unavailableText
        val rate = currentDisplay?.rate ?: Float.NaN
        // Keep one trend arrow at the trailing edge for a single sensor; only
        // multisensor readings need inline arrows to preserve their association.
        val inlineArrows = peers.isNotEmpty()
        val valueBitmap = remember(valueText, glucoseColor, peers, fontSize, fontWeight, useSystemFont,
            showArrow, rate, arrowScale, isMmol, currentDisplay != null, activeSensorSerial) {
            val color = if (currentDisplay != null) glucoseColor else
                NotificationChartDrawer.notificationChartPrimaryValueColor(context, null, emptyList())
            NotificationChartDrawer.drawWidgetGlucoseText(
                context, valueText, color,
                NotificationChartDrawer.notificationChartSecondaryValueColor(context),
                NotificationChartDrawer.notificationChartTertiaryValueColor(context),
                peers, fontSize, fontWeight, useSystemFont, rate, isMmol, arrowScale, showArrow && inlineArrows, color,
            )
        }

        val trailingArrow = remember(inlineArrows, showArrow, rate, isMmol, glucoseColor, arrowScale, valueBitmap.height) {
            if (!inlineArrows && showArrow && rate.isFinite()) {
                NotificationChartDrawer.drawReadingSizedArrow(
                    context, rate, isMmol, glucoseColor, arrowScale, valueBitmap.height,
                )
            } else null
        }

        val showChart = (history.size >= 2 || peerSeries.isNotEmpty()) && size.height >= 144.dp
        val density = context.resources.displayMetrics.density
        val chartBitmap = remember(history, showChart, size, isMmol, viewMode, hasCalibration, activeSensorSerial, peerSeries, chartModel) {
            if (!showChart) {
                null
            } else {
                val widthPx = ((size.width.value - 24f).coerceAtLeast(96f) * density).roundToInt()
                val heightPx = ((size.height.value - ChartReservedHeightDp).coerceAtLeast(60f) * density).roundToInt()
                NotificationChartDrawer.drawChart(
                    context, history, widthPx, heightPx, isMmol, viewMode, true, hasCalibration, true,
                    activeSensorSerial, WidgetDisplaySource.CHART_WINDOW_MS, peerSeries, chartModel,
                )
            }
        }

        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(GlanceTheme.colors.widgetBackground)
                .padding(6.dp)
                .clickable(actionStartActivity(Intent(context, MainActivity::class.java))),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            WidgetReadingHeader(
                valueBitmap,
                (listOf(valueText) + peers.map { it.text }).joinToString(" "),
                deltaText,
                trailingArrow,
            )

            if (chartBitmap != null) {
                Spacer(GlanceModifier.height(8.dp))

//                Box(
//                    modifier = GlanceModifier
//                        .fillMaxWidth()
//                        .padding(horizontal = DividerInset)
//                        .height(DividerHeight)
//                        .background(GlanceTheme.colors.onSurfaceVariant)
//                        .cornerRadius(99.dp)
//                ) {}
//
//                Spacer(GlanceModifier.height(CardGap))

                Box(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .defaultWeight()
                        .padding(top = 8.dp)
                        .background(GlanceTheme.colors.surface)
                        .cornerRadius(24.dp)
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        provider = ImageProvider(chartBitmap),
                        contentDescription = "Chart",
                        modifier = GlanceModifier.fillMaxSize(),
                        contentScale = androidx.glance.layout.ContentScale.FillBounds
                    )
                }
            }
        }
    }
}

@Composable
internal fun WidgetReadingHeader(
    valueBitmap: Bitmap,
    readingDescription: String,
    deltaText: String,
    trailingArrow: Bitmap?,
) {
    Box(
        modifier = GlanceModifier
            .fillMaxWidth()
            .height(78.dp)
            .background(GlanceTheme.colors.surface)
            .cornerRadius(24.dp)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = GlanceModifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = GlanceModifier.defaultWeight(),
                contentAlignment = Alignment.CenterStart,
            ) {
                Image(
                    provider = ImageProvider(valueBitmap),
                    contentDescription = readingDescription,
                )
            }
            if (deltaText.isNotEmpty()) {
                Text(deltaText, modifier = GlanceModifier.padding(start = 8.dp),
                    style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 14.sp),
                    maxLines = 1)
            }
            if (trailingArrow != null) {
                Image(
                    provider = ImageProvider(trailingArrow),
                    contentDescription = null,
                    modifier = GlanceModifier.padding(start = 8.dp),
                )
            }
        }
    }
}
