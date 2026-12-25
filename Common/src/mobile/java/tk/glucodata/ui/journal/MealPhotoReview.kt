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
import androidx.compose.ui.layout.ContentScale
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
internal fun MealPreview(bitmap: Bitmap, thumbnail: Boolean = false) {
    var zoom by remember { mutableStateOf(false) }
    val photoSize = if (thumbnail) Modifier.size(88.dp) else Modifier.fillMaxWidth().heightIn(max = 212.dp)
    Image(bitmap.asImageBitmap(), stringResource(R.string.meal_photo_heading),
        photoSize.clip(MaterialTheme.shapes.large).clickable { zoom = true },
        contentScale = if (thumbnail) ContentScale.Crop else ContentScale.Fit)
    if (zoom) Dialog(onDismissRequest = { zoom = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val state = rememberTransformableState { change, offset, _ ->
            scale = (scale * change).coerceIn(1f, 6f)
            pan = if (scale == 1f) Offset.Zero else pan + offset
        }
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding()) {
                Image(bitmap.asImageBitmap(), stringResource(R.string.meal_photo_heading), Modifier.fillMaxSize()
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
                        stringResource(R.string.food_fiber) + " " + stringResource(R.string.unit_carbs_value, grams(values.fiber))).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun ReviewSummary(bitmap: Bitmap, result: MealResult) {
    val total = result.lines.totals()
    val cloud = result.cloud
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (cloud.isNotEmpty()) {
                        Text(CHAT_GPT, style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(R.string.meal_photo_range, cloud.sumOf { it.low }, cloud.sumOf { it.high }),
                            style = MaterialTheme.typography.titleLarge)
                    } else if (total != null) {
                        Text("≈ " + stringResource(R.string.food_carbs_value, grams(total.carbs)),
                            style = MaterialTheme.typography.headlineSmall, color = StatusPalette.success())
                        Text(stringResource(R.string.meal_catalog_carbs), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (total == null) Text(stringResource(R.string.meal_check_items),
                        style = MaterialTheme.typography.titleMedium, color = StatusPalette.warning())
                }
                MealPreview(bitmap, thumbnail = true)
            }
            if (total != null) {
                HorizontalDivider()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val fields = buildList {
                        if (cloud.isNotEmpty()) add(R.string.food_carbs to total.carbs)
                        add(R.string.journal_food_protein to total.protein)
                        add(R.string.journal_food_fat to total.fat)
                        add(R.string.food_fiber to total.fiber)
                    }
                    fields.forEach { (label, amount) ->
                        Column {
                            Text(stringResource(label), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(stringResource(R.string.unit_carbs_value, grams(amount)),
                                style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                if (cloud.isNotEmpty()) Text(stringResource(R.string.meal_catalog_carbs),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun IngredientRow(line: MealLine, original: EstimatedFood?, expanded: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val choice = line.selected
    val label = line.item.name.ifBlank { stringResource(R.string.journal_type_food) }
    val portion = if (line.item.grams > 0) " · " + stringResource(R.string.unit_carbs_value, line.item.grams.toString()) else ""
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label.replaceFirstChar { it.titlecase() } + portion, style = MaterialTheme.typography.titleMedium)
            if (original != null) Text(stringResource(R.string.meal_photo_range, original.low, original.high),
                style = MaterialTheme.typography.bodyMedium)
            else if (choice != null && line.item.grams > 0) {
                Text(stringResource(R.string.food_carbs_value, grams(choice.per100.portion(line.item.grams).carbs)),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            }
            if (choice == null) Text(stringResource(R.string.journal_food_search), color = StatusPalette.warning())
            else if (expanded) Text(choice.name + " · " + choice.details(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(if (expanded) Symbols.ExpandLessFilled else Symbols.EditFilled, contentDescription = stringResource(R.string.edit))
    }
}

@Composable
private fun MealMatch.details() = source + " · " + stringResource(R.string.food_carbs_value, grams(per100.carbs)) +
    " / " + stringResource(R.string.unit_carbs_value, "100")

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
    choices.filterNot { it == line.selected }.forEach { option ->
        TextButton(onClick = {
            onChange(line.copy(item = MealIngredient(option.name.take(64), "unknown", line.item.grams),
                selected = option, edited = true))
        }, shapes = ButtonDefaults.shapes()) {
            Column(Modifier.fillMaxWidth()) {
                Text(option.name)
                Text(option.details(),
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
    MealScreen(R.string.meal_review_heading, ::close) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState().scrollsUnderTopBar()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ReviewSummary(bitmap, result)
            Text(stringResource(R.string.meal_ingredients), style = MaterialTheme.typography.titleMedium)
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column {
                    result.lines.forEachIndexed { index, line ->
                        key(index) {
                            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                            IngredientRow(line, result.cloud.getOrNull(index), expanded == index, !busy) {
                                expanded = if (expanded == index) -1 else index
                            }
                            if (expanded == index && !busy) {
                                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    IngredientEditor(line) { replacement ->
                                        val rows = result.lines.toMutableList()
                                        if (replacement == null) { rows.removeAt(index); expanded = -1 }
                                        else rows[index] = replacement
                                        update(result.revised(rows))
                                    }
                                }
                            }
                        }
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
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.meal_photo_warning), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = total, onValueChange = { total = it }, singleLine = true,
                        label = { Text(stringResource(R.string.meal_photo_total)) }, modifier = Modifier.weight(1f),
                        isError = total.isNotEmpty() && confirmed == null, enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    Button(enabled = confirmed != null && !busy, onClick = { confirmed?.let(confirm) },
                        shapes = ButtonDefaults.shapes(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(stringResource(R.string.confirm))
                    }
                }
            }
        }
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
