package io.github.mangi.nexo.core

import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** One record per file. The legacy reader validates the complete document before any replacement. */
class TinkFileSlot(
    private val file: File,
    private val name: String,
    private val envelope: TinkEnvelope,
    private val legacy: (ByteArray) -> String,
) : AliasCredentialStore {
    override fun load(alias: String?): String? = synchronized(lock) {
        if (alias == null) return null
        require(alias == name)
        if (Files.notExists(file.toPath())) return null
        val bytes = file.readBytes()
        if (TinkEnvelope.isRecord(bytes)) return envelope.open(name, bytes.decodeToString())
        val clear = legacy(bytes)
        TinkEnvelope.migrateIfPossible { saveReplacing(name, clear, null) }
        clear
    }

    override fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String = synchronized(lock) {
        require(alias == name && retiredAlias == null)
        publish(envelope.seal(alias, secret), secret)
        name
    }

    override fun deleteAliases(vararg aliases: String) = synchronized(lock) {
        require(aliases.all { it == name })
        if (aliases.isNotEmpty()) Files.deleteIfExists(file.toPath())
        Unit
    }

    override fun encryptedSnapshot(alias: String): String? = synchronized(lock) {
        load(alias) ?: return null
        file.readText().also { check(it.startsWith(TinkEnvelope.PREFIX)) }
    }

    override fun restoreEncryptedSnapshot(alias: String, value: String?) = synchronized(lock) {
        require(alias == name)
        if (value == null) deleteAliases(alias) else publish(value, envelope.open(alias, value))
    }

    private fun publish(encoded: String, secret: String) {
        file.parentFile?.let { Files.createDirectories(it.toPath()) }
        val staged = File(file.parentFile, file.name + ".tmp")
        try {
            staged.outputStream().use { it.write(encoded.encodeToByteArray()); it.fd.sync() }
            val written = staged.readText()
            check(encoded == written && envelope.open(name, written) == secret)
            Files.move(staged.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            if (staged.isFile) Files.deleteIfExists(staged.toPath())
        }
    }

    private companion object {
        val lock = Any()
    }
}
