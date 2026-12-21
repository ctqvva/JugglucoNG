package tk.glucodata.data.food

import android.content.Context
import java.io.BufferedReader
import java.io.Reader
import java.util.Locale
import tk.glucodata.Natives

/**
 * The composition tables compiled into the native library (the UK "Composition of Foods"
 * dataset Juggluco has always shipped): about 2,900 foods, per 100 g, named in English.
 *
 * The names are read out once and matched here with [FoodSearch], the same as every other
 * shelf, instead of being handed to the native regex search. `assets/foods/reference_names.tsv`
 * translates them, keyed by the English name; the English name stays searchable.
 */
object ReferenceFoods {
    const val KEY_PREFIX = "ref:"
    const val NAMES_ASSET = "foods/reference_names.tsv"
    private const val TAG = "ReferenceFoods"
    private const val ENGLISH = "en"

    private class Columns(val carbs: Int, val protein: Int?, val fat: Int?, val fiber: Int?, val kcal: Int?)

    internal class Name(val id: Int, val local: FoodSearch.IndexedName, val english: FoodSearch.IndexedName?)

    private class Index(val language: String, val names: List<Name>, val columns: Columns)

    @Volatile
    private var index: Index? = null

    private fun index(context: Context, language: String): Index? {
        index?.takeIf { it.language == language }?.let { return it }
        return synchronized(this) {
            index?.takeIf { it.language == language } ?: runCatching { buildIndex(context, language) }
                .onFailure { tk.glucodata.Log.stack(TAG, "index", it) }
                .getOrNull()
                ?.also { index = it }
        }
    }

    private fun buildIndex(context: Context, language: String): Index {
        val count = Natives.foodnr().coerceAtLeast(0)
        val labels = (0 until count).map { Natives.idfoodlabel(it)?.trim().orEmpty() }
        val translated = if (language == ENGLISH) emptyMap() else runCatching {
            context.assets.open(NAMES_ASSET).bufferedReader(Charsets.UTF_8).use { translations(it, language) }
        }.onFailure { tk.glucodata.Log.stack(TAG, "read $NAMES_ASSET", it) }.getOrDefault(emptyMap())
        val componentLabels = Natives.getcomponentlabels().orEmpty().map { it.orEmpty().lowercase(Locale.ROOT) }
        val units = Natives.getcomponentunits().orEmpty().map { it.orEmpty().lowercase(Locale.ROOT) }
        fun column(vararg needles: String, unit: String? = null): Int? = componentLabels.indices.firstOrNull { i ->
            needles.any { componentLabels[i].contains(it) } && (unit == null || units.getOrNull(i)?.trim() == unit)
        }
        return Index(
            language = language,
            names = names(labels, translated),
            columns = Columns(
                carbs = column("carbohydrate") ?: 0,
                protein = column("protein"),
                // "Fat" before "Saturated fat" in the table; an exact match keeps it that way.
                fat = componentLabels.indexOf("fat").takeIf { it >= 0 } ?: column("fat"),
                fiber = column("fibre", "fiber"),
                kcal = column("energy", unit = "kcal")
            )
        )
    }

    /** English name -> name in [language], from the names table; empty when it has no such column. */
    internal fun translations(reader: Reader, language: String): Map<String, String> {
        val lines = BufferedReader(reader).lineSequence().filter { it.isNotEmpty() && !it.startsWith("#") }.iterator()
        if (!lines.hasNext()) return emptyMap()
        val header = lines.next().split('\t')
        val englishColumn = header.indexOf(ENGLISH)
        val localColumn = header.indexOf(language)
        if (englishColumn < 0 || localColumn < 0 || localColumn == englishColumn) return emptyMap()
        val result = HashMap<String, String>()
        for (line in lines) {
            val cells = line.split('\t')
            val local = cells.getOrNull(localColumn)?.trim().orEmpty()
            if (local.isNotEmpty()) result[cells[englishColumn]] = local
        }
        return result
    }

    /** The table's labels by id, shown in translation where there is one. */
    internal fun names(labels: List<String>, translated: Map<String, String>): List<Name> =
        labels.mapIndexedNotNull { id, label ->
            if (label.isEmpty()) return@mapIndexedNotNull null
            val local = translated[label]
            Name(id, FoodSearch.IndexedName(local ?: label), local?.let { FoodSearch.IndexedName(label) })
        }

    /** The translated name first, then the English one, so "apple" still finds Manzana. */
    internal fun match(names: List<Name>, query: String, limit: Int): List<Name> {
        val local = FoodSearch.search(names, query, limit) { it.local }
        if (local.size >= limit) return local
        val seen = local.mapTo(HashSet()) { it.id }
        val english = FoodSearch.search(names.filter { it.english != null && it.id !in seen }, query, limit - local.size) {
            it.english!!
        }
        return local + english
    }

    /** Blocking (JNI); call off the main thread. */
    fun search(context: Context, locale: Locale, query: String, limit: Int): List<FoodItem> {
        val index = index(context, locale.language.lowercase(Locale.ROOT)) ?: return emptyList()
        return match(index.names, query, index.names.size)
            .asSequence()
            .mapNotNull { item(it.id, it.local.name, index.columns) }
            .take(limit).toList()
    }

    private fun item(id: Int, name: String, columns: Columns): FoodItem? {
        val components = runCatching { Natives.getcomponents(id) }.getOrNull() ?: return null
        // Thousandths of the unit; negative values are the table's "unknown" and "trace".
        fun value(column: Int?): Float? = column
            ?.let { components.getOrNull(it) }
            ?.takeIf { it >= 0 }
            ?.let { it / 1000f }
        val carbs = value(columns.carbs) ?: return null
        return FoodItem(
            key = KEY_PREFIX + id,
            source = FoodSource.REFERENCE,
            name = name,
            referenceGrams = 100f,
            carbs = carbs,
            protein = value(columns.protein),
            fat = value(columns.fat),
            fiber = value(columns.fiber),
            kcal = value(columns.kcal)
        )
    }
}
