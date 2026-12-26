package tk.glucodata

import android.content.Context
import android.content.SharedPreferences
import tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyBackup
import java.nio.charset.StandardCharsets
import java.util.LinkedHashSet
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.drivers.ManagedSensorIdentityRegistry
import tk.glucodata.drivers.medtrum.MedtrumPersistence
import tk.glucodata.drivers.medtrum.MedtrumRegistry
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import tk.glucodata.drivers.sibionics.SibionicsBleManager

object ManagedSensorHandoff {
    private const val LOG_ID = "ManagedSensorHandoff"
    private const val VERSION = 1
    private const val STANDBY_VERSION = 2
    private const val MAIN_PREFS = "tk.glucodata_preferences"
    private const val AIDEX_NATIVE_PREFS = "AiDexNativePrefs"
    // Redundant AiDex PAIR-key vault. Carrying it lets the receiving device (e.g. the watch)
    // stream from the sensor unbonded on the saved key, instead of pairing from scratch.
    private const val AIDEX_PAIR_KEY_PRIMARY_PREFS = "AiDexPairKeysPrimary"
    private const val AIDEX_PAIR_KEY_RECOVERY_PREFS = "AiDexPairKeysRecovery"
    private const val AIDEX_PAIR_KEY_ENTRY_PREFIX = "pairKey_v1_"
    private const val MEDTRUM_PREFS = MedtrumPersistence.PREFS_NAME
    private const val VIEW_MODE_PREFS = "managed_sensor_view_modes"
    private const val KEY_MANAGED_CURRENT = "managed_current_sensor"

    private val prefsToExport = arrayOf(
        MAIN_PREFS,
        AIDEX_NATIVE_PREFS,
        AIDEX_PAIR_KEY_PRIMARY_PREFS,
        AIDEX_PAIR_KEY_RECOVERY_PREFS,
        VIEW_MODE_PREFS,
    )
    private val aidexPairKeyPrefs = setOf(AIDEX_PAIR_KEY_PRIMARY_PREFS, AIDEX_PAIR_KEY_RECOVERY_PREFS)
    private val managedRecordSetKeys = setOf(
        "aidex_sensors",
        "anytime_sensors",
        "icanhealth_sensors",
        "mq_sensors",
        "ottai_sensors",
        // Sibionics was missing here and below, so a handoff carried nothing at
        // all about a Sibionics sensor: the watch received the takeover, had no
        // record, no auth material and no session state, and sat on "waiting to
        // connect" for good.
        "sibionics_managed_sensors",
    )
    private val managedKeyPrefixes = arrayOf(
        "aidex_",
        "anytime_",
        "icanhealth_",
        "mq_",
        "ottai_",
        "sibionics_",
        "api_glucose_source_",
        "nightscout_follower_",
        "view_mode_",
    )

    @JvmStatic
    fun createOutgoingPayload(context: Context? = Applic.app): ByteArray =
        createOutgoingPayload(context, refresh = false)

    /**
     * @param refresh the receiver already had this sensor's setup and is only
     *   being brought up to date; it skips the full-history request a real
     *   handover needs. Older receivers ignore the key and behave as before.
     */
    fun createOutgoingPayload(context: Context?, refresh: Boolean): ByteArray {
        return createScopedPayload(context, SensorIdentity.resolveMainSensor(), refresh, standby = false)
    }

    /** Capture the selected lane once before asynchronous transfer/route delivery. */
    fun forSelectedSensor(context: Context, target: String, refresh: Boolean = false): ByteArray =
        createScopedPayload(context, target, refresh, standby = false)

    /** Standby setup must not replace the watch's selected sensor. Version 1
     * readers reject this envelope instead of silently selecting its lane. */
    fun createStandbyPayload(context: Context, sensorId: String): ByteArray =
        createScopedPayload(context, sensorId, refresh = true, standby = true)

