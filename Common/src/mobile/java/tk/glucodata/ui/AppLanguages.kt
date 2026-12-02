package tk.glucodata.ui

import android.content.Context
import android.content.res.Resources
import androidx.core.app.LocaleManagerCompat
import androidx.core.os.LocaleListCompat
import java.util.Locale
import org.xmlpull.v1.XmlPullParser
import tk.glucodata.R

/** Settings › Language. */
internal const val LANGUAGE_SETTINGS_ROUTE = "settings/language"

/**
 * The languages the app ships and what to call them.
 *
 * `res/xml/locales_config.xml` is the one list: Android's per-app language setting reads it
 * from the manifest, and the in-app picker reads it here, so the two cannot drift apart.
 * Language names use the platform's locale data by default.
 */
internal object AppLanguages {
    private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"

    /** The language of `values/`: what the app falls back to for an unsupported system language. */
    const val DEFAULT_TAG = "en"

    /**
     * Tags whose platform name is too vague for what the app ships. `values-zh` is Simplified
     * Chinese, and `values-pt` is European Portuguese. Name them accordingly while keeping
     * the tags used to select resources.
     */
    private val namingTags = mapOf("zh" to "zh-Hans", "pt" to "pt-PT")

    /** A language's own name where the platform's spelling of it is not the usual one. */
    private val nativeNameOverrides = mapOf("zh" to "简体中文")

    @Volatile
    private var cachedTags: List<String>? = null

    /** The language tags of `locales_config.xml`, in its order. Read once per process. */
    fun supportedTags(context: Context): List<String> {
        cachedTags?.let { return it }
        return readLocalesConfig(context.applicationContext).also { if (it.isNotEmpty()) cachedTags = it }
    }

    private fun readLocalesConfig(context: Context): List<String> = runCatching {
        val tags = ArrayList<String>()
        val parser = context.resources.getXml(R.xml.locales_config)
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "locale") {
                    parser.getAttributeValue(ANDROID_NAMESPACE, "name")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(tags::add)
                }
                event = parser.next()
            }
        } finally {
            parser.close()
        }
        tags
    }.getOrDefault(emptyList())

    private fun namingLocale(tag: String): Locale = Locale.forLanguageTag(namingTags[tag] ?: tag)

    /** The language in its own words: "Deutsch", "Русский", "简体中文". */
    fun nativeName(tag: String): String {
        nativeNameOverrides[tag]?.let { return it }
        val locale = namingLocale(tag)
        return sentenceCase(locale.getDisplayName(locale), locale).ifBlank { tag }
    }

    /**
     * The picker's order: by each language's own name, the same in every app language. The root
     * collation puts Latin names A–Z first, then Cyrillic, then Chinese, so a language never
     * moves when the app switches to another one.
     */
    fun pickerOrder(tags: List<String>): List<String> {
        val collator = java.text.Collator.getInstance(Locale.ROOT)
        return tags.sortedWith { a, b -> collator.compare(nativeName(a), nativeName(b)) }
    }

    /** The language's name in the app's current language. */
    fun localizedName(tag: String, resources: Resources): String = when (tag) {
        "pt" -> resources.getString(R.string.portuguese_portugal)
        "pt-BR" -> resources.getString(R.string.portuguese_brazil)
        else -> {
            val displayLocale = resources.configuration.locales[0] ?: Locale.getDefault()
            sentenceCase(namingLocale(tag).getDisplayName(displayLocale), displayLocale).ifBlank { tag }
        }
    }

    /**
     * The supported tag [locale] resolves to, or null when the app does not ship its language.
     * An exact tag wins; otherwise the language alone decides, which is also how Android picks
     * the resources: `zh-TW` or `de-AT` read `values-zh` / `values-de`.
     */
    fun matchSupported(locale: Locale?, supported: List<String>): String? {
        if (locale == null || locale.language.isNullOrEmpty()) return null
        val tag = locale.toLanguageTag()
        supported.firstOrNull { it.equals(tag, ignoreCase = true) }?.let { return it }
        return supported.firstOrNull { Locale.forLanguageTag(it).language == locale.language }
    }

    /** The language the user picked in the app, or null while the app follows the system. */
    fun chosenLocale(applicationLocales: LocaleListCompat): Locale? =
        if (applicationLocales.isEmpty) null else applicationLocales.get(0)

    /** The phone's own language, whatever the app is set to. */
    fun systemLocale(context: Context): Locale? =
        runCatching { LocaleManagerCompat.getSystemLocales(context).get(0) }.getOrNull()
            ?: Resources.getSystem().configuration.locales.get(0)

    /** The supported language the app shows while it follows the system. */
    fun systemResolvedTag(systemLocale: Locale?, supported: List<String>): String =
        matchSupported(systemLocale, supported) ?: DEFAULT_TAG

    /**
     * The Language row's value: the chosen language's own name, or "System default · English"
     * (in the app's language) while the app follows the phone.
     */
    fun summary(
        chosen: Locale?,
        systemLocale: Locale?,
        supported: List<String>,
        systemDefaultLabel: String,
    ): String {
        if (chosen == null) {
            return systemDefaultLabel + " · " + nativeName(systemResolvedTag(systemLocale, supported))
        }
        val tag = matchSupported(chosen, supported)
        return if (tag != null) nativeName(tag) else sentenceCase(chosen.getDisplayName(chosen), chosen)
    }

    private fun sentenceCase(name: String, locale: Locale): String =
        name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
}
