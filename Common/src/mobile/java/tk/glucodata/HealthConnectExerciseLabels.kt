package tk.glucodata

import android.content.Context
import androidx.health.connect.client.records.ExerciseSessionRecord

internal const val LEGACY_HEALTH_CONNECT_EXERCISE_TITLE = "Health activity"

internal fun ExerciseSessionRecord.healthConnectExerciseTitle(context: Context): String =
    title?.trim()?.takeIf(String::isNotEmpty) ?: context.getString(healthConnectExerciseLabel(exerciseType))

internal fun healthConnectExerciseLabel(type: Int): Int = when (type) {
    ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> R.string.activity_ribbon_walking
    ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL ->
        R.string.activity_ribbon_running
    ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY ->
        R.string.activity_ribbon_cycling
    ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER, ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL ->
        R.string.activity_ribbon_swimming
    ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING ->
        R.string.activity_ribbon_strength
    else -> R.string.activity_ribbon_workout
}
