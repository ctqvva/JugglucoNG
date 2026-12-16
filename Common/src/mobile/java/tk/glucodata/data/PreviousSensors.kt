package tk.glucodata.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.Notify
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.drivers.ManagedSensorIdentityRegistry
import java.io.Writer

/** Bounds of actual stored readings, never inferred activation or expiry dates. */
data class SensorHistorySummary(
    val sensorSerial: String,
    val firstMs: Long,
    val lastMs: Long,
    val readings: Int,
)

internal data class PreviousSensor(
    val id: String,
    val rows: List<SensorHistorySummary>,
) {
    val firstMs = rows.minOf { it.firstMs }
    val lastMs = rows.maxOf { it.lastMs }
    val readings = rows.sumOf { it.readings }
    val serials = rows.map { it.sensorSerial }
}

internal object PreviousSensors {
    val notificationHistory = PreviousNotificationHistory()
    private const val HIDDEN = "hidden_previous_sensors"
    private val preferences by lazy { Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE) }
    private val hiddenIds by lazy { MutableStateFlow(preferences.getStringSet(HIDDEN, null).orEmpty().toSet()) }
    val hidden get() = hiddenIds.asStateFlow()

    fun setVisible(sensor: PreviousSensor, visible: Boolean) {
        val updated = if (visible) hiddenIds.value.filterNot { SensorIdentity.matches(it, sensor.id) }.toSet()
            else hiddenIds.value + sensor.id
        preferences.edit().putStringSet(HIDDEN, updated).apply()
        hiddenIds.value = updated
        notificationHistory.invalidate()
        Notify.scheduleDataChangedRefresh()
    }

    // Includes paused drivers and durable managed registrations during callback turnover.
    fun currentIds(): List<String> = buildList {
        Natives.activeSensors()?.filterNotNull()?.let(::addAll)
        SensorBluetooth.mygatts()?.mapNotNullTo(this) { it.SerialNumber }
        addAll(ManagedSensorIdentityRegistry.persistedSensorIds(Applic.app))
    }

    fun eligible(id: String, excluded: Collection<String>): Boolean =
        SensorIdentity.isUsableSensorId(id) && !HistoryRepository.isImportedHistorySerial(id) &&
            excluded.none { it.isNotBlank() && SensorIdentity.matches(it, id) }

    fun list(rows: List<SensorHistorySummary>, active: Collection<String>): List<PreviousSensor> {
        val stored = rows.filter { eligible(it.sensorSerial, active) }
        return SensorIdentity.distinctLogicalSensorIds(stored.map { it.sensorSerial }).map { id ->
            PreviousSensor(id, stored.filter { SensorIdentity.matches(it.sensorSerial, id) })
        }.sortedByDescending { it.lastMs }
    }
}

/** Machine-readable CSV. A released/covered minute has no glucose value to export. */
internal fun writeSensorHistory(
    writer: Writer,
    readings: List<HistoryReading>,
    records: List<ReadingDisplay>,
) {
    val byMinute = records.filter { it.isUsable }.associateBy { ReadingDisplay.minuteOf(it.timestamp) }
    writer.write("timestamp_ms,sensor,auto_mgdl,raw_mgdl,recorded_display_mgdl,recorded_view_mode,source\n")
    fun quoted(value: String): String {
        val safe = if (value.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) "'$value" else value
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }
    fun glucose(value: Float) = value.takeIf { it.isFinite() && it > 0f }?.toString().orEmpty()
    for (row in readings) {
        val record = byMinute[ReadingDisplay.minuteOf(row.timestamp)]
            ?.takeIf { SensorIdentity.matches(it.sensorSerial, row.sensorSerial) }
        writer.write(listOf(row.timestamp, quoted(row.sensorSerial), glucose(row.value), glucose(row.rawValue),
            record?.displayMgdl ?: "", record?.viewMode ?: "", quoted(row.source)).joinToString(",") + "\n")
    }
}

internal fun previousSeries(points: List<tk.glucodata.ui.GlucosePoint>, selected: List<String>):
    List<tk.glucodata.ui.PeerSensorSeries> {
    val ids = SensorIdentity.distinctLogicalSensorIds(points.map { it.sensorSerial }.distinct())
    return tk.glucodata.ui.MultiSensorDisplay.buildDisplayData(
        points, ids, ids.associateWith { tk.glucodata.CurrentDisplaySource.resolveViewModeForSensor(it) },
        selectedSensorIdsForColors = selected + ids,
    ).series
}
