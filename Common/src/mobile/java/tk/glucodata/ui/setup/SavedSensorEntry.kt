package tk.glucodata.ui.setup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
        val header = if (canExpand) Modifier.clickable(
            role = Role.Button,
            onClickLabel = stringResource(if (expanded) R.string.collapse_action else R.string.expand_action),
        ) { expanded = !expanded } else Modifier
        Column(Modifier.padding(16.dp)) {
            Row(header.fillMaxWidth().then(if (canExpand) Modifier.heightIn(min = 48.dp) else Modifier)) {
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
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        if (expanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (canExpand && !expanded) return@Column
            if (detail != null) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (actions != null) {
                Spacer(Modifier.size(12.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}
