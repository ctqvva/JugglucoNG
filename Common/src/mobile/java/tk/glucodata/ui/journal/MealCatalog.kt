package tk.glucodata.ui.journal

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.embedding.Content
import com.google.mlkit.genai.embedding.EmbeddingGeneration
import com.google.mlkit.genai.embedding.EmbeddingRequest
import com.google.mlkit.genai.embedding.TextPart
import java.io.File
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class MealMacros(val carbs: Double, val fiber: Double, val protein: Double, val fat: Double) {
    operator fun plus(other: MealMacros) = MealMacros(carbs + other.carbs, fiber + other.fiber, protein + other.protein, fat + other.fat)
    fun portion(grams: Int) = MealMacros(carbs * grams / 100, fiber * grams / 100, protein * grams / 100, fat * grams / 100)
}

internal data class MealMatch(val name: String, val source: String, val per100: MealMacros)
internal data class MealLine(
    val item: MealIngredient, val choices: List<MealMatch>, val selected: MealMatch?, val edited: Boolean = false
) {
    fun weight(grams: Int) = copy(item = item.copy(grams = grams), edited = true)
}

internal fun List<MealLine>.totals(): MealMacros? {
    if (isEmpty()) return null
    return fold(MealMacros(0.0, 0.0, 0.0, 0.0)) { sum, line ->
        if (line.item.grams !in 1..5000) return null
        sum + (line.selected ?: return null).per100.portion(line.item.grams)
    }
}

private fun normalized(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
    .replace(Regex("[\\p{M}]"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

private val dry = Regex("\\b(dry|uncooked|unprepared|raw)\\b")
private val cooked = Regex("\\b(cooked|boiled|steamed|baked|fried|roasted|grilled)\\b")

internal fun MealIngredient.lookup(): String {
    val label = normalized(name)
    if (label in setOf("mandarin orange", "mandarin oranges", "tangerine", "tangerines", "mandarins")) return "mandarin"
    val state = normalized(preparation)
    val grain = Regex("\\b(penne|pasta|rigatoni|fusilli|spaghetti|macaroni|rice)\\b")
    if (!grain.containsMatchIn(label) || label.contains("sauce")) return label
    val base = cooked.replace(dry.replace(label, ""), "").trim()
    return when {
        dry.containsMatchIn("$label $state") -> "$base dry"
        label.contains("fried") -> label
        cooked.containsMatchIn("$label $state") -> "$base cooked"
        else -> label
    }
}

// System-managed embeddings are optional. Never download a model in response to a lookup.
private suspend fun semanticOrder(query: String, candidates: List<MealMatch>): List<MealMatch> {
    if (candidates.size < 2) return candidates
    return try {
        withTimeoutOrNull(900) {
            val models = EmbeddingGeneration.getEmbeddingModels()
            try {
                val model = models.firstOrNull { it.checkStatus() == FeatureStatus.AVAILABLE }
                    ?: return@withTimeoutOrNull null
                suspend fun vector(text: String) = model.generateEmbedding(
                    EmbeddingRequest(Content(listOf(TextPart(text))))
                ).embedding.vector
                val q = vector(query)
                fun dot(a: FloatArray, b: FloatArray) = a.indices.sumOf { (a[it] * b[it]).toDouble() }
                candidates.take(4).map { food ->
                    val v = vector(food.name)
                    food to dot(q, v) / sqrt(dot(q, q) * dot(v, v))
                }.sortedByDescending { it.second }.map { it.first } + candidates.drop(4)
            } finally {
                models.forEach { it.close() }
            }
        } ?: candidates
    } catch (_: LinkageError) {
        candidates
    } catch (_: java.util.ServiceConfigurationError) {
        candidates
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        candidates
    }
}

internal class MealCatalog private constructor(private val db: SQLiteDatabase, private val index: String) {
    companion object {
        @Volatile private var instance: MealCatalog? = null

        suspend fun get(context: Context): MealCatalog = withContext(Dispatchers.IO) {
            instance ?: synchronized(this@Companion) {
                instance ?: install(context.applicationContext).also { instance = it }
            }
        }

        private fun install(context: Context): MealCatalog {
            val file = File(context.noBackupFilesDir, "meal-catalog-v1.sqlite")
            if (!file.exists()) {
                val tmp = File(file.parentFile, file.name + ".tmp")
                GZIPInputStream(context.assets.open("foods/meal-catalog.sqlite.pack")).use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                check(tmp.renameTo(file))
            }
            val conn = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            // Android's platform SQLite does not always include FTS5.
            val index = try {
                conn.rawQuery("SELECT rowid FROM search WHERE search MATCH 'rice' LIMIT 1", null).use { it.moveToFirst() }
                "search"
            } catch (_: SQLiteException) {
                conn.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS legacy USING fts4(term, tokenize=unicode61)")
                conn.execSQL("INSERT INTO legacy(rowid,term) SELECT rowid,term FROM aliases WHERE NOT EXISTS (SELECT 1 FROM legacy)")
                "legacy"
            }
            return MealCatalog(conn, index)
        }
    }

    private fun find(query: String, exact: Boolean): List<MealMatch> {
        val tokens = query.split(' ').filter { it.isNotBlank() }.take(8)
        if (tokens.isEmpty()) return emptyList()
        val condition = if (exact) "a.term = ?" else "a.rowid IN (SELECT rowid FROM $index WHERE $index MATCH ?)"
        val arg = if (exact) query else tokens.joinToString(" ") { "$it*" }
        val sql = """SELECT f.name, f.source, f.code, f.available_carbs_g, f.fiber_g, f.protein_g, f.fat_g
            FROM aliases a JOIN foods f ON a.food=f.id WHERE $condition
            ORDER BY a.preferred DESC, length(a.term), f.id LIMIT 24"""
        return db.rawQuery(sql, arrayOf(arg)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(MealMatch(cursor.getString(0), cursor.getString(1) + " " + cursor.getString(2),
                        MealMacros(cursor.getDouble(3), cursor.getDouble(4), cursor.getDouble(5), cursor.getDouble(6))))
                }
            }.distinct().take(6)
        }
    }

    suspend fun search(term: String) = withContext(Dispatchers.IO) {
        val query = normalized(term)
        (find(query, true) + find(query, false)).distinct().take(6)
    }

    suspend fun ground(item: MealIngredient): MealLine = withContext(Dispatchers.IO) {
        val term = item.lookup()
        val exact = find(term, true)
        val options = exact.ifEmpty { semanticOrder(term, find(term, false)) }
        // Uncertain retrieval is a choice, never silently counted as zero.
        val state = normalized(item.preparation)
        val selected = (exact.firstOrNull() ?: options.singleOrNull()?.takeIf {
            normalized(it.name).split(' ').sorted() == term.split(' ').sorted()
        })?.takeUnless { food ->
            val label = normalized(food.name)
            (dry.containsMatchIn(state) && cooked.containsMatchIn(label)) ||
                (cooked.containsMatchIn(state) && dry.containsMatchIn(label)) ||
                (state == "fried" && !label.contains("fried"))
        }
        // Show the other citrus record as a correction, never change the selected identity by size alone.
        val alternate = when (term) {
            "orange" -> find("mandarin", true)
            "mandarin" -> find("orange", true)
            else -> emptyList()
        }
        MealLine(item, (options + alternate.take(1)).distinct(), selected)
    }
}
