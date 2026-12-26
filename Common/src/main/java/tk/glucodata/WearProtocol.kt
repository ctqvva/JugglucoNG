package tk.glucodata

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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

    fun versionLine(): String = "$VERSION_PREFIX$VERSION"

    // Optional display metadata. The first line and the repair capability stay
    // intact for older peers. The release name excludes phone/watch suffixes.
    internal data class Peer(val protocol: Int, val release: String?)
    private val reports = MutableStateFlow<Map<String, Peer>>(emptyMap())
    private val routeControl = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    internal fun supportsRouteControl(nodeId: String): Boolean? = routeControl[nodeId]
    private val autoReturn = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    internal fun autoReturnCapability(nodeId: String): Boolean? = autoReturn[nodeId]
    internal fun supportsAutoReturn(nodeId: String): Boolean = autoReturnCapability(nodeId) == true
    private val directSetupAck = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    internal fun directSetupCapability(nodeId: String): Boolean? = directSetupAck[nodeId]
    internal fun invalidateDirectSetupCapability(nodeId: String) { directSetupAck.remove(nodeId) }
    private val directSet = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    internal fun directSetCapability(nodeId: String): Boolean? = directSet[nodeId]
    private const val COOPERATIVE_RELEASE_CAPABILITY = "cooperative-release-1"
    private val cooperativeRelease = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    internal fun cooperativeReleaseCapability(nodeId: String): Boolean? = cooperativeRelease[nodeId]
    internal fun supportsCooperativeRelease(nodeId: String): Boolean = cooperativeReleaseCapability(nodeId) == true
    internal fun invalidateCooperativeReleaseCapability(nodeId: String) { cooperativeRelease.remove(nodeId) }

    private const val AUTO_READING_LEASE_CAPABILITY = "auto-reading-lease-1"
    private const val OWNERSHIP_LEASE_CAPABILITY = "ownership-lease-1"
    private val autoReadingLease = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val ownershipLease = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    internal fun ownershipLeaseCapability(nodeId: String): Boolean? = ownershipLease[nodeId]
    internal fun supportsOwnershipLease(nodeId: String): Boolean = ownershipLeaseCapability(nodeId) == true
    internal fun invalidateOwnershipLeaseCapability(nodeId: String) { ownershipLease.remove(nodeId) }
    internal fun supportsAutoReadingLease(nodeId: String): Boolean =
        supportsOwnershipLease(nodeId) || autoReadingLease[nodeId] == true

    internal val peerReports = reports.asStateFlow()
    private val releasePattern = Regex("[A-Za-z0-9._+-]{1,64}")

    private const val REQUEST_CAPABILITIES = "request:capabilities"

    fun handshake(requestReply: Boolean = false): ByteArray =
        ("${versionLine()}\n${tk.glucodata.wear.WearHistoryRepair.CAPABILITY}\napp:${BuildConfig.BASE_VERSION_NAME}\n${WearRouteProtocol.CAPABILITY}\n${WearRouteProtocol.AUTO_RETURN_CAPABILITY}\n${WearDirectSetup.CAPABILITY}\n${WearDirectSet.CAPABILITY}\n$AUTO_READING_LEASE_CAPABILITY\n$OWNERSHIP_LEASE_CAPABILITY\n$COOPERATIVE_RELEASE_CAPABILITY" +
            if (requestReply) "\n$REQUEST_CAPABILITIES" else "").toByteArray(Charsets.UTF_8)

    /** Old parsers ignore extra lines. Only requests carry the marker; a reply
     * is the ordinary report, so a reconnect cannot create a reply loop. The
     * phone continues its old repair-capability acknowledgement for old watches. */
    internal fun shouldReplyToHandshake(data: ByteArray?, isWearable: Boolean): Boolean {
        val text = data?.toString(Charsets.UTF_8) ?: return false
        if (declaredVersion(text) == null) return false
        return text.lineSequence().any { it == REQUEST_CAPABILITIES } ||
            (!isWearable && supportsHistoryRepair(data))
    }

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

    /**
     * The version the peer last advertised, or null before one has been heard. Used to tell a
     * mismatched build apart from a silent one (direction.md §6 Q2, lesson #1).
     */
    fun peerVersion(): Int? = peerVersion

    /** True until a peer version is known, and when it matches this build's. */
    fun peerMatches(): Boolean = peerVersion == null || peerVersion == VERSION

    /**
     * Records a received handshake. Returns the parsed version, or null for a payload that
     * carries none. A version that differs from [VERSION] is logged once so the mismatch is
     * visible instead of the peers silently disagreeing about message shapes.
     */
    fun onPeerVersionReport(data: ByteArray?, nodeId: String? = null): Int? {
        val text = data?.toString(Charsets.UTF_8) ?: return null
        val version = declaredVersion(text) ?: return null
        if (!nodeId.isNullOrBlank()) {
            val release = text.lineSequence().firstOrNull { it.startsWith("app:") }
                ?.removePrefix("app:")?.takeIf(releasePattern::matches)
            reports.update { it + (nodeId to Peer(version, release)) }
            routeControl[nodeId] = text.lineSequence().any { it == WearRouteProtocol.CAPABILITY }
            autoReturn[nodeId] = text.lineSequence().any { it == WearRouteProtocol.AUTO_RETURN_CAPABILITY }
            directSetupAck[nodeId] = text.lineSequence().any { it == WearDirectSetup.CAPABILITY }
            directSet[nodeId] = text.lineSequence().any { it == WearDirectSet.CAPABILITY }
            cooperativeRelease[nodeId] = version == VERSION && text.lineSequence().any { it == COOPERATIVE_RELEASE_CAPABILITY }
            autoReadingLease[nodeId] = version == VERSION &&
                text.lineSequence().any { it == AUTO_READING_LEASE_CAPABILITY }
            if (version == VERSION) ownershipLease[nodeId] = text.lineSequence().any { it == OWNERSHIP_LEASE_CAPABILITY }
            else ownershipLease.remove(nodeId)
        }
        peerVersion = version
        if (version != VERSION) {
            Log.w("WearProtocol", "peer speaks protocol v$version, this build speaks v$VERSION")
        }
        return version
    }

    /** Test seam: forget the peer so a case starts from "unknown". */
    internal fun resetForTest() {
        reports.value = emptyMap()
        routeControl.clear()
        autoReturn.clear()
        directSetupAck.clear()
        directSet.clear()
        cooperativeRelease.clear()
        autoReadingLease.clear()
        ownershipLease.clear()
        peerVersion = null
    }
}
