package io.github.mangi.nexo.agent.plugin2

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object PluginPackageFiles {
    fun versions(dir: File): List<String> = archives(dir).map { it.nameWithoutExtension }

    private fun archives(dir: File): List<File> = dir.listFiles()
        ?.filter { it.isFile && it.extension == "zip" }
        ?.sortedWith(compareByDescending<File> { Files.getLastModifiedTime(it.toPath()) }.thenBy { it.name })
        .orEmpty()

    fun snapshot(dir: File, snapDir: File, version: String, upstream: String?) {
        if (!dir.isDirectory) return
        snapDir.mkdirs()
        val snapZip = File(snapDir, "$version.zip")
        val pending = File.createTempFile("snapshot-", ".new", snapDir)
        try {
            zipDirectory(dir, pending, upstream)
            Files.move(pending.toPath(), snapZip.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
        // Retain at most 5 recent snapshots per plugin
        archives(snapDir).drop(5).forEach { it.delete() }
    }

    fun copyDirectory(src: File, dst: File) {
        val root = src.canonicalFile.toPath()
        src.walkTopDown().onEnter { folder ->
            require(Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                folder.canonicalFile.toPath().startsWith(root)) { "插件包目录不可包含链接" }
            true
        }.onFail { _, error -> throw error }.forEach { file ->
            val rel = file.relativeTo(src).invariantSeparatorsPath
            if (rel.isEmpty()) return@forEach
            val out = File(dst, rel)
            if (file.isDirectory) check(out.mkdirs() || out.isDirectory) { "无法复制插件目录" }
            else {
                require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    file.canonicalFile.toPath().startsWith(root)) { "插件包只允许普通文件" }
                Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use {
                    Files.copy(it, out.toPath())
                }
            }
        }
    }

    private fun zipDirectory(src: File, outZip: File, upstream: String?) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            if (upstream != null) zos.setComment(upstream)
            src.walkTopDown().filter { it.isFile }.forEach { file ->
                val entryName = file.relativeTo(src).invariantSeparatorsPath
                zos.putNextEntry(ZipEntry(entryName))
                FileInputStream(file).use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }

    fun extract(input: InputStream, destDir: File) {
        val destCanonical = destDir.canonicalFile
        var entries = 0
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries++
                require(entries <= 800) { "压缩包文件过多" }
                val out = File(destDir, entry.name).canonicalFile
                require(out.path.startsWith(destCanonical.path + File.separator)) {
                    "检测到非法 Zip 路径穿越：${entry.name}"
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val read = zis.read(buf)
                            if (read <= 0) break
                            totalBytes += read
                            require(totalBytes <= 64L * 1024L * 1024L) { "解压体积超过 64MB 上限" }
                            fos.write(buf, 0, read)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
    }
}
