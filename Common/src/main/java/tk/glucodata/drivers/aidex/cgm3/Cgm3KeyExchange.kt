// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3KeyExchange.kt — F001 pair write (17 B), PAIR/BOND handling, session key,
// and AES-128-CFB traffic encryption for CGM3 transmitters.
//
// Sources:
// - `Cgm3Controller::setSn` = identical MD5 serial-derivation to AiDEX X.
// - `Cgm3Controller::sendPairCommand` = 17 B to F001 (16-B secret + 1-B appType=1).
// - `Cgm3Controller::startEncryption` = 17-B verify (16 B + CRC-8/MAXIM).
// - `Cgm3Controller::setSessionKey` = 16-B AES-128 session key (`deviceKey`).

package tk.glucodata.drivers.aidex.cgm3

import tk.glucodata.drivers.aidex.native.crypto.AesCfb128
import tk.glucodata.drivers.aidex.native.crypto.Crc8Maxim
import tk.glucodata.drivers.aidex.native.crypto.SerialCrypto

class Cgm3KeyExchange(
    val transmitterId: String,
    pairingMaterial: Cgm3Provisioning.TransmitterMaterial? = null,
    preloadedSessionKey: ByteArray? = null,
    val appType: Int = Cgm3Opcodes.APP_TYPE_PHONE,
) {

    enum class MaterialSource {
        PROVISIONED,
        TEST_SECRET,
        SERIAL_DERIVED,
    }

    val bareSerial: String = Cgm3SerialIdentity.bareSerial(transmitterId)

    val materialSource: MaterialSource
    val snSecret: ByteArray
    val snIv: ByteArray

    init {
        val resolved = when {
            pairingMaterial != null &&
                Cgm3Provisioning.validate(pairingMaterial.secret, pairingMaterial.iv) ->
                Triple(MaterialSource.PROVISIONED, pairingMaterial.secret.copyOf(), pairingMaterial.iv.copyOf())
            else -> {
                val testPair = Cgm3Provisioning.TEST_SECRETS[bareSerial]
                val testSecret = testPair?.first?.let(Cgm3Provisioning::decodeMaterial)
                val testIv = testPair?.second?.let(Cgm3Provisioning::decodeMaterial)
                if (testSecret != null && testIv != null) {
                    Triple(MaterialSource.TEST_SECRET, testSecret, testIv)
                } else {
                    Triple(
                        MaterialSource.SERIAL_DERIVED,
                        SerialCrypto.deriveSecret(bareSerial),
                        SerialCrypto.deriveIv(bareSerial),
                    )
                }
            }
        }
        materialSource = resolved.first
        snSecret = resolved.second
        snIv = resolved.third
    }

    var pairKey: ByteArray? = null
        private set

    var sessionKey: ByteArray? = preloadedSessionKey
        ?.takeIf { Cgm3Provisioning.validateSessionKey(it) }
        ?.copyOf()
        private set

    val isComplete: Boolean get() = sessionKey != null

    /**
     * Primary CGM3 F001 pair command: 16-B secret + 1-B appType (`0x01` = phone),
     * matching `Cgm3Controller::sendPairCommand` (17 bytes).
     */
    fun buildPairCommand(): ByteArray =
        snSecret.copyOf() + byteArrayOf((appType and 0xFF).toByte())

    /**
     * Legacy 16-B F001 challenge fallback (X-style, without trailing appType)
     * in case a transmitter firmware rejects 17-byte F001 writes.
     */
    fun buildLegacyPairCommand(): ByteArray = snSecret.copyOf()

    /**
     * Ingest F001 PAIR notification. Accepts either:
     * - 16-B raw PAIR key (same shape as AiDEX X), or
     * - 17-B [16-B key + CRC-8/MAXIM] (verifies CRC-8 before accepting).
     */
    fun onPairKeyReceived(data: ByteArray): Boolean {
        return when (data.size) {
            Cgm3Provisioning.MATERIAL_SIZE -> {
                pairKey = data.copyOf()
                true
            }
            Cgm3Opcodes.SEED_RESPONSE_LENGTH -> {
                val key = data.copyOfRange(0, Cgm3Provisioning.MATERIAL_SIZE)
                val crc = data[Cgm3Provisioning.MATERIAL_SIZE].toInt() and 0xFF
                if (Crc8Maxim.checksum(key) != crc) return false
                pairKey = key
                true
            }
            else -> false
        }
    }

    /** Restore a previously persisted 16-B PAIR key for bonded reconnects. */
    fun restorePairKey(savedPairKey: ByteArray): Boolean {
        if (savedPairKey.size != Cgm3Provisioning.MATERIAL_SIZE) return false
        pairKey = savedPairKey.copyOf()
        return true
    }

    /** Install a 16-B cloud/persisted session key directly (`setSessionKey`). */
    fun installSessionKey(key: ByteArray): Boolean {
        if (!Cgm3Provisioning.validateSessionKey(key)) return false
        sessionKey = key.copyOf()
        return true
    }

    /**
     * Decrypt 17-B BOND / seed response from F002 using `pairKey` + `snIv`
     * and verify trailing CRC-8/MAXIM (`startEncryption` gate).
     *
     * Also checks `snSecret` + `snIv` if `pairKey` fails, and checks unencrypted
     * `[16-B key + CRC-8]` as a diagnostic fallback only when `pairKey` is present.
     */
    fun decryptBond(bondData: ByteArray): Boolean {
        if (bondData.size != Cgm3Opcodes.SEED_RESPONSE_LENGTH) return false
        val pk = pairKey
        if (pk != null) {
            AesCfb128.decryptBondData(bondData, pk, snIv)?.let { sk ->
                sessionKey = sk
                return true
            }
        }
        // Fallback: some flows encrypt the bond response directly under snSecret.
        AesCfb128.decryptBondData(bondData, snSecret, snIv)?.let { sk ->
            sessionKey = sk
            return true
        }
        return false
    }

    fun encrypt(plaintext: ByteArray): ByteArray? {
        val sk = sessionKey ?: return null
        return AesCfb128.encrypt(plaintext, sk, snIv)
    }

    fun decrypt(ciphertext: ByteArray): ByteArray? {
        val sk = sessionKey ?: return null
        return AesCfb128.decrypt(ciphertext, sk, snIv)
    }

    fun reset(preserveSessionKey: Boolean = false) {
        pairKey = null
        if (!preserveSessionKey) {
            sessionKey = null
        }
    }
}
