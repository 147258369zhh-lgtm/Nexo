package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Readers accept historical payloads. All new values use the original Android Keystore AES-GCM format. */
class Plugin2SecretStore(
    context: Context,
    private val keyProvider: (create: Boolean) -> SecretKey = ::pluginSecretKey,
) {
    private val prefs = context.applicationContext.getSharedPreferences("nexo_plugin2_secrets", Context.MODE_PRIVATE)

    fun get(pluginId: String, key: String): String = getOrNull(pluginId, key).orEmpty()

    /** An absent secret is empty. A present but unreadable secret must not be treated as a deletion. */
    fun getOrNull(pluginId: String, key: String): String? = synchronized(LOCK) {
        try {
            prefs.getString("$pluginId::$key", null)?.let(::decode).orEmpty()
        } catch (_: Exception) {
            AndroidAgentLogger.warn("Plugin secret read failed")
            null
        }
    }

    fun set(pluginId: String, key: String, value: String): Boolean = synchronized(LOCK) {
        if (pluginId.isEmpty() || "::" in pluginId || key.isEmpty()) return@synchronized false
        val fullKey = "$pluginId::$key"
        try {
            // Do not overwrite or delete an existing value while the key is unavailable.
            prefs.getString(fullKey, null)?.let(::decode)
            if (value.isEmpty()) {
                prefs.edit().remove(fullKey).apply()
            } else {
                val encoded = encrypt(value)
                prefs.edit().putString(fullKey, encoded).apply()
            }
            true
        } catch (_: Exception) {
            AndroidAgentLogger.warn("Plugin secret write rejected")
            false
        }
    }

    fun snapshotForBackup(): Map<String, String> = synchronized(LOCK) {
        try {
            prefs.all.mapValues { (key, raw) ->
                checkKey(key)
                decode(raw as String).also { require(it.isNotEmpty()) }
            }
        } catch (_: Exception) {
            throw IOException("无法读取完整插件密钥，已取消备份")
        }
    }

    /** Validate and encrypt the entire incoming section before changing the destination. */
    fun replaceFromBackup(values: Map<String, String>) = synchronized(LOCK) {
        val staged = try {
            values.mapValues { (key, value) ->
                checkKey(key)
                require(value.isNotEmpty())
                encrypt(value)
            }
        } catch (_: Exception) {
            throw IOException("插件密钥加密失败")
        }
        val previous = prefs.all.mapValues { (_, value) -> value as String }
        if (!replace(staged)) {
            // A failed commit can still publish new values to SharedPreferences' in-memory cache.
            if (!replace(previous)) AndroidAgentLogger.warn("Plugin secret rollback persistence failed")
            throw IOException("无法保存插件密钥")
        }
    }

    private fun checkKey(key: String) {
        val sep = key.indexOf("::")
        require(sep > 0 && sep + 2 < key.length)
    }

    private fun replace(values: Map<String, String>): Boolean {
        val edit = prefs.edit().clear()
        values.forEach { (key, value) -> edit.putString(key, value) }
        return edit.commit()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider(true))
        val iv = cipher.iv
        require(iv.size == 12)
        val encoded = byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return ENC_PREFIX + Base64.encodeToString(encoded, Base64.NO_WRAP)
    }

    private fun decode(raw: String): String {
        if (raw.startsWith(PLAIN_PREFIX)) {
            return String(Base64.decode(raw.removePrefix(PLAIN_PREFIX), Base64.NO_WRAP), Charsets.UTF_8)
        }
        if (!raw.startsWith(ENC_PREFIX)) return raw
        val packed = Base64.decode(raw.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
        val ivLen = packed[0].toInt() and 0xFF
        require(ivLen > 0 && packed.size >= 1 + ivLen + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(false), GCMParameterSpec(128, packed, 1, ivLen))
        return String(cipher.doFinal(packed, 1 + ivLen, packed.size - 1 - ivLen), Charsets.UTF_8)
    }

    private companion object {
        val LOCK = Any()
        const val ENC_PREFIX = "enc_v1:"
        const val PLAIN_PREFIX = "b64_v1:"
    }
}

private fun pluginSecretKey(create: Boolean): SecretKey {
    val alias = "nexo_plugin2_secrets_v1"
    val provider = "AndroidKeyStore"
    val store = KeyStore.getInstance(provider).apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    check(create && !store.containsAlias(alias)) { "Plugin secret key unavailable" }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider).run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        generateKey()
    }
}
