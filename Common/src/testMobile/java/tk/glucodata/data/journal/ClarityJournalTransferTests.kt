// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.data.journal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClarityJournalTransferTests {
    private val baseTimeMs = 1_750_000_000_000L

    private fun entry(
        id: Long = 1L,
        timestamp: Long = baseTimeMs,
        type: JournalEntryType = JournalEntryType.CARBS,
        title: String = "",
        note: String? = null,
        amount: Float? = null,
        glucoseValueMgDl: Float? = null,
        durationMinutes: Int? = null,
        intensity: String? = null,
        insulinPresetId: Long? = null,
        insulinCurveProfileId: String? = null,
        source: JournalEntrySource = JournalEntrySource.MANUAL,
        originSource: JournalEntrySource? = null,
        recoveryId: String? = null,
    ) = JournalEntryEntity(
        id = id,
        timestamp = timestamp,
        sensorSerial = null,
        entryType = type.storageValue,
        title = title,
        note = note,
        amount = amount,
        glucoseValueMgDl = glucoseValueMgDl,
        durationMinutes = durationMinutes,
        intensity = intensity,
        insulinPresetId = insulinPresetId,
        insulinCurveProfileId = insulinCurveProfileId,
        source = source.storageValue,
        originSource = originSource?.storageValue,
        sourceRecordId = null,
        recoveryId = recoveryId,
        createdAt = timestamp,
        updatedAt = timestamp,
    )

    private fun preset(
        id: Long,
        name: String,
        countsTowardIob: Boolean = true,
        curveProfileId: String? = null,
    ) = JournalInsulinPresetEntity(
        id = id,
        displayName = name,
        onsetMinutes = 15,
        durationMinutes = if (countsTowardIob) 240 else 1440,
        accentColor = 0,
        curveJson = "[]",
        isBuiltIn = true,
        isArchived = false,
        countsTowardIob = countsTowardIob,
        sortOrder = 0,
        curveProfileId = curveProfileId,
    )

    @Test
    fun mapsRapidAndLongInsulinCorrectly() {
        val rapidPreset = preset(1L, "NovoRapid", countsTowardIob = true)
        val basalPreset = preset(2L, "Tresiba", countsTowardIob = false)
        val presets = mapOf(1L to rapidPreset, 2L to basalPreset)

        val rapid = ClarityJournalTransfer.toEvent(
            entry(id = 10L, type = JournalEntryType.INSULIN, title = "Bolus", amount = 4.2f, insulinPresetId = 1L),
            presets,
        )
        assertNotNull(rapid)
        assertEquals(ClarityJournalTransfer.KIND_RAPID, rapid!!.kind)
        assertEquals("4.2", rapid.valueText)
        assertEquals("NovoRapid", rapid.label)
        assertFalse(rapid.textOnly)

        val longByPreset = ClarityJournalTransfer.toEvent(
            entry(id = 11L, type = JournalEntryType.INSULIN, title = "Basal", amount = 12.0f, insulinPresetId = 2L),
            presets,
        )
        assertNotNull(longByPreset)
        assertEquals(ClarityJournalTransfer.KIND_LONG, longByPreset!!.kind)
        assertEquals("12", longByPreset.valueText)
        assertEquals("Tresiba", longByPreset.label)

        val longByProfile = ClarityJournalTransfer.toEvent(
            entry(
                id = 12L,
                type = JournalEntryType.INSULIN,
                title = "Lantus",
                amount = 10.5f,
                insulinCurveProfileId = JournalBuiltInCurveProfile.GLARGINE_U100.storageValue,
            ),
            emptyMap(),
        )
        assertNotNull(longByProfile)
        assertEquals(ClarityJournalTransfer.KIND_LONG, longByProfile!!.kind)
        assertEquals("10.5", longByProfile.valueText)
        assertEquals("Lantus", longByProfile.label)
    }

    @Test
    fun mapsCarbsFingerstickNoteAndActivity() {
        val carbs = ClarityJournalTransfer.toEvent(
            entry(id = 20L, type = JournalEntryType.CARBS, title = "Pasta", amount = 65.0f),
            emptyMap(),
        )
        assertNotNull(carbs)
        assertEquals(ClarityJournalTransfer.KIND_CARBS, carbs!!.kind)
        assertEquals("65", carbs.valueText)
        assertEquals("Pasta", carbs.label)
        assertFalse(carbs.textOnly)

        val bg = ClarityJournalTransfer.toEvent(
            entry(id = 21L, type = JournalEntryType.FINGERSTICK, title = "Contour", glucoseValueMgDl = 114.0f, source = JournalEntrySource.METER),
            emptyMap(),
        )
        assertNotNull(bg)
        assertEquals(ClarityJournalTransfer.KIND_BLOOD, bg!!.kind)
        assertEquals("114", bg.valueText)
        assertEquals("Contour", bg.label)
        assertFalse(bg.textOnly)

        val note = ClarityJournalTransfer.toEvent(
            entry(id = 22L, type = JournalEntryType.NOTE, title = "Stress", note = "Before meeting"),
            emptyMap(),
        )
        assertNotNull(note)
        assertEquals(ClarityJournalTransfer.KIND_NOTE, note!!.kind)
        assertEquals("Stress: Before meeting", note.label)
        assertTrue(note.textOnly)

        val activity = ClarityJournalTransfer.toEvent(
            entry(
                id = 23L,
                type = JournalEntryType.ACTIVITY,
                title = "Run",
                durationMinutes = 30,
                intensity = "high",
                note = "5k",
            ),
            emptyMap(),
        )
        assertNotNull(activity)
        assertEquals(ClarityJournalTransfer.KIND_NOTE, activity!!.kind)
        assertEquals("Run (30 min, high): 5k", activity.label)
        assertTrue(activity.textOnly)
    }

    @Test
    fun excludesMirroredSourcesTempBasalAndBlankOrInvalidEntries() {
        for (mirror in listOf(JournalEntrySource.AAPS, JournalEntrySource.NIGHTSCOUT, JournalEntrySource.API)) {
            assertNull(
                "source=$mirror should be excluded",
                ClarityJournalTransfer.toEvent(
                    entry(id = 30L, type = JournalEntryType.CARBS, amount = 30f, source = mirror),
                    emptyMap(),
                ),
            )
            assertNull(
                "clone with originSource=$mirror should be excluded",
                ClarityJournalTransfer.toEvent(
                    entry(
                        id = 31L,
                        type = JournalEntryType.CARBS,
                        amount = 30f,
                        source = JournalEntrySource.CLONE,
                        originSource = mirror,
                    ),
                    emptyMap(),
                ),
            )
        }

        // Local entries replicated over Clone keep uploading.
        assertNotNull(
            ClarityJournalTransfer.toEvent(
                entry(
                    id = 32L,
                    type = JournalEntryType.CARBS,
                    amount = 30f,
                    source = JournalEntrySource.CLONE,
                    originSource = JournalEntrySource.MANUAL,
                ),
                emptyMap(),
            ),
        )

        assertNull(
            ClarityJournalTransfer.toEvent(
                entry(id = 33L, type = JournalEntryType.TEMP_BASAL, amount = 1.2f, durationMinutes = 30),
                emptyMap(),
            ),
        )
        assertNull(
            ClarityJournalTransfer.toEvent(
                entry(id = 34L, type = JournalEntryType.NOTE, title = "  ", note = "  "),
                emptyMap(),
            ),
        )
        assertNull(
            ClarityJournalTransfer.toEvent(
                entry(id = 35L, type = JournalEntryType.CARBS, amount = 0f),
                emptyMap(),
            ),
        )
    }

    @Test
    fun usesDurableRecoveryIdAcrossLocalRowIdChanges() {
        val recovery = "0123456789abcdef0123456789abcdef"
        val beforeRecovery = ClarityJournalTransfer.toEvent(
            entry(id = 7L, type = JournalEntryType.CARBS, amount = 40f, recoveryId = recovery),
            emptyMap(),
        )
        val afterRecovery = ClarityJournalTransfer.toEvent(
            entry(id = 999L, type = JournalEntryType.CARBS, amount = 40f, recoveryId = recovery.uppercase()),
            emptyMap(),
        )
        assertNotNull(beforeRecovery)
        assertNotNull(afterRecovery)
        assertEquals("r:$recovery", beforeRecovery!!.key)
        assertEquals(beforeRecovery.key, afterRecovery!!.key)
        assertEquals("id:7", ClarityJournalTransfer.stableKey(7L, null))
    }

    @Test
    fun encodesPureAsciiSnapshotPreservesOlderKeysAndDropsZeroCorrections() {
        val olderKey = "r:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val emojiKey = "r:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val zeroedKey = "r:cccccccccccccccccccccccccccccccc"
        val emojiNote = entry(
            id = 50L,
            timestamp = baseTimeMs,
            type = JournalEntryType.NOTE,
            title = "Café",
            note = "Walk 🚶 \"quoted\" \\ line\n2",
            recoveryId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        val zeroedDose = entry(
            id = 51L,
            timestamp = baseTimeMs,
            type = JournalEntryType.INSULIN,
            title = "Bolus",
            amount = 0f,
            recoveryId = "cccccccccccccccccccccccccccccccc",
        )
        val json = ClarityJournalTransfer.encodeSnapshot(
            olderRetainedKeys = listOf(olderKey),
            entriesSince = listOf(emojiNote, zeroedDose),
            presets = emptyMap(),
        )
        assertTrue("snapshot must be pure 7-bit ASCII for JNI modified UTF-8", json.all { it.code in 0x20..0x7E })
        assertTrue(json.startsWith("{\"keys\":[\"$olderKey\",\"$emojiKey\"],\"events\":["))
        assertFalse("zero-corrected dose must be omitted from keys so Clarity deletes the old dose", json.contains(zeroedKey))
        assertTrue(json.contains("\"key\":\"$emojiKey\""))
        assertTrue(json.contains("\"time\":${baseTimeMs / 1000L}"))
        assertTrue(json.contains("\\u00e9"))
        assertTrue(json.contains("\\ud83d\\udeb6"))
        assertTrue(json.contains("\\\"quoted\\\""))
        assertTrue(json.contains("\\\\"))
        assertTrue(json.contains("\\n2"))
        assertTrue(json.contains("\"textOnly\":true"))
    }

    @Test
    fun clampNeverSplitsSurrogatePair() {
        val text = "a".repeat(199) + "🚶"
        val clamped = ClarityJournalTransfer.clamp(text, maxChars = 200)
        assertEquals(199, clamped.length)
        assertFalse(Character.isHighSurrogate(clamped.last()))
    }
}
