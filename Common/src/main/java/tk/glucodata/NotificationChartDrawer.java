package tk.glucodata;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.Shader;
import android.util.DisplayMetrics;
import android.graphics.Matrix;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;

public class NotificationChartDrawer {
    private static final long DEFAULT_CHART_DURATION_MS = 3 * 60 * 60 * 1000L;
    private static final String AOD_OVERLAY_SERVICE_NAME =
            "tk.glucodata.accessibility.AODOverlayService";
    private static final float DASHBOARD_PRIMARY_IDENTITY_TINT = 0.22f;
    private static final float DASHBOARD_PRIMARY_LINE_ALPHA = 1.0f;
    private static final float DASHBOARD_PRIMARY_THRESHOLD_ALPHA = 0.96f;
    private static final float DASHBOARD_PRIMARY_STROKE_SCALE = 1.12f;
    private static final float DASHBOARD_SECONDARY_LINE_ALPHA = 0.74f;
    private static final float DASHBOARD_SECONDARY_STROKE_SCALE = 0.68f;
    private static final float DASHBOARD_PEER_NEUTRAL_BLEND = 0.46f;
    private static final float DASHBOARD_PEER_LINE_ALPHA = 0.88f;
    private static final float DASHBOARD_PEER_THRESHOLD_ALPHA = 0.84f;
    private static final float DASHBOARD_PEER_EXTREME_ALPHA = 0.86f;
    private static final float DASHBOARD_PEER_AUTO_PASS_ALPHA = 1.0f;
    private static final float DASHBOARD_PEER_RAW_PASS_ALPHA = 0.82f;

    public static class PeerSeries {
        public final String sensorId;
        public final int viewMode;
        public final int color;
        public final List<GlucosePoint> points;
        /**
         * Whether this peer's own lane carries an active calibration. Decided once,
         * where the series is resolved, so the line (the chart model), its forecast
         * and the y-range all agree about it. A calibrated peer's line is its
         * calibrated value, and so is the forecast that continues it.
         */
        public final boolean hasCalibration;

        public PeerSeries(String sensorId, int viewMode, int color, List<GlucosePoint> points,
                boolean hasCalibration) {
            this.sensorId = sensorId;
            this.viewMode = viewMode;
            this.color = color;
            this.points = points != null ? points : Collections.emptyList();
            this.hasCalibration = hasCalibration;
        }
    }

    public static class ValueItem {
        public final String text;
        public final int color;
        /** Trend rate for the inline arrow; NaN when unknown. */
        public final float rate;

        public ValueItem(String text, int color) {
            this(text, color, Float.NaN);
        }

        public ValueItem(String text, int color, float rate) {
            this.text = text != null ? text : "";
            this.color = color;
            this.rate = rate;
        }
    }

    // Optional GDH-style traffic coloring of the chart line, resolved from
    // prefs at each drawChartInternal entry (single funnel for all charts).
    private static volatile boolean sTrafficLineColors = false;
    private static volatile boolean sTrafficLineDark = false;

    private static int resolveThresholdPointColor(
            float value,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            int inRangeColor,
            boolean isMmol) {
        if (sTrafficLineColors) {
            return GlucoseRangeColors.trafficColorForValue(
                    value,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    sTrafficLineDark,
                    isMmol,
                    inRangeColor);
        }
        return GlucoseRangeColors.colorForValue(
                value,
                targetLow,
                targetHigh,
                veryLowThreshold,
                veryHighThreshold,
                inRangeColor,
                false,
                isMmol);
    }

    private static void drawThresholdColoredSeries(
            Canvas canvas,
            Paint linePaint,
            List<Long> timestamps,
            List<Float> values,
            long startTime,
            long duration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            int inRangeColor) {
        drawSeries(
                canvas,
                linePaint,
                timestamps,
                values,
                startTime,
                duration,
                chartLeft,
                chartBottom,
                chartWidth,
                chartHeight,
                minY,
                yRange,
                targetLow,
                targetHigh,
                veryLowThreshold,
                veryHighThreshold,
                isMmol,
                inRangeColor,
                true,
                0,
                1f,
                1f);
    }

    private static boolean showsAuto(int viewMode) {
        return viewMode == 0 || viewMode == 2 || viewMode == 3;
    }

    private static boolean showsRaw(int viewMode) {
        return viewMode == 1 || viewMode == 2 || viewMode == 3;
    }

    private static int notificationPrimaryLineColor(boolean isDark) {
        return isDark ? 0xFFF2F0EA : 0xFF1D1B20;
    }

    private static int dashboardPrimaryLineColor(boolean isDark, String sensorId, boolean multiSensor) {
        int base = notificationPrimaryLineColor(isDark);
        if (sensorId == null || sensorId.trim().isEmpty()) {
            return base;
        }
        // A colour the user picked is the main line's colour on the dashboard —
        // toned toward the neutral token, as there — so it is here too, even for
        // a lone sensor. A hash-assigned colour only tints, and only when there
        // is a second sensor to be told apart from.
        Integer picked = SensorVisuals.colorOverrideArgb(sensorId);
        if (picked != null) {
            return SensorVisuals.blendArgb(
                    picked,
                    DashboardChartColors.onSurfaceVariant(isDark),
                    SensorVisuals.PRIMARY_TEXT_BLEND);
        }
        if (!multiSensor) {
            return base;
        }
        return SensorVisuals.blendArgb(
                base,
                SensorVisuals.colorArgb(sensorId),
                DASHBOARD_PRIMARY_IDENTITY_TINT);
    }

    private static int dashboardPrimaryIdentityColor(String sensorId, boolean multiSensor) {
        if (sensorId == null || sensorId.trim().isEmpty()) {
            return 0;
        }
        Integer picked = SensorVisuals.colorOverrideArgb(sensorId);
        if (picked != null) {
            return picked;
        }
        if (!multiSensor) {
            return 0;
        }
        return SensorVisuals.colorArgb(sensorId);
    }

    public static int notificationChartPrimaryValueColor(
            Context context,
            float value,
            boolean isMmol,
            String sensorId,
            boolean multiSensor) {
        boolean isDark = useLightOnTransparentPalette(context);
        return notificationPrimaryLineColor(isDark);
    }

    public static int notificationChartSecondaryValueColor(Context context) {
        return defaultSecondaryValueTextColor(context);
    }

    public static int notificationChartTertiaryValueColor(Context context) {
        boolean isDark = useLightOnTransparentPalette(context);
        return isDark ? 0x73FFFFFF : 0x73000000;
    }

    private static int dashboardPeerLineBase(int sensorColor, boolean isDark) {
        int neutral = DashboardChartColors.onSurfaceVariant(isDark);
        return SensorVisuals.blendArgb(sensorColor, neutral, DASHBOARD_PEER_NEUTRAL_BLEND);
    }

    private static int resolvePrimaryPointColor(
            float value,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            int inRangeColor,
            int thresholdTintColor,
            boolean isMmol,
            float lineAlpha,
            float thresholdAlpha) {
        int color = resolveThresholdPointColor(
                value,
                targetLow,
                targetHigh,
                veryLowThreshold,
                veryHighThreshold,
                inRangeColor,
                isMmol);
        boolean inRange = (color & 0x00FFFFFF) == (inRangeColor & 0x00FFFFFF);
        if (!inRange && thresholdTintColor != 0) {
            color = SensorVisuals.blendArgb(color, thresholdTintColor, DASHBOARD_PRIMARY_IDENTITY_TINT);
        }
        return withAlpha(color, inRange ? lineAlpha : thresholdAlpha);
    }

    private static int resolveSubtlePeerPointColor(
            float value,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            int sensorColor,
            boolean isMmol,
            boolean isDark,
            float passAlpha) {
        // Match the dashboard peer-trace treatment: identity color blended
        // toward onSurfaceVariant, then rendered at dashboard-like opacity.
        int toned = dashboardPeerLineBase(sensorColor, isDark);
        int thresholdColor = resolveThresholdPointColor(
                value,
                targetLow,
                targetHigh,
                veryLowThreshold,
                veryHighThreshold,
                sensorColor,
                isMmol);
        if ((thresholdColor & 0x00FFFFFF) == (sensorColor & 0x00FFFFFF)) {
            return withAlpha(toned, DASHBOARD_PEER_LINE_ALPHA * passAlpha);
        }
        boolean extreme = value <= veryLowThreshold || value >= veryHighThreshold;
        float blendFraction = extreme ? 0.58f : 0.48f;
        float alpha = (extreme ? DASHBOARD_PEER_EXTREME_ALPHA : DASHBOARD_PEER_THRESHOLD_ALPHA) * passAlpha;
        return withAlpha(GlucoseRangeColors.blend(toned, thresholdColor, blendFraction), alpha);
    }

    private static float peerPassAlpha(boolean drawRaw, boolean drawAuto, boolean rawPass) {
        if (!drawRaw || !drawAuto) {
            return DASHBOARD_PEER_AUTO_PASS_ALPHA;
        }
        return rawPass ? DASHBOARD_PEER_RAW_PASS_ALPHA : DASHBOARD_PEER_AUTO_PASS_ALPHA;
    }

    private static float notificationLineAlpha(int color, int primaryColor, int secondaryColor) {
        if (color == primaryColor) {
            return DASHBOARD_PRIMARY_LINE_ALPHA;
        }
        if (color == secondaryColor) {
            return DASHBOARD_SECONDARY_LINE_ALPHA;
        }
        return 1f;
    }

    private static float notificationThresholdAlpha(int color, int primaryColor, int secondaryColor) {
        if (color == primaryColor) {
            return DASHBOARD_PRIMARY_THRESHOLD_ALPHA;
        }
        return notificationLineAlpha(color, primaryColor, secondaryColor);
    }

    private static float notificationStrokeScale(int color, int primaryColor, int secondaryColor) {
        if (color == primaryColor) {
            return DASHBOARD_PRIMARY_STROKE_SCALE;
        }
        if (color == secondaryColor) {
            return DASHBOARD_SECONDARY_STROKE_SCALE;
        }
        return 1f;
    }

    private static void drawSubtlePeerSeries(
            Canvas canvas,
            Paint linePaint,
            List<Long> timestamps,
            List<Float> values,
            long startTime,
            long duration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            int sensorColor,
            boolean isDark,
            float passAlpha) {
        int size = Math.min(timestamps.size(), values.size());
        if (size < 2) {
            return;
        }

        long previousTimestamp = 0L;
        float previousValue = 0f;
        boolean hasPrevious = false;

        for (int index = 0; index < size; index++) {
            float currentValue = values.get(index);
            long currentTimestamp = timestamps.get(index);
            boolean valid = Float.isFinite(currentValue) && currentValue > 0.1f;
            if (!valid) {
                hasPrevious = false;
                continue;
            }

            if (hasPrevious) {
                float startX = chartLeft + ((previousTimestamp - startTime) / (float) duration) * chartWidth;
                float startY = chartBottom - ((previousValue - minY) / yRange) * chartHeight;
                float endX = chartLeft + ((currentTimestamp - startTime) / (float) duration) * chartWidth;
                float endY = chartBottom - ((currentValue - minY) / yRange) * chartHeight;
                int startColor = resolveSubtlePeerPointColor(
                        previousValue,
                        targetLow,
                        targetHigh,
                        veryLowThreshold,
                        veryHighThreshold,
                        sensorColor,
                        isMmol,
                        isDark,
                        passAlpha);
                int endColor = resolveSubtlePeerPointColor(
                        currentValue,
                        targetLow,
                        targetHigh,
                        veryLowThreshold,
                        veryHighThreshold,
                        sensorColor,
                        isMmol,
                        isDark,
                        passAlpha);
                if (startColor == endColor) {
                    linePaint.setShader(null);
                    linePaint.setColor(startColor);
                } else {
                    linePaint.setShader(new LinearGradient(
                            startX,
                            startY,
                            endX,
                            endY,
                            startColor,
                            endColor,
                            Shader.TileMode.CLAMP));
                }
                canvas.drawLine(startX, startY, endX, endY, linePaint);
                linePaint.setShader(null);
            }

            previousTimestamp = currentTimestamp;
            previousValue = currentValue;
            hasPrevious = true;
        }
    }

