package tk.glucodata

import java.util.LinkedHashSet
import java.util.concurrent.ConcurrentHashMap
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorIdentityRegistry
import tk.glucodata.drivers.ManagedSensorRuntime

object SensorIdentity {
    private const val NULL_SENTINEL = "\u0000"
    private const val UNKNOWN_SENSOR_SENTINEL = "?"
    private val nativeCanonicalCache = ConcurrentHashMap<String, String>()
    // raw id -> resolved app (canonical) sensor id. resolveAppSensorId iterates every driver's
    // identity adapter (each hitting SharedPreferences + regex), so it is far too costly to run
    // per glucose point per frame — which the calibrated-chart draw path does. The mapping only
    // changes when the sensor set / auth material changes, so memoize it and clear on those events.
    private val appSensorIdCache = ConcurrentHashMap<String, String>()
    // Same reason: asked per calibration row per chart point.
    private val calibrationOwnerCache = ConcurrentHashMap<String, String>()
    // Export-safe logical id memoization for bulk history/backup export loops.
    private val exportSafeIdCache = ConcurrentHashMap<String, String>()
    // normalized "candidate\u0000expected" -> matches() result. The same reasoning as
    // appSensorIdCache above, for the one path it did not cover: managedMatches asks
    // every driver adapter to match live, and those adapters run regexes and registry
    // lookups. matches() is called per reading per sensor, from resolveAvailableMainSensor,
    // from dowithglucose, from resolveUiSnapshot and from the notification build, so the
    // matcher itself has to be memoized, not just the canonical-id lookup underneath it.
    private val matchCache = ConcurrentHashMap<String, Boolean>()
    // Ids arrive from many sources (native short names, MACs, advertised names, aliases),
    // so bound the key space rather than assume it stays as small as the sensor count.
    private const val MATCH_CACHE_MAX_ENTRIES = 4096

    private fun normalized(sensorId: String?): String? {
        return sensorId
            ?.trim()
            ?.takeIf { isUsableSensorId(it) }
    }

    /** Reject native/UI placeholders before they can participate in sensor selection. */
    @JvmStatic
    fun isUsableSensorId(sensorId: String?): Boolean {
        val value = sensorId?.trim() ?: return false
        return value.isNotEmpty() &&
            value != UNKNOWN_SENSOR_SENTINEL &&
            value.none { it.isISOControl() }
    }

    private fun managedMatches(left: String?, right: String?): Boolean {
        val normalizedLeft = normalized(left) ?: return false
        val normalizedRight = normalized(right) ?: return false
        return ManagedSensorIdentityRegistry.all.any { adapter ->
            adapter.matchesCallbackId(normalizedLeft, normalizedRight) ||
                adapter.matchesCallbackId(normalizedRight, normalizedLeft)
        }
    }

    private fun canonicalOrRaw(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        return resolveAppSensorId(raw) ?: raw
    }

    private fun isManagedCanonicalSensorId(sensorId: String?): Boolean {
        val raw = normalized(sensorId) ?: return false
        return ManagedSensorIdentityRegistry.all.any { adapter ->
            val canonical = adapter.resolveCanonicalSensorId(raw)
            !canonical.isNullOrBlank() && canonical.equals(raw, ignoreCase = true)
        }
    }

    private fun resolveNativeBackedCanonicalSensorId(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        return nativeCanonicalCache.getOrPut(raw) {
            runCatching { Natives.resolveFullSensorName(raw) }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: NULL_SENTINEL
        }.takeIf { it != NULL_SENTINEL }
    }

    private fun nativeShortAlias(sensorId: String?): String? {
        val canonical = resolveNativeBackedCanonicalSensorId(sensorId) ?: normalized(sensorId) ?: return null
        if (isManagedCanonicalSensorId(canonical) || canonical.length <= 11) {
            return null
        }
        return canonical.takeLast(11)
    }

    @JvmStatic
    fun invalidateCaches() {
        nativeCanonicalCache.clear()
        appSensorIdCache.clear()
        calibrationOwnerCache.clear()
        exportSafeIdCache.clear()
        matchCache.clear()
        ManagedSensorRuntime.clearCaches()
    }

