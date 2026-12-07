package tk.glucodata

import tk.glucodata.drivers.ManagedSensorRuntime

object CurrentGlucoseSource {
    private const val DEFAULT_MAX_AGE_MS = 15 * 60 * 1000L
    private const val SECONDS_EPOCH_CUTOFF = 10_000_000_000L
    private const val MGDL_PER_MMOL = 18.0182f

    data class Snapshot(
        val timeMillis: Long,
        val valueText: String,
        val numericValue: Float,
        val rawNumericValue: Float,
        val calibratedNumericValue: Float = Float.NaN,
        val rate: Float,
        val sensorId: String?,
        val sensorGen: Int,
        val index: Int,
        val source: String
    ) {
        companion object {
            /**
             * A live reading as the display source sees it: stock lanes go in as the
             * sensor's values, to be calibrated there; a resolved value goes in as
             * [calibratedNumericValue], which is taken as final.
             */
            @JvmStatic
            fun of(
                reading: LiveReadingLanes,
                timeMillis: Long,
                valueText: String,
                rate: Float,
                sensorId: String?,
                sensorGen: Int,
                index: Int,
                source: String
            ): Snapshot = Snapshot(
                timeMillis = timeMillis,
                valueText = valueText,
                numericValue = if (reading.isResolved) reading.resolvedValue else reading.stockAuto,
                rawNumericValue = reading.stockRaw,
                calibratedNumericValue = reading.resolvedValue,
                rate = rate,
                sensorId = sensorId,
                sensorGen = sensorGen,
                index = index,
                source = source
            )
        }
    }

    @JvmStatic
    fun normalizeTimeMillis(rawTime: Long): Long {
        if (rawTime <= 0L) {
            return rawTime
        }
        return if (rawTime < SECONDS_EPOCH_CUTOFF) rawTime * 1000L else rawTime
    }

    @JvmStatic
    fun getFresh(maxAgeMillis: Long = DEFAULT_MAX_AGE_MS): Snapshot? {
        return getFresh(maxAgeMillis, null)
    }

    @JvmStatic
    fun getFresh(maxAgeMillis: Long, preferredSensorId: String?): Snapshot? {
        return getFresh(maxAgeMillis, preferredSensorId, includeEstimates = true)
    }

    @JvmStatic
    fun getFresh(
        maxAgeMillis: Long,
        preferredSensorId: String?,
        includeEstimates: Boolean,
    ): Snapshot? {
        val now = System.currentTimeMillis()
        val targetSensor = preferredSensorId ?: SensorIdentity.resolveMainSensor()
        // The last callback reading outlives its sensor, so with none left it must not pass
        // for current. A watch can show the phone's readings without a native sensor.
        if (targetSensor == null && !Applic.isWearable) return null
        val isCloneSensor = CloneSensorRegistry.isCloneSensor(targetSensor)
        return resolveForOwnership(
            isCloneSensor = isCloneSensor,
            targetSensorId = targetSensor,
            readNative = { getFromNative(now, maxAgeMillis, targetSensor) },
            readLocal = {
                getFromLocalOrNative(
                    now = now,
                    maxAgeMillis = maxAgeMillis,
                    targetSensor = targetSensor,
                    preferredSensorId = preferredSensorId,
                    includeEstimates = includeEstimates,
                )
            },
            isTakenOver = !isCloneSensor && CloneSensorRegistry.isTakenOver(targetSensor)
        )
    }

    internal fun resolveForOwnership(
        isCloneSensor: Boolean,
        targetSensorId: String?,
        readNative: () -> Snapshot?,
        readLocal: () -> Snapshot?,
        isTakenOver: Boolean = false
    ): Snapshot? {
        // Clone updates native history, not the paused local driver's current cache.
        // Bypass both local source priority and raw-lane enrichment from that driver.
        if (isCloneSensor) {
            return readNative()?.takeIf { SensorIdentity.matches(it.sensorId, targetSensorId) }
        }
        if (isTakenOver) {
            // Taking a mirrored sensor over clears its Clone flag before this phone
            // has read anything, and the mirror keeps importing into the sensor's
            // own native history. Whichever is newer is current: the local driver's
            // last value can predate the handover, and the untargeted local lookup
            // can belong to another sensor.
            val mirrored = readNative()?.takeIf { SensorIdentity.matches(it.sensorId, targetSensorId) }
            val local = readLocal()?.takeIf { SensorIdentity.matches(it.sensorId, targetSensorId) }
            return listOfNotNull(local, mirrored).maxByOrNull { it.timeMillis }
        }
        return readLocal()
    }

