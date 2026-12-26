package tk.glucodata.ui.journal

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.ThemeMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = MealPhotoDialogTests.TestApplication::class, qualifiers = "en-w360dp-h760dp-xhdpi")
class MealPhotoDialogTests {
    class TestApplication : Applic() { override fun onCreate() = Unit }
    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        val file = File("build/reports/meal-photo/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use {
            compose.onNode(isDialog()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun newFoodEntryOffersPhotoEstimationInTheStandardEditor() {
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                JournalEntrySheet(
                    unit = "mmol/L", selectedTimestamp = 1L, insulinPresets = emptyList(),
                    initialType = JournalEntryType.CARBS, onDismiss = {},
                    onSave = { error("Opening the picker must not save a meal") },
                    sensorSerialProvider = { null }
                )
            }
        }
        compose.mainClock.advanceTimeBy(1500)
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().assertIsDisplayed()
        capture("entry")
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Take a photo").assertExists()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Continue with ChatGPT").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Send photo to ChatGPT").assertDoesNotExist()
    }

    @Test fun savedRegistrationCanBeRemovedBeforeChoosingAPhotoAfterRestart() {
        lateinit var context: Context
        compose.setContent {
            context = LocalContext.current
            JugglucoTheme(ThemeMode.DARK) { MealPhotoAction { error("Unexpected confirmation") } }
        }
        val file = File(context.noBackupFilesDir, "meal-chatgpt.json")
        file.writeText("""{"host":"test-host","client":"previous-account","subject":"test-subject"}""")
        assertEquals(ChatGptSignIn.Registration.VERIFIED, runBlocking { ChatGptSignIn.registrationState(context) })
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Account").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Forget")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Forget").performClick()
        compose.waitUntil(5000) {
            compose.onAllNodes(hasText("Continue with ChatGPT")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("Forget")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Forget").assertDoesNotExist()
        assertEquals("""{"host":"test-host"}""", file.readText())
    }

    @Test fun rateLimitKeepsLocalOptionsAndDoesNotLaunchBrowser() {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.noBackupFilesDir, "meal-chatgpt.json")
        val until = System.currentTimeMillis() + 300_000
        file.writeText("""{"host":"test-host","pendingClient":"oaiapp_fixture","retryAt":$until}""")
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) { MealPhotoAction { error("Unexpected confirmation") } }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Continue with ChatGPT").performScrollTo().performClick()
        val warning = "ChatGPT limited sign-in attempts (HTTP 429). Try again later."
        compose.waitUntil(5000) { compose.onAllNodes(hasText(warning)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Continue with ChatGPT").assertDoesNotExist()
        compose.onNodeWithText("Take a photo").assertExists()
        compose.onNodeWithText("Forget").assertDoesNotExist()
        assertNull(shadowOf(app).peekNextStartedActivity())
        capture("login-limited")
    }

    @Test fun loginOpensTheSystemBrowserWithoutAPhoto() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { MealPhotoAction { error("Unexpected confirmation") } }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Continue with ChatGPT").performScrollTo().performClick()
        compose.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onNodeWithText("Connection failed").assertDoesNotExist()
            app.peekNextStartedActivity()?.action == Intent.ACTION_VIEW
        }
        val url = requireNotNull(app.nextStartedActivity.data)
        assertEquals("https", url.scheme)
        assertEquals("auth.openai.com", url.host)
        assertEquals("/api/accounts/authorize", url.path)
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test fun cameraPreviewHasSpaceAndShutterWaitsForCamera() {
        RuntimeEnvironment.setFontScale(1.3f)
        val ready = mutableStateOf(false)
        var captures = 0
        val torch = mutableStateOf(false)
        var cancelled = false
        lateinit var view: PreviewView
        compose.setContent {
            val context = LocalContext.current
            view = remember { PreviewView(context) }
            JugglucoTheme(ThemeMode.DARK) {
                MealPhotoViewfinder(view, ready.value, { cancelled = true }, torch = torch.value, onTorch = { torch.value = it }) { captures++ }
            }
        }
        val shutter = compose.onNodeWithText("Take a photo")
        shutter.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(view.width > 0 && view.height > 0)
            ready.value = true
        }
        compose.onNodeWithContentDescription("Flash").performClick()
        assertTrue(torch.value)
        capture("camera")
        shutter.performClick()
        assertEquals(1, captures)
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        assertTrue(cancelled)
        assertEquals(1, captures)
    }

    @Test fun removingLocalWeightsRequiresConfirmationAndRestoresTheDownloadOption() {
        val file = RuntimeEnvironment.getApplication().mealModel()
        file.writeText("fake model")
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) { MealPhotoAction { error("Unexpected confirmation") } }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Gemma").performClick()
        compose.onNodeWithContentDescription("Delete").performScrollTo().performClick()
        assertTrue(file.exists())
        val part = RuntimeEnvironment.getApplication().mealModelPart()
        part.writeText("interrupted download")
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5000) { !file.exists() && !part.exists() }
        compose.waitUntil(5000) {
            compose.onAllNodes(hasText("Gemma 4 E2B · 2.48 GB")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Gemma 4 E2B · 2.48 GB").performScrollTo().performClick()
        compose.onNodeWithText("2.48 GB · GPU · Hugging Face").assertIsDisplayed()
        assertTrue(!file.exists())
    }

    @Test fun abandonedModelDownloadIsReclaimedWhenPickerOpens() {
        RuntimeEnvironment.getApplication().mealModel().delete()
        val part = RuntimeEnvironment.getApplication().mealModelPart()
        part.writeText("partial download")
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) { MealPhotoAction { error("Unexpected confirmation") } }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.waitUntil(5000) { !part.exists() }
        compose.onNodeWithText("Gemma").performClick()
        compose.onNodeWithText("Gemma 4 E2B · 2.48 GB").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h720dp-xhdpi")
    fun narrowRtlChooserKeepsActionsReachable() {
        RuntimeEnvironment.setFontScale(1.3f)
        val app = RuntimeEnvironment.getApplication()
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl
            ) {
                JugglucoTheme(ThemeMode.LIGHT) { MealPhotoAction { error("Unexpected confirmation") } }
            }
        }
        compose.onNodeWithContentDescription(app.getString(tk.glucodata.R.string.meal_photo_title)).performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(tk.glucodata.R.string.meal_photo_login)).performScrollTo().assertIsDisplayed()
        capture("rtl")
    }

    @Test fun cancelBeforeSelectionNeverChangesTheDraft() {
        var applied: String? = null
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { MealPhotoAction { applied = it } }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Take a photo").assertExists()
        capture("picker")
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertNull(applied)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h760dp-xhdpi")
    fun installedModelIsAnExplicitChoiceAndNeverOpensLogin() {
        val app = RuntimeEnvironment.getApplication()
        app.mealModel().writeText("fixture")
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { MealPhotoAction { error("Unexpected confirmation") } }
        }
        compose.onNodeWithContentDescription("Оценить углеводы по фото").performClick()
        compose.onNodeWithText("Gemma").performClick()
        compose.onNodeWithText("Фото еды").assertIsDisplayed()
        compose.onNodeWithText("Nano").assertIsDisplayed()
        capture("picker-ru")
        compose.onNodeWithText("ChatGPT").performClick()
        compose.onNodeWithText("Продолжить с ChatGPT").performScrollTo().assertIsDisplayed()
        assertNull(shadowOf(app).peekNextStartedActivity())
    }

    @Test fun compactReviewKeepsVerificationVisibleAndHidesRawMetadata() {
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        val meal = runBlocking {
            val catalog = MealCatalog.get(RuntimeEnvironment.getApplication())
            MealResult("wooden cutting board", listOf("cucumber", "orange", "cracker").map {
                catalog.ground(MealIngredient(it, "unknown", 100))
            })
        }
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { MealPhotoReview(bitmap, meal, {}) { error("Unexpected confirmation") } }
        }
        compose.onNodeWithText("wooden cutting board").assertDoesNotExist()
        compose.onNodeWithText("SR 168409", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Verified carbs (g)").assertIsDisplayed()
        compose.onNodeWithText("Confirm").assertIsDisplayed().assertIsNotEnabled()
        capture("ingredients")
        compose.onNodeWithText("Cucumber · 100 g").performClick()
        compose.onNodeWithText("SR 168409", substring = true).assertExists()
    }

    @Test fun portionEditRecomputesCatalogTotalAndClearsPriorConfirmation() {
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
        val line = runBlocking {
            MealCatalog.get(RuntimeEnvironment.getApplication()).ground(MealIngredient("Penne", "cooked", 150))
        }
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                MealPhotoReview(bitmap, MealResult("plate", listOf(line)), {}) { error("Unexpected confirmation") }
            }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("44")
        compose.onNodeWithText("Penne · 150 g").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Increase value").performScrollTo().performClick()
        compose.onNodeWithText("Penne · 175 g").assertExists()
        compose.onNodeWithText("Catalog carbs exclude fibre.").assertExists()
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        capture("portions")
    }

    @Test fun estimateDoesNotBecomeAConfirmedAmount() {
        RuntimeEnvironment.setFontScale(1.3f)
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        val items = listOf(EstimatedFood("Rice", 150, 32, 50), EstimatedFood("Soup", 300, 10, 15))
        var applied: String? = null
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                Box(Modifier.fillMaxSize()) {
                    MealPhotoReview(bitmap, MealResult(UNKNOWN_VESSEL, items.map {
                        MealLine(MealIngredient(it.name, "cooked", it.grams), emptyList(), null)
                    }, items), {}) { applied = it }
                }
            }
        }
        compose.onNodeWithText(UNKNOWN_VESSEL).assertDoesNotExist()
        compose.onNodeWithText("Estimated carbs 42–65 g").assertExists()
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        capture("review")
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("42–65")
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        field.performTextReplacement("28,5")
        assertNull(applied)
        compose.onNodeWithText("Confirm").performClick()
        assertEquals("28.5", applied)
    }
}
