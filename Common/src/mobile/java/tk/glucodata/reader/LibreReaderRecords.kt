package tk.glucodata.reader

import java.time.LocalDateTime

/** [type]: 0 historic, 1 scan, 2 strip, 4 insulin, 5 meal, 6 note (LibreView numbering). */
internal data class ReaderRecord(
    val rid: Int,
    val time: LocalDateTime,
    val type: Int,
    val glucose: Int? = null,
    val rapidInsulin: Double? = null,
    val rapidNoValue: Boolean = false,
    val longInsulin: Double? = null,
    val longNoValue: Boolean = false,
    val carbsG: Int? = null,
    val mealNoValue: Boolean = false,
    val notes: String? = null,
    val exercise: Boolean = false,
    val medication: Boolean = false,
)

internal object LibreReaderParser {
    private fun List<String>.int(i: Int): Int = getOrNull(i)?.trim()?.toIntOrNull() ?: 0

    private fun time(r: List<String>): LocalDateTime? = runCatching {
        LocalDateTime.of(2000 + r.int(4), r.int(2), r.int(3), r.int(5), r.int(6), r.int(7))
    }.getOrNull()

    fun parse(history: List<List<String>>, arresult: List<List<String>>): List<ReaderRecord> {
        val out = ArrayList<ReaderRecord>()
        for (r in history) {
            if (r.size < 16) continue
            val v = r.int(13)
            val t = time(r) ?: continue
            if (v > 0 && r.int(15) == 0) out += ReaderRecord(r.int(0), t, 0, glucose = v)
        }
        for (r in arresult) {
            if (r.size < 29 || r[1] != "2") continue
            val rid = r.int(0)
            val t = time(r) ?: continue
            val kind = r.int(9)
            val v = r.int(12)
            if (r.int(28) == 0 && v > 0) {
                when (kind) {
                    2 -> out += ReaderRecord(rid, t, 1, glucose = v)
                    0 -> out += ReaderRecord(rid, t, 2, glucose = v)
                }
            }
            if (r.int(17) != 0) {
                out += if (r.size >= 47 && r[38] == "7" && r.int(46) > 0)
                    ReaderRecord(rid, t, 4, rapidInsulin = r.int(46) / 2.0)
                else ReaderRecord(rid, t, 4, rapidNoValue = true)
            }
            if (r.int(18) != 0) {
                out += if (r.int(23) > 0) ReaderRecord(rid, t, 4, longInsulin = r.int(23) / 2.0)
                else ReaderRecord(rid, t, 4, longNoValue = true)
            }
            if (r.int(25) != 0) {
                val g = r.int(26)
                out += if (g > 0) ReaderRecord(rid, t, 5, carbsG = g) else ReaderRecord(rid, t, 5, mealNoValue = true)
            } else if (r.int(24) != 0) {
                out += ReaderRecord(rid, t, 5, mealNoValue = true)
            }
            val notes = ArrayList<String>()
            val bits = r.int(19)
            for (i in 0 until 6) {
                val text = r.getOrNull(32 + i)?.trim('"')
                if (bits and (1 shl i) != 0 && !text.isNullOrEmpty()) notes += text
            }
            val exercise = r.int(15) != 0
            val medication = r.int(16) != 0
            if (notes.isNotEmpty() || exercise || medication) {
                out += ReaderRecord(rid, t, 6, notes = notes.joinToString(", ").ifEmpty { null },
                    exercise = exercise, medication = medication)
            }
        }
        out.sortWith(compareBy({ it.time }, { it.rid }))
        return out
    }
}
