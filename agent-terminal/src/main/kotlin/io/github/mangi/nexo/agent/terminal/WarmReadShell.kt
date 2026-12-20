package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.device.RootCommandRevocation
import io.github.mangi.nexo.agent.device.RootExecutionLifetime
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * One fileTool call owns the chroot interpreter, including its immutable mount snapshot.
 * Idle lifetime ends as soon as dispatch returns, even for unscoped calls. No PTY or session ID.
 */
internal class WarmReadShell(
    private val supervisor: ShellProcessSupervisor,
    private val lifetime: RootExecutionLifetime,
    private val environment: TerminalEnvironment,
    private val rootfs: String,
    private val mounts: List<SharedFolderMount>,
    private val deadline: Long,
) : AutoCloseable {
    private val scope = RunExecutionScope.current()
    private val cancelled = AtomicBoolean()
    private var process: Process? = null
    private var binding: AutoCloseable? = null
    private var clean = false
    private val terminating = AtomicBoolean()

    fun query(command: String, limit: Int): OneShotShellResult {
        check(scope === RunExecutionScope.current())
        scope?.throwIfCancelled()
        if (lifetime.isRevoked) return failed(-3, RootCommandRevocation.BEFORE_DISPATCH)
        if (supervisor.isClosing || cancelled.get() || terminating.get()) return failed(-3)
        if (System.nanoTime() >= deadline) return failed(-2)
        val shell = process ?: start() ?: return when {
            lifetime.isRevoked -> failed(-3, RootCommandRevocation.BEFORE_DISPATCH)
            supervisor.isClosing -> failed(-3)
            else -> failed(-1)
        }
        scope?.throwIfCancelled()
        if (lifetime.isRevoked) return failed(-3, RootCommandRevocation.BEFORE_DISPATCH)
        if (supervisor.isClosing || cancelled.get()) return failed(-3)
        if (System.nanoTime() >= deadline) return failed(-2)
        clean = false
        val result = try {
            WarmReadProtocol.exchange(shell, supervisor.boundedFileQuery(command), limit, deadline)
        } catch (_: TimeoutException) {
            failed(-2)
        } catch (failure: ExecutionException) {
            if (failure.cause !is IOException) throw failure
            failed(-1)
        }
        return when {
            lifetime.isRevoked -> failed(-3, RootCommandRevocation.AFTER_DISPATCH)
            supervisor.isClosing || cancelled.get() -> failed(-3)
            else -> result
        }.also {
            clean = it.exitCode >= 0
            if (!clean) close()
        }
    }

    private fun start(): Process? {
        val shell = supervisor.startShellProcess(
            identity = "root", command = null, mergeStderr = false,
            environment = environment, linuxRootfsPath = rootfs, linuxSharedMounts = mounts,
            rootLifetime = lifetime, linuxBackend = LinuxExecutionBackend.CHROOT, readOnlyFileQuery = true,
        ) ?: return null
        process = shell
        binding = scope?.registerCancel {
            cancelled.set(true)
            if (terminating.compareAndSet(false, true)) {
                thread(name = "nexo-read-cancel", isDaemon = true) { release(shell, graceful = false) }
            }
        }
        return shell
    }

    private fun failed(code: Int, reason: RootCommandRevocation? = null) =
        OneShotShellResult(code, ByteArray(0), ByteArray(0), rootRevocation = reason)

    override fun close() {
        val shell = process ?: return
        process = null
        try {
            binding?.close()
        } finally {
            if (terminating.compareAndSet(false, true)) release(shell, clean && !cancelled.get())
        }
    }

    private fun release(shell: Process, graceful: Boolean) {
        try {
            // EOF runs the launcher's regular process group cleanup without a second su invocation.
            if (graceful && shell.isAlive) {
                try {
                    shell.outputStream.close()
                    shell.waitFor(150, TimeUnit.MILLISECONDS)
                } catch (_: IOException) {
                    // Broken stdin falls through to forced termination of any surviving process.
                    if (shell.isAlive) return supervisor.terminateAndReap(shell)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (shell.isAlive) supervisor.terminateAndReap(shell) else supervisor.reapProcess(shell)
        } finally {
            supervisor.unregisterProcess(shell)
        }
    }
}

/** The guest shell receives only quoted, internal commands. Children cannot consume the protocol stdin. */
internal object WarmReadProtocol {
    private data class Frame(val data: ByteArray, val truncated: Boolean, val status: Int)

    fun exchange(shell: Process, command: String, limit: Int, deadline: Long): OneShotShellResult {
        val nonce = UUID.randomUUID().toString()
        val marker = "\u0000$nonce:".toByteArray()
        val script = "/bin/sh -c " + shellQuote(command) + " </dev/null\n" +
            "rc=\$?\nprintf '\\000$nonce:%03d' \"\$rc\"\nprintf '\\000$nonce:%03d' \"\$rc\" >&2\n"
        val stdout = async { readFrame(shell.inputStream, marker, limit) }
        val stderr = async { readFrame(shell.errorStream, marker, minOf(limit, 65536)) }
        val writer = async {
            shell.outputStream.write(script.toByteArray())
            shell.outputStream.flush()
        }
        writer.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        val out = stdout.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        val err = stderr.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        if (out.status != err.status) throw ExecutionException(IOException("Inconsistent file query status"))
        return OneShotShellResult(out.status, out.data, err.data, out.truncated, err.truncated)
    }

    private fun <T> async(action: () -> T): FutureTask<T> {
        val task = FutureTask<T> { action() }
        thread(name = "nexo-read-pipe", isDaemon = true) { task.run() }
        return task
    }

    // Marker begins with its only NUL. Preserve every mismatched prefix, including consecutive NULs.
    private fun readFrame(stream: InputStream, marker: ByteArray, limit: Int): Frame {
        val data = ByteArrayOutputStream()
        var truncated = false
        var matched = 0
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) throw IOException("Incomplete file query")
            var start = 0
            fun append(bytes: ByteArray, offset: Int, size: Int) {
                val keep = minOf(size, limit - data.size())
                if (keep > 0) data.write(bytes, offset, keep)
                if (keep < size) truncated = true
            }
            for (index in 0 until count) {
                val b = buffer[index]
                if (matched > 0 && b != marker[matched]) {
                    append(marker, 0, matched)
                    matched = 0
                    start = index
                }
                if (b != marker[matched]) continue
                if (matched == 0) append(buffer, start, index - start)
                matched++
                if (matched == marker.size) {
                    var status = 0
                    var next = index + 1
                    repeat(3) {
                        val digit = if (next < count) buffer[next++].toInt() else stream.read()
                        if (digit !in 48..57) throw IOException("Malformed file query status")
                        status = status * 10 + digit - 48
                    }
                    if (status > 255 || next < count) throw IOException("Unexpected file query trailer")
                    return Frame(data.toByteArray(), truncated, status)
                }
            }
            if (matched == 0) append(buffer, start, count - start)
        }
    }
}