    private fun createScopedPayload(context: Context?, target: String?, refresh: Boolean, standby: Boolean): ByteArray {
        val ctx = context ?: Applic.app
        val candidates = collectManagedCandidates(target)
        val currentManaged = if (ctx != null && target != null) {
            ManagedSensorIdentityRegistry.persistedSensorIds(ctx).firstOrNull { SensorIdentity.matches(it, target) }
        } else null

        val root = JSONObject()
            .put("version", if (standby) STANDBY_VERSION else VERSION)
            .put("takeover", true)
            .put("managedSensorId", currentManaged ?: JSONObject.NULL)
            .put("refresh", refresh)

        val entries = JSONArray()
        if (ctx != null && candidates.isNotEmpty()) {
            prefsToExport.forEach { prefsName ->
                exportPrefs(ctx, prefsName, candidates, entries, standby)
            }
            exportMedtrumPrefs(ctx, candidates, entries)
        }
        root.put("entries", entries)
        // Libre 3 secrets are sealed with this device's Keystore, so they cannot travel as
        // preference entries; the driver exports them for the watch to seal again.
        if (ctx != null) {
            val libre3 = JSONArray()
            tk.glucodata.drivers.libre3.Libre3Persistence.sensorIds(ctx)
                .filter { id -> candidates.any { SensorIdentity.matches(it, id) } }
                .forEach { id -> tk.glucodata.drivers.libre3.Libre3Persistence.exportForWatch(ctx, id)?.let(libre3::put) }
            if (libre3.length() > 0) root.put("libre3", libre3)
        }
        // A Dexcom has no preferences to carry; its setup is the scan it came from.
        if (!standby && target != null) DexcomWatchSetup.attach(root, target)
        // Which namespaces actually travelled is otherwise invisible: a receiver that comes up
        // with no auth material looks exactly like one that was never sent any.
        run {
            val perPrefs = LinkedHashMap<String, Int>()
            for (i in 0 until entries.length()) {
                val name = entries.optJSONObject(i)?.optString("prefs").orEmpty()
                if (name.isNotEmpty()) perPrefs[name] = (perPrefs[name] ?: 0) + 1
            }
            Log.i(LOG_ID, "handoff payload: ${entries.length()} entries $perPrefs candidates=$candidates")
        }
        return root.toString().toByteArray(StandardCharsets.UTF_8)
    }

    @JvmStatic
    fun applyIncoming(context: Context? = Applic.app, data: ByteArray?): Boolean =
        applyIncomingInternal(context, data, directTarget = null)

    /** Called only on the native operations slot for an acknowledged Direct
     * request. Unlike legacy transfer, true means selected setup actually applied. */
    internal fun applyIncomingForDirect(context: Context, data: ByteArray?, target: String): Boolean =
        applyIncomingInternal(context, data, directTarget = target)

