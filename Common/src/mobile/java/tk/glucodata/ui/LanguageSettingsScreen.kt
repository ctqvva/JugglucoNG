package tk.glucodata.ui

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.navigation.NavController
import java.text.Collator
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.cardShape
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

/** One row of the language list: a supported tag and its two names. */
private class LanguageOption(val tag: String, val nativeName: String, val localizedName: String?)

/**
 * Settings › Language. System default on its own at the top, with the phone's icon, then
 * under "Available languages" every language of `locales_config.xml`, each in its own words
 * with the app language's name for it under it.
 * One radio group across both cards; a tap applies the language at once, through the same
 * [AppCompatDelegate.setApplicationLocales] call (and so the same stored tags) as before.
 */
@Composable
fun LanguageSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val displayLocale = configuration.locales[0] ?: java.util.Locale.getDefault()
    val supported = remember(context) { AppLanguages.supportedTags(context) }
    // Not observable: re-read whenever the configuration changes, which a language change does,
    // and right after a tap so the mark moves before the activity catches up.
    var applicationLocales by remember(configuration) { mutableStateOf(AppCompatDelegate.getApplicationLocales()) }
    val chosen = AppLanguages.chosenLocale(applicationLocales)
    val selectedTag = AppLanguages.matchSupported(chosen, supported)
    val systemTag = remember(configuration, supported) {
        AppLanguages.systemResolvedTag(AppLanguages.systemLocale(context), supported)
    }
    val options = remember(supported, displayLocale) {
        val collator = Collator.getInstance(displayLocale)
        supported.map { tag ->
            val native = AppLanguages.nativeName(tag)
            val localized = AppLanguages.localizedName(tag, displayLocale)
            LanguageOption(tag, native, localized.takeUnless { it.equals(native, ignoreCase = true) })
        }.sortedWith { a, b -> collator.compare(a.nativeName, b.nativeName) }
    }

    fun choose(tag: String?) {
        val next = if (tag == null) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag)
        if (next.toLanguageTags() == applicationLocales.toLanguageTags()) return
        applicationLocales = next
        AppCompatDelegate.setApplicationLocales(next)
    }

    AppScaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.languagename),
                onNavigateBack = { navController.popBackStack() },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp)
                .selectableGroup(),
        ) {
            LanguageOptionRow(
                title = AnnotatedString(stringResource(R.string.system_default)),
                subtitle = inLanguage(AppLanguages.nativeName(systemTag), systemTag),
                icon = Symbols.SmartphoneFilled,
                selected = chosen == null,
                position = CardPosition.SINGLE,
                onClick = { choose(null) },
            )
            SectionLabel(stringResource(R.string.language_available_title))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                options.forEachIndexed { index, option ->
                    LanguageOptionRow(
                        title = inLanguage(option.nativeName, option.tag),
                        subtitle = option.localizedName?.let(::AnnotatedString),
                        selected = chosen != null && selectedTag == option.tag,
                        position = when {
                            options.size == 1 -> CardPosition.SINGLE
                            index == 0 -> CardPosition.TOP
                            index == options.lastIndex -> CardPosition.BOTTOM
                            else -> CardPosition.MIDDLE
                        },
                        onClick = { choose(option.tag) },
                    )
                }
            }
        }
    }
}

/**
 * A language's name marked as being in that language, so TalkBack reads "Deutsch" with a
 * German voice and Han text gets Simplified Chinese glyphs rather than Japanese ones.
 */
private fun inLanguage(text: String, tag: String): AnnotatedString = buildAnnotatedString {
    withStyle(SpanStyle(localeList = LocaleList(tag))) { append(text) }
}

/**
 * A settings-row-shaped radio option: the whole row is the target, the radio button says
 * which one is chosen, and the chosen row takes the secondary container so the choice reads
 * at a glance in a long list.
 */
@Composable
private fun LanguageOptionRow(
    title: AnnotatedString,
    subtitle: AnnotatedString?,
    selected: Boolean,
    position: CardPosition,
    onClick: () -> Unit,
    icon: ImageVector? = null,
) {
    val container by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "languageRowContainer",
    )
    val content = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
    val supporting = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape(position),
        color = container,
    ) {
        Row(
            modifier = Modifier
                .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                .heightIn(min = 72.dp)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                IconTile(icon = icon, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = content)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = supporting)
                }
            }
            Spacer(Modifier.width(12.dp))
            RadioButton(selected = selected, onClick = null)
        }
    }
}
