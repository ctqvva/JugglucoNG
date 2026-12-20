package tk.glucodata

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Settings::mklabels() strcpy()s each default label into Variables::name[12] on a fresh install.
 * A longer label overruns into the next entry's prec/weight (zh, uk, be and iw did).
 */
class NativeDefaultLabelsTests {
    private val curve = listOf("src/main/cpp/curve", "Common/src/main/cpp/curve").map(::File).first { it.isDirectory }

    @Test
    fun defaultLabelsFitVariablesName() {
        val files = curve.listFiles { f -> f.name.endsWith("jugglucotext.cpp") }!!
        assertTrue(files.size > 10)
        val tooLong = files.flatMap { file ->
            val body = Regex("""labels\[\]\s*=\s*\{(.*?)\};""", RegexOption.DOT_MATCHES_ALL)
                .find(file.readText().replace(Regex("//[^\n]*"), ""))!!.groupValues[1]
            Regex(""""((?:[^"\\\n]|\\.)*)"""").findAll(body).map { it.groupValues[1] }
                .filter { it.toByteArray().size > 11 }.map { "${file.name}: $it" }.toList()
        }
        assertTrue("default labels over 11 UTF-8 bytes: $tooLong", tooLong.isEmpty())
    }
}
