package tk.glucodata.ui.setup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject
import tk.glucodata.R
import tk.glucodata.SensorTypeName
import tk.glucodata.SensorVendor
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.OttaiConstants
import tk.glucodata.drivers.ottai.OttaiRegistry
import tk.glucodata.drivers.ottai.SyaiHistory
import tk.glucodata.sensorBadge
import tk.glucodata.ui.PreviousSensorCardLayout
import tk.glucodata.ui.SensorDetailList
import tk.glucodata.ui.SensorModelBadge
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.restricted.PreviousSensorDates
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
        if (bound != null && mac.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionLabel(stringResource(R.string.syai_current), topPadding = 0.dp)
                PreviousSensorCardLayout {
                    SelectionContainer { SyaiSensorHeader(mac, current?.model.orEmpty()) }
                    val started = matching?.start?.takeIf { it > 0 } ?: current?.start ?: bound.bindTime.takeIf { it > 0 }
                    SensorDetails(current, started, null, date, current = true)
                    key(mac, id) { SensorCoefficients(owner, mac, id, matching?.coefficients.orEmpty(), op) }
                }
            }
        }
        if (previous.isNotEmpty() || (!op.busy && op.error == 0)) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionLabel(stringResource(R.string.syai_previous), topPadding = if (bound == null) 0.dp else 8.dp)
                if (previous.isEmpty() && next == 0) {
                    SyaiEmptyState(R.string.syai_history_empty, Symbols.HistoryFilled)
                }
                previous.forEach { sensor ->
                    val title = sensor.serial.ifBlank { sensor.mac }.ifBlank { sensor.model }
                        .ifBlank { if (sensor.id > 0) "#${sensor.id}" else stringResource(R.string.ottai_region_syai) }
                    val start = sensor.start
                    val end = sensor.end
                    PreviousSensorCardLayout {
                        var expanded by remember(sensor) { mutableStateOf(false) }
                        val hasDetails = listOf(sensor.model, sensor.batches, sensor.udi, sensor.mac).any { it.isNotBlank() }
                        SyaiSensorHeader(title, sensor.model, expanded, if (hasDetails) ({ expanded = !expanded }) else null)
                        // A missing unbind time is not evidence that the sensor is still active.
                        if (start != null && end != null && end >= start) {
                            val minutes = (end - start) / 60_000
                            val days = minutes / 1440
                            val hours = (minutes / 60) % 24
                            val duration = if (days > 0) stringResource(R.string.stats_duration_days_hours, days, hours) +
                                " " + stringResource(R.string.stats_duration_minutes, minutes % 60)
                            else stringResource(R.string.stats_duration_hours_minutes, hours, minutes % 60)
                            // Keep each number with its unit when the duration wraps in a narrow tile.
                            PreviousSensorDates(start, end, duration.replace(Regex("""(\d) """), "$1\u00a0"))
                            if (expanded) SensorDetails(sensor, null, null, date)
                        } else {
                            SensorDetails(if (expanded) sensor else null, start, end, date, showDates = true)
                        }
                    }
                }
            }
        }
        if (next != 0) TextButton(shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = { load(next) }) {
            Text(stringResource(R.string.syai_more))
        }
    }
}

@Composable
private fun SyaiSensorHeader(title: String, model: String, expanded: Boolean = false, toggle: (() -> Unit)? = null) {
    val brand = stringResource(R.string.ottai_region_syai)
    val vendor = SensorVendor.OTTAI
    Row(
        Modifier.fillMaxWidth().then(if (toggle != null) Modifier.clickable(onClick = toggle) else Modifier)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SensorModelBadge(
            sensorBadge(vendor, SensorTypeName.OTTAI_CGM, model, brand),
            vendor, MaterialTheme.colorScheme.primary, vendorName = brand,
        )
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        if (toggle != null) Icon(if (expanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled, null)
    }
}

@Composable
private fun SensorDetails(
    sensor: SyaiHistory.Sensor?,
    start: Long?,
    end: Long?,
    date: DateFormat,
    current: Boolean = false,
    showDates: Boolean = false,
) {
    val fields = listOf(
        R.string.syai_history_start to start?.let { date.format(Date(it)) },
        R.string.syai_history_end to if (showDates) (end?.let { date.format(Date(it)) } ?: "—") else null,
        R.string.syai_history_model to sensor?.model,
        R.string.syai_batch to sensor?.batches,
        R.string.syai_udi to sensor?.udi,
        R.string.syai_mac to if (current) null else sensor?.mac,
    ).filterNot { it.second.isNullOrBlank() }
    if (fields.isEmpty()) return
    SelectionContainer {
        SensorDetailList(Modifier.fillMaxWidth()) { table ->
            fields.forEach { (label, value) ->
                Text(stringResource(label), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value.orEmpty(), style = MaterialTheme.typography.bodyMedium.copy(
                    textAlign = if (table) TextAlign.End else TextAlign.Start,
                    lineBreak = LineBreak.Heading,
                ))
            }
        }
    }
}

@Composable
private fun SensorCoefficients(owner: String, mac: String, id: Int, stored: String, op: CloudOperation) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var values by remember { mutableStateOf(SyaiHistory.coefficients(stored)) }
    TextButton(
        modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes(), onClick = { expanded = !expanded },
    ) {
        Text(stringResource(R.string.syai_coefficients), Modifier.weight(1f))
        Icon(if (expanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled, null)
    }
    if (expanded) {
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
