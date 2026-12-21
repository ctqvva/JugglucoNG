package tk.glucodata

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Watch-process observations per sending phone. Never infer freshness, a
 * complete history or alert delivery from a successful configuration write. */
internal object WearReceipts {
    const val PATH = "/watch-receipts"
    private const val VERSION: Byte = 1
    private val records = ConcurrentHashMap<String, Status>()

    data class Status(val history: Long = 0, val settings: Long = 0, val alarms: Long = 0)

    fun history(node: String, now: Long) {
        records.compute(node) { _, old -> (old ?: Status()).copy(history = now) }
    }

    fun settings(node: String, now: Long) {
        records.compute(node) { _, old -> (old ?: Status()).copy(settings = now) }
    }

    fun alarms(node: String, now: Long) {
        records.compute(node) { _, old -> (old ?: Status()).copy(alarms = now) }
    }

    fun reply(node: String): ByteArray {
        val status = records[node] ?: Status()
        return ByteBuffer.allocate(25).put(VERSION).putLong(status.history)
            .putLong(status.settings).putLong(status.alarms).array()
    }

    fun decode(data: ByteArray): Status? {
        if (data.size != 25 || data[0] != VERSION) return null
        val buf = ByteBuffer.wrap(data, 1, 24)
        return Status(buf.long, buf.long, buf.long).takeIf {
            it.history >= 0 && it.settings >= 0 && it.alarms >= 0
        }
    }
}
