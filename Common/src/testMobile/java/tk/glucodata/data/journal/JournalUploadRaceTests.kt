package tk.glucodata.data.journal

import android.os.Looper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.NightPost
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Entries edited or deleted while their upload to Nightscout is on the way, run through the
 * real uploader against a stand-in for the server.
 *
 * [FakeNightscout.beforeAnswer] is the delayed response: it runs once the server has stored a
 * document and before the uploader hears so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = JournalUploadRaceTests.TestApplication::class,
    shadows = [UploadRaceNatives::class, UploadRaceNightPost::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class JournalUploadRaceTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var database: HistoryDatabase
    private lateinit var server: FakeNightscout
    private var previousApp: Applic? = null
    private val dao get() = database.journalDao()
    private val base = System.currentTimeMillis() - 60 * 60_000L

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = ApplicationProvider.getApplicationContext<TestApplication>()
        database = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        useDatabase(database)
        server = FakeNightscout()
        UploadRaceNightPost.server = server
        UploadRaceNatives.url = server.url
        UploadRaceNatives.wakes = 0
        UploadRaceNatives.useUploader = true
        resetBackoff()
    }

    @After
    fun tearDown() {
        server.close()
        useDatabase(null)
        database.close()
        Applic.app = previousApp
    }

    private fun useDatabase(value: HistoryDatabase?) {
        HistoryDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, value)
    }

    private fun resetBackoff() {
        val backoff = JournalTreatmentUploader::class.java.getDeclaredField("sendBackoff")
            .apply { isAccessible = true }
            .get(JournalTreatmentUploader) as JournalTreatmentUploader.SendBackoff
        backoff.reset()
    }

    private fun entry(id: Long = 1, amount: Float = 4f) =
        JournalEntryEntity(
            id = id,
            timestamp = base + id * 60_000L,
            sensorSerial = null,
            entryType = JournalEntryType.INSULIN.storageValue,
            title = "entry $id",
            note = null,
            amount = amount,
            glucoseValueMgDl = null,
            durationMinutes = null,
            intensity = null,
            insulinPresetId = null,
            source = JournalEntrySource.MANUAL.storageValue,
            sourceRecordId = null,
            createdAt = base + id,
            updatedAt = base + id,
        )

    private fun add(entry: JournalEntryEntity = entry()) = runBlocking { dao.upsertEntry(entry) }
    private fun row(id: Long = 1): JournalEntryEntity? = runBlocking { dao.getEntryById(id) }

    private fun edit(id: Long = 1, change: JournalEntryEntity.() -> JournalEntryEntity) = runBlocking {
        val current = dao.getEntryById(id)!!
        // Edits are stamped with the clock; a finished upload never shares their millisecond here.
        val now = maxOf(System.currentTimeMillis(), current.updatedAt + 1, (current.nsUploadedAt ?: 0L) + 1)
        dao.upsertEntry(current.change().copy(updatedAt = now))
        Unit
    }

    private fun delete(id: Long = 1) = runBlocking {
        database.withTransaction {
            dao.recordEntryDeletion(dao.getEntryById(id)!!, System.currentTimeMillis())
            dao.deleteEntryById(id)
        }
    }

    private fun upload(v3: Boolean): Boolean = JournalTreatmentUploader.uploadAll(v3)
    private fun isDue(id: Long = 1) = runBlocking { dao.getEntriesNeedingNightscoutUpload(0L).any { it.id == id } }
    private fun pendingDeletes() = runBlocking { dao.getPendingNightscoutDeletes().map { it.nsRemoteId }.toSet() }

    private fun onBothServers(test: (v3: Boolean) -> Unit) {
        for (v3 in listOf(true, false)) {
            runBlocking {
                dao.deleteAllEntries()
                dao.getPendingNightscoutDeletes().forEach { dao.clearPendingNightscoutDelete(it.entryId) }
            }
            server.reset()
            test(v3)
        }
    }

    private fun settled() {
        assertTrue("nothing left to delete: ${pendingDeletes()}", pendingDeletes().isEmpty())
    }

    @Test
    fun anAmountEditedDuringItsUploadIsSentNext() = onBothServers { v3 ->
        add()
        server.beforeAnswer = { edit { copy(amount = 2f) } }
        assertTrue(upload(v3))

        assertEquals("the server took the first revision", 4.0, server.only().getDouble("insulin"), 0.0)
        assertTrue("the correction is still due", isDue())
        assertTrue("and known to be on the server", row()!!.nsRemoteId != null && row()!!.nsUploadedAt != null)

        assertTrue(upload(v3))
        assertEquals(2.0, server.only().getDouble("insulin"), 0.0)
        assertFalse(isDue())
        settled()
    }

    @Test
    fun anUnconfirmedV1WriteIsNotImportedOverAConcurrentEdit() {
        add()
        JournalTreatmentUploader.setReceiveTreatments(true)
        server.omitV1Id = true
        server.beforeAnswer = {
            edit { copy(amount = 2f) }
            val other = JSONObject(server.only().toString())
                .put("_id", "f".repeat(24))
                .put("insulin", 6.0)
            server.documents.add(0, other)
        }

        assertTrue(upload(v3 = false))
        assertTrue(isDue())
        assertNull(row()!!.nsRemoteId)
        assertEquals(listOf(2f, 6f), runBlocking { dao.getEntries().mapNotNull { it.amount }.sorted() })
    }

    @Test
    fun aDeferredReceiveSkipsTheV1EchoWhileTheCorrectionIsRefused() {
        JournalTreatmentUploader.setReceiveTreatments(true)
        assertTrue(upload(v3 = false))
        assertEquals(1, server.v1Reads)

        add()
        server.omitV1Id = true
        server.beforeAnswer = { edit { copy(amount = 2f) } }
        assertTrue(upload(v3 = false))
        assertTrue(isDue())
        assertEquals("only the post-write ID lookup ran", 2, server.v1Reads)

        server.refuseV1Writes = true
        val receiveFloor = JournalTreatmentUploader::class.java.getDeclaredField("receiveFloor")
            .apply { isAccessible = true }
            .get(JournalTreatmentUploader) as JournalTreatmentUploader.ReceiveFloor
        val receiveInterval = Duration.ofMinutes(5)
        // The handler uses Android's clock, while the receive floor uses wall time.
        receiveFloor.recordRead("v1 ${server.url}", System.currentTimeMillis() - receiveInterval.toMillis())
        val wakesBeforeReceive = UploadRaceNatives.wakes
        shadowOf(Looper.getMainLooper()).idleFor(receiveInterval)
        assertEquals(wakesBeforeReceive + 1, UploadRaceNatives.wakes)
        assertFalse(upload(v3 = false))

        assertEquals("the deferred treatment fetch ran", 3, server.v1Reads)
        assertEquals(4.0, server.only().getDouble("insulin"), 0.0)
        assertTrue(isDue())
        assertNull(row()!!.nsRemoteId)
        assertEquals(listOf(2f), runBlocking { dao.getEntries().mapNotNull { it.amount } })
    }

    @Test
    fun followerPollsSkipTheV1EchoFromTheirSendOnlyPass() {
        val context = Applic.app
        UploadRaceNatives.useUploader = false
        NightscoutFollowerRegistry.saveConfig(context, true, server.url, "secret", useV3 = false)
        NightscoutFollowerRegistry.saveSendTreatments(context, true)
        add()
        server.omitV1Id = true
        server.beforeAnswer = {
            edit { copy(amount = 2f) }
            server.refuseV1Writes = true
        }

        val executor = JournalTreatmentUploader::class.java.getDeclaredField("followerExecutor")
            .apply { isAccessible = true }
            .get(JournalTreatmentUploader) as ExecutorService
        JournalTreatmentUploader.sendAsFollower()
        executor.submit {}.get(10, TimeUnit.SECONDS)

        assertEquals(1, server.writes)
        assertEquals("the follower send only did the ID lookup", 1, server.v1Reads)
        assertTrue(isDue())
        assertNull(row()!!.nsRemoteId)
        val batch = JSONArray(server.documents).toString()
        val sensorId = NightscoutFollowerRegistry.loadConfig(context).sensorId
        repeat(2) {
            assertEquals(0, NightscoutJournalFollowerImporter.importTreatments(sensorId, batch))
        }
        assertEquals(listOf(2f), runBlocking { dao.getEntries().mapNotNull { it.amount } })

        val otherSensorId = NightscoutFollowerRegistry.deriveSensorId("https://another.example")
        assertEquals(1, NightscoutJournalFollowerImporter.importTreatments(otherSensorId, batch))
    }

    @Test
    fun aTimeEditedDuringItsUploadReplacesTheAcceptedDocument() = onBothServers { v3 ->
        add()
        server.beforeAnswer = { edit { copy(timestamp = timestamp + 600_000L) } }
        assertTrue(upload(v3))
        assertTrue(isDue())

        assertTrue(upload(v3))
        assertEquals("one document, at the corrected time", entry().timestamp + 600_000L, server.only().getLong("date"))
        assertFalse(isDue())
        settled()
    }

    @Test
    fun anEditInTheSameMillisecondStaysDue() = onBothServers { v3 ->
        add()
        server.beforeAnswer = { runBlocking { dao.upsertEntry(row()!!.copy(amount = 2f)) } }
        assertTrue(upload(v3))
        assertTrue(isDue())
        assertTrue(upload(v3))
        assertEquals(2.0, server.only().getDouble("insulin"), 0.0)
    }

    @Test
    fun aDoseEditedToBasalDuringItsUploadBecomesANote() = onBothServers { v3 ->
        add()
        server.beforeAnswer = {
            edit { copy(insulinCurveProfileId = JournalBuiltInCurveProfile.DEGLUDEC.storageValue) }
        }
        assertTrue(upload(v3))
        assertEquals("Correction Bolus", server.only().getString("eventType"))
        assertTrue(isDue())

        assertTrue(upload(v3))
        val note = server.only()
        assertEquals("Note", note.getString("eventType"))
        assertEquals(4.0, note.getDouble("amount"), 0.0)
        assertFalse(note.has("insulin"))
        if (v3) assertTrue(NightscoutInsulinIdentity.fromTreatment(note)!!.basalNote)
        assertFalse(isDue())
        settled()
    }

    @Test
    fun anUnchangedEntryIsSentOnce() = onBothServers { v3 ->
        add()
        assertTrue(upload(v3))
        assertFalse(isDue())
        assertTrue(upload(v3))
        assertEquals(1, server.writes)
        settled()
    }

    @Test
    fun anEditMadeBehindAnotherUploadGoesOutAsItIsNow() = onBothServers { v3 ->
        add(entry(1))
        add(entry(2))
        server.beforeAnswer = { edit(2) { copy(amount = 2f) } }
        assertTrue(upload(v3))
        assertEquals(setOf(4.0, 2.0), server.documents.map { it.getDouble("insulin") }.toSet())
        assertFalse(isDue(2))
    }

    @Test
    fun theEditAsksForAnotherPass() {
        add()
        server.beforeAnswer = { edit { copy(amount = 2f) } }
        upload(v3 = true)
        assertEquals(1, UploadRaceNatives.wakes)
    }

    @Test
    fun anEntryDeletedDuringItsFirstUploadIsDeletedThere() = onBothServers { v3 ->
        add()
        server.beforeAnswer = { delete() }
        assertTrue(upload(v3))
        assertNull(row())
        assertEquals(1, pendingDeletes().size)

        upload(v3)
        assertTrue("${server.documents}", server.documents.isEmpty())
        settled()
    }

    @Test
    fun anEntryDeletedDuringAnInPlaceUpdateKeepsItsDelete() = onBothServers { v3 ->
        add()
        assertTrue(upload(v3))
        val remoteId = row()!!.nsRemoteId!!
        edit { copy(amount = 2f) }
        server.beforeAnswer = { delete() }
        assertTrue(upload(v3))
        assertEquals(setOf(remoteId), pendingDeletes())

        assertTrue(upload(v3))
        assertTrue(server.documents.isEmpty())
        settled()
    }

    @Test
    fun aDeletedEntryBehindAnotherUploadIsNeverSent() = onBothServers { v3 ->
        add(entry(1))
        add(entry(2))
        server.beforeAnswer = { delete(2) }
        assertTrue(upload(v3))
        assertEquals(1, server.writes)
        settled()
    }

    @Test
    fun clearingTheJournalDuringAnUploadQueuesTheConfirmedDocument() = onBothServers { v3 ->
        add()
        assertTrue(upload(v3))
        add(entry(2))
        add(entry(3))
        server.beforeAnswer = { runBlocking { database.deleteAllJournalEntries() } }
        assertTrue(upload(v3))
        assertEquals(2, pendingDeletes().size)
        assertEquals(2, server.writes)

        assertTrue(upload(v3))
        assertTrue(server.documents.isEmpty())
        settled()
    }

    @Test
    fun aRecreatedEntryDoesNotAcknowledgeTheDeletedEntryUpload() = onBothServers { v3 ->
        val original = entry().copy(recoveryId = "original")
        add(original)
        server.beforeAnswer = {
            delete()
            add(original.copy(amount = 6f, recoveryId = "replacement"))
        }
        assertTrue(upload(v3))
        assertNull(row()!!.nsRemoteId)
        assertTrue(isDue())
        assertEquals(1, pendingDeletes().size)

        assertTrue(upload(v3))
        assertEquals(6.0, server.only().getDouble("insulin"), 0.0)
        assertFalse(isDue())
        settled()
    }

    @Test
    fun aSecondDocumentDoesNotOverwriteTheExistingTombstone() {
        add()
        assertTrue(upload(v3 = true))
        val oldId = row()!!.nsRemoteId!!
        edit { copy(timestamp = timestamp + 600_000L) }
        server.beforeAnswer = { delete() }
        assertTrue(upload(v3 = true))

        assertNull(row())
        assertEquals(2, server.documents.size)
        assertEquals(setOf(oldId), pendingDeletes())
    }

    @Test
    fun staleCopyCleanupDoesNotOverwriteAConcurrentDeletion() {
        add()
        assertTrue(upload(v3 = true))
        val oldId = row()!!.nsRemoteId!!
        edit { copy(timestamp = timestamp + 600_000L) }
        val newId = JournalTreatmentUploader.datedIdentifier(row()!!.id, row()!!.timestamp)
        server.refuseDeletes = true
        server.beforeDeleteAnswer = { delete() }
        assertTrue(upload(v3 = true))

        assertNull(row())
        assertTrue(oldId != newId)
        assertEquals(setOf(newId), pendingDeletes())
    }

    @Test
    fun aV1LookupWithoutAReturnedIdDoesNotAuthorizeACompensatingDelete() {
        add()
        server.omitV1Id = true
        server.beforeAnswer = { delete() }
        assertTrue(upload(v3 = false))

        assertNull(row())
        assertEquals(1, server.documents.size)
        settled()
    }
}