    @JvmStatic
    fun resolveAppSensorId(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        appSensorIdCache[raw]?.let { return it }
        val resolved = ManagedSensorIdentityRegistry.all
            .asSequence()
            .mapNotNull { it.resolveCanonicalSensorId(raw) }
            .firstOrNull { it.isNotBlank() }
            ?: raw
        appSensorIdCache[raw] = resolved
        return resolved
    }

    private fun calibrationOwnerId(sensorId: String): String = calibrationOwnerCache.getOrPut(sensorId) {
        ManagedSensorIdentityRegistry.all
            .firstNotNullOfOrNull { it.resolveCalibrationOwnerId(sensorId)?.takeIf(String::isNotBlank) }
            ?: sensorId
    }

    /**
     * Whether calibrations entered for [candidate] apply to [expected]: the same sensor, or two
     * records of one physical sensor whose driver was replaced. Wider than [matches] and meant for
     * calibrations only, since deleting or storing by it would merge records that must stay apart.
     */
    @JvmStatic
    fun sharesCalibrations(candidate: String?, expected: String?): Boolean {
        val left = normalized(candidate) ?: return false
        val right = normalized(expected) ?: return false
        if (matches(left, right)) return true
        val leftOwner = calibrationOwnerId(left)
        val rightOwner = calibrationOwnerId(right)
        if (leftOwner == left && rightOwner == right) return false
        return matches(leftOwner, rightOwner)
    }

    /**
     * Identifier safe for shared diagnostic logs. Delegates to managed identity adapters so
     * drivers whose physical serials carry credentials redact them without leaking vendor-specific
     * dependencies into shared runtime, sync, or storage layers.
     */
    @JvmStatic
    fun logSafeSensorId(sensorId: String?): String? {
        if (sensorId.isNullOrBlank()) return sensorId
        val raw = sensorId.trim()
        return ManagedSensorIdentityRegistry.all
            .asSequence()
            .mapNotNull { it.resolveLogSafeSensorId(raw) }
            .firstOrNull { it.isNotBlank() }
            ?: sensorId
    }

    /**
     * Stable, non-reversible identifier safe for external history/backup exports and cross-device
     * setting keys. Ordinary sensors return their existing identifier unchanged; credential-bearing
     * drivers map physical serials to a deterministic logical alias that still matches via
     * [sharesCalibrations] after backup restore.
     */
    @JvmStatic
    fun exportSafeSensorId(sensorId: String?): String? {
        if (sensorId.isNullOrBlank()) return sensorId
        val raw = sensorId.trim()
        return exportSafeIdCache.getOrPut(raw) {
            ManagedSensorIdentityRegistry.all
                .asSequence()
                .mapNotNull { it.resolveExportSafeSensorId(raw) }
                .firstOrNull { it.isNotBlank() }
                ?: raw
        }
    }

    fun isExportAlias(sensorId: String): Boolean =
        ManagedSensorIdentityRegistry.all.any { it.isExportAlias(sensorId) }

    /** Restore selection only when the matching managed sensor is paired on this device. */
    fun resolvePairedExportAlias(context: android.content.Context, alias: String): String? =
        ManagedSensorIdentityRegistry.persistedSensorIds(context)
            .firstOrNull { exportSafeSensorId(it).equals(alias, ignoreCase = true) }

    /**
     * One logical id for protocol/state keys.
     *
     * Managed records resolve vendor aliases, while native storage resolves its
     * short names back to the full sensor name. Running both here prevents a
     * handoff from changing identity merely because one side learned more about
     * the sensor than the other.
     */
    @JvmStatic
    fun canonicalSensorId(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        val managed = resolveAppSensorId(raw) ?: raw
        val native = resolveNativeBackedCanonicalSensorId(managed)
            ?: resolveNativeBackedCanonicalSensorId(raw)
        return native?.let { resolveAppSensorId(it) ?: it } ?: managed
    }

