// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.data.journal

import java.util.Locale

/**
 * Converts Room Journal entries into the ASCII JSON snapshot consumed by
 * `Common/src/main/cpp/net/clarity/journal_snapshot.hpp`.
 *
 * Entry identity uses the durable [JournalEntryEntity.recoveryId] (`r:<32-hex>`) so
 * in-place `FULL_HISTORY` recovery and backup/restore — which clear and reinsert rows
 * with fresh local Room IDs — never erase previously uploaded Clarity treatments or
 * duplicate them. Non-ASCII characters are `\uXXXX`-escaped so JNI's modified UTF-8
 * transfers pure 7-bit ASCII, and `nlohmann::json::parse` in native code restores UTF-8.
 */
object ClarityJournalTransfer {
    // Matches `clarity::NumberKind` in `net/clarity/records.hpp`.
    internal const val KIND_RAPID = 1
    internal const val KIND_LONG = 2
    internal const val KIND_CARBS = 3
    internal const val KIND_NOTE = 4
    internal const val KIND_BLOOD = 5

    private const val MAX_LABEL_CHARS = 200

    data class Event(
        val key: String,
        val timeSeconds: Long,
        val kind: Int,
        val valueText: String,
        val label: String,
        val textOnly: Boolean = false,
    )

    /**
     * Builds the stable Clarity key token for a journal row. Prefers the durable 32-hex
     * [recoveryId] preserved across recovery and backup/restore, falling back to the
     * local Room row [id] only if [recoveryId] is absent.
     */
    fun stableKey(id: Long, recoveryId: String?): String? {
        val normalized = CloneJournalIdentity.normalizeRecoveryId(recoveryId)
        if (normalized != null) return "r:$normalized"
        return if (id > 0L) "id:$id" else null
    }

    /**
     * External mirror sources are never re-uploaded to Clarity: forwarding AAPS,
     * Nightscout, or inbound API records would echo third-party data out to a second cloud.
     */
    fun isExternalMirrorSource(source: String?): Boolean =
        source != null && LibreviewJournalTransfer.isExternalMirrorSource(source)

    fun toEvent(
        entry: JournalEntryEntity,
        presets: Map<Long, JournalInsulinPresetEntity>,
    ): Event? {
        val key = stableKey(entry.id, entry.recoveryId) ?: return null
        if (entry.timestamp <= 0L) return null
        if (isExternalMirrorSource(entry.source) || isExternalMirrorSource(entry.originSource)) return null
        val timeSeconds = entry.timestamp / 1000L
        if (timeSeconds <= 0L) return null
        return when (JournalEntryType.fromStorage(entry.entryType)) {
            JournalEntryType.INSULIN -> {
                val units = positive(entry.amount) ?: return null
                val preset = entry.insulinPresetId?.let { presets[it] }
                val isLong = JournalTreatmentTransfer.isNightscoutBasalInjection(
                    entry.insulinCurveProfileId,
                    preset,
                )
                val label = clamp(
                    preset?.displayName?.trim()?.ifEmpty { null }
                        ?: entry.title.trim().ifEmpty { if (isLong) "Long-Acting" else "Fast-Acting" }
                )
                Event(
                    key = key,
                    timeSeconds = timeSeconds,
                    kind = if (isLong) KIND_LONG else KIND_RAPID,
                    valueText = formatNumber(units),
                    label = label,
                )
            }
            JournalEntryType.CARBS -> {
                val grams = positive(entry.amount) ?: return null
                val label = clamp(entry.title.trim().ifEmpty { "Carbs" })
                Event(
                    key = key,
                    timeSeconds = timeSeconds,
                    kind = KIND_CARBS,
                    valueText = formatNumber(grams),
                    label = label,
                )
            }
            JournalEntryType.FINGERSTICK -> {
                val mgdl = positive(entry.glucoseValueMgDl) ?: return null
                val label = clamp(entry.title.trim().ifEmpty { "BG" })
                Event(
                    key = key,
                    timeSeconds = timeSeconds,
                    kind = KIND_BLOOD,
                    valueText = formatNumber(mgdl),
                    label = label,
                )
            }
            JournalEntryType.NOTE -> {
                val text = clamp(noteText(entry))
                if (text.isEmpty()) return null
                Event(
                    key = key,
                    timeSeconds = timeSeconds,
                    kind = KIND_NOTE,
                    valueText = "0",
                    label = text,
                    textOnly = true,
                )
            }
            JournalEntryType.ACTIVITY -> {
                val text = clamp(activityText(entry))
                if (text.isEmpty()) return null
                Event(
                    key = key,
                    timeSeconds = timeSeconds,
                    kind = KIND_NOTE,
                    valueText = "0",
                    label = text,
                    textOnly = true,
                )
            }
            JournalEntryType.BLOOD_PRESSURE,
            JournalEntryType.TEMP_BASAL -> null
        }
    }

