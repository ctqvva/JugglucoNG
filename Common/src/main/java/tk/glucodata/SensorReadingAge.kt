package tk.glucodata

import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.DateUtils

enum class SensorReadingAgeUnit {
    SECONDS, MINUTES, HOURS, DAYS
}

data class SensorReadingAge(
    val amount: Int,
    val unit: SensorReadingAgeUnit,
    val remainder: Int = 0
) {
    fun format(context: Context): String {
        val formatter = MeasureFormat.getInstance(
            context.resources.configuration.locales[0], MeasureFormat.FormatWidth.NARROW
        )
        val leading = Measure(amount, when (unit) {
            SensorReadingAgeUnit.SECONDS -> MeasureUnit.SECOND
            SensorReadingAgeUnit.MINUTES -> MeasureUnit.MINUTE
            SensorReadingAgeUnit.HOURS -> MeasureUnit.HOUR
            SensorReadingAgeUnit.DAYS -> MeasureUnit.DAY
        })
        val following = when (unit) {
            SensorReadingAgeUnit.DAYS -> MeasureUnit.HOUR
            SensorReadingAgeUnit.HOURS -> MeasureUnit.MINUTE
            else -> null
        }
        return if (following != null && remainder > 0) {
            formatter.formatMeasures(leading, Measure(remainder, following))
        } else {
            formatter.formatMeasures(leading)
        }
    }

    companion object {
        @JvmStatic
        fun format(context: Context, readingMillis: Long): String =
            sensorReadingAge(System.currentTimeMillis(), readingMillis).format(context)

        /** An absolute last-reading time for surfaces without an ongoing clock. */
        fun formatTimestamp(context: Context, readingMillis: Long): String {
            val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
            return DateUtils.formatDateTime(context, readingMillis, flags)
        }

        @JvmStatic
        fun timestampStatus(context: Context, readingMillis: Long): String =
            if (readingMillis > 0L) {
                "${context.getString(R.string.nonewvalue).trimEnd()} ${formatTimestamp(context, readingMillis)}"
            } else {
                context.getString(R.string.no_data_available)
            }

        @JvmStatic
        fun unavailableStatus(context: Context, readingMillis: Long): String =
            if (readingMillis > 0L) {
                context.getString(R.string.status_no_new_value_for_duration, format(context, readingMillis))
            } else {
                context.getString(R.string.no_data_available)
            }
    }
}

fun sensorReadingAge(nowMillis: Long, readingMillis: Long): SensorReadingAge {
    val seconds = ((nowMillis - readingMillis).coerceAtLeast(0L) / 1000L)
    val minutes = seconds / 60
    val hours = minutes / 60
    val days = hours / 24
    return when {
        days > 0 -> SensorReadingAge(days.toInt(), SensorReadingAgeUnit.DAYS, (hours % 24).toInt())
        hours > 0 -> SensorReadingAge(hours.toInt(), SensorReadingAgeUnit.HOURS, (minutes % 60).toInt())
        minutes > 0 -> SensorReadingAge(minutes.toInt(), SensorReadingAgeUnit.MINUTES)
        else -> SensorReadingAge(seconds.toInt(), SensorReadingAgeUnit.SECONDS)
    }
}

fun nextSensorReadingAgeDelay(nowMillis: Long, readingMillis: Long): Long {
    val age = (nowMillis - readingMillis).coerceAtLeast(0L)
    val step = when {
        age < 60_000L -> 1_000L
        age < 86_400_000L -> 60_000L
        else -> 3_600_000L
    }
    return step - age % step
}
