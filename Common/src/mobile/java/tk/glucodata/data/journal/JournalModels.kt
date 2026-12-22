package tk.glucodata.data.journal

import tk.glucodata.data.food.FoodAmount
import tk.glucodata.data.food.FoodItem
import tk.glucodata.data.food.FoodPortion
import tk.glucodata.data.food.FoodSource

import kotlin.math.pow
import kotlin.math.roundToInt

enum class JournalEntryType(val storageValue: String) {
    INSULIN("insulin"),
    CARBS("carbs"),
    FINGERSTICK("fingerstick"),
    ACTIVITY("activity"),
    BLOOD_PRESSURE("blood_pressure"),
    NOTE("note"),

    /**
     * A temporary basal imported from AAPS. Not user-addable and not a journal row in the
     * UI sense: it exists so the graph can hang an "icicle" bar for the segment.
     * [JournalEntry.amount] holds the delivered rate in U/h, [JournalEntry.durationMinutes]
     * the segment length.
     */
    TEMP_BASAL("temp_basal");

    companion object {
        /** The types a person adds and orders in the quick-add menus. */
        val journalRowTypes: List<JournalEntryType> =
            entries.filterNot { it == TEMP_BASAL || it == BLOOD_PRESSURE }

        /** The types shown and filterable as journal rows (including imported blood pressure). */
        val displayRowTypes: List<JournalEntryType> = entries.filterNot { it == TEMP_BASAL }

        fun fromStorage(value: String?): JournalEntryType {
            return entries.firstOrNull { it.storageValue == value } ?: NOTE
        }
    }
}

/** The journal rows proper: everything but the AAPS temp basal chart segments. */
fun List<JournalEntry>.withoutTempBasal(): List<JournalEntry> =
    filterNot { it.type == JournalEntryType.TEMP_BASAL }

enum class JournalIntensity(val storageValue: String) {
    LIGHT("light"),
    MODERATE("moderate"),
    INTENSE("intense");

    companion object {
        fun fromStorage(value: String?): JournalIntensity? {
            return entries.firstOrNull { it.storageValue == value }
        }
    }
}

enum class JournalEntrySource(val storageValue: String) {
    MANUAL("manual"),
    HEALTH_CONNECT("health_connect"),
    METER("meter"),
    PEN("pen"),
    AAPS("aaps"),
    NIGHTSCOUT("nightscout"),
    API("api"),
    CLONE("clone"),
    CLONE_LOCAL_ICE("clone_local_ice"),
    CLONE_TURN("clone_turn"),
    /** FreeStyle Libre 2 handheld reader over USB. */
    READER("libre_reader");

    companion object {
        fun fromStorage(value: String?): JournalEntrySource {
            return entries.firstOrNull { it.storageValue == value } ?: MANUAL
        }
    }
}

data class JournalEntry(
    val id: Long,
    val timestamp: Long,
    val sensorSerial: String?,
    val type: JournalEntryType,
    val title: String,
    val note: String?,
    val amount: Float?,
    val glucoseValueMgDl: Float?,
    val durationMinutes: Int?,
    val intensity: JournalIntensity?,
    val insulinPresetId: Long?,
    val foodId: Long?,
    val proteinGrams: Float?,
    val fatGrams: Float?,
    val source: JournalEntrySource,
    val sourceRecordId: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val insulinCurveJsonSnapshot: String? = null,
    val insulinCurveProfileId: String? = null,
    val insulinCurveModelVersion: Int? = null,
    val insulinCurveEvidence: JournalCurveEvidence? = null,
    val insulinBodyWeightKg: Float? = null,
    val insulinCurveWasApproximated: Boolean = false,
    /** Where the content originated before it arrived through [source]. */
    val originSource: JournalEntrySource? = null,
    val systolicMmHg: Int? = null,
    val diastolicMmHg: Int? = null,
    val pulseBpm: Int? = null,
)