    private static void drawSeries(
            Canvas canvas,
            Paint linePaint,
            List<Long> timestamps,
            List<Float> values,
            long startTime,
            long duration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            int inRangeColor,
            boolean useThresholdColors,
            int thresholdTintColor,
            float lineAlpha,
            float thresholdAlpha) {
        int size = Math.min(timestamps.size(), values.size());
        if (size < 1) {
            return;
        }

        long previousTimestamp = 0L;
        float previousValue = 0f;
        boolean hasPrevious = false;
        // Whether the point currently held in previous* ever got a line drawn to or from it.
        // A reading with no neighbour close enough to join strokes nothing, so it is drawn as
        // a dot instead of vanishing — the same rule ChartLineRun applies on the Compose side,
        // and the nvgCircle the native renderer draws for a one-point run.
        boolean previousConnected = false;

        for (int index = 0; index < size; index++) {
            float currentValue = values.get(index);
            long currentTimestamp = timestamps.get(index);
            boolean valid = Float.isFinite(currentValue) && currentValue > 0.1f;
            if (!valid) {
                if (hasPrevious && !previousConnected) {
                    drawIsolatedPoint(canvas, linePaint, previousTimestamp, previousValue, startTime, duration,
                            chartLeft, chartBottom, chartWidth, chartHeight, minY, yRange, targetLow, targetHigh,
                            veryLowThreshold, veryHighThreshold, isMmol, inRangeColor, useThresholdColors,
                            thresholdTintColor, lineAlpha, thresholdAlpha);
                }
                hasPrevious = false;
                previousConnected = false;
                continue;
            }

            // A hole in the data has to look like a hole. Without this the line was drawn
            // straight across however long the sensor had been silent, so a dropout the
            // dashboard broke on read as an unremarkable stretch of glucose in the
            // notification, the widget and the AOD overlay. Same constant as the Compose
            // chart's ChartGap, so the two cannot drift apart again.
            boolean joins = hasPrevious && joinsAcross(previousTimestamp, currentTimestamp);
            if (hasPrevious && !joins) {
                if (!previousConnected) {
                    drawIsolatedPoint(canvas, linePaint, previousTimestamp, previousValue, startTime, duration,
                            chartLeft, chartBottom, chartWidth, chartHeight, minY, yRange, targetLow, targetHigh,
                            veryLowThreshold, veryHighThreshold, isMmol, inRangeColor, useThresholdColors,
                            thresholdTintColor, lineAlpha, thresholdAlpha);
                }
                hasPrevious = false;
                previousConnected = false;
            }

            if (joins) {
                float startX = chartLeft + ((previousTimestamp - startTime) / (float) duration) * chartWidth;
                float startY = chartBottom - ((previousValue - minY) / yRange) * chartHeight;
                float endX = chartLeft + ((currentTimestamp - startTime) / (float) duration) * chartWidth;
                float endY = chartBottom - ((currentValue - minY) / yRange) * chartHeight;
                if (useThresholdColors) {
                    int startColor = pointColor(previousValue, targetLow, targetHigh, veryLowThreshold,
                            veryHighThreshold, isMmol, inRangeColor, true, thresholdTintColor,
                            lineAlpha, thresholdAlpha);
                    int endColor = pointColor(currentValue, targetLow, targetHigh, veryLowThreshold,
                            veryHighThreshold, isMmol, inRangeColor, true, thresholdTintColor,
                            lineAlpha, thresholdAlpha);
                    if (startColor == endColor) {
                        linePaint.setShader(null);
                        linePaint.setColor(startColor);
                    } else {
                        linePaint.setShader(new LinearGradient(
                                startX,
                                startY,
                                endX,
                                endY,
                                startColor,
                                endColor,
                                Shader.TileMode.CLAMP));
                    }
                } else {
                    linePaint.setShader(null);
                    linePaint.setColor(lineAlpha < 1f ? withAlpha(inRangeColor, lineAlpha) : inRangeColor);
                }
                canvas.drawLine(startX, startY, endX, endY, linePaint);
                linePaint.setShader(null);
            }

            previousTimestamp = currentTimestamp;
            previousValue = currentValue;
            previousConnected = joins;
            hasPrevious = true;
        }

        if (hasPrevious && !previousConnected) {
            drawIsolatedPoint(canvas, linePaint, previousTimestamp, previousValue, startTime, duration,
                    chartLeft, chartBottom, chartWidth, chartHeight, minY, yRange, targetLow, targetHigh,
                    veryLowThreshold, veryHighThreshold, isMmol, inRangeColor, useThresholdColors,
                    thresholdTintColor, lineAlpha, thresholdAlpha);
        }
    }

    /**
     * Whether two consecutive readings are close enough in time for the line to join them.
     *
     * The same rule, from the same constant, that the Compose charts apply through
     * ui.ChartGap — so a hole reads as a hole on every surface, and the two cannot drift.
     */
    static boolean joinsAcross(long previousTimestamp, long currentTimestamp) {
        return (currentTimestamp - previousTimestamp) <= GlucoseChartGap.THRESHOLD_MS;
    }

    /** The colour one reading contributes to the line, matching the series' colouring mode. */
    private static int pointColor(
            float value,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            int inRangeColor,
            boolean useThresholdColors,
            int thresholdTintColor,
            float lineAlpha,
            float thresholdAlpha) {
        if (!useThresholdColors) {
            return lineAlpha < 1f ? withAlpha(inRangeColor, lineAlpha) : inRangeColor;
        }
        if (lineAlpha < 1f || thresholdAlpha < 1f || thresholdTintColor != 0) {
            return resolvePrimaryPointColor(
                    value,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    inRangeColor,
                    thresholdTintColor,
                    isMmol,
                    lineAlpha,
                    thresholdAlpha);
        }
        return resolveThresholdPointColor(
                value,
                targetLow,
                targetHigh,
                veryLowThreshold,
                veryHighThreshold,
                inRangeColor,
                isMmol);
    }

    /**
     * A reading with no neighbour close enough to connect to, drawn as a dot.
     *
     * Adding the gap rule above without this would have swapped one wrong picture for
     * another: a reading either side of a long silence would simply stop being drawn.
     */
    private static void drawIsolatedPoint(
            Canvas canvas,
            Paint linePaint,
            long timestamp,
            float value,
            long startTime,
            long duration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            int inRangeColor,
            boolean useThresholdColors,
            int thresholdTintColor,
            float lineAlpha,
            float thresholdAlpha) {
        float x = chartLeft + ((timestamp - startTime) / (float) duration) * chartWidth;
        float y = chartBottom - ((value - minY) / yRange) * chartHeight;
        linePaint.setShader(null);
        linePaint.setColor(pointColor(value, targetLow, targetHigh, veryLowThreshold, veryHighThreshold,
                isMmol, inRangeColor, useThresholdColors, thresholdTintColor, lineAlpha, thresholdAlpha));
        // The line paint strokes; a stroked circle of this radius would draw a ring around
        // nothing. Fill for the dot and hand the paint back as it was found.
        Paint.Style style = linePaint.getStyle();
        linePaint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(x, y, linePaint.getStrokeWidth() / 2f, linePaint);
        linePaint.setStyle(style);
    }

    private static void drawNotificationSourceSeries(
            Canvas canvas,
            Paint linePaint,
            List<Long> timestamps,
            List<Float> values,
            long startTime,
            long duration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            int inRangeColor,
            boolean useThresholdColors,
            int thresholdTintColor,
            float lineAlpha,
            float thresholdAlpha,
            float strokeScale) {
        float baseStrokeWidth = linePaint.getStrokeWidth();
        linePaint.setStrokeWidth(baseStrokeWidth * strokeScale);
        drawSeries(
                canvas,
                linePaint,
                timestamps,
                values,
                startTime,
                duration,
                chartLeft,
                chartBottom,
                chartWidth,
                chartHeight,
                minY,
                yRange,
                targetLow,
                targetHigh,
                veryLowThreshold,
                veryHighThreshold,
                isMmol,
                inRangeColor,
                useThresholdColors,
                thresholdTintColor,
                lineAlpha,
                thresholdAlpha);
        linePaint.setStrokeWidth(baseStrokeWidth);
    }

    private static long predictionLeadMillis(long durationMs) {
        long lead = (long) (durationMs * 0.18f);
        long minLead = 15L * 60L * 1000L;
        long maxLead = 35L * 60L * 1000L;
        return Math.max(minLead, Math.min(maxLead, lead));
    }

    private static int withAlpha(int color, float alpha) {
        int resolvedAlpha = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (color & 0x00FFFFFF) | (resolvedAlpha << 24);
    }

    private static int defaultSecondaryValueTextColor(Context context) {
        boolean isDark = useLightOnTransparentPalette(context);
        return isDark ? 0xB3FFFFFF : 0xB3000000;
    }

    private static int defaultTertiaryValueTextColor(Context context) {
        boolean isDark = useLightOnTransparentPalette(context);
        return isDark ? 0x80FFFFFF : 0x80000000;
    }

    private static tk.glucodata.chart.PredictionBand predictionBand(NotificationPredictionSeries series) {
        if (series.band != null) return series.band;
        NotificationPredictionPoint first = series.points.get(0);
        return new tk.glucodata.chart.PredictionBand(first.value, first.confidence, null, first.timestamp);
    }

    private static tk.glucodata.chart.PredictionBand anchorPredictionBand(
            NotificationPredictionSeries series, tk.glucodata.chart.ChartSeriesModel model,
            List<GlucosePoint> rendered, int viewMode, boolean hasCalibration,
            String sensorId, boolean ribbonEnabled) {
        NotificationPredictionPoint first = series.points.get(0);
        GlucoseUncertainty interval = null;
        boolean raw = series.kind == NotificationPredictionSeries.KIND_RAW ||
                (series.kind == NotificationPredictionSeries.KIND_CALIBRATED && (viewMode == 1 || viewMode == 3));
        boolean source = series.kind == NotificationPredictionSeries.KIND_AUTO && (hasCalibration || viewMode == 3);
        if (ribbonEnabled && !raw) {
            if (model != null) interval = model.uncertaintyAt(first.timestamp, false, source);
            else if (rendered != null) {
                GlucosePoint nearest = null;
                for (GlucosePoint point : rendered) {
                    if (point.timestamp / 60_000L != first.timestamp / 60_000L) continue;
                    if (nearest == null || Math.abs(point.timestamp - first.timestamp) < Math.abs(nearest.timestamp - first.timestamp)) nearest = point;
                }
                if (nearest != null && nearest.uncertainty != null && nearest.uncertainty.isUsable()) {
                    float center = series.kind == NotificationPredictionSeries.KIND_CALIBRATED
                            ? resolveCalibratedValue(nearest, false, sensorId) : nearest.value;
                    interval = nearest.uncertainty.shifted(center - nearest.value);
                }
            }
        }
        return new tk.glucodata.chart.PredictionBand(first.value, first.confidence, interval, first.timestamp);
    }

    private static boolean isPrimaryPrediction(NotificationPredictionSeries series, int viewMode) {
        return series.kind == NotificationPredictionSeries.KIND_CALIBRATED
                || (series.kind == NotificationPredictionSeries.KIND_RAW && (viewMode == 1 || viewMode == 3))
                || (series.kind == NotificationPredictionSeries.KIND_AUTO && (viewMode == 0 || viewMode == 2));
    }

    private static int predictionTint(
            NotificationPredictionSeries series,
            int viewMode,
            boolean hasCalibration,
            int lineColor,
            int lineColorSecondary,
            int lineColorTertiary) {
        if (series.kind == NotificationPredictionSeries.KIND_RAW) {
            if (hasCalibration && viewMode == 2) {
                return lineColorTertiary;
            }
            if (hasCalibration || viewMode == 2) {
                return lineColorSecondary;
            }
            return lineColor;
        }
        if (series.kind == NotificationPredictionSeries.KIND_AUTO) {
            if (hasCalibration && viewMode == 3) {
                return lineColorTertiary;
            }
            if (hasCalibration || viewMode == 3) {
                return lineColorSecondary;
            }
            return lineColor;
        }
        return lineColor;
    }

    private static void addSmoothedPredictionPoints(Path path, List<PointF> samples, boolean moveToFirst) {
        if (samples.isEmpty()) {
            return;
        }
        PointF first = samples.get(0);
        if (moveToFirst) {
            path.moveTo(first.x, first.y);
        } else {
            path.lineTo(first.x, first.y);
        }
        if (samples.size() == 1) {
            return;
        }
        if (samples.size() == 2) {
            PointF last = samples.get(1);
            path.lineTo(last.x, last.y);
            return;
        }
        for (int index = 1; index < samples.size() - 1; index++) {
            PointF current = samples.get(index);
            PointF next = samples.get(index + 1);
            float midX = (current.x + next.x) * 0.5f;
            float midY = (current.y + next.y) * 0.5f;
            path.quadTo(current.x, current.y, midX, midY);
        }
        PointF last = samples.get(samples.size() - 1);
        path.lineTo(last.x, last.y);
    }

    private static PointF predictionPointToOffset(
            long timestamp,
            float value,
            long startTime,
            long duration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange) {
        float x = chartLeft + ((timestamp - startTime) / (float) duration) * chartWidth;
        float y = chartBottom - ((value - minY) / yRange) * chartHeight;
        if (!Float.isFinite(x) || !Float.isFinite(y)) {
            return null;
        }
        return new PointF(x, y);
    }

    static void drawPredictionSeries(
            Canvas canvas,
            Paint baseLinePaint,
            DisplayMetrics dm,
            NotificationPredictionSeries series,
            boolean isMmol,
            int viewMode,
            boolean hasCalibration,
            int lineColor,
            int lineColorSecondary,
            int lineColorTertiary,
            long startTime,
            long chartDuration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange) {
        drawPredictionSeries(canvas, baseLinePaint, dm, series, isMmol, viewMode, hasCalibration,
                lineColor, lineColorSecondary, lineColorTertiary, startTime, chartDuration, chartLeft,
                chartBottom, chartWidth, chartHeight, minY, yRange, false);
    }

