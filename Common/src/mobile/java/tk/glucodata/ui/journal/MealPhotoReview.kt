@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.NumberFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import tk.glucodata.R
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.StatusPalette
import tk.glucodata.ui.components.scrollsUnderTopBar

private fun grams(value: Double) = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(value)

@Composable
internal fun MealPreview(bitmap: Bitmap) {
    var zoom by remember { mutableStateOf(false) }
    Image(bitmap.asImageBitmap(), stringResource(R.string.photo),
        Modifier.fillMaxWidth().heightIn(max = 212.dp).clip(MaterialTheme.shapes.large).clickable { zoom = true })
    if (zoom) Dialog(onDismissRequest = { zoom = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val state = rememberTransformableState { change, offset, _ ->
            scale = (scale * change).coerceIn(1f, 6f)
            pan = if (scale == 1f) Offset.Zero else pan + offset
        }
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding()) {
                Image(bitmap.asImageBitmap(), stringResource(R.string.photo), Modifier.fillMaxSize()
                    .transformable(state).graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = pan.x.coerceIn(-size.width * (scale-1)/2, size.width * (scale-1)/2)
                        translationY = pan.y.coerceIn(-size.height * (scale-1)/2, size.height * (scale-1)/2)
                    })
                FilledTonalButton(onClick = { zoom = false }, modifier = Modifier.align(Alignment.BottomCenter),
                    shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.navigate_back)) }
            }
        }
    }
}

