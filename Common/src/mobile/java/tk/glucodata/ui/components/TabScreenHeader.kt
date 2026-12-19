package tk.glucodata.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tk.glucodata.ui.FontScaleCap
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.util.rememberAdaptiveWindowMetrics

/**
 * Geometry shared by the top-level tabs (Statistics, Sensors, Settings). They have no top
 * app bar — the title scrolls with the page — so this object is what keeps the three pages
 * starting and ending in the same place.
 */
object TabScreenDefaults {
    /** Screen gutter; cards and section labels start here. */
    val Gutter: Dp = 16.dp

    /** Clearance under the last item, so it can scroll clear of the screen edge. */
    val BottomPadding: Dp = 32.dp

    /** Bottom clearance on a tab with a FAB: the 56dp FAB, its 16dp margin, then [BottomPadding]. */
    val BottomPaddingWithFab: Dp = 104.dp

    /** Top system inset shared by top-level tabs that scroll behind the transparent status bar. */
    @Composable
    fun statusBarTopInset(): Dp =
        WindowInsets.safeDrawing.only(WindowInsetsSides.Top).asPaddingValues().calculateTopPadding()

    /**
     * Extra top breathing room below [topInset] for tabs that open with a [TabScreenHeader].
     * Keeps the header's centered 48dp trailing action button (e.g. Share, Previous) clear of the
     * status bar while reclaiming dead space below tall cutouts.
     */
    internal fun topPaddingForInset(topInset: Dp): Dp = when {
        topInset <= 0.dp -> Gutter
        topInset < 32.dp -> 8.dp
        else -> 4.dp
    }

    fun contentPadding(
        hasFab: Boolean = false,
        topInset: Dp = 0.dp,
    ) = PaddingValues(
        start = Gutter,
        end = Gutter,
        top = topInset + topPaddingForInset(topInset),
        bottom = if (hasFab) BottomPaddingWithFab else BottomPadding,
    )
}

/**
 * Keeps status bar icons readable once top-level tab content scrolls behind the transparent
 * status bar, while staying completely transparent at rest.
 */
@Composable
fun StatusBarScrollScrim(
    scrollableState: ScrollableState,
    topInset: Dp,
    modifier: Modifier = Modifier,
) {
    if (topInset <= 0.dp) return
    val hasContentUnderBar by remember(scrollableState) {
        derivedStateOf { scrollableState.canScrollBackward }
    }
    val scrimAlpha by animateFloatAsState(
        targetValue = if (hasContentUnderBar) 1f else 0f,
        animationSpec = ExpressiveMotion.defaultEffects(),
        label = "StatusBarScrollScrim",
    )
    val scrimColor = MaterialTheme.colorScheme.background
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(topInset)
            .drawBehind {
                if (scrimAlpha <= 0f) return@drawBehind
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to scrimColor.copy(alpha = 0.88f * scrimAlpha),
                        0.7f to scrimColor.copy(alpha = 0.6f * scrimAlpha),
                        1f to scrimColor.copy(alpha = 0f),
                    )
                )
            }
    )
}

/**
 * The large title at the top of a tab, with optional trailing actions (Statistics' share).
 *
 * The title sits [TabScreenDefaults.Gutter] inside the gutter — on the text inset of a card's
 * content rather than on the card's edge, which is where all three tabs have always put it.
 * Compact windows step down from `displaySmall` to `headlineMedium` so the title does not eat
 * a short screen. Type this large gains nothing from the largest text sizes and a long word
 * would break, so the title stops growing at the dense cap, on every tab alike.
 */
@Composable
fun TabScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val compact = rememberAdaptiveWindowMetrics().isCompact
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = TabScreenDefaults.Gutter, bottom = if (compact) 16.dp else 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val titleModifier = Modifier.weight(1f)
        FontScaleCap {
            Text(
                text = title,
                style = if (compact) {
                    MaterialTheme.typography.headlineMedium
                } else {
                    MaterialTheme.typography.displaySmall
                },
                modifier = titleModifier.semantics { heading() },
            )
        }
        // Actions centre on the title without adding height: a 48dp icon button made the
        // Statistics header taller than the other tabs', so its content started lower.
        Row(
            modifier = Modifier.layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                layout(placeable.width, 0) { placeable.place(0, -placeable.height / 2) }
            },
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}
