package tk.glucodata.drivers.futan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Field
import kotlin.math.abs

class FutanAlgorithmGStateTests {

    private fun field(name: String): Field =
        FutanAlgorithm::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun setFloat(algorithm: FutanAlgorithm, name: String, value: Float) =
        field(name).setFloat(algorithm, value)

    private fun setInt(algorithm: FutanAlgorithm, name: String, value: Int) =
        field(name).setInt(algorithm, value)

    private fun getFloat(algorithm: FutanAlgorithm, name: String): Float = field(name).getFloat(algorithm)

    private fun getInt(algorithm: FutanAlgorithm, name: String): Int = field(name).getInt(algorithm)

    private fun initialize(algorithm: FutanAlgorithm, tag: String) {
        val high = tag == "HIGH"
        val buf = if (high) 7.0f else 5.2f
        val bufField = field("gBuf")
        (bufField.get(algorithm) as FloatArray).fill(buf)
        setInt(algorithm, "gV3", 1)
        setInt(algorithm, "gV5", 0)
        setInt(algorithm, "gV6", 0)
        setInt(algorithm, "gV7", 0)
        setInt(algorithm, "gV8", 0)
        setInt(algorithm, "gV9", 0)
        setFloat(algorithm, "gV2", if (high) -0.2f else -0.05f)
        setFloat(algorithm, "gV4", if (high) 2f else 0.5f)
        setFloat(algorithm, "gV10", 0f)
        setFloat(algorithm, "gV11", buf)
        setFloat(algorithm, "gV12", if (tag == "STABLE") 6f else 0f)
        setFloat(algorithm, "gV13", if (tag == "STABLE") 4f else 100f)
        field("gEnabled").setBoolean(algorithm, true)
    }

    @Test
    fun craftedModuleGStatesMatchDeviceOracle() {
        val stream = javaClass.getResourceAsStream("/futan/gstate.json")
            ?: throw AssertionError("gstate.json missing")
        val calls = JSONObject(stream.bufferedReader().use { it.readText() }).getJSONArray("calls")
        val algorithm = FutanAlgorithm()
        val method = FutanAlgorithm::class.java.getDeclaredMethod(
            "moduleG", Int::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        var previousTag = ""
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            val tag = call.getString("tag")
            val scenario = if (tag == "EXIT") "ENTER" else tag
            if (scenario != previousTag) {
                initialize(algorithm, scenario)
                previousTag = scenario
            }
            val order = call.getInt("order")
            val value = call.getDouble("value").toFloat()
            val expected = call.getDouble("expected").toFloat()
            val got = method.invoke(algorithm, order, value) as Float
            val label = "call=$i tag=$tag order=$order"
            assertEquals("$label return", expected, got, 1e-5f)
            for (name in listOf("gV2", "gV4", "gV10", "gV11", "gV12", "gV13")) {
                val want = call.getDouble(name.removePrefix("gV").let { "v$it" }).toFloat()
                assertEquals("$label $name", want, getFloat(algorithm, name), 1e-5f)
            }
            for (name in listOf("gV3", "gV5", "gV6", "gV7", "gV8", "gV9")) {
                val want = call.getInt(name.removePrefix("gV").let { "v$it" })
                assertEquals("$label $name", want, getInt(algorithm, name))
            }
            assertEquals("$label enabled", call.getInt("enabled") == 1, field("gEnabled").getBoolean(algorithm))
            if (abs(got - expected) > 1e-5f) throw AssertionError(label)
        }
    }
}
