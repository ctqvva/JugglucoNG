package tk.glucodata.ui.stats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.util.displayUiLocale
import tk.glucodata.ui.util.formatUiPercent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * How the last complete day went, in one encouraging word. The thresholds are the
 * consensus ones the rest of this screen already uses: 70 % time in range is the
 * target for most adults, and a day under half in range is a hard day, not a failure.
 */
enum class DailyVerdict {
    GREAT,
    GOOD,
    STEADY,
    TOUGH
}

enum class DailyChallengeKind {
    /** The last complete day reached 70 % time in range. */
    DAY_IN_RANGE,

    /** Three complete days in a row at 70 % time in range or better. */
    THREE_GOOD_DAYS,

    /** Seven complete days in a row without a low episode. */
    WEEK_WITHOUT_HYPO
}

data class DailyChallenge(
    val kind: DailyChallengeKind,
    val achieved: Boolean,
    val current: Int,
    val target: Int
)

data class DailySummary(
    val day: DayBreakdown,
    val hypoEpisodes: Int,
    val verdict: DailyVerdict,
    val challenges: List<DailyChallenge>
)

/** A day only counts once it is over and the sensor actually saw most of it. */
internal const val DAILY_SUMMARY_MIN_COVERAGE_PERCENT = 50f

/**
 * "A week without lows" is a claim about absence, so it needs more of the day
 * seen than the card itself does: below this coverage a low could hide in the
 * unrecorded part. 85 % is the coverage the metrics card already treats as good.
 */
internal const val DAILY_SUMMARY_NO_HYPO_MIN_COVERAGE_PERCENT = 85f
internal const val DAILY_SUMMARY_TARGET_TIR_PERCENT = 70f
internal const val DAILY_SUMMARY_GREAT_TIR_PERCENT = 80f

/**
 * The summary card's whole input, derived from the day rows and episodes the
 * statistics screen already computed for the selected window. Nothing is stored,
 * nothing leaves the phone, and a window that contains no complete day simply
 * has no card.
 */
internal fun buildDailySummary(
    days: List<DayBreakdown>,
    episodes: List<GlucoseEpisode>,
    today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault()
): DailySummary? {
    val complete = days
        .filter { it.date.isBefore(today) && it.coveragePercent >= DAILY_SUMMARY_MIN_COVERAGE_PERCENT }
        .sortedBy { it.date }
    val last = complete.lastOrNull() ?: return null

    // An episode counts for every day it overlaps, not only the day it started:
    // a low from 23:40 to 00:20 is a low on both days, and the second day must
    // not read as low-free.
    val lowEpisodes = episodes.filter { it.kind == EpisodeKind.LOW }
    val hypoDays = lowEpisodes.flatMap { episode ->
        val first = Instant.ofEpochMilli(episode.startMillis).atZone(zone).toLocalDate()
        // Ending exactly at midnight does not reach into the next day.
        val lastTouched = Instant.ofEpochMilli(maxOf(episode.startMillis, episode.endMillis - 1))
            .atZone(zone).toLocalDate()
        generateSequence(first) { it.plusDays(1) }.takeWhile { !it.isAfter(lastTouched) }
    }.toSet()
    val hypoEpisodes = if (last.date in hypoDays) {
        lowEpisodes.count { episode ->
            val dayStart = last.date.atStartOfDay(zone).toInstant().toEpochMilli()
            val dayEnd = last.date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            episode.startMillis < dayEnd && episode.endMillis > dayStart
        }
    } else {
        0
    }

    val verdict = when {
        last.tir.inRangePercent >= DAILY_SUMMARY_GREAT_TIR_PERCENT && hypoEpisodes == 0 ->
            DailyVerdict.GREAT
        last.tir.inRangePercent >= DAILY_SUMMARY_TARGET_TIR_PERCENT -> DailyVerdict.GOOD
        last.tir.inRangePercent >= 50f -> DailyVerdict.STEADY
        else -> DailyVerdict.TOUGH
    }

    val goodDayStreak = trailingStreak(complete) {
        it.tir.inRangePercent >= DAILY_SUMMARY_TARGET_TIR_PERCENT
    }
    val noHypoStreak = trailingStreak(complete) {
        it.date !in hypoDays && it.coveragePercent >= DAILY_SUMMARY_NO_HYPO_MIN_COVERAGE_PERCENT
    }

    return DailySummary(
        day = last,
        hypoEpisodes = hypoEpisodes,
        verdict = verdict,
        challenges = listOf(
            DailyChallenge(
                kind = DailyChallengeKind.DAY_IN_RANGE,
                achieved = last.tir.inRangePercent >= DAILY_SUMMARY_TARGET_TIR_PERCENT,
                current = last.tir.inRangePercent.toInt(),
                target = DAILY_SUMMARY_TARGET_TIR_PERCENT.toInt()
            ),
            DailyChallenge(
                kind = DailyChallengeKind.THREE_GOOD_DAYS,
                achieved = goodDayStreak >= 3,
                current = goodDayStreak.coerceAtMost(3),
                target = 3
            ),
            DailyChallenge(
                kind = DailyChallengeKind.WEEK_WITHOUT_HYPO,
                achieved = noHypoStreak >= 7,
                current = noHypoStreak.coerceAtMost(7),
                target = 7
            )
        )
    )
}

