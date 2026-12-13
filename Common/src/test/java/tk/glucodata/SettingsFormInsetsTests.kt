package tk.glucodata

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pushed credential/device forms must not opt out of the system bars or keyboard.
 * The portrait navigation bar already consumes its own insets; in landscape there is no
 * bottom app bar. Scaffold provides the remaining safe area and children consume it once.
 *
 * Source-level guard only: it does not replace device/window-inset rendering tests.
 */
class SettingsFormInsetsTests {
    private val ui = listOf(
        File("src/mobile/java/tk/glucodata/ui"),
        File("Common/src/mobile/java/tk/glucodata/ui"),
    ).first { it.isDirectory }

    @Test
    fun credentialAndDeviceFormsRespectUnconsumedSafeArea() {
        val screens = listOf(
            "ApiSourceSettingsScreen.kt",
            "DexcomShareSettingsScreen.kt",
            "LibreViewSettingsScreen.kt",
            "NightscoutSettingsScreen.kt",
            "OutboundApiSettingsScreen.kt",
            "GlucoseMeterSettingsScreen.kt",
        )
        for (screen in screens) {
            val source = File(ui, screen).readText()
            assertTrue(screen, source.contains("contentWindowInsets = WindowInsets.safeDrawing"))
            assertTrue(screen, Regex("""\.padding\(padding\)\s*\.consumeWindowInsets\(padding\)""").containsMatchIn(source))
        }
    }
}
