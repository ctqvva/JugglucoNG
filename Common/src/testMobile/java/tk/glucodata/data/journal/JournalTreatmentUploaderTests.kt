package tk.glucodata.data.journal

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.NightPost
import tk.glucodata.data.journal.JournalTreatmentUploader.TombstoneAction
import tk.glucodata.data.journal.JournalTreatmentUploader.TreatmentWrite
import tk.glucodata.data.journal.JournalTreatmentUploader.tombstoneAction

class JournalTreatmentUploaderTests {
    @Test
    fun cloneJournalRowsAreNeverUploadedToNightscout() {
        assertTrue(JournalTreatmentUploader.isExternalMirrorSource(JournalEntrySource.CLONE.storageValue))
        assertTrue(
            JournalTreatmentUploader.isExternalMirrorSource(
                JournalEntrySource.CLONE_LOCAL_ICE.storageValue
            )
        )
        assertTrue(
            JournalTreatmentUploader.isExternalMirrorSource(
                JournalEntrySource.CLONE_TURN.storageValue
            )
        )
    }

    private fun preset(countsTowardIob: Boolean) = JournalInsulinPresetEntity(
        id = 1,
        displayName = "Test insulin",
        onsetMinutes = 30,
        durationMinutes = 720,
        accentColor = 0,
        curveJson = "",
        isBuiltIn = false,
        isArchived = false,
        countsTowardIob = countsTowardIob,
        sortOrder = 0
    )

