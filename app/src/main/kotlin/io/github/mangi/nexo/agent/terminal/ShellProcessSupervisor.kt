package io.github.mangi.nexo.agent.terminal

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import io.github.mangi.nexo.agent.cli.NexoCliBridgeServer
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootCommandRevocation
import io.github.mangi.nexo.agent.device.RootExecutionLifetime
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.RunSource

/** 负责 Shell 进程的启动接纳、所有权识别、进程树终止与回收。 */
internal class ShellProcessSupervisor(
    private val allowTreeFallback: Boolean = !isAndroidRuntime(),
    private val setsidCommand: String = "setsid",
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    private val ptyExecutable: () -> File? = { TerminalRuntime.nativeExecutable(PTY_EXECUTABLE) },
    private val workspacePath: String? = null,
    private val linuxLimits: LinuxExecutionLimits? = null,
    private val processStarter: (ProcessBuilder) -> Process = ProcessBuilder::start,
    private val pkgStorePath: String? = null,
    private val cliEnvProvider: () -> Map<String, String> = { defaultCliBridgeEnv() },
    private val workspaceFixupRunner: ((String, RootExecutionLifetime?) -> Unit)? = null,
) {
    internal companion object {
        const val PROCESS_REAP_TIMEOUT_MS = 1_000L
        const val PROCESS_OWNERSHIP_WAIT_MS = 3_000L
        const val PROCESS_SIGNAL_TIMEOUT_MS = 1_000L
        const val WORKSPACE_FIXUP_TIMEOUT_MS = 10_000L
        const val DEFAULT_PTY_COLS = 120
        const val DEFAULT_PTY_ROWS = 40
        const val PTY_TERM_TYPE = "xterm-256color"
        const val BUSYBOX_APPLET_DIR = "${TerminalRuntime.ROOT_WORKSPACE_PATH}/.busybox"

        fun isAndroidRuntime(): Boolean =
            System.getProperty("java.vm.name").orEmpty().equals("Dalvik", ignoreCase = true) ||
                System.getProperty("java.runtime.name").orEmpty().contains("Android", ignoreCase = true)

        private val SAFE_ENV_KEY = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private val FORBIDDEN_ENV_KEYS = setOf("LD_PRELOAD", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR")

        internal data class CliShellCallerContext(
            val origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
            val runId: String? = null,
            val sessionKey: String? = null,
            val a2aPeerId: String? = null,
            val a2aPeerAllowedTools: Set<String>? = null,
        )

        internal fun resolveCliCallerContext(
            controller: AgentRunController? = RuntimeInvocationScope.controller,
        ): CliShellCallerContext {
            if (controller == null) return CliShellCallerContext()
            val source = controller.executionIdentity?.source ?: controller.recoverySurface
            val runId = controller.executionIdentity?.runId?.value ?: controller.approvalPolicy?.runId
            val origin = when {
                controller.isRemoteA2AInbound || source == RunSource.A2A_INBOUND -> PolicyOrigin.A2A_REMOTE
                controller.sourcePluginIds.isNotEmpty() -> PolicyOrigin.PLUGIN_DRAFT_CONFIRMED
                source == RunSource.AUTOMATION -> PolicyOrigin.AUTOMATION_TASK
                else -> PolicyOrigin.LOCAL_USER
            }
            val a2aPeerId = if (origin == PolicyOrigin.A2A_REMOTE) controller.recoveryActorId else null
            val a2aAllowedTools = if (origin == PolicyOrigin.A2A_REMOTE) {
                controller.approvalPolicy?.toolPolicy?.allowedTools?.toSet() ?: emptySet()
            } else null
            return CliShellCallerContext(
                origin = origin,
                runId = runId,
                sessionKey = controller.conversationId,
                a2aPeerId = a2aPeerId,
                a2aPeerAllowedTools = a2aAllowedTools,
            )
        }

        internal fun defaultCliBridgeEnv(): Map<String, String> {
            val ctx = TerminalRuntime.applicationContextOrNull ?: return emptyMap()
            val caller = resolveCliCallerContext()
            val cliEnv = runCatching {
                NexoCliBridgeServer.ensureStartedForContext(ctx).envForShell(
                    origin = caller.origin,
                    runId = caller.runId,
                    sessionKey = caller.sessionKey,
                    a2aPeerId = caller.a2aPeerId,
                    a2aPeerAllowedTools = caller.a2aPeerAllowedTools,
                )
            }.getOrDefault(emptyMap())
            val adbEnv = runCatching { NexoLocalAdbBridgeServer.ensureStartedForContext(ctx).env() }.getOrDefault(emptyMap())
            return cliEnv + adbEnv
        }

        internal fun defaultDaemonCliBridgeEnv(daemonId: String? = null): Map<String, String> {
            val ctx = TerminalRuntime.applicationContextOrNull ?: return emptyMap()
            val controller = RuntimeInvocationScope.controller
            val caller = resolveCliCallerContext(controller)
            val effectiveOrigin = if (controller != null) caller.origin else PolicyOrigin.AUTOMATION_TASK
            val effectiveRunId = caller.runId ?: daemonId?.takeIf(String::isNotBlank)?.let { "daemon:$it" }
            return runCatching {
                NexoCliBridgeServer.ensureStartedForContext(ctx).envForShell(
                    origin = effectiveOrigin,
                    runId = effectiveRunId,
                    sessionKey = caller.sessionKey,
                    a2aPeerId = caller.a2aPeerId,
                    a2aPeerAllowedTools = caller.a2aPeerAllowedTools,
                )
            }.getOrDefault(emptyMap())
        }

        internal fun filterSafeExtraEnv(raw: Map<String, String>): Map<String, String> =
            raw.filter { (k, v) -> k.matches(SAFE_ENV_KEY) && k !in FORBIDDEN_ENV_KEYS && '\u0000' !in v }

        internal fun buildWorkspaceOwnershipFixupScript(
            workspaceHost: String,
            contextSourcePath: String? = null,
        ): String {
            val wsQuoted = shellQuote(workspaceHost)
            val ctxSource = contextSourcePath?.takeIf(String::isNotBlank)
                ?: TerminalRuntime.applicationContextOrNull?.filesDir?.absolutePath
                ?: File(workspaceHost).parentFile?.absolutePath
                ?: workspaceHost
            val ctxQuoted = shellQuote(ctxSource)
            return """
                ${AndroidBusyBox.discoveryScript()}
                nexo_ws_host=$wsQuoted
                if [ -d "${'$'}nexo_ws_host" ]; then
                  if [ -n "${'$'}nexo_busybox" ]; then
                    nexo_ws_owner=${'$'}("${'$'}nexo_busybox" stat -c '%u:%g' "${'$'}nexo_ws_host" 2>/dev/null || true)
                    if [ -n "${'$'}nexo_ws_owner" ] && [ "${'$'}nexo_ws_owner" != "0:0" ]; then
                      nexo_ws_uid=${'$'}{nexo_ws_owner%%:*}
                      "${'$'}nexo_busybox" find "${'$'}nexo_ws_host" -user 0 -exec "${'$'}nexo_busybox" chown -h "${'$'}nexo_ws_owner" {} + 2>/dev/null || true
                      "${'$'}nexo_busybox" find "${'$'}nexo_ws_host" -user "${'$'}nexo_ws_uid" -type d ! -perm -0700 -exec "${'$'}nexo_busybox" chmod u+rwx {} + 2>/dev/null || true
                    fi
                  else
                    nexo_ws_owner=${'$'}(stat -c '%u:%g' "${'$'}nexo_ws_host" 2>/dev/null || true)
                    if [ -n "${'$'}nexo_ws_owner" ] && [ "${'$'}nexo_ws_owner" != "0:0" ]; then
                      chown -hR "${'$'}nexo_ws_owner" "${'$'}nexo_ws_host" 2>/dev/null || true
                    fi
                  fi
                  ${AndroidBusyBox.readSelinuxContextScript(ctxQuoted, fallbackSourceExpr = "\"${'$'}nexo_ws_host\"", variable = "nexo_ws_ctx")}
                  ${AndroidBusyBox.applySelinuxContextScript("\"${'$'}nexo_ws_host\"", variable = "nexo_ws_ctx")}
                fi
            """.trimIndent()
        }
    }

    private val activeProcesses = mutableSetOf<Process>()
    private val processMetadata = mutableMapOf<Process, ProcessMetadata>()
    private var startingProcesses = 0
    fun activeProcessCount(): Int = synchronized(activeProcesses) { processMetadata.size }

    @Volatile
    var isClosing: Boolean = false
        private set

    /**
     * ProcessBuilder.start() 必须在锁外执行；启动完成后再以短临界区完成接纳或拒绝。
     * 每个 Shell 优先进入独立 session，并把真实 Shell PID 写入仅本进程使用的临时文件。
     */
    @Volatile
    internal var lastStartFailureDetail: String? = null
        private set

    fun startShellProcess(
        identity: String,
        command: String?,
        mergeStderr: Boolean,
        environment: TerminalEnvironment = TerminalEnvironment.ANDROID,
        linuxRootfsPath: String? = null,
        linuxSharedMounts: List<SharedFolderMount> = emptyList(),
        pty: Boolean = false,
        ptyCols: Int = DEFAULT_PTY_COLS,
        ptyRows: Int = DEFAULT_PTY_ROWS,
        rootLifetime: RootExecutionLifetime? = if (identity == "root") RootAccess.executionLifetime else null,
        onProcessStarted: () -> Unit = {},
        linuxBackend: LinuxExecutionBackend? = null,
        extraEnv: Map<String, String> = emptyMap(),
        extraReadOnlyMounts: Map<String, String> = emptyMap(),
        extraWritableMounts: Map<String, String> = emptyMap(),
        isolateFromHostStorage: Boolean = false,
        restrictDirectNetwork: Boolean = false,
    ): Process? {
        synchronized(activeProcesses) {
            if (isClosing || linuxLimits != null && processMetadata.size + startingProcesses >= linuxLimits.maxShells) return null
            startingProcesses++
        }
        return try {
            startAdmittedShellProcess(identity, command, mergeStderr, environment, linuxRootfsPath,
                linuxSharedMounts, pty, ptyCols, ptyRows, rootLifetime, onProcessStarted,
                linuxBackend, extraEnv, extraReadOnlyMounts, extraWritableMounts, isolateFromHostStorage, restrictDirectNetwork)
        }
        finally { synchronized(activeProcesses) { startingProcesses-- } }
    }

    private fun startAdmittedShellProcess(identity: String, command: String?, mergeStderr: Boolean, environment: TerminalEnvironment,
        linuxRootfsPath: String?, linuxSharedMounts: List<SharedFolderMount>, pty: Boolean, ptyCols: Int, ptyRows: Int,
        rootLifetime: RootExecutionLifetime?, onProcessStarted: () -> Unit,
        linuxBackend: LinuxExecutionBackend? = null,
        extraEnv: Map<String, String> = emptyMap(),
        extraReadOnlyMounts: Map<String, String> = emptyMap(),
        extraWritableMounts: Map<String, String> = emptyMap(),
        isolateFromHostStorage: Boolean = false,
        restrictDirectNetwork: Boolean = false): Process? {
        if (isClosing) return null
        require(identity == "root" || identity == "user") { "identity 仅支持 root/user" }
        val resolvedBackend = LinuxEnvironmentPaths.resolveBackend(linuxRootfsPath, linuxBackend, identity)
        require(!environment.isLinux || identity == "root" || resolvedBackend == LinuxExecutionBackend.PROOT) {
            "Linux 工具环境仅支持 root identity"
        }
        if (environment.isLinux && identity == "root" && resolvedBackend == LinuxExecutionBackend.PROOT) return null
        val lifetime = if (identity == "root") rootLifetime ?: RootAccess.executionLifetime else null
        if (lifetime != null && (lifetime.isRevoked || !rootAvailable())) return null
        val ownershipFile = runCatching {
            File.createTempFile("nexo-terminal-", ".owner")
        }.getOrNull() ?: return null
        val ownershipToken = UUID.randomUUID().toString().replace("-", "")
        val mergedEnv = if (environment.isLinux && !isolateFromHostStorage) cliEnvProvider() + extraEnv else extraEnv
        val launcher = try {
            buildTrackedShellLauncher(
                ownershipFile = ownershipFile,
                ownershipToken = ownershipToken,
                command = command,
                identity = identity,
                environment = environment,
                linuxRootfsPath = linuxRootfsPath,
                linuxSharedMounts = linuxSharedMounts,
                pty = pty,
                ptyCols = ptyCols,
                ptyRows = ptyRows,
                linuxBackend = resolvedBackend,
                extraEnv = mergedEnv,
                extraReadOnlyMounts = extraReadOnlyMounts,
                extraWritableMounts = extraWritableMounts,
                isolateFromHostStorage = isolateFromHostStorage,
                restrictDirectNetwork = restrictDirectNetwork,
            )
        } catch (_: IllegalArgumentException) {
            ownershipFile.delete()
            return null
        } catch (_: java.io.IOException) {
            ownershipFile.delete()
            return null
        }
        if (lifetime?.isRevoked == true) {
            ownershipFile.delete()
            return null
        }
        val process = runCatching {
            val builder = if (identity == "root") {
                ProcessBuilder("su", "-c", launcher)
            } else {
                ProcessBuilder("sh", "-c", launcher)
            }
            if (environment == TerminalEnvironment.ANDROID) {
                val envMap = builder.environment()
                if (identity == "user") {
                    envMap["HOME"] = workspacePath ?: TerminalRuntime.userWorkspacePath
                }
                TerminalRuntime.applicationContextOrNull?.let { appCtx ->
                    TerminalRuntime.ensureAndroidBinShims(appCtx)?.takeIf { it.isDirectory }?.let { binDir ->
                        val curPath = envMap["PATH"] ?: "/system/bin:/system/xbin:/vendor/bin"
                        if (!curPath.contains(binDir.absolutePath)) envMap["PATH"] = "${binDir.absolutePath}:$curPath"
                    }
                    runCatching { NexoLocalAdbBridgeServer.ensureStartedForContext(appCtx).env() }
                        .getOrDefault(emptyMap()).forEach { (k, v) -> envMap[k] = v }
                }
            }
            processStarter(builder.redirectErrorStream(mergeStderr))
        }.getOrElse { err ->
            lastStartFailureDetail = "${err.javaClass.simpleName}: ${err.message.orEmpty()}".take(240)
            ownershipFile.delete()
            return null
        }
        lastStartFailureDetail = null
        onProcessStarted()
        val chrootWs = if (identity == "root" && environment.isLinux && resolvedBackend == LinuxExecutionBackend.CHROOT) {
            workspacePath ?: TerminalRuntime.userWorkspacePath
        } else null
        val metadata = ProcessMetadata(identity, ownershipFile, ownershipToken, lifetime, chrootWs)
        val accepted = synchronized(activeProcesses) {
            if (isClosing || lifetime?.register(process) == false) {
                false
            } else {
                activeProcesses += process
                processMetadata[process] = metadata
                true
            }
        }
        if (!accepted) {
            terminateAndReap(process, metadata)
            metadata.ownershipFile.delete()
            return null
        }
        val ownership = resolveProcessOwnership(metadata)
        val stillAccepted = synchronized(activeProcesses) {
            processMetadata[process] === metadata && !isClosing && lifetime?.isRevoked != true
        }
        if (ownership == null || !stillAccepted) {
            if (ownership == null) {
                val diag = runCatching {
                    val buf = ByteArray(1024)
                    val avail = process.inputStream.available().coerceAtMost(buf.size)
                    val outPart = if (avail > 0) String(buf, 0, process.inputStream.read(buf, 0, avail), Charsets.UTF_8).trim() else ""
                    val errAvail = process.errorStream.available().coerceAtMost(buf.size)
                    val errPart = if (errAvail > 0) String(buf, 0, process.errorStream.read(buf, 0, errAvail), Charsets.UTF_8).trim() else ""
                    val exitInfo = if (!process.isAlive) "exit=${process.exitValue()}" else "handshake_timeout"
                    listOf(exitInfo, errPart, outPart).filter(String::isNotBlank).joinToString(" | ").take(240)
                }.getOrDefault("ownership_handshake_failed")
                lastStartFailureDetail = diag
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("ShellProcessSupervisor start failed ($identity/$resolvedBackend): $diag")
            }
            terminateAndReap(process, metadata)
            unregisterProcess(process)
            return null
        }
        return process
    }

    internal fun ownershipOf(process: Process): ShellProcessOwnership? {
        val metadata = synchronized(activeProcesses) { processMetadata[process] } ?: return null
        val ownership = resolveProcessOwnership(metadata) ?: return null
        return ShellProcessOwnership(ownership.pid, metadata.ownershipToken, ownership.isolatedGroup)
    }

    fun transferActiveProcess(process: Process, transfer: () -> Unit): Boolean =
        synchronized(activeProcesses) {
            val metadata = processMetadata[process] ?: return false
            if (isClosing || metadata.rootLifetime?.isRevoked == true) return false
            transfer()
            activeProcesses -= process
            true
        }

    fun beginClosing() {
        synchronized(activeProcesses) {
            isClosing = true
        }
    }

    fun takeRemainingProcesses(): List<Process> = synchronized(activeProcesses) {
        activeProcesses.toList().also { activeProcesses.clear() }
    }

    fun terminateProcessTree(process: Process) {
        terminateProcessTree(process, metadataOverride = null)
    }

    fun terminateAndReap(process: Process) {
        terminateAndReap(process, metadataOverride = null)
    }

    fun reapProcess(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.waitFor(PROCESS_REAP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
    }

    fun unregisterProcess(process: Process) {
        val metadata = synchronized(activeProcesses) {
            activeProcesses -= process
            processMetadata.remove(process)
        }
        metadata?.let {
            it.rootLifetime?.unregister(process)
            it.ownershipFile.delete()
        }
    }

    /** leader 已退出后只废止所有权；禁止再向可能复用的 PID/PGID 发信号。 */
    fun retireExitedProcess(process: Process) {
        unregisterProcess(process)
    }

    /** Chroot 进程异常终止、超时、取消或交互会话退出后，在宿主侧兜底修复 `/workspace` 属主与 SELinux MCS 标签。 */
    internal fun fixupWorkspaceOwnershipForProcess(process: Process) {
        val metadata = synchronized(activeProcesses) { processMetadata[process] } ?: return
        val targetWorkspace = metadata.chrootWorkspaceHost ?: return
        if (!metadata.workspaceFixupDone.compareAndSet(false, true)) return
        fixupWorkspaceOwnership(targetWorkspace, metadata.rootLifetime)
    }

    internal fun fixupWorkspaceOwnership(
        targetWorkspace: String? = workspacePath ?: TerminalRuntime.userWorkspacePath,
        rootLifetime: RootExecutionLifetime? = RootAccess.executionLifetime,
    ) {
        val ws = targetWorkspace?.takeIf(String::isNotBlank) ?: return
        if (rootLifetime?.isRevoked == true || !rootAvailable()) return
        workspaceFixupRunner?.let { runner ->
            runCatching { runner(ws, rootLifetime) }
            return
        }
        val script = buildWorkspaceOwnershipFixupScript(ws)
        val process = runCatching {
            ProcessBuilder("su", "-c", script)
                .redirectOutput(File("/dev/null"))
                .redirectError(File("/dev/null"))
                .start()
        }.getOrNull() ?: return
        runCatching { process.outputStream.close() }
        val finished = runCatching {
            process.waitFor(WORKSPACE_FIXUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!finished) runCatching { process.destroyForcibly() }
    }

    internal fun buildTrackedShellLauncher(
        ownershipFile: File,
        ownershipToken: String,
        command: String?,
        identity: String,
        environment: TerminalEnvironment,
        linuxRootfsPath: String?,
        linuxSharedMounts: List<SharedFolderMount> = emptyList(),
        pty: Boolean = false,
        ptyCols: Int = DEFAULT_PTY_COLS,
        ptyRows: Int = DEFAULT_PTY_ROWS,
        linuxBackend: LinuxExecutionBackend? = null,
        extraEnv: Map<String, String> = emptyMap(),
        extraReadOnlyMounts: Map<String, String> = emptyMap(),
        extraWritableMounts: Map<String, String> = emptyMap(),
        isolateFromHostStorage: Boolean = false,
        restrictDirectNetwork: Boolean = false,
    ): String {
        val managedCommand = command?.let { value ->
            "$value\nnexo_status=${'$'}?\nwait\nexit \"${'$'}nexo_status\""
        }
        val payload = when (environment) {
            TerminalEnvironment.ANDROID -> buildAndroidPayload(
                identity = identity,
                command = managedCommand,
                interactivePty = pty && command == null,
            )
            else -> buildLinuxPayload(
                rootfsPath = requireNotNull(linuxRootfsPath) {
                    "Linux 工具环境 rootfs 未配置"
                },
                command = managedCommand,
                sharedMounts = linuxSharedMounts,
                termType = if (pty) PTY_TERM_TYPE else "dumb",
                linuxBackend = LinuxEnvironmentPaths.resolveBackend(linuxRootfsPath, linuxBackend, identity),
                extraEnv = extraEnv,
                extraReadOnlyMounts = extraReadOnlyMounts,
                extraWritableMounts = extraWritableMounts,
                isolateFromHostStorage = isolateFromHostStorage,
                restrictDirectNetwork = restrictDirectNetwork,
            )
        }

        val path = shellQuote(ownershipFile.absolutePath)
        val exportOwner = "export $NEXO_PROCESS_OWNER_ENV=${shellQuote(ownershipToken)}"
        if (pty) {
            // PTY 会话由原生组件建立独立 session 并在退出时回收整个进程组，Root 与普通身份共用同一入口。
            val executable = ptyExecutable() ?: throw IOException("PTY 组件不可用")
            val script = "printf '%s group\\n' \"${'$'}${'$'}\" > $path; export TERM=$PTY_TERM_TYPE; $payload"
            return "$exportOwner; exec ${shellQuote(executable.absolutePath)} $ptyRows $ptyCols -- sh -c ${shellQuote(script)}"
        }
        val cleanupGroup =
                "nexo_cleanup_proc_group() { " +
                "for stat_file in /proc/[0-9]*/stat; do " +
                "[ -r \"${'$'}stat_file\" ] || continue; " +
                "IFS= read -r stat < \"${'$'}stat_file\" || continue; " +
                "pid=${'$'}{stat%% *}; rest=${'$'}{stat##*) }; set -- ${'$'}rest; " +
                "[ \"${'$'}3\" = \"${'$'}${'$'}\" ] || continue; " +
                "[ \"${'$'}pid\" = \"${'$'}${'$'}\" ] || kill -9 \"${'$'}pid\" 2>/dev/null; " +
                "done; }; " +
                "nexo_cleanup_ps_group() { " +
                "for pid in ${'$'}(ps -axo pid=,pgid= | " +
                "awk -v group=\"${'$'}${'$'}\" '${'$'}2 == group && ${'$'}1 != group { print ${'$'}1 }'); do " +
                "kill -9 \"${'$'}pid\" 2>/dev/null; done; }; " +
                "if [ -d /proc/${'$'}${'$'} ]; then " +
                "nexo_cleanup_proc_group; nexo_cleanup_proc_group; " +
                "else nexo_cleanup_ps_group; nexo_cleanup_ps_group; fi"
        val groupScript =
            "printf '%s group\\n' \"${'$'}${'$'}\" > $path; " +
                "$payload; nexo_status=${'$'}?; $cleanupGroup; exit ${'$'}nexo_status"
        val treeScript =
            "printf '%s tree\\n' \"${'$'}${'$'}\" > $path; $payload"
        val fallback = if (allowTreeFallback) {
            treeScript
        } else {
            "printf '%s unavailable\\n' \"${'$'}${'$'}\" > $path; exit 126"
        }
        val safeSetsid = shellQuote(setsidCommand)
        return "$exportOwner; if command -v $safeSetsid >/dev/null 2>&1; then " +
            "exec $safeSetsid -w sh -c ${shellQuote(groupScript)}; else $fallback; fi"
    }

    /**
     * Root 会话优先进入 Magisk/KernelSU/APatch BusyBox standalone ash，补齐 Android PATH 外的 applet。
     *
     * 交互式 PTY 例外：BusyBox 1.35.0–1.36.x 的 ash 在提示符等待输入时，任何信号打断 poll 都会让
     * 行编辑返回并另起一行新提示符（上游 bug 15256，1.37.0 修复，1.36.1 未回移）。控制台随软键盘和横竖屏
     * 同步窗口尺寸，每次 SIGWINCH 都会多出一行空提示符。命中这些版本时改用系统 sh（与 su 默认 shell 一致），
     * 并把 BusyBox applet 链接追加到 PATH 末尾，系统命令仍然优先。
     */
    internal fun buildAndroidPayload(identity: String, command: String?, interactivePty: Boolean = false): String {
        val shellArgument = command?.let { "-c ${shellQuote(it)}" }.orEmpty()
        if (identity != "root") {
            return "sh $shellArgument".trimEnd()
        }
        val discovery = AndroidBusyBox.discoveryScript()
        val ash = "export ASH_STANDALONE=1; \"${'$'}nexo_busybox\" ash $shellArgument"
        val busyBoxShell = if (interactivePty) {
            val applets = shellQuote(BUSYBOX_APPLET_DIR)
            "case \"${'$'}(\"${'$'}nexo_busybox\" 2>&1 | head -n 1)\" in " +
                "*' v1.35.'*|*' v1.36.'*) " +
                "mkdir -p $applets 2>/dev/null && \"${'$'}nexo_busybox\" --install -s $applets 2>/dev/null; " +
                "export PATH=\"${'$'}PATH:\"$applets; sh;; " +
                "*) $ash;; esac"
        } else {
            ash
        }
        return "$discovery; " +
            "if [ -n \"${'$'}nexo_busybox\" ]; then " +
            "export NEXO_BUSYBOX=\"${'$'}nexo_busybox\"; " +
            "$busyBoxShell; " +
            "else sh $shellArgument; fi"
    }

    /**
     * Linux 工具环境始终在独立 mount namespace 中启动，避免 bind mount 泄漏到 Android 全局。
     * chroot 不是安全沙箱；它只负责提供完整 Linux userland，Android 系统操作仍应走 android 环境。
     * [sharedMounts] 在 namespace 建立时按当前配置逐个 bind 到 rootfs 的 workspace/mounts/<name>，
     * 会话结束即随 namespace 回收，Android 侧不留需要卸载的全局挂载。
     */
    internal fun buildLinuxPayload(
        rootfsPath: String,
        command: String?,
        sharedMounts: List<SharedFolderMount> = emptyList(),
        termType: String = "dumb",
        inputsWorkspace: String = TerminalRuntime.userWorkspacePath,
        linuxBackend: LinuxExecutionBackend? = null,
        extraEnv: Map<String, String> = emptyMap(),
        extraReadOnlyMounts: Map<String, String> = emptyMap(),
        extraWritableMounts: Map<String, String> = emptyMap(),
        isolateFromHostStorage: Boolean = false,
        restrictDirectNetwork: Boolean = false,
        forDaemon: Boolean = false,
    ): String {
        val boundedCommand = linuxLimits?.command(command, forDaemon = forDaemon) ?: command
        val effectiveBackend = linuxBackend ?: LinuxEnvironmentPaths.backendOf(rootfsPath)
        if (effectiveBackend == LinuxExecutionBackend.PROOT) {
            return ProotCommandBuilder.payload(
                rootfsPath,
                boundedCommand,
                sharedMounts,
                termType,
                workspace = workspacePath ?: TerminalRuntime.userWorkspacePath,
                inputsWorkspace = inputsWorkspace,
                pkgStorePath = pkgStorePath,
                extraEnv = extraEnv,
                extraReadOnlyMounts = extraReadOnlyMounts,
                extraWritableMounts = extraWritableMounts,
                isolateFromHostStorage = isolateFromHostStorage,
                restrictDirectNetwork = restrictDirectNetwork,
            )
        }
        val rootfs = shellQuote(rootfsPath)
        val mode = if (boundedCommand == null) "session" else "command"
        val payload = shellQuote(boundedCommand.orEmpty())
        val workspaceHost = workspacePath ?: TerminalRuntime.userWorkspacePath
        val workspace = shellQuote(workspaceHost)
        val storeHost = pkgStorePath?.takeIf { it.isNotBlank() && File(it).isDirectory }
        val storeMount = storeHost?.let {
            "nexo_mount_optional ${shellQuote(it)} \"\$nexo_rootfs${LinuxOfflinePackageStore.GUEST_STORE_PATH}\" bind"
        }.orEmpty()
        val inputsMount = if (isolateFromHostStorage) "" else {
            "nexo_mount_optional ${shellQuote(inputsWorkspace)} \"\$nexo_rootfs${TerminalRuntime.LINUX_INPUTS_PATH}\" bind"
        }
        val roMountsBlock = extraReadOnlyMounts.entries
            .filter { (host, guest) ->
                host.isNotBlank() && guest.startsWith("/") &&
                    '\u0000' !in host && '\n' !in host && '\r' !in host &&
                    '\u0000' !in guest && '\n' !in guest && '\r' !in guest &&
                    ".." !in guest.split('/')
            }
            .joinToString("\n") { (host, guest) ->
                "nexo_mount_ro_optional ${shellQuote(host)} \"\$nexo_rootfs\"${shellQuote(guest)}"
            }
        val rwMountsBlock = extraWritableMounts.entries
            .filter { (host, guest) ->
                host.isNotBlank() && guest.startsWith("/") &&
                    '\u0000' !in host && '\n' !in host && '\r' !in host &&
                    '\u0000' !in guest && '\n' !in guest && '\r' !in guest &&
                    ".." !in guest.split('/')
            }
            .joinToString("\n") { (host, guest) ->
                "\"${'$'}nexo_busybox\" mkdir -p ${shellQuote(host)} 2>/dev/null || true\n" +
                    "nexo_mount_optional ${shellQuote(host)} \"\$nexo_rootfs\"${shellQuote(guest)} bind"
            }
        val extraEnvArgs = extraEnv.entries
            .filter { (key, value) -> key.matches(SAFE_ENV_KEY) && key !in FORBIDDEN_ENV_KEYS && '\u0000' !in value }
            .joinToString(" ") { (key, value) -> shellQuote("$key=$value") }
        val extraEnvSuffix = if (extraEnvArgs.isEmpty()) "" else " $extraEnvArgs"
        // name 经 SharedFolderMounts 校验只含 [A-Za-z0-9._-]，可安全拼进双引号路径。
        val mountsBlock = if (isolateFromHostStorage) "" else sharedMounts.joinToString("\n") { mount ->
            "nexo_mount_optional ${shellQuote(mount.sourcePath)} " +
                "\"\$nexo_rootfs${SharedFolderMounts.LINUX_MOUNTS_ROOT}/${mount.name}\" bind"
        }
        val wsCtxSource = TerminalRuntime.applicationContextOrNull?.filesDir?.absolutePath
            ?: File(workspaceHost).parentFile?.absolutePath
            ?: workspaceHost
        val innerScriptHead = """
            nexo_rootfs=${'$'}1
            nexo_busybox=${'$'}2
            nexo_mode=${'$'}3
            nexo_payload=${'$'}4
            nexo_ws_host=$workspace
            nexo_ws_ctx_src=${shellQuote(wsCtxSource)}
            nexo_ws_owner=${'$'}("${'$'}nexo_busybox" stat -c '%u:%g' "${'$'}nexo_ws_host" 2>/dev/null || true)
            ${AndroidBusyBox.readSelinuxContextScript("\"${'$'}nexo_ws_ctx_src\"", fallbackSourceExpr = "\"${'$'}nexo_ws_host\"", variable = "nexo_ws_ctx")}
            nexo_mount_required() {
              nexo_source=${'$'}1
              nexo_target=${'$'}2
              nexo_options=${'$'}3
              "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_target" || exit 125
              "${'$'}nexo_busybox" mount -o "${'$'}nexo_options" "${'$'}nexo_source" "${'$'}nexo_target" || exit 125
            }
            nexo_mount_optional() {
              nexo_source=${'$'}1
              nexo_target=${'$'}2
              nexo_options=${'$'}3
              "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_target" 2>/dev/null || return 0
              "${'$'}nexo_busybox" mount -o "${'$'}nexo_options" "${'$'}nexo_source" "${'$'}nexo_target" 2>/dev/null || true
            }
            nexo_mount_ro_optional() {
              nexo_source=${'$'}1
              nexo_target=${'$'}2
              "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_target" 2>/dev/null || return 0
              if "${'$'}nexo_busybox" mount -o bind "${'$'}nexo_source" "${'$'}nexo_target" 2>/dev/null; then
                "${'$'}nexo_busybox" mount -o remount,ro,bind "${'$'}nexo_target" 2>/dev/null || \
                  "${'$'}nexo_busybox" mount -o remount,ro,bind "${'$'}nexo_source" "${'$'}nexo_target" 2>/dev/null || \
                  mount -o remount,ro,bind "${'$'}nexo_target" 2>/dev/null || \
                  { "${'$'}nexo_busybox" umount "${'$'}nexo_target" 2>/dev/null || true; return 1; }
              fi
            }
            "${'$'}nexo_busybox" mount -t proc proc "${'$'}nexo_rootfs/proc" || exit 125
            nexo_mount_required /dev "${'$'}nexo_rootfs/dev" rbind
            nexo_mount_optional /sys "${'$'}nexo_rootfs/sys" rbind
            if [ -d /storage/emulated/0 ]; then
              nexo_mount_optional /storage/emulated/0 "${'$'}nexo_rootfs/storage/emulated/0" bind
            fi
            [ -d /data/local/tmp ] || exit 125
            nexo_mount_required /data/local/tmp "${'$'}nexo_rootfs/data/local/tmp" bind
            "${'$'}nexo_busybox" mkdir -p $workspace || exit 125
            nexo_mount_required $workspace "${'$'}nexo_rootfs/workspace" bind
        """.trimIndent()
        val chownFixup = """
            if [ -n "${'$'}nexo_ws_owner" ] && [ "${'$'}nexo_ws_owner" != "0:0" ]; then
              nexo_ws_uid=${'$'}{nexo_ws_owner%%:*}
              "${'$'}nexo_busybox" find "${'$'}nexo_ws_host" -user 0 -exec "${'$'}nexo_busybox" chown -h "${'$'}nexo_ws_owner" {} + 2>/dev/null || true
              "${'$'}nexo_busybox" find "${'$'}nexo_ws_host" -user "${'$'}nexo_ws_uid" -type d ! -perm -0700 -exec "${'$'}nexo_busybox" chmod u+rwx {} + 2>/dev/null || true
            fi
            ${AndroidBusyBox.applySelinuxContextScript("\"${'$'}nexo_ws_host\"", variable = "nexo_ws_ctx")}
        """.trimIndent()
        val innerScriptTail = """
            nexo_rc=0
            if [ "${'$'}nexo_mode" = command ]; then
              if [ -x "${'$'}nexo_rootfs/usr/bin/env" ]; then
                "${'$'}nexo_busybox" chroot "${'$'}nexo_rootfs" /usr/bin/env -i \
                  HOME=/root USER=root LOGNAME=root SHELL=/bin/sh TERM=$termType NO_COLOR=1 \
                  LANG=C.UTF-8 LC_ALL=C.UTF-8 VIRTUAL_ENV=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV} \
                  PATH=${ProotCommandBuilder.DEFAULT_LINUX_PATH}$extraEnvSuffix \
                  /bin/sh -lc "${'$'}nexo_payload"
                nexo_rc=${'$'}?
              else
                "${'$'}nexo_busybox" chroot "${'$'}nexo_rootfs" /bin/busybox env -i \
                  HOME=/root USER=root LOGNAME=root SHELL=/bin/sh TERM=$termType NO_COLOR=1 \
                  LANG=C.UTF-8 LC_ALL=C.UTF-8 VIRTUAL_ENV=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV} \
                  PATH=${ProotCommandBuilder.DEFAULT_LINUX_PATH}$extraEnvSuffix \
                  /bin/sh -lc "${'$'}nexo_payload"
                nexo_rc=${'$'}?
              fi
            elif [ -x "${'$'}nexo_rootfs/usr/bin/env" ]; then
              "${'$'}nexo_busybox" chroot "${'$'}nexo_rootfs" /usr/bin/env -i \
                HOME=/root USER=root LOGNAME=root SHELL=/bin/sh TERM=$termType \
                LANG=C.UTF-8 LC_ALL=C.UTF-8 VIRTUAL_ENV=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV} \
                PATH=${ProotCommandBuilder.DEFAULT_LINUX_PATH}$extraEnvSuffix \
                /bin/sh
              nexo_rc=${'$'}?
            else
              "${'$'}nexo_busybox" chroot "${'$'}nexo_rootfs" /bin/busybox env -i \
                HOME=/root USER=root LOGNAME=root SHELL=/bin/sh TERM=$termType \
                LANG=C.UTF-8 LC_ALL=C.UTF-8 VIRTUAL_ENV=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV} \
                PATH=${ProotCommandBuilder.DEFAULT_LINUX_PATH}$extraEnvSuffix \
                /bin/sh
              nexo_rc=${'$'}?
            fi
            $chownFixup
            exit "${'$'}nexo_rc"
        """.trimIndent()
        val innerScript = buildString {
            appendLine(innerScriptHead)
            if (mountsBlock.isNotEmpty()) appendLine(mountsBlock)
            if (roMountsBlock.isNotEmpty()) appendLine(roMountsBlock)
            if (rwMountsBlock.isNotEmpty()) appendLine(rwMountsBlock)
            if (storeMount.isNotEmpty()) appendLine(storeMount)
            if (inputsMount.isNotEmpty()) appendLine(inputsMount)
            append(innerScriptTail)
        }
        val discovery = AndroidBusyBox.discoveryScript()
        // Linux 的 /bin/sh 可能是绝对符号链接，Android 侧 -x 会按宿主根目录
        // 解析链接目标而误判缺失；符号链接视为存在，真实可执行性由 chroot 后的内核解析兜底。
        return "$discovery; " +
            "[ -n \"${'$'}nexo_busybox\" ] || { echo 'NEXO_LINUX_BUSYBOX_MISSING' >&2; exit 127; }; " +
            "nexo_rootfs=$rootfs; " +
            "[ -f \"${'$'}nexo_rootfs/${LinuxEnvironmentPaths.READY_MARKER}\" ] && " +
            "{ [ -x \"${'$'}nexo_rootfs/bin/sh\" ] || [ -h \"${'$'}nexo_rootfs/bin/sh\" ]; } && " +
            "( [ -x \"${'$'}nexo_rootfs/usr/bin/env\" ] || [ -x \"${'$'}nexo_rootfs/bin/busybox\" ] ) || " +
            "{ echo 'NEXO_LINUX_ENVIRONMENT_NOT_READY' >&2; exit 127; }; " +
            "\"${'$'}nexo_busybox\" unshare -m --propagation private " +
            "\"${'$'}nexo_busybox\" sh -c ${shellQuote(innerScript)} nexo-linux " +
            "\"${'$'}nexo_rootfs\" \"${'$'}nexo_busybox\" $mode $payload"
    }

    private fun terminateProcessTree(
        process: Process,
        metadataOverride: ProcessMetadata?,
    ) {
        val metadata = metadataOverride ?: synchronized(activeProcesses) { processMetadata[process] }
        val ownership = metadata?.takeUnless { it.rootLifetime?.isRevoked == true }?.let(::resolveProcessOwnership)
        if (metadata != null && ownership != null) {
            if (ownership.isolatedGroup) {
                signalProcessGroup(metadata, ownership)
            } else {
                signalProcessTree(metadata, ownership)
            }
        }
        runCatching { if (process.isAlive) process.destroy() }
        runCatching { if (process.isAlive) process.destroyForcibly() }
    }

    private fun terminateAndReap(
        process: Process,
        metadataOverride: ProcessMetadata?,
    ) {
        terminateProcessTree(process, metadataOverride)
        reapProcess(process)
    }

    private fun resolveProcessOwnership(metadata: ProcessMetadata): ProcessOwnership? {
        metadata.ownership?.let { ownership -> return ownership }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROCESS_OWNERSHIP_WAIT_MS)
        do {
            if (metadata.rootLifetime?.isRevoked == true) return null
            metadata.ownership?.let { ownership -> return ownership }
            val content = runCatching { metadata.ownershipFile.readText().trim() }.getOrNull().orEmpty()
            if (content.isNotEmpty()) {
                val ownership = parseProcessOwnership(content) ?: return null
                metadata.ownership = ownership
                metadata.ownershipFile.delete()
                return ownership
            }
            if (System.nanoTime() >= deadline) return null
            Thread.sleep(10)
        } while (true)
    }

    private fun parseProcessOwnership(content: String): ProcessOwnership? {
        val parts = content.split(Regex("\\s+"))
        val pid = parts.getOrNull(0)?.toLongOrNull()?.takeIf { value -> value > 1 } ?: return null
        val isolatedGroup = when (parts.getOrNull(1)) {
            "group" -> true
            "tree" -> false
            else -> return null
        }
        return ProcessOwnership(pid = pid, isolatedGroup = isolatedGroup)
    }

    private fun signalProcessGroup(metadata: ProcessMetadata, ownership: ProcessOwnership) {
        runSignalCommand(
            metadata = metadata,
            ownership = ownership,
            command = "kill -9 -${ownership.pid} 2>/dev/null || true",
            requireOwnershipProof = true,
        )
    }

    private fun signalProcessTree(metadata: ProcessMetadata, ownership: ProcessOwnership) {
        val script =
            "kill_tree() { " +
                "children=${'$'}(ps -axo pid=,ppid= | " +
                "awk -v parent=\"${'$'}1\" '${'$'}2 == parent { print ${'$'}1 }'); " +
                "for child in ${'$'}children; do kill_tree \"${'$'}child\"; done; " +
                "kill -9 \"${'$'}1\" 2>/dev/null || true; " +
                "}; kill_tree ${ownership.pid}"
        runSignalCommand(
            metadata = metadata,
            ownership = ownership,
            command = script,
            requireOwnershipProof = false,
        )
    }

    private fun runSignalCommand(
        metadata: ProcessMetadata,
        ownership: ProcessOwnership,
        command: String,
        requireOwnershipProof: Boolean,
    ) {
        if (metadata.rootLifetime?.isRevoked == true) return
        val procPath = "/proc/${ownership.pid}"
        val expectedOwner = shellQuote("$NEXO_PROCESS_OWNER_ENV=${metadata.ownershipToken}")
        val guardedCommand = if (requireOwnershipProof) {
            "[ -e $procPath ] || exit 0; " +
                "[ -r $procPath/environ ] || exit 0; " +
                "tr '\\000' '\\n' < $procPath/environ | grep -Fqx $expectedOwner || exit 0; " +
                command
        } else {
            command
        }
        val process = runCatching {
            val builder = if (metadata.identity == "root") {
                ProcessBuilder("su", "-c", guardedCommand)
            } else {
                ProcessBuilder("sh", "-c", guardedCommand)
            }
            builder
                .redirectOutput(File("/dev/null"))
                .redirectError(File("/dev/null"))
                .start()
        }.getOrNull() ?: return
        runCatching { process.outputStream.close() }
        val finished = runCatching {
            process.waitFor(PROCESS_SIGNAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!finished) runCatching { process.destroyForcibly() }
    }

    private class ProcessMetadata(
        val identity: String,
        val ownershipFile: File,
        val ownershipToken: String,
        val rootLifetime: RootExecutionLifetime?,
        val chrootWorkspaceHost: String? = null,
    ) {
        @Volatile
        var ownership: ProcessOwnership? = null
        val workspaceFixupDone = AtomicBoolean(false)
    }

    private data class ProcessOwnership(
        val pid: Long,
        val isolatedGroup: Boolean,
    )
}

internal data class ShellProcessOwnership(val pid: Long, val token: String, val isolatedGroup: Boolean)

/** 写入托管进程环境块的归属标记；巡检与停止前用它防止 PID 复用误杀。 */
internal const val NEXO_PROCESS_OWNER_ENV = "NEXO_PROCESS_OWNER"

internal fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

internal data class OneShotShellResult(
    val exitCode: Int,
    val output: ByteArray,
    val stderr: ByteArray,
    val outputTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val rootRevocation: RootCommandRevocation? = null,
)

/** 控制台 PTY 的前提是随包原生组件已被安装器提取为可执行文件；不启动进程，可在入口直接调用。 */
internal fun ptySupported(): Boolean = TerminalRuntime.nativeExecutable(PTY_EXECUTABLE) != null

internal const val PTY_EXECUTABLE = "libnexo_pty.so"
internal const val SHELL_STDIN_FAILED_EXIT_CODE = -4

/**
 * 一次性 Shell 命令原语：带超时回收与有界输出收集。调用方负责命令构造与输出解释；
 * 超时或 supervisor 关闭时整棵进程树由 [ShellProcessSupervisor] 回收。
 */
internal fun runOneShotShell(
    processSupervisor: ShellProcessSupervisor,
    identity: String,
    command: String,
    timeoutSeconds: Long,
    stdin: ByteArray? = null,
    environment: TerminalEnvironment = TerminalEnvironment.ANDROID,
    linuxRootfsPath: String? = null,
    linuxSharedMounts: List<SharedFolderMount> = emptyList(),
    maxOutputBytes: Int = Int.MAX_VALUE,
    rootLifetime: RootExecutionLifetime? = if (identity == "root") RootAccess.executionLifetime else null,
    linuxBackend: LinuxExecutionBackend? = null,
    extraEnv: Map<String, String> = emptyMap(),
    extraReadOnlyMounts: Map<String, String> = emptyMap(),
    extraWritableMounts: Map<String, String> = emptyMap(),
    isolateFromHostStorage: Boolean = false,
    restrictDirectNetwork: Boolean = false,
): OneShotShellResult {
    val controller = RuntimeInvocationScope.controller
    controller?.throwIfCancelled()
    var started = false
    fun revoked(): OneShotShellResult {
        val reason = if (started) RootCommandRevocation.AFTER_DISPATCH else RootCommandRevocation.BEFORE_DISPATCH
        return OneShotShellResult(-3, ByteArray(0), reason.code.toByteArray(), rootRevocation = reason)
    }
    val process = processSupervisor.startShellProcess(
        identity = identity,
        command = command,
        mergeStderr = false,
        environment = environment,
        linuxRootfsPath = linuxRootfsPath,
        linuxSharedMounts = linuxSharedMounts,
        rootLifetime = rootLifetime,
        onProcessStarted = { started = true },
        linuxBackend = linuxBackend,
        extraEnv = extraEnv,
        extraReadOnlyMounts = extraReadOnlyMounts,
        extraWritableMounts = extraWritableMounts,
        isolateFromHostStorage = isolateFromHostStorage,
        restrictDirectNetwork = restrictDirectNetwork,
    ) ?: return if (rootLifetime?.isRevoked == true) revoked() else OneShotShellResult(
        if (processSupervisor.isClosing) -3 else -1,
        ByteArray(0),
        when {
            processSupervisor.isClosing -> "操作已取消"
            else -> "无法启动进程"
        }.toByteArray(),
    )

    val cancelled = AtomicBoolean(false)
    var abnormalTermination = false
    val binding = controller?.register {
        cancelled.set(true)
        thread(name = "agent-terminal-call-cancel", isDaemon = true) { processSupervisor.terminateProcessTree(process) }
    }
    try {
        val output = ByteArrayOutputCollector()
        val stderr = ByteArrayOutputCollector()
        val outputThread = thread(name = "agent-terminal-stdout") {
            process.inputStream.use { input -> output.readFrom(input, maxOutputBytes) }
        }
        val stderrThread = thread(name = "agent-terminal-stderr") {
            process.errorStream.use { input -> stderr.readFrom(input, minOf(maxOutputBytes, 64 * 1024)) }
        }
        val stdinFailed = AtomicBoolean(false)
        val stdinThread = thread(name = "agent-terminal-stdin") {
            try {
                process.outputStream.use { out ->
                    if (stdin != null) out.write(stdin)
                }
            } catch (_: IOException) {
                // 校验失败或取消可能先关闭读端；由调用线程结合退出码处理，不能让写线程异常终止 Runtime。
                stdinFailed.set(true)
            }
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (rootLifetime?.isRevoked == true) {
            abnormalTermination = true
            return revoked()
        }
        if (!finished) {
            abnormalTermination = true
            processSupervisor.terminateProcessTree(process)
            outputThread.join(500)
            stderrThread.join(500)
            stdinThread.join(500)
            processSupervisor.reapProcess(process)
            return OneShotShellResult(-2, output.bytes(), "命令执行超时".toByteArray(), output.isTruncated(), stderr.isTruncated())
        }

        outputThread.join(500)
        stderrThread.join(500)
        stdinThread.join(500)
        if (rootLifetime?.isRevoked == true) {
            abnormalTermination = true
            return revoked()
        }
        val exitCode = process.exitValue()
        if (exitCode < 0) abnormalTermination = true
        if (cancelled.get()) {
            abnormalTermination = true
            return OneShotShellResult(-3, output.bytes(), "操作已取消".toByteArray(), output.isTruncated(), stderr.isTruncated())
        }
        // 子进程的失败保留原始语义；声称成功但输入传输失败时不能把不完整写入当作成功。
        if (exitCode == 0 && stdin?.isNotEmpty() == true && stdinFailed.get()) {
            return OneShotShellResult(
                SHELL_STDIN_FAILED_EXIT_CODE, output.bytes(), "命令输入传输失败".toByteArray(),
                output.isTruncated(),
            )
        }
        return OneShotShellResult(
            exitCode, output.bytes(), stderr.bytes(), output.isTruncated(), stderr.isTruncated(),
        )
    } catch (failure: Throwable) {
        abnormalTermination = true
        throw failure
    } finally {
        binding?.close()
        if (processSupervisor.isClosing || cancelled.get()) {
            abnormalTermination = true
            processSupervisor.terminateAndReap(process)
        } else {
            processSupervisor.reapProcess(process)
        }
        if (abnormalTermination) {
            processSupervisor.fixupWorkspaceOwnershipForProcess(process)
        }
        processSupervisor.unregisterProcess(process)
    }
}
