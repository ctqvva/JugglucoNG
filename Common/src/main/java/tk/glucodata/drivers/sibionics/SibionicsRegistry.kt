package tk.glucodata.drivers.sibionics

import android.content.Context
import android.content.SharedPreferences
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorUiSignals

object SibionicsRegistry {
    private val orphanMirrorReconcileLock = Any()
    @Volatile private var reconcilingOrphanMirrors = false

    private const val PREFS_NAME = "tk.glucodata_preferences"
    private const val PREF_SENSORS = "sibionics_managed_sensors"
    private const val PREF_LAST_INDEX_PREFIX = "sibionics_managed_last_index_"
    private const val PREF_START_TIME_PREFIX = "sibionics_managed_start_time_"
    private const val PREF_PROTOCOL_PREFIX = "sibionics_managed_protocol_"
    private const val PREF_VARIANT_PREFIX = "sibionics_managed_variant_"
    private const val PREF_AUTH_KEY_HINT_PREFIX = "sibionics_managed_auth_key_hint_"
    private const val PREF_PROBE_CODE_PREFIX = "sibionics_managed_probe_code_"
    private const val PREF_SHORT_CODE_PREFIX = "sibionics_managed_short_code_"
    private const val PREF_LAST_GLUCOSE_MGDL_PREFIX = "sibionics_managed_last_glucose_mgdl_"
    private const val PREF_LAST_RAW_MGDL_PREFIX = "sibionics_managed_last_raw_mgdl_"
    private const val PREF_LAST_READING_TIME_PREFIX = "sibionics_managed_last_reading_time_"
    private const val PREF_ALGORITHM_STATE_PREFIX = "sibionics_managed_algorithm_state_"
    // Receiver-local staging. Deliberately outside ManagedSensorHandoff's export namespaces.
    private const val PREF_PENDING_HANDOFF_PREFIX = "local_pending_sibionics_handoff_v1_"
    private const val PREF_AUTO_RESET_DAYS_PREFIX = "sibionics_managed_auto_reset_days_"
    private const val PREF_RESET_POSTPONED_UNTIL_PREFIX = "sibionics_managed_reset_postponed_until_"
    private const val PREF_RESET_REMINDER_AT_PREFIX = "sibionics_managed_reset_reminder_at_"
    private const val PREF_RESET_REQUESTED_PREFIX = "sibionics_managed_reset_requested_"
    private const val PREF_AUTO_RESET_NOT_BEFORE_PREFIX = "sibionics_managed_auto_reset_not_before_"
    private const val PREF_CUSTOM_ALGORITHM_PREFIX = "sibionics_managed_custom_algorithm_"
    private const val PREF_ALGORITHM_SELECTION_PREFIX = "sibionics_managed_algorithm_selection_"
    private const val PREF_ALGORITHM_SENSITIVITY_PREFIX = "sibionics_managed_algorithm_sensitivity_"
    private const val PREF_LOCAL_REBUILD_FINGERPRINT_PREFIX = "sibionics_managed_rebuild_fingerprint_"
    private const val PREF_INTEGRATED_CALIBRATION_BASELINE_PREFIX = "sibionics_managed_calibration_baseline_"
    private const val PREF_GS1PRO_USER_ID_PREFIX = "sibionics_managed_gs1pro_user_id_"
    private const val PREF_GS1PRO_SENS_PREFIX = "sibionics_managed_gs1pro_sens_"
    private const val PREF_GS1PRO_SERIAL_PREFIX = "sibionics_managed_gs1pro_serial_"
    private const val PREF_GS1PRO_ANCHOR_SEC_PREFIX = "sibionics_managed_gs1pro_anchor_sec_"
    private const val PREF_GS1PRO_WATERMARK_PREFIX = "sibionics_managed_gs1pro_watermark_"
    private const val PREF_GS1PRO_DELTA10_PREFIX = "sibionics_managed_gs1pro_delta10_"
    private const val PREF_GS1PRO_ANCHOR_INDEX_PREFIX = "sibionics_managed_gs1pro_anchor_idx_"
    private const val PREF_GS1PRO_PENDING_PREFIX = "sibionics_managed_gs1pro_pending_"
    private const val PREF_GS1PRO_LATEST_TIME_PREFIX = "sibionics_managed_gs1pro_latest_time_"
    private const val PREF_GS1PRO_LATEST_AUTO_PREFIX = "sibionics_managed_gs1pro_latest_auto_"
    private const val PREF_GS1PRO_LATEST_RAW_PREFIX = "sibionics_managed_gs1pro_latest_raw_"
    private const val PREF_GS1PRO_LATEST_AUTO_INDEX_PREFIX = "sibionics_managed_gs1pro_latest_auto_idx_"
    private const val PREF_GS1PRO_LATEST_RAW_INDEX_PREFIX = "sibionics_managed_gs1pro_latest_raw_idx_"
    private const val PREF_GS3_IDENTITY_MAC_PREFIX = "sibionics_managed_gs3_identity_mac_"
    private const val PREF_GS3_LAST_LIVE_INDEX_PREFIX = "sibionics_managed_gs3_last_live_index_"
    private const val PREF_GS3_ANCHOR_MIN_INDEX_PREFIX = "sibionics_managed_gs3_anchor_min_index_"
    private const val PREF_GS3_BOUNDARIES_PREFIX = "sibionics_managed_gs3_boundaries_"
    private const val PREF_GS3_PREV_START_TIME_PREFIX = "sibionics_managed_gs3_prev_start_time_"
    private const val SIBIONICS_GTIN_PREFIX = "0697283164"
    private val SENSOR_QR_PATTERN = Regex(
        "^\u001D?01(\\d{14})11\\d{6}17\\d{6}10[A-Z0-9]{8,20}\u001D?21([A-Z0-9]{10,20})(?:\u001D?240([A-Z0-9]{8,20}))?\u001D?$",
    )

    data class IntegratedCalibrationBaseline(
        val unit: Int,
        val values: FloatArray,
        val timestamps: LongArray,
    )

    data class SensorRecord(
        val sensorId: String,
        val address: String,
        val displayName: String,
        val variant: SibionicsConstants.Variant,
        val shortCode: String,
        val bleName: String = "",
        val legacyNativeName: String = "",
    ) {
        fun matchesId(id: String?): Boolean =
            SibionicsConstants.matchesId(sensorId, id) ||
                SibionicsConstants.matchesId(displayName, id) ||
                SibionicsConstants.matchesId(shortCode, id) ||
                SibionicsConstants.matchesId(bleName, id)
    }

    data class SetupIdentity(
        val sensorId: String,
        val displayName: String,
        val shortCode: String,
        val bleName: String,
        val qrDerived: Boolean,
        val probeCode: String = "",
    )

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun isSupportedQrPayload(source: String?): Boolean {
        return supportedQrMatch(source) != null
    }

    internal fun isSupportedQrPayload(
        source: String?,
        variant: SibionicsConstants.Variant,
    ): Boolean {
        val v120 = qrPayloadIsV120Identity(source) ?: return false
        return acceptsIdentityForm(variant, v120)
    }

    /**
     * Whether a supported QR payload carries the V120 (Sibionics 2) serial form, or null when the
     * payload is not a Sibionics sensor code at all. Lets setup tell "wrong sensor type selected"
     * apart from "this is not a Sibionics code".
     */
    internal fun qrPayloadIsV120Identity(source: String?): Boolean? {
        val ai21 = supportedQrMatch(source)?.groupValues?.get(2) ?: return null
        return isV120IdentityToken(ai21)
    }

    /**
     * Same family check for a hand-typed serial, which never carries the GS1 framing the QR gate
     * validates. Without it, typing a Sibionics 2 serial under a single-piece sensor type (or the
     * reverse) registers the sensor under the wrong variant, and nothing downstream disagrees.
     */
    @JvmStatic
    fun isManualSerialForVariant(serial: String?, variant: SibionicsConstants.Variant): Boolean {
        val normalized = SibionicsConstants.normalizeBleName(serial)
        if (normalized.length !in 10..20) return false
        return acceptsIdentityForm(variant, isV120IdentityToken(normalized))
    }

    private fun acceptsIdentityForm(
        variant: SibionicsConstants.Variant,
        isV120Identity: Boolean,
    ): Boolean =
        when (variant) {
            SibionicsConstants.Variant.SIBIONICS2 -> isV120Identity
            SibionicsConstants.Variant.GS3 -> false
            // No label format is known for GS3 CN: setup binds it from the Bluetooth list.
            SibionicsConstants.Variant.GS3_CN -> false
            else -> !isV120Identity
        }

    private fun isV120IdentityToken(value: String): Boolean =
        value.startsWith("P") || value.startsWith("XPT")

    private fun supportedQrMatch(source: String?): MatchResult? {
        val match = SENSOR_QR_PATTERN.matchEntire(cleanQrPayload(source)) ?: return null
        val gtin = match.groupValues[1]
        if (!gtin.startsWith(SIBIONICS_GTIN_PREFIX)) return null
        val body = gtin.dropLast(1)
        val checksum = body.mapIndexed { index, char ->
            val digit = char.digitToInt()
            if ((body.length - index) % 2 == 1) digit * 3 else digit
        }.sum()
        if ((10 - checksum % 10) % 10 != gtin.last().digitToInt()) return null
        if (deriveNativeQrName(source) == null && parseGs1ProUdi(source) == null) return null
        return match
    }

    /**
     * GS1 Pro UDI fields (01) GTIN, (10) batch, (21) serial, (240) additional
     * identifier. The (240) value ends with the printed 8-char connection code;
     * the BLE identity observed in the field is batch[2..8] + connection-code
     * head (e.g. batch LTD2260517B + GJ8TV9X458C -> D22605TV9X...TV9X...), which
     * the legacy positional windows in [deriveNativeQrName] cannot reproduce
     * once (240) is appended, so GS1 Pro gets structured extraction instead.
     */
    internal data class Gs1ProUdi(
        val batch: String,
        val serial: String,
        val additional: String,
    ) {
        val connectionCode: String get() = additional.takeLast(8)
        val sensToken: String get() = connectionCode.takeLast(4)

        /** Candidate advertised identity: batch fragment + connection-code head. */
        val bleIdentity: String get() = batch.drop(2).take(6) + connectionCode.take(4)
    }

    internal fun parseGs1ProUdi(source: String?): Gs1ProUdi? {
        val cleaned = cleanQrPayload(source)
        val match = GS1PRO_UDI_PATTERN.matchEntire(cleaned) ?: return null
        val batch = match.groupValues[1]
        val serial = match.groupValues[2]
        val additional = match.groupValues[3]
        if (batch.length < 8 || serial.length < 8 || additional.length < 8) return null
        return Gs1ProUdi(batch, serial, additional)
    }

