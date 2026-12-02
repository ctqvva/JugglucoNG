package tk.glucodata.data.journal

import android.os.Handler
import android.os.Looper
import androidx.annotation.Keep
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.Applic
import tk.glucodata.JournalTreatmentUploadBridge
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.NightPost
import tk.glucodata.NightscoutUploadWake
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry
import tk.glucodata.ui.util.GlucoseFormatter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends Kotlin Journal entries to Nightscout as treatments. Replaces the legacy C++
 * uploadtreatments() path that pulled
 * from Numdata. Invoked from the native upload loop via NightPost.
 *
 * Sync state is tracked per-row on JournalEntryEntity (nsUploadedAt, nsRemoteId);
 * deletes are queued in journal_pending_deletes so they survive process death.
 */
@Keep
object JournalTreatmentUploader : JournalTreatmentUploadBridge {
    private const val LOG_ID = "JournalTreatmentUploader"
    private const val ID_PREFIX = "jng-j-"
    private const val LOOKBACK_MILLIS = 30L * 24 * 60 * 60 * 1000  // mirrors C++ nighttimeback (30 days)
    private const val PREFS_NAME = "tk.glucodata_preferences"
    private const val PREF_RECEIVE_TREATMENTS = "nightscout_receive_treatments"
    private const val PREF_SEND_LONG_INSULIN = "nightscout_send_long_insulin"
    private const val TREATMENT_FETCH_COUNT = 240
    private const val ERROR_INVALID_URL = -2
    private const val SEND_BACKOFF_FIRST_MILLIS = 60_000L
    private const val SEND_BACKOFF_MAX_MILLIS = 30L * 60_000L
    private const val RECEIVE_ERROR_LOG_INTERVAL_MILLIS = 5L * 60 * 1000
    private const val RECEIVE_MIN_INTERVAL_MILLIS = 5L * 60 * 1000

    /**
     * Refused deletes the tombstone survives before it is dropped. A document Nightscout
     * will never let us delete (a token without `api:treatments:delete` answers 403 forever)
     * must not stay queued for the rest of the install's life.
     */
    internal const val MAX_DELETE_ATTEMPTS = 20

    internal enum class TombstoneAction { CLEAR, RETRY, GIVE_UP }

    private data class UploadResult(
        val code: Int,
        val remoteId: String? = null,
        /** What the server said when it refused, so a 403 can name the missing permission. */
        val message: String = "",
        /** A v1 lookup by local identifier can find an older document or another install's. */
        val confirmedRemoteId: String? = remoteId,
    )

    /**
     * The server's own words when it has any. A refusal says which permission is missing
     * ("Missing permission api:treatments:update" on a role that may create but not change,
     * "...:read" on an upload-only token), and that sentence is the whole difference between
     * an actionable failure and a bare status code.
     */
    internal fun serverMessage(body: String): String {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return trimmed.take(160)
        val message = runCatching {
            JSONObject(trimmed).let { it.optNonBlank("message") ?: it.optNonBlank("description") }
        }.getOrNull()
        return message ?: trimmed.take(160)
    }

    private fun JSONObject.optNonBlank(key: String): String? =
        optString(key).trim().takeIf { it.isNotEmpty() }

    /** "code" alone, or "code: what the server said" when it said anything. */
    internal fun failureText(code: Int, message: String): String =
        if (message.isBlank()) code.toString() else "$code: $message"

    /**
     * The rule of the re-upload path: a failed write must never leave the server with less
     * data than it had. An edited entry used to go out as delete-then-POST; when the POST was
     * refused (a token without api:treatments:update answers 403) the delete had already gone
     * through, and the entry was not stale on Nightscout but gone. So the new document is
     * written first, and only once it has been accepted is the old copy surplus -- and only
     * when it is a different document. On v3 a mutable edit keeps the identifier and updates
     * the document in place. On v1 the server answers with the _id it stored under.
     */
    internal enum class OldCopyAction { KEEP, DELETE }

    /** Whether a v3 write creates a document or changes one the server already holds. */
    internal enum class TreatmentWrite { CREATE, UPDATE }

    /** The date is part of the identifier because Nightscout v3 locks it on creation. */
    internal fun datedIdentifier(entryId: Long, timestampMillis: Long): String =
        ID_PREFIX + entryId.toString(16) + "-" + timestampMillis.toString(16)

    /**
     * An update only where the server already holds this exact document; anything else is a
     * create. Entries written before the time was part of the name land here too, once each:
     * they are created afresh under the new name and their old copy is then removed.
     */
    internal fun treatmentWrite(nsRemoteId: String?, identifier: String): TreatmentWrite =
        if (nsRemoteId != null && nsRemoteId == identifier) TreatmentWrite.UPDATE else TreatmentWrite.CREATE