data class JournalEntryInput(
    val id: Long? = null,
    val timestamp: Long,
    val sensorSerial: String? = null,
    val type: JournalEntryType,
    val title: String,
    val note: String? = null,
    val amount: Float? = null,
    val glucoseValueMgDl: Float? = null,
    val durationMinutes: Int? = null,
    val intensity: JournalIntensity? = null,
    val insulinPresetId: Long? = null,
    val foodId: Long? = null,
    val proteinGrams: Float? = null,
    val fatGrams: Float? = null,
    val source: JournalEntrySource = JournalEntrySource.MANUAL,
    val sourceRecordId: String? = null,
    val recoveryId: String? = null,
    val nsRemoteId: String? = null,
    /** Authoritative source supplied by an importer, distinct from its transport. */
    val originSource: JournalEntrySource? = null,
    /** The foods a new carbs entry was built from. Not stored with it; the library keeps them. */
    val foodUses: List<JournalFoodUse> = emptyList(),
    /** All meal items, including snapshots/unfinished items excluded from usage recording. */
    val foodItemCount: Int = foodUses.size,
    val systolicMmHg: Int? = null,
    val diastolicMmHg: Int? = null,
    val pulseBpm: Int? = null,
)

/**
 * A food in the person's library.
 *
 * [carbsGrams], [proteinGrams] and [fatGrams] are for [referenceGrams] of it. When that is
 * null the food is an old-style preset: one serving of unrecorded weight, counted in servings.
 */
data class JournalFood(
    val id: Long,
    val displayName: String,
    val carbsGrams: Float,
    val proteinGrams: Float?,
    val fatGrams: Float?,
    val absorptionMinutes: Int,
    val accentColor: Int,
    val isBuiltIn: Boolean,
    val isArchived: Boolean,
    val sortOrder: Int,
    val referenceGrams: Float? = null,
    val portions: List<FoodPortion> = emptyList(),
    val fiberGrams: Float? = null,
    val kcal: Float? = null,
    val brand: String? = null,
    val barcode: String? = null,
    /** The key this food had on the shelf it was taken from. */
    val sourceKey: String? = null,
    val isLiquid: Boolean = false,
    /** Saved on purpose; false for a food only remembered because it was eaten. */
    val kept: Boolean = true,
    val useCount: Int = 0,
    val lastUsedAt: Long = 0L,
    val lastAmount: FoodAmount? = null,
    /** Whether the person set [absorptionMinutes], or it is the estimate made on saving. */
    val hasOwnAbsorption: Boolean = true
) {
    fun toFoodItem(): FoodItem = FoodItem(
        key = LIBRARY_KEY_PREFIX + id,
        source = FoodSource.LIBRARY,
        name = displayName,
        brand = brand,
        referenceGrams = referenceGrams,
        carbs = carbsGrams,
        protein = proteinGrams,
        fat = fatGrams,
        fiber = fiberGrams,
        kcal = kcal,
        portions = portions,
        isLiquid = isLiquid,
        absorptionMinutes = absorptionMinutes.takeIf { hasOwnAbsorption },
        libraryId = id,
        barcode = barcode,
        lastAmount = lastAmount
    )

    companion object {
        const val LIBRARY_KEY_PREFIX = "lib:"
    }
}

data class JournalFoodInput(
    val id: Long? = null,
    val displayName: String,
    val carbsGrams: Float,
    val proteinGrams: Float? = null,
    val fatGrams: Float? = null,
    val absorptionMinutes: Int,
    val accentColor: Int,
    val isBuiltIn: Boolean = false,
    val isArchived: Boolean = false,
    val sortOrder: Int = 0,
    val referenceGrams: Float? = null,
    val portions: List<FoodPortion> = emptyList(),
    val fiberGrams: Float? = null,
    val kcal: Float? = null,
    val brand: String? = null,
    val barcode: String? = null,
    val sourceKey: String? = null,
    val isLiquid: Boolean = false,
    val kept: Boolean = true,
    val hasOwnAbsorption: Boolean = true
)

