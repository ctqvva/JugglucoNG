package tk.glucodata.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import tk.glucodata.CloneIceNetworkConfigStore
import tk.glucodata.Natives
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry
import tk.glucodata.NotificationForwardingSettings
import tk.glucodata.R
import tk.glucodata.ui.restricted.RestrictedBiometrics
import tk.glucodata.update.UpdateEligibility
import tk.glucodata.ui.symbols.Symbols

/** Something on the Settings tab itself that opens a dialog or sheet rather than a screen. */
internal enum class SettingsSearchAction {
    THEME, UNIT, KEEP_DISPLAYED_VALUES, BACKUPS, EXPORT, IMPORT,
    RESTART, CLEAR_HISTORY, FACTORY_RESET,
}

internal sealed interface SettingsSearchTarget {
    data class Route(val route: String) : SettingsSearchTarget
    data class Action(val action: SettingsSearchAction) : SettingsSearchTarget
}

/**
 * Rows inside a screen that a search result can point at. The screen's row wears the same
 * value as its `searchAnchor`, so opening the result scrolls to that row and marks it.
 */
internal object SettingsSearchAnchors {
    /**
     * The anchor of a row known by its title. Rows found by search wear this unless they
     * have a name below; a title used on two screens is fine, as only one is ever open.
     */
    fun forRow(@StringRes title: Int): String = "row/$title"

    const val LOW_ALERTS = "alerts/low"
    const val HIGH_ALERTS = "alerts/high"
    const val PREDICTIVE_ALERTS = "alerts/predictive"
    const val OTHER_ALERTS = "alerts/other"
    const val QUIET_WINDOW = "alerts/quiet-window"
    const val TARGET_RANGE = "display-colors/target-range"
    const val RANGE_COLORS = "display-colors/range-colors"
    const val DASHBOARD_DELTA = "display-colors/delta"
    const val READING_AGE = "display-colors/reading-age"
    const val PREVIEW_WINDOW = "display-colors/preview-window"
    const val NOTIFICATION_ARROW = "notification/arrow"
    const val NOTIFICATION_CHART = "notification/chart"
    const val NOTIFICATION_DELTA = "notification/delta"
    const val NOTIFICATION_IOB = "notification/iob"
    const val XDRIP = "phone-apps/xdrip"
    const val XDRIP_FOLLOWER = "phone-apps/xdrip-follower"
    const val PATCHED_LIBRE = "phone-apps/patched-libre"
    const val GLUCODATA = "phone-apps/glucodata"
    const val HEALTH_CONNECT_GLUCOSE_EXPORT = "health-connect/glucose-export"
    const val HEALTH_CONNECT_HEART_RATE = "health-connect/heart-rate"
    const val HEALTH_CONNECT_RESTING_HEART_RATE = "health-connect/resting-heart-rate"
    const val LIBRE2_IDENTITY = "phone-apps/libre2-identity"
    const val APP_TREND = "phone-apps/app-trend"
    const val HANDOVER = "connection/handover"
    const val TURBO = "connection/turbo"
    const val AUTOCONNECT = "connection/autoconnect"
    const val VOICE_CHIME = "talker/chime"
    const val VOICE_OVERRIDE_SILENT = "talker/override-silent"
    const val VOICE_SCHEDULE = "talker/schedule"
    const val JOURNAL_TAB = "journal/tab"
    const val JOURNAL_QUICK_ADD = "journal/quick-add"
    const val JOURNAL_INSULIN_CHART = "journal/insulin-chart"
    const val JOURNAL_DOSE_CALCULATOR = "journal/dose-calculator"
    const val JOURNAL_HEALTH_ACTIVITY = "journal/health-activity"
    const val JOURNAL_HEALTH_WEIGHT = "journal/health-weight"
    const val JOURNAL_HEALTH_BLOOD_PRESSURE = "journal/health-blood-pressure"
    const val JOURNAL_HEART_RATE = "journal/heart-rate"
    const val JOURNAL_AAPS_IMPORT = "journal/aaps-import"
    const val PREDICTION_MOMENTUM = "prediction/momentum"
    const val PREDICTION_NOTIFICATION_CHART = "prediction/notification-chart"
    const val PREDICTION_HORIZON = "prediction/horizon"
    const val PREDICTION_RECORD = "prediction/record"
    const val PREDICTION_ADAPTIVE = "prediction/adaptive"
    const val SMOOTHING_CAUSAL = "smoothing/causal"
    const val FLOATING_ISLAND = "floating/island"
    const val FLOATING_SECONDARY = "floating/secondary"
    const val FLOATING_LAYOUT = "floating/layout"
    const val AOD_LOCK_SCREEN = "aod/lock-screen"
    const val NIGHTSCOUT_SEND_TREATMENTS = "nightscout/send-treatments"
    const val NIGHTSCOUT_RECEIVE_TREATMENTS = "nightscout/receive-treatments"
    const val NIGHTSCOUT_UPLOAD_IOB = "nightscout/upload-iob"
    const val NIGHTSCOUT_V3 = "nightscout/v3"
    const val LIBREVIEW_OFFICIAL_END = "libreview/official-end"
}

/** Icon-tile role, matching the group colour the row wears on the Settings tab. */
internal enum class SettingsSearchTone { PRIMARY, SECONDARY, TERTIARY, NEUTRAL, ERROR }

/**
 * Settings that their screen only shows while they apply. Search follows the same rule, so
 * a result never opens a screen that lacks it.
 */
internal enum class SettingsSearchCondition {
    LIBRE3, LIBREVIEW, DEXCOM_SHARE, CLARITY, CLARITY_JOURNAL, MQ_ACCOUNT, OTTAI, HEALTH_CONNECT, HEALTH_CONNECT_HEART_RATE, LIBRE2_IDENTITY, APP_TREND,

    /** Nightscout's upload options: its Follow mode has no such rows. */
    NIGHTSCOUT_UPLOAD,

    /** Nightscout's Follow options, the other way round. */
    NIGHTSCOUT_FOLLOW,

    /** A journal option on some other screen: gone while the journal is off. */
    JOURNAL,

    /** Nightscout's journal options that only Upload has. */
    NIGHTSCOUT_UPLOAD_JOURNAL,

    /** "Include long-acting insulin", shown while the current mode sends insulin and carbs. */
    NIGHTSCOUT_LONG_INSULIN,

    /** "Use the current time" only shows while the dashboard + button does. */
    JOURNAL_QUICK_ADD,

    /** Lumiflex cloud is offered in Russian only, as its Settings row is. */
    LUMIFLEX,
    SYAI,

    GLUCOSE_CHART_DOTS,

    /** The notification's chart options, shown while either chart is on. */
    NOTIFICATION_CHART,

    /** "Highlight uncovered insulin", shown while IOB or COB is. */
    NOTIFICATION_IOB_COB,

    /** "Include missing COB", shown while uncovered insulin is highlighted. */
    NOTIFICATION_RISK,

    /** The notification's font weight: Android 12 and later only. */
    NOTIFICATION_FONT_WEIGHT,

    /** Restricted mode's fingerprint unlock, on a phone that has biometrics set up. */
    RESTRICTED_BIOMETRICS,

    /** Dose hint horizon, shown while dose hints are on. */
    DOSE_HINTS,

    /** The watch forwarding interval, shown while forwarding is at an interval. */
    WATCH_FORWARDING_INTERVAL,

    /** Mirror's own options, shown once there is a connection. */
    MIRROR_CONNECTIONS,

    /** Fallback servers, shown next to a TURN or rendezvous server of the user's own. */
    CLONE_CUSTOM_SERVER,

    /** Certificate verification, shown with a rendezvous server of the user's own. */
    CLONE_CUSTOM_RENDEZVOUS,

    /** The update options; a store or debug build has none. */
    APP_UPDATES_SUPPORTED,

    /**
     * Auto-calibrate from a connected meter: once a meter is set up, and
     * while the mode stays enabled after the last meter is removed.
     */
    CONNECTED_METER,
}

/**
 * One searchable setting. [path] is where it lives, read left to right (group, then the
 * screens leading to it) and shown as the result's subtitle. [keywords] are translated
 * strings about it (its description, the options it holds): they find it, but as a result
 * near what was typed, not as what was typed. [terms] are other names for the setting
 * itself, untranslated: abbreviations, product names, the names it used to have. [anchor] is set for a setting that is a row inside the
 * screen [target] opens: that row is scrolled to and marked. [icon] is the row's own glyph
 * where it has one, so the result looks like the thing it opens onto.
 */
