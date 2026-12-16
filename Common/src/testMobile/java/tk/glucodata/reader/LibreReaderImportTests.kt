package tk.glucodata.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import tk.glucodata.data.journal.JournalEntrySource

/** Rows are synthetic, laid out as the reader sends them ($history? and $arresult?). */
class LibreReaderImportTests {
    private val warsaw = ZoneId.of("Europe/Warsaw")
    private val tokyo = ZoneId.of("Asia/Tokyo")

    private fun time(t: LocalDateTime) = listOf(t.monthValue, t.dayOfMonth, t.year - 2000, t.hour, t.minute, t.second).map(Int::toString)

    private fun history(rid: Int, t: LocalDateTime, mgdl: Int, error: Int = 0): List<String> =
        listOf(rid.toString(), "1") + time(t) + listOf("0", "0", "0", "0", "0", mgdl.toString(), "0", error.toString())

    private fun event(
        rid: Int, t: LocalDateTime, kind: Int = 1, mgdl: Int = 0,
        rapid: Int? = null, long: Int? = null, carbs: Int? = null,
        exercise: Boolean = false, note: String? = null,
    ): List<String> {
        val r = MutableList(47) { "0" }
        r[0] = rid.toString(); r[1] = "2"
        time(t).forEachIndexed { i, v -> r[2 + i] = v }
        r[9] = kind.toString(); r[12] = mgdl.toString()
        if (exercise) r[15] = "1"
        if (rapid != null) { r[17] = "1"; r[38] = "7"; r[46] = (rapid * 2).toString() }
        if (long != null) { r[18] = "1"; r[23] = (long * 2).toString() }
        if (carbs != null) { r[25] = "1"; r[26] = carbs.toString() }
        if (note != null) { r[19] = "1"; r[32] = "\"$note\"" }
        return r
    }

    private val t0 = LocalDateTime.of(2026, 3, 1, 12, 30, 41)

    @Test
    fun parsesHistoryScansStripsDosesMealsAndNotes() {
        val records = LibreReaderParser.parse(
            listOf(history(1, t0, 110), history(2, t0.plusMinutes(15), 0), history(3, t0.plusMinutes(30), 120, error = 1)),
            listOf(
                event(10, t0.plusMinutes(5), kind = 2, mgdl = 115),
                event(11, t0.plusMinutes(6), kind = 0, mgdl = 140),
                event(12, t0.plusMinutes(7), rapid = 4, carbs = 30, exercise = true, note = "pizza"),
                event(13, t0.plusMinutes(8), long = 12),
            ),
        )
        assertEquals(listOf(1, 10, 11, 12, 12, 12, 13), records.map { it.rid })
        assertEquals(listOf(0, 1, 2, 4, 5, 6, 4), records.map { it.type })
        assertEquals(4.0, records.first { it.rid == 12 && it.type == 4 }.rapidInsulin)
        assertEquals(30, records.first { it.type == 5 }.carbsG)
        assertEquals("pizza", records.first { it.type == 6 }.notes)
        assertEquals(12.0, records.last().longInsulin)
    }

    @Test
    fun identitiesFollowTheReaderClockNotThePhoneZone() {
        val records = listOf(ReaderRecord(7, t0, 4, rapidInsulin = 2.0))
        val here = ReaderImportPlan.items("R1", records, warsaw).single()
        val away = ReaderImportPlan.items("R1", records, tokyo).single()
        assertEquals("libre-reader:R1:7:202603011230:rapid", here.recordId)
        assertEquals(here.recordId, away.recordId)
        assertNotEquals(here.timeMs, away.timeMs)
        assertEquals(0L, here.timeMs % 60_000L)
    }

    @Test
    fun marksTakeOnlyNewerRecordsUntilTheReaderIsReset() {
        val records = (1..5).map { ReaderRecord(it, t0.plusMinutes(15L * it), 0, glucose = 100 + it) }
        val mark = ReaderImportPlan.markOf(records.take(3))!!
        assertEquals(records, ReaderImportPlan.fresh(records, null))
        assertEquals(listOf(4, 5), ReaderImportPlan.fresh(records, mark).map { it.rid })
        assertEquals(records, ReaderImportPlan.fresh(records, ReaderMark(99, mark.localMinute)))
        assertEquals(records, ReaderImportPlan.fresh(records, mark.copy(localMinute = "202001010000")))
    }

