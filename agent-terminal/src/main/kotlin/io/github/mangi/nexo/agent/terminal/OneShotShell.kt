package io.github.mangi.nexo.agent.terminal

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import io.github.mangi.nexo.agent.device.RootCommandRevocation
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootExecutionLifetime
import io.github.zhh_lgtm.nexo.run.RunExecutionScope

data class OneShotShellResult(
    val exitCode: Int,
    val output: ByteArray,
    val stderr: ByteArray,
    val outputTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val rootRevocation: RootCommandRevocation? = null,
    val stdoutDrainIncomplete: Boolean = false,
    val stderrDrainIncomplete: Boolean = false,
)

/** 控制台 PTY 的前提是随包原生组件已被安装器提取为可执行文件；不启动进程，可在入口直接调用。 */
fun ptySupported(): Boolean = TerminalRuntime.nativeExecutable(PTY_EXECUTABLE) != null

internal const val PTY_EXECUTABLE = "libnexo_pty.so"
const val SHELL_STDIN_FAILED_EXIT_CODE = -4

/**
 * 一次性 Shell 命令原语：带超时回收与有界输出收集。调用方负责命令构造与输出解释；
 * 超时或 supervisor 关闭时整棵进程树由 [ShellProcessSupervisor] 回收。
 */
fun runOneShotShell(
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
    readOnlyFileQuery: Boolean = false,
    stdoutTap: ((ByteArray, Int) -> Unit)? = null,
    stderrTap: ((ByteArray, Int) -> Unit)? = null,
): OneShotShellResult {
    val scope = RunExecutionScope.current()
    scope?.throwIfCancelled()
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
        readOnlyFileQuery = readOnlyFileQuery,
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
    var binding: AutoCloseable? = null
    try {
        binding = scope?.registerCancel {
            cancelled.set(true)
            thread(name = "agent-terminal-call-cancel", isDaemon = true) { processSupervisor.terminateProcessTree(process) }
        }
        val output = ByteArrayOutputCollector(stdoutTap)
        val stderr = ByteArrayOutputCollector(stderrTap)
        val outputThread = thread(name = "agent-terminal-stdout", isDaemon = true) {
            process.inputStream.use { input -> output.readFrom(input, maxOutputBytes) }
        }
        val stderrThread = thread(name = "agent-terminal-stderr", isDaemon = true) {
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
            return OneShotShellResult(-2, output.bytes(), "命令执行超时".toByteArray(), output.isTruncated(), stderr.isTruncated(),
                stdoutDrainIncomplete = outputThread.isAlive, stderrDrainIncomplete = stderrThread.isAlive)
        }

        // Descendants can retain pipes after the shell exits. Bound the wait while
        // allowing slow log writers to finish and cancellation to interrupt the drain.
        val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        for (reader in listOf(outputThread, stderrThread)) {
            while (reader.isAlive && !cancelled.get() && !processSupervisor.isClosing && rootLifetime?.isRevoked != true) {
                val remaining = drainDeadline - System.nanoTime()
                if (remaining <= 0) break
                reader.join(minOf(100L, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)))
            }
        }
        stdinThread.join(500)
        if (rootLifetime?.isRevoked == true) {
            abnormalTermination = true
            return revoked()
        }
        val exitCode = process.exitValue()
        if (exitCode < 0) abnormalTermination = true
        if (cancelled.get()) {
            abnormalTermination = true
            return OneShotShellResult(-3, output.bytes(), "操作已取消".toByteArray(), output.isTruncated(), stderr.isTruncated(),
                stdoutDrainIncomplete = outputThread.isAlive, stderrDrainIncomplete = stderrThread.isAlive)
        }
        // 子进程的失败保留原始语义；声称成功但输入传输失败时不能把不完整写入当作成功。
        if (exitCode == 0 && stdin?.isNotEmpty() == true && stdinFailed.get()) {
            return OneShotShellResult(
                SHELL_STDIN_FAILED_EXIT_CODE, output.bytes(), "命令输入传输失败".toByteArray(),
                output.isTruncated(),
                stdoutDrainIncomplete = outputThread.isAlive, stderrDrainIncomplete = stderrThread.isAlive,
            )
        }
        return OneShotShellResult(
            exitCode, output.bytes(), stderr.bytes(), output.isTruncated(), stderr.isTruncated(),
            stdoutDrainIncomplete = outputThread.isAlive, stderrDrainIncomplete = stderrThread.isAlive,
        )
    } catch (failure: Throwable) {
        abnormalTermination = true
        throw failure
    } finally {
        try {
            binding?.close()
        } finally {
            abnormalTermination = abnormalTermination || processSupervisor.isClosing || cancelled.get()
            try {
                if (abnormalTermination && process.isAlive) processSupervisor.terminateAndReap(process)
                else processSupervisor.reapProcess(process)
            } finally {
                if (abnormalTermination) processSupervisor.fixupWorkspaceOwnershipForProcess(process)
                processSupervisor.unregisterProcess(process)
            }
        }
    }
}
