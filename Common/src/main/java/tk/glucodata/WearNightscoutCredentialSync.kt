package tk.glucodata

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Phone → watch transfer of the phone's Nightscout address and secret, so the
 * watch can upload standalone without typing them on its keyboard.
 *
 * The phone stays the authority, as with [WearToggleSync]: it holds the
 * credentials in the native settings, pushes them when they change and serves
 * a watch that asks. The watch applies them through
 * [WearNightscoutUploadAccess], whose applier only exists on a wear build.
 *
 * The payload carries the [WearProtocol] version line first, like the toggles:
 * a receiver on an older build fails the version check and drops the message
 * instead of misreading it.
 */
object WearNightscoutCredentialSync {
    private const val LOG_ID = "WearNightscoutCredentialSync"

    /** Native settings do not exist until initproc() ends; wait, then give up. */
    private const val NATIVE_WAIT_MS = 90_000L
    private const val NATIVE_POLL_MS = 250L

    data class Credentials(val url: String, val token: String)

    @JvmStatic
    fun encode(credentials: Credentials): ByteArray = buildString {
        append(WearProtocol.versionLine()).append('\n')
        append(JSONObject().put("url", credentials.url).put("token", credentials.token))
    }.toByteArray(Charsets.UTF_8)

    @JvmStatic
    fun decode(data: ByteArray?): Credentials? {
        if (data == null || data.isEmpty()) return null
        val text = runCatching { data.toString(Charsets.UTF_8) }.getOrElse {
            Log.stack(LOG_ID, "decode", it)
            return null
        }
        if (!WearProtocol.accepts(WearProtocol.declaredVersion(text))) {
            Log.w(LOG_ID, "ignoring credentials from a newer protocol")
            return null
        }
        val json = runCatching { JSONObject(text.substringAfter('\n', "")) }.getOrElse {
            Log.stack(LOG_ID, "decode payload", it)
            return null
        }
        val url = json.optString("url").trim()
        if (url.isEmpty()) return null
        return Credentials(url, json.optString("token").trim())
    }

    // ------------------------------------------------------------- phone side

    /** What each watch was last sent, so a ride-along stays silent per watch. */
    private val lastSentHashByNode = ConcurrentHashMap<String, Int>()

    /** Phone: the credentials the phone holds, or null while it has none. */
    internal fun phoneCredentials(): Credentials? {
        val url = Natives.getnightuploadurl()?.trim().orEmpty()
        if (url.isEmpty()) return null
        return Credentials(url, Natives.getnightuploadsecret()?.trim().orEmpty())
    }

    /** Phone: sends the held credentials to one watch, unless unchanged. */
    @JvmStatic
    fun pushTo(nodeName: String?) {
        if (Applic.isWearable) return
        val target = nodeName ?: return
        runCatching {
            val credentials = phoneCredentials() ?: return
            val payload = encode(credentials)
            val sender = MessageSender.getMessageSender()
            if (sender == null || !MessageSender.outgoingAllowed()) {
                lastSentHashByNode.remove(target)
                return
            }
            sender.sendNightscoutCredentials(target, payload)
            lastSentHashByNode[target] = payload.contentHashCode()
        }.onFailure {
            lastSentHashByNode.remove(target)
            Log.stack(LOG_ID, "pushTo", it)
        }
    }

    /** Phone: broadcasts the held credentials to every connected watch. */
    @JvmStatic
    fun push() {
        if (Applic.isWearable) return
        runCatching {
            val credentials = phoneCredentials() ?: return
            MessageSender.getMessageSender()?.sendNightscoutCredentials(encode(credentials))
            // Which watches it reached is unknown here; the next request confirms it.
            lastSentHashByNode.clear()
        }.onFailure { Log.stack(LOG_ID, "push", it) }
    }

    /** Phone: a watch asked; serve it like the other ride-along settings. */
    @JvmStatic
    fun onRequest(nodeName: String?) = pushTo(nodeName)

    // ------------------------------------------------------------- watch side

    private val applier = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WearNightscoutCredentialSync").apply { isDaemon = true }
    }

    /** The last payload that applied, so a repeated identical push is a no-op. */
    @Volatile private var lastAppliedHash = 0

    /** Watch: applies credentials that came from the phone. */
    @JvmStatic
    fun onCredentials(data: ByteArray?) {
        if (!Applic.isWearable) return
        val credentials = decode(data) ?: return
        val hash = data.contentHashCode()
        if (hash == lastAppliedHash) return
        applier.execute {
            runCatching { apply(credentials, hash) }.onFailure { Log.stack(LOG_ID, it) }
        }
    }

    /** Watch: asks the phone for its credentials. */
    @JvmStatic
    fun request() {
        runCatching { MessageSender.getMessageSender()?.requestNightscoutCredentials() }
            .onFailure { Log.stack(LOG_ID, "request", it) }
    }

    private fun apply(credentials: Credentials, hash: Int) {
        if (!awaitNatives()) {
            Log.i(LOG_ID, "native settings never became ready; credentials not applied")
            return
        }
        val applied = WearNightscoutUploadAccess.applyCredentials(credentials.url, credentials.token)
        if (applied) {
            lastAppliedHash = hash
            Log.i(LOG_ID, "phone credentials applied")
            UiRefreshBus.requestStatusRefresh()
        } else {
            // Forget the hash so the phone's next push is not skipped.
            lastAppliedHash = 0
        }
    }

    /**
     * Natives settings accessors crash the process before initproc() ends;
     * this runs on the connection thread, which can beat it (see
     * Applic.nativesReady).
     */
    private fun awaitNatives(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + NATIVE_WAIT_MS
        while (!Applic.nativesReady()) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            Thread.sleep(NATIVE_POLL_MS)
        }
        return true
    }
}
