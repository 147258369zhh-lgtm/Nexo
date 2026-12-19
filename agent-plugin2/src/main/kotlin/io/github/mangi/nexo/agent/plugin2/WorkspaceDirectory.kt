package io.github.mangi.nexo.agent.plugin2

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Bind each lookup to the previously opened directory, including while creating missing parents. */
internal object WorkspaceDirectory {
    fun <T> use(root: File, directory: File, create: Boolean, block: (File) -> T): T {
        val path = directory.toPath()
        val base = root.toPath()
        if (path.normalize() != path || !path.startsWith(base)) denied()
        val parts = base.relativize(path).map { it.toString() }.filter(String::isNotEmpty)
        if (parts.any { it == "." || it == ".." }) denied()
        var current = open(root)
        try {
            for (name in parts) {
                val child = File(current.directory, name)
                if (create && !child.mkdir() && !Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) denied()
                val parent = current
                current = open(child)
                parent.close()
            }
            return block(current.directory)
        } finally {
            current.close()
        }
    }

    private class Handle(val directory: File, private val fd: ParcelFileDescriptor?) : AutoCloseable {
        override fun close() { fd?.close() }
    }

    private fun open(directory: File): Handle {
        // Host JVM tests have no Android descriptors. The Android path never falls back on failure.
        if (System.getProperty("java.vm.name") != "Dalvik") {
            if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) denied()
            return Handle(directory, null)
        }
        val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
        val raw = Os.open(directory.path, flags, 0)
        val fd = try {
            if (!OsConstants.S_ISDIR(Os.fstat(raw).st_mode)) denied()
            ParcelFileDescriptor.dup(raw)
        } finally {
            Os.close(raw)
        }
        return Handle(File("/proc/self/fd/" + fd.fd), fd)
    }

    private fun denied(): Nothing =
        throw Plugin2InvocationDenied("检测到工作区外部符号链接越界", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
}
