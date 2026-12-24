package tk.glucodata

import java.nio.ByteBuffer

/** Optional control trailer; old peers still consume only the original first byte. */
internal object WearRouteProtocol {
    const val CAPABILITY = "direct-route-2"
    private const val MAGIC = 0x47524332 // GRC2
    private const val MAX_SERIAL_BYTES = 242

    data class Command(val generation: Long, val direct: Boolean, val serial: String?)
    data class Reply(val generation: Long, val kind: Kind, val direct: Boolean, val serial: String?)
    enum class Kind(val wire: Int) { ACK(1), RETURN(2) }
    enum class Disposition { APPLY, ACKNOWLEDGE, RESEND_RETURN, IGNORE }
    enum class ReturnDisposition { WAIT_FOR_ACK, LEGACY_CONNECTED, KEEP_READING }

    /** The only supported no-ACK case is an old, currently reachable phone. */
    fun classifyReturn(versioned: Boolean, legacyReachable: Boolean): ReturnDisposition = when {
        versioned -> ReturnDisposition.WAIT_FOR_ACK
        legacyReachable -> ReturnDisposition.LEGACY_CONNECTED
        else -> ReturnDisposition.KEEP_READING
    }

    /** The phone clock is only a counter seed; peers compare revisions, never wall clocks. */
    fun nextGeneration(previous: Long, now: Long): Long = maxOf(previous + 1L, now, 1L)

    fun encode(command: Command): ByteArray {
        val serial = command.serial.orEmpty().toByteArray(Charsets.UTF_8)
        require(command.generation > 0 && serial.size <= MAX_SERIAL_BYTES && (!command.direct || serial.isNotEmpty()))
        return ByteBuffer.allocate(13 + serial.size).put(if (command.direct) 1 else 0)
            .putInt(MAGIC).putLong(command.generation).put(serial).array()
    }

    fun decodeCommand(bytes: ByteArray?): Command? {
        if (bytes == null || bytes.size !in 13..(13 + MAX_SERIAL_BYTES)) return null
        val buf = ByteBuffer.wrap(bytes)
        val direct = decodeBool(buf.get()) ?: return null
        if (buf.int != MAGIC) return null
        val generation = buf.long
        val serial = readSerial(buf)
        if (generation <= 0L || (direct && serial.isNullOrBlank())) return null
        return Command(generation, direct, serial)
    }

    /** Legacy phones only send a single boolean; never interpret a malformed extension as one. */
    fun decodeLegacyCommand(bytes: ByteArray?): Boolean? = bytes?.singleOrNull()?.let(::decodeBool)

    /** Defaults share the OFF command's revision. An equal OFF is valid when
     * the separate Bluetooth stop beat this reset; older defaults are not. */
    fun acceptsDefaults(data: ByteArray?, current: Command?, highestSeen: Long, legacyPeer: Boolean): Boolean {
        val command = decodeCommand(data)
        if (command == null) return decodeLegacyCommand(data) == false && (current == null || legacyPeer)
        return !command.direct && (command.generation > highestSeen || command == current)
    }

    /** Per-sensor automatic handback; unlike /bluetooth it never changes the
     * Direct assignment or either device's global radio. */
    const val AUTO_RETURN_CAPABILITY = "lane-return-1"
    data class AutoReturn(val generation: Long, val serial: String, val ack: Boolean = false)
    fun encodeAutoReturn(frame: AutoReturn): ByteArray {
        val serial = frame.serial.toByteArray(Charsets.UTF_8)
        require(frame.generation > 0 && serial.size in 1..MAX_SERIAL_BYTES)
        return ByteBuffer.allocate(10 + serial.size).put(1).put(if (frame.ack) 1 else 0)
            .putLong(frame.generation).put(serial).array()
    }
    fun decodeAutoReturn(data: ByteArray?): AutoReturn? {
        if (data == null || data.size !in 11..(10 + MAX_SERIAL_BYTES)) return null
        val buf = ByteBuffer.wrap(data)
        if (buf.get().toInt() != 1) return null
        val ack = decodeBool(buf.get()) ?: return null
        val generation = buf.long
        val serial = readSerial(buf) ?: return null
        if (generation <= 0L) return null
        return AutoReturn(generation, serial, ack)
    }

    enum class AutoReturnDisposition { APPLY, ACK_ONLY, IGNORE }
    fun classifyAutoReturn(generation: Long, highestSeen: Long, directAssigned: Boolean): AutoReturnDisposition = when {
        generation < highestSeen -> AutoReturnDisposition.IGNORE
        generation == highestSeen || directAssigned -> AutoReturnDisposition.ACK_ONLY
        else -> AutoReturnDisposition.APPLY
    }
    fun matchesAutoReturnAck(request: AutoReturn, reply: AutoReturn): Boolean =
        !request.ack && reply.ack && request.generation == reply.generation && request.serial == reply.serial

    fun encodeReply(state: Int, reply: Reply): ByteArray {
        val serial = reply.serial.orEmpty().toByteArray(Charsets.UTF_8)
        require(state in 0..2 && reply.generation > 0 && serial.size <= MAX_SERIAL_BYTES)
        return ByteBuffer.allocate(15 + serial.size).put(state.toByte()).putInt(MAGIC)
            .put(reply.kind.wire.toByte()).putLong(reply.generation).put(if (reply.direct) 1 else 0)
            .put(serial).array()
    }

    fun decodeReply(bytes: ByteArray?): Reply? {
        if (bytes == null || bytes.size !in 15..(15 + MAX_SERIAL_BYTES)) return null
        val buf = ByteBuffer.wrap(bytes)
        val state = buf.get().toInt()
        if (state !in 0..2 || buf.int != MAGIC) return null
        val kindByte = buf.get().toInt()
        val kind = Kind.entries.firstOrNull { it.wire == kindByte } ?: return null
        val generation = buf.long
        val direct = decodeBool(buf.get()) ?: return null
        val serial = readSerial(buf)
        if (generation <= 0L || ((direct || kind == Kind.RETURN) && serial.isNullOrBlank()) ||
            (kind == Kind.RETURN && direct)) return null
        return Reply(generation, kind, direct, serial)
    }

    private fun decodeBool(value: Byte): Boolean? = when (value.toInt()) { 0 -> false; 1 -> true; else -> null }
    private fun readSerial(buf: ByteBuffer): String? = ByteArray(buf.remaining()).also { buf.get(it) }
        .toString(Charsets.UTF_8).takeIf { it.isNotBlank() }

    /** The pending local return tombstone wins against retries of the assignment being returned. */
    fun classify(current: Command?, highestSeen: Long, incoming: Command, pendingReturn: Long?): Disposition {
        if (incoming.generation < highestSeen) return Disposition.IGNORE
        if (incoming.generation > highestSeen) return Disposition.APPLY
        if (current != incoming) return Disposition.IGNORE
        return if (pendingReturn == incoming.generation) Disposition.RESEND_RETURN else Disposition.ACKNOWLEDGE
    }

    // The watch echoes the command's exact canonical wire target. Do not apply
    // fuzzy alias/suffix matching here: two active sensors may share a suffix.
    fun matchesReply(command: Command, reply: Reply): Boolean =
        command.generation == reply.generation &&
            (if (reply.kind == Kind.RETURN) command.direct && !reply.direct else command.direct == reply.direct) &&
            command.serial == reply.serial
}
