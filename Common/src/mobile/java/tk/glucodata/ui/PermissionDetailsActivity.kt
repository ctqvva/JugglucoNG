package tk.glucodata.ui

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import java.util.Locale
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar

class PermissionDetailsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val topic = PermissionDetailsTopic.forIntent(
            intent.action,
            intent.getStringExtra(Intent.EXTRA_PERMISSION_GROUP_NAME),
            intent.hasCategory(HEALTH_CATEGORY),
        ) ?: run {
            finish()
            return
        }

        val localized = getString(topic.copyRes)
        val localizedHtml = localized.trimStart().startsWith("<p", ignoreCase = true)
        val copy = if (localizedHtml) localized else {
            val english = Configuration(resources.configuration).apply { setLocale(Locale.ENGLISH) }
            createConfigurationContext(english).getString(topic.copyRes)
        }
        val details = permissionDetailsCopy(copy)
        val title = when {
            topic == PermissionDetailsTopic.HEALTH -> getString(R.string.health_connect_title)
            !localizedHtml -> localized
            details.title.isNotBlank() -> details.title
            else -> null
        }
        val savedTheme = getSharedPreferences(packageName + "_preferences", MODE_PRIVATE)
            .getString("theme_mode", null)
        val theme = ThemeMode.entries.firstOrNull { it.name == savedTheme }
            ?: ThemeMode.SYSTEM

        enableEdgeToEdge()
        window.decorView.optOutOfForceDark()
        setContent {
            JugglucoTheme(theme) {
                val permissionLabel = stringResource(R.string.permission)
                AppScaffold(topBar = { AppTopBar(title = permissionLabel, onNavigateBack = ::finish) }) { insets ->
                    val scroll = rememberScrollState().scrollsUnderTopBar()
                    Box(
                        Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(
                            modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth()
                                .verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            title?.let {
                                Text(it, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                            }
                            val linkColor = MaterialTheme.colorScheme.primary
                            val body = remember(details.body, linkColor) {
                                AnnotatedString.fromHtml(
                                    details.body,
                                    linkStyles = TextLinkStyles(
                                        style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                                    ),
                                )
                            }
                            Text(body, style = MaterialTheme.typography.bodyLarge)
                            if (topic == PermissionDetailsTopic.HEALTH) {
                                Text(
                                    text = stringResource(R.string.journal_import_health_activity_desc),
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val LEGACY_HEALTH_ACTION = "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"
private const val HEALTH_CATEGORY = "android.intent.category.HEALTH_PERMISSIONS"

internal enum class PermissionDetailsTopic(@StringRes val copyRes: Int) {
    HEALTH(R.string.healthpermission),
    NOTIFICATIONS(R.string.notificationpermission),
    NEARBY(R.string.nearbypermission),
    CAMERA(R.string.camerapermission);

    companion object {
        fun forIntent(action: String?, group: String?, healthCategory: Boolean): PermissionDetailsTopic? {
            if (action == LEGACY_HEALTH_ACTION) return HEALTH
            if (action != Intent.ACTION_VIEW_PERMISSION_USAGE) return null
            return when {
                healthCategory || group == "android.permission-group.HEALTH" -> HEALTH
                group == "android.permission-group.NOTIFICATIONS" -> NOTIFICATIONS
                group == "android.permission-group.NEARBY_DEVICES" -> NEARBY
                group == "android.permission-group.CAMERA" -> CAMERA
                else -> null
            }
        }
    }
}

internal data class PermissionDetailsCopy(val title: String, val body: String)

internal fun permissionDetailsCopy(html: String): PermissionDetailsCopy {
    val content = html.trim()
    // These help pages open with a row of links to other translations. Android selects the
    // app locale already. Retain the prose and any links inside it.
    val firstParagraph = content.substringBefore("</p>")
    val body = if (firstParagraph.startsWith("<p><a href=\"https://www.juggluco.nl/Jugglucohelp/")) {
        content.substringAfter("</p>").trim()
    } else {
        content
    }
    val heading = Regex("^<h1(?:\\s[^>]*)?>(.*?)</h1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        .find(body) ?: return PermissionDetailsCopy("", body)
    val title = HtmlCompat.fromHtml(heading.groupValues[1], HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim()
    return PermissionDetailsCopy(title, body.substring(heading.range.last + 1).trim())
}
