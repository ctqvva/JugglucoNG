package tk.glucodata.drivers.sibionics

/**
 * Pure session policy for the experimental GS1 Pro driver: no Android, BLE
 * or timers — the host feeds raw notifications and step timeouts and
 * executes the returned actions.
 *
 * Sequence (vendor Java + clock-gated activation policy):
 * AuthId (REGISTERED, PLAIN fallback once) -> SysInfo subtype-3 clock query
 * -> already-activated sensors attach read-only; only a factory-new sensor
 * (`iactivation_time == 0`) with a sensitivity code is BindIn-activated
 * -> history requests + pages. A clock timeout also attaches read-only:
 * missing clock evidence must never become an activation.
 */
class SibionicsGs1ProSession(
    private val macProtocol6: ByteArray,
    private val sessionKey: ByteArray,
    private val userIdBytes: ByteArray,
    private val sensCode: ByteArray?,
    private val nowSec: () -> Long,
    initialCursor: Int = 0,
) {
    sealed class Action {
        data class Send(val label: String, val wire: ByteArray) : Action()
        data class Note(val text: String) : Action()
        data class Page(val cmd: Int, val records: List<SibionicsV3Protocol.Message.GsRecord>) : Action()
        data class HistoryEnded(val detail: Int) : Action()
        data class HistoryRefused(val detail: Int) : Action()
        data class Failed(val reason: String) : Action()
    }

    enum class State { NEW, AUTH, CLOCK, ACTIVATE, STREAMING, FAILED }

    private var state = State.NEW
    private var cipher: SibionicsV3Protocol.FrameCipher = SibionicsV3Protocol.FrameCipher.REGISTERED
    private var triedPlainAuth = false
    private var cursor = initialCursor.coerceIn(0, 0xFFFF)
    private var lastRequestedFirst: Int? = null
    private var sentActivationSec: Long = 0L
    private var awaitingReply = false
    private var historyEnded = false
    private var lastSentSec: Long = 0L

    private val iv = SibionicsV3Protocol.registeredIv(macProtocol6)
    private val buffer = ArrayDeque<Byte>()

    val currentState: State get() = state

    fun start(): List<Action> {
        if (state != State.NEW) return listOf(Action.Failed("session already started"))
        state = State.AUTH
        return listOf(authSend())
    }

    fun onNotification(raw: ByteArray): List<Action> {
        if (state == State.NEW || state == State.FAILED) {
            return listOf(Action.Failed("notification in $state"))
        }
        raw.forEach { buffer.addLast(it) }
        val actions = ArrayList<Action>()
        while (true) {
            val (extracted, cipherUsed) = tryExtract() ?: break
            actions += handleParsed(extracted, cipherUsed)
            if (state == State.FAILED) break
        }
        if (buffer.isNotEmpty() && buffer.size > MAX_BUFFER_BYTES) {
            buffer.clear()
            actions += Action.Note("dropped ${buffer.size} undecodable bytes")
        }
        return actions
    }

    /** Ask for the next history page (streaming stale-check path). */
    fun requestNextPage(): List<Action> {
        if (state != State.STREAMING) return emptyList()
        if (awaitingReply) {
            // The previous request was never answered (lost write or dropped
            // reply): bounded retry of the same cursor instead of waiting
            // forever for a page that cannot arrive.
            if (nowSec() - lastSentSec < HISTORY_RETRY_AFTER_SEC) return emptyList()
            val first = lastRequestedFirst ?: nextFirst()
            markHistorySent(first)
            return listOf(Action.Note("retrying unanswered history request"), send("history", historyFrame(first)))
        }
        if (historyEnded) return emptyList()
        val first = nextFirst()
        if (first == lastRequestedFirst) return emptyList()
        markHistorySent(first)
        return listOf(Action.Note("requesting next page"), send("history", historyFrame(first)))
    }

    private fun markHistorySent(first: Int) {
        lastRequestedFirst = first
        awaitingReply = true
        lastSentSec = nowSec()
    }

    fun onStepTimeout(): List<Action> = when (state) {
        State.AUTH -> if (!triedPlainAuth) {
            triedPlainAuth = true
            cipher = SibionicsV3Protocol.FrameCipher.PLAIN
            buffer.clear()
            listOf(Action.Note("auth timeout; retrying PLAIN"), authSend())
        } else {
            fail("auth timeout (plain also unanswered)")
        }

        State.CLOCK -> enterStreaming("clock unavailable, read only")
        State.ACTIVATE -> fail("activation timeout")
        else -> emptyList()
    }

    // ---- frame extraction (stream-cipher prefix property) ----

    /** Next complete frame in the buffer, tried as REGISTERED then PLAIN. */
    private fun tryExtract(): Pair<SibionicsV3Protocol.ParseResult, SibionicsV3Protocol.FrameCipher>? {
        // REGISTERED is a stream cipher: decrypting the whole buffered prefix
        // is valid once the frame is complete.
        val raw = ByteArray(buffer.size) { buffer[it] }
        val decrypted = SibionicsV3Protocol.decryptRegistered(raw, iv)
        frameCandidate(decrypted)?.let { (plainLen, _) ->
            consume(plainLen)
            return SibionicsV3Protocol.parseResponse(
                decrypted.copyOf(plainLen), SibionicsV3Protocol.DeviceType.GS,
            ) to SibionicsV3Protocol.FrameCipher.REGISTERED
        }
        frameCandidate(raw)?.let { (plainLen, _) ->
            consume(plainLen)
            return SibionicsV3Protocol.parseResponse(
                raw.copyOf(plainLen), SibionicsV3Protocol.DeviceType.GS,
            ) to SibionicsV3Protocol.FrameCipher.PLAIN
        }
        return null
    }

    /** (frame length, isComplete) when the buffer starts a plausible frame. */
    private fun frameCandidate(bytes: ByteArray): Pair<Int, Boolean>? {
        if (bytes.isEmpty()) return null
        val len = bytes[0].toInt() and 0xFF
        if (len < 2) return null
        val total = len + 1
        if (bytes.size < total) return null
        val slice = bytes.copyOf(total)
        return if (SibionicsV3Protocol.isValidFrame(slice)) total to true else null
    }

    private fun consume(n: Int) {
        repeat(n) { buffer.removeFirst() }
    }

    // ---- state handlers ----

    private fun handleParsed(
        parsed: SibionicsV3Protocol.ParseResult,
        cipherUsed: SibionicsV3Protocol.FrameCipher,
    ): List<Action> {
        val msg = parsed.message ?: return listOf(
            Action.Note("unparsed frame result=${parsed.result} type=0x${parsed.typeCode.toString(16)}"),
        )
        return when (state) {
            State.AUTH -> onAuth(msg, cipherUsed)
            State.CLOCK -> onClock(msg)
            State.ACTIVATE -> onActivate(msg)
            State.STREAMING -> onStreaming(msg)
            else -> listOf(Action.Failed("frame in $state"))
        }
    }

    private fun onAuth(
        msg: SibionicsV3Protocol.Message,
        cipherUsed: SibionicsV3Protocol.FrameCipher,
    ): List<Action> {
        if (msg !is SibionicsV3Protocol.Message.Ack || msg.replyType != 0xC0E3) {
            return listOf(Action.Note("ignoring non-auth frame during AUTH: $msg"))
        }
        if (msg.result != 1) {
            return fail("auth refused result=${msg.result} error=${msg.errorCode}")
        }
        // Adopt the cipher that actually carried the successful reply: a delayed
        // REGISTERED ack arriving after the PLAIN retry must not leave the rest
        // of the session speaking PLAIN to a REGISTERED-speaking sensor.
        cipher = cipherUsed
        state = State.CLOCK
        return listOf(
            Action.Note("authenticated (cipher=$cipher)"),
            send("clock-query", SibionicsV3Protocol.buildSysInfoQuery(cipher, iv, 3)),
        )
    }

    private fun onClock(msg: SibionicsV3Protocol.Message): List<Action> {
        if (msg !is SibionicsV3Protocol.Message.SysInfo || msg.subtype != 3) {
            return listOf(Action.Note("ignoring non-clock frame during CLOCK"))
        }
        val activationSec = msg.fields["iactivation_time"] as? Int ?: return enterStreaming(
            "clock reply without activation time, read only",
        )
        return when {
            activationSec != 0 -> enterStreaming("already activated (iactivation_time=$activationSec)")
            sensCode == null -> enterStreaming(
                "factory-new sensor but no sensitivity code; not activating",
            )

            else -> {
                state = State.ACTIVATE
                sentActivationSec = nowSec()
                listOf(
                    Action.Note("factory-new sensor; activating with sensitivity code"),
                    send(
                        "bindin-single",
                        // Activation follows the cipher that authenticated, not a
                        // hardcoded REGISTERED.
                        SibionicsV3Protocol.buildBindInSingleSens(
                            cipher, iv, sentActivationSec, userIdBytes, sensCode,
                        ),
                    ),
                )
            }
        }
    }

    private fun onActivate(msg: SibionicsV3Protocol.Message): List<Action> {
        if (msg !is SibionicsV3Protocol.Message.ActiveAck) {
            return listOf(Action.Note("ignoring non-activation-ack during ACTIVATE"))
        }
        if (msg.result != 1) {
            return fail("activation rejected result=${msg.result} error=${msg.errorCode}")
        }
        return enterStreaming(
            "activated itime=${msg.itime} init_time=${msg.initTime} sent=$sentActivationSec",
        )
    }

    private fun onStreaming(msg: SibionicsV3Protocol.Message): List<Action> = when (msg) {
        is SibionicsV3Protocol.Message.GlucosePage -> {
            awaitingReply = false
            if (msg.records.isNotEmpty()) {
                historyEnded = false
                cursor = minOf(maxOf(cursor, msg.records.maxOf { it.index }), 0xFFFF)
            } else {
                // An empty page at this cursor is the sensor saying there is
                // nothing (more) here; do not loop re-asking for it.
                historyEnded = true
            }
            listOf(Action.Page(msg.cmd, msg.records))
        }

        is SibionicsV3Protocol.Message.Ack -> {
            if (msg.replyType != 0xC03A) {
                listOf(Action.Note("ack replyType=0x${msg.replyType.toString(16)} result=${msg.result}"))
            } else if (msg.result == 1) {
                // Vendor polarity (P9): result 1 is the success ACK for a history
                // request. (GS3 EU firmware uses the opposite polarity — deliberate
                // per-variant divergence; see spec §13.1.)
                awaitingReply = false
                val first = nextFirst()
                if (first == lastRequestedFirst) {
                    historyEnded = true
                    listOf(Action.HistoryEnded(msg.arg))
                } else {
                    historyEnded = false
                    markHistorySent(first)
                    listOf(
                        Action.HistoryEnded(msg.arg),
                        send("history", historyFrame(first)),
                    )
                }
            } else {
                awaitingReply = false
                historyEnded = true
                val hint = if (msg.errorCode == 5) {
                    " (startIndex ahead of sensor data or session not released)"
                } else {
                    ""
                }
                listOf(
                    Action.Note("history ack refused result=${msg.result} arg=${msg.arg} error=${msg.errorCode}$hint"),
                    Action.HistoryRefused(msg.errorCode),
                )
            }
        }

        else -> listOf(Action.Note("streaming: $msg"))
    }

    // ---- helpers ----

    private fun enterStreaming(note: String): List<Action> {
        state = State.STREAMING
        val first = nextFirst()
        markHistorySent(first)
        return listOf(Action.Note(note), send("history", historyFrame(first)))
    }

    private fun nextFirst(): Int = if (cursor <= 0) 0 else minOf(cursor + 1, 0xFFFF)

    private fun historyFrame(first: Int): ByteArray =
        SibionicsV3Protocol.buildGetSingleData(cipher, iv, effective = true, first, HISTORY_COUNT)

    private fun authSend(): Action.Send = send(
        "auth",
        SibionicsV3Protocol.buildAuthId(cipher, iv, 0, macProtocol6, userIdBytes, sessionKey),
    )

    private fun send(label: String, wire: ByteArray): Action.Send = Action.Send(label, wire)

    private fun fail(reason: String): List<Action> {
        state = State.FAILED
        return listOf(Action.Failed(reason))
    }

    private companion object {
        const val HISTORY_COUNT = 10
        const val HISTORY_RETRY_AFTER_SEC = 30L
        const val MAX_BUFFER_BYTES = 1024
    }
}
