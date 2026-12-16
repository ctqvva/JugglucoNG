package tk.glucodata.ui.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.alerts.AlertConfig
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.CustomAlertConfig
import tk.glucodata.alerts.CustomAlertType

class AlertSummaryCategoriesTests {

    @Test
    fun everyVisibleAlertTypeMapsToSummaryCategory() {
        for (type in AlertType.settingsEntries) {
            assertNotNull(
                "Expected summary category for ${type.name}",
                alertSummaryCategoryFor(type),
            )
        }
    }

    @Test
    fun legacyOnlyAlertTypesAreExcluded() {
        assertNull(alertSummaryCategoryFor(AlertType.AVAILABLE))
        assertNull(alertSummaryCategoryFor(AlertType.AMOUNT))
        assertTrue(
            activeAlertSummaryCategories(
                configs = listOf(
                    AlertConfig(AlertType.AVAILABLE, enabled = true),
                    AlertConfig(AlertType.AMOUNT, enabled = true),
                ),
                customAlerts = emptyList(),
            ).isEmpty()
        )
    }

    @Test
    fun allDisabledReturnsEmpty() {
        val configs = AlertType.settingsEntries.map { AlertConfig(it, enabled = false) }
        val customAlerts = listOf(
            CustomAlertConfig(name = "Custom Low", type = CustomAlertType.LOW, enabled = false),
            CustomAlertConfig(name = "Custom High", type = CustomAlertType.HIGH, enabled = false),
        )

        assertTrue(activeAlertSummaryCategories(configs, customAlerts).isEmpty())
    }

    @Test
    fun togglingCategoriesUpdatesSummaryInCanonicalOrder() {
        val configs = listOf(
            AlertConfig(AlertType.LOSS, enabled = true),
            AlertConfig(AlertType.HIGH, enabled = true),
            AlertConfig(AlertType.VERY_HIGH, enabled = true),
            AlertConfig(AlertType.LOW, enabled = false),
            AlertConfig(AlertType.FALLING_FAST, enabled = false),
        )

        assertEquals(
            listOf(AlertSummaryCategory.HIGHS, AlertSummaryCategory.SENSOR),
            activeAlertSummaryCategories(configs, emptyList()),
        )

        val withoutSignalLoss = configs.map {
            if (it.type == AlertType.LOSS) it.copy(enabled = false) else it
        }
        assertEquals(
            listOf(AlertSummaryCategory.HIGHS),
            activeAlertSummaryCategories(withoutSignalLoss, emptyList()),
        )
    }

    @Test
    fun trendAndSensorSubtypesMapToTheirCategories() {
        assertEquals(
            listOf(AlertSummaryCategory.TRENDS),
            activeAlertSummaryCategories(
                configs = listOf(AlertConfig(AlertType.PRE_LOW, enabled = true)),
                customAlerts = emptyList(),
            ),
        )
        assertEquals(
            listOf(AlertSummaryCategory.SENSOR),
            activeAlertSummaryCategories(
                configs = listOf(AlertConfig(AlertType.SENSOR_EXPIRY, enabled = true)),
                customAlerts = emptyList(),
            ),
        )
    }

    @Test
    fun customAlertsContributeToLowsAndHighs() {
        val customAlerts = listOf(
            CustomAlertConfig(name = "Night low", type = CustomAlertType.LOW, enabled = true),
            CustomAlertConfig(name = "Post-meal", type = CustomAlertType.HIGH, enabled = false),
        )

        assertEquals(
            listOf(AlertSummaryCategory.LOWS),
            activeAlertSummaryCategories(emptyList(), customAlerts),
        )
    }
}
