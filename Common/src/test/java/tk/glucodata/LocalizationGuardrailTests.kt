package tk.glucodata

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The localization mistakes reported on #1048, each kept from coming back by reading the
 * sources and resources (no device, no Robolectric):
 *
 * - the language picker kept its own hard-coded list beside `locales_config.xml`;
 * - the font-weight choices borrowed the theme's "Light", which translators rightly
 *   translated as a colour;
 * - driver status lines and calibration algorithm names were English literals in code that
 *   the UI guardrails never scan (`scripts/ui-guardrails.py` reads `ui/` only).
 */
class LocalizationGuardrailTests {
    private fun dir(vararg candidates: String): File = candidates.map(::File).first { it.isDirectory }

    private val resDir = dir("src/main/res", "Common/src/main/res")
    private val mobileUi = dir("src/mobile/java/tk/glucodata/ui", "Common/src/mobile/java/tk/glucodata/ui")
    private val drivers = dir("src/main/java/tk/glucodata/drivers", "Common/src/main/java/tk/glucodata/drivers")
    private val defaultStrings = File(resDir, "values/strings.xml")

    /** `values-de` → de, `values-pt-rBR` → pt-BR. Ignore non-locale qualifiers. */
    private val languageFolder = Regex("""values-([a-z]{2,3})(?:-r([A-Z]{2}))?""")

    private val localeStrings: Map<String, File> =
        resDir.listFiles()!!.mapNotNull { folder ->
            val (language, region) = languageFolder.matchEntire(folder.name)?.destructured ?: return@mapNotNull null
            val tag = if (region.isEmpty()) language else "$language-$region"
            File(folder, "strings.xml").takeIf { it.isFile }?.let { tag to it }
        }.toMap()

