package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.LinuxExecutionSettings
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.terminal.shellQuote
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * Production Ubuntu 24.04 PRoot/Chroot resident daemon launcher using [ShellProcessSupervisor]
 * (`forDaemon = true`) and persistent NDJSON JSON-RPC 2.0 over stdin/stdout.
 */
class UbuntuResidentDaemonLauncher(
    private val context: Context,
    private val cliEnv: (pluginId: String) -> Map<String, String>,
    private val appendLog: (pluginId: String, level: String, message: String) -> Unit = { _, _, _ -> },
) : ResidentDaemonLauncher {

    override suspend fun launch(spec: ResidentDaemonLaunchSpec): ResidentDaemonSession = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(app)
        val preferred = LinuxEnvironmentSettingsRepository.backend(app, distribution)
        val backend = if (spec.requireRootless) {
            LinuxExecutionBackend.PROOT
        } else if (preferred == LinuxExecutionBackend.CHROOT && !TerminalRuntime.rootAvailable && ProotCommandBuilder.available()) {
            LinuxExecutionBackend.PROOT
        } else {
            preferred
        }
        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution, backend).absolutePath
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs)) {
            throw ResidentDaemonLaunchException("Ubuntu 24.04 运行环境未就绪", "PLUGIN2_LINUX_UNAVAILABLE")
        }
        if (backend == LinuxExecutionBackend.PROOT && !ProotCommandBuilder.available()) {
            throw ResidentDaemonLaunchException("PRoot 组件不可用", "PLUGIN2_LINUX_UNAVAILABLE")
        }
        if (backend == LinuxExecutionBackend.CHROOT && !TerminalRuntime.rootAvailable) {
            throw ResidentDaemonLaunchException("Root 环境不可用", "PLUGIN2_LINUX_UNAVAILABLE")
        }

        val targetArgs = spec.runtime.command ?: when (spec.runtime.type) {
            Plugin2RuntimeTypes.PYTHON -> listOf("python3", "-u", "./${spec.runtime.entry}")
            else -> listOf("node", "./${spec.runtime.entry}")
        }
        val guestCmd = "cd ${shellQuote(UbuntuPluginSubprocessBackend.GUEST_CODE_MOUNT)} && exec " +
            targetArgs.joinToString(" ", transform = ::shellQuote)
        val supervisor = ShellProcessSupervisor(
            pkgStorePath = TerminalRuntime.packageStorePath,
            linuxLimits = LinuxExecutionSettings.read(app),
            cliEnvProvider = resolveCliEnvProvider(spec, cliEnv),
        )
        val payload = supervisor.buildLinuxPayload(
            rootfsPath = rootfs,
            command = guestCmd,
            linuxBackend = backend,
            extraEnv = ShellProcessSupervisor.filterSafeExtraEnv(spec.env),
            extraReadOnlyMounts = mapOf(spec.stagedCodeDir.absolutePath to UbuntuPluginSubprocessBackend.GUEST_CODE_MOUNT),
            extraWritableMounts = mapOf(spec.dataDir.absolutePath to UbuntuPluginSubprocessBackend.GUEST_DATA_MOUNT),
            isolateFromHostStorage = spec.isolateFromHostStorage,
            restrictDirectNetwork = spec.restrictDirectNetwork,
            forDaemon = true,
        )
        val ownershipToken = UUID.randomUUID().toString().replace("-", "")
        val ownershipFile = File.createTempFile("nexo-p2-daemon-", ".owner", app.cacheDir)
        val launcherScript = ProcessNdjsonDaemonSession.buildProcessGroupLauncher(
            payload = payload,
            ownershipFile = ownershipFile,
            ownershipToken = ownershipToken,
        )
        val useRoot = backend == LinuxExecutionBackend.CHROOT
        val builder = if (useRoot) {
            ProcessBuilder("su", "-c", launcherScript)
        } else {
            ProcessBuilder("sh", "-c", launcherScript)
        }
        val process = try {
            builder.start()
        } catch (err: Throwable) {
            ownershipFile.delete()
            supervisor.beginClosing()
            throw ResidentDaemonLaunchException("无法启动常驻进程：${err.message}", "RESIDENT_PROCESS_START_FAILED", err)
        }
        ProcessNdjsonDaemonSession(
            pluginId = spec.record.id,
            process = process,
            daemonToken = spec.daemonToken,
            supervisor = supervisor,
            appendLog = appendLog,
            ownershipFile = ownershipFile,
            ownershipToken = ownershipToken,
            useRootForSignals = useRoot,
        )
    }

    internal companion object {
        internal fun resolveCliEnvProvider(
            spec: ResidentDaemonLaunchSpec,
            cliEnv: (String) -> Map<String, String>,
        ): () -> Map<String, String> {
            val isPersonalTrusted = spec.record.trustTier == PluginTrustTier.PERSONAL_TRUSTED &&
                !spec.isolateFromHostStorage &&
                !spec.restrictDirectNetwork
            return if (isPersonalTrusted) {
                {
                    cliEnv(spec.record.id)
                }
            } else {
                { emptyMap() }
            }
        }
    }
}

