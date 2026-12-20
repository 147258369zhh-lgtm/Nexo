package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.TinkAliasStore
import io.github.mangi.nexo.core.TinkEnvelope

import android.content.Context
import android.util.Base64
import java.security.MessageDigest

object AutoBackupPassword {
    private const val ALIAS = "nexo_auto_backup_password_v1"
    private fun prefs(context: Context) = context.getSharedPreferences("nexo_auto_backup_secret", Context.MODE_PRIVATE)
    fun configured(context: Context) = prefs(context).contains("ciphertext")
    fun auditRevision(context: Context): String {
        val data = prefs(context).getString("ciphertext", "").orEmpty()
        return MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    private fun slots(context: Context) = TinkAliasStore(context, "nexo_auto_backup_secret") { _, raw ->
        val iv = Base64.decode(requireNotNull(prefs(context).getString("iv", null)), Base64.NO_WRAP)
        require(iv.size == 12)
        TinkEnvelope.legacyGcm(iv + Base64.decode(raw, Base64.NO_WRAP), TinkEnvelope.androidKey(ALIAS, false))
    }

    @Synchronized
    fun save(context: Context, password: String) {
        val store = slots(context)
        if (password.isEmpty()) store.deleteAliases("ciphertext", "iv")
        else store.saveReplacing("ciphertext", password, "iv")
    }

    @Synchronized
    fun read(context: Context): String? {
        val store = slots(context)
        val value = try {
            store.load("ciphertext")
        } catch (stop: java.util.concurrent.CancellationException) {
            throw stop
        } catch (stop: InterruptedException) {
            throw stop
        } catch (failure: Exception) {
            throw IllegalStateException("自动备份密码不可用，请在备份设置中重新设置", failure)
        }
        if (value != null && store.encryptedSnapshot("ciphertext")?.startsWith(TinkEnvelope.PREFIX) == true &&
            prefs(context).contains("iv")) store.deleteAliases("iv")
        return value
    }
}