    @Test
    fun longInsulinCanBeExcludedWithoutSuppressingOtherTreatments() {
        assertFalse(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.INSULIN.storageValue,
                preset(countsTowardIob = false),
                sendLongInsulin = false
            )
        )
        assertTrue(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.INSULIN.storageValue,
                preset(countsTowardIob = true),
                sendLongInsulin = false
            )
        )
        assertTrue(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.CARBS.storageValue,
                null,
                sendLongInsulin = false
            )
        )
    }

    @Test
    fun longInsulinRemainsEnabledByTheUploadPolicyWhenRequested() {
        assertTrue(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.INSULIN.storageValue,
                preset(countsTowardIob = false),
                sendLongInsulin = true
            )
        )
    }

    @Test
    fun recordedBasalProfilesControlTheNightscoutSwitchIndependentlyOfIob() {
        val type = JournalEntryType.INSULIN.storageValue
        val rapid = preset(countsTowardIob = false)
            .copy(curveProfileId = JournalBuiltInCurveProfile.FIASP.storageValue)
        assertTrue(JournalTreatmentUploader.shouldUploadTreatment(type, rapid, sendLongInsulin = false))
        assertFalse(
            JournalTreatmentUploader.shouldUploadTreatment(
                type, rapid, sendLongInsulin = false,
                recordedProfile = JournalBuiltInCurveProfile.DEGLUDEC.storageValue
            )
        )
    }

    // -- how often treatments are read back ----------------------------------

    @Test
    fun theFirstReadGoesAtOnce() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        assertEquals(0L, floor.waitMillis("v1 https://ns.example.com", 1_000_000L))
    }

    @Test
    fun aPassInsideTheIntervalWaitsForItsRemainder() {
        // The receive/wake loop ran a pass about every two seconds, each one re-reading the
        // newest 240 documents; this is what bounds that to one read per interval.
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        val key = "v1 https://ns.example.com"
        floor.recordRead(key, 1_000_000L)
        assertEquals(5 * 60_000L - 2_000L, floor.waitMillis(key, 1_002_000L))
        assertEquals(0L, floor.waitMillis(key, 1_000_000L + 5 * 60_000L))
    }

    @Test
    fun anotherServerOrApiVersionIsReadAtOnce() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        floor.recordRead("v1 https://ns.example.com", 1_000_000L)
        assertEquals(0L, floor.waitMillis("v3 https://ns.example.com", 1_001_000L))
        assertEquals(0L, floor.waitMillis("v1 https://other.example.com", 1_001_000L))
    }

    @Test
    fun aClockThatWentBackwardsDoesNotHoldReadsOff() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        val key = "v1 https://ns.example.com"
        floor.recordRead(key, 1_000_000L)
        assertEquals(0L, floor.waitMillis(key, 900_000L))
    }

    // -- what a refusal reports --------------------------------------------

    @Test
    fun aRefusedWriteReportsThePermissionTheServerNamed() {
        // The field case: a role that may create and delete treatments but not update them.
        // The sentence is the actionable part; "403" alone sends people to the wrong setting.
        val body = """{"status":403,"message":"Missing permission api:treatments:update"}"""
        assertEquals("Missing permission api:treatments:update", JournalTreatmentUploader.serverMessage(body))
        assertEquals(
            "403: Missing permission api:treatments:update",
            JournalTreatmentUploader.failureText(403, JournalTreatmentUploader.serverMessage(body))
        )
    }

    @Test
    fun aBodyWithoutAMessageStillReportsSomething() {
        assertEquals("Unauthorized", JournalTreatmentUploader.serverMessage("Unauthorized"))
        assertEquals("""{"status":401}""", JournalTreatmentUploader.serverMessage("""{"status":401}"""))
        // No answer at all: the code stands alone rather than trailing an empty colon.
        assertEquals("-1", JournalTreatmentUploader.failureText(-1, ""))
    }

    // -- a re-upload never costs the server data -----------------------------

    @Test
    fun theOldCopyIsOnlyDeletedOnceTheServerHoldsADifferentNewDocument() {
        // v3: the re-upload carries the old identifier and updates that document in place.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = "jng-j-fe", acceptedRemoteId = "jng-j-fe")
        )
        // v1 upsert: the server stored the new document under the old _id.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = "65a1", acceptedRemoteId = "65a1")
        )
        // v1 create: a second document now exists, so the first one is surplus.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = "65a1", acceptedRemoteId = "65b2")
        )
    }

    @Test
    fun acceptedDeleteClearsTheTombstone() {
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 200))
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 204))
    }

    @Test
    fun aDocumentTheServerNoLongerHasCountsAsDeleted() {
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 404))
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 410))
    }

    @Test
    fun authAndConfigRefusalsBackOffWithoutAbandoningTheTombstone() {
        assertEquals(TombstoneAction.RETRY_AUTH, tombstoneAction(code = 401))
        assertEquals(TombstoneAction.RETRY_AUTH, tombstoneAction(code = 403))
        assertEquals(TombstoneAction.RETRY_AUTH, tombstoneAction(code = 407))
        assertEquals(TombstoneAction.RETRY_CONFIG, tombstoneAction(code = NightPost.ERROR_INVALID_URL))
        assertEquals(TombstoneAction.RETRY_CONFIG, tombstoneAction(code = NightPost.ERROR_CONFIG))
        assertEquals(TombstoneAction.RETRY_CONFIG, tombstoneAction(code = 400))
        assertEquals(TombstoneAction.RETRY_CONFIG, tombstoneAction(code = 405))
    }

    @Test
    fun aFirstUploadHasNoOldCopyToDelete() {
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = null, acceptedRemoteId = "65b2")
        )
    }

    // -- a refused entry is not knocked on every few seconds ------------------

    @Test
    fun aFailedEntryIsHeldAndTheHoldGrowsWhileItKeepsFailing() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        val start = 1_000_000L
        assertFalse(backoff.shouldHold(254L, start))
        backoff.recordFailure(254L, start)
        // The trace: three identical attempts in twelve seconds.
        assertTrue(backoff.shouldHold(254L, start + 4_000L))
        assertTrue(backoff.shouldHold(254L, start + 12_000L))
        assertFalse(backoff.shouldHold(254L, start + 60_000L))
        backoff.recordFailure(254L, start + 60_000L)
        assertTrue(backoff.shouldHold(254L, start + 60_000L + 90_000L))
        assertFalse(backoff.shouldHold(254L, start + 60_000L + 120_000L))
    }

    @Test
    fun theHoldIsCappedAndNeverOutlastsItsCap() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 5 * 60_000L)
        var now = 0L
        repeat(10) {
            backoff.recordFailure(7L, now)
            now += 5 * 60_000L
            assertFalse(backoff.shouldHold(7L, now))
        }
    }

    @Test
    fun anotherEntryIsNotHeldForTheFailingOne() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        backoff.recordFailure(254L, 1_000_000L)
        assertFalse(backoff.shouldHold(255L, 1_001_000L))
    }

    @Test
    fun anAcceptedWriteEndsTheHold() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        backoff.recordFailure(254L, 1_000_000L)
        backoff.reset()
        assertFalse(backoff.shouldHold(254L, 1_001_000L))
    }

    @Test
    fun aClockThatMovedBackwardsDoesNotHoldTheEntryForLonger() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        backoff.recordFailure(254L, 1_000_000L)
        assertFalse(backoff.shouldHold(254L, 1_000_000L - 5 * 60_000L))
    }

    /**
     * v3 refuses to let a client move a document's date: an entry whose time was corrected
     * cannot be an update, it has to be a new document. The name carries the time so the
     * uploader can tell the two apart without keeping a second copy of what it last sent.
     */
    @Test
    fun aCorrectedTimeIsADifferentDocument() {
        val atFirst = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)
        val moved = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_600_000L)

        assertTrue(atFirst != moved)
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.UPDATE,
            JournalTreatmentUploader.treatmentWrite(atFirst, atFirst)
        )
        // The stored copy is the one at the old time, so this write creates.
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(atFirst, moved)
        )
        // And then the old copy is the one to remove, which is already the rule.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(atFirst, moved)
        )
    }

    @Test
    fun aBasalNoteReplacesTheLegacyBolusAndSubsequentEditsStayOnTheNote() {
        val bolus = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)
        val note = NightscoutInsulinIdentity.forUpload(bolus, bolus, basalNote = true)
        val restoredBolus = NightscoutInsulinIdentity.forUpload(bolus, note, basalNote = false)
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(bolus, note)
        )
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(bolus, note)
        )
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.UPDATE,
            JournalTreatmentUploader.treatmentWrite(
                note, NightscoutInsulinIdentity.forUpload(bolus, note, basalNote = true)
            )
        )
        assertTrue(restoredBolus != bolus)
        val restoredRevision = NightscoutInsulinIdentity.parse(restoredBolus)!!.revision
        val noteRevision = NightscoutInsulinIdentity.parse(note)!!.revision
        assertTrue(restoredRevision > noteRevision)
    }

    @Test
    fun anEntryTheServerDoesNotHoldIsCreated() {
        val identifier = JournalTreatmentUploader.datedIdentifier(7L, 1_700_000_000_000L)

        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(null, identifier)
        )
    }

    @Test
    fun v3DeletesArePermanentSoLegacyTreatmentReadsCannotShowTheStaleCopy() {
        assertEquals(
            "https://ns.example.com/api/v3/treatments/jng-j-1a7-18bcfe56800?permanent=true",
            JournalTreatmentUploader.treatmentDeleteUrl(
                "https://ns.example.com",
                "jng-j-1a7-18bcfe56800",
                useV3 = true
            )
        )
    }

    @Test
    fun v1DeletesKeepTheirExistingEndpoint() {
        assertEquals(
            "https://ns.example.com/api/v1/treatments/65a1",
            JournalTreatmentUploader.treatmentDeleteUrl(
                "https://ns.example.com",
                "65a1",
                useV3 = false
            )
        )
    }

    /** Written before the time was part of the name: created once under the new name. */
    @Test
    fun anEntryStoredUnderTheOlderNameIsCreatedAfresh() {
        val legacy = "jng-j-1a7"
        val identifier = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)

        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(legacy, identifier)
        )
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(legacy, identifier)
        )
    }

    /** The same amount at the same time is a change to what it says, which v3 allows. */
    @Test
    fun anEditedAmountStaysAnUpdate() {
        val identifier = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)

        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.UPDATE,
            JournalTreatmentUploader.treatmentWrite(identifier, identifier)
        )
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(identifier, identifier)
        )
    }

    @Test
    fun v3CreatesUseTheCollectionAndUpdatesUseTheDocumentEndpoint() {
        val baseUrl = "https://ns.example.com"
        val identifier = "jng-j-1a7-18bcfe56800"

        assertEquals(
            "$baseUrl/api/v3/treatments",
            JournalTreatmentUploader.treatmentWriteUrl(
                baseUrl,
                identifier,
                JournalTreatmentUploader.TreatmentWrite.CREATE
            )
        )
        assertEquals(
            "$baseUrl/api/v3/treatments/$identifier",
            JournalTreatmentUploader.treatmentWriteUrl(
                baseUrl,
                identifier,
                JournalTreatmentUploader.TreatmentWrite.UPDATE
            )
        )
    }

    @Test
    fun aV3ConflictWhenRetryingARapidReplacementSavesTheLatestDoseWithPatch() {
        val timestamp = 1_700_000_000_000L
        val baseId = JournalTreatmentUploader.datedIdentifier(423L, timestamp)
        val basalId = NightscoutInsulinIdentity.forUpload(baseId, baseId, basalNote = true)
        val rapidId = NightscoutInsulinIdentity.forUpload(baseId, basalId, basalNote = false)
        val write = JournalTreatmentUploader.treatmentWrite(basalId, rapidId)
        val edit = JSONObject()
            .put("date", timestamp)
            .put("created_at", "2023-11-14T22:13:20.000Z")
            .put("utcOffset", 0)
            .put("eventType", "Correction Bolus")
            .put("insulin", 3.5)
            .put("notes", "Corrected dose")
        val requests = mutableListOf<TreatmentWrite>()
        val code = JournalTreatmentUploader.writeV3Treatment(edit, rapidId, write) { operation, body ->
            requests.add(operation)
            when (operation) {
                TreatmentWrite.CREATE -> {
                    assertEquals(rapidId, body.getString("identifier"))
                    assertEquals(timestamp, body.getLong("date"))
                    409
                }
                TreatmentWrite.UPDATE -> {
                    for (field in listOf("date", "created_at", "utcOffset", "_id", "identifier")) {
                        assertFalse(body.has(field))
                    }
                    assertEquals(3.5, body.getDouble("insulin"), 0.0)
                    assertEquals("Corrected dose", body.getString("notes"))
                    200
                }
            }
        }
        assertEquals(listOf(TreatmentWrite.CREATE, TreatmentWrite.UPDATE), requests)
        assertTrue(JournalTreatmentUploader.isUploadOk(code))
    }

    @Test
    fun aRefusedV3ConflictPatchLeavesTheEditUnacknowledged() {
        for (refusal in listOf(403, 409)) {
            val code = JournalTreatmentUploader.writeV3Treatment(
                JSONObject(), "jng-j-1", TreatmentWrite.CREATE
            ) { operation, _ ->
                if (operation == TreatmentWrite.CREATE) 409 else refusal
            }
            assertEquals(refusal, code)
            assertFalse(JournalTreatmentUploader.isUploadOk(code))
        }
    }

    @Test
    fun aDeleteThatNeverGotAnAnswerIsRetriedToo() {
        assertEquals(TombstoneAction.RETRY_TRANSIENT, tombstoneAction(code = -1))
        assertEquals(TombstoneAction.RETRY_TRANSIENT, tombstoneAction(code = 408))
        assertEquals(TombstoneAction.RETRY_TRANSIENT, tombstoneAction(code = 429))
        assertEquals(TombstoneAction.RETRY_TRANSIENT, tombstoneAction(code = 500))
        assertEquals(TombstoneAction.RETRY_TRANSIENT, tombstoneAction(code = 503))
    }

    // -- receive endpoint --------------------------------------------------

    @Test
    fun receivingFollowsTheConfiguredApiVersion() {
        val v1 = JournalTreatmentUploader.treatmentFetchUrl("https://ns.example.com", useV3 = false, count = 240)
        assertEquals("https://ns.example.com/api/v1/treatments.json?count=240", v1)

        val v3 = JournalTreatmentUploader.treatmentFetchUrl("https://ns.example.com", useV3 = true, count = 240)
        assertTrue(v3, v3.startsWith("https://ns.example.com/api/v3/treatments?"))
        // v3 counts with limit and has no .json suffix; sending the v1 form is what answered 401.
        assertTrue(v3, v3.contains("limit=240"))
        assertFalse(v3, v3.contains(".json"))
        assertFalse(v3, v3.contains("count="))
    }

    @Test
    fun v3ResultEnvelopeIsUnwrappedForTheImporter() {
        val body = """{"status":200,"result":[{"identifier":"a"},{"identifier":"b"}]}"""
        val array = JSONArray(JournalTreatmentUploader.treatmentsArrayBody(body, useV3 = true))
        assertEquals(2, array.length())
        assertEquals("a", array.getJSONObject(0).getString("identifier"))
    }

    @Test
    fun v1ArraysAndV3HostsAnsweringArraysBothPassThrough() {
        val array = """[{"identifier":"a"}]"""
        assertEquals(array, JournalTreatmentUploader.treatmentsArrayBody(array, useV3 = false))
        assertEquals(array, JournalTreatmentUploader.treatmentsArrayBody(array, useV3 = true))
    }

    @Test
    fun anEnvelopeWithoutResultYieldsAnEmptyArrayRatherThanAParseFailure() {
        assertEquals("[]", JournalTreatmentUploader.treatmentsArrayBody("""{"status":401}""", useV3 = true))
    }

    // -- what a refusal reports --------------------------------------------

    @Test
    fun aRefusedReadReportsThePermissionTheServerNamed() {
        // An upload-only token answers this; the sentence is the actionable part, and
        // it is what distinguishes a missing permission from wrong credentials.
        val body = """{"status":403,"message":"Missing permission api:treatments:read"}"""
        assertEquals("Missing permission api:treatments:read", JournalTreatmentUploader.serverMessage(body))
    }

    @Test
    fun theFailureNamesTheEndpointPathWithoutRepeatingTheHost() {
        assertEquals(
            "/api/v3/treatments",
            JournalTreatmentUploader.endpointPath("https://ns.example.com/api/v3/treatments?limit=240")
        )
    }

    // -- repeating failure logging -----------------------------------------

    @Test
    fun anUnchangedFailureIsLoggedOncePerInterval() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(-1, log.suppressedSince("HTTP 401", start + 1_000))
        assertEquals(-1, log.suppressedSince("HTTP 401", start + 2_000))
        // The line that finally speaks says how many it stood in for.
        assertEquals(2, log.suppressedSince("HTTP 401", start + 5 * 60_000L))
    }

    @Test
    fun aDifferentFailureIsNeverHiddenBehindTheOldOnesInterval() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(0, log.suppressedSince("HTTP 500", start + 1_000))
    }

    @Test
    fun aSuccessEndsTheEpisodeSoTheNextFailureReportsAtOnce() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(-1, log.suppressedSince("HTTP 401", start + 1_000))
        log.reset()
        assertEquals(0, log.suppressedSince("HTTP 401", start + 2_000))
    }

    @Test
    fun aClockThatMovedBackwardsDoesNotSilenceTheLogForever() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(0, log.suppressedSince("HTTP 401", start - 60_000L))
    }

    @Test
    fun aFollowerSendsOnlyToTheServerItFollows() {
        val followed = "https://luna29ru.nightscout-jino.ru"
        assertTrue(JournalTreatmentUploader.sameServer(followed, followed))
        // The native side drops an /api tail and adds the scheme; the follower keeps what was typed.
        assertTrue(JournalTreatmentUploader.sameServer(followed, "luna29ru.nightscout-jino.ru/api/v1/"))
        assertTrue(JournalTreatmentUploader.sameServer("https://Luna29ru.Nightscout-Jino.ru/", followed))
        assertFalse(JournalTreatmentUploader.sameServer("https://other.example.org", followed))
        assertFalse(JournalTreatmentUploader.sameServer("", ""))
        assertFalse(JournalTreatmentUploader.sameServer(null, followed))
    }

    // -- what documents are named --------------------------------------------

    @Test
    fun aDatedNameGivesItsTimeBack() {
        val dated = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_123L)
        assertEquals(1_700_000_000_123L, JournalTreatmentUploader.timestampOfDatedIdentifier(dated))
        val typed = JournalTreatmentUploader.typedIdentifier(dated, "Meal Bolus")
        assertEquals("$dated-mealbolus", typed)
        assertEquals(1_700_000_000_123L, JournalTreatmentUploader.timestampOfDatedIdentifier(typed))
        val local = JournalTreatmentUploader.localIdentifier(423L)
        assertEquals(null, JournalTreatmentUploader.timestampOfDatedIdentifier(local))
        assertEquals(423L, JournalTreatmentUploader.entryIdOfLocalIdentifier(local))
        assertEquals(null, JournalTreatmentUploader.entryIdOfLocalIdentifier(dated))
        assertEquals(null, JournalTreatmentUploader.entryIdOfLocalIdentifier("5f0c0c0c0c0c0c0c0c0c0c0c"))
    }

    @Test
    fun theTypedNameIsOnlyUsedWhereTheServerHasIt() {
        val dated = JournalTreatmentUploader.datedIdentifier(7L, 1_700_000_000_000L)
        val typed = JournalTreatmentUploader.typedIdentifier(dated, "Note")
        assertEquals(dated, JournalTreatmentUploader.v3Identifier(null, dated, "Note"))
        assertEquals(dated, JournalTreatmentUploader.v3Identifier(dated, dated, "Note"))
        assertEquals(typed, JournalTreatmentUploader.v3Identifier(typed, dated, "Note"))
        assertEquals(dated, JournalTreatmentUploader.v3Identifier(typed, dated, "Exercise"))
    }

    @Test
    fun anInsulinEditKeepsItsRevisionName() {
        val dated = JournalTreatmentUploader.datedIdentifier(7L, 1_700_000_000_000L)
        val basal = JournalTreatmentUploader.uploadIdentity(
            entryType = JournalEntryType.INSULIN.storageValue,
            nsRemoteId = dated,
            datedIdentifier = dated,
            eventType = "Note",
            basalNote = true,
        )
        assertEquals(NightscoutInsulinIdentity.forUpload(dated, dated, basalNote = true), basal)
        val bolus = JournalTreatmentUploader.uploadIdentity(
            entryType = JournalEntryType.INSULIN.storageValue,
            nsRemoteId = basal,
            datedIdentifier = dated,
            eventType = "Correction Bolus",
            basalNote = false,
        )
        assertEquals(NightscoutInsulinIdentity.forUpload(dated, basal, basalNote = false), bolus)
        assertTrue(
            NightscoutInsulinIdentity.parse(bolus)!!.revision >
                NightscoutInsulinIdentity.parse(basal)!!.revision
        )
        assertEquals(
            dated,
            JournalTreatmentUploader.uploadIdentity(
                entryType = JournalEntryType.CARBS.storageValue,
                nsRemoteId = "typed",
                datedIdentifier = dated,
                eventType = "Meal Bolus",
                basalNote = false,
            )
        )
    }

    @Test
    fun onlyARefusalIsKnownToHaveChangedNothing() {
        for (code in listOf(400, 401, 403, 404, NightPost.ERROR_CONFIG)) assertTrue(JournalTreatmentUploader.changedNothing(code))
        for (code in listOf(-1, 408, 500, 502, 504)) assertFalse(JournalTreatmentUploader.changedNothing(code))
    }

    @Test
    fun bearerTokenServerGuardMatchesOnlyExactOriginAndBasePath() {
        assertTrue(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/api/v3/treatments/1", "https://server-b.example.com"))
        assertTrue(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://SERVER-B.example.com/api/v3/treatments/1", "https://server-b.example.com/"))
        assertTrue(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/nightscout/api/v3/treatments/1", "https://server-b.example.com/nightscout"))
        assertTrue(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/Nightscout/api/v3/devicestatus", "https://SERVER-B.example.com/Nightscout"))
        assertFalse(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/nightscout/api/v3/treatments/1", "https://server-b.example.com/Nightscout"))
        assertFalse(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/nightscout/api/v3/treatments/1", "https://server-b.example.com"))
        assertFalse(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/api/v3/treatments/1", "https://server-b.example.com/nightscout"))
        assertFalse(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-a.example.com/api/v3/treatments/1", "https://server-b.example.com"))
        assertFalse(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com.evil/api/v3/treatments/1", "https://server-b.example.com"))
        assertFalse(tk.glucodata.NightscoutTokenGrant.urlMatchesServer("https://server-b.example.com/api/v3/treatments/1", ""))
        assertEquals(
            "https://server-b.example.com/Nightscout",
            tk.glucodata.NightscoutTokenGrant.normalizeServerUrlPreservingPathCase("HTTPS://Server-B.Example.COM/Nightscout/"),
        )
    }
}
