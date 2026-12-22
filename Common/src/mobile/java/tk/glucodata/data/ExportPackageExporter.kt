package tk.glucodata.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.BuildConfig
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.HistorySourceProvenance
import tk.glucodata.Log
import tk.glucodata.data.calibration.CalibrationDatabase
import tk.glucodata.data.calibration.CalibrationEntity
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.journal.JournalEntryEntity
import tk.glucodata.data.journal.CloneJournalIdentity
import tk.glucodata.data.food.FoodDetailsBackup
import tk.glucodata.data.food.FoodLibrary
import tk.glucodata.data.food.FoodLibraryDatabase
import tk.glucodata.data.journal.JournalFoodEntity
import tk.glucodata.data.journal.JournalInsulinPresetEntity
import tk.glucodata.data.journal.JournalPendingDeleteEntity
import tk.glucodata.drivers.sibionics.SibionicsSourceJournalBackup
import tk.glucodata.drivers.aidex.AiDexSourceJournalBackup
import tk.glucodata.drivers.aidex.AiDexSampleJournal
import tk.glucodata.drivers.aidex.native.ble.AiDexBleManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

object ExportPackageExporter {
    internal const val SCHEMA = "tk.glucodata.export-package"
    private const val TAG = "ExportPackage"
    private const val SCHEMA_VERSION = 2
    private const val SQLITE_BIND_CHUNK = 900
    private const val EXPORT_PAGE_SIZE = 2_000
    private const val IMPORT_CHUNK = 2_000
    private const val PROGRESS_LOG_READINGS = 100_000
    private const val HISTORY_READINGS = "history.readings"
    private const val HISTORY_DELETED_READINGS = "history.deletedReadings"
    private const val HISTORY_FOOD_DETAILS = "journalFoodDetails"
    private val historyImportMutex = Mutex()

    data class ExportRequest(
        val includeSettings: Boolean,
        val includeHistory: Boolean,
        val includeCalibrations: Boolean,
        val historyDays: Long?,
        val compression: ExportCompression = ExportCompression.GZIP
    ) {
        val hasSelection: Boolean
            get() = includeSettings || includeHistory || includeCalibrations

        val isSettingsOnly: Boolean
            get() = includeSettings && !includeHistory && !includeCalibrations
    }

    data class ExportSummary(
        val settingsIncluded: Boolean,
        val historyReadings: Int,
        val journalEntries: Int,
        val journalFoods: Int,
        val insulinPresets: Int,
        val calibrations: Int
    )

    data class CachedExport(
        val file: File,
        val fileName: String,
        val mimeType: String
    )

    data class ImportSummary(
        val settingsImported: Boolean,
        val historyReadings: Int,
        val journalEntries: Int,
        val journalFoods: Int,
        val insulinPresets: Int,
        val calibrations: Int,
        val restartRequired: Boolean
    )

    data class BackupValidationSummary(
        val settingsIncluded: Boolean,
        val historyReadings: Int,
        val journalEntries: Int,
        val journalFoods: Int,
        val insulinPresets: Int,
        val calibrations: Int
    )

    enum class ImportFileType {
        SETTINGS,
        EXPORT_PACKAGE,
        OTHER
    }

    // Result of importing only the glucose/history section.
    data class HistoryOnlyImport(
        val readings: Int
    )

    private data class HistoryImportSummary(
        val readings: Int = 0,
        val journalEntries: Int = 0,
        val journalFoods: Int = 0,
        val insulinPresets: Int = 0,
        // Finger sticks restored from this package. A calibration link is
        // only trustworthy for these: a local journal id means nothing
        // across installations, so an id that merely exists locally may
        // belong to an unrelated entry.
        val restoredGlucoseEntryIds: Set<Long> = emptySet()
    )