/** A food that went into a meal, and how much of it: what the library learns from a save. */
data class JournalFoodUse(
    val food: FoodItem,
    val amount: FoodAmount
)

/**
 * The shared curve shape (plan §4 category W, D1). The watch computes against
 * the same `(minute, activity)` points, so the type is the shared one and this
 * name is a spelling of it -- which keeps every existing construction and
 * signature in the phone's journal code compiling unchanged.
 */
typealias JournalCurvePoint = IobCurvePoint

data class JournalInsulinPreset(
    val id: Long,
    val displayName: String,
    val onsetMinutes: Int,
    val durationMinutes: Int,
    val accentColor: Int,
    val curveJson: String,
    val isBuiltIn: Boolean,
    val isArchived: Boolean,
    val countsTowardIob: Boolean,
    val sortOrder: Int,
    val useForCalculation: Boolean = true,
    val curveProfileId: String? = null,
    val curveModelVersion: Int = 0,
    val curveEvidence: JournalCurveEvidence = JournalCurveEvidence.UNVERIFIED,
    val scientificName: String? = null
) {
    val curvePoints: List<JournalCurvePoint> = resolveJournalCurve(
        curveJson,
        onsetMinutes,
        durationMinutes,
        forceZeroEndpoints = curveEvidence.requiresZeroEndpoints
    )

    fun activeStartAt(timestamp: Long): Long {
        return timestamp + (onsetMinutes.coerceAtLeast(0) * 60_000L)
    }

    fun activeEndAt(timestamp: Long): Long {
        val endMinute = curvePoints.lastOrNull()?.minute ?: durationMinutes
        return timestamp + (endMinute.coerceAtLeast(onsetMinutes) * 60_000L)
    }

    fun activityFractionAt(doseTimestamp: Long, atMillis: Long): Float {
        val elapsedMinutes = ((atMillis - doseTimestamp) / 60_000f).coerceAtLeast(0f)
        return interpolateJournalCurve(curvePoints, elapsedMinutes)
    }

    fun resolveCurveForDose(amountUnits: Float, bodyWeightKg: Float?): JournalResolvedCurve {
        val profile = curveProfileId?.let(JournalBuiltInCurveProfile::fromStorage)
        if (profile == null || curveEvidence != JournalCurveEvidence.SOURCE_SINGLE_DOSE) {
            return JournalResolvedCurve(
                points = curvePoints,
                profileId = curveProfileId,
                modelVersion = curveModelVersion,
                evidence = curveEvidence,
                usedBodyWeightKg = null,
                approximated = curveEvidence != JournalCurveEvidence.SOURCE_SINGLE_DOSE
            )
        }
        return JournalInsulinCurveCatalogue.resolve(profile, amountUnits, bodyWeightKg)
    }
}

data class JournalInsulinPresetInput(
    val id: Long? = null,
    val displayName: String,
    val onsetMinutes: Int,
    val durationMinutes: Int,
    val accentColor: Int,
    val curveJson: String = "",
    val isBuiltIn: Boolean = false,
    val isArchived: Boolean = false,
    val countsTowardIob: Boolean = true,
    val sortOrder: Int = 0,
    val useForCalculation: Boolean = true,
    val curveProfileId: String? = null,
    val curveModelVersion: Int = 0,
    val curveEvidence: JournalCurveEvidence = JournalCurveEvidence.UNVERIFIED
)

/** Display-only values from the logged meal, not from its current food-library recipe. */
data class JournalMealMacros(val proteinGrams: Float = 0f, val fatGrams: Float = 0f) {
    operator fun plus(other: JournalMealMacros) =
        JournalMealMacros(proteinGrams + other.proteinGrams, fatGrams + other.fatGrams)

    companion object {
        fun from(protein: Float?, fat: Float?): JournalMealMacros? {
            fun positive(value: Float?) = value?.takeIf { it.isFinite() && it > 0f } ?: 0f
            val p = positive(protein)
            val f = positive(fat)
            return if (p > 0f || f > 0f) JournalMealMacros(p, f) else null
        }
    }
}