    internal fun oldCopyAction(oldRemoteId: String?, acceptedRemoteId: String?): OldCopyAction =
        if (oldRemoteId == null || oldRemoteId == acceptedRemoteId) OldCopyAction.KEEP else OldCopyAction.DELETE

    private fun JournalEntryEntity.isSameEntryAs(other: JournalEntryEntity): Boolean =
        if (recoveryId != null && other.recoveryId != null) recoveryId == other.recoveryId
        else createdAt == other.createdAt

    /**
     * Holds off a re-attempt of an entry that just failed. The uploader is woken by every
     * journal change and the trace showed the same refused entry knocking three times in
     * twelve seconds; a refusing server does not change its mind that fast. The hold doubles
     * from [firstDelayMillis] up to [maxDelayMillis] while the same entry keeps failing, and
     * ends with the next accepted write. Per entry, so a new entry behind it is not held for
     * an old one's sins -- though the loop still stops at the first failure, as it always has.
     */
    internal class SendBackoff(private val firstDelayMillis: Long, private val maxDelayMillis: Long) {
        private var entryId: Long? = null
        private var delayMillis = 0L
        private var notBeforeMillis = 0L

        /** True while the entry's last failure is still cooling off. */
        fun shouldHold(entryId: Long, nowMillis: Long): Boolean {
            if (entryId != this.entryId) return false
            // A clock that jumped back must not hold the entry for longer than one delay.
            return nowMillis < notBeforeMillis && nowMillis >= notBeforeMillis - delayMillis
        }

        fun recordFailure(entryId: Long, nowMillis: Long) {
            delayMillis = if (entryId == this.entryId && delayMillis > 0L) {
                minOf(delayMillis * 2, maxDelayMillis)
            } else {
                firstDelayMillis
            }
            this.entryId = entryId
            notBeforeMillis = nowMillis + delayMillis
        }

        /** An accepted write ends the episode. */
        fun reset() {
            entryId = null
            delayMillis = 0L
            notBeforeMillis = 0L
        }
    }

    private val sendBackoff = SendBackoff(SEND_BACKOFF_FIRST_MILLIS, SEND_BACKOFF_MAX_MILLIS)
    /** True only when the server actually removed the document for us. */
    internal fun isDeleteAccepted(code: Int): Boolean =
        code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_NO_CONTENT

    /**
     * What to do with a tombstone after a delete answered [code]. 404/410 count as done:
     * the document we wanted gone is gone, and the old code kept retrying those forever.
     */
    internal fun tombstoneAction(code: Int, attemptsSoFar: Int): TombstoneAction = when (code) {
        HttpURLConnection.HTTP_OK,
        HttpURLConnection.HTTP_NO_CONTENT,
        HttpURLConnection.HTTP_NOT_FOUND,
        HttpURLConnection.HTTP_GONE -> TombstoneAction.CLEAR
        else -> if (attemptsSoFar + 1 >= MAX_DELETE_ATTEMPTS) {
            TombstoneAction.GIVE_UP
        } else {
            TombstoneAction.RETRY
        }
    }

    /**
     * Keeps an unchanged, repeating failure to one line per interval. The sync retries far
     * faster than a stuck server recovers, and the identical line every few seconds is what
     * made the trace unreadable while a Nightscout receive failure was being diagnosed.
     */
    internal class RepeatedErrorLog(private val intervalMillis: Long) {
        private var lastMessage: String? = null
        private var lastLoggedAt = 0L
        private var suppressed = 0

        /**
         * @return how many repeats were swallowed since the last line, or -1 to stay silent.
         *         A changed message always speaks, so a new failure is never hidden behind an
         *         old one's interval.
         */
        fun suppressedSince(message: String, nowMillis: Long): Int {
            val elapsed = nowMillis - lastLoggedAt
            val due = message != lastMessage || lastLoggedAt == 0L ||
                elapsed >= intervalMillis || elapsed < 0
            if (!due) {
                suppressed++
                return -1
            }
            val repeats = if (message == lastMessage) suppressed else 0
            lastMessage = message
            lastLoggedAt = nowMillis
            suppressed = 0
            return repeats
        }

        /** A success ends the episode, so the next failure reports immediately. */
        fun reset() {
            lastMessage = null
            lastLoggedAt = 0L
            suppressed = 0
        }
    }

    private val receiveErrorLog = RepeatedErrorLog(RECEIVE_ERROR_LOG_INTERVAL_MILLIS)

    /**
     * Lower bound on how often treatments are read back. The read is the newest 240 documents
     * every time (a few hundred KB on a busy site), and it runs on every treatment pass, so
     * anything that makes passes frequent multiplies it directly: the receive/wake loop did
     * about one pass every two seconds, tens of MB in ten minutes. Nightscout gives no way to
     * ask only for what changed that covers v1-written documents (they carry no srvModified,
     * so v3 history misses them, and a created_at window misses back-dated entries), so the
     * rate is what gets bounded. A pass inside the interval is not dropped: one wake is
     * booked for when the interval ends, so a remote change still arrives without waiting
     * for the next local edit.
     *
     * Keyed by server and API version, so pointing the app at a different site reads it at once.
     */
    internal class ReceiveFloor(private val intervalMillis: Long) {
        private var lastKey: String? = null
        private var lastReadAt = 0L