    @JvmStatic
    fun resolveNativeSensorName(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        return ManagedSensorIdentityRegistry.all
            .asSequence()
            .mapNotNull { it.resolveNativeSensorName(raw) }
            .firstOrNull { it.isNotBlank() }
            ?: raw
    }

    @JvmStatic
    fun resolveNativeHistorySensorNames(sensorId: String?): List<String> {
        val raw = normalized(sensorId) ?: return emptyList()
        val resolved = LinkedHashSet<String>()

        fun addCandidate(candidate: String?) {
            candidate
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(resolved::add)
        }

        addCandidate(raw)
        addCandidate(resolveAppSensorId(raw))
        addCandidate(resolveNativeSensorName(raw))
        ManagedSensorIdentityRegistry.all.forEach { adapter ->
            adapter.resolveNativeHistorySensorNames(raw).forEach(::addCandidate)
        }

        val snapshot = resolved.toList()
        snapshot.forEach { candidate ->
            addCandidate(resolveNativeBackedCanonicalSensorId(candidate))
            addCandidate(nativeShortAlias(candidate))
        }

        return resolved.toList()
    }

    @JvmStatic
    fun resolveRoomQuerySensorIds(sensorId: String?): List<String> {
        val raw = normalized(sensorId) ?: return emptyList()
        val resolved = LinkedHashSet<String>()
        fun addCandidate(candidate: String?) {
            candidate
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(resolved::add)
        }

        addCandidate(raw)
        addCandidate(resolveAppSensorId(raw))
        addCandidate(resolveNativeSensorName(raw))
        addCandidate(resolveRoomStorageSensorId(raw))
        addCandidate(exportSafeSensorId(raw))
        resolveNativeHistorySensorNames(raw).forEach(::addCandidate)
        // If queried by an export-safe logical id after backup restore, include any active
        // persisted physical sensor on this device whose export-safe id matches it.
        Applic.app?.let { context ->
            ManagedSensorIdentityRegistry.all.forEach { adapter ->
                adapter.persistedSensorIds(context).forEach { persisted ->
                    if (exportSafeSensorId(persisted).equals(raw, ignoreCase = true)) {
                        addCandidate(persisted)
                    }
                }
            }
        }
        return resolved.toList()
    }

    @JvmStatic
    fun resolveRoomStorageSensorId(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        val managed = ManagedSensorIdentityRegistry.all
            .asSequence()
            .mapNotNull { it.resolveStableStorageSensorId(raw) }
            .firstOrNull { it.isNotBlank() }
        if (!managed.isNullOrBlank()) {
            return managed
        }
        return nativeShortAlias(raw) ?: raw
    }

    @JvmStatic
    fun shouldUseNativeHistorySync(sensorId: String?): Boolean {
        val raw = normalized(sensorId) ?: return true
        // The watch has no Room at all — HistoryRepository is mobile-only — so
        // native storage is its only history, whether readings arrive over
        // WearSync2 or from a driver connected here after a handoff. Letting a
        // managed driver answer "Room owns this" left both sources empty and the
        // screen showing "No data" over a full store.
        if (Applic.isWearable) return true
        // A sensor mirrored in over Clone reaches this phone only through native
        // storage; its driver writes Room on the phone wearing it. The managed
        // families answer "Room owns this" from the serial alone (AiDEX since
        // #636), which froze a receiver's history while readings kept arriving.
        // Taking the sensor over clears the Clone flag, so the driver rules again.
        if (CloneSensorRegistry.isCloneSensor(raw)) return true
        managedDriverHistorySync(raw)?.let { return it }
        // Native current exposes a short name. Recover its full identity before
        // asking adapters such as API/NSF, which recognize their prefixed ids.
        val canonical = canonicalSensorId(raw) ?: raw
        if (!canonical.equals(raw, ignoreCase = true)) {
            managedDriverHistorySync(canonical)?.let { return it }
        }
        return ManagedSensorIdentityRegistry.shouldUseNativeHistorySync(canonical)
            ?: ManagedSensorIdentityRegistry.shouldUseNativeHistorySync(raw)
            ?: true
    }

