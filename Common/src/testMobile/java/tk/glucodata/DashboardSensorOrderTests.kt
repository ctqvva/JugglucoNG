package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = DashboardSensorOrderTests.TestApplication::class)
class DashboardSensorOrderTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    @Test fun hiddenSlotsPersistAlongsideTheExistingDisplaySelection() {
        val previous = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        try {
            val available = listOf("FIRST", "SECOND", "THIRD")
            val shown = listOf("FIRST", "THIRD")
            val initial = MultiSensorSelection.dashboardOrder(available, shown)
            assertEquals(listOf("FIRST", "THIRD", "SECOND"), initial)

            MultiSensorSelection.setSelectedOrder(shown)
            val revision = MultiSensorSelection.revision.value
            MultiSensorSelection.setDashboardOrder(listOf("SECOND", "FIRST", "THIRD"))
            assertEquals(listOf("SECOND", "FIRST", "THIRD"), MultiSensorSelection.dashboardOrder(available, shown))
            assertEquals(shown, MultiSensorSelection.selectedAvailable(available, "FIRST"))
            assertEquals(revision, MultiSensorSelection.revision.value)

            // An external primary change updates the visible order, keeping the hidden slot.
            val swappedShown = shown.reversed()
            MultiSensorSelection.setSelectedOrder(swappedShown)
            assertEquals(
                listOf("SECOND", "THIRD", "FIRST"),
                MultiSensorSelection.dashboardOrder(available, swappedShown)
            )
        } finally {
            Applic.app = previous
        }
    }
}
