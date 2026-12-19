package io.github.zhh_lgtm.nexo.workspace.files

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

object WorkspaceFileAccess {
    data class Preview(val text: String, val truncated: Boolean, val binary: Boolean)

    fun boundary(root: File, path: String): File {
        val portable = portablePath(path)
        val selected = if (portable.isEmpty()) root else File(root, portable)
        val canonical = selected.canonicalFile
        require(canonical.toPath().startsWith(root.toPath()) &&
            canonical.toPath() == selected.absoluteFile.toPath().normalize()) { "WORKSPACE_PATH_OUTSIDE_ROOT" }
        return canonical
    }

    fun resolve(backend: FileToolBackend, boundary: File, path: String): String {
        val portable = portablePath(path)
        return File(backend.resolve(portable)).canonicalFile.path.also {
            require(File(it).toPath().startsWith(boundary.toPath())) { "WORKSPACE_PATH_OUTSIDE_ROOT" }
        }
    }

    private fun portablePath(path: String): String {
        val portable = path.replace('\\', '/').trim()
        require(!portable.startsWith('/') && !portable.matches(Regex("^[A-Za-z]:/.*")) &&
            portable.split('/').none { it == "." || it == ".." || '\u0000' in it }) { "WORKSPACE_PATH_OUTSIDE_ROOT" }
        return portable
    }

    fun validateName(name: String): String {
        val normalized = name.trim()
        require(normalized.isNotEmpty() && normalized != "." && normalized != "..") { "WORKSPACE_NAME_INVALID" }
        require(normalized.length <= 255) { "WORKSPACE_NAME_TOO_LONG" }
        require('/' !in normalized && '\\' !in normalized && '\u0000' !in normalized &&
            normalized.none(Char::isISOControl)) { "WORKSPACE_NAME_INVALID" }
        return normalized
    }

    fun copy(backend: FileToolBackend, source: String, stat: FileToolStat, output: OutputStream, checkActive: () -> Unit) {
        read(backend, source, stat, stat.sizeBytes, checkActive) { output.write(it) }
    }

    fun preview(backend: FileToolBackend, source: String, stat: FileToolStat, maxBytes: Int, checkActive: () -> Unit): Preview {
        require(maxBytes > 0)
        check(stat.sizeBytes >= 0) { "WORKSPACE_FILE_CHANGED" }
        val bytes = ByteArrayOutputStream(minOf(stat.sizeBytes, maxBytes.toLong(), 16_384L).toInt())
        val limit = minOf(stat.sizeBytes, maxBytes.toLong())
        read(backend, source, stat, limit, checkActive) { bytes.write(it) }
        val content = bytes.toByteArray()
        val truncated = limit < stat.sizeBytes
        val binary = content.any { it == 0.toByte() } || content.count { byte ->
            val value = byte.toInt() and 0xff
            value < 0x20 && value !in setOf(0x09, 0x0a, 0x0d)
        } > (content.size / 10).coerceAtLeast(1)
        var invalid = false
        val text = if (binary) "" else try {
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val input = ByteBuffer.wrap(content)
            val chars = java.nio.CharBuffer.allocate(content.size)
            val result = decoder.decode(input, chars, !truncated)
            if (result.isError) result.throwException()
            if (!truncated) {
                val flushed = decoder.flush(chars)
                if (flushed.isError) flushed.throwException()
            }
            chars.flip().toString()
        } catch (_: CharacterCodingException) {
            invalid = true
            ""
        }
        return Preview(text, truncated, binary || invalid)
    }

    private fun read(backend: FileToolBackend, source: String, stat: FileToolStat, limit: Long,
        checkActive: () -> Unit, consume: (ByteArray) -> Unit) {
        check(stat.kind == FileToolKind.FILE && stat.sizeBytes >= 0) { "WORKSPACE_NOT_FILE" }
        var offset = 0L
        while (offset < limit) {
            checkActive()
            val count = minOf(16 * 1024L, limit - offset).toInt()
            val chunk = backend.readBytes(source, offset, count)
            check(chunk.isNotEmpty() && chunk.size <= count) { "WORKSPACE_FILE_CHANGED" }
            checkActive()
            consume(chunk)
            offset += chunk.size
        }
        checkActive()
        check(backend.stat(source).let { it.kind == FileToolKind.FILE && it.revision == stat.revision && it.sizeBytes == stat.sizeBytes }) {
            "WORKSPACE_FILE_CHANGED"
        }
    }
}
