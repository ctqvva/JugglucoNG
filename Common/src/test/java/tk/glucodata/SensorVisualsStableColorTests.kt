package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A sensor's colour is a property of the set of sensors, not of which one the
 * user is looking at. Swapping main and secondary reorders the selection; it
 * must not trade the colours.
 */
class SensorVisualsStableColorTests {

    @Test
    fun savingAndResettingAColorPublishesWithoutReordering() {
        val sensor = "color-change-fixture"
        val selected = listOf(sensor, "peer")
        val color = 0xFFAB7654.toInt()
        val before = SensorVisuals.colorRevision.value
        try {
            SensorVisuals.setColorOverride(sensor, color)
            assertEquals(before + 1, SensorVisuals.colorRevision.value)
            assertEquals(color, SensorVisuals.colorArgbForSelected(sensor, selected))
            SensorVisuals.setColorOverride(sensor, null)
            assertEquals(before + 2, SensorVisuals.colorRevision.value)
            assertEquals(null, SensorVisuals.colorOverrideArgb(sensor))
        } finally {
            SensorVisuals.invalidateOverrides()
        }
    }

    /** Two ids that share a palette slot, so one has to be bumped. */
    private fun collidingPair(): Pair<String, String> {
        val slot = SensorVisuals.colorIndex("A")
        var candidate = 0
        while (SensorVisuals.colorIndex("Z$candidate") != slot) candidate++
        return "A" to "Z$candidate"
    }

    @Test
    fun swappingTheOrderDoesNotSwapTheColours() {
        val (a, b) = collidingPair()
        val forward = SensorVisuals.distinctColorArgbs(listOf(a, b))
        val swapped = SensorVisuals.distinctColorArgbs(listOf(b, a))
        assertEquals(forward[0], swapped[1]) // a keeps its colour
        assertEquals(forward[1], swapped[0]) // b keeps its colour
        assert(forward[0] != forward[1])
    }

    @Test
    fun primaryValueUsesTheSelectedPaletteWithoutTintingSingleOrUnknownSensors() {
        val (a, b) = collidingPair()
        val base = 0xC0F2F0EA.toInt()
        val selected = listOf(a, b)
        val expected = SensorVisuals.blendArgb(
            base, SensorVisuals.colorArgbForSelected(b, selected), SensorVisuals.PRIMARY_TEXT_BLEND,
        )
        assertEquals(expected, SensorVisuals.primaryValueColor(base, b, selected))
        assertEquals(expected, SensorVisuals.primaryValueColor(base, b, selected.reversed()))
        assertEquals(base ushr 24, expected ushr 24)
        assertEquals(base, SensorVisuals.primaryValueColor(base, b, listOf(b, b)))
        assertEquals(base, SensorVisuals.primaryValueColor(base, b, listOf(b)))
        assertEquals(base, SensorVisuals.primaryValueColor(base, b, listOf(a, "another-sensor")))
        assertEquals(base, SensorVisuals.primaryValueColor(base, null, selected))
    }

    @Test
    fun theMapIsStableUnderReordering() {
        val (a, b) = collidingPair()
        assertEquals(
            SensorVisuals.distinctColorArgbMap(listOf(a, b)),
            SensorVisuals.distinctColorArgbMap(listOf(b, a)),
        )
    }
}