    /**
     * @param forcePeer when true, render as a subtle peer prediction: no
     *                  uncertainty band, [lineColor] used directly as the tint
     *                  (already desaturated by the caller), thinner stroke.
     */
    private static void drawPredictionSeries(
            Canvas canvas,
            Paint baseLinePaint,
            DisplayMetrics dm,
            NotificationPredictionSeries series,
            boolean isMmol,
            int viewMode,
            boolean hasCalibration,
            int lineColor,
            int lineColorSecondary,
            int lineColorTertiary,
            long startTime,
            long chartDuration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            boolean forcePeer) {
        if (series == null || series.points == null || series.points.size() < 2 || yRange <= 0f) {
            return;
        }

        boolean isPrimary = !forcePeer && isPrimaryPrediction(series, viewMode);
        tk.glucodata.chart.PredictionBand band = predictionBand(series);
        boolean drawBand = !forcePeer && (isPrimary || band.isAnchored());
        int tint = forcePeer
                ? lineColor
                : predictionTint(series, viewMode, hasCalibration, lineColor, lineColorSecondary, lineColorTertiary);
        ArrayList<PointF> lineSamples = new ArrayList<>(series.points.size());
        ArrayList<PointF> upperSamples = new ArrayList<>(series.points.size());
        ArrayList<PointF> lowerSamples = new ArrayList<>(series.points.size());

        for (NotificationPredictionPoint point : series.points) {
            if (point == null || !Float.isFinite(point.value) || point.value <= 0.1f) {
                continue;
            }
            PointF lineSample = predictionPointToOffset(
                    point.timestamp,
                    point.value,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange);
            if (lineSample == null) {
                continue;
            }
            lineSamples.add(lineSample);

            if (drawBand) {
                GlucoseUncertainty bounds = band.bounds(point.value, point.confidence, isMmol);
                PointF upper = predictionPointToOffset(
                        point.timestamp,
                        bounds.getUpper(),
                        startTime,
                        chartDuration,
                        chartLeft,
                        chartBottom,
                        chartWidth,
                        chartHeight,
                        minY,
                        yRange);
                PointF lower = predictionPointToOffset(
                        point.timestamp,
                        bounds.getLower(),
                        startTime,
                        chartDuration,
                        chartLeft,
                        chartBottom,
                        chartWidth,
                        chartHeight,
                        minY,
                        yRange);
                if (upper != null && lower != null) {
                    upperSamples.add(upper);
                    lowerSamples.add(0, lower);
                }
            }
        }
        if (lineSamples.size() < 2) {
            return;
        }

        if (drawBand && upperSamples.size() >= 2 && lowerSamples.size() >= 2) {
            Path bandPath = new Path();
            addSmoothedPredictionPoints(bandPath, upperSamples, true);
            addSmoothedPredictionPoints(bandPath, lowerSamples, false);
            bandPath.close();

            Paint bandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bandPaint.setStyle(Paint.Style.FILL);
            bandPaint.setColor(withAlpha(tint, tk.glucodata.chart.UncertaintyBands.FORECAST_ALPHA));
            if (band.isAnchored()) {
                // The shader carries alpha; Paint alpha would multiply it again.
                bandPaint.setAlpha(255);
                float anchorX = chartLeft + ((band.getStartTimestamp() - startTime) / (float) chartDuration) * chartWidth;
                float fadeX = anchorX + (tk.glucodata.chart.UncertaintyBands.FORECAST_FADE_MS / (float) chartDuration) * chartWidth;
                bandPaint.setShader(new LinearGradient(anchorX, 0f, fadeX, 0f,
                        withAlpha(tint, tk.glucodata.chart.UncertaintyBands.FILL_ALPHA),
                        withAlpha(tint, tk.glucodata.chart.UncertaintyBands.FORECAST_ALPHA), Shader.TileMode.CLAMP));
            }
            canvas.drawPath(bandPath, bandPaint);
        }

        Path predictionPath = new Path();
        addSmoothedPredictionPoints(predictionPath, lineSamples, true);
        float startX = lineSamples.get(0).x;
        float endX = lineSamples.get(lineSamples.size() - 1).x;
        if (Math.abs(endX - startX) <= 1f) {
            endX = startX + 1f;
        }
        float startAlpha = isPrimary ? 0.58f : 0.34f;
        float midAlpha = isPrimary ? 0.38f : 0.24f;

        Paint predictionPaint = new Paint(baseLinePaint);
        predictionPaint.setStyle(Paint.Style.STROKE);
        predictionPaint.setStrokeCap(Paint.Cap.ROUND);
        predictionPaint.setStrokeJoin(Paint.Join.ROUND);
        predictionPaint.setStrokeWidth(isPrimary
                ? baseLinePaint.getStrokeWidth()
                : Math.max(1f, baseLinePaint.getStrokeWidth() * 0.72f));
        predictionPaint.setPathEffect(new DashPathEffect(
                new float[] { 5f * dm.density, 4f * dm.density },
                0f));
        predictionPaint.setShader(new LinearGradient(
                startX,
                0f,
                endX,
                0f,
                new int[] {
                        withAlpha(tint, startAlpha),
                        withAlpha(tint, midAlpha),
                        withAlpha(tint, 0.04f)
                },
                new float[] { 0f, 0.55f, 1f },
                Shader.TileMode.CLAMP));
        canvas.drawPath(predictionPath, predictionPaint);
    }

    /**
     * Which grey a lane of the primary is drawn in — the same table the legacy
     * auto/raw lanes used. In a dual mode the other signal is secondary, and a
     * calibrated main line demotes its own source to secondary with the other
     * signal to tertiary; in a single mode the calibrated source is secondary.
     */
    private static int primaryLaneGrey(
            boolean rawLane, int viewMode, boolean hasCalibration, int secondary, int tertiary) {
        if (viewMode == 2) {
            if (hasCalibration) return rawLane ? tertiary : secondary;
            return secondary;
        }
        if (viewMode == 3) {
            if (hasCalibration) return rawLane ? secondary : tertiary;
            return secondary;
        }
        return secondary;
    }