data class JournalChartMarker(
    val entryId: Long,
    val timestamp: Long,
    val type: JournalEntryType,
    val title: String,
    val accentColor: Int,
    val badgeText: String,
    val detailText: String,
    val amount: Float? = null,
    val chartGlucoseValue: Float? = null,
    val chartYFraction: Float? = null,
    val durationMinutes: Int? = null,
    val curvePoints: List<JournalCurvePoint> = emptyList(),
    /** What [curvePoints] were measured as; a steady-state curve isn't one injection's action. */
    val curveEvidence: JournalCurveEvidence? = null,
    val activeStartMillis: Long? = null,
    val activeEndMillis: Long? = null,
    val mealMacros: JournalMealMacros? = null,
    val loggedActivityIntensity: JournalIntensity? = null,
)

data class JournalActiveInsulinSummary(
    val activeEntryCount: Int,
    val totalUnits: Float,
    val weightedActivityPercent: Int,
    val activeUntil: Long?,
    val iobUnits: Float = 0f,
    val eiobUnits: Float = 0f
)

enum class JournalBuiltInCurveProfile {
    RAPID_GENERIC,
    LONG_BASAL_GENERIC,
    HUMAN_REGULAR,
    ASPART,
    LISPRO,
    GLULISINE,
    FIASP,
    URLI,
    AFREZZA,
    NPH,
    ULTRA_LONG_BASAL,
    GLARGINE_U100,
    GLARGINE_U300,
    DETEMIR,
    DEGLUDEC,
    ICODEC,
    HUMAN_REGULAR_U500,
    RYZODEG_70_30,
    ASPART_MIX_70_30,
    LISPRO_MIX_50_50,
    LISPRO_MIX_75_25,
    HUMAN_MIX_70_30;

    val storageValue: String get() = name.lowercase()

    companion object {
        fun fromStorage(value: String?): JournalBuiltInCurveProfile? {
            return entries.firstOrNull { it.storageValue == value || it.name == value }
        }
    }
}

enum class JournalCurveEvidence(val storageValue: String) {
    SOURCE_SINGLE_DOSE("source_single_dose"),
    SOURCE_STEADY_STATE("source_steady_state"),
    SOURCE_REFERENCE("source_reference"),
    UNVERIFIED("unverified");

    val isSourceBacked: Boolean get() = this != UNVERIFIED
    val supportsPerDoseCalculation: Boolean
        get() = this == SOURCE_SINGLE_DOSE || this == UNVERIFIED
    val requiresZeroEndpoints: Boolean
        get() = this == SOURCE_SINGLE_DOSE || this == UNVERIFIED

    companion object {
        fun fromStorage(value: String?): JournalCurveEvidence {
            return entries.firstOrNull { it.storageValue == value } ?: UNVERIFIED
        }
    }
}

data class JournalResolvedCurve(
    val points: List<JournalCurvePoint>,
    val profileId: String?,
    val modelVersion: Int,
    val evidence: JournalCurveEvidence,
    val usedBodyWeightKg: Float?,
    val approximated: Boolean
)

fun serializeJournalCurve(
    points: List<JournalCurvePoint>,
    forceZeroEndpoints: Boolean = true
): String {
    return normalizeJournalCurvePoints(points, forceZeroEndpoints = forceZeroEndpoints).joinToString(";") { point ->
        "${point.minute}:${formatJournalCurveValue(point.activity)}"
    }
}

/**
 * Parsed curves by their serialized form.
 *
 * Every insulin entry carries a curve snapshot, and the IOB summary, the chart
 * markers and the prediction each parse every entry's snapshot again on every
 * tick and every journal emission. There are only as many distinct snapshots
 * as there are (preset, dose) shapes, so parsing each once is enough; the
 * bound is there so an unbounded stream of imported curves cannot pin memory.
 */