    private val GS1PRO_UDI_PATTERN = Regex(
        "^\u001D?01\\d{14}\u001D?11\\d{6}\u001D?17\\d{6}\u001D?10([A-Z0-9]+?)" +
            "\u001D?21([A-Z0-9]+?)\u001D?240([A-Z0-9]+)\u001D?$",
    )

    @JvmStatic
    fun buildIdentity(
        rawInput: String?,
        bleName: String?,
        variant: SibionicsConstants.Variant,
    ): SetupIdentity {
        if (variant == SibionicsConstants.Variant.GS1PRO_CN && bleName.isNullOrBlank()) {
            // Manual serial entry: the printed (21) serial is NOT the advertised
            // BLE name, and legacy identity windows fabricate a wrong one
            // (observed: B0-prefixed IDs that never match on air). Keep the
            // typed serial as the identity, leave the BLE name unknown for
            // manager-side candidate matching, and persist it as the expected
            // device serial for verification.
            val manualSerial = SibionicsConstants.normalizeBleName(rawInput)
            if (isGs1ProManualSerial(manualSerial)) {
                return SetupIdentity(
                    sensorId = SibionicsConstants.canonicalSensorId(manualSerial),
                    displayName = manualSerial,
                    shortCode = manualSerial.takeLast(8),
                    bleName = "",
                    qrDerived = false,
                )
            }
        }
        if (variant == SibionicsConstants.Variant.GS1PRO_CN) {
            parseGs1ProUdi(rawInput)?.let { udi ->
                val advertised = deriveBleName(bleName)
                    ?: SibionicsConstants.normalizeBleName(bleName).takeIf { it.isNotBlank() }
                    ?: udi.bleIdentity
                return SetupIdentity(
                    sensorId = SibionicsConstants.canonicalSensorId(udi.bleIdentity),
                    displayName = udi.bleIdentity,
                    shortCode = udi.connectionCode,
                    bleName = advertised,
                    qrDerived = true,
                )
            }
        }
        val normalizedBle = SibionicsConstants.normalizeBleName(bleName)
        val normalizedRaw = SibionicsConstants.normalizeBleName(rawInput)
        // The native V120 identity window is defined against the framed QR payload. Keep GS
        // separators here: normalizing first shortens a 65-byte payload and selects the wrong
        // extraction branch, shifting both the leading and trailing identity characters.
        val useStructuredV120Serial = variant == SibionicsConstants.Variant.SIBIONICS2
        val framedQrName = deriveNativeQrName(rawInput, useStructuredV120Serial)
        val source = when {
            normalizedRaw.isNotBlank() -> normalizedRaw
            normalizedBle.isNotBlank() -> normalizedBle
            else -> variant.displayLabel
        }
        val qrName = framedQrName ?: deriveNativeQrName(source, useStructuredV120Serial)
        val qrShortView = qrName?.takeLast(11)?.takeIf { it.length == 11 }
        val resolvedBleName = deriveBleName(normalizedBle.takeIf { it.isNotBlank() } ?: source).orEmpty()
        val display = qrShortView ?: deriveDisplayName(source, variant)
        val fallback = variant.fallbackShortCode
        val shortCode = qrShortView
            ?.take(8)
            ?.takeIf { it.length == 8 }
            ?: SibionicsSensitivity.deriveShortCode(
                resolvedBleName.takeIf { it.isNotBlank() } ?: source.takeIf { it.isNotBlank() } ?: rawInput,
                fallback,
            )
        val idBase = if (display.isNotBlank()) display else shortCode
        return SetupIdentity(
            sensorId = SibionicsConstants.canonicalSensorId(idBase),
            displayName = display.ifBlank { "${variant.displayLabel} $shortCode" },
            shortCode = shortCode,
            bleName = resolvedBleName,
            qrDerived = framedQrName != null,
            probeCode = if (variant == SibionicsConstants.Variant.SIBIONICS2) {
                supportedQrMatch(rawInput)?.groupValues?.get(2)
                    ?.takeIf { SibionicsProbeSensitivity.tryDecode(it) != null }.orEmpty()
            } else "",
        )
    }

    /**
     * @param variantIsUserChoice true only when the caller is the setup flow acting on a type the
     *   user just picked. Every other caller inherits the recorded type: nothing the driver
     *   observes on air may re-type a sensor. See [SibionicsVariantLock].
     */
    @JvmStatic
    @JvmOverloads
    fun ensureSensorRecord(
        context: Context,
        rawInput: String?,
        address: String?,
        displayName: String?,
        variant: SibionicsConstants.Variant,
        shortCodeOverride: String? = null,
        bleNameOverride: String? = null,
        variantIsUserChoice: Boolean = false,
    ): SensorRecord {
        val records = persistedRecords(context).toMutableList()
        // The requested variant shapes the identity (only Sibionics 2 uses the structured V120
        // serial), so resolve the locked variant first and rebuild the identity under it.
        val probe = locateRecord(records, buildIdentity(rawInput, bleNameOverride ?: displayName, variant))
        val lockedVariant = SibionicsVariantLock.variantForWrite(
            existingVariant = records.getOrNull(probe)?.variant,
            requestedVariant = variant,
            isUserChoice = variantIsUserChoice,
        )
        if (lockedVariant != variant) {
            Log.w(
                SibionicsConstants.TAG,
                "refusing to re-type ${records.getOrNull(probe)?.sensorId} as ${variant.id}; " +
                    "it stays ${lockedVariant.id} until setup says otherwise",
            )
        }
        val identity = buildIdentity(rawInput, bleNameOverride ?: displayName, lockedVariant)
        val sensorId = identity.sensorId
        val shortCode = shortCodeOverride
            ?.let { SibionicsConstants.normalizeBleName(it) }
            ?.takeIf { it.length == 8 }
            ?: identity.shortCode
        val idx = if (lockedVariant == variant) probe else locateRecord(records, identity)
        val existing = records.getOrNull(idx)
        val normalizedAddress = SibionicsConstants.normalizeBleAddress(address)
            ?: SibionicsConstants.normalizeBleAddress(existing?.address)
            ?: ""
        val visible = usableDisplayName(displayName)
            ?: identity.displayName.takeIf { identity.qrDerived }
            ?: usableDisplayName(existing?.displayName)
            ?: identity.displayName
        val bleName = deriveBleName(bleNameOverride)
            .orEmpty()
            .ifBlank { identity.bleName }
            .ifBlank { deriveBleName(displayName) ?: "" }
            .ifBlank { existing?.bleName.orEmpty() }
        val record = SensorRecord(
            sensorId = sensorId,
            address = normalizedAddress,
            displayName = visible,
            variant = lockedVariant,
            shortCode = shortCode,
            bleName = bleName,
            legacyNativeName = existing?.legacyNativeName.orEmpty(),
        )
        if (idx >= 0) records[idx] = record else records.add(record)
        writeRecords(context, records)
        saveVariant(context, sensorId, lockedVariant)
        saveShortCode(context, sensorId, shortCode)
        if (lockedVariant == SibionicsConstants.Variant.GS1PRO_CN) {
            // Sensitivity provenance: only the (240) additional identifier of a
            // scanned UDI label yields a sens token (its last 4 chars, the tail
            // of the printed connection code). Bluetooth-list and manual setups
            // carry no token, and activation stays disabled for them.
            val sensToken = parseGs1ProUdi(rawInput)?.sensToken
            if (sensToken != null) {
                saveGs1ProSensCode(context, sensorId, sensToken)
            }
            parseGs1ProUdi(rawInput)?.let { saveGs1ProSerial(context, sensorId, it.serial) }
                ?: run {
                    val manualSerial = SibionicsConstants.normalizeBleName(rawInput)
                    if (isGs1ProManualSerial(manualSerial)) {
                        saveGs1ProSerial(context, sensorId, manualSerial)
                    }
                }
        }
        if (identity.probeCode.isNotEmpty()) {
            prefs(context).edit().putString(PREF_PROBE_CODE_PREFIX + sensorId, identity.probeCode).apply()
        } else if (lockedVariant != SibionicsConstants.Variant.SIBIONICS2) {
            prefs(context).edit().remove(PREF_PROBE_CODE_PREFIX + sensorId).apply()
        }
        ManagedSensorUiSignals.markDeviceListDirty()
        SensorIdentity.invalidateCaches()
        return record
    }

    private fun locateRecord(records: List<SensorRecord>, identity: SetupIdentity): Int =
        records.indexOfFirst {
            it.matchesId(identity.sensorId) ||
                (identity.bleName.isNotBlank() && it.matchesId(identity.bleName))
        }

    /** Setup adding a sensor: the one path allowed to state, or restate, what a sensor is. */
    @JvmStatic
    fun addSensorAndStart(
        context: Context,
        rawInput: String?,
        address: String?,
        displayName: String?,
        variant: SibionicsConstants.Variant,
        bleName: String? = null,
    ): SensorRecord {
        val record = ensureSensorRecord(
            context = context,
            rawInput = rawInput,
            address = address,
            displayName = displayName,
            variant = variant,
            bleNameOverride = bleName,
            variantIsUserChoice = true,
        )
        // A setup retype can move a sensor across protocol families (e.g. GS1 CN
        // -> GS1 Pro). updateDevices would keep the existing callback by sensor
        // id, so replace it here when its driver class no longer matches the
        // recorded variant; updateDevices below recreates the right one.
        val expectedManager = when {
            record.variant.usesGs1ProProtocol -> SibionicsGs1ProBleManager::class
            record.variant.usesGs3Protocol -> SibionicsGs3BleManager::class
            else -> SibionicsBleManager::class
        }
        SensorBluetooth.mygatts()?.filter { record.matchesId(it.SerialNumber) }
            ?.filter { !expectedManager.java.isInstance(it) }
            ?.forEach { stale ->
                Log.w(
                    SibionicsConstants.TAG,
                    "replacing ${stale.javaClass.simpleName} with ${expectedManager.simpleName} " +
                        "for retyped ${record.sensorId} (${record.variant.id})",
                )
                runCatching {
                    (stale as? tk.glucodata.drivers.ManagedBluetoothSensorDriver)?.softDisconnect()
                }
                synchronized(SensorBluetooth.gattcallbacks) {
                    SensorBluetooth.gattcallbacks.remove(stale)
                }
                runCatching { stale.close() }
            }
        SensorBluetooth.mygatts()?.filterIsInstance<SibionicsBleManager>()
            ?.filter { record.matchesId(it.SerialNumber) }
            ?.forEach { it.refreshProbeCalibration(context) }
        SensorBluetooth.mygatts()?.filterIsInstance<SibionicsGs1ProBleManager>()
            ?.filter { record.matchesId(it.SerialNumber) }
            ?.forEach { it.refreshSetupRecord(context) }
        runCatching {
            if (tk.glucodata.Natives.getusebluetooth()) {
                SensorBluetooth.updateDevices()
            }
        }.onFailure {
            Log.stack(SibionicsConstants.TAG, "addSensorAndStart(updateDevices)", it)
        }
        UiRefreshBus.requestStatusRefresh()
        return record
    }

