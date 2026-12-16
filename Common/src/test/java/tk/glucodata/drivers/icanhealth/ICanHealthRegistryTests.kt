package tk.glucodata.drivers.icanhealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ICanHealthRegistryTests {

    private val record = ICanHealthRegistry.SensorRecord(
        sensorId = "0123456789ABCDEF",
        address = "AA:BB:CC:DD:EE:FF",
        displayName = "Sensor",
    )

    @Test
    fun onlyUniqueRegisteredBoxSerialRepairsAProvisionalDisplaySelection() {
        val box = "123456789ABC1"
        val provisional = ICanHealthConstants.deriveInitialSensorId(null, null, box)
        val canonical = "0123456789ABCDEF"
        val registered = listOf(canonical to box)
        assertEquals(canonical, ICanHealthRegistry.resolveProvisionalDisplaySelection(provisional, registered))
        assertNull(ICanHealthRegistry.resolveProvisionalDisplaySelection("ICN-UNKNOWN", registered))
        assertNull(ICanHealthRegistry.resolveProvisionalDisplaySelection(canonical, registered))
        assertNull(ICanHealthRegistry.resolveProvisionalDisplaySelection(provisional, registered +
            ("1111111111111111" to "123456789ABC2")))
        assertNull(ICanHealthRegistry.resolveProvisionalDisplaySelection(provisional, registered +
            (provisional to box)))
        assertNull(ICanHealthRegistry.resolveProvisionalDisplaySelection(provisional, listOf(canonical to null)))
    }

    @Test
    fun promotionPreservesSelectionOrderAndRemovesDuplicateIdentity() {
        val old = "ICN-123456789ABC"
        val canonical = "0123456789ABCDEF"
        val peer = "other-sensor"
        fun repair(value: String) = tk.glucodata.MultiSensorSelection.repairPromotedDisplayOrder(
            value, old, canonical,
        ) { null }
        assertEquals("$canonical\n$peer", repair("$old\n$peer\n$canonical"))
        assertEquals("$peer\n$canonical", repair("$peer\n$old"))
        assertEquals(peer, repair(peer))
        assertEquals("$canonical\n$peer", repair("$canonical\n$peer"))
    }

    @Test
    fun nativeAliasComesFromConstants() {
        assertEquals("56789ABCDEF", record.nativeAlias)
        assertNull(record.copy(sensorId = "ICN-PENDING").nativeAlias)
    }

    @Test
    fun matchesCanonicalNativeAndLegacyAliases() {
        assertTrue(record.matchesId("0123456789ABCDEF"))
        assertTrue(record.matchesId("56789ABCDEF"))
        assertTrue(record.matchesId("ABCDEF"))
        assertTrue(record.matchesId("0123456789abcdef"))
        assertFalse(record.matchesId("UNRELATED"))
        assertFalse(record.matchesId(null))
        assertFalse(record.matchesId(""))
    }
}
