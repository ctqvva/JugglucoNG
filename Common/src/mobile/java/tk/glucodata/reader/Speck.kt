package tk.glucodata.reader

/**
 * Speck 64/128 CTR and CMAC: port of freestyle-hid's `_freestyle_encryption.py`
 * (Apache-2.0, © 2023 The freestyle-hid Authors), byte orders included.
 */
internal class SpeckEncrypt(keyLo: Long, keyHi: Long) {
    private val schedule = IntArray(ROUNDS)

    init {
        val buf = IntArray(3 + ROUNDS - 1)
        schedule[0] = keyLo.toInt()
        buf[0] = (keyLo ushr 32).toInt()
        buf[1] = keyHi.toInt()
        buf[2] = (keyHi ushr 32).toInt()
        for (x in 0 until ROUNDS - 1) {
            val xe = x xor ((Integer.rotateRight(buf[x], 8)) + schedule[x])
            buf[3 + x] = xe
            schedule[x + 1] = xe xor Integer.rotateLeft(schedule[x], 3)
        }
    }

    fun encryptBlock(plain: Long): Long {
        var x = (plain ushr 32).toInt()
        var y = plain.toInt()
        for (k in schedule) {
            x = k xor (Integer.rotateRight(x, 8) + y)
            y = x xor Integer.rotateLeft(y, 3)
        }
        return (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
    }

    fun encrypt(iv: Long, plain: ByteArray): ByteArray {
        val blocks = plain.size / 8 + 1
        val padded = plain.copyOf(blocks * 8)
        val out = ByteArray(padded.size)
        var counter = java.lang.Long.reverseBytes(iv)
        for (i in 0 until blocks) {
            val res = encryptBlock(counter) xor le64(padded, i * 8)
            putLe64(out, i * 8, res)
            counter++
        }
        return out.copyOf(plain.size)
    }

    fun decrypt(iv: Long, encrypted: ByteArray): ByteArray = encrypt(iv, encrypted)

    companion object {
        const val ROUNDS = 27
    }
}

internal class SpeckCmac(keyLo: Long, keyHi: Long) {
    private val cipher = SpeckEncrypt(keyLo, keyHi)
    private val k1: Long
    private val k2: Long

    init {
        val k0 = java.lang.Long.reverseBytes(cipher.encryptBlock(0))
        var a = k0 shl 1
        if (k0 < 0) a = a xor 0x1B
        var b = a shl 1
        if (a < 0) b = b xor 0x1B
        k1 = java.lang.Long.reverseBytes(a)
        k2 = java.lang.Long.reverseBytes(b)
    }

    fun sign(data: ByteArray): Long {
        var c = 0L
        var i = 0
        while (i < data.size) {
            val left = data.size - i
            val block = when {
                left == 8 -> le64(data, i) xor k1
                left < 8 -> {
                    val last = ByteArray(8)
                    System.arraycopy(data, i, last, 0, left)
                    last[left] = 0x80.toByte()
                    le64(last, 0) xor k2
                }
                else -> le64(data, i)
            }
            c = cipher.encryptBlock(c xor block)
            i += 8
        }
        return c
    }

    fun derive(label: ByteArray, context: ByteArray): SpeckEncrypt = deriveKey(label, context).let { SpeckEncrypt(it.first, it.second) }

    fun deriveCmac(label: ByteArray, context: ByteArray): SpeckCmac = deriveKey(label, context).let { SpeckCmac(it.first, it.second) }

    fun deriveKey(label: ByteArray, context: ByteArray): Pair<Long, Long> {
        val data = label + byteArrayOf(0) + context + byteArrayOf(0x80.toByte(), 0)
        val d1 = sign(byteArrayOf(1) + data)
        val d2 = sign(byteArrayOf(2) + data)
        return d1 to d2
    }
}

internal fun le64(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
    return v
}

internal fun putLe64(b: ByteArray, off: Int, v: Long) {
    for (i in 0 until 8) b[off + i] = (v ushr (8 * i)).toByte()
}

internal fun le64Bytes(v: Long): ByteArray = ByteArray(8).also { putLe64(it, 0, v) }