        /** 0 when a read may go now, otherwise how long until it may. */
        fun waitMillis(key: String, nowMillis: Long): Long {
            if (key != lastKey || lastReadAt == 0L) return 0L
            val elapsed = nowMillis - lastReadAt
            if (elapsed < 0 || elapsed >= intervalMillis) return 0L
            return intervalMillis - elapsed
        }

        /** Only a read that succeeded starts the interval; a failure is the native backoff's. */
        fun recordRead(key: String, nowMillis: Long) {
            lastKey = key
            lastReadAt = nowMillis
        }
    }

    private val receiveFloor = ReceiveFloor(RECEIVE_MIN_INTERVAL_MILLIS)
    private val deferredReceiveBooked = AtomicBoolean(false)

    private fun bookDeferredReceive(delayMillis: Long) {
        if (!deferredReceiveBooked.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).postDelayed({
            deferredReceiveBooked.set(false)
            runCatching { Natives.waketreatments() }
                .onFailure { Log.e(LOG_ID, "deferred receive wake failed: ${Log.stackline(it)}") }
        }, delayMillis)
    }

    /** Path only: the host is already known and repeating it just crowds the line. */
    internal fun endpointPath(endpoint: String): String =
        runCatching { URL(endpoint).path }.getOrNull()?.takeIf { it.isNotBlank() } ?: endpoint

    internal fun isUploadOk(code: Int): Boolean =
        code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_CREATED

    /**
     * One pass at a time, whichever side asked. Two at once would both read the same pending
     * rows and post each of them twice.
     */
    private val passLock = Mutex()

    @Keep
    override fun uploadAll(useV3: Boolean): Boolean = runBlocking {
        try {
            passLock.withLock {
                // Both switches are journal options, hidden while the journal is off.
                val journal = tk.glucodata.JournalEnabled.isOn(Applic.app)
                uploadInternal(useV3, journal && Natives.getpostTreatments(), journal && getReceiveTreatments())
            }
        } catch (th: Throwable) {
            Log.e(LOG_ID, "uploadAll failed: ${Log.stackline(th)}")
            false
        }
    }

