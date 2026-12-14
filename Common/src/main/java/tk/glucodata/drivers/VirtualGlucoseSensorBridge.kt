package tk.glucodata.drivers

import java.util.Locale
import tk.glucodata.Applic
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus

/**
 * Shared bridge for cloud/virtual CGM sources that do not own a BLE packet stream.
 * Values are stored in Room as mg/dL and published through the same live path as
 * managed BLE sensors, so dashboard, notification history, widgets, and alerts can
 * consume them without source-specific UI code.
 *
 * Sources that own no native sensor record ask for [mirrorToNative]. Room is what
 * the phone's own UI reads, so stopping there looks complete — but everything
 * served out of native reads the native sensor list instead, and a sensor with no
 * poll data there is skipped entirely. That is why a follower-only setup answered
 * the built-in web server's /api/v1/entries endpoints with "{}". BLE drivers that
 * already keep their own native shell must leave the flag off so exactly one
 * writer owns each sensor's window.
 */
object VirtualGlucoseSensorBridge {
    private const val TAG = "VirtualGlucose"
    private const val MMOL_TO_MGDL = 18.0182f
    private const val MIN_REASONABLE_TIMESTAMP_MS = 946_684_800_000L
    private const val MAX_FUTURE_TIMESTAMP_DRIFT_MS = 10L * 60L * 1000L
    private val mirrorLock = Any()

    private val nativeMirror = VirtualSensorNativeMirror(
        readCapacityMinutes = { serial -> Natives.getSensorStreamCapacity(serial) },
        readShellStartSeconds = { serial ->
            val sensorPtr = Natives.str2sensorptr(serial)
            if (sensorPtr == 0L) 0L else Natives.getSensorStartmsecFromSensorptr(sensorPtr) / 1000L
        },
        openShell = { serial, startSeconds, minimumRecords ->
            if (Natives.ensureSensorShellWithCapacity(serial, startSeconds, minimumRecords) == 0L) {
                // Geometry is chosen once, at creation; a shell that already
                // exists at a smaller size is still perfectly usable.
                Natives.ensureSensorShell(serial, startSeconds)
            }
        },
        rebaseShell = { serial, startSeconds -> Natives.rebaseDirectStreamWindow(serial, startSeconds) },
        writeBatch = { timestampsSec, glucose, raws, trends, serial, primaryIsResolved ->
            if (primaryIsResolved) Natives.addResolvedGlucoseStreamBatchWithRawTemp(
                timestampsSec,
                glucose,
                raws,
                FloatArray(timestampsSec.size),
                serial,
            ) else if (trends.any { it != 0 }) Natives.addGlucoseStreamBatchWithTrend(
                timestampsSec, glucose, raws, FloatArray(timestampsSec.size), trends, serial,
            ) else Natives.addGlucoseStreamBatchWithRawTemp(
                timestampsSec, glucose, raws, FloatArray(timestampsSec.size), serial,
            )
        },
    )

    /**
     * Serialised because the window's start is read, then written, then used to
     * decide which readings are in range; two poll threads interleaving there
     * would filter against a start the other had already moved.
     */
    private fun logSerial(sensorSerial: String, logLabel: String, nativeFamily: ManagedSensorUiFamily): String =
        if (nativeFamily == ManagedSensorUiFamily.FUTAN || logLabel.equals("Futan", ignoreCase = true)) {
            tk.glucodata.drivers.futan.FutanLogRedaction.redactSerial(sensorSerial)
        } else {
            tk.glucodata.drivers.futan.FutanLogRedaction.redactIfFutan(sensorSerial) ?: sensorSerial
        }

