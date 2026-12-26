package tk.glucodata.ui.journal

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [33], application = Application::class)
class MealPipelineTests {
    @Test fun gemmaWaitsForStartupAcknowledgmentBeforeSendingInference() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val context = object : ContextWrapper(app) {
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int) = true
            override fun unbindService(conn: ServiceConnection) = Unit
        }
        val main = Looper.getMainLooper()
        var warmup: Messenger? = null
        var generations = 0
        val remote = Messenger(Handler(main) { message ->
            if (message.data.containsKey("prompt")) {
                generations++
                val response = Message.obtain()
                response.data.putString("result", MealPlate("plate", listOf(MealIngredient("rice", "cooked", 80))).json())
                message.replyTo.send(response)
            } else warmup = message.replyTo
            true
        })
        MealEngine(context).use { engine ->
            engine.onServiceConnected(ComponentName(app, MealInferenceService::class.java), remote.binder)
            val call = async(start = CoroutineStart.UNDISPATCHED) { engine.run(emptyList(), "test") }
            shadowOf(main).idle()
            assertNotNull(warmup)
            assertEquals(0, generations)
            warmup!!.send(Message.obtain().apply { data.putBoolean("ready", true) })
            withTimeout(5_000) {
                while (!call.isCompleted) {
                    shadowOf(main).idle()
                    delay(1)
                }
            }
            assertEquals(80, call.await()!!.items.single().grams)
            assertEquals(1, generations)
        }
    }

    @Test fun nanoDisconnectFailsPendingRequestWithoutRebinding() = runBlocking {
        var binds = 0
        var unbinds = 0
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                binds++
                return true
            }
            override fun unbindService(conn: ServiceConnection) { unbinds++ }
        }
        MealEngine(context, gemma = false).use { engine ->
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { engine.run(emptyList(), "test") }.exceptionOrNull()
            }
            engine.onServiceDisconnected(ComponentName(context, MealInferenceService::class.java))
            assertTrue(request.await() is IllegalStateException)
        }
        assertEquals(1, binds)
        assertEquals(1, unbinds)
    }

    @Test fun citrusIsDistinctAndOffersAnExplicitCorrection() = runBlocking {
        val catalog = MealCatalog.get(RuntimeEnvironment.getApplication())
        val orange = catalog.ground(MealIngredient("orange", "raw", 131))
        val mandarin = catalog.ground(MealIngredient("tangerine", "raw", 88))
        assertEquals("SR 169097", orange.selected?.source)
        assertEquals("SR 169105", mandarin.selected?.source)
        assertTrue(orange.choices.contains(mandarin.selected))
        assertTrue(mandarin.choices.contains(orange.selected))
    }

    @Test fun viewsDescribeAngleAndOnlySupplyPlausibleScale() {
        val first = MealView(MealPose(0f, 0f, 1f), mealSpanCm(4f, 5f, 6f, 1f))
        val second = MealView(MealPose(0.7071f, 0f, 0.7071f))
        val prompt = componentPrompt(views = listOf(first, second))
        assertTrue(prompt.contains("View 1: 0 degrees from overhead, long edge roughly 30 cm"))
        assertTrue(prompt.contains("View 2: 45 degrees from overhead, direction changed 45 degrees."))
        assertNull(mealSpanCm(0f, 5f, 6f, 1f))
        assertNull(mealSpanCm(Float.NaN, 5f, 6f, 1f))
        assertFalse(componentPrompt().contains("long edge"))
    }

    @Test fun shippedCatalogSeparatesDryWeightsFromVisualMass() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val catalog = MealCatalog.get(app)
        val rows = listOf(
            MealIngredient("Penne", "cooked", 150),
            MealIngredient("Bolognese sauce", "cooked", 110),
            MealIngredient("Parmesan", "unknown", 10)
        ).map { catalog.ground(it) }
        val meal = MealResult("plate", rows)
        assertEquals(listOf("SR 169737", "CoFID 19-476", "SR 170848"), rows.map { it.selected?.source })
        assertEquals(46.992, rows.totals()!!.carbs, 0.001)
        val patched = reviseMeal(app, meal, "60 g uncooked pasta")
        assertEquals("SR 169736", patched.lines.first().selected?.source)
        assertEquals(patched, reviseMeal(app, meal, "60 г сухих макарон"))
        assertNull(dryCorrection("-60 g dry pasta", rows))
        assertNull(dryCorrection("1.60 g dry pasta", rows))
        assertNull(catalog.ground(MealIngredient("rice", "fried", 100)).selected)
        assertEquals(rows.drop(1), patched.lines.drop(1))
        val values = patched.lines.totals()!!
        assertEquals(46.284, values.carbs, 0.001)
        assertEquals(2.69, values.fiber, 0.001)
        assertEquals(24.379, values.protein, 0.001)
        assertEquals(16.166, values.fat, 0.001)
        assertEquals(78.65, catalog.ground(MealIngredient("rice", "dry", 100)).selected!!.per100.carbs, 0.001)
        assertEquals(catalog.search("penne"), catalog.search("pénne"))
        assertTrue(catalog.search("макароны").any { it.source == "SR 169737" })
        assertTrue(catalog.search("bologn").any { it.source == "CoFID 19-476" })
        assertNull((rows + catalog.ground(MealIngredient("qwertyxyz", "unknown", 50))).totals())
        assertNull(listOf(rows.first().weight(0)).totals())
    }

    @Test fun textPatchCannotReplaceUnmentionedOrManuallyEditedIngredients() {
        fun row(name: String, grams: Int) = MealLine(MealIngredient(name, "cooked", grams), emptyList(), null)
        val old = MealResult("bowl", listOf(row("rice", 100).weight(80), row("beans", 40), row("peas", 20)))
        val patch = MealResult("deep bowl", listOf(row("rice", 130), row("peas", 25), row("+tofu", 60)))
        val updated = old.applyPatch(patch)
        assertEquals("deep bowl", updated.vessel)
        assertEquals(old.lines.take(2) + row("peas", 25) + row("tofu", 60), updated.lines)
        for (invalid in listOf(listOf(row("oats", 40)), listOf(row("+rice", 10)), listOf(row("peas", 30), row("peas", 55)))) {
            assertThrows(IllegalArgumentException::class.java) { old.applyPatch(patch.copy(lines = invalid)) }
        }
    }

    @Test fun cloudResultWithoutVesselCanBeCorrectedLocally() {
        fun row(name: String, grams: Int) = MealLine(MealIngredient(name, "cooked", grams), emptyList(), null)
        val cloud = MealResult("", listOf(row("rice", 100)))
        // The correction prompt sends this plate; a reply keeping the vessel
        // must pass checked() instead of failing on an empty vessel.
        assertEquals(UNKNOWN_VESSEL, cloud.plate.checked().vessel)
        assertTrue(componentPrompt(cloud.plate, "more rice").contains(UNKNOWN_VESSEL))
        val patch = MealResult(UNKNOWN_VESSEL, listOf(row("rice", 130)))
        val updated = cloud.applyPatch(patch)
        assertEquals("", updated.vessel)
        assertEquals(130, updated.lines.single().item.grams)
        assertEquals("bowl", cloud.copy(vessel = "bowl").applyPatch(patch).vessel)
    }

    @Test fun nonFoodInvalidWeightsAndPartialAnswersFailClosed() {
        val ok = MealPlate("bowl", listOf(MealIngredient("rice", "cooked", 120)))
        assertEquals(ok, readPlate(ok.json()))
        for (invalid in listOf(ok.json() + " extra", ok.json().replace("120", "0"),
            ok.json().replace("120", "5001"), ok.copy(items = emptyList()).json(), """{"items":[{}]}""")) {
            assertThrows(Exception::class.java) { readPlate(invalid) }
        }
        assertFalse(componentPrompt().contains("carb"))
        assertTrue(componentPrompt(ok, "more rice").contains(ok.json()))
    }

    @Test fun interruptedFirstFrameBlocksOverlappingWorkAndCanBeRetried() {
        val gate = MealFrameGate()
        val level = MealPose(0f, 0f, 1f)
        gate.reserve(1000, level)
        assertFalse(gate.eligible(5000, level, true, true))
        assertFalse(gate.eligible(5400, level, true, true))
        gate.rollback()
        assertFalse(gate.eligible(5500, level, true, true))
        assertTrue(gate.eligible(5850, level, true, true))
    }

    @Test fun frameGateRequiresFocusStillnessNewAngleAndCooldownThenStops() {
        val gate = MealFrameGate()
        val level = MealPose(0f, 0f, 1f)
        val tilt = MealPose(0.5f, 0f, 0.8660254f)
        assertFalse(gate.eligible(0, level, false, true))
        assertFalse(gate.eligible(1000, level, true, true))
        assertFalse(gate.eligible(1349, level, true, true))
        assertFalse(gate.eligible(1350, level, true, false))
        assertFalse(gate.eligible(1400, level, true, true))
        assertTrue(gate.eligible(1750, level, true, true))
        gate.reserve(1750, level)
        gate.commit()
        assertFalse(gate.eligible(5249, tilt, true, true))
        assertFalse(gate.eligible(5300, level, true, true))
        assertFalse(gate.eligible(6000, tilt, true, true))
        assertTrue(gate.eligible(6350, tilt, true, true))
        gate.reserve(6350, tilt)
        assertFalse(gate.eligible(12000, level, true, true))
        assertFalse(gate.eligible(14000, level, true, true))
        // A cancelled second estimate returns its slot for a retry, while a
        // committed result keeps both slots spent.
        gate.rollback()
        assertFalse(gate.eligible(14000, tilt, true, true))
        assertTrue(gate.eligible(14350, tilt, true, true))
        gate.reserve(14350, tilt)
        gate.commit()
        gate.rollback()
        assertFalse(gate.eligible(22000, level, true, true))
        val y = ByteBuffer.allocate(80*64)
        assertEquals(0.0, sharpness(y, 80, 64, 64), 0.0)
        for (i in 0 until 64) y.put(i * 80 + 32, 127)
        assertTrue(sharpness(y, 80, 64, 64) > 35)
    }
}
