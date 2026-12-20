package io.github.mangi.nexo.core

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import java.io.File
import java.util.Base64
import java.util.concurrent.CancellationException

/** SharedPreferences slots keep their original names so rollback snapshots and restore stay opaque. */
class TinkAliasStore(
    context: Context,
    domain: String,
    private val envelope: TinkEnvelope = TinkEnvelope(domain),
    private val binding: ByteArray = ByteArray(0),
    private val legacy: ((alias: String, encoded: String) -> String)? = null,
) : AliasCredentialStore {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences(domain, Context.MODE_PRIVATE)

    override fun load(alias: String?): String? = synchronized(lock) {
        if (alias == null) return null
        val encoded = encryptedSnapshot(alias) ?: return null
        if (encoded.startsWith(TinkEnvelope.PREFIX)) return envelope.open(alias, encoded, binding)
        val value = checkNotNull(legacy) { "不支持的密钥格式" }(alias, encoded)
        try {
            val replacement = envelope.seal(alias, value, binding)
            verifyStaged(app, replacement) { envelope.open(alias, it, binding) == value }
            check(encryptedSnapshot(alias) == encoded) { "凭据已被修改" }
            publish(mapOf(alias to replacement))
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException) throw failure
            if (encryptedSnapshot(alias) != encoded) throw failure
            AndroidAgentLogger.warnThrottled("secret-migration") { "凭据升级未完成，保留旧值并在下次访问时重试" }
        }
        value
    }

    override fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String = synchronized(lock) {
        require(alias != retiredAlias)
        val encoded = envelope.seal(alias, secret, binding)
        if (retiredAlias != null) verifyStaged(app, encoded) { envelope.open(alias, it, binding) == secret }
        val changes = mutableMapOf<String, String?>(alias to encoded)
        if (retiredAlias != null) changes[retiredAlias] = null
        publish(changes)
        alias
    }

    override fun deleteAliases(vararg aliases: String) = synchronized(lock) {
        publish(aliases.associateWith { null })
    }

    override fun encryptedSnapshot(alias: String): String? = synchronized(lock) { prefs.getString(alias, null) }

    override fun restoreEncryptedSnapshot(alias: String, value: String?) = synchronized(lock) {
        publish(mapOf(alias to value))
    }

    private fun publish(changes: Map<String, String?>) {
        val previous = changes.keys.associateWith { encryptedSnapshot(it) }
        fun commit(values: Map<String, String?>): Boolean {
            val edit = prefs.edit()
            values.forEach { (name, value) -> edit.putString(name, value) }
            return edit.commit() && values.all { (name, value) -> encryptedSnapshot(name) == value }
        }
        try {
            check(commit(changes)) { "凭据保存失败" }
        } catch (failure: Exception) {
            // commit(false) can still change the in-memory map.
            if (!commit(previous)) failure.addSuppressed(IllegalStateException("凭据回滚失败"))
            throw failure
        }
    }

    companion object {
        private val lock = Any()

        fun verifyStaged(context: Context, encoded: String, verify: (String) -> Boolean) {
            val staged = File.createTempFile("vault-", ".staged", context.cacheDir)
            try {
                staged.outputStream().use { it.write(encoded.encodeToByteArray()); it.fd.sync() }
                val written = staged.readText()
                check(written == encoded && verify(written)) { "凭据迁移校验失败" }
            } finally {
                if (!staged.delete()) AndroidAgentLogger.warn("凭据暂存密文清理失败")
            }
        }

        fun legacyPrefs(context: Context, domain: String, keyAlias: String): TinkAliasStore =
            TinkAliasStore(context, domain) { _, encoded ->
                TinkEnvelope.legacyGcm(Base64.getDecoder().decode(encoded), TinkEnvelope.androidKey(keyAlias, false))
            }
    }
}
