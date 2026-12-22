package io.github.muntashirakon.adb

import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.interfaces.RSAPublicKey

// Small adapter for libadb's package-private pairing API. Its public manager
// discards the authenticated GUID, which we need to select the connect service.
internal object WatchPairing {
    fun exchange(
        input: DataInputStream,
        output: DataOutputStream,
        password: ByteArray,
        key: RSAPublicKey,
    ): String {
        fun roundTrip(type: Int, bytes: ByteArray): ByteArray {
            output.writeByte(1)
            output.writeByte(type)
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
            check(input.readUnsignedByte() == 1 && input.readUnsignedByte() == type)
            check(input.readInt() == bytes.size)
            return ByteArray(bytes.size).also(input::readFully)
        }

        val auth = checkNotNull(PairingAuthCtx.createAlice(password))
        try {
            check(auth.initCipher(roundTrip(0, auth.msg)))
            val info = ByteArray(8192) // RSA public key (type 0), NUL terminated
            AndroidPubkey.encodeWithName(key, "JugglucoNG").copyInto(info, 1)
            val peer = checkNotNull(auth.decrypt(roundTrip(1, checkNotNull(auth.encrypt(info)))))
            check(peer.size == info.size && peer[0].toInt() == 1)
            val end = peer.indexOf(0)
            check(end in 2..64)
            return peer.decodeToString(1, end).also {
                check(it.matches(Regex("adb-[A-Za-z0-9._-]+")))
            }
        } finally {
            auth.destroy()
        }
    }
}
