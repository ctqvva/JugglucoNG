package tk.glucodata.reader

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.journal.JournalEntryInput
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.journal.JournalRepository
import java.time.ZoneId

/** What a reader holds that this phone does not have yet. Nothing is written until [LibreReaderImport.import]. */
internal data class ReaderPreview(
    val serial: String,
    val glucose: List<Pair<Long, Int>>,
    val items: List<ReaderItem>,
    val handWritten: List<HandWrittenEntry>,
    val presets: List<JournalInsulinPreset>,
    val mark: ReaderMark?,
    val pendingAdoptions: Map<String, Long> = emptyMap(),
)

internal data class ReaderImportResult(val readings: Int, val added: Int, val merged: Int, val failed: Int)

/** The person's choices on the review step. */
internal data class ReaderChoices(
    val glucose: Boolean,
    val items: Set<String>,
    val rapidPresetId: Long?,
    val longPresetId: Long?,
    val merges: Map<String, HandWrittenEntry>,
)

internal class LibreReaderImport(private val context: Context) {
    private val repository = JournalRepository()

    fun read(session: FreeStyleHidSession): Pair<String, List<ReaderRecord>> {
        val history = session.queryMultirecord("\$history?\r\n")
        val arresult = session.queryMultirecord("\$arresult?\r\n")
        val records = LibreReaderParser.parse(history, arresult)
        Log.i(LOG_ID, "read history=${history.size} arresult=${arresult.size} records=${records.size}")
        return session.serial.ifEmpty { "unknown" } to records
    }

    suspend fun preview(serial: String, records: List<ReaderRecord>, zone: ZoneId = ZoneId.systemDefault()): ReaderPreview {
        val fresh = ReaderImportPlan.fresh(records, LibreReaderPrefs.mark(context, serial))
        // Times come from everything read, so records already imported still tell a repeated hour apart.
        val at = ReaderImportPlan.instants(records, zone)
        val glucose = ReaderImportPlan.glucose(fresh, zone, at).let { readings ->
            if (readings.isEmpty()) return@let readings
            // Imported rows are never overwritten, whoever wrote them, and deleted ones stay deleted.
            val stored = storedImported(readings.first().first, readings.last().first)
            val deleted = HistoryDatabase.getInstance(context).historyDao().getDeletedTimestampsForSensors(
                listOf(HistoryRepository.IMPORTED_SENSOR_SERIAL), readings.first().first, readings.last().first,
            ).toHashSet()
            readings.filterNot { it.first in stored || it.first in deleted }
        }
        // A locked phone without journal access imports glucose only, and keeps the mark so the
        // journal entries are offered once it is open again.
        val journal = ReaderImportPlan.items(serial, fresh, zone, at)
        val locked = !RestrictedMode.current().canEditJournal
        val items = if (locked) emptyList() else journal.filterNot { repository.hasEntryWithSourceRecordId(it.recordId) }
        val doses = items.filter { it.kind == ReaderItemKind.RAPID || it.kind == ReaderItemKind.LONG || it.kind == ReaderItemKind.CARBS }
        repository.ensureDefaultInsulinPresets()
        val allPresets = repository.getInsulinPresetsSnapshot()
        val rapidPresets = allPresets.associate { it.id to it.countsTowardIob }
        val handWritten = if (doses.isEmpty()) emptyList() else repository.getEntriesBetweenSnapshot(
            doses.minOf { it.timeMs } - ReaderImportPlan.MATCH_MS,
            doses.maxOf { it.timeMs } + ReaderImportPlan.MATCH_MS,
        ).mapNotNull { e ->
            val amount = e.amount ?: return@mapNotNull null
            if (e.source == JournalEntrySource.READER) return@mapNotNull null
            when (e.type) {
                JournalEntryType.INSULIN -> HandWrittenEntry(
                    e.id, true, e.timestamp, amount, e.insulinPresetId, e.source, e.insulinPresetId?.let(rapidPresets::get),
                )
                JournalEntryType.CARBS -> HandWrittenEntry(e.id, false, e.timestamp, amount, null, e.source)
                else -> null
            }
        }
        val presets = allPresets.filterNot { it.isArchived }
        val mark = if (locked && journal.isNotEmpty()) null else ReaderImportPlan.markOf(records)
        val pendingAdoptions = items.mapNotNull { item ->
            LibreReaderPrefs.pendingAdoption(context, item.recordId)?.let { item.recordId to it }
        }.toMap()
        return ReaderPreview(serial, glucose, items, handWritten, presets, mark, pendingAdoptions)
    }

