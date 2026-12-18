package tk.glucodata.ui.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * The daily summary card's arithmetic, on invented days. The card exists to
 * encourage, so the tests pin down that it never celebrates a day the sensor
 * barely saw, never counts today as finished, and never lets a gap in the
 * record pass as a streak.
 */
class StatsDailySummaryTests {

    private val zone: ZoneId = ZoneId.of("Europe/Bratislava")
    private val today: LocalDate = LocalDate.of(2026, 12, 18)

    private fun day(
        daysAgo: Long,
        inRangePercent: Float,
        coveragePercent: Float = 95f
    ): DayBreakdown = DayBreakdown(
        date = today.minusDays(daysAgo),
        averageMgDl = 130f,
        minMgDl = 80f,
        maxMgDl = 190f,
        tir = TimeInRangeBreakdown(inRangePercent = inRangePercent),
        readingCount = 270,
        coveragePercent = coveragePercent
    )

    private fun lowEpisode(daysAgo: Long): GlucoseEpisode {
        val start = today.minusDays(daysAgo).atTime(3, 0).atZone(zone).toInstant().toEpochMilli()
        return GlucoseEpisode(
            kind = EpisodeKind.LOW,
            startMillis = start,
            endMillis = start + 30 * 60_000L,
            durationMinutes = 30,
            extremeMgDl = 62f,
            severe = false
        )
    }

    @Test
    fun noCompleteDayMeansNoCard() {
        assertNull(buildDailySummary(emptyList(), emptyList(), today, zone))
        // Today is not finished yet, however good it looks so far.
        assertNull(buildDailySummary(listOf(day(0, 90f)), emptyList(), today, zone))
        // A day the sensor barely saw is not a day to judge.
        assertNull(
            buildDailySummary(listOf(day(1, 90f, coveragePercent = 20f)), emptyList(), today, zone)
        )
    }

    @Test
    fun greatDayNeedsHighTimeInRangeAndNoLows() {
        val summary = buildDailySummary(listOf(day(1, 85f)), emptyList(), today, zone)!!
        assertEquals(DailyVerdict.GREAT, summary.verdict)
        assertEquals(0, summary.hypoEpisodes)
        assertTrue(summary.challenges.first { it.kind == DailyChallengeKind.DAY_IN_RANGE }.achieved)

        val withLow = buildDailySummary(listOf(day(1, 85f)), listOf(lowEpisode(1)), today, zone)!!
        assertEquals(DailyVerdict.GOOD, withLow.verdict)
        assertEquals(1, withLow.hypoEpisodes)
    }

    @Test
    fun verdictBandsFollowTimeInRange() {
        assertEquals(
            DailyVerdict.GOOD,
            buildDailySummary(listOf(day(1, 70f)), emptyList(), today, zone)!!.verdict
        )
        assertEquals(
            DailyVerdict.STEADY,
            buildDailySummary(listOf(day(1, 55f)), emptyList(), today, zone)!!.verdict
        )
        assertEquals(
            DailyVerdict.TOUGH,
            buildDailySummary(listOf(day(1, 40f)), emptyList(), today, zone)!!.verdict
        )
    }

    @Test
    fun threeGoodDaysChallengeCountsTheTrailingStreak() {
        val days = listOf(day(4, 60f), day(3, 75f), day(2, 80f), day(1, 72f))
        val challenge = buildDailySummary(days, emptyList(), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.THREE_GOOD_DAYS }
        assertTrue(challenge.achieved)
        assertEquals(3, challenge.current)

        val broken = listOf(day(3, 75f), day(2, 65f), day(1, 80f))
        val brokenChallenge = buildDailySummary(broken, emptyList(), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.THREE_GOOD_DAYS }
        assertFalse(brokenChallenge.achieved)
        assertEquals(1, brokenChallenge.current)
    }

    @Test
    fun aMissingDayBreaksTheStreak() {
        // Day 2 is absent from the record: two good days with a hole between
        // them are not three good days in a row.
        val days = listOf(day(3, 80f), day(1, 80f))
        val challenge = buildDailySummary(days, emptyList(), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.THREE_GOOD_DAYS }
        assertFalse(challenge.achieved)
        assertEquals(1, challenge.current)
    }

    @Test
    fun weekWithoutHypoChallengeResetsOnALow() {
        val days = (7L downTo 1L).map { day(it, 75f) }
        val challenge = buildDailySummary(days, emptyList(), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.WEEK_WITHOUT_HYPO }
        assertTrue(challenge.achieved)
        assertEquals(7, challenge.current)

        val withLow = buildDailySummary(days, listOf(lowEpisode(2)), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.WEEK_WITHOUT_HYPO }
        assertFalse(withLow.achieved)
        assertEquals(1, withLow.current)
    }

    @Test
    fun theMostRecentCompleteDayIsSummarised() {
        val days = listOf(day(3, 90f), day(1, 60f), day(0, 95f))
        val summary = buildDailySummary(days, emptyList(), today, zone)!!
        assertEquals(today.minusDays(1), summary.day.date)
    }
}
