package tk.glucodata.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import tk.glucodata.R

/**
 * What the phone shows when a reading is tapped and the journal is on: add a
 * journal item against that reading, or calibrate it. With the journal off the
 * caller skips this and goes straight to calibration.
 */
@Composable
fun ReadingActionChooser(
    hasCalibration: Boolean,
    onAddCarbs: () -> Unit,
    onAddInsulin: () -> Unit,
    onCalibrate: () -> Unit,
) {
    val journal by tk.glucodata.WearJournalSync.journal.collectAsState()
    val state = rememberScalingLazyListState(initialCenterItemIndex = 0)
    ScreenScaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            state = state,
            // A three-action menu needs only the space needed to expose its
            // last button, not auto-centering's half-screen trailing spacer.
            autoCentering = null,
            contentPadding = PaddingValues(start = 18.dp, top = 32.dp, end = 18.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item { tk.glucodata.ui.WearSectionTitle(stringResource(R.string.wear_reading_actions_title)) }
            item {
                Button(
                    onClick = onCalibrate,
                    label = {
                        Text(
                            stringResource(
                                if (hasCalibration) R.string.wear_calibration_edit
                                else R.string.calibrate_action,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (journal.enabled) {
                item {
                    Button(
                        onClick = onAddCarbs,
                        label = { Text(stringResource(R.string.wear_journal_carbs)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    Button(
                        onClick = onAddInsulin,
                        label = { Text(stringResource(R.string.wear_journal_insulin)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
