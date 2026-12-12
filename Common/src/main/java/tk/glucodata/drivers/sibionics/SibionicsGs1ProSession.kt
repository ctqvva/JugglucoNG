package tk.glucodata.drivers.sibionics

/**
 * Pure session policy for the experimental GS1 Pro driver: no Android, BLE
 * or timers — the host feeds raw notifications and step timeouts and
 * executes the returned actions.
 *
 * Sequence (vendor Java + clock-gated activation policy):
 * AuthId over bounded registration candidates (each REGISTERED, then PLAIN
 * with the first key) -> SysInfo subtype-3 clock query
 * -> already-activated sensors attach read-only; only a factory-new sensor
 * (`iactivation_time == 0`) with a sensitivity code is BindIn-activated
 * -> history requests + pages. A clock timeout also attaches read-only:
 * missing clock evidence must never become an activation.
 */
class SibionicsGs1ProSession(
    private val macProtocol6: ByteArray,
    private val sessionKeys: List<Pair<String, ByteArray>>,
    private val userIdBytes: ByteArray,
    private val sensCode: ByteArray?,
    private val nowSec: () -> Long,
    initialCursor: Int = 0,
    /**
     * Whether the connected device is verified as the scanned/selected sensor.
     * Communication is allowed either way; only BindIn activation is gated:
     * an unverified sensor is interrogated read-only, never activated.
     */
    private val identityVerified: Boolean = true,
) {
    init {
        require(sessionKeys.isNotEmpty()) { "at least one session key candidate is required" }
    }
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
    private var authAttempt = 0
    private var cursor = initialCursor.coerceIn(0, 0xFFFF)
    /** Highest index the sensor is known to hold (page index+reindex), -1 unknown. */
    private var sensorLastIndex: Int = -1
    /** Indexes received above [cursor] (out-of-order live/backfill pages);
     *  [cursor] is the contiguous watermark: every index <= cursor received.
     *  A live jump to a newer index must not strand the gap below it. */
    private val receivedAboveCursor = mutableSetOf<Int>()
    private var lastRequestedFirst: Int? = null
    private var sentActivationSec: Long = 0L
    private var awaitingReply = false
    /** Records received toward the outstanding history request (split pages
     *  count toward one request, not one trigger each). */
    private var recordsReceivedForRequest: Int = 0
    /** Watermark when the outstanding request was sent (progress baseline). */
    private var cursorAtRequest: Int = 0
    private var historyEnded = false
    private var historyRefusedTerminal = false
    private var historyEndedAtSec: Long = 0L
    private var lastSentSec: Long = 0L

    private val iv = SibionicsV3Protocol.registeredIv(macProtocol6)
    private val buffer = ArrayDeque<Byte>()

    val currentState: State get() = state

    /** Sensor activation time (unix seconds) once known; 0 while unknown.
     *  Volatile: the manager reads it from its store thread while the
     *  session mutates it on the BLE handler thread. */
    @Volatile var activationAnchorSec: Long = 0L
        private set

    private var clockAttempts: Int = 0

    fun start(): List<Action> {
        if (state != State.NEW) return listOf(Action.Failed("session already started"))
        state = State.AUTH
        return listOf(authAttemptNote(), authSend())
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
            // reply): bounded retry from the current cursor instead of waiting
            // forever for a page that cannot arrive.
            if (nowSec() - lastSentSec < HISTORY_RETRY_AFTER_SEC) return emptyList()
            val first = pollFirst()
            markHistorySent(first)
            return listOf(Action.Note("retrying unanswered history request"), send("history", historyFrame(first)))
        }
        if (historyRefusedTerminal) return emptyList()
        if (historyEnded) {
            // Caught up: keep polling for new measurements at a bounded cadence
            // instead of waiting forever for an unsolicited page. The poll
            // re-asks the last known index (never cursor+1 past the sensor's
            // end, which it refuses with error 5).
            if (nowSec() - historyEndedAtSec < HISTORY_RETRY_AFTER_SEC) return emptyList()
            historyEnded = false
            val first = pollFirst()
            markHistorySent(first)
            return listOf(Action.Note("polling for new history"), send("history", historyFrame(first)))
        }
        val first = pollFirst()
        if (first == lastRequestedFirst && nowSec() - lastSentSec < HISTORY_RETRY_AFTER_SEC) {
            return emptyList()
        }
        // Same first as last time but the wait elapsed: the previous response
        // was lost (its ACK or an interleaved live packet cleared
        // awaitingReply without any page arriving). Re-ask the same cursor
        // instead of recognizing the gap forever without sending.
        val note = if (first == lastRequestedFirst) {
            "retrying lost history response"
        } else {
            "requesting next page"
        }
        markHistorySent(first)
        return listOf(Action.Note(note), send("history", historyFrame(first)))
    }

    /**
     * True while history recovery is owed: a request is in flight, or the
     * contiguous watermark lags the sensor's known newest index (e.g. a
     * live jump stranded older records). The manager polls recovery on this
     * independently of live-page inactivity; a caught-up sensor reports
     * false and is not polled.
     */
    fun hasPendingHistory(): Boolean =
        state == State.STREAMING && !historyRefusedTerminal &&
            (awaitingReply || (sensorLastIndex >= 0 && cursor < sensorLastIndex))

    private fun markHistorySent(first: Int) {
        lastRequestedFirst = first
        awaitingReply = true
        recordsReceivedForRequest = 0
        cursorAtRequest = cursor
        lastSentSec = nowSec()
    }

    fun onStepTimeout(): List<Action> = when (state) {
        State.AUTH -> advanceAuthAttempt("auth timeout")

        State.CLOCK -> {
            // Bounded retry: a single lost clock reply must not strand the
            // driver streaming forever without an activation anchor (pages
            // then never store). Exhaustion fails the session; the manager
            // reconnects with its normal bounded backoff.
            if (clockAttempts < MAX_CLOCK_ATTEMPTS) {
                clockAttempts++
                listOf(
                    Action.Note("clock query timeout; retry $clockAttempts/$MAX_CLOCK_ATTEMPTS"),
                    send("clock-query", SibionicsV3Protocol.buildSysInfoQuery(cipher, iv, 3)),
                )
            } else {
                fail("clock query timeout after $MAX_CLOCK_ATTEMPTS attempts")
            }
        }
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
            State.ACTIVATE -> onActivate(msg, parsed.typeCode)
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
            return advanceAuthAttempt(
                "auth refused result=${msg.result} error=${msg.errorCode} arg=${msg.arg}",
            )
        }
        // Adopt the cipher that actually carried the successful reply: a delayed
        // REGISTERED ack arriving after the PLAIN retry must not leave the rest
        // of the session speaking PLAIN to a REGISTERED-speaking sensor.
        cipher = cipherUsed
        state = State.CLOCK
        clockAttempts = 1
        return listOf(
            Action.Note("authenticated (cipher=$cipher)"),
            send("clock-query", SibionicsV3Protocol.buildSysInfoQuery(cipher, iv, 3)),
        )
    }

    private fun onClock(msg: SibionicsV3Protocol.Message): List<Action> {
        if (msg !is SibionicsV3Protocol.Message.SysInfo || msg.subtype != 3) {
            return listOf(Action.Note("ignoring non-clock frame during CLOCK"))
        }
        // Full clock fields for the field log (activation/curren​t/last times,
        // last index, startover cycles) before the activation decision.
        val clockNote = Action.Note("clock fields=${msg.fields}")
        val activationSec = msg.fields["iactivation_time"] as? Int ?: return listOf(clockNote) +
            enterStreaming("clock reply without activation time, read only")
        if (activationSec > 0) activationAnchorSec = activationSec.toLong()
        return when {
            activationSec != 0 -> listOf(clockNote) +
                enterStreaming("already activated (iactivation_time=$activationSec)")
            sensCode == null -> listOf(clockNote) + enterStreaming(
                "factory-new sensor but no sensitivity code; not activating",
            )
            !identityVerified -> listOf(clockNote) + enterStreaming(
                "factory-new sensor but identity unverified; activation withheld",
            )

            else -> {
                state = State.ACTIVATE
                sentActivationSec = nowSec()
                listOf(clockNote) + listOf(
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

    private fun onActivate(msg: SibionicsV3Protocol.Message, typeCode: Int): List<Action> {
        if (msg !is SibionicsV3Protocol.Message.ActiveAck || typeCode != 0xC045) {
            return listOf(
                Action.Note("ignoring non-single-sens-activation-ack during ACTIVATE type=0x${typeCode.toString(16)}"),
            )
        }
        if (msg.result != 1) {
            return fail("activation rejected result=${msg.result} error=${msg.errorCode}")
        }
        activationAnchorSec = msg.itime.takeIf { it > 0 }?.toLong() ?: sentActivationSec
        return enterStreaming(
            "activated itime=${msg.itime} init_time=${msg.initTime} sent=$sentActivationSec",
        )
    }

    private fun onStreaming(msg: SibionicsV3Protocol.Message): List<Action> = when (msg) {
        is SibionicsV3Protocol.Message.GlucosePage -> {
            val actions = ArrayList<Action>()
            actions += Action.Page(msg.cmd, msg.records)
            if (msg.records.isNotEmpty()) {
                for (rec in msg.records) receivedAboveCursor.add(rec.index)
                while (receivedAboveCursor.remove(cursor + 1)) cursor++
                receivedAboveCursor.removeAll { it <= cursor }
                sensorLastIndex = maxOf(
                    sensorLastIndex,
                    msg.records.maxOf { it.index + it.reindex },
                )
                if (msg.cmd == HISTORY_CMD && awaitingReply) {
                    // History response path: split pages are parts of ONE
                    // request. Chain only when that request completes
                    // (requested count received, newest record seen, or the
                    // watermark reaches the known end) AND it made progress.
                    // Chaining per split page without a progress requirement
                    // hammered the sensor with duplicate requests forever
                    // (hardware log 2026-12-12: 88 records / 10 unique indexes
                    // under 1 s, index 477 requested 18 times).
                    recordsReceivedForRequest += msg.records.size
                    val complete = recordsReceivedForRequest >= HISTORY_COUNT ||
                        msg.records.any { it.reindex == 0 } ||
                        cursor >= sensorLastIndex
                    if (complete) {
                        awaitingReply = false
                        val progress = cursor > cursorAtRequest
                        val caughtUp = cursor >= sensorLastIndex
                        if (!caughtUp && progress) {
                            val first = nextFirst()
                            markHistorySent(first)
                            actions += Action.Note("history request complete; requesting next from $first")
                            actions += send("history", historyFrame(first))
                        } else {
                            // Caught up, or the response made no progress
                            // (overlap): bounded re-poll after the retry
                            // delay instead of immediately re-asking.
                            historyEnded = true
                            historyEndedAtSec = nowSec()
                        }
                    }
                }
                // Live pushes (0x32) and unsolicited pages only advance the
                // watermark; they never clear the outstanding request or
                // trigger chaining.
            } else if (msg.cmd == HISTORY_CMD) {
                // An empty history page means caught up; resume polling
                // after a delay instead of looping.
                awaitingReply = false
                historyEnded = true
                historyEndedAtSec = nowSec()
            }
            actions
        }

        is SibionicsV3Protocol.Message.Ack -> {
            if (msg.replyType != 0xC03A) {
                listOf(Action.Note("ack replyType=0x${msg.replyType.toString(16)} result=${msg.result}"))
            } else if (msg.result == 1) {
                // Vendor polarity (P9): result 1 is the success ACK for a history
                // request. (GS3 EU firmware uses the opposite polarity — deliberate
                // per-variant divergence; see spec §13.1.) The ACK only means
                // "accepted": pages follow (possibly split) and complete the
                // request in GlucosePage handling. Clearing awaitingReply
                // here would lose the outstanding-request tracking.
                listOf(Action.Note("history ack accepted arg=${msg.arg}"))
            } else if (msg.errorCode == 5) {
                // startIndex ahead of sensor data: transient (e.g. resume poll
                // issued before the next minute landed), NOT terminal. Learn
                // the bound and poll again after the delay; live pushes are
                // unaffected either way.
                awaitingReply = false
                val asked = lastRequestedFirst ?: pollFirst()
                sensorLastIndex = maxOf(cursor, asked - 1)
                historyEnded = true
                historyEndedAtSec = nowSec()
                listOf(
                    Action.Note(
                        "history ack refused result=${msg.result} arg=${msg.arg} error=5" +
                            " (startIndex ahead; will re-poll at bound)",
                    ),
                    Action.HistoryRefused(msg.errorCode),
                )
            } else {
                awaitingReply = false
                historyEnded = true
                historyRefusedTerminal = true
                historyEndedAtSec = nowSec()
                listOf(
                    Action.Note("history ack refused result=${msg.result} arg=${msg.arg} error=${msg.errorCode}"),
                    Action.HistoryRefused(msg.errorCode),
                )
            }
        }

        is SibionicsV3Protocol.Message.SysInfo -> {
            if (msg.subtype == 3 && activationAnchorSec <= 0L) {
                // Delayed clock reply arriving after we attached read-only:
                // adopt the anchor for storage, but never activate from here
                // (activation only happens synchronously from the CLOCK state).
                val sec = msg.fields["iactivation_time"] as? Int
                if (sec != null && sec > 0) {
                    activationAnchorSec = sec.toLong()
                    listOf(Action.Note("late clock reply adopted anchor=$sec"))
                } else {
                    listOf(Action.Note("late clock reply without activation time; still unanchored"))
                }
            } else {
                listOf(Action.Note("streaming: $msg"))
            }
        }

        else -> listOf(Action.Note("streaming: $msg"))
    }

    // ---- helpers ----

    private fun enterStreaming(note: String): List<Action> {
        state = State.STREAMING
        val first = pollFirst()
        markHistorySent(first)
        // Diagnostic serial confirmation for the field log: subtype 14 (SN
        // string) and subtype 18 (NFC exam-info SN) once authenticated.
        // Replies arrive as SysInfo messages in STREAMING and are logged.
        return listOf(
            Action.Note(note),
            send("history", historyFrame(first)),
            send("sysinfo14", SibionicsV3Protocol.buildSysInfoQuery(cipher, iv, 14)),
            send("sysinfo18", SibionicsV3Protocol.buildSysInfoQuery(cipher, iv, 18)),
        )
    }

    private fun nextFirst(): Int = if (cursor <= 0) 0 else minOf(cursor + 1, 0xFFFF)

    /**
     * First index for a fresh poll request. Never ahead of the sensor's
     * known end (it refuses with error 5): backfill uses cursor+1 only
     * while the sensor is known to hold more; otherwise re-ask the last
     * known index (the manager filters the duplicate by cursor).
     */
    private fun pollFirst(): Int = when {
        cursor <= 0 -> 0
        cursor < sensorLastIndex -> nextFirst()
        else -> cursor
    }

    private fun historyFrame(first: Int): ByteArray =
        SibionicsV3Protocol.buildGetSingleData(cipher, iv, effective = true, first, HISTORY_COUNT)

    /** Bounded candidate list: each key REGISTERED, then PLAIN with the first key. */
    private fun authAttempts(): List<Pair<String, Pair<SibionicsV3Protocol.FrameCipher, ByteArray>>> =
        sessionKeys.map { (label, key) -> label to (SibionicsV3Protocol.FrameCipher.REGISTERED to key) } +
            listOf(
                "${sessionKeys.first().first}-plain" to
                    (SibionicsV3Protocol.FrameCipher.PLAIN to sessionKeys.first().second),
            )

    private fun authSend(): Action.Send {
        val (_, attemptCipher, key) = currentAuthAttempt()
        cipher = attemptCipher
        return send(
            "auth",
            SibionicsV3Protocol.buildAuthId(attemptCipher, iv, 0, macProtocol6, userIdBytes, key),
        )
    }

    private fun authAttemptNote(): Action.Note {
        val (label, attemptCipher, _) = currentAuthAttempt()
        return Action.Note("auth attempt $label cipher=$attemptCipher")
    }

    private fun currentAuthAttempt(): Triple<String, SibionicsV3Protocol.FrameCipher, ByteArray> {
        val (label, pair) = authAttempts()[authAttempt]
        return Triple(label, pair.first, pair.second)
    }

    private fun advanceAuthAttempt(reason: String): List<Action> {
        buffer.clear()
        authAttempt++
        val attempts = authAttempts()
        if (authAttempt >= attempts.size) {
            return fail("$reason (all ${attempts.size} auth candidates exhausted)")
        }
        val (label, attemptCipher, _) = currentAuthAttempt()
        cipher = attemptCipher
        return listOf(
            Action.Note("$reason; trying auth candidate $label cipher=$attemptCipher"),
            authSend(),
        )
    }

    private fun send(label: String, wire: ByteArray): Action.Send = Action.Send(label, wire)

    private fun fail(reason: String): List<Action> {
        state = State.FAILED
        return listOf(Action.Failed(reason))
    }

    companion object {
        /**
         * Whether activation-relevant setup fields changed enough that a live
         * session (constructed with the old values) must be restarted to use
         * them. Pure decision, unit-tested; the manager owns the restart.
         */
        fun activationSetupChanged(
            oldSens: ByteArray?,
            newSens: ByteArray?,
            oldSerial: String?,
            newSerial: String?,
            oldUserId: String,
            newUserId: String,
        ): Boolean =
            oldSens.contentEquals(newSens) != true ||
                oldSerial != newSerial ||
                oldUserId != newUserId

        /** Effective history-request response command (live pushes are 0x32). */
        const val HISTORY_CMD = 0x39
        const val HISTORY_COUNT = 10
        const val MAX_CLOCK_ATTEMPTS = 3
        const val HISTORY_RETRY_AFTER_SEC = 30L
        const val MAX_BUFFER_BYTES = 1024
    }
}
