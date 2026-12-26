package tk.glucodata.ui.journal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

// The registration remains readable if the key is lost. Bind the encrypted grant to
// this installation and verified account, and commit both in the same AtomicFile.
internal class ChatGptCredentials(private val key: () -> SecretKey = ::credentialKey) {
    private fun binding(data: JSONObject) = listOf("host", "client", "subject")
        .joinToString("\u0000") { data.getString(it) }.toByteArray()

    fun seal(data: JSONObject, tokens: JSONObject, started: Long, previous: JSONObject? = null) {
        val scope = if (tokens.has("scope")) tokens.getString("scope") else requireNotNull(previous).getString("scope")
        require(PLAN_SCOPE in scope.split(Regex("\\s+")))
        require(tokens.getString("token_type").equals("Bearer", true))
        val grant = JSONObject().put("scope", scope)
            .put("access_token", (tokens.get("access_token") as String).also { require(it.isNotBlank()) })
            .put("until", chatGptSessionUntil(tokens.getLong("expires_in"), started))
        val refresh = if (tokens.has("refresh_token")) tokens.get("refresh_token") as String
            else previous?.opt("refresh_token") as? String
        if (refresh != null) grant.put("refresh_token", refresh.also { require(it.isNotBlank()) })
        // Only retain the ID token verified during interactive sign-in.
        grant.put("id_token", (previous ?: tokens).getString("id_token"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(binding(data))
        val sealed = cipher.iv + cipher.doFinal(grant.toString().toByteArray())
        data.put("grant", Base64.getEncoder().encodeToString(sealed))
    }

    fun read(data: JSONObject): JSONObject? {
        if (!data.has("grant")) return null
        val bytes = Base64.getDecoder().decode(data.getString("grant"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(binding(data))
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }
}

private fun credentialKey(): SecretKey {
    val alias = "meal-chatgpt-v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        generateKey()
    }
}
