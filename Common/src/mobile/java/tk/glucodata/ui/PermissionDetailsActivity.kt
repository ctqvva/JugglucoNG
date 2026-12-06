package tk.glucodata.ui

import android.content.Intent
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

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
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(
                                    topic.icon, contentDescription = null, modifier = Modifier.size(24.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    stringResource(topic.title), Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.headlineSmall,
                                )
                            }
                            PermissionExplanation(R.string.permission_details_why, topic.why)
                            PermissionExplanation(R.string.permission_details_without, topic.without)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionExplanation(@StringRes heading: Int, @StringRes body: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(heading), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(body), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private const val LEGACY_HEALTH_ACTION = "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"
private const val HEALTH_CATEGORY = "android.intent.category.HEALTH_PERMISSIONS"

internal enum class PermissionDetailsTopic(
    @StringRes val title: Int,
    @StringRes val why: Int,
    @StringRes val without: Int,
    private val symbol: () -> ImageVector,
) {
    HEALTH(
        R.string.permission_details_health_title, R.string.permission_details_health_why,
        R.string.permission_details_health_without, { Symbols.HealthAndSafetyFilled },
    ),
    NOTIFICATIONS(
        R.string.permission_details_notifications_title, R.string.permission_details_notifications_why,
        R.string.permission_details_notifications_without, { Symbols.NotificationsFilled },
    ),
    NEARBY(
        R.string.permission_details_nearby_title, R.string.permission_details_nearby_why,
        R.string.permission_details_nearby_without, { Symbols.BluetoothFilled },
    ),
    CAMERA(
        R.string.permission_details_camera_title, R.string.permission_details_camera_why,
        R.string.permission_details_camera_without, { Symbols.PhotoCameraFilled },
    );

    val icon get() = symbol()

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