    private val followerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NightscoutFollowerTreatments").apply { isDaemon = true }
    }
    private val followerPassQueued = AtomicBoolean(false)

    /**
     * A follower's send pass. Follow mode runs no native uploader, so this has its own thread;
     * a failure is retried by the next follower poll, and [sendBackoff] still keeps a refused
     * entry from being knocked on every time. Send only: the follower already reads the
     * server's treatments on every poll, and reading them a second time here would be waste.
     */
    @Keep
    override fun sendAsFollower() {
        if (!followerPassQueued.compareAndSet(false, true)) return
        followerExecutor.execute {
            followerPassQueued.set(false)
            try {
                runBlocking { passLock.withLock { sendAsFollowerLocked() } }
            } catch (th: Throwable) {
                Log.e(LOG_ID, "sendAsFollower failed: ${Log.stackline(th)}")
            }
        }
    }

    private suspend fun sendAsFollowerLocked() {
        if (!tk.glucodata.NightscoutUploadWake.followerSendsTreatments()) return
        if (!tk.glucodata.JournalEnabled.isOn(Applic.app)) return
        val config = NightscoutFollowerRegistry.loadConfig(Applic.app)
        // The v3 write path authenticates with the uploader's URL and secret. The settings
        // screen keeps them the same as the follower's; if something else changed one, do not
        // post this phone's entries to a server it is not following.
        val uploaderSecret = Natives.getnightuploadsecret().orEmpty().trim()
        if (!sameServer(Natives.getnightuploadurl(), config.url) || uploaderSecret != config.secret.trim()) {
            Log.e(LOG_ID, "follower send skipped: uploader server settings differ from the followed server")
            return
        }
        NightscoutJournalFollowerImporter.followerSendLock.withLock {
            uploadInternal(config.useV3, sendEnabled = true, receiveEnabled = false)
        }
    }

    @Keep
    override fun getReceiveTreatments(): Boolean =
        Applic.app.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .getBoolean(PREF_RECEIVE_TREATMENTS, false)

    @JvmStatic
    @Keep
    fun setReceiveTreatments(enabled: Boolean) {
        Applic.app.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_RECEIVE_TREATMENTS, enabled)
            .apply()
    }

    @JvmStatic
    @Keep
    fun getSendLongInsulin(): Boolean =
        Applic.app.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .getBoolean(PREF_SEND_LONG_INSULIN, true)

    @JvmStatic
    @Keep
    fun setSendLongInsulin(enabled: Boolean) {
        Applic.app.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_SEND_LONG_INSULIN, enabled)
            .apply()
    }

    /** The native side drops an "/api/..." tail the follower keeps; neither cares about case. */
    internal fun sameServer(uploaderUrl: String?, followedUrl: String?): Boolean {
        fun key(url: String?) = NightscoutFollowerRegistry.normalizeUrl(url)
            .substringBefore("/api/")
            .trimEnd('/')
            .lowercase(Locale.US)
        val uploader = key(uploaderUrl)
        return uploader.isNotEmpty() && uploader == key(followedUrl)
    }

    private suspend fun uploadInternal(useV3: Boolean, sendEnabled: Boolean, receiveEnabled: Boolean): Boolean {
        val sendLongInsulin = getSendLongInsulin()
        if (!sendEnabled && !receiveEnabled) return true
        val useMmol = GlucoseFormatter.isMmolApp()
        val baseUrl = Natives.getnightuploadurl()?.takeIf { it.isNotBlank() } ?: return true
        val secretHashed = if (useV3) null else hashedSecret(Natives.getnightuploadsecret())
        val rawSecret = Natives.getnightuploadsecret().orEmpty()
        val database = HistoryDatabase.getInstance(Applic.app)
        val dao = database.journalDao()
        val presetCache = HashMap<Long, JournalInsulinPresetEntity?>()
        val foodCache = HashMap<Long, JournalFoodEntity?>()
        var uploadOk = true
        var acceptedDocument = false
        var deleteFailureCode: Int? = null
        var uploadFailureCode: Int? = null
        var followUpNeeded = false
        val unconfirmedV1Writes = mutableListOf<JSONObject>()

        // Deletes and creates are independent, so a refused delete must not cost us the
        // pending entries: it used to break out of the whole run and, since the tombstone
        // was never cleared, wedge every later cycle at the same document (issue #191).
        if (sendEnabled) {
            for (tomb in dao.getPendingNightscoutDeletes()) {
                // An edit can restore the identifier of a copy whose deletion was queued.
                if (dao.clearReusedNightscoutDelete(tomb.entryId, tomb.nsRemoteId) > 0) {
                    continue
                }
                val deleteRemoteId = resolveDeleteRemoteId(baseUrl, rawSecret, tomb.nsRemoteId, useV3)
                val deleteUrl = treatmentDeleteUrl(baseUrl, deleteRemoteId, useV3)
                val code = NightPost.deleteUrlCode(deleteUrl, secretHashed)
                val attempts = tomb.attempts + 1
                when (tombstoneAction(code, tomb.attempts)) {
                    TombstoneAction.CLEAR -> {
                        dao.clearPendingNightscoutDelete(tomb.entryId)
                        // A 404 also clears the tombstone, but it is not proof that the
                        // server took anything from us, so it must not move "last sent".
                        if (isDeleteAccepted(code)) acceptedDocument = true
                    }
                    TombstoneAction.RETRY -> {
                        Log.e(
                            LOG_ID,
                            "tombstone delete failed for entryId=${tomb.entryId} " +
                                "remoteId=$deleteRemoteId code=$code attempt=$attempts"
                        )
                        dao.recordFailedNightscoutDelete(tomb.entryId, attempts, System.currentTimeMillis())
                        deleteFailureCode = code
                    }
                    TombstoneAction.GIVE_UP -> {
                        Log.e(
                            LOG_ID,
                            "giving up on tombstone entryId=${tomb.entryId} remoteId=$deleteRemoteId " +
                                "after $attempts refused deletes (last code=$code); dropping it"
                        )
                        dao.clearPendingNightscoutDelete(tomb.entryId)
                        deleteFailureCode = code
                    }
                }
            }
        }

        val sinceMillis = System.currentTimeMillis() - LOOKBACK_MILLIS
        if (sendEnabled) {
            val pending = dao.getEntriesNeedingNightscoutUpload(sinceMillis)
            for (candidate in pending) {
                val entry = dao.getEntryById(candidate.id) ?: continue
                if (!entry.isSameEntryAs(candidate) || entry.timestamp < sinceMillis ||
                    entry.nsUploadedAt?.let { it >= entry.updatedAt } == true
                ) continue
                if (!isSendableType(entry.entryType)) continue
                if (isExternalMirrorSource(entry.source)) continue

                val preset = entry.insulinPresetId?.let { id ->
                    presetCache.getOrPut(id) { dao.getInsulinPresetById(id) }
                }
                if (!shouldUploadTreatment(entry.entryType, preset, sendLongInsulin, entry.insulinCurveProfileId)) continue

                if (sendBackoff.shouldHold(entry.id, System.currentTimeMillis())) {
                    // Same entry, same refusal a moment ago: reported then, not again now.
                    uploadOk = false
                    break
                }

                val food = entry.foodId?.let { id ->
                    foodCache.getOrPut(id) { dao.getFoodById(id) }
                }
                val json = JournalTreatmentTransfer.buildNightscoutTreatmentJson(
                    entry = entry,
                    preset = preset,
                    food = food,
                    useMmol = useMmol
                ) ?: continue
                val localIdentifier = ID_PREFIX + entry.id.toString(16)
                val remoteId = when {
                    !useV3 -> localIdentifier
                    entry.entryType == JournalEntryType.INSULIN.storageValue -> NightscoutInsulinIdentity.forUpload(
                        datedIdentifier(entry.id, entry.timestamp),
                        entry.nsRemoteId,
                        json.optBoolean("isBasalInsulin")
                    )
                    else -> datedIdentifier(entry.id, entry.timestamp)
                }
                val result = if (useV3) {
                    val write = treatmentWrite(entry.nsRemoteId, remoteId)
                    uploadV3Treatment(baseUrl, json, secretHashed, remoteId, write)
                } else {
                    json.put("identifier", localIdentifier)
                    postV1Treatment(baseUrl, rawSecret, json, localIdentifier, entry.timestamp, entry.nsRemoteId)
                }
                val now = System.currentTimeMillis()
                if (!isUploadOk(result.code)) {
                    Log.e(LOG_ID, "upload failed entry id=${entry.id} code=${failureText(result.code, result.message)}")
                    sendBackoff.recordFailure(entry.id, now)
                    uploadFailureCode = result.code
                    uploadOk = false
                    break
                }
                sendBackoff.reset()
                val acceptedRemoteId = result.remoteId ?: remoteId
                acceptedDocument = true
                val canCleanOldCopy = database.withTransaction {
                    val current = dao.getEntryById(entry.id)
                    if (current == null || !current.isSameEntryAs(entry)) {
                        val documentId = result.confirmedRemoteId
                        if (documentId == null) {
                            Log.w(LOG_ID, "entry id=${entry.id} deleted during upload with no confirmed remote ID")
                        } else {
                            val tombstone = JournalPendingDeleteEntity(entry.id, documentId, now)
                            if (dao.enqueuePendingNightscoutDeleteIfAbsent(tombstone) == -1L) {
                                Log.w(LOG_ID, "entry id=${entry.id} already has a queued Nightscout delete")
                            }
                            followUpNeeded = true
                        }
                        return@withTransaction false
                    }
                    // Two edits can share updatedAt. Compare the row apart from sync metadata.
                    val unchanged = entry.copy(
                        nsUploadedAt = current.nsUploadedAt,
                        nsRemoteId = current.nsRemoteId,
                        lvUploadedAt = current.lvUploadedAt,
                    ) == current
                    val uploadedAt = if (unchanged) now else minOf(entry.updatedAt, current.updatedAt - 1)
                    val storedId = if (unchanged) acceptedRemoteId else result.confirmedRemoteId ?: current.nsRemoteId
                    dao.markEntryUploadedToNightscout(entry.id, storedId, uploadedAt)
                    if (!unchanged) {
                        followUpNeeded = true
                        if (receiveEnabled && result.confirmedRemoteId == null) unconfirmedV1Writes.add(json)
                    }
                    unchanged || result.confirmedRemoteId != null
                }
                if (canCleanOldCopy && oldCopyAction(entry.nsRemoteId, acceptedRemoteId) == OldCopyAction.DELETE) {
                    val oldRemoteId = entry.nsRemoteId!!
                    if (!NightPost.deleteUrl(treatmentDeleteUrl(baseUrl, oldRemoteId, useV3), secretHashed)) {
                        // The new document is on the server; the stale one is a duplicate, not a
                        // loss. It is queued with the deletes so the next cycle tries again.
                        Log.e(
                            LOG_ID,
                            "old copy of entry id=${entry.id} remoteId=$oldRemoteId not deleted: " +
                                serverMessage(NightPost.getLastPrimaryResponseBody()) + "; queued"
                        )
                        val tombstone = JournalPendingDeleteEntity(entry.id, oldRemoteId, now)
                        database.withTransaction {
                            // A concurrent local deletion may already have queued the new copy.
                            if (dao.getEntryById(entry.id)?.isSameEntryAs(entry) == true) {
                                dao.enqueuePendingNightscoutDelete(tombstone)
                            } else {
                                dao.enqueuePendingNightscoutDeleteIfAbsent(tombstone)
                            }
                        }
                    }
                }
            }
        }
        if (followUpNeeded) NightscoutUploadWake.afterJournalChange()

        if (sendEnabled) {
            recordSendStatus(uploadFailureCode, deleteFailureCode, acceptedDocument)
        }

        val receiveOk = if (receiveEnabled) {
            receiveRemoteTreatments(baseUrl, rawSecret, useV3, unconfirmedV1Writes)
        } else {
            true
        }
        // A refused delete is deliberately not folded in here. Returning false makes the native
        // loop back off and skip the IOB device status, which is exactly the collateral damage
        // this path used to cause; the tombstone is retried on the next cycle either way.
        return uploadOk && receiveOk
    }

    /**
     * Publishes the outcome of one send cycle so the settings screen can show a treatment
     * path that has been failing while the native entries uploader kept reporting HTTP 200.
     */
    private fun recordSendStatus(
        uploadFailureCode: Int?,
        deleteFailureCode: Int?,
        acceptedDocument: Boolean
    ) {
        val now = System.currentTimeMillis()
        when {
            uploadFailureCode != null ->
                JournalSyncStatus.recordFailure(now, uploadFailureCode, JournalSyncFailure.UPLOAD)
            deleteFailureCode != null ->
                JournalSyncStatus.recordFailure(now, deleteFailureCode, JournalSyncFailure.DELETE)
            else -> JournalSyncStatus.recordSuccess(now, acceptedDocument)
        }
    }

    private fun isSendableType(entryType: String): Boolean {
        val type = JournalEntryType.fromStorage(entryType)
        return type == JournalEntryType.INSULIN ||
            type == JournalEntryType.CARBS ||
            type == JournalEntryType.FINGERSTICK ||
            type == JournalEntryType.ACTIVITY ||
            type == JournalEntryType.NOTE
    }

    internal fun shouldUploadTreatment(
        entryType: String,
        preset: JournalInsulinPresetEntity?,
        sendLongInsulin: Boolean,
        recordedProfile: String? = null
    ): Boolean {
        if (sendLongInsulin || JournalEntryType.fromStorage(entryType) != JournalEntryType.INSULIN) {
            return true
        }
        return !JournalTreatmentTransfer.isNightscoutBasalInjection(recordedProfile, preset)
    }

    internal fun isExternalMirrorSource(source: String): Boolean {
        return source == JournalEntrySource.AAPS.storageValue ||
            source == JournalEntrySource.NIGHTSCOUT.storageValue ||
            source == JournalEntrySource.API.storageValue ||
            source == JournalEntrySource.CLONE.storageValue ||
            source == JournalEntrySource.CLONE_LOCAL_ICE.storageValue ||
            source == JournalEntrySource.CLONE_TURN.storageValue
    }

    private fun treatmentPostUrl(baseUrl: String, useV3: Boolean): String =
        baseUrl + if (useV3) "/api/v3/treatments" else "/api/v1/treatments"

    /**
     * Read URL for treatments. The v1 form is a bare array under a .json suffix counted by
     * `count`; v3 has neither, and limits with `limit` while sorting newest first, so the two
     * cannot share one string. Sending the v1 form to a v3 setup answers 401, which reads as a
     * server permission problem rather than a client using the wrong API.
     */
    internal fun treatmentFetchUrl(baseUrl: String, useV3: Boolean, count: Int = TREATMENT_FETCH_COUNT): String =
        if (useV3) {
            "$baseUrl/api/v3/treatments?sort%24desc=date&limit=$count&fields=_all"
        } else {
            "$baseUrl/api/v1/treatments.json?count=$count"
        }

    /**
     * v1 answers with the document array itself, v3 wraps it in {status, result}. Everything
     * downstream parses an array, so the envelope is peeled here rather than in the importer.
     * A body that is already an array is passed through, so a v3 host that answers the v1 shape
     * still imports.
     */
    internal fun treatmentsArrayBody(body: String, useV3: Boolean): String {
        val trimmed = body.trim()
        if (!useV3 || trimmed.startsWith("[")) return trimmed
        if (!trimmed.startsWith("{")) return trimmed
        return runCatching { JSONObject(trimmed).optJSONArray("result")?.toString() }
            .getOrNull()
            ?: "[]"
    }

    /**
     * API v3 deletes are soft by default. That is invisible to v3 searches, but Nightscout's
     * legacy v1 treatment reads can still return the invalid document and show the stale copy
     * in the web UI. These deletes represent an explicit local deletion or a copy superseded by
     * a successful write, so remove the v3 document permanently after the safety checks above.
     */
    internal fun treatmentDeleteUrl(baseUrl: String, remoteId: String, useV3: Boolean): String =
        baseUrl + if (useV3) {
            "/api/v3/treatments/$remoteId?permanent=true"
        } else {
            "/api/v1/treatments/$remoteId"
        }

    private fun uploadV3Treatment(
        baseUrl: String,
        json: JSONObject,
        secretHashed: String?,
        remoteId: String,
        write: TreatmentWrite
    ): UploadResult {
        val code = writeV3Treatment(json, remoteId, write) { operation, body ->
            val url = treatmentWriteUrl(baseUrl, remoteId, operation)
            val payload = body.toString().toByteArray(Charsets.UTF_8)
            when (operation) {
                TreatmentWrite.CREATE -> NightPost.upload(url, payload, secretHashed, false)
                TreatmentWrite.UPDATE -> NightPost.uploadPatch(url, payload, secretHashed)
            }
        }
        val message = if (isUploadOk(code)) "" else serverMessage(NightPost.getLastPrimaryResponseBody())
        return UploadResult(code = code, remoteId = remoteId, message = message)
    }

    internal fun writeV3Treatment(
        json: JSONObject,
        remoteId: String,
        write: TreatmentWrite,
        send: (TreatmentWrite, JSONObject) -> Int
    ): Int {
        if (write == TreatmentWrite.CREATE) {
            val code = send(write, json.put("_id", remoteId).put("identifier", remoteId))
            if (code != HttpURLConnection.HTTP_CONFLICT) return code
            // The identifier can belong to a surviving copy after a failed delete.
            // A conflict alone gives no confirmation that this edit was saved.
        }
        return send(TreatmentWrite.UPDATE, JournalTreatmentTransfer.stripImmutableForUpdate(json))
    }

    internal fun treatmentWriteUrl(baseUrl: String, remoteId: String, write: TreatmentWrite): String =
        if (write == TreatmentWrite.UPDATE) "$baseUrl/api/v3/treatments/$remoteId" else treatmentPostUrl(baseUrl, true)

    private fun postV1Treatment(
        baseUrl: String,
        secret: String,
        json: JSONObject,
        localIdentifier: String,
        timestamp: Long,
        previousRemoteId: String?
    ): UploadResult {
        val normalized = NightscoutFollowerRegistry.normalizeUrl(baseUrl)
        if (normalized.isBlank()) return UploadResult(ERROR_INVALID_URL)
        val endpoint = "$normalized/api/v1/treatments"
        val postData = json.toString().toByteArray(Charsets.UTF_8)
        Log.i(LOG_ID, "postV1Treatment($endpoint,#${postData.size})")
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Content-Length", postData.size.toString())
            setRequestProperty("User-Agent", "JugglucoNG Nightscout journal sync")
            NightscoutFollowerRegistry.applyAuth(this, secret)
        }
        try {
            connection.outputStream.use { output ->
                output.write(postData)
                output.flush()
            }
            val code = connection.responseCode
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            val createdId = extractCreatedRemoteId(body)
            val responseId = createdId
                ?: if (code in 200..299) findRemoteIdByIdentifier(baseUrl, secret, localIdentifier, timestamp, previousRemoteId) else null
            if (code !in 200..299) {
                Log.e(LOG_ID, "postV1Treatment ResponseCode=$code\n${body.take(512)}")
                return UploadResult(code = code, message = serverMessage(body))
            } else if (responseId == null) {
                Log.w(LOG_ID, "postV1Treatment success without returned Nightscout _id; using local identifier")
            } else {
                Log.i(LOG_ID, "postV1Treatment ResponseCode=$code remoteId=$responseId")
            }
            return UploadResult(code = code, remoteId = responseId ?: localIdentifier, confirmedRemoteId = createdId)
        } catch (th: Throwable) {
            Log.e(LOG_ID, "postV1Treatment failure:\n${Log.stackline(th)}")
            return UploadResult(-1)
        } finally {
            connection.disconnect()
        }
    }

    private fun extractCreatedRemoteId(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isBlank()) return null
        return runCatching {
            when {
                trimmed.startsWith("[") -> {
                    val array = JSONArray(trimmed)
                    for (index in 0 until array.length()) {
                        array.optJSONObject(index)?.optNightscoutDocumentId()?.let { return@runCatching it }
                    }
                    null
                }
                trimmed.startsWith("{") -> JSONObject(trimmed).optNightscoutDocumentId()
                else -> null
            }
        }.getOrNull()
    }

    private fun resolveDeleteRemoteId(
        baseUrl: String,
        secret: String,
        remoteId: String,
        useV3: Boolean
    ): String {
        if (useV3 || !remoteId.startsWith(ID_PREFIX, ignoreCase = true)) return remoteId
        return findRemoteIdByIdentifier(baseUrl, secret, remoteId, timestamp = null) ?: remoteId
    }

    private fun findRemoteIdByIdentifier(
        baseUrl: String,
        secret: String,
        localIdentifier: String,
        timestamp: Long?,
        excludeRemoteId: String? = null
    ): String? =
        runCatching {
            // Reached only from the v1 branches: postV1Treatment runs in the else of
            // `if (useV3)`, and resolveDeleteRemoteId returns before this when v3 is on.
            val array = JSONArray(fetchTreatmentsJson(baseUrl, secret, useV3 = false))
            for (index in 0 until array.length()) {
                val treatment = array.optJSONObject(index) ?: continue
                if (!treatment.optString("identifier").equals(localIdentifier, ignoreCase = false)) continue
                val remoteId = treatment.optNightscoutDocumentId() ?: continue
                // A re-upload shares its identifier with the copy it replaces; that one is
                // not the document just written.
                if (remoteId == excludeRemoteId) continue
                val date = treatment.optLong("date", 0L)
                if (timestamp == null || date == 0L || kotlin.math.abs(date - timestamp) <= 60_000L) {
                    return@runCatching remoteId
                }
            }
            null
        }.getOrNull()

    private fun JSONObject.optNightscoutDocumentId(): String? =
        optString("_id").trim().takeIf { it.isNotBlank() }
            ?: optString("id").trim().takeIf { it.isNotBlank() }

    private fun receiveRemoteTreatments(
        baseUrl: String,
        secret: String,
        useV3: Boolean,
        unconfirmedV1Writes: List<JSONObject>,
    ): Boolean {
        val floorKey = "${if (useV3) "v3" else "v1"} ${NightscoutFollowerRegistry.normalizeUrl(baseUrl)}"
        val waitMillis = receiveFloor.waitMillis(floorKey, System.currentTimeMillis())
        if (waitMillis > 0L) {
            bookDeferredReceive(waitMillis)
            return true
        }
        return runCatching {
            val body = fetchTreatmentsJson(baseUrl, secret, useV3)
            receiveFloor.recordRead(floorKey, System.currentTimeMillis())
            if (body.isBlank() || body == "[]") return@runCatching true
            val sensorId = NightscoutFollowerRegistry.deriveSensorId(baseUrl)
            val imported = NightscoutJournalFollowerImporter.importTreatments(
                sensorId, withoutV1UploadEchoes(body, unconfirmedV1Writes)
            )
            if (imported > 0) {
                UiRefreshBus.requestDataRefresh()
                Log.i(LOG_ID, "received $imported Nightscout treatment journal items")
            }
            receiveErrorLog.reset()
            true
        }.onFailure { error ->
            // The uploader retries on its own cadence, so an unreachable or refusing server
            // used to write the same line every few seconds and bury the rest of the trace.
            val message = "receive treatments failed: ${error.message}"
            val repeats = receiveErrorLog.suppressedSince(message, System.currentTimeMillis())
            if (repeats >= 0) {
                Log.e(LOG_ID, if (repeats == 0) message else "$message (repeated ${repeats + 1}x)")
            }
        }.getOrDefault(false)
    }

    private fun withoutV1UploadEchoes(body: String, sent: List<JSONObject>): String {
        if (sent.isEmpty()) return body
        val array = JSONArray(body)
        val treatments = (0 until array.length()).mapNotNull(array::optJSONObject)
        // v1 identifiers can collide across installs. Exclude only a unique match for this
        // receive pass, without recording an ID for remote deletion.
        val echoes = sent.mapNotNull { upload -> treatments.singleOrNull { it.matchesV1Upload(upload) } }.toSet()
        return JSONArray(treatments.filterNot { it in echoes }).toString()
    }

    private fun JSONObject.matchesV1Upload(sent: JSONObject): Boolean = sent.keys().asSequence().all { key ->
        val expected = sent.opt(key)
        val actual = opt(key)
        if (expected is Number && actual is Number) expected.toDouble() == actual.toDouble()
        else expected == actual
    }

    private fun fetchTreatmentsJson(
        baseUrl: String,
        secret: String,
        useV3: Boolean,
        retryRejectedToken: Boolean = true,
    ): String {
        val normalized = NightscoutFollowerRegistry.normalizeUrl(baseUrl)
        if (normalized.isBlank()) return "[]"
        val endpoint = treatmentFetchUrl(normalized, useV3)
        // v3 reads want the same bearer token the v3 upload path already obtains and
        // caches; the configured secret is an access token there, and hashing it into an
        // api-secret header is what the 401 was.
        val v3Auth = if (useV3) NightPost.getV3AuthorizationHeader() else ""
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "JugglucoNG Nightscout journal sync")
            if (v3Auth.isNotEmpty()) {
                setRequestProperty("Authorization", v3Auth)
            } else {
                NightscoutFollowerRegistry.applyAuth(this, secret)
            }
        }
        try {
            val code = connection.responseCode
            // The cached JWT outlived the key that signed it (Nightscout restarted, #716).
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED && retryRejectedToken && v3Auth.isNotEmpty()) {
                NightPost.dropRejectedV3AuthorizationHeader(v3Auth)
                connection.disconnect()
                return fetchTreatmentsJson(baseUrl, secret, useV3, retryRejectedToken = false)
            }
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return "[]"
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code ${endpointPath(endpoint)}: ${serverMessage(body)}")
            }
            return treatmentsArrayBody(body, useV3)
        } finally {
            connection.disconnect()
        }
    }

    private fun hashedSecret(raw: String?): String? {
        val s = raw?.takeIf { it.isNotEmpty() } ?: return null
        val digest = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return hex.toString()
    }
}
