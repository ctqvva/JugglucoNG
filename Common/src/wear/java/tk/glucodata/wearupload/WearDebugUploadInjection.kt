package tk.glucodata.wearupload

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import tk.glucodata.Log

/**
 * Debug builds only: adb supplies the Nightscout upload credentials, because the
 * watch keyboard cannot reliably enter an address and token.
 *
 * The receiver lives in the already-started app process, so native settings are
 * initialized when it runs; an instrumentation-driven helper process crashed in
 * `Natives.getuseuploader()` before that initialization.
 *
 * The receiver must be exported: on Android 17 the system drops broadcasts to
 * not-exported dynamic receivers whenever it cannot name the sending package,
 * and an `am broadcast` process has none (`filterNonExportedComponents`,
 * SourcePkg: null), even when run-as makes the uid match. Exporting it admits
 * other apps, so onReceive rejects any sender except this app itself and the
 * adb shell/root uids. On older platforms, where the sender cannot be checked,
 * the receiver stays not exported and adb injection is simply unavailable.
 */
internal object WearDebugUploadInjection {
    private const val LOG_ID = "WearDebugUploadInjection"
    const val ACTION_SAVE = "tk.glucodata.action.DEBUG_WEAR_UPLOAD_SAVE"
    const val ACTION_STATUS = "tk.glucodata.action.DEBUG_WEAR_UPLOAD_STATUS"
    internal const val EXTRA_ADDRESS = "address"
    internal const val EXTRA_TOKEN = "token"

    @JvmStatic
    fun register(context: Context) {
        val app = context.applicationContext
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiveContext: Context, intent: Intent) {
                val sentFromUid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) sentFromUid else null
                if (!acceptsSender(sentFromUid)) {
                    Log.i(LOG_ID, "ignored intent from unaccepted sender uid=$sentFromUid")
                    return
                }
                runCatching { handle(receiveContext.applicationContext, intent) }
                    .onFailure { Log.stack(LOG_ID, it) }
            }
        }
        val filter = IntentFilter(ACTION_SAVE).apply { addAction(ACTION_STATUS) }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ContextCompat.RECEIVER_EXPORTED else ContextCompat.RECEIVER_NOT_EXPORTED
        ContextCompat.registerReceiver(app, receiver, filter, flags)
        Log.i(LOG_ID, "registered debug upload actions (exported=${flags == ContextCompat.RECEIVER_EXPORTED})")
    }

    internal fun handle(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SAVE -> {
                val (address, token) = parseSave(intent.getStringExtra(EXTRA_ADDRESS), intent.getStringExtra(EXTRA_TOKEN))
                    ?: run {
                        Log.i(LOG_ID, "save ignored: empty address")
                        return
                    }
                WearNightscoutUploader.saveSettings(context, address, token)
                logStatus(context, "saved")
            }
            ACTION_STATUS -> logStatus(context, "status")
        }
    }

    /**
     * The sender cannot be named on platforms without getSentFromUid; there the
     * not-exported registration is the only gate and this returns false.
     */
    internal fun acceptsSender(sentFromUid: Int?): Boolean {
        if (sentFromUid == null) return false
        return sentFromUid == Process.myUid() || sentFromUid == Process.SHELL_UID || sentFromUid == 0
    }

    /** The token may be empty to keep a saved token; the address may not. */
    internal fun parseSave(rawAddress: String?, rawToken: String?): Pair<String, String>? {
        val address = rawAddress?.trim().orEmpty()
        if (address.isEmpty()) return null
        return address to rawToken?.trim().orEmpty()
    }

    private fun logStatus(context: Context, prefix: String) {
        val status = WearNightscoutUploader.readStatus(context)
        Log.i(
            LOG_ID,
            "$prefix active=${status.active} pending=${status.pending} code=${status.code} " +
                "sentMs=${status.sentMs} nativeUploader=${status.code == -4}",
        )
    }
}