/**
 * Consecutive calendar days ending at the last complete day that satisfy
 * [predicate]. A missing day breaks the streak: a gap in the record is not
 * evidence the challenge was met.
 */
private fun trailingStreak(days: List<DayBreakdown>, predicate: (DayBreakdown) -> Boolean): Int {
    var streak = 0
    var expected: LocalDate? = null
    for (day in days.asReversed()) {
        if (expected != null && day.date != expected) break
        if (!predicate(day)) break
        streak++
        expected = day.date.minusDays(1)
    }
    return streak
}

/**
 * Yesterday at a glance, plus the small challenges that turn the numbers into
 * something to aim at. Display only: it reads the same summary the other cards
 * read, changes no setting and gives no dosing advice.
 */
@Composable
internal fun DailySummaryCard(summary: StatsSummary, unit: GlucoseUnit) {
    val daily = buildDailySummary(summary.days, summary.episodes) ?: return
    val day = daily.day
    val dateText = day.date.format(
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(displayUiLocale())
    )
    val verdictResId = when (daily.verdict) {
        DailyVerdict.GREAT -> R.string.stats_daily_verdict_great
        DailyVerdict.GOOD -> R.string.stats_daily_verdict_good
        DailyVerdict.STEADY -> R.string.stats_daily_verdict_steady
        DailyVerdict.TOUGH -> R.string.stats_daily_verdict_tough
    }

    Card(
        shape = StatsCardShape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.stats_card_daily_summary),
                style = MaterialTheme.typography.headlineSmallEmphasized
            )
            Text(
                text = dateText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(verdictResId),
                style = MaterialTheme.typography.titleMedium,
                // Only a day that met the target earns the in-range colour; a
                // steady or tough day is stated plainly, not celebrated in green.
                color = when (daily.verdict) {
                    DailyVerdict.GREAT, DailyVerdict.GOOD -> TirInRangeColor
                    DailyVerdict.STEADY, DailyVerdict.TOUGH ->
                        MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Two rows of two: four metrics in one row squeeze each other on a
            // narrow phone or with long translated labels.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                DailySummaryMetric(
                    label = stringResource(R.string.time_in_range),
                    value = formatUiPercent(day.tir.inRangePercent),
                    modifier = Modifier.weight(1f)
                )
                DailySummaryMetric(
                    label = stringResource(R.string.average_glucose),
                    value = formatMgDl(day.averageMgDl, unit),
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                DailySummaryMetric(
                    label = stringResource(R.string.stats_daily_min_max),
                    value = "${formatMgDl(day.minMgDl, unit)}–${formatMgDl(day.maxMgDl, unit)}",
                    modifier = Modifier.weight(1f)
                )
                DailySummaryMetric(
                    label = stringResource(R.string.stats_daily_hypo_episodes),
                    value = daily.hypoEpisodes.toString(),
                    modifier = Modifier.weight(1f)
                )
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)
            )

            Text(
                text = stringResource(R.string.stats_daily_challenges),
                style = MaterialTheme.typography.titleMedium
            )
            daily.challenges.forEach { challenge ->
                DailyChallengeRow(challenge)
            }
        }
    }
}

@Composable
private fun DailySummaryMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun DailyChallengeRow(challenge: DailyChallenge) {
    val labelResId = when (challenge.kind) {
        DailyChallengeKind.DAY_IN_RANGE -> R.string.stats_challenge_day_in_range
        DailyChallengeKind.THREE_GOOD_DAYS -> R.string.stats_challenge_three_good_days
        DailyChallengeKind.WEEK_WITHOUT_HYPO -> R.string.stats_challenge_week_without_hypo
    }
    val progress = if (challenge.kind == DailyChallengeKind.DAY_IN_RANGE) {
        formatUiPercent(challenge.current.toFloat())
    } else {
        stringResource(
            R.string.stats_challenge_progress,
            challenge.current,
            challenge.target
        )
    }
    val contentColor = if (challenge.achieved) {
        TirInRangeColor
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(labelResId),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = progress,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = contentColor
        )
    }
}