    private fun mirrorIntoNative(
        sensorSerial: String,
        readings: List<Reading>,
        logLabel: String,
        nativeFamily: ManagedSensorUiFamily,
        primaryIsResolved: Boolean = true,
    ): VirtualSensorNativeMirror.Result = synchronized(mirrorLock) {
        val loggedSerial = logSerial(sensorSerial, logLabel, nativeFamily)
        val result = runCatching { nativeMirror.mirrorCounted(sensorSerial, readings, logLabel, primaryIsResolved,
            windowMinutes = if (nativeFamily == ManagedSensorUiFamily.LIBRE3) 32 * 24 * 60 else VirtualSensorNativeMirror.WINDOW_MINUTES,
            allowRebase = nativeFamily != ManagedSensorUiFamily.LIBRE3) }
            .onFailure { Log.stack(TAG, "mirrorIntoNative($loggedSerial)", it) }
            .getOrDefault(VirtualSensorNativeMirror.Result(0, readings.size))
        // Stamp only once a shell exists: the stamp call would otherwise create one.
        // Without it the mirror is Libre 2 by elimination to anything reading the
        // native record, including the xDrip source name and a Clone recipient.
        if (result.stored > 0 && nativeFamily != ManagedSensorUiFamily.GENERIC) {
            runCatching { Natives.setSensorManagedFamily(sensorSerial, nativeFamily.nativeCode) }
                .onFailure { Log.stack(TAG, "mirrorIntoNative(setSensorManagedFamily)", it) }
        }
        result
    }

    /**
     * Native mirror only, for a driver that stores and publishes its readings itself (stock
     * lanes, Room) but owns no native shell. Without it the built-in web server's
     * /api/v1/entries, which reads native records only, never sees the sensor.
     */
    @JvmStatic
    fun mirrorToNative(
        sensorSerial: String,
        readings: List<Reading>,
        logLabel: String,
        nativeFamily: ManagedSensorUiFamily,
    ): Int = mirrorToNativeCounted(sensorSerial, readings, logLabel, nativeFamily).stored

    /**
     * [mirrorToNative] for a caller whose only copy is the native record (a watch has no Room):
     * also says whether every reading the record can hold was accepted.
     */
    internal fun mirrorToNativeCounted(
        sensorSerial: String,
        readings: List<Reading>,
        logLabel: String,
        nativeFamily: ManagedSensorUiFamily,
    ): VirtualSensorNativeMirror.Result {
        val nowMs = System.currentTimeMillis()
        val valid = readings.filter { isUsableHistoryReading(it, nowMs) }
        if (sensorSerial.isBlank() || valid.isEmpty()) return VirtualSensorNativeMirror.Result(0, 0)
        return mirrorIntoNative(sensorSerial, valid, logLabel, nativeFamily, primaryIsResolved = false)
    }

    data class Reading(
        val timestampMs: Long,
        val glucoseMgdl: Float,
        val autoMgdl: Float = Float.NaN,
        val calibratedMgdl: Float = Float.NaN,
        val rawMgdl: Float = Float.NaN,
        val rate: Float = Float.NaN,
        /** The sensor's own trend, 1 (falling quickly) to 5 (rising quickly); 0 when it gave none. */
        val trendClass: Int = 0,
    ) {
        val storageGlucoseMgdl: Float
            get() = autoMgdl.takeIf { it.isFinite() && it > 0f } ?: glucoseMgdl

        val primaryGlucoseMgdl: Float
            get() = calibratedMgdl.takeIf { it.isFinite() && it > 0f } ?: glucoseMgdl
    }