    private fun applyIncomingInternal(context: Context?, data: ByteArray?, directTarget: String?): Boolean {
        val requireCompatibleCheckpoint = directTarget != null
        val ctx = context ?: Applic.app ?: return false
        if (data == null) return false
        return runCatching {
            val root = JSONObject(String(data, StandardCharsets.UTF_8))
            val version = root.optInt("version", 0)
            val standby = version == STANDBY_VERSION
            if ((!standby && version != VERSION) || !root.optBoolean("takeover", false)) {
                return@runCatching false
            }
            // Checked here, at apply time, not only when the sender decided to
            // send: once this device reads the sensor its driver state is newer
            // than the copy in flight, and importing it would rewind the
            // sensor's cursors and replay or lose history. A payload can name
            // two sensors, the managed one and a Dexcom, and each is judged on
            // its own.
            val managedSensor = root.optString("managedSensorId", "").trim()
                .takeIf { it.isNotEmpty() && it != "null" }
            if (standby && managedSensor == null) return@runCatching false
            val dexcomSerial = if (standby) null else DexcomWatchSetup.incomingSerial(root)
            if (directTarget != null) {
                val represented = listOfNotNull(managedSensor, dexcomSerial)
                if (standby || represented.any { !SensorIdentity.matches(it, directTarget) } ||
                    !validateDirectEntries(root, directTarget, represented)
                ) return@runCatching false
                if (represented.isEmpty()) return@runCatching nativeOnlyReceiverReady(root, directTarget)
                // A proven local stream already has its setup. A connected
                // GATT without a fresh receipt isn't enough for that shortcut.
                if (SensorOwnershipRuntime.hasFreshLocalReadingProof(directTarget)) return@runCatching true
                val directEntries = root.optJSONArray("entries") ?: return@runCatching false
                val carriesManagedSetup = (0 until directEntries.length()).any {
                    directEntries.optJSONObject(it)?.optString("key") != KEY_MANAGED_CURRENT
                } || (root.optJSONArray("libre3")?.length() ?: 0) > 0
                if (managedSensor != null && !carriesManagedSetup && !DexcomWatchSetup.carriesSetup(root)) return@runCatching false
            }
            val parts = handoffToApply(managedSensor, dexcomSerial) { SensorOwnershipRuntime.readsLocally(it) }
            if (parts == null) {
                Log.i(LOG_ID, "handoff ignored: already reading ${managedSensor ?: dexcomSerial} here")
                return@runCatching false
            }
            val entries = if (parts.managed) root.optJSONArray("entries") ?: JSONArray() else JSONArray()
            val incomingMedtrumId = incomingMedtrumSensorId(entries)
            val localMedtrumId = MedtrumPersistence.getSensorId(ctx).trim().takeIf { it.isNotEmpty() }
            val applyMedtrum = incomingMedtrumId != null && shouldApplyMedtrumHandoff(
                localMedtrumId = localMedtrumId,
                incomingMedtrumId = incomingMedtrumId,
                standby = standby || directTarget != null,
                readsHere = { SensorOwnershipRuntime.readsLocally(it) },
            )
            if (directTarget != null && incomingMedtrumId != null && !applyMedtrum) return@runCatching false
            if (incomingMedtrumId != null && !applyMedtrum) {
                Log.i(LOG_ID, "handoff skipped Medtrum entries: already reading ${localMedtrumId ?: incomingMedtrumId} here")
            }
            if (applyMedtrum && localMedtrumId != null && !SensorIdentity.matches(localMedtrumId, incomingMedtrumId)) {
                // Switching to another Medtrum transmitter: drop stale archive tracking, retire any
                // running driver, and finish the previous native mirror by ID even when Bluetooth
                // is stopped and gattcallbacks is empty (matching MedtrumRegistry.addSensor).
                MedtrumPersistence.setPendingArchive(ctx, "")
                runCatching { MedtrumRegistry.retireOtherDrivers(incomingMedtrumId) }
                    .onFailure { Log.stack(LOG_ID, "retireOtherMedtrumDrivers", it) }
                runCatching { Natives.finishSensorById(localMedtrumId) }
                    .onFailure { Log.stack(LOG_ID, "finishPreviousMedtrumMirror", it) }
            }
            // Existing GS1 callbacks keep a private in-memory cursor. Transfer the
            // complete checkpoint to that callback, not just its preferences.
            val existingSibi = managedSensor?.takeIf { parts.managed }?.let { sensorId ->
                SensorBluetooth.mygatts()?.filterIsInstance<SibionicsBleManager>()
                    ?.firstOrNull { it.SerialNumber == sensorId }
            }
            val sibiSensor = existingSibi?.SerialNumber ?: managedSensor?.takeIf { parts.managed }
            val sibiKeys = sibiSensor?.let(SibionicsRegistry::handoffCheckpointKeys).orEmpty()
            val sibiFields = sibiSensor?.let { sibionicsCheckpointFields(it, entries, includeRoster = existingSibi != null) }.orEmpty()
            val deferredImports = if (requireCompatibleCheckpoint && existingSibi != null) ArrayList<JSONObject>() else null
            fun applyEntry(entry: JSONObject): Boolean {
                if (deferredImports != null) {
                    deferredImports.add(entry)
                    return true
                }
                return importEntry(ctx, entry) || !requireCompatibleCheckpoint
            }
            for (index in 0 until entries.length()) {
                val entry = entries.optJSONObject(index) ?: continue
                // Preparing a Direct lane must not select it before the
                // phone actually authorizes the route.
                if ((standby || directTarget != null) && entry.optString("key") == KEY_MANAGED_CURRENT) continue
                if (!applyMedtrum && incomingMedtrumId != null) {
                    val prefsName = entry.optString("prefs")
                    if (prefsName == MEDTRUM_PREFS) continue
                    if (prefsName == MAIN_PREFS &&
                        entry.optString("key") == KEY_MANAGED_CURRENT &&
                        SensorIdentity.matches(entry.optString("value", ""), incomingMedtrumId)
                    ) {
                        continue
                    }
                }
                if (existingSibi != null && entry.optString("prefs") == MAIN_PREFS &&
                    entry.optString("key") == SibionicsRegistry.HANDOFF_RECORDS_KEY
                ) {
                    val array = entry.optJSONArray("value") ?: continue
                    val records = (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }
                    val unrelated = records.filterNot { SibionicsRegistry.isHandoffRecordFor(existingSibi.SerialNumber, it) }
                    // Do not merge competing versions of this callback's setup record.
                    // Preserve the usual import behavior for any unrelated records.
                    if (unrelated.isNotEmpty() && !applyEntry(JSONObject(entry.toString()).put("value", JSONArray(unrelated))))
                        return@runCatching false
                    continue
                }
                if (existingSibi != null && entry.optString("prefs") == MAIN_PREFS && entry.optString("key") in sibiKeys) continue
                if (!applyEntry(entry)) return@runCatching false
            }
            sibiSensor?.let { sensorId ->
                val checkpoint = SibionicsRegistry.incomingCheckpoint(sensorId, sibiFields)
                if (existingSibi != null) {
                    val accepted = checkpoint?.let(existingSibi::stageHandoffCheckpoint)
                        ?: (!requireCompatibleCheckpoint || SibionicsRegistry.compatibleInitialHandoff(ctx, sensorId, sibiFields))
                    if (requireCompatibleCheckpoint && !accepted) return@runCatching false
                } else if (checkpoint != null) SibionicsRegistry.noteProvisionedPeerCheckpoint(sensorId, checkpoint)
            }
            // Legacy imports keep their previous best-effort behavior. For an
            // acknowledged setup, rejection must precede unrelated prefs writes.
            if (deferredImports != null && deferredImports.any { !importEntry(ctx, it) }) return@runCatching false
            if (applyMedtrum) {
                val transferredAddr = MedtrumPersistence.getLastBtAddress(ctx).takeIf { it.isNotBlank() }
                runCatching {
                    MedtrumRegistry.findDriver(incomingMedtrumId)?.let { driver ->
                        if (!driver.mActiveDeviceAddress.equals(transferredAddr, ignoreCase = true)) {
                            driver.mActiveDeviceAddress = transferredAddr
                            driver.mActiveBluetoothDevice = null
                        }
                    }
                }.onFailure { Log.stack(LOG_ID, "refreshMedtrumAddress", it) }
            }
            if (parts.managed && !importLibre3(ctx, root.optJSONArray("libre3")) && directTarget != null)
                return@runCatching false
            managedSensor
                ?.takeIf { parts.managed && !standby && directTarget == null }
                ?.takeUnless { incomingMedtrumId != null && !applyMedtrum && SensorIdentity.matches(it, incomingMedtrumId) }
                ?.let { sensorId ->
                    if (!SensorIdentity.hasNativeSensorBacking(sensorId)) {
                        ManagedCurrentSensor.set(sensorId)
                    }
                }
            run {
            val perPrefs = LinkedHashMap<String, Int>()
            for (i in 0 until entries.length()) {
                val name = entries.optJSONObject(i)?.optString("prefs").orEmpty()
                if (name.isNotEmpty()) perPrefs[name] = (perPrefs[name] ?: 0) + 1
            }
                Log.i(LOG_ID, "handoff applied: ${entries.length()} entries $perPrefs")
            }
            val dexcomSetup = parts.dexcom && DexcomWatchSetup.carriesSetup(root)
            if (dexcomSetup && directTarget != null) {
                // We are already on nativeOps: application must finish before
                // the receipt, not be queued behind it.
                if (!DexcomWatchSetup.applyOnWatch(root)) return@runCatching false
                SensorIdentity.invalidateCaches()
                requestBacklog(root, mirrorDiscarded = true)
            } else if (dexcomSetup) {
                // Builds a native record and the driver roster, like the netinfo
                // and start handlers, which run one at a time on this slot; run
                // beside them it could overlap a netinfo rebuild. The backlog is
                // asked for after it, so it lands in the record this makes.
                MessageReceiver.runNativeOp("Dexcom setup") {
                    runCatching { DexcomWatchSetup.applyOnWatch(root) }
                        .onFailure { Log.stack(LOG_ID, "Dexcom setup", it) }
                    SensorIdentity.invalidateCaches()
                    requestBacklog(root, mirrorDiscarded = true)
                }
            }
            SensorIdentity.invalidateCaches()
            if (!dexcomSetup) requestBacklog(root, mirrorDiscarded = false)
            // The record is now stored, but drivers are only built from storage at Bluetooth
            // start. Without this the receiving device holds the sensor on paper and never
            // opens a connection — no GATT attempt, no broadcast fallback — until the app is
            // restarted, and the claim times out back to the sender.
            SensorBluetooth.ensurePersistedManagedCallbacks()
            directTarget == null || (directSetupReady(ctx, directTarget) &&
                (managedSensor == null || sibionicsCheckpointReady(ctx, managedSensor, entries)))
        }.getOrElse { th ->
            Log.stack(LOG_ID, "applyIncoming", th)
            false
        }
    }

