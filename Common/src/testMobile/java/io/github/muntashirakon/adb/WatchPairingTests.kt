package io.github.muntashirakon.adb

import java.io.*
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import org.junit.Assert.*
import org.junit.Test

class WatchPairingTests {
    private fun exchange(client: String): String {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        val password = "123456".toByteArray() + ByteArray(64)
        val peer = PairingAuthCtx.createBob(password)!!
        val guid = "adb-serial-abcdef"
        val input = PipedInputStream(16384)
        val reply = DataOutputStream(PipedOutputStream(input))
        val output = object : ByteArrayOutputStream() {
            override fun flush() {
                val packet = DataInputStream(toByteArray().inputStream())
                reset()
                assertEquals(1, packet.readUnsignedByte())
                val type = packet.readUnsignedByte()
                val body = ByteArray(packet.readInt()).also(packet::readFully)
                val response = if (type == 0) {
                    check(peer.initCipher(body))
                    peer.msg
                } else {
                    if (client == "123456") {
                        val decoded = checkNotNull(peer.decrypt(body))
                        assertEquals(8192, decoded.size)
                        assertTrue(decoded.decodeToString().contains(" JugglucoNG"))
                    }
                    val info = ByteArray(8192)
                    info[0] = 1
                    guid.toByteArray().copyInto(info, 1)
                    checkNotNull(peer.encrypt(info))
                }
                reply.writeByte(1)
                reply.writeByte(type)
                reply.writeInt(response.size)
                reply.write(response)
            }
        }
        return try {
            WatchPairing.exchange(DataInputStream(input), DataOutputStream(output), client.toByteArray() + ByteArray(64), key)
        } finally {
            peer.destroy()
        }
    }

    @Test fun authenticatedDeviceGuidOnly() {
        assertEquals("adb-serial-abcdef", exchange("123456"))
        assertThrows(Exception::class.java) { exchange("654321") }
    }
}
