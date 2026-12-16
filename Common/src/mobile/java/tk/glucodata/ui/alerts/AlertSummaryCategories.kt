package tk.glucodata.ui.alerts

import androidx.annotation.StringRes
import tk.glucodata.R
import tk.glucodata.alerts.AlertConfig
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.CustomAlertConfig
import tk.glucodata.alerts.CustomAlertType

/**
 * High-level alert categories summarized on the Settings screen's "Alerts and alarms" row.
 * Mirrors the four sections in [AlertSettingsScreen] so toggling individual alert types
 * immediately reflects in the summary.
 */
enum class AlertSummaryCategory(@StringRes val labelResId: Int) {
    LOWS(R.string.settings_alerts_cat_lows),
    HIGHS(R.string.settings_alerts_cat_highs),
    TRENDS(R.string.settings_alerts_cat_trends),
    SENSOR(R.string.settings_alerts_cat_sensor),
}

internal fun alertSummaryCategoryFor(type: AlertType): AlertSummaryCategory? = when (type) {
    AlertType.LOW,
    AlertType.VERY_LOW -> AlertSummaryCategory.LOWS

    AlertType.HIGH,
    AlertType.VERY_HIGH,
    AlertType.PERSISTENT_HIGH -> AlertSummaryCategory.HIGHS

    AlertType.FALLING_FAST,
    AlertType.RISING_FAST,
    AlertType.PRE_LOW,
    AlertType.PRE_HIGH -> AlertSummaryCategory.TRENDS

    AlertType.MISSED_READING,
    AlertType.LOSS,
    AlertType.SIGNAL_RESTORED,
    AlertType.SENSOR_EXPIRY -> AlertSummaryCategory.SENSOR

    AlertType.AVAILABLE,
    AlertType.AMOUNT -> null
}

internal fun alertSummaryCategoryFor(type: CustomAlertType): AlertSummaryCategory = when (type) {
    CustomAlertType.LOW -> AlertSummaryCategory.LOWS
    CustomAlertType.HIGH -> AlertSummaryCategory.HIGHS
}

fun activeAlertSummaryCategories(
    configs: Iterable<AlertConfig>,
    customAlerts: Iterable<CustomAlertConfig>,
): List<AlertSummaryCategory> {
    val active = mutableSetOf<AlertSummaryCategory>()
    for (config in configs) {
        if (config.enabled) {
            alertSummaryCategoryFor(config.type)?.let { active.add(it) }
        }
    }
    for (custom in customAlerts) {
        if (custom.enabled) {
            active.add(alertSummaryCategoryFor(custom.type))
        }
    }
    return AlertSummaryCategory.entries.filter { it in active }
}