    @JvmStatic
    fun persistedRecords(context: Context): List<SensorRecord> {
        val raw = prefs(context).getStringSet(PREF_SENSORS, emptySet()) ?: return emptyList()
        return raw.mapNotNull { parseRecord(it) }
    }

    @JvmStatic
    fun findRecord(context: Context?, sensorId: String?): SensorRecord? {
        val ctx = context ?: return null
        val id = sensorId?.takeIf { it.isNotBlank() } ?: return null
        val records = persistedRecords(ctx)
        records.firstOrNull { it.matchesId(id) }?.let { return it }
        val stripped = SibionicsConstants.stripManagedPrefix(id)
        return records
            .filter {
                val display = SibionicsConstants.normalizeBleName(it.displayName)
                stripped.isNotBlank() && display.endsWith(stripped.takeLast(6), ignoreCase = true)
            }
            .singleOrNull()
    }

    internal fun canClaimUnboundSibionics2Device(
        record: SensorRecord,
        records: List<SensorRecord>,
        deviceName: String?,
        address: String?,
    ): Boolean {
        if (record.variant != SibionicsConstants.Variant.SIBIONICS2 || record.address.isNotBlank()) return false
        if (!SibionicsConstants.isSibionics2TransmitterName(deviceName)) return false
        val normalizedAddress = SibionicsConstants.normalizeBleAddress(address) ?: return false
        if (records.any {
                !it.matchesId(record.sensorId) &&
                    SibionicsConstants.normalizeBleAddress(it.address)?.equals(normalizedAddress, ignoreCase = true) == true
            }
        ) return false
        val unbound = records.filter {
            it.variant == SibionicsConstants.Variant.SIBIONICS2 && it.address.isBlank()
        }
        return unbound.size == 1 && unbound.single().matchesId(record.sensorId)
    }

    @JvmStatic
    fun resolveCanonicalSensorId(context: Context?, sensorId: String?): String? =
        findRecord(context, sensorId)?.sensorId

    @JvmStatic
    fun removeSensor(
        context: Context,
        sensorId: String?,
        preserveResumeState: Boolean = false,
    ) {
        val record = findRecord(context, sensorId) ?: return
        val wasMainSensor = record.matchesId(SensorIdentity.resolveMainSensor())
        val replacementSensor = if (wasMainSensor) {
            runCatching { SensorBluetooth.resolveReplacementSensorSerial(record.sensorId) }
                .onFailure { Log.stack(SibionicsConstants.TAG, "removeSensor(resolveReplacement)", it) }
                .getOrNull()
        } else {
            null
        }
        finishNativeMirror(record)
        val id = record.sensorId
        val remainingRecords = persistedRecords(context).filter { !it.matchesId(record.sensorId) }
        val remainingSet = remainingRecords.map { encodeRecord(it) }.toSet()
        val committed = prefs(context).edit().apply {
            // Ordinary UI disconnect removes ownership but deliberately retains
            // the exact algorithm cursor/checkpoint and raw source journal. If the
            // same physical sensor is added again, it can continue at the first
            // missing index instead of downloading and replacing its whole history.
            // An explicit wipe still removes every piece of resumable state.
            putStringSet(PREF_SENSORS, remainingSet)
            remove(PREF_PENDING_HANDOFF_PREFIX + id)
            if (!preserveResumeState) {
                remove(PREF_GS1PRO_USER_ID_PREFIX + id)
                remove(PREF_GS1PRO_SENS_PREFIX + id)
                remove(PREF_GS1PRO_SERIAL_PREFIX + id)
                remove(PREF_GS1PRO_ANCHOR_SEC_PREFIX + id)
                remove(PREF_GS1PRO_WATERMARK_PREFIX + id)
                remove(PREF_GS1PRO_DELTA10_PREFIX + id)
                remove(PREF_GS1PRO_ANCHOR_INDEX_PREFIX + id)
                remove(PREF_GS1PRO_PENDING_PREFIX + id)
                remove(PREF_GS1PRO_LATEST_TIME_PREFIX + id)
                remove(PREF_GS1PRO_LATEST_AUTO_PREFIX + id)
                remove(PREF_GS1PRO_LATEST_RAW_PREFIX + id)
                remove(PREF_GS1PRO_LATEST_AUTO_INDEX_PREFIX + id)
                remove(PREF_GS1PRO_LATEST_RAW_INDEX_PREFIX + id)
                remove(PREF_LAST_INDEX_PREFIX + id)
                remove(PREF_START_TIME_PREFIX + id)
                remove(PREF_PROTOCOL_PREFIX + id)
                remove(PREF_VARIANT_PREFIX + id)
                remove(PREF_SHORT_CODE_PREFIX + id)
                remove(PREF_PROBE_CODE_PREFIX + id)
                remove(PREF_LAST_GLUCOSE_MGDL_PREFIX + id)
                remove(PREF_LAST_RAW_MGDL_PREFIX + id)
                remove(PREF_LAST_READING_TIME_PREFIX + id)
                remove(PREF_ALGORITHM_STATE_PREFIX + id)
                remove(PREF_AUTO_RESET_DAYS_PREFIX + id)
                remove(PREF_CUSTOM_ALGORITHM_PREFIX + id)
                remove(PREF_ALGORITHM_SELECTION_PREFIX + id)
                remove(PREF_ALGORITHM_SENSITIVITY_PREFIX + id)
                remove(PREF_LOCAL_REBUILD_FINGERPRINT_PREFIX + id)
                remove(PREF_INTEGRATED_CALIBRATION_BASELINE_PREFIX + id)
                remove(PREF_GS3_IDENTITY_MAC_PREFIX + id)
                remove(PREF_GS3_LAST_LIVE_INDEX_PREFIX + id)
                remove(PREF_GS3_ANCHOR_MIN_INDEX_PREFIX + id)
                remove(PREF_GS3_BOUNDARIES_PREFIX + id)
                remove(PREF_GS3_PREV_START_TIME_PREFIX + id)
                // Goes with the start date it guards: a re-added sensor that keeps the old
                // session's start must also keep the backoff after the reset it was sent.
                remove(PREF_AUTO_RESET_NOT_BEFORE_PREFIX + id)
            }
            // A detached sensor must never execute a stale scheduled reset when
            // it is later re-added, even though its glucose continuation is kept.
            remove(PREF_RESET_POSTPONED_UNTIL_PREFIX + id)
            remove(PREF_RESET_REMINDER_AT_PREFIX + id)
            remove(PREF_RESET_REQUESTED_PREFIX + id)
        }.commit()
        if (!committed) {
            Log.e(SibionicsConstants.TAG, "Failed to persist removal of $id")
        } else if (wasMainSensor) {
            runCatching { SensorBluetooth.setCurrentSensorSelection(replacementSensor.orEmpty()) }
                .onFailure { Log.stack(SibionicsConstants.TAG, "removeSensor(rehomeCurrent)", it) }
        }
        SibionicsResetReminder.cancel(context, id)
        ManagedSensorUiSignals.markDeviceListDirty()
        SensorIdentity.invalidateCaches()
    }

    /**
     * Managed Sibionics readings are mirrored into a native sensor shell for
     * charts, followers and Wear sync. That shell is deliberately not the BLE
     * owner, but it still appears in Natives.activeSensors(). If it is left
     * active, SensorBluetooth immediately recreates a legacy callback after the
     * managed record is removed.
     */
    private fun finishNativeMirror(record: SensorRecord) {
        val aliases = linkedSetOf<String>()
        fun addAlias(value: String?) {
            value?.trim()?.takeIf { it.isNotBlank() }?.let(aliases::add)
        }
        addAlias(record.sensorId)
        addAlias(SibionicsConstants.stripManagedPrefix(record.sensorId))
        val nativeMirror = SibionicsConstants.nativeMirrorId(record.sensorId)
        addAlias(nativeMirror)
        addAlias(SibionicsConstants.stripManagedPrefix(nativeMirror))
        addAlias(record.legacyNativeName)
        addAlias(record.displayName)
        addAlias(record.bleName)

        val activeMatches = runCatching { Natives.activeSensors().orEmpty() }
            .getOrDefault(emptyArray())
            .filter { active -> aliases.any { it.equals(active, ignoreCase = true) } }
        for (candidate in activeMatches.distinctBy { it.lowercase() }) {
            if (finishNativeMirror(candidate, record.sensorId)) return
        }
    }

    internal fun finishNativeMirror(candidate: String, sensorId: String): Boolean {
        val streamPtr = runCatching { Natives.getdataptr(candidate) }
            .onFailure { Log.stack(SibionicsConstants.TAG, "finishNativeMirror(getdataptr $candidate)", it) }
            .getOrDefault(0L)
        if (streamPtr == 0L) return false
        return try {
            // finishfromSensorptr() derives the list index from the mirror's
            // namespaced directory and cannot resolve direct-stream SIBI shells.
            // A temporary stream owns the exact sensors.dat index, so finishSensor()
            // retires the shell synchronously without changing shared/native code.
            Natives.finishSensor(streamPtr)
            Log.i(SibionicsConstants.TAG, "Finished native mirror for $sensorId as $candidate")
            true
        } catch (error: Throwable) {
            Log.stack(SibionicsConstants.TAG, "finishNativeMirror(finishSensor $candidate)", error)
            false
        } finally {
            runCatching { Natives.freedataptr(streamPtr) }
                .onFailure { Log.stack(SibionicsConstants.TAG, "finishNativeMirror(freedataptr $candidate)", it) }
        }
    }

    internal fun matchesNativeMirrorIdentity(left: String?, right: String?): Boolean {
        val a = left?.trim().orEmpty()
        val b = right?.trim().orEmpty()
        if (a.isBlank() || b.isBlank()) return false
        if (a.equals(b, ignoreCase = true)) return true
        val aShort = SibionicsConstants.stripManagedPrefix(a)
        val bShort = SibionicsConstants.stripManagedPrefix(b)
        if (aShort.equals(bShort, ignoreCase = true)) return true
        val aMirror = SibionicsConstants.nativeMirrorId(a)
        val bMirror = SibionicsConstants.nativeMirrorId(b)
        return a.equals(bMirror, ignoreCase = true) ||
            b.equals(aMirror, ignoreCase = true) ||
            aShort.equals(SibionicsConstants.stripManagedPrefix(bMirror), ignoreCase = true) ||
            bShort.equals(SibionicsConstants.stripManagedPrefix(aMirror), ignoreCase = true)
    }

