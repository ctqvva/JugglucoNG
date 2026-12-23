package tk.glucodata.update

import android.content.Context
import androidx.annotation.Keep
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Periodic background update check.
 *
 * Metadata only — the worker never downloads an APK and never starts an installer. A CGM app
 * popping up a system install dialog on its own, while a sensor session is running, would be a
 * genuinely bad outcome; the worker's whole job is to make the card in Settings already know the
 * answer by the time the user looks.
 */
@Keep
class AppUpdateCheckWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext
        if (!UpdateEligibility.isSupported(context)) return Result.success()
        val source = AppUpdateSettings.updateSource(context)
        if (!AppUpdateSettings.isAutoCheckEnabled(context, source)) return Result.success()

        val result = UpdateSourceClient.check(source)
        AppUpdateSettings.recordCheck(context, result, System.currentTimeMillis())
        AppUpdateController.refreshFromSettings(context)

        // A transient network failure just waits for the next scheduled run; retrying would burn the
        // anonymous GitHub API quota that the manual "Check now" button also draws on.
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "app_update_check"

        fun schedule(context: Context, intervalHours: Int) {
            val request = PeriodicWorkRequest.Builder(
                AppUpdateCheckWorker::class.java,
                intervalHours.toLong(), TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setInitialDelay(intervalHours.toLong(), TimeUnit.HOURS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request
                )
            }
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
            }
        }
    }
}
