package app.paper15.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.paper15.core.net.KalshiEnv
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A Kalshi API key: its id and the private key PEM. One per exchange (demo, real). */
data class ApiKey(val keyId: String, val pem: String)

interface SecretStore {
    fun apiKey(env: KalshiEnv): ApiKey?
    fun setApiKey(env: KalshiEnv, key: ApiKey?)
}

/**
 * Keeps API keys encrypted with an AES key that lives in the Android Keystore and never
 * leaves it. The ciphertext sits in app-private preferences, excluded from backups.
 */
class KeystoreSecretStore(ctx: Context) : SecretStore {
    private val p = ctx.getSharedPreferences("paper15_secrets", Context.MODE_PRIVATE)

    override fun apiKey(env: KalshiEnv): ApiKey? {
        val id = p.getString("${env.name}.id", null) ?: return null
        val blob = p.getString("${env.name}.pem", null) ?: return null
        val pem = runCatching { decrypt(blob) }.getOrNull() ?: return null
        return ApiKey(id, pem)
    }

    override fun setApiKey(env: KalshiEnv, key: ApiKey?) {
        val e = p.edit()
        if (key == null) {
            e.remove("${env.name}.id").remove("${env.name}.pem")
        } else {
            e.putString("${env.name}.id", key.keyId.trim()).putString("${env.name}.pem", encrypt(key.pem.trim()))
        }
        e.apply()
    }

    private fun aes(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return g.generateKey()
    }

    private fun encrypt(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, aes())
        val out = c.iv + c.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, aes(), GCMParameterSpec(128, raw, 0, 12))
        return String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }

    companion object {
        private const val ALIAS = "paper15_api_keys"
    }
}

/** For tests (Robolectric has no Android Keystore). */
class MemorySecretStore : SecretStore {
    private val m = HashMap<KalshiEnv, ApiKey>()
    override fun apiKey(env: KalshiEnv) = m[env]
    override fun setApiKey(env: KalshiEnv, key: ApiKey?) {
        if (key == null) m.remove(env) else m[env] = key
    }
}
