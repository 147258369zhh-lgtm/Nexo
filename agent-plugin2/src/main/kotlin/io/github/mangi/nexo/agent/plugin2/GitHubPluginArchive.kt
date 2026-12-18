package io.github.mangi.nexo.agent.plugin2

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile

object GitHubPluginArchive {
    // Keep these limits in sync with Plugin2Validator.validateDirectory.
    private const val MAX_FILES = 500
    private const val MAX_BYTES = 24L * 1024 * 1024
    private val repositoryPattern = Regex("[A-Za-z0-9_.-]{1,100}")
    private val objectId = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

    fun extract(
        archive: File,
        repositoryName: String,
        commitSha: String,
        directory: String,
        destination: File,
        manifestBlobSha: String,
    ) {
        require(repositoryPattern.matches(repositoryName) && repositoryName !in setOf(".", "..")) { "仓库名称无效" }
        require(objectId.matches(commitSha) && objectId.matches(manifestBlobSha) && commitSha.length == manifestBlobSha.length) {
            "Git 对象 ID 无效"
        }
        val repoRoot = "$repositoryName-${commitSha.lowercase()}"
        val selected = when (directory) {
            "", "." -> repoRoot
            else -> {
                safeSegments(directory)
                "$repoRoot/$directory"
            }
        }
        require(Files.isDirectory(destination.toPath(), NOFOLLOW_LINKS)) { "暂存目录不存在或为链接" }
        val root = destination.toPath().toRealPath()
        Files.newDirectoryStream(root).use { require(!it.iterator().hasNext()) { "暂存目录必须为空" } }

        @Suppress("DEPRECATION")
        ZipFile(archive).use { zip ->
            val files = selectedFiles(zip, repoRoot, selected)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = MAX_BYTES
            try {
                for ((path, entry) in files) {
                    val target = root.resolve(path)
                    require(target.startsWith(root)) { "插件文件超出暂存目录" }
                    Files.createDirectories(target.parent)
                    val digest = if (path == "plugin.json") {
                        MessageDigest.getInstance(if (manifestBlobSha.length == 40) "SHA-1" else "SHA-256").apply {
                            update("blob ${entry.size}\u0000".toByteArray(Charsets.US_ASCII))
                        }
                    } else null
                    val crc = CRC32()
                    var size = 0L
                    zip.getInputStream(entry).use { input ->
                        Files.newOutputStream(target, CREATE_NEW, WRITE).use { output ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                size += n
                                remaining -= n
                                require(remaining >= 0 && size <= entry.size) { "插件实际大小超出限额或 ZIP 声明" }
                                digest?.update(buffer, 0, n)
                                crc.update(buffer, 0, n)
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    require(size == entry.size && crc.value == entry.crc) { "插件文件长度或 CRC 不匹配：$path" }
                    if (digest != null) {
                        val actual = digest.digest().joinToString("") { "%02x".format(it) }
                        require(actual.equals(manifestBlobSha, ignoreCase = true)) { "plugin.json 与已检查的 Git blob 不匹配" }
                    }
                }
            } catch (failure: Throwable) {
                // The caller owns this initially empty, private directory. Keep it reusable after failure.
                try {
                    Files.walk(root).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).filter { it != root }.forEach(Files::delete)
                    }
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }

    private fun selectedFiles(zip: ZipFile, repoRoot: String, selected: String): Map<String, ZipArchiveEntry> {
        val files = linkedMapOf<String, ZipArchiveEntry>()
        val ancestors = hashSetOf<String>()
        val paths = ArchivePath("")
        var remaining = MAX_BYTES
        for (entry in zip.entries) {
            val name = entry.name.removeSuffix("/")
            require(name == repoRoot || name.startsWith("$repoRoot/")) { "ZIP 根目录与仓库提交不匹配" }
            if (name == selected || selected.startsWith("$name/")) {
                require(entry.isDirectory && ancestors.add(name)) { "插件目录路径冲突：$name" }
                checkType(entry)
                continue
            }
            if (!name.startsWith("$selected/")) continue
            val relative = name.substring(selected.length + 1)
            checkType(entry)
            paths.register(safeSegments(relative), entry.isDirectory)
            if (entry.isDirectory) continue
            require(zip.canReadEntryData(entry)) { "不支持的 ZIP 条目：$relative" }
            require(files.size < MAX_FILES && entry.size in 0..remaining) { "插件超过 500 个文件或 24 MiB" }
            remaining -= entry.size
            files[relative] = entry
        }
        require("plugin.json" in files) { "所选目录缺少 plugin.json" }
        return files
    }

    private fun checkType(entry: ZipArchiveEntry) {
        val type = entry.unixMode and UnixStat.FILE_TYPE_FLAG
        val expected = if (entry.isDirectory) UnixStat.DIR_FLAG else UnixStat.FILE_FLAG
        require(!entry.isUnixSymlink && (type == 0 || type == expected)) { "不支持链接或特殊文件：${entry.name}" }
        require(!entry.isDirectory || entry.size == 0L) { "ZIP 目录含有文件数据：${entry.name}" }
    }

    private fun safeSegments(path: String): List<String> {
        require('\\' !in path && ':' !in path && path.none(Char::isISOControl)) { "无效的插件路径" }
        return path.split('/').also { parts ->
            require(parts.none { it.isEmpty() || it == "." || it == ".." }) { "无效的插件路径片段" }
        }
    }

    // ZIPs can omit directory entries, or list them after their children.
    private class ArchivePath(val spelling: String) {
        private val children = mutableMapOf<String, ArchivePath>()
        private var explicit = false
        private var directory = true

        fun register(parts: List<String>, isDirectory: Boolean) {
            var node = this
            for (part in parts) {
                require(node.directory) { "文件与目录路径冲突" }
                node = node.children.getOrPut(part.lowercase()) { ArchivePath(part) }
                require(node.spelling == part) { "插件路径存在大小写冲突" }
            }
            require(!node.explicit && (isDirectory || node.children.isEmpty())) { "插件路径重复或与目录冲突" }
            node.explicit = true
            node.directory = isDirectory
        }
    }
}