    suspend fun exportToUri(
        context: Context,
        uri: Uri,
        request: ExportRequest
    ): Result<ExportSummary> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                require(request.hasSelection) { "No export content selected" }
                val (payload, summary) = buildPayload(appContext, request)
                val outputStream = appContext.contentResolver.openOutputStream(uri)
                    ?: error("Could not open export destination")
                ExportPackageCodec.writeJson(
                    output = outputStream,
                    payload = payload,
                    compression = request.compression
                )
                // Streamed sections are only counted once they have been written.
                summary()
            }
        }
    }

    suspend fun isExportPackage(context: Context, uri: Uri): Boolean {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                readSchema(appContext, uri) == SCHEMA
            }.getOrDefault(false)
        }
    }

    suspend fun detectImportFileType(context: Context, uri: Uri): ImportFileType {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                classifySchema(readSchema(appContext, uri))
            }.getOrDefault(ImportFileType.OTHER)
        }
    }

    internal fun classifyPayload(payload: JSONObject): ImportFileType =
        classifySchema(payload.optString("schema"))

    private fun classifySchema(schema: String?): ImportFileType {
        return when (schema) {
            SettingsExporter.SCHEMA -> ImportFileType.SETTINGS
            SCHEMA -> ImportFileType.EXPORT_PACKAGE
            else -> ImportFileType.OTHER
        }
    }

    suspend fun validateBackup(context: Context, uri: Uri): Result<BackupValidationSummary> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                val readings = StreamedRecords { it.toHistoryReading() }
                val deletedReadings = StreamedRecords { it.toDeletedReading() }
                val payload = readPayload(
                    appContext,
                    uri,
                    mapOf(HISTORY_READINGS to readings.sink, HISTORY_DELETED_READINGS to deletedReadings.sink)
                )
                validateBackupPayload(payload, readings, deletedReadings)
            }
        }
    }

    /**
     * Counts one streamed array: how many elements it had and how many parsed. Only a backup
     * whose arrays parse in full is accepted, so validation keeps the counts, not the records.
     */
    private class StreamedRecords(parse: (JSONObject) -> Any?) {
        var parsed = 0
            private set
        val sink = StreamedArraySink { element ->
            if (element != null && parse(element) != null) parsed++
        }
    }

    internal fun validateBackupPayload(payload: JSONObject): BackupValidationSummary =
        validateBackupPayload(payload, readings = null, deletedReadings = null)

    /** With [readings]/[deletedReadings] set, those arrays were streamed out of [payload]. */
    private fun validateBackupPayload(
        payload: JSONObject,
        readings: StreamedRecords?,
        deletedReadings: StreamedRecords?
    ): BackupValidationSummary {
        return when (classifyPayload(payload)) {
            ImportFileType.SETTINGS -> {
                val settings = SettingsExporter.validatePayload(payload)
                BackupValidationSummary(
                    settingsIncluded = true,
                    historyReadings = 0,
                    journalEntries = settings.journalEntries,
                    journalFoods = settings.journalFoods,
                    insulinPresets = settings.journalInsulinPresets,
                    calibrations = 0
                )
            }
            ImportFileType.EXPORT_PACKAGE -> validateExportPackagePayload(payload, readings, deletedReadings)
            ImportFileType.OTHER -> error("Unsupported backup file")
        }
    }

    private fun validateExportPackagePayload(
        payload: JSONObject,
        streamedReadings: StreamedRecords?,
        streamedDeletedReadings: StreamedRecords?
    ): BackupValidationSummary {
        val schemaVersion = payload.optInt("schemaVersion", 0)
        require(schemaVersion in 1..SCHEMA_VERSION) {
            "Unsupported export package version: $schemaVersion"
        }
        val sections = payload.optJSONArray("sections") ?: error("Backup section list is missing")
        val sectionNames = buildSet {
            for (index in 0 until sections.length()) add(sections.getString(index))
        }
        require(sectionNames.isNotEmpty()) { "Backup contains no restorable sections" }
        val supported = setOf("settings", "history", "calibrations")
        require(sectionNames.all { it in supported }) {
            "Backup contains an unsupported section"
        }
        sectionNames.forEach { section ->
            require(payload.optJSONObject(section) != null) { "Backup section is missing: $section" }
        }

        payload.optJSONObject("settings")?.let { settings ->
            SettingsExporter.validatePayload(settings, requireJournalData = false)
        }
        val history = payload.optJSONObject("history")
        val readingCount = when {
            history == null -> 0
            streamedReadings != null -> {
                require(streamedReadings.sink.present) { "Backup field is missing: readings" }
                requireFullyParsed("history readings", streamedReadings.sink.elements, streamedReadings.parsed)
                streamedReadings.parsed
            }
            else -> {
                val source = history.requiredArray("readings")
                source.toHistoryReadings().size.also { requireFullyParsed("history readings", source, it) }
            }
        }
        val journalEntries = history?.requiredArray("journalEntries").toJournalEntries()
        val insulinPresets = history?.requiredArray("journalInsulinPresets").toInsulinPresets()
        val foods = history?.requiredArray("journalFoods").toFoods()
        // Both tombstone arrays arrived after the first packages shipped; the importer
        // treats them as optional, so validation must too or every older export fails.
        val pendingDeletes = history?.optJSONArray("pendingJournalDeletes").toPendingJournalDeletes()
        if (history != null) {
            if (streamedDeletedReadings != null) {
                requireFullyParsed(
                    "deleted history readings",
                    streamedDeletedReadings.sink.elements,
                    streamedDeletedReadings.parsed
                )
            } else {
                history.optJSONArray("deletedReadings")?.let { source ->
                    requireFullyParsed("deleted history readings", source, source.toDeletedReadings().size)
                }
            }
            requireFullyParsed("journal entries", history.getJSONArray("journalEntries"), journalEntries.size)
            requireFullyParsed(
                "insulin presets",
                history.getJSONArray("journalInsulinPresets"),
                insulinPresets.size
            )
            requireFullyParsed("food presets", history.getJSONArray("journalFoods"), foods.size)
            history.optJSONArray("pendingJournalDeletes")?.let { source ->
                requireFullyParsed("pending Nightscout deletes", source, pendingDeletes.size)
            }
            validateSensorSourceJournals(history.optJSONObject("sensorSourceJournals"))
        }

        val calibrationsSection = payload.optJSONObject("calibrations")
        val calibrations = calibrationsSection?.requiredArray("calibrations").toCalibrationEntities()
        if (calibrationsSection != null) {
            requireFullyParsed(
                "calibrations",
                calibrationsSection.getJSONArray("calibrations"),
                calibrations.size
            )
            calibrationsSection.optJSONArray("sensorEnablement")?.let { states ->
                val validStates = (0 until states.length()).count { index ->
                    states.optJSONObject(index)?.optString("sensorId")?.isNotBlank() == true
                }
                requireFullyParsed("calibration sensor settings", states, validStates)
            }
        }

        return BackupValidationSummary(
            settingsIncluded = payload.optJSONObject("settings") != null,
            historyReadings = readingCount,
            journalEntries = journalEntries.size,
            journalFoods = foods.size,
            insulinPresets = insulinPresets.size,
            calibrations = calibrations.size
        )
    }

    private fun JSONObject.requiredArray(name: String): JSONArray =
        optJSONArray(name) ?: error("Backup field is missing: $name")

    private fun requireFullyParsed(label: String, source: JSONArray, parsedCount: Int) =
        requireFullyParsed(label, source.length(), parsedCount)

    private fun requireFullyParsed(label: String, elements: Int, parsedCount: Int) {
        require(parsedCount == elements) {
            "$label contains ${elements - parsedCount} invalid record(s)"
        }
    }

    suspend fun importFromJson(context: Context, uri: Uri): Result<ImportSummary> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                historyImportMutex.withLock {
                    val drivers = activeAiDexWriters()
                    val imported = readPayloadForImport(appContext, uri)
                    val payload = imported.payload
                    require(payload.optString("schema") == SCHEMA) { "Unsupported export package" }
                    val schemaVersion = payload.optInt("schemaVersion", 0)
                    require(schemaVersion in 1..SCHEMA_VERSION) {
                        "Unsupported export package version: $schemaVersion"
                    }
                    val aidex = prepareAiDexImport(appContext, uri, imported, drivers)

                    val settingsResult = payload.optJSONObject("settings")?.let { settings ->
                        SettingsExporter.importPayload(appContext, settings, requireJournalData = false).getOrThrow()
                            .also { aidex.settingsImported() }
                    }
                    val historySummary = payload.optJSONObject("history")?.let { history ->
                        importHistorySection(appContext, uri, history, aidex)
                    } ?: HistoryImportSummary()
                    val calibrationCount = payload.optJSONObject("calibrations")?.let { calibrations ->
                        importCalibrationSection(
                            appContext,
                            calibrations,
                            historySummary.restoredGlucoseEntryIds
                        )
                    } ?: 0

                    ImportSummary(
                        settingsImported = settingsResult != null,
                        historyReadings = historySummary.readings,
                        journalEntries = historySummary.journalEntries,
                        journalFoods = historySummary.journalFoods,
                        insulinPresets = historySummary.insulinPresets,
                        calibrations = calibrationCount,
                        restartRequired = settingsResult != null
                    )
                }
            }
        }
    }

    /**
     * Import only the glucose/history section from an export package, ignoring
     * settings and calibrations. Returns the number of imported glucose readings,
     * or null when the package contains no history section at all.
     */
    suspend fun importHistoryFromPackage(context: Context, uri: Uri): Result<HistoryOnlyImport?> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                historyImportMutex.withLock {
                    val drivers = activeAiDexWriters()
                    val imported = readPayloadForImport(appContext, uri)
                    val payload = imported.payload
                    require(payload.optString("schema") == SCHEMA) { "Unsupported export package" }
                    val schemaVersion = payload.optInt("schemaVersion", 0)
                    require(schemaVersion in 1..SCHEMA_VERSION) {
                        "Unsupported export package version: $schemaVersion"
                    }
                    val history = payload.optJSONObject("history") ?: return@withLock null
                    val aidex = prepareAiDexImport(appContext, uri, imported, drivers, validateSettings = false)
                    val summary = importHistorySection(appContext, uri, history, aidex)
                    HistoryOnlyImport(readings = summary.readings)
                }
            }
        }
    }

    suspend fun writeToCache(
        context: Context,
        request: ExportRequest
    ): Result<CachedExport> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                require(request.hasSelection) { "No export content selected" }
                val (payload, _) = buildPayload(appContext, request)
                val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
                exportDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("Juggluco_") }
                    ?.forEach { it.delete() }

                val fileName = suggestedFileName(request)
                val file = File(exportDir, fileName)
                ExportPackageCodec.writeJson(
                    output = file.outputStream(),
                    payload = payload,
                    compression = request.compression
                )
                CachedExport(
                    file = file,
                    fileName = fileName,
                    mimeType = mimeTypeFor(request)
                )
            }
        }
    }

    fun mimeTypeFor(request: ExportRequest): String = request.compression.mimeType

    fun suggestedFileName(request: ExportRequest): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
        val label = when {
            request.includeSettings && request.includeHistory && request.includeCalibrations -> "Everything"
            request.includeSettings && !request.includeHistory && !request.includeCalibrations -> "Settings"
            request.includeHistory && !request.includeSettings && !request.includeCalibrations -> "Data"
            request.includeCalibrations && !request.includeSettings && !request.includeHistory -> "Calibrations"
            else -> "Package"
        }
        return "Juggluco_${label}_$date${request.compression.fileSuffix}"
    }

    fun suggestedReadableReportFileName(): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
        return "Juggluco_Report_$date.txt"
    }

    /** The summary is a function because the history section is only counted while it is written. */
    private suspend fun buildPayload(
        context: Context,
        request: ExportRequest
    ): Pair<JSONObject, () -> ExportSummary> {
        if (request.isSettingsOnly) {
            val summary = ExportSummary(
                settingsIncluded = true,
                historyReadings = 0,
                journalEntries = 0,
                journalFoods = 0,
                insulinPresets = 0,
                calibrations = 0
            )
            return SettingsExporter.buildExportPayload(context) to { summary }
        }

        val sections = JSONArray()
        val root = JSONObject()
            .put("schema", SCHEMA)
            .put("schemaVersion", SCHEMA_VERSION)
            .put("createdAtEpochMillis", System.currentTimeMillis())
            .put("containsSensitiveData", request.includeSettings)
            .put("containsHealthData", request.includeHistory || request.includeCalibrations)
            .put("app", buildAppInfo(context))

        if (request.includeSettings) {
            sections.put("settings")
            root.put("settings", SettingsExporter.buildExportPayload(context, includeJournalData = false))
        }

        val historySummary: () -> HistorySummary = if (request.includeHistory) {
            sections.put("history")
            val (history, summary) = buildHistorySection(context, request.historyDays)
            root.put("history", history)
            summary
        } else {
            { HistorySummary() }
        }

        val calibrationCount = if (request.includeCalibrations) {
            sections.put("calibrations")
            val (calibrations, count) = buildCalibrationSection(context)
            root.put("calibrations", calibrations)
            count
        } else {
            0
        }

        root.put("sections", sections)

        return root to {
            val history = historySummary()
            ExportSummary(
                settingsIncluded = request.includeSettings,
                historyReadings = history.readings,
                journalEntries = history.journalEntries,
                journalFoods = history.journalFoods,
                insulinPresets = history.insulinPresets,
                calibrations = calibrationCount
            )
        }
    }

    private fun buildAppInfo(context: Context): JSONObject {
        return JSONObject()
            .put("packageName", context.packageName)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("locale", Locale.getDefault().toLanguageTag())
    }

    private data class HistorySummary(
        val readings: Int = 0,
        val journalEntries: Int = 0,
        val journalFoods: Int = 0,
        val insulinPresets: Int = 0
    )

    private suspend fun buildHistorySection(
        context: Context,
        historyDays: Long?
    ): Pair<JSONObject, () -> HistorySummary> {
        val database = HistoryDatabase.getInstance(context)
        val endMillis = System.currentTimeMillis()
        val startMillis = historyDays
            ?.let { endMillis - TimeUnit.DAYS.toMillis(it.coerceAtLeast(1L)) }
            ?: 0L
        val deletedReadings = database.historyDao().getDeletedReadingsSince(startMillis)
        val journalEntries = if (startMillis > 0L) {
            database.journalDao().getEntriesBetween(startMillis, endMillis)
        } else {
            database.journalDao().getEntries()
        }
        val insulinPresets = database.journalDao().getInsulinPresets()
        val (foods, foodDetails) = FoodLibrary(database, FoodLibraryDatabase.getInstance(context)).snapshot()
        val pendingJournalDeletes = database.journalDao().getPendingNightscoutDeletes()
            .filter { it.deletedAt >= startMillis }

        // Non-destructive software calibration (issue #130): the stored values stay
        // raw mg/dL; each reading additionally carries the calibrated mg/dL that live
        // outputs (Nightscout/xDrip/screen) would show, when a calibration applies.
        val isMmol = tk.glucodata.Applic.unit == 1
        val viewModeOf = ExportCalibration.viewModeResolver()
        // Readings whose displayed value was recorded export that value rather
        // than a fresh recomputation — see ReadingDisplay. The whole record is
        // kept (not just the number) so the lane it was shown on survives: a
        // raw-line record must not stand in for the auto line, and emitting the
        // record itself is what makes a wrong-lane freeze diagnosable instead
        // of visible only through its effect on the calibrated column.
        val freezeDisplayedValues =
            runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)
        val nowMs = System.currentTimeMillis()
        val graceMs = ReadingDisplay.sealGraceMs()
        val displayDao = database.readingDisplayDao()
        val sealedIn: suspend (Long, Long) -> Map<Long, ReadingDisplay> = { fromMs, toMs ->
            if (!freezeDisplayedValues) {
                emptyMap()
            } else {
                runCatching {
                    displayDao.getBetween(fromMs, toMs)
                        .filter { it.hasOwner && it.isSealedAt(nowMs, graceMs) }
                        .associateBy { sealedDisplayKey(it.timestamp) }
                }.getOrDefault(emptyMap())
            }
        }

        // Summarised a page at a time: like the readings, a whole table of minutes does not fit.
        var sealedMinutes = 0
        val sealedViewModes = sortedSetOf<Int>()
        val sealedSerials = sortedSetOf<String>()
        if (freezeDisplayedValues) {
            var afterMs = Long.MIN_VALUE
            while (true) {
                val page = runCatching { displayDao.getPageAfter(afterMs, EXPORT_PAGE_SIZE) }
                    .getOrDefault(emptyList())
                if (page.isEmpty()) break
                page.filter { it.isUsable && it.isSealedAt(nowMs, graceMs) }.forEach { display ->
                    sealedMinutes++
                    sealedViewModes += display.viewMode
                    sealedSerials += display.sensorSerial
                }
                afterMs = page.last().timestamp
            }
        }
        val readingDisplaySummary = JSONObject()
            .put("sealedMinutes", sealedMinutes)
            .put("viewModes", JSONArray().also { array -> sealedViewModes.forEach(array::put) })
            .put("sensorSerials", JSONArray().also { array -> sealedSerials.forEach(array::put) })

        var exportedReadings = 0
        val observationJoin = ExportObservationJoin(context)
        val readings = StreamedJsonArray { emit ->
            val historyDao = database.historyDao()
            var afterTimestamp = Long.MIN_VALUE
            var afterSerial = ""
            val startedAt = System.currentTimeMillis()
            while (true) {
                val page = historyDao.getReadingsPageSince(
                    startMillis,
                    afterTimestamp,
                    afterSerial,
                    EXPORT_PAGE_SIZE
                )
                if (page.isEmpty()) break
                val sealedByKey = sealedIn(
                    sealedDisplayKey(page.first().timestamp),
                    sealedDisplayKey(page.last().timestamp)
                )
                val sealedOf: (HistoryReading) -> ReadingDisplay? = { reading ->
                    sealedByKey[sealedDisplayKey(reading.timestamp)]
                }
                page.forEach {
                    emit(it.toJson(isMmol, viewModeOf, sealedOf, observationJoin.observationFor(it)))
                }
                if ((exportedReadings + page.size) / PROGRESS_LOG_READINGS > exportedReadings / PROGRESS_LOG_READINGS) {
                    Log.i(TAG, "Exported ${exportedReadings + page.size} readings in ${System.currentTimeMillis() - startedAt} ms")
                }
                exportedReadings += page.size
                afterTimestamp = page.last().timestamp
                afterSerial = page.last().sensorSerial
            }
        }

        return JSONObject()
            .put("rangeStartEpochMillis", if (startMillis > 0L) startMillis else JSONObject.NULL)
            .put("rangeEndEpochMillis", endMillis)
            .put("storedUnit", "mg/dL")
            .put("readingDisplay", readingDisplaySummary)
            .put("readings", readings)
            .put(
                "journalEntries",
                StreamedJsonArray { emit -> journalEntries.forEach { emit(it.toJson()) } }
            )
            .put(
                "journalInsulinPresets",
                JSONArray().also { array ->
                    insulinPresets.forEach { array.put(it.toJson()) }
                }
            )
            .put(
                "journalFoods",
                JSONArray().also { array ->
                    foods.forEach { array.put(it.toJson()) }
                }
            )
            // Skipped by a build that does not know the key; its foods are then plain presets.
            .put(HISTORY_FOOD_DETAILS, FoodDetailsBackup.toJson(foodDetails))
            .put(
                "deletedReadings",
                StreamedJsonArray { emit -> deletedReadings.forEach { emit(it.toJson()) } }
            )
            .put(
                "pendingJournalDeletes",
                JSONArray().also { array ->
                    pendingJournalDeletes.forEach { array.put(it.toJson()) }
                }
            )
            // Raw sensor samples the Sibionics driver rebuilds its history from.
            // Not range-limited: a rebuild needs the journal whole from idx=1, and a
            // restore without it re-downloads the sensor's entire life over BLE.
            .put("sensorSourceJournals", buildSensorSourceJournals(context)) to {
            HistorySummary(
                readings = exportedReadings,
                journalEntries = journalEntries.size,
                journalFoods = foods.size,
                insulinPresets = insulinPresets.size
            )
        }
    }

    private fun buildSensorSourceJournals(context: Context): JSONObject {
        val result = JSONObject()
        SibionicsSourceJournalBackup.collect(context.filesDir).forEach { (relativePath, file) ->
            result.put(
                relativePath,
                JSONObject()
                    .put("byteCount", file.length())
                    .put("base64", android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP))
            )
        }
        AiDexSourceJournalBackup.collect(context.filesDir).forEach { (relativePath, bytes) ->
            result.put(relativePath, JSONObject().put("byteCount", bytes.size)
                .put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
        }
        return result
    }

    /** Returns the number of source samples the local journals did not already hold. */
    private fun importSensorSourceJournals(context: Context, journals: JSONObject?): Int {
        if (journals == null) return 0
        var imported = 0
        val names = journals.keys()
        while (names.hasNext()) {
            val relativePath = names.next()
            val entry = journals.optJSONObject(relativePath) ?: continue
            val encoded = entry.optString("base64").takeIf { it.isNotBlank() } ?: continue
            val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            imported += if (AiDexSourceJournalBackup.isJournalPath(relativePath)) {
                AiDexSourceJournalBackup.restore(context.filesDir, relativePath, bytes)
            } else SibionicsSourceJournalBackup.restore(context.filesDir, relativePath, bytes)
        }
        return imported
    }

    private fun validateSensorSourceJournals(journals: JSONObject?) {
        if (journals == null) return
        val names = journals.keys()
        while (names.hasNext()) {
            val relativePath = names.next()
            require(SibionicsSourceJournalBackup.isJournalPath(relativePath) || AiDexSourceJournalBackup.isJournalPath(relativePath)) {
                "Backup contains an unsupported sensor journal: $relativePath"
            }
            val entry = journals.optJSONObject(relativePath)
                ?: error("Invalid sensor journal entry: $relativePath")
            val encoded = entry.optString("base64")
            require(encoded.isNotBlank()) { "Sensor journal data is missing: $relativePath" }
            val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            if (AiDexSourceJournalBackup.isJournalPath(relativePath)) AiDexSampleJournal.decode(bytes)
        }
    }

    private suspend fun buildCalibrationSection(context: Context): Pair<JSONObject, Int> {
        CalibrationManager.init(context)
        CalibrationManager.getCachedCalibrations()
        val rows = CalibrationDatabase.getInstance(context)
            .calibrationDao()
            .getAllSync()
            .sortedByDescending { it.timestamp }
        val currentSensorId = CalibrationManager.getResolvedCurrentSensorId()

        return JSONObject()
            .put("version", 2)
            .put("createdAtEpochMillis", System.currentTimeMillis())
            .put(
                "rawEnabled",
                CalibrationManager.isEnabledForMode(isRawMode = true, sensorIdOverride = currentSensorId)
            )
            .put(
                "autoEnabled",
                CalibrationManager.isEnabledForMode(isRawMode = false, sensorIdOverride = currentSensorId)
            )
            .put(
                "sensorEnablement",
                JSONArray().also { array ->
                    CalibrationManager.getSensorEnablementSnapshot().forEach { state ->
                        array.put(
                            JSONObject()
                                .put("sensorId", state.sensorId)
                                .put("rawEnabled", state.rawEnabled)
                                .put("autoEnabled", state.autoEnabled)
                        )
                    }
                }
            )
            .put("hideInitialWhenCalibrated", CalibrationManager.hideInitialWhenCalibrated.value)
            .put("applyToPast", CalibrationManager.applyToPast.value)
            .put("lockPastHistory", CalibrationManager.lockPastHistory.value)
            .put("keepDisabledHistory", CalibrationManager.keepDisabledHistory.value)
            .put("overwriteSensorValues", CalibrationManager.overwriteSensorValues.value)
            .put("visualContinuity", CalibrationManager.visualContinuity.value)
            .put("calibrateFromJournal", CalibrationManager.calibrateFromJournal.value)
            .put("autoMeterCalibration", CalibrationManager.autoMeterCalibration.value)
            .put("weightMode", CalibrationManager.getWeightMode().storageValue)
            .put("rawAlgorithm", CalibrationManager.getAlgorithmForMode(isRawMode = true).storageValue)
            .put("autoAlgorithm", CalibrationManager.getAlgorithmForMode(isRawMode = false).storageValue)
            .put(
                "calibrations",
                JSONArray().also { array ->
                    rows.forEach { array.put(it.toJson()) }
                }
            ) to rows.size
    }

    private data class ImportPayload(val payload: JSONObject, val readingsBySensor: Map<String, Int>)

    private fun activeAiDexWriters() = tk.glucodata.SensorBluetooth.mygatts()
        .filterIsInstance<AiDexBleManager>().sortedBy { it.SerialNumber }

    /** Only mutation holds writer locks; preflight/model fitting never blocks live storage. */
    private fun <T> withAiDexHistoryWriters(sensorIds: Set<String>, work: (List<AiDexBleManager>) -> T): T {
        val drivers = activeAiDexWriters().filter { it.SerialNumber.uppercase(Locale.ROOT) in sensorIds }
        fun locked(index: Int): T = if (index == drivers.size) work(drivers)
            else drivers[index].withHistoryImportLock { locked(index + 1) }
        return locked(0)
    }

    private suspend fun prepareAiDexImport(context: Context, uri: Uri, imported: ImportPayload, drivers: List<AiDexBleManager>, validateSettings: Boolean = true): AiDexHistoryImport {
        if (validateSettings) imported.payload.optJSONObject("settings")?.let { SettingsExporter.validatePayload(it, requireJournalData = false) }
        validateSensorSourceJournals(imported.payload.optJSONObject("history")?.optJSONObject("sensorSourceJournals"))
        val plan = AiDexHistoryImport.prepare(context, imported.payload, imported.readingsBySensor, drivers)
        // Validate all conflicting minutes before touching preferences or Room.
        readPayload(context, uri, mapOf(HISTORY_READINGS to StreamedArraySink { element ->
            element?.toHistoryReading()?.let(plan::validate)
        }, HISTORY_DELETED_READINGS to StreamedArraySink {}))
        plan.rebuildConflicts()
        withAiDexHistoryWriters(plan.sensorIds) { current ->
            // Local applied modes can change while preflight computes. Never
            // install an old output under a newer selection.
            drivers.filter { it.SerialNumber.uppercase(Locale.ROOT) in plan.sensorIds }
                .forEach { old -> check(current.any { it === old }) { "AiDex sensor changed during import" } }
            plan.establishOwnership(current) {
                importSensorSourceJournals(context, imported.payload.optJSONObject("history")?.optJSONObject("sensorSourceJournals"))
            }
            plan.checkOwnership(current)
        }
        return plan
    }

    /**
     * Parses the whole package once with the large arrays discarded, so a truncated or corrupt
     * file fails before anything is written; [importHistorySection] streams them in a second pass.
     */
    private suspend fun readPayloadForImport(context: Context, uri: Uri): ImportPayload {
        val counts = HashMap<String, Int>()
        val readings = StreamedArraySink { element -> element?.toHistoryReading()?.let { row ->
            counts[row.sensorSerial] = (counts[row.sensorSerial] ?: 0) + 1
        } }
        val payload = readPayload(context, uri, mapOf(
            HISTORY_READINGS to readings,
            HISTORY_DELETED_READINGS to StreamedArraySink {},
        ))
        // The discarded array cannot decide ownership. Keep counts per sensor,
        // so an unrelated sensor's reading never replaces local AiDex state.
        return ImportPayload(payload, counts)
    }

    /** [history] comes from [readPayloadForImport]; its readings and tombstones are re-read from [uri]. */
    private suspend fun importHistorySection(
        context: Context,
        uri: Uri,
        history: JSONObject,
        aidex: AiDexHistoryImport,
    ): HistoryImportSummary {
        withAiDexHistoryWriters(aidex.sensorIds) { current -> aidex.checkOwnership(current) }
        val database = HistoryDatabase.getInstance(context)
        val entries = history.optJSONArray("journalEntries").toJournalEntries()
        val insulinPresets = history.optJSONArray("journalInsulinPresets").toInsulinPresets()
        val foods = history.optJSONArray("journalFoods").toFoods()
        val pendingJournalDeletes = history.optJSONArray("pendingJournalDeletes").toPendingJournalDeletes()

        // A full history does not fit in memory as one list (#627), so readings are merged a
        // chunk at a time; the first pass has already shown the file parses to the end.
        var importedReadings = 0
        val pendingReadings = ArrayList<HistoryReading>(IMPORT_CHUNK)
        val pendingTombstones = ArrayList<DeletedHistoryReading>(IMPORT_CHUNK)
        suspend fun flushReadings() {
            if (pendingReadings.isEmpty()) return
            insertImportedReadings(database, pendingReadings, aidex)
            importedReadings += pendingReadings.size
            pendingReadings.clear()
        }
        suspend fun flushTombstones() {
            if (pendingTombstones.isEmpty()) return
            database.historyDao().insertDeletedReadings(pendingTombstones.toList())
            pendingTombstones.clear()
        }
        readPayload(
            context,
            uri,
            mapOf(
                HISTORY_READINGS to StreamedArraySink { element ->
                    val reading = element?.toHistoryReading() ?: return@StreamedArraySink
                    pendingReadings += reading
                    if (pendingReadings.size >= IMPORT_CHUNK) flushReadings()
                },
                HISTORY_DELETED_READINGS to StreamedArraySink { element ->
                    pendingTombstones += element?.toDeletedReading() ?: return@StreamedArraySink
                    if (pendingTombstones.size >= IMPORT_CHUNK) flushTombstones()
                }
            )
        )
        flushReadings()
        flushTombstones()
        if (foods.isNotEmpty()) {
            FoodLibrary(database, FoodLibraryDatabase.getInstance(context)).restore(
                foods, FoodDetailsBackup.fromJson(history.optJSONArray(HISTORY_FOOD_DETAILS))
            )
        }
        if (insulinPresets.isNotEmpty()) {
            database.journalDao().insertInsulinPresets(insulinPresets)
        }
        if (entries.isNotEmpty()) {
            database.journalDao().upsertEntries(entries)
            // Written straight to the table rather than through the repository, so the wake
            // it raises has to be raised here: a restored journal is a backlog like any
            // other and would otherwise sit until something unrelated woke the uploader.
            tk.glucodata.NightscoutUploadWake.afterJournalChange()
            tk.glucodata.share.Clarity.wake()
        }
        if (pendingJournalDeletes.isNotEmpty()) {
            for (tombstone in pendingJournalDeletes) {
                database.journalDao().enqueuePendingNightscoutDelete(tombstone)
            }
            tk.glucodata.NightscoutUploadWake.afterJournalChange()
            tk.glucodata.share.Clarity.wake()
        }
        return HistoryImportSummary(
            readings = importedReadings,
            journalEntries = entries.size,
            journalFoods = foods.size,
            insulinPresets = insulinPresets.size,
            // Last row per id wins the upsert, so judge the link by that row.
            restoredGlucoseEntryIds = entries.associateBy { it.id }.values
                .filter { it.entryType == "fingerstick" && it.glucoseValueMgDl != null && it.id != 0L }
                .mapTo(hashSetOf()) { it.id }
        )
    }

    private suspend fun insertImportedReadings(database: HistoryDatabase, readings: List<HistoryReading>, aidex: AiDexHistoryImport) {
        withAiDexHistoryWriters(aidex.sensorIds) { current -> runBlocking {
            aidex.checkOwnership(current)
            database.withTransaction {
                val dao = database.historyDao()
                val existingByKey = HashMap<Pair<String, Long>, HistoryReading>()
                readings.groupBy(HistoryReading::sensorSerial).forEach { (serial, rows) ->
                    rows.map(HistoryReading::timestamp).distinct().chunked(SQLITE_BIND_CHUNK)
                        .forEach { timestamps ->
                            dao.getSensorReadingsAtTimestamps(serial, timestamps).forEach { existing ->
                                existingByKey[serial to existing.timestamp] = existing
                            }
                        }
                }
                val normalized = readings.map { row -> row to aidex.normalized(row) }
                val merged = normalized.map { (row, rebuilt) -> if (rebuilt == null) row else row.copy(
                    value = rebuilt.glucoseMgDl, rawValue = rebuilt.source.rawMgDl.takeIf { it.isFinite() } ?: 0f,
                    rate = rebuilt.rateMgDlPerMinute.takeIf { it.isFinite() },
                ) }
                dao.insertAll(preserveImportedHistoryProvenance(merged, existingByKey))
                val rebuiltRows = normalized.filter { it.second != null }
                val uncertainty = database.readingUncertaintyDao()
                rebuiltRows.groupBy { it.first.sensorSerial }.forEach { (serial, rows) ->
                    rows.map { it.first.timestamp / 60_000L * 60_000L }.distinct().chunked(SQLITE_BIND_CHUNK)
                        .forEach { uncertainty.deleteForSensorMinutes(serial, it) }
                }
                uncertainty.insertAll(rebuiltRows.mapNotNull { (row, rebuilt) -> rebuilt!!.uncertainty?.let { estimate ->
                    ReadingUncertainty(row.sensorSerial, row.timestamp / 60_000L * 60_000L,
                        estimate.lower90Mmol * tk.glucodata.drivers.aidex.adaptive2.AiDexAdaptiveV2.MGDL_PER_MMOL,
                        estimate.upper90Mmol * tk.glucodata.drivers.aidex.adaptive2.AiDexAdaptiveV2.MGDL_PER_MMOL,
                        0.9f, estimate.confidence, estimate.artifactProbability).takeIf { it.isUsable }
                } })
            }
        } }
    }

    private suspend fun importCalibrationSection(
        context: Context,
        calibrations: JSONObject,
        restoredGlucoseEntryIds: Set<Long>
    ): Int {
        CalibrationManager.init(context)
        val parsedRows = calibrations.optJSONArray("calibrations").toCalibrationEntities()
        // Keep a journal link only when its finger stick was restored from
        // this same package. A calibrations-only package carries links
        // without the journal itself, and a local journal id is not a
        // stable identity across installations: an entry that merely
        // exists locally under the same id may be an unrelated stick, and
        // reconciliation would rewrite the restored point from it. Every
        // other link is detached, which also keeps the point from being
        // read as a deletion by the next journal sync.
        val importedRows = importCalibrationRows(
            CalibrationDatabase.getInstance(context),
            parsedRows,
            restoredGlucoseEntryIds,
        )

        val sensorEnablement = calibrations.optJSONArray("sensorEnablement")
        if (sensorEnablement != null) {
            for (index in 0 until sensorEnablement.length()) {
                val state = sensorEnablement.optJSONObject(index) ?: continue
                val sensorId = state.optString("sensorId", "").takeIf { it.isNotBlank() } ?: continue
                CalibrationManager.setEnabledForMode(
                    isRawMode = true,
                    enabled = state.optBoolean("rawEnabled", true),
                    sensorIdOverride = sensorId
                )
                CalibrationManager.setEnabledForMode(
                    isRawMode = false,
                    enabled = state.optBoolean("autoEnabled", true),
                    sensorIdOverride = sensorId
                )
            }
        } else {
            val currentSensorId = CalibrationManager.getResolvedCurrentSensorId()
            if (currentSensorId.isNotBlank()) {
                CalibrationManager.setEnabledForMode(
                    isRawMode = true,
                    enabled = calibrations.optBoolean(
                        "rawEnabled",
                        CalibrationManager.isEnabledForMode(true, currentSensorId)
                    ),
                    sensorIdOverride = currentSensorId
                )
                CalibrationManager.setEnabledForMode(
                    isRawMode = false,
                    enabled = calibrations.optBoolean(
                        "autoEnabled",
                        CalibrationManager.isEnabledForMode(false, currentSensorId)
                    ),
                    sensorIdOverride = currentSensorId
                )
            }
        }
        CalibrationManager.setHideInitialWhenCalibrated(
            calibrations.optBoolean(
                "hideInitialWhenCalibrated",
                CalibrationManager.hideInitialWhenCalibrated.value
            )
        )
        CalibrationManager.setApplyToPast(
            calibrations.optBoolean("applyToPast", CalibrationManager.applyToPast.value)
        )
        CalibrationManager.setLockPastHistory(
            calibrations.optBoolean("lockPastHistory", CalibrationManager.lockPastHistory.value)
        )
        CalibrationManager.setKeepDisabledHistory(
            calibrations.optBoolean("keepDisabledHistory", CalibrationManager.keepDisabledHistory.value)
        )
        CalibrationManager.setOverwriteSensorValues(
            calibrations.optBoolean("overwriteSensorValues", CalibrationManager.overwriteSensorValues.value)
        )
        CalibrationManager.setVisualContinuity(
            calibrations.optBoolean("visualContinuity", CalibrationManager.visualContinuity.value)
        )
        // Both modes in one step: restoring them one after the other would
        // pass through "both off" and queue a purge of the linked points
        // even when the restored state ends with a mode on.
        val (calibrateFromJournal, autoMeterCalibration) = restoredJournalCalibrationModes(
            calibrations,
            currentCalibrateFromJournal = CalibrationManager.calibrateFromJournal.value,
            currentAutoMeterCalibration = CalibrationManager.autoMeterCalibration.value,
        )
        CalibrationManager.setJournalCalibrationModes(
            calibrateFromJournal = calibrateFromJournal,
            autoMeterCalibration = autoMeterCalibration,
        )
        CalibrationManager.setWeightMode(
            CalibrationManager.CalibrationWeightMode.fromStorage(
                calibrations.optString("weightMode", "")
            )
        )
        CalibrationManager.setAlgorithmForMode(
            isRawMode = true,
            algorithm = CalibrationManager.CalibrationAlgorithm.fromStorage(
                calibrations.optString("rawAlgorithm", "")
            )
        )
        CalibrationManager.setAlgorithmForMode(
            isRawMode = false,
            algorithm = CalibrationManager.CalibrationAlgorithm.fromStorage(
                calibrations.optString("autoAlgorithm", "")
            )
        )
        CalibrationManager.loadCalibrations()
        return importedRows
    }

    /**
     * The journal calibration modes a calibrations section restores to.
     *
     * A backup written before the auto-meter mode existed carries only
     * `calibrateFromJournal`. The missing `autoMeterCalibration` field
     * means that mode was off, not "keep whatever this device has":
     * defaulting it to the current value would restore an older
     * journal-mode backup onto a meter-only device as both modes on,
     * which resolves to meter-only, and the next reconciliation could
     * purge the restored journal points that do not pass the meter
     * guards. So when the section carries either mode, a missing one
     * restores as off; a section carrying neither (older than both)
     * leaves the current modes untouched.
     */
    internal fun restoredJournalCalibrationModes(
        calibrations: JSONObject,
        currentCalibrateFromJournal: Boolean,
        currentAutoMeterCalibration: Boolean,
    ): Pair<Boolean, Boolean> {
        val hasJournalMode = calibrations.has("calibrateFromJournal") &&
            !calibrations.isNull("calibrateFromJournal")
        val hasAutoMeterMode = calibrations.has("autoMeterCalibration") &&
            !calibrations.isNull("autoMeterCalibration")
        if (!hasJournalMode && !hasAutoMeterMode) {
            return currentCalibrateFromJournal to currentAutoMeterCalibration
        }
        return calibrations.optBoolean("calibrateFromJournal", false) to
            calibrations.optBoolean("autoMeterCalibration", false)
    }

    /**
     * Inserts restored calibrations, making the detached rows repeat-safe.
     *
     * A detached row has no stable identity: the package carries no
     * database id and the journal link that identified the correction is
     * gone, so restoring the same calibration-only package twice would
     * append a second auto/raw pair and count the same correction twice
     * per lane. A detached row is therefore skipped when an identical
     * standalone row is already stored. Identity covers every stored
     * field except the generated id and the user's on/off choice, so a
     * point disabled between restores stays disabled instead of gaining
     * an enabled twin, and no stored row is overwritten. Matching is by
     * count, not mere presence: a package that legitimately carries two
     * identical corrections still restores both, and a row the user
     * deleted is restored again by the next import.
     */
    internal suspend fun importCalibrationRows(
        database: CalibrationDatabase,
        parsedRows: List<CalibrationEntity>,
        restoredJournalEntryIds: Set<Long>,
    ): Int = database.withTransaction {
        val dao = database.calibrationDao()
        val prepared = prepareCalibrationImport(parsedRows, restoredJournalEntryIds)
        val alreadyStored = dao.getAllSync()
            .groupingBy { it.detachedIdentity() }
            .eachCount()
            .toMutableMap()
        val rowsToInsert = prepared.filter { row ->
            if (!row.detached) {
                true
            } else {
                val identity = row.entity.detachedIdentity()
                val storedCount = alreadyStored[identity] ?: 0
                if (storedCount > 0) {
                    alreadyStored[identity] = storedCount - 1
                    false
                } else {
                    true
                }
            }
        }.map { it.entity }
        if (rowsToInsert.isNotEmpty()) dao.insertAll(rowsToInsert)
        rowsToInsert.size
    }

    private data class PreparedCalibrationRow(
        val entity: CalibrationEntity,
        val detached: Boolean,
    )

    private data class DetachedCalibrationIdentity(
        val timestamp: Long,
        val sensorId: String,
        val sensorValue: Float,
        val sensorValueRaw: Float,
        val userValue: Float,
        val isRawMode: Boolean,
        val journalEntryId: Long?,
        val sensorValueStock: Float,
        val valueUnit: Int,
    )

    private fun CalibrationEntity.detachedIdentity() = DetachedCalibrationIdentity(
        timestamp = timestamp,
        sensorId = sensorId,
        sensorValue = sensorValue,
        sensorValueRaw = sensorValueRaw,
        userValue = userValue,
        isRawMode = isRawMode,
        journalEntryId = journalEntryId,
        sensorValueStock = sensorValueStock,
        valueUnit = valueUnit,
    )

    private fun prepareCalibrationImport(
        rows: List<CalibrationEntity>,
        restoredJournalEntryIds: Set<Long>,
    ): List<PreparedCalibrationRow> = rows.flatMap { row ->
        val entryId = row.journalEntryId
        if (entryId == null || entryId in restoredJournalEntryIds) {
            listOf(PreparedCalibrationRow(row, detached = false))
        } else {
            listOf(
                PreparedCalibrationRow(
                    row.copy(journalEntryId = null, isRawMode = false),
                    detached = true,
                ),
                // A fresh id: the parsed rows carry none, and reusing the
                // first row's id would replace it on insert.
                PreparedCalibrationRow(
                    row.copy(id = 0, journalEntryId = null, isRawMode = true),
                    detached = true,
                ),
            )
        }
    }

    /**
     * Restored journal-derived calibrations whose finger stick was not
     * restored from the same package become standalone points. Their
     * values survive a calibrations-only restore instead of being
     * deleted by the next journal reconciliation as if the entry had
     * been removed, and a local entry that happens to share the id is
     * never mistaken for the original stick.
     *
     * A journal-derived point counts in both the auto and raw lanes
     * ([tk.glucodata.data.calibration.CalibrationManager.matchesMode])
     * because both lane values were captured when it was paired. A
     * standalone point belongs to one lane only, so detaching the link
     * alone would silently drop the raw correction. The point is
     * therefore restored as one standalone row per lane, preserving the
     * values each lane fitted against before the restore.
     *
     * This is an explicit provenance decision: a detached point becomes a
     * manual correction. It therefore takes manual precedence, survives
     * switching journal calibration off, and is not re-linked by a later
     * journal import — a local id cannot prove it is the same stick.
     */
    internal fun detachCalibrationsFromMissingJournalEntries(
        rows: List<CalibrationEntity>,
        restoredJournalEntryIds: Set<Long>,
    ): List<CalibrationEntity> =
        prepareCalibrationImport(rows, restoredJournalEntryIds).map { it.entity }

    /** Mirrors HistoryRepository's display key: the minute, and nothing else. */
    private fun sealedDisplayKey(timestamp: Long): Long = ReadingDisplay.minuteOf(timestamp)

    internal fun HistoryReading.toJson(
        isMmol: Boolean,
        viewModeOf: (String?) -> Int,
        sealedOf: (HistoryReading) -> ReadingDisplay?,
        observation: ExportedObservation? = null
    ): JSONObject {
        // A retrospective release retains the winning sensor, but there is
        // no displayed number or lane to export until the next presentation.
        val owner = sealedOf(this)?.takeIf { it.hasOwner }
        val sealed = owner?.takeIf { it.isUsable }
        // The sealed* columns describe the whole minute. The calibrated
        // column describes this sensor, even when another won that minute.
        val own = sealed?.takeIf {
            it.sensorSerial.isNotBlank() && tk.glucodata.SensorIdentity.matches(sensorSerial, it.sensorSerial)
        }
        val calibratedMgDl = ExportCalibration.calibratedMgDl(
            autoMgDl = value,
            rawMgDl = rawValue,
            timestamp = timestamp,
            sensorId = sensorSerial,
            viewMode = viewModeOf(sensorSerial),
            isMmol = isMmol,
            sealedMgDl = own?.displayMgdl,
            sealedViewMode = own?.viewMode
        )
        return JSONObject()
            .put("timestamp", timestamp)
            .put("sensorSerial", sensorSerial)
            .put("valueMgDl", value.toDouble())
            .put("rawValueMgDl", rawValue.toDouble())
            .put("calibratedValueMgDl", calibratedMgDl?.toDouble() ?: JSONObject.NULL)
            .put("sealedMgDl", sealed?.displayMgdl?.toDouble() ?: JSONObject.NULL)
            .put("sealedViewMode", sealed?.viewMode ?: JSONObject.NULL)
            .put("sealedSensorSerial", owner?.sensorSerial ?: JSONObject.NULL)
            .put("rate", rate?.toDouble() ?: JSONObject.NULL)
            .put("source", source)
            .put("firstStoredAt", firstStoredAt)
            .apply {
                if (observation != null) {
                    put(
                        "observation",
                        JSONObject()
                            .put("mgdl", observation.mgdl.toDouble())
                            .put("stage", observation.stage)
                            .put("provenance", observation.provenance)
                            .put("algorithm", observation.algorithm)
                    )
                }
            }
    }

    private fun JournalEntryEntity.toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("timestamp", timestamp)
            .put("sensorSerial", sensorSerial ?: JSONObject.NULL)
            .put("entryType", entryType)
            .put("title", title)
            .put("note", note ?: JSONObject.NULL)
            .put("amount", amount?.toDouble() ?: JSONObject.NULL)
            .put("glucoseValueMgDl", glucoseValueMgDl?.toDouble() ?: JSONObject.NULL)
            .put("durationMinutes", durationMinutes ?: JSONObject.NULL)
            .put("intensity", intensity ?: JSONObject.NULL)
            .put("insulinPresetId", insulinPresetId ?: JSONObject.NULL)
            .put("foodId", foodId ?: JSONObject.NULL)
            .put("proteinGrams", proteinGrams?.toDouble() ?: JSONObject.NULL)
            .put("fatGrams", fatGrams?.toDouble() ?: JSONObject.NULL)
            .put("source", source)
            .put("originSource", originSource ?: JSONObject.NULL)
            .put("sourceRecordId", sourceRecordId ?: JSONObject.NULL)
            .put("recoveryId", recoveryId ?: JSONObject.NULL)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
            .put("nsUploadedAt", nsUploadedAt ?: JSONObject.NULL)
            .put("nsRemoteId", nsRemoteId ?: JSONObject.NULL)
            .put("insulinCurveJsonSnapshot", insulinCurveJsonSnapshot ?: JSONObject.NULL)
            .put("insulinCurveProfileId", insulinCurveProfileId ?: JSONObject.NULL)
            .put("insulinCurveModelVersion", insulinCurveModelVersion ?: JSONObject.NULL)
            .put("insulinCurveEvidence", insulinCurveEvidence ?: JSONObject.NULL)
            .put("insulinBodyWeightKg", insulinBodyWeightKg?.toDouble() ?: JSONObject.NULL)
            .put("insulinCurveWasApproximated", insulinCurveWasApproximated)
            .put("systolicMmHg", systolicMmHg ?: JSONObject.NULL)
            .put("diastolicMmHg", diastolicMmHg ?: JSONObject.NULL)
            .put("pulseBpm", pulseBpm ?: JSONObject.NULL)
    }

    private fun JournalInsulinPresetEntity.toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("displayName", displayName)
            .put("onsetMinutes", onsetMinutes)
            .put("durationMinutes", durationMinutes)
            .put("accentColor", accentColor)
            .put("curveJson", curveJson)
            .put("isBuiltIn", isBuiltIn)
            .put("isArchived", isArchived)
            .put("countsTowardIob", countsTowardIob)
            .put("useForCalculation", useForCalculation)
            .put("sortOrder", sortOrder)
            .put("curveProfileId", curveProfileId ?: JSONObject.NULL)
            .put("curveModelVersion", curveModelVersion)
            .put("curveEvidence", curveEvidence)
    }

    private fun JournalFoodEntity.toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("displayName", displayName)
            .put("carbsGrams", carbsGrams.toDouble())
            .put("proteinGrams", proteinGrams?.toDouble() ?: JSONObject.NULL)
            .put("fatGrams", fatGrams?.toDouble() ?: JSONObject.NULL)
            .put("absorptionMinutes", absorptionMinutes)
            .put("accentColor", accentColor)
            .put("isBuiltIn", isBuiltIn)
            .put("isArchived", isArchived)
            .put("sortOrder", sortOrder)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
    }

    private fun CalibrationEntity.toJson(): JSONObject {
        return JSONObject()
            .put("timestamp", timestamp)
            .put("sensorId", sensorId)
            .put("sensorValue", sensorValue.toDouble())
            .put("sensorValueRaw", sensorValueRaw.toDouble())
            .put("sensorValueStock", sensorValueStock.toDouble())
            .put("valueUnit", valueUnit)
            .put("userValue", userValue.toDouble())
            .put("isEnabled", isEnabled)
            .put("isRawMode", isRawMode)
            .put("journalEntryId", journalEntryId ?: JSONObject.NULL)
    }

    private fun DeletedHistoryReading.toJson(): JSONObject {
        return JSONObject()
            .put("timestamp", timestamp)
            .put("sensorSerial", sensorSerial)
            .put("deletedAt", deletedAt)
    }

    private fun JournalPendingDeleteEntity.toJson(): JSONObject {
        return JSONObject()
            .put("entryId", entryId)
            .put("nsRemoteId", nsRemoteId)
            .put("deletedAt", deletedAt)
            .put("attempts", attempts)
            .put("lastAttemptAt", lastAttemptAt)
    }

    private fun JSONArray?.toHistoryReadings(): List<HistoryReading> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                optJSONObject(index)?.toHistoryReading()?.let(::add)
            }
        }
    }

    internal fun JSONObject.toHistoryReading(): HistoryReading? {
        val timestamp = optLong("timestamp", 0L)
        val sensorSerial = optString("sensorSerial", "").ifBlank { "imported" }
        val value = optDouble("valueMgDl", 0.0).toFloat()
        val rawValue = optDouble("rawValueMgDl", 0.0).toFloat()
        if (timestamp <= 0L || value <= 0f) return null
        return HistoryReading(
            timestamp = timestamp,
            sensorSerial = sensorSerial,
            value = value,
            rawValue = rawValue,
            rate = optNullableFloat("rate"),
            source = optString("source", GlucoseReadingSource.SENSOR)
                .ifBlank { GlucoseReadingSource.SENSOR },
            firstStoredAt = optLong("firstStoredAt", System.currentTimeMillis())
                .takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }

    internal fun preserveImportedHistoryProvenance(
        incoming: List<HistoryReading>,
        existingByKey: Map<Pair<String, Long>, HistoryReading>,
    ): List<HistoryReading> = incoming.map { reading ->
        val existing = existingByKey[reading.sensorSerial to reading.timestamp]
        reading.copy(
            source = HistorySourceProvenance.stableSource(existing?.source, reading.source),
            firstStoredAt = HistorySourceProvenance.stableFirstStoredAt(
                existing?.firstStoredAt,
                reading.firstStoredAt,
            ),
        )
    }

    private fun JSONArray?.toJournalEntries(): List<JournalEntryEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val timestamp = item.optLong("timestamp", 0L)
                if (timestamp <= 0L) continue
                add(
                    JournalEntryEntity(
                        id = item.optLong("id", 0L),
                        timestamp = timestamp,
                        sensorSerial = item.optNullableString("sensorSerial"),
                        entryType = item.getString("entryType"),
                        title = item.getString("title"),
                        note = item.optNullableString("note"),
                        amount = item.optNullableFloat("amount"),
                        glucoseValueMgDl = item.optNullableFloat("glucoseValueMgDl"),
                        durationMinutes = item.optNullableInt("durationMinutes"),
                        intensity = item.optNullableString("intensity"),
                        insulinPresetId = item.optNullableLong("insulinPresetId"),
                        foodId = item.optNullableLong("foodId"),
                        proteinGrams = item.optNullableFloat("proteinGrams"),
                        fatGrams = item.optNullableFloat("fatGrams"),
                        source = item.optString("source", "import"),
                        originSource = item.optNullableString("originSource"),
                        sourceRecordId = item.optNullableString("sourceRecordId"),
                        recoveryId = CloneJournalIdentity.normalizeRecoveryId(
                            item.optNullableString("recoveryId")
                        ) ?: CloneJournalIdentity.newRecoveryId(),
                        createdAt = item.optLong("createdAt", timestamp),
                        updatedAt = item.optLong("updatedAt", timestamp),
                        nsUploadedAt = item.optNullableLong("nsUploadedAt"),
                        nsRemoteId = item.optNullableString("nsRemoteId"),
                        insulinCurveJsonSnapshot = item.optNullableString("insulinCurveJsonSnapshot"),
                        insulinCurveProfileId = item.optNullableString("insulinCurveProfileId"),
                        insulinCurveModelVersion = item.optNullableInt("insulinCurveModelVersion"),
                        insulinCurveEvidence = item.optNullableString("insulinCurveEvidence"),
                        insulinBodyWeightKg = item.optNullableFloat("insulinBodyWeightKg"),
                        insulinCurveWasApproximated = item.optBoolean(
                            "insulinCurveWasApproximated",
                            false
                        ),
                        systolicMmHg = item.optNullableInt("systolicMmHg"),
                        diastolicMmHg = item.optNullableInt("diastolicMmHg"),
                        pulseBpm = item.optNullableInt("pulseBpm"),
                    )
                )
            }
        }
    }

    private fun JSONArray?.toInsulinPresets(): List<JournalInsulinPresetEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                add(
                    JournalInsulinPresetEntity(
                        id = item.optLong("id", 0L),
                        displayName = item.getString("displayName"),
                        onsetMinutes = item.getInt("onsetMinutes"),
                        durationMinutes = item.getInt("durationMinutes"),
                        accentColor = item.getInt("accentColor"),
                        curveJson = item.optString("curveJson", ""),
                        isBuiltIn = item.optBoolean("isBuiltIn", false),
                        isArchived = item.optBoolean("isArchived", false),
                        countsTowardIob = item.optBoolean("countsTowardIob", true),
                        sortOrder = item.optInt("sortOrder", index),
                        useForCalculation = item.optBoolean(
                            "useForCalculation",
                            !(item.optBoolean("isBuiltIn", false) &&
                                item.optInt("sortOrder", index) in setOf(1, 10))
                        ),
                        curveProfileId = item.optNullableString("curveProfileId"),
                        curveModelVersion = item.optInt("curveModelVersion", 0),
                        curveEvidence = item.optString("curveEvidence", "unverified")
                    )
                )
            }
        }
    }

    private fun JSONArray?.toFoods(): List<JournalFoodEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                add(
                    JournalFoodEntity(
                        id = item.optLong("id", 0L),
                        displayName = item.getString("displayName"),
                        carbsGrams = item.optDouble("carbsGrams", 0.0).toFloat(),
                        proteinGrams = item.optNullableFloat("proteinGrams"),
                        fatGrams = item.optNullableFloat("fatGrams"),
                        absorptionMinutes = item.optInt("absorptionMinutes", 90),
                        accentColor = item.optInt("accentColor", 0xFF5F7D4B.toInt()),
                        isBuiltIn = item.optBoolean("isBuiltIn", false),
                        isArchived = item.optBoolean("isArchived", false),
                        sortOrder = item.optInt("sortOrder", index),
                        createdAt = item.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = item.optLong("updatedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    private fun JSONArray?.toCalibrationEntities(): List<CalibrationEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val timestamp = item.optLong("timestamp", 0L)
                if (timestamp <= 0L) continue
                add(
                    CalibrationEntity(
                        timestamp = timestamp,
                        sensorId = item.optString("sensorId", ""),
                        sensorValue = item.optDouble("sensorValue", 0.0).toFloat(),
                        sensorValueRaw = item.optDouble("sensorValueRaw", 0.0).toFloat(),
                        userValue = item.optDouble("userValue", 0.0).toFloat(),
                        sensorValueStock = item.optDouble("sensorValueStock", 0.0).toFloat(),
                        valueUnit = item.optInt("valueUnit", if (tk.glucodata.Applic.unit == 1) 1 else 0),
                        isEnabled = item.optBoolean("isEnabled", true),
                        isRawMode = item.optBoolean("isRawMode", false),
                        journalEntryId = item.optNullableLong("journalEntryId")
                    )
                )
            }
        }
    }

    private fun JSONArray?.toDeletedReadings(): List<DeletedHistoryReading> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                optJSONObject(index)?.toDeletedReading()?.let(::add)
            }
        }
    }

    private fun JSONObject.toDeletedReading(): DeletedHistoryReading? {
        val timestamp = optLong("timestamp", 0L)
        val sensorSerial = optString("sensorSerial", "")
        if (timestamp <= 0L || sensorSerial.isBlank()) return null
        return DeletedHistoryReading(
            timestamp = timestamp,
            sensorSerial = sensorSerial,
            deletedAt = optLong("deletedAt", timestamp)
        )
    }

    private fun JSONArray?.toPendingJournalDeletes(): List<JournalPendingDeleteEntity> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val entryId = item.optLong("entryId", 0L)
                val remoteId = item.optString("nsRemoteId", "")
                if (entryId <= 0L || remoteId.isBlank()) continue
                add(
                    JournalPendingDeleteEntity(
                        entryId = entryId,
                        nsRemoteId = remoteId,
                        deletedAt = item.optLong("deletedAt", System.currentTimeMillis()),
                        attempts = item.optInt("attempts", 0),
                        lastAttemptAt = item.optLong("lastAttemptAt", 0L)
                    )
                )
            }
        }
    }

    private fun JSONObject.optNullableString(name: String): String? {
        return if (isNull(name) || !has(name)) null else optString(name)
    }

    private fun JSONObject.optNullableFloat(name: String): Float? {
        return if (isNull(name) || !has(name)) null else optDouble(name).toFloat()
    }

    private fun JSONObject.optNullableInt(name: String): Int? {
        return if (isNull(name) || !has(name)) null else optInt(name)
    }

    private fun JSONObject.optNullableLong(name: String): Long? {
        return if (isNull(name) || !has(name)) null else optLong(name)
    }

    private suspend fun readPayload(
        context: Context,
        uri: Uri,
        streamed: Map<String, StreamedArraySink> = emptyMap()
    ): JSONObject {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: error("Could not open import source")
        return inputStream.use { ExportPackageCodec.readJson(it, streamed) }
    }

    private fun readSchema(context: Context, uri: Uri): String? {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: error("Could not open import source")
        return inputStream.use(ExportPackageCodec::readSchema)
    }
}
