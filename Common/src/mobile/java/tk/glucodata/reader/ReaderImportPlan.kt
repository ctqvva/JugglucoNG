package tk.glucodata.reader

import tk.glucodata.data.journal.JournalEntrySource
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class ReaderItemKind(val key: String) {
    RAPID("rapid"),
    LONG("long"),
    CARBS("carbs"),
    STRIP("strip"),
    NOTE("note"),
}

internal enum class ReaderNoteFlag { RAPID_NO_DOSE, LONG_NO_DOSE, MEAL_NO_CARBS, EXERCISE, MEDICATION }

/** One journal entry to be: [amount] is units, grams or mg/dL by [kind]. */
internal data class ReaderItem(
    val recordId: String,
    val kind: ReaderItemKind,
    val timeMs: Long,
    val amount: Double? = null,
    val text: String? = null,
    val flags: List<ReaderNoteFlag> = emptyList(),
)

/**
 * Insulin or carbs already in the journal that a reader item may stand for. A hand-written one
 * can be taken over by the reader item; one from a device (pen, meter, Nightscout...) is only
 * pointed out, and its reader item starts unticked.
 */
internal data class HandWrittenEntry(
    val id: Long,
    val insulin: Boolean,
    val timeMs: Long,
    val amount: Float,
    val insulinPresetId: Long?,
    val source: JournalEntrySource = JournalEntrySource.MANUAL,
    /** Whether its insulin is a rapid one, when its preset is known. */
    val rapidInsulin: Boolean? = null,
) {
    val adoptable: Boolean get() = source == JournalEntrySource.MANUAL
}

/** The last record taken from a reader, by its own number and its own clock. */
internal data class ReaderMark(val rid: Int, val localMinute: String)

internal object ReaderImportPlan {
    /** The pen import uses the same window for doses written down by hand. */
    const val MATCH_MS = 15 * 60_000L

    /** The reader's own wall-clock minute, so identities survive a time zone change on the phone. */
    fun localMinute(t: LocalDateTime): String =
        "%04d%02d%02d%02d%02d".format(Locale.ROOT, t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)

    fun recordId(serial: String, r: ReaderRecord, kind: ReaderItemKind): String =
        "libre-reader:$serial:${r.rid}:${localMinute(r.time)}:${kind.key}"

    fun epochMs(t: LocalDateTime, zone: ZoneId): Long =
        t.withSecond(0).withNano(0).atZone(zone).toInstant().toEpochMilli()

    /**
     * Each record's minute by its number. When the reader's clock was set back over an hour that
     * then repeats, the records written after that, numbered higher, take the later pass.
     */
    fun instants(records: List<ReaderRecord>, zone: ZoneId): Map<Int, Long> {
        val out = HashMap<Int, Long>()
        var last = Long.MIN_VALUE
        for (r in records.sortedBy { it.rid }) {
            if (r.rid in out) continue
            val local = r.time.withSecond(0).withNano(0).atZone(zone)
            val early = local.withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
            val late = local.withLaterOffsetAtOverlap().toInstant().toEpochMilli()
            val ms = if (early < last && late >= last) late else early
            out[r.rid] = ms
            last = maxOf(last, ms)
        }
        return out
    }

    fun markOf(records: List<ReaderRecord>): ReaderMark? =
        records.maxByOrNull { it.rid }?.let { ReaderMark(it.rid, localMinute(it.time)) }

    /**
     * A reset reader numbers from zero again: its mark names another minute, or the marked record
     * is gone while older numbers are still there. A mark that only scrolled out of the reader's
     * memory leaves nothing older behind.
     */
    fun fresh(records: List<ReaderRecord>, mark: ReaderMark?): List<ReaderRecord> {
        if (mark == null || records.isEmpty()) return records
        val atMark = records.firstOrNull { it.rid == mark.rid }
        val reset = if (atMark == null) records.any { it.rid < mark.rid } else localMinute(atMark.time) != mark.localMinute
        return if (reset) records else records.filter { it.rid > mark.rid }
    }

    /** Historic and scanned glucose by minute; a scan wins over a historic point in the same minute. */
    fun glucose(records: List<ReaderRecord>, zone: ZoneId, at: Map<Int, Long> = instants(records, zone)): List<Pair<Long, Int>> {
        return records.filter { (it.type == 0 || it.type == 1) && (it.glucose ?: 0) > 0 }
            .sortedBy { it.type }
            .associate { at.getValue(it.rid) to it.glucose!! }
            .toSortedMap().map { it.key to it.value }
    }

