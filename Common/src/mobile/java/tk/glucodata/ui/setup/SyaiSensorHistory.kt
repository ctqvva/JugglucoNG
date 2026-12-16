package tk.glucodata.ui.setup

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject
import tk.glucodata.R
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.OttaiConstants
import tk.glucodata.drivers.ottai.OttaiRegistry
import tk.glucodata.drivers.ottai.SyaiHistory
import tk.glucodata.ui.components.SettingsItem

@Composable
internal fun SyaiSensorHistory(owner: String, bound: OttaiCloudClient.DeviceSummary?, close: () -> Unit) {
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
            SyaiHistory.Page(OttaiCloudClient.syaiRequest(context, owner, "GET", "deviceBind/list", fields) as JSONObject)
        }) { result ->
            val old = if (page == 1) emptyList() else sensors
            sensors = (old + result.items).distinct().sortedByDescending { it.start }
            next = if (sensors.size > old.size && result.more(page, sensors.size)) page + 1 else 0
        }
    }

    LaunchedEffect(Unit) { load(1) }
    SyaiDialog(R.string.syai_history, op, close) {
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val start = stringResource(R.string.syai_history_start)
        val end = stringResource(R.string.syai_history_end)
        TextButton(shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = { load(1) }) {
            Text(stringResource(R.string.refresh))
        }
        if (bound != null && mac.isNotEmpty()) {
            Text(stringResource(R.string.syai_current), style = MaterialTheme.typography.titleMedium)
            SelectionContainer { Text(mac) }
            val started = matching?.start?.takeIf { it > 0 } ?: current?.start ?: bound.bindTime.takeIf { it > 0 }
            if (started != null) Text("$start · " + date.format(Date(started)))
            current?.let { SensorDetails(it, current = true) }
            key(mac, id) { SensorCoefficients(owner, mac, id, matching?.coefficients.orEmpty(), op) }
        }
        Text(stringResource(R.string.syai_previous), style = MaterialTheme.typography.titleMedium)
        if (!op.busy && op.error == 0 && previous.isEmpty() && next == 0) Text(stringResource(R.string.syai_history_empty))
        previous.forEach { sensor ->
            var expanded by remember(sensor) { mutableStateOf(false) }
            val title = sensor.serial.ifBlank { sensor.mac }.ifBlank { sensor.model }
                .ifBlank { if (sensor.id > 0) "#${sensor.id}" else "Syai" }
            val dates = listOfNotNull(sensor.start?.let { "$start · " + date.format(Date(it)) },
                "$end · " + (sensor.end?.let { date.format(Date(it)) } ?: "—"))
            SettingsItem(title = title, subtitle = dates.joinToString("\n"), onClick = { expanded = !expanded })
            if (expanded) {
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
    if (lines.isNotEmpty()) SelectionContainer { Text(lines) }
}

@Composable
private fun SensorCoefficients(owner: String, mac: String, id: Int, stored: String, op: CloudOperation) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var values by remember { mutableStateOf(SyaiHistory.coefficients(stored)) }
    SettingsItem(title = stringResource(R.string.syai_coefficients), onClick = { expanded = !expanded })
    if (!expanded) return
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
