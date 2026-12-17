package tk.glucodata.ui.setup

import android.content.Context
import tk.glucodata.Log
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.OttaiConstants
import tk.glucodata.drivers.ottai.OttaiRegistry

private const val TAG = "OttaiStoredFormula"

/**
 * The stored credentials an explicit Connect uses, with a missing glucose formula asked for again.
 *
 * Connect used to return any stored record that had keys, so one saved without a formula (the
 * cloud gave keyA but no usable coefficient) was never fetched again, although the card tells
 * the user to fetch them again. Only the formula is taken from the cloud answer, and only when it
 * belongs to the same keys: everything else, such as a start confirmed over BLE, stays as it is
 * stored when the answer comes.
 * Any miss keeps the stored record, with the cloud failure if there was one; no temporary bind
 * is made for it.
 */
internal fun ottaiCompleteStoredFormula(
    context: Context,
    canonical: String,
    stored: OttaiRegistry.DeviceMaterials,
    fetchFromCloud: () -> OttaiMaterialFetch = { ottaiCloudMaterials(context, canonical) },
): OttaiMaterialFetch {
    if (stored.method.isNotBlank() && stored.coefficient.isNotBlank()) return OttaiMaterialFetch(stored)
    val fetch = runCatching(fetchFromCloud)
        .onFailure { Log.w(TAG, "formula refetch failed: ${it.javaClass.simpleName}") }
        .getOrDefault(OttaiMaterialFetch(null))
    val fetched = fetch.materials
    // A coefficient without a method of its own may still go with the stored method.
    val merged = fetched?.let { stored.copy(method = it.method.ifBlank { stored.method }, coefficient = it.coefficient) }
    if (merged == null || merged.method.isBlank() || merged.coefficient.isBlank() ||
        !fetched.keyAHex.equals(stored.keyAHex, ignoreCase = true)
    ) {
        return OttaiMaterialFetch(stored, fetch.failure)
    }
    // The record as it is now: what was written during the cloud call stays, and keys removed
    // or replaced meanwhile are not brought back.
    val current = OttaiRegistry.loadMaterials(context, canonical)
    if (!current.keyAHex.equals(stored.keyAHex, ignoreCase = true)) return OttaiMaterialFetch(stored, fetch.failure)
    if (!OttaiRegistry.saveMaterials(context, canonical, current.copy(method = merged.method, coefficient = merged.coefficient))) {
        return OttaiMaterialFetch(stored)
    }
    Log.i(TAG, "completed the stored formula of $canonical")
    return OttaiMaterialFetch(OttaiRegistry.loadMaterials(context, canonical))
}

/**
 * The sensor's materials as the cloud has them now: validation first, then the account binding.
 * A validation answer without a whole formula is the one that left the record partial, so the
 * binding is asked as well; a validated coefficient is kept for when the binding has none.
 */
private fun ottaiCloudMaterials(context: Context, canonical: String): OttaiMaterialFetch {
    if (OttaiRegistry.loadAccessToken(context).isBlank()) return OttaiMaterialFetch(null)
    val validation = OttaiCloudClient.validateForSetupWithResult(context, canonical)
    if (validation.failure?.isTokenInvalid == true) return OttaiMaterialFetch(null, validation.failure)
    val validated = validation.value?.device?.takeIf { it.keyA.isNotBlank() }
        ?.let { OttaiCloudClient.toMaterials(context, canonical, it) }
        ?.takeIf { it.coefficient.isNotBlank() }
    if (validated != null && validated.method.isNotBlank()) return OttaiMaterialFetch(validated)
    val binding = OttaiCloudClient.getBindDeviceWithResult(context)
    val bound = binding.value
        ?.takeIf { OttaiConstants.matchesCanonicalOrKnownNativeAlias(it.mac, canonical) }
        ?.let { OttaiCloudClient.toMaterials(context, OttaiConstants.canonicalSensorId(it.mac), it) }
        ?.takeIf { it.coefficient.isNotBlank() }
    return OttaiMaterialFetch(bound ?: validated, binding.failure ?: validation.failure)
}