    /** Exact stored bounds, with the same missing-interval and sensor-gap rule as Compose. */
    static void drawUncertaintyRibbon(Canvas canvas, List<tk.glucodata.chart.ChartPointModel> points,
            long startTime, long duration, float left, float bottom, float width, float height,
            float minY, float yRange, int color) {
        for (List<tk.glucodata.chart.ChartPointModel> run : tk.glucodata.chart.UncertaintyBands.runs(points)) {
            Path fill = new Path();
            Path upper = new Path();
            Path lower = new Path();
            float maxHeight = 0f;
            for (int i = 0; i < run.size(); i++) {
                tk.glucodata.chart.ChartPointModel point = run.get(i);
                PointF high = predictionPointToOffset(point.getTimestamp(), point.getUncertainty().getUpper(),
                        startTime, duration, left, bottom, width, height, minY, yRange);
                PointF low = predictionPointToOffset(point.getTimestamp(), point.getUncertainty().getLower(),
                        startTime, duration, left, bottom, width, height, minY, yRange);
                if (high == null || low == null) continue;
                if (i == 0) { fill.moveTo(high.x, high.y); upper.moveTo(high.x, high.y); lower.moveTo(low.x, low.y); }
                else { fill.lineTo(high.x, high.y); upper.lineTo(high.x, high.y); lower.lineTo(low.x, low.y); }
                maxHeight = Math.max(maxHeight, low.y - high.y);
            }
            if (maxHeight < 1.2f) continue;
            for (int i = run.size() - 1; i >= 0; i--) {
                tk.glucodata.chart.ChartPointModel point = run.get(i);
                PointF low = predictionPointToOffset(point.getTimestamp(), point.getUncertainty().getLower(),
                        startTime, duration, left, bottom, width, height, minY, yRange);
                if (low != null) fill.lineTo(low.x, low.y);
            }
            fill.close();
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(withAlpha(color, tk.glucodata.chart.UncertaintyBands.FILL_ALPHA));
            canvas.drawPath(fill, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(withAlpha(color, tk.glucodata.chart.UncertaintyBands.EDGE_ALPHA));
            canvas.drawPath(upper, paint);
            canvas.drawPath(lower, paint);
        }
    }

    private static List<tk.glucodata.chart.ChartPointModel> legacyRibbonPoints(List<GlucosePoint> points,
            int viewMode, boolean hasCalibration, String sensorId) {
        if (viewMode == 1) return Collections.emptyList();
        ArrayList<tk.glucodata.chart.ChartPointModel> out = new ArrayList<>();
        for (GlucosePoint point : points) {
            boolean autoMain = viewMode == 0 || viewMode == 2;
            float center = autoMain && hasCalibration ? resolveCalibratedValue(point, false, sensorId) : point.value;
            GlucoseUncertainty interval = point.uncertainty != null ? point.uncertainty.shifted(center - point.value) : null;
            out.add(new tk.glucodata.chart.ChartPointModel(point.timestamp, center, point.sensorSerial,
                    tk.glucodata.chart.ChartLook.MAIN, interval));
        }
        return out;
    }

    /**
     * Paints one series of the resolved model: each run with the look the model
     * assigned it. A MAIN run is drawn exactly as the primary calibrated line
     * is; a SECONDARY run exactly as a peer is, in the series' own identity
     * colour. Nothing is resolved here.
     */
    private static void paintRuns(
            Canvas canvas,
            Paint linePaint,
            tk.glucodata.chart.ChartSeriesModel series,
            long startTime,
            long chartDuration,
            float chartLeft,
            float chartBottom,
            float chartWidth,
            float chartHeight,
            float minY,
            float yRange,
            float targetLow,
            float targetHigh,
            float veryLowThreshold,
            float veryHighThreshold,
            boolean isMmol,
            boolean isDark,
            int mainLineColor,
            int laneColorSecondary,
            int laneColorTertiary,
            int viewMode,
            boolean hasCalibration,
            int primaryIdentityColor) {
        float baseStrokeWidth = linePaint.getStrokeWidth();
        // Lanes beside the main run first, underneath it. For the primary that
        // is the other signal and the source behind a calibration, drawn as the
        // legacy lanes were; for a peer it is its other signal, drawn as a
        // fainter pass of the same subtle treatment. The preview lane is the
        // caller's, drawn separately so it sits under everything.
        for (tk.glucodata.chart.ChartLane lane : series.getSecondaryLanes()) {
            if (lane.getKind() == tk.glucodata.chart.ChartLaneKind.CALIBRATION_PREVIEW) continue;
            for (tk.glucodata.chart.ChartRun run : lane.getRuns()) {
                List<tk.glucodata.chart.ChartPointModel> pts = run.getPoints();
                if (pts.size() < 2) continue;
                ArrayList<Long> timestamps = new ArrayList<>(pts.size());
                ArrayList<Float> values = new ArrayList<>(pts.size());
                for (tk.glucodata.chart.ChartPointModel p : pts) {
                    timestamps.add(p.getTimestamp());
                    values.add(p.getValue());
                }
                if (series.isPrimary()) {
                    // The legacy lane colours, by the same table the legacy lanes
                    // used: which lane is the secondary grey and which the
                    // tertiary depends on the view mode and whether a calibration
                    // has taken over as the main line. Alpha and stroke follow
                    // the grey, as before; where the main line carries an
                    // identity colour the grey is nudged toward it, by the same
                    // fraction the dashboard uses, so the lanes read as the same
                    // sensor's without competing with the main line.
                    boolean rawLane = lane.getKind() == tk.glucodata.chart.ChartLaneKind.RAW;
                    int laneGrey = primaryLaneGrey(rawLane, viewMode, hasCalibration, laneColorSecondary, laneColorTertiary);
                    float alpha = notificationLineAlpha(laneGrey, mainLineColor, laneColorSecondary);
                    float scale = notificationStrokeScale(laneGrey, mainLineColor, laneColorSecondary);
                    int laneColor = primaryIdentityColor != 0
                            ? SensorVisuals.blendArgb(laneGrey, primaryIdentityColor, SensorVisuals.LANE_IDENTITY_TINT)
                            : laneGrey;
                    linePaint.setStrokeWidth(baseStrokeWidth);
                    drawNotificationSourceSeries(
                            canvas, linePaint, timestamps, values, startTime, chartDuration, chartLeft, chartBottom,
                            chartWidth, chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold,
                            veryHighThreshold, isMmol, laneColor, false, 0, alpha, alpha, scale);
                } else {
                    linePaint.setStrokeWidth(baseStrokeWidth * 0.66f);
                    drawSubtlePeerSeries(
                            canvas, linePaint, timestamps, values, startTime, chartDuration, chartLeft, chartBottom,
                            chartWidth, chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold,
                            veryHighThreshold, isMmol, series.getColorArgb(), isDark, 0.68f);
                }
            }
        }
        for (tk.glucodata.chart.ChartRun run : series.getRuns()) {
            List<tk.glucodata.chart.ChartPointModel> pts = run.getPoints();
            if (pts.size() < 2) continue;
            ArrayList<Long> timestamps = new ArrayList<>(pts.size());
            ArrayList<Float> values = new ArrayList<>(pts.size());
            for (tk.glucodata.chart.ChartPointModel p : pts) {
                timestamps.add(p.getTimestamp());
                values.add(p.getValue());
            }
            if (run.getLook() == tk.glucodata.chart.ChartLook.MAIN) {
                // The main look: range colours on, as the legacy main lane always
                // had them whichever lane it was. Gating this on "has a
                // calibration" lost the range colours everywhere that had none.
                linePaint.setStrokeWidth(baseStrokeWidth);
                drawNotificationSourceSeries(
                        canvas, linePaint, timestamps, values, startTime, chartDuration, chartLeft, chartBottom,
                        chartWidth, chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold,
                        veryHighThreshold, isMmol, mainLineColor, true, primaryIdentityColor,
                        DASHBOARD_PRIMARY_LINE_ALPHA, DASHBOARD_PRIMARY_THRESHOLD_ALPHA, DASHBOARD_PRIMARY_STROKE_SCALE);
            } else {
                linePaint.setStrokeWidth(baseStrokeWidth * 0.78f);
                drawSubtlePeerSeries(
                        canvas, linePaint, timestamps, values, startTime, chartDuration, chartLeft, chartBottom,
                        chartWidth, chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold,
                        veryHighThreshold, isMmol, series.getColorArgb(), isDark, 0.88f);
            }
        }
        linePaint.setStrokeWidth(baseStrokeWidth);
    }

    /**
     * The value the calibrated line draws for a point: the recorded one if the
     * point has it, otherwise today's calibration of the sensor's value. The
     * same preference the dashboard's resolver makes, so the two charts agree
     * on a minute the user has already been shown.
     */
    private static float resolveCalibratedValue(
            GlucosePoint p,
            boolean isRawMode,
            String calibrationSensorId) {
        Float sealed = tk.glucodata.chart.HistoryChartModelBuilder.INSTANCE.recordedMainValue(p);
        if (sealed != null) return sealed;
        float baseVal = isRawMode ? p.rawValue : p.value;
        if (baseVal <= 0f) return 0f;
        return CalibrationAccess.getCalibratedValue(baseVal, p.timestamp, isRawMode, false, calibrationSensorId);
    }

    /**
     * Whether a peer's line is still running, and so has a forecast to extend it.
     * A series whose newest point is further behind than the chart would bridge is
     * not producing readings; extrapolating it would project a curve out of the
     * middle of the chart. The dashboard applies the same test to its peers.
     */
    static boolean peerPredictionEligible(PeerSeries series, long nowMs) {
        if (series == null || series.points == null || series.points.size() < 2) {
            return false;
        }
        long newest = 0L;
        for (GlucosePoint point : series.points) {
            if (point != null && point.timestamp > newest) {
                newest = point.timestamp;
            }
        }
        return newest > 0L && nowMs - newest <= GlucoseChartGap.THRESHOLD_MS;
    }

    private static List<NotificationPredictionSeries> resolvePredictionOverlay(
            Context context, List<GlucosePoint> data, boolean isMmol, int viewMode,
            boolean hasCalibration, String calibrationSensorId, float targetLow, float targetHigh,
            NotificationPredictionBatch predictionBatch) {
        if (predictionBatch == null) {
            return resolvePredictionOverlay(context, data, isMmol, viewMode, hasCalibration,
                    calibrationSensorId, targetLow, targetHigh);
        }
        return predictionBatch.resolve(data, isMmol, viewMode, hasCalibration,
                calibrationSensorId, targetLow, targetHigh,
                () -> resolvePredictionOverlay(context, data, isMmol, viewMode, hasCalibration,
                        calibrationSensorId, targetLow, targetHigh));
    }

    private static List<NotificationPredictionSeries> resolvePredictionOverlay(
            Context context,
            List<GlucosePoint> data,
            boolean isMmol,
            int viewMode,
            boolean hasCalibration,
            String calibrationSensorId,
            float targetLow,
            float targetHigh) {
        return NotificationPredictionAccess.buildPredictionSeries(
                context,
                data,
                isMmol,
                viewMode,
                hasCalibration,
                calibrationSensorId,
                targetLow,
                targetHigh);
    }

    public static int getGlucoseColor(Context context, float value, boolean isMmol) {
        // Defaults
        float low = 70.0f;
        float high = 180.0f;

        // Try to get from Natives
        try {
            float nLow = Natives.targetlow();
            float nHigh = Natives.targethigh();
            if (nLow > 0)
                low = nLow;
            if (nHigh > 0)
                high = nHigh;
        } catch (Throwable t) {
            // ignore
        }

        // Standard Text Color (User requested removal of Red/Orange)
        boolean isDark = useLightOnTransparentPalette(context);
        return isDark ? Color.WHITE : Color.BLACK;
    }

    /**
     * Whether the AOD overlay currently draws light-on-dark. Always true over an ambient
     * (black) panel; the service lowers it when the overlay is shown on an interactive
     * lock screen whose wallpaper asks for dark text. Every AOD drawing routine reads the
     * palette through {@link #useLightOnTransparentPalette}, so value, arrow, chart and
     * grid all flip together.
     */
    private static volatile boolean sAodUsesLightPalette = true;

    public static void setAodUsesLightPalette(boolean light) {
        sAodUsesLightPalette = light;
    }

    private static boolean useLightOnTransparentPalette(Context context) {
        if (context != null && AOD_OVERLAY_SERVICE_NAME.equals(context.getClass().getName())) {
            return sAodUsesLightPalette;
        }
        int uiMode = context.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return uiMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    public static Bitmap drawArrow(Context context, float rate, boolean isMmol, int color) {
        // Default: 100% scale
        return drawArrow(context, rate, isMmol, color, 1.0f);
    }

    public static Bitmap drawArrow(Context context, float rate, boolean isMmol, int color, float arrowScale) {
        return drawArrow(context, rate, isMmol, color, arrowScale, false);
    }

    public static Bitmap drawArrow(Context context, float rate, boolean isMmol, int color, float arrowScale,
            boolean outline) {
        float density = context.getResources().getDisplayMetrics().density;
        // Arrow size: 20dp * scale (slightly smaller than 24dp for notifications)
        int size = (int) (20 * density * arrowScale);

        // Render at actual size (no upscaling since ImageView is wrap_content)
        int bitmapSize = size;

        Bitmap bitmap = Bitmap.createBitmap(bitmapSize, bitmapSize, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);

        // TrendIndicator.kt Logic:
        // strokeWidth = size.width * 0.12f
        float drawSize = bitmapSize;
        float strokeWidth = drawSize * 0.1f;
        paint.setStrokeWidth(strokeWidth);

        Paint outlinePaint = null;
        if (outline) {
            outlinePaint = new Paint(paint);
            outlinePaint.setColor(isLightColor(color) ? 0xB0000000 : 0xC8FFFFFF);
            outlinePaint.setStrokeWidth(strokeWidth * 2.2f);
        }

        // Shared rotation math (45 deg per mg/dL/min, vertical at +/-2, flat
        // below the Flat trend state) — must match TrendIndicator.
        float rotation = TrendArrowAngle.rotationDegrees(rate);

        // Base Dimensions from TrendIndicator.kt
        float headSpan = drawSize * 0.5f;
        float headDepth = headSpan / 2;
        float gap = headDepth * 0.3f;

        boolean showDouble = Math.abs(rate) > 2.0f;

        // Total Length Calculation. The arrow rotates around the bitmap
        // center, so a shaft of up to ~95% of the box never clips at any
        // angle. Opt-in setting: the long-shaft variant matches what other
        // apps render for the same rate; the default keeps the compact glyph.
        boolean largeArrow = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
                .getBoolean("notification_large_trend_arrow", false);
        float arrowLenFactor = largeArrow
                ? (showDouble ? 0.62f : 0.82f)
                : (showDouble ? 0.42f : 0.62f);

        // Slight growth with speed, capped so the double-head variant still
        // fits inside the bitmap.
        float speed = Math.abs(rate);
        float totalScale = largeArrow
                ? 1.0f + Math.min(speed * 0.05f, 0.12f)
                : 1.0f + Math.min(speed * 0.04f, 0.18f);

        float arrowLen = drawSize * arrowLenFactor * totalScale;
        float totalVisualLen = arrowLen;
        if (showDouble) {
            totalVisualLen += gap + headDepth;
        }
        if (totalVisualLen > drawSize * 0.95f) {
            float shrink = (drawSize * 0.95f) / totalVisualLen;
            arrowLen *= shrink;
            totalVisualLen = drawSize * 0.95f;
        }

        float cx = bitmapSize / 2.0f;
        float cy = bitmapSize / 2.0f;

        // Rotate Canvas
        canvas.save();
        canvas.rotate(rotation, cx, cy);

        // Centering Logic
        float startX = cx - totalVisualLen / 2.0f;

        // 1. Draw Main Arrow (->)
        float arrowTipX = startX + arrowLen;
        float arrowWingX = arrowTipX - headDepth;

        Path pArrow = new Path();
        // Shaft
        pArrow.moveTo(startX, cy);
        pArrow.lineTo(arrowTipX, cy);
        // Head
        pArrow.moveTo(arrowWingX, cy - headSpan / 2.0f);
        pArrow.lineTo(arrowTipX, cy);
        pArrow.lineTo(arrowWingX, cy + headSpan / 2.0f);

        if (outlinePaint != null) {
            canvas.drawPath(pArrow, outlinePaint);
        }
        canvas.drawPath(pArrow, paint);

        if (showDouble) {
            // 2. Draw Second Head (>)
            float secondTipX = arrowTipX + gap + headDepth;
            float secondWingX = arrowTipX + gap;

            Path pSecond = new Path();
            pSecond.moveTo(secondWingX, cy - headSpan / 2.0f);
            pSecond.lineTo(secondTipX, cy);
            pSecond.lineTo(secondWingX, cy + headSpan / 2.0f);

            if (outlinePaint != null) {
                canvas.drawPath(pSecond, outlinePaint);
            }
            canvas.drawPath(pSecond, paint);
        }

        canvas.restore();
        return bitmap;
    }

    private static boolean isLightColor(int color) {
        double luminance = (0.299 * Color.red(color)) +
                (0.587 * Color.green(color)) +
                (0.114 * Color.blue(color));
        return luminance >= 150.0;
    }

    public static Bitmap drawGlucoseText(Context context, String text, int color) {
        // Default: 100% size, weight 400, App Font
        return drawGlucoseText(context, text, color, 1.0f, 400, false);
    }

    public static Bitmap drawGlucoseText(Context context, String text, int color, float fontSizeScale, int fontWeight) {
        return drawGlucoseText(context, text, color, fontSizeScale, fontWeight, false);
    }

    public static Bitmap drawGlucoseText(Context context, String text, int color, float fontSizeScale, int fontWeight,
            boolean useSystemFont) {
        return drawGlucoseText(
                context,
                text,
                color,
                fontSizeScale,
                fontWeight,
                useSystemFont,
                defaultSecondaryValueTextColor(context),
                defaultTertiaryValueTextColor(context));
    }

    public static Bitmap drawGlucoseText(
            Context context,
            String text,
            int color,
            float fontSizeScale,
            int fontWeight,
            boolean useSystemFont,
            int secondaryColor,
            int tertiaryColor) {
        return drawGlucoseText(context, text, color, fontSizeScale, fontWeight, useSystemFont,
                secondaryColor, tertiaryColor, true);
    }

    private static Bitmap drawGlucoseText(Context context, String text, int color, float fontSizeScale,
            int fontWeight, boolean useSystemFont, int secondaryColor, int tertiaryColor,
            boolean compactUnavailableLabel) {
        float density = context.getResources().getDisplayMetrics().density * 2.0f; // 2x Resolution (Safe for Binder)
        float textSize = 22f * density * fontSizeScale;

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setHinting(Paint.HINTING_ON);
        paint.setTextSize(textSize);
        paint.setTextAlign(Paint.Align.LEFT);

        if (useSystemFont) {
            String familyResource = android.os.Build.VERSION.SDK_INT < 28 && fontWeight >= 500
                    ? "config_headlineFontFamilyMedium" : "config_headlineFontFamily";
            int familyId = context.getResources().getIdentifier(familyResource, "string", "android");
            String familyName = familyId == 0 ? null : context.getResources().getString(familyId);

            try {
                android.graphics.Typeface tf = android.graphics.Typeface.create(familyName,
                        android.graphics.Typeface.NORMAL);
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    tf = android.graphics.Typeface.create(tf, fontWeight, false);
                }
                paint.setTypeface(tf);
            } catch (Throwable t) {
                paint.setTypeface(android.graphics.Typeface.DEFAULT);
            }
        } else {
            try {
                android.graphics.Typeface tf = androidx.core.content.res.ResourcesCompat.getFont(context,
                        R.font.ibm_plex_sans_var);
                paint.setTypeface(tf);

                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    paint.setFontVariationSettings("'wght' " + fontWeight + ", 'wdth' 100");
                }
            } catch (Throwable t) {
                paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            }
        }

        // Keep both lines inside the normal value height. Notifications also
        // constrain the width of elapsed ages; widgets must leave enough width
        // for the localized absolute timestamp instead.
        String unavailable = NotificationMultiSensorSource.UNAVAILABLE_VALUE;
        String unavailablePrefix = unavailable + " ";
        if (text.equals(unavailable) || text.startsWith(unavailablePrefix)) {
            String age = text.equals(unavailable) ? "" : text.substring(unavailablePrefix.length());
            int height = Math.max(1, (int) (28 * density * fontSizeScale));
            float slotWidth = paint.measureText("8,8");
            paint.setTextSize(textSize * CustomGlucoseNotification.UNAVAILABLE_DASH_SCALE);
            Paint agePaint = new Paint(paint);
            agePaint.setTextSize(textSize * CustomGlucoseNotification.UNAVAILABLE_AGE_SCALE);
            if (compactUnavailableLabel && !age.isEmpty() && agePaint.measureText(age) > slotWidth) {
                agePaint.setTextSize(agePaint.getTextSize() * slotWidth / agePaint.measureText(age));
            }
            Paint.FontMetrics dashMetrics = paint.getFontMetrics();
            Paint.FontMetrics ageMetrics = agePaint.getFontMetrics();
            float dashHeight = dashMetrics.descent - dashMetrics.ascent;
            float ageHeight = age.isEmpty() ? 0f : ageMetrics.descent - ageMetrics.ascent;
            float gap = age.isEmpty() ? 0f : textSize * 0.02f;
            float totalHeight = dashHeight + gap + ageHeight;
            float fit = Math.min(1f, height / totalHeight);
            if (fit < 1f) {
                paint.setTextSize(paint.getTextSize() * fit);
                agePaint.setTextSize(agePaint.getTextSize() * fit);
                dashMetrics = paint.getFontMetrics();
                ageMetrics = agePaint.getFontMetrics();
                dashHeight = dashMetrics.descent - dashMetrics.ascent;
                ageHeight = age.isEmpty() ? 0f : ageMetrics.descent - ageMetrics.ascent;
                gap *= fit;
                totalHeight = dashHeight + gap + ageHeight;
            }
            paint.setColor(color);
            agePaint.setColor(color);
            agePaint.setAlpha(Math.round(Color.alpha(color) * SensorVisuals.UNAVAILABLE_AGE_ALPHA));
            int width = Math.max(1, (int) Math.ceil(Math.max(paint.measureText(unavailable), agePaint.measureText(age))) + 1);
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            float top = (height - totalHeight) / 2f;
            canvas.drawText(unavailable, (width - paint.measureText(unavailable)) / 2f,
                    top - dashMetrics.ascent, paint);
            if (!age.isEmpty()) {
                canvas.drawText(age, (width - agePaint.measureText(age)) / 2f,
                        top + dashHeight + gap - ageMetrics.ascent, agePaint);
            }
            return bitmap;
        }

        // Parse up to 3 parts: "Primary · Secondary · Tertiary" (hero card format)
        String part1 = text;
        String part2 = null;
        String part3 = null;
        if (text.contains(" · ")) {
            String[] mainSplit = text.split(" · ", 2);
            part1 = mainSplit[0];
            String rest = mainSplit.length > 1 ? mainSplit[1] : "";
            if (rest.contains(" · ")) {
                String[] subSplit = rest.split(" · ", 2);
                part2 = subSplit[0];
                part3 = subSplit[1];
            } else {
                part2 = rest;
            }
        }

        // Measure Part 1 (Primary - full size)
        float width1 = paint.measureText(part1);

        // Part 2 (Secondary - 0.7x size, gray) and Part 3 (Tertiary - 0.6x size), each
        // led by a drawn separator dot like the dashboard hero's.
        Paint paint2 = new Paint(paint);
        paint2.setTextSize(textSize * 0.7f);
        float width2 = part2 == null ? 0f : separatorWidth(paint2.getTextSize(), fontWeight) + paint2.measureText(part2);
        Paint paint3 = new Paint(paint);
        paint3.setTextSize(textSize * 0.6f);
        float width3 = part3 == null ? 0f : separatorWidth(paint3.getTextSize(), fontWeight) + paint3.measureText(part3);

        int totalWidth = (int) Math.ceil(width1 + width2 + width3 + 1);
        int height = (int) (28 * density * fontSizeScale);

        if (totalWidth <= 0)
            totalWidth = 1;
        if (height <= 0)
            height = 1;

        Bitmap bitmap = Bitmap.createBitmap(totalWidth, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint.FontMetrics fm = paint.getFontMetrics();
        float y = height / 2.0f - (fm.ascent + fm.descent) / 2.0f;

        float currentX = 0;

        // Draw Part 1 (Primary) - Semantic Color
        paint.setColor(color);
        canvas.drawText(part1, currentX, y, paint);
        currentX += width1;

        if (part2 != null) {
            paint2.setColor(secondaryColor);
            currentX = drawSeparatedValue(canvas, part2, currentX, y, paint2, fontWeight);
        }
        if (part3 != null) {
            paint3.setColor(tertiaryColor);
            drawSeparatedValue(canvas, part3, currentX, y, paint3, fontWeight);
        }

        return bitmap;
    }

    // Separator dot, in em of the value it introduces. Sized to the dashboard as it
    // looks on screen: about two digit strokes wide (0.16 em at weight 400; the
    // hero's 0.24 em is of a smaller box), centred on the digits, a half-em gap
    // each side. Heavier weights get a proportionally heavier dot.
    private static final float SEPARATOR_DOT_EM = 0.16f;
    private static final float SEPARATOR_CENTER_EM = 0.35f;
    private static final float SEPARATOR_GAP_EM = 0.5f;
    // The hero's dot is 0.72 alpha beside a 0.8 alpha value: a step quieter than the digits.
    private static final float SEPARATOR_ALPHA = 0.85f;

    private static float separatorDotEm(int fontWeight) {
        float weight = Math.max(300, Math.min(700, fontWeight));
        return SEPARATOR_DOT_EM * Math.max(1f, weight / 400f);
    }

    private static float separatorWidth(float size, int fontWeight) {
        return size * (SEPARATOR_GAP_EM * 2f + separatorDotEm(fontWeight));
    }

    /** Draws "gap dot gap value" at x in paint's size and colour; returns the end x. */
    private static float drawSeparatedValue(Canvas canvas, String value, float x, float baseline, Paint paint,
            int fontWeight) {
        float size = paint.getTextSize();
        float diameter = size * separatorDotEm(fontWeight);
        float centerX = x + size * SEPARATOR_GAP_EM + diameter / 2f;
        int alpha = paint.getAlpha();
        paint.setAlpha(Math.round(alpha * SEPARATOR_ALPHA));
        canvas.drawCircle(centerX, baseline - size * SEPARATOR_CENTER_EM, diameter / 2f, paint);
        paint.setAlpha(alpha);
        float valueX = x + separatorWidth(size, fontWeight);
        canvas.drawText(value, valueX, baseline, paint);
        return valueX + paint.measureText(value);
    }

    public static Bitmap drawMultiGlucoseText(
            Context context,
            String primaryText,
            int primaryColor,
            List<ValueItem> peerValues,
            float fontSizeScale,
            int fontWeight,
            boolean useSystemFont) {
        return drawMultiGlucoseText(context, primaryText, primaryColor, peerValues, fontSizeScale, fontWeight,
                useSystemFont, Float.NaN, true, 1.0f);
    }

    /**
     * Renders "primary value [arrow] peer value [arrow] ..." into one bitmap.
     *
     * When peers exist every value carries its own inline trend arrow (the
     * external arrow view must then be hidden by the caller); peer values use
     * the shared subtle identity tint from {@link SensorVisuals} instead of the
     * raw palette color so they read as secondary to the primary value.
     *
     * @param primaryArrowRate rate for the primary value's inline arrow; pass
     *                         NaN to omit inline arrows for the primary value.
     * @param arrowSizeFactor  user arrow size preference multiplier.
     */
    public static Bitmap drawMultiGlucoseText(
            Context context,
            String primaryText,
            int primaryColor,
            List<ValueItem> peerValues,
            float fontSizeScale,
            int fontWeight,
            boolean useSystemFont,
            float primaryArrowRate,
            boolean isMmol,
            float arrowSizeFactor) {
        return drawMultiGlucoseText(
                context,
                primaryText,
                primaryColor,
                defaultSecondaryValueTextColor(context),
                defaultTertiaryValueTextColor(context),
                peerValues,
                fontSizeScale,
                fontWeight,
                useSystemFont,
                primaryArrowRate,
                isMmol,
                arrowSizeFactor);
    }

    public static Bitmap drawMultiGlucoseText(
            Context context,
            String primaryText,
            int primaryColor,
            int secondaryColor,
            int tertiaryColor,
            List<ValueItem> peerValues,
            float fontSizeScale,
            int fontWeight,
            boolean useSystemFont,
            float primaryArrowRate,
            boolean isMmol,
            float arrowSizeFactor) {
        // Legacy callers draw the single-source arrow in a separate view.
        if (peerValues == null || peerValues.isEmpty()) {
            return drawGlucoseText(context, primaryText, primaryColor, fontSizeScale, fontWeight, useSystemFont,
                    secondaryColor, tertiaryColor);
        }
        return drawMultiGlucoseText(context, primaryText, primaryColor, secondaryColor, tertiaryColor,
                peerValues, fontSizeScale, fontWeight, useSystemFont, primaryArrowRate, isMmol,
                arrowSizeFactor, !Float.isNaN(primaryArrowRate), primaryColor);
    }

    /** Custom phone strip: arrow visibility is independent of primary trend availability. */
    public static Bitmap drawMultiGlucoseText(Context context, String primaryText, int primaryColor,
            int secondaryColor, int tertiaryColor, List<ValueItem> peerValues, float fontSizeScale,
            int fontWeight, boolean useSystemFont, float primaryArrowRate, boolean isMmol,
            float arrowSizeFactor, boolean drawArrows, int primaryArrowColor) {
        return drawMultiGlucoseText(context, primaryText, primaryColor, secondaryColor, tertiaryColor, peerValues,
                fontSizeScale, fontWeight, useSystemFont, primaryArrowRate, isMmol, arrowSizeFactor, drawArrows,
                primaryArrowColor, true);
    }

    /** Same glyph box for an inline or trailing widget arrow for the same reading. */
    public static Bitmap drawReadingSizedArrow(Context context, float rate, boolean isMmol,
            int color, float arrowSizeFactor, int readingHeightPx) {
        float density = context.getResources().getDisplayMetrics().density;
        float safeArrowFactor = arrowSizeFactor > 0f ? arrowSizeFactor : 1.0f;
        // The text bitmap is rendered at 2x density. drawArrow takes a 20dp-relative scale.
        float scale = (readingHeightPx * 0.56f * safeArrowFactor) / (20f * density);
        return drawArrow(context, rate, isMmol, color, scale);
    }

    /** Widget strip: absolute outage timestamps can use their natural width. */
    public static Bitmap drawWidgetGlucoseText(Context context, String primaryText, int primaryColor,
            int secondaryColor, int tertiaryColor, List<ValueItem> peerValues, float fontSizeScale,
            int fontWeight, boolean useSystemFont, float primaryArrowRate, boolean isMmol,
            float arrowSizeFactor, boolean drawArrows, int primaryArrowColor) {
        return drawMultiGlucoseText(context, primaryText, primaryColor, secondaryColor, tertiaryColor, peerValues,
                fontSizeScale, fontWeight, useSystemFont, primaryArrowRate, isMmol, arrowSizeFactor, drawArrows,
                primaryArrowColor, false);
    }

    private static Bitmap drawMultiGlucoseText(Context context, String primaryText, int primaryColor,
            int secondaryColor, int tertiaryColor, List<ValueItem> peerValues, float fontSizeScale,
            int fontWeight, boolean useSystemFont, float primaryArrowRate, boolean isMmol,
            float arrowSizeFactor, boolean drawArrows, int primaryArrowColor, boolean compactUnavailableLabel) {
        if (peerValues == null) peerValues = java.util.Collections.emptyList();

        float density = context.getResources().getDisplayMetrics().density;
        boolean isDark = useLightOnTransparentPalette(context);
        int baseTextColor = isDark ? Color.WHITE : Color.BLACK;
        ArrayList<Bitmap> bitmaps = new ArrayList<>();
        ArrayList<Boolean> isArrow = new ArrayList<>();
        ArrayList<Integer> alignmentHeights = new ArrayList<>();

        Bitmap primaryBitmap = drawGlucoseText(context, primaryText, primaryColor, fontSizeScale, fontWeight,
                useSystemFont, secondaryColor, tertiaryColor, compactUnavailableLabel);
        bitmaps.add(primaryBitmap);
        isArrow.add(false);
        alignmentHeights.add(Math.max(1, (int) (28f * density * 2f * fontSizeScale)));
        if (drawArrows && !Float.isNaN(primaryArrowRate)) {
            Bitmap arrow = drawReadingSizedArrow(context, primaryArrowRate, isMmol,
                    primaryArrowColor, arrowSizeFactor, primaryBitmap.getHeight());
            bitmaps.add(arrow);
            isArrow.add(true);
            alignmentHeights.add(arrow.getHeight());
        }

        for (ValueItem item : peerValues) {
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            // ValueItem.color carries the identity color; blend it here where the
            // light/dark base is known so all surfaces share the same treatment.
            int subtleColor = SensorVisuals.blendArgb(baseTextColor, item.color, SensorVisuals.PEER_TEXT_BLEND);
            Bitmap peerBitmap = drawGlucoseText(
                    context,
                    item.text,
                    subtleColor,
                    item.text.equals(NotificationMultiSensorSource.UNAVAILABLE_VALUE)
                            || item.text.startsWith(NotificationMultiSensorSource.UNAVAILABLE_VALUE + " ")
                            ? fontSizeScale : fontSizeScale * 0.72f,
                    fontWeight,
                    useSystemFont,
                    defaultSecondaryValueTextColor(context),
                    defaultTertiaryValueTextColor(context),
                    compactUnavailableLabel);
            bitmaps.add(peerBitmap);
            isArrow.add(false);
            alignmentHeights.add(peerBitmap.getHeight());
            if (drawArrows && !Float.isNaN(item.rate)) {
                Bitmap arrow = drawReadingSizedArrow(context, item.rate, isMmol, subtleColor,
                        arrowSizeFactor, peerBitmap.getHeight());
                bitmaps.add(arrow);
                isArrow.add(true);
                alignmentHeights.add(arrow.getHeight());
            }
        }
        if (bitmaps.size() <= 1) {
            return bitmaps.get(0);
        }

        float layoutDensity = density * 2.0f;
        int gap = Math.max(1, (int) (8f * layoutDensity * fontSizeScale));
        // Gaps are measured up front: each bitmap is recycled once drawn.
        int[] gaps = new int[bitmaps.size()];
        int totalWidth = 0;
        int rowHeight = 1;
        for (int height : alignmentHeights) rowHeight = Math.max(rowHeight, height);
        int maxHeight = rowHeight;
        for (int i = 0; i < bitmaps.size(); i++) {
            Bitmap bitmap = bitmaps.get(i);
            totalWidth += bitmap.getWidth();
            if (i > 0) {
                gaps[i] = isArrow.get(i) ? arrowGap(bitmaps.get(i - 1)) : gap;
                totalWidth += gaps[i];
            }
            maxHeight = Math.max(maxHeight, (int) Math.ceil((rowHeight - alignmentHeights.get(i)) / 2f) + bitmap.getHeight());
        }
        Bitmap output = Bitmap.createBitmap(Math.max(1, totalWidth), maxHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        int x = 0;
        for (int i = 0; i < bitmaps.size(); i++) {
            Bitmap bitmap = bitmaps.get(i);
            if (i > 0) {
                x += gaps[i];
            }
            float y = (rowHeight - alignmentHeights.get(i)) / 2.0f;
            canvas.drawBitmap(bitmap, x, y, null);
            x += bitmap.getWidth();
            if (!bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
        return output;
    }

    /** Space before a trend arrow: a fraction of the value it follows, so it grows with the text. */
    public static final float ARROW_GAP_EM = 0.3f;

    /** Arrow gap for a value bitmap from drawGlucoseText (22 units of text in a 28-unit-high bitmap). */
    private static int arrowGap(Bitmap valueBitmap) {
        return Math.max(1, Math.round(valueBitmap.getHeight() * 22f / 28f * ARROW_GAP_EM));
    }

    /**
     * Render status text (e.g., "Connecting to sensor") as a bitmap with custom
     * font.
     */
    public static Bitmap drawStatusText(Context context, String text) {
        float density = context.getResources().getDisplayMetrics().density;
        float textSize = 11f * density;

        // Theme detection
        boolean isDark = useLightOnTransparentPalette(context);
        int textColor = isDark ? 0xAAFFFFFF : 0xAA000000; // Info-style gray

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(textSize);
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setColor(textColor);

        // Font: IBM Plex Sans Variable
        try {
            android.graphics.Typeface tf = androidx.core.content.res.ResourcesCompat.getFont(context,
                    R.font.ibm_plex_sans_var);
            paint.setTypeface(tf);

            if (android.os.Build.VERSION.SDK_INT >= 26) {
                paint.setFontVariationSettings("'wght' 400, 'wdth' 100");
            }
        } catch (Throwable t) {
            paint.setTypeface(android.graphics.Typeface.DEFAULT);
        }

        float textWidth = paint.measureText(text);
        int width = (int) (textWidth + 1);
        int height = (int) (14 * density);

        if (width <= 0)
            width = 1;
        if (height <= 0)
            height = 1;

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint.FontMetrics fm = paint.getFontMetrics();
        float y = height / 2.0f - (fm.ascent + fm.descent) / 2.0f;

        canvas.drawText(text, 0, y, paint);

        return bitmap;
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode) {
        // Default: show target range
        return drawChart(context, data, widthHint, heightHint, isMmol, viewMode, true);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange) {
        boolean compactMode = (heightHint > 0 && heightHint < 150);
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange, false,
                compactMode, null, DEFAULT_CHART_DURATION_MS, false);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration) {
        boolean compactMode = (heightHint > 0 && heightHint < 150);
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, null, DEFAULT_CHART_DURATION_MS, false);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration,
            String calibrationSensorId) {
        boolean compactMode = (heightHint > 0 && heightHint < 150);
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, false);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, null, DEFAULT_CHART_DURATION_MS, false);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, false);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, long durationMs) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, durationMs, false);
    }

    public static Bitmap drawChartWithPrediction(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration,
            String calibrationSensorId) {
        boolean compactMode = (heightHint > 0 && heightHint < 150);
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, true);
    }

    public static Bitmap drawChart(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, long durationMs, List<PeerSeries> peers,
            tk.glucodata.chart.HistoryChartModel model) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, durationMs, false, peers, model);
    }

    public static Bitmap drawChartWithPrediction(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, true);
    }

    public static Bitmap drawChartWithPrediction(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, List<PeerSeries> peerSeries) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, true, peerSeries, null);
    }

    /**
     * Draws from a resolved model. The primary line and every peer come from
     * {@code model} — values already decided, main/secondary look already
     * decided per minute — and this painter paints what it is handed. The raw
     * {@code data} and {@code peerSeries} still feed the prediction overlay
     * (each peer with its own calibration state); the axis is bounded by what
     * is drawn, so a calibrated series' uncalibrated source never sizes it.
     */
    public static Bitmap drawChartWithPrediction(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, List<PeerSeries> peerSeries, tk.glucodata.chart.HistoryChartModel model) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, true, peerSeries, model);
    }

    private static Bitmap drawChartInternal(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, long durationMs, boolean showPredictionOverlay) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, durationMs, showPredictionOverlay,
                Collections.emptyList(), null);
    }

    private static Bitmap drawChartInternal(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, long durationMs, boolean showPredictionOverlay, List<PeerSeries> peerSeries,
            tk.glucodata.chart.HistoryChartModel model) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, durationMs, showPredictionOverlay,
                peerSeries, model, null);
    }

    static Bitmap drawChartWithPrediction(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, List<PeerSeries> peerSeries, tk.glucodata.chart.HistoryChartModel model,
            NotificationPredictionBatch predictionBatch) {
        return drawChartInternal(context, data, widthHint, heightHint, isMmol, viewMode, showTargetRange,
                hasCalibration, compactMode, calibrationSensorId, DEFAULT_CHART_DURATION_MS, true,
                peerSeries, model, predictionBatch);
    }

    private static Bitmap drawChartInternal(Context context, List<GlucosePoint> data, int widthHint, int heightHint,
            boolean isMmol, int viewMode, boolean showTargetRange, boolean hasCalibration, boolean compactMode,
            String calibrationSensorId, long durationMs, boolean showPredictionOverlay, List<PeerSeries> peerSeries,
            tk.glucodata.chart.HistoryChartModel model, NotificationPredictionBatch predictionBatch) {
        // When a resolved model drives the primary line, the auto/raw lanes are
        // only ever the source lanes behind a calibration. Without one they
        // would be the main line, and the model already is.
        final boolean ribbonEnabled = tk.glucodata.chart.UncertaintyBands.isEnabled(context);
        final boolean modelDrivesPrimary = model != null && model.getPrimary() != null && !model.getPrimary().isEmpty();
        final boolean modelDrivesPeers = model != null && !model.getPeers().isEmpty();
        sTrafficLineColors = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
                .getBoolean("glucose_chart_range_colors_enabled", false);
        sTrafficLineDark = useLightOnTransparentPalette(context);
        // Get display metrics for proper sizing
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int width = (widthHint > 0) ? widthHint : dm.widthPixels;
        int height = (heightHint > 0) ? heightHint : (int) (256 * dm.density);

        // Theme detection
        boolean isDark = useLightOnTransparentPalette(context);

        boolean hasPeerSeries = peerSeries != null && !peerSeries.isEmpty();
        int lineColor = dashboardPrimaryLineColor(isDark, calibrationSensorId, hasPeerSeries);
        int primaryIdentityColor = dashboardPrimaryIdentityColor(calibrationSensorId, hasPeerSeries);
        int lineColorSecondary = isDark ? 0xFF9E9E9E : 0xFF757575;
        // Tertiary: Lighter Gray (match ComposeHost tertiaryColor: alpha 0.45 of
        // content)
        // Light: 0x73000000 (45%), Dark: 0x73FFFFFF (45%)
        int lineColorTertiary = isDark ? 0x73FFFFFF : 0x73000000;

        int gridColor = isDark ? 0x33FFFFFF : 0x22000000;
        int textColor = isDark ? 0x88FFFFFF : 0x88000000; // Lighter shade (53% opacity)

        // Create bitmap and canvas
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        // Keep notification sparkline visually inside the RemoteViews crop.
        float leftMargin = compactMode ? 1.5f * dm.density : 0f;
        float bottomMargin = compactMode ? 2.5f * dm.density : 0f;
        float topMargin = compactMode ? 1.5f * dm.density : 0f;
        float rightMargin = compactMode ? 2.5f * dm.density : 0f;

        float chartLeft = leftMargin;
        float chartRight = width - rightMargin;
        float chartTop = topMargin;
        float chartBottom = height - bottomMargin;
        float chartWidth = chartRight - chartLeft;
        float chartHeight = chartBottom - chartTop;

        // Time range: notification defaults to 3 hours; widgets can request longer.
        long now = System.currentTimeMillis();
        long duration = durationMs > 0L ? durationMs : DEFAULT_CHART_DURATION_MS;
        long startTime = now - duration;

        int smoothingMinutes = DataSmoothing.graphSmoothingMinutes(context);
        int collapseMinutes = DataSmoothing.graphCollapseMinutes(context);
        List<GlucosePoint> renderSource = DataSmoothing.smoothNativePoints(
                data,
                smoothingMinutes,
                collapseMinutes
        );

        // Filter data to visible range
        List<GlucosePoint> visiblePoints = new ArrayList<>();
        List<GlucosePoint> visibleRenderPoints = new ArrayList<>();
        if (data != null) {
            for (GlucosePoint p : data) {
                if (p.timestamp >= startTime) {
                    visiblePoints.add(p);
                }
            }
        }
        if (renderSource != null) {
            for (GlucosePoint p : renderSource) {
                if (p.timestamp >= startTime) {
                    visibleRenderPoints.add(p);
                }
            }
        }
        List<PeerSeries> visiblePeerSeries = new ArrayList<>();
        if (peerSeries != null) {
            for (PeerSeries series : peerSeries) {
                if (series == null || series.points == null || series.points.size() < 2) {
                    continue;
                }
                List<GlucosePoint> renderPeer = DataSmoothing.smoothNativePoints(
                        series.points,
                        smoothingMinutes,
                        collapseMinutes);
                ArrayList<GlucosePoint> visiblePeerPoints = new ArrayList<>();
                if (renderPeer != null) {
                    for (GlucosePoint p : renderPeer) {
                        if (p.timestamp >= startTime) {
                            visiblePeerPoints.add(p);
                        }
                    }
                }
                if (visiblePeerPoints.size() >= 2) {
                    visiblePeerSeries.add(new PeerSeries(
                            series.sensorId,
                            series.viewMode,
                            series.color,
                            visiblePeerPoints,
                            series.hasCalibration));
                }
            }
        }

        boolean hideInitialWhenCalibrated = hasCalibration &&
                CalibrationAccess.shouldHideInitialWhenCalibrated();
        boolean isRawModeForCal = (viewMode == 1 || viewMode == 3);
        // Determine which lines to show
        boolean hideRawSource = hideInitialWhenCalibrated && isRawModeForCal;
        boolean hideAutoSource = hideInitialWhenCalibrated && !isRawModeForCal;
        // With a model every lane comes from it — the other signal in a dual
        // mode, the source behind a calibration — so the legacy lanes are off.
        boolean showAuto = !modelDrivesPrimary && !hideAutoSource && (viewMode == 0 || viewMode == 2 || viewMode == 3);
        boolean showRaw = !modelDrivesPrimary && !hideRawSource && (viewMode == 1 || viewMode == 2 || viewMode == 3);

        // Determine line colors based on ViewMode and Calibration
        int autoColor = lineColor; // Default Primary
        int rawColor = lineColor; // Default Primary

        if (viewMode == 2) { // Auto+Raw
            if (hasCalibration) {
                autoColor = lineColorSecondary;
                rawColor = lineColorTertiary;
            } else {
                autoColor = lineColor;
                rawColor = lineColorSecondary;
            }
        } else if (viewMode == 3) { // Raw+Auto
            if (hasCalibration) {
                rawColor = lineColorSecondary;
                autoColor = lineColorTertiary;
            } else {
                rawColor = lineColor;
                autoColor = lineColorSecondary;
            }
        } else {
            // Single Modes (0 or 1)
            if (hasCalibration) {
                // If calibrated, the base line becomes Secondary (Calibrated line is Primary)
                // Whether it's Auto or Raw mode, the uncalibrated line is demoted
                autoColor = lineColorSecondary;
                rawColor = lineColorSecondary;
            } else {
            }
        }

        boolean thresholdColorAuto = !hasCalibration && (viewMode == 0 || viewMode == 2);
        boolean thresholdColorRaw = !hasCalibration && (viewMode == 1 || viewMode == 3);
        boolean thresholdColorCalibrated = hasCalibration;

        // Target Range (Get from Natives or Defaults)
        float targetLow = GlucoseRangeColors.defaultLow(isMmol);
        float targetHigh = GlucoseRangeColors.defaultHigh(isMmol);
        float veryLowThreshold = GlucoseRangeColors.defaultVeryLow(isMmol);
        float veryHighThreshold = GlucoseRangeColors.defaultVeryHigh(isMmol);
        try {
            float nLow = Natives.targetlow();
            float nHigh = Natives.targethigh();
            float nVeryLow = Natives.alarmverylow();
            float nVeryHigh = Natives.alarmveryhigh();
            if (nLow > 0)
                targetLow = nLow;
            if (nHigh > 0)
                targetHigh = nHigh;
            if (nVeryLow > 0)
                veryLowThreshold = nVeryLow;
            if (nVeryHigh > 0)
                veryHighThreshold = nVeryHigh;
        } catch (Throwable t) {
        }

        List<NotificationPredictionSeries> predictionSeries = showPredictionOverlay
                ? resolvePredictionOverlay(
                        context,
                        data,
                        isMmol,
                        viewMode,
                        hasCalibration,
                        calibrationSensorId,
                        targetLow,
                        targetHigh,
                        predictionBatch)
                : Collections.emptyList();
        // Peer prediction overlays — one per peer series, so the simulation
        // extends every drawn line (matching the dashboard), not just the primary.
        // Each peer is forecast with its own calibration state: a calibrated peer
        // is drawn at its calibrated value, and the forecast that continues that
        // line is the CALIBRATED one. Passing a blanket "uncalibrated" here threw
        // that forecast away, so a calibrated secondary sensor had no prediction.
        java.util.List<List<NotificationPredictionSeries>> peerPredictionSeries = new ArrayList<>();
        if (showPredictionOverlay && peerSeries != null) {
            for (PeerSeries ps : peerSeries) {
                if (!peerPredictionEligible(ps, now)) {
                    peerPredictionSeries.add(Collections.emptyList());
                    continue;
                }
                peerPredictionSeries.add(resolvePredictionOverlay(
                        context, ps.points, isMmol, ps.viewMode, ps.hasCalibration, ps.sensorId,
                        targetLow, targetHigh, predictionBatch));
            }
        }

        long chartEndTime = now;
        long predictionEnd = 0L;
        for (NotificationPredictionSeries series : predictionSeries) {
            if (series == null || series.points == null || series.points.isEmpty()) {
                continue;
            }
            NotificationPredictionPoint last = series.points.get(series.points.size() - 1);
            if (last != null) {
                predictionEnd = Math.max(predictionEnd, last.timestamp);
            }
        }
        for (List<NotificationPredictionSeries> peerList : peerPredictionSeries) {
            for (NotificationPredictionSeries series : peerList) {
                if (series == null || series.points == null || series.points.isEmpty()) {
                    continue;
                }
                NotificationPredictionPoint last = series.points.get(series.points.size() - 1);
                if (last != null) {
                    predictionEnd = Math.max(predictionEnd, last.timestamp);
                }
            }
        }
        if (predictionEnd > now) {
            chartEndTime = Math.min(predictionEnd, now + predictionLeadMillis(duration));
        }
        long chartDuration = duration + Math.max(0L, chartEndTime - now);
        List<NotificationPredictionSeries> visiblePredictionSeries = new ArrayList<>();
        for (NotificationPredictionSeries series : predictionSeries) {
            if (series == null || series.points == null) {
                continue;
            }
            ArrayList<NotificationPredictionPoint> validSeriesPoints = new ArrayList<>();
            for (NotificationPredictionPoint point : series.points) {
                if (point != null && point.timestamp > 0L) {
                    validSeriesPoints.add(point);
                }
            }
            if (validSeriesPoints.size() < 2) {
                continue;
            }
            int firstVisibleIndex = -1;
            int lastVisibleIndex = -1;
            for (int index = 0; index < validSeriesPoints.size(); index++) {
                long timestamp = validSeriesPoints.get(index).timestamp;
                if (firstVisibleIndex < 0 && timestamp >= startTime) {
                    firstVisibleIndex = index;
                }
                if (timestamp <= chartEndTime) {
                    lastVisibleIndex = index;
                }
            }
            if (firstVisibleIndex < 0 || lastVisibleIndex < 0) {
                continue;
            }
            int predictionStartIndex = Math.max(0, firstVisibleIndex - 1);
            int predictionEndIndex = Math.min(validSeriesPoints.size() - 1, lastVisibleIndex + 1);
            ArrayList<NotificationPredictionPoint> visibleSeriesPoints = new ArrayList<>();
            for (int index = predictionStartIndex; index <= predictionEndIndex; index++) {
                visibleSeriesPoints.add(validSeriesPoints.get(index));
            }
            if (visibleSeriesPoints.size() >= 2) {
                visiblePredictionSeries.add(new NotificationPredictionSeries(series.kind, visibleSeriesPoints,
                        anchorPredictionBand(series, modelDrivesPrimary ? model.getPrimary() : null,
                                renderSource, viewMode, hasCalibration, calibrationSensorId, ribbonEnabled)));
            }
        }

        // Calculate Y range
        // Standard Strategy: Expand to fit Data, BUT ensure we cover Target Range +
        // Buffer to ensure target lines don't touch edges (User Request: "small gap")
        // approx 10mg/dl or 0.6mmol gap
        float bufferVal = isMmol ? 0.6f : 10.0f;

        float minY = targetLow - bufferVal;
        float maxY = targetHigh + bufferVal;

        for (GlucosePoint p : visiblePoints) {
            if (showAuto && p.value > 0) {
                minY = Math.min(minY, p.value);
                maxY = Math.max(maxY, p.value);
            }
            if (showRaw && p.rawValue > 0) {
                minY = Math.min(minY, p.rawValue);
                maxY = Math.max(maxY, p.rawValue);
            }
        }
        // The stored peer values only bound the chart when they are what gets drawn.
        // With a model the peer lines are the model's (below), and a calibrated
        // peer's stored value is its uncalibrated source — counting it stretched the
        // axis to a level no line reaches.
        if (!modelDrivesPeers) for (PeerSeries series : visiblePeerSeries) {
            boolean peerAuto = showsAuto(series.viewMode);
            boolean peerRaw = showsRaw(series.viewMode);
            for (GlucosePoint p : series.points) {
                if (peerAuto && p.value > 0) {
                    minY = Math.min(minY, p.value);
                    maxY = Math.max(maxY, p.value);
                }
                if (peerRaw && p.rawValue > 0) {
                    minY = Math.min(minY, p.rawValue);
                    maxY = Math.max(maxY, p.rawValue);
                }
            }
        }
        // Peer forecasts are drawn as plain lines (no band), so their values bound
        // the chart the way the dashboard's do.
        for (List<NotificationPredictionSeries> peerList : peerPredictionSeries) {
            for (NotificationPredictionSeries series : peerList) {
                if (series == null || series.points == null) continue;
                for (NotificationPredictionPoint point : series.points) {
                    if (point == null || point.timestamp < startTime || point.timestamp > chartEndTime) continue;
                    if (!Float.isFinite(point.value) || point.value <= 0.1f) continue;
                    minY = Math.min(minY, point.value);
                    maxY = Math.max(maxY, point.value);
                }
            }
        }
        for (NotificationPredictionSeries series : visiblePredictionSeries) {
            boolean primaryPrediction = isPrimaryPrediction(series, viewMode);
            for (NotificationPredictionPoint point : series.points) {
                if (point.value > 0) {
                    tk.glucodata.chart.PredictionBand band = predictionBand(series);
                    if (primaryPrediction || band.isAnchored()) {
                        GlucoseUncertainty bounds = band.bounds(point.value, point.confidence, isMmol);
                        minY = Math.min(minY, bounds.getLower());
                        maxY = Math.max(maxY, bounds.getUpper());
                    } else {
                        minY = Math.min(minY, point.value);
                        maxY = Math.max(maxY, point.value);
                    }
                }
            }
        }
        if (model != null) {
            for (tk.glucodata.chart.ChartSeriesModel series : model.getSeries()) {
                ArrayList<tk.glucodata.chart.ChartRun> visibleRuns = new ArrayList<>(series.getRuns());
                for (tk.glucodata.chart.ChartLane lane : series.getSecondaryLanes()) {
                    visibleRuns.addAll(lane.getRuns());
                }
                for (tk.glucodata.chart.ChartRun run : visibleRuns) {
                    for (tk.glucodata.chart.ChartPointModel p : run.getPoints()) {
                        if (p.getTimestamp() < startTime || p.getValue() <= 0.1f) continue;
                        minY = Math.min(minY, p.getValue());
                        maxY = Math.max(maxY, p.getValue());
                        if (ribbonEnabled && p.getUncertainty() != null && p.getUncertainty().isUsable()) {
                            minY = Math.min(minY, p.getUncertainty().getLower());
                            maxY = Math.max(maxY, p.getUncertainty().getUpper());
                        }
                    }
                }
            }
        } else if (hasCalibration) {
            for (GlucosePoint p : visiblePoints) {
                float calVal = resolveCalibratedValue(p, isRawModeForCal, calibrationSensorId);
                if (calVal > 0.1f) {
                    minY = Math.min(minY, calVal);
                    maxY = Math.max(maxY, calVal);
                }
            }
        }

        if (ribbonEnabled && !modelDrivesPrimary) {
            for (tk.glucodata.chart.ChartPointModel point : legacyRibbonPoints(visibleRenderPoints, viewMode, hasCalibration, calibrationSensorId)) {
                if (point.getUncertainty() != null && point.getUncertainty().isUsable()) {
                    minY = Math.min(minY, point.getUncertainty().getLower());
                    maxY = Math.max(maxY, point.getUncertainty().getUpper());
                }
            }
        }

        // Add robust extra cosmetic buffer (10%) so lines don't touch edges exact
        // SKIP buffer in ALL modes to maximize visible signal (request: "fill all
        // available space")
        float range = maxY - minY;
        if (range == 0)
            range = 1; // avoid div by zero

        // No extra buffer padding
        // minY -= range * 0.05f;
        // maxY += range * 0.05f;

        // Paints
        Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        gridPaint.setColor(gridColor); // 0x22000000 or 0x33FFFFFF
        gridPaint.setStrokeWidth(1);
        gridPaint.setStyle(Paint.Style.STROKE);

        // Target Range Shade Paint
        // Very subtle shade (5% opacity)
        // If Dark Mode: 0x0D4CAF50 (Green ~5%)
        // If Light Mode: 0x0D4CAF50
        Paint targetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        targetPaint.setStyle(Paint.Style.FILL);
        targetPaint.setColor(0x0D4CAF50); // ~5% Green

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(textColor);
        textPaint.setTextSize(12 * dm.density);
        try {
            android.graphics.Typeface tf = androidx.core.content.res.ResourcesCompat.getFont(context,
                    R.font.ibm_plex_sans_var);
            textPaint.setTypeface(tf);
        } catch (Throwable t) {
            // ignore
        }

        Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        linePaint.setStyle(Paint.Style.STROKE);
        float strokeWidth = (compactMode ? 1.5f : 2.0f) * dm.density;
        linePaint.setStrokeWidth(strokeWidth);

        float yRange = maxY - minY;

        // DRAW TARGET RANGE SHADING (if enabled)
        if (showTargetRange && yRange > 0) {
            float yHigh = chartBottom - ((targetHigh - minY) / yRange) * chartHeight;
            float yLow = chartBottom - ((targetLow - minY) / yRange) * chartHeight;

            // Canvas draws rect Top to Bottom
            // yHigh is visually HIGHER (smaller Y coordinate)
            // yLow is visually LOWER (larger Y coordinate)
            if (yHigh < chartTop)
                yHigh = chartTop;
            if (yLow > chartBottom)
                yLow = chartBottom;

            if (yLow > yHigh) {
                canvas.drawRect(chartLeft, yHigh, chartRight, yLow, targetPaint);
            }
        }

        // Check if collapsed (from Notify.java: passed 100 for collapsed, 180 for
        // expanded)
        boolean isCollapsed = compactMode || (height < 150);

        // Draw grid lines (3 horizontal)
        // yRange already calculated above
        float textHeight = textPaint.getTextSize();
        // Generous offset (e.g. 8dp)
        float gridLabelOffset = 4 * dm.density;

        // Store Y-label bounds for intersection testing
        List<android.graphics.RectF> yLabelRects = new ArrayList<>();

        for (int i = 1; i <= 3; i++) {
            float yVal = minY + yRange * (i / 4.0f);
            float y = chartBottom - ((yVal - minY) / yRange) * chartHeight;

            // Y label - Only if NOT collapsed
            float lineStart = chartLeft; // Default start

            if (!isCollapsed) {
                String label = String.valueOf(Math.round(yVal));
                textPaint.setTextAlign(Paint.Align.LEFT);
                float labelWidth = textPaint.measureText(label);

                // Text position
                float textX = chartLeft + 4 * dm.density;
                canvas.drawText(label, textX, y + textHeight / 3, textPaint);

                // Capture bounds (with padding) for line breaking
                float pad = 4 * dm.density;
                android.graphics.RectF rect = new android.graphics.RectF(
                        textX - pad,
                        y - textHeight * 0.8f - pad,
                        textX + labelWidth + pad,
                        y + textHeight * 0.4f + pad);
                yLabelRects.add(rect);

                // Line starts after label + offset
                lineStart = textX + labelWidth + gridLabelOffset;
            }

            if (lineStart < chartRight) {
                canvas.drawLine(lineStart, y, chartRight, y, gridPaint);
            }
        }

        // Draw X-axis hour labels and vertical grid lines
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(startTime);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.add(Calendar.HOUR_OF_DAY, 1);

        textPaint.setTextAlign(Paint.Align.CENTER);
        while (cal.getTimeInMillis() < chartEndTime) {
            float x = chartLeft + ((cal.getTimeInMillis() - startTime) / (float) chartDuration) * chartWidth;

            // X label inside chart area (bottom)
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            String label = String.valueOf(hour);

            // Label Y position
            float labelY = chartBottom - 3 * dm.density;

            float lineEnd = chartBottom; // Default end

            if (!isCollapsed) {
                canvas.drawText(label, x, labelY, textPaint);
                // Line ends before label (above it)
                lineEnd = labelY - textHeight - gridLabelOffset;
            }

            if (lineEnd > chartTop) {
                // Check for intersections with Y-labels (only if we have labels)
                List<float[]> gaps = new ArrayList<>();
                if (!yLabelRects.isEmpty()) {
                    for (android.graphics.RectF r : yLabelRects) {
                        if (x >= r.left && x <= r.right) {
                            gaps.add(new float[] { r.top, r.bottom });
                        }
                    }
                }

                // Draw line in segments skipping gaps
                if (gaps.isEmpty()) {
                    canvas.drawLine(x, chartTop, x, lineEnd, gridPaint);
                } else {
                    // Sort gaps by top Y
                    java.util.Collections.sort(gaps, new java.util.Comparator<float[]>() {
                        @Override
                        public int compare(float[] o1, float[] o2) {
                            return Float.compare(o1[0], o2[0]);
                        }
                    });

                    float currentY = chartTop;
                    for (float[] gap : gaps) {
                        // Draw segment before gap
                        if (gap[0] > currentY) {
                            // ensure we don't overshoot bottom
                            float segEnd = Math.min(gap[0], lineEnd);
                            if (segEnd > currentY) {
                                canvas.drawLine(x, currentY, x, segEnd, gridPaint);
                            }
                        }
                        // Skip gap
                        currentY = Math.max(currentY, gap[1]);
                    }
                    // Draw final segment
                    if (currentY < lineEnd) {
                        canvas.drawLine(x, currentY, x, lineEnd, gridPaint);
                    }
                }
            }

            cal.add(Calendar.HOUR_OF_DAY, 1);
        }

        if (ribbonEnabled) {
            canvas.save();
            canvas.clipRect(chartLeft, chartTop, chartRight, chartBottom);
            if (model != null) {
                for (tk.glucodata.chart.ChartSeriesModel series : model.getSeries()) {
                    int tint = series.isPrimary() ? lineColor : series.getColorArgb();
                    ArrayList<tk.glucodata.chart.ChartRun> runs = new ArrayList<>(series.getRuns());
                    for (tk.glucodata.chart.ChartLane lane : series.getSecondaryLanes()) {
                        if (lane.getKind() == tk.glucodata.chart.ChartLaneKind.AUTO) runs.addAll(lane.getRuns());
                    }
                    for (tk.glucodata.chart.ChartRun run : runs) drawUncertaintyRibbon(canvas, run.getPoints(),
                            startTime, chartDuration, chartLeft, chartBottom, chartWidth, chartHeight, minY, yRange, tint);
                }
            }
            if (!modelDrivesPrimary) drawUncertaintyRibbon(canvas,
                    legacyRibbonPoints(visibleRenderPoints, viewMode, hasCalibration, calibrationSensorId),
                    startTime, chartDuration, chartLeft, chartBottom, chartWidth, chartHeight, minY, yRange, lineColor);
            if (!modelDrivesPeers) for (PeerSeries peer : visiblePeerSeries) drawUncertaintyRibbon(canvas,
                    legacyRibbonPoints(peer.points, peer.viewMode, false, peer.sensorId),
                    startTime, chartDuration, chartLeft, chartBottom, chartWidth, chartHeight, minY, yRange, peer.color);
            canvas.restore();
        }

        if (modelDrivesPeers) {
            for (tk.glucodata.chart.ChartSeriesModel series : model.getPeers()) {
                paintRuns(canvas, linePaint, series, startTime, chartDuration, chartLeft, chartBottom, chartWidth,
                        chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold, veryHighThreshold,
                        isMmol, isDark, lineColor, lineColorSecondary, lineColorTertiary, viewMode, hasCalibration,
                        primaryIdentityColor);
            }
        } else if (!visiblePeerSeries.isEmpty()) {
            float primaryStrokeWidth = linePaint.getStrokeWidth();
            linePaint.setStrokeWidth(primaryStrokeWidth * 0.78f);
            for (PeerSeries series : visiblePeerSeries) {
                boolean peerAuto = showsAuto(series.viewMode);
                boolean peerRaw = showsRaw(series.viewMode);
                if (peerRaw) {
                    ArrayList<Long> timestamps = new ArrayList<>(series.points.size());
                    ArrayList<Float> values = new ArrayList<>(series.points.size());
                    for (GlucosePoint p : series.points) {
                        timestamps.add(p.timestamp);
                        values.add(p.rawValue);
                    }
                    drawSubtlePeerSeries(
                            canvas,
                            linePaint,
                            timestamps,
                            values,
                            startTime,
                            chartDuration,
                            chartLeft,
                            chartBottom,
                            chartWidth,
                            chartHeight,
                            minY,
                            yRange,
                            targetLow,
                            targetHigh,
                            veryLowThreshold,
                            veryHighThreshold,
                            isMmol,
                            series.color,
                            isDark,
                            peerPassAlpha(peerRaw, peerAuto, true));
                }
                if (peerAuto) {
                    ArrayList<Long> timestamps = new ArrayList<>(series.points.size());
                    ArrayList<Float> values = new ArrayList<>(series.points.size());
                    for (GlucosePoint p : series.points) {
                        timestamps.add(p.timestamp);
                        values.add(p.value);
                    }
                    drawSubtlePeerSeries(
                            canvas,
                            linePaint,
                            timestamps,
                            values,
                            startTime,
                            chartDuration,
                            chartLeft,
                            chartBottom,
                            chartWidth,
                            chartHeight,
                            minY,
                            yRange,
                            targetLow,
                            targetHigh,
                            veryLowThreshold,
                            veryHighThreshold,
                            isMmol,
                            series.color,
                            isDark,
                            peerPassAlpha(peerRaw, peerAuto, false));
                }
            }
            linePaint.setStrokeWidth(primaryStrokeWidth);
        }

        ArrayList<Long> autoTimestamps = null;
        ArrayList<Float> autoValues = null;
        ArrayList<Long> rawTimestamps = null;
        ArrayList<Float> rawValues = null;
        boolean drawAutoLine = showAuto && !visibleRenderPoints.isEmpty();
        boolean drawRawLine = showRaw && !visibleRenderPoints.isEmpty();
        boolean autoIsPrimary = autoColor == lineColor;
        boolean rawIsPrimary = rawColor == lineColor;

        if (drawAutoLine) {
            autoTimestamps = new ArrayList<>(visibleRenderPoints.size());
            autoValues = new ArrayList<>(visibleRenderPoints.size());
            for (GlucosePoint p : visibleRenderPoints) {
                autoTimestamps.add(p.timestamp);
                autoValues.add(p.value);
            }
        }
        if (drawRawLine) {
            rawTimestamps = new ArrayList<>(visibleRenderPoints.size());
            rawValues = new ArrayList<>(visibleRenderPoints.size());
            for (GlucosePoint p : visibleRenderPoints) {
                rawTimestamps.add(p.timestamp);
                rawValues.add(p.rawValue);
            }
        }

        // Draw companion auto/raw lines first so the primary line stays visually dominant.
        if (drawAutoLine && !autoIsPrimary) {
            drawNotificationSourceSeries(
                    canvas,
                    linePaint,
                    autoTimestamps,
                    autoValues,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    isMmol,
                    autoColor,
                    thresholdColorAuto,
                    autoColor == lineColor ? primaryIdentityColor : 0,
                    notificationLineAlpha(autoColor, lineColor, lineColorSecondary),
                    notificationThresholdAlpha(autoColor, lineColor, lineColorSecondary),
                    notificationStrokeScale(autoColor, lineColor, lineColorSecondary));
        }
        if (drawRawLine && !rawIsPrimary) {
            drawNotificationSourceSeries(
                    canvas,
                    linePaint,
                    rawTimestamps,
                    rawValues,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    isMmol,
                    rawColor,
                    thresholdColorRaw,
                    rawColor == lineColor ? primaryIdentityColor : 0,
                    notificationLineAlpha(rawColor, lineColor, lineColorSecondary),
                    notificationThresholdAlpha(rawColor, lineColor, lineColorSecondary),
                    notificationStrokeScale(rawColor, lineColor, lineColorSecondary));
        }

        if (drawAutoLine && autoIsPrimary) {
            drawNotificationSourceSeries(
                    canvas,
                    linePaint,
                    autoTimestamps,
                    autoValues,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    isMmol,
                    autoColor,
                    thresholdColorAuto,
                    primaryIdentityColor,
                    notificationLineAlpha(autoColor, lineColor, lineColorSecondary),
                    notificationThresholdAlpha(autoColor, lineColor, lineColorSecondary),
                    notificationStrokeScale(autoColor, lineColor, lineColorSecondary));
        }
        if (drawRawLine && rawIsPrimary) {
            drawNotificationSourceSeries(
                    canvas,
                    linePaint,
                    rawTimestamps,
                    rawValues,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    isMmol,
                    rawColor,
                    thresholdColorRaw,
                    primaryIdentityColor,
                    notificationLineAlpha(rawColor, lineColor, lineColorSecondary),
                    notificationThresholdAlpha(rawColor, lineColor, lineColorSecondary),
                    notificationStrokeScale(rawColor, lineColor, lineColorSecondary));
        }

        // Draw the primary line from the model — values and look already decided.
        if (modelDrivesPrimary) {
            // The calibration preview underneath, where the model has one: the
            // live calibration where it differs from the frozen line, faint and
            // thin so it never reads as the value.
            for (tk.glucodata.chart.ChartLane lane : model.getPrimary().getSecondaryLanes()) {
                if (lane.getKind() != tk.glucodata.chart.ChartLaneKind.CALIBRATION_PREVIEW) continue;
                float baseStroke = linePaint.getStrokeWidth();
                for (tk.glucodata.chart.ChartRun run : lane.getRuns()) {
                    List<tk.glucodata.chart.ChartPointModel> pts = run.getPoints();
                    if (pts.size() < 2) continue;
                    ArrayList<Long> ts = new ArrayList<>(pts.size());
                    ArrayList<Float> vs = new ArrayList<>(pts.size());
                    for (tk.glucodata.chart.ChartPointModel p : pts) { ts.add(p.getTimestamp()); vs.add(p.getValue()); }
                    drawNotificationSourceSeries(
                            canvas, linePaint, ts, vs, startTime, chartDuration, chartLeft, chartBottom,
                            chartWidth, chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold,
                            veryHighThreshold, isMmol, lineColor, false, primaryIdentityColor,
                            0.45f, 0.45f, 0.5f);
                }
                linePaint.setStrokeWidth(baseStroke);
            }
            paintRuns(canvas, linePaint, model.getPrimary(), startTime, chartDuration, chartLeft, chartBottom,
                    chartWidth, chartHeight, minY, yRange, targetLow, targetHigh, veryLowThreshold,
                    veryHighThreshold, isMmol, isDark, lineColor, lineColorSecondary, lineColorTertiary, viewMode,
                    hasCalibration, primaryIdentityColor);
        }
        // Draw Calibrated Line (Primary)
        if (!modelDrivesPrimary && hasCalibration && !visibleRenderPoints.isEmpty()) {
            boolean isRawModeforCal = (viewMode == 1 || viewMode == 3);
            ArrayList<Long> timestamps = new ArrayList<>(visibleRenderPoints.size());
            ArrayList<Float> values = new ArrayList<>(visibleRenderPoints.size());

            for (GlucosePoint renderPoint : visibleRenderPoints) {
                timestamps.add(renderPoint.timestamp);
                values.add(resolveCalibratedValue(renderPoint, isRawModeforCal, calibrationSensorId));
            }

            drawNotificationSourceSeries(
                    canvas,
                    linePaint,
                    timestamps,
                    values,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    isMmol,
                    lineColor,
                    thresholdColorCalibrated,
                    primaryIdentityColor,
                    DASHBOARD_PRIMARY_LINE_ALPHA,
                    DASHBOARD_PRIMARY_THRESHOLD_ALPHA,
                    DASHBOARD_PRIMARY_STROKE_SCALE);
        }

        for (NotificationPredictionSeries series : visiblePredictionSeries) {
            drawPredictionSeries(
                    canvas,
                    linePaint,
                    dm,
                    series,
                    isMmol,
                    viewMode,
                    hasCalibration,
                    lineColor,
                    lineColorSecondary,
                    lineColorTertiary,
                    startTime,
                    chartDuration,
                    chartLeft,
                    chartBottom,
                    chartWidth,
                    chartHeight,
                    minY,
                    yRange);
        }

        // Peer prediction lines (subtle, desaturated peer color, no band).
        for (int peerIdx = 0; peerIdx < peerPredictionSeries.size(); peerIdx++) {
            if (peerSeries == null || peerIdx >= peerSeries.size()) {
                break;
            }
            int peerColor = withAlpha(
                    dashboardPeerLineBase(peerSeries.get(peerIdx).color, isDark),
                    DASHBOARD_PEER_LINE_ALPHA);
            for (NotificationPredictionSeries series : peerPredictionSeries.get(peerIdx)) {
                drawPredictionSeries(
                        canvas,
                        linePaint,
                        dm,
                        series,
                        isMmol,
                        peerSeries.get(peerIdx).viewMode,
                        peerSeries.get(peerIdx).hasCalibration,
                        peerColor,
                        peerColor,
                        peerColor,
                        startTime,
                        chartDuration,
                        chartLeft,
                        chartBottom,
                        chartWidth,
                        chartHeight,
                        minY,
                        yRange,
                        true);
            }
        }

        return bitmap;
    }
}