    private fun managedDriverHistorySync(sensorId: String?): Boolean? {
        val raw = normalized(sensorId) ?: return null
        return runCatching {
            SensorBluetooth.mygatts()
                .asSequence()
                .mapNotNull { it as? ManagedBluetoothSensorDriver }
                .mapNotNull { driver ->
                    val matches = runCatching { driver.matchesManagedSensorId(raw) }.getOrDefault(false)
                    if (matches) runCatching { driver.shouldUseNativeHistorySync() }.getOrNull() else null
                }
                .firstOrNull()
        }.getOrNull()
    }

    @JvmStatic
    fun hasNativeSensorBacking(sensorId: String?): Boolean {
        val raw = normalized(sensorId) ?: return true
        val canonical = canonicalOrRaw(raw) ?: raw
        return ManagedSensorIdentityRegistry.hasNativeSensorBacking(canonical)
            ?: ManagedSensorIdentityRegistry.hasNativeSensorBacking(raw)
            ?: true
    }

    /**
     * The native sensor a managed driver mirrors its readings into (Ottai, Sibionics), or null
     * for a source with no native sensor at all (Nightscout follower, cloud APIs). Those drivers
     * report no [hasNativeSensorBacking] because the app reads them from Room, but everything
     * native that follows the main sensor — the web server's sgv.json, the watch value — only
     * sees them when native `current` points at this mirror.
     */
    @JvmStatic
    @JvmOverloads
    fun nativeMirrorSensorName(
        sensorId: String?,
        nativeLookup: (String) -> String? = { Natives.resolveFullSensorName(it) },
    ): String? {
        val raw = normalized(sensorId) ?: return null
        return linkedSetOf(raw, canonicalOrRaw(raw) ?: raw, resolveNativeSensorName(raw) ?: raw)
            .firstOrNull { name -> runCatching { nativeLookup(name) }.getOrNull() != null }
    }

    @JvmStatic
    fun usesNativeDirectStreamShell(sensorId: String?): Boolean {
        val raw = normalized(sensorId) ?: return false
        val canonical = canonicalOrRaw(raw) ?: raw
        return ManagedSensorIdentityRegistry.usesNativeDirectStreamShell(canonical) ||
            ManagedSensorIdentityRegistry.usesNativeDirectStreamShell(raw)
    }

    @JvmStatic
    fun resolveMainSensor(): String? {
        return resolveAvailableMainSensor(
            selectedMain = Natives.lastsensorname(),
            preferredSensorId = null,
            activeSensors = availableSensorCandidates()
        )
    }

    /**
     * Whether any sensor or follower can still deliver readings. False after the last one
     * was removed, which is when "no new value" and the loss alarm stop meaning anything.
     */
    @JvmStatic
    fun hasMainSensor(): Boolean = !resolveMainSensor().isNullOrBlank()

    /**
     * A sensor existed and was finished, with nothing left to replace it. Unlike
     * ![hasMainSensor] this stays false on a watch that shows the phone's readings and never
     * had a native sensor of its own.
     */
    @JvmStatic
    fun mainSensorWasRemoved(): Boolean =
        !hasMainSensor() && !runCatching { Natives.lastsensorname() }.getOrNull().isNullOrBlank()

    @JvmStatic
    fun resolveLiveMainSensor(preferredSensorId: String?): String? {
        val activeSensors = availableSensorCandidates()
        if (activeSensors.isNullOrEmpty()) {
            return resolveMainSensor()
        }
        return resolveAvailableMainSensor(
            selectedMain = Natives.lastsensorname(),
            preferredSensorId = preferredSensorId,
            activeSensors = activeSensors
        ) ?: resolveMainSensor()
    }

    /**
     * True when [mainSensor] is no longer one of the native sensors, i.e. only a stale
     * Bluetooth callback still names it. A removed sensor that keeps the main role
     * silences notifications for every sensor that is actually streaming.
     */
    @JvmStatic
    fun isGhostMainSensor(mainSensor: String?): Boolean {
        if (mainSensor.isNullOrBlank()) {
            return false
        }
        val native = runCatching { Natives.activeSensors() }.getOrNull() ?: return false
        if (native.isEmpty()) {
            return false
        }
        return native.none { matches(it, mainSensor) }
    }

