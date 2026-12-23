package tk.glucodata.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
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
    ScreenScaffold(timeText = { TimeText() }) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            tk.glucodata.ui.WearSectionTitle(stringResource(R.string.wear_reading_actions_title))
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
            if (journal.enabled) {
                Button(
                    onClick = onAddCarbs,
                    label = { Text(stringResource(R.string.wear_journal_carbs)) },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
                Button(
                    onClick = onAddInsulin,
                    label = { Text(stringResource(R.string.wear_journal_insulin)) },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }
        }
    }
}
