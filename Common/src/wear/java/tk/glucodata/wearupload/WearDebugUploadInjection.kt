package tk.glucodata.wearupload

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject
import tk.glucodata.Applic
import tk.glucodata.Log

/**
 * Debug builds only: adb supplies the Nightscout upload credentials, because
 * the watch keyboard cannot reliably enter an address and token. The primary
 * path for real setups is [tk.glucodata.WearNightscoutCredentialSync]; this
 * helper exists for a watch that has no phone nearby yet.
 *
 * The primary path here is a request file: `run-as <package> sh -c 'cat >
 * files/debug-upload-request'` a one-line JSON `{"address":...,
 * "token":...}` and restart the app. Startup reads the file, saves the
 * settings, and deletes it only after they are stored — a failure keeps the
 * request and retries on the next start.
 *
 * A receiver is kept for senders on platforms where the system delivers
 * dynamic broadcasts; this One UI 17 watch does not deliver any `am
 * broadcast` to them. The receiver must be exported there — the system drops
 * broadcasts to not-exported dynamic receivers whenever the sending package
 * cannot be named, which is always the case for `am broadcast`
 * (`filterNonExportedComponents`, SourcePkg: null) — and `getSentFromUid`
 * then limits accepted senders to this app itself, the adb shell and root.
 *
 * Everything runs in the app process but must not touch the native settings
 * before initproc() ends: `Natives.getuseuploader()` crashed with SIGSEGV
 * there, both from an instrumentation helper and from a startup thread that
 * beat initproc (see Applic.nativesReady).
 */
internal object WearDebugUploadInjection {
    private const val LOG_ID = "WearDebugUploadInjection"
    const val ACTION_SAVE = "tk.glucodata.action.DEBUG_WEAR_UPLOAD_SAVE"
    const val ACTION_STATUS = "tk.glucodata.action.DEBUG_WEAR_UPLOAD_STATUS"
    internal const val EXTRA_ADDRESS = "address"
    internal const val EXTRA_TOKEN = "token"
    private const val REQUEST_FILE = "debug-upload-request"
    private const val NATIVE_WAIT_MS = 90_000L
    private const val NATIVE_POLL_MS = 250L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WearDebugUploadInjection").apply { isDaemon = true }
    }

    @JvmStatic
    fun register(context: Context) {
        val app = context.applicationContext
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        registerReceiver(app)
        executor.execute { runCatching { applyRequestFile(app) }.onFailure { Log.stack(LOG_ID, it) } }
        Log.i(LOG_ID, "registered debug upload injection")
    }

    private fun registerReceiver(app: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiveContext: Context, intent: Intent) {
                val sentFromUid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) sentFromUid else null
                if (!acceptsSender(sentFromUid)) {
                    Log.i(LOG_ID, "ignored intent from unaccepted sender uid=$sentFromUid")
                    return
                }
                // handle() may wait for the native settings; keep it off the
                // main thread and hold the broadcast open until it is done.
                val pending = goAsync()
                executor.execute {
                    try {
                        runCatching { handle(receiveContext.applicationContext, intent) }
                            .onFailure { Log.stack(LOG_ID, it) }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION_SAVE).apply { addAction(ACTION_STATUS) }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ContextCompat.RECEIVER_EXPORTED else ContextCompat.RECEIVER_NOT_EXPORTED
        ContextCompat.registerReceiver(app, receiver, filter, flags)
    }

    private fun applyRequestFile(context: Context) {
        val file = File(context.filesDir, REQUEST_FILE)
        if (!file.exists()) return
        // Deleted only after the settings are stored or the request is proven
        // unusable: a transient failure keeps it and retries on the next start.
        val text = runCatching { file.readText() }.getOrElse { error ->
            Log.stack(LOG_ID, error)
            return
        }
        val request = runCatching { JSONObject(text) }.getOrElse { error ->
            Log.stack(LOG_ID, error)
            file.delete()
            return
        }
        val (address, token) = parseSave(request.optString(EXTRA_ADDRESS, ""), request.optString(EXTRA_TOKEN, "")) ?: run {
            Log.i(LOG_ID, "request file ignored: empty address")
            file.delete()
            return
        }
        if (!awaitNativeSettings()) {
            Log.i(LOG_ID, "native settings never became ready; request file kept")
            return
        }
        val outcome = saveOrClassify(context, address, token)
        Log.i(LOG_ID, "request file outcome=$outcome")
        if (outcome != OUTCOME_RETRY) file.delete()
        if (outcome == OUTCOME_SAVED) logStatus(context, "saved from request file")
    }

    internal fun handle(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SAVE -> {
                val (address, token) = parseSave(intent.getStringExtra(EXTRA_ADDRESS), intent.getStringExtra(EXTRA_TOKEN))
                    ?: run {
                        Log.i(LOG_ID, "save ignored: empty address")
                        return
                    }
                if (!awaitNativeSettings()) {
                    Log.i(LOG_ID, "native settings never became ready; save dropped")
                    return
                }
                if (saveOrClassify(context, address, token) == OUTCOME_SAVED) logStatus(context, "saved")
            }
            ACTION_STATUS -> logStatus(context, "status")
        }
    }

    private const val OUTCOME_SAVED = "saved"
    private const val OUTCOME_RETRY = "retry"
    private const val OUTCOME_REJECTED = "rejected"

    private fun saveOrClassify(context: Context, address: String, token: String): String =
        try {
            WearNightscoutUploader.saveSettings(context, address, token)
            OUTCOME_SAVED
        } catch (error: Exception) {
            Log.stack(LOG_ID, error)
            // A retry with the same payload cannot succeed once the uploader or
            // the payload itself is the reason; only transient failures retry.
            if (isDeterministicRejection(error)) OUTCOME_REJECTED else OUTCOME_RETRY
        }

    /** True when the reason is the payload or the native uploader, not a transient failure. */
    internal fun isDeterministicRejection(error: Throwable): Boolean =
        error is WearNightscoutUploader.PendingOnPreviousServer ||
            error is WearNightscoutUploader.NativeUploaderEnabled ||
            error is WearUploadConfig.InvalidAddress ||
            error is WearUploadConfig.InvalidToken

    /**
     * Natives settings accessors crash the process before initproc() ends;
     * the injection thread starts during onCreate and can beat it (see
     * Applic.nativesReady).
     */
    private fun awaitNativeSettings(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + NATIVE_WAIT_MS
        while (!Applic.nativesReady()) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            Thread.sleep(NATIVE_POLL_MS)
        }
        return true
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
