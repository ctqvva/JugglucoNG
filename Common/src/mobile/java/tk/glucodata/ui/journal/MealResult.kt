package tk.glucodata.ui.journal

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal data class MealResult(
    val vessel: String,
    val lines: List<MealLine>,
    val cloud: List<EstimatedFood> = emptyList(),
    val gemma: Boolean = false
) {
    val plate get() = MealPlate(vessel, lines.map { it.item })
    fun revised(rows: List<MealLine>) = copy(lines = rows, cloud = emptyList())
}

internal suspend fun analyzeLocal(
    context: Context, frames: List<Bitmap>, session: MealEngine?,
    prior: MealPlate? = null, hint: String? = null, download: Boolean = false
): MealResult? {
    val prompt = componentPrompt(prior, hint)
    val plate = if (session != null) session.run(frames, prompt) else withContext(Dispatchers.IO) {
        withTimeout(if (download) 600_000L else 90_000L) { nanoMeal(frames, prompt, download) }
    } ?: return null
    val catalog = MealCatalog.get(context)
    return MealResult(plate.vessel, plate.items.map { catalog.ground(it) }, gemma = session != null)
}

internal suspend fun reviseMeal(context: Context, result: MealResult, hint: String): MealResult {
    val correction = dryCorrection(hint, result.lines)
    if (correction != null) {
        val (index, item) = correction
        val row = MealCatalog.get(context).ground(item)
        require(row.selected != null)
        val rows = result.lines.toMutableList()
        rows[index] = row.copy(edited = true)
        val remaining = hint.substringAfter(',', "").trim()
        return if (remaining.isEmpty()) result.revised(rows)
        else reviseMeal(context, result.revised(rows), remaining)
    }
    val session = if (result.gemma) MealEngine(context.applicationContext) else null
    val patch = session.use {
        analyzeLocal(context, emptyList(), it, result.plate, hint) ?: throw NanoUnavailable()
    }
    // A text-only update cannot silently undo a manual weight, remove a row or
    // change an unrelated ingredient. Reject ambiguous replacements.
    val next = patch.lines.toMutableList()
    result.lines.forEach { old ->
        val index = next.indices.singleOrNull { next[it].item.name.equals(old.item.name, true) }
        if (index == null) {
            require(!old.edited && next.size >= result.lines.size)
        } else if (old.edited || old.item == next[index].item) next[index] = old
    }
    return patch.revised(next)
}
