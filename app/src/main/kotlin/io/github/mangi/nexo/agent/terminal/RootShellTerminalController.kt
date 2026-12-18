package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootCommandRevocation
import io.github.mangi.nexo.agent.device.RootExecutionLifetime
import io.github.mangi.nexo.agent.tool.requiredText
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore

internal class RootShellTerminalController(
    private val logger: AgentLogger,
    linuxRootfsPath: String? = null,
    linuxRootfsPathProvider: ((TerminalEnvironment) -> String?)? = null,
    private val processSupervisor: ShellProcessSupervisor = ShellProcessSupervisor(),
    private val detachedSupervisor: DetachedTaskSupervisor? = null,
    private val backgroundJobs: BackgroundTerminalJobs? = null,
    private val linuxSharedMountsProvider: () -> List<SharedFolderMount> = { emptyList() },
    selectedLinuxEnvironmentProvider: () -> TerminalEnvironment = {
        TerminalEnvironment.UBUNTU
    },
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    executionContext: TerminalExecutionContext? = null,
    private val linuxMemoryPressure: () -> Boolean = { false },
) : AutoCloseable {
    private companion object {
        const val USER_STORAGE = "/storage/emulated/0"
        val MAX_TIMEOUT_SECONDS: Int
            get() = AgentRuntimeLimitsStore.current().terminalMaxTimeoutSeconds
        val DEFAULT_TIMEOUT_MS: Int
            get() = AgentRuntimeLimitsStore.current().terminalDefaultTimeoutSeconds * 1_000
        const val MAX_OUTPUT_CHARS = 16_000
        const val MAX_COMMAND_OUTPUT_BYTES = 256 * 1024
    }

    private val sessions = linkedMapOf<String, TerminalSession>()
    private val cleanupStarted = AtomicBoolean(false)
    val executionContext: TerminalExecutionContext = executionContext ?: run {
        val linuxEnvironment = selectedLinuxEnvironmentProvider()
        TerminalExecutionContext(
            linuxEnvironment = linuxEnvironment,
            linuxRootfsPath = if (linuxRootfsPathProvider != null) {
                linuxRootfsPathProvider(linuxEnvironment)
            } else {
                linuxRootfsPath
            },
        )
    }

    fun executeTool(name: String, args: JSONObject): String {
        RuntimeInvocationScope.controller?.throwIfCancelled()
        return when (name) {
        "terminal" -> terminal(args)
        "terminal_job" -> terminalJob(args)
        "terminal_daemon" -> terminalDaemon(args)
        else -> errorJson("UNKNOWN_TOOL", "未知终端工具：$name")
        }
    }

    private fun terminal(args: JSONObject): String = when (args.optString("action", "exec").lowercase()) {
        "open" -> openSession(
            identity = args.optString("identity"),
            cwd = args.optString("cwd").ifBlank { null },
            environment = args.optString("environment", "android"),
        )
        "exec" -> execInTerminal(
            command = args.requiredText("command"),
            cwd = args.optString("cwd").ifBlank { null },
            timeoutMs = args.optInt("timeout_ms", DEFAULT_TIMEOUT_MS),
            identity = args.optString("identity"),
            environment = args.optString("environment", "android"),
            mergeStderr = args.optBoolean("merge_stderr", false),
            sessionId = args.optString("session_id").ifBlank { null },
        )
        "ffmpeg_info" -> {
            require(args.length() == 1) { "ffmpeg_info accepts no additional arguments" }
            execInTerminal(
                command = "/usr/bin/ffmpeg -version", cwd = null, timeoutMs = 8_000,
                identity = "", environment = SELECTED_LINUX_WIRE_NAME, mergeStderr = true, sessionId = null,
            )
        }
        "close" -> closeTerminal(args.optString("session_id"))
        else -> errorJson("UNSUPPORTED_TERMINAL_ACTION", "terminal action 仅支持 exec/open/close")
    }

    private fun terminalJob(args: JSONObject): String {
        val jobs = backgroundJobs ?: return errorJson("BACKGROUND_UNAVAILABLE", "后台命令宿主不可用")
        return when (args.optString("action").lowercase()) {
            "start" -> {
                if (processSupervisor.isClosing) return errorJson("TERMINAL_CLOSED", "当前运行已结束，不能再启动任务")
                val launcher = detachedSupervisor ?: return errorJson("BACKGROUND_UNAVAILABLE", "后台进程宿主不可用")
                val environment = normalizeEnvironment(args.optString("environment", "android"))
                val identity = normalizeIdentity(args.optString("identity").ifBlank { defaultIdentity(environment) })
                environmentPreflight(identity, environment)?.let { return it }
                val cwd = normalizeCwd(args.optString("cwd").ifBlank { null }, environment, identity)
                val command = args.requiredText("command")
                if (command.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
                bindRunCancellation(
                    jobs = jobs,
                    result = jobs.start(launcher, command, cwd, identity, environment,
                        args.optString("description", "后台命令"), args.optLong("timeout_ms", 600_000)),
                )
            }
            "list" -> jobs.list(args.optBoolean("active_only", true))
            "read" -> jobs.read(args.requiredText("job_id"), args.optInt("max_bytes", 16_000))
            "wait" -> jobs.waitFor(args.requiredText("job_id"), args.optLong("wait_ms", 30_000)) { processSupervisor.isClosing }
            "stop" -> jobs.stop(args.requiredText("job_id"))
            else -> errorJson("UNSUPPORTED_TERMINAL_ACTION", "terminal_job action 仅支持 start/list/read/wait/stop")
        }
    }

    private fun terminalDaemon(args: JSONObject): String = when (args.optString("action").lowercase()) {
        "start" -> daemonStart(
            command = args.requiredText("command"),
            cwd = args.optString("cwd").ifBlank { null },
            identity = args.optString("identity"),
            environment = args.optString("environment", "android"),
        )
        "list" -> daemonList()
        "logs" -> daemonLogs(args.optString("task_id"))
        "stop" -> daemonStop(args.optString("task_id"))
        else -> errorJson("UNSUPPORTED_TERMINAL_ACTION", "terminal_daemon action 仅支持 start/list/logs/stop")
    }

    /**
     * Runtime 取消收回本 Run 启动的后台命令；正常回复结束不触发，跨 Run 生命周期保持原样。
     * 嵌套资源作用域会在工具调用结束时立即关闭，此时不登记，避免误杀长任务。
     */
    private fun bindRunCancellation(jobs: BackgroundTerminalJobs, result: String): String {
        val payload = runCatching { JSONObject(result) }.getOrNull() ?: return result
        if (!payload.optBoolean("ok") || !payload.optBoolean("running")) return result
        val jobId = payload.optString("job_id")
        if (jobId.isBlank() || RuntimeInvocationScope.resourceScope != null) return result
        RuntimeInvocationScope.controller?.register { jobs.stopAsync(jobId, "cancelled") }
        return result
    }

    private fun openSession(identity: String, cwd: String?, environment: String): String {
        val normalizedEnvironment = normalizeEnvironment(environment)
        val normalizedIdentity = normalizeIdentity(identity.ifBlank { defaultIdentity(normalizedEnvironment) })
        val rootLifetime = if (normalizedIdentity == "root") RootAccess.executionLifetime else null
        val sessionRootfs = rootfsPathFor(normalizedEnvironment)
        environmentPreflight(normalizedIdentity, normalizedEnvironment, sessionRootfs)?.let { return it }
        val safeCwd = normalizeCwd(cwd, normalizedEnvironment, normalizedIdentity)
        val id = "term_" + UUID.randomUUID().toString().take(8)
        val process = startSessionProcess(normalizedIdentity, normalizedEnvironment, sessionRootfs, rootLifetime)
            ?: return if (rootLifetime?.isRevoked == true) rootRevocationJson(RootCommandRevocation.BEFORE_DISPATCH)
            else errorJson(
                "PROCESS_START_FAILED",
                "无法启动 ${normalizedEnvironment.wireName}/$normalizedIdentity terminal session",
            )
        val stdout = ByteArrayOutputCollector()
        val stderr = ByteArrayOutputCollector()
        val session = TerminalSession(
            id = id,
            identity = normalizedIdentity,
            environment = normalizedEnvironment,
            rootfsPath = sessionRootfs,
            cwd = safeCwd,
            createdAt = System.currentTimeMillis(),
            process = process,
            rootLifetime = rootLifetime,
            stdout = stdout,
            stderr = stderr
        )
        session.stdoutThread = thread(name = "agent-terminal-session-stdout-$id", isDaemon = true) {
            process.inputStream.use { input -> stdout.readFrom(input) }
        }
        session.stderrThread = thread(name = "agent-terminal-session-stderr-$id", isDaemon = true) {
            process.errorStream.use { input -> stderr.readFrom(input) }
        }
        session.waiterThread = thread(name = "agent-terminal-session-waiter-$id", isDaemon = true) {
            try {
                runCatching { process.waitFor() }
            } finally {
                processSupervisor.fixupWorkspaceOwnershipForProcess(process)
                processSupervisor.retireExitedProcess(process)
            }
        }
        if (!processSupervisor.transferActiveProcess(process) {
                synchronized(sessions) { sessions[id] = session }
            }
        ) {
            processSupervisor.terminateAndReap(process)
            processSupervisor.unregisterProcess(process)
            return if (rootLifetime?.isRevoked == true) rootRevocationJson(RootCommandRevocation.BEFORE_DISPATCH)
            else errorJson("TERMINAL_CLOSED", "terminal controller 已关闭")
        }

        val mkdirDefault = if (safeCwd == androidWorkspace()) "mkdir -p ${shellQuote(safeCwd)} && " else ""
        val probeMarker = TerminalExecutionProbe.marker()
        val setup = "${mkdirDefault}cd ${shellQuote(safeCwd)} && export TERM=dumb NO_COLOR=1 && {\n${TerminalExecutionProbe.script(probeMarker)}\n}"
        val setupResult = runSessionCommand(session, setup, timeoutMs = 5_000)
        if (setupResult.exitCode != 0 || setupResult.timedOut) {
            closeSession(id)
            setupResult.rootRevocation?.let { return rootRevocationJson(it) }
            return errorJson("SESSION_OPEN_FAILED", setupResult.stderr.ifBlank { "exit=${setupResult.exitCode}" })
        }
        session.cwd = setupResult.cwd ?: safeCwd
        session.runtime = TerminalExecutionProbe.extract(setupResult.stdout, probeMarker, normalizedIdentity, normalizedEnvironment).runtime
        session.stdout.clear()
        session.stderr.clear()
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "open")
            .put("session_id", id)
            .put("identity", normalizedIdentity)
            .put("environment", normalizedEnvironment.wireName)
            .put("cwd", session.cwd)
            .put("runtime", session.runtime ?: JSONObject.NULL)
            .put("status", "open")
            .toString()
    }

    private fun execInTerminal(
        command: String,
        cwd: String?,
        timeoutMs: Int,
        identity: String,
        environment: String,
        mergeStderr: Boolean,
        sessionId: String?,
    ): String {
        val session = sessionId?.takeIf { it.isNotBlank() }?.let { id ->
            synchronized(sessions) { sessions[id] }
                ?: return errorJson("SESSION_NOT_FOUND", "未找到 terminal session：$id")
        }
        val effectiveEnvironment = session?.environment ?: normalizeEnvironment(environment)
        val effectiveIdentity = session?.identity ?: normalizeIdentity(identity.ifBlank { defaultIdentity(effectiveEnvironment) })
        val rootLifetime = session?.rootLifetime
            ?: if (effectiveIdentity == "root") RootAccess.executionLifetime else null
        if (session?.rootLifetime?.isRevoked == true) {
            closeSession(session.id)
            return rootRevocationJson(RootCommandRevocation.BEFORE_DISPATCH)
        }
        environmentPreflight(effectiveIdentity, effectiveEnvironment, session?.rootfsPath ?: rootfsPathFor(effectiveEnvironment))?.let { return it }
        val scopedCommand = TerminalTaskOutput.command(
            command, RuntimeInvocationScope.controller?.executionIdentity?.runId?.value,
            if (effectiveEnvironment.isLinux) executionContext.linuxWorkspacePath else executionContext.linuxHostWorkspacePath,
        )
        if (session != null) {
            return execInSession(
                session = session,
                command = scopedCommand,
                timeoutMs = timeoutMs,
                mergeStderr = mergeStderr
            )
        }
        return runCommand(
            command = scopedCommand,
            cwd = cwd,
            timeoutSeconds = ((timeoutMs.coerceIn(1, MAX_TIMEOUT_SECONDS * 1000) + 999) / 1000)
                .coerceIn(1, MAX_TIMEOUT_SECONDS),
            identity = effectiveIdentity,
            environment = effectiveEnvironment,
            mergeStderr = mergeStderr,
            rootLifetime = rootLifetime,
        )
    }

    private fun daemonStart(
        command: String,
        cwd: String?,
        identity: String,
        environment: String,
    ): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        val trimmed = command.trim()
        if (trimmed.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
        val normalizedEnvironment = normalizeEnvironment(environment)
        val normalizedIdentity = normalizeIdentity(identity.ifBlank { defaultIdentity(normalizedEnvironment) })
        environmentPreflight(normalizedIdentity, normalizedEnvironment)?.let { return it }
        val safeCwd = normalizeCwd(cwd, normalizedEnvironment, normalizedIdentity)
        return when (val result = supervisor.start(trimmed, safeCwd, normalizedIdentity, normalizedEnvironment)) {
            is DaemonStartResult.Started -> JSONObject()
                .put("ok", true)
                .put("tool", "terminal_daemon")
                .put("action", "start")
                .put("task_id", result.task.id)
                .put("pid", result.task.pid)
                .put("identity", result.task.identity)
                .put("environment", result.task.environment.wireName)
                .put("cwd", result.task.cwd)
                .toString()
            is DaemonStartResult.Failed -> errorJson(result.code, result.message)
        }
    }

    private fun daemonList(): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        val statuses = supervisor.list().filterNot { it.task.commandTask }
        val tasks = JSONArray()
        statuses.forEach { status ->
            tasks.put(
                JSONObject()
                    .put("task_id", status.task.id)
                    .put("pid", status.task.pid)
                    .put("running", status.running)
                    .put("command", status.task.command)
                    .put("cwd", status.task.cwd)
                    .put("identity", status.task.identity)
                    .put("environment", status.task.environment.wireName)
                    .put("started_at", status.task.startedAt)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal_daemon")
            .put("action", "list")
            .put("task_count", statuses.size)
            .put("running_count", statuses.count { it.running })
            .put("tasks", tasks)
            .toString()
    }

    private fun daemonLogs(taskId: String): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        if (taskId.isBlank()) return errorJson("INVALID_ARGUMENT", "task_id 不能为空")
        val result = supervisor.readLogs(taskId)
        if (!result.ok) {
            return errorJson(result.code.ifBlank { "LOGS_UNAVAILABLE" }, result.message)
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal_daemon")
            .put("action", "logs")
            .put("task_id", taskId)
            .put("log", result.text.truncateForJson())
            .put("log_truncated", result.truncated || result.text.length > MAX_OUTPUT_CHARS)
            .toString()
    }

    private fun daemonStop(taskId: String): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        if (taskId.isBlank()) return errorJson("INVALID_ARGUMENT", "task_id 不能为空")
        val task = supervisor.findTask(taskId) ?: return errorJson("TASK_NOT_FOUND", "未找到守护任务：$taskId")
        if (task.identity == "root" && !rootAvailable()) return errorJson("ROOT_REQUIRED", "Root 授权不可用")
        if (!supervisor.stop(taskId)) {
            return errorJson("DAEMON_STOP_FAILED", "守护任务停止失败，请重试")
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal_daemon")
            .put("action", "stop")
            .put("task_id", taskId)
            .toString()
    }

    private fun closeTerminal(sessionId: String): String {
        if (sessionId.isBlank()) return errorJson("INVALID_ARGUMENT", "关闭会话需要 session_id")
        if (!closeSession(sessionId)) return errorJson("SESSION_NOT_FOUND", "未找到 terminal session：$sessionId")
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "close")
            .put("session_id", sessionId)
            .put("closed_session", true)
            .toString()
    }

    override fun close() {
        closeAll()
    }

    /** 取消热路径只封闭新进程接纳；进程树终止和 reader/waiter 回收在后台完成。 */
    fun interruptAll() {
        beginClosing()
        if (cleanupStarted.compareAndSet(false, true)) {
            thread(name = "agent-terminal-cleanup", isDaemon = true) {
                closeAllInternal()
            }
        }
    }

    fun closeAll() {
        beginClosing()
        cleanupStarted.set(true)
        closeAllInternal()
    }

    private fun beginClosing() {
        processSupervisor.beginClosing()
        synchronized(sessions) {
            sessions.values.forEach { session -> session.closed = true }
        }
    }

    private fun closeAllInternal() {
        val sessionIds = synchronized(sessions) { sessions.keys.toList() }
        sessionIds.forEach(::closeSession)

        val remainingProcesses = processSupervisor.takeRemainingProcesses()
        remainingProcesses.forEach { process ->
            try {
                processSupervisor.terminateAndReap(process)
            } finally {
                processSupervisor.fixupWorkspaceOwnershipForProcess(process)
                processSupervisor.unregisterProcess(process)
            }
        }
    }

    private fun closeSession(id: String): Boolean {
        val session = synchronized(sessions) { sessions.remove(id) } ?: return false
        session.closed = true
        try {
            runCatching { session.process.outputStream.close() }
            processSupervisor.terminateAndReap(session.process)
            runCatching { session.stdoutThread.join(500) }
            runCatching { session.stderrThread.join(500) }
            runCatching { session.waiterThread.join(500) }
        } finally {
            processSupervisor.fixupWorkspaceOwnershipForProcess(session.process)
            processSupervisor.unregisterProcess(session.process)
        }
        return true
    }

    private fun execInSession(
        session: TerminalSession,
        command: String,
        timeoutMs: Int,
        mergeStderr: Boolean
    ): String {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
        val timeout = timeoutMs.coerceIn(1_000, MAX_TIMEOUT_SECONDS * 1000)
        val result = runSessionCommand(session, trimmed, timeout)
        result.rootRevocation?.let {
            closeSession(session.id)
            return rootRevocationJson(it)
        }
        val outcome = when {
            result.timedOut -> "timed_out"
            result.exitCode == 0 -> "succeeded"
            else -> "failed"
        }
        val logMessage =
            "Agent terminal action=exec outcome=$outcome session=true " +
                "identity=${session.identity} environment=${session.environment.wireName} " +
                "timeoutMs=$timeout commandChars=${trimmed.length} " +
                "exitCode=${result.exitCode}"
        if (result.exitCode == 0) {
            logger.info(logMessage)
        } else {
            logger.warn(logMessage)
        }
        if (result.cwd != null) session.cwd = result.cwd
        if (result.timedOut) {
            closeSession(session.id)
        }
        val rawStdout = if (mergeStderr && result.stderr.isNotBlank()) {
            result.stdout + "\n[stderr]\n" + result.stderr
        } else {
            result.stdout
        }
        val stdout = rawStdout.truncateForJson()
        val stderr = if (mergeStderr) "" else result.stderr.truncateForJson()
        return JSONObject()
            .put("ok", result.exitCode == 0)
            .put("tool", "terminal")
            .put("action", "exec")
            .put("session_id", session.id)
            .put("identity", session.identity)
            .put("environment", session.environment.wireName)
            .put("cwd", session.cwd)
            .put("runtime", session.runtime ?: JSONObject.NULL)
            .put("status", when { result.timedOut -> "timed_out"; session.closed -> "cancelled"; result.exitCode == 0 -> "exited"; else -> "failed" })
            .put("exit_code", result.exitCode)
            .put("timed_out", result.timedOut)
            .put("stdout", stdout)
            .put("stderr", stderr)
            .put("stdout_truncated", rawStdout.length > MAX_OUTPUT_CHARS)
            .put("stderr_truncated", !mergeStderr && result.stderr.length > MAX_OUTPUT_CHARS)
            .put("output_truncated", rawStdout.length > MAX_OUTPUT_CHARS || (!mergeStderr && result.stderr.length > MAX_OUTPUT_CHARS))
            .put("session_closed", result.timedOut || session.closed)
            .toString()
    }

    private fun runSessionCommand(
        session: TerminalSession,
        command: String,
        timeoutMs: Int
    ): SessionCommandResult = synchronized(session.lock) {
        val controller = RuntimeInvocationScope.controller
        controller?.throwIfCancelled()
        val binding = controller?.register {
            session.closed = true
            thread(name = "agent-terminal-session-cancel", isDaemon = true) { closeSession(session.id) }
        }
        try { runSessionCommandLocked(session, command, timeoutMs) } finally { binding?.close() }
    }

    private fun runSessionCommandLocked(session: TerminalSession, command: String, timeoutMs: Int): SessionCommandResult {
        fun revoked(stage: RootCommandRevocation) =
            SessionCommandResult(-3, "", "", session.cwd, false, stage)
        if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.BEFORE_DISPATCH)
        if (session.closed || !session.process.isAlive) {
            return SessionCommandResult(-1, "", "terminal session 已关闭", session.cwd, false)
        }
        val marker = SessionStatusProtocol.newMarker()
        val stdoutStart = session.stdout.text().length
        val stderrStart = session.stderr.text().length
        val commandBlock = buildString {
            append(command)
            append('\n')
            append(SessionStatusProtocol.statusCommand(marker))
            append('\n')
        }
        if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.BEFORE_DISPATCH)
        runCatching {
            session.process.outputStream.write(commandBlock.toByteArray(Charsets.UTF_8))
            session.process.outputStream.flush()
        }.getOrElse {
            session.closed = true
            if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.AFTER_DISPATCH)
            return SessionCommandResult(-1, session.stdout.text().drop(stdoutStart).trimEnd(),
                it.message ?: it.javaClass.simpleName, session.cwd, false)
        }

        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000, MAX_TIMEOUT_SECONDS * 1000)
        while (System.currentTimeMillis() < deadline) {
            if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.AFTER_DISPATCH)
            val stdoutDelta = session.stdout.text().drop(stdoutStart)
            if (session.closed || !session.process.isAlive) {
                return SessionCommandResult(-1, stdoutDelta.trimEnd(),
                    session.stderr.text().drop(stderrStart).ifBlank { "terminal session 已关闭" }.trimEnd(), session.cwd, false)
            }
            val status = stdoutDelta.lineSequence()
                .firstOrNull { SessionStatusProtocol.isStatusLine(it, marker) }
                ?.let { SessionStatusProtocol.parseStatusLine(it, marker) }
            if (status != null) {
                val cleanedStdout = stdoutDelta.lineSequence()
                    .filterNot { SessionStatusProtocol.isStatusLine(it, marker) }.joinToString("\n").trimEnd()
                val stderrDelta = session.stderr.text().drop(stderrStart).trimEnd()
                session.stdout.clear()
                session.stderr.clear()
                if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.AFTER_DISPATCH)
                return SessionCommandResult(status.exitCode, cleanedStdout, stderrDelta, status.cwd ?: session.cwd, false)
            }
            Thread.sleep(50)
        }

        if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.AFTER_DISPATCH)
        session.closed = true
        processSupervisor.terminateProcessTree(session.process)
        return SessionCommandResult(-2, session.stdout.text().drop(stdoutStart).trimEnd(),
            session.stderr.text().drop(stderrStart).ifBlank { "命令执行超时" }.trimEnd(), session.cwd, true)
    }

    private fun runCommand(
        command: String,
        cwd: String?,
        timeoutSeconds: Int,
        identity: String,
        environment: TerminalEnvironment,
        mergeStderr: Boolean,
        rootLifetime: RootExecutionLifetime?,
    ): String {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
        val normalizedIdentity = normalizeIdentity(identity)
        val safeCwd = normalizeCwd(cwd, environment, normalizedIdentity)
        val timeout = timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS)
        val setup = if (safeCwd == androidWorkspace()) "mkdir -p ${shellQuote(safeCwd)} && " else ""
        val probeMarker = TerminalExecutionProbe.marker()
        val fullCommand = "${setup}cd ${shellQuote(safeCwd)} && export TERM=dumb NO_COLOR=1 && {\n${TerminalExecutionProbe.script(probeMarker)}\n$trimmed\n}"
        val result = runText(
            identity = normalizedIdentity,
            command = fullCommand,
            timeoutSeconds = timeout.toLong(),
            environment = environment,
            rootLifetime = rootLifetime,
        )
        result.rootRevocation?.let { return rootRevocationJson(it) }
        val outcome = when (result.exitCode) {
            0 -> "succeeded"
            -2 -> "timed_out"
            else -> "failed"
        }
        val logMessage =
            "Agent terminal action=exec outcome=$outcome identity=$normalizedIdentity " +
                "environment=${environment.wireName} " +
                "timeoutSeconds=$timeout commandChars=${trimmed.length} exitCode=${result.exitCode}"
        if (result.exitCode == 0) {
            logger.info(logMessage)
        } else {
            logger.warn(logMessage)
        }
        val observation = TerminalExecutionProbe.extract(result.output, probeMarker, normalizedIdentity, environment)
        val rawStdout = if (mergeStderr && result.stderr.isNotBlank()) {
            observation.text + "\n[stderr]\n" + result.stderr
        } else {
            observation.text
        }
        val stdout = rawStdout.truncateForJson()
        val stderr = if (mergeStderr) "" else result.stderr.truncateForJson()
        return JSONObject()
            .put("ok", result.exitCode == 0)
            .put("tool", "terminal")
            .put("action", "exec")
            .put("identity", normalizedIdentity)
            .put("environment", environment.wireName)
            .put("cwd", safeCwd)
            .put("runtime", observation.runtime ?: JSONObject.NULL)
            .put("status", when { processSupervisor.isClosing || result.exitCode == -3 -> "cancelled"; result.exitCode == -2 -> "timed_out"; result.exitCode == 0 -> "exited"; else -> "failed" })
            .put("exit_code", result.exitCode)
            .put("timed_out", result.exitCode == -2)
            .put("stdout", stdout)
            .put("stderr", stderr)
            .put("stdout_truncated", result.outputTruncated || rawStdout.length > MAX_OUTPUT_CHARS || (mergeStderr && result.stderrTruncated))
            .put("stderr_truncated", !mergeStderr && (result.stderrTruncated || result.stderr.length > MAX_OUTPUT_CHARS))
            .put("output_truncated", result.outputTruncated || result.stderrTruncated || rawStdout.length > MAX_OUTPUT_CHARS || result.stderr.length > MAX_OUTPUT_CHARS)
            .toString()
    }

    fun fileTool(name: String, args: JSONObject): String {
        RuntimeInvocationScope.controller?.throwIfCancelled()
        return try {
            val environment = normalizeEnvironment(args.optString("environment", "android"))
            val rootfsPath = rootfsPathFor(environment)
            val identity = args.optString("identity").ifBlank {
                defaultIdentity(environment)
            }.let(::normalizeIdentity)
            val rootLifetime = if (identity == "root") RootAccess.executionLifetime else null
            environmentPreflight(identity, environment, rootfsPath)?.let { return it }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            fun checkActive() {
                RuntimeInvocationScope.controller?.throwIfCancelled()
                if (rootLifetime?.isRevoked == true) {
                    val reason = RootCommandRevocation.BEFORE_DISPATCH
                    throw FileToolException(reason.code, reason.message)
                }
                if (processSupervisor.isClosing) throw FileToolException("CANCELLED", "文件操作已取消")
                if (identity == "root" && !rootAvailable()) throw FileToolException("ROOT_REQUIRED", "Root 授权已不可用")
                if (System.nanoTime() >= deadline) throw FileToolException("FILE_TIMEOUT", "文件操作达到时间预算，请缩小范围")
            }
            val mountedInput = if (args.optBoolean("android_input", false)) {
                require(environment.isLinux && name in setOf("stat_file", "read_file")) { "android_input 需要 Linux 读取或查询" }
                val original = args.getString("path")
                val workspace = TerminalRuntime.userWorkspacePath
                val input = TerminalInputPathMapping.attachedInput(
                    original, workspace, executionContext.workspaceBinding?.hostPath, executionContext.attachedAndroidPaths,
                ) ?: throw FileToolException("LINUX_INPUT_UNMAPPED", "文件不是本次运行中可映射的 Android 附件")
                val file = input.hostFile(File(workspace))?.takeIf(File::isFile)
                    ?: throw FileToolException("LINUX_INPUT_UNMAPPED", "无法验证输入文件的实际位置")
                fun identityOf(path: String): String = try {
                    android.system.Os.stat(path).let { "${it.st_dev}:${it.st_ino}" }
                } catch (_: android.system.ErrnoException) {
                    throw FileToolException("LINUX_INPUT_UNMAPPED", "无法验证输入文件的系统标识")
                }
                ShellFileToolBackend.MountedInput(original, input, identityOf(input.hostRoot), identityOf(file.path))
            } else null
            val cwd = normalizeCwd(args.optString("cwd").takeIf(String::isNotEmpty), environment, identity)
            val backend = if (environment == TerminalEnvironment.ANDROID && identity == "user") {
                LocalFileToolBackend(
                    limits = RuntimeFileTransferLimits,
                    workspace = File(cwd),
                    home = File(executionContext.userWorkspacePath),
                    isCancelled = { checkActive(); false },
                )
            } else {
                val mounts = sharedMountsFor(environment)
                ShellFileToolBackend(
                    environment = if (environment.isLinux) "linux" else "android",
                    identity = identity,
                    cwd = cwd,
                    home = if (environment.isLinux) "/root" else USER_STORAGE,
                    ensureActive = ::checkActive,
                    mountedInput = mountedInput,
                ) { command, input, outputLimit ->
                    checkActive()
                    runOneShotShell(
                        processSupervisor = processSupervisor,
                        identity = identity,
                        command = command,
                        timeoutSeconds = ((deadline - System.nanoTime()) / 1_000_000_000L + 1).coerceIn(1, 20),
                        stdin = input,
                        environment = environment,
                        linuxRootfsPath = rootfsPath,
                        linuxSharedMounts = mounts,
                        maxOutputBytes = outputLimit,
                        readOnlyFileQuery = name in setOf("stat_file", "read_file", "list_directory", "glob_files", "grep_files", "file_sha256"),
                        rootLifetime = rootLifetime,
                        linuxBackend = if (environment.isLinux) executionContext.linuxBackend else null,
                    )
                }
            }
            if (name == "stat_file" && mountedInput != null) {
                val stat = backend.stat(backend.resolve(mountedInput.androidPath))
                JSONObject().put("ok", true).put("tool", name).put("environment", "linux").put("identity", identity)
                    .put("android_path", mountedInput.androidPath).put("linux_path", stat.path).put("file", stat.toJson()).toString()
            } else FileToolDispatcher.execute(backend, name, args)
        } catch (failure: FileToolException) {
            errorJson(failure.code, failure.message ?: "文件操作失败", failure.outcomeUnknown)
        } catch (_: IllegalArgumentException) {
            errorJson("INVALID_ARGUMENT", "文件环境、路径或参数无效")
        } catch (failure: org.json.JSONException) {
            errorJson("INVALID_ARGUMENT", failure.message ?: "文件参数缺失或类型错误")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            errorJson("CANCELLED", "文件操作已取消")
        } catch (_: java.io.IOException) {
            errorJson("FILE_IO_ERROR", "文件环境不可访问")
        }
    }

    private fun normalizeIdentity(identity: String): String {
        val normalized = identity.lowercase()
        require(normalized == "root" || normalized == "user") {
            "identity 仅支持 root/user"
        }
        return normalized
    }

    private fun normalizeEnvironment(environment: String): TerminalEnvironment =
        when (environment.ifBlank { TerminalEnvironment.ANDROID.wireName }.lowercase()) {
            TerminalEnvironment.ANDROID.wireName -> TerminalEnvironment.ANDROID
            SELECTED_LINUX_WIRE_NAME -> executionContext.linuxEnvironment
            else -> throw IllegalArgumentException("environment 仅支持 android/linux")
        }

    private fun environmentPreflight(
        identity: String,
        environment: TerminalEnvironment,
        rootfsPath: String? = rootfsPathFor(environment),
    ): String? = when {
        environment.isLinux && linuxMemoryPressure() -> errorJson("LINUX_MEMORY_PRESSURE", "当前内存紧张，本次未启动 Linux 操作，请稍后继续")
        environment.isLinux && identity != "root" && executionContext.linuxBackend != LinuxExecutionBackend.PROOT ->
            errorJson("LINUX_ENVIRONMENT_REQUIRES_ROOT", "Linux 工具环境仅支持 root identity")
        environment.isLinux && !LinuxEnvironmentPaths.rootfsReady(rootfsPath) ->
            errorJson(
                "LINUX_ENVIRONMENT_NOT_READY",
                "Linux 工具环境尚未安装，请先在设置中完成环境配置",
            )
        identity == "root" && !rootAvailable() -> errorJson("ROOT_REQUIRED", "Root 授权不可用")
        environment.isLinux && executionContext.linuxBackend == LinuxExecutionBackend.PROOT && identity == "root" ->
            errorJson("INVALID_IDENTITY", "免 Root Linux 使用普通应用身份，请使用 identity=user")
        else -> null
    }

    fun sessionEnvironment(sessionId: String): TerminalEnvironment? = synchronized(sessions) { sessions[sessionId]?.environment }

    private fun defaultIdentity(environment: TerminalEnvironment): String =
        executionContext.identityFor(environment, rootAvailable())

    private fun androidWorkspace(): String =
        executionContext.androidWorkspacePath

    private fun normalizeCwd(cwd: String?, environment: TerminalEnvironment, identity: String): String {
        val defaultCwd = if (environment.isLinux) executionContext.linuxWorkspacePath else androidWorkspace()
        val requested = cwd.orEmpty().ifEmpty { defaultCwd }
        require('\u0000' !in requested && requested.length <= 4096) { "工作目录无效或过长" }
        val environmentPath = when {
            requested == defaultCwd || requested == "~" || requested.startsWith("~/") || requested.startsWith("/") ||
                !environment.isLinux && identity == "user" && File(requested).isAbsolute -> requested
            else -> "$defaultCwd/$requested"
        }
        return if (environment.isLinux) {
            val value = when { environmentPath == "~" -> "/root"; environmentPath.startsWith("~/") -> "/root/${environmentPath.removePrefix("~/")}"; else -> environmentPath }
            value
        } else if (identity == "user") {
            val value = when { environmentPath == "~" -> defaultCwd; environmentPath.startsWith("~/") -> "$defaultCwd/${environmentPath.removePrefix("~/")}"; else -> environmentPath }
            File(value).canonicalPath
        } else normalizePath(environmentPath)
    }

    private fun normalizePath(path: String): String {
        val raw = path
        require(raw.isNotEmpty() && '\u0000' !in raw) { "path 无效" }
        val effective = when {
            raw == "~" -> USER_STORAGE
            raw.startsWith("~/") -> USER_STORAGE + "/" + raw.removePrefix("~/")
            raw.startsWith("/") -> raw
            else -> "${androidWorkspace()}/$raw"
        }
        // Root 可见的链接未必对 App UID 可见，交给目标 Shell 按真实命名空间解析。
        return effective
    }

    private fun startSessionProcess(
        identity: String,
        environment: TerminalEnvironment,
        rootfsPath: String?,
        rootLifetime: RootExecutionLifetime?,
    ): Process? =
        processSupervisor.startShellProcess(
            identity = identity,
            command = null,
            mergeStderr = false,
            environment = environment,
            linuxRootfsPath = rootfsPath,
            linuxSharedMounts = sharedMountsFor(environment),
            rootLifetime = rootLifetime,
            linuxBackend = if (environment.isLinux) executionContext.linuxBackend else null,
        )

    /** 共享挂载只在 Linux 会话建立时解析；Android 环境不涉及。 */
    private fun sharedMountsFor(environment: TerminalEnvironment): List<SharedFolderMount> =
        if (environment.isLinux) linuxSharedMountsProvider() else emptyList()

    private fun rootfsPathFor(environment: TerminalEnvironment): String? =
        if (environment.isLinux) executionContext.linuxRootfsPath else null

    private fun runText(
        identity: String,
        command: String,
        timeoutSeconds: Long,
        environment: TerminalEnvironment,
        rootLifetime: RootExecutionLifetime?,
    ): ShellTextResult {
        val result = runProcess(
            identity = identity,
            command = command,
            timeoutSeconds = timeoutSeconds,
            stdin = null,
            environment = environment,
            maxOutputBytes = MAX_COMMAND_OUTPUT_BYTES,
            rootLifetime = rootLifetime,
        )
        return ShellTextResult(
            exitCode = result.exitCode,
            output = result.output.decodeToString().trimEnd(),
            stderr = result.stderr.decodeToString().trimEnd(),
            outputTruncated = result.outputTruncated,
            stderrTruncated = result.stderrTruncated,
            rootRevocation = result.rootRevocation,
        )
    }

    private fun runProcess(
        identity: String,
        command: String,
        timeoutSeconds: Long,
        stdin: ByteArray?,
        environment: TerminalEnvironment,
        maxOutputBytes: Int = Int.MAX_VALUE,
        rootLifetime: RootExecutionLifetime?,
    ): OneShotShellResult =
        runOneShotShell(
            processSupervisor = processSupervisor,
            identity = identity,
            command = command,
            timeoutSeconds = timeoutSeconds,
            stdin = stdin,
            environment = environment,
            linuxRootfsPath = rootfsPathFor(environment),
            linuxSharedMounts = sharedMountsFor(environment),
            maxOutputBytes = maxOutputBytes,
            rootLifetime = rootLifetime,
            linuxBackend = if (environment.isLinux) executionContext.linuxBackend else null,
        )

    private fun String.truncateForJson(): String =
        if (length <= MAX_OUTPUT_CHARS) this else take(MAX_OUTPUT_CHARS) + "\n...[truncated]"

    private fun errorJson(code: String, message: String, outcomeUnknown: Boolean = false): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message.take(300))
            .apply { if (outcomeUnknown) put("outcome_unknown", true) }
            .toString()

    private fun rootRevocationJson(reason: RootCommandRevocation): String =
        errorJson(reason.code, reason.message, reason.outcomeUnknown)

    private data class ShellTextResult(
        val exitCode: Int,
        val output: String,
        val stderr: String,
        val outputTruncated: Boolean = false,
        val stderrTruncated: Boolean = false,
        val rootRevocation: RootCommandRevocation? = null,
    )
    private data class SessionCommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val cwd: String?,
        val timedOut: Boolean,
        val rootRevocation: RootCommandRevocation? = null,
    )

    private class TerminalSession(
        val id: String,
        val identity: String,
        val environment: TerminalEnvironment,
        val rootfsPath: String?,
        var cwd: String,
        val createdAt: Long,
        val process: Process,
        val rootLifetime: RootExecutionLifetime?,
        val stdout: ByteArrayOutputCollector,
        val stderr: ByteArrayOutputCollector
    ) {
        val lock = Any()

        var runtime: JSONObject? = null

        @Volatile
        var closed: Boolean = false

        lateinit var stdoutThread: Thread
        lateinit var stderrThread: Thread
        lateinit var waiterThread: Thread
    }

}