@Composable
internal fun MacroSummary(lines: List<MealLine>, onClick: () -> Unit) {
    val total = lines.totals()
    val accent = if (total == null) StatusPalette.warning() else StatusPalette.success()
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        AnimatedContent(total, label = "meal totals") { values ->
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (values == null) {
                    Text(stringResource(R.string.meal_check_items), color = accent)
                } else {
                    Text("≈ " + stringResource(R.string.food_carbs_value, grams(values.carbs)),
                        style = MaterialTheme.typography.headlineSmall, color = accent)
                    Text(listOf(stringResource(R.string.journal_food_protein_short, grams(values.protein)),
                        stringResource(R.string.journal_food_fat_short, grams(values.fat)),
                        stringResource(R.string.food_fiber) + " " + grams(values.fiber) + " g").joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun IngredientEditor(line: MealLine, onChange: (MealLine?) -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var choices by remember(line.choices) { mutableStateOf(line.choices) }
    LaunchedEffect(query) {
        choices = if (query.isBlank()) line.choices else {
            delay(180)
            try { MealCatalog.get(context).search(query) } catch (_: Exception) { ensureActive(); emptyList() }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (delta in listOf(-25, 25)) {
            if (delta > 0) OutlinedTextField(
                value = line.item.grams.takeIf { it > 0 }?.toString().orEmpty(),
                onValueChange = { input ->
                    if (input.isEmpty()) onChange(line.weight(0))
                    else input.toIntOrNull()?.takeIf { it in 1..5000 }?.let { onChange(line.weight(it)) }
                },
                modifier = Modifier.weight(1f), label = { Text(stringResource(R.string.food_weight) + " (g)") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            FilledTonalButton(onClick = { onChange(line.weight((line.item.grams + delta).coerceIn(1, 5000))) },
                shapes = ButtonDefaults.shapes()) { Text(if (delta > 0) "+25" else "−25") }
        }
    }
    OutlinedTextField(value = query, onValueChange = { query = it.take(80) }, modifier = Modifier.fillMaxWidth(),
        singleLine = true, label = { Text(stringResource(R.string.journal_food_search)) })
    choices.forEach { option ->
        TextButton(onClick = {
            onChange(line.copy(item = MealIngredient(option.name.take(64), "unknown", line.item.grams),
                selected = option, edited = true))
        }, shapes = ButtonDefaults.shapes()) {
            Column(Modifier.fillMaxWidth()) {
                Text(option.name)
                Text(option.source + " · " + stringResource(R.string.food_carbs_value, grams(option.per100.carbs)) + " / 100 g",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    TextButton(onClick = { onChange(null) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.remove)) }
}

@Composable
internal fun MealPhotoReview(bitmap: Bitmap, initial: MealResult, dismiss: () -> Unit, confirm: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf(initial) }
    var total by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var expanded by remember { mutableIntStateOf(-1) }
    var hint by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(false) }
    var showHint by remember { mutableStateOf(false) }
    val confirmed = confirmedCarbs(total)
    fun close() { if (total.isBlank() && result == initial && hint.isBlank()) dismiss() else discard = true }
    fun update(next: MealResult) {
        total = ""
        result = next
    }
    MealScreen(::close) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState().scrollsUnderTopBar()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            MacroSummary(result.lines) { expanded = if (expanded == -1) 0 else -1 }
            if (result.lines.any { it.selected != null }) {
                Text(stringResource(R.string.meal_catalog_carbs), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (result.cloud.isNotEmpty()) {
                Text(CHAT_GPT, style = MaterialTheme.typography.labelLarge)
                Text(stringResource(R.string.meal_photo_range, result.cloud.sumOf { it.low }, result.cloud.sumOf { it.high }))
            }
            MealPreview(bitmap)
            if (result.vessel.isNotBlank() && result.vessel != UNKNOWN_VESSEL) {
                Text(result.vessel, style = MaterialTheme.typography.labelLarge)
            }
            result.lines.forEachIndexed { index, line ->
                key(index) {
                    val choice = line.selected
                    Surface(onClick = { expanded = if (expanded == index) -1 else index },
                        enabled = !busy, shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val original = result.cloud.getOrNull(index)
                                val name = line.item.name.ifBlank { stringResource(R.string.journal_type_food) }
                                val title = if (original == null) name + " · " + stringResource(R.string.unit_carbs_value, line.item.grams.toString())
                                else stringResource(R.string.meal_photo_item, original.name, original.grams, original.low, original.high)
                                Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                Icon(if (expanded == index) Symbols.ExpandLessFilled else Symbols.EditFilled,
                                    contentDescription = stringResource(R.string.edit))
                            }
                            if (choice == null) Text(stringResource(R.string.journal_food_search), color = StatusPalette.warning())
                            else {
                                Text(choice.name + " · " + choice.source, style = MaterialTheme.typography.bodySmall)
                                if (line.item.grams > 0) Text(stringResource(R.string.food_carbs_value,
                                    grams(choice.per100.portion(line.item.grams).carbs)), color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    if (expanded == index && !busy) IngredientEditor(line) { replacement ->
                        val rows = result.lines.toMutableList()
                        if (replacement == null) { rows.removeAt(index); expanded = -1 }
                        else rows[index] = replacement
                        update(result.revised(rows))
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (result.lines.size < 12) TextButton(onClick = {
                        expanded = result.lines.size
                        update(result.revised(result.lines + MealLine(MealIngredient("", "unknown", 100), emptyList(), null, true)))
                    }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.additem)) }
                    TextButton(onClick = { showHint = !showHint }, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.meal_hint))
                    }
                }
                if (showHint) {
                    OutlinedTextField(value = hint, onValueChange = { hint = it.take(240) }, modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.meal_hint)) }, placeholder = { Text(stringResource(R.string.meal_hint_example)) })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MealDictation { hint = it.take(240) }
                        FilledTonalButton(enabled = hint.isNotBlank(), onClick = {
                            busy = true
                            failed = false
                            expanded = -1
                            scope.launch {
                                try {
                                    update(reviseMeal(context, result, hint))
                                    hint = ""
                                    showHint = false
                                } catch (_: Exception) {
                                    ensureActive()
                                    failed = true
                                } finally { busy = false }
                            }
                        }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.clone_apply)) }
                    }
                }
                if (failed) Text(stringResource(R.string.meal_hint_failed), color = MaterialTheme.colorScheme.error)
            }
            TextButton(onClick = { sources = !sources }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.food_sources))
            }
            if (sources) {
                val credits by produceState("", context) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        context.assets.open("foods/meal-sources.txt").bufferedReader().use { it.readText() }
                    }
                }
                Text(credits, style = MaterialTheme.typography.bodySmall)
            }
            Text(stringResource(R.string.meal_photo_warning), color = MaterialTheme.colorScheme.error)
            OutlinedTextField(value = total, onValueChange = { total = it }, singleLine = true,
                label = { Text(stringResource(R.string.meal_photo_total)) }, modifier = Modifier.fillMaxWidth(),
                isError = total.isNotEmpty() && confirmed == null, enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }
        Button(enabled = confirmed != null && !busy, modifier = Modifier.fillMaxWidth().padding(16.dp),
            onClick = { confirmed?.let(confirm) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.confirm)) }
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.lumiflex_discard_changes_title)) },
        confirmButton = {
            TextButton(onClick = dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.app_updates_action_discard)) }
        },
        dismissButton = {
            TextButton(onClick = { discard = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    )
}
