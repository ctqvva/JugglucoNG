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
        if (bound != null && mac.isNotEmpty()) {
            Column {
                SectionLabel(stringResource(R.string.syai_current), topPadding = 0.dp)
                val started = matching?.start?.takeIf { it > 0 } ?: current?.start ?: bound.bindTime.takeIf { it > 0 }
                val coefficients = remember(owner, mac, id) {
                    mutableStateOf(SyaiHistory.coefficients(matching?.coefficients.orEmpty()))
                }
                SelectionContainer {
                    SavedSensorEntry(
                        title = mac,
                        status = stringResource(R.string.syai_history_start) + ": " +
                            (started?.let { date.format(Date(it)) } ?: "—"),
                        detail = listOfNotNull(
                            bound.deviceVersion.takeIf { it.isNotBlank() }
                                ?.let { stringResource(R.string.ottai_device_version_label, it) },
                            current?.let { sensorMetadata(it, mac) },
                        ).joinToString("\n").ifBlank { null },
                        position = CardPosition.SINGLE,
                        expandable = true,
                    ) {
                        SensorCoefficients(owner, mac, id, coefficients, op)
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
                        val start = sensor.start?.let { date.format(Date(it)) } ?: "—"
                        val end = sensor.end?.let { date.format(Date(it)) } ?: "—"
                        SelectionContainer {
                            SavedSensorEntry(
                                title = title,
                                status = stringResource(R.string.syai_history_start) + ": " + start + "\n" +
                                    stringResource(R.string.syai_history_end) + ": " + end,
                                detail = sensorMetadata(sensor, title, includeDuration = true),
                                position = ottaiRowPosition(index, previous.size),
                                expandable = true,
                            )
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
private fun sensorMetadata(sensor: SyaiHistory.Sensor, title: String, includeDuration: Boolean = false): String? {
    val fields = buildList {
        if (includeDuration) sensor.duration?.let { duration ->
            val minutes = duration / 60_000
            val days = minutes / 1440
            val hours = (minutes / 60) % 24
            val time = if (days > 0) stringResource(R.string.stats_duration_days_hours, days, hours) +
                " " + stringResource(R.string.stats_duration_minutes, minutes % 60)
            else stringResource(R.string.stats_duration_hours_minutes, hours, minutes % 60)
            add(stringResource(R.string.syai_history_duration) + ": " + time)
        }
        if (sensor.model.isNotBlank() && sensor.model != title) add(stringResource(R.string.syai_history_model) + ": " + sensor.model)
        if (sensor.mac.isNotBlank() && sensor.mac != title) add(stringResource(R.string.syai_mac) + ": " + sensor.mac)
        if (sensor.batches.isNotBlank()) add(stringResource(R.string.syai_batch) + ": " + sensor.batches)
        if (sensor.udi.isNotBlank()) add(stringResource(R.string.syai_udi) + ": " + sensor.udi)
    }
    return fields.joinToString("\n").ifBlank { null }
}

@Composable
private fun SensorCoefficients(owner: String, mac: String, id: Int, coefficients: MutableState<List<String>>, op: CloudOperation) {
    val context = LocalContext.current
    var values by coefficients
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.syai_coefficients), style = MaterialTheme.typography.titleSmall)
        if (values.isNotEmpty()) {
            Text(values.mapIndexed { index, value -> "C$index: $value" }.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
        } else {
            FilledTonalButton(shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = {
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
