package tk.glucodata.logic

import android.content.Context
import tk.glucodata.CustomAlertController
import tk.glucodata.LiveReadingLanes

/**
 * Wear has no custom-alert engine. Registering this keeps [tk.glucodata.CustomAlertAccess]
 * from treating every watch reading as a missing-controller failure.
 */
object WearCustomAlertController : CustomAlertController {
    override fun checkAndTrigger(
        context: Context,
        reading: LiveReadingLanes,
        rate: Float,
        timestampMillis: Long,
        sensorId: String?,
        sensorGen: Int,
    ) = Unit

    override fun dismissAlert(alertId: String) = Unit

    override fun snoozeAlert(alertId: String, snoozeMinutes: Int) = Unit

    override fun ignoreAlert(alertId: String) = Unit
}
