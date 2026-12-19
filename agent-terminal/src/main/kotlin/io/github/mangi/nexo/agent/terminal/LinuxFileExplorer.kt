package io.github.mangi.nexo.agent.terminal

import java.io.File
import java.nio.file.Files

/**
 * 面向用户的 Linux rootfs 只读文件浏览后端。
 *
 * Root (Chroot) 环境在宿主侧直接映射 `/workspace`、`/nexo-inputs`、`/workspace/mounts/<name>`
 * 等真实挂载目录，并把 guest 绝对符号链接按 `rootfsDir` 解析；免 Root 环境通过 PRoot 访问 guest 路径，
 * 保留符号链接、工作区和共享目录的 Linux 语义。
 */
object LinuxFileExplorer {
    const val DEFAULT_MAX_READ_BYTES = 256L * 1024L

    // 脚本内约定退出码；其余非零退出码一律视为命令失败。
    private const val EXIT_NOT_DIRECTORY = 41
    private const val EXIT_UNREADABLE = 42
    private const val MAX_SYMLINK_HOPS = 16

    data class Entry(
        val name: String,
        val isDir: Boolean,
        val sizeBytes: Long,
        val mtimeEpochSeconds: Long,
    )

    sealed interface ListResult {
        data class Success(val entries: List<Entry>) : ListResult
        data object NotInstalled : ListResult
        data object NotDirectory : ListResult
        data object Unreadable : ListResult
        data object CommandFailed : ListResult
    }

    sealed interface ReadResult {
        data class Text(val content: String, val truncated: Boolean) : ReadResult
        data object Binary : ReadResult
        data object NotInstalled : ReadResult
        data object NotFile : ReadResult
        data object Unreadable : ReadResult
        data object CommandFailed : ReadResult
    }

    private fun defaultHostWorkspaceDir(): File =
        TerminalRuntime.applicationContextOrNull?.let { TerminalPrivateStorage.workspace(it.filesDir) }
            ?: File(TerminalRuntime.userWorkspacePath)

    private fun defaultSharedMounts(): List<SharedFolderMount> =
        runCatching { SharedFolderMounts.current() }.getOrDefault(emptyList())