    internal fun reconcileOrphanedNativeMirrors(context: Context) {
        synchronized(orphanMirrorReconcileLock) {
            if (reconcilingOrphanMirrors) return
            reconcilingOrphanMirrors = true
        }
        try {
            val records = persistedRecords(context)
            val activeSensors = runCatching { Natives.activeSensors().orEmpty() }
                .onFailure { Log.stack(SibionicsConstants.TAG, "reconcileOrphanMirrors(activeSensors)", it) }
                .getOrDefault(emptyArray())
            activeSensors.forEach { nativeId ->
                val fullNativeName = runCatching { Natives.resolveFullSensorName(nativeId) }
                    .getOrNull()
                    ?.trim()
                    .orEmpty()
                if (!fullNativeName.startsWith(SibionicsConstants.MANAGED_PREFIX, ignoreCase = true) ||
                    records.any { it.matchesId(nativeId) || it.matchesId(fullNativeName) }
                ) {
                    return@forEach
                }
                // A SIBI: shell with no Kotlin record is not necessarily an orphan: a
                // sensor mirrored over Clone is exactly that -- the record lives on the
                // phone wearing it -- and finishing it here retired every mirrored
                // Sibionics seconds after it arrived.
                if (tk.glucodata.CloneSensorRegistry.isCloneSensor(nativeId) ||
                    tk.glucodata.CloneSensorRegistry.isCloneSensor(fullNativeName)
                ) {
                    return@forEach
                }

                // Older builds could delete the Kotlin record while leaving this
                // direct-stream shell active. Retire it before shared BLE restore
                // can mistake the short native alias for a legacy sensor.
                val mainSensor = SensorIdentity.resolveMainSensor()
                val wasMainSensor = matchesNativeMirrorIdentity(mainSensor, nativeId) ||
                    matchesNativeMirrorIdentity(mainSensor, fullNativeName)
                val replacementSensor = if (wasMainSensor) {
                    runCatching { SensorBluetooth.resolveReplacementSensorSerial(nativeId) }
                        .onFailure { Log.stack(SibionicsConstants.TAG, "orphanMirror(resolveReplacement)", it) }
                        .getOrNull()
                } else {
                    null
                }
                val retired = finishNativeMirror(nativeId, fullNativeName)
                if (retired && wasMainSensor) {
                    runCatching { SensorBluetooth.setCurrentSensorSelection(replacementSensor.orEmpty()) }
                        .onFailure { Log.stack(SibionicsConstants.TAG, "orphanMirror(rehomeCurrent)", it) }
                }
            }
        } finally {
            synchronized(orphanMirrorReconcileLock) {
                reconcilingOrphanMirrors = false
            }
        }
    }

    internal fun bindLegacyNativeName(context: Context, sensorId: String, legacyNativeName: String) {
        val normalized = legacyNativeName.trim().takeIf(SensorIdentity::isUsableSensorId) ?: return
        val records = persistedRecords(context).toMutableList()
        val index = records.indexOfFirst { it.matchesId(sensorId) }
        val existing = records.getOrNull(index) ?: return
        if (existing.legacyNativeName.equals(normalized, ignoreCase = true)) return
        records[index] = existing.copy(legacyNativeName = normalized)
        writeRecords(context, records)
        SensorIdentity.invalidateCaches()
    }

    internal data class HandoffSetup(
        val variant: SibionicsConstants.Variant,
        val shortCode: String,
        val probeCode: String?,
        val sensitivity: Float?,
        val selection: SibionicsAlgorithmSelection,
    )

    internal data class HandoffCheckpoint(
        val startMs: Long,
        val nextIndex: Int,
        val state: ByteArray?,
        val setup: HandoffSetup,
    ) {
        // Warm-up provisioning can leave both the live and durable session
        // unanchored. Only adopt the first anchor if neither has progressed.
        fun compatibleSession(localStartMs: Long, localNextIndex: Int, persistedStartMs: Long = localStartMs): Boolean =
            startMs > 0L && ((startMs == localStartMs && startMs == persistedStartMs) ||
                (localStartMs <= 0L && persistedStartMs <= 0L && localNextIndex <= 1))

        fun advances(localStartMs: Long, localNextIndex: Int, persistedStartMs: Long): Boolean =
            compatibleSession(localStartMs, localNextIndex, persistedStartMs) && nextIndex > maxOf(1, localNextIndex)
    }

    // A setup import may materialize a callback before it is eligible to
    // acquire. Keep only the identity of that incoming checkpoint in memory;
    // an ordinary process restart of a locally persisted cursor is not a handoff.
    private val provisionedPeerCheckpoints = ConcurrentHashMap<String, Pair<Long, Int>>()

    internal fun noteProvisionedPeerCheckpoint(sensorId: String, checkpoint: HandoffCheckpoint) {
        if (checkpoint.state != null && !checkpoint.setup.variant.usesGs1ProProtocol &&
            !checkpoint.setup.variant.usesGs3Protocol
        ) provisionedPeerCheckpoints[sensorId] = checkpoint.startMs to checkpoint.nextIndex
    }

    internal fun consumeProvisionedPeerCheckpoint(sensorId: String, startMs: Long, nextIndex: Int): Boolean =
        provisionedPeerCheckpoints.remove(sensorId) == (startMs to nextIndex)

    /** The record/configuration and checkpoint form one continuation. An
     * existing callback owns its local setup and may only import a checkpoint
     * that agrees with it. Never write these preferences independently. */
    internal fun handoffCheckpointKeys(sensorId: String): Set<String> = setOf(
        PREF_START_TIME_PREFIX, PREF_LAST_INDEX_PREFIX, PREF_ALGORITHM_STATE_PREFIX,
        PREF_VARIANT_PREFIX, PREF_SHORT_CODE_PREFIX, PREF_PROBE_CODE_PREFIX,
        PREF_ALGORITHM_SENSITIVITY_PREFIX, PREF_ALGORITHM_SELECTION_PREFIX,
        PREF_CUSTOM_ALGORITHM_PREFIX, PREF_PROTOCOL_PREFIX,
        PREF_LOCAL_REBUILD_FINGERPRINT_PREFIX,
    ).mapTo(mutableSetOf()) { it + sensorId }

    internal const val HANDOFF_RECORDS_KEY = PREF_SENSORS

    internal fun isHandoffRecordFor(sensorId: String, raw: String): Boolean =
        parseRecord(raw)?.sensorId == sensorId

    internal fun localHandoffSetup(context: Context, sensorId: String): HandoffSetup = HandoffSetup(
        loadVariant(context, sensorId), loadShortCode(context, sensorId), loadProbeCode(context, sensorId),
        loadAlgorithmSensitivityOverride(context, sensorId), loadAlgorithmSelection(context, sensorId),
    )

    internal fun incomingCheckpoint(sensorId: String, entries: Map<String, Any>): HandoffCheckpoint? {
        val start = entries[PREF_START_TIME_PREFIX + sensorId] as? Long ?: return null
        val index = entries[PREF_LAST_INDEX_PREFIX + sensorId] as? Int ?: return null
        if (start <= 0L || index <= 1) return null
        val setup = incomingHandoffSetup(sensorId, entries) ?: return null
        val encoded = entries[PREF_ALGORITHM_STATE_PREFIX + sensorId] as? String
        val state = encoded?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        return HandoffCheckpoint(start, index, state, setup)
    }

    /** Warm-up/initial setup may legitimately not yet contain a continuation. */
    internal fun compatibleInitialHandoff(context: Context, sensorId: String, entries: Map<String, Any>): Boolean {
        val records = (entries[HANDOFF_RECORDS_KEY] as? Set<*>)?.filterIsInstance<String>()
        if (records?.any { isHandoffRecordFor(sensorId, it) } != true &&
            (entries[PREF_VARIANT_PREFIX + sensorId] !is String || entries[PREF_SHORT_CODE_PREFIX + sensorId] !is String)) return false
        val index = entries[PREF_LAST_INDEX_PREFIX + sensorId] as? Int
        val start = entries[PREF_START_TIME_PREFIX + sensorId] as? Long ?: 0L
        val localStart = loadStartTimeMs(context, sensorId)
        if (index == null && (entries.containsKey(PREF_LAST_INDEX_PREFIX + sensorId) ||
            entries.containsKey(PREF_ALGORITHM_STATE_PREFIX + sensorId))) return false
        return (index ?: 0) in 0..1 && (start <= 0L || localStart <= 0L || start == localStart) &&
            incomingHandoffSetup(sensorId, entries) == localHandoffSetup(context, sensorId)
    }

    /** A duplicate setup receipt must still name a compatible staged or adopted
     * continuation, not merely a callback that survived from an older setup. */
    internal fun handoffPreparationReady(context: Context, sensorId: String, entries: Map<String, Any>): Boolean {
        val checkpoint = incomingCheckpoint(sensorId, entries) ?: return compatibleInitialHandoff(context, sensorId, entries)
        val localStart = loadStartTimeMs(context, sensorId)
        val localIndex = loadLastIndex(context, sensorId)
        if (!checkpoint.compatibleSession(localStart, localIndex) || checkpoint.setup != localHandoffSetup(context, sensorId)) return false
        if (localStart == checkpoint.startMs && localIndex >= checkpoint.nextIndex) return true
        return loadPendingHandoffCheckpoint(context, sensorId)?.let {
            it.startMs == checkpoint.startMs && it.setup == checkpoint.setup && it.nextIndex >= checkpoint.nextIndex
        } == true
    }

    private fun incomingHandoffSetup(sensorId: String, entries: Map<String, Any>): HandoffSetup? {
        val records = (entries[HANDOFF_RECORDS_KEY] as? Set<*>)?.filterIsInstance<String>()
            ?.mapNotNull(::parseRecord)?.filter { it.sensorId == sensorId }.orEmpty()
        if (records.map { it.variant to it.shortCode }.distinct().size > 1) return null
        val record = records.firstOrNull()
        val cachedVariant = variantById(entries[PREF_VARIANT_PREFIX + sensorId] as? String)
        val variant = SibionicsVariantLock.lockedVariant(record?.variant, cachedVariant)
        val shortCode = (entries[PREF_SHORT_CODE_PREFIX + sensorId] as? String)
            ?.takeIf { it.isNotBlank() } ?: record?.shortCode ?: SibionicsConstants.Variant.EU.fallbackShortCode
        val probe = entries[PREF_PROBE_CODE_PREFIX + sensorId] as? String
        val sensitivity = (entries[PREF_ALGORITHM_SENSITIVITY_PREFIX + sensorId] as? Float)
            ?.takeIf(SibionicsSensitivity::isSupported)
        val selection = (entries[PREF_ALGORITHM_SELECTION_PREFIX + sensorId] as? Int)
            ?.let { SibionicsAlgorithmSelection.fromStorage(it) }
            ?: when (entries[PREF_CUSTOM_ALGORITHM_PREFIX + sensorId] as? Boolean) {
                true -> SibionicsAlgorithmSelection.STATE_MODEL_CALIBRATED
                false -> SibionicsAlgorithmSelection.STOCK_CALIBRATED
                null -> SibionicsAlgorithmSelection.DEFAULT
            }
        return HandoffSetup(variant, shortCode, probe, sensitivity, selection)
    }

