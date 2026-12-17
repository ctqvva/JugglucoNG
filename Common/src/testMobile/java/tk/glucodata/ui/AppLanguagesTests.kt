package tk.glucodata.ui

import android.app.Application
import android.content.res.Configuration
import android.content.res.Resources
import androidx.core.os.LocaleListCompat
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AppLanguagesTests {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private fun resourcesFor(locale: Locale): Resources =
        context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(locale)
        }).resources

    private fun localesConfigSource(): List<String> {
        val file = listOf("src/main/res/xml/locales_config.xml", "Common/src/main/res/xml/locales_config.xml")
            .map(::File).first { it.isFile }
        return Regex("""<locale\s+android:name="([^"]+)"""").findAll(file.readText()).map { it.groupValues[1] }.toList()
    }

    @Test
    fun thePickerOffersExactlyLocalesConfig() {
        assertEquals(localesConfigSource(), AppLanguages.supportedTags(context))
    }

    @Test
    fun theOrderIsTheSameInEveryAppLanguage() {
        // Latin names A–Z, then Cyrillic, then Chinese, whatever the phone or app language is.
        val tags = AppLanguages.supportedTags(context)
        val expected = listOf(
            "de", "en", "es", "fr", "it", "hu", "nl", "pl", "pt-BR", "pt", "sk", "so", "sv", "tr",
            "be", "mn", "ru", "uk", "zh",
        ).filter { it in tags }
        for (default in listOf(Locale.ENGLISH, Locale.forLanguageTag("ru"), Locale.forLanguageTag("zh"), Locale.forLanguageTag("tr"))) {
            val saved = Locale.getDefault()
            Locale.setDefault(default)
            try {
                assertEquals("app language $default", expected, AppLanguages.pickerOrder(tags))
            } finally {
                Locale.setDefault(saved)
            }
        }
    }

    @Test
    fun everyLanguageHasItsOwnName() {
        for (tag in AppLanguages.supportedTags(context)) {
            val name = AppLanguages.nativeName(tag)
            assertTrue("$tag has no name of its own: $name", name.isNotBlank() && !name.equals(tag, ignoreCase = true))
            assertTrue("$tag: $name starts in lower case", !name.first().isLowerCase())
        }
        assertEquals("Deutsch", AppLanguages.nativeName("de"))
        assertEquals("Русский", AppLanguages.nativeName("ru"))
        assertEquals("Español", AppLanguages.nativeName("es"))
    }

    @Test
    fun chineseIsNamedAsTheSimplifiedChineseTheAppShips() {
        assertEquals("简体中文", AppLanguages.nativeName("zh"))
        val english = AppLanguages.localizedName("zh", resourcesFor(Locale.ENGLISH))
        assertTrue(english, english.contains("Chinese") && english.contains("Simplified"))
    }

    @Test
    fun secondaryNamesAreInTheAppLanguage() {
        val english = resourcesFor(Locale.ENGLISH)
        assertEquals("German", AppLanguages.localizedName("de", english))
        assertEquals("Немецкий", AppLanguages.localizedName("de", resourcesFor(Locale.forLanguageTag("ru"))))
        // Same language as the UI: the row shows no second name.
        assertEquals(AppLanguages.nativeName("en"), AppLanguages.localizedName("en", english))
    }

    @Test
    fun bothPortugueseVariantsHaveDistinctNativeAndTranslatedNames() {
        val tags = AppLanguages.supportedTags(context)
        assertTrue(tags.containsAll(listOf("pt", "pt-BR")))
        assertEquals("Português (Portugal)", AppLanguages.nativeName("pt"))
        assertEquals("Português (Brasil)", AppLanguages.nativeName("pt-BR"))
        val french = resourcesFor(Locale.FRENCH)
        assertEquals("Portugais (Portugal)", AppLanguages.localizedName("pt", french))
        assertEquals("Portugais (Brésil)", AppLanguages.localizedName("pt-BR", french))
    }

    @Test
    fun aRegionalOrScriptTagSelectsItsLanguage() {
        val supported = listOf("en", "de", "zh", "pt")
        assertEquals("de", AppLanguages.matchSupported(Locale.forLanguageTag("de-AT"), supported))
        assertEquals("zh", AppLanguages.matchSupported(Locale.forLanguageTag("zh-TW"), supported))
        assertEquals("zh", AppLanguages.matchSupported(Locale.forLanguageTag("zh-Hans-CN"), supported))
        assertEquals("pt", AppLanguages.matchSupported(Locale.forLanguageTag("pt-BR"), supported))
        assertNull(AppLanguages.matchSupported(Locale.forLanguageTag("ja"), supported))
        assertNull(AppLanguages.matchSupported(null, supported))
    }

    @Test
    fun anExactTagWinsOverTheLanguageAlone() {
        val supported = listOf("pt", "pt-BR")
        assertEquals("pt-BR", AppLanguages.matchSupported(Locale.forLanguageTag("pt-BR"), supported))
        assertEquals("pt", AppLanguages.matchSupported(Locale.forLanguageTag("pt-PT"), supported))
    }

    @Test
    fun onlyTheFirstChosenLanguageIsTheChoice() {
        // The old picker tested toLanguageTags().contains(tag), which marked both rows here.
        val chosen = AppLanguages.chosenLocale(LocaleListCompat.forLanguageTags("uk,en"))
        assertEquals("uk", AppLanguages.matchSupported(chosen, listOf("en", "uk")))
        assertNull(AppLanguages.chosenLocale(LocaleListCompat.getEmptyLocaleList()))
    }

    @Test
    fun theSummaryNamesTheLanguageTheAppActuallyUses() {
        val supported = listOf("en", "de", "es")
        // The old summary named the device language even when the app had another one.
        assertEquals("Español", AppLanguages.summary(Locale.forLanguageTag("es"), Locale.GERMAN, supported, "System default"))
        assertEquals(
            "System default · Deutsch",
            AppLanguages.summary(null, Locale.forLanguageTag("de-CH"), supported, "System default"),
        )
        // A system language the app does not ship falls back to the English of values/.
        assertEquals(
            "System default · English",
            AppLanguages.summary(null, Locale.JAPANESE, supported, "System default"),
        )
        assertNotEquals("", AppLanguages.summary(Locale.JAPANESE, null, supported, "System default"))
    }
}