    @Test
    fun aMissingMarkWithOlderNumbersLeftIsAReset() {
        // A reset reader past the old mark, whose record at that number did not parse.
        val reset = (1..150).filter { it != 100 }.map { ReaderRecord(it, t0.plusMinutes(15L * it), 0, glucose = 120) }
        assertEquals(reset, ReaderImportPlan.fresh(reset, ReaderMark(100, "202001010000")))
        // The mark only scrolled out of the reader's memory: everything left is newer.
        val scrolled = (120..150).map { ReaderRecord(it, t0.plusMinutes(15L * it), 0, glucose = 120) }
        assertEquals(scrolled, ReaderImportPlan.fresh(scrolled, ReaderMark(100, "202001010000")))
    }

    @Test
    fun aReplyEndsOnlyAfterItsClosingLine() {
        assertFalse(FreeStyleHidSession.replyEnded("CKSM:00000000\r\nCMD OK"))
        assertFalse(FreeStyleHidSession.replyEnded("CKSM:00000000\r\nCMD OK\r"))
        assertTrue(FreeStyleHidSession.replyEnded("CKSM:00000000\r\nCMD OK\r\n"))
        assertTrue(FreeStyleHidSession.replyEnded("CKSM:00000000\r\nCMD Fail!\r\n"))
    }

    @Test
    fun aScanWinsOverAHistoricPointInTheSameMinute() {
        val records = listOf(
            ReaderRecord(1, t0, 0, glucose = 100),
            ReaderRecord(9, t0.withSecond(5), 1, glucose = 104),
            ReaderRecord(2, t0.plusMinutes(15), 0, glucose = 108),
            ReaderRecord(10, t0.plusMinutes(20), 2, glucose = 150),
        )
        assertEquals(listOf(104, 108), ReaderImportPlan.glucose(records, warsaw).map { it.second })
    }

    @Test
    fun oneReaderRowBecomesOneItemPerKindAndOneNote() {
        val records = listOf(
            ReaderRecord(3, t0, 4, rapidInsulin = 1.5),
            ReaderRecord(3, t0, 5, carbsG = 15),
            ReaderRecord(3, t0, 6, notes = "walk", exercise = true),
            ReaderRecord(3, t0, 4, longNoValue = true),
        )
        val items = ReaderImportPlan.items("R1", records, warsaw)
        assertEquals(listOf(ReaderItemKind.RAPID, ReaderItemKind.CARBS, ReaderItemKind.NOTE), items.map { it.kind })
        val note = items.last()
        assertEquals("walk", note.text)
        assertEquals(listOf(ReaderNoteFlag.LONG_NO_DOSE, ReaderNoteFlag.EXERCISE), note.flags)
        assertEquals(3, items.map { it.recordId }.distinct().size)
    }

    @Test
    fun aHandWrittenEntryIsProposedOnlyForTheSameAmountInsulinAndWindow() {
        val ms = ReaderImportPlan.epochMs(t0, warsaw)
        val items = listOf(
            ReaderItem("a", ReaderItemKind.RAPID, ms, 4.0),
            ReaderItem("b", ReaderItemKind.RAPID, ms + 60_000L, 4.0),
            ReaderItem("c", ReaderItemKind.LONG, ms, 12.0),
            ReaderItem("d", ReaderItemKind.CARBS, ms, 30.0),
            ReaderItem("e", ReaderItemKind.CARBS, ms + 3_600_000L, 45.0),
        )
        val written = listOf(
            HandWrittenEntry(1, true, ms + 50_000L, 4f, insulinPresetId = 10, rapidInsulin = true),
            HandWrittenEntry(2, true, ms, 12f, insulinPresetId = 10, rapidInsulin = true),
            HandWrittenEntry(3, false, ms + 5 * 60_000L, 30f, null),
            HandWrittenEntry(4, false, ms + 3_600_000L + ReaderImportPlan.MATCH_MS + 60_000L, 45f, null),
        )
        val matches = ReaderImportPlan.matches(items, written)
        // One entry stands for one dose: the nearer of two equal reader doses takes it.
        assertEquals(mapOf("b" to 1L, "d" to 3L), matches.mapValues { it.value.id })
        // Whichever rapid insulin it was written with, a long one is something else.
        val other = written.map { if (it.id == 2L) it.copy(insulinPresetId = 30, rapidInsulin = false) else it }
        assertEquals(mapOf("b" to 1L, "c" to 2L, "d" to 3L), ReaderImportPlan.matches(items, other).mapValues { it.value.id })
    }

