package tk.glucodata.drivers.sibionics.gs3

// Pure session policy: no Android, BLE, notifications or timers. The host drives the FSM
// by feeding encrypted notifications and step timeouts.
// SibionicsKit Pairing/SibionicsPairingService.swift:108-130,227-273,
// BLE/SibionicsSession.swift:305-330,334-387, Protocol/SibionicsCommand.swift:84-98.
class SibionicsGs3V3Session(
    private val mac: ByteArray,
    private val registrationKey: ByteArray,
    private val accountId: ByteArray,
    private val softwareRevision: String,
    private val nowMs: () -> Long,
    initialCursor: Int = 0,
) {

    constructor(
        mac: ByteArray,
        registrationKey: ByteArray,
        accountId: ByteArray,
        softwareRevision: String,
        nowMs: () -> Long,
    ) : this(mac, registrationKey, accountId, softwareRevision, nowMs, 0)

    sealed class Action {
        data class Send(val label: String, val wire: ByteArray) : Action()
        data class Note(val text: String) : Action()
        data class HistoryEnded(val detail: Int) : Action()
        data class HistoryRefused(val detail: Int) : Action()
        data class Page(val page: SibionicsGs3V3Page.Page) : Action()
        data class Failed(val reason: String) : Action()
    }

    enum class State { NEW, AUTH, INFO, CLOCK, READY, ACTIVATE, STREAMING, FAILED }

    enum class Decision { ALREADY_ACTIVATED, ATTACH_READ_ONLY, ACTIVATE }

    private val cipher = SibionicsGs3V3Cipher(mac)
    private var currentState = State.NEW
    private var activationTimestamp: Long? = null
    private var cursor = initialCursor.coerceIn(0, 0xFFFF)
    private var lastRequestedFirst: Int? = null

    val state: State get() = currentState

    fun start(): List<Action> {
        if (currentState != State.NEW) return listOf(Action.Failed("session already started"))
        // Only _V3. firmware is supported; V2 is refused before any write.
        // SibionicsKit Protocol/SibionicsProtocolVersion.swift:31-48.
        if (SibionicsGs3V3Version.generation(softwareRevision) != Generation.V3) {
            return fail("unsupported firmware revision")
        }
        currentState = State.AUTH
        return listOf(send("auth", SibionicsGs3V3Commands.auth(mac, registrationKey, accountId)))
    }

    fun onNotification(raw: ByteArray): List<Action> {
        val plain = cipher.apply(raw)
        val parsed = SibionicsGs3V3Frame.parse(plain) ?: return fail("malformed notification")
        return when (currentState) {
            State.AUTH -> onAuth(plain)
            State.INFO -> onInfo(parsed, plain)
            State.CLOCK -> onClock(parsed, plain)
            State.ACTIVATE -> onActivate(parsed, plain)
            State.STREAMING -> onStreaming(plain)
            State.NEW, State.READY, State.FAILED -> fail("notification in $currentState")
        }
    }

    // No retries in this skeleton. A missing clock answer is the one non-fatal timeout:
    // the sensor can still be read without activation. The F0 03 clock query is sent while
    // in INFO, so an INFO timeout is a clock timeout too.
    // SibionicsKit Pairing/SibionicsPairingService.swift:108-130.
    fun onStepTimeout(): List<Action> =
        if (currentState == State.INFO || currentState == State.CLOCK) {
            enterStreaming("clock unavailable, read only")
        } else {
            fail("timeout in $currentState")
        }

    private fun onAuth(plain: ByteArray): List<Action> {
        val ack = SibionicsGs3V3Reply.ack(plain)
        if (ack == null || ack.cmd != SibionicsGs3V3Constants.CMD_AUTH || ack.status != 1) {
            return fail("auth refused")
        }
        currentState = State.INFO
        // F0 03 doubles as the clock query and the auth probe.
        // SibionicsKit BLE/SibionicsSession.swift:334-387.
        return listOf(Action.Note("authenticated"), send("info", SibionicsGs3V3Commands.info(0x03)))
    }

    private fun onInfo(parsed: SibionicsGs3V3Frame.Parsed, plain: ByteArray): List<Action> {
        if (parsed.cmd == SibionicsGs3V3Constants.CMD_INFO) {
            return applyClock(SibionicsGs3V3Reply.clock(plain) ?: return fail("bad clock reply"))
        }
        if (parsed.cmd == 0xF1) {
            currentState = State.CLOCK
            return listOf(Action.Note("info received"), send("clock", SibionicsGs3V3Commands.info(0x03)))
        }
        return fail("unexpected info reply")
    }

    private fun onClock(parsed: SibionicsGs3V3Frame.Parsed, plain: ByteArray): List<Action> {
        if (parsed.cmd != SibionicsGs3V3Constants.CMD_INFO) return fail("unexpected clock reply")
        return applyClock(SibionicsGs3V3Reply.clock(plain) ?: return fail("bad clock reply"))
    }

    private fun applyClock(clock: SibionicsGs3V3Reply.Clock): List<Action> {
        return when (activationDecision(true, clock.activationSeconds, null)) {
            Decision.ACTIVATE -> {
                val timestamp = nowMs() / 1000L
                activationTimestamp = timestamp
                currentState = State.ACTIVATE
                listOf(send("activate", SibionicsGs3V3Commands.activate(timestamp, accountId)))
            }
            Decision.ALREADY_ACTIVATED -> enterStreaming("already activated")
            Decision.ATTACH_READ_ONLY -> enterStreaming("attached read only")
        }
    }

    private fun onActivate(parsed: SibionicsGs3V3Frame.Parsed, plain: ByteArray): List<Action> {
        val ack = SibionicsGs3V3Reply.activationAck(plain)
        if (parsed.cmd != SibionicsGs3V3Constants.CMD_ACTIVATE ||
            ack == null || ack.status != 1 || ack.timestamp != activationTimestamp
        ) {
            return fail("activation not confirmed")
        }
        return enterStreaming("activated")
    }

    private fun onStreaming(plain: ByteArray): List<Action> {
        val ack = SibionicsGs3V3Reply.ack(plain)
        if (ack != null) {
            if (ack.cmd != SibionicsGs3V3Constants.CMD_HISTORY) return listOf(Action.Note("acknowledged"))
            if (ack.status != 0) return listOf(Action.HistoryRefused(ack.detail))
            val first = nextFirst()
            val ended = Action.HistoryEnded(ack.detail)
            if (first == lastRequestedFirst) return listOf(ended)
            lastRequestedFirst = first
            return listOf(ended, send("history", SibionicsGs3V3Commands.history(first)))
        }
        val page = SibionicsGs3V3Page.parse(plain) ?: return listOf(Action.Note("unrecognized notification"))
        if (page.cmd == SibionicsGs3V3Constants.CMD_DATA_HISTORY) {
            cursor = minOf(maxOf(cursor, page.startIndex + page.records.size - 1), 0xFFFF)
        }
        return listOf(Action.Page(page))
    }

    private fun nextFirst(): Int = if (cursor <= 0) 0 else minOf(cursor + 1, 0xFFFF)

    private fun enterStreaming(note: String): List<Action> {
        currentState = State.STREAMING
        val first = nextFirst()
        lastRequestedFirst = first
        return listOf(Action.Note(note), send("history", SibionicsGs3V3Commands.history(first)))
    }

    private fun send(label: String, frame: ByteArray): Action.Send =
        Action.Send(label, cipher.apply(frame))

    private fun fail(reason: String): List<Action> {
        currentState = State.FAILED
        return listOf(Action.Failed(reason))
    }

    companion object {

        // A clock answer is the only proof that the sensor is factory-new. A known
        // activation time also forbids a second 0x35.
        // SibionicsKit Pairing/SibionicsPairingService.swift:227-273.
        fun activationDecision(
            clockAnswered: Boolean,
            activationSeconds: Long,
            knownActivatedAt: Long?,
        ): Decision = when {
            !clockAnswered -> Decision.ATTACH_READ_ONLY
            activationSeconds != 0L || knownActivatedAt != null -> Decision.ALREADY_ACTIVATED
            else -> Decision.ACTIVATE
        }
    }
}
