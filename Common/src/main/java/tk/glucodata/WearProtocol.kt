package tk.glucodata

import java.util.concurrent.ConcurrentHashMap

/**
 * The phone↔watch protocol version (direction.md §6 Q2).
 *
 * The payloads a managed message carries are versioned per payload already ([WearJournalSync],
 * [WearCalibrationPayload]); the display-preferences message is the first to carry the protocol
 * version itself, in a leading `v:<n>` line. It is deliberately a line the old parser skips (no
 * `=`), so a new phone can still talk to an old watch: the rest of the payload arrives unchanged.
 *
 * A receiver that meets a version newer than [VERSION] ignores the whole payload and keeps its
 * current state, rather than applying a shape it does not understand. That is the visible half of
 * "the peer can tell it is talking to a mismatched build"; a peer that never connects at all is a
 * separate diagnostic.
 */
object WearProtocol {
    /** Bumped whenever the meaning of a managed message changes. */
    const val VERSION = 1

    private const val VERSION_PREFIX = "v:"
    private const val APP_VERSION_PREFIX = "app:"
    private const val VERSION_CODE_PREFIX = "vc:"

    data class PeerInfo(
        val protocolVersion: Int,
        val appVersion: String? = null,
        val versionCode: Int? = null,
    )

    fun versionLine(): String = "$VERSION_PREFIX$VERSION"

    fun handshake(
        appVersion: String = BuildConfig.VERSION_NAME,
        versionCode: Int = BuildConfig.VERSION_CODE,
    ): ByteArray = buildString {
        append(versionLine()).append('\n')
        append(tk.glucodata.wear.WearHistoryRepair.CAPABILITY)
        val trimmedApp = appVersion.trim()
        if (trimmedApp.isNotEmpty() && !trimmedApp.contains('\n')) {
            append('\n').append(APP_VERSION_PREFIX).append(trimmedApp)
        }
        if (versionCode > 0) {
            append('\n').append(VERSION_CODE_PREFIX).append(versionCode)
        }
    }.toByteArray(Charsets.UTF_8)

    internal fun supportsHistoryRepair(data: ByteArray?): Boolean {
        val text = data?.toString(Charsets.UTF_8) ?: return false
        return declaredVersion(text) == VERSION &&
            text.lineSequence().any { it == tk.glucodata.wear.WearHistoryRepair.CAPABILITY }
    }

    /**
     * The version the payload declares, or null when it declares none — a payload from a build
     * before this line existed, i.e. version 1. Only the first non-blank line is inspected.
     */
    fun declaredVersion(payload: String): Int? {
        val first = payload.lineSequence().firstOrNull { it.isNotBlank() } ?: return null
        if (!first.startsWith(VERSION_PREFIX)) return null
        return first.removePrefix(VERSION_PREFIX).trim().toIntOrNull()
    }

    /** Optional app version name advertised on an `app:<name>` handshake line. */
    fun declaredAppVersion(payload: String): String? =
        payload.lineSequence()
            .firstOrNull { it.startsWith(APP_VERSION_PREFIX) }
            ?.removePrefix(APP_VERSION_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Optional app version code advertised on a `vc:<int>` handshake line. */
    fun declaredVersionCode(payload: String): Int? =
        payload.lineSequence()
            .firstOrNull { it.startsWith(VERSION_CODE_PREFIX) }
            ?.removePrefix(VERSION_CODE_PREFIX)
            ?.trim()
            ?.toIntOrNull()
            ?.takeIf { it > 0 }

    /** A payload with no declared version is legacy (1); one from the future is not applied. */
    fun accepts(declaredVersion: Int?): Boolean =
        declaredVersion == null || declaredVersion <= VERSION

    // ---- the other version carriers ------------------------------------------------------------------
    //
    // The `v:` line above is not the only version in the protocol, and the others do not
    // agree with it. Worth knowing before changing any of them:
    //
    // | family | carrier | policy |
    // |---|---|---|
    // | text payloads (display prefs, toggles, glucose colours) | `v:<n>` line | legacy and older accepted, newer refused |
    // | sensor ownership (`/sync2/own`) | private version byte in [SensorOwnershipRuntime] | that one value only |
    // | sensor handoff (`/sensorhandoff`) | `version` key in the JSON | that one value only; no key reads as 0 |
    //
    // So the text payloads degrade, and the two binary ones break: a version bump in
    // either direction makes the pair drop messages with nothing on screen. Relaxing the
    // binary policies means letting a build that does not know a field apply a payload
    // that carries one, which is a behaviour change on which device reads a sensor --
    // a maintainer decision (plan §8.3), not a refactor. The behaviour as it stands is
    // pinned in WearPayloadVersionPolicyTests.

    // ---- the handshake ------------------------------------------------------------------------

    @Volatile
    private var peerVersion: Int? = null

    @Volatile
    private var lastPeerInfo: PeerInfo? = null

    private val peerInfoByNode = ConcurrentHashMap<String, PeerInfo>()

    /**
     * The version the peer last advertised, or null before one has been heard. Used to tell a
     * mismatched build apart from a silent one (direction.md §6 Q2, lesson #1).
     */
    fun peerVersion(): Int? = peerVersion

    /** The peer info reported by [nodeId], or the most recent peer when [nodeId] is null. */
    fun peerInfo(nodeId: String? = null): PeerInfo? =
        if (!nodeId.isNullOrBlank()) peerInfoByNode[nodeId] else lastPeerInfo

    fun peerAppVersion(nodeId: String? = null): String? = peerInfo(nodeId)?.appVersion

    fun peerVersionCode(nodeId: String? = null): Int? = peerInfo(nodeId)?.versionCode

    /** True until a peer version is known, and when it matches this build's. */
    fun peerMatches(nodeId: String? = null): Boolean {
        val reported = if (!nodeId.isNullOrBlank()) peerInfoByNode[nodeId]?.protocolVersion else peerVersion
        return reported == null || reported == VERSION
    }

    /**
     * Records a received handshake. Returns the parsed version, or null for a payload that
     * carries none. A version that differs from [VERSION] is logged once so the mismatch is
     * visible instead of the peers silently disagreeing about message shapes.
     */
    fun onPeerVersionReport(data: ByteArray?, nodeId: String? = null): Int? {
        val text = data?.toString(Charsets.UTF_8) ?: return null
        val version = declaredVersion(text) ?: return null
        peerVersion = version
        val info = PeerInfo(
            protocolVersion = version,
            appVersion = declaredAppVersion(text),
            versionCode = declaredVersionCode(text),
        )
        lastPeerInfo = info
        if (!nodeId.isNullOrBlank()) {
            peerInfoByNode[nodeId] = info
        }
        if (version != VERSION) {
            Log.w("WearProtocol", "peer speaks protocol v$version, this build speaks v$VERSION")
        }
        return version
    }

    /** Test seam: forget the peer so a case starts from "unknown". */
    internal fun resetForTest() {
        peerVersion = null
        lastPeerInfo = null
        peerInfoByNode.clear()
    }
}
