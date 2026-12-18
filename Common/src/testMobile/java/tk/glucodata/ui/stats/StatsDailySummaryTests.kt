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

    private fun lowEpisodeAcrossMidnight(): GlucoseEpisode {
        // 23:40 yesterday to 00:20 today-minus-one's next day: starts two days
        // ago, ends on the most recent complete day.
        val start = today.minusDays(2).atTime(23, 40).atZone(zone).toInstant().toEpochMilli()
        return GlucoseEpisode(
            kind = EpisodeKind.LOW,
            startMillis = start,
            endMillis = start + 40 * 60_000L,
            durationMinutes = 40,
            extremeMgDl = 62f,
            severe = false
        )
    }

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
    fun aLowAcrossMidnightCountsOnBothDays() {
        // The episode starts two days ago and ends on the summarised day, so
        // that day has a low and cannot be a great day.
        val summary = buildDailySummary(
            listOf(day(2, 85f), day(1, 85f)),
            listOf(lowEpisodeAcrossMidnight()),
            today,
            zone
        )!!
        assertEquals(1, summary.hypoEpisodes)
        assertEquals(DailyVerdict.GOOD, summary.verdict)

        // And it breaks the week-without-lows streak even though it started
        // before the seven summarised days.
        val days = (7L downTo 1L).map { day(it, 75f) }
        val overnight = GlucoseEpisode(
            kind = EpisodeKind.LOW,
            startMillis = today.minusDays(8).atTime(23, 40).atZone(zone)
                .toInstant().toEpochMilli(),
            endMillis = today.minusDays(7).atTime(0, 20).atZone(zone)
                .toInstant().toEpochMilli(),
            durationMinutes = 40,
            extremeMgDl = 62f,
            severe = false
        )
        val challenge = buildDailySummary(days, listOf(overnight), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.WEEK_WITHOUT_HYPO }
        assertFalse(challenge.achieved)
        assertEquals(6, challenge.current)
    }

    @Test
    fun aPartlyRecordedDayDoesNotProveAWeekWithoutLows() {
        // 60 % coverage is enough for the card, but a low could hide in the
        // unrecorded part, so those days do not build the no-hypo streak.
        val days = (7L downTo 1L).map { day(it, 75f, coveragePercent = 60f) }
        val challenge = buildDailySummary(days, emptyList(), today, zone)!!
            .challenges.first { it.kind == DailyChallengeKind.WEEK_WITHOUT_HYPO }
        assertFalse(challenge.achieved)
        assertEquals(0, challenge.current)
    }

    @Test
    fun aNewCardJoinsASavedLayoutBelowTheOverview() {
        // A layout saved before the daily summary existed, rearranged by hand.
        val stored = listOf(
            StatsCard.OVERVIEW,
            StatsCard.EPISODES,
            StatsCard.METRICS,
            StatsCard.PATTERNS,
            StatsCard.DAY_BY_DAY,
            StatsCard.RISK_INDEX,
            StatsCard.TEMPERATURE,
            StatsCard.INSIGHTS
        )
        val merged = StatsLayoutStore.mergeCardOrder(stored)
        assertEquals(StatsCard.DAILY_SUMMARY, merged[1])
        // The user's own arrangement is otherwise untouched.
        assertEquals(stored, merged - StatsCard.DAILY_SUMMARY)
        assertEquals(StatsCard.DEFAULT_ORDER, StatsLayoutStore.mergeCardOrder(emptyList()))
    }

    @Test
    fun theMostRecentCompleteDayIsSummarised() {
        val days = listOf(day(3, 90f), day(1, 60f), day(0, 95f))
        val summary = buildDailySummary(days, emptyList(), today, zone)!!
        assertEquals(today.minusDays(1), summary.day.date)
    }
}
