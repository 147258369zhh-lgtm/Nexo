package io.github.mangi.nexo.data.repository

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** MCP 凭据只以 Android Keystore 密文保存在 App 私有偏好中。 */
class McpSecretStore(
    context: Context,
    private val unavailableMessage: () -> String,
    private val keyProvider: (create: Boolean) -> SecretKey = ::secretKey,
) {
    private val context = context.applicationContext
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun bearerToken(serverId: String): String? = decrypt(preferences, tokenKey(serverId))

    private val protectedPreferences = this.context.getSharedPreferences(PROTECTED_PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun credentialGeneration(serverId: String): String? = protectedPreferences.getString("generation_$serverId", null)

    @SuppressLint("UseKtx")
    fun setCredentialGeneration(serverId: String, value: String?) {
        check(protectedPreferences.edit().putString("generation_$serverId", value).commit()) { "MCP 凭据版本保存失败" }
    }

    @Synchronized
    fun protectedCredential(serverId: String, authorizationType: String, endpoint: String): McpCredential? {
        val key = protectedKey(serverId)
        val raw = decrypt(protectedPreferences, key, protectedBinding(serverId, authorizationType, endpoint)) ?: return null
        return try {
            val body = JSONObject(raw)
            when (authorizationType) {
                McpAuthorizationType.HEADERS -> McpCredential.Headers(body.keys().asSequence().associateWith(body::getString))
                McpAuthorizationType.STDIO_ENV -> McpCredential.StdioEnvironment(body.keys().asSequence().associateWith { body.getString(it) })
                McpAuthorizationType.URL_KEY -> McpCredential.UrlKey(body.getString("name"), body.getString("value"))
                else -> error("Invalid MCP credential type")
            }
        } catch (_: Exception) {
            throw unavailable()
        }
    }

    @Synchronized
    fun setProtectedCredential(serverId: String, endpoint: String, credential: McpCredential) {
        val body = when (credential) {
            is McpCredential.Headers -> JSONObject(credential.headers)
            is McpCredential.StdioEnvironment -> JSONObject(credential.values)
            is McpCredential.UrlKey -> JSONObject().put("name", credential.parameterName).put("value", credential.value)
        }
        val encoded = encrypt(body.toString(), protectedBinding(serverId, credential.authorizationType, endpoint))
        restoreProtectedEncryptedSnapshot(serverId, encoded)
    }

    @Synchronized
    fun protectedEncryptedSnapshot(serverId: String): String? = protectedPreferences.getString(protectedKey(serverId), null)

    @Synchronized
    @SuppressLint("UseKtx")
    fun restoreProtectedEncryptedSnapshot(serverId: String, encoded: String?) {
        check(protectedPreferences.edit().putString(protectedKey(serverId), encoded).commit()) { "MCP 凭据保存失败" }
    }

    @Synchronized
    fun oauthBinding(serverId: String, createdAt: Long, resource: String): String? =
        decrypt(protectedPreferences, oauthKey(serverId), oauthBindingAad(serverId, createdAt, resource))

    @Synchronized
    fun setOAuthBinding(serverId: String, createdAt: Long, resource: String, json: String) =
        restoreOAuthBinding(serverId, encrypt(json, oauthBindingAad(serverId, createdAt, resource)))

    @Synchronized
    fun oauthBindingSnapshot(serverId: String): String? = protectedPreferences.getString(oauthKey(serverId), null)

    @Synchronized
    @SuppressLint("UseKtx")
    fun restoreOAuthBinding(serverId: String, encoded: String?) {
        check(protectedPreferences.edit().putString(oauthKey(serverId), encoded).commit()) { "MCP OAuth 配置保存失败" }
    }

    private fun oauthKey(serverId: String) = "oauth_binding_$serverId"

    private fun oauthBindingAad(serverId: String, createdAt: Long, resource: String) =
        JSONObject().put("type", "mcp-oauth-binding-v1").put("id", serverId).put("createdAt", createdAt)
            .put("resource", resource).toString().toByteArray(Charsets.UTF_8)

    private fun protectedKey(serverId: String) = "protected_$serverId"

    private fun protectedBinding(serverId: String, authorizationType: String, endpoint: String) =
        JSONObject().put("id", serverId).put("auth", authorizationType).put("endpoint", endpoint).toString().toByteArray(Charsets.UTF_8)

    private fun unavailable() = McpCredentialsUnavailable(unavailableMessage())

    private fun decrypt(storage: android.content.SharedPreferences, key: String, binding: ByteArray? = null): String? {
        if (!storage.contains(key)) return null
        return try {
            val encoded = requireNotNull(storage.getString(key, null))
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(false), GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES))
            binding?.let { cipher.updateAAD(it) }
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES)
                .toString(Charsets.UTF_8).also { require(it.isNotBlank()) }
        } catch (_: Exception) {
            throw unavailable()
        }
    }

    private fun encrypt(value: String, binding: ByteArray? = null): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider(true))
        binding?.let { cipher.updateAAD(it) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    fun credentialStatus(serverId: String): McpCredentialStatus = try {
        if (bearerToken(serverId) == null) McpCredentialStatus.MISSING else McpCredentialStatus.AVAILABLE
    } catch (_: McpCredentialsUnavailable) {
        McpCredentialStatus.UNAVAILABLE
    }

    /** 回滚使用原密文，重填/删除凭据不需要先解密已经失效的旧值。 */
    @Synchronized
    fun encryptedSnapshot(serverId: String): String? = preferences.getString(tokenKey(serverId), null)

    @Synchronized
    @SuppressLint("UseKtx") // 必须检查 commit 的返回值；KTX edit 不返回写入是否成功。
    fun restoreEncryptedSnapshot(serverId: String, encoded: String?) {
        check(preferences.edit().putString(tokenKey(serverId), encoded).commit()) { "MCP 凭据恢复失败" }
    }

    @Synchronized
    fun setBearerToken(serverId: String, token: String) {
        val normalized = token.trim()
        if (normalized.isBlank()) {
            clear(serverId)
            return
        }
        restoreEncryptedSnapshot(serverId, encrypt(normalized))
    }

    @Synchronized
    fun clear(serverId: String) {
        check(preferences.edit().remove(tokenKey(serverId)).commit()) { "MCP 凭据删除失败" }
    }

    private fun tokenKey(serverId: String): String = "bearer_$serverId"

    companion object {
        const val PROTECTED_PREFERENCES_NAME = "nexo_mcp_protected_secrets"

        @Synchronized
        fun secretKey(create: Boolean): SecretKey {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            check(create) { "MCP credential key unavailable" }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                )
                generateKey()
            }
        }

        const val PREFERENCES_NAME = "nexo_mcp_secrets"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "nexo_mcp_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}

enum class McpCredentialStatus { MISSING, AVAILABLE, UNAVAILABLE }

class McpCredentialsUnavailable(message: String) : IllegalStateException(message)
