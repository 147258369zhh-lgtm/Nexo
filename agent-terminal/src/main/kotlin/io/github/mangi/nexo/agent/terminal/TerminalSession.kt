package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.device.RootCommandRevocation
import io.github.mangi.nexo.agent.device.RootExecutionLifetime
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.json.JSONObject

internal data class SessionCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val cwd: String?,
    val timedOut: Boolean,
    val rootRevocation: RootCommandRevocation? = null,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
)

internal class TerminalSession(
    val id: String,
    val identity: String,
    val environment: TerminalEnvironment,
    val rootfsPath: String?,
    var cwd: String,
    val createdAt: Long,
    val process: Process,
    val rootLifetime: RootExecutionLifetime?,
    val stdout: TerminalSessionOutput,
    val stderr: TerminalSessionOutput
) {
    val lock = Any()
    val changes = TerminalChangeSignal()

    init {
        stdout.onChange = changes::signal
        stderr.onChange = changes::signal
    }

    var runtime: JSONObject? = null
    var statusPipesReady = false

    @Volatile
    var closed: Boolean = false

    lateinit var stdoutThread: Thread
    lateinit var stderrThread: Thread
    lateinit var waiterThread: Thread
}

/**
 * This tool has no interactive input channel. Redirect only the outer eval so a read
 * gets EOF while user redirections, multiline scripts, exports and heredocs stay intact.
 * Preserve both status pipes across exec redirections and hide them from child commands.
 */
internal fun TerminalSession.commandBlock(marker: String, command: String): String = buildString {
    if (!statusPipesReady) append("exec 8>&1 9>&2\n")
    append("eval ").append(shellQuote(command)).append(" </dev/null 8>&- 9>&-; ")
    append("command ").append(SessionStatusProtocol.statusCommand(marker)).append(" >&8; ")
    append("command printf '\\n$marker:0:\\n' >&9\n")
}

private fun TerminalSession.result(
    code: Int,
    directory: String? = null,
    error: String? = null,
): SessionCommandResult {
    if (rootLifetime?.isRevoked == true) {
        return SessionCommandResult(-3, "", "", cwd, false, RootCommandRevocation.AFTER_DISPATCH)
    }
    val result = SessionCommandResult(
        code, stdout.text().trimEnd(), stderr.text().trimEnd().ifBlank { error.orEmpty() },
        directory ?: cwd, code == -2, stdoutTruncated = stdout.truncated(), stderrTruncated = stderr.truncated(),
    )
    stdout.clear()
    stderr.clear()
    return result
}

internal fun ShellProcessSupervisor.runSessionCommandLocked(
    session: TerminalSession,
    command: String,
    timeoutMs: Int,
    capture: TerminalLogCapture? = null,
): SessionCommandResult {
    fun revoked(stage: RootCommandRevocation) =
        SessionCommandResult(-3, "", "", session.cwd, false, stage)
    if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.BEFORE_DISPATCH)
    if (session.closed || !session.process.isAlive) {
        session.closed = true
        return SessionCommandResult(-1, "", "terminal session 已关闭", session.cwd, false)
    }
    val marker = SessionStatusProtocol.newMarker()
    session.stdout.begin(marker, capture?.stdout)
    session.stderr.begin(marker, capture?.stderr)
    val timeout = timeoutMs.coerceIn(1_000, RuntimeLimitsProvider.current().terminalMaxTimeoutSeconds * 1000)
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
    val writer = FutureTask<Unit> {
        if (!session.closed && session.rootLifetime?.isRevoked != true) {
            val bytes = session.commandBlock(marker, command).toByteArray(Charsets.UTF_8)
            session.process.outputStream.write(bytes)
            session.process.outputStream.flush()
        }
    }
    if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.BEFORE_DISPATCH)
    thread(name = "agent-terminal-session-input", isDaemon = true) { writer.run() }
    try {
        writer.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        session.statusPipesReady = true
    } catch (_: TimeoutException) {
        return timeoutSession(session)
    } catch (failure: ExecutionException) {
        val cancelled = session.closed || isClosing
        session.closed = true
        val cause = failure.cause ?: failure
        if (cause !is java.io.IOException) throw cause
        return session.result(if (cancelled) -3 else -1, error = cause.message ?: "命令输入传输失败")
    }
    while (deadline - System.nanoTime() > 0L) {
        val version = session.changes.snapshot()
        if (session.rootLifetime?.isRevoked == true) return revoked(RootCommandRevocation.AFTER_DISPATCH)
        if (session.closed || isClosing) return session.result(-3, error = "操作已取消")
        if (!session.process.isAlive) {
            // Explicit exit/exec skips the shell's printf. Give both readers a bounded drain.
            session.stdoutThread.join(250)
            session.stderrThread.join(250)
            if (session.closed || isClosing) return session.result(-3, error = "操作已取消")
            session.closed = true
            return session.result(session.process.exitValue())
        }
        val status = session.stdout.status(marker)
        if (status != null && session.stderr.status(marker) != null) {
            session.cwd = status.cwd ?: session.cwd
            return session.result(status.exitCode, session.cwd)
        }
        session.changes.awaitChange(version, minOf(100L, TimeUnit.NANOSECONDS.toMillis((deadline - System.nanoTime()).coerceAtLeast(0L)) + 1))
    }
    return timeoutSession(session)
}

private fun ShellProcessSupervisor.timeoutSession(session: TerminalSession): SessionCommandResult {
    session.closed = true
    terminateProcessTree(session.process)
    return session.result(-2, error = "命令执行超时")
}
