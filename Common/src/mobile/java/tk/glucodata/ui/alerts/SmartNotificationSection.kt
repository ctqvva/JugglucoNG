@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui.alerts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.SmartNotificationSettings
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols

@Composable
internal fun SmartNotificationSection() {
    var settings by remember { mutableStateOf(AlertRepository.loadSmartNotification()) }
    fun update(next: SmartNotificationSettings) {
        AlertRepository.saveSmartNotification(next)
        settings = next
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ExpressiveToggleCard(
            icon = Symbols.SnoozeFilled,
            title = stringResource(R.string.smart_notification),
            subtitle = stringResource(R.string.smart_notification_description),
            checked = settings.enabled,
            onCheckedChange = { update(settings.copy(enabled = it)) },
        )
        if (settings.enabled) {
            SmartNotificationDurationRow(
                title = stringResource(R.string.smart_notification_quiet_minutes),
                minutes = settings.quietMinutes,
                range = SmartNotificationSettings.durationRange,
                position = CardPosition.TOP,
                onSave = { update(settings.copy(quietMinutes = it)) },
            )
            SmartNotificationDurationRow(
                title = stringResource(R.string.smart_notification_lookback_minutes),
                minutes = settings.lookbackMinutes,
                range = SmartNotificationSettings.lookbackRange,
                position = CardPosition.BOTTOM,
                onSave = { update(settings.copy(lookbackMinutes = it)) },
            )
        }
    }
}

@Composable
private fun SmartNotificationDurationRow(
    title: String,
    minutes: Int,
    range: IntRange,
    position: CardPosition,
    onSave: (Int) -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    SettingsItem(
        title = title,
        subtitle = stringResource(R.string.minutes_short_format, minutes),
        position = position,
        onClick = { editing = true },
    )
    if (editing) {
        var draft by rememberSaveable { mutableStateOf(minutes.toString()) }
        val validMinutes = draft.toIntOrNull()?.takeIf { it in range }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text(stringResource(R.string.minutes)) },
                    supportingText = { Text("${range.first}–${range.last}") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = draft.isNotEmpty() && validMinutes == null,
                    singleLine = true,
                )
            },
            confirmButton = {
                FilledTonalButton(
                    onClick = {
                        validMinutes?.let(onSave)
                        editing = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                    enabled = validMinutes != null,
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { editing = false },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