internal class ProcessNdjsonDaemonSession(
    private val pluginId: String,
    private val process: Process,
    override val daemonToken: String,
    private val supervisor: ShellProcessSupervisor? = null,
    private val appendLog: (pluginId: String, level: String, message: String) -> Unit = { _, _, _ -> },
    private val ownershipFile: File? = null,
    private val ownershipToken: String? = null,
    private val useRootForSignals: Boolean = false,
) : ResidentDaemonSession {
    private val closed = AtomicBoolean(false)
    private val pingSeq = AtomicInteger(-1)
    private val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
    private val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))

    override val pid: Long? = extractProcessPid(process)
    override val isAlive: Boolean get() = !closed.get() && process.isAlive

    init {
        thread(name = "nexo-p2-stderr-$pluginId", isDaemon = true) {
            runCatching {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { err ->
                    var line: String?
                    while (err.readLine().also { line = it } != null) {
                        val trimmed = line.orEmpty().trim()
                        if (trimmed.isNotEmpty()) appendLog(pluginId, "STDERR", trimmed)
                    }
                }
            }
        }
    }

    override suspend fun sendRpc(request: JSONObject, timeoutMs: Long): JSONObject = withContext(Dispatchers.IO) {
        if (!isAlive) throw IOException("RESIDENT_DAEMON_NOT_ALIVE")
        val rpcId = request.optInt("id", -1)
        withTimeout(timeoutMs) {
            writer.write(request.toString())
            writer.write("\n")
            writer.flush()
            while (true) {
                val rawLine = reader.readLine() ?: throw IOException("RESIDENT_DAEMON_EOF")
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue
                if (!trimmed.startsWith("{")) {
                    appendLog(pluginId, "STDOUT", trimmed)
                    continue
                }
                val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
                if (parsed == null) {
                    appendLog(pluginId, "STDOUT", trimmed)
                    continue
                }
                if ((parsed.optInt("id", Int.MIN_VALUE) == rpcId || parsed.optString("jsonrpc") == "2.0") &&
                    (parsed.has("result") || parsed.has("error"))
                ) {
                    return@withTimeout parsed
                }
                appendLog(pluginId, "STDOUT", trimmed)
            }
            @Suppress("UNREACHABLE_CODE")
            throw IOException("RESIDENT_DAEMON_EOF")
        }
    }

    override suspend fun ping(timeoutMs: Long): Boolean {
        if (!isAlive) return false
        val id = pingSeq.getAndDecrement()
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", "plugin.ping")
            .put("params", JSONObject().put("token", daemonToken))
        return runCatching {
            val reply = sendRpc(req, timeoutMs)
            reply.has("result") || reply.has("error")
        }.getOrDefault(false)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { writer.close() }
        runCatching { reader.close() }
        val ownership = readOwnership()
        runCatching {
            if (process.isAlive) {
                process.waitFor(350, TimeUnit.MILLISECONDS)
            }
        }
        terminateProcessGroupAndTree(ownership)
        runCatching {
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            }
        }
        runCatching { ownershipFile?.delete() }
        runCatching { supervisor?.beginClosing() }
    }

    private fun readOwnership(): Pair<Long, Boolean>? {
        val raw = runCatching { ownershipFile?.takeIf(File::isFile)?.readText(Charsets.UTF_8)?.trim() }.getOrNull().orEmpty()
        if (raw.isNotEmpty()) {
            val parts = raw.split(Regex("\\s+"))
            val parsedPid = parts.getOrNull(0)?.toLongOrNull()?.takeIf { it > 1L }
            if (parsedPid != null) {
                return parsedPid to (parts.getOrNull(1) == "group")
            }
        }
        return pid?.takeIf { it > 1L }?.let { it to false }
    }

    private fun terminateProcessGroupAndTree(ownership: Pair<Long, Boolean>?) {
        val targetPids = buildSet {
            ownership?.first?.takeIf { it > 1L }?.let(::add)
            pid?.takeIf { it > 1L }?.let(::add)
        }
        if (targetPids.isEmpty()) return
        val script = buildTerminationScript(
            leaderPid = ownership?.first,
            isolatedGroup = ownership?.second == true,
            treeRootPids = targetPids,
            ownershipToken = ownershipToken,
        )
        val killer = runCatching {
            val builder = if (useRootForSignals) ProcessBuilder("su", "-c", script) else ProcessBuilder("sh", "-c", script)
            builder.redirectOutput(File("/dev/null")).redirectError(File("/dev/null")).start()
        }.getOrNull() ?: return
        runCatching { killer.outputStream.close() }
        val finished = runCatching { killer.waitFor(1_500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) runCatching { killer.destroyForcibly() }
    }

    companion object {
        internal const val DAEMON_OWNER_ENV = "NEXO_DAEMON_OWNER"

        internal fun buildProcessGroupLauncher(
            payload: String,
            ownershipFile: File,
            ownershipToken: String,
        ): String {
            val ownerPath = shellQuote(ownershipFile.absolutePath)
            val exportOwner = "export $DAEMON_OWNER_ENV=${shellQuote(ownershipToken)}"
            val groupInner = "printf '%s group\\n' \"${'$'}${'$'}\" > $ownerPath; exec sh -c ${shellQuote(payload)}"
            val treeFallback = "printf '%s tree\\n' \"${'$'}${'$'}\" > $ownerPath; exec sh -c ${shellQuote(payload)}"
            return "$exportOwner; if command -v setsid >/dev/null 2>&1; then " +
                "exec setsid -w sh -c ${shellQuote(groupInner)}; else $treeFallback; fi"
        }

        internal fun buildTerminationScript(
            leaderPid: Long?,
            isolatedGroup: Boolean,
            treeRootPids: Set<Long>,
            ownershipToken: String?,
        ): String {
            val parts = mutableListOf<String>()
            if (leaderPid != null && isolatedGroup) {
                val guard = if (!ownershipToken.isNullOrBlank()) {
                    val expected = shellQuote("$DAEMON_OWNER_ENV=$ownershipToken")
                    "[ -r /proc/$leaderPid/environ ] && tr '\\000' '\\n' < /proc/$leaderPid/environ | grep -Fqx $expected && "
                } else ""
                parts += "${guard}(kill -TERM -$leaderPid 2>/dev/null || true; sleep 0.15; kill -KILL -$leaderPid 2>/dev/null || true)"
            }
            val roots = treeRootPids.joinToString(" ")
            parts += "kill_tree() { " +
                "p=${'$'}1; " +
                "for stat_file in /proc/[0-9]*/stat; do " +
                "[ -r \"${'$'}stat_file\" ] || continue; " +
                "IFS= read -r st < \"${'$'}stat_file\" || continue; " +
                "cpid=${'$'}{st%% *}; rest=${'$'}{st##*) }; set -- ${'$'}rest; " +
                "[ \"${'$'}2\" = \"${'$'}p\" ] && [ \"${'$'}cpid\" != \"${'$'}p\" ] && kill_tree \"${'$'}cpid\"; " +
                "done; " +
                "kill -KILL \"${'$'}p\" 2>/dev/null || true; " +
                "}; for r in $roots; do kill_tree \"${'$'}r\"; done"
            return parts.joinToString("; ")
        }

        internal fun extractProcessPid(process: Process): Long? {
            runCatching {
                val method = process.javaClass.getMethod("pid")
                (method.invoke(process) as? Number)?.toLong()?.takeIf { it > 0L }?.let { return it }
            }
            runCatching {
                val field = process.javaClass.getDeclaredField("pid").apply { isAccessible = true }
                (field.get(process) as? Number)?.toLong()?.takeIf { it > 0L }?.let { return it }
            }
            return null
        }
    }
}
