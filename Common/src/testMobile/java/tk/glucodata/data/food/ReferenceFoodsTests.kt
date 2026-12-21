package tk.glucodata.data.food

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The names table against the labels the native library actually holds. */
class ReferenceFoodsTests {
    private fun file(path: String) = listOf("", "Common/").map { File(it + path) }.first { it.isFile }

    private val asset = file("src/mobile/assets/" + ReferenceFoods.NAMES_ASSET)

    /** The labels as `foods/database.hpp` reads them out of the table compiled into the library. */
    private val labels: List<String> = run {
        val bytes = file("src/main/cpp/foods/alldata.dat").readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buffer.getInt(256)
        val offsets = buffer.getInt(260)
        (0 until count).map { i ->
            val start = buffer.getInt(offsets + 4 * i)
            var end = start
            while (bytes[end] != 0.toByte()) end++
            String(bytes, start, end - start, Charsets.UTF_8).trim()
        }
    }

    private fun translations(language: String) = asset.bufferedReader().use { ReferenceFoods.translations(it, language) }

    private fun found(language: String, query: String, limit: Int = 50): List<String> {
        val names = ReferenceFoods.names(labels, translations(language))
        return ReferenceFoods.match(names, query, limit).map { labels[it.id] }
    }

    @Test
    fun everyLabelHasASpanishName() {
        val spanish = translations("es")
        assertTrue(labels.size > 2800)
        assertEquals(emptyList<String>(), labels.filter { it !in spanish })
        assertEquals(emptySet<String>(), spanish.keys - labels.toSet())
        spanish.values.forEach { assertTrue(it, it.isNotBlank() && '\t' !in it) }
    }

    @Test
    fun spanishFindsTheFoodAndShowsItsSpanishName() {
        val apples = found("es", "manzana")
        assertTrue(apples.toString(), apples.first().startsWith("Apples"))
        assertTrue(apples.toString(), apples.containsAll(labels.filter { it.startsWith("Apples,") }))
        // Spanish matches come first; "pollo" also starts the English "Pollock" further down.
        assertTrue(found("es", "pollo", 10).all { "chicken" in it.lowercase() })
        val shown = ReferenceFoods.names(labels, translations("es")).first { labels[it.id].startsWith("Apples") }
        assertTrue(shown.local.name, shown.local.name.startsWith("Manzana"))
    }

    @Test
    fun englishStillFindsTheTranslatedFoods() {
        assertTrue(found("es", "apples").any { it.startsWith("Apples") })
    }

    @Test
    fun aLanguageWithoutNamesKeepsTheEnglishTable() {
        assertEquals(emptyMap<String, String>(), translations("de"))
        assertEquals(found("en", "apples"), found("de", "apples"))
        assertTrue(found("de", "apples").first().startsWith("Apples"))
    }
}
