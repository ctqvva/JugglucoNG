package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.File
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.BuildConfig
import tk.glucodata.R
import tk.glucodata.WatchInterop.WearNodeInfo
import tk.glucodata.WearProtocol
import tk.glucodata.WearDirectSet
import tk.glucodata.WearSensorClaimState
import tk.glucodata.ui.components.SettingsSearchReveal
import tk.glucodata.ui.symbols.Symbols

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WearOsSettingsTests {
    @get:Rule val compose = createComposeRule()

    private val watch = WearNodeInfo(
        id = "test-node", displayName = "Galaxy Watch5 Pro", isGalaxy = true,
        directSensorMode = 0, claimState = WearSensorClaimState.PHONE_OWNS,
        watchNumsMode = 0, appReachable = true,
    )

    @Test
    fun onlyAConfirmedClaimShowsDirectCollection() {
        val pending = watch.copy(directRequested = true)
        assertTrue(pending.directChecked)
        assertEquals(R.string.wear_claim_state_requesting, pending.sensorStatus)
        assertEquals(R.string.wear_claim_state_connected, pending.copy(claimState = WearSensorClaimState.CONNECTED).sensorStatus)
        assertEquals(R.string.wear_route_via_phone, watch.sensorStatus)
        assertEquals(R.string.unknown, watch.copy(claimState = null, directSensorMode = 1).sensorStatus)
    }

    @Test
    fun confirmedPhoneFallbackDoesNotPretendTheWatchIsActivelyRequesting() {
        val fallback = watch.copy(directRequested = true, directFallbackOnPhone = true)
        for (claim in listOf(null, WearSensorClaimState.REQUESTING, WearSensorClaimState.CONNECTED)) {
            val effective = fallback.copy(claimState = claim)
            assertTrue(effective.directChecked) // keep Direct intent for the next retry
            assertEquals(false, effective.directPending)
            assertEquals(R.string.wear_route_via_phone, effective.sensorStatus)
        }
        // Once the phone releases again the actual new handover remains visible.
        val retry = fallback.copy(directFallbackOnPhone = false, claimState = WearSensorClaimState.REQUESTING)
        assertTrue(retry.directPending)
        assertEquals(R.string.wear_claim_state_requesting, retry.sensorStatus)
    }

    @Test
    fun globalDirectStateOverridesStaleLegacyClaimAfterCompleteFallback() {
        val stale = watch.copy(claimState = WearSensorClaimState.CONNECTED, directSensorMode = 1,
            globalDirectStatus = WearDirectSet.STATUS_OFF)
        assertFalse(stale.directChecked)
        assertFalse(stale.directPending)
        assertEquals(R.string.unknown, stale.sensorStatus)
        val pending = stale.copy(directRequested = true, globalDirectStatus = WearDirectSet.STATUS_PENDING)
        assertTrue(pending.directChecked)
        assertTrue(pending.directPending)
        assertEquals(R.string.wear_claim_state_requesting, pending.sensorStatus)
        val fallback = pending.copy(directFallbackOnPhone = true)
        assertTrue(fallback.directChecked)
        assertFalse(fallback.directPending)
        assertEquals(R.string.wear_route_via_phone, fallback.sensorStatus)
        val acquired = pending.copy(globalDirectStatus = WearDirectSet.STATUS_WATCH)
        assertTrue(acquired.directChecked)
        assertFalse(acquired.directPending)
        assertEquals(R.string.wear_claim_state_connected, acquired.sensorStatus)
    }

    @Test
    fun setupNamesTheWearArtifactForThePhoneVariant() {
        assertEquals("-wear.apk", watchApkSuffix("tk.glucodata.ng"))
        assertEquals("-wear-dub.apk", watchApkSuffix("tk.glucodata.ng.dub"))
        assertEquals(null, watchApkSuffix("tk.glucodata.ng.dub2"))
        assertEquals(null, watchApkSuffix("tk.glucodata.ng.debug"))
    }

    private var autoOff = false
    private var resets = 0
    private var syncs = 0

    private fun show(
        node: WearNodeInfo?,
        mode: ThemeMode = ThemeMode.LIGHT,
        largeRtl: Boolean = false,
        automatic: Boolean = false,
        onEnable: (() -> Unit)? = null,
        applicationId: String = BuildConfig.APPLICATION_ID,
        peer: WearProtocol.Peer? = WearProtocol.Peer(WearProtocol.VERSION, "1.3.3-Alpha"),
    ): androidx.compose.runtime.MutableState<WearNodeInfo?> {
        val current = androidx.compose.runtime.mutableStateOf(node)
        compose.setContent {
            JugglucoTheme(mode) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, if (largeRtl) 1.4f else 1f),
                    LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    WearOsContent(
                        nodes = listOfNotNull(current.value), selected = current.value, peer = peer,
                        automatic = automatic, enabled = onEnable == null, onEnable = onEnable, busy = false, applicationId = applicationId,
                        onBack = {}, onRefresh = {}, onSelect = {}, onAlerts = {},
                        onSync = { syncs++ }, onRestart = {}, onReset = { resets++ },
                        onAutomatic = { autoOff = !it },
                        onDirect = { error("Unexpected handoff") }, onEnter = { error("Unexpected routing") },
                    )
                }
            }
        }
        return current
    }

    private fun capture(name: String) {
        val output = File("build/outputs/layout-regressions/wear-os-$name.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun connectedWatchHasLocalFactsAndResetRequiresConfirmation() {
        show(watch, mode = ThemeMode.DARK)
        compose.onNodeWithText("Via phone").assertIsDisplayed()
        compose.onNodeWithText("1.3.3-Alpha").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(watch.id).assertDoesNotExist()
        compose.onNodeWithText("Switch sensor automatically").assertDoesNotExist()
        compose.onNodeWithText("Enter amounts on watch").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Direct sensor on watch").performScrollTo().assertIsDisplayed().assertIsOff()
        capture("connected")
        compose.onNodeWithText("Advanced").performScrollTo().performClick()
        compose.onNodeWithText("Enter amounts on watch").assertDoesNotExist()
        compose.onNodeWithText("Switch sensor automatically").assertIsDisplayed()
        compose.onNodeWithText("Sync now").performScrollTo().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        assertEquals(1, syncs)
        capture("advanced")
        compose.onNodeWithText("Wear OS activity on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Close").assertDoesNotExist()
        compose.onNodeWithText("Send defaults").performScrollTo().performClick()
        assertEquals(0, resets)
        compose.onNodeWithText("Reset").performClick()
        assertEquals(1, resets)
    }

    @Test
    fun watchIllustrationStaysAtTheSamePositionWhenOpeningUpdates() {
        show(watch)
        val before = compose.onNodeWithTag("watch-illustration").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Watch app & updates").performScrollTo().performClick()
        val after = compose.onNodeWithTag("watch-illustration").fetchSemanticsNode().boundsInRoot
        assertEquals(before, after)
    }

    @Test
    fun changingRingAndFaceDoesNotMoveOrResizeTheIllustration() {
        val progress = androidx.compose.runtime.mutableStateOf<Int?>(0)
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    WatchIllustration(false, Symbols.SystemUpdateFilled, progress.value)
                }
            }
        }
        val before = compose.onNodeWithTag("watch-illustration").fetchSemanticsNode().boundsInRoot
        for (next in listOf(1, 50, 100, null)) {
            compose.runOnIdle { progress.value = next }
            assertEquals(before, compose.onNodeWithTag("watch-illustration").fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test
    fun anInstalledWatchDoesNotGoStraightToWirelessPairing() {
        show(watch, mode = ThemeMode.DARK)
        compose.onNodeWithText("Watch app & updates").performScrollTo().performClick()
        compose.onNodeWithText("Phone app").assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Install matching build").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Pair and reinstall").assertDoesNotExist()
        compose.onNodeWithText("Unknown").assertDoesNotExist()
        compose.onNodeWithText("On the watch, tap Pair new device").assertDoesNotExist()
        compose.onNodeWithText("Enable wireless debugging").assertDoesNotExist()
        capture("installed-updates")
    }

    @Test
    fun matchingWatchUsesOneStatusPanelWithARealCheckButton() {
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                Surface {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        WatchUpdateContent(WatchBuildComparison.Matching, null, {}, {}) {}
                    }
                }
            }
        }
        compose.onNodeWithText("Watch app matches the phone").assertIsDisplayed()
        compose.onNodeWithText("Check now").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        compose.onNodeWithText("Unknown").assertDoesNotExist()
        capture("matching-updates")
    }

    @Test
    fun refreshingKeepsThePreviousBuildResultAndDisablesActions() {
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                Surface {
                    WatchUpdateContent(WatchBuildComparison.Different, null, {}, {},
                        installedVersionCode = BuildConfig.VERSION_CODE + 1_000_000,
                        checking = true,
                    ) {}
                }
            }
        }
        compose.onNodeWithText("A matching watch build is available").assertIsDisplayed()
        compose.onNodeWithText("Check now").assertIsNotEnabled()
        compose.onNodeWithText("Install matching build").assertIsNotEnabled()
        compose.onNodeWithText("Checking the watch app…").assertDoesNotExist()
    }

    @Test
    fun differingBuildStillDisplaysBothReleaseNamesWithoutAHandshake() {
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                Surface {
                    WatchUpdateContent(
                        WatchBuildComparison.Different, null, {}, {},
                        installedVersionCode = tk.glucodata.BuildConfig.VERSION_CODE + 1_000_000,
                    ) {}
                }
            }
        }
        compose.onNodeWithText("Watch app").assertIsDisplayed()
        compose.onAllNodesWithText(tk.glucodata.BuildConfig.BASE_VERSION_NAME).assertCountEquals(2)
        compose.onNodeWithText("Install matching build").assertIsDisplayed()
    }

    @Test
    fun wizardCompletionUsesRealButtonsForBothPairingChoices() {
        var done = false
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val store = tk.glucodata.watchinstall.WatchAdbPairingStore(context, "test-node")
        showPrompt(ThemeMode.DARK) { PairingCompletion(InstallStep.Done(true, null, true), store) { done = true } }
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        compose.onNodeWithText("Finish without saving").assert(button).assertIsEnabled()
        capture("pairing-completion")
        compose.onNodeWithText("Finish without saving").performClick()
        compose.onNodeWithText("Forget pairing on this phone").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Keep for future updates").assert(button).performClick()
        assertTrue(done)
    }

    @Test
    fun initialSetupCanLatchOneLateWatchButNeverSwitchAnExistingTarget() {
        assertNull(pairingTargetAfterDiscovery(null, null, false))
        assertNull(pairingTargetAfterDiscovery(null, "ambiguous", false))
        val selected = pairingTargetAfterDiscovery(null, "first", true)
        assertEquals("first", selected)
        assertEquals("first", pairingTargetAfterDiscovery(selected, "other", true))
        assertEquals("first", pairingTargetAfterDiscovery(selected, null, false))
    }

    @Test
    fun watchOverviewShowsOneRowPerIntegrationAndActualConnectedNames() {
        val wearNames = androidx.compose.runtime.mutableStateOf(emptyList<String>())
        val garminName = androidx.compose.runtime.mutableStateOf<String?>(null)
        val garminEnabled = androidx.compose.runtime.mutableStateOf(false)
        var wearOpen = 0
        var garminOpen = 0
        var wearToggles = 0
        var forwardingOpen = 0
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                Surface {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        WatchTransportOverview(
                            wearOsEnabled = true, gmsAvailable = true,
                            kerfstokEnabled = garminEnabled.value, watchdripEnabled = true,
                            gadgetBridgeEnabled = false, wearNames = wearNames.value,
                            garminName = garminName.value,
                            forwardingMode = tk.glucodata.NotificationForwardingSettings.MODE_OFF,
                            onForwardingMode = { forwardingOpen++ }, onForwardingInterval = {},
                            onWearToggle = { wearToggles++ }, onWearOpen = { wearOpen++ },
                            onGarminToggle = { garminEnabled.value = it },
                            onGarminOpen = { garminOpen++ },
                            onWatchdripToggle = {}, onGadgetBridgeToggle = {},
                        )
                    }
                }
            }
        }
        compose.onAllNodesWithText("Wear OS").assertCountEquals(1)
        compose.onAllNodesWithText("Garmin Connect IQ").assertCountEquals(1)
        compose.onNodeWithText("Status & settings").assertDoesNotExist()
        compose.onNodeWithText("Status").assertDoesNotExist()
        compose.onNodeWithText("Connected").assertDoesNotExist()
        compose.onNodeWithText("Not connected").assertIsDisplayed()
        capture("watch-overview-empty")
        compose.onNodeWithText("Wear OS").performClick()
        assertEquals(1, wearOpen)
        assertEquals(0, wearToggles)
        val switch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        compose.onAllNodes(switch).assertCountEquals(2)[0].performClick()
        assertEquals(1, wearToggles)
        assertEquals(1, wearOpen)
        compose.onNodeWithText("Garmin Connect IQ").performClick()
        assertFalse(garminEnabled.value)
        assertEquals(1, garminOpen)
        compose.onAllNodes(switch)[1].performClick()
        assertTrue(garminEnabled.value)
        assertEquals(1, garminOpen)
        compose.onNodeWithText("Notification forwarding").performClick()
        assertEquals(1, forwardingOpen)
        compose.runOnIdle {
            wearNames.value = listOf("Galaxy Watch6")
            garminName.value = "Forerunner 265"
        }
        compose.onNodeWithText("Galaxy Watch6", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Forerunner 265", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("Connected").assertCountEquals(2)
        compose.onNodeWithText("Garmin Connect IQ").performClick()
        assertEquals(2, garminOpen)
        capture("watch-overview-connected")
        compose.runOnIdle { wearNames.value = emptyList(); garminName.value = null }
        compose.onNodeWithText("Galaxy Watch6", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Connected").assertDoesNotExist()
    }

    @Test
    fun unavailableWatchNeedsNoRefreshActionAndRecoversInPlace() {
        val current = show(watch.copy(appReachable = false), mode = ThemeMode.DARK)
        compose.onNodeWithText("Not connected").assertIsDisplayed()
        compose.onNodeWithText("Refresh").assertDoesNotExist()
        compose.onNodeWithText("Set up a watch").assertIsEnabled()
        capture("disconnected")
        compose.runOnIdle { current.value = null }
        compose.onNodeWithText("No Wear OS watches found").assertIsDisplayed()
        compose.onNodeWithText("Refresh").assertDoesNotExist()
        capture("not-found")
        compose.runOnIdle { current.value = watch }
        compose.onNodeWithText("Watch app & updates").assertIsDisplayed()
        compose.onNodeWithText("Set up a watch").assertDoesNotExist()
    }

    @Test
    fun noWatchStillAllowsTurningOffAutomaticSwitchingAndOpeningSetup() {
        show(null, automatic = true)
        compose.onNodeWithText("No Wear OS watches found").assertIsDisplayed()
        compose.onNodeWithText("1.3.3-Alpha").assertDoesNotExist()
        capture("empty")
        compose.onNodeWithText("Switch sensor automatically").assertIsOn().performClick()
        assertTrue(autoOff)
        compose.onNodeWithText("Direct sensor on watch").assertDoesNotExist()
        compose.onNodeWithText("Set up a watch").performClick()
        compose.onNodeWithText("GitHub Releases").assertDoesNotExist()
        compose.onNodeWithText("Use the Wear OS debug APK").assertDoesNotExist()
        compose.onNodeWithText("Enable wireless debugging").assertIsDisplayed()
        compose.onNodeWithText("On the watch, tap Pair new device").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertIsEnabled()
        capture("debug-setup")
    }

    @Test
    @Config(qualifiers = "en-w320dp-h720dp-mdpi")
    fun legacyWatchAndPendingRequestStayDistinctAtLargeFontScale() {
        show(watch.copy(directRequested = true), largeRtl = true, peer = null)
        compose.onNodeWithText("1.3.3-Alpha").assertDoesNotExist()
        compose.onNodeWithText("Watch requesting sensor").assertIsDisplayed()
        capture("narrow-rtl")
        val switch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        compose.onNodeWithText("Direct sensor on watch").performScrollTo().assert(switch).assertIsOn()
        compose.onNodeWithText("Enter amounts on watch").performScrollTo().assert(switch).assertIsOff()
        capture("routing-rtl")
    }

    @Test
    fun releaseGuideUsesThePhoneVariant() {
        show(null, applicationId = "tk.glucodata.ng.dub")
        capture("first-run")
        compose.onNodeWithText("Set up a watch").performClick()
        compose.onNodeWithText("Download").assertIsDisplayed()
        capture("setup")
        compose.onNodeWithText("Use ADB or a Wear OS installer").performClick()
        compose.onNodeWithText("-wear-dub.apk", substring = true).assertIsDisplayed()
        compose.onNodeWithText("GitHub Releases").assertIsDisplayed()
    }

    @Test
    fun openingSettingsWithTransportOffRequiresAnExplicitOptIn() {
        var enabled = false
        show(null, onEnable = { enabled = true })
        assertTrue(!enabled)
        compose.onNodeWithText("Direct sensor on watch").assertDoesNotExist()
        compose.onNodeWithText("Enable Wear OS message transport").performClick()
        assertTrue(enabled)
    }

    private fun showPrompt(mode: ThemeMode, progress: Int? = null, content: @Composable () -> Unit) {
        compose.setContent {
            JugglucoTheme(mode) {
                Surface {
                    Column(
                        Modifier.fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        WatchIllustration(false, Symbols.WifiFilled, progress)
                        content()
                    }
                }
            }
        }
    }

    @Test
    fun continueBeforeTheWorkerWaitsCompletesOnlyTheCurrentPrompt() {
        val ready = InstallStep.Ready()
        showPrompt(ThemeMode.LIGHT) { WatchReady(ready) }
        compose.onNodeWithText("Continue").performClick()
        assertTrue(ready.proceed.isCompleted)
        assertFalse(ready.proceed.complete(Unit))
        assertFalse(InstallStep.Ready().proceed.isCompleted)
    }

    @Test
    fun installRequiresSixDigitsAndClearsTheCode() {
        val prompt = InstallStep.Code(InetSocketAddress("192.168.1.1", 37111))
        showPrompt(ThemeMode.DARK) { WatchCode(prompt) }
        val field = compose.onNode(hasSetTextAction())
        field.performTextInput("01234")
        val install = compose.onNodeWithText("Install on the watch")
        install.assertIsNotEnabled()
        field.performTextInput("5")
        field.assertTextContains("012345")
        capture("visible-code")
        install.assertIsEnabled().performClick()
        // The worker has not started awaiting the submission yet.
        assertFalse(prompt.response.complete("999999"))
        assertEquals("012345", runBlocking { prompt.response.await() })
        assertFalse(InstallStep.Code(prompt.endpoint).response.isCompleted)
        install.assertIsNotEnabled()
    }

    @Test
    fun transferProgressAppearsInTheWatchFace() {
        showPrompt(ThemeMode.DARK, progress = 42) {
            WatchProgressTitle(InstallStep.Install, 42, true)
        }
        compose.onNodeWithText("42%").assertIsDisplayed()
        compose.onNodeWithText("Installing…").assertIsDisplayed()
        compose.onNodeWithText("Install on the watch").assertDoesNotExist()
        capture("transfer")
    }

    @Test
    fun scanningShowsBriefPairingInstructionsUntilAddressesAppear() {
        val prompt = InstallStep.Discover()
        showPrompt(ThemeMode.DARK, progress = 0) { WatchAddresses(prompt) }
        compose.onNodeWithText("Scanning for devices…").assertIsDisplayed()
        compose.onNodeWithText("Connect both devices to the same Wi-Fi").assertIsDisplayed()
        compose.onNodeWithText("Watch settings › Developer options", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Enable wireless debugging", substring = true).assertIsDisplayed()
        compose.onNodeWithText("On the watch, tap Pair new device", substring = true).assertIsDisplayed()
        capture("scanning")
        compose.runOnIdle { prompt.addresses = listOf(InetSocketAddress("192.168.1.3", 37002)) }
        compose.onNodeWithText("Scanning for devices…").assertDoesNotExist()
        compose.onNodeWithText("192.168.1.3:37002").assertIsDisplayed()
    }

    @Test
    fun pairingRequiresAnExplicitAddressAndCanSelectTheSecondDevice() {
        val other = InetSocketAddress("192.168.1.2", 37001)
        val watch = InetSocketAddress("192.168.1.3", 37002)
        val prompt = InstallStep.Discover().apply { addresses = listOf(other) }
        showPrompt(ThemeMode.LIGHT) { WatchAddresses(prompt) }
        compose.onNodeWithText("192.168.1.2:37001").assertIsDisplayed()
        assertFalse(prompt.choice.isCompleted)
        compose.runOnIdle { prompt.addresses = listOf(other, watch) }
        capture("addresses")
        compose.onNodeWithText("192.168.1.3:37002").performClick()
        assertEquals(watch, runBlocking { withTimeout(1_000) { prompt.choice.await() } })
        assertFalse(prompt.choice.complete(other))
    }

    @Test
    fun rescanningDiscardsTheOldCodeAndDoesNotSubmitItToAnotherAddress() {
        val prompt = InstallStep.Code(InetSocketAddress("192.168.1.2", 37001))
        val next = InstallStep.Code(InetSocketAddress("192.168.1.3", 37002))
        val current = androidx.compose.runtime.mutableStateOf(prompt)
        showPrompt(ThemeMode.DARK) { WatchCode(current.value) }
        compose.onNode(hasSetTextAction()).performTextInput("123456")
        compose.onNodeWithText("Refresh").performClick()
        assertNull(runBlocking { withTimeout(1_000) { prompt.response.await() } })
        compose.runOnIdle { current.value = next }
        compose.onNodeWithText("Install on the watch").assertIsNotEnabled()
        assertFalse(next.response.isCompleted)
        capture("code")
    }

    @Test
    fun directReadingShowsConfirmedOwnershipAndOnlyOneMainSwitch() {
        show(watch.copy(claimState = WearSensorClaimState.CONNECTED, directRequested = true))
        compose.onNodeWithText("Watch connected to sensor").assertIsDisplayed()
        compose.onNodeWithText("Direct sensor on watch").assertIsOn()
        compose.onAllNodesWithText("Direct sensor on watch").assertCountEquals(1)
        capture("direct")
    }

    @Test
    fun searchingForWatchEntriesRevealsMainSetting() {
        val anchor = SettingsSearchAnchors.forRow(R.string.watch_enter_amounts)
        SettingsSearchReveal.request(anchor)
        try {
            show(watch)
            compose.onNodeWithText("Enter amounts on watch").performScrollTo().assertIsDisplayed().assertIsOff()
            compose.onNodeWithText("Direct sensor on watch").assertExists()
        } finally {
            SettingsSearchReveal.request(null)
        }
    }

    @Test
    fun unreachableAppDoesNotShowOldVersionOrOfferSensorHandoff() {
        show(watch.copy(appReachable = false, claimState = WearSensorClaimState.CONNECTED), mode = ThemeMode.DARK)
        compose.onNodeWithText("Not connected").assertIsDisplayed()
        compose.onNodeWithText("1.3.3-Alpha").assertDoesNotExist()
        compose.onNodeWithText("Direct sensor on watch").assertDoesNotExist()
        compose.onNodeWithText("Set up a watch").assertIsDisplayed().performClick()
        compose.onNodeWithText("Continue").assertIsDisplayed().assertIsEnabled()
        capture("disconnected-setup")
    }
}
