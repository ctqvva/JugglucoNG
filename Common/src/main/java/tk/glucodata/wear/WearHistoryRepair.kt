package tk.glucodata.wear

import java.nio.ByteBuffer

/** Optional WearSync2 history reconciliation. All timestamps are original wire seconds. */
internal object WearHistoryRepair {
    const val CAPABILITY = "history-repair:1"
    const val FLAG_REPAIR = 2
    const val FLAG_RECEIPT = 4
    const val FLAG_REPAIR_CAPABLE = 8
    private const val REQUEST_TAG = 0x48525031 // HRP1
    const val WINDOW_SEC = 6 * 3600L
    const val HORIZON_SEC = 72 * 3600L
    const val MAX_SENSORS = 4
    const val MAX_STAMPS = 720
    private const val MAX_PAYLOAD_BYTES = 8192
    private const val RETRY_SEC = 10 * 60L
    private const val NEXT_WINDOW_SEC = 60L
    private const val NEXT_SWEEP_SEC = 6 * 3600L
    private const val MAX_ATTEMPTS = 3

    data class Window(val start: Long, val end: Long) {
        operator fun contains(seconds: Long): Boolean = seconds > start && seconds <= end
    }

    data class Exchange(
        val ticket: Long,
        val window: Window,
        val stamps: Map<String, Set<Long>>,
        val firstWritable: Map<String, Long> = emptyMap(),
    ) {
        fun missing(serial: String, offered: Sequence<Long>): Set<Long> {
            val knownSerial = stamps.keys.firstOrNull { it.equals(serial, ignoreCase = true) }
            val present = stamps[knownSerial].orEmpty()
            val floor = firstWritable[knownSerial] ?: window.start
            return offered.filter { it in window && it >= floor && it !in present }.toSet()
        }

        fun isStored(read: (String, Window) -> Set<Long>): Boolean =
            stamps.all { (serial, expected) -> read(serial, window).containsAll(expected) }
    }

    /** Persist bounded retry and sweep progress. A missing receipt never completes a window. */
    data class Progress(
        val end: Long = 0L,
        val remaining: Int = 0,
        val retryAt: Long = 0L,
        val attempts: Int = 0,
    ) {
        fun ready(now: Long, recentEnd: Long): Progress? {
            // Recover from wall-clock correction without getting stuck in the future.
            if (retryAt - now in 1..NEXT_SWEEP_SEC) return null
            val windowCount = (HORIZON_SEC / WINDOW_SEC).toInt()
            val state = if (remaining in 1..windowCount && end in now - HORIZON_SEC..recentEnd) this
                else Progress(recentEnd, windowCount)
            return if (state.attempts >= MAX_ATTEMPTS) state.advance(now) else state
        }

        val window: Window get() = Window(end - WINDOW_SEC, end)

        fun attempted(now: Long): Progress = copy(retryAt = now + RETRY_SEC, attempts = attempts + 1)

        fun advance(now: Long): Progress = if (remaining > 1) {
            Progress(end - WINDOW_SEC, remaining - 1, now + NEXT_WINDOW_SEC)
        } else {
            Progress(retryAt = now + NEXT_SWEEP_SEC)
        }
    }

    // Shared body of the optional request and receipt. Unsigned 16-bit offsets
    // preserve the phone's timestamps while keeping both messages under 8 KiB.
    fun encode(exchange: Exchange): ByteArray {
        val buf = ByteBuffer.allocate(MAX_PAYLOAD_BYTES)
        buf.putInt(REQUEST_TAG).putLong(exchange.ticket)
            .putLong(exchange.window.start).putLong(exchange.window.end)
        require(exchange.stamps.size <= MAX_SENSORS)
        buf.put(exchange.stamps.size.toByte())
        for ((serial, stamps) in exchange.stamps) {
            val id = serial.toByteArray(Charsets.UTF_8)
            require(id.size in 1..255 && stamps.size <= MAX_STAMPS)
            val floor = exchange.firstWritable[serial] ?: exchange.window.start
            require(floor in exchange.window.start..exchange.window.end + 1L)
            buf.put(id.size.toByte()).put(id)
                .putShort((floor - exchange.window.start).toShort()).putShort(stamps.size.toShort())
            stamps.sorted().forEach { sec ->
                require(sec in exchange.window)
                buf.putShort((sec - exchange.window.start).toShort())
            }
        }
        return buf.array().copyOf(buf.position())
    }

    fun decode(buf: ByteBuffer): Exchange? = runCatching {
        require(buf.remaining() <= MAX_PAYLOAD_BYTES && buf.int == REQUEST_TAG)
        val ticket = buf.long
        require(ticket != 0L)
        val window = Window(buf.long, buf.long)
        require(window.start > 0L && window.end > window.start && window.end - window.start <= WINDOW_SEC)
        val count = buf.get().toInt() and 0xff
        require(count <= MAX_SENSORS)
        val coverage = LinkedHashMap<String, Set<Long>>()
        val firstWritable = HashMap<String, Long>()
        repeat(count) {
            val id = ByteArray(buf.get().toInt() and 0xff)
            buf.get(id)
            val serial = id.toString(Charsets.UTF_8)
            require(serial.isNotBlank() && coverage.keys.none { it.equals(serial, ignoreCase = true) })
            val floor = window.start + (buf.short.toInt() and 0xffff)
            require(floor <= window.end + 1L)
            if (floor > window.start) firstWritable[serial] = floor
            val size = buf.short.toInt() and 0xffff
            require(size <= MAX_STAMPS && size * 2 <= buf.remaining())
            val stamps = buildSet {
                repeat(size) {
                    val sec = window.start + (buf.short.toInt() and 0xffff)
                    require(sec in window)
                    add(sec)
                }
            }
            coverage[serial] = stamps
        }
        require(!buf.hasRemaining())
        Exchange(ticket, window, coverage, firstWritable)
    }.getOrNull()
}
