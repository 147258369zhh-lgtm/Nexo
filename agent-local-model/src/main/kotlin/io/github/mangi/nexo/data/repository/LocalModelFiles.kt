package io.github.mangi.nexo.data.repository

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object LocalModelFiles {
    private const val MAX_FILE_NAME_LENGTH = 180

    internal fun validSegment(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == ':' || it < ' ' }

    internal fun child(directory: File, name: String): File {
        require(validSegment(name)) { "本地模型文件名无效" }
        val child = directory.resolve(name)
        require(!Files.isSymbolicLink(child.toPath()) && child.canonicalFile.parentFile == directory.canonicalFile) {
            "本地模型路径越界"
        }
        return child
    }

    internal fun directory(parent: File, name: String): File =
        child(parent, name).also { check(it.isDirectory || it.mkdirs() || it.isDirectory) }

    internal fun checkTree(root: File) {
        Files.walk(root.toPath()).use { paths ->
            paths.forEach { check(!Files.isSymbolicLink(it)) { "模型目录包含符号链接" } }
        }
    }

    internal fun isArchive(name: String): Boolean =
        listOf(".zip", ".tar.bz2", ".tar.gz", ".tar.xz", ".tgz").any { name.endsWith(it, ignoreCase = true) }

    fun formatFromUrl(value: String): LocalModelFormat? {
        val path = value.toHttpUrlOrNull()?.pathSegments?.lastOrNull().orEmpty()
        return LocalModelFormat.fromFileName(path) ?: LocalModelFormat.ONNX.takeIf { isArchive(path) }
    }

    fun shortHash(value: String, length: Int): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(length.coerceIn(4, 64))

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return String.format(Locale.US, "%.1f %s", value, units[index])
    }

    fun safeFileName(value: String): String {
        val base = value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.')
        require(base.isNotBlank()) { "文件名无效" }
        if (base.length <= MAX_FILE_NAME_LENGTH) return base
        // 截断时保留扩展名，否则超长文件名会让模型格式判断失效。
        val dot = base.lastIndexOf('.')
        val extension = if (dot > 0) base.substring(dot).take(16) else ""
        return base.take(MAX_FILE_NAME_LENGTH - extension.length) + extension
    }

    fun sha256(file: File, checkActive: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                checkActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
