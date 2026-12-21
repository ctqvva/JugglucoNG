package tk.glucodata

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The native UI text (esjugglucotext.cpp) is outside Android resources, so the resource
 * guardrails never see it: "checked", "Deleted" and "Summary graph" stayed English there.
 */
class SpanishNativeTextTests {
    private val curve = listOf("src/main/cpp/curve", "Common/src/main/cpp/curve").map(::File).first { it.isDirectory }
    private val literal = Regex(""""((?:[^"\\\n]|\\.)*)"""")

    private fun literals(name: String): List<String> =
        literal.findAll(File(curve, name).readText().replace(Regex("//[^\n]*"), ""))
            .map { it.groupValues[1] }
            .filter { Regex("[A-Za-z]{2}").containsMatchIn(it) }
            .toList()

    // Same in Spanish: product words, abbreviations, month names, includes.
    private val sameInSpanish = setOf(
        "Sensor", "SD: %.2f", "Feb", "Mar", "May", "Jun", "Jul", "Sep", "Oct", "Nov",
        "jugglucotext.hpp", "logs.hpp",
    )

    @Test
    fun spanishNativeTextHasNoEnglishLeftOver() {
        val english = literals("jugglucotext.cpp").toSet()
        val leftOver = literals("esjugglucotext.cpp").filter { it in english && it !in sameInSpanish }.distinct()
        assertTrue("esjugglucotext.cpp still English: $leftOver", leftOver.isEmpty())
    }

    @Test
    fun spanishDefaultLabelsAndShortcutsFitTheirBuffers() {
        // settings.hpp strcpy()s them into char name[12]: at most 11 UTF-8 bytes.
        val text = File(curve, "esjugglucotext.cpp").readText()
        val shortcuts = Regex("""\{\s*"([^"]+)"\s*,\s*[.\d]""").findAll(text).map { it.groupValues[1] }
        val labels = Regex("""eslabels\[\]\s*=\s*\{(.*?)\};""", RegexOption.DOT_MATCHES_ALL).find(text)!!.groupValues[1]
            .let { literal.findAll(it).map { m -> m.groupValues[1] } }
        val tooLong = (shortcuts + labels).filter { it.toByteArray().size > 11 }.toList()
        assertTrue("longer than 11 bytes: $tooLong", tooLong.isEmpty())
    }
}