    /**
     * Encodes the ASCII JSON snapshot for native Clarity.
     *
     * [olderRetainedKeys] lists stable keys for entries strictly older than `since`, so
     * moving the upload start date forward never deletes previously uploaded events. For
     * entries at or after `since` ([entriesSince]), only currently sendable events remain
     * in `keys`; editing an uploaded dose to zero (or clearing a note) drops it from both
     * `events` and `keys` so the outbox emits `RecordStatus: "Deleted"` to Clarity.
     */
    fun encodeSnapshot(
        olderRetainedKeys: List<String>,
        entriesSince: List<JournalEntryEntity>,
        presets: Map<Long, JournalInsulinPresetEntity>,
    ): String {
        val events = ArrayList<Event>(entriesSince.size)
        for (entry in entriesSince) {
            toEvent(entry, presets)?.let(events::add)
        }
        val keys = LinkedHashSet<String>(olderRetainedKeys.size + events.size)
        for (key in olderRetainedKeys) {
            if (key.isNotEmpty()) keys.add(key)
        }
        for (event in events) {
            keys.add(event.key)
        }

        val sb = StringBuilder(64 + keys.size * 40 + events.size * 144)
        sb.append("{\"keys\":[")
        var firstKey = true
        for (key in keys) {
            if (!firstKey) sb.append(',')
            sb.append('"').append(escapeAscii(key)).append('"')
            firstKey = false
        }
        sb.append("],\"events\":[")
        var firstEvent = true
        for (event in events) {
            if (!firstEvent) sb.append(',')
            sb.append("{\"key\":\"").append(escapeAscii(event.key)).append('"')
                .append(",\"time\":").append(event.timeSeconds)
                .append(",\"kind\":").append(event.kind)
                .append(",\"value\":").append(event.valueText)
                .append(",\"label\":\"").append(escapeAscii(event.label)).append('"')
                .append(",\"textOnly\":").append(event.textOnly)
                .append('}')
            firstEvent = false
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun positive(value: Float?): Float? = value?.takeIf { it.isFinite() && it > 0f }

    private fun formatNumber(value: Float): String {
        val raw = value.toString()
        return if (raw.endsWith(".0")) raw.dropLast(2) else raw
    }

    private fun noteText(entry: JournalEntryEntity): String {
        val title = entry.title.trim()
        val note = entry.note?.trim().orEmpty()
        return when {
            title.isEmpty() -> note
            note.isEmpty() || note == title -> title
            else -> "$title: $note"
        }
    }

    private fun activityText(entry: JournalEntryEntity): String {
        val title = entry.title.trim()
        val note = entry.note?.trim().orEmpty()
        val duration = entry.durationMinutes?.takeIf { it > 0 }?.let { "$it min" }
        val intensity = entry.intensity?.trim()?.takeIf { it.isNotEmpty() }
        val details = listOfNotNull(duration, intensity).joinToString(", ")
        val header = when {
            title.isNotEmpty() && details.isNotEmpty() -> "$title ($details)"
            title.isNotEmpty() -> title
            details.isNotEmpty() -> "Exercise ($details)"
            else -> ""
        }
        return when {
            header.isEmpty() -> note
            note.isEmpty() || note == title -> header
            else -> "$header: $note"
        }
    }

    internal fun clamp(value: String, maxChars: Int = MAX_LABEL_CHARS): String {
        val trimmed = value.trim()
        if (trimmed.length <= maxChars) return trimmed
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(trimmed[end - 1])) {
            end -= 1
        }
        return trimmed.substring(0, end).trimEnd()
    }

    internal fun escapeAscii(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch < ' ' || ch.code > 0x7E -> sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
