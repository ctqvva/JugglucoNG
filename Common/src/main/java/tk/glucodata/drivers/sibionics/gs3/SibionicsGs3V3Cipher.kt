package tk.glucodata.drivers.sibionics.gs3

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class SibionicsGs3V3Cipher(mac: ByteArray) {

    private val aes = Cipher.getInstance("AES/ECB/NoPadding")

    // IV = 6-byte MAC verbatim + 10 zero bytes; SibionicsKit Crypto/SibionicsCipher.swift:27-48.
    private val ivBytes: ByteArray

    val iv: ByteArray get() = ivBytes.copyOf()

    init {
        require(mac.size == 6) { "MAC must be 6 bytes" }
        ivBytes = mac.copyOf() + ByteArray(10)
        aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(SibionicsGs3V3Constants.TRANSPORT_KEY, "AES"))
    }

    // AES-128-OFB, keystream restarted for every frame; SibionicsKit Crypto/SibionicsCipher.swift:44-90.
    fun apply(input: ByteArray): ByteArray {
        val output = input.copyOf()
        var feedback = ivBytes.copyOf()
        var offset = 0
        while (offset < output.size) {
            val stream = aes.doFinal(feedback)
            var i = 0
            while (i < stream.size && offset < output.size) {
                output[offset] = (output[offset].toInt() xor stream[i].toInt()).toByte()
                offset++
                i++
            }
            feedback = stream
        }
        return output
    }
}