internal class SettingsSearchEntry(
    @StringRes val title: Int,
    val path: List<Int>,
    val icon: ImageVector,
    val tone: SettingsSearchTone,
    val target: SettingsSearchTarget,
    val keywords: List<Int> = emptyList(),
    val terms: List<String> = emptyList(),
    val condition: SettingsSearchCondition? = null,
    val anchor: String? = null,
    /**
     * Where the result leads while [condition] hides the row: the control that brings it
     * back (the dose hints switch for the horizon). Without one, a hidden row is no result.
     */
    val otherwise: String? = null,
    /**
     * A setting on a screen rather than a screen or dialog of its own. Results show these
     * quieter, so the places stand out from what is inside them. Anything with an [anchor]
     * is one; a few rows that cannot be scrolled to say so here.
     */
    val inner: Boolean = anchor != null,
)

/** An entry with its strings looked up in the current locale. */
internal class ResolvedSettingsSearchEntry(
    val entry: SettingsSearchEntry,
    val title: String,
    val location: String,
    /** The row to land on: the entry's own, or [SettingsSearchEntry.otherwise] while it is hidden. */
    val anchor: String?,
)

internal object SettingsSearchIndex {

    /** The notification options that decide which of its rows are on screen. */
    class NotificationRows(val collapsedChart: Boolean, val iobOrCob: Boolean, val riskColored: Boolean)

    /** Read as the notification screen reads them, with the same defaults. */
    fun notificationRows(context: Context): NotificationRows {
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        return NotificationRows(
            collapsedChart = prefs.getBoolean("notification_chart_collapsed", true),
            iobOrCob = prefs.getBoolean("notification_show_iob", false) ||
                prefs.getBoolean("notification_show_cob", false),
            riskColored = prefs.getBoolean("notification_iob_cob_risk_colored", false),
        )
    }

    /**
     * The state behind the other rows that come and go, read from where their screens read
     * it. Read once per visit to Settings: each only changes on the screen it belongs to.
     */
    class HiddenRows(
        val watchForwardingInterval: Boolean,
        val mirrorConnections: Boolean,
        val customCloneServer: Boolean,
        val customRendezvous: Boolean,
        val restrictedBiometrics: Boolean,
        val appUpdatesSupported: Boolean,
        /** Whether each Nightscout mode sends insulin and carbs (Upload, then Follow). */
        val nightscoutUploadSendsTreatments: Boolean,
        val nightscoutFollowSendsTreatments: Boolean,
    )

    fun hiddenRows(context: Context): HiddenRows {
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val cloneConfig = CloneIceNetworkConfigStore.load(context)
        val customRendezvous = cloneConfig.rendezvousHost.isNotEmpty()
        return HiddenRows(
            watchForwardingInterval = NotificationForwardingSettings.choice(NotificationForwardingSettings.mode(prefs)) ==
                NotificationForwardingSettings.MODE_INTERVAL,
            mirrorConnections = (0 until Natives.backuphostNr()).any { !Natives.isWearOS(it) },
            customCloneServer = customRendezvous || Natives.TurnServerNR() > 0,
            customRendezvous = customRendezvous,
            restrictedBiometrics = RestrictedBiometrics.isAvailable(context),
            appUpdatesSupported = UpdateEligibility.blocker(context) == null,
            nightscoutUploadSendsTreatments = Natives.getpostTreatments(),
            nightscoutFollowSendsTreatments = NightscoutFollowerRegistry.loadSendTreatments(context),
        )
    }

    fun resolve(
        context: Context,
        isShown: (SettingsSearchCondition) -> Boolean,
    ): List<SettingsSearchMatcher.Candidate<ResolvedSettingsSearchEntry>> =
        entries
            .mapNotNull { entry ->
                val shown = entry.condition?.let(isShown) ?: true
                val anchor = if (shown) entry.anchor else entry.otherwise ?: return@mapNotNull null
                val title = context.getString(entry.title)
                val location = entry.path.joinToString(" › ") { context.getString(it) }
                SettingsSearchMatcher.Candidate(
                    item = ResolvedSettingsSearchEntry(entry, title, location, anchor),
                    title = title,
                    location = location,
                    terms = entry.terms,
                    descriptions = entry.keywords.map { context.getString(it) },
                    level = if (entry.inner) 1 else 0,
                )
            }

    private fun route(route: String) = SettingsSearchTarget.Route(route)
    private fun row(@StringRes title: Int) = SettingsSearchAnchors.forRow(title)
    private fun action(action: SettingsSearchAction) = SettingsSearchTarget.Action(action)

    // Paths, by group. The first two groups have no label on screen, so their rows say
    // "Settings"; what lies inside them starts at the screen, as the user reaches it.
    private val TOP = listOf(R.string.settings)
    private val ALERTS = listOf(R.string.glucose_alerts_title)
    private val TALKER = ALERTS + R.string.talker
    private val JOURNAL = listOf(R.string.journal_title)
    private val JOURNAL_MAIN_SCREEN = JOURNAL + R.string.journal_section_main_screen
    private val JOURNAL_DOSING = JOURNAL + R.string.journal_section_dosing
    private val JOURNAL_IMPORT = JOURNAL + R.string.journal_section_import
    private val CALCULATIONS = JOURNAL + R.string.journal_calculations_title
    private val MODEL_PROFILE = CALCULATIONS + R.string.predictive_model_tuning
    private val CALIBRATION = listOf(R.string.settings_calibration_title)
    private val APP_UPDATES = listOf(R.string.app_updates_title)
    private val DISPLAY = listOf(R.string.settings_section_display)
    private val PREDICTION = DISPLAY + R.string.predictive_simulation_title
    private val NOTIFICATION = DISPLAY + R.string.notification_settings_title
    private val FLOATING = DISPLAY + R.string.floatglucose
    private val LOCK_SCREEN = DISPLAY + R.string.settings_lock_screen_title
    private val SHARING = listOf(R.string.settings_section_sharing)
    private val PHONE_APPS = SHARING + R.string.settings_phone_apps_title
    private val HEALTH_CONNECT = SHARING + R.string.health_connect_title
    private val NIGHTSCOUT = SHARING + R.string.nightscout_settings_title
    private val CLARITY = SHARING + R.string.clarity_title
    private val LIBREVIEW = SHARING + R.string.libreview_config
    private val MIRROR = SHARING + R.string.mirror
    private val CLONE_NETWORK = MIRROR + R.string.clone_network_settings
    private val WEB_SERVER = SHARING + R.string.webserver
    private val DEVICES = listOf(R.string.settings_section_devices)
    private val WATCH = DEVICES + R.string.watches
    private val BACKUP = listOf(R.string.settings_section_backup)
    private val ADVANCED = listOf(R.string.advanced_title)
    private val CONNECTION = ADVANCED + R.string.settings_sensor_connection_title
    private val RESTRICTED = ADVANCED + R.string.restricted_mode_title
    private val DANGER = listOf(R.string.danger_zone)

    private val P = SettingsSearchTone.PRIMARY
    private val S = SettingsSearchTone.SECONDARY
    private val T = SettingsSearchTone.TERTIARY
    private val N = SettingsSearchTone.NEUTRAL
    private val E = SettingsSearchTone.ERROR