    /** 把 Linux 绝对路径做词法归一化；空白归一为 `/`，相对路径、`..` 越根或含控制字符返回 null。 */
    internal fun normalizeLinuxPath(linuxPath: String): String? {
        val trimmed = linuxPath.trim()
        if (trimmed.isEmpty()) return "/"
        if (!trimmed.startsWith("/") || '\n' in trimmed || '\r' in trimmed || '\u0000' in trimmed) return null
        val segments = mutableListOf<String>()
        trimmed.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.lastIndex)
                else -> segments += segment
            }
        }
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    /**
     * 把 chroot 内绝对路径映射为宿主路径。只接受 `/` 开头的路径（空白归一为 `/`）；
     * `..` 弹栈、弹到根之上或相对路径返回 null。
     *
     * 对 Chroot 命名空间内的虚拟挂载点（`/workspace`、`/nexo-inputs`、`/workspace/mounts/<name>`、
     * `/storage/emulated/0`）直接解析至对应宿主机真实目录，并按 `rootfsDir` 相对解析 guest 符号链接。
     */
    fun resolveHostPath(
        rootfsDir: File,
        linuxPath: String,
        workspaceDir: File? = defaultHostWorkspaceDir(),
        inputsDir: File? = workspaceDir,
        sharedMounts: List<SharedFolderMount> = defaultSharedMounts(),
    ): String? {
        val normalized = normalizeLinuxPath(linuxPath) ?: return null
        if (normalized == "/") return rootfsDir.path
        val pending = ArrayDeque<String>()
        normalized.trimStart('/').split('/').filter(String::isNotEmpty).forEach(pending::addLast)
        val resolved = mutableListOf<String>()
        var hops = 0
        while (pending.isNotEmpty()) {
            val segment = pending.removeFirst()
            when (segment) {
                "", "." -> continue
                ".." -> {
                    if (resolved.isEmpty()) return null
                    resolved.removeAt(resolved.lastIndex)
                    continue
                }
            }
            resolved += segment
            val currentGuest = "/" + resolved.joinToString("/")
            val candidate = mapGuestPathToHost(rootfsDir, currentGuest, workspaceDir, inputsDir, sharedMounts)
            val isSymlink = runCatching { Files.isSymbolicLink(candidate.toPath()) }.getOrDefault(false)
            if (isSymlink) {
                val target = runCatching {
                    Files.readSymbolicLink(candidate.toPath()).toString().replace('\\', '/')
                }.getOrNull() ?: continue
                if (++hops > MAX_SYMLINK_HOPS) return null
                resolved.removeAt(resolved.lastIndex)
                if (target.startsWith("/")) {
                    resolved.clear()
                }
                val targetParts = target.split('/').filter { it.isNotEmpty() && it != "." }
                for (index in targetParts.lastIndex downTo 0) {
                    pending.addFirst(targetParts[index])
                }
            }
        }
        val finalGuest = if (resolved.isEmpty()) "/" else "/" + resolved.joinToString("/")
        return mapGuestPathToHost(rootfsDir, finalGuest, workspaceDir, inputsDir, sharedMounts).path
    }

    private fun mapGuestPathToHost(
        rootfsDir: File,
        normalizedGuest: String,
        workspaceDir: File?,
        inputsDir: File?,
        sharedMounts: List<SharedFolderMount>,
    ): File {
        val mountsRoot = SharedFolderMounts.LINUX_MOUNTS_ROOT
        if (normalizedGuest.startsWith("$mountsRoot/")) {
            val rest = normalizedGuest.removePrefix("$mountsRoot/")
            val mountName = rest.substringBefore('/')
            val subPath = rest.substringAfter('/', "")
            val mount = sharedMounts.firstOrNull { it.name == mountName }
            if (mount != null) {
                return if (subPath.isEmpty()) File(mount.sourcePath) else File(mount.sourcePath, subPath)
            }
        }
        if (workspaceDir != null && (normalizedGuest == TerminalRuntime.LINUX_WORKSPACE_PATH ||
                normalizedGuest.startsWith("${TerminalRuntime.LINUX_WORKSPACE_PATH}/"))
        ) {
            val rel = normalizedGuest.removePrefix(TerminalRuntime.LINUX_WORKSPACE_PATH).trimStart('/')
            return if (rel.isEmpty()) workspaceDir else File(workspaceDir, rel)
        }
        if (inputsDir != null && (normalizedGuest == TerminalRuntime.LINUX_INPUTS_PATH ||
                normalizedGuest.startsWith("${TerminalRuntime.LINUX_INPUTS_PATH}/"))
        ) {
            val rel = normalizedGuest.removePrefix(TerminalRuntime.LINUX_INPUTS_PATH).trimStart('/')
            return if (rel.isEmpty()) inputsDir else File(inputsDir, rel)
        }
        if (normalizedGuest == "/storage/emulated/0" || normalizedGuest.startsWith("/storage/emulated/0/")) {
            return File(normalizedGuest)
        }
        return if (normalizedGuest == "/") rootfsDir else File(rootfsDir, normalizedGuest)
    }

    /** 同步阻塞；协程切换由调用侧负责。rootfs 未就绪时不执行任何 Shell。 */
    fun list(
        supervisor: ShellProcessSupervisor,
        rootfsDir: File,
        linuxPath: String,
        backend: LinuxExecutionBackend = LinuxEnvironmentPaths.backendOf(rootfsDir.absolutePath),
        workspaceDir: File? = defaultHostWorkspaceDir(),
        inputsDir: File? = workspaceDir,
        sharedMounts: List<SharedFolderMount> = defaultSharedMounts(),
    ): ListResult {
        if (!LinuxEnvironmentPaths.rootfsReady(rootfsDir.absolutePath)) return ListResult.NotInstalled
        val normalizedGuest = normalizeLinuxPath(linuxPath) ?: return ListResult.NotDirectory
        val rootless = backend == LinuxExecutionBackend.PROOT
        val targetPath = if (rootless) {
            normalizedGuest
        } else {
            resolveHostPath(rootfsDir, normalizedGuest, workspaceDir, inputsDir, sharedMounts) ?: return ListResult.NotDirectory
        }
        val quoted = shellQuote(targetPath)
        val linkResolvePrefix = if (rootless) {
            "nexo_target=$quoted"
        } else {
            chrootSymlinkResolveSnippet(targetPath, rootfsDir, workspaceDir, inputsDir)
        }
        // 空目录时通配符原样传给 stat，报错进 stderr 被吞掉，stdout 为空即空列表。
        val script = """
            $linkResolvePrefix
            if [ ! -d "${'$'}nexo_target" ]; then exit $EXIT_NOT_DIRECTORY; fi
            if [ ! -r "${'$'}nexo_target" ] || [ ! -x "${'$'}nexo_target" ]; then exit $EXIT_UNREADABLE; fi
            cd "${'$'}nexo_target" || exit $EXIT_UNREADABLE
            stat -c '%F|%s|%Y|%n' -- .[!.]* * 2>/dev/null
            exit 0
        """.trimIndent()
        val result = runOneShotShell(
            processSupervisor = supervisor,
            identity = if (rootless) "user" else "root",
            command = script,
            timeoutSeconds = 15,
            environment = if (rootless) TerminalEnvironment.UBUNTU else TerminalEnvironment.ANDROID,
            linuxRootfsPath = rootfsDir.absolutePath,
            linuxSharedMounts = if (rootless) sharedMounts else emptyList(),
            linuxBackend = if (rootless) LinuxExecutionBackend.PROOT else null,
        )
        val entries = when (result.exitCode) {
            0 -> parseStatOutput(result.output.decodeToString())
            EXIT_NOT_DIRECTORY -> {
                if (!rootless && normalizedGuest == SharedFolderMounts.LINUX_MOUNTS_ROOT && sharedMounts.isNotEmpty()) {
                    emptyList()
                } else {
                    return ListResult.NotDirectory
                }
            }
            EXIT_UNREADABLE -> return ListResult.Unreadable
            else -> return ListResult.CommandFailed
        }
        val merged = if (!rootless) {
            mergeChrootVirtualMountEntries(normalizedGuest, entries, sharedMounts)
        } else {
            entries
        }
        return ListResult.Success(merged)
    }

    /** 同步阻塞；读取上限 [maxBytes]，多出 1 字节用于判定截断。 */
    fun readText(
        supervisor: ShellProcessSupervisor,
        rootfsDir: File,
        linuxPath: String,
        maxBytes: Long = DEFAULT_MAX_READ_BYTES,
        backend: LinuxExecutionBackend = LinuxEnvironmentPaths.backendOf(rootfsDir.absolutePath),
        workspaceDir: File? = defaultHostWorkspaceDir(),
        inputsDir: File? = workspaceDir,
        sharedMounts: List<SharedFolderMount> = defaultSharedMounts(),
    ): ReadResult {
        if (!LinuxEnvironmentPaths.rootfsReady(rootfsDir.absolutePath)) return ReadResult.NotInstalled
        val normalizedGuest = normalizeLinuxPath(linuxPath) ?: return ReadResult.NotFile
        val rootless = backend == LinuxExecutionBackend.PROOT
        val targetPath = if (rootless) {
            normalizedGuest
        } else {
            resolveHostPath(rootfsDir, normalizedGuest, workspaceDir, inputsDir, sharedMounts) ?: return ReadResult.NotFile
        }
        val quoted = shellQuote(targetPath)
        val linkResolvePrefix = if (rootless) {
            "nexo_target=$quoted"
        } else {
            chrootSymlinkResolveSnippet(targetPath, rootfsDir, workspaceDir, inputsDir)
        }
        val script = """
            $linkResolvePrefix
            if [ ! -f "${'$'}nexo_target" ]; then exit $EXIT_NOT_DIRECTORY; fi
            if [ ! -r "${'$'}nexo_target" ]; then exit $EXIT_UNREADABLE; fi
            head -c ${maxBytes + 1} "${'$'}nexo_target"
            exit 0
        """.trimIndent()
        val result = runOneShotShell(
            processSupervisor = supervisor,
            identity = if (rootless) "user" else "root",
            command = script,
            timeoutSeconds = 15,
            environment = if (rootless) TerminalEnvironment.UBUNTU else TerminalEnvironment.ANDROID,
            linuxRootfsPath = rootfsDir.absolutePath,
            linuxSharedMounts = if (rootless) sharedMounts else emptyList(),
            linuxBackend = if (rootless) LinuxExecutionBackend.PROOT else null,
        )
        if (result.exitCode != 0) {
            return when (result.exitCode) {
                EXIT_NOT_DIRECTORY -> ReadResult.NotFile
                EXIT_UNREADABLE -> ReadResult.Unreadable
                else -> ReadResult.CommandFailed
            }
        }
        val truncated = result.output.size.toLong() > maxBytes
        val payload = if (truncated) result.output.copyOf(maxBytes.toInt()) else result.output
        // 含 NUL 字节按二进制处理，不把乱码塞进查看器。
        if (payload.contains(0.toByte())) return ReadResult.Binary
        return ReadResult.Text(content = payload.decodeToString(), truncated = truncated)
    }

    private fun chrootSymlinkResolveSnippet(
        initialHostPath: String,
        rootfsDir: File,
        workspaceDir: File?,
        inputsDir: File?,
    ): String {
        val rootfsQuoted = shellQuote(rootfsDir.absolutePath.trimEnd('/'))
        val wsQuoted = shellQuote((workspaceDir?.absolutePath ?: "").trimEnd('/'))
        val inputsQuoted = shellQuote((inputsDir?.absolutePath ?: "").trimEnd('/'))
        return """
            nexo_target=${shellQuote(initialHostPath)}
            nexo_rootfs=$rootfsQuoted
            nexo_ws_host=$wsQuoted
            nexo_inputs_host=$inputsQuoted
            nexo_hops=0
            while [ -L "${'$'}nexo_target" ] && [ "${'$'}nexo_hops" -lt $MAX_SYMLINK_HOPS ]; do
              nexo_link=${'$'}(readlink "${'$'}nexo_target" 2>/dev/null) || break
              case "${'$'}nexo_link" in
                /storage/emulated/0|/storage/emulated/0/*) nexo_target="${'$'}nexo_link" ;;
                /workspace) [ -n "${'$'}nexo_ws_host" ] && nexo_target="${'$'}nexo_ws_host" || nexo_target="${'$'}nexo_rootfs/workspace" ;;
                /workspace/*) [ -n "${'$'}nexo_ws_host" ] && nexo_target="${'$'}nexo_ws_host${'$'}{nexo_link#/workspace}" || nexo_target="${'$'}nexo_rootfs${'$'}nexo_link" ;;
                /nexo-inputs) [ -n "${'$'}nexo_inputs_host" ] && nexo_target="${'$'}nexo_inputs_host" || nexo_target="${'$'}nexo_rootfs/nexo-inputs" ;;
                /nexo-inputs/*) [ -n "${'$'}nexo_inputs_host" ] && nexo_target="${'$'}nexo_inputs_host${'$'}{nexo_link#/nexo-inputs}" || nexo_target="${'$'}nexo_rootfs${'$'}nexo_link" ;;
                /*) nexo_target="${'$'}nexo_rootfs${'$'}nexo_link" ;;
                *) nexo_target="${'$'}(dirname "${'$'}nexo_target")/${'$'}nexo_link" ;;
              esac
              nexo_hops=${'$'}((nexo_hops + 1))
            done
        """.trimIndent()
    }

    private fun mergeChrootVirtualMountEntries(
        normalizedGuest: String,
        entries: List<Entry>,
        sharedMounts: List<SharedFolderMount>,
    ): List<Entry> {
        if (sharedMounts.isEmpty()) return entries
        val byName = entries.associateByTo(linkedMapOf()) { it.name }
        when (normalizedGuest) {
            TerminalRuntime.LINUX_WORKSPACE_PATH -> {
                byName.putIfAbsent("mounts", Entry(name = "mounts", isDir = true, sizeBytes = 0L, mtimeEpochSeconds = 0L))
            }
            SharedFolderMounts.LINUX_MOUNTS_ROOT -> {
                sharedMounts.forEach { mount ->
                    byName.putIfAbsent(mount.name, Entry(name = mount.name, isDir = true, sizeBytes = 0L, mtimeEpochSeconds = 0L))
                }
            }
            else -> return entries
        }
        return sortEntries(byName.values.toList())
    }

    /**
     * 解析 `stat -c '%F|%s|%Y|%n'` 输出：按前 3 个分隔符切分，其余全部归入文件名，
     * 容忍文件名含 `|`；畸形行与通配符残留行跳过。
     */
    internal fun parseStatOutput(output: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        output.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) return@forEach
            val name = parts[3]
            if (name == "*" || name == ".[!.]*") return@forEach
            val size = parts[1].toLongOrNull() ?: return@forEach
            val mtime = parts[2].toLongOrNull() ?: return@forEach
            entries += Entry(
                name = name,
                isDir = parts[0] == "directory",
                sizeBytes = size,
                mtimeEpochSeconds = mtime,
            )
        }
        return sortEntries(entries)
    }

    /** 目录在前，各自按名称排序。 */
    internal fun sortEntries(entries: List<Entry>): List<Entry> =
        entries.sortedWith(compareBy<Entry> { !it.isDir }.thenBy { it.name })
}