    /** Setup is acknowledged before the actual route can arrive. Keep this
     * continuation durable but separate from the active cursor and settings. */
    internal fun savePendingHandoffCheckpoint(context: Context, sensorId: String, checkpoint: HandoffCheckpoint): Boolean {
        val setup = checkpoint.setup
        val encoded = JSONObject().put("start", checkpoint.startMs).put("index", checkpoint.nextIndex)
            .put("state", checkpoint.state?.let { Base64.getEncoder().encodeToString(it) } ?: JSONObject.NULL)
            .put("variant", setup.variant.id).put("shortCode", setup.shortCode)
            .put("probeCode", setup.probeCode ?: JSONObject.NULL)
            .put("sensitivity", setup.sensitivity?.toDouble() ?: JSONObject.NULL)
            .put("selection", setup.selection.storageId)
        val prefs = prefs(context)
        val key = PREF_PENDING_HANDOFF_PREFIX + sensorId
        val previous = prefs.getString(key, null)
        if (prefs.edit().putString(key, encoded.toString()).commit()) return true
        // A failed commit updates SharedPreferences' in-memory map. Restore
        // the prior value there as well, so no unacknowledged stage is consumed.
        prefs.edit().putString(key, previous).apply()
        return false
    }

    internal fun loadPendingHandoffCheckpoint(context: Context, sensorId: String): HandoffCheckpoint? = runCatching {
        val raw = prefs(context).getString(PREF_PENDING_HANDOFF_PREFIX + sensorId, null) ?: return null
        val data = JSONObject(raw)
        val variant = variantById(data.getString("variant")) ?: return null
        val selection = SibionicsAlgorithmSelection.entries.firstOrNull { it.storageId == data.getInt("selection") } ?: return null
        val setup = HandoffSetup(variant, data.getString("shortCode"),
            if (data.isNull("probeCode")) null else data.getString("probeCode"),
            if (data.isNull("sensitivity")) null else data.getDouble("sensitivity").toFloat(), selection)
        HandoffCheckpoint(data.getLong("start"), data.getInt("index"),
            if (data.isNull("state")) null else Base64.getDecoder().decode(data.getString("state")), setup)
    }.getOrNull()

    internal fun clearPendingHandoffCheckpoint(context: Context, sensorId: String) {
        prefs(context).edit().remove(PREF_PENDING_HANDOFF_PREFIX + sensorId).commit()
    }

    /** One edit publishes the adopted anchor/cursor/state and retires its staged copy.
     * If persistence fails, the previously committed staged copy is still
     * recoverable on disk; the caller retains it for an immediate retry too. */
    internal fun saveHandoffCheckpoint(context: Context, sensorId: String, checkpoint: HandoffCheckpoint): Boolean =
        prefs(context).edit().apply {
            putLong(PREF_START_TIME_PREFIX + sensorId, checkpoint.startMs)
            putInt(PREF_LAST_INDEX_PREFIX + sensorId, checkpoint.nextIndex)
            if (checkpoint.state == null) remove(PREF_ALGORITHM_STATE_PREFIX + sensorId)
            else putString(PREF_ALGORITHM_STATE_PREFIX + sensorId, Base64.getEncoder().encodeToString(checkpoint.state))
            remove(PREF_PENDING_HANDOFF_PREFIX + sensorId)
        }.commit()

    fun loadLastIndex(context: Context, sensorId: String): Int =
        prefs(context).getInt(PREF_LAST_INDEX_PREFIX + sensorId, 0)

    fun saveLastIndex(context: Context, sensorId: String, index: Int) {
        prefs(context).edit().putInt(PREF_LAST_INDEX_PREFIX + sensorId, index.coerceAtLeast(0)).apply()
    }

    fun loadAlgorithmState(context: Context, sensorId: String): ByteArray? {
        val encoded = prefs(context).getString(PREF_ALGORITHM_STATE_PREFIX + sensorId, null) ?: return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }

    fun saveAlgorithmCheckpoint(context: Context, sensorId: String, nextIndex: Int, state: ByteArray) {
        if (state.isEmpty()) return
        prefs(context).edit().apply {
            putInt(PREF_LAST_INDEX_PREFIX + sensorId, nextIndex.coerceAtLeast(0))
            putString(PREF_ALGORITHM_STATE_PREFIX + sensorId, Base64.getEncoder().encodeToString(state))
        }.apply()
    }

    /**
     * Records a detected sensor restart in one synchronous write: cursor 0, the
     * reset algorithm state, and no start time or last reading - the state of a
     * newly added sensor. One edit, committed, because a partial or lost write is
     * the failure this guards: a cleared start time beside the old cursor and
     * algorithm restores a session in which the new one's indices sit behind the
     * old cursor and cannot prove a restart either, so every reading is dropped.
     */
    fun saveSessionRestart(context: Context, sensorId: String, state: ByteArray): Boolean =
        prefs(context).edit().apply {
            putInt(PREF_LAST_INDEX_PREFIX + sensorId, 0)
            if (state.isEmpty()) {
                remove(PREF_ALGORITHM_STATE_PREFIX + sensorId)
            } else {
                putString(PREF_ALGORITHM_STATE_PREFIX + sensorId, Base64.getEncoder().encodeToString(state))
            }
            remove(PREF_START_TIME_PREFIX + sensorId)
            remove(PREF_PENDING_HANDOFF_PREFIX + sensorId)
            remove(PREF_LAST_READING_TIME_PREFIX + sensorId)
            remove(PREF_LAST_GLUCOSE_MGDL_PREFIX + sensorId)
            remove(PREF_LAST_RAW_MGDL_PREFIX + sensorId)
            // The reset that was waiting for this restart has taken.
            remove(PREF_AUTO_RESET_NOT_BEFORE_PREFIX + sensorId)
        }.commit()

    fun clearAlgorithmState(context: Context, sensorId: String) {
        prefs(context).edit().remove(PREF_ALGORITHM_STATE_PREFIX + sensorId).apply()
    }

    fun loadAutoResetDays(context: Context, sensorId: String): Int =
        prefs(context).getInt(PREF_AUTO_RESET_DAYS_PREFIX + sensorId, 300)

    fun hasAutoResetSetting(context: Context, sensorId: String): Boolean =
        prefs(context).contains(PREF_AUTO_RESET_DAYS_PREFIX + sensorId)

    fun saveAutoResetDays(context: Context, sensorId: String, days: Int) {
        prefs(context).edit()
            .putInt(PREF_AUTO_RESET_DAYS_PREFIX + sensorId, days.coerceIn(1, 300))
            .apply()
    }

    fun loadResetPostponedUntilMs(context: Context, sensorId: String): Long =
        prefs(context).getLong(PREF_RESET_POSTPONED_UNTIL_PREFIX + sensorId, 0L)

    fun postponeReset(context: Context, sensorId: String, untilMs: Long) {
        prefs(context).edit()
            .putLong(PREF_RESET_POSTPONED_UNTIL_PREFIX + sensorId, untilMs.coerceAtLeast(0L))
            .apply()
    }

    fun loadResetReminderAtMs(context: Context, sensorId: String): Long =
        prefs(context).getLong(PREF_RESET_REMINDER_AT_PREFIX + sensorId, 0L)

    fun markResetReminderShown(context: Context, sensorId: String, nowMs: Long) {
        prefs(context).edit()
            .putLong(PREF_RESET_REMINDER_AT_PREFIX + sensorId, nowMs.coerceAtLeast(0L))
            .apply()
    }

    fun requestReset(context: Context, sensorId: String) {
        prefs(context).edit().putBoolean(PREF_RESET_REQUESTED_PREFIX + sensorId, true).apply()
    }

    fun isResetRequested(context: Context, sensorId: String): Boolean =
        prefs(context).getBoolean(PREF_RESET_REQUESTED_PREFIX + sensorId, false)

    fun loadAutoResetNotBeforeMs(context: Context, sensorId: String): Long =
        prefs(context).getLong(PREF_AUTO_RESET_NOT_BEFORE_PREFIX + sensorId, 0L)

    /**
     * The backoff after a reset went out. Kept on disk because the start date stays the
     * old session's until the sensor shows a new one: a process restart in between would
     * otherwise find a sensor past its deadline and send the reset again at once.
     * Committed, since the case it guards is a process that dies seconds later.
     */
    fun saveAutoResetNotBeforeMs(context: Context, sensorId: String, notBeforeMs: Long) {
        prefs(context).edit()
            .putLong(PREF_AUTO_RESET_NOT_BEFORE_PREFIX + sensorId, notBeforeMs.coerceAtLeast(0L))
            .commit()
    }

    fun clearResetMaintenanceState(context: Context, sensorId: String) {
        prefs(context).edit().apply {
            remove(PREF_RESET_POSTPONED_UNTIL_PREFIX + sensorId)
            remove(PREF_RESET_REMINDER_AT_PREFIX + sensorId)
            remove(PREF_RESET_REQUESTED_PREFIX + sensorId)
        }.apply()
    }

    fun loadCustomAlgorithmEnabled(context: Context, sensorId: String): Boolean =
        prefs(context).getBoolean(PREF_CUSTOM_ALGORITHM_PREFIX + sensorId, false)

