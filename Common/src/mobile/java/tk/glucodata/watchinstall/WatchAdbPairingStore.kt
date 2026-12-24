package tk.glucodata.watchinstall

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** App-only, opt-in credentials. No restored backups, network-wide trust or pairing codes. */
internal class WatchAdbPairingStore(context: Context, internal val nodeId: String) {
    private val id = MessageDigest.getInstance("SHA-256").digest(nodeId.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val alias = "wear-adb-pairing-$id"
    private val file = AtomicFile(File(context.noBackupFilesDir, "$alias.bin"))
    private val keystore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun save(identity: WirelessInstall.Identity, guid: String, pin: String) {
        require(guidPattern.matches(guid) && pinPattern.matches(pin))
        val keys = keystore
        val encryptionKey = keys.getKey(alias, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build())
            }.generateKey()
        val plaintext = JSONObject()
            .put("guid", guid).put("pin", pin)
            .put("expires", System.currentTimeMillis() + LIFETIME_MS)
            .put("private", encode(identity.getPrivateKey("")!!.encoded))
            .put("public", encode(identity.cert.publicKey.encoded))
            .toString().toByteArray()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey)
            cipher.updateAAD(nodeId.toByteArray())
            val iv = cipher.iv
            check(iv.size == 12)
            val bytes = byteArrayOf(1) + iv + cipher.doFinal(plaintext)
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
        } finally {
            plaintext.fill(0)
        }
    }

    data class Remembered(
        val identity: WirelessInstall.Identity,
        val guid: String,
        val pin: String,
    )

    fun load(): Remembered? {
        if (!file.baseFile.isFile || file.baseFile.length() !in 30L..8192L) return null
        return runCatching {
            val bytes = file.readFully()
            if (bytes[0] != 1.toByte()) return null
            val key = keystore.getKey(alias, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 1, 12))
            cipher.updateAAD(nodeId.toByteArray())
            val data = cipher.doFinal(bytes, 13, bytes.size - 13)
            try {
                val json = JSONObject(data.toString(Charsets.UTF_8))
                if (json.getLong("expires") <= System.currentTimeMillis()) {
                    forget()
                    return null
                }
                val guid = json.getString("guid").takeIf(guidPattern::matches) ?: return null
                val pin = json.getString("pin").takeIf(pinPattern::matches) ?: return null
                val privateBytes = decode(json.getString("private"))
                try {
                    Remembered(WirelessInstall.restoreIdentity(privateBytes, decode(json.getString("public"))), guid, pin)
                } finally {
                    privateBytes.fill(0)
                }
            } finally {
                data.fill(0)
            }
        }.getOrNull()
    }

    fun forget() {
        // Remove the wrapping key first, so even a leftover file cannot restore the pair.
        keystore.deleteEntry(alias)
        file.delete()
    }

    companion object {
        private const val LIFETIME_MS = 7L * 24L * 60L * 60L * 1000L
        private val guidPattern = Regex("[A-Za-z0-9._-]{1,128}")
        private val pinPattern = Regex("[0-9a-f]{64}")
        private fun encode(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)
        private fun decode(data: String) = Base64.decode(data, Base64.NO_WRAP)
    }
}