    /** Generic readiness of the exact selected record. Driver-specific
     * checkpoint validation can additionally veto this in its import path. */
    internal fun directSetupReady(context: Context, target: String): Boolean {
        val canonical = SensorIdentity.canonicalSensorId(target) ?: return false
        fun matchesExact(id: String?) = SensorIdentity.canonicalSensorId(id)?.equals(canonical, ignoreCase = true) == true
        val callback = SensorBluetooth.mygatts().any { matchesExact(it.SerialNumber) }
        val persisted = ManagedSensorIdentityRegistry.persistedSensorIds(context).any(::matchesExact) ||
            runCatching { Natives.activeSensors()?.any(::matchesExact) == true }.getOrDefault(false)
        // If a radio is already active (perhaps for another sensor), the
        // selected lane must have its callback now, not only a preference.
        return if (SensorBluetooth.blueone?.bluetoothStarted == true) callback else persisted || callback
    }

    /** Native-only legacy drivers have no exportable managed setup. A bounded
     * route attempt preserves their previous native sync path, but must never
     * be reported as an applied setup receipt. Require a concrete sender
     * callback for this exact lane, not an empty or malformed managed payload. */
    private fun nativeOnlyEnvelope(root: JSONObject, target: String): Boolean {
        val managed = root.optString("managedSensorId", "").trim()
        if ((managed.isNotEmpty() && managed != "null") || DexcomWatchSetup.incomingSerial(root) != null ||
            DexcomWatchSetup.carriesSetup(root) || root.optInt("version") != VERSION || !root.optBoolean("takeover") ||
            (root.optJSONArray("libre3")?.length() ?: 0) != 0 || !validateDirectEntries(root, target, emptyList())) return false
        val entries = root.optJSONArray("entries") ?: return false
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: return false
            if (entry.optString("prefs") != VIEW_MODE_PREFS &&
                !(entry.optString("prefs") == MAIN_PREFS && entry.optString("key") == KEY_MANAGED_CURRENT)) return false
        }
        return true
    }

    /** Native-backed families without a transferable managed record. CareSens
     * uses the native sensor identity/PIN and its own Kotlin acquisition worker,
     * not a ManagedSensorIdentityRegistry record. Require the exact existing
     * callback on both endpoints, never infer setup from a history shell. */
    private fun concreteNativeSetupCallback(target: String): Boolean {
        val canonical = SensorIdentity.canonicalSensorId(target) ?: return false
        if (CloneSensorRegistry.isCloneSensor(canonical)) return false
        return SensorBluetooth.mygatts().any { callback ->
            callback.dataptr != 0L && SensorIdentity.canonicalSensorId(callback.SerialNumber)
                ?.equals(canonical, ignoreCase = true) == true && when (callback) {
                    is Libre2GattCallback, is SiGattCallback, is AccuGattCallback, is CareSensAirGattCallback -> true
                    else -> false
                }
        }
    }

    /** New set lanes require receiver application readiness, not just sender
     * transport. Duplicate receipts revalidate the concrete callback. */
    private fun nativeOnlyReceiverReady(root: JSONObject, target: String): Boolean =
        nativeOnlyEnvelope(root, target) && concreteNativeSetupCallback(target)
    internal fun directReceiptReady(context: Context, data: ByteArray, target: String): Boolean {
        val root = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull() ?: return false
        val managed = root.optString("managedSensorId", "").trim()
        return if ((managed.isEmpty() || managed == "null") && DexcomWatchSetup.incomingSerial(root) == null)
            nativeOnlyReceiverReady(root, target)
        else directSetupReady(context, target) && (SensorOwnershipRuntime.hasFreshLocalReadingProof(target) ||
            sibionicsCheckpointReady(context, managed, root.optJSONArray("entries")))
    }

    internal fun nativeOnlyLegacyRoute(data: ByteArray, target: String): Boolean {
        val root = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull() ?: return false
        return nativeOnlyEnvelope(root, target) && concreteNativeSetupCallback(target)
    }

    private fun validateDirectEntries(root: JSONObject, target: String, represented: List<String>): Boolean {
        val candidates = collectManagedCandidates(target) + represented
        val entries = root.optJSONArray("entries") ?: return false
        val medtrumId = incomingMedtrumSensorId(entries)
        if (medtrumId != null && !SensorIdentity.matches(medtrumId, target)) return false
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: return false
            val prefsName = entry.optString("prefs")
            val key = entry.optString("key")
            if (prefsName == MEDTRUM_PREFS) {
                if (medtrumId == null || key !in MedtrumPersistence.HANDOFF_KEYS) return false
                continue
            }
            if (prefsName !in prefsToExport) return false
            val value = when (entry.optString("type")) {
                "string" -> entry.opt("value") as? String ?: return false
                "int", "long", "float" -> entry.opt("value") as? Number ?: return false
                "boolean" -> entry.opt("value") as? Boolean ?: return false
                "stringSet" -> {
                    val array = entry.optJSONArray("value") ?: return false
                    val rows = (0 until array.length()).map { array.opt(it) as? String ?: return false }.toSet()
                    if (key in managedRecordSetKeys && rows.any { row ->
                            candidates.none { SensorIdentity.matches(row.substringBefore('|'), it) }
                        }) return false
                    rows
                }
                else -> return false
            }
            if (!shouldExportKey(key, value, candidates, prefsName)) return false
        }
        val libre3 = root.optJSONArray("libre3")
        if (libre3 != null && (0 until libre3.length()).any {
            !SensorIdentity.matches(libre3.optJSONObject(it)?.optString("sensor"), target)
        }) return false
        return true
    }

    private fun sibionicsCheckpointFields(sensorId: String, entries: JSONArray, includeRoster: Boolean): Map<String, Any> {
        val keys = SibionicsRegistry.handoffCheckpointKeys(sensorId)
        val fields = HashMap<String, Any>()
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            if (entry.optString("prefs") != MAIN_PREFS) continue
            val key = entry.optString("key")
            if (includeRoster && key == SibionicsRegistry.HANDOFF_RECORDS_KEY) {
                val array = entry.optJSONArray("value") ?: continue
                fields[key] = (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }
                    .filter { SibionicsRegistry.isHandoffRecordFor(sensorId, it) }.toSet()
            } else if (key in keys) {
                when (entry.optString("type")) {
                    "int" -> fields[key] = entry.optInt("value")
                    "long" -> fields[key] = entry.optLong("value")
                    "string" -> fields[key] = entry.optString("value")
                    "float" -> fields[key] = entry.optDouble("value").toFloat()
                    "boolean" -> fields[key] = entry.optBoolean("value")
                }
            }
        }
        return fields
    }

    /** Narrow checkpoint revalidation for acknowledged setup retries. Other
     * families still use their existing generic readiness checks. */
    internal fun sibionicsCheckpointReady(context: Context, sensorId: String, entries: JSONArray?): Boolean {
        if (!sensorId.startsWith(tk.glucodata.drivers.sibionics.SibionicsConstants.MANAGED_PREFIX, ignoreCase = true)) return true
        val record = SibionicsRegistry.persistedRecords(context).singleOrNull { it.sensorId == sensorId } ?: return false
        if (record.variant.usesGs1ProProtocol || record.variant.usesGs3Protocol) return true
        return entries != null && SibionicsRegistry.handoffPreparationReady(context, sensorId,
            sibionicsCheckpointFields(sensorId, entries, includeRoster = true))
    }

    private fun importLibre3(context: Context, sensors: JSONArray?): Boolean {
        if (sensors == null) return true
        var applied = true
        for (i in 0 until sensors.length()) {
            val json = sensors.optJSONObject(i)
            val id = json?.let { runCatching { tk.glucodata.drivers.libre3.Libre3Persistence.importFromPhone(context, it) }
                .onFailure { Log.stack(LOG_ID, "Libre 3 handoff", it) }.getOrNull() }
            if (id == null) {
                applied = false
                continue
            }
            // A driver already running here picks up the new pairing; otherwise the
            // ensurePersistedManagedCallbacks() below builds one.
            tk.glucodata.drivers.libre3.Libre3Registry.findDriver(id)?.onNfcRecordUpdated()
            Log.i(LOG_ID, "Libre 3 $id received")
        }
        return applied
    }

    /**
     * @param mirrorDiscarded the Dexcom setup may have moved this device's mirrored copy of
     *   the sensor aside, which leaves nothing but what the sender serves now; it serves the
     *   full horizon again at once instead of waiting out its spacing between full serves.
     */
    private fun requestBacklog(root: JSONObject, mirrorDiscarded: Boolean) {
        // Ask the sender for its backlog now. A full-horizon serve is otherwise throttled
        // to its own schedule, so a device could take a sensor over holding only the last
        // few minutes and wait minutes for the rest — while the sender had all of it and
        // the Data Layer was idle.
        // The sender's AiDex download cursor travels with the sensor on purpose: it says
        // which offsets have already been pulled off that sensor, and the deep serve above
        // is what makes them true here. Zeroing it instead made the receiver re-fetch a
        // full history over BLE that sync had just delivered.
        // A refresh of setup this device already had needs no backlog.
        if (root.optBoolean("refresh", false)) return
        runCatching { WearSync2.requestSync(deep = true, force = mirrorDiscarded) }
            .onFailure { Log.stack(LOG_ID, "handoff deep sync request", it) }
    }

    private fun collectManagedCandidates(target: String?): Set<String> {
        val out = LinkedHashSet<String>()
        fun add(id: String?) {
            id?.trim()?.takeIf { it.isNotEmpty() }?.let { sensorId ->
                out.add(sensorId)
                out.add(SensorIdentity.resolveAppSensorId(sensorId) ?: sensorId)
                out.add(SensorIdentity.resolveNativeSensorName(sensorId) ?: sensorId)
                out.add(SensorIdentity.resolveRoomStorageSensorId(sensorId) ?: sensorId)
                SensorIdentity.resolveNativeHistorySensorNames(sensorId).forEach(out::add)
            }
        }

        add(target)
        return out
    }

    private fun exportPrefs(
        context: Context,
        prefsName: String,
        candidates: Set<String>,
        entries: JSONArray,
        standby: Boolean,
    ) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.all.forEach { (key, value) ->
            if (standby && key == KEY_MANAGED_CURRENT) return@forEach
            if (shouldExportKey(key, value, candidates, prefsName)) {
                // A roster key may contain several sessions. Only send the
                // records for the lane guarded by the receiver's ownership proof.
                val scoped = if (key in managedRecordSetKeys && value is Set<*>) {
                    value.filterIsInstance<String>().filter { recordMatchesCandidate(it, candidates) }.toSet()
                } else value
                entries.put(encodeEntry(prefsName, key, scoped))
            }
        }
    }

    /**
     * Medtrum keeps its single active transmitter in a dedicated SharedPreferences file
     * whose keys do not contain the sensor serial. Export all six transferable keys
     * together whenever the persisted transmitter matches [candidates] so the watch
     * receives serial, MAC address, auth dialect, and session identity without inheriting
     * stale values from a previously paired patch or phone-local archive markers.
     */
    private fun exportMedtrumPrefs(
        context: Context,
        candidates: Set<String>,
        entries: JSONArray,
    ) {
        val sensorId = MedtrumPersistence.getSensorId(context).trim()
        val serialNumber = MedtrumPersistence.getSerialNumber(context)
        if (sensorId.isEmpty() || serialNumber <= 0L) return
        if (candidates.none { SensorIdentity.matches(it, sensorId) }) return
        entries.put(encodeEntry(MEDTRUM_PREFS, MedtrumPersistence.KEY_SERIAL_NUMBER, serialNumber))
        entries.put(encodeEntry(MEDTRUM_PREFS, MedtrumPersistence.KEY_SENSOR_ID, sensorId))
        entries.put(encodeEntry(MEDTRUM_PREFS, MedtrumPersistence.KEY_BT_ADDRESS, MedtrumPersistence.getLastBtAddress(context)))
        entries.put(encodeEntry(MEDTRUM_PREFS, MedtrumPersistence.KEY_LEGACY_AUTH, MedtrumPersistence.isLegacyAuth(context)))
        entries.put(encodeEntry(MEDTRUM_PREFS, MedtrumPersistence.KEY_SENSOR_START_MS, MedtrumPersistence.getSensorStartMs(context)))
        entries.put(encodeEntry(MEDTRUM_PREFS, MedtrumPersistence.KEY_SESSION_KEY, MedtrumPersistence.getSessionKey(context)))
    }

    private fun incomingMedtrumSensorId(entries: JSONArray): String? {
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            if (entry.optString("prefs") != MEDTRUM_PREFS) continue
            if (entry.optString("key") == MedtrumPersistence.KEY_SENSOR_ID) {
                return entry.optString("value", "").trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun shouldExportKey(
        key: String,
        value: Any?,
        candidates: Set<String>,
        prefsName: String
    ): Boolean {
        if (prefsName == VIEW_MODE_PREFS) {
            return keyMatchesCandidate(key, candidates)
        }
        if (key == KEY_MANAGED_CURRENT) {
            val current = value as? String ?: return false
            return candidates.any { SensorIdentity.matches(it, current) }
        }
        if (key in managedRecordSetKeys) {
            @Suppress("UNCHECKED_CAST")
            val set = value as? Set<String> ?: return false
            return set.any { recordMatchesCandidate(it, candidates) }
        }
        if (prefsName in aidexPairKeyPrefs) {
            // Vault entries are keyed by canonical bare serial (pairKey_v1_<SERIAL>); match on
            // the same canonicalization so a stored "X-..." candidate still lines up.
            if (!key.startsWith(AIDEX_PAIR_KEY_ENTRY_PREFIX)) return false
            val entrySerial = key.removePrefix(AIDEX_PAIR_KEY_ENTRY_PREFIX)
            return candidates.any { candidate ->
                entrySerial.equals(
                    AiDexPairKeyBackup.canonicalBareSerial(candidate),
                    ignoreCase = true,
                )
            }
        }
        if (prefsName == AIDEX_NATIVE_PREFS) {
            return keyMatchesCandidate(key, candidates)
        }
        return managedKeyPrefixes.any { key.startsWith(it) } && keyMatchesCandidate(key, candidates)
    }

    private fun encodeEntry(prefsName: String, key: String, value: Any?): JSONObject {
        val out = JSONObject()
            .put("prefs", prefsName)
            .put("key", key)
        when (value) {
            is String -> out.put("type", "string").put("value", value)
            is Int -> out.put("type", "int").put("value", value)
            is Long -> out.put("type", "long").put("value", value)
            is Float -> out.put("type", "float").put("value", value.toDouble())
            is Boolean -> out.put("type", "boolean").put("value", value)
            is Set<*> -> {
                val array = JSONArray()
                value.filterIsInstance<String>().forEach(array::put)
                out.put("type", "stringSet").put("value", array)
            }
            else -> out.put("type", "unsupported").put("value", JSONObject.NULL)
        }
        return out
    }

    private fun importEntry(context: Context, entry: JSONObject): Boolean {
        val prefsName = entry.optString("prefs", "").takeIf { it.isNotBlank() } ?: return false
        val key = entry.optString("key", "").takeIf { it.isNotBlank() } ?: return false
        val editor = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
        when (entry.optString("type")) {
            "string" -> editor.putString(key, entry.optString("value", ""))
            "int" -> editor.putInt(key, entry.optInt("value"))
            "long" -> editor.putLong(key, entry.optLong("value"))
            "float" -> editor.putFloat(key, entry.optDouble("value").toFloat())
            "boolean" -> editor.putBoolean(key, entry.optBoolean("value"))
            "stringSet" -> mergeStringSet(context, prefsName, key, entry.optJSONArray("value"), editor)
            else -> return false
        }
        val committed = editor.commit()
        // Written straight through SharedPreferences, so the in-memory cache in
        // ManagedCurrentSensor would otherwise keep serving the pre-handoff value.
        if (prefsName == MAIN_PREFS && key == KEY_MANAGED_CURRENT) {
            ManagedCurrentSensor.invalidate()
        }
        return committed
    }

    private fun mergeStringSet(
        context: Context,
        prefsName: String,
        key: String,
        array: JSONArray?,
        editor: SharedPreferences.Editor
    ) {
        val merged = LinkedHashSet<String>()
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getStringSet(key, emptySet())
            ?.let(merged::addAll)
        if (array != null) {
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotEmpty() }?.let(merged::add)
            }
        }
        editor.putStringSet(key, merged)
    }

    /**
     * Whether a per-sensor preference key would travel with a handoff. Exposed so
     * a test can pin every managed driver's namespace: a driver missing from the
     * lists above hands over a sensor the other device cannot connect to, and
     * nothing else fails loudly enough to notice.
     */
    internal fun exportsKeyForSensor(key: String, sensorId: String): Boolean =
        shouldExportKey(key, "", setOf(sensorId), MAIN_PREFS)

    /** Whether an AiDex PAIR-key vault entry would travel with a handoff. For tests. */
    internal fun exportsPairKeyEntryForSensor(entryKey: String, sensorId: String): Boolean =
        shouldExportKey(entryKey, "", setOf(sensorId), AIDEX_PAIR_KEY_PRIMARY_PREFS)

    /** Whether a Medtrum preference key is part of the transferable handoff set. For tests. */
    internal fun exportsMedtrumKey(key: String): Boolean = key in MedtrumPersistence.HANDOFF_KEYS

    private fun keyMatchesCandidate(key: String, candidates: Set<String>): Boolean =
        candidates.any { candidate ->
            val id = candidate.trim()
            id.isNotEmpty() && (
                key.equals(id, ignoreCase = true) ||
                    key.endsWith(id, ignoreCase = true) ||
                    key.contains(id, ignoreCase = true)
                )
        }

    private fun recordMatchesCandidate(record: String, candidates: Set<String>): Boolean =
        candidates.any { candidate ->
            SensorIdentity.matches(record.substringBefore('|'), candidate) ||
                record.contains(candidate, ignoreCase = true)
        }
}

