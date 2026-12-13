package tk.glucodata.data.prediction

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.launch
import tk.glucodata.DataSmoothing
import tk.glucodata.Log
import tk.glucodata.MessageSender
import tk.glucodata.WearCalibrationPayload
import tk.glucodata.settings.SettingsRegistry

object WearForecastTransport {
    @Volatile
    private var provider: ((WearForecastAnchor) -> WearForecastLines)? = null

    internal fun register(calculate: (WearForecastAnchor) -> WearForecastLines) {
        provider = calculate
    }

    internal fun respond(data: ByteArray): Task<ByteArray> {
        val anchor = WearForecast.decodeRequest(data) ?: return Tasks.forResult(byteArrayOf())
        val calculate = provider ?: return Tasks.forResult(byteArrayOf())
        val result = TaskCompletionSource<ByteArray>()
        MessageSender.scope.launch {
            val reply = runCatching { WearForecast.encodeReply(anchor, calculate(anchor)) }
                .onFailure { Log.stack("WearForecast", "phone forecast", it) }
                .getOrDefault(byteArrayOf())
            result.setResult(reply)
        }
        return result.task
    }

    internal fun calibrationKey(payload: WearCalibrationPayload): Long {
        // Transport revisions tick even for identical calibration resends. Compare the
        // fit's content instead, independent of the spelling of an already matched ID.
        val bytes = WearCalibrationPayload.encode(payload.copy(sensorId = "", revision = 0))
        return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(bytes)).long
    }

    internal fun displaySettingsKey(context: Context): Int {
        val prefs = context.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE)
        return intArrayOf(
            DataSmoothing.graphSmoothingMinutes(context),
            DataSmoothing.graphCollapseMinutes(context),
            SettingsRegistry.PREDICTION_ENABLED.readBool(prefs).hashCode(),
            SettingsRegistry.PREDICTION_HORIZON.readIntClamped(prefs),
            SettingsRegistry.PREDICTION_TREND_MOMENTUM.readBool(prefs).hashCode(),
            SettingsRegistry.PREDICTION_CARB_RATIO.readFloatClamped(prefs).toBits(),
            SettingsRegistry.PREDICTION_INSULIN_SENSITIVITY.readFloatClamped(prefs).toBits(),
            SettingsRegistry.PREDICTION_CARB_ABSORPTION.readFloatClamped(prefs).toBits(),
        ).contentHashCode()
    }
}
