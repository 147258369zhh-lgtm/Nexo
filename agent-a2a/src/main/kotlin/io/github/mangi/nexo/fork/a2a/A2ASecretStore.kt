package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.core.TinkEnvelope
import io.github.mangi.nexo.core.TinkAliasStore

import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Alias-bound Tink envelopes, mirrored for the isolated endpoint process. */
class A2ASecretStore(context: Context, private val keyProvider: ((Boolean) -> SecretKey)? = null) : AliasCredentialStore {
    private val appContext = context.applicationContext ?: context
    // Rotation and revocation happen in the UI process; the isolated :a2a endpoint process
    // always reloads fresh ciphertext directly from the cross-process atomic snapshot.
    private val store = A2ACrossProcessPrefs(appContext, PREFERENCES_NAME)
    private val envelope = TinkEnvelope(PREFERENCES_NAME, ::key)
    fun save(alias: String, secret: String): String = saveReplacing(alias, secret, null)

    /** Encrypt first, then publish the replacement and remove the superseded alias in one edit. */
    override fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String {
        requireValidAlias(alias)
        retiredAlias?.let(::requireValidAlias)
        require(retiredAlias != alias)
        val payload = envelope.seal(alias, secret)
        if (retiredAlias != null) TinkAliasStore.verifyStaged(appContext, payload) { envelope.open(alias, it) == secret }
        check(
            store.mutate {
                putString(alias, payload)
                retiredAlias?.let(::remove)
            },
        ) { "连接凭据未保存" }
        return alias
    }

    override fun load(alias: String?): String? {
        if (alias == null) return null
        requireValidAlias(alias)
        val encoded = store.getString(alias, null) ?: return null
        if (encoded.startsWith(TinkEnvelope.PREFIX)) return envelope.open(alias, encoded)
        val plain = TinkEnvelope.legacyGcm(Base64.decode(encoded, Base64.NO_WRAP), key(false))
        val replacement = envelope.seal(alias, plain)
        TinkAliasStore.verifyStaged(appContext, replacement) { envelope.open(alias, it) == plain }
        check(store.mutate {
            // A concurrent rotation/revocation must win over the migration.
            check(getString(alias, null) == encoded) { "连接凭据已变更，请重试" }
            putString(alias, replacement)
        }) { "连接凭据迁移失败" }
        return plain
    }

    fun delete(alias: String?) {
        if (alias == null) return
        deleteAliases(alias)
    }

    /** Remove both aliases together so a revoked credential cannot be restored by fallback. */
    override fun deleteAliases(vararg aliases: String) {
        aliases.forEach(::requireValidAlias)
        check(store.mutate { aliases.forEach(::remove) }) { "连接凭据未删除" }
    }

    override fun encryptedSnapshot(alias: String): String? { requireValidAlias(alias); return store.getString(alias, null) }
    override fun restoreEncryptedSnapshot(alias: String, value: String?) {
        requireValidAlias(alias)
        check(store.mutate { putString(alias, value) }) { "连接凭据恢复失败" }
    }

    private fun key(create: Boolean): SecretKey = synchronized(KEY_LOCK) {
        keyProvider?.let { return it(create) }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_NAME, null) as? SecretKey)?.let { return it }
        check(create && !keyStore.containsAlias(KEY_NAME)) { "连接凭据密钥不可用，请重新授权" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_NAME,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private val KEY_LOCK = Any()
        private const val PREFERENCES_NAME = "nexo_a2a_secrets"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_NAME = "nexo_a2a_bearer_tokens_v1"
        private val ALIAS_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,63}")

        fun requireValidAlias(alias: String) {
            require(ALIAS_PATTERN.matches(alias)) { "Invalid A2A secret alias" }
        }
    }
}