    @JvmStatic
    fun importHistory(
        sensorSerial: String,
        readings: List<Reading>,
        logLabel: String = "virtual",
        backfill: Boolean = true,
        nearDuplicateWindowMs: Long = 0L,
        mirrorToNative: Boolean = false,
        source: String = GlucoseReadingSource.SENSOR,
        nativeFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.GENERIC,
        failOnStorageError: Boolean = false,
    ): Int {
        if (sensorSerial.isBlank() || readings.isEmpty()) return 0
        val nowMs = System.currentTimeMillis()
        val validReadings = readings.filter { isUsableHistoryReading(it, nowMs) }
        val skippedInvalid = readings.size - validReadings.size
        if (skippedInvalid > 0) {
            Log.w(TAG, "Skipped $skippedInvalid invalid $logLabel history points for ${logSerial(sensorSerial, logLabel, nativeFamily)}")
        }
        if (validReadings.isEmpty()) return 0
        // Deliberately before the Room dedup below: on an app that already holds
        // this history in Room, every point is a duplicate there and nothing
        // would reach native, leaving the mirror empty forever. Native writes are
        // addressed by minute slot and idempotent, so re-offering the whole page
        // each poll is what refills a mirror that started out behind.
        if (mirrorToNative) {
            mirrorIntoNative(sensorSerial, validReadings, logLabel, nativeFamily)
        }
        val latestRoomTimestamp = if (backfill) 0L else HistorySyncAccess.getLatestTimestampForSensor(sensorSerial)
        val existingTimestamps = if (nearDuplicateWindowMs > 0L) {
            val minTimestamp = validReadings.minOf { it.timestampMs }
            val maxTimestamp = validReadings.maxOf { it.timestampMs }
            (HistorySyncAccess.getHistoryTimestampsForSensorOrNull(
                sensorSerial = sensorSerial,
                startTime = (minTimestamp - nearDuplicateWindowMs).coerceAtLeast(1L),
                endTime = maxTimestamp + nearDuplicateWindowMs,
            ) ?: if (failOnStorageError) error("History timestamp lookup failed") else LongArray(0)).sortedArray()
        } else {
            LongArray(0)
        }
        val deduped = LinkedHashMap<Long, Reading>()
        validReadings
            .asSequence()
            .filter { it.timestampMs > latestRoomTimestamp }
            .filterNot {
                existingTimestamps.isNotEmpty() &&
                    hasNearbyTimestamp(existingTimestamps, it.timestampMs, nearDuplicateWindowMs)
            }
            .forEach { deduped[it.timestampMs] = it }
        val skippedAsNearDuplicate = validReadings.size - deduped.size
        if (skippedAsNearDuplicate > 0 && nearDuplicateWindowMs > 0L) {
            Log.i(
                TAG,
                "Skipped $skippedAsNearDuplicate $logLabel history points near existing ${logSerial(sensorSerial, logLabel, nativeFamily)} readings"
            )
        }
        if (deduped.isEmpty()) return 0

        val ordered = deduped.values.sortedBy { it.timestampMs }
        val timestamps = LongArray(ordered.size)
        val values = FloatArray(ordered.size)
        val rawValues = FloatArray(ordered.size)
        ordered.forEachIndexed { index, reading ->
            timestamps[index] = reading.timestampMs
            values[index] = reading.storageGlucoseMgdl
            rawValues[index] = reading.rawMgdl.takeIf { it.isFinite() && it > 0f } ?: Float.NaN
        }
        if (!HistorySyncAccess.storeSensorHistoryBatchWithSourceBlocking(
                sensorSerial,
                timestamps,
                values,
                rawValues,
                source,
            )
        ) {
            if (failOnStorageError) error("History batch storage failed")
            return 0
        }
        tk.glucodata.ReadingPipelineTrace.roomCommitted(sensorSerial, timestamps.last(), timestamps.size)
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "Imported %d %s history points for %s",
                ordered.size,
                logLabel,
                logSerial(sensorSerial, logLabel, nativeFamily),
            ),
        )
        return ordered.size
    }

    @JvmStatic
    fun pruneFutureHistory(
        sensorSerial: String,
        logLabel: String = "virtual",
    ): Int {
        if (sensorSerial.isBlank()) return 0
        val cutoff = System.currentTimeMillis() + MAX_FUTURE_TIMESTAMP_DRIFT_MS
        val removed = HistorySyncAccess.deleteReadingsForSensorAfter(sensorSerial, cutoff)
        if (removed > 0) {
            Log.w(TAG, "Removed $removed future $logLabel history rows for $sensorSerial after $cutoff")
        }
        return removed
    }

    private fun hasNearbyTimestamp(
        sortedTimestamps: LongArray,
        timestampMs: Long,
        windowMs: Long,
    ): Boolean {
        if (sortedTimestamps.isEmpty() || windowMs <= 0L) return false
        var low = 0
        var high = sortedTimestamps.size - 1
        while (low <= high) {
            val mid = (low + high).ushr(1)
            val candidate = sortedTimestamps[mid]
            when {
                candidate < timestampMs -> low = mid + 1
                candidate > timestampMs -> high = mid - 1
                else -> return true
            }
        }
        if (low < sortedTimestamps.size && kotlin.math.abs(sortedTimestamps[low] - timestampMs) <= windowMs) {
            return true
        }
        if (low > 0 && kotlin.math.abs(sortedTimestamps[low - 1] - timestampMs) <= windowMs) {
            return true
        }
        return false
    }

    @JvmStatic
    fun publishCurrent(
        sensorSerial: String,
        reading: Reading,
        sensorGen: Int,
        logLabel: String = "virtual",
        mirrorToNative: Boolean = false,
        source: String = GlucoseReadingSource.SENSOR,
        nativeFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.GENERIC,
    ) {
        if (sensorSerial.isBlank()) return
        if (!isUsableCurrentReading(reading, System.currentTimeMillis())) {
            Log.w(TAG, "Ignored invalid $logLabel current for ${logSerial(sensorSerial, logLabel, nativeFamily)} at ${reading.timestampMs}")
            return
        }

        val rawMgdl = reading.rawMgdl.takeIf { it.isFinite() && it > 0f } ?: 0f
        val rate = reading.rate.takeIf { it.isFinite() } ?: 0f
        HistorySyncAccess.storeCurrentReadingWithSourceAsync(
            reading.timestampMs,
            reading.storageGlucoseMgdl,
            rawMgdl,
            rate,
            sensorSerial,
            source,
        )
        if (mirrorToNative) {
            mirrorIntoNative(sensorSerial, listOf(reading), logLabel, nativeFamily)
        }

        val primaryMgdl = reading.primaryGlucoseMgdl
        val glucoseDisplay = if (Applic.unit == 1) {
            primaryMgdl / MMOL_TO_MGDL
        } else {
            primaryMgdl
        }
        // Resolved: a follower publishes the upstream app's own final number
        // (its calibrated value when it sends one), not a stock lane to calibrate.
        SuperGattCallback.processExternalCurrentReading(
            sensorSerial,
            tk.glucodata.LiveReadingLanes.resolved(glucoseDisplay),
            rate,
            reading.timestampMs,
            sensorGen,
        )
        Log.d(
            TAG,
            String.format(
                Locale.US,
                "Published %s current for %s: %.1f mg/dL at %d",
                logLabel,
                logSerial(sensorSerial, logLabel, nativeFamily),
                primaryMgdl,
                reading.timestampMs,
            ),
        )
        UiRefreshBus.requestDataRefresh()
    }

    private fun isUsableCurrentReading(reading: Reading, nowMs: Long): Boolean =
        isPlausibleTimestamp(reading.timestampMs, nowMs) &&
            reading.storageGlucoseMgdl.isFinite() &&
            reading.storageGlucoseMgdl > 0f

    private fun isUsableHistoryReading(reading: Reading, nowMs: Long): Boolean =
        isPlausibleTimestamp(reading.timestampMs, nowMs) &&
            (
                (reading.storageGlucoseMgdl.isFinite() && reading.storageGlucoseMgdl > 0f) ||
                    (reading.rawMgdl.isFinite() && reading.rawMgdl > 0f)
            )

    private fun isPlausibleTimestamp(timestampMs: Long, nowMs: Long): Boolean =
        timestampMs in MIN_REASONABLE_TIMESTAMP_MS..(nowMs + MAX_FUTURE_TIMESTAMP_DRIFT_MS)
}
