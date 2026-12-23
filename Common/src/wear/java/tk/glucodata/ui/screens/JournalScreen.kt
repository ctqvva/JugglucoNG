package tk.glucodata.ui.screens

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.WearJournalSync
import tk.glucodata.data.journal.WearJournalIobDisplay

/** Active insulin and carbs decay with time; once a minute is enough for a one-decimal figure. */
private const val ACTIVITY_REFRESH_MS = 60_000L

/**
 * The journal as the watch sees it: entries the phone served, and adding insulin
 * or carbs back. The entries themselves live in Room on the phone — the watch
 * holds a cache of the last serve and relays additions.
 */
@Composable
fun JournalScreen(
    onAddInsulin: () -> Unit,
    onAddCarbs: () -> Unit,
) {
    // Collected, not polled: the old loop checked the cache ten times at 600 ms
    // and gave up, so a serve arriving a moment later never showed at all.
    val journal by WearJournalSync.journal.collectAsState()
    val context = LocalContext.current
    val timeFormat = remember(context) { DateFormat.getTimeFormat(context) }

    LaunchedEffect(Unit) { WearJournalSync.requestSync() }

    // Recomputed when the journal changes and once a minute. The maths is a handful of entries,
    // so it runs inline rather than off the main thread.
    // The tick only invalidates; the clock is read when computing, so a journal that changes
    // between ticks is evaluated at the current time (a dose arriving after the tick would
    // otherwise look future-dated and count as zero).
    var tick by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(ACTIVITY_REFRESH_MS)
            tick++
        }
    }
    val activity = remember(journal, tick) {
        WearJournalIobDisplay.of(journal, System.currentTimeMillis())
    }

    ScreenScaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            contentPadding = PaddingValues(top = 30.dp, bottom = 30.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                tk.glucodata.ui.WearSectionTitle(stringResource(R.string.journal_title))
            }
            if (!journal.enabled) {
                item {
                    Text(
                        text = stringResource(R.string.wear_journal_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 14.dp),
                    )
                }
                return@ScalingLazyColumn
            }
            item {
                JournalTypeButtons(onAddInsulin, onAddCarbs)
            }
            if (!activity.isEmpty) {
                item { JournalActivityBlock(activity) }
            }
            if (journal.entries.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.nodata),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(journal.entries) { entry ->
                JournalEntryRow(
                    entry = entry,
                    time = timeFormat.format(Date(entry.timestampMs)),
                    onDelete = { WearJournalSync.sendDelete(entry.id, entry.timestampMs) },
                )
            }
        }
    }
}

/** Shared journal entry actions; the dashboard opens only this chooser, not the full journal. */
@Composable
private fun JournalTypeButtons(onAddInsulin: () -> Unit, onAddCarbs: () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 8.dp),
    ) {
        Button(
            onClick = onAddInsulin,
            label = { Text(stringResource(R.string.wear_journal_insulin)) },
        )
        Button(
            onClick = onAddCarbs,
            label = { Text(stringResource(R.string.wear_journal_carbs)) },
        )
    }
}

