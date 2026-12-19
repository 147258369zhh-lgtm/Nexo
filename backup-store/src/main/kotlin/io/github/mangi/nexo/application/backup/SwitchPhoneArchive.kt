package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.security.MessageDigest

/** The exporter and verifier use the same names, exclusions and digest format. */
class SwitchPhoneArchive(private val approvalDirectory: String) {
    private val DRIVE_PREFIX = Regex("^[A-Za-z]:")
    private val RAW_DB_SUFFIXES = listOf(".db", ".db-wal", ".db-shm", ".db-journal", "-wal", "-shm", "-journal")

    fun isForbiddenArchivePath(path: String): Boolean {
        val lower = path.lowercase()
        if (RAW_DB_SUFFIXES.any { lower.endsWith(it) }) return true
        if ("/proot/" in lower || lower.startsWith("proot/") || "/rootfs/" in lower) return true
        if (lower.contains("terminal/proot") || lower.contains("terminal-user/proot")) return true
        if (lower.contains("local_models/models/") ||
            lower.contains("local_models/downloads/") ||
            lower.contains("local_models/litert-cache/") ||
            lower.contains("local_models/mnn-cache/")
        ) return true
        if (lower.contains(approvalDirectory.lowercase())) return true
        if (lower.contains("androidx.work.workdb") || lower.contains("nexo_auto_backup_secret")) return true
        if (lower.contains("eta-portable-secrets") || lower.contains("nexo-portable-secrets")) return true
        if (lower.contains("mcp-oauth-v1") || lower.contains("nexo_mcp_protected_secrets")) return true
        return false
    }

    fun modulePayloadEntry(module: BackupModuleId): String = "modules/${module.wireId}.json"

    fun resourceEntryPrefix(module: BackupModuleId): String = "resources/${module.wireId}/"

    fun normalizeArchiveEntry(raw: String): String {
        if (raw.isBlank() || raw.startsWith('/') || '\\' in raw || '\u0000' in raw ||
            DRIVE_PREFIX.containsMatchIn(raw) || raw.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) {
            throw NexoBackupException("备份条目路径无效")
        }
        return raw
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun moduleSha256(entries: List<SwitchPhoneEntryManifest>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        entries.sortedBy { it.path }.forEach { entry ->
            digest.update(entry.path.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(entry.sha256.toByteArray(Charsets.US_ASCII))
            digest.update('\n'.code.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
