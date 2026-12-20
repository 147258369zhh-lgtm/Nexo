package io.github.mangi.nexo.agent.browser

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.Base64

/** One uncommitted browser download. Neither the encoded nor the decoded file accumulates here. */
internal class BrowserDownloadWriter(
    private val bridge: BrowserFileTransferBridge,
    suggested: String?,
    mimeType: String?,
    private val url: String,
    private val fallback: File?,
) : Closeable {
    private val mime = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    private val name = bridge.sanitizeFileName(suggested, url, mime)
    private var partial: File? = null
    private var size = 0L

    fun decode(input: String, start: Int, base64: Boolean) {
        val file = partial ?: newPart().also { partial = it }
        FileOutputStream(file, true).use { stream ->
            val buffer = ByteArray(64 * 1024)
            var used = 0
            fun flush() {
                if (used == 0) return
                val decoded = if (base64) Base64.getDecoder().decode(buffer.copyOf(used)) else buffer
                val count = if (base64) decoded.size else used
                if (size + count > bridge.maxDownloadBytes) throw IOException("DOWNLOAD_TOO_LARGE")
                stream.write(decoded, 0, count)
                size += count
                used = 0
            }
            var pos = start
            while (pos < input.length) {
                val c = input[pos++]
                when {
                    c == '%' && url.startsWith("data:") -> {
                        require(pos + 2 <= input.length)
                        buffer[used++] = (input[pos++].digitToInt(16) * 16 + input[pos++].digitToInt(16)).toByte()
                    }
                    base64 && c.isWhitespace() -> continue
                    c.code <= 127 -> buffer[used++] = c.code.toByte()
                    else -> {
                        require(!base64)
                        val point = input.codePointAt(pos - 1)
                        if (used > buffer.size - 4) flush()
                        val bytes = String(Character.toChars(point)).toByteArray()
                        bytes.copyInto(buffer, used)
                        used += bytes.size
                        pos += Character.charCount(point) - 1
                    }
                }
                if (used == buffer.size) {
                    if (base64 && buffer.last() == '='.code.toByte()) require(pos == input.length)
                    flush()
                }
            }
            flush()
        }
    }

    private fun newPart(): File {
        val dir = bridge.getDownloadRootDir() ?: fallback ?: throw IOException("DOWNLOAD_ROOT_UNAVAILABLE")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("DOWNLOAD_ROOT_UNAVAILABLE")
        return File.createTempFile(".nexo-", ".part", dir)
    }

    fun publish(): BrowserDownloadRecord {
        val file = partial ?: throw IOException("DOWNLOAD_EMPTY")
        if (size == 0L) throw IOException("DOWNLOAD_EMPTY")
        if (size > bridge.maxDownloadBytes) throw IOException("DOWNLOAD_TOO_LARGE")
        if (file.length() != size) throw IOException("DOWNLOAD_WRITE_FAILED")
        val target = synchronized(bridge) {
            val destination = bridge.allocateUniqueFile(requireNotNull(file.parentFile), name)
            Files.move(file.toPath(), destination.toPath())
            partial = null
            destination
        }
        return bridge.recordSavedFile(target, url, mime)
    }

    fun reject(failure: Exception): BrowserDownloadRecord {
        close()
        val reason = when {
            failure is IllegalArgumentException -> if (url.startsWith("data:")) "DATA_DECODE_FAILED" else "BLOB_DECODE_FAILED"
            failure.message?.startsWith("DOWNLOAD_") == true -> failure.message.orEmpty()
            else -> "DOWNLOAD_WRITE_FAILED"
        }
        return bridge.recordFailedDownload(url, name, mime, reason)
    }

    override fun close() {
        partial?.let { file ->
            if (!file.delete() && file.exists()) android.util.Log.w("BrowserDownload", "Could not remove incomplete file")
        }
        partial = null
    }
}