/** Which parts of an incoming handoff this device takes: the managed sensor's state, the Dexcom setup. */
internal class HandoffApply(val managed: Boolean, val dexcom: Boolean)

/**
 * What to take from a handoff naming [managedSensor] and/or [dexcomSerial]:
 * every part whose sensor this device does not already read. Null when the
 * payload names sensors and this device reads all of them; a payload naming
 * none is taken whole.
 */
internal fun handoffToApply(
    managedSensor: String?,
    dexcomSerial: String?,
    readsHere: (String) -> Boolean,
): HandoffApply? {
    val managedHere = managedSensor != null && readsHere(managedSensor)
    val dexcomHere = dexcomSerial != null && readsHere(dexcomSerial)
    val namesSensor = managedSensor != null || dexcomSerial != null
    if (namesSensor && (managedSensor == null || managedHere) && (dexcomSerial == null || dexcomHere)) {
        return null
    }
    return HandoffApply(managed = !managedHere, dexcom = !dexcomHere)
}

/**
 * Medtrum uses a single-slot preference file; never overwrite it while this device
 * is actively reading either its currently persisted Medtrum patch or the incoming one.
 */
internal fun shouldApplyMedtrumHandoff(
    localMedtrumId: String?,
    incomingMedtrumId: String?,
    readsHere: (String) -> Boolean,
    standby: Boolean = false,
): Boolean {
    // The watch has one Medtrum slot. Background provisioning is never a
    // request to retire or finish its existing transmitter, even between readings.
    if (standby && localMedtrumId != null && !SensorIdentity.matches(localMedtrumId, incomingMedtrumId)) return false
    if (localMedtrumId != null && readsHere(localMedtrumId)) return false
    if (incomingMedtrumId != null && readsHere(incomingMedtrumId)) return false
    return true
}
