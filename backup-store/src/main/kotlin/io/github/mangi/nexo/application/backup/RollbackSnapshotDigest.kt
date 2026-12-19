package io.github.mangi.nexo.application.backup

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** A stable tree digest detects missing descendants as well as truncated DB files and WALs. */
internal object RollbackSnapshotDigest {
    fun of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        fun field(value: String) {
            digest.update(value.encodeToByteArray())
            digest.update(0)
        }
        fun visit(path: Path) {
            field(path.fileName.toString())
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            when {
                attrs.isRegularFile -> {
                    field("file:" + attrs.size())
                    Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                        var size = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                            size += count
                        }
                        if (size != attrs.size()) throw IOException("回滚文件读取不完整")
                    }
                }
                attrs.isDirectory -> {
                    val children = Files.newDirectoryStream(path).use { entries -> entries.sortedBy { it.fileName.toString() } }
                    field("directory:" + children.size)
                    children.forEach { visit(it) }
                }
                attrs.isSymbolicLink -> {
                    field("link")
                    field(Files.readSymbolicLink(path).toString())
                }
                else -> throw IOException("无效的回滚文件")
            }
        }
        visit(file.toPath())
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
