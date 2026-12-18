package tk.glucodata.ui.setup

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.OttaiRegistry
import tk.glucodata.drivers.ottai.OttaiRemovalTestApplication

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class)
class OttaiStoredFormulaTests {
    private val id = "70D07EDCB416"
    private val stored = OttaiRegistry.DeviceMaterials("ab".repeat(96), "", "", 1_793_223_480_000L, "E1.1.4", 7)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        Applic.app = context as Applic
    }

    @Test
    fun aCompleteRecordIsUsedWithoutAskingTheCloud() {
        val complete = stored.copy(method = "x", coefficient = "1,2")
        assertSame(complete, ottaiCompleteStoredFormula(context, id, complete) { error("the cloud was asked") }.materials)
    }

    @Test
    fun aMissingFormulaIsTakenFromTheCloudAndEverythingElseStaysAsStored() {
        OttaiRegistry.saveMaterials(context, id, stored)
        val cloud = stored.copy(method = "x", coefficient = "1,2", activeTimeMs = 0L, deviceVersion = "E9")
        val result = ottaiCompleteStoredFormula(context, id, stored) { OttaiMaterialFetch(cloud) }.materials!!
        assertEquals("x", result.method)
        assertEquals("1,2", result.coefficient)
        assertEquals(stored.activeTimeMs, result.activeTimeMs)
        assertEquals("E1.1.4", result.deviceVersion)
        assertEquals("1,2", OttaiRegistry.loadMaterials(context, id).coefficient)
    }

    @Test
    fun whatWasWrittenDuringTheCloudCallIsKept() {
        OttaiRegistry.saveMaterials(context, id, stored)
        val confirmedStart = 1_793_300_000_000L
        val result = ottaiCompleteStoredFormula(context, id, stored) {
            OttaiRegistry.saveActiveTimeMs(context, id, confirmedStart)
            OttaiMaterialFetch(stored.copy(method = "x", coefficient = "1,2"))
        }.materials!!
        assertEquals(confirmedStart, result.activeTimeMs)
        assertEquals("1,2", result.coefficient)
        assertEquals(confirmedStart, OttaiRegistry.loadMaterials(context, id).activeTimeMs)
    }

    @Test
    fun keysRemovedDuringTheCloudCallAreNotBroughtBack() {
        OttaiRegistry.saveMaterials(context, id, stored)
        ottaiCompleteStoredFormula(context, id, stored) {
            OttaiRegistry.forgetCredentials(context, id)
            OttaiMaterialFetch(stored.copy(method = "x", coefficient = "1,2"))
        }
        assertEquals("", OttaiRegistry.loadMaterials(context, id).keyAHex)
        assertEquals("", OttaiRegistry.loadMaterials(context, id).coefficient)
    }

    @Test
    fun keysReplacedDuringTheCloudCallAreNotGivenTheOldKeysFormula() {
        OttaiRegistry.saveMaterials(context, id, stored)
        val replaced = stored.copy(keyAHex = "cd".repeat(96))
        val result = ottaiCompleteStoredFormula(context, id, stored) {
            OttaiRegistry.saveMaterials(context, id, replaced)
            OttaiMaterialFetch(stored.copy(method = "x", coefficient = "1,2"))
        }
        assertSame(stored, result.materials)
        assertEquals(replaced.keyAHex, OttaiRegistry.loadMaterials(context, id).keyAHex)
        assertEquals("", OttaiRegistry.loadMaterials(context, id).coefficient)
    }

    @Test
    fun onlyTheFormulaIsWrittenSoAKeyBootstrapUnderWayIsLeftPending() {
        OttaiRegistry.saveMaterials(context, id, stored)
        OttaiRegistry.setV3CredentialBootstrapPending(context, id, true)
        ottaiCompleteStoredFormula(context, id, stored) { OttaiMaterialFetch(stored.copy(method = "x", coefficient = "1,2")) }
        assertEquals("1,2", OttaiRegistry.loadMaterials(context, id).coefficient)
        assertEquals(true, OttaiRegistry.isV3CredentialBootstrapPending(context, id))
    }

    @Test
    fun anyMissOrAFormulaForOtherKeysKeepsTheStoredRecord() {
        val otherKeys = stored.copy(keyAHex = "cd".repeat(96), method = "x", coefficient = "1,2")
        for (fetch in listOf<() -> OttaiMaterialFetch>(
            { OttaiMaterialFetch(otherKeys) },
            { OttaiMaterialFetch(stored) },
            { OttaiMaterialFetch(null) },
            { error("offline") },
        )) {
            val result = ottaiCompleteStoredFormula(context, id, stored, fetch)
            assertSame(stored, result.materials)
            assertNull(result.failure)
        }
    }

    @Test
    fun aCoefficientWithoutAMethodIsTakenOnlyWithAStoredMethod() {
        OttaiRegistry.saveMaterials(context, id, stored)
        val noMethod = stored.copy(coefficient = "1,2")
        assertSame(stored, ottaiCompleteStoredFormula(context, id, stored) { OttaiMaterialFetch(noMethod) }.materials)
        assertEquals("", OttaiRegistry.loadMaterials(context, id).coefficient)

        val withMethod = stored.copy(method = "x")
        OttaiRegistry.saveMaterials(context, id, withMethod)
        val result = ottaiCompleteStoredFormula(context, id, withMethod) { OttaiMaterialFetch(noMethod) }.materials!!
        assertEquals("x", result.method)
        assertEquals("1,2", result.coefficient)
    }

    @Test
    fun aMethodOnlyResponseKeepsTheMatchingStoredCoefficient() {
        val partial = stored.copy(coefficient = "1,2")
        OttaiRegistry.saveMaterials(context, id, partial)
        val result = ottaiCompleteStoredFormula(context, id, partial) {
            OttaiMaterialFetch(stored.copy(method = "x"))
        }.materials!!
        assertEquals("x", result.method)
        assertEquals("1,2", result.coefficient)
        OttaiRegistry.saveMaterials(context, id, stored.copy(keyAHex = "cd".repeat(96)))
        assertEquals("", OttaiRegistry.loadMaterials(context, id).coefficient)
    }

    @Test
    fun aCloudFailureReachesTheCaller() {
        val dead = OttaiCloudClient.CloudFailure("token invalid", OttaiCloudClient.BIZ_TOKEN_INVALID)
        val result = ottaiCompleteStoredFormula(context, id, stored) { OttaiMaterialFetch(null, dead) }
        assertSame(stored, result.materials)
        assertSame(dead, result.failure)
    }
}
