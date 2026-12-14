package tk.glucodata

import androidx.annotation.Keep
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Registration seam for [JournalSnapshotBridge] (plan P1/Q1).
 *
 * This used to be five name-based lookups of
 * `tk.glucodata.OutboundApiJournalSnapshot` in `OutboundApi`,
 * `ApiGlucoseSourceManager`, `JournalIobAccess` and `HistorySyncAccess`. R8
 * renames those members in release builds; the keep rule listed most of them but
 * not `nightscoutUploadIobSnapshot`, so that one was already silently returning
 * null there. Explicit registration leaves ordinary interface calls behind.
 *
 * Every method keeps the old reflective failure contract: a failure inside the
 * mobile implementation degrades to the default instead of reaching the shared
 * caller.
 */
object JournalSnapshotAccess {
    private const val TAG = "JournalSnapshotAccess"

    @Volatile
    private var bridge: JournalSnapshotBridge? = null

    /** Registered at startup, before any template or broadcast can need it. */
    @JvmStatic
    fun register(bridge: JournalSnapshotBridge) {
        this.bridge = bridge
    }

    /** Registration-completeness check (plan §6 Q1). */
    @JvmStatic
    fun isRegistered(): Boolean = bridge != null

    private val revisionCounter = java.util.concurrent.atomic.AtomicLong()

    /** Grows with every journal change, so a drawn forecast can tell it is out of date. */
    @JvmStatic
    val revision: Long get() = revisionCounter.get()

    @JvmStatic
    fun noteJournalChanged() {
        revisionCounter.incrementAndGet()
    }

    private val _forecastJournalReady = MutableStateFlow(0L)

    /** Grows when the journal a forecast was drawn without has been loaded, so it can be redrawn. */
    val forecastJournalReady: StateFlow<Long> = _forecastJournalReady.asStateFlow()

    fun noteForecastJournalReady() {
        _forecastJournalReady.update { it + 1L }
    }

    /**
     * Native HTTP worker entry point. Null means use the legacy response unchanged.
     * Exceptions deliberately reach JNI so a failed database read is not reported as
     * an authoritative empty journal. The result is eight big-endian bytes of
     * last-modified milliseconds followed by the UTF-8 JSON array.
     */
    @Keep
    @JvmStatic
    fun webTreatments(
        legacy: ByteArray,
        startMillis: Long,
        endExclusiveMillis: Long,
        count: Int,
        descending: Boolean,
        carbs: Boolean,
        insulin: Boolean,
        useMmol: Boolean,
        useV3: Boolean,
        eventFilter: ByteArray?
    ): ByteArray? = bridge?.webTreatments(
        legacy,
        WebTreatmentQuery(
            startMillis, endExclusiveMillis, count, descending, carbs, insulin, useMmol, useV3,
            eventFilter?.toString(Charsets.UTF_8)?.replace('+', ' ')
        )
    )

    /** Empty when there is no journal to serve, or the snapshot failed. */
    @JvmStatic
    fun snapshotJson(timeMillis: Long): String =
        runCatching { bridge?.snapshotJson(timeMillis) }
            .onFailure { Log.stack(TAG, "snapshotJson failed", it) }
            .getOrNull() ?: ""

    @JvmStatic
    fun importFromJsonForSource(raw: String, sourcePrefix: String): Int =
        runCatching { bridge?.importFromJsonForSource(raw, sourcePrefix) }
            .onFailure { Log.stack(TAG, "importFromJsonForSource failed", it) }
            .getOrNull() ?: 0

    @JvmStatic
    fun broadcastIobSnapshot(timeMillis: Long): FloatArray? =
        runCatching { bridge?.broadcastIobSnapshot(timeMillis) }
            .onFailure { Log.stack(TAG, "broadcastIobSnapshot failed", it) }
            .getOrNull()

    @JvmStatic
    fun invalidateBroadcastIobCache() =
        runCatching { bridge?.invalidateBroadcastIobCache() }
            .onFailure { Log.stack(TAG, "invalidateBroadcastIobCache failed", it) }

    @JvmStatic
    fun nightscoutUploadIobSnapshot(timeMillis: Long): FloatArray? =
        runCatching { bridge?.nightscoutUploadIobSnapshot(timeMillis) }
            .onFailure { Log.stack(TAG, "nightscoutUploadIobSnapshot failed", it) }
            .getOrNull()

    @JvmStatic
    fun cloneIobSnapshotJson(timeMillis: Long): String =
        runCatching { bridge?.cloneIobSnapshotJson(timeMillis) }
            .onFailure { Log.stack(TAG, "cloneIobSnapshotJson failed", it) }
            .getOrNull() ?: ""

    @JvmStatic
    fun importCloneIobSnapshot(raw: String): Boolean =
        runCatching { bridge?.importCloneIobSnapshot(raw) }
            .onFailure { Log.stack(TAG, "importCloneIobSnapshot failed", it) }
            .getOrNull() ?: false

    @JvmStatic
    fun cloneJournalSnapshotJson(timeMillis: Long): String =
        runCatching { bridge?.cloneJournalSnapshotJson(timeMillis) }
            .onFailure { Log.stack(TAG, "cloneJournalSnapshotJson failed", it) }
            .getOrNull() ?: ""

    @JvmStatic
    fun importCloneJournalSnapshot(raw: String, transportCode: Int): Boolean =
        runCatching { bridge?.importCloneJournalSnapshot(raw, transportCode) }
            .onFailure { Log.stack(TAG, "importCloneJournalSnapshot failed", it) }
            .getOrNull() ?: false
}
