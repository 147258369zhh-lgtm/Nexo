package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * [UbuntuSubprocessRunner] 的默认实现，封装 [ShellProcessSupervisor] 在共享 Ubuntu 24.04 LTS rootfs
 * 内执行有界、带超时与进程组清理的子进程。
 *
 * 当 `request.requireRootless == true`（例如第三方导入插件的 Python/Node 后端）时，
 * 强制使用免 Root 的 PRoot（`identity = "user"`）执行，禁止提升到 Root Chroot。
 */
class DefaultUbuntuSubprocessRunner internal constructor(
    private val context: Context? = null,
    private val rootfsProvider: (LinuxExecutionBackend) -> String? = { backend ->
        context?.applicationContext?.let { app ->
            val distribution = LinuxEnvironmentSettingsRepository.current(app)
            LinuxEnvironmentPaths.rootfsDir(app, distribution, backend).absolutePath
        }
    },
    private val preferredBackendProvider: () -> LinuxExecutionBackend = {
        context?.applicationContext?.let { app ->
            val distribution = LinuxEnvironmentSettingsRepository.current(app)
            LinuxEnvironmentSettingsRepository.backend(app, distribution)
        } ?: LinuxExecutionBackend.PROOT
    },
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    private val prootAvailable: () -> Boolean = { ProotCommandBuilder.available() },
    private val shellExecutor: (SubprocessDispatch) -> OneShotShellResult = ::executeWithSupervisor,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : UbuntuSubprocessRunner {

    constructor(context: Context) : this(context = context, clockMs = System::currentTimeMillis)

    internal data class SubprocessDispatch(
        val identity: String,
        val backend: LinuxExecutionBackend,
        val rootfsPath: String,
        val shellCommand: String,
        val timeoutSeconds: Long,
        val maxOutputBytes: Int,
        val env: Map<String, String>,
        val readOnlyMounts: Map<String, String>,
        val writableMounts: Map<String, String> = emptyMap(),
        val isolateFromHostStorage: Boolean = false,
        val restrictDirectNetwork: Boolean = false,
        val bridgeEnv: Map<String, String> = emptyMap(),
    )

    override fun isAvailable(requireRootless: Boolean): Boolean {
        val backend = resolveBackend(requireRootless)
        val rootfs = rootfsProvider(backend)
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs)) return false
        return when (backend) {
            LinuxExecutionBackend.PROOT -> prootAvailable()
            LinuxExecutionBackend.CHROOT -> !requireRootless && rootAvailable()
        }
    }

    override suspend fun run(request: UbuntuSubprocessRequest): UbuntuSubprocessResult = withContext(Dispatchers.IO) {
        val startedMs = clockMs()
        val backend = resolveBackend(request.requireRootless)
        if (request.requireRootless && backend != LinuxExecutionBackend.PROOT) {
            return@withContext UbuntuSubprocessResult(
                exitCode = EXIT_BACKEND_UNAVAILABLE,
                stderr = "ROOTLESS_BACKEND_REQUIRED",
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }
        val rootfs = rootfsProvider(backend)
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs) || rootfs.isNullOrBlank()) {
            return@withContext UbuntuSubprocessResult(
                exitCode = EXIT_ENV_NOT_READY,
                stderr = "UBUNTU_ENVIRONMENT_NOT_READY",
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }
        if (backend == LinuxExecutionBackend.PROOT && !prootAvailable()) {
            return@withContext UbuntuSubprocessResult(
                exitCode = EXIT_BACKEND_UNAVAILABLE,
                stderr = "PROOT_UNAVAILABLE",
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }
        if (backend == LinuxExecutionBackend.CHROOT && !rootAvailable()) {
            return@withContext UbuntuSubprocessResult(
                exitCode = EXIT_BACKEND_UNAVAILABLE,
                stderr = "ROOT_UNAVAILABLE",
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }

        val sanitizedEnv = filterEnv(request.env)
        val shellCommand = buildGuestCommand(request.workDir, request.command)
        val timeoutSeconds = ceil(request.timeoutMs / 1000.0).toLong().coerceAtLeast(1L)
        val bridgeEnv = if (request.isolateFromHostStorage || request.restrictDirectNetwork) {
            emptyMap()
        } else if (!sanitizedEnv["NEXO_PLUGIN_ID"].isNullOrBlank()) {
            emptyMap()
        } else {
            TerminalRuntime.host?.defaultCliBridgeEnv().orEmpty()
        }
        val dispatch = SubprocessDispatch(
            identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
            backend = backend,
            rootfsPath = rootfs,
            shellCommand = shellCommand,
            timeoutSeconds = timeoutSeconds,
            maxOutputBytes = request.maxOutputBytes,
            env = sanitizedEnv,
            readOnlyMounts = request.extraReadOnlyMounts,
            writableMounts = request.extraWritableMounts,
            isolateFromHostStorage = request.isolateFromHostStorage,
            restrictDirectNetwork = request.restrictDirectNetwork,
            bridgeEnv = bridgeEnv,
        )
        val raw = runInterruptible { shellExecutor(dispatch) }
        val durationMs = (clockMs() - startedMs).coerceAtLeast(0L)
        UbuntuSubprocessResult(
            exitCode = raw.exitCode,
            stdout = raw.output.decodeToString(),
            stderr = raw.stderr.decodeToString(),
            timedOut = raw.exitCode == -2,
            truncated = raw.outputTruncated || raw.stderrTruncated,
            durationMs = durationMs,
        )
    }

    internal fun resolveBackend(requireRootless: Boolean): LinuxExecutionBackend =
        if (requireRootless) {
            LinuxExecutionBackend.PROOT
        } else {
            val preferred = preferredBackendProvider()
            if (preferred == LinuxExecutionBackend.CHROOT && !rootAvailable() && prootAvailable()) {
                LinuxExecutionBackend.PROOT
            } else {
                preferred
            }
        }

    companion object {
        const val EXIT_ENV_NOT_READY: Int = 127
        const val EXIT_BACKEND_UNAVAILABLE: Int = 126

        private val FORBIDDEN_ENV_KEYS: Set<String> = setOf(
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "PROOT_LOADER",
            "PROOT_TMP_DIR",
            // The bridge authority, origin and URL are issued together by the host.
            "NEXO_CLI_URL", "NEXO_CLI_TOKEN", "NEXO_OPENAI_BASE_URL", "NEXO_OPENAI_API_KEY",
            "NEXO_RUN_ID", "NEXO_DEV_HOST", "NEXO_DEV_PORT_RANGE",
            "BASH_ENV",
            "ENV",
        )

        internal fun filterEnv(raw: Map<String, String>): Map<String, String> = buildMap {
            put("LANG", "C.UTF-8")
            put("LC_ALL", "C.UTF-8")
            raw.forEach { (key, value) ->
                if (key !in FORBIDDEN_ENV_KEYS) {
                    put(key, value)
                }
            }
        }

        internal fun buildGuestCommand(workDir: String, command: List<String>): String {
            val quotedArgs = command.joinToString(" ", transform = ::shellQuote)
            return "cd ${shellQuote(workDir)} || exit 72\nexec $quotedArgs"
        }

        internal fun shouldInjectCliEnv(dispatch: SubprocessDispatch): Boolean =
            !dispatch.env["NEXO_PLUGIN_ID"].isNullOrBlank() &&
                dispatch.env["NEXO_PLUGIN_TRUST_TIER"] == PluginTrustTier.PERSONAL_TRUSTED.wireValue &&
                dispatch.env["NEXO_PLUGIN_ISOLATED_EXPORT"] != "true" &&
                !dispatch.isolateFromHostStorage &&
                !dispatch.restrictDirectNetwork

        private fun executeWithSupervisor(dispatch: SubprocessDispatch): OneShotShellResult {
            val injectCli = shouldInjectCliEnv(dispatch)
            val supervisor = ShellProcessSupervisor(
                pkgStorePath = TerminalRuntime.packageStorePath,
                cliEnvProvider = if (injectCli) {
                    {
                        TerminalRuntime.host?.pluginCliBridgeEnv(dispatch.env.getValue("NEXO_PLUGIN_ID")).orEmpty()
                    }
                } else {
                    { dispatch.bridgeEnv }
                },
            )
            return try {
                runOneShotShell(
                    processSupervisor = supervisor,
                    identity = dispatch.identity,
                    command = dispatch.shellCommand,
                    timeoutSeconds = dispatch.timeoutSeconds,
                    environment = TerminalEnvironment.UBUNTU,
                    linuxRootfsPath = dispatch.rootfsPath,
                    maxOutputBytes = dispatch.maxOutputBytes,
                    linuxBackend = dispatch.backend,
                    extraEnv = dispatch.env,
                    extraReadOnlyMounts = dispatch.readOnlyMounts,
                    extraWritableMounts = dispatch.writableMounts,
                    isolateFromHostStorage = dispatch.isolateFromHostStorage,
                    restrictDirectNetwork = dispatch.restrictDirectNetwork,
                )
            } finally {
                supervisor.beginClosing()
            }
        }
    }
}
