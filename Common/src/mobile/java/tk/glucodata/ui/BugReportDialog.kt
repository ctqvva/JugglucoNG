package tk.glucodata.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.ui.components.CompactSheetDragHandle
import tk.glucodata.ui.components.StableModalBottomSheet
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Cap each attached log so a mail app is not handed tens of megabytes. */
private const val REPORT_LOG_TAIL_BYTES = 512L * 1024L

private fun readLogTail(file: File): String {
    if (!file.exists() || file.length() == 0L) return ""
    return try {
        val size = file.length()
        file.inputStream().use { stream ->
            if (size > REPORT_LOG_TAIL_BYTES) {
                stream.skip(size - REPORT_LOG_TAIL_BYTES)
                "[…older entries omitted…]\n" +
                    stream.bufferedReader().readText().substringAfter('\n')
            } else {
                stream.bufferedReader().readText()
            }
        }
    } catch (e: Exception) {
        ""
    }
}

/**
 * Guided problem report: the user describes the failure, picks which recorded
 * logs ride along, and sends the assembled bundle through their own mail or
 * share app — or copies the text and pastes it into a GitHub issue they open
 * and submit themselves. Nothing leaves the phone until the user confirms
 * in that other app, and a failure keeps the form and its text intact.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BugReportDialog(header: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf(BugReportInput()) }
    var includeTrace by remember { mutableStateOf(true) }
    var includeLogcat by remember { mutableStateOf(true) }
    var includeBle by remember { mutableStateOf(true) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var copiedForGithub by remember { mutableStateOf(false) }
    val chooserTitle = stringResource(R.string.bug_report_share_chooser)

    fun shareReport() {
        sending = true
        failed = false
        scope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching {
                    val sections = buildList {
                        if (includeTrace) {
                            add("Trace.log" to readLogTail(File(context.filesDir, "logs/trace.log")))
                        }
                        if (includeLogcat) {
                            add("Logcat" to readLogTail(File(context.filesDir, "logs/logcat.txt")))
                        }
                        if (includeBle) add("BLE error history" to bleErrorHistoryText())
                    }
                    val outDir = File(context.cacheDir, "exports").apply { mkdirs() }
                    outDir.listFiles { f -> f.name.startsWith("juggluco-report-") }
                        ?.forEach { it.delete() }
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    val staged = File(outDir, "juggluco-report-$stamp.txt")
                    staged.writeText(buildBugReportText(input, header, sections))
                    FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        staged,
                    )
                }.getOrNull()
            }
            sending = false
            if (uri == null) {
                failed = true
                return@launch
            }
            val opened = runCatching {
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(
                                Intent.EXTRA_SUBJECT,
                                (if (input.critical) "[critical] " else "") +
                                    "[JugglucoNG] " + input.title.trim(),
                            )
                            putExtra(Intent.EXTRA_TEXT, input.whatHappened.trim())
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        },
                        chooserTitle,
                    )
                )
            }.isSuccess
            if (opened) onDismiss() else failed = true
        }
    }

    fun openGithubIssue() {
        failed = false
        // Explicit user action: copy the reviewed draft, then open a blank
        // issue. The report text never travels in the URL, so nothing is
        // handed to GitHub before the user pastes and submits it.
        clipboard.setText(AnnotatedString(githubReportText(input, header)))
        val opened = runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_NEW_ISSUE_URL))
            )
        }.isSuccess
        if (opened) {
            // Keep the form: the hint to paste stays visible when the user
            // comes back from the browser, and the text is not lost.
            copiedForGithub = true
        } else {
            failed = true
        }
    }

    StableModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { CompactSheetDragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                stringResource(R.string.bug_report_title),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(16.dp))
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.bug_report_intro),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = input.title,
                    onValueChange = { input = input.copy(title = it) },
                    label = { Text(stringResource(R.string.bug_report_field_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = input.whatHappened,
                    onValueChange = { input = input.copy(whatHappened = it) },
                    label = { Text(stringResource(R.string.bug_report_field_what)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = input.expected,
                    onValueChange = { input = input.copy(expected = it) },
                    label = { Text(stringResource(R.string.bug_report_field_expected)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = input.steps,
                    onValueChange = { input = input.copy(steps = it) },
                    label = { Text(stringResource(R.string.bug_report_field_steps)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = input.sensor,
                    onValueChange = { input = input.copy(sensor = it) },
                    label = { Text(stringResource(R.string.bug_report_field_sensor)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = input.critical,
                            role = Role.Switch,
                            onValueChange = { input = input.copy(critical = it) },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.bug_report_critical),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(checked = input.critical, onCheckedChange = null)
                }
                Text(
                    stringResource(R.string.bug_report_attach),
                    style = MaterialTheme.typography.titleSmall,
                )
                LogCheckbox(R.string.trace_log, includeTrace) { includeTrace = it }
                LogCheckbox(R.string.logcat, includeLogcat) { includeLogcat = it }
                LogCheckbox(R.string.ble_error_history, includeBle) { includeBle = it }
                Text(
                    stringResource(R.string.bug_report_privacy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (copiedForGithub) {
                    Text(
                        stringResource(R.string.bug_report_github_copied),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (failed) {
                    Text(
                        stringResource(R.string.bug_report_error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = { openGithubIssue() },
                    enabled = input.isValid && !sending,
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.bug_report_github)) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = { shareReport() },
                    enabled = input.isValid && !sending,
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.bug_report_share)) }
            }
        }
    }
}

@Composable
private fun LogCheckbox(labelRes: Int, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(stringResource(labelRes), style = MaterialTheme.typography.bodyMedium)
    }
}