    /** The mark moves only when everything chosen was written, so a failure is offered again next time. */
    suspend fun import(preview: ReaderPreview, choices: ReaderChoices): ReaderImportResult {
        var readings = 0
        var failed = 0
        if (choices.glucose && preview.glucose.isNotEmpty()) {
            try {
                readings = HistoryRepository(context).insertMissingImportedReadings(preview.glucose)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed transaction leaves the reader mark unchanged for the next download.
                failed += preview.glucose.size
                Log.e(LOG_ID, "writing glucose failed", e)
            }
        }
        val presets = preview.presets.associateBy { it.id }
        val from = context.getString(R.string.libre_reader_journal_from, preview.serial)
        var added = 0
        var merged = 0
        val journal = RestrictedMode.current().canEditJournal
        for (item in preview.items) {
            if (item.recordId !in choices.items) continue
            // Locked again since the review: keep the mark so the entry is offered next time.
            if (!journal) {
                failed++
                continue
            }
            runCatching {
                if (repository.hasEntryWithSourceRecordId(item.recordId)) return@runCatching
                // A different review may have failed this adoption since this sheet opened.
                if (LibreReaderPrefs.pendingAdoption(context, item.recordId) != preview.pendingAdoptions[item.recordId]) {
                    failed++
                    return@runCatching
                }
                val merge = choices.merges[item.recordId]
                if (merge != null && merge.adoptable) {
                    // Persist the association before trying. A failed or interrupted adoption must
                    // not turn into a preselected fresh dose at the next reader connection.
                    if (!LibreReaderPrefs.setPendingAdoption(context, item.recordId, merge.id)) {
                        failed++
                        return@runCatching
                    }
                    if (repository.adoptHandWrittenEntry(
                            merge.id, if (merge.insulin) JournalEntryType.INSULIN else JournalEntryType.CARBS,
                            JournalEntrySource.READER, item.recordId, item.timeMs, merge.amount,
                        )
                    ) {
                        merged++
                        LibreReaderPrefs.clearPendingAdoptions(context, setOf(item.recordId))
                    } else failed++
                    return@runCatching
                }
                repository.upsertEntry(input(item, presets, choices, from) ?: error("no insulin chosen"))
                added++
                if (item.recordId in preview.pendingAdoptions) {
                    LibreReaderPrefs.clearPendingAdoptions(context, setOf(item.recordId))
                }
            }.onFailure {
                failed++
                Log.e(LOG_ID, "writing ${item.kind.key} failed", it)
            }
        }
        if (added + merged > 0) {
            UiRefreshBus.requestDataRefresh()
            if (Natives.getpostTreatments()) Natives.wakeuploader()
        } else if (readings > 0) {
            UiRefreshBus.requestDataRefresh()
        }
        if (failed == 0) preview.mark?.let {
            LibreReaderPrefs.setMark(context, preview.serial, it)
            LibreReaderPrefs.clearPendingAdoptions(context, preview.pendingAdoptions.keys - choices.items)
        }
        choices.rapidPresetId?.let { LibreReaderPrefs.setPreset(context, ReaderItemKind.RAPID, it) }
        choices.longPresetId?.let { LibreReaderPrefs.setPreset(context, ReaderItemKind.LONG, it) }
        LibreReaderPrefs.setGlucose(context, choices.glucose)
        Log.i(LOG_ID, "imported readings=$readings added=$added merged=$merged failed=$failed")
        return ReaderImportResult(readings, added, merged, failed)
    }