    private fun getFromLocalOrNative(
        now: Long,
        maxAgeMillis: Long,
        targetSensor: String?,
        preferredSensorId: String?,
        includeEstimates: Boolean = true,
    ): Snapshot? {
        // A sensor we handed to the other device leaves its driver holding the
        // last value it read. That value stopped being current at the handover,
        // so preferring it made the display alternate between the stale reading
        // and the fresh ones arriving from the device that now holds the sensor.
        val stoodDown = runCatching { SensorOwnershipRuntime.hasStoodDown(targetSensor) }
            .getOrDefault(false)
        val rawCallback = if (stoodDown) null else getFromCallback(now, maxAgeMillis)
        val callbackIsEstimate = rawCallback?.source == GlucoseReadingSource.SENSOR_ESTIMATE
        val authoritativeCallback = if (callbackIsEstimate) null else rawCallback
        val localEstimateCallback = if (includeEstimates && callbackIsEstimate) rawCallback else null
        val managed = if (stoodDown) null else getFromManaged(now, maxAgeMillis, targetSensor)
        val native = if (targetSensor == null || SensorIdentity.hasNativeSensorBacking(targetSensor)) {
            getFromNative(now, maxAgeMillis)
        } else {
            null
        }
        val authoritative = if (preferredSensorId.isNullOrBlank()) {
            when {
                managed != null -> managed
                authoritativeCallback != null &&
                    (targetSensor == null || SensorIdentity.matches(authoritativeCallback.sensorId, targetSensor)) ->
                    enrichWithManagedRaw(authoritativeCallback)
                else -> enrichWithManagedRaw(native)
            }
        } else {
            when {
                managed != null && SensorIdentity.matches(managed.sensorId, preferredSensorId) -> managed
                authoritativeCallback != null && SensorIdentity.matches(authoritativeCallback.sensorId, preferredSensorId) ->
                    enrichWithManagedRaw(authoritativeCallback)
                native != null && SensorIdentity.matches(native.sensorId, preferredSensorId) ->
                    enrichWithManagedRaw(native)
                else -> null
            }
        }
        // When a preferred sensor is not the latest global native sensor (or when a
        // local callback holds an estimate while estimates are excluded for calibration),
        // check its own native authoritative reading so authoritative precedence holds.
        val authoritativeForSensor = authoritative ?: if (!preferredSensorId.isNullOrBlank() &&
            SensorIdentity.hasNativeSensorBacking(preferredSensorId)
        ) {
            enrichWithManagedRaw(getFromNative(now, maxAgeMillis, preferredSensorId))
        } else {
            null
        }
        if (!includeEstimates) {
            return authoritativeForSensor
        }
        val expectedSensor = preferredSensorId?.takeIf { it.isNotBlank() } ?: targetSensor
        val matchingLocalEstimate = localEstimateCallback?.takeIf { candidate ->
            expectedSensor == null || SensorIdentity.matches(candidate.sensorId, expectedSensor)
        }
        val estimateSensor = if (!preferredSensorId.isNullOrBlank()) {
            preferredSensorId
        } else {
            targetSensor ?: authoritativeForSensor?.sensorId ?: matchingLocalEstimate?.sensorId
        }
        val syncedEstimate = getFromSyncedEstimate(
            now = now,
            maxAgeMillis = maxAgeMillis,
            targetSensor = estimateSensor,
            allowRoomLookup = stoodDown || (managed == null && rawCallback == null),
        )?.takeIf { candidate ->
            expectedSensor == null || SensorIdentity.matches(candidate.sensorId, expectedSensor)
        }
        val freshestEstimate = listOfNotNull(matchingLocalEstimate, syncedEstimate).maxByOrNull { it.timeMillis }
        return preferFresherEstimate(authoritativeForSensor, freshestEstimate)
    }

    /**
     * Authoritative readings always win when equal, newer, or within the
     * near-duplicate window ([WearEstimateHistoryStore.NEAR_DUPLICATE_WINDOW_MS]).
     * A synchronized estimate only supersedes when strictly fresher beyond that window.
     */
    internal fun preferFresherEstimate(
        authoritative: Snapshot?,
        estimate: Snapshot?,
    ): Snapshot? {
        if (estimate == null) return authoritative
        if (authoritative == null) return estimate
        return if (estimate.timeMillis >= authoritative.timeMillis + WearEstimateHistoryStore.NEAR_DUPLICATE_WINDOW_MS) {
            estimate
        } else {
            authoritative
        }
    }

