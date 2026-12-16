package tk.glucodata.ui

import tk.glucodata.SensorBadge
import tk.glucodata.SensorDisplayName
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorSourceResolver
import tk.glucodata.SensorTypeName
import tk.glucodata.SensorVendor
import tk.glucodata.drivers.sibionics.SibionicsConstants
import tk.glucodata.sensorBadge

internal data class HistorySensorIdentity(val name: String, val vendor: SensorVendor, val badge: SensorBadge) {
    val label get() = listOf(badge.brand, name).filter { it.isNotBlank() }.joinToString("  ")
}

// Resolve once per identity off the UI thread. A retired sensor may have lost its
// driver registration but retained its stamped shell or managed storage prefix.
internal fun historySensorIdentity(id: String): HistorySensorIdentity {
    val canonical = SensorIdentity.resolveAppSensorId(id) ?: id
    val kind = when {
        canonical.startsWith(SibionicsConstants.MANAGED_PREFIX) -> SensorSourceResolver.SENSOR_KIND_SIBIONICS
        canonical.startsWith("X-") -> SensorSourceResolver.SENSOR_KIND_AIDEX
        else -> SensorSourceResolver.resolveSensorKind(canonical, SensorSourceResolver.SENSOR_KIND_UNKNOWN)
    }
    val vendor = when (kind) {
        SensorSourceResolver.SENSOR_KIND_ICAN -> SensorVendor.SINOCARE
        SensorSourceResolver.SENSOR_KIND_OTTAI -> SensorVendor.OTTAI
        SensorSourceResolver.SENSOR_KIND_MQ -> SensorVendor.GLUTEC
        SensorSourceResolver.SENSOR_KIND_ANYTIME -> SensorVendor.YUWELL
        SensorSourceResolver.SENSOR_KIND_MEDTRUM -> SensorVendor.MEDTRUM
        SensorSourceResolver.SENSOR_KIND_NIGHTSCOUT -> SensorVendor.NIGHTSCOUT
        else -> SensorVendor.fromNativeKind(kind)
    }
    // A family prefix alone does not distinguish GS1, GS2 and GS3.
    val type = if (vendor == SensorVendor.SIBIONICS) SensorTypeName.UNKNOWN else SensorTypeName.fromNativeKind(kind)
    val display = SensorDisplayName.serialLabel(type, canonical) ?: SensorDisplayName.resolve(canonical)
    val name = SensorDisplayName.stripManagedPrefix(display).ifBlank { canonical }
    return HistorySensorIdentity(name, vendor, sensorBadge(vendor, type))
}
