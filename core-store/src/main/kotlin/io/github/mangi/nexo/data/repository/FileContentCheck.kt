package io.github.mangi.nexo.data.repository

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** AtomicFile.finishWrite can return even when the rename failed. Compare without allocating a second image. */
internal fun File.hasExactBytes(expected: ByteArray): Boolean {
    val path = toPath()
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) != expected.size.toLong()) return false
    return Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(minOf(64 * 1024, expected.size))
        var offset = 0
        while (offset < expected.size) {
            val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
            if (count <= 0) return false
            for (i in 0 until count) if (buffer[i] != expected[offset + i]) return false
            offset += count
        }
        input.read() == -1
    }
}
