package tk.glucodata.ui.setup

import android.app.Application
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.R
import tk.glucodata.RestrictedMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SyaiRestrictedModeTests {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun enableRestrictedMode() {
        RestrictedMode.update(context) { it.copy(enabled = true, allowSensorChange = true) }
        RestrictedMode.unlock()
    }

    @After fun reset() {
        RestrictedMode.update(context) { it.copy(enabled = false) }
    }

    @Test fun relockBeforeDispatchPreventsSharingChange() = runBlocking {
        var requested = false
        coroutineScope {
            val operation = CloudOperation(this)
            RestrictedMode.lock()
            operation.run(R.string.wentwrong, { requested = true }) { fail("Unexpected completion") }
        }
        assertFalse(requested)
    }

    @Test fun relockDuringPdfPreparationPreventsShareChooser() = runBlocking {
        var prepared = false
        var shared = false
        coroutineScope {
            CloudOperation(this).run(R.string.wentwrong, {
                prepared = true
                RestrictedMode.lock()
            }) { shared = true }
        }
        assertTrue(prepared)
        assertFalse(shared)
    }
}