@Composable
fun JournalTypeChooser(
    timestampMs: Long,
    onAddInsulin: () -> Unit,
    onAddCarbs: () -> Unit,
) {
    val journal by WearJournalSync.journal.collectAsState()
    val context = LocalContext.current
    ScreenScaffold(timeText = { TimeText() }) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            tk.glucodata.ui.WearSectionTitle(stringResource(R.string.wear_journal_add))
            if (timestampMs > 0) {
                Text(
                    text = DateFormat.getTimeFormat(context).format(Date(timestampMs)),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            if (journal.enabled) {
                JournalTypeButtons(onAddInsulin, onAddCarbs)
            } else {
                Text(
                    text = stringResource(R.string.wear_journal_disabled),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Journal-derived IOB / eIOB / COB, in the screen's ordinary text colours: no risk tint (#500).
 * Pending watch-only entries are not counted; their rows say "Waiting for the phone".
 */
@Composable
private fun JournalActivityBlock(activity: WearJournalIobDisplay) {
    val insulinLine = listOfNotNull(
        activity.iob?.let {
            stringResource(R.string.wear_journal_iob, stringResource(R.string.unit_insulin_value, it))
        },
        activity.eiob?.let {
            stringResource(R.string.journal_metric_eiob, it)
        },
    ).joinToString(" · ")
    val cobLine = activity.cob?.let {
        stringResource(R.string.wear_journal_cob, stringResource(R.string.unit_carbs_value, it))
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(bottom = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.wear_journal_derived_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (insulinLine.isNotEmpty()) {
            Text(text = insulinLine, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        if (cobLine != null) {
            Text(text = cobLine, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun JournalEntryRow(
    entry: WearJournalSync.Entry,
    time: String,
    onDelete: () -> Unit,
) {
    var confirming by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable { confirming = !confirming }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.padding(end = 8.dp)) {
            Text(
                text = time,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = entry.title,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
            if (entry.pending) {
                // Only the watch has this entry so far. Saying so is the difference between "saved"
                // and "saved and delivered", which is the bug #502 was (#502).
                Text(
                    text = stringResource(R.string.wear_journal_pending),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        if (confirming) {
            Button(
                onClick = onDelete,
                label = { Text(stringResource(R.string.wear_journal_delete)) },
            )
        }
    }
}

/**
 * Amount dial for a journal entry, shaped like the calibration screen: rotary or
 * the two buttons, then one confirm.
 */
@Composable
fun JournalEntryScreen(
    isInsulin: Boolean,
    timestampMs: Long,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // A dose with no preset carries no insulin curve, so the forecast cannot
    // model it — it would predict as though the dose never happened. Default to
    // the first preset the phone sent and let the user step through them.
    val presets = remember { WearJournalSync.cached().presets }
    var presetIndex by remember { mutableStateOf(0) }
    val preset = presets.getOrNull(presetIndex)
    val focusRequester = remember { FocusRequester() }
    val step = if (isInsulin) 0.5f else 5f
    val min = if (isInsulin) 0.5f else 5f
    val max = if (isInsulin) 30f else 200f
    var value by remember { mutableFloatStateOf(if (isInsulin) 2f else 20f) }
    var rotaryAccum by remember { mutableStateOf(0f) }
    var sending by remember { mutableStateOf(false) }
    var resultOk by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    fun format(v: Float) =
        if (isInsulin) String.format(java.util.Locale.getDefault(), "%.1f", v)
        else v.roundToInt().toString()

    ScreenScaffold(timeText = { TimeText() }) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
                .onRotaryScrollEvent { event ->
                    rotaryAccum += event.verticalScrollPixels
                    if (abs(rotaryAccum) > 20f) {
                        value = (value + if (rotaryAccum > 0) step else -step).coerceIn(min, max)
                        rotaryAccum = 0f
                    }
                    true
                }
                .focusRequester(focusRequester)
                .focusable(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            tk.glucodata.ui.WearSectionTitle(
                text = stringResource(if (isInsulin) R.string.wear_journal_insulin else R.string.wear_journal_carbs),
                backEnabled = !sending,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                Button(
                    onClick = { value = (value - step).coerceIn(min, max) },
                    label = { Text("−") },
                    modifier = Modifier.size(40.dp),
                )
                Text(
                    text = format(value) + if (isInsulin) "U" else "g",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Button(
                    onClick = { value = (value + step).coerceIn(min, max) },
                    label = { Text("+") },
                    modifier = Modifier.size(40.dp),
                )
            }
            if (isInsulin && presets.size > 1) {
                Button(
                    onClick = { presetIndex = (presetIndex + 1) % presets.size },
                    label = { Text(preset?.name ?: "") },
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            } else if (isInsulin && preset != null) {
                Text(
                    text = preset.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            Button(
                enabled = !sending,
                onClick = {
                    sending = true
                    resultOk = null
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            // `ok` now means the entry is saved in the watch's outbox, not that
                            // a transport took it, and the outbox publishes it as pending -- so
                            // there is nothing to add here (#502).
                            WearJournalSync.sendAdd(
                                timestampMs = timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                                type = if (isInsulin) WearJournalSync.TYPE_INSULIN else WearJournalSync.TYPE_CARBS,
                                amount = value,
                                presetId = if (isInsulin) preset?.id ?: 0L else 0L,
                                title = format(value) + if (isInsulin) " U" else " g",
                            )
                        }
                        resultOk = ok
                        sending = false
                        if (ok) onDone()
                    }
                },
                label = { Text(stringResource(R.string.save)) },
            )
            resultOk?.let { ok ->
                if (!ok) {
                    Text(
                        text = stringResource(R.string.error),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}
