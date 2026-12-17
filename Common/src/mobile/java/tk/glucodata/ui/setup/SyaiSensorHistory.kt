package tk.glucodata.ui.setup

import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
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
import tk.glucodata.ui.components.DeviceDetail
import tk.glucodata.ui.components.DeviceDetailTable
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
        val interval = DateIntervalFormat.getInstance("yMMMd")
        if (bound != null && mac.isNotEmpty()) {
            Column {
                SectionLabel(stringResource(R.string.syai_current), topPadding = 0.dp)
                val started = matching?.start?.takeIf { it > 0 } ?: current?.start ?: bound.bindTime.takeIf { it > 0 }
                SelectionContainer {
                    SavedSensorEntry(
                        title = mac,
                        status = stringResource(R.string.syai_history_start) + " · " +
                            (started?.let { date.format(Date(it)) } ?: "—"),
                        detail = bound.deviceVersion.takeIf { it.isNotBlank() }
                            ?.let { stringResource(R.string.ottai_device_version_label, it) },
                        position = CardPosition.SINGLE,
                    ) {
                        key(mac, id) { SensorCoefficients(owner, mac, id, matching?.coefficients.orEmpty(), op) }
                        current?.let { SensorDetails(it, date, current = true) }
                    }
                }
            }
        }
        if (previous.isNotEmpty() || (!op.busy && op.error == 0)) {
            Column {
                SectionLabel(stringResource(R.string.syai_previous), topPadding = if (bound == null) 0.dp else 8.dp)
                if (previous.isEmpty() && next == 0) {
                    SyaiEmptyState(R.string.syai_history_empty, Symbols.HistoryFilled)
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    previous.forEachIndexed { index, sensor ->
                        val title = sensor.serial.ifBlank { sensor.mac }.ifBlank { sensor.model }
                            .ifBlank { if (sensor.id > 0) "#${sensor.id}" else stringResource(R.string.ottai_region_syai) }
                        val start = sensor.start
                        val end = sensor.end
                        SavedSensorEntry(
                            title = title,
                            status = listOfNotNull(
                                if (end != null) stringResource(R.string.ottai_sensor_past)
                                else stringResource(R.string.syai_history_end) + " · —",
                                sensor.mac.takeIf { it.isNotBlank() && it != title },
                            ).joinToString(" · "),
                            detail = when {
                                start != null && end != null && end >= start -> interval.format(DateInterval(start, end))
                                start != null -> stringResource(R.string.syai_history_start) + " · " + date.format(Date(start))
                                end != null -> stringResource(R.string.syai_history_end) + " · " + date.format(Date(end))
                                else -> null
                            },
                            position = ottaiRowPosition(index, previous.size),
                        ) {
                            SensorDetails(sensor, date)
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
private fun SensorDetails(sensor: SyaiHistory.Sensor, date: DateFormat, current: Boolean = false) {
    val fields = buildList {
        if (!current) {
            sensor.start?.let { add(DeviceDetail(stringResource(R.string.syai_history_start), date.format(Date(it)))) }
            add(DeviceDetail(stringResource(R.string.syai_history_end), sensor.end?.let { date.format(Date(it)) } ?: "—"))
            sensor.duration?.let { duration ->
                val minutes = duration / 60_000
                val days = minutes / 1440
                val hours = (minutes / 60) % 24
                val time = if (days > 0) stringResource(R.string.stats_duration_days_hours, days, hours) +
                    " " + stringResource(R.string.stats_duration_minutes, minutes % 60)
                else stringResource(R.string.stats_duration_hours_minutes, hours, minutes % 60)
                add(DeviceDetail(stringResource(R.string.syai_history_duration), time))
            }
        }
        if (sensor.model.isNotBlank()) add(DeviceDetail(stringResource(R.string.syai_history_model), sensor.model))
        if (sensor.batches.isNotBlank()) add(DeviceDetail(stringResource(R.string.syai_batch), sensor.batches))
        if (sensor.udi.isNotBlank()) add(DeviceDetail(stringResource(R.string.syai_udi), sensor.udi))
        if (!current && sensor.mac.isNotBlank()) add(DeviceDetail(stringResource(R.string.syai_mac), sensor.mac))
    }
    if (fields.isEmpty()) return
    var expanded by remember(sensor) { mutableStateOf(false) }
    FilledTonalButton(onClick = { expanded = !expanded }, shapes = ButtonDefaults.shapes()) {
        Text(stringResource(R.string.mirror_details))
        Spacer(Modifier.width(8.dp))
        Icon(if (expanded) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled, null, Modifier.size(18.dp))
    }
    if (expanded) SelectionContainer { DeviceDetailTable(fields) }
}

@Composable
private fun SensorCoefficients(owner: String, mac: String, id: Int, stored: String, op: CloudOperation) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var values by remember { mutableStateOf(SyaiHistory.coefficients(stored)) }
    FilledTonalButton(
        shapes = ButtonDefaults.shapes(), onClick = { expanded = !expanded },
    ) {
        Text(stringResource(R.string.syai_coefficients), Modifier.weight(1f, fill = false))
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