    /** The parser splits one reader row into several records; they become one item per kind. */
    fun items(
        serial: String, records: List<ReaderRecord>, zone: ZoneId, at: Map<Int, Long> = instants(records, zone),
    ): List<ReaderItem> {
        val out = ArrayList<ReaderItem>()
        for (entry in records.groupBy { it.rid to localMinute(it.time) }.values) {
            val r = entry.first()
            val ms = at.getValue(r.rid)
            fun item(kind: ReaderItemKind, amount: Double? = null, text: String? = null, flags: List<ReaderNoteFlag> = emptyList()) =
                ReaderItem(recordId(serial, r, kind), kind, ms, amount, text, flags)
            entry.firstNotNullOfOrNull { it.rapidInsulin }?.let { out += item(ReaderItemKind.RAPID, it) }
            entry.firstNotNullOfOrNull { it.longInsulin }?.let { out += item(ReaderItemKind.LONG, it) }
            entry.firstNotNullOfOrNull { it.carbsG }?.let { out += item(ReaderItemKind.CARBS, it.toDouble()) }
            entry.firstOrNull { it.type == 2 }?.glucose?.let { out += item(ReaderItemKind.STRIP, it.toDouble()) }
            val flags = listOfNotNull(
                ReaderNoteFlag.RAPID_NO_DOSE.takeIf { entry.any { it.rapidNoValue } },
                ReaderNoteFlag.LONG_NO_DOSE.takeIf { entry.any { it.longNoValue } },
                ReaderNoteFlag.MEAL_NO_CARBS.takeIf { entry.any { it.mealNoValue } },
                ReaderNoteFlag.EXERCISE.takeIf { entry.any { it.exercise } },
                ReaderNoteFlag.MEDICATION.takeIf { entry.any { it.medication } },
            )
            val text = entry.mapNotNull { e -> e.notes?.trim()?.takeIf { it.isNotEmpty() } }.joinToString(", ").ifEmpty { null }
            if (text != null || flags.isNotEmpty()) out += item(ReaderItemKind.NOTE, text = text, flags = flags)
        }
        return out.sortedWith(compareBy({ it.timeMs }, { it.kind.ordinal }))
    }

    /**
     * Proposes which entry already in the journal a reader dose or meal stands for: same kind and
     * amount within [MATCH_MS], nearest first, each side used once. Insulin must be rapid or long
     * like the reader dose when its preset says which. These are proposals for the person to confirm.
     */
    fun matches(
        items: List<ReaderItem>,
        handWritten: List<HandWrittenEntry>,
        pendingAdoptions: Map<String, Long> = emptyMap(),
    ): Map<String, HandWrittenEntry> {
        val reserved = pendingAdoptions.values.toHashSet()
        val pairs = items.flatMap { item ->
            val amount = item.amount ?: return@flatMap emptyList()
            handWritten.mapNotNull { entry ->
                val pendingTarget = pendingAdoptions[item.recordId]
                if (pendingTarget != null) {
                    if (entry.id != pendingTarget || !entry.adoptable) return@mapNotNull null
                } else if (entry.id in reserved) return@mapNotNull null
                val apart = abs(entry.timeMs - item.timeMs)
                val sameKind = when (item.kind) {
                    ReaderItemKind.RAPID -> entry.insulin && entry.rapidInsulin != false
                    ReaderItemKind.LONG -> entry.insulin && entry.rapidInsulin != true
                    ReaderItemKind.CARBS -> !entry.insulin
                    else -> false
                }
                if (sameKind && apart <= MATCH_MS && tenths(entry.amount.toDouble()) == tenths(amount)) {
                    Triple(apart, item, entry)
                } else null
            }
        }.sortedWith(compareBy({ it.first }, { it.third.id }))
        val out = LinkedHashMap<String, HandWrittenEntry>()
        val taken = HashSet<Long>()
        for ((_, item, entry) in pairs) {
            if (item.recordId in out || entry.id in taken) continue
            out[item.recordId] = entry
            taken += entry.id
        }
        return out
    }

    /** Retried adoptions require an explicit tick, including when bulk-selecting other rows. */
    fun bulkSelectable(items: List<ReaderItem>, pendingAdoptions: Map<String, Long>): Set<String> =
        items.mapNotNullTo(HashSet()) { it.recordId.takeUnless(pendingAdoptions::containsKey) }

    private fun tenths(v: Double): Int = (v * 10.0).roundToInt()
}