    private suspend fun storedImported(from: Long, to: Long): Set<Long> =
        HistoryDatabase.getInstance(context).historyDao().getReadingsBetweenForSensors(
            listOf(HistoryRepository.IMPORTED_SENSOR_SERIAL), from, to,
        ).mapTo(HashSet()) { it.timestamp }

    private fun input(item: ReaderItem, presets: Map<Long, JournalInsulinPreset>, choices: ReaderChoices, from: String): JournalEntryInput? {
        fun entry(type: JournalEntryType, title: String) = JournalEntryInput(
            timestamp = item.timeMs, type = type, title = title, note = from,
            source = JournalEntrySource.READER, sourceRecordId = item.recordId,
        )
        return when (item.kind) {
            ReaderItemKind.RAPID, ReaderItemKind.LONG -> {
                val id = if (item.kind == ReaderItemKind.RAPID) choices.rapidPresetId else choices.longPresetId
                val preset = id?.let(presets::get) ?: return null
                entry(JournalEntryType.INSULIN, preset.displayName).copy(amount = item.amount?.toFloat(), insulinPresetId = preset.id)
            }
            ReaderItemKind.CARBS -> entry(JournalEntryType.CARBS, context.getString(R.string.journal_type_food)).copy(amount = item.amount?.toFloat())
            ReaderItemKind.STRIP -> entry(JournalEntryType.FINGERSTICK, context.getString(R.string.journal_type_fingerstick))
                .copy(glucoseValueMgDl = item.amount?.toFloat())
            ReaderItemKind.NOTE -> entry(JournalEntryType.NOTE, context.getString(R.string.journal_type_note))
                .copy(note = listOf(noteText(context, item), from).joinToString(" · "))
        }
    }

    companion object {
        private const val LOG_ID = "LibreReaderUsb"

        fun noteText(context: Context, item: ReaderItem): String = (item.flags.map {
            context.getString(when (it) {
                ReaderNoteFlag.RAPID_NO_DOSE -> R.string.libre_reader_note_rapid_nodose
                ReaderNoteFlag.LONG_NO_DOSE -> R.string.libre_reader_note_long_nodose
                ReaderNoteFlag.MEAL_NO_CARBS -> R.string.libre_reader_note_meal_nodose
                ReaderNoteFlag.EXERCISE -> R.string.journal_type_activity
                ReaderNoteFlag.MEDICATION -> R.string.libre_reader_note_medication
            })
        } + listOfNotNull(item.text)).joinToString(", ")
    }
}

internal object LibreReaderPrefs {
    private const val PREFS = "libre_reader_import"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mark(context: Context, serial: String): ReaderMark? {
        val p = prefs(context)
        val rid = p.getInt("rid_$serial", -1)
        val minute = p.getString("minute_$serial", null)
        return if (rid < 0 || minute == null) null else ReaderMark(rid, minute)
    }

    fun setMark(context: Context, serial: String, mark: ReaderMark) =
        prefs(context).edit().putInt("rid_$serial", mark.rid).putString("minute_$serial", mark.localMinute).apply()

    fun pendingAdoption(context: Context, recordId: String): Long? =
        prefs(context).getLong("pending_adoption_$recordId", 0L).takeIf { it > 0L }

    fun setPendingAdoption(context: Context, recordId: String, entryId: Long) =
        prefs(context).edit().putLong("pending_adoption_$recordId", entryId).commit()

    fun clearPendingAdoptions(context: Context, recordIds: Set<String>) {
        if (recordIds.isEmpty()) return
        val edit = prefs(context).edit()
        for (recordId in recordIds) edit.remove("pending_adoption_$recordId")
        edit.apply()
    }

    fun preset(context: Context, kind: ReaderItemKind): Long? =
        prefs(context).getLong("preset_${kind.key}", 0L).takeIf { it > 0L }

    fun setPreset(context: Context, kind: ReaderItemKind, id: Long) =
        prefs(context).edit().putLong("preset_${kind.key}", id).apply()

    fun glucose(context: Context): Boolean = prefs(context).getBoolean("glucose", true)

    fun setGlucose(context: Context, on: Boolean) = prefs(context).edit().putBoolean("glucose", on).apply()
}
