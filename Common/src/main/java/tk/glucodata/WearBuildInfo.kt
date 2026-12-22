package tk.glucodata

import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read-only app identity over the existing same-app Wear Data Layer. */
internal data class WearBuildInfo(val versionCode: Int, val sha256: String) {
    companion object {
        private const val VERSION: Byte = 1
        private val hashPattern = Regex("[0-9a-f]{64}")
        private val query = byteArrayOf(1)

        fun request(): ByteArray = query.copyOf()
        fun isRequest(data: ByteArray): Boolean = data.contentEquals(query)

        fun decode(data: ByteArray): WearBuildInfo? {
            if (data.size != 37 || data[0] != VERSION) return null
            val code = ByteBuffer.wrap(data, 1, 4).int.takeIf { it > 0 } ?: return null
            return WearBuildInfo(code, hex(data.copyOfRange(5, 37)))
        }

        suspend fun sha256(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65_536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }

    fun encode(): ByteArray {
        require(versionCode > 0 && hashPattern.matches(sha256))
        val digest = ByteArray(32) { sha256.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return ByteBuffer.allocate(37).put(VERSION).putInt(versionCode).put(digest).array()
    }
}
