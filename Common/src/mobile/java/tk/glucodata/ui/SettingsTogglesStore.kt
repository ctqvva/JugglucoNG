package tk.glucodata.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import tk.glucodata.Applic
import tk.glucodata.HealthConnectActivitySync
import tk.glucodata.HealthConnectPauseSnapshot
import tk.glucodata.HealthConnectPermissionState
import tk.glucodata.HealthConnectStatus
import tk.glucodata.HealthConnection
import tk.glucodata.MainActivity
import tk.glucodata.Natives
import tk.glucodata.OutboundApiSettings
import tk.glucodata.SensorBluetooth
import tk.glucodata.XdripFollowerSend
import tk.glucodata.alerts.SensorHandoverRuntime

/**
 * Native and Health Connect state behind the dedicated Health Connect settings screen,
 * kept out of composable files (see ArchitectureGateTests).
 */
internal object HealthConnectSettings {
    private const val PREFS = "tk.glucodata_preferences"
    private const val PAUSED_SNAPSHOT_KEY = "health_connect_paused_snapshot"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val isSupported: Boolean
        get() = HealthConnectStatus.isSupported

    fun glucoseExportEnabled(): Boolean = isSupported && Natives.gethealthConnect()

    fun setGlucoseExportEnabled(activity: Activity?, enabled: Boolean) {
        Natives.sethealthConnect(enabled)
        if (enabled) {
            MainActivity.tryHealth = 5
            (activity as? MainActivity)?.let(HealthConnection::init)
        } else {
            MainActivity.tryHealth = 0
            HealthConnection.stop()
        }
    }

    fun loadPausedSnapshot(context: Context): HealthConnectPauseSnapshot? =
        HealthConnectPauseSnapshot.decode(prefs(context).getString(PAUSED_SNAPSHOT_KEY, null))

    fun savePausedSnapshot(context: Context, snapshot: HealthConnectPauseSnapshot) {
        if (snapshot.isEmpty) {
            clearPausedSnapshot(context)
        } else {
            prefs(context).edit().putString(PAUSED_SNAPSHOT_KEY, snapshot.encode()).apply()
        }
    }

    fun clearPausedSnapshot(context: Context) {
        prefs(context).edit().remove(PAUSED_SNAPSHOT_KEY).apply()
    }

    suspend fun readPermissionState(context: Context): HealthConnectPermissionState =
        HealthConnectStatus.readPermissionState(context)

    fun requestPermissions(activity: Activity?, permissions: Set<String>): Boolean =
        HealthConnectStatus.requestPermissions(activity as? MainActivity, permissions)

    fun openPermissions(context: Context): Boolean =
        HealthConnectStatus.openPermissions(context)

    fun openSettings(context: Context): Boolean =
        HealthConnectStatus.openSettings(context)

    fun openProviderStore(activity: Activity?) {
        HealthConnectStatus.openProviderStore(activity as? MainActivity)
    }

    fun syncNow(activity: Activity?): Boolean {
        val main = activity as? MainActivity ?: return false
        if (!HealthConnectActivitySync.isAnyEnabled(main)) return false
        HealthConnectActivitySync.refresh(main, HealthConnectActivitySync.Trigger.FOREGROUND)
        return true
    }
}

/**
 * Native and preference reads behind the "Apps on this phone" screen, kept out of the
 * composable file (see ArchitectureGateTests).
 */
internal object PhoneAppsSettings {
    val healthConnectSupported: Boolean
        get() = HealthConnectSettings.isSupported

    fun healthConnectEnabled(): Boolean = HealthConnectSettings.glucoseExportEnabled()

    fun setHealthConnectEnabled(activity: Activity?, enabled: Boolean) {
        HealthConnectSettings.setGlucoseExportEnabled(activity, enabled)
    }

    /** Consumers of the exchange payload that live outside the phone-apps screen. */
    fun hasOtherTrendConsumer(): Boolean =
        OutboundApiSettings.isEnabled() || Natives.getgadgetbridge() || Natives.getwatchdrip() ||
            XdripFollowerSend.isEnabled(Applic.app)

    /**
     * Only the xDrip-style broadcast carries the source name. Stays visible while enabled,
     * so turning the broadcast off does not strand the claim out of reach.
     */
    fun showsLibre2Identity(xdripEnabled: Boolean, reportAsLibre2: Boolean): Boolean =
        xdripEnabled || reportAsLibre2

    /**
     * The computed trend only ever reaches an ExchangeGlucosePayload consumer, so the row is
     * noise until one of them is on. Stays visible while the setting itself is enabled,
     * otherwise turning the last consumer off would strand it out of reach.
     */
    fun showsAppTrend(
        xdripEnabled: Boolean,
        patchedLibreEnabled: Boolean,
        glucodataEnabled: Boolean,
        computedTrend: Boolean,
        otherConsumer: Boolean = hasOtherTrendConsumer(),
    ): Boolean =
        computedTrend || xdripEnabled || patchedLibreEnabled || glucodataEnabled || otherConsumer
}

/** Native and preference state behind the "Connection and handover" screen. */
internal object SensorConnectionSettings {
    private fun prefs(context: Context) =
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    fun handoverEnabled(context: Context): Boolean =
        prefs(context).getBoolean(SensorHandoverRuntime.PREF_ENABLED, false)

    fun setHandoverEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(SensorHandoverRuntime.PREF_ENABLED, enabled).apply()
    }

    fun handoverOldAction(context: Context): Int =
        prefs(context).getInt(SensorHandoverRuntime.PREF_OLD_ACTION, SensorHandoverRuntime.OLD_ACTION_DEACTIVATE)

    fun setHandoverOldAction(context: Context, action: Int) {
        prefs(context).edit().putInt(SensorHandoverRuntime.PREF_OLD_ACTION, action).apply()
    }

    var highPriority: Boolean
        get() = Natives.getpriority()
        set(value) = Natives.setpriority(value)

    var autoConnect: Boolean
        get() = Natives.getAndroid13()
        set(value) = SensorBluetooth.setAutoconnect(value)
}