    /**
     * Whether [removedSensor] held the main role, for code that runs after finishing it. A
     * finished sensor no longer resolves as main, so the resolved main alone cannot say: with
     * another sensor live it names that one while native current still points at the removed
     * sensor, and with none left it is blank. Either way the selection still has to move.
     */
    @JvmStatic
    fun lostMainRole(removedSensor: String?): Boolean = lostMainRole(
        resolveMainSensor(),
        removedSensor,
        runCatching { Natives.currentsensorname() }.getOrNull()
    )

    @JvmStatic
    @JvmOverloads
    fun lostMainRole(mainSensor: String?, removedSensor: String?, nativeCurrent: String? = null): Boolean {
        if (mainSensor.isNullOrBlank() || matches(mainSensor, removedSensor)) {
            return true
        }
        // A managed main can leave native current on an older sensor until its mirror exists.
        // Removing that older sensor must not take the main role from the managed one.
        val managed = ManagedCurrentSensor.get()
        if (managed != null && matches(mainSensor, managed)) {
            return false
        }
        return !nativeCurrent.isNullOrBlank() && matches(nativeCurrent, removedSensor)
    }

    /**
     * The sensor to hand the main role to after [removedSensor] left. Retained callbacks can
     * include other finished sensors; one of those would leave native consumers on stale
     * glucose. The resolver already skips them, so its answer comes first. A finished candidate
     * is still taken when it is the only one: a re-added sensor stays finished until its first
     * reading.
     */
    @JvmStatic
    @JvmOverloads
    fun pickReplacementSensor(
        candidates: List<String>,
        resolvedMain: String?,
        removedSensor: String?,
        isFinished: (String) -> Boolean = ::isFinishedSensor
    ): String? {
        if (!resolvedMain.isNullOrBlank() && !removedSensor.isNullOrBlank() &&
            !matches(resolvedMain, removedSensor)
        ) {
            candidates.firstOrNull { matches(it, resolvedMain) }?.let { return it }
        }
        return candidates.firstOrNull { !isFinished(it) } ?: candidates.firstOrNull()
    }

