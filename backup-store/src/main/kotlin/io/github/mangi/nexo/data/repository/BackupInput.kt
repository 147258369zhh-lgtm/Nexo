package io.github.mangi.nexo.data.repository

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream

internal fun PushbackInputStream.peekBackupBytes(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var count = 0
    while (count < limit) {
        val read = read(bytes, count, limit - count)
        if (read < 0) break
        if (read == 0) throw NexoBackupException("无法读取备份文件头")
        count += read
    }
    if (count > 0) unread(bytes, 0, count)
    return bytes.copyOf(count)
}

internal fun ByteArray.isZipHeader(): Boolean = size >= 4 && this[0] == 'P'.code.toByte() && this[1] == 'K'.code.toByte()

/** The import and preview paths must select the same reader for a given document. */
object BackupInput {
    suspend fun read(
        input: InputStream,
        password: String?,
        eta: suspend (InputStream) -> NexoBackupSummary,
        logical: suspend (InputStream) -> NexoBackupSummary,
        archive: suspend (InputStream, Boolean) -> NexoBackupSummary,
    ): NexoBackupSummary {
        val probe = PushbackInputStream(BufferedInputStream(input), 2048)
        val prefix = probe.peekBackupBytes(64)
        return when {
            isRetiredBackupContainer(prefix) -> eta(probe)
            isJson(prefix) -> if (isEtaJson(probe.peekBackupBytes(2048))) eta(probe) else logical(probe)
            NexoBackupEncryptedInputStream.hasMagic(prefix) -> {
                val secret = password?.takeIf(String::isNotEmpty) ?: throw NexoBackupException("此备份已加密，请输入备份密码")
                NexoBackupEncryptedInputStream(probe, secret).use { decrypted ->
                    val decoded = PushbackInputStream(BufferedInputStream(decrypted), 64)
                    if (isJson(decoded.peekBackupBytes(64))) logical(decoded).copy(encrypted = true)
                    else archive(decoded, true)
                }
            }
            prefix.isZipHeader() -> archive(probe, false)
            else -> throw NexoBackupException("无法识别备份格式")
        }
    }

    private fun isJson(prefix: ByteArray): Boolean = prefix
        .dropWhile { it == ' '.code.toByte() || it == '\n'.code.toByte() || it == '\r'.code.toByte() || it == '\t'.code.toByte() }
        .firstOrNull() == '{'.code.toByte()

    private fun isEtaJson(prefix: ByteArray): Boolean = String(prefix, Charsets.UTF_8)
        .contains("\"format\"\\s*:\\s*\"eta-backup\"".toRegex())
}
