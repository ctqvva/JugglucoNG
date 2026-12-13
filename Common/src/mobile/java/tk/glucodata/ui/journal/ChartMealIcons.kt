package tk.glucodata.ui.journal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import tk.glucodata.ui.symbols.Symbols

/** One filled, rounded food silhouette in the existing chart icon slot. */
internal fun chartMealIcon(shape: JournalMealShape?): ImageVector = when (shape) {
    JournalMealShape.FAST -> quickCutlery
    JournalMealShape.SLOW -> forkAndSpoon
    JournalMealShape.EXTENDED -> coveredDish
    JournalMealShape.MIXED, null -> Symbols.RestaurantFilled
}

// Rounded fork and knife matching the weight and footprint of RestaurantFilled.
private const val fork = "M7 3a1 1 0 0 1 1 1v5h1V4a1 1 0 0 1 2 0v5a4 4 0 0 1-3 3.9V20a1 1 0 0 1-2 0v-7.1A4 4 0 0 1 3 9V4a1 1 0 0 1 2 0v5h1V4a1 1 0 0 1 1-1Z"
private const val knife = "M17 3.7q1.5-1 1.5.7V20a1 1 0 0 1-2 0v-6h-2a1 1 0 0 1-1-1V8.6q0-3.1 3.5-4.9Z"
private const val spoon = "M17.5 3c2.1 0 3.7 2.2 3.7 5 0 2.3-1.1 4.1-2.7 4.7V20a1 1 0 1 1-2 0v-7.3c-1.6-.6-2.7-2.4-2.7-4.7 0-2.8 1.6-5 3.7-5Z"

private val quickCutlery by lazy {
    mealVector("QuickCutlery", fork + knife, tilt = 25f)
}
private val forkAndSpoon by lazy {
    mealVector("ForkAndSpoon", fork + spoon)
}
private val coveredDish by lazy {
    mealVector("CoveredDish",
        "M12 5a1.4 1.4 0 0 1 .8 2.5c4.2.4 7.3 3.4 7.8 7.5H3.4c.5-4.1 3.6-7.1 7.8-7.5A1.4 1.4 0 0 1 12 5Z" +
            "M3 17h18a1 1 0 0 1 0 2H3a1 1 0 0 1 0-2Z")
}

private fun mealVector(name: String, data: String, tilt: Float = 0f): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addGroup(rotate = tilt, pivotX = 12f, pivotY = 12f)
        .addPath(addPathNodes(data), fill = SolidColor(Color.Black))
        .clearGroup()
        .build()