private const val PARSED_CURVE_CACHE_CAPACITY = 512
private val parsedCurveCache = object : LinkedHashMap<String, List<JournalCurvePoint>>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<JournalCurvePoint>>?): Boolean =
        size > PARSED_CURVE_CACHE_CAPACITY
}

fun parseJournalCurve(serialized: String?): List<JournalCurvePoint> {
    if (serialized.isNullOrBlank()) return emptyList()
    synchronized(parsedCurveCache) { parsedCurveCache[serialized] }?.let { return it }
    val parsed = serialized.split(';').mapNotNull { token ->
        val minutePart = token.substringBefore(':', "").trim()
        val activityPart = token.substringAfter(':', "").trim()
        val minute = minutePart.toIntOrNull() ?: return@mapNotNull null
        val activity = activityPart.toFloatOrNull() ?: return@mapNotNull null
        JournalCurvePoint(
            minute = minute.coerceAtLeast(0),
            activity = activity.coerceIn(0f, 1f)
        )
    }
    synchronized(parsedCurveCache) { parsedCurveCache[serialized] = parsed }
    return parsed
}

fun normalizeJournalCurvePoints(
    points: List<JournalCurvePoint>,
    fallbackDurationMinutes: Int = points.maxOfOrNull { it.minute } ?: 0,
    forceZeroEndpoints: Boolean = true
): List<JournalCurvePoint> {
    val cleaned = points
        .map {
            JournalCurvePoint(
                minute = it.minute.coerceAtLeast(0),
                activity = it.activity.coerceIn(0f, 1f)
            )
        }
        .sortedBy { it.minute }
        .distinctBy { it.minute }
        .toMutableList()

    if (cleaned.isEmpty()) {
        val safeDuration = fallbackDurationMinutes.coerceAtLeast(240)
        return listOf(
            JournalCurvePoint(0, 0f),
            JournalCurvePoint((safeDuration * 0.2f).roundToInt(), 0.2f),
            JournalCurvePoint((safeDuration * 0.35f).roundToInt(), 1f),
            JournalCurvePoint((safeDuration * 0.7f).roundToInt(), 0.35f),
            JournalCurvePoint(safeDuration, 0f)
        )
    }

    if (cleaned.first().minute != 0) {
        cleaned.add(0, JournalCurvePoint(0, 0f))
    } else if (forceZeroEndpoints) {
        cleaned[0] = cleaned.first().copy(activity = 0f)
    }

    val lastMinute = cleaned.last().minute.coerceAtLeast(fallbackDurationMinutes)
    if (forceZeroEndpoints && cleaned.last().activity > 0f) {
        cleaned.add(JournalCurvePoint(lastMinute.coerceAtLeast(cleaned.last().minute), 0f))
    } else if (cleaned.last().minute < lastMinute) {
        cleaned.add(JournalCurvePoint(lastMinute, 0f))
    }

    return cleaned
}

fun defaultJournalCurve(onsetMinutes: Int, durationMinutes: Int): List<JournalCurvePoint> {
    val safeOnset = onsetMinutes.coerceAtLeast(0)
    val safeDuration = durationMinutes.coerceAtLeast((safeOnset + 30).coerceAtLeast(180))
    val peakMinute = (safeOnset + ((safeDuration - safeOnset) * 0.24f)).roundToInt().coerceAtLeast(safeOnset + 15)
    val settleMinute = (safeOnset + ((safeDuration - safeOnset) * 0.72f)).roundToInt().coerceAtMost(safeDuration - 15)
    return normalizeJournalCurvePoints(
        listOf(
            JournalCurvePoint(0, 0f),
            JournalCurvePoint(safeOnset, 0.2f),
            JournalCurvePoint(peakMinute, 1f),
            JournalCurvePoint(settleMinute, 0.38f),
            JournalCurvePoint(safeDuration, 0f)
        ),
        fallbackDurationMinutes = safeDuration
    )
}

