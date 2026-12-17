package tk.glucodata.ui.setup

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject
import tk.glucodata.R
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.OttaiConstants
import tk.glucodata.drivers.ottai.OttaiRegistry
import tk.glucodata.drivers.ottai.SyaiHistory
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.ExpandableSettingsCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.symbols.Symbols

@Composable
internal fun SyaiSensorHistory(
    owner: String,
    bound: OttaiCloudClient.DeviceSummary?,
    requestCloud: SyaiRequest = OttaiCloudClient::syaiRequest,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val op = rememberCloudOperation()
    var sensors by remember { mutableStateOf(emptyList<SyaiHistory.Sensor>()) }
    var next by remember { mutableIntStateOf(0) }
    val mac = OttaiConstants.canonicalSensorId(bound?.mac)
    val local = remember(mac) { if (mac.isBlank()) null else OttaiRegistry.storedCalibration(context, mac) }
    val id = bound?.serverDeviceId?.takeIf { it > 0 } ?: local?.deviceId ?: 0
    val matching = local?.takeIf { id <= 0 || it.deviceId <= 0 || it.deviceId == id }
    val current = sensors.firstOrNull { it.represents(id, mac) }
    val previous = sensors.filterNot { it.represents(id, mac) }

    fun load(page: Int) {
        op.run(R.string.syai_history_error, {
            val fields = JSONObject().put("pageNumber", page).put("pageSize", SyaiHistory.PAGE_SIZE)
            SyaiHistory.Page(requestCloud(context, owner, "GET", "deviceBind/list", fields) as JSONObject)
        }) { result ->
            val old = if (page == 1) emptyList() else sensors
            sensors = (old + result.items).distinct().sortedByDescending { it.start }
            next = if (sensors.size > old.size && result.more(page, sensors.size)) page + 1 else 0
        }
    }

    LaunchedEffect(Unit) { load(1) }
    SyaiDialog(R.string.syai_history, op, close, refresh = { load(1) }) {
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val shortDate = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val start = stringResource(R.string.syai_history_start)
        val end = stringResource(R.string.syai_history_end)
        if (bound != null && mac.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SectionLabel(stringResource(R.string.syai_current), topPadding = 0.dp)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = tk.glucodata.ui.components.cardShape(CardPosition.TOP),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectionContainer { Text(mac, style = MaterialTheme.typography.titleMedium) }
                        val started = matching?.start?.takeIf { it > 0 } ?: current?.start ?: bound.bindTime.takeIf { it > 0 }
                        if (started != null) Text("$start · " + date.format(Date(started)),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        current?.let { SensorDetails(it, current = true) }
                    }
                }
                key(mac, id) { SensorCoefficients(owner, mac, id, matching?.coefficients.orEmpty(), op) }
            }
        }
        if (previous.isNotEmpty() || (!op.busy && op.error == 0)) Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SectionLabel(stringResource(R.string.syai_previous), topPadding = if (bound == null) 0.dp else 8.dp)
            if (previous.isEmpty() && next == 0) {
                SyaiEmptyState(R.string.syai_history_empty, Symbols.HistoryFilled)
            }
            previous.forEachIndexed { index, sensor ->
                var expanded by remember(sensor) { mutableStateOf(false) }
                val title = sensor.serial.ifBlank { sensor.mac }.ifBlank { sensor.model }
                    .ifBlank { if (sensor.id > 0) "#${sensor.id}" else "Syai" }
                val dates = listOfNotNull(sensor.start?.let { "$start · " + date.format(Date(it)) },
                    "$end · " + (sensor.end?.let { date.format(Date(it)) } ?: "—"))
                ExpandableSettingsCard(
                    title = title,
                    summary = sensor.start?.let { shortDate.format(Date(it)) }.orEmpty(),
                    icon = Symbols.SensorsFilled,
                    position = ottaiRowPosition(index, previous.size),
                    expanded = expanded, onExpandedChange = { expanded = it },
                ) {
                    Text(dates.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
                    sensor.duration?.let { duration ->
                        val minutes = duration / 60_000
                        val days = minutes / 1440
                        val hours = (minutes / 60) % 24
                        val time = if (days > 0) stringResource(R.string.stats_duration_days_hours, days, hours) +
                            " " + stringResource(R.string.stats_duration_minutes, minutes % 60)
                        else stringResource(R.string.stats_duration_hours_minutes, hours, minutes % 60)
                        Text(stringResource(R.string.syai_history_duration) + " · " + time)
                    }
                    SensorDetails(sensor)
                }
            }
        }
        if (next != 0) TextButton(shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = { load(next) }) {
            Text(stringResource(R.string.syai_more))
        }
    }
}

@Composable
private fun SensorDetails(sensor: SyaiHistory.Sensor, current: Boolean = false) {
    val lines = listOf(
        stringResource(R.string.syai_history_model) to sensor.model,
        stringResource(R.string.syai_batch) to sensor.batches,
        stringResource(R.string.syai_udi) to sensor.udi,
        stringResource(R.string.syai_mac) to if (current) "" else sensor.mac,
    ).filter { it.second.isNotEmpty() }.joinToString("\n") { (label, value) -> "$label · $value" }
    if (lines.isNotEmpty()) SelectionContainer { Text(lines, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun SensorCoefficients(owner: String, mac: String, id: Int, stored: String, op: CloudOperation) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var values by remember { mutableStateOf(SyaiHistory.coefficients(stored)) }
    ExpandableSettingsCard(
        title = stringResource(R.string.syai_coefficients), summary = "", icon = Symbols.BarChartFilled,
        expanded = expanded, onExpandedChange = { expanded = it }, position = CardPosition.BOTTOM,
    ) {
        if (values.isNotEmpty()) {
            SelectionContainer { Text(values.mapIndexed { index, value -> "C$index · $value" }.joinToString("\n")) }
        } else {
            TextButton(shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = {
                op.run(R.string.syai_no_coefficients, {
                    val data = OttaiCloudClient.syaiRequest(context, owner, "GET", "device/authInfo",
                        JSONObject().put("mac", mac)) as JSONObject
                    val result = SyaiHistory.remote(data, mac, id, OttaiRegistry.loadGlucoseSecretKey(context))
                    require(result.isNotEmpty() && owner == OttaiCloudClient.syaiAccount(context))
                    result
                }) { values = it }
            }) { Text(stringResource(R.string.syai_load_coefficients)) }
        }
    }
}
