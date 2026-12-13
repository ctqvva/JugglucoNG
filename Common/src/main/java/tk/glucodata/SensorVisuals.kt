package tk.glucodata

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs

/**
 * Shared deterministic visual treatment for sensors.
 *
 * Keep this non-Compose so display surfaces outside the mobile Compose UI can
 * reuse the exact same color assignment.
 */
object SensorVisuals {
    /**
     * Blend fraction of the identity color mixed into the surface text color
     * for the dominant (primary) sensor's values on multi-sensor surfaces.
     */
    const val PRIMARY_TEXT_BLEND = 0.30f

    /**
     * Blend fraction for peer sensor values. Stronger than the primary so
     * peers are identifiable, still far from the raw palette color.
     */
    const val PEER_TEXT_BLEND = 0.45f
    const val UNAVAILABLE_AGE_ALPHA = 0.76f

    /**
     * Blend fraction of the identity colour mixed into the theme grey of a
     * sensor's secondary lanes (the other signal, the source behind a
     * calibration). Enough to say whose lane it is, not enough for the lane
     * to compete with the main line — the same on the dashboard and in the
     * notification.
     */
    const val LANE_IDENTITY_TINT = 0.28f

    private const val PREFS_NAME = tk.glucodata.settings.SettingsRegistry.FILE
    private const val KEY_COLOR_OVERRIDES = tk.glucodata.settings.KEY_SENSOR_COLORS

    @Volatile
    private var cachedOverrides: Map<String, Int>? = null
    private val _colorRevision = MutableStateFlow(0L)
    val colorRevision = _colorRevision.asStateFlow()

    private val palette = intArrayOf(
        0xFF6750A4.toInt(), // Primary purple
        0xFF00796B.toInt(), // Teal
        0xFF5C6BC0.toInt(), // Indigo
        0xFFD81B60.toInt(), // Pink
        0xFF1E88E5.toInt(), // Blue
        0xFF43A047.toInt(), // Green
        0xFFF4511E.toInt(), // Deep orange
        0xFF8E24AA.toInt(), // Purple
    )

    @JvmStatic
    fun colorArgb(sensorId: String?): Int =
        colorOverrideArgb(sensorId) ?: palette[colorIndex(sensorId)]

    @JvmStatic
    fun colorArgbAt(index: Int): Int = palette[wrappedPaletteIndex(index)]

    @JvmStatic
    fun colorIndex(sensorId: String?): Int {
        val normalized = sensorId?.trim().orEmpty()
        if (normalized.isEmpty()) return 0
        val hash = normalized.hashCode()
        return (if (hash == Int.MIN_VALUE) 0 else abs(hash)) % palette.size
    }

    @JvmStatic
    fun distinctColorArgbs(sensorIds: List<String?>): List<Int> {
        if (sensorIds.size <= 1) return sensorIds.map(::colorArgb)

        val used = BooleanArray(palette.size)
        // A colour the user picked is not a palette slot, so it neither consumes one
        // nor competes with the sensors still being assigned automatically.
        val picked = sensorIds.map(::colorOverrideArgb)
        // Assigned in a fixed order, not the order given. When two sensors hash to
        // the same slot the first keeps it and the second is bumped — and the
        // caller's order is selection order, so swapping main and secondary
        // flipped which sensor was "first" and the two traded colours on the
        // spot. Sorting by id before assigning makes the outcome a property of
        // the set of sensors, not of which one the user is looking at.
        val assigned = IntArray(sensorIds.size)
        val order = sensorIds.indices.sortedBy { sensorIds[it]?.trim().orEmpty() }
        for (position in order) {
            val override = picked[position]
            if (override != null) {
                assigned[position] = override
                continue
            }
            val baseIndex = colorIndex(sensorIds[position])
            val assignedIndex = if (!used[baseIndex]) baseIndex else nextUnusedPaletteIndex(baseIndex, used)
            used[assignedIndex] = true
            assigned[position] = colorArgbAt(assignedIndex)
        }
        return assigned.toList()
    }

    /**
     * Colour the user picked for this sensor, or null when it is still hash-assigned.
     * Cached because the chart drawers call into here per frame.
     */
    @JvmStatic
    fun colorOverrideArgb(sensorId: String?): Int? {
        val normalized = normalizedSensorId(sensorId) ?: return null
        val stored = overrides()
        if (stored.isEmpty()) return null
        return stored.entries
            .firstOrNull { (id, _) -> SensorIdentity.matches(id, normalized) }
            ?.value
    }

    /** Pins [sensorId] to [colorArgb], or clears the pin when it is null. */
    @JvmStatic
    fun setColorOverride(sensorId: String?, colorArgb: Int?) {
        val normalized = normalizedSensorId(sensorId) ?: return
        val updated = overrides()
            .filterKeys { !SensorIdentity.matches(it, normalized) }
            .toMutableMap()
        if (colorArgb != null) {
            updated[normalized] = colorArgb or (0xFF shl 24)
        }
        runCatching {
            prefs().edit()
                .putString(
                    KEY_COLOR_OVERRIDES,
                    updated.entries.joinToString("\n") { (id, argb) -> "$id|${argb.toLong() and 0xFFFFFFFFL}" },
                )
                .apply()
        }
        cachedOverrides = updated
        _colorRevision.update { it + 1 }
        // The watch paints peer traces in these colours too.
        if (!Applic.isWearable) runCatching { WearPrefsSync.push() }
    }

