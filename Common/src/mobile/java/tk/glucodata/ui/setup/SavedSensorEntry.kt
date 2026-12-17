package tk.glucodata.ui.setup

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.DeviceCardDefaults
import tk.glucodata.ui.components.cardShape

/**
 * One sensor in a saved/account list: the ID first (it is what the user matches against the
 * sensor's label), where it stands, and its actions underneath, wrapping when a locale's labels
 * are long.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SavedSensorEntry(
    title: String,
    status: String,
    detail: String?,
    // AiDex retains its grouped list. Ottai and Syai show independent device cards.
    position: CardPosition? = null,
    expandable: Boolean = false,
    actions: (@Composable FlowRowScope.() -> Unit)? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = position?.let { cardShape(it) } ?: DeviceCardDefaults.Shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        val canExpand = expandable && (detail != null || actions != null)
        var expanded by remember(title) { mutableStateOf(false) }
        val toggle = if (canExpand) Modifier.clickable(
            role = Role.Button,
            onClickLabel = stringResource(if (expanded) R.string.collapse_action else R.string.expand_action),
        ) { expanded = !expanded } else Modifier
        // The clipped card owns the disclosure target, including its padding. Child buttons
        // consume their own taps and remain separate accessibility actions.
        Column(Modifier.fillMaxWidth().then(toggle).padding(16.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMediumEmphasized.copy(fontFeatureSettings = "tnum"),
                    )
                    Spacer(Modifier.size(4.dp))
                    Text(
                        status,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (canExpand) {
                    val angle by animateFloatAsState(
                        targetValue = if (expanded) 180f else 0f,
                        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                        label = "savedSensorChevron",
                    )
                    Spacer(Modifier.width(12.dp))
                    Icon(
                        Symbols.ExpandMoreFilled,
                        modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = angle },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (canExpand) {
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec(), expandFrom = Alignment.Top) +
                        fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                    exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec(), shrinkTowards = Alignment.Top) +
                        fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                ) {
                    Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        if (detail != null) {
                            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                        if (actions != null) SavedSensorActions(actions)
                    }
                }
            } else {
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (actions != null) {
                    Spacer(Modifier.size(12.dp))
                    SavedSensorActions(actions)
                }
            }
        }
    }
}

@Composable
private fun SavedSensorActions(actions: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        content = actions,
    )
}
