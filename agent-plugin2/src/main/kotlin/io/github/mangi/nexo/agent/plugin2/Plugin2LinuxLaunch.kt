package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.terminal.shellQuote
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

class Plugin2LinuxUnavailable(message: String, code: String = "PLUGIN2_LINUX_UNAVAILABLE") :
    Plugin2InvocationDenied(message, code)

internal fun requirePlugin2LinuxBackend(
    backend: LinuxExecutionBackend, rootGranted: Boolean, rootfsReady: Boolean, prootAvailable: Boolean,
) {
    if (backend == LinuxExecutionBackend.CHROOT) {
        val reason = if (rootGranted) "当前 chroot 启动器会把 Android Root 身份传给插件"
            else "当前未确认 Android Root 授权，且 chroot 启动器需要以 Root 身份运行插件"
        throw Plugin2LinuxUnavailable("Plugin2 Linux 仅支持 PRoot。$reason，请在 Linux 环境中选择 PRoot。",
            "PLUGIN2_LINUX_PROOT_REQUIRED")
    }
    if (!rootfsReady) throw Plugin2LinuxUnavailable("选定的 PRoot 文件系统尚未就绪，请先初始化该发行版。",
        "PLUGIN2_LINUX_ENVIRONMENT_NOT_READY")
    if (!prootAvailable) throw Plugin2LinuxUnavailable("当前安装缺少可执行的 PRoot 启动器或加载器。",
        "PLUGIN2_LINUX_LAUNCHER_UNAVAILABLE")
}

internal fun plugin2GuestCommand(runtime: Plugin2RuntimeRef): String {
    val args = runtime.command ?: when (runtime.type) {
        Plugin2RuntimeTypes.PYTHON -> listOf("python3", "-u", "./${runtime.entry}")
        else -> listOf("node", "./${runtime.entry}")
    }
    return "cd ${shellQuote(TerminalRuntime.LINUX_INPUTS_PATH)} && exec ${args.joinToString(" ", transform = ::shellQuote)}"
}

/** PRoot binds are writable. Give the guest its own copy of the installed code. */
internal fun copyPlugin2LinuxCode(source: File, destination: File) {
    val root = source.toPath()
    Files.walk(root).use { paths ->
        paths.forEach { path ->
            val target = destination.toPath().resolve(root.relativize(path))
            when {
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> Files.createDirectories(target)
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ->
                    Files.copy(path, target, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES)
                else -> error("插件运行目录含不支持的链接或特殊文件")
            }
        }
    }
}

internal fun plugin2UbuntuGuestMountPath(relativeEntry: String): String =
    "${UbuntuPluginSubprocessBackend.GUEST_CODE_MOUNT}/${relativeEntry.trimStart('/')}"