fun resolveJournalCurve(
    curveJson: String?,
    onsetMinutes: Int,
    durationMinutes: Int,
    forceZeroEndpoints: Boolean = true
): List<JournalCurvePoint> {
    val parsed = parseJournalCurve(curveJson)
    return if (parsed.isNotEmpty()) {
        normalizeJournalCurvePoints(
            parsed,
            fallbackDurationMinutes = durationMinutes,
            forceZeroEndpoints = forceZeroEndpoints
        )
    } else {
        defaultJournalCurve(onsetMinutes, durationMinutes)
    }
}

internal fun interpolateJournalCurve(points: List<JournalCurvePoint>, minute: Float): Float =
    JournalIobMath.interpolate(points, minute)

private fun formatJournalCurveValue(value: Float): String {
    return ((value.coerceIn(0f, 1f) * 100f).roundToInt() / 100f).toString()
}

fun builtInJournalCurve(profile: JournalBuiltInCurveProfile): List<JournalCurvePoint> {
    return JournalInsulinCurveCatalogue.referenceCurve(profile)
}

internal fun legacyGeneratedJournalCurve(profile: JournalBuiltInCurveProfile): List<JournalCurvePoint> {
    return when (profile) {
        JournalBuiltInCurveProfile.RAPID_GENERIC -> buildPolynomialCurve(
            spanMinutes = 360,
            peakMinutes = 40,
            coefficients = doubleArrayOf(0.0, 34.05, -185.9, 439.8, -536.6, 327.1, -78.44)
        )
        JournalBuiltInCurveProfile.LONG_BASAL_GENERIC -> buildTimingCurve(
            durationMinutes = 1440,
            onsetMinutes = 90,
            peakMinutes = 600,
            shoulderFraction = 0.7f,
            lateTailFraction = 0.42f
        )
        JournalBuiltInCurveProfile.HUMAN_REGULAR -> buildPolynomialCurve(
            spanMinutes = 510,
            peakMinutes = 140,
            coefficients = doubleArrayOf(0.0, 11.7, 2.329, -124.5, 256.1, -206.4, 60.84)
        )
        JournalBuiltInCurveProfile.ASPART -> buildPolynomialCurve(
            spanMinutes = 360,
            peakMinutes = 40,
            coefficients = doubleArrayOf(0.0, 34.05, -185.9, 439.8, -536.6, 327.1, -78.44)
        )
        JournalBuiltInCurveProfile.LISPRO -> buildPolynomialCurve(
            spanMinutes = 330,
            peakMinutes = 60,
            coefficients = doubleArrayOf(0.0, 31.6, -144.7, 259.5, -211.3, 64.93, 0.0)
        )
        JournalBuiltInCurveProfile.GLULISINE -> buildPolynomialCurve(
            spanMinutes = 480,
            peakMinutes = 65,
            coefficients = doubleArrayOf(0.0, 51.75, -325.2, 831.0, -1053.0, 655.7, -159.9)
        )
        JournalBuiltInCurveProfile.FIASP -> buildPolynomialCurve(
            spanMinutes = 360,
            peakMinutes = 55,
            coefficients = doubleArrayOf(0.0, 41.25, -235.5, 561.2, -675.6, 403.4, -94.76)
        )
        JournalBuiltInCurveProfile.URLI -> buildTimingCurve(
            durationMinutes = 370,
            onsetMinutes = 15,
            peakMinutes = 95,
            shoulderFraction = 0.82f,
            lateTailFraction = 0.28f
        )
        JournalBuiltInCurveProfile.AFREZZA -> buildTimingCurve(
            durationMinutes = 210,
            onsetMinutes = 12,
            peakMinutes = 45,
            shoulderFraction = 0.52f,
            lateTailFraction = 0.14f
        )
        JournalBuiltInCurveProfile.NPH -> buildTimingCurve(
            durationMinutes = 720,
            onsetMinutes = 90,
            peakMinutes = 360,
            shoulderFraction = 0.76f,
            lateTailFraction = 0.36f
        )
        JournalBuiltInCurveProfile.ULTRA_LONG_BASAL -> buildTimingCurve(
            durationMinutes = 2160,
            onsetMinutes = 180,
            peakMinutes = 960,
            shoulderFraction = 0.66f,
            lateTailFraction = 0.3f
        )
        else -> error("No legacy generated curve for ${profile.name}")
    }
}

