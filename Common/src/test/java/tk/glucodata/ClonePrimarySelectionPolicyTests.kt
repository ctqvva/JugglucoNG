package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards Clone stream reconciliation against hijacking an already-selected
 * primary sensor or reordering the sensor list (e.g. Nightscout Follower in
 * first place ahead of two Clone sensors).
 */
class ClonePrimarySelectionPolicyTests {
    private val cloneEntries = mapOf(
        "E007-0M0063KNUJ0" to CloneTransport.LOCAL_ICE,
        "X-22222G3B78" to CloneTransport.TURN,
    )

    private fun aliasesFor(sensorId: String): Set<String> = buildSet {
        val raw = sensorId.trim()
        CloneSensorKeyCodec.normalize(raw)?.let(::add)
        if (!raw.startsWith("X-") && raw.length > 5) {
            CloneSensorKeyCodec.normalize(raw.substring(5))?.let(::add)
        }
    }

    @Test
    fun streamUpdateDoesNotDisplaceNightscoutFollowerPrimary() {
        val blocked = mutableListOf<String>()
        val selected = mutableListOf<String>()
        val movedToFront = mutableListOf<String>()

        val adopted = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "0M0063KNUJ0",
            aliases = aliasesFor("0M0063KNUJ0"),
            currentEntries = cloneEntries,
            aliasesFor = ::aliasesFor,
            blockLocalClone = blocked::add,
            resolvePrimary = { "NSF-1A2B3C4D" },
            selectPrimary = selected::add,
            moveToFront = movedToFront::add,
        )

        assertFalse(adopted)
        assertEquals(listOf("0M0063KNUJ0"), blocked)
        assertTrue(selected.isEmpty())
        assertTrue(movedToFront.isEmpty())
    }

    @Test
    fun streamUpdateDoesNotDisplaceLocalBlePrimary() {
        val blocked = mutableListOf<String>()
        val selected = mutableListOf<String>()
        val movedToFront = mutableListOf<String>()

        val adopted = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "X-22222G3B78",
            aliases = aliasesFor("X-22222G3B78"),
            currentEntries = cloneEntries,
            aliasesFor = ::aliasesFor,
            blockLocalClone = blocked::add,
            resolvePrimary = { "3MH00LOCAL1" },
            selectPrimary = selected::add,
            moveToFront = movedToFront::add,
        )

        assertFalse(adopted)
        assertEquals(listOf("X-22222G3B78"), blocked)
        assertTrue(selected.isEmpty())
        assertTrue(movedToFront.isEmpty())
    }

    @Test
    fun streamUpdateDoesNotDisplaceAnotherClonePrimary() {
        val blocked = mutableListOf<String>()
        val selected = mutableListOf<String>()
        val movedToFront = mutableListOf<String>()

        val adopted = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "X-22222G3B78",
            aliases = aliasesFor("X-22222G3B78"),
            currentEntries = cloneEntries,
            aliasesFor = ::aliasesFor,
            blockLocalClone = blocked::add,
            resolvePrimary = { "0M0063KNUJ0" },
            selectPrimary = selected::add,
            moveToFront = movedToFront::add,
        )

        assertFalse(adopted)
        assertEquals(listOf("X-22222G3B78"), blocked)
        assertTrue(selected.isEmpty())
        assertTrue(movedToFront.isEmpty())
    }

    @Test
    fun streamUpdateAdoptsCloneSensorWhenNoPrimaryExists() {
        val blocked = mutableListOf<String>()
        val selected = mutableListOf<String>()
        val movedToFront = mutableListOf<String>()

        val adopted = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "0M0063KNUJ0",
            aliases = aliasesFor("0M0063KNUJ0"),
            currentEntries = cloneEntries,
            aliasesFor = ::aliasesFor,
            blockLocalClone = blocked::add,
            resolvePrimary = { null },
            selectPrimary = selected::add,
            moveToFront = movedToFront::add,
        )

        assertTrue(adopted)
        assertEquals(listOf("0M0063KNUJ0"), blocked)
        assertEquals(listOf("0M0063KNUJ0"), selected)
        assertEquals(listOf("0M0063KNUJ0"), movedToFront)
    }

    @Test
    fun streamUpdateAdoptsCloneSensorWhenPrimaryIsBlank() {
        val selected = mutableListOf<String>()
        val movedToFront = mutableListOf<String>()

        val adopted = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "X-22222G3B78",
            aliases = aliasesFor("X-22222G3B78"),
            currentEntries = cloneEntries,
            aliasesFor = ::aliasesFor,
            blockLocalClone = {},
            resolvePrimary = { "   " },
            selectPrimary = selected::add,
            moveToFront = movedToFront::add,
        )

        assertTrue(adopted)
        assertEquals(listOf("X-22222G3B78"), selected)
        assertEquals(listOf("X-22222G3B78"), movedToFront)
    }

    @Test
    fun ignoresDisabledReceptionAndUnregisteredSensors() {
        val actions = mutableListOf<String>()

        val disabled = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "X-22222G3B78",
            aliases = aliasesFor("X-22222G3B78"),
            currentEntries = null,
            aliasesFor = ::aliasesFor,
            blockLocalClone = { actions.add("block:$it") },
            resolvePrimary = { null },
            selectPrimary = { actions.add("select:$it") },
            moveToFront = { actions.add("front:$it") },
        )
        val unregistered = ClonePrimarySelectionPolicy.reconcile(
            sensorId = "3MH00LOCAL1",
            aliases = aliasesFor("3MH00LOCAL1"),
            currentEntries = cloneEntries,
            aliasesFor = ::aliasesFor,
            blockLocalClone = { actions.add("block:$it") },
            resolvePrimary = { null },
            selectPrimary = { actions.add("select:$it") },
            moveToFront = { actions.add("front:$it") },
        )

        assertFalse(disabled)
        assertFalse(unregistered)
        assertTrue(actions.isEmpty())
    }
}
