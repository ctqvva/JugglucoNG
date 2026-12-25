package tk.glucodata.ui

import android.app.Application
import android.graphics.Bitmap
import java.io.File
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.test.center
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import tk.glucodata.ui.theme.AppTypography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayDataState

/** The dashboard header's split between the reading card and the sensor panel (#918). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DashboardHeaderLayoutTests {
    @get:Rule val compose = createComposeRule()

    @Test fun baseSplitIsSeventyThirtyAndUsesEveryPixel() {
        assertEquals(456 to 196, heroSensorBaseSplit(652))
        for (available in 0..1200) {
            val (hero, sensor) = heroSensorBaseSplit(available)
            assertEquals(available, hero + sensor)
            assertTrue("hero $hero of $available", kotlin.math.abs(hero - available * 0.7f) <= 1f)
        }
    }

    @Test fun panelKeepsItsShareWhileItsLinesFit() {
        assertEquals(196, sensorPanelWidth(availablePx = 652, preferredPx = 150, heroNeedPx = 300, stepPx = 16))
        assertEquals(196, sensorPanelWidth(availablePx = 652, preferredPx = 196, heroNeedPx = 300, stepPx = 16))
    }

    @Test fun panelGrowsInStepsIntoWidthTheReadingDoesNotUse() {
        assertEquals(200, sensorPanelWidth(availablePx = 652, preferredPx = 200, heroNeedPx = 300, stepPx = 16))
        assertEquals(212, sensorPanelWidth(availablePx = 652, preferredPx = 228, heroNeedPx = 300, stepPx = 16))
    }

    @Test fun panelNeverTakesWidthTheReadingNeeds() {
        // The reading needs 440 of 652, so 212 is all there is, however much the panel asks for.
        assertEquals(212, sensorPanelWidth(availablePx = 652, preferredPx = 400, heroNeedPx = 440, stepPx = 16))
        // A reading with nothing to spare, or one that cannot say, keeps the split where it was.
        assertEquals(196, sensorPanelWidth(availablePx = 652, preferredPx = 400, heroNeedPx = 460, stepPx = 16))
        assertEquals(196, sensorPanelWidth(availablePx = 652, preferredPx = 400, heroNeedPx = null, stepPx = 16))
    }

    @Test fun longLabelsHaveDiminishingInfluenceOnTheSplit() {
        val long = sensorPanelWidth(availablePx = 652, preferredPx = 600, heroNeedPx = 100, stepPx = 16)
        val veryLong = sensorPanelWidth(availablePx = 652, preferredPx = 1600, heroNeedPx = 100, stepPx = 16)
        assertTrue(long > heroSensorBaseSplit(652).second)
        assertTrue(veryLong - long <= 16)
        assertTrue(veryLong < 326)
    }

    @Test fun crowdedOnlyWhenTheRoomyReadingLeavesTooLittle() {
        assertFalse(isSensorPanelCrowded(availablePx = 652, preferredPx = 190, heroRoomyNeedPx = 440))
        assertFalse(isSensorPanelCrowded(availablePx = 652, preferredPx = 212, heroRoomyNeedPx = 440))
        assertTrue(isSensorPanelCrowded(availablePx = 652, preferredPx = 213, heroRoomyNeedPx = 440))
        // No tighter arrangement to fall back on: nothing to ask of the reading card.
        assertFalse(isSensorPanelCrowded(availablePx = 652, preferredPx = 400, heroRoomyNeedPx = null))
    }

    @Test fun splitLaysOutBothCardsAtOneHeightAndFollowsThePanel() {
        var panelWidth by mutableStateOf(40)
        var crowded: Boolean? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                HeroSensorSplit(
                    heroNeedPx = 100,
                    heroRoomyNeedPx = 150,
                    onPanelCrowded = { crowded = it },
                    modifier = Modifier.width(304.dp)
                ) {
                    Box(Modifier.height(80.dp).testTag("hero"))
                    Box(Modifier.width(panelWidth.dp).height(50.dp).testTag("panel"))
                }
            }
        }
        // 300 after the 4dp gap: 210 / 90.
        fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        assertEquals(210f, bounds("hero").width, 0f)
        assertEquals(214f, bounds("panel").left, 0f)
        assertEquals(90f, bounds("panel").width, 0f)
        assertEquals(80f, bounds("panel").height, 0f)
        assertEquals(false, crowded)

        // 120 wanted, 30 past its share: the resting panel takes only two steps.
        compose.runOnIdle { panelWidth = 120 }
        compose.waitForIdle()
        assertEquals(106f, bounds("panel").width, 0f)
        assertEquals(194f, bounds("hero").width, 0f)
        assertEquals(false, crowded)

        // A much longer label only adds one more step.
        compose.runOnIdle { panelWidth = 170 }
        compose.waitForIdle()
        assertEquals(114f, bounds("panel").width, 0f)
        assertEquals(true, crowded)
    }

    @Test fun pressedCardBorrowsOnlySpareWidthAndKeepsTheRowHeight() {
        var pressBias by mutableStateOf(0f)
        var panelNeed by mutableStateOf(80)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                HeroSensorSplit(
                    heroNeedPx = 201,
                    heroRoomyNeedPx = 201,
                    onPanelCrowded = {},
                    modifier = Modifier.width(304.dp),
                    pressBias = { pressBias }
                ) {
                    Box(Modifier.height(80.dp).testTag("hero"))
                    Box(Modifier.width(panelNeed.dp).height(50.dp).testTag("panel"))
                }
            }
        }

        fun assertSplit(heroWidth: Float, sensorWidth: Float) {
            val hero = compose.onNodeWithTag("hero").fetchSemanticsNode().boundsInRoot
            val sensor = compose.onNodeWithTag("panel").fetchSemanticsNode().boundsInRoot
            assertEquals(heroWidth, hero.width, 0f)
            assertEquals(sensorWidth, sensor.width, 0f)
            assertEquals(4f, sensor.left - hero.right, 0f)
            assertEquals(80f, hero.height, 0f)
            assertEquals(hero.height, sensor.height, 0f)
        }

        assertSplit(210f, 90f)
        compose.runOnIdle { pressBias = 1f }
        assertSplit(201f, 99f)
        compose.runOnIdle { pressBias = -1f }
        assertSplit(220f, 80f)
        compose.runOnIdle { pressBias = 0f }
        assertSplit(210f, 90f)

        compose.runOnIdle { panelNeed = 120 }
        assertSplit(202f, 98f)
        compose.runOnIdle { pressBias = -1f }
        assertSplit(202f, 98f)
        compose.runOnIdle { pressBias = 1f }
        assertSplit(201f, 99f)
    }

    private fun header(
        showReadingAge: Boolean,
        sensorName: String = SENSOR,
        paired: Boolean = false,
        widthDp: Int = HEADER_WIDTH_DP,
        fontScale: Float = 1f,
        testControls: Boolean = false,
        showPeer: () -> Boolean = { paired },
        extraPeerCount: () -> Int = { 0 },
        primaryFresh: () -> Boolean = { true },
        primaryHasHistory: Boolean = true,
        themeMode: ThemeMode = ThemeMode.LIGHT,
        keepPeerSlot: Boolean = false,
        status: () -> String = { "" }
    ) {
        val now = System.currentTimeMillis()
        val at = now - 20_000L
        val history = (0 until 16).map { i ->
            GlucosePoint(
                value = 8.2f - i * 0.03f + (if (i % 2 == 0) 0.35f else -0.3f) + (i % 5) * 0.07f,
                time = "",
                timestamp = at - (15 - i) * 60_000L,
                rawValue = 8f,
                sensorSerial = sensorName
            )
        }.let { it.dropLast(1) + it.last().copy(value = 7.8f) }
        val snapshot = CurrentDisplaySource.Snapshot(
            timeMillis = at, rate = -0.4f, sensorId = sensorName, sensorGen = 0, index = 0, viewMode = 0,
            source = "test", autoValue = 7.8f, rawValue = 7.8f, sharedDisplayValue = 7.8f, sharedMgdl = 140,
            isMmol = true,
            displayValues = DisplayValues(primaryValue = 7.8f, primaryStr = "7,8", fullFormatted = "7,8")
        )
        val peer = PeerCurrentReading("PEER123", "3,7", null, 0f, at)
        compose.setContent {
            JugglucoTheme(themeMode) {
                CompositionLocalProvider(LocalDensity provides Density(2f, fontScale)) {
                    val peers = if (showPeer()) {
                        listOf(peer) + List(extraPeerCount()) { index ->
                            PeerCurrentReading("EXTRA${index + 2}", "${index + 4},2", null, 0f, at)
                        }
                    } else if (keepPeerSlot) {
                        listOf(peer.copy(timeMillis = at - 13 * 60_000L, available = false))
                    } else emptyList()
                    var expanded by remember { mutableStateOf(false) }
                    val expansion = rememberSensorCardExpansion(expanded)
                    var anchor by remember { mutableStateOf<DashboardSensorControlsAnchor?>(null) }
                    var origin by remember { mutableStateOf(IntOffset.Zero) }
                    Box(Modifier.width(widthDp.dp).testTag("header").onGloballyPositioned {
                        val position = it.positionInWindow()
                        origin = IntOffset(position.x.roundToInt(), position.y.roundToInt())
                    }) {
                        Column {
                            DashboardCombinedHeader(
                                currentGlucose = "7,8",
                                currentRate = -0.4f,
                                viewMode = 0,
                                latestPoint = history.last(),
                                sensorName = sensorName,
                                activeSensors = listOf(sensorName) + if (keepPeerSlot) listOf(peer.sensorId) else peers.map { it.sensorId },
                                daysRemaining = "5 / 15",
                                sensorStatus = status(),
                                sensorProgress = 0.33f,
                                currentDay = 5,
                                history = history,
                                currentReading = tk.glucodata.CurrentDisplaySource.ResolvedReading(snapshot, emptyList()),
                                peerReadings = peers,
                                dataState = if (primaryFresh()) {
                                    DisplayDataState.Status(DisplayDataState.Kind.FRESH, true, at, now - at)
                                } else if (primaryHasHistory) {
                                    val old = at - 8 * 60_000L
                                    DisplayDataState.Status(DisplayDataState.Kind.STALE, true, old, now - old)
                                } else {
                                    DisplayDataState.resolve(true, 0L, 0L)
                                },
                                isMmol = true,
                                showDelta = true,
                                showReadingAge = showReadingAge,
                                onSensorCardClick = { expanded = true },
                                sensorControlsExpanded = expanded.takeIf { testControls },
                                sensorControlsExpansion = expansion.takeIf { testControls },
                                onSensorControlsAnchor = { anchor = it }
                            )
                            if (testControls) Box(Modifier.width(widthDp.dp).height(160.dp).testTag("chart"))
                        }
                        if (testControls) {
                            DashboardSensorControlsOverlay({ anchor }, { origin }, expanded, expansion, { expanded = false }) { _, _ ->
                                Column {
                                    Text("Sensor controls")
                                    Text("Another sensor")
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun outagesKeepTheInlineSlotsAndHeaderHeight() {
        var primaryFresh by mutableStateOf(true)
        var peerFresh by mutableStateOf(true)
        header(
            showReadingAge = false, paired = true, primaryFresh = { primaryFresh },
            showPeer = { peerFresh }, keepPeerSlot = true,
        )
        fun height() = compose.onNodeWithTag("header").fetchSemanticsNode().boundsInRoot.height

        val healthyHeight = height()
        val peerRight = right("3,7")
        compose.runOnIdle { primaryFresh = false }
        compose.onNodeWithText("3,7", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("7,8", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(healthyHeight, height(), 1f)
        assertEquals(peerRight, right("3,7"), 4f)
        saveHeader("light")

        compose.runOnIdle { peerFresh = false }
        compose.onNodeWithText("8m", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("13m", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(healthyHeight, height(), 1f)

        compose.runOnIdle { primaryFresh = true }
        compose.onNodeWithText("7,8", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("3,7", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(healthyHeight, height(), 1f)
    }

    @Test fun pendingPrimaryHistoryDoesNotFlashLegacyConnectionTextBesideFreshPeer() {
        header(
            showReadingAge = false, paired = true, primaryFresh = { false },
            primaryHasHistory = false, status = { "Connected, waiting for data..." },
        )
        compose.onNodeWithText("3,7", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("—", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Connected, waiting for", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
    }

    @Test fun stalePrimaryAndFreshPeerFitNarrowDarkHeaderAtLargeFont() {
        header(
            showReadingAge = false, paired = true, primaryFresh = { false },
            widthDp = 320, fontScale = 1.3f, themeMode = ThemeMode.DARK
        )
        compose.onNodeWithText("3,7", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("7,8", useUnmergedTree = true).assertDoesNotExist()
        saveHeader("dark-narrow")
    }

    private fun saveHeader(state: String) {
        val output = File("build/outputs/layout-regressions/hero-primary-stale-$state.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onNodeWithTag("header").captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun left(text: String) =
        compose.onNodeWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left

    private fun right(text: String) =
        compose.onNodeWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right

    private fun panelBounds(name: String) = compose.onNodeWithText(name).fetchSemanticsNode().boundsInRoot

    private val defaultPanelLeft: Float
        get() = heroSensorBaseSplit(HEADER_WIDTH_DP * 2 - 4 * 2).first + HeroSensorGap.value * 2f

    @Test fun headerKeepsItsSplitWhenThePanelFits() {
        header(showReadingAge = false)
        assertEquals(defaultPanelLeft, panelBounds(SENSOR).left, 0f)
    }

    @Test fun headerGivesThePanelRoomForTheReadingAge() {
        header(showReadingAge = true)
        val panelLeft = panelBounds(SENSOR).left
        assertTrue("panel grew", panelLeft < defaultPanelLeft)
        assertTrue("reading stays whole", right("7,8") < panelLeft)
    }

    @Test fun sensorRowsHaveEqualSpacingAndUseMediumOrHeavierTextForLifetime() {
        header(showReadingAge = true)
        val panel = panelBounds(SENSOR)
        val age = compose.onNodeWithText("s", substring = true, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val name = compose.onNodeWithText(SENSOR, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val lifetime = compose.onNodeWithText("5 / 15", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(age.top - panel.top, panel.bottom - lifetime.bottom, 2f)
        assertEquals(12f, name.top - age.bottom, 2f)
        assertEquals(name.top - age.bottom, lifetime.top - name.bottom, 1f)
        assertEquals(panel.left + SensorPanelPadding.value * 2f, name.left, 1f)
        val iconAndGap = (SensorPanelIconSize.value + SensorPanelIconGap.value) * 2f
        assertEquals(name.left + iconAndGap, lifetime.left, 1f)
        val label = textLayout("5 / 15").layoutInput
        assertEquals(AppTypography.titleSmallEmphasized.fontSize, label.style.fontSize)
        assertEquals(AppTypography.titleSmallEmphasized.fontWeight, label.style.fontWeight)
        assertEquals(AppTypography.titleSmallEmphasized.lineHeight, label.style.lineHeight)
        val total = label.text.spanStyles.single()
        assertEquals(label.style.fontSize, total.item.fontSize)
        assertEquals(AppTypography.labelLarge.fontWeight, total.item.fontWeight)
        assertEquals(Color.Unspecified, total.item.color)
        assertEquals(1, total.start)
        assertEquals(label.text.length, total.end)
    }

    @Test fun earlyLifetimeFillKeepsItsNormalTint() {
        val surface = Color(0xFF26241B)
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                DashboardSensorPanel(
                    displayName = SENSOR,
                    isCloneSource = false,
                    cloneTransport = null,
                    activeSensors = emptyList(),
                    statusText = null,
                    daysText = "1 / 15",
                    hoursRemaining = 999L,
                    currentDay = 1,
                    progress = 0.08f,
                    noiseLevel = 0f,
                    readingMillis = null,
                    quietWindowUntilMs = 0L,
                    containerColor = surface,
                    contentColor = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    onClick = {},
                    onQuietWindowClick = {},
                    modifier = Modifier.width(120.dp).height(88.dp)
                )
            }
        }
        val pixels = compose.onNodeWithText(SENSOR).captureToImage().toPixelMap()
        val actual = pixels[3, pixels.height / 2]
        val expected = StatusPalette.sensorLifeFill.copy(alpha = 0.25f).compositeOver(surface)
        assertEquals(expected.green, actual.green, 2f / 255)
        assertEquals(expected.red, actual.red, 2f / 255)
    }

    @Test fun statusWidensThePanelWithPairedReadingsAtRest() {
        var status by mutableStateOf("")
        val name = "X-222227JPEB"
        header(showReadingAge = true, sensorName = name, paired = true, widthDp = 360) { status }
        val normalPanelStart = panelBounds(name).left
        assertEquals(1, textLayout(name).lineCount)

        compose.runOnIdle { status = REBUILD_STATUS }
        assertTrue("the full status asks for more width", panelBounds(name).left < normalPanelStart)
        assertEquals(1, textLayout(name).lineCount)
        assertTrue(textLayout(REBUILD_STATUS).lineCount <= 2)
        assertTextFits("7,8")
        assertTextFits("3,7")

        compose.runOnIdle { status = "" }
        assertEquals(normalPanelStart, panelBounds(name).left, 0f)
    }

    @Test fun longPanelTextStaysCompactWithLargeFontsAndPairedReadings() {
        val name = "X-222227JPEB-1234567890"
        header(showReadingAge = true, sensorName = name, paired = true, widthDp = 288, fontScale = 1.3f) {
            REBUILD_STATUS.repeat(4)
        }
        assertEquals(1, textLayout(name).lineCount)
        val status = textLayout(REBUILD_STATUS.repeat(4))
        assertEquals(2, status.lineCount)
        assertTrue(status.isLineEllipsized(1))
        assertTextFits("7,8")
        assertTextFits("3,7")
    }

    @Test fun pressingExpandsThePanelToRevealTheName() {
        val name = "X-222227JPEB"
        header(showReadingAge = true, sensorName = name, paired = true, widthDp = 360)
        val atRest = panelBounds(name).left
        val sensor = compose.onNodeWithText(name)
        sensor.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        assertTrue("panel widened on press", panelBounds(name).left < atRest)
        assertTextFits(name)
        sensor.performTouchInput { up() }
        assertEquals(atRest, panelBounds(name).left, 0f)
    }

    @Test fun sensorControlsLeaveTheCardAndChartInPlaceAndDismissOnOutsideTouch() {
        val status = "Rebuilding sensor history"
        header(showReadingAge = false, paired = true, testControls = true) { status }
        val sensorCard = compose.onNodeWithText(SENSOR)
        val chart = compose.onNodeWithTag("chart")
        val chartTop = chart.fetchSemanticsNode().boundsInRoot.top
        val cardAtRest = panelBounds(SENSOR)
        sensorCard.performClick()
        val controls = compose.onNodeWithText("Sensor controls")
        controls.assertExists()
        assertTrue(controls.fetchSemanticsNode().boundsInRoot.top >= cardAtRest.bottom)
        compose.onAllNodesWithText(status, useUnmergedTree = true).assertCountEquals(1)
        assertEquals(cardAtRest, panelBounds(SENSOR))
        assertEquals(chartTop, chart.fetchSemanticsNode().boundsInRoot.top, 0f)

        compose.onRoot().performTouchInput { click(Offset(10f, chartTop + 40f)) }
        controls.assertDoesNotExist()
        assertEquals(chartTop, chart.fetchSemanticsNode().boundsInRoot.top, 0f)
    }

    @Test fun openControlsStayBelowTheCardWhenItsWidthChanges() {
        var peerVisible by mutableStateOf(true)
        val name = "X-222227JPEB"
        header(showReadingAge = true, sensorName = name, widthDp = 360, testControls = true, showPeer = { peerVisible })
        val before = panelBounds(name)
        compose.onNodeWithText(name).performClick()
        compose.mainClock.autoAdvance = false
        for (visible in listOf(false, true, false)) {
            compose.runOnIdle { peerVisible = visible }
            repeat(8) {
                compose.mainClock.advanceTimeByFrame()
                val panel = panelBounds(name)
                val pixels = compose.onRoot().captureToImage().toPixelMap()
                val left = panel.left.roundToInt()
                val seamY = panel.bottom.roundToInt() + 2
                val outside = left - HeroSensorGap.value.roundToInt()
                val background = pixels[outside, panel.center.y.roundToInt()]
                assertEquals("chart gap beside the join", background, pixels[outside, seamY])
                assertEquals(
                    "join starts at the sensor edge",
                    pixels[panel.center.x.roundToInt(), seamY],
                    pixels[left + 2, seamY]
                )
            }
        }
        compose.mainClock.autoAdvance = true
        assertTrue("switching sensors changed the card width", before.width != panelBounds(name).width)

        compose.onNodeWithText("Another sensor").assertExists()
    }

    @Test fun thirdReadingFitsBesideThePairWithoutGrowingTheHero() {
        var extraPeerCount by mutableStateOf(0)
        header(showReadingAge = false, paired = true, widthDp = 393, extraPeerCount = { extraPeerCount })
        val twoSensorBottom = panelBounds(SENSOR).bottom

        compose.runOnIdle { extraPeerCount = 1 }
        val paired = compose.onNodeWithText("3,7", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val third = compose.onNodeWithText("4,2", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("third reading sits beside the pair", third.left > paired.right)
        assertEquals(paired.center.y, third.center.y, 3f)
        assertEquals(twoSensorBottom, panelBounds(SENSOR).bottom, 1f)
    }

    @Test fun thirdReadingWrapsWhenThePairNeedsTheWidth() {
        header(showReadingAge = true, paired = true, widthDp = 260, fontScale = 1.3f, extraPeerCount = { 1 })
        val paired = compose.onNodeWithText("3,7", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val third = compose.onNodeWithText("4,2", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("third reading remains visible below the pair", third.height > 0 && third.top >= paired.bottom)
    }

    @Test fun additionalReadingsWrapAndTheOpenControlsFollowTheHeaderOnToggle() {
        var extraPeerCount by mutableStateOf(0)
        header(
            showReadingAge = true,
            paired = true,
            widthDp = 320,
            fontScale = 1.3f,
            testControls = true,
            extraPeerCount = { extraPeerCount }
        )
        compose.onNodeWithText(SENSOR).performClick()
        val twoSensorBottom = panelBounds(SENSOR).bottom

        compose.runOnIdle { extraPeerCount = 3 }
        val panel = panelBounds(SENSOR)
        val pair = compose.onNodeWithText("3,7", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        for (text in listOf("4,2", "5,2", "6,2")) {
            val chip = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("$text is visible below the pair", chip.height > 0 && chip.top >= pair.bottom)
            assertTrue("$text is inside the Hero card", chip.bottom < panel.bottom && chip.right < panel.left)
        }
        assertTrue(panel.bottom > twoSensorBottom)
        val controls = compose.onNodeWithText("Sensor controls")
        for (count in listOf(0, 3, 0)) {
            compose.runOnIdle { extraPeerCount = count }
            val bottom = panelBounds(SENSOR).bottom
            assertTrue(controls.fetchSemanticsNode().boundsInRoot.top >= bottom)
        }
        assertEquals(twoSensorBottom, panelBounds(SENSOR).bottom, 1f)
        compose.onNodeWithText("4,2", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun openingKeepsTheBottomControlWhole() {
        header(showReadingAge = false, paired = true, testControls = true)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(SENSOR).performClick()
        compose.mainClock.advanceTimeBy(64)
        val bottom = compose.onNodeWithText("Another sensor", useUnmergedTree = true)
        val during = bottom.fetchSemanticsNode().boundsInRoot

        compose.mainClock.autoAdvance = true
        val settled = bottom.fetchSemanticsNode().boundsInRoot
        assertTrue(during.height > 0f)
        assertEquals(settled.height * (during.width / settled.width), during.height, 1f)
    }

    @Test fun signalAndOptionalAgeBothFitAtLargeFontInANarrowPanel() {
        val readingMillis = System.currentTimeMillis() + 10_000
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(2f, 1.3f)) {
                    SignalQualityAndReadingAgeRow(
                        noiseLevel = 38.5f,
                        readingMillis = readingMillis,
                        contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.width(72.dp)
                    )
                }
            }
        }
        assertTextFits("38.5")
        assertTextFits("0s")
        val noise = compose.onNodeWithText("38.5").fetchSemanticsNode().boundsInRoot
        val clock = compose.onNodeWithText("0s").fetchSemanticsNode().boundsInRoot
        assertEquals("the clock stays beside signal quality", noise.center.y, clock.center.y, 1f)
    }

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun assertTextFits(text: String): TextLayoutResult {
        val layout = textLayout(text)
        val lastLine = layout.lineCount - 1
        val widestLine = (0..lastLine).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        assertTrue("$text width $widestLine fits ${layout.size}", widestLine <= layout.size.width + 1f)
        assertTrue(
            "$text height ${layout.multiParagraph.height} fits ${layout.size}",
            layout.multiParagraph.height <= layout.size.height + 1f
        )
        assertFalse("$text is ellipsized", layout.isLineEllipsized(lastLine))
        assertEquals("the whole label is laid out", text.length, layout.getLineEnd(lastLine))
        return layout
    }

    private companion object {
        const val SENSOR = "3MH01M"
        const val HEADER_WIDTH_DP = 328
        const val REBUILD_STATUS = "Unable to rebuild sensor history"
    }
}