    fun saveCustomAlgorithmEnabled(context: Context, sensorId: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_CUSTOM_ALGORITHM_PREFIX + sensorId, enabled).apply()
    }

    fun loadAlgorithmSelection(context: Context, sensorId: String): SibionicsAlgorithmSelection {
        val preferences = prefs(context)
        val selectionKey = PREF_ALGORITHM_SELECTION_PREFIX + sensorId
        if (preferences.contains(selectionKey)) {
            return SibionicsAlgorithmSelection.fromStorage(
                preferences.getInt(selectionKey, SibionicsAlgorithmSelection.DEFAULT.storageId),
            )
        }
        val legacyKey = PREF_CUSTOM_ALGORITHM_PREFIX + sensorId
        return if (preferences.contains(legacyKey)) {
            if (preferences.getBoolean(legacyKey, false)) {
                SibionicsAlgorithmSelection.STATE_MODEL_CALIBRATED
            } else {
                SibionicsAlgorithmSelection.STOCK_CALIBRATED
            }
        } else {
            SibionicsAlgorithmSelection.DEFAULT
        }
    }

    fun saveAlgorithmSelection(
        context: Context,
        sensorId: String,
        selection: SibionicsAlgorithmSelection,
    ) {
        prefs(context).edit()
            .putInt(PREF_ALGORITHM_SELECTION_PREFIX + sensorId, selection.storageId)
            .apply()
    }

    fun loadAlgorithmSensitivityOverride(context: Context, sensorId: String): Float? =
        prefs(context)
            .getFloat(PREF_ALGORITHM_SENSITIVITY_PREFIX + sensorId, Float.NaN)
            .takeIf(SibionicsSensitivity::isSupported)

    fun saveAlgorithmSensitivityOverride(
        context: Context,
        sensorId: String,
        sensitivity: Float?,
    ) {
        prefs(context).edit().apply {
            if (sensitivity == null) {
                remove(PREF_ALGORITHM_SENSITIVITY_PREFIX + sensorId)
            } else if (SibionicsSensitivity.isSupported(sensitivity)) {
                putFloat(PREF_ALGORITHM_SENSITIVITY_PREFIX + sensorId, sensitivity)
            }
        }.apply()
    }

    fun loadLocalRebuildFingerprint(context: Context, sensorId: String): String =
        prefs(context).getString(PREF_LOCAL_REBUILD_FINGERPRINT_PREFIX + sensorId, "").orEmpty()

    fun saveLocalRebuildFingerprint(context: Context, sensorId: String, fingerprint: String) {
        prefs(context).edit()
            .putString(PREF_LOCAL_REBUILD_FINGERPRINT_PREFIX + sensorId, fingerprint)
            .apply()
    }

    fun loadIntegratedCalibrationBaseline(
        context: Context,
        sensorId: String,
    ): IntegratedCalibrationBaseline? {
        val encoded = prefs(context).getString(
            PREF_INTEGRATED_CALIBRATION_BASELINE_PREFIX + sensorId,
            null,
        ) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(encoded))).use { input ->
                val unit = input.readInt()
                val count = input.readInt()
                require(count in 1..128)
                val values = FloatArray(count)
                val timestamps = LongArray(count)
                repeat(count) { index ->
                    timestamps[index] = input.readLong()
                    values[index] = input.readFloat()
                    require(timestamps[index] > 0L && values[index].isFinite() && values[index] > 0f)
                }
                IntegratedCalibrationBaseline(unit, values, timestamps)
            }
        }.getOrNull()
    }

    fun saveIntegratedCalibrationBaseline(
        context: Context,
        sensorId: String,
        unit: Int,
        values: FloatArray,
        timestamps: LongArray,
    ) {
        if (values.size != timestamps.size || values.isEmpty() || values.size > 128) return
        val encoded = runCatching {
            ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    output.writeInt(unit)
                    output.writeInt(values.size)
                    values.indices.forEach { index ->
                        val value = values[index]
                        val timestamp = timestamps[index]
                        require(value.isFinite() && value > 0f && timestamp > 0L)
                        output.writeLong(timestamp)
                        output.writeFloat(value)
                    }
                }
                Base64.getEncoder().encodeToString(bytes.toByteArray())
            }
        }.getOrNull() ?: return
        prefs(context).edit()
            .putString(PREF_INTEGRATED_CALIBRATION_BASELINE_PREFIX + sensorId, encoded)
            .apply()
    }

    fun loadStartTimeMs(context: Context, sensorId: String): Long =
        prefs(context).getLong(PREF_START_TIME_PREFIX + sensorId, 0L)

    fun saveStartTimeMs(context: Context, sensorId: String, startTimeMs: Long) {
        if (startTimeMs <= 0L) return
        prefs(context).edit().putLong(PREF_START_TIME_PREFIX + sensorId, startTimeMs).apply()
    }

    fun clearStartTimeMs(context: Context, sensorId: String) {
        prefs(context).edit().remove(PREF_START_TIME_PREFIX + sensorId).apply()
    }

    fun loadProtocolMode(context: Context, sensorId: String): SibionicsConstants.ProtocolMode =
        runCatching {
            SibionicsConstants.ProtocolMode.valueOf(
                prefs(context).getString(PREF_PROTOCOL_PREFIX + sensorId, null).orEmpty(),
            )
        }.getOrDefault(SibionicsConstants.ProtocolMode.UNKNOWN)

    fun saveProtocolMode(context: Context, sensorId: String, mode: SibionicsConstants.ProtocolMode) {
        prefs(context).edit().putString(PREF_PROTOCOL_PREFIX + sensorId, mode.name).apply()
    }

    /**
     * The type this sensor was set up as. The record written by setup wins over the per-sensor
     * copy, which older builds rewrote from an authentication guess; a disagreement is that damage
     * and is healed here, so a sensor that came back as the wrong type after a reconnect returns to
     * what the user chose.
     */
    fun loadVariant(context: Context, sensorId: String): SibionicsConstants.Variant {
        val record = findRecord(context, sensorId)
        val cached = retainedVariant(context, sensorId)
        val locked = SibionicsVariantLock.lockedVariant(record?.variant, cached)
        if (record != null && cached != null && cached != locked) {
            Log.w(
                SibionicsConstants.TAG,
                "healing cached variant ${cached.id} back to the recorded ${locked.id} for $sensorId",
            )
            saveVariant(context, sensorId, locked)
            if (!record.sensorId.equals(sensorId, ignoreCase = true)) {
                saveVariant(context, record.sensorId, locked)
            }
        }
        return locked
    }

    /** A disconnected sensor may retain its variant. Never default an unknown archive to EU. */
    internal fun retainedVariant(context: Context, sensorId: String): SibionicsConstants.Variant? =
        variantById(prefs(context).getString(PREF_VARIANT_PREFIX + sensorId, null))

    fun saveVariant(context: Context, sensorId: String, variant: SibionicsConstants.Variant) {
        prefs(context).edit().putString(PREF_VARIANT_PREFIX + sensorId, variant.id).apply()
    }

    private fun variantById(raw: String?): SibionicsConstants.Variant? {
        val id = raw?.takeIf { it.isNotBlank() } ?: return null
        return SibionicsConstants.Variant.entries.firstOrNull { it.id == id }
    }

    /**
     * Drop the "key group that last authenticated" hint 1.1.3 recorded. The accept response is
     * decrypted with the fixed master key and arrives whichever key was sent, so the hint could
     * pin a sensor to a key its firmware never accepts — authenticating, streaming nothing, and
     * dropping the link every 30 s. The type decides the key now. See [SibionicsVariantLock].
     */
    fun clearAuthKeyHint(context: Context, sensorId: String) {
        val prefs = prefs(context)
        val key = PREF_AUTH_KEY_HINT_PREFIX + sensorId
        if (!prefs.contains(key)) return
        Log.i(SibionicsConstants.TAG, "dropping stale auth key hint for $sensorId")
        prefs.edit().remove(key).apply()
    }

    fun loadShortCode(context: Context, sensorId: String): String =
        retainedShortCode(context, sensorId) ?: SibionicsConstants.Variant.EU.fallbackShortCode

    internal fun retainedShortCode(context: Context, sensorId: String): String? =
        prefs(context).getString(PREF_SHORT_CODE_PREFIX + sensorId, null)
            ?.takeIf { it.isNotBlank() }
            ?: findRecord(context, sensorId)?.shortCode

    internal fun loadProbeCode(context: Context, sensorId: String): String? {
        // A live callback can retain its BLE/manual alias after setup replaces
        // that record with a QR identity. Calibration belongs to the current record.
        val canonicalId = findRecord(context, sensorId)?.sensorId ?: sensorId
        return prefs(context).getString(PREF_PROBE_CODE_PREFIX + canonicalId, null)
    }

    fun saveShortCode(context: Context, sensorId: String, shortCode: String) {
        if (shortCode.isBlank()) return
        prefs(context).edit().putString(PREF_SHORT_CODE_PREFIX + sensorId, shortCode).apply()
    }

    fun saveLastReading(
        context: Context,
        sensorId: String,
        timeMs: Long,
        glucoseMgdl: Float,
        rawMgdl: Float,
    ) {
        prefs(context).edit().apply {
            putLong(PREF_LAST_READING_TIME_PREFIX + sensorId, timeMs)
            putFloat(PREF_LAST_GLUCOSE_MGDL_PREFIX + sensorId, glucoseMgdl)
            putFloat(PREF_LAST_RAW_MGDL_PREFIX + sensorId, rawMgdl)
        }.apply()
    }

    fun loadLastReading(context: Context, sensorId: String): Triple<Long, Float, Float> =
        Triple(
            prefs(context).getLong(PREF_LAST_READING_TIME_PREFIX + sensorId, 0L),
            prefs(context).getFloat(PREF_LAST_GLUCOSE_MGDL_PREFIX + sensorId, Float.NaN),
            prefs(context).getFloat(PREF_LAST_RAW_MGDL_PREFIX + sensorId, Float.NaN),
        )

    fun createRestoredCallback(context: Context, sensorId: String, dataptr: Long): SuperGattCallback? {
        val record = findRecord(context, sensorId) ?: return null
        if (record.variant.usesGs1ProProtocol) {
            return SibionicsGs1ProBleManager(record.sensorId, dataptr)
                .also { it.restoreFromPersistence(context) }
        }
        if (record.variant.usesGs3Protocol) {
            return SibionicsGs3BleManager(record.sensorId, dataptr).also { it.restoreFromPersistence(context) }
        }
        return SibionicsBleManager(record.sensorId, dataptr).also { it.restoreFromPersistence(context) }
    }

    /** Persistent binding identity for GS1 Pro (generated once per sensor, then reused). */
    fun loadGs1ProUserId(context: Context, sensorId: String): String? =
        prefs(context).getString(PREF_GS1PRO_USER_ID_PREFIX + sensorId, null)
            ?.takeIf { it.isNotBlank() }

    fun saveGs1ProUserId(context: Context, sensorId: String, userId: String) {
        if (userId.isBlank()) return
        prefs(context).edit().putString(PREF_GS1PRO_USER_ID_PREFIX + sensorId, userId).apply()
    }

    /** Sensitivity token from the GS1 Pro UDI (240) field, persisted at setup. */
    fun loadGs1ProSensCode(context: Context, sensorId: String): String? =
        prefs(context).getString(PREF_GS1PRO_SENS_PREFIX + sensorId, null)
            ?.takeIf { it.isNotBlank() }

    fun saveGs1ProSensCode(context: Context, sensorId: String, sensCode: String) {
        if (sensCode.isBlank()) return
        prefs(context).edit().putString(PREF_GS1PRO_SENS_PREFIX + sensorId, sensCode).apply()
    }

    /** (21) serial from the scanned GS1 Pro label, for connected-device verification. */
    fun loadGs1ProSerial(context: Context, sensorId: String): String? =
        prefs(context).getString(PREF_GS1PRO_SERIAL_PREFIX + sensorId, null)
            ?.takeIf { it.isNotBlank() }

    fun saveGs1ProSerial(context: Context, sensorId: String, serial: String) {
        if (serial.isBlank()) return
        prefs(context).edit().putString(PREF_GS1PRO_SERIAL_PREFIX + sensorId, serial).apply()
    }

    /**
     * Authoritative activation anchor (unix seconds) from the sensor clock
     * or activation ACK only. Estimated anchors are never persisted here:
     * an estimate written at first connection would permanently override
     * the sensor's own timestamp once it becomes available.
     */
    fun loadGs1ProAnchorSec(context: Context, sensorId: String): Long =
        prefs(context).getLong(PREF_GS1PRO_ANCHOR_SEC_PREFIX + sensorId, 0L)

    fun saveGs1ProAnchorSec(context: Context, sensorId: String, anchorSec: Long) {
        if (anchorSec <= 0L) return
        prefs(context).edit().putLong(PREF_GS1PRO_ANCHOR_SEC_PREFIX + sensorId, anchorSec).apply()
    }


    /**
     * Contiguous stored watermark: every index <= watermark is stored.
     * (The shared last-index pref is a max-stored index and must not be
     * used as a backfill cursor — a live jump would strand older gaps.)
     */
    /**
     * Durable reconstruction progress, written in ONE prefs transaction so
     * watermark, floor anchor and pending revisions can never diverge
     * across process death: [watermark] decided indexes, [anchor] the
     * floor anchor at that watermark, [pendingRevisions] corrections
     * emitted but not yet confirmed stored (index -> (auto, raw) mg/dL).
     */
    data class Gs1ProProgress(
        val watermark: Int,
        val anchor: Pair<Int, Int>?,
        val pendingRevisions: Map<Int, Pair<Float?, Float?>>,
    )

    fun loadGs1ProProgress(context: Context, sensorId: String): Gs1ProProgress {
        val prefs = prefs(context)
        val watermark = prefs.getInt(PREF_GS1PRO_WATERMARK_PREFIX + sensorId, 0).coerceAtLeast(0)
        val anchorIndex = prefs.getInt(PREF_GS1PRO_ANCHOR_INDEX_PREFIX + sensorId, -1)
        val anchorDelta = prefs.getInt(PREF_GS1PRO_DELTA10_PREFIX + sensorId, Int.MIN_VALUE)
        val anchor = if (anchorIndex >= 0 && anchorDelta != Int.MIN_VALUE) {
            anchorIndex to anchorDelta
        } else {
            null
        }
        val pending = mutableMapOf<Int, Pair<Float?, Float?>>()
        prefs.getString(PREF_GS1PRO_PENDING_PREFIX + sensorId, null)?.let { encoded ->
            for (entry in encoded.split(';')) {
                if (entry.isEmpty()) continue
                val parts = entry.split(',')
                if (parts.size != 3) continue
                val index = parts[0].toIntOrNull() ?: continue
                fun lane(token: String): Float? =
                    if (token == "n") null else token.toFloatOrNull()?.let { it / 1000f }
                pending[index] = lane(parts[1]) to lane(parts[2])
            }
        }
        return Gs1ProProgress(watermark, anchor, pending)
    }

    fun saveGs1ProProgress(context: Context, sensorId: String, progress: Gs1ProProgress) {
        fun enc(v: Float?): String =
            if (v == null || !v.isFinite()) "n" else kotlin.math.round(v * 1000f).toString()
        val pending = progress.pendingRevisions.entries
            .sortedBy { it.key }
            .joinToString(";") { (index, pair) -> "$index,${enc(pair.first)},${enc(pair.second)}" }
        prefs(context).edit().apply {
            putInt(PREF_GS1PRO_WATERMARK_PREFIX + sensorId, progress.watermark.coerceAtLeast(0))
            putInt(
                PREF_GS1PRO_ANCHOR_INDEX_PREFIX + sensorId,
                progress.anchor?.first ?: -1,
            )
            putInt(
                PREF_GS1PRO_DELTA10_PREFIX + sensorId,
                progress.anchor?.second ?: Int.MIN_VALUE,
            )
            putString(PREF_GS1PRO_PENDING_PREFIX + sensorId, pending)
        }.apply()
    }

    data class Gs1ProLatestReading(
        val timeMs: Long,
        val autoMgdl: Float,
        val rawMgdl: Float,
        val autoIndex: Int,
        val rawIndex: Int,
    )

    fun saveGs1ProLatestReading(context: Context, sensorId: String, reading: Gs1ProLatestReading) {
        prefs(context).edit().apply {
            putLong(PREF_GS1PRO_LATEST_TIME_PREFIX + sensorId, reading.timeMs)
            putFloat(PREF_GS1PRO_LATEST_AUTO_PREFIX + sensorId, reading.autoMgdl)
            putFloat(PREF_GS1PRO_LATEST_RAW_PREFIX + sensorId, reading.rawMgdl)
            putInt(PREF_GS1PRO_LATEST_AUTO_INDEX_PREFIX + sensorId, reading.autoIndex)
            putInt(PREF_GS1PRO_LATEST_RAW_INDEX_PREFIX + sensorId, reading.rawIndex)
        }.apply()
    }

    fun loadGs1ProLatestReading(context: Context, sensorId: String): Gs1ProLatestReading =
        Gs1ProLatestReading(
            timeMs = prefs(context).getLong(PREF_GS1PRO_LATEST_TIME_PREFIX + sensorId, 0L),
            autoMgdl = prefs(context).getFloat(PREF_GS1PRO_LATEST_AUTO_PREFIX + sensorId, Float.NaN),
            rawMgdl = prefs(context).getFloat(PREF_GS1PRO_LATEST_RAW_PREFIX + sensorId, Float.NaN),
            autoIndex = prefs(context).getInt(PREF_GS1PRO_LATEST_AUTO_INDEX_PREFIX + sensorId, -1),
            rawIndex = prefs(context).getInt(PREF_GS1PRO_LATEST_RAW_INDEX_PREFIX + sensorId, -1),
        )

    /**
     * Whether a 0x2A25 serial read may be the scanned sensor. Absence on either
     * side is not a mismatch (Bluetooth-bound records have no label serial);
     * present-but-different on both sides is.
     */
    /** A hand-typed (21) serial: 10-20 alphanumerics with both letters and digits. */
    internal fun isGs1ProManualSerial(normalized: String): Boolean =
        normalized.length in 10..20 &&
            normalized.any { it.isDigit() } && normalized.any { it.isLetter() }

    internal fun gs1ProSerialMatches(expected: String?, read: String?): Boolean {
        val e = expected?.let { SibionicsConstants.normalizeBleName(it) }.orEmpty()
        val r = read?.let { SibionicsConstants.normalizeBleName(it) }.orEmpty()
        return e.isEmpty() || r.isEmpty() || e.equals(r, ignoreCase = true)
    }

    /** The GS3 protocol identity (from 0x2A25 or the advertisement), as AA:BB:CC:DD:EE:FF. */
    internal fun loadGs3IdentityMac(context: Context, sensorId: String): String? =
        prefs(context).getString(PREF_GS3_IDENTITY_MAC_PREFIX + sensorId, null)

    internal fun saveGs3IdentityMac(context: Context, sensorId: String, mac: String) {
        prefs(context).edit().putString(PREF_GS3_IDENTITY_MAC_PREFIX + sensorId, mac).apply()
    }

    internal fun loadGs3LastLiveIndex(context: Context, sensorId: String): Int =
        prefs(context).getInt(PREF_GS3_LAST_LIVE_INDEX_PREFIX + sensorId, -1)

    internal fun loadGs3AnchorMinIndex(context: Context, sensorId: String): Int =
        prefs(context).getInt(PREF_GS3_ANCHOR_MIN_INDEX_PREFIX + sensorId, 0).coerceAtLeast(0)

    internal fun loadGs3PreviousStartTimeMs(context: Context, sensorId: String): Long =
        prefs(context).getLong(PREF_GS3_PREV_START_TIME_PREFIX + sensorId, 0L).coerceAtLeast(0L)

    internal fun loadGs3Boundaries(context: Context, sensorId: String): List<Gs3ClockBoundary> =
        prefs(context).getString(PREF_GS3_BOUNDARIES_PREFIX + sensorId, null)
            ?.split(',')?.mapNotNull { entry ->
                val index = entry.substringBefore(':').toIntOrNull() ?: return@mapNotNull null
                val anchor = entry.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
                Gs3ClockBoundary(index, anchor)
            }.orEmpty()

    internal fun saveGs3Anchor(
        context: Context,
        sensorId: String,
        startTimeMs: Long,
        anchorMinIndex: Int,
        previousStartTimeMs: Long = 0L,
        boundaries: List<Gs3ClockBoundary> = emptyList(),
    ): Boolean = prefs(context).edit().apply {
        if (boundaries.isNotEmpty()) {
            putString(PREF_GS3_BOUNDARIES_PREFIX + sensorId, boundaries.joinToString(",") { "${it.minIndex}:${it.anchorMs}" })
        }
        if (startTimeMs > 0L) putLong(PREF_START_TIME_PREFIX + sensorId, startTimeMs)
        if (anchorMinIndex > 0) putInt(PREF_GS3_ANCHOR_MIN_INDEX_PREFIX + sensorId, anchorMinIndex)
        if (previousStartTimeMs > 0L) putLong(PREF_GS3_PREV_START_TIME_PREFIX + sensorId, previousStartTimeMs)
    }.commit()

    internal fun saveGs3Page(
        context: Context,
        sensorId: String,
        cursor: Int,
        startTimeMs: Long,
        live: SibionicsGs3Reading?,
        anchorMinIndex: Int = 0,
        previousStartTimeMs: Long = 0L,
        boundaries: List<Gs3ClockBoundary> = emptyList(),
    ): Boolean = prefs(context).edit().apply {
        if (boundaries.isNotEmpty()) {
            putString(PREF_GS3_BOUNDARIES_PREFIX + sensorId, boundaries.joinToString(",") { "${it.minIndex}:${it.anchorMs}" })
        }
        putInt(PREF_LAST_INDEX_PREFIX + sensorId, cursor)
        if (startTimeMs > 0L) putLong(PREF_START_TIME_PREFIX + sensorId, startTimeMs)
        if (anchorMinIndex > 0) putInt(PREF_GS3_ANCHOR_MIN_INDEX_PREFIX + sensorId, anchorMinIndex)
        if (previousStartTimeMs > 0L) putLong(PREF_GS3_PREV_START_TIME_PREFIX + sensorId, previousStartTimeMs)
        if (live != null) {
            putInt(PREF_GS3_LAST_LIVE_INDEX_PREFIX + sensorId, live.index)
            putLong(PREF_LAST_READING_TIME_PREFIX + sensorId, live.sampleMs)
            putFloat(PREF_LAST_GLUCOSE_MGDL_PREFIX + sensorId, live.storedAutoMgdl)
            putFloat(PREF_LAST_RAW_MGDL_PREFIX + sensorId, live.storedRawMgdl)
        }
    }.commit()

    private fun writeRecords(context: Context, records: List<SensorRecord>) {
        val set = records.map { encodeRecord(it) }.toSet()
        prefs(context).edit().putStringSet(PREF_SENSORS, set).apply()
    }

    private fun encodeRecord(r: SensorRecord): String =
        listOf(
            r.sensorId,
            r.address,
            r.displayName.replace('|', ' '),
            r.variant.id,
            r.shortCode,
            r.bleName,
            r.legacyNativeName.replace('|', ' '),
        ).joinToString("|")

    private fun parseRecord(line: String): SensorRecord? {
        val parts = line.split('|')
        if (parts.size < 5) return null
        val id = SibionicsConstants.canonicalSensorId(parts[0]).takeIf { it.isNotBlank() } ?: return null
        return SensorRecord(
            sensorId = id,
            address = SibionicsConstants.normalizeBleAddress(parts[1]).orEmpty(),
            displayName = parts[2].ifBlank { SibionicsConstants.stripManagedPrefix(id) },
            variant = SibionicsConstants.Variant.fromId(parts[3]),
            shortCode = parts[4].ifBlank { SibionicsConstants.Variant.fromId(parts[3]).fallbackShortCode },
            bleName = parts.getOrNull(5).orEmpty(),
            legacyNativeName = parts.getOrNull(6).orEmpty(),
        )
    }

    private fun deriveDisplayName(source: String, variant: SibionicsConstants.Variant): String {
        val normalized = SibionicsConstants.normalizeBleName(source)
        if (normalized.isBlank()) return variant.displayLabel
        if (normalized.length <= 18) return normalized
        val magic = "0697283164"
        val magicPos = normalized.indexOf(magic)
        if (magicPos >= 0 && normalized.length >= 17) {
            return normalized.takeLast(17).dropLast(1).takeLast(11).ifBlank { normalized.takeLast(11) }
        }
        return normalized.takeLast(16)
    }

    private fun usableDisplayName(raw: String?): String? {
        val normalized = SibionicsConstants.normalizeBleName(raw)
        if (normalized.isBlank()) return null
        if (deriveNativeQrName(raw) != null) return null
        return normalized.takeIf { it.length <= 18 }
    }

    internal fun deriveBleName(source: String?): String? {
        val compact = SibionicsConstants.normalizeBleName(source)
        if (compact.length in 8..16) return compact
        val ai10 = findBatchAi10(compact)
        if (ai10 < 0) return null
        val start = ai10 + 2
        val nextAi21 = compact.indexOf("21", startIndex = start + 8)
        val end = when {
            nextAi21 > start -> nextAi21
            compact.length - start in 8..16 -> compact.length
            else -> -1
        }
        if (end <= start) return null
        val candidate = compact.substring(start, end)
        return candidate.takeIf { it.length in 8..16 }
    }

    private fun findBatchAi10(compact: String): Int {
        val magic = "0697283164"
        val searchStart = compact.indexOf(magic)
            .takeIf { it >= 0 }
            ?.let { it + magic.length }
            ?: 0
        var pos = compact.indexOf("10", startIndex = searchStart)
        while (pos >= 0) {
            val valueStart = pos + 2
            val nextAi21 = compact.indexOf("21", startIndex = valueStart + 8)
            if (nextAi21 > valueStart && nextAi21 - valueStart in 8..16) return pos
            val tailLength = compact.length - valueStart
            if (tailLength in 8..16) return pos
            pos = compact.indexOf("10", startIndex = pos + 1)
        }
        return -1
    }

    private fun deriveNativeQrName(
        source: String?,
        useStructuredV120Serial: Boolean = false,
    ): String? {
        val payload = cleanQrPayload(source)
        val magic = "0697283164"
        if (!payload.contains(magic) || payload.length < 50) return null

        // V120 AI (21) values beginning with P contain the calibration-bearing
        // serial consumed by the validated local decoder. Some labels use an XPT
        // probe identifier as the entire AI (21) value instead. Keep its native
        // identity window; its calibration is decoded separately from the full
        // probe code, without substituting a different sensor identity.
        if (useStructuredV120Serial) {
            deriveGs1V120CalibrationSerial(payload)?.let { serial ->
                // The legacy/native visible identity excludes the serial check
                // character: its 16-byte end window consists of the final AI digit
                // followed by the first 15 serial characters.
                return "1" + serial.dropLast(1)
            }
        }

        return if (payload.length < 65) {
            val endLen = payload.length - 49
            val startLen = 16 - endLen
            if (endLen <= 0 || startLen < 0 || payload.length < 49 + endLen || payload.length < 22 + startLen) {
                null
            } else {
                (payload.substring(22, 22 + startLen) + payload.substring(49, 49 + endLen))
                    .takeIf { it.length == 16 }
            }
        } else {
            val start = payload.length - 17
            payload.substring(start, start + 16).takeIf { it.length == 16 }
        }?.let { SibionicsConstants.normalizeBleName(it) }
    }

    private fun deriveGs1V120CalibrationSerial(payload: String): String? {
        val magicPos = payload.indexOf(SIBIONICS_GTIN_PREFIX)
        if (magicPos < 0) return null

        val explicitAi21 = payload.indexOf("\u001D21", startIndex = magicPos + 10)
        val valueStart = if (explicitAi21 >= 0) {
            explicitAi21 + 3
        } else {
            // Some scanners omit FNC1/group separators. In that representation,
            // locate AI (21) only after the validated variable-length AI (10)
            // batch field rather than matching an arbitrary "21" in the dates.
            val ai10 = findBatchAi10(payload)
            if (ai10 < 0) return null
            val batchStart = ai10 + 2
            val ai21 = payload.indexOf("21", startIndex = batchStart + 8)
            if (ai21 < 0 || ai21 - batchStart !in 8..16) return null
            ai21 + 2
        }

        // Only the established P-format V120 serial has a validated sensitivity
        // token. XPT is a different AI (21) identifier form, not a P serial with
        // a shifted prefix, so never manufacture calibration data from it.
        if (payload.length - valueStart < 16) return null
        return payload.substring(valueStart, valueStart + 16)
            .takeIf { serial ->
                serial.startsWith('P') && serial.all(Char::isLetterOrDigit)
            }
    }

    private fun cleanQrPayload(source: String?): String =
        source.orEmpty()
            .trim()
            .uppercase(java.util.Locale.US)
            .removePrefix("]D2")
            .replace("^]", "\u001D")
            .filter { it.isLetterOrDigit() || it == '\u001D' }

}

