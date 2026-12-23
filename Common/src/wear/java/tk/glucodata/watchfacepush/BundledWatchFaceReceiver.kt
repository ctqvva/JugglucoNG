package tk.glucodata.watchfacepush

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.wear.watchfacepush.WatchFacePushManagerFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import tk.glucodata.Log
import tk.glucodata.R

/**
 * Keeps the bundled Watch Face Push face up to date.
 *
 * The system installs `assets/default_watchface.apk` when the app is
 * first installed and makes it available in the picker carousel, but
 * it does not replace it when the app is updated with a newer bundled
 * face. On [Intent.ACTION_MY_PACKAGE_REPLACED] this receiver compares
 * the installed face version with the bundled one and pushes the
 * update through Watch Face Push when the bundle is newer.
 *
 * The face is never set active here: choosing it stays with the user
 * in the system picker, exactly like a Play watch face.
 */
class BundledWatchFaceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // Watch Face Push exists on Wear OS 6 (API 36) and newer; on
        // older watches the legacy code-drawn face remains the option
        // and the bundled APK is simply never installed.
        if (Build.VERSION.SDK_INT < 36) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                updateBundledFace(context.applicationContext)
            } catch (e: Exception) {
                Log.i(TAG, "bundled watch face update failed: $e")
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun updateBundledFace(context: Context) {
        val facePackage = context.packageName + FACE_PACKAGE_SUFFIX
        val manager = WatchFacePushManagerFactory.createWatchFacePushManager(context)
        val installed = manager.listWatchFaces().installedWatchFaceDetails
            .firstOrNull { it.packageName == facePackage }
        if (installed != null && installed.versionCode >= BUNDLED_FACE_VERSION_CODE) {
            return
        }
        // The Push API takes a file descriptor, so the bundled APK is
        // copied out of assets first.
        val apkFile = File(context.cacheDir, "default_watchface.apk")
        context.assets.open("default_watchface.apk").use { input ->
            apkFile.outputStream().use { output -> input.copyTo(output) }
        }
        val token = context.getString(R.string.default_wf_token)
        ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            if (installed == null) {
                // No slot yet (for example the default face was removed
                // by the user): only re-add when a slot is free, never
                // evict another face.
                if (manager.listWatchFaces().remainingSlotCount > 0) {
                    manager.addWatchFace(fd, token)
                    Log.i(TAG, "bundled watch face added")
                }
            } else {
                manager.updateWatchFace(installed.slotId, fd, token)
                Log.i(TAG, "bundled watch face updated to $BUNDLED_FACE_VERSION_CODE")
            }
        }
    }

    companion object {
        private const val TAG = "WatchFacePush"
        private const val FACE_PACKAGE_SUFFIX = ".watchfacepush.glucose"

        // Must match versionCode in watchface/AndroidManifest.xml and
        // watchface/build.sh; scripts/tests/test_watchface.py checks.
        const val BUNDLED_FACE_VERSION_CODE = 19
    }
}