    private fun value(file: File, key: String): String? =
        Regex("""<string name="$key"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(file.readText())?.groupValues?.get(1)

    private fun localesConfigTags(): List<String> =
        Regex("""<locale\s+android:name="([^"]+)"""")
            .findAll(File(resDir, "xml/locales_config.xml").readText())
            .map { it.groupValues[1] }
            .toList()

    @Test
    fun percentagePhrasesAcceptACompleteLocalizedPercentage() {
        val expected = mapOf(
            "stats_coverage_active" to listOf("%1\$s"),
            "journal_active_now_percent" to listOf("%1\$s"),
            "journal_active_insulin_summary" to listOf("%1\$d", "%2\$s", "%3\$s"),
        )
        val placeholders = Regex("%[0-9]+\\$[ds]")
        for ((language, file) in localeStrings + ("en" to defaultStrings)) {
            for ((key, arguments) in expected) {
                val phrase = value(file, key)
                assertNotNull("values-$language: missing $key", phrase)
                assertEquals(
                    "values-$language: $key argument types",
                    arguments.sorted(),
                    placeholders.findAll(phrase!!).map { it.value }.toList().sorted(),
                )
                assertTrue("values-$language: $key hardcodes a percent sign", "%%" !in phrase)
            }
        }
    }

    @Test
    fun dashboardAndJournalInsulinSummaryUseFormattedPercentages() {
        val summaryCall = Regex(
            """R\.string\.journal_active_insulin_summary,\s*summary\.activeEntryCount,\s*(?:totalUnitsLabel|formatJournalDose\(summary\.totalUnits(?:,\s*quantityLocale)?\)),\s*formatUiPercent\(summary\.weightedActivityPercent\.toFloat\(\)\)""",
        )
        for (path in listOf("DashboardChart.kt", "journal/JournalScreen.kt")) {
            assertTrue(path, summaryCall.containsMatchIn(File(mobileUi, path).readText()))
        }
    }

    @Test
    fun localesConfigListsExactlyTheShippedTranslations() {
        // The picker offers locales_config.xml, so a translation missing from it is never
        // offered, and an entry without a translation would switch the app to English.
        val tags = localesConfigTags()
        assertEquals("duplicate entries in locales_config.xml", tags.size, tags.toSet().size)
        assertTrue("locales_config.xml must list the default language", "en" in tags)
        assertEquals(localeStrings.keys, tags.toSet() - "en")
    }

    @Test
    fun localizedResourcesDoNotOverrideBuildVariantAppLabels() {
        assertNotNull("missing default app_name", value(defaultStrings, "app_name"))
        for ((language, file) in localeStrings) {
            // A locale-qualified value would win over the default app_name supplied by Dub/Dub 2.
            assertNull("values-$language: app_name must come from the build variant", value(file, "app_name"))
        }
    }

    /** Keys added for #1048, and the locales where the English word is also the right one. */
    private val newKeys = listOf(
        "font_weight_light", "font_weight_regular", "font_weight_medium",
        "calibration_algorithm_sane_weighted_ols_title", "calibration_algorithm_sane_weighted_ols_desc",
        "calibration_algorithm_xdrip_median_slope_title", "calibration_algorithm_xdrip_median_slope_desc",
        "calibration_algorithm_time_weighted_robust_title", "calibration_algorithm_time_weighted_robust_desc",
        "calibration_algorithm_elastic_interpolation_title", "calibration_algorithm_elastic_interpolation_desc",
        "calibration_algorithm_adaptive_ensemble_title", "calibration_algorithm_adaptive_ensemble_desc",
        "sensor_status_idle", "sensor_status_paused", "sensor_status_searching", "sensor_status_connecting",
        "sensor_status_discovering", "sensor_status_discovering_services", "sensor_status_subscribing",
        "sensor_status_authenticating", "sensor_status_handshaking", "sensor_status_syncing_time",
        "sensor_status_waiting_for_data", "sensor_status_error", "sensor_status_streaming_awaiting_data",
        "ottai_status_needs_cloud_bind", "anytime_status_fetching_history", "anytime_status_ending_cycle", "anytime_status_end_cycle_failed",
        "language_available_title",
        "anytime_setup_qr_invalid", "anytime_setup_qr_wrong_label", "anytime_setup_qr_accepted",
        // Seen in English on the sensor card in ten languages, with the dialogs its buttons open.
        "sensors_title", "disconnect", "reconnect", "reset_sensor", "sensor_started", "auto_reset_title",
        "disconnect_sensor_title", "disconnect_sensor_desc", "wipe_data",
        "reconnect_sensor_title", "reconnect_sensor_desc", "reset_sensor_title", "reset_sensor_desc",
        // On/off on the alert, journal, calibration and mirror screens.
        "enabled_status", "disabled_status",
        "libre_reader_title", "libre_reader_connecting", "libre_reader_reading", "libre_reader_nothing_body",
        "libre_reader_failed", "libre_reader_permission_denied", "libre_reader_unplugged", "libre_reader_journal_from",
        "libre_reader_note_rapid_nodose", "libre_reader_note_long_nodose", "libre_reader_note_meal_nodose",
        "libre_reader_note_medication", "libre_reader_glucose", "libre_reader_rapid", "libre_reader_long",
        "libre_reader_done", "libre_reader_merged", "libre_reader_some_failed", "journal_source_reader",
        // Existing settings and sensor management labels that still contained English.
        "advanced_title", "calibration_algorithm", "forget_sensor_desc", "forget_sensor_title",
        "keep_auto_calibration", "keep_data", "last_ble_status", "no_sensor_description",
        "sensor_address", "theme_light", "theme_system", "theme_title", "unified_reset_desc",
    )
    private val sameAsEnglish = mapOf(
        "font_weight_medium" to setOf("nl", "sv"),
        "sensor_status_error" to setOf("es"),
    )

    @Test
    fun theNewStringsAreTranslatedEverywhereWithTheirPlaceholders() {
        val placeholders = Regex("""%[0-9]+\$[ds]""")
        for ((language, file) in localeStrings) {
            for (key in newKeys) {
                val english = value(defaultStrings, key)
                assertNotNull("values: missing $key", english)
                val translated = value(file, key)
                assertNotNull("values-$language: missing $key", translated)
                if (language !in sameAsEnglish[key].orEmpty()) {
                    assertTrue("values-$language: $key is still English", translated != english)
                }
                assertEquals(
                    "values-$language: $key changed its format arguments",
                    placeholders.findAll(english!!).map { it.value }.toList(),
                    placeholders.findAll(translated!!).map { it.value }.toList(),
                )
            }
        }
    }

    /** Screen and row titles: each starts with a capital and is not cut short. */
    private val titles = listOf("languagename", "settings", "system_default", "language_available_title", "sensors_title")

    @Test
    fun titlesAreWholeCapitalisedWords() {
        // be had "мова" as the Language page title; uk had "Налашт." as the Settings title.
        for ((language, file) in localeStrings + ("en" to defaultStrings)) {
            for (key in titles) {
                val title = value(file, key)
                assertNotNull("values-$language: missing $key", title)
                assertTrue("values-$language: $key \"$title\" starts lower-case", !title!!.first().isLowerCase())
                assertTrue("values-$language: $key \"$title\" is abbreviated", !title.endsWith("."))
            }
        }
    }

    @Test
    fun aPausedSensorSaysPaused() {
        // It said "Disabled" beside a play button: pausing is not disabling.
        val card = File(mobileUi, "SensorCard.kt").readText()
        assertTrue(card.contains("val pausedText = stringResource(R.string.sensor_status_paused)"))
    }

    @Test
    fun theSensorsTabIsNamedLikeItsScreen() {
        // `sensor` is also "Sensor <name> ready in …" in the NFC scan message, so it is singular
        // in many languages; the tab read "Sensor" over a screen titled "Sensory".
        val navigation = File(mobileUi, "MainNavigation.kt").readText()
        assertTrue(Regex("""NavItem\("sensors",\s*stringResource\(R\.string\.sensors_title\)""").containsMatchIn(navigation))
    }

    @Test
    fun fontWeightChoicesUseFontWeightNames() {
        // A font weight is not a theme: "Light" there is "浅色" (light colour) in Chinese.
        val choice = Regex(
            """SettingsChoice\(\s*title\s*=\s*stringResource\(R\.string\.font_weight_label\)(.*?)selectedOption""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val expected = listOf("font_weight_light", "font_weight_regular", "font_weight_medium")
        val found = mobileUi.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            choice.findAll(file.readText()).map { match ->
                val labels = Regex("""R\.string\.(\w+)""").findAll(match.groupValues[1])
                    .map { it.groupValues[1] }
                    .filter { it != "font_weight_label" } // the row's search anchor
                    .toList()
                assertEquals("${file.name}: font weight labels", expected, labels)
                file.name
            }
        }.toList()
        assertEquals("notification, floating and lock-screen font weight", 3, found.size)
    }

    @Test
    fun themeNamesOnlyNameTheTheme() {
        val themeName = Regex("""R\.string\.theme_(?:light|dark|system)\b""")
        val allowed = setOf("ExpressiveSettingsScreen.kt", "SettingsSearchIndex.kt")
        val misused = mobileUi.walkTopDown()
            .filter { it.extension == "kt" && it.name !in allowed && themeName.containsMatchIn(it.readText()) }
            .map { it.name }
            .toList()
        assertTrue("theme strings outside the theme setting: $misused", misused.isEmpty())
    }

    /**
     * Status lines whose phase labels are translated. A bare `-> "Text"` or `else "Text"` in
     * their getDetailedBleStatus() is an English label again.
     *
     * Not yet here (see docs/localization-debt.md): AiDex compares its own status text in
     * logic, so its labels need separating from that first; MQ is out of scope.
     */
    private val translatedStatusDrivers = listOf(
        "anytime/AnytimeBleManager.kt",
        "medtrum/MedtrumBleManager.kt",
        "ottai/OttaiBleManager.kt",
    )

    private fun functionBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        // Expression bodies (`= when (…) {`) and block bodies both open with the first brace.
        var depth = 0
        var i = text.indexOf('{', start)
        val open = i
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(open, i + 1)
            }
            i++
        }
        return text.substring(open)
    }

    @Test
    fun translatedDriverStatusLinesHaveNoEnglishLabels() {
        val bareLabel = Regex("""(?:->|\belse)\s*"[A-Za-z]""")
        for (path in translatedStatusDrivers) {
            val body = functionBody(File(drivers, path).readText(), "override fun getDetailedBleStatus()")
            val hits = bareLabel.findAll(body).map { body.substring(it.range.first, minOf(body.length, it.range.last + 30)) }.toList()
            assertTrue("$path: untranslated status labels: $hits", hits.isEmpty())
        }
    }
}