object SibionicsManagedSensorIdentityAdapter : tk.glucodata.drivers.ManagedSensorIdentityAdapter {
    override val uiFamily = tk.glucodata.drivers.ManagedSensorUiFamily.SIBIONICS

    private fun hasExplicitPrefix(sensorId: String?): Boolean =
        sensorId?.trim()?.startsWith(SibionicsConstants.MANAGED_PREFIX, ignoreCase = true) == true

    override fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean {
        val callbackRecord = SibionicsRegistry.findRecord(Applic.app, callbackId)
        val sensorRecord = SibionicsRegistry.findRecord(Applic.app, sensorId)
        if (callbackRecord != null || sensorRecord != null) {
            val record = callbackRecord ?: sensorRecord ?: return false
            return record.matchesId(callbackId) && record.matchesId(sensorId)
        }
        // Never let the Sibionics suffix rules claim two unrelated vendor ids. Without a
        // persisted record, only ids that are already explicitly namespaced are ours.
        return hasExplicitPrefix(callbackId) && hasExplicitPrefix(sensorId) &&
            SibionicsConstants.matchesId(callbackId, sensorId)
    }

    override fun resolveCanonicalSensorId(sensorId: String?): String? {
        val raw = sensorId?.trim().takeIf { !it.isNullOrBlank() } ?: return null
        SibionicsRegistry.findRecord(Applic.app, raw)?.sensorId?.let { return it }
        return if (hasExplicitPrefix(raw)) {
            SibionicsConstants.canonicalSensorId(raw).takeIf { it.isNotBlank() }
        } else {
            null
        }
    }

