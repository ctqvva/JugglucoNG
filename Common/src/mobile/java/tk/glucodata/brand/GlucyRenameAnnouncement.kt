package tk.glucodata.brand

import android.content.Context
import tk.glucodata.BuildConfig

internal object GlucyRenameAnnouncement {
    private const val PREFS = "brand_announcements"
    private const val KEY_DISMISSED = "glucy_rename_dismissed"
    private const val LAST_RENAME_VERSION_CODE = 1034
    private const val DISPLAY_WINDOW_MS = 14L * 24L * 60L * 60L * 1000L

    internal fun isEligible(
        versionCode: Int,
        firstInstallAt: Long,
        lastUpdateAt: Long,
        now: Long,
        dismissed: Boolean,
    ): Boolean = !dismissed &&
        versionCode <= LAST_RENAME_VERSION_CODE &&
        firstInstallAt > 0L && lastUpdateAt > firstInstallAt &&
        now - lastUpdateAt in 0 until DISPLAY_WINDOW_MS

    fun shouldShow(context: Context): Boolean {
        if (BuildConfig.VERSION_CODE > LAST_RENAME_VERSION_CODE) return false
        val dismissed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DISMISSED, false)
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
            ?: return false
        return isEligible(
            BuildConfig.VERSION_CODE, info.firstInstallTime, info.lastUpdateTime,
            System.currentTimeMillis(), dismissed,
        )
    }

    fun dismiss(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DISMISSED, true).apply()
    }
}