    /**
     * Everything the search can find, in the order the rows appear: each Settings-tab row,
     * then the settings one level inside it that people look for by name. A result for a
     * deeper setting opens the screen that holds it.
     */
    val entries: List<SettingsSearchEntry> = listOf(
        // General (first group, no label)
        SettingsSearchEntry(R.string.theme_title, TOP, Symbols.DarkModeFilled, P, action(SettingsSearchAction.THEME),
            keywords = listOf(R.string.theme_light, R.string.theme_dark)),
        SettingsSearchEntry(R.string.languagename, TOP, Symbols.LanguageFilled, P, route(LANGUAGE_SETTINGS_ROUTE)),
        SettingsSearchEntry(R.string.settings_unit_title, TOP, Symbols.StraightenFilled, P, action(SettingsSearchAction.UNIT),
            terms = listOf("mg/dL", "mmol/L")),
        SettingsSearchEntry(R.string.app_updates_title, TOP, Symbols.SystemUpdateFilled, P, route("settings/app-updates")),
        SettingsSearchEntry(R.string.app_updates_auto_title, APP_UPDATES, Symbols.NotificationsActiveFilled, P,
            route("settings/app-updates"), condition = SettingsSearchCondition.APP_UPDATES_SUPPORTED,
            anchor = row(R.string.app_updates_auto_title)),
        SettingsSearchEntry(R.string.interval, APP_UPDATES, Symbols.ScheduleFilled, P,
            route("settings/app-updates"), condition = SettingsSearchCondition.APP_UPDATES_SUPPORTED,
            anchor = row(R.string.interval)),
        SettingsSearchEntry(R.string.app_updates_source_title, APP_UPDATES, Symbols.LinkFilled, P,
            route("settings/app-updates"), terms = listOf("GitHub"), condition = SettingsSearchCondition.APP_UPDATES_SUPPORTED,
            anchor = row(R.string.app_updates_source_title)),

        // Everyday (second group, no label)
        SettingsSearchEntry(R.string.glucose_alerts_title, TOP, Symbols.AddAlertFilled, E, route("settings/alerts"),
            keywords = listOf(R.string.settings_alerts_desc)),
        SettingsSearchEntry(R.string.low_alerts_title, ALERTS, Symbols.TrendingDownFilled, E, route("settings/alerts"),
            keywords = listOf(R.string.alert_very_low, R.string.alert_forecast_low),
            anchor = SettingsSearchAnchors.LOW_ALERTS),
        SettingsSearchEntry(R.string.high_alerts_title, ALERTS, Symbols.TrendingUpFilled, E, route("settings/alerts"),
            keywords = listOf(R.string.alert_very_high, R.string.alert_forecast_high, R.string.alert_persistent_high),
            anchor = SettingsSearchAnchors.HIGH_ALERTS),
        SettingsSearchEntry(R.string.predictive_alerts, ALERTS, Symbols.TrendingDownFilled, E, route("settings/alerts"),
            keywords = listOf(R.string.alert_falling_fast, R.string.alert_rising_fast),
            anchor = SettingsSearchAnchors.PREDICTIVE_ALERTS),
        SettingsSearchEntry(R.string.other_alerts, ALERTS, Symbols.NotificationsActiveFilled, E, route("settings/alerts"),
            keywords = listOf(R.string.alert_loss, R.string.alert_signal_restored, R.string.alert_missed_reading, R.string.alert_sensor_expiry),
            anchor = SettingsSearchAnchors.OTHER_ALERTS),
        SettingsSearchEntry(R.string.quiet_window_title, ALERTS, Symbols.DoNotDisturbOnFilled, E, route("settings/alerts"),
            anchor = SettingsSearchAnchors.QUIET_WINDOW),
        SettingsSearchEntry(R.string.preemptive_snooze, ALERTS, Symbols.SnoozeFilled, E, route("settings/alerts"),
            anchor = row(R.string.preemptive_snooze)),
        SettingsSearchEntry(R.string.talker, ALERTS, Symbols.VolumeUpFilled, E, route("settings/alerts/talker"),
            keywords = listOf(R.string.speakglucose, R.string.voice_readings, R.string.voice_volume_title),
            terms = listOf("TTS", "volume", "loud")),
        SettingsSearchEntry(R.string.speakglucose, TALKER, Symbols.VolumeUpFilled, E, route("settings/alerts/talker"),
            anchor = row(R.string.speakglucose)),
        SettingsSearchEntry(R.string.speakalarms, TALKER, Symbols.NotificationsActiveFilled, E, route("settings/alerts/talker"),
            anchor = row(R.string.speakalarms)),
        SettingsSearchEntry(R.string.voice_chime_title, TALKER, Symbols.DoorbellFilled, E, route("settings/alerts/talker"),
            anchor = SettingsSearchAnchors.VOICE_CHIME),
        SettingsSearchEntry(R.string.voice_speak_twice_title, TALKER, Symbols.RepeatFilled, E, route("settings/alerts/talker"),
            terms = listOf("repeat", "twice"), anchor = row(R.string.voice_speak_twice_title)),
        SettingsSearchEntry(R.string.override_silent_mode, TALKER, Symbols.NotificationsActiveFilled, E,
            route("settings/alerts/talker"), anchor = SettingsSearchAnchors.VOICE_OVERRIDE_SILENT),
        SettingsSearchEntry(R.string.talker_media_sound, TALKER, Symbols.MusicNoteFilled, E, route("settings/alerts/talker"),
            anchor = row(R.string.talker_media_sound)),
        SettingsSearchEntry(R.string.voice_schedule_title, TALKER, Symbols.ScheduleFilled, E, route("settings/alerts/talker"),
            anchor = SettingsSearchAnchors.VOICE_SCHEDULE),
        SettingsSearchEntry(R.string.voice_bt_audio_title, TALKER, Symbols.DirectionsCarFilled, E,
            route("settings/alerts/talker"),
            keywords = listOf(
                R.string.voice_bt_devices_title,
                R.string.voice_bt_car_mode_title,
                R.string.voice_bt_interval_title,
                R.string.voice_bt_speak_alarms_title,
                R.string.voice_bt_announce_connect_title,
                R.string.voice_bt_announce_delay_title,
                R.string.voice_bt_media_stream_title,
            ),
            terms = listOf("Bluetooth", "car", "driving", "vehicle", "Android Auto"),
            anchor = row(R.string.voice_bt_audio_title)),
        SettingsSearchEntry(R.string.voice_quick_dashboard, TALKER, Symbols.SpaceDashboardFilled, E,
            route("settings/alerts/talker"), anchor = row(R.string.voice_quick_dashboard)),
        SettingsSearchEntry(R.string.voice_quick_notification, TALKER, Symbols.NotificationsFilled, E,
            route("settings/alerts/talker"), anchor = row(R.string.voice_quick_notification)),
        SettingsSearchEntry(R.string.settings_calibration_title, TOP, Symbols.WaterDropFilled, P, route("settings/calibrations"),
            terms = listOf("fingerstick")),
        // The calibration switches are toggle rows in one card that a result cannot scroll to.
        SettingsSearchEntry(R.string.calibration_from_journal_title, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), terms = listOf("fingerstick"), inner = true),
        SettingsSearchEntry(R.string.calibration_auto_meter_title, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), terms = listOf("fingerstick", "meter"),
            condition = SettingsSearchCondition.CONNECTED_METER, inner = true),
        SettingsSearchEntry(R.string.calibratepast, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), inner = true),
        SettingsSearchEntry(R.string.calibrate_a, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), inner = true),
        SettingsSearchEntry(R.string.calibration_hide_initial_values, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), inner = true),
        SettingsSearchEntry(R.string.calibration_lock_past_history_title, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), inner = true),
        SettingsSearchEntry(R.string.calibration_keep_disabled_history_title, CALIBRATION, Symbols.WaterDropFilled, P,
            route("settings/calibrations"), inner = true),
        SettingsSearchEntry(R.string.journal_title, TOP, Symbols.EditNoteFilled, P, route("settings/journal"),
            keywords = listOf(R.string.settings_journal_desc)),
        SettingsSearchEntry(R.string.journal_food_library, JOURNAL, Symbols.RestaurantFilled, P,
            route("settings/journal/foods")),
        SettingsSearchEntry(R.string.open_food_facts, JOURNAL + R.string.journal_food_library, Symbols.PublicFilled, P,
            route("settings/journal/foods"), anchor = row(R.string.open_food_facts)),
        SettingsSearchEntry(R.string.journal_insulin_library, JOURNAL, Symbols.VaccinesFilled, P,
            route("settings/journal/insulin")),
        SettingsSearchEntry(R.string.journal_show_tab_title, JOURNAL_MAIN_SCREEN, Symbols.EditNoteFilled, P,
            route("settings/journal"), keywords = listOf(R.string.journal_show_tab_desc),
            anchor = SettingsSearchAnchors.JOURNAL_TAB),
        SettingsSearchEntry(R.string.journal_dashboard_quickadd_title, JOURNAL_MAIN_SCREEN, Symbols.AddFilled, P,
            route("settings/journal"), keywords = listOf(R.string.journal_dashboard_quickadd_desc),
            anchor = SettingsSearchAnchors.JOURNAL_QUICK_ADD),
        SettingsSearchEntry(R.string.journal_quickadd_always_now_title, JOURNAL_MAIN_SCREEN, Symbols.HistoryFilled, P,
            route("settings/journal"), condition = SettingsSearchCondition.JOURNAL_QUICK_ADD,
            anchor = row(R.string.journal_quickadd_always_now_title)),
        SettingsSearchEntry(R.string.journal_entry_types_title, JOURNAL_MAIN_SCREEN, Symbols.VisibilityFilled, P,
            route("settings/journal/entry-types"), keywords = listOf(R.string.journal_dashboard_types_title, R.string.journal_entry_types_order_desc)),
        SettingsSearchEntry(R.string.journal_chart_shortcut, JOURNAL_MAIN_SCREEN + R.string.journal_entry_types_title,
            Symbols.VisibilityFilled, P, route("settings/journal/entry-types"),
            keywords = listOf(R.string.journal_chart_shortcut_desc, R.string.journal_hide_markers, R.string.journal_show_markers),
            anchor = row(R.string.journal_chart_shortcut)),
        SettingsSearchEntry(R.string.journal_insulin_chart_title, JOURNAL_MAIN_SCREEN, Symbols.AreaChartFilled, P,
            route("settings/journal"), anchor = SettingsSearchAnchors.JOURNAL_INSULIN_CHART),
        SettingsSearchEntry(R.string.journal_dose_math_title, JOURNAL_DOSING, Symbols.CalculateFilled, P,
            route("settings/journal"), keywords = listOf(R.string.journal_dose_calculator_desc),
            terms = listOf("bolus"), anchor = SettingsSearchAnchors.JOURNAL_DOSE_CALCULATOR),
        SettingsSearchEntry(R.string.journal_calculations_title, JOURNAL_DOSING, Symbols.ScheduleFilled, P,
            route("settings/journal/calculations"), keywords = listOf(R.string.journal_calculations_desc)),
        SettingsSearchEntry(R.string.predictive_model_tuning, CALCULATIONS, Symbols.ScheduleFilled, P,
            route("settings/predictive-simulation/model-profile"), terms = listOf("ISF", "ICR")),
        SettingsSearchEntry(R.string.predictive_dose_target, MODEL_PROFILE, Symbols.ScheduleFilled, P,
            route("settings/predictive-simulation/model-profile"), inner = true),
        SettingsSearchEntry(R.string.predictive_carb_ratio, MODEL_PROFILE, Symbols.ScheduleFilled, P,
            route("settings/predictive-simulation/model-profile"), terms = listOf("ICR", "CR", "I:C"), inner = true),
        SettingsSearchEntry(R.string.predictive_insulin_sensitivity, MODEL_PROFILE, Symbols.ScheduleFilled, P,
            route("settings/predictive-simulation/model-profile"), terms = listOf("ISF", "correction factor"), inner = true),
        SettingsSearchEntry(R.string.predictive_carb_absorption, MODEL_PROFILE, Symbols.ScheduleFilled, P,
            route("settings/predictive-simulation/model-profile"), inner = true),
        SettingsSearchEntry(R.string.journal_body_weight_title, CALCULATIONS, Symbols.MonitorWeightFilled, P,
            route("settings/journal/calculations"), anchor = row(R.string.journal_body_weight_title)),
        SettingsSearchEntry(R.string.journal_food_macros_title, CALCULATIONS, Symbols.RestaurantFilled, P,
            route("settings/journal/calculations"), keywords = listOf(R.string.journal_food_macros_desc),
            anchor = row(R.string.journal_food_macros_title)),
        SettingsSearchEntry(R.string.journal_eiob_display_title, CALCULATIONS, Symbols.VaccinesFilled, P,
            route("settings/journal/calculations"), terms = listOf("IOB", "eIOB"),
            anchor = row(R.string.journal_eiob_display_title)),
        SettingsSearchEntry(R.string.state_dose_hint_title, CALCULATIONS + R.string.journal_calculations_suggestions_section,
            Symbols.TipsAndUpdatesFilled, P, route("settings/journal/calculations"),
            keywords = listOf(R.string.state_dose_hint_desc), anchor = row(R.string.state_dose_hint_title)),
        SettingsSearchEntry(R.string.state_dose_hint_in_range_title, CALCULATIONS + R.string.journal_calculations_suggestions_section,
            Symbols.CenterFocusStrongFilled, P, route("settings/journal/calculations"),
            anchor = row(R.string.state_dose_hint_in_range_title)),
        SettingsSearchEntry(R.string.state_dose_hint_horizon, CALCULATIONS + R.string.journal_calculations_suggestions_section,
            Symbols.TipsAndUpdatesFilled, P, route("settings/journal/calculations"), condition = SettingsSearchCondition.DOSE_HINTS,
            anchor = row(R.string.state_dose_hint_horizon), otherwise = row(R.string.state_dose_hint_title)),
        SettingsSearchEntry(R.string.journal_aaps_import_title, JOURNAL_IMPORT, Symbols.RestoreFilled, P,
            route("settings/journal"), terms = listOf("AAPS", "AndroidAPS"),
            anchor = SettingsSearchAnchors.JOURNAL_AAPS_IMPORT),

        // Display
        SettingsSearchEntry(R.string.settings_dashboard_charts_title, DISPLAY, Symbols.PaletteFilled, S, route("settings/display-colors"),
            keywords = listOf(R.string.settings_dashboard_charts_desc)),
        SettingsSearchEntry(R.string.heart_rate_chart_title,
            DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.FavoriteFilled, S, route("settings/display-colors"),
            condition = SettingsSearchCondition.HEALTH_CONNECT_HEART_RATE,
            keywords = listOf(R.string.heart_rate_chart_desc), terms = listOf("Health Connect", "bpm"),
            anchor = SettingsSearchAnchors.JOURNAL_HEART_RATE),
        SettingsSearchEntry(R.string.target_range_title,
            DISPLAY + R.string.settings_dashboard_charts_title + R.string.glucose_range_title,
            Symbols.TrackChangesFilled, S, route("settings/display-colors"),
            keywords = listOf(R.string.chart_limits_title), anchor = SettingsSearchAnchors.TARGET_RANGE),
        SettingsSearchEntry(R.string.glucose_range_colors_title, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.PaletteFilled, S, route("settings/display-colors"),
            keywords = listOf(R.string.glucose_palette_edit_title, R.string.glucose_arrow_forecast_title,
                R.string.glucose_chart_range_colors_title, R.string.glucose_app_chart_range_colors_title),
            anchor = SettingsSearchAnchors.RANGE_COLORS),
        SettingsSearchEntry(R.string.sensor_line_labels, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.ShowChartFilled, S, route("settings/display-colors"), anchor = row(R.string.sensor_line_labels)),
        SettingsSearchEntry(R.string.dashboard_glucose_chart_dots, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.ShowChartFilled, S, route("settings/display-colors"), anchor = row(R.string.dashboard_glucose_chart_dots)),
        SettingsSearchEntry(R.string.dashboard_glucose_chart_dot_size, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.ShowChartFilled, S, route("settings/display-colors"), condition = SettingsSearchCondition.GLUCOSE_CHART_DOTS,
            anchor = row(R.string.dashboard_glucose_chart_dot_size), otherwise = row(R.string.dashboard_glucose_chart_dots)),
        SettingsSearchEntry(R.string.dashboard_show_delta_title, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.PaletteFilled, S, route("settings/display-colors"),
            anchor = SettingsSearchAnchors.DASHBOARD_DELTA),
        SettingsSearchEntry(R.string.dashboard_rows_show_delta_title, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.PaletteFilled, S, route("settings/display-colors"), anchor = row(R.string.dashboard_rows_show_delta_title)),
        SettingsSearchEntry(R.string.dashboard_show_reading_age_title, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.PaletteFilled, S, route("settings/display-colors"), anchor = SettingsSearchAnchors.READING_AGE),
        SettingsSearchEntry(R.string.preview_window_title, DISPLAY + R.string.settings_dashboard_charts_title,
            Symbols.CropSquareFilled, S, route("settings/display-colors"), anchor = SettingsSearchAnchors.PREVIEW_WINDOW),
        SettingsSearchEntry(R.string.graph_smoothing_title, DISPLAY, Symbols.TrendingUpFilled, S, route("settings/data-smoothing"),
            keywords = listOf(R.string.data_smoothing_window_title, R.string.data_smoothing_collapse_title,
                R.string.data_smoothing_scope_title, R.string.data_smoothing_target_sent_title)),
        SettingsSearchEntry(R.string.data_smoothing_causal_title, DISPLAY + R.string.graph_smoothing_title,
            Symbols.FunctionsFilled, S, route("settings/data-smoothing"), terms = listOf("Kalman"),
            anchor = SettingsSearchAnchors.SMOOTHING_CAUSAL),
        SettingsSearchEntry(R.string.predictive_simulation_title, DISPLAY, Symbols.ShowChartFilled, S,
            route("settings/predictive-simulation"),
            keywords = listOf(R.string.settings_prediction_desc), terms = listOf("forecast")),
        SettingsSearchEntry(R.string.predictive_trend_momentum, PREDICTION, Symbols.ShowChartFilled, S,
            route("settings/predictive-simulation"), anchor = SettingsSearchAnchors.PREDICTION_MOMENTUM),
        SettingsSearchEntry(R.string.predictive_notification_chart, PREDICTION, Symbols.ShowChartFilled, S,
            route("settings/predictive-simulation"), anchor = SettingsSearchAnchors.PREDICTION_NOTIFICATION_CHART),
        SettingsSearchEntry(R.string.predictive_forecast_horizon, PREDICTION, Symbols.ShowChartFilled, S,
            route("settings/predictive-simulation"), anchor = SettingsSearchAnchors.PREDICTION_HORIZON),
        SettingsSearchEntry(R.string.prediction_analysis_record, PREDICTION + R.string.prediction_analysis_section,
            Symbols.HistoryFilled, S, route("settings/predictive-simulation"),
            anchor = SettingsSearchAnchors.PREDICTION_RECORD),
        SettingsSearchEntry(R.string.prediction_analysis_accuracy, PREDICTION + R.string.prediction_analysis_section,
            Symbols.InsightsFilled, S, route("settings/predictive-simulation/analysis"),
            keywords = listOf(R.string.prediction_analysis_past_title)),
        SettingsSearchEntry(R.string.prediction_adaptive_title, PREDICTION + R.string.prediction_analysis_section,
            Symbols.AutoAwesomeFilled, S, route("settings/predictive-simulation"),
            anchor = SettingsSearchAnchors.PREDICTION_ADAPTIVE),
        SettingsSearchEntry(R.string.notification_settings_title, DISPLAY, Symbols.ClearAllFilled, S, route("settings/notification-display"),
            keywords = listOf(R.string.notification_settings_subtitle, R.string.typography)),
        SettingsSearchEntry(R.string.show_trend_arrow, DISPLAY + R.string.notification_settings_title,
            Symbols.ClearAllFilled, S, route("settings/notification-display"),
            anchor = SettingsSearchAnchors.NOTIFICATION_ARROW),
        SettingsSearchEntry(R.string.notification_large_arrow_title, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), anchor = row(R.string.notification_large_arrow_title)),
        SettingsSearchEntry(R.string.show_chart_expanded, DISPLAY + R.string.notification_settings_title,
            Symbols.ClearAllFilled, S, route("settings/notification-display"),
            anchor = SettingsSearchAnchors.NOTIFICATION_CHART),
        SettingsSearchEntry(R.string.show_chart_collapsed, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), anchor = row(R.string.show_chart_collapsed)),
        SettingsSearchEntry(R.string.show_target_range, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), condition = SettingsSearchCondition.NOTIFICATION_CHART,
            anchor = row(R.string.show_target_range)),
        SettingsSearchEntry(R.string.notification_chart_pause_screen_off, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), terms = listOf("battery"),
            condition = SettingsSearchCondition.NOTIFICATION_CHART,
            anchor = row(R.string.notification_chart_pause_screen_off)),
        SettingsSearchEntry(R.string.notification_show_delta_title, DISPLAY + R.string.notification_settings_title,
            Symbols.ClearAllFilled, S, route("settings/notification-display"),
            anchor = SettingsSearchAnchors.NOTIFICATION_DELTA),
        SettingsSearchEntry(R.string.notification_show_iob_title, DISPLAY + R.string.notification_settings_title,
            Symbols.ClearAllFilled, S, route("settings/notification-display"),
            terms = listOf("IOB"), anchor = SettingsSearchAnchors.NOTIFICATION_IOB),
        SettingsSearchEntry(R.string.notification_show_cob_title, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), terms = listOf("COB"), anchor = row(R.string.notification_show_cob_title)),
        SettingsSearchEntry(R.string.notification_iob_cob_risk_title, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"),
            condition = SettingsSearchCondition.NOTIFICATION_IOB_COB, anchor = row(R.string.notification_iob_cob_risk_title)),
        SettingsSearchEntry(R.string.notification_iob_risk_without_cob_title, NOTIFICATION, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), terms = listOf("COB"),
            condition = SettingsSearchCondition.NOTIFICATION_RISK, anchor = row(R.string.notification_iob_risk_without_cob_title)),
        SettingsSearchEntry(R.string.font_source, NOTIFICATION + R.string.typography, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), terms = listOf("font"), anchor = row(R.string.font_source)),
        SettingsSearchEntry(R.string.font_weight_label, NOTIFICATION + R.string.typography, Symbols.ClearAllFilled, S,
            route("settings/notification-display"), terms = listOf("bold"),
            condition = SettingsSearchCondition.NOTIFICATION_FONT_WEIGHT, anchor = row(R.string.font_weight_label)),
        SettingsSearchEntry(R.string.floatglucose, DISPLAY, Symbols.PictureInPictureFilled, S, route("settings/floating-display"),
            keywords = listOf(R.string.settings_floating_desc), terms = listOf("overlay")),
        SettingsSearchEntry(R.string.display_show_delta_title, FLOATING, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), anchor = row(R.string.display_show_delta_title)),
        SettingsSearchEntry(R.string.dynamic_island_mode, DISPLAY + R.string.floatglucose, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), keywords = listOf(R.string.dynamic_island_desc),
            anchor = SettingsSearchAnchors.FLOATING_ISLAND),
        SettingsSearchEntry(R.string.display_secondary_values, DISPLAY + R.string.floatglucose, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), anchor = SettingsSearchAnchors.FLOATING_SECONDARY),
        SettingsSearchEntry(R.string.floating_layout_reading, FLOATING + R.string.position_layout, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), keywords = listOf(R.string.floating_layout_order_desc, R.string.floating_layout_camera),
            terms = listOf("order", "arrange", "swap", "invert", "left", "right", "layout"),
            anchor = SettingsSearchAnchors.FLOATING_LAYOUT),
        SettingsSearchEntry(R.string.background, FLOATING, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), terms = listOf("opacity", "corner"), anchor = row(R.string.background)),
        SettingsSearchEntry(R.string.use_subtle_outline, FLOATING, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), anchor = row(R.string.use_subtle_outline)),
        SettingsSearchEntry(R.string.font_source, FLOATING + R.string.typography, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), terms = listOf("font"), anchor = row(R.string.font_source)),
        SettingsSearchEntry(R.string.font_weight_label, FLOATING + R.string.typography, Symbols.PictureInPictureFilled, S,
            route("settings/floating-display"), terms = listOf("bold"), anchor = row(R.string.font_weight_label)),
        SettingsSearchEntry(R.string.settings_lock_screen_title, DISPLAY, Symbols.ScreenLockPortraitFilled, S, route("settings/aod-display"),
            keywords = listOf(R.string.settings_lock_screen_desc), terms = listOf("AOD")),
        SettingsSearchEntry(R.string.display_show_delta_title, LOCK_SCREEN, Symbols.ScreenLockPortraitFilled, S,
            route("settings/aod-display"), anchor = row(R.string.display_show_delta_title)),
        SettingsSearchEntry(R.string.aod_show_on_lockscreen, DISPLAY + R.string.settings_lock_screen_title, Symbols.LockFilled, S,
            route("settings/aod-display"), terms = listOf("AOD"), anchor = SettingsSearchAnchors.AOD_LOCK_SCREEN),
        SettingsSearchEntry(R.string.font_source, LOCK_SCREEN + R.string.typography, Symbols.ScreenLockPortraitFilled, S,
            route("settings/aod-display"), terms = listOf("font"), anchor = row(R.string.font_source)),
        SettingsSearchEntry(R.string.font_weight_label, LOCK_SCREEN + R.string.typography, Symbols.ScreenLockPortraitFilled, S,
            route("settings/aod-display"), terms = listOf("bold"), anchor = row(R.string.font_weight_label)),
        SettingsSearchEntry(R.string.active_positions_randomized, LOCK_SCREEN + R.string.position_layout,
            Symbols.ScreenLockPortraitFilled, S, route("settings/aod-display"), terms = listOf("burn-in"),
            anchor = row(R.string.active_positions_randomized)),
        SettingsSearchEntry(R.string.text_alignment, LOCK_SCREEN + R.string.position_layout, Symbols.ScreenLockPortraitFilled, S,
            route("settings/aod-display"), anchor = row(R.string.text_alignment)),
        SettingsSearchEntry(R.string.show_chart, LOCK_SCREEN, Symbols.ScreenLockPortraitFilled, S,
            route("settings/aod-display"), anchor = row(R.string.show_chart)),

        // Sharing
        SettingsSearchEntry(R.string.settings_phone_apps_title, SHARING, Symbols.PhoneAndroidFilled, T, route("settings/phone-apps"),
            terms = listOf("xDrip", "AAPS", "AndroidAPS", "GlucoDataHandler", "GDH", "Glucodata", "LibreLink", "broadcast")),
        SettingsSearchEntry(R.string.settings_patched_libre_title, PHONE_APPS, Symbols.ShareFilled, T,
            route("settings/phone-apps"), keywords = listOf(R.string.settings_patched_libre_desc),
            terms = listOf("xDrip", "patched Libre", "LibreLink", "broadcast"),
            anchor = SettingsSearchAnchors.PATCHED_LIBRE),
        SettingsSearchEntry(R.string.settings_xdrip_broadcast_title, PHONE_APPS, Symbols.RadioFilled, T,
            route("settings/phone-apps"), terms = listOf("AAPS", "AndroidAPS"), anchor = SettingsSearchAnchors.XDRIP),
        SettingsSearchEntry(R.string.xdrip_follower_title, PHONE_APPS, Symbols.SyncFilled, T,
            route("settings/phone-apps"), terms = listOf("xDrip", "Follower", "NSClient"),
            anchor = SettingsSearchAnchors.XDRIP_FOLLOWER),
        SettingsSearchEntry(R.string.settings_glucodata_title, PHONE_APPS, Symbols.SendFilled, T,
            route("settings/phone-apps"), terms = listOf("GlucoDataHandler", "GDH"), anchor = SettingsSearchAnchors.GLUCODATA),
        SettingsSearchEntry(R.string.xdrip_report_as_libre2_title, PHONE_APPS, Symbols.BadgeFilled, T,
            route("settings/phone-apps"), terms = listOf("SMB", "AAPS"),
            condition = SettingsSearchCondition.LIBRE2_IDENTITY, anchor = SettingsSearchAnchors.LIBRE2_IDENTITY),
        SettingsSearchEntry(R.string.settings_app_trend_title, PHONE_APPS, Symbols.TrendingUpFilled, T,
            route("settings/phone-apps"), keywords = listOf(R.string.settings_app_trend_desc),
            condition = SettingsSearchCondition.APP_TREND, anchor = SettingsSearchAnchors.APP_TREND),
        SettingsSearchEntry(R.string.health_connect_title, SHARING, Symbols.HealthAndSafetyFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.settings_health_connect_desc)),
        SettingsSearchEntry(R.string.health_connect_export_glucose_title, HEALTH_CONNECT, Symbols.WaterDropFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.health_connect_export_glucose_desc), terms = listOf("Health Connect", "export"),
            anchor = SettingsSearchAnchors.HEALTH_CONNECT_GLUCOSE_EXPORT),
        SettingsSearchEntry(R.string.health_connect_import_activity_title, HEALTH_CONNECT, Symbols.DirectionsRunFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.journal_import_health_activity_desc), terms = listOf("Health Connect", "steps", "workouts", "exercise", "activity"),
            anchor = SettingsSearchAnchors.JOURNAL_HEALTH_ACTIVITY),
        SettingsSearchEntry(R.string.health_connect_import_weight_title, HEALTH_CONNECT, Symbols.MonitorWeightFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.journal_import_health_weight_desc), terms = listOf("Health Connect", "weight", "scale", "kg"),
            anchor = SettingsSearchAnchors.JOURNAL_HEALTH_WEIGHT),
        SettingsSearchEntry(R.string.health_connect_import_blood_pressure_title, HEALTH_CONNECT, Symbols.SpeedFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.health_connect_import_blood_pressure_desc), terms = listOf("Health Connect", "blood pressure", "mmHg", "BP"),
            anchor = SettingsSearchAnchors.JOURNAL_HEALTH_BLOOD_PRESSURE),
        SettingsSearchEntry(R.string.health_connect_import_heart_rate_title, HEALTH_CONNECT, Symbols.FavoriteFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.heart_rate_chart_desc), terms = listOf("Health Connect", "bpm", "heart rate"),
            anchor = SettingsSearchAnchors.HEALTH_CONNECT_HEART_RATE),
        SettingsSearchEntry(R.string.health_connect_import_resting_heart_rate_title, HEALTH_CONNECT, Symbols.FavoriteFilled, T,
            route("settings/health-connect"), condition = SettingsSearchCondition.HEALTH_CONNECT,
            keywords = listOf(R.string.health_connect_import_resting_heart_rate_desc), terms = listOf("Health Connect", "bpm", "pulse", "resting"),
            anchor = SettingsSearchAnchors.HEALTH_CONNECT_RESTING_HEART_RATE),
        SettingsSearchEntry(R.string.nightscout_settings_title, SHARING, Symbols.CloudUploadFilled, T, route("settings/nightscout"),
            keywords = listOf(R.string.nightscout_desc)),
        SettingsSearchEntry(R.string.nightscout_send_treatments, NIGHTSCOUT, Symbols.MedicationFilled, T,
            route("settings/nightscout"), terms = listOf("treatments"), condition = SettingsSearchCondition.JOURNAL,
            anchor = SettingsSearchAnchors.NIGHTSCOUT_SEND_TREATMENTS),
        SettingsSearchEntry(R.string.nightscout_send_long_insulin, NIGHTSCOUT, Symbols.MedicationFilled, T,
            route("settings/nightscout"), terms = listOf("basal"), condition = SettingsSearchCondition.NIGHTSCOUT_LONG_INSULIN,
            anchor = row(R.string.nightscout_send_long_insulin)),
        SettingsSearchEntry(R.string.nightscout_follow_interval_title, NIGHTSCOUT, Symbols.TimerFilled, T,
            route("settings/nightscout"), condition = SettingsSearchCondition.NIGHTSCOUT_FOLLOW,
            anchor = row(R.string.nightscout_follow_interval_title)),
        SettingsSearchEntry(R.string.nightscout_follow_use_v3_api, NIGHTSCOUT, Symbols.ApiFilled, T,
            route("settings/nightscout"), terms = listOf("API", "JWT"), condition = SettingsSearchCondition.NIGHTSCOUT_FOLLOW,
            anchor = row(R.string.nightscout_follow_use_v3_api)),
        SettingsSearchEntry(R.string.nightscout_receive_amounts, NIGHTSCOUT, Symbols.CloudDownloadFilled, T,
            route("settings/nightscout"), terms = listOf("treatments"), condition = SettingsSearchCondition.NIGHTSCOUT_UPLOAD_JOURNAL,
            anchor = SettingsSearchAnchors.NIGHTSCOUT_RECEIVE_TREATMENTS),
        SettingsSearchEntry(R.string.nightscout_upload_iob, NIGHTSCOUT, Symbols.CloudUploadFilled, T,
            route("settings/nightscout"), terms = listOf("IOB"), condition = SettingsSearchCondition.NIGHTSCOUT_UPLOAD_JOURNAL,
            anchor = SettingsSearchAnchors.NIGHTSCOUT_UPLOAD_IOB),
        SettingsSearchEntry(R.string.nightscout_upload_sensor_start, NIGHTSCOUT, Symbols.CloudUploadFilled, T,
            route("settings/nightscout"), condition = SettingsSearchCondition.NIGHTSCOUT_UPLOAD,
            anchor = row(R.string.nightscout_upload_sensor_start)),
        SettingsSearchEntry(R.string.nightscout_use_v3_api, NIGHTSCOUT, Symbols.ApiFilled, T,
            route("settings/nightscout"), terms = listOf("API", "JWT"), condition = SettingsSearchCondition.NIGHTSCOUT_UPLOAD,
            anchor = SettingsSearchAnchors.NIGHTSCOUT_V3),
        SettingsSearchEntry(R.string.libreview_config, SHARING, Symbols.CloudFilled, T, route("settings/libreview"),
            keywords = listOf(R.string.libreview_desc), terms = listOf("Abbott"),
            condition = SettingsSearchCondition.LIBREVIEW),
        SettingsSearchEntry(R.string.libreview_russia, LIBREVIEW, Symbols.PublicFilled, T, route("settings/libreview"),
            condition = SettingsSearchCondition.LIBREVIEW, anchor = row(R.string.libreview_russia)),
        SettingsSearchEntry(R.string.libreview_current, LIBREVIEW, Symbols.ShowChartFilled, T, route("settings/libreview"),
            condition = SettingsSearchCondition.LIBREVIEW, anchor = row(R.string.libreview_current)),
        SettingsSearchEntry(R.string.libreview_is_viewed, LIBREVIEW, Symbols.VisibilityFilled, T, route("settings/libreview"),
            condition = SettingsSearchCondition.LIBREVIEW, anchor = row(R.string.libreview_is_viewed)),
        SettingsSearchEntry(R.string.libreview_send_numbers, LIBREVIEW, Symbols.InsightsFilled, T, route("settings/libreview"),
            condition = SettingsSearchCondition.LIBREVIEW, anchor = row(R.string.libreview_send_numbers)),
        SettingsSearchEntry(R.string.libreview_official_end, SHARING + R.string.libreview_config, Symbols.EventBusyFilled, T,
            route("settings/libreview"), condition = SettingsSearchCondition.LIBREVIEW,
            anchor = SettingsSearchAnchors.LIBREVIEW_OFFICIAL_END),
        SettingsSearchEntry(R.string.dexcom_share_title, SHARING, Symbols.CloudUploadFilled, T, route("settings/dexcom-share"),
            keywords = listOf(R.string.dexcom_share_desc), condition = SettingsSearchCondition.DEXCOM_SHARE),
        SettingsSearchEntry(R.string.syai_cloud, SHARING, Symbols.CloudFilled, T, route("settings/syai"),
            keywords = listOf(R.string.syai_invitations, R.string.syai_reports, R.string.syai_history, R.string.syai_upload_glucose),
            condition = SettingsSearchCondition.SYAI),
        SettingsSearchEntry(R.string.lumiflex_cloud_title, SHARING, Symbols.CloudUploadFilled, T, route("settings/lumiflex"),
            keywords = listOf(R.string.lumiflex_cloud_subtitle), condition = SettingsSearchCondition.LUMIFLEX),
        SettingsSearchEntry(R.string.clarity_title, SHARING, Symbols.CloudUploadFilled, T, route("settings/clarity"),
            keywords = listOf(R.string.clarity_desc, R.string.clarity_send_enabled), terms = listOf("Clarity", "Dexcom", "clinic"),
            condition = SettingsSearchCondition.CLARITY),
        SettingsSearchEntry(R.string.clarity_change_start, CLARITY, Symbols.DateRangeFilled, T, route("settings/clarity"),
            keywords = listOf(R.string.clarity_change_start_title), condition = SettingsSearchCondition.CLARITY,
            anchor = row(R.string.clarity_change_start)),
        SettingsSearchEntry(R.string.clarity_use_history, CLARITY, Symbols.HistoryFilled, T, route("settings/clarity"),
            keywords = listOf(R.string.clarity_use_history_desc), terms = listOf("Libre 3"),
            condition = SettingsSearchCondition.CLARITY, anchor = row(R.string.clarity_use_history)),
        SettingsSearchEntry(R.string.clarity_send_journal, CLARITY, Symbols.EditNoteFilled, T, route("settings/clarity"),
            keywords = listOf(R.string.clarity_send_journal_desc), terms = listOf("carbs", "insulin", "journal", "Clarity"),
            condition = SettingsSearchCondition.CLARITY_JOURNAL, anchor = row(R.string.clarity_send_journal)),
        SettingsSearchEntry(R.string.mq_account_title, SHARING, Symbols.AccountCircleFilled, T, route("settings/mq-account"),
            keywords = listOf(R.string.settings_mq_account_desc), terms = listOf("Glutec"),
            condition = SettingsSearchCondition.MQ_ACCOUNT),
        SettingsSearchEntry(R.string.ottai_setup_title, SHARING, Symbols.SensorsFilled, T, route("settings/ottai"),
            keywords = listOf(R.string.settings_ottai_desc), condition = SettingsSearchCondition.OTTAI),
        SettingsSearchEntry(R.string.mirror, SHARING, Symbols.DevicesFilled, T, route("settings/mirror"),
            keywords = listOf(R.string.settings_mirror_desc, R.string.mirror_send_data, R.string.mirror_receive_data),
            terms = listOf("clone", "follower", "QR")),
        SettingsSearchEntry(R.string.mirror_background_liveness, MIRROR, Symbols.BatterySaverFilled, T,
            route("settings/mirror"), condition = SettingsSearchCondition.MIRROR_CONNECTIONS,
            anchor = row(R.string.mirror_background_liveness)),
        SettingsSearchEntry(R.string.clone_network_settings, MIRROR, Symbols.HubFilled, T, route("settings/turnserver"),
            keywords = listOf(R.string.clone_network_summary), terms = listOf("TURN", "STUN", "ICE")),
        SettingsSearchEntry(R.string.clone_allow_fallback_servers, CLONE_NETWORK, Symbols.AltRouteFilled, T,
            route("settings/turnserver"), condition = SettingsSearchCondition.CLONE_CUSTOM_SERVER,
            anchor = row(R.string.clone_allow_fallback_servers), otherwise = row(R.string.use_custom_rendezvous_server)),
        SettingsSearchEntry(R.string.clone_local_short, CLONE_NETWORK, Symbols.LanFilled, T,
            route("settings/turnserver"), terms = listOf("LAN"), anchor = row(R.string.clone_local_short)),
        SettingsSearchEntry(R.string.clone_stun_short, CLONE_NETWORK, Symbols.HubFilled, T,
            route("settings/turnserver"), anchor = row(R.string.clone_stun_short)),
        SettingsSearchEntry(R.string.clone_prefer_ipv4, CLONE_NETWORK, Symbols.SettingsEthernetFilled, T,
            route("settings/turnserver"), terms = listOf("IPv6"), anchor = row(R.string.clone_prefer_ipv4)),
        SettingsSearchEntry(R.string.use_custom_rendezvous_server, CLONE_NETWORK, Symbols.DnsFilled, T,
            route("settings/turnserver"), anchor = row(R.string.use_custom_rendezvous_server)),
        SettingsSearchEntry(R.string.verify_rendezvous_certificate, CLONE_NETWORK, Symbols.VerifiedUserFilled, T,
            route("settings/turnserver"), terms = listOf("TLS", "SSL"), condition = SettingsSearchCondition.CLONE_CUSTOM_RENDEZVOUS,
            anchor = row(R.string.verify_rendezvous_certificate), otherwise = row(R.string.use_custom_rendezvous_server)),
        SettingsSearchEntry(R.string.use_custom_turn_server, CLONE_NETWORK, Symbols.CloudQueueFilled, T,
            route("settings/turnserver"), terms = listOf("TURN"), anchor = row(R.string.use_custom_turn_server)),
        SettingsSearchEntry(R.string.webserver, SHARING, Symbols.DnsFilled, T, route("settings/webserver"),
            keywords = listOf(R.string.settings_webserver_desc), terms = listOf("HTTP", "HTTPS", "17580")),
        SettingsSearchEntry(R.string.webserver_share_treatments, WEB_SERVER, Symbols.DnsFilled, T, route("settings/webserver"),
            keywords = listOf(R.string.webserver_share_treatments_desc), terms = listOf("treatments", "bolus", "journal"),
            anchor = row(R.string.webserver_share_treatments)),
        SettingsSearchEntry(R.string.localonly, WEB_SERVER, Symbols.DevicesFilled, T, route("settings/webserver"),
            anchor = row(R.string.localonly)),
        SettingsSearchEntry(R.string.port, WEB_SERVER, Symbols.SettingsEthernetFilled, T, route("settings/webserver"),
            terms = listOf("17580"), anchor = row(R.string.port)),
        SettingsSearchEntry(R.string.usessl, WEB_SERVER, Symbols.LockFilled, T, route("settings/webserver"),
            terms = listOf("HTTPS", "TLS", "certificate"), anchor = row(R.string.usessl)),
        SettingsSearchEntry(R.string.outbound_api_title, SHARING, Symbols.WebhookFilled, T, route("settings/outbound-api"),
            keywords = listOf(R.string.outbound_api_desc), terms = listOf("Telegram", "Slack", "webhook", "SMS")),

        // Devices
        SettingsSearchEntry(R.string.watches, DEVICES, Symbols.WatchFilled, P, route("settings/watch"),
            terms = listOf("Wear OS", "WearOS", "Garmin", "Kerfstok", "Watchdrip", "Gadgetbridge")),
        SettingsSearchEntry(R.string.watch_forwarding_title, WATCH, Symbols.SendFilled, P,
            route("settings/watch"), terms = listOf("notification"), anchor = row(R.string.watch_forwarding_title)),
        SettingsSearchEntry(R.string.watch_forwarding_interval_title, WATCH, Symbols.TimerFilled, P,
            route("settings/watch"), condition = SettingsSearchCondition.WATCH_FORWARDING_INTERVAL,
            anchor = row(R.string.watch_forwarding_interval_title), otherwise = row(R.string.watch_forwarding_title)),
        SettingsSearchEntry(R.string.wear_os_title, WATCH, Symbols.WatchFilled, P,
            route("settings/watch"), terms = listOf("WearOS"), anchor = row(R.string.wear_os_title)),
        SettingsSearchEntry(R.string.wear_open_status_title, WATCH + R.string.wear_os_title, Symbols.WatchFilled, P,
            route("settings/watch/wearos-config"), keywords = listOf(R.string.wearos_config_title)),
        SettingsSearchEntry(R.string.wear_updates_title, WATCH + R.string.wear_os_title, Symbols.DownloadFilled, P,
            route("settings/watch/wearos-config"), keywords = listOf(R.string.wear_setup_watch), terms = listOf("APK", "Wear OS", "ADB"), anchor = row(R.string.wear_updates_title)),
        SettingsSearchEntry(R.string.wear_alarms_title, WATCH + R.string.wear_os_title, Symbols.NotificationsFilled, P,
            route("settings/alerts")),
        SettingsSearchEntry(R.string.wear_auto_sensor_switch, WATCH + R.string.wear_os_title, Symbols.SwapHorizFilled, P,
            route("settings/watch/wearos-config"), anchor = row(R.string.wear_auto_sensor_switch)),
        SettingsSearchEntry(R.string.wear_direct_sensor_on_watch, WATCH + R.string.wear_os_title, Symbols.WatchFilled, P,
            route("settings/watch/wearos-config"), anchor = row(R.string.wear_direct_sensor_on_watch)),
        SettingsSearchEntry(R.string.watch_enter_amounts, WATCH + R.string.wear_os_title, Symbols.EditFilled, P,
            route("settings/watch/wearos-config"), anchor = row(R.string.watch_enter_amounts)),
        SettingsSearchEntry(R.string.garmin_status_title, WATCH, Symbols.WatchFilled, P,
            route("settings/watch/garmin-status"), terms = listOf("Kerfstok", "Connect IQ")),
        SettingsSearchEntry(R.string.darkmode, WATCH + R.string.garmin_status_title, Symbols.DarkModeFilled, P,
            route("settings/watch/garmin-status"), terms = listOf("Garmin"), anchor = row(R.string.darkmode)),
        SettingsSearchEntry(R.string.insulin_pens_title, DEVICES, Symbols.VaccinesFilled, P, route("settings/insulin-pens"),
            keywords = listOf(R.string.insulin_pens_desc), terms = listOf("NovoPen", "NFC")),
        SettingsSearchEntry(R.string.insulin_pen_background_title, DEVICES + R.string.insulin_pens_title, Symbols.NfcFilled, P,
            route("settings/insulin-pens"), terms = listOf("NFC"), anchor = row(R.string.insulin_pen_background_title)),
        SettingsSearchEntry(R.string.meterlist, DEVICES, Symbols.BloodtypeFilled, P, route("settings/glucose-meters"),
            keywords = listOf(R.string.glucose_meters_desc)),
        SettingsSearchEntry(R.string.libre3_managed_title, DEVICES, Symbols.NfcFilled, P, route("settings/libre3"),
            keywords = listOf(R.string.libre3_managed_settings_desc), terms = listOf("Libre 3", "Libre 3 Plus", "Lingo", "NFC"),
            condition = SettingsSearchCondition.LIBRE3),
        SettingsSearchEntry(R.string.libre3_managed_receiver_account, DEVICES + R.string.libre3_managed_title,
            Symbols.KeyFilled, P, route("settings/libre3"), condition = SettingsSearchCondition.LIBRE3,
            anchor = row(R.string.libre3_managed_receiver_account)),

        // Backup and restore
        SettingsSearchEntry(R.string.scheduled_backup_title, BACKUP, Symbols.BackupFilled, S, action(SettingsSearchAction.BACKUPS)),
        SettingsSearchEntry(R.string.settings_export_title, BACKUP, Symbols.UploadFilled, S, action(SettingsSearchAction.EXPORT),
            keywords = listOf(R.string.export_data_settings_desc), terms = listOf("CSV")),
        SettingsSearchEntry(R.string.settings_import_title, BACKUP, Symbols.FolderOpenFilled, S, action(SettingsSearchAction.IMPORT),
            keywords = listOf(R.string.import_data_settings_desc), terms = listOf("CSV", "restore")),

        // Advanced
        SettingsSearchEntry(R.string.debug_logs, ADVANCED, Symbols.BugReportFilled, N, route("settings/debug"),
            keywords = listOf(R.string.debug_logs_desc), terms = listOf("logcat", "trace")),
        SettingsSearchEntry(R.string.cgm_readiness_title, ADVANCED, Symbols.SecurityFilled, N, route("settings/cgm-readiness"),
            keywords = listOf(R.string.cgm_readiness_settings_desc), terms = listOf("CGM readiness")),
        SettingsSearchEntry(R.string.settings_sensor_connection_title, ADVANCED, Symbols.BluetoothFilled, N,
            route("settings/sensor-connection"), keywords = listOf(R.string.settings_sensor_connection_desc)),
        SettingsSearchEntry(R.string.sensor_handover_title, CONNECTION, Symbols.SwapHorizFilled, N,
            route("settings/sensor-connection"), anchor = SettingsSearchAnchors.HANDOVER),
        SettingsSearchEntry(R.string.settings_turbo_title, CONNECTION, Symbols.SpeedFilled, N,
            route("settings/sensor-connection"), terms = listOf("Turbo"), anchor = SettingsSearchAnchors.TURBO),
        SettingsSearchEntry(R.string.settings_autoconnect_title, CONNECTION, Symbols.AutorenewFilled, N,
            route("settings/sensor-connection"), terms = listOf("AutoConnect"), anchor = SettingsSearchAnchors.AUTOCONNECT),
        SettingsSearchEntry(R.string.freeze_displayed_values, ADVANCED, Symbols.LockFilled, N,
            action(SettingsSearchAction.KEEP_DISPLAYED_VALUES)),
        SettingsSearchEntry(R.string.restricted_mode_title, ADVANCED, Symbols.ChildCareFilled, N,
            route("settings/restricted-mode"), keywords = listOf(R.string.restricted_mode_desc),
            terms = listOf("PIN", "child", "kid", "parental", "elderly", "simple")),
        SettingsSearchEntry(R.string.restricted_pin_title, RESTRICTED, Symbols.PasswordFilled, N,
            route("settings/restricted-mode"), terms = listOf("PIN"), anchor = row(R.string.restricted_pin_title)),
        SettingsSearchEntry(R.string.restricted_biometric_title, RESTRICTED, Symbols.FingerprintFilled, N,
            route("settings/restricted-mode"), condition = SettingsSearchCondition.RESTRICTED_BIOMETRICS,
            anchor = row(R.string.restricted_biometric_title)),
        SettingsSearchEntry(R.string.restricted_allow_sensor_change, RESTRICTED, Symbols.SensorsFilled, N,
            route("settings/restricted-mode"), anchor = row(R.string.restricted_allow_sensor_change)),
        SettingsSearchEntry(R.string.restricted_allow_journal, RESTRICTED, Symbols.EditNoteFilled, N,
            route("settings/restricted-mode"), condition = SettingsSearchCondition.JOURNAL,
            anchor = row(R.string.restricted_allow_journal)),
        SettingsSearchEntry(R.string.restricted_allow_alarm_stop, RESTRICTED, Symbols.AlarmOffFilled, N,
            route("settings/restricted-mode"), anchor = row(R.string.restricted_allow_alarm_stop)),

        // Danger zone: restart acts at once, as its row does; the rest ask for confirmation.
        SettingsSearchEntry(R.string.restart_app, DANGER, Symbols.RefreshFilled, E, action(SettingsSearchAction.RESTART),
            keywords = listOf(R.string.restart_app_desc)),
        SettingsSearchEntry(R.string.clear_history, DANGER, Symbols.HistoryFilled, E, action(SettingsSearchAction.CLEAR_HISTORY)),
        SettingsSearchEntry(R.string.factory_reset, DANGER, Symbols.WarningFilled, E, action(SettingsSearchAction.FACTORY_RESET)),
    )
}