    /** The stored overrides were written by something else (the phone's mirror). */
    @JvmStatic
    fun invalidateOverrides() {
        cachedOverrides = null
        _colorRevision.update { it + 1 }
    }

    private fun normalizedSensorId(sensorId: String?): String? =
        SensorIdentity.resolveAppSensorId(sensorId)?.trim()?.takeIf { it.isNotEmpty() }
            ?: sensorId?.trim()?.takeIf { it.isNotEmpty() }

    private fun prefs() =
        Applic.app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun overrides(): Map<String, Int> {
        cachedOverrides?.let { return it }
        val loaded = runCatching {
            prefs().getString(KEY_COLOR_OVERRIDES, "").orEmpty()
                .lineSequence()
                .mapNotNull { line ->
                    val separator = line.lastIndexOf('|')
                    if (separator <= 0) return@mapNotNull null
                    val id = line.substring(0, separator)
                    val argb = line.substring(separator + 1).toLongOrNull()?.toInt()
                        ?: return@mapNotNull null
                    // A fully transparent entry can only be corrupt data; ignore it rather
                    // than painting a sensor with an invisible colour.
                    if ((argb ushr 24) == 0) return@mapNotNull null
                    id to argb
                }
                .toMap()
        }.getOrDefault(emptyMap())
        cachedOverrides = loaded
        return loaded
    }

    @JvmStatic
    fun distinctColorArgbMap(sensorIds: List<String?>): Map<String, Int> {
        val normalized = SensorIdentity.distinctLogicalSensorIds(sensorIds)
        val colors = distinctColorArgbs(normalized)
        return normalized.zip(colors).toMap()
    }

    @JvmStatic
    fun colorArgbForSelected(sensorId: String?, selectedSensorIds: List<String?>): Int {
        val normalized = SensorIdentity.resolveAppSensorId(sensorId)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: sensorId?.trim()?.takeIf { it.isNotEmpty() }
            ?: return colorArgb(sensorId)
        val selectedColors = distinctColorArgbMap(selectedSensorIds)
        return selectedColors.entries.firstOrNull { (selected, _) ->
            SensorIdentity.matches(selected, normalized)
        }?.value ?: colorArgb(normalized)
    }

    /** Keep single-sensor and unknown readings neutral. Reuse the selected palette,
     * including collision handling, so the value follows its sensor after a swap. */
    @JvmStatic
    fun primaryValueColor(base: Int, sensorId: String?, selectedSensorIds: List<String?>): Int {
        if (sensorId.isNullOrBlank() || selectedSensorIds.size < 2) return base
        val colors = distinctColorArgbMap(selectedSensorIds)
        if (colors.size < 2) return base
        val identityColor = colors.entries.firstOrNull { SensorIdentity.matches(it.key, sensorId) }?.value
            ?: return base
        return blendArgb(base, identityColor, PRIMARY_TEXT_BLEND)
    }

    /**
     * Subtle identity tint for a peer sensor's value text: the base text color
     * (e.g. white on dark notification background) nudged toward the sensor's
     * identity color. Alpha of [baseTextColorArgb] is preserved.
     */
    @JvmStatic
    fun subtlePeerTextColor(baseTextColorArgb: Int, sensorId: String?): Int =
        blendArgb(baseTextColorArgb, colorArgb(sensorId), PEER_TEXT_BLEND)

    /**
     * Reduces a color's saturation by blending it toward its own luminance grey.
     * Theme-independent (no fixed target color) so it works on any background —
     * used to tone down peer (secondary sensor) traces consistently.
     */
    @JvmStatic
    fun desaturate(color: Int, fraction: Float): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        val lum = (0.299f * r + 0.587f * g + 0.114f * b).toInt().coerceIn(0, 255)
        val grey = (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
        return blendArgb(color, grey, fraction)
    }

    private fun nextUnusedPaletteIndex(startIndex: Int, used: BooleanArray): Int {
        for (offset in 1 until palette.size) {
            val candidate = wrappedPaletteIndex(startIndex + offset)
            if (!used[candidate]) {
                return candidate
            }
        }
        return startIndex
    }

    private fun wrappedPaletteIndex(index: Int): Int {
        val size = palette.size
        return ((index % size) + size) % size
    }

    @JvmStatic
    fun blendArgb(base: Int, tint: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun channel(shift: Int): Int {
            val b = (base shr shift) and 0xFF
            val t = (tint shr shift) and 0xFF
            return (b + ((t - b) * f)).toInt().coerceIn(0, 255)
        }
        val alpha = (base shr 24) and 0xFF
        return (alpha shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
