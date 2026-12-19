package io.github.mangi.nexo.agent.terminal

import java.io.File

/**
 * 会话输入目录（App 私密工作区）在 Linux 命名空间中固定出现在 /nexo-inputs。
 *
 * 用户在会话里引用的文件来自 Android 路径或 content:// URI。只有位于该目录下的 Android
 * 绝对路径才有确定的 Linux 路径；手机 URI、相对路径和工作区外路径都没有 Linux 对应物，
 * 不能当成 Linux 路径猜测或伪造成功。
 */
object TerminalInputPathMapping {
    data class Input(val hostRoot: String, val guestRoot: String, val guestPath: String) {
        /** Reject symlinks crossing either the project binding or the referenced path. */
        fun hostFile(inputsRoot: File): File? {
            val shared = inputsRoot.canonicalFile
            val relativeRoot = File(hostRoot).toPath().relativeToInputRoot(inputsRoot) ?: return null
            val root = shared.resolve(relativeRoot)
            if (java.nio.file.Files.isSymbolicLink(inputsRoot.toPath()) || root.canonicalFile != root) return null
            val relative = guestPath.removePrefix(guestRoot).removePrefix("/")
            val file = root.resolve(relative)
            return file.takeIf { it.canonicalFile == it && (it.isFile || it.isDirectory) && it.canRead() }
        }

        private fun java.nio.file.Path.relativeToInputRoot(root: File): String? =
            if (startsWith(root.toPath())) root.toPath().relativize(this).toString() else null
    }

    fun input(rawPath: String, inputsRoot: String, projectRoot: String?): Input? {
        if (projectRoot != null) {
            val path = linuxPath(projectRoot, rawPath, TerminalRuntime.LINUX_WORKSPACE_PATH)
            if (path != null) return Input(projectRoot, TerminalRuntime.LINUX_WORKSPACE_PATH, path)
        }
        val path = linuxPath(inputsRoot, rawPath) ?: return null
        val projects = "${TerminalRuntime.LINUX_INPUTS_PATH}/projects"
        if (path == projects || path.startsWith("$projects/")) return null
        return Input(inputsRoot, TerminalRuntime.LINUX_INPUTS_PATH, path)
    }

    fun attachedInput(rawPath: String, inputsRoot: String, projectRoot: String?, attachedPaths: Set<String>): Input? {
        if (rawPath !in attachedPaths) return null
        return input(rawPath, inputsRoot, projectRoot)
    }

    fun linuxPath(androidWorkspaceRoot: String, rawPath: String, guestRoot: String = TerminalRuntime.LINUX_INPUTS_PATH): String? {
        if (rawPath.any(Char::isISOControl) || "://" in rawPath || ".." in rawPath.split('/')) return null
        if (!rawPath.startsWith('/')) return null
        val root = normalizeAbsolute(androidWorkspaceRoot) ?: return null
        val normalized = normalizeAbsolute(rawPath) ?: return null
        val relative = when {
            normalized == root -> ""
            normalized.startsWith("$root/") -> normalized.removePrefix("$root/")
            else -> return null
        }
        return if (relative.isEmpty()) {
            guestRoot
        } else {
            "$guestRoot/$relative"
        }
    }

    private fun normalizeAbsolute(raw: String): String? {
        if (!raw.startsWith('/') || ".." in raw.split('/')) return null
        return "/" + raw.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }
}