/**
 * The parts of Nightscout's treatments API the uploader depends on: v3 names documents by
 * identifier and refuses a changed date or eventType; v1 gives them an `_id`, replaces by
 * identifier.
 */
class FakeNightscout {
    val documents = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    var beforeAnswer: () -> Unit = {}
    var beforeDeleteAnswer: () -> Unit = {}
    var refuseDeletes = false
    var omitV1Id = false
    @Volatile var refuseV1Writes = false
    @Volatile var v1Reads = 0
    var writes = 0
    var lastBody = ""
    private var nextId = 1

    private val socket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val url = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching { client.use { serveV1(it.getInputStream(), it.getOutputStream()) } }
            }
        }
    }

    fun close() = socket.close()

    fun reset() {
        documents.clear()
        beforeAnswer = {}
        beforeDeleteAnswer = {}
        refuseDeletes = false
        omitV1Id = false
        refuseV1Writes = false
        v1Reads = 0
        writes = 0
    }

    fun only(): JSONObject = documents.single()

    private fun answering() {
        writes++
        val once = beforeAnswer
        beforeAnswer = {}
        once()
    }

    private fun refuse(code: Int, message: String): Int {
        lastBody = JSONObject().put("status", code).put("message", message).toString()
        return code
    }

    fun v3Write(url: String, body: ByteArray, patch: Boolean): Int {
        val document = JSONObject(String(body))
        val identifier = if (patch) url.substringAfterLast('/') else document.getString("identifier")
        val stored = documents.firstOrNull { it.optString("identifier") == identifier }
        if (patch && stored == null) return refuse(404, "Not found")
        if (!patch && stored != null) return refuse(409, "Identifier already exists")
        for (field in listOf("date", "eventType", "app", "utcOffset", "isValid", "identifier")) {
            if (stored != null && document.has(field) && document.get(field).toString() != stored.get(field).toString()) {
                return refuse(400, "Field $field cannot be modified by the client")
            }
        }
        if (patch) {
            document.keys().forEach { stored!!.put(it, document.get(it)) }
        } else {
            documents += document
        }
        answering()
        return 200
    }

    fun delete(url: String): Int {
        val id = URLDecoder.decode(url.substringAfter("/treatments/").substringBefore('?'), "UTF-8")
        val once = beforeDeleteAnswer
        beforeDeleteAnswer = {}
        once()
        if (refuseDeletes) return refuse(403, "Missing permission api:treatments:delete")
        val v3 = "/api/v3/" in url
        val removed = documents.removeAll { (v3 && it.optString("identifier") == id) || it.optString("_id") == id }
        return if (removed || !v3) 200 else 404
    }

    private fun serveV1(input: InputStream, output: java.io.OutputStream) {
        fun line(): String = buildString {
            while (true) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                if (c != '\r'.code) append(c.toChar())
            }
        }
        val method = line().substringBefore(' ')
        var length = 0
        while (true) {
            val header = line().ifEmpty { break }
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
        }
        val body = ByteArray(length).also { var read = 0; while (read < length) read += input.read(it, read, length - read) }
        val (code, answer) = if (method == "POST") {
            if (refuseV1Writes) 403 to """{"message":"write refused"}""" else v1Write(JSONObject(String(body)))
        } else {
            v1Reads++
            200 to JSONArray(documents).toString()
        }
        val bytes = answer.toByteArray()
        output.write("HTTP/1.1 $code X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
        output.flush()
    }

    private fun v1Write(document: JSONObject): Pair<Int, String> {
        val stored = documents.firstOrNull { it.optString("identifier") == document.optString("identifier") }
        val answer = JSONObject(document.toString())
        document.put("_id", stored?.getString("_id") ?: (nextId++).toString(16).padStart(24, '0'))
        if (!omitV1Id) answer.put("_id", document.getString("_id"))
        if (stored != null) documents.remove(stored)
        documents += document
        answering()
        return 200 to JSONArray().put(answer).toString()
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class UploadRaceNatives {
    companion object {
        var url = ""
        var wakes = 0
        var useUploader = true

        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun getpostTreatments(): Boolean = true
        @JvmStatic @Implementation fun getuseuploader(): Boolean = useUploader
        @JvmStatic @Implementation fun getnightuploadurl(): String = url
        @JvmStatic @Implementation fun getnightuploadsecret(): String = "secret"
        @JvmStatic @Implementation fun waketreatments() { wakes++ }
    }
}

@Implements(value = NightPost::class, callThroughByDefault = false)
class UploadRaceNightPost {
    companion object {
        lateinit var server: FakeNightscout

        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation
        fun upload(httpurl: String, postdata: ByteArray, secret: String?, put: Boolean): Int =
            server.v3Write(httpurl, postdata, patch = false)
        @JvmStatic @Implementation
        fun uploadPatch(httpurl: String, postdata: ByteArray, secret: String?): Int =
            server.v3Write(httpurl, postdata, patch = true)
        @JvmStatic @Implementation fun deleteUrlCode(urlstring: String, secret: String?): Int = server.delete(urlstring)
        @JvmStatic @Implementation fun deleteUrl(urlstring: String, secret: String?): Boolean =
            server.delete(urlstring) in 200..299
        @JvmStatic @Implementation fun getLastPrimaryResponseBody(): String = server.lastBody
    }
}