    private fun getFromSyncedEstimate(
        now: Long,
        maxAgeMillis: Long,
        targetSensor: String?,
        allowRoomLookup: Boolean,
    ): Snapshot? {
        if (Applic.isWearable) {
            val pair = if (!targetSensor.isNullOrBlank()) {
                WearEstimateHistoryStore.getLatest(targetSensor)?.let { targetSensor to it }
            } else {
                WearEstimateHistoryStore.getLatestAny()
            } ?: return null
            val (sensorId, entry) = pair
            if (entry.timestampMs <= 0L || kotlin.math.abs(now - entry.timestampMs) > maxAgeMillis) {
                return null
            }
            if (!GlucoseValuePlausibility.isPlausibleMgdl(entry.valueMgdl)) {
                return null
            }
            val isMmol = Applic.unit == 1
            val value = if (isMmol) entry.valueMgdl / MGDL_PER_MMOL else entry.valueMgdl
            val raw = if (GlucoseValuePlausibility.isPlausibleMgdl(entry.rawValueMgdl)) {
                if (isMmol) entry.rawValueMgdl / MGDL_PER_MMOL else entry.rawValueMgdl
            } else {
                Float.NaN
            }
            return Snapshot(
                timeMillis = entry.timestampMs,
                valueText = "",
                numericValue = value,
                rawNumericValue = raw,
                calibratedNumericValue = Float.NaN,
                rate = Float.NaN,
                sensorId = sensorId,
                sensorGen = 0,
                index = 0,
                source = GlucoseReadingSource.SENSOR_ESTIMATE,
            )
        }
        if (!allowRoomLookup || targetSensor.isNullOrBlank()) {
            return null
        }
        val windowStart = (now - maxAgeMillis).coerceAtLeast(0L)
        val history = runCatching {
            HistoryRepositoryAccess.getHistoryForSensor(targetSensor, windowStart, Applic.unit == 1)
        }.getOrNull() ?: return null
        val newest = history.lastOrNull { point ->
            point.timestamp > 0L &&
                kotlin.math.abs(now - point.timestamp) <= maxAgeMillis &&
                point.value.isFinite() &&
                point.value > 0.1f
        } ?: return null
        if (newest.source != GlucoseReadingSource.SENSOR_ESTIMATE) {
            return null
        }
        val nearOrNewerAuthoritative = history.any { point ->
            point.source != GlucoseReadingSource.SENSOR_ESTIMATE &&
                point.timestamp >= newest.timestamp - WearEstimateHistoryStore.NEAR_DUPLICATE_WINDOW_MS + 1L
        }
        if (nearOrNewerAuthoritative) {
            return null
        }
        return Snapshot(
            timeMillis = newest.timestamp,
            valueText = "",
            numericValue = newest.value,
            rawNumericValue = newest.rawValue.takeIf { it.isFinite() && it > 0.1f } ?: Float.NaN,
            calibratedNumericValue = Float.NaN,
            rate = Float.NaN,
            sensorId = newest.sensorSerial ?: targetSensor,
            sensorGen = 0,
            index = 0,
            source = GlucoseReadingSource.SENSOR_ESTIMATE,
        )
    }

    @JvmStatic
    fun getFresh(): Snapshot? = getFresh(DEFAULT_MAX_AGE_MS)

    private fun getFromCallback(now: Long, maxAgeMillis: Long): Snapshot? {
        val latest = SuperGattCallback.previousglucose ?: return null
        return callbackSnapshot(
            latest = latest,
            publishedValue = SuperGattCallback.previousglucosevalue,
            reading = SuperGattCallback.previousglucosereading,
            sensorId = SuperGattCallback.previousglucosesensorid ?: Natives.lastsensorname(),
            now = now,
            maxAgeMillis = maxAgeMillis
        )
    }

