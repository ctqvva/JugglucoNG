package tk.glucodata.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.readableOn

/**
 * M3 Expressive styled Switch with checkmark icon when checked.
 * Use this everywhere instead of the regular Switch() for consistent styling.
 *
 * @param interactionSource Pass the one of a row that toggles this switch, so pressing the row
 * shows on the switch.
 */
@Composable
fun StyledSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null
) {
    val defaults = SwitchDefaults.colors()
    val checkedIconColor = defaults.checkedIconColor.readableOn(
        defaults.checkedThumbColor, MaterialTheme.colorScheme.primary, minRatio = 3f
    )
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
        interactionSource = interactionSource,
        colors = defaults.copy(checkedIconColor = checkedIconColor),
        thumbContent = if (checked) {
            {
                Icon(
                    imageVector = Symbols.CheckFilled,
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize)
                )
            }
        } else null
    )
}
