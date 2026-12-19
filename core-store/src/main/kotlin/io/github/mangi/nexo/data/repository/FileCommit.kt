package io.github.mangi.nexo.data.repository

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * AtomicFile 的正常路径在 Android 上完成原子替换。部分 Robolectric/Windows
 * 运行时会把 .new 留在磁盘上却不抛异常，此时必须核对并完成提交，避免一次看似
 * 成功的写入随后读回旧内容，进而破坏 revision 并发保护。
 */
internal fun AtomicFile.ensureFileCommitted(expected: ByteArray) {
    val target = baseFile
    if (target.hasExactBytes(expected)) return

    // Never truncate the last good copy if the atomic replacement cannot be completed.
    val pending = File(target.path + ".new")
    if (!pending.hasExactBytes(expected)) throw IOException("File replacement was not staged")
    Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    if (!target.hasExactBytes(expected)) throw IOException("AtomicFile did not commit the replacement")
}