    /**
     * [publishedValue] is what the callback showed the user; [reading] says what
     * it was made of. The published value is only the fallback for a reading
     * published without its lanes, because for a calibrated sensor it already
     * carries the calibration the display source would apply again.
     */
    internal fun callbackSnapshot(
        latest: notGlucose,
        publishedValue: Float,
        reading: LiveReadingLanes?,
        sensorId: String?,
        now: Long,
        maxAgeMillis: Long
    ): Snapshot? {
        if (!publishedValue.isFinite() || publishedValue < 0.1f) {
            return null
        }
        val timeMillis = normalizeTimeMillis(latest.time)
        if (kotlin.math.abs(now - timeMillis) > maxAgeMillis) {
            return null
        }
        return Snapshot.of(
            reading = reading?.takeIf { it.hasValue } ?: LiveReadingLanes.stock(publishedValue, Float.NaN),
            timeMillis = timeMillis,
            valueText = latest.value ?: "",
            rate = latest.rate,
            sensorId = sensorId,
            sensorGen = latest.sensorgen2,
            index = 0,
            source = if (reading?.isEstimate == true) GlucoseReadingSource.SENSOR_ESTIMATE else "callback"
        )
    }

    private fun getFromManaged(now: Long, maxAgeMillis: Long, preferredSensorId: String?): Snapshot? {
        val targetSensor = preferredSensorId ?: SensorIdentity.resolveMainSensor()
        val managed = ManagedSensorRuntime.resolveCurrentSnapshot(targetSensor, maxAgeMillis) ?: return null
        val timeMillis = normalizeTimeMillis(managed.timeMillis)
        if (kotlin.math.abs(now - timeMillis) > maxAgeMillis) {
            return null
        }
        return Snapshot(
            timeMillis = timeMillis,
            valueText = "",
            numericValue = managed.glucoseValue,
            rawNumericValue = managed.rawGlucoseValue,
            calibratedNumericValue = managed.calibratedGlucoseValue,
            rate = managed.rate,
            sensorId = targetSensor,
            sensorGen = managed.sensorGen,
            index = 0,
            source = "managed"
        )
    }

    private fun getFromNative(now: Long, maxAgeMillis: Long, targetSensor: String? = null): Snapshot? {
        if (targetSensor != null) {
            for (nativeName in SensorIdentity.resolveNativeHistorySensorNames(targetSensor)) {
                val snapshot = nativeSnapshot(Natives.lastglucoseForSensor(nativeName), now, maxAgeMillis)
                    ?: continue
                if (SensorIdentity.matches(snapshot.sensorId, targetSensor)) return snapshot
            }
            return null
        }
        return nativeSnapshot(Natives.lastglucose(), now, maxAgeMillis)
    }

    private fun nativeSnapshot(latest: strGlucose?, now: Long, maxAgeMillis: Long): Snapshot? {
        latest ?: return null
        val numericValue = GlucoseValueParser.parseFirst(latest.value)
            ?.takeIf { it.isFinite() && it > 0.1f }
            ?: return null
        val timeMillis = normalizeTimeMillis(latest.time)
        if (kotlin.math.abs(now - timeMillis) > maxAgeMillis) {
            return null
        }
        return Snapshot(
            timeMillis = timeMillis,
            valueText = latest.value ?: "",
            numericValue = numericValue,
            rawNumericValue = Float.NaN,
            calibratedNumericValue = Float.NaN,
            rate = latest.rate,
            sensorId = latest.sensorid,
            sensorGen = latest.sensorgen2,
            index = latest.index,
            source = "native"
        )
    }

    private fun enrichWithManagedRaw(snapshot: Snapshot?): Snapshot? {
        snapshot ?: return null
        if (snapshot.rawNumericValue.isFinite() && snapshot.rawNumericValue > 0.1f) {
            return snapshot
        }
        val managed = ManagedSensorRuntime.resolveCurrentSnapshot(snapshot.sensorId, DEFAULT_MAX_AGE_MS) ?: return snapshot
        if (!managed.rawGlucoseValue.isFinite() || managed.rawGlucoseValue <= 0.1f) {
            return snapshot
        }
        return snapshot.copy(rawNumericValue = managed.rawGlucoseValue)
    }

    @JvmStatic
    fun getFreshNotGlucose(maxAgeMillis: Long): notGlucose? {
        val snapshot = getFresh(maxAgeMillis) ?: return null
        return notGlucose(snapshot.timeMillis, snapshot.valueText, snapshot.rate, snapshot.sensorGen)
    }

    @JvmStatic
    fun getFreshNotGlucose(): notGlucose? = getFreshNotGlucose(DEFAULT_MAX_AGE_MS)
}