    private fun availableSensorCandidates(): Array<String?>? {
        val resolved = LinkedHashSet<String?>()

        runCatching {
            Natives.activeSensors()?.forEach { sensorId ->
                normalized(sensorId)?.let(resolved::add)
            }
        }

        runCatching {
            SensorBluetooth.mygatts().forEach { callback ->
                normalized(callback.SerialNumber)?.let(resolved::add)
            }
        }

        return resolved.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    /**
     * The managed slot once also held the serial of imported history, which can be another
     * phone's sensor. Only a driver's own record or a native slot makes the id a sensor here.
     */
    private fun hasSensorRecord(sensorId: String): Boolean =
        ManagedSensorIdentityRegistry.resolvePersistedFamily(sensorId) != null ||
            nativeMirrorSensorName(sensorId) != null

    private fun isFinishedSensor(sensorId: String): Boolean = runCatching {
        linkedSetOf(sensorId, resolveNativeSensorName(sensorId) ?: sensorId)
            .any(Natives::sensorFinishedById)
    }.getOrDefault(false)

    @JvmStatic
    @JvmOverloads
    fun resolveAvailableMainSensor(
        selectedMain: String?,
        preferredSensorId: String?,
        activeSensors: Array<String?>?,
        isFinished: (String) -> Boolean = ::isFinishedSensor,
        hasRecord: (String) -> Boolean = ::hasSensorRecord
    ): String? {
        val managed = canonicalOrRaw(ManagedCurrentSensor.get())
        val active = activeSensors
            ?.mapNotNull(::canonicalOrRaw)
            ?.distinct()
            .orEmpty()
        val canonicalSelected = canonicalOrRaw(selectedMain)
        val canonicalPreferred = canonicalOrRaw(preferredSensorId)

        // The selected managed sensor keeps its role while its callback lives: re-adding one
        // leaves its native mirror finished until the first reading revives it. A removed one
        // cannot stay: this match ends with whichever of the slot and the callback goes first.
        if (managed != null && active.any { matches(it, managed) }) {
            return managed
        }

        // A callback outlives native termination until sensorEnded() drops it, so being a
        // candidate does not make a finished sensor available.
        val live = active.filterNot(isFinished)

        if (live.isEmpty()) {
            // Being outside the active list does not make a sensor gone: native leaves out
            // scan-only sensors and ones silent for a day, and those stay the main sensor.
            // A finished one is gone. Native lastsensorname() falls back to the newest slot,
            // finished or not, so without this a removed sensor stays main for good.
            return listOfNotNull(managed?.takeIf(hasRecord), canonicalSelected, canonicalPreferred)
                .firstOrNull { !isFinished(it) }
        }

        if (canonicalSelected != null && live.any { matches(it, canonicalSelected) }) {
            return canonicalSelected
        }

        if (canonicalPreferred != null && live.any { matches(it, canonicalPreferred) }) {
            return canonicalPreferred
        }

        return live.firstOrNull()
    }

    @JvmStatic
    fun matches(candidate: String?, expected: String?): Boolean {
        if (expected.isNullOrBlank()) {
            return true
        }
        val normalizedCandidate = normalized(candidate) ?: return false
        val normalizedExpected = normalized(expected) ?: return false
        if (normalizedCandidate.equals(normalizedExpected, ignoreCase = true)) {
            return true
        }
        val cacheKey = normalizedCandidate + NULL_SENTINEL + normalizedExpected
        matchCache[cacheKey]?.let { return it }
        val result = matchesUncached(normalizedCandidate, normalizedExpected)
        if (matchCache.size >= MATCH_CACHE_MAX_ENTRIES) matchCache.clear()
        matchCache[cacheKey] = result
        return result
    }

    /**
     * The identity resolution behind [matches], minus the trivial-equality fast path.
     * Everything here is a registry or regex lookup whose answer only changes when
     * [invalidateCaches] is called, which every driver registry already does on a
     * sensor-set change.
     */
    private fun matchesUncached(normalizedCandidate: String, normalizedExpected: String): Boolean {
        if (managedMatches(normalizedCandidate, normalizedExpected)) {
            return true
        }
        val left = resolveAppSensorId(normalizedCandidate)
        val right = resolveAppSensorId(normalizedExpected)
        if (!left.isNullOrBlank() && !right.isNullOrBlank() &&
            left.equals(right, ignoreCase = true)
        ) {
            return true
        }
        val candidateNative = resolveNativeBackedCanonicalSensorId(normalizedCandidate)
        val expectedNative = resolveNativeBackedCanonicalSensorId(normalizedExpected)
        if (!candidateNative.isNullOrBlank() && !expectedNative.isNullOrBlank() &&
            candidateNative.equals(expectedNative, ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private fun prefersLogicalCandidate(candidate: String, existing: String): Boolean {
        val candidateResolved = resolveAppSensorId(candidate)
        val existingResolved = resolveAppSensorId(existing)
        val candidateScore = (if (!candidateResolved.isNullOrBlank() && candidateResolved.equals(candidate, ignoreCase = true)) 2 else 0) +
            candidate.length
        val existingScore = (if (!existingResolved.isNullOrBlank() && existingResolved.equals(existing, ignoreCase = true)) 2 else 0) +
            existing.length
        return candidateScore > existingScore
    }

    @JvmStatic
    fun distinctLogicalSensorIds(sensorIds: Iterable<String?>): List<String> {
        val distinct = ArrayList<String>()
        sensorIds.forEach { sensorId ->
            val normalized = canonicalOrRaw(sensorId) ?: return@forEach
            val existingIndex = distinct.indexOfFirst { matches(it, normalized) }
            if (existingIndex < 0) {
                distinct.add(normalized)
            } else if (prefersLogicalCandidate(normalized, distinct[existingIndex])) {
                distinct[existingIndex] = normalized
            }
        }
        return distinct
    }
}
