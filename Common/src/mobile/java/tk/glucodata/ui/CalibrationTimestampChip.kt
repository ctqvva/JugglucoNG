package tk.glucodata.ui

import androidx.annotation.Keep
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

internal fun calibrationTimestampOffsetFromBottomPx(
    chipHeightPx: Int,
    axisBottomInsetPx: Float,
    textHeightPx: Int,
    textFirstBaselinePx: Float,
): Int {
    val baselineInChip = (chipHeightPx - textHeightPx) / 2f + textFirstBaselinePx
    return (chipHeightPx - axisBottomInsetPx - baselineInChip).roundToInt()
}

// Keep placement outside the large chart lambda: R8 has miscompiled its captured
// baseline arithmetic in signed builds. Bottom anchoring also eliminates the plot
// height from this calculation rather than relying on a duplicated top coordinate.
@Keep
@Composable
internal fun BoxScope.CalibrationTimestampChip(
    timestamp: Long,
    xPx: Float,
    axisBottomInsetPx: Float,
    textMeasurer: TextMeasurer,
) {
    val locale = Locale.getDefault()
    val zone = TimeZone.getDefault()
    val time = remember(timestamp, locale, zone) {
        SimpleDateFormat("HH:mm", locale).apply { timeZone = zone }.format(Date(timestamp))
    }
    val style = MaterialTheme.typography.labelSmall
    val height = 24.dp
    val heightPx = with(LocalDensity.current) { height.roundToPx() }
    val textLayout = remember(time, style, textMeasurer) {
        textMeasurer.measure(time, style, maxLines = 1, softWrap = false)
    }
    val offsetY = calibrationTimestampOffsetFromBottomPx(
        heightPx,
        axisBottomInsetPx,
        textLayout.size.height,
        textLayout.firstBaseline,
    )
    Box(
        modifier = Modifier
            .align(Alignment.BottomStart)
            .zIndex(1f)
            .offset { IntOffset(xPx.toInt(), offsetY) }
            .graphicsLayer { translationX = -size.width / 2f }
            .height(height)
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = time,
            style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