private fun buildPolynomialCurve(
    spanMinutes: Int,
    peakMinutes: Int,
    coefficients: DoubleArray
): List<JournalCurvePoint> {
    val anchors = buildAnchorMinutes(spanMinutes, peakMinutes)
    val sampledMax = (0..spanMinutes step 5).maxOfOrNull { minute ->
        evaluateNormalizedPolynomial(coefficients, minute.toFloat() / spanMinutes.toFloat())
    }?.coerceAtLeast(0.001f) ?: 1f

    return normalizeJournalCurvePoints(
        anchors.map { minute ->
            val activity = if (minute == 0 || minute == spanMinutes) {
                0f
            } else {
                (evaluateNormalizedPolynomial(coefficients, minute.toFloat() / spanMinutes.toFloat()) / sampledMax)
                    .coerceIn(0f, 1f)
            }
            JournalCurvePoint(minute = minute, activity = activity)
        },
        fallbackDurationMinutes = spanMinutes
    )
}

private fun buildTimingCurve(
    durationMinutes: Int,
    onsetMinutes: Int,
    peakMinutes: Int,
    shoulderFraction: Float,
    lateTailFraction: Float
): List<JournalCurvePoint> {
    val safeDuration = durationMinutes.coerceAtLeast((peakMinutes + 30).coerceAtLeast(120))
    val riseMinute = (onsetMinutes + ((peakMinutes - onsetMinutes) * 0.45f)).roundToInt()
        .coerceIn(onsetMinutes, peakMinutes)
    val shoulderMinute = (peakMinutes + ((safeDuration - peakMinutes) * 0.28f)).roundToInt()
        .coerceIn(peakMinutes, safeDuration)
    val tailMinute = (peakMinutes + ((safeDuration - peakMinutes) * 0.68f)).roundToInt()
        .coerceIn(shoulderMinute, safeDuration)

    return normalizeJournalCurvePoints(
        listOf(
            JournalCurvePoint(0, 0f),
            JournalCurvePoint(onsetMinutes.coerceAtLeast(0), 0.16f),
            JournalCurvePoint(riseMinute, 0.62f),
            JournalCurvePoint(peakMinutes.coerceAtLeast(onsetMinutes + 1), 1f),
            JournalCurvePoint(shoulderMinute, shoulderFraction.coerceIn(0.2f, 0.95f)),
            JournalCurvePoint(tailMinute, lateTailFraction.coerceIn(0.05f, 0.6f)),
            JournalCurvePoint(safeDuration, 0f)
        ),
        fallbackDurationMinutes = safeDuration
    )
}

private fun buildAnchorMinutes(
    spanMinutes: Int,
    peakMinutes: Int
): List<Int> {
    val tailSpan = (spanMinutes - peakMinutes).coerceAtLeast(1)
    return listOf(
        0,
        (peakMinutes * 0.35f).roundToInt(),
        (peakMinutes * 0.7f).roundToInt(),
        peakMinutes,
        (peakMinutes + (tailSpan * 0.18f)).roundToInt(),
        (peakMinutes + (tailSpan * 0.42f)).roundToInt(),
        (peakMinutes + (tailSpan * 0.7f)).roundToInt(),
        spanMinutes
    ).map { it.coerceIn(0, spanMinutes) }
        .distinct()
        .sorted()
}

private fun evaluateNormalizedPolynomial(coefficients: DoubleArray, t: Float): Float {
    val normalizedTime = t.coerceIn(0f, 1f).toDouble()
    var total = 0.0
    coefficients.forEachIndexed { power, coefficient ->
        total += coefficient * normalizedTime.pow(power)
    }
    return total.coerceAtLeast(0.0).toFloat()
}
