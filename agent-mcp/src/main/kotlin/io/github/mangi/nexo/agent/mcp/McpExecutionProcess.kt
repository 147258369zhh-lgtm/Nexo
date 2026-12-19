package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.agent.terminal.*
import io.github.mangi.nexo.data.model.McpExecutionTarget
import io.github.mangi.nexo.data.model.McpServerSetting
import java.io.File
import java.io.IOException

/** An explicit Linux binding never consults the current terminal selection or falls back. */
class McpExecutionProcess private constructor(val process: Process, private val supervisor: ShellProcessSupervisor?) {
    fun close() {
        if (supervisor != null) {
            supervisor.terminateAndReap(process)
            supervisor.unregisterProcess(process)
        } else {
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.destroy() }
            if (process.isAlive) runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(1000, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    companion object {
        fun unsupervised(process: Process) = McpExecutionProcess(process, null)

        fun start(context: Context?, server: McpServerSetting, command: String, mergeStderr: Boolean): McpExecutionProcess {
            validateMcpExecutionBinding(server)
            if (server.executionTarget == McpExecutionTarget.ANDROID) {
                val builder = ProcessBuilder("sh", "-c", command).redirectErrorStream(mergeStderr)
                server.workingDirectory.takeIf(String::isNotBlank)?.let {
                    val directory = File(it)
                    require(directory.isDirectory) { "MCP 工作目录不存在" }
                    builder.directory(directory)
                }
                return unsupervised(builder.start())
            }
            val app = requireNotNull(context) { "MCP Linux 执行环境未初始化" }
            val configuredBackend = LinuxExecutionBackend.entries.single { it.wireName == server.linuxBackend }
            val backend = resolveEffectiveBackend(app, server.executionTarget, configuredBackend)
            val (distribution, rootfs) = resolveLinuxDistribution(app, server.executionTarget, backend)
            require(LinuxEnvironmentPaths.commonToolsReady(rootfs.absolutePath, distribution)) { "选定 MCP Linux 实例的基础工具未就绪，请安装或更新" }
            require(isBackendRunnable(backend)) { "选定 MCP Linux 实例当前不可运行" }
            val supervisor = ShellProcessSupervisor()
            val running = supervisor.startShellProcess(
                identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
                command = mcpGuestCommand(server.workingDirectory, command), mergeStderr = mergeStderr,
                environment = distribution.terminalEnvironment, linuxRootfsPath = rootfs.absolutePath,
                linuxBackend = backend,
            ) ?: throw IOException("无法启动选定 MCP Linux 实例")
            return McpExecutionProcess(running, supervisor)
        }

        fun activeLinuxBackendWireName(context: Context): String =
            LinuxEnvironmentSettingsRepository.backend(context.applicationContext, LinuxDistribution.UBUNTU).wireName

        internal fun isBackendRunnable(backend: LinuxExecutionBackend): Boolean =
            if (backend == LinuxExecutionBackend.CHROOT) TerminalRuntime.rootAvailable else ProotCommandBuilder.available()

        internal fun resolveEffectiveBackend(
            context: Context,
            executionTarget: String,
            configured: LinuxExecutionBackend,
        ): LinuxExecutionBackend {
            val (configuredDist, configuredRootfs) = resolveLinuxDistribution(context, executionTarget, configured)
            if (isBackendRunnable(configured) &&
                LinuxEnvironmentPaths.commonToolsReady(configuredRootfs.absolutePath, configuredDist)
            ) {
                return configured
            }
            val active = LinuxEnvironmentSettingsRepository.backend(context.applicationContext, LinuxDistribution.UBUNTU)
            if (active != configured && isBackendRunnable(active)) {
                val (activeDist, activeRootfs) = resolveLinuxDistribution(context, executionTarget, active)
                if (LinuxEnvironmentPaths.commonToolsReady(activeRootfs.absolutePath, activeDist)) {
                    return active
                }
            }
            return configured
        }

        /**
         * Resolves Ubuntu 24.04 LTS as the primary Linux runtime for MCP execution,
         * falling back to legacy Debian only when a legacy `"debian"` binding has no ready Ubuntu rootfs
         * and a ready legacy Debian rootfs exists.
         */
        @Suppress("DEPRECATION")
        fun resolveLinuxDistribution(
            context: Context,
            executionTarget: String,
            backend: LinuxExecutionBackend,
        ): Pair<LinuxDistribution, File> {
            require(executionTarget in LINUX_EXECUTION_TARGETS) { "MCP 执行位置无效" }
            val ubuntuRootfs = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, backend)
            if (LinuxEnvironmentPaths.commonToolsReady(ubuntuRootfs.absolutePath, LinuxDistribution.UBUNTU) ||
                executionTarget != McpExecutionTarget.DEBIAN
            ) {
                return LinuxDistribution.UBUNTU to ubuntuRootfs
            }
            val legacyDebianRootfs = File(
                LinuxEnvironmentPaths.legacyEnvironmentDir(context, LinuxDistribution.DEBIAN, backend),
                "rootfs",
            )
            return if (LinuxEnvironmentPaths.commonToolsReady(legacyDebianRootfs.absolutePath, LinuxDistribution.DEBIAN)) {
                LinuxDistribution.DEBIAN to legacyDebianRootfs
            } else {
                LinuxDistribution.UBUNTU to ubuntuRootfs
            }
        }

        const val TARGET_UBUNTU = "ubuntu"
        internal const val TARGET_LINUX = "linux"
        internal val LINUX_EXECUTION_TARGETS = setOf(TARGET_UBUNTU, TARGET_LINUX, McpExecutionTarget.DEBIAN)
        internal val SUPPORTED_EXECUTION_TARGETS = McpExecutionTarget.values + LINUX_EXECUTION_TARGETS
    }
}

fun validateMcpExecutionBinding(server: McpServerSetting) {
    require(
        server.executionTarget in McpExecutionProcess.SUPPORTED_EXECUTION_TARGETS &&
            server.linuxBackend in McpExecutionTarget.backends,
    ) { "MCP 执行位置无效" }
    require(server.workingDirectory.none(Char::isISOControl)) { "MCP 工作目录无效" }
    if (server.executionTarget != McpExecutionTarget.ANDROID && server.workingDirectory.isNotBlank())
        require(server.workingDirectory.startsWith('/')) { "Linux MCP 工作目录必须是实例内的绝对路径" }
}

fun mcpGuestCommand(directory: String, command: String): String {
    val target = directory.ifBlank { "/workspace" }
    require(target.startsWith('/') && target.none(Char::isISOControl)) { "Linux MCP 工作目录无效" }
    val quoted = "'" + target.replace("'", "'\\''") + "'"
    return "cd $quoted || { echo MCP_WORKING_DIRECTORY_UNAVAILABLE >&2; exit 72; }\n$command"
}