    @Test
    fun aDoseAPenAlreadyLoggedIsPointedOutWhateverInsulinIsChosen() {
        val ms = ReaderImportPlan.epochMs(t0, warsaw)
        val items = listOf(ReaderItem("a", ReaderItemKind.RAPID, ms, 4.0))
        val pen = HandWrittenEntry(7, true, ms + 120_000L, 4f, insulinPresetId = 99, source = JournalEntrySource.PEN)
        val match = ReaderImportPlan.matches(items, listOf(pen))["a"]
        assertEquals(7L, match?.id)
        assertFalse(match!!.adoptable)
    }

    @Test
    fun failedAdoptionNeedsAnIndividualChoiceAndNeverSwitchesToAnotherEntry() {
        val ms = ReaderImportPlan.epochMs(t0, warsaw)
        val retry = ReaderItem("retry", ReaderItemKind.RAPID, ms, 2.0)
        val ordinary = ReaderItem("ordinary", ReaderItemKind.RAPID, ms, 3.0)
        val target = HandWrittenEntry(1L, true, ms, 2f, null)
        val alternative = HandWrittenEntry(2L, true, ms, 2f, null)
        val pending = mapOf(retry.recordId to target.id)

        assertEquals(setOf(ordinary.recordId), ReaderImportPlan.bulkSelectable(listOf(retry, ordinary), pending))
        assertEquals(
            target.id,
            ReaderImportPlan.matches(listOf(retry), listOf(alternative, target), pending)[retry.recordId]?.id,
        )

        val edited = target.copy(amount = 3f)
        // The edited row is not silently linked back to the reader dose, and cannot be stolen
        // by another automatic match while the original association is unresolved.
        assertTrue(ReaderImportPlan.matches(listOf(retry, ordinary), listOf(alternative, edited), pending).isEmpty())
        assertTrue(ReaderImportPlan.matches(listOf(retry), listOf(alternative), pending).isEmpty())
        assertEquals(edited.id, ReaderImportPlan.matches(listOf(ordinary), listOf(edited))[ordinary.recordId]?.id)
    }

    @Test
    fun aPenDoseOfTheOtherKindOfInsulinIsNoMatch() {
        val ms = ReaderImportPlan.epochMs(t0, warsaw)
        val items = listOf(ReaderItem("long", ReaderItemKind.LONG, ms + 5 * 60_000L, 4.0))
        val rapidPen = HandWrittenEntry(7, true, ms, 4f, insulinPresetId = 99, source = JournalEntrySource.PEN, rapidInsulin = true)
        assertTrue(ReaderImportPlan.matches(items, listOf(rapidPen)).isEmpty())
        val longPen = rapidPen.copy(rapidInsulin = false)
        assertEquals(7L, ReaderImportPlan.matches(items, listOf(longPen))["long"]?.id)
    }

    @Test
    fun anHourRepeatedAfterTheClockWentBackKeepsBothPasses() {
        // The last Sunday of October in Warsaw: 02:00-02:59 happens twice.
        val first = LocalDateTime.of(2026, 10, 25, 2, 30)
        val records = listOf(
            ReaderRecord(1, first, 0, glucose = 100),
            ReaderRecord(2, LocalDateTime.of(2026, 10, 25, 2, 45), 0, glucose = 110),
            ReaderRecord(3, first, 0, glucose = 120),
        )
        val glucose = ReaderImportPlan.glucose(records, warsaw)
        assertEquals(listOf(100, 110, 120), glucose.map { it.second })
        assertEquals(3_600_000L, glucose[2].first - glucose[0].first)
        // Records already imported still place the second pass when only it is new.
        val at = ReaderImportPlan.instants(records, warsaw)
        assertEquals(glucose[2].first, ReaderImportPlan.glucose(records.drop(2), warsaw, at).single().first)
    }

    @Test
    fun idsDoNotDependOnThePhoneLanguage() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("202603011405", ReaderImportPlan.localMinute(LocalDateTime.of(2026, 3, 1, 14, 5)))
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun aReaderThatOnlySendsKeepalivesIsGivenUp() {
        var clock = 0L
        val io = object : HidIo {
            override fun write(report: ByteArray) = Unit
            override fun read(timeoutMs: Int): ByteArray {
                clock += 1_000L
                return ByteArray(64).also { it[0] = FreeStyleHidSession.KEEPALIVE_RESPONSE.toByte() }
            }
        }
        val session = FreeStyleHidSession(io, replyDeadlineMs = 30_000L, now = { clock })
        try {
            session.readResponse()
            fail("expected the reply deadline to stop it")
        } catch (e: FreeStyleProtocolException) {
            assertTrue(clock in 30_000L..32_000L)
        }
    }
}