    override fun resolveStableStorageSensorId(sensorId: String?): String? =
        resolveCanonicalSensorId(sensorId)

    override fun hasPersistedManagedRecord(sensorId: String?): Boolean =
        SibionicsRegistry.findRecord(Applic.app, sensorId) != null

    override fun resolveCallbackDataptr(sensorId: String?): Long? =
        SibionicsRegistry.findRecord(Applic.app, sensorId)?.let { 0L }

    override fun persistedSensorIds(context: Context): List<String> {
        SibionicsRegistry.reconcileOrphanedNativeMirrors(context)
        return SibionicsRegistry.persistedRecords(context).map { it.sensorId }
    }

    override fun createManagedCallback(context: Context, sensorId: String, dataptr: Long): SuperGattCallback? =
        SibionicsRegistry.createRestoredCallback(context, sensorId, dataptr)

    override fun removePersistedSensor(context: Context, sensorId: String?) {
        SibionicsRegistry.removeSensor(context, sensorId)
    }

    override fun resolveNativeHistorySensorNames(sensorId: String?): List<String> {
        val record = SibionicsRegistry.findRecord(Applic.app, sensorId)
        val out = LinkedHashSet<String>()
        record?.legacyNativeName?.takeIf { it.isNotBlank() }?.let(out::add)
        val canonical = record?.sensorId
            ?: sensorId?.takeIf { hasExplicitPrefix(it) }?.let(SibionicsConstants::canonicalSensorId)
        if (!canonical.isNullOrBlank()) {
            val mirror = SibionicsConstants.nativeMirrorId(canonical)
            if (mirror.isNotBlank() && !mirror.equals(canonical, ignoreCase = true)) {
                out.add(mirror)
            }
        }
        return out.toList()
    }

    override fun isExternallyManagedBleSensor(sensorId: String?): Boolean =
        SibionicsRegistry.findRecord(Applic.app, sensorId) != null

    override fun usesNativeDirectStreamShell(sensorId: String?): Boolean =
        resolveCanonicalSensorId(sensorId)
            ?.let { SibionicsRegistry.findRecord(Applic.app, it) } != null

    override fun hasNativeSensorBacking(sensorId: String?): Boolean? {
        SibionicsRegistry.findRecord(Applic.app, sensorId) ?: return null
        return false
    }

    override fun shouldUseNativeHistorySync(sensorId: String?): Boolean? {
        SibionicsRegistry.findRecord(Applic.app, sensorId) ?: return null
        return false
    }
}
