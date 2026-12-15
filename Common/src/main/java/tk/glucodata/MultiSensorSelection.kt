package tk.glucodata

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tk.glucodata.drivers.ManagedSensorIdentityRegistry

object MultiSensorSelection {
    private const val PREFS_NAME = tk.glucodata.settings.SettingsRegistry.FILE
    private const val KEY_SELECTED_ORDER = tk.glucodata.settings.KEY_SENSOR_SELECTION
    private const val KEY_DASHBOARD_ORDER = "dashboard_sensor_controls_order"
    const val SEPARATOR = "\n"

    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()
    private val _dashboardOrderRevision = MutableStateFlow(0L)
    val dashboardOrderRevision = _dashboardOrderRevision.asStateFlow()

    private fun prefs() =
        Applic.app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun normalize(sensorId: String?): String? =
        ManagedSensorIdentityRegistry.resolvePromotedDisplaySelection(Applic.app, sensorId)
            ?: SensorIdentity.resolveAppSensorId(sensorId)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: sensorId?.trim()?.takeIf { it.isNotEmpty() }

    private fun readStored(key: String = KEY_SELECTED_ORDER): List<String> =
        prefs()
            .getString(key, "")
            .orEmpty()
            .split(SEPARATOR)
            .mapNotNull(::normalize)
            .let(SensorIdentity::distinctLogicalSensorIds)

    // Resolve general sensor aliases before acquiring the preference write lock:
    // those lookups can consult live callbacks. The second pass inside the lock
    // only reads persisted identity adapters, to catch promotion between lookup and write.
    private fun repairForWrite(ids: List<String>): String =
        repairPromotedDisplayOrder(ids.joinToString(SEPARATOR), "", "") {
            ManagedSensorIdentityRegistry.resolvePromotedDisplaySelection(Applic.app, it)
        }

    private fun writeStored(sensorIds: List<String>) {
        val distinct = SensorIdentity.distinctLogicalSensorIds(sensorIds.mapNotNull(::normalize))
        synchronized(this) {
            prefs()
                .edit()
                .putString(KEY_SELECTED_ORDER, repairForWrite(distinct))
                .apply()
        }
        notifySelectionSaved()
    }

    private fun notifySelectionSaved() {
        notifyStoredChanged()
        // The watch draws the same selection; it learns of a change here, not
        // on its next handshake.
        if (!Applic.isWearable) runCatching { WearPrefsSync.push() }
    }

    /** The stored order was written by something else (the phone's mirror). */
    fun notifyStoredChanged() {
        _revision.update { it + 1L }
    }

    fun selectedOrder(): List<String> = readStored()

    fun setSelectedOrder(sensorIds: List<String>) {
        writeStored(sensorIds)
    }

    fun selectedAvailable(
        availableSensorIds: Iterable<String?>,
        primarySensorId: String?
    ): List<String> {
        val available = SensorIdentity.distinctLogicalSensorIds(availableSensorIds)
        if (available.isEmpty()) {
            return normalize(primarySensorId)?.let(::listOf) ?: emptyList()
        }

        val stored = readStored()
        val selected = stored.filter { selected ->
            available.any { availableId -> SensorIdentity.matches(availableId, selected) }
        }
        if (selected.isNotEmpty()) {
            return selected
        }

        val primary = normalize(primarySensorId)
        val resolvedPrimary = available.firstOrNull { SensorIdentity.matches(it, primary) }
        return listOf(resolvedPrimary ?: available.first())
    }

    /** Keeps hidden sensors in their slots while respecting selection changes from other screens. */
    fun dashboardOrder(availableIds: List<String>, selected: List<String>): List<String> {
        val saved = readStored(KEY_DASHBOARD_ORDER).filter { id ->
            availableIds.any { SensorIdentity.matches(it, id) }
        }
        val ordered = SensorIdentity.distinctLogicalSensorIds(saved + selected + availableIds)
        val selectedInOrder = selected.iterator()
        return ordered.map { id ->
            if (selected.any { SensorIdentity.matches(it, id) }) selectedInOrder.next() else id
        }
    }

    fun setDashboardOrder(sensorIds: List<String>, selected: List<String>? = null) {
        synchronized(this) {
            val editor = prefs().edit().putString(KEY_DASHBOARD_ORDER, repairForWrite(sensorIds))
            if (selected != null) editor.putString(KEY_SELECTED_ORDER, repairForWrite(selected))
            editor.apply()
        }
        _dashboardOrderRevision.update { it + 1L }
        if (selected != null) notifySelectionSaved()
    }

    /**
     * Repair the two display orders after a driver has persisted its verified identity.
     * The caller must establish that oldId was its provisional ID and newId
     * belongs to that same sensor; this method does not interpret vendor IDs.
     * Do not change calibration/storage identities or infer a new primary from live data.
     */
    internal fun repairPromotedDisplaySelection(context: Context, oldId: String, newId: String) {
        var selectionChanged = false
        var dashboardChanged = false
        synchronized(this) {
            val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = preferences.edit()
            for (key in listOf(KEY_SELECTED_ORDER, KEY_DASHBOARD_ORDER)) {
                val stored = preferences.getString(key, "").orEmpty()
                val repaired = repairPromotedDisplayOrder(stored, oldId, newId) {
                    ManagedSensorIdentityRegistry.resolvePromotedDisplaySelection(context, it)
                }
                if (repaired == stored) continue
                editor.putString(key, repaired)
                if (key == KEY_SELECTED_ORDER) selectionChanged = true else dashboardChanged = true
            }
            if (selectionChanged || dashboardChanged) editor.apply()
        }
        if (dashboardChanged) _dashboardOrderRevision.update { it + 1L }
        if (selectionChanged) notifySelectionSaved()
    }

    internal fun repairPromotedDisplayOrder(
        order: String,
        oldId: String,
        newId: String,
        resolve: (String) -> String?,
    ): String {
        val entries = order.split(SEPARATOR)
        val mapped = entries.map { id ->
            if (oldId.isNotBlank() && newId.isNotBlank() && oldId != newId &&
                id.equals(oldId, ignoreCase = true)) newId else resolve(id) ?: id
        }
        if (mapped == entries) return order
        return mapped.distinctBy { it.uppercase(java.util.Locale.ROOT) }.joinToString(SEPARATOR)
    }

    fun moveToFront(sensorId: String, availableSensorIds: Iterable<String?> = emptyList()): List<String> {
        val normalized = normalize(sensorId) ?: return selectedOrder()
        val available = SensorIdentity.distinctLogicalSensorIds(availableSensorIds)
        val current = if (available.isEmpty()) {
            readStored()
        } else {
            selectedAvailable(available, primarySensorId = normalized)
        }
        val next = buildList {
            add(normalized)
            current.forEach { sensor ->
                if (!SensorIdentity.matches(sensor, normalized)) add(sensor)
            }
        }
        writeStored(next)
        return next
    }

    fun toggle(
        sensorId: String,
        availableSensorIds: Iterable<String?>,
        primarySensorId: String?
    ): List<String> {
        val normalized = normalize(sensorId) ?: return selectedAvailable(availableSensorIds, primarySensorId)
        val current = selectedAvailable(availableSensorIds, primarySensorId)
        val alreadySelected = current.any { SensorIdentity.matches(it, normalized) }
        val next = when {
            alreadySelected && current.size <= 1 -> current
            alreadySelected -> current.filterNot { SensorIdentity.matches(it, normalized) }
            else -> current + normalized
        }
        writeStored(next)
        return next
    }
}
